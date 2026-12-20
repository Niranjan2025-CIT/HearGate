package com.heargate.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Smart Pocket Mode controller bound to HearGateForegroundService lifecycle:
 * - Enters POCKET_HAZARDS_ONLY after 4000 ms of sustained proximity near + dark/screen-off.
 * - Exits in 0 ms when proximity clears, bright light (>= 10 lux) returns, or setting is disabled.
 * - Skips only Parakeet speech feeding/decoding in pocket while keeping YAMNet hazards 100% active.
 */
class SmartPocketController(
    private val context: Context,
    private val isFeatureEnabled: () -> Boolean,
    private val onPocketModeChanged: (Boolean) -> Unit
) : SensorEventListener {

    companion object {
        private const val TAG = "HG_SMART"
        private const val POCKET_DEBOUNCE_MS = 4_000L
        private const val LIGHT_FRESHNESS_NANOS = 5_000_000_000L
        private const val DARK_LUX_THRESHOLD = 10f
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val proximitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val lightSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

    @Volatile
    var isPocketMode: Boolean = false
        private set

    @Volatile
    private var isStarted = false

    @Volatile
    private var isNear = false

    @Volatile
    private var lastLux: Float = 100f

    @Volatile
    private var lastLightTsNanos: Long = 0L

    private var isPendingEnter = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!isStarted) return
            evaluateState()
        }
    }

    private val enterPocketRunnable = Runnable {
        isPendingEnter = false
        if (!isStarted) return@Runnable
        val enabled = isFeatureEnabled()
        val darkOrOff = isDarkOrScreenOff()
        if (enabled && isNear && darkOrOff && !isPocketMode) {
            isPocketMode = true
            Log.i(
                TAG,
                "POCKET_ENTER near=$isNear lux=$lastLux fresh=${isLightFresh()} interactive=${powerManager.isInteractive}"
            )
            onPocketModeChanged(true)
        }
    }

    fun start() {
        if (isStarted) {
            evaluateState()
            return
        }
        isStarted = true
        isNear = false
        lastLux = 100f
        lastLightTsNanos = 0L
        isPendingEnter = false

        proximitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(
                appContext,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        evaluateState()
    }

    fun stop() {
        if (!isStarted && !isPocketMode && !isPendingEnter) return
        isStarted = false
        mainHandler.removeCallbacks(enterPocketRunnable)
        isPendingEnter = false
        runCatching { sensorManager.unregisterListener(this) }
        runCatching { appContext.unregisterReceiver(screenReceiver) }
        if (isPocketMode) {
            isPocketMode = false
            Log.i(TAG, "POCKET_EXIT reason=service_stopped")
            onPocketModeChanged(false)
        }
        isNear = false
    }

    fun onSettingChanged(enabled: Boolean) {
        if (!isStarted) return
        if (!enabled) {
            exitOrCancel("setting_disabled")
        } else {
            evaluateState()
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !isStarted) return
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val prox = proximitySensor
                isNear = prox != null && prox.maximumRange > 0f && event.values[0] < prox.maximumRange
            }
            Sensor.TYPE_LIGHT -> {
                lastLux = event.values[0]
                lastLightTsNanos = SystemClock.elapsedRealtimeNanos()
            }
        }
        evaluateState()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Not needed
    }

    private fun isLightFresh(): Boolean {
        val ts = lastLightTsNanos
        return ts > 0L && (SystemClock.elapsedRealtimeNanos() - ts) <= LIGHT_FRESHNESS_NANOS
    }

    private fun isDarkOrScreenOff(): Boolean {
        return (lightSensor == null) || !powerManager.isInteractive || (isLightFresh() && lastLux < DARK_LUX_THRESHOLD)
    }

    private fun evaluateState() {
        val enabled = isFeatureEnabled()
        val prox = proximitySensor
        if (!enabled || prox == null || prox.maximumRange <= 0f) {
            exitOrCancel(if (!enabled) "setting_disabled" else "proximity_unavailable")
            return
        }
        val lightFresh = isLightFresh()
        val brightLight = lightFresh && lastLux >= DARK_LUX_THRESHOLD

        if (!isNear) {
            exitOrCancel("proximity_uncovered")
            return
        }
        if (brightLight) {
            exitOrCancel("bright_light_lux_${lastLux.toInt()}")
            return
        }

        val darkOrOff = isDarkOrScreenOff()
        if (isNear && darkOrOff) {
            if (!isPocketMode && !isPendingEnter) {
                isPendingEnter = true
                mainHandler.postDelayed(enterPocketRunnable, POCKET_DEBOUNCE_MS)
            }
        } else {
            cancelPendingEnter()
        }
    }

    private fun cancelPendingEnter() {
        if (isPendingEnter) {
            mainHandler.removeCallbacks(enterPocketRunnable)
            isPendingEnter = false
        }
    }

    private fun exitOrCancel(reason: String) {
        cancelPendingEnter()
        if (isPocketMode) {
            isPocketMode = false
            Log.i(TAG, "POCKET_EXIT reason=$reason")
            onPocketModeChanged(false)
        }
    }
}
