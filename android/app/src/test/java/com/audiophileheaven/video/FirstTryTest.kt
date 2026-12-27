// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.play.FirstTry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstTryTest {
    private val mark = File.createTempFile("ahv", "try").apply { delete(); deleteOnExit() }
    private var pid = 100
    /** The app is opened: another process. */
    private fun opened(version: Int = 12) = FirstTry(mark, version, ++pid)
    private fun FirstTry.seconds(n: Int, runs: Boolean = true, risky: Boolean = true, wanted: Boolean = true) = (1..n).map { second(runs, risky, wanted) }.last()
    private fun blamed(version: Int = 12, crashed: (Int) -> Boolean) = opened(version).failed(crashed)
    private val risky get() = mark.exists() && mark.readText().split(' ')[1] != "0"

    @Test fun nothingWasTried() {
        assertFalse(blamed { true })
        opened().seconds(3)
        assertFalse("looking makes no mark", mark.exists())
        mark.writeText("nonsense")
        assertFalse(blamed { true })
    }

    @Test fun aCrashIsAnAnswerAtOnce() {
        opened().apply { begins(); seconds(2, runs = false); seconds(FirstTry.PROVEN - 1) }
        assertTrue(risky)
        var asked = 0
        assertTrue(blamed { asked = it; true })
        assertEquals("asked about that very process", pid - 1, asked)
        assertFalse("told once", blamed { true })
        opened(11).begins()
        assertFalse("another version of the app", blamed(12) { true })
    }

    @Test fun anythingElseIsOneTheSecondTime() {
        opened().begins()
        opened().apply { assertFalse("closed by hand, or the phone restarted", failed { false }); begins() }
        assertTrue("and once more", blamed { false })
        assertFalse(mark.exists())
        // what lies between them does not wash it away, only that it runs
        opened().begins()
        opened().apply { failed { false }; begins(); seconds(1, wanted = false) }
        assertFalse("taken back in time", risky)
        opened().apply { assertFalse(failed { false }); begins() }
        assertTrue(blamed { false })
        opened().begins()
        opened().apply { failed { false }; begins(); assertTrue(seconds(FirstTry.PROVEN)) }
        opened().apply { assertFalse(failed { false }); begins() }
        assertFalse("it has run in between", blamed { false })
    }

    @Test fun provenOnceIsEnough() {
        val t = opened()
        t.begins()
        assertFalse(t.seconds(FirstTry.PROVEN - 1))
        assertTrue(t.seconds(1))
        assertFalse(mark.exists() || t.open)
        t.begins()
        assertFalse(mark.exists() || t.open)
        opened().apply { proven = true; begins() }
        assertFalse("nor at the next start", mark.exists())
    }

    @Test fun whileNothingCanGoWrong() {
        val t = opened()
        t.begins()
        t.seconds(1, runs = false, risky = false)
        assertFalse("paused, or away from the screen: Android may end the app now", risky)
        assertTrue(t.open)
        t.seconds(1, runs = false)
        assertTrue("it goes on", risky)
        t.seconds(1, runs = false, wanted = false)
        assertFalse("the film is closed, or the engine refused", risky || t.open)
        t.begins()
        assertTrue("the next film", risky && t.open)
    }
}
