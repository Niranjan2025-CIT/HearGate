package com.heargate.app.ml

import android.content.Context
import android.util.Log
import com.heargate.app.audio.FarFieldAudioFrontEnd
import com.heargate.app.audio.PcmRingBuffer
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.TriggerType
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.tensorflow.lite.task.audio.classifier.AudioClassifier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Low-Power, Compact-Footprint Speaker-Independent + Personalized Pipeline:
 * - Stage 0 (Always-On Low-Power Gate): RMS + Long-Range 28x DSP + Silero VAD (0.22 thr)
 * - Stage 1A (Word & Slang, Works for Any Caller's Voice + Long Range):
 *     1) Moonshine-Tiny Quantized (OfflineRecognizer) woken ONLY by Stage 0 speech (~0% idle battery)
 *     2) Compact 3.3M INT8 Zipformer KWS + Indian-English & Slang Phonetic Variants
 *     3) Multi-Voice MFCC-DTW Acoustic Matcher (trained on Indian-EN multi-voice word/slang bank)
 * - Stage 1B (Environmental Alerts): Continuous 50%-overlap sliding-window YAMNet on raw audio
 */
class DetectionPipeline(
    private val context: Context,
    private val onTrigger: (TriggerType, String, Float, Long) -> Unit,
    private val onLiveVadSample: (ShortArray, Int, Float) -> Unit = { _, _, _ -> }
) {
    companion object {
        private const val TAG = "HearGateML"
        private const val YAMNET_WINDOW_SIZE = 15_600 // ~0.975s at 16 kHz
        private const val YAMNET_HOP_SIZE = 7_800     // 50% overlap (~0.49s)
        private const val KWS_PREROLL_CHUNKS = 18     // ~576 ms pre-roll for far-away word onsets
        private const val VOICE_HANGOVER_MS = 1_600L
        private const val MAX_MOONSHINE_SAMPLES = 44_800 // 2.8s max rolling speech buffer
        private const val MOONSHINE_DECODE_INTERVAL_MS = 950L

        @Volatile
        var activeInstance: DetectionPipeline? = null

        val sharedAcousticMatcher = AcousticWordMatcher()

        private val COMMON_SLANG_PARTICLES = setOf(
            "HEY", "HI", "OY", "OI", "AE", "AY", "YO", "DA", "BRO", "THE", "LISTEN", "COME"
        )
    }

    private val farFieldFrontEnd = FarFieldAudioFrontEnd()

    private var sileroVad: Vad? = null
    private var yamnetClassifier: AudioClassifier? = null
    private var keywordSpotter: KeywordSpotter? = null
    private var kwsStream: OnlineStream? = null
    private var moonshineRecognizer: OfflineRecognizer? = null

    private val moonshineExecutor = Executors.newSingleThreadExecutor()
    private val moonshineBusy = AtomicBoolean(false)
    private val utteranceBuffer = FloatArray(MAX_MOONSHINE_SAMPLES)
    private var utteranceSize = 0
    private var lastMoonshineDecodeMs = 0L

    private var kwsTokens: Set<String> = emptySet()
    private var bpePieceScores: Map<String, Float> = emptyMap()

    private val yamnetRing = FloatArray(YAMNET_WINDOW_SIZE)
    private var yamnetRingPos = 0
    private var yamnetSamplesFilled = 0
    private var samplesSinceLastYamnet = 0

    private val voicePreRoll = ArrayDeque<FloatArray>(KWS_PREROLL_CHUNKS + 2)
    private val dtwPreRoll = ArrayDeque<FloatArray>(KWS_PREROLL_CHUNKS + 2)
    private var voiceLastActiveMs = 0L
    private var voiceIsWoken = false
    private var lastVoiceMatchTimeMs = 0L

    private var consecutiveSirenHits = 0
    private var consecutiveDoorbellHits = 0
    private var consecutiveHornHits = 0
    private var consecutiveAlarmHits = 0
    private var consecutiveBabyDogHits = 0
    private var uiRmsTick = 0

    @Volatile
    var isMutedForReplay: Boolean = false

    @Volatile
    private var isInitialized = false

    fun initialize() {
        if (isInitialized) return
        activeInstance = this
        farFieldFrontEnd.reset()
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
                    threshold = 0.22f,
                    minSilenceDuration = 0.28f,
                    minSpeechDuration = 0.04f,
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

    @Synchronized
    fun initSherpaKws() {
        initSherpaVoiceEngines()
    }

    @Synchronized
    fun initSherpaVoiceEngines() {
        try {
            // 1) Speaker-Independent Multi-Accent Moonshine-Tiny Quantized ASR (woken ONLY on VAD speech)
            if (moonshineRecognizer == null) {
                runCatching {
                    val msDir = ensureMoonshineFilesCopied()
                    if (msDir != null) {
                        val msConfig = OfflineRecognizerConfig(
                            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                            modelConfig = OfflineModelConfig(
                                moonshine = OfflineMoonshineModelConfig(
                                    encoder = File(msDir, "encoder_model.ort").absolutePath,
                                    mergedDecoder = File(msDir, "decoder_model_merged.ort").absolutePath
                                ),
                                tokens = File(msDir, "tokens.txt").absolutePath,
                                numThreads = 2,
                                debug = false
                            ),
                            decodingMethod = "greedy_search"
                        )
                        moonshineRecognizer = OfflineRecognizer(assetManager = null, config = msConfig)
                        Log.d(TAG, "Moonshine-Tiny Quantized ASR initialized cleanly")
                    }
                }.onFailure { t ->
                    Log.e(TAG, "Moonshine init failed", t)
                }
            }

            // 2) Fast Streaming 3.3M KeywordSpotter with Indian-English & Slang Phonetic Variants
            val kwsAssetDir = findKwsAssetDir() ?: run {
                HearGateRepository.update { it.copy(kwsReady = moonshineRecognizer != null, engineError = "Voice model files missing") }
                return
            }
            val localKwsDir = ensureKwsFilesCopied(kwsAssetDir)
            kwsTokens = loadTokenSet(File(localKwsDir, "tokens.txt"))
            bpePieceScores = loadSentencePieceScores(File(localKwsDir, "bpe.model"))

            val modelCfg = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(localKwsDir, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                    decoder = File(localKwsDir, "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                    joiner = File(localKwsDir, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath
                ),
                tokens = File(localKwsDir, "tokens.txt").absolutePath,
                numThreads = 2,
                modelType = "zipformer2"
            )

            val keywordsFile = buildDynamicKeywordsFile(localKwsDir)
            Log.d(TAG, "Generated Indian-EN & Slang keywords.txt:\n${keywordsFile.readText()}")

            val state = HearGateRepository.state.value
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = modelCfg,
                maxActivePaths = 4,
                keywordsFile = keywordsFile.absolutePath,
                keywordsScore = state.kwsBoost,
                keywordsThreshold = state.kwsThreshold,
                numTrailingBlanks = 0
            )
            kwsStream?.release()
            kwsStream = null
            keywordSpotter?.release()
            keywordSpotter = KeywordSpotter(assetManager = null, config = config)
            kwsStream = keywordSpotter?.createStream()
            HearGateRepository.update { it.copy(kwsReady = true) }
        } catch (t: Throwable) {
            Log.e(TAG, "Sherpa voice init failed", t)
            HearGateRepository.update {
                it.copy(kwsReady = false, engineError = "Voice AI: ${t.message ?: t::class.simpleName}")
            }
        }
    }

    private fun ensureMoonshineFilesCopied(): File? {
        val assetSubDir = "models/moonshine-tiny-en"
        val available = context.assets.list(assetSubDir) ?: return null
        if (!available.contains("encoder_model.ort") || !available.contains("decoder_model_merged.ort")) {
            return null
        }
        val targetDir = File(context.filesDir, "moonshine_tiny_en")
        if (!targetDir.exists()) targetDir.mkdirs()
        runCatching { File(context.filesDir, "asr_en_20m").deleteRecursively() }

        val files = listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt")
        for (name in files) {
            val outFile = File(targetDir, name)
            if (!outFile.exists() || outFile.length() == 0L) {
                context.assets.open("$assetSubDir/$name").use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        return targetDir
    }

    /**
     * Evaluates a boosted 16 kHz speech clip using Moonshine-Tiny Quantized ASR in RAM
     * (reusing active instance when service is running to avoid duplicating weights).
     */
    fun transcribeBoostedClip(boostedFloat: FloatArray): Pair<String, Boolean> {
        return transcribeBoostedClips(listOf(boostedFloat)).firstOrNull() ?: Pair("", false)
    }

    /**
     * Batch-evaluates multiple boosted 16 kHz speech clips using a single Moonshine-Tiny instance in RAM.
     */
    fun transcribeBoostedClips(clips: List<FloatArray>): List<Pair<String, Boolean>> {
        if (clips.isEmpty()) return emptyList()
        val sharedRec = activeInstance?.moonshineRecognizer
        var ownRec: OfflineRecognizer? = null
        return try {
            val rec = if (sharedRec != null) {
                sharedRec
            } else {
                val msDir = ensureMoonshineFilesCopied() ?: return clips.map { Pair("", false) }
                val cfg = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        moonshine = OfflineMoonshineModelConfig(
                            encoder = File(msDir, "encoder_model.ort").absolutePath,
                            mergedDecoder = File(msDir, "decoder_model_merged.ort").absolutePath
                        ),
                        tokens = File(msDir, "tokens.txt").absolutePath,
                        numThreads = 2,
                        debug = false
                    ),
                    decodingMethod = "greedy_search"
                )
                OfflineRecognizer(assetManager = null, config = cfg).also { ownRec = it }
            }

            clips.map { clip ->
                val stream = rec.createStream()
                stream.acceptWaveform(clip, PcmRingBuffer.SAMPLE_RATE)
                rec.decode(stream)
                val heard = rec.getResult(stream).text.trim()
                stream.release()
                Log.d(TAG, "Moonshine training clip heard: '$heard'")
                val matched = findFuzzyKeywordMatch(heard) != null
                Pair(heard, matched)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "transcribeBoostedClips error", t)
            clips.map { Pair("", false) }
        } finally {
            runCatching { ownRec?.release() }
        }
    }

    private fun findKwsAssetDir(): String? {
        val list = context.assets.list("models") ?: return null
        val folder = list.firstOrNull { it.startsWith("sherpa-onnx-kws") } ?: return null
        return "models/$folder"
    }

    private fun ensureKwsFilesCopied(assetDir: String): File {
        val targetDir = File(context.filesDir, "kws_model")
        if (!targetDir.exists()) targetDir.mkdirs()

        val requiredFiles = listOf(
            "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "tokens.txt",
            "bpe.model",
            "keywords.txt"
        )
        for (name in requiredFiles) {
            val outFile = File(targetDir, name)
            if (!outFile.exists() || outFile.length() == 0L) {
                context.assets.open("$assetDir/$name").use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
        return targetDir
    }

    private fun loadTokenSet(tokensFile: File): Set<String> {
        if (!tokensFile.exists()) return emptySet()
        return tokensFile.readLines()
            .mapNotNull { line -> line.substringBefore(' ').takeIf { it.isNotBlank() && !it.startsWith("<") } }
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

    /**
     * Generates realistic Indian-English phonetic spellings & broken-word core variants
     * so US-trained Zipformer KWS recognizes Indian pronunciations (e.g. Niran -> Neeran, Near An, Neron).
     */
    private fun generateIndianEnglishVariants(phrase: String): List<String> {
        val clean = phrase.trim().uppercase().replace(Regex("[^A-Z' ]"), " ").replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return emptyList()
        val variants = linkedSetOf(clean)

        val words = clean.split(" ")
        val lastWord = words.last()
        if (lastWord.length >= 4) {
            // Common Indian-English vowel & consonant realizations
            variants.add(lastWord.replace("I", "EE"))
            variants.add(lastWord.replace("I", "EA"))
            variants.add(lastWord.replace("A", "AA"))
            variants.add(lastWord.replace("TH", "T").replace("DH", "D"))
            variants.add(lastWord.replace("V", "W"))
            variants.add(lastWord.replace("W", "V"))
            variants.add(lastWord.replace("PH", "F"))
            variants.add(lastWord.replace("SH", "S"))
            if (lastWord.endsWith("AN")) variants.add(lastWord.dropLast(2) + "ON")
            if (lastWord.endsWith("AN")) variants.add(lastWord.dropLast(2) + "EN")
            if (lastWord.endsWith("AM")) variants.add(lastWord.dropLast(2) + "UM")
            // Stressed core stem for broken far-field calls (at least 4 letters)
            if (lastWord.length >= 5) {
                variants.add(lastWord.dropLast(1))
            }
        }
        return variants.filter { it.length >= 3 }.take(8)
    }

    private fun encodePhraseToBpe(
        phrase: String,
        vocab: Set<String>,
        withLeadingSpace: Boolean = true
    ): String {
        val sanitized = phrase.trim().uppercase().replace(Regex("[^A-Z' ]"), " ")
        val words = sanitized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || vocab.isEmpty()) return ""

        val outTokens = mutableListOf<String>()
        for ((idx, word) in words.withIndex()) {
            val s = if (idx > 0 || withLeadingSpace) "\u2581$word" else word
            val n = s.length
            val dpScore = FloatArray(n + 1) { -1e9f }
            val dpPrev = IntArray(n + 1) { -1 }
            dpScore[0] = 0f

            for (i in 0 until n) {
                if (dpScore[i] <= -1e8f) continue
                for (j in i + 1..n) {
                    val sub = s.substring(i, j)
                    if (!vocab.contains(sub)) continue
                    val pieceScore = bpePieceScores[sub] ?: -1f
                    val cand = dpScore[i] + pieceScore
                    if (cand > dpScore[j]) {
                        dpScore[j] = cand
                        dpPrev[j] = i
                    }
                }
            }

            if (dpPrev[n] != -1) {
                val wordToks = mutableListOf<String>()
                var cur = n
                while (cur > 0) {
                    val prev = dpPrev[cur]
                    if (prev < 0) break
                    wordToks.add(s.substring(prev, cur))
                    cur = prev
                }
                outTokens.addAll(wordToks.reversed())
            } else {
                for (ch in s) {
                    val tok = ch.toString()
                    if (vocab.contains(tok)) outTokens.add(tok)
                }
            }
        }
        return outTokens.filter { vocab.contains(it) }.joinToString(" ")
    }

    private fun buildDynamicKeywordsFile(dir: File): File {
        val state = HearGateRepository.state.value
        val file = File(dir, "custom_keywords.txt")
        val lines = mutableListOf<String>()
        val slangItems = state.phoneticAlias.split(',', ';', '|', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val basePhrases = state.customKeywords + slangItems + state.learnedPhoneticAliases

        val expanded = linkedMapOf<String, String>() // variant -> displayTag
        for (phrase in basePhrases.distinct()) {
            val clean = phrase.trim().replace("@", "").replace(":", "").replace("#", "")
            if (clean.isEmpty()) continue
            val displayTag = clean.replace(Regex("\\s+"), "_")
            for (variant in generateIndianEnglishVariants(clean)) {
                expanded.putIfAbsent(variant, displayTag)
            }
        }

        for ((variant, displayTag) in expanded) {
            val bpe = encodePhraseToBpe(variant, kwsTokens, withLeadingSpace = true)
            if (bpe.isNotBlank()) {
                lines.add("$bpe :${state.kwsBoost} #${state.kwsThreshold} @$displayTag")
            }
        }
        // Also emit an un-spaced core variant for each base keyword to catch merged/broken far calls
        for (kw in state.customKeywords) {
            val core = kw.trim().uppercase().replace(Regex("[^A-Z ]"), " ")
                .split(Regex("\\s+")).lastOrNull().orEmpty()
            if (core.length >= 4) {
                val unspacedBpe = encodePhraseToBpe(core, kwsTokens, withLeadingSpace = false)
                if (unspacedBpe.isNotBlank()) {
                    lines.add("$unspacedBpe :${state.kwsBoost} #${state.kwsThreshold} @${kw.trim().replace(Regex("\\s+"), "_")}")
                }
            }
        }
        if (lines.isEmpty()) {
            val fallback = encodePhraseToBpe("HELLO", kwsTokens)
            if (fallback.isNotBlank()) {
                lines.add("$fallback :2.0 #0.14 @Hello")
            } else {
                lines.add("\u2581HE LL O \u2581WORLD")
            }
        }
        file.writeText(lines.joinToString("\n"))
        return file
    }

    fun processChunk(pcm: ShortArray, count: Int, startSampleIndex: Long) {
        if (count <= 0) return

        val rawFloat = FloatArray(count) { i -> pcm[i] / 32768.0f }
        val rawRms = computeRms(rawFloat)

        // Clean linear 180 Hz HPF for MFCC-DTW (no AGC pumping/clipping) + Peak-Safe AGC for VAD/KWS/ASR
        val hpfFloat = farFieldFrontEnd.processHpfOnly(rawFloat)
        val boostedFloat = farFieldFrontEnd.process(rawFloat)
        val boostedRms = computeRms(boostedFloat)

        val vadSpeech = runSileroVad(boostedFloat)
        val vadScore = if (vadSpeech) 0.85f else (boostedRms * 4f).coerceIn(0f, 0.35f)

        uiRmsTick++
        if (uiRmsTick % 3 == 0) {
            HearGateRepository.update {
                it.copy(
                    liveMicRms = maxOf(rawRms * 10f, boostedRms * 3f).coerceIn(0f, 1f),
                    liveConfidence = vadScore.coerceIn(0f, 1f)
                )
            }
        }

        if (isMutedForReplay) {
            onLiveVadSample(pcm, count, vadScore)
            return
        }

        HearGateRepository.update { it.copy(stage0Frames = it.stage0Frames + 1) }

        if (voicePreRoll.size >= KWS_PREROLL_CHUNKS) {
            voicePreRoll.removeFirst()
        }
        voicePreRoll.addLast(boostedFloat)
        if (dtwPreRoll.size >= KWS_PREROLL_CHUNKS) {
            dtwPreRoll.removeFirst()
        }
        dtwPreRoll.addLast(hpfFloat)

        // Stage 1B (YAMNet): continuous sliding window on raw unfiltered audio
        feedYamnetContinuous(rawFloat, rawRms, startSampleIndex)

        // Stage 1A (Speaker-Independent Moonshine + Indian-EN KWS + Multi-Voice DTW): long-range gate
        val nowMs = System.currentTimeMillis()
        val noiseFloor = farFieldFrontEnd.currentNoiseFloorRms()
        val speechActive = vadSpeech || rawRms > maxOf(noiseFloor * 1.25f, 0.0018f)
        if (speechActive) {
            if (!voiceIsWoken) {
                voiceIsWoken = true
                utteranceSize = 0
                lastMoonshineDecodeMs = nowMs
                HearGateRepository.update { it.copy(stage1Wakes = it.stage1Wakes + 1) }
                for (i in 0 until voicePreRoll.size - 1) {
                    val pre = voicePreRoll[i]
                    kwsStream?.acceptWaveform(pre, PcmRingBuffer.SAMPLE_RATE)
                    appendToUtteranceBuffer(pre)
                }
                for (i in 0 until dtwPreRoll.size - 1) {
                    sharedAcousticMatcher.feedAndCheckMatch(dtwPreRoll[i])
                }
            }
            voiceLastActiveMs = nowMs
        }

        if (voiceIsWoken) {
            runVoiceEngines(boostedFloat, hpfFloat, startSampleIndex, vadSpeech, vadScore)
            if (nowMs - voiceLastActiveMs > VOICE_HANGOVER_MS) {
                voiceIsWoken = false
                flushAndResetVoiceStreams(startSampleIndex, vadScore)
                sharedAcousticMatcher.resetLiveStream()
                utteranceSize = 0
            }
        }
    }

    private fun appendToUtteranceBuffer(chunk: FloatArray) {
        if (chunk.isEmpty()) return
        if (utteranceSize + chunk.size > MAX_MOONSHINE_SAMPLES) {
            val overflow = utteranceSize + chunk.size - MAX_MOONSHINE_SAMPLES
            val keep = utteranceSize - overflow
            if (keep > 0) {
                System.arraycopy(utteranceBuffer, overflow, utteranceBuffer, 0, keep)
                utteranceSize = keep
            } else {
                utteranceSize = 0
            }
        }
        val toCopy = chunk.size.coerceAtMost(MAX_MOONSHINE_SAMPLES - utteranceSize)
        System.arraycopy(chunk, 0, utteranceBuffer, utteranceSize, toCopy)
        utteranceSize += toCopy
    }

    private fun computeRms(samples: FloatArray): Float {
        var sum = 0f
        for (s in samples) sum += s * s
        return sqrt(sum / samples.size.coerceAtLeast(1))
    }

    private fun runSileroVad(samples: FloatArray): Boolean {
        val vad = sileroVad ?: return true
        return try {
            vad.acceptWaveform(samples)
            val detected = vad.isSpeechDetected()
            while (!vad.empty()) {
                vad.pop()
            }
            detected
        } catch (_: Throwable) {
            true
        }
    }

    private fun runVoiceEngines(
        boostedSamples: FloatArray,
        hpfSamples: FloatArray,
        startSampleIndex: Long,
        vadSpeech: Boolean,
        vadScore: Float
    ) {
        val now = System.currentTimeMillis()
        appendToUtteranceBuffer(boostedSamples)

        // 1) Multi-Voice MFCC-DTW Matcher (trained across diverse voices on word & slang)
        if (sharedAcousticMatcher.templateCount() > 0) {
            val dtwMatch = sharedAcousticMatcher.feedAndCheckMatch(hpfSamples)
            if (dtwMatch != null && (vadSpeech || vadScore > 0.10f) && now - lastVoiceMatchTimeMs > 5_000L) {
                lastVoiceMatchTimeMs = now
                val conf = (1.0f - dtwMatch.second).coerceIn(0.6f, 0.99f)
                Log.d(TAG, "ACOUSTIC DTW MATCH: '${dtwMatch.first}' dist=${"%.3f".format(dtwMatch.second)}")
                sharedAcousticMatcher.resetLiveStream()
                utteranceSize = 0
                voiceIsWoken = false
                onTrigger(TriggerType.NAME, dtwMatch.first, conf, startSampleIndex)
                return
            }
        }

        // 2) Sherpa-ONNX 3.3M Streaming KWS (fast direct wake trigger)
        val spotter = keywordSpotter
        val kStream = kwsStream
        if (spotter != null && kStream != null) {
            try {
                kStream.acceptWaveform(boostedSamples, PcmRingBuffer.SAMPLE_RATE)
                while (spotter.isReady(kStream)) {
                    spotter.decode(kStream)
                }
                val result = spotter.getResult(kStream)
                if (result.keyword.isNotBlank()) {
                    lastVoiceMatchTimeMs = now
                    Log.d(TAG, "KWS MATCHED: '${result.keyword}'")
                    kStream.release()
                    kwsStream = spotter.createStream()
                    utteranceSize = 0
                    voiceIsWoken = false
                    val readable = result.keyword.replace("_", " ")
                    onTrigger(TriggerType.NAME, readable, maxOf(vadScore, 0.85f), startSampleIndex)
                    return
                }
            } catch (_: Throwable) {
            }
        }

        // 3) Speaker-Independent Moonshine-Tiny Quantized ASR (periodic async decode during speech)
        if (moonshineRecognizer != null &&
            utteranceSize >= 8_000 &&
            now - lastMoonshineDecodeMs >= MOONSHINE_DECODE_INTERVAL_MS &&
            now - lastVoiceMatchTimeMs > 5_000L
        ) {
            lastMoonshineDecodeMs = now
            dispatchMoonshineDecode(utteranceBuffer.copyOf(utteranceSize), startSampleIndex)
        }
    }

    private fun dispatchMoonshineDecode(clip: FloatArray, startSampleIndex: Long) {
        val rec = moonshineRecognizer ?: return
        if (!moonshineBusy.compareAndSet(false, true)) return
        moonshineExecutor.execute {
            try {
                val stream = rec.createStream()
                stream.acceptWaveform(clip, PcmRingBuffer.SAMPLE_RATE)
                rec.decode(stream)
                val heard = rec.getResult(stream).text.trim()
                stream.release()
                if (heard.isNotEmpty()) {
                    Log.d(TAG, "Moonshine heard: '$heard'")
                    HearGateRepository.update { it.copy(lastHeardSpeechText = heard) }
                    val matchedTarget = findFuzzyKeywordMatch(heard)
                    val now = System.currentTimeMillis()
                    if (matchedTarget != null && now - lastVoiceMatchTimeMs > 5_000L) {
                        lastVoiceMatchTimeMs = now
                        Log.d(TAG, "MOONSHINE WORD/SLANG MATCH '$heard' -> '$matchedTarget'")
                        utteranceSize = 0
                        voiceIsWoken = false
                        onTrigger(TriggerType.NAME, matchedTarget, 0.90f, startSampleIndex)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Moonshine decode error", t)
            } finally {
                moonshineBusy.set(false)
            }
        }
    }

    private fun flushAndResetVoiceStreams(startSampleIndex: Long, vadScore: Float) {
        val spotter = keywordSpotter
        val kStream = kwsStream
        if (spotter != null && kStream != null) {
            runCatching {
                kStream.inputFinished()
                while (spotter.isReady(kStream)) {
                    spotter.decode(kStream)
                }
                val finalRes = spotter.getResult(kStream)
                if (finalRes.keyword.isNotBlank()) {
                    Log.d(TAG, "KWS FLUSH MATCHED: '${finalRes.keyword}'")
                    val readable = finalRes.keyword.replace("_", " ")
                    onTrigger(TriggerType.NAME, readable, maxOf(vadScore, 0.85f), startSampleIndex)
                }
                kStream.release()
                kwsStream = spotter.createStream()
            }
        }

        if (moonshineRecognizer != null && utteranceSize >= 5_600) {
            val now = System.currentTimeMillis()
            if (now - lastVoiceMatchTimeMs > 5_000L) {
                dispatchMoonshineDecode(utteranceBuffer.copyOf(utteranceSize), startSampleIndex)
            }
        }
    }

    private fun findFuzzyKeywordMatch(heardText: String): String? {
        val state = HearGateRepository.state.value
        val heardClean = heardText.uppercase().replace(Regex("[^A-Z ]"), " ").trim()
        if (heardClean.length < 2) return null

        val heardWords = heardClean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val candidates = mutableListOf<String>()
        candidates.addAll(heardWords)
        for (i in 0 until heardWords.size - 1) {
            candidates.add(heardWords[i] + heardWords[i + 1])
        }
        candidates.add(heardClean.replace(" ", ""))

        val slangTargets = state.phoneticAlias.split(',', ';', '|', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val targets = (state.customKeywords + slangTargets).distinct()

        val learned = state.learnedPhoneticAliases.map { it.uppercase().replace(Regex("[^A-Z]"), "") }
            .filter { it.length >= 3 }

        for (target in targets) {
            val targetWords = target.uppercase().replace(Regex("[^A-Z ]"), " ").trim()
                .split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (targetWords.isEmpty()) continue
            val targetJoined = targetWords.joinToString("")
            val primaryCore = targetWords.firstOrNull { it.length >= 3 && it !in COMMON_SLANG_PARTICLES }
                ?: targetWords.last()
            val primarySkel = indianPhoneticSkeleton(primaryCore)

            if (targetJoined.length >= 3 && candidates.any { it == targetJoined || it.contains(targetJoined) }) {
                return target
            }

            for (alias in learned) {
                if (candidates.any {
                        it == alias ||
                            (alias.length >= 4 && (it.contains(alias) || levenshtein(it, alias) <= 1))
                    }
                ) {
                    return target
                }
            }

            for (cand in candidates) {
                if (cand.length < 3) continue
                if (cand == primaryCore) return target
                if (primaryCore.length >= 4 && cand.contains(primaryCore)) return target

                // Broken-word core substring match (e.g. "NIRA" / "IRAN" from "NIRAN")
                if (primaryCore.length >= 5 && cand.length >= 4 &&
                    (primaryCore.startsWith(cand) || primaryCore.endsWith(cand))
                ) {
                    return target
                }

                val maxEdits = if (primaryCore.length >= 6) 2 else 1
                if (abs(cand.length - primaryCore.length) <= maxEdits &&
                    levenshtein(cand, primaryCore) <= maxEdits
                ) {
                    return target
                }

                val candSkel = indianPhoneticSkeleton(cand)
                if (primarySkel.length >= 3 && candSkel.isNotEmpty()) {
                    val distSkel = levenshtein(candSkel, primarySkel)
                    val sameHead = primarySkel.first() == candSkel.first()
                    val sameTail = primarySkel.last() == candSkel.last()
                    val skelMatch = if (primarySkel.length >= 4) {
                        candSkel == primarySkel || (distSkel <= 1 && (sameHead || sameTail))
                    } else {
                        (candSkel == primarySkel && sameHead && sameTail) ||
                            (distSkel <= 1 && sameHead && sameTail && cand.length >= 4)
                    }
                    if (skelMatch && cand !in setOf("NEITHER", "EITHER", "NEON", "NEAR", "NEVER", "NURSE", "NEURON", "WARREN", "MORNING")) {
                        return target
                    }
                }
            }
        }
        return null
    }

    /**
     * Indian-English phonetic skeleton: collapses dental/retroflex (TH/T, DH/D),
     * labiodental (V/W, PH/F), sibilants (SH/S, Z/J), and medial vowels.
     */
    private fun indianPhoneticSkeleton(word: String): String {
        val w = word.uppercase()
            .replace("PH", "F")
            .replace("BH", "B")
            .replace("GH", "G")
            .replace("KH", "K")
            .replace("TH", "T")
            .replace("DH", "D")
            .replace("SH", "S")
            .replace("CH", "C")
            .replace("KN", "N")
            .replace("W", "V")
            .replace("Z", "J")
            .replace("CK", "K")
            .replace("EE", "I")
            .replace("EA", "I")
            .replace("AA", "A")
            .replace("OO", "U")
        if (w.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append(w[0])
        for (i in 1 until w.length) {
            val c = w[i]
            if (c != 'A' && c != 'E' && c != 'I' && c != 'O' && c != 'U' && c != 'H' && c != 'Y') {
                if (sb.last() != c) sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = i - 1
            dp[0] = i
            for (j in 1..b.length) {
                val cur = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = min(min(dp[j] + 1, dp[j - 1] + 1), prev + cost)
                prev = cur
            }
        }
        return dp[b.length]
    }

    private fun feedYamnetContinuous(samples: FloatArray, rms: Float, startSampleIndex: Long) {
        val classifier = yamnetClassifier ?: return
        for (s in samples) {
            yamnetRing[yamnetRingPos] = s
            yamnetRingPos = (yamnetRingPos + 1) % YAMNET_WINDOW_SIZE
            if (yamnetSamplesFilled < YAMNET_WINDOW_SIZE) yamnetSamplesFilled++
            samplesSinceLastYamnet++
        }

        if (yamnetSamplesFilled >= YAMNET_WINDOW_SIZE && samplesSinceLastYamnet >= YAMNET_HOP_SIZE) {
            samplesSinceLastYamnet = 0
            if (rms > 0.003f) {
                classifyYamnetWindow(classifier, rms, startSampleIndex)
            }
        }
    }

    private fun classifyYamnetWindow(classifier: AudioClassifier, rms: Float, startSampleIndex: Long) {
        val state = HearGateRepository.state.value
        try {
            val ordered = FloatArray(YAMNET_WINDOW_SIZE)
            val firstPart = YAMNET_WINDOW_SIZE - yamnetRingPos
            System.arraycopy(yamnetRing, yamnetRingPos, ordered, 0, firstPart)
            if (yamnetRingPos > 0) {
                System.arraycopy(yamnetRing, 0, ordered, firstPart, yamnetRingPos)
            }

            // Soft AGC gain normalization for far-field sirens / doorbells without magnifying floor hum
            if (rms in 0.003f..0.14f) {
                var peak = 0f
                for (s in ordered) {
                    val a = abs(s)
                    if (a > peak) peak = a
                }
                val gain = min(0.14f / rms, 0.85f / peak.coerceAtLeast(1e-4f)).coerceIn(1.0f, 12.0f)
                if (gain > 1.05f) {
                    for (i in ordered.indices) {
                        ordered[i] = (ordered[i] * gain).coerceIn(-0.95f, 0.95f)
                    }
                }
            }

            val tensorAudio = classifier.createInputTensorAudio()
            tensorAudio.load(ordered)
            val results = classifier.classify(tensorAudio)
            val categories = results.firstOrNull()?.categories ?: return

            val top3 = categories.take(3).joinToString(", ") { "${it.label}:${"%.2f".format(it.score)}" }
            Log.d(TAG, "YAMNet top3 (rms=${"%.4f".format(rms)}): $top3")
            categories.firstOrNull()?.let { top ->
                HearGateRepository.update { it.copy(lastYamnetTopLabel = "${top.label} (${"%.0f".format(top.score * 100)}%)") }
            }

            var sirenMax = 0f
            var sirenSum = 0f
            var doorbellMax = 0f
            var doorbellSum = 0f
            var hornMax = 0f
            var hornSum = 0f
            var alarmMax = 0f
            var alarmSum = 0f
            var babyDogMax = 0f
            var babyDogSum = 0f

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
                    }

                    label.contains("alarm") || label.contains("smoke detector") ||
                        label.contains("telephone bell") || label.contains("buzzer") -> {
                        alarmMax = maxOf(alarmMax, cat.score)
                        alarmSum += cat.score
                    }

                    label.contains("baby cry") || label.contains("crying") ||
                        label == "bark" || label == "dog" -> {
                        babyDogMax = maxOf(babyDogMax, cat.score)
                        babyDogSum += cat.score
                    }
                }
            }

            if (state.sirenEnabled && (sirenMax >= 0.06f || sirenSum >= 0.09f)) {
                consecutiveSirenHits++
                if (sirenMax >= 0.18f || sirenSum >= 0.24f || consecutiveSirenHits >= 2) {
                    Log.d(TAG, "SIREN TRIGGERED (max=$sirenMax, sum=$sirenSum)")
                    consecutiveSirenHits = 0
                    onTrigger(TriggerType.SIREN, "Siren / Emergency", maxOf(sirenMax, sirenSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveSirenHits = 0
            }

            if (state.doorbellEnabled && (doorbellMax >= 0.08f || doorbellSum >= 0.12f)) {
                consecutiveDoorbellHits++
                if (doorbellMax >= 0.20f || doorbellSum >= 0.26f || consecutiveDoorbellHits >= 2) {
                    Log.d(TAG, "DOORBELL TRIGGERED (max=$doorbellMax, sum=$doorbellSum)")
                    consecutiveDoorbellHits = 0
                    onTrigger(TriggerType.DOORBELL, "Doorbell / Knock", maxOf(doorbellMax, doorbellSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveDoorbellHits = 0
            }

            if (state.hornEnabled && (hornMax >= 0.12f || hornSum >= 0.16f) && rms > 0.01f) {
                consecutiveHornHits++
                if (hornMax >= 0.28f || hornSum >= 0.35f || consecutiveHornHits >= 2) {
                    Log.d(TAG, "HORN TRIGGERED (max=$hornMax, sum=$hornSum)")
                    consecutiveHornHits = 0
                    onTrigger(TriggerType.HORN, "Vehicle Horn", maxOf(hornMax, hornSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveHornHits = 0
            }

            if (state.alarmEnabled && (alarmMax >= 0.12f || alarmSum >= 0.16f)) {
                consecutiveAlarmHits++
                if (alarmMax >= 0.28f || alarmSum >= 0.35f || consecutiveAlarmHits >= 2) {
                    Log.d(TAG, "ALARM TRIGGERED (max=$alarmMax, sum=$alarmSum)")
                    consecutiveAlarmHits = 0
                    onTrigger(TriggerType.ALARM, "Alarm / Beep", maxOf(alarmMax, alarmSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveAlarmHits = 0
            }

            if (state.babyBarkEnabled && (babyDogMax >= 0.14f || babyDogSum >= 0.18f)) {
                consecutiveBabyDogHits++
                if (babyDogMax >= 0.30f || babyDogSum >= 0.38f || consecutiveBabyDogHits >= 2) {
                    Log.d(TAG, "BABY/DOG TRIGGERED (max=$babyDogMax, sum=$babyDogSum)")
                    consecutiveBabyDogHits = 0
                    onTrigger(TriggerType.BABY_OR_DOG, "Baby Cry / Dog Bark", maxOf(babyDogMax, babyDogSum.coerceAtMost(1f)), startSampleIndex)
                }
            } else {
                consecutiveBabyDogHits = 0
            }
        } catch (t: Throwable) {
            Log.e(TAG, "YAMNet classify error", t)
        }
    }

    fun release() {
        if (activeInstance === this) activeInstance = null
        try {
            sileroVad?.release()
            yamnetClassifier?.close()
            kwsStream?.release()
            keywordSpotter?.release()
            moonshineRecognizer?.release()
            moonshineExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
    }
}
