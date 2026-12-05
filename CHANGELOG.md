# 更新日志

> 界面里的「设置 → 更新日志」读的是 `assets/changelog.json`；这份 Markdown 是给仓库 / 发布页看的，
> 两边内容保持一致。版本号：RARDS 自己用 `KmodStore.RARDS_VERSION`，不跟游戏版本走。

## V0.6.1 · 2026-12-05

**RARDS 自己也能端内更新了：小包换文件，几 MB 就够**

- **RARDS 自更新（P0-5）**：只从 GitHub release 下几 MB 的**小包**（`payload.json` +
  `RARDS-payload-x.y.z.zip`），用它换掉已装包里我们自己的文件（dex / manager.html /
  changelog / libkmod*.so / 清单 / arsc），再用同一把 testkey 重签，交给系统安装器。
  游戏数据（pak / libUnreal.so）**一个字节都不动** —— 不用再为改个界面重下 1.2 GB。
- **只检测，不偷偷装**：启动后 12 小时一次静默检查，有新版才弹「RARDS x.y.z 可用」
  （点过「稍后」的那一版不再弹）；真正下载 / 换文件 / 安装要用户点「现在更新」。
- **更新页拆成两块**：上面是「RARDS 本体」（检查 / 更新 / 取消 + 小包大小），
  下面是「游戏包（KARDS）」——官方强制更新那条路没变：下整包、注入、重签、安装。
- 发布源接上 `Xuewu-awa/Rards`；`tools/make-payload.py` 出小包，
  `tools/release.ps1` 一次把 APK / 小包 / payload.json / 校验值全发出去。
- 顺手修掉 `KmodStore.RARDS_VERSION` 一直停在 0.5.0 的问题（界面上会显示错版本号）。

## V0.6.0 · 2026-12-05

**PLAN 收尾：端内更新、发现页、详情页**

- **端内更新（P0-3）**：手机上下官方包 → 改清单 → 换名字 / 图标 → 重签 → 交给系统安装器，
  全程不用电脑。断点续传、峰值空间检查、失败只删临时文件；签名还是 AOSP testkey，
  所以能覆盖安装、模组和 pak 都不动。
- **发现页（P1-5）**：接 kmod 官方索引 `kmod-index`，按 sha256 校验后安装 / 更新。
- **模组详情独立成页（P2-1）**；pak 冲突下钻（P1-1）、逐文件深度校验（P1-2）。
- `.kmod` 里带的 pak 会显示「包含 N 个 pak」，并提示更新会覆盖（P1-3）。
- **平板 / 横屏两栏（P2-2）**：启动器不再锁竖屏，宽屏下模组 / 设置 / 更新日志都是两栏。
- **更新日志进界面（P2-3）**；RARDS 自己的发布源接上 `RardsBuild.RELEASE_API`。
- **清死代码（C-1）**：14 个没人调的 JS 桥、旧 Paks 目录扫描、作弊扫描、旧导出流程全部删除
  （约 2500 行）。

## V0.5.0 · 2026-12-05

**官方底包 + 拆进程 + 竖屏 Niko OS**

- 底包从渠道包换成官方 `kards.apk`（1.61.27596），出包走 `tools/inject.py` → `tools/make-apk.ps1`。
- 启动器和游戏拆进程（`:launcher` / 主进程）：游戏闪退 1 秒内回到启动器，WebView 状态不丢。
- 「打开方式」「分享到 RARDS」补齐 VIEW ×2 + SEND（无类型 intent 也能命中）。
- 图标换成戴帽子的蓝 Niko；应用名在 `resources.arsc` 里换成 RARDS。
- 强调色灯黄 → 月光青；空响误重打、开关换位、原文件名、pak 换序全部修好。

## V0.4.2 · 2026-12-04

**外部打开 + 收集齐文件类型**

- 外部打开认 `.kmod` / `.zip` / `.pak` / `.xip`，后缀不可靠时按内容认。
- 整合包（`.xip`）解出来逐个装进 `kmod/paks`，并追加 `pak-order.txt`。
- 装载页支持进度；装完自动收起并刷新列表。

## V0.4.1 · 2026-12-03

**内嵌 kmod 0.4.1**

- kmod 0.4.1 由 `BootstrapActivity` 在游戏进程里加载（`SplashActivity` 之前）。
- 模组 / pak / 状态 / 日志 / 崩溃记录统一放到 `Android/media/<包名>/kmod/`。
- 崩溃归因、隔离、安全模式、导出日志；点叉才清记录。

---

更早的横屏版本（V0.2 ~ V0.4，带校验码）见 [docs/更新日志-旧版.md](docs/更新日志-旧版.md)。
