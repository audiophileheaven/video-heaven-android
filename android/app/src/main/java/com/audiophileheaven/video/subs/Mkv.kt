// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.subs

import com.audiophileheaven.video.core.Chapter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Inflater

/**
 * What Android's extractor leaves out of a Matroska or WebM file: track names, chapters and the text subtitles inside it.
 * Written from the published format (RFC 9559, RFC 8794). Reads headers and jumps over pictures and sound, so a big file
 * costs little; never trusts a size it reads.
 */
class Mkv private constructor(private val ch: FileChannel) {
    class Entry(
        val number: Long, val type: Int, val codec: String, val lang: String, val name: String, val default: Boolean, val forced: Boolean,
        val private_: ByteArray, internal val zlib: Boolean, internal val prefix: ByteArray, internal val readable: Boolean,
    ) {
        val isText get() = readable && (codec == "S_TEXT/UTF8" || codec == "S_TEXT/ASCII" || codec == "S_TEXT/WEBVTT" || codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA" || codec == "S_ASS" || codec == "S_SSA")
    }

    var title = ""
        private set
    val tracks = ArrayList<Entry>()
    val chapters = ArrayList<Chapter>()
    private var scale = 1_000_000L
    private var firstCluster = -1L
    /** Where the file's own index of times is (-1: none), and where its places count from. */
    private var index = -1L
    private var base = 0L
    private val size = ch.size()

    // ---- reading ----

    private val buf: ByteBuffer = ByteBuffer.allocate(16 * 1024).apply { limit(0) }
    private var at = 0L
    private var jumped = false

    private fun seek(p: Long) {
        val start = at - buf.position()
        if (p in start..(start + buf.limit())) buf.position((p - start).toInt())
        else {
            buf.position(0).limit(0)
            jumped = true
        }
        at = p
    }

    private fun byte(): Int {
        if (!buf.hasRemaining()) {
            // (one page after a jump: between two subtitles there are thousands of pictures to step over)
            buf.clear().limit(if (jumped) 4096 else buf.capacity())
            jumped = false
            val n = ch.read(buf, at)
            buf.flip()
            if (n <= 0) {
                buf.limit(0)
                return -1
            }
        }
        at++
        return buf.get().toInt() and 0xFF
    }

    private fun bytes(n: Long, max: Int): ByteArray {
        if (n < 0 || n > max || at + n > size) throw Broken("a piece of $n bytes")
        val out = ByteArray(n.toInt())
        for (i in out.indices) out[i] = byte().toByte()
        return out
    }

    private class Broken(m: String) : Exception(m)

    /** An element's id, its marker bits kept. */
    private fun id(): Long {
        val b = byte()
        if (b <= 0) return -1
        val n = Integer.numberOfLeadingZeros(b) - 24
        if (n > 3) return -1
        var v = b.toLong()
        repeat(n) { v = v shl 8 or byte().toLong().coerceAtLeast(0) }
        return v
    }

    /** A size or a track number; -1 for "unknown". */
    private fun vint(): Long {
        val b = byte()
        if (b <= 0) return -2
        val n = Integer.numberOfLeadingZeros(b) - 24
        var v = b.toLong() and (0xFF shr (n + 1)).toLong()
        var ones = v == (0xFF shr (n + 1)).toLong()
        repeat(n) {
            val c = byte()
            if (c != 0xFF) ones = false
            v = v shl 8 or c.toLong().coerceAtLeast(0)
        }
        return if (ones) -1 else v
    }

    private fun num(n: Long): Long = bytes(n, 8).fold(0L) { a, b -> a shl 8 or (b.toLong() and 0xFF) }
    private fun str(n: Long) = String(bytes(n, 1 shl 20), Charsets.UTF_8).trimEnd('\u0000')

    /** Where the element [children] is at began. */
    private var began = 0L

    /** Goes through the children of an element ending at [end]; each is left at its own end whatever [f] read. */
    private inline fun children(end: Long, f: (id: Long, n: Long, end: Long) -> Boolean) {
        while (at < end) {
            began = at
            val i = id()
            if (i < 0) return
            val n = vint()
            if (n == -2L) return
            val e = if (n < 0) end else at + n
            if (e > end && e > size) return
            if (!f(i, n, e)) return
            if (n < 0) return
            seek(e)
        }
    }

    // ---- the headers ----

    private fun head(): Boolean {
        if (id() != 0x1A45DFA3L) return false
        val n = vint()
        if (n < 0) return false
        seek(at + n)
        if (id() != 0x18538067L) return false
        val sn = vint()
        val start = at
        base = start
        val end = if (sn < 0) size else minOf(size, start + sn)
        val seen = HashSet<Long>()
        val later = ArrayList<Long>()
        fun top(i: Long, e: Long): Boolean {
            when (i) {
                SEEKHEAD -> children(e) { k, _, ke ->
                    if (k == 0x4DBBL) {
                        var what = 0L
                        var where = -1L
                        children(ke) { c, cn, _ ->
                            if (c == 0x53ABL) what = num(cn) else if (c == 0x53ACL) where = num(cn)
                            true
                        }
                        if (what == CUES && where >= 0) index = start + where
                        if ((what == TRACKS || what == CHAPTERS || what == INFO) && where >= 0) later.add(start + where)
                    }
                    true
                }
                INFO -> if (seen.add(i)) children(e) { c, cn, _ ->
                    if (c == 0x2AD7B1L) scale = num(cn).coerceAtLeast(1) else if (c == 0x7BA9L) title = str(cn)
                    true
                }
                TRACKS -> if (seen.add(i)) children(e) { c, _, ce ->
                    if (c == 0xAEL) track(ce)
                    true
                }
                CHAPTERS -> if (seen.add(i)) chapters(e)
                CLUSTER -> return false
            }
            return true
        }
        children(end) { i, _, e ->
            if (i == CLUSTER) {
                firstCluster = began
                false
            } else top(i, e)
        }
        // what the index names behind the clusters (chapters often sit at the end)
        for (p in later) {
            if (p !in 0 until size) continue
            seek(p)
            val i = id()
            val n2 = vint()
            if (n2 > 0 && i !in seen) top(i, at + n2)
        }
        return true
    }

    private fun track(end: Long) {
        var number = 0L
        var type = 0
        var codec = ""
        var lang: String? = null
        var bcp: String? = null
        var name = ""
        var default = true
        var forced = false
        var priv = ByteArray(0)
        var zlib = false
        var prefix = ByteArray(0)
        var readable = true
        children(end) { c, n, e ->
            when (c) {
                0xD7L -> number = num(n)
                0x83L -> type = num(n).toInt()
                0x86L -> codec = str(n)
                0x22B59CL -> lang = str(n)
                0x22B59DL -> bcp = str(n)
                0x536EL -> name = str(n)
                0x88L -> default = num(n) != 0L
                0x55AAL -> forced = num(n) != 0L
                0x63A2L -> if (n < 1 shl 20) priv = bytes(n, 1 shl 20)
                0x6D80L -> children(e) { k, _, ke ->
                    if (k == 0x6240L) children(ke) { q, _, qe ->
                        if (q == 0x5034L) {
                            var algo = 0L
                            children(qe) { z, zn, _ ->
                                if (z == 0x4254L) algo = num(zn) else if (z == 0x4255L) prefix = bytes(zn, 4096)
                                true
                            }
                            if (algo == 0L) zlib = true else if (algo != 3L) readable = false
                        } else if (q == 0x5035L) readable = false
                        true
                    }
                    true
                }
            }
            true
        }
        tracks.add(Entry(number, type, codec, bcp ?: lang ?: "", name, default, forced, priv, zlib, prefix, readable))
    }

    private fun chapters(end: Long) {
        var done = false
        children(end) { c, _, ce ->
            if (c == 0x45B9L && !done) {
                done = true
                children(ce) { a, _, ae ->
                    if (a == 0xB6L) {
                        var t = 0L
                        var text = ""
                        var hidden = false
                        children(ae) { k, kn, ke ->
                            when (k) {
                                0x91L -> t = num(kn)
                                0x98L -> hidden = num(kn) != 0L
                                0x80L -> if (text.isEmpty()) children(ke) { q, qn, _ -> if (q == 0x85L) text = str(qn); true }
                            }
                            true
                        }
                        if (!hidden) chapters.add(Chapter(t / 1_000_000, text))
                    }
                    true
                }
            }
            true
        }
        chapters.sortBy { it.startMs }
    }

    // ---- the subtitles ----

    /** The cluster that holds [ms], by the file's index; -1 when it has none. */
    private fun clusterAt(ms: Long): Long {
        if (index !in 1 until size) return -1
        seek(index)
        if (id() != CUES) return -1
        val n = vint()
        if (n < 0) return -1
        var best = -1L
        children(at + n) { c, _, ce ->
            var past = false
            if (c == 0xBBL) {
                var time = 0L
                children(ce) { k, kn, ke ->
                    if (k == 0xB3L) time = num(kn) * scale / 1_000_000
                    else if (k == 0xB7L) {
                        if (time > ms) past = true
                        else children(ke) { q, qn, _ ->
                            if (q == 0xF1L) best = base + num(qn)
                            true
                        }
                    }
                    true
                }
            }
            !past
        }
        if (best !in firstCluster until size) return -1
        seek(best)
        return if (id() == CLUSTER) best else -1
    }

    /**
     * Every text line of one track until [go] says stop: first from shortly before [nearMs] on, so a film taken up again late
     * has its subtitles at once, then what lies before that.
     */
    fun read(entry: Entry, nearMs: Long, go: () -> Boolean, onCue: (Cue) -> Unit) {
        if (firstCluster < 0) return
        val near = if (nearMs > 60_000) runCatching { clusterAt(nearMs - 20_000) }.getOrDefault(-1L) else -1L
        if (near > firstCluster) {
            scan(entry, near, size, 0, go, onCue)
            scan(entry, firstCluster, near, -1_000_000, go, onCue)
        } else scan(entry, firstCluster, size, 0, go, onCue)
    }

    private fun scan(entry: Entry, first: Long, last: Long, count: Int, go: () -> Boolean, onCue: (Cue) -> Unit) {
        val ass = if (entry.codec.endsWith("ASS") || entry.codec.endsWith("SSA")) Ass(String(entry.private_, Charsets.UTF_8)) else null
        var order = count
        // a line without a length stays until the next one, at most 5 s
        var open: Triple<Long, ByteArray, Int>? = null
        fun put(start: Long, end: Long, data: ByteArray, n: Int) {
            val text = String(data, Charsets.UTF_8).trimEnd('\u0000')
            val cue = when {
                ass != null -> ass.block(start, end, text)
                else -> SubText.plain(start, end, text.replace("\r", "").trim(), order = n)
            }
            cue?.let(onCue)
        }
        fun block(end: Long, cluster: Long, length: Long?) {
            val tn = vint()
            if (tn != entry.number) return
            val rel = (byte() shl 8 or byte()).toShort()
            val flags = byte()
            if (flags and 0x06 != 0) return
            val raw = bytes(end - at, 1 shl 20)
            val start = (cluster + rel) * scale / 1_000_000
            val data = if (entry.zlib) inflate(raw) else entry.prefix + raw
            open?.let { put(it.first, minOf(start, it.first + 5000), it.second, it.third) }
            open = null
            val n = order++
            if (length == null) open = Triple(start, data, n) else put(start, start + length * scale / 1_000_000, data, n)
        }
        seek(first)
        while (at < last && go()) {
            val i = id()
            if (i < 0) break
            val n = vint()
            if (n == -2L) break
            if (i != CLUSTER) {
                if (n < 0) break
                seek(at + n)
                continue
            }
            val end = if (n < 0) size else at + n
            var time = 0L
            while (at < end && go()) {
                val from = at
                val c = id()
                if (c < 0) return
                if (n < 0 && (c == CLUSTER || c == CUES || c == TAGS || c == CHAPTERS || c == ATTACH || c == SEEKHEAD)) {
                    seek(from)
                    break
                }
                val cn = vint()
                if (cn < 0) return
                val e = at + cn
                when (c) {
                    0xE7L -> time = num(cn)
                    0xA3L -> block(e, time, null)
                    0xA0L -> {
                        var where = -1L
                        var whereEnd = 0L
                        var length: Long? = null
                        children(e) { k, kn, ke ->
                            if (k == 0xA1L) {
                                where = at
                                whereEnd = ke
                            } else if (k == 0x9BL) length = num(kn)
                            true
                        }
                        if (where >= 0) {
                            seek(where)
                            block(whereEnd, time, length)
                        }
                    }
                }
                seek(e)
            }
        }
        open?.let { put(it.first, it.first + 5000, it.second, it.third) }
    }

    private fun inflate(raw: ByteArray): ByteArray {
        val z = Inflater()
        z.setInput(raw)
        val out = ByteArrayOutputStream(raw.size * 3)
        val b = ByteArray(8192)
        try {
            while (!z.finished() && out.size() < 1 shl 20) {
                val n = z.inflate(b)
                if (n == 0) break
                out.write(b, 0, n)
            }
        } finally {
            z.end()
        }
        return out.toByteArray()
    }

    companion object {
        private const val SEEKHEAD = 0x114D9B74L
        private const val INFO = 0x1549A966L
        private const val TRACKS = 0x1654AE6BL
        private const val CHAPTERS = 0x1043A770L
        private const val CLUSTER = 0x1F43B675L
        private const val CUES = 0x1C53BB6BL
        private const val TAGS = 0x1254C367L
        private const val ATTACH = 0x1941A469L

        /** Null when the file is no Matroska, or is broken before its first cluster. */
        fun open(ch: FileChannel): Mkv? = runCatching { Mkv(ch).takeIf { it.head() } }.getOrNull()
    }
}

/** Chapters of an MP4 (Nero's `chpl`, which yt-dlp and FFmpeg write beside Apple's own) and its tracks' names. */
object Mp4 {
    class Info(val chapters: List<Chapter>, val title: String, /** Sound tracks in the file, readable or not. */ val sounds: Int)

    fun read(ch: FileChannel): Info? = runCatching {
        val size = ch.size()
        fun get(p: Long, n: Int): ByteBuffer {
            val b = ByteBuffer.allocate(n)
            while (b.hasRemaining()) if (ch.read(b, p + b.position()) <= 0) break
            b.flip()
            return b
        }
        val chapters = ArrayList<Chapter>()
        var title = ""
        fun boxes(from: Long, to: Long, f: (type: String, start: Long, end: Long) -> Unit) {
            var p = from
            var guard = 0
            while (p + 8 <= to && guard++ < 10_000) {
                val h = get(p, 16)
                if (h.limit() < 8) return
                var n = h.getInt(0).toLong() and 0xFFFFFFFFL
                val type = String(h.array(), 4, 4, Charsets.ISO_8859_1)
                var head = 8
                if (n == 1L && h.limit() >= 16) {
                    n = h.getLong(8)
                    head = 16
                }
                if (n == 0L) n = to - p
                if (n < head || p + n > to) return
                f(type, p + head, p + n)
                p += n
            }
        }
        var is4 = false
        var sounds = 0
        boxes(0, size) { t, s, e ->
            if (t == "ftyp" || t == "moov") is4 = true
            if (t == "moov") boxes(s, e) { t2, s2, e2 ->
                if (t2 == "trak") boxes(s2, e2) { t3, s3, e3 ->
                    if (t3 == "mdia") boxes(s3, e3) { t4, s4, e4 -> if (t4 == "hdlr" && e4 - s4 >= 12 && String(get(s4 + 8, 4).array(), Charsets.ISO_8859_1) == "soun") sounds++ }
                }
                if (t2 == "udta") boxes(s2, e2) { t3, s3, e3 ->
                    if (t3 == "chpl" && e3 - s3 in 9..(1 shl 20)) {
                        val b = get(s3, (e3 - s3).toInt())
                        val version = b.get(0).toInt()
                        b.position(if (version == 1) 8 else 4)
                        val count = if (version == 1) b.get().toInt() and 0xFF else b.get().toInt() and 0xFF
                        repeat(count) {
                            if (b.remaining() < 9) return@repeat
                            val t100 = b.long
                            val l = b.get().toInt() and 0xFF
                            if (b.remaining() < l) return@repeat
                            val name = ByteArray(l)
                            b.get(name)
                            chapters.add(Chapter(t100 / 10_000, String(name, Charsets.UTF_8)))
                        }
                    }
                    if (t3 == "meta") boxes(s3 + 4, e3) { t4, s4, e4 ->
                        if (t4 == "ilst") boxes(s4, e4) { t5, s5, e5 ->
                            if (t5 == "\u00A9nam" && e5 - s5 in 17..4096) title = String(get(s5 + 16, (e5 - s5 - 16).toInt()).array(), Charsets.UTF_8)
                        }
                    }
                }
            }
        }
        if (is4) Info(chapters, title, sounds) else null
    }.getOrNull()
}
