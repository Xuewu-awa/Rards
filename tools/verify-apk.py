#!/usr/bin/env python3
"""对比源 APK 和产物 APK，确认重打包没有丢东西。

用法: python tools/verify-apk.py <源.apk> <产物.apk>
"""

import hashlib
import os
import sys
import zipfile


def load(path):
    z = zipfile.ZipFile(path)
    return z, {i.filename: i for i in z.infolist()}


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    src_path, out_path = sys.argv[1], sys.argv[2]
    a, na = load(src_path)
    b, nb = load(out_path)

    print("源  %-52s %8.1f MB  %d 条" % (os.path.basename(src_path),
                                        os.path.getsize(src_path) / 1048576, len(na)))
    print("产物 %-52s %8.1f MB  %d 条" % (os.path.basename(out_path),
                                         os.path.getsize(out_path) / 1048576, len(nb)))
    print()

    only_src = sorted(set(na) - set(nb))
    only_out = sorted(set(nb) - set(na))
    print("只在源里 :", only_src if only_src else "（无）")
    print("只在产物里:", only_out if only_out else "（无）")

    tot_a = sum(i.compress_size for i in na.values())
    tot_b = sum(i.compress_size for i in nb.values())
    print("压缩数据总量: 源 %.1f MB / 产物 %.1f MB（差 %.1f MB）"
          % (tot_a / 1048576, tot_b / 1048576, (tot_a - tot_b) / 1048576))
    print("体积差（含对齐填充/签名块）: %.1f MB"
          % ((os.path.getsize(src_path) - os.path.getsize(out_path)) / 1048576))

    changed = []
    for name in sorted(set(na) & set(nb)):
        ia, ib = na[name], nb[name]
        if ia.file_size != ib.file_size or ia.CRC != ib.CRC:
            changed.append("%s: %d → %d B" % (name, ia.file_size, ib.file_size))
    print("\n内容有变化的条目:", changed if changed else "（无）")

    print("\n完整性:")
    print("  testzip:", b.testzip() or "ok")
    for name in ("classes2.dex", "lib/arm64-v8a/libkmod.so", "lib/arm64-v8a/libkmodcore.so"):
        if name not in nb:
            print("  缺失:", name)
            continue
        info = nb[name]
        data = b.read(name)
        print("  %-34s %10d B  method=%d  sha256=%s"
              % (name, info.file_size, info.compress_type,
                 hashlib.sha256(data).hexdigest()[:16]))
    if "classes2.dex" in nb:
        dex = b.read("classes2.dex")
        print("  dex 里有 loadKmodLoader :", b"loadKmodLoader" in dex)
        print("  dex 里有 kmod 日志文案  :", "libkmod.so 已加载".encode("utf-8") in dex)
    return 0


if __name__ == "__main__":
    sys.exit(main())
