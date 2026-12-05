#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把两份 ``aapt2 dump xmltree`` 文本归一化后比对。

归一化 = 去掉 ``(line=N)`` 行号 + 折叠空白 + 丢掉空行；除此之外一个字符都不动，
所以「完全一致」就意味着两份清单在 aapt2 眼里结构、属性、取值、顺序全都相同。

用法：

    python tools/javatest/normalize_aapt2.py <java-dump.txt> <python-dump.txt>

退出码 0 = 等价；1 = 有差异（打印前 40 行 unified diff）。
"""

import difflib
import re
import sys

_LINE_NO = re.compile(r"\(line=\d+\)")
_WHITESPACE = re.compile(r"\s+")


def normalize(path):
    """读一份 dump，返回归一化后的行列表。"""
    lines = []
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        for raw in fh:
            text = _LINE_NO.sub("", raw)
            text = _WHITESPACE.sub(" ", text).strip()
            if text:
                lines.append(text)
    return lines


def main(argv):
    if len(argv) != 3:
        print("用法：python tools/javatest/normalize_aapt2.py <java-dump> <python-dump>")
        return 2
    left = normalize(argv[1])
    right = normalize(argv[2])
    if left == right:
        print("aapt2 xmltree 归一化后完全一致：%d 行（已去掉 line= 与空白）" % len(left))
        return 0
    print("有差异：java %d 行 / python %d 行" % (len(left), len(right)))
    for index, line in enumerate(difflib.unified_diff(left, right, "java", "python",
                                                      lineterm="", n=1)):
        print(line)
        if index >= 40:
            print("……（只显示前 40 行）")
            break
    return 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
