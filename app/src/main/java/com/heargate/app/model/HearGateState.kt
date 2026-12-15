package com.heargate.app.model

import android.content.Context
import com.heargate.app.ml.DetectionPipeline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

enum class TriggerType(val label: String) {
    NAME("Your Name / Word"),
    SIREN("Siren / Emergency"),
    DOORBELL("Doorbell / Knock"),
    HORN("Vehicle Horn"),
    ALARM("Alarm / Beep"),
    BABY_OR_DOG("Baby Cry / Dog Bark"),
    MANUAL_TEST("Test Alert")
}

enum class AudioRoutingState(val label: String) {
    NO_EARPHONES("No Headphones"),
    USB_WIRED("USB-C Headphones"),
    WIRED_HEADSET("Wired Headphones"),
    BLUETOOTH_A2DP("Bluetooth Headphones"),
    BLE_HEADSET("BLE Headphones")
}

enum class GateServiceState(val label: String) {
    OFF("Off"),
    SLEEPING_NO_MEDIA("Waiting for Headphones & Audio"),
    SLEEPING_APP_NOT_ACTIVE("Paused — Selected App Not Open"),
    LISTENING_IDLE("Listening for Alerts"),
    TRIGGERED_CATCHING_UP("Alert — Playing Voice"),
    PAUSED_FOR_CALL("Paused During Call"),
    SNOOZED("Snoozed for 15 min")
}

data class AllowedAppEntry(
    val packageName: String,
    val displayName: String,
    val category: String,
    val isEnabled: Boolean = true,
    val isInstalled: Boolean = false
)

object DefaultAllowedApps {
    val list = listOf(
        AllowedAppEntry("com.spotify.music", "Spotify", "Music", true),
        AllowedAppEntry("com.google.android.youtube", "YouTube", "Video", true),
        AllowedAppEntry("com.google.android.apps.youtube.music", "YouTube Music", "Music", true),
        AllowedAppEntry("com.jio.media.jiobeats", "JioSaavn", "Music", true),
        AllowedAppEntry("com.bsbportal.music", "Wynk Music", "Music", true),
        AllowedAppEntry("com.gaana", "Gaana", "Music", false),
        AllowedAppEntry("com.apple.android.music", "Apple Music", "Music", true),
        AllowedAppEntry("com.netflix.mediaclient", "Netflix", "Video", true),
        AllowedAppEntry("com.amazon.avod.thirdpartyclient", "Prime Video", "Video", true),
        AllowedAppEntry("org.videolan.vlc", "VLC Player", "Video", true),
        AllowedAppEntry("com.mxtech.videoplayer.ad", "MX Player", "Video", false),
        AllowedAppEntry("com.pubg.imobile", "BGMI", "Game", true),
        AllowedAppEntry("com.activision.callofduty.shooter", "Call of Duty Mobile", "Game", true)
    )
}

data class HearGateUiState(
    val isEnabled: Boolean = false,
    val demoAlwaysListen: Boolean = false,
    val hasMicPermission: Boolean = false,
    val hasNotifPermission: Boolean = true,
    val hasUsageAccess: Boolean = false,
    val onlyDuringSelectedApps: Boolean = false,
    val activeMediaAppName: String = "",
    val allowedApps: List<AllowedAppEntry> = DefaultAllowedApps.list,
    val mixWithoutPausing: Boolean = true,
    val vadReady: Boolean = false,
    val kwsReady: Boolean = false,
    val yamnetReady: Boolean = false,
    val engineError: String? = null,
    val liveMicRms: Float = 0f,
    val serviceState: GateServiceState = GateServiceState.OFF,
    val routingState: AudioRoutingState = AudioRoutingState.NO_EARPHONES,
    val isMediaPlaying: Boolean = false,
    val customKeywords: List<String> = listOf("Niran", "Hey Niran"),
    val learnedPhoneticAliases: List<String> = emptyList(),
    val phoneticAlias: String = "",
    val kwsThreshold: Float = 0.04f,
    val kwsBoost: Float = 2.8f,
    val lastYamnetTopLabel: String = "",
    val lastHeardSpeechText: String = "",
    val sirenEnabled: Boolean = true,
    val doorbellEnabled: Boolean = true,
    val hornEnabled: Boolean = false,
    val alarmEnabled: Boolean = true,
    val babyBarkEnabled: Boolean = false,
    val lastTriggerType: TriggerType? = null,
    val lastTriggerDetail: String = "",
    val lastConfidence: Float = 0f,
    val lastTriggerTimeMs: Long = 0L,
    val triggerToDuckLatencyMs: Long = 0L,
    val replayCatchUpSeconds: Float = 0f,
    val currentRamMb: Float = 0f,
    val batteryLevelPct: Int = 100,
    val batteryTempC: Float = 30.0f,
    val stage0Frames: Long = 0L,
    val stage1Wakes: Long = 0L,
    val falseTriggerCount: Int = 0,
    val calibrationSamplesRecorded: Int = 0,
    val acousticTemplateCount: Int = 0,
    val isTrainingRecording: Boolean = false,
    val trainingLiveLevel: Float = 0f,
    val trainingStatusMessage: String = "Enter your name/words & slang, then tap Train Word & Slang (All Voices).",
    val liveConfidence: Float = 0f
) {
    val stage1WakeRatioPct: Float
        get() = if (stage0Frames == 0L) 0f else (stage1Wakes.toFloat() / stage0Frames.toFloat()) * 100f
}

object HearGateRepository {
    private const val PREFS_NAME = "heargate_prefs"
    private const val KEY_STATE_JSON = "persistent_state_v1"

    private val _state = MutableStateFlow(HearGateUiState())
    val state: StateFlow<HearGateUiState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val ctx = context.applicationContext
        appContext = ctx
        initialized = true

        val loadedTemplates = DetectionPipeline.sharedAcousticMatcher.loadFromDisk(ctx)
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_STATE_JSON, null) ?: run {
            if (loadedTemplates > 0) {
                _state.update { it.copy(acousticTemplateCount = loadedTemplates) }
            }
            return
        }

        runCatching {
            val obj = JSONObject(rawJson)
            val kwArr = obj.optJSONArray("customKeywords")
            val keywords = if (kwArr != null) {
                (0 until kwArr.length()).mapNotNull { kwArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } else {
                listOf("Niran", "Hey Niran")
            }
            val aliasArr = obj.optJSONArray("learnedPhoneticAliases")
            val aliases = if (aliasArr != null) {
                (0 until aliasArr.length()).mapNotNull { aliasArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } else {
                emptyList()
            }
            val enabledAppsArr = obj.optJSONArray("enabledAppPackages")
            val enabledPkgSet = if (enabledAppsArr != null) {
                (0 until enabledAppsArr.length()).map { enabledAppsArr.optString(it) }.toSet()
            } else null

            _state.update { cur ->
                val updatedApps = if (enabledPkgSet != null) {
                    cur.allowedApps.map { app -> app.copy(isEnabled = app.packageName in enabledPkgSet) }
                } else {
                    cur.allowedApps
                }
                val finalTplCount = if (loadedTemplates > 0) loadedTemplates else obj.optInt("acousticTemplateCount", cur.acousticTemplateCount)
                val finalCalib = obj.optInt("calibrationSamplesRecorded", cur.calibrationSamplesRecorded)
                val statusMsg = if (finalTplCount > 0) {
                    "Restored \"${keywords.firstOrNull() ?: "word"}\" ($finalTplCount multi-voice patterns ready)."
                } else {
                    cur.trainingStatusMessage
                }
                cur.copy(
                    demoAlwaysListen = obj.optBoolean("demoAlwaysListen", cur.demoAlwaysListen),
                    onlyDuringSelectedApps = obj.optBoolean("onlyDuringSelectedApps", cur.onlyDuringSelectedApps),
                    allowedApps = updatedApps,
                    mixWithoutPausing = obj.optBoolean("mixWithoutPausing", cur.mixWithoutPausing),
                    customKeywords = keywords,
                    phoneticAlias = obj.optString("phoneticAlias", cur.phoneticAlias),
                    learnedPhoneticAliases = aliases,
                    kwsThreshold = obj.optDouble("kwsThreshold", cur.kwsThreshold.toDouble()).toFloat(),
                    kwsBoost = obj.optDouble("kwsBoost", cur.kwsBoost.toDouble()).toFloat(),
                    sirenEnabled = obj.optBoolean("sirenEnabled", cur.sirenEnabled),
                    doorbellEnabled = obj.optBoolean("doorbellEnabled", cur.doorbellEnabled),
                    hornEnabled = obj.optBoolean("hornEnabled", cur.hornEnabled),
                    alarmEnabled = obj.optBoolean("alarmEnabled", cur.alarmEnabled),
                    babyBarkEnabled = obj.optBoolean("babyBarkEnabled", cur.babyBarkEnabled),
                    calibrationSamplesRecorded = finalCalib,
                    acousticTemplateCount = finalTplCount,
                    trainingStatusMessage = statusMsg
                )
            }
        }
    }

    fun update(block: (HearGateUiState) -> HearGateUiState) {
        var prevSnapshot: HearGateUiState? = null
        var nextSnapshot: HearGateUiState? = null
        _state.update { cur ->
            prevSnapshot = cur
            block(cur).also { nextSnapshot = it }
        }
        val prev = prevSnapshot ?: return
        val next = nextSnapshot ?: return
        if (hasPersistentChanges(prev, next)) {
            persist(next)
        }
    }

    private fun hasPersistentChanges(a: HearGateUiState, b: HearGateUiState): Boolean {
        return a.customKeywords != b.customKeywords ||
            a.phoneticAlias != b.phoneticAlias ||
            a.learnedPhoneticAliases != b.learnedPhoneticAliases ||
            a.calibrationSamplesRecorded != b.calibrationSamplesRecorded ||
            a.acousticTemplateCount != b.acousticTemplateCount ||
            a.kwsThreshold != b.kwsThreshold ||
            a.kwsBoost != b.kwsBoost ||
            a.sirenEnabled != b.sirenEnabled ||
            a.doorbellEnabled != b.doorbellEnabled ||
            a.hornEnabled != b.hornEnabled ||
            a.alarmEnabled != b.alarmEnabled ||
            a.babyBarkEnabled != b.babyBarkEnabled ||
            a.mixWithoutPausing != b.mixWithoutPausing ||
            a.onlyDuringSelectedApps != b.onlyDuringSelectedApps ||
            a.demoAlwaysListen != b.demoAlwaysListen ||
            a.allowedApps.map { it.packageName to it.isEnabled } != b.allowedApps.map { it.packageName to it.isEnabled }
    }

    private fun persist(state: HearGateUiState) {
        val ctx = appContext ?: return
        runCatching {
            val obj = JSONObject().apply {
                put("demoAlwaysListen", state.demoAlwaysListen)
                put("onlyDuringSelectedApps", state.onlyDuringSelectedApps)
                put("mixWithoutPausing", state.mixWithoutPausing)
                put("customKeywords", JSONArray(state.customKeywords))
                put("phoneticAlias", state.phoneticAlias)
                put("learnedPhoneticAliases", JSONArray(state.learnedPhoneticAliases))
                put("kwsThreshold", state.kwsThreshold.toDouble())
                put("kwsBoost", state.kwsBoost.toDouble())
                put("sirenEnabled", state.sirenEnabled)
                put("doorbellEnabled", state.doorbellEnabled)
                put("hornEnabled", state.hornEnabled)
                put("alarmEnabled", state.alarmEnabled)
                put("babyBarkEnabled", state.babyBarkEnabled)
                put("calibrationSamplesRecorded", state.calibrationSamplesRecorded)
                put("acousticTemplateCount", state.acousticTemplateCount)
                put(
                    "enabledAppPackages",
                    JSONArray(state.allowedApps.filter { it.isEnabled }.map { it.packageName })
                )
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STATE_JSON, obj.toString())
                .apply()
        }
    }
}
