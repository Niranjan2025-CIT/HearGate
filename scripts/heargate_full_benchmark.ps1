<#
.SYNOPSIS
    HearGate v3.1.0 Complete 4-Phase On-Device Benchmark & 15-Min BGMI+Spotify Soak Harness.

.DESCRIPTION
    Evaluates the installed Step 5 com.heargate.app APK across:
      Phase A : Airplane Mode ON - 36 manual utterances (Indian Names, English Targets, Phonetic/Gaming Traps) + 60s Silence Floor
      Phase B : Airplane Mode ON - Dynamic Word Pool swap (Karthik / Priya + traps)
      Phase C : Airplane Mode ON - Far-field (1.5-2 m) 6-utterance check tagged with -VoiceSource
      Phase D : Network ON - 15-Min BGMI + Spotify soak with 60s PID/PSS/Temp/Logcat polls + 5 live ducking/replay checks

    Writes a human-readable report to scripts\full_benchmark_report.txt and a timestamped CSV to scripts\.
    Maintains scripts\full_benchmark_state.json so -Phase A, B, C, D can be run sequentially or individually
    without losing prior phase progress (running -Phase All starts a clean combined run).

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File 'c:\Users\niran\Downloads\IQOO Hackathon\HearGate\scripts\heargate_full_benchmark.ps1' -Phase All -VoiceSource HUMAN
    powershell -ExecutionPolicy Bypass -File 'c:\Users\niran\Downloads\IQOO Hackathon\HearGate\scripts\heargate_full_benchmark.ps1' -Phase A -VoiceSource HUMAN
    powershell -ExecutionPolicy Bypass -File 'c:\Users\niran\Downloads\IQOO Hackathon\HearGate\scripts\heargate_full_benchmark.ps1' -Phase D -VoiceSource LAPTOP_PLAYBACK
#>
param(
    [ValidateSet("All", "A", "B", "C", "D")]
    [string]$Phase = "All",

    [ValidateSet("HUMAN", "LAPTOP_PLAYBACK")]
    [string]$VoiceSource = "HUMAN"
)

$ErrorActionPreference = 'Continue'
$Adb = 'C:\Users\niran\AppData\Local\Android\Sdk\platform-tools\adb.exe'
$PackageName = 'com.heargate.app'
$MainActivity = 'com.heargate.app/.MainActivity'

$ReportPath = Join-Path $PSScriptRoot 'full_benchmark_report.txt'
$StatePath = Join-Path $PSScriptRoot 'full_benchmark_state.json'
$TimestampTag = Get-Date -Format 'yyyyMMdd_HHmmss'
$CsvPath = Join-Path $PSScriptRoot ("full_benchmark_{0}.csv" -f $TimestampTag)

$PhaseUpper = $Phase.ToUpperInvariant()
$RunAll = ($PhaseUpper -eq "ALL")
$RunA = ($RunAll -or $PhaseUpper -eq "A")
$RunB = ($RunAll -or $PhaseUpper -eq "B")
$RunC = ($RunAll -or $PhaseUpper -eq "C")
$RunD = ($RunAll -or $PhaseUpper -eq "D")

$Global:LiveOut = New-Object System.Collections.Generic.List[string]
function Write-Log {
    param([string]$Text = "")
    Write-Host $Text
    $Global:LiveOut.Add($Text)
}

function Invoke-Adb {
    param([string[]]$ArgList)
    $out = & $Adb @ArgList 2>&1
    return @($out | ForEach-Object { "$_" })
}

function Get-AttachedDevice {
    $lines = Invoke-Adb -ArgList @('devices', '-l')
    $attached = @($lines | Where-Object { $_ -match '^\S+\s+device\b' })
    return [PSCustomObject]@{
        RawLines = $lines
        Devices  = $attached
    }
}

function Get-AppPid {
    $raw = (Invoke-Adb -ArgList @('shell', 'pidof', $PackageName)) -join ' '
    $trimmed = $raw.Trim()
    if ($trimmed -match '^\d+(?:\s+\d+)*$') {
        return ($trimmed -split '\s+')[0]
    }
    return ""
}

function Get-AppMemInfo {
    $lines = Invoke-Adb -ArgList @('shell', 'dumpsys', 'meminfo', $PackageName)
    $totalPss = 0
    $swapPss = 0
    $found = $false
    foreach ($line in $lines) {
        if ($line -match 'TOTAL PSS:\s*(\d+)') {
            $totalPss = [int]$Matches[1]
            $found = $true
        }
        if ($line -match 'TOTAL SWAP PSS:\s*(\d+)') {
            $swapPss = [int]$Matches[1]
        }
    }
    if (-not $found) {
        foreach ($line in $lines) {
            if ($line -match '^\s*TOTAL\s+(\d+)\s+\d+\s+\d+\s+(\d+)') {
                $totalPss = [int]$Matches[1]
                $swapPss = [int]$Matches[2]
                $found = $true
                break
            }
        }
    }
    return [PSCustomObject]@{
        Found      = $found
        TotalPssKb = $totalPss
        SwapPssKb  = $swapPss
        TotalPssMb = [math]::Round($totalPss / 1024.0, 1)
    }
}

function Get-BatteryTempC {
    $lines = Invoke-Adb -ArgList @('shell', 'dumpsys', 'battery')
    foreach ($line in $lines) {
        if ($line -match '^\s*temperature:\s*(\d+)') {
            return [math]::Round(([double]$Matches[1]) / 10.0, 1)
        }
    }
    return $null
}

function Get-Percentile {
    param(
        [double[]]$Values,
        [double]$Percentile
    )
    if ($null -eq $Values -or $Values.Count -eq 0) { return $null }
    $sorted = @($Values | Sort-Object)
    if ($sorted.Count -eq 1) { return [math]::Round($sorted[0], 1) }
    $rank = [math]::Ceiling(($Percentile / 100.0) * $sorted.Count) - 1
    if ($rank -lt 0) { $rank = 0 }
    if ($rank -ge $sorted.Count) { $rank = $sorted.Count - 1 }
    return [math]::Round($sorted[$rank], 1)
}

function Parse-HearGateLiveLine {
    param([string]$Line)
    $decodeMs = $null
    $durMs = $null
    $snrRms = $null
    $phonDist = $null
    $asrRaw = ""
    $matched = $false
    $reason = ""
    $isSkippedLowSnr = $false
    $isKwsHit = $false

    if ($Line -match 'skipped=low_snr') {
        $isSkippedLowSnr = $true
        $reason = 'low_snr'
    }
    if ($Line -match 'KWS_HIT="([^"]*)"') {
        $isKwsHit = $true
        $asrRaw = $Matches[1]
        $matched = $true
        $reason = 'kws'
    }
    if ($Line -match 'decodeMs=(\d+)') { $decodeMs = [int]$Matches[1] }
    if ($Line -match 'durMs=(\d+)') { $durMs = [int]$Matches[1] }
    if ($Line -match 'snrRms=([0-9.]+)') { $snrRms = [double]$Matches[1] }
    if ($Line -match 'phonDist=([0-9.]+)') { $phonDist = [double]$Matches[1] }
    if ($Line -match 'ASR_RAW="([^"]*)"') { $asrRaw = $Matches[1] }
    if ($Line -match 'matched=(true|false)') { $matched = ($Matches[1] -eq 'true') }
    if ($Line -match 'reason=([A-Za-z0-9_]+)') { $reason = $Matches[1] }

    return [PSCustomObject]@{
        RawLine         = $Line
        DecodeMs        = $decodeMs
        DurMs           = $durMs
        SnrRms          = $snrRms
        PhonDist        = $phonDist
        AsrRaw          = $asrRaw
        Matched         = $matched
        Reason          = $reason
        IsSkippedLowSnr = $isSkippedLowSnr
        IsKwsHit        = $isKwsHit
    }
}

function Invoke-UtteranceStep {
    param(
        [int]$UtteranceId,
        [int]$TotalInPhase,
        [string]$PhaseName,
        [string]$GroupName,
        [string]$SpokenText,
        [bool]$ExpectedMatch
    )

    $expectLabel = if ($ExpectedMatch) { "MATCH (Expect Trigger)" } else { "REJECT (Expect NO Trigger)" }
    Write-Host ""
    Write-Host ("[{0} | {1}/{2} | {3}] Expected: {4}" -f $PhaseName, $UtteranceId, $TotalInPhase, $GroupName, $expectLabel) -ForegroundColor Cyan

    & $Adb logcat -c | Out-Null
    Start-Sleep -Milliseconds 120

    Read-Host ("  Speak `"{0}`" NOW, then press ENTER (3s quiet tail follows)" -f $SpokenText)
    Write-Host "  Waiting 3s quiet tail for VAD hangover + Parakeet MBS decode..." -ForegroundColor DarkGray
    Start-Sleep -Seconds 3

    $rawCaptured = Invoke-Adb -ArgList @('logcat', '-d', '-s', 'HearGateLive')
    $liveLines = @($rawCaptured | Where-Object { $_ -match 'HearGateLive' })
    $parsedAll = @($liveLines | ForEach-Object { Parse-HearGateLiveLine -Line $_ })

    $asrOrKws = @($parsedAll | Where-Object { $_.RawLine -match 'ASR_RAW=|KWS_HIT=' })
    $matchedEvents = @($asrOrKws | Where-Object { $_.Matched })
    $skippedEvents = @($parsedAll | Where-Object { $_.IsSkippedLowSnr })

    $actualMatched = ($matchedEvents.Count -gt 0)
    $selected = $null
    if ($matchedEvents.Count -gt 0) {
        $selected = $matchedEvents[0]
    } elseif ($asrOrKws.Count -gt 0) {
        $selected = $asrOrKws[$asrOrKws.Count - 1]
    } elseif ($skippedEvents.Count -gt 0) {
        $selected = $skippedEvents[$skippedEvents.Count - 1]
    }

    $resultCode = if ($ExpectedMatch -and $actualMatched) {
        "TP"
    } elseif ($ExpectedMatch -and -not $actualMatched) {
        "FN"
    } elseif (-not $ExpectedMatch -and -not $actualMatched) {
        "TN"
    } else {
        "FP"
    }

    $snrVal = if ($null -ne $selected -and $null -ne $selected.SnrRms) { $selected.SnrRms } else { "" }
    $durVal = if ($null -ne $selected -and $null -ne $selected.DurMs) { $selected.DurMs } else { "" }
    $decVal = if ($null -ne $selected -and $null -ne $selected.DecodeMs) { $selected.DecodeMs } else { "" }
    $phonVal = if ($null -ne $selected -and $null -ne $selected.PhonDist) { $selected.PhonDist } else { "" }
    $asrVal = if ($null -ne $selected) { $selected.AsrRaw } else { "" }
    $reasonVal = if ($null -ne $selected -and $selected.Reason) {
        $selected.Reason
    } elseif ($liveLines.Count -eq 0) {
        "no_hear_gate_logs"
    } else {
        "no_vad_or_decode"
    }

    $passMark = if ($resultCode -eq "TP" -or $resultCode -eq "TN") { "PASS" } else { "FAIL" }
    Write-Log ("  [{0} - {1}] #{2} ({3}) Spoken=`"{4}`" | Expected={5} | Matched={6} | snrRms={7} | durMs={8} | decodeMs={9} | phonDist={10} | ASR_RAW=`"{11}`" | reason={12}" -f `
        $passMark, $resultCode, $UtteranceId, $GroupName, $SpokenText, $ExpectedMatch, $actualMatched, `
        $snrVal, $durVal, $decVal, $phonVal, $asrVal, $reasonVal)

    foreach ($evt in ($asrOrKws + $skippedEvents)) {
        Write-Log ("      LOG: $($evt.RawLine)")
    }
    if ($asrOrKws.Count -eq 0 -and $skippedEvents.Count -eq 0) {
        Write-Log "      LOG: (No ASR_RAW, KWS_HIT, or skipped=low_snr emitted during utterance window)"
    }

    # Prevent replay/5s cooldown from spilling into the next utterance
    if ($actualMatched) {
        Write-Host "  Waiting 3s post-trigger replay/cooldown settle before next cue..." -ForegroundColor DarkGray
        Start-Sleep -Seconds 3
    }

    return [PSCustomObject]@{
        utterance_id   = $UtteranceId
        phase          = $PhaseName
        group          = $GroupName
        spoken_text    = $SpokenText
        expected_match = $ExpectedMatch
        actual_matched = $actualMatched
        result         = $resultCode
        snrRms         = $snrVal
        durMs          = $durVal
        decodeMs       = $decVal
        phonDist       = $phonVal
        ASR_RAW        = $asrVal
        reason         = $reasonVal
    }
}

# -----------------------------------------------------------------------------
# Load or Initialize Persistent Benchmark State
# -----------------------------------------------------------------------------
$State = $null
if (-not $RunAll -and (Test-Path $StatePath)) {
    try {
        $State = Get-Content -Path $StatePath -Raw -Encoding UTF8 | ConvertFrom-Json
        Write-Host "Loaded saved benchmark state from $StatePath (preserving prior phases)." -ForegroundColor Yellow
    } catch {
        $State = $null
    }
}
if ($null -eq $State) {
    $State = [PSCustomObject]@{
        createdAt       = (Get-Date -Format 'o')
        voiceSource     = $VoiceSource
        startPreflight  = $null
        endPreflight    = $null
        phaseA          = $null
        phaseB          = $null
        phaseC          = $null
        phaseD          = $null
    }
} else {
    $State.voiceSource = $VoiceSource
}

# -----------------------------------------------------------------------------
# Preflight (Runs at Start of Every Invocation)
# -----------------------------------------------------------------------------
Write-Log "======================================================================"
Write-Log "HearGate v3.1.0 Full Benchmark - $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
Write-Log "Requested Phase: $Phase | VoiceSource: $VoiceSource"
Write-Log "======================================================================"
Write-Log ""
Write-Log "--- PREFLIGHT ---"

$devCheck = Get-AttachedDevice
foreach ($line in $devCheck.RawLines) {
    if ($line.Trim()) { Write-Log "ADB: $line" }
}
if ($devCheck.Devices.Count -eq 0) {
    Write-Log "ERROR: No connected ADB device found. Connect phone via USB and retry."
    exit 1
}

& $Adb shell am start -n $MainActivity | Out-Null
Write-Host ""
Write-Host "ACTION REQUIRED: On the phone, verify HearGate Listening toggle is ON" -ForegroundColor Yellow
Write-Host "(Recommended: toggle Listening OFF -> ON and wait 3 seconds before pressing ENTER)." -ForegroundColor Yellow
Read-Host "Press ENTER once Listening is active"

$startPid = Get-AppPid
$startMem = Get-AppMemInfo
$startupLogs = Invoke-Adb -ArgList @('logcat', '-d', '-s', 'HearGateLive')
$startupMatches = @($startupLogs | Where-Object {
    $_ -match 'audioSource=|KWS_DISABLED|KWS_LOADED|PARAKEET_HOTWORDS|decoding=|maxActivePaths=|hotwordsCount='
})

$svcDump = (Invoke-Adb -ArgList @('shell', 'dumpsys', 'activity', 'services', $PackageName)) -join "`n"
$svcActive = ($svcDump -match 'HearGateForegroundService')

Write-Log ("Start PID       : {0}" -f ($(if ($startPid) { $startPid } else { "(NOT RUNNING)" })))
Write-Log ("Service Active  : {0}" -f $svcActive)
Write-Log ("Start TOTAL PSS : {0} kB ({1} MB)" -f $startMem.TotalPssKb, $startMem.TotalPssMb)
Write-Log ("Start SWAP PSS  : {0} kB" -f $startMem.SwapPssKb)
if ($startupMatches.Count -gt 0) {
    Write-Log "Startup HearGateLive lines:"
    foreach ($sLine in $startupMatches) {
        Write-Log "  $sLine"
    }
} else {
    Write-Log "Startup HearGateLive lines: (none currently in logcat buffer; toggle OFF->ON to emit startup lines)"
}

if (-not $startPid) {
    Write-Log "WARNING: $PackageName PID is not active. Ensure HearGate is running before continuing."
}

$preflightStartObj = [PSCustomObject]@{
    timestamp  = (Get-Date -Format 'o')
    pid        = $startPid
    totalPssKb = $startMem.TotalPssKb
    swapPssKb  = $startMem.SwapPssKb
    totalPssMb = $startMem.TotalPssMb
    svcActive  = $svcActive
}
if ($RunAll -or $null -eq $State.startPreflight) {
    $State.startPreflight = $preflightStartObj
}

$ThisRunRows = New-Object System.Collections.Generic.List[object]

# -----------------------------------------------------------------------------
# PHASE A: Airplane Mode ON - 36 Utterances + 60s Silence Floor
# -----------------------------------------------------------------------------
if ($RunA) {
    Write-Log ""
    Write-Log "======================================================================"
    Write-Log "PHASE A: Airplane Mode ON - 36 Utterances + 60s Silence Floor"
    Write-Log "======================================================================"
    Read-Host "Confirm Airplane Mode is ON on the phone, then press ENTER to begin Phase A"

    $phaseAItems = @(
        # A1 Indian Names (15)
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Hey Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Hey Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Hey Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Sharath"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Sharath"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Sharath"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Niranjan"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Niranjan"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Niranjan"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Hey Niranjan"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Hey Niranjan"; Expect = $true },
        [PSCustomObject]@{ Group = "A1_IndianNames"; Text = "Hey Niranjan"; Expect = $true },
        # A2 English Targets (6)
        [PSCustomObject]@{ Group = "A2_EnglishTargets"; Text = "Hello"; Expect = $true },
        [PSCustomObject]@{ Group = "A2_EnglishTargets"; Text = "Hello"; Expect = $true },
        [PSCustomObject]@{ Group = "A2_EnglishTargets"; Text = "Hey see me"; Expect = $true },
        [PSCustomObject]@{ Group = "A2_EnglishTargets"; Text = "Hey see me"; Expect = $true },
        [PSCustomObject]@{ Group = "A2_EnglishTargets"; Text = "Hey bro see me"; Expect = $true },
        [PSCustomObject]@{ Group = "A2_EnglishTargets"; Text = "Hey bro see me"; Expect = $true },
        # A3 Phonetic & Gaming Traps (15)
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "normal"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "thermal"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "formal"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "hey normal"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "share it"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "shirt"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "carrot"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "shut up"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "engine"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "hey orange"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "in london"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "yellow"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "halo"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "hey bro what's up"; Expect = $false },
        [PSCustomObject]@{ Group = "A3_Traps"; Text = "see you later"; Expect = $false }
    )

    $aRecords = New-Object System.Collections.Generic.List[object]
    $uNum = 1
    foreach ($item in $phaseAItems) {
        $row = Invoke-UtteranceStep -UtteranceId $uNum -TotalInPhase $phaseAItems.Count `
            -PhaseName "PhaseA" -GroupName $item.Group -SpokenText $item.Text -ExpectedMatch $item.Expect
        $aRecords.Add($row)
        $ThisRunRows.Add($row)
        $uNum++
    }

    # A4 Silence Floor (60s)
    Write-Log ""
    Write-Log "--- A4: Silence Floor (60 seconds - zero speech) ---"
    Read-Host "Press ENTER, then remain completely SILENT for 60 seconds"
    & $Adb logcat -c | Out-Null
    for ($sec = 60; $sec -gt 0; $sec -= 10) {
        Write-Host ("  Silence countdown: {0}s remaining..." -f $sec) -ForegroundColor DarkGray
        Start-Sleep -Seconds 10
    }
    $silLines = @(Invoke-Adb -ArgList @('logcat', '-d', '-s', 'HearGateLive') | Where-Object { $_ -match 'HearGateLive' })
    $silFpLines = @($silLines | Where-Object { $_ -match 'matched=true|KWS_HIT=' })
    $silAsrLines = @($silLines | Where-Object { $_ -match 'ASR_RAW=|KWS_HIT=|skipped=low_snr' })
    Write-Log ("A4 Silence False Positives: {0}" -f $silFpLines.Count)
    foreach ($sl in $silAsrLines) {
        Write-Log "  A4_LOG: $sl"
    }

    $State.phaseA = [PSCustomObject]@{
        completedAt    = (Get-Date -Format 'o')
        records        = @($aRecords)
        silenceFpCount = $silFpLines.Count
        silenceLogCnt  = $silAsrLines.Count
    }
}

# -----------------------------------------------------------------------------
# PHASE B: Dynamic Word Pool Swap (6 Utterances)
# -----------------------------------------------------------------------------
if ($RunB) {
    Write-Log ""
    Write-Log "======================================================================"
    Write-Log "PHASE B: Airplane Mode ON - Dynamic Word Pool Swap (6 Utterances)"
    Write-Log "======================================================================"
    Write-Host ""
    Write-Host "In HearGate UI, toggle OFF Nirmal & Sharath, add Karthik & Priya (keeps active hotwords <= 6), toggle Listening OFF -> ON, wait 3s, then press ENTER." -ForegroundColor Yellow
    Read-Host "Press ENTER when ready for Phase B"

    $phaseBItems = @(
        [PSCustomObject]@{ Group = "B_DynamicPool"; Text = "Karthik"; Expect = $true },
        [PSCustomObject]@{ Group = "B_DynamicPool"; Text = "Karthik"; Expect = $true },
        [PSCustomObject]@{ Group = "B_DynamicPool"; Text = "Priya"; Expect = $true },
        [PSCustomObject]@{ Group = "B_DynamicPool"; Text = "Priya"; Expect = $true },
        [PSCustomObject]@{ Group = "B_DynamicPool"; Text = "car key"; Expect = $false },
        [PSCustomObject]@{ Group = "B_DynamicPool"; Text = "free ya"; Expect = $false }
    )

    $bRecords = New-Object System.Collections.Generic.List[object]
    $uNum = 1
    foreach ($item in $phaseBItems) {
        $row = Invoke-UtteranceStep -UtteranceId $uNum -TotalInPhase $phaseBItems.Count `
            -PhaseName "PhaseB" -GroupName $item.Group -SpokenText $item.Text -ExpectedMatch $item.Expect
        $bRecords.Add($row)
        $ThisRunRows.Add($row)
        $uNum++
    }

    $State.phaseB = [PSCustomObject]@{
        completedAt = (Get-Date -Format 'o')
        records     = @($bRecords)
    }

    Write-Host ""
    Write-Host "Phase B complete. Please remove Karthik & Priya, re-enable Nirmal & Sharath, toggle Listening OFF -> ON, wait 3s, then press ENTER." -ForegroundColor Yellow
    Read-Host "Press ENTER once defaults are restored"
}

# -----------------------------------------------------------------------------
# PHASE C: Far-Field 1.5-2 m (6 Utterances)
# -----------------------------------------------------------------------------
if ($RunC) {
    Write-Log ""
    Write-Log "======================================================================"
    Write-Log "PHASE C: Airplane Mode ON - Far-Field (1.5-2 m) | VOICE_SOURCE=$VoiceSource"
    Write-Log "======================================================================"
    Read-Host ("Confirm Airplane Mode ON, active default words restored, and source at 1.5-2 m ({0}). Press ENTER" -f $VoiceSource)

    $phaseCItems = @(
        [PSCustomObject]@{ Group = "C_FarField_Pos"; Text = "Nirmal"; Expect = $true },
        [PSCustomObject]@{ Group = "C_FarField_Pos"; Text = "Sharath"; Expect = $true },
        [PSCustomObject]@{ Group = "C_FarField_Pos"; Text = "Niranjan"; Expect = $true },
        [PSCustomObject]@{ Group = "C_FarField_Pos"; Text = "Hey see me"; Expect = $true },
        [PSCustomObject]@{ Group = "C_FarField_Trap"; Text = "normal"; Expect = $false },
        [PSCustomObject]@{ Group = "C_FarField_Trap"; Text = "share it"; Expect = $false }
    )

    $cRecords = New-Object System.Collections.Generic.List[object]
    $uNum = 1
    foreach ($item in $phaseCItems) {
        $row = Invoke-UtteranceStep -UtteranceId $uNum -TotalInPhase $phaseCItems.Count `
            -PhaseName "PhaseC" -GroupName $item.Group -SpokenText $item.Text -ExpectedMatch $item.Expect
        $cRecords.Add($row)
        $ThisRunRows.Add($row)
        $uNum++
    }

    $State.phaseC = [PSCustomObject]@{
        completedAt = (Get-Date -Format 'o')
        voiceSource = $VoiceSource
        records     = @($cRecords)
    }
}

# -----------------------------------------------------------------------------
# PHASE D: 15-Min BGMI + Spotify Soak (Network ON)
# -----------------------------------------------------------------------------
if ($RunD) {
    Write-Log ""
    Write-Log "======================================================================"
    Write-Log "PHASE D: 15-Min BGMI + Spotify Soak (Network ON)"
    Write-Log "======================================================================"
    Write-Host ""
    Write-Host "Prepare phone for Phase D soak:" -ForegroundColor Yellow
    Write-Host "  1) Enable Wi-Fi/Mobile Network (turn Airplane Mode OFF)" -ForegroundColor Yellow
    Write-Host "  2) Connect earphones, start Spotify playback + launch BGMI" -ForegroundColor Yellow
    Write-Host "  3) Confirm HearGate Listening toggle is ON" -ForegroundColor Yellow
    Read-Host "Press ENTER to start T+0 soak baseline"

    $permMatches = @(Invoke-Adb -ArgList @('shell', 'dumpsys', 'package', $PackageName) | Select-String -Pattern 'INTERNET')
    $internetAbsent = ($permMatches.Count -eq 0)
    if ($internetAbsent) {
        Write-Log "Privacy Check [T+0]: PASS - android.permission.INTERNET is ABSENT from dumpsys package $PackageName."
    } else {
        Write-Log "Privacy Check [T+0]: FAIL - Unexpected INTERNET match in dumpsys package:"
        foreach ($pm in $permMatches) { Write-Log "  $pm" }
    }

    $soakStartPid = Get-AppPid
    $soakT0Mem = Get-AppMemInfo
    $soakT0Temp = Get-BatteryTempC
    & $Adb logcat -c | Out-Null
    Write-Log ("T+0 Baseline: PID={0} | TOTAL PSS={1} kB ({2} MB) | SWAP PSS={3} kB | BatteryTemp={4} C" -f `
        $soakStartPid, $soakT0Mem.TotalPssKb, $soakT0Mem.TotalPssMb, $soakT0Mem.SwapPssKb, $soakT0Temp)

    $soakPromptMap = @{
        3  = "Nirmal"
        6  = "Sharath"
        9  = "Hey Niranjan"
        12 = "Hey see me"
        15 = "Niranjan"
    }

    $soakPolls = New-Object System.Collections.Generic.List[object]
    $soakCallouts = New-Object System.Collections.Generic.List[object]
    $pidRestarts = 0
    $peakSoakPssKb = $soakT0Mem.TotalPssKb
    $maxSoakDecodeMs = 0

    $soakPolls.Add([PSCustomObject]@{
        minute       = 0
        pid          = $soakStartPid
        pidChanged   = $false
        totalPssKb   = $soakT0Mem.TotalPssKb
        swapPssKb    = $soakT0Mem.SwapPssKb
        totalPssMb   = $soakT0Mem.TotalPssMb
        batteryTempC = $soakT0Temp
        matchedCount = 0
        maxDecodeMs  = 0
    })

    for ($min = 1; $min -le 15; $min++) {
        Write-Host ("  [Phase D Soak] Waiting 60s for T+{0}m poll..." -f $min) -ForegroundColor DarkGray
        Start-Sleep -Seconds 60

        $curPid = Get-AppPid
        $curMem = Get-AppMemInfo
        $curTemp = Get-BatteryTempC
        $pidChanged = ([string]::IsNullOrEmpty($curPid) -or ($curPid -ne $soakStartPid))
        if ($pidChanged) {
            $pidRestarts++
            Write-Host ("  [CRITICAL WARNING T+{0}m] PID CHANGED/MISSING! Expected={1} Actual=`"{2}`"" -f $min, $soakStartPid, $curPid) -ForegroundColor Red
        }
        if ($curMem.TotalPssKb -gt $peakSoakPssKb) {
            $peakSoakPssKb = $curMem.TotalPssKb
        }

        $pollRaw = Invoke-Adb -ArgList @('logcat', '-d', '-s', 'HearGateLive')
        & $Adb logcat -c | Out-Null
        $pollLive = @($pollRaw | Where-Object { $_ -match 'HearGateLive' } | ForEach-Object { Parse-HearGateLiveLine -Line $_ })
        $pollMatched = @($pollLive | Where-Object { $_.Matched })
        $pollDecodes = @($pollLive | Where-Object { $null -ne $_.DecodeMs } | ForEach-Object { $_.DecodeMs })
        $pollMaxDec = if ($pollDecodes.Count -gt 0) { [int](($pollDecodes | Measure-Object -Maximum).Maximum) } else { 0 }
        if ($pollMaxDec -gt $maxSoakDecodeMs) { $maxSoakDecodeMs = $pollMaxDec }

        $pollFlag = if ($pidChanged) { " [CRITICAL: PID_CHANGED]" } else { "" }
        Write-Log ("T+{0:00}m Poll{1}: PID={2} | PSS={3} kB ({4} MB) | SWAP={5} kB | Temp={6} C | MatchedLines={7} | MaxDecodeMs={8}" -f `
            $min, $pollFlag, $(if ($curPid) { $curPid } else { "MISSING" }), $curMem.TotalPssKb, $curMem.TotalPssMb, `
            $curMem.SwapPssKb, $curTemp, $pollMatched.Count, $pollMaxDec)

        foreach ($ml in $pollMatched) {
            Write-Log ("    SOAK_MATCH: $($ml.RawLine)")
        }
        foreach ($dl in @($pollLive | Where-Object { $null -ne $_.DecodeMs -and -not $_.Matched })) {
            Write-Log ("    SOAK_DECODE: $($dl.RawLine)")
        }

        $soakPolls.Add([PSCustomObject]@{
            minute       = $min
            pid          = $curPid
            pidChanged   = $pidChanged
            totalPssKb   = $curMem.TotalPssKb
            swapPssKb    = $curMem.SwapPssKb
            totalPssMb   = $curMem.TotalPssMb
            batteryTempC = $curTemp
            matchedCount = $pollMatched.Count
            maxDecodeMs  = $pollMaxDec
        })

        if ($soakPromptMap.ContainsKey($min)) {
            $cueText = $soakPromptMap[$min]
            Write-Host ""
            Write-Host "======================================================================" -ForegroundColor Yellow
            Write-Host ("  [T+{0}m LIVE SOAK CHECK] CALL OUT NOW: `"{1}`"" -f $min, $cueText) -ForegroundColor Yellow
            Write-Host "======================================================================" -ForegroundColor Yellow
            & $Adb logcat -c | Out-Null
            Read-Host ("Speak `"{0}`" and press ENTER when finished" -f $cueText)
            Start-Sleep -Seconds 3

            $cueRaw = Invoke-Adb -ArgList @('logcat', '-d', '-s', 'HearGateLive')
            & $Adb logcat -c | Out-Null
            $cueLive = @($cueRaw | Where-Object { $_ -match 'HearGateLive' } | ForEach-Object { Parse-HearGateLiveLine -Line $_ })
            $cueAsr = @($cueLive | Where-Object { $_.RawLine -match 'ASR_RAW=|KWS_HIT=' })
            $cueMatched = @($cueAsr | Where-Object { $_.Matched })
            $cueDecodes = @($cueAsr | Where-Object { $null -ne $_.DecodeMs } | ForEach-Object { $_.DecodeMs })
            foreach ($cd in $cueDecodes) {
                if ($cd -gt $maxSoakDecodeMs) { $maxSoakDecodeMs = [int]$cd }
            }

            $duckReply = ""
            while ($duckReply -notin @('y', 'n')) {
                $ans = Read-Host "Ducking + Voice Replay worked? (y/n)"
                if ($ans) { $duckReply = $ans.Trim().ToLowerInvariant() }
            }
            $duckWorked = ($duckReply -eq 'y')
            $cueAsrMatched = ($cueMatched.Count -gt 0)

            $cueSel = if ($cueMatched.Count -gt 0) { $cueMatched[0] } elseif ($cueAsr.Count -gt 0) { $cueAsr[$cueAsr.Count - 1] } else { $null }
            $cueDecMs = if ($null -ne $cueSel -and $null -ne $cueSel.DecodeMs) { $cueSel.DecodeMs } else { "" }
            $cueSnr = if ($null -ne $cueSel -and $null -ne $cueSel.SnrRms) { $cueSel.SnrRms } else { "" }
            $cueAsrRaw = if ($null -ne $cueSel) { $cueSel.AsrRaw } else { "" }
            $cueReason = if ($null -ne $cueSel) { $cueSel.Reason } else { "no_decode" }

            Write-Log ("T+{0:00}m SOAK CALLOUT `"{1}`": Duck+Replay={2} | ASRMatched={3} | decodeMs={4} | snrRms={5} | ASR_RAW=`"{6}`" | reason={7}" -f `
                $min, $cueText, $duckReply, $cueAsrMatched, $cueDecMs, $cueSnr, $cueAsrRaw, $cueReason)
            foreach ($cl in $cueAsr) { Write-Log "    CALLOUT_LOG: $($cl.RawLine)" }

            $soakRow = [PSCustomObject]@{
                utterance_id   = "D_T$min"
                phase          = "PhaseD_Soak"
                group          = "D_LiveCallout"
                spoken_text    = $cueText
                expected_match = $true
                actual_matched = $cueAsrMatched
                result         = $(if ($cueAsrMatched -and $duckWorked) { "TP" } else { "FN" })
                snrRms         = $cueSnr
                durMs          = $(if ($null -ne $cueSel -and $null -ne $cueSel.DurMs) { $cueSel.DurMs } else { "" })
                decodeMs       = $cueDecMs
                phonDist       = $(if ($null -ne $cueSel -and $null -ne $cueSel.PhonDist) { $cueSel.PhonDist } else { "" })
                ASR_RAW        = $cueAsrRaw
                reason         = "duck_replay=$duckReply;$cueReason"
                duckReplayOk   = $duckWorked
            }
            $soakCallouts.Add($soakRow)
            $ThisRunRows.Add($soakRow)
        }
    }

    $State.phaseD = [PSCustomObject]@{
        completedAt     = (Get-Date -Format 'o')
        internetAbsent  = $internetAbsent
        soakStartPid    = $soakStartPid
        pidRestarts     = $pidRestarts
        peakPssKb       = $peakSoakPssKb
        peakPssMb       = [math]::Round($peakSoakPssKb / 1024.0, 1)
        maxDecodeMs     = $maxSoakDecodeMs
        polls           = @($soakPolls)
        callouts        = @($soakCallouts)
    }
}

# -----------------------------------------------------------------------------
# End-of-Run PID/Memory & Save State + CSV
# -----------------------------------------------------------------------------
$endPid = Get-AppPid
$endMem = Get-AppMemInfo
$startPidRef = if ($State.startPreflight) { $State.startPreflight.pid } else { $startPid }
$pidSame = (-not [string]::IsNullOrEmpty($startPidRef) -and ($startPidRef -eq $endPid))

$State.endPreflight = [PSCustomObject]@{
    timestamp  = (Get-Date -Format 'o')
    pid        = $endPid
    totalPssKb = $endMem.TotalPssKb
    swapPssKb  = $endMem.SwapPssKb
    totalPssMb = $endMem.TotalPssMb
    pidSame    = $pidSame
}

$State | ConvertTo-Json -Depth 8 | Set-Content -Path $StatePath -Encoding UTF8

$AllExportRows = New-Object System.Collections.Generic.List[object]
if ($null -ne $State.phaseA -and $null -ne $State.phaseA.records) {
    foreach ($r in @($State.phaseA.records)) { $AllExportRows.Add($r) }
}
if ($null -ne $State.phaseB -and $null -ne $State.phaseB.records) {
    foreach ($r in @($State.phaseB.records)) { $AllExportRows.Add($r) }
}
if ($null -ne $State.phaseC -and $null -ne $State.phaseC.records) {
    foreach ($r in @($State.phaseC.records)) { $AllExportRows.Add($r) }
}
if ($null -ne $State.phaseD -and $null -ne $State.phaseD.callouts) {
    foreach ($r in @($State.phaseD.callouts)) { $AllExportRows.Add($r) }
}

if ($AllExportRows.Count -gt 0) {
    $AllExportRows | Select-Object utterance_id, phase, group, spoken_text, expected_match, actual_matched, result, snrRms, durMs, decodeMs, phonDist, ASR_RAW, reason |
        Export-Csv -Path $CsvPath -NoTypeInformation -Encoding UTF8
} elseif ($ThisRunRows.Count -gt 0) {
    $ThisRunRows | Select-Object utterance_id, phase, group, spoken_text, expected_match, actual_matched, result, snrRms, durMs, decodeMs, phonDist, ASR_RAW, reason |
        Export-Csv -Path $CsvPath -NoTypeInformation -Encoding UTF8
} else {
    [PSCustomObject]@{
        utterance_id = "NONE"; phase = $PhaseUpper; group = "NO_UTTERANCES"; spoken_text = ""
        expected_match = ""; actual_matched = ""; result = ""; snrRms = ""; durMs = ""
        decodeMs = ""; phonDist = ""; ASR_RAW = ""; reason = "no_utterances_executed"
    } | Export-Csv -Path $CsvPath -NoTypeInformation -Encoding UTF8
}

# -----------------------------------------------------------------------------
# Build End-of-Run Summary & Automated Verdict across All Available State
# -----------------------------------------------------------------------------
function Get-GroupCounts {
    param([object[]]$Records, [string]$GroupFilter = $null)
    $filtered = if ($GroupFilter) { @($Records | Where-Object { $_.group -eq $GroupFilter }) } else { @($Records) }
    $tp = @($filtered | Where-Object { $_.result -eq "TP" }).Count
    $fn = @($filtered | Where-Object { $_.result -eq "FN" }).Count
    $tn = @($filtered | Where-Object { $_.result -eq "TN" }).Count
    $fp = @($filtered | Where-Object { $_.result -eq "FP" }).Count
    return [PSCustomObject]@{ Total = $filtered.Count; TP = $tp; FN = $fn; TN = $tn; FP = $fp }
}

Write-Log ""
Write-Log "======================================================================"
Write-Log "END-OF-RUN SUMMARY & VERDICT"
Write-Log "======================================================================"
Write-Log ("VoiceSource    : {0}" -f $State.voiceSource)
Write-Log ("Start PID      : {0} | TOTAL PSS: {1} kB ({2} MB) | SWAP PSS: {3} kB" -f `
    $State.startPreflight.pid, $State.startPreflight.totalPssKb, $State.startPreflight.totalPssMb, $State.startPreflight.swapPssKb)
Write-Log ("End PID        : {0} | TOTAL PSS: {1} kB ({2} MB) | SWAP PSS: {3} kB | Same PID: {4}" -f `
    $endPid, $endMem.TotalPssKb, $endMem.TotalPssMb, $endMem.SwapPssKb, $pidSame)

$allDecodeVals = New-Object System.Collections.Generic.List[double]
$peakPssList = New-Object System.Collections.Generic.List[int]
if ($State.startPreflight -and $State.startPreflight.totalPssKb -gt 0) { $peakPssList.Add([int]$State.startPreflight.totalPssKb) }
if ($endMem.TotalPssKb -gt 0) { $peakPssList.Add([int]$endMem.TotalPssKb) }

# Phase A Metrics
$pATrapsFp = $null
$pASilenceFp = $null
$pAIndTp = $null
$pAEngTp = $null
$pADecP50 = $null
$pADecP95 = $null
if ($null -ne $State.phaseA) {
    $aRecs = @($State.phaseA.records)
    $gA1 = Get-GroupCounts -Records $aRecs -GroupFilter "A1_IndianNames"
    $gA2 = Get-GroupCounts -Records $aRecs -GroupFilter "A2_EnglishTargets"
    $gA3 = Get-GroupCounts -Records $aRecs -GroupFilter "A3_Traps"
    $pAIndTp = $gA1.TP
    $pAEngTp = $gA2.TP
    $pATrapsFp = $gA3.FP
    $pASilenceFp = [int]$State.phaseA.silenceFpCount

    $aDec = @($aRecs | Where-Object { "$($_.decodeMs)" -match '^\d+$' -and [int]$_.decodeMs -gt 0 } | ForEach-Object { [double]$_.decodeMs })
    foreach ($v in $aDec) { $allDecodeVals.Add($v) }
    $aDecMin = if ($aDec.Count -gt 0) { [math]::Round(($aDec | Measure-Object -Minimum).Minimum, 1) } else { $null }
    $pADecP50 = Get-Percentile -Values $aDec -Percentile 50
    $pADecP95 = Get-Percentile -Values $aDec -Percentile 95
    $aDecMax = if ($aDec.Count -gt 0) { [math]::Round(($aDec | Measure-Object -Maximum).Maximum, 1) } else { $null }

    Write-Log ("Phase A1 Indian Names  : TP={0}/15 FN={1} (Target >= 11/15)" -f $gA1.TP, $gA1.FN)
    Write-Log ("Phase A2 English       : TP={0}/6  FN={1} (Target >= 5/6)" -f $gA2.TP, $gA2.FN)
    Write-Log ("Phase A3 Traps         : TN={0}/15 FP={1} (Target 0 FP)" -f $gA3.TN, $gA3.FP)
    Write-Log ("Phase A4 Silence Floor : FP={0} (Target 0 FP)" -f $pASilenceFp)
    Write-Log ("Phase A decodeMs       : Min={0}ms | P50={1}ms | P95={2}ms | Max={3}ms (Target P50<=260ms, P95<=350ms)" -f `
        $aDecMin, $pADecP50, $pADecP95, $aDecMax)
} else {
    Write-Log "Phase A Metrics        : [NOT RUN YET]"
}

# Phase B Metrics
if ($null -ne $State.phaseB) {
    $bRecs = @($State.phaseB.records)
    $gB = Get-GroupCounts -Records $bRecs
    $bDec = @($bRecs | Where-Object { "$($_.decodeMs)" -match '^\d+$' -and [int]$_.decodeMs -gt 0 } | ForEach-Object { [double]$_.decodeMs })
    foreach ($v in $bDec) { $allDecodeVals.Add($v) }
    Write-Log ("Phase B Dynamic Swap   : TP={0} FN={1} TN={2} FP={3}" -f $gB.TP, $gB.FN, $gB.TN, $gB.FP)
} else {
    Write-Log "Phase B Metrics        : [NOT RUN YET]"
}

# Phase C Metrics
if ($null -ne $State.phaseC) {
    $cRecs = @($State.phaseC.records)
    $gC = Get-GroupCounts -Records $cRecs
    $cDec = @($cRecs | Where-Object { "$($_.decodeMs)" -match '^\d+$' -and [int]$_.decodeMs -gt 0 } | ForEach-Object { [double]$_.decodeMs })
    foreach ($v in $cDec) { $allDecodeVals.Add($v) }
    Write-Log ("Phase C Far-Field ({0}) : TP={1} FN={2} TN={3} FP={4}" -f $State.phaseC.voiceSource, $gC.TP, $gC.FN, $gC.TN, $gC.FP)
} else {
    Write-Log "Phase C Metrics        : [NOT RUN YET]"
}

# Phase D Metrics
$pDRestarts = $null
$pDPeakMb = $null
$pDMaxDecMs = $null
$pDDuckOk = $null
if ($null -ne $State.phaseD) {
    $pDRestarts = [int]$State.phaseD.pidRestarts
    $pDPeakKb = [int]$State.phaseD.peakPssKb
    if ($pDPeakKb -gt 0) { $peakPssList.Add($pDPeakKb) }
    $pDPeakMb = [math]::Round($pDPeakKb / 1024.0, 1)
    $pDMaxDecMs = [int]$State.phaseD.maxDecodeMs
    $dCalls = @($State.phaseD.callouts)
    $pDDuckOk = @($dCalls | Where-Object { $_.duckReplayOk -eq $true }).Count
    $dAsrTp = @($dCalls | Where-Object { $_.actual_matched -eq $true }).Count
    Write-Log ("Phase D Soak           : PID Restarts={0} | Peak PSS={1} kB ({2} MB) | Max decodeMs={3}ms | Duck+Replay={4}/5 | Soak ASR Hits={5}/5 | INTERNET Absent={6}" -f `
        $pDRestarts, $pDPeakKb, $pDPeakMb, $pDMaxDecMs, $pDDuckOk, $dAsrTp, $State.phaseD.internetAbsent)
} else {
    Write-Log "Phase D Soak           : [NOT RUN YET]"
}

$overallPeakKb = if ($peakPssList.Count -gt 0) { [int](($peakPssList | Measure-Object -Maximum).Maximum) } else { 0 }
$overallPeakMb = [math]::Round($overallPeakKb / 1024.0, 1)
Write-Log ("Overall Peak PSS       : {0} kB ({1} MB)" -f $overallPeakKb, $overallPeakMb)

if ($allDecodeVals.Count -gt 0) {
    $allArr = $allDecodeVals.ToArray()
    Write-Log ("Combined decodeMs      : Min={0}ms | P50={1}ms | P95={2}ms | Max={3}ms (N={4})" -f `
        [math]::Round(($allArr | Measure-Object -Minimum).Minimum, 1),
        (Get-Percentile -Values $allArr -Percentile 50),
        (Get-Percentile -Values $allArr -Percentile 95),
        [math]::Round(($allArr | Measure-Object -Maximum).Maximum, 1),
        $allArr.Count)
}

# Automated Verdict Logic
$revertReasons = New-Object System.Collections.Generic.List[string]
$tuneReasons = New-Object System.Collections.Generic.List[string]
$missingPhases = New-Object System.Collections.Generic.List[string]

if ($null -ne $State.phaseA) {
    if ($pASilenceFp -gt 0) { $revertReasons.Add("Phase A Silence FP=$pASilenceFp (>0)") }
    if ($pATrapsFp -ge 2) {
        $revertReasons.Add("Phase A Traps FP=$pATrapsFp (>=2)")
    } elseif ($pATrapsFp -eq 1) {
        $fpTrapItems = @($State.phaseA.records | Where-Object { $_.group -eq "A3_Traps" -and $_.result -eq "FP" } | ForEach-Object { $_.spoken_text })
        $tuneReasons.Add("Phase A Traps FP=1 ($($fpTrapItems -join ', '))")
    }
    if ($pAIndTp -lt 11) { $revertReasons.Add("Phase A Indian Names=$pAIndTp/15 (<11/15)") }
    if ($pAEngTp -lt 5) { $revertReasons.Add("Phase A English=$pAEngTp/6 (<5/6)") }
    if ($null -ne $pADecP50 -and $pADecP50 -gt 260) { $revertReasons.Add("Phase A decodeMs P50=${pADecP50}ms (>260ms)") }
    if ($null -ne $pADecP95 -and $pADecP95 -gt 350) { $revertReasons.Add("Phase A decodeMs P95=${pADecP95}ms (>350ms)") }
} else {
    $missingPhases.Add("PhaseA")
}

if ($null -eq $State.phaseB) { $missingPhases.Add("PhaseB") }
if ($null -eq $State.phaseC) { $missingPhases.Add("PhaseC") }

if ($null -ne $State.phaseD) {
    if ($pDRestarts -gt 0) { $revertReasons.Add("Phase D PID Restarts=$pDRestarts (>0)") }
    if ($pDPeakMb -gt 450.0) { $revertReasons.Add("Phase D Peak PSS=${pDPeakMb}MB (>450MB)") }
    if ($pDMaxDecMs -gt 450) { $revertReasons.Add("Phase D Soak Max decodeMs=${pDMaxDecMs}ms (>450ms)") }
    if ($pDDuckOk -lt 4) { $revertReasons.Add("Phase D Duck+Replay=$pDDuckOk/5 (<4/5)") }
    if (-not $State.phaseD.internetAbsent) { $revertReasons.Add("INTERNET permission unexpectedly detected") }
} else {
    $missingPhases.Add("PhaseD")
}

$verdict = if ($revertReasons.Count -gt 0) {
    "REVERT_TO_STEP4"
} elseif ($tuneReasons.Count -gt 0) {
    "TUNE_HOTWORDS"
} elseif ($missingPhases.Count -gt 0) {
    "INCOMPLETE_PASS_SO_FAR (Missing: $($missingPhases -join ', ') - run remaining phases for final FREEZE_STEP5 verdict)"
} else {
    "FREEZE_STEP5"
}

Write-Log ""
Write-Log "**********************************************************************"
Write-Log ("  AUTOMATED VERDICT : {0}" -f $verdict)
foreach ($rr in $revertReasons) { Write-Log ("    [REVERT TRIGGER] {0}" -f $rr) }
foreach ($tr in $tuneReasons) { Write-Log ("    [TUNE TRIGGER]   {0}" -f $tr) }
if ($verdict -eq "FREEZE_STEP5") {
    Write-Log "    All Phase A + Phase D release gates passed cleanly!"
}
Write-Log "**********************************************************************"
Write-Log ("Saved human-readable report : {0}" -f $ReportPath)
Write-Log ("Saved timestamped CSV       : {0}" -f $CsvPath)
Write-Log ("Saved cumulative state JSON : {0}" -f $StatePath)

$Global:LiveOut | Set-Content -Path $ReportPath -Encoding UTF8
