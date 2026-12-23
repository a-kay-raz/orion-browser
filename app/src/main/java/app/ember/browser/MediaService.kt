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
import android.os.PowerManager

/**
 * What's playing in a tab, as a real Android media player: a media notification (also on the lock
 * screen) with previous / play-pause / next / seek slider, the page's artwork, a wake lock while
 * playing, and a foreground service so Android doesn't stop sound when the screen is off.
 *
 * NOTE: We intentionally do NOT call AudioManager.requestAudioFocus() here — Chromium's WebView
 * manages its own AudioFocusRequest internally, and requesting focus from MediaService in the same
 * process steals focus from WebView and causes it to self-pause right after starting playback.
 */
class MediaService : Service() {

    companion object {
        private const val CHANNEL = "media"
        private const val ID = 7
        private const val WAKE_LOCK_TAG = "osiris:media"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        /** The browser: plays, pauses and skips in the page ("play", "pause", "nexttrack", "previoustrack"). */
        var onAction: ((String) -> Unit)? = null
        /** The browser: seeks in the active media element (target position in milliseconds). */
        var onSeek: ((Long) -> Unit)? = null

        private var activeOwner: Any? = null
        private var ownerAction: ((String) -> Unit)? = null
        private var ownerSeek: ((Long) -> Unit)? = null

        private var session: MediaSession? = null
        // Screen off, the CPU sleeps and the page's segment fetches stall: a partial
        // wake lock while playing is what actually keeps background audio alive.
        private var wakeLock: PowerManager.WakeLock? = null
        private var title = ""; private var site = ""; private var playing = false; private var art: Bitmap? = null
        private var positionMs = 0L
        private var durationMs = 0L
        private var playbackRate = 1f
        private var running = false
        private var fgStarted = false
        private var stopRequested = false

        fun update(
            c: Context,
            title: String,
            site: String,
            playing: Boolean,
            art: Bitmap?,
            positionMs: Long = this.positionMs,
            durationMs: Long = this.durationMs,
            playbackRate: Float = this.playbackRate,
            owner: Any? = null,
            actionCb: ((String) -> Unit)? = null,
            seekCb: ((Long) -> Unit)? = null,
        ) {
            if (owner != null) {
                activeOwner = owner
                ownerAction = actionCb
                ownerSeek = seekCb
            }
            this.title = title; this.site = site; this.playing = playing; this.art = art
            this.positionMs = positionMs.coerceAtLeast(0L)
            this.durationMs = durationMs.coerceAtLeast(0L)
            this.playbackRate = if (playbackRate > 0f && playbackRate.isFinite()) playbackRate else 1f
            stopRequested = false
            val appCtx = c.applicationContext
            val s = ensureSession(appCtx)
            applyMetadataAndState(s)
            s.isActive = true
            if (playing) acquireWakeLock(appCtx) else releaseWakeLock()
            if (!running) {
                if (runCatching { c.startForegroundService(Intent(c, MediaService::class.java)) }.isSuccess) {
                    running = true
                    fgStarted = false
                }
            } else c.getSystemService(NotificationManager::class.java).notify(ID, build(c))
        }

        fun updateProgress(c: Context, positionMs: Long, durationMs: Long, playbackRate: Float, owner: Any? = null) {
            if (owner != null && activeOwner != null && activeOwner !== owner) return
            val s = session ?: return
            this.positionMs = positionMs.coerceAtLeast(0L)
            this.durationMs = durationMs.coerceAtLeast(0L)
            this.playbackRate = if (playbackRate > 0f && playbackRate.isFinite()) playbackRate else 1f
            applyMetadataAndState(s)
            if (running && fgStarted) {
                c.getSystemService(NotificationManager::class.java).notify(ID, build(c))
            }
        }

        fun stop(c: Context, owner: Any? = null) {
            if (owner != null && activeOwner != null && activeOwner !== owner) return
            if (owner == null || activeOwner === owner) {
                activeOwner = null; ownerAction = null; ownerSeek = null
            }
            releaseWakeLock()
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
            positionMs = 0L; durationMs = 0L; playbackRate = 1f
            c.getSystemService(NotificationManager::class.java).cancel(ID)
        }

        private fun ensureSession(appCtx: Context): MediaSession {
            return session ?: MediaSession(appCtx, "orion").also { s ->
                session = s
                s.setCallback(object : MediaSession.Callback() {
                    override fun onPlay() { (ownerAction ?: onAction)?.invoke("play") }
                    override fun onPause() { (ownerAction ?: onAction)?.invoke("pause") }
                    override fun onSkipToNext() { (ownerAction ?: onAction)?.invoke("nexttrack") }
                    override fun onSkipToPrevious() { (ownerAction ?: onAction)?.invoke("previoustrack") }
                    override fun onStop() { (ownerAction ?: onAction)?.invoke("pause") }
                    override fun onSeekTo(pos: Long) {
                        val clamped = if (durationMs > 0L) pos.coerceIn(0L, durationMs) else pos.coerceAtLeast(0L)
                        positionMs = clamped
                        applyMetadataAndState(s)
                        (ownerSeek ?: onSeek)?.invoke(clamped)
                    }
                })
            }
        }

        private fun applyMetadataAndState(s: MediaSession) {
            val md = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, site)
                .apply {
                    art?.let {
                        putBitmap(MediaMetadata.METADATA_KEY_ART, it)
                        putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
                    }
                    if (durationMs > 0L) putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                }
                .build()
            s.setMetadata(md)
            val baseActions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
            val actions = if (durationMs > 0L) baseActions or PlaybackState.ACTION_SEEK_TO else baseActions
            val pos = if (durationMs > 0L) positionMs.coerceIn(0L, durationMs) else PlaybackState.PLAYBACK_POSITION_UNKNOWN
            val speed = if (playing) playbackRate else 0f
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, pos, speed)
                    .build(),
            )
        }

        private fun acquireWakeLock(appCtx: Context) {
            runCatching {
                val wl = wakeLock ?: appCtx.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { setReferenceCounted(false) }
                    .also { wakeLock = it }
                if (!wl.isHeld) wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }

        private fun releaseWakeLock() {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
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
                .setShowWhen(false)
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
            releaseWakeLock()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startedForeground = true
        fgStarted = true
        if (stopRequested) {
            running = false
            fgStarted = false
            stopRequested = false
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        intent?.action?.let { (ownerAction ?: onAction)?.invoke(it) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        fgStarted = false
        stopRequested = false
        startedForeground = false
        releaseWakeLock()
        releaseSession()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
