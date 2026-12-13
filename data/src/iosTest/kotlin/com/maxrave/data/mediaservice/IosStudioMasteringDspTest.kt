package com.maxrave.data.mediaservice

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosStudioMasteringDspTest {
    @Test
    fun defaultsMatchAndroidAndDesktopParity() {
        val config = IosMasteringConfig()
        assertTrue(config.studioMasteringEnabled, "Studio Mastering must default ON")
        assertFalse(config.dynamicLoudnessEnabled, "Dynamic Loudness (Fletcher-Munson) must default OFF")
        assertFalse(config.eqEnabled, "Equalizer must default flat/off")
    }

    @Test
    fun masteringCoeffsAreFiniteAt44100And48000() {
        for (sr in doubleArrayOf(44_100.0, 48_000.0, 96_000.0)) {
            val coeffs = IosStudioMasteringDsp.buildMasteringCoeffs(sr)
            assertEquals(25, coeffs.size)
            assertTrue(coeffs.all { it.isFinite() }, "All mastering coefficients must be finite at $sr Hz")
        }
    }

    @Test
    fun softLimiterPassesLinearRegionAndCapsAtMinus1Dbtp() {
        assertEquals(0.5, IosStudioMasteringDsp.softLimitSample(0.5), 1e-9)
        assertEquals(-0.75, IosStudioMasteringDsp.softLimitSample(-0.75), 1e-9)

        val peakPos = IosStudioMasteringDsp.softLimitSample(5.0)
        val peakNeg = IosStudioMasteringDsp.softLimitSample(-5.0)
        assertTrue(peakPos > IosStudioMasteringDsp.LIMITER_KNEE && peakPos <= IosStudioMasteringDsp.LIMITER_CEILING + 1e-9)
        assertTrue(peakNeg < -IosStudioMasteringDsp.LIMITER_KNEE && peakNeg >= -IosStudioMasteringDsp.LIMITER_CEILING - 1e-9)
        assertEquals(peakPos, abs(peakNeg), 1e-9)
    }

    @Test
    fun galaxyBuds3ProAutoEqConfiguresAndClearsCleanly() {
        val config = IosMasteringConfig()
        val buds3Bands = listOf(-1.5f, -2.2f, -1.8f, -0.6f, 0.4f, 0.6f, 1.8f, -1.4f, -1.6f, 0.8f)
        config.updateEqualizer(buds3Bands, preampDb = -1.8f)
        assertTrue(config.eqEnabled)
        assertEquals(-1.8f, config.eqPreampDb)
        assertEquals(-1.5f, config.eqBandsDb[0])
        assertEquals(0.8f, config.eqBandsDb[9])

        config.updateEqualizer(emptyList(), preampDb = 0f)
        assertFalse(config.eqEnabled)
    }
}
