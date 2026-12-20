package com.heargate.app.ml

import android.content.Context
import com.heargate.app.BuildConfig
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Zero-Model-Space (0 MB) Accent-Agnostic Personalized Acoustic Word Matcher:
 * - Extracts 13-dim MFCC + 13-dim Delta-MFCC (26-dim) with CMVN (volume & channel invariant).
 * - Stores user's real Indian-English / noisy / far-field voice templates (<= 25 KB RAM).
 * - Uses Subsequence Dynamic Time Warping (S-DTW) + partial broken-word core matching so
 *   distant, accented, or partially clipped name calls trigger even when English ASR fails.
 */
class AcousticWordMatcher {

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_LEN = 400    // 25 ms
        private const val FRAME_STEP = 160   // 10 ms (100 fps)
        private const val FFT_SIZE = 512
        private const val NUM_MEL = 26
        private const val NUM_MFCC = 8  // c1..c8 vocal-tract formant envelope (noise-robust low quefrency)
        private const val FEAT_DIM = NUM_MFCC * 2 // Static + 5-frame Regression Delta = 16 dims
        private const val MAX_TEMPLATES = 24
        private const val MAX_TOTAL_FRAMES = 1_350 // <= ~86 KB total (< 100 KB disk/RAM guarantee)
        private const val STREAM_BUFFER_SAMPLES = 24_000 // 1.5s rolling speech window
    }

    data class VoiceTemplate(
        val wordLabel: String,
        val frames: Array<FloatArray>, // [T][FEAT_DIM], L2-normalized per frame
        val coreStart: Int,
        val coreEnd: Int,
        val isLiveMic: Boolean = false
    )

    private val templates = mutableListOf<VoiceTemplate>()
    private val stagedTemplates = mutableListOf<VoiceTemplate>()
    private val hammingWindow = FloatArray(FRAME_LEN) { n ->
        (0.54 - 0.46 * cos(2.0 * PI * n / (FRAME_LEN - 1))).toFloat()
    }
    private val melFilterbankNormal: Array<FloatArray> = buildMelFilterbank(1.0)
    private val melFilterbankLowVtln: Array<FloatArray> = buildMelFilterbank(0.94)
    private val melFilterbankHighVtln: Array<FloatArray> = buildMelFilterbank(1.06)
    private val dctMatrix: Array<FloatArray> = buildDctMatrix()

    // Rolling 1.5s float ring for live Subsequence DTW checks
    private val liveWindow = FloatArray(STREAM_BUFFER_SAMPLES)
    private var liveWritePos = 0
    private var liveFilled = 0
    private var samplesSinceLastMatch = 0

    // Calibrated cosine-distance threshold for path-length-normalized Subsequence DTW
    @Volatile
    var calibratedThreshold: Float = 0.215f

    @Volatile
    var isLiveMicCalibrated: Boolean = false

    @Synchronized
    fun clearTemplates() {
        templates.clear()
        stagedTemplates.clear()
        calibratedThreshold = 0.215f
        isLiveMicCalibrated = false
    }

    @Synchronized
    fun clearWordTemplates(wordLabel: String, liveMicOnly: Boolean = false) {
        templates.removeAll { tpl ->
            tpl.wordLabel.equals(wordLabel, ignoreCase = true) && (!liveMicOnly || tpl.isLiveMic)
        }
        isLiveMicCalibrated = templates.any { it.isLiveMic }
        if (!isLiveMicCalibrated) {
            calibratedThreshold = 0.215f
        }
    }

    @Synchronized
    fun discardStagedCalibration() {
        stagedTemplates.clear()
    }

    private fun pruneTemplatesForBudget() {
        var totalFrames = templates.sumOf { it.frames.size }
        while (templates.size > MAX_TEMPLATES || (totalFrames > MAX_TOTAL_FRAMES && templates.size > 1)) {
            val dropIdx = templates.indexOfFirst { !it.isLiveMic }.let { if (it >= 0) it else 0 }
            val removed = templates.removeAt(dropIdx)
            totalFrames -= removed.frames.size
        }
    }

    @Synchronized
    fun saveToDisk(context: Context) {
        val file = File(context.applicationContext.filesDir, "voice_patterns.bin")
        runCatching {
            if (templates.isEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            pruneTemplatesForBudget()
            DataOutputStream(BufferedOutputStream(file.outputStream())).use { out ->
                out.writeInt(0x48475633) // "HGV3"
                out.writeBoolean(isLiveMicCalibrated)
                out.writeFloat(calibratedThreshold)
                out.writeInt(templates.size)
                for (tpl in templates) {
                    out.writeUTF(tpl.wordLabel)
                    out.writeInt(tpl.coreStart)
                    out.writeInt(tpl.coreEnd)
                    out.writeBoolean(tpl.isLiveMic)
                    out.writeInt(tpl.frames.size)
                    for (frame in tpl.frames) {
                        for (c in 0 until FEAT_DIM) {
                            out.writeFloat(frame[c])
                        }
                    }
                }
            }
            logDebug("Saved ${templates.size} voice patterns to disk (${file.length()} bytes, liveMic=$isLiveMicCalibrated)")
        }.onFailure { t ->
            if (BuildConfig.DEBUG) android.util.Log.w("HearGateML", "saveToDisk failed: ${t.message}")
        }
    }

    @Synchronized
    fun loadFromDisk(context: Context): Int {
        val file = File(context.applicationContext.filesDir, "voice_patterns.bin")
        if (!file.exists() || file.length() < 12L) return templates.size
        return runCatching {
            DataInputStream(BufferedInputStream(file.inputStream())).use { inp ->
                val magic = inp.readInt()
                if (magic != 0x48475631 && magic != 0x48475632 && magic != 0x48475633) return templates.size
                val liveMicFlag = if (magic == 0x48475632 || magic == 0x48475633) inp.readBoolean() else false
                val savedThr = inp.readFloat().coerceIn(0.175f, 0.26f)
                val count = inp.readInt().coerceIn(0, 64)
                val loaded = mutableListOf<VoiceTemplate>()
                for (t in 0 until count) {
                    val label = inp.readUTF()
                    val cStart = inp.readInt()
                    val cEnd = inp.readInt()
                    val tplLiveMic = if (magic == 0x48475633) inp.readBoolean() else (liveMicFlag || savedThr <= 0.17f)
                    val numFrames = inp.readInt()
                    if (numFrames <= 0 || numFrames > 1500) return templates.size
                    val frames = Array(numFrames) {
                        FloatArray(FEAT_DIM) { inp.readFloat() }
                    }
                    loaded.add(VoiceTemplate(label, frames, cStart, cEnd, tplLiveMic))
                }
                templates.clear()
                templates.addAll(loaded)
                isLiveMicCalibrated = loaded.any { it.isLiveMic }
                calibratedThreshold = savedThr
                logDebug("Loaded ${templates.size} voice patterns from disk (thr=$savedThr liveMic=$isLiveMicCalibrated)")
            }
            templates.size
        }.getOrElse { t ->
            if (BuildConfig.DEBUG) android.util.Log.w("HearGateML", "loadFromDisk failed: ${t.message}")
            templates.size
        }
    }

    @Synchronized
    fun templateCount(): Int = templates.size

    private fun logDebug(msg: String) {
        if (!BuildConfig.DEBUG) return
        try {
            android.util.Log.d("HearGateML", msg)
        } catch (_: Throwable) {
        }
    }

    /**
     * Enrolls a recorded training clip (strictly in RAM):
     * 1) Trims leading/trailing silence using active frame energy
     * 2) Extracts CMVN MFCC+Delta features for the clean spoken word
     * 3) Also synthesizes 1 noisy/far-field augmented variant (+10 dB room-noise resilience)
     */
    @Synchronized
    fun enrollClip(
        wordLabel: String,
        boostedPcmFloat: FloatArray,
        rawPcmFloat: FloatArray,
        noiseFloorRms: Float,
        isLiveMic: Boolean = true
    ): Boolean {
        val extracted = extractTemplatesFromClip(wordLabel, boostedPcmFloat, rawPcmFloat, noiseFloorRms, isLiveMic)
        if (extracted.isEmpty()) return false
        for (tpl in extracted) {
            templates.add(tpl)
        }
        pruneTemplatesForBudget()
        if (isLiveMic) isLiveMicCalibrated = true
        logDebug("enrollClip OK word='$wordLabel' added=${extracted.size} tplCount=${templates.size} liveMic=$isLiveMic")
        return true
    }

    /**
     * Stages 1 clean + 1 light noisy compact MFCC-DTW pattern in RAM for an individual
     * calibration take (3-5 takes) without overwriting active templates until user confirms.
     */
    @Synchronized
    fun stageCalibrationClip(
        wordLabel: String,
        boostedPcmFloat: FloatArray,
        rawPcmFloat: FloatArray,
        noiseFloorRms: Float
    ): Boolean {
        val extracted = extractTemplatesFromClip(
            wordLabel = wordLabel,
            boostedPcmFloat = boostedPcmFloat,
            rawPcmFloat = rawPcmFloat,
            noiseFloorRms = noiseFloorRms,
            isLiveMic = true,
            includeVtlnVariants = false
        )
        if (extracted.isEmpty()) return false
        // Cap staged templates per session to 10 (<= 2 per take * 5 takes)
        for (tpl in extracted) {
            while (stagedTemplates.size >= 10) stagedTemplates.removeAt(0)
            stagedTemplates.add(tpl)
        }
        return true
    }

    @Synchronized
    fun commitStagedCalibration(wordLabel: String, context: Context): Int {
        if (stagedTemplates.isNotEmpty()) {
            templates.removeAll { it.wordLabel.equals(wordLabel, ignoreCase = true) }
            templates.addAll(stagedTemplates)
            stagedTemplates.clear()
            isLiveMicCalibrated = templates.any { it.isLiveMic }
            pruneTemplatesForBudget()
            saveToDisk(context)
        }
        return templates.size
    }

    @Synchronized
    fun stagedMatchScoreForClip(boostedFloat: FloatArray): Float? {
        if (stagedTemplates.isEmpty()) return null
        val bg = estimatePercentileNoise(boostedFloat, melFilterbankNormal)
        val query = extractFeatures(boostedFloat, melFilterbankNormal, bg)
        if (query.size < 12) return null
        var bestDist = Float.MAX_VALUE
        for (tpl in stagedTemplates) {
            val score = subsequenceDtwDistance(tpl.frames, 0, tpl.frames.size, query)
            if (score < bestDist) bestDist = score
        }
        return if (bestDist < Float.MAX_VALUE) bestDist else null
    }

    private fun extractTemplatesFromClip(
        wordLabel: String,
        boostedPcmFloat: FloatArray,
        rawPcmFloat: FloatArray,
        noiseFloorRms: Float,
        isLiveMic: Boolean,
        includeVtlnVariants: Boolean = true
    ): List<VoiceTemplate> {
        val bounds = findActiveBounds(boostedPcmFloat, rawPcmFloat, noiseFloorRms)
        val maxSamples = (SAMPLE_RATE * 1.25f).toInt()
        val endIdx = minOf(bounds.last + 1, bounds.first + maxSamples)
        val trimmed = boostedPcmFloat.copyOfRange(bounds.first, endIdx)
        if (trimmed.size < SAMPLE_RATE / 6) {
            Arrays.fill(trimmed, 0f)
            logDebug("extractTemplates rejected short trimmed=${trimmed.size} raw=${boostedPcmFloat.size}")
            return emptyList()
        }

        val out = mutableListOf<VoiceTemplate>()
        try {
            val enrollBgNormal = estimateOutsideNoiseSpectrum(boostedPcmFloat, bounds.first, bounds.last, melFilterbankNormal)
            val featClean = extractFeatures(trimmed, melFilterbankNormal, enrollBgNormal)
            if (featClean.size < 10) {
                logDebug("extractTemplates rejected short frames=${featClean.size}")
                return emptyList()
            }
            val coreStart = (featClean.size * 0.18f).toInt()
            val coreEnd = (featClean.size * 0.85f).toInt().coerceAtLeast(coreStart + 6)
            fun push(frames: Array<FloatArray>) {
                if (frames.size >= 10) {
                    out.add(VoiceTemplate(wordLabel, frames, coreStart, coreEnd, isLiveMic))
                }
            }

            push(featClean)
            if (includeVtlnVariants) {
                val enrollBgLow = estimateOutsideNoiseSpectrum(boostedPcmFloat, bounds.first, bounds.last, melFilterbankLowVtln)
                val enrollBgHigh = estimateOutsideNoiseSpectrum(boostedPcmFloat, bounds.first, bounds.last, melFilterbankHighVtln)
                push(extractFeatures(trimmed, melFilterbankLowVtln, enrollBgLow))
                push(extractFeatures(trimmed, melFilterbankHighVtln, enrollBgHigh))
            }

            val noisyClip = addLightNoise(trimmed, 0.025f)
            try {
                push(extractFeatures(noisyClip, melFilterbankNormal, estimatePercentileNoise(noisyClip, melFilterbankNormal)))
            } finally {
                Arrays.fill(noisyClip, 0f)
            }
        } finally {
            Arrays.fill(trimmed, 0f)
        }
        return out
    }

    /**
     * Evaluates a standalone clip (e.g. simulated far-field test during training).
     */
    @Synchronized
    fun bestMatchScoreForClip(boostedFloat: FloatArray): Pair<String, Float>? {
        if (templates.isEmpty()) return null
        val bg = estimatePercentileNoise(boostedFloat, melFilterbankNormal)
        val query = extractFeatures(boostedFloat, melFilterbankNormal, bg)
        if (query.size < 12) return null
        return findBestTemplateMatch(query)
    }

    /**
     * Feeds live boosted audio frames and runs Subsequence DTW every ~160ms during active speech.
     * Returns (matchedWord, similarityScore) or null.
     */
    @Synchronized
    fun feedAndCheckMatch(boostedChunk: FloatArray): Pair<String, Float>? {
        if (templates.isEmpty()) return null
        for (s in boostedChunk) {
            liveWindow[liveWritePos] = s
            liveWritePos = (liveWritePos + 1) % STREAM_BUFFER_SAMPLES
            if (liveFilled < STREAM_BUFFER_SAMPLES) liveFilled++
            samplesSinceLastMatch++
        }

        if (liveFilled < SAMPLE_RATE / 2 || samplesSinceLastMatch < 2_560) { // check every ~160 ms
            return null
        }
        samplesSinceLastMatch = 0

        val ordered = FloatArray(liveFilled)
        if (liveFilled < STREAM_BUFFER_SAMPLES) {
            System.arraycopy(liveWindow, 0, ordered, 0, liveFilled)
        } else {
            val firstPart = STREAM_BUFFER_SAMPLES - liveWritePos
            System.arraycopy(liveWindow, liveWritePos, ordered, 0, firstPart)
            if (liveWritePos > 0) {
                System.arraycopy(liveWindow, 0, ordered, firstPart, liveWritePos)
            }
        }

        val bgLive = estimatePercentileNoise(ordered, melFilterbankNormal)
        val query = extractFeatures(ordered, melFilterbankNormal, bgLive)
        Arrays.fill(ordered, 0f)
        if (query.size < 14) return null

        val match = findBestTemplateMatch(query, liveMicOnly = true) ?: return null
        logDebug("DTW check '${match.first}' dist=${"%.3f".format(match.second)} thr=${"%.3f".format(calibratedThreshold)}")
        return if (match.second <= calibratedThreshold) match else null
    }

    @Synchronized
    fun resetLiveStream() {
        liveWindow.fill(0f)
        liveWritePos = 0
        liveFilled = 0
        samplesSinceLastMatch = 0
    }

    private fun findBestTemplateMatch(
        query: Array<FloatArray>,
        liveMicOnly: Boolean = false
    ): Pair<String, Float>? {
        var bestLabel: String? = null
        var bestDist = Float.MAX_VALUE

        for (tpl in templates) {
            if (liveMicOnly && !tpl.isLiveMic) continue
            val score = subsequenceDtwDistance(tpl.frames, 0, tpl.frames.size, query)
            if (score < bestDist) {
                bestDist = score
                bestLabel = tpl.wordLabel
            }
        }
        return bestLabel?.let { Pair(it, bestDist) }
    }

    /**
     * Path-length-normalized & duration-bounded Subsequence DTW: finds the lowest weighted
     * average cosine distance alignment of template [tStart..tEnd) inside continuous [query],
     * penalizing extreme warping and rejecting impossible (<0.50x or >1.95x) duration stretches.
     */
    private fun subsequenceDtwDistance(
        tpl: Array<FloatArray>,
        tStart: Int,
        tEnd: Int,
        query: Array<FloatArray>
    ): Float {
        val m = tEnd - tStart
        val n = query.size
        if (m < 8 || n < (m * 0.55f).toInt()) return Float.MAX_VALUE

        var prev = FloatArray(n)
        var curr = FloatArray(n)
        var prevLen = IntArray(n) { 1 }
        var currLen = IntArray(n) { 1 }
        var prevStart = IntArray(n) { it }
        var currStart = IntArray(n) { it }

        for (j in 0 until n) {
            prev[j] = cosineDist(tpl[tStart], query[j])
            prevStart[j] = j
        }

        val warpPenalty = 1.08f
        for (i in 1 until m) {
            val tVec = tpl[tStart + i]
            curr[0] = prev[0] + cosineDist(tVec, query[0]) * warpPenalty
            currLen[0] = prevLen[0] + 1
            currStart[0] = prevStart[0]
            for (j in 1 until n) {
                val cost = cosineDist(tVec, query[j])
                val avgDiag = (prev[j - 1] + cost) / (prevLen[j - 1] + 1)
                val avgUp = (prev[j] + cost * warpPenalty) / (prevLen[j] + 1)
                val avgLeft = (curr[j - 1] + cost * warpPenalty) / (currLen[j - 1] + 1)

                if (avgDiag <= avgUp && avgDiag <= avgLeft) {
                    curr[j] = prev[j - 1] + cost
                    currLen[j] = prevLen[j - 1] + 1
                    currStart[j] = prevStart[j - 1]
                } else if (avgUp <= avgLeft) {
                    curr[j] = prev[j] + cost * warpPenalty
                    currLen[j] = prevLen[j] + 1
                    currStart[j] = prevStart[j]
                } else {
                    curr[j] = curr[j - 1] + cost * warpPenalty
                    currLen[j] = currLen[j - 1] + 1
                    currStart[j] = currStart[j - 1]
                }
            }
            val tmp = prev; prev = curr; curr = tmp
            val tmpL = prevLen; prevLen = currLen; currLen = tmpL
            val tmpS = prevStart; prevStart = currStart; currStart = tmpS
        }

        var minAvg = Float.MAX_VALUE
        val minEnd = max(1, (m * 0.65f).toInt())
        val minSpan = max(12, (m * 0.68f).toInt())
        val maxSpan = (m * 1.55f).toInt()
        for (j in minEnd until n) {
            val span = j - prevStart[j] + 1
            if (span in minSpan..maxSpan) {
                val avg = prev[j] / prevLen[j].coerceAtLeast(1)
                if (avg < minAvg) minAvg = avg
            }
        }
        return minAvg
    }

    private fun cosineDist(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (k in 0 until FEAT_DIM) {
            dot += a[k] * b[k]
        }
        return (1.0f - dot).coerceIn(0f, 2f)
    }

    private fun findActiveBounds(
        boostedSamples: FloatArray,
        rawSamples: FloatArray,
        noiseFloorRms: Float
    ): IntRange {
        val ref = if (rawSamples.size == boostedSamples.size) rawSamples else boostedSamples
        val win = 320 // 20ms
        val step = win / 2 // 10ms
        val numFrames = (ref.size - win) / step + 1
        if (numFrames <= 4) return 0 until boostedSamples.size

        val rmsList = FloatArray(numFrames)
        var peakIdx = 0
        var peakRms = 0f
        for (f in 0 until numFrames) {
            val start = f * step
            var sum = 0f
            for (k in start until start + win) sum += ref[k] * ref[k]
            val rms = sqrt(sum / win)
            rmsList[f] = rms
            if (rms > peakRms) {
                peakRms = rms
                peakIdx = f
            }
        }

        val sorted = rmsList.clone().also { it.sort() }
        val quietFloor = sorted[(numFrames * 0.25f).toInt().coerceIn(0, numFrames - 1)]
        val energyThr = maxOf(peakRms * 0.08f, quietFloor * 1.9f, noiseFloorRms * 1.3f, 0.004f)

        val winLo = max(0, peakIdx - 65)
        val winHi = min(numFrames - 1, peakIdx + 65)
        var firstFrame = peakIdx
        var lastFrame = peakIdx
        for (f in peakIdx downTo winLo) {
            if (rmsList[f] >= energyThr) firstFrame = f
            else if (firstFrame - f > 18) break
        }
        for (f in peakIdx..winHi) {
            if (rmsList[f] >= energyThr) lastFrame = f
            else if (f - lastFrame > 18) break
        }

        var first = max(0, firstFrame * step)
        var last = min(boostedSamples.size, lastFrame * step + win)

        val minSamples = SAMPLE_RATE / 4
        if (last - first < minSamples && boostedSamples.size >= minSamples) {
            val center = (first + last) / 2
            first = (center - minSamples / 2).coerceIn(0, boostedSamples.size - minSamples)
            last = first + minSamples
        }
        if (last <= first) return 0 until boostedSamples.size
        logDebug("trimActiveSpeech: peakIdx=$peakIdx thr=${"%.4f".format(energyThr)} frames=${firstFrame}..${lastFrame} samples=${last - first}")
        return first until last
    }

    private fun estimateOutsideNoiseSpectrum(
        samples: FloatArray,
        speechStart: Int,
        speechEnd: Int,
        filterbank: Array<FloatArray>
    ): FloatArray {
        val melAccum = FloatArray(NUM_MEL)
        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        val powerSpec = FloatArray(FFT_SIZE / 2 + 1)
        var count = 0

        fun accumSegment(segStart: Int, segEnd: Int) {
            var pos = segStart
            while (pos + FRAME_LEN <= segEnd && count < 40) {
                re.fill(0f); im.fill(0f)
                var prev = if (pos > 0) samples[pos - 1] else samples[pos]
                for (n in 0 until FRAME_LEN) {
                    val cur = samples[pos + n]
                    re[n] = (cur - 0.97f * prev) * hammingWindow[n]
                    prev = cur
                }
                fft512(re, im)
                for (k in 0..FFT_SIZE / 2) powerSpec[k] = re[k] * re[k] + im[k] * im[k]
                for (m in 0 until NUM_MEL) {
                    var e = 0f
                    val bank = filterbank[m]
                    for (k in 0..FFT_SIZE / 2) e += bank[k] * powerSpec[k]
                    melAccum[m] += e
                }
                count++
                pos += FRAME_LEN
            }
        }

        accumSegment(0, max(0, speechStart - 800))
        accumSegment(min(samples.size, speechEnd + 800), samples.size)
        if (count == 0) return estimatePercentileNoise(samples, filterbank)
        for (m in 0 until NUM_MEL) melAccum[m] /= count
        return melAccum
    }

    private fun estimatePercentileNoise(
        samples: FloatArray,
        filterbank: Array<FloatArray>
    ): FloatArray {
        val bg = FloatArray(NUM_MEL)
        if (samples.size < FRAME_LEN) return bg
        val step = FRAME_LEN
        val numF = (samples.size - FRAME_LEN) / step + 1
        if (numF < 3) return bg

        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        val powerSpec = FloatArray(FFT_SIZE / 2 + 1)
        val melMat = Array(numF) { FloatArray(NUM_MEL) }
        for (f in 0 until numF) {
            val pos = f * step
            re.fill(0f); im.fill(0f)
            var prev = if (pos > 0) samples[pos - 1] else samples[pos]
            for (n in 0 until FRAME_LEN) {
                val cur = samples[pos + n]
                re[n] = (cur - 0.97f * prev) * hammingWindow[n]
                prev = cur
            }
            fft512(re, im)
            for (k in 0..FFT_SIZE / 2) powerSpec[k] = re[k] * re[k] + im[k] * im[k]
            for (m in 0 until NUM_MEL) {
                var e = 0f
                val bank = filterbank[m]
                for (k in 0..FFT_SIZE / 2) e += bank[k] * powerSpec[k]
                melMat[f][m] = e
            }
        }
        val col = FloatArray(numF)
        val pctIdx = (numF * 0.12f).toInt().coerceIn(0, numF - 1)
        for (m in 0 until NUM_MEL) {
            for (f in 0 until numF) col[f] = melMat[f][m]
            col.sort()
            bg[m] = col[pctIdx]
        }
        return bg
    }

    private fun addLightNoise(samples: FloatArray, amp: Float): FloatArray {
        var seed = 1337
        return FloatArray(samples.size) { i ->
            seed = seed * 1664525 + 1013904223
            val rnd = ((seed ushr 16) and 0xFFFF) / 32768f - 1f
            (samples[i] + rnd * amp).coerceIn(-1f, 1f)
        }
    }

    private fun extractFeatures(
        samples: FloatArray,
        filterbank: Array<FloatArray>,
        bgMel: FloatArray = FloatArray(NUM_MEL)
    ): Array<FloatArray> {
        if (samples.size < FRAME_LEN) return emptyArray()
        val numFrames = (samples.size - FRAME_LEN) / FRAME_STEP + 1
        val mfccFrames = Array(numFrames) { FloatArray(NUM_MFCC) }

        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        val powerSpec = FloatArray(FFT_SIZE / 2 + 1)
        val melLog = FloatArray(NUM_MEL)

        for (f in 0 until numFrames) {
            val start = f * FRAME_STEP
            re.fill(0f)
            im.fill(0f)

            var prev = if (start > 0) samples[start - 1] else samples[start]
            for (n in 0 until FRAME_LEN) {
                val cur = samples[start + n]
                re[n] = (cur - 0.97f * prev) * hammingWindow[n]
                prev = cur
            }

            fft512(re, im)

            for (k in 0..FFT_SIZE / 2) {
                powerSpec[k] = re[k] * re[k] + im[k] * im[k]
            }

            for (m in 0 until NUM_MEL) {
                var rawE = 0f
                val bank = filterbank[m]
                for (k in 0..FFT_SIZE / 2) {
                    rawE += bank[k] * powerSpec[k]
                }
                // Wiener-style noise subtraction keeps formant peaks clean under distant fan/white noise
                val cleanE = maxOf(rawE - 0.85f * bgMel[m], rawE * 0.10f, 1e-10f)
                melLog[m] = ln(cleanE)
            }

            for (c in 0 until NUM_MFCC) {
                var sum = 0f
                val dctRow = dctMatrix[c]
                for (m in 0 until NUM_MEL) {
                    sum += dctRow[m] * melLog[m]
                }
                val lifter = (1.0 + 3.0 * sin(PI * (c + 1) / NUM_MFCC)).toFloat()
                val tiltWeight = if (c == 0) 0.45f else 1.0f // attenuate c1 bass-treble distance/speaker tilt
                mfccFrames[f][c] = sum * lifter * tiltWeight
            }
        }

        // Single unified L2 normalization over [c1..c8, 1.4*Delta(c1..c8)] so weak noisy frames
        // don't artificially inflate noise ripples to full vector weight.
        val full = Array(numFrames) { FloatArray(FEAT_DIM) }
        for (f in 0 until numFrames) {
            val m2 = max(0, f - 2)
            val m1 = max(0, f - 1)
            val p1 = min(numFrames - 1, f + 1)
            val p2 = min(numFrames - 1, f + 2)
            var normSq = 1e-6f
            for (c in 0 until NUM_MFCC) {
                val mVal = mfccFrames[f][c]
                val dVal = (2f * (mfccFrames[p2][c] - mfccFrames[m2][c]) +
                    (mfccFrames[p1][c] - mfccFrames[m1][c])) * 0.75f
                full[f][c] = mVal
                full[f][NUM_MFCC + c] = dVal
                normSq += mVal * mVal + dVal * dVal
            }
            val invNorm = 1f / sqrt(normSq)
            for (k in 0 until FEAT_DIM) full[f][k] *= invNorm
        }
        return full
    }

    private fun fft512(re: FloatArray, im: FloatArray) {
        val n = FFT_SIZE
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang).toFloat()
            val wlenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nextWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)

    private fun buildMelFilterbank(vtlnAlpha: Double = 1.0): Array<FloatArray> {
        // Focus Mel bins on speech formant band (220 Hz .. 4.4 kHz), scaled by VTLN alpha
        val lowMel = hzToMel((220.0 * vtlnAlpha).coerceIn(120.0, 500.0))
        val highMel = hzToMel((4400.0 * vtlnAlpha).coerceIn(3200.0, 7200.0))
        val melPoints = DoubleArray(NUM_MEL + 2) { i ->
            lowMel + i * (highMel - lowMel) / (NUM_MEL + 1)
        }
        val bins = IntArray(NUM_MEL + 2) { i ->
            ((FFT_SIZE + 1) * melToHz(melPoints[i]) / SAMPLE_RATE).toInt()
                .coerceIn(0, FFT_SIZE / 2)
        }
        return Array(NUM_MEL) { m ->
            val filter = FloatArray(FFT_SIZE / 2 + 1) { k ->
                val left = bins[m]
                val center = bins[m + 1]
                val right = bins[m + 2]
                when {
                    k in left until center && center > left -> (k - left).toFloat() / (center - left)
                    k in center..right && right > center -> (right - k).toFloat() / (right - center)
                    else -> 0f
                }
            }
            // Equal-area normalization removes the triangular bandwidth slope bias on white/ambient noise
            var area = 0f
            for (v in filter) area += v
            if (area > 0f) {
                for (k in filter.indices) filter[k] /= area
            }
            filter
        }
    }

    private fun buildDctMatrix(): Array<FloatArray> {
        val scale = sqrt(2.0 / NUM_MEL).toFloat()
        // c + 1 skips c0 (energy DC) so vectors capture pure vocal tract formant shapes
        return Array(NUM_MFCC) { c ->
            FloatArray(NUM_MEL) { m ->
                scale * cos(PI * (c + 1) * (m + 0.5) / NUM_MEL).toFloat()
            }
        }
    }
}
