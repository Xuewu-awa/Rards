# RARDS 构建脚本：Java 源码 → classes2.dex
#
# 用法：
#   pwsh -File tools\build.ps1            # 增量构建
#   pwsh -File tools\build.ps1 -Clean     # 先清空 build\
#
# 产物：build\classes2.dex
# 依赖：JDK（javac）、Android SDK build-tools（d8）、android.jar
# 本机可用位置：E:\ads\jbr、E:\jdks\jdk-17.0.2、E:\Android\Sdk

[CmdletBinding()]
param(
    [switch]$Clean,
    [switch]$SkipDex,
    # RARDS 自己的 GitHub 仓库（owner/name）；给了就写进 RardsBuild.RELEASE_API
    [string]$ReleaseRepo = ''
)

$ErrorActionPreference = 'Stop'

$Root        = Split-Path -Parent $PSScriptRoot
$SourceFile  = Join-Path $Root 'ModManagerActivity.java'
$BuildDir    = Join-Path $Root 'build'
$ClassesDir  = Join-Path $BuildDir 'javac'
$DexDir      = Join-Path $BuildDir 'dex'
$DexOutput   = Join-Path $BuildDir 'classes2.dex'

$MinApi = 28   # 与 AndroidManifest 的 minSdkVersion 一致
$ApiJar = 35

function Write-Step($msg) { Write-Host "[$msg]" -ForegroundColor Cyan }
function Write-Ok($msg)   { Write-Host "  $msg" -ForegroundColor Green }
function Fail($msg)       { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

if ($Clean -and (Test-Path $BuildDir)) {
    Remove-Item $BuildDir -Recurse -Force
}

# ---------------------------------------------------------------- 1. JDK
Write-Step '1/4 定位 JDK'
$jdkCandidates = @()
if ($env:JAVA_HOME) { $jdkCandidates += $env:JAVA_HOME }
$jdkCandidates += @(
    'E:\ads\jbr',
    'E:\jdks\jdk-17.0.2',
    'C:\Program Files\Android\Android Studio\jbr'
) | Where-Object { $_ }
$JdkHome = $null
foreach ($c in $jdkCandidates) {
    if (Test-Path (Join-Path $c 'bin\javac.exe')) { $JdkHome = $c; break }
}
if (-not $JdkHome) {
    $onPath = Get-Command javac -ErrorAction SilentlyContinue
    if ($onPath) { $JdkHome = Split-Path (Split-Path $onPath.Source -Parent) -Parent }
}
if (-not $JdkHome) { Fail '找不到 JDK，请设置 JAVA_HOME' }
Write-Ok $JdkHome
$env:JAVA_HOME = $JdkHome

# ---------------------------------------------------------------- 2. SDK
Write-Step '2/4 定位 Android SDK'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME }
       elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
       else { 'E:\Android\Sdk' }
if (-not (Test-Path $sdk)) { Fail "找不到 Android SDK: $sdk" }

$bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
      Where-Object { Test-Path (Join-Path $_.FullName 'd8.bat') } |
      Sort-Object { [version]$_.Name } -Descending |
      Select-Object -First 1
if (-not $bt) { Fail '找不到带 d8.bat 的 build-tools' }
Write-Ok ("build-tools " + $bt.Name)

$jar = Join-Path $sdk "platforms\android-$ApiJar\android.jar"
if (-not (Test-Path $jar)) { Fail "找不到 $jar" }
Write-Ok "android.jar API $ApiJar"

# 端内注入用 apksig（和 SDK 里的 apksigner 同一份代码，Apache-2.0）。
# 它只依赖 JDK + 自带的一份 conscrypt，d8 能直接吃；注意是 build-tools 里的 lib\apksigner.jar。
$ApksigJar = Join-Path $bt.FullName 'lib\apksigner.jar'
if (-not (Test-Path $ApksigJar)) { Fail "找不到 $ApksigJar（端内注入的签名器）" }
Write-Ok ("apksig " + [math]::Round((Get-Item $ApksigJar).Length / 1KB, 0) + " KB")

# ---------------------------------------------------------------- 3. javac
Write-Step '3/4 编译 Java'
# 出包时才知道的常量（图标条目 / 发布源）。图标条目要问 aapt2，所以放在编译前：
# 值会被编进 dex，make-apk 阶段再改就来不及了。
$genArgs = @('tools\gen-build-config.py')
$baseForGen = Join-Path $Root 'build\tmp\RARDS-base.apk'
if (Test-Path $baseForGen) {
    $genArgs += @('--apk', $baseForGen, '--aapt2', (Join-Path $bt.FullName 'aapt2.exe'))
}
if ($ReleaseRepo) { $genArgs += @('--release-repo', $ReleaseRepo) }
& python @genArgs
if ($LASTEXITCODE -ne 0) { Fail 'gen-build-config.py 失败' }

New-Item -ItemType Directory -Force -Path $ClassesDir | Out-Null
$Sources = @($SourceFile)
$SrcDir = Join-Path $Root 'src'
if (Test-Path $SrcDir) {
    $Sources += Get-ChildItem $SrcDir -Recurse -Filter *.java | ForEach-Object { $_.FullName }
}
# tools\inject.py 生成的底包指纹（OfficialPackage.java），没有就编不过：
# UpdateCheck.java / ModManagerActivity.java 都直接引用它
$GenDir = Join-Path $BuildDir 'gen'
$genJava = Join-Path $GenDir 'com\xuewu\xards\OfficialPackage.java'
if (-not (Test-Path $genJava)) {
    Fail "缺少 $genJava —— 先跑 python tools\inject.py（它会按官方包生成指纹）"
}
$Sources += Get-ChildItem $GenDir -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Write-Ok ("源文件 " + $Sources.Count + " 个")
& (Join-Path $JdkHome 'bin\javac.exe') `
    --release 8 -encoding UTF-8 -nowarn `
    -cp ($jar + ';' + $ApksigJar) -d $ClassesDir @Sources
if ($LASTEXITCODE -ne 0) { Fail 'javac 失败' }
$classCount = (Get-ChildItem $ClassesDir -Recurse -Filter *.class).Count
Write-Ok "$classCount 个 class"

if ($SkipDex) { Write-Ok '跳过 d8'; exit 0 }

# ---------------------------------------------------------------- 4. d8
Write-Step '4/4 d8 → classes2.dex'
New-Item -ItemType Directory -Force -Path $DexDir | Out-Null
Get-ChildItem $DexDir -File -ErrorAction SilentlyContinue | Remove-Item -Force

# 先打成 jar 再喂给 d8：class 一多（110+ 个）直接把路径全拼到命令行会超 Windows 长度上限
$classJar = Join-Path $BuildDir 'classes.jar'
if (Test-Path $classJar) { Remove-Item $classJar -Force }
& (Join-Path $JdkHome 'bin\jar.exe') cf $classJar -C $ClassesDir .
if ($LASTEXITCODE -ne 0) { Fail 'jar 打包失败' }

& (Join-Path $bt.FullName 'd8.bat') --release --min-api $MinApi --lib $jar `
    --output $DexDir $classJar $ApksigJar
if ($LASTEXITCODE -ne 0) { Fail 'd8 失败' }

$produced = Join-Path $DexDir 'classes.dex'
if (-not (Test-Path $produced)) { Fail 'd8 没有产出 classes.dex' }
Move-Item $produced $DexOutput -Force
Write-Ok ("classes2.dex " + [math]::Round((Get-Item $DexOutput).Length / 1KB, 1) + " KB")
Write-Host "  产物: $DexOutput" -ForegroundColor DarkGray
