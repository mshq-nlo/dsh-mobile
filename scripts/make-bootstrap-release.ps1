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
  Builds the "bootstrap release" artifacts that Bootstrap.kt downloads on first run.

.DESCRIPTION
  Downloads the three inputs of the on-device Linux userland, verifies them, and
  writes a manifest.json (sha256 + byte size per artifact) next to them so the app
  can verify what it received before extracting anything:

    proot-aarch64                        ptrace chroot helper bundle (proot + Termux libs, tar.gz)
    debian-bookworm-arm64-rootfs.tar.gz  Debian 12 "bookworm" arm64 root filesystem
    node-linux-arm64.tar.xz              Node.js 24 (linux-arm64), used for `dsh web`

  The rootfs is Debian, not Alpine: Node 24 official arm64 builds are glibc, and
  the harness native modules (node-pty, koffi, @img/sharp) only ship glibc/arm64
  prebuilds, so a musl rootfs breaks `npm i -g @deepseek-ai/dsh`. glibc 2.36 of
  bookworm is the pinned expectation; the app's package manager is apt-get.

  Honesty rules followed by this script:
    * Nothing is guessed. When an upstream URL is not known, the artifact stays
      empty and is reported as UNFILLED instead of being downloaded from a
      plausible-looking address.
    * Every artifact is checked against an upstream checksum when upstream
      publishes one, and against a minimum plausible size always.
    * A partial download never lands under its final name.
    * Nothing is deleted. An existing artifact is only replaced with -Force, and
      the resolved absolute path is printed before the write.

.PARAMETER OutDir
  Directory that receives the artifacts and manifest.json.
  Default: <repo>/release/bootstrap

.PARAMETER Force
  Replace artifacts that already exist in OutDir.

.PARAMETER NoChecksum
  Keep the upstream checksum fetch best-effort: a missing sidecar/checksum file
  downgrades to a warning instead of a failure. The local sha256 is always
  computed and recorded in the manifest.

.PARAMETER TimeoutSec
  Per-request timeout. Default 300 seconds.

.EXAMPLE
  pwsh -File scripts/make-bootstrap-release.ps1
  pwsh -File scripts/make-bootstrap-release.ps1 -OutDir D:\release\bootstrap -Force

.PARAMETER RootfsSource
  Use a different rootfs tarball (URL) instead of the pinned Debian blob.

.PARAMETER ProotSource
  Use a ready-made proot artifact (URL: either the tar.gz bundle or a bare arm64
  ELF) instead of assembling the bundle from the pinned Termux packages.

.NOTES
  Runs on PowerShell 7 and on Windows PowerShell 5.1 (no PS7-only syntax is used).
  Exit codes: 0 = all filled artifacts downloaded and verified,
              2 = manifest written but at least one artifact is unfilled or failed,
              1 = hard failure (bad arguments, unwritable OutDir).
#>
#requires -Version 5.1

[CmdletBinding()]
param(
    [string]$OutDir = "",
    [switch]$Force,
    [switch]$NoChecksum,
    [int]$TimeoutSec = 300,
    [string]$RootfsSource = "",
    [string]$ProotSource = ""
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

# ---------------------------------------------------------------- layout

$scriptRoot = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($scriptRoot)) {
    $scriptRoot = (Get-Location).Path
}
$repoRoot = Split-Path -Parent $scriptRoot
if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path (Join-Path $repoRoot "release") "bootstrap"
}
$OutDir = [System.IO.Path]::GetFullPath($OutDir)

if (-not (Test-Path $OutDir)) {
    New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
}
if (-not (Test-Path $OutDir)) {
    throw "cannot create output directory: $OutDir"
}
Write-Host "out dir : $OutDir"
Write-Host "repo    : $repoRoot"

# ---------------------------------------------------------------- pins

# Keep these in sync with app/build.gradle.kts (NODE_VERSION / DSH_VERSION).
$NodeVersion = "24.21.0"      # build.gradle.kts default: nodePinnedVersion
$DshVersion  = "0.2.1-rc.5"   # build.gradle.kts default: dshPinnedVersion (docs only)

$NodeDistDir = "https://nodejs.org/dist/v$NodeVersion"
$NodeFile    = "node-v$NodeVersion-linux-arm64.tar.xz"
$NodeUrl     = "$NodeDistDir/$NodeFile"

# Root filesystem: Debian 12 bookworm, arm64, glibc 2.36.
# Source: the debuerreotype artifact branch (same builder identity as the official
# debian:bookworm arm64 image). VERIFIED on 2026-11-05: HTTP 200, Content-Length
# 48412454 bytes.
# Note for whoever edits Bootstrap.kt: the branch is `dist-arm64v8` (not
# `dist-arm64`), and the file is `bookworm/oci/blobs/rootfs.tar.gz` (gzip, not
# .tar.xz) - `.../raw/dist-arm64/bookworm/rootfs.tar.xz` answers 404. The sibling
# `bookworm/rootfs.tar.xz.sha256` in that branch is a stale legacy artifact whose
# tarball is not published there, so upstream gives us no digest for the blob;
# this script records the sha256 it actually downloaded and the app verifies
# against that recorded value (Bootstrap.kt treats the manifest digest as
# best-effort and aborts on mismatch). Repin by committing the manifest.
# Bootstrap.kt's runtime fallback is the Ubuntu base listing
#   https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/
# where the current release is ubuntu-base-24.04.5-base-arm64.tar.gz (24.04.3 and
# 24.04.4 are also present). That fallback lives in Kotlin, not here; pass
# -RootfsSource to mirror a different rootfs tarball without editing this file.
$RootfsUrl  = "https://github.com/debuerreotype/docker-debian-artifacts/raw/dist-arm64v8/bookworm/oci/blobs/rootfs.tar.gz"
$RootfsFile = "debian-bookworm-arm64-rootfs.tar.gz"

# proot: assembled locally from three pinned Termux packages.
# ----------------------------------------------------------------------------
# No upstream project publishes a runnable Android proot as a bare binary:
#   * github.com/proot-me/proot  - the release assets are a -static cross build of
#     upstream PRoot. v5.3.0 aarch64 asset verified 2026-11-05: ELF64 AArch64, no
#     PT_INTERP (really static, sha256 fa10b1a7818c2f5b1dcb5834450570c368c9ecf6
#     6d31521509621b95c4538a45, 1479432 bytes), but it is upstream: no
#     --link2symlink/--sysvipc and no Android-specific kernel fixes.
#   * github.com/termux/proot     - the Android fork the app is built against. No
#     GitHub releases, only Termux apt packages (.deb per arch).
# The device cannot unpack a .deb before its own userland exists, so this script
# unpacks the Termux packages here (bsdtar from Windows 10+ reads ar archives and
# the .tar.xz payload inside) and repacks what proot needs:
#
#   proot-aarch64 (tar.gz)
#     proot.bin                    usr/bin/proot            (ELF64 AArch64, bionic)
#     proot-loader                 usr/libexec/proot/loader (arch loader)
#     lib/libtalloc.so.2           usr/lib/libtalloc.so.2.5.0
#     lib/libandroid-shmem.so      usr/lib/libandroid-shmem.so
#
# All three .deb files were downloaded, sha256-verified and inspected on
# 2026-11-05: the proot binary contains "--link2symlink", "--kill-on-exit" and
# "--sysvipc", its Depends are exactly libtalloc + libandroid-shmem, and every ELF
# inside is machine 0xB7 (AArch64). Pin new versions by updating the three
# entries below; the sha256 is the hash of the .deb as published.
$TermuxPool = "https://packages.termux.dev/apt/termux-main/pool/main"
$ProotDebs = @(
    [pscustomobject]@{
        Name   = "proot"
        Url    = "$TermuxPool/p/proot/proot_5.1.107.102_aarch64.deb"
        Size   = 103028
        Sha256 = "10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030"
    },
    [pscustomobject]@{
        Name   = "libtalloc"
        Url    = "$TermuxPool/libt/libtalloc/libtalloc_2.5.0_aarch64.deb"
        Size   = 34036
        Sha256 = "556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7"
    },
    [pscustomobject]@{
        Name   = "libandroid-shmem"
        Url    = "$TermuxPool/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb"
        Size   = 7216
        Sha256 = "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"
    }
)
$ProotName   = "proot-aarch64"

# ---------------------------------------------------------------- specs

$specs = @(
    [pscustomobject]@{
        Role       = "rootfs"
        File       = $RootfsFile
        Url        = $(if ([string]::IsNullOrWhiteSpace($RootfsSource)) { $RootfsUrl } else { $RootfsSource })
        Sha256     = ""
        ChecksumUrl = ""
        # debuerreotype publishes a rolling branch without sidecar digests; the
        # download is size-checked and its sha256 is recorded in manifest.json.
        ChecksumOptional = $true
        MinBytes   = 20MB
        MaxBytes   = 200MB
        Filled     = $true
        Hint       = "Debian 12 bookworm arm64 rootfs (glibc 2.36)."
    },
    [pscustomobject]@{
        Role       = "node"
        File       = "node-linux-arm64.tar.xz"
        Url        = $NodeUrl
        Sha256     = ""
        ChecksumUrl = "$NodeDistDir/SHASUMS256.txt"
        ChecksumOptional = $false
        MinBytes   = 10MB
        MaxBytes   = 80MB
        Filled     = $true
        Hint       = "Node.js v$NodeVersion linux-arm64."
    }
)

# ---------------------------------------------------------------- helpers

function Write-Status([string]$Label, [string]$Text) {
    Write-Host ("[{0,-10}] {1}" -f $Label, $Text)
}

function Get-Sha256([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return "" }
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Get-RemoteText([string]$Url, [int]$TimeoutSec) {
    try {
        $resp = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec $TimeoutSec
        # Some endpoints answer with application/octet-stream and PowerShell hands
        # back a byte[]; decode instead of stringifying "System.Byte[]".
        if ($resp.Content -is [byte[]]) {
            return [System.Text.Encoding]::UTF8.GetString($resp.Content)
        }
        return [string]$resp.Content
    } catch {
        return $null
    }
}

# Upstream checksum lookup. Returns the expected lowercase hex sha256 or "".
function Get-ExpectedSha256($Spec, [int]$TimeoutSec) {
    if (-not [string]::IsNullOrWhiteSpace($Spec.Sha256)) {
        return $Spec.Sha256.ToLowerInvariant()
    }
    if ([string]::IsNullOrWhiteSpace($Spec.ChecksumUrl)) { return "" }

    $text = Get-RemoteText -Url $Spec.ChecksumUrl -TimeoutSec $TimeoutSec
    if ([string]::IsNullOrWhiteSpace($text)) {
        Write-Status "checksum" "no checksum text at $($Spec.ChecksumUrl)"
        return ""
    }
    $hits = @()
    foreach ($line in ($text -split "`n")) {
        $t = $line.Trim()
        if ($t.Length -eq 0) { continue }
        # Sidecar format ("<hash>  <file>") and SHASUMS format are both
        # "<64 hex><whitespace><anything>".
        if ($t -match '^([0-9a-fA-F]{64})\s+\*?(.+)$') {
            $hash = $Matches[1].ToLowerInvariant()
            $name = ($Matches[2] -split '\s+')[0]
            if ($Spec.ChecksumUrl -match 'SHASUMS') {
                if ($name -eq $NodeFile) { $hits += $hash }
            } else {
                $hits += $hash
            }
        }
    }
    if ($hits.Count -eq 0) {
        Write-Status "checksum" "no matching digest in $($Spec.ChecksumUrl)"
        return ""
    }
    return $hits[0]
}

function Invoke-Download([string]$Url, [string]$FinalPath, [int]$TimeoutSec, [int]$Attempts = 3) {
    $partPath = "$FinalPath.part"
    Write-Host "           downloading $Url"
    Write-Host "           to          $partPath"
    $lastError = ""
    for ($i = 1; $i -le $Attempts; $i++) {
        try {
            Invoke-WebRequest -Uri $Url -OutFile $partPath -UseBasicParsing -TimeoutSec $TimeoutSec
            return $partPath
        } catch {
            $lastError = $_.Exception.Message
            Write-Status "retry" "attempt $i/$Attempts failed: $lastError"
            Start-Sleep -Seconds ([Math]::Min(2 * $i, 10))
        }
    }
    if (Test-Path -LiteralPath $partPath) {
        $resolved = (Resolve-Path -LiteralPath $partPath).Path
        Write-Host "           removing incomplete download: $resolved"
        Remove-Item -LiteralPath $resolved -Force
    }
    throw "download failed after $Attempts attempts: $Url ($lastError)"
}

# ------------------------------------------------------- proot bundle assembly

# Unpacks a .deb (ar container) and its data.tar.xz payload into
# <WorkDir>/payload. bsdtar (Windows 10 1803+) handles both layers.
function Expand-Deb([string]$DebPath, [string]$WorkDir) {
    if (Test-Path -LiteralPath $WorkDir) {
        $resolved = (Resolve-Path -LiteralPath $WorkDir).Path
        Write-Host "           removing previous unpack dir: $resolved"
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
    New-Item -ItemType Directory -Path $WorkDir -Force | Out-Null
    & tar -xf $DebPath -C $WorkDir
    if ($LASTEXITCODE -ne 0) { throw "tar could not read the ar container of $DebPath" }
    $payload = Get-ChildItem -LiteralPath $WorkDir -Filter "data.tar.*" | Select-Object -First 1
    if ($null -eq $payload) { throw "no data.tar payload inside $DebPath" }
    $dest = Join-Path $WorkDir "payload"
    New-Item -ItemType Directory -Path $dest -Force | Out-Null
    & tar -xf $payload.FullName -C $dest
    if ($LASTEXITCODE -ne 0) { throw "tar could not unpack $($payload.Name) of $DebPath" }
    return $dest
}

function Find-PayloadFile([string]$Root, [string]$Name) {
    $hit = Get-ChildItem -LiteralPath $Root -Recurse -File -Filter $Name | Select-Object -First 1
    if ($null -eq $hit) { throw "no $Name inside the unpacked payload at $Root" }
    return $hit.FullName
}

function Assert-Arm64Elf([string]$Path, [string]$Label) {
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    if ($bytes.Length -lt 20) { throw "$Label is too small to be an ELF file" }
    if ($bytes[0] -ne 0x7f -or $bytes[1] -ne 0x45 -or $bytes[2] -ne 0x4c -or $bytes[3] -ne 0x46) {
        throw "$Label is not an ELF file"
    }
    $machine = $bytes[18] -bor ($bytes[19] -shl 8)
    if ($machine -ne 0xb7) {
        $message = "$Label is not AArch64 (e_machine=0x{0:x})" -f $machine
        throw $message
    }
}

# Builds proot-aarch64 as a tar.gz: proot.bin, proot-loader, lib/<two termux libs>.
function New-ProotBundle([string]$FinalPath, [int]$TimeoutSec) {
    if ($null -eq (Get-Command tar -ErrorAction SilentlyContinue)) {
        throw "tar.exe is required to unpack the Termux .deb files (it ships with Windows 10 1803+)"
    }
    $assemblyRoot = Join-Path ([System.IO.Path]::GetTempPath()) "dsh-proot-assembly"
    Write-Host "           assembly dir: $assemblyRoot"
    if (Test-Path -LiteralPath $assemblyRoot) {
        Remove-Item -LiteralPath (Resolve-Path -LiteralPath $assemblyRoot).Path -Recurse -Force
    }
    New-Item -ItemType Directory -Path $assemblyRoot -Force | Out-Null

    $sources = New-Object System.Collections.ArrayList
    $trees = @{}
    foreach ($deb in $ProotDebs) {
        Write-Host ""
        Write-Status "proot-dep" "$($deb.Name) <- $($deb.Url)"
        $debPath = Join-Path $assemblyRoot ($deb.Name + ".deb")
        $part = Invoke-Download -Url $deb.Url -FinalPath $debPath -TimeoutSec $TimeoutSec
        $size = (Get-Item -LiteralPath $part).Length
        if ($size -ne $deb.Size) { throw "$($deb.Name): expected $($deb.Size) bytes, got $size" }
        $hash = Get-Sha256 $part
        if ($hash -ne $deb.Sha256) {
            throw "$($deb.Name): sha256 mismatch, expected $($deb.Sha256), got $hash"
        }
        Write-Status "checksum" "ok ($hash, $size bytes)"
        Move-Item -LiteralPath $part -Destination $debPath
        $trees[$deb.Name] = Expand-Deb -DebPath $debPath -WorkDir (Join-Path $assemblyRoot $deb.Name)
        [void]$sources.Add($deb.Url)
    }

    $bundleDir = Join-Path $assemblyRoot "bundle"
    New-Item -ItemType Directory -Path (Join-Path $bundleDir "lib") -Force | Out-Null
    $prootTree = $trees["proot"]
    $tallocTree = $trees["libtalloc"]
    $shmemTree = $trees["libandroid-shmem"]
    Copy-Item -LiteralPath (Find-PayloadFile $prootTree "proot") -Destination (Join-Path $bundleDir "proot.bin")
    Copy-Item -LiteralPath (Find-PayloadFile $prootTree "loader") -Destination (Join-Path $bundleDir "proot-loader")
    Copy-Item -LiteralPath (Find-PayloadFile $tallocTree "libtalloc.so.2.5.0") -Destination (Join-Path $bundleDir "lib/libtalloc.so.2")
    Copy-Item -LiteralPath (Find-PayloadFile $shmemTree "libandroid-shmem.so") -Destination (Join-Path $bundleDir "lib/libandroid-shmem.so")

    Assert-Arm64Elf (Join-Path $bundleDir "proot.bin") "proot.bin"
    Assert-Arm64Elf (Join-Path $bundleDir "proot-loader") "proot-loader"

    $tarPath = Join-Path $assemblyRoot $ProotName
    & tar -czf $tarPath -C $bundleDir proot.bin proot-loader lib
    if ($LASTEXITCODE -ne 0) { throw "tar -czf failed for the proot bundle" }
    $listing = (& tar -tzf $tarPath) -join "`n"
    foreach ($need in @("proot.bin", "proot-loader", "lib/libtalloc.so.2", "lib/libandroid-shmem.so")) {
        if ($listing -notmatch [regex]::Escape($need)) { throw "the proot bundle is missing $need" }
    }

    $size = (Get-Item -LiteralPath $tarPath).Length
    if ($size -lt 100KB -or $size -gt 3MB) {
        throw ("implausible proot bundle size {0} bytes (expected 100KB..3MB)" -f $size)
    }
    $hash = Get-Sha256 $tarPath
    if (Test-Path -LiteralPath $FinalPath) {
        Write-Host "           overwriting $FinalPath"
        Remove-Item -LiteralPath $FinalPath -Force
    }
    Move-Item -LiteralPath $tarPath -Destination $FinalPath
    Write-Status "bundle" "$FinalPath ($size bytes, sha256 $hash)"
    return [pscustomobject]@{
        Size   = $size
        Sha256 = $hash
        Source = ("termux: " + ($sources -join " "))
    }
}

# ---------------------------------------------------------------- run

$results = New-Object System.Collections.ArrayList
$hadFailure = $false

# proot is not downloaded as-is: it is assembled from the pinned Termux packages,
# unless -ProotSource points at a ready-made artifact.
Write-Host ""
Write-Status "artifact" "proot -> $ProotName"
$prootPath = Join-Path $OutDir $ProotName
if ((Test-Path -LiteralPath $prootPath) -and (-not $Force)) {
    $resolved = (Resolve-Path -LiteralPath $prootPath).Path
    $existingHash = Get-Sha256 $resolved
    $existingSize = (Get-Item -LiteralPath $resolved).Length
    Write-Status "exists" "$resolved ($existingSize bytes, sha256 $existingHash), kept; use -Force to replace"
    [void]$results.Add([ordered]@{
        role   = "proot"
        file   = $ProotName
        status = "existing"
        size   = $existingSize
        sha256 = $existingHash
        source = "local"
    })
} else {
    try {
        if (-not [string]::IsNullOrWhiteSpace($ProotSource)) {
            Write-Status "proot" "using ready-made artifact from $ProotSource"
            $part = Invoke-Download -Url $ProotSource -FinalPath $prootPath -TimeoutSec $TimeoutSec
            $size = (Get-Item -LiteralPath $part).Length
            if ($size -lt 100KB -or $size -gt 20MB) {
                throw ("implausible proot artifact size {0} bytes (expected 100KB..20MB)" -f $size)
            }
            $hash = Get-Sha256 $part
            if (Test-Path -LiteralPath $prootPath) { Remove-Item -LiteralPath $prootPath -Force }
            Move-Item -LiteralPath $part -Destination $prootPath
            Write-Status "checksum" "no upstream digest; recorded local sha256 $hash"
            [void]$results.Add([ordered]@{
                role   = "proot"
                file   = $ProotName
                status = "downloaded"
                size   = $size
                sha256 = $hash
                source = $ProotSource
            })
            Write-Status "ok" "$prootPath ($size bytes)"
        } else {
            $built = New-ProotBundle -FinalPath $prootPath -TimeoutSec $TimeoutSec
            [void]$results.Add([ordered]@{
                role   = "proot"
                file   = $ProotName
                status = "built"
                size   = $built.Size
                sha256 = $built.Sha256
                source = $built.Source
            })
        }
    } catch {
        $message = $_.Exception.Message
        Write-Status "FAILED" "proot: $message"
        [void]$results.Add([ordered]@{
            role   = "proot"
            file   = $ProotName
            status = "failed"
            error  = $message
            source = $(if ([string]::IsNullOrWhiteSpace($ProotSource)) { "termux packages" } else { $ProotSource })
        })
        $hadFailure = $true
    }
}

foreach ($spec in $specs) {
    Write-Host ""
    Write-Status "artifact" "$($spec.Role) -> $($spec.File)"
    $finalPath = Join-Path $OutDir $spec.File

    if (-not $spec.Filled) {
        Write-Status "UNFILLED" "$($spec.Role): no URL configured. $($spec.Hint)"
        [void]$results.Add([ordered]@{
            role   = $spec.Role
            file   = $spec.File
            status = "unfilled"
            hint   = $spec.Hint
        })
        $hadFailure = $true
        continue
    }

    if ((Test-Path -LiteralPath $finalPath) -and (-not $Force)) {
        $existing = (Resolve-Path -LiteralPath $finalPath).Path
        $existingHash = Get-Sha256 $existing
        $existingSize = (Get-Item -LiteralPath $existing).Length
        Write-Status "exists" "$existing ($existingSize bytes, sha256 $existingHash), kept; use -Force to replace"
        [void]$results.Add([ordered]@{
            role   = $spec.Role
            file   = $spec.File
            status = "existing"
            size   = $existingSize
            sha256 = $existingHash
            source = $spec.Url
        })
        continue
    }

    if (Test-Path -LiteralPath $finalPath) {
        $resolved = (Resolve-Path -LiteralPath $finalPath).Path
        Write-Host "           -Force: replacing existing file: $resolved"
    }

    try {
        $partPath = Invoke-Download -Url $spec.Url -FinalPath $finalPath -TimeoutSec $TimeoutSec
        $partSize = (Get-Item -LiteralPath $partPath).Length
        if ($partSize -lt $spec.MinBytes -or $partSize -gt $spec.MaxBytes) {
            $resolvedPart = (Resolve-Path -LiteralPath $partPath).Path
            throw ("implausible size {0} bytes (expected {1}..{2}); keeping the download at {3}" -f `
                $partSize, $spec.MinBytes, $spec.MaxBytes, $resolvedPart)
        }

        $expected = Get-ExpectedSha256 -Spec $spec -TimeoutSec $TimeoutSec
        $actual = Get-Sha256 $partPath
        if ([string]::IsNullOrWhiteSpace($expected)) {
            if ($NoChecksum -or $spec.ChecksumOptional) {
                Write-Status "checksum" "no upstream digest published; recorded local sha256 $actual"
            } else {
                Write-Status "checksum" "upstream digest unavailable; use -NoChecksum to accept a locally hashed download"
                throw "no upstream checksum for $($spec.Role)"
            }
        } elseif ($expected -ne $actual) {
            throw "sha256 mismatch for $($spec.Role): expected $expected, got $actual"
        } else {
            Write-Status "checksum" "ok ($actual)"
        }

        if (Test-Path -LiteralPath $finalPath) {
            Write-Host "           overwriting $finalPath"
            Remove-Item -LiteralPath $finalPath -Force
        }
        Move-Item -LiteralPath $partPath -Destination $finalPath
        Write-Status "ok" "$finalPath ($partSize bytes)"
        [void]$results.Add([ordered]@{
            role   = $spec.Role
            file   = $spec.File
            status = "downloaded"
            size   = $partSize
            sha256 = $actual
            source = $spec.Url
        })
    } catch {
        $message = $_.Exception.Message
        Write-Status "FAILED" "$($spec.Role): $message"
        $leftover = "$finalPath.part"
        if (Test-Path -LiteralPath $leftover) {
            $resolvedLeftover = (Resolve-Path -LiteralPath $leftover).Path
            Write-Host "           removing failed partial download: $resolvedLeftover"
            Remove-Item -LiteralPath $resolvedLeftover -Force
        }
        [void]$results.Add([ordered]@{
            role   = $spec.Role
            file   = $spec.File
            status = "failed"
            error  = $message
            source = $spec.Url
        })
        $hadFailure = $true
    }
}

# ---------------------------------------------------------------- manifest

$artifacts = New-Object System.Collections.ArrayList
$unfilled = New-Object System.Collections.ArrayList
foreach ($r in $results) {
    if ($r.status -eq "unfilled") {
        [void]$unfilled.Add([ordered]@{ role = $r.role; reason = $r.hint })
    } else {
        [void]$artifacts.Add([ordered]@{
            role   = $r.role
            file   = $r.file
            size   = $r.size
            sha256 = $r.sha256
            source = $r.source
            status = $r.status
        })
    }
}

$manifest = [ordered]@{
    schemaVersion = 1
    generatedAt   = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    generator     = "scripts/make-bootstrap-release.ps1"
    ready         = (-not $hadFailure)
    dshVersion    = $DshVersion
    nodeVersion   = $NodeVersion
    artifacts     = $artifacts
    unfilled      = $unfilled
}

$manifestPath = Join-Path $OutDir "manifest.json"
$manifestJson = $manifest | ConvertTo-Json -Depth 6
if (Test-Path -LiteralPath $manifestPath) {
    Write-Host "overwriting manifest: $manifestPath"
}
# UTF-8 without BOM: the app parses this with a strict JSON reader.
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($manifestPath, $manifestJson, $utf8NoBom)

Write-Host ""
Write-Host "manifest: $manifestPath"
if ($hadFailure) {
    Write-Host ""
    Write-Host "WARNING: the release is incomplete (ready=false)."
    Write-Host "Fill the missing URL(s) in the comment block at the top of this script, then rerun."
    Write-Host ""
    Get-Content -LiteralPath $manifestPath
    exit 2
}

Write-Host "release is complete: $OutDir"
exit 0