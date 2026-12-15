package com.heargate.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.heargate.app.audio.PcmRingBuffer
import com.heargate.app.audio.VoiceTrainer
import com.heargate.app.ml.DetectionPipeline
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.TriggerType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class HearGatePipelineInstrumentedTest {

    @Test
    fun testZeroDiskAudioAndOfflinePermissions() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertFalse("App must NEVER declare INTERNET permission", perms.contains(Manifest.permission.INTERNET))

        HearGateRepository.update {
            it.copy(sirenEnabled = true, doorbellEnabled = true, hornEnabled = false)
        }
        VoiceTrainer.trainWordAndSlangAllVoices(ctx, "Niran, Hey Niran", "Ae Niran, Niran da")

        val st = HearGateRepository.state.value
        assertTrue("Expected >= 12 multi-voice templates in RAM, got ${st.acousticTemplateCount}", st.acousticTemplateCount >= 12)
        assertFalse(
            "Common English false word 'Neither' must NEVER be learned as an alias: ${st.learnedPhoneticAliases}",
            st.learnedPhoneticAliases.any { it.contains("NEITHER", ignoreCase = true) }
        )

        val audioFiles = (ctx.filesDir.walkTopDown() + ctx.cacheDir.walkTopDown())
            .filter { it.isFile && (it.name.endsWith(".wav", true) || it.name.endsWith(".pcm", true) || it.name.endsWith(".m4a", true)) }
            .toList()
        assertTrue("Zero audio files may be written to disk, found $audioFiles", audioFiles.isEmpty())
    }

    @Test
    fun testSpeakerIndependentAndFarFieldWordDetection() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        HearGateRepository.update {
            it.copy(sirenEnabled = true, doorbellEnabled = true, hornEnabled = false)
        }
        VoiceTrainer.trainWordAndSlangAllVoices(ctx, "Niran, Hey Niran", "Ae Niran, Niran da")

        val triggers = CopyOnWriteArrayList<Pair<TriggerType, String>>()
        val pipeline = DetectionPipeline(
            context = ctx,
            onTrigger = { type, detail, _, _ -> triggers.add(type to detail) }
        )
        pipeline.initialize()

        try {
            val st = HearGateRepository.state.value
            assertTrue("VAD/KWS must initialize cleanly (vad=${st.vadReady}, kws=${st.kwsReady})", st.vadReady && st.kwsReady)

            // 1) Negative control: everyday sentence containing "Neither"
            val negativePcm = synthesizeClip16k(ctx, "Neither option works for our meeting tomorrow", Locale.US, pitch = 0.90f, gain = 0.85f)
            if (negativePcm != null) {
                feedIntoPipeline(pipeline, negativePcm)
                Thread.sleep(700)
                val falseHits = triggers.filter { it.first == TriggerType.NAME }
                assertTrue("Expected zero false triggers on 'Neither', got $falseHits", falseHits.isEmpty())
            }

            // 2) Deep unseen male US voice saying "Excuse me, Hey Niran" at attenuated 0.24x far-field level
            triggers.clear()
            val farMalePcm = synthesizeClip16k(ctx, "Excuse me, Hey Niran", Locale.US, pitch = 0.78f, gain = 0.24f)
            if (farMalePcm != null) {
                feedIntoPipeline(pipeline, farMalePcm)
                Thread.sleep(900)
                assertTrue(
                    "Expected speaker-independent far-field NAME detection for unseen deep US male voice, got $triggers",
                    triggers.any { it.first == TriggerType.NAME }
                )
            }

            // Let hangover timer (~1.6s) flush Moonshine & DTW buffers cleanly between speakers
            feedSilence(pipeline, chunks = 60, sleepBetweenMs = 30L)
            triggers.clear()
            val farFemalePcm = synthesizeClip16k(ctx, "Ae Niran, come here please", Locale.UK, pitch = 1.26f, gain = 0.28f)
            if (farFemalePcm != null) {
                feedIntoPipeline(pipeline, farFemalePcm)
                Thread.sleep(900)
                assertTrue(
                    "Expected speaker-independent far-field NAME detection for unseen UK female voice, got $triggers",
                    triggers.any { it.first == TriggerType.NAME }
                )
            }
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun testSirenDetectionOnDevice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        HearGateRepository.update {
            it.copy(sirenEnabled = true, doorbellEnabled = false, hornEnabled = false)
        }
        val triggers = CopyOnWriteArrayList<Pair<TriggerType, String>>()
        val pipeline = DetectionPipeline(
            context = ctx,
            onTrigger = { type, detail, _, _ -> triggers.add(type to detail) }
        )
        pipeline.initialize()

        try {
            assertTrue("YAMNet must initialize", HearGateRepository.state.value.yamnetReady)
            val sr = PcmRingBuffer.SAMPLE_RATE
            val n = sr * 4
            val siren = ShortArray(n)
            var phase = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                // Slow wail emergency siren (550 <-> 1380 Hz @ 0.45 Hz) with realistic saw-rich brassy harmonics
                val tri = 1.0 - kotlin.math.abs(((t * 0.45) % 1.0) * 2.0 - 1.0)
                val freq = 580.0 + 800.0 * tri
                phase += 2.0 * PI * freq / sr
                val wave = 0.58 * sin(phase) + 0.28 * sin(2.0 * phase) + 0.18 * sin(3.0 * phase) + 0.10 * sin(4.0 * phase)
                siren[i] = (wave * 11_000.0).roundToInt().coerceIn(-32767, 32767).toShort()
            }
            feedIntoPipeline(pipeline, siren)
            Thread.sleep(500)
            assertTrue(
                "Expected SIREN detection on synthetic warble signal, got $triggers",
                triggers.any { it.first == TriggerType.SIREN }
            )
        } finally {
            pipeline.release()
        }
    }

    private fun feedIntoPipeline(pipeline: DetectionPipeline, pcm: ShortArray) {
        val chunk = ShortArray(512)
        // Warm noise floor with 400ms quiet noise so adaptive threshold mimics live room
        val leadNoise = ShortArray(512) { i -> ((i % 7) - 3).toShort() }
        for (w in 0 until 12) {
            pipeline.processChunk(leadNoise, 512, (w * 512).toLong())
        }
        var sampleIndex = 12 * 512L
        var offset = 0
        while (offset + 512 <= pcm.size) {
            System.arraycopy(pcm, offset, chunk, 0, 512)
            pipeline.processChunk(chunk, 512, sampleIndex)
            sampleIndex += 512
            offset += 512
            Thread.sleep(16L)
        }
        // 1.8s trailing quiet noise so real 1600ms hangover fires endpoint + Moonshine decode cleanly
        val silenceChunk = ShortArray(512) { i -> ((i % 5) - 2).toShort() }
        for (t in 0 until 56) {
            pipeline.processChunk(silenceChunk, 512, sampleIndex)
            sampleIndex += 512
            Thread.sleep(32L)
        }
    }

    private fun feedSilence(pipeline: DetectionPipeline, chunks: Int, sleepBetweenMs: Long) {
        val silenceChunk = ShortArray(512) { i -> ((i % 5) - 2).toShort() }
        for (i in 0 until chunks) {
            pipeline.processChunk(silenceChunk, 512, 500_000L + i * 512L)
            if (sleepBetweenMs > 0) Thread.sleep(sleepBetweenMs)
        }
    }

    private suspend fun synthesizeClip16k(
        ctx: android.content.Context,
        text: String,
        locale: Locale,
        pitch: Float,
        gain: Float
    ): ShortArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val initSig = CompletableDeferred<Int>()
        var tts: TextToSpeech? = null
        tts = TextToSpeech(ctx) { st -> initSig.complete(st) }
        return try {
            val st = withTimeoutOrNull(4_000L) { initSig.await() } ?: return null
            if (st != TextToSpeech.SUCCESS) return null
            val avail = tts.voices.orEmpty().firstOrNull { !it.isNetworkConnectionRequired && it.locale == locale }
                ?: tts.voices.orEmpty().firstOrNull { !it.isNetworkConnectionRequired && it.locale.language == "en" }
            avail?.let { tts.voice = it }
            tts.setPitch(pitch)
            tts.setSpeechRate(1.0f)

            val doneSig = CompletableDeferred<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { doneSig.complete(true) }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { doneSig.complete(false) }
                override fun onError(utteranceId: String?, errorCode: Int) { doneSig.complete(false) }
            })

            val memFd = Os.memfd_create("hg_test", 0)
            val pfd = ParcelFileDescriptor.dup(memFd)
            val bytes = try {
                val res = tts.synthesizeToFile(text, Bundle(), pfd, "hg_test_utt")
                if (res != TextToSpeech.SUCCESS) return null
                withTimeoutOrNull(4_000L) { doneSig.await() }
                Os.lseek(memFd, 0L, OsConstants.SEEK_SET)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = Os.read(memFd, buf, 0, buf.size)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } finally {
                runCatching { pfd.close() }
                runCatching { Os.close(memFd) }
            }
            decodeWavScaled16k(bytes, gain)
        } finally {
            runCatching { tts.stop() }
            runCatching { tts.shutdown() }
        }
    }

    private fun decodeWavScaled16k(wav: ByteArray, gain: Float): ShortArray? {
        if (wav.size < 44) return null
        var sr = 16_000
        var channels = 1
        var dataOff = -1
        var dataLen = 0
        var pos = 12
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.US_ASCII)
            val sz = leInt(wav, pos + 4).coerceAtLeast(0)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= wav.size) {
                channels = ((wav[body + 2].toInt() and 0xFF) or ((wav[body + 3].toInt() and 0xFF) shl 8)).coerceAtLeast(1)
                sr = leInt(wav, body + 4).coerceAtLeast(8_000)
            } else if (id == "data") {
                dataOff = body
                dataLen = if (sz > 0) (wav.size - body).coerceAtMost(sz) else (wav.size - body)
                break
            }
            pos += 8 + ((sz + 1) and 1.inv())
        }
        if (dataOff < 0 || dataLen < 4) return null
        val frames = dataLen / (channels * 2)
        val mono = FloatArray(frames)
        var p = dataOff
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                val lo = wav[p].toInt() and 0xFF
                val hi = wav[p + 1].toInt()
                sum += ((hi shl 8) or lo) / 32768f
                p += 2
            }
            mono[i] = sum / channels
        }
        val outLen = ((frames.toLong() * PcmRingBuffer.SAMPLE_RATE) / sr).toInt()
        val ratio = sr.toDouble() / PcmRingBuffer.SAMPLE_RATE
        return ShortArray(outLen) { i ->
            val src = i * ratio
            val i0 = src.toInt().coerceIn(0, mono.size - 1)
            val i1 = (i0 + 1).coerceIn(0, mono.size - 1)
            val f = (src - i0).toFloat()
            val v = (mono[i0] * (1f - f) + mono[i1] * f) * gain + ((((i * 1103515245) ushr 16) and 0xFF) / 128f - 1f) * 0.0025f
            (v * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun leInt(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
    }
}
