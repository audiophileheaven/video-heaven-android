// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Falls asleep before the film ends: after some minutes the sound goes out slowly and the video waits where it is; or after this one. */
class Sleep(private val player: Player, private val scope: CoroutineScope) {
    /** Minutes; [OFF], or [END]: when this video is over. */
    private val _set = MutableStateFlow(OFF)
    val set: StateFlow<Int> = _set
    /** Minutes left, rounded up; 0 when no time runs. */
    private val _left = MutableStateFlow(0)
    val left: StateFlow<Int> = _left
    private var job: Job? = null

    fun set(minutes: Int) {
        job?.cancel()
        // (chosen in the last seconds: the sound comes back as it went, not with a jump)
        if (player.night != 1f) back()
        _set.value = minutes
        _left.value = maxOf(minutes, 0)
        if (minutes <= 0) return
        val at = SystemClock.elapsedRealtime() + minutes * 60_000L
        job = scope.launch {
            while (true) {
                val ms = at - SystemClock.elapsedRealtime()
                _left.value = ((ms + 59_999) / 60_000).toInt().coerceAtLeast(0)
                if (ms <= 0) break
                // (in the last seconds the sound sinks, evenly to the ear)
                if (ms < FADE) {
                    rise?.cancel()
                    player.night = (ms.toFloat() / FADE).let { it * it }
                }
                delay(if (ms < FADE + 1_000) 50 else 1_000)
            }
            val ours = !player.paused
            // (in the middle of a call it waits already, to go on after it: not tonight)
            if (ours || player.focus.goOn) player.pause()
            _set.value = OFF
            if (ours) player.say(Said(R.string.say_sleep_paused))
            // (the fade is over once nothing sounds any more)
            delay(400)
            player.night = 1f
        }
    }

    private var rise: Job? = null

    private fun back() {
        rise?.cancel()
        rise = scope.launch {
            val from = player.night
            for (i in 1..BACK / 50) {
                delay(50)
                val x = i * 50f / BACK
                player.night = from + (1 - from) * x * x * (3 - 2 * x)
            }
            player.night = 1f
        }
    }

    /** The sound is going out for the night this moment. */
    val fades get() = job?.isActive == true && player.night < 1f && rise?.isActive != true

    /** This video was to be the last one: true once, and the timer is done. */
    fun endsHere(): Boolean {
        if (_set.value != END) return false
        set(OFF)
        return true
    }

    companion object {
        const val OFF = 0
        const val END = -1
        const val FADE = 12_000L
        private const val BACK = 1_500
    }
}
