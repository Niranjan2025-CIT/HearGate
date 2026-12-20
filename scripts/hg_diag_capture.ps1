param(
    [string]$DeviceId = $(if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { "" }),
    [string]$OutFile = (Join-Path $PSScriptRoot "diag_capture.txt")
)

$ErrorActionPreference = "Continue"
$Adb = if ($env:ADB_PATH) { $env:ADB_PATH } else { "adb" }
$Pkg = "com.heargate.app"
$Tags = @("HG_DIAG", "HearGateLive", "HearGateAudio", "HearGateML", "HearGateDiag")

$OutDir = Split-Path $OutFile -Parent
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Force -Path $OutDir | Out-Null }

$Report = New-Object System.Collections.Generic.List[string]
function Add-Line([string]$Text) {
    $Report.Add($Text)
    Write-Host $Text
}

function Get-PssLine {
    $mem = & $Adb -s $DeviceId shell dumpsys meminfo $Pkg 2>$null
    $hit = $mem | Select-String "TOTAL PSS:" | Select-Object -First 1
    if ($hit) { return $hit.Line.Trim() }
    return "TOTAL PSS: (unavailable)"
}

function Get-DiagLogs {
    $raw = & $Adb -s $DeviceId logcat -d -s HG_DIAG HearGateLive HearGateAudio HearGateML HearGateDiag 2>$null
    if (-not $raw) { return @() }
    return @($raw | Where-Object { $_ -and ($_ -notmatch "^--------- beginning") })
}

function Summarize-Step([string]$StepName, [string[]]$Lines) {
    Add-Line ""
    Add-Line "----- $StepName SUMMARY ($($Lines.Count) lines) -----"
    $asrLines = @($Lines | Where-Object { $_ -match "ASR_RAW=" -or $_ -match "skipped=low_snr" -or $_ -match "KWS_HIT=" })
    $trigLines = @($Lines | Where-Object { $_ -match "TRIGGERED" -or $_ -match "requestGentleMix" -or $_ -match "Playing cue" -or $_ -match "AudioRecord\.read error" })
    $diagLines = @($Lines | Where-Object { $_ -match "HG_DIAG" -and $_ -match "rms=" })
    $yamLines = @($Lines | Where-Object { $_ -match "YAMNet top3" })

    if ($asrLines.Count -gt 0) {
        Add-Line "  [What HearGate Heard / Skipped]:"
        $asrLines | Select-Object -Last 10 | ForEach-Object { Add-Line "    $_" }
    } else {
        Add-Line "  [What HearGate Heard / Skipped]: (none)"
    }
    if ($trigLines.Count -gt 0) {
        Add-Line "  [Triggers / Audio / Errors]:"
        $trigLines | Select-Object -Last 10 | ForEach-Object { Add-Line "    $_" }
    } else {
        Add-Line "  [Triggers / Audio / Errors]: (none)"
    }
    if ($diagLines.Count -gt 0) {
        $zCount = @($diagLines | Where-Object { $_ -match "\sz=true\b" }).Count
        $rdNeg = @($diagLines | Where-Object { $_ -match "\srd=-\d+" }).Count
        $mutTrue = @($diagLines | Where-Object { $_ -match "\smut=true\b" }).Count
        $gateFalse = @($diagLines | Where-Object { $_ -match "\sgate=false\b" }).Count

        $maxCry = 0.0; $maxFlr = 0.0; $maxQ = 0; $maxDec = 0; $maxAge = 0
        foreach ($d in $diagLines) {
            if ($d -match "cry=([0-9.]+)") { $v = [double]$matches[1]; if ($v -gt $maxCry) { $maxCry = $v } }
            if ($d -match "flr=([0-9.]+)") { $v = [double]$matches[1]; if ($v -gt $maxFlr) { $maxFlr = $v } }
            if ($d -match "\sq=(\d+)")    { $v = [int]$matches[1];    if ($v -gt $maxQ)   { $maxQ = $v } }
            if ($d -match "\sdec=(\d+)")  { $v = [int]$matches[1];    if ($v -gt $maxDec) { $maxDec = $v } }
            if ($d -match "\sage=(-?\d+)"){ $v = [int]$matches[1];    if ($v -gt $maxAge) { $maxAge = $v } }
        }
        Add-Line ("  [HG_DIAG Stats]: ticks={0} zTrue={1} rdNeg={2} mutTrue={3} gateFalse={4} maxFlr={5:N4} maxQ={6} maxDec={7}ms maxAge={8}ms maxCry={9:N2}" -f `
            $diagLines.Count, $zCount, $rdNeg, $mutTrue, $gateFalse, $maxFlr, $maxQ, $maxDec, $maxAge, $maxCry)
        Add-Line "  [Last 3 HG_DIAG ticks]:"
        $diagLines | Select-Object -Last 3 | ForEach-Object { Add-Line "    $_" }
    } else {
        Add-Line "  [HG_DIAG Stats]: 0 ticks (service may be OFF or not running!)"
    }
    if ($yamLines.Count -gt 0) {
        Add-Line "  [Top YAMNet (last 4)]:"
        $yamLines | Select-Object -Last 4 | ForEach-Object { Add-Line "    $_" }
    }
}

Write-Host "==================================================================" -ForegroundColor Cyan
Write-Host "  HearGate HG_DIAG 2-Minute Root-Cause Capture" -ForegroundColor Cyan
Write-Host "==================================================================" -ForegroundColor Cyan

Add-Line "=== HG_DIAG CAPTURE $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ==="
Add-Line "Device: $DeviceId"

$devList = & $Adb devices 2>$null
if (($devList -join "`n") -notmatch "$DeviceId\s+device") {
    Write-Host "ERROR: Device $DeviceId not connected/authorized. Check USB debugging." -ForegroundColor Red
    $devList | ForEach-Object { Write-Host "  $_" }
    exit 1
}

$startPid = (& $Adb -s $DeviceId shell pidof $Pkg 2>$null).Trim()
Add-Line "Start PID: $startPid"
Add-Line "Start Mem: $(Get-PssLine)"

Write-Host ""
Write-Host "SETUP:" -ForegroundColor Yellow
Write-Host "  1. Open HearGate on your phone."
Write-Host "  2. Toggle Listening OFF -> ON and wait 3 seconds."
Write-Host "  3. Start Spotify at ~50% volume through your earbuds."
Read-Host "Press ENTER when Listening is ON and Spotify is playing"

# Verify HG_DIAG is alive (2s check)
& $Adb -s $DeviceId logcat -c
Start-Sleep -Seconds 3
$aliveLines = Get-DiagLogs
$aliveDiag = @($aliveLines | Where-Object { $_ -match "HG_DIAG" })
Add-Line ""
Add-Line "=== PREFLIGHT (3s live check) ==="
$aliveLines | Select-Object -Last 10 | ForEach-Object { Add-Line "  $_" }
if ($aliveDiag.Count -eq 0) {
    Write-Host "WARNING: No HG_DIAG ticks seen in 3s. Make sure HearGate Listening toggle is ON!" -ForegroundColor Red
} else {
    Write-Host "OK: HG_DIAG active ($($aliveDiag.Count) ticks in 3s)." -ForegroundColor Green
}

# STEP 1: 1 normal working trigger
Write-Host ""
Write-Host "STEP 1 / 3 - NORMAL WORKING TRIGGER (with Spotify ~50%)" -ForegroundColor Yellow
Write-Host "  Say 1 clear trigger phrase (example: 'Hey Niranjan' or 'Hello') at ~0.5 m."
Write-Host "  Wait 2 seconds after hearing (or missing) the alert, then press ENTER."
& $Adb -s $DeviceId logcat -c
Read-Host "Press ENTER to START Step 1 (then speak immediately)"
Write-Host "Listening... speak your trigger now." -ForegroundColor Green
Read-Host "Press ENTER once done (will record 2s tail)"
Start-Sleep -Seconds 2
$s1 = Get-DiagLogs
Add-Line ""
Add-Line "=== STEP 1: NORMAL WORKING TRIGGER (RAW) ==="
$s1 | ForEach-Object { Add-Line $_ }
Summarize-Step "STEP 1" $s1
$s1Note = Read-Host "Quick note: Did it trigger? Did Spotify stay playing? (e.g. yes/no, paused?)"
Add-Line "USER_NOTE_STEP1: $s1Note"

# STEP 2: Reproduce "goes deaf / poor" stretch
Write-Host ""
Write-Host "STEP 2 / 3 - 'GOES DEAF / POOR' STRETCH (with Spotify ~50%)" -ForegroundColor Yellow
Write-Host "  Keep Spotify playing. Call your name/triggers repeatedly (near & 1.5 m) to capture a miss/deaf stretch."
Write-Host "  Capture runs until you press ENTER (aim for ~20-45 seconds)."
& $Adb -s $DeviceId logcat -c
Read-Host "Press ENTER to START Step 2"
Write-Host "Recording Step 2... try your triggers now." -ForegroundColor Green
Read-Host "Press ENTER when finished with Step 2 (will record 2s tail)"
Start-Sleep -Seconds 2
$s2 = Get-DiagLogs
Add-Line ""
Add-Line "=== STEP 2: DEAF / POOR STRETCH (RAW) ==="
$s2 | ForEach-Object { Add-Line $_ }
Summarize-Step "STEP 2" $s2
$s2Note = Read-Host "Quick note: Which calls missed or stopped working?"
Add-Line "USER_NOTE_STEP2: $s2Note"

# STEP 3: 5-second baby cry clip (~1.5 m)
Write-Host ""
Write-Host "STEP 3 / 3 - BABY CRY CLIP (5s at ~1.5 m)" -ForegroundColor Yellow
Write-Host "  Get a 5-second baby cry clip ready ~1.5 m from the phone mic."
& $Adb -s $DeviceId logcat -c
Read-Host "Press ENTER and immediately PLAY the 5-second baby cry clip"
for ($i = 8; $i -ge 1; $i--) {
    Write-Host -NoNewline ("`r  Capturing baby cry + tail... {0}s remaining " -f $i) -ForegroundColor Green
    Start-Sleep -Seconds 1
}
Write-Host ""
$s3 = Get-DiagLogs
Add-Line ""
Add-Line "=== STEP 3: BABY CRY CLIP (RAW) ==="
$s3 | ForEach-Object { Add-Line $_ }
Summarize-Step "STEP 3" $s3
$s3Note = Read-Host "Quick note: Did UI trigger? Did you hear audible chime/baby sound in earbuds? (e.g. ui=no audio=no)"
Add-Line "USER_NOTE_STEP3: $s3Note"

$endPid = (& $Adb -s $DeviceId shell pidof $Pkg 2>$null).Trim()
Add-Line ""
Add-Line "End PID: $endPid (same=$($startPid -eq $endPid))"
Add-Line "End Mem: $(Get-PssLine)"

$Report | Out-File -FilePath $OutFile -Encoding utf8
Write-Host ""
Write-Host "==================================================================" -ForegroundColor Cyan
Write-Host "  DONE! Saved full capture to:" -ForegroundColor Green
Write-Host "  $OutFile" -ForegroundColor White
Write-Host "  Reply 'done' in chat so I can analyze it and start Step 2!" -ForegroundColor Yellow
Write-Host "==================================================================" -ForegroundColor Cyan
