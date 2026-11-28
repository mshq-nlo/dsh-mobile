<#
.SYNOPSIS
  One-shot on-device check for Harness Mobile: install, launch, wait for the
  harness, then report what actually happened.

.DESCRIPTION
  This is the script to run after every build. It replaces guesswork with device
  output:

    1. resolves adb (ANDROID_HOME / ANDROID_SDK_ROOT / %LOCALAPPDATA%\Android\Sdk / PATH);
    2. fails with exit 2 when no device is in state `device`;
    3. prints API level, ABI, model, free space on /data and whether `su` works;
    4. installs the APK (-SkipInstall to reuse the installed one) and starts
       MainActivity;
    5. polls logcat for the harness ready line for -Wait seconds. HarnessService
       mirrors its own log to logcat under the tag `HarnessBus`, so the ready
       state shows up as `state: running pid=… url=http://127.0.0.1:7801/?token=…`;
    6. dumps the visible UI text and saves a screenshot to build-cache\shots;
    7. returns 0 only when the harness came up.

  adb writes progress lines to stderr; PowerShell would turn that into a
  terminating error, so native calls are allowed to fail and their exit codes are
  checked explicitly.

.PARAMETER Apk
  APK to install. Defaults to app\build\outputs\apk\debug\app-debug.apk.

.PARAMETER Package
  Application id of the installed build (`dev.mshq.harness`).

.PARAMETER Wait
  Seconds to wait for the ready line. Default 240: a first run unpacks the 139 MB
  rootfs (~25 s) and then boots the harness in a few seconds.

.PARAMETER SkipInstall
  Do not install; just (re)start the installed package.

.PARAMETER KeepRunning
  Leave the app running instead of force-stopping it at the end.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\device-check.ps1

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\device-check.ps1 -SkipInstall -Wait 60 -KeepRunning
#>
[CmdletBinding()]
param(
    [string]$Apk = "",
    [string]$Package = "dev.mshq.harness",
    [int]$Wait = 240,
    [switch]$SkipInstall,
    [switch]$KeepRunning
)

$ErrorActionPreference = "Continue"
$script:Root = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($Apk)) {
    $Apk = Join-Path $script:Root "app\build\outputs\apk\debug\app-debug.apk"
}
$script:Shots = Join-Path $script:Root "build-cache\shots"
$script:LaunchActivity = "dev.mshq.harness.MainActivity"
$script:LogTags = @("HarnessBus", "HarnessBootstrap", "HarnessSandbox", "HarnessService", "AndroidRuntime")

function Write-Step($text) { Write-Host ""; Write-Host "== $text" -ForegroundColor Cyan }
function Write-Ok($text) { Write-Host "   [ok] $text" -ForegroundColor Green }
function Write-Bad($text) { Write-Host "   [!!] $text" -ForegroundColor Red }
function Write-Note($text) { Write-Host "        $text" -ForegroundColor DarkGray }

function Resolve-Adb {
    $candidates = @()
    foreach ($name in @("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        $value = [Environment]::GetEnvironmentVariable($name)
        if ($value) { $candidates += (Join-Path $value "platform-tools\adb.exe") }
    }
    $candidates += (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    $onPath = Get-Command adb -ErrorAction SilentlyContinue
    if ($onPath) { $candidates += $onPath.Source }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate)) { return $candidate }
    }
    return $null
}

$adb = Resolve-Adb
if (-not $adb) {
    Write-Bad "adb not found (set ANDROID_HOME or install platform-tools)"
    exit 1
}
Write-Ok "adb: $adb"

Write-Step "device"
$devices = & $adb devices -l 2>$null
$devices | ForEach-Object { Write-Note $_ }
$serial = ($devices | Select-String -Pattern '^(\S+)\s+device\b' | ForEach-Object { $_.Matches[0].Groups[1].Value } | Select-Object -First 1)
if (-not $serial) {
    Write-Bad "no device in state 'device' - connect the phone and allow USB debugging"
    exit 2
}
Write-Ok "serial: $serial"

$api = (& $adb -s $serial shell getprop ro.build.version.sdk 2>$null).Trim()
$abi = (& $adb -s $serial shell getprop ro.product.cpu.abi 2>$null).Trim()
$model = (& $adb -s $serial shell getprop ro.product.model 2>$null).Trim()
$release = (& $adb -s $serial shell getprop ro.build.version.release 2>$null).Trim()
$dfLine = (& $adb -s $serial shell "df -k /data | tail -1" 2>$null)
$freeKb = 0
if ($dfLine) {
    $cols = ($dfLine -split '\s+') | Where-Object { $_ }
    if ($cols.Count -ge 4) { [int64]::TryParse($cols[3], [ref]$freeKb) | Out-Null }
}
Write-Ok "model=$model android=$release api=$api abi=$abi"
if ($abi -notlike "arm64*") { Write-Bad "unexpected ABI $abi - the userland is arm64 only" }
if ($freeKb -gt 0) {
    $freeGb = [math]::Round([double]$freeKb / 1MB, 2)
    Write-Ok ("free on /data: {0} GB" -f $freeGb)
    if ($freeGb -lt 1.4) { Write-Bad "less than 1.4 GB free: the first extraction needs ~1.2 GB" }
}

$rootId = ((& $adb -s $serial shell "su -c id" 2>$null) | Out-String).Trim()
if ($rootId -match "uid=0") { Write-Ok "root: $rootId" } else { Write-Bad "no root: $rootId (the chroot launcher needs it)" }

if (-not $SkipInstall) {
    Write-Step "install"
    if (-not (Test-Path -LiteralPath $Apk)) { Write-Bad "APK not found: $Apk"; exit 3 }
    $size = (Get-Item -LiteralPath $Apk).Length
    Write-Note ("APK: {0} ({1:N1} MB)" -f $Apk, ($size / 1MB))
    if ($size -gt 200MB) { Write-Bad "APK looks bloated (>200 MB) - stale packaging? try -Task clean+assembleDebug" }
    $install = & $adb -s $serial install -r -d $Apk 2>&1
    $install | ForEach-Object { Write-Note $_ }
    if (($install | Out-String) -notmatch "Success") { Write-Bad "install failed"; exit 3 }
    Write-Ok "installed"
}

Write-Step "launch"
& $adb -s $serial logcat -c 2>$null | Out-Null
& $adb -s $serial shell am force-stop $Package 2>$null | Out-Null
& $adb -s $serial shell am start -n "$Package/$script:LaunchActivity" 2>$null | ForEach-Object { Write-Note $_ }

Write-Step "waiting for the harness (up to ${Wait}s)"
$ready = $false
$deadline = (Get-Date).AddSeconds($Wait)
$seen = New-Object System.Collections.Generic.HashSet[string]
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 2
    $args = @("-d") + ($script:LogTags | ForEach-Object { "$_`:V" })
    $lines = & $adb -s $serial logcat @args 2>$null
    foreach ($raw in $lines) {
        $text = "$raw"
        $hit = $false
        foreach ($tag in $script:LogTags) { if ($text -match "${tag}\s*:") { $hit = $true } }
        if (-not $hit) { continue }
        if ($seen.Add($text)) { Write-Note $text }
        if ($text -match "state: running|dsh web:\s*https?://") { $ready = $true }
    }
    if ($ready) { break }
}
if ($ready) { Write-Ok "harness ready" } else { Write-Bad "no ready line within ${Wait}s" }

Write-Step "ui"
& $adb -s $serial shell "uiautomator dump /sdcard/hx-ui.xml" 2>$null | Out-Null
$local = Join-Path $env:TEMP "hx-ui.xml"
if (Test-Path -LiteralPath $local) { Remove-Item -LiteralPath $local -Force }
& $adb -s $serial pull /sdcard/hx-ui.xml $local 2>$null | Out-Null
if (Test-Path -LiteralPath $local) {
    $xml = Get-Content -LiteralPath $local -Raw
    $texts = [regex]::Matches($xml, 'text="([^"]+)"') | ForEach-Object { $_.Groups[1].Value } | Where-Object { $_ } | Select-Object -Unique
    $descs = [regex]::Matches($xml, 'content-desc="([^"]+)"') | ForEach-Object { $_.Groups[1].Value } | Where-Object { $_ } | Select-Object -Unique
    $texts | Select-Object -First 15 | ForEach-Object { Write-Note "ui text: $_" }
    $descs | Select-Object -First 10 | ForEach-Object { Write-Note "ui desc: $_" }
} else {
    Write-Note "ui dump failed (no accessibility nodes)"
}

if (-not (Test-Path -LiteralPath $script:Shots)) { New-Item -ItemType Directory -Force -Path $script:Shots | Out-Null }
$png = Join-Path $script:Shots ("device-{0}.png" -f (Get-Date -Format "yyyyMMdd-HHmmss"))
& $adb -s $serial exec-out screencap -p > $png
if ((Test-Path -LiteralPath $png) -and (Get-Item -LiteralPath $png).Length -gt 0) {
    Write-Ok "screenshot: $png"
} else {
    if (Test-Path -LiteralPath $png) { Remove-Item -LiteralPath $png -ErrorAction SilentlyContinue }
    Write-Note "screenshot failed"
}

Write-Step "log tail"
& $adb -s $serial logcat -d -s HarnessBus:V 2>$null | Select-Object -Last 15 | ForEach-Object { Write-Note "$_" }

if (-not $KeepRunning) {
    & $adb -s $serial shell am force-stop $Package 2>$null | Out-Null
    Write-Note "force-stopped $Package"
}

if ($ready) {
    Write-Host ""
    Write-Host "RESULT: harness is up on $model" -ForegroundColor Green
    exit 0
}
Write-Host ""
Write-Host "RESULT: harness did not come up - see the log above" -ForegroundColor Red
exit 4