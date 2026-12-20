package com.heargate.app.audio

import java.util.Arrays

/**
 * Thread-safe 4-second 16 kHz mono circular PCM ring buffer (64,000 samples ≈ 128 KB RAM).
 * Stores clean hardware-NS capture audio strictly separated from the 10x AI AGC path.
 * Zero audio is ever written to disk.
 */
class PcmRingBuffer(private val capacitySamples: Int = SAMPLE_RATE * BUFFER_SECONDS) {

    companion object {
        const val SAMPLE_RATE = 16_000
        const val BUFFER_SECONDS = 4
        const val PRE_ROLL_SAMPLES = SAMPLE_RATE / 2 // 0.5 seconds = 8,000 samples
        const val PRE_ROLL_200MS_SAMPLES = SAMPLE_RATE / 5 // 200 ms = 3,200 samples
        const val PRE_ROLL_250MS_SAMPLES = SAMPLE_RATE / 4 // 250 ms = 4,000 samples
        const val PRE_ROLL_300MS_SAMPLES = 4_800 // 300 ms at 16 kHz
        const val PRE_ROLL_450MS_SAMPLES = 7_200 // 450 ms at 16 kHz (prevents "Hey" clipping)
    }

    private val buffer = ShortArray(capacitySamples)
    private var writeIndex = 0
    private var totalSamplesWritten: Long = 0

    @Synchronized
    fun write(samples: ShortArray, count: Int = samples.size) {
        val len = minOf(count, samples.size)
        for (i in 0 until len) {
            buffer[writeIndex] = samples[i]
            writeIndex = (writeIndex + 1) % capacitySamples
        }
        totalSamplesWritten += len
    }

    @Synchronized
    fun currentSampleIndex(): Long = totalSamplesWritten

    /**
     * Slices audio starting from [startSampleIndex] up to the latest written sample.
     * Clamps to the available 4-second window.
     */
    @Synchronized
    fun readFrom(startSampleIndex: Long): ShortArray {
        val available = minOf(totalSamplesWritten, capacitySamples.toLong()).toInt()
        if (available == 0) return ShortArray(0)

        val oldestSampleIndex = totalSamplesWritten - available
        val clampedStart = maxOf(startSampleIndex, oldestSampleIndex)
        val samplesToRead = (totalSamplesWritten - clampedStart).toInt().coerceIn(0, available)
        if (samplesToRead == 0) return ShortArray(0)

        val result = ShortArray(samplesToRead)
        var readPos = (writeIndex - samplesToRead + capacitySamples) % capacitySamples
        for (i in 0 until samplesToRead) {
            result[i] = buffer[readPos]
            readPos = (readPos + 1) % capacitySamples
        }
        return result
    }

    /**
     * Reads up to [sampleCount] samples ending immediately BEFORE [endSampleIndexExclusive]
     * so ~250 ms VAD pre-roll never overlaps or duplicates the waking chunk.
     */
    @Synchronized
    fun readPreRollBefore(
        endSampleIndexExclusive: Long,
        sampleCount: Int = PRE_ROLL_250MS_SAMPLES
    ): ShortArray {
        val available = minOf(totalSamplesWritten, capacitySamples.toLong()).toInt()
        if (available == 0 || sampleCount <= 0) return ShortArray(0)

        val oldestSampleIndex = totalSamplesWritten - available
        val clampedEnd = endSampleIndexExclusive.coerceIn(oldestSampleIndex, totalSamplesWritten)
        val desiredStart = (clampedEnd - sampleCount).coerceAtLeast(oldestSampleIndex)
        val toRead = (clampedEnd - desiredStart).toInt().coerceIn(0, available)
        if (toRead <= 0) return ShortArray(0)

        val result = ShortArray(toRead)
        val distFromWrite = (totalSamplesWritten - desiredStart).toInt()
        var readPos = (writeIndex - distFromWrite + capacitySamples) % capacitySamples
        for (i in 0 until toRead) {
            result[i] = buffer[readPos]
            readPos = (readPos + 1) % capacitySamples
        }
        return result
    }

    /**
     * Convenience method to slice audio starting ~0.5s before [triggerSampleIndex].
     */
    fun readWithPreRoll(triggerSampleIndex: Long): ShortArray {
        return readFrom(triggerSampleIndex - PRE_ROLL_SAMPLES)
    }

    /**
     * Reads clean audio for earphone 1.25x replay (bandpass + ~15% silence noise gate + soft-limited <=2.8x gain)
     * and zero-wipes the intermediate raw slice from RAM.
     */
    fun readCleanForPlayback(
        startSampleIndex: Long,
        processor: CleanEarphoneAudioProcessor = CleanEarphoneAudioProcessor()
    ): ShortArray {
        val raw = readFrom(startSampleIndex)
        if (raw.isEmpty()) return raw
        return try {
            processor.processBuffer(raw)
        } finally {
            Arrays.fill(raw, 0.toShort())
        }
    }

    @Synchronized
    fun clear() {
        Arrays.fill(buffer, 0.toShort())
        writeIndex = 0
        totalSamplesWritten = 0
    }
}
