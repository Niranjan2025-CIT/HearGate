package com.heargate.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.heargate.app.model.AudioRoutingState
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Stage 0: Auto-Gate & Stereo-Safe Routing.
 * Runs AudioRecord (16 kHz mono PCM_16BIT) ONLY when:
 * 1) HearGate is enabled
 * 2) Headphones are connected AND audio is playing (or Test Without Headphones is ON)
 * 3) If "Only Listen During Selected Apps" is ON, one of the selected apps (like Spotify) is active
 */
class AudioGateManager(
    private val context: Context,
    private val ringBuffer: PcmRingBuffer,
    private val onAudioChunk: (ShortArray, Int, Long) -> Unit,
    private val onStateChanged: (GateServiceState) -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)

    private var recordJob: Job? = null
    private var appPollJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var isMonitoring = false

    @Volatile
    private var pausedForTraining = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            evaluateGate()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            evaluateGate()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            evaluateGate()
        }
    }

    fun setPausedForTraining(paused: Boolean) {
        pausedForTraining = paused
        if (paused) {
            stopRecording()
        } else if (isMonitoring) {
            evaluateGate()
        }
    }

    fun startMonitoring() {
        if (isMonitoring) return
        isMonitoring = true
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        appPollJob = scope.launch {
            while (isActive) {
                delay(2_500L)
                evaluateGate()
            }
        }
        evaluateGate()
    }

    fun stopMonitoring() {
        if (!isMonitoring) return
        isMonitoring = false
        appPollJob?.cancel()
        appPollJob = null
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        stopRecording()
        onStateChanged(GateServiceState.OFF)
    }

    fun evaluateGate() {
        if (pausedForTraining) return

        val uiState = HearGateRepository.state.value
        val routing = detectAudioRouting()
        val mediaPlaying = audioManager.activePlaybackConfigurations.isNotEmpty() || audioManager.isMusicActive

        val activeAppName = if (uiState.onlyDuringSelectedApps && AppUsageMonitor.hasUsageStatsPermission(context)) {
            AppUsageMonitor.getActiveAllowedApp(context, uiState.allowedApps, mediaPlaying)
        } else {
            null
        }

        HearGateRepository.update {
            it.copy(
                routingState = routing,
                isMediaPlaying = mediaPlaying,
                activeMediaAppName = activeAppName ?: ""
            )
        }

        if (!uiState.isEnabled) {
            stopRecording()
            onStateChanged(GateServiceState.OFF)
            return
        }

        val inCall = audioManager.mode == AudioManager.MODE_IN_CALL ||
            audioManager.mode == AudioManager.MODE_RINGTONE ||
            audioManager.mode == AudioManager.MODE_IN_COMMUNICATION

        if (inCall) {
            stopRecording()
            onStateChanged(GateServiceState.PAUSED_FOR_CALL)
            return
        }

        if (uiState.demoAlwaysListen) {
            startRecording(routing)
            return
        }

        val hasEarphones = routing != AudioRoutingState.NO_EARPHONES
        if (!hasEarphones || !mediaPlaying) {
            stopRecording()
            onStateChanged(GateServiceState.SLEEPING_NO_MEDIA)
            return
        }

        if (uiState.onlyDuringSelectedApps && AppUsageMonitor.hasUsageStatsPermission(context)) {
            if (activeAppName == null) {
                stopRecording()
                onStateChanged(GateServiceState.SLEEPING_APP_NOT_ACTIVE)
                return
            }
        }

        startRecording(routing)
    }

    private fun detectAudioRouting(): AudioRoutingState {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        for (device in outputs) {
            when (device.type) {
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> return AudioRoutingState.USB_WIRED
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> return AudioRoutingState.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> return AudioRoutingState.BLUETOOTH_A2DP
                AudioDeviceInfo.TYPE_BLE_HEADSET -> return AudioRoutingState.BLE_HEADSET
            }
        }
        return AudioRoutingState.NO_EARPHONES
    }

    private fun findBuiltinMic(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(routing: AudioRoutingState) {
        if (recordJob?.isActive == true) return

        val sampleRate = PcmRingBuffer.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate / 5)

        val recorder = try {
            AudioRecord(
                // Use raw MIC (not VOICE_RECOGNITION) so sirens, doorbells, and horns are not
                // suppressed by OEM speech noise-cancellation before YAMNet sees them.
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: Exception) {
            onStateChanged(GateServiceState.PAUSED_FOR_CALL)
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onStateChanged(GateServiceState.PAUSED_FOR_CALL)
            return
        }

        // Stereo-Safe Bluetooth Routing: force built-in phone mic on A2DP & BLE headsets so HD audio never degrades to mono HFP
        if (routing == AudioRoutingState.BLUETOOTH_A2DP || routing == AudioRoutingState.BLE_HEADSET) {
            findBuiltinMic()?.let { recorder.setPreferredDevice(it) }
        }

        audioRecord = recorder
        recorder.startRecording()
        onStateChanged(GateServiceState.LISTENING_IDLE)

        recordJob = scope.launch {
            val chunk = ShortArray(512)
            while (isActive) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) {
                    val startSample = ringBuffer.currentSampleIndex()
                    ringBuffer.write(chunk, read)
                    onAudioChunk(chunk, read, startSample)
                } else if (read < 0) {
                    onStateChanged(GateServiceState.PAUSED_FOR_CALL)
                    delay(1000)
                    break
                }
            }
        }
    }

    private fun stopRecording() {
        recordJob?.cancel()
        recordJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }
}
