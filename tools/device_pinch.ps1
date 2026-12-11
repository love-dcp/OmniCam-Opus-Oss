param(
    [double]$CenterX = 540,
    [double]$CenterY = 1050,
    [double]$EndCenterX = [double]::NaN,
    [double]$EndCenterY = [double]::NaN,
    [double]$StartDistance = 300,
    [double]$EndDistance = 500,
    [int]$Steps = 20,
    [int]$StepDelayMs = 15,
    [string]$Device = "95c2d261"
)

$ErrorActionPreference = "Stop"

function Convert-ToRaw {
    param([double]$Pixels, [double]$PixelsSize, [double]$RawSize)
    [int][Math]::Round($Pixels * $RawSize / $PixelsSize)
}

function Event {
    param([int]$Type, [int]$Code, [int]$Value)
    "sendevent /dev/input/event9 $Type $Code $Value"
}

$rawX = { param([double]$Pixels) Convert-ToRaw $Pixels 1080 23040 }
$rawY = { param([double]$Pixels) Convert-ToRaw $Pixels 2376 50688 }
$commands = [System.Collections.Generic.List[string]]::new()

$leftStart = & $rawX ($CenterX - $StartDistance / 2)
$rightStart = & $rawX ($CenterX + $StartDistance / 2)
if ([double]::IsNaN($EndCenterX)) { $EndCenterX = $CenterX }
if ([double]::IsNaN($EndCenterY)) { $EndCenterY = $CenterY }
$leftEnd = & $rawX ($EndCenterX - $EndDistance / 2)
$rightEnd = & $rawX ($EndCenterX + $EndDistance / 2)
$startY = & $rawY $CenterY
$endY = & $rawY $EndCenterY

# Protocol B: the two contact points must exist in the same SYN_REPORT frame.
$commands.Add((Event 3 47 0))
$commands.Add((Event 3 57 10))
$commands.Add((Event 3 53 $leftStart))
$commands.Add((Event 3 54 $startY))
$commands.Add((Event 3 48 5))
$commands.Add((Event 3 58 10))
$commands.Add((Event 3 47 1))
$commands.Add((Event 3 57 11))
$commands.Add((Event 3 53 $rightStart))
$commands.Add((Event 3 54 $startY))
$commands.Add((Event 3 48 5))
$commands.Add((Event 3 58 10))
$commands.Add((Event 1 330 1))
$commands.Add((Event 1 325 1))
$commands.Add((Event 0 0 0))

for ($i = 1; $i -le $Steps; $i++) {
    $t = $i / [double]$Steps
    $left = [int][Math]::Round($leftStart + ($leftEnd - $leftStart) * $t)
    $right = [int][Math]::Round($rightStart + ($rightEnd - $rightStart) * $t)
    $y = [int][Math]::Round($startY + ($endY - $startY) * $t)
    $commands.Add((Event 3 47 0))
    $commands.Add((Event 3 53 $left))
    $commands.Add((Event 3 54 $y))
    $commands.Add((Event 3 47 1))
    $commands.Add((Event 3 53 $right))
    $commands.Add((Event 3 54 $y))
    $commands.Add((Event 0 0 0))
    if ($StepDelayMs -gt 0) {
        $commands.Add("sleep $([Math]::Round($StepDelayMs / 1000.0, 3))")
    }
}

$commands.Add((Event 3 47 0))
$commands.Add((Event 3 57 -1))
$commands.Add((Event 3 47 1))
$commands.Add((Event 3 57 -1))
$commands.Add((Event 1 330 0))
$commands.Add((Event 1 325 0))
$commands.Add((Event 0 0 0))

$remote = $commands -join "; "
& adb -s $Device shell "su -c '$remote'"
