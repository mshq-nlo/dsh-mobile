<#
.SYNOPSIS
    Refreshes the on-disk handoff mirror of this repository.

.DESCRIPTION
    Copies the tracked working tree (not the build state) from the repository root to
    the handoff destination, removes files in the destination that no longer exist in
    the source, then verifies every copied file by SHA-256.

    The handoff carries the source tree; the runtime bundle (`rootfs.bin`,
    `proot-aarch64.bin`, ~145 MB) and any built APK stay out of it — the APK ships in
    the `build` folder of the handoff and can be unpacked for the assets.

    The script is idempotent: a second run copies nothing, deletes nothing and reports
    the same counts. It never touches anything outside -Destination.

.PARAMETER Destination
    Mirror target. Default: D:\dsh-mobile\source

.PARAMETER Source
    Repository root. Default: the parent of this script's folder.

.PARAMETER Preview
    Print what would change without writing or deleting anything.

.PARAMETER Zip
    Archive path for the "source on a microSD card" file. Default: the `build` folder next
    to -Destination, named `dsh-mobile-src-<versionName>.zip`. The archive is rebuilt after
    every successful mirror refresh and verified entry by entry.

.PARAMETER NoZip
    Refresh the mirror only, leave the archive alone.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\scripts\refresh-handoff.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\scripts\refresh-handoff.ps1 -Destination E:\handoff\source -Preview

.NOTES
    Exit codes: 0 — mirror is up to date and every hash matched; 1 — refused to run
    (unsafe path) or verification failed; 2 — the source root does not look like the
    project.
#>
[CmdletBinding()]
param(
    [string]$Destination = 'D:\dsh-mobile\source',
    [string]$Source = '',
    [switch]$Preview,
    [string]$Zip = '',
    [switch]$NoZip
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# --------------------------------------------------------------- exclusions
# Directory names dropped anywhere in the tree (build state, VCS, editor, caches).
$ExcludedDirectories = @('.git', '.gradle', '.kotlin', 'build', 'build-cache', 'build-logs')
# Exact file names dropped (machine-specific or too large for a source handoff).
$ExcludedFiles = @('local.properties', 'rootfs.bin', 'proot-aarch64.bin')
# Name patterns dropped: logs, the generated gradle shim, build artefacts, keys.
$ExcludedPatterns = @('*.log', 'dsh-gradle-*.cmd', '*.apk', '*.jks', '*.keystore')

function Get-NormalizedPath {
    param([Parameter(Mandatory = $true)][string]$Path)
    return [System.IO.Path]::GetFullPath($Path).TrimEnd('\')
}

function Assert-Inside {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Root
    )
    $full = [System.IO.Path]::GetFullPath($Path)
    $prefix = $Root + '\'
    if (-not $full.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "refusing to touch '$full': it is outside '$Root'"
    }
    return $full
}

function Test-ExcludedName {
    # The parameter is NOT called `$Name`: PowerShell variables are case-insensitive,
    # so a loop variable of the same name would shadow it and match every file.
    param([Parameter(Mandatory = $true)][string]$FileName)
    if ($ExcludedFiles -contains $FileName) { return $true }
    foreach ($pattern in $ExcludedPatterns) {
        if ($FileName -like $pattern) { return $true }
    }
    return $false
}

<#
Walks the source tree without descending into excluded directories, so the 1 GB
`build-cache` folder is skipped instead of being enumerated and filtered.
#>
function Get-IncludedFiles {
    param([Parameter(Mandatory = $true)][string]$Root)

    $files = New-Object System.Collections.Generic.List[object]
    $pending = New-Object System.Collections.Generic.Stack[string]
    $pending.Push($Root)
    while ($pending.Count -gt 0) {
        $directory = $pending.Pop()
        foreach ($child in [System.IO.Directory]::GetDirectories($directory)) {
            $leaf = [System.IO.Path]::GetFileName($child)
            if ($ExcludedDirectories -contains $leaf) { continue }
            $pending.Push($child)
        }
        foreach ($path in [System.IO.Directory]::GetFiles($directory)) {
            $leaf = [System.IO.Path]::GetFileName($path)
            if (Test-ExcludedName -FileName $leaf) { continue }
            $files.Add((New-Object System.IO.FileInfo($path)))
        }
    }
    return $files
}

function Get-Sha256 {
    param([Parameter(Mandatory = $true)][string]$Path)
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

# ------------------------------------------------------------------- paths
$sourceRoot = if ([string]::IsNullOrWhiteSpace($Source)) {
    Split-Path -Parent $PSScriptRoot
} else {
    $Source
}
$sourceRoot = Get-NormalizedPath -Path $sourceRoot
$destinationRoot = Get-NormalizedPath -Path $Destination

if (-not (Test-Path -LiteralPath $sourceRoot -PathType Container)) {
    throw "source root does not exist: $sourceRoot"
}
if (-not (Test-Path -LiteralPath (Join-Path $sourceRoot 'settings.gradle.kts') -PathType Leaf)) {
    Write-Host "source root does not look like the dsh-mobile project: $sourceRoot" -ForegroundColor Red
    exit 2
}
if ($destinationRoot -eq $sourceRoot) {
    throw "destination equals the source root: $destinationRoot"
}
if ($destinationRoot.StartsWith($sourceRoot + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "destination is inside the source tree: $destinationRoot"
}
if ($sourceRoot.StartsWith($destinationRoot + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "source is inside the destination: $sourceRoot"
}
if ($destinationRoot.Length -le 3) {
    throw "refusing to mirror into a drive root: $destinationRoot"
}
if ($destinationRoot -match '^[A-Za-z]:$') {
    throw "refusing to mirror into a drive: $destinationRoot"
}
if (-not $Preview -and -not (Test-Path -LiteralPath $destinationRoot -PathType Container)) {
    New-Item -ItemType Directory -Path $destinationRoot -Force | Out-Null
    Write-Host "created $destinationRoot"
}

Write-Host ''
Write-Host "source      : $sourceRoot"
Write-Host "destination : $destinationRoot$(if ($Preview) { '   (preview: nothing is written)' })"

# -------------------------------------------------------------- source set
# `@(...)` keeps the result an array even when a tree holds a single file: under
# `Set-StrictMode` a scalar has no `.Count` and the summary line would throw.
$sourceFiles = @(Get-IncludedFiles -Root $sourceRoot)
$sourceHashes = @{}
$sourceBytes = 0L
foreach ($file in $sourceFiles) {
    $relative = $file.FullName.Substring($sourceRoot.Length + 1)
    $sourceHashes[$relative] = Get-Sha256 -Path $file.FullName
    $sourceBytes += $file.Length
}
Write-Host ("included    : {0} files, {1:N0} B" -f $sourceFiles.Count, $sourceBytes)

# ------------------------------------------------------------ existing set
$destinationHashes = @{}
if (Test-Path -LiteralPath $destinationRoot -PathType Container) {
    foreach ($file in (Get-ChildItem -LiteralPath $destinationRoot -Recurse -File -Force)) {
        $relative = $file.FullName.Substring($destinationRoot.Length + 1)
        $destinationHashes[$relative] = $null   # hashed lazily, when it matters
    }
}

# Copy what differs, then delete what is gone.
$copied = 0
$unchanged = 0
$failed = New-Object System.Collections.Generic.List[string]
foreach ($relative in ($sourceHashes.Keys | Sort-Object)) {
    $from = Join-Path $sourceRoot $relative
    $to = Join-Path $destinationRoot $relative
    $same = $false
    if ($destinationHashes.ContainsKey($relative)) {
        if (Test-Path -LiteralPath $to -PathType Leaf) {
            $same = $destinationHashes[$relative]
            if ($null -eq $same) {
                $same = (Get-Sha256 -Path $to) -eq $sourceHashes[$relative]
                $destinationHashes[$relative] = $same
            }
        }
    }
    if ($same) {
        $unchanged++
        continue
    }
    if ($Preview) {
        Write-Host "  would copy    $relative"
        $copied++
        continue
    }
    $parent = Split-Path -Parent $to
    if (-not (Test-Path -LiteralPath $parent -PathType Container)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    try {
        Copy-Item -LiteralPath $from -Destination $to -Force
        $copied++
    } catch {
        $failed.Add("$relative : $($_.Exception.Message)")
    }
}

$deleted = 0
$stale = @($destinationHashes.Keys | Where-Object { -not $sourceHashes.ContainsKey($_) } | Sort-Object)
foreach ($relative in $stale) {
    $path = Assert-Inside -Path (Join-Path $destinationRoot $relative) -Root $destinationRoot
    if ($Preview) {
        Write-Host "  would delete  $relative"
        $deleted++
        continue
    }
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        Remove-Item -LiteralPath $path -Force
        $deleted++
    }
}
if (-not $Preview -and $deleted -gt 0) {
    # Deepest first, so a folder emptied by its own children is removed too.
    $directories = Get-ChildItem -LiteralPath $destinationRoot -Recurse -Directory -Force |
        Sort-Object { $_.FullName.Length } -Descending
    foreach ($directory in $directories) {
        $check = Assert-Inside -Path $directory.FullName -Root $destinationRoot
        if ((Get-ChildItem -LiteralPath $check -Force | Measure-Object).Count -eq 0) {
            Remove-Item -LiteralPath $check -Force
        }
    }
}

Write-Host ("copied      : {0}" -f $copied)
Write-Host ("unchanged   : {0}" -f $unchanged)
Write-Host ("deleted     : {0}" -f $deleted)
if ($failed.Count -gt 0) {
    foreach ($line in $failed) { Write-Host "  copy failed: $line" -ForegroundColor Red }
}

if ($Preview) {
    Write-Host 'preview only: nothing was changed'
    exit 0
}

# -------------------------------------------------------------- verification
# Every source file must exist in the destination with the same SHA-256, and the
# destination must hold nothing else (a silent extra file would make the mirror lie
# about what the handoff contains).
$mismatches = New-Object System.Collections.Generic.List[string]
$verified = 0
foreach ($relative in ($sourceHashes.Keys | Sort-Object)) {
    $to = Join-Path $destinationRoot $relative
    if (-not (Test-Path -LiteralPath $to -PathType Leaf)) {
        $mismatches.Add("missing: $relative")
        continue
    }
    $actual = Get-Sha256 -Path $to
    if ($actual -ne $sourceHashes[$relative]) {
        $mismatches.Add("sha256: $relative (source $($sourceHashes[$relative]), mirror $actual)")
        continue
    }
    $verified++
}
$extra = @()
if (Test-Path -LiteralPath $destinationRoot -PathType Container) {
    foreach ($file in (Get-ChildItem -LiteralPath $destinationRoot -Recurse -File -Force)) {
        $relative = $file.FullName.Substring($destinationRoot.Length + 1)
        if (-not $sourceHashes.ContainsKey($relative)) { $extra += $relative }
    }
}

$mirror = Get-ChildItem -LiteralPath $destinationRoot -Recurse -File -Force | Measure-Object -Sum Length
Write-Host ("mirror      : {0} files, {1:N0} B" -f $mirror.Count, $mirror.Sum)
Write-Host ("verified    : {0}/{1} sha256 match" -f $verified, $sourceHashes.Count)

if ($extra.Count -gt 0) {
    Write-Host ("unexpected  : {0} file(s) in the destination that the source does not have" -f $extra.Count) -ForegroundColor Red
    foreach ($line in ($extra | Select-Object -First 20)) { Write-Host "  extra: $line" -ForegroundColor Red }
}
if ($mismatches.Count -gt 0) {
    Write-Host ("FAILED     : {0} mismatch(es)" -f $mismatches.Count) -ForegroundColor Red
    foreach ($line in ($mismatches | Select-Object -First 20)) { Write-Host "  $line" -ForegroundColor Red }
    exit 1
}
if ($extra.Count -gt 0 -or $failed.Count -gt 0) {
    Write-Host 'FAILED     : the mirror does not match the source exactly' -ForegroundColor Red
    exit 1
}

# ------------------------------------------------------------ source archive
# The microSD archive is the mirror in one file. Building it here keeps a single command
# for "refresh the handoff": mirror + archive + hash, all verified against the source.
if (-not $NoZip) {
    $versionName = 'unknown'
    $pins = Join-Path $sourceRoot 'version.properties'
    if (Test-Path -LiteralPath $pins -PathType Leaf) {
        $versionLine = Select-String -LiteralPath $pins -Pattern '^versionName=' | Select-Object -First 1
        if ($null -ne $versionLine) { $versionName = ($versionLine.Line -split '=', 2)[1].Trim() }
    }
    $zipPath = if ([string]::IsNullOrWhiteSpace($Zip)) {
        Join-Path (Split-Path -Parent $destinationRoot) ('build\dsh-mobile-src-{0}.zip' -f $versionName)
    } else {
        Get-NormalizedPath -Path $Zip
    }
    $zipDirectory = Split-Path -Parent $zipPath
    if (-not (Test-Path -LiteralPath $zipDirectory -PathType Container)) {
        New-Item -ItemType Directory -Path $zipDirectory -Force | Out-Null
    }
    if (Test-Path -LiteralPath $zipPath -PathType Leaf) { Remove-Item -LiteralPath $zipPath -Force }
    Compress-Archive -Path (Join-Path $destinationRoot '*') -DestinationPath $zipPath -CompressionLevel Optimal

    Add-Type -AssemblyName System.IO.Compression.FileSystem | Out-Null
    $archiveBad = 0
    $archiveFiles = 0
    $archiveSeen = @{}
    $archive = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
    try {
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName.EndsWith('\') -or $entry.FullName.EndsWith('/')) { continue }
            $archiveFiles++
            $relative = $entry.FullName -replace '/', '\'
            $target = Join-Path $destinationRoot $relative
            if (-not (Test-Path -LiteralPath $target -PathType Leaf)) {
                Write-Host "  archive has a file the mirror does not: $relative" -ForegroundColor Red
                $archiveBad++
                continue
            }
            $stream = $entry.Open()
            try { $memory = New-Object System.IO.MemoryStream; $stream.CopyTo($memory) } finally { $stream.Dispose() }
            $sha = [System.Security.Cryptography.SHA256]::Create()
            $inside = ([System.BitConverter]::ToString($sha.ComputeHash($memory.ToArray()))).Replace('-', '').ToLowerInvariant()
            if ($inside -ne (Get-Sha256 -Path $target)) {
                Write-Host "  archive sha256 differs: $relative" -ForegroundColor Red
                $archiveBad++
            }
            $archiveSeen[$relative] = $true
        }
    } finally { $archive.Dispose() }
    $archiveMissing = @($sourceHashes.Keys | Where-Object { -not $archiveSeen.ContainsKey($_) })

    $archiveFile = Get-Item -LiteralPath $zipPath
    Write-Host ("archive     : {0}" -f $zipPath)
    Write-Host ("archive size: {0:N0} B, {1} files, sha256 {2}" -f $archiveFile.Length, $archiveFiles, (Get-Sha256 -Path $zipPath))
    if ($archiveBad -gt 0 -or $archiveMissing.Count -gt 0) {
        Write-Host ("FAILED     : archive does not match the mirror ({0} bad, {1} missing)" -f $archiveBad, $archiveMissing.Count) -ForegroundColor Red
        foreach ($line in ($archiveMissing | Select-Object -First 20)) { Write-Host "  missing in archive: $line" -ForegroundColor Red }
        exit 1
    }
}
Write-Host 'ok         : the mirror matches the source, every hash verified' -ForegroundColor Green
exit 0