# ============================================================================
# DEPRECATED: this script belongs to the pre-chroot / download-at-runtime design
# and is kept only for history. The supported build path is:
#     scripts/build-bundle.ps1      (vendors the userland into assets/bootstrap)
#     build.ps1 -Task assembleDebug (builds the APK)
#     scripts/device-check.ps1      (install + verify on a phone)
# See docs/BUILD.md.
# ============================================================================
<#
.SYNOPSIS
  Readiness smoke test for Harness Mobile on a connected Android device.

.DESCRIPTION
  Checks the facts that must hold before the on-device harness can work, then
  installs the debug APK, starts MainActivity and prints the app log tail:

    1. finds adb (ANDROID_HOME / ANDROID_SDK_ROOT / %LOCALAPPDATA%\Android\Sdk,
       then PATH) and prints its version;
    2. `adb devices -l`; when no device is in state `device` the script reports
       what it saw (unauthorized / offline / nothing) and exits with code 2
       without touching the device;
    3. device facts: API level (minSdk 26), ABI (must be arm64 - the bootstrap
       userland ships arm64 binaries only), Android release, free space on /data
       (the first launch needs at least 1.5 GB);
    4. root probe: `su -c id` with a hard 5 second timeout (root is optional,
       so its absence is a warning, not a failure);
    5. `adb install -r -g <apk>` (skipped with -SkipInstall, which instead
       verifies the package is already installed) and
       `am start -n <package>/dev.mshq.harness.MainActivity`;
    6. the last 200 lines of logcat filtered to DSHWeb, Harness and
       AndroidRuntime, with FATAL EXCEPTION attributed to this package only;
    7. `am force-stop <package>` in a finally block, so the device is left clean
       even when a check fails.

  Nothing is faked. When adb is missing, or no device is attached, the script
  says so and returns 1 / 2 instead of printing green checks.

.PARAMETER SkipInstall
  Do not install the APK; verify the package is installed instead.

.PARAMETER Package
  applicationId to launch and stop. Default: dev.mshq.harness (the app carries no
  .debug suffix any more; the Kotlin namespace is still dev.mshq.harness).

.PARAMETER DryRun
  Print every adb command this run would execute and exit 0 without contacting
  the device. The plan can be reviewed on a machine with no phone attached.

.PARAMETER ApkPath
  APK to install. Default: app\build\outputs\apk\debug\app-debug.apk below the
  repository root.

.PARAMETER AdbPath
  Explicit path to adb.exe; auto-detected when omitted.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\smoke-adb.ps1

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\smoke-adb.ps1 -SkipInstall -Package dev.mshq.harness

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\smoke-adb.ps1 -DryRun

.NOTES
  Windows PowerShell 5.1 compatible and ASCII only (it also runs on PowerShell 7).
  Exit codes: 0 = every check passed, 2 = no usable device attached,
              1 = a check failed, adb is missing, or the install/start failed.
#>
#requires -Version 5.1

[CmdletBinding()]
param(
    [switch]$SkipInstall,
    [string]$Package = "dev.mshq.harness",
    [switch]$DryRun,
    [string]$ApkPath = "",
    [string]$AdbPath = ""
)

$ErrorActionPreference = "Stop"

# ---------------------------------------------------------------- constants

$script:adb = $null
$script:serial = ""
$script:dryRun = [bool]$DryRun
$script:problems = New-Object System.Collections.ArrayList

# Set when the device list itself could not be read (as opposed to "no device").
$script:deviceQueryFailed = $false

$script:repoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($script:repoRoot)) { $script:repoRoot = (Get-Location).Path }

# The class name is fixed by AndroidManifest.xml; only the package carries the
# debug suffix.
$script:activity = "dev.mshq.harness.MainActivity"

$minSdk = 26
$minFreeKb = 1572864          # 1.5 GB, the documented first-run requirement
$logTagCount = 200

# ---------------------------------------------------------------- output

function Write-Section([string]$Title) {
    Write-Host ""
    Write-Host ("== " + $Title) -ForegroundColor Cyan
}

function Write-Pass([string]$Text) {
    Write-Host ("[ ok ] " + $Text) -ForegroundColor Green
}

function Write-Warn([string]$Text) {
    Write-Host ("[warn] " + $Text) -ForegroundColor Yellow
}

function Write-Fail([string]$Text) {
    Write-Host ("[fail] " + $Text) -ForegroundColor Red
}

function Write-Note([string]$Text) {
    Write-Host ("       " + $Text) -ForegroundColor Gray
}

function Write-Command([string]$Text) {
    Write-Host ("  " + $Text) -ForegroundColor DarkGray
}

function Add-Problem([string]$Text) {
    Write-Fail $Text
    [void]$script:problems.Add($Text)
}

function Format-Number([double]$Value) {
    return $Value.ToString("0.##", [System.Globalization.CultureInfo]::InvariantCulture)
}

function Split-Lines([string]$Text) {
    # The leading comma keeps the result an array even when it holds one line;
    # otherwise callers that index [0] would get the first character.
    if ([string]::IsNullOrEmpty($Text)) { return ,@() }
    $items = @($Text -split "\r?\n" | Where-Object { $_.Trim().Length -gt 0 })
    return ,$items
}

# ---------------------------------------------------------------- adb lookup

function Find-Adb([string]$Prefer) {
    if (-not [string]::IsNullOrWhiteSpace($Prefer)) {
        if (-not (Test-Path -LiteralPath $Prefer -PathType Leaf)) {
            throw "adb not found at -AdbPath: $Prefer"
        }
        return (Resolve-Path -LiteralPath $Prefer).Path
    }

    $candidates = New-Object System.Collections.ArrayList
    foreach ($name in @("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        $base = [Environment]::GetEnvironmentVariable($name)
        if (-not [string]::IsNullOrWhiteSpace($base)) {
            [void]$candidates.Add((Join-Path $base "platform-tools\adb.exe"))
            [void]$candidates.Add((Join-Path $base "adb.exe"))
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        [void]$candidates.Add((Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"))
    }
    if (-not [string]::IsNullOrWhiteSpace($env:USERPROFILE)) {
        [void]$candidates.Add((Join-Path $env:USERPROFILE "platform-tools\adb.exe"))
        [void]$candidates.Add((Join-Path $env:USERPROFILE "Desktop\platform-tools\adb.exe"))
    }
    foreach ($name in @("adb.exe", "adb")) {
        $cmd = Get-Command $name -ErrorAction SilentlyContinue
        if ($null -ne $cmd -and -not [string]::IsNullOrWhiteSpace($cmd.Source)) {
            [void]$candidates.Add($cmd.Source)
        }
    }

    foreach ($candidate in $candidates) {
        if (-not [string]::IsNullOrWhiteSpace($candidate) -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    return $null
}

# ---------------------------------------------------------------- adb runner

<#
  Quotes one argument for a native command line. Only the characters that matter
  on Windows are handled: anything with whitespace or a double quote is wrapped,
  embedded quotes are escaped.
#>
function Quote-Argument([string]$Argument) {
    if ([string]::IsNullOrEmpty($Argument)) { return '""' }
    if ($Argument -notmatch '[\s"]') { return $Argument }
    # A trailing backslash would escape the closing quote, so double it.
    $trailing = 0
    for ($i = $Argument.Length - 1; $i -ge 0; $i--) {
        if ($Argument[$i] -ne [char]92) { break }
        $trailing++
    }
    $escaped = $Argument -replace '"', '\"'
    if ($trailing -gt 0) { $escaped = $escaped + ('\' * $trailing) }
    return '"' + $escaped + '"'
}

<#
  Runs one adb invocation and always returns an object:
    Code     - process exit code, 124 on timeout, -1 when adb could not run
    Out      - stdout (trimmed)
    Error    - stderr (trimmed)
    TimedOut - $true when the hard timeout fired

  The process is driven through System.Diagnostics.Process on purpose:
    * Start-Process -PassThru leaves .ExitCode empty under Windows PowerShell
      5.1, so a failing `adb install` would look like success;
    * invoking adb directly turns native stderr into a terminating
      NativeCommandError under $ErrorActionPreference = 'Stop';
    * stdout/stderr are read asynchronously, so a long logcat dump cannot fill
      the pipe buffer and deadlock the wait.
#>
function Invoke-Adb {
    param(
        [string[]]$AdbArgs,
        [int]$TimeoutSec = 60
    )

    $result = [pscustomobject]@{
        Code     = -1
        Out      = ""
        Error    = ""
        TimedOut = $false
    }
    if ([string]::IsNullOrWhiteSpace($script:adb)) {
        $result.Error = "adb path is not resolved"
        return $result
    }

    $proc = $null
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $script:adb
        $quoted = New-Object System.Collections.ArrayList
        foreach ($argument in $AdbArgs) { [void]$quoted.Add((Quote-Argument $argument)) }
        $psi.Arguments = ($quoted -join " ")
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
        $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

        $proc = New-Object System.Diagnostics.Process
        $proc.StartInfo = $psi
        if (-not $proc.Start()) {
            $result.Error = "adb process did not start"
            return $result
        }

        $stdoutTask = $proc.StandardOutput.ReadToEndAsync()
        $stderrTask = $proc.StandardError.ReadToEndAsync()

        $finished = $true
        if ($TimeoutSec -gt 0) {
            $finished = $proc.WaitForExit($TimeoutSec * 1000)
        } else {
            $proc.WaitForExit()
        }

        if (-not $finished) {
            $result.TimedOut = $true
            $result.Code = 124
            try { $proc.Kill() } catch { }
            try { [void]$proc.WaitForExit(2000) } catch { }
        } else {
            try { $result.Code = $proc.ExitCode } catch { $result.Code = -1 }
        }

        # A killed adb may leave the pipe draining for a moment; never wait forever.
        try {
            if ($stdoutTask.Wait(3000)) { $result.Out = $stdoutTask.Result.Trim() }
        } catch { }
        try {
            if ($stderrTask.Wait(3000)) { $result.Error = $stderrTask.Result.Trim() }
        } catch { }
    } catch {
        $result.Code = -1
        $result.Error = $_.Exception.Message
    } finally {
        if ($null -ne $proc) { try { $proc.Dispose() } catch { } }
    }
    return $result
}

function Invoke-Device {
    param(
        [string[]]$AdbArgs,
        [int]$TimeoutSec = 60
    )
    $full = @("-s", $script:serial) + $AdbArgs
    return Invoke-Adb -AdbArgs $full -TimeoutSec $TimeoutSec
}

function Get-Prop([string]$Name) {
    $r = Invoke-Device -AdbArgs @("shell", "getprop", $Name) -TimeoutSec 15
    if ($r.TimedOut -or $r.Code -ne 0) { return "" }
    $lines = Split-Lines $r.Out
    if ($lines.Count -eq 0) { return "" }
    return $lines[0].Trim()
}

# ---------------------------------------------------------------- apk

function Get-ApkPath {
    if (-not [string]::IsNullOrWhiteSpace($ApkPath)) {
        return [System.IO.Path]::GetFullPath($ApkPath)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $script:repoRoot "app\build\outputs\apk\debug\app-debug.apk"))
}

# ---------------------------------------------------------------- device list

function Show-Devices {
    Write-Section "devices"
    $r = Invoke-Adb -AdbArgs @("devices", "-l") -TimeoutSec 30
    foreach ($line in (Split-Lines $r.Out)) { Write-Note $line.Trim() }
    foreach ($line in (Split-Lines $r.Error)) { Write-Note $line.Trim() }

    if ($r.TimedOut) {
        $script:deviceQueryFailed = $true
        Add-Problem "'adb devices -l' timed out after 30 s"
        return $null
    }
    if ($r.Code -ne 0) {
        $script:deviceQueryFailed = $true
        Add-Problem ("'adb devices -l' failed with exit code {0}" -f $r.Code)
        return $null
    }

    $ready = New-Object System.Collections.ArrayList
    $blocked = New-Object System.Collections.ArrayList
    foreach ($line in (Split-Lines $r.Out)) {
        if ($line -match '^(\S+)\s+device\b') {
            [void]$ready.Add($Matches[1])
            continue
        }
        if ($line -match '^(\S+)\s+(unauthorized|offline|authorizing|connecting|recovery|sideload|bootloader|no permissions)\b') {
            [void]$blocked.Add(("{0} ({1})" -f $Matches[1], $Matches[2]))
        }
    }

    if ($ready.Count -eq 0) {
        Write-Fail "no device attached: 'adb devices' does not list any device in state 'device'."
        foreach ($b in $blocked) { Write-Note ("seen: " + $b) }
        if ($blocked -match "unauthorized") {
            Write-Note "unlock the phone and accept the 'Allow USB debugging' prompt, then rerun."
        } elseif ($blocked -match "offline") {
            Write-Note "the device is offline: replug the USB cable (or 'adb kill-server') and rerun."
        } else {
            Write-Note "connect a phone over USB, enable Developer options -> USB debugging,"
            Write-Note "accept the RSA prompt, then rerun this script."
        }
        return $null
    }

    if ($ready.Count -gt 1) {
        Write-Warn ("{0} devices are attached; using the first one: {1}" -f $ready.Count, $ready[0])
    }
    Write-Pass ("device: " + $ready[0])
    return [string]$ready[0]
}

# ---------------------------------------------------------------- device facts

function Get-DeviceFacts {
    Write-Section "device"
    $model = Get-Prop "ro.product.model"
    $release = Get-Prop "ro.build.version.release"
    $sdk = Get-Prop "ro.build.version.sdk"
    $abi = Get-Prop "ro.product.cpu.abi"
    $abilist = Get-Prop "ro.product.cpu.abilist"

    if ([string]::IsNullOrWhiteSpace($model)) { $model = "unknown model" }
    Write-Note ("model   : " + $model)
    Write-Note ("android : {0} (API {1})" -f $release, $sdk)
    Write-Note ("abi     : {0}" -f $abi)
    if (-not [string]::IsNullOrWhiteSpace($abilist)) { Write-Note ("abilist : " + $abilist) }

    $sdkInt = 0
    if (-not [int]::TryParse($sdk, [ref]$sdkInt)) {
        Add-Problem ("cannot read the API level from ro.build.version.sdk ('{0}')" -f $sdk)
    } elseif ($sdkInt -lt $minSdk) {
        Add-Problem ("Android API {0} is below minSdk {1}" -f $sdkInt, $minSdk)
    } else {
        Write-Pass ("Android API {0} >= minSdk {1}" -f $sdkInt, $minSdk)
    }

    $arm64 = ($abi -match 'arm64') -or ($abilist -match 'arm64')
    if ($arm64) {
        Write-Pass ("arm64 support present (abi " + $abi + ")")
    } else {
        Add-Problem ("ABI is '{0}': the bootstrap userland ships arm64 binaries only - use an arm64 device or emulator" -f $abi)
    }

    Write-Section "storage"
    $df = Invoke-Device -AdbArgs @("shell", "df", "-k", "/data") -TimeoutSec 20
    $freeKb = [long](-1)
    if ($df.Code -eq 0 -and -not $df.TimedOut) {
        $m = [regex]::Match($df.Out, '(\d+)\s+\d+%\s+/data')
        if ($m.Success) {
            $parsed = [long]0
            if ([long]::TryParse($m.Groups[1].Value, [ref]$parsed)) { $freeKb = $parsed }
        }
    }

    if ($freeKb -lt 0) {
        Write-Warn "cannot parse free space from 'df -k /data'"
        foreach ($line in (Split-Lines $df.Out)) { Write-Note $line.Trim() }
        Add-Problem "free space on /data is unknown, so readiness cannot be confirmed"
    } else {
        $freeGb = [double]$freeKb / 1048576.0
        if ($freeKb -lt $minFreeKb) {
            Add-Problem ("only {0} GB free on /data; the first bootstrap needs at least 1.5 GB" -f (Format-Number $freeGb))
        } else {
            Write-Pass ("{0} GB free on /data (first run needs >= 1.5 GB)" -f (Format-Number $freeGb))
        }
    }

    return [pscustomobject]@{ Arm64 = $arm64 }
}

function Show-Root {
    Write-Section "root (optional)"
    $r = Invoke-Device -AdbArgs @("shell", "su", "-c", "id") -TimeoutSec 5
    if ($r.TimedOut) {
        Write-Warn "su did not answer within 5 s (no root, or the grant prompt was not accepted); the app also runs without root"
        return
    }
    $text = $r.Out
    if ([string]::IsNullOrWhiteSpace($text)) { $text = $r.Error }
    if ($text -match 'uid=0') {
        $first = (Split-Lines $text)[0]
        Write-Pass ("root available: " + $first)
        return
    }
    $short = ($text -replace "\r?\n", " ").Trim()
    if ($short.Length -gt 160) { $short = $short.Substring(0, 160) + "..." }
    if ([string]::IsNullOrWhiteSpace($short)) { $short = "su returned nothing" }
    Write-Warn ("no working root: '{0}' (optional, the harness runs without it)" -f $short)
}

# ---------------------------------------------------------------- install

function Invoke-Install {
    Write-Section "install"
    $apk = Get-ApkPath

    if (-not (Test-Path -LiteralPath $apk -PathType Leaf)) {
        Add-Problem ("APK not found: {0}. Build it first: powershell -ExecutionPolicy Bypass -File .\build.ps1" -f $apk)
        return $false
    }
    $item = Get-Item -LiteralPath $apk
    $mb = Format-Number ([double]$item.Length / 1MB)
    Write-Note ("apk     : " + $item.FullName)
    Write-Note ("size    : {0} MB, built {1:yyyy-MM-dd HH:mm}" -f $mb, $item.LastWriteTime)

    if ($SkipInstall) {
        Write-Note "install skipped (-SkipInstall)"
        $pm = Invoke-Device -AdbArgs @("shell", "pm", "path", $Package) -TimeoutSec 20
        if ($pm.Out -notmatch '(?m)^package:') {
            Add-Problem ("{0} is not installed; rerun without -SkipInstall" -f $Package)
            return $false
        }
        Write-Pass ("{0} is installed" -f $Package)
        return $true
    }

    $r = Invoke-Device -AdbArgs @("install", "-r", "-g", $apk) -TimeoutSec 300
    foreach ($line in (Split-Lines $r.Out)) { Write-Note $line.Trim() }
    if ($r.TimedOut) {
        Add-Problem "adb install timed out after 300 s"
        return $false
    }
    if ($r.Code -ne 0) {
        foreach ($line in (Split-Lines $r.Error)) { Write-Note $line.Trim() }
        Add-Problem ("adb install failed with exit code {0}" -f $r.Code)
        return $false
    }
    if ($r.Out -match '(?m)^\s*Failure') {
        Add-Problem "adb install reported Failure (see the lines above)"
        return $false
    }
    Write-Pass ("installed {0}" -f $Package)
    return $true
}

# ---------------------------------------------------------------- start + log

function Invoke-Start {
    Write-Section "start"
    $component = "{0}/{1}" -f $Package, $script:activity
    $r = Invoke-Device -AdbArgs @("shell", "am", "start", "-n", $component) -TimeoutSec 45
    foreach ($line in (Split-Lines $r.Out)) { Write-Note $line.Trim() }

    if ($r.TimedOut) {
        Add-Problem "'am start' timed out after 45 s"
        return
    }
    if ($r.Code -ne 0) {
        Add-Problem ("'am start' failed with exit code {0}" -f $r.Code)
        return
    }
    if ($r.Out -match '(?m)^\s*(Error|Exception)') {
        Add-Problem ("'am start' reported an error: " + (($r.Out -replace "\r?\n", " ").Trim()))
        return
    }
    if ($r.Out -match 'does not exist|unable to resolve|not found') {
        Add-Problem "'am start' could not resolve the component; is the package installed?"
        return
    }
    Write-Pass ("activity started: " + $component)

    # Give the process a moment, then confirm it is really alive: am start exits
    # 0 even when the activity immediately crashes.
    Start-Sleep -Seconds 5
    $pidResult = Invoke-Device -AdbArgs @("shell", "pidof", $Package) -TimeoutSec 15
    $procId = ""
    $pidLines = Split-Lines $pidResult.Out
    if ($pidLines.Count -gt 0) { $procId = $pidLines[0].Trim() }
    if ($procId -match '^\d+$') {
        Write-Pass ("process {0} is running (pid {1})" -f $Package, $procId)
    } else {
        Add-Problem ("process {0} is not running after start; see the logcat tail below" -f $Package)
    }
}

function Show-Logcat {
    Write-Section ("logcat (last {0} lines: DSHWeb, Harness, AndroidRuntime)" -f $logTagCount)
    $r = Invoke-Device -AdbArgs @("logcat", "-d", "-t", "$logTagCount", "-s", "DSHWeb:*", "Harness:*", "AndroidRuntime:E") -TimeoutSec 45
    if ($r.TimedOut) {
        Add-Problem "logcat timed out after 45 s"
        return
    }
    if ($r.Code -ne 0) {
        Write-Warn ("logcat returned exit code {0}" -f $r.Code)
    }
    $lines = Split-Lines $r.Out
    if ($lines.Count -eq 0) {
        Write-Warn "logcat has no lines for those tags yet (the app may not have logged anything)"
        return
    }
    foreach ($line in $lines) { Write-Host ("  " + $line) }

    $fatalSeen = $false
    $ourFatal = $false
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -notmatch "FATAL EXCEPTION") { continue }
        $fatalSeen = $true
        $end = [Math]::Min($i + 25, $lines.Count - 1)
        for ($j = $i; $j -le $end; $j++) {
            if ($lines[$j] -match ("Process: " + [regex]::Escape($Package))) { $ourFatal = $true }
        }
    }
    if ($ourFatal) {
        Add-Problem ("FATAL EXCEPTION for {0} in logcat" -f $Package)
    } elseif ($fatalSeen) {
        Write-Warn ("FATAL EXCEPTION seen, but it is not attributed to {0} (another app?)" -f $Package)
    } else {
        Write-Pass "no FATAL EXCEPTION in the tail"
    }
}

# ---------------------------------------------------------------- cleanup

function Invoke-ForceStop {
    Write-Section "cleanup"
    if ($script:dryRun) {
        Write-Note "dry run: force-stop not executed"
        return
    }
    if ([string]::IsNullOrWhiteSpace($script:serial)) {
        Write-Note "no device selected: nothing to stop"
        return
    }
    $r = Invoke-Device -AdbArgs @("shell", "am", "force-stop", $Package) -TimeoutSec 20
    if (-not $r.TimedOut -and $r.Code -eq 0) {
        Write-Note ("force-stopped " + $Package)
    } else {
        Write-Warn ("'am force-stop {0}' did not confirm (code {1})" -f $Package, $r.Code)
    }
}

# ---------------------------------------------------------------- dry run

function Write-DryRunPlan {
    $apk = Get-ApkPath
    $component = "{0}/{1}" -f $Package, $script:activity

    Write-Section "dry run"
    Write-Note "no adb call is made and no device is contacted; this is only the plan"
    Write-Command ("`"{0}`" version" -f $script:adb)
    Write-Command ("`"{0}`" devices -l" -f $script:adb)
    Write-Command ("`"{0}`" -s <serial> shell getprop ro.build.version.sdk" -f $script:adb)
    Write-Command ("`"{0}`" -s <serial> shell getprop ro.product.cpu.abi" -f $script:adb)
    Write-Command ("`"{0}`" -s <serial> shell getprop ro.build.version.release" -f $script:adb)
    Write-Command ("`"{0}`" -s <serial> shell df -k /data" -f $script:adb)
    Write-Command ("`"{0}`" -s <serial> shell su -c id   (5 s hard timeout)" -f $script:adb)
    if ($SkipInstall) {
        Write-Note "install skipped (-SkipInstall); would verify: pm path $Package"
    } else {
        Write-Command ("`"{0}`" -s <serial> install -r -g `"{1}`"" -f $script:adb, $apk)
    }
    Write-Command ("`"{0}`" -s <serial> shell am start -n {1}" -f $script:adb, $component)
    Write-Command ("`"{0}`" -s <serial> logcat -d -t {1} -s DSHWeb:* Harness:* AndroidRuntime:E" -f $script:adb, $logTagCount)
    Write-Command ("`"{0}`" -s <serial> shell am force-stop {1}" -f $script:adb, $Package)

    if (Test-Path -LiteralPath $apk -PathType Leaf) {
        Write-Note ("apk: " + $apk)
    } else {
        Write-Warn ("apk missing: {0} (build it with .\build.ps1 before a real run)" -f $apk)
    }
}

# ---------------------------------------------------------------- summary

function Write-Summary {
    Write-Section "summary"
    if ($script:problems.Count -eq 0) {
        Write-Pass "all checks passed"
        Write-Note ("package: " + $Package)
        return
    }
    Write-Fail ("{0} check(s) failed:" -f $script:problems.Count)
    foreach ($problem in $script:problems) { Write-Note ("- " + $problem) }
    Write-Note ("package: " + $Package)
}

# ---------------------------------------------------------------- main

function Invoke-Main {
    try {
        $script:adb = Find-Adb $AdbPath
    } catch {
        Write-Section "adb"
        Write-Fail $_.Exception.Message
        return 1
    }
    if ([string]::IsNullOrWhiteSpace($script:adb)) {
        Write-Section "adb"
        Write-Fail "adb not found; nothing was checked."
        Write-Note "looked at: ANDROID_HOME, ANDROID_SDK_ROOT, %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe, PATH"
        Write-Note "install Android platform-tools or pass -AdbPath <path to adb.exe>"
        return 1
    }

    if ($script:dryRun) {
        Write-DryRunPlan
        return 0
    }

    Write-Section "adb"
    Write-Pass ("adb: " + $script:adb)
    $version = Invoke-Adb -AdbArgs @("version") -TimeoutSec 20
    # Print only the version banner: the "Installed as <path>" line repeats a
    # local path that may be non-ASCII and is already shown above.
    $versionLines = Split-Lines $version.Out
    $shown = 0
    foreach ($line in $versionLines) {
        if ($shown -ge 2) { break }
        Write-Note $line.Trim()
        $shown++
    }
    if ([string]::IsNullOrWhiteSpace($version.Out)) {
        foreach ($line in (Split-Lines $version.Error)) { Write-Note $line.Trim() }
    }
    if ($version.TimedOut -or $version.Code -ne 0) {
        Add-Problem ("'adb version' failed (code {0}); the adb binary cannot run" -f $version.Code)
        Write-Summary
        return 1
    }

    $serial = Show-Devices
    if ([string]::IsNullOrWhiteSpace($serial)) {
        if ($script:deviceQueryFailed) {
            Write-Summary
            return 1
        }
        return 2
    }
    $script:serial = $serial

    try {
        $facts = Get-DeviceFacts
        Show-Root

        if (-not $facts.Arm64) {
            Write-Note "install/start/logcat skipped: the arm64 userland cannot run on this device"
        } else {
            $installed = Invoke-Install
            if ($installed) {
                Invoke-Start
                Show-Logcat
            } else {
                Write-Note "start/logcat skipped: the APK was not installed"
            }
        }
    } finally {
        Invoke-ForceStop
    }

    Write-Summary
    if ($script:problems.Count -gt 0) { return 1 }
    return 0
}

$exitCode = 1
try {
    $exitCode = Invoke-Main
} catch {
    Write-Fail ("unexpected failure: " + $_.Exception.Message)
    $exitCode = 1
}
exit ([int]$exitCode)