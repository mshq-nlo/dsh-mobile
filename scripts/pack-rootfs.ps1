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
  Packs a prepared Debian arm64 rootfs directory into an optional offline bundle
  for app/src/main/assets (rootfs.tar.gz, or rootfs.tar.zst when tar supports it).

.DESCRIPTION
  The normal first-run path downloads the userland from the bootstrap release
  (see scripts/make-bootstrap-release.ps1). This script is for the optional
  offline bundle: a device without network, or a reproducible image with dsh
  already installed inside the rootfs.

  What it does:
    * validates that RootfsDir actually looks like a Linux root filesystem,
    * prints the resolved output path before writing anything,
    * refuses to overwrite an existing bundle unless -Force is given,
    * archives with the Windows bsdtar (C:\WINDOWS\system32\tar.exe) using the
      default exclude list (VCS data, logs, caches, runtime pseudo-filesystems),
    * prints a warning when the rootfs looks like it has been booted (credentials,
      npm cache), because those would ship inside the APK,
    * prints size + sha256 of the result.

  Nothing is deleted. Excluded paths are not touched on disk; they are only left
  out of the archive.

.PARAMETER RootfsDir
  Directory to pack. Must contain at least etc/ and one of bin/ or usr/.

.PARAMETER Out
  Output archive. Default: <repo>/app/src/main/assets/rootfs.tar.gz
  The extension decides the compressor for -Format auto.

.PARAMETER Format
  auto (default) | gz | zst. auto uses zst only when the tar binary advertises
  zstd support and the output name ends in .zst.

.PARAMETER Exclude
  Additional exclude patterns (relative to RootfsDir), appended to the defaults.

.PARAMETER NoDefaultExcludes
  Pack everything, including the defaults below. Use with care.

.PARAMETER Force
  Overwrite an existing archive.

.EXAMPLE
  pwsh -File scripts/pack-rootfs.ps1 -RootfsDir D:\rootfs
  pwsh -File scripts/pack-rootfs.ps1 -RootfsDir D:\rootfs -Out D:\release\rootfs.tar.zst -Format auto -Force

.NOTES
  Runs on PowerShell 7 and on Windows PowerShell 5.1.
  On Linux/macOS use tar directly; this script targets the Windows build machine.
#>
#requires -Version 5.1

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$RootfsDir,

    [string]$Out = "",

    [ValidateSet("auto", "gz", "zst")]
    [string]$Format = "auto",

    [string[]]$Exclude = @(),

    [switch]$NoDefaultExcludes,

    [switch]$Force
)

$ErrorActionPreference = "Stop"

# ---------------------------------------------------------------- paths

$scriptRoot = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($scriptRoot)) {
    $scriptRoot = (Get-Location).Path
}
$repoRoot = Split-Path -Parent $scriptRoot

if ([string]::IsNullOrWhiteSpace($Out)) {
    $Out = Join-Path (Join-Path (Join-Path $repoRoot "app") "src\main\assets") "rootfs.tar.gz"
}

$RootfsDir = [System.IO.Path]::GetFullPath($RootfsDir)
$Out = [System.IO.Path]::GetFullPath($Out)
$OutDir = Split-Path -Parent $Out

Write-Host "rootfs : $RootfsDir"
Write-Host "output : $Out"

if (-not (Test-Path -LiteralPath $RootfsDir -PathType Container)) {
    throw "RootfsDir does not exist or is not a directory: $RootfsDir"
}

# ---------------------------------------------------------------- sanity

$etcDir = Join-Path $RootfsDir "etc"
$binDir = Join-Path $RootfsDir "bin"
$usrDir = Join-Path $RootfsDir "usr"
if (-not (Test-Path -LiteralPath $etcDir)) {
    throw "not a Linux rootfs (missing etc/): $RootfsDir"
}
if (-not ((Test-Path -LiteralPath $binDir) -or (Test-Path -LiteralPath $usrDir))) {
    throw "not a Linux rootfs (missing bin/ and usr/): $RootfsDir"
}

$debianVersion = Join-Path $etcDir "debian_version"
$osRelease = Join-Path $etcDir "os-release"
if (Test-Path -LiteralPath $debianVersion) {
    Write-Host "debian : $((Get-Content -LiteralPath $debianVersion -TotalCount 1).Trim())"
} elseif (Test-Path -LiteralPath $osRelease) {
    $pretty = (Get-Content -LiteralPath $osRelease | Where-Object { $_ -match '^PRETTY_NAME=' } | Select-Object -First 1)
    Write-Host "distro : $pretty"
} else {
    Write-Warning "no etc/debian_version and no etc/os-release: not a recognizable Debian/Ubuntu rootfs. The bootstrap expects Debian 12 bookworm arm64 (glibc 2.36); Node 24 arm64 builds and the harness native modules (node-pty, koffi, @img/sharp) do not work on musl, so an Alpine rootfs will fail at 'npm i -g'."
}

# Package-manager sanity: the bootstrap installs with apt-get, so a rootfs without
# it cannot be provisioned on-device.
$aptGet = Join-Path $usrDir "bin/apt-get"
if (-not (Test-Path -LiteralPath $aptGet)) {
    Write-Warning "usr/bin/apt-get is missing: the bootstrap runs 'apt-get update && apt-get install -y ...' inside this rootfs and will fail. This is not a Debian/Ubuntu userland."
}

# A booted rootfs contains secrets. Say so before they end up in an APK.
$smells = New-Object System.Collections.ArrayList
foreach ($candidate in @(
        "dsh-home/.credentials.yaml",
        "root/.dsh/.credentials.yaml",
        "home/.dsh/.credentials.yaml",
        "root/.dsh/settings.yaml",
        "home/node/.npm/_cacache"
    )) {
    $p = Join-Path $RootfsDir $candidate
    if (Test-Path -LiteralPath $p) { [void]$smells.Add($candidate) }
}
if ($smells.Count -gt 0) {
    Write-Warning "this rootfs looks like it has been used; the following paths are inside it:"
    foreach ($s in $smells) { Write-Warning "  $s" }
    Write-Warning "credentials and sessions would ship inside the APK. Pack a clean rootfs, or delete those paths yourself before packing (this script does not delete anything)."
}

# ---------------------------------------------------------------- tar

$tarPath = ""
foreach ($candidate in @("C:\Windows\System32\tar.exe", "tar")) {
    if ($candidate -eq "tar") {
        $cmd = Get-Command tar -ErrorAction SilentlyContinue
        if ($cmd) { $tarPath = $cmd.Source }
    } elseif (Test-Path -LiteralPath $candidate) {
        $tarPath = $candidate
    }
    if ($tarPath) { break }
}
if (-not $tarPath) {
    throw "no tar found. Install bsdtar (Windows 10+ ships C:\Windows\System32\tar.exe) or the tar package."
}
$tarHelp = (& $tarPath --help 2>&1 | Out-String)
Write-Host "tar    : $tarPath"

$supportsZstd = ($tarHelp -match "(?i)zstd")
$formatResolved = $Format
if ($formatResolved -eq "auto") {
    if ($Out.ToLowerInvariant().EndsWith(".zst")) {
        if ($supportsZstd) { $formatResolved = "zst" } else {
            Write-Warning "this tar has no zstd support; writing gzip instead (adjust -Out if the name must match)."
            $formatResolved = "gz"
        }
    } else {
        $formatResolved = "gz"
    }
}
if ($formatResolved -eq "zst" -and -not $supportsZstd) {
    throw "zstd requested but this tar does not support it: $tarPath"
}

# ---------------------------------------------------------------- excludes

$defaultExcludes = @(
    ".git",
    ".git/*",
    "proc",
    "proc/*",
    "sys",
    "sys/*",
    "dev",
    "dev/*",
    "tmp",
    "tmp/*",
    "run",
    "run/*",
    "var/cache/apt",
    "var/cache/apt/*",
    "var/lib/apt/lists",
    "var/lib/apt/lists/*",
    "var/log",
    "var/log/*",
    "var/tmp",
    "var/tmp/*",
    "root/.npm/_cacache",
    "root/.cache",
    "home/*/.npm/_cacache",
    "home/*/.cache",
    "dsh-home/cache",
    "dsh-home/logs",
    "dsh-home/sessions"
)

$excludeArgs = New-Object System.Collections.ArrayList
if (-not $NoDefaultExcludes) {
    foreach ($e in $defaultExcludes) { [void]$excludeArgs.Add("--exclude=$e") }
}
foreach ($e in $Exclude) { [void]$excludeArgs.Add("--exclude=$e") }

if ($excludeArgs.Count -gt 0) {
    Write-Host ("exclude: " + (($excludeArgs | ForEach-Object { $_ -replace "^--exclude=", "" }) -join ", "))
}

# ---------------------------------------------------------------- write

if (-not (Test-Path -LiteralPath $OutDir)) {
    New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
    Write-Host "created: $OutDir"
}

if (Test-Path -LiteralPath $Out) {
    $resolvedExisting = (Resolve-Path -LiteralPath $Out).Path
    $existingSize = (Get-Item -LiteralPath $resolvedExisting).Length
    if (-not $Force) {
        Write-Host ""
        Write-Host "exists : $resolvedExisting ($existingSize bytes)"
        Write-Host "refusing to overwrite without -Force."
        exit 1
    }
    Write-Host "overwriting existing archive: $resolvedExisting ($existingSize bytes)"
}

$compressionArgs = @()
switch ($formatResolved) {
    "gz"  { $compressionArgs = @("-z") }
    "zst" { $compressionArgs = @("--zstd") }
}

$tarArgs = New-Object System.Collections.ArrayList
[void]$tarArgs.Add("-c")
[void]$tarArgs.Add("-f")
[void]$tarArgs.Add($Out)
foreach ($a in $compressionArgs) { [void]$tarArgs.Add($a) }
foreach ($a in $excludeArgs) { [void]$tarArgs.Add($a) }
[void]$tarArgs.Add("-C")
[void]$tarArgs.Add($RootfsDir)
[void]$tarArgs.Add(".")

Write-Host ""
Write-Host "running: $tarPath $($tarArgs -join ' ')"
& $tarPath @tarArgs
if ($LASTEXITCODE -ne 0) {
    throw "tar failed with exit code $LASTEXITCODE; no archive was produced at $Out"
}

if (-not (Test-Path -LiteralPath $Out)) {
    throw "tar reported success but $Out does not exist"
}

$size = (Get-Item -LiteralPath $Out).Length
$hash = (Get-FileHash -LiteralPath $Out -Algorithm SHA256).Hash.ToLowerInvariant()

Write-Host ""
Write-Host "archive: $Out"
Write-Host "format : $formatResolved"
Write-Host "size   : $size bytes ($([Math]::Round($size / 1MB, 2)) MiB)"
Write-Host "sha256 : $hash"
Write-Host ""
Write-Host "The APK packaging step picks this file up from app/src/main/assets (assets are"
Write-Host "compressed by the build for .tar.gz/.zst; if the installer needs the raw bytes,"
Write-Host "add an aaptOptions noCompress entry for the extension in app/build.gradle.kts)."
exit 0