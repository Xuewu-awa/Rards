#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AxmlEdit.java 桌面自测的「Python 参考产物」生成器。

Java 版必须和桌面流水线（tools/inject.py + tools/patch-manifest.py）产出同样的清单，
所以比对用的参考字节一律由**现成的 Python 实现**生成，本脚本只做两件机械活：

1. 从 ``temp/axml-java/base.apk``（``python tools/inject.py --src kards.apk
   --out temp/axml-java/base.apk`` 的产物）里抽出清单 → ``manifest-ref1.xml``，
   对应 Java 的 ``editManifest`` 这一步；
2. 在 ``manifest-ref.xml``（``python tools/patch-manifest.py --apk
   temp/axml-java/base.apk --out temp/axml-java/manifest-ref.xml`` 的产物）后面
   补一条 ``<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES"/>``
   → ``manifest-ref2.xml``，对应 Java 的 ``addPermission``（axml.py 里没有这个函数，
   这里用它的 ``_build_start_element`` 原语按同样的位置/行号插进去）。

用法（在仓库根目录）：

    python tools/inject.py --src kards.apk --out temp/axml-java/base.apk
    python tools/patch-manifest.py --apk temp/axml-java/base.apk --out temp/axml-java/manifest-ref.xml
    python tools/javatest/make_reference.py

产物都在 ``temp/axml-java/`` 下；缺哪个输入就只跳过对应的那一步并提示。
"""

import importlib.util
import os
import struct
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, os.path.join(ROOT, "tools"))

import axml   # noqa: E402

MANIFEST_ENTRY = "AndroidManifest.xml"
OUT_DIR = os.path.join(ROOT, "temp", "axml-java")
BASE_APK = os.path.join(OUT_DIR, "base.apk")
REF0_PATH = os.path.join(OUT_DIR, "manifest-ref0.xml")
REF1_PATH = os.path.join(OUT_DIR, "manifest-ref1.xml")
REF_PATH = os.path.join(OUT_DIR, "manifest-ref.xml")
REF2_PATH = os.path.join(OUT_DIR, "manifest-ref2.xml")
INSTALL_PERMISSION = "android.permission.REQUEST_INSTALL_PACKAGES"

# 官方清单（editManifest 那一步的输入）
SRC_APK = os.path.join(ROOT, "kards.apk")
OFFICIAL_MANIFEST = os.path.join(ROOT, "build", "axml-test", "official-AndroidManifest.xml")
PACKAGE = "com.xuewu.xards"
ACTIVITY = "com.xuewu.xards.ModManagerActivity"
LABEL = "RARDS"
SPLASH = "com.epicgames.unreal.SplashActivity"

# UTF-8 字符串池变体（tools/axml_test.py 的产物）与它的两份参考
UTF8_INPUT = os.path.join(ROOT, "build", "axml-test", "edited-utf8-AndroidManifest.xml")
UTF8_RENAME_PATH = os.path.join(OUT_DIR, "manifest-utf8-ref-rename.xml")
UTF8_PATCHED_PATH = os.path.join(OUT_DIR, "manifest-utf8-ref-patched.xml")
OLD_PACKAGE = "com.android1939.kardsapk"
NEW_PACKAGE = "com.xuewu.xards"


def extract_ref0():
    """官方清单 → axml.edit_manifest → manifest-ref0.xml（对应 Java 的 editManifest 一步）。"""
    if os.path.isfile(SRC_APK):
        with zipfile.ZipFile(SRC_APK) as zf:
            official = zf.read(MANIFEST_ENTRY)
    elif os.path.isfile(OFFICIAL_MANIFEST):
        with open(OFFICIAL_MANIFEST, "rb") as fh:
            official = fh.read()
    else:
        print("[skip] 找不到 kards.apk / official-AndroidManifest.xml")
        return False
    edited = axml.edit_manifest(official, package=PACKAGE,
                                activity={"name": ACTIVITY, "label": LABEL},
                                strip_launcher_from=SPLASH)
    with open(REF0_PATH, "wb") as fh:
        fh.write(edited)
    print("[ok]   manifest-ref0.xml（editManifest 参考）：%d → %d 字节"
          % (len(official), len(edited)))
    return True


def extract_ref1():
    """base.apk 里的清单 = inject.py 的 edit_manifest + 改名字符串产物。"""
    if not os.path.isfile(BASE_APK):
        print("[skip] 没有 %s（先跑 tools/inject.py）" % BASE_APK)
        return False
    with zipfile.ZipFile(BASE_APK) as zf:
        data = zf.read(MANIFEST_ENTRY)
    with open(REF1_PATH, "wb") as fh:
        fh.write(data)
    print("[ok]   manifest-ref1.xml（editManifest + replaceStrings 参考）：%d 字节" % len(data))
    return True


def add_install_permission(data):
    """按 AxmlEdit.addPermission 的做法补一条 uses-permission（已存在就原样返回）。"""
    doc = axml.parse(data)
    pool = doc.pool
    for element in doc.elements:
        if element.name == "uses-permission" and \
                element.android_string(pool, resid=axml.ATTR_ID_NAME) == INSTALL_PERMISSION:
            return data
    application = next(doc.root.iter_children("application"), None)
    if application is None:
        raise SystemExit("清单里没有 <application>，无法插 uses-permission")

    tag_index = pool.find("uses-permission")
    if tag_index < 0:
        tag_index = pool.add("uses-permission")
    name_index = doc.resmap_index(axml.ATTR_ID_NAME)
    if name_index < 0:                      # 官方清单里有，这里只做兜底
        pool.add("name")
        name_index = pool.count - 1
    ns = pool.find(axml.ANDROID_NS_URI)
    if ns < 0:
        raise SystemExit("字符串池里没有 android 命名空间 URI")
    value_index = pool.add(INSTALL_PERMISSION)

    chunk = axml._build_start_element(
        tag_index, application.line,
        [(ns, name_index, value_index, axml.TYPE_STRING, value_index)])
    # AXML 里 <uses-permission .../> 也是「起始块 + 结束块」一对，不能只插起始块
    chunk += axml._build_end_element(tag_index, application.line)
    edits = [(pool.start, pool.start + pool.size, pool.build()),
             (application.start, application.start, chunk)]
    result = axml._apply_edits(data, edits)
    # 根块 size 声明整份文件长度，这里是唯一需要重算的地方
    return result[:4] + struct.pack("<I", len(result)) + result[8:]


def make_ref2():
    """patch-manifest.py 的产物 + uses-permission = Java 最终产物的参考。"""
    if not os.path.isfile(REF_PATH):
        print("[skip] 没有 %s（先跑 tools/patch-manifest.py）" % REF_PATH)
        return False
    with open(REF_PATH, "rb") as fh:
        data = fh.read()
    result = add_install_permission(data)
    with open(REF2_PATH, "wb") as fh:
        fh.write(result)
    print("[ok]   manifest-ref2.xml（+ %s）：%d → %d 字节"
          % (INSTALL_PERMISSION, len(data), len(result)))
    return True


def make_utf8_refs():
    """UTF-8 字符串池变体：先改名、再跑 patch-manifest 的 patch()，两份都留作参考。

    tools/patch-manifest.py 的文件名带连字符，不能直接 import，用 importlib 按路径加载。
    """
    if not os.path.isfile(UTF8_INPUT):
        print("[skip] 没有 %s（先跑 python tools/axml_test.py）" % UTF8_INPUT)
        return False
    spec = importlib.util.spec_from_file_location(
        "patch_manifest", os.path.join(ROOT, "tools", "patch-manifest.py"))
    patch_manifest = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(patch_manifest)

    with open(UTF8_INPUT, "rb") as fh:
        data = fh.read()
    classes = axml.component_class_names(data)
    mapping = {}
    for value in axml.parse(data).pool.strings:
        if not value.startswith(OLD_PACKAGE + ".") or value in classes:
            continue
        mapping[value] = NEW_PACKAGE + value[len(OLD_PACKAGE):]
    renamed = axml.replace_strings(data, mapping) if mapping else data
    with open(UTF8_RENAME_PATH, "wb") as fh:
        fh.write(renamed)
    print("[ok]   manifest-utf8-ref-rename.xml（UTF-8 池改名）：%d → %d 字节"
          % (len(data), len(renamed)))

    patched, steps = patch_manifest.patch(renamed)
    with open(UTF8_PATCHED_PATH, "wb") as fh:
        fh.write(patched)
    print("[ok]   manifest-utf8-ref-patched.xml（UTF-8 池 patch）：%d → %d 字节（%s）"
          % (len(renamed), len(patched), "、".join(steps) or "无改动"))
    return True


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    print("Python : %s" % sys.version.split()[0])
    print("aapt2 参考实现：tools/axml.py")
    extract_ref0()
    extract_ref1()
    make_ref2()
    make_utf8_refs()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
