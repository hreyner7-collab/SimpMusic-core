package com.maxrave.media3.service

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.SessionResult
import com.maxrave.common.MEDIA_CUSTOM_COMMAND
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.media3.service.callback.mapCustomCommandToPlayerEvent
import com.maxrave.media3.service.callback.mapInterceptedPlayerCommand
import com.maxrave.media3.service.callback.playerCommandResultCodeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class SimpleMediaServiceAndSessionTest {
    @Test
    fun `next and previous session commands are intercepted and skip direct player execution to prevent double skip`() {
        val nextEvent = mapInterceptedPlayerCommand(Player.COMMAND_SEEK_TO_NEXT)
        assertEquals(PlayerEvent.Next, nextEvent)
        assertEquals(SessionResult.RESULT_INFO_SKIPPED, playerCommandResultCodeFor(nextEvent))

        val nextItemEvent = mapInterceptedPlayerCommand(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        assertEquals(PlayerEvent.Next, nextItemEvent)
        assertEquals(SessionResult.RESULT_INFO_SKIPPED, playerCommandResultCodeFor(nextItemEvent))

        val prevEvent = mapInterceptedPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS)
        assertEquals(PlayerEvent.Previous, prevEvent)
        assertEquals(SessionResult.RESULT_INFO_SKIPPED, playerCommandResultCodeFor(prevEvent))

        val prevItemEvent = mapInterceptedPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        assertEquals(PlayerEvent.SkipToPrevious, prevItemEvent)
        assertEquals(SessionResult.RESULT_INFO_SKIPPED, playerCommandResultCodeFor(prevItemEvent))
    }

    @Test
    fun `play pause and seek commands pass through to DelegatingForwardingPlayer`() {
        val playPause = mapInterceptedPlayerCommand(Player.COMMAND_PLAY_PAUSE)
        assertNull(playPause)
        assertEquals(SessionResult.RESULT_SUCCESS, playerCommandResultCodeFor(playPause))

        val seekInItem = mapInterceptedPlayerCommand(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        assertNull(seekInItem)
        assertEquals(SessionResult.RESULT_SUCCESS, playerCommandResultCodeFor(seekInItem))
    }

    @Test
    fun `repeat and shuffle custom commands route through MediaPlayerHandler instead of raw delegate`() {
        assertEquals(PlayerEvent.Repeat, mapCustomCommandToPlayerEvent(MEDIA_CUSTOM_COMMAND.REPEAT))
        assertEquals(PlayerEvent.Shuffle, mapCustomCommandToPlayerEvent(MEDIA_CUSTOM_COMMAND.SHUFFLE))
        assertNull(mapCustomCommandToPlayerEvent(MEDIA_CUSTOM_COMMAND.LIKE))
        assertNull(mapCustomCommandToPlayerEvent(MEDIA_CUSTOM_COMMAND.RADIO))
        assertNull(mapCustomCommandToPlayerEvent(MEDIA_CUSTOM_COMMAND.GET_PLATFORM_TOKEN))
    }

    @Test
    fun `onDestroy cleans up session controller and notification callback even when killServiceOnExit is false`() {
        val keepAlivePlan = planServiceDestroyCleanup(shouldReleaseOnTaskRemoved = false)
        assertTrue(keepAlivePlan.clearNotificationCallback)
        assertTrue(keepAlivePlan.releaseControllerFuture)
        assertTrue(keepAlivePlan.releaseMediaSession)
        assertFalse("Must not pause active playback when killServiceOnExit is false", keepAlivePlan.pausePlayer)
        assertFalse("Must not tear down singleton handler when killServiceOnExit is false", keepAlivePlan.releaseHandler)
    }

    @Test
    fun `onDestroy performs full release when killServiceOnExit is true`() {
        val fullReleasePlan = planServiceDestroyCleanup(shouldReleaseOnTaskRemoved = true)
        assertTrue(fullReleasePlan.clearNotificationCallback)
        assertTrue(fullReleasePlan.releaseControllerFuture)
        assertTrue(fullReleasePlan.releaseMediaSession)
        assertTrue(fullReleasePlan.pausePlayer)
        assertTrue(fullReleasePlan.releaseHandler)
    }
}
