// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import java.io.File

/**
 * Smooth motion asks far more of a phone's graphics driver than anything else here, and a driver that fails can take the whole app down, or
 * the phone. The choice is kept, so the next film would do it again, and so on for good. So until the engine has run here for [PROVEN]
 * seconds, a [mark] in the app's own folder says while something can go wrong: [version] of the app, the process, and how many tries before
 * this one never came to an end. Found at the next start it is asked how that process ended: a crash is an answer at once; anything else
 * (closed by hand because it hung? the phone restarted?) is one the second time. Once proven it is not looked at any more ([proven]).
 */
class FirstTry(private val mark: File, private val version: Int, private val pid: Int) {
    /** It ran here well enough, in this version and with this system: nothing is marked. */
    @Volatile var proven = false
    /** It is being tried now. */
    @Volatile var open = false
        private set
    private var ran = 0
    private var unfinished = 0
    private var written = -1

    /** Once, when the app starts: is smooth motion to blame for how the app ended? [crashed]: did the process with this number crash? */
    @Synchronized fun failed(crashed: (Int) -> Boolean): Boolean {
        val (v, p, n) = runCatching { mark.readText().trim().split(' ').map(String::toInt) }.getOrNull()?.takeIf { it.size == 3 } ?: return false
        if (v == version) {
            unfinished = n
            if (p == 0) return false
            if (!crashed(p) && n + 1 < TWICE) {
                unfinished = n + 1
                write(0)
                return false
            }
        }
        mark.delete()
        unfinished = 0
        return v == version
    }

    /** The driver is about to get the engine (any thread; it is on the disk when this returns). */
    @Synchronized fun begins() {
        if (proven) return
        if (!open) ran = 0
        open = true
        write(pid)
    }

    /**
     * Looked at once a second. [runs]: it makes pictures of a film that plays, on the screen. [risky]: the driver works for it now, or is about
     * to; paused, or away from the screen, nothing can go wrong. [wanted]: it runs, or will. True: now it is proven.
     */
    @Synchronized fun second(runs: Boolean, risky: Boolean, wanted: Boolean): Boolean {
        if (!open) return false
        if (runs) ran++
        if (ran >= PROVEN) {
            proven = true
            open = false
            unfinished = 0
            written = -1
            mark.delete()
            return true
        }
        write(if (wanted && risky) pid else 0)
        if (!wanted) open = false
        return false
    }

    private fun write(p: Int) {
        if (written == p) return
        written = p
        if (p == 0 && unfinished == 0) mark.delete() else runCatching { mark.writeText("$version $p $unfinished") }
    }

    companion object {
        /** Long enough to reach the choice and take it back, should it fall later than that. */
        const val PROVEN = 10
        const val TWICE = 2
    }
}
