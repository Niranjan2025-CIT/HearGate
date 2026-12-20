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
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import com.heargate.app.BuildConfig
import com.heargate.app.model.AudioRoutingState
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Arrays
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
    companion object {
        // Exp 5: Testing OS noise suppressor ON for 1m detection
        // (normally OFF so OEM HAL doesn't clip soft /h/ in "Hey" or attenuate hazards).
        const val USE_OS_NOISE_SUPPRESSOR = true
        private const val ZERO_BUFFER_REINIT_THRESHOLD = 25 // ~800 ms of pure-zero PCM
        private const val MAX_REINIT_RETRIES = 3

        @Volatile
        var activeAudioSessionId: Int = -1
            private set
    }

    enum class CaptureState { RECORDING, SLEEPING, RELEASED }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)

    private data class CapturedChunk(val pcm: ShortArray, val count: Int)

    private var recordJob: Job? = null
    private var processJob: Job? = null
    private var appPollJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var aec: AcousticEchoCanceler? = null
    private var frameChannel: Channel<CapturedChunk>? = null
    private var isMonitoring = false
    private val gateLock = ReentrantLock()
    private val captureLock = Object()

    @Volatile
    private var captureState: CaptureState = CaptureState.RELEASED

    val currentCaptureState: CaptureState
        get() = captureState

    @Volatile
    private var sleepRequested: Boolean = false

    val isHeadphoneSleepingNow: Boolean
        get() = sleepRequested || captureState == CaptureState.SLEEPING

    val framesCapturedCounter = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    var isNsEnabled: Boolean = false
        private set

    @Volatile
    var isAecEnabled: Boolean = false
        private set

    @Volatile
    var isMediaPlayingNow: Boolean = false
        private set

    @Volatile
    var isGateOpenNow: Boolean = false
        private set

    @Volatile
    var lastReadCode: Int = 0
        private set

    @Volatile
    var lastChunkElapsedMs: Long = 0L
        private set

    val captureQueueDepth = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var pausedForTraining = false

    @Volatile
    private var pausedForHearThrough = false

    @Volatile
    private var micSilencedByOs = false

    private val recordingCallback: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<android.media.AudioRecordingConfiguration>?) {
                val activeSession = audioRecord?.audioSessionId ?: return
                val match = configs?.firstOrNull { it.clientAudioSessionId == activeSession } ?: return
                val silencedNow = match.isClientSilenced
                if (silencedNow && !micSilencedByOs) {
                    micSilencedByOs = true
                    Log.w("HG_DIAG", "MIC_SILENCED_BY_OS session=$activeSession")
                    onStateChanged(GateServiceState.PAUSED_FOR_CALL)
                } else if (!silencedNow && micSilencedByOs) {
                    micSilencedByOs = false
                    Log.i("HG_DIAG", "MIC_UNSILENCED_RECOVERING session=$activeSession")
                    if (recordJob?.isActive == true && isMonitoring && !pausedForTraining && !pausedForHearThrough) {
                        onStateChanged(GateServiceState.LISTENING_IDLE)
                    } else if (isMonitoring) {
                        evaluateGate()
                    }
                }
            }
        }
    } else {
        null
    }

    private val modeChangedListener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        AudioManager.OnModeChangedListener { _ -> evaluateGate() }
    } else {
        null
    }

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recordingCallback != null) {
            runCatching {
                audioManager.registerAudioRecordingCallback(
                    recordingCallback as AudioManager.AudioRecordingCallback,
                    mainHandler
                )
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeChangedListener != null) {
            runCatching { registerModeListenerApi31(modeChangedListener as AudioManager.OnModeChangedListener) }
        }
        appPollJob = scope.launch {
            while (isActive) {
                delay(2_500L)
                evaluateGate()
            }
        }
        evaluateGate()
    }

    fun stopMonitoring() {
        if (!isMonitoring) {
            synchronized(captureLock) { sleepRequested = false }
            return
        }
        isMonitoring = false
        synchronized(captureLock) { sleepRequested = false }
        appPollJob?.cancel()
        appPollJob = null
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recordingCallback != null) {
            runCatching {
                audioManager.unregisterAudioRecordingCallback(
                    recordingCallback as AudioManager.AudioRecordingCallback
                )
            }
        }
        micSilencedByOs = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeChangedListener != null) {
            runCatching { unregisterModeListenerApi31(modeChangedListener as AudioManager.OnModeChangedListener) }
        }
        stopRecording()
        onStateChanged(GateServiceState.OFF)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerModeListenerApi31(listener: AudioManager.OnModeChangedListener) {
        audioManager.addOnModeChangedListener(context.mainExecutor, listener)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterModeListenerApi31(listener: AudioManager.OnModeChangedListener) {
        audioManager.removeOnModeChangedListener(listener)
    }

    fun evaluateGate() = gateLock.withLock {
        if (pausedForTraining || pausedForHearThrough) return

        val uiState = HearGateRepository.state.value
        val routing = detectAudioRouting()
        val mediaPlaying = audioManager.activePlaybackConfigurations.isNotEmpty() || audioManager.isMusicActive
        isMediaPlayingNow = mediaPlaying

        aec?.let { existingAec ->
            runCatching {
                if (existingAec.enabled != mediaPlaying) {
                    existingAec.enabled = mediaPlaying
                }
                isAecEnabled = existingAec.enabled
            }
        }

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
            isGateOpenNow = false
            stopRecordingLocked()
            onStateChanged(GateServiceState.OFF)
            return
        }

        if (sleepRequested) {
            if (!uiState.headphoneAutoSleepEnabled) {
                Log.w("HG_SMART", "Fail-open: headphone_auto_sleep_enabled=false while sleepRequested=true, waking")
                exitHeadphoneStandby()
            } else {
                isGateOpenNow = false
                return
            }
        }

        val inCall = audioManager.mode == AudioManager.MODE_IN_CALL ||
            audioManager.mode == AudioManager.MODE_RINGTONE ||
            audioManager.mode == AudioManager.MODE_IN_COMMUNICATION

        if (inCall) {
            isGateOpenNow = false
            stopRecordingLocked()
            onStateChanged(GateServiceState.PAUSED_FOR_CALL)
            return
        }

        if (uiState.demoAlwaysListen) {
            isGateOpenNow = true
            startRecordingLocked(routing, attachAec = false)
            return
        }

        val hasEarphones = routing != AudioRoutingState.NO_EARPHONES
        if (!hasEarphones || !mediaPlaying) {
            isGateOpenNow = false
            stopRecordingLocked()
            onStateChanged(GateServiceState.SLEEPING_NO_MEDIA)
            return
        }

        if (uiState.onlyDuringSelectedApps && AppUsageMonitor.hasUsageStatsPermission(context)) {
            if (activeAppName == null) {
                isGateOpenNow = false
                stopRecordingLocked()
                onStateChanged(GateServiceState.SLEEPING_APP_NOT_ACTIVE)
                return
            }
        }

        isGateOpenNow = true
        startRecordingLocked(routing, attachAec = false)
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
    private fun startRecordingLocked(routing: AudioRoutingState, attachAec: Boolean = false) {
        if (recordJob?.isActive == true) return

        val sampleRate = PcmRingBuffer.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate / 5)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Exception) {
            Log.e("HG_FATAL", "AudioRecord constructor failed in startRecordingLocked", e)
            onStateChanged(GateServiceState.PAUSED_FOR_CALL)
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e("HG_FATAL", "AudioRecord failed to initialize (state=${recorder.state})")
            recorder.release()
            onStateChanged(GateServiceState.PAUSED_FOR_CALL)
            return
        }

        // Stereo-Safe Bluetooth Routing: force built-in phone mic on A2DP & BLE headsets so HD audio never degrades to mono HFP
        if (routing == AudioRoutingState.BLUETOOTH_A2DP || routing == AudioRoutingState.BLE_HEADSET) {
            findBuiltinMic()?.let { recorder.setPreferredDevice(it) }
        }

        // OS NoiseSuppressor gated by USE_OS_NOISE_SUPPRESSOR (default OFF)
        val osNsAvailable = NoiseSuppressor.isAvailable()
        isNsEnabled = false
        noiseSuppressor?.release()
        noiseSuppressor = null
        if (USE_OS_NOISE_SUPPRESSOR && osNsAvailable) {
            runCatching {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.also { ns ->
                    ns.enabled = true
                    isNsEnabled = ns.enabled
                }
            }
        }
        if (BuildConfig.DEBUG) {
            Log.d(
                "HearGateLive",
                "audioSource=VOICE_RECOGNITION osNsAvailable=$osNsAvailable osNsEnabled=$isNsEnabled"
            )
        }

        // Only attach hardware AcousticEchoCanceler when explicitly requested so normal A2DP stereo media stays clean
        isAecEnabled = false
        aec?.release()
        aec = null
        if (attachAec && AcousticEchoCanceler.isAvailable()) {
            runCatching {
                aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.also { echo ->
                    echo.enabled = isMediaPlayingNow
                    isAecEnabled = echo.enabled
                }
            }
        }

        val queue = Channel<CapturedChunk>(
            capacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            onUndeliveredElement = { dropped ->
                captureQueueDepth.decrementAndGet()
                Arrays.fill(dropped.pcm, 0.toShort())
            }
        )
        captureQueueDepth.set(0)
        frameChannel = queue
        synchronized(captureLock) {
            audioRecord = recorder
            activeAudioSessionId = recorder.audioSessionId
            if (sleepRequested) {
                captureState = CaptureState.SLEEPING
                isGateOpenNow = false
            } else {
                recorder.startRecording()
                captureState = CaptureState.RECORDING
                isGateOpenNow = true
            }
        }
        if (BuildConfig.DEBUG) {
            Log.d("HearGateDiag", "Hardware audio active: nsEnabled=$isNsEnabled aecEnabled=$isAecEnabled mediaPlaying=$isMediaPlayingNow")
        }
        if (!sleepRequested) {
            onStateChanged(GateServiceState.LISTENING_IDLE)
        }

        // Consumer worker decoupled from AudioRecord.read() so ML inference never stalls capture
        processJob = scope.launch(Dispatchers.Default) {
            try {
                for (item in queue) {
                    captureQueueDepth.decrementAndGet()
                    try {
                        val startSample = ringBuffer.currentSampleIndex()
                        onAudioChunk(item.pcm, item.count, startSample)
                    } catch (t: Throwable) {
                        Log.e("HG_FATAL", "processJob chunk error", t)
                    } finally {
                        Arrays.fill(item.pcm, 0.toShort())
                    }
                }
            } catch (t: Throwable) {
                Log.e("HG_FATAL", "processJob exited unexpectedly", t)
            }
        }

        recordJob = scope.launch {
            val chunk = ShortArray(512)
            var consecutiveZeroReads = 0
            var reinitNeededReason: String? = null
            try {
                while (isActive) {
                    var shouldRead = false
                    var shouldExit = false
                    synchronized(captureLock) {
                        while (isActive &&
                            (sleepRequested || captureState == CaptureState.SLEEPING) &&
                            captureState != CaptureState.RELEASED
                        ) {
                            try {
                                captureLock.wait()
                            } catch (_: InterruptedException) {
                                shouldExit = true
                                break
                            }
                        }
                        if (!isActive || captureState == CaptureState.RELEASED) {
                            shouldExit = true
                        } else if (!sleepRequested && captureState == CaptureState.RECORDING) {
                            shouldRead = true
                        }
                    }
                    if (shouldExit) break
                    if (!shouldRead) continue

                    val read = try {
                        recorder.read(chunk, 0, chunk.size)
                    } catch (_: IllegalStateException) {
                        if (sleepRequested || captureState == CaptureState.SLEEPING) continue else -1
                    }
                    if (sleepRequested || captureState == CaptureState.SLEEPING) {
                        consecutiveZeroReads = 0
                        continue
                    }
                    lastReadCode = read
                    if (read > 0) {
                        framesCapturedCounter.incrementAndGet()
                        lastChunkElapsedMs = android.os.SystemClock.elapsedRealtime()
                        var allZero = true
                        for (i in 0 until read) {
                            if (chunk[i] != 0.toShort()) {
                                allZero = false
                                break
                            }
                        }
                        if (allZero) {
                            consecutiveZeroReads++
                            if (consecutiveZeroReads >= ZERO_BUFFER_REINIT_THRESHOLD) {
                                reinitNeededReason = "consecutive_zero_pcm=$consecutiveZeroReads"
                                break
                            }
                        } else {
                            consecutiveZeroReads = 0
                        }
                        // Allocate fresh ShortArray per send so AudioRecord.read() never aliases Channel buffer
                        val freshBuf = ShortArray(read)
                        System.arraycopy(chunk, 0, freshBuf, 0, read)
                        captureQueueDepth.incrementAndGet()
                        val sent = queue.trySend(CapturedChunk(freshBuf, read))
                        if (!sent.isSuccess) {
                            captureQueueDepth.decrementAndGet()
                            Arrays.fill(freshBuf, 0.toShort())
                        }
                    } else if (read < 0) {
                        Log.w("HG_DIAG", "AudioRecord.read error code=$read (scheduling auto-reinit)")
                        reinitNeededReason = "read_error=$read"
                        break
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    Log.e("HG_FATAL", "recordJob loop crashed unexpectedly", t)
                    reinitNeededReason = "exception=${t::class.simpleName}"
                }
            } finally {
                Arrays.fill(chunk, 0.toShort())
                queue.close()
            }

            if (reinitNeededReason != null && isMonitoring && !pausedForTraining && !pausedForHearThrough && !sleepRequested) {
                Log.w("HG_DIAG", "Auto-reinitializing AudioRecord reason=$reinitNeededReason")
                var recovered = false
                for (attempt in 1..MAX_REINIT_RETRIES) {
                    delay(300L * attempt)
                    if (!isMonitoring || pausedForTraining || pausedForHearThrough) break
                    gateLock.withLock {
                        if (audioRecord === recorder) {
                            stopRecordingLocked()
                        }
                    }
                    if (!HearGateRepository.state.value.isEnabled) break
                    val inCall = audioManager.mode == AudioManager.MODE_IN_CALL ||
                        audioManager.mode == AudioManager.MODE_RINGTONE ||
                        audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
                    if (inCall) {
                        onStateChanged(GateServiceState.PAUSED_FOR_CALL)
                        break
                    }
                    evaluateGate()
                    if (recordJob?.isActive == true && audioRecord != null) {
                        Log.i("HG_DIAG", "AudioRecord auto-reinit succeeded on attempt=$attempt")
                        recovered = true
                        break
                    }
                }
                if (!recovered) {
                    onStateChanged(GateServiceState.PAUSED_FOR_CALL)
                }
            }
        }
    }

    fun enterHeadphoneStandby() {
        synchronized(captureLock) {
            sleepRequested = true
            isGateOpenNow = false
            val ar = audioRecord
            if (ar != null && ar.state == AudioRecord.STATE_INITIALIZED) {
                captureState = CaptureState.SLEEPING
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { ar.stop() }
                }
            }
            ringBuffer.clear()
        }
    }

    fun exitHeadphoneStandby() {
        var needsEvaluateGate = false
        var wokeExisting = false
        synchronized(captureLock) {
            sleepRequested = false
            val ar = audioRecord
            if (captureState == CaptureState.RELEASED || ar == null || ar.state != AudioRecord.STATE_INITIALIZED) {
                captureState = CaptureState.RELEASED
                captureLock.notifyAll()
                needsEvaluateGate = true
            } else {
                try {
                    val routing = detectAudioRouting()
                    if (routing == AudioRoutingState.BLUETOOTH_A2DP || routing == AudioRoutingState.BLE_HEADSET) {
                        findBuiltinMic()?.let { ar.setPreferredDevice(it) }
                    }
                    if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        ar.startRecording()
                    }
                    captureState = CaptureState.RECORDING
                    isGateOpenNow = true
                    wokeExisting = true
                    captureLock.notifyAll()
                } catch (_: IllegalStateException) {
                    captureState = CaptureState.RELEASED
                    captureLock.notifyAll()
                    needsEvaluateGate = true
                }
            }
        }
        if (needsEvaluateGate && isMonitoring && !pausedForTraining && !pausedForHearThrough) {
            gateLock.withLock {
                if (captureState == CaptureState.RELEASED && audioRecord != null) {
                    stopRecordingLocked()
                }
            }
            evaluateGate()
        } else if (wokeExisting) {
            onStateChanged(GateServiceState.LISTENING_IDLE)
        }
    }

    private fun stopRecordingLocked() {
        synchronized(captureLock) {
            captureState = CaptureState.RELEASED
            captureLock.notifyAll()
        }
        isGateOpenNow = false
        recordJob?.cancel()
        recordJob = null
        frameChannel?.close()
        frameChannel = null
        captureQueueDepth.set(0)
        processJob?.cancel()
        processJob = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        isNsEnabled = false
        runCatching { aec?.release() }
        aec = null
        isAecEnabled = false
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        activeAudioSessionId = -1
        ringBuffer.clear()
    }

    private fun stopRecording() = gateLock.withLock { stopRecordingLocked() }

    /**
     * 1-Tap "Keep Listening (15s)" Live Hear-Through:
     * Clean stereo-safe mic pass-through (AudioRecord -> AudioTrack, TYPE_BUILTIN_MIC, USAGE_MEDIA)
     * for up to 15 seconds (or stops early on tap / 3s silence), then restores normal listening.
     */
    suspend fun startLiveHearThrough(durationMs: Long = 15_000L) {
        if (pausedForTraining || pausedForHearThrough) return

        // Pause background recordJob before opening hear-through AudioRecord so Android 10-15 never hits mic conflict
        gateLock.withLock {
            if (pausedForTraining || pausedForHearThrough) return
            pausedForHearThrough = true
            stopRecordingLocked()
        }

        val sampleRate = PcmRingBuffer.SAMPLE_RATE
        val minRecBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate / 5)

        val minPlayBuf = android.media.AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        @SuppressLint("MissingPermission")
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf * 2
            )
        } catch (e: Exception) {
            Log.e("HG_FATAL", "AudioRecord constructor failed in startLiveHearThrough", e)
            gateLock.withLock { pausedForHearThrough = false }
            if (isMonitoring) evaluateGate()
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            gateLock.withLock { pausedForHearThrough = false }
            if (isMonitoring) evaluateGate()
            return
        }

        // Force built-in mic for stereo-safe operation
        findBuiltinMic()?.let { recorder.setPreferredDevice(it) }

        val osNsAvailable = NoiseSuppressor.isAvailable()
        var hearThroughNs: NoiseSuppressor? = null
        var hearThroughNsEnabled = false
        if (USE_OS_NOISE_SUPPRESSOR && osNsAvailable) {
            runCatching {
                hearThroughNs = NoiseSuppressor.create(recorder.audioSessionId)?.also {
                    it.enabled = true
                    hearThroughNsEnabled = it.enabled
                }
            }
        }
        if (BuildConfig.DEBUG) {
            Log.d(
                "HearGateLive",
                "audioSource=VOICE_RECOGNITION osNsAvailable=$osNsAvailable osNsEnabled=$hearThroughNsEnabled"
            )
        }

        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minPlayBuf * 3, 24_576))
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .build()

        runCatching { track.setVolume(android.media.AudioTrack.getMaxVolume()) }

        val chunk = ShortArray(512)
        val cleanChunk = ShortArray(512)
        val cleanProcessor = CleanEarphoneAudioProcessor(
            sampleRate = sampleRate,
            bypassSilenceGate = false
        )

        try {
            recorder.startRecording()
            track.play()

            val startMs = System.currentTimeMillis()
            var lastSoundMs = startMs
            val silenceThreshold = 3_000L

            while (System.currentTimeMillis() - startMs < durationMs) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) {
                    cleanProcessor.processChunk(chunk, count = read, vadProbHint = null, out = cleanChunk)
                    if (cleanProcessor.lastFrameActive) {
                        lastSoundMs = System.currentTimeMillis()
                    }

                    // Stop on 3s silence
                    if (System.currentTimeMillis() - lastSoundMs > silenceThreshold) {
                        break
                    }

                    track.write(cleanChunk, 0, read, android.media.AudioTrack.WRITE_BLOCKING)
                } else if (read < 0) {
                    break
                }
            }
        } finally {
            Arrays.fill(chunk, 0.toShort())
            Arrays.fill(cleanChunk, 0.toShort())
            cleanProcessor.reset()
            runCatching { hearThroughNs?.release() }
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            runCatching { track.stop() }
            runCatching { track.release() }
            ringBuffer.clear()
            gateLock.withLock { pausedForHearThrough = false }
            if (isMonitoring) evaluateGate()
        }
    }
}
