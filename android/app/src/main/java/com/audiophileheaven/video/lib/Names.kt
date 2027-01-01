// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.tn
import com.audiophileheaven.video.core.dec
import com.audiophileheaven.video.core.Lang
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10

/** Names and numbers as the desktop writes them (`app.rs`: display_name, codec_name, track_name, fmt_time, fmt_size). */
object Names {
    val VIDEO = setOf(
        "mkv", "mp4", "m4v", "webm", "mov", "avi", "wmv", "flv", "ts", "m2ts", "mts", "mpg", "mpeg", "vob", "ogv", "3gp",
        "divx", "rmvb", "asf", "y4m", "av1", "hevc", "h264", "mxf", "3g2", "f4v", "mk3d",
    )
    val SUBTITLE = setOf("srt", "ass", "ssa", "vtt")

    fun ext(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    fun isVideo(name: String) = ext(name) in VIDEO
    fun isSubtitle(name: String) = ext(name) in SUBTITLE
    fun stem(name: String) = if (name.lastIndexOf('.') > 0) name.substringBeforeLast('.') else name

    /** The file's name without its extension, a quality tag "(1080p_24fps_…)" and a YouTube id "[AbCdEfGhIjK]". */
    fun display(name: String): String {
        var s = if (isVideo(name)) stem(name) else name
        val open = s.lastIndexOf(" (")
        if (open >= 0 && s.endsWith(")")) {
            val tag = s.substring(open + 2)
            val q = tag.split('p', '_').first()
            if ((q.length in 3..4 && q.all { it in '0'..'9' } && "fps" in tag) || tag.startsWith("audio")) s = s.substring(0, open)
        }
        if (s.endsWith("]")) {
            val b = s.lastIndexOf(" [")
            if (b >= 0) {
                val id = s.substring(b + 2, s.length - 1)
                if (id.length == 11 && id.all { it.isAsciiWord() || it == '-' }) s = s.substring(0, b)
            }
        }
        return s.trimEnd().ifEmpty { name }
    }

    private fun Char.isAsciiWord() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

    /** Natural order: runs of digits by value ("ep 2" before "ep 10"), the rest without regard to case. */
    fun natural(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val x = a[i]
            val y = b[j]
            if (x in '0'..'9' && y in '0'..'9') {
                val si = i
                val sj = j
                while (i < a.length && a[i] in '0'..'9') i++
                while (j < b.length && b[j] in '0'..'9') j++
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val o = na.compareTo(nb)
                if (o != 0) return o
            } else {
                val o = x.lowercaseChar().compareTo(y.lowercaseChar())
                if (o != 0) return o
                i++
                j++
            }
        }
        val rest = (a.length - i).compareTo(b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }

    /** Folders in path order: each level compared by itself, so "A/z" stays with "A" and before "A B". */
    fun naturalPath(a: String, b: String): Int {
        val pa = a.split('/')
        val pb = b.split('/')
        for (k in 0 until minOf(pa.size, pb.size)) {
            val o = natural(pa[k], pb[k])
            if (o != 0) return o
        }
        return pa.size.compareTo(pb.size)
    }

    fun time(ms: Long): String {
        val s = (ms.coerceAtLeast(0)) / 1000
        return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    /** The clock spoken, for screen readers: "4 minutes 36 seconds". */
    fun spoken(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        return listOf(s / 3600 to R.plurals.hours, s / 60 % 60 to R.plurals.minutes, s % 60 to R.plurals.seconds)
            .filter { it.first > 0 }.map { (n, w) -> tn(w, n.toInt()) }.reduceOrNull { a, b -> t(R.string.time_join, a, b) } ?: tn(R.plurals.seconds, 0)
    }

    fun size(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes >= 1_000_000_000 -> t(R.string.size_gb, dec(bytes / 1e9, 1))
        bytes >= 1_000_000 -> t(R.string.size_mb, dec(bytes / 1e6, 0))
        else -> t(R.string.size_kb, dec(maxOf(1.0, bytes / 1e3), 0))
    }

    /** The picture's size as people say it, by its shorter side, wide films by their width: "4K", "1080p". */
    fun quality(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return ""
        val long = maxOf(w, h)
        val short = minOf(w, h)
        return when {
            long >= 7000 -> "8K"
            long >= 3800 || short >= 2100 -> "4K"
            long >= 2500 || short >= 1400 -> "1440p"
            long >= 1900 || short >= 1070 -> "1080p"
            long >= 1260 || short >= 710 -> "720p"
            else -> "${short}p"
        }
    }

    fun fps(f: Float): String = dec(f.toDouble(), 3).trimEnd('0').trimEnd('.', ',')

    fun codec(mimeOrName: String): String = when (val c = mimeOrName.lowercase(Locale.ROOT).substringAfter('/')) {
        "avc", "h264" -> "H.264"
        "hevc", "h265" -> "HEVC"
        "av01", "av1" -> "AV1"
        "x-vnd.on2.vp9", "vp9" -> "VP9"
        "x-vnd.on2.vp8", "vp8" -> "VP8"
        "mp4v-es", "mpeg4" -> "MPEG-4"
        "mpeg2", "mpeg2video" -> "MPEG-2"
        "3gpp" -> if (mimeOrName.startsWith("audio")) "AMR" else "H.263"
        "dolby-vision" -> "Dolby Vision"
        "mp4a-latm", "aac" -> "AAC"
        "opus" -> "Opus"
        "vorbis" -> "Vorbis"
        "flac" -> "FLAC"
        "mpeg", "mp3" -> "MP3"
        "ac3" -> "AC-3"
        "eac3", "eac3-joc" -> "E-AC-3"
        "ac4" -> "AC-4"
        "true-hd", "truehd" -> "TrueHD"
        "vnd.dts", "vnd.dts.hd", "vnd.dts.uhd", "dts" -> "DTS"
        "alac" -> "ALAC"
        "wmav1", "wmav2" -> "WMA"
        "wmapro" -> "WMA Pro"
        "wmalossless" -> "WMA Lossless"
        "wmv1", "wmv2" -> "WMV"
        "wmv3", "vc1" -> "VC-1"
        "flv1" -> "Flash Video"
        "h263" -> "H.263"
        "prores" -> "ProRes"
        "theora" -> "Theora"
        "raw" -> "PCM"
        "amr-wb", "amr-nb", "amr" -> "AMR"
        "ass", "ssa", "s_text/ass", "x-ssa" -> "ASS"
        "subrip", "srt", "x-subrip", "utf8" -> "SRT"
        "webvtt", "vtt" -> "WebVTT"
        "3gpp-tt", "mov_text", "x-quicktime-tx3g" -> "Text"
        "pgs", "hdmv_pgs_subtitle" -> "PGS"
        "vobsub", "dvd_subtitle" -> "DVD"
        else -> if (c.startsWith("pcm")) "PCM" else c.uppercase(Locale.ROOT)
    }

    /** The language of a track in the language the app speaks: "Japanisch". */
    fun languageShown(a: com.audiophileheaven.video.core.Track): String = if (a.code.isEmpty()) a.lang else language(a.code, Lang.locale)

    /** A language code in English: "eng" is "English"; an unknown code stays as it is; none is "". */
    fun language(code: String?, shown: Locale = Locale.ENGLISH): String {
        val c = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (c.isEmpty() || c == "und" || c == "mul" || c == "zxx") return ""
        val name = Locale.forLanguageTag(OLD[c] ?: c).getDisplayLanguage(shown)
        return if (name.isEmpty()) sentence(c) else sentence(name)
    }

    /** The three-letter codes Java does not know by itself (the bibliographic ones). */
    private val OLD = mapOf(
        "ger" to "de", "fre" to "fr", "chi" to "zh", "dut" to "nl", "cze" to "cs", "gre" to "el", "rum" to "ro", "ice" to "is",
        "per" to "fa", "slo" to "sk", "wel" to "cy", "baq" to "eu", "arm" to "hy", "geo" to "ka", "mac" to "mk", "may" to "ms",
        "alb" to "sq", "bur" to "my", "tib" to "bo", "jpn" to "ja", "eng" to "en", "jp" to "ja",
    )

    fun sentence(s: String) = s.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }

    fun db(gain: Double): String {
        if (gain <= 0.0) return "−∞ dB"
        val d = 20 * log10(gain)
        return if (abs(d) < 0.05) "0.0 dB" else String.format(Locale.ROOT, "%+.1f dB", d).replace('-', '−')
    }
}

/** Sound and subtitle delay in words (the desktop's `delay.rs`). */
object Delay {
    const val STEP = 50
    const val SOUND_MAX = 2_000
    const val SUBS_MAX = 60_000

    /** "+150 ms", "−1.25 s", "0 ms" */
    fun short(ms: Int): String {
        val sign = if (ms > 0) "+" else if (ms < 0) "−" else ""
        val a = abs(ms)
        return if (a >= 1000) sign + dec(a / 1000.0, 2).trimEnd('0').trimEnd('.', ',').let { t(R.string.seconds_short, it) } else "$sign$a ms"
    }

    /** The same without its sign: "150 ms". */
    fun size(ms: Int) = short(abs(ms)).trimStart('+')

    fun step(from: Int, by: Int, max: Int) = (Math.round((from + by) / 5f) * 5).coerceIn(-max, max)
}
