// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.subs

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.math.abs

/** A piece of a line with one look. */
data class Run(val text: String, val italic: Boolean = false, val bold: Boolean = false)

/**
 * One subtitle on screen for a while. Plain-text subtitles (SRT, VTT) take the player's own look and place; ASS lines carry
 * their own ([own]): place, size and colour as written, as far as plain text can show them without libass.
 */
data class Cue(
    val start: Long,
    val end: Long,
    val runs: List<Run>,
    /** As on a number pad: 2 bottom middle, 8 top middle. */
    val align: Int = 2,
    /** ASS: a fixed place, in parts of the picture. */
    val x: Float? = null,
    val y: Float? = null,
    val own: Own? = null,
    val order: Int = 0,
) {
    data class Own(val size: Float, val color: Int, val layer: Int)

    val text: String get() = runs.joinToString("") { it.text }
}

/** A finished or growing list of cues, looked up by time. */
class CueList {
    private var list = ArrayList<Cue>()
    private var longest = 0L

    @Synchronized fun add(c: Cue) {
        if (c.end <= c.start || list.size >= MOST || c.text.isBlank()) return
        longest = maxOf(longest, c.end - c.start)
        // (files are in order almost always; a late one finds its place)
        var lo = if (list.isEmpty() || list[list.size - 1].start <= c.start) list.size else 0
        var hi = list.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].start <= c.start) lo = mid + 1 else hi = mid
        }
        list.add(lo, c)
    }

    @Synchronized fun addAll(cs: Collection<Cue>) = cs.forEach(::add)

    @Synchronized fun clear() {
        list = ArrayList()
        longest = 0
    }

    val size: Int @Synchronized get() = list.size

    @Synchronized fun at(ms: Long): List<Cue> {
        var lo = 0
        var hi = list.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].start <= ms) lo = mid + 1 else hi = mid
        }
        var out: ArrayList<Cue>? = null
        var i = lo - 1
        while (i >= 0 && list[i].start >= ms - longest) {
            if (list[i].end > ms) (out ?: ArrayList<Cue>().also { out = it }).add(list[i])
            i--
        }
        return out?.apply { reverse() } ?: emptyList()
    }

    companion object {
        /** More lines than any film has; a broken file ends here. */
        const val MOST = 200_000
    }
}

object SubText {
    /** A subtitle file's words: UTF-8 or UTF-16 by its mark, UTF-8 when it reads as such, else [guess]. */
    fun decode(bytes: ByteArray, guess: (ByteArray) -> Charset?): String {
        fun has(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
        return when {
            has(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            has(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            has(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrElse { String(bytes, guess(bytes) ?: Charset.forName("windows-1252")) }
        }
    }

    /** An old file without Unicode: by how much of it is above plain ASCII, then by the phone's language. */
    fun guess(b: ByteArray, language: String): Charset? {
        val letters = b.count { val c = it.toInt() and 0xFF; c >= 0xC0 || c in 0x41..0x5A || c in 0x61..0x7A }
        val high = b.count { (it.toInt() and 0xFF) >= 0xC0 }
        // (Cyrillic words are written almost wholly in the upper half; Latin ones only now and then)
        val name = when {
            language == "ja" -> "Shift_JIS"
            language == "zh" -> "GB18030"
            language == "ko" -> "EUC-KR"
            language == "el" && high * 3 > letters -> "windows-1253"
            high * 2 > letters -> "windows-1251"
            language in setOf("ro", "pl", "cs", "sk", "hu", "sl", "hr", "bs", "sq") -> "windows-1250"
            language == "tr" -> "windows-1254"
            else -> "windows-1252"
        }
        return runCatching { Charset.forName(name) }.getOrNull()
    }

    fun parse(text: String, ext: String): List<Cue> = when (ext.lowercase()) {
        "ass", "ssa" -> Ass(text).events
        "vtt" -> srt(text)
        else -> if (text.contains("[Events]")) Ass(text).events else srt(text)
    }

    private val TIMES = Regex("""(?:(\d+):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})\s*-->\s*(?:(\d+):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})(.*)""")

    /** SRT and WebVTT: any block with a time line. */
    fun srt(text: String): List<Cue> {
        val out = ArrayList<Cue>()
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var i = 0
        while (i < lines.size) {
            val m = if ("-->" in lines[i]) TIMES.find(lines[i].take(300)) else null
            if (m == null) {
                i++
                continue
            }
            if (out.size >= CueList.MOST) break
            fun ms(k: Int) = ((m.groupValues[k].take(4).toLongOrNull() ?: 0) * 3600 + m.groupValues[k + 1].toLong() * 60 + m.groupValues[k + 2].toLong()) * 1000 +
                m.groupValues[k + 3].padEnd(3, '0').toLong()
            i++
            val body = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank() && "-->" !in lines[i]) {
                // a number alone right before the next time line belongs to it
                if (i + 1 < lines.size && "-->" in lines[i + 1] && lines[i].trim().all { it in '0'..'9' }) break
                if (body.length < LONGEST) {
                    if (body.isNotEmpty()) body.append('\n')
                    body.append(lines[i].take(LONGEST).trim())
                }
                i++
            }
            val top = Regex("""\bline:\s*(\d+)%?""").find(m.groupValues[9])?.groupValues?.get(1)?.toIntOrNull()?.let { it < 30 } == true
            out.add(plain(ms(1), ms(5), body.toString(), top, out.size))
        }
        return out
    }

    /** No line anybody can read is longer; what is, comes from a broken file, and would cost seconds to look through and lay out. */
    private const val LONGEST = 4000

    /** The start of [s], without a tag cut in half. */
    fun short(s: String): String {
        if (s.length <= LONGEST) return s
        val t = s.substring(0, LONGEST)
        val open = t.lastIndexOf('{')
        return if (open > t.lastIndexOf('}')) t.substring(0, open) else t
    }

    private val AN = Regex("""\{\\an([1-9])\}""")
    private val TAG = Regex("""<(/?)([a-zA-Z]+)[^>]*>|\{[^}]*\}""")

    /** One plain-text subtitle: <i>, <b>, {\an8}; other tags are dropped. */
    fun plain(start: Long, end: Long, all: String, top: Boolean = false, order: Int = 0): Cue {
        val raw = short(all)
        val align = AN.find(raw)?.groupValues?.get(1)?.toInt() ?: if (top) 8 else 2
        val runs = ArrayList<Run>()
        var italic = false
        var bold = false
        var at = 0
        fun push(s: String) {
            if (s.isNotEmpty()) runs.add(Run(entities(s), italic, bold))
        }
        for (m in TAG.findAll(raw)) {
            push(raw.substring(at, m.range.first))
            at = m.range.last + 1
            val on = m.groupValues[1].isEmpty()
            when (m.groupValues[2].lowercase()) {
                "i", "em" -> italic = on
                "b", "strong" -> bold = on
            }
        }
        push(raw.substring(at))
        return Cue(start, end, runs, align, order = order)
    }

    private fun entities(s: String) = if ('&' !in s) s else
        s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&lrm;", "").replace("&rlm;", "").replace("&amp;", "&")
}

/** ASS and SSA text: styles, times, places and plain words. Drawings and effects are left to libass. */
class Ass(header: String) {
    private class Style(val size: Float, val color: Int, val bold: Boolean, val italic: Boolean, val align: Int)

    private val styles = HashMap<String, Style>()
    private var resX = 384f
    private var resY = 288f
    private var format = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
    val events = ArrayList<Cue>()

    init {
        var section = ""
        var styleFormat = listOf<String>()
        var x = 0f
        var y = 0f
        for (l in header.lineSequence()) {
            val s = l.trim()
            if (s.startsWith("[")) {
                section = s.lowercase()
                continue
            }
            val key = s.substringBefore(':', "").trim().lowercase()
            val value = s.substringAfter(':', "").trim()
            when {
                key == "playresx" -> x = value.toFloatOrNull() ?: 0f
                key == "playresy" -> y = value.toFloatOrNull() ?: 0f
                key == "format" && "styles" in section -> styleFormat = value.split(',').map { it.trim().lowercase() }
                key == "format" && "events" in section -> format = value.split(',').map { it.trim().lowercase() }
                key == "style" -> style(styleFormat, value, ssa = "v4+" !in section)
                key == "dialogue" -> {
                    if (x > 0 || y > 0) size(x, y)
                    val f = value.split(',', limit = format.size)
                    fun f(n: String) = f.getOrNull(format.indexOf(n)).orEmpty()
                    if (f.size == format.size) line(time(f("start")), time(f("end")), f("style"), f("layer").trim().toIntOrNull() ?: 0, f("text"), events.size)?.let(events::add)
                }
            }
        }
        size(x, y)
    }

    private fun size(x: Float, y: Float) {
        // (libass's rule: one missing side follows from the other)
        resX = if (x > 0) x else if (y > 0) (if (y == 1024f) 1280f else y * 4 / 3) else 384f
        resY = if (y > 0) y else if (x > 0) (if (x == 1280f) 1024f else x * 3 / 4) else 288f
    }

    private fun style(format: List<String>, value: String, ssa: Boolean) {
        val f = value.split(',')
        fun f(n: String) = f.getOrNull(format.indexOf(n))?.trim().orEmpty()
        val a = f("alignment").toIntOrNull() ?: 2
        styles[f("name").trimStart('*').lowercase()] = Style(
            f("fontsize").toFloatOrNull() ?: 18f, color(f("primarycolour")) ?: WHITE, (f("bold").toIntOrNull() ?: 0) != 0,
            (f("italic").toIntOrNull() ?: 0) != 0, if (ssa) legacy(a) else a.coerceIn(1, 9),
        )
    }

    /** One line from a Matroska block: "ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text". */
    fun block(start: Long, end: Long, payload: String): Cue? {
        val f = payload.split(',', limit = 9)
        if (f.size < 9) return null
        return line(start, end, f[2], f[1].trim().toIntOrNull() ?: 0, f[8], f[0].trim().toIntOrNull() ?: 0)
    }

    private fun line(start: Long, end: Long, styleName: String, layer: Int, all: String, order: Int): Cue? {
        val text = SubText.short(all)
        val st = styles[styleName.trim().trimStart('*').lowercase()] ?: styles["default"] ?: Style(resY / 16f, WHITE, false, false, 2)
        var italic = st.italic
        var bold = st.bold
        var align = st.align
        var color = st.color
        var size = st.size
        var x: Float? = null
        var y: Float? = null
        var drawing = false
        val runs = ArrayList<Run>()
        var at = 0
        fun push(raw: String) {
            if (raw.isEmpty() || drawing) return
            runs.add(Run(raw.replace("\\N", "\n").replace("\\n", " ").replace("\\h", "\u00A0"), italic, bold))
        }
        for (m in BLOCK.findAll(text)) {
            push(text.substring(at, m.range.first))
            at = m.range.last + 1
            // (\t(…) moves in time: its inside is not the line's look)
            val tags = m.groupValues[1].replace(MOVING, "")
            for (t in TAGS.findAll(tags)) {
                val v = t.groupValues[2]
                when (t.groupValues[1]) {
                    "i" -> italic = v != "0" && (v.isNotEmpty() || st.italic)
                    "b" -> bold = if (v.isEmpty()) st.bold else (v.toIntOrNull() ?: 0).let { it == 1 || it >= 600 }
                    "an" -> v.toIntOrNull()?.takeIf { it in 1..9 }?.let { align = it }
                    "a" -> v.toIntOrNull()?.let { align = legacy(it) }
                    "p" -> drawing = (v.toIntOrNull() ?: 0) > 0
                    "fs" -> v.toFloatOrNull()?.takeIf { it > 0 }?.let { if (runs.isEmpty()) size = it }
                    "c", "1c" -> if (runs.isEmpty()) color(v)?.let { color = it }
                    "r" -> { italic = st.italic; bold = st.bold }
                }
            }
            PLACE.find(tags)?.let {
                x = it.groupValues[1].toFloatOrNull()?.div(resX)?.takeIf { p -> abs(p) < 10f }
                y = it.groupValues[2].toFloatOrNull()?.div(resY)?.takeIf { p -> abs(p) < 10f }
            }
        }
        push(text.substring(at))
        if (runs.all { it.text.isBlank() }) return null
        // (never higher than the picture; a size that is no number becomes the usual one)
        val high = (size / resY).let { if (it > 0f) it.coerceAtMost(1f) else 1f / 16 }
        return Cue(start, end, runs, align, x, y, Cue.Own(high, color, layer), order)
    }

    companion object {
        const val WHITE = -1
        private val BLOCK = Regex("""\{([^}]*)\}""")
        private val MOVING = Regex("""\\t\([^)]*\)?""")
        private val TAGS = Regex("""\\(an|a|i|b|p|fs|1c|c|r)(-?[0-9.]*(?:&?H?[0-9A-Fa-f]*&?)?)(?=\\|$|[^a-zA-Z0-9.&])""")
        private val PLACE = Regex("""\\(?:pos|move)\(\s*(-?[\d.]+)\s*,\s*(-?[\d.]+)""")

        /** SSA's old numbers: 1-3 bottom, 5-7 top, 9-11 middle. */
        fun legacy(a: Int): Int = when (a and 3) { 1 -> 1; 3 -> 3; else -> 2 } + when { a and 4 != 0 -> 6; a and 8 != 0 -> 3; else -> 0 }

        /** "&H00BBGGRR", "&HBBGGRR&" or a plain number: Android's ARGB (the alpha byte is 0 for solid). */
        fun color(s: String): Int? {
            val t = s.trim().trimEnd('&')
            val v = (if (t.contains('H', true)) t.substringAfterLast('H').substringAfterLast('h').toLongOrNull(16) else t.toLongOrNull()) ?: return null
            val a = 255 - (v shr 24 and 0xFF).toInt()
            return (a shl 24) or ((v and 0xFF).toInt() shl 16) or (v shr 8 and 0xFF).toInt().shl(8) or (v shr 16 and 0xFF).toInt()
        }

        /** "0:00:12.34" */
        fun time(s: String): Long {
            val p = s.trim().split(':')
            if (p.size != 3) return 0
            return (((p[0].toLongOrNull() ?: 0) * 3600 + (p[1].toLongOrNull() ?: 0) * 60) * 1000 + (p[2].toDoubleOrNull() ?: 0.0) * 1000).toLong()
        }
    }
}
