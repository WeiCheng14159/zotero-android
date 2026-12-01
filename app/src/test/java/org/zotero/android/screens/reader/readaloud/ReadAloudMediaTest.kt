package org.zotero.android.screens.reader.readaloud

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudMediaTest {

    private val playing = ReadAloudState(
        phase = ReadAloudPhase.playing,
        currentIndex = 4,
        segmentCount = 10,
        elapsedMs = 12_000L,
        totalMs = 60_000L,
        speed = 1.5f,
        pageIndex = 2,
        title = "A paper",
    )

    private fun has(actions: Long, action: Long) = actions and action == action

    @Test
    fun `phases map to platform playback states`() {
        val expected = mapOf(
            ReadAloudPhase.closed to PlaybackState.STATE_NONE,
            ReadAloudPhase.preparing to PlaybackState.STATE_BUFFERING,
            ReadAloudPhase.playing to PlaybackState.STATE_PLAYING,
            ReadAloudPhase.paused to PlaybackState.STATE_PAUSED,
            ReadAloudPhase.finished to PlaybackState.STATE_STOPPED,
            ReadAloudPhase.failed to PlaybackState.STATE_ERROR,
        )
        expected.forEach { (phase, platform) ->
            assertEquals(phase.name, platform, ReadAloudMedia.mediaState(playing.copy(phase = phase)).playbackState)
        }
    }

    @Test
    fun `playing offers pause, skipping and seeking but not play`() {
        val actions = ReadAloudMedia.mediaState(playing).actions
        listOf(
            PlaybackState.ACTION_PAUSE,
            PlaybackState.ACTION_PLAY_PAUSE,
            PlaybackState.ACTION_SKIP_TO_NEXT,
            PlaybackState.ACTION_SKIP_TO_PREVIOUS,
            PlaybackState.ACTION_SEEK_TO,
            PlaybackState.ACTION_STOP,
        ).forEach { assertTrue(it.toString(), has(actions, it)) }
        assertFalse(has(actions, PlaybackState.ACTION_PLAY))
    }

    @Test
    fun `paused and finished offer play instead of pause`() {
        listOf(ReadAloudPhase.paused, ReadAloudPhase.finished).forEach { phase ->
            val actions = ReadAloudMedia.mediaState(playing.copy(phase = phase)).actions
            assertTrue(has(actions, PlaybackState.ACTION_PLAY))
            assertFalse(has(actions, PlaybackState.ACTION_PAUSE))
            assertTrue(has(actions, PlaybackState.ACTION_SEEK_TO))
        }
    }

    @Test
    fun `preparing only offers stop`() {
        val actions = ReadAloudMedia.mediaState(playing.copy(phase = ReadAloudPhase.preparing, segmentCount = 0)).actions
        assertEquals(PlaybackState.ACTION_STOP, actions)
    }

    @Test
    fun `failed offers retry through play but no seeking`() {
        val actions = ReadAloudMedia.mediaState(playing.copy(phase = ReadAloudPhase.failed, segmentCount = 0)).actions
        assertTrue(has(actions, PlaybackState.ACTION_PLAY))
        assertFalse(has(actions, PlaybackState.ACTION_SEEK_TO))
        assertFalse(has(actions, PlaybackState.ACTION_SKIP_TO_NEXT))
    }

    @Test
    fun `position advances at real time while playing since elapsed time is already speed scaled`() {
        val media = ReadAloudMedia.mediaState(playing)
        assertEquals(12_000L, media.positionMs)
        assertEquals(1f, media.positionSpeed)
        assertEquals(0f, ReadAloudMedia.mediaState(playing.copy(phase = ReadAloudPhase.paused)).positionSpeed)
    }

    @Test
    fun `refresh key ignores elapsed time but tracks what the notification shows`() {
        val key = ReadAloudMedia.refreshKey(playing)
        assertEquals(key, ReadAloudMedia.refreshKey(playing.copy(elapsedMs = 13_500L)))
        assertNotEquals(key, ReadAloudMedia.refreshKey(playing.copy(currentIndex = 5)))
        assertNotEquals(key, ReadAloudMedia.refreshKey(playing.copy(phase = ReadAloudPhase.paused)))
        assertNotEquals(key, ReadAloudMedia.refreshKey(playing.copy(title = "Another paper")))
        assertNotEquals(key, ReadAloudMedia.refreshKey(playing.copy(speed = 2f, totalMs = 45_000L)))
        assertNotEquals(key, ReadAloudMedia.refreshKey(playing.copy(error = ReadAloudError.noVoice)))
    }

    @Test
    fun `wake lock is held only while speaking or preparing`() {
        assertTrue(ReadAloudMedia.holdsWakeLock(playing))
        assertTrue(ReadAloudMedia.holdsWakeLock(playing.copy(phase = ReadAloudPhase.preparing)))
        val idle = ReadAloudPhase.values().filter { it != ReadAloudPhase.playing && it != ReadAloudPhase.preparing }
        idle.forEach {
            assertFalse(it.name, ReadAloudMedia.holdsWakeLock(playing.copy(phase = it)))
        }
    }

    @Test
    fun `seek position converts to a clamped fraction`() {
        assertEquals(0.25f, ReadAloudMedia.seekFraction(15_000L, 60_000L), 0.0001f)
        assertEquals(1f, ReadAloudMedia.seekFraction(90_000L, 60_000L), 0.0001f)
        assertEquals(0f, ReadAloudMedia.seekFraction(-5L, 60_000L), 0.0001f)
        assertEquals(0f, ReadAloudMedia.seekFraction(5_000L, 0L), 0.0001f)
    }
}
