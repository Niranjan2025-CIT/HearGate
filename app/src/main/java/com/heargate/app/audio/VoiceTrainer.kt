package com.heargate.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.heargate.app.BuildConfig
import com.heargate.app.ml.DetectionPipeline
import com.heargate.app.model.CalibrationSessionState
import com.heargate.app.model.HearGateRepository
import com.heargate.app.service.HearGateForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Arrays
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Word Pool & 10-Second On-Device Moonshine Calibration Manager
 * (100% RAM-only, Zero TTS, Zero MFCC-DTW, Zero Disk Audio):
 * - Instant Word Addition: registers any custom name/word directly into the Word Pool.
 * - Optional 3-to-5 Take Live-Mic Calibration ("Say '[Name/Word]' 3-5 times"):
 *   captures via VOICE_RECOGNITION (USE_OS_NOISE_SUPPRESSOR respected) -> 80 Hz Butterworth HPF ->
 *   Moonshine-Tiny-EN local transcription -> deduplicates exact raw transcripts ->
 *   zero-wipes every PCM buffer in RAM -> persists aliases in SharedPreferences on Confirm.
 */
object VoiceTrainer {

    private const val LIVE_TAG = "HearGateLive"

    fun startCalibrationSession(word: String) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        HearGateRepository.update { s ->
            s.copy(
                calibrationSession = CalibrationSessionState(
                    targetWord = clean,
                    takesRecorded = 0,
                    rawTakeHearings = emptyList(),
                    candidateVariants = emptyList(),
                    selectedVariants = emptySet(),
                    isActive = true
                ),
                trainingLiveLevel = 0f,
                trainingStatusMessage = "Take 1/3: Tap Record Take 1 and say \"$clean\" naturally."
            )
        }
    }

    fun toggleCandidateVariant(variant: String) {
        HearGateRepository.update { s ->
            val cal = s.calibrationSession
            if (!cal.isActive) return@update s
            val updatedSel = if (variant in cal.selectedVariants) {
                cal.selectedVariants - variant
            } else {
                cal.selectedVariants + variant
            }
            s.copy(calibrationSession = cal.copy(selectedVariants = updatedSel))
        }
    }

    fun retryCalibrationSession() {
        val currentTarget = HearGateRepository.state.value.calibrationSession.targetWord
        if (currentTarget.isBlank()) return
        HearGateRepository.update { s ->
            s.copy(
                calibrationSession = CalibrationSessionState(
                    targetWord = currentTarget,
                    takesRecorded = 0,
                    rawTakeHearings = emptyList(),
                    candidateVariants = emptyList(),
                    selectedVariants = emptySet(),
                    isActive = true
                ),
                trainingLiveLevel = 0f,
                trainingStatusMessage = "Reset takes for \"$currentTarget\". Tap Record Take 1 and say \"$currentTarget\"."
            )
        }
    }

    fun cancelCalibrationSession() {
        HearGateRepository.update { s ->
            s.copy(
                calibrationSession = CalibrationSessionState(),
                trainingLiveLevel = 0f,
                trainingStatusMessage = "Calibration cancelled (no changes saved)."
            )
        }
    }

    suspend fun confirmCalibrationSession(context: Context) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val cal = HearGateRepository.state.value.calibrationSession
        val cleanWord = cal.targetWord.trim()
        if (!cal.isActive || cleanWord.isEmpty() || cal.takesRecorded < 3) return@withContext

        val confirmedVariants = cal.candidateVariants
            .filter { it in cal.selectedVariants && it.isNotBlank() }
            .distinct()

        HearGateRepository.addOrUpdateWordInPool(
            context = appCtx,
            word = cleanWord,
            phoneticVariants = confirmedVariants,
            isEnabled = true,
            takesRecorded = cal.takesRecorded
        )
        if (BuildConfig.DEBUG) {
            Log.d(LIVE_TAG, "Saved calibrated aliases for '$cleanWord': $confirmedVariants")
        }

        HearGateRepository.update { s ->
            s.copy(
                calibrationSession = CalibrationSessionState(),
                calibrationSamplesRecorded = maxOf(s.calibrationSamplesRecorded, cal.takesRecorded),
                acousticTemplateCount = 0,
                trainingLiveLevel = 0f,
                liveConfidence = 0.94f,
                trainingStatusMessage = "Word calibrated \u2713 — \"$cleanWord\" saved with ${confirmedVariants.size} voice alias(es)."
            )
        }
    }

    /**
     * Captures a live mic take of "[word]" strictly in RAM, filters via 80 Hz Butterworth HPF,
     * transcribes locally via Moonshine-Tiny-EN, collects deduplicated raw transcripts as aliases,
     * and zero-wipes every PCM buffer immediately.
     */
    @SuppressLint("MissingPermission")
    suspend fun recordCalibrationTake(
        context: Context,
        word: String
    ) = withContext(Dispatchers.IO) {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) return@withContext
        val existingCal = HearGateRepository.state.value.calibrationSession
        if (existingCal.isActive && existingCal.takesRecorded >= 5) return@withContext

        val appCtx = context.applicationContext
        val wasServiceEnabled = HearGateRepository.state.value.isEnabled
        if (wasServiceEnabled) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_PAUSE_FOR_TRAINING
                    }
                )
            }
            delay(150)
        }

        val takeNumber = if (existingCal.isActive && existingCal.targetWord.equals(cleanWord, ignoreCase = true)) {
            existingCal.takesRecorded + 1
        } else {
            1
        }
        val listeningPrompt = when (takeNumber) {
            1 -> "Listening Take 1/3... Say \"$cleanWord\" in your normal voice!"
            2 -> "Listening Take 2/3... Say \"$cleanWord\" slightly louder or from a step away!"
            3 -> "Listening Take 3/3... Say \"$cleanWord\" casually or fast!"
            else -> "Listening Take $takeNumber/5 (optional)... Say \"$cleanWord\" naturally!"
        }

        HearGateRepository.update {
            it.copy(
                isTrainingRecording = true,
                trainingLiveLevel = 0f,
                trainingStatusMessage = listeningPrompt
            )
        }

        val sampleRate = PcmRingBuffer.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate / 5)

        val hpf = FarFieldAudioFrontEnd(sampleRate = sampleRate, cutoffHz = 80.0)
        val hpfChunks = mutableListOf<FloatArray>()
        var peakRawRms = 0f
        var speechChunks = 0
        var ns: NoiseSuppressor? = null

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull()

        val chunk = ShortArray(512)
        try {
            if (recorder != null && recorder.state == AudioRecord.STATE_INITIALIZED) {
                val osNsAvailable = NoiseSuppressor.isAvailable()
                var osNsEnabled = false
                if (AudioGateManager.USE_OS_NOISE_SUPPRESSOR && osNsAvailable) {
                    runCatching {
                        ns = NoiseSuppressor.create(recorder.audioSessionId)?.also {
                            it.enabled = true
                            osNsEnabled = it.enabled
                        }
                    }
                }
                if (BuildConfig.DEBUG) {
                    Log.d(
                        LIVE_TAG,
                        "audioSource=VOICE_RECOGNITION osNsAvailable=$osNsAvailable osNsEnabled=$osNsEnabled"
                    )
                }
                recorder.startRecording()
                val endTime = System.currentTimeMillis() + 2_400L
                while (System.currentTimeMillis() < endTime) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        val raw = FloatArray(read) { i -> (chunk[i] / 32768.0f).coerceIn(-1.0f, 1.0f) }
                        var filtered = FloatArray(0)
                        try {
                            var sum = 0f
                            for (f in raw) sum += f * f
                            val rms = sqrt(sum / read)
                            if (rms > peakRawRms) peakRawRms = rms
                            if (rms > 0.004f) speechChunks++

                            filtered = hpf.process(raw)
                            hpfChunks.add(filtered)

                            HearGateRepository.update {
                                it.copy(trainingLiveLevel = (rms * 14f).coerceIn(0f, 1f))
                            }
                        } finally {
                            Arrays.fill(raw, 0f)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            Arrays.fill(chunk, 0.toShort())
            runCatching { ns?.release() }
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
        }

        val totalSamples = hpfChunks.sumOf { it.size }
        val fullHpf = FloatArray(totalSamples)
        var offset = 0
        for (h in hpfChunks) {
            System.arraycopy(h, 0, fullHpf, offset, h.size)
            offset += h.size
        }
        hpfChunks.forEach { Arrays.fill(it, 0f) }

        var maxAbs = 0f
        for (s in fullHpf) {
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
        }

        val targetWordCount = cleanWord
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .trim()
            .split(Regex("\\s+"))
            .count { it.isNotEmpty() }
            .coerceAtLeast(1)

        // 32 ms Frame-RMS trimming (minimum 2 consecutive active frames) + 160 ms padding
        val frameSize = 512 // 32 ms at 16 kHz
        val numFrames = fullHpf.size / frameSize
        val frameRms = FloatArray(numFrames)
        var maxFrameRms = 0f
        for (f in 0 until numFrames) {
            val base = f * frameSize
            var sumSq = 0f
            for (i in 0 until frameSize) {
                val v = fullHpf[base + i]
                sumSq += v * v
            }
            val r = sqrt(sumSq / frameSize)
            frameRms[f] = r
            if (r > maxFrameRms) maxFrameRms = r
        }

        val noiseFloor = if (DetectionPipeline.hasLiveNoiseFloor()) {
            DetectionPipeline.latestNoiseFloorRms
        } else if (numFrames > 0) {
            val sortedRms = frameRms.sortedArray()
            sortedRms[(sortedRms.size / 4).coerceAtMost(sortedRms.lastIndex)].coerceIn(0.004f, 0.015f)
        } else {
            0.007f
        }

        val activeThresh = maxOf(0.012f, 1.6f * noiseFloor, 0.20f * maxFrameRms)
        var firstActiveFrame = -1
        var lastActiveFrame = -1
        for (f in 0 until numFrames - 1) {
            if (frameRms[f] >= activeThresh && frameRms[f + 1] >= activeThresh) {
                if (firstActiveFrame < 0) firstActiveFrame = f
                lastActiveFrame = f + 1
            }
        }
        val snrRms = maxFrameRms / noiseFloor.coerceAtLeast(1e-4f)
        val hasActiveSpeech = firstActiveFrame >= 0 && lastActiveFrame > firstActiveFrame && maxAbs >= 0.012f

        try {
            if (!hasActiveSpeech) {
                HearGateRepository.update {
                    it.copy(
                        isTrainingRecording = false,
                        trainingLiveLevel = 0f,
                        trainingStatusMessage = "Too quiet — speak clearly for Take $takeNumber and say \"$cleanWord\"."
                    )
                }
            } else {
                HearGateRepository.update {
                    it.copy(trainingStatusMessage = "Trimming & transcribing Take $takeNumber offline...")
                }

                val padSamples = 2_560 // 160 ms at 16 kHz
                val trimStart = (firstActiveFrame * frameSize - padSamples).coerceAtLeast(0)
                val trimEnd = ((lastActiveFrame + 1) * frameSize + padSamples).coerceAtMost(fullHpf.size)
                val trimmed = fullHpf.copyOfRange(trimStart, trimEnd)
                val trimSamples = trimmed.size
                val gain = (DetectionPipeline.ASR_TARGET_PEAK / maxAbs).coerceIn(1.0f, DetectionPipeline.ASR_MAX_GAIN)
                val normalized = DetectionPipeline.normalizeUtteranceForAsr(trimmed)
                Arrays.fill(trimmed, 0f)

                val rawTranscript = try {
                    if (normalized.isEmpty()) "" else DetectionPipeline.transcribeClipOffline(
                        appCtx,
                        normalized,
                        prePeak = maxAbs,
                        gain = gain,
                        snrRms = snrRms
                    )
                } finally {
                    Arrays.fill(normalized, 0f)
                }

                val cleanAlias = rawTranscript
                    .replace("'", "")
                    .replace("\u2019", "")
                    .lowercase(Locale.US)
                    .replace(Regex("[^a-z0-9\\s]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                val heardWords = if (cleanAlias.isEmpty()) emptyList() else cleanAlias.split(' ').filter { it.isNotEmpty() }

                if (BuildConfig.DEBUG) {
                    Log.d(
                        LIVE_TAG,
                        "Calibration take=$takeNumber word='$cleanWord' engine=${DetectionPipeline.activeEngineName()} " +
                            "trimSamples=$trimSamples snrRms=${"%.2f".format(Locale.US, snrRms)} " +
                            "prePeak=${"%.4f".format(Locale.US, maxAbs)} gain=${"%.2f".format(Locale.US, gain)} " +
                            "words=${heardWords.size} ASR_RAW=\"$rawTranscript\" alias='$cleanAlias'"
                    )
                }

                if (cleanAlias.isEmpty()) {
                    HearGateRepository.update {
                        it.copy(
                            isTrainingRecording = false,
                            trainingLiveLevel = 0f,
                            trainingStatusMessage = "Voice AI heard no words — tap Record Take $takeNumber and say \"$cleanWord\" again."
                        )
                    }
                } else if (heardWords.size > targetWordCount + 2) {
                    // Alias Sanity Guard: reject hallucinated multi-word sentences
                    HearGateRepository.update {
                        it.copy(
                            isTrainingRecording = false,
                            trainingLiveLevel = 0f,
                            trainingStatusMessage = "Ignored noisy/long transcript (${heardWords.size} words). Tap Record Take $takeNumber and say \"$cleanWord\" clearly."
                        )
                    }
                } else {
                    HearGateRepository.update { s ->
                        val baseCal = if (s.calibrationSession.isActive && s.calibrationSession.targetWord.equals(cleanWord, ignoreCase = true)) {
                            s.calibrationSession
                        } else {
                            CalibrationSessionState(targetWord = cleanWord, isActive = true)
                        }
                        val nextTakes = (baseCal.takesRecorded + 1).coerceAtMost(5)
                        val updatedCandidates = (baseCal.candidateVariants + cleanAlias).distinct()
                        val updatedSelected = baseCal.selectedVariants + cleanAlias
                        val updatedHearings = baseCal.rawTakeHearings + "Take $nextTakes: \"$cleanAlias\""

                        val nextStatus = when {
                            nextTakes == 1 -> "Take 1/3 captured (\"$cleanAlias\") \u2713 — Tap Record Take 2."
                            nextTakes == 2 -> "Take 2/3 captured (\"$cleanAlias\") \u2713 — Tap Record Take 3."
                            else -> "Take $nextTakes captured (\"$cleanAlias\") \u2713 — Tap Confirm to save aliases (or add up to 5)."
                        }
                        s.copy(
                            isTrainingRecording = false,
                            trainingLiveLevel = 0f,
                            calibrationSession = baseCal.copy(
                                targetWord = cleanWord,
                                takesRecorded = nextTakes,
                                rawTakeHearings = updatedHearings,
                                candidateVariants = updatedCandidates,
                                selectedVariants = updatedSelected,
                                isActive = true
                            ),
                            liveConfidence = 0.92f,
                            trainingStatusMessage = nextStatus
                        )
                    }
                }
            }
        } finally {
            Arrays.fill(fullHpf, 0f)
        }

        if (wasServiceEnabled) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_RESUME_AFTER_TRAINING
                    }
                )
            }
        }
    }

    /**
     * Instant RAM-only word addition for "+ Add / Train Word":
     * adds the word (plus any optional typed aliases) directly to the active Word Pool.
     */
    suspend fun trainSingleWordInstant(
        context: Context,
        wordInput: String,
        slangHint: String = ""
    ) {
        val words = wordInput.split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (words.isEmpty()) {
            HearGateRepository.update {
                it.copy(trainingStatusMessage = "Type a word or name first, then tap + Add / Train Word.")
            }
            return
        }
        trainWordAndSlangAllVoices(
            context = context,
            wordsInput = words.joinToString(", "),
            slangInput = slangHint,
            replacePool = false
        )
    }

    suspend fun trainWordAndSlangAllVoices(
        context: Context,
        wordsInput: String,
        slangInput: String,
        replacePool: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val parsedWords = wordsInput.split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (parsedWords.isEmpty()) {
            HearGateRepository.update {
                it.copy(trainingStatusMessage = "Please enter at least one name or word first.")
            }
            return@withContext
        }
        val parsedSlang = slangInput.split(',', ';', '\n')
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
        val primaryWord = parsedWords.first()
        val appCtx = context.applicationContext

        val currentPool = HearGateRepository.state.value.wordPool
        parsedWords.forEach { w ->
            val existingVariants = currentPool
                .firstOrNull { it.word.equals(w, ignoreCase = true) }
                ?.phoneticVariants
                .orEmpty()
            val mergedAliases = (existingVariants + parsedSlang).distinct()
            HearGateRepository.addOrUpdateWordInPool(
                context = appCtx,
                word = w,
                phoneticVariants = mergedAliases.takeIf { it.isNotEmpty() },
                isEnabled = true
            )
            if (BuildConfig.DEBUG && mergedAliases.isNotEmpty()) {
                Log.d(LIVE_TAG, "Saved calibrated aliases for '$w': $mergedAliases")
            }
        }

        HearGateRepository.update { s ->
            s.copy(
                isTrainingRecording = false,
                trainingLiveLevel = 0f,
                phoneticAlias = parsedSlang.joinToString(", ").ifBlank { s.phoneticAlias },
                acousticTemplateCount = 0,
                liveConfidence = 0.90f,
                trainingStatusMessage = "Added \"$primaryWord\" to Word Pool — tap Mic anytime to calibrate 3–5 spoken takes."
            )
        }
    }
}
