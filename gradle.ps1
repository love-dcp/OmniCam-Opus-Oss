# The one way to run Gradle on this tree. Gradle keys its execution history and incremental state by absolute path, and
# Gradle refuses the non-ASCII project path, so the tree is always built through the same drive letter: a second letter
# for the same tree mixes two histories and yields an APK without the latest classes.
param([Parameter(ValueFromRemainingArguments = $true)][string[]] $GradleArgs)
$ErrorActionPreference = 'Stop'
$drive = 'O'
$project = $PSScriptRoot
foreach ($line in (subst)) {
    if ($line -match '^([A-Z]):\\: => (.+)$' -and $Matches[2].TrimEnd('\') -eq $project.TrimEnd('\') -and $Matches[1] -ne $drive) {
        subst "$($Matches[1]):" /D
    }
}
if (-not (Test-Path "$($drive):\")) {
    subst "$($drive):" $project
    if ($LASTEXITCODE -ne 0) { throw "Unable to map $($drive): to the project." }
} elseif (-not (Test-Path "$($drive):\gradle.ps1")) {
    throw "$($drive): is taken by something else."
}
Push-Location "$($drive):\"
try {
    & .\gradlew.bat --no-watch-fs --console=plain @GradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed.' }
} finally { Pop-Location }
