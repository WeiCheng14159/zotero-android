package org.zotero.android.screens.reader.readaloud

import android.content.Context
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.zotero.android.architecture.Defaults
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject

enum class ReadAloudPhase {
    /** Player hidden. */
    closed,
    /** Building segments / starting the voice. */
    preparing,
    playing,
    paused,
    finished,
    failed,
}

data class ReadAloudState(
    val phase: ReadAloudPhase = ReadAloudPhase.closed,
    val currentIndex: Int = 0,
    val segmentCount: Int = 0,
    val elapsedMs: Long = 0L,
    val totalMs: Long = 0L,
    val speed: Float = 1f,
    /** 0-based PDF page of the current sentence, if known. */
    val pageIndex: Int? = null,
    val error: ReadAloudError? = null,
    /** Title of the paper, for the system media controls. */
    val title: String = "",
    /** Top-level sections of the paper, for the progress bar and the sections menu. */
    val chapters: List<ReadAloudChapter> = emptyList(),
    /** Where each of [chapters] starts, as a fraction of the whole document (0..1). */
    val chapterFractions: List<Float> = emptyList(),
) {
    /** Index in [chapters] of the section being read, or -1. */
    val currentChapter: Int get() = ReadAloudChapters.indexAt(chapters, currentIndex)

    val isVisible: Boolean get() = phase != ReadAloudPhase.closed
    val isPlaying: Boolean get() = phase == ReadAloudPhase.playing
    val hasContent: Boolean get() = segmentCount > 0
    val progress: Float get() = if (totalMs > 0) (elapsedMs.toFloat() / totalMs).coerceIn(0f, 1f) else 0f
}

/**
 * Plays the open document aloud like a music player: play / pause, previous / next sentence,
 * seeking, speed. Segments come from the reader (see [ReadAloudWebBridge]); speech from the
 * platform TTS engine. All public methods must be called on the main thread.
 *
 * Speech only needs the segments cached here, so it carries on while the reader is in the
 * background (kept alive by [ReadAloudPlaybackService]) or its web view is being recreated;
 * the reader's highlight catches up once it is visible again.
 */
@ViewModelScoped
class ReadAloudController @Inject constructor(
    context: Context,
    private val bridge: ReadAloudWebBridge,
    private val defaults: Defaults,
    private val session: ReadAloudSession,
) : ReadAloudSpeaker.Listener, ReadAloudRemote {

    private val appContext = context.applicationContext
    private val speaker = ReadAloudSpeaker(appContext)

    private val _state = MutableStateFlow(ReadAloudState(speed = defaults.getReadAloudSpeed()))
    override val state: StateFlow<ReadAloudState> = _state.asStateFlow()

    private lateinit var scope: CoroutineScope
    private lateinit var prepareDocument: suspend () -> Unit

    private var segments: List<ReadAloudSegment> = emptyList()
    private var pieces: List<List<String>> = emptyList()
    /** Character offset at which each segment starts; used for time and seeking. */
    private var segmentStarts: List<Int> = emptyList()
    private var totalChars: Int = 0
    /** Last segment with something to say; reaching its end finishes the document. */
    private var lastSpeakableIndex: Int = -1

    /** Next segment not yet handed to the engine. */
    private var enqueuedEnd = 0
    private var prepareJob: Job? = null
    private var jumpPollJob: Job? = null
    private var highlightJob: Job? = null
    private var resyncJob: Job? = null
    /** The reader is on screen; highlights and "read from here" only work then. */
    private var readerVisible = true
    /** The reader's web view was recreated and no longer has the segments being read. */
    private var webStale = false
    private var watchdogJob: Job? = null
    /** Last sign of life from the speech engine while playing. */
    private var lastSpeechActivityAt = 0L
    /** Engine restarts since speech last made progress; limits recovery attempts. */
    private var engineRestarts = 0
    /** Paused by a short audio interruption; resume when it ends. */
    private var pausedByInterruption = false

    /**
     * @param prepareDocument makes the document's structured text available to the reader
     * (generating it on first use).
     */
    fun init(scope: CoroutineScope, prepareDocument: suspend () -> Unit) {
        this.scope = scope
        this.prepareDocument = prepareDocument
        speaker.listener = this
    }

    // region Public controls

    /** Top bar button: opens the player and starts reading, or closes it. */
    fun toggle() {
        if (_state.value.isVisible) close() else open()
    }

    fun open() {
        if (_state.value.isVisible) return
        // Leave "closed" before attaching, so the media service never sees a closed player.
        _state.update { it.copy(phase = ReadAloudPhase.preparing, error = null) }
        session.attach(this)
        ReadAloudPlaybackService.start(appContext)
        prepare()
    }

    private fun prepare() {
        prepareJob?.cancel()
        resyncJob?.cancel()
        engineRestarts = 0
        _state.update { it.copy(phase = ReadAloudPhase.preparing, error = null) }
        prepareJob = scope.launch {
            try {
                if (!speaker.ensureReady()) throw ReadAloudException(ReadAloudError.noVoice)
                // Segments are cached on both sides, so reopening only refreshes where the reader is.
                val isFirstLoad = segments.isEmpty() || webStale
                if (isFirstLoad) prepareDocument()
                val document = bridge.loadSegments()
                if (isFirstLoad) {
                    val sample = document.segments.take(30).joinToString(" ") { it.text }
                    if (!speaker.setLanguage(ReadAloudText.chooseLocale(sample, Locale.getDefault()))) {
                        throw ReadAloudException(ReadAloudError.noVoice)
                    }
                    // Only cache segments once everything needed to play them succeeded.
                    load(document)
                    webStale = false
                }
                startJumpPolling()
                playFrom(document.visibleIndex)
            } catch (e: ReadAloudException) {
                fail(e.error)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "ReadAloudController: failed to prepare")
                fail(ReadAloudError.unavailable)
            }
        }
    }

    override fun close() {
        prepareJob?.cancel()
        jumpPollJob?.cancel()
        resyncJob?.cancel()
        watchdogJob?.cancel()
        pausedByInterruption = false
        speaker.stop()
        speaker.releaseAudio()
        _state.update { it.copy(phase = ReadAloudPhase.closed, error = null) }
        session.detach(this)
        pushHighlight(clear = true)
    }

    fun togglePlayPause() {
        if (_state.value.phase == ReadAloudPhase.playing) pause() else play()
    }

    override fun play() {
        when (_state.value.phase) {
            ReadAloudPhase.paused -> playFrom(_state.value.currentIndex)
            ReadAloudPhase.finished -> playFrom(0)
            // Retry in place: the player (and its background service) stays open.
            ReadAloudPhase.failed -> prepare()
            else -> Unit
        }
    }

    override fun pause() {
        pause(keepAudioFocus = false)
    }

    private fun pause(keepAudioFocus: Boolean) {
        if (_state.value.phase != ReadAloudPhase.playing) return
        pausedByInterruption = false
        speaker.stop()
        if (!keepAudioFocus) speaker.releaseAudio()
        val index = _state.value.currentIndex
        _state.update { it.copy(phase = ReadAloudPhase.paused, elapsedMs = elapsedAt(segmentStarts.getOrElse(index) { 0 })) }
        pushHighlight()
    }

    override fun next() {
        if (segments.isEmpty()) return
        seekToSegment((_state.value.currentIndex + 1).coerceAtMost(segments.lastIndex))
    }

    override fun previous() {
        if (segments.isEmpty()) return
        seekToSegment((_state.value.currentIndex - 1).coerceAtLeast(0))
    }

    /** Seeks to a fraction (0..1) of the document. */
    fun seekTo(fraction: Float) {
        if (segments.isEmpty()) return
        val offset = (fraction.coerceIn(0f, 1f) * totalChars).toInt()
        seekToSegment(ReadAloudText.segmentIndexForOffset(segmentStarts, offset))
    }

    /** Jumps to the start of section [chapterIndex] of [ReadAloudState.chapters]. */
    fun seekToChapter(chapterIndex: Int) {
        val chapter = _state.value.chapters.getOrNull(chapterIndex) ?: return
        seekToSegment(chapter.startIndex)
    }

    override fun seekToMs(positionMs: Long) {
        seekTo(ReadAloudMedia.seekFraction(positionMs, _state.value.totalMs))
    }

    fun setTitle(title: String) {
        _state.update { it.copy(title = title) }
    }

    fun cycleSpeed() {
        val speed = ReadAloudText.nextSpeed(_state.value.speed)
        defaults.setReadAloudSpeed(speed)
        val wasPlaying = _state.value.isPlaying
        _state.update {
            val totalMs = ReadAloudText.estimateDurationMs(totalChars, speed)
            val elapsedMs = if (it.phase == ReadAloudPhase.finished) {
                totalMs
            } else {
                ReadAloudText.estimateDurationMs(segmentStarts.getOrElse(it.currentIndex) { 0 }, speed)
            }
            it.copy(speed = speed, elapsedMs = elapsedMs, totalMs = totalMs)
        }
        if (wasPlaying) playFrom(_state.value.currentIndex)
    }

    /** Position the slider would seek to for [fraction], for showing time while dragging. */
    fun previewElapsedMs(fraction: Float): Long =
        ReadAloudText.estimateDurationMs((fraction.coerceIn(0f, 1f) * totalChars).toInt(), _state.value.speed)

    /** The reader screen came into view or left it (app in the background, another screen on top). */
    fun onReaderVisibilityChanged(visible: Boolean) {
        if (readerVisible == visible) return
        readerVisible = visible
        if (!visible) {
            // Web calls may not answer while hidden; catch up when visible again.
            highlightJob?.cancel()
            return
        }
        if (webStale && _state.value.hasContent && _state.value.isVisible) {
            resyncReader()
        } else {
            syncHighlight()
        }
    }

    /**
     * The reader web view was recreated, so its segments and highlight state are gone.
     * Speech keeps going from the segments cached here; the reader is caught up when visible.
     */
    fun onReaderReloaded() {
        val phase = _state.value.phase
        val keepsPlaying = segments.isNotEmpty() &&
            (phase == ReadAloudPhase.playing || phase == ReadAloudPhase.paused || phase == ReadAloudPhase.finished)
        if (keepsPlaying) {
            webStale = true
            highlightJob?.cancel()
            if (readerVisible) resyncReader()
            return
        }
        if (phase == ReadAloudPhase.preparing) {
            // Keep the player open with Retry rather than vanishing.
            prepareJob?.cancel()
            fail(ReadAloudError.unavailable)
        } else if (phase == ReadAloudPhase.closed) {
            close()
        }
        webStale = false
        segments = emptyList()
        pieces = emptyList()
        segmentStarts = emptyList()
        totalChars = 0
        lastSpeakableIndex = -1
        _state.update {
            it.copy(
                currentIndex = 0, segmentCount = 0, elapsedMs = 0L, totalMs = 0L, pageIndex = null,
                chapters = emptyList(), chapterFractions = emptyList(),
            )
        }
    }

    fun release() {
        prepareJob?.cancel()
        jumpPollJob?.cancel()
        highlightJob?.cancel()
        resyncJob?.cancel()
        watchdogJob?.cancel()
        session.detach(this)
        _state.update { it.copy(phase = ReadAloudPhase.closed) }
        speaker.shutdown()
    }

    // endregion

    private fun load(document: ReadAloudDocument) {
        val maxLength = speaker.maxInputLength
        val newPieces = document.segments.map { ReadAloudText.splitForSpeech(it.text, maxLength) }
        val newLastSpeakable = newPieces.indexOfLast { it.isNotEmpty() }
        if (newLastSpeakable == -1) throw ReadAloudException(ReadAloudError.noText)
        var offset = 0
        segmentStarts = newPieces.map { segmentPieces ->
            val start = offset
            offset += segmentPieces.sumOf { it.length + 1 }
            start
        }
        segments = document.segments
        pieces = newPieces
        totalChars = offset
        lastSpeakableIndex = newLastSpeakable
        val chapters = try {
            ReadAloudChapters.detect(document.segments, document.outline, document.headings)
        } catch (e: Exception) {
            Timber.e(e, "ReadAloudController: could not split the document into sections")
            emptyList()
        }
        _state.update {
            it.copy(
                segmentCount = segments.size,
                totalMs = ReadAloudText.estimateDurationMs(totalChars, it.speed),
                chapters = chapters,
                chapterFractions = chapters.map { chapter ->
                    segmentStarts[chapter.startIndex].toFloat() / totalChars.coerceAtLeast(1)
                },
            )
        }
    }

    private fun seekToSegment(index: Int) {
        when (_state.value.phase) {
            ReadAloudPhase.playing -> playFrom(index)
            ReadAloudPhase.paused, ReadAloudPhase.finished -> {
                _state.update { it.copy(phase = ReadAloudPhase.paused) }
                setCurrent(index)
            }
            else -> Unit
        }
    }

    private fun setCurrent(index: Int) {
        _state.update {
            it.copy(
                currentIndex = index,
                pageIndex = segments.getOrNull(index)?.pageIndex,
                elapsedMs = elapsedAt(segmentStarts.getOrElse(index) { 0 }),
            )
        }
        pushHighlight()
    }

    private fun playFrom(index: Int) {
        if (segments.isEmpty()) return
        pausedByInterruption = false
        val start = index.coerceIn(0, segments.lastIndex)
        speaker.stop()
        if (start > lastSpeakableIndex) {
            // Only blank segments left: nothing would ever be spoken.
            speaker.releaseAudio()
            _state.update { it.copy(phase = ReadAloudPhase.finished, currentIndex = start, elapsedMs = it.totalMs) }
            pushHighlight(clear = true)
            return
        }
        if (!speaker.acquireAudio()) {
            Timber.w("ReadAloudController: audio focus denied")
            _state.update { it.copy(phase = ReadAloudPhase.paused) }
            setCurrent(start)
            return
        }
        speaker.setSpeed(_state.value.speed)
        enqueuedEnd = start
        lastSpeechActivityAt = System.currentTimeMillis()
        _state.update { it.copy(phase = ReadAloudPhase.playing, error = null) }
        setCurrent(start)
        startWatchdog()
        if (!enqueueMore()) recoverEngine()
    }

    /** Queues the next [ENQUEUE_BATCH] sentences that have something to say. False if the engine is gone. */
    private fun enqueueMore(): Boolean {
        var queued = 0
        while (enqueuedEnd < segments.size && queued < ENQUEUE_BATCH) {
            val segmentPieces = pieces[enqueuedEnd]
            if (segmentPieces.isNotEmpty()) {
                if (!speaker.enqueue(enqueuedEnd, segmentPieces)) return false
                queued++
            }
            enqueuedEnd++
        }
        return true
    }

    private fun topUpQueue(segment: Int) {
        if (enqueuedEnd < segments.size && segment >= enqueuedEnd - ENQUEUE_LOW_WATER && !enqueueMore()) {
            recoverEngine()
        }
    }

    /**
     * The speech engine stopped answering (its process died or was updated). Start a new one
     * and carry on from the current sentence; give up after a few tries.
     */
    private fun recoverEngine() {
        val index = _state.value.currentIndex
        speaker.restart()
        if (engineRestarts >= MAX_ENGINE_RESTARTS) {
            Timber.e("ReadAloudController: speech engine keeps failing")
            fail(ReadAloudError.unavailable)
            return
        }
        engineRestarts++
        Timber.w("ReadAloudController: restarting speech engine (attempt $engineRestarts)")
        prepareJob?.cancel()
        prepareJob = scope.launch {
            if (speaker.ensureReady()) {
                if (_state.value.isPlaying) playFrom(index)
            } else {
                fail(ReadAloudError.noVoice)
            }
        }
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                val current = _state.value
                if (!current.isPlaying) continue
                val segmentChars = pieces.getOrNull(current.currentIndex)?.sumOf { it.length } ?: 0
                val timeout = maxOf(MIN_STALL_TIMEOUT_MS, 3 * ReadAloudText.estimateDurationMs(segmentChars, current.speed))
                if (System.currentTimeMillis() - lastSpeechActivityAt > timeout) {
                    Timber.w("ReadAloudController: no speech progress for ${timeout / 1000} s")
                    recoverEngine()
                }
            }
        }
    }

    private fun elapsedAt(charOffset: Int): Long = ReadAloudText.estimateDurationMs(charOffset, _state.value.speed)

    private fun fail(error: ReadAloudError) {
        jumpPollJob?.cancel()
        watchdogJob?.cancel()
        speaker.stop()
        speaker.releaseAudio()
        _state.update { it.copy(phase = ReadAloudPhase.failed, error = error) }
    }

    private fun pushHighlight(clear: Boolean = false) {
        highlightJob?.cancel()
        if (segments.isEmpty() || !readerVisible || webStale) return
        val current = _state.value
        highlightJob = scope.launch {
            if (clear) {
                bridge.clear()
            } else {
                bridge.showActive(current.currentIndex, paused = !current.isPlaying)
            }
        }
    }

    /** Brings the reader's highlight in line with the current state. */
    private fun syncHighlight() {
        val phase = _state.value.phase
        pushHighlight(clear = phase != ReadAloudPhase.playing && phase != ReadAloudPhase.paused)
    }

    /** Gives a recreated reader the segments again so highlights and "read from here" work. */
    private fun resyncReader() {
        if (resyncJob?.isActive == true || prepareJob?.isActive == true) return
        resyncJob = scope.launch {
            repeat(RESYNC_ATTEMPTS) {
                try {
                    // The new reader needs to have loaded the document first.
                    if (!bridge.isReaderReady()) {
                        delay(RESYNC_RETRY_MS)
                        return@repeat
                    }
                    prepareDocument()
                    val document = bridge.loadSegments()
                    if (document.segments.size == segments.size) {
                        webStale = false
                        syncHighlight()
                    } else {
                        Timber.w("ReadAloudController: reloaded reader has ${document.segments.size} segments, expected ${segments.size}")
                    }
                    return@launch
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.d("ReadAloudController: reader not ready yet: ${e.message}")
                }
                delay(RESYNC_RETRY_MS)
            }
        }
    }

    private fun startJumpPolling() {
        jumpPollJob?.cancel()
        jumpPollJob = scope.launch {
            while (isActive) {
                delay(JUMP_POLL_INTERVAL_MS)
                if (!readerVisible || webStale) continue
                val jump = bridge.takeJumpRequest() ?: continue
                val phase = _state.value.phase
                val canPlay = phase == ReadAloudPhase.playing || phase == ReadAloudPhase.paused ||
                    phase == ReadAloudPhase.finished
                if (jump in segments.indices && canPlay) playFrom(jump)
            }
        }
    }

    // region Speaker callbacks (binder thread)

    private fun onMain(generation: Int, block: () -> Unit) {
        scope.launch {
            if (generation == speaker.generation && _state.value.isPlaying) {
                lastSpeechActivityAt = System.currentTimeMillis()
                block()
            }
        }
    }

    override fun onSegmentStarted(generation: Int, segment: Int) = onMain(generation) {
        engineRestarts = 0
        if (segment != _state.value.currentIndex) setCurrent(segment)
        topUpQueue(segment)
    }

    override fun onSegmentProgress(generation: Int, segment: Int, charOffset: Int) = onMain(generation) {
        val start = segmentStarts.getOrNull(segment) ?: return@onMain
        _state.update { it.copy(elapsedMs = elapsedAt(start + charOffset)) }
    }

    override fun onSegmentDone(generation: Int, segment: Int) = onMain(generation) {
        if (segment >= lastSpeakableIndex) {
            speaker.releaseAudio()
            _state.update { it.copy(phase = ReadAloudPhase.finished, elapsedMs = it.totalMs) }
            pushHighlight(clear = true)
        }
    }

    override fun onSpeechError(generation: Int, segment: Int) = onMain(generation) {
        // Skip what the engine could not say rather than stopping the whole document,
        // and keep the queue topped up since onSegmentStarted may never fire.
        if (segment >= lastSpeakableIndex) {
            onSegmentDone(generation, segment)
            return@onMain
        }
        if (segment + 1 > _state.value.currentIndex) setCurrent(segment + 1)
        topUpQueue(segment)
    }

    override fun onInterrupted(canResume: Boolean) {
        scope.launch {
            val wasPlaying = _state.value.isPlaying
            pause(keepAudioFocus = canResume)
            pausedByInterruption = wasPlaying && canResume
        }
    }

    override fun onResumable() {
        scope.launch {
            if (pausedByInterruption && _state.value.phase == ReadAloudPhase.paused) {
                playFrom(_state.value.currentIndex)
            }
        }
    }

    // endregion

    private companion object {
        /**
         * Sentences handed to the engine at once (several minutes of speech). The engine keeps
         * its own queue, which bridges short gaps in our callbacks, e.g. with the screen off.
         * Kept small because every play / skip / seek re-queues on the main thread.
         */
        const val ENQUEUE_BATCH = 40
        const val ENQUEUE_LOW_WATER = 15
        const val JUMP_POLL_INTERVAL_MS = 500L
        const val RESYNC_ATTEMPTS = 300
        /** A sentence normally reports progress well within this; longer ones get more time. */
        const val MIN_STALL_TIMEOUT_MS = 60_000L
        const val WATCHDOG_INTERVAL_MS = 15_000L
        const val MAX_ENGINE_RESTARTS = 2
        const val RESYNC_RETRY_MS = 1_000L
    }
}
