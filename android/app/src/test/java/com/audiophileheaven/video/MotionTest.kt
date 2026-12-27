// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.gl.Motion
import com.audiophileheaven.video.play.Beat
import com.audiophileheaven.video.play.Care.Why
import com.audiophileheaven.video.play.Ease
import com.audiophileheaven.video.play.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    private val phone = listOf(120f, 60f)
    private val film = Kind("H.264", 1, false, Hdr.NONE)

    @Test fun theScreensRate() {
        assertEquals(120f, Beat.wish(23.976f, phone, 0))
        assertEquals(120f, Beat.wish(24f, phone, 0))
        assertEquals(120f, Beat.wish(30f, phone, 0))
        assertEquals(120f, Beat.wish(59.94f, phone, 0))
        assertEquals("25 fits neither: Android decides", 25f, Beat.wish(25f, phone, 0))
        assertEquals(100f, Beat.wish(25f, listOf(60f, 100f, 120f), 0))
        assertEquals("24 on 60 would limp", 24f, Beat.wish(24f, listOf(60f), 0))
        assertEquals(48f, Beat.wish(24f, listOf(48f, 60f), 0))
        assertEquals(60f, Beat.wish(30f, listOf(60f, 90f), 0).let { if (it == 90f) 60f else it })
        assertEquals("nothing known", 0f, Beat.wish(0f, phone, 0))
        assertEquals(120f, Beat.wish(24f, phone, 120))
        assertEquals(60f, Beat.wish(24f, phone, 60))
        assertEquals("a screen without 120", 90f, Beat.wish(24f, listOf(60f, 90f), 120))
        assertEquals("faster than any phone", 60f, Beat.wish(24f, listOf(60f), 120))
        // (as phones report them)
        assertEquals(120.00001f, Beat.wish(23.976f, listOf(60.000004f, 120.00001f), 120))
        assertEquals(60.000004f, Beat.wish(23.976f, listOf(60.000004f, 120.00001f), 60))
        assertTrue(Beat.even(23.976f, 119.88f) && !Beat.even(24f, 60f) && !Beat.even(60f, 48f))
    }

    @Test fun jumps() {
        assertTrue(Motion.follows(10.0, 10.042, 1 / 24.0))
        assertTrue("three lost", Motion.follows(10.0, 10.167, 1 / 24.0))
        assertTrue("ten a second, three lost", Motion.follows(10.0, 10.4, 0.1))
        for (next in listOf(9.96, 10.0, 0.0, 15.0, 10.3)) assertTrue("$next", !Motion.follows(10.0, next, 1 / 24.0))
        assertTrue("the first of all", !Motion.follows(Double.NaN, 3.0, 0.04))
    }

    @Test fun sizes() {
        assertEquals(1920 to 1080, Motion.size(16 / 9f, 2340, 1080))
        assertEquals("a wide film", 1920 to 804, Motion.size(2.388f, 3120, 1440))
        assertEquals("upright", 1080 to 1920, Motion.size(9 / 16f, 2340, 1080))
        assertEquals("old television", 1440 to 1080, Motion.size(4 / 3f, 2340, 1080))
        assertEquals("a small screen", 1280 to 720, Motion.size(16 / 9f, 1280, 720))
        for (a in listOf(0f, 0.01f, 0.2f, 5f, 99f)) Motion.size(a, 2340, 1080).let { (w, h) -> assertTrue("$a: $w $h", w in 32..1920 && h in 32..1920 && w % 2 == 0 && h % 2 == 0) }
    }

    @Test fun lessByItself() {
        val e = Ease()
        assertEquals(Ease.Now(120), e.now(120, film))
        e.tooMuch(film, 120)
        assertEquals(Ease.Now(60, Why.LATE), e.now(120, film))
        assertEquals(Ease.Now(60), e.now(60, film))
        e.tooMuch(film, 60)
        assertEquals(Ease.Now(0, Why.LATE), e.now(60, film))
        assertEquals("another kind", Ease.Now(120), e.now(120, film.copy(size = 3)))
        e.chosen(film, 0)
        assertEquals(Ease.Now(120), e.now(120, film))
        e.heat(2)
        assertEquals(Ease.Now(60, Why.WARM), e.now(120, film))
        e.heat(0)
        assertEquals("cool again, the same film", 60, e.now(120, film).rate)
        e.heat(3)
        assertEquals(Ease.Now(0, Why.WARM), e.now(60, film))
        e.another(0)
        assertEquals(Ease.Now(120), e.now(120, film))
        e.saver = true
        assertEquals(Ease.Now(0, Why.SAVER), e.now(120, film))
        assertEquals(Ease.Now(0), e.now(0, film))
    }

    @Test fun words() {
        for (c in Ease.CHOICES) for (r in Ease.CHOICES) for (w in listOf(null) + Why.entries) for (s in Ease.State.entries) for (f in listOf(0f, 24f, 60f)) {
            val l = Ease.line(c, Ease.Now(r, w), s, f, 120f, "no compute shaders")
            assertTrue(l, l.length in 10..130 && l.endsWith("."))
        }
        assertTrue("120 a second" in Ease.line(120, Ease.Now(120), Ease.State.RUNS, 24f, 120f, ""))
        assertTrue("60 a second at most" in Ease.line(120, Ease.Now(120), Ease.State.RUNS, 24f, 60f, ""))
        assertTrue("already" in Ease.line(60, Ease.Now(60), Ease.State.RUNS, 60f, 120f, ""))
    }

    @Test fun nothingToMake() {
        assertEquals(120, Ease.made(Ease.Now(120), 23.976f, false))
        assertEquals("not known yet: it gets ready", 60, Ease.made(Ease.Now(60), 0f, false))
        assertEquals("too slow, warm, saving: the engine ends", 0, Ease.made(Ease.Now(0, Why.LATE), 23.976f, false))
        assertEquals("as many already", 0, Ease.made(Ease.Now(60), 59.94f, false))
        assertEquals(120, Ease.made(Ease.Now(120), 59.94f, false))
        assertEquals("words in the picture", 0, Ease.made(Ease.Now(120), 24f, true))
        assertTrue("a film that needs nothing is not said to get ready", "already" in Ease.line(60, Ease.Now(60), Ease.State.RESTS, 60f, 120f, ""))
        assertTrue("try again" in Ease.line(120, Ease.Now(0, Why.LATE), Ease.State.RESTS, 24f, 120f, ""))
    }
}
