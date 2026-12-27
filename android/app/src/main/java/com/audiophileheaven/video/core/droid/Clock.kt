// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.droid

import kotlin.math.abs

/** The picture's time in the file. The sound corrects it while it plays; alone it runs by the phone's own clock. */
class Clock {
    private var baseUs = 0L
    private var baseNs = 0L
    private var rate = 1f
    private var running = false

    val isRunning: Boolean @Synchronized get() = running

    @Synchronized fun now(ns: Long = System.nanoTime()): Long = if (running) baseUs + ((ns - baseNs) / 1000 * rate).toLong() else baseUs

    /** Stands still at [us]. */
    @Synchronized fun hold(us: Long) {
        baseUs = us
        running = false
    }

    @Synchronized fun go() {
        if (running) return
        baseNs = System.nanoTime()
        running = true
    }

    @Synchronized fun pause() {
        baseUs = now()
        running = false
    }

    @Synchronized fun free(us: Long, run: Boolean) {
        baseUs = us
        baseNs = System.nanoTime()
        running = run
    }

    @Synchronized fun setRate(r: Float) {
        if (r == rate) return
        val ns = System.nanoTime()
        baseUs = now(ns)
        baseNs = ns
        rate = r
    }

    /** The sound says: at [ns] the file was at [us]. Small errors are worked off gently, big ones at once. */
    @Synchronized fun sync(us: Long, ns: Long) {
        val off = us - now(ns)
        if (!running || abs(off) > 80_000) {
            baseUs = us
            baseNs = ns
            running = true
        } else {
            baseUs += off / 8
        }
    }

    /** When the phone's clock shows [us]; null while it stands. */
    @Synchronized fun due(us: Long): Long? = if (running) baseNs + ((us - baseUs) * 1000 / rate).toLong() else null
}
