$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
# Java build tools write harmless warnings to stderr. PowerShell 7 otherwise promotes those
# records to terminating errors while ErrorActionPreference is Stop.
$PSNativeCommandUseErrorActionPreference = $false

$project = $PSScriptRoot
$moduleDir = Join-Path $project 'module'
$python = if ($env:OMNICAM_PYTHON) { $env:OMNICAM_PYTHON } else { 'python' }

function Read-Property([string] $Path) {
    $values = @{}
    foreach ($line in Get-Content -LiteralPath $Path) {
        if ($line -match '^([^=]+)=(.*)$') {
            $values[$Matches[1]] = $Matches[2]
        }
    }
    return $values
}

function Invoke-Checked([string] $Name, [scriptblock] $Command) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $Command 2>&1 | ForEach-Object { Write-Host $_ }
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    if ($code -ne 0) {
        throw "$Name failed with exit code $code."
    }
}

function Assert-ApkContents([string] $Apk) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::OpenRead($Apk)
    try {
        $names = [System.Collections.Generic.HashSet[string]]::new(
            [System.StringComparer]::Ordinal
        )
        foreach ($entry in $archive.Entries) {
            [void] $names.Add($entry.FullName)
        }
        foreach ($required in @(
            'classes.dex',
            'lib/arm64-v8a/libjiege_native.so',
            'assets/native_init'
        )) {
            if (-not $names.Contains($required)) {
                throw "APK is missing required entry: $required"
            }
        }
    } finally {
        $archive.Dispose()
    }
}

$props = Read-Property (Join-Path $moduleDir 'module.prop')
$version = [string] $props['version']
$versionCode = [string] $props['versionCode']
if (-not $version -or $versionCode -notmatch '^\d+$') {
    throw 'module.prop must contain a version and a numeric versionCode.'
}
$versionFile = $version -replace '\s+', '-'

$sdkDir = $env:ANDROID_HOME
$sdkProperties = Join-Path $project 'local.properties'
if (-not $sdkDir -and (Test-Path -LiteralPath $sdkProperties)) {
    $sdkDir = ((Get-Content -LiteralPath $sdkProperties | Where-Object { $_ -like 'sdk.dir=*' }) `
        -replace '^sdk.dir=', '').Trim().Replace('\:', ':').Replace('/', '\')
}
if (-not $sdkDir) {
    throw 'Set ANDROID_HOME/ANDROID_SDK_ROOT or create local.properties with sdk.dir.'
}
$buildTools = Get-ChildItem -LiteralPath (Join-Path $sdkDir 'build-tools') -Directory |
    Where-Object { $_.Name -match '^\d+(?:\.\d+)+$' } |
    Sort-Object { [version] $_.Name } -Descending |
    Select-Object -First 1
if (-not $buildTools) {
    throw "No Android build-tools found under $sdkDir."
}
$apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
$aapt2 = Join-Path $buildTools.FullName 'aapt2.exe'
foreach ($tool in @($apksigner, $aapt2)) {
    if (-not (Test-Path -LiteralPath $tool)) {
        throw "Required build tool is missing: $tool"
    }
}

$releaseDir = Join-Path $project 'app/build/outputs/apk/release'
if (Test-Path -LiteralPath $releaseDir) {
    Get-ChildItem -LiteralPath $releaseDir -File |
        Where-Object { $_.Name -like 'app-release*.apk' -or $_.Name -like '*.idsig' } |
        Remove-Item -Force
}

Invoke-Checked 'PKJ110 25MP config regression check' {
    & $python (Join-Path $project 'tools/check_pkj110_25mp_config.py') $project
}

Push-Location $project
try {
    Invoke-Checked 'Gradle release build' {
        & (Join-Path $project 'gradle.ps1') :app:assembleRelease
    }
} finally {
    Pop-Location
}

$outputs = @(
    Get-ChildItem -LiteralPath $releaseDir -File |
        Where-Object { $_.Name -like 'app-release*.apk' }
)
if ($outputs.Count -ne 1) {
    throw "Expected exactly one Gradle release APK, found $($outputs.Count)."
}
$built = $outputs[0].FullName

$previous = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $verifyOutput = @(& $apksigner verify --verbose $built 2>&1)
} finally {
    $ErrorActionPreference = $previous
}
$isSigned = $LASTEXITCODE -eq 0
if (-not $isSigned) {
    $debugKey = Join-Path $env:USERPROFILE '.android/debug.keystore'
    if (-not (Test-Path -LiteralPath $debugKey)) {
        throw "Unsigned APK and no fallback debug keystore: $built"
    }
    $built = Join-Path $releaseDir "omnicam-muse-$versionFile-signed.apk"
    Invoke-Checked 'APK signing with Android debug key' {
        & $apksigner sign --ks $debugKey --ks-key-alias androiddebugkey `
            --ks-pass pass:android --key-pass pass:android `
            --v4-signing-enabled false --out $built $outputs[0].FullName
    }
    Write-Warning 'No release signing key was configured; the APK was signed with the Android debug key.'
}

Invoke-Checked 'APK signature verification' {
    & $apksigner verify --verbose --print-certs $built
}

$badging = (& $aapt2 dump badging $built 2>&1) -join "`n"
if ($LASTEXITCODE -ne 0) {
    throw 'aapt2 could not read the built APK.'
}
$packageMatch = [regex]::Match(
    $badging,
    "package: name='([^']+)' versionCode='([^']+)' versionName='([^']*)'"
)
if (-not $packageMatch.Success) {
    throw 'Could not parse package metadata from the APK.'
}
if ($packageMatch.Groups[1].Value -ne 'local.jiege.camera') {
    throw "Unexpected package: $($packageMatch.Groups[1].Value)"
}
if ($packageMatch.Groups[2].Value -ne $versionCode) {
    throw "APK versionCode $($packageMatch.Groups[2].Value) != module.prop $versionCode"
}
if ($packageMatch.Groups[3].Value -ne $version) {
    throw "APK versionName '$($packageMatch.Groups[3].Value)' != module.prop '$version'"
}
Assert-ApkContents $built

Get-ChildItem -LiteralPath $moduleDir -File |
    Where-Object { $_.Name -like 'omnicam-muse-*.apk' -or $_.Name -like 'omnicam-muse-*.apk.idsig' } |
    Remove-Item -Force
$moduleApk = Join-Path $moduleDir "omnicam-muse-$versionFile.apk"
Copy-Item -LiteralPath $built -Destination $moduleApk

$moduleZip = Join-Path $project "OmniCam-$versionFile-KSU.zip"
& $python (Join-Path $project 'tools/zip_module.py') $moduleDir $moduleZip
if ($LASTEXITCODE -ne 0) {
    throw 'Module packaging or validation failed.'
}

Write-Host ''
Write-Host "Release APK: $built"
Write-Host "Module APK:  $moduleApk"
Write-Host "Module ZIP:  $moduleZip"
