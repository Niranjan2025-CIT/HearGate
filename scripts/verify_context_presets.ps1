param(
    [string]$DeviceId = $(if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { "" }),
    [string]$OutFile = (Join-Path $PSScriptRoot "context_preset_verify.txt")
)

$ErrorActionPreference = "Continue"
$Adb = if ($env:ADB_PATH) { $env:ADB_PATH } else { "adb" }
$Pkg = "com.heargate.app"
$Report = New-Object System.Collections.Generic.List[string]

function Add-Line([string]$Text) {
    $Report.Add($Text)
    Write-Host $Text
}

function Get-PssKb {
    $mem = & $Adb -s $DeviceId shell dumpsys meminfo $Pkg 2>$null
    $hit = $mem | Select-String "TOTAL PSS:\s+(\d+)" | Select-Object -First 1
    if ($hit -and $hit.Matches.Count -gt 0) { return [int]$hit.Matches[0].Groups[1].Value }
    return -1
}

function Get-Logs {
    $raw = & $Adb -s $DeviceId logcat -d -s HearGateLive HearGateAudio HearGateML HG_DIAG 2>$null
    if (-not $raw) { return @() }
    return @($raw | Where-Object { $_ -and ($_ -notmatch "^--------- beginning") })
}

Write-Host "==================================================================" -ForegroundColor Cyan
Write-Host "  HearGate v3.1.0 - Context Mode Preset 2-Min Verification" -ForegroundColor Cyan
Write-Host "==================================================================" -ForegroundColor Cyan

$devList = & $Adb devices 2>$null
if (($devList -join "`n") -notmatch "$DeviceId\s+device") {
    Write-Host "ERROR: Device $DeviceId is not connected/authorized over USB." -ForegroundColor Red
    Write-Host "Fix: Reconnect USB cable, unlock phone, enable USB debugging, or tap Allow." -ForegroundColor Yellow
    $devList | ForEach-Object { Write-Host "  $_" }
    exit 1
}

$startPid = ("$(& $Adb -s $DeviceId shell pidof $Pkg 2>$null)").Trim()
$startPss = Get-PssKb
Add-Line "=== CONTEXT PRESET VERIFY $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ==="
Add-Line ("Start PID: {0} | Start TOTAL PSS: {1} kB ({2} MB)" -f $startPid, $startPss, [math]::Round($startPss/1024.0,1))

Write-Host ""
Write-Host "SETUP: Turn HearGate Listening ON (OFF -> ON once) and start Spotify (~50% vol)." -ForegroundColor Yellow
Read-Host "Press ENTER once Listening is ON and Spotify is playing"

# 1. Rapid 5-chip switch test
& $Adb -s $DeviceId logcat -c
Write-Host ""
Write-Host "[1/4] Rapidly tap ALL 5 chips: Airport -> Rail / Metro -> Road Safety -> Home & Care -> iQOO Gamer." -ForegroundColor Yellow
Read-Host "Press ENTER right after tapping all 5 chips"
$c1 = Get-Logs
$presetLogs = @($c1 | Where-Object { $_ -match "CONTEXT_PRESETS?=|loadMs=" })
$midPss = Get-PssKb
Add-Line ""
Add-Line ("=== [1/4] 5-CHIP SWITCH (PSS={0} kB / {1} MB) ===" -f $midPss, [math]::Round($midPss/1024.0,1))
$presetLogs | ForEach-Object { Add-Line "  $_" }
$reloads = @($c1 | Where-Object { $_ -match "loadMs=" -or $_ -match "hotwordsReload" }).Count
Add-Line "  RECOGNIZER_RELOADS=$reloads (expected 0)"

# 2. 20s Silence
& $Adb -s $DeviceId logcat -c
Write-Host ""
Write-Host "[2/4] Pause Spotify and stay quiet for 20s (checking 0 FP)." -ForegroundColor Yellow
Read-Host "Press ENTER to start 20s silence check"
for ($i = 20; $i -ge 1; $i--) {
    Write-Host -NoNewline ("`r  Silence... {0}s left   " -f $i) -ForegroundColor Green
    Start-Sleep -Seconds 1
}
Write-Host ""
$c2 = Get-Logs
$silFp = @($c2 | Where-Object { $_ -match "matched=true|TRIGGERED" }).Count
Add-Line ""
Add-Line "=== [2/4] 20s SILENCE: FP=$silFp (Gate == 0) ==="
$c2 | Where-Object { $_ -match "ASR_RAW=|TRIGGERED" } | ForEach-Object { Add-Line "  $_" }

# 3. 20s Spotify
& $Adb -s $DeviceId logcat -c
Write-Host ""
Write-Host "[3/4] Play Spotify (~50% vol) for 20s with no speaking (checking <= 1 minor FP)." -ForegroundColor Yellow
Read-Host "Press ENTER to start 20s Spotify check"
for ($i = 20; $i -ge 1; $i--) {
    Write-Host -NoNewline ("`r  Spotify... {0}s left   " -f $i) -ForegroundColor Green
    Start-Sleep -Seconds 1
}
Write-Host ""
$c3 = Get-Logs
$spFp = @($c3 | Where-Object { $_ -match "matched=true|TRIGGERED" }).Count
Add-Line ""
Add-Line "=== [3/4] 20s SPOTIFY: FP=$spFp (Gate <= 1) ==="
$c3 | Where-Object { $_ -match "ASR_RAW=|TRIGGERED" } | ForEach-Object { Add-Line "  $_" }

# 4. Live Airport phrase test
& $Adb -s $DeviceId logcat -c
Write-Host ""
Write-Host "[4/4] Tap the 'Airport' chip, keep Spotify playing, and speak clearly:" -ForegroundColor Yellow
Write-Host "  'Attention dear passengers, final call for boarding gate'" -ForegroundColor White
Read-Host "Press ENTER to start, speak the sentence, then press ENTER"
Write-Host "  Listening..." -ForegroundColor Green
Read-Host "Press ENTER when done (2s tail)"
Start-Sleep -Seconds 2
$c4 = Get-Logs
Add-Line ""
Add-Line "=== [4/4] AIRPORT LIVE TEST ==="
$c4 | Where-Object { $_ -match "CONTEXT_PRESETS?=|ASR_RAW=|requestGentleMix|Playing cue|TRIGGERED" } | ForEach-Object { Add-Line "  $_" }

$endPid = ("$(& $Adb -s $DeviceId shell pidof $Pkg 2>$null)").Trim()
$endPss = Get-PssKb
$maxDec = 0
foreach ($line in @($c1 + $c2 + $c3 + $c4)) {
    if ($line -match "decodeMs=(\d+)") {
        $v = [int]$matches[1]
        if ($v -gt $maxDec) { $maxDec = $v }
    }
}
Add-Line ""
Add-Line "=== SUMMARY ==="
Add-Line ("End PID: {0} (same={1}) | End TOTAL PSS: {2} kB ({3} MB) [Gate <= 460 MB]" -f $endPid, ($startPid -eq $endPid), $endPss, [math]::Round($endPss/1024.0,1))
Add-Line ("Max decodeMs: {0} ms [Gate <= 400 ms] | Recognizer Reloads: {1}" -f $maxDec, $reloads)
Add-Line ("Silence FP: {0} | Spotify FP: {1}" -f $silFp, $spFp)

$Report | Out-File -FilePath $OutFile -Encoding utf8
Write-Host ""
Write-Host "Saved report to: $OutFile" -ForegroundColor Green
