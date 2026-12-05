#!/usr/bin/env python3
"""RARDS 自更新「小包」：把两个 RARDS APK 的差量做成一个几 MB 的 payload.zip。

为什么要小包：RARDS 的 APK 是「官方 KARDS 1.2 GB + 我们的启动器」，每次改个界面
就让用户下 1.2 GB 显然不现实。我们自己的东西（dex / manager.html / changelog /
libkmod*.so / 清单 / arsc / 图标）加起来只有几 MB，把它们从**已装的包**里换掉，
再重签，就是一个新的安装包 —— 手机上几秒钟的事。

用法：

    python tools/make-payload.py --from out/RARDS-0.6.0.apk --to out/RARDS-0.6.1.apk \\
        --version 0.6.1 --out out/payload

产物：

    out/payload/payload.json              release 资产（带 zip 的 sha256 / 大小）
    out/payload/RARDS-payload-0.6.1.zip   release 资产（真正的差量）

zip 里除了差量条目，还带一份**同样内容的 payload.json**（没有 zip 段），
端上解压后先比对两份一致，再用里面的 sha256 验每个条目。

安全阀（都是踩过的坑）：差量条目必须「看起来是我们的」—— 我们的 dex、assets/、
res/ 图标、libkmod*.so、AndroidManifest.xml、resources.arsc；单条超过
--max-entry-mb（默认 24 MB）或者动了游戏自己的东西（libUnreal.so、大 pak）就
直接报错：那说明两边底包不是同一个官方包，这种情况只能发完整包。
"""

import argparse
import hashlib
import json
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(Path(__file__).resolve().parent))

MARKER = b"Lcom/xuewu/xards/ModManagerActivity;"
DEX_RE = re.compile(r"^classes(\d*)\.dex$", re.I)
SIG_RE = re.compile(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC|MF)$", re.I)
KMOD_LIB_RE = re.compile(r"^lib/[^/]+/libkmod[^/]*\.so$")
OUR_PACKAGE = "com.xuewu.xards"
FORMAT = 1
# zip 时间戳固定，同一份输入出同样的包（方便比对 sha256）
FIXED_DATE = (1980, 1, 1, 0, 0, 0)


def fail(msg):
    print("ERROR: " + str(msg), file=sys.stderr)
    raise SystemExit(1)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def looks_ours(name):
    """这个名字有没有可能属于我们（而不是游戏本体）。

    只用来**拒绝**过分的东西：真正的白名单是 diff 本身（没变就不会进包）。
    """
    if DEX_RE.match(name):
        return True
    if name in ("AndroidManifest.xml", "resources.arsc"):
        return True
    if name.startswith("assets/") or name.startswith("res/") or name.startswith("r/"):
        return True
    if KMOD_LIB_RE.match(name):
        return True
    return False


def manifest_attr(manifest, attr):
    """从二进制清单里读 manifest 元素的一个属性（字符串或整数都返回字符串）。"""
    import axml

    doc = axml.parse(manifest)
    for element in doc.elements:
        if element.name != "manifest":
            continue
        for a in element.attrs:
            if a.name != attr:
                continue
            if a.type == axml.TYPE_STRING:
                return doc.pool.get(a.data)
            return str(a.data)
    return ""


class Apk(object):
    def __init__(self, path):
        self.path = Path(path)
        if not self.path.is_file():
            fail("找不到 %s" % self.path)
        self.zip = zipfile.ZipFile(self.path)
        self.infos = {}
        for info in self.zip.infolist():
            if info.is_dir():
                continue
            self.infos[info.filename] = info
        self._manifest = None

    def read(self, name):
        info = self.infos[name]
        with self.zip.open(info) as f:
            return f.read()

    def manifest(self):
        if self._manifest is None:
            if "AndroidManifest.xml" not in self.infos:
                fail("%s 里没有 AndroidManifest.xml，不是 APK" % self.path)
            self._manifest = self.read("AndroidManifest.xml")
        return self._manifest

    def close(self):
        self.zip.close()


def diff(old, new, max_entry):
    """返回 (changed, deleted)：changed 是 [(name, bytes)]，deleted 是 [name]。"""
    changed = []
    deleted = []
    for name in sorted(old.infos):
        if SIG_RE.match(name):
            continue                      # 旧签名一律忽略（每版都不一样）
        if name not in new.infos:
            deleted.append(name)
    for name in sorted(new.infos):
        if SIG_RE.match(name):
            continue
        if name not in old.infos:
            changed.append(name)
            continue
        a = old.infos[name]
        b = new.infos[name]
        # CRC + 原始大小都一样就当作没变：1.2 GB 的包逐字节比对太慢，
        # 而且两边是同一个底包，只有我们自己改的那几个条目会动。
        if a.CRC != b.CRC or a.file_size != b.file_size:
            changed.append(name)

    for name in changed:
        size = new.infos[name].file_size
        if size > max_entry:
            fail("「%s」变了而且有 %.1f MB —— 两边底包不是同一个官方包？小包只能换我们自己的东西；"
                 "这种情况发完整包。" % (name, size / 1048576.0))
        if not looks_ours(name):
            fail("「%s」变了，但它看起来是游戏本体的文件（不是 dex / assets / res / libkmod），"
                 "小包不能动它。" % name)
        if DEX_RE.match(name):
            if MARKER not in new.read(name):
                fail("「%s」变了，里面却没有我们自己的类 —— 底包换了，只能发完整包。" % name)

    for name in deleted:
        if not looks_ours(name):
            fail("「%s」在新包里没了，但它看起来是游戏本体的文件 —— 底包换了，只能发完整包。" % name)

    return [(name, new.read(name)) for name in changed], deleted


def main(argv=None):
    parser = argparse.ArgumentParser(description="做 RARDS 自更新的小包（payload.zip + payload.json）")
    parser.add_argument("--from", dest="old", required=True, help="上一版 RARDS APK（用户已装的那一版）")
    parser.add_argument("--to", dest="new", required=True, help="这一版 RARDS APK")
    parser.add_argument("--version", required=True, help="这一版的 RARDS 版本号，如 0.6.1")
    parser.add_argument("--out", default=str(ROOT / "out" / "payload"), help="输出目录")
    parser.add_argument("--max-entry-mb", type=float, default=24.0, help="单条差量上限（MB）")
    parser.add_argument("--quiet", action="store_true")
    args = parser.parse_args(argv)

    version = args.version[1:] if args.version.startswith("v") else args.version
    if not re.match(r"^\d+\.\d+\.\d+$", version):
        fail("--version 要写成 x.y.z（拿到的是 %r）" % args.version)

    old = Apk(args.old)
    new = Apk(args.new)
    try:
        package = manifest_attr(new.manifest(), "package")
        if package != OUR_PACKAGE:
            fail("%s 的包名是 %r，不是 %s —— 拿官方包来做小包了？" % (new.path, package, OUR_PACKAGE))
        old_package = manifest_attr(old.manifest(), "package")
        if old_package != OUR_PACKAGE:
            fail("%s 的包名是 %r，不是 %s —— --from 要给上一版 RARDS 的包" %
                 (old.path, old_package, OUR_PACKAGE))
        base = manifest_attr(new.manifest(), "versionName")
        old_base = manifest_attr(old.manifest(), "versionName")
        if old_base and base and old_base != base:
            fail("两边的底包版本不一样（%s vs %s）：小包只能在同一官方包上换文件。" %
                 (old_base, base))

        changed, deleted = diff(old, new, int(args.max_entry_mb * 1048576))
        if not changed and not deleted:
            fail("两个包一模一样，没有差量")

        files = [{"name": name, "size": len(data), "sha256": sha256(data)}
                 for name, data in changed]
        total = sum(f["size"] for f in files)
        inner = {
            "format": FORMAT,
            "app": "RARDS",
            "version": version,
            "base": base,
            "package": package,
            "files": files,
            "deletes": deleted,
            "bytes": total,
        }
        inner_text = json.dumps(inner, ensure_ascii=False, indent=2, sort_keys=True) + "\n"

        out_dir = Path(args.out)
        out_dir.mkdir(parents=True, exist_ok=True)
        zip_name = "RARDS-payload-%s.zip" % version
        zip_path = out_dir / zip_name
        if zip_path.exists():
            zip_path.unlink()

        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED, allowZip64=False) as z:
            info = zipfile.ZipInfo("payload.json", date_time=FIXED_DATE)
            info.compress_type = zipfile.ZIP_STORED
            info.external_attr = 0o644 << 16
            z.writestr(info, inner_text)
            for (name, data) in changed:
                info = zipfile.ZipInfo(name, date_time=FIXED_DATE)
                # .so 已经是压过的，再 deflate 只会让解压更慢
                info.compress_type = zipfile.ZIP_STORED if name.endswith(".so") else zipfile.ZIP_DEFLATED
                info.external_attr = 0o644 << 16
                z.writestr(info, data)

        zip_bytes = zip_path.read_bytes()
        outer = dict(inner)
        outer["zip"] = {
            "name": zip_name,
            "size": len(zip_bytes),
            "sha256": sha256(zip_bytes),
        }
        outer_text = json.dumps(outer, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
        json_path = out_dir / "payload.json"
        json_path.write_text(outer_text, encoding="utf-8")

        if not args.quiet:
            print("底包        %s（%s）" % (base or "?", package))
            print("版本        %s  ← %s" % (version, Path(args.old).name))
            print("换了 %d 个文件，删了 %d 个，原始 %.2f MB" %
                  (len(files), len(deleted), total / 1048576.0))
            for f in files:
                print("  %-28s %8.1f KB" % (f["name"], f["size"] / 1024.0))
            for name in deleted:
                print("  -%-27s （删掉）" % name)
            print("小包        %s  %.2f MB  sha256 %s" %
                  (zip_name, len(zip_bytes) / 1048576.0, outer["zip"]["sha256"]))
            print("清单        %s" % json_path)
        return 0
    finally:
        old.close()
        new.close()


if __name__ == "__main__":
    sys.exit(main())
