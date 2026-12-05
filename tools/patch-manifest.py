# -*- coding: utf-8 -*-
"""把底包里的 AndroidManifest.xml 改成 RARDS 需要的形态，输出成独立文件。

用法（make-apk.ps1 会自己调）：

    python tools/patch-manifest.py --apk RARDS_1.61.27596.apk.1 --out build/tmp/AndroidManifest.xml

做三件事（都是幂等的，重复出包不会越加越多）：

1. **补 SEND intent-filter** —— 注入出来的清单只有 VIEW（文件管理器「打开方式」）。
   「分享到 RARDS」走 ACTION_SEND，必须在清单里声明。
2. **启动器挪进独立进程**（P0-1）—— ``ModManagerActivity`` 加
   ``android:process=":launcher"``。游戏崩在游戏进程里，启动器还能活着，
   系统会把启动器那个 task 切回前台，于是「闪退秒回启动器」。
3. **插入游戏进程入口** —— ``com.xuewu.xards.BootstrapActivity``（不带
   ``android:process``，跟着游戏的 SplashActivity 走主进程）。它在游戏 Activity
   之前把 libkmod.so 装进进程，然后再启动游戏。

只做这三处编辑，其余字节原样保留（axml 里每个函数都带自检）。
"""
import argparse
import os
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import axml   # noqa: E402

MANIFEST_ENTRY = "AndroidManifest.xml"
DEFAULT_ACTIVITY = "com.xuewu.xards.ModManagerActivity"
BOOTSTRAP_ACTIVITY = "com.xuewu.xards.BootstrapActivity"
LAUNCHER_PROCESS = ":launcher"


def patch(manifest, *, activity=DEFAULT_ACTIVITY, bootstrap=BOOTSTRAP_ACTIVITY,
          process_name=LAUNCHER_PROCESS):
    """对一份 AXML 清单做上面三件事，返回 (新字节, 做过的事)。"""
    steps = []
    result = manifest

    # 1a. 「打开方式」：带 MIME 的 VIEW（文件管理器按 MIME 查的时候靠这一条）
    view_filtered = axml.add_intent_filter(
        result,
        activity=activity,
        actions=[axml.VIEW_ACTION],
        categories=[axml.DEFAULT_CATEGORY, axml.BROWSABLE_CATEGORY],
        mime_types=["*/*"],
        schemes=["file", "content"],
    )
    if view_filtered != result:
        steps.append("补 VIEW（带 MIME）")
    result = view_filtered

    # 1b. 「打开方式」：不带 MIME 的 VIEW（MT 管理器 / QQ 发的就是这种无类型 intent，
    #     带 mimeType 的 filter 匹配不上它们 —— 这就是「打开方式里找不到 RARDS」的原因）
    plain_view = axml.add_intent_filter(
        result,
        activity=activity,
        actions=[axml.VIEW_ACTION],
        categories=[axml.DEFAULT_CATEGORY],
        mime_types=None,
        schemes=["file", "content"],
    )
    if plain_view != result:
        steps.append("补 VIEW（无 MIME）")
    result = plain_view

    # 1c. 分享到 RARDS
    filtered = axml.add_intent_filter(
        result,
        activity=activity,
        actions=[axml.SEND_ACTION],
        categories=[axml.DEFAULT_CATEGORY],
        mime_types=["*/*"],
    )
    if filtered != result:
        steps.append("补 SEND")
    result = filtered

    # 注：<application android:label> 不动。PackageParser 只认**资源 id**，
    # 写成字符串会让系统拿不到 label，退回显示类名（com.epicgames.unreal.GameApplication），
    # 比原来的 KARDS 更难看。桌面 / 多任务用的是活动 label，已经是 RARDS。

    # 2. 启动器独立进程 + 能转屏（0.6 起界面支持平板 / 横屏两栏，P2-2）
    #    configChanges 用普通整数（("int", ...)），不是资源引用：这里传的是位掩码。
    split = axml.set_activity_attrs(result, activity=activity,
                                    attrs={"process": process_name,
                                           "configChanges": ("int", 0x0FA0)})
    if split != result:
        steps.append("启动器 → %s 进程" % process_name)
    result = split

    # 3. 游戏进程的入口 Activity
    added = axml.add_activity(result, activity=bootstrap, attrs={"exported": False})
    if added != result:
        steps.append("插入 %s" % bootstrap.rsplit(".", 1)[-1])
    result = added

    # 4. 端内更新要装新包：PackageInstaller 需要这个权限（P0-3）
    with_permission = axml.add_permission(
        result, permission="android.permission.REQUEST_INSTALL_PACKAGES")
    if with_permission != result:
        steps.append("补安装权限")
    result = with_permission

    return result, steps


def main(argv=None):
    parser = argparse.ArgumentParser(description="给 RARDS 清单补 SEND + 拆进程")
    parser.add_argument("--apk", required=True, help="底包（已注入 RARDS 的 APK）")
    parser.add_argument("--out", required=True, help="输出的 AndroidManifest.xml")
    parser.add_argument("--activity", default=DEFAULT_ACTIVITY)
    parser.add_argument("--bootstrap", default=BOOTSTRAP_ACTIVITY)
    parser.add_argument("--process", default=LAUNCHER_PROCESS,
                        help="启动器所在进程名，默认 :launcher")
    args = parser.parse_args(argv)

    with zipfile.ZipFile(args.apk) as zf:
        data = zf.read(MANIFEST_ENTRY)

    result, steps = patch(data, activity=args.activity, bootstrap=args.bootstrap,
                          process_name=args.process)

    out_dir = os.path.dirname(os.path.abspath(args.out))
    if out_dir:
        os.makedirs(out_dir, exist_ok=True)
    with open(args.out, "wb") as fh:
        fh.write(result)

    if result == data:
        print("manifest: %d 字节（SEND / 进程拆分 / Bootstrap 都已就位，未改动）" % len(data))
    else:
        print("manifest: %d → %d 字节（%s）"
              % (len(data), len(result), "、".join(steps) or "无改动"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
