# HearGate v3.1.0 — Session Handoff Continuation

Generated: `2026-12-19 15:17 IST` (ahead of iQOO Builders Cup Round 2 deadline: Dec 20, 2026).

---

## 1. Project & Environment Snapshot

- **Repo path:** `c:\Users\niran\Downloads\IQOO Hackathon\HearGate`
- **Active branch:** `feat/sherpa-204-parakeet-hotwords` (HEAD: `e8d566b`, `2026-12-19 09:26:03 +0530`, `"feat: implement DetectionPipeline with multi-engine audio and hazard detection"`)
  - Related branches preserved: `backup/pre-moonshine-verified-v3`, `feat/moonshine-verified-v3`, `feat/parakeet-110m-ab`, `test/step4-check`, `main`
  - Prior Step 5 commit: `7acdaa8` (`2026-12-18 21:36:04 +0530`, `"chore: save Step 5 config before Step 4 comparison branch"`)
  - Dec 15 baseline commit: `b80f2a0` (`2026-12-15 22:26:56 +0530`)
- **Device:** `00302766K012993` (`product:FroggerIND model:A069 device:Frogger`) — note intermittent USB `unauthorized`/`authorizing` prompts during session (last verified authorized at `15:10 IST`).
- **ADB path:** `C:\Users\niran\AppData\Local\Android\Sdk\platform-tools\adb.exe`
- **Java / SDK:** `JAVA_HOME=C:\InternshipTracker\jdk-21`, `ANDROID_HOME=C:\Users\niran\AppData\Local\Android\Sdk`
- **Package / Build:** `com.heargate.app` (`versionCode=4`, `versionName=3.1.0`, `minSdk=26`, `targetSdk=35`, `compileSdk=35`, `splits.abi` = `arm64-v8a` only)
- **Headset observed:** `OnePlus Nord Buds 3r` (`bt_a2dp(80)`, `AUDIO_FORMAT_AAC`, `streamVolume:10`, `mMode=0` / `MODE_NORMAL`)
- **Active runtime:** `app\libs\sherpa-onnx-2.0.4.aar` (`58,117,176` bytes) + `Parakeet-TDT-110M-INT8` (`modified_beam_search`, `maxActivePaths=8`, `blankPenalty=0.0f`, `numThreads=2`, `provider="cpu"`, `hotwordsScore=2.0f`) + `Silero VAD` (`threshold=0.32f`, `VAD_PREAMP_GAIN=3.0f`, `minSilenceDuration=0.40f`, `minSpeechDuration=0.08f`) + `YAMNet` (`yamnet.tflite`, `rms >= 0.022f`, `sirenMax >= 0.10f || sirenSum >= 0.14f`). `Zipformer KWS 3.3M` is disabled (`ENABLE_ZIPFORMER_KWS = false`).
- **Latest built & installed APK (Fix 1):**
  - Path: `c:\Users\niran\Downloads\IQOO Hackathon\HearGate\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk`
  - Installed on `00302766K012993`: `lastUpdateTime=2026-12-19 15:01:33`, `PID=18679`, `HearGateForegroundService` `isForeground=true`
- **Backups & Checkpoints:**
  - `backups\pre_fix_baseline.apk` (`239,664,449` bytes, source mtime `2026-12-19 02:01:18`)
    - SHA256: `1BE8543D340228E46C7A89A687F370953D1DE6198D3AB11362C277DFF5A53993`
  - `backups\pre_fix_src.zip` (`77,330` bytes, captured `2026-12-19 14:11:17`)
    - SHA256: `837645269847F00CA16D942D3AB11362C277DFF5A53993` -> **exact:** `837645269847F00CA16D942D3A98489293F79A400F5EC8AA35C04BA7`
  - `step5_backup.apk` (`239,664,449` bytes, repo root, listed in `.git/info/exclude`; SHA256 not recomputed this turn)
  - `backups\old_working_2days_ago.apk`: **NOT present**
  - `.tuning_snapshots\`: **not observed / not checked in this session**

---

## 2. Exact Current Repo State (Modified & Untracked Files)

### `git status -s`
```text
 M app/src/main/java/com/heargate/app/audio/AudioGateManager.kt
 M app/src/main/java/com/heargate/app/model/HearGateState.kt
?? backups/
?? scripts/fix1_diag.txt
?? scripts/phase1_batch_A.txt
?? scripts/phase1_batch_B.txt
?? scripts/phase1_batch_B2.txt
?? scripts/phase1_batch_C.txt
```

### `git diff --stat`
```text
 app/src/main/java/com/heargate/app/audio/AudioGateManager.kt |  9 +++++----
 app/src/main/java/com/heargate/app/model/HearGateState.kt    | 10 +++++++++-
 2 files changed, 14 insertions(+), 5 deletions(-)
```

### File-by-File Summary
- **`app/src/main/java/com/heargate/app/audio/AudioGateManager.kt` (uncommitted, Fix 1 — 9 lines changed):**
  - Line 208: `demoAlwaysListen` changed `attachAec = mediaPlaying` -> `attachAec = false`.
  - Lines 305–312: guarded `AcousticEchoCanceler.create(recorder.audioSessionId)` behind `if (attachAec && AcousticEchoCanceler.isAvailable())` and released/nulled any stale `aec`. Previously `attachAec` was ignored and AEC turned on unconditionally whenever media played.
  - Note: `USE_OS_NOISE_SUPPRESSOR = true` (line 51, from commit `e8d566b`) and `MediaRecorder.AudioSource.VOICE_RECOGNITION` (lines 263, 420) are still intact.
- **`app/src/main/java/com/heargate/app/model/HearGateState.kt` (uncommitted, Fix 1 — 10 lines changed):**
  - Added `KEY_GENTLE_MIX_MIGRATED = "gentle_mix_default_v1"` (line 160) and one-time migration (lines 325–330, 350) forcing persisted `mixWithoutPausing` to `true` so upgrades stop routing triggers through `requestDuckingLadder()`.
- **Already committed in `e8d566b` (Claude overnight/morning changes vs `7acdaa8` Step 5):**
  - `app/build.gradle.kts`: added `testImplementation("junit:junit:4.13.2")`.
  - `app/src/main/java/com/heargate/app/audio/AudioGateManager.kt`: flipped `USE_OS_NOISE_SUPPRESSOR = false` -> **`true`** (lines 49–51).
  - `app/src/main/java/com/heargate/app/ml/DetectionPipeline.kt`:
    - Lines 586–627: replaced `normalizeUtteranceForAsr()` peak norm (`targetPeak=0.60f`, `maxGain=10.0f`, soft-clip `0.90f`) with p80 active-frame RMS norm (`targetRms=0.10f`, `maxGain=18.0f`, `tanh` clamped `±0.85f`). Line 1865 still logs the old `ASR_TARGET_PEAK / prePeak` gain (stale diagnostic value).
    - Lines 1149–1152: changed `initSherpaVoiceEngines()` to pass `e.word + e.phoneticVariants` (all stored aliases!) into `writeParakeetHotwordsFile(targets)`.
  - `app/src/main/java/com/heargate/app/ml/DetectionPipelineDspTest.kt`: added 132-line JUnit test file.
- **Untracked artifacts:** `backups/` (`pre_fix_baseline.apk`, `pre_fix_src.zip`) and `scripts/phase1_batch_*.txt`, `scripts/fix1_diag.txt`.

---

## 3. What Happened Today (Chronological Log of Findings, Fixes & Rollbacks)

### A. Spotify Pause / Over-Ducking & Calling Audio Quality Regression
- **Root cause #1 — Spotify pausing (`FIXED` in Fix 1, verified via `dumpsys audio`):**
  - Persisted `shared_prefs/heargate_prefs.xml` had **`"mixWithoutPausing": false`** despite `HearGateState.kt:102` defaulting to `true`.
  - When `false`, `DuckingAndReplayEngine.kt:227-232` called `requestDuckingLadder()` (`:496-536`), which abandoned `MAY_DUCK`, requested `AUDIOFOCUS_GAIN_TRANSIENT`, dispatched **`KEYCODE_MEDIA_PAUSE`**, and called **`setStreamVolume(STREAM_MUSIC, currentVol * 0.6f, 0)`** — causing the observed **512–598 ms** delay before `Playing cue` and Spotify pausing for ~3.3 s.
  - Fix 1 migrated `mixWithoutPausing` to `true` (`gentle_mix_default_v1="true"` verified in device prefs). Post-Fix-1 `dumpsys audio` confirmed every trigger from `15:01:54` to `15:04:28` used **`req=3` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`)** with zero `KEYCODE_MEDIA_PAUSE`, and Spotify stayed `state=PLAYING(3)` on `bt_a2dp`.
- **Root cause #2 — Audio quality degradation (`PARTIAL` / AEC fixed, user ear confirmation still pending):**
  - Repo-wide grep confirmed **zero** occurrences of `startBluetoothSco`, `setCommunicationDevice`, `isSpeakerphoneOn`, `USAGE_VOICE_COMMUNICATION`, `TelephonyManager`, or setting `MODE_IN_COMMUNICATION`. Live `dumpsys audio` showed `mMode=0` (`MODE_NORMAL`).
  - Diff `b80f2a0` (Dec 15) -> `e8d566b` (Dec 19) found 3 changes in `AudioGateManager.kt`: `AudioSource.MIC` -> `VOICE_RECOGNITION`, unconditional `AcousticEchoCanceler` (`:307-314`), and `NoiseSuppressor` (`:286-297`, flipped `true` in `e8d566b`).
  - Fix 1 disabled unconditional AEC: live `dumpsys audio` on `session:21817` now shows `effects client='Noise Suppression' , dev='Noise Suppression'` (AEC gone).
- **OPEN ISSUE reported by user at `15:07 IST` ("nothing is working now even the siren sound"):**
  - `dumpsys audio` proved HearGate **DID** trigger **10 times** between `15:01:54` and `15:04:28` (including two ~1.48 s siren triggers at `15:03:51` and `15:04:28` and eight ~2.8–3.3 s name triggers `15:01:54–15:03:16`), then **zero** triggers occurred after `15:04:28` (buffer at `15:09:07–15:10:18` only showed ambient `rms=0.0056–0.0136`, `Vehicle/Wind/Ocean/Mechanical fan`).
  - Suspect #1 (not yet flipped): **`USE_OS_NOISE_SUPPRESSOR = true`** (`AudioGateManager.kt:51`, from `e8d566b`) suppresses steady periodic tones like **sirens** and soft `/h/` in `"Hey"` before YAMNet/Parakeet see the audio (also noted in the file's own comment). Note: Step 5 ran `VOICE_RECOGNITION + USE_OS_NOISE_SUPPRESSOR = false`.
  - User also asked for: (a) slight noise cancellation when triggered (clarify: third-party Android apps cannot toggle earbud hardware ANC; `CleanEarphoneAudioProcessor` already filters 250 Hz–3.4 kHz on replay), and (b) light vibration feeling inside earphones (can add a subtle low-frequency ~80 Hz, ~120 ms soft bass-thump pulse to `buildAlertCuePcm()` in `DuckingAndReplayEngine.kt`).

### B. Yesterday's Claude Changes Verdict (`7acdaa8` -> `e8d566b`): **MIXED / REGRESSION**
- **Positive:** Added `DetectionPipelineDspTest.kt`; `TOTAL PSS` stayed within `460 MB` (`409.3 MB` start / `350.9 MB` end).
- **Regressions / risks:**
  1. Flipped `USE_OS_NOISE_SUPPRESSOR = true` (`AudioGateManager.kt:51`), suspected of attenuating sirens & soft `/h/` and worsening HAL-processed audio.
  2. Forwarded ALL `e.phoneticVariants` into `writeParakeetHotwordsFile()` (`DetectionPipeline.kt:1149-1152`), polluting beam search with stored aliases: `"preethi"` -> `["hey pretty", "hey preethi", "everybody"]`, `"prathosh"` -> `["pratos", "hey patos", "hey prathosh"]`!
  3. Changed `normalizeUtteranceForAsr()` to p80 RMS norm (`targetRms=0.10f, maxGain=18.0f, tanh±0.85f`) without updating the log calculation at `DetectionPipeline.kt:1865`.

### C. `"Hey <Name>"` & 1.0–1.5 m Far-Field Work
- **Not edited yet** (deferred behind Fix 1).
- Current on-device `files/parakeet_hotwords.txt` (10 lines, before Fix 2a):
  `▁He y ▁P ree th i :2.50`, `▁P ree th i :2.75`, `▁K av i y a :2.75`, `▁P ra th os h :2.75`, `▁N ir m al :2.75`, `▁He y ▁N ir an j an :2.50`, `▁N ir an j an :2.75`, `▁S h ar ath :2.75`, `▁He y ▁see ▁me :1.75`, `▁He y ▁b ro ▁see ▁me :1.75`.
- On-device `heargate_prefs.xml` currently still has `"everybody"` under `"preethi"` and `["pratos", "hey patos", "hey prathosh"]` under `"prathosh"` — must be cleaned in Fix 2a.
- **No rollbacks** were executed today.

### D. Phase 1 Baseline 10-Phrase + Live-Spotify Scorecard (Pre-Fix-1 `02:01:29` APK, `PID=16661`)

| Metric | Observed Result | Hard Gate | Status |
| :--- | :--- | :--- | :--- |
| **Near-field (`0.5 m`, Batch A)** | `Hey Niranjan.` exact **2/2** (`167 ms`, `209 ms`, `snrRms=3.04 / 2.96`); other 2: `"Hey every moment."` (`201 ms`), `""` (`239 ms`, `snrRms=1.50`) → **1/3 distinct** | High recall | PARTIAL |
| **Far-field (`1.0–1.5 m`, Batch B2)** | `Pratos.` (`alias`, `180 ms`), `Hey see me.` (`exact`, `223 ms`), `Hey bro see me.` (`exact`, `227 ms`) matched; `Set it.` (`204 ms`, `phonDist=0.26`) missed (`Sharath` near-miss) | High recall | PARTIAL |
| **`"Hey <Name>"` exact hits** | `Hey Niranjan.` (`exact`, `167 ms` & `209 ms`); `Hey Kaviya` & `Hey Nirmal` missed in Batch A | High recall | PARTIAL |
| **Batch C Hard Negatives + Spotify** | `What does?` (`164 ms`, `false`), `Normally.` (`189 ms`, `false`), `Get it in.` (`175 ms`, `false`); **Unconfirmed possible FP:** `14:56:59 Kaviya.` (`exact`, `210 ms`, `snrRms=4.38`) — verify whether `"Caviar"` triggered `"Kaviya."`; also `14:57:18 Hello` (`exact`, `158 ms`) | **0 FP** | NEEDS CONFIRM |
| **Spotify Ducking (Baseline -> Fix 1)** | Baseline: **FAIL** (paused ~3.3 s, 512–598 ms delay) → Fix 1: **`req=3` `MAY_DUCK`, Spotify `PLAYING(3)`** (needs fresh audible check) | Smooth duck, NO pause | FIXED (verify ear) |
| **Audio Quality** | Baseline: `Noise Suppression` + `Acoustic Echo Canceler` active (`mode=0`) → Fix 1: AEC removed (`Noise Suppression` only) | Clean stereo | PENDING USER CONFIRM |
| **Max `decodeMs`** | Short (`640–1504 ms`): **`158–315 ms`**; Long (`3264–3700 ms` + 1 empty `1504 ms`): **`447–530 ms`** (`14:25:20`, `14:25:22`, `14:55:04`, `14:55:14`, `14:55:21`) | **<= 400 ms** | FAIL on long cuts |
| **`TOTAL PSS`** | Start: **`409.3 MB`** (`419,114 kB`) → End: **`350.9 MB`** (`359,333 kB`, `SWAP PSS: 100,909 kB`) | **<= 460 MB** | PASS |
| **Offline Privacy** | Zero `INTERNET` permission, RAM-only capture | 100% offline | PASS |

*(Reference prior run: `scripts/last_test_report.txt` `Step5_FinalCheck` Dec 18 21:02: Silence FP=0, Normal English 4/4, Target Name 2/5, Hard Negatives 10/10, End PSS `411,924 kB` = `402.3 MB`.)*

---

## 4. Hard Product Gates & Rules (Must Never Be Broken)

1. **0 False Positives** (silence + live Spotify + hard negatives).
2. **Smooth Spotify background ducking** on trigger (NO pause, NO severe over-lowering).
3. **Clean stereo / calling audio quality** (no tinny / HFP / call-mode / AEC degradation).
4. **`TOTAL PSS <= 460 MB`** (`adb shell dumpsys meminfo com.heargate.app`).
5. **`decodeMs <= 400 ms`** (watch long `> 3.0 s` utterances — they spiked `455–530 ms`).
6. **100% offline** (zero `android.permission.INTERNET`, zero PCM disk writes, RAM-only ring buffer).
7. **Full battery rule:** NEVER approve any edit off a 1-word test — always run the full 10-phrase + live-Spotify + audio-quality battery (plus siren check).
8. **Mandatory Git Safety:** NEVER run `git push`, `git reset --hard`, `git checkout -- .`, `git checkout <file>`, or `git clean -fd`. Use PowerShell file copies + SHA256 hashes for all backups/rollbacks.

---

## 5. Confirmed Dead Ends (Do Not Re-Try)

- Swapping ASR models again (stay on `Parakeet-TDT-110M-INT8` + `sherpa-onnx-2.0.4.aar`).
- Re-enabling `Zipformer KWS 3.3M` (`ENABLE_ZIPFORMER_KWS = false` — 0 Indian-name hits across all prior runs and ~50+ MB PSS cost).
- Hotword weights `> :3.0`.
- `blankPenalty != 0.0f`.
- `AudioSource.MIC + osNsEnabled=false` (proven 1/5 vs 3/5 recall). *(Note: `AudioSource.VOICE_RECOGNITION + osNsEnabled=false` IS NOT a dead end — it was the clean Step 5 config!)*
- `targetRms=0.12`, `VAD_PREAMP=3.5`, `tanh=0.92`, `SNR_MIN_RATIO=1.35`.
- Unconditional `AcousticEchoCanceler` during media playback (`AudioGateManager.kt` Fix 1 removed it).
- Forwarding raw uncurated `e.phoneticVariants` (like `"everybody"`, `"pratos"`, `"hey patos"`) into `parakeet_hotwords.txt`.
- Running `adb logcat -d` unfiltered on Windows PowerShell with `Select-String` (hangs/slow); always filter tags (`-s HearGateLive HearGateML HearGateAudio HearGateDiag`).

---

## 6. Exact Continuation Plan (Next Steps in Priority Order)

- [ ] **1. Live 10-second siren + `"Hey Niranjan"` check on Fix 1 (`logcat` was cleared at `15:11:15 IST`):** Capture `YAMNet top3`, `rms`, `ASR_RAW`, and `requestGentleMix` on `00302766K012993`; confirm with user whether headphones sound clean stereo and whether Spotify stays playing smoothly.
- [ ] **2. Fix `USE_OS_NOISE_SUPPRESSOR = false` (keeping `VOICE_RECOGNITION` + AEC OFF) if siren/soft-`/h/` are attenuated** (`AudioGateManager.kt:51`), OR verify why alerts stopped after `15:04:28`. Rebuild, install, verify `lastUpdateTime`.
- [ ] **3. Optional UX polish requested by user (only after siren & voice detection are confirmed working):** Add a subtle low-frequency tactile bass-thump pulse (~80 Hz, ~120 ms, soft envelope) in `DuckingAndReplayEngine.kt` `buildAlertCuePcm()` for light in-earphone vibration feel alongside phone haptics. (Note: clarify hardware earbud ANC cannot be toggled by third-party Android apps.)
- [ ] **4. Fix 2a — Clean `PARAKEET_HOTWORDS` (`DetectionPipeline.kt:1149-1152` & `heargate_prefs.xml`):** Stop forwarding noisy `phoneticVariants` (`"everybody"`, `"pratos"`, `"hey patos"`) into `writeParakeetHotwordsFile()`; keep clean targets with `"Hey <Name>"` weights `<= :2.75`. Also verify/tune `"Kaviya"` if `"Caviar"` caused the `14:56:59` match, and fix stale `gain=` log at `DetectionPipeline.kt:1865`.
- [ ] **5. Fix 2b (Conditional):** Only if Fix 2a still misses real observed `"Hey "`-prefixed near-miss transcripts at 1.0–1.5 m, add a strictly `"Hey "`-gated post-ASR phonetic rescue matcher unit-tested for 0 FP against hard negatives before installing.
- [ ] **6. Final 10-phrase + live-Spotify + siren + audio-quality verification:** Verify all 7 hard gates (including confirming `Caviar` != `Kaviya` and checking long-utterance `decodeMs <= 400 ms` — consider capping `MAX_UTTERANCE_SAMPLES` below `3.7 s` only if spikes persist).
- [ ] **7. 15-min BGMI + Spotify soak test:** Run `scripts\heargate_full_benchmark.ps1 -Phase D -VoiceSource HUMAN` (check 0 PID restarts, Peak PSS `<= 460 MB`, `INTERNET` absent, >= 4/5 duck+replay).
- [ ] **8. Final SHA256 freeze:** Copy winning APK + source zip into `backups\final_locked_v310\` with SHA256 hashes (defer ~50 MB dead-asset trim and Choreographer jank fixes unless early).

### First Command & Files to Open to Resume Immediately
```powershell
& 'C:\Users\niran\AppData\Local\Android\Sdk\platform-tools\adb.exe' -s 00302766K012993 logcat -d -s HearGateLive HearGateML HearGateAudio HearGateDiag | Select-Object -Last 60
```
Open first:
1. `c:\Users\niran\Downloads\IQOO Hackathon\HearGate\app\src\main\java\com\heargate\app\audio\AudioGateManager.kt` (line 51 `USE_OS_NOISE_SUPPRESSOR`, lines 305–315 AEC guard)
2. `c:\Users\niran\Downloads\IQOO Hackathon\HearGate\app\src\main\java\com\heargate\app\ml\DetectionPipeline.kt` (lines 1149–1152 hotword alias forwarding, lines 586–627 `normalizeUtteranceForAsr`, lines 2109–2215 `classifyYamnetWindow`)
3. `c:\Users\niran\Downloads\IQOO Hackathon\HearGate\app\src\main\java\com\heargate\app\audio\DuckingAndReplayEngine.kt` (lines 387–457 `buildAlertCuePcm`, lines 479–536 `requestGentleMix`/`requestDuckingLadder`)
