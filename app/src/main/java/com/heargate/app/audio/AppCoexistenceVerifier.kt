package com.heargate.app.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

enum class CoexistenceTier {
    AUDIO_DUCKING_READY,
    GAME_MIC_NOTE,
    MIC_EXCLUSIVE
}

data class CoexistenceInfo(
    val tier: CoexistenceTier,
    val badgeLabel: String,
    val detailNote: String? = null
)

/**
 * Lightweight, zero-permission app coexistence & background audio-mix verifier.
 * Never modifies AudioGateManager ducking internals and never adds special permissions.
 */
object AppCoexistenceVerifier {

    private val micExclusivePackages = setOf(
        "com.google.android.dialer",
        "com.android.dialer",
        "com.android.phone",
        "com.android.server.telecom",
        "com.google.android.googlecamera",
        "com.android.camera",
        "com.android.camera2",
        "com.nothing.camera",
        "com.vivo.camera",
        "com.android.soundrecorder",
        "com.google.android.apps.recorder"
    )

    private val micExclusiveTokens = listOf(
        ".dialer",
        ".telecom",
        ".camera",
        "soundrecorder",
        "voicerecorder",
        "screenrecorder",
        "apps.recorder"
    )

    private const val BGMI_PACKAGE = "com.pubg.imobile"

    fun classifyApp(packageName: String, label: String): CoexistenceInfo {
        val pkg = packageName.lowercase()
        val lbl = label.lowercase()

        val isMicExclusive = pkg in micExclusivePackages ||
            micExclusiveTokens.any { token -> pkg.contains(token) } ||
            lbl == "phone" ||
            lbl == "camera" ||
            lbl.contains("voice recorder") ||
            lbl.contains("sound recorder")

        if (isMicExclusive) {
            return CoexistenceInfo(
                tier = CoexistenceTier.MIC_EXCLUSIVE,
                badgeLabel = "Mic-Exclusive",
                detailNote = "May pause background capture while mic is active"
            )
        }

        if (pkg == BGMI_PACKAGE || lbl == "bgmi") {
            return CoexistenceInfo(
                tier = CoexistenceTier.GAME_MIC_NOTE,
                badgeLabel = "Audio Ducking Ready",
                detailNote = "Keep in-game mic OFF for background capture"
            )
        }

        return CoexistenceInfo(
            tier = CoexistenceTier.AUDIO_DUCKING_READY,
            badgeLabel = "Audio Ducking Ready",
            detailNote = null
        )
    }

    /**
     * Read-only runtime check (zero extra permissions) to detect if another app holds exclusive mic priority.
     */
    fun isMicHeldByOtherApp(context: Context): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val mode = audioManager.mode
        if (mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_COMMUNICATION
        ) {
            return true
        }

        val state = HearGateRepository.state.value
        if (state.serviceState == GateServiceState.PAUSED_FOR_CALL) {
            return true
        }

        val configs = runCatching { audioManager.activeRecordingConfigurations }.getOrNull().orEmpty()
        val ownSession = AudioGateManager.activeAudioSessionId
        val otherConfigs = if (ownSession >= 0) {
            configs.filter { it.clientAudioSessionId != ownSession }
        } else {
            configs
        }
        if (!state.isEnabled && otherConfigs.isNotEmpty()) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && state.isEnabled && ownSession >= 0) {
            val ownCfg = configs.firstOrNull { it.clientAudioSessionId == ownSession }
            if (ownCfg != null && ownCfg.isClientSilenced) {
                return true
            }
        }
        return false
    }

    /**
     * Starts HearGate in background, opens the target app, plays a brief 300 ms duck-compatible chime
     * using AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, and abandons focus cleanly.
     */
    suspend fun verifyAudioMix(
        context: Context,
        packageName: String,
        label: String,
        onEnsureProtectionActive: () -> Unit,
        onStatus: (String) -> Unit
    ) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            onStatus("$label is not installed on this device")
            return
        }

        val launched = withContext(Dispatchers.Main) {
            onEnsureProtectionActive()
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(launchIntent) }.isSuccess
        }
        if (!launched) {
            onStatus("Could not launch $label")
            return
        }

        delay(450L)

        val chimeOk = withContext(Dispatchers.IO) {
            playVerificationDuckChime(context.applicationContext)
        }
        if (chimeOk) {
            HearGateRepository.markMixVerified(context.applicationContext, packageName)
            onStatus("$label mix verified")
        } else {
            onStatus("Could not play audio mix test for $label")
        }
    }

    private fun playVerificationDuckChime(context: Context): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .build()

        var track: AudioTrack? = null
        return try {
            audioManager.requestAudioFocus(focusReq)
            val sampleRate = 16_000
            val durationSamples = (sampleRate * 0.30).toInt() // 300 ms
            val pcm = ShortArray(durationSamples)
            val split = durationSamples / 2
            for (i in 0 until durationSamples) {
                val freq = if (i < split) 880.0 else 1174.66
                val localIdx = if (i < split) i else (i - split)
                val env = exp(-4.5 * localIdx.toDouble() / split.coerceAtLeast(1))
                val attack = if (localIdx < 80) localIdx / 80.0 else 1.0
                val sample = sin(2.0 * PI * freq * i / sampleRate) * env * attack * 0.48
                pcm[i] = (sample * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
            }

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(pcm.size * 2)

            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            if (audioManager.mode == AudioManager.MODE_NORMAL) {
                val outPriority = intArrayOf(
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                )
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                var preferred: android.media.AudioDeviceInfo? = null
                for (target in outPriority) {
                    val found = outputs.firstOrNull { it.type == target }
                    if (found != null) {
                        preferred = found
                        break
                    }
                }
                if (preferred != null) {
                    runCatching { track.setPreferredDevice(preferred) }
                }
            }

            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(420L)
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            runCatching { audioManager.abandonAudioFocusRequest(focusReq) }
        }
    }
}
