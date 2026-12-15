package com.heargate.app.audio

/**
 * Thread-safe 4-second 16 kHz mono circular PCM ring buffer (64,000 samples ≈ 128 KB RAM).
 * Zero audio is ever written to disk.
 */
class PcmRingBuffer(private val capacitySamples: Int = SAMPLE_RATE * BUFFER_SECONDS) {

    companion object {
        const val SAMPLE_RATE = 16_000
        const val BUFFER_SECONDS = 4
        const val PRE_ROLL_SAMPLES = SAMPLE_RATE / 2 // 0.5 seconds = 8,000 samples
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
     * Convenience method to slice audio starting ~0.5s before [triggerSampleIndex].
     */
    fun readWithPreRoll(triggerSampleIndex: Long): ShortArray {
        return readFrom(triggerSampleIndex - PRE_ROLL_SAMPLES)
    }

    @Synchronized
    fun clear() {
        buffer.fill(0)
        writeIndex = 0
        totalSamplesWritten = 0
    }
}
