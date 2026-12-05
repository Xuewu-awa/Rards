# 发布流程

一条命令能从官方包出到「可以发 GitHub release」的成品（APK + 自更新小包 + 校验值）。
这里的每一步都能单跑，出问题时按顺序重来即可（工具都是幂等的）。

## 0. 先确认官方版本

```powershell
python tools/inject.py --probe
```

只下 3 小段（约 100 KB），报远端 `versionName` / `versionCode` 和本地 `kards.apk` 对不对得上。
官方出新包时，**先把 `kards.apk` 换成新的官方包**，再往下走。

> 换了官方包 = 底包换了，旧的小包全部作废（`base` 对不上会拒绝）。
> 这一版必须发**完整包**，用户的 RARDS 自更新会提示「请改用完整包」。

## 1. 改版本号和更新日志

- `src/com/xuewu/xards/KmodStore.java` → `RARDS_VERSION`（比如 `0.6.2`）
- `assets/changelog.json` → 加一条（界面「设置 → 更新日志」读这个）。**0.6.2 起这一份是手写的时间线**
  （`version` / `date` / `tag` / `title` / `items`，早期版本用 `section` 分一段），
  新版弹窗里的「这版更新了什么」也优先读它 —— 所以别把 GitHub 的 release 说明直接粘进来
- `CHANGELOG.md` → 同一份内容（仓库 / release 页看这个）

## 2. 出底包 → 编译 → 出包

```powershell
# 官方包 → 底包（改包名 / 插启动器 / 权限跟着改名；只改清单，1.2 GB 约 3 秒）
python tools/inject.py --src kards.apk --out build/tmp/RARDS-base.apk

# 编译 Java（会先按底包查图标条目，再生成 RardsBuild.java）
# -ReleaseRepo 填 RARDS 自己的 GitHub 仓库：自更新读它的 release
pwsh -File tools/build.ps1 -ReleaseRepo Xuewu-awa/Rards

# 塞东西 + 补 SEND / 拆进程 / 装权限 + 对齐 + 签名
pwsh -File tools/make-apk.ps1 -Out out/RARDS-0.6.2.apk
```

产物：`out/RARDS-0.6.2.apk`（约 1.23 GB，AOSP testkey 签的，可覆盖安装）。

## 3. 打 release（可选一键）

```powershell
pwsh -File tools/release.ps1 -Version 0.6.2 -Publish
```

它做四件事：

1. 跑一遍 2 的流程，出 `out/RARDS-0.6.2.apk`（`-From` 可以指定「上一版」的 APK）；
2. 算 SHA-256，写 `out/SHA256SUMS.txt` 和 `out/release-0.6.2.md`（从 `CHANGELOG.md` 抽这一版）；
3. 和上一版做差量，出 `out/payload/payload.json` + `out/payload/RARDS-payload-0.6.2.zip`；
4. 带 `-Publish` 且装了 `gh` 时，`gh release create v0.6.2` 把四个文件一起传上去
   （APK + 小包 + payload.json + 校验值）。**没装 `gh` 就用 `tools/publish-release.ps1`**（见第 6 节）。

上一版 APK 自动在 `out\RARDS-<x.y.z>.apk` 里找版本号最高的那份；找不到就只发整包。
也可以显式给：

```powershell
pwsh -File tools/release.ps1 -Version 0.6.2 -From out/RARDS-0.6.1.apk
```

不想用脚本也行：手动跑 2，再单独做小包，然后

```powershell
python tools/make-payload.py --from out/RARDS-0.6.1.apk --to out/RARDS-0.6.2.apk `
    --version 0.6.2 --out out/payload
gh release create v0.6.2 out/RARDS-0.6.2.apk out/SHA256SUMS.txt `
    out/payload/RARDS-payload-0.6.2.zip out/payload/payload.json `
    --title "RARDS 0.6.2" --notes-file out/release-0.6.2.md
```

## 4. 两种更新怎么查到新版本

RARDS 端上有两条完全独立的更新路径：

| | RARDS 本体（日常） | 游戏包（KARDS 强制更新） |
|---|---|---|
| 查什么 | GitHub `/repos/Xuewu-awa/Rards/releases/latest` | 官方 APK 的 3 小段（约 100 KB）读 `versionName` |
| 下多少 | `RARDS-payload-x.y.z.zip`，几 MB | 官方整包 1.2 GB，可断点续传 |
| 干什么 | 用**已装的包**换掉我们自己的文件（dex / manager.html / changelog / libkmod*.so / 清单 / arsc）→ 重签 → 装 | 改清单 / 名字 / 图标 → 塞 dex + kmod → 重签 → 装 |
| 什么时候 | 开应用查一次 + 每 2 小时一次；用户点「现在更新」 | 官方强制更新、旧包装不上游戏时 |

RARDS 本体的 release 有两条硬要求（少了就走不了自更新）：

- **tag 或标题里要有一个 x.y.z 版本号**（`v0.6.2` / `RARDS 0.6.2` 都认）；
- **必须带 `payload.json` + `RARDS-payload-x.y.z.zip` 两个资产**。
  没带的话端上只会提示「这个 release 没带小包（旧版本，只能在下载页换整包）」。

`payload.json` 里的 `version` 也要写这一版的版本号：端上拿它和 `KmodStore.RARDS_VERSION` 比。
两个都得对，否则会出现「界面说有新版、装完版本号没变」这种事。

没配发布源（`RardsBuild.RELEASE_API` 空）时，界面显示「查不了」，**不会假装已是最新**；
仓库建了但还没发过 release 时，会明确说「仓库里还没有 release」。

## 5. 发布前自检

```powershell
# 清单 81 条断言（会真的打测试 APK 让 aapt2 反向验证）
python tools/axml_test.py

# 界面：50 条无头自检（Edge）
python tools/build-ui.py
# 打开 temp/preview/manager.html?selftest=1&nowelcome=1
# 页面底部 <pre id="selftest"> 全是 PASS

# 小包：合成包 25 条 + 真包端到端（0.6.1 + 小包 → 和整包逐条目一致）
$apksig = 'E:\Android\Sdk\build-tools\36.0.0\lib\apksigner.jar'
java -cp "temp\paytest;build\javac;$apksig" com.xuewu.xards.PayloadTest
java -cp "temp\paytest;build\javac;$apksig" com.xuewu.xards.PayloadTest `
  --base out/RARDS-0.6.1.apk --payload out/payload/RARDS-payload-0.6.2.zip `
  --out temp/paytest/RARDS-self-0.6.2.apk --compare out/RARDS-0.6.2.apk

# 成品：包名 / 版本 / 启动器 / 权限 / 签名 / 对齐
$bt = 'E:\Android\Sdk\build-tools\36.0.0'
& "$bt\aapt2.exe" dump badging out\RARDS-0.6.2.apk | Select-String "package:|launchable-activity|REQUEST_INSTALL"
& "$bt\apksigner.bat" verify --print-certs out\RARDS-0.6.2.apk
& "$bt\zipalign.exe" -c -p 4 out\RARDS-0.6.2.apk
```

真机回归清单见 [TESTING.md](../TESTING.md)。

## 6. 发完以后

- 端上**每次打开应用查一次，之后每 2 小时一次**；也可以点设置里那一行「RARDS 更新」手动查；
- 用户点「稍后」的那一版不再弹，出下一版时还会弹；
- 只有发在 **latest** release 上的小包会被看到（预发布 / draft 不算）。

发布完先在电脑上跑一遍线上包，别等装到手机上才发现少传了文件：

```powershell
$apksig  = 'E:\Android\Sdk\build-tools\36.0.0\lib\apksigner.jar'
$android = 'E:\Android\Sdk\platforms\android-35\android.jar'
javac -encoding UTF-8 -nowarn -cp "build\javac;$apksig;$android" -d temp\live tools\javatest\LiveCheck.java
java -cp "temp\live;build\javac;$apksig;$android" com.xuewu.xards.LiveCheck `
  --base out/RARDS-0.6.1.apk --compare out/RARDS-0.6.2.apk
```

`LiveCheck` 走的是**端上同一份代码**：读 `releases/latest` → 找到 `payload.json` → 验版本 / 底包 /
文件数 → 下小包（`Catalog.download`，自带 sha256）→ 换文件 + 重签 → 和整包逐条目比对。
15 条断言全 PASS 才算这一版发对了（v0.6.1 / v0.6.2 实测都是 15/15）。

期望版本号默认从 `--compare` 的文件名（`RARDS-x.y.z.apk`）认，想显式给就加
`--expect 0.6.2 --from 0.6.1 --files 4`；直连 `github.com` 不通时给 JVM 挂代理
（`-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7877`）。

> 没装 `gh` 也能发：`pwsh -File tools/publish-release.ps1 -Version 0.6.2` 用凭据管理器里存的那把
> git token（scope 要 `repo`），先建 draft → 传四个资产 → 全传完才 `draft:false`
> （半成品 release 不会被 `/releases/latest` 看到）。重跑会跳过同名同大小的资产，
> API 调用自带 8 次重试，curl 上传带 `--retry 5`。
> **代理的坑**：`github.com` / `uploads.github.com` 走本地代理可能 TLS 握手失败（时通时断），
> 而 `api.github.com` / 资产上传**直接连反而稳** —— 发的时候把 `HTTP(S)_PROXY` 去掉再跑。
> 1.23 GB 的 APK 上传实测：0.6.1 直连 2.49 MB/s / 493 秒；0.6.2 直连 **4.57 MB/s / 269 秒**。
