// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.Clarity.*
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.mpv.Passes
import com.audiophileheaven.video.play.Care
import com.audiophileheaven.video.play.Care.Why
import com.audiophileheaven.video.play.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CareTest {
    @org.junit.Before fun speak() = Files.speakEnglish()

    private val film = Kind("H.264", 1, false, Hdr.NONE)
    private val other = Kind("HEVC", 3, false, Hdr.PQ)

    @Test fun offIsOff() {
        val c = Care().apply { saver = true; heat(4) }
        assertEquals(Care.Now(ORIGINAL), c.now(ORIGINAL, film))
    }

    @Test fun lateGoesDownStepByStep() {
        val c = Care()
        assertEquals(Care.Now(DETAIL), c.now(DETAIL, film))
        c.tooMuch(film, DETAIL)
        assertEquals(Care.Now(CLEAN, Why.LATE), c.now(DETAIL, film))
        assertEquals("the lighter one was never too much", Care.Now(CLEAN), c.now(CLEAN, film))
        c.tooMuch(film, CLEAN)
        assertEquals(Care.Now(ORIGINAL, Why.LATE), c.now(DRAWN, film))
        assertEquals("another kind of film", Care.Now(DETAIL), c.now(DETAIL, other))
        assertEquals("not known yet", Care.Now(DETAIL), c.now(DETAIL, null))
        c.chosen(film, 0)
        assertEquals("tried again by hand", Care.Now(DETAIL), c.now(DETAIL, film))
    }

    @Test fun heatNeverComesAndGoesWithinAFilm() {
        val c = Care()
        c.heat(1)
        assertEquals(Care.Now(DRAWN), c.now(DRAWN, film))
        c.heat(2)
        assertEquals(Care.Now(CLEAN, Why.WARM), c.now(DRAWN, film))
        c.heat(0)
        assertEquals("cool again, same film", CLEAN, c.now(DRAWN, film).look)
        c.heat(3)
        assertEquals(Care.Now(ORIGINAL, Why.WARM), c.now(CLEAN, film))
        c.another(2)
        assertEquals("the next film, still warm", CLEAN, c.now(DRAWN, film).look)
        c.another(0)
        assertEquals(Care.Now(DRAWN), c.now(DRAWN, film))
    }

    @Test fun keptUntilTomorrow() {
        val c = Care()
        c.tooMuch(film, DETAIL)
        c.tooMuch(film, CLEAN)
        c.tooMuch(other, DRAWN)
        assertEquals("one word for each kind", 2, c.kept.size)
        val d = Care().apply { kept = c.kept }
        assertEquals(Care.Now(ORIGINAL, Why.LATE), d.now(DETAIL, film))
        assertEquals(Care.Now(CLEAN, Why.LATE), d.now(DRAWN, other))
        d.kept = setOf("", "a|b", "H.264|x|true|NONE|1", "H.264|1|true|NEW|1", "|||||", "VP9|1|?|NONE|1")
        assertEquals("what is none is left out", 1, d.kept.size)
        assertEquals(CLEAN, d.now(DETAIL, Kind("VP9", 1, true, Hdr.NONE)).look)
    }

    @Test fun batterySaver() {
        val c = Care()
        c.saver = true
        assertEquals(Care.Now(ORIGINAL, Why.SAVER), c.now(DETAIL, film))
        c.saver = false
        assertEquals(Care.Now(DETAIL), c.now(DETAIL, film))
    }

    @Test fun graphicsThatCannot() {
        val c = Care()
        c.can = setOf(ORIGINAL, CLEAN)
        assertEquals(Care.Now(CLEAN, Why.CANNOT), c.now(DETAIL, film))
        c.can = setOf(ORIGINAL)
        assertEquals(Care.Now(ORIGINAL, Why.CANNOT), c.now(CLEAN, film))
    }

    @Test fun everyWordSaysSomething() {
        for (look in Clarity.entries) for (why in listOf(null) + Why.entries) for (mpv in listOf(true, false)) for (x in listOf(0f, 1f, 2f)) {
            val l = Care.line(look, Care.Now(if (why == null) look else look.lighter, why), mpv, x)
            assertTrue(l, l.length in 10..170 && l.endsWith("."))
        }
        assertTrue(Care.line(DETAIL, Care.Now(DETAIL), true, 1.33f) == DETAIL.line && "Rests" in Care.line(DETAIL, Care.Now(DETAIL), true, 1.2f))
        for (why in Why.entries) assertTrue(Care.said(DETAIL, Care.Now(CLEAN, why)).toString().length > 20)
    }

    @Test fun costs() {
        fun p(d: String, ms: Double) = """{"desc":"$d","last":1,"avg":${(ms * 1e6).toLong()},"peak":${(ms * 2e6).toLong()},"count":1,"samples":[1]}"""
        val json = """{"fresh":[${p("debanding (rgb)", 0.5)},${p("user shader: ArtCNN C4F16 DS (Conv2D) (rgb)", 1.0)},${p("user shader: ArtCNN C4F16 DS (Conv2D-1-ReLU) (rgb)", 2.0)},${p("scale=ewa_lanczossharp (rgb) + output to screen", 0.3)},${p("drawing osd", 0.1)}],"redraw":[]}"""
        val r = Passes.read(json)!!
        assertEquals(3.9f, r.ms, 0.01f)
        assertEquals(7.8f, r.peak, 0.01f)
        assertEquals("gradients 0.5, Detail 3.0 (2 passes: 1.0 2.0), enlarging 0.3, the rest 0.1", r.words())
        assertEquals(null, Passes.read("""{"fresh":[],"redraw":[]}"""))
        assertEquals(null, Passes.read(""))
        // (mpv's own words, from this PC's graphics card)
        val real = Passes.read(javaClass.getResource("/passes.json")!!.readText())!!
        println(real.words())
        assertEquals(8, real.all.count { it.what == "Detail" })
        assertTrue(real.ms > 0 && real.peak >= real.ms && "Detail" in real.words() && "gradients" in real.words())
    }

    /** What it costs is said before it is chosen, and what this phone cannot draw is named, not silently gone. */
    @Test fun costAndWhatIsMissing() {
        val all = Clarity.entries
        val off = Care.under(ORIGINAL, Care.Now(ORIGINAL), true, 2f, all)
        assertTrue(off, "battery" in off && "not offered" !in off)
        for (l in listOf(CLEAN, DETAIL, DRAWN)) Care.under(l, Care.Now(l), true, 2f, all).let { assertTrue(it, l.line in it && "battery" in it) }
        val old = Care.under(ORIGINAL, Care.Now(ORIGINAL), true, 2f, all - DETAIL)
        assertTrue(old, "Detail is not offered: this phone's graphics cannot draw it." in old)
        assertTrue("Detail and Drawn are not offered" in Care.under(CLEAN, Care.Now(CLEAN), true, 2f, all - DETAIL - DRAWN))
        // (one reason at a time: what steps down says only why)
        Care.under(DETAIL, Care.Now(CLEAN, Care.Why.LATE), true, 2f, all).let { assertTrue(it, "Too much" in it && "battery" !in it) }
    }
}
