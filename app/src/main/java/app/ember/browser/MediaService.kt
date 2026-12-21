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
        // Screen off, the CPU sleeps and the page's segment fetches stall: a partial
        // wake lock while playing is what actually keeps background audio alive.
        private var wake: android.os.PowerManager.WakeLock? = null
        private fun setWake(c: Context, on: Boolean) {
            if (on) {
                val w = wake ?: (c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "osiris:media")
                    .apply { setReferenceCounted(false) }.also { wake = it }
                if (!w.isHeld) runCatching { w.acquire() }
            } else wake?.let { if (it.isHeld) runCatching { it.release() } }
        }
        private var title = ""; private var site = ""; private var playing = false; private var art: Bitmap? = null
        private var running = false
        private var fgStarted = false
        private var stopRequested = false

        fun update(c: Context, title: String, site: String, playing: Boolean, art: Bitmap?) {
            this.title = title; this.site = site; this.playing = playing; this.art = art
            stopRequested = false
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
            setWake(c, playing)
            if (!running) {
                if (runCatching { c.startForegroundService(Intent(c, MediaService::class.java)) }.isSuccess) {
                    running = true
                    fgStarted = false
                }
            } else c.getSystemService(NotificationManager::class.java).notify(ID, build(c))
        }

        fun stop(c: Context) {
            setWake(c, false)
            releaseSession()
            if (running) {
                if (fgStarted) {
                    running = false
                    fgStarted = false
                    stopRequested = false
                    runCatching { c.stopService(Intent(c, MediaService::class.java)) }
                } else {
                    // Defer stop until onStartCommand() promotes the service to foreground (Android 12-15 rule).
                    stopRequested = true
                }
            }
            art = null; title = ""; site = ""; playing = false
            c.getSystemService(NotificationManager::class.java).cancel(ID)
        }

        private fun releaseSession() {
            session?.let { it.isActive = false; it.release() }
            session = null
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

    private var startedForeground = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first, whatever happens next (foreground-service contract)
        val ok = runCatching {
            val n = build(this)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(ID, n)
        }.isSuccess
        if (!ok) {
            running = false
            fgStarted = false
            stopRequested = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startedForeground = true
        fgStarted = true
        if (stopRequested) {
            running = false
            fgStarted = false
            stopRequested = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        intent?.action?.let { onAction?.invoke(it) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        setWake(this, false)
        running = false
        fgStarted = false
        stopRequested = false
        startedForeground = false
        releaseSession()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
