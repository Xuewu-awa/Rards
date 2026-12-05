# RARDS 待办 / 收尾记录

> **2026-12-05：PLAN 里的项目做完了，0.6.0 出包；当天追加 P0-5（RARDS 小包自更新）→ 0.6.1。
> 2026-12-06：按用户挑刺把检查更新收回设置里、发现进底栏、关于加制作组、更新日志改手写 → 0.6.2。**
> 这份文件现在只留三样东西：做完的清单（含落在哪、怎么验的）、**只能在真机上确认的几项**、
> 以及踩过的坑和关键格式（附录 A/B/C，改代码前值得先看）。

---

## 0. 0.6.1 追加：两种更新（P0-5）

用户原话：「更新分成两个，一个是 RARDS 更新，一个是 KARDS 本体更新（那个强制更新）。
RARDS 更新我们只检测、弹页面，用户点了才弄一个新的安装包让他装；从 gh 仓库拿最新发行版，
替换旧版本的文件，出一个新包。KARDS 更新目前这个方法就挺好的。」

| 编号 | 事项 | 落在哪 | 怎么验的 |
|---|---|---|---|
| P0-5 | RARDS 自更新：只下几 MB 小包，换掉已装包里我们自己的文件，重签，交给系统安装器 | `RardsSelfUpdate`（下载校验 / 换条目 / 重签 / 验证）、`SelfUpdate`（release 资产列表 + `payload.json`）、`ZipIo.Writer.addAs`、`tools/make-payload.py`、`tools/release.ps1`、更新页 `#radsPlate` + `#radsModal` | 桌面端到端：0.6.0 + 小包 → 产物与整包 0.6.1 **逐条目一致**（名字 / 大小 / CRC 全绿），约 6 秒；`PayloadTest` 合成包 25 条 + 真包比对 7 条全绿（换 / 加 / 删 / 4096 对齐 / 4 种失败路径）；真机只剩 `PackageInstaller` 一步（§2） |

设计要点（详见 §1.5）：

- **只检测**：启动后 12 小时一次静默检查（`localStorage` 记时间），有新版才弹纸片；
  点过「稍后」的那一版不再弹。下载 / 换文件 / 安装都要用户点「现在更新」。
- **小包 = 两个 RARDS APK 的差量**：`make-payload.py --from 上一版 --to 这一版`，只收
  「看起来是我们的」条目（我们的 dex / `assets/` / `res/` / `libkmod*.so` / 清单 / arsc），
  单条 > 24 MB 或动了游戏本体（`libUnreal.so` / 大 pak）直接报错——那说明底包换了，只能发整包。
- **换文件不重压**：`addAs` 沿用已装包里那一条的压缩方式 / 时间戳，否则 `.so` 变成 deflate
  就不再是页面边界，`extractNativeLibs=false` 的包装不上。
- **游戏包那条路没动**：官方强制更新的处理方式维持「下 1.2 GB → 注入 → 重签 → 安装」。

---

## 0.5. 0.6.2：按用户挑刺重排界面

用户原话：「你给检查更新额外做了一个这个界面，我感觉非常没必要 —— 设置界面就已经有两个可以检查
更新的地方，应该是 kmod、应该是游戏本体。kmod 我们是捆绑 rards，两个是合为一体的，更新 rards
同时也会更新 kmod。保留之前两个按钮，一键检查更新，多简洁明了。然后被动更新：每次打开应用检查
更新（每两个小时检查一次）。其次就是没有模组发现界面。……关于界面加个关于制作组，可以参考旧版本
（远古版本）的内容；更新日志不要直接用 Gh 的，可以参考旧版本的更新日志板块。」

| 改动 | 落在哪 | 怎么验的 |
|---|---|---|
| 删掉「更新」页上的 RARDS 那一块，检查更新回到设置里两行（「RARDS 更新」= 本体 + 内嵌 kmod；「游戏更新」= KARDS 官方包） | `ui/app.html` 设置页 `#updatePlate`；`page-update` 只剩游戏包，改名「游戏更新」 | 无头自检：`dock-five` / `settings-two-checks` / `update-no-rads-plate`；`#setCheckKmod` 已不存在 |
| RARDS 更新的进度就地显示（进度条 + 细节 + 取消 + 日志尾），弹窗只负责说「有新版本」 | 设置页 `#radsProg`；`radsRender` 改看 `r.busy` / `r.prog`；弹窗「现在更新」→ `go('settings')` + `radsRun(true)` | `rads-inline-progress` / `rads-progress` / `rads-installed`；截图 `docs/screenshots/settings-progress.png` |
| 被动检查：每次打开应用一次，之后每 2 小时一次（去掉 12 小时 + `localStorage` 卡点） | `RADS_AUTO_MS = 2h`；`radsAutoCheck` 启动即查 + `setInterval`；开屏没关就 4 秒后再看 | 代码路径；真机看「冷启动 2–3 秒后查一次」 |
| 模组发现进底栏（五个窗口），索引加 jsDelivr 兜底 | `TABS` 加 `discover`；`#page-discover` 改成 tab 页；`Catalog.INDEX_URLS`（直连 → jsDelivr → gh-proxy） | `dock-five` / `discover-tab` / `discover-count`；`CatalogTest` 真索引 56 条全绿 |
| 更新日志改成手写时间线（V0.2 test 到现在，含早期横屏版），不再照搬 GitHub | `assets/changelog.json` 补到 15 条 + `section` 分隔；`renderChangelog` 画时间线；`build-ui.py` 把同一份 JSON 灌进 `FALLBACK_CHANGELOG`（预览也看真数据） | `changelog-page`（≥5 条）/ `changelog-old-section` / `changelog-date-cn` / `changelog-row`；截图 `docs/screenshots/changelog.png` |
| 关于里补制作组（制作 / UI、作者主页、特别感谢、开源地址）；kmod 上游检查挪到「关于」 | 设置页 `#setAuthorPage` / `#setRepo` / `#aboutKmodRow`；`checkSelfUpdate` 只查 kmod 上游 | `credits-rows`；点作者主页 / 开源地址走 `openInBrowser` |
| 新版弹窗的说明优先用包里那份手写日志 | `changelogNotes()`（`assets/changelog.json` 里这一版的 `title` + items），没有才退回 release 说明 | `rads-notes-local`（弹窗里出现「界面减法」） |
| 空响语料换新（用户新发的一份） | `assets/text`（65 行） | 设置页点空响能换句；`pickRandomLine` 不变 |

> 没动的：小包格式与流水线（`RardsSelfUpdate` / `make-payload.py`）、游戏包端内注入（P0-3）、
> `payload.json` 字段、签名钥匙。0.6.2 的小包只换 `classes2.dex` / `assets/manager.html` /
> `assets/changelog.json` / `assets/text` 这几项。

---

## 0.6. 0.6.3：修端内安装（真机复现 + 真因）

用户报「检查更新安装失败」。用连着的设备（Redmi 2312DRA50C / MIUI 14 / Android 14）复现，
一路查到真因：

| 现象 | 真因 | 修法 |
|---|---|---|
| 界面永远只收到「安装失败」，`status=1`、`message=null`，系统确认弹窗压根不出现 | 交给 `PackageInstaller` 的回执 `PendingIntent` 用了 `FLAG_IMMUTABLE`。安装结果（`EXTRA_STATUS` / `EXTRA_STATUS_MESSAGE` / 拉起确认界面的 `EXTRA_INTENT`）是**系统**发送时填的，IMMUTABLE 填不进去 → 我们永远拿到默认值 | 改 `FLAG_MUTABLE`（API 31+）。改完立刻收到 `STATUS_PENDING_USER_ACTION(-1)` |
| 收到 `-1` 后 MIUI 的确认界面 45 ms 就自己关掉，回 `INSTALL_FAILED_ABORTED: User rejected permissions` | MIUI 14 会瞬间拒掉「自己更新自己」的安装会话（`com.miui.packageInstaller.InstallStart`），不给用户点 | 自动兜底：改用系统安装器界面（`ACTION_VIEW` + `file://`，先关掉 VmPolicy 的 file URI 检查）。实测 MIUI 的 `NewInstallerPrepareActivity → InstallProgressActivity` 正常装完（`onInstallFinished success:0`） |
| 1.2 GB 写会话时界面卡十几秒，MIUI 报 `APP_SCOUT_HANG` | 会话写入跑在 UI 线程（`runOnUiThread`） | 整段搬到 `kmodExecutor`，每 256 MB 记一条调试日志 |
| 会话没写明装的是哪个包 | 没调 `SessionParams.setAppPackageName()` | 补上（自我更新必须说明归属） |
| `update/` 里堆着上次留下的 1.2 GB | 只有启动时「超过 6 小时才删」，装成功也不删 | 装成功当场删；启动时「文件版本 ≤ 当前版本」直接删；设置里加「临时文件」一行（占用 + 一键清，>512 MB 标黄） |

怎么验的：设备上 `adb install` 同一份自更新产物能装上（说明包没问题）→ 用临时 hook 走 App 内的
`installApk()` 复现 → 改一处验一次（`status=1` → `-1` → `-1` 后 45 ms 变 3 → 兜底后 MIUI 装完
`lastUpdateTime` 变了）。**桌面端到端（PayloadTest / LiveCheck）测不出这一类问题**——它只验包，
不验「系统安装器那一关」。

> 0.6.1 / 0.6.2 装不上的用户要手动装一次 0.6.3（下载页或 adb），之后应用里就能自己更新。

---

## 1. 0.6.0 做完了什么

| 编号 | 事项 | 落在哪 | 怎么验的 |
|---|---|---|---|
| P0-3 | 端内更新：官方包 → 改清单 / 换名字 / 图标 → 塞 dex 和 kmod → 重签 → 系统安装器 | `AxmlEdit` `ZipIo` `ResourceName` `RardsInjector` `RardsUpdater` `RardsKeys` `SigningKey`；更新页在 `page-update` | 桌面端到端：用**同一份 Java 注入器**把官方 `kards.apk` 注成 1.24 GB 的 RARDS 包，`apksigner verify` 通过；清单与 Python 流水线**逐字节一致**（27132 B）；`.so` 4096 对齐、`resources.arsc` 4 对齐；换图标 / 换名字 / 装权限 / 拆进程都在。见 §1.1 |
| P1-1 | 冲突下钻：谁和谁改了同一个资源 | `PakIndex` 全路径 + `KmodStore.scanJson` 的 `conflicts` / `conflictPaths`；详情页「冲突 N」→ 纸片列出路径 | 合成 v11 pak：两个包撞同一路径时 `conflictCount`/`conflictPaths` 正确；加密 / 坏包不误报 |
| P1-2 | 深度校验：逐文件哈希 / 加密 pak | `PakIndex.verify` + `KmodStore.verifyPak`；详情页「深度校验」 | 合成 v11 pak（3 文件 + 二级索引）：全对 → `fileHashOk=true`；改一个字节 → 精确指出 `Game/UI/Card.uexp`；索引加密 / 格式不认识都走「只校验索引哈希」的兜底 |
| P1-3 | `.kmod` 里带 pak 要显示 | `KmodStore` 的 `paks` / `pakCount` / `pakSource` / `pakNote`；详情页「包含 N 个 pak」 | 合成包：`mod.json` 声明的 + 包里实际找到的合并、去重；拿不到时 `pakCount=0` |
| P1-4 | 模组热重载 | **不假装能做**：`kmodReload` 只回「游戏内 设置 → Mods 点重载」 | 说明见 §1.2：`kmod.reload_mod` 是游戏进程里的 Lua API，启动器跨进程调不到；kmod 0.4.1 的 Mods 页本来就有逐模组 / 全部重载 |
| P1-5 | 接 kmod 的 GitHub 模组发现 | `Catalog`（纯 Java，自带 JSON 解析）；发现页 `page-discover`；`kmodCatalog` / `kmodCatalogInstall` | 真实索引：直连不通自动走 `gh-proxy.com`，拉到 3 个模组；真包 `card_art 0.2.0` 下载后 SHA-256 与索引一致；改坏 sha256 会拒绝并删文件；取消能停在半路 |
| P2-1 | 模组详情独立一页 | `page-detail` + `renderDetail()`；卡片本体点击进页 | 无头自检：详情打开 / 标题 / 校验按钮 / 不再在卡片里展开 |
| P2-2 | 平板 / 横屏两栏 | `style.css` 的 `@media (min-width:720px)`；启动器不再锁竖屏；清单加 `configChanges`（两边流水线都加） | 420 单栏、720+ 两栏（模组 / 发现卡片两列，设置 / 更新日志两栏，详情左信息右动作）；`configChanges=4000` 在成品清单里 |
| P2-3 | 版本、更新日志、Release 流程 | `RARDS_VERSION=0.6.0`；`CHANGELOG.md` + `assets/changelog.json` + 界面页；`RardsBuild.RELEASE_API`；`tools/release.ps1`、`docs/RELEASE.md` | 清单里能读到 `REQUEST_INSTALL_PACKAGES` / `configChanges`；更新日志页有 4 个版本；`-ReleaseRepo` 一填就编进 `RardsBuild` |
| C-1 | 清死代码 | `ModManagerActivity` 4793 → 约 2290 行 | 删了 14 个没人调的 JS 桥、旧 Paks 目录扫描、作弊扫描、旧导出流程、旧媒体 / 主题；编译通过、无头 38 条自检全 PASS（§1.3） |

### 1.1 P0-3 的验证细节（最重要的那条）

电脑上跑 `tools/javatest/InjectTest.java`，用的就是手机里那份 `RardsInjector`：

```
官方 kards.apk（1.2 GB，com.android1939.kardsapk 1.61.27596）
  → 改清单（包名 / 启动器 / VIEW×2 / SEND / :launcher / Bootstrap / 装权限 / configChanges）
  → resources.arsc 里 KARDS → RARDS（1 处，等长原地换）
  → 图标 res/I1.png ← 当前包那张
  → 塞 classes2.dex（从当前包装进来，不重复打包）/ assets / libkmod*.so / assets/sign
  → 重打包（不重新压缩，7 秒）
  → apksig v2+v3 签名（alignment preserved）
  → apksigner verify 通过
```

清单和 Python 流水线的产物**逐字节相同**（都是 27132 B）。`aapt2 dump badging`：
`package=com.xuewu.xards`、`launchable-activity=ModManagerActivity`、`REQUEST_INSTALL_PACKAGES` 在。

真正在手机上跑的时候，注入后面还有三步（电脑上测不了）：`update/` 里 1.2 GB 的断点下载、
`PackageInstaller` 会话、系统安装器确认。这三步的代码在 `RardsUpdater` / `installApk()`，
真机回归清单见 [TESTING.md](TESTING.md)「五·五」。

### 1.2 P1-4 为什么是「不假装」

`kmod.reload_mod(id)` / `kmod.reload_mods()` 是游戏进程里 Lua 那边的 API。RARDS 在 `:launcher` 进程，
跨进程没有共享 Lua 状态，也没有文件命令通道；kmod 0.4.1 的自带 Mods 页（游戏内 设置 → Mods）
本来就有「重载 / 全部重载」。

所以详情页的「重载」按钮只做一件事：告诉你**去哪儿**重载（游戏在跑 → 去游戏内点；没跑 → 下次进游戏就是新状态）。
写一个假接口（比如写个 `reload.request` 再宣称生效）会让人以为改了却什么都没发生，所以没做。

### 1.3 C-1 删了什么、没删什么

**删了**（`grep` 过全仓，JS 一处都没调）：

- 14 个桥：`installMod` `toggleMod` `deleteMod` `renameMod` `exportMods` `saveModOrder`
  `importVideo` `importAudio` `setVideoVolume` `setThemePreset` `deleteCheats`
  `deleteCheatWarningFile` `confirmInstall` `cancelInstall`（外加 `getSavedSettings`）；
- 旧 pak 路径：`getGamePakPath` / `getGamePakDir`、`scanPakModsLegacy`、`detectPakConflicts`、
  `sendModListToJs`、优先级文件名解析 / 生成；
- 作弊扫描：MD5 缓存、ASCII 关键字扫描、蓝图 / 可疑提示、`quarantine` 之外的旧删除逻辑；
- 旧安装 / 预览 / 导出整合包：`processFileInBackground`、`handleXipPackage`、`buildPackPreviewJson`、
  `exportModsToUri` 等；
- 旧媒体 / 主题：`MediaPlayer`、背景音乐、视频 / 音频导入、`themePreset` 偏好。

**没删**（还有用）：`switchToMain`（`loading.html` 调）、`exportDebugLog` / 导出日志、
`readAssetText`（更新日志）、`pickRandomLine`（空响）、外部打开 / 选择器安装、崩溃记录、看门狗、
`showInstallErrorDialog`（装载页超时和安装错误还在用）。

### 1.4 「等你拍板」三条的结论

| 问题 | 结论 | 理由 |
|---|---|---|
| 更新日志要不要搬进界面 | **搬了**：设置 → 更新日志，读 `assets/changelog.json` | 和 `CHANGELOG.md` 同源；读不到有内置兜底 |
| 游戏内 kmod 的 Mods 页要不要藏 | **不藏** | 在游戏里切模组是 kmod 的功能，藏了等于砍掉；并且要改 `libkmodcore.so` 里的明文 Lua，风险高、没法在真机上回归 |
| 正常退出游戏回启动器还是回桌面 | **回启动器**（维持现状） | 启动器留在 back stack；正常退出和崩溃走同一条 `onResume` 刷新链路，崩溃卡只在真有记录时弹 |

### 1.5 小包自更新的细节（P0-5）

**产物**（release 里多两个资产）：

```
payload.json                    几 KB，外壳 + zip 的 size/sha256 + 换哪些文件（含每个的 sha256）
RARDS-payload-<版本>.zip        几 MB，payload.json（内嵌，无 zip 段）+ 差量条目
```

**端上流水线**（`RardsSelfUpdate.apply`）：

```
读 release 资产 → 下 payload.json（几 KB）→ 判版本
  → 下小包（Catalog.download，sha256 校验、可取消、直连失败走 gh-proxy）
  → 校验小包内嵌 payload.json 与每个条目的 sha256
  → 打开 ApplicationInfo.sourceDir（已装的那个 APK，1.2 GB）
  → 逐条目：META-INF 丢掉 / 小包有的用 addAs 换 / deletes 跳过 / 其余原样 copy
  → 补上已装包里没有的新条目（.so 走 STORE，自动 4096 对齐）
  → apksig v2+v3 重签（同一把 testkey，alignment preserved）→ ApkVerifier + 读包名验证
  → PackageInstaller 会话 + 回执广播（和游戏包更新共用 installApk）
```

**几条硬规则**（都是踩出来的）：

| 规则 | 为什么 |
|---|---|
| 小包只能换「看起来是我们的」条目 | 换了游戏数据就是另一个底包，签名 / 大小都对不上；工具直接在出包时报错 |
| `base` 必须和已装包的 `versionName` 一致 | 官方出新包后，旧小包换出来的包会和游戏数据错配；拒绝并提示下整包 |
| 用 `addAs` 而不是 `add` | 条目在 APK 里的压缩方式 / 对齐必须沿用（`resources.arsc` STORE+4、`.so` STORE+4096） |
| 安装前后都不动 `update/` 以外的文件 | 失败只留临时文件，原安装一个字节不改 |
| 空间按 2 倍包体估 | 已装 1.2 GB + 新包 1.2 GB，签名前后是 apksig 自己管的两份 |

**为什么不让用户直接下完整 APK**：改一次界面就 1.2 GB，GitHub release 也扛不住；
差量只有 0.5 MB（0.6.0 → 0.6.1 实测：dex + manager.html + changelog.json）。

### 1.6 发布源与出包

- 仓库：`Xuewu-awa/Rards`（`https://github.com/Xuewu-awa/Rards`），出包时
  `build.ps1 -ReleaseRepo Xuewu-awa/Rards` 把 `RELEASE_API` 写进 `RardsBuild`；
  `release.ps1` 的 `-Repo` 默认就是这个值。
- `release.ps1 -Version x.y.z` 会：出包 → SHA-256 → 自动找 `out/RARDS-<上一版>.apk` 做小包 →
  写 `SHA256SUMS.txt` / `release-x.y.z.md`；`-Publish` 时把 APK + 小包 + `payload.json` + 校验值一起发。
- 仓库还没发过 release 时，`SelfUpdate` 会明确说「仓库里还没有 release」，
  界面显示「查不到」而不是假装已是最新（0.6.0 之前就是这样，这次保留了）。
- **v0.6.1 已于 2026-12-05 发布**：<https://github.com/Xuewu-awa/Rards/releases/tag/v0.6.1>
  （tag 指 `main`；四个资产：APK / `RARDS-payload-0.6.1.zip` / `payload.json` / `SHA256SUMS.txt`）。
  发布用的是凭据管理器里那把 git token（`repo` scope），没装 `gh`；脚本
  `tools/publish-release.ps1`（通用，`-Version x.y.z`）—— 先建 draft → 传资产 → 全传完才
  `draft:false`，所以不会出现半成品 release；重跑会跳过同名同大小的资产。
  APK 1.23 GB 上传实测 **2.49 MB/s、493 秒**。
- 发布后跑 `tools/javatest/LiveCheck.java` 用**端上同一份代码**验一遍线上包（15 条断言，
  含「下小包 → 换文件 → 重签 → 和整包逐条目一致」），见 §2 的收尾命令。
- **0.6.2 已发（2026-12-06）**：<https://github.com/Xuewu-awa/Rards/releases/tag/v0.6.2>
  （四个资产：`RARDS-0.6.2.apk` 1228.9 MB / `RARDS-payload-0.6.2.zip` 532.1 KB / `payload.json` /
  `SHA256SUMS.txt`；`releases/latest` 未登录可读，四个资产的 digest 与本地一致）。
  出包记录：APK SHA-256 `71dabe0e…1c2dcc`；桌面端到端 0.6.1 + 小包 → 产物与整包 **逐条目一致**，
  7.9 秒；`LiveCheck` 打线上包 **15/15**。
  发布时这台机器的代理（`127.0.0.1:7877`）对 `github.com` / `uploads.github.com` 的 TLS 时通时断：
  **API 和上传直接走（不走代理）反而稳**，1.23 GB 实测 **4.57 MB/s、269 秒**；
  `publish-release.ps1` 的 API 调用已带重试（`Api` / `FindRelease`，8 次），curl 上传带 `--retry 5`。
- **0.6.3 已发（2026-12-06）**：<https://github.com/Xuewu-awa/Rards/releases/tag/v0.6.3>
  （四个资产：`RARDS-0.6.3.apk` 1228.9 MB / `RARDS-payload-0.6.3.zip` 532.1 KB / `payload.json` /
  `SHA256SUMS.txt`；digest 与本地一致）。出包记录：APK SHA-256 `d7bc09e7…3cf8ee`；
  小包 3 个文件（`classes2.dex` / `assets/manager.html` / `assets/changelog.json`）；
  桌面端到端 0.6.2 + 小包 → 产物与整包逐条目一致，7.5 秒；`LiveCheck` 打线上包 **15/15**。
  上传 4.53 MB/s / 271 秒。
- **0.6.3 的真机更新链路已经跑通**（这台设备：Redmi 2312DRA50C / MIUI 14）：装一个
  `RARDS_VERSION=0.6.2` 的包 → 冷启动 2.6 秒后自动查 → 弹「RARDS 0.6.3 可用」（说明读的是
  `assets/changelog.json`）→ 点「现在更新」→ 下 532 KB → 换文件 → 重签（8 秒）→ 会话写入（8 秒）
  → MIUI 拒掉会话 → **自动弹 MIUI 安装器** → 点「继续安装」→ 装上
  （`lastUpdateTime` 变了、`onInstallFinished success:0`）→ 重开显示 `0.6.3 · 已最新`，
  启动清理把 `payload-0.6.3.zip` 和 `RARDS-self-0.6.3.apk`（1.2 GB）当场删掉。
  > MIUI 14 会在安装器里先弹一句「未查询到此应用的 ICP 备案信息」，点「继续安装」即可
  > —— 这是 ROM 对没备案的侧载包的政策，代码这边绕不过去。

---

## 2. 还要真机确认的（这台机器做不了）

| 项 | 现在到哪一步 | 怎么收尾 |
|---|---|---|
| ~~RARDS 小包自更新的真机那一步~~ | **2026-12-06 真机跑通了**（0.6.2 标记包 → 自动查 → 弹窗 → 现在更新 → 换文件重签 → MIUI 拒会话 → 自动系统安装器 → 继续安装 → 0.6.3） | 已验；后面只要盯「继续安装 / ICP 弹窗」那一下 |
| 0.6.2 / 0.6.3 界面真机回归 | 桌面 + 无头验证全过（自检 53 条）；真机上只点过设置页和更新弹窗 | 按 [TESTING.md](TESTING.md)「五·五 / 五·六」走一遍：发现底栏、制作组、手写更新日志、模组详情 |
| 端内更新（游戏包）真机跑一遍 | 游戏包那条路**没在真机上走过**（RARDS 小包那条已经通了；两条都走 `installApk`，兜底逻辑相同） | 等官方出新版本时：设置 →「游戏更新」→ 检查 → 下载 1.2 GB → 注入 → 安装；失败时导出日志（`update/`、`INSTALL_FAILED_*` 都会进日志） |
| 真机网络下的发布源 | `api.github.com` 在国内常被墙；`Catalog.download` 有 `gh-proxy.com` 兜底，`queryRards` 只有直连 | 这台设备开着代理时能正常查；没代理的机器靠 `gh-proxy` 兜底下载，元数据那一步仍是直连（TODO，见 §3.5） |
| 真机网络下的模组索引 | 0.6.2 加了 jsDelivr 兜底（直连 → jsDelivr → gh-proxy），桌面三条都通 | 手机上断掉代理，进「发现」看能不能自己换到 jsDelivr；三条都不通时状态行会把三条线路的错误都列出来 |
| R-5「打开安全模式会闪退」 | 一直没复现；`logs/app-crash.log` 已经会落盘 | 复现一次，`adb pull .../kmod/logs/app-crash.log` 给栈 |
| 死代码清理的真机回归 | 编译 + 无头自检过；旧的作弊扫描 / 整合包预览删了 | 按「五·六」点一遍：安装 / 外部打开 / 开关 / 换序 / 删除 / 进游戏 / 闪退回启动器 / 导出日志 |

---

## 3. 0.6 实现要点（改代码前先看）

### 3.1 端内注入的两条流水线必须一致

- 电脑：`tools/inject.py` → `tools/patch-manifest.py` → `tools/make-apk.ps1`（Python 改清单 + repack + apksigner）
- 手机：`RardsInjector` → `AxmlEdit` + `ZipIo` + `ResourceName` + apksig

两边都改清单的时候**顺序要一样**：改包名 → 插入启动器 → 摘 SplashActivity 的 MAIN/LAUNCHER →
改跟着包名走的字符串（权限 / authority，组件类名不动）→ 补 VIEW×2 + SEND → `process=":launcher"` +
`configChanges` → 插 BootstrapActivity → 补安装权限。

`AxmlEdit` 是 `tools/axml.py` 的移植，桌面上用同一份官方清单跑，产物**逐字节相同**；改一边要同步另一边。

### 3.2 apksig 会重排 zip

`ApkSigner` 默认会按它自己的规则重新对齐（`android:extractNativeLibs=false` 要求 `.so` 4096 字节边界，
重排后我们对齐就白做了）。必须 `setAlignmentPreserved(true)`，让签名器原样保留我们写好的 zip 布局。
出问题的表现：签名通过，但 `.so` 的 data offset 不是 4096 的倍数，安装时报
`INSTALL_FAILED_INVALID_APK: Failed to extract native libraries`。

### 3.3 端内注入只搬「我们自己的」assets

当前包里也有旧官方的 assets；全抄会把新官方包删掉的东西又带回来。白名单在
`RardsInjector.isOurEntry()`：`assets/manager.html` / `loading.html` / `changelog.json` / `text` /
`mono.ttf` / `picture*.png` / `sample-bundle.xip` / `video.mp4` / `niko/` / `sign/`、
`lib/arm64-v8a/libkmod*.so`。加新的随包资源时**记得加进白名单**，否则端内更新会漏掉。

### 3.4 dex 名字要顺延

官方包现在只有 `classes.dex`，我们的叫 `classes2.dex`。以后官方如果也有 `classes2.dex`，
`RardsInjector` 会按 `max(classesN)+1` 顺延成 `classes3.dex`（类加载不依赖文件名）。
`tools/make-apk.ps1` 那边是固定 `--put classes2.dex`，官方真加了 classes2 时要用 `-Dex` 改。

### 3.5 自更新为什么不用 org.json / 要不要走代理

- `RardsSelfUpdate` 故意**不用 org.json**：桌面上没有这个类（Android 才自带），
  要用它 `PayloadTest` 就跑不起来。JSON 走 `Catalog.Json`（手写解析，`Catalog.Json`
  这个内部类为了给同包的 `RardsSelfUpdate` 用，从 `private` 改成了包内可见）。
- `api.github.com`（查 release）**只有直连**，`Catalog.download`（下小包）才有
  `gh-proxy.com` 兜底。国内如果 API 不通，界面会显示「查不到」——真要救，可以再加一条
  「release 元数据走代理」的路径（把 `SelfUpdate.fetch` 也过 `mirrored()`），
  但那会把 `kmod-index` 那套代理逻辑复制一份，先留到真机确认到底通不通再说。

---

## 附录 A · 关键格式

**外部打开**（QQ / 文件管理器的「打开方式」「分享」）认这些：`.kmod` / `.zip`（脚本模组，
包里要有 `mod.json`）、`.pak`（尾部索引）、`.xip`（装着 pak 的 zip，解出来逐个装）。
后缀不可靠（`content://` 常常只剩一串 id）时按内容认；名字是 `.pak` 就算尾部校验不过也照装，
只给一句警告——旧版就是直接拷的。大于 4 MB 的会先亮装载页。

**三个版本号别混**：RARDS `KmodStore.RARDS_VERSION`（0.6.0）、内嵌 kmod `KMOD_VERSION`（0.4.1）、
底包/游戏版本 = APK 的 `versionName`（1.61.27596，跟着官方包走）。设置页「关于」显示前两个。

**出包流水线**（官方包 → 一包成品）：

```
官方 kards.apk（https://res-apkrds.kards.com.cn/download/cbd/kards.apk，1.61.27596）
  └─ python tools/inject.py                改清单：包名、启动器 Activity、权限/authority 跟着改名
       → build/tmp/RARDS-base.apk
  └─ pwsh -File tools/build.ps1            生成 RardsBuild（图标条目 / 发布源）→ javac → d8 → classes2.dex
  └─ pwsh -File tools/make-apk.ps1         塞东西 + 补 SEND / 装权限 / 拆进程 + zipalign + apksigner
       → out/RARDS-<版本>.apk（约 1.23 GB）
```

版本从官方包现读，不写死：`python tools/inject.py --probe` 只下 3 小段（约 140 KB、0.4 秒）
就能报出官方 `versionName` / `versionCode`，和本地 `kards.apk` 比对。

**`RardsBuild.java`**（`build/gen/`，由 `tools/gen-build-config.py` 生成，别手改）：
`ICON_ENTRIES`（官方包里是图标的条目名）、`RELEASE_REPO` / `RELEASE_API`（RARDS 自己的发布源）。

**`assets/sign/`**：`testkey.pk8` + `testkey.x509.pem`（AOSP 公开测试密钥）。
端内注入用它重签；安装前会和自己当前的签名证书比对，对不上就拒绝（换钥匙没法覆盖安装）。

**`update/`**（`Android/media/<包名>/update/`）：`official.apk`（下完的官方包）、`official.apk.part`
（断点，可续传）、`official.etag`（变了就从头下）、`RARDS-<版本>.apk`（注入产物）、`*.unsigned`（签名前）、
`payload-<版本>.zip`（自更新小包）、`RARDS-self-<版本>.apk`（自更新产物）。启动 6 小时后自动清。

**`payload.json`**（release 资产，端上 `RardsSelfUpdate.parse` 读）：

```json
{
  "format": 1, "app": "RARDS", "version": "0.6.1", "base": "1.61.27596",
  "package": "com.xuewu.xards", "bytes": 1254148, "deletes": [],
  "files": [{"name": "classes2.dex", "size": 1079084, "sha256": "…"}],
  "zip": {"name": "RARDS-payload-0.6.1.zip", "size": 535707, "sha256": "…"}
}
```

zip 里那份**没有 `zip` 段**（否则自己引用自己的 sha256）。`format` 变了老版本会拒绝，
`base` 和已装包的 `versionName` 不一致也会拒绝（说明官方底包换了，只能发整包）。

**`kmod/state.json`** `{"enabled":["card_art"],"language":"auto"}`

**`kmod/mods/`** 模组文件夹（`<id>/`）或包（**用户装进来的原文件名**，`.kmod`）。
id 只从包里的 `mod.json` 读，文件名不参与识别——所以 `漂亮模组.kmod` 里可以是 `id=pretty_mod`。

**`kmod/logs/app-crash.log`** RARDS 自己的未捕获异常栈（追加写）；导出日志时会附在末尾。

**`kmod/boot/state.txt`** `crashes=0` / `safe=0` / `phase=starting|stable`

**`kmod/boot/crash.mark`** 首行 `kmod-crash`，第二行 `mod:<id>:<what>` 或 `pak:<name>`（可能为空）。
每次启动被 `O_TRUNC` 打开，所以要在游戏进程跑 kmod 之前读。

**`kmod/boot/quarantine.txt`** 每行 `mod:<id>` / `pak:<name>`

**`kmod/pak-order.txt`** 每行一个 `.pak`，按行挂载，**越靠后优先级越高**

**`mod.json`** `id`（小写字母数字下划线）、`name`、`version`、`author`、`description`、
`platform`、`native`、`paks`、`requires`、`depends`、`permissions`、`settings`

**pak v11** footer 末尾 44 字节：magic `0x5A6F12E1`、版本、indexOffset(i64)、indexSize(i64)、
20 字节 SHA-1；magic 前 1 字节是加密标志。目录表在 `indexOffset+indexSize`。
逐文件哈希用的二级索引紧挨在主索引前面，长度是主索引前 8 字节的 int64（UE 的写法；
两种 `FPakEntry` 顺序都能试，认不出来就退化成「只校验索引哈希」）。

**模组索引 `index.json`**（`https://raw.githubusercontent.com/CCB-TEAM/kmod-index/main/index.json`）：
`schema`（必须是 1）、`blocked`（下架 id）、`mods[]`：`id` / `name` / `author` / `description` /
`icon` / `cover` / `repo` / `versions[]`（`version` / `url` / `sha256`（64 hex，缺了不装）/
`size` / `platforms` / `native` / `paks` / `permissions` / `depends`）。相对地址按索引地址解析，
只允许 https。GitHub 直连不通时自动换 `gh-proxy.com`（10 分钟内记住）。

**界面**：420×935 CSS 视口（dpr 2.9）；顶栏 54 + 页面 + 底栏 64；页面在 `ui/`，`tools/build-ui.py` 生成 `manager.html`。
强调色是月光青 `--amber:#9ecfd2`（变量名还是旧的 amber，值换成青），大面积填充用更暗的
`--amber-fill #2f5a5e`；换配色只动 `ui/style.css` 开头 `:root` 那一组就行。
窄屏单栏；`@media (min-width:720px)` 起两栏（模组 / 发现两列卡片，设置 / 更新日志两栏，详情左信息右动作）。

**列表顺序**：pak 按 `pak-order.txt` 在前，模组按 `mtime` 倒序（新装的在上）+ `id` 在后。
**任何一层都不要再按 `enabled` 排**（R-1）。

**进程**（P0-1 起）：

```
:launcher   ModManagerActivity（桌面图标、WebView、所有文件操作、端内更新）
主进程       BootstrapActivity → SplashActivity → GameActivity（kmod 只装在这里）
:psoprogramserviceN   UE4 自己的着色器服务，不动
```

- 启动链：启动器 `startActivity(BootstrapActivity)` → 主进程 `loadLibrary("kmod")` →
  `startActivity(SplashActivity)` → `finish()`。启动器**不 finish**，留在 back stack 里。
- 游戏进程没了 → 系统把启动器那个 task 切回前台 → 启动器 `onResume` 发 `kmodOnLauncherResume`，
  界面重拉列表 / 状态 / 崩溃记录（崩溃卡由 `kmodOnCrash` 自己弹）。
- 兜底：启动器还有一条 500ms 轮询（`isGameProcessAlive()` → `bringLauncherToFront()`），
  主进程冷启动有 6 秒宽限，避免把「还没起来」当成「已经结束」。

---

## 附录 B · 坑

1. **JS 桥的 this**：必须 `Android[name].apply(Android, args)`，否则 `non-injected object`
2. **`ackCrash` 不能只删文件**：不把 `crashes` 归零、`phase` 改 `stable`，下次启动又会报
3. **`.disabled` 不是 kmod 的开关**：它只是让文件名不以 `.pak` 结尾；模组开关在 `state.json`
4. **`repack.py --replace` 要求条目已存在**，新条目用 `--add`/`--put`，且不能重名
5. **无头预览**：Edge 有最小窗口宽度，直接 `--window-size=420` 会被撑到 484；
   要用 420×935 的 iframe 包一层（`temp/preview.html?q=...`）
6. **AXML 的 UTF-8 字符串池**：每条是「UTF-16 长度 + UTF-8 长度 + 数据」，不是单个 u16
7. **改清单会动 `size` 字段**：只重算根块，别的块内部是相对偏移
8. **`#os` 自带 `data-tab`**（切主题用），全局点击只能匹配 `.tab[data-tab]`；
   用 `[data-tab]` 会把页面里任何点击都当成切页（R-6：设置页点哪都在重打空响）
9. **kmod 只扫 `*.kmod`**（`modloader.lua` 的 `%.kmod$`），`.zip` 装进去不会被加载，
   入库时要改后缀；文件名不必等于 id
10. **`BootstrapActivity` 不能带 `android:process`**：它必须和 SplashActivity 同进程，
    否则 `System.loadLibrary("kmod")` 加进的是另一个进程，游戏里什么都没有
11. **启动器起游戏时不能 `finish()`**（P0-1 之前就是 `finish()` 掉的）：activity 不在
    back stack 里，游戏崩了系统无路可退，只能回桌面
12. **进程间没有共享静态量**：`kmodStore`、`kmodLoadAttempted` 都是每进程一份；
    跨进程只靠 `kmod/` 下的文件（`boot/`、`state.json`、`pak-order.txt`）和
    `getRunningAppProcesses()` 传话
13. **别在启动器进程里 `loadLibrary("kmod")`**：白加载一次，还会让 boot 状态被多写一遍；
    它只属于游戏进程
14. **启动器不 `finish()` 的副作用**：它一直在后台活着；0.6 起没有背景音乐了，
    但以后再加媒体播放要自己在 `onPause` / `onResume` 处理
15. **`.xip` 是「装着 pak 的 zip」**：判断类型时必须先看 zip 里有没有 `.pak`，再看 footer；
    顺序反了会把整合包当成 pak（zip 里那个 pak 的尾部特征就躺在文件最后 4 KB 里，
    `PakIndex.read` 照样能扫到）。另外 pak 不是 zip，开头四个字节不会是 `PK\x03\x04`
16. **`.kmod` / `.zip` / `.pak` / `.xip` 都不能只看后缀就拒绝**：文件管理器给的 `content://`
    经常只剩一串 id，`DISPLAY_NAME` 也可能为空。类型交给 `KmodStore.classify()` 看内容，
    认不出来再按后缀，最后才报错
17. **改包名要跟着改权限名和 provider authority**：官方清单里有
    `com.android1939.kardsapk.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`、
    `…androidx-startup`、`…playgamesinitprovider`。不改的话，和官方原包同时安装会
    `INSTALL_FAILED_DUPLICATE_PERMISSION`（官方包还装在手机上时就会撞）。
    **组件类名一个字都不能改**（dex 里的类名没变）
18. **`repack.py --put` 才是通用写法**：`--replace` 要求条目已存在，从干净官方包出包时
    `classes2.dex` / `assets/*` / `libkmod*.so` 都还不存在，必须用 `--put`
19. **官方 CDN 不认 `HEAD`**：`curl -I` 会被 `res-apkrds` 的 EdgeOne 挡成 567 + 一小段 HTML。
    要带浏览器 UA、用 `Range`（`bytes=-65536`）拿尾部，顺便从 `Content-Range` 读总长度。
    `Content-Length` + `ETag` 都不可靠，版本只能从清单里读
20. **旧底包是渠道包，不是官方包**：`RARDS_1.61.27596.apk.1` 是同一个版本号的**渠道分发包**
    （多了 Appsflyer / 原生登录壳 / `video.mp4` / `mono.ttf`，`classes.dex` 大 670 KB）。
    它照样能跑，但更新流程不能建在它上面——现在一律从官方 `kards.apk` 出包
21. **d8 的命令行会超长**：class 到 110 个以后，把每个 `.class` 路径都拼进 `d8` 命令行会
    报 `The command line is too long.`；先 `jar cf classes.jar -C build\javac .` 再把 jar 喂给 d8
22. **`ContentResolver.openFileDescriptor` 返回的是 `ParcelFileDescriptor`**，不是
    `AssetFileDescriptor`（那个是 `openAssetFileDescriptor`）。读流用
    `ParcelFileDescriptor.AutoCloseInputStream`，要大小用 `getStatSize()`
23. **外部打开的三级兜底**：`openInputStream` → `openFileDescriptor` → 按路径开文件。
    第三方 provider（QQ 之类）不一定实现第一个，旧版一失败就「点了没反应」
24. **装完要收装载页**：`kmodNotify("kmodOnInstalled", …)` 里顺手 `hideLoadingScreen()`，
    否则大文件装完界面停在装载页；`hideLoadingScreen()` 自己会刷新列表 + 处理挂起的 intent
25. **GitHub 的 release 标题里有两个版本号**：`kmod installer v0.2.2（kmod loader 0.4.1）`，
    前一个是安装器、后一个才是 loader。要先用 `loader\s*([\d.]+)` 捞，别直接取第一个数字
26. **「打开方式」里找不到 RARDS＝清单里没有 VIEW filter**：从官方包出包时，注入只加了
    MAIN/LAUNCHER，VIEW 是旧底包自带的、换底包就没了。用 `am start -n <组件>` 测永远能过
    （那是显式指定组件，绕过滤匹配），必须用 `cmd package query-activities` 验证
27. **`type=null` 的 VIEW 匹配不上带 mimeType 的 filter**：`IntentFilter.matchData` 里
    「filter 有 type、intent 没有 type」是 NO_MATCH。MT 管理器 / QQ 发的就是这种无类型 intent，
    所以清单里要**两条** VIEW filter：一条带 `*/*`（按 MIME 查的），一条只声明
    `scheme=file/content` 不带 mimeType（无类型 intent 靠它）。`axml.add_intent_filter` 的
    `mime_types=None` 就是这个意思
28. **换图标不用碰 `resources.arsc`**：清单里 `android:icon` 是资源 id，自适应图标（`res/xx.xml`）
    再往下一层才落到 PNG。查出来（`tools/patch-icon.py`）把那个 **文件** 换掉就行，
    资源表一个字节都不用动
29. **`<application android:label>` 只能写资源 id**：写成字符串 `PackageParser` 只按
    `labelRes` 读，读不到就退回显示类名（`com.epicgames.unreal.GameApplication`），比原来的
    KARDS 更难看。桌面 / 多任务用的是**活动** label，那里已经是 RARDS，所以别动 application 的
30. **换底包会丢掉旧包的资源**：`assets/text` 是 空响 的语料（`pickRandomLine` 直接读它，
    没有就只剩一句默认），必须带；`video.mp4` / `mono.ttf` / `picture*.png` / 示例整合包是
    旧横屏界面用的，现在没人读，但用户要「文件复制全」就一起带上（`-SkipLegacy` 可去掉）
31. **apksig 默认会重排 zip**：`ApkSigner` 不锁对齐时会把 `.so` 的 4096 边界弄丢，
    安装报 `Failed to extract native libraries`。必须 `setAlignmentPreserved(true)`；
    验证方法是读成品里 `.so` 的 local header，算 data offset，`% 4096 == 0`
32. **STORE 的条目要对齐**：`resources.arsc` 4 字节、`.so` 4096 字节；对齐靠局部头的扩展字段
    （id `0xD935`，至少 4 字节）。`ZipIo.Writer` 自己算 pad，`repack.py` + `zipalign` 是另一条路
33. **`AxmlEdit` 和 `axml.py` 是同一套算法**：改清单的顺序、属性写法、字符串池追加方式都要一致；
    桌面上两边产物逐字节比较是回归手段（`tools/javatest/AxmlEditTest.java`）
34. **端内注入的 assets 白名单**：`RardsInjector.isOurEntry()` 只搬我们自己的文件；
    加新资源要同步白名单，否则「电脑出包有、端内更新后没有」
35. **`setActivityAttrs` 的 int 是资源引用**：Python 的 `axml.set_activity_attrs` 里
    `int` 默认写成 `TYPE_REFERENCE`（@0x7f…），`configChanges` 这种位掩码要写成
    `("int", 0x0FA0)`；Java 的 `AxmlEdit.setActivityAttrs` 里 `Integer` 就是 `TYPE_INT_DEC`
36. **删 JS 桥要连注解一起删**：`@JavascriptInterface` 行留在原地会挂到下一个方法上，
    编译报 “JavascriptInterface is not a repeatable annotation interface”
37. **kmod-index 直连常被墙**：`raw.githubusercontent.com` 对 JVM 可能直接 RST；
    0.6.2 起 `Catalog` 按 `INDEX_URLS` 依次试 **直连 → jsDelivr 静态 CDN → gh-proxy**，
    记住 10 分钟内直连挂过。相对 icon / cover 永远按「真正取到索引的那个地址」解析，
    所以走代理 / CDN 时会落在那个域名下 —— 这是有意的
38. **无头自检要看 `temp/preview/manager.html`，不是 iframe**：iframe 里虚拟时间不跑页面定时器，
    `?selftest=1` 要直接开 `manager.html`；截图才用 `temp/preview.html?q=...`
39. **`adb devices` 空的时候别假装验过真机**：0.6 的下载 / 安装器 / 安全模式三条只能在真机上收尾，
    桌面能证明的是「注入 + 签名 + 清单 + 界面」
40. **小包换条目不能用 `add()`**：`add(name, data, true)` 会把 `.so` 压成 deflate，
    丢掉 4096 页面边界，`extractNativeLibs=false` 的包直接 `INSTALL_FAILED_INVALID_APK`。
    要用 `addAs(template, data)`（沿用原条目的 method / 时间戳），新加的 `.so` 也要 `add(..., false)`
41. **`RardsSelfUpdate` 不能用 org.json**：桌面上没有这个类，`PayloadTest` 会
    `NoClassDefFoundError: org/json/JSONObject`。走 `Catalog.Json`（为此把它从 private 改成包内可见）
42. **payload.json 里不能有「自己的 sha256」**：release 那份带 `zip.sha256`，zip 里那份必须不带，
    否则 sha256 自指。端上会比对两份 —— 只比 `format/version/base/files`，不比 `zip` 段
43. **小包要拒绝游戏数据**：`make-payload.py` 只收「看起来是我们的」条目（dex 里有我们的类 /
    `assets/` / `res/` / `libkmod*.so` / 清单 / arsc），单条 > 24 MB 直接报错。
    否则哪天拿两个不同底包做差量，会做出一个能装但数据错配的包
44. **`Catalog.USER_AGENT` 别写死版本**：0.6.0 出包时这里写死 `0.6.0`、
    `KmodStore.RARDS_VERSION` 却停在 `0.5.0`，界面上显示的版本号是错的（0.6.1 修）
45. **`CatalogTest` 编译要带 `-sourcepath src`**：`Catalog` 引用了 `KmodStore.RARDS_VERSION`，
    只编 `Catalog.java` 会报「找不到符号 KmodStore」
46. **RARDS 更新不再有自己的页**（0.6.2）：`#page-update` 只剩游戏包，别指望在那里看小包进度；
    入口是设置里 `#setCheckRads`，进度块是 `#radsProg`（`hidden` 由 `radsRender` 的
    `r.busy || r.prog` 控制）。`radsRun(quiet)` 的 `quiet` 是给弹窗「现在更新」用的，跳过二次确认
47. **`FALLBACK_CHANGELOG` 的占位是 `/*__CHANGELOG_JSON__*/[]`**：`build-ui.py` 会把
    `assets/changelog.json` 灌进去（预览里也能看到真数据）。**注释里别写 `*/`** —— 我第一次
    把占位写进块注释，直接把整段 JS 截断了
48. **`localStorage['rads.skip']` 会跨截图保留**：「稍后」记的是版本号，无头截图如果共用
    `--user-data-dir`，上一轮点过「稍后」的这一版就不弹了 —— 截图前清掉 profile
49. **`demoSeed` 里的 `radsupd` / `radsrun` / `scroll=` 只是截图开关**：走的是 `/manager.html`
    的预览路径，别在 APK 里当功能用（真机上没有这些参数）

---

## 附录 C · 真机记录

设备：Redmi 2312DRA50C（garnet），Android 14 / SDK 34，arm64-v8a，1220×2712 @ 464 dpi。

| 版本 | 结果 |
|---|---|
| 0.3.0 系列 | 启动器、模组列表、日志、崩溃提示跑通；修掉一批 UI bug |
| 0.4.1 + 竖屏首版 | 未上真机 |
| 0.4.1 + OS 界面 | 未上真机 |
| 0.4.1 + Niko OS 像素版 | 2026-12-04 首次上真机：界面能开，模组侧 5 个回归（R-1 ~ R-5）；全屏 NPE 已修 |
| 2026-12-04 23:2x 回归版 | R-1 ~ R-4、R-6 真机通过（开关不换位、原文件名、pak 换序、VIEW/SEND 安装）；R-5 安全模式未复现；空响重打已修 |
| 2026-12-04 23:4x 拆进程版 | P0-1 真机通过：`ps` 里同时在 `:launcher`（启动器 + WebView）和主进程（游戏）；`am crash` 崩掉游戏进程后 **1 秒内回到启动器、WebView 状态没丢**；模拟 kmod 崩溃记录后回来直接弹 CRASH 打印单；第二次进游戏、VIEW 装机、我的 3 个 pak 都正常 |
| 2026-12-05 00:0x 官方底包版 | 弃用渠道底包，改从官方 `kards.apk`（`inject.py`）出包：包名 / 启动器 / 权限改名都过，装机后 **官方游戏正常进战役界面**、kmod 挂载 3 个 pak、游戏内 Mods 页出现、`am crash` 崩掉游戏仍 1 秒内回启动器 |
| 2026-12-05 00:1x 收尾版 | 外部打开补齐：`.pak` / `.xip` 整合包 / 无后缀文件按内容认，都真机装上了；设置页「游戏本体」真的去官方站查（1 KB），显示「1.61.27596 · 最新」 |
| 2026-12-05 00:2x 收尾版 2 | 外部打开补齐（`.pak` 冷启动 → Toast「装好了」，整合包 / 无后缀都行，>4 MB 亮装载页）；设置页两个检查都通了：游戏本体 `1.61.27596 · 最新`、kmod `0.4.1 · 最新`；关于页显示 `RARDS 0.5.0 · 1.61.27596` |
| 2026-12-05 00:3x 打开方式修复 | 换官方底包时把 VIEW filter 丢了 —— MT 管理器 / QQ 的「打开方式」里根本看不到 RARDS。补两条 VIEW（带 MIME + 无 MIME），`query-activities` 四种查法（file/content × 有/无 type）全部命中 |
| 2026-12-05 00:4x 图标 / 资源补齐 | 换上自己的图标（自适应图标那张 PNG 换文件，arsc 不动）、补回 `assets/text` 等旧包资源（空响从 1 句变回 **51 句**）、包回到 1229 MB |
| 2026-12-05 00:5x 名字 / 图标定稿 | 应用名在 `resources.arsc` 池里等长换成 RARDS（「应用信息」页真机确认）；图标换成 p2 那只戴帽子的蓝 Niko；`assets/video.mp4` 不进 git |
| 2026-12-05 13:1x 配色 | 强调色灯黄 → 月光青（`--amber #9ecfd2` / 填充 `#2f5a5e`），主按钮、筛选 chip、开关、角标、底栏光晕全部跟着降饱和；`docs/screenshots/*.jpg` 重出 |
| 2026-12-05 0.6.0（**未上真机**） | 桌面验证：Java 注入器把官方包注成 1.24 GB，`apksigner verify` 过，清单与 Python 流水线逐字节一致，`.so` 4096 对齐；无头自检 32 条全 PASS；`aapt2 badging` 显示 `com.xuewu.xards` / `ModManagerActivity` / `REQUEST_INSTALL_PACKAGES`。真机回归待做（§2） |
| 2026-12-05 0.6.1（**未上真机**） | 桌面验证：0.6.0 + 小包 = 0.6.1 整包（逐条目一致，约 6 秒）；`PayloadTest` 合成 25 + 真包 7 全绿；`LiveCheck` 打线上 release 15/15；无头自检 38 条全 PASS。真机只剩 `PackageInstaller` 那一下 |
| 2026-12-06 0.6.2（**未上真机**） | 桌面验证：0.6.1 + 小包（532 KB / 4 文件）= 0.6.2 整包（逐条目一致，7.6 秒）；无头自检 50 条全 PASS；`CatalogTest` 真索引 56 条全绿（三条线路）；`apksigner verify`（v3）/ `zipalign -c -p 4` 通过。真机待验：设置里两行、发现 tab、制作组、手写日志 |
