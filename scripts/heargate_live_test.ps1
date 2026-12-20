<#
.SYNOPSIS
    HearGate Live A/B Verification Harness (4-Phase On-Device Mic & Logcat Runner).
    Tests silence baseline, normal English, 5x target name callouts, and 10 hard negatives,
    capturing live HearGateLive telemetry and TOTAL PSS memory to scripts/last_test_report.txt.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts/heargate_live_test.ps1 -SpeakerLabel "PrimaryVoice_1.5m"
    powershell -ExecutionPolicy Bypass -File scripts/heargate_live_test.ps1 -SpeakerLabel "SecondSpeaker_2m"
#>
param(
    [string]$SpeakerLabel = "PrimarySpeaker",
    [int]$UtteranceWindowSec = 4,
    [int]$CooldownGapSec = 5,
    [switch]$AutoAdvance
)

$ErrorActionPreference = 'Continue'
$Adb = 'C:\Users\niran\AppData\Local\Android\Sdk\platform-tools\adb.exe'
$ReportPath = Join-Path $PSScriptRoot 'last_test_report.txt'
$Transcript = New-Object System.Collections.Generic.List[string]

function Write-Both {
    param([string]$Line)
    Write-Host $Line
    $Transcript.Add($Line)
}

function Capture-NewLiveLogs {
    $lines = & $Adb logcat -d -s HearGateLive 2>&1
    & $Adb logcat -c | Out-Null
    return @($lines | Where-Object { $_ -match 'HearGateLive' })
}

function Run-PromptStep {
    param(
        [int]$Index,
        [string]$Category,
        [string]$Phrase,
        [bool]$ExpectTrigger
    )

    if (-not $AutoAdvance) {
        Write-Host ""
        Read-Host "[$Index] Press ENTER, then say: `"$Phrase`" ($UtteranceWindowSec s window)"
    } else {
        Write-Host ""
        Write-Host "[$Index] Speak NOW ($UtteranceWindowSec s): `"$Phrase`""
    }

    & $Adb logcat -c | Out-Null
    Start-Sleep -Seconds $UtteranceWindowSec

    $captured = Capture-NewLiveLogs
    $asrLines = @($captured | Where-Object { $_ -match 'ASR_RAW=|KWS_HIT=' })
    $matchedLines = @($asrLines | Where-Object { $_ -match 'matched=true|KWS_HIT=' })
    $skippedLines = @($captured | Where-Object { $_ -match 'skipped=low_snr' })

    $passed = if ($ExpectTrigger) { $matchedLines.Count -gt 0 } else { $matchedLines.Count -eq 0 }
    $status = if ($passed) { "PASS" } else { "FAIL" }

    Write-Both ("[$status] #$Index ($Category) Prompt=`"$Phrase`" | ExpectTrigger=$ExpectTrigger | MatchedCount=$($matchedLines.Count) | SkippedLowSnr=$($skippedLines.Count)")
    foreach ($l in $asrLines) {
        Write-Both ("       $l")
    }
    foreach ($l in $skippedLines) {
        Write-Both ("       $l")
    }
    if ($asrLines.Count -eq 0 -and $skippedLines.Count -eq 0) {
        Write-Both "       (No ASR_RAW, KWS_HIT, or skipped=low_snr event logged during window)"
    }

    if ($ExpectTrigger -and $CooldownGapSec -gt 0) {
        Start-Sleep -Seconds $CooldownGapSec
    }

    return [PSCustomObject]@{
        Category = $Category
        Phrase = $Phrase
        ExpectTrigger = $ExpectTrigger
        Passed = $passed
        MatchedCount = $matchedLines.Count
    }
}

Write-Both "======================================================================"
Write-Both "HearGate Live A/B Test Report - $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
Write-Both "SpeakerLabel: $SpeakerLabel"
Write-Both "======================================================================"

# Phase 1: Preflight & Hardware / Meminfo Check
Write-Both ""
Write-Both "--- PHASE 1: Device Preflight & Memory Baseline ---"
$devOut = & $Adb devices -l 2>&1
foreach ($d in $devOut) { Write-Both "ADB: $d" }

$memStart = & $Adb shell dumpsys meminfo com.heargate.app 2>&1 | Select-String 'TOTAL PSS'
Write-Both "Start Memory: $($memStart -join ' | ')"

& $Adb shell am start -n com.heargate.app/.MainActivity | Out-Null
Write-Both "Ensure HearGate Listening toggle is ON on phone and Target Name (e.g. Niranjan) is active."
if (-not $AutoAdvance) {
    Read-Host "Press ENTER once HearGate shows LISTENING / Listening for Alerts"
}
$allLogsBeforeClear = & $Adb logcat -d -s HearGateLive 2>&1 | Where-Object { $_ -match 'HearGateLive' }
$preflightLogs = Capture-NewLiveLogs
foreach ($l in $preflightLogs) { Write-Both "PREFLIGHT: $l" }
$kwsLoadedLine = @($preflightLogs + $allLogsBeforeClear | Where-Object { $_ -match 'KWS_LOADED' }) | Select-Object -Last 1
if ($kwsLoadedLine) {
    Write-Both "PREFLIGHT KWS: $kwsLoadedLine"
} else {
    Write-Both "PREFLIGHT KWS: (No KWS_LOADED in buffer yet - toggle Listening OFF->ON on phone to emit startup lines)"
}

# Phase 2: Quiet Room Baseline
Write-Both ""
Write-Both "--- PHASE 2: 6s Quiet Room Noise Floor Baseline ---"
Write-Host "Stay SILENT for 6 seconds..."
& $Adb logcat -c | Out-Null
Start-Sleep -Seconds 6
$silenceLogs = Capture-NewLiveLogs
$silenceFps = @($silenceLogs | Where-Object { $_ -match 'matched=true|KWS_HIT=' })
foreach ($l in $silenceLogs) { Write-Both "SILENCE: $l" }
Write-Both ("Phase 2 Silence False Positives: $($silenceFps.Count)")

# Phase 3: Normal English Baseline (4 utterances)
Write-Both ""
Write-Both "--- PHASE 3: Normal English Calibration Sanity (4 Utterances) ---"
$p3Prompts = @(
    "Hello",
    "Hello",
    "Hey see me",
    "Hey see me"
)
$p3Results = @()
$idx = 1
foreach ($p in $p3Prompts) {
    $p3Results += Run-PromptStep -Index $idx -Category "NormalEnglish" -Phrase $p -ExpectTrigger $true
    $idx++
}

# Phase 4: 5x Target Name + 10 Hard Negatives
Write-Both ""
Write-Both "--- PHASE 4: 5x Target Name + 10 Hard Negatives ---"
$p4PosPrompts = @(
    "Hey Niranjan",
    "Hey Niranjan",
    "Hey Niranjan",
    "Hey Niranjan",
    "Hey Niranjan"
)
$p4HardNegatives = @(
    "running",
    "ringing",
    "Hey man",
    "Hey random",
    "Hey orange",
    "He didn't",
    "engine",
    "Please check that file today",
    "Turn on the lights now",
    "Are you coming to dinner"
)

$p4PosResults = @()
foreach ($p in $p4PosPrompts) {
    $p4PosResults += Run-PromptStep -Index $idx -Category "TargetName" -Phrase $p -ExpectTrigger $true
    $idx++
}

$p4NegResults = @()
foreach ($p in $p4HardNegatives) {
    $p4NegResults += Run-PromptStep -Index $idx -Category "HardNegative" -Phrase $p -ExpectTrigger $false
    $idx++
}

$memEnd = & $Adb shell dumpsys meminfo com.heargate.app 2>&1 | Select-String 'TOTAL PSS'
$p3Pass = @($p3Results | Where-Object { $_.Passed }).Count
$p4PosPass = @($p4PosResults | Where-Object { $_.Passed }).Count
$p4NegPass = @($p4NegResults | Where-Object { $_.Passed }).Count
$p4NegFp = $p4HardNegatives.Count - $p4NegPass

Write-Both ""
Write-Both "======================================================================"
Write-Both "FINAL SCORECARD ($SpeakerLabel)"
Write-Both "  Phase 2 Silence FPs        : $($silenceFps.Count)"
Write-Both "  Phase 3 Normal English     : $p3Pass / $($p3Prompts.Count)"
Write-Both "  Phase 4 Target Name Recall : $p4PosPass / $($p4PosPrompts.Count)"
Write-Both "  Phase 4 Hard Negatives Safe: $p4NegPass / $($p4HardNegatives.Count) (False Positives=$p4NegFp)"
Write-Both "  End Memory                 : $($memEnd -join ' | ')"
Write-Both "======================================================================"

$Transcript | Set-Content -Path $ReportPath -Encoding UTF8
Write-Host ""
Write-Host "Saved full test report to: $ReportPath"
