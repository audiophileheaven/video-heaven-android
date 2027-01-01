// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.tn
import com.audiophileheaven.video.lib.Places
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.audiophileheaven.video.MainActivity
import com.audiophileheaven.video.R
import com.audiophileheaven.video.VideoApp
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.droid.SoundLoop
import kotlinx.coroutines.launch

/** What the lock screen, headsets, watches and the notification see and press. */
class Session(private val app: Application, private val player: Player) {
    private var media: MediaSession? = null
    private var item: Item? = null
    private var art: Bitmap? = null
    private var told: List<Any?> = emptyList()
    private var describedLength = -1L
    private var serving = false

    /** Who may press our keys for us: the screen, while a film is on it (`MainActivity`). */
    val control get() = media?.controller

    private fun open(): MediaSession = media ?: MediaSession(app, "Audiophile Heaven Video Player").also { m ->
        media = m
        m.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = playFromOutside()
            override fun onPause() = player.pause()
            override fun onStop() = player.pause()
            override fun onSkipToNext() { player.next(true) }
            override fun onSkipToPrevious() { player.next(false) }
            override fun onSeekTo(pos: Long) = player.seekTo(pos, SeekTo.EXACT)
            override fun onFastForward() { player.jump(player.settings.value.step) }
            override fun onRewind() { player.jump(-player.settings.value.step) }
            override fun onSetPlaybackSpeed(speed: Float) = player.setSpeed(speed.coerceIn(0.25f, 4f))
            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == BACK) onRewind() else if (action == AHEAD) onFastForward()
            }
        })
        m.setSessionActivity(PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))
    }

    /**
     * Play from the lock screen, a headset or a watch. Android 15 gives the sound only to an app on screen or with its service
     * in front, so the service goes there first (these presses are among the few that may start it from the background).
     */
    private fun playFromOutside() {
        if (player.visible || PlaybackService.running?.front == true) return player.play()
        runCatching { app.startForegroundService(Intent(app, PlaybackService::class.java).setAction(PLAY)) }.onFailure { player.play() }
    }

    fun fileChanged(i: Item) {
        item = i
        art = null
        describedLength = -1
        told = emptyList()
        open().isActive = true
        describe(player.core.state.value)
        ownVolume()
    }

    /** The DAC came or went: the service answers anew how it wants to be treated after a sudden end. */
    fun again() {
        if (PlaybackService.running != null && item != null) runCatching { app.startService(Intent(app, PlaybackService::class.java).setAction(KEEP)) }
    }

    private var provider: VolumeProvider? = null

    /**
     * While our own driver has the DAC, Android's volume does not reach it: the keys, also with the screen off or in another app,
     * and Android's own panel then move the driver's.
     */
    fun ownVolume() {
        val m = media ?: return
        if (!player.own.ours) {
            if (provider != null) m.setPlaybackToLocal(SoundLoop.ATTRIBUTES)
            provider = null
            return
        }
        if (provider != null) return ownLevel(player.own.level())
        val p = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, Loud.STEPS, Math.round(player.own.level() * Loud.STEPS)) {
            // (still on its way while the DAC was pulled out: a place on the DAC is none on the phone's speaker)
            override fun onSetVolumeTo(volume: Int) {
                if (player.own.ours) player.setVolume(volume / Loud.STEPS.toFloat())
            }
            override fun onAdjustVolume(direction: Int) {
                if (player.own.ours && (direction == 1 || direction == -1)) player.stepVolume(direction > 0)
            }
        }
        provider = p
        m.setPlaybackToRemote(p)
    }

    fun ownLevel(v: Float) {
        provider?.currentVolume = Math.round(v * Loud.STEPS)
    }

    /** The picture in the notification: the library's thumbnail once it is read. */
    fun setArt(key: String, b: Bitmap?) {
        if (item?.source?.key != key || b == null) return
        art = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        describedLength = -1
        describe(player.core.state.value)
    }

    private fun describe(s: CoreState) {
        val i = item ?: return
        if (describedLength == s.durationMs) return
        describedLength = s.durationMs
        open().setMetadata(MediaMetadata.Builder().apply {
            putString(MediaMetadata.METADATA_KEY_TITLE, i.title)
            player.playing.value.folder.takeIf { it.isNotEmpty() }?.let { putString(MediaMetadata.METADATA_KEY_ARTIST, Places.shown(it)) }
            putLong(MediaMetadata.METADATA_KEY_DURATION, if (s.durationMs > 0) s.durationMs else -1)
            art?.let { putBitmap(MediaMetadata.METADATA_KEY_ART, it) }
        }.build())
        if (serving) show(s)
    }

    fun stateChanged(s: CoreState) {
        if (item == null) return
        describe(s)
        val now = listOf(s.phase, s.paused, s.seeking, s.waiting, s.speed)
        if (now == told) return
        told = now
        val step = player.settings.value.step
        open().setPlaybackState(PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
            )
            .addCustomAction(BACK, tn(R.plurals.player_back_seconds, step), R.drawable.ic_n_back)
            .addCustomAction(AHEAD, tn(R.plurals.player_ahead_seconds, step), R.drawable.ic_n_ahead)
            .setState(
                when {
                    s.phase == Phase.FAILED -> PlaybackState.STATE_ERROR
                    s.phase == Phase.OPENING || s.waiting -> PlaybackState.STATE_BUFFERING
                    s.paused || s.phase == Phase.ENDED -> PlaybackState.STATE_PAUSED
                    else -> PlaybackState.STATE_PLAYING
                },
                player.core.positionMs(), if (s.paused || s.waiting) 0f else s.speed,
            )
            .build())
        if (!s.paused && s.phase != Phase.ENDED && s.phase != Phase.FAILED) serve() else if (serving) show(s)
    }

    /** The foreground service that keeps the sound alive with the app away. Started while the app is in front. */
    private fun serve() {
        if (serving) return show(player.core.state.value)
        try {
            app.startForegroundService(Intent(app, PlaybackService::class.java))
            serving = true
        } catch (e: IllegalStateException) {
            // (Android refuses from the background: playing goes on while something of the app shows)
            Log.i("ahv-play", "no service: ${e.message}")
        }
    }

    internal fun here() {
        serving = true
    }

    internal fun gone() {
        serving = false
    }

    private fun show(s: CoreState) {
        PlaybackService.running?.update(still(s))
    }

    /** Nothing plays and nothing will by itself. A pause for a call does not count: the service stays, or it could not go on after it. */
    fun still(s: CoreState) = (s.paused || s.phase == Phase.ENDED || s.phase == Phase.FAILED && !player.byItself) && !player.focus.goOn

    /** Another language: everything Android shows of us is told once more. */
    fun inOtherWords() {
        told = emptyList()
        describedLength = -1
        stateChanged(player.core.state.value)
    }

    fun refresh() {
        if (item != null && serving) show(player.core.state.value)
    }

    fun closed() {
        item = null
        art = null
        media?.apply {
            isActive = false
            release()
        }
        media = null
        provider = null
        // (one that was asked for and has not begun yet finds nothing to play and ends itself: stopping it before it was in
        // front would end the whole app)
        if (PlaybackService.running != null) app.stopService(Intent(app, PlaybackService::class.java))
        serving = false
    }

    fun notification(): Notification {
        val s = player.core.state.value
        val m = open()
        val nm = app.getSystemService(NotificationManager::class.java)
        // (once more each time: with another language Android takes its new name)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, t(R.string.notice_name), NotificationManager.IMPORTANCE_LOW).apply {
            description = t(R.string.notice_hint)
            setShowBadge(false)
        })
        fun act(icon: Int, title: String, what: String) = Notification.Action.Builder(
            Icon.createWithResource(app, icon), title,
            PendingIntent.getService(app, what.hashCode(), Intent(app, PlaybackService::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE),
        ).build()
        val still = s.paused || s.phase == Phase.ENDED
        return Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(item?.title.orEmpty())
            .setContentText(Places.shown(player.playing.value.folder))
            .setLargeIcon(art)
            .setContentIntent(m.controller.sessionActivity)
            .setDeleteIntent(PendingIntent.getService(app, 9, Intent(app, PlaybackService::class.java).setAction(CLOSE), PendingIntent.FLAG_IMMUTABLE))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(!still)
            .setShowWhen(false)
            .addAction(act(R.drawable.ic_n_prev, t(R.string.video_previous), PREV))
            .addAction(if (still) act(R.drawable.ic_n_play, t(R.string.play), TOGGLE) else act(R.drawable.ic_n_pause, t(R.string.pause), TOGGLE))
            .addAction(act(R.drawable.ic_n_next, t(R.string.video_next), NEXT))
            .setStyle(Notification.MediaStyle().setMediaSession(m.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    companion object {
        const val CHANNEL = "playing"
        const val ID = 1
        const val BACK = "back"
        const val AHEAD = "ahead"
        const val PREV = "prev"
        const val NEXT = "next"
        const val PLAY = "play"
        const val KEEP = "keep"
        const val TOGGLE = "toggle"
        const val CLOSE = "close"
    }
}

class PlaybackService : Service() {
    private val player get() = (application as VideoApp).player
    var front = false
        private set
    /** With the screen off the phone sleeps unless sound goes out; a film without sound must still go on to the next one. */
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "heaven-video:plays").apply { setReferenceCounted(false) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        val open = player.playing.value.item != null
        if (intent?.action == Session.KEEP && open) return kind()
        // (in front before anything else: Android asks the app for that when it decides who may play. Without an intent it is
        // Android itself that starts this again)
        if (intent != null) toFront()
        if (open) player.session.here()
        if (open) when (intent?.action) {
            Session.PLAY -> player.play()
            Session.TOGGLE -> player.toggle()
            Session.NEXT -> player.next(true)
            Session.PREV -> player.next(false)
            Session.CLOSE -> player.pause()
        }
        if (!open) {
            // (pressed after the file was closed; or started again by Android after a sudden end, with the DAC to put right)
            stopForeground(STOP_FOREGROUND_REMOVE)
            player.session.closed()
            player.scope.launch {
                player.own.healed()
                if (player.playing.value.item == null) stopSelf()
            }
            return START_NOT_STICKY
        }
        update(player.session.still(player.core.state.value))
        return kind()
    }

    /** With the DAC in hand Android is to start this again should the app be ended: somebody has to give the DAC back. */
    private fun kind() = if (player.own.must) START_STICKY else START_NOT_STICKY

    fun update(still: Boolean) {
        if (!still && !front) toFront()
        else getSystemService(NotificationManager::class.java).notify(Session.ID, player.session.notification())
        if (still) {
            runCatching { awake.release() }
            // paused: the notification may be swiped away. Not while the DAC is ours: without a service in front Android ends an app
            // that is swiped away at once, and nobody gives the DAC back
            if (player.own.must) return
            if (front) stopForeground(STOP_FOREGROUND_DETACH)
            front = false
        } else if (!awake.isHeld) awake.acquire(8 * 3_600_000L)
    }

    private fun toFront() {
        try {
            startForeground(Session.ID, player.session.notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            front = true
        } catch (e: IllegalStateException) {
            Log.i("ahv-play", "not to the front: ${e.message}")
        }
    }

    /** The app is swiped away from the recent apps: the film stops with it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // (the DAC first: with the film closed this service ends, and Android ends the app in the same breath)
        player.own.leaveNow()
        player.close()
        stopSelf()
    }

    override fun onDestroy() {
        running = null
        runCatching { awake.release() }
        player.session.gone()
        getSystemService(NotificationManager::class.java).cancel(Session.ID)
        super.onDestroy()
    }

    companion object {
        var running: PlaybackService? = null
            private set
    }
}
