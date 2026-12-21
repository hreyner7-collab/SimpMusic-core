package com.maxrave.media3.datasource

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Test

class HeadChunkDataSourceTest {
    @Test
    fun boundedSubrangeClampsToActualTotalLengthAndServesRamHeadPrefix() {
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = 5L * 1024L * 1024L,
                headSize = 131_072,
                totalLength = 3_800_000L,
            )
        assertEquals(3_800_000L, window.resolvedLength)
        assertEquals(131_072L, window.headEndPos)
    }

    @Test
    fun unboundedExternalCdnStreamReturnsKnownTotalLengthAndFullHeadSlice() {
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = C.LENGTH_UNSET.toLong(),
                headSize = 131_072,
                totalLength = 8_420_000L,
            )
        assertEquals(8_420_000L, window.resolvedLength)
        assertEquals(131_072L, window.headEndPos)
    }

    @Test
    fun shortFileSmallerThanHeadChunkCompletesEntirelyInRam() {
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = C.LENGTH_UNSET.toLong(),
                headSize = 64_000,
                totalLength = 64_000L,
            )
        assertEquals(64_000L, window.resolvedLength)
        assertEquals(64_000L, window.headEndPos)
    }

    @Test
    fun midHeadOffsetServesRemainingHeadPrefixThenHandsOffAtHeadEnd() {
        val window =
            computeHeadChunkWindow(
                position = 32_768L,
                requestedLength = 200_000L,
                headSize = 131_072,
                totalLength = 4_000_000L,
            )
        assertEquals(200_000L, window.resolvedLength)
        assertEquals(131_072L, window.headEndPos)
    }
}
