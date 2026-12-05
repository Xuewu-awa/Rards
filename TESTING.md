# 真机测试清单（Niko OS 界面 · 0.6.3）

产物：`out/RARDS-0.6.3.apk`（**官方 1.61.27596 原包** → `tools/inject.py` 注入 → RARDS 启动器 +
kmod 0.4.1 + 端内注入器，约 1229 MB，AOSP testkey 重签）。底包是官方包，不是以前那个渠道包。

> 0.6 新增的几页（模组详情 / 发现 / 游戏更新 / 更新日志）在下面「五·五」一节；
> RARDS 小包自更新（0.6.2 起在设置里就地更）在「五·七」；其余流程和 0.5 一样，按原来的清单走。

这一版还换了**底包**：以前是同一个版本号的渠道分发包（带原生登录壳 / Appsflyer / `video.mp4`），
现在从官方 `kards.apk` 出包（多出来的东西全没了，`classes.dex` 也回到官方原样）。

代码上改了三块：`assets/manager.html`（设置里两个检查按钮 / 发现进底栏 / 制作组 / 手写更新日志）、
`classes2.dex`（端内注入 + 发现 + 小包自更新 + 深度校验）、
`AndroidManifest.xml`（装权限 + 允许转屏 + 启动器 configChanges）。

拆进程以后，桌面图标仍然是 `ModManagerActivity`，但它跑在 `:launcher` 进程；点「进入游戏」会先起
主进程里的 `BootstrapActivity`（在那里把 kmod 装进游戏进程），再拉游戏的 `SplashActivity`。

界面可以在电脑上先看，不用装机：

```powershell
python tools/build-ui.py
# 打开 temp/preview.html，420×935 的竖屏预览
# 也可以直接双击根目录 manager.html：没有 Android 桥时会自动灌演示数据，
# 成品图也会补一份到 niko/（APK 里只打包 assets/niko/）
# 或者直接看 docs/screenshots/
```

---

## 安装

```bash
adb install -r out/RARDS-0.6.3.apk
```

签名和上一版一致，覆盖安装即可，应用数据保留。

---

## 一、第一次打开

| 检查点 | 期望 |
|---|---|
| 桌面图标 | 是那只戴帽子的蓝色小 Niko（不是 KARDS 的星星） |
| 应用名 | 桌面、多任务、「应用信息」里都是 **RARDS**（不是 KARDS / 类名） |
| 开屏 | 全屏插画 + 居中免责声明纸片；点「我已阅读并同意」进首页 |
| 第二次打开 | 不再出开屏（`localStorage.rads.welcome3`）；想再看一次就清应用数据 |
| 首页 | Niko hero、`进入游戏`、模组 / 日志 / 安装 / 导出四个入口 |
| 长按左上角 | 按住 1.2 秒出 DEBUG 面板，松开不误触 |

---

## 二、五个窗口逐个点

底栏：首页 / 模组 / 发现 / 日志 / 设置。当前窗口的图标是提灯黄，顶部有一条小灯芯。

### 首页

| 操作 | 期望 |
|---|---|
| 「进入游戏」 | 启动游戏 |
| 「模组」/「日志」 | 切窗口 |
| 「安装」 | 文件选择器，选 `.kmod` / `.pak` |
| 「导出日志」 | 系统分享/保存面板出现 |

### 模组

| 操作 | 期望 |
|---|---|
| 筛选「全部 / 亮着 / 熄了 / 脚本 / 原生 / PAK」 | 卡片跟着变，右上角计数对 |
| 点卡片上的方灯开关 | 点亮/熄灯；`state.json` 里对应 id 增删；**卡片位置不动** |
| 卡片顺序 | pak 在前（按 `pak-order.txt`），模组在后按 `mtime` 倒序；开关不改变顺序 |
| 点卡片本体 | 进模组详情页：ID、文件名、版本、大小、依赖、权限、说明、标签（见「五·五」） |
| 详情页「设置项」 | 从底部弹出纸片抽屉（见下） |
| 详情页「删除」 | 二次确认；模组数据一起删 |
| pak 卡右侧 ↑ / ↓ | 卡片直接换序；`kmod/pak-order.txt` 行序跟着变（越靠后优先级越高）；第一 / 最后一项按钮是灰的 |
| 右下角「＋ 安装」 | 文件选择器；安装时出现装载页，完成后回列表并提示；`mods/` 里保留**原来的文件名** |
| 空列表 | 像素 Niko + `EMPTY BAG` + 三步指引 |

### 设置项（纸片抽屉）

| 操作 | 期望 |
|---|---|
| 开关 | 深色底 + 米色滑块的方开关 |
| 选择 | 一排纸片按钮，选中的变深色 |
| 数字 / 文本 | 可以直接输入 |
| 保存 | 抽屉收起，提示「存好了，重进游戏生效」；`kmod/data/<id>/settings.json` 有值 |
| 取消 / 点背景 | 收起，不写文件 |

### 日志

| 操作 | 期望 |
|---|---|
| 进入日志页 | 自动读 kmod 日志，时间戳压暗，`E/` 红、`W/` 黄、`I/` 蓝 |
| 刷新 | 重新读 400 行 |
| 读更多 | 读 2000 行 |
| 导出 | 日志导出到分享/保存面板 |
| 有崩溃记录 | 列表上方出现 CRASH 打印单：原因、最后 12 行、解除隔离 / 退出安全模式 / 看日志 |
| 运行状态 | 加载器、游戏版本、阶段、连续异常、日志大小、模组目录 |

### 设置

| 操作 | 期望 |
|---|---|
| 页面里随便点 | 只有被点的行有反应；**空响不会重打**，别的行不乱跳 |
| 游戏本体 | 显示版本；点一下进「游戏更新」页（检查官方版本 / 下载 / 注入 / 安装，见「五·五」） |
| kmod / RARDS | 显示版本；点一下去 GitHub 读上游 latest release：一致时行尾「最新」，上游更新时弹打印单（带 release 说明和下载页） |
| 安全模式 | 显示开/关；开着的时候点一下能退出（不闪退） |
| 隔离记录 | 显示条数；点一下 Toast 列出被隔离的模组 |
| 模组目录 | 完整路径，长路径换行不截断 |
| 空响 | 点一下纸片上的字会先乱码再解密成新的一句；语料是 `assets/text`（51 句），logcat 里能看到「共 51 行」 |
| 导出日志 | 分享/保存面板；如果 RARDS 自己崩过，文件末尾会带 `---- RARDS 自身崩溃记录 ----` |
| 关于 | RARDS / kmod / 游戏版本 |

---

## 二·五、从别的应用把文件送进来

三种都测：

1. **打开方式**（`ACTION_VIEW`）：文件管理器 / MT 管理器里长按 `.pak` → 打开方式 → RARDS
2. **QQ 收到的文件**：QQ 里点文件 → 用其他应用打开 → RARDS（QQ 给的是**无 type** 的 intent，
   清单里专门有一条不带 mimeType 的 VIEW filter 撑这个）
3. **分享**（`ACTION_SEND`）：浏览器下载完成后「分享到」RARDS

> 如果「打开方式」里干脆没有 RARDS，先看清单：
> `adb shell cmd package query-activities -a android.intent.action.VIEW -d file:///sdcard/x.pak -t application/octet-stream --brief`
> 和去掉 `-t` 的那条，应该都能查到 `com.xuewu.xards/.ModManagerActivity`。

| 检查点 | 期望 |
|---|---|
| 冷启动时发送 | 界面加载完才装，装完列表里出现、Toast 提示「装好了：<名字>」；大文件（>4 MB）会先亮装载页 |
| 应用已在前台时发送 | 直接装，列表立刻刷新 |
| `.kmod` / `.zip` / `.pak` | 都能装：`.kmod` / `.zip` 进 `mods/`（`.zip` 会改成 `.kmod`），`.pak` 进 `paks/` |
| 文件名 | `mods/`、`paks/` 里是**原来的名字**（不是 `kmod_upload_1234.kmod`） |
| `.xip` 整合包 | 就是装着几个 `.pak` 的 zip：解出来一个个装进 `paks/`，Toast「整合包装好了：N 个 pak」 |
| 名字看不出来后缀（`xxx.bin`） | 按内容认：有 `mod.json` → 模组，有 pak 尾部索引 → pak（文件名自动补 `.pak`） |
| 真装不了的文件 | 弹「安装失败」打印单，说明既没有 mod.json 也不是 pak，不崩 |

命令行复现（`file://` 只用于测试，真机走 `content://` 授权）：

```bash
adb shell am start -n com.xuewu.xards/com.xuewu.xards.ModManagerActivity \
  -a android.intent.action.VIEW \
  -d file:///sdcard/Android/media/com.xuewu.xards/kmod/测试.kmod -t application/octet-stream
```

---

## 三、kmod 加载器是否真的跑起来了

### 放测试模组

```bash
adb shell mkdir -p /sdcard/Android/media/com.xuewu.xards/kmod/mods
adb push out/hello_rads.kmod /sdcard/Android/media/com.xuewu.xards/kmod/mods/
```

### 启动

打开 RARDS → 「进入游戏」。第一次启动慢一点是正常的（kmod 要建目录 + 做引擎布局检测，
约 15 秒，之后有缓存）。

### 看三处

**1）游戏设置页**：应该出现 `kmod 0.4.1 release`，左侧多出一个 **Mods** 标签，里面能看到 `hello_rads`。

**2）日志**：

```bash
adb pull /sdcard/Android/media/com.xuewu.xards/kmod/logs/kmod.log
```

预期：

```
=== kmod loader 0.4.1 (release) started ===
...
[hello_rads] loaded
[hello_rads] kmod.version      = 0.4.1
[hello_rads] kmod.game_version = 1.61.27596
[hello_rads] kmod.paths.root   = /storage/emulated/0/Android/media/com.xuewu.xards/kmod
```

**最关键是最后一行**：包名必须是 `com.xuewu.xards`。如果是 `com.android1939.kardsapk`
或者别的，说明 kmod 的包名解析有问题。

**3）RARDS 的模组页**：`hello_rads` 应该亮着；关掉再进游戏，游戏里的 Mods 页应该也没勾选。

---

## 四、闪退回启动器（P0-1）

拆进程以后游戏崩了不会掉桌面了。**不用装崩溃模组也能测**：

```bash
# 1. 打开 RARDS，点「进入游戏」，等游戏起来
adb shell "ps -A | grep xuewu"
#    应该能看到两个进程：com.xuewu.xards:launcher（启动器）和 com.xuewu.xards（游戏）

# 2. 记下游戏进程的 pid，然后把它崩掉（模拟闪退）
adb shell "am crash $(adb shell pidof com.xuewu.xards)"

# 3. 一秒内应该自己回到 RARDS 首页，界面还是崩之前那一页（WebView 没重建）
adb shell "dumpsys activity activities | grep topResumedActivity"
```

| 检查点 | 期望 |
|---|---|
| 崩掉游戏进程 | 1 秒内回到 RARDS，不是桌面 |
| 回来后的界面 | 还是原来那一页，不用重新加载（`:launcher` 进程没死） |
| 崩溃卡 | 有 kmod 崩溃记录时自动弹「上次启动异常退出」；记录是空的就**不弹**（不误报） |
| 正常退出游戏 | 同样回启动器，不弹崩溃卡 |
| 第二次进游戏 | 主进程重新起来，`kmod.log` 里又是一轮 `kmod 0.4.1 ... loaded`，pak 挂载正常 |
| 点两次「进入游戏」 | 不会起两个游戏（第二次会被单例 SplashActivity 吸收） |

想连崩溃卡一起测，就照上面的格式伪造一份 kmod 的崩溃记录（游戏跑着的时候写，写完再崩）：

```bash
adb shell "printf 'kmod-crash\nmod:broken_demo:ProcessEvent\n' > /sdcard/Android/media/com.xuewu.xards/kmod/boot/crash.mark"
adb shell "printf 'crashes=1\nsafe=0\nphase=stable\n' > /sdcard/Android/media/com.xuewu.xards/kmod/boot/state.txt"
# 崩掉游戏进程 → 回启动器 → 应该弹「崩溃发生在运行模组「broken_demo」时」
# 点纸片右上角叉 = 记下这次（会写 quarantine.txt 并把 state.txt 归零）
```

测完记得清掉伪造记录：`adb shell rm -f .../boot/crash.mark`、`quarantine.txt`，
`state.txt` 写成 `crashes=0` / `safe=0` / `phase=stable`。

---

## 四·五、kmod 崩溃卡片（真崩溃才准，能测就测）

1. 装一个**故意写错的** Lua 模组，进游戏
2. 正常情况 Lua 报错不会崩游戏，只会 `load error` —— 这时模组卡上应该有红色「缺少 …」之类的问题
3. 真崩溃（游戏原生 SIGSEGV）时 kmod 会写 `boot/crash.mark`，回到启动器就弹 CRASH 打印单，
   日志页也有对应的 CRASH 卡片

故意写错的模组：

```bash
adb shell mkdir -p /sdcard/Android/media/com.xuewu.xards/kmod/mods/broken_test
adb shell "printf '{\"format\":2,\"id\":\"broken_test\",\"version\":\"0.0.1\"}' > /sdcard/Android/media/com.xuewu.xards/kmod/mods/broken_test/mod.json"
adb shell "printf 'this is not lua(' > /sdcard/Android/media/com.xuewu.xards/kmod/mods/broken_test/main.lua"
```

---

## 五、界面自适应

设计基准是 **420×935 CSS 视口（dpr 2.9，1220×2712）**。分别在窄屏、宽屏、矮屏上看：

| 检查点 | 期望 |
|---|---|
| 横向 | 任何宽度都不出现横向滚动；`进入游戏` 和底栏始终满宽 |
| 首页 hero | 不同高度不把标题/气泡压到 `进入游戏` 上 |
| 模组列表 | 卡片、开关不重叠；详情页按钮不顶到屏幕外 |
| 日志 | 终端高度不超过 44vh；超长行换行不撑破卡片 |
| 开屏免责声明纸片 | 矮屏（< 700px）可以上下滚动，按钮不被裁掉 |
| 底栏 | 有手势条/安全区的机型，底栏不被盖住（`env(safe-area-inset-bottom)`） |
| 字体 | 没有装 Noto Serif CJK 的机器上，纸片正文会回退到无衬线，仍然清晰 |

哪个机型还有东西被压掉，**截图 + 机型 + 分辨率**给我，我按那个尺寸调。

---

## 五·五、0.6 新增的几页（0.6.2 调整过入口）

底栏现在是**五格**：首页 / 模组 / 发现 / 日志 / 设置。详情、游戏更新、更新日志是子页，
左上角返回按钮回父页（发现从 0.6.2 起是底栏第三个窗口，不再是子页）。

### 模组详情（P2-1）

点模组 / pak 卡片的**本体**（不是开关、不是排序按钮）进详情。

| 检查点 | 期望 |
|---|---|
| 标题 / 类型 | 标题是模组名，右上角是 LUA / CPP / PAK |
| 状态块 | 灯（亮着 / 熄了）、类型、隔离、平台；下面一行是状态说明 |
| 信息 | ID、文件、版本 / 作者、大小、装入时间、依赖、权限 |
| 带 pak 的模组 | 出现「包含 N 个 pak」+ 具体名字 + 「更新会覆盖同名 pak」 |
| pak 的校验块 | 索引哈希一致 / 不一致；点「深度校验」读一遍包，给出逐文件哈希结果 |
| pak 的冲突 | 和别的 pak 撞资源时出现「冲突 N」按钮，点开列出具体资源路径 |
| 操作 | 熄灯 / 点亮、设置项、重载、解除隔离、删除；都只作用于这一个模组 |
| 返回 | 左上角返回回模组页，列表状态不丢 |

### 深度校验（P1-2）

| 检查点 | 期望 |
|---|---|
| 点「深度校验」 | 大包要等几秒到几十秒（要读一遍文件），期间界面不卡死 |
| 通过 | 打印单显示「逐文件哈希：全部通过（N 个文件）」 |
| 文件损坏 | 显示「有 N 个文件对不上」并列出路径 |
| 加密 pak | 「索引加密，只能校验索引哈希」，不误报 |
| 文件索引认不出来 | 老实说「这个包的文件索引格式没认出来，只校验了索引哈希」 |

### 发现（P1-5，0.6.2 起是底栏第三个窗口）

进窗口就自动拉 `kmod-index`；右上角刷新重新拉（fresh，不吃 10 分钟缓存）。

| 检查点 | 期望 |
|---|---|
| 首次进入 | 自动拉索引，状态行显示「模组索引 N 个」；标题旁边的小数字是条数 |
| 线路兜底 | 直连 `raw.githubusercontent.com` 不通时依次换 jsDelivr → gh-proxy；三条都不通才「拉不到索引：直连：…；jsDelivr：…；代理：…」 |
| 搜索 | 输名字 / 作者 / 说明能过滤；清空恢复 |
| 已装的模组 | 显示「已装 · 亮」；索引版本比本地新才出现「更新」 |
| 安装 | 确认后下载，状态行显示百分比；sha256 不对会报错、不安装 |
| 装完 | Toast「装好了」，模组窗口多一张卡，发现页徽标变成「已装」 |
| 网络不通 | 状态行说明拉不到索引，不崩；点刷新还能重试 |

### 游戏更新 / 端内注入（P0-3）

**设置 →「游戏更新」**那一行点一下就去问官方：已是最新只弹一句 Toast；有新包自动跳这一页
（这一页在 0.6.2 只负责游戏包，RARDS 自己的更新在设置里就地更）。

| 检查点 | 期望 |
|---|---|
| 进入 | 显示本机底包版本、剩余空间、testkey 状态 |
| 检查 | 只下 3 小段（约 100 KB），显示官方最新版本号 |
| 已是最新 | 提示「官方还是 x.y.z，不用更新」 |
| 空间不够 | 明确报「要 ≈3 GB，现在只剩 …」，不开始下载 |
| 下载 | 进度条 + 已下 / 总共 MB；中途退出再点会**续传**（`.part` 还在） |
| 取消 | 下一块停下来，`.part` 保留 |
| 注入 | 步骤日志：改清单 / 换名字 / 换图标 / 重签；大约十几秒到一分钟 |
| 安装 | 第一次会跳系统「允许安装未知应用」，授权后回来再点；系统安装器弹出确认 |
| 装完 | RARDS 变成新版本，模组 / pak / 日志都在；`update/` 里的临时包下次启动清掉 |
| 失败 | 打印单里说清哪一步失败；原安装不动，可以重试 |
| 没有签名钥匙 | 「游戏包」右上角显示「没有签名钥匙」，「下载并注入」是灰的 |

> 命令行核对：装完以后 `aapt2 dump badging` 的 `versionName` 应该变成官方新版本，
> 包名还是 `com.xuewu.xards`，`apksigner verify` 的证书 SHA-256 还是
> `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`。

### 更新日志（P2-3，0.6.2 改成手写时间线）

| 检查点 | 期望 |
|---|---|
| 设置 →「更新日志」 | 左边一条时间线，按版本倒序（V0.6.2 → 早期 V0.2 test） |
| 每一条 | 一行 `Vx.y.z · 日期 · 稳定版/测试版`，下面几条改动；最新一版是亮点 |
| 早期横屏版 | 中间有一条「早期横屏版（V0.2 – V0.4）」分隔，日期是「4月5日」这种写法 |
| 内容 | 和 `assets/changelog.json` / `CHANGELOG.md` 一致；不读 GitHub |
| 设置里那行 | 「更新日志」右边的版本号等于 `changelog.json` 里最新的那一版 |
| 老版本兼容 | 读不到 `changelog.json` 时用内置兜底，不白屏 |

### 关于 / 制作组（0.6.2）

| 检查点 | 期望 |
|---|---|
| 关于 | RARDS（`V0.6.2 · 1.61.27596`）、kmod 加载器、游戏版本都在 |
| kmod 加载器那一行 | 点一下提示「正在问上游 kmod…」，网络通就 Toast / 打印单说上游最新版 |
| 制作组 | 制作 / UI：氧化铜依旧CuO；作者主页：bilibili（点了跳浏览器）；特别感谢：大道理怪；开源地址：GitHub |
| 按钮 | 作者主页 / 开源地址点了都开浏览器，不白屏、不崩 |

### 两栏 / 横屏（P2-2）

| 检查点 | 期望 |
|---|---|
| 手机竖屏 | 和以前一样单栏 |
| 手机横屏 / 平板 | 模组、发现两列卡片；设置、详情两栏；更新日志单列时间线（别拉太宽） |
| 旋转 | 界面不重建（`configChanges`），当前页和滚动位置不跳 |
| 底栏 | 宽屏上收窄居中，不横贯整块屏幕 |
| 任何宽度 | 不出现横向滚动 |

---

## 五·六、0.6 死代码清理（C-1）回归

删掉的是「没人调的 14 个 JS 桥 + 旧 Paks 目录扫描 + 作弊扫描 + 旧导出流程」（约 2500 行）。
删完以后下面这些路径要确认还在：

| 路径 | 期望 |
|---|---|
| 首页「安装」/ 模组页「＋ 安装」 | 选择器能选文件并装进 `mods/` / `paks/` |
| 外部「打开方式」/「分享」 | `.kmod` / `.zip` / `.pak` / `.xip` 都能装（无类型 intent 也认） |
| 模组开关 / pak 换序 / 删除 | 都还生效，`state.json` / `pak-order.txt` 跟着写 |
| 进游戏 → 闪退 → 回启动器 | 1 秒内回来，崩溃卡还在 |
| 导出日志 | 里面还有「模组状态」一段（模组数 / pak 数 / 占用 / 冲突） |
| 设置页空响 | 点一下只换一句，不重打 |
| 关于页 | RARDS / kmod / 游戏版本都在 |

---

## 五·七、RARDS 小包自更新（0.6.1 起 / 0.6.2 改进设置里）

两条更新路别搞混：**RARDS 更新**只换我们自己的几 MB 文件（kmod 也内嵌在里面，跟着一起换），
**游戏更新**才碰那 1.2 GB。0.6.2 起检查更新就是设置里那两行，不再单独占一页。
桌面上能验的部分已经验过（见本节末尾），真机要补的是「系统安装器 + 真实网络」。

### 设置里那两行（0.6.2）

| 检查点 | 期望 |
|---|---|
| 设置 →「更新」 | 只有两行：「RARDS 更新」（右边是当前版本，如 `0.6.2`）和「游戏更新」（右边是游戏版本） |
| 点「RARDS 更新」 | Toast「正在检查…」→ 有新版本时版本号变成 `0.6.2 → 0.6.3`，并弹纸片 |
| 没有新版 | 版本号后面跟「· 已最新」，Toast「RARDS 已是最新（x.y.z）」 |
| 检查失败 | 版本号还在，右上角写「查不到」；不假装已是最新 |
| 点「游戏更新」 | 直接问官方版本；已是最新只 Toast，有新包才自动跳「游戏更新」页 |
| 冷启动 | 2–3 秒后静默查一次，之后**每 2 小时**一次；没新版什么都不弹 |
| 开屏还开着 | 先不查，等免责声明关掉再查（不会盖在开屏上） |
| 点「稍后」 | 这一版不再弹（重开也不弹）；下一版还会弹 |

### 新版纸片

| 检查点 | 期望 |
|---|---|
| 有新版 | 「RARDS x.y.z 可用」：本版 → 新版、小包大小 |
| 说明 | 优先用 `assets/changelog.json` 里这一版的条目（手写的）；没有才退回 release 说明 |
| 点「下载页」 | 浏览器打开 release 页 |
| 点「现在更新」 | 关弹窗、回设置页，**进度就地长在那一行下面**（不再跳页），直接开始 |
| 点「稍后」 | 弹窗关掉，这一版不再弹 |

### 下载 + 换文件 + 安装（进度在设置那块盘子里）

| 检查点 | 期望 |
|---|---|
| 进度块 | 出现进度条、一行细节（`下载小包 46% · 0.23 / 0.50 MB`）、取消按钮、日志尾 |
| 空间不够 | 立刻报「要 ≈2.6 GB，现在只剩 …」，不开始下载 |
| 下载小包 | 0.5 MB 左右，一两秒；日志里有「下载小包」 |
| 换文件 | 日志「换文件 0% → 99%」，1.2 GB 走磁盘速度（十几秒到一分钟） |
| 签名 + 验证 | 日志「签名」「验证」；失败会说清是哪一步 |
| 安装 | 系统安装器弹确认（第一次要允许「安装未知应用」）→ 点安装 |
| **MIUI 下的兜底**（0.6.3 起） | 会话被系统拒掉（`INSTALL_FAILED_ABORTED`）时**自动弹 MIUI 安装器**：先「安装包扫描中」，再「未查询到此应用的 ICP 备案信息 → 继续安装」，点完装好；`lastUpdateTime` 变了，打印单里能看到 `status=…` |
| 打印单 | 「RARDS 装不上」里带 `status=` 和 `INSTALL_FAILED_*`；下面有「用系统安装器装」按钮可以再试一次 |
| 装完重开 | 设置页 / 关于页版本变成新的；模组 / pak / 日志都还在 |
| 装完的临时文件 | `update/` 里那份 1.2 GB 当场删掉；没删掉的话下次启动也会删（「文件版本 ≤ 当前版本」） |
| 取消 | 下载中点了马上停；换文件中点了这一步走完就停，不留半截包 |
| 底包对不上 | 明确报「小包是给官方 X 底包的，你现在是 Y：请改用完整包」，不硬换 |
| 失败回滚 | 原安装一个字节不动；`update/` 里的小包留着，重试不用再下 |
| 关掉再进 | 失败原因还留在进度块里（`查不到` / `出错了` + 日志尾） |

### 桌面上已经验过的（不用真机）

```powershell
# 小包单元测试（合成包：换 / 加 / 删 / 对齐 / 校验 / 4 种失败路径，25 条）
java -cp "temp\paytest;build\javac;<apksigner.jar>" com.xuewu.xards.PayloadTest

# 真包端到端：0.6.2 + 小包 → 和整包 0.6.3 逐条目一致（名字 / 大小 / CRC）
java -cp "temp\paytest;build\javac;<apksigner.jar>" com.xuewu.xards.PayloadTest `
  --base out/RARDS-0.6.2.apk --payload out/payload/RARDS-payload-0.6.3.zip `
  --out temp/paytest/RARDS-self-0.6.3.apk --compare out/RARDS-0.6.3.apk
```

实测：**7.5 秒**把 0.6.2 换成 0.6.3（换了 3 个文件：`classes2.dex` / `assets/manager.html` /
`assets/changelog.json`，加 0 个、删 0 个），小包 532.1 KB，产物和整包
`compare-same-bytes` 全绿，`apksigner verify` 通过（v3）。
**桌面测不出「系统安装器那一关」**（0.6.2 装不上就是这一关），所以真机必须走到「点安装 → 装上」。

线上 release 也验过（v0.6.1 发布时 15 条全 PASS；v0.6.2 发布后同样是 **15/15**）：

```powershell
javac -encoding UTF-8 -nowarn -cp "build\javac;<apksigner.jar>;<android.jar>" -d temp\live tools\javatest\LiveCheck.java
java -cp "temp\live;build\javac;<apksigner.jar>;<android.jar>" com.xuewu.xards.LiveCheck `
  --base out/RARDS-0.6.1.apk --compare out/RARDS-0.6.3.apk
```

期望版本号从 `--compare` 的文件名（`RARDS-x.y.z.apk`）认；想显式给就加
`--expect 0.6.2 --from 0.6.1 --files 4`。国内直连 `github.com` 不通时给 JVM 挂代理：
`-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7877`。

它走的是端上同一份代码：`releases/latest` → `payload.json` → 下小包 → 换文件 + 重签 →
和整包逐条目一致。**真机只剩「系统安装器」那一下没验。**

---

## 六、出问题了看哪里

| 现象 | 关键信息 |
|---|---|
| 进游戏没变化 | `adb logcat -s ModManager:V` 找 `kmod: libkmod.so 已加载（游戏进程 com.xuewu.xards）` |
| 报 `UnsatisfiedLinkError` | `.so` 没进 APK 或 ABI 不对：`unzip -l out/RARDS-0.6.3.apk \| grep libkmod` |
| 加载了但游戏里没 Mods 标签 | `kmod.log` 里有没有 `this game build is not supported` |
| **游戏崩了还是掉桌面** | `adb shell "ps -A \| grep xuewu"` 里有没有 `:launcher`；没有就是清单没拆进程（`aapt2 dump xmltree --file AndroidManifest.xml out/RARDS-0.6.3.apk \| grep process`） |
| 点「进入游戏」没反应 / 报 `ActivityNotFound` | 清单里缺 `com.xuewu.xards.BootstrapActivity`（`tools/patch-manifest.py` 应该在出包时插进去） |
| 进了游戏但 kmod 没加载 | 看 `BootstrapActivity` 有没有跑：`adb logcat -s ModManager:V \| grep bootstrap` |
| **RARDS 自己闪退** | `adb pull /sdcard/Android/media/com.xuewu.xards/kmod/logs/app-crash.log`（含完整栈）；导出日志里也会带 |
| RARDS 更新「查不到」 | `adb logcat -s ModManager:V \| grep -i github`／导出日志里搜「RARDS 自更新」；`api.github.com` 被墙时只有直连（小包下载才有代理兜底） |
| RARDS 更新「换个底包」报错 | 设备上的包和 release 不是同一个官方包：`aapt2 dump badging` 看 `versionName`，对不上就下完整包 |
| 更新完版本号没变 | release 的 tag / 标题 / `payload.json.version` 三处要一致；`classes2.dex` 没换成功时界面里的 `RARDS_VERSION` 还是旧的 |
| 小包装不上（`INSTALL_FAILED_*`） | 先看是不是同一把 testkey（`apksigner verify --print-certs` 的 SHA-256 应是 `a40da8…bf5dc`），再看 `.so` 有没有掉对齐（`zipalign -c -p 4`） |
| 界面白屏 / 少元素 | `adb logcat -s chromium:V ModManager:V`，看 `JS ERROR` 或 `console[...]` |
| 「打开方式」里没有 RARDS | 清单缺 VIEW filter：`cmd package query-activities -a android.intent.action.VIEW -d file:///sdcard/x.pak --brief`；带/不带 `-t` 都要命中 |
| 界面元素错位 | 先在电脑开 `temp/preview.html?q=tab%3Dmods%26demo%3D1%26nowelcome%3D1` 复现，再对照 `docs/screenshots/` |
| 像素字没出来 | 看是不是 `.pix` 的 `data-pix` 拼错；`tools/build-ui.py` 会做 id 自检，但不会查 `data-pix` |
| 模组装进去但游戏里没有 | 文件名必须以 `.kmod` 结尾（kmod 只扫这个后缀），且包里 `mod.json` 的 `id` 要合法 |

界面自检（无头 Edge，53 条）：

```powershell
python tools/build-ui.py
# 然后打开 temp/preview/manager.html?demo=1&nowelcome=1&noerror&selftest=1&tab=mods
# 页面底部 <pre id="selftest"> 全是 PASS
```

清单自检（改二进制清单的 81 条断言，会真的打一份测试 APK 让 aapt2 反向验证）：

```powershell
python tools/axml_test.py
```

---

## 七、回滚

`RARDS_1.61.27596.apk.1` 是原来的包，同样覆盖安装即可（签名一样）。

RARDS 自更新装坏了也能退：`out/` 里每个版本的 APK 都是同一把 testkey 签的，
直接用文件管理器点它覆盖安装就回到那一版（`versionCode` 相同，装得上）。
`.kmod` / pak / 日志都在 `Android/media/<包名>/kmod/`，退版本不动它们。
