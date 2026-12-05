# RARDS

**KARDS 的模组启动器** —— 把 kmod 加载器和一套竖屏界面直接塞进游戏 APK，装一个包就能用，不需要额外装任何东西。
官方出新包时，也可以在手机上直接「下载 → 注入 → 重签 → 安装」，不用电脑。

> 游戏素材、卡牌与 KARDS 名称属于其权利人。本项目与 KARDS 官方无关，只对你自己合法获得的游戏使用。

![首页](docs/screenshots/home.jpg)
![模组](docs/screenshots/mods.jpg)

## 它是什么

RARDS 不修改游戏的 `classes.dex`、不动资源、不改服务器。它做四件事：

1. **启动器**：游戏启动前先起一个自己的界面，管理模组、看日志、导日志，然后才进游戏。
2. **模组管理**：内嵌 [kmod loader](https://github.com/CCB-TEAM/KMod-Loader-Android)（MIT）——脚本模组（Lua）、
   原生模组（C++）、pak 模组统一在这里开关、排序、删除、**深度校验**、看**资源冲突**。
   安装可以直接从文件管理器「打开方式 → RARDS」：`.kmod` / `.zip`（脚本模组）、`.pak`、
   `.xip`（装着 pak 的整合包），后缀不可靠就按内容认。
3. **发现**：接 kmod 官方的模组索引 `kmod-index`，在界面里看列表、下载、按 sha256 校验后安装。
4. **崩溃定位**：读 kmod 的 `boot/` 状态嗅出上次是哪个模组/pak 崩的，弹一张打印单给你看最后几行日志，一键导出。

启动器和游戏**不在一起跑**：启动器在 `:launcher` 进程，kmod 和游戏在主进程。
所以游戏闪退了，启动器还活着，系统直接把你切回 RARDS 并弹出崩溃打印单，不用再重新打开。

## 两种更新（0.6.1 起，0.6.2 起都在设置里）

更新分成两件事，别搞混：**RARDS 自己**的更新只看我们的代码（kmod 内嵌在里面，一起换），
**游戏包**的更新才碰那 1.2 GB。检查更新就是**设置里那两行**，点一下就知道有没有新版。

### RARDS 本体：几 MB 的小包

```
GitHub release（payload.json + RARDS-payload-x.y.z.zip，只有几 MB）
  → 下小包、按 sha256 校验
  → 拿「已经装着的那个 APK」当底，换掉我们自己的文件（dex / manager.html / changelog /
    libkmod*.so / AndroidManifest.xml / resources.arsc / 图标）
  → 同一把 testkey 重签 → 交给系统安装器
```

- **每次打开应用查一次，之后每 2 小时一次**（静默）；有新版才弹「RARDS x.y.z 可用」，
  点过「稍后」的那一版不再弹。真正下载 / 换文件 / 安装要用户点「现在更新」——不偷偷装。
- 进度就地显示在设置那块盘子里（下载 → 换文件 → 签名 → 安装），不再是「先去更新页」。
- 装完那一刻就把 `update/` 里那份 1.2 GB 删掉；设置里还有一行「临时文件」显示占用、点一下清
  （超 512 MB 标黄）；启动时「文件版本 ≤ 当前版本」留下的产物也会直接删。
- **安装那一关**（0.6.3 修好的）：给系统安装器的回执 `PendingIntent` 必须是 `MUTABLE`，
  否则系统填不进结果，界面永远是「安装失败」；MIUI 还会把「自己更新自己」的会话直接拒掉
  （`INSTALL_FAILED_ABORTED`），这时自动改用系统安装器界面，用户在弹窗里点「安装」就行。
  MIUI 14 会先弹一句「未查询到此应用的 ICP 备案信息」，点「继续安装」即可（ROM 政策，绕不过）。
- 游戏数据（pak / `libUnreal.so`）**一个字节都不动**：小包换完，和整包出一份的结果逐条目一致
  （`tools/javatest/PayloadTest.java` 桌面验证到 CRC 级）。
- 峰值要 ≈2.6 GB 空闲（已装的包 1.2 GB + 新包 1.2 GB），不够会先提示；
- 底包对不上（官方出新包了）会拒绝并让你下整包，绝不硬换。

### 游戏包（KARDS）：官方强制更新时才用

```
下载官方包（约 1.2 GB，可断点续传） → 改清单 → 换名字 / 图标 → 塞回我们的 dex 和 kmod
  → 用同一把 testkey 重签 → 交给系统安装器覆盖安装
```

- 峰值要 ≈3 GB 空闲（官方包 + 临时包 + 成品），不够会先提示；
- 失败只删临时文件，**原来的包一个字节都不改**；
- 签名钥匙（AOSP 公开的 testkey）在 `assets/sign/`，没有它注入出来的包装不上，所以跟着包走；
- 注入器是 Java 版（`AxmlEdit` / `ResourceName` / `ZipIo` / `RardsInjector`），
  和电脑上的 `tools/axml.py` + `tools/inject.py` 产出**逐字节一致**的清单（桌面测试验证过）。

## 现在的样子

- **竖屏五窗口**：首页 / 模组 / **发现** / 日志 / 设置；模组详情、游戏更新、更新日志是子页。
- **主题是 OneShot 的 Niko**：夜底色、**月光青**的强调色、大幅插画、纸片留言。`RARDS` 字标、小标签、
  页码用 5×7 像素字；中文标题、正文和插画保持平滑，像素只做 OS 的壳。
- **模组详情页**：状态、说明、ID / 版本 / 作者 / 大小 / 依赖 / 权限，pak 还有索引 / 加密 / 顺序 /
  冲突下钻 / 深度校验；包里带 pak 的会显示「包含 N 个 pak」。
- **平板 / 横屏**：宽屏下模组、发现两列，设置、详情两栏；启动器不再锁竖屏。
- 开屏是居中的免责声明纸片；崩溃报告和模组设置是纸片，装载页是提灯注水进度。
- 界面是 `assets/manager.html`，纯 HTML/CSS/JS，无外部依赖（不用 CDN）。

| 窗口 | 窗口 |
|---|---|
| ![开屏](docs/screenshots/welcome.jpg)<br>**开屏 / 免责声明** | ![日志](docs/screenshots/logs.jpg)<br>**日志** |
| ![设置](docs/screenshots/settings.jpg)<br>**设置**（更新就两行） | ![制作组](docs/screenshots/settings-about.jpg)<br>**关于 / 制作组** |

0.6 新增的页：

| 页面 | 页面 |
|---|---|
| ![模组详情](docs/screenshots/detail.png)<br>**模组详情**（冲突 / 深度校验 / 包含 pak） | ![发现](docs/screenshots/discover.png)<br>**发现**（底栏第三格，kmod-index） |
| ![游戏更新](docs/screenshots/update.png)<br>**游戏更新**（官方包 → 注入 → 重签） | ![更新日志](docs/screenshots/changelog.png)<br>**更新日志**（手写时间线，V0.2 到现在） |

![新版弹窗](docs/screenshots/update-modal.png)
**RARDS 新版弹窗**：只检测；说明优先用包里那份手写日志，点「现在更新」才下小包。

![更新进度](docs/screenshots/settings-progress.png)
**进度就在设置里**：下载 / 换文件 / 签名 / 安装都长在「RARDS 更新」那一行下面，不再单独占一页。

![平板两栏](docs/screenshots/tablet.png)
**平板 / 横屏**：模组、发现两列，设置、详情两栏。

<details>
<summary>更多：模组设置 / 空状态 / 装载页</summary>

| 还是一些窗口 | |
|---|---|
| ![模组设置](docs/screenshots/sheet.jpg)<br>**模组设置** | ![空状态](docs/screenshots/empty.jpg)<br>**空状态** |
| ![装载](docs/screenshots/loading.jpg)<br>**装载** | ![崩溃](docs/screenshots/error.jpg)<br>**崩溃打印单** |

</details>

## 数据放在哪

全部集中在一个目录，卸载游戏不会丢：

```
/sdcard/Android/media/com.xuewu.xards/kmod/
├── mods/            模组：<id>/ 文件夹 或 用户装进来的原文件名 .kmod
├── paks/            pak 模组（kmod 0.4 起自己挂载，优先级高于游戏自带 pak）
├── pak-order.txt    挂载顺序，一行一个文件名，越靠后优先级越高
├── data/<id>/       模组的设置值与存档
├── logs/kmod.log    滚动日志
├── logs/app-crash.log  RARDS 自己的崩溃栈（导出日志时附上）
├── state.json       {"enabled":[...], "language":"auto"}
└── boot/            state.txt / crash.mark / quarantine.txt

/sdcard/Android/media/com.xuewu.xards/update/    端内更新的临时目录（官方包 / 注入产物）
```

`.kmod` 的文件名不参与识别：`mods/漂亮模组.kmod` 里写 `"id":"pretty_mod"`，kmod 和 RARDS 都按 `id` 认。
`.disabled` 后缀就是停用（不是 `.pak` 结尾，kmod 就不会挂它）；`.zip` 装进来会被改成 `.kmod`。

## 构建

界面和主题图是生成的，源在 `ui/` 和 `niko/`：

```powershell
# 界面：ui/app.html + ui/style.css + ui/app.js → manager.html
# 顺便生成 temp/preview/（420×935，给无头浏览器截图用）
python tools/build-ui.py

# 主题图：niko/ 原图 → assets/niko/（裁掉不该出现的字，压到合适尺寸）
# 需要 Pillow
python tools/ui-assets.py
```

> 根目录的 `manager.html` 可以直接双击预览：`build-ui.py` 会把成品图补一份到 `niko/`，
> 没有 Android 桥时会自动灌一份演示数据；APK 里只打包 `assets/niko/`。

出包从**官方 APK** 开始（`kards.apk`，官方下载地址见下），需要 JDK、Android SDK build-tools：

```powershell
# 0. 顺手检查官方有没有新版本（只下 ~140 KB，0.4 秒）
python tools/inject.py --probe

# 1. 官方包 → 底包（改包名、插启动器、权限/authority 跟着改名；1.2 GB 约 3 秒）
python tools/inject.py --src kards.apk --out build/tmp/RARDS-base.apk

# 2. 编译 Java（javac + d8 → build/classes2.dex）
#    会先按底包查出图标条目、生成 RardsBuild.java（图标 + 发布源）
#    -ReleaseRepo owner/RARDS：RARDS 自己的 GitHub 仓库（自更新读它的 release；本项目是 Xuewu-awa/Rards）
pwsh -File tools/build.ps1 -ReleaseRepo Xuewu-awa/Rards

# 3. 塞我们的东西 + 补 SEND / 装权限 / 拆进程 + 对齐 + 签名
pwsh -File tools/make-apk.ps1 -Out out/RARDS-0.6.3.apk

# 4. 一键出包：APK + 校验值 + release 说明 + 小包（端内自更新用）
#    小包 = out\RARDS-<上一版>.apk → 这一版的差量，缺上一版就跳过
pwsh -File tools/release.ps1 -Version 0.6.3
pwsh -File tools/release.ps1 -Version 0.6.3 -From out/RARDS-0.6.2.apk   # 指定上一版
pwsh -File tools/release.ps1 -Version 0.6.3 -Publish                    # 装了 gh 才真发
```

官方包：<https://res-apkrds.kards.com.cn/download/cbd/kards.apk>（仓库里那份 `kards.apk` 就是它，
首尾字节和 ETag 都对得上）。`make-apk.ps1` 用的是 `repack.py --put`（有就替换、没有就新增），
所以 `-Base` 既可以是刚注入的干净底包，也可以是上一版 RARDS 包。

产物用固定签名（AOSP testkey，和 MT 管理器默认签名一致），所以可以直接覆盖安装。
端内更新用的是同一把钥匙（`assets/sign/`），否则新包装不上。

### 目录

```
src/com/xuewu/xards/
  ModManagerActivity.java   启动器 Activity + JS 桥（跑在 :launcher 进程）
  BootstrapActivity.java    游戏进程入口：装 kmod 再起 SplashActivity（P0-1）
  KmodStore.java            kmod 目录读写（模组/pak/状态/日志/崩溃/冲突/校验）
  PakIndex.java             pak v11 索引解析、逐文件哈希、冲突检测
  Catalog.java              kmod-index 模组发现（纯 Java，自带 JSON 解析）
  AxmlEdit.java             二进制 AndroidManifest 编辑器（axml.py 的 Java 版）
  ZipIo.java                不重新压缩的 zip 读写（端内注入的地基）
  ResourceName.java         resources.arsc 里的应用名等长替换
  RardsInjector.java        官方包 → RARDS 包（改清单 / 图标 / dex / 签名）
  RardsUpdater.java         游戏包端内更新：探测 / 断点下载 / 注入 / 空间检查
  RardsSelfUpdate.java      RARDS 自更新小包：校验 / 换条目 / 重签（不碰游戏数据）
  RardsKeys.java            从 assets 读 testkey，并和当前安装包比对
  SigningKey.java           私钥 + 证书（纯 Java）
  SelfUpdate.java           kmod / RARDS 的 GitHub latest release（含资产列表）
manager.html                生成物，打包时放进 assets/
ui/                         界面源（app.html / style.css / app.js）
assets/icon/rards.png       桌面图标（出包时换掉底包里那张图，arsc 不动）
assets/text                 空响语料（一句一行；0.6.2 换成用户新整理的那份，65 行）
assets/changelog.json       更新日志（界面里那一页读它；0.6.2 起是手写时间线）
assets/video.mp4 等         旧横屏界面用的资源（40MB）。video.mp4 在 .gitignore 里，
                            clone 下来缺它就用 `-SkipLegacy` 出包
assets/niko/                主题图（scene-*.jpg / pet.png / paper.jpg / grain.png）
temp/loading.html           安装 / 导入时的装载页
tools/
  build-ui.py               界面构建（内联 CSS/JS + id 自检）
  ui-assets.py              主题图构建（Pillow）
  build.ps1  make-apk.ps1   构建（build.ps1 会生成 RardsBuild.java）
  gen-build-config.py       图标条目 + 发布源 → build/gen/RardsBuild.java
  release.ps1               出包 + SHA-256 + 小包 + release 说明（可选 gh 发布）
  publish-release.ps1       没装 gh 时发 release：draft → 传资产 → 发布（token 走凭据管理器）
  make-payload.py           两个 RARDS APK 的差量 → payload.json + RARDS-payload-x.y.z.zip
  repack.py                 APK 字节级重打包（1.2 GB 也能几秒完成）
  inject.py                 官方 APK → 底包（改包名 / 插启动器 / 权限改名）；--probe 查官方版本
  patch-icon.py             换应用图标（自适应图标也好使，arsc 不动）
  patch-name.py             换应用名（resources.arsc 全局字符串池里等长替换）
  axml.py                   二进制 AndroidManifest 编辑器（注入 Activity / 补 filter / 加权限）
  patch-manifest.py         出包时改清单：补 SEND / 装权限 / 拆进程 / 允许转屏
  axml_test.py              axml.py 的自测（81 条断言，aapt2 反向验证）
  javatest/                 注入器 / AXML / 索引客户端 / 小包自更新的桌面测试
  pakinfo.py  verify-apk.py 校验
third_party/kmod/0.4.1/     内嵌的 kmod 库（MIT，含 LICENSE）
```

## 更新策略

- **RARDS 自己**（日常更新走这条）：发布源是 `Xuewu-awa/Rards` 的 GitHub release
  （<https://github.com/Xuewu-awa/Rards/releases>）。端上读 `payload.json`（几 KB）知道有没有新版、
  小包多大；入口就是**设置里那一行「RARDS 更新」**（开应用查一次 + 之后每 2 小时一次），
  用户点「现在更新」才下 `RARDS-payload-x.y.z.zip`（几 MB），换掉已装包里我们自己的文件、
  重签、装，进度就地显示在同一块盘子里。
- **kmod**：内嵌在包里，**随 RARDS 一起更新**。设置 → 关于里的「kmod 加载器」点一下会去 GitHub 读
  上游 latest release（标题里认 loader 版本），显示「0.4.1 · 最新」还是「上游 0.4.2」；
  上游有了也得等下一版 RARDS 出包带上。
- **游戏本体**（官方强制更新时才用）：设置里那一行「游戏更新」，点一下只查官方包版本
  （只下 3 小段，约 100 KB）；有新包自动跳到「游戏更新」页，在手机上直接下载 1.2 GB + 注入 +
  重签 + 安装（P0-3）。

## 许可

RARDS 自身：MIT（见 [LICENSE](LICENSE)）。
内嵌的 kmod loader 版权归 CCB-TEAM，同样 MIT，许可证见 `third_party/kmod/0.4.1/LICENSE`。
端内注入用的 apksig 来自 Android SDK（Apache-2.0）；AOSP testkey 是公开的测试密钥。
主题插画来自网络，版权归原作者；仅作个人主题使用，不在本项目的 MIT 许可范围内。
