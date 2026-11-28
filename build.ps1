$ErrorActionPreference = 'Stop'
$project = $PSScriptRoot
$python = if ($env:OMNICAM_PYTHON) { $env:OMNICAM_PYTHON } else { 'python' }
$version = ((Get-Content (Join-Path $project 'module/module.prop') | Where-Object { $_ -like 'version=*' }) -replace '^version=', '').Trim() -replace ' ', '-'
$sdkProperties = Join-Path $project 'local.properties'
if (-not (Test-Path -LiteralPath $sdkProperties)) {
    if (-not $env:ANDROID_HOME) { throw 'Set ANDROID_HOME or create local.properties with sdk.dir.' }
    Set-Content -LiteralPath $sdkProperties -Encoding utf8NoBOM -Value ('sdk.dir=' + $env:ANDROID_HOME.Replace('\', '/'))
}
$drive = (70..90 | ForEach-Object { [char]$_ } | Where-Object { -not (Test-Path "$($_):\") } | Select-Object -Last 1)
if (-not $drive) { throw 'No free drive letter for the Android build.' }
subst "$($drive):" $project
if ($LASTEXITCODE -ne 0) { throw 'Unable to map the build directory.' }
try {
    Push-Location "$($drive):\"
    try {
        & .\gradlew.bat :app:assembleRelease --console=plain
        if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed.' }
    } finally { Pop-Location }
} finally { subst "$($drive):" /D }

# Gradle only signs when it has both the key file and its password; without them the APK is unsigned.
$gradleSigned = $false
if ($env:OMNICAM_KEYSTORE) {
    $gradleSigned = Test-Path -LiteralPath $env:OMNICAM_KEYSTORE
} elseif (Test-Path -LiteralPath (Join-Path $project 'port.keystore')) {
    $gradleSigned = $true
}

$outputs = Join-Path $project 'app/build/outputs/apk/release'
if ($gradleSigned) {
    $built = Join-Path $outputs 'app-release.apk'
} else {
    $built = Join-Path $outputs 'app-release-unsigned.apk'
}
if (-not (Test-Path -LiteralPath $built)) { throw "Missing output: $built" }

if (-not $gradleSigned) {
    # No release key on this machine. Sign with the Android debug key anyway so the module zip stays
    # installable: every build of this package installed so far uses it, and `pm install -r` then
    # upgrades in place instead of failing on a signature mismatch.
    $debugKey = Join-Path $env:USERPROFILE '.android\debug.keystore'
    if (-not (Test-Path -LiteralPath $debugKey)) {
        throw "Unsigned APK: $built. Set OMNICAM_KEYSTORE to a keystore to produce a signed module."
    }
    $sdkDir = ((Get-Content -LiteralPath $sdkProperties | Where-Object { $_ -like 'sdk.dir=*' }) -replace '^sdk.dir=', '').Trim()
    $buildTools = Get-ChildItem -LiteralPath (Join-Path $sdkDir 'build-tools') -Directory |
        Sort-Object { [version]($_.Name) } | Select-Object -Last 1
    $apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
    $staged = Join-Path $env:TEMP "omnicam-$version-debug.apk"
    if (Test-Path -LiteralPath $staged) { Remove-Item -LiteralPath $staged -Force }
    # apksigner writes its JVM warnings ("A restricted method in java.lang.System has been called")
    # to stderr. Under $ErrorActionPreference = 'Stop' PowerShell 5.1 turns any native stderr line
    # into a terminating NativeCommandError, so the build died here even though signing succeeded.
    # Keep the preference relaxed for this call only and judge it by the exit code.
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $apksigner sign --ks $debugKey --ks-pass pass:android --key-pass pass:android `
        --ks-key-alias androiddebugkey --out $staged $built
    $signExit = $LASTEXITCODE
    $ErrorActionPreference = $previousPreference
    if ($signExit -ne 0) { throw 'apksigner failed.' }
    Write-Warning 'Signed with the Android debug key (~/.android/debug.keystore). Set OMNICAM_KEYSTORE for a release key.'
    $built = $staged
}

Get-ChildItem -Path (Join-Path $project 'module') -Filter 'omnicam-muse-*.apk' |
    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
Copy-Item -LiteralPath $built -Destination (Join-Path $project "module/omnicam-muse-$version.apk")
& $python (Join-Path $project 'tools/zip_module.py') (Join-Path $project 'module') (Join-Path $project "OmniCam-$version-KSU.zip")
if ($LASTEXITCODE -ne 0) { throw 'Module packaging failed.' }
