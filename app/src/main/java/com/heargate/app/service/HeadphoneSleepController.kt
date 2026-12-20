package com.heargate.app.service

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Zero-permission AudioDeviceCallback controller for Headphone-Aware Auto-Sleep.
 * Keeps the microphone FGS alive while stopping AudioRecord cleanly when headphones disconnect
 * and resuming capture after a 400 ms reconnect debounce.
 */
class HeadphoneSleepController(
    context: Context,
    private val isFeatureEnabled: () -> Boolean,
    private val onSleepStateChanged: (sleeping: Boolean, reason: String) -> Unit
) {

    companion object {
        private const val TAG = "HG_SMART"
        private const val RECONNECT_DEBOUNCE_MS = 400L

        fun isHeadphoneOutputConnected(audioManager: AudioManager): Boolean {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (device in outputs) {
                val type = device.type
                if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                ) {
                    return true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    type == AudioDeviceInfo.TYPE_BLE_HEADSET
                ) {
                    return true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    type == AudioDeviceInfo.TYPE_BLE_BROADCAST
                ) {
                    return true
                }
            }
            return false
        }
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var isInStandby: Boolean = false
        private set

    @Volatile
    private var isStarted = false

    private val wakeDebounceRunnable = Runnable {
        if (!isStarted) return@Runnable
        evaluate(reason = "headphones_connected")
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (!isStarted) return
            mainHandler.removeCallbacks(wakeDebounceRunnable)
            mainHandler.postDelayed(wakeDebounceRunnable, RECONNECT_DEBOUNCE_MS)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!isStarted) return
            mainHandler.removeCallbacks(wakeDebounceRunnable)
            evaluate(reason = "headphones_disconnected")
        }
    }

    fun start() {
        if (isStarted) {
            evaluate(reason = "service_refresh")
            return
        }
        isStarted = true
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        evaluate(reason = "service_start")
    }

    fun stop() {
        if (!isStarted && !isInStandby) return
        isStarted = false
        mainHandler.removeCallbacks(wakeDebounceRunnable)
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        isInStandby = false
    }

    fun onSettingChanged(enabled: Boolean) {
        if (!isStarted) return
        mainHandler.removeCallbacks(wakeDebounceRunnable)
        evaluate(reason = if (enabled) "setting_enabled" else "setting_disabled")
    }

    private fun evaluate(reason: String) {
        val enabled = isFeatureEnabled()
        if (!enabled) {
            val wasStandby = isInStandby
            isInStandby = false
            if (wasStandby) {
                Log.i(TAG, "HEADPHONE_WAKE reason=setting_disabled")
            }
            onSleepStateChanged(false, "setting_disabled")
            return
        }
        val connected = isHeadphoneOutputConnected(audioManager)
        val shouldSleep = !connected

        if (shouldSleep) {
            if (!isInStandby) {
                isInStandby = true
                Log.i(TAG, "HEADPHONE_SLEEP connected=false")
                onSleepStateChanged(true, reason)
            }
        } else {
            if (isInStandby) {
                isInStandby = false
                Log.i(TAG, "HEADPHONE_WAKE reason=$reason")
                onSleepStateChanged(false, reason)
            }
        }
    }
}
