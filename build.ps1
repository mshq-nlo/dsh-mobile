<#
  Build the APK through the checked-in Gradle wrapper (Gradle 8.13).

  Windows PowerShell 5.1 compatible on purpose: this machine has no pwsh 7 and
  no `javac` on PATH, and Gradle 8.13 refuses the Android Studio JBR (JDK 25) —
  AGP needs 17-21. So: pin JDK 21 from ~/.gradle/jdks, point the wrapper at the
  local Android SDK, build, then verify the APK it produced.

  usage:
    powershell -ExecutionPolicy Bypass -File .\build.ps1
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task "clean assembleDebug"
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task installDebug
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task "testDebugUnitTest assembleDebug"
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -Offline
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task assembleRelease   # only with a key

  -Task takes one string; several tasks are separated by spaces and must be
  quoted ("clean assembleDebug"), otherwise PowerShell treats the second word
  as a positional argument. `clean` is required after replacing anything under
  assets/bootstrap: incremental packaging keeps dead zip entries and inflates
  the APK to ~272 MB.

  The shipped variant is `debug` (signed with the local debug key,
  isDebuggable = false). `assembleRelease` is refused unless a real release key
  is configured through the environment (app/build.gradle.kts uses the same four
  variables and fails at configuration time without them):

    DSH_KEYSTORE          path to the .jks/.keystore, outside the repository
    DSH_KEY_ALIAS         key alias
    DSH_KEYSTORE_PASSWORD store password
    DSH_KEY_PASSWORD      key password

  The debug key is never used for release: such an "update" would install over
  this root-enabled app for anyone who holds ~/.android/debug.keystore. How to
  generate the key and where to keep it - docs/BUILD.md.

  After a successful build the script verifies the APK (size, sha256,
  versionCode/versionName against version.properties), verifies rootfs.bin and
  proot-aarch64.bin against assets/bootstrap/manifest.json and writes
  build-info.json next to the APK. rootfs.bin is not tracked by git, so a fresh
  clone fails here with instructions instead of shipping a runtime-less APK.
#>
param(
    [string]$Task = "assembleDebug",
    [switch]$Offline,
    [string]$Sdk = "$env:LOCALAPPDATA\Android\Sdk",
    [string]$JavaHome = "",
    # Escape hatch for a machine without the wrapper: explicit path to
    # gradle.bat. Normal builds must go through gradlew.bat.
    [string]$GradleBin = "",
    # Optional reproducibility check: fail if the built APK has another sha256.
    [string]$ExpectSha256 = ""
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$startedAt = Get-Date

# AGP refuses a project path with non-ASCII characters (this checkout lives
# under C:\Users\Пользователь\...). Build through an ASCII junction instead of
# copying. The junction is revalidated on every run: a stale link left over from
# another checkout would silently build the wrong tree.
$buildRoot = $root
# Also needed when the script is started *through* the junction: $root is ASCII then, so
# the branch below does not run, and Get-AsciiGradleHome still uses this as its base.
$asciiBase = "C:\dsh-build"
if ($root -match '[^\x00-\x7F]') {
    $asciiLink = Join-Path $asciiBase "mobile"
    if (-not (Test-Path -LiteralPath $asciiBase)) {
        try { New-Item -ItemType Directory -Force -Path $asciiBase | Out-Null }
        catch { throw "cannot create ASCII build dir $asciiBase : $($_.Exception.Message)" }
    }

    function Get-JunctionTarget([string]$path) {
        $item = Get-Item -LiteralPath $path -Force -ErrorAction SilentlyContinue
        if (-not $item) { return $null }
        if (-not ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { return $null }
        $target = $item.Target
        if ($target -is [array]) { $target = $target[0] }
        if (-not $target) { return $null }
        return [IO.Path]::GetFullPath($target).TrimEnd('\')
    }

    $rootFull = [IO.Path]::GetFullPath($root).TrimEnd('\')
    $linkOk = ((Get-JunctionTarget $asciiLink) -eq $rootFull)
    if (-not $linkOk) {
        $stale = Get-JunctionTarget $asciiLink
        if ($stale) { Write-Host "path   : junction points to $stale, recreating for $root" }
        if (Test-Path -LiteralPath $asciiLink) {
            # rmdir removes a junction itself; Remove-Item would recurse into the target.
            cmd.exe /c rmdir "`"$asciiLink`"" | Out-Null
            if (Test-Path -LiteralPath $asciiLink) { throw "cannot remove stale junction $asciiLink" }
        }
        cmd.exe /c mklink /J "`"$asciiLink`"" "`"$root`"" | Out-Null
        if (-not (Test-Path -LiteralPath $asciiLink)) {
            throw "cannot create junction $asciiLink -> $root (mklink /J failed; it needs no admin rights but is not allowed on network shares)"
        }
        if ((Get-JunctionTarget $asciiLink) -ne $rootFull) { throw "junction verification failed: $asciiLink does not point to $root" }
    }
    $buildRoot = $asciiLink
    Write-Host "path   : non-ASCII project path, building through $asciiLink"
}

function Find-JavaHome([string]$prefer) {
    if ($prefer) {
        if (Test-Path (Join-Path $prefer "bin\javac.exe")) { return $prefer }
        throw "not a JDK (no bin\javac.exe): $prefer"
    }
    $jdks = Join-Path $env:USERPROFILE ".gradle\jdks"
    $cands = @()
    if (Test-Path $jdks) {
        foreach ($d in Get-ChildItem $jdks -Directory) {
            if (Test-Path (Join-Path $d.FullName "bin\javac.exe")) { $cands += $d.FullName }
        }
    }
    if (-not $cands) {
        throw "no JDK with javac found under $jdks; install JDK 21 or pass -JavaHome"
    }
    # AGP 8.11 runs on JDK 17-21 only. Prefer 21; never fall back to the 25 JBR.
    $j21 = $cands | Where-Object { $_ -match '21' } | Select-Object -First 1
    if ($j21) { return $j21 }
    throw ("no JDK 21 under {0}; found: {1}. AGP 8.11 does not support JDK 25 " +
        "(the Android Studio JBR is not used). Pass -JavaHome.") -f $jdks, ($cands -join ", ")
}

if (-not (Test-Path $Sdk)) { throw "Android SDK not found at $Sdk (pass -Sdk or set ANDROID_HOME)" }
$platform36 = Join-Path $Sdk "platforms\android-36"
if (-not (Test-Path $platform36)) {
    throw "Android SDK platform 36 is required (compileSdk = 36) but missing: $platform36. Install it with sdkmanager `"platforms;android-36`"."
}

$env:JAVA_HOME = Find-JavaHome $JavaHome
$env:ANDROID_HOME = $Sdk
$env:ANDROID_SDK_ROOT = $Sdk
$env:PATH = "$($env:JAVA_HOME)\bin;$env:PATH"

# Gradle copies PATH into the test worker's -Djava.library.path without escaping it.
# One stray double quote or trailing space in an inherited PATH entry splits that
# argument: the JVM then reads the rest of PATH as its main class and every test dies
# with "Could not find or load main class ;C:\Users\...".
$env:PATH = (($env:PATH -split ';') |
    Where-Object { $_ -ne '' } |
    ForEach-Object { $_.Trim().Trim('"') }) -join ';'

# The test worker classpath travels in an @argfile parked under GRADLE_USER_HOME, and the
# worker JVM decodes that file with the *native* code page (Cp1251 here). A non-ASCII home
# (C:\Users\Пользователь\.gradle) therefore decodes into garbage and every test dies with
# "Could not find or load main class GradleWorkerMain". A junction gives Gradle the very
# same files through an ASCII path; Gradle keeps the junction name in the argfile.
function Get-AsciiGradleHome([string]$gradleHome) {
    if (-not $gradleHome) { $gradleHome = Join-Path $env:USERPROFILE ".gradle" }
    if ($gradleHome -notmatch '[^\x00-\x7F]') { return $gradleHome }
    if (-not (Test-Path -LiteralPath $gradleHome)) { return $gradleHome }
    $link = Join-Path $asciiBase "gradle-home"
    if (-not (Test-Path -LiteralPath $link)) {
        # mklink /J needs no administrator rights, unlike /D.
        $created = cmd /c mklink /J $link $gradleHome 2>&1
        if ($LASTEXITCODE -ne 0) {
            Write-Warning "cannot create junction ${link} -> ${gradleHome}: $created"
            return $gradleHome
        }
    }
    $linkTarget = (Get-Item -LiteralPath $link -Force).Target
    if (-not $linkTarget) { return $gradleHome }
    $same = (Resolve-Path -LiteralPath ([string]$linkTarget)).Path -eq (Resolve-Path -LiteralPath $gradleHome).Path
    if (-not $same) {
        Write-Warning "${link} points at ${linkTarget}, not ${gradleHome}; using the original path"
        return $gradleHome
    }
    return $link
}
$env:GRADLE_USER_HOME = Get-AsciiGradleHome $env:GRADLE_USER_HOME

# The wrapper is checked in; do not scan ~/.gradle/wrapper/dists for a binary.
if ($GradleBin) {
    if (-not (Test-Path $GradleBin)) { throw "-GradleBin not found: $GradleBin" }
    $gradleExe = (Get-Item $GradleBin).FullName
    $gradleOrigin = "explicit -GradleBin override"
} else {
    $gradlew = Join-Path $buildRoot "gradlew.bat"
    $wrapperJar = Join-Path $buildRoot "gradle\wrapper\gradle-wrapper.jar"
    if (-not (Test-Path $gradlew)) { throw "Gradle wrapper missing: $gradlew (expected gradlew, gradlew.bat, gradle\wrapper\gradle-wrapper.jar)" }
    if (-not (Test-Path $wrapperJar)) { throw "Gradle wrapper jar missing: $wrapperJar" }
    $gradleExe = $gradlew
    $gradleOrigin = "wrapper (gradle\wrapper\gradle-wrapper.properties)"
}

$tasks = @($Task -split '\s+' | Where-Object { $_ -ne "" })
if ($tasks.Count -eq 0) { throw "-Task is empty" }

# ------------------------------------------------------------ release gate --
# `assembleDebug` is the supported path and keeps the local debug key. A release
# build is allowed only with a real key in the environment: without it Gradle
# would refuse at configuration time anyway (app/build.gradle.kts), and the one
# thing that must never happen is an unsigned or debug-signed release, because
# either installs silently over the root-enabled app.
$signingVars = @("DSH_KEYSTORE", "DSH_KEY_ALIAS", "DSH_KEYSTORE_PASSWORD", "DSH_KEY_PASSWORD")
$releaseTasks = @($tasks | Where-Object { $_ -match 'release' })
if ($releaseTasks.Count -gt 0) {
    $missing = @($signingVars | Where-Object { [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($_)) })
    if ($missing.Count -gt 0) {
        throw ("refusing Gradle task '" + ($releaseTasks -join " ") + "': release signing is not configured (missing " +
            ($missing -join ", ") + "). assembleRelease needs a keystore outside the repository - set " +
            "DSH_KEYSTORE (path), DSH_KEY_ALIAS, DSH_KEYSTORE_PASSWORD, DSH_KEY_PASSWORD; see docs/BUILD.md. " +
            "The debug key is never used for release. The shipped variant is `debug`: assembleDebug.")
    }
    if (-not (Test-Path -LiteralPath $env:DSH_KEYSTORE)) {
        throw "DSH_KEYSTORE points at $($env:DSH_KEYSTORE), which does not exist"
    }
    Write-Host "signing: release keystore $($env:DSH_KEYSTORE) (alias $($env:DSH_KEY_ALIAS))"
} else {
    Write-Host "signing: debug key (assembleDebug)"
}

# ------------------------------------------------------- runtime image gate --
# rootfs.bin is deliberately not tracked by git (145 MB): a fresh clone can run
# Gradle, but the APK would ship without the runtime and every launch would fail
# on the device. Verify both assets against manifest.json *before* the build and
# stop with the fix instead of producing a runtime-less APK.
$bootstrapDir = Join-Path $root "app\src\main\assets\bootstrap"
$manifestPath = Join-Path $bootstrapDir "manifest.json"
if (-not (Test-Path -LiteralPath $manifestPath)) {
    throw "bootstrap manifest not found: $manifestPath (the assets/bootstrap payload is missing entirely)"
}
$manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
$assetProblems = @()
foreach ($a in @($manifest.rootfs, $manifest.proot)) {
    $assetPath = Join-Path $bootstrapDir ([string]$a.file)
    if (-not (Test-Path -LiteralPath $assetPath)) {
        $assetProblems += ("$($a.file) is missing, but manifest.json expects $($a.bytes) bytes. " +
            "The image is not in git: build it with scripts\build-bundle.ps1, or copy it from a delivery, " +
            "then rebuild with -Task `"clean assembleDebug`".")
        continue
    }
    $assetItem = Get-Item -LiteralPath $assetPath
    if ($assetItem.Length -ne [int64]$a.bytes) {
        $assetProblems += "$($a.file): $($assetItem.Length) bytes on disk, manifest says $($a.bytes)"
    }
    $assetSha = (Get-FileHash -LiteralPath $assetPath -Algorithm SHA256).Hash.ToLower()
    if ($assetSha -ne ([string]$a.sha256).ToLower()) {
        $assetProblems += "$($a.file): sha256 $assetSha does not match manifest $($a.sha256)"
    }
}
if ($assetProblems.Count -gt 0) {
    Write-Host "assets/bootstrap does not match manifest.json:" -ForegroundColor Red
    foreach ($p in $assetProblems) { Write-Host "  - $p" -ForegroundColor Red }
    throw "refusing to build: the runtime image is missing or does not match manifest.json (see docs/BUILD.md)"
}
Write-Host "assets : rootfs.bin + proot-aarch64.bin match manifest.json"

# Version expectations come from version.properties; the APK is checked against
# them after the build so a forgotten versionCode bump cannot ship quietly.
$vp = @{}
foreach ($line in Get-Content -LiteralPath (Join-Path $root "version.properties")) {
    if ($line -match '^\s*([A-Za-z0-9_.]+)\s*=\s*(.+?)\s*$') { $vp[$matches[1]] = $matches[2] }
}
if (-not $vp.ContainsKey("versionCode") -or -not $vp.ContainsKey("versionName")) {
    throw "version.properties has no versionCode/versionName (the build would not know what it produces)"
}

$gradleArgs = @("-p", $buildRoot) + $tasks + @("--console=plain", "--no-daemon")
if ($Offline) { $gradleArgs += "--offline" }

Write-Host "gradle : $gradleExe  [$gradleOrigin]"
Write-Host "java   : $env:JAVA_HOME"
Write-Host "sdk    : $Sdk"
Write-Host "tasks  : $($tasks -join ' ')"

$log = Join-Path $root "build-last.log"
if (Test-Path -LiteralPath $log) { Remove-Item -LiteralPath $log -Force }

# cmd.exe writes its redirect target in the console code page, so a Cyrillic project path
# turns into "The filename, directory name, or volume label syntax is incorrect." The raw
# output therefore goes to the ASCII junction first and is copied to the project after.
$rawLog = Join-Path $buildRoot ("raw-build-{0}.log" -f $startedAt.ToString("yyyyMMdd-HHmmss"))
if (Test-Path -LiteralPath $rawLog) { Remove-Item -LiteralPath $rawLog -Force }

# PowerShell 5.1 turns native stderr into terminating ErrorRecords under
# $ErrorActionPreference=Stop, and Gradle writes almost everything to stderr.
# Route the whole invocation through a generated .cmd file instead of pipelines.
$quotedArgs = ($gradleArgs | ForEach-Object { '"' + ($_ -replace '"', '""') + '"' }) -join " "
$runner = Join-Path $buildRoot ("dsh-gradle-{0}.cmd" -f ([guid]::NewGuid().ToString("N")))
$lines = @(
    "@echo off",
    "call `"$gradleExe`" $quotedArgs > `"$rawLog`" 2>&1",
    "exit /b %ERRORLEVEL%"
)
[IO.File]::WriteAllLines($runner, $lines, (New-Object System.Text.ASCIIEncoding))
Push-Location $buildRoot
try {
    & cmd.exe /c "`"$runner`""
    $code = $LASTEXITCODE
} finally {
    Pop-Location
    Remove-Item -LiteralPath $runner -Force -ErrorAction SilentlyContinue
}
if (Test-Path -LiteralPath $rawLog) {
    Copy-Item -LiteralPath $rawLog -Destination $log -Force
    Remove-Item -LiteralPath $rawLog -Force -ErrorAction SilentlyContinue
}

# build-last.log is overwritten on every run; build-logs\ keeps the history.
$logDir = Join-Path $root "build-logs"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$history = Join-Path $logDir ("build-{0}.log" -f $startedAt.ToString("yyyyMMdd-HHmmss"))
if (Test-Path -LiteralPath $log) {
    Copy-Item -LiteralPath $log -Destination $history -Force
    $header = @(
        "build   : dsh-mobile APK",
        "started : $($startedAt.ToString('yyyy-MM-dd HH:mm:ss'))",
        "project : $root",
        "via     : $buildRoot",
        "gradle  : $gradleExe  ($gradleOrigin)",
        "java    : $env:JAVA_HOME",
        "sdk     : $Sdk",
        "tasks   : $($tasks -join ' ')",
        "command : $gradleExe $($gradleArgs -join ' ')",
        ""
    ) -join "`r`n"
    $body = Get-Content -LiteralPath $log -Raw -ErrorAction SilentlyContinue
    if ($null -eq $body) { $body = "" }
    Set-Content -LiteralPath $log -Value ($header + "`r`n" + $body) -Encoding UTF8
    Copy-Item -LiteralPath $log -Destination $history -Force
}

Get-Content -LiteralPath $log -Tail 30 -ErrorAction SilentlyContinue | Write-Host

if ($code -ne 0) {
    Write-Host ""
    Write-Host "gradle failed (exit $code). full log: $log" -ForegroundColor Red
    Write-Host "history: $history" -ForegroundColor Red
    exit $code
}

# ---------------------------------------------------------------- APK check --
$apkRoot = Join-Path $root "app\build\outputs\apk"
$apk = Get-ChildItem -LiteralPath $apkRoot -Recurse -Filter *.apk -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $apk) {
    # A tests-only invocation (`-Task testDebugUnitTest`) produces no APK and must
    # not be reported as a failure; an assemble/install task must.
    $apkTasks = @($tasks | Where-Object { $_ -match '^(assemble|bundle|install|package)' })
    if ($apkTasks.Count -eq 0) {
        Write-Host "gradle succeeded; no APK task was requested, nothing to verify: $($tasks -join ' ')"
        exit 0
    }
    Write-Host "build finished but no APK found under $apkRoot" -ForegroundColor Red
    exit 1
}

$versionCode = "?"
$versionName = "?"
$applicationId = "?"
$meta = Join-Path $apk.Directory.FullName "output-metadata.json"
if (Test-Path -LiteralPath $meta) {
    try {
        $j = Get-Content -LiteralPath $meta -Raw | ConvertFrom-Json
        if ($j.applicationId) { $applicationId = $j.applicationId }
        if ($j.elements -and $j.elements.Count -gt 0) {
            $versionCode = $j.elements[0].versionCode
            $versionName = $j.elements[0].versionName
        }
    } catch {
        Write-Host "warning: cannot parse $meta : $($_.Exception.Message)" -ForegroundColor Yellow
    }
}
$sha = (Get-FileHash -LiteralPath $apk.FullName -Algorithm SHA256).Hash.ToLower()
$mib = [math]::Round($apk.Length / 1MB, 1)

$summary = @(
    "",
    "APK     : $($apk.FullName)",
    "package : $applicationId",
    "version : $versionName (versionCode $versionCode)",
    "bytes   : $($apk.Length) ($mib MiB)",
    "sha256  : $sha",
    "built   : $($apk.LastWriteTime.ToString('yyyy-MM-dd HH:mm:ss'))"
) -join "`r`n"
Write-Host ""
Write-Host $summary -ForegroundColor Green
if (Test-Path -LiteralPath $log) { Add-Content -LiteralPath $log -Value $summary -Encoding UTF8 }
if (Test-Path -LiteralPath $history) { Add-Content -LiteralPath $history -Value $summary -Encoding UTF8 }

if ($apk.Length -le 0) {
    Write-Host "APK is empty" -ForegroundColor Red
    exit 1
}

# Version check: the APK must carry exactly what version.properties says. A
# forgotten versionCode bump is otherwise only noticed on the device, where the
# installer refuses the update.
if (([string]$versionCode) -ne ([string]$vp["versionCode"]) -or ([string]$versionName) -ne ([string]$vp["versionName"])) {
    Write-Host "version mismatch: APK is $versionName ($versionCode), version.properties says $($vp['versionName']) ($($vp['versionCode']))" -ForegroundColor Red
    exit 1
}
Write-Host "version : matches version.properties ($($vp['versionName']) / $($vp['versionCode']))" -ForegroundColor Green

if ($apk.Length -gt 200MB) {
    Write-Host ("warning: APK is {0} MB (> 200 MB). After replacing assets/bootstrap rebuild with " +
        "-Task `"clean assembleDebug`": incremental packaging keeps dead zip entries.") -f [math]::Round($apk.Length / 1MB, 0) -ForegroundColor Yellow
}
if ($ExpectSha256) {
    $want = $ExpectSha256.ToLower().Trim()
    if ($sha -ne $want) {
        Write-Host "sha256 mismatch: expected $want, got $sha" -ForegroundColor Red
        exit 2
    }
    Write-Host "sha256 matches -ExpectSha256" -ForegroundColor Green
}

# ---------------------------------------------------------- build-info.json --
# Machine-readable record of what this build produced, written next to the APK.
# It replaces the hand-maintained numeric tables in README.md and docs/BUILD.md:
# those drifted silently every time the image, the toolchain or the assets moved,
# and the review had to check them by hand (P3). Numbers now come from the build.
function Get-GradleWrapperVersion {
    $props = Join-Path $root "gradle\wrapper\gradle-wrapper.properties"
    if (-not (Test-Path -LiteralPath $props)) { return "" }
    $line = (Select-String -LiteralPath $props -Pattern '^\s*distributionUrl\s*=' | Select-Object -First 1).Line
    if (-not $line) { return "" }
    $url = $line -replace '^\s*distributionUrl\s*=\s*', '' -replace '\\:', ':'
    # gradle-8.13-bin.zip -> 8.13 (the "-bin" suffix is the distribution type, not a version)
    if ($url -match 'gradle-([0-9]+(?:\.[0-9]+)+)') { return $matches[1] }
    return ""
}

function Get-PluginVersion([string]$pluginId) {
    $buildFile = Join-Path $root "build.gradle.kts"
    if (-not (Test-Path -LiteralPath $buildFile)) { return "" }
    $text = Get-Content -LiteralPath $buildFile -Raw
    # Matches:  id("com.android.application") version "8.11.0" apply false
    $pattern = [regex]::Escape($pluginId) + '"?\)\s*version\s*"([^"]+)"'
    $m = [regex]::Match($text, $pattern)
    if ($m.Success) { return $m.Groups[1].Value }
    return ""
}

function Get-AndroidSdkValue([string]$name) {
    $appBuild = Join-Path $root "app\build.gradle.kts"
    if (-not (Test-Path -LiteralPath $appBuild)) { return $null }
    $text = Get-Content -LiteralPath $appBuild -Raw
    $m = [regex]::Match($text, "(?m)^\s*" + [regex]::Escape($name) + "\s*=\s*([0-9]+)")
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return $null
}

function Get-JavaVersion([string]$javaHome) {
    $release = Join-Path $javaHome "release"
    if (Test-Path -LiteralPath $release) {
        $line = (Select-String -LiteralPath $release -Pattern '^JAVA_VERSION=' | Select-Object -First 1).Line
        if ($line) { return ($line -replace '^JAVA_VERSION="?', '' -replace '"?\s*$', '') }
    }
    return ""
}

$assetInfo = [ordered]@{}
foreach ($a in @($manifest.rootfs, $manifest.proot)) {
    $entry = [ordered]@{
        file   = [string]$a.file
        bytes  = [int64]$a.bytes
        sha256 = ([string]$a.sha256).ToLower()
    }
    if ($a.PSObject.Properties.Name -contains "unpackedBytes" -and $a.unpackedBytes) {
        $entry["unpackedBytes"] = [int64]$a.unpackedBytes
    }
    $assetInfo[[string]$a.file] = $entry
}

$buildInfo = [ordered]@{
    builtAt       = $startedAt.ToString("o")
    apk           = [ordered]@{
        file          = $apk.Name
        path          = $apk.FullName.Substring($root.Length).TrimStart('\') -replace '\\', '/'
        bytes         = [int64]$apk.Length
        mib           = $mib
        sha256        = $sha
        lastWriteTime = $apk.LastWriteTime.ToString("o")
    }
    package       = $applicationId
    versionName   = [string]$versionName
    versionCode   = [string]$versionCode
    variants      = [ordered]@{
        requested = $tasks -join ' '
        variant   = if ($apk.FullName -match '\\release\\') { "release" } else { "debug" }
    }
    assets        = $assetInfo
    runtime       = [ordered]@{
        dshVersion       = [string]$vp["dshVersion"]
        nodeVersion      = [string]$vp["nodeVersion"]
        pnpmVersion      = [string]$manifest.pnpmVersion
        imageFormat      = $manifest.format
        imageArch        = [string]$manifest.arch
        imageProotFile   = [string]$manifest.proot.file
        imageRootfsBytes = [int64]$manifest.rootfs.bytes
    }
    toolchain     = [ordered]@{
        javaHome    = $env:JAVA_HOME
        javaVersion = Get-JavaVersion $env:JAVA_HOME
        gradle      = Get-GradleWrapperVersion
        agp         = Get-PluginVersion "com.android.application"
        kotlin      = Get-PluginVersion "org.jetbrains.kotlin.android"
        compileSdk  = Get-AndroidSdkValue "compileSdk"
        minSdk      = Get-AndroidSdkValue "minSdk"
        targetSdk   = Get-AndroidSdkValue "targetSdk"
        sdkRoot     = $Sdk
    }
    gradleCommand = "$gradleExe $($gradleArgs -join ' ')"
    log           = "build-logs/" + $history.Split('\')[-1]
}

$infoPath = Join-Path $apk.Directory.FullName "build-info.json"
($buildInfo | ConvertTo-Json -Depth 6) | Set-Content -LiteralPath $infoPath -Encoding UTF8
Write-Host "info    : $infoPath" -ForegroundColor Green
if (Test-Path -LiteralPath $log) { Add-Content -LiteralPath $log -Value "info    : $infoPath" -Encoding UTF8 }

exit 0