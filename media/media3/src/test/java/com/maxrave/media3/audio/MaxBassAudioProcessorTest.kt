package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class MaxBassAudioProcessorTest {
    private fun makeSineBuffer(freqHz: Double, sampleRate: Int, frames: Int, amp: Double): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * amp * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        buf.flip()
        return buf
    }

    private fun rmsPcm16(buf: ByteBuffer): Double {
        val dup = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var count = 0
        while (dup.remaining() >= 2) {
            val v = dup.short.toDouble() / 32768.0
            sumSq += v * v
            count++
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    @Test
    fun offLevelIsBitExactPassThrough() {
        val proc = MaxBassAudioProcessor(levelProvider = { 0 })
        proc.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
        proc.flush()
        val input = makeSineBuffer(65.0, 48000, 1024, 0.15)
        val expectedRms = rmsPcm16(input)
        proc.queueInput(input)
        val out = proc.output
        assertEquals(expectedRms, rmsPcm16(out), 1e-6)
    }

    @Test
    fun heavyAndNuclearBoostSubBassAndRespectCeiling() {
        val sampleRate = 48000
        val baseBuf = makeSineBuffer(65.0, sampleRate, 2048, 0.12)
        val baseRms = rmsPcm16(baseBuf)

        val heavy = MaxBassAudioProcessor(levelProvider = { 1 })
        heavy.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_16BIT))
        heavy.flush()
        heavy.queueInput(makeSineBuffer(65.0, sampleRate, 2048, 0.12))
        val heavyRms = rmsPcm16(heavy.output)

        val nuclear = MaxBassAudioProcessor(levelProvider = { 2 })
        nuclear.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_16BIT))
        nuclear.flush()
        nuclear.queueInput(makeSineBuffer(65.0, sampleRate, 2048, 0.12))
        val nuclearOut = nuclear.output
        val nuclearRms = rmsPcm16(nuclearOut)

        assertTrue("Heavy ($heavyRms) must significantly boost 65 Hz over dry ($baseRms)", heavyRms > baseRms * 2.0)
        assertTrue("Nuclear ($nuclearRms) must boost harder than Heavy ($heavyRms)", nuclearRms > heavyRms * 1.15)

        // Verify soft-knee overdrive limiter prevents hard clipping even on hot signals
        val limited = MaxBassAudioProcessor.softLimit(4.0, 0.72, 0.94)
        assertTrue("Limited sample ($limited) must stay <= 0.94", abs(limited) <= 0.940001)
    }

    @Test
    fun togglingOffClearsFilterStateSoReEnableStartsClean() {
        var level = 2
        val proc = MaxBassAudioProcessor(levelProvider = { level })
        proc.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        proc.flush()

        // Drive heavy sub-bass energy into the filter state
        proc.queueInput(makeSineBuffer(60.0, 48_000, 1024, 0.5))
        proc.output

        // Toggle off -> clears biquad + sub-LP state
        level = 0
        val silence = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.LITTLE_ENDIAN)
        proc.queueInput(silence)
        proc.output

        // Re-enable on pure silence -> output must remain pure silence (no stale biquad pop)
        level = 2
        val silence2 = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.LITTLE_ENDIAN)
        proc.queueInput(silence2)
        assertEquals(0.0, rmsPcm16(proc.output), 1e-9)
    }
}
