package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class StudioMasteringAudioProcessorTest {
    @Test
    fun softLimiterIsLinearBelowKneeAndClampsHotPeaksBelowCeiling() {
        assertEquals(0.5, StudioMasteringAudioProcessor.softLimitSample(0.5), 1e-9)
        assertEquals(-0.5, StudioMasteringAudioProcessor.softLimitSample(-0.5), 1e-9)

        val hotPos = StudioMasteringAudioProcessor.softLimitSample(2.5)
        val hotNeg = StudioMasteringAudioProcessor.softLimitSample(-2.5)
        assertTrue(hotPos > StudioMasteringAudioProcessor.LIMITER_KNEE)
        assertTrue(hotPos <= StudioMasteringAudioProcessor.LIMITER_CEILING)
        assertEquals(-hotPos, hotNeg, 1e-9)
    }

    @Test
    fun masteringCoeffsAreFiniteAtStandardSampleRates() {
        for (rate in listOf(44_100.0, 48_000.0, 96_000.0)) {
            val coeffs = StudioMasteringAudioProcessor.buildMasteringCoeffs(rate)
            assertEquals(StudioMasteringAudioProcessor.STAGE_COUNT * 5, coeffs.size)
            assertTrue("Non-finite coefficient at $rate Hz", coeffs.all { it.isFinite() })
        }
    }

    @Test
    fun stereoBufferProcessesWithoutOverflowOrSilenceLoss() {
        val processor = StudioMasteringAudioProcessor()
        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        val outFormat = processor.configure(format)
        assertEquals(format, outFormat)
        processor.flush()

        val frames = 512
        val input = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val l = (sin(2.0 * PI * 440.0 * i / 48_000.0) * 16_000.0).toInt().toShort()
            val r = (sin(2.0 * PI * 660.0 * i / 48_000.0) * 16_000.0).toInt().toShort()
            input.putShort(l)
            input.putShort(r)
        }
        input.flip()

        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 4, out.remaining())

        var maxAbs = 0
        while (out.hasRemaining()) {
            val v = abs(out.short.toInt())
            if (v > maxAbs) maxAbs = v
        }
        assertTrue("Expected healthy output amplitude, got $maxAbs", maxAbs in 10_000..29_300)
    }

    @Test
    fun floatOutputAndDynamicLoudnessToggleWorkCleanly() {
        var loudnessOn = false
        val processor =
            StudioMasteringAudioProcessor(
                outputFloat = true,
                dynamicLoudnessEnabled = { loudnessOn },
                volumeFraction = { 0.25f },
            )
        val inFormat = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        val outFormat = processor.configure(inFormat)
        assertEquals(C.ENCODING_PCM_FLOAT, outFormat.encoding)
        processor.flush()

        val frames = 256
        val input = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 60.0 * i / 48_000.0) * 12_000.0).toInt().toShort()
            input.putShort(s)
            input.putShort(s)
        }
        input.flip()

        loudnessOn = true
        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 8, out.remaining())

        var maxAbs = 0f
        while (out.hasRemaining()) {
            val v = abs(out.float)
            assertTrue("Float output must be finite", v.isFinite())
            if (v > maxAbs) maxAbs = v
        }
        assertTrue("Expected float peak <= limiter ceiling, got $maxAbs", maxAbs in 0.1f..0.90f)
    }

    @Test
    fun disabledSameEncodingIsBitExactPassThrough() {
        var enabled = false
        val processor = StudioMasteringAudioProcessor(enabled = { enabled })
        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        processor.flush()

        val frames = 128
        val original = ShortArray(frames * 2) { idx -> ((idx * 137) % 20_000 - 10_000).toShort() }
        val input = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        original.forEach { input.putShort(it) }
        input.flip()

        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 4, out.remaining())
        for (i in original.indices) {
            assertEquals("Disabled StudioMastering must be bit-exact pass-through at sample $i", original[i], out.short)
        }
    }
}
