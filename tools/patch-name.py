#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""改应用名：直接换 `resources.arsc` 全局字符串池里的那个字符串。

    python tools/patch-name.py --apk build/tmp/RARDS-base.apk --out build/tmp/resources.arsc
    python tools/patch-name.py --verify out/RARDS-kmod-dev.apk      # 出完包验一下

为什么要动 arsc 而不是清单
--------------------------
`<application android:label>` 只能写**资源 id**：写成字符串（`label="RARDS"`）的话
`PackageParser` 只按 `labelRes` 读，读不到就退回显示类名
（`com.epicgames.unreal.GameApplication`），比原来的 KARDS 还难看。

那就把那个资源指向的**字符串本身**换掉：
- arsc 开头的全局字符串池格式和 AXML 的池一样（同一个 `StringPool`）；
- `KARDS` → `RARDS` 长度一样（都是 5 个 ASCII 字符），所以**编码后字节数不变**，
  可以原地改字节，池里所有偏移一个都不用动，只更新文件 CRC（repack 会算）。

所以这里只做「等长替换」；长度不等就报错退出（那要整池重建 + 修一堆偏移，不做）。
"""
import argparse
import os
import struct
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)

import axml   # noqa: E402

ARSC_ENTRY = "resources.arsc"
RES_TABLE = 0x0002
RES_TABLE_HEADER = 12


def load_pool(arsc):
    """返回 (StringPool, resTableHeaderSize)。校验头部是不是 ResTable。"""
    type_, header_size, size = struct.unpack_from("<HHI", arsc, 0)
    if type_ != RES_TABLE:
        raise SystemExit("不是 resources.arsc（type=%#06x）" % type_)
    if header_size < RES_TABLE_HEADER:
        raise SystemExit("ResTable 头长度异常：%d" % header_size)
    pool = axml.StringPool.parse(arsc, header_size)
    return pool, header_size


def find_hits(pool, needle):
    return [i for i, s in enumerate(pool.strings) if s == needle]


def patch(data, find, replace):
    """原地换字符串（等长）。返回 (新字节, 换了几个)。"""
    pool, header_size = load_pool(data)
    hits = find_hits(pool, find)
    if not hits:
        return data, 0
    if len(hits) > 4:
        raise SystemExit("池里有 %d 个 %r，太多了，怕误伤，先看看再说" % (len(hits), find))

    old_blob = axml._encode_string(find, pool.utf8)
    new_blob = axml._encode_string(replace, pool.utf8)
    if len(old_blob) != len(new_blob):
        raise SystemExit("长度不相等（%d vs %d 字节），这里只做原地等长替换"
                         % (len(old_blob), len(new_blob)))

    # 字符串数据区起点：池头里 stringsStart 字段（池偏移 + 24）
    strings_start = struct.unpack_from("<I", data, pool.start + 20)[0]
    out = bytearray(data)
    for index in hits:
        pos = pool.start + strings_start + pool.offsets[index]
        if bytes(out[pos:pos + len(old_blob)]) != old_blob:
            raise SystemExit("下标 %d 的字节对不上，池结构可能和想象的不一样" % index)
        out[pos:pos + len(new_blob)] = new_blob
    return bytes(out), len(hits)


def main(argv=None):
    parser = argparse.ArgumentParser(description="改 resources.arsc 里的应用名")
    parser.add_argument("--apk", required=True, help="底包（或出好的包）")
    parser.add_argument("--out", help="输出改好的 resources.arsc")
    parser.add_argument("--find", default="KARDS", help="要换掉的字符串（默认 KARDS）")
    parser.add_argument("--replace", default="RARDS", help="换成什么（默认 RARDS）")
    parser.add_argument("--verify", action="store_true", help="验包里那个字符串已经换了")
    args = parser.parse_args(argv)

    if not os.path.isfile(args.apk):
        raise SystemExit("找不到包: " + args.apk)
    with zipfile.ZipFile(args.apk) as zf:
        data = zf.read(ARSC_ENTRY)

    if args.verify:
        pool, _ = load_pool(data)
        old_left = find_hits(pool, args.find)
        new_have = find_hits(pool, args.replace)
        if old_left:
            raise SystemExit("名字还没换：池里还有 %d 个 %r" % (len(old_left), args.find))
        if not new_have:
            raise SystemExit("池里找不到 %r，可能换的不是这个字符串" % args.replace)
        print("应用名 OK：%r（下标 %s）" % (args.replace, new_have))
        return 0

    if not args.out:
        raise SystemExit("要么给 --out，要么加 --verify")
    patched, count = patch(data, args.find, args.replace)
    if count == 0:
        print("池里没有 %r，什么都没改" % args.find)
        return 0
    os.makedirs(os.path.dirname(os.path.abspath(args.out)) or ".", exist_ok=True)
    with open(args.out, "wb") as fh:
        fh.write(patched)
    print("%s: %r → %r，改了 %d 处（%d → %d 字节，偏移不变）"
          % (os.path.basename(args.out), args.find, args.replace, count,
             len(data), len(patched)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
