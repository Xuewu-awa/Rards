# RARDS 一键出包 + 打 release
#
#   pwsh -File tools\release.ps1 -Version 0.6.1
#   pwsh -File tools\release.ps1 -Version 0.6.1 -From out\RARDS-0.6.0.apk   # 指定上一版（做小包）
#   pwsh -File tools\release.ps1 -Version 0.6.1 -Publish                     # 装了 gh 才真发
#
# 做的事：
#   1. 检查 / 注入官方包 → 编译 → 出包（tools\inject.py、build.ps1、make-apk.ps1）
#   2. 算 SHA-256，写 out\SHA256SUMS.txt 和 out\release-<版本>.md
#   3. 和上一版 APK 做差量 → out\payload\payload.json + RARDS-payload-<版本>.zip
#      （RARDS 端内自更新只下这个几 MB 的小包，见 src\com\xuewu\xards\RardsSelfUpdate.java）
#   4. -Publish：gh release create v<版本>（APK + 小包 + payload.json + 校验值 + 说明）
#
# 前置：kards.apk 是官方包；build.ps1 需要的 JDK / Android SDK 都在（见 README）。

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Repo = 'Xuewu-awa/Rards',
    [string]$Base = 'build\tmp\RARDS-base.apk',
    [string]$Out = '',
    # 上一版 RARDS 的 APK：端上「已装的那一版」，小包就是它到新版的差量。
    # 留空 = 自动在 out\ 里找版本号最高的那一份（排除这次要出的）。
    [string]$From = '',
    [switch]$SkipPayload,
    [switch]$Publish,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

function Write-Step($msg) { Write-Host "[$msg]" -ForegroundColor Cyan }
function Write-Ok($msg)   { Write-Host "  $msg" -ForegroundColor Green }
function Fail($msg)       { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

if ($Version -notmatch '^\d+\.\d+\.\d+$') {
    Fail "-Version 要写成 x.y.z（拿到的是 '$Version'）"
}
if (-not $Out) { $Out = "out\RARDS-$Version.apk" }

# ---------------------------------------------------------------- 1. 出包
if (-not $SkipBuild) {
    Write-Step "1/4 出包 RARDS $Version"

    if (-not (Test-Path $Base)) {
        Write-Host '  底包不存在，先注入官方包' -ForegroundColor DarkGray
        python tools\inject.py --src kards.apk --out $Base
        if ($LASTEXITCODE -ne 0) { Fail 'inject.py 失败' }
    } else {
        Write-Host "  复用底包 $Base（想重注入就删掉它）" -ForegroundColor DarkGray
    }

    $buildArgs = @('-File', 'tools\build.ps1')
    if ($Repo) { $buildArgs += @('-ReleaseRepo', $Repo) }
    pwsh @buildArgs
    if ($LASTEXITCODE -ne 0) { Fail 'build.ps1 失败' }

    pwsh -File tools\make-apk.ps1 -Base $Base -Out $Out
    if ($LASTEXITCODE -ne 0) { Fail 'make-apk.ps1 失败' }
} else {
    Write-Step "1/4 跳过构建（-SkipBuild），直接打包 $Out"
}

if (-not (Test-Path $Out)) { Fail "找不到产物 $Out" }

# ---------------------------------------------------------------- 2. 校验值 + 说明
Write-Step '2/4 校验值与 release 说明'
$hash = (Get-FileHash -Algorithm SHA256 $Out).Hash.ToLower()
$size = (Get-Item $Out).Length
$apkName = Split-Path $Out -Leaf
$sums = Join-Path (Split-Path $Out -Parent) 'SHA256SUMS.txt'
$sumLines = @("$hash  $apkName")
Write-Ok "$apkName  $([math]::Round($size / 1MB, 1)) MB"
Write-Ok "SHA-256 $hash"

# 从 CHANGELOG.md 里抽这一版（## Vx.y.z 到下一个 ## 之间）
$notes = @()
$changelog = Join-Path $Root 'CHANGELOG.md'
if (Test-Path $changelog) {
    $lines = Get-Content $changelog
    $inSection = $false
    foreach ($line in $lines) {
        if ($line -match '^##\s+V?\s*([0-9]+\.[0-9]+\.[0-9]+)') {
            if ($inSection) { break }
            if ($matches[1] -eq $Version) { $inSection = $true; continue }
        }
        if ($inSection) { $notes += $line }
    }
}
if (-not $notes -or ($notes -join '').Trim().Length -eq 0) {
    $notes = @("RARDS $Version", '', "（CHANGELOG.md 里没有 $Version 的条目，先补一节）")
}

# ---------------------------------------------------------------- 3. 小包
Write-Step '3/4 小包（RARDS 端内自更新用）'
$payloadDir = 'out\payload'
$payloadZip = $null
$payloadJson = Join-Path $payloadDir 'payload.json'
if ($SkipPayload) {
    Write-Host '  跳过（-SkipPayload）' -ForegroundColor DarkGray
} else {
    if (-not $From) {
        $candidates = Get-ChildItem 'out\RARDS-*.apk' -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -ne $apkName } |
            ForEach-Object {
                if ($_.Name -match '^RARDS-(\d+\.\d+\.\d+)\.apk$') {
                    [pscustomobject]@{ Path = $_.FullName; Ver = [version]$matches[1] }
                }
            } | Sort-Object Ver -Descending
        if ($candidates) { $From = $candidates[0].Path }
    }
    if (-not $From -or -not (Test-Path $From)) {
        Write-Host '  找不到上一版 APK（out\RARDS-<版本>.apk），这次不出小包' -ForegroundColor Yellow
        Write-Host '  想出就加 -From out\RARDS-<上一版>.apk' -ForegroundColor DarkGray
    } else {
        Write-Host "  上一版：$From" -ForegroundColor DarkGray
        python tools\make-payload.py --from $From --to $Out --version $Version --out $payloadDir
        if ($LASTEXITCODE -ne 0) { Fail 'make-payload.py 失败' }
        $payloadZip = Join-Path $payloadDir "RARDS-payload-$Version.zip"
        if (-not (Test-Path $payloadZip)) { Fail "找不到小包 $payloadZip" }
        if (-not (Test-Path $payloadJson)) { Fail "找不到 $payloadJson" }
        $zipHash = (Get-FileHash -Algorithm SHA256 $payloadZip).Hash.ToLower()
        $jsonHash = (Get-FileHash -Algorithm SHA256 $payloadJson).Hash.ToLower()
        $sumLines += "$zipHash  RARDS-payload-$Version.zip"
        $sumLines += "$jsonHash  payload.json"
        Write-Ok "小包 $(Split-Path $payloadZip -Leaf)  $([math]::Round((Get-Item $payloadZip).Length / 1KB, 1)) KB"
        Write-Ok "SHA-256 $zipHash"
    }
}
$sumLines | Set-Content -Path $sums -Encoding ASCII

$payloadNote = if ($payloadZip) {
    @(
        '',
        '**端内更新（推荐）**：装 0.6.0 及以后的版本，在应用里 **设置 →「RARDS 更新」** 点一下就知道有没有新版',
        '（每次打开应用会自己查一次，之后每 2 小时一次）；有新版本才弹纸片，点「现在更新」后',
        "只下 $(Split-Path $payloadZip -Leaf)（$([math]::Round((Get-Item $payloadZip).Length / 1KB, 1)) KB），换掉我们自己的几 MB 文件再重签，游戏数据不动。",
        '',
        '**完整包**：第一次安装 / 换底包时用。'
    )
} else {
    @('', '**完整包**：覆盖安装即可（同一把 testkey 签名）。')
}

$releaseNotes = @(
    "# RARDS $Version",
    '',
    "**下载**：$apkName（$([math]::Round($size / 1MB, 1)) MB）",
    '',
    "**SHA-256**：``$hash``"
) + $payloadNote + @(
    '',
    '模组 / pak 都在 `Android/media/<包名>/kmod/`，更新不会丢。',
    ''
) + $notes
$notesFile = Join-Path (Split-Path $Out -Parent) "release-$Version.md"
$releaseNotes | Set-Content -Path $notesFile -Encoding UTF8
Write-Ok "说明 $notesFile"

# ---------------------------------------------------------------- 4. 发布
if ($Publish) {
    Write-Step '4/4 GitHub release'
    $gh = Get-Command gh -ErrorAction SilentlyContinue
    if (-not $gh) {
        Fail '没装 gh（GitHub CLI）；先 gh auth login，或者手动在网页上发'
    }
    $assets = @($Out, $sums)
    if ($payloadZip) { $assets += @($payloadZip, $payloadJson) }
    gh release create "v$Version" @assets --title "RARDS $Version" --notes-file $notesFile
    if ($LASTEXITCODE -ne 0) { Fail 'gh release create 失败' }
    Write-Ok "已发布 v$Version（$($assets.Count) 个文件）"
} else {
    Write-Step '4/4 跳过发布（没加 -Publish）'
    $manual = "gh release create v$Version $Out $sums"
    if ($payloadZip) { $manual += " $payloadZip $payloadJson" }
    $manual += " --title `"RARDS $Version`" --notes-file $notesFile"
    Write-Host "  手动发：$manual" -ForegroundColor DarkGray
}

Write-Host "`n产物: $Out" -ForegroundColor Green
if ($payloadZip) { Write-Host "小包: $payloadZip" -ForegroundColor Green }
