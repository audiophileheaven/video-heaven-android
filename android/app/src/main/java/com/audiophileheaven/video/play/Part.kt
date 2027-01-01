// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.lib.Names
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** A part of the video that plays again and again: a guitar solo to learn, a line to hear once more. Set in two taps. */
class Part(private val player: Player, private val scope: CoroutineScope) {
    /** [to] is -1 while only the beginning is set. */
    data class Span(val from: Long, val to: Long = -1)

    private val _now = MutableStateFlow<Span?>(null)
    val now: StateFlow<Span?> = _now
    private var watch: Job? = null

    /** One key for all three: here it begins, here it ends, no more. */
    fun tap() {
        val at = player.core.positionMs()
        val s = _now.value
        when {
            s == null -> {
                _now.value = Span(at)
                player.say(Said(R.string.say_part_begins, Names.time(at)))
            }
            s.to >= 0 -> {
                clear()
                player.say(Said(R.string.say_part_over))
            }
            // (the end came before the beginning: they change places)
            kotlin.math.abs(at - s.from) < LEAST -> player.say(Said(R.string.say_part_short))
            else -> {
                _now.value = Span(minOf(at, s.from), maxOf(at, s.from))
                again()
                player.say(Said(R.string.say_part_repeats, Names.time(minOf(at, s.from)), Names.time(maxOf(at, s.from))))
            }
        }
    }

    fun clear() {
        if (_now.value == null) return
        _now.value = null
        watch?.cancel()
        player.core.setPart(-1, -1)
    }

    /** Told to the core (again, when another core has taken over). */
    fun again() {
        val s = _now.value?.takeIf { it.to >= 0 } ?: return
        watch?.cancel()
        val own = player.core.setPart(s.from, s.to)
        watch = scope.launch {
            if (own) {
                if (player.core.positionMs() > s.to) player.seekTo(s.from, SeekTo.EXACT)
                return@launch
            }
            var before = 0L
            while (true) {
                val c = player.core.state.value
                val at = player.core.positionMs()
                // (only when it plays across the end: a seek to a place behind it is the viewer's wish)
                if (c.phase == Phase.READY && !c.seeking && at >= s.to && before < s.to || c.phase == Phase.READY && before == 0L && at > s.to) player.core.seek(s.from, SeekTo.EXACT)
                before = at
                delay(30)
            }
        }
    }

    private companion object {
        const val LEAST = 500L
    }
}
