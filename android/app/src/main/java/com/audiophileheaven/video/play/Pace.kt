// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.Phase

/**
 * Does the core keep up? Fed about once a second; says when more than one picture in twelve was dropped for two spans of four
 * seconds in a row. The first moments after an opening, a seek or a pause do not count: every player drops some there. Nor does
 * fast playing: at 2x a film of 60 pictures has more of them than the screen can show.
 */
class Pace(private val settle: Long = SETTLE, private val wide: Long = SPAN) {
    private var key = ""
    private var calmAt = 0L
    private var fromAt = 0L
    private var fromDropped = 0L
    private var bad = 0

    /** [now] in milliseconds. True once, when it is time for something lighter. */
    fun late(s: CoreState, now: Long): Boolean {
        val calm = s.phase == Phase.READY && !s.paused && !s.seeking && !s.waiting && s.video != null && s.speed <= 1f
        if (!calm || s.key != key) {
            key = s.key
            start(now)
            bad = 0
            return false
        }
        if (now < calmAt + settle) {
            fromAt = now
            fromDropped = s.dropped
            return false
        }
        val span = now - fromAt
        if (span < wide) return false
        val fps = s.video!!.rate.let { if (it in 1f..300f) it else 25f } * s.speed
        val lost = (s.dropped - fromDropped).coerceAtLeast(0) / (fps * span / 1000f)
        fromAt = now
        fromDropped = s.dropped
        bad = if (lost > 1 / 12f) bad + 1 else 0
        if (bad < 2) return false
        start(now)
        bad = 0
        return true
    }

    /** Something about the drawing has just changed: its first moments do not count. */
    fun again(now: Long) {
        start(now)
        bad = 0
    }

    private fun start(now: Long) {
        calmAt = now
        fromAt = now
    }

    companion object {
        const val SETTLE = 3_000L
        const val SPAN = 4_000L

        fun kind(s: CoreState): Kind? = s.video?.takeIf { it.codec.isNotEmpty() }?.let {
            // (made for Dolby Vision alone it is decoded without the phone's chip: what it costs says nothing about other films, and the other way round)
            Kind(if (it.dolby > 0) "Dolby Vision ${it.dolby}" else if (it.codec == "Dolby Vision") "HEVC" else it.codec, maxOf(it.width, it.height) / 1000, if (it.fps <= 0) null else it.fps > 40, if (it.dolby > 0) Hdr.PQ else it.hdr)
        }
    }
}

/**
 * The same question for the time the controls are on the screen, asked once a second and answered sooner: their glass is only an
 * extra, so it gives way before anything of the film does. More than one picture in twelve lost, two seconds in a row.
 */
class Glazed {
    private var key = ""
    private var dropped = 0L
    private var at = 0L
    private var calm = 0
    private var bad = 0
    private var wasUp = false

    /** [up]: the controls show. True when their glass has to become plain. */
    fun late(s: CoreState, up: Boolean, now: Long): Boolean {
        val quiet = s.phase == Phase.READY && !s.paused && !s.seeking && !s.waiting && s.video != null && s.speed <= 1f
        val lost = (s.dropped - dropped).coerceAtLeast(0)
        val span = now - at
        dropped = s.dropped
        at = now
        if (!quiet || s.key != key || span !in 500..2_000) {
            key = s.key
            calm = 0
            bad = 0
            return false
        }
        // (the first moments after an opening, a pause or a jump count for nobody, as with the film itself: the controls that show at an opening
        // are gone again by then. Nor does the second in which they come)
        val counts = ++calm > 6 && up && wasUp
        wasUp = up
        if (!counts) {
            bad = 0
            return false
        }
        val fps = s.video!!.rate.let { if (it in 1f..300f) it else 25f } * s.speed
        bad = if (lost > fps * span / 1000 / 12) bad + 1 else 0
        if (bad < 2) return false
        bad = 0
        return true
    }
}

/** Files that weigh alike. What was too heavy once is not tried again with the next one. [fast] is null while nobody knows. */
data class Kind(val codec: String, val size: Int, val fast: Boolean?, val hdr: Hdr) {
    fun like(o: Kind) = codec == o.codec && size == o.size && hdr == o.hdr && (fast == null || o.fast == null || fast == o.fast)
    /** A film of the other kind asks the graphics chip for no more than one of this. */
    fun covers(o: Kind) = o.size <= size && (o.fast != true || fast == true) && (o.hdr == Hdr.NONE || o.hdr == hdr)
}

/** A [Kind] and a number as one word, to be kept until the app is opened again; back: null for what is none. */
fun Kind.word(n: Int) = "$codec|$size|${fast ?: "?"}|${hdr.name}|$n"
fun kindOf(word: String): Pair<Kind, Int>? {
    val p = word.split('|')
    if (p.size != 5) return null
    val hdr = Hdr.entries.firstOrNull { it.name == p[3] } ?: return null
    return Kind(p[0], p[1].toIntOrNull() ?: return null, p[2].toBooleanStrictOrNull(), hdr) to (p[4].toIntOrNull() ?: return null)
}

fun Collection<Kind>.has(k: Kind?) = k != null && any { it.like(k) }
