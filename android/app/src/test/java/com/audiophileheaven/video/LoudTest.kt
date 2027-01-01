// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.play.Grip
import com.audiophileheaven.video.play.Loud
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoudTest {
    private fun first(safe: Int, android: Double) = Loud.db(Loud.first(safe, android))

    @Test fun aNewDacStartsAtTheSafeLevelOrLower() {
        assertEquals(-30.0, first(-30, 0.0), 1e-3)
        assertEquals(-30.0, first(-30, -12.0), 1e-3)
        // Android was quieter just now: no jump up from there
        assertEquals(-42.0, first(-30, -42.0), 1e-3)
        assertEquals(-50.0, first(-30, Double.NEGATIVE_INFINITY), 1e-3)
        assertEquals(-50.0, first(-30, -758.0), 1e-3)
        assertEquals(-30.0, first(-30, Double.NaN), 1e-3)
        for (safe in Loud.SAFE_MIN..Loud.SAFE_MAX) assertTrue(first(safe, 0.0) <= maxOf(safe, -59) + 1e-3)
    }

    @Test fun androidsSoundBeginsNoLouderThanWhatWasHeard() {
        // ours at -50, Android's volume at the top on the same DAC
        assertEquals(-50.0, Loud.below(-50.0, 0.0), 1e-9)
        assertEquals(-24.0, Loud.below(-10.0, 0.0), 1e-9)
        assertEquals(-24.0, Loud.below(-10.0, -40.0), 1e-9)
        assertEquals(-24.0, Loud.below(Double.NaN, 0.0), 1e-9)
        assertEquals(-24.0, Loud.below(-50.0, Double.NaN), 1e-9)
        assertEquals(-70.0, Loud.below(Double.NEGATIVE_INFINITY, 0.0), 1e-9)
        assertTrue(20 * kotlin.math.log10(Loud.eased(0f, -50.0)) <= -49.9f)
        assertEquals(1f, Loud.eased(1f, -50.0), 0f)
        for (i in 0..99) assertTrue(Loud.eased((i + 1) / 100f, -50.0) >= Loud.eased(i / 100f, -50.0))
        assertEquals(3_000, Loud.easeMs(-24.0))
        assertEquals(6_250, Loud.easeMs(-50.0))
    }

    @Test fun aKeyNeverGoesTheOtherWay() {
        for (i in 0..1000) {
            val at = i / 1000f
            val up = Loud.step(at, true)
            val down = Loud.step(at, false)
            assertTrue("$at up to $up", up >= at && up - at <= 1.01f / Loud.STEPS)
            assertTrue("$at down to $down", down <= at && at - down <= 1.01f / Loud.STEPS)
        }
        assertEquals(0f, Loud.step(1f / Loud.STEPS, false), 1e-6f)
        assertEquals(1f, Loud.step(1f, true), 0f)
    }

    @Test fun aFingerDoesNotCarryOneOutputsVolumeToAnother() {
        val g = Grip()
        assertTrue(g.holds("phone"))
        assertTrue(g.holds("phone"))
        // the DAC is taken with the finger still down
        assertFalse(g.holds("own"))
        assertFalse(g.holds("own"))
        // and also when the sound comes back
        assertFalse(g.holds("phone"))
        g.lift()
        assertTrue(g.holds("own"))
    }

    /** Muted, and meanwhile the DAC woke at its top: "Sound on" is as loud as before, not 30 dB louder. */
    @Test fun soundOnMindsTheDacsOwnVolume() {
        assertEquals(0.4f, Loud.again(0.9f, -30.0, 0.0), 1e-4f)
        assertEquals(0.9f, Loud.again(0.9f, -30.0, -40.0), 0f)
        assertEquals(0.9f, Loud.again(0.9f, Double.NaN, 0.0), 0f)
        assertEquals(1f / 60, Loud.again(0.2f, -60.0, 0.0), 1e-4f)
    }

    /** A level is found again whatever language the app speaks: a loud one from weeks ago does not come back with a change of language. */
    @Test fun whatADacIsKeptUnderIsTheSameInEveryLanguage() {
        try {
            for ((tag, _) in com.audiophileheaven.video.core.Lang.OWN) {
                com.audiophileheaven.video.core.Lang.now = Files(tag)
                // (as 0.6.2 kept them, letter for letter)
                assertEquals(tag, "USB DAC 1234:5678", Loud.keyOf("", 1234, 5678, ""))
                assertEquals(tag, "USB DAC 1234:5678 A1", Loud.keyOf("", 1234, 5678, "A1"))
                assertEquals(tag, "DX5 II 1234:5678 A1", Loud.keyOf("DX5 II", 1234, 5678, "A1"))
            }
        } finally {
            Files.speakEnglish()
        }
        // (and nobody gives it a name that was made for the eye)
        val own = java.io.File("src/main/java/com/audiophileheaven/video/play/OwnDriver.kt").readText()
        assertTrue("Loud.keyOf(plain(d)," in own)
        assertEquals(1, Regex("Loud\\.keyOf\\(").findAll(own).count())
    }
}
