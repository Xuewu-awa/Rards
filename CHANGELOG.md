# 更新日志

> 界面里的「设置 → 更新日志」读的是 `assets/changelog.json`；这份 Markdown 是给仓库 / 发布页看的，
> 两边内容保持一致。版本号：RARDS 自己用 `KmodStore.RARDS_VERSION`，不跟游戏版本走。

## V0.6.3 · 2026-12-06

**修好端内安装：系统安装器那一关**

- **真正的原因**：把 APK 交给 `PackageInstaller` 时，回执用的 `PendingIntent` 写成了
  `FLAG_IMMUTABLE`。安装结果（`EXTRA_STATUS` / `EXTRA_STATUS_MESSAGE` / 拉起确认界面的
  `EXTRA_INTENT`）是**系统**在发送时填进去的，IMMUTABLE 一律填不进来 —— 我们收到的永远是
  默认的 `status=1 / message=null`，看起来就是「安装失败」，而且**确认弹窗根本拉不起来**。
  改成 `FLAG_MUTABLE` 后就能收到 `STATUS_PENDING_USER_ACTION(-1)` 并拉起系统安装器了。
- **会话补上包名**：`SessionParams.setAppPackageName(getPackageName())`。自我更新必须说明
  「装的是哪个包」，否则 Android 12+/MIUI 按「装别人的包」处理。
- **1.2 GB 的会话写入挪到后台线程**：以前在 UI 线程上搬包，界面卡十几秒，MIUI 直接判
  「应用无响应」（`APP_SCOUT_HANG`）。
- **MIUI 的兜底**：MIUI 14 会把这种「自己更新自己」的确认界面**瞬间拒掉**
  （`INSTALL_FAILED_ABORTED: User rejected permissions`，45 ms 就返回）。这种情况自动改用
  系统安装器界面（`ACTION_VIEW` + `file://`，先把 VmPolicy 的 file URI 检查关掉），
  由用户在 MIUI 安装器里点「安装」—— 实测能装上。
- **安装结果有日志**：`安装结果 status=… message=…` 进 logcat 和调试面板；打印单里直接能看到
  是哪一步、哪条 `INSTALL_FAILED_*`。
- **临时文件有主了**：设置 → 更新 →「临时文件」显示 `update/` 的占用（超 512 MB 标黄），
  点一下清掉；装成功当场删产物，启动时把「已经装过的版本」留下的 1.2 GB 直接删。

> 0.6.1 / 0.6.2 装不上的用户，这一次要**手动装一次 0.6.3**（下载页的 APK 或 adb），
> 之后的版本就能在应用里自己更新了。

## V0.6.2 · 2026-12-06

**界面减法：检查更新回到设置里，发现进底栏**

- **不再为检查更新单独做一页**：设置里就两行 —— 「RARDS 更新」（本体 + 内嵌 kmod，一起换）
  和 「游戏更新」（KARDS 官方新包）。点一下就知道有没有新版，弹窗只负责说「有新版本」。
- **进度就地显示**：RARDS 更新时的下载 / 换文件 / 签名 / 安装进度，长在设置那块盘子里
  （进度条 + 一行细节 + 取消 + 日志尾），不再是「先去更新页再开始」。
- **被动检查**：每次打开应用查一次，之后**每 2 小时**再查一次（原来是 12 小时、且被
  `localStorage` 卡住）；点过「稍后」的那一版仍然不再弹。
- **模组发现进底栏**：首页 / 模组 / **发现** / 日志 / 设置，五个窗口平铺 —— 不用再翻到
  模组页顶部找那个小入口。
- **更新日志改成手写时间线**：V0.2 测试版到现在一版不落（含早期横屏版的 V0.2 – V0.4），
  不再照搬 GitHub release 说明；新版弹窗里的「这版更新了什么」也优先读这份。
- **关于里补上制作组**：制作 / UI、作者主页（bilibili）、特别感谢、开源地址；
  kmod 加载器那一行点一下会去问上游（上游有了也得等下一版 RARDS 出包）。
- 顺手：索引拉不到时多给一条 jsDelivr 兜底（`raw.githubusercontent.com` → `cdn.jsdelivr.net`
  → `gh-proxy.com`），发现页不再一断网就空着。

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
