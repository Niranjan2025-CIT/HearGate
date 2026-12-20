package com.heargate.app.audio

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Hardware-NS Clean Audio Pass-Through Front-End:
 * Passes hardware NoiseSuppressor PCM floats cleanly in [-1f, 1f] without software AGC/gain boosting
 * or shared mutable filter state across frames.
 */
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Clean Speech-Branch Audio Front-End (16 kHz Mono).
 *
 * Applies ONLY an 80 Hz 2nd-order Butterworth high-pass filter (Q = 1/sqrt(2))
 * to remove sub-80 Hz fan/AC rumble while preserving adult male fundamental
 * frequencies (85–160 Hz) for Silero VAD and Moonshine-Tiny-EN.
 *
 * Software AGC is completely OFF so room noise is never pumped across VAD.
 */
class FarFieldAudioFrontEnd(
    sampleRate: Int = 16_000,
    cutoffHz: Double = 80.0
) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    private var z1: Double = 0.0
    private var z2: Double = 0.0

    init {
        val omega0 = 2.0 * PI * cutoffHz / sampleRate.toDouble()
        val cosW = cos(omega0)
        val sinW = sin(omega0)
        val alpha = sinW / sqrt(2.0) // 2nd-order Butterworth: Q = 1 / sqrt(2)
        val a0 = 1.0 + alpha

        b0 = ((1.0 + cosW) / 2.0) / a0
        b1 = (-(1.0 + cosW)) / a0
        b2 = ((1.0 + cosW) / 2.0) / a0
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun processHpfOnly(rawFloat: FloatArray): FloatArray = process(rawFloat)

    fun process(rawFloat: FloatArray): FloatArray {
        if (rawFloat.isEmpty()) return FloatArray(0)
        val out = FloatArray(rawFloat.size)
        for (i in rawFloat.indices) {
            val x = rawFloat[i].toDouble()
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            out[i] = y.toFloat().coerceIn(-1.0f, 1.0f)
        }
        return out
    }

    fun currentNoiseFloorRms(): Float = 0.0f

    fun currentAgcGain(): Float = 1.0f

    fun processForVad(rawFloat: FloatArray): FloatArray = process(rawFloat)

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    fun copyState(): FarFieldAudioFrontEnd {
        val copy = FarFieldAudioFrontEnd()
        copy.z1 = this.z1
        copy.z2 = this.z2
        return copy
    }
}

/**
 * Clean Earphone Playback DSP (strictly separate from the 10x AI AGC path):
 * 1) 2nd-order Butterworth 250 Hz high-pass (cuts fan/wind rumble)
 *    + 2nd-order Butterworth 3,400 Hz low-pass (cuts sharp air/broadband hiss).
 * 2) Smooth playback noise gate (bypassed cleanly when neural denoiser is active on Branch 2).
 * 3) Gentle max 2.8x makeup gain with smooth tanh soft-limiter so speech never clips.
 */
class CleanEarphoneAudioProcessor(
    private val sampleRate: Int = PcmRingBuffer.SAMPLE_RATE,
    private val bypassSilenceGate: Boolean = false
) {
    companion object {
        private const val HPF_HZ = 250.0
        private const val LPF_HZ = 3400.0
        private const val Q_BUTTERWORTH = 0.7071067811865476 // 1 / sqrt(2)
        private const val MAX_PLAYBACK_GAIN = 2.8f
        private const val TARGET_SPEECH_RMS = 0.16f
        private const val SILENCE_GATE_FLOOR = 0.15f
        private const val SOFT_LIMIT_CEIL = 0.88
        private const val FRAME_SIZE = 256
    }

    private val hpfB0: Double
    private val hpfB1: Double
    private val hpfB2: Double
    private val hpfA1: Double
    private val hpfA2: Double

    private val lpfB0: Double
    private val lpfB1: Double
    private val lpfB2: Double
    private val lpfA1: Double
    private val lpfA2: Double

    private var hpfZ1 = 0.0
    private var hpfZ2 = 0.0
    private var lpfZ1 = 0.0
    private var lpfZ2 = 0.0

    private var noiseFloorRms = 0.006f
    private var currentGate = SILENCE_GATE_FLOOR
    private var currentGain = 1.0f
    private var hangoverSamplesLeft = 0
    private var framesSeen = 0
    private val hangoverSamples = (sampleRate * 0.20).toInt()

    private var scratchFloat = FloatArray(0)

    @Volatile
    var lastFrameActive: Boolean = false
        private set

    init {
        val hpfW0 = 2.0 * PI * HPF_HZ / sampleRate
        val hpfCos = cos(hpfW0)
        val hpfAlpha = sin(hpfW0) / (2.0 * Q_BUTTERWORTH)
        val hpfA0 = 1.0 + hpfAlpha
        hpfB0 = (1.0 + hpfCos) / (2.0 * hpfA0)
        hpfB1 = -(1.0 + hpfCos) / hpfA0
        hpfB2 = hpfB0
        hpfA1 = (-2.0 * hpfCos) / hpfA0
        hpfA2 = (1.0 - hpfAlpha) / hpfA0

        val lpfW0 = 2.0 * PI * LPF_HZ / sampleRate
        val lpfCos = cos(lpfW0)
        val lpfAlpha = sin(lpfW0) / (2.0 * Q_BUTTERWORTH)
        val lpfA0 = 1.0 + lpfAlpha
        lpfB0 = (1.0 - lpfCos) / (2.0 * lpfA0)
        lpfB1 = (1.0 - lpfCos) / lpfA0
        lpfB2 = lpfB0
        lpfA1 = (-2.0 * lpfCos) / lpfA0
        lpfA2 = (1.0 - lpfAlpha) / lpfA0
    }

    private fun filterSample(x: Double): Double {
        val hp = hpfB0 * x + hpfZ1
        hpfZ1 = hpfB1 * x - hpfA1 * hp + hpfZ2
        hpfZ2 = hpfB2 * x - hpfA2 * hp

        val lp = lpfB0 * hp + lpfZ1
        lpfZ1 = lpfB1 * hp - lpfA1 * lp + lpfZ2
        lpfZ2 = lpfB2 * hp - lpfA2 * lp
        return lp
    }

    /**
     * Filters and cleans an entire buffered speech slice for 1.25x headphone replay,
     * keeping filter & gate state warm for any subsequent live tail chunks.
     */
    fun processBuffer(raw: ShortArray): ShortArray {
        if (raw.isEmpty()) return ShortArray(0)
        val filtered = FloatArray(raw.size)
        val out = ShortArray(raw.size)
        try {
            for (i in raw.indices) {
                filtered[i] = filterSample(raw[i] / 32768.0).toFloat()
            }

            // Seed noise floor from quietest ~20th-percentile frame so fan noise is suppressed on frame 0
            val numFrames = (raw.size + FRAME_SIZE - 1) / FRAME_SIZE
            val frameRmsList = FloatArray(numFrames)
            var frameCount = 0
            var idx = 0
            while (idx < raw.size) {
                val end = minOf(idx + FRAME_SIZE, raw.size)
                var sumSq = 0f
                for (j in idx until end) {
                    val v = filtered[j]
                    sumSq += v * v
                }
                frameRmsList[frameCount++] = sqrt(sumSq / (end - idx).coerceAtLeast(1))
                idx = end
            }
            if (frameCount > 0) {
                val sorted = frameRmsList.copyOf(frameCount).apply { sort() }
                val p20 = sorted[(frameCount * 0.20f).toInt().coerceIn(0, frameCount - 1)]
                if (p20 > 0.001f) {
                    noiseFloorRms = p20.coerceIn(0.002f, 0.025f)
                }
                framesSeen = maxOf(framesSeen, 8)
            }

            var offset = 0
            var f = 0
            while (offset < raw.size) {
                val blockLen = minOf(FRAME_SIZE, raw.size - offset)
                val frameRms = frameRmsList[f++]
                applyGateAndSoftLimiter(
                    filtered = filtered,
                    srcOffset = offset,
                    dst = out,
                    dstOffset = offset,
                    blockLen = blockLen,
                    frameRms = frameRms,
                    vadProbHint = null
                )
                offset += blockLen
            }
            return out
        } finally {
            Arrays.fill(filtered, 0f)
        }
    }

    /**
     * Streaming clean audio filter for Keep Listening (pass-through) and Replay live tail.
     */
    fun processChunk(
        raw: ShortArray,
        count: Int = raw.size,
        vadProbHint: Float? = null,
        out: ShortArray? = null
    ): ShortArray {
        val len = minOf(count, raw.size).coerceAtLeast(0)
        val dst = if (out != null && out.size >= len) out else ShortArray(len)
        if (len == 0) return dst

        if (scratchFloat.size < len) {
            Arrays.fill(scratchFloat, 0f)
            scratchFloat = FloatArray(len)
        }

        var sumSq = 0f
        for (i in 0 until len) {
            val f = filterSample(raw[i] / 32768.0).toFloat()
            scratchFloat[i] = f
            sumSq += f * f
        }
        val frameRms = sqrt(sumSq / len)
        applyGateAndSoftLimiter(
            filtered = scratchFloat,
            srcOffset = 0,
            dst = dst,
            dstOffset = 0,
            blockLen = len,
            frameRms = frameRms,
            vadProbHint = vadProbHint
        )
        Arrays.fill(scratchFloat, 0, len, 0f)
        return dst
    }

    private fun applyGateAndSoftLimiter(
        filtered: FloatArray,
        srcOffset: Int,
        dst: ShortArray,
        dstOffset: Int,
        blockLen: Int,
        frameRms: Float,
        vadProbHint: Float?
    ) {
        framesSeen++
        noiseFloorRms = when {
            framesSeen <= 8 && vadProbHint == null -> 0.80f * noiseFloorRms + 0.20f * frameRms
            frameRms < noiseFloorRms -> 0.85f * noiseFloorRms + 0.15f * frameRms
            frameRms < noiseFloorRms * 2.5f -> 0.94f * noiseFloorRms + 0.06f * frameRms
            else -> 0.996f * noiseFloorRms + 0.004f * frameRms
        }.coerceIn(0.002f, 0.025f)

        val energySpeech = frameRms > maxOf(noiseFloorRms * 2.1f, 0.011f)
        val vadSpeech = vadProbHint != null && vadProbHint >= 0.30f && frameRms > 0.005f
        val detectedNow = energySpeech || vadSpeech
        lastFrameActive = detectedNow

        if (detectedNow) {
            hangoverSamplesLeft = hangoverSamples
        } else {
            hangoverSamplesLeft = (hangoverSamplesLeft - blockLen).coerceAtLeast(0)
        }
        val gateOpen = detectedNow || hangoverSamplesLeft > 0

        val targetGate = if (bypassSilenceGate || gateOpen) 1.0f else SILENCE_GATE_FLOOR
        val targetGain = if ((bypassSilenceGate && frameRms > 0.008f) || (gateOpen && frameRms > 0.006f)) {
            (TARGET_SPEECH_RMS / frameRms).coerceIn(1.0f, MAX_PLAYBACK_GAIN)
        } else {
            1.0f
        }

        val gateRate = if (targetGate > currentGate) 0.018f else 0.0022f
        val gainRate = if (targetGain < currentGain) 0.015f else 0.003f

        for (i in 0 until blockLen) {
            currentGate += gateRate * (targetGate - currentGate)
            currentGain += gainRate * (targetGain - currentGain)
            val driven = (filtered[srcOffset + i] * currentGain * currentGate).toDouble()
            val limited = SOFT_LIMIT_CEIL * tanh(driven / SOFT_LIMIT_CEIL)
            dst[dstOffset + i] = (limited * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
        }
    }

    fun reset() {
        hpfZ1 = 0.0
        hpfZ2 = 0.0
        lpfZ1 = 0.0
        lpfZ2 = 0.0
        noiseFloorRms = 0.006f
        currentGate = SILENCE_GATE_FLOOR
        currentGain = 1.0f
        hangoverSamplesLeft = 0
        framesSeen = 0
        lastFrameActive = false
        Arrays.fill(scratchFloat, 0f)
    }
}
