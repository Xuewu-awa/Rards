#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""官方 APK → RARDS 底包（只改清单，不塞我们自己的东西）。

    python tools/inject.py --src kards.apk --out build/tmp/RARDS-base.apk
    python tools/inject.py --src kards.apk --out build/tmp/RARDS-base.apk --dry-run

做的事（都是幂等的，重复跑不会改坏）：

1. 改包名：``com.android1939.kardsapk`` → ``com.xuewu.xards``
   （只改 ``<manifest package>``，``resources.arsc`` 和权限名都不动 —— 这是刻意的，
   见 PLAN 里「aapt2 badging 能过，但别用 aapt2 重新出包」）；
2. 在 ``<application>`` 首位插入启动器 Activity（label、主题照抄官方 SplashActivity）；
3. 删掉 ``SplashActivity`` 上带 MAIN + LAUNCHER 的 ``<intent-filter>``，桌面图标让给启动器。

除这三处以外，其余条目**逐字节搬运**（走 ``tools/repack.py``，1.2 GB 也是磁盘速度）。

底包还要再跑一遍 ``tools/make-apk.ps1``：塞 ``classes2.dex`` / assets / ``libkmod*.so``，
补 SEND + 拆进程（``tools/patch-manifest.py``），对齐、签名。

所以整条流水线是：

    官方 kards.apk
      └─ tools/inject.py ──→ build/tmp/RARDS-base.apk        （清单注入，只改清单）
           └─ tools/make-apk.ps1 ──→ out/RARDS-<版本>.apk     （我们的代码 + 签名）

``--dry-run`` 只打印「会做什么、官方版本是多少」，不写文件。
"""

import argparse
import os
import struct
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)

import axml    # noqa: E402

MANIFEST_ENTRY = "AndroidManifest.xml"
DEFAULT_SRC = os.path.join(ROOT, "kards.apk")
DEFAULT_PACKAGE = "com.xuewu.xards"
DEFAULT_ACTIVITY = "com.xuewu.xards.ModManagerActivity"
DEFAULT_LABEL = "RARDS"
DEFAULT_STRIP = "com.epicgames.unreal.SplashActivity"
DEFAULT_URL = "https://res-apkrds.kards.com.cn/download/cbd/kards.apk"

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/126.0 Safari/537.36")

# 远端探测用到的 zip 常量
_EOCD_SIG = b"PK\x05\x06"
_CDH_SIG = 0x02014B50


# --------------------------------------------------------------------------
# 远端版本探测：只下几 KB，不动 1.2 GB
# --------------------------------------------------------------------------

def _http(url, range_header):
    """按 Range 取一段，返回 (bytes, headers)。CDN 不认 HEAD，所以一律用 Range + 206。"""
    request = urllib.request.Request(url, headers={"Range": range_header, "User-Agent": UA})
    with urllib.request.urlopen(request, timeout=60) as resp:
        return resp.read(), resp.headers


def probe_remote_version(url, manifest_entry=MANIFEST_ENTRY):
    """从远端 APK 里读出清单版本，**只下 3 小段**：

    1. 尾部 64 KB → EOCD（顺便从 Content-Range 拿到总长度）
    2. 中央目录（约 50 KB）→ 找清单条目的偏移 / 压缩方式 / 压缩大小
    3. 清单那一段（约 25 KB）→ 解压 → 解析 AXML

    返回 dict：size / last_modified / etag / package / version_name / version_code。
    """
    tail, tail_headers = _http(url, "bytes=-65536")
    content_range = tail_headers.get("Content-Range") or ""
    if "/" not in content_range:
        raise SystemExit("远端不支持 Range（拿不到总长度）：%r" % content_range)
    total = int(content_range.rsplit("/", 1)[1])

    pos = tail.rfind(_EOCD_SIG)
    if pos < 0:
        raise SystemExit("远端不是 zip：尾部找不到 EOCD")
    count, cd_size, cd_off = struct.unpack_from("<HII", tail, pos + 10)
    if count == 0xFFFF or cd_size == 0xFFFFFFFF or cd_off == 0xFFFFFFFF:
        raise SystemExit("不支持 zip64")

    central, _ = _http(url, "bytes=%d-%d" % (cd_off, cd_off + cd_size - 1))
    if len(central) != cd_size:
        raise SystemExit("中央目录没下全（%d/%d 字节）" % (len(central), cd_size))

    entry = None
    cursor = 0
    for _ in range(count):
        if cursor + 46 > len(central):
            break
        sig = struct.unpack_from("<I", central, cursor)[0]
        if sig != _CDH_SIG:
            raise SystemExit("中央目录损坏（@%d）" % cursor)
        (_sig, _vmade, _vneed, _flags, method, _t, _d, _crc, csize, _usize,
         nlen, xlen, clen, _disk, _iattr, _eattr, local_off) = \
            struct.unpack_from("<IHHHHHHIIIHHHHHII", central, cursor)
        name = central[cursor + 46:cursor + 46 + nlen].decode("utf-8", "replace")
        if name == manifest_entry:
            entry = {"method": method, "csize": csize, "local": local_off}
            break
        cursor += 46 + nlen + xlen + clen
    if entry is None:
        raise SystemExit("远端包里没有 %s" % manifest_entry)

    # 本地头 + 数据一次取回（csize 已知，多要 1 KB 用来跳过文件名/扩展区）
    span_start = entry["local"]
    span_end = span_start + 30 + 1024 + entry["csize"] - 1
    span, _ = _http(url, "bytes=%d-%d" % (span_start, span_end))
    if span[:4] != b"PK\x03\x04":
        raise SystemExit("本地文件头损坏（@%d）" % span_start)
    nlen, xlen = struct.unpack_from("<HH", span, 26)
    data_start = 30 + nlen + xlen
    body = span[data_start:data_start + entry["csize"]]
    manifest = zlib.decompress(body, -15) if entry["method"] == 8 else body

    info = describe_manifest(manifest)
    info.update({
        "size": total,
        "last_modified": tail_headers.get("Last-Modified"),
        "etag": tail_headers.get("ETag"),
    })
    return info


def probe_main(args):
    remote = probe_remote_version(args.probe)
    print("远端   : %s" % args.probe)
    print("         %.1f MB，最后修改 %s"
          % (remote["size"] / 1048576, remote["last_modified"] or "?"))
    print("         包名 %s，版本 %s (versionCode %s)"
          % (remote["package"], remote["version_name"], remote["version_code"]))
    if remote["etag"]:
        print("         ETag %s" % remote["etag"])

    if not os.path.isfile(args.src):
        return 0
    with zipfile.ZipFile(args.src) as zf:
        local = describe_manifest(zf.read(MANIFEST_ENTRY))
    print("本地   : %s" % os.path.basename(args.src))
    print("         包名 %s，版本 %s (versionCode %s)"
          % (local["package"], local["version_name"], local["version_code"]))

    if (local["version_code"], local["version_name"]) == \
            (remote["version_code"], remote["version_name"]):
        print("\n结论   : 一致 —— 本地就是最新官方包。")
    else:
        print("\n结论   : **官方有新版本**（本地 %s / remote %s），该重新注入了。"
              % (local["version_name"], remote["version_name"]))
    return 0



def describe_manifest(data):
    """从 AXML 里读包名 / 版本，返回 dict（读不出来的字段给 None）。"""
    doc = axml.parse(data)
    pool = doc.pool
    info = {"package": None, "version_name": None, "version_code": None,
            "activities": []}

    pkg = doc.root.find_attr(name="package")
    if pkg is not None and pkg.type == axml.TYPE_STRING:
        info["package"] = pool.get(pkg.data)

    name_attr = doc.root.find_attr(name="versionName")
    if name_attr is not None and name_attr.type == axml.TYPE_STRING:
        info["version_name"] = pool.get(name_attr.data)

    code_attr = doc.root.find_attr(name="versionCode")
    if code_attr is not None:
        info["version_code"] = code_attr.data

    for element in doc.elements:
        if element.name != "activity":
            continue
        value = element.android_string(pool, resid=axml.ATTR_ID_NAME)
        if value:
            info["activities"].append(value)
    return info


JAVA_PATH = os.path.join("build", "gen", "com", "xuewu", "xards", "OfficialPackage.java")

JAVA_TEMPLATE = """package com.xuewu.xards;

/**
 * 底包指纹 —— **由 tools/inject.py 生成，别手改**。
 *
 * <p>源：官方 %(version_name)s（versionCode %(version_code)d）。
 *
 * <p>手机上下不了 1.2 GB，所以「官方有没有更新」只能比远端读得到的两个指纹：
 * 包总长度和 ETag（腾讯 COS 按分片算的，包一变就变）。检查逻辑在 UpdateCheck.java。
 */
final class OfficialPackage {
    static final String URL = "%(url)s";
    static final String VERSION_NAME = "%(version_name)s";
    static final int VERSION_CODE = %(version_code)d;
    /** 官方 APK 的总字节数（HTTP Range 的 Content-Range 尾部） */
    static final long SIZE = %(size)dL;
    /** 官方 APK 的 ETag（去掉引号） */
    static final String ETAG = "%(etag)s";
    static final String LAST_MODIFIED = "%(last_modified)s";

    private OfficialPackage() {
    }
}
"""


def write_java(info, url, path=None):
    """把底包指纹写成 Java 常量，编译进 APK（P0-4 的版本比较基准）。"""
    path = path or os.path.join(ROOT, JAVA_PATH)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    body = JAVA_TEMPLATE % {
        "url": url,
        "version_name": info.get("version_name") or "?",
        "version_code": int(info.get("version_code") or 0),
        "size": int(info.get("size") or 0),
        "etag": (info.get("etag") or "").strip('"').replace('\\', '\\\\').replace('"', '\\"'),
        "last_modified": (info.get("last_modified") or "").replace('"', '\\"'),
    }
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(body)
    return path


def dex_names(names):
    """清单里已有的 classes*.dex，按编号排好。"""
    found = []
    for name in names:
        if not (name.startswith("classes") and name.endswith(".dex")):
            continue
        digits = name[len("classes"):-len(".dex")]
        if digits == "":
            found.append((2, name))
        elif digits.isdigit():
            found.append((int(digits), name))
    found.sort()
    return found


def main(argv=None):
    parser = argparse.ArgumentParser(description="官方 APK → RARDS 底包")
    parser.add_argument("--src", default=DEFAULT_SRC, help="官方 APK")
    parser.add_argument("--out", default=os.path.join(ROOT, "build", "tmp", "RARDS-base.apk"))
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--activity", default=DEFAULT_ACTIVITY)
    parser.add_argument("--label", default=DEFAULT_LABEL)
    parser.add_argument("--strip-launcher-from", default=DEFAULT_STRIP)
    parser.add_argument("--dry-run", action="store_true", help="只看会做什么，不写文件")
    parser.add_argument("--probe", nargs="?", const=DEFAULT_URL, default=None,
                        metavar="URL",
                        help="只检查远端官方包版本（默认官方下载地址），不注入")
    parser.add_argument("--official-url", default=DEFAULT_URL,
                        help="写进 Java 常量的官方下载地址（运行时用它查更新）")
    args = parser.parse_args(argv)
    args.url_for_fingerprint = args.official_url

    if args.probe:
        return probe_main(args)

    if not os.path.isfile(args.src):
        raise SystemExit("找不到官方包: " + args.src)

    with zipfile.ZipFile(args.src) as zf:
        manifest = zf.read(MANIFEST_ENTRY)
        names = zf.namelist()

    before = describe_manifest(manifest)
    print("官方包 : %s（%.1f MB，%d 个条目）"
          % (os.path.basename(args.src), os.path.getsize(args.src) / 1048576, len(names)))
    print("版本   : %s (versionCode %s)"
          % (before["version_name"] or "?", before["version_code"]))
    print("原包名 : %s" % (before["package"] or "?"))
    print("dex    : %s" % (", ".join(n for _, n in dex_names(names)) or "无"))

    actions = []
    if before["package"] == args.package and args.activity in before["activities"]:
        print("\n这份包已经注入过了（包名和启动器都对），清单不动。")
        result = manifest
    else:
        result = axml.edit_manifest(manifest, package=args.package,
                                    activity={"name": args.activity, "label": args.label},
                                    strip_launcher_from=args.strip_launcher_from)
        actions.append("包名 %s → %s" % (before["package"], args.package))
        actions.append("插入启动器 %s（label=%s）" % (args.activity, args.label))
        actions.append("摘掉 %s 的 MAIN/LAUNCHER" % args.strip_launcher_from)

        # 跟着包名走的字符串也要改：权限名 / provider authority 不改的话，
        # 和官方原包（com.android1939.kardsapk）同时安装会
        # INSTALL_FAILED_DUPLICATE_PERMISSION / DUPLICATE_PROVIDER_AUTHORITY。
        # 组件类名不能动：dex 里的类名还是老的。
        old_pkg = before["package"] or ""
        renamed = {}
        if old_pkg and old_pkg != args.package:
            classes = axml.component_class_names(result)
            for value in axml.parse(result).pool.strings:
                if not value.startswith(old_pkg + "."):
                    continue
                if value in classes:
                    continue
                renamed[value] = args.package + value[len(old_pkg):]
        if renamed:
            result = axml.replace_strings(result, renamed)
            actions.append("跟着包名改名 %d 个字符串（权限 / authority）" % len(renamed))

        print("\n会做：")
        for action in actions:
            print("  · " + action)
        for old, new in sorted(renamed.items()):
            print("      %s → %s" % (old, new))
        print("  清单 %d → %d 字节" % (len(manifest), len(result)))

    after = describe_manifest(result)
    print("\n注入后 : package=%s，启动器=%s，Activity 共 %d 个"
          % (after["package"], "有" if args.activity in after["activities"] else "缺",
             len(after["activities"])))
    if args.package != after["package"] or args.activity not in after["activities"]:
        raise SystemExit("自检失败：注入结果不对")

    if args.dry_run:
        print("\n--dry-run：不写文件。")
        return 0

    if result == manifest:
        # 清单没变，仍然搬一遍，让输出永远是一份可用的底包
        pass

    tmp_dir = os.path.dirname(os.path.abspath(args.out))
    os.makedirs(tmp_dir, exist_ok=True)
    fd, manifest_path = tempfile.mkstemp(suffix=".xml", dir=tmp_dir)
    os.close(fd)
    try:
        with open(manifest_path, "wb") as fh:
            fh.write(result)
        cmd = [sys.executable, os.path.join(HERE, "repack.py"),
               "--src", args.src, "--out", args.out,
               "--put", "%s=%s:deflate" % (MANIFEST_ENTRY, manifest_path),
               "--drop-signatures"]
        print("\n重打包：%s" % os.path.basename(os.path.join(HERE, "repack.py")))
        code = subprocess.call(cmd)
        if code != 0:
            raise SystemExit("repack.py 失败（退出码 %d）" % code)
    finally:
        if os.path.exists(manifest_path):
            os.remove(manifest_path)

    with zipfile.ZipFile(args.out) as zf:
        written = zf.read(MANIFEST_ENTRY)
        out_count = len(zf.namelist())
    check = describe_manifest(written)
    if written != result or check["package"] != args.package:
        raise SystemExit("自检失败：写出来的清单和预期不一致")
    print("底包   : %s（%d 个条目，清单 %d 字节）"
          % (args.out, out_count, len(written)))

    # 底包指纹 → Java 常量（P0-4 的版本比较基准）。总长度取本地文件大小，
    # ETag 拿不到就留空（运行时只比大小）。
    fingerprint = dict(before)
    fingerprint["size"] = os.path.getsize(args.src)
    if not fingerprint.get("last_modified"):
        try:
            remote = probe_remote_version(args.url_for_fingerprint or DEFAULT_URL)
            fingerprint["last_modified"] = remote.get("last_modified")
            fingerprint["etag"] = remote.get("etag")
        except Exception as exc:      # 没网也要能出包
            print("（取远端指纹失败，出包照常：%s）" % exc)
    java_path = write_java(fingerprint, args.url_for_fingerprint or DEFAULT_URL)
    print("指纹   : %s（%s，%d 字节）"
          % (os.path.relpath(java_path, ROOT), fingerprint.get("version_name"),
             fingerprint["size"]))

    print("\n下一步：pwsh -File tools/make-apk.ps1 -Base %s -Out out/RARDS-%s.apk"
          % (os.path.relpath(args.out, ROOT).replace("\\", "/"),
             (before["version_name"] or "dev").replace(" ", "-")))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
