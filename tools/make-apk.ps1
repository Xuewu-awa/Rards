# RARDS 出包脚本：重打包 → 对齐 → 签名
#
# 用法：
#   pwsh -File tools\make-apk.ps1
#   pwsh -File tools\make-apk.ps1 -Base build\tmp\RARDS-base.apk -Out out\RARDS-1.61.27596.apk
#
# 做的事：
#   1. 用 build\classes2.dex 替换 / 新增包里的 classes2.dex
#   2. 塞进 assets\manager.html、assets\loading.html、assets\niko\*、lib\arm64-v8a\libkmod*.so
#   3. 改清单（tools\patch-manifest.py：补 SEND + 启动器独立进程 + 插 BootstrapActivity）
#   4. 删掉旧签名
#   5. zipalign -p 4，再用 AOSP testkey 重签
#
# 底包两种都行：
#   · tools\inject.py 刚注入的官方包（干净，推荐）
#   · 上一版 RARDS 包（就地升级）
# 因为 repack 用的是 --put（有就替换、没有就新增）。
#
# 前提：先跑 tools\build.ps1 生成 build\classes2.dex

[CmdletBinding()]
param(
    [string]$Base = 'build\tmp\RARDS-base.apk',
    [string]$Out  = 'out\RARDS-kmod-dev.apk',
    [string]$Dex  = 'build\classes2.dex',
    [string]$KmodDir = 'third_party\kmod\0.4.1\arm64-v8a',
    [string]$Key  = 'tools\keys\testkey.pk8',
    [string]$Cert = 'tools\keys\testkey.x509.pem',
    [string[]]$Assets = @('manager.html', 'temp\loading.html', 'assets\changelog.json'),
    # 目录里的每个文件原样塞到 assets/ 下的同名子目录（主题图片走这里）
    [string[]]$AssetDirs = @('assets\niko'),
    # 旧版（横屏那版）随包带的东西：空响语料 text、背景视频、字体、插画、示例整合包。
    # 新版界面不用 video/mono/picture，但用户要「文件复制全」，就照旧带上；
    # 想要瘦一点就加 -SkipLegacy（text 无论如何都会带上，它是 空响 的语料）。
    [string[]]$LegacyAssets = @('assets\text', 'assets\video.mp4', 'assets\mono.ttf',
                                'assets\picture1.png', 'assets\picture2.png',
                                'assets\sample-bundle.xip'),
    [switch]$SkipLegacy,
    # 应用图标：换掉底包里那张图（自适应图标也行），resources.arsc 不动
    [string]$Icon = 'assets\icon\rards.png',
    [switch]$SkipAlign
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

function Write-Step($msg) { Write-Host "[$msg]" -ForegroundColor Cyan }
function Write-Ok($msg)   { Write-Host "  $msg" -ForegroundColor Green }
function Fail($msg)       { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

foreach ($p in @($Base, $Dex, $Key, $Cert, (Join-Path $KmodDir 'libkmod.so'), (Join-Path $KmodDir 'libkmodcore.so'))) {
    if (-not (Test-Path $p)) {
        if ($p -eq $Base) { Fail "缺少底包: $p（先跑 python tools\inject.py）" }
        Fail "缺少文件: $p"
    }
}

# ---------------------------------------------------------------- 工具
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME }
       elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
       else { 'E:\Android\Sdk' }
$bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
      Where-Object { (Test-Path (Join-Path $_.FullName 'zipalign.exe')) -and (Test-Path (Join-Path $_.FullName 'apksigner.bat')) } |
      Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $bt) { Fail '找不到 build-tools（zipalign / apksigner）' }

$jdk = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'E:\ads\jbr' }
if (-not (Test-Path (Join-Path $jdk 'bin\java.exe'))) { Fail "找不到 JDK: $jdk" }
$env:JAVA_HOME = $jdk
$env:PATH = (Join-Path $jdk 'bin') + ';' + $env:PATH

$python = 'C:\Users\Administrator\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe'
if (-not (Test-Path $python)) { $python = 'python' }

New-Item -ItemType Directory -Force -Path (Split-Path -Parent (Join-Path $Root $Out)) | Out-Null
$tmp = Join-Path $Root 'build\tmp'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$unsigned = Join-Path $tmp 'unsigned.apk'
$aligned  = Join-Path $tmp 'aligned.apk'
$final    = Join-Path $Root $Out

# ---------------------------------------------------------------- 1. 重打包
Write-Step '1/3 重打包（字节级搬运，不重新压缩）'
$sw = [Diagnostics.Stopwatch]::StartNew()

$repackArgs = @(
    '--src', (Join-Path $Root $Base),
    '--out', $unsigned,
    # --put：条目有就替换、没有就新增。底包可能是刚注入的官方包（没有 classes2.dex /
    # assets / libkmod*.so），也可能是上一版 RARDS（有），两种都得能出包。
    '--put', "classes2.dex=$(Join-Path $Root $Dex):deflate"
)
foreach ($asset in $Assets) {
    $src = Join-Path $Root $asset
    if (-not (Test-Path $src)) { Fail "缺少资源: $asset" }
    $repackArgs += @('--put', ("assets/{0}={1}:deflate" -f [IO.Path]::GetFileName($asset), $src))
}
foreach ($asset in $LegacyAssets) {
    if ($SkipLegacy -and $asset -ne 'assets\text') { continue }
    $src = Join-Path $Root $asset
    if (-not (Test-Path $src)) { Fail "缺少资源: $asset" }
    $repackArgs += @('--put', ("assets/{0}={1}:deflate" -f [IO.Path]::GetFileName($asset), $src))
}
foreach ($dir in $AssetDirs) {
    $full = Join-Path $Root $dir
    if (-not (Test-Path $full)) { Fail "缺少资源目录: $dir" }
    $sub = Split-Path $dir -Leaf
    Get-ChildItem $full -File | ForEach-Object {
        $repackArgs += @('--put', ("assets/{0}/{1}={2}:deflate" -f $sub, $_.Name, $_.FullName))
    }
}
# 图标：清单里的 android:icon 是个资源 id，自适应图标再往下一层才落到 PNG 文件。
# 查出来是哪个条目（比如 res/I1.png），把那文件换掉就行。
if (-not $SkipAlign -and (Test-Path (Join-Path $Root $Icon))) {
    $iconLines = & $python (Join-Path $Root 'tools\patch-icon.py') --apk (Join-Path $Root $Base) `
        --aapt2 (Join-Path $bt.FullName 'aapt2.exe') --print-entry
    if ($LASTEXITCODE -ne 0 -or -not $iconLines) { Fail 'patch-icon.py 失败（找不到图标资源）' }
    foreach ($entry in $iconLines) {
        $entry = $entry.Trim()
        if (-not $entry) { continue }
        $repackArgs += @('--put', ("{0}={1}:deflate" -f $entry, (Join-Path $Root $Icon)))
    }
    Write-Ok ("图标 → " + ($iconLines -join ', '))
} elseif (Test-Path (Join-Path $Root $Icon)) {
    Write-Host "  （-SkipAlign：跳过图标替换）" -ForegroundColor DarkGray
}

# 应用名：「应用信息」里显示的是 <application android:label> 指向的那个字符串
# （清单里只能写资源 id，写字符串系统会退回显示类名）。直接在 resources.arsc 的
# 全局字符串池里做等长替换 KARDS → RARDS，池里偏移一个都不动。
$nameOut = Join-Path $tmp 'resources.arsc'
& $python (Join-Path $Root 'tools\patch-name.py') --apk (Join-Path $Root $Base) --out $nameOut
if ($LASTEXITCODE -ne 0) { Fail 'patch-name.py 失败' }
if (Test-Path $nameOut) { $repackArgs += @('--put', ("resources.arsc={0}:store" -f $nameOut)) }

$repackArgs += @(
    '--put', ("lib/arm64-v8a/libkmod.so=" + (Join-Path $Root $KmodDir) + '\libkmod.so:store'),
    '--put', ("lib/arm64-v8a/libkmodcore.so=" + (Join-Path $Root $KmodDir) + '\libkmodcore.so:store'),
    # 端内自更新要用的签名钥匙（AOSP testkey，本来就是公开的测试密钥）：
    # 没有它，手机上注入出来的包装不上（签名不同没法覆盖安装）。
    '--put', ("assets/sign/testkey.pk8=" + (Join-Path $Root 'tools\keys\testkey.pk8') + ':deflate'),
    '--put', ("assets/sign/testkey.x509.pem=" + (Join-Path $Root 'tools\keys\testkey.x509.pem') + ':deflate'),
    '--drop-signatures'
)

# 清单：补一个 SEND intent-filter（「分享到 RARDS」）。只追加这一段，其余字节不动。
$manifestXml = Join-Path $tmp 'AndroidManifest.xml'
& $python (Join-Path $Root 'tools\patch-manifest.py') --apk (Join-Path $Root $Base) --out $manifestXml
if ($LASTEXITCODE -ne 0) { Fail 'patch-manifest.py 失败' }
$repackArgs += @('--replace', ("AndroidManifest.xml={0}:deflate" -f $manifestXml))

& $python (Join-Path $Root 'tools\repack.py') @repackArgs
if ($LASTEXITCODE -ne 0) { Fail 'repack.py 失败' }
$sw.Stop()
Write-Ok ("{0:N1} MB，{1:N1} 秒" -f ((Get-Item $unsigned).Length / 1MB), $sw.Elapsed.TotalSeconds)

# ---------------------------------------------------------------- 2. 对齐
$input = $unsigned
if (-not $SkipAlign) {
    Write-Step '2/3 zipalign -p 4'
    $sw = [Diagnostics.Stopwatch]::StartNew()
    & (Join-Path $bt.FullName 'zipalign.exe') -p -f 4 $unsigned $aligned
    if ($LASTEXITCODE -ne 0) { Fail 'zipalign 失败' }
    $sw.Stop()
    Write-Ok ("{0:N1} 秒" -f $sw.Elapsed.TotalSeconds)
    $input = $aligned
}

# ---------------------------------------------------------------- 3. 签名
Write-Step '3/3 apksigner 签名（AOSP testkey / MT 默认签名）'
$sw = [Diagnostics.Stopwatch]::StartNew()
& (Join-Path $bt.FullName 'apksigner.bat') sign `
    --key (Join-Path $Root $Key) --cert (Join-Path $Root $Cert) `
    --min-sdk-version 28 --max-sdk-version 35 `
    --v2-signing-enabled true --v3-signing-enabled true `
    --out $final $input
if ($LASTEXITCODE -ne 0) { Fail 'apksigner 失败' }
$sw.Stop()
Write-Ok ("{0:N1} 秒" -f $sw.Elapsed.TotalSeconds)

& (Join-Path $bt.FullName 'apksigner.bat') verify --print-certs $final | Select-Object -First 6
if ((Test-Path (Join-Path $Root $Icon)) -and -not $SkipAlign) {
    & $python (Join-Path $Root 'tools\patch-icon.py') --verify --apk $final --icon (Join-Path $Root $Icon)
    if ($LASTEXITCODE -ne 0) { Fail '图标自检失败：成品里那张图不是 assets\icon\rards.png' }
}
& $python (Join-Path $Root 'tools\patch-name.py') --verify --apk $final
if ($LASTEXITCODE -ne 0) { Fail '应用名自检失败：resources.arsc 里还没有 RARDS' }

Remove-Item $unsigned, $aligned -Force -ErrorAction SilentlyContinue
Write-Host "`n产物: $final  ($([math]::Round((Get-Item $final).Length/1MB,1)) MB)" -ForegroundColor Green
