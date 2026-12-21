package com.maxrave.media3.service.mediasourcefactory

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@UnstableApi
class UnstableNetworkPolicyTest {
    private val policy = LiveStreamAwareLoadErrorHandlingPolicy()

    @Test
    fun `live stream detection fails immediately without retry`() {
        assertEquals(C.TIME_UNSET, policy.computeRetryDelayMs(LiveStreamDetectedException("abc"), 1))
    }

    @Test
    fun `wrapped live stream detection fails immediately without retry`() {
        val wrapped = IOException("outer", LiveStreamDetectedException("xyz"))
        assertEquals(C.TIME_UNSET, policy.computeRetryDelayMs(wrapped, 1))
    }

    @Test
    fun `stream resolution exhausted fails immediately without retry`() {
        assertEquals(C.TIME_UNSET, policy.computeRetryDelayMs(StreamResolutionFailedException("dead123"), 1))
        val wrapped = IOException("outer", StreamResolutionFailedException("dead123"))
        assertEquals(C.TIME_UNSET, policy.computeRetryDelayMs(wrapped, 1))
    }

    @Test
    fun `transient network drops retry up to 8 times with capped exponential backoff`() {
        assertEquals(8, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
        assertEquals(1_000L, policy.computeRetryDelayMs(UnknownHostException("offline"), 1))
        assertEquals(2_000L, policy.computeRetryDelayMs(SocketTimeoutException("timeout"), 2))
        assertEquals(4_000L, policy.computeRetryDelayMs(IOException("reset"), 3))
        assertEquals(5_000L, policy.computeRetryDelayMs(IOException("reset"), 4))
        assertEquals(5_000L, policy.computeRetryDelayMs(IOException("reset"), 8))
        assertEquals(C.TIME_UNSET, policy.computeRetryDelayMs(IOException("reset"), 9))
        assertTrue(LiveStreamAwareLoadErrorHandlingPolicy.MAX_RETRY_DELAY_MS == 5_000L)
    }
}
