<#
.SYNOPSIS
  Builds the offline bootstrap bundle that ships inside the APK.

.DESCRIPTION
  The app must not download anything on the phone, so the Linux userland is
  prepared here and baked into app/src/main/assets/bootstrap/:

    rootfs.bin             Debian bookworm-slim arm64 root filesystem with
                           usr/local/node (official Node.js arm64 build),
                           opt/dsh/node_modules (pruned @deepseek-ai/dsh tree)
                           and opt/pnpm (the pnpm package, run through the Node
                           binary by the usr/local/bin/pnpm shim) already inside it
    proot-aarch64.bin      bin/proot plus lib/libtalloc.so.2 and
                           lib/libandroid-shmem.so (runs on the Android host,
                           outside the rootfs)
    manifest.json          sizes (compressed and unpacked), sha256 of both archives

  The archives are gzip tar but the files are named .bin on purpose: aapt2
  gunzips anything it recognises as *.gz while packaging, which silently doubles
  the APK. See docs/BUILD.md.

  Everything is fetched from official upstream only:

    * Debian rootfs - Docker Hub official image library/debian:bookworm-slim,
      arm64 manifest, first layer blob (gzip tar). The layer digest is the
      sha256 of the blob, so the download is verifiable end to end.
    * Node.js - nodejs.org/dist/v<version>/node-v<version>-linux-arm64.tar.xz,
      checked against SHASUMS256.txt.
    * proot, libtalloc, libandroid-shmem - Termux apt index for aarch64; each
      .deb is checked against the SHA256 in that index.
    * npm tree - npm install @deepseek-ai/dsh@<version> with
      --os=linux --cpu=arm64 --libc=glibc --ignore-scripts, then pruned.
    * pnpm - npmjs tarball pnpm@<version> (sha256 pinned, cross-checked against
      the registry integrity), plus a shim that runs it on the bundled Node.
      The harness shells out to pnpm for `dsh plugin install`.

  The Debian layer is NOT extracted to the Windows filesystem: its raw tar
  stream is decompressed, our extra entries are appended to it and the result
  is gzipped again, so symlinks, ownership and modes of the upstream rootfs
  survive the trip through a Windows build machine.

.PARAMETER Clean
  Delete build-cache/ first (downloads, npm tree, image) and rebuild from
  scratch. Requires network.

.PARAMETER SkipDownload
  Offline mode: never touch the network. Every artifact must already be in
  build-cache/ and pass its sha256 check, the npm tree must be installed.
  Missing artifact exits with code 3.

.PARAMETER OutDir
  Directory that receives rootfs.tar.gz, proot-aarch64.tar.gz and manifest.json.
  Default: <project>/app/src/main/assets/bootstrap

.PARAMETER AllowMovingDebianTag
  Accept the moving `bookworm-slim` tag when the pinned layer digest is gone.
  Without it such a build fails (exit 3) instead of silently packaging a
  different Debian snapshot: the pin is what makes the asset reproducible.

.PARAMETER VerifyDeterministic
  Self-check only: pack -VerifyTree (default: build-cache/image) twice with the
  same code path the bundle uses, print both sha256 pairs and fail if they
  differ. Downloads nothing and touches no asset in OutDir.

.PARAMETER VerifyTree
  Directory for -VerifyDeterministic. Default: <cache>/image.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -SkipDownload

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -Clean -OutDir D:\bundle

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -VerifyDeterministic -VerifyTree C:\tmp\tree

.NOTES
  Windows PowerShell 5.1 compatible, ASCII only.
  Needs: curl.exe (Windows 10+), bsdtar (Windows 10+ tar.exe, must be bsdtar
  because it reads .deb/ar and .tar.xz), npm + node on PATH for the dsh tree,
  about 4 GB of free disk.
  Reproducibility: every archive entry this script adds is written with
  uid/gid 0, uname/gname root, normalized modes and a fixed mtime taken from
  SOURCE_DATE_EPOCH (fallback 2025-01-01T00:00:00Z), entries are sorted by path
  and the gzip header carries no timestamp and a fixed OS byte. Two builds of the
  same inputs therefore produce byte-identical assets; -VerifyDeterministic
  proves it locally.
  Exit codes: 0 = bundle ok, 2 = not enough free disk, 3 = an upstream artifact
  is unavailable or has the wrong format/hash, 1 = anything else.
#>
#requires -Version 5.1

[CmdletBinding()]
param(
    [switch]$Clean,
    [switch]$SkipDownload,
    [string]$OutDir = "",
    [switch]$AllowMovingDebianTag,
    [switch]$VerifyDeterministic,
    [string]$VerifyTree = ""
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

# ---------------------------------------------------------------- constants

$script:Root = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($script:Root)) { $script:Root = (Get-Location).Path }
$script:Cache = Join-Path $script:Root "build-cache"
$script:Downloads = Join-Path $script:Cache "downloads"
$script:RegistryDir = Join-Path $script:Downloads "registry"
$script:DshTree = Join-Path $script:Cache "dsh-tree"
$script:Image = Join-Path $script:Cache "image"
$script:NodeExtract = Join-Path $script:Downloads "node-extract"
$script:PnpmExtract = Join-Path $script:Downloads "pnpm-extract"

if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $script:Root "app\src\main\assets\bootstrap"
}
$script:OutDir = [System.IO.Path]::GetFullPath($OutDir)

$script:RootfsAsset = "rootfs.bin"
$script:ProotAsset = "proot-aarch64.bin"
$script:ManifestAsset = "manifest.json"

# --- Debian (Docker Hub, official library/debian image)
$script:DebianRepo = "library/debian"
$script:DebianRef = "bookworm-slim"
# Pinned for reproducibility. The tag moves; these blobs are immutable. When the
# pinned digest cannot be downloaded, the build FAILS (exit 3) instead of silently
# resolving the tag - a different Debian snapshot means a different asset. Pass
# -AllowMovingDebianTag to accept the tag deliberately (see Find-DebianLayer).
$script:DebianLayerDigest = "sha256:2d66c782e4847b8495b17a4b86be1159aa13d140fe4fd17cb1d536953d5114c6"
$script:DebianLayerBytes = 28144358
$script:DebianManifestDigest = "sha256:ec8534cda2cb30f29f44f23e135297af7a1496f2990fd8e4e84aa36b081a757a"

# --- Termux packages (index is authoritative; pins are the offline fallback)
$script:TermuxIndexUrl = "https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages"
$script:TermuxBaseUrl = "https://packages.termux.dev/apt/termux-main/"
$script:TermuxPins = @{
    "proot" = @{
        File   = "pool/main/p/proot/proot_5.1.107.102_aarch64.deb"
        Bytes  = 103028
        Sha256 = "10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030"
    }
    "libtalloc" = @{
        File   = "pool/main/libt/libtalloc/libtalloc_2.5.0_aarch64.deb"
        Bytes  = 34036
        Sha256 = "556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7"
    }
    "libandroid-shmem" = @{
        File   = "pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb"
        Bytes  = 7216
        Sha256 = "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"
    }
}
# Fallback when SHASUMS256.txt cannot be fetched (Node 24.21.0 linux-arm64).
$script:NodeShaFallback = "6ad1325edbdb5649c379b75a237147a666c95d4f9ae8d340fef2d1575d289ad2"

# --- pnpm (the harness installs plugins by shelling out to `pnpm`)
# `dsh plugin install` runs pnpm in the profile directory: registry lookups
# (`pnpm view`) for the compatibility preflight first, then the install itself.
# A userland without pnpm answers exit code 127 and the CLI prints
# "dsh: pnpm was not found; install pnpm and make it available on PATH."
# pnpm is a plain Node program, so the image carries the package and a shim that
# runs it with the Node binary the image already ships - no second runtime.
$script:PnpmVersion = "11.28.5"
$script:PnpmTgzBytes = 5736887
$script:PnpmTgzSha256 = "1ef4e447a68713656064f3f174c0f44719960a043a3fe2299169d08cf1dbf8ee"
# npm "integrity" of the same tarball (registry metadata cross-check).
$script:PnpmTgzIntegrity = "sha512-SEVj0wtMKtJ8tIqpT/KzAtvOvI/2vyiBbCWJiG4UbOf3bzVPO8GkOOb16XaMMCqgpvet2CMpA81M+BQmy8FNng=="
# pnpm needs Node >= 22.13; the bundle pins Node 24.x, so the check only fires
# when somebody downgrades the Node pin without downgrading pnpm.
$script:PnpmMinNodeMajor = 22
$script:PnpmMinNodeMinor = 13

$script:MinFreeBytes = 4GB
$script:PruneLimitMb = 350

# --- reproducible packaging (review P3)
# Every entry this script appends to the archives gets this mtime, so two builds
# of the same input are byte-identical. SOURCE_DATE_EPOCH (reproducible-builds.org)
# overrides the constant; the constant itself is 2025-01-01T00:00:00Z.
$script:DeterministicEpochFallback = 1735689600
# Bump this whenever the *packaging* output changes shape (pax rebuild, entry
# order, mtime/ownership policy, gzip header) so a cached rootfs asset built by an
# older packer is not silently reused.
$script:PackagingFormat = 2
# gzip header fields are not covered by the CRC32, so they can be forced after
# compression: no mtime (bytes 4..7), XFL 0 and OS 3 = Unix. .NET writes 0,0,4,0
# today; forcing them keeps the asset stable across runtime upgrades.
$script:GzipExtraFlags = 0
$script:GzipOperatingSystem = 3

# The guest resolver is a placeholder on purpose: Bootstrap.kt rewrites
# etc/resolv.conf with the device DNS at install time, and it only does that
# while the file has no "nameserver" line yet.
$script:ResolvPlaceholder = "# Harness Mobile - placeholder, Bootstrap.kt rewrites this with the device DNS.`n"

$script:startedAt = Get-Date
$script:stepIndex = 0
$script:pruneBeforeMb = 0
$script:pruneAfterMb = 0
$script:script:rootfsBytes = 0

# ---------------------------------------------------------------- output

function Write-Step([string]$Text) {
    $script:stepIndex++
    Write-Host ""
    Write-Host ("== [{0}] {1}" -f $script:stepIndex, $Text) -ForegroundColor Cyan
}

function Write-Info([string]$Text) { Write-Host ("       " + $Text) -ForegroundColor Gray }
function Write-Ok([string]$Text) { Write-Host ("[ ok ] " + $Text) -ForegroundColor Green }
function Write-Warn([string]$Text) { Write-Host ("[warn] " + $Text) -ForegroundColor Yellow }
function Write-Fail([string]$Text) { Write-Host ("[fail] " + $Text) -ForegroundColor Red }

function Write-Mb([string]$Label, [double]$Bytes) {
    Write-Info ("{0}: {1} MB ({2} bytes)" -f $Label, (Format-Mb $Bytes), ([long]$Bytes))
}

function Format-Mb([double]$Bytes) {
    return ([math]::Round($Bytes / 1MB, 1)).ToString([System.Globalization.CultureInfo]::InvariantCulture)
}

function Stop-Critical([int]$Code, [string]$Message) {
    $ex = New-Object System.Exception($Message)
    $ex.Data["exitCode"] = $Code
    throw $ex
}

function Get-ElapsedText {
    $span = (Get-Date) - $script:startedAt
    return ("{0:hh\:mm\:ss}" -f $span)
}

# ---------------------------------------------------------------- process runner

function Invoke-Process {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [int]$TimeoutSec = 300,
        [string]$WorkDir = ""
    )

    $result = [pscustomobject]@{
        Code     = -1
        Out      = ""
        Error    = ""
        TimedOut = $false
    }
    $proc = $null
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $FilePath
        $psi.Arguments = Build-ArgumentLine $Arguments
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
        $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
        if (-not [string]::IsNullOrWhiteSpace($WorkDir)) { $psi.WorkingDirectory = $WorkDir }

        $proc = New-Object System.Diagnostics.Process
        $proc.StartInfo = $psi
        if (-not $proc.Start()) {
            $result.Error = "process did not start: $FilePath"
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
            try { [void]$proc.WaitForExit(3000) } catch { }
        } else {
            try { $result.Code = $proc.ExitCode } catch { $result.Code = -1 }
        }
        try { if ($stdoutTask.Wait(5000)) { $result.Out = $stdoutTask.Result.Trim() } } catch { }
        try { if ($stderrTask.Wait(5000)) { $result.Error = $stderrTask.Result.Trim() } } catch { }
    } catch {
        $result.Code = -1
        $result.Error = $_.Exception.Message
    } finally {
        if ($null -ne $proc) { try { $proc.Dispose() } catch { } }
    }
    return $result
}

function Build-ArgumentLine([string[]]$Arguments) {
    $parts = New-Object System.Collections.ArrayList
    foreach ($argument in $Arguments) {
        if ([string]::IsNullOrEmpty($argument)) {
            [void]$parts.Add('""')
            continue
        }
        if ($argument -notmatch '[\s"]') {
            [void]$parts.Add($argument)
            continue
        }
        $trailing = 0
        for ($i = $argument.Length - 1; $i -ge 0; $i--) {
            if ($argument[$i] -ne [char]92) { break }
            $trailing++
        }
        $escaped = $argument -replace '"', '\"'
        if ($trailing -gt 0) { $escaped = $escaped + ('\' * $trailing) }
        [void]$parts.Add('"' + $escaped + '"')
    }
    return ($parts -join " ")
}

# ---------------------------------------------------------------- small helpers

function Get-Sha256([string]$Path) {
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Test-Sha256([string]$Path, [string]$Expected) {
    if ([string]::IsNullOrWhiteSpace($Expected)) { return $false }
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
    $normalized = $Expected.ToLowerInvariant() -replace "^sha256:", ""
    return ((Get-Sha256 $Path) -eq $normalized)
}

function Get-FileLengthSafe([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return [long](-1) }
    return (Get-Item -LiteralPath $Path).Length
}

function Read-TextFileUtf8([string]$Path) {
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    $text = [System.Text.Encoding]::UTF8.GetString($bytes)
    return $text.TrimStart([char]0xFEFF)
}

function Get-BytesPrefix([string]$Path, [int]$Count) {
    $fs = [System.IO.File]::OpenRead($Path)
    try {
        $buffer = New-Object byte[] $Count
        $read = $fs.Read($buffer, 0, $Count)
        if ($read -lt $Count) {
            $trimmed = New-Object byte[] $read
            [Array]::Copy($buffer, $trimmed, $read)
            return ,$trimmed
        }
        return ,$buffer
    } finally {
        $fs.Dispose()
    }
}

function Read-BytesAt($Stream, [long]$Offset, [int]$Count) {
    $buffer = New-Object byte[] $Count
    [void]$Stream.Seek($Offset, [System.IO.SeekOrigin]::Begin)
    $read = 0
    while ($read -lt $Count) {
        $got = $Stream.Read($buffer, $read, $Count - $read)
        if ($got -le 0) { break }
        $read += $got
    }
    if ($read -lt $Count) {
        $trimmed = New-Object byte[] $read
        [Array]::Copy($buffer, 0, $trimmed, 0, $read)
        return ,$trimmed
    }
    return ,$buffer
}

function Get-FreeBytes {
    $drive = [System.IO.Path]::GetPathRoot($script:Root)
    $letter = $drive.Substring(0, 1)
    $info = Get-PSDrive -Name $letter -ErrorAction SilentlyContinue
    if ($null -eq $info) { return [long](-1) }
    return [long]$info.Free
}

function Assert-DiskSpace {
    $free = Get-FreeBytes
    if ($free -lt 0) {
        Write-Warn "cannot determine free disk space; continuing"
        return
    }
    Write-Info ("free disk: {0} GB" -f ([math]::Round($free / 1GB, 1)))
    if ($free -lt $script:MinFreeBytes) {
        Stop-Critical 2 ("not enough free disk space: {0} GB free, need at least 4 GB for the npm tree, image and archives" -f ([math]::Round($free / 1GB, 1)))
    }
}

function Get-FileSizeBytes([string]$Path) {
    if (Test-Path -LiteralPath $Path -PathType Leaf) { return (Get-Item -LiteralPath $Path).Length }
    return [long]0
}

function Measure-DirBytes([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return [long]0 }
    $files = Get-ChildItem -LiteralPath $Path -Recurse -File -ErrorAction SilentlyContinue
    $sum = ($files | Measure-Object -Property Length -Sum).Sum
    if ($null -eq $sum) { return [long]0 }
    return [long]$sum
}

function Measure-DirFiles([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return 0 }
    return @(Get-ChildItem -LiteralPath $Path -Recurse -File -ErrorAction SilentlyContinue).Count
}

# ---------------------------------------------------------------- tools

function Resolve-ToolPath([string]$Name, [string[]]$Candidates) {
    foreach ($candidate in $Candidates) {
        if (-not [string]::IsNullOrWhiteSpace($candidate) -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($null -ne $cmd -and $cmd.Source) { return $cmd.Source }
    return $null
}

function Initialize-Tools {
    $script:Curl = Resolve-ToolPath "curl.exe" @((Join-Path $env:SystemRoot "System32\curl.exe"))
    if ([string]::IsNullOrWhiteSpace($script:Curl)) {
        Stop-Critical 1 "curl.exe not found (Windows 10+ ships it in System32); cannot download artifacts"
    }
    $script:Tar = Resolve-ToolPath "tar.exe" @((Join-Path $env:SystemRoot "System32\tar.exe"))
    if ([string]::IsNullOrWhiteSpace($script:Tar)) {
        Stop-Critical 1 "tar.exe not found (Windows 10+ ships bsdtar in System32); it is required to read .tar.xz, .tar.gz and .deb"
    }
    $version = Invoke-Process -FilePath $script:Tar -Arguments @("--version") -TimeoutSec 30
    if ($version.Out -notmatch "bsdtar") {
        Stop-Critical 1 ("tar.exe is not bsdtar ('{0}'); GNU tar cannot read .deb (ar) archives. Install bsdtar." -f (($version.Out -split "\r?\n")[0]))
    }
    Write-Info ("bsdtar: " + (($version.Out -split "\r?\n")[0]))
    Write-Info ("curl  : " + $script:Curl)
}

function Get-NpmPath {
    $candidates = @(
        (Join-Path $env:ProgramFiles "nodejs\npm.cmd"),
        (Join-Path $env:APPDATA "npm\npm.cmd")
    )
    $npm = Resolve-ToolPath "npm.cmd" $candidates
    if ([string]::IsNullOrWhiteSpace($npm)) {
        $npm = Resolve-ToolPath "npm.cmd" @()
    }
    if ([string]::IsNullOrWhiteSpace($npm)) {
        Stop-Critical 1 "npm.cmd not found on PATH; install Node.js to build the dsh tree"
    }
    return $npm
}

# ---------------------------------------------------------------- download

function Invoke-CurlDownload {
    param(
        [string]$Url,
        [string]$Dest,
        [string[]]$Headers = @(),
        [int]$TimeoutSec = 900
    )
    if ($script:SkipDownload -eq $true) {
        Stop-Critical 3 ("offline mode (-SkipDownload): '{0}' is not in build-cache and cannot be downloaded" -f $Url)
    }
    $parent = Split-Path -Parent $Dest
    if (-not (Test-Path -LiteralPath $parent)) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
    $tmp = $Dest + ".part"
    if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force }
    $arguments = @("-4", "-sS", "-L", "--ssl-no-revoke", "-f", "--retry", "2", "--retry-delay", "3", "--max-time", "$TimeoutSec", "-o", $tmp)
    foreach ($header in $Headers) { $arguments += @("-H", $header) }
    $arguments += @($Url)
    Write-Info ("GET " + $Url)
    $run = Invoke-Process -FilePath $script:Curl -Arguments $arguments -TimeoutSec ($TimeoutSec + 60)
    if ($run.TimedOut -or $run.Code -ne 0) {
        if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue }
        $detail = $run.Error
        if ([string]::IsNullOrWhiteSpace($detail)) { $detail = ($run.Out -split "\r?\n" | Select-Object -First 1) }
        Stop-Critical 3 ("download failed ({0}) for {1}: {2}" -f $run.Code, $Url, $detail)
    }
    if (-not (Test-Path -LiteralPath $tmp)) {
        Stop-Critical 3 ("download produced no file for " + $Url)
    }
    if ((Get-Item -LiteralPath $tmp).Length -le 0) {
        Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        Stop-Critical 3 ("download is empty: " + $Url)
    }
    if (Test-Path -LiteralPath $Dest) { Remove-Item -LiteralPath $Dest -Force }
    Move-Item -LiteralPath $tmp -Destination $Dest -Force
}

function Get-CurlText {
    param([string]$Url, [string[]]$Headers = @(), [int]$TimeoutSec = 120)
    $tmp = Join-Path $script:Downloads ("fetch-" + [guid]::NewGuid().ToString("N") + ".tmp")
    Invoke-CurlDownload -Url $Url -Dest $tmp -Headers $Headers -TimeoutSec $TimeoutSec
    try {
        return (Read-TextFileUtf8 $tmp)
    } finally {
        Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
    }
}

# ---------------------------------------------------------------- Debian layer

function Get-DockerToken {
    $url = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:{0}:pull" -f $script:DebianRepo
    $tokenFile = Join-Path $script:RegistryDir "token.json"
    if (-not (Test-Path -LiteralPath $script:RegistryDir)) { New-Item -ItemType Directory -Force -Path $script:RegistryDir | Out-Null }
    Invoke-CurlDownload -Url $url -Dest $tokenFile
    $token = (ConvertFrom-Json (Read-TextFileUtf8 $tokenFile)).token
    if ([string]::IsNullOrWhiteSpace($token)) { Stop-Critical 3 "docker auth returned no token" }
    return $token
}

function Get-RemoteText {
    param([string]$Url, [string[]]$Headers = @(), [string]$CacheName = "", [int]$TimeoutSec = 120)
    $cachePath = ""
    if (-not [string]::IsNullOrWhiteSpace($CacheName)) {
        $cachePath = Join-Path $script:RegistryDir $CacheName
        if ((Test-Path -LiteralPath $cachePath) -and ((Get-Item -LiteralPath $cachePath).Length -gt 0)) {
            return (Read-TextFileUtf8 $cachePath)
        }
    }
    $text = Get-CurlText -Url $Url -Headers $Headers -TimeoutSec $TimeoutSec
    if (-not [string]::IsNullOrWhiteSpace($cachePath)) {
        $dir = Split-Path -Parent $cachePath
        if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
        [System.IO.File]::WriteAllText($cachePath, $text, (New-Object System.Text.UTF8Encoding($false)))
    }
    return $text
}

function Find-DebianLayer {
    $candidates = @(
        (Join-Path $script:Downloads "debian-bookworm-slim-arm64-layer.tar.gz"),
        (Join-Path $script:Cache "debian-bookworm-slim-arm64.tar.gz")
    )
    foreach ($candidate in $candidates) {
        if (-not (Test-Path -LiteralPath $candidate -PathType Leaf)) { continue }
        $size = (Get-Item -LiteralPath $candidate).Length
        if ($size -le 0) { continue }
        Write-Info ("candidate: {0} ({1} bytes)" -f $candidate, $size)
        if (Test-Sha256 $candidate $script:DebianLayerDigest) {
            Write-Ok ("using cached Debian layer: {0}" -f $candidate)
            return $candidate
        }
        Write-Warn ("cached file does not match the pinned layer digest: " + $candidate)
    }
    if ($script:SkipDownload -eq $true) {
        Stop-Critical 3 ("offline mode (-SkipDownload): Debian layer is not in build-cache (expected {0} bytes, sha256 {1})" -f $script:DebianLayerBytes, $script:DebianLayerDigest)
    }

    $token = Get-DockerToken
    $auth = @("Authorization: Bearer " + $token)
    $blobDest = $candidates[0]

    # 1) pinned blob digest: immutable, cheapest and reproducible
    try {
        Invoke-CurlDownload -Url ("https://registry-1.docker.io/v2/{0}/blobs/{1}" -f $script:DebianRepo, $script:DebianLayerDigest) -Dest $blobDest -Headers $auth -TimeoutSec 900
        if (Test-Sha256 $blobDest $script:DebianLayerDigest) {
            Write-Ok "downloaded pinned Debian layer"
            return $blobDest
        }
        Write-Warn ("the pinned Debian layer blob did not verify against {0}" -f $script:DebianLayerDigest)
    } catch {
        Write-Warn ("the pinned Debian layer blob is unavailable: {0}" -f $_.Exception.Message)
    }
    if (-not $script:AllowMovingDebianTag) {
        Stop-Critical 3 ("the pinned Debian layer {0} could not be downloaded or verified, and the build will not fall back to the moving tag '{1}' by itself: the asset would stop being reproducible. Fix: retry the download, update `$script:DebianLayerDigest` (+ `$script:DebianLayerBytes`) to the current digest, or pass -AllowMovingDebianTag to accept the tag on purpose." -f $script:DebianLayerDigest, $script:DebianRef)
    }
    Write-Warn ("-AllowMovingDebianTag: resolving the moving tag '{0}' instead of the pinned blob" -f $script:DebianRef)

    # 2) resolve the tag to an arm64 manifest, then its first layer
    $acceptList = "application/vnd.oci.image.index.v1+json,application/vnd.docker.distribution.manifest.list.v2+json,application/vnd.docker.distribution.manifest.v2+json,application/vnd.oci.image.manifest.v1+json"
    $indexText = Get-RemoteText -Url ("https://registry-1.docker.io/v2/{0}/manifests/{1}" -f $script:DebianRepo, $script:DebianRef) -Headers (@($auth[0], "Accept: " + $acceptList)) -CacheName "index.json"
    $index = ConvertFrom-Json $indexText
    $armManifest = $null
    foreach ($entry in @($index.manifests)) {
        if ($null -eq $entry.platform) { continue }
        if ($entry.platform.architecture -eq "arm64" -and $entry.platform.os -eq "linux") { $armManifest = $entry; break }
    }
    if ($null -eq $armManifest) { Stop-Critical 3 "the Debian image list has no linux/arm64 manifest" }
    $acceptManifest = "application/vnd.docker.distribution.manifest.v2+json,application/vnd.oci.image.manifest.v1+json"
    $manifestText = Get-RemoteText -Url ("https://registry-1.docker.io/v2/{0}/manifests/{1}" -f $script:DebianRepo, $armManifest.digest) -Headers (@($auth[0], "Accept: " + $acceptManifest)) -CacheName "manifest-arm64.json"
    $manifest = ConvertFrom-Json $manifestText
    $layer = @($manifest.layers)[0]
    if ($null -eq $layer) { Stop-Critical 3 "the Debian arm64 manifest has no layers" }
    if ($layer.mediaType -notmatch "gzip") { Stop-Critical 3 ("unexpected Debian layer media type: " + $layer.mediaType) }
    Write-Info ("resolved layer {0} ({1} bytes)" -f $layer.digest, $layer.size)
    Invoke-CurlDownload -Url ("https://registry-1.docker.io/v2/{0}/blobs/{1}" -f $script:DebianRepo, $layer.digest) -Dest $blobDest -Headers $auth -TimeoutSec 900
    if (-not (Test-Sha256 $blobDest ([string]$layer.digest))) {
        Stop-Critical 3 ("Debian layer sha256 mismatch: expected {0}" -f $layer.digest)
    }
    if ($layer.digest -ne $script:DebianLayerDigest) {
        if (-not $script:AllowMovingDebianTag) {
            Stop-Critical 3 ("the moving tag '{0}' now points at {1}, not at the pinned {2}: the bundle would not be reproducible. Update `$script:DebianLayerDigest` (+ `$script:DebianLayerBytes`) or pass -AllowMovingDebianTag to accept the new snapshot on purpose." -f $script:DebianRef, $layer.digest, $script:DebianLayerDigest)
        }
        Write-Warn ("upstream bookworm-slim moved to {0}; building from it because -AllowMovingDebianTag was passed (pinned was {1})" -f $layer.digest, $script:DebianLayerDigest)
    }
    Write-Ok "downloaded Debian layer"
    return $blobDest
}

# ---------------------------------------------------------------- node

function Find-NodeTarball([string]$NodeVersion) {
    $fileName = "node-v$NodeVersion-linux-arm64.tar.xz"
    $tarPath = Join-Path $script:Downloads $fileName
    $shasumsPath = Join-Path $script:Downloads "SHASUMS256.txt"
    $baseUrl = "https://nodejs.org/dist/v$NodeVersion"

    $expected = ""
    if (Test-Path -LiteralPath $shasumsPath) {
        $expected = Get-NodeChecksumFrom (Read-TextFileUtf8 $shasumsPath) $fileName
    }
    if ([string]::IsNullOrWhiteSpace($expected)) {
        if ($script:SkipDownload -ne $true) {
            try {
                Invoke-CurlDownload -Url ($baseUrl + "/SHASUMS256.txt") -Dest $shasumsPath
                $expected = Get-NodeChecksumFrom (Read-TextFileUtf8 $shasumsPath) $fileName
            } catch {
                Write-Warn ("cannot fetch SHASUMS256.txt: {0}" -f $_.Exception.Message)
            }
        }
    }
    if ([string]::IsNullOrWhiteSpace($expected)) { $expected = $script:NodeShaFallback }

    if (Test-Path -LiteralPath $tarPath) {
        if (Test-Sha256 $tarPath $expected) {
            Write-Ok ("using cached Node tarball ({0} bytes)" -f (Get-Item -LiteralPath $tarPath).Length)
            return $tarPath
        }
        Write-Warn "cached Node tarball has the wrong sha256; re-downloading"
    } else {
        if ($script:SkipDownload -eq $true) {
            Stop-Critical 3 ("offline mode (-SkipDownload): {0} is missing" -f $tarPath)
        }
        Invoke-CurlDownload -Url ($baseUrl + "/" + $fileName) -Dest $tarPath -TimeoutSec 900
    }
    if (-not (Test-Sha256 $tarPath $expected)) {
        Stop-Critical 3 ("Node tarball sha256 mismatch: expected {0}" -f $expected)
    }
    return $tarPath
}

function Get-NodeChecksumFrom([string]$Text, [string]$FileName) {
    foreach ($line in ($Text -split "\r?\n")) {
        $trimmed = $line.Trim()
        if ($trimmed.Length -eq 0) { continue }
        $parts = $trimmed -split "\s+"
        if ($parts.Count -ge 2 -and $parts[1] -eq $FileName) { return $parts[0].ToLowerInvariant() }
    }
    return ""
}

# ---------------------------------------------------------------- termux

function Get-TermuxIndexText {
    $indexPath = Join-Path $script:Downloads "termux-Packages"
    if ((Test-Path -LiteralPath $indexPath) -and ((Get-Item -LiteralPath $indexPath).Length -gt 0)) {
        return (Read-TextFileUtf8 $indexPath)
    }
    if ($script:SkipDownload -eq $true) {
        Stop-Critical 3 ("offline mode (-SkipDownload): Termux Packages index is missing ({0})" -f $indexPath)
    }
    Invoke-CurlDownload -Url $script:TermuxIndexUrl -Dest $indexPath -TimeoutSec 180
    return (Read-TextFileUtf8 $indexPath)
}

function Get-AptStanza([string]$IndexText, [string]$PackageName) {
    $blocks = $IndexText -split "\r?\n\r?\n"
    foreach ($block in $blocks) {
        if ($block -match ("(?m)^Package:\s*" + [regex]::Escape($PackageName) + "\s*$")) { return $block }
    }
    return $null
}

function Get-AptField([string]$Stanza, [string]$FieldName) {
    $match = [regex]::Match($Stanza, "(?m)^" + [regex]::Escape($FieldName) + ":\s*(.+)$")
    if (-not $match.Success) { return "" }
    return $match.Groups[1].Value.Trim()
}

function Find-TermuxDeb([string]$PackageName, [string]$IndexText) {
    $stanza = Get-AptStanza $IndexText $PackageName
    $file = ""
    $expectedSha = ""
    $expectedBytes = [long]0
    if ($null -ne $stanza) {
        $file = Get-AptField $stanza "Filename"
        $expectedSha = (Get-AptField $stanza "SHA256").ToLowerInvariant()
        $sizeText = Get-AptField $stanza "Size"
        if ($sizeText -match '^\d+$') { $expectedBytes = [long]$sizeText }
    }
    if ([string]::IsNullOrWhiteSpace($file)) {
        if ($script:TermuxPins.ContainsKey($PackageName)) {
            $pin = $script:TermuxPins[$PackageName]
            $file = $pin.File
            $expectedSha = ([string]$pin.Sha256).ToLowerInvariant()
            $expectedBytes = [long]$pin.Bytes
        } else {
            Stop-Critical 3 ("Termux package '{0}' is not in the index and has no pinned fallback" -f $PackageName)
        }
    }

    $localPath = Join-Path $script:Downloads (Split-Path $file -Leaf)
    if (Test-Path -LiteralPath $localPath) {
        if (Test-Sha256 $localPath $expectedSha) {
            Write-Info ("using cached {0}" -f (Split-Path $file -Leaf))
            return $localPath
        }
        Write-Warn ("cached {0} has the wrong sha256; re-downloading" -f (Split-Path $file -Leaf))
    }
    if ($script:SkipDownload -eq $true) {
        Stop-Critical 3 ("offline mode (-SkipDownload): {0} is missing" -f $localPath)
    }
    Invoke-CurlDownload -Url ($script:TermuxBaseUrl + $file) -Dest $localPath -TimeoutSec 300
    if (-not (Test-Sha256 $localPath $expectedSha)) {
        Stop-Critical 3 ("{0} sha256 mismatch: expected {1}" -f (Split-Path $file -Leaf), $expectedSha)
    }
    $actualBytes = (Get-Item -LiteralPath $localPath).Length
    if ($expectedBytes -gt 0 -and $actualBytes -ne $expectedBytes) {
        Write-Warn ("{0}: index says {1} bytes, local file has {2}" -f (Split-Path $file -Leaf), $expectedBytes, $actualBytes)
    }
    return $localPath
}

# ---------------------------------------------------------------- extraction

function Expand-DebPackage([string]$DebPath, [string]$DestRoot, [string[]]$Suffixes = @()) {
    if (Test-Path -LiteralPath $DestRoot) { Remove-Item -LiteralPath $DestRoot -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $DestRoot | Out-Null
    $arDir = Join-Path $DestRoot "_ar"
    New-Item -ItemType Directory -Force -Path $arDir | Out-Null
    $run = Invoke-Process -FilePath $script:Tar -Arguments @("-xf", $DebPath, "-C", $arDir) -TimeoutSec 120
    if ($run.Code -ne 0) {
        Stop-Critical 3 ("cannot read .deb archive {0}: {1}" -f $DebPath, $run.Error)
    }
    $dataArchive = Get-ChildItem -LiteralPath $arDir -Filter "data.tar*" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($null -eq $dataArchive) {
        Stop-Critical 3 ("{0} has no data.tar member" -f $DebPath)
    }
    $dataRoot = Join-Path $DestRoot "data"
    New-Item -ItemType Directory -Force -Path $dataRoot | Out-Null

    if ($Suffixes.Count -eq 0) {
        $run = Invoke-Process -FilePath $script:Tar -Arguments @("-xf", $dataArchive.FullName, "-C", $dataRoot) -TimeoutSec 180
        if ($run.Code -ne 0) {
            Stop-Critical 3 ("cannot extract {0}: {1}" -f $dataArchive.Name, $run.Error)
        }
        return $dataRoot
    }

    # Termux .debs contain symlinks (for example share/doc/<pkg>/copyright).
    # Windows cannot create most of them in an unprivileged process, so pull
    # out only the members we actually ship instead of the whole package.
    $listRun = Invoke-Process -FilePath $script:Tar -Arguments @("-tf", $dataArchive.FullName) -TimeoutSec 120
    if ($listRun.Code -ne 0) {
        Stop-Critical 3 ("cannot list {0}: {1}" -f $dataArchive.Name, $listRun.Error)
    }
    $selected = New-Object System.Collections.ArrayList
    foreach ($member in ($listRun.Out -split "\r?\n")) {
        $name = $member.Trim()
        if ($name.Length -eq 0) { continue }
        foreach ($suffix in $Suffixes) {
            if ($name.EndsWith($suffix)) {
                [void]$selected.Add($name)
                break
            }
        }
    }
    if ($selected.Count -eq 0) {
        Stop-Critical 3 ("none of the requested members ({0}) exist in {1}" -f ($Suffixes -join ", "), (Split-Path $DebPath -Leaf))
    }
    $arguments = @("-xf", $dataArchive.FullName, "-C", $dataRoot)
    foreach ($member in $selected) { $arguments += $member }
    $run = Invoke-Process -FilePath $script:Tar -Arguments $arguments -TimeoutSec 180
    if ($run.Code -ne 0) {
        Stop-Critical 3 ("cannot extract the requested members from {0}: {1}" -f $dataArchive.Name, $run.Error)
    }
    Write-Info ("extracted {0} member(s) from {1}" -f $selected.Count, (Split-Path $DebPath -Leaf))
    return $dataRoot
}

function Expand-NodeTarball([string]$TarPath, [string]$NodeVersion) {
    $rootName = "node-v$NodeVersion-linux-arm64"
    $nodePath = Join-Path $script:NodeExtract ($rootName + "\bin\node")
    $licensePath = Join-Path $script:NodeExtract ($rootName + "\LICENSE")
    if ((Test-Path -LiteralPath $nodePath) -and ((Get-Item -LiteralPath $nodePath).Length -gt 0)) {
        Write-Info "using extracted node binary from cache"
        return [pscustomobject]@{ Node = $nodePath; License = $(if (Test-Path -LiteralPath $licensePath) { $licensePath } else { "" }) }
    }
    if (Test-Path -LiteralPath $script:NodeExtract) { Remove-Item -LiteralPath $script:NodeExtract -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $script:NodeExtract | Out-Null
    $members = @(($rootName + "/bin/node"), ($rootName + "/LICENSE"))
    $run = Invoke-Process -FilePath $script:Tar -Arguments (@("-xf", $TarPath, "-C", $script:NodeExtract) + $members) -TimeoutSec 300
    if ($run.Code -ne 0) {
        Stop-Critical 3 ("cannot extract the node binary: {0}" -f $run.Error)
    }
    if (-not (Test-Path -LiteralPath $nodePath)) {
        Stop-Critical 3 "the Node tarball has no bin/node member"
    }
    $license = ""
    if (Test-Path -LiteralPath $licensePath) { $license = $licensePath }
    return [pscustomobject]@{ Node = $nodePath; License = $license }
}

# ---------------------------------------------------------------- ELF checks

function Test-ElfArm64([string]$Path, [string]$Label) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        Stop-Critical 3 ("{0} is missing: {1}" -f $Label, $Path)
    }
    $prefix = Get-BytesPrefix $Path 20
    if ($prefix.Length -lt 20) { Stop-Critical 3 ("{0} is too small to be an ELF: {1}" -f $Label, $Path) }
    $hex = ($prefix | ForEach-Object { $_.ToString("X2") }) -join " "
    $isElf = ($prefix[0] -eq 0x7F -and $prefix[1] -eq 0x45 -and $prefix[2] -eq 0x4C -and $prefix[3] -eq 0x46)
    $class = $prefix[4]
    $endian = $prefix[5]
    $machine = ([int]$prefix[18]) + ([int]$prefix[19] * 256)
    Write-Info ("{0} ELF: {1}" -f $Label, $hex)
    Write-Info ("{0}: class={1} (2=ELF64) endian={2} (1=LE) e_machine=0x{3:X} (arm64=0xB7)" -f $Label, $class, $endian, $machine)
    if (-not $isElf) { Stop-Critical 3 ("{0} is not an ELF file (magic mismatch)" -f $Label) }
    if ($class -ne 2) { Stop-Critical 3 ("{0} is not ELF64 (class={1})" -f $Label, $class) }
    if ($endian -ne 1) { Stop-Critical 3 ("{0} is not little-endian" -f $Label) }
    if ($machine -ne 0xB7) { Stop-Critical 3 ("{0} is not AArch64 (e_machine=0x{1:X})" -f $Label, $machine) }
    Write-Ok ("{0} is ELF64 AArch64" -f $Label)
}

function Get-ElfNeededLibraries([string]$Path) {
    # Simple, honest heuristic: DT_NEEDED strings sit in the dynamic string
    # table of the file as plain "lib*.so*" names.
    $bytes = Get-BytesPrefix $Path 200000
    $text = [System.Text.Encoding]::ASCII.GetString($bytes)
    $found = New-Object System.Collections.ArrayList
    foreach ($match in [regex]::Matches($text, "lib[a-zA-Z0-9_+.\-]*\.so(\.[0-9]+)*")) {
        $name = $match.Value
        if (-not $found.Contains($name)) { [void]$found.Add($name) }
    }
    return @($found)
}

# ---------------------------------------------------------------- prune

function Assert-NoMissingDshDeps([string]$NodeModules) {
    # Gate, not advice: a pruned tree that lost a runtime dependency boots into a
    # broken harness, so a missing audit script or interpreter fails the build.
    # The audit prints JSON (--json) and we read that JSON - the previous text
    # parsing hid gaps behind a regexp, a truncated importer list and a "skip"
    # branch that turned every failure into a warning.
    $auditScript = Join-Path $script:Root "scripts\find-missing-deps.mjs"
    if (-not (Test-Path -LiteralPath $auditScript)) {
        Stop-Critical 1 ("dependency audit is required but missing: " + $auditScript)
    }
    $nodeExe = $null
    foreach ($cand in @("node.exe", "node")) {
        $cmd = Get-Command $cand -ErrorAction SilentlyContinue
        if ($cmd) { $nodeExe = $cmd.Source; break }
    }
    if (-not $nodeExe) {
        Stop-Critical 1 "dependency audit is required but node is not on PATH"
    }
    $treeRoot = Split-Path -Parent $NodeModules
    $run = Invoke-Process -FilePath $nodeExe -Arguments @($auditScript, $treeRoot, "--json") -TimeoutSec 1800
    if ([string]::IsNullOrWhiteSpace($run.Out)) {
        Stop-Critical 1 ("the dependency audit printed nothing (exit {0}): {1}" -f $run.Code, $run.Error)
    }
    $report = $null
    try {
        $report = ConvertFrom-Json $run.Out
    } catch {
        Stop-Critical 1 ("the dependency audit did not return JSON (exit {0}): {1}" -f $run.Code, $run.Out)
    }
    if ($null -eq $report.present) {
        Stop-Critical 1 ("the dependency audit JSON has no 'present' field (exit {0}): {1}" -f $run.Code, $run.Out)
    }
    $missing = @($report.missing)
    Write-Info "dependency audit:"
    Write-Info ("  present @deepseek-ai packages: {0}" -f $report.present)
    if ($missing.Count -eq 0) {
        Write-Ok ("no pruned @deepseek-ai package is imported ({0} checked)" -f $report.present)
        return
    }
    $lines = New-Object System.Collections.ArrayList
    foreach ($entry in $missing) {
        $importers = @($entry.importers) -join ", "
        [void]$lines.Add(("  {0}  <- {1}" -f $entry.name, $importers))
    }
    Stop-Critical 3 ("pruning removed runtime dependencies ({0}):`n{1}" -f $missing.Count, ($lines -join "`n"))
}

function Prune-DshTree([string]$NodeModules) {
    Write-Step "prune node_modules"
    if (-not (Test-Path -LiteralPath $NodeModules)) {
        Stop-Critical 3 ("node_modules is missing: {0}" -f $NodeModules)
    }
    $before = Measure-DirBytes $NodeModules
    $beforeFiles = Measure-DirFiles $NodeModules
    $script:pruneBeforeMb = [math]::Round($before / 1MB, 1)
    Write-Info ("before: {0} MB in {1} files" -f $script:pruneBeforeMb, $beforeFiles)

    $removedFiles = 0
    $files = @(Get-ChildItem -LiteralPath $NodeModules -Recurse -File -ErrorAction SilentlyContinue)
    foreach ($file in $files) {
        $name = $file.Name
        if ($name.EndsWith(".map") -or $name.EndsWith(".d.ts") -or $name.EndsWith(".md")) {
            try {
                Remove-Item -LiteralPath $file.FullName -Force -ErrorAction Stop
                $removedFiles++
            } catch { }
        }
    }
    Write-Info ("removed {0} files (*.map, *.d.ts, *.md)" -f $removedFiles)

    $testDirNames = @("test", "tests", "__tests__", "spec", "examples")
    # Packages that must survive pruning even though their name looks
    # platform-specific: `@deepseek-ai/dsh-subprocess-local` and
    # `@deepseek-ai/dsh-sandbox-windows-acl` import `@deepseek-ai/dsh-win32-process`
    # unconditionally (it is a 68 KB JS shim, not a win32 binary). Dropping it made
    # `dsh web` boot with nine plugins stuck in "pending" вЂ” no subprocess service, no
    # shell tool, no terminal. See docs/BUILD.md.
    $keepPackages = @("dsh-win32-process")
    $dirs = @(Get-ChildItem -LiteralPath $NodeModules -Recurse -Directory -ErrorAction SilentlyContinue)
    $toDelete = New-Object System.Collections.ArrayList
    foreach ($dir in $dirs) {
        $name = $dir.Name
        $isScopePackage = $dir.Parent -and $dir.Parent.Name -eq '@deepseek-ai'
        $victim = $false
        if ($testDirNames -contains $name) { $victim = $true }
        elseif ($isScopePackage) {
            # A whole package: only the explicitly libc/wasm-flavoured ones go, and
            # never a package the runtime imports.
            if ($keepPackages -notcontains $name -and
                $name -match '(?i)^(libreoffice-kit-wasm|sherpa-onnx-.*|.*-win32-.*|.*-darwin-.*)$') {
                $victim = $true
            }
        }
        elseif ($name -match '(?i)(win32|darwin)') { $victim = $true }
        elseif ($name -match '(?i)^(libreoffice-kit-wasm|sherpa-onnx-.*|.*-win32-.*|.*-darwin-.*)$') { $victim = $true }
        if ($victim) { [void]$toDelete.Add($dir.FullName) }
    }
    # Deepest first so a parent is removed only after its children are gone.
    $ordered = @($toDelete | Sort-Object -Property Length -Descending)
    $removedDirs = 0
    foreach ($path in $ordered) {
        if (-not (Test-Path -LiteralPath $path)) { continue }
        try {
            Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
            $removedDirs++
        } catch { }
    }
    Write-Info ("removed {0} directories (tests, win32/darwin, wasm, sherpa-onnx)" -f $removedDirs)

    $after = Measure-DirBytes $NodeModules
    $afterFiles = Measure-DirFiles $NodeModules
    $script:pruneAfterMb = [math]::Round($after / 1MB, 1)
    Write-Ok ("after: {0} MB in {1} files (saved {2} MB)" -f $script:pruneAfterMb, $afterFiles, [math]::Round(($before - $after) / 1MB, 1))
    # Safety net: pruning must never remove a @deepseek-ai package that the runtime
    # imports (that is how `dsh web` ended up booting with nine "pending" plugins).
    # Only optional platform flavours may be reported missing.
    Assert-NoMissingDshDeps $NodeModules
    if ($script:pruneAfterMb -gt $script:PruneLimitMb) {
        Write-Warn ("pruned tree is {0} MB, more than the {1} MB target" -f $script:pruneAfterMb, $script:PruneLimitMb)
    }
}

# ---------------------------------------------------------------- npm

function Ensure-RuntimePackages([string]$DshVersion) {
    Write-Step "runtime-only packages"
    $scriptFile = Join-Path $script:Root "scripts\ensure-runtime-packages.mjs"
    if (-not (Test-Path -LiteralPath $scriptFile)) {
        Stop-Critical 3 ("missing helper: {0}" -f $scriptFile)
    }
    $nodeExe = $null
    foreach ($cand in @("node.exe", "node")) {
        $cmd = Get-Command $cand -ErrorAction SilentlyContinue
        if ($cmd) { $nodeExe = $cmd.Source; break }
    }
    if (-not $nodeExe) { Stop-Critical 3 "node not found on PATH (needed to restore runtime-only packages)" }
    $fixDir = Join-Path $script:Downloads "npm-fix"
    & $nodeExe $scriptFile $script:DshTree $DshVersion --tgz-dir $fixDir 2>&1 | ForEach-Object { Write-Info "$_" }
    if ($LASTEXITCODE -ne 0) {
        Stop-Critical 3 "runtime-only packages could not be restored (see docs/BUILD.md)"
    }
    Write-Ok "runtime-only packages present"
}

function Install-DshTree([string]$DshVersion) {
    Write-Step "npm tree"
    $marker = Join-Path $script:DshTree "node_modules\@deepseek-ai\dsh\package.json"
    if (Test-Path -LiteralPath $marker) {
        try {
            $info = ConvertFrom-Json (Read-TextFileUtf8 $marker)
            if ($info.version -eq $DshVersion) {
                Write-Ok ("cached npm tree already has @deepseek-ai/dsh@{0}" -f $DshVersion)
                return
            }
            Write-Warn ("cached npm tree has version {0}, want {1}; reinstalling" -f $info.version, $DshVersion)
        } catch {
            Write-Warn "cached npm tree marker is unreadable; reinstalling"
        }
    }
    if ($script:SkipDownload -eq $true) {
        Stop-Critical 3 ("offline mode (-SkipDownload): npm tree for @deepseek-ai/dsh@{0} is not installed" -f $DshVersion)
    }
    if (Test-Path -LiteralPath $script:DshTree) { Remove-Item -LiteralPath $script:DshTree -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $script:DshTree | Out-Null

    $npm = Get-NpmPath
    $log = Join-Path $script:Cache "npm-install.log"
    $npmArgs = "install ""@deepseek-ai/dsh@$DshVersion"" --os=linux --cpu=arm64 --libc=glibc --ignore-scripts --no-audit --no-fund"
    $commandLine = 'cd /d "{0}" && "{1}" {2} > "{3}" 2>&1' -f $script:DshTree, $npm, $npmArgs, $log
    Write-Info ("npm: " + $npm)
    Write-Info ("installing @deepseek-ai/dsh@{0} for linux/arm64/glibc (this takes a couple of minutes)" -f $DshVersion)
    $started = Get-Date
    $run = Invoke-Process -FilePath $env:ComSpec -Arguments @("/d", "/s", "/c", $commandLine) -TimeoutSec 2400
    $elapsed = (Get-Date) - $started
    if (Test-Path -LiteralPath $log) {
        $tailLines = @(Get-Content -LiteralPath $log -Tail 12 -ErrorAction SilentlyContinue)
        foreach ($line in $tailLines) { Write-Info $line }
    }
    if ($run.TimedOut) { Stop-Critical 1 "npm install timed out after 40 minutes" }
    if ($run.Code -ne 0) {
        Stop-Critical 3 ("npm install failed with exit code {0} (see {1})" -f $run.Code, $log)
    }
    if (-not (Test-Path -LiteralPath $marker)) {
        Stop-Critical 3 ("npm install finished but @deepseek-ai/dsh is missing in " + $script:DshTree)
    }
    Write-Ok ("npm install finished in {0:m\:ss}" -f $elapsed)
}

# ---------------------------------------------------------------- pnpm

# The image has no package manager of its own: the Debian layer is slim, and the
# harness tree is vendored at build time, so nothing ever needed one until the
# plugin installer started shelling out to `pnpm`. `dsh plugin install` runs
# pnpm in the profile directory, which means a userland without pnpm can only
# answer "dsh: pnpm was not found; install pnpm and make it available on PATH."
# (exit code 127). pnpm ships here as the published npm tarball plus a shim that
# runs it with the Node binary already in the image.
function Find-PnpmTarball([string]$Version) {
    $url = "https://registry.npmjs.org/pnpm/-/pnpm-$Version.tgz"
    $dest = Join-Path $script:Downloads ("pnpm-$Version.tgz")
    $archived = $false
    if (Test-Path -LiteralPath $dest) {
        if ((Test-Sha256 $dest $script:PnpmTgzSha256) -and ((Get-Item -LiteralPath $dest).Length -eq [long]$script:PnpmTgzBytes)) {
            Write-Info ("using cached pnpm tarball " + (Split-Path $dest -Leaf))
            $archived = $true
        } else {
            Write-Warn "cached pnpm tarball does not match the pinned sha256; downloading again"
            Remove-Item -LiteralPath $dest -Force
        }
    }
    if (-not $archived) {
        Invoke-CurlDownload -Url $url -Dest $dest -TimeoutSec 300
        $bytes = (Get-Item -LiteralPath $dest).Length
        if ($bytes -ne [long]$script:PnpmTgzBytes) {
            Stop-Critical 3 ("pnpm-$Version.tgz is $bytes bytes, expected $($script:PnpmTgzBytes)")
        }
        $sha = Get-Sha256 $dest
        if ($sha -ne $script:PnpmTgzSha256) {
            Stop-Critical 3 ("pnpm-$Version.tgz sha256 $sha, expected $($script:PnpmTgzSha256)")
        }
        # The pinned hash is authoritative; the registry metadata is a second
        # opinion so a moved tarball cannot silently pass.
        $meta = Get-RemoteText -Url ("https://registry.npmjs.org/pnpm/" + $Version) -CacheName ("pnpm-$Version.json")
        if (-not [string]::IsNullOrWhiteSpace($meta)) {
            try {
                $json = ConvertFrom-Json $meta
                $integrity = [string]$json.dist.integrity
                if (-not [string]::IsNullOrWhiteSpace($integrity) -and $integrity -ne $script:PnpmTgzIntegrity) {
                    Write-Warn ("registry integrity for pnpm-$Version differs from the pinned value: " + $integrity)
                }
            } catch {
                Write-Info "registry metadata is not valid JSON; the pinned hash stands"
            }
        }
        Write-Ok ("pnpm tarball: {0} MB, sha256 {1}" -f (Format-Mb $bytes), $sha)
    }
    return $dest
}

function Expand-PnpmTarball([string]$TarPath, [string]$Version) {
    $package = Join-Path $script:PnpmExtract "package"
    $entry = Join-Path $package "bin\pnpm.mjs"
    $manifestPath = Join-Path $package "package.json"
    if (Test-Path -LiteralPath $entry) {
        $cached = ConvertFrom-Json (Read-TextFileUtf8 $manifestPath)
        if ([string]$cached.version -eq $Version) {
            Write-Info "using extracted pnpm package from cache"
            return $package
        }
        Write-Info "cached pnpm package is version $($cached.version), expected $Version; extracting again"
    }
    if (Test-Path -LiteralPath $script:PnpmExtract) { Remove-Item -LiteralPath $script:PnpmExtract -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $script:PnpmExtract | Out-Null
    $run = Invoke-Process -FilePath $script:Tar -Arguments @("-xf", $TarPath, "-C", $script:PnpmExtract) -TimeoutSec 600
    if ($run.Code -ne 0) {
        Stop-Critical 3 ("cannot extract the pnpm tarball: " + $run.Error)
    }
    if (-not (Test-Path -LiteralPath $entry)) {
        Stop-Critical 3 "the pnpm tarball has no package/bin/pnpm.mjs member"
    }
    $manifest = ConvertFrom-Json (Read-TextFileUtf8 $manifestPath)
    if ([string]$manifest.version -ne $Version) {
        Stop-Critical 3 ("the pnpm tarball declares version $($manifest.version), expected $Version")
    }
    Write-Ok ("pnpm package: {0} files, {1} MB" -f (Measure-DirFiles $package), (Format-Mb (Measure-DirBytes $package)))
    return $package
}

# pnpm refuses to start on Node older than 22.13; failing here beats shipping an
# image whose package manager answers with an error on the phone.
function Assert-PnpmNodeVersion([string]$NodeVersion) {
    $parts = $NodeVersion.Split(".")
    if ($parts.Length -lt 2) { return }
    $major = [int]$parts[0]
    $minor = [int]$parts[1]
    if ($major -lt $script:PnpmMinNodeMajor -or ($major -eq $script:PnpmMinNodeMajor -and $minor -lt $script:PnpmMinNodeMinor)) {
        Stop-Critical 1 ("pnpm $($script:PnpmVersion) needs Node >= $($script:PnpmMinNodeMajor).$($script:PnpmMinNodeMinor), the bundle pins Node $NodeVersion")
    }
}

# ---------------------------------------------------------------- image tree

function Build-ExtraImage([string]$NodeVersion, [string]$DshVersion, $NodeFiles, [string]$PnpmPackage, [string]$PnpmVersion) {
    Write-Step "prepare image tree"
    $sourceNodeModules = Join-Path $script:DshTree "node_modules"
    $stampPath = Join-Path $script:Cache "image-stamp.json"
    $stamp = [ordered]@{
        nodeVersion = $NodeVersion
        dshVersion  = $DshVersion
        nodeBytes   = [long](Get-Item -LiteralPath $NodeFiles.Node).Length
        modulesFlat = (Format-Mb (Measure-DirBytes $sourceNodeModules))
        modulesFiles = (Measure-DirFiles $sourceNodeModules)
        resolvText  = $script:ResolvPlaceholder
        pnpmVersion = $PnpmVersion
        pnpmFiles   = (Measure-DirFiles $PnpmPackage)
    }
    if (Test-Path -LiteralPath $stampPath) {
        try {
            $previous = ConvertFrom-Json (Read-TextFileUtf8 $stampPath)
            $same = ($previous.nodeVersion -eq $stamp.nodeVersion) -and
                    ($previous.dshVersion -eq $stamp.dshVersion) -and
                    ([long]$previous.nodeBytes -eq $stamp.nodeBytes) -and
                    ($previous.modulesFlat -eq $stamp.modulesFlat) -and
                    ([int]$previous.modulesFiles -eq [int]$stamp.modulesFiles) -and
                    ([string]$previous.resolvText -eq [string]$stamp.resolvText) -and
                    ([string]$previous.pnpmVersion -eq [string]$stamp.pnpmVersion) -and
                    ([int]$previous.pnpmFiles -eq [int]$stamp.pnpmFiles)
            $targetModules = Join-Path $script:Image "opt\dsh\node_modules"
            $targetPnpm = Join-Path $script:Image "opt\pnpm\bin\pnpm.mjs"
            if ($same -and (Test-Path -LiteralPath $targetModules) -and (Test-Path -LiteralPath $targetPnpm) -and ((Measure-DirFiles $targetModules) -eq [int]$stamp.modulesFiles)) {
                Write-Ok "image tree is up to date (stamp matches)"
                return
            }
        } catch {
            Write-Warn "image stamp is unreadable; rebuilding the image tree"
        }
    }

    if (Test-Path -LiteralPath $script:Image) { Remove-Item -LiteralPath $script:Image -Recurse -Force }
    $paths = @(
        "usr\local\node\bin",
        "usr\local\bin",
        "opt\dsh",
        "opt\pnpm",
        "etc",
        "home\harness",
        "tmp",
        "dev",
        "proc",
        "sys",
        "root"
    )
    foreach ($relative in $paths) {
        $full = Join-Path $script:Image $relative
        New-Item -ItemType Directory -Force -Path $full | Out-Null
    }

    $nodeTarget = Join-Path $script:Image "usr\local\node\bin\node"
    Copy-Item -LiteralPath $NodeFiles.Node -Destination $nodeTarget -Force
    if (-not [string]::IsNullOrWhiteSpace($NodeFiles.License)) {
        Copy-Item -LiteralPath $NodeFiles.License -Destination (Join-Path $script:Image "usr\local\node\LICENSE") -Force
    }
    Write-Info ("node {0}: {1} MB" -f $NodeVersion, (Format-Mb (Get-Item -LiteralPath $nodeTarget).Length))

    # pnpm: the package tree plus the shim that makes it runnable on the PATH the
    # guest launches with ("/usr/local/bin:/usr/bin:/bin"). The shim is a script,
    # not a symlink, because the target is inside /opt and the shebang cannot
    # carry arguments.
    $pnpmTarget = Join-Path $script:Image "opt\pnpm"
    New-Item -ItemType Directory -Force -Path $pnpmTarget | Out-Null
    $pnpmCopy = Invoke-Process -FilePath (Join-Path $env:SystemRoot "System32\robocopy.exe") `
        -Arguments @($PnpmPackage, $pnpmTarget, "/E", "/NFL", "/NDL", "/NJH", "/NJS", "/R:1", "/W:1", "/MT:8", "/XF", "CHANGELOG.md", "README.md") `
        -TimeoutSec 600
    if ($pnpmCopy.Code -ge 8) {
        Stop-Critical 1 ("robocopy failed to stage pnpm (code {0}): {1}" -f $pnpmCopy.Code, (($pnpmCopy.Out + " " + $pnpmCopy.Error) -split "\r?\n" | Select-Object -First 3) -join " | ")
    }
    if (-not (Test-Path -LiteralPath (Join-Path $pnpmTarget "bin\pnpm.mjs"))) {
        Stop-Critical 1 "staged pnpm tree has no bin/pnpm.mjs"
    }
    Write-Info ("pnpm {0}: {1} files, {2} MB" -f $PnpmVersion, (Measure-DirFiles $pnpmTarget), (Format-Mb (Measure-DirBytes $pnpmTarget)))

    $pnpmShim = @'
#!/bin/sh
# Harness Mobile - pnpm runs on the Node binary inside this image.
# Written by scripts/build-bundle.ps1; the guest PATH finds this shim first.
exec /usr/local/node/bin/node /opt/pnpm/bin/pnpm.mjs "$@"
'@
    $pnpxShim = @'
#!/bin/sh
# Harness Mobile - pnpx runs on the Node binary inside this image.
exec /usr/local/node/bin/node /opt/pnpm/bin/pnpx.mjs "$@"
'@
    $shimDir = Join-Path $script:Image "usr\local\bin"
    New-Item -ItemType Directory -Force -Path $shimDir | Out-Null
    [System.IO.File]::WriteAllText((Join-Path $shimDir "pnpm"), $pnpmShim.Replace("`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))
    [System.IO.File]::WriteAllText((Join-Path $shimDir "pnpx"), $pnpxShim.Replace("`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))
    Write-Info "wrote usr/local/bin/pnpm and usr/local/bin/pnpx shims"

    $resolv = Join-Path $script:Image "etc\resolv.conf"
    [System.IO.File]::WriteAllText($resolv, $script:ResolvPlaceholder, (New-Object System.Text.UTF8Encoding($false)))
    Write-Info "wrote etc/resolv.conf placeholder (Bootstrap.kt replaces it with the device DNS)"

    $sourceNodeModules = Join-Path $script:DshTree "node_modules"
    $targetNodeModules = Join-Path $script:Image "opt\dsh\node_modules"
    New-Item -ItemType Directory -Force -Path (Join-Path $script:Image "opt\dsh") | Out-Null
    Write-Info "copying the pruned dsh tree (about $($script:pruneAfterMb) MB)"
    $copy = Invoke-Process -FilePath (Join-Path $env:SystemRoot "System32\robocopy.exe") `
        -Arguments @($sourceNodeModules, $targetNodeModules, "/E", "/NFL", "/NDL", "/NJH", "/NJS", "/R:1", "/W:1", "/MT:8") `
        -TimeoutSec 1800
    if ($copy.Code -ge 8) {
        Stop-Critical 1 ("robocopy failed with code {0}: {1}" -f $copy.Code, (($copy.Out + " " + $copy.Error) -split "\r?\n" | Select-Object -First 3) -join " | ")
    }
    $copied = Measure-DirFiles $targetNodeModules
    Write-Ok ("image node_modules: {0} files, {1} MB" -f $copied, (Format-Mb (Measure-DirBytes $targetNodeModules)))
    if ($copied -ne (Measure-DirFiles $sourceNodeModules)) {
        Write-Warn "file count differs between the cache tree and the image tree"
    }
    $stampJson = ConvertTo-Json -InputObject $stamp -Depth 4 -Compress
    [System.IO.File]::WriteAllText($stampPath, $stampJson, (New-Object System.Text.UTF8Encoding($false)))
}

# ---------------------------------------------------------------- reproducibility

function Get-DeterministicEpoch {
    # SOURCE_DATE_EPOCH wins so a release build can pin the timestamp it wants;
    # otherwise the constant below. Both are seconds since the Unix epoch. The
    # value is resolved once per run so the warning above is printed only once.
    if ($null -ne $script:DeterministicEpochCache) { return [long]$script:DeterministicEpochCache }
    $value = [long]$script:DeterministicEpochFallback
    $raw = $env:SOURCE_DATE_EPOCH
    if (-not [string]::IsNullOrWhiteSpace($raw)) {
        $parsed = [long]0
        if ([long]::TryParse($raw.Trim(), [ref]$parsed) -and $parsed -ge 0) {
            $value = $parsed
        } else {
            Write-Warn ("SOURCE_DATE_EPOCH='{0}' is not a non-negative integer; using the built-in {1}" -f $raw, $script:DeterministicEpochFallback)
        }
    }
    $script:DeterministicEpochCache = $value
    return $value
}

function Get-DeterministicMtimeArgument {
    # bsdtar reads "@<epoch>" as an absolute UTC value; a date string such as
    # "2025-01-01 00:00:00" is parsed in the local time zone and would make the
    # archive depend on the build machine's TZ setting.
    return ("@" + (Get-DeterministicEpoch).ToString([System.Globalization.CultureInfo]::InvariantCulture))
}

function Set-GzipHeaderDeterministic([string]$Path) {
    # The 10-byte gzip header is not covered by the CRC32, so the volatile fields
    # can be pinned in place: mtime = 0 (no build timestamp) and fixed XFL/OS
    # bytes. Without this the asset depends on the runtime that compressed it.
    $stream = New-Object System.IO.FileStream($Path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::Read)
    try {
        $header = New-Object byte[] 10
        if ($stream.Read($header, 0, 10) -lt 10) { Stop-Critical 1 ("compressed file is too short to hold a gzip header: " + $Path) }
        if ($header[0] -ne 0x1F -or $header[1] -ne 0x8B -or $header[2] -ne 0x08) {
            Stop-Critical 1 ("not a gzip stream: " + $Path)
        }
        if ($header[3] -ne 0) {
            # FEXTRA/FNAME/FCOMMENT/FHCRC move the deflate payload; .NET never sets
            # them, so refuse to patch a header whose layout we did not measure.
            Stop-Critical 1 ("gzip flags 0x{0:X2} are unsupported for reproducibility: {1}" -f $header[3], $Path)
        }
        $patched = $false
        for ($i = 4; $i -le 7; $i++) { if ($header[$i] -ne 0) { $header[$i] = 0; $patched = $true } }
        if ($header[8] -ne $script:GzipExtraFlags) { $header[8] = $script:GzipExtraFlags; $patched = $true }
        if ($header[9] -ne $script:GzipOperatingSystem) { $header[9] = $script:GzipOperatingSystem; $patched = $true }
        if (-not $patched) { return }
        [void]$stream.Seek(0, [System.IO.SeekOrigin]::Begin)
        $stream.Write($header, 0, 10)
        $stream.Flush()
    } finally {
        $stream.Dispose()
    }
}

function Format-PaxRecord([string]$Key, [string]$Value) {
    # pax records are "<length> <key>=<value>\n" and the length counts its own
    # digits; it must be a BYTE count, because a value such as a Cyrillic path
    # takes two bytes per character.
    $body = $Key + "=" + $Value + "`n"
    $bodyLength = [System.Text.Encoding]::UTF8.GetByteCount($body)
    $length = $bodyLength + 2
    for ($attempt = 0; $attempt -lt 8; $attempt++) {
        $prefix = ([string]$length) + " "
        $totals = $prefix.Length + $bodyLength
        if ($totals -eq $length) { return ($prefix + $body) }
        $length = $totals
    }
    Stop-Critical 1 ("cannot encode a pax record for key '{0}'" -f $Key)
}

function New-CopyPiece([long]$Start, [long]$Length) {
    return [pscustomobject]@{ Data = $null; Start = $Start; Length = $Length }
}

function New-DataPiece([byte[]]$Data) {
    return [pscustomobject]@{ Data = $Data; Start = [long]0; Length = [long]$Data.Length }
}

function Rebuild-PaxEntry([byte[]]$Header, [byte[]]$Data) {
    # libarchive writes pax `atime=`/`ctime=` records with sub-second precision for
    # every entry it adds. Their *values* change between runs (reading the tree is
    # enough to update them) and so does the number of digits, i.e. the record
    # length and with it the whole archive layout. The records are dropped and the
    # payload is re-encoded, so only path/linkpath/size/... survive.
    # The payload is parsed as bytes on purpose: record lengths are byte counts.
    # Returns the pieces of the rebuilt 'x'/'g' entry (empty when nothing is left).
    $kept = New-Object System.Collections.ArrayList
    $paxPath = ""
    $offset = 0
    while ($offset -lt $Data.Length) {
        $space = -1
        for ($i = $offset; $i -lt $Data.Length; $i++) {
            if ($Data[$i] -eq 32) { $space = $i; break }
            if ($Data[$i] -lt 48 -or $Data[$i] -gt 57) { break }
        }
        if ($space -lt 0) { break }
        $length = 0
        if (-not [int]::TryParse([System.Text.Encoding]::ASCII.GetString($Data, $offset, $space - $offset), [ref]$length)) { break }
        if ($length -le 0 -or ($offset + $length) -gt $Data.Length) { break }
        $equals = -1
        for ($i = $space + 1; $i -lt ($offset + $length); $i++) {
            if ($Data[$i] -eq 61) { $equals = $i; break }
        }
        if ($equals -lt 0) { break }
        $key = [System.Text.Encoding]::ASCII.GetString($Data, $space + 1, $equals - $space - 1)
        $value = [System.Text.Encoding]::UTF8.GetString($Data, $equals + 1, ($offset + $length) - $equals - 1).TrimEnd([char]10)
        if ($key -ne "atime" -and $key -ne "ctime" -and $key -ne "mtime" -and $key -ne "SCHILY.atime" -and $key -ne "SCHILY.ctime") {
            [void]$kept.Add([pscustomobject]@{ Key = $key; Value = $value })
            if ($key -eq "path") { $paxPath = $value }
        }
        $offset += $length
    }
    if ($kept.Count -eq 0) {
        return [pscustomobject]@{ Path = $paxPath; Pieces = @() }
    }
    $builder = New-Object System.Text.StringBuilder
    foreach ($record in $kept) { [void]$builder.Append((Format-PaxRecord $record.Key $record.Value)) }
    $payload = [System.Text.Encoding]::UTF8.GetBytes($builder.ToString())

    $newHeader = [byte[]]$Header.Clone()
    $sizeText = [Convert]::ToString($payload.Length, 8).PadLeft(11, [char]48)
    for ($i = 0; $i -lt 12; $i++) { $newHeader[124 + $i] = 0 }
    [Array]::Copy([System.Text.Encoding]::ASCII.GetBytes($sizeText), 0, $newHeader, 124, 11)
    for ($i = 148; $i -lt 156; $i++) { $newHeader[$i] = 32 }
    $checksum = [long]0
    for ($i = 0; $i -lt 512; $i++) { $checksum += [long]$newHeader[$i] }
    $checksumText = [Convert]::ToString($checksum, 8).PadLeft(6, [char]48)
    [Array]::Copy([System.Text.Encoding]::ASCII.GetBytes($checksumText), 0, $newHeader, 148, 6)
    $newHeader[154] = 0
    $newHeader[155] = 32

    $padded = ([long][Math]::Ceiling([double]$payload.Length / 512.0)) * 512
    $body = New-Object byte[] ([int]$padded)
    [Array]::Copy($payload, 0, $body, 0, $payload.Length)
    return [pscustomobject]@{ Path = $paxPath; Pieces = @((New-DataPiece $newHeader), (New-DataPiece $body)) }
}

function Rewrite-TarDeterministic([string]$Path) {
    # Single rewrite pass that makes the archive independent of the machine it was
    # packed on:
    #   * pax atime/ctime/mtime records are dropped (see Rebuild-PaxEntry)
    #   * entries are written sorted by their effective path, ordinal (libarchive
    #     walks the tree in filesystem order, which is not stable)
    #   * the archive ends with exactly two zero blocks
    # Extended headers stay glued to the entry they describe; global pax headers
    # stay at the front because they apply to everything that follows them.
    $end = Get-TarEntriesEnd $Path
    $source = [System.IO.File]::OpenRead($Path)
    $entries = New-Object 'System.Collections.Generic.List[object]'
    $globals = New-Object System.Collections.ArrayList
    try {
        $position = [long]0
        $pending = New-Object System.Collections.ArrayList
        $pendingName = ""
        while ($position -lt $end) {
            $header = Read-BytesAt $source $position 512
            if ($header.Length -lt 512) { break }
            if (Test-TarZeroBlock $header) { break }
            $size = Get-TarNumeric $header 124 12
            if ($size -lt 0) { Stop-Critical 1 ("corrupt tar header in {0} at {1}" -f $Path, $position) }
            $length = 512 + ([long][Math]::Ceiling([double]$size / 512.0) * 512)
            $typeFlag = $header[156]
            if ($typeFlag -eq 120 -or $typeFlag -eq 103) {
                # pax extended header ('x') or global ('g')
                $data = $null
                $paxPath = ""
                $volatile = $false
                if ($size -gt 0 -and $size -lt 1048576) {
                    $data = Read-BytesAt $source ($position + 512) ([int]$size)
                    $text = [System.Text.Encoding]::UTF8.GetString($data)
                    $volatile = $text.Contains("atime=") -or $text.Contains("ctime=")
                    if (-not $volatile) { $paxPath = Get-PaxPathValue $data }
                }
                if (-not $volatile) {
                    [void]$pending.Add((New-CopyPiece $position $length))
                    if (-not [string]::IsNullOrWhiteSpace($paxPath)) { $pendingName = $paxPath }
                } else {
                    $rebuilt = Rebuild-PaxEntry $header $data
                    foreach ($piece in $rebuilt.Pieces) { [void]$pending.Add($piece) }
                    if (-not [string]::IsNullOrWhiteSpace($rebuilt.Path)) { $pendingName = $rebuilt.Path }
                }
                if ($typeFlag -eq 103) {
                    foreach ($piece in $pending) { [void]$globals.Add($piece) }
                    $pending = New-Object System.Collections.ArrayList
                }
                $position += $length
                continue
            }
            if ($typeFlag -eq 76 -or $typeFlag -eq 75) {
                # GNU long name ('L') / long link ('K'): deterministic payload
                if ($typeFlag -eq 76 -and $size -gt 0 -and $size -lt 1048576) {
                    $data = Read-BytesAt $source ($position + 512) ([int]$size)
                    $pendingName = [System.Text.Encoding]::UTF8.GetString($data).TrimEnd([char]0)
                }
                [void]$pending.Add((New-CopyPiece $position $length))
                $position += $length
                continue
            }
            $name = $pendingName
            if ([string]::IsNullOrWhiteSpace($name)) { $name = Get-TarFieldString $header 0 100 }
            [void]$pending.Add((New-CopyPiece $position $length))
            [void]$entries.Add([pscustomobject]@{ Name = $name; Start = $position; Pieces = $pending })
            $pending = New-Object System.Collections.ArrayList
            $pendingName = ""
            $position += $length
        }
    } finally {
        $source.Dispose()
    }
    if ($entries.Count -eq 0) { Stop-Critical 1 ("tar archive has no entries: " + $Path) }
    $entries.Sort([System.Comparison[object]]{
        param($left, $right)
        $byName = [string]::CompareOrdinal([string]$left.Name, [string]$right.Name)
        if ($byName -ne 0) { return $byName }
        # Duplicate names never happen in a real tree; the offset keeps the order
        # total anyway, because List.Sort is not stable.
        return ([long]$left.Start).CompareTo([long]$right.Start)
    })

    $temp = $Path + ".deterministic"
    if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp -Force }
    $input = [System.IO.File]::OpenRead($Path)
    $output = [System.IO.File]::Create($temp)
    try {
        $buffer = New-Object byte[] (4MB)
        # global pax headers first, then the sorted entries (PowerShell 5.1 refuses
        # to concatenate two generic lists with "+")
        $ordered = New-Object System.Collections.ArrayList
        foreach ($piece in $globals) { [void]$ordered.Add($piece) }
        foreach ($entry in $entries) {
            foreach ($piece in $entry.Pieces) { [void]$ordered.Add($piece) }
        }
        foreach ($piece in $ordered) {
            if ($null -ne $piece.Data) {
                if ($piece.Length -gt 0) { $output.Write($piece.Data, 0, [int]$piece.Length) }
                continue
            }
            [void]$input.Seek([long]$piece.Start, [System.IO.SeekOrigin]::Begin)
            $remaining = [long]$piece.Length
            while ($remaining -gt 0) {
                $want = [int][Math]::Min([long]$buffer.Length, $remaining)
                $read = $input.Read($buffer, 0, $want)
                if ($read -le 0) { Stop-Critical 1 ("unexpected end of the tar while reordering: " + $Path) }
                $output.Write($buffer, 0, $read)
                $remaining -= $read
            }
        }
        $zeros = New-Object byte[] 1024
        $output.Write($zeros, 0, 1024)
    } finally {
        $input.Dispose()
        $output.Dispose()
    }
    Remove-Item -LiteralPath $Path -Force
    Move-Item -LiteralPath $temp -Destination $Path -Force
    Write-Info ("wrote {0} tar entries in path order" -f $entries.Count)
}

# ---------------------------------------------------------------- tar plumbing

function Get-TarFieldString([byte[]]$Header, [int]$Offset, [int]$Length) {
    $end = $Offset
    $limit = $Offset + $Length
    while ($end -lt $limit -and $Header[$end] -ne 0) { $end++ }
    return [System.Text.Encoding]::ASCII.GetString($Header, $Offset, $end - $Offset)
}

function Get-TarNumeric([byte[]]$Header, [int]$Offset, [int]$Length) {
    $first = $Header[$Offset]
    if (($first -band 0x80) -ne 0) {
        # GNU base-256
        $value = [long]($first -band 0x7F)
        for ($i = 1; $i -lt $Length; $i++) {
            $value = ($value * 256) + [long]$Header[$Offset + $i]
        }
        return $value
    }
    $value = [long]0
    $digits = 0
    for ($i = 0; $i -lt $Length; $i++) {
        $byte = $Header[$Offset + $i]
        if ($byte -eq 0 -or $byte -eq 32) {
            if ($digits -gt 0) { break }
            continue
        }
        if ($byte -lt 48 -or $byte -gt 55) { return [long](-1) }
        $value = ($value * 8) + [long]($byte - 48)
        $digits++
    }
    return $value
}

function Test-TarZeroBlock([byte[]]$Header) {
    foreach ($byte in $Header) {
        if ($byte -ne 0) { return $false }
    }
    return $true
}

function Get-TarEntriesEnd([string]$Path) {
    $fs = [System.IO.File]::OpenRead($Path)
    try {
        $length = $fs.Length
        $position = [long]0
        $header = New-Object byte[] 512
        while ($true) {
            if (($position + 512) -gt $length) { return $position }
            [void]$fs.Seek($position, [System.IO.SeekOrigin]::Begin)
            $read = $fs.Read($header, 0, 512)
            if ($read -lt 512) { return $position }
            if (Test-TarZeroBlock $header) { return $position }
            $size = Get-TarNumeric $header 124 12
            if ($size -lt 0) { return $position }
            $blocks = [long][Math]::Ceiling([double]$size / 512.0)
            $position += 512 + ($blocks * 512)
        }
    } finally {
        $fs.Dispose()
    }
}

function Get-PaxPathValue([byte[]]$Data) {
    $text = [System.Text.Encoding]::UTF8.GetString($Data)
    $position = 0
    while ($position -lt $text.Length) {
        $space = $text.IndexOf([char]' ', $position)
        if ($space -lt 0) { break }
        $lengthText = $text.Substring($position, $space - $position)
        $recordLength = 0
        if (-not [int]::TryParse($lengthText, [ref]$recordLength)) { break }
        if ($recordLength -le 0 -or ($position + $recordLength) -gt $text.Length) { break }
        $payloadStart = $space + 1
        $payloadLength = $recordLength - ($payloadStart - $position) - 1
        if ($payloadLength -lt 0) { break }
        $record = $text.Substring($payloadStart, $payloadLength)
        if ($record.StartsWith("path=")) { return $record.Substring(5) }
        $position += $recordLength
    }
    return ""
}

function Get-AddedEntryMode([string]$Name, [byte]$TypeFlag) {
    $normalized = $Name
    if ($normalized.StartsWith("./")) { $normalized = $normalized.Substring(2) }
    $normalized = $normalized.TrimStart([char]'/')
    $lower = $normalized.ToLowerInvariant()
    if ($lower -eq "tmp" -or $lower -eq "tmp/" -or $lower.StartsWith("tmp/")) { return "0000777" }
    if ($TypeFlag -eq 53) { return "0000755" }
    if ($lower -eq "etc/resolv.conf") { return "0000644" }
    if ($lower.StartsWith("bin/")) { return "0000755" }
    if ($lower.StartsWith("usr/local/") -or $lower.StartsWith("opt/dsh/") -or $lower.StartsWith("opt/pnpm/")) { return "0000755" }
    return "0000644"
}

function Set-TarAddedModes([string]$Path, [long]$AddedStart, [byte]$DefaultDirMode) {
    $stream = New-Object System.IO.FileStream($Path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::Read)
    try {
        $length = $stream.Length
        $position = [long]0
        $header = New-Object byte[] 512
        $paxPath = ""
        $longName = ""
        $patched = 0
        $zeroOwner = [System.Text.Encoding]::ASCII.GetBytes("0000000")
        $rootOwner = [System.Text.Encoding]::ASCII.GetBytes("root")
        $epochOctal = [Convert]::ToString((Get-DeterministicEpoch), 8)
        if ($epochOctal.Length -gt 11) { Stop-Critical 1 ("the deterministic epoch does not fit into a tar mtime field: " + $epochOctal) }
        $mtimeField = New-Object byte[] 12
        [Array]::Copy([System.Text.Encoding]::ASCII.GetBytes($epochOctal), 0, $mtimeField, 0, $epochOctal.Length)
        while ($true) {
            if (($position + 512) -gt $length) { break }
            $header = Read-BytesAt $stream $position 512
            if ($header.Length -lt 512) { break }
            if (Test-TarZeroBlock $header) { break }
            $size = Get-TarNumeric $header 124 12
            if ($size -lt 0) { break }
            $blocks = [long][Math]::Ceiling([double]$size / 512.0)
            $typeFlag = $header[156]
            $name = Get-TarFieldString $header 0 100

            if ($typeFlag -eq 120 -or $typeFlag -eq 103) {
                # pax extended header ('x') or global ('g')
                if ($size -gt 0 -and $size -lt 1048576) {
                    $data = Read-BytesAt $stream ($position + 512) ([int]$size)
                    if ($typeFlag -eq 120) {
                        $pax = Get-PaxPathValue $data
                        if (-not [string]::IsNullOrWhiteSpace($pax)) { $paxPath = $pax }
                    }
                }
                $position += 512 + ($blocks * 512)
                continue
            }
            if ($typeFlag -eq 76 -or $typeFlag -eq 75) {
                # GNU long name ('L') / long link ('K')
                if ($size -gt 0 -and $size -lt 1048576) {
                    $data = Read-BytesAt $stream ($position + 512) ([int]$size)
                    if ($typeFlag -eq 76) {
                        $longName = [System.Text.Encoding]::UTF8.GetString($data).TrimEnd([char]0)
                    }
                }
                $position += 512 + ($blocks * 512)
                continue
            }

            $effective = $name
            if (-not [string]::IsNullOrWhiteSpace($paxPath)) { $effective = $paxPath }
            elseif (-not [string]::IsNullOrWhiteSpace($longName)) { $effective = $longName }

            if ($position -ge $AddedStart) {
                $mode = Get-AddedEntryMode $effective $typeFlag
                if ($DefaultDirMode -eq 53 -and $typeFlag -eq 53 -and $mode -eq "0000644") { $mode = "0000755" }
                $modeBytes = [System.Text.Encoding]::ASCII.GetBytes($mode)
                $modeField = New-Object byte[] 8
                [Array]::Copy($modeBytes, 0, $modeField, 0, [Math]::Min(7, $modeBytes.Length))
                [Array]::Copy($modeField, 0, $header, 100, 8)
                # normalize ownership to root:root, like the upstream rootfs
                [Array]::Copy($zeroOwner, 0, $header, 108, $zeroOwner.Length)
                $header[108 + $zeroOwner.Length] = 0
                [Array]::Copy($zeroOwner, 0, $header, 116, $zeroOwner.Length)
                $header[116 + $zeroOwner.Length] = 0
                for ($i = 0; $i -lt 32; $i++) {
                    $header[265 + $i] = 0
                    $header[297 + $i] = 0
                }
                [Array]::Copy($rootOwner, 0, $header, 265, $rootOwner.Length)
                [Array]::Copy($rootOwner, 0, $header, 297, $rootOwner.Length)
                # fixed mtime (--mtime already wrote this value; repeated here so an
                # archive made by a different bsdtar cannot leak the build time) and
                # no device numbers for the tree we add
                [Array]::Copy($mtimeField, 0, $header, 136, 12)
                for ($i = 0; $i -lt 8; $i++) {
                    $header[329 + $i] = 0
                    $header[337 + $i] = 0
                }
                # a patched header needs a fresh checksum, otherwise every tar
                # reader rejects the whole archive
                $checksum = [long]0
                for ($i = 0; $i -lt 512; $i++) {
                    if ($i -ge 148 -and $i -lt 156) { $checksum += 32 } else { $checksum += [long]$header[$i] }
                }
                $checksumText = [Convert]::ToString($checksum, 8).PadLeft(6, [char]'0')
                $checksumField = New-Object byte[] 8
                [Array]::Copy([System.Text.Encoding]::ASCII.GetBytes($checksumText), 0, $checksumField, 0, 6)
                $checksumField[6] = 0
                $checksumField[7] = 32
                [Array]::Copy($checksumField, 0, $header, 148, 8)
                [void]$stream.Seek($position, [System.IO.SeekOrigin]::Begin)
                $stream.Write($header, 0, 512)
                $patched++
            }

            $paxPath = ""
            $longName = ""
            $position += 512 + ($blocks * 512)
        }
        Write-Info ("patched modes/ownership on {0} appended entries" -f $patched)
    } finally {
        $stream.Dispose()
    }
}

function Test-TarEntryPrefix([string]$TarPath, [string]$Pattern) {
    $run = Invoke-Process -FilePath $script:Tar -Arguments @("-tf", $TarPath) -TimeoutSec 300
    if ($run.Code -ne 0) { return $false }
    foreach ($line in ($run.Out -split "\r?\n")) {
        if ($line -match $Pattern) { return $true }
    }
    return $false
}

function Get-TarListing([string]$TarPath) {
    return (Invoke-Process -FilePath $script:Tar -Arguments @("-tvf", $TarPath) -TimeoutSec 300)
}

# ---------------------------------------------------------------- compression

function Compress-GzipFile([string]$InputPath, [string]$OutputPath) {
    Add-Type -AssemblyName System.IO.Compression | Out-Null
    if (Test-Path -LiteralPath $OutputPath) { Remove-Item -LiteralPath $OutputPath -Force }
    $input = [System.IO.File]::OpenRead($InputPath)
    $output = [System.IO.File]::Create($OutputPath)
    try {
        $gzip = New-Object System.IO.Compression.GZipStream($output, [System.IO.Compression.CompressionLevel]::Optimal, $true)
        try {
            $buffer = New-Object byte[] (4MB)
            $total = [long]0
            $lastReport = [long]0
            $inputLength = $input.Length
            while (($read = $input.Read($buffer, 0, $buffer.Length)) -gt 0) {
                $gzip.Write($buffer, 0, $read)
                $total += $read
                if (($total - $lastReport) -ge 64MB) {
                    $lastReport = $total
                    Write-Info ("compressed {0} MB of {1} MB" -f [math]::Round($total / 1MB), [math]::Round($inputLength / 1MB))
                }
            }
        } finally {
            $gzip.Dispose()
        }
    } finally {
        $input.Dispose()
        $output.Dispose()
    }
    Set-GzipHeaderDeterministic $OutputPath
}

# ---------------------------------------------------------------- assets

function New-TarFromDirectory([string]$Directory, [string]$TarPath) {
    if (-not (Test-Path -LiteralPath $Directory -PathType Container)) {
        Stop-Critical 1 ("cannot pack a directory that does not exist: " + $Directory)
    }
    if (Test-Path -LiteralPath $TarPath) { Remove-Item -LiteralPath $TarPath -Force }
    # --format pax is explicit so a change of the bsdtar default cannot silently
    # change the asset; --mtime pins the mtime inside the archive and, because the
    # value is a whole second, stops libarchive from emitting pax mtime records.
    # "@<epoch>" is absolute UTC; a date string would be read in local time.
    $run = Invoke-Process -FilePath $script:Tar -Arguments @(
        "-cf", $TarPath, "-C", $Directory, "--format", "pax", "--mtime", (Get-DeterministicMtimeArgument), "."
    ) -TimeoutSec 1800
    if ($run.Code -ne 0) {
        Stop-Critical 1 ("tar -cf failed for {0}: {1}" -f $Directory, $run.Error)
    }
    # libarchive also writes pax atime/ctime records with sub-second precision and
    # walks the tree in filesystem order; both are normalised away here so the same
    # directory always produces the same bytes.
    Rewrite-TarDeterministic $TarPath
    if (Test-Path -LiteralPath ($TarPath + ".deterministic")) { Remove-Item -LiteralPath ($TarPath + ".deterministic") -Force }
}

function Merge-TarStreams([string]$BaseTar, [string]$ExtraTar, [string]$OutputTar) {
    if (Test-Path -LiteralPath $OutputTar) { Remove-Item -LiteralPath $OutputTar -Force }
    $baseEnd = Get-TarEntriesEnd $BaseTar
    $extraEnd = Get-TarEntriesEnd $ExtraTar
    Write-Info ("base entries end at {0} bytes, extra entries end at {1} bytes" -f $baseEnd, $extraEnd)
    $output = [System.IO.File]::Create($OutputTar)
    try {
        Copy-FileRange $BaseTar 0 $baseEnd $output
        $extraStart = $baseEnd
        Copy-FileRange $ExtraTar 0 $extraEnd $output
        $zeros = New-Object byte[] 1024
        $output.Write($zeros, 0, 1024)
    } finally {
        $output.Dispose()
    }
    return $baseEnd
}

function Copy-FileRange([string]$SourcePath, [long]$Start, [long]$Length, $DestStream) {
    $source = [System.IO.File]::OpenRead($SourcePath)
    try {
        [void]$source.Seek($Start, [System.IO.SeekOrigin]::Begin)
        $buffer = New-Object byte[] (4MB)
        $remaining = $Length
        while ($remaining -gt 0) {
            $want = [int][Math]::Min([long]$buffer.Length, $remaining)
            $read = $source.Read($buffer, 0, $want)
            if ($read -le 0) { break }
            $DestStream.Write($buffer, 0, $read)
            $remaining -= $read
        }
    } finally {
        $source.Dispose()
    }
}

function Build-ProotAsset([string]$ProotTree) {
    Write-Step "proot asset"

    $rawTar = Join-Path $script:Cache "proot-aarch64.tar"
    New-TarFromDirectory $ProotTree $rawTar
    Set-TarAddedModes $rawTar 0 0
    $check = Invoke-Process -FilePath $script:Tar -Arguments @("-tf", $rawTar) -TimeoutSec 120
    if ($check.Code -ne 0) {
        Stop-Critical 1 ("the proot tar became unreadable after mode patching: " + $check.Error)
    }

    $asset = Join-Path $script:OutDir $script:ProotAsset
    $part = $asset + ".part"
    Compress-GzipFile $rawTar $part
    Remove-Item -LiteralPath $rawTar -Force -ErrorAction SilentlyContinue
    if (Test-Path -LiteralPath $asset) { Remove-Item -LiteralPath $asset -Force }
    Move-Item -LiteralPath $part -Destination $asset -Force

    foreach ($entry in @("bin/proot", "lib/libtalloc.so.2", "lib/libandroid-shmem.so")) {
        if (-not (Test-TarEntryPrefix $asset ("(?m)^(\./)?" + [regex]::Escape($entry) + "$"))) {
            Stop-Critical 1 ("proot asset is missing entry " + $entry)
        }
    }
    $listing = Get-TarListing $asset
    $prootMode = ""
    foreach ($line in ($listing.Out -split "\r?\n")) {
        if ($line -match "proot|libtalloc|libandroid-shmem") { Write-Info $line }
        if ($line -match "\s(\./)?bin/proot$") { $prootMode = $line }
    }
    if ($prootMode -notmatch "^-rwx") { Stop-Critical 1 "bin/proot is not executable inside the proot asset" }
    $bytes = (Get-Item -LiteralPath $asset).Length
    $sha = Get-Sha256 $asset
    Write-Ok ("proot asset: {0} MB, sha256 {1}" -f (Format-Mb $bytes), $sha)
    return [pscustomobject]@{ File = $script:ProotAsset; Bytes = $bytes; Sha256 = $sha; Path = $asset }
}

function Build-RootfsAsset([string]$DebianLayer, [string]$LayerSha, [string]$NodeVersion) {
    Write-Step "rootfs asset"

    $asset = Join-Path $script:OutDir $script:RootfsAsset
    $stampPath = Join-Path $script:Cache "rootfs-asset-stamp.json"
    $imageStampPath = Join-Path $script:Cache "image-stamp.json"
    $imageStampText = ""
    if (Test-Path -LiteralPath $imageStampPath) { $imageStampText = (Read-TextFileUtf8 $imageStampPath).Trim() }
    if ((Test-Path -LiteralPath $stampPath) -and (Test-Path -LiteralPath $asset)) {
        try {
            $previous = ConvertFrom-Json (Read-TextFileUtf8 $stampPath)
            $sameInputs = ([string]$previous.layerSha -eq $LayerSha) -and
                          ([int]$previous.packagingFormat -eq $script:PackagingFormat) -and
                          ([long]$previous.epoch -eq (Get-DeterministicEpoch)) -and
                          ([string]$previous.imageStamp -eq $imageStampText) -and
                          ([string]$previous.nodeVersion -eq $NodeVersion)
            $sameBytes = ((Get-Item -LiteralPath $asset).Length -eq [long]$previous.bytes)
            # The stamp has to carry the unpacked size as well: a cached asset without it
            # would leave manifest.json with "unpackedBytes": 0, and the app refuses that.
            $cachedUnpacked = [long]$previous.unpackedBytes
            if ($sameInputs -and $sameBytes -and $cachedUnpacked -gt 0 -and
                (Test-Sha256 $asset ([string]$previous.sha256))) {
                Write-Ok ("rootfs asset is up to date: {0} MB, sha256 {1}" -f (Format-Mb (Get-Item -LiteralPath $asset).Length), $previous.sha256)
                return [pscustomobject]@{
                    File          = $script:RootfsAsset
                    Bytes         = (Get-Item -LiteralPath $asset).Length
                    UnpackedBytes = $cachedUnpacked
                    Sha256        = [string]$previous.sha256
                    Path          = $asset
                }
            }
            Write-Info "rootfs inputs changed; rebuilding the asset"
        } catch {
            Write-Warn "rootfs asset stamp is unreadable; rebuilding the asset"
        }
    }

    Write-Info "decompressing the Debian layer (this preserves the upstream tar entries)"
    Add-Type -AssemblyName System.IO.Compression | Out-Null
    $debianTar = Join-Path $script:Cache "debian-layer.tar"
    if (Test-Path -LiteralPath $debianTar) { Remove-Item -LiteralPath $debianTar -Force }
    $input = [System.IO.File]::OpenRead($DebianLayer)
    $output = [System.IO.File]::Create($debianTar)
    try {
        $gzip = New-Object System.IO.Compression.GZipStream($input, [System.IO.Compression.CompressionMode]::Decompress)
        try {
            $buffer = New-Object byte[] (4MB)
            while (($read = $gzip.Read($buffer, 0, $buffer.Length)) -gt 0) {
                $output.Write($buffer, 0, $read)
            }
        } finally {
            $gzip.Dispose()
        }
    } finally {
        $input.Dispose()
        $output.Dispose()
    }
    Write-Info ("Debian tar: {0} MB" -f (Format-Mb (Get-Item -LiteralPath $debianTar).Length))
    $prefix = Get-BytesPrefix $debianTar 512
    $firstType = $prefix[156]
    if ($prefix[0] -eq 0 -and (Test-TarZeroBlock $prefix)) { Stop-Critical 3 "the Debian layer is not a tar archive" }
    Write-Info ("first tar entry typeflag: {0}" -f [char]$firstType)

    Write-Info "packing the extra image tree"
    $extraTar = Join-Path $script:Cache "image-extra.tar"
    New-TarFromDirectory $script:Image $extraTar
    Write-Info ("extra tar: {0} MB" -f (Format-Mb (Get-Item -LiteralPath $extraTar).Length))

    $mergedTar = Join-Path $script:Cache "image.tar"
    $extraStart = Merge-TarStreams $debianTar $extraTar $mergedTar
    Write-Info ("merged tar: {0} MB" -f (Format-Mb (Get-Item -LiteralPath $mergedTar).Length))
    Set-TarAddedModes $mergedTar $extraStart 0
    $check = Invoke-Process -FilePath $script:Tar -Arguments @("-tf", $mergedTar) -TimeoutSec 600
    if ($check.Code -ne 0) {
        Stop-Critical 1 ("the merged tar became unreadable after mode patching: " + $check.Error)
    }

    $asset = Join-Path $script:OutDir $script:RootfsAsset
    $part = $asset + ".part"
    Write-Info "compressing rootfs.tar.gz (a few minutes)"
    Compress-GzipFile $mergedTar $part
    if (Test-Path -LiteralPath $asset) { Remove-Item -LiteralPath $asset -Force }
    Move-Item -LiteralPath $part -Destination $asset -Force

    Write-Info "verifying the rootfs asset"
    $listing = Get-TarListing $asset
    if ($listing.Code -ne 0) {
        Stop-Critical 1 ("cannot list the rootfs asset: " + $listing.Error)
    }
    $lines = @($listing.Out -split "\r?\n")

    $nameRun = Invoke-Process -FilePath $script:Tar -Arguments @("-tf", $asset) -TimeoutSec 300
    if ($nameRun.Code -ne 0) {
        Stop-Critical 1 ("cannot list entry names in the rootfs asset: " + $nameRun.Error)
    }
    $entryNames = @($nameRun.Out -split "\r?\n" | Where-Object { $_.Length -gt 0 } | ForEach-Object {
            if ($_.StartsWith("./")) { $_.Substring(2) } else { $_ }
        })
    foreach ($entry in @("usr/local/node/bin/node", "opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js", "usr/bin/bash", "tmp/", "etc/resolv.conf", "usr/local/bin/pnpm", "opt/pnpm/bin/pnpm.mjs")) {
        if ($entryNames -notcontains $entry) { Stop-Critical 1 ("rootfs asset is missing entry " + $entry) }
    }
    $symlinks = New-Object System.Collections.ArrayList
    $nodeMode = ""
    foreach ($line in $lines) {
        if ($line -match "bin -> usr/bin" -and $symlinks.Count -lt 3) { [void]$symlinks.Add($line) }
        if ($line -match "usr/local/node/bin/node" -and [string]::IsNullOrEmpty($nodeMode)) { $nodeMode = $line }
        if ($line -match "\stmp/$" -and $line.StartsWith("d")) { Write-Info ("tmp entry: " + $line) }
        if ($line -match "\setc/resolv.conf$") { Write-Info ("resolv.conf entry: " + $line) }
    }
    foreach ($line in $symlinks) { Write-Info ("symlink kept: " + $line) }
    if (-not [string]::IsNullOrWhiteSpace($nodeMode)) { Write-Info ("node entry: " + $nodeMode) }
    if ($symlinks.Count -eq 0) { Write-Warn "useful symlink 'bin -> usr/bin' was not found in the listing" }
    if ($nodeMode -notmatch "^-rwx") { Write-Warn "usr/local/node/bin/node is not marked executable in the archive" }

    $bytes = (Get-Item -LiteralPath $asset).Length
    $sha = Get-Sha256 $asset
    # The unpacked size is the sum of the entry blocks of the merged tar: exactly what
    # an extractor writes (including one 512-byte header per entry). It is the honest
    # input for the app's free-space check and is stamped so a cached asset reports the
    # same number instead of recomputing it.
    $unpacked = Get-TarEntriesEnd $mergedTar
    Write-Ok ("rootfs asset: {0} MB, sha256 {1}" -f (Format-Mb $bytes), $sha)
    Write-Info ("unpacked image: {0} MB ({1} bytes)" -f (Format-Mb $unpacked), $unpacked)

    $stampObject = [ordered]@{
        layerSha        = $LayerSha
        nodeVersion     = $NodeVersion
        imageStamp      = $imageStampText
        packagingFormat = $script:PackagingFormat
        epoch           = (Get-DeterministicEpoch)
        bytes           = [long]$bytes
        unpackedBytes   = [long]$unpacked
        sha256          = $sha
    }
    $stampJson = ConvertTo-Json -InputObject $stampObject -Depth 4 -Compress
    [System.IO.File]::WriteAllText($stampPath, $stampJson, (New-Object System.Text.UTF8Encoding($false)))

    foreach ($temp in @($debianTar, $extraTar, $mergedTar)) {
        Remove-Item -LiteralPath $temp -Force -ErrorAction SilentlyContinue
    }

    return [pscustomobject]@{
        File          = $script:RootfsAsset
        Bytes         = $bytes
        UnpackedBytes = $unpacked
        Sha256        = $sha
        Path          = $asset
    }
}

# ---------------------------------------------------------------- proot tree

function Build-ProotTree([string]$ProotDeb, [string]$TallocDeb, [string]$ShmemDeb) {
    Write-Step "proot tree"
    $prootRoot = Join-Path $script:Downloads "proot-extract"
    $tallocRoot = Join-Path $script:Downloads "talloc-extract"
    $shmemRoot = Join-Path $script:Downloads "shmem-extract"
    $dataProot = Expand-DebPackage $ProotDeb $prootRoot @("/bin/proot")
    $dataTalloc = Expand-DebPackage $TallocDeb $tallocRoot @("/lib/libtalloc.so.2.5.0")
    $dataShmem = Expand-DebPackage $ShmemDeb $shmemRoot @("/lib/libandroid-shmem.so")

    $prootBinary = Join-Path $dataProot "data\data\com.termux\files\usr\bin\proot"
    $tallocSo = Join-Path $dataTalloc "data\data\com.termux\files\usr\lib\libtalloc.so.2.5.0"
    $shmemSo = Join-Path $dataShmem "data\data\com.termux\files\usr\lib\libandroid-shmem.so"
    foreach ($required in @(
            @{ Path = $prootBinary; Label = "proot binary" },
            @{ Path = $tallocSo; Label = "libtalloc" },
            @{ Path = $shmemSo; Label = "libandroid-shmem" })) {
        if (-not (Test-Path -LiteralPath $required.Path)) {
            Stop-Critical 3 ("{0} was not found in the extracted .deb: {1}" -f $required.Label, $required.Path)
        }
    }

    $prootTree = Join-Path $script:Cache "proot-tree"
    if (Test-Path -LiteralPath $prootTree) { Remove-Item -LiteralPath $prootTree -Recurse -Force }
    New-Item -ItemType Directory -Force -Path (Join-Path $prootTree "bin") | Out-Null
    New-Item -ItemType Directory -Force -Path (Join-Path $prootTree "lib") | Out-Null
    Copy-Item -LiteralPath $prootBinary -Destination (Join-Path $prootTree "bin\proot") -Force
    Copy-Item -LiteralPath $tallocSo -Destination (Join-Path $prootTree "lib\libtalloc.so.2") -Force
    Copy-Item -LiteralPath $shmemSo -Destination (Join-Path $prootTree "lib\libandroid-shmem.so") -Force

    Test-ElfArm64 (Join-Path $prootTree "bin\proot") "proot"
    Test-ElfArm64 (Join-Path $prootTree "lib\libtalloc.so.2") "libtalloc"
    Test-ElfArm64 (Join-Path $prootTree "lib\libandroid-shmem.so") "libandroid-shmem"

    $needed = Get-ElfNeededLibraries (Join-Path $prootTree "bin\proot")
    Write-Info ("proot DT_NEEDED strings: " + ($needed -join ", "))
    foreach ($library in @("libtalloc.so.2", "libandroid-shmem.so")) {
        if ($needed -notcontains $library) {
            Write-Warn ("proot does not list {0}; packaging it anyway" -f $library)
        }
    }
    Write-Info "note: proot has DT_RUNPATH /data/data/com.termux/files/usr/lib, so the launcher must set LD_LIBRARY_PATH to the unpacked lib dir"
    return $prootTree
}

# ---------------------------------------------------------------- manifest

function Write-Manifest($RootfsAssetInfo, $ProotAssetInfo, [string]$NodeVersion, [string]$DshVersion, [string]$PnpmVersion = "") {
    Write-Step "manifest"
    if ([long]$RootfsAssetInfo.UnpackedBytes -le 0) {
        Stop-Critical 1 "the rootfs asset has no unpacked size; the app would refuse the manifest"
    }
    $manifest = [ordered]@{
        format      = 1
        arch        = "arm64"
        rootfs      = [ordered]@{
            file          = $RootfsAssetInfo.File
            bytes         = [long]$RootfsAssetInfo.Bytes
            # What the archive weighs after extraction; the app checks free space with it.
            unpackedBytes = [long]$RootfsAssetInfo.UnpackedBytes
            sha256        = $RootfsAssetInfo.Sha256
        }
        proot       = [ordered]@{
            file   = $ProotAssetInfo.File
            bytes  = [long]$ProotAssetInfo.Bytes
            sha256 = $ProotAssetInfo.Sha256
        }
        nodeVersion = $NodeVersion
        dshVersion  = $DshVersion
    }
    if (-not [string]::IsNullOrWhiteSpace($PnpmVersion)) { $manifest["pnpmVersion"] = $PnpmVersion }
    $json = ConvertTo-Json -InputObject $manifest -Depth 6 -Compress
    $path = Join-Path $script:OutDir $script:ManifestAsset
    [System.IO.File]::WriteAllText($path, $json, (New-Object System.Text.UTF8Encoding($false)))
    Write-Ok ("manifest: " + $path)
    Write-Info $json
    return $path
}

# ---------------------------------------------------------------- main

function Invoke-Main {
    Write-Host "Harness Mobile offline bootstrap bundle builder" -ForegroundColor Cyan
    Write-Info ("project : " + $script:Root)
    Write-Info ("cache   : " + $script:Cache)
    Write-Info ("out dir : " + $script:OutDir)

    Write-Step "inputs"
    $propertiesPath = Join-Path $script:Root "local.properties"
    $nodeVersion = "24.21.0"
    $dshVersion = "0.2.1-rc.5"
    if (Test-Path -LiteralPath $propertiesPath) {
        $text = Read-TextFileUtf8 $propertiesPath
        foreach ($line in ($text -split "\r?\n")) {
            if ($line -match '^\s*nodePinnedVersion\s*=\s*(.+)$') { $nodeVersion = $Matches[1].Trim() }
            if ($line -match '^\s*dshPinnedVersion\s*=\s*(.+)$') { $dshVersion = $Matches[1].Trim() }
        }
    } else {
        Write-Warn "local.properties not found; using default pinned versions"
    }
    Write-Info ("nodeVersion: " + $nodeVersion)
    Write-Info ("dshVersion : " + $dshVersion)

    if ($script:Clean) {
        Write-Step "clean"
        $cacheFull = [System.IO.Path]::GetFullPath($script:Cache)
        $expected = [System.IO.Path]::GetFullPath((Join-Path $script:Root "build-cache"))
        if ($cacheFull -ne $expected) { Stop-Critical 1 ("refusing to delete unexpected path: " + $cacheFull) }
        if (Test-Path -LiteralPath $cacheFull) {
            Write-Info ("deleting " + $cacheFull)
            Remove-Item -LiteralPath $cacheFull -Recurse -Force
        }
        Write-Ok "cache removed"
    }

    Assert-DiskSpace
    Initialize-Tools

    if (-not (Test-Path -LiteralPath $script:Cache)) { New-Item -ItemType Directory -Force -Path $script:Cache | Out-Null }
    if (-not (Test-Path -LiteralPath $script:Downloads)) { New-Item -ItemType Directory -Force -Path $script:Downloads | Out-Null }
    if (-not (Test-Path -LiteralPath $script:OutDir)) { New-Item -ItemType Directory -Force -Path $script:OutDir | Out-Null }
    if (-not (Test-Path -LiteralPath $script:RegistryDir)) { New-Item -ItemType Directory -Force -Path $script:RegistryDir | Out-Null }

    # stale artifacts from the old xz contract would otherwise stay in the APK
    $staleXz = Join-Path $script:OutDir "rootfs.tar.xz"
    if (Test-Path -LiteralPath $staleXz) {
        Write-Info ("removing stale asset " + $staleXz)
        Remove-Item -LiteralPath $staleXz -Force
    }

    Write-Step "artifacts"
    $debianLayer = Find-DebianLayer
    $nodeTarball = Find-NodeTarball $nodeVersion
    $termuxIndex = Get-TermuxIndexText
    $prootDeb = Find-TermuxDeb "proot" $termuxIndex
    $tallocDeb = Find-TermuxDeb "libtalloc" $termuxIndex
    $shmemDeb = Find-TermuxDeb "libandroid-shmem" $termuxIndex
    Write-Ok ("debian layer: {0} MB" -f (Format-Mb (Get-Item -LiteralPath $debianLayer).Length))
    Write-Ok ("node tarball: {0} MB" -f (Format-Mb (Get-Item -LiteralPath $nodeTarball).Length))
    Write-Ok ("proot debs  : {0} MB total" -f (Format-Mb ((Get-Item -LiteralPath $prootDeb).Length + (Get-Item -LiteralPath $tallocDeb).Length + (Get-Item -LiteralPath $shmemDeb).Length)))
    $nodeFiles = Expand-NodeTarball $nodeTarball $nodeVersion
    Test-ElfArm64 $nodeFiles.Node "node"
    $debianLayerSha = Get-Sha256 $debianLayer

    Install-DshTree $dshVersion
    # npm skips five packages the runtime imports (four clients reachable only
    # through optional/peer edges, plus dsh-win32-process). Without them the
    # harness boots with nine plugins stuck in "pending" and no shell tools.
    Ensure-RuntimePackages $dshVersion
    Prune-DshTree (Join-Path $script:DshTree "node_modules")

    Assert-PnpmNodeVersion $nodeVersion
    $pnpmTarball = Find-PnpmTarball $script:PnpmVersion
    $pnpmPackage = Expand-PnpmTarball $pnpmTarball $script:PnpmVersion

    Build-ExtraImage $nodeVersion $dshVersion $nodeFiles $pnpmPackage $script:PnpmVersion

    $prootTree = Build-ProotTree $prootDeb $tallocDeb $shmemDeb
    $prootInfo = Build-ProotAsset $prootTree
    $rootfsInfo = Build-RootfsAsset $debianLayer $debianLayerSha $nodeVersion
    $manifestPath = Write-Manifest $rootfsInfo $prootInfo $nodeVersion $dshVersion $script:PnpmVersion

    Write-Step "result"
    Write-Info ("rootfs.tar.gz              : {0} MB, sha256 {1}" -f (Format-Mb $rootfsInfo.Bytes), $rootfsInfo.Sha256)
    Write-Info ("proot-aarch64.tar.gz       : {0} MB, sha256 {1}" -f (Format-Mb $prootInfo.Bytes), $prootInfo.Sha256)
    Write-Info ("manifest.json              : " + $manifestPath)
    Write-Info ("node_modules before/after  : {0} MB / {1} MB" -f $script:pruneBeforeMb, $script:pruneAfterMb)
    Write-Info ("node binary                : " + (Format-Mb (Get-Item -LiteralPath $nodeFiles.Node).Length) + " MB")
    Write-Info ("pnpm                       : " + $script:PnpmVersion + " (/opt/pnpm + usr/local/bin/pnpm shim)")
    Write-Info ("total elapsed              : " + (Get-ElapsedText))
    Write-Ok "bundle is ready in $($script:OutDir)"
    return 0
}

# ---------------------------------------------------------------- self-check

function Invoke-DeterministicSelfCheck([string]$Tree) {
    # Packs the same tree twice through exactly the code path the bundle uses
    # (bsdtar -> pax/mtime normalisation -> path order -> header patch -> gzip)
    # and compares the hashes. No download, no build-cache, no asset touched.
    if ([string]::IsNullOrWhiteSpace($Tree)) { $Tree = Join-Path $script:Cache "image" }
    if (-not (Test-Path -LiteralPath $Tree -PathType Container)) {
        Stop-Critical 1 ("-VerifyDeterministic needs a directory to pack; not found: " + $Tree)
    }
    Write-Step "deterministic packaging self-check"
    Write-Info ("tree                     : " + (Resolve-Path -LiteralPath $Tree).Path)
    Write-Info ("epoch                    : {0} ({1})" -f (Get-DeterministicEpoch), (Get-DeterministicMtimeArgument))
    if (-not [string]::IsNullOrWhiteSpace($env:SOURCE_DATE_EPOCH)) {
        Write-Info ("SOURCE_DATE_EPOCH        : " + $env:SOURCE_DATE_EPOCH)
    } else {
        Write-Info ("SOURCE_DATE_EPOCH        : unset, using the built-in constant")
    }
    $work = Join-Path $env:TEMP ("dsh-determinism-" + ([guid]::NewGuid().ToString("N").Substring(0, 8)))
    New-Item -ItemType Directory -Force -Path $work | Out-Null
    $results = New-Object System.Collections.ArrayList
    try {
        foreach ($pass in @(1, 2)) {
            $tar = Join-Path $work ("pass{0}.tar" -f $pass)
            $gz = Join-Path $work ("pass{0}.tar.gz" -f $pass)
            Write-Info ("pass {0}: {1}" -f $pass, $tar)
            New-TarFromDirectory $Tree $tar
            Set-TarAddedModes $tar 0 0
            Compress-GzipFile $tar $gz
            [void]$results.Add([pscustomobject]@{
                    Pass    = $pass
                    TarSize = (Get-Item -LiteralPath $tar).Length
                    TarSha  = (Get-Sha256 $tar)
                    GzSize  = (Get-Item -LiteralPath $gz).Length
                    GzSha   = (Get-Sha256 $gz)
                })
        }
        $first = $results[0]
        $second = $results[1]
        Write-Info "results:"
        foreach ($result in $results) {
            Write-Info ("  pass {0}: tar {1} bytes sha256 {2}" -f $result.Pass, $result.TarSize, $result.TarSha)
            Write-Info ("           gz  {0} bytes sha256 {1}" -f $result.GzSize, $result.GzSha)
        }
        $tarOk = $first.TarSha -eq $second.TarSha
        $gzOk = $first.GzSha -eq $second.GzSha
        if ($tarOk -and $gzOk) {
            Write-Ok "deterministic: both passes produced identical tar and gzip bytes"
            return 0
        }
        if (-not $tarOk) { Write-Fail ("tar bytes differ between passes: {0} != {1}" -f $first.TarSha, $second.TarSha) }
        if (-not $gzOk) { Write-Fail ("gzip bytes differ between passes: {0} != {1}" -f $first.GzSha, $second.GzSha) }
        return 1
    } finally {
        # Set DSH_KEEP_DETERMINISM_WORK=1 to keep both passes for a byte-level diff.
        if (-not [string]::IsNullOrWhiteSpace($env:DSH_KEEP_DETERMINISM_WORK)) {
            Write-Info ("work dir kept: " + $work)
        } else {
            Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
}

# ---------------------------------------------------------------- entry point

$exitCode = 1
try {
    if ($script:VerifyDeterministic -eq $true) {
        Initialize-Tools
        $exitCode = Invoke-DeterministicSelfCheck $script:VerifyTree
    } else {
        $exitCode = Invoke-Main
    }
} catch {
    $code = 1
    if ($null -ne $_.Exception.Data["exitCode"]) { $code = [int]$_.Exception.Data["exitCode"] }
    Write-Fail $_.Exception.Message
    if ($null -ne $_.InvocationInfo -and -not [string]::IsNullOrWhiteSpace($_.InvocationInfo.PositionMessage)) {
        Write-Info ("  at " + (($_.InvocationInfo.PositionMessage -split "`r?`n")[0].TrimStart()))
    }
    $exitCode = $code
}
exit ([int]$exitCode)
