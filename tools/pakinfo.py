#!/usr/bin/env python3
"""读 UE pak 的索引（只读 footer + 索引区，不碰资源数据）。

用途：
  - 校验：magic / 版本 / 索引偏移 / 索引 SHA1 / 是否是异常包
  - 详情：文件数、索引大小、是否加密、资源路径列表（冲突检测要用）

用法: python tools/pakinfo.py <a.pak> [b.pak ...]
"""

import hashlib
import json
import struct
import sys

MAGIC = struct.pack("<I", 0x5A6F12E1)
MAGIC_VAL = 0x5A6F12E1
MAX_TAIL = 4096
KNOWN_SUFFIXES = (
    b".uasset", b".uexp", b".ubulk", b".umap", b".locres", b".json",
    b".ini", b".csv", b".uplugin", b".png", b".wav", b".bnk", b".uexp",
)


def read_footer(data):
    """在文件尾部找 FPakInfo，返回 dict 或抛异常。"""
    size = len(data)
    tail_start = max(0, size - MAX_TAIL)
    pos = data.rfind(MAGIC, tail_start)
    if pos < 0:
        raise ValueError("找不到 pak 尾部特征（不是 pak，或者被截断）")

    version, = struct.unpack_from("<i", data, pos + 4)
    index_off, index_size = struct.unpack_from("<qq", data, pos + 8)
    index_hash = data[pos + 24:pos + 44]

    if version < 1 or version > 12:
        raise ValueError("版本号异常: %d" % version)
    if index_off < 0 or index_size < 0 or index_off + index_size > pos:
        raise ValueError("索引区间越界: off=%d size=%d tail=%d" % (index_off, index_size, pos))

    # v7+ 的 footer 前面是 16 字节 GUID + 1 字节加密标志 + 压缩方法数组
    encrypted = False
    if version >= 4 and pos >= 1:
        encrypted = data[pos - 1] != 0

    return {
        "version": version,
        "indexOffset": index_off,
        "indexSize": index_size,
        "indexHash": index_hash.hex(),
        "encrypted": encrypted,
        "footerAt": pos,
        "footerGap": size - pos,
    }


def read_string(blob, pos):
    """读一个 UE FString；返回 (字符串, 新位置) 或 (None, pos)。"""
    if pos + 4 > len(blob):
        return None, pos
    length, = struct.unpack_from("<i", blob, pos)
    if length == 0:
        return "", pos + 4
    if length > 0 and pos + 4 + length <= len(blob):
        raw = blob[pos + 4:pos + 4 + length]
        if raw.endswith(b"\x00"):
            try:
                text = raw[:-1].decode("utf-8")
                if all(32 <= ord(c) < 127 for c in text):
                    return text, pos + 4 + length
            except UnicodeDecodeError:
                pass
    return None, pos


def scan_paths(blob):
    """从索引区里把「目录 + 文件名」串起来。

    v10+ 的索引把路径拆成目录表和文件名表，结构比较绕；
    这里按 FString 顺序扫，遇到以 / 结尾的当作当前目录，遇到资源后缀的当作文件。
    """
    paths = []
    directory = ""
    pos = 0
    while pos < len(blob) - 4:
        text, newpos = read_string(blob, pos)
        if text is None:
            pos += 1
            continue
        pos = newpos
        if not text:
            continue
        if text.endswith("/"):
            directory = text
            continue
        low = text.lower().encode("utf-8", "replace")
        if low.endswith(KNOWN_SUFFIXES):
            paths.append(directory + text)
    return paths


def analyze(path):
    with open(path, "rb") as fh:
        data = fh.read()

    info = read_footer(data)
    blob = data[info["indexOffset"]:info["indexOffset"] + info["indexSize"]]

    # 索引 SHA1 校验：只算索引那几 MB，不读资源
    sha1 = hashlib.sha1(blob).hexdigest()
    info["indexHashOk"] = (sha1 == info["indexHash"])

    # 目录索引可能落在声明区间之外，多扫一段（到 footer 为止）
    wide = data[info["indexOffset"]:info["footerAt"]]
    paths = scan_paths(wide)

    info["fileCount"] = len(paths)
    info["paths"] = paths
    info["size"] = len(data)
    return info


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    out = []
    for path in argv[1:]:
        try:
            info = analyze(path)
            summary = {
                "pak": path.split("\\")[-1].split("/")[-1],
                "version": info["version"],
                "encrypted": info["encrypted"],
                "indexHashOk": info["indexHashOk"],
                "indexSize": info["indexSize"],
                "fileCount": info["fileCount"],
                "size": info["size"],
                "sample": info["paths"][:5],
            }
            out.append(summary)
            print(json.dumps(summary, ensure_ascii=False))
        except Exception as exc:
            print(json.dumps({"pak": path, "error": str(exc)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
