// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.comb

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import java.util.Locale

/**
 * What the frames of a video are made of. Television: every frame holds two moments, one in its even lines, one in its odd ones, and what moves has comb
 * lines. Film: whole pictures whose halves sit in the wrong frames. The rule that tells them apart is the desktop player's (`native/comb/engine`).
 */
enum class Weave { WHOLE, TELEVISION, FILM }

/** From [from] seconds on. [top]: the upper lines are the earlier moment. [beat]: a film's 24 pictures were spread over 30 frames. */
data class Part(val from: Double, val weave: Weave, val top: Boolean = true, val beat: Boolean = false)

/** What the pictures of a file say. [marked]: what the file says of itself (which lines come first), null when it says nothing. */
data class Found(val parts: List<Part>, val fps: Double, val format: String, val marked: Boolean? = null) {
    /** As the reader says it, and as it is kept. */
    fun write(): String = "%.6f|%s|%d|0|".format(Locale.ROOT, fps, format, if (marked == null) -1 else if (marked) 1 else 0) +
        parts.joinToString(";") { "%.3f %d %d %d".format(Locale.ROOT, it.from, it.weave.ordinal, if (it.top) 1 else 0, if (it.beat) 1 else 0) }

    companion object {
        fun read(words: String): Found? = runCatching {
            val p = words.split('|')
            Found(
                p[4].split(';').filter { it.isNotEmpty() }.map { s -> s.split(' ').let { Part(it[0].toDouble(), Weave.entries[it[1].toInt()], it[2] == "1", it[3] == "1") } },
                p[0].toDouble(), p[1], when (p[2]) { "1" -> true; "0" -> false; else -> null },
            ).takeIf { it.parts.isNotEmpty() }
        }.getOrNull()
    }
}

/**
 * What is done to a file's pictures while it plays. [light]: the phone does not manage all of it, so each frame becomes one picture and not two.
 * [quiet]: the file says that it is interlaced, and it is known better: mpv must not act on that word.
 */
data class Plan(val parts: List<Part>, val fps: Double = 0.0, val format: String = "", val light: Boolean = false, val quiet: Boolean = false) {
    /** Something is done somewhere in this file. */
    val works get() = parts.any { it.weave != Weave.WHOLE }

    fun at(seconds: Double): Part = parts.lastOrNull { it.from <= seconds } ?: parts.firstOrNull() ?: WHOLE

    /** Pictures shown for each frame of the file. */
    fun pictures(p: Part): Float = when {
        p.weave == Weave.TELEVISION && !light -> 2f
        p.weave == Weave.FILM && p.beat && !light -> 0.8f
        else -> 1f
    }

    /** What is done to that part, in a few words. */
    fun words(p: Part): Said? {
        val f = Math.round(fps)
        return when (p.weave) {
            Weave.WHOLE -> null
            Weave.TELEVISION -> if (light) Said(R.string.note_television_once) else if (f > 0) Said(R.string.comb_does_television, f, f * 2) else Said(R.string.note_television)
            Weave.FILM -> if (light) Said(R.string.note_film_once) else if (!p.beat) Said(R.string.comb_does_film_halves) else if (f > 0) Said(R.string.comb_does_film, f, Math.round(fps * 0.8)) else Said(R.string.note_film)
        }
    }

    companion object {
        val WHOLE = Part(0.0, Weave.WHOLE)
    }
}
