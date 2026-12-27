// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Phase

/**
 * No jump may block the player. An exact jump decodes everything since the last key picture: in a film that has few of them, or
 * whose file was cut off, that can take a long time, and a decoder may never answer at all. Asked four times a second.
 */
class Reach {
    enum class Next { WAIT, KEY, ANEW, START }

    private var key = ""
    private var opened = 0
    /** Since the file was opened something was there to see or hear. */
    private var landed = false
    private var goal = -1L
    private var since = 0L
    private var asked = 0L
    private var tried = 0
    /** Where the film last played by itself: there it is opened anew. */
    var before = 0L
        private set

    /** [at]: where it is, or goes while a jump runs. [from]: where the film was opened, for the [nth] time. [now]: milliseconds of a clock that only runs. */
    fun look(s: CoreState, at: Long, from: Long, nth: Int, now: Long): Next {
        if (nth != opened) {
            opened = nth
            landed = false
            before = from
            since = 0
            if (s.key != key) tried = 0
            key = s.key
        }
        if (s.phase == Phase.READY && !s.seeking && !s.waiting) landed = true
        // (a file is READY once it is known; its first picture may still be a long way off)
        val opening = from > 0 && !landed && (s.phase == Phase.OPENING || s.waiting)
        if (!s.seeking && !opening || s.phase == Phase.FAILED) {
            since = 0
            goal = -1
            if (s.phase == Phase.READY && landed) {
                before = at
                tried = 0
            }
            return Next.WAIT
        }
        if (since == 0L) since = now
        if (at != goal) {
            goal = at
            asked = now
        }
        // (a finger that goes on asking for other places gets a little longer, never for ever)
        val long = if (tried == 0) now - asked >= LIMIT || now - since >= 2 * LIMIT else now - since >= LIMIT
        if (opening) {
            if (tried == OVER || now - since < OPENING) return Next.WAIT
            tried = OVER
            return Next.START
        }
        if (!long || tried > 1) return Next.WAIT
        since = now
        return if (tried++ == 0) Next.KEY else Next.ANEW
    }

    companion object {
        const val LIMIT = 4_000L
        /** A film opened where it was left: also the opening itself takes its time. */
        const val OPENING = 10_000L
        private const val OVER = 9
    }
}
