// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import kotlin.math.abs
import kotlin.math.roundToInt

/** How often the screen should draw, so that a film's pictures stand evenly. */
object Beat {
    /**
     * The rate to ask Android for, 0: no wish. [film]: its pictures a second as played (0: not known). [rates]: what this screen can do.
     * [motion]: how many pictures a second smooth motion makes, 0: none.
     *
     * With motion: the highest rate up to that. Without: the highest in which each picture stands equally long (24 on 120: five beats
     * each, on 60 it would be two, three, two, three), so the controls stay as smooth as the screen can be. When none fits (25 on 60 and
     * 120), the film's own rate: Android then knows best.
     */
    fun wish(film: Float, rates: List<Float>, motion: Int): Float {
        if (motion > 0) return rates.filter { it < motion + 1 }.maxOrNull() ?: rates.minOrNull() ?: 0f
        if (film !in 1f..300f) return 0f
        return rates.filter { it > 47 && even(film, it) }.maxOrNull() ?: film
    }

    /** Does a picture stand for a whole number of beats? (23.976 on 120: one beat too many in 40 s, nobody sees it.) */
    fun even(film: Float, screen: Float): Boolean {
        val n = screen / film
        return n > 0.99f && abs(n - n.roundToInt()) < 0.012f
    }
}
