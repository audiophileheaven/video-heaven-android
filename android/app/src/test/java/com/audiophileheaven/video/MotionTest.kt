// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.gl.Motion
import com.audiophileheaven.video.play.Beat
import com.audiophileheaven.video.play.Care.Why
import com.audiophileheaven.video.play.Ease
import com.audiophileheaven.video.play.Step
import com.audiophileheaven.video.play.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    @org.junit.Before fun speak() = Files.speakEnglish()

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
        assertEquals("all lines of a sharp screen", 2560 to 1440, Motion.size(16 / 9f, 3120, 1440, 1440))
        assertEquals("a small screen", 1280 to 720, Motion.size(16 / 9f, 1280, 720, 1440))
        assertEquals("drawn smaller", 1280 to 720, Motion.size(16 / 9f, 3120, 1440, 720))
        assertEquals("upright too", 720 to 1280, Motion.size(9 / 16f, 2340, 1080, 720))
        assertEquals("a wide film, smaller", 1280 to 536, Motion.size(2.388f, 3120, 1440, 720))
        for (a in listOf(0f, 0.01f, 0.2f, 5f, 99f)) Motion.size(a, 2340, 1080).let { (w, h) -> assertTrue("$a: $w $h", w in 32..1920 && h in 32..1920 && w % 2 == 0 && h % 2 == 0) }
    }

    private val small = Step.SMALLER

    @Test fun lessByItself() {
        val e = Ease(1)
        assertEquals(Ease.Now(120), e.now(120, film))
        val seen = ArrayList<Ease.Now>()
        repeat(4) { e.tooMuch(film, 120, e.now(120, film).step, 120f); seen += e.now(120, film) }
        assertEquals("smaller, then 60, then as filmed", listOf(Ease.Now(120, Why.LATE, small), Ease.Now(60, Why.LATE, small), Ease.Now(0, Why.LATE), Ease.Now(0, Why.LATE)), seen)
        assertEquals("another kind", Ease.Now(120), e.now(120, film.copy(size = 3)))
        e.chosen(film, 0)
        assertEquals(Ease.Now(120), e.now(120, film))
        e.heat(2)
        assertEquals(Ease.Now(60, Why.WARM), e.now(120, film))
        e.heat(0)
        assertEquals("cool again, but not for long enough", 60, e.now(120, film).rate)
        e.heat(3)
        assertEquals(Ease.Now(0, Why.WARM), e.now(60, film))
        e.another(0)
        assertEquals(Ease.Now(120), e.now(120, film))
        e.saver = true
        assertEquals(Ease.Now(0, Why.SAVER), e.now(120, film))
        assertEquals(Ease.Now(0), e.now(0, film))
    }

    private val sharp = Step(120, Step.FULL)

    @Test fun theOrder() {
        val e = Ease(1)
        val below = listOf(Step(120), Step(120, small), Step(60, small), Step.FILMED)
        assertEquals("1440, 1080, 720, then 60, then as filmed", listOf(sharp) + below, e.ladder(120, 120f))
        assertEquals("120 and 60 are the same work there", listOf(sharp, Step(120), Step(120, small), Step.FILMED), e.ladder(120, 60f))
        assertEquals(listOf(sharp.copy(rate = 60), Step(60), Step(60, small), Step.FILMED), e.ladder(60, 120f))
        e.first = Ease.First.SIXTY
        assertEquals(listOf(Step(120), Step(60), Step(60, small), Step.FILMED), e.ladder(120, 120f).drop(1))
        e.first = Ease.First.SMALLER
        e.screenLines = 1080
        assertEquals("no more lines than the screen has", below, e.ladder(120, 120f))
        e.screenLines = 720
        assertEquals("and nothing smaller where all of it is small", listOf(Step(120), Step(60), Step.FILMED), e.ladder(120, 120f))
        for (f in Ease.First.entries) for (s in listOf(48f, 60f, 90f, 120f)) for (c in listOf(60, 120)) for (l in listOf(720, 1080, 1440, 2160)) {
            e.first = f
            e.screenLines = l
            val costs = e.ladder(c, s).map { it.cost(s) }
            assertEquals("every step asks less than the one before", costs.sortedDescending().distinct(), costs)
        }
    }

    @Test fun upwards() {
        val e = Ease(1, "16 a")
        assertEquals("a phone nobody knows begins in the middle", Step(120), e.now(120, film).step)
        assertEquals(sharp, e.above(film, 120, 120f))
        e.climb(film, sharp)
        assertEquals(Ease.Now(120, null, Step.FULL), e.now(120, film))
        assertEquals("nothing above", null, e.above(film, 120, 120f))
        assertEquals("the same look at 60", Step(60, Step.FULL), e.now(60, film).step)
        e.tooMuch(film, 120, sharp, 120f)
        assertEquals("one step back, and nothing is said: it is the middle", Ease.Now(120), e.now(120, film))
        assertEquals("what was too much is not tried again", null, e.above(film, 120, 120f))
        val next = Ease(2, "16 a", 1).also { it.kept = e.kept }
        assertEquals("the next run of the app begins in the middle", Ease.Now(120), next.now(120, film))
        assertEquals("and does not try again what failed: that is seen for seconds", null, next.above(film, 120, 120f))
        assertEquals("a week later it does", sharp, Ease(3, "16 a", 8).also { it.kept = e.kept }.above(film, 120, 120f))
        next.heat(2, 0)
        assertEquals("warm: no step up", null, next.above(film.copy(size = 3), 120, 120f))
    }

    @Test fun whatHeld() {
        val heavy = film.copy(size = 3)
        val e = Ease(1, "16 a", 1000)
        fun plays(e: Ease, kind: Kind, seconds: Int) = (1..seconds).count { e.holds(kind, 120, e.now(120, kind).step, 120f) }
        assertEquals("the middle is nothing to remember", 0, plays(e, film, 300))
        assertTrue(e.kept.isEmpty())
        e.climb(film, sharp)
        assertEquals(0, plays(e, film, Ease.HOLDS - 1))
        assertTrue("not yet", e.kept.isEmpty())
        assertEquals("two minutes, said once", 1, plays(e, film, 60))
        fun later(day: Long = 1001, version: String = "16 a") = Ease(2, version, day).also { it.kept = e.kept }
        assertEquals("after a restart it begins there", Ease.Now(120, null, Step.FULL), later().now(120, film))
        assertEquals("a year later too", sharp, later(1400).now(120, film).step)
        assertEquals("another version of the app or the system asks anew", Step(120), later(1001, "16 b").now(120, film).step)
        assertEquals("films that ask for less begin there as well", sharp, later().now(120, film.copy(codec = "VP9", size = 0)).step)
        assertEquals("heavier ones do not", Step(120), later().now(120, heavy).step)
        assertEquals(Step(120), later().now(120, film.copy(fast = true)).step)
        assertEquals(Step(120), later().now(120, film.copy(hdr = Hdr.PQ)).step)
        assertEquals("60 is less than 120", Step(60, Step.FULL), later().now(60, film).step)

        // (a bad evening is no verdict on what held for a hundred good ones)
        val bad = later()
        bad.tooMuch(film, 120, sharp, 120f)
        assertEquals(Step(120), bad.now(120, film).step)
        val again = Ease(3, "16 a", 1002).also { it.kept = bad.kept }
        assertEquals("the next time it begins there again", sharp, again.now(120, film).step)
        again.tooMuch(film, 120, sharp, 120f)
        val third = Ease(4, "16 a", 1003).also { it.kept = again.kept }
        assertEquals("twice is one", Step(120), third.now(120, film).step)
        assertEquals(null, third.above(film, 120, 120f))
        val after = Ease(5, "16 a", 1010).also { it.kept = again.kept }
        assertEquals("a week later it begins in the middle and may climb", Step(120) to sharp, after.now(120, film).step to after.above(film, 120, 120f))

        // (what held with 60 says nothing about 120)
        val slow = Ease(1, "16 a")
        slow.climb(film, sharp.copy(rate = 60))
        repeat(Ease.HOLDS) { slow.holds(film, 60, slow.now(60, film).step, 120f) }
        assertEquals(1, slow.kept.size)
        assertEquals(Step(60, Step.FULL) to Step(120), slow.now(60, film).step to slow.now(120, film).step)
    }

    @Test fun coolAgain() {
        val e = Ease(1)
        val second = 1_000L
        e.heat(2, 10 * second)
        assertTrue("59 seconds are not enough", (11L..69L).none { e.cool(1, it * second) })
        assertEquals(60, e.now(120, film).rate)
        assertTrue("a warm moment begins it anew", !e.cool(2, 70 * second) && (71L..130L).none { e.cool(0, it * second) })
        assertTrue(e.cool(0, 131 * second))
        assertEquals(Ease.Now(120), e.now(120, film))
        assertTrue("once", !e.cool(0, 132 * second))
        // (hardly back, warm again: it waits two minutes, then four)
        for (minutes in listOf(2, 4, 8, 16, 16)) {
            e.heat(2, 200 * second)
            assertTrue("$minutes", (201L until 201 + minutes * 60).none { e.cool(0, it * second) } && e.cool(0, (201 + minutes * 60) * second))
            e.heat(0, 0)
        }
        e.heat(3, 0)
        assertEquals("severe: none at all", 0, e.now(120, film).rate)
        assertTrue("moderate again: 60 after its time", (1L..2000L).any { e.cool(2, it * second) })
        assertEquals(60, e.now(120, film).rate)
    }

    @Test fun roomForMore() {
        fun look(own: Long = 0, lost: Long = 0, drawn: Double = 120.0, level: Int = 0) = com.audiophileheaven.video.play.Verdict.Look(level, "", 1.8, 8.33, drawn, own, lost)
        fun after(n: Int, share: Double, speed: Float?, dearer: Float, l: (Int) -> com.audiophileheaven.video.play.Verdict.Look = { look() }) =
            com.audiophileheaven.video.play.Room().let { r -> (1..n).map { r.look(l(it), share, speed, dearer) }.indexOf(true) + 1 }
        // (the phone that was measured: 7.9 ms a pair and 1.8 ms a beat at 300 of 1000 MHz)
        val share = (7.9 * 24 + 1.8 * 120) / 1000
        assertEquals("eight clean seconds, after the first look", 9, after(60, share, .3f, 1.3f))
        assertEquals("no more than what lasts: a chip that is warm runs at 0.4 of its clock", 0, after(60, share, .3f, 2f))
        assertEquals("a chip at its full clock that is busy already", 0, after(60, share, 1f, 1.3f))
        assertEquals("a clock that is not told", 9, after(60, share, null, 1.3f))
        assertEquals(0, after(60, .6, null, 1.7f))
        val jumps = com.audiophileheaven.video.play.Room()
        assertEquals("a clock that jumps from second to second counts on average", 8, (1..60).indexOfFirst { jumps.look(look(), share, if (it % 2 == 0) .3f else .5f, 1.3f) })
        assertEquals("a picture lost every five seconds", 0, after(60, share, .3f, 1.3f) { look(lost = it / 5L) })
        assertEquals("a few are not drawn", 0, after(60, share, .3f, 1.3f) { look(drawn = 110.0) })
        assertEquals("nothing known of its cost", 0, after(60, 0.0, .3f, 1.3f))
    }

    @Test fun megahertz() {
        for ((v, want) in listOf(300_000_000L to 300L, 1_000_000_000L to 1000L, 850_000L to 850L, 500L to 500L)) assertEquals(want, com.audiophileheaven.video.play.Chip.megahertz(v))
    }

    @Test fun whatIsKept() {
        // (one evening is no verdict)
        val monday = Ease(100, "14", 1000)
        monday.tooMuch(film, 120, Step(120), 120f)
        monday.tooMuch(film, 120, Step(120, small), 120f)
        val tuesday = Ease(200, "14", 1001)
        tuesday.kept = monday.kept
        assertEquals(Ease.Now(120), tuesday.now(120, film))
        tuesday.tooMuch(film, 120, Step(120), 120f)
        assertEquals(Ease.Now(120, Why.LATE, small), tuesday.now(120, film))
        fun later(day: Long, version: String = "14") = Ease(300, version, day).also { it.kept = tuesday.kept }
        assertEquals("seen in two runs of the app", Ease.Now(120, Why.LATE, small), later(1002).now(120, film))
        assertEquals("a week later it is tried again", Ease.Now(120, Why.LATE, small), later(1008).now(120, film))
        assertEquals(Ease.Now(120), later(1009).now(120, film))
        assertEquals("another version of the app too", Ease.Now(120), later(1002, "15").now(120, film))
        later(1002).let { it.chosen(film, 0); assertTrue(it.kept.isEmpty()) }
        assertEquals("what 0.6.1 kept, and nonsense", Ease.Now(120), Ease(1, "14", 1000).also { it.kept = setOf("H.264|1|false|NONE|0", "", "|||||||||", "x") }.now(120, film))
    }

    @Test fun words() {
        for (c in Ease.CHOICES) for (r in Ease.CHOICES) for (n in listOf(Step.WHOLE, small)) for (w in listOf(null) + Why.entries) for (s in Ease.State.entries) for (f in listOf(0f, 24f, 60f)) for (d in listOf(60f, 120f)) {
            val now = Ease.Now(r, w, n)
            val l = Ease.line(c, now, s, f, d, "no compute shaders")
            assertTrue(l, l.length in 10..130 && l.endsWith("."))
            for (m in listOf(null, Ease.Made(120.4, 120.0, 0.0), Ease.Made(97.0, 120.0, 1.0))) Ease.card(now, s, f, m).let { assertTrue(it, it.length in 5..32) }
        }
        assertTrue("120 a second" in Ease.line(120, Ease.Now(120), Ease.State.RUNS, 24f, 120f, ""))
        assertTrue("60 a second: this screen draws no more" in Ease.line(120, Ease.Now(120), Ease.State.RUNS, 24f, 60f, ""))
        assertTrue("held at 60 by hand", "60 a second: movement" in Ease.line(120, Ease.Now(60), Ease.State.RUNS, 24f, 120f, ""))
        assertTrue("120 a second, drawn smaller" in Ease.line(120, Ease.Now(120, null, small), Ease.State.RUNS, 24f, 120f, ""))
        assertTrue("already" in Ease.line(60, Ease.Now(60), Ease.State.RUNS, 60f, 120f, ""))
        assertEquals("120 of 120 a second", Ease.card(Ease.Now(120), Ease.State.RUNS, 24f, Ease.Made(120.4, 120.0, 0.0)))
        assertEquals("118 of 120 a second, smaller", Ease.card(Ease.Now(120, Why.LATE, small), Ease.State.RUNS, 24f, Ease.Made(118.2, 120.0, 0.02)))
        assertEquals("as filmed: too slow here", Ease.card(Ease.Now(0, Why.LATE), Ease.State.RESTS, 24f, null))
        assertEquals("as filmed: has 60 already", Ease.card(Ease.Now(60), Ease.State.RESTS, 60f, null))
    }

    @Test fun whatIsLit() {
        assertEquals(120, Ease.lit(120, Ease.Now(120), Ease.State.RUNS))
        assertEquals("smaller is still 120", 120, Ease.lit(120, Ease.Now(120, Why.LATE, small), Ease.State.RUNS))
        assertEquals(60, Ease.lit(120, Ease.Now(60, Why.LATE), Ease.State.RUNS))
        assertEquals("getting ready: nothing blinks", 120, Ease.lit(120, Ease.Now(120), Ease.State.WARMING))
        for (s in listOf(Ease.State.WORDS, Ease.State.RESTS, Ease.State.NO_CORE, Ease.State.CANNOT, Ease.State.OFF)) assertEquals("$s", 0, Ease.lit(120, Ease.Now(120), s))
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
