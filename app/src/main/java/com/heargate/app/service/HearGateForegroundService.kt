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

        const val ACTION_START = "com.heargate.app.ACTION_START"
        const val ACTION_STOP = "com.heargate.app.ACTION_STOP"
        const val ACTION_SNOOZE_15M = "com.heargate.app.ACTION_SNOOZE_15M"
        const val ACTION_TEST_TRIGGER = "com.heargate.app.ACTION_TEST_TRIGGER"
        const val ACTION_RELOAD_KEYWORDS = "com.heargate.app.ACTION_RELOAD_KEYWORDS"
        const val ACTION_REEVALUATE_GATE = "com.heargate.app.ACTION_REEVALUATE_GATE"
        const val ACTION_PAUSE_FOR_TRAINING = "com.heargate.app.ACTION_PAUSE_FOR_TRAINING"
        const val ACTION_RESUME_AFTER_TRAINING = "com.heargate.app.ACTION_RESUME_AFTER_TRAINING"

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

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var snoozeJob: Job? = null
    private var initJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        HearGateRepository.init(applicationContext)
        createNotificationChannel()

        ringBuffer = PcmRingBuffer()
        duckingEngine = DuckingAndReplayEngine(
            context = this,
            ringBuffer = ringBuffer,
            onReplayStateChanged = { replaying ->
                pipeline.isMutedForReplay = replaying
            },
            onStateChanged = { state ->
                HearGateRepository.update { it.copy(serviceState = state) }
                updateNotification(state)
            }
        )
        pipeline = DetectionPipeline(
            context = this,
            onTrigger = { type, detail, conf, sampleIdx ->
                duckingEngine.trigger(type, detail, conf, sampleIdx)
            },
            onLiveVadSample = { pcm, count, vadProb ->
                duckingEngine.offerLiveTailSample(pcm, count, vadProb)
            }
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

        initJob = serviceScope.launch(Dispatchers.IO) {
            pipeline.initialize()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        if (action == ACTION_STOP) {
            HearGateRepository.update { it.copy(isEnabled = false, serviceState = GateServiceState.OFF) }
            gateManager.stopMonitoring()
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
                gateManager.stopMonitoring()
                HearGateRepository.update { it.copy(serviceState = GateServiceState.SNOOZED) }
                updateNotification(GateServiceState.SNOOZED)
                snoozeJob = serviceScope.launch {
                    delay(15 * 60 * 1000L)
                    if (HearGateRepository.state.value.isEnabled) {
                        gateManager.startMonitoring()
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
            }

            ACTION_RESUME_AFTER_TRAINING -> {
                gateManager.setPausedForTraining(false)
            }

            else -> {
                HearGateRepository.update { it.copy(isEnabled = true, engineError = null) }
                gateManager.startMonitoring()
            }
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "HearGate Live Alerts",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when HearGate is listening or sleeping"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(state: GateServiceState) {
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

        val uiState = HearGateRepository.state.value
        val contentText = when {
            state == GateServiceState.TRIGGERED_CATCHING_UP && uiState.lastTriggerDetail.isNotBlank() ->
                "Heard: ${uiState.lastTriggerDetail}"
            state == GateServiceState.LISTENING_IDLE && uiState.activeMediaAppName.isNotBlank() ->
                "Listening while using ${uiState.activeMediaAppName}"
            else -> state.label
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("HearGate (Offline)")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Snooze 15m", snoozeIntent)
            .addAction(0, "Turn Off", stopIntent)
            .build()
    }

    override fun onDestroy() {
        snoozeJob?.cancel()
        initJob?.cancel()
        gateManager.stopMonitoring()
        pipeline.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
