// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.audiophileheaven.video.core.droid.SoundLoop

/** Manners with other apps' sound: a call pauses, a short word from a map only lowers, pulled headphones pause. */
class Focus(private val context: Context, private val player: Player) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var held = false
        set(v) {
            val news = field != v
            field = v
            if (news) if (v) player.own.wake() else player.own.lookSoon()
        }
    /** The sound is ours to make. */
    val mine get() = held
    /** Paused by another app for a moment: go on when it is done. */
    var goOn = false
    /** It was sound alone, with the app away, when that began: then it goes on wherever the user is by then. */
    private var wasAway = false
    /** The other app was done at this time, while its screen (a call's) still covered ours. */
    private var freeAt = 0L
    private var listening = false
    private val main = Handler(Looper.getMainLooper())
    private val again = Runnable { if (held) free() }

    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(SoundLoop.ATTRIBUTES)
        .setWillPauseWhenDucked(false)
        .setOnAudioFocusChangeListener({ c ->
            when (c) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    held = true
                    free()
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    player.own.drop()
                    held = false
                    forget()
                    player.setDuck(1f)
                    player.pause()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    player.own.drop()
                    // (not held meanwhile: play pressed during a call asks Android, which says no)
                    held = false
                    if (!goOn) wasAway = !player.visible
                    goOn = goOn || !player.paused
                    player.hold()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player.setDuck(0.25f)
            }
        }, main)
        .build()

    /** The sound is ours again. Between ringing and speaking Android frees it for a moment: that is not the end of the call. */
    private fun free() {
        main.removeCallbacks(again)
        if (goOn && (am.mode == AudioManager.MODE_RINGTONE || am.mode == AudioManager.MODE_IN_CALL)) {
            main.postDelayed(again, 300)
            return
        }
        player.setDuck(1f)
        val wanted = goOn
        goOn = false
        if (wanted && (wasAway || player.visible)) {
            player.own.wake()
            player.core.setPaused(false)
        }
        else if (wanted) {
            // watched when the call came, not on screen now: only if it comes back right after (the call's own screen closing)
            freeAt = SystemClock.elapsedRealtime()
            player.session.refresh()
        }
    }

    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            // (we took the DAC from Android, or play through it past Android: nobody pulled anything out)
            if (i?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !player.own.ours && !player.own.switching) {
                goOn = false
                player.pause()
            }
        }
    }

    /** Whatever was to go on by itself does not any more: somebody paused or played by hand. */
    fun forget() {
        main.removeCallbacks(again)
        goOn = false
        freeAt = 0
    }

    /** The app is on screen again. */
    fun back() {
        if (freeAt > 0 && SystemClock.elapsedRealtime() - freeAt < CLOSING_MS && player.paused) player.play()
        freeAt = 0
    }

    /** True when the sound may play. */
    fun gain(): Boolean {
        if (!listening) {
            androidx.core.content.ContextCompat.registerReceiver(context, unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
        }
        if (held) {
            forget()
            return true
        }
        held = am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // (refused in the middle of a call: what was playing before it still goes on after it)
        if (held) {
            forget()
            player.setDuck(1f)
        } else player.say(Said(R.string.say_sound_held))
        return held
    }

    fun leave() {
        forget()
        player.own.linger()
        player.setDuck(1f)
        am.abandonAudioFocusRequest(request)
        held = false
        if (listening) {
            runCatching { context.unregisterReceiver(unplugged) }
            listening = false
        }
    }

    private companion object {
        /** So long may the call's own screen stay after hanging up. */
        const val CLOSING_MS = 10_000L
    }
}
