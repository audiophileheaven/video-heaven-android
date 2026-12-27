// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.droid.Fields
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The headers of our own test clips, as they are in the files. */
class FieldsTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun h264() {
        assertTrue(Fields.of("video/avc", hex("0000000167640028acd94078044fde02d4040405000003000100000300321f162d96")))
        assertFalse(Fields.of("video/avc", hex("000000016764001facd9405005bb016a020202800001f480005dc0078c18cb")))
        assertFalse(Fields.of("video/avc", hex("0000000167f4001f919b280a00b7602d4040405000003e90000bb800f1831960")))
    }

    @Test fun mpeg2() {
        assertTrue(Fields.of("video/mpeg2", hex("000001b32d024023ffffe018000001b5148200010000000001b52b0101010b421200")))
        assertFalse(Fields.of("video/mpeg2", hex("000001b35002d031ffffe018000001b5146a00010000000001b52b01010114021680")))
    }

    @Test fun nonsense() {
        for (s in listOf("", "00", "0000000167", "00000001674d", "000001b5", "000001b514")) for (m in listOf("video/avc", "video/mpeg2", "video/hevc")) assertFalse(Fields.of(m, hex(s)))
        val r = java.util.Random(7)
        repeat(3000) { Fields.of("video/avc", byteArrayOf(0, 0, 1, 0x67) + ByteArray(r.nextInt(60)).also(r::nextBytes)) }
    }
}
