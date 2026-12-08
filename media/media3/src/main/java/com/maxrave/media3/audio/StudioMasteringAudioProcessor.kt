package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Android-only 64-bit Studio Mastering [AudioProcessor] designed to deliver rich, open,
 * distortion-free sound across any speaker or headphone:
 *
 * 1. **Acoustic Contour (64-bit RBJ Biquads):**
 *    - 60 Hz Low-Shelf (+1.8 dB, Q=0.707) for deep, controlled sub-bass foundation
 *    - 260 Hz Peaking (-1.0 dB, Q=1.05) to clear boxy low-mid mud
 *    - 3.2 kHz Peaking (+1.3 dB, Q=0.85) for clear vocal and instrument presence
 *    - 11.5 kHz High-Shelf (+2.2 dB, Q=0.707) for open studio air and sparkle
 * 2. **Subtle Mid/Side Soundstage Enhancement (+12% side energy on stereo)** for wide,
 *    natural imaging without hollowing out center vocals or bass.
 * 3. **Transparent Soft-Knee True-Peak Limiter** above -1.2 dBFS asymptotically limited to
 *    -0.1 dBFS via `tanh` — prevents harsh digital clipping even with heavy EQ boosts.
 * 4. **1-LSB TPDF Dithering** before 16-bit PCM quantization for clean low-level detail.
 */
@UnstableApi
class StudioMasteringAudioProcessor(
    private val enabled: () -> Boolean = { true },
) : BaseAudioProcessor() {
    private var sampleRate = 0
    private var channelCount = 0

    // 4 biquad stages: [b0, b1, b2, a1, a2] per stage
    private var coeffs = DoubleArray(STAGE_COUNT * 5)

    // Filter state: [x1, x2, y1, y2] per stage per channel
    private var state = DoubleArray(0)

    // Fast deterministic xorshift32 PRNG for TPDF dither (zero allocation)
    private var rngState: Int = 0x5A17_9C3B

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        coeffs = buildMasteringCoeffs(sampleRate.toDouble())
        state = DoubleArray(channelCount * STAGE_COUNT * 4)
        return inputAudioFormat
    }

    override fun onFlush() {
        state.fill(0.0)
    }

    override fun onReset() {
        sampleRate = 0
        channelCount = 0
        state = DoubleArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val out = replaceOutputBuffer(remaining).order(ByteOrder.LITTLE_ENDIAN)
        if (!enabled() || sampleRate <= 0 || channelCount <= 0) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val inBuf = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val frameSize = channelCount * 2
        val frameCount = remaining / frameSize
        val c = coeffs
        val s = state
        val isStereo = channelCount == 2

        for (f in 0 until frameCount) {
            if (isStereo) {
                var l = inBuf.short.toDouble() * INV_PCM16_SCALE
                var r = inBuf.short.toDouble() * INV_PCM16_SCALE

                l = processChannelBiquads(l, 0, c, s)
                r = processChannelBiquads(r, 1, c, s)

                // Subtle M/S stereo soundstage enhancement (+12% side energy)
                val mid = 0.5 * (l + r)
                val side = 0.5 * (l - r) * STEREO_SIDE_GAIN
                l = softLimitSample(mid + side)
                r = softLimitSample(mid - side)

                out.putShort(quantizeWithTpdf(l))
                out.putShort(quantizeWithTpdf(r))
            } else {
                for (ch in 0 until channelCount) {
                    var sample = inBuf.short.toDouble() * INV_PCM16_SCALE
                    sample = processChannelBiquads(sample, ch, c, s)
                    sample = softLimitSample(sample)
                    out.putShort(quantizeWithTpdf(sample))
                }
            }
        }
        // Copy any trailing partial-frame bytes untouched
        while (inBuf.hasRemaining()) {
            out.put(inBuf.get())
        }
        out.flip()
    }

    private fun processChannelBiquads(
        input: Double,
        channel: Int,
        c: DoubleArray,
        s: DoubleArray,
    ): Double {
        var x = input
        val chBase = channel * STAGE_COUNT * 4
        for (stage in 0 until STAGE_COUNT) {
            val cb = stage * 5
            val sb = chBase + stage * 4
            val b0 = c[cb]
            val b1 = c[cb + 1]
            val b2 = c[cb + 2]
            val a1 = c[cb + 3]
            val a2 = c[cb + 4]

            val x1 = s[sb]
            val x2 = s[sb + 1]
            val y1 = s[sb + 2]
            val y2 = s[sb + 3]

            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            s[sb] = x
            s[sb + 1] = x1
            s[sb + 2] = y
            s[sb + 3] = y1
            x = y
        }
        return x
    }

    private fun quantizeWithTpdf(sample: Double): Short {
        val dither = (nextUniformSigned() + nextUniformSigned()) * 0.5
        val scaled = sample * PCM16_SCALE + dither
        return scaled.coerceIn(PCM16_MIN, PCM16_MAX).toInt().toShort()
    }

    private fun nextUniformSigned(): Double {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = x
        return (x.toDouble() / Int.MAX_VALUE.toDouble())
    }

    companion object {
        private const val STAGE_COUNT = 4
        private const val PCM16_SCALE = 32_767.0
        private const val INV_PCM16_SCALE = 1.0 / 32_768.0
        private const val PCM16_MIN = -32_768.0
        private const val PCM16_MAX = 32_767.0
        private const val STEREO_SIDE_GAIN = 1.12

        // Soft-knee true-peak limiter: linear below -1.2 dBFS, smooth tanh curve to -0.1 dBFS ceiling
        internal const val LIMITER_KNEE = 0.871
        internal const val LIMITER_CEILING = 0.9885

        internal fun softLimitSample(x: Double): Double {
            val absX = if (x < 0.0) -x else x
            if (absX <= LIMITER_KNEE) return x
            val headroom = LIMITER_CEILING - LIMITER_KNEE
            val excess = (absX - LIMITER_KNEE) / headroom
            val limited = LIMITER_KNEE + headroom * tanh(excess)
            return if (x < 0.0) -limited else limited
        }

        internal fun buildMasteringCoeffs(sampleRate: Double): DoubleArray {
            val out = DoubleArray(STAGE_COUNT * 5)
            writeLowShelf(out, 0, sampleRate, freqHz = 60.0, gainDb = 1.8, q = 0.707)
            writePeaking(out, 5, sampleRate, freqHz = 260.0, gainDb = -1.0, q = 1.05)
            writePeaking(out, 10, sampleRate, freqHz = 3_200.0, gainDb = 1.3, q = 0.85)
            writeHighShelf(out, 15, sampleRate, freqHz = 11_500.0, gainDb = 2.2, q = 0.707)
            return out
        }

        private fun writePeaking(
            out: DoubleArray,
            offset: Int,
            fs: Double,
            freqHz: Double,
            gainDb: Double,
            q: Double,
        ) {
            val f = freqHz.coerceAtMost(fs * 0.45)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)

            val b0 = 1.0 + alpha * a
            val b1 = -2.0 * cosW0
            val b2 = 1.0 - alpha * a
            val a0 = 1.0 + alpha / a
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha / a
            storeNormalized(out, offset, b0, b1, b2, a0, a1, a2)
        }

        private fun writeLowShelf(
            out: DoubleArray,
            offset: Int,
            fs: Double,
            freqHz: Double,
            gainDb: Double,
            q: Double,
        ) {
            val f = freqHz.coerceAtMost(fs * 0.45)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

            val b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
            val b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
            val b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
            val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
            val a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
            val a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha
            storeNormalized(out, offset, b0, b1, b2, a0, a1, a2)
        }

        private fun writeHighShelf(
            out: DoubleArray,
            offset: Int,
            fs: Double,
            freqHz: Double,
            gainDb: Double,
            q: Double,
        ) {
            val f = freqHz.coerceAtMost(fs * 0.45)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

            val b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
            val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
            val b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
            val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
            val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
            val a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha
            storeNormalized(out, offset, b0, b1, b2, a0, a1, a2)
        }

        private fun storeNormalized(
            out: DoubleArray,
            offset: Int,
            b0: Double,
            b1: Double,
            b2: Double,
            a0: Double,
            a1: Double,
            a2: Double,
        ) {
            out[offset] = b0 / a0
            out[offset + 1] = b1 / a0
            out[offset + 2] = b2 / a0
            out[offset + 3] = a1 / a0
            out[offset + 4] = a2 / a0
        }
    }
}
