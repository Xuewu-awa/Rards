#!/usr/bin/env python3
"""APK 重打包：已有条目按字节复制（不重新压缩），只替换/新增需要的那几个。

KARDS 的 APK 有 1.2 GB，其中 99% 是已存储（stored）的 main.obb.png。用普通的
zip 库重打包会把它整个读进内存或重新压缩，慢且容易爆内存。这个脚本直接搬运
本地文件头的原始字节区间，1.2 GB 的包也是磁盘速度。

用法示例：

  python tools/repack.py \
      --src  RARDS_1.61.27596.apk.1 \
      --out  out/RARDS-test.apk \
      --replace classes2.dex=build/classes2.dex:deflate \
      --add lib/arm64-v8a/libkmod.so=third_party/kmod/0.3.0/arm64-v8a/libkmod.so:store \
      --add lib/arm64-v8a/libkmodcore.so=third_party/kmod/0.3.0/arm64-v8a/libkmodcore.so:store \
      --drop-signatures

`--replace` 的条目必须已存在；`--add` 的条目必须不存在；
`--put` 两者皆可（有就替换、没有就新增）—— 从任意底包出包时用它最省事。
签名文件（META-INF/*.SF|RSA|DSA|EC|MF）用 --drop-signatures 删掉，交给 apksigner 重新签。
"""

import argparse
import os
import struct
import sys
import zlib

EOCD_SIG = 0x06054B50
CDH_SIG = 0x02014B50
LFH_SIG = 0x04034B50

SIG_ENTRY_SUFFIXES = (".SF", ".RSA", ".DSA", ".EC", ".MF")


class Entry:
    __slots__ = ("name", "flags", "method", "mtime", "mdate", "crc", "csize",
                 "usize", "local_off", "int_attr", "ext_attr", "cd_raw")

    def __str__(self):
        return "%-52s method=%d %10d B" % (self.name, self.method, self.usize)


def read_eocd(f):
    """返回 (entry_count, cd_size, cd_offset)。"""
    f.seek(0, os.SEEK_END)
    total = f.tell()
    tail_len = min(total, 66000)
    f.seek(total - tail_len)
    tail = f.read(tail_len)
    pos = tail.rfind(struct.pack("<I", EOCD_SIG))
    if pos < 0:
        raise SystemExit("不是 zip：找不到 EOCD")
    count, cd_size, cd_off = struct.unpack_from("<HII", tail, pos + 10)
    if count == 0xFFFF or cd_size == 0xFFFFFFFF or cd_off == 0xFFFFFFFF:
        raise SystemExit("不支持 zip64")
    return count, cd_size, cd_off


def read_central(f, count, cd_off):
    entries = []
    f.seek(cd_off)
    for _ in range(count):
        head = f.read(46)
        if len(head) != 46:
            raise SystemExit("中央目录被截断")
        (sig, _vmade, _vneed, flags, method, mtime, mdate, crc, csize, usize,
         nlen, xlen, clen, _disk, int_attr, ext_attr, local_off) = struct.unpack("<IHHHHHHIIIHHHHHII", head)
        if sig != CDH_SIG:
            raise SystemExit("中央目录损坏")
        raw = head + f.read(nlen + xlen + clen)
        e = Entry()
        e.name = raw[46:46 + nlen].decode("utf-8", "surrogateescape")
        e.flags, e.method, e.mtime, e.mdate = flags, method, mtime, mdate
        e.crc, e.csize, e.usize = crc, csize, usize
        e.local_off, e.int_attr, e.ext_attr = local_off, int_attr, ext_attr
        e.cd_raw = raw
        entries.append(e)
    return entries


def entry_end(f, e):
    """从本地文件头算出这个条目真实结束位置（含 data descriptor，不含对齐填充）。

    不能用「下一个条目的偏移」来推断：APK 签名块（v2/v3）夹在最后一个条目和中央
    目录之间，按后者算会把它一起搬进新包，签完就成坏包。
    """
    f.seek(e.local_off)
    head = f.read(30)
    if len(head) != 30:
        raise SystemExit("本地文件头被截断: " + e.name)
    sig, _ver, flags, _method, _t, _d, _crc, csize, _usize, nlen, xlen = \
        struct.unpack("<IHHHHHIIIHH", head)
    if sig != LFH_SIG:
        raise SystemExit("本地文件头损坏: " + e.name)
    data_start = e.local_off + 30 + nlen + xlen
    size = csize or e.csize
    end = data_start + size
    if flags & 0x08:  # data descriptor
        f.seek(end)
        tail = f.read(4)
        end += 16 if tail == struct.pack("<I", 0x08074B50) else 12
    return end


def span_map(f, entries):
    """每个条目在文件里的原始字节区间 [local_off, end)，原样搬运。"""
    spans = {}
    for e in entries:
        end = entry_end(f, e)
        if end < e.local_off:
            raise SystemExit("条目偏移异常: " + e.name)
        spans[id(e)] = (e.local_off, end)
    return spans


def build_local_header(name, method, crc, csize, usize, mtime, mdate):
    name_b = name.encode("utf-8")
    return struct.pack("<IHHHHHIIIHH", LFH_SIG, 20, 0x800, method, mtime, mdate,
                       crc, csize, usize, len(name_b), 0) + name_b


def build_cd_record(name, method, crc, csize, usize, mtime, mdate, local_off,
                    int_attr=0, ext_attr=0):
    name_b = name.encode("utf-8")
    return struct.pack("<IHHHHHHIIIHHHHHII", CDH_SIG, 0x031E, 20, 0x800, method,
                       mtime, mdate, crc, csize, usize, len(name_b), 0, 0, 0,
                       int_attr, ext_attr, local_off) + name_b


def parse_spec(spec, must_exist):
    if "=" not in spec:
        raise SystemExit("参数格式错误，应为 条目=文件[:store|:deflate]：" + spec)
    name, rest = spec.split("=", 1)
    method = "deflate"
    if rest.endswith(":store"):
        method, rest = "store", rest[:-6]
    elif rest.endswith(":deflate"):
        method, rest = "deflate", rest[:-8]
    path = rest
    if not os.path.isfile(path):
        raise SystemExit("找不到文件: " + path)
    return name.strip("/"), path, method


def compress_file(path, method, level=6):
    with open(path, "rb") as fh:
        data = fh.read()
    crc = zlib.crc32(data) & 0xFFFFFFFF
    if method == "store":
        return data, crc, len(data), len(data), 0
    comp = zlib.compressobj(level, zlib.DEFLATED, -15)
    body = comp.compress(data) + comp.flush()
    return body, crc, len(body), len(data), 8


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--replace", action="append", default=[])
    ap.add_argument("--add", action="append", default=[])
    ap.add_argument("--put", action="append", default=[],
                    help="放进去：条目已存在就替换，不存在就新增")
    ap.add_argument("--drop", action="append", default=[], help="要删除的条目名")
    ap.add_argument("--drop-signatures", action="store_true")
    ap.add_argument("--list", action="store_true", help="只列出条目，不写文件")
    args = ap.parse_args()

    with open(args.src, "rb") as src:
        count, cd_size, cd_off = read_eocd(src)
        entries = read_central(src, count, cd_off)

        if args.list:
            for e in entries:
                print(e)
            return 0

        spans = span_map(src, entries)

        replaced = {name: (path, method) for name, path, method in
                    (parse_spec(s, True) for s in args.replace)}
        added = {name: (path, method) for name, path, method in
                 (parse_spec(s, False) for s in args.add)}
        put = {name: (path, method) for name, path, method in
               (parse_spec(s, False) for s in args.put)}
        dropped = set(args.drop)

        existing = {e.name for e in entries}
        for name in replaced:
            if name not in existing:
                raise SystemExit("--replace 的条目不存在: " + name)
        for name in added:
            if name in existing:
                raise SystemExit("--add 的条目已存在: " + name)
        for name in put:
            if name in added or name in replaced:
                raise SystemExit("--put 和 --add/--replace 重复: " + name)
            if name in existing:
                replaced[name] = put[name]
            else:
                added[name] = put[name]

        os.makedirs(os.path.dirname(os.path.abspath(args.out)) or ".", exist_ok=True)

        new_cd = bytearray()
        written = 0
        n_out = 0

        def emit_copied(e):
            nonlocal written, n_out
            start, end = spans[id(e)]
            new_off = written
            src.seek(start)
            left = end - start
            while left > 0:
                chunk = src.read(min(1 << 20, left))
                if not chunk:
                    raise SystemExit("源文件被截断: " + e.name)
                out.write(chunk)
                left -= len(chunk)
                written += len(chunk)
            rec = bytearray(e.cd_raw)
            struct.pack_into("<I", rec, 42, new_off)
            new_cd.extend(rec)
            n_out += 1

        def emit_new(name, path, method):
            nonlocal written, n_out
            body, crc, csize, usize, method_id = compress_file(path, method)
            hdr = build_local_header(name, method_id, crc, csize, usize, 0, 0x21)
            out.write(hdr)
            out.write(body)
            new_cd.extend(build_cd_record(name, method_id, crc, csize, usize, 0, 0x21,
                                          written))
            written += len(hdr) + len(body)
            n_out += 1

        with open(args.out, "wb") as out:
            for e in entries:
                if args.drop_signatures and e.name.startswith("META-INF/") and \
                        e.name.endswith(SIG_ENTRY_SUFFIXES):
                    continue
                if e.name in dropped:
                    continue
                if e.name in replaced:
                    path, method = replaced[e.name]
                    emit_new(e.name, path, method)
                    continue
                emit_copied(e)

            for name in added:
                path, method = added[name]
                emit_new(name, path, method)

            cd_start = written
            out.write(new_cd)
            written += len(new_cd)
            eocd = struct.pack("<IHHHHIIH", EOCD_SIG, 0, 0, n_out, n_out,
                               len(new_cd), cd_start, 0)
            out.write(eocd)

    print("写出 %s：%d 个条目，%.1f MB" % (args.out, n_out, os.path.getsize(args.out) / 1048576))
    return 0


if __name__ == "__main__":
    sys.exit(main())
