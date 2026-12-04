# PowerShell - tools/send-prompt.ps1 - type a prompt into the app's composer
# and press send, all coordinates derived from a fresh uiautomator dump.
# Usage: .\tools\send-prompt.ps1 -Serial <device> -Text "call ui_snapshot then reply done"
param(
  [Parameter(Mandatory = $true)][string]$Serial,
  [Parameter(Mandatory = $true)][string]$Text
)

$adb = "C:\Users\aviaa\AppData\Local\Android\Sdk\platform-tools\adb.exe"

function Dump([string]$serial) {
  & $adb -s $serial shell uiautomator dump /sdcard/ui.xml *> $null
  & $adb -s $serial shell cat /sdcard/ui.xml
}

function Send-Key([string]$key) { & $adb -s $Serial shell input keyevent $key }

function Parse-Bounds([string]$b) {
  $m = [regex]::Match($b, '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')
  if (-not $m.Success) { throw "bad bounds: $b" }
  $nums = for ($i = 1; $i -le 4; $i++) { [int]$m.Groups[$i].Value }
  , @($nums[0], $nums[1], $nums[2], $nums[3])
}

function Center([object]$node) {
  $b = Parse-Bounds $node.bounds
  , @([int](($b[0] + $b[2]) / 2), [int](($b[1] + $b[3]) / 2))
}

# The app must be in front with the composer visible.
$focus = (& $adb -s $Serial shell "dumpsys window | grep mCurrentFocus")
if ($focus -notmatch "com.mobileagent") {
  Send-Key "HOME"
  Start-Sleep -Milliseconds 600
  & $adb -s $Serial shell am start -n com.mobileagent/.MainActivity | Out-Null
  Start-Sleep -Seconds 2
}

[xml]$x = Dump $Serial
$field = $x.SelectNodes("//node[@class='android.widget.EditText']") |
  Select-Object -First 1
if (-not $field) { throw "composer field not found on $Serial" }
$c = Center $field
& $adb -s $Serial shell input tap $c[0] $c[1]
Start-Sleep -Milliseconds 700

# input text: %s escapes a space; strip characters the key injector cannot type.
$injectable = $Text -replace '[%]', '' -replace ' ', '%s'
& $adb -s $Serial shell input text $injectable
Start-Sleep -Milliseconds 700

# With the keyboard up the send button moved: re-derive its position.
[xml]$x2 = Dump $Serial
$send = $x2.SelectNodes("//node[@content-desc='Send message']") |
  Select-Object -First 1
if (-not $send) { throw "send button not found on $Serial" }
$s = Center $send
& $adb -s $Serial shell input tap $s[0] $s[1]
Start-Sleep -Milliseconds 400
Send-Key "BACK"   # drop the keyboard so later dumps see the full transcript
Write-Output "sent: $Text"
