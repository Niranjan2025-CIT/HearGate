package com.heargate.app.ml

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.heargate.app.BuildConfig
import com.heargate.app.audio.FarFieldAudioFrontEnd
import com.heargate.app.audio.PcmRingBuffer
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.TriggerType
import com.heargate.app.model.WordPoolEntry
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.tensorflow.lite.task.audio.classifier.AudioClassifier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Hardened Single-Engine Voice + YAMNet Hazard Detection Pipeline (`feat/moonshine-verified-v3`):
 * - Audio Input: VOICE_RECOGNITION 16 kHz mono, USE_OS_NOISE_SUPPRESSOR = false.
 * - Branch 1 (Hazards): Raw, pre-HPF, pre-NS 16 kHz PCM -> dedicated LiteRT YAMNet worker.
 * - Branch 2 (Speech): 80 Hz 2nd-order Butterworth HPF (no software AGC) -> Silero VAD
 *   (threshold = 0.45f, minSilenceDuration = 0.40f, 1 thread).
 * - Wake & Buffer: On VAD wake, prepend 300 ms (4,800 samples) HPF pre-roll from PcmRingBuffer,
 *   cap utterance at 4.0 s (64,000 samples).
 * - ASR Engine: Moonshine-Tiny-EN (.ort, OfflineRecognizer, numThreads = 2, greedy_search) triggered on
 *   VAD speech-end AND once mid-utterance at 1.5 s (24,000 samples), with 400 ms (6,400 zeros) trailing pad.
 * - Zipformer KWS 3.3M and AcousticWordMatcher (MFCC-DTW) are disabled/bypassed at runtime.
 */
class DetectionPipeline(
    private val context: Context,
    private val onTrigger: (TriggerType, String, Float, Long) -> Unit,
    private val onLiveVadSample: (ShortArray, Int, Float) -> Unit = { _, _, _ -> },
    private val ringBuffer: PcmRingBuffer? = null
) {
    data class HardwareAudioStatus(
        val nsEnabled: Boolean = false,
        val aecEnabled: Boolean = false,
        val mediaPlaying: Boolean = false
    )

    data class MatchOutcome(
        val matched: Boolean,
        val targetName: String,
        val reason: String, // "exact" | "alias" | "phonetic" | "none"
        val score: Float
    )

    private class MoonshineJob(
        val samples: FloatArray,
        val prePeak: Float,
        val gain: Float,
        val snrRms: Float,
        val utteranceId: Long,
        val utteranceMs: Long,
        val startSampleIndex: Long
    )

    companion object {
        private const val TAG = "HearGateML"
        private const val LIVE_TAG = "HearGateLive"

        // A/B Switch: true = Parakeet TDT 110M INT8 (nemo_transducer), false = Fixed-DSP Moonshine-Tiny-EN
        const val USE_PARAKEET_110M = true

        // Locked Silero VAD & Offline ASR parameters
        const val VAD_THRESHOLD = 0.32f
        const val VAD_MIN_SILENCE_SEC = 0.60f
        const val VAD_MIN_SPEECH_SEC = 0.08f
        const val VAD_PREAMP_GAIN = 3.0f
        const val PRE_ROLL_SAMPLES = PcmRingBuffer.PRE_ROLL_450MS_SAMPLES // 7,200 samples (450 ms)
        const val MAX_UTTERANCE_SAMPLES = 56_000                          // 3.5 s cap (keeps decodeMs <= 400 ms)
        const val MID_UTTERANCE_DECODE_SAMPLES = 24_000                   // 1.5 s speech mid-decode
        const val TRAILING_SILENCE_PAD_SAMPLES = 6_400                    // 400 ms zero pad
        const val ASR_NUM_THREADS = 2
        const val ASR_DECODING_METHOD = "greedy_search"
        const val ASR_MBS_DECODING_METHOD = "modified_beam_search"
        const val ASR_MBS_MAX_ACTIVE_PATHS = 8
        const val ASR_HOTWORDS_SCORE = 2.0f
        const val ASR_NAME_BARE_SCORE = 2.50f
        const val ASR_ENGLISH_PHRASE_SCORE = 2.00f
        const val VOICE_TRIGGER_COOLDOWN_MS = 5_000L
        const val BABY_CRY_TRIGGER_COOLDOWN_MS = 3_000L
        const val BABY_CRY_THRESHOLD = 0.30f
        const val BABY_CRY_STRONG_SINGLE_HIT = 0.48f
        const val VAD_STUCK_HIGH_RESET_MS = 4_000L

        // Adaptive Frame-RMS SNR gate (un-amplified HPF) + Safe post-gate normalization
        const val SNR_MIN_ACTIVE_RMS = 0.010f
        const val SNR_MIN_RATIO = 1.5f
        const val ASR_MIN_SAFETY_PEAK = 1e-4f
        const val ASR_TARGET_PEAK = 0.60f
        const val ASR_TARGET_RMS = 0.10f
        const val ASR_MAX_GAIN = 10.0f
        const val ASR_RMS_MAX_GAIN = 18.0f
        const val ASR_SOFT_CLIP_KNEE = 0.78f
        const val ASR_SOFT_CLIP_LIMIT = 0.90f
        private const val NOISE_FLOOR_MIN = 0.002f
        private const val NOISE_FLOOR_MAX = 0.014f
        private const val NOISE_FLOOR_UPDATE_MAX_RMS = 0.025f
        private const val NOISE_FLOOR_ALPHA_UP = 0.015f
        private const val NOISE_FLOOR_ALPHA_DOWN = 0.06f
        private const val FRAME_RMS_SAMPLES = 512                         // 32 ms at 16 kHz
        private const val MIN_SPEECH_SAMPLES_FOR_FINAL = 3_200            // ~200 ms

        private const val YAMNET_WINDOW_SIZE = 15_600                     // ~0.975 s at 16 kHz
        private const val YAMNET_HOP_SIZE = 7_800                         // 50% overlap (~0.49 s)
        private const val PRE_ROLL_FALLBACK_CHUNKS = 15                   // >= 7,200 samples at 512/chunk

        private const val PARAKEET_ASSET_DIR = "parakeet_110m"
        private const val PARAKEET_MARKER_SALT = "parakeet-110m-int8-v1"
        private const val PARAKEET_HOTWORDS_FILE = "parakeet_hotwords.txt"
        private const val MOONSHINE_ASSET_DIR = "models/moonshine-tiny-en"
        private const val MOONSHINE_LOCAL_DIR = "moonshine_tiny_en"
        private const val MOONSHINE_MARKER_SALT = "moonshine-tiny-en-ort-v3"

        // Streaming Zipformer KWS 3.3M disabled to reclaim ~50+ MB RAM for Parakeet-110M-INT8-MBS
        const val ENABLE_ZIPFORMER_KWS = false
        const val KWS_FIXED_PREAMP_GAIN = 4.0f
        const val KWS_SCORE = 2.0f
        const val KWS_NAME_LONG_SCORE = 2.0f
        const val KWS_THRESHOLD = 0.15f
        const val KWS_NUM_THREADS = 1
        private const val KWS_ASSET_FOLDER = "models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
        private const val KWS_LOCAL_DIR = "kws_model"
        private const val KWS_MARKER_SALT = "kws-3.3M-parallel-v3"

        @Volatile
        private var activeAsrDecodingMethod: String = ASR_DECODING_METHOD

        @Volatile
        private var activeAsrHotwordsCount: Int = 0

        @Volatile
        private var lastLoadedParakeetHotwordsText: String = ""

        fun activeEngineName(): String = when {
            !USE_PARAKEET_110M -> "Moonshine-Tiny-EN"
            activeAsrDecodingMethod == ASR_MBS_DECODING_METHOD -> "Parakeet-110M-INT8-MBS"
            else -> "Parakeet-110M-INT8"
        }

        private val VOWELS = setOf('a', 'e', 'i', 'o', 'u')
        private val VOCATIVE_ANCHORS = setOf("hey", "hi", "ok", "okay", "yo", "oye")
        private val COMMON_ENGLISH_CALLOUT_WORDS = setOf(
            "hello", "hey", "hi", "ok", "okay", "yo", "oye",
            "stop", "wait", "come", "help", "look", "listen", "see", "me", "bro", "emergency",
            "fire", "delivery", "doorbell", "dinner", "parcel", "mom", "dad",
            "watch", "out", "gate", "attention", "passengers", "final", "call", "boarding",
            "platform", "number", "next", "station", "please"
        )
        private val RESCUE_DISTRACTOR_WORDS = setOf(
            "normal", "normally", "thermal", "formal", "carrot", "orange", "shirt", "yellow", "engine",
            "share", "didnt", "water", "matter", "better", "never", "every", "already", "nothing",
            "mother", "brother", "father", "sister", "london", "halo", "later", "what", "does"
        )
        private val STOPWORDS = setOf("that", "it", "the", "to", "of", "in", "is", "a", "an", "for", "on", "at")
        private val LOW_SUB_COST_PAIRS = setOf(
            ('j' to 'g'), ('g' to 'j'),
            ('j' to 'z'), ('z' to 'j'),
            ('d' to 'r'), ('r' to 'd'),
            ('d' to 't'), ('t' to 'd'),
            ('n' to 'm'), ('m' to 'n'),
            ('v' to 'w'), ('w' to 'v'),
            ('k' to 'c'), ('c' to 'k'),
            ('p' to 'b'), ('b' to 'p')
        )

        @Volatile
        var latestNoiseFloorRms: Float = 0.007f
            private set

        @Volatile
        private var hasMeasuredNoiseFloor: Boolean = false

        fun hasLiveNoiseFloor(): Boolean = hasMeasuredNoiseFloor

        @Volatile
        var activeInstance: DetectionPipeline? = null

        // Preserved as a disconnected object only for UI/repository reference compatibility; bypassed at runtime.
        val sharedAcousticMatcher = AcousticWordMatcher()

        private fun ensureMoonshineFilesCopied(context: Context): File? {
            val required = listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt")
            val assetFiles = context.assets.list(MOONSHINE_ASSET_DIR)?.toSet().orEmpty()
            if (!required.all { it in assetFiles }) {
                Log.e(TAG, "Moonshine-Tiny-EN assets missing in $MOONSHINE_ASSET_DIR: found=$assetFiles")
                return null
            }

            val targetDir = File(context.filesDir, MOONSHINE_LOCAL_DIR)
            if (!targetDir.exists()) targetDir.mkdirs()

            val versionCode = runCatching {
                val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
                PackageInfoCompat.getLongVersionCode(pkg)
            }.getOrDefault(1L)
            val expectedMarker = "$versionCode:$MOONSHINE_MARKER_SALT"
            val markerFile = File(targetDir, ".version_marker")
            val markerValid = markerFile.exists() && runCatching {
                markerFile.readText().trim() == expectedMarker
            }.getOrDefault(false)

            for (name in required) {
                val outFile = File(targetDir, name)
                if (!markerValid || !outFile.exists() || outFile.length() == 0L) {
                    context.assets.open("$MOONSHINE_ASSET_DIR/$name").use { input ->
                        outFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
            if (!markerValid) {
                runCatching { markerFile.writeText(expectedMarker) }
            }
            return targetDir
        }

        private fun buildMoonshineRecognizer(msDir: File): OfflineRecognizer {
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = PcmRingBuffer.SAMPLE_RATE,
                    featureDim = 80
                ),
                modelConfig = OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        encoder = File(msDir, "encoder_model.ort").absolutePath,
                        mergedDecoder = File(msDir, "decoder_model_merged.ort").absolutePath
                    ),
                    tokens = File(msDir, "tokens.txt").absolutePath,
                    numThreads = ASR_NUM_THREADS,
                    debug = false
                ),
                decodingMethod = ASR_DECODING_METHOD
            )
            return OfflineRecognizer(assetManager = null, config = cfg)
        }

        private fun ensureParakeetFilesCopied(context: Context): File? {
            val required = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
            val assetFiles = context.assets.list(PARAKEET_ASSET_DIR)?.toSet().orEmpty()
            if (!required.all { it in assetFiles }) {
                Log.e(TAG, "Parakeet-110M assets missing in $PARAKEET_ASSET_DIR: found=$assetFiles")
                return null
            }

            val targetDir = File(context.filesDir, PARAKEET_ASSET_DIR)
            if (!targetDir.exists()) targetDir.mkdirs()

            val versionCode = runCatching {
                val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
                PackageInfoCompat.getLongVersionCode(pkg)
            }.getOrDefault(1L)
            val expectedMarker = "$versionCode:$PARAKEET_MARKER_SALT"
            val markerFile = File(targetDir, ".version_marker")
            val markerValid = markerFile.exists() && runCatching {
                markerFile.readText().trim() == expectedMarker
            }.getOrDefault(false)

            for (name in required) {
                val outFile = File(targetDir, name)
                if (!markerValid || !outFile.exists() || outFile.length() == 0L) {
                    context.assets.open("$PARAKEET_ASSET_DIR/$name").use { input ->
                        outFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
            if (!markerValid) {
                runCatching { markerFile.writeText(expectedMarker) }
            }
            return targetDir
        }

        private fun getActiveTargetsFromRepo(): List<String> {
            val activeWords = HearGateRepository.getActiveSpeechTargets()
                .filter { it.isEnabled && it.word.isNotBlank() }
                .map { it.word.trim().replace(Regex("\\s+"), " ") }
                .distinct()
            if (activeWords.isNotEmpty()) return activeWords

            val state = HearGateRepository.state.value
            val fallback = linkedSetOf<String>()
            val cleanUser = state.userName.trim().replace(Regex("\\s+"), " ")
            if (cleanUser.isNotEmpty()) fallback.add(cleanUser)
            state.contextConfigs.values.forEach { cfg ->
                cfg.words.filter { it.enabled && it.text.isNotBlank() }.forEach { item ->
                    fallback.add(item.text.trim().replace(Regex("\\s+"), " "))
                }
            }
            return fallback.toList()
        }

        private fun loadParakeetTokenIds(tokensFile: File): Map<String, Int> {
            if (!tokensFile.exists()) return emptyMap()
            val map = HashMap<String, Int>(1100)
            tokensFile.readLines(Charsets.UTF_8).forEach { line ->
                if (line.isBlank()) return@forEach
                val idx = line.lastIndexOf(' ')
                if (idx <= 0) return@forEach
                val tok = line.substring(0, idx)
                val id = line.substring(idx + 1).trim().toIntOrNull() ?: return@forEach
                if (tok.isNotEmpty() && !tok.startsWith("<")) {
                    map[tok] = id
                }
            }
            return map
        }

        private fun encodeWordForParakeetTokens(
            word: String,
            tokIds: Map<String, Int>,
            allowStandaloneUnderline: Boolean
        ): List<String>? {
            if (word.isEmpty()) return null
            val s = "\u2581$word"
            val n = s.length
            val inf = Long.MAX_VALUE / 4
            val dpCost = LongArray(n + 1) { inf }
            val dpPrev = IntArray(n + 1) { -1 }
            dpCost[0] = 0L

            for (i in 0 until n) {
                if (dpCost[i] >= inf) continue
                for (j in i + 1..n) {
                    val sub = s.substring(i, j)
                    if (!allowStandaloneUnderline && sub == "\u2581") continue
                    val id = tokIds[sub] ?: continue
                    val stepCost = if (sub == "\u2581") 50_000L + id else 10_000L + id.toLong()
                    val cand = dpCost[i] + stepCost
                    if (cand < dpCost[j]) {
                        dpCost[j] = cand
                        dpPrev[j] = i
                    }
                }
            }
            if (dpPrev[n] == -1) return null
            val out = mutableListOf<String>()
            var cur = n
            while (cur > 0) {
                val prev = dpPrev[cur]
                if (prev < 0) return null
                out.add(s.substring(prev, cur))
                cur = prev
            }
            val ordered = out.reversed()
            if (ordered.isEmpty() || ordered.any { !tokIds.containsKey(it) || it.startsWith("<") }) return null
            if (!allowStandaloneUnderline && (!ordered[0].startsWith("\u2581") || ordered[0].length < 2)) return null
            return ordered
        }

        private fun encodePhraseForParakeetTokens(phrase: String, tokIds: Map<String, Int>): String {
            val clean = phrase.trim()
                .replace(Regex("[^A-Za-z' ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (clean.isEmpty() || tokIds.isEmpty()) return ""
            val words = clean.split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) return ""

            val allTokens = mutableListOf<String>()
            for (word in words) {
                val encoded = encodeWordForParakeetTokens(word, tokIds, allowStandaloneUnderline = false)
                    ?: encodeWordForParakeetTokens(word, tokIds, allowStandaloneUnderline = true)
                    ?: return ""
                allTokens.addAll(encoded)
            }
            return if (allTokens.isEmpty()) "" else allTokens.joinToString(" ")
        }

        fun buildParakeetHotwordsPhraseMap(
            targets: List<String>,
            userName: String = ""
        ): LinkedHashMap<String, Float> {
            fun capWord(w: String): String =
                if (w.length == 1) w.uppercase(Locale.US)
                else w[0].uppercaseChar() + w.substring(1).lowercase(Locale.US)

            val scoredPhrases = linkedMapOf<String, Float>()
            fun addScoredPhrase(phrase: String, score: Float) {
                val capped = score.coerceAtMost(3.0f)
                val prev = scoredPhrases[phrase]
                if (prev == null || capped > prev) {
                    scoredPhrases[phrase] = capped
                }
            }

            val userNameLower = userName
                .trim()
                .replace(Regex("[^A-Za-z' ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .lowercase(Locale.US)

            for (raw in targets) {
                val clean = raw.trim()
                    .replace(Regex("[^A-Za-z' ]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (clean.isEmpty()) continue
                var words = clean.split(' ').filter { it.isNotEmpty() }
                // Strip leading vocative anchors ("hey", "hi", etc.) so "hey" never biases beam search
                while (words.isNotEmpty() && words[0].lowercase(Locale.US) in VOCATIVE_ANCHORS) {
                    words = words.drop(1)
                }
                if (words.isEmpty()) continue
                // Never boost standalone "hello" or any phrase containing "hey"
                if (words.size == 1 && words[0].lowercase(Locale.US) == "hello") continue
                if (words.any { it.lowercase(Locale.US) == "hey" }) continue

                if (words.size >= 2) {
                    if (words.all { it.lowercase(Locale.US) in setOf("see", "me", "bro") }) continue
                    val formatted = "${capWord(words[0])} " + words.drop(1).joinToString(" ") { w ->
                        if (w.lowercase(Locale.US) in COMMON_ENGLISH_CALLOUT_WORDS) w.lowercase(Locale.US) else capWord(w)
                    }
                    addScoredPhrase(formatted, ASR_ENGLISH_PHRASE_SCORE)
                } else {
                    val w = words[0]
                    val wLower = w.lowercase(Locale.US)
                    val isPersonalName = (userNameLower.isNotEmpty() && wLower == userNameLower) ||
                        (wLower !in COMMON_ENGLISH_CALLOUT_WORDS && w.length >= 4)
                    val boost = if (isPersonalName) ASR_NAME_BARE_SCORE else ASR_ENGLISH_PHRASE_SCORE
                    addScoredPhrase(capWord(w), boost)
                }
            }
            return scoredPhrases
        }

        fun writeParakeetHotwordsFile(
            context: Context,
            targets: List<String>,
            parakeetDir: File? = ensureParakeetFilesCopied(context.applicationContext)
        ): Pair<File?, Int> {
            val dir = parakeetDir ?: return null to 0
            val tokensFile = File(dir, "tokens.txt")
            val tokIds = loadParakeetTokenIds(tokensFile)
            val hotwordsFile = File(context.applicationContext.filesDir, PARAKEET_HOTWORDS_FILE)
            if (tokIds.isEmpty() || targets.isEmpty()) {
                hotwordsFile.writeText("", Charsets.UTF_8)
                return null to 0
            }

            val scoredPhrases = buildParakeetHotwordsPhraseMap(
                targets = targets,
                userName = HearGateRepository.state.value.userName
            )

            val scoredTokenLines = linkedMapOf<String, Float>()
            for ((phrase, score) in scoredPhrases) {
                val encoded = encodePhraseForParakeetTokens(phrase, tokIds)
                if (encoded.isNotEmpty()) {
                    val prev = scoredTokenLines[encoded]
                    if (prev == null || score > prev) {
                        scoredTokenLines[encoded] = score
                    }
                } else if (BuildConfig.DEBUG) {
                    Log.w(LIVE_TAG, "Skipping Parakeet hotword '$phrase' (unencodable in Parakeet tokens.txt)")
                }
            }

            if (scoredTokenLines.isEmpty()) {
                hotwordsFile.writeText("", Charsets.UTF_8)
                return null to 0
            }
            val fileLines = scoredTokenLines.entries.map { (tokensStr, boost) ->
                "$tokensStr :${"%.2f".format(Locale.US, boost)}"
            }
            hotwordsFile.writeText(fileLines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            return hotwordsFile to fileLines.size
        }

        private fun buildParakeetRecognizer(context: Context): OfflineRecognizer? {
            val appCtx = context.applicationContext
            val parakeetDir = ensureParakeetFilesCopied(appCtx) ?: return null
            val targets = getActiveTargetsFromRepo()
            val (hotwordsFile, hotwordsCount) = writeParakeetHotwordsFile(appCtx, targets, parakeetDir)
            val useMbs = hotwordsFile != null && hotwordsCount > 0 && hotwordsFile.length() > 0L
            val decodingMethod = if (useMbs) ASR_MBS_DECODING_METHOD else ASR_DECODING_METHOD
            activeAsrHotwordsCount = hotwordsCount
            activeAsrDecodingMethod = decodingMethod
            lastLoadedParakeetHotwordsText = if (useMbs) {
                runCatching { hotwordsFile!!.readText(Charsets.UTF_8) }.getOrDefault("")
            } else {
                ""
            }
            val serializedLog = lastLoadedParakeetHotwordsText
                .lines()
                .filter { it.isNotBlank() }
                .joinToString(" | ")
            Log.i(LIVE_TAG, "PARAKEET_HOTWORDS_SERIALIZED count=$hotwordsCount text=[$serializedLog]")

            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = PcmRingBuffer.SAMPLE_RATE,
                    featureDim = 80
                ),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = File(parakeetDir, "encoder.int8.onnx").absolutePath,
                        decoder = File(parakeetDir, "decoder.int8.onnx").absolutePath,
                        joiner = File(parakeetDir, "joiner.int8.onnx").absolutePath
                    ),
                    numThreads = ASR_NUM_THREADS,
                    debug = false,
                    provider = "cpu",
                    modelType = "nemo_transducer",
                    tokens = File(parakeetDir, "tokens.txt").absolutePath
                ),
                decodingMethod = decodingMethod,
                maxActivePaths = ASR_MBS_MAX_ACTIVE_PATHS,
                hotwordsFile = if (useMbs) hotwordsFile!!.absolutePath else "",
                hotwordsScore = if (useMbs) ASR_HOTWORDS_SCORE else 0f,
                blankPenalty = 0.0f
            )
            return try {
                OfflineRecognizer(assetManager = null, config = cfg)
            } catch (t: Throwable) {
                if (useMbs) {
                    Log.e("HG_FATAL", "Hotwords init failed, falling back to bare recognizer", t)
                    activeAsrHotwordsCount = 0
                    activeAsrDecodingMethod = ASR_DECODING_METHOD
                    lastLoadedParakeetHotwordsText = ""
                    val fallbackCfg = cfg.copy(
                        decodingMethod = ASR_DECODING_METHOD,
                        hotwordsFile = "",
                        hotwordsScore = 0f
                    )
                    runCatching { OfflineRecognizer(assetManager = null, config = fallbackCfg) }
                        .onFailure { fe -> Log.e("HG_FATAL", "Bare Parakeet fallback init failed", fe) }
                        .getOrNull()
                } else {
                    Log.e("HG_FATAL", "Parakeet init failed", t)
                    null
                }
            }
        }

        private fun buildAsrRecognizer(context: Context): OfflineRecognizer? {
            return if (USE_PARAKEET_110M) {
                buildParakeetRecognizer(context.applicationContext)
            } else {
                val msDir = ensureMoonshineFilesCopied(context.applicationContext) ?: return null
                buildMoonshineRecognizer(msDir)
            }
        }

        /**
         * Offline ASR transcription helper for on-device calibration takes.
         * Uses whichever engine USE_PARAKEET_110M selects (Parakeet-110M or Moonshine-Tiny-EN).
         * Appends 400 ms trailing zero-pad automatically.
         */
        fun transcribeClipOffline(
            context: Context,
            samples: FloatArray,
            prePeak: Float = -1f,
            gain: Float = 1.0f,
            snrRms: Float = 0.0f
        ): String {
            if (samples.isEmpty()) return ""
            val measuredPeak = if (prePeak >= 0f) prePeak else {
                var p = 0f
                for (s in samples) {
                    val a = abs(s)
                    if (a > p) p = a
                }
                p
            }
            val padded = FloatArray(samples.size + TRAILING_SILENCE_PAD_SAMPLES)
            System.arraycopy(samples, 0, padded, 0, samples.size)

            try {
                activeInstance?.let { live ->
                    val existing = live.transcribeIfLoaded(padded, measuredPeak, gain, snrRms)
                    if (existing != null) return existing
                }

                val appCtx = context.applicationContext
                var tempRec: OfflineRecognizer? = null
                val tLoad0 = SystemClock.elapsedRealtime()
                return try {
                    tempRec = buildAsrRecognizer(appCtx) ?: return ""
                    val loadMs = SystemClock.elapsedRealtime() - tLoad0
                    val stream = tempRec.createStream()
                    try {
                        val tDec0 = SystemClock.elapsedRealtime()
                        stream.acceptWaveform(padded, PcmRingBuffer.SAMPLE_RATE)
                        tempRec.decode(stream)
                        val text = tempRec.getResult(stream).text.trim()
                        val decodeMs = SystemClock.elapsedRealtime() - tDec0
                        if (BuildConfig.DEBUG) {
                            val safeRaw = text.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')
                            Log.d(
                                LIVE_TAG,
                                "engine=${activeEngineName()} loadMs=$loadMs decodeMs=$decodeMs " +
                                    "snrRms=${"%.2f".format(Locale.US, snrRms)} phonDist=0.00 " +
                                    "prePeak=${"%.4f".format(Locale.US, measuredPeak)} gain=${"%.2f".format(Locale.US, gain)} " +
                                    "ASR_RAW=\"$safeRaw\" matched=false reason=calib"
                            )
                        }
                        text
                    } finally {
                        runCatching { stream.release() }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Offline calibration ASR decode failed", t)
                    ""
                } finally {
                    runCatching { tempRec?.release() }
                }
            } finally {
                Arrays.fill(padded, 0f)
            }
        }

        /**
         * Post-gate safe utterance top-20% active-frame RMS normalization:
         * targetRms = 0.10f, maxGain = 18.0f, with tanh soft limiter at 0.85f.
         * Leaves Silero VAD audio untouched so VAD never gets noise-pumped.
         */
        fun normalizeUtteranceForAsr(samples: FloatArray): FloatArray {
            if (samples.isEmpty()) return FloatArray(0)

            // Compute RMS for each 512-sample frame
            val frameRmsList = ArrayList<Float>((samples.size / FRAME_RMS_SAMPLES) + 1)
            var fOff = 0
            while (fOff < samples.size) {
                val fEnd = minOf(fOff + FRAME_RMS_SAMPLES, samples.size)
                val fLen = fEnd - fOff
                if (fLen >= 128) {
                    var sumSq = 0f
                    for (i in fOff until fEnd) {
                        val v = samples[i]
                        sumSq += v * v
                    }
                    frameRmsList.add(sqrt(sumSq / fLen))
                }
                fOff = fEnd
            }
            if (frameRmsList.isEmpty()) return FloatArray(0)

            // Top-20%: 80th percentile
            frameRmsList.sort()
            val p80Idx = ((frameRmsList.size - 1) * 0.80f).toInt().coerceIn(0, frameRmsList.lastIndex)
            val activeRms = frameRmsList[p80Idx]
            if (activeRms < ASR_MIN_SAFETY_PEAK) return FloatArray(0)

            val targetRms = 0.10f
            val maxGain = 18.0f
            val gain = (targetRms / activeRms).coerceIn(1.0f, maxGain)

            // Apply gain with tanh soft limiter
            return FloatArray(samples.size) { i ->
                val scaled = samples[i] * gain
                kotlin.math.tanh(scaled.toDouble()).toFloat().coerceIn(-0.85f, 0.85f)
            }
        }

        private fun tokenizeForMatcher(raw: String): List<String> {
            return raw.replace("'", "")
                .replace("\u2019", "")
                .lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
        }

        /**
         * Strict whole-phrase, case-insensitive matcher for Context Mode preset phrases.
         * Never performs loose single-word matching on generic words like "gate" or "train"
         * so background music/Spotify does not false-trigger.
         */
        fun matchContextPresetPhrase(rawTranscript: String, phrases: List<String>): String? {
            val validPhrases = phrases.map { it.trim() }.filter { it.isNotEmpty() }
            if (validPhrases.isEmpty()) return null
            val tokens = tokenizeForMatcher(rawTranscript)
            if (tokens.isEmpty()) return null
            val paddedTranscript = " ${tokens.joinToString(" ")} "
            for (phrase in validPhrases) {
                val pTokens = tokenizeForMatcher(phrase)
                if (pTokens.isEmpty()) continue
                val paddedPhrase = " ${pTokens.joinToString(" ")} "
                if (paddedTranscript.contains(paddedPhrase)) {
                    return phrase
                }
            }
            return null
        }

        private fun normalizeIndicDigraphs(token: String): String {
            return token.replace("th", "t")
                .replace("dh", "d")
                .replace("bh", "b")
                .replace("kh", "k")
                .replace("gh", "g")
                .replace("ph", "p")
                .replace("sh", "s")
                .replace("zh", "l")
                .replace("v", "w")
                .replace("aa", "a")
                .replace("ee", "i")
                .replace("oo", "u")
                .replace(Regex("(.)\\1+"), "$1")
        }

        private fun normalizePrefixForRescue(tokens: List<String>): List<String> {
            return tokens.mapIndexed { idx, tok ->
                if (idx == 0 && tok in setOf("hi", "ok", "okay", "oy", "oye", "yo")) "hey" else tok
            }
        }

        /**
         * Bounded post-ASR fuzzy/phonetic rescue for all enabled names, "Hey <Name>", and core trigger words.
         * - Prefix normalization: hey/hi/ok/okay/oy/oye -> "hey"
         * - Indian phonetic folding: t/th, d/dh, b/bh, k/kh, g/gh, p/ph, s/sh, v/w, aa/a, ee/i, oo/u
         * - Normalized edit distance: <= 1 for <= 5 chars, <= 2 for >= 6 chars (gated against distractors)
         */
        fun phoneticRescueMatch(
            rawTranscript: String,
            entries: List<WordPoolEntry>
        ): MatchOutcome {
            val rawTokens = tokenizeForMatcher(rawTranscript)
            val validEntries = entries.filter { it.word.isNotBlank() }
            if (rawTokens.isEmpty() || validEntries.isEmpty()) {
                return MatchOutcome(false, "", "none", 9.99f)
            }
            val words = normalizePrefixForRescue(rawTokens)
            val hasHeyPrefix = words[0] == "hey"
            val isIsolated = words.size <= 2
            var bestOverallDist = 9.99f
            var bestMatch: MatchOutcome? = null

            for (entry in validEntries) {
                val targetTokens = normalizePrefixForRescue(tokenizeForMatcher(entry.word))
                if (targetTokens.isEmpty()) continue
                val coreTokens = if (targetTokens.size >= 2 && targetTokens[0] == "hey") {
                    targetTokens.drop(1)
                } else {
                    targetTokens
                }
                val coreTargetRaw = coreTokens.joinToString("")
                if (coreTargetRaw.length < 4) continue
                val foldedTarget = normalizeIndicDigraphs(coreTargetRaw)
                val maxEdits = if (foldedTarget.length <= 5) 1 else 2

                for (i in words.indices) {
                    val candRaw = words[i]
                    if (candRaw in VOCATIVE_ANCHORS || candRaw in STOPWORDS || candRaw in RESCUE_DISTRACTOR_WORDS) continue
                    val anchored = i > 0 && words[i - 1] in VOCATIVE_ANCHORS
                    if (!anchored && !isIsolated) continue

                    val foldedCand = normalizeIndicDigraphs(candRaw)
                    if (foldedCand.length < 3 || abs(foldedCand.length - foldedTarget.length) > maxEdits) continue

                    val rawLev = levenshtein(foldedCand, foldedTarget)
                    val wDist = weightedPhoneticEditDistance(foldedCand, foldedTarget) / foldedTarget.length.toFloat()
                    if (wDist < bestOverallDist) bestOverallDist = wDist

                    val onsetOk = foldedCand[0] == foldedTarget[0] ||
                        (foldedCand[0] to foldedTarget[0]) in LOW_SUB_COST_PAIRS
                    val anchoredOk = anchored && (rawLev <= maxEdits || (foldedTarget.length >= 6 && wDist <= 0.36f))
                    val isolatedOk = !anchored && isIsolated && onsetOk &&
                        ((foldedTarget.length <= 5 && rawLev <= 1) || (foldedTarget.length >= 6 && rawLev <= 1 && wDist <= 0.25f))

                    if (anchoredOk || isolatedOk) {
                        val existing = bestMatch
                        if (existing == null || wDist < existing.score) {
                            bestMatch = MatchOutcome(true, entry.word, "phonetic_rescue", wDist)
                        }
                    }

                    // Allow 2-word join strictly after an explicit hey/hi/ok prefix
                    if (anchored && i + 1 < words.size && hasHeyPrefix) {
                        val joinedRaw = candRaw + words[i + 1]
                        val foldedJoin = normalizeIndicDigraphs(joinedRaw)
                        if (abs(foldedJoin.length - foldedTarget.length) <= maxEdits) {
                            val jLev = levenshtein(foldedJoin, foldedTarget)
                            val jDist = weightedPhoneticEditDistance(foldedJoin, foldedTarget) / foldedTarget.length.toFloat()
                            if (jDist < bestOverallDist) bestOverallDist = jDist
                            if (jLev <= maxEdits || (foldedTarget.length >= 6 && jDist <= 0.34f)) {
                                val existing = bestMatch
                                if (existing == null || jDist < existing.score) {
                                    bestMatch = MatchOutcome(true, entry.word, "phonetic_rescue", jDist)
                                }
                            }
                        }
                    }
                }
            }
            return bestMatch ?: MatchOutcome(false, "", "none", bestOverallDist.coerceAtMost(9.99f))
        }

        private fun weightedPhoneticEditDistance(a: String, b: String): Float {
            if (a == b) return 0f
            val n = a.length
            val m = b.length
            if (n == 0) {
                var cost = 0f
                for (ch in b) cost += if (ch in VOWELS) 0.40f else 1.0f
                return cost
            }
            if (m == 0) {
                var cost = 0f
                for (ch in a) cost += if (ch in VOWELS) 0.40f else 1.0f
                return cost
            }
            var prev = FloatArray(m + 1)
            for (j in 1..m) {
                prev[j] = prev[j - 1] + (if (b[j - 1] in VOWELS) 0.40f else 1.0f)
            }
            var curr = FloatArray(m + 1)
            for (i in 1..n) {
                val ca = a[i - 1]
                val delCost = if (ca in VOWELS) 0.40f else 1.0f
                curr[0] = prev[0] + delCost
                for (j in 1..m) {
                    val cb = b[j - 1]
                    val subCost = when {
                        ca == cb -> 0f
                        (ca to cb) in LOW_SUB_COST_PAIRS -> 0.35f
                        ca in VOWELS && cb in VOWELS -> 0.40f
                        else -> 1.0f
                    }
                    val insCost = if (cb in VOWELS) 0.40f else 1.0f
                    curr[j] = minOf(
                        prev[j - 1] + subCost,
                        prev[j] + delCost,
                        curr[j - 1] + insCost
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[m]
        }

        private fun levenshtein(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..b.length) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = minOf(
                        curr[j - 1] + 1,
                        prev[j] + 1,
                        prev[j - 1] + cost
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }

        /**
         * Length-Tiered Weighted Indian-English Phonetic Matcher (whole-word boundaries ONLY):
         * - Vocative anchors ONLY: {"hey", "hi", "yo", "oye"}
         * - Digraph norm: th->t, sh->s, aa->a on both target & candidate before weighted scoring
         * - Cutoffs (L = normalizedTarget.length):
         *     L >= 8:   anchored <= 0.35f, isolated (1-2 words) <= 0.28f
         *     L == 6..7: anchored <= 0.30f, isolated (1-2 words) <= 0.22f
         *     L <= 5:   anchored <= 0.24f, isolated disabled (require exact / Levenshtein <= 1 for L=4..5 or vocative anchor)
         * - Guarded 2-word join after vocative anchor: words[i]+words[i+1] when |len1+len2 - L| <= 2
         *   and words[i] not in STOPWORDS, using (threshold - 0.03f).
         */
        fun evaluateStrictMatch(
            rawTranscript: String,
            entries: List<WordPoolEntry>,
            extraSlangCsv: String = ""
        ): MatchOutcome {
            val words = tokenizeForMatcher(rawTranscript)
            val validEntries = entries.filter { it.word.isNotBlank() }
            if (words.isEmpty() || validEntries.isEmpty()) {
                return MatchOutcome(false, "", "none", 9.99f)
            }

            val paddedWholeWords = " ${words.joinToString(" ")} "

            // 1) Whole-word exact phrase/word match (NEVER raw substring; "hey" optional)
            for (entry in validEntries) {
                val targetTokens = tokenizeForMatcher(entry.word)
                if (targetTokens.isEmpty()) continue
                val targetWhole = " ${targetTokens.joinToString(" ")} "
                if (paddedWholeWords.contains(targetWhole)) {
                    return MatchOutcome(true, entry.word, "exact", 0.00f)
                }
                if (targetTokens.size >= 2 && targetTokens[0] in VOCATIVE_ANCHORS) {
                    val bareCore = targetTokens.drop(1).joinToString(" ")
                    if (bareCore.length >= 3 && paddedWholeWords.contains(" $bareCore ")) {
                        return MatchOutcome(true, entry.word, "exact", 0.00f)
                    }
                }
            }

            // 2) Whole-word saved calibrated alias match (NEVER raw substring)
            val extraSlangList = extraSlangCsv.split(',', ';', '|', '\n')
                .map { tokenizeForMatcher(it).joinToString(" ") }
                .filter { it.isNotEmpty() }

            for ((idx, entry) in validEntries.withIndex()) {
                val targetNorm = tokenizeForMatcher(entry.word).joinToString(" ")
                val aliasCandidates = buildList {
                    entry.phoneticVariants.forEach { v ->
                        val normV = tokenizeForMatcher(v).joinToString(" ")
                        if (normV.isNotEmpty()) add(normV)
                    }
                    if (idx == 0) addAll(extraSlangList)
                }.distinct()

                for (normAlias in aliasCandidates) {
                    if (normAlias == targetNorm) continue
                    val aliasToks = normAlias.split(' ')
                    if (aliasToks.size == 1 && aliasToks[0] in STOPWORDS) continue
                    if (paddedWholeWords.contains(" $normAlias ")) {
                        return MatchOutcome(true, entry.word, "alias", 0.00f)
                    }
                }
            }

            // 3) Length-Tiered Weighted Indian-English Phonetic Matcher
            val isIsolatedUtterance = words.size <= 2
            var bestOverallDist = 9.99f
            var bestMatch: MatchOutcome? = null

            for (entry in validEntries) {
                val targetTokens = tokenizeForMatcher(entry.word)
                if (targetTokens.isEmpty()) continue
                val coreTokens = if (targetTokens.size >= 2 && targetTokens[0] in VOCATIVE_ANCHORS) {
                    targetTokens.drop(1)
                } else {
                    targetTokens
                }
                val coreTarget = coreTokens.joinToString("")
                val l = coreTarget.length
                if (l < 2) continue

                val digraphTarget = normalizeIndicDigraphs(coreTarget)
                val (anchoredThr, isolatedThr) = when {
                    l >= 8 -> 0.35f to 0.28f
                    l >= 6 -> 0.30f to 0.22f
                    else -> 0.24f to null
                }

                for (i in words.indices) {
                    val cand = words[i]
                    if (cand in RESCUE_DISTRACTOR_WORDS) continue
                    val isAnchored = i > 0 && words[i - 1] in VOCATIVE_ANCHORS

                    // Evaluate single token candidate
                    val candDist = weightedPhoneticEditDistance(
                        normalizeIndicDigraphs(cand),
                        digraphTarget
                    ) / l.toFloat()
                    if (candDist < bestOverallDist) bestOverallDist = candDist

                    val shortIsolatedLevOk = (l in 4..5) && isIsolatedUtterance &&
                        abs(cand.length - coreTarget.length) <= 1 &&
                        levenshtein(cand, coreTarget) <= 1
                    val shortAnchoredLevOk = (l in 4..5) && isAnchored &&
                        abs(cand.length - coreTarget.length) <= 1 &&
                        levenshtein(cand, coreTarget) <= 1

                    val singleHit = when {
                        isAnchored && candDist <= anchoredThr -> true
                        shortAnchoredLevOk -> true
                        isIsolatedUtterance && isolatedThr != null && candDist <= isolatedThr -> true
                        shortIsolatedLevOk -> true
                        else -> false
                    }
                    if (singleHit) {
                        val existing = bestMatch
                        if (existing == null || candDist < existing.score) {
                            bestMatch = MatchOutcome(true, entry.word, "phonetic", candDist)
                        }
                    }

                    // Guarded 2-Word Join right after a vocative anchor
                    if (isAnchored && i + 1 < words.size && cand !in STOPWORDS) {
                        val joinedLen = cand.length + words[i + 1].length
                        if (abs(joinedLen - l) <= 2) {
                            val joinedCand = cand + words[i + 1]
                            val joinDist = weightedPhoneticEditDistance(
                                normalizeIndicDigraphs(joinedCand),
                                digraphTarget
                            ) / l.toFloat()
                            if (joinDist < bestOverallDist) bestOverallDist = joinDist
                            if (joinDist <= (anchoredThr - 0.03f)) {
                                val existing = bestMatch
                                if (existing == null || joinDist < existing.score) {
                                    bestMatch = MatchOutcome(true, entry.word, "phonetic", joinDist)
                                }
                            }
                        }
                    }
                }
            }

            if (bestMatch != null) return bestMatch
            val rescued = phoneticRescueMatch(rawTranscript, validEntries)
            if (rescued.matched) return rescued
            val finalDist = minOf(bestOverallDist, rescued.score).coerceAtMost(9.99f)
            return MatchOutcome(false, "", "none", finalDist)
        }
    }

    var hardwareStatusProvider: () -> HardwareAudioStatus = { HardwareAudioStatus() }

    val isNeuralDenoiserActive: Boolean = false

    private var sileroVad: Vad? = null
    private var yamnetClassifier: AudioClassifier? = null
    private var moonshineRecognizer: OfflineRecognizer? = null
    private var keywordSpotter: KeywordSpotter? = null
    private var kwsStream: OnlineStream? = null
    private var kwsTokens: Set<String> = emptySet()
    private var bpePieceScores: Map<String, Float> = emptyMap()
    private var kwsKeywordsCount = 0

    @Volatile
    private var lastKwsLoadedSummary: String = "KWS_DISABLED reason=reclaim_ram_for_parakeet_mbs"

    @Volatile
    private var kwsNeedsPostCooldownReset = false

    private val kwsLock = ReentrantLock()

    private val speechFrontEnd = FarFieldAudioFrontEnd(sampleRate = PcmRingBuffer.SAMPLE_RATE, cutoffHz = 80.0)
    private val preRollFrontEnd = FarFieldAudioFrontEnd(sampleRate = PcmRingBuffer.SAMPLE_RATE, cutoffHz = 80.0)

    private val yamnetExecutor = Executors.newSingleThreadExecutor()
    private val pendingYamnetChunks = AtomicInteger(0)

    private val moonshineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val moonshineScope = CoroutineScope(SupervisorJob() + moonshineDispatcher)
    private val moonshineChannel = Channel<MoonshineJob>(
        capacity = Channel.CONFLATED,
        onUndeliveredElement = { dropped -> Arrays.fill(dropped.samples, 0f) }
    )
    private val moonshineLock = ReentrantLock()
    private val utteranceLock = ReentrantLock()

    // Owned exclusively by yamnetExecutor thread once initialized
    private val yamnetRing = FloatArray(YAMNET_WINDOW_SIZE)
    private var yamnetRingPos = 0
    private var yamnetSamplesFilled = 0
    private var samplesSinceLastYamnet = 0

    // Fallback pre-roll queue only when ringBuffer == null
    private val fallbackPreRoll = ArrayDeque<FloatArray>(PRE_ROLL_FALLBACK_CHUNKS + 1)

    // Pre-allocated utterance capture buffers owned under utteranceLock
    private val preRollUtteranceBuf = FloatArray(PRE_ROLL_SAMPLES)
    private var preRollUtteranceLen = 0
    private val speechUtteranceBuf = FloatArray(MAX_UTTERANCE_SAMPLES)
    private var utteranceSpeechSamples = 0
    private var utteranceStartSample = 0L

    private var currentUtteranceId = 0L
    private var midDecodeDispatched = false
    private var wasVadSpeech = false
    private var inUtterance = false

    @Volatile
    private var lastTriggeredUtteranceId = -1L

    @Volatile
    private var lastVoiceMatchTimeMs = 0L

    private var consecutiveSirenHits = 0
    private var consecutiveDoorbellHits = 0
    private var consecutiveHornHits = 0
    private var consecutiveTrainHornHits = 0
    private var consecutiveAlarmHits = 0
    private var consecutiveBabyDogHits = 0
    private var consecutiveBabyCryHits = 0

    @Volatile
    private var lastBabyCryTriggerMs = 0L

    @Volatile
    private var cryActiveUntilMs = 0L

    private var uiRmsTick = 0
    private var pendingStage0Frames = 0L
    private var lastLiveLogElapsedMs = 0L

    @Volatile
    private var noiseFloorRms = 0.007f

    @Volatile
    private var diagRms = 0f

    val lastRawRms: Float
        get() = diagRms

    val isAsrReady: Boolean
        get() = moonshineRecognizer != null

    val currentHotwordsLineCount: Int
        get() = activeAsrHotwordsCount

    val vadWakeCounter = java.util.concurrent.atomic.AtomicLong(0L)
    val asrRunsCounter = java.util.concurrent.atomic.AtomicLong(0L)
    val yamnetRunsCounter = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var diagIsZero = false

    @Volatile
    private var diagVad = 0f

    @Volatile
    private var diagLastDecMs = 0L

    @Volatile
    private var diagSedCls = "none"

    @Volatile
    private var diagSedScore = 0f

    @Volatile
    private var diagCryScore = 0f

    @Volatile
    private var diagVadHighSinceMs = 0L

    @Volatile
    private var vadNeedsReset = false

    private var consecutiveYamnetSpeechWhileVadLow = 0

    private val vadLock = ReentrantLock()

    private fun resetSileroVadLocked() {
        val vad = sileroVad ?: return
        runCatching { vad.clear() }
        runCatching { vad.reset() }
    }

    fun logHgDiag(gateOpen: Boolean, captureQ: Int, focusCode: Int, readCode: Int, chunkAgeMs: Long) {
        val qTotal = captureQ.coerceAtLeast(0) + pendingYamnetChunks.get().coerceAtLeast(0)
        val safeCls = diagSedCls.replace(' ', '_')
        Log.d(
            "HG_DIAG",
            "rms=%.4f z=%b vad=%.2f flr=%.4f gate=%b dec=%d q=%d sed=%s:%.2f foc=%d cry=%.2f rd=%d age=%d mut=%b pkt=%b".format(
                Locale.US,
                diagRms,
                diagIsZero,
                diagVad,
                noiseFloorRms,
                gateOpen && !isMutedForReplay,
                diagLastDecMs,
                qTotal,
                safeCls,
                diagSedScore,
                focusCode,
                diagCryScore,
                readCode,
                chunkAgeMs,
                isMutedForReplay,
                isPocketMode
            )
        )
    }

    @Volatile
    var isMutedForReplay: Boolean = false

    @Volatile
    var isPocketMode: Boolean = false
        private set

    fun setPocketMode(enabled: Boolean) {
        if (isPocketMode == enabled) return
        isPocketMode = enabled
        if (enabled) {
            utteranceLock.withLock {
                clearInProgressUtteranceLocked()
            }
            while (true) {
                val pending = moonshineChannel.tryReceive().getOrNull() ?: break
                Arrays.fill(pending.samples, 0f)
            }
            vadLock.withLock { resetSileroVadLocked() }
            speechFrontEnd.reset()
            preRollFrontEnd.reset()
            diagVad = 0f
            diagVadHighSinceMs = 0L
        }
    }

    @Volatile
    private var isInitialized = false

    @Volatile
    private var allowLazyReload = false

    @Volatile
    private var releasedDueToTrimMemory = false

    init {
        startMoonshineWorker()
    }

    private fun startMoonshineWorker() {
        moonshineScope.launch {
            try {
                for (job in moonshineChannel) {
                    try {
                        processMoonshineJob(job)
                    } catch (t: Throwable) {
                        Log.e("HG_FATAL", "processMoonshineJob unexpected error", t)
                    } finally {
                        Arrays.fill(job.samples, 0f)
                    }
                }
            } catch (t: Throwable) {
                Log.e("HG_FATAL", "moonshineWorker exited unexpectedly", t)
            }
        }
    }

    private fun transcribeIfLoaded(
        paddedSamples: FloatArray,
        prePeak: Float,
        gain: Float,
        snrRms: Float
    ): String? {
        moonshineLock.withLock {
            val rec = moonshineRecognizer ?: return null
            return runCatching {
                val tDec0 = SystemClock.elapsedRealtime()
                val stream = rec.createStream()
                try {
                    stream.acceptWaveform(paddedSamples, PcmRingBuffer.SAMPLE_RATE)
                    rec.decode(stream)
                    val text = rec.getResult(stream).text.trim()
                    val decodeMs = SystemClock.elapsedRealtime() - tDec0
                    val durMs = ((paddedSamples.size - TRAILING_SILENCE_PAD_SAMPLES).coerceAtLeast(0).toLong() * 1000L) /
                        PcmRingBuffer.SAMPLE_RATE
                    if (BuildConfig.DEBUG) {
                        val safeRaw = text.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')
                        Log.d(
                            LIVE_TAG,
                            "engine=${activeEngineName()} decodeMs=$decodeMs durMs=$durMs " +
                                "snrRms=${"%.2f".format(Locale.US, snrRms)} phonDist=0.00 " +
                                "prePeak=${"%.4f".format(Locale.US, prePeak)} gain=${"%.2f".format(Locale.US, gain)} " +
                                "ASR_RAW=\"$safeRaw\" matched=false reason=calib"
                        )
                    }
                    text
                } finally {
                    runCatching { stream.release() }
                }
            }.getOrDefault("")
        }
    }

    fun initialize() {
        if (isInitialized) return
        activeInstance = this

        // Reclaim stale unpacked directories from legacy pipeline versions
        runCatching { File(context.filesDir, "asr_en_20m").deleteRecursively() }

        initSileroVad()
        initYamnet()
        initSherpaVoiceEngines()
        isInitialized = true
    }

    private fun initSileroVad() {
        try {
            val vadConfig = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "models/silero_vad.onnx",
                    threshold = VAD_THRESHOLD,
                    minSilenceDuration = VAD_MIN_SILENCE_SEC,
                    minSpeechDuration = VAD_MIN_SPEECH_SEC,
                    windowSize = 512
                ),
                sampleRate = PcmRingBuffer.SAMPLE_RATE,
                numThreads = 1
            )
            sileroVad = Vad(assetManager = context.assets, config = vadConfig)
            HearGateRepository.update { it.copy(vadReady = true) }
        } catch (t: Throwable) {
            Log.e(TAG, "Silero VAD init failed", t)
            HearGateRepository.update {
                it.copy(vadReady = false, engineError = "VAD: ${t.message ?: t::class.simpleName}")
            }
        }
    }

    private fun initYamnet() {
        try {
            yamnetClassifier = AudioClassifier.createFromFile(context, "models/yamnet.tflite")
            HearGateRepository.update { it.copy(yamnetReady = true) }
        } catch (t: Throwable) {
            Log.e(TAG, "YAMNet init failed", t)
            HearGateRepository.update {
                it.copy(yamnetReady = false, engineError = "Sound AI: ${t.message ?: t::class.simpleName}")
            }
        }
    }

    fun ensureMoonshineLoaded() {
        allowLazyReload = true
        moonshineLock.withLock {
            if (moonshineRecognizer != null) {
                HearGateRepository.update { it.copy(kwsReady = true, engineError = null) }
                return
            }
            val wasTrimmed = releasedDueToTrimMemory
            val tLoad0 = SystemClock.elapsedRealtime()
            try {
                val rec = buildAsrRecognizer(context.applicationContext) ?: run {
                    HearGateRepository.update {
                        it.copy(kwsReady = false, engineError = "${activeEngineName()} model assets missing")
                    }
                    return
                }
                val loadMs = SystemClock.elapsedRealtime() - tLoad0
                moonshineRecognizer = rec
                releasedDueToTrimMemory = false
                HearGateRepository.update { it.copy(kwsReady = true, engineError = null) }
                if (BuildConfig.DEBUG) {
                    Log.d(
                        LIVE_TAG,
                        "engine=${activeEngineName()} loadMs=$loadMs numThreads=$ASR_NUM_THREADS " +
                            "decoding=$activeAsrDecodingMethod maxActivePaths=$ASR_MBS_MAX_ACTIVE_PATHS " +
                            "hotwordsCount=$activeAsrHotwordsCount lazyReload=$wasTrimmed"
                    )
                }
            } catch (t: Throwable) {
                val loadMs = SystemClock.elapsedRealtime() - tLoad0
                Log.e("HG_FATAL", "${activeEngineName()} init failed after loadMs=$loadMs", t)
                moonshineRecognizer = null
                HearGateRepository.update {
                    it.copy(kwsReady = false, engineError = "Voice AI: ${t.message ?: t::class.simpleName}")
                }
            }
        }
    }

    fun releaseMoonshine() {
        allowLazyReload = false
        releasedDueToTrimMemory = false
        while (true) {
            val pending = moonshineChannel.tryReceive().getOrNull() ?: break
            Arrays.fill(pending.samples, 0f)
        }
        moonshineLock.withLock {
            runCatching { moonshineRecognizer?.release() }
            moonshineRecognizer = null
            if (BuildConfig.DEBUG) {
                Log.d(LIVE_TAG, "engine=${activeEngineName()} released")
            }
        }
    }

    /**
     * Releases heavy ASR recognizer under TRIM_MEMORY_RUNNING_CRITICAL and arms lazy reload
     * on the next VAD speech utterance so foreground apps keep memory headroom.
     */
    fun onTrimMemory(level: Int) {
        val isCritical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (!isCritical) return

        while (true) {
            val pending = moonshineChannel.tryReceive().getOrNull() ?: break
            Arrays.fill(pending.samples, 0f)
        }
        moonshineLock.withLock {
            val hadRecognizer = moonshineRecognizer != null
            if (hadRecognizer) {
                runCatching { moonshineRecognizer?.release() }
                moonshineRecognizer = null
                releasedDueToTrimMemory = allowLazyReload
            }
            if (BuildConfig.DEBUG) {
                Log.w(
                    LIVE_TAG,
                    "onTrimMemory level=$level engine=${activeEngineName()} " +
                        "hadRecognizer=$hadRecognizer lazyReloadArmed=$releasedDueToTrimMemory"
                )
            }
        }
    }

    /**
     * Preserved entry point for ACTION_RELOAD_KEYWORDS: Zipformer KWS 3.3M is bypassed,
     * so we simply confirm Moonshine target pool & calibrated aliases are synced cleanly.
     */
    @Synchronized
    fun initSherpaKws() {
        initSherpaVoiceEngines()
    }

    fun writeParakeetHotwordsFile(targets: List<String>): Pair<File?, Int> =
        writeParakeetHotwordsFile(context.applicationContext, targets)

    @Synchronized
    fun initSherpaVoiceEngines() {
        val entries = getActiveWordPoolEntries()
        if (BuildConfig.DEBUG) {
            val summary = entries.joinToString("; ") { e ->
                "${e.word} aliases=${e.phoneticVariants}"
            }
            Log.d(LIVE_TAG, "Voice targets synced (${entries.size} enabled): $summary")
        }

        if (USE_PARAKEET_110M) {
            // Pass ONLY clean target phrases (never noisy stored phoneticVariants like "everybody"/"pratos"/"hey patos")
            val targets = entries.map { e ->
                e.word.trim().replace(Regex("\\s+"), " ")
            }.filter { it.isNotEmpty() }.distinct()
            val (hwFile, hwCount) = writeParakeetHotwordsFile(targets)
            val newHwText = if (hwFile != null && hwCount > 0 && hwFile.exists()) {
                runCatching { hwFile.readText(Charsets.UTF_8) }.getOrDefault("")
            } else {
                ""
            }
            if (BuildConfig.DEBUG && hwCount > 0 && hwFile != null) {
                val sampleHw = hwFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.take(20).joinToString(" | ")
                Log.d(LIVE_TAG, "PARAKEET_HOTWORDS count=$hwCount path=${hwFile.absolutePath} lines=[$sampleHw]")
            }
            if (moonshineRecognizer != null && newHwText != lastLoadedParakeetHotwordsText) {
                moonshineLock.withLock {
                    if (moonshineRecognizer != null && newHwText != lastLoadedParakeetHotwordsText) {
                        runCatching { moonshineRecognizer?.release() }
                        moonshineRecognizer = null
                        val t0 = SystemClock.elapsedRealtime()
                        runCatching {
                            moonshineRecognizer = buildAsrRecognizer(context.applicationContext)
                        }.onFailure { t ->
                            Log.e("HG_FATAL", "Parakeet hotwords reload failed", t)
                        }
                        if (BuildConfig.DEBUG) {
                            val ms = SystemClock.elapsedRealtime() - t0
                            Log.d(
                                LIVE_TAG,
                                "engine=${activeEngineName()} hotwordsReload loadMs=$ms hotwordsCount=$activeAsrHotwordsCount"
                            )
                        }
                    }
                }
            }
        }

        if (!ENABLE_ZIPFORMER_KWS) {
            kwsLock.withLock {
                runCatching { kwsStream?.release() }
                kwsStream = null
                runCatching { keywordSpotter?.release() }
                keywordSpotter = null
                kwsTokens = emptySet()
                bpePieceScores = emptyMap()
                kwsKeywordsCount = 0
                kwsNeedsPostCooldownReset = false
            }
            lastKwsLoadedSummary = "KWS_DISABLED reason=reclaim_ram_for_parakeet_mbs"
            if (BuildConfig.DEBUG) {
                Log.d(LIVE_TAG, lastKwsLoadedSummary)
            }
            HearGateRepository.update { it.copy(kwsReady = true, engineError = null) }
            return
        }

        try {
            val localKwsDir = ensureKwsFilesCopied(KWS_ASSET_FOLDER) ?: run {
                HearGateRepository.update {
                    it.copy(kwsReady = moonshineRecognizer != null, engineError = "KWS asset files missing")
                }
                return
            }
            kwsTokens = loadKwsTokenSet(File(localKwsDir, "tokens.txt"))
            bpePieceScores = loadSentencePieceScores(File(localKwsDir, "bpe.model"))

            val built = buildDynamicKwsFile(localKwsDir, entries)
            val keywordsFile = built.first
            val lineCnt = built.second

            if (keywordsFile == null || lineCnt == 0) {
                kwsLock.withLock {
                    runCatching { kwsStream?.release() }
                    kwsStream = null
                    runCatching { keywordSpotter?.release() }
                    keywordSpotter = null
                    kwsKeywordsCount = 0
                }
                lastKwsLoadedSummary = "KWS_LOADED count=0 lines=[]"
                if (BuildConfig.DEBUG) {
                    Log.d(LIVE_TAG, lastKwsLoadedSummary)
                }
                HearGateRepository.update { it.copy(kwsReady = true, engineError = null) }
                return
            }

            val modelCfg = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(localKwsDir, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                    decoder = File(localKwsDir, "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                    joiner = File(localKwsDir, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath
                ),
                tokens = File(localKwsDir, "tokens.txt").absolutePath,
                numThreads = KWS_NUM_THREADS,
                modelType = "zipformer2"
            )
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = PcmRingBuffer.SAMPLE_RATE, featureDim = 80),
                modelConfig = modelCfg,
                maxActivePaths = 4,
                keywordsFile = keywordsFile.absolutePath,
                keywordsScore = KWS_SCORE,
                keywordsThreshold = KWS_THRESHOLD,
                numTrailingBlanks = 1
            )
            val newSpotter = KeywordSpotter(assetManager = null, config = config)
            val newStream = newSpotter.createStream()

            kwsLock.withLock {
                runCatching { kwsStream?.release() }
                kwsStream = newStream
                runCatching { keywordSpotter?.release() }
                keywordSpotter = newSpotter
                kwsKeywordsCount = lineCnt
                kwsNeedsPostCooldownReset = false
            }

            val exactLinesList = keywordsFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            lastKwsLoadedSummary = "KWS_LOADED count=$lineCnt lines=[${exactLinesList.joinToString(" | ")}]"
            if (BuildConfig.DEBUG) {
                Log.d(LIVE_TAG, lastKwsLoadedSummary)
            }
            HearGateRepository.update { it.copy(kwsReady = true, engineError = null) }
        } catch (t: Throwable) {
            Log.e(TAG, "Parallel Zipformer KWS init failed", t)
            lastKwsLoadedSummary = "KWS_LOADED count=0 lines=[] error=${t.message ?: t::class.simpleName}"
            if (BuildConfig.DEBUG) {
                Log.e(LIVE_TAG, lastKwsLoadedSummary)
            }
            HearGateRepository.update {
                it.copy(kwsReady = moonshineRecognizer != null, engineError = "KWS: ${t.message ?: t::class.simpleName}")
            }
        }
    }

    fun logKwsLoadedStatus() {
        if (BuildConfig.DEBUG) {
            Log.d(LIVE_TAG, lastKwsLoadedSummary)
        }
    }

    private fun ensureKwsFilesCopied(assetDir: String): File? {
        val requiredFiles = listOf(
            "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "tokens.txt",
            "bpe.model",
            "keywords.txt"
        )
        val assetList = context.assets.list(assetDir)?.toSet().orEmpty()
        if (!requiredFiles.all { it in assetList }) {
            Log.e(TAG, "KWS assets missing in $assetDir: found=$assetList")
            return null
        }

        val targetDir = File(context.filesDir, KWS_LOCAL_DIR)
        if (!targetDir.exists()) targetDir.mkdirs()

        val versionCode = runCatching {
            val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
            PackageInfoCompat.getLongVersionCode(pkg)
        }.getOrDefault(1L)
        val expectedMarker = "$versionCode:$KWS_MARKER_SALT"
        val markerFile = File(targetDir, ".version_marker")
        val markerValid = markerFile.exists() && runCatching {
            markerFile.readText().trim() == expectedMarker
        }.getOrDefault(false)

        for (name in requiredFiles) {
            val outFile = File(targetDir, name)
            if (!markerValid || !outFile.exists() || outFile.length() == 0L) {
                context.assets.open("$assetDir/$name").use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
        if (!markerValid) {
            runCatching { markerFile.writeText(expectedMarker) }
        }
        return targetDir
    }

    private fun loadKwsTokenSet(tokensFile: File): Set<String> {
        if (!tokensFile.exists()) return emptySet()
        return tokensFile.readLines(Charsets.UTF_8)
            .mapNotNull { line ->
                line.substringBefore(' ').takeIf { tok ->
                    tok.isNotBlank() && !tok.startsWith("<") && tok != "\u2581"
                }
            }
            .toSet()
    }

    private fun loadSentencePieceScores(bpeFile: File): Map<String, Float> {
        if (!bpeFile.exists()) return emptyMap()
        val data = bpeFile.readBytes()
        val map = HashMap<String, Float>(512)
        var pos = 0
        while (pos < data.size) {
            val tag = data[pos++].toInt() and 0xFF
            if (tag != 0x0A) break
            var len = 0
            var shift = 0
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                len = len or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            if (pos + len > data.size) break
            val end = pos + len
            var sp = pos
            var piece: String? = null
            var score = 0f
            while (sp < end) {
                val stag = data[sp++].toInt() and 0xFF
                if (stag == 0x0A && sp < end) {
                    val slen = data[sp++].toInt() and 0xFF
                    if (sp + slen <= end) {
                        piece = String(data, sp, slen, Charsets.UTF_8)
                    }
                    sp += slen
                } else if (stag == 0x15 && sp + 4 <= end) {
                    score = ByteBuffer.wrap(data, sp, 4).order(ByteOrder.LITTLE_ENDIAN).float
                    sp += 4
                } else if ((stag and 7) == 0) {
                    while (sp < end && (data[sp++].toInt() and 0x80) != 0) {
                    }
                } else {
                    break
                }
            }
            if (piece != null && !piece.startsWith("<")) {
                map[piece] = score
            }
            pos = end
        }
        return map
    }

    private fun dpEncodeWord(word: String, vocab: Set<String>): List<String>? {
        if (word.isEmpty()) return null
        val s = "\u2581$word"
        val n = s.length
        val dpScore = FloatArray(n + 1) { -1e9f }
        val dpPrev = IntArray(n + 1) { -1 }
        dpScore[0] = 0f

        for (i in 0 until n) {
            if (dpScore[i] <= -1e8f) continue
            for (j in i + 1..n) {
                val sub = s.substring(i, j)
                if (sub == "\u2581" || !vocab.contains(sub)) continue
                val pieceScore = bpePieceScores[sub] ?: -1f
                val cand = dpScore[i] + pieceScore
                if (cand > dpScore[j]) {
                    dpScore[j] = cand
                    dpPrev[j] = i
                }
            }
        }

        if (dpPrev[n] == -1) return null
        val wordToks = mutableListOf<String>()
        var cur = n
        while (cur > 0) {
            val prev = dpPrev[cur]
            if (prev < 0) return null
            wordToks.add(s.substring(prev, cur))
            cur = prev
        }
        val ordered = wordToks.reversed()
        if (ordered.isEmpty()) return null
        val first = ordered[0]
        if (!first.startsWith("\u2581") || first.length < 2) return null
        if (ordered.any { it == "\u2581" || it == "<unk>" || it.startsWith("<") || !vocab.contains(it) }) {
            return null
        }
        return ordered
    }

    private fun tryFusedOnsetFallback(word: String, vocab: Set<String>): List<String>? {
        val swaps2 = listOf(
            "NI" to listOf("NE", "NEE", "NA", "NO"),
            "NU" to listOf("NO", "NA", "NE"),
            "NY" to listOf("NE", "NA", "NO"),
            "VE" to listOf("VI", "VA", "WE"),
            "VO" to listOf("WA", "VI", "VA"),
            "VU" to listOf("VA", "VI", "WO"),
            "VY" to listOf("VI", "VA"),
            "LU" to listOf("LO", "LA", "LE"),
            "LY" to listOf("LI", "LE", "LA"),
            "HY" to listOf("HI", "HE"),
            "JI" to listOf("JE", "JA", "JO"),
            "JY" to listOf("JA", "JE", "JO"),
            "YA" to listOf("YE", "YO"),
            "YI" to listOf("YE", "YO"),
            "YU" to listOf("YOU", "YO"),
            "DH" to listOf("DE", "DA", "DI", "DO", "TH"),
            "BH" to listOf("B"),
            "KH" to listOf("K"),
            "GH" to listOf("G"),
            "PH" to listOf("F", "P"),
            "ZH" to listOf("SH", "LA", "SA"),
            "ZI" to listOf("S", "SE"),
            "ZA" to listOf("SA"),
            "ZE" to listOf("SE"),
            "ZO" to listOf("SO"),
            "ZU" to listOf("SU")
        )
        for ((prefix, repls) in swaps2) {
            if (word.startsWith(prefix)) {
                val tail = word.removePrefix(prefix)
                for (r in repls) {
                    val encoded = dpEncodeWord(r + tail, vocab)
                    if (encoded != null) return encoded
                }
            }
        }
        val swaps1 = mapOf(
            'N' to listOf("NE", "NA", "NO"),
            'V' to listOf("VI", "VA", "W"),
            'D' to listOf("DE", "DA", "DI", "DO"),
            'H' to listOf("HE", "HA", "HI", "HO"),
            'J' to listOf("JA", "JE", "JO", "JU"),
            'L' to listOf("LA", "LE", "LI", "LO"),
            'M' to listOf("MA", "ME", "MI", "MO"),
            'R' to listOf("RA", "RE", "RI", "RO"),
            'Z' to listOf("S"),
            'X' to listOf("EX")
        )
        val singleRepls = swaps1[word[0]]
        if (singleRepls != null) {
            val tail = word.substring(1)
            for (r in singleRepls) {
                val encoded = dpEncodeWord(r + tail, vocab)
                if (encoded != null) return encoded
            }
        }
        return null
    }

    private fun encodePhraseToBpe(phraseUpper: String, vocab: Set<String>): String {
        val words = phraseUpper.trim().uppercase(Locale.US)
            .replace(Regex("[^A-Z' ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .split(' ')
            .filter { it.isNotEmpty() }
        if (words.isEmpty() || vocab.isEmpty()) return ""

        val outTokens = mutableListOf<String>()
        for (word in words) {
            val wordToks = dpEncodeWord(word, vocab) ?: tryFusedOnsetFallback(word, vocab) ?: return ""
            outTokens.addAll(wordToks)
        }
        if (outTokens.isEmpty() || outTokens.any { it == "\u2581" || it == "<unk>" || it.startsWith("<") || !vocab.contains(it) }) {
            return ""
        }
        return outTokens.joinToString(" ")
    }

    private fun generatePhoneticBpeVariants(nameUpper: String): List<String> {
        val clean = nameUpper.trim().uppercase(Locale.US).replace(Regex("[^A-Z]"), "")
        if (clean.length < 6) return emptyList()
        if (clean == "NIRANJAN") {
            return listOf("NIRENJIN", "NARANGAN", "NEERANJAN")
        }
        val candidates = linkedSetOf<String>()
        candidates += clean.replace("TH", "T").replace("DH", "D").replace("SH", "S").replace("AA", "A")
        if (clean.contains("I")) candidates += clean.replaceFirst("I", "EE")
        if (clean.contains("A")) candidates += clean.replaceFirst("A", "E")
        candidates.remove(clean)
        return candidates.filter { it.length >= 5 }.take(3)
    }

    private fun buildDynamicKwsFile(dir: File, entries: List<WordPoolEntry>): Pair<File?, Int> {
        val file = File(dir, "custom_keywords.txt")
        val lines = mutableListOf<String>()
        val seenBpe = hashSetOf<String>()

        fun tryEmit(phraseUpper: String, score: Float, threshold: Float, displayLabel: String) {
            val bpe = encodePhraseToBpe(phraseUpper, kwsTokens)
            if (bpe.isEmpty()) {
                if (BuildConfig.DEBUG) Log.w(LIVE_TAG, "Skipping KWS phrase '$phraseUpper' (unencodable in tokens.txt)")
                return
            }
            if (!seenBpe.add(bpe)) return
            val safeTag = displayLabel.trim().replace(Regex("\\s+"), "_").ifEmpty { "target" }
            lines.add("$bpe :${"%.2f".format(Locale.US, score)} #${"%.2f".format(Locale.US, threshold)} @$safeTag")
        }

        for (entry in entries) {
            val rawDisplay = entry.word.trim()
                .replace("@", "")
                .replace(":", "")
                .replace("#", "")
                .replace(Regex("\\s+"), " ")
                .trim()
            val cleanUpper = rawDisplay.uppercase(Locale.US)
                .replace(Regex("[^A-Z' ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleanUpper.isEmpty()) continue
            val phraseWords = cleanUpper.split(' ').filter { it.isNotEmpty() }
            if (phraseWords.isEmpty()) continue

            if (phraseWords.size >= 2 && phraseWords[0].lowercase(Locale.US) in VOCATIVE_ANCHORS) {
                // Multi-word "hey <name>": emit full phrase AND name token + phonetic variants
                tryEmit(cleanUpper, KWS_SCORE, KWS_THRESHOLD, rawDisplay)
                val remWords = phraseWords.drop(1)
                if (remWords.size == 1 && remWords[0].length >= 4) {
                    val nameUpper = remWords[0]
                    val nameDisplay = rawDisplay.split(Regex("\\s+")).drop(1).joinToString(" ").ifBlank { nameUpper }
                    tryEmit(nameUpper, KWS_SCORE, KWS_THRESHOLD, nameDisplay)
                    generatePhoneticBpeVariants(nameUpper).forEach { variantUpper ->
                        tryEmit(variantUpper, KWS_SCORE, KWS_THRESHOLD, nameDisplay)
                    }
                }
            } else {
                val letterLen = cleanUpper.replace(" ", "").length
                tryEmit(cleanUpper, KWS_SCORE, KWS_THRESHOLD, rawDisplay)
                if (phraseWords.size == 1 && letterLen >= 6) {
                    tryEmit("HEY $cleanUpper", KWS_SCORE, KWS_THRESHOLD, rawDisplay)
                    generatePhoneticBpeVariants(cleanUpper).forEach { variantUpper ->
                        tryEmit(variantUpper, KWS_SCORE, KWS_THRESHOLD, rawDisplay)
                    }
                }
            }
        }

        if (lines.isEmpty()) {
            file.writeText("")
            return null to 0
        }
        file.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        return file to lines.size
    }

    private fun getActiveWordPoolEntries(): List<WordPoolEntry> =
        HearGateRepository.getActiveSpeechTargets()

    fun processChunk(pcm: ShortArray, count: Int, startSampleIndex: Long) {
        if (count <= 0) return

        // Single normalization pass (Short -> Float in [-1, 1])
        var allZero = true
        val rawFloat = FloatArray(count) { i ->
            val s = pcm[i]
            if (s != 0.toShort()) allZero = false
            (s / 32768.0f).coerceIn(-1.0f, 1.0f)
        }
        diagIsZero = allZero
        var hpfFloat = FloatArray(0)

        try {
            val rms = computeRms(rawFloat)
            diagRms = rms

            // Branch 1 (Hazards): raw, pre-HPF, pre-NS 16 kHz PCM straight to dedicated YAMNet worker
            dispatchYamnetChunk(rawFloat.copyOf(), rms, startSampleIndex)

            val ringWriteStart = if (ringBuffer != null) {
                val idx = ringBuffer.currentSampleIndex()
                ringBuffer.write(pcm, count)
                idx
            } else {
                startSampleIndex
            }

            if (isMutedForReplay) {
                utteranceLock.withLock {
                    clearInProgressUtteranceLocked()
                }
                if (ENABLE_ZIPFORMER_KWS) {
                    resetKwsStreamNow()
                }
                speechFrontEnd.reset()
                vadLock.withLock { resetSileroVadLocked() }
                vadNeedsReset = false
                consecutiveYamnetSpeechWhileVadLow = 0
                onLiveVadSample(pcm, count, rms)
                return
            }

            if (isPocketMode) {
                utteranceLock.withLock {
                    if (inUtterance || utteranceSpeechSamples > 0 || preRollUtteranceLen > 0) {
                        clearInProgressUtteranceLocked()
                    }
                }
                diagVad = 0f
                onLiveVadSample(pcm, count, 0f)
                return
            }

            // Branch 2 (Speech): 80 Hz 2nd-order Butterworth HPF, zero software AGC
            hpfFloat = speechFrontEnd.process(rawFloat)
            val hpfFrameRms = computeRms(hpfFloat)

            if (ENABLE_ZIPFORMER_KWS) {
                feedParallelKws(hpfFloat, ringWriteStart, System.currentTimeMillis())
            }

            // Consume YAMNet-assisted VAD deaf-watchdog reset safely on the processChunk thread
            if (vadNeedsReset) {
                vadNeedsReset = false
                vadLock.withLock { resetSileroVadLocked() }
                speechFrontEnd.reset()
                diagVadHighSinceMs = 0L
                Log.w("HG_DIAG", "VAD_DEAF_RESET (YAMNet saw Speech>=0.65 while Silero stayed false)")
            }

            // Branch 2B: Silero VAD (fixed 3.0x preamp, threshold=0.32f); keep un-amplified hpfFloat for SNR gate & ASR
            val vadFloat = FloatArray(hpfFloat.size) { i ->
                (hpfFloat[i] * VAD_PREAMP_GAIN).coerceIn(-0.95f, 0.95f)
            }
            val vadSpeech = try {
                runSileroVad(vadFloat)
            } finally {
                Arrays.fill(vadFloat, 0f)
            }
            val vadScore = if (vadSpeech) 0.85f else (rms * 4f).coerceIn(0f, 0.35f)
            diagVad = vadScore

            // Rolling background noiseFloorRms (clamped ceiling + asymmetric EMA + frozen during baby cry/loud bursts)
            val nowMs = System.currentTimeMillis()
            if (!vadSpeech && !inUtterance && nowMs >= cryActiveUntilMs && hpfFrameRms in 0.0005f..NOISE_FLOOR_UPDATE_MAX_RMS) {
                val alpha = if (hpfFrameRms > noiseFloorRms) NOISE_FLOOR_ALPHA_UP else NOISE_FLOOR_ALPHA_DOWN
                val updated = ((1f - alpha) * noiseFloorRms + alpha * hpfFrameRms)
                    .coerceIn(NOISE_FLOOR_MIN, NOISE_FLOOR_MAX)
                noiseFloorRms = updated
                latestNoiseFloorRms = updated
                hasMeasuredNoiseFloor = true
            }

            // Stuck-high Silero VAD LSTM auto-reset (> 4 s continuous VAD high prevents deaf latch on music/noise)
            val elapsedCheckMs = SystemClock.elapsedRealtime()
            var forcedVadReset = false
            if (vadSpeech) {
                if (diagVadHighSinceMs == 0L) {
                    diagVadHighSinceMs = elapsedCheckMs
                } else if (elapsedCheckMs - diagVadHighSinceMs >= VAD_STUCK_HIGH_RESET_MS) {
                    forcedVadReset = true
                    diagVadHighSinceMs = 0L
                }
            } else {
                diagVadHighSinceMs = 0L
            }

            // Throttle stage0Frames StateFlow updates to ~2 Hz (16 chunks * 32 ms = 512 ms)
            uiRmsTick++
            pendingStage0Frames++
            if (uiRmsTick % 16 == 0) {
                val framesBatch = pendingStage0Frames
                pendingStage0Frames = 0L
                HearGateRepository.update {
                    it.copy(
                        stage0Frames = it.stage0Frames + framesBatch,
                        liveMicRms = (rms * 10f).coerceIn(0f, 1f),
                        liveConfidence = vadScore.coerceIn(0f, 1f)
                    )
                }
            }

            if (ringBuffer == null) {
                if (fallbackPreRoll.size >= PRE_ROLL_FALLBACK_CHUNKS) {
                    val removed = fallbackPreRoll.removeFirst()
                    Arrays.fill(removed, 0f)
                }
                fallbackPreRoll.addLast(hpfFloat.copyOf())
            }

            val wokeStateNow: Boolean
            utteranceLock.withLock {
                if (forcedVadReset) {
                    if (inUtterance && utteranceSpeechSamples >= MIN_SPEECH_SAMPLES_FOR_FINAL &&
                        lastTriggeredUtteranceId != currentUtteranceId
                    ) {
                        enqueueMoonshineUtteranceLocked(
                            speechSamples = utteranceSpeechSamples,
                            utteranceId = currentUtteranceId
                        )
                    }
                    clearInProgressUtteranceLocked()
                    vadLock.withLock { resetSileroVadLocked() }
                    speechFrontEnd.reset()
                    if (BuildConfig.DEBUG) {
                        Log.w("HG_DIAG", "VAD_STUCK_RESET (>4s high) cleared + reset LSTM state")
                    }
                    wokeStateNow = false
                } else {
                    // 1) Silence -> Speech transition: pull 450 ms (7,200 samples) HPF pre-roll
                    if (!wasVadSpeech && vadSpeech) {
                        currentUtteranceId++
                        inUtterance = true
                        midDecodeDispatched = false
                        utteranceSpeechSamples = 0
                        utteranceStartSample = ringWriteStart
                        load300MsPreRollLocked(ringWriteStart)
                        vadWakeCounter.incrementAndGet()
                        HearGateRepository.update { it.copy(stage1Wakes = it.stage1Wakes + 1) }
                    }

                    // 2) Active VAD speech frames (utterance buffer capped at 3.5 s = 56,000 samples total)
                    if (vadSpeech && inUtterance) {
                        appendSpeechFrameLocked(hpfFloat)

                        // Trigger one mid-utterance decode at 1.5 s (24,000 samples) if still speaking
                        if (!midDecodeDispatched &&
                            utteranceSpeechSamples >= MID_UTTERANCE_DECODE_SAMPLES &&
                            lastTriggeredUtteranceId != currentUtteranceId
                        ) {
                            midDecodeDispatched = true
                            enqueueMoonshineUtteranceLocked(
                                speechSamples = utteranceSpeechSamples,
                                utteranceId = currentUtteranceId
                            )
                        }

                        // Force-dispatch & reset when hitting 3.5 s cap so continuous speech never stalls decoding
                        if (preRollUtteranceLen + utteranceSpeechSamples >= MAX_UTTERANCE_SAMPLES) {
                            if (lastTriggeredUtteranceId != currentUtteranceId) {
                                enqueueMoonshineUtteranceLocked(
                                    speechSamples = utteranceSpeechSamples,
                                    utteranceId = currentUtteranceId
                                )
                            }
                            clearInProgressUtteranceLocked()
                        }
                    }

                    // 3) Speech -> Silence transition (after 600 ms VAD hangover): final decode
                    if (wasVadSpeech && !vadSpeech && inUtterance) {
                        inUtterance = false
                        if (utteranceSpeechSamples >= MIN_SPEECH_SAMPLES_FOR_FINAL &&
                            lastTriggeredUtteranceId != currentUtteranceId
                        ) {
                            enqueueMoonshineUtteranceLocked(
                                speechSamples = utteranceSpeechSamples,
                                utteranceId = currentUtteranceId
                            )
                        }
                        clearUtteranceBuffersLocked()
                    }

                    if (!forcedVadReset) {
                        wasVadSpeech = vadSpeech
                    }
                    wokeStateNow = inUtterance
                }
            }

            val elapsedNow = SystemClock.elapsedRealtime()
            if (BuildConfig.DEBUG && elapsedNow - lastLiveLogElapsedMs >= 1_000L) {
                lastLiveLogElapsedMs = elapsedNow
                Log.d(
                    LIVE_TAG,
                    "rms=${"%.4f".format(Locale.US, rms)} vad=$vadSpeech woken=$wokeStateNow"
                )
            }
        } finally {
            Arrays.fill(rawFloat, 0f)
            if (hpfFloat.isNotEmpty()) {
                Arrays.fill(hpfFloat, 0f)
            }
        }
    }

    private fun load300MsPreRollLocked(ringWriteStart: Long) {
        Arrays.fill(preRollUtteranceBuf, 0f)
        preRollUtteranceLen = 0

        if (ringBuffer != null) {
            val prePcm = ringBuffer.readPreRollBefore(
                endSampleIndexExclusive = ringWriteStart,
                sampleCount = PRE_ROLL_SAMPLES
            )
            val preRawFloat = FloatArray(prePcm.size)
            var preHpf = FloatArray(0)
            try {
                for (i in prePcm.indices) {
                    preRawFloat[i] = (prePcm[i] / 32768.0f).coerceIn(-1.0f, 1.0f)
                }
                preRollFrontEnd.reset()
                preHpf = preRollFrontEnd.process(preRawFloat)
                val copyLen = minOf(preHpf.size, preRollUtteranceBuf.size)
                System.arraycopy(preHpf, 0, preRollUtteranceBuf, 0, copyLen)
                preRollUtteranceLen = copyLen
            } finally {
                Arrays.fill(prePcm, 0.toShort())
                Arrays.fill(preRawFloat, 0f)
                if (preHpf.isNotEmpty()) Arrays.fill(preHpf, 0f)
            }
        } else {
            val available = fallbackPreRoll.dropLast(1)
            val totalAvail = available.sumOf { it.size }
            var offset = 0
            val skip = (totalAvail - preRollUtteranceBuf.size).coerceAtLeast(0)
            var skipped = 0
            for (ch in available) {
                for (s in ch) {
                    if (skipped < skip) {
                        skipped++
                    } else if (offset < preRollUtteranceBuf.size) {
                        preRollUtteranceBuf[offset++] = s
                    }
                }
            }
            preRollUtteranceLen = offset
        }
    }

    private fun appendSpeechFrameLocked(samples: FloatArray) {
        val maxSpeechCapacity = (MAX_UTTERANCE_SAMPLES - preRollUtteranceLen).coerceAtLeast(0)
        val space = (maxSpeechCapacity - utteranceSpeechSamples).coerceAtLeast(0)
        if (space > 0) {
            val toCopy = minOf(space, samples.size)
            System.arraycopy(samples, 0, speechUtteranceBuf, utteranceSpeechSamples, toCopy)
            utteranceSpeechSamples += toCopy
        }
    }

    private fun enqueueMoonshineUtteranceLocked(speechSamples: Int, utteranceId: Long) {
        if (isPocketMode) return
        val nowMs = System.currentTimeMillis()
        if ((nowMs - lastVoiceMatchTimeMs) < VOICE_TRIGGER_COOLDOWN_MS) return
        if (moonshineRecognizer == null && !(releasedDueToTrimMemory && allowLazyReload)) return
        val activeWords = getActiveWordPoolEntries()
        if (activeWords.isEmpty()) return

        val boundedCaptureTotal = minOf(preRollUtteranceLen + speechSamples, MAX_UTTERANCE_SAMPLES)
        val preCopy = minOf(preRollUtteranceLen, boundedCaptureTotal)
        val speechCopy = (boundedCaptureTotal - preCopy).coerceAtLeast(0)
        if (speechCopy <= 0) return

        val rawUtterance = FloatArray(boundedCaptureTotal)
        if (preCopy > 0) {
            System.arraycopy(preRollUtteranceBuf, 0, rawUtterance, 0, preCopy)
        }
        System.arraycopy(speechUtteranceBuf, 0, rawUtterance, preCopy, speechCopy)

        // Frame-RMS Adaptive SNR Gate: compute 90th-percentile 32 ms frame RMS of utterance
        val frameRmsList = ArrayList<Float>((rawUtterance.size / FRAME_RMS_SAMPLES) + 1)
        var fOff = 0
        while (fOff < rawUtterance.size) {
            val fEnd = minOf(fOff + FRAME_RMS_SAMPLES, rawUtterance.size)
            val fLen = fEnd - fOff
            if (fLen >= 128 || frameRmsList.isEmpty()) {
                var sumSq = 0f
                for (i in fOff until fEnd) {
                    val v = rawUtterance[i]
                    sumSq += v * v
                }
                frameRmsList.add(sqrt(sumSq / fLen.coerceAtLeast(1)))
            }
            fOff = fEnd
        }
        frameRmsList.sort()
        val p90Idx = ((frameRmsList.size - 1) * 0.90f).toInt().coerceIn(0, frameRmsList.lastIndex)
        val activeRms = frameRmsList[p90Idx]
        val floor = noiseFloorRms.coerceAtLeast(1e-4f)
        val snrRms = activeRms / floor
        val minRequiredRms = maxOf(SNR_MIN_ACTIVE_RMS, SNR_MIN_RATIO * noiseFloorRms)

        if (activeRms < minRequiredRms) {
            Arrays.fill(rawUtterance, 0f)
            if (BuildConfig.DEBUG) {
                Log.d(
                    LIVE_TAG,
                    "engine=${activeEngineName()} skipped=low_snr activeRms=${"%.4f".format(Locale.US, activeRms)} " +
                        "noiseFloor=${"%.4f".format(Locale.US, noiseFloorRms)} snrRms=${"%.2f".format(Locale.US, snrRms)}"
                )
            }
            return
        }

        var prePeak = 0f
        for (s in rawUtterance) {
            val a = abs(s)
            if (a > prePeak) prePeak = a
        }
        val p80Idx = ((frameRmsList.size - 1) * 0.80f).toInt().coerceIn(0, frameRmsList.lastIndex)
        val p80Rms = frameRmsList[p80Idx]
        val gain = if (p80Rms >= ASR_MIN_SAFETY_PEAK) {
            (ASR_TARGET_RMS / p80Rms).coerceIn(1.0f, ASR_RMS_MAX_GAIN)
        } else {
            0f
        }
        val normalized = normalizeUtteranceForAsr(rawUtterance)
        Arrays.fill(rawUtterance, 0f)
        if (normalized.isEmpty()) return

        // Append 400 ms (6,400 zeros) trailing silence padding AFTER peak normalization
        val padded = FloatArray(normalized.size + TRAILING_SILENCE_PAD_SAMPLES)
        System.arraycopy(normalized, 0, padded, 0, normalized.size)
        Arrays.fill(normalized, 0f)

        val speechMs = (speechCopy.toLong() * 1000L) / PcmRingBuffer.SAMPLE_RATE
        moonshineChannel.trySend(
            MoonshineJob(
                samples = padded,
                prePeak = prePeak,
                gain = gain,
                snrRms = snrRms,
                utteranceId = utteranceId,
                utteranceMs = speechMs,
                startSampleIndex = utteranceStartSample
            )
        )
    }

    private fun clearUtteranceBuffersLocked() {
        if (preRollUtteranceLen > 0) {
            Arrays.fill(preRollUtteranceBuf, 0, preRollUtteranceLen, 0f)
            preRollUtteranceLen = 0
        }
        val filled = minOf(utteranceSpeechSamples, speechUtteranceBuf.size)
        if (filled > 0) {
            Arrays.fill(speechUtteranceBuf, 0, filled, 0f)
        }
        utteranceSpeechSamples = 0
    }

    private fun clearInProgressUtteranceLocked() {
        wasVadSpeech = false
        inUtterance = false
        midDecodeDispatched = false
        diagVadHighSinceMs = 0L
        clearUtteranceBuffersLocked()
    }

    private fun processMoonshineJob(job: MoonshineJob) {
        if (isPocketMode) return
        if (lastTriggeredUtteranceId == job.utteranceId) return
        val activeWords = getActiveWordPoolEntries()
        if (activeWords.isEmpty()) return

        if (moonshineRecognizer == null && releasedDueToTrimMemory && allowLazyReload) {
            ensureMoonshineLoaded()
        }

        var transcript = ""
        var ranDecode = false
        var decodeMs = 0L

        moonshineLock.withLock {
            val rec = moonshineRecognizer
            if (rec != null) {
                ranDecode = true
                asrRunsCounter.incrementAndGet()
                val tDecode0 = SystemClock.elapsedRealtime()
                runCatching {
                    val stream = rec.createStream()
                    try {
                        stream.acceptWaveform(job.samples, PcmRingBuffer.SAMPLE_RATE)
                        rec.decode(stream)
                        transcript = rec.getResult(stream).text.trim()
                    } finally {
                        runCatching { stream.release() }
                    }
                }.onFailure { t ->
                    if (BuildConfig.DEBUG) Log.e(LIVE_TAG, "${activeEngineName()} decode exception", t)
                }
                decodeMs = SystemClock.elapsedRealtime() - tDecode0
                diagLastDecMs = decodeMs
            }
        }

        if (!ranDecode) return

        if (transcript.isNotEmpty()) {
            HearGateRepository.update { it.copy(lastHeardSpeechText = transcript) }
        }

        val state = HearGateRepository.state.value
        val entries = getActiveWordPoolEntries()
        if (entries.isEmpty()) return
        val ctxSnap = HearGateRepository.activeContextSnapshotRef.get()
        val baseMatch = evaluateStrictMatch(transcript, entries, state.phoneticAlias)
        val match = if (!baseMatch.matched && ctxSnap.phrases.isNotEmpty()) {
            val presetHit = matchContextPresetPhrase(transcript, ctxSnap.phrases)
            if (presetHit != null) {
                MatchOutcome(true, presetHit, "context_preset", 0.00f)
            } else {
                baseMatch
            }
        } else {
            baseMatch
        }
        val nowMs = System.currentTimeMillis()
        val cooldownOk = (nowMs - lastVoiceMatchTimeMs) >= VOICE_TRIGGER_COOLDOWN_MS
        val willTrigger = match.matched && cooldownOk && !isMutedForReplay

        if (BuildConfig.DEBUG) {
            val safeRaw = transcript.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')
            Log.d(
                LIVE_TAG,
                "engine=${activeEngineName()} decodeMs=$decodeMs durMs=${job.utteranceMs} " +
                    "snrRms=${"%.2f".format(Locale.US, job.snrRms)} phonDist=${"%.2f".format(Locale.US, match.score)} " +
                    "prePeak=${"%.4f".format(Locale.US, job.prePeak)} gain=${"%.2f".format(Locale.US, job.gain)} " +
                    "ASR_RAW=\"$safeRaw\" matched=${match.matched} reason=${match.reason}"
            )
        }

        if (willTrigger) {
            lastVoiceMatchTimeMs = nowMs
            lastTriggeredUtteranceId = job.utteranceId
            kwsNeedsPostCooldownReset = true
            val conf = if (match.reason == "phonetic") {
                (1.0f - match.score).coerceIn(0.85f, 0.99f)
            } else {
                0.96f
            }
            onTrigger(
                TriggerType.NAME,
                match.targetName,
                conf,
                job.startSampleIndex
            )
        }
    }

    private fun resetKwsStreamNow() {
        kwsLock.withLock {
            val spotter = keywordSpotter ?: return
            val stream = kwsStream ?: return
            runCatching { spotter.reset(stream) }
            kwsNeedsPostCooldownReset = false
        }
    }

    private fun feedParallelKws(hpfFloat: FloatArray, frameStartSample: Long, nowMs: Long) {
        if (hpfFloat.isEmpty()) return
        if ((nowMs - lastVoiceMatchTimeMs) < VOICE_TRIGGER_COOLDOWN_MS) {
            kwsNeedsPostCooldownReset = true
            return
        }

        val kwsFloat = FloatArray(hpfFloat.size) { i ->
            (hpfFloat[i] * KWS_FIXED_PREAMP_GAIN).coerceIn(-0.95f, 0.95f)
        }
        var hitTarget: String? = null
        try {
            kwsLock.withLock {
                val spotter = keywordSpotter ?: return
                val stream = kwsStream ?: return
                if (kwsNeedsPostCooldownReset) {
                    runCatching { spotter.reset(stream) }
                    kwsNeedsPostCooldownReset = false
                }
                stream.acceptWaveform(kwsFloat, PcmRingBuffer.SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                }
                val result = spotter.getResult(stream)
                if (result.keyword.isNotBlank()) {
                    hitTarget = result.keyword.replace("_", " ").trim()
                    runCatching { spotter.reset(stream) }
                    kwsNeedsPostCooldownReset = true
                }
            }
        } catch (t: Throwable) {
            if (BuildConfig.DEBUG) Log.e(LIVE_TAG, "Parallel KWS decode error", t)
        } finally {
            Arrays.fill(kwsFloat, 0f)
        }

        val target = hitTarget ?: return
        lastVoiceMatchTimeMs = nowMs
        val replayStartSample = utteranceLock.withLock {
            if (inUtterance) {
                lastTriggeredUtteranceId = currentUtteranceId
                utteranceStartSample
            } else {
                (frameStartSample - PcmRingBuffer.PRE_ROLL_SAMPLES).coerceAtLeast(0L)
            }
        }
        if (BuildConfig.DEBUG) {
            Log.d(LIVE_TAG, "KWS_HIT=\"$target\"")
        }
        HearGateRepository.update { it.copy(lastHeardSpeechText = "KWS: $target") }
        onTrigger(
            TriggerType.NAME,
            target,
            0.94f,
            replayStartSample
        )
    }

    private fun computeRms(samples: FloatArray): Float {
        var sum = 0f
        for (s in samples) sum += s * s
        return sqrt(sum / samples.size.coerceAtLeast(1))
    }

    private fun runSileroVad(samples: FloatArray): Boolean {
        return vadLock.withLock {
            val vad = sileroVad ?: return false
            try {
                vad.acceptWaveform(samples)
                val detected = vad.isSpeechDetected()
                while (!vad.empty()) {
                    vad.pop()
                }
                detected
            } catch (t: Throwable) {
                Log.w("HG_DIAG", "Silero VAD exception; scheduling reset: ${t.message}")
                runCatching { vad.clear() }
                runCatching { vad.reset() }
                false
            }
        }
    }

    private fun dispatchYamnetChunk(rawCopy: FloatArray, rms: Float, startSampleIndex: Long) {
        if (yamnetClassifier == null) {
            Arrays.fill(rawCopy, 0f)
            return
        }
        if (pendingYamnetChunks.get() >= 16) {
            Arrays.fill(rawCopy, 0f)
            return
        }
        pendingYamnetChunks.incrementAndGet()
        yamnetExecutor.execute {
            try {
                feedYamnetWorker(rawCopy, rms, startSampleIndex)
            } finally {
                Arrays.fill(rawCopy, 0f)
                pendingYamnetChunks.decrementAndGet()
            }
        }
    }

    private fun feedYamnetWorker(samples: FloatArray, rms: Float, startSampleIndex: Long) {
        val classifier = yamnetClassifier ?: return
        for (s in samples) {
            yamnetRing[yamnetRingPos] = s
            yamnetRingPos = (yamnetRingPos + 1) % YAMNET_WINDOW_SIZE
            if (yamnetSamplesFilled < YAMNET_WINDOW_SIZE) yamnetSamplesFilled++
            samplesSinceLastYamnet++
        }

        if (yamnetSamplesFilled >= YAMNET_WINDOW_SIZE && samplesSinceLastYamnet >= YAMNET_HOP_SIZE) {
            samplesSinceLastYamnet = 0
            if (rms > 0.008f) {
                classifyYamnetWindow(classifier, rms, startSampleIndex)
            }
        }
    }

    private fun classifyYamnetWindow(classifier: AudioClassifier, rms: Float, startSampleIndex: Long) {
        val state = HearGateRepository.state.value
        val ordered = FloatArray(YAMNET_WINDOW_SIZE)
        try {
            val firstPart = YAMNET_WINDOW_SIZE - yamnetRingPos
            System.arraycopy(yamnetRing, yamnetRingPos, ordered, 0, firstPart)
            if (yamnetRingPos > 0) {
                System.arraycopy(yamnetRing, 0, ordered, firstPart, yamnetRingPos)
            }

            if (rms in 0.008f..0.14f) {
                var peak = 0f
                for (s in ordered) {
                    val a = abs(s)
                    if (a > peak) peak = a
                }
                val gain = min(0.14f / rms, 0.85f / peak.coerceAtLeast(1e-4f)).coerceIn(1.0f, 3.0f)
                if (gain > 1.05f) {
                    for (i in ordered.indices) {
                        ordered[i] = (ordered[i] * gain).coerceIn(-0.95f, 0.95f)
                    }
                }
            }

            val tensorAudio = classifier.createInputTensorAudio()
            tensorAudio.load(ordered)
            val results = classifier.classify(tensorAudio)
            yamnetRunsCounter.incrementAndGet()
            val categories = results.firstOrNull()?.categories ?: return

            val top3 = categories.take(3).joinToString(", ") { "${it.label}:${"%.2f".format(it.score)}" }
            if (BuildConfig.DEBUG) Log.d(TAG, "YAMNet top3 (rms=${"%.4f".format(rms)}): $top3")
            categories.firstOrNull()?.let { top ->
                diagSedCls = top.label
                diagSedScore = top.score
                HearGateRepository.update { it.copy(lastYamnetTopLabel = "${top.label} (${"%.0f".format(top.score * 100)}%)") }
            }

            var speechScore = 0f
            for (cat in categories) {
                val label = cat.label.lowercase()
                if (label.contains("speech") || label.contains("conversation") || label == "narration, monologue") {
                    speechScore = maxOf(speechScore, cat.score)
                }
            }

            // YAMNet-assisted VAD deaf-watchdog: if loud clear speech persists 3 windows (~1.5s) while Silero stays low, reset LSTM
            if (!isMutedForReplay && speechScore >= 0.65f && rms >= 0.025f && diagVad < 0.5f) {
                consecutiveYamnetSpeechWhileVadLow++
                if (consecutiveYamnetSpeechWhileVadLow >= 3) {
                    consecutiveYamnetSpeechWhileVadLow = 0
                    vadNeedsReset = true
                }
            } else {
                consecutiveYamnetSpeechWhileVadLow = 0
            }

            var sirenMax = 0f
            var sirenSum = 0f
            var doorbellMax = 0f
            var doorbellSum = 0f
            var hornMax = 0f
            var hornSum = 0f
            var trainHornMax = 0f
            var trainHornSum = 0f
            var alarmMax = 0f
            var alarmSum = 0f
            var babyDogMax = 0f
            var babyDogSum = 0f
            var pureCryMax = 0f
            var pureCrySum = 0f

            for (cat in categories) {
                val label = cat.label.lowercase()
                when {
                    label.contains("siren") || label.contains("emergency vehicle") ||
                        label.contains("ambulance") || label.contains("police car") ||
                        label.contains("fire engine") -> {
                        sirenMax = maxOf(sirenMax, cat.score)
                        sirenSum += cat.score
                    }

                    label.contains("doorbell") || label.contains("ding-dong") ||
                        label == "knock" -> {
                        doorbellMax = maxOf(doorbellMax, cat.score)
                        doorbellSum += cat.score
                    }

                    (label.contains("horn") && !label.contains("french")) ||
                        label.contains("honk") || label.contains("car alarm") -> {
                        hornMax = maxOf(hornMax, cat.score)
                        hornSum += cat.score
                        if (label.contains("train horn") || label.contains("train whistle")) {
                            trainHornMax = maxOf(trainHornMax, cat.score)
                            trainHornSum += cat.score
                        }
                    }

                    label == "whistle" || label.contains("train whistle") || label.contains("train horn") -> {
                        trainHornMax = maxOf(trainHornMax, cat.score)
                        trainHornSum += cat.score
                    }

                    label.contains("alarm") || label.contains("smoke detector") ||
                        label.contains("telephone bell") || label.contains("buzzer") -> {
                        alarmMax = maxOf(alarmMax, cat.score)
                        alarmSum += cat.score
                    }

                    label.contains("baby cry") || label.contains("infant cry") ||
                        label.contains("crying") || label.contains("sobbing") ||
                        label.contains("whimper") -> {
                        pureCryMax = maxOf(pureCryMax, cat.score)
                        pureCrySum += cat.score
                    }

                    label == "bark" || label == "dog" -> {
                        babyDogMax = maxOf(babyDogMax, cat.score)
                        babyDogSum += cat.score
                    }
                }
            }
            diagCryScore = maxOf(pureCryMax, pureCrySum.coerceAtMost(1f))
            if (diagCryScore >= BABY_CRY_THRESHOLD) {
                cryActiveUntilMs = System.currentTimeMillis() + 4_000L
            }

            val effectiveSounds = HearGateRepository.getEffectiveActiveSounds()
            val useSiren = "siren" in effectiveSounds
            val useDoorbell = "doorbell" in effectiveSounds
            val useHorn = "horn" in effectiveSounds
            val useTrainHorn = "train_horn" in effectiveSounds
            val useAlarm = "alarm" in effectiveSounds
            val useBabyBark = "baby_cry" in effectiveSounds

            val suppressBySpeech = { targetMax: Float -> speechScore > 0.45f && targetMax < 0.35f }

            if (useSiren && rms >= 0.022f && (sirenMax >= 0.10f || sirenSum >= 0.14f) && !suppressBySpeech(sirenMax)) {
                consecutiveSirenHits++
                if (sirenMax >= 0.55f || consecutiveSirenHits >= 2) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "SIREN TRIGGERED (max=$sirenMax, sum=$sirenSum, hits=$consecutiveSirenHits)")
                    consecutiveSirenHits = 0
                    onTrigger(TriggerType.SIREN, "Siren / Emergency", maxOf(sirenMax, sirenSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveSirenHits = 0
            }

            if (useDoorbell && (doorbellMax >= 0.08f || doorbellSum >= 0.12f) && !suppressBySpeech(doorbellMax)) {
                consecutiveDoorbellHits++
                if (doorbellMax >= 0.55f || consecutiveDoorbellHits >= 2) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "DOORBELL TRIGGERED (max=$doorbellMax, sum=$doorbellSum, hits=$consecutiveDoorbellHits)")
                    consecutiveDoorbellHits = 0
                    onTrigger(TriggerType.DOORBELL, "Doorbell / Knock", maxOf(doorbellMax, doorbellSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveDoorbellHits = 0
            }

            if (useHorn && (hornMax >= 0.12f || hornSum >= 0.16f) && rms > 0.01f && !suppressBySpeech(hornMax)) {
                consecutiveHornHits++
                if (hornMax >= 0.55f || consecutiveHornHits >= 2) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "HORN TRIGGERED (max=$hornMax, sum=$hornSum, hits=$consecutiveHornHits)")
                    consecutiveHornHits = 0
                    onTrigger(TriggerType.HORN, "Vehicle Horn", maxOf(hornMax, hornSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveHornHits = 0
            }

            if (useTrainHorn && (trainHornMax >= 0.12f || trainHornSum >= 0.16f) && rms > 0.01f && !suppressBySpeech(trainHornMax)) {
                consecutiveTrainHornHits++
                if (trainHornMax >= 0.55f || consecutiveTrainHornHits >= 2) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "TRAIN HORN TRIGGERED (max=$trainHornMax, sum=$trainHornSum, hits=$consecutiveTrainHornHits)")
                    consecutiveTrainHornHits = 0
                    onTrigger(TriggerType.HORN, "Train Horn / Whistle", maxOf(trainHornMax, trainHornSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveTrainHornHits = 0
            }

            if (useAlarm && (alarmMax >= 0.12f || alarmSum >= 0.16f) && !suppressBySpeech(alarmMax)) {
                consecutiveAlarmHits++
                if (alarmMax >= 0.55f || consecutiveAlarmHits >= 2) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "ALARM TRIGGERED (max=$alarmMax, sum=$alarmSum, hits=$consecutiveAlarmHits)")
                    consecutiveAlarmHits = 0
                    onTrigger(TriggerType.ALARM, "Alarm / Beep", maxOf(alarmMax, alarmSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveAlarmHits = 0
            }

            // Baby Crying: decoupled from speech/music gating, aggregates ALL infant-cry classes,
            // immediate trigger on strong hit >= 0.48f OR 2 consecutive windows >= 0.30f, 3 s cooldown
            val cryScoreAgg = maxOf(pureCryMax, pureCrySum.coerceAtMost(1f))
            val nowYamMs = System.currentTimeMillis()
            if (BuildConfig.DEBUG && cryScoreAgg >= 0.25f) {
                Log.d(TAG, "BABY_CRY_SCORE max=${"%.2f".format(Locale.US, pureCryMax)} sum=${"%.2f".format(Locale.US, pureCrySum)} agg=${"%.2f".format(Locale.US, cryScoreAgg)} hits=${consecutiveBabyCryHits + if (cryScoreAgg >= BABY_CRY_THRESHOLD) 1 else 0}")
            }
            if (useBabyBark && cryScoreAgg >= BABY_CRY_THRESHOLD) {
                consecutiveBabyCryHits++
                if ((cryScoreAgg >= BABY_CRY_STRONG_SINGLE_HIT || consecutiveBabyCryHits >= 2) &&
                    (nowYamMs - lastBabyCryTriggerMs) >= BABY_CRY_TRIGGER_COOLDOWN_MS
                ) {
                    lastBabyCryTriggerMs = nowYamMs
                    consecutiveBabyCryHits = 0
                    if (BuildConfig.DEBUG) Log.d(TAG, "BABY_CRY TRIGGERED (max=$pureCryMax, sum=$pureCrySum, agg=$cryScoreAgg)")
                    onTrigger(TriggerType.BABY_OR_DOG, "Baby Crying", cryScoreAgg, startSampleIndex)
                }
            } else {
                consecutiveBabyCryHits = 0
            }

            if (useBabyBark && (babyDogMax >= 0.14f || babyDogSum >= 0.18f) && !suppressBySpeech(babyDogMax)) {
                consecutiveBabyDogHits++
                if (babyDogMax >= 0.55f || consecutiveBabyDogHits >= 2) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "DOG BARK TRIGGERED (max=$babyDogMax, sum=$babyDogSum, hits=$consecutiveBabyDogHits)")
                    consecutiveBabyDogHits = 0
                    onTrigger(TriggerType.BABY_OR_DOG, "Dog Bark", maxOf(babyDogMax, babyDogSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveBabyDogHits = 0
            }
        } catch (t: Throwable) {
            Log.e("HG_FATAL", "YAMNet classify error", t)
        } finally {
            Arrays.fill(ordered, 0f)
        }
    }

    fun release() {
        if (activeInstance === this) activeInstance = null
        releaseMoonshine()
        moonshineChannel.close()
        moonshineScope.cancel()
        moonshineDispatcher.close()
        kwsLock.withLock {
            runCatching { kwsStream?.release() }
            kwsStream = null
            runCatching { keywordSpotter?.release() }
            keywordSpotter = null
        }
        utteranceLock.withLock {
            clearInProgressUtteranceLocked()
        }
        speechFrontEnd.reset()
        preRollFrontEnd.reset()
        vadLock.withLock {
            runCatching { sileroVad?.release() }
            sileroVad = null
        }
        runCatching { yamnetClassifier?.close() }
        yamnetClassifier = null
        yamnetExecutor.shutdownNow()
    }
}
