// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.VideoInfo
import com.audiophileheaven.video.core.comb.Found
import com.audiophileheaven.video.core.comb.Part
import com.audiophileheaven.video.core.comb.Plan
import com.audiophileheaven.video.core.comb.Weave.FILM
import com.audiophileheaven.video.core.comb.Weave.TELEVISION
import com.audiophileheaven.video.core.comb.Weave.WHOLE
import com.audiophileheaven.video.play.Combs
import com.audiophileheaven.video.play.Deinterlacing
import com.audiophileheaven.video.play.Pace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is done with a file: the desktop's rule, word for word the same answers (its comb.rs, "what_is_done_with_it"). */
class CombsTest {
    @org.junit.Before fun speak() = Files.speakEnglish()

    private val film = Part(0.0, FILM, true, true)
    private val tv = Part(8.0, TELEVISION, false)
    private val both = Found(listOf(film, tv), 30000.0 / 1001, "yuv420p", true)

    private fun plan(c: Deinterlacing, top: Int = -1, f: Found? = null, fps: Float = 0f, lines: Int = 0, light: Boolean = false) = Combs.plan(c, top, f, fps, lines, light)
    private fun parts(c: Deinterlacing, top: Int = -1, f: Found? = null, fps: Float = 0f, lines: Int = 0) = plan(c, top, f, fps, lines)!!.parts

    @Test fun whatIsDone() {
        assertNull("nobody knows anything: its marks count", plan(Deinterlacing.AUTOMATIC, fps = 25f, lines = 576))
        val auto = plan(Deinterlacing.AUTOMATIC, f = both)!!
        assertEquals(film, auto.at(3.0))
        assertEquals(tv, auto.at(9.0))
        assertFalse(plan(Deinterlacing.OFF, f = both)!!.works)
        assertTrue("off is off, also for mpv's own", plan(Deinterlacing.OFF)!!.quiet)
        // by hand: the order found, the viewer's before it, a guess without any
        assertEquals(listOf(Part(0.0, TELEVISION, true)), parts(Deinterlacing.TELEVISION, f = both))
        assertEquals(listOf(Part(0.0, TELEVISION, false)), parts(Deinterlacing.TELEVISION, 0, both))
        assertEquals(listOf(Part(0.0, TELEVISION, false)), parts(Deinterlacing.TELEVISION, fps = 29.97f, lines = 480))
        assertEquals(listOf(Part(0.0, TELEVISION, true)), parts(Deinterlacing.TELEVISION, fps = 25f, lines = 576))
        // 30 frames of a film hold 24 pictures, 25 hold 25
        assertEquals(listOf(film), parts(Deinterlacing.FILM, fps = 29.97f, lines = 1080))
        assertEquals(listOf(Part(0.0, FILM, true, false)), parts(Deinterlacing.FILM, fps = 25f, lines = 576))
    }

    @Test fun anOrdinaryFilmIsLeftAlone() {
        val f = Found(listOf(Part(0.0, WHOLE)), 23.976, "yuv420p")
        val p = plan(Deinterlacing.AUTOMATIC, f = f)!!
        assertFalse(p.works || p.quiet)
        // (marked as interlaced and whole: only mpv's own deinterlacing has to stay away)
        assertTrue(plan(Deinterlacing.AUTOMATIC, f = f.copy(marked = true))!!.let { !it.works && it.quiet })
    }

    @Test fun picturesAndWords() {
        val p = plan(Deinterlacing.AUTOMATIC, f = both)!!
        assertEquals(0.8f, p.pictures(film))
        assertEquals(2f, p.pictures(tv))
        assertEquals(1f, p.copy(light = true).pictures(tv))
        assertEquals("film, 30 frames shown as 24 pictures", "${p.words(film)}")
        assertEquals("television, 30 frames shown as 60 pictures", "${p.words(tv)}")
        fun line(c: Deinterlacing, f: Found?, looking: Boolean = false, light: Boolean = false, at: Double = 0.0, usual: Boolean = false) =
            Combs.line(Combs.Now(c, plan(c, f = f, fps = 25f, lines = 1080, light = light), looking, f, usual), at).also { assertTrue("room is kept for: $it", Combs.notes.any { n -> n.length >= it.length }) }
        val whole = Found(listOf(Part(0.0, WHOLE)), 25.0, "yuv420p")
        val one = Found(listOf(film), 29.97, "yuv420p")
        assertEquals("Looking at a few of its pictures for comb lines.", line(Deinterlacing.AUTOMATIC, null, looking = true))
        assertEquals("Its pictures could not be looked at. It is shown as the file says.", line(Deinterlacing.AUTOMATIC, null))
        assertEquals("Nothing to do: this video has no comb lines.", line(Deinterlacing.AUTOMATIC, whole))
        assertEquals("the rest of it is still looked at", "Nothing to do: this video has no comb lines.", line(Deinterlacing.AUTOMATIC, whole, looking = true))
        assertEquals("Found: film, 30 frames shown as 24 pictures.", line(Deinterlacing.AUTOMATIC, one))
        assertEquals("Partly film, partly television. Now film, 30 frames shown as 24 pictures.", line(Deinterlacing.AUTOMATIC, both))
        assertEquals("Partly film, partly television. Now television, 30 frames shown as 60 pictures.", line(Deinterlacing.AUTOMATIC, both, at = 9.0))
        assertEquals("Partly television. Now no comb lines.", line(Deinterlacing.AUTOMATIC, Found(listOf(Part(0.0, WHOLE), tv), 25.0, "yuv420p")))
        assertEquals("Television, 25 frames shown as 50 pictures. Movement shakes? Swap the lines.", line(Deinterlacing.TELEVISION, null))
        assertEquals("Film, its halves put together again. Movement shakes? Swap the lines.", line(Deinterlacing.FILM, null))
        assertEquals("Too much for this phone: 25 pictures, still without comb lines. Tap Television to try again.", line(Deinterlacing.TELEVISION, null, light = true))
        assertEquals("Off: shown as the file has it.", line(Deinterlacing.OFF, whole))
        assertEquals("Off, though this video has comb lines. Automatic takes them out.", line(Deinterlacing.OFF, both))
        assertEquals("Off for all videos, in Settings. A choice here is for this one.", line(Deinterlacing.OFF, null, usual = true))
        assertEquals("50 pictures a second are too much for this phone: now 25", "${Combs.tooMuch(plan(Deinterlacing.TELEVISION, fps = 25f)!!, Part(0.0, TELEVISION))}")
    }

    @Test fun whatIsKeptReadsBack() {
        val f = Found(listOf(film, tv, Part(20.0, WHOLE), Part(30.25, FILM, false, false)), 29.97, "yuv422p10le", null)
        assertEquals(f, Found.read(f.write()))
        assertEquals(f.copy(marked = false), Found.read(f.copy(marked = false).write()))
        for (bad in listOf("", "x", "25|yuv420p|1", "25|yuv420p|1|3|", "25|yuv420p|1|3|0 9 1 1", "a|b|c|d|e")) assertNull(bad, Found.read(bad))
    }

    /** Television's 50 pictures are what is shown and lost, the film stays of the kind it is. */
    @Test fun lostOfWhatIsShown() {
        val v = VideoInfo("H.264", 1920, 1080, 1.78f, 25f, Hdr.NONE, "x", true, pictures = 2f)
        fun late(lost: Double): Int {
            val p = Pace(2_000, 2_000)
            for (t in 0..60) if (p.late(CoreState(phase = Phase.READY, key = "a", paused = false, video = v, dropped = (t * lost).toLong()), t * 1000L)) return t
            return -1
        }
        assertEquals("3 of 50 is no reason", -1, late(3.0))
        // (two seconds to settle, then two spans of two)
        assertEquals(5, late(10.0))
        assertEquals(false, Pace.kind(CoreState(video = v))!!.fast)
    }
}
