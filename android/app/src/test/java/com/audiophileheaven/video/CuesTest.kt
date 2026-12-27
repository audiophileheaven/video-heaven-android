// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.subs.Ass
import com.audiophileheaven.video.subs.CueList
import com.audiophileheaven.video.subs.SubText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Subtitle files as they come, and as they must never hurt the app. */
class CuesTest {
    private fun ass(line: String, x: String = "1920", y: String = "1080") =
        Ass("[Script Info]\nPlayResX: $x\nPlayResY: $y\n[V4+ Styles]\nFormat: Name, Fontsize, PrimaryColour, Bold, Italic, Alignment\nStyle: Default,60,&H00FFFFFF,0,0,2\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,$line").events

    @Test fun srt() {
        val c = SubText.srt("1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>One</i>\r\ntwo\r\n\r\n2\n00:00:03.0 --> 00:00:04.0\n{\\an8}Up\n3\n00:00:05,000 --> 00:00:06,000\nNo empty line before me\n")
        assertEquals(listOf("One\ntwo", "Up", "No empty line before me"), c.map { it.text })
        assertEquals(listOf(1000L, 3000L, 5000L), c.map { it.start })
        assertEquals(2500L, c[0].end)
        assertTrue(c[0].runs[0].italic && !c[0].runs.last().italic)
        assertEquals(8, c[1].align)
    }

    @Test fun assLine() {
        val c = ass("{\\pos(960,540)\\i1}Hel{\\i0}lo\\Nyou").single()
        assertEquals("Hello\nyou", c.text)
        assertEquals(0.5f, c.x!!, 0.001f)
        assertEquals(60 / 1080f, c.own!!.size, 0.001f)
        // a drawing is no text
        assertEquals(0, ass("{\\p1}m 0 0 l 100 0 100 100{\\p0}").size)
    }

    @Test fun hostileSizesAndPlaces() {
        assertTrue(ass("{\\fs9999999}A", y = "288").single().own!!.size <= 1f)
        val nines = "9".repeat(400)
        for (c in listOf(ass("{\\pos($nines,$nines)}A", nines, nines).single(), ass("{\\pos(5,5)}A", "0.0000001", "0.0000001").single())) {
            assertTrue(c.x == null || c.x!!.isFinite() && kotlin.math.abs(c.x!!) < 10)
            assertTrue(c.own!!.size.isFinite() && c.own!!.size > 0 && c.own!!.size <= 1)
        }
    }

    @Test(timeout = 5000) fun hugeInput() {
        val many = 1_000_000
        for (s in listOf("{".repeat(many), "<a".repeat(many / 2), "7".repeat(many), "{\\an".repeat(many / 4), "{\\t(".repeat(many / 4))) {
            SubText.plain(0, 1000, s)
            ass(s)
            SubText.srt("00:00:01,000 --> 00:00:02,000\n$s\n$s")
            SubText.srt(s)
        }
        // one time line, then a million lines without a gap: one short cue, not a wall of text
        assertTrue(SubText.srt("00:00:01,000 --> 00:00:02,000\n" + "words and words\n".repeat(200_000)).single().text.length < 9000)
        // a cut never leaves half a tag to be read
        assertTrue('\\' !in ass("a".repeat(3990) + "{\\pos(1,1)\\blur5}b").single().text)
    }

    @Test fun lookup() {
        val l = CueList()
        l.addAll(SubText.srt("00:00:01,000 --> 00:00:09,000\nlong\n\n00:00:02,000 --> 00:00:03,000\nshort\n"))
        assertEquals(listOf("long", "short"), l.at(2500).map { it.text })
        assertEquals(listOf("long"), l.at(5000).map { it.text })
        assertEquals(0, l.at(9500).size)
    }

    /** A Matroska file made on the spot (ffmpeg, else skipped): whole, near its end first, and cut off anywhere. */
    @Test fun matroska() {
        val dir = java.nio.file.Files.createTempDirectory("ahv").toFile()
        val srt = java.io.File(dir, "a.srt")
        srt.writeText((0 until 300).joinToString("\n") { "${it + 1}\n%02d:%02d:%02d,000 --> %02d:%02d:%02d,500\nLine $it\n".format(0, it * 2 / 60, it * 2 % 60, 0, it * 2 / 60, it * 2 % 60) })
        val out = java.io.File(dir, "a.mkv")
        val made = runCatching {
            ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=64x36:r=10:d=600", "-i", srt.path, "-c:v", "mpeg4", "-g", "50", "-c:s", "srt", out.path)
                .redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor() == 0 }
        }.getOrDefault(false)
        org.junit.Assume.assumeTrue("no ffmpeg here", made)
        fun read(f: java.io.File, near: Long): List<Long> = java.io.FileInputStream(f).channel.use { ch ->
            val got = ArrayList<Long>()
            val m = com.audiophileheaven.video.subs.Mkv.open(ch) ?: return@use got
            m.tracks.firstOrNull { it.isText }?.let { e -> m.read(e, near, { true }) { got.add(it.start) } }
            got
        }
        val whole = (0 until 300).map { it * 2000L }
        assertEquals(whole, read(out, 0))
        val near = read(out, 500_000)
        assertTrue("first ${near.first()}", near.first() in 460_000..480_000)
        assertEquals(whole, near.sorted())
        // cut off or damaged: whatever is there, and never an exception
        val b = out.readBytes()
        val r = java.util.Random(7)
        repeat(300) { n ->
            val c = java.io.File(dir, "c.mkv")
            c.writeBytes(if (n % 2 == 0) b.copyOf(r.nextInt(b.size)) else b.copyOf().also { x -> repeat(1 + r.nextInt(20)) { x[r.nextInt(if (n % 4 == 1) 3000 else x.size)] = r.nextInt().toByte() } })
            runCatching { read(c, 500_000) }.onFailure { e -> if (e is OutOfMemoryError || e is StackOverflowError) throw e }
        }
        dir.deleteRecursively()
    }
}
