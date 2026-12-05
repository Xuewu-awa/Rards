#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""tools/axml.py 的自测：改官方清单 → 重打包 → 用 aapt2 反向验证。

流程（全部只用标准库 + 现成的 aapt2 / repack.py）：

  1. 从 kards.apk 里抽出官方 AndroidManifest.xml（二进制 AXML）；
  2. 调 axml.edit_manifest() 改成 RARDS 形态：包名 com.xuewu.xards、
     application 首位插入 com.xuewu.xards.ModManagerActivity（label=RARDS，
     主题抄 SplashActivity，exported=true，带 MAIN + LAUNCHER）、
     删掉 SplashActivity 的 MAIN + LAUNCHER intent-filter；
  3. 用 tools/repack.py 把这个清单替换进一份拷贝，产出测试 APK；
  4. aapt2 dump xmltree 断言：包名、新 Activity 及其 intent-filter、
     SplashActivity 不再有 intent-filter、新 Activity 主题等于官方
     SplashActivity 的主题 id、以及「除新增子树/被删子树/包名外，清单其它
     内容逐元素不变」；
  5. 直接解析产物 AXML，核对 typedValue 的 dataType（theme=0x01、label=0x03、
     exported=0x12/true），并确认字符串池/资源映射只是「追加」没有改写；
  6. aapt2 dump badging 必须成功，且 launchable-activity 是新 Activity；
  7. 测试 APK 的其它条目与源包逐条一致（名称/顺序/CRC/大小/压缩方式）；
  8. 加测 UTF-8 字符串池变体（不少工具产出的池是 UTF-8），同样交给 aapt2 验证；
  9. 负向用例：空/非 AXML/截断的输入必须抛 AxmlError。

产物都在 build/axml-test/ 下（官方清单、改后清单、两份 dump、测试 APK）。
用法：``python tools/axml_test.py``（aapt2 路径可用环境变量 AAPT2 覆盖）。
"""

import os
import re
import subprocess
import sys
import types
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)

import axml                                                      # noqa: E402

# ---- 固定输入 -------------------------------------------------------------

AAPT2 = os.environ.get("AAPT2") or r"E:\Android\Sdk\build-tools\36.0.0\aapt2.exe"
SRC_APK = os.path.join(ROOT, "kards.apk")
REPACK = os.path.join(HERE, "repack.py")
OUT_DIR = os.path.join(ROOT, "build", "axml-test")

MANIFEST_ENTRY = "AndroidManifest.xml"
PACKAGE = "com.xuewu.xards"
ACTIVITY_NAME = "com.xuewu.xards.ModManagerActivity"
ACTIVITY_LABEL = "RARDS"
BOOTSTRAP_ACTIVITY = "com.xuewu.xards.BootstrapActivity"
SPLASH = "com.epicgames.unreal.SplashActivity"
MAIN = "android.intent.action.MAIN"
LAUNCHER = "android.intent.category.LAUNCHER"


# ---- 断言记录 -------------------------------------------------------------

class Checker(object):
    """记录每条断言的结果；有失败最后统一退出码 1。"""

    def __init__(self):
        self.failed = []
        self.passed = 0

    def check(self, condition, title, detail=""):
        if condition:
            self.passed += 1
            print("[ok]   %s%s" % (title, ("  —  " + detail) if detail else ""))
        else:
            self.failed.append(title)
            print("[FAIL] %s%s" % (title, ("  —  " + detail) if detail else ""))
        return bool(condition)

    def report(self):
        print("\n%d 条断言通过，%d 条失败" % (self.passed, len(self.failed)))
        if self.failed:
            for title in self.failed:
                print("  失败：%s" % title)
            return 1
        return 0


# ---- 外部命令 -------------------------------------------------------------

def run(argv, allow_fail=False):
    """跑子进程，返回 (returncode, stdout, stderr) 的简单对象，文本按 UTF-8 解码。"""
    env = dict(os.environ)
    env["PYTHONIOENCODING"] = "utf-8"
    completed = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               env=env)
    result = types.SimpleNamespace(
        returncode=completed.returncode,
        stdout=completed.stdout.decode("utf-8", "replace"),
        stderr=completed.stderr.decode("utf-8", "replace"))
    if result.returncode != 0 and not allow_fail:
        raise SystemExit("命令失败（%d）：%s\n%s\n%s"
                         % (result.returncode, " ".join(argv),
                            result.stdout, result.stderr))
    return result


def aapt2_version():
    """取 aapt2 的版本串（注意：``aapt2 version`` 打印到 stderr 且退出码是 1）。"""
    result = run([AAPT2, "version"], allow_fail=True)
    return (result.stdout + result.stderr).strip()


# ---- aapt2 xmltree 文本 → 树 ----------------------------------------------

_ELEMENT_RE = re.compile(r"^(?P<indent> *)E: (?P<name>\S+) \(line=\d+\)$")
_ATTR_RE = re.compile(r"^(?P<indent> *)A: (?P<body>.*)$")


class Node(object):
    """aapt2 dump xmltree 的一行元素；attrs 保序（Python dict 有序）。"""

    __slots__ = ("name", "attrs", "children", "indent")

    def __init__(self, name, indent):
        self.name = name
        self.attrs = {}
        self.children = []
        self.indent = indent

    def child(self, name):
        for node in self.children:
            if node.name == name:
                return node
        return None

    def iter_children(self, name):
        for node in self.children:
            if node.name == name:
                yield node

    def find_activity(self, activity_name):
        if self.name == "activity" and self.attrs.get("name") == activity_name:
            return self
        return None


def _parse_attr(body):
    """``http://.../android:theme(0x01010000)=@0x7f0d0120`` → ('theme', '@0x7f0d0120')。"""
    name_part, _, value = body.partition("=")
    name = re.sub(r"\(0x[0-9a-fA-F]+\)$", "", name_part)
    if "/" in name:
        name = name.rsplit("/", 1)[1]
    if ":" in name:
        name = name.rsplit(":", 1)[1]
    value = re.sub(r'\s*\(Raw: ".*"\)$', "", value)
    value = value.strip()
    if len(value) >= 2 and value.startswith('"') and value.endswith('"'):
        value = value[1:-1].replace('\\"', '"')
    return name, value


def parse_xmltree(text):
    """把 aapt2 的缩进文本解析成元素树。

    aapt2 的缩进层级严格随深度递增，所以「缩进不小于自己」的行是同层或上层，
    弹出栈顶即可；属性行只挂到最近一个元素上（不参与嵌套判断）。
    """
    root = Node("<root>", -1)
    stack = [(root.indent, root)]
    current = None
    for line in text.splitlines():
        match = _ELEMENT_RE.match(line)
        if match:
            indent = len(match.group("indent"))
            node = Node(match.group("name"), indent)
            while len(stack) > 1 and stack[-1][0] >= indent:
                stack.pop()
            stack[-1][1].children.append(node)
            stack.append((indent, node))
            current = node
            continue
        match = _ATTR_RE.match(line)
        if match and current is not None:
            name, value = _parse_attr(match.group("body"))
            current.attrs[name] = value
    if len(root.children) != 1:
        raise SystemExit("xmltree 解析失败：顶层元素有 %d 个" % len(root.children))
    return root.children[0]


def tree_signature(node, skip=None, parent=None):
    """把元素树渲染成可比较的文本（去掉行号）。

    skip(node, parent) 返回 True 时整棵子树被跳过——用来把「新增的 Activity」和
    「被删掉的 intent-filter」从两边抹平，剩下的部分必须逐行相同。
    """
    if skip is not None and skip(node, parent):
        return []
    head = "E %s %s" % (node.name, " ".join("%s=%s" % (k, node.attrs[k])
                                            for k in node.attrs))
    lines = [head]
    for child in node.children:
        lines.extend("  " + line for line in tree_signature(child, skip, node))
    return lines


def find_activity(node, activity_name):
    """在任意深度找 android:name == activity_name 的 <activity>。"""
    found = node.find_activity(activity_name)
    if found is not None:
        return found
    for child in node.children:
        found = find_activity(child, activity_name)
        if found is not None:
            return found
    return None


def intent_filter_values(intent_filter):
    """把 <intent-filter> 里的 action / category 名字收集成两个集合。"""
    actions, categories = set(), set()
    for child in intent_filter.children:
        name = child.attrs.get("name")
        if child.name == "action" and name:
            actions.add(name)
        elif child.name == "category" and name:
            categories.add(name)
    return actions, categories


# ---- 主流程 ---------------------------------------------------------------

def _force_utf8_output():
    """输出被重定向（管道/文件）时强制 UTF-8，避免 Windows 控制台代码页造成乱码。"""
    if sys.stdout.isatty():
        return
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError):
            pass


def extract_manifest(apk_path, dest):
    with zipfile.ZipFile(apk_path) as zf:
        data = zf.read(MANIFEST_ENTRY)
    with open(dest, "wb") as fh:
        fh.write(data)
    return data


def rebuild_pool_as_utf8(data):
    """把整份清单的字符串池换成 UTF-8 编码版本（其余字节不动）。

    真实世界里的 AXML 两种池都常见：aapt2 编译普通 XML 资源用 UTF-8 池，
    而这份官方 Manifest 是 UTF-16 池。用它来验证模块的 UTF-8 分支。
    """
    doc = axml.parse(data)
    old = doc.pool
    pool = axml.StringPool(old.start, 0, 0x100, [], [], b"", b"", 0, b"")
    for value in old.strings:            # 保序全量写入，不能去重（下标必须一一对应）
        pool.strings.append(value)
        pool.added.append(value)
    chunk = pool.build()
    out = data[:old.start] + chunk + data[old.start + old.size:]
    return out[:4] + len(out).to_bytes(4, "little") + out[8:]


def make_manifest_only_apk(manifest_bytes, dest, src_apk):
    """打一个只含清单 + resources.arsc 的小 APK（给 aapt2 xmltree 用，省一次 1.2 GB 拷贝）。"""
    with zipfile.ZipFile(src_apk) as src, \
            zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as out:
        out.writestr(MANIFEST_ENTRY, manifest_bytes)
        out.writestr("resources.arsc", src.read("resources.arsc"))


def compare_zip_entries(checker, src_apk, out_apk):
    """除被替换的清单外，其它条目的名称/顺序/CRC/尺寸/压缩方式都必须一致。"""
    with zipfile.ZipFile(src_apk) as src, zipfile.ZipFile(out_apk) as out:
        src_infos = src.infolist()
        out_infos = out.infolist()
    src_names = [i.filename for i in src_infos]
    out_names = [i.filename for i in out_infos]
    checker.check(src_names == out_names, "测试 APK 的条目名称与顺序和源包一致",
                  "%d 条" % len(src_names))

    def fingerprint(info):
        return (info.CRC, info.file_size, info.compress_size, info.compress_type)

    changed = []
    for src_info, out_info in zip(src_infos, out_infos):
        if src_info.filename == MANIFEST_ENTRY:
            continue
        if fingerprint(src_info) != fingerprint(out_info):
            changed.append(src_info.filename)
    checker.check(not changed, "除 AndroidManifest.xml 外其它条目字节完全一致",
                  "对比 CRC/大小/压缩方式" + ("（不一致：%s）" % changed[:5] if changed else ""))


def main():
    _force_utf8_output()
    checker = Checker()
    print("Python : %s" % sys.version.split()[0])
    print("aapt2  : %s" % AAPT2)
    print("源 APK : %s（%.1f MB）" % (SRC_APK, os.path.getsize(SRC_APK) / 1048576))
    print("产出   : %s\n" % OUT_DIR)

    # ---- 0. 环境检查 ----
    if not checker.check(os.path.isfile(AAPT2), "aapt2 存在", AAPT2):
        return checker.report()
    if not checker.check(os.path.isfile(SRC_APK), "官方 APK 存在", SRC_APK):
        return checker.report()
    if not checker.check(os.path.isfile(REPACK), "repack.py 存在", REPACK):
        return checker.report()
    os.makedirs(OUT_DIR, exist_ok=True)
    version = aapt2_version()
    checker.check("Android Asset Packaging Tool" in version, "aapt2 可执行", version)

    # ---- 1. 抽取官方清单 ----
    official_path = os.path.join(OUT_DIR, "official-AndroidManifest.xml")
    official = extract_manifest(SRC_APK, official_path)
    checker.check(len(official) > 16 and official[0:2] == b"\x03\x00",
                  "已从 kards.apk 抽出二进制清单（AXML 根块 0x0003）",
                  "%d 字节 → %s" % (len(official), os.path.basename(official_path)))

    # ---- 2. 改清单 ----
    print("\n调用 axml.edit_manifest(package=%r, activity=%r, strip_launcher_from=%r)"
          % (PACKAGE, {"name": ACTIVITY_NAME, "label": ACTIVITY_LABEL}, SPLASH))
    edited = axml.edit_manifest(
        official,
        package=PACKAGE,
        activity={"name": ACTIVITY_NAME, "label": ACTIVITY_LABEL},
        strip_launcher_from=SPLASH)
    edited_path = os.path.join(OUT_DIR, "edited-AndroidManifest.xml")
    with open(edited_path, "wb") as fh:
        fh.write(edited)
    checker.check(edited[0:2] == b"\x03\x00" and
                  int.from_bytes(edited[4:8], "little") == len(edited),
                  "产物是结构合法的 AXML 根块（size == 文件长度）",
                  "%d → %d 字节" % (len(official), len(edited)))
    for name, data in (("official-AndroidManifest.dump.txt", official),
                       ("edited-AndroidManifest.dump.txt", edited)):
        with open(os.path.join(OUT_DIR, name), "w", encoding="utf-8") as fh:
            fh.write(axml.dump(data) + "\n")

    # ---- 3. 重打包 ----
    test_apk = os.path.join(OUT_DIR, "kards-axml-test.apk")
    if os.path.exists(test_apk):
        os.remove(test_apk)
    print("\n重打包：tools/repack.py --replace %s=<改后清单>:deflate" % MANIFEST_ENTRY)
    proc = run([sys.executable, REPACK, "--src", SRC_APK, "--out", test_apk,
                "--replace", "%s=%s:deflate" % (MANIFEST_ENTRY, edited_path)])
    checker.check(os.path.getsize(test_apk) > 0, "测试 APK 已生成",
                  "%.1f MB   %s" % (os.path.getsize(test_apk) / 1048576,
                                    os.path.basename(test_apk)))
    with zipfile.ZipFile(test_apk) as zf:
        stored = zf.read(MANIFEST_ENTRY)
    checker.check(stored == edited, "测试 APK 里的清单与 edit_manifest 输出逐字节相同")

    # ---- 4. aapt2 dump xmltree ----
    print("\naapt2 dump xmltree --file %s <apk>" % MANIFEST_ENTRY)
    official_dump = run([AAPT2, "dump", "xmltree", "--file", MANIFEST_ENTRY, SRC_APK])
    edited_dump = run([AAPT2, "dump", "xmltree", "--file", MANIFEST_ENTRY, test_apk])
    with open(os.path.join(OUT_DIR, "aapt2-xmltree-edited.txt"), "w",
              encoding="utf-8") as fh:
        fh.write(edited_dump.stdout)
    official_tree = parse_xmltree(official_dump.stdout)
    edited_tree = parse_xmltree(edited_dump.stdout)

    # 4a. 包名
    checker.check(edited_tree.name == "manifest", "xmltree 顶层元素是 manifest")
    checker.check(edited_tree.attrs.get("package") == PACKAGE,
                  "package=\"%s\"" % PACKAGE,
                  "aapt2: A: package=\"%s\"" % edited_tree.attrs.get("package"))

    # 4b. 新 Activity 是 <application> 的第一个子元素，且属性齐全
    official_app = official_tree.child("application")
    edited_app = edited_tree.child("application")
    checker.check(edited_app is not None, "xmltree 里有 <application>")
    first_child = edited_app.children[0] if edited_app and edited_app.children else None
    checker.check(first_child is not None and first_child.name == "activity" and
                  first_child.attrs.get("name") == ACTIVITY_NAME,
                  "新 Activity 是 <application> 的第一个子元素",
                  "%s   name=%s" % (first_child.name if first_child else None,
                                    first_child.attrs.get("name") if first_child else None))
    new_activity = first_child
    checker.check(new_activity is not None and
                  new_activity.attrs.get("label") == ACTIVITY_LABEL,
                  "新 Activity 的 label 是字符串 \"%s\"（不是 @资源引用）" % ACTIVITY_LABEL,
                  "aapt2: A: ...label(0x01010001)=\"%s\""
                  % (new_activity.attrs.get("label") if new_activity else None))
    checker.check(new_activity is not None and
                  new_activity.attrs.get("exported") == "true",
                  "新 Activity 的 exported=true")

    # 4c. 新 Activity 的 theme == 官方 SplashActivity 的 theme
    official_splash = find_activity(official_tree, SPLASH)
    checker.check(official_splash is not None,
                  "官方清单里找到 %s" % SPLASH)
    official_theme = official_splash.attrs.get("theme") if official_splash else None
    checker.check(new_activity is not None and
                  new_activity.attrs.get("theme") == official_theme,
                  "新 Activity 的 theme 等于官方 SplashActivity 的 theme",
                  "两者都是 %s" % official_theme)

    # 4d. 新 Activity 有 MAIN + LAUNCHER
    new_filters = list(new_activity.iter_children("intent-filter")) if new_activity else []
    launcher_ok = any(
        MAIN in intent_filter_values(f)[0] and LAUNCHER in intent_filter_values(f)[1]
        for f in new_filters)
    checker.check(launcher_ok, "新 Activity 带 <intent-filter> MAIN + LAUNCHER",
                  "共 %d 个 intent-filter" % len(new_filters))

    # 4e. SplashActivity 不再有 intent-filter，其余属性没动
    edited_splash = find_activity(edited_tree, SPLASH)
    checker.check(edited_splash is not None, "改后清单里 %s 仍在" % SPLASH)
    splash_filters = list(edited_splash.iter_children("intent-filter")) \
        if edited_splash else []
    checker.check(not splash_filters, "%s 已没有 <intent-filter>" % SPLASH,
                  "剩下的子元素 = %s"
                  % ([c.name for c in edited_splash.children] if edited_splash else "缺失"))
    checker.check(edited_splash is not None and official_splash is not None and
                  edited_splash.attrs == official_splash.attrs,
                  "%s 的其它属性一个字都没变" % SPLASH,
                  "%d 个属性：%s" % (len(edited_splash.attrs) if edited_splash else 0,
                                    ", ".join(edited_splash.attrs) if edited_splash else ""))

    # 4f. 除此之外整棵清单树完全等价
    def drop_splash_launcher(node, parent):
        return parent is official_splash and node.name == "intent-filter"

    def drop_new_activity(node, parent):
        return parent is edited_app and node.name == "activity" and \
            node.attrs.get("name") == ACTIVITY_NAME

    official_normalized = tree_signature(official_tree, skip=drop_splash_launcher)
    official_normalized = [
        line.replace("package=%s" % official_tree.attrs.get("package"),
                     "package=%s" % PACKAGE)
        for line in official_normalized]
    edited_normalized = tree_signature(edited_tree, skip=drop_new_activity)
    checker.check(official_normalized == edited_normalized,
                  "除三处编辑外，整棵清单树与官方逐元素一致",
                  "%d 行 vs %d 行" % (len(official_normalized), len(edited_normalized)))
    if official_normalized != edited_normalized:
        for expected, actual in zip(official_normalized, edited_normalized):
            if expected != actual:
                print("    期望: %s\n    实际: %s" % (expected, actual))
                break

    # ---- 5. 二进制层面：typedValue 的 dataType 必须符合要求 ----
    # aapt2 的文本 dump 只能「间接」说明类型（字符串 vs @引用），这里直接看 AXML。
    print("\n二进制层面核对 typedValue（axml.parse）")
    parsed = axml.parse(edited)
    parsed_app = next(parsed.root.iter_children("application"))
    parsed_activity = parsed_app.children[0]
    parsed_theme = parsed_activity.find_attr(resid=axml.ATTR_ID_THEME)
    parsed_label = parsed_activity.find_attr(resid=axml.ATTR_ID_LABEL)
    parsed_exported = parsed_activity.find_attr(resid=axml.ATTR_ID_EXPORTED)
    checker.check(parsed_theme is not None and parsed_theme.type == axml.TYPE_REFERENCE,
                  "theme 是资源引用（dataType 0x01）",
                  "type=%#04x data=%#010x" % (parsed_theme.type, parsed_theme.data)
                  if parsed_theme else "缺失")
    checker.check(parsed_label is not None and parsed_label.type == axml.TYPE_STRING,
                  "label 是池内字符串（dataType 0x03，不是资源引用）",
                  "type=%#04x data=%d → %r"
                  % (parsed_label.type, parsed_label.data,
                     parsed.pool.get(parsed_label.data)) if parsed_label else "缺失")
    checker.check(parsed_exported is not None and
                  parsed_exported.type == axml.TYPE_INT_BOOLEAN and
                  parsed_exported.data == 0xFFFFFFFF,
                  "exported 是布尔 true（dataType 0x12，data 0xFFFFFFFF）",
                  "type=%#04x data=%#010x"
                  % (parsed_exported.type, parsed_exported.data)
                  if parsed_exported else "缺失")
    official_theme_id = int(official_theme.lstrip("@"), 16) if official_theme else None
    checker.check(parsed_theme is not None and parsed_theme.data == official_theme_id,
                  "theme 的 data 就是官方 SplashActivity 的 theme 资源 id",
                  "%s" % official_theme)

    # ---- 6. aapt2 dump badging 必须成功 ----
    print("\naapt2 dump badging <apk>")
    badging = run([AAPT2, "dump", "badging", test_apk], allow_fail=True)
    with open(os.path.join(OUT_DIR, "aapt2-badging-edited.txt"), "w",
              encoding="utf-8") as fh:
        fh.write(badging.stdout + badging.stderr)
    checker.check(badging.returncode == 0, "aapt2 dump badging 退出码 0（APK 仍可解析）",
                  "stderr %d 字节" % len(badging.stderr))
    package_line = next((line for line in badging.stdout.splitlines()
                         if line.startswith("package:")), "")
    checker.check("name='%s'" % PACKAGE in package_line, "badging 里的包名是 %s" % PACKAGE,
                  package_line.strip())
    launchable_line = next((line for line in badging.stdout.splitlines()
                            if line.startswith("launchable-activity:")), "")
    checker.check("name='%s'" % ACTIVITY_NAME in launchable_line,
                  "badging 的 launchable-activity 是新 Activity",
                  launchable_line.strip())
    label_line = next((line for line in badging.stdout.splitlines()
                       if line.startswith("application:")), "")
    checker.check("label='%s'" % ACTIVITY_LABEL in launchable_line,
                  "launchable-activity 的 label 是 %s" % ACTIVITY_LABEL,
                  label_line.strip())

    # ---- 7. 其它条目字节一致 ----
    compare_zip_entries(checker, SRC_APK, test_apk)

    # ---- 7b. 追加 SEND intent-filter（「分享到 RARDS」） ----
    print("\n追加 SEND intent-filter")
    edited_with_send = axml.add_intent_filter(
        edited, activity=ACTIVITY_NAME, actions=[axml.SEND_ACTION],
        categories=[axml.DEFAULT_CATEGORY], mime_types=["*/*"])
    again = axml.add_intent_filter(
        edited_with_send, activity=ACTIVITY_NAME, actions=[axml.SEND_ACTION],
        categories=[axml.DEFAULT_CATEGORY], mime_types=["*/*"])
    checker.check(again == edited_with_send, "幂等：同一个 filter 重复调用不会越加越多")

    send_manifest_path = os.path.join(OUT_DIR, "edited-send-AndroidManifest.xml")
    with open(send_manifest_path, "wb") as fh:
        fh.write(edited_with_send)
    send_apk = os.path.join(OUT_DIR, "kards-axml-test-send.apk")
    make_manifest_only_apk(edited_with_send, send_apk, SRC_APK)
    send_dump = run([AAPT2, "dump", "xmltree", "--file", MANIFEST_ENTRY, send_apk],
                    allow_fail=True)
    checker.check(send_dump.returncode == 0, "aapt2 dump xmltree 成功（SEND 版）")
    send_tree = parse_xmltree(send_dump.stdout) if send_dump.stdout.strip() else None
    mod_activity = find_activity(send_tree, ACTIVITY_NAME) if send_tree else None
    send_filters = list(mod_activity.iter_children("intent-filter")) \
        if mod_activity is not None else []

    def filter_matches(node, action, mime):
        actions = [a.attrs.get("name") for a in node.iter_children("action")]
        categories = [c.attrs.get("name") for c in node.iter_children("category")]
        mimes = [d.attrs.get("mimeType") for d in node.iter_children("data")]
        return (action in actions and axml.DEFAULT_CATEGORY in categories
                and mime in mimes)

    checker.check(any(filter_matches(f, axml.SEND_ACTION, "*/*") for f in send_filters),
                  "新 Activity 上有 SEND + DEFAULT + */* 的 filter")
    checker.check(len(send_filters) == 2, "Activity 的 filter 数量 1 → 2",
                  "%d 个" % len(send_filters))
    checker.check(send_tree is not None and send_tree.attrs.get("package") == PACKAGE,
                  "SEND 版包名不变")
    parsed_before = axml.parse(edited)
    parsed_after = axml.parse(edited_with_send)
    checker.check(parsed_after.pool.strings[:len(parsed_before.pool.strings)] ==
                  parsed_before.pool.strings,
                  "SEND 版字符串池只追加，老字符串下标不变")
    before_resmap = axml.parse(edited).resmap
    after_resmap = axml.parse(edited_with_send).resmap
    checker.check(after_resmap[:len(before_resmap)] == before_resmap,
                  "SEND 版资源映射只追加，老条目不变",
                  "%d → %d 项" % (len(before_resmap), len(after_resmap)))
    checker.check(axml.ATTR_ID_MIME_TYPE in after_resmap,
                  "资源映射里能查到 android:mimeType（0x01010026）")

    # ---- 7c. 拆进程（P0-1）：启动器加 android:process，插入 BootstrapActivity ----
    print("\n拆进程：android:process + BootstrapActivity")
    split = axml.set_activity_attrs(edited, activity=ACTIVITY_NAME,
                                    attrs={"process": ":launcher"})
    checker.check(split != edited, "set_activity_attrs 改动了字节",
                  "%d → %d 字节" % (len(edited), len(split)))
    checker.check(axml.set_activity_attrs(split, activity=ACTIVITY_NAME,
                                          attrs={"process": ":launcher"}) == split,
                  "幂等：同一个 process 重复设置不再改字节")

    with_bootstrap = axml.add_activity(split, activity=BOOTSTRAP_ACTIVITY,
                                       attrs={"exported": False})
    checker.check(axml.add_activity(with_bootstrap, activity=BOOTSTRAP_ACTIVITY,
                                    attrs={"exported": False}) == with_bootstrap,
                  "幂等：BootstrapActivity 重复插入不会叠加")

    parsed_split = axml.parse(with_bootstrap)
    split_pool = parsed_split.pool
    split_mod = next(e for e in parsed_split.elements if e.name == "activity" and
                     e.android_string(split_pool, resid=axml.ATTR_ID_NAME) == ACTIVITY_NAME)
    process_attr = split_mod.find_attr(resid=axml.ATTR_ID_PROCESS)
    checker.check(process_attr is not None and process_attr.type == axml.TYPE_STRING
                  and split_pool.get(process_attr.data) == ":launcher",
                  "ModManagerActivity 的 process 是字符串 \":launcher\"",
                  "type=%#04x" % process_attr.type if process_attr else "缺失")
    checker.check(axml.ATTR_ID_PROCESS in parsed_split.resmap,
                  "资源映射里能查到 android:process（0x01010011）")
    bootstrap_el = next((e for e in parsed_split.elements if e.name == "activity" and
                         e.android_string(split_pool, resid=axml.ATTR_ID_NAME)
                         == BOOTSTRAP_ACTIVITY), None)
    checker.check(bootstrap_el is not None and not bootstrap_el.children,
                  "BootstrapActivity 已插入且没有子元素")
    checker.check(bootstrap_el is not None and
                  bootstrap_el.find_attr(resid=axml.ATTR_ID_PROCESS) is None,
                  "BootstrapActivity 不带 process（跟游戏同进程）")

    # 老内容只追加：字符串池 / 资源映射的前缀必须与 edited 一致
    edited_pool_before = axml.parse(edited).pool
    checker.check(split_pool.strings[:len(edited_pool_before.strings)] ==
                  edited_pool_before.strings,
                  "拆进程版字符串池只追加，老下标不变",
                  "%d → %d 个字符串" % (len(edited_pool_before.strings),
                                       len(split_pool.strings)))
    resmap_before = axml.parse(edited).resmap
    checker.check(parsed_split.resmap[:len(resmap_before)] == resmap_before,
                  "拆进程版资源映射只追加，老条目不变",
                  "%d → %d 项" % (len(resmap_before), len(parsed_split.resmap)))

    split_manifest_path = os.path.join(OUT_DIR, "edited-split-AndroidManifest.xml")
    with open(split_manifest_path, "wb") as fh:
        fh.write(with_bootstrap)
    split_apk = os.path.join(OUT_DIR, "kards-axml-test-split.apk")
    make_manifest_only_apk(with_bootstrap, split_apk, SRC_APK)
    split_dump = run([AAPT2, "dump", "xmltree", "--file", MANIFEST_ENTRY, split_apk],
                     allow_fail=True)
    checker.check(split_dump.returncode == 0, "aapt2 dump xmltree 成功（拆进程版）")
    split_tree = parse_xmltree(split_dump.stdout) if split_dump.stdout.strip() else None
    dump_mod = find_activity(split_tree, ACTIVITY_NAME) if split_tree else None
    dump_bootstrap = find_activity(split_tree, BOOTSTRAP_ACTIVITY) if split_tree else None
    checker.check(dump_mod is not None and dump_mod.attrs.get("process") == ":launcher",
                  "aapt2 认得 process=\":launcher\"",
                  "aapt2: %s" % (dump_mod.attrs.get("process") if dump_mod else None))
    checker.check(dump_bootstrap is not None and
                  dump_bootstrap.attrs.get("exported") == "false" and
                  not dump_bootstrap.children,
                  "aapt2 认得 BootstrapActivity（exported=false，无子元素）")
    dump_splash = find_activity(split_tree, SPLASH) if split_tree else None
    checker.check(dump_splash is not None and "process" not in dump_splash.attrs,
                  "别的 Activity 没有被顺手塞上 process")
    split_badging = run([AAPT2, "dump", "badging", split_apk], allow_fail=True)
    split_launchable = next((line for line in split_badging.stdout.splitlines()
                             if line.startswith("launchable-activity:")), "")
    checker.check("name='%s'" % ACTIVITY_NAME in split_launchable,
                  "桌面图标仍指向启动器（launchable-activity 没被 Bootstrap 抢走）",
                  split_launchable.strip())

    # ---- 7d. 改包名：权限名 / provider authority 跟着改，组件类名不能动 ----
    print("\n改包名：权限名 / authority 跟着改，组件类名不动")
    old_pkg = "com.android1939.kardsapk"
    permission_suffix = ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    rename_map = {old_pkg + permission_suffix: PACKAGE + permission_suffix}
    renamed = axml.replace_strings(official, rename_map)
    checker.check(renamed != official, "replace_strings 改动了字节",
                  "%d → %d 字节" % (len(official), len(renamed)))
    checker.check(axml.replace_strings(renamed, rename_map) == renamed,
                  "幂等：已经改过的再跑一次不再改")

    pool_before = axml.parse(official).pool
    pool_after = axml.parse(renamed).pool
    checker.check(len(pool_before.strings) == len(pool_after.strings),
                  "字符串数量不变（下标不动，引用自动跟着改）",
                  "%d 个" % len(pool_after.strings))
    target_index = pool_before.strings.index(old_pkg + permission_suffix)
    checker.check(pool_after.strings[target_index] == PACKAGE + permission_suffix,
                  "目标字符串在原下标上换了值",
                  "%s → %s" % (pool_before.strings[target_index],
                               pool_after.strings[target_index]))
    other = [(i, a, b) for i, (a, b) in
             enumerate(zip(pool_before.strings, pool_after.strings))
             if a != b and i != target_index]
    checker.check(not other, "除了那一条，别的字符串一个字都没改",
                  "其它差异 %d 处" % len(other))

    renamed_classes = axml.component_class_names(renamed)
    checker.check(old_pkg + ".AlarmReceiver" in renamed_classes and
                  old_pkg + ".DownloaderActivity" in renamed_classes and
                  old_pkg + ".OBBDownloaderService" in renamed_classes,
                  "组件类名原样保留（dex 里的类名没变）")
    checker.check(PACKAGE + ".ModManagerActivity" not in renamed_classes,
                  "这只是「改字符串」，没往清单里加组件")

    # 用 aapt2 在缩进——同一份清单打成小 APK 再看一眼
    renamed_apk = os.path.join(OUT_DIR, "kards-axml-test-rename.apk")
    make_manifest_only_apk(renamed, renamed_apk, SRC_APK)
    rename_dump = run([AAPT2, "dump", "xmltree", "--file", MANIFEST_ENTRY, renamed_apk],
                      allow_fail=True)
    checker.check(rename_dump.returncode == 0, "aapt2 dump xmltree 成功（改名版）")
    checker.check(PACKAGE + permission_suffix in rename_dump.stdout,
                  "aapt2 看到权限名已经跟着包名改了")
    checker.check(old_pkg + permission_suffix not in rename_dump.stdout,
                  "aapt2 的 dump 里已经没有老权限名")

    # ---- 7d2. 应用名：<application android:label> 也能改（活动 label 之外的地方用它） ----
    labeled = axml.set_activity_attrs(official, tag="application",
                                      attrs={"label": ACTIVITY_LABEL})
    checker.check(labeled != official, "改了 <application android:label>")
    labeled_doc = axml.parse(labeled)
    labeled_app = next(labeled_doc.root.iter_children("application"))
    label_attr = labeled_app.find_attr(resid=axml.ATTR_ID_LABEL)
    checker.check(label_attr is not None and label_attr.type == axml.TYPE_STRING
                  and labeled_doc.pool.get(label_attr.data) == ACTIVITY_LABEL,
                  "application label 变成了字符串 RARDS")
    checker.check(axml.set_activity_attrs(labeled, tag="application",
                                          attrs={"label": ACTIVITY_LABEL}) == labeled,
                  "幂等：application label 重复设置不再改字节")

    # ---- 7e. 「打开方式」：带 MIME 和不带 MIME 的 VIEW 都要有 ----
    # 文件管理器 / QQ 发的是**没有 type** 的 VIEW intent，而带 mimeType 的 filter
    # 匹配不上它们（Android 的 matchData：filter 有 type、intent 没有 type → 不匹配）。
    print("\n打开方式：VIEW（带 MIME）+ VIEW（无 MIME）")
    view_with_type = axml.add_intent_filter(
        edited, activity=ACTIVITY_NAME, actions=[axml.VIEW_ACTION],
        categories=[axml.DEFAULT_CATEGORY, axml.BROWSABLE_CATEGORY],
        mime_types=["*/*"], schemes=["file", "content"])
    checker.check(view_with_type != edited, "加了「带 MIME 的 VIEW」filter")
    view_plain = axml.add_intent_filter(
        view_with_type, activity=ACTIVITY_NAME, actions=[axml.VIEW_ACTION],
        categories=[axml.DEFAULT_CATEGORY], mime_types=None,
        schemes=["file", "content"])
    checker.check(view_plain != view_with_type, "加了「无 MIME 的 VIEW」filter")
    checker.check(axml.add_intent_filter(
        view_plain, activity=ACTIVITY_NAME, actions=[axml.VIEW_ACTION],
        categories=[axml.DEFAULT_CATEGORY], mime_types=None,
        schemes=["file", "content"]) == view_plain,
        "幂等：无 MIME 的 VIEW 不会越加越多")

    view_doc = axml.parse(view_plain)
    view_el = next(e for e in view_doc.elements if e.name == "activity" and
                   e.android_string(view_doc.pool, resid=axml.ATTR_ID_NAME) == ACTIVITY_NAME)
    plain_filters = []
    for f in view_el.iter_children("intent-filter"):
        acts = [c.android_string(view_doc.pool, resid=axml.ATTR_ID_NAME)
                for c in f.children if c.name == "action"]
        mimes = [c.android_string(view_doc.pool, resid=axml.ATTR_ID_MIME_TYPE)
                 for c in f.children if c.name == "data"]
        schemes = [c.android_string(view_doc.pool, resid=axml.ATTR_ID_SCHEME)
                   for c in f.children if c.name == "data"]
        if axml.VIEW_ACTION in acts and not [m for m in mimes if m]:
            plain_filters.append([s for s in schemes if s])
    checker.check(len(plain_filters) == 1 and sorted(plain_filters[0]) == ["content", "file"],
                  "无 MIME 的 VIEW 挂着 file + content 两个 scheme",
                  str(plain_filters))

    # ---- 8. 字符串池/资源映射：老内容原样保留，只追加新字符串 ----
    print("\n字符串池：只追加，不改写老内容")
    official_pool = axml.parse(official).pool
    edited_pool = axml.parse(edited).pool
    checker.check(edited_pool.offsets[:official_pool.count] == official_pool.offsets,
                  "已有 %d 个字符串的偏移全部没动" % official_pool.count)
    checker.check(edited_pool.raw_data[:len(official_pool.raw_data)] == official_pool.raw_data,
                  "已有字符串数据区逐字节原样保留",
                  "%d 字节" % len(official_pool.raw_data))
    checker.check(edited_pool.strings[:official_pool.count] == official_pool.strings,
                  "追加不改变任何已有字符串的下标")
    checker.check(edited_pool.strings[official_pool.count:] ==
                  [PACKAGE, ACTIVITY_NAME, ACTIVITY_LABEL],
                  "只追加了 3 个新字符串", "%s" % edited_pool.strings[official_pool.count:])
    checker.check(axml.parse(edited).resmap == axml.parse(official).resmap,
                  "资源映射块没动（属性名全部复用已有下标）",
                  "%d 项" % len(axml.parse(official).resmap))

    # ---- 9. 加测：UTF-8 字符串池的清单也要能改（不少工具产出的池是 UTF-8） ----
    print("\n加测：把字符串池整体换成 UTF-8 再改一遍")
    utf8_official = rebuild_pool_as_utf8(official)
    utf8_edited = axml.edit_manifest(
        utf8_official,
        package=PACKAGE,
        activity={"name": ACTIVITY_NAME, "label": ACTIVITY_LABEL},
        strip_launcher_from=SPLASH)
    utf8_manifest_path = os.path.join(OUT_DIR, "edited-utf8-AndroidManifest.xml")
    with open(utf8_manifest_path, "wb") as fh:
        fh.write(utf8_edited)
    checker.check(axml.parse(utf8_edited).pool.utf8, "UTF-8 池变体仍可解析且保持 UTF-8")
    tiny_apk = os.path.join(OUT_DIR, "kards-axml-test-utf8.apk")
    make_manifest_only_apk(utf8_edited, tiny_apk, SRC_APK)
    utf8_dump = run([AAPT2, "dump", "xmltree", "--file", MANIFEST_ENTRY, tiny_apk],
                    allow_fail=True)
    checker.check(utf8_dump.returncode == 0, "UTF-8 池变体：aapt2 dump xmltree 成功")
    utf8_tree = parse_xmltree(utf8_dump.stdout) if utf8_dump.stdout.strip() else None
    checker.check(utf8_tree is not None and utf8_tree.attrs.get("package") == PACKAGE,
                  "UTF-8 池变体：package 也改成了 %s" % PACKAGE)
    utf8_app = utf8_tree.child("application") if utf8_tree else None
    checker.check(bool(utf8_app and utf8_app.children) and
                  utf8_app.children[0].name == "activity" and
                  utf8_app.children[0].attrs.get("name") == ACTIVITY_NAME,
                  "UTF-8 池变体：新 Activity 同样插在第一位")
    utf8_splash = find_activity(utf8_tree, SPLASH) if utf8_tree else None
    checker.check(utf8_splash is not None and
                  not list(utf8_splash.iter_children("intent-filter")),
                  "UTF-8 池变体：SplashActivity 的 intent-filter 也已删除")

    # ---- 10. 负向用例：坏输入必须报 AxmlError，而不是静默产出坏包 ----
    for bad in (b"", b"not an axml at all", official[:0x100]):
        try:
            axml.edit_manifest(bad, package=PACKAGE,
                               activity={"name": ACTIVITY_NAME, "label": ACTIVITY_LABEL},
                               strip_launcher_from=SPLASH)
        except axml.AxmlError:
            continue
        checker.check(False, "坏输入被拒绝", "%r" % bad[:16])
        break
    else:
        checker.check(True, "坏输入（空/非 AXML/截断）都会抛 AxmlError")

    return checker.report()


if __name__ == "__main__":
    sys.exit(main())
