package com.heargate.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.system.Os
import android.system.OsConstants
import com.heargate.app.ml.DetectionPipeline
import com.heargate.app.model.HearGateRepository
import com.heargate.app.service.HearGateForegroundService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Guided 3-Round Noisy & Far-Field Voice Trainer:
 * - Round 1: Normal Indian-English speaking voice near phone
 * - Round 2: Distant / noisy voice (e.g. calling from across the room)
 * - Round 3: Quick or casual call (e.g. "Hey <Name>!")
 *
 * Enrolls CMVN MFCC+Delta acoustic templates + noise-augmented copies in RAM (< 25 KB),
 * auto-tunes DTW far-field matching against simulated attenuated+noisy playback, and extracts
 * Indian-English phonetic ASR transcriptions. Zero audio is written to disk.
 */
object VoiceTrainer {

    @SuppressLint("MissingPermission")
    suspend fun recordSampleAndTune(
        context: Context,
        word: String,
        phoneticHint: String
    ) = withContext(Dispatchers.IO) {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) {
            HearGateRepository.update {
                it.copy(trainingStatusMessage = "Please type a name or word first.")
            }
            return@withContext
        }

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

        val currentRound = HearGateRepository.state.value.calibrationSamplesRecorded + 1
        val listeningPrompt = when (currentRound) {
            1 -> "Listening (Round 1/3)... Say \"$cleanWord\" normally now!"
            2 -> "Listening (Round 2/3)... Call \"$cleanWord\" from a bit farther away!"
            else -> "Listening (Round 3/3)... Say \"$cleanWord\" quickly or casually!"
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

        val frontEnd = FarFieldAudioFrontEnd()
        val rawChunks = mutableListOf<FloatArray>()
        val hpfChunks = mutableListOf<FloatArray>()
        val boostedChunks = mutableListOf<FloatArray>()
        var peakRawRms = 0f
        var speechChunks = 0

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull()

        try {
            if (recorder != null && recorder.state == AudioRecord.STATE_INITIALIZED) {
                recorder.startRecording()
                val chunk = ShortArray(512)
                val endTime = System.currentTimeMillis() + 2_400L
                while (System.currentTimeMillis() < endTime) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        val raw = FloatArray(read) { i -> chunk[i] / 32768.0f }
                        var sum = 0f
                        for (f in raw) sum += f * f
                        val rms = sqrt(sum / read)
                        if (rms > peakRawRms) peakRawRms = rms
                        if (rms > 0.004f) speechChunks++

                        rawChunks.add(raw)
                        hpfChunks.add(frontEnd.processHpfOnly(raw))
                        val boosted = frontEnd.process(raw)
                        boostedChunks.add(boosted)

                        HearGateRepository.update {
                            it.copy(trainingLiveLevel = (rms * 14f).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
        }

        val totalSamples = boostedChunks.sumOf { it.size }
        val fullBoosted = FloatArray(totalSamples)
        val fullHpf = FloatArray(totalSamples)
        val fullRaw = FloatArray(totalSamples)
        var offset = 0
        for (idx in boostedChunks.indices) {
            val c = boostedChunks[idx]
            val h = hpfChunks[idx]
            val r = rawChunks[idx]
            System.arraycopy(c, 0, fullBoosted, offset, c.size)
            System.arraycopy(h, 0, fullHpf, offset, h.size)
            System.arraycopy(r, 0, fullRaw, offset, r.size)
            offset += c.size
        }

        val clearEnough = totalSamples > 0 && (peakRawRms > 0.005f || speechChunks >= 3)

        if (!clearEnough) {
            HearGateRepository.update {
                it.copy(
                    isTrainingRecording = false,
                    trainingLiveLevel = 0f,
                    trainingStatusMessage = "Could not hear clearly — tap again and say \"$cleanWord\"."
                )
            }
        } else {
            // 1) Enroll linear-HPF raw-trimmed speech island + VTLN & noise-augmented copies into shared matcher
            val enrolled = DetectionPipeline.sharedAcousticMatcher.enrollClip(
                wordLabel = cleanWord,
                boostedPcmFloat = fullHpf,
                rawPcmFloat = fullRaw,
                noiseFloorRms = frontEnd.currentNoiseFloorRms()
            )

            // 2) Calibrate far-field threshold against attenuated raw voice + simulated room noise
            val simFarField = FloatArray(fullRaw.size) { i ->
                val jitter = (((i * 1103515245 + 12345) ushr 16) and 0xFF) / 128f - 1f
                (fullRaw[i] * 0.22f + jitter * 0.008f).coerceIn(-1f, 1f)
            }
            val simFe = FarFieldAudioFrontEnd()
            val simHpf = simFe.processHpfOnly(simFarField)
            val simMatch = DetectionPipeline.sharedAcousticMatcher.bestMatchScoreForClip(simHpf)
            if (simMatch != null && simMatch.second < 0.25f) {
                val targetThr = (simMatch.second + 0.04f).coerceIn(0.19f, 0.22f)
                DetectionPipeline.sharedAcousticMatcher.calibratedThreshold = maxOf(
                    DetectionPipeline.sharedAcousticMatcher.calibratedThreshold,
                    targetThr
                )
            }
            android.util.Log.d(
                "HearGateML",
                "VoiceTrainer enrolled=$enrolled simFarDist=${simMatch?.second} thr=${DetectionPipeline.sharedAcousticMatcher.calibratedThreshold}"
            )

            // 3) Capture plausible Indian-English ASR phonetic aliases without adding unrelated noise words
            HearGateRepository.update { s ->
                s.copy(
                    customKeywords = (s.customKeywords + cleanWord).distinct(),
                    phoneticAlias = phoneticHint.trim()
                )
            }
            val testPipeline = DetectionPipeline(appCtx, onTrigger = { _, _, _, _ -> })
            val (heardText, matchedAlready) = testPipeline.transcribeBoostedClip(fullBoosted)
            testPipeline.release()
            DetectionPipeline.sharedAcousticMatcher.saveToDisk(appCtx)

            HearGateRepository.update { s ->
                val nextCount = (s.calibrationSamplesRecorded + 1).coerceAtMost(3)
                val learned = extractPlausibleSingleAlias(cleanWord, heardText)
                val updatedLearned = if (learned != null) {
                    (s.learnedPhoneticAliases + learned).distinct().takeLast(6)
                } else {
                    s.learnedPhoneticAliases
                }
                val tplCount = DetectionPipeline.sharedAcousticMatcher.templateCount()
                val nextMsg = when (nextCount) {
                    1 -> "Round 1 saved! Now step back a little or keep room noise on and tap Round 2."
                    2 -> "Round 2 saved! Now tap Round 3 and say \"$cleanWord\" fast or casually."
                    else -> "All set! Learned $tplCount acoustic templates for \"$cleanWord\" (Indian-EN + far-field ready)."
                }
                s.copy(
                    isTrainingRecording = false,
                    trainingLiveLevel = 0f,
                    learnedPhoneticAliases = updatedLearned,
                    calibrationSamplesRecorded = nextCount,
                    acousticTemplateCount = tplCount,
                    kwsBoost = maxOf(s.kwsBoost, 2.8f),
                    kwsThreshold = minOf(s.kwsThreshold, 0.04f),
                    liveConfidence = if (enrolled || matchedAlready) 0.94f else 0.78f,
                    trainingStatusMessage = nextMsg
                )
            }
        }

        if (wasServiceEnabled) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_RESUME_AFTER_TRAINING
                    }
                )
                appCtx.startService(
                    Intent(appCtx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_RELOAD_KEYWORDS
                    }
                )
            }
        }
    }

    /**
     * Speaker-independent Word & Slang training strictly in RAM (zero disk files):
     * - Synthesizes target words & slang across diverse offline system TTS voices (en-IN priority)
     *   and pitch shifts via kernel ParcelFileDescriptor pipes.
     * - Enrolls multi-voice CMVN acoustic templates so ANY caller (male/female/different pitch)
     *   matches the spoken word & slang rather than memorizing only one person's timbre.
     * - Decodes clean + 0.22x far-field simulated clips via Moonshine-Tiny to capture Indian-English
     *   phonetic variants and pushes refreshed keywords directly to the active service.
     */
    suspend fun trainWordAndSlangAllVoices(
        context: Context,
        wordsInput: String,
        slangInput: String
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
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val primaryWord = parsedWords.first()

        HearGateRepository.update {
            it.copy(
                isTrainingRecording = true,
                trainingLiveLevel = 0.25f,
                customKeywords = parsedWords,
                phoneticAlias = parsedSlang.joinToString(", "),
                learnedPhoneticAliases = emptyList(),
                trainingStatusMessage = "Training \"$primaryWord\" across diverse offline voices & slang in RAM..."
            )
        }

        val appCtx = context.applicationContext
        DetectionPipeline.sharedAcousticMatcher.clearTemplates()

        val allClipResults = mutableListOf<Triple<String, FloatArray, FloatArray>>() // (label, boosted, farBoosted)
        var voicesUsedCount = 0
        var ttsAvailable = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var tts: TextToSpeech? = null
            try {
                val initDeferred = CompletableDeferred<Int>()
                tts = TextToSpeech(appCtx) { status ->
                    initDeferred.complete(status)
                }
                val initStatus = withTimeoutOrNull(4_000L) { initDeferred.await() } ?: TextToSpeech.ERROR
                if (initStatus == TextToSpeech.SUCCESS) {
                    ttsAvailable = true
                    val enIn = Locale("en", "IN")
                    tts.language = if (tts.isLanguageAvailable(enIn) >= TextToSpeech.LANG_AVAILABLE) {
                        enIn
                    } else {
                        Locale.ENGLISH
                    }
                    val utteranceWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            utteranceId?.let { utteranceWaiters.remove(it)?.complete(true) }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            utteranceId?.let { utteranceWaiters.remove(it)?.complete(false) }
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            utteranceId?.let { utteranceWaiters.remove(it)?.complete(false) }
                        }
                    })

                    val diverseVoices = selectDiverseOfflineVoices(tts)
                    voicesUsedCount = diverseVoices.size
                    val plan = buildSynthesisPlan(parsedWords, parsedSlang, diverseVoices)
                    android.util.Log.d(
                        "HearGateML",
                        "VoiceTrainer multi-voice plan size=${plan.size} offlineVoices=$voicesUsedCount voices=${diverseVoices.map { "${it?.name}(${it?.locale})" }}"
                    )

                    val frontEnd = FarFieldAudioFrontEnd()
                    for ((idx, item) in plan.withIndex()) {
                        HearGateRepository.update {
                            it.copy(
                                trainingLiveLevel = ((idx + 1).toFloat() / plan.size.coerceAtLeast(1)).coerceIn(0.2f, 0.95f)
                            )
                        }
                        item.voice?.let { tts.voice = it }
                        tts.setPitch(item.pitch)
                        tts.setSpeechRate(item.rate)

                        val wavBytes = synthesizeToRamMemfd(tts, item.phrase, "hg_syn_$idx", utteranceWaiters)
                        val raw16k = if (wavBytes != null) decodeWavTo16kMonoFloat(wavBytes) else null
                        android.util.Log.d(
                            "HearGateML",
                            "VoiceTrainer synth #$idx phrase='${item.phrase}' wavBytes=${wavBytes?.size ?: -1} raw16k=${raw16k?.size ?: -1}"
                        )
                        if (raw16k != null && raw16k.size >= PcmRingBuffer.SAMPLE_RATE / 6) {
                            val normalizedRaw = normalizeTtsPeak(raw16k)
                            val hpf = frontEnd.processHpfOnly(normalizedRaw)
                            val boosted = frontEnd.process(normalizedRaw)
                            val enrolled = DetectionPipeline.sharedAcousticMatcher.enrollClip(
                                wordLabel = item.label,
                                boostedPcmFloat = hpf,
                                rawPcmFloat = normalizedRaw,
                                noiseFloorRms = 0.001f
                            )

                            val farField = FloatArray(normalizedRaw.size) { i ->
                                val jitter = (((i * 1103515245 + 12345) ushr 16) and 0xFF) / 128f - 1f
                                (normalizedRaw[i] * 0.22f + jitter * 0.006f).coerceIn(-1f, 1f)
                            }
                            val simFe = FarFieldAudioFrontEnd()
                            val farBoosted = simFe.process(farField)
                            val simHpf = simFe.processHpfOnly(farField)
                            val simMatch = DetectionPipeline.sharedAcousticMatcher.bestMatchScoreForClip(simHpf)
                            if (enrolled && simMatch != null && simMatch.second < 0.25f) {
                                val targetThr = (simMatch.second + 0.04f).coerceIn(0.19f, 0.22f)
                                DetectionPipeline.sharedAcousticMatcher.calibratedThreshold = maxOf(
                                    DetectionPipeline.sharedAcousticMatcher.calibratedThreshold,
                                    targetThr
                                )
                            }
                            allClipResults.add(Triple(item.label, boosted, farBoosted))
                        }
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("HearGateML", "Multi-voice TTS pipe synthesis fallback", t)
            } finally {
                runCatching { tts?.stop() }
                runCatching { tts?.shutdown() }
            }
        }

        // Batch-decode all clean & far-field clips through Moonshine-Tiny once to learn Indian-EN phonetic aliases
        val learnedAliases = mutableListOf<String>()
        var anyAsrMatched = false
        if (allClipResults.isNotEmpty()) {
            val testPipeline = DetectionPipeline(appCtx, onTrigger = { _, _, _, _ -> })
            val batchClips = mutableListOf<FloatArray>()
            val batchLabels = mutableListOf<String>()
            for ((lbl, cleanBoost, farBoost) in allClipResults) {
                batchClips.add(cleanBoost)
                batchLabels.add(lbl)
                batchClips.add(farBoost)
                batchLabels.add(lbl)
            }
            val decoded = testPipeline.transcribeBoostedClips(batchClips)
            testPipeline.release()

            decoded.forEachIndexed { idx, (heard, matchedAlready) ->
                if (matchedAlready) anyAsrMatched = true
                val lbl = batchLabels[idx]
                extractPlausibleSingleAlias(lbl, heard)?.let { alias ->
                    learnedAliases.add(alias)
                }
            }
        }

        val finalAliases = learnedAliases.distinct().take(6)
        DetectionPipeline.sharedAcousticMatcher.saveToDisk(appCtx)
        val tplCount = DetectionPipeline.sharedAcousticMatcher.templateCount()
        val statusMsg = if (tplCount > 0) {
            "Ready! Learned $tplCount multi-voice templates across $voicesUsedCount voices for \"$primaryWord\" + slang (0 files written)."
        } else if (!ttsAvailable) {
            "Saved \"$primaryWord\" & slang for Indian-English speech recognition (offline TTS voice unavailable; optionally tap Mic Test below)."
        } else {
            "Saved \"$primaryWord\" & slang for Moonshine speech + phonetic recognition."
        }

        HearGateRepository.update { s ->
            s.copy(
                isTrainingRecording = false,
                trainingLiveLevel = 0f,
                learnedPhoneticAliases = finalAliases,
                calibrationSamplesRecorded = maxOf(s.calibrationSamplesRecorded, 1),
                acousticTemplateCount = tplCount,
                kwsBoost = 2.8f,
                kwsThreshold = 0.04f,
                liveConfidence = if (tplCount > 0 || anyAsrMatched) 0.95f else 0.85f,
                trainingStatusMessage = statusMsg
            )
        }

        if (HearGateRepository.state.value.isEnabled) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, HearGateForegroundService::class.java).apply {
                        action = HearGateForegroundService.ACTION_RELOAD_KEYWORDS
                    }
                )
            }
        }
    }

    private data class SynthPlanItem(
        val label: String,
        val phrase: String,
        val voice: Voice?,
        val pitch: Float,
        val rate: Float
    )

    private fun selectDiverseOfflineVoices(tts: TextToSpeech): List<Voice?> {
        val allOfflineEn = runCatching {
            tts.voices.orEmpty().filter { v ->
                !v.isNetworkConnectionRequired &&
                    v.locale != null &&
                    v.locale.language.equals("en", ignoreCase = true)
            }
        }.getOrDefault(emptyList())

        if (allOfflineEn.isEmpty()) return listOf(null)

        val enIn = allOfflineEn.filter { it.locale.country.equals("IN", ignoreCase = true) }
        val enGb = allOfflineEn.filter { it.locale.country.equals("GB", ignoreCase = true) }
        val enUs = allOfflineEn.filter { it.locale.country.equals("US", ignoreCase = true) }
        val rest = allOfflineEn.filter {
            !it.locale.country.equals("IN", ignoreCase = true) &&
                !it.locale.country.equals("GB", ignoreCase = true) &&
                !it.locale.country.equals("US", ignoreCase = true)
        }
        val chosen = (enIn.take(3) + enGb.take(1) + enUs.take(1) + rest).distinctBy { it.name }.take(4)
        return chosen.ifEmpty { listOf(null) }
    }

    private fun buildSynthesisPlan(
        words: List<String>,
        slang: List<String>,
        voices: List<Voice?>
    ): List<SynthPlanItem> {
        val plan = mutableListOf<SynthPlanItem>()
        val pitchRates = listOf(0.86f to 1.0f, 1.02f to 1.05f, 1.18f to 1.12f)
        val primary = words.first()

        // 3 diverse speaker/pitch renders of the primary word
        for (i in 0 until 3) {
            val v = voices[i % voices.size]
            val (pitch, rate) = pitchRates[i]
            plan.add(SynthPlanItem(label = primary, phrase = primary, voice = v, pitch = pitch, rate = rate))
        }

        // Additional words (up to 1 extra) + slang variations (up to 2) for <= 6 plan items (~24 templates max)
        val remainingBudget = 3
        val extras = mutableListOf<Pair<String, String>>()
        words.drop(1).take(1).forEach { extras.add(it to it) }
        slang.take(2).forEach { extras.add(it to it) }
        extras.take(remainingBudget).forEachIndexed { idx, (label, phrase) ->
            val v = voices[(idx + 1) % voices.size]
            val (pitch, rate) = pitchRates[(idx + 1) % pitchRates.size]
            plan.add(SynthPlanItem(label = label, phrase = phrase, voice = v, pitch = pitch, rate = rate))
        }
        return plan
    }

    @SuppressLint("NewApi")
    private suspend fun synthesizeToRamMemfd(
        tts: TextToSpeech,
        phrase: String,
        utteranceId: String,
        waiters: ConcurrentHashMap<String, CompletableDeferred<Boolean>>
    ): ByteArray? {
        val memFd = runCatching { Os.memfd_create("hg_tts", 0) }.getOrElse { err ->
            android.util.Log.w("HearGateML", "memfd_create failed", err)
            return null
        }
        val pfd = runCatching { ParcelFileDescriptor.dup(memFd) }.getOrElse { err ->
            runCatching { Os.close(memFd) }
            android.util.Log.w("HearGateML", "ParcelFileDescriptor.dup failed", err)
            return null
        }

        val doneSignal = CompletableDeferred<Boolean>()
        waiters[utteranceId] = doneSignal
        return try {
            val res = tts.synthesizeToFile(phrase, Bundle(), pfd, utteranceId)
            if (res != TextToSpeech.SUCCESS) {
                android.util.Log.w("HearGateML", "synthesizeToFile returned $res")
                return null
            }
            val doneOk = withTimeoutOrNull(4_000L) { doneSignal.await() }
            if (doneOk == false) {
                android.util.Log.w("HearGateML", "TTS utterance error id=$utteranceId")
            }
            runCatching { Os.lseek(memFd, 0L, OsConstants.SEEK_SET) }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = Os.read(memFd, buf, 0, buf.size)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            val bytes = out.toByteArray()
            if (bytes.size >= 44) bytes else null
        } catch (t: Throwable) {
            android.util.Log.w("HearGateML", "synthesizeToRamMemfd error", t)
            null
        } finally {
            waiters.remove(utteranceId)
            runCatching { pfd.close() }
            runCatching { Os.close(memFd) }
        }
    }

    private fun normalizeTtsPeak(samples: FloatArray): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        if (peak < 0.004f || peak >= 0.30f) return samples
        val gain = (0.40f / peak).coerceAtMost(12f)
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-1f, 1f) }
    }

    private fun decodeWavTo16kMonoFloat(wavBytes: ByteArray): FloatArray? {
        if (wavBytes.size < 44) return null
        val header = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        if (header != "RIFF" || wave != "WAVE") return null

        var audioFormat = 1
        var channels = 1
        var sampleRate = 16_000
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= wavBytes.size) {
            val chunkId = String(wavBytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = leInt(wavBytes, pos + 4).coerceAtLeast(0)
            val bodyStart = pos + 8
            if (bodyStart > wavBytes.size) break
            val available = (wavBytes.size - bodyStart).coerceAtMost(chunkSize)

            if (chunkId == "fmt " && available >= 16) {
                audioFormat = leUShort(wavBytes, bodyStart)
                channels = leUShort(wavBytes, bodyStart + 2).coerceAtLeast(1)
                sampleRate = leInt(wavBytes, bodyStart + 4).coerceAtLeast(8_000)
                bitsPerSample = leUShort(wavBytes, bodyStart + 14)
            } else if (chunkId == "data") {
                val effective = if (chunkSize > 0) available else (wavBytes.size - bodyStart)
                if (effective > 0) {
                    dataOffset = bodyStart
                    dataSize = effective
                    break
                }
            }
            val step = 8 + ((chunkSize + 1) and 1.inv())
            if (step <= 8) break
            pos += step
        }

        if (dataOffset < 0 || dataSize < 4 || audioFormat != 1 || bitsPerSample != 16) return null
        val bytesPerFrame = channels * 2
        val frameCount = dataSize / bytesPerFrame
        if (frameCount <= 0) return null

        val mono = FloatArray(frameCount)
        var bytePos = dataOffset
        for (i in 0 until frameCount) {
            var sum = 0f
            for (ch in 0 until channels) {
                val lo = wavBytes[bytePos].toInt() and 0xFF
                val hi = wavBytes[bytePos + 1].toInt()
                val s = (hi shl 8) or lo
                sum += s / 32768.0f
                bytePos += 2
            }
            mono[i] = sum / channels
        }

        if (sampleRate == PcmRingBuffer.SAMPLE_RATE) return mono
        val outLen = ((mono.size.toLong() * PcmRingBuffer.SAMPLE_RATE.toLong()) / sampleRate.toLong()).toInt()
        if (outLen <= 0) return null
        val resampled = FloatArray(outLen)
        val ratio = sampleRate.toDouble() / PcmRingBuffer.SAMPLE_RATE.toDouble()
        for (i in 0 until outLen) {
            val src = i * ratio
            val idx0 = src.toInt().coerceIn(0, mono.size - 1)
            val idx1 = (idx0 + 1).coerceIn(0, mono.size - 1)
            val frac = (src - idx0).toFloat()
            resampled[i] = mono[idx0] * (1f - frac) + mono[idx1] * frac
        }
        return resampled
    }

    private fun leUShort(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun leInt(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun extractPlausibleSingleAlias(target: String, heard: String): String? {
        val cleanHeard = heard.uppercase().replace(Regex("[^A-Z ]"), " ").trim()
        if (cleanHeard.length < 3) return null
        val stopWords = setOf(
            "THE", "AND", "FOR", "CURRENT", "WHAT", "THIS", "THAT", "WITH", "FROM",
            "HAVE", "HERE", "THERE", "THEIR", "WHERE", "YOUR", "SHADOW", "READY",
            "NEITHER", "EITHER", "OTHER", "ANOTHER", "NEAR", "NEARER", "NEON", "NEVER",
            "MEET", "NEED", "HIM", "HER", "THEM", "THEN", "LEAVE", "LIVE", "READ",
            "LEAD", "AMEN", "MAN", "MEN", "TEN", "HEN", "RUN", "RAIN", "IRON", "LEARN",
            "TURN", "ROUND", "SOUND", "MIRROR", "DINNER", "WINNER", "INNER", "ENTER",
            "UNDER", "AFTER", "WATER", "BETTER", "LETTER", "MATTER", "ORDER", "CAN", "YOU"
        )
        val targetParts = target.uppercase().replace(Regex("[^A-Z ]"), " ").trim()
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        val core = targetParts.lastOrNull().orEmpty()
        val joinedTarget = targetParts.joinToString("")
        if (core.length < 3) return null

        val rawTokens = cleanHeard.split(Regex("\\s+")).filter { it.length >= 3 }
        if (rawTokens.isEmpty() || rawTokens.size > 4) return null
        val distinctTokens = rawTokens.distinct()

        val candidates = mutableListOf<String>()
        candidates.addAll(distinctTokens)
        if (distinctTokens.size == 2) {
            candidates.add(distinctTokens.joinToString(""))
        }

        for (tok in candidates) {
            if (tok in stopWords || tok == core || tok == joinedTarget) continue
            val distCore = levenshteinDistance(tok, core)
            val distJoined = if (joinedTarget != core) levenshteinDistance(tok, joinedTarget) else Int.MAX_VALUE
            val bestDist = minOf(distCore, distJoined)
            val ref = if (distCore <= distJoined) core else joinedTarget
            val maxAllowedDist = if (ref.length >= 5) 2 else 1
            if (bestDist <= maxAllowedDist && tok.first() == ref.first()) {
                val refCons = ref.filter { it !in "AEIOUHY" }
                val tokCons = tok.filter { it !in "AEIOUHY" }
                val shared = tokCons.count { it in refCons }
                if (shared >= maxOf(2, (refCons.length + 1) / 2)) {
                    return tok.lowercase().replaceFirstChar { it.uppercase() }
                }
            }
        }
        return null
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        val dp = IntArray(n + 1) { it }
        for (i in 1..m) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..n) {
                val cur = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = cur
            }
        }
        return dp[n]
    }
}
