package com.heargate.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.KeyEvent
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.TriggerType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Closed-Loop Playback & Haptic Alert Engine.
 * - Routes alerts through USAGE_MEDIA (STREAM_MUSIC / Bluetooth A2DP AirPods pipeline) with
 *   explicit headphone output preference and proper A2DP drain delay so every chime and caught-up
 *   voice replay is loud and audible in earbuds without being truncated.
 * - Gentle Mix mode (default): ducks running Spotify/YouTube temporarily without pausing it.
 */
class DuckingAndReplayEngine(
    private val context: Context,
    private val ringBuffer: PcmRingBuffer,
    private val onReplayStateChanged: (Boolean) -> Unit,
    private val onStateChanged: (GateServiceState) -> Unit
) {
    companion object {
        private const val TAG = "HearGateAudio"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(Dispatchers.IO)

    private val cooldowns = ConcurrentHashMap<TriggerType, Long>()
    private val cooldownMs = 5_000L
    private val globalCooldownMs = 2_500L

    @Volatile
    private var lastAnyTriggerMs = 0L

    private var activeFocusRequest: AudioFocusRequest? = null
    private var pausedByHearGate = false
    private var previousMusicVolume: Int? = null

    private data class TailChunk(val pcm: ShortArray, val count: Int, val vadProb: Float)
    private val liveTailQueue = LinkedBlockingQueue<TailChunk>(64)

    @Volatile
    var isReplaying: Boolean = false
        private set

    fun offerLiveTailSample(pcm: ShortArray, count: Int, vadProb: Float) {
        if (!isReplaying || count <= 0) return
        liveTailQueue.offer(TailChunk(pcm.copyOf(count), count, vadProb))
    }

    fun trigger(type: TriggerType, detail: String, confidence: Float, triggerSampleIndex: Long) {
        val now = System.currentTimeMillis()
        val last = cooldowns[type] ?: 0L
        if (type != TriggerType.MANUAL_TEST) {
            if (isReplaying || now - last < cooldownMs || now - lastAnyTriggerMs < globalCooldownMs) {
                return
            }
        }
        if (isReplaying) return
        cooldowns[type] = now
        lastAnyTriggerMs = now

        val triggerStartMs = now
        liveTailQueue.clear()
        isReplaying = true
        onReplayStateChanged(true)
        onStateChanged(GateServiceState.TRIGGERED_CATCHING_UP)

        triggerHaptic(type)

        scope.launch {
            try {
                val mixGently = HearGateRepository.state.value.mixWithoutPausing
                if (mixGently) {
                    requestGentleMix()
                } else {
                    requestDuckingLadder()
                }
                val duckLatency = System.currentTimeMillis() - triggerStartMs

                HearGateRepository.update {
                    it.copy(
                        lastTriggerType = type,
                        lastTriggerDetail = detail,
                        lastConfidence = confidence,
                        lastTriggerTimeMs = System.currentTimeMillis(),
                        triggerToDuckLatencyMs = duckLatency
                    )
                }

                val isVoiceTrigger = type == TriggerType.NAME
                val cuePcm = buildAlertCuePcm(type)
                val audioToPlay = if (isVoiceTrigger) {
                    val rawPreRoll = ringBuffer.readFrom(triggerSampleIndex - PcmRingBuffer.SAMPLE_RATE)
                    val boostedVoice = normalizeVoiceForHeadphones(rawPreRoll)
                    if (boostedVoice.isNotEmpty()) {
                        cuePcm + boostedVoice
                    } else {
                        cuePcm
                    }
                } else {
                    cuePcm
                }

                val replayStartMs = System.currentTimeMillis()
                playCatchUpAudioWithLiveTail(audioToPlay, skipTailWait = !isVoiceTrigger)
                val catchUpSec = (System.currentTimeMillis() - replayStartMs) / 1000f

                HearGateRepository.update {
                    it.copy(replayCatchUpSeconds = catchUpSec)
                }
            } finally {
                restoreMedia()
                isReplaying = false
                liveTailQueue.clear()
                onReplayStateChanged(false)
                val nextState = if (HearGateRepository.state.value.isEnabled) {
                    GateServiceState.LISTENING_IDLE
                } else {
                    GateServiceState.OFF
                }
                onStateChanged(nextState)
            }
        }
    }

    /**
     * Generates a crisp, loud (~ -2.5 dB) distinguishable earcon per event type so it cuts clearly
     * through music/game audio in AirPods & wired earbuds.
     */
    private fun buildAlertCuePcm(type: TriggerType): ShortArray {
        val sr = PcmRingBuffer.SAMPLE_RATE
        return when (type) {
            TriggerType.NAME -> {
                // Crisp harmonic double ping (Bb5 -> F6), 520ms so A2DP fade-in never clips it
                val n = (sr * 0.52f).toInt()
                ShortArray(n) { i ->
                    val half = n / 2
                    val freq = if (i < half) 932.33 else 1396.91
                    val localT = (if (i < half) i else i - half).toDouble() / sr
                    val env = minOf(1.0, localT * 75.0) * exp(-localT * 6.5)
                    val tone = 0.72 * sin(2.0 * PI * freq * i / sr) +
                        0.28 * sin(2.0 * PI * (freq * 2.0) * i / sr)
                    (tone * 24_500.0 * env).roundToInt().coerceIn(-32767, 32767).toShort()
                }
            }

            TriggerType.SIREN -> {
                // Urgent dual-tone emergency siren alert (~1.0s)
                val n = (sr * 1.00f).toInt()
                var phase = 0.0
                ShortArray(n) { i ->
                    val t = i.toDouble() / sr
                    val freq = 860.0 + 360.0 * sin(2.0 * PI * 3.2 * t)
                    phase += 2.0 * PI * freq / sr
                    val env = minOf(1.0, i / 400.0, (n - i) / 500.0)
                    (sin(phase) * 24_500.0 * env).roundToInt()
                        .coerceIn(-32767, 32767).toShort()
                }
            }

            TriggerType.DOORBELL -> {
                // Warm two-tone classic ding-dong (~0.90s)
                val n = (sr * 0.90f).toInt()
                ShortArray(n) { i ->
                    val split = (n * 0.42f).toInt()
                    val freq = if (i < split) 880.0 else 659.25
                    val localT = (if (i < split) i else i - split).toDouble() / sr
                    val env = minOf(1.0, localT * 80.0) * exp(-localT * 4.2)
                    (sin(2.0 * PI * freq * i / sr) * 24_500.0 * env).roundToInt()
                        .coerceIn(-32767, 32767).toShort()
                }
            }

            TriggerType.HORN -> {
                // Dual-frequency assertive vehicle horn double-beep (~0.75s)
                val n = (sr * 0.75f).toInt()
                ShortArray(n) { i ->
                    val t = i.toDouble() / sr
                    val gate = if (t in 0.0..0.28 || t in 0.38..0.72) 1.0 else 0.0
                    val wave = 0.55 * sin(2.0 * PI * 440.0 * t) + 0.45 * sin(2.0 * PI * 554.37 * t)
                    (wave * 23_500.0 * gate).roundToInt()
                        .coerceIn(-32767, 32767).toShort()
                }
            }

            TriggerType.ALARM, TriggerType.BABY_OR_DOG, TriggerType.MANUAL_TEST -> {
                // Crisp triple alert chime (~0.85s)
                val n = (sr * 0.85f).toInt()
                ShortArray(n) { i ->
                    val t = i.toDouble() / sr
                    val slot = (t / 0.28).toInt()
                    val localT = t - slot * 0.28
                    val gate = if (slot < 3 && localT < 0.22) 1.0 else 0.0
                    val env = if (gate > 0) minOf(1.0, localT * 90.0) * exp(-localT * 9.0) else 0.0
                    (sin(2.0 * PI * 1046.50 * t) * 24_500.0 * env).roundToInt()
                        .coerceIn(-32767, 32767).toShort()
                }
            }
        }
    }

    /**
     * Lifts faint far-field speech caught in the ring buffer to clear headphone listening volume
     * (up to 12x gain with smooth limiting) so quiet distant calls are intelligible over music.
     */
    private fun normalizeVoiceForHeadphones(raw: ShortArray): ShortArray {
        if (raw.isEmpty()) return raw
        var peak = 0
        for (s in raw) {
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        if (peak < 40) return raw
        val gain = (22_000f / peak).coerceIn(1.0f, 12.0f)
        return ShortArray(raw.size) { i ->
            (raw[i] * gain).roundToInt().coerceIn(-29_000, 29_000).toShort()
        }
    }

    private fun findPreferredHeadphoneOutput(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val priority = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        )
        for (targetType in priority) {
            outputs.firstOrNull { it.type == targetType }?.let { return it }
        }
        return null
    }

    /**
     * Plays over running headphone audio using USAGE_MEDIA transient ducking ONLY
     * (routes cleanly through Bluetooth A2DP AirPods without pausing Spotify/games).
     */
    private fun requestGentleMix() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val duckReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .build()
        activeFocusRequest = duckReq
        val res = audioManager.requestAudioFocus(duckReq)
        Log.d(TAG, "requestGentleMix focus=$res musicActive=${audioManager.isMusicActive}")
    }

    private suspend fun requestDuckingLadder() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val duckReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .build()
        activeFocusRequest = duckReq
        audioManager.requestAudioFocus(duckReq)

        delay(250)

        if (audioManager.isMusicActive) {
            audioManager.abandonAudioFocusRequest(duckReq)
            val transientReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .build()
            activeFocusRequest = transientReq
            audioManager.requestAudioFocus(transientReq)
            delay(200)
        }

        if (audioManager.isMusicActive) {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
            pausedByHearGate = true

            val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val targetVol = (currentVol * 0.6f).roundToInt().coerceAtLeast(1)
            if (currentVol > targetVol) {
                previousMusicVolume = currentVol
                runCatching {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                }
            }
        }
    }

    private suspend fun playCatchUpAudioWithLiveTail(pcm: ShortArray, skipTailWait: Boolean) {
        val sampleRate = PcmRingBuffer.SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        // Ensure >= 24576 bytes (12288 frames) so AudioTrack HAL allows speed scaling
        val trackBufBytes = maxOf(minBuf * 3, 24_576)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(trackBufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val preferredOut = findPreferredHeadphoneOutput()
        if (preferredOut != null && audioManager.mode == AudioManager.MODE_NORMAL) {
            runCatching { track.setPreferredDevice(preferredOut) }
        }
        runCatching { track.setVolume(AudioTrack.getMaxVolume()) }

        Log.d(
            TAG,
            "Playing cue samples=${pcm.size} outDevice=${preferredOut?.productName ?: "default"} mode=${audioManager.mode} skipTail=$skipTailWait"
        )

        val startTimeMs = System.currentTimeMillis()
        val hardCapMs = 8_000L

        try {
            if (!skipTailWait && pcm.size > sampleRate) {
                runCatching {
                    track.playbackParams = PlaybackParams().setSpeed(1.25f).setPitch(1.0f)
                }
            }
            track.play()

            if (pcm.isNotEmpty()) {
                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            }

            if (skipTailWait) {
                // Write 600ms silence pad and wait full audio duration + Bluetooth A2DP drain buffer
                val pad = ShortArray(9_600)
                track.write(pad, 0, pad.size, AudioTrack.WRITE_BLOCKING)
                val audioDurationMs = (pcm.size * 1000L) / sampleRate
                val elapsed = System.currentTimeMillis() - startTimeMs
                val remainingDrainMs = (audioDurationMs + 600L - elapsed).coerceAtLeast(450L)
                delay(remainingDrainMs)
                return
            }

            runCatching {
                track.playbackParams = PlaybackParams().setSpeed(1.0f).setPitch(1.0f)
            }
            var lastSpeechMs = System.currentTimeMillis()
            while (System.currentTimeMillis() - startTimeMs < hardCapMs) {
                val chunk = liveTailQueue.poll(100, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    val boosted = normalizeVoiceForHeadphones(chunk.pcm)
                    track.write(boosted, 0, chunk.count, AudioTrack.WRITE_BLOCKING)
                    if (chunk.vadProb > 0.30f) {
                        lastSpeechMs = System.currentTimeMillis()
                    }
                }
                if (System.currentTimeMillis() - lastSpeechMs >= 1_000L) {
                    break
                }
            }
            // Drain Bluetooth A2DP buffer before stopping track
            track.write(ShortArray(6_400), 0, 6_400, AudioTrack.WRITE_BLOCKING)
            delay(450)
        } catch (t: Throwable) {
            Log.e(TAG, "AudioTrack playback error", t)
            delay(500)
        } finally {
            Log.d(TAG, "Replay/cue finished elapsedMs=${System.currentTimeMillis() - startTimeMs}")
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun restoreMedia() {
        previousMusicVolume?.let { vol ->
            runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0)
            }
            previousMusicVolume = null
        }
        if (pausedByHearGate) {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
            pausedByHearGate = false
        }
        activeFocusRequest?.let {
            audioManager.abandonAudioFocusRequest(it)
            activeFocusRequest = null
        }
    }

    private fun triggerHaptic(type: TriggerType) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }

            val timings = when (type) {
                TriggerType.NAME, TriggerType.MANUAL_TEST -> longArrayOf(0, 70, 60, 70)
                TriggerType.DOORBELL -> longArrayOf(0, 120, 80, 120, 80, 120)
                TriggerType.ALARM, TriggerType.BABY_OR_DOG -> longArrayOf(0, 160, 80, 160)
                TriggerType.SIREN, TriggerType.HORN -> longArrayOf(0, 250, 80, 250, 80, 300)
            }
            vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
        }
    }
}
