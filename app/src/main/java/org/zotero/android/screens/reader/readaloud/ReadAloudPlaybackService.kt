package org.zotero.android.screens.reader.readaloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.DrawableRes
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.zotero.android.R
import timber.log.Timber
import javax.inject.Inject

/**
 * Keeps Read Aloud going when the app is in the background or the screen is off, and
 * exposes it to the system media controls: notification, lock screen, quick settings
 * player, headset and Bluetooth buttons.
 *
 * Speech itself stays in [ReadAloudController]; this service only holds the process in
 * the foreground, keeps the CPU awake while speaking and forwards media commands.
 * It runs from the moment the player opens until it closes, so it is never promoted to
 * the foreground from the background (not allowed since Android 12).
 */
@AndroidEntryPoint
class ReadAloudPlaybackService : Service() {

    @Inject
    lateinit var session: ReadAloudSession

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var mediaSession: MediaSession
    private lateinit var wakeLock: PowerManager.WakeLock
    private var isForeground = false
    private var isObserving = false
    private var lastKey: ReadAloudMediaKey? = null
    private var lastState: ReadAloudState = ReadAloudState()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZoteroPodcast:ReadAloud")
            .apply { setReferenceCounted(false) }
        mediaSession = MediaSession(this, "ZoteroPodcast").apply {
            @Suppress("DEPRECATION")
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(sessionCallback)
            openAppIntent()?.let { setSessionActivity(it) }
            isActive = true
        }
    }

    /** Mirrors the active player into the session and notification until it closes. */
    private fun startObserving() {
        if (isObserving) return
        isObserving = true
        scope.launch {
            session.remote.collectLatest { remote ->
                if (remote == null) {
                    stopPlaybackService()
                    return@collectLatest
                }
                remote.state.collect { render(it) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isForeground && intent?.action == null) {
            // Started with startForegroundService: must enter the foreground right away,
            // even if the player was closed again in the meantime.
            if (!enterForeground()) {
                // Not allowed right now; playback still works while the app is visible.
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // Observed only after entering the foreground: stopping before that crashes on some versions.
        startObserving()
        val remote = session.remote.value
        when (intent?.action) {
            ACTION_PLAY -> remote?.play()
            ACTION_PAUSE -> remote?.pause()
            ACTION_NEXT -> remote?.next()
            ACTION_PREVIOUS -> remote?.previous()
            ACTION_CLOSE -> remote?.close()
        }
        if (remote == null) stopPlaybackService()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The reader that produces the speech is gone with the task.
        session.remote.value?.close()
        stopPlaybackService()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        mediaSession.isActive = false
        mediaSession.release()
        super.onDestroy()
    }

    private fun render(state: ReadAloudState) {
        lastState = state
        if (state.phase == ReadAloudPhase.closed) {
            stopPlaybackService()
            return
        }
        updateWakeLock(state)
        val key = ReadAloudMedia.refreshKey(state)
        if (key == lastKey) return
        lastKey = key
        updateSession(state)
        if (isForeground) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(state))
        }
    }

    private fun updateWakeLock(state: ReadAloudState) {
        if (ReadAloudMedia.holdsWakeLock(state)) {
            if (!wakeLock.isHeld) wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } else if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    private fun updateSession(state: ReadAloudState) {
        val media = ReadAloudMedia.mediaState(state)
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setState(media.playbackState, media.positionMs, media.positionSpeed)
                .setActions(media.actions)
                .addCustomAction(
                    PlaybackState.CustomAction.Builder(
                        CUSTOM_ACTION_CLOSE,
                        getString(R.string.read_aloud_close),
                        R.drawable.read_aloud_close,
                    ).build()
                )
                .build()
        )
        mediaSession.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, titleOf(state))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitleOf(state))
                .putString(MediaMetadata.METADATA_KEY_ALBUM, getString(R.string.app_name))
                .putLong(MediaMetadata.METADATA_KEY_DURATION, state.totalMs)
                .build()
        )
    }

    private fun enterForeground(): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(session.remote.value?.state?.value ?: lastState),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
            )
            isForeground = true
            true
        } catch (e: Exception) {
            // E.g. ForegroundServiceStartNotAllowedException.
            Timber.e(e, "ReadAloudPlaybackService: could not enter the foreground")
            false
        }
    }

    private fun stopPlaybackService() {
        if (wakeLock.isHeld) wakeLock.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        stopSelf()
    }

    private fun buildNotification(state: ReadAloudState): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val playPause = when (state.phase) {
            ReadAloudPhase.playing -> action(R.drawable.read_aloud_pause, R.string.read_aloud_pause, ACTION_PAUSE)
            ReadAloudPhase.finished -> action(R.drawable.read_aloud_replay, R.string.read_aloud_replay, ACTION_PLAY)
            else -> action(R.drawable.read_aloud_play, R.string.read_aloud_play, ACTION_PLAY)
        }
        builder
            .setSmallIcon(R.drawable.read_aloud_headphones)
            .setContentTitle(titleOf(state))
            .setContentText(subtitleOf(state))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(state.isPlaying)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setDeleteIntent(serviceIntent(ACTION_CLOSE))
            .addAction(action(R.drawable.read_aloud_previous, R.string.read_aloud_previous, ACTION_PREVIOUS))
            .addAction(playPause)
            .addAction(action(R.drawable.read_aloud_next, R.string.read_aloud_next, ACTION_NEXT))
            .addAction(action(R.drawable.read_aloud_close, R.string.read_aloud_close, ACTION_CLOSE))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        openAppIntent()?.let { builder.setContentIntent(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun titleOf(state: ReadAloudState): String =
        state.title.ifBlank { getString(R.string.read_aloud) }

    private fun subtitleOf(state: ReadAloudState): String = when (state.phase) {
        ReadAloudPhase.preparing -> getString(R.string.read_aloud_preparing)
        ReadAloudPhase.failed -> getString(
            when (state.error) {
                ReadAloudError.noText -> R.string.read_aloud_error_no_text
                ReadAloudError.noVoice -> R.string.read_aloud_error_no_voice
                else -> R.string.read_aloud_error_unavailable
            }
        )
        ReadAloudPhase.finished -> getString(R.string.read_aloud_finished)
        else -> listOfNotNull(
            state.chapters.getOrNull(state.currentChapter)?.label(::getString),
            state.pageIndex?.let { getString(R.string.read_aloud_page, it + 1) },
        ).joinToString(" · ").ifEmpty { getString(R.string.read_aloud) }
    }

    private fun action(@DrawableRes icon: Int, title: Int, action: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(title), serviceIntent(action)).build()

    private fun serviceIntent(action: String): PendingIntent = PendingIntent.getService(
        this,
        action.hashCode(),
        Intent(this, ReadAloudPlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Brings the existing task (and the reader in it) back, like tapping the launcher icon. */
    private fun openAppIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.read_aloud_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() {
            session.remote.value?.play()
        }

        override fun onPause() {
            session.remote.value?.pause()
        }

        override fun onSkipToNext() {
            session.remote.value?.next()
        }

        override fun onSkipToPrevious() {
            session.remote.value?.previous()
        }

        override fun onSeekTo(pos: Long) {
            session.remote.value?.seekToMs(pos)
        }

        override fun onStop() {
            session.remote.value?.close()
        }

        override fun onCustomAction(action: String, extras: android.os.Bundle?) {
            if (action == CUSTOM_ACTION_CLOSE) session.remote.value?.close()
        }
    }

    companion object {
        private const val CHANNEL_ID = "read_aloud_playback"
        private const val NOTIFICATION_ID = 7341
        private const val ACTION_PLAY = "org.zotero.android.readaloud.PLAY"
        private const val ACTION_PAUSE = "org.zotero.android.readaloud.PAUSE"
        private const val ACTION_NEXT = "org.zotero.android.readaloud.NEXT"
        private const val ACTION_PREVIOUS = "org.zotero.android.readaloud.PREVIOUS"
        private const val ACTION_CLOSE = "org.zotero.android.readaloud.CLOSE"
        private const val CUSTOM_ACTION_CLOSE = "close"
        /** Safety net only; the lock is released as soon as speech pauses or stops. */
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        /** Call while the app is visible (e.g. from the play tap). */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, ReadAloudPlaybackService::class.java))
            } catch (e: Exception) {
                Timber.e(e, "ReadAloudPlaybackService: could not start")
            }
        }
    }
}
