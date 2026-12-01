package org.zotero.android.screens.reader.readaloud

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import timber.log.Timber
import java.util.Locale

/**
 * Thin wrapper over the platform [TextToSpeech] engine that also owns audio focus
 * and pauses when headphones are unplugged.
 *
 * Utterance ids encode `generation:segment:piece:isLastPiece`; the generation changes
 * on every [stop] so callbacks from a flushed queue are ignored.
 * Callbacks arrive on a binder thread; [Listener] implementations must hop threads.
 */
class ReadAloudSpeaker(private val context: Context) {

    interface Listener {
        fun onSegmentStarted(generation: Int, segment: Int)
        fun onSegmentProgress(generation: Int, segment: Int, charOffset: Int)
        fun onSegmentDone(generation: Int, segment: Int)
        fun onSpeechError(generation: Int, segment: Int)
        /**
         * Audio focus was lost or headphones were unplugged. [canResume] is true for a
         * short interruption (e.g. a navigation prompt) that will end with [onResumable].
         */
        fun onInterrupted(canResume: Boolean)
        /** A short interruption ended. */
        fun onResumable()
    }

    private data class Utterance(val generation: Int, val segment: Int, val pieceOffset: Int, val isLast: Boolean)

    var listener: Listener? = null

    private var tts: TextToSpeech? = null
    /** Voice language, re-applied if the engine has to be restarted. */
    private var locale: Locale? = null
    private var ready: CompletableDeferred<Boolean>? = null
    @Volatile
    var generation: Int = 0
        private set

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var noisyReceiverRegistered = false

    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> listener?.onInterrupted(canResume = false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> listener?.onInterrupted(canResume = true)
            AudioManager.AUDIOFOCUS_GAIN -> listener?.onResumable()
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                listener?.onInterrupted(canResume = false)
            }
        }
    }

    val maxInputLength: Int
        get() = minOf(TextToSpeech.getMaxSpeechInputLength(), 3000)

    /** Starts the engine if needed. Returns false when no TTS engine is usable. */
    suspend fun ensureReady(): Boolean {
        ready?.let { return it.await() }
        val deferred = CompletableDeferred<Boolean>()
        ready = deferred
        tts = TextToSpeech(context.applicationContext) { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (!ok) Timber.e("ReadAloudSpeaker: TTS init failed with status $status")
            deferred.complete(ok)
        }.apply {
            setAudioAttributes(audioAttributes)
            setOnUtteranceProgressListener(progressListener)
        }
        var ok = false
        try {
            ok = deferred.await()
            locale?.let { applyLanguage(it) }
        } finally {
            // Failed or cancelled starts are retried from scratch next time.
            if (!ok) {
                tts?.shutdown()
                tts = null
                ready = null
            }
        }
        return ok
    }

    /** Sets the voice language; falls back to the engine default. Returns false if neither works. */
    fun setLanguage(locale: Locale): Boolean {
        this.locale = locale
        return applyLanguage(locale)
    }

    private fun applyLanguage(locale: Locale): Boolean {
        val engine = tts ?: return false
        val result = engine.setLanguage(locale)
        if (result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED) {
            return true
        }
        Timber.w("ReadAloudSpeaker: language $locale unavailable ($result), using engine default")
        val fallback = engine.defaultVoice?.locale ?: Locale.getDefault()
        val fallbackResult = engine.setLanguage(fallback)
        return fallbackResult != TextToSpeech.LANG_MISSING_DATA && fallbackResult != TextToSpeech.LANG_NOT_SUPPORTED
    }

    fun setSpeed(speed: Float) {
        tts?.setSpeechRate(speed)
    }

    /**
     * Appends a segment to the engine queue, split into pieces the engine accepts.
     * Returns false if the engine is gone (e.g. its process died); call [restart] then.
     */
    fun enqueue(segment: Int, pieces: List<String>): Boolean {
        val engine = tts ?: return false
        var offset = 0
        pieces.forEachIndexed { pieceIndex, piece ->
            val id = encode(Utterance(generation, segment, offset, pieceIndex == pieces.lastIndex))
            if (engine.speak(piece, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) {
                Timber.e("ReadAloudSpeaker: engine refused segment $segment")
                return false
            }
            offset += piece.length + 1
        }
        return true
    }

    /** Drops a broken engine so the next [ensureReady] starts a fresh one. */
    fun restart() {
        stop()
        tts?.shutdown()
        tts = null
        ready = null
    }

    /** Takes audio focus; returns false if another app refuses to give it up. */
    fun acquireAudio(): Boolean {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { focusRequest = it }
            audioManager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        } == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted && !noisyReceiverRegistered) {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyReceiverRegistered = true
        }
        return granted
    }

    fun releaseAudio() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
        if (noisyReceiverRegistered) {
            try {
                context.unregisterReceiver(noisyReceiver)
            } catch (e: IllegalArgumentException) {
                Timber.w(e, "ReadAloudSpeaker: noisy receiver was not registered")
            }
            noisyReceiverRegistered = false
        }
    }

    /** Flushes the queue and invalidates callbacks of everything queued so far. */
    fun stop() {
        generation++
        tts?.stop()
    }

    fun shutdown() {
        stop()
        releaseAudio()
        tts?.shutdown()
        tts = null
        ready = null
        listener = null
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            val u = decode(utteranceId) ?: return
            if (u.pieceOffset == 0) listener?.onSegmentStarted(u.generation, u.segment)
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            val u = decode(utteranceId) ?: return
            listener?.onSegmentProgress(u.generation, u.segment, u.pieceOffset + start)
        }

        override fun onDone(utteranceId: String?) {
            val u = decode(utteranceId) ?: return
            if (u.isLast) listener?.onSegmentDone(u.generation, u.segment)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            val u = decode(utteranceId) ?: return
            listener?.onSpeechError(u.generation, u.segment)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            Timber.e("ReadAloudSpeaker: utterance $utteranceId failed with $errorCode")
            val u = decode(utteranceId) ?: return
            listener?.onSpeechError(u.generation, u.segment)
        }
    }

    private fun encode(u: Utterance): String =
        "${u.generation}:${u.segment}:${u.pieceOffset}:${if (u.isLast) 1 else 0}"

    private fun decode(id: String?): Utterance? {
        val parts = id?.split(':') ?: return null
        if (parts.size != 4) return null
        return Utterance(
            generation = parts[0].toIntOrNull() ?: return null,
            segment = parts[1].toIntOrNull() ?: return null,
            pieceOffset = parts[2].toIntOrNull() ?: return null,
            isLast = parts[3] == "1",
        )
    }
}
