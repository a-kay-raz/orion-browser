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
        @Volatile private var focusHeld = false
        // We paused for a transient loss (a call): keep the focus request so the GAIN
        // callback can resume playback instead of leaving YouTube paused for good.
        @Volatile private var pausedByFocus = false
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
        private val focusListener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                // a call / another app took audio for a moment: pause, then resume on GAIN
                android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    pausedByFocus = true; onAction?.invoke("pause")
                }
                // another app took audio for good: pause, don't resume over it
                android.media.AudioManager.AUDIOFOCUS_LOSS -> {
                    focusHeld = false; pausedByFocus = false; onAction?.invoke("pause")
                }
                android.media.AudioManager.AUDIOFOCUS_GAIN -> {
                    focusHeld = true
                    if (pausedByFocus) { pausedByFocus = false; onAction?.invoke("play") }
                }
                // CAN_DUCK (a notification ding): no volume knob for page media, and
                // pausing YouTube for every ding reads as broken — keep playing.
            }
        }
        private var title = ""; private var site = ""; private var playing = false; private var art: Bitmap? = null
        @Volatile private var running = false // true only once onStartCommand really started
        @Volatile private var startPending = false
        @Volatile private var wantRunning = false // a start delivered after stop() must not resurrect

        fun update(c: Context, title: String, site: String, playing: Boolean, art: Bitmap?) {
            wantRunning = true
            this.title = title; this.site = site; this.playing = playing; this.art = art
            val s = session ?: MediaSession(c.applicationContext, "orion").also { s ->
                session = s
                s.setCallback(object : MediaSession.Callback() {
                    override fun onPlay() { pausedByFocus = false; onAction?.invoke("play") }
                    override fun onPause() { pausedByFocus = false; onAction?.invoke("pause") }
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
            val am = c.getSystemService(android.media.AudioManager::class.java)
            if (playing) pausedByFocus = false
            if (playing && !focusHeld) {
                val req = focus ?: android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setOnAudioFocusChangeListener(focusListener).build().also { focus = it }
                focusHeld = am.requestAudioFocus(req) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else if (!playing && !pausedByFocus) {
                // a focus pause keeps its request: abandoning it would cancel the GAIN resume
                focus?.let { am.abandonAudioFocusRequest(it) }; focus = null; focusHeld = false
            }
            if (running) c.getSystemService(NotificationManager::class.java).notify(ID, build(c))
            else if (!startPending) {
                startPending = true
                // running flips true in onStartCommand, not here: a denied start must
                // not leave us believing the service is up (next update retries)
                runCatching { c.startForegroundService(Intent(c, MediaService::class.java)) }
                    .onFailure { startPending = false }
            }
        }

        fun stop(c: Context) {
            wantRunning = false; startPending = false; pausedByFocus = false; setWake(c, false)
            title = ""; site = ""; playing = false; art = null
            focus?.let { c.getSystemService(android.media.AudioManager::class.java).abandonAudioFocusRequest(it) }
            focus = null; focusHeld = false
            session?.let { it.isActive = false; it.release() }; session = null
            running = false; c.stopService(Intent(c, MediaService::class.java))
            // if a start is still in flight, onStartCommand sees wantRunning=false and stops itself
            c.getSystemService(NotificationManager::class.java).cancel(ID)
        }

        /** Service destroyed (by stop() or the system): drop every static it owned. */
        private fun onServiceGone(c: Context) {
            running = false; startPending = false; pausedByFocus = false; setWake(c, false)
            focus?.let { runCatching { c.getSystemService(android.media.AudioManager::class.java).abandonAudioFocusRequest(it) } }
            focus = null; focusHeld = false
            session?.let { runCatching { it.isActive = false; it.release() } }; session = null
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
        startPending = false
        // startForeground first, whatever happens next (foreground-service contract)
        val started = runCatching {
            val n = build(this)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(ID, n)
        }.isSuccess
        if (!started || !wantRunning) { // stopped while the start was in flight: no resurrection
            running = false; stopSelf(startId); return START_NOT_STICKY
        }
        running = true
        // a pause the user pressed themselves cancels any focus-resume
        if (intent?.action == "pause") pausedByFocus = false
        intent?.action?.let { onAction?.invoke(it) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        onServiceGone(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
