// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

/**
 * Is smooth motion too much for this phone, or did it only stumble? Looks at the engine's own numbers once a second while a film plays.
 *
 * The engine falls back to blending by itself, after three late pictures of its own or two pictures of the film that never came, whoever lost
 * them. Until 0.6.1 three seconds of that ended smooth motion for every such film: four lost pictures within 4.5 s were enough, on a graphics
 * chip that had nearly all of its time left. Now a stumble is waited out, and only what is too slow steadily counts. docs/MOTION-0.6.2.md; the
 * numbers were found with tools/motion-lab, on no phone yet.
 */
class Verdict {
    /**
     * [level]: 0 all of the engine, 1 its lighter search, 2 blending. [chip]: milliseconds that 95 of 100 beats took on the graphics chip, 0: not told.
     * [beat]: milliseconds from one new picture to the next. [drawn]: pictures drawn in the last second. [own]: beats and movements that came late by
     * the engine's own work, [lost]: pictures of the film that never came; both counted since the film began.
     */
    data class Look(val level: Int, val reason: String, val chip: Double, val beat: Double, val drawn: Double, val own: Long, val lost: Long) {
        val room get() = if (chip > 0) chip < ROOM * beat else level < 2
        val few get() = drawn < FEW * 1000 / beat
    }

    /** [ANEW]: a stumble, the engine begins anew. [LIGHTER]: too slow, one step down. */
    enum class Act { NONE, ANEW, LIGHTER }

    private var second = 0
    private var quiet = 0
    private var own = -1L
    private var lost = -1L
    /** The last ten seconds, the newest last: did the engine blend for want of time, were too few drawn, how many came late by its own work? */
    private val blended = ArrayDeque<Boolean>()
    private val few = ArrayDeque<Boolean>()
    private val late = ArrayDeque<Long>()

    /** What was too much, in words, after [Act.LIGHTER]. */
    var why = ""
        private set
    /** Stumbles since the film began. */
    var stumbles = 0
        private set

    /** A film begins, goes on after a pause or a jump, or a step was taken: what comes now gets its own time. */
    fun begin(film: Boolean = false) {
        second = 0
        quiet = 0
        own = -1
        lost = -1
        blended.clear()
        few.clear()
        late.clear()
        if (film) stumbles = 0
    }

    fun look(l: Look): Act {
        // (with another film the engine counts from nought again)
        val more = if (own < 0) 0 else (l.own - own).coerceAtLeast(0)
        val gone = if (lost < 0) 0 else (l.lost - lost).coerceAtLeast(0)
        own = l.own
        lost = l.lost
        quiet = if (more + gone > 0) 0 else quiet + 1
        // (the first seconds of a film, or of a step, tell nothing: the driver builds its programs, the chip's clock comes up)
        if (++second > GRACE) {
            blended.add(l.level >= 2 && !l.room)
            few.add(l.few)
            late.add(more)
            if (blended.size > SPAN) { blended.removeFirst(); few.removeFirst(); late.removeFirst() }
            why = when {
                few.count { it } >= STEADY -> "too few drawn: ${l.drawn.toInt()} of ${(1000 / l.beat).toInt()} a second"
                blended.count { it } >= STEADY -> "over its time: ${"%.1f".format(java.util.Locale.ROOT, l.chip)} of ${"%.1f".format(java.util.Locale.ROOT, l.beat)} ms"
                // (one bad second is a stumble, however many beats it cost)
                late.count { it > 0 } >= LATELY && late.sum() > LATE * SPAN * 1000 / l.beat -> "late by its own work: ${late.sum()} in ${late.size} s"
                else -> ""
            }
            if (why.isNotEmpty()) return Act.LIGHTER
        }
        // (its search made lighter for its own lateness is the engine's to take back; a loss that was not its doing is over at once)
        if (l.level > 0 && !l.few && ("dropped" in l.reason || l.room && quiet >= QUIET)) {
            stumbles++
            return Act.ANEW
        }
        return Act.NONE
    }

    companion object {
        /** Seconds that are looked at, and in how many of them it has to be too slow. */
        const val SPAN = 10
        const val STEADY = 8
        const val GRACE = 5
        const val QUIET = 3
        /** One beat in fifty late by the engine's own work, over the whole span. */
        const val LATE = 0.02
        /** And not all at once: in so many of the seconds that are looked at. */
        const val LATELY = 4
        /** The chip has room: less than so much of a beat. */
        const val ROOM = 0.6
        /** Fewer than nine of ten pictures came to be drawn. */
        const val FEW = 0.9
        /** The part of a beat that the engine may take on the chip before it calls it too much: a phone's chip turns its clock down until it is well busy, so half a beat says little. */
        const val LOAD = 0.8f
    }
}
