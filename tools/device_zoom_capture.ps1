param(
    [double[]]$Targets = @(0.6, 0.7, 0.8),
    [string]$OutputDir = ".tmp_shots/zoom-capture",
    [string]$Prefix = "shot",
    [string]$Device = "95c2d261",
    [double]$InitialZoom = 0,
    # The zoom bar snaps its displayed 0.1x stops a little away from the raw ratio (1.0x reports about 0.98x).
    [double]$Tolerance = 0.045,
    [int]$MaxAdjust = 10,
    # Keep the synthetic two-finger gesture inside the live viewfinder. Near the bottom controls, a small pinch can be
    # consumed by a focus / toolbar gesture and leave the zoom ratio unchanged.
    [double]$PinchCenterY = 900,
    [double]$PinchBaseDistance = 400,
    [int]$CaptureTimeoutSeconds = 12,
    # Let AE, AF and the preview LMT settle after the pinch before pressing the shutter.
    [int]$SettleMilliseconds = 2000,
    # The JPEG file appears before the deferred main-image LMT bake. Wait for its capture log instead of
    # cutting the log at the thumbnail stage.
    [int]$ProcessWaitMilliseconds = 5000
)

$ErrorActionPreference = "Stop"
$pinch = Join-Path $PSScriptRoot "device_pinch.ps1"
$cameraDir = "/sdcard/DCIM/Camera"
$shutterX = 540
$shutterY = 1938

New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$csv = Join-Path $OutputDir "$Prefix-sweep.csv"
if (Test-Path -LiteralPath $csv) {
    Remove-Item -LiteralPath $csv -Force
}

function Invoke-Adb {
    param([string[]]$CommandArgs)
    & adb -s $Device @CommandArgs
}

function Get-LatestZoom {
    $lines = Invoke-Adb @("logcat", "-d", "-v", "brief") |
        Select-String -Pattern 'SoftLight: zoom ([0-9]+(?:\.[0-9]+)?)x'
    if (-not $lines) {
        return $null
    }
    $match = [regex]::Match($lines[-1].Line, 'SoftLight: zoom ([0-9]+(?:\.[0-9]+)?)x')
    if (-not $match.Success) {
        return $null
    }
    return [double]::Parse($match.Groups[1].Value, [Globalization.CultureInfo]::InvariantCulture)
}

function Set-ZoomTarget {
    param(
        [double]$Target,
        [double]$Current
    )
    $last = $Current
    for ($attempt = 1; $attempt -le $MaxAdjust; $attempt++) {
        if ([Math]::Abs($Target - $last) -le $Tolerance) {
            return $last
        }
        $zoomRatio = $Target / $last
        if ($zoomRatio -gt 1.0) {
            $startDistance = $PinchBaseDistance
            # The view slightly damps the finger ratio; 0.85 converts a desired zoom ratio into a finger ratio.
            $fingerRatio = [Math]::Pow($zoomRatio, 1.0 / 0.85)
            $fingerRatio = [Math]::Min(2.35, [Math]::Max(1.04, $fingerRatio))
            $endDistance = $startDistance * $fingerRatio
        } else {
            $startDistance = $PinchBaseDistance
            $fingerRatio = [Math]::Pow($zoomRatio, 1.0 / 0.85)
            $fingerRatio = [Math]::Min(0.96, [Math]::Max(0.28, $fingerRatio))
            $endDistance = $startDistance * $fingerRatio
        }
        Write-Host ("{0:0.0}x: adjust {1:0.000}x -> target from {2:0.000}x, pinch {3:0}->{4:0}" -f `
            $Target, $Target, $last, $startDistance, $endDistance)
        & $pinch -Device $Device -CenterY $PinchCenterY -StartDistance $startDistance -EndDistance $endDistance `
            -Steps 20 -StepDelayMs 16
        Start-Sleep -Milliseconds 900
        $next = Get-LatestZoom
        if ($null -eq $next) {
            # A touch that lands during a focus pulse can be swallowed. The camera reports the next accepted gesture.
            Start-Sleep -Milliseconds 350
            continue
        }
        if ([Math]::Abs($next - $last) -lt 0.003) {
            Start-Sleep -Milliseconds 350
            continue
        }
        $last = $next
    }
    if ([Math]::Abs($Target - $last) -gt $Tolerance) {
        throw ("The zoom gesture did not move from {0:0.000}x toward {1:0.0}x (last {2:0.000}x)" -f `
            $Current, $Target, $last)
    }
    return $last
}

function Get-NewestPhoto {
    $name = Invoke-Adb @("shell", "ls", "-t", $cameraDir) | Select-Object -First 1
    return "$name".Trim()
}

Invoke-Adb @("shell", "svc", "power", "stayon", "true") | Out-Null
$current = if ($InitialZoom -gt 0) { $InitialZoom } else { Get-LatestZoom }
if ($null -eq $current) { throw "No initial zoom; pass -InitialZoom" }

foreach ($target in $Targets) {
    Invoke-Adb @("logcat", "-c") | Out-Null
    $actual = Set-ZoomTarget -Target $target -Current $current
    if ([Math]::Abs($target - $actual) -gt $Tolerance) {
        throw ("Zoom did not settle at {0:0.0}x: final {1:0.000}x" -f $target, $actual)
    }

    Start-Sleep -Milliseconds $SettleMilliseconds
    $before = Get-NewestPhoto
    Invoke-Adb @("shell", "input", "tap", "$shutterX", "$shutterY") | Out-Null
    $photo = $null
    $deadline = [DateTime]::UtcNow.AddSeconds($CaptureTimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 350
        $candidate = Get-NewestPhoto
        if ($candidate -and $candidate -ne $before) {
            $photo = $candidate
            break
        }
    }
    if (-not $photo) {
        throw ("No photo appeared for {0:0.0}x (last $before)" -f $target)
    }
    Start-Sleep -Milliseconds $ProcessWaitMilliseconds

    $stem = "{0}_{1:0.0}" -f $Prefix, $target
    $localPhoto = Join-Path $OutputDir ($stem + ".jpg")
    $localLog = Join-Path $OutputDir ($stem + ".log")
    Invoke-Adb @("pull", "$cameraDir/$photo", $localPhoto) | Out-Null
    Invoke-Adb @("logcat", "-d", "-v", "time") |
        Select-String -Pattern 'SoftLight: zoom|LeicaCapture|MasterColor|AWB|ProProc|LUT|bake|APSCaptureManager|ApsAdapter|APS_CORE|hybridraw' |
        ForEach-Object { $_.Line } |
        Set-Content -LiteralPath $localLog -Encoding utf8

    [pscustomobject]@{
        request = $target
        actual = $actual
        photo = $photo
        local = $localPhoto
        log = $localLog
    } | Export-Csv -LiteralPath $csv -NoTypeInformation -Append -Encoding utf8

    Write-Host ("{0:0.0}x actual {1:0.000}x -> {2}" -f $target, $actual, $photo)
    $current = $actual
}
