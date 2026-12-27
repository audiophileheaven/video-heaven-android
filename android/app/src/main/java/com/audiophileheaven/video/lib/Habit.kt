// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import com.audiophileheaven.video.core.Track

/**
 * A track chosen by hand in one file, put so that the next file of the same folder can be asked for the same: its language, its
 * title, which one of that language it was, and its place among [of] tracks (all there is to go by where nothing has a name).
 */
data class Habit(val lang: String, val title: String, val nth: Int, val at: Int, val of: Int) {
    fun pick(all: List<Track>): Track? {
        val same = all.filter { it.lang == lang && (lang.isNotEmpty() || it.title.isNotEmpty()) }
        val t = same.filter { title.isNotEmpty() && it.title == title }.firstOrNull()
            ?: same.takeIf { lang.isNotEmpty() }?.let { s -> s.getOrNull(nth) ?: s.firstOrNull() }
            ?: all.takeIf { lang.isEmpty() && title.isEmpty() && it.size == of }?.getOrNull(at)
        return t?.takeIf { it.playable }
    }

    fun write() = listOf(lang, title.replace(SPLIT, ' '), nth, at, of).joinToString("$SPLIT")

    companion object {
        /** Subtitles: none wanted, or the file beside the video. */
        const val OFF = "off"
        const val BESIDE = "beside"
        private const val SPLIT = '\u001F'

        fun of(t: Track, all: List<Track>) = Habit(t.lang, t.title, all.filter { it.lang == t.lang }.indexOfFirst { it.id == t.id }.coerceAtLeast(0), all.indexOfFirst { it.id == t.id }, all.size)

        fun read(s: String): Habit? {
            val p = s.split(SPLIT)
            return if (p.size != 5) null else Habit(p[0], p[1], p[2].toIntOrNull() ?: return null, p[3].toIntOrNull() ?: return null, p[4].toIntOrNull() ?: return null)
        }
    }
}
