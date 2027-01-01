// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.droid

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said

/**
 * Is a film made of fields, as television recordings are? Android's decoders hand such pictures over with their comb lines and
 * say nothing about it; the stream's own first header does (H.264's sequence parameters, MPEG-2's sequence extension).
 */
object Fields {
    /** Said of a picture whose lines the drawing takes out. */
    val SOFTENED = Said(R.string.note_softened)

    fun of(mime: String, header: ByteArray): Boolean = runCatching {
        when (mime) {
            "video/avc" -> avc(header)
            "video/mpeg2" -> mpeg2(header)
            else -> false
        }
    }.getOrDefault(false)

    /** After every start code (00 00 01): where the unit begins. */
    private fun units(b: ByteArray) = (0..b.size - 4).filter { b[it].toInt() == 0 && b[it + 1].toInt() == 0 && b[it + 2].toInt() == 1 }.map { it + 3 }

    private fun mpeg2(b: ByteArray): Boolean {
        val at = units(b).firstOrNull { (b[it].toInt() and 0xff) == 0xb5 && it + 2 < b.size && (b[it + 1].toInt() shr 4 and 15) == 1 } ?: return false
        // (four bits of name, eight of profile and level, then: progressive)
        return b[at + 2].toInt() and 0x08 == 0
    }

    private fun avc(b: ByteArray): Boolean {
        val at = units(b).firstOrNull { (b[it].toInt() and 0x1f) == 7 } ?: return false
        val r = Bits(b, at + 1)
        val profile = r.bits(8)
        r.bits(16)
        r.ue()
        if (profile in HIGH) {
            val chroma = r.ue()
            if (chroma == 3) r.bits(1)
            r.ue()
            r.ue()
            r.bits(1)
            if (r.bits(1) == 1) for (i in 0 until if (chroma == 3) 12 else 8) if (r.bits(1) == 1) {
                var last = 8
                var next = 8
                for (k in 0 until if (i < 6) 16 else 64) {
                    if (next != 0) next = (last + r.se() + 256) % 256
                    if (next != 0) last = next
                }
            }
        }
        r.ue()
        when (r.ue()) {
            0 -> r.ue()
            1 -> {
                r.bits(1)
                r.se()
                r.se()
                repeat(r.ue().coerceAtMost(255)) { r.se() }
            }
        }
        r.ue()
        r.bits(1)
        r.ue()
        r.ue()
        return r.bits(1) == 0
    }

    private val HIGH = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /** Bits from the most significant one on; the bytes that keep start codes out (00 00 03) are passed over. */
    private class Bits(private val b: ByteArray, private var at: Int) {
        private var bit = 0
        private var zeros = 0

        private fun one(): Int {
            if (bit == 0 && zeros >= 2 && b[at].toInt() == 3) {
                at++
                zeros = 0
            }
            val v = b[at].toInt() shr (7 - bit) and 1
            if (++bit == 8) {
                zeros = if (b[at].toInt() == 0) zeros + 1 else 0
                bit = 0
                at++
            }
            return v
        }

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = v shl 1 or one() }
            return v
        }

        fun ue(): Int {
            var n = 0
            while (one() == 0) require(++n <= 31)
            return (1 shl n) - 1 + bits(n)
        }

        fun se(): Int = ue().let { if (it % 2 == 1) (it + 1) / 2 else -it / 2 }
    }
}
