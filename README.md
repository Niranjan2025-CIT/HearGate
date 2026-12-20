# HearGate v3.1.0 - iQOO Builders Cup Round 2

**100% Offline Sound & Voice Detection for Headphone Users**

## Problem

When wearing headphones (especially noise-cancelling ones), you can't hear:
- Someone calling your name from across the room
- Doorbell, alarm, or siren sounds
- Vehicle horns while walking outdoors
- Baby crying or dog barking

HearGate solves this by listening through your phone's microphone and alerting you through your headphones - all without any internet connection or cloud processing.

## Offline 4-Stage Detection Pipeline

| Stage | Component | Purpose | Latency |
|-------|-----------|---------|---------|
| **0** | Auto-Gate Manager | Stereo-safe routing (TYPE_BUILTIN_MIC) + media/app filtering | 0ms |
| **1A** | Silero VAD (0.28 threshold) + 10x AGC | Speech detection gate with slow-release envelope | <5ms |
| **1B** | Sherpa-ONNX Zipformer KWS | Real-time keyword spotting with Indian-English variants | <30ms |
| **1C** | Moonshine-Tiny Quantized ASR | Speaker-independent speech recognition | <100ms |
| **1D** | MFCC-DTW Acoustic Matcher | Multi-voice personalized word matching | <50ms |
| **2** | YAMNet TFLite Classifier | Environmental sound detection (siren, doorbell, horn, alarm) | <80ms |

**Key Accuracy Improvements in v3.1.0:**
- AGC max gain capped at 10x (down from 28x) with smooth slow-release envelope
- VAD-only speech gate (removed RMS bypass for fewer false wakes)
- YAMNet pre-AGC capped at 3x with speech-dominance suppression
- Hallucination rejection for Moonshine ASR (repetition ratio > 2.0)
- 2-consecutive-hop requirement for environmental alerts

## iQOO Clutch Mode & OriginOS 7 Readiness

### Game-Safe Clutch Mode
When playing BGMI, CODM, Free Fire, or Genshin Impact:
- **NO** audio ducking or pausing during gameplay
- Missed speech buffered in RAM (128 KB, zero disk)
- Double-pulse haptic alert
- "Replay Missed (1.25x)" notification action
- Pitch-preserved 1.25x speed playback on demand

### 1-Tap "Keep Listening (15s)"
Quick notification action for live stereo-safe mic pass-through:
- Clean AudioRecord -> AudioTrack pipeline
- TYPE_BUILTIN_MIC for stereo preservation
- Auto-stops on 3s silence

### Android 16 / OriginOS 7 Origin Island
- `POST_PROMOTED_NOTIFICATIONS` permission declared
- `setRequestPromotedOngoing(true)` for live chip promotion
- Zero RemoteViews overhead

## Zero-Internet Privacy Proof

```xml
<!-- AndroidManifest.xml - NO INTERNET PERMISSION -->
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.POST_PROMOTED_NOTIFICATIONS" />
<uses-permission android:name="android.permission.VIBRATE" />
<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
<uses-permission android:name="android.permission.PACKAGE_USAGE_STATS" />
```

**Verification:**
```bash
aapt2 dump permissions app/build/outputs/apk/release/app-arm64-v8a-release.apk | grep INTERNET
# (empty output = no INTERNET permission)
```

## Build Instructions

### Prerequisites
- Android Studio Hedgehog (2023.1.1) or later
- JDK 17
- Android SDK 35

### Build Release APK
```bash
# Clone and navigate to project
cd HearGate

# Build arm64-v8a release APK
./gradlew assembleRelease

# Output APK location
ls -la app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

### Run Tests
```bash
./gradlew testDebugUnitTest
```

## Real-World Benchmarks

| Scenario | Detection Type | Distance | Noise Level | Latency | Accuracy |
|----------|---------------|----------|-------------|---------|----------|
| Name call (normal) | KWS + Moonshine | 1-2m | Quiet | TBD | TBD |
| Name call (far-field) | VAD + DTW | 3-5m | Background TV | TBD | TBD |
| Doorbell | YAMNet | N/A | Music playing | TBD | TBD |
| Siren (ambulance) | YAMNet | 10-50m | Outdoor traffic | TBD | TBD |
| Vehicle horn | YAMNet | 5-20m | Urban street | TBD | TBD |
| BGMI Clutch Mode | Deferred replay | N/A | Game audio | TBD | TBD |

*Benchmarks to be filled after field testing on iQOO devices*

## Project Structure

```
HearGate/
├── app/src/main/
│   ├── java/com/heargate/app/
│   │   ├── audio/
│   │   │   ├── AudioGateManager.kt      # Stage 0: Auto-gate + AEC
│   │   │   ├── DuckingAndReplayEngine.kt # Clutch Mode + replay
│   │   │   ├── FarFieldAudioFrontEnd.kt  # 10x AGC + HPF
│   │   │   ├── PcmRingBuffer.kt          # 128KB rolling buffer
│   │   │   ├── VoiceTrainer.kt           # Multi-voice TTS training
│   │   │   └── AppUsageMonitor.kt        # Game detection
│   │   ├── ml/
│   │   │   ├── DetectionPipeline.kt      # 4-stage orchestrator
│   │   │   └── AcousticWordMatcher.kt    # MFCC-DTW matcher
│   │   ├── model/
│   │   │   └── HearGateState.kt          # State + persistence
│   │   ├── service/
│   │   │   └── HearGateForegroundService.kt # Android 16 notifications
│   │   └── ui/
│   │       └── HearGateScreens.kt        # Efficiency HUD
│   ├── assets/models/
│   │   ├── silero_vad.onnx               # Silero VAD
│   │   ├── yamnet.tflite                 # YAMNet sound classifier
│   │   ├── moonshine-tiny-en/            # Quantized ASR
│   │   └── sherpa-onnx-kws-*/            # Keyword spotter
│   └── AndroidManifest.xml               # Zero INTERNET
├── app/build.gradle.kts                  # arm64-v8a ABI split
└── README.md                             # This file
```

## Version History

- **v3.1.0** (iQOO Round 2): Clutch Mode, Android 16 Promoted Notifications, Efficiency HUD, accuracy hardening
- **v3.0.0** (iQOO Round 1): Initial 4-stage pipeline, multi-voice training, Indian-English variants

---

**HearGate** - Hear Everything, Miss Nothing
