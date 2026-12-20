param(
    [string]$DeviceId = $(if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { "" }),
    [string]$OutFile = (Join-Path $PSScriptRoot "final_demo_test.txt")
)

$ErrorActionPreference = "Continue"
$Adb = if ($env:ADB_PATH) { $env:ADB_PATH } else { "adb" }
$Pkg = "com.heargate.app"

$OutDir = Split-Path $OutFile -Parent
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Force -Path $OutDir | Out-Null }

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
    $raw = & $Adb -s $DeviceId logcat -d -s HG_DIAG HearGateLive HearGateAudio HearGateML HearGateDiag 2>$null
    if (-not $raw) { return @() }
    return @($raw | Where-Object { $_ -and ($_ -notmatch "^--------- beginning") })
}

function Run-Cue([string]$ItemLabel, [string]$Instruction, [int]$WaitSec = 0) {
    Write-Host ""
    Write-Host "[$ItemLabel]" -ForegroundColor Yellow
    Write-Host "  $Instruction"
    & $Adb -s $DeviceId logcat -c
    if ($WaitSec -gt 0) {
        Read-Host "  Press ENTER to START ($WaitSec s auto-timer)"
        for ($i = $WaitSec; $i -ge 1; $i--) {
            Write-Host -NoNewline ("`r  Recording... {0}s left   " -f $i) -ForegroundColor Green
            Start-Sleep -Seconds 1
        }
        Write-Host ""
    } else {
        Read-Host "  Press ENTER to START, speak clearly, then press ENTER when done"
        Write-Host "  Listening... speak now." -ForegroundColor Green
        Read-Host "  Press ENTER when finished (2s tail)"
        Start-Sleep -Seconds 2
    }
    $lines = Get-Logs
    Add-Line ""
    Add-Line "=== $ItemLabel ==="
    $key = @($lines | Where-Object { $_ -match "ASR_RAW=|skipped=|TRIGGERED|BABY_CRY_SCORE|requestGentleMix|Playing cue|VAD_STUCK_RESET|Auto-reinit|AudioRecord\.read error|z=true" })
    $diag = @($lines | Where-Object { $_ -match "HG_DIAG" -and $_ -match "rms=" })
    $maxDec = 0; $maxFlr = 0.0; $maxCry = 0.0; $zCount = 0; $trigCount = 0; $fpMatches = 0
    foreach ($d in $diag) {
        if ($d -match "\sz=true\b") { $zCount++ }
        if ($d -match "flr=([0-9.]+)") { $v = [double]$matches[1]; if ($v -gt $maxFlr) { $maxFlr = $v } }
        if ($d -match "cry=([0-9.]+)") { $v = [double]$matches[1]; if ($v -gt $maxCry) { $maxCry = $v } }
        if ($d -match "\sdec=(\d+)") { $v = [int]$matches[1]; if ($v -gt $maxDec) { $maxDec = $v } }
    }
    foreach ($k in $key) {
        Add-Line "  $k"
        if ($k -match "matched=true" -or $k -match "BABY_CRY TRIGGERED" -or $k -match "SIREN TRIGGERED") { $trigCount++ }
        if ($k -match "matched=true" -or $k -match "TRIGGERED") { $fpMatches++ }
        if ($k -match "decodeMs=(\d+)") { $v = [int]$matches[1]; if ($v -gt $maxDec) { $maxDec = $v } }
    }
    if ($key.Count -eq 0) { Add-Line "  (no ASR/trigger lines captured)" }
    Add-Line ("  STATS: triggers={0} maxDec={1}ms maxFlr={2:N4} maxCry={3:N2} zTrue={4} diagTicks={5}" -f $trigCount, $maxDec, $maxFlr, $maxCry, $zCount, $diag.Count)
    return [PSCustomObject]@{ Triggers = $trigCount; MaxDec = $maxDec; MaxFlr = $maxFlr; MaxCry = $maxCry; ZTrue = $zCount; Raw = $lines }
}

Write-Host "==================================================================" -ForegroundColor Cyan
Write-Host "  HearGate v3.1.0 - Final 12-Item Continuous Demo Battery" -ForegroundColor Cyan
Write-Host "==================================================================" -ForegroundColor Cyan

$devList = & $Adb devices 2>$null
if (($devList -join "`n") -notmatch "$DeviceId\s+device") {
    Write-Host "ERROR: Device $DeviceId not connected/authorized." -ForegroundColor Red
    exit 1
}

Add-Line "=== FINAL 12-ITEM DEMO TEST $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ==="
$startPid = (& $Adb -s $DeviceId shell pidof $Pkg 2>$null).Trim()
$startPss = Get-PssKb
Add-Line "Start PID: $startPid | Start TOTAL PSS: $startPss kB ($([math]::Round($startPss/1024.0,1)) MB)"

Write-Host "Make sure Listening is ON (toggle OFF -> ON once BEFORE starting; DO NOT restart mid-test!)." -ForegroundColor Yellow
& $Adb -s $DeviceId shell "run-as com.heargate.app cat files/parakeet_hotwords.txt" 2>$null | ForEach-Object {
    Add-Line "HOTWORD: $_"
}
Read-Host "Press ENTER to begin Item 1"

$r1  = Run-Cue "ITEM 1: Hey <Name> (0.5 m)" "Say 'Hey Kaviya', pause 5s, 'Hey Nirmal', pause 5s, 'Hey Niranjan' at ~0.5 m."
$r2  = Run-Cue "ITEM 2: Hey <Name> (1.5 m)" "Repeat 'Hey Kaviya', 'Hey Nirmal', 'Hey Niranjan' (5s apart) at ~1.5 m."
$r3  = Run-Cue "ITEM 3: Bare Names (0.5 m)" "Say 'Kaviya', pause 5s, 'Prathosh', pause 5s, 'Sharath' at ~0.5 m."
$r4  = Run-Cue "ITEM 4: Bare Names (1.5 m)" "Repeat 'Kaviya', 'Prathosh', 'Sharath' (5s apart) at ~1.5 m."
$r5  = Run-Cue "ITEM 5: Trigger Phrase 1" "Say 'Hey bro see me' clearly (normal pace)."
$r6  = Run-Cue "ITEM 6: Trigger Phrase 2" "Say 'Hey see me' clearly (slightly faster)."
$r7  = Run-Cue "ITEM 7: Trigger Phrase 3" "Say 'Hello' clearly (softer / 1.5 m)."
$r8  = Run-Cue "ITEM 8: Trigger Phrase 4" "Say one more enabled word (e.g. 'Preethi' or 'Help' / 'Stop')."
$r9  = Run-Cue "ITEM 9: Baby Cry (5s @ 1.5 m)" "Immediately play a 5-second baby cry clip ~1.5 m from the phone." 8
$n9  = Read-Host "  USER CHECK Item 9: Did UI trigger AND did you hear loud alarm chime + baby cry passthrough? (y/n + note)"
Add-Line "  USER_ITEM9: $n9"

$r10 = Run-Cue "ITEM 10: 20s SILENCE (MUST BE 0 FP)" "Stay completely quiet for 20 seconds." 20
$r11 = Run-Cue "ITEM 11: 20s SPOTIFY ~50% (<=1 FP, smooth)" "Play Spotify at ~50% volume through earbuds for 20 seconds (no speaking)." 20
$n11 = Read-Host "  USER CHECK Item 11: Was Spotify smooth (no pause, clean stereo, no call-mode)? (y/n + note)"
Add-Line "  USER_ITEM11: $n11"

$r12a = Run-Cue "ITEM 12a: Post-Spotify 'Hey <Name>' (NO restart)" "Keep Spotify playing. Say 'Hey Niranjan' (or 'Hey Kaviya')."
$r12b = Run-Cue "ITEM 12b: Post-Spotify Baby Cry (NO restart)" "Keep Spotify playing. Play 5s baby cry clip at ~1.5 m." 8
$n12  = Read-Host "  USER CHECK Item 12: Did both trigger cleanly AND audible without pausing Spotify? (y/n + note)"
Add-Line "  USER_ITEM12: $n12"

$endPid = (& $Adb -s $DeviceId shell pidof $Pkg 2>$null).Trim()
$endPss = Get-PssKb
$all = @($r1,$r2,$r3,$r4,$r5,$r6,$r7,$r8,$r9,$r10,$r11,$r12a,$r12b)
$globalMaxDec = 0
$globalZ = 0
$globalMaxFlr = 0.0
foreach ($item in $all) {
    if ($null -ne $item) {
        if ($item.MaxDec -gt $globalMaxDec) { $globalMaxDec = [int]$item.MaxDec }
        if ($item.MaxFlr -gt $globalMaxFlr) { $globalMaxFlr = [double]$item.MaxFlr }
        $globalZ += [int]$item.ZTrue
    }
}

Add-Line ""
Add-Line "=== SUMMARY SCORECARD ==="
Add-Line ("End PID: {0} (same={1})" -f $endPid, ($startPid -eq $endPid))
Add-Line ("End TOTAL PSS: {0} kB ({1} MB) [Gate <= 460 MB]" -f $endPss, [math]::Round($endPss/1024.0,1))
Add-Line ("Max decodeMs: {0} ms [Gate <= 400 ms]" -f $globalMaxDec)
Add-Line ("Max noiseFloor (flr): {0:N4} [Clamped <= 0.0140]" -f $globalMaxFlr)
Add-Line ("Total z=true ticks: {0}" -f $globalZ)
Add-Line ("Silence FP (Item 10): {0} [Gate == 0]" -f $r10.Triggers)
Add-Line ("Spotify FP (Item 11): {0} [Gate <= 1]" -f $r11.Triggers)
Add-Line ("Baby Cry Triggers (Item 9): {0} (maxCry={1:N2})" -f $r9.Triggers, $r9.MaxCry)
Add-Line ("Post-Spotify Hey (Item 12a): {0} | Post-Spotify Cry (Item 12b): {1}" -f $r12a.Triggers, $r12b.Triggers)

$Report | Out-File -FilePath $OutFile -Encoding utf8
Write-Host ""
Write-Host "Saved full demo battery report to: $OutFile" -ForegroundColor Green
Write-Host "Reply 'done' in chat for the final scorecard & SHA256 freeze!" -ForegroundColor Yellow
