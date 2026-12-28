// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.droid

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/** Which decoder to try first, and which next when it fails. */
object Decoders {
    data class Choice(val name: String, val mime: String, val hardware: Boolean)

    enum class Prefer { AUTO, HARDWARE, SOFTWARE }

    @Volatile var prefer = Prefer.AUTO

    /** Debug builds: decoders whose name starts with this are treated as broken, to test the hand-over. */
    @Volatile var breakPrefix = ""

    private val bad = HashMap<String, Int>()

    /** A decoder that failed twice in a row without showing anything goes last until the app starts again. */
    @Synchronized fun failed(name: String) {
        bad[name] = (bad[name] ?: 0) + 1
    }

    @Synchronized fun worked(name: String) {
        bad.remove(name)
    }

    @Synchronized private fun tired(name: String) = (bad[name] ?: 0) >= 2

    private val all: List<MediaCodecInfo> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && !it.name.endsWith(".secure") && !it.isAlias }
    }

    fun list(format: MediaFormat): List<Choice> {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return emptyList()
        val own = forMime(format, mime)
        // Dolby Vision without its own decoder: the HEVC picture under it (right colours for profiles 7 and 8)
        if (mime == "video/dolby-vision") {
            val under = MediaFormat(format).apply {
                setString(MediaFormat.KEY_MIME, "video/hevc")
                removeKey(MediaFormat.KEY_PROFILE)
                removeKey(MediaFormat.KEY_LEVEL)
            }
            return own + forMime(under, "video/hevc")
        }
        return own
    }

    private fun forMime(format: MediaFormat, mime: String): List<Choice> = all
        .filter { info -> info.supportedTypes.any { it.equals(mime, true) } }
        .map { info ->
            val fits = runCatching { info.getCapabilitiesForType(mime).isFormatSupported(format) }.getOrDefault(true)
            val hw = info.isHardwareAccelerated && !info.isSoftwareOnly
            val first = when (prefer) {
                Prefer.AUTO, Prefer.HARDWARE -> hw
                Prefer.SOFTWARE -> !hw
            }
            Choice(info.name, mime, hw) to (if (tired(info.name)) 4 else 0) + (if (fits) 0 else 2) + (if (first) 0 else 1)
        }
        .sortedBy { it.second }
        .map { it.first }

    /** The phone has a decoder of its own for Dolby Vision's profile 5. */
    val dolby: Boolean by lazy { profiles("video/dolby-vision").any { (_, p) -> MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn in p } }

    private fun profiles(mime: String): List<Pair<MediaCodecInfo, Set<Int>>> = all.filter { i -> i.supportedTypes.any { it.equals(mime, true) } }
        .map { i -> i to runCatching { i.getCapabilitiesForType(mime).profileLevels.map { it.profile }.toSet() }.getOrDefault(emptySet()) }

    /** For the page with the numbers: what this phone has for such films. */
    fun words(): String {
        fun name(i: MediaCodecInfo) = i.name + if (i.isHardwareAccelerated && !i.isSoftwareOnly) " (the phone's chip)" else " (software)"
        // (Android counts the profiles in bits: the sixth is profile 5)
        val dv = profiles("video/dolby-vision").map { (i, p) -> name(i) + ", profiles " + p.filter { it > 0 }.map { Integer.numberOfTrailingZeros(it) }.sorted().joinToString(" ") }
        val ten = profiles("video/hevc").filter { (_, p) -> p.any { it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 || it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 || it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus } }.map { (i, _) -> name(i) }
        return "Dolby Vision decoder: ${dv.joinToString("; ").ifEmpty { "none" }}\nTen-bit HEVC decoder: ${ten.joinToString("; ").ifEmpty { "none" }}"
    }

    fun canPlay(format: MediaFormat): Boolean = list(format).isNotEmpty()
}
