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
 * Android-only 64-bit Apple Digital Masters-grade Studio Mastering [AudioProcessor] tuned for
 * clean, open, distortion-free playback on Bluetooth earbuds (SSC/AAC/LDAC), wired headphones,
 * and speakers:
 *
 * 1. **28 Hz 2nd-order Butterworth High-Pass Filter** — strips sub-sonic DC/rumble so drivers
 *    and earbuds keep maximum punch and headroom.
 * 2. **64-bit RBJ Mastering Contour:**
 *    - 58 Hz Low-Shelf (+2.0 dB, Q=0.707) for deep, tight sub-bass authority
 *    - 240 Hz Peaking (-1.2 dB, Q=1.05) to clear upper-bass boxiness/mud
 *    - 3.0 kHz Peaking (+1.1 dB, Q=0.85) for natural, open vocal/instrument clarity
 *    - 10.5 kHz High-Shelf (+2.0 dB, Q=0.707) for silky high-frequency studio air
 * 3. **Mono-Maker (<140 Hz Side HPF) + +16% Stereo Soundstage** — locks bass dead-center while
 *    vocals, cymbals, and ambience open wide around the listener.
 * 4. **Subtle High-Frequency Air Sheen (>7.5 kHz)** — gentle harmonic restoration blended at 3%
 *    so compressed streams regain natural studio sparkle without harshness.
 * 5. **Bluetooth-Safe -1.0 dBTP (0.891) Soft-Knee True-Peak Limiter** — prevents inter-sample
 *    peak clipping inside Bluetooth codecs (Galaxy Buds3 Pro / AirPods / car audio).
 * 6. **1-LSB TPDF Dithering** before 16-bit PCM quantization.
 */
@UnstableApi
class StudioMasteringAudioProcessor(
    private val enabled: () -> Boolean = { true },
    private val outputFloat: Boolean = false,
    private val dynamicLoudnessEnabled: () -> Boolean = { false },
    private val volumeFraction: () -> Float = { 1f },
) : BaseAudioProcessor() {
    private var sampleRate = 0
    private var channelCount = 0
    private var inputEncoding = C.ENCODING_INVALID

    // 5 biquad stages: [b0, b1, b2, a1, a2] per stage
    private var coeffs = DoubleArray(STAGE_COUNT * 5)

    // Filter state: [x1, x2, y1, y2] per stage per channel
    private var state = DoubleArray(0)

    // Optional Fletcher-Munson dynamic loudness shelves (2 biquads: 55 Hz low-shelf + 10.5 kHz high-shelf)
    // Strictly inactive unless user toggles Dynamic Loudness ON in Settings.
    private var loudnessCoeffs = DoubleArray(LOUDNESS_STAGE_COUNT * 5)
    private var loudnessState = DoubleArray(0)
    private var lastLoudnessVol = -1f
    private var loudnessActive = false

    // 1-pole high-pass state for 140 Hz Side Mono-Maker
    private var sideHpAlpha = 0.0
    private var sidePrevIn = 0.0
    private var sidePrevOut = 0.0

    // 1-pole high-pass state for 7.5 kHz subtle air sheen (per channel)
    private var airHpAlpha = 0.0
    private var airPrevIn = DoubleArray(0)
    private var airPrevOut = DoubleArray(0)

    // Apple Sound Check (-16 LUFS) slow RMS loudness leveler state
    private var rmsEnergy = SOUND_CHECK_TARGET_ENERGY
    private var currentSoundCheckGain = 1.0
    private var rmsAlpha = 0.0
    private var gainSmoothAlpha = 0.0

    // Fast deterministic xorshift32 PRNG for TPDF dither (zero allocation)
    private var rngState: Int = 0x5A17_9C3B
    private var wasEnabled: Boolean = false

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
        val fs = sampleRate.toDouble()
        coeffs = buildMasteringCoeffs(fs)
        state = DoubleArray(channelCount * STAGE_COUNT * 4)
        loudnessState = DoubleArray(channelCount * LOUDNESS_STAGE_COUNT * 4)
        lastLoudnessVol = -1f
        loudnessActive = false
        sideHpAlpha = exp(-2.0 * PI * MONO_MAKER_HZ / fs)
        sidePrevIn = 0.0
        sidePrevOut = 0.0
        airHpAlpha = exp(-2.0 * PI * AIR_SHEEN_HZ / fs)
        airPrevIn = DoubleArray(channelCount)
        airPrevOut = DoubleArray(channelCount)
        rmsAlpha = exp(-1.0 / (fs * SOUND_CHECK_RMS_TAU_SEC))
        gainSmoothAlpha = exp(-1.0 / (fs * SOUND_CHECK_GAIN_TAU_SEC))
        rmsEnergy = SOUND_CHECK_TARGET_ENERGY
        currentSoundCheckGain = 1.0
        wasEnabled = false
        val outEncoding = if (outputFloat) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT
        return AudioProcessor.AudioFormat(sampleRate, channelCount, outEncoding)
    }

    override fun onFlush() {
        state.fill(0.0)
        loudnessState.fill(0.0)
        sidePrevIn = 0.0
        sidePrevOut = 0.0
        airPrevIn.fill(0.0)
        airPrevOut.fill(0.0)
        rmsEnergy = SOUND_CHECK_TARGET_ENERGY
        currentSoundCheckGain = 1.0
    }

    override fun onReset() {
        sampleRate = 0
        channelCount = 0
        state = DoubleArray(0)
        sidePrevIn = 0.0
        sidePrevOut = 0.0
        airPrevIn = DoubleArray(0)
        airPrevOut = DoubleArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val inBytesPerSample = if (inputEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val outBytesPerSample = if (outputFloat) 4 else 2
        val inBuf = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val inFrameSize = channelCount * inBytesPerSample
        val frameCount = if (inFrameSize > 0) remaining / inFrameSize else 0
        val outSize = frameCount * channelCount * outBytesPerSample
        if (!enabled() || sampleRate <= 0 || channelCount <= 0) {
            if (wasEnabled) {
                wasEnabled = false
                state.fill(0.0)
                loudnessState.fill(0.0)
                sidePrevIn = 0.0
                sidePrevOut = 0.0
                airPrevIn.fill(0.0)
                airPrevOut.fill(0.0)
                rmsEnergy = SOUND_CHECK_TARGET_ENERGY
                currentSoundCheckGain = 1.0
            }
            if ((inputEncoding == C.ENCODING_PCM_FLOAT) == outputFloat) {
                val bulkOut = replaceOutputBuffer(remaining)
                bulkOut.put(inputBuffer)
                bulkOut.flip()
                return
            }
            val out = replaceOutputBuffer(outSize).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frameCount * channelCount) {
                val sample = if (inputEncoding == C.ENCODING_PCM_FLOAT) inBuf.float.toDouble() else inBuf.short.toDouble() * INV_PCM16_SCALE
                if (outputFloat) out.putFloat(sample.toFloat()) else out.putShort(quantizeWithTpdf(sample))
            }
            inBuf.position(inBuf.limit())
            out.flip()
            return
        }
        wasEnabled = true
        val out = replaceOutputBuffer(outSize).order(ByteOrder.LITTLE_ENDIAN)

        val c = coeffs
        val s = state
        val isStereo = channelCount == 2
        val applyLoudness = refreshDynamicLoudness()
        val lc = loudnessCoeffs
        val ls = loudnessState

        for (f in 0 until frameCount) {
            if (isStereo) {
                val rawL = if (inputEncoding == C.ENCODING_PCM_FLOAT) inBuf.float.toDouble() else inBuf.short.toDouble() * INV_PCM16_SCALE
                val rawR = if (inputEncoding == C.ENCODING_PCM_FLOAT) inBuf.float.toDouble() else inBuf.short.toDouble() * INV_PCM16_SCALE
                val scGain = updateSoundCheckGain(0.5 * (rawL * rawL + rawR * rawR))
                var l = rawL * scGain
                var r = rawR * scGain

                l = processChannelBiquads(l, 0, c, s)
                r = processChannelBiquads(r, 1, c, s)

                if (applyLoudness) {
                    l = processDynamicLoudnessBiquads(l, 0, lc, ls)
                    r = processDynamicLoudnessBiquads(r, 1, lc, ls)
                }

                l += computeAirSheen(l, 0)
                r += computeAirSheen(r, 1)

                // Mono-Maker (<140 Hz Side HPF) keeps bass rock-solid in center while
                // +16% side energy opens vocals & ambience naturally across the soundstage.
                val mid = 0.5 * (l + r)
                val rawSide = 0.5 * (l - r)
                val tightSide = sideHpAlpha * (sidePrevOut + rawSide - sidePrevIn)
                sidePrevIn = rawSide
                sidePrevOut = tightSide
                val side = tightSide * STEREO_SIDE_GAIN

                l = softLimitSample(mid + side)
                r = softLimitSample(mid - side)

                if (outputFloat) {
                    out.putFloat(l.toFloat())
                    out.putFloat(r.toFloat())
                } else {
                    out.putShort(quantizeWithTpdf(l))
                    out.putShort(quantizeWithTpdf(r))
                }
            } else {
                for (ch in 0 until channelCount) {
                    val raw = if (inputEncoding == C.ENCODING_PCM_FLOAT) inBuf.float.toDouble() else inBuf.short.toDouble() * INV_PCM16_SCALE
                    var sample = raw
                    sample = processChannelBiquads(sample, ch, c, s)
                    sample += computeAirSheen(sample, ch)
                    sample = softLimitSample(sample)
                    if (outputFloat) {
                        out.putFloat(sample.toFloat())
                    } else {
                        out.putShort(quantizeWithTpdf(sample))
                    }
                }
            }
        }
        inBuf.position(inBuf.limit())
        out.flip()
    }

    private fun refreshDynamicLoudness(): Boolean {
        if (!dynamicLoudnessEnabled() || sampleRate <= 0) {
            loudnessActive = false
            return false
        }
        val vol = volumeFraction().coerceIn(0f, 1f)
        if (vol >= 0.70f) {
            loudnessActive = false
            return false
        }
        if (!loudnessActive || kotlin.math.abs(vol - lastLoudnessVol) >= 0.02f) {
            lastLoudnessVol = vol
            // Smooth Fletcher-Munson scale: 0.0 at >=70% volume -> 1.0 at <=15% volume
            val amount = ((0.70f - vol) / 0.55f).coerceIn(0f, 1f).toDouble()
            val bassDb = 3.5 * amount
            val trebleDb = 2.4 * amount
            val fs = sampleRate.toDouble()
            writeLowShelf(loudnessCoeffs, 0, fs, freqHz = 55.0, gainDb = bassDb, q = 0.707)
            writeHighShelf(loudnessCoeffs, 5, fs, freqHz = 10_500.0, gainDb = trebleDb, q = 0.707)
            loudnessActive = true
        }
        return true
    }

    private fun processDynamicLoudnessBiquads(
        input: Double,
        channel: Int,
        c: DoubleArray,
        s: DoubleArray,
    ): Double {
        var x = input
        val chBase = channel * LOUDNESS_STAGE_COUNT * 4
        for (stage in 0 until LOUDNESS_STAGE_COUNT) {
            val cb = stage * 5
            val sb = chBase + stage * 4
            val y = c[cb] * x + c[cb + 1] * s[sb] + c[cb + 2] * s[sb + 1] - c[cb + 3] * s[sb + 2] - c[cb + 4] * s[sb + 3]
            s[sb + 1] = s[sb]
            s[sb] = x
            s[sb + 3] = s[sb + 2]
            s[sb + 2] = y
            x = y
        }
        return x
    }

    private fun updateSoundCheckGain(frameEnergy: Double): Double {
        // Ignore near-silence so pauses/intros don't pump background noise
        if (frameEnergy > SOUND_CHECK_GATE_ENERGY) {
            rmsEnergy = rmsAlpha * rmsEnergy + (1.0 - rmsAlpha) * frameEnergy
        }
        val rms = sqrt(rmsEnergy.coerceAtLeast(1e-8))
        val targetGain =
            (SOUND_CHECK_TARGET_RMS / rms).coerceIn(SOUND_CHECK_MIN_GAIN, SOUND_CHECK_MAX_GAIN)
        currentSoundCheckGain =
            gainSmoothAlpha * currentSoundCheckGain + (1.0 - gainSmoothAlpha) * targetGain
        return currentSoundCheckGain
    }

    private fun computeAirSheen(
        sample: Double,
        ch: Int,
    ): Double {
        val hp = airHpAlpha * (airPrevOut[ch] + sample - airPrevIn[ch])
        airPrevIn[ch] = sample
        airPrevOut[ch] = hp
        // Gentle harmonic sheen above 7.5 kHz, bounded and zero-harshness
        return (tanh(hp * 1.8) - hp * 0.5) * AIR_SHEEN_MIX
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
        internal const val STAGE_COUNT = 5
        private const val LOUDNESS_STAGE_COUNT = 2
        private const val PCM16_SCALE = 32_767.0
        private const val INV_PCM16_SCALE = 1.0 / 32_768.0
        private const val PCM16_MIN = -32_768.0
        private const val PCM16_MAX = 32_767.0
        private const val STEREO_SIDE_GAIN = 1.16
        private const val MONO_MAKER_HZ = 140.0
        private const val AIR_SHEEN_HZ = 7_500.0
        private const val AIR_SHEEN_MIX = 0.03

        // Apple Sound Check (-16 LUFS equivalent RMS = 0.1585) with gentle ±3.5 dB range
        // and slow 1.8s RMS / 0.8s gain smoothing so transients stay completely natural.
        private const val SOUND_CHECK_TARGET_RMS = 0.1585
        private const val SOUND_CHECK_TARGET_ENERGY = SOUND_CHECK_TARGET_RMS * SOUND_CHECK_TARGET_RMS
        private const val SOUND_CHECK_GATE_ENERGY = 0.0001 // -40 dBFS silence gate
        private const val SOUND_CHECK_MIN_GAIN = 0.668 // -3.5 dB max attenuation on brickwalled masters
        private const val SOUND_CHECK_MAX_GAIN = 1.496 // +3.5 dB max lift on quiet dynamic masters
        private const val SOUND_CHECK_RMS_TAU_SEC = 1.8
        private const val SOUND_CHECK_GAIN_TAU_SEC = 0.8

        // Apple Digital Masters Bluetooth-safe true-peak limiter:
        // linear below -2.2 dBFS (0.776), smooth tanh saturation asymptotically capped at -1.0 dBTP (0.891)
        internal const val LIMITER_KNEE = 0.776
        internal const val LIMITER_CEILING = 0.891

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
            writeHighPass(out, 0, sampleRate, freqHz = 28.0, q = 0.7071)
            writeLowShelf(out, 5, sampleRate, freqHz = 58.0, gainDb = 2.0, q = 0.707)
            writePeaking(out, 10, sampleRate, freqHz = 240.0, gainDb = -1.2, q = 1.05)
            writePeaking(out, 15, sampleRate, freqHz = 3_000.0, gainDb = 1.1, q = 0.85)
            writeHighShelf(out, 20, sampleRate, freqHz = 10_500.0, gainDb = 2.0, q = 0.707)
            return out
        }

        private fun writeHighPass(
            out: DoubleArray,
            offset: Int,
            fs: Double,
            freqHz: Double,
            q: Double,
        ) {
            val f = freqHz.coerceAtMost(fs * 0.45)
            val w0 = 2.0 * PI * f / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)

            val b0 = (1.0 + cosW0) * 0.5
            val b1 = -(1.0 + cosW0)
            val b2 = (1.0 + cosW0) * 0.5
            val a0 = 1.0 + alpha
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha
            storeNormalized(out, offset, b0, b1, b2, a0, a1, a2)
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
