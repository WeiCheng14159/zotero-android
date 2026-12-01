package org.zotero.android.screens.reader.readaloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Commands the system media controls can send to whatever is reading aloud. Main thread only. */
interface ReadAloudRemote {
    val state: StateFlow<ReadAloudState>
    fun play()
    fun pause()
    fun next()
    fun previous()
    fun seekToMs(positionMs: Long)
    fun close()
}

/**
 * Connects the reader's [ReadAloudController] (scoped to the reader screen) with
 * [ReadAloudPlaybackService] (which keeps playback alive in the background).
 */
@Singleton
class ReadAloudSession @Inject constructor() {
    private val _remote = MutableStateFlow<ReadAloudRemote?>(null)
    val remote: StateFlow<ReadAloudRemote?> = _remote.asStateFlow()

    fun attach(remote: ReadAloudRemote) {
        val previous = _remote.value
        _remote.value = remote
        // Only one document reads aloud at a time.
        if (previous != null && previous !== remote) previous.close()
    }

    fun detach(remote: ReadAloudRemote) {
        _remote.compareAndSet(remote, null)
    }
}
