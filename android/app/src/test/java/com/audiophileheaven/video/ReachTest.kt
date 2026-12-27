// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.play.Reach
import com.audiophileheaven.video.play.Reach.Next
import org.junit.Assert.assertEquals
import org.junit.Test

class ReachTest {
    private val plays = CoreState(phase = Phase.READY, key = "a", paused = false)
    private val seeks = plays.copy(seeking = true)

    /** What is done over some seconds, four looks a second, and when. */
    private fun Reach.run(s: CoreState, seconds: Double, start: Long, from: Long = 0, nth: Int = 1, at: (Long) -> Long): List<Pair<Next, Long>> =
        (0..(seconds * 4).toInt()).mapNotNull { i -> (i * 250L).let { t -> look(s, at(t), from, nth, start + t).takeIf { it != Next.WAIT }?.to(t) } }

    @Test fun aQuickJumpIsLeftAlone() {
        val r = Reach()
        assertEquals(emptyList<Any>(), r.run(plays, 5.0, 1000) { it })
        assertEquals(emptyList<Any>(), r.run(seeks, 3.5, 7000) { 60_000 })
        assertEquals(emptyList<Any>(), r.run(plays, 5.0, 11_000) { 60_000 + it })
        assertEquals(emptyList<Any>(), r.run(seeks, 3.5, 17_000) { 90_000 })
    }

    @Test fun aSlowOneGoesToAKeyPictureThenOpensAnew() {
        val r = Reach()
        r.run(plays, 5.0, 1000) { 20_000 + it }
        assertEquals(listOf(Next.KEY to 4000L, Next.ANEW to 8000L), r.run(seeks, 30.0, 7000) { 60_000 })
        assertEquals(25_000L, r.before)
        // it plays again: the next jump has its own time
        r.run(plays, 1.0, 40_000) { 25_000 + it }
        assertEquals(listOf(Next.KEY to 4000L), r.run(seeks, 6.0, 42_000) { 60_000 })
    }

    @Test fun aFingerThatGoesOnAskingGetsLongerNotForEver() {
        val r = Reach()
        r.run(plays, 1.0, 1000) { it }
        assertEquals(Next.KEY to 8000L, r.run(seeks, 9.0, 3000) { 60_000 + it }.first())
    }

    @Test fun pausedCountsToo() {
        val r = Reach()
        r.run(plays.copy(paused = true), 1.0, 1000) { 5000 }
        assertEquals(Next.KEY, r.run(seeks.copy(paused = true), 5.0, 3000) { 60_000 }.first().first)
        assertEquals(5000L, r.before)
    }

    @Test fun aFilmLeftWhereItCannotBeReachedStartsOver() {
        val r = Reach()
        val opens = plays.copy(phase = Phase.OPENING)
        assertEquals(listOf(Next.START to 10_000L), r.run(opens, 30.0, 1000, from = 3_600_000) { 3_600_000 })
        // known already, its first picture still far off
        assertEquals(listOf(Next.START to 10_000L), Reach().run(plays.copy(waiting = true), 30.0, 1000, from = 3_600_000) { 3_600_000 })
        // it is there; later it waits for a slow card: nothing to give up
        val ok = Reach()
        ok.run(plays, 1.0, 1000, from = 60_000) { 60_000 + it }
        assertEquals(emptyList<Any>(), ok.run(plays.copy(waiting = true), 30.0, 3000, from = 60_000) { 61_000 })
        // opened anew after two tries, and that place cannot be reached either: over, and only once
        val two = Reach()
        two.run(plays, 1.0, 1000) { 20_000 + it }
        two.run(seeks, 9.0, 3000) { 60_000 }
        assertEquals(listOf(Next.START to 10_000L), two.run(opens, 40.0, 13_000, from = 21_000, nth = 2) { 21_000 })
        assertEquals(emptyList<Any>(), two.run(opens, 40.0, 60_000, from = 21_000, nth = 3) { 21_000 })
        // from its beginning there is nothing to give up
        assertEquals(emptyList<Any>(), Reach().run(opens, 30.0, 1000, from = 0) { 0 })
        assertEquals(emptyList<Any>(), Reach().run(opens.copy(phase = Phase.FAILED), 30.0, 1000, from = 9) { 9 })
    }
}
