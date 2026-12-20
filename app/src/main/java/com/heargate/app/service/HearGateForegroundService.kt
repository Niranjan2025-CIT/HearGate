package com.heargate.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.heargate.app.MainActivity
import com.heargate.app.audio.AudioGateManager
import com.heargate.app.audio.DuckingAndReplayEngine
import com.heargate.app.audio.PcmRingBuffer
import com.heargate.app.ml.DetectionPipeline
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.PowerState
import com.heargate.app.model.TriggerType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class HearGateForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "heargate_live_channel"
        const val NOTIF_ID = 1001
        const val ALERT_CHANNEL_ID = "heargate_alert_channel_v2"
        const val ALERT_NOTIFICATION_ID = 2001

        const val ACTION_START = "com.heargate.app.ACTION_START"
        const val ACTION_STOP = "com.heargate.app.ACTION_STOP"
        const val ACTION_SNOOZE_15M = "com.heargate.app.ACTION_SNOOZE_15M"
        const val ACTION_TEST_TRIGGER = "com.heargate.app.ACTION_TEST_TRIGGER"
        const val ACTION_RELOAD_KEYWORDS = "com.heargate.app.ACTION_RELOAD_KEYWORDS"
        const val ACTION_REEVALUATE_GATE = "com.heargate.app.ACTION_REEVALUATE_GATE"
        const val ACTION_PAUSE_FOR_TRAINING = "com.heargate.app.ACTION_PAUSE_FOR_TRAINING"
        const val ACTION_RESUME_AFTER_TRAINING = "com.heargate.app.ACTION_RESUME_AFTER_TRAINING"
        const val ACTION_REPLAY_CLUTCH_MISSED = "com.heargate.app.ACTION_REPLAY_CLUTCH_MISSED"
        const val ACTION_KEEP_LISTENING_15S = "com.heargate.app.ACTION_KEEP_LISTENING_15S"
        const val ACTION_SYNC_POWER_SETTINGS = "com.heargate.app.ACTION_SYNC_POWER_SETTINGS"

        fun start(context: Context) {
            val intent = Intent(context, HearGateForegroundService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, HearGateForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }

    private lateinit var ringBuffer: PcmRingBuffer
    private lateinit var pipeline: DetectionPipeline
    private lateinit var duckingEngine: DuckingAndReplayEngine
    private lateinit var gateManager: AudioGateManager
    private lateinit var smartPocketController: SmartPocketController
    private lateinit var headphoneSleepController: HeadphoneSleepController

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var snoozeJob: Job? = null
    private var initJob: Job? = null
    private var moonshineLoadJob: Job? = null
    private var diagJob: Job? = null
    private var lastNotificationUpdateMs = 0L
    private var lastNotificationState: GateServiceState? = null
    private var lastNotificationPowerState: PowerState? = null

    override fun onCreate() {
        super.onCreate()
        HearGateRepository.init(applicationContext)
        createNotificationChannel()

        ringBuffer = PcmRingBuffer()
        pipeline = DetectionPipeline(
            context = this,
            onTrigger = { type, detail, conf, sampleIdx ->
                duckingEngine.trigger(type, detail, conf, sampleIdx)
                postHeadsUpAlert(detail)
            },
            onLiveVadSample = { pcm, count, vadProb ->
                duckingEngine.offerLiveTailSample(pcm, count, vadProb)
            },
            ringBuffer = ringBuffer
        )
        duckingEngine = DuckingAndReplayEngine(
            context = this,
            ringBuffer = ringBuffer,
            onReplayStateChanged = { replaying ->
                pipeline.isMutedForReplay = replaying
            },
            onStateChanged = { state ->
                HearGateRepository.update { it.copy(serviceState = state) }
                updateNotification(state)
            },
            isNeuralDenoiserActive = { pipeline.isNeuralDenoiserActive }
        )
        gateManager = AudioGateManager(
            context = this,
            ringBuffer = ringBuffer,
            onAudioChunk = { pcm, count, startSample ->
                pipeline.processChunk(pcm, count, startSample)
            },
            onStateChanged = { state ->
                HearGateRepository.update { it.copy(serviceState = state) }
                updateNotification(state)
            }
        )
        pipeline.hardwareStatusProvider = {
            DetectionPipeline.HardwareAudioStatus(
                nsEnabled = gateManager.isNsEnabled,
                aecEnabled = gateManager.isAecEnabled,
                mediaPlaying = gateManager.isMediaPlayingNow
            )
        }
        smartPocketController = SmartPocketController(
            context = this,
            isFeatureEnabled = { HearGateRepository.state.value.smartPocketModeEnabled },
            onPocketModeChanged = { inPocket ->
                pipeline.setPocketMode(inPocket)
                syncPowerState()
            }
        )
        headphoneSleepController = HeadphoneSleepController(
            context = this,
            isFeatureEnabled = { HearGateRepository.state.value.headphoneAutoSleepEnabled },
            onSleepStateChanged = { sleeping, _ ->
                if (sleeping) {
                    gateManager.enterHeadphoneStandby()
                } else {
                    gateManager.exitHeadphoneStandby()
                }
                syncPowerState()
            }
        )

        initJob = serviceScope.launch(Dispatchers.IO) {
            pipeline.initialize()
        }
        diagJob = serviceScope.launch(Dispatchers.Default) {
            var schedTick = 0
            var hbTick = 0
            var prevFrames = 0L
            var prevVad = 0L
            var prevAsr = 0L
            var prevYamnet = 0L
            while (true) {
                delay(1_000L)
                schedTick++
                hbTick++
                if (schedTick >= 30) {
                    schedTick = 0
                    HearGateRepository.evaluateContextSchedules()
                }
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                val lastChunk = gateManager.lastChunkElapsedMs
                val ageMs = if (lastChunk > 0L) (nowElapsed - lastChunk).coerceAtLeast(0L) else -1L
                pipeline.logHgDiag(
                    gateOpen = gateManager.isGateOpenNow,
                    captureQ = gateManager.captureQueueDepth.get(),
                    focusCode = duckingEngine.lastFocusCode,
                    readCode = gateManager.lastReadCode,
                    chunkAgeMs = ageMs
                )
                if (hbTick >= 3) {
                    hbTick = 0
                    val curFrames = gateManager.framesCapturedCounter.get()
                    val curVad = pipeline.vadWakeCounter.get()
                    val curAsr = pipeline.asrRunsCounter.get()
                    val curYamnet = pipeline.yamnetRunsCounter.get()
                    val framesDelta = (curFrames - prevFrames).coerceAtLeast(0L)
                    val vadDelta = (curVad - prevVad).coerceAtLeast(0L)
                    val asrDelta = (curAsr - prevAsr).coerceAtLeast(0L)
                    val yamnetDelta = (curYamnet - prevYamnet).coerceAtLeast(0L)
                    prevFrames = curFrames
                    prevVad = curVad
                    prevAsr = curAsr
                    prevYamnet = curYamnet
                    val ui = HearGateRepository.state.value
                    val activeWords = HearGateRepository.getActiveSpeechTargets()
                    val activeMode = ui.activeContextPreset?.presetKey ?: "name_only"
                    val speechOn = !pipeline.isPocketMode && activeWords.isNotEmpty()
                    android.util.Log.i(
                        "HG_HEARTBEAT",
                        "state=${gateManager.currentCaptureState} frames=$framesDelta rms=${"%.4f".format(java.util.Locale.US, pipeline.lastRawRms)} " +
                            "vad=$vadDelta asrReady=${pipeline.isAsrReady} asrRuns=$asrDelta yamnetRuns=$yamnetDelta " +
                            "pocket=${pipeline.isPocketMode} hpSleep=${gateManager.isHeadphoneSleepingNow} " +
                            "mode=$activeMode speechOn=$speechOn words=${activeWords.size} hotwordsLines=${pipeline.currentHotwordsLineCount}"
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        if (action == ACTION_STOP) {
            HearGateRepository.update {
                it.copy(
                    isEnabled = false,
                    serviceState = GateServiceState.OFF,
                    powerState = PowerState.ACTIVE
                )
            }
            snoozeJob?.cancel()
            moonshineLoadJob?.cancel()
            diagJob?.cancel()
            smartPocketController.stop()
            headphoneSleepController.stop()
            gateManager.stopMonitoring()
            ringBuffer.clear()
            pipeline.releaseMoonshine()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            HearGateRepository.update {
                it.copy(
                    isEnabled = false,
                    hasMicPermission = false,
                    serviceState = GateServiceState.OFF,
                    engineError = "Microphone permission required"
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification(HearGateRepository.state.value.serviceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        when (action) {
            ACTION_SNOOZE_15M -> {
                snoozeJob?.cancel()
                moonshineLoadJob?.cancel()
                smartPocketController.stop()
                headphoneSleepController.stop()
                gateManager.stopMonitoring()
                ringBuffer.clear()
                pipeline.releaseMoonshine()
                HearGateRepository.update {
                    it.copy(serviceState = GateServiceState.SNOOZED, powerState = PowerState.ACTIVE)
                }
                updateNotification(GateServiceState.SNOOZED)
                snoozeJob = serviceScope.launch {
                    delay(15 * 60 * 1000L)
                    if (HearGateRepository.state.value.isEnabled) {
                        moonshineLoadJob?.cancel()
                        moonshineLoadJob = serviceScope.launch(Dispatchers.IO) {
                            initJob?.join()
                            pipeline.ensureMoonshineLoaded()
                        }
                        smartPocketController.start()
                        headphoneSleepController.start()
                        gateManager.startMonitoring()
                        syncPowerState()
                    }
                }
            }

            ACTION_TEST_TRIGGER -> {
                duckingEngine.trigger(
                    TriggerType.MANUAL_TEST,
                    "Test Alert",
                    1.0f,
                    ringBuffer.currentSampleIndex()
                )
                postHeadsUpAlert("Test Alert")
            }

            ACTION_RELOAD_KEYWORDS -> {
                serviceScope.launch(Dispatchers.IO) {
                    initJob?.join()
                    pipeline.initSherpaKws()
                }
            }

            ACTION_REEVALUATE_GATE -> {
                gateManager.evaluateGate()
            }

            ACTION_PAUSE_FOR_TRAINING -> {
                gateManager.setPausedForTraining(true)
                ringBuffer.clear()
            }

            ACTION_RESUME_AFTER_TRAINING -> {
                gateManager.setPausedForTraining(false)
            }

            ACTION_REPLAY_CLUTCH_MISSED -> {
                duckingEngine.replayClutchMissedSpeech()
            }

            ACTION_KEEP_LISTENING_15S -> {
                serviceScope.launch {
                    gateManager.startLiveHearThrough(15_000L)
                }
            }

            ACTION_SYNC_POWER_SETTINGS -> {
                val cur = HearGateRepository.state.value
                smartPocketController.onSettingChanged(cur.smartPocketModeEnabled)
                headphoneSleepController.onSettingChanged(cur.headphoneAutoSleepEnabled)
                syncPowerState()
            }

            else -> {
                HearGateRepository.update { it.copy(isEnabled = true, engineError = null) }
                moonshineLoadJob?.cancel()
                moonshineLoadJob = serviceScope.launch(Dispatchers.IO) {
                    initJob?.join()
                    pipeline.logKwsLoadedStatus()
                    pipeline.ensureMoonshineLoaded()
                }
                smartPocketController.start()
                headphoneSleepController.start()
                gateManager.startMonitoring()
                syncPowerState()
            }
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "HearGate Live Alerts",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when HearGate is listening or sleeping"
        }
        nm.createNotificationChannel(channel)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "HearGate Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Heads-up alerts for detected names, keywords, and hazards"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 120, 80, 120)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(alertChannel)
        }
    }

    private fun postHeadsUpAlert(triggerLabel: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val label = triggerLabel.trim().ifEmpty { "Alert" }
        val openIntent = PendingIntent.getActivity(
            this,
            2001,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val isClutch = HearGateRepository.state.value.clutchModeEnabled
        val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("HearGate · \"$label\" detected")
            .setContentText(
                if (isClutch) "Heard privately offline — tap to replay or open"
                else "Heard privately offline — tap to open"
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setTimeoutAfter(6000L)
            .setOnlyAlertOnce(false)
            .setContentIntent(openIntent)

        if (isClutch) {
            val replayIntent = PendingIntent.getService(
                this,
                100,
                Intent(this, HearGateForegroundService::class.java).apply {
                    action = ACTION_REPLAY_CLUTCH_MISSED
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "Replay Missed (1.25x)", replayIntent)
        }

        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm.notify(ALERT_NOTIFICATION_ID, builder.build()) }
    }

    private fun syncPowerState() {
        val nextPower = when {
            ::headphoneSleepController.isInitialized && headphoneSleepController.isInStandby ->
                PowerState.HEADPHONE_STANDBY
            ::smartPocketController.isInitialized && smartPocketController.isPocketMode ->
                PowerState.POCKET_HAZARDS_ONLY
            else -> PowerState.ACTIVE
        }
        pipeline.setPocketMode(nextPower == PowerState.POCKET_HAZARDS_ONLY)
        HearGateRepository.update { it.copy(powerState = nextPower) }
        updateNotification(HearGateRepository.state.value.serviceState)
    }

    private fun updateNotification(state: GateServiceState) {
        val nowMs = System.currentTimeMillis()
        val powerNow = HearGateRepository.state.value.powerState
        val isTerminal = state == GateServiceState.OFF || state == GateServiceState.LISTENING_IDLE
        val powerChanged = powerNow != lastNotificationPowerState

        // Debounce non-terminal notifications to >= 400ms apart (except instant PowerState transitions)
        if (!isTerminal && !powerChanged && state == lastNotificationState && nowMs - lastNotificationUpdateMs < 400L) {
            return
        }

        lastNotificationUpdateMs = nowMs
        lastNotificationState = state
        lastNotificationPowerState = powerNow
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(state))
    }

    private fun buildNotification(state: GateServiceState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val snoozeIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HearGateForegroundService::class.java).apply { action = ACTION_SNOOZE_15M },
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, HearGateForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        val keepListeningIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, HearGateForegroundService::class.java).apply { action = ACTION_KEEP_LISTENING_15S },
            PendingIntent.FLAG_IMMUTABLE
        )

        val uiState = HearGateRepository.state.value
        val contentText = when {
            state == GateServiceState.TRIGGERED_CATCHING_UP && uiState.lastTriggerDetail.isNotBlank() ->
                "Heard: ${uiState.lastTriggerDetail}"
            uiState.powerState == PowerState.HEADPHONE_STANDBY ->
                PowerState.HEADPHONE_STANDBY.pillText
            uiState.powerState == PowerState.POCKET_HAZARDS_ONLY ->
                PowerState.POCKET_HAZARDS_ONLY.pillText
            state == GateServiceState.LISTENING_IDLE && uiState.activeMediaAppName.isNotBlank() ->
                "100% on-device · Audio never saved • ${uiState.activeMediaAppName}"
            else -> "100% on-device · Audio never saved"
        }

        // Show Clutch Mode indicator if enabled and missed speech available
        val titleText = when {
            uiState.powerState == PowerState.HEADPHONE_STANDBY ->
                "HearGate — ${PowerState.HEADPHONE_STANDBY.pillText}"
            uiState.powerState == PowerState.POCKET_HAZARDS_ONLY ->
                "HearGate — ${PowerState.POCKET_HAZARDS_ONLY.pillText}"
            uiState.clutchModeEnabled && duckingEngine.hasClutchMissedSpeech ->
                "HearGate (Clutch Mode - Tap to Replay)"
            state == GateServiceState.LISTENING_IDLE || state == GateServiceState.TRIGGERED_CATCHING_UP ->
                "HearGate is listening privately"
            else ->
                "HearGate — ${state.label}"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(titleText)
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Keep Listening (15s)", keepListeningIntent)
            .addAction(0, "Snooze 15m", snoozeIntent)
            .addAction(0, "Turn Off", stopIntent)

        // Android 16 / OriginOS 7 Origin Island: request promoted ongoing for live chip
        if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                // Use reflection to call setRequestPromotedOngoing(true) for Android 16+
                val method = NotificationCompat.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                method.invoke(builder, true)
            }
        }

        return builder.build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::pipeline.isInitialized) {
            pipeline.onTrimMemory(level)
        }
    }

    override fun onDestroy() {
        snoozeJob?.cancel()
        moonshineLoadJob?.cancel()
        diagJob?.cancel()
        initJob?.cancel()
        if (::smartPocketController.isInitialized) smartPocketController.stop()
        if (::headphoneSleepController.isInitialized) headphoneSleepController.stop()
        gateManager.stopMonitoring()
        ringBuffer.clear()
        pipeline.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
