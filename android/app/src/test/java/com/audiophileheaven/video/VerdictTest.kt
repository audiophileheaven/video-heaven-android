// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.play.Verdict
import com.audiophileheaven.video.play.Verdict.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Is smooth motion too slow here, or did it stumble? The numbers are those of tools/motion-lab, second by second. */
class VerdictTest {
    private fun fine(own: Long = 0, lost: Long = 0) = Verdict.Look(0, "", 0.4, 8.33, 120.0, own, lost)
    /** What was answered, second by second. */
    private fun run(v: Verdict, looks: List<Verdict.Look>) = looks.map { v.look(it) }

    @Test fun fourLostPicturesAreNoVerdict() {
        val v = Verdict()
        v.begin(true)
        // (4 and 5 s: one lost each, the engine's first step; 7.5 and 8.5 s: again, it blends)
        val said = run(v, List(4) { fine() } + fine(lost = 1).copy(level = 1, reason = "frames dropped", lost = 2) + List(2) { fine(lost = 2) } +
            fine(lost = 4).copy(level = 2, reason = "frames dropped") + List(60) { fine(lost = 4) })
        assertEquals(2, said.count { it == Act.ANEW })
        assertTrue(said.none { it == Act.LIGHTER })
        assertEquals(2, v.stumbles)
    }

    @Test fun aPictureLostEverySecondIsNotItsDoing() {
        val v = Verdict()
        v.begin(true)
        val said = run(v, (1L..120).map { fine(lost = it).copy(level = if (it % 3 == 0L) 1 else 0, reason = if (it % 3 == 0L) "frames dropped" else "") })
        assertTrue(said.none { it == Act.LIGHTER } && said.count { it == Act.ANEW } == 40)
    }

    @Test fun overItsTimeButNothingLate() {
        val v = Verdict()
        v.begin(true)
        // (60 a second, 12 of 16.7 ms: far over the half beat of 0.6.1, and every picture there)
        assertTrue(run(v, List(120) { Verdict.Look(0, "", 12.0, 16.67, 60.0, 0, 0) }).none { it == Act.LIGHTER })
    }

    @Test fun tooSlowIsSaidInTime() {
        val v = Verdict()
        v.begin(true)
        val said = run(v, List(30) { Verdict.Look(2, "over budget 7.9 ms", 7.9, 8.33, 119.0, 0, 0) })
        assertEquals("five seconds for nothing, eight that count", Verdict.GRACE + Verdict.STEADY, said.indexOf(Act.LIGHTER) + 1)
        assertTrue(v.why, "over its time" in v.why)
        assertTrue("and it is not begun anew meanwhile", said.take(Verdict.GRACE + Verdict.STEADY - 1).none { it != Act.NONE })
    }

    @Test fun tooFewDrawn() {
        val v = Verdict()
        v.begin(true)
        // (an emulator, or a phone that does not tell its chip's time: ten pictures of sixty)
        val said = run(v, (1L..30).map { Verdict.Look(2, "frames dropped", 0.0, 16.67, 9.6, 7, it * 3) })
        assertEquals(Verdict.GRACE + Verdict.STEADY, said.indexOf(Act.LIGHTER) + 1)
        assertTrue(said.none { it == Act.ANEW })
        assertTrue(v.why, "too few drawn: 9 of 59" in v.why || "too few drawn: 9 of 60" in v.why)
    }

    @Test fun lateByItsOwnWork() {
        val v = Verdict()
        v.begin(true)
        // (one beat in fifty, 24 in ten seconds at 120, is the border)
        assertTrue(run(v, (1L..60).map { fine(own = it * 2) }).none { it == Act.LIGHTER })
        v.begin(true)
        val said = run(v, (1L..60).map { fine(own = it * 4) })
        assertTrue("$said", said.indexOf(Act.LIGHTER) in 8..14)
    }

    @Test fun oneBadSecondIsAStumble() {
        // (seen in the first trial4: "19 in 1 s" was enough)
        for (bad in 1 until Verdict.LATELY) {
            val v = Verdict()
            v.begin(true)
            var own = 0L
            val said = run(v, (1..60).map { s -> if (s in 20 until 20 + bad) own += 100; fine(own = own) })
            assertTrue("$bad bad seconds: ${v.why}", said.none { it == Act.LIGHTER })
        }
        val v = Verdict()
        v.begin(true)
        var own = 0L
        assertTrue("again and again", Act.LIGHTER in run(v, (1..60).map { s -> if (s % 2 == 0) own += 12; fine(own = own) }))
    }

    @Test fun everyStepGetsItsTime() {
        val v = Verdict()
        v.begin(true)
        val slow = Verdict.Look(2, "over budget 7.9 ms", 7.9, 8.33, 119.0, 0, 0)
        val first = run(v, List(40) { slow }).indexOf(Act.LIGHTER)
        v.begin()
        assertEquals(first, run(v, List(40) { slow }).indexOf(Act.LIGHTER))
    }

    @Test fun anotherFilmCountsFromNought() {
        val v = Verdict()
        v.begin(true)
        run(v, List(12) { fine(own = 500, lost = 900) })
        assertTrue(run(v, List(20) { fine(own = 0, lost = 0) }).none { it != Act.NONE })
    }

    @Test fun itsOwnLatenessKeepsTheLighterSearch() {
        val v = Verdict()
        v.begin(true)
        // (the chip has no room: the engine's first step is right, and not taken back)
        assertTrue(run(v, List(30) { Verdict.Look(1, "over budget 6.5 ms", 6.5, 8.33, 119.0, 0, 0) }).none { it != Act.NONE })
        // (it was something else, and the chip has room again)
        v.begin()
        assertEquals(Act.ANEW, run(v, List(4) { Verdict.Look(1, "frames late", 1.0, 8.33, 120.0, 3, 0) }).last())
    }
}
