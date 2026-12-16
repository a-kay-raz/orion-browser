package app.ember.browser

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
import android.os.Build
import android.os.IBinder

/**
 * What's playing in a tab, as a real Android media player: a media notification (also on the lock
 * screen) with previous / play-pause / next, the page's artwork, and a foreground service so Android
 * doesn't stop the sound when Orion is in the background or the screen is off.
 */
class MediaService : Service() {

    companion object {
        private const val CHANNEL = "media"
        private const val ID = 7
        /** The browser: plays, pauses and skips in the page ("play", "pause", "nexttrack", "previoustrack"). */
        var onAction: ((String) -> Unit)? = null

        private var session: MediaSession? = null
        private var focus: android.media.AudioFocusRequest? = null
        private val focusListener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
            // a call / another app took audio: pause instead of playing over it
            if (change == android.media.AudioManager.AUDIOFOCUS_LOSS ||
                change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) onAction?.invoke("pause")
        }
        private var title = ""; private var site = ""; private var playing = false; private var art: Bitmap? = null
        private var running = false

        fun update(c: Context, title: String, site: String, playing: Boolean, art: Bitmap?) {
            this.title = title; this.site = site; this.playing = playing; this.art = art
            val s = session ?: MediaSession(c.applicationContext, "orion").also { s ->
                session = s
                s.setCallback(object : MediaSession.Callback() {
                    override fun onPlay() { onAction?.invoke("play") }
                    override fun onPause() { onAction?.invoke("pause") }
                    override fun onSkipToNext() { onAction?.invoke("nexttrack") }
                    override fun onSkipToPrevious() { onAction?.invoke("previoustrack") }
                    override fun onStop() { onAction?.invoke("pause") }
                })
            }
            s.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, site)
                .apply { art?.let { putBitmap(MediaMetadata.METADATA_KEY_ART, it) } }
                .build())
            s.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build())
            s.isActive = true
            val am = c.getSystemService(android.media.AudioManager::class.java)
            if (playing && focus == null) {
                val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setOnAudioFocusChangeListener(focusListener).build()
                if (am.requestAudioFocus(req) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = req
            } else if (!playing) {
                focus?.let { am.abandonAudioFocusRequest(it) }; focus = null
            }
            if (!running) {
                running = true
                runCatching { c.startForegroundService(Intent(c, MediaService::class.java)) }
            } else c.getSystemService(NotificationManager::class.java).notify(ID, build(c))
        }

        fun stop(c: Context) {
            focus?.let { c.getSystemService(android.media.AudioManager::class.java).abandonAudioFocusRequest(it) }
            focus = null
            session?.let { it.isActive = false; it.release() }; session = null
            if (running) { running = false; c.stopService(Intent(c, MediaService::class.java)) }
            c.getSystemService(NotificationManager::class.java).cancel(ID)
        }

        private fun build(c: Context): Notification {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Playing media", NotificationManager.IMPORTANCE_LOW))
            fun act(icon: Int, label: String, cmd: String) = Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(c, icon), label,
                PendingIntent.getService(c, cmd.hashCode(), Intent(c, MediaService::class.java).setAction(cmd), PendingIntent.FLAG_IMMUTABLE),
            ).build()
            val open = PendingIntent.getActivity(c, 0, Intent(c, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_osiris)
                .setContentTitle(title).setContentText(site)
                .setLargeIcon(art)
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .addAction(act(R.drawable.ic_back, "Previous", "previoustrack"))
                .addAction(if (playing) act(R.drawable.ic_pause, "Pause", "pause") else act(R.drawable.ic_play, "Play", "play"))
                .addAction(act(R.drawable.ic_forward, "Next", "nexttrack"))
                .setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(0, 1, 2))
                .build()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = build(this)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(ID, n)
        intent?.action?.let { onAction?.invoke(it) }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
