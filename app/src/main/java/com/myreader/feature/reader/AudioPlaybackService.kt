package com.myreader.feature.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.myreader.MainActivity

data class AudioNotificationState(
    val title: String,
    val subtitle: String,
    val isPlaying: Boolean,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val cover: Bitmap? = null
)

interface AudioPlaybackCallbacks {
    fun onPlay()
    fun onPause()
    fun onSkipPrevious()
    fun onSkipNext()
    fun onStop()
}

object AudioPlaybackBridge {
    @Volatile
    var callbacks: AudioPlaybackCallbacks? = null

    @Volatile
    var currentState: AudioNotificationState = AudioNotificationState("MyReader 音频", "", false)

    fun startOrUpdate(context: Context, state: AudioNotificationState, cb: AudioPlaybackCallbacks) {
        currentState = state
        callbacks = cb
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, AudioPlaybackService::class.java).apply {
            action = AudioPlaybackService.ACTION_UPDATE
        }
        runCatching { appCtx.startForegroundService(intent) }
    }

    fun stop(context: Context) {
        callbacks = null
        val appCtx = context.applicationContext
        runCatching { appCtx.stopService(Intent(appCtx, AudioPlaybackService::class.java)) }
    }
}

class AudioPlaybackService : Service() {

    private var mediaSession: MediaSession? = null
    private val notificationManager get() = requireNotNull(getSystemService(NotificationManager::class.java))

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "MyReader 听书与音频播放", NotificationManager.IMPORTANCE_LOW)
        )
        mediaSession = MediaSession(this, "MyReaderAudioSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { AudioPlaybackBridge.callbacks?.onPlay() }
                override fun onPause() { AudioPlaybackBridge.callbacks?.onPause() }
                override fun onSkipToPrevious() { AudioPlaybackBridge.callbacks?.onSkipPrevious() }
                override fun onSkipToNext() { AudioPlaybackBridge.callbacks?.onSkipNext() }
                override fun onStop() {
                    AudioPlaybackBridge.callbacks?.onStop()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> {
                if (AudioPlaybackBridge.currentState.isPlaying) AudioPlaybackBridge.callbacks?.onPause()
                else AudioPlaybackBridge.callbacks?.onPlay()
            }
            ACTION_PREV -> AudioPlaybackBridge.callbacks?.onSkipPrevious()
            ACTION_NEXT -> AudioPlaybackBridge.callbacks?.onSkipNext()
            ACTION_STOP -> {
                AudioPlaybackBridge.callbacks?.onStop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val st = AudioPlaybackBridge.currentState
        updateMediaSessionState(st)
        val notification = buildNotification(st)
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            )
        }
        return START_NOT_STICKY
    }

    private fun updateMediaSessionState(st: AudioNotificationState) {
        val session = mediaSession ?: return
        val pbState = if (st.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_STOP
                )
                .setState(pbState, st.positionMs, if (st.isPlaying) 1f else 0f)
                .build()
        )
        val meta = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, st.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, st.subtitle.ifBlank { "MyReader 听书" })
            .apply {
                if (st.durationMs > 0L) putLong(MediaMetadata.METADATA_KEY_DURATION, st.durationMs)
                if (st.cover != null) putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, st.cover)
            }
            .build()
        session.setMetadata(meta)
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(st: AudioNotificationState): Notification {
        val launchIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun actionPi(action: String, reqCode: Int): PendingIntent = PendingIntent.getService(
            this,
            reqCode,
            Intent(this, AudioPlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(st.title)
            .setContentText(st.subtitle.ifBlank { if (st.isPlaying) "正在播放" else "已暂停" })
            .setContentIntent(launchIntent)
            .setOngoing(st.isPlaying)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "上一节", actionPi(ACTION_PREV, 1)).build())
            .addAction(
                Notification.Action.Builder(
                    if (st.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    if (st.isPlaying) "暂停" else "播放",
                    actionPi(ACTION_TOGGLE, 2)
                ).build()
            )
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "下一节", actionPi(ACTION_NEXT, 3)).build())

        mediaSession?.let { session ->
            builder.setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        }
        return builder.build()
    }

    override fun onDestroy() {
        mediaSession?.run {
            isActive = false
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "myreader_audio_playback"
        const val NOTIFICATION_ID = 3402
        const val ACTION_UPDATE = "com.myreader.audio.UPDATE"
        const val ACTION_TOGGLE = "com.myreader.audio.TOGGLE"
        const val ACTION_PREV = "com.myreader.audio.PREV"
        const val ACTION_NEXT = "com.myreader.audio.NEXT"
        const val ACTION_STOP = "com.myreader.audio.STOP"
    }
}
