// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.play.Care.Why

/**
 * How much of the chosen smooth motion the phone gets to do: 120 pictures a second, 60, or as filmed (0). The same manners as [Care]:
 * less by itself, one step at a time, more only with another film, a new choice, or the end of battery saver.
 */
class Ease {
    data class Now(val rate: Int, val why: Why? = null)

    private val late = ArrayList<Pair<Kind, Int>>()
    private var warm = MOST
    var saver = false

    fun now(chosen: Int, kind: Kind?): Now {
        if (chosen == 0) return Now(0)
        if (saver) return Now(0, Why.SAVER)
        val pictures = late.filter { kind != null && it.first.like(kind) }.minOfOrNull { it.second } ?: MOST
        val most = minOf(pictures, warm)
        return if (chosen <= most) Now(chosen) else Now(most, if (warm <= pictures) Why.WARM else Why.LATE)
    }

    /** What was too much, to be kept until the app is opened again (as in [Care.kept]). */
    var kept: Set<String>
        get() = late.map { (k, n) -> k.word(n) }.toSet()
        set(v) {
            late.clear()
            late += v.mapNotNull(::kindOf)
        }

    fun tooMuch(kind: Kind, rate: Int) {
        late.removeAll { it.first == kind }
        late += kind to if (rate > 60) 60 else 0
    }

    fun heat(status: Int) {
        warm = minOf(warm, allowed(status))
    }

    fun another(status: Int) {
        warm = allowed(status)
    }

    fun chosen(kind: Kind?, status: Int) {
        if (kind != null) late.removeAll { it.first.like(kind) }
        warm = allowed(status)
    }

    private fun allowed(status: Int) = if (status >= 3) 0 else if (status == 2) 60 else MOST

    companion object {
        private const val MOST = 120
        val CHOICES = listOf(0, 60, 120)

        /** How many pictures a second are to be made for this film: 0 when it has as many already, or when mpv draws words into it, which would bend. */
        fun made(now: Now, fps: Float, words: Boolean): Int = if (words || fps >= now.rate - 1) 0 else now.rate

        fun word(rate: Int) = if (rate == 0) "as filmed" else "at $rate pictures a second"

        fun said(now: Now): String = when (now.why) {
            Why.LATE -> "Smooth motion is too much for this film here: now ${word(now.rate)}"
            Why.WARM -> "The phone gets warm: movement is now ${word(now.rate)}"
            Why.SAVER -> "Battery saver: movement is as filmed until it is off"
            Why.CANNOT, null -> ""
        }

        /**
         * The line under the choice. [state]: what the engine is doing; [fps]: the film's pictures a second as played; [screen]: what the
         * screen can do at most.
         */
        fun line(chosen: Int, now: Now, state: State, fps: Float, screen: Float, why: String): String = when {
            chosen == 0 -> "The film's own pictures, each at its time."
            state == State.NO_CORE -> "Only with the mpv core; Android's own plays now."
            state == State.CANNOT -> "This phone's graphics do not do it: $why."
            now.why == Why.SAVER -> "Rests while battery saver is on."
            now.why == Why.LATE -> "Too much for this phone with this film: ${word(now.rate)}. Tap $chosen to try again."
            now.why == Why.WARM -> "The phone is warm: ${word(now.rate)}, until the next film. Tap $chosen to try again."
            state == State.WORDS -> "Rests: these subtitles are drawn into the picture and would bend with it."
            state == State.WARMING -> "Getting ready. The first time takes a few seconds."
            fps >= now.rate - 1 -> "This film has ${fps.toInt()} pictures a second already: nothing is added."
            screen < chosen - 1 -> "New pictures between the film's own. This screen shows ${Math.round(screen)} a second at most."
            else -> "New pictures between the film's own, $chosen a second: movement gets smooth."
        }

        /** What can stand there while the panel is open, for its room. */
        fun notes(screen: Float): List<String> = CHOICES.flatMap { c ->
            listOf(Now(c) to State.RUNS, Now(c) to State.WARMING, Now(c) to State.WORDS, Now(0, Why.LATE) to State.RESTS, Now(60, Why.WARM) to State.RUNS).flatMap { (n, s) -> listOf(24f, 120f).map { line(c, n, s, it, screen, "") } }
        }
    }

    enum class State { OFF, NO_CORE, CANNOT, WORDS, RESTS, WARMING, RUNS }
}
