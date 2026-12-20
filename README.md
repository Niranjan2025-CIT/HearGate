# HearGate v3.1.0

**100% Offline, Privacy-First Voice & Environmental Hazard Alerting for Android**

[![Android 8.0+ (API 26–35)](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%E2%80%9335)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![100% Offline](https://img.shields.io/badge/Mode-100%25%20Offline-5E35B1)](#privacy--permission-audit)
[![Zero Internet Permission](https://img.shields.io/badge/INTERNET-Zero%20Permission-00897B)](#privacy--permission-audit)
[![Parakeet-TDT-110M + YAMNet](https://img.shields.io/badge/AI-Parakeet--TDT--110M%20%2B%20YAMNet-FF6F00)](#dual-on-device-ai-architecture)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

---

## Download

- **Release APK (arm64-v8a):** [HearGate v3.1.0 (`HearGate-v3.1.0-arm64-v8a.apk`)](https://github.com/Niranjan2025-CIT/HearGate/releases/tag/v3.1.0)
- **Target Architecture:** `arm64-v8a` (verified on physical hardware `model:A069`)
- **Zero Cloud Setup:** Install, grant microphone + notification permissions, and start listening completely offline.

---

## The Problem & Why HearGate Exists

- **Headphone isolation creates real-world blind spots:** Gamers, commuters, and caregivers wearing earbuds or ANC headphones routinely miss vehicle horns, sirens, doorbells, baby cries, or someone calling their name.
- **Always-on cloud microphones are unacceptable:** Streaming room audio to external servers compromises household privacy, adds network latency, and fails in basements, trains, or airplane mode.
- **Naive keyword spotters break under real app coexistence:** Standard Android voice listeners collide with Spotify, YouTube, or BGMI audio routing, suffer false wakes during music playback, or force unnecessary audio pauses during competitive gaming.

HearGate solves all three on-device with a dual-branch AI pipeline, zero `INTERNET` permission, stereo-safe audio coexistence, and smart sensor power gating.

---

## App Screenshots

| Home Listening | Context Mode Customize | Power & Sensors Settings |
| :---: | :---: | :---: |
| ![Home Listening](docs/screenshots/home_listening.jpeg) | ![Context Mode Customize](docs/screenshots/context_customize.jpeg) | ![Power & Sensors Settings](docs/screenshots/power_sensors_settings.jpeg) |
| Live protection toggle, Bluetooth indicator, Clutch Mode, and 3 active context modes | Instant in-memory trigger toggles for sounds & words with zero model reload | `Smart Pocket Mode`, `Headphone Auto-Sleep`, and offline privacy proof |

---

## Dual On-Device AI Architecture

```mermaid
flowchart LR
    HP["HeadphoneSleepController\n(AudioDeviceCallback)"] -.->|Standby| MIC["AudioRecord\n16 kHz PCM"]
    MIC --> VAD["Silero VAD\n2.10 MB"]
    MIC --> YAM["YAMNet TFLite\n3.95 MB · 521 cls"]
    VAD --> PKT{"SmartPocket\nProx + Light"}
    PKT -->|Open| ASR["Parakeet-TDT-110M\nINT8 · 130.7 MB"]
    PKT -->|Dark| SKIP["Skip ASR Only"]
    ASR --> WU["Words Union\nGlobal ∪ Context"]
    YAM --> SU["Sounds Union\nGlobal ∪ Context"]
    WU --> ALT["Coexistence Alerts\nDuck / Replay 1.25x / Haptics"]
    SU --> ALT
```

### Pipeline Components

| Component | Model / API | Size | Role |
| :--- | :--- | :---: | :--- |
| **Speech Gate** | Silero VAD (ONNX) | `2.10 MB` | Gates incoming 16 kHz PCM frames before ASR decode to suppress silence/noise |
| **Speech Recognition** | Parakeet-TDT-110M-INT8-MBS (Sherpa-ONNX) | `130.7 MB` | `maxActivePaths=8`, `numThreads=2`, `blankPenalty=0.0f`, bare hotwords `<= :3.0`; resolves `Global Words ∪ Context Words` |
| **Hazard Classification** | YAMNet TFLite (521 AudioSet classes) | `3.95 MB` | Always-on environmental alerting (Sirens, Vehicle/Car Horn, Baby Crying, Doorbell/Knock, Fire Alarm); resolves `Global Sounds ∪ Context Sounds` |
| **Smart Pocket Mode** | `SmartPocketController` (`TYPE_PROXIMITY` + staleness-guarded `TYPE_LIGHT`) | `0 MB` | 4 s debounce entry, 0 ms exit; skips **only** Parakeet in dark pockets while keeping YAMNet hazards 100% active with zero model unload/reload |
| **Headphone Auto-Sleep** | `HeadphoneSleepController` (`AudioDeviceCallback`) | `0 MB` | Cleanly pauses `AudioRecord` in Standby when headphones disconnect while keeping the `microphone` foreground service alive (Android 14/15 compliant) |
| **Context Modes** | 3 Active + 2 Roadmap | — | Active: **Road Safety**, **Home & Care**, **iQOO Gamer** · Roadmap chips: **Airport**, **Rail / Metro** |
| **App Coexistence** | `<queries>` launcher picker + `AppCoexistenceVerifier` | — | Per-app audio ducking readiness & quick mix verification for Spotify, YouTube, Instagram, BGMI, CODM, and more |

---

## Verified Physical-Device Benchmarks

Measured on physical Android hardware (`model:A069`, `arm64-v8a`):

| Metric | Measured Result | Budget / Target | Status |
| :--- | :---: | :---: | :---: |
| **ASR Decode Latency** | **`215–386 ms`** | `<= 400 ms` | Pass |
| **Active CPU Usage** | **`~2.6%` of 8-core** (`20.6%` single-core) | Low sustained thermal load | Pass |
| **Memory Footprint (PSS)** | **`~360–410 MB` PSS** (`486 MB RES / 171 MB SHR`) | `<= 460 MB` | Pass |
| **Silence Coexistence** | **`0` false positives** (20 s silence) | `0` FP | Pass |
| **Spotify Coexistence** | **`<= 1` minor false positive** (20 s Spotify playback) | Minimal interruption | Pass |
| **Active On-Device Models** | **`136.8 MB`** (`130.7` + `3.95` + `2.10` MB) | 100% local storage | Pass |

---

## Privacy & Permission Audit

Audited directly against [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml):

| Permission / Capability | Status | Details |
| :--- | :---: | :--- |
| `INTERNET` | **Absent (0)** | Zero network access — mathematically incapable of uploading audio |
| `ACCESS_FINE_LOCATION` / `COARSE_LOCATION` | **Absent (0)** | No GPS or location tracking |
| `QUERY_ALL_PACKAGES` | **Absent (0)** | Uses explicit `<queries>` launcher intent & media/game packages |
| `BLUETOOTH_CONNECT` | **Absent (0)** | Headphone state observed via `AudioDeviceCallback` |
| `WRITE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE` | **Removed (0)** | Explicitly stripped via `tools:node="remove"` |
| `READ_PHONE_STATE` | **Removed (0)** | Explicitly stripped via `tools:node="remove"` |
| **Audio PCM Disk Writes** | **Zero (0)** | 100% RAM-only rolling buffer (`PcmRingBuffer`) |
| `PACKAGE_USAGE_STATS` | *Optional special perm* | Declared only so users can opt into waking HearGate strictly during selected apps; off by default |

To verify independently on the APK:

```bash
aapt2 dump permissions HearGate-v3.1.0-arm64-v8a.apk | grep -E "INTERNET|LOCATION|QUERY_ALL_PACKAGES|BLUETOOTH_CONNECT"
# (empty output)
```

---

## Repository Structure

```text
HearGate/
├── app/
│   ├── libs/                  # Sherpa-ONNX AAR libraries
│   └── src/main/
│       ├── assets/models/     # Silero VAD, YAMNet TFLite, class map
│       ├── java/com/heargate/app/
│       │   ├── audio/         # Audio gate, coexistence, ducking, ring buffer
│       │   ├── ml/            # Dual-branch DetectionPipeline & acoustic matcher
│       │   ├── model/         # HearGateState & context presets
│       │   ├── service/       # FGS, TileService, SmartPocket & HeadphoneSleep
│       │   └── ui/            # Jetpack Compose screens & sheets
│       └── AndroidManifest.xml
├── docs/screenshots/          # Verified on-device UI screenshots
├── scripts/                   # Parameterized ADB verification & benchmark harnesses
├── LICENSE                    # MIT License
└── README.md
```

---

## Build From Source

### Prerequisites
- JDK 17
- Android SDK 35 (Android Studio Hedgehog or newer)
- `arm64-v8a` device (Android 8.0+ / API 26–35)

### Steps
```bash
git clone https://github.com/Niranjan2025-CIT/HearGate.git
cd HearGate
./gradlew assembleArm64-v8aDebug
```

> **Model Weights Note:** The `Parakeet-TDT-110M-INT8-MBS` ONNX weights (`>100 MB`) are excluded from Git via `.gitignore` to keep the repository lightweight. Download the bundled weights from the [v3.1.0 GitHub Release](https://github.com/Niranjan2025-CIT/HearGate/releases/tag/v3.1.0) or the Sherpa-ONNX model bundle and place them under `app/src/main/assets/parakeet_110m/` before building.

---

## Roadmap (v3.2+)

- **INT4 Encoder Quantization:** Reduce peak RAM from `~410 MB` to **`~269 MB`**
- **Play Asset Packs:** Slim base APK delivery down to **`~45 MB`**
- **Qualcomm Hexagon NPU YAMNet:** Hardware-offloaded inference targeting **`0.269 ms`** per frame
- **Custom Indian Sound Head (`~6 MB`):** Specialized acoustic head for Indian traffic horns, pressure cookers, and transit bells
- **Merged LoRA on AI4Bharat Svarah / IndicVoices:** Higher recall across diverse Indian accents and regional names
- **LE Audio (LC3):** Native low-latency Bluetooth coexistence for next-generation earbuds

---

## Authors

Built by **Team Whimsical** — **Kaviyadharshini**, **Kanishka**, and **Niranjan** — originally developed for the iQOO Builders Cup India Edition.

---

## License

Released under the [MIT License](LICENSE) — © 2026 **Team Whimsical — HearGate**.
