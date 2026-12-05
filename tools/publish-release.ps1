# 发 GitHub release（不依赖 gh CLI）
#
#   pwsh -File tools\publish-release.ps1 -Version 0.6.1
#   pwsh -File tools\publish-release.ps1 -Version 0.6.1 -DryRun     # 只建 draft，不发布
#
# 干什么：
#   1. 从 Windows 凭据管理器里取 git 那把 GitHub token（scope 要有 repo），**不落盘、不进命令行**
#   2. 建 draft release（tag v<版本> → main），说明取 out\release-<版本>.md
#   3. 传四个资产：RARDS-<版本>.apk / RARDS-payload-<版本>.zip / payload.json / SHA256SUMS.txt
#   4. 四个都传完才 draft:false —— 半成品 release 不会被 /releases/latest 看到
#   5. 打完地址，顺手列出每个资产的大小
#
# 可以在中途重跑：同名同大小的资产会跳过；大小不对的重传（先删旧的）。
# 这台机器没装 gh，所以用 API + curl；curl 的配置走 stdin，token 不会出现在进程列表里。

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Repo = 'Xuewu-awa/Rards',
    [string]$Tag = '',
    [string]$NotesFile = '',
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

if ($Version -notmatch '^\d+\.\d+\.\d+$') { throw "-Version 要写成 x.y.z（拿到 '$Version'）" }
if (-not $Tag) { $Tag = "v$Version" }
if (-not $NotesFile) { $NotesFile = "out\release-$Version.md" }
$Api = "https://api.github.com/repos/$Repo"
$Uploads = "https://uploads.github.com/repos/$Repo"

function Log($msg) { Write-Host ("[" + (Get-Date -Format 'HH:mm:ss') + "] " + $msg) }

# ---- token
$env:GIT_TERMINAL_PROMPT = '0'
$env:GCM_INTERACTIVE = 'never'
$cred = @{}
("protocol=https`nhost=github.com`n`n" | git credential fill) | ForEach-Object {
    if ($_ -match '^([a-z]+)=(.*)$') { $cred[$matches[1]] = $matches[2] }
}
$Token = $cred['password']
if (-not $Token) { throw 'git credential 里没有 github token（先 git push 一次 / 配凭据）' }
$Headers = @{
    Authorization = "Bearer $Token"
    Accept = 'application/vnd.github+json'
    'User-Agent' = "RARDS-release/$Version"
}

# ---- 资产
$assets = @(
    @{ Path = 'out\payload\payload.json'; Type = 'application/json' },
    @{ Path = "out\payload\RARDS-payload-$Version.zip"; Type = 'application/zip' },
    @{ Path = 'out\SHA256SUMS.txt'; Type = 'text/plain' },
    @{ Path = "out\RARDS-$Version.apk"; Type = 'application/vnd.android.package-archive' }
)
foreach ($a in $assets) {
    if (-not (Test-Path $a.Path)) { throw "缺少资产 $($a.Path)（先跑 tools\release.ps1）" }
    $a.Name = Split-Path $a.Path -Leaf
    $a.Size = (Get-Item $a.Path).Length
}
if (-not (Test-Path $NotesFile)) { throw "缺少说明 $NotesFile（先跑 tools\release.ps1）" }
Log ("$Repo  $Tag  资产 " + (($assets | ForEach-Object { "$($_.Name) $([math]::Round($_.Size / 1MB, 2)) MB" }) -join '、'))

# ---- 带重试的 API（代理不稳时 HttpClient 会 EOF；每次重试前等 2 秒）
function Api {
    param([string]$Uri, [string]$Method = 'Get', [string]$Json = '')
    $last = $null
    for ($i = 1; $i -le 8; $i++) {
        try {
            if ($Json) {
                return Invoke-RestMethod -Method $Method -Uri $Uri -Headers $Headers `
                    -ContentType 'application/json; charset=utf-8' `
                    -Body ([Text.Encoding]::UTF8.GetBytes($Json)) -TimeoutSec 120
            }
            return Invoke-RestMethod -Method $Method -Uri $Uri -Headers $Headers -TimeoutSec 120
        } catch {
            $last = $_
            Log ("  API 第 $i 次没通（" + $_.Exception.Message + "），2 秒后再试")
            Start-Sleep -Seconds 2
        }
    }
    throw "API 失败 $Uri ：$($last.Exception.Message)"
}

function FindRelease {
    $list = Api -Uri "$Api/releases?per_page=100"
    foreach ($r in $list) {
        if ($r.tag_name -eq $Tag) { return $r }
    }
    return $null
}

# ---- draft release
$body = Get-Content $NotesFile -Raw -Encoding UTF8
$release = FindRelease
if ($release) {
    Log "已经有 $Tag（id=$($release.id)，draft=$($release.draft)），复用"
} else {
    $payload = @{
        tag_name = $Tag
        target_commitish = 'main'
        name = "RARDS $Version"
        body = $body
        draft = $true
        prerelease = $false
    } | ConvertTo-Json -Depth 4
    try {
        $release = Api -Method Post -Uri "$Api/releases" -Json $payload
    } catch {
        # 上一次可能已经建好了、只是响应丢了：再看一眼，别建出第二个
        $release = FindRelease
        if (-not $release) { throw }
    }
    Log "draft release 建好了（id=$($release.id)）"
}

# ---- 传资产
$existing = @()
try { $existing = Api -Uri "$Api/releases/$($release.id)/assets?per_page=100" } catch { }
foreach ($a in $assets) {
    $hit = $existing | Where-Object { $_.name -eq $a.Name } | Select-Object -First 1
    if ($hit -and $hit.size -eq $a.Size) {
        Log "跳过 $($a.Name)（已传过，$($hit.size) 字节）"
        continue
    }
    if ($hit) {
        Log "重传 $($a.Name)（旧 $($hit.size) ≠ $($a.Size)）"
        Api -Method Delete -Uri "$Api/releases/assets/$($hit.id)" | Out-Null
    }
    # token 走 curl 的 stdin 配置；--upload-file 是流式的，1.2 GB 也不吃内存
    $cfg = @"
header = "Authorization: Bearer $Token"
header = "Accept: application/vnd.github+json"
header = "User-Agent: RARDS-release/$Version"
header = "Content-Type: $($a.Type)"
expect100-timeout = 30
connect-timeout = 30
"@
    $started = Get-Date
    $httpCode = ($cfg | & curl.exe -sS --http1.1 --retry 5 --retry-delay 3 `
        --retry-connrefused -X POST --config - `
        --upload-file $a.Path `
        "$Uploads/releases/$($release.id)/assets?name=$($a.Name)" `
        -o temp\upload-last.json -w "%{http_code}")
    $secs = ((Get-Date) - $started).TotalSeconds
    if ($LASTEXITCODE -ne 0 -or "$httpCode" -notmatch '^2') {
        $err = if (Test-Path temp\upload-last.json) { Get-Content temp\upload-last.json -Raw } else { '' }
        throw "上传 $($a.Name) 失败（curl exit $LASTEXITCODE / HTTP $httpCode）：$err"
    }
    $speed = if ($secs -gt 0) { $a.Size / 1MB / $secs } else { 0 }
    Log ("传好 $($a.Name)  $([math]::Round($a.Size / 1MB, 2)) MB  $([math]::Round($secs, 1)) 秒  $([math]::Round($speed, 2)) MB/s")
}

# ---- 发布
if ($DryRun) {
    Log "DryRun：留在 draft（$Api/releases/$($release.id)）"
    return
}
$release = Api -Method Patch -Uri "$Api/releases/$($release.id)" `
    -Json (@{ draft = $false } | ConvertTo-Json)
Log ("已发布：draft=$($release.draft) tag=$($release.tag_name)")
foreach ($a in (Api -Uri "$Api/releases/$($release.id)/assets?per_page=100")) {
    Log ("  " + $a.name + "  " + $a.size + " 字节")
}
Log ("release 页：" + $release.html_url)
Log "接着跑一遍 tools\javatest\LiveCheck.java 验线上包（见 docs\RELEASE.md 第 6 节）"
