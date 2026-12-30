package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Zero-allocation 64-bit MAX BASS / Sub-Overdrive [AudioProcessor] for Android.
 *
 * Levels:
 * - `0` = Off (fast pass-through, zero DSP overhead)
 * - `1` = Heavy (+10.0 dB sub-bass shelf @ 68 Hz, +4.5 dB punch @ 105 Hz, -2.0 dB mud cut @ 280 Hz,
 *         +12% sub-harmonic enhancer, 0.92 soft-knee overdrive limiter)
 * - `2` = Nuclear (+15.0 dB sub-bass shelf @ 72 Hz, +6.5 dB punch @ 110 Hz, -2.8 dB mud cut @ 290 Hz,
 *         +22% sub-harmonic enhancer, 0.94 soft-knee overdrive limiter)
 */
@UnstableApi
class MaxBassAudioProcessor(
    private val levelProvider: () -> Int = { 0 },
    private val outputFloat: Boolean = false,
) : BaseAudioProcessor() {
    private var sampleRate = 0
    private var channelCount = 0
    private var inputEncoding = C.ENCODING_INVALID

    private var activeLevel = 0
    // 4 biquad stages: [HPF 22-24Hz, LowShelf 68-72Hz, Punch Peak 105-110Hz, Mud Cut 280-290Hz]
    private var coeffs = DoubleArray(STAGE_COUNT * 5)
    private var state = DoubleArray(0)

    // 1-pole LPF state per channel for extracting <110 Hz sub energy into the harmonic generator
    private var subLpAlpha = 0.0
    private var subLpState = DoubleArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        if ((enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) ||
            inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        inputEncoding = enc
        state = DoubleArray(channelCount * STAGE_COUNT * 4)
        subLpState = DoubleArray(channelCount)
        subLpAlpha = exp(-2.0 * PI * 110.0 / sampleRate.toDouble())
        activeLevel = -1
        refreshLevelIfNeeded()
        val outEncoding = if (outputFloat) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT
        return AudioProcessor.AudioFormat(sampleRate, channelCount, outEncoding)
    }

    override fun onFlush() {
        state.fill(0.0)
        subLpState.fill(0.0)
    }

    override fun onReset() {
        sampleRate = 0
        channelCount = 0
        state = DoubleArray(0)
        subLpState = DoubleArray(0)
        activeLevel = 0
    }

    private fun refreshLevelIfNeeded(): Int {
        val lvl = levelProvider().coerceIn(0, 2)
        if (lvl != activeLevel && sampleRate > 0) {
            val wasActive = activeLevel > 0
            activeLevel = lvl
            if (lvl > 0) {
                coeffs = buildCoeffs(sampleRate.toDouble(), lvl)
            } else if (wasActive) {
                state.fill(0.0)
                subLpState.fill(0.0)
            }
        }
        return lvl
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val lvl = refreshLevelIfNeeded()
        if (lvl <= 0 || sampleRate <= 0 || channelCount <= 0) {
            // Fast pass-through when MAX BASS is Off
            if ((inputEncoding == C.ENCODING_PCM_FLOAT) == outputFloat) {
                val out = replaceOutputBuffer(remaining)
                out.put(inputBuffer)
                out.flip()
                return
            }
            val inBytesPerSample = if (inputEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
            val outBytesPerSample = if (outputFloat) 4 else 2
            val inBuf = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
            val totalSamples = remaining / inBytesPerSample
            val out = replaceOutputBuffer(totalSamples * outBytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples) {
                val s = if (inputEncoding == C.ENCODING_PCM_FLOAT) inBuf.float.toDouble() else inBuf.short.toDouble() * INV_PCM16_SCALE
                if (outputFloat) out.putFloat(s.toFloat()) else out.putShort(toPcm16(s))
            }
            inBuf.position(inBuf.limit())
            out.flip()
            return
        }

        val inBytesPerSample = if (inputEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val outBytesPerSample = if (outputFloat) 4 else 2
        val inBuf = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val inFrameSize = channelCount * inBytesPerSample
        val frameCount = if (inFrameSize > 0) remaining / inFrameSize else 0
        val out = replaceOutputBuffer(frameCount * channelCount * outBytesPerSample).order(ByteOrder.LITTLE_ENDIAN)

        val c = coeffs
        val st = state
        val lpA = subLpAlpha
        val lpB = 1.0 - lpA
        val lpSt = subLpState
        val harmonicBlend = if (lvl == 2) 0.22 else 0.12
        val harmonicDrive = if (lvl == 2) 2.8 else 2.0
        val ceiling = if (lvl == 2) 0.94 else 0.92
        val knee = 0.72

        for (f in 0 until frameCount) {
            for (ch in 0 until channelCount) {
                var x =
                    if (inputEncoding == C.ENCODING_PCM_FLOAT) {
                        inBuf.float.toDouble()
                    } else {
                        inBuf.short.toDouble() * INV_PCM16_SCALE
                    }

                // 4 cascaded 64-bit biquad stages
                var stageOffset = ch * STAGE_COUNT * 4
                var coeffOffset = 0
                for (stage in 0 until STAGE_COUNT) {
                    val b0 = c[coeffOffset]
                    val b1 = c[coeffOffset + 1]
                    val b2 = c[coeffOffset + 2]
                    val a1 = c[coeffOffset + 3]
                    val a2 = c[coeffOffset + 4]

                    val x1 = st[stageOffset]
                    val x2 = st[stageOffset + 1]
                    val y1 = st[stageOffset + 2]
                    val y2 = st[stageOffset + 3]

                    val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                    st[stageOffset] = x
                    st[stageOffset + 1] = x1
                    st[stageOffset + 2] = y
                    st[stageOffset + 3] = y1

                    x = y
                    stageOffset += 4
                    coeffOffset += 5
                }

                // MaxxBass-style sub-harmonic enhancer so phone/laptop speakers hit like a subwoofer
                val sub = lpA * lpSt[ch] + lpB * x
                lpSt[ch] = sub
                val warmHarmonic = tanh(sub * harmonicDrive) - sub
                x += warmHarmonic * harmonicBlend

                // Soft-knee overdrive ceiling limiter (zero harsh square-wave clipping)
                val limited = softLimit(x, knee, ceiling)
                if (outputFloat) {
                    out.putFloat(limited.toFloat())
                } else {
                    out.putShort(toPcm16(limited))
                }
            }
        }
        inBuf.position(inBuf.limit())
        out.flip()
    }

    companion object {
        const val STAGE_COUNT = 4
        private const val INV_PCM16_SCALE = 1.0 / 32768.0

        internal fun softLimit(
            x: Double,
            knee: Double,
            ceiling: Double,
        ): Double {
            val absX = kotlin.math.abs(x)
            if (absX <= knee) return x
            val headroom = (ceiling - knee).coerceAtLeast(1e-6)
            val shaped = knee + headroom * tanh((absX - knee) / headroom)
            return if (x >= 0.0) shaped else -shaped
        }

        private fun toPcm16(sample: Double): Short =
            (sample.coerceIn(-1.0, 1.0) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()

        internal fun buildCoeffs(
            fs: Double,
            level: Int,
        ): DoubleArray {
            val out = DoubleArray(STAGE_COUNT * 5)
            val isNuclear = level >= 2
            writeHpf(out, 0, fs, if (isNuclear) 22.0 else 24.0, 0.7071)
            writeLowShelf(out, 5, fs, if (isNuclear) 72.0 else 68.0, if (isNuclear) 15.0 else 10.0, if (isNuclear) 0.65 else 0.68)
            writePeaking(out, 10, fs, if (isNuclear) 110.0 else 105.0, if (isNuclear) 6.5 else 4.5, if (isNuclear) 0.95 else 1.0)
            writePeaking(out, 15, fs, if (isNuclear) 290.0 else 280.0, if (isNuclear) -2.8 else -2.0, 1.1)
            return out
        }

        private fun writeHpf(out: DoubleArray, off: Int, fs: Double, f0: Double, q: Double) {
            val w0 = 2.0 * PI * f0 / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            out[off] = ((1.0 + cosW0) / 2.0) / a0
            out[off + 1] = -(1.0 + cosW0) / a0
            out[off + 2] = ((1.0 + cosW0) / 2.0) / a0
            out[off + 3] = (-2.0 * cosW0) / a0
            out[off + 4] = (1.0 - alpha) / a0
        }

        private fun writeLowShelf(out: DoubleArray, off: Int, fs: Double, f0: Double, gainDb: Double, q: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f0 / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
            out[off] = (a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0
            out[off + 1] = (2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)) / a0
            out[off + 2] = (a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0
            out[off + 3] = (-2.0 * ((a - 1.0) + (a + 1.0) * cosW0)) / a0
            out[off + 4] = ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0
        }

        private fun writePeaking(out: DoubleArray, off: Int, fs: Double, f0: Double, gainDb: Double, q: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f0 / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            out[off] = (1.0 + alpha * a) / a0
            out[off + 1] = (-2.0 * cosW0) / a0
            out[off + 2] = (1.0 - alpha * a) / a0
            out[off + 3] = (-2.0 * cosW0) / a0
            out[off + 4] = (1.0 - alpha / a) / a0
        }
    }
}
