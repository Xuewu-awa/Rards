#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 `build/gen/com/xuewu/xards/RardsBuild.java`（出包时才有的常量）。

这些值依赖**这一版出包的环境**，不能写死在 src/ 里：

  * `ICON_ENTRIES`：官方包里哪几个条目是桌面图标（由 tools/patch-icon.py 查出来，
    自适应图标 / 直接 PNG 都可能有多个）。端内注入换图标时按这几个名字替换；
  * `RELEASE_REPO` / `RELEASE_API`：RARDS 自己的 GitHub 发布源。仓库没建时留空，
    设置页会老实说「没有发布源」，而不是假装「已是最新」。

用法（make-apk.ps1 会自己调）：

    python tools/gen-build-config.py --icon-entries res/I1.png
    python tools/gen-build-config.py --icon-entries res/I1.png,res/I2.png --release-repo owner/RARDS
"""

import argparse
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
DEFAULT_OUT = os.path.join(ROOT, "build", "gen", "com", "xuewu", "xards", "RardsBuild.java")

TEMPLATE = """package com.xuewu.xards;

/**
 * 出包时才知道的常量 —— **由 tools/gen-build-config.py 生成，别手改**。
 *
 * <p>图标条目：官方清单里 android:icon 指向的资源最终落到哪几个文件，由
 * tools/patch-icon.py 查出来；端内注入按这几个名字把图片换掉（resources.arsc 不动）。
 *
 * <p>发布源：RARDS 自己的 GitHub 仓库。留空表示「还没建仓库」，设置页会显示查不了。
 */
final class RardsBuild {
    /** 官方包里是桌面图标的条目名（可能多个；空数组 = 这一版没查出来） */
    static final String[] ICON_ENTRIES = {%(icons)s};

    /** RARDS 的 GitHub 仓库（owner/name）；空 = 没有发布源 */
    static final String RELEASE_REPO = "%(repo)s";

    /** GitHub latest release 接口；RELEASE_REPO 为空时是空串 */
    static final String RELEASE_API = %(api)s;

    private RardsBuild() {
    }
}
"""


def java_string(value):
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"'


def detect_icon_entries(apk, aapt2):
    """调 tools/patch-icon.py --print-entry，问官方包里图标落在哪几个条目上。"""
    cmd = [sys.executable, os.path.join(HERE, "patch-icon.py"),
           "--apk", apk, "--print-entry"]
    if aapt2:
        cmd += ["--aapt2", aapt2]
    out = subprocess.check_output(cmd, cwd=ROOT)
    text = out.decode("utf-8", "replace")
    entries = [line.strip() for line in text.splitlines() if line.strip()]
    return entries


def main(argv=None):
    parser = argparse.ArgumentParser(description="生成 RardsBuild.java")
    parser.add_argument("--icon-entries", default="",
                        help="逗号分隔的图标条目名（来自 patch-icon.py --print-entry）")
    parser.add_argument("--apk", default="",
                        help="官方底包；给了就自己查出图标条目（推荐）")
    parser.add_argument("--aapt2", default="", help="aapt2 路径（配合 --apk）")
    parser.add_argument("--release-repo", default="",
                        help="owner/name；留空表示没有发布源")
    parser.add_argument("--out", default=DEFAULT_OUT)
    args = parser.parse_args(argv)

    if args.apk:
        apk = args.apk if os.path.isabs(args.apk) else os.path.join(ROOT, args.apk)
        if not os.path.isfile(apk):
            raise SystemExit("找不到底包: " + apk)
        icons = detect_icon_entries(apk, args.aapt2 or None)
        if not icons:
            raise SystemExit("查不出图标条目（patch-icon.py 没输出）")
    else:
        icons = [x.strip() for x in args.icon_entries.split(",") if x.strip()]
        if not icons:
            icons = ["res/I1.png"]

    repo = args.release_repo.strip().strip("/")
    if repo and repo.count("/") != 1:
        raise SystemExit("--release-repo 要写成 owner/name：" + repo)

    if repo:
        api = java_string("https://api.github.com/repos/" + repo + "/releases/latest")
    else:
        api = '""'

    body = TEMPLATE % {
        "icons": ", ".join(java_string(x) for x in icons),
        "repo": repo,
        "api": api,
    }
    out = os.path.abspath(args.out)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(body)
    print("RardsBuild.java: %s（图标 %s；发布源 %s）"
          % (os.path.relpath(out, ROOT), ", ".join(icons) or "无", repo or "无"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
