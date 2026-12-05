#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把底包的应用图标换掉 —— 连自适应图标（adaptive-icon）一起处理。

    python tools/patch-icon.py --apk build/tmp/RARDS-base.apk --icon assets/icon/rards.png
    # 只打印要替换的条目名（make-apk.ps1 用这个喂给 repack.py --put）
    python tools/patch-icon.py --apk build/tmp/RARDS-base.apk --print-entry
    # 出完包回头验一下图标真的换了（比 SHA-256）
    python tools/patch-icon.py --verify out/RARDS-kmod-dev.apk --icon assets/icon/rards.png

原理：清单里 `android:icon` 是个资源 id。老一点的是直接指 `res/xx.png`；新一点的是
自适应图标 `res/xx.xml`，里面用 `android:drawable` 再指到真正的前景 / 背景图。
不管哪种，最后都落到一张**普通文件**上 —— 把那个文件换掉就行，
`resources.arsc` 一个字节都不用动（我们也没法重建它）。

所以这个脚本干的事就是：清单 → 图标资源 id → `aapt2 dump resources` 查文件 →
（如果是自适应图标 XML 就再往下钻一层）→ 打印出要替换的条目名。
"""
import argparse
import hashlib
import os
import re
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)

import axml   # noqa: E402

MANIFEST_ENTRY = "AndroidManifest.xml"
ATTR_ID_ICON = 0x01010002
ATTR_ID_DRAWABLE = 0x01010199
ADAPTIVE_ICON = "adaptive-icon"
DEFAULT_AAPT2 = r"E:\Android\Sdk\build-tools\36.0.0\aapt2.exe"

_RESOURCE_RE = re.compile(r"^\s*resource (0x[0-9a-fA-F]{8})\s+(\S+)\s*$")
_FILE_RE = re.compile(r"^\s*\([^)]*\)\s+\(file\)\s+(\S+)\s+type=(\w+)\s*$")


def find_aapt2(explicit):
    if explicit and os.path.isfile(explicit):
        return explicit
    env = os.environ.get("AAPT2")
    if env and os.path.isfile(env):
        return env
    if os.path.isfile(DEFAULT_AAPT2):
        return DEFAULT_AAPT2
    # 退一步：在 PATH 里找
    from shutil import which
    found = which("aapt2") or which("aapt2.exe")
    if found:
        return found
    raise SystemExit("找不到 aapt2，用 --aapt2 指定，或设环境变量 AAPT2")


def resource_files(apk, aapt2, resid):
    """用 aapt2 的资源表 dump 查一个资源 id 落在哪些文件上。返回 [文件名]。"""
    out = subprocess.run([aapt2, "dump", "resources", apk],
                         stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if out.returncode != 0:
        raise SystemExit("aapt2 dump resources 失败")
    text = out.stdout.decode("utf-8", "replace")
    want = "0x%08x" % resid
    files = []
    inside = False
    for line in text.splitlines():
        m = _RESOURCE_RE.match(line)
        if m:
            inside = (m.group(1).lower() == want)
            continue
        if not inside:
            continue
        f = _FILE_RE.match(line)
        if f:
            files.append(f.group(1))
    return files


def manifest_icon(data):
    """清单里 <application android:icon> 指向的资源 id；没有就 None。"""
    doc = axml.parse(data)
    application = next(doc.root.iter_children("application"), None)
    if application is None:
        return None
    attr = application.find_attr(resid=ATTR_ID_ICON)
    if attr is None or attr.type != axml.TYPE_REFERENCE:
        return None
    return attr.data


def icon_entries(apk, aapt2=os.environ.get("AAPT2")):
    """算出「换图标要替换哪几个 APK 条目」。"""
    aapt2 = find_aapt2(aapt2)
    with zipfile.ZipFile(apk) as zf:
        manifest = zf.read(MANIFEST_ENTRY)
        names = set(zf.namelist())
    resid = manifest_icon(manifest)
    if resid is None:
        raise SystemExit("清单里没有 android:icon（或者不是资源引用），没法换图标")

    files = resource_files(apk, aapt2, resid)
    if not files:
        raise SystemExit("资源 0x%08x 找不到对应的文件" % resid)

    pngs = [f for f in files if f.lower().endswith(".png")]
    xmls = [f for f in files if f.lower().endswith(".xml")]

    # 自适应图标：XML 里 background / foreground / monochrome 各指一个 drawable
    for xml_entry in xmls:
        with zipfile.ZipFile(apk) as zf:
            try:
                doc = axml.parse(zf.read(xml_entry))
            except Exception:
                continue
        if doc.root.name != ADAPTIVE_ICON:
            continue
        layers = {}
        for child in doc.root.children:
            attr = child.find_attr(resid=ATTR_ID_DRAWABLE)
            if attr is not None and attr.type == axml.TYPE_REFERENCE:
                layers[child.name] = attr.data
        # 有前景就换前景（背景通常是纯色/底图），否则换背景
        order = [n for n in ("foreground", "background", "monochrome") if n in layers]
        for layer in order:
            got = resource_files(apk, aapt2, layers[layer])
            got_png = [f for f in got if f.lower().endswith(".png")]
            if got_png:
                return got_png
        raise SystemExit("自适应图标 %s 的图层都不是 PNG（矢量？），没法直接换" % xml_entry)

    if pngs:
        return pngs
    raise SystemExit("图标资源不是 PNG：%s" % (files,))


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main(argv=None):
    parser = argparse.ArgumentParser(description="换底包的应用图标")
    parser.add_argument("--apk", required=True, help="底包（或出好的包）")
    parser.add_argument("--icon", default=os.path.join(ROOT, "assets", "icon", "rards.png"),
                        help="图标 PNG（1080×1080 最好）")
    parser.add_argument("--aapt2", default=None, help="aapt2 路径")
    parser.add_argument("--print-entry", action="store_true",
                        help="只打印要替换的条目名（一行一个），给 repack.py --put 用")
    parser.add_argument("--verify", action="store_true",
                        help="验包里那张图是不是 --icon 的内容")
    args = parser.parse_args(argv)

    if not os.path.isfile(args.apk):
        raise SystemExit("找不到包: " + args.apk)
    entries = icon_entries(args.apk, args.aapt2)

    if args.print_entry:
        for entry in entries:
            print(entry)
        return 0

    if args.verify:
        want = sha256(args.icon)
        with zipfile.ZipFile(args.apk) as zf:
            bad = []
            for entry in entries:
                got = hashlib.sha256(zf.read(entry)).hexdigest()
                if got != want:
                    bad.append(entry)
        if bad:
            raise SystemExit("图标没换进去: %s" % ", ".join(bad))
        print("图标 OK：%s（%s）" % (", ".join(entries), os.path.basename(args.icon)))
        return 0

    print("图标条目: %s" % ", ".join(entries))
    print("用：repack.py --put %s=%s:deflate" % (entries[0], args.icon))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
