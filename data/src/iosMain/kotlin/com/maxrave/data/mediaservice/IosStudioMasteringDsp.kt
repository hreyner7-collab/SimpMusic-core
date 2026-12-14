package com.maxrave.data.mediaservice

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.ShortVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMutableAudioMix
import platform.AVFoundation.AVMutableAudioMixInputParameters
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.asset
import platform.AVFoundation.audioMix
import platform.AVFoundation.tracksWithMediaType
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsNonInterleaved
import platform.CoreAudioTypes.kAudioFormatFlagIsSignedInteger
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreMedia.CMItemCount
import platform.CoreMedia.CMItemCountVar
import platform.CoreMedia.CMTimeRange
import platform.MediaToolbox.MTAudioProcessingTapCallbacks
import platform.MediaToolbox.MTAudioProcessingTapCreate
import platform.MediaToolbox.MTAudioProcessingTapFlags
import platform.MediaToolbox.MTAudioProcessingTapFlagsVar
import platform.MediaToolbox.MTAudioProcessingTapGetSourceAudio
import platform.MediaToolbox.MTAudioProcessingTapGetStorage
import platform.MediaToolbox.MTAudioProcessingTapRef
import platform.MediaToolbox.MTAudioProcessingTapRefVar
import platform.MediaToolbox.kMTAudioProcessingTapCallbacksVersion_0
import platform.MediaToolbox.kMTAudioProcessingTapCreationFlag_PreEffects
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Live lock-free configuration shared between [IosAvMediaPlayer] (UI/DataStore threads)
 * and active CoreAudio [MTAudioProcessingTap] DSP instances (real-time audio render thread).
 */
internal class IosMasteringConfig {
    /** Default ON — matches Android & Windows PC Studio Mastering default. */
    @Volatile
    var studioMasteringEnabled: Boolean = true

    /** Default OFF — strictly opt-in Fletcher-Munson dynamic loudness compensation. */
    @Volatile
    var dynamicLoudnessEnabled: Boolean = false

    /** Cached `AVAudioSession.sharedInstance().outputVolume` in `0f..1f` (updated off the RT audio thread). */
    @Volatile
    var outputVolume: Float = 1.0f

    @Volatile
    var eqEnabled: Boolean = false

    @Volatile
    var eqBandsDb: FloatArray = FloatArray(EQ_BAND_COUNT)

    @Volatile
    var eqPreampDb: Float = 0f

    @Volatile
    var eqRevision: Int = 0

    fun updateEqualizer(
        bandsDb: List<Float>,
        preampDb: Float,
    ) {
        val copy = FloatArray(EQ_BAND_COUNT)
        var anyNonZero = abs(preampDb) >= 0.05f
        for (i in 0 until EQ_BAND_COUNT) {
            val v = bandsDb.getOrNull(i)?.coerceIn(-15f, 15f) ?: 0f
            copy[i] = v
            if (abs(v) >= 0.05f) anyNonZero = true
        }
        eqBandsDb = copy
        eqPreampDb = preampDb.coerceIn(-15f, 15f)
        eqEnabled = anyNonZero
        eqRevision += 1
    }

    companion object {
        internal const val EQ_BAND_COUNT = 10
        internal val EQ_CENTER_FREQS_HZ =
            doubleArrayOf(
                31.0,
                62.0,
                125.0,
                250.0,
                500.0,
                1_000.0,
                2_000.0,
                4_000.0,
                8_000.0,
                16_000.0,
            )
    }
}

/**
 * iOS-native 64-bit `Double` Apple Digital Masters Studio Mastering + 10-band ISO Equalizer +
 * Opt-in Fletcher-Munson Dynamic Loudness processor running inside a CoreAudio
 * `MTAudioProcessingTap` attached to `AVPlayerItem.audioMix`.
 *
 * Exact acoustic parity with Android `StudioMasteringAudioProcessor.kt` & Desktop `MpvPlayer.kt`:
 * 1. Optional 10-band ISO Equalizer (`31 Hz .. 16 kHz`, Q=1.414) + Preamp (Galaxy Buds3 Pro AutoEQ, etc.)
 * 2. 64-bit Apple Sound Check (`-16 LUFS` RMS leveler, ±3.5 dB range, -40 dBFS silence gate)
 * 3. 28 Hz 2nd-order Butterworth HPF (`Q = 0.7071`)
 * 4. Apple Digital Masters contour:
 *    - `58 Hz` +2.0 dB low-shelf (`Q = 0.707`)
 *    - `240 Hz` -1.2 dB peaking (`Q = 1.05`)
 *    - `3.0 kHz` +1.1 dB peaking (`Q = 0.85`)
 *    - `10.5 kHz` +2.0 dB high-shelf (`Q = 0.707`)
 * 5. Opt-in Fletcher-Munson Dynamic Loudness (OFF by default; active only below 70% output volume,
 *    lifting `55 Hz` up to +3.5 dB and `10.5 kHz` up to +2.4 dB, flattening smoothly above 70%)
 * 6. 7.5 kHz subtle harmonic air sheen (3% mix)
 * 7. 140 Hz Side Mono-Maker + `+16%` M/S stereo soundstage
 * 8. Bluetooth-safe `-1.0 dBTP` (`0.891`) soft-knee `tanh` true-peak limiter
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosStudioMasteringDsp(
    private val config: IosMasteringConfig,
) {
    private var sampleRate: Double = 0.0
    private var channelCount: Int = 0
    private var isFloat: Boolean = true
    private var isNonInterleaved: Boolean = true
    private var isSignedInt16: Boolean = false

    // 5 mastering biquads: [b0, b1, b2, a1, a2]
    private var masteringCoeffs = DoubleArray(MASTERING_STAGE_COUNT * 5)
    private var masteringState = DoubleArray(0)

    // 10-band ISO EQ biquads + preamp linear gain
    private var eqCoeffs = DoubleArray(IosMasteringConfig.EQ_BAND_COUNT * 5)
    private var eqState = DoubleArray(0)
    private var eqPreampGain: Double = 1.0
    private var lastEqRevision: Int = -1

    // Opt-in Fletcher-Munson dynamic loudness (2 biquads: 55 Hz low-shelf + 10.5 kHz high-shelf)
    private var loudnessCoeffs = DoubleArray(LOUDNESS_STAGE_COUNT * 5)
    private var loudnessState = DoubleArray(0)
    private var lastLoudnessVol: Float = -1f
    private var loudnessActive: Boolean = false

    // 140 Hz Side Mono-Maker 1-pole HPF
    private var sideHpAlpha: Double = 0.0
    private var sidePrevIn: Double = 0.0
    private var sidePrevOut: Double = 0.0

    // 7.5 kHz harmonic air sheen 1-pole HPF (per channel)
    private var airHpAlpha: Double = 0.0
    private var airPrevIn = DoubleArray(0)
    private var airPrevOut = DoubleArray(0)

    // Apple Sound Check (-16 LUFS) RMS leveler
    private var rmsEnergy: Double = SOUND_CHECK_TARGET_ENERGY
    private var currentSoundCheckGain: Double = 1.0
    private var rmsAlpha: Double = 0.0
    private var gainSmoothAlpha: Double = 0.0

    fun configure(
        sampleRateHz: Double,
        channels: Int,
        formatFlags: UInt,
        bitsPerChannel: Int,
    ) {
        if (sampleRateHz <= 0.0 || channels <= 0) return
        sampleRate = sampleRateHz
        channelCount = channels
        isFloat = (formatFlags and kAudioFormatFlagIsFloat) != 0u
        isNonInterleaved = (formatFlags and kAudioFormatFlagIsNonInterleaved) != 0u
        isSignedInt16 = !isFloat && (formatFlags and kAudioFormatFlagIsSignedInteger) != 0u && bitsPerChannel == 16

        masteringCoeffs = buildMasteringCoeffs(sampleRateHz)
        masteringState = DoubleArray(channels * MASTERING_STAGE_COUNT * 4)
        eqState = DoubleArray(channels * IosMasteringConfig.EQ_BAND_COUNT * 4)
        loudnessState = DoubleArray(channels * LOUDNESS_STAGE_COUNT * 4)
        lastEqRevision = -1
        lastLoudnessVol = -1f
        loudnessActive = false

        sideHpAlpha = exp(-2.0 * PI * MONO_MAKER_HZ / sampleRateHz)
        sidePrevIn = 0.0
        sidePrevOut = 0.0
        airHpAlpha = exp(-2.0 * PI * AIR_SHEEN_HZ / sampleRateHz)
        airPrevIn = DoubleArray(channels)
        airPrevOut = DoubleArray(channels)

        rmsAlpha = exp(-1.0 / (sampleRateHz * SOUND_CHECK_RMS_TAU_SEC))
        gainSmoothAlpha = exp(-1.0 / (sampleRateHz * SOUND_CHECK_GAIN_TAU_SEC))
        rmsEnergy = SOUND_CHECK_TARGET_ENERGY
        currentSoundCheckGain = 1.0
    }

    fun resetState() {
        masteringState.fill(0.0)
        eqState.fill(0.0)
        loudnessState.fill(0.0)
        sidePrevIn = 0.0
        sidePrevOut = 0.0
        airPrevIn.fill(0.0)
        airPrevOut.fill(0.0)
        rmsEnergy = SOUND_CHECK_TARGET_ENERGY
        currentSoundCheckGain = 1.0
    }

    fun processAudioBufferList(
        bufferList: CPointer<AudioBufferList>,
        frameCount: Int,
    ) {
        if (frameCount <= 0 || sampleRate <= 0.0 || channelCount <= 0) return

        val masteringOn = config.studioMasteringEnabled
        val eqOn = refreshEqIfNeeded()
        // Pure bit-exact bypass when both Studio Mastering and EQ are OFF (true A/B toggle).
        if (!masteringOn && !eqOn) return

        val loudnessOn = if (masteringOn) refreshDynamicLoudness() else false
        val numBuffers = bufferList.pointed.mNumberBuffers.toInt()
        if (numBuffers <= 0) return

        if (isFloat) {
            if (isNonInterleaved && numBuffers >= 2 && channelCount == 2) {
                val bufL = bufferList.pointed.mBuffers[0].mData?.reinterpret<FloatVar>() ?: return
                val bufR = bufferList.pointed.mBuffers[1].mData?.reinterpret<FloatVar>() ?: return
                processStereoFloatNonInterleaved(bufL, bufR, frameCount, masteringOn, eqOn, loudnessOn)
            } else if (!isNonInterleaved && numBuffers >= 1 && channelCount == 2) {
                val buf = bufferList.pointed.mBuffers[0].mData?.reinterpret<FloatVar>() ?: return
                processStereoFloatInterleaved(buf, frameCount, masteringOn, eqOn, loudnessOn)
            } else {
                processGenericFloat(bufferList, numBuffers, frameCount, masteringOn, eqOn, loudnessOn)
            }
        } else if (isSignedInt16) {
            processSignedInt16(bufferList, numBuffers, frameCount, masteringOn, eqOn, loudnessOn)
        }
    }

    private fun processStereoFloatNonInterleaved(
        bufL: CPointer<FloatVar>,
        bufR: CPointer<FloatVar>,
        frameCount: Int,
        masteringOn: Boolean,
        eqOn: Boolean,
        loudnessOn: Boolean,
    ) {
        for (f in 0 until frameCount) {
            var l = bufL[f].toDouble()
            var r = bufR[f].toDouble()

            if (eqOn) {
                l = processChannelBiquads(l * eqPreampGain, 0, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
                r = processChannelBiquads(r * eqPreampGain, 1, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
            }

            if (masteringOn) {
                val scGain = updateSoundCheckGain(0.5 * (l * l + r * r))
                l *= scGain
                r *= scGain

                l = processChannelBiquads(l, 0, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)
                r = processChannelBiquads(r, 1, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)

                if (loudnessOn) {
                    l = processChannelBiquads(l, 0, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                    r = processChannelBiquads(r, 1, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                }

                l += computeAirSheen(l, 0)
                r += computeAirSheen(r, 1)

                val mid = 0.5 * (l + r)
                val rawSide = 0.5 * (l - r)
                val tightSide = sideHpAlpha * (sidePrevOut + rawSide - sidePrevIn)
                sidePrevIn = rawSide
                sidePrevOut = tightSide
                val side = tightSide * STEREO_SIDE_GAIN

                l = mid + side
                r = mid - side
            }

            bufL[f] = softLimitSample(l).toFloat()
            bufR[f] = softLimitSample(r).toFloat()
        }
    }

    private fun processStereoFloatInterleaved(
        buf: CPointer<FloatVar>,
        frameCount: Int,
        masteringOn: Boolean,
        eqOn: Boolean,
        loudnessOn: Boolean,
    ) {
        for (f in 0 until frameCount) {
            val idx = f * 2
            var l = buf[idx].toDouble()
            var r = buf[idx + 1].toDouble()

            if (eqOn) {
                l = processChannelBiquads(l * eqPreampGain, 0, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
                r = processChannelBiquads(r * eqPreampGain, 1, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
            }

            if (masteringOn) {
                val scGain = updateSoundCheckGain(0.5 * (l * l + r * r))
                l *= scGain
                r *= scGain

                l = processChannelBiquads(l, 0, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)
                r = processChannelBiquads(r, 1, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)

                if (loudnessOn) {
                    l = processChannelBiquads(l, 0, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                    r = processChannelBiquads(r, 1, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                }

                l += computeAirSheen(l, 0)
                r += computeAirSheen(r, 1)

                val mid = 0.5 * (l + r)
                val rawSide = 0.5 * (l - r)
                val tightSide = sideHpAlpha * (sidePrevOut + rawSide - sidePrevIn)
                sidePrevIn = rawSide
                sidePrevOut = tightSide
                val side = tightSide * STEREO_SIDE_GAIN

                l = mid + side
                r = mid - side
            }

            buf[idx] = softLimitSample(l).toFloat()
            buf[idx + 1] = softLimitSample(r).toFloat()
        }
    }

    private fun processGenericFloat(
        bufferList: CPointer<AudioBufferList>,
        numBuffers: Int,
        frameCount: Int,
        masteringOn: Boolean,
        eqOn: Boolean,
        loudnessOn: Boolean,
    ) {
        if (isNonInterleaved) {
            val channelsToProcess = minOf(numBuffers, channelCount)
            for (ch in 0 until channelsToProcess) {
                val ptr = bufferList.pointed.mBuffers[ch].mData?.reinterpret<FloatVar>() ?: continue
                for (f in 0 until frameCount) {
                    var s = ptr[f].toDouble()
                    if (eqOn) {
                        s = processChannelBiquads(s * eqPreampGain, ch, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
                    }
                    if (masteringOn) {
                        s = processChannelBiquads(s, ch, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)
                        if (loudnessOn) {
                            s = processChannelBiquads(s, ch, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                        }
                        s += computeAirSheen(s, ch)
                    }
                    ptr[f] = softLimitSample(s).toFloat()
                }
            }
        } else {
            val ptr = bufferList.pointed.mBuffers[0].mData?.reinterpret<FloatVar>() ?: return
            for (f in 0 until frameCount) {
                for (ch in 0 until channelCount) {
                    val idx = f * channelCount + ch
                    var s = ptr[idx].toDouble()
                    if (eqOn) {
                        s = processChannelBiquads(s * eqPreampGain, ch, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
                    }
                    if (masteringOn) {
                        s = processChannelBiquads(s, ch, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)
                        if (loudnessOn) {
                            s = processChannelBiquads(s, ch, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                        }
                        s += computeAirSheen(s, ch)
                    }
                    ptr[idx] = softLimitSample(s).toFloat()
                }
            }
        }
    }

    private fun processSignedInt16(
        bufferList: CPointer<AudioBufferList>,
        numBuffers: Int,
        frameCount: Int,
        masteringOn: Boolean,
        eqOn: Boolean,
        loudnessOn: Boolean,
    ) {
        if (!isNonInterleaved && numBuffers >= 1 && channelCount == 2) {
            val ptr = bufferList.pointed.mBuffers[0].mData?.reinterpret<ShortVar>() ?: return
            for (f in 0 until frameCount) {
                val idx = f * 2
                var l = ptr[idx].toDouble() * INV_PCM16_SCALE
                var r = ptr[idx + 1].toDouble() * INV_PCM16_SCALE

                if (eqOn) {
                    l = processChannelBiquads(l * eqPreampGain, 0, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
                    r = processChannelBiquads(r * eqPreampGain, 1, eqCoeffs, eqState, IosMasteringConfig.EQ_BAND_COUNT)
                }
                if (masteringOn) {
                    val scGain = updateSoundCheckGain(0.5 * (l * l + r * r))
                    l *= scGain
                    r *= scGain
                    l = processChannelBiquads(l, 0, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)
                    r = processChannelBiquads(r, 1, masteringCoeffs, masteringState, MASTERING_STAGE_COUNT)
                    if (loudnessOn) {
                        l = processChannelBiquads(l, 0, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                        r = processChannelBiquads(r, 1, loudnessCoeffs, loudnessState, LOUDNESS_STAGE_COUNT)
                    }
                    l += computeAirSheen(l, 0)
                    r += computeAirSheen(r, 1)
                    val mid = 0.5 * (l + r)
                    val rawSide = 0.5 * (l - r)
                    val tightSide = sideHpAlpha * (sidePrevOut + rawSide - sidePrevIn)
                    sidePrevIn = rawSide
                    sidePrevOut = tightSide
                    val side = tightSide * STEREO_SIDE_GAIN
                    l = mid + side
                    r = mid - side
                }
                ptr[idx] = (softLimitSample(l) * PCM16_SCALE).coerceIn(PCM16_MIN, PCM16_MAX).toInt().toShort()
                ptr[idx + 1] = (softLimitSample(r) * PCM16_SCALE).coerceIn(PCM16_MIN, PCM16_MAX).toInt().toShort()
            }
        }
    }

    private fun refreshEqIfNeeded(): Boolean {
        if (!config.eqEnabled) return false
        val rev = config.eqRevision
        if (rev != lastEqRevision) {
            lastEqRevision = rev
            val bands = config.eqBandsDb
            val fs = sampleRate
            for (i in 0 until IosMasteringConfig.EQ_BAND_COUNT) {
                val gainDb = bands[i].toDouble()
                writePeaking(
                    out = eqCoeffs,
                    offset = i * 5,
                    fs = fs,
                    freqHz = IosMasteringConfig.EQ_CENTER_FREQS_HZ[i],
                    gainDb = gainDb,
                    q = EQ_OCTAVE_Q,
                )
            }
            eqPreampGain = 10.0.pow(config.eqPreampDb.toDouble() / 20.0)
        }
        return true
    }

    private fun refreshDynamicLoudness(): Boolean {
        if (!config.dynamicLoudnessEnabled || sampleRate <= 0.0) {
            loudnessActive = false
            return false
        }
        val vol = config.outputVolume.coerceIn(0f, 1f)
        if (vol >= 0.70f) {
            loudnessActive = false
            return false
        }
        if (!loudnessActive || abs(vol - lastLoudnessVol) >= 0.02f) {
            lastLoudnessVol = vol
            // Smooth Fletcher-Munson scale: 0.0 at >=70% volume -> 1.0 at <=15% volume
            val amount = ((0.70f - vol) / 0.55f).coerceIn(0f, 1f).toDouble()
            val bassDb = 3.5 * amount
            val trebleDb = 2.4 * amount
            writeLowShelf(loudnessCoeffs, 0, sampleRate, freqHz = 55.0, gainDb = bassDb, q = 0.707)
            writeHighShelf(loudnessCoeffs, 5, sampleRate, freqHz = 10_500.0, gainDb = trebleDb, q = 0.707)
            loudnessActive = true
        }
        return true
    }

    private fun updateSoundCheckGain(frameEnergy: Double): Double {
        if (frameEnergy > SOUND_CHECK_GATE_ENERGY) {
            rmsEnergy = rmsAlpha * rmsEnergy + (1.0 - rmsAlpha) * frameEnergy
        }
        val rms = sqrt(rmsEnergy.coerceAtLeast(1e-8))
        val targetGain = (SOUND_CHECK_TARGET_RMS / rms).coerceIn(SOUND_CHECK_MIN_GAIN, SOUND_CHECK_MAX_GAIN)
        currentSoundCheckGain = gainSmoothAlpha * currentSoundCheckGain + (1.0 - gainSmoothAlpha) * targetGain
        return currentSoundCheckGain
    }

    private fun computeAirSheen(
        sample: Double,
        ch: Int,
    ): Double {
        val hp = airHpAlpha * (airPrevOut[ch] + sample - airPrevIn[ch])
        airPrevIn[ch] = sample
        airPrevOut[ch] = hp
        return (tanh(hp * 1.8) - hp * 0.5) * AIR_SHEEN_MIX
    }

    private fun processChannelBiquads(
        input: Double,
        channel: Int,
        c: DoubleArray,
        s: DoubleArray,
        stageCount: Int,
    ): Double {
        var x = input
        val chBase = channel * stageCount * 4
        for (stage in 0 until stageCount) {
            val cb = stage * 5
            val sb = chBase + stage * 4
            val y =
                c[cb] * x +
                    c[cb + 1] * s[sb] +
                    c[cb + 2] * s[sb + 1] -
                    c[cb + 3] * s[sb + 2] -
                    c[cb + 4] * s[sb + 3]
            s[sb + 1] = s[sb]
            s[sb] = x
            s[sb + 3] = s[sb + 2]
            s[sb + 2] = y
            x = y
        }
        return x
    }

    companion object {
        private const val MASTERING_STAGE_COUNT = 5
        private const val LOUDNESS_STAGE_COUNT = 2
        private const val EQ_OCTAVE_Q = 1.4142135623730951
        private const val PCM16_SCALE = 32_767.0
        private const val INV_PCM16_SCALE = 1.0 / 32_768.0
        private const val PCM16_MIN = -32_768.0
        private const val PCM16_MAX = 32_767.0
        private const val STEREO_SIDE_GAIN = 1.16
        private const val MONO_MAKER_HZ = 140.0
        private const val AIR_SHEEN_HZ = 7_500.0
        private const val AIR_SHEEN_MIX = 0.03

        // Apple Sound Check (-16 LUFS equivalent RMS = 0.1585) with gentle ±3.5 dB range
        private const val SOUND_CHECK_TARGET_RMS = 0.1585
        private const val SOUND_CHECK_TARGET_ENERGY = SOUND_CHECK_TARGET_RMS * SOUND_CHECK_TARGET_RMS
        private const val SOUND_CHECK_GATE_ENERGY = 0.0001
        private const val SOUND_CHECK_MIN_GAIN = 0.668
        private const val SOUND_CHECK_MAX_GAIN = 1.496
        private const val SOUND_CHECK_RMS_TAU_SEC = 1.8
        private const val SOUND_CHECK_GAIN_TAU_SEC = 0.8

        // Bluetooth-safe -1.0 dBTP (0.891) soft-knee tanh true-peak limiter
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
            val out = DoubleArray(MASTERING_STAGE_COUNT * 5)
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
            storeNormalized(
                out,
                offset,
                b0 = (1.0 + cosW0) * 0.5,
                b1 = -(1.0 + cosW0),
                b2 = (1.0 + cosW0) * 0.5,
                a0 = 1.0 + alpha,
                a1 = -2.0 * cosW0,
                a2 = 1.0 - alpha,
            )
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
            storeNormalized(
                out,
                offset,
                b0 = 1.0 + alpha * a,
                b1 = -2.0 * cosW0,
                b2 = 1.0 - alpha * a,
                a0 = 1.0 + alpha / a,
                a1 = -2.0 * cosW0,
                a2 = 1.0 - alpha / a,
            )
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
            storeNormalized(
                out,
                offset,
                b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha),
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0),
                b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha),
                a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha,
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0),
                a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha,
            )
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
            storeNormalized(
                out,
                offset,
                b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha),
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0),
                b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha),
                a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha,
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0),
                a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha,
            )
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

@OptIn(ExperimentalForeignApi::class)
private class IosAudioTapHolder(
    val dsp: IosStudioMasteringDsp,
)

@OptIn(ExperimentalForeignApi::class)
private fun tapInit(
    @Suppress("UNUSED_PARAMETER") tap: MTAudioProcessingTapRef?,
    clientInfo: COpaquePointer?,
    tapStorageOut: CPointer<COpaquePointerVar>?,
) {
    if (tapStorageOut != null) {
        tapStorageOut.pointed.value = clientInfo
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun tapFinalize(tap: MTAudioProcessingTapRef?) {
    if (tap == null) return
    val storage = MTAudioProcessingTapGetStorage(tap) ?: return
    storage.asStableRef<IosAudioTapHolder>().dispose()
}

@OptIn(ExperimentalForeignApi::class)
private fun tapPrepare(
    tap: MTAudioProcessingTapRef?,
    @Suppress("UNUSED_PARAMETER") maxFrames: CMItemCount,
    processingFormat: CPointer<AudioStreamBasicDescription>?,
) {
    if (tap == null || processingFormat == null) return
    val storage = MTAudioProcessingTapGetStorage(tap) ?: return
    val holder = storage.asStableRef<IosAudioTapHolder>().get()
    val asbd = processingFormat.pointed
    holder.dsp.configure(
        sampleRateHz = asbd.mSampleRate,
        channels = asbd.mChannelsPerFrame.toInt(),
        formatFlags = asbd.mFormatFlags,
        bitsPerChannel = asbd.mBitsPerChannel.toInt(),
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun tapUnprepare(tap: MTAudioProcessingTapRef?) {
    if (tap == null) return
    val storage = MTAudioProcessingTapGetStorage(tap) ?: return
    val holder = storage.asStableRef<IosAudioTapHolder>().get()
    holder.dsp.resetState()
}

@OptIn(ExperimentalForeignApi::class)
private fun tapProcess(
    tap: MTAudioProcessingTapRef?,
    numberFrames: CMItemCount,
    @Suppress("UNUSED_PARAMETER") flags: MTAudioProcessingTapFlags,
    bufferListInOut: CPointer<AudioBufferList>?,
    numberFramesOut: CPointer<CMItemCountVar>?,
    flagsOut: CPointer<MTAudioProcessingTapFlagsVar>?,
) {
    if (tap == null || bufferListInOut == null || numberFramesOut == null || flagsOut == null) return
    val status =
        MTAudioProcessingTapGetSourceAudio(
            tap = tap,
            numberFrames = numberFrames,
            bufferListInOut = bufferListInOut,
            flagsOut = flagsOut,
            timeRangeOut = null,
            numberFramesOut = numberFramesOut,
        )
    if (status != 0) return
    val frames = numberFramesOut.pointed.value.toInt()
    if (frames <= 0) return
    val storage = MTAudioProcessingTapGetStorage(tap) ?: return
    val holder = storage.asStableRef<IosAudioTapHolder>().get()
    holder.dsp.processAudioBufferList(bufferListInOut, frames)
}

/**
 * Attaches a live CoreAudio [MTAudioProcessingTap] to [item]'s audio track once the asset's
 * tracks finish loading asynchronously. Safe on both remote HTTPS MP4 streams (`aac.saavncdn.com`,
 * `googlevideo.com`) and local files; silently skips if the stream is an HLS manifest where
 * CoreAudio exposes no elementary audio track.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun attachStudioMasteringTap(
    item: AVPlayerItem,
    config: IosMasteringConfig,
) {
    val asset = item.asset
    asset.loadValuesAsynchronouslyForKeys(listOf("tracks")) {
        runCatching {
            val audioTrack =
                asset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as? AVAssetTrack
                    ?: return@runCatching
            val holderRef = StableRef.create(IosAudioTapHolder(IosStudioMasteringDsp(config)))
            memScoped {
                val callbacks = alloc<MTAudioProcessingTapCallbacks>()
                callbacks.version = kMTAudioProcessingTapCallbacksVersion_0
                callbacks.clientInfo = holderRef.asCPointer()
                callbacks.init = staticCFunction(::tapInit)
                callbacks.finalize = staticCFunction(::tapFinalize)
                callbacks.prepare = staticCFunction(::tapPrepare)
                callbacks.unprepare = staticCFunction(::tapUnprepare)
                callbacks.process = staticCFunction(::tapProcess)
                val tapVar = alloc<MTAudioProcessingTapRefVar>()
                val status =
                    MTAudioProcessingTapCreate(
                        allocator = kCFAllocatorDefault,
                        callbacks = callbacks.ptr,
                        flags = kMTAudioProcessingTapCreationFlag_PreEffects,
                        tapOut = tapVar.ptr,
                    )
                val tap = tapVar.value
                if (status == 0 && tap != null) {
                    val params = AVMutableAudioMixInputParameters.audioMixInputParametersWithTrack(audioTrack)
                    params.setAudioTapProcessor(tap)
                    val mix = AVMutableAudioMix()
                    mix.setInputParameters(listOf(params))
                    CFRelease(tap)
                    dispatch_async(dispatch_get_main_queue()) {
                        item.audioMix = mix
                    }
                } else {
                    holderRef.dispose()
                }
            }
        }
    }
}
