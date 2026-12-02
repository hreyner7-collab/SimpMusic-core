package com.maxrave.media3.service.mediasourcefactory

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@UnstableApi
class UnstableNetworkPolicyTest {
    private val policy = LiveStreamAwareLoadErrorHandlingPolicy()

    private fun errorInfo(
        ex: IOException,
        errorCount: Int,
    ): LoadErrorHandlingPolicy.LoadErrorInfo {
        val loadEvent = LoadEventInfo(1L, DataSpec(Uri.EMPTY), 0L)
        val mediaLoad = MediaLoadData(C.DATA_TYPE_MEDIA)
        return LoadErrorHandlingPolicy.LoadErrorInfo(loadEvent, mediaLoad, ex, errorCount)
    }

    @Test
    fun `live stream detection fails immediately without retry`() {
        val delay = policy.getRetryDelayMsFor(errorInfo(LiveStreamDetectedException("abc"), 1))
        assertEquals(C.TIME_UNSET, delay)
    }

    @Test
    fun `http 403 fails fast so expired stream URLs re-resolve immediately`() {
        val ex =
            HttpDataSource.InvalidResponseCodeException(
                403,
                "Forbidden",
                null,
                emptyMap(),
                DataSpec(Uri.EMPTY),
                ByteArray(0),
            )
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(ex, 1)))
    }

    @Test
    fun `transient network drops retry up to 8 times with capped exponential backoff`() {
        assertEquals(8, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
        assertEquals(1_000L, policy.getRetryDelayMsFor(errorInfo(UnknownHostException("offline"), 1)))
        assertEquals(2_000L, policy.getRetryDelayMsFor(errorInfo(SocketTimeoutException("timeout"), 2)))
        assertEquals(4_000L, policy.getRetryDelayMsFor(errorInfo(IOException("reset"), 3)))
        assertEquals(5_000L, policy.getRetryDelayMsFor(errorInfo(IOException("reset"), 4)))
        assertEquals(5_000L, policy.getRetryDelayMsFor(errorInfo(IOException("reset"), 8)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(IOException("reset"), 9)))
        assertTrue(LiveStreamAwareLoadErrorHandlingPolicy.MAX_RETRY_DELAY_MS == 5_000L)
    }
}
