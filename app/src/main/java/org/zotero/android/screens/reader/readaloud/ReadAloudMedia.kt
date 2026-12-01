package org.zotero.android.screens.reader.readaloud

import android.media.session.PlaybackState

/** What the system media controls (notification, lock screen, headset) show for a [ReadAloudState]. */
data class ReadAloudMediaState(
    val playbackState: Int,
    val actions: Long,
    val positionMs: Long,
    /** Rate the system advances [positionMs] at; elapsed time is already scaled by the voice speed. */
    val positionSpeed: Float,
)

/** The parts of a [ReadAloudState] the notification shows; the system advances elapsed time itself. */
data class ReadAloudMediaKey(
    val phase: ReadAloudPhase,
    val currentIndex: Int,
    val totalMs: Long,
    val speed: Float,
    val pageIndex: Int?,
    val title: String,
    val error: ReadAloudError?,
)

object ReadAloudMedia {

    fun mediaState(state: ReadAloudState): ReadAloudMediaState {
        val playbackState = when (state.phase) {
            ReadAloudPhase.closed -> PlaybackState.STATE_NONE
            ReadAloudPhase.preparing -> PlaybackState.STATE_BUFFERING
            ReadAloudPhase.playing -> PlaybackState.STATE_PLAYING
            ReadAloudPhase.paused -> PlaybackState.STATE_PAUSED
            ReadAloudPhase.finished -> PlaybackState.STATE_STOPPED
            ReadAloudPhase.failed -> PlaybackState.STATE_ERROR
        }
        return ReadAloudMediaState(
            playbackState = playbackState,
            actions = actions(state),
            positionMs = state.elapsedMs,
            positionSpeed = if (state.isPlaying) 1f else 0f,
        )
    }

    private fun actions(state: ReadAloudState): Long {
        var actions = PlaybackState.ACTION_STOP
        val canNavigate = state.hasContent && state.phase in NAVIGABLE_PHASES
        if (canNavigate) {
            actions = actions or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO
        }
        actions = when (state.phase) {
            ReadAloudPhase.playing -> actions or PlaybackState.ACTION_PAUSE
            ReadAloudPhase.paused, ReadAloudPhase.finished, ReadAloudPhase.failed -> actions or PlaybackState.ACTION_PLAY
            else -> actions
        }
        return actions
    }

    fun refreshKey(state: ReadAloudState) = ReadAloudMediaKey(
        phase = state.phase,
        currentIndex = state.currentIndex,
        totalMs = state.totalMs,
        speed = state.speed,
        pageIndex = state.pageIndex,
        title = state.title,
        error = state.error,
    )

    /** The CPU must stay awake to finish preparing and keep handing sentences to the engine with the screen off. */
    fun holdsWakeLock(state: ReadAloudState): Boolean =
        state.phase == ReadAloudPhase.playing || state.phase == ReadAloudPhase.preparing

    fun seekFraction(positionMs: Long, totalMs: Long): Float =
        if (totalMs <= 0L) 0f else (positionMs.toFloat() / totalMs).coerceIn(0f, 1f)

    private val NAVIGABLE_PHASES = setOf(ReadAloudPhase.playing, ReadAloudPhase.paused, ReadAloudPhase.finished)
}
