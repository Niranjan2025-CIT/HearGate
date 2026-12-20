package com.heargate.app.model

import android.content.Context
import android.content.Intent
import com.heargate.app.ml.DetectionPipeline
import com.heargate.app.service.HearGateForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class TriggerType(val label: String) {
    NAME("Your Name / Word"),
    SIREN("Siren / Emergency"),
    DOORBELL("Doorbell / Knock"),
    HORN("Vehicle Horn"),
    ALARM("Alarm / Beep"),
    BABY_OR_DOG("Baby Cry / Dog Bark"),
    MANUAL_TEST("Alert")
}

enum class AudioRoutingState(val label: String) {
    NO_EARPHONES("No Headphones"),
    USB_WIRED("USB-C Headphones"),
    WIRED_HEADSET("Wired Headphones"),
    BLUETOOTH_A2DP("Bluetooth Headphones"),
    BLE_HEADSET("BLE Headphones")
}

enum class ContextTriggerKind { SOUND, WORD }

data class ContextTriggerItem(
    val id: String,
    val label: String,
    val kind: ContextTriggerKind,
    val soundKey: String? = null,
    val phrase: String? = null
)

enum class ContextModePreset(
    val presetKey: String,
    val label: String,
    val phrases: List<String>,
    val soundSummary: String,
    val comingSoonMessage: String = "",
    val isComingSoon: Boolean = false,
    val extraSiren: Boolean = false,
    val extraHorn: Boolean = false,
    val extraTrainHorn: Boolean = false,
    val extraBabyCry: Boolean = false,
    val extraDoorbell: Boolean = false,
    val extraAlarm: Boolean = false
) {
    ROAD_SAFETY(
        presetKey = "road_safety",
        label = "Road Safety",
        phrases = emptyList(),
        soundSummary = "Sirens, Vehicle/Car Horn (sound only)",
        extraSiren = true,
        extraHorn = true
    ),
    HOME_CARE(
        presetKey = "home_care",
        label = "Home & Care",
        phrases = listOf("Help", "Delivery"),
        soundSummary = "Baby Crying, Doorbell, Fire Alarm + \"Help\", \"Delivery\"",
        extraBabyCry = true,
        extraDoorbell = true,
        extraAlarm = true
    ),
    IQOO_GAMER(
        presetKey = "iqoo_gamer",
        label = "iQOO Gamer",
        phrases = listOf("Dinner", "Delivery"),
        soundSummary = "Doorbell, Fire Alarm + \"Dinner\", \"Delivery\"",
        extraDoorbell = true,
        extraAlarm = true
    ),
    AIRPORT(
        presetKey = "airport",
        label = "Airport",
        phrases = emptyList(),
        soundSummary = "Gate & boarding alerts",
        comingSoonMessage = "Airport Mode (gate & boarding alerts) — Coming in v3.2",
        isComingSoon = true
    ),
    RAIL_METRO(
        presetKey = "rail_metro",
        label = "Rail / Metro",
        phrases = emptyList(),
        soundSummary = "Platform & station alerts",
        comingSoonMessage = "Rail & Metro Mode (platform & station alerts) — Coming in v3.2",
        isComingSoon = true
    );

    fun itemsForPreset(): List<ContextTriggerItem> = when (this) {
        ROAD_SAFETY -> listOf(
            ContextTriggerItem("siren", "Sirens", ContextTriggerKind.SOUND, soundKey = "siren"),
            ContextTriggerItem("horn", "Vehicle / Car Horn", ContextTriggerKind.SOUND, soundKey = "horn")
        )
        HOME_CARE -> listOf(
            ContextTriggerItem("baby_cry", "Baby Crying", ContextTriggerKind.SOUND, soundKey = "baby_cry"),
            ContextTriggerItem("doorbell", "Doorbell / Knock", ContextTriggerKind.SOUND, soundKey = "doorbell"),
            ContextTriggerItem("alarm", "Fire Alarm", ContextTriggerKind.SOUND, soundKey = "alarm"),
            ContextTriggerItem("word_help", "Help", ContextTriggerKind.WORD, phrase = "Help"),
            ContextTriggerItem("word_delivery", "Delivery", ContextTriggerKind.WORD, phrase = "Delivery")
        )
        IQOO_GAMER -> listOf(
            ContextTriggerItem("doorbell", "Doorbell / Knock", ContextTriggerKind.SOUND, soundKey = "doorbell"),
            ContextTriggerItem("alarm", "Fire Alarm", ContextTriggerKind.SOUND, soundKey = "alarm"),
            ContextTriggerItem("word_dinner", "Dinner", ContextTriggerKind.WORD, phrase = "Dinner"),
            ContextTriggerItem("word_delivery", "Delivery", ContextTriggerKind.WORD, phrase = "Delivery")
        )
        AIRPORT, RAIL_METRO -> emptyList()
    }

    companion object {
        val activePresets: List<ContextModePreset> = entries.filter { !it.isComingSoon }
        val comingSoonPresets: List<ContextModePreset> = entries.filter { it.isComingSoon }
        fun itemKey(preset: ContextModePreset, itemId: String): String = "${preset.name}:$itemId"
        fun fromKey(key: String): ContextModePreset? = entries.firstOrNull { it.presetKey == key }
    }
}

data class ContextWordItem(
    val id: String = java.util.UUID.randomUUID().toString(),
    val text: String,
    val enabled: Boolean = true
)

data class ContextConfigState(
    val presetKey: String,
    val words: List<ContextWordItem>,
    val disabledSounds: Set<String> = emptySet(),
    val includeMyName: Boolean = false
)

fun defaultContextConfigFor(preset: ContextModePreset): ContextConfigState = when (preset) {
    ContextModePreset.ROAD_SAFETY -> ContextConfigState(
        presetKey = preset.presetKey,
        words = emptyList(),
        disabledSounds = emptySet(),
        includeMyName = false
    )
    ContextModePreset.HOME_CARE -> ContextConfigState(
        presetKey = preset.presetKey,
        words = listOf(
            ContextWordItem(id = "default_home_help", text = "Help", enabled = true),
            ContextWordItem(id = "default_home_delivery", text = "Delivery", enabled = true)
        ),
        disabledSounds = emptySet(),
        includeMyName = true
    )
    ContextModePreset.IQOO_GAMER -> ContextConfigState(
        presetKey = preset.presetKey,
        words = listOf(
            ContextWordItem(id = "default_gamer_dinner", text = "Dinner", enabled = true),
            ContextWordItem(id = "default_gamer_delivery", text = "Delivery", enabled = true)
        ),
        disabledSounds = emptySet(),
        includeMyName = true
    )
    ContextModePreset.AIRPORT, ContextModePreset.RAIL_METRO -> ContextConfigState(
        presetKey = preset.presetKey,
        words = emptyList(),
        disabledSounds = emptySet(),
        includeMyName = false
    )
}

fun defaultContextConfigs(): Map<String, ContextConfigState> =
    ContextModePreset.activePresets.associate { it.presetKey to defaultContextConfigFor(it) }

object DefaultProtectedApps {
    val list: List<String> = listOf(
        "com.spotify.music",
        "com.instagram.android",
        "com.google.android.youtube",
        "com.pubg.imobile"
    )
    val fallbackLabels: Map<String, String> = mapOf(
        "com.spotify.music" to "Spotify",
        "com.instagram.android" to "Instagram",
        "com.google.android.youtube" to "YouTube",
        "com.pubg.imobile" to "BGMI"
    )
}

data class ContextScheduleEntry(
    val id: String,
    val preset: ContextModePreset,
    val startMinutes: Int, // 0..1439
    val endMinutes: Int,   // 0..1439 (supports overnight wrap)
    val isEnabled: Boolean = true
) {
    fun isActiveAt(minuteOfDay: Int): Boolean {
        if (!isEnabled) return false
        val m = minuteOfDay.coerceIn(0, 1439)
        if (startMinutes == endMinutes) return true
        return if (startMinutes < endMinutes) {
            m in startMinutes until endMinutes
        } else {
            m >= startMinutes || m < endMinutes
        }
    }

    fun formatTimeRange(): String = "${formatMinutes(startMinutes)} - ${formatMinutes(endMinutes)}"

    companion object {
        fun formatMinutes(totalMinutes: Int): String {
            val clamped = totalMinutes.coerceIn(0, 1439)
            val h = clamped / 60
            val m = clamped % 60
            return String.format(java.util.Locale.US, "%02d:%02d", h, m)
        }
    }
}

data class EffectiveContextSnapshot(
    val presets: Set<ContextModePreset>,
    val phrases: List<String>,
    val extraSiren: Boolean,
    val extraHorn: Boolean,
    val extraTrainHorn: Boolean,
    val extraBabyCry: Boolean,
    val extraDoorbell: Boolean,
    val extraAlarm: Boolean
) {
    companion object {
        val EMPTY = EffectiveContextSnapshot(
            presets = emptySet(),
            phrases = emptyList(),
            extraSiren = false,
            extraHorn = false,
            extraTrainHorn = false,
            extraBabyCry = false,
            extraDoorbell = false,
            extraAlarm = false
        )

        fun from(
            presets: Set<ContextModePreset>,
            disabledItems: Set<String> = emptySet(),
            contextConfigs: Map<String, ContextConfigState>? = null,
            userName: String = ""
        ): EffectiveContextSnapshot {
            if (presets.isEmpty()) return EMPTY
            if (contextConfigs != null) {
                val enabledSounds = mutableSetOf<String>()
                val enabledPhrases = mutableListOf<String>()
                val seenPhrases = mutableSetOf<String>()
                for (preset in presets) {
                    val cfg = contextConfigs[preset.presetKey] ?: defaultContextConfigFor(preset)
                    preset.itemsForPreset()
                        .filter { it.kind == ContextTriggerKind.SOUND }
                        .forEach { soundItem ->
                            val sk = soundItem.soundKey
                            if (sk != null && sk !in cfg.disabledSounds) {
                                enabledSounds.add(sk)
                            }
                        }
                    cfg.words.filter { it.enabled && it.text.isNotBlank() }.forEach { w ->
                        val clean = w.text.trim().replace(Regex("\\s+"), " ")
                        if (seenPhrases.add(clean.lowercase())) {
                            enabledPhrases.add(clean)
                        }
                    }
                    val cleanName = userName.trim().replace(Regex("\\s+"), " ")
                    if (cfg.includeMyName && cleanName.isNotEmpty() && seenPhrases.add(cleanName.lowercase())) {
                        enabledPhrases.add(cleanName)
                    }
                }
                return EffectiveContextSnapshot(
                    presets = presets,
                    phrases = enabledPhrases,
                    extraSiren = "siren" in enabledSounds,
                    extraHorn = "horn" in enabledSounds,
                    extraTrainHorn = presets.any { it.extraTrainHorn },
                    extraBabyCry = "baby_cry" in enabledSounds,
                    extraDoorbell = "doorbell" in enabledSounds,
                    extraAlarm = "alarm" in enabledSounds
                )
            }
            val enabledByPreset = presets.flatMap { preset ->
                preset.itemsForPreset().filter { item ->
                    ContextModePreset.itemKey(preset, item.id) !in disabledItems
                }
            }
            val enabledSounds = enabledByPreset.mapNotNull { it.soundKey }.toSet()
            val enabledPhrases = enabledByPreset.mapNotNull { it.phrase }.distinct()
            return EffectiveContextSnapshot(
                presets = presets,
                phrases = enabledPhrases,
                extraSiren = "siren" in enabledSounds,
                extraHorn = "horn" in enabledSounds,
                extraTrainHorn = presets.any { it.extraTrainHorn },
                extraBabyCry = "baby_cry" in enabledSounds,
                extraDoorbell = "doorbell" in enabledSounds,
                extraAlarm = "alarm" in enabledSounds
            )
        }
    }
}

enum class PowerState(val pillText: String) {
    ACTIVE("Listening privately"),
    POCKET_HAZARDS_ONLY("Pocket Mode \u00B7 Hazards active"),
    HEADPHONE_STANDBY("Standby \u00B7 Connect headphones")
}

enum class GateServiceState(val label: String) {
    OFF("Protection paused"),
    SLEEPING_NO_MEDIA("Waiting for Headphones & Audio"),
    SLEEPING_APP_NOT_ACTIVE("Paused — Selected App Not Open"),
    LISTENING_IDLE("Listening privately"),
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

data class WordPoolEntry(
    val word: String,
    val isEnabled: Boolean = true,
    val isStarter: Boolean = false,
    val phoneticVariants: List<String> = emptyList(),
    val takesRecorded: Int = 0
)

data class CalibrationSessionState(
    val targetWord: String = "",
    val takesRecorded: Int = 0,
    val rawTakeHearings: List<String> = emptyList(),
    val candidateVariants: List<String> = emptyList(),
    val selectedVariants: Set<String> = emptySet(),
    val isActive: Boolean = false
)

object DefaultWordPool {
    val legacyDefaults = setOf("niran", "hey niran", "amma", "appa", "anna", "akka", "machi", "dei", "come", "wait")
    val list: List<WordPoolEntry> = emptyList()
}

data class HearGateUiState(
    val isEnabled: Boolean = false,
    val smartPocketModeEnabled: Boolean = true,
    val headphoneAutoSleepEnabled: Boolean = false,
    val powerState: PowerState = PowerState.ACTIVE,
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
    val customKeywords: List<String> = emptyList(),
    val wordPool: List<WordPoolEntry> = DefaultWordPool.list,
    val calibrationSession: CalibrationSessionState = CalibrationSessionState(),
    val learnedPhoneticAliases: List<String> = emptyList(),
    val phoneticAlias: String = "",
    val kwsThreshold: Float = 0.18f,
    val kwsBoost: Float = 1.6f,
    val clutchModeEnabled: Boolean = true,
    val lastTriggerLatencyMs: Long = 0L,
    val lastYamnetTopLabel: String = "",
    val lastHeardSpeechText: String = "",
    val sirenEnabled: Boolean = true,
    val doorbellEnabled: Boolean = true,
    val hornEnabled: Boolean = false,
    val alarmEnabled: Boolean = true,
    val babyBarkEnabled: Boolean = false,
    val activeContextPreset: ContextModePreset? = null,
    val activeContextPresets: Set<ContextModePreset> = emptySet(),
    val scheduledActivePresets: Set<ContextModePreset> = emptySet(),
    val contextSchedules: List<ContextScheduleEntry> = emptyList(),
    val disabledContextItems: Set<String> = emptySet(),
    val userName: String = "",
    val contextConfigs: Map<String, ContextConfigState> = defaultContextConfigs(),
    val protectedAppPackages: List<String> = DefaultProtectedApps.list,
    val mixVerifiedPackages: Set<String> = emptySet(),
    val isMicBusyOtherApp: Boolean = false,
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
    val trainingStatusMessage: String = "Add any word or name above to build your dynamic Word Pool.",
    val liveConfidence: Float = 0f
) {
    val stage1WakeRatioPct: Float
        get() = if (stage0Frames == 0L) 0f else (stage1Wakes.toFloat() / stage0Frames.toFloat()) * 100f

    val vadSleepRatioPct: Float
        get() = if (stage0Frames == 0L) 0f else ((stage0Frames - stage1Wakes).toFloat() / stage0Frames.toFloat()) * 100f

    val effectiveContextPresets: Set<ContextModePreset>
        get() = activeContextPresets + scheduledActivePresets

    fun configFor(preset: ContextModePreset): ContextConfigState =
        contextConfigs[preset.presetKey] ?: defaultContextConfigFor(preset)

    fun activeListeningSummary(): List<String> {
        val preset = activeContextPreset?.takeIf { !it.isComingSoon }
        val cleanName = userName.trim().replace(Regex("\\s+"), " ")
        if (preset != null) {
            val cfg = configFor(preset)
            val words = cfg.words.filter { it.enabled && it.text.isNotBlank() }.map { it.text.trim() }
            return if (cfg.includeMyName && cleanName.isNotEmpty()) {
                (words + cleanName).distinct()
            } else {
                words
            }
        }
        val poolWords = if (wordPool.isNotEmpty()) {
            wordPool.filter { it.isEnabled && it.word.isNotBlank() }.map { it.word.trim() }
        } else {
            customKeywords.filter { it.isNotBlank() }.map { it.trim() }
        }
        return if (cleanName.isNotEmpty()) {
            (listOf(cleanName) + poolWords.filter { !it.equals(cleanName, ignoreCase = true) }).distinct().take(4)
        } else {
            poolWords.distinct().take(4)
        }
    }

    fun activeContextLine(): String {
        val preset = activeContextPreset?.takeIf { !it.isComingSoon }
        val cleanName = userName.trim().replace(Regex("\\s+"), " ")
        if (preset == null) {
            val summary = activeListeningSummary()
            return if (summary.isNotEmpty()) "Active: Name-Only (${summary.joinToString(", ")})"
            else "Active: Name-Only (No name set)"
        }
        val cfg = configFor(preset)
        val enabledSounds = preset.itemsForPreset()
            .filter { it.kind == ContextTriggerKind.SOUND && it.soundKey !in cfg.disabledSounds }
            .map { it.label }
        val enabledWords = cfg.words
            .filter { it.enabled && it.text.isNotBlank() }
            .map { "\"${it.text.trim()}\"" }
            .toMutableList()
        if (cfg.includeMyName && cleanName.isNotEmpty()) {
            enabledWords.add(cleanName)
        }
        val parts = enabledSounds + enabledWords
        return if (parts.isEmpty()) {
            "No alerts active in ${preset.label}"
        } else if (enabledWords.isEmpty()) {
            "Active: ${enabledSounds.joinToString(", ")} (0 words)"
        } else {
            "Active: ${parts.joinToString(", ")}"
        }
    }
}

object HearGateRepository {
    val activeContextPresetRef = java.util.concurrent.atomic.AtomicReference<ContextModePreset?>(null)
    val activeContextSnapshotRef = java.util.concurrent.atomic.AtomicReference(EffectiveContextSnapshot.EMPTY)

    @Volatile
    var activeSpeechWordsSnapshot: List<WordPoolEntry> = emptyList()
        private set

    @Volatile
    var activeSoundsSnapshot: Set<String> = emptySet()
        private set

    fun getActiveSpeechTargets(): List<WordPoolEntry> = activeSpeechWordsSnapshot

    fun getEffectiveActiveWords(): List<String> = activeSpeechWordsSnapshot.map { it.word }

    fun getEffectiveActiveSounds(): Set<String> = activeSoundsSnapshot

    fun currentMinuteOfDay(): Int {
        val cal = java.util.Calendar.getInstance()
        return cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    }

    private fun collectEnabledGlobalWords(cur: HearGateUiState): List<String> {
        val raw = mutableListOf<String>()
        val cleanUser = cur.userName.trim().replace(Regex("\\s+"), " ")
        if (cleanUser.isNotEmpty()) {
            raw.add(cleanUser)
        }
        val pool = if (cur.wordPool.isNotEmpty()) {
            cur.wordPool.filter { it.isEnabled && it.word.isNotBlank() }.map { it.word }
        } else {
            cur.customKeywords.filter { it.isNotBlank() }
        }
        for (w in pool) {
            val clean = w.trim().replace(Regex("\\s+"), " ")
            if (clean.isNotEmpty()) raw.add(clean)
        }
        return raw.distinctBy { it.lowercase() }
    }

    private fun buildActiveSpeechEntries(cur: HearGateUiState, snap: EffectiveContextSnapshot): List<WordPoolEntry> {
        val poolByKey = cur.wordPool.associateBy { it.word.trim().lowercase() }
        val enabledGlobalWords = collectEnabledGlobalWords(cur)
        val enabledContextWords = snap.phrases
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        val effectiveWords = (enabledGlobalWords + enabledContextWords)
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }

        return effectiveWords.map { clean ->
            val calibrated = poolByKey[clean.lowercase()]
            WordPoolEntry(
                word = clean,
                isEnabled = true,
                phoneticVariants = calibrated?.phoneticVariants.orEmpty(),
                takesRecorded = calibrated?.takesRecorded ?: 0
            )
        }
    }

    private fun collectEnabledGlobalSounds(cur: HearGateUiState): Set<String> {
        val out = linkedSetOf<String>()
        if (cur.sirenEnabled) out.add("siren")
        if (cur.doorbellEnabled) out.add("doorbell")
        if (cur.hornEnabled) out.add("horn")
        if (cur.alarmEnabled) out.add("alarm")
        if (cur.babyBarkEnabled) out.add("baby_cry")
        return out
    }

    private fun collectEnabledContextSounds(snap: EffectiveContextSnapshot): Set<String> {
        val out = linkedSetOf<String>()
        if (snap.extraSiren) out.add("siren")
        if (snap.extraDoorbell) out.add("doorbell")
        if (snap.extraHorn) out.add("horn")
        if (snap.extraTrainHorn) out.add("train_horn")
        if (snap.extraAlarm) out.add("alarm")
        if (snap.extraBabyCry) out.add("baby_cry")
        return out
    }

    private fun syncEffectiveSnapshot(
        cur: HearGateUiState,
        logChange: Boolean = false,
        logStart: Boolean = false,
        reloadWords: Boolean = true
    ) {
        val singleActive = cur.activeContextPreset?.takeIf { !it.isComingSoon }
        val effective = setOfNotNull(singleActive) + cur.scheduledActivePresets.filterNot { it.isComingSoon }
        val snap = EffectiveContextSnapshot.from(effective, cur.disabledContextItems, cur.contextConfigs, cur.userName)
        val enabledGlobalWords = collectEnabledGlobalWords(cur)
        val enabledContextWords = snap.phrases
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        val mergedEntries = buildActiveSpeechEntries(cur, snap)
        val effectiveWords = mergedEntries.map { it.word }
        val enabledGlobalSounds = collectEnabledGlobalSounds(cur)
        val enabledContextSounds = collectEnabledContextSounds(snap)
        val effectiveSounds = enabledGlobalSounds union enabledContextSounds
        activeSpeechWordsSnapshot = mergedEntries
        activeSoundsSnapshot = effectiveSounds
        activeContextSnapshotRef.set(snap)
        activeContextPresetRef.set(singleActive ?: effective.firstOrNull())

        if (logStart || logChange) {
            val activeMode = singleActive?.presetKey ?: "name_only"
            android.util.Log.i(
                "HG_WORDS_ACTIVE",
                "mode=$activeMode global=$enabledGlobalWords context=$enabledContextWords merged=$effectiveWords"
            )
            android.util.Log.i(
                "HG_SOUNDS_ACTIVE",
                "mode=$activeMode global=$enabledGlobalSounds context=$enabledContextSounds merged=$effectiveSounds"
            )
        }
        if (logChange) {
            if (com.heargate.app.BuildConfig.DEBUG) {
                android.util.Log.d(
                    "HearGateLive",
                    "CONTEXT_PRESET=${singleActive?.label ?: "NAME_ONLY"} effective=${effective.map { it.label }} words=$effectiveWords sounds=$effectiveSounds reload=false"
                )
            }
            val ctx = appContext
            if (reloadWords && ctx != null && cur.isEnabled) {
                reloadServiceKeywords(ctx)
            }
        }
    }

    fun setUserName(context: Context, name: String) {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        update { cur -> cur.copy(userName = clean) }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun clearUserName(context: Context) {
        update { cur -> cur.copy(userName = "") }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun validateContextWord(preset: ContextModePreset, rawText: String, excludeWordId: String? = null): String? {
        val trimmed = rawText.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty()) return "Enter a word or phrase"
        if (!trimmed.any { it.isLetterOrDigit() }) return "Enter letters or numbers"
        val cfg = _state.value.configFor(preset)
        val duplicate = cfg.words.any { w ->
            w.id != excludeWordId && w.text.trim().equals(trimmed, ignoreCase = true)
        }
        if (duplicate) return "\"$trimmed\" is already in ${preset.label}"
        return null
    }

    fun addWordToContext(context: Context, preset: ContextModePreset, rawText: String): String? {
        if (preset.isComingSoon) return "Unavailable"
        validateContextWord(preset, rawText)?.let { return it }
        val clean = rawText.trim().replace(Regex("\\s+"), " ")
        val ctx = context.applicationContext
        update { cur ->
            val cfg = cur.configFor(preset)
            val updatedCfg = cfg.copy(words = cfg.words + ContextWordItem(text = clean, enabled = true))
            val updatedMap = cur.contextConfigs + (preset.presetKey to updatedCfg)
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
        return null
    }

    fun editWordInContext(context: Context, preset: ContextModePreset, wordId: String, rawText: String): String? {
        if (preset.isComingSoon) return "Unavailable"
        validateContextWord(preset, rawText, excludeWordId = wordId)?.let { return it }
        val clean = rawText.trim().replace(Regex("\\s+"), " ")
        val ctx = context.applicationContext
        update { cur ->
            val cfg = cur.configFor(preset)
            val updatedCfg = cfg.copy(
                words = cfg.words.map { w -> if (w.id == wordId) w.copy(text = clean) else w }
            )
            val updatedMap = cur.contextConfigs + (preset.presetKey to updatedCfg)
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
        return null
    }

    fun removeWordFromContext(context: Context, preset: ContextModePreset, wordId: String) {
        if (preset.isComingSoon) return
        val ctx = context.applicationContext
        update { cur ->
            val cfg = cur.configFor(preset)
            val updatedCfg = cfg.copy(words = cfg.words.filterNot { it.id == wordId })
            val updatedMap = cur.contextConfigs + (preset.presetKey to updatedCfg)
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun toggleWordInContext(context: Context, preset: ContextModePreset, wordId: String, enabled: Boolean) {
        if (preset.isComingSoon) return
        val ctx = context.applicationContext
        update { cur ->
            val cfg = cur.configFor(preset)
            val updatedCfg = cfg.copy(
                words = cfg.words.map { w -> if (w.id == wordId) w.copy(enabled = enabled) else w }
            )
            val updatedMap = cur.contextConfigs + (preset.presetKey to updatedCfg)
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun toggleSoundInContext(context: Context, preset: ContextModePreset, soundKey: String, enabled: Boolean) {
        if (preset.isComingSoon) return
        val ctx = context.applicationContext
        update { cur ->
            val cfg = cur.configFor(preset)
            val nextDisabled = if (enabled) cfg.disabledSounds - soundKey else cfg.disabledSounds + soundKey
            val updatedCfg = cfg.copy(disabledSounds = nextDisabled)
            val updatedMap = cur.contextConfigs + (preset.presetKey to updatedCfg)
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun setIncludeMyNameInContext(context: Context, preset: ContextModePreset, include: Boolean) {
        if (preset.isComingSoon) return
        val ctx = context.applicationContext
        update { cur ->
            val cfg = cur.configFor(preset)
            val updatedCfg = cfg.copy(includeMyName = include)
            val updatedMap = cur.contextConfigs + (preset.presetKey to updatedCfg)
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun resetContextDefaults(context: Context, preset: ContextModePreset) {
        if (preset.isComingSoon) return
        val ctx = context.applicationContext
        update { cur ->
            val updatedMap = cur.contextConfigs + (preset.presetKey to defaultContextConfigFor(preset))
            saveContextConfigsToPrefs(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), updatedMap)
            cur.copy(contextConfigs = updatedMap)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    /** Toggles an individual pretrained sound/word inside an Active Context in RAM without reloading Parakeet. */
    fun toggleContextTriggerItem(preset: ContextModePreset, itemId: String, enabled: Boolean) {
        val ctx = appContext ?: return
        val item = preset.itemsForPreset().firstOrNull { it.id == itemId } ?: return
        if (item.kind == ContextTriggerKind.SOUND && item.soundKey != null) {
            toggleSoundInContext(ctx, preset, item.soundKey, enabled)
        } else if (item.kind == ContextTriggerKind.WORD) {
            val targetCfg = _state.value.configFor(preset)
            val matchWord = targetCfg.words.firstOrNull { it.text.equals(item.phrase ?: item.label, ignoreCase = true) }
            if (matchWord != null) {
                toggleWordInContext(ctx, preset, matchWord.id, enabled)
            }
        }
    }

    /** Single-select toggle for Active Context Modes (tap again to clear back to Name-Only; ZERO recognizer reload). */
    fun selectContextPreset(preset: ContextModePreset?) {
        if (preset != null && preset.isComingSoon) return
        val current = _state.value.activeContextPreset
        val next = if (preset == null || preset == current) null else preset
        update { cur ->
            cur.copy(
                activeContextPreset = next,
                activeContextPresets = setOfNotNull(next)
            )
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun toggleContextPreset(preset: ContextModePreset) {
        selectContextPreset(preset)
    }

    fun clearAllManualContextPresets() {
        selectContextPreset(null)
    }

    fun markMixVerified(context: Context, packageName: String) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        val ctx = context.applicationContext
        val updated = (_state.value.mixVerifiedPackages + clean).toSet()
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_MIX_VERIFIED_SET, updated.toSet())
            .apply()
        _state.update { it.copy(mixVerifiedPackages = updated) }
    }

    fun addProtectedApp(context: Context, packageName: String) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        val ctx = context.applicationContext
        val updated = (_state.value.protectedAppPackages + clean).distinct()
        saveProtectedAppsToPrefs(ctx, updated)
        _state.update { it.copy(protectedAppPackages = updated) }
    }

    fun removeProtectedApp(context: Context, packageName: String) {
        val ctx = context.applicationContext
        val updated = _state.value.protectedAppPackages.filterNot { it == packageName }
        saveProtectedAppsToPrefs(ctx, updated)
        val verifiedUpdated = _state.value.mixVerifiedPackages - packageName
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_MIX_VERIFIED_SET, verifiedUpdated.toSet())
            .apply()
        _state.update {
            it.copy(
                protectedAppPackages = updated,
                mixVerifiedPackages = verifiedUpdated
            )
        }
    }

    private fun saveProtectedAppsToPrefs(ctx: Context, packages: List<String>) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putStringSet(KEY_PROTECTED_APPS_SET, packages.toSet())
            .putString(KEY_PROTECTED_APPS_ORDER, JSONArray(packages).toString())
            .apply()
    }

    private fun loadProtectedAppsFromPrefs(prefs: android.content.SharedPreferences): List<String> {
        if (!prefs.contains(KEY_PROTECTED_APPS_SET)) {
            prefs.edit()
                .putStringSet(KEY_PROTECTED_APPS_SET, DefaultProtectedApps.list.toSet())
                .putString(KEY_PROTECTED_APPS_ORDER, JSONArray(DefaultProtectedApps.list).toString())
                .apply()
            return DefaultProtectedApps.list
        }
        val savedSet = prefs.getStringSet(KEY_PROTECTED_APPS_SET, emptySet()).orEmpty()
        val orderRaw = prefs.getString(KEY_PROTECTED_APPS_ORDER, null)
        val ordered = mutableListOf<String>()
        if (orderRaw != null) {
            runCatching {
                val arr = JSONArray(orderRaw)
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (pkg in savedSet && pkg !in ordered) ordered.add(pkg)
                }
            }
        }
        DefaultProtectedApps.list.forEach { defPkg ->
            if (defPkg in savedSet && defPkg !in ordered) ordered.add(defPkg)
        }
        savedSet.sorted().forEach { pkg ->
            if (pkg !in ordered) ordered.add(pkg)
        }
        return ordered
    }

    fun addContextSchedule(preset: ContextModePreset, startMinutes: Int, endMinutes: Int) {
        val entry = ContextScheduleEntry(
            id = java.util.UUID.randomUUID().toString(),
            preset = preset,
            startMinutes = startMinutes.coerceIn(0, 1439),
            endMinutes = endMinutes.coerceIn(0, 1439),
            isEnabled = true
        )
        update { cur ->
            cur.copy(contextSchedules = cur.contextSchedules + entry)
        }
        evaluateContextSchedules()
    }

    fun toggleContextSchedule(id: String, enabled: Boolean) {
        update { cur ->
            cur.copy(
                contextSchedules = cur.contextSchedules.map { s ->
                    if (s.id == id) s.copy(isEnabled = enabled) else s
                }
            )
        }
        evaluateContextSchedules()
    }

    fun removeContextSchedule(id: String) {
        update { cur ->
            cur.copy(contextSchedules = cur.contextSchedules.filterNot { it.id == id })
        }
        evaluateContextSchedules()
    }

    /** Evaluates time-based Context Schedules without alarms, wakeups, or recognizer reloads. */
    fun evaluateContextSchedules(minuteOfDay: Int = currentMinuteOfDay()) {
        val cur = _state.value
        val activeFromSchedule = cur.contextSchedules
            .filter { it.isActiveAt(minuteOfDay) }
            .map { it.preset }
            .toSet()
        if (activeFromSchedule != cur.scheduledActivePresets) {
            _state.update { s ->
                val eff = s.activeContextPresets + activeFromSchedule
                s.copy(
                    scheduledActivePresets = activeFromSchedule,
                    activeContextPreset = eff.firstOrNull()
                )
            }
            syncEffectiveSnapshot(_state.value, logChange = true)
        }
    }
    private const val PREFS_NAME = "heargate_prefs"
    private const val KEY_STATE_JSON = "persistent_state_v1"
    private const val KEY_DYNAMIC_POOL_MIGRATED = "dynamic_pool_cleared_v1"
    private const val KEY_KWS_TUNING_MIGRATED = "kws_tuning_migrated_v3"
    private const val KEY_HALLUCINATED_ALIAS_PURGE_MIGRATED = "hallucinated_aliases_purged_v1"
    private const val KEY_CLEAN_BPE_ISOLATION_MIGRATED = "clean_bpe_isolation_v1"
    private const val KEY_GENTLE_MIX_MIGRATED = "gentle_mix_default_v1"
    private const val KEY_CLEAN_DEMO_ALIASES_MIGRATED = "clean_demo_aliases_v1"
    private const val KEY_PROTECTED_APPS_SET = "protected_apps_packages_v1"
    private const val KEY_PROTECTED_APPS_ORDER = "protected_apps_order_v1"
    private const val KEY_MIX_VERIFIED_SET = "mix_verified_apps_v1"
    private const val KEY_CONTEXT_WORDS_V2 = "context_words_v2"
    private const val KEY_SCHEMA_VERSION = "prefs_schema_version"
    private const val KEY_SMART_POCKET_MODE_ENABLED = "smart_pocket_mode_enabled"
    private const val KEY_HEADPHONE_AUTO_SLEEP_ENABLED = "headphone_auto_sleep_enabled"
    private const val CURRENT_SCHEMA_VERSION = 2

    // SHA-256 digests of legacy test tokens scrubbed in schema v2 migration (zero literal tokens stored in source)
    private val LEGACY_TEST_TOKEN_SHA256 = setOf(
        "faa532129a314f1cf502af78c57f40c34a17092ea38b3d873359cf909cfc542a",
        "d615d8ba43b02a16f9d5f4b40421f48ea2a7b5a5b4bddb9a626e137d4dfe5527",
        "8017d27151912033277faad0effc8662e0686b3602989ca7c382e77d0f7a8095",
        "552e5d18a64970768f9962eecd171ede9d923c1b282047a633287bdc2d07012c",
        "8a4faf06aa44973bf837fa68f1155e2096660d0f97b2c699840f56b38bf3b244",
        "fe12c14ed62fb8c300785f76df1bc85e862eb1a690845373a46e683f9e090504",
        "e6513283ca0a1bfc813892a36f299a08b794e4da4e088dba7243753a1d683d64"
    )

    private fun isLegacyTestToken(value: String): Boolean {
        val norm = value.trim().lowercase().replace(Regex("\\s+"), " ")
        if (norm.isEmpty()) return false
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(norm.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return digest in LEGACY_TEST_TOKEN_SHA256
    }

    private fun loadContextConfigsFromPrefs(prefs: android.content.SharedPreferences): Map<String, ContextConfigState> {
        val defaults = defaultContextConfigs().toMutableMap()
        val raw = prefs.getString(KEY_CONTEXT_WORDS_V2, null)
        if (raw.isNullOrBlank()) {
            saveContextConfigsToPrefs(prefs, defaults)
            return defaults
        }
        runCatching {
            val root = JSONObject(raw)
            for (preset in ContextModePreset.activePresets) {
                val pObj = root.optJSONObject(preset.presetKey) ?: continue
                val defCfg = defaults[preset.presetKey] ?: defaultContextConfigFor(preset)
                val wordsArr = pObj.optJSONArray("words")
                val parsedWords = if (wordsArr != null) {
                    val list = mutableListOf<ContextWordItem>()
                    val seen = mutableSetOf<String>()
                    for (i in 0 until wordsArr.length()) {
                        val wObj = wordsArr.optJSONObject(i) ?: continue
                        val txt = wObj.optString("text").trim().replace(Regex("\\s+"), " ")
                        if (txt.isEmpty() || !seen.add(txt.lowercase())) continue
                        list.add(
                            ContextWordItem(
                                id = wObj.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                                text = txt,
                                enabled = wObj.optBoolean("enabled", true)
                            )
                        )
                    }
                    list
                } else {
                    defCfg.words
                }
                val disArr = pObj.optJSONArray("disabledSounds")
                val disSet = if (disArr != null) {
                    (0 until disArr.length()).mapNotNull { disArr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
                } else {
                    defCfg.disabledSounds
                }
                defaults[preset.presetKey] = ContextConfigState(
                    presetKey = preset.presetKey,
                    words = parsedWords,
                    disabledSounds = disSet,
                    includeMyName = pObj.optBoolean("includeMyName", defCfg.includeMyName)
                )
            }
        }
        return defaults
    }

    private fun saveContextConfigsToPrefs(
        prefs: android.content.SharedPreferences,
        configs: Map<String, ContextConfigState>
    ) {
        runCatching {
            val root = JSONObject()
            for (preset in ContextModePreset.activePresets) {
                val cfg = configs[preset.presetKey] ?: defaultContextConfigFor(preset)
                val wordsArr = JSONArray()
                cfg.words.forEach { w ->
                    wordsArr.put(
                        JSONObject().apply {
                            put("id", w.id)
                            put("text", w.text)
                            put("enabled", w.enabled)
                        }
                    )
                }
                val disArr = JSONArray(cfg.disabledSounds.sorted())
                root.put(
                    preset.presetKey,
                    JSONObject().apply {
                        put("words", wordsArr)
                        put("disabledSounds", disArr)
                        put("includeMyName", cfg.includeMyName)
                    }
                )
            }
            prefs.edit().putString(KEY_CONTEXT_WORDS_V2, root.toString()).apply()
        }
    }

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

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val initialPocketModeEnabled = prefs.getBoolean(KEY_SMART_POCKET_MODE_ENABLED, true)
        val initialHeadphoneAutoSleepEnabled = prefs.getBoolean(KEY_HEADPHONE_AUTO_SLEEP_ENABLED, false)
        val initialProtectedApps = loadProtectedAppsFromPrefs(prefs)
        val initialMixVerified = prefs.getStringSet(KEY_MIX_VERIFIED_SET, emptySet()).orEmpty().toSet()
        val initialContextConfigs = loadContextConfigsFromPrefs(prefs)
        _state.update {
            it.copy(
                smartPocketModeEnabled = initialPocketModeEnabled,
                headphoneAutoSleepEnabled = initialHeadphoneAutoSleepEnabled,
                protectedAppPackages = initialProtectedApps,
                mixVerifiedPackages = initialMixVerified,
                contextConfigs = initialContextConfigs
            )
        }
        syncEffectiveSnapshot(_state.value, logChange = false)
        val rawJson = prefs.getString(KEY_STATE_JSON, null)
        if (rawJson == null) {
            if (prefs.getInt(KEY_SCHEMA_VERSION, 1) < CURRENT_SCHEMA_VERSION) {
                prefs.edit().putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).apply()
            }
            return
        }

        runCatching {
            val obj = JSONObject(rawJson)
            val kwArr = obj.optJSONArray("customKeywords")
            val keywords = if (kwArr != null) {
                (0 until kwArr.length()).mapNotNull { kwArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } else {
                emptyList()
            }
            val aliasArr = obj.optJSONArray("learnedPhoneticAliases")
            val aliases = if (aliasArr != null) {
                (0 until aliasArr.length()).mapNotNull { aliasArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } else {
                emptyList()
            }
            val poolArr = obj.optJSONArray("wordPool")
            var restoredPool: List<WordPoolEntry> = if (poolArr != null) {
                val parsed = mutableListOf<WordPoolEntry>()
                for (i in 0 until poolArr.length()) {
                    val item = poolArr.optJSONObject(i) ?: continue
                    val w = item.optString("word").trim().replace(Regex("\\s+"), " ")
                    if (w.isEmpty()) continue
                    val vArr = item.optJSONArray("phoneticVariants")
                    val variants = if (vArr != null) {
                        (0 until vArr.length()).mapNotNull { vArr.optString(it).takeIf { s -> s.isNotBlank() } }
                    } else emptyList()
                    parsed.add(
                        WordPoolEntry(
                            word = w,
                            isEnabled = item.optBoolean("isEnabled", true),
                            isStarter = false,
                            phoneticVariants = variants,
                            takesRecorded = item.optInt("takesRecorded", 0)
                        )
                    )
                }
                parsed
            } else {
                buildInitialPoolFromLegacy(keywords, aliases)
            }

            var didMigratePool = false
            // One-time cleanup: clear any legacy pre-populated default words from prior versions
            val alreadyClearedDefaults = prefs.getBoolean(KEY_DYNAMIC_POOL_MIGRATED, false)
            if (!alreadyClearedDefaults) {
                restoredPool = restoredPool.filterNot {
                    it.word.lowercase() in DefaultWordPool.legacyDefaults && it.takesRecorded == 0 && it.phoneticVariants.isEmpty()
                }
                prefs.edit().putBoolean(KEY_DYNAMIC_POOL_MIGRATED, true).apply()
                didMigratePool = true
            }

            // One-time cleanup: purge previously saved hallucinated aliases (e.g. from quiet pre-normalization "hey Niranjan" calibration)
            val alreadyPurgedHallucinations = prefs.getBoolean(KEY_HALLUCINATED_ALIAS_PURGE_MIGRATED, false)
            if (!alreadyPurgedHallucinations) {
                restoredPool = restoredPool.map { entry ->
                    val normWord = entry.word.trim().lowercase()
                    val targetWords = normWord.replace(Regex("[^a-z0-9\\s]"), " ")
                        .trim()
                        .split(Regex("\\s+"))
                        .count { it.isNotEmpty() }
                        .coerceAtLeast(1)
                    if (normWord == "hey niranjan" || normWord == "niranjan") {
                        entry.copy(phoneticVariants = emptyList(), takesRecorded = 0)
                    } else {
                        val validVariants = entry.phoneticVariants.filter { alias ->
                            val wc = alias.lowercase()
                                .replace(Regex("[^a-z0-9\\s]"), " ")
                                .trim()
                                .split(Regex("\\s+"))
                                .count { it.isNotEmpty() }
                            wc in 1..(targetWords + 2)
                        }
                        if (validVariants.size != entry.phoneticVariants.size) {
                            entry.copy(
                                phoneticVariants = validVariants,
                                takesRecorded = if (validVariants.isEmpty()) 0 else entry.takesRecorded
                            )
                        } else {
                            entry
                        }
                    }
                }
                prefs.edit().putBoolean(KEY_HALLUCINATED_ALIAS_PURGE_MIGRATED, true).apply()
                didMigratePool = true
            }

            // Phase A one-time cleanup: normalize whitespace/dedup and clear stale aliases on isolation targets
            val alreadyCleanedIsolation = prefs.getBoolean(KEY_CLEAN_BPE_ISOLATION_MIGRATED, false)
            if (!alreadyCleanedIsolation) {
                val deduped = linkedMapOf<String, WordPoolEntry>()
                for (entry in restoredPool) {
                    val normWord = entry.word.trim().replace(Regex("\\s+"), " ")
                    if (normWord.isEmpty()) continue
                    val key = normWord.lowercase()
                    val isIsolationTarget = key == "hey see me" || key == "hey niranjan" || key == "niranjan"
                    val cleanedEntry = if (isIsolationTarget) {
                        entry.copy(word = normWord, phoneticVariants = emptyList(), takesRecorded = 0)
                    } else {
                        entry.copy(word = normWord)
                    }
                    val existing = deduped[key]
                    if (existing == null) {
                        deduped[key] = cleanedEntry
                    } else {
                        deduped[key] = existing.copy(
                            isEnabled = existing.isEnabled || cleanedEntry.isEnabled,
                            phoneticVariants = if (isIsolationTarget) {
                                emptyList()
                            } else {
                                (existing.phoneticVariants + cleanedEntry.phoneticVariants).distinct()
                            },
                            takesRecorded = if (isIsolationTarget) {
                                0
                            } else {
                                maxOf(existing.takesRecorded, cleanedEntry.takesRecorded)
                            }
                        )
                    }
                }
                restoredPool = deduped.values.toList()
                prefs.edit().putBoolean(KEY_CLEAN_BPE_ISOLATION_MIGRATED, true).apply()
                didMigratePool = true
            }

            val syncedKeywords = restoredPool.filter { it.isEnabled }.map { it.word }
            val syncedAliases = restoredPool.filter { it.isEnabled }.flatMap { it.phoneticVariants }.distinct()
            val enabledAppsArr = obj.optJSONArray("enabledAppPackages")
            val enabledPkgSet = if (enabledAppsArr != null) {
                (0 until enabledAppsArr.length()).map { enabledAppsArr.optString(it) }.toSet()
            } else null

            val defaults = _state.value
            var savedKwsThr = obj.optDouble("kwsThreshold", defaults.kwsThreshold.toDouble()).toFloat()
            var savedKwsBoost = obj.optDouble("kwsBoost", defaults.kwsBoost.toDouble()).toFloat()
            var savedFalseCount = obj.optInt("falseTriggerCount", defaults.falseTriggerCount)
            var didMigrateTuning = didMigratePool
            if (!prefs.getBoolean(KEY_KWS_TUNING_MIGRATED, false)) {
                savedKwsThr = 0.18f
                savedKwsBoost = 1.6f
                savedFalseCount = 0
                prefs.edit().putBoolean(KEY_KWS_TUNING_MIGRATED, true).apply()
                didMigrateTuning = true
            }

            var savedMixWithoutPausing = obj.optBoolean("mixWithoutPausing", defaults.mixWithoutPausing)
            if (!prefs.getBoolean(KEY_GENTLE_MIX_MIGRATED, false)) {
                savedMixWithoutPausing = true
                prefs.edit().putBoolean(KEY_GENTLE_MIX_MIGRATED, true).apply()
                didMigrateTuning = true
            }

            // One-time cleanup of noisy aliases ("everybody", "pratos", "hey patos", "patos") that crowd beam search
            var finalPool = restoredPool
            var finalAliases = syncedAliases
            if (!prefs.getBoolean(KEY_CLEAN_DEMO_ALIASES_MIGRATED, false)) {
                val blockedAliases = setOf("everybody", "pratos", "hey patos", "patos")
                finalPool = restoredPool.map { entry ->
                    val cleaned = entry.phoneticVariants.filter { v ->
                        v.trim().lowercase() !in blockedAliases
                    }
                    entry.copy(phoneticVariants = cleaned)
                }
                finalAliases = syncedAliases.filter { a ->
                    a.trim().lowercase() !in blockedAliases
                }
                prefs.edit().putBoolean(KEY_CLEAN_DEMO_ALIASES_MIGRATED, true).apply()
                didMigrateTuning = true
            }

            // One-time schema v2 migration: strip legacy test tokens from saved prefs WITHOUT clearing user settings
            if (prefs.getInt(KEY_SCHEMA_VERSION, 1) < CURRENT_SCHEMA_VERSION) {
                finalPool = finalPool.filterNot { isLegacyTestToken(it.word) }.map { entry ->
                    entry.copy(phoneticVariants = entry.phoneticVariants.filterNot { isLegacyTestToken(it) })
                }
                finalAliases = finalAliases.filterNot { isLegacyTestToken(it) }
                prefs.edit().putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).apply()
                didMigrateTuning = true
            }
            val cleanedKeywordsAfterV2 = finalPool.filter { it.isEnabled }.map { it.word }
            val restoredUserName = obj.optString("userName", "").trim().replace(Regex("\\s+"), " ")
                .let { if (isLegacyTestToken(it)) "" else it }

            val restoredActivePresets = obj.optJSONArray("activeContextPresets")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx ->
                    val name = arr.optString(idx)
                    ContextModePreset.values().firstOrNull { it.name == name && !it.isComingSoon }
                }.take(1).toSet()
            } ?: emptySet()

            val restoredDisabledContextItems = obj.optJSONArray("disabledContextItems")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optString(idx).takeIf { it.isNotBlank() }
                }.toSet()
            } ?: emptySet()

            val restoredSchedules = obj.optJSONArray("contextSchedules")?.let { arr ->
                val list = mutableListOf<ContextScheduleEntry>()
                for (i in 0 until arr.length()) {
                    val sObj = arr.optJSONObject(i) ?: continue
                    val presetName = sObj.optString("preset")
                    val preset = ContextModePreset.values().firstOrNull { it.name == presetName } ?: continue
                    val id = sObj.optString("id").ifBlank { java.util.UUID.randomUUID().toString() }
                    list.add(
                        ContextScheduleEntry(
                            id = id,
                            preset = preset,
                            startMinutes = sObj.optInt("startMinutes", 540).coerceIn(0, 1439),
                            endMinutes = sObj.optInt("endMinutes", 1080).coerceIn(0, 1439),
                            isEnabled = sObj.optBoolean("isEnabled", true)
                        )
                    )
                }
                list
            } ?: emptyList()

            val initialScheduled = restoredSchedules
                .filter { it.isActiveAt(currentMinuteOfDay()) }
                .map { it.preset }
                .toSet()

            _state.update { cur ->
                val updatedApps = if (enabledPkgSet != null) {
                    cur.allowedApps.map { app -> app.copy(isEnabled = app.packageName in enabledPkgSet) }
                } else {
                    cur.allowedApps
                }
                val finalCalib = obj.optInt("calibrationSamplesRecorded", cur.calibrationSamplesRecorded)
                val statusMsg = when {
                    cleanedKeywordsAfterV2.isNotEmpty() && finalAliases.isNotEmpty() ->
                        "Restored ${cleanedKeywordsAfterV2.size} active word(s) (${finalAliases.size} saved voice alias(es))."
                    cleanedKeywordsAfterV2.isNotEmpty() ->
                        "Restored ${cleanedKeywordsAfterV2.size} active word(s) in Word Pool."
                    else -> "Add any word or name above to build your dynamic Word Pool."
                }
                cur.copy(
                    demoAlwaysListen = obj.optBoolean("demoAlwaysListen", cur.demoAlwaysListen),
                    onlyDuringSelectedApps = obj.optBoolean("onlyDuringSelectedApps", cur.onlyDuringSelectedApps),
                    allowedApps = updatedApps,
                    mixWithoutPausing = savedMixWithoutPausing,
                    clutchModeEnabled = obj.optBoolean("clutchModeEnabled", cur.clutchModeEnabled),
                    customKeywords = cleanedKeywordsAfterV2,
                    wordPool = finalPool,
                    phoneticAlias = obj.optString("phoneticAlias", cur.phoneticAlias),
                    learnedPhoneticAliases = finalAliases,
                    userName = restoredUserName,
                    kwsThreshold = savedKwsThr,
                    kwsBoost = savedKwsBoost,
                    sirenEnabled = obj.optBoolean("sirenEnabled", cur.sirenEnabled),
                    doorbellEnabled = obj.optBoolean("doorbellEnabled", cur.doorbellEnabled),
                    hornEnabled = obj.optBoolean("hornEnabled", cur.hornEnabled),
                    alarmEnabled = obj.optBoolean("alarmEnabled", cur.alarmEnabled),
                    babyBarkEnabled = obj.optBoolean("babyBarkEnabled", cur.babyBarkEnabled),
                    activeContextPresets = restoredActivePresets,
                    scheduledActivePresets = initialScheduled,
                    activeContextPreset = (restoredActivePresets + initialScheduled).firstOrNull(),
                    contextSchedules = restoredSchedules,
                    disabledContextItems = restoredDisabledContextItems,
                    calibrationSamplesRecorded = finalCalib,
                    acousticTemplateCount = 0,
                    falseTriggerCount = savedFalseCount,
                    trainingStatusMessage = statusMsg
                )
            }
            syncEffectiveSnapshot(_state.value, logChange = false, logStart = true)
            if (didMigrateTuning) {
                persist(_state.value)
            }
        }
    }

    fun dismissLastTrigger() {
        update { s ->
            s.copy(
                lastTriggerType = null,
                lastTriggerDetail = "",
                lastTriggerTimeMs = 0L
            )
        }
    }

    /**
     * Records user feedback when tapping "Not My Name" and reloads active keywords.
     */
    fun reportFalseNameTrigger(context: Context) {
        val appCtx = context.applicationContext
        update { s ->
            s.copy(
                falseTriggerCount = s.falseTriggerCount + 1,
                kwsThreshold = (s.kwsThreshold + 0.03f).coerceIn(0.18f, 0.32f),
                kwsBoost = (s.kwsBoost - 0.1f).coerceIn(1.2f, 1.6f),
                lastTriggerType = null,
                lastTriggerDetail = ""
            )
        }
        if (state.value.isEnabled) {
            reloadServiceKeywords(appCtx)
        }
    }

    private fun buildInitialPoolFromLegacy(
        legacyKeywords: List<String>,
        legacyAliases: List<String>
    ): List<WordPoolEntry> {
        val entries = mutableListOf<WordPoolEntry>()
        val seen = mutableSetOf<String>()
        legacyKeywords.forEachIndexed { idx, kw ->
            val trimmed = kw.trim()
            if (trimmed.isNotEmpty() && seen.add(trimmed.lowercase())) {
                entries.add(
                    WordPoolEntry(
                        word = trimmed,
                        isEnabled = true,
                        isStarter = false,
                        phoneticVariants = if (idx == 0) legacyAliases else emptyList()
                    )
                )
            }
        }
        return entries
    }

    private fun applyPoolSync(cur: HearGateUiState, updatedPool: List<WordPoolEntry>): HearGateUiState {
        val enabledWords = updatedPool.filter { it.isEnabled }.map { it.word }
        val poolAliases = updatedPool.filter { it.isEnabled }.flatMap { it.phoneticVariants }.distinct()
        return cur.copy(
            wordPool = updatedPool,
            customKeywords = enabledWords,
            learnedPhoneticAliases = poolAliases
        )
    }

    fun toggleWordInPool(context: Context, word: String, enabled: Boolean) {
        update { s ->
            val updatedPool = s.wordPool.map { entry ->
                if (entry.word.equals(word, ignoreCase = true)) entry.copy(isEnabled = enabled)
                else entry
            }
            applyPoolSync(s, updatedPool)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun addOrUpdateWordInPool(
        context: Context,
        word: String,
        phoneticVariants: List<String>? = null,
        isEnabled: Boolean = true,
        takesRecorded: Int? = null
    ) {
        val clean = word.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return
        update { s ->
            val existingIdx = s.wordPool.indexOfFirst { it.word.equals(clean, ignoreCase = true) }
            val updatedPool = if (existingIdx >= 0) {
                s.wordPool.mapIndexed { idx, entry ->
                    if (idx == existingIdx) {
                        val mergedVariants = if (phoneticVariants != null) {
                            phoneticVariants.distinct()
                        } else {
                            entry.phoneticVariants
                        }
                        entry.copy(
                            isEnabled = isEnabled,
                            phoneticVariants = mergedVariants,
                            takesRecorded = takesRecorded?.let { maxOf(entry.takesRecorded, it) } ?: entry.takesRecorded
                        )
                    } else entry
                }
            } else {
                val newEntry = WordPoolEntry(
                    word = clean,
                    isEnabled = isEnabled,
                    isStarter = false,
                    phoneticVariants = phoneticVariants?.distinct().orEmpty(),
                    takesRecorded = takesRecorded ?: 0
                )
                listOf(newEntry) + s.wordPool
            }
            applyPoolSync(s, updatedPool)
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun removeWordFromPool(context: Context, word: String) {
        update { s ->
            val updatedPool = s.wordPool.filterNot { it.word.equals(word, ignoreCase = true) }
            applyPoolSync(s, updatedPool).copy(
                acousticTemplateCount = 0,
                calibrationSession = if (s.calibrationSession.targetWord.equals(word, ignoreCase = true)) {
                    CalibrationSessionState()
                } else {
                    s.calibrationSession
                }
            )
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    fun clearAllWordsFromPool(context: Context) {
        update { s ->
            s.copy(
                wordPool = emptyList(),
                customKeywords = emptyList(),
                learnedPhoneticAliases = emptyList(),
                acousticTemplateCount = 0,
                calibrationSamplesRecorded = 0,
                calibrationSession = CalibrationSessionState(),
                trainingStatusMessage = "Word Pool cleared. Add any word or name above."
            )
        }
        syncEffectiveSnapshot(_state.value, logChange = true)
    }

    private fun reloadServiceKeywords(appCtx: Context) {
        runCatching {
            appCtx.startService(
                Intent(appCtx, HearGateForegroundService::class.java).apply {
                    action = HearGateForegroundService.ACTION_RELOAD_KEYWORDS
                }
            )
        }
    }

    fun setSmartPocketModeEnabled(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        appContext = ctx
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SMART_POCKET_MODE_ENABLED, enabled)
            .apply()
        _state.update { it.copy(smartPocketModeEnabled = enabled) }
        if (_state.value.isEnabled) {
            runCatching {
                ctx.startService(
                    Intent(ctx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_SYNC_POWER_SETTINGS
                    }
                )
            }
        }
    }

    fun setHeadphoneAutoSleepEnabled(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        appContext = ctx
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HEADPHONE_AUTO_SLEEP_ENABLED, enabled)
            .apply()
        _state.update { it.copy(headphoneAutoSleepEnabled = enabled) }
        if (_state.value.isEnabled) {
            runCatching {
                ctx.startService(
                    Intent(ctx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_SYNC_POWER_SETTINGS
                    }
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
        val soundTogglesChanged = prev.sirenEnabled != next.sirenEnabled ||
            prev.doorbellEnabled != next.doorbellEnabled ||
            prev.hornEnabled != next.hornEnabled ||
            prev.alarmEnabled != next.alarmEnabled ||
            prev.babyBarkEnabled != next.babyBarkEnabled
        if (soundTogglesChanged) {
            syncEffectiveSnapshot(next, logChange = true, reloadWords = false)
        }
    }

    private fun hasPersistentChanges(a: HearGateUiState, b: HearGateUiState): Boolean {
        return a.customKeywords != b.customKeywords ||
            a.wordPool != b.wordPool ||
            a.phoneticAlias != b.phoneticAlias ||
            a.learnedPhoneticAliases != b.learnedPhoneticAliases ||
            a.calibrationSamplesRecorded != b.calibrationSamplesRecorded ||
            a.acousticTemplateCount != b.acousticTemplateCount ||
            a.falseTriggerCount != b.falseTriggerCount ||
            a.kwsThreshold != b.kwsThreshold ||
            a.kwsBoost != b.kwsBoost ||
            a.sirenEnabled != b.sirenEnabled ||
            a.doorbellEnabled != b.doorbellEnabled ||
            a.hornEnabled != b.hornEnabled ||
            a.alarmEnabled != b.alarmEnabled ||
            a.babyBarkEnabled != b.babyBarkEnabled ||
            a.activeContextPresets != b.activeContextPresets ||
            a.contextSchedules != b.contextSchedules ||
            a.disabledContextItems != b.disabledContextItems ||
            a.userName != b.userName ||
            a.contextConfigs != b.contextConfigs ||
            a.mixWithoutPausing != b.mixWithoutPausing ||
            a.onlyDuringSelectedApps != b.onlyDuringSelectedApps ||
            a.demoAlwaysListen != b.demoAlwaysListen ||
            a.clutchModeEnabled != b.clutchModeEnabled ||
            a.allowedApps.map { it.packageName to it.isEnabled } != b.allowedApps.map { it.packageName to it.isEnabled }
    }

    private fun persist(state: HearGateUiState) {
        val ctx = appContext ?: return
        runCatching {
            val obj = JSONObject().apply {
                put("demoAlwaysListen", state.demoAlwaysListen)
                put("onlyDuringSelectedApps", state.onlyDuringSelectedApps)
                put("mixWithoutPausing", state.mixWithoutPausing)
                put("clutchModeEnabled", state.clutchModeEnabled)
                put("customKeywords", JSONArray(state.customKeywords))
                put(
                    "wordPool",
                    JSONArray().apply {
                        state.wordPool.forEach { entry ->
                            put(
                                JSONObject().apply {
                                    put("word", entry.word)
                                    put("isEnabled", entry.isEnabled)
                                    put("isStarter", entry.isStarter)
                                    put("phoneticVariants", JSONArray(entry.phoneticVariants))
                                    put("takesRecorded", entry.takesRecorded)
                                }
                            )
                        }
                    }
                )
                put("phoneticAlias", state.phoneticAlias)
                put("learnedPhoneticAliases", JSONArray(state.learnedPhoneticAliases))
                put("kwsThreshold", state.kwsThreshold.toDouble())
                put("kwsBoost", state.kwsBoost.toDouble())
                put("sirenEnabled", state.sirenEnabled)
                put("doorbellEnabled", state.doorbellEnabled)
                put("hornEnabled", state.hornEnabled)
                put("alarmEnabled", state.alarmEnabled)
                put("babyBarkEnabled", state.babyBarkEnabled)
                put("activeContextPresets", JSONArray(state.activeContextPresets.map { it.name }))
                put("disabledContextItems", JSONArray(state.disabledContextItems.sorted()))
                put("userName", state.userName)
                put(
                    "contextSchedules",
                    JSONArray().apply {
                        state.contextSchedules.forEach { sched ->
                            put(
                                JSONObject().apply {
                                    put("id", sched.id)
                                    put("preset", sched.preset.name)
                                    put("startMinutes", sched.startMinutes)
                                    put("endMinutes", sched.endMinutes)
                                    put("isEnabled", sched.isEnabled)
                                }
                            )
                        }
                    }
                )
                put("calibrationSamplesRecorded", state.calibrationSamplesRecorded)
                put("acousticTemplateCount", state.acousticTemplateCount)
                put("falseTriggerCount", state.falseTriggerCount)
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
