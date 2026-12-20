$ErrorActionPreference = "Continue"
$Adb = "C:\Users\niran\AppData\Local\Android\Sdk\platform-tools\adb.exe"
$Dev = "00302766K012993"
$Pkg = "com.heargate.app"
$Report = "c:\Users\niran\Downloads\IQOO Hackathon\HearGate\scripts\smart_power_verify_report.txt"

function Log-Out {
    param([string]$Line)
    Write-Host $Line
    Add-Content -Path $Report -Value $Line
}

"" | Set-Content -Path $Report
Log-Out ("=== HearGate Smart Power & Hey-Fix Verification (" + (Get-Date -Format "yyyy-MM-dd HH:mm:ss") + ") ===")

$devs = & $Adb devices
if (($devs | Out-String) -notmatch $Dev) {
    Log-Out "ERROR: Device $Dev not attached."
    exit 1
}

$pidStart = (& $Adb -s $Dev shell pidof $Pkg).Trim()
Log-Out "Start PID: $pidStart"
Log-Out "--- Serialized parakeet_hotwords.txt ---"
(& $Adb -s $Dev shell "run-as $Pkg cat files/parakeet_hotwords.txt") | ForEach-Object { Log-Out ("  " + $_) }

Log-Out ""
Log-Out "=== CHECK A: No 'Hey' Hallucination + Bare Word & Name Matching ==="
Write-Host "Ensure Protection Active ON & Home & Care selected (active words: Parcel, Mom, Niranjan)."
Read-Host "Press ENTER to clear logcat and start Check A"
& $Adb -s $Dev logcat -c
Write-Host "Speak 4 items (~1.5s pause between each):"
Write-Host "  1) Normal unrelated sentence: 'The weather looks nice today'"
Write-Host "  2) Bare context word: 'Parcel' (or 'Mom')"
Write-Host "  3) Bare personal name: 'Niranjan'"
Write-Host "  4) Optional Hey + Name: 'Hey Niranjan'"
Read-Host "Press ENTER after speaking all 4 items"
Start-Sleep -Seconds 2
$logsA = & $Adb -s $Dev logcat -d | Select-String -Pattern "ASR_RAW|PARAKEET_HOTWORDS|triggered|Ducking|HearGateLive"
$logsA | ForEach-Object { Log-Out ("  " + $_.Line) }

Log-Out ""
Log-Out "=== CHECK B: Defaults Without Headphones (Pocket=ON, Auto-Sleep=OFF) ==="
Write-Host "Ensure NO headphones connected (disconnect Bluetooth headphones), phone on desk lit up, Home tab open."
Read-Host "Press ENTER to capture Check B Home pill & decodeMs"
& $Adb -s $Dev shell uiautomator dump /sdcard/ui_chk_b.xml | Out-Null
$uiB = & $Adb -s $Dev shell cat /sdcard/ui_chk_b.xml
& $Adb -s $Dev shell rm /sdcard/ui_chk_b.xml | Out-Null
if ($uiB -match "Listening privately") { Log-Out "  Home UI Pill: Listening privately" } else { Log-Out "  Home UI Pill: NOT 'Listening privately' (check routing/Home tab)" }
(& $Adb -s $Dev logcat -d | Select-String -Pattern "decodeMs=|HG_DIAG" | Select-Object -Last 6) | ForEach-Object { Log-Out ("  " + $_.Line) }

Log-Out ""
Log-Out "=== CHECK C: Smart Pocket Mode Entry + YAMNet Hazard Invariant ==="
& $Adb -s $Dev logcat -c
Write-Host "Cover the top proximity/light sensor completely (dark palm/pocket) for 5-6 seconds."
Read-Host "Keep sensor covered and press ENTER after 5-6 seconds"
Start-Sleep -Seconds 1
& $Adb -s $Dev shell uiautomator dump /sdcard/ui_chk_c.xml | Out-Null
$uiC = & $Adb -s $Dev shell cat /sdcard/ui_chk_c.xml
& $Adb -s $Dev shell rm /sdcard/ui_chk_c.xml | Out-Null
if ($uiC -match "Pocket Mode") { Log-Out "  Pocket Pill: Pocket Mode · Hazards active" } else { Log-Out "  Pocket Pill: NOT detected on screen (check Notification/Home)" }
(& $Adb -s $Dev logcat -d | Select-String -Pattern "HG_SMART|HG_DIAG" | Select-Object -Last 8) | ForEach-Object { Log-Out ("  " + $_.Line) }
Write-Host "While STILL covered, clap loudly or play a siren/alarm for 3 seconds (testing YAMNet)..."
Start-Sleep -Seconds 4
(& $Adb -s $Dev logcat -d | Select-String -Pattern "SIREN|ALARM|BABY_CRY|DOORBELL|HORN|YAMNet" | Select-Object -Last 6) | ForEach-Object { Log-Out ("  " + $_.Line) }

Log-Out ""
Log-Out "=== CHECK D: Instant 0 ms Pocket Exit ==="
& $Adb -s $Dev logcat -c
Write-Host "Uncover the proximity/light sensor NOW, wait 1s, then say 'Niranjan' or 'Parcel'."
Read-Host "Press ENTER after uncovering & speaking"
Start-Sleep -Seconds 1
(& $Adb -s $Dev logcat -d | Select-String -Pattern "HG_SMART|ASR_RAW|loadMs=|HG_DIAG" | Select-Object -Last 10) | ForEach-Object { Log-Out ("  " + $_.Line) }

Log-Out ""
Log-Out "=== CHECK E: Headphone Auto-Sleep + CPU Drop ==="
Write-Host "With NO headphones connected, open Settings -> Power & Sensors."
Read-Host "Press ENTER right BEFORE toggling 'Headphone Auto-Sleep' ON"
& $Adb -s $Dev logcat -c
Write-Host "Now toggle 'Headphone Auto-Sleep' ON (keep headphones disconnected)."
Read-Host "Press ENTER 3 seconds after toggling ON"
(& $Adb -s $Dev logcat -d | Select-String -Pattern "HG_SMART|HG_DIAG" | Select-Object -Last 6) | ForEach-Object { Log-Out ("  " + $_.Line) }
(& $Adb -s $Dev shell dumpsys activity services $Pkg | Select-String -Pattern "ServiceRecord|isForeground") | ForEach-Object { Log-Out ("  FGS: " + $_.Line.Trim()) }
(& $Adb -s $Dev shell "top -n 1 -b | grep -i heargate") | ForEach-Object { Log-Out ("  TOP_STANDBY: " + $_) }

& $Adb -s $Dev logcat -c
Write-Host "Now toggle 'Headphone Auto-Sleep' OFF (or connect headphones)."
Read-Host "Press ENTER 3 seconds after toggling OFF / connecting headphones"
(& $Adb -s $Dev logcat -d | Select-String -Pattern "HG_SMART|HG_DIAG" | Select-Object -Last 6) | ForEach-Object { Log-Out ("  " + $_.Line) }

Log-Out ""
Log-Out "=== CHECK F: Final Memory & PID Check ==="
$pidEnd = (& $Adb -s $Dev shell pidof $Pkg).Trim()
Log-Out "End PID: $pidEnd (same=$($pidStart -eq $pidEnd))"
(& $Adb -s $Dev shell dumpsys meminfo $Pkg | Select-String -Pattern "TOTAL PSS|TOTAL SWAP PSS") | ForEach-Object { Log-Out ("  " + $_.Line.Trim()) }
Log-Out "=== REPORT SAVED TO $Report ==="
