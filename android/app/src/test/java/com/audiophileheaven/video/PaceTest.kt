// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.VideoInfo
import com.audiophileheaven.video.play.Pace
import com.audiophileheaven.video.play.kindOf
import com.audiophileheaven.video.play.word
import org.junit.Assert.assertEquals
import org.junit.Test

class PaceTest {
    private val video = VideoInfo("HEVC", 3840, 2160, 1.78f, 60f, Hdr.NONE, "x", true)

    /** Seconds until "late", with [lost] pictures a second; -1 when never within a minute. */
    private fun run(lost: Double, change: (Int, CoreState) -> CoreState = { _, s -> s }): Int {
        val p = Pace()
        for (t in 0..60) {
            val s = CoreState(phase = Phase.READY, key = "a", paused = false, video = video, dropped = (t * lost).toLong())
            if (p.late(change(t, s), t * 1000L)) return t
        }
        return -1
    }

    @Test fun keepsUp() {
        assertEquals(-1, run(0.0))
        assertEquals(-1, run(3.0))
    }

    @Test fun falls() = assertEquals(10, run(12.0))

    @Test fun onlyWhileItPlays() {
        assertEquals(-1, run(30.0) { _, s -> s.copy(paused = true) })
        // a seek every five seconds: pictures lost right after one do not count
        assertEquals(-1, run(30.0) { t, s -> s.copy(seeking = t % 5 == 0) })
        // one bad moment is no verdict
        val p = Pace()
        var said = false
        for (t in 0..60) said = said || p.late(CoreState(phase = Phase.READY, key = "a", paused = false, video = video, dropped = if (t < 5) 0 else 200), t * 1000L)
        assertEquals(false, said)
    }

    /** Seconds until the controls' glass gives way, with [lost] pictures a second while they show from second 20 on. */
    private fun glazed(lost: Int, fps: Float = 24f, up: (Int) -> Boolean = { it >= 20 }, change: (Int, CoreState) -> CoreState = { _, s -> s }): Int {
        val g = com.audiophileheaven.video.play.Glazed()
        var dropped = 0L
        for (t in 0..60) {
            if (up(t)) dropped += lost
            if (g.late(change(t, CoreState(phase = Phase.READY, key = "a", paused = false, video = video.copy(fps = fps), dropped = dropped)), up(t), t * 1000L)) return t
        }
        return -1
    }

    /** What a film made for Dolby Vision alone costs says nothing about ordinary ones, and the other way round; whoever plays it, it is the same kind. */
    @Test fun dolbyVisionAloneIsAKindOfItsOwn() {
        fun kind(v: VideoInfo) = Pace.kind(CoreState(video = v))!!
        val film = video.copy(hdr = Hdr.PQ)
        val alone = film.copy(dolby = 5)
        assertEquals(false, kind(alone).like(kind(film)))
        assertEquals(false, kind(film).like(kind(alone)))
        assertEquals(true, kind(alone).like(kind(alone.copy(codec = "Dolby Vision", hdr = Hdr.NONE))))
        assertEquals("profile 8 through Android's core", true, kind(film).like(kind(film.copy(codec = "Dolby Vision"))))
        val (k, n) = kindOf(kind(alone).word(3))!!
        assertEquals(kind(alone) to 3, k to n)
    }

    @Test fun theGlassGivesWayBeforeTheFilm() {
        assertEquals(-1, glazed(0))
        assertEquals("two in 24 is the border", -1, glazed(2))
        // (seconds before the film itself would be drawn with less: that takes at least 11)
        assertEquals(22, glazed(3))
        assertEquals(22, glazed(6, 60f))
        // what a film loses without the controls is not their fault
        assertEquals(-1, glazed(20, up = { false }))
        // one bad second is no verdict, and a jump none either
        assertEquals(-1, glazed(9, up = { it % 3 == 0 }))
        // an opening that stumbles while the controls still show from it
        val g = com.audiophileheaven.video.play.Glazed()
        for (t in 0..20) assertEquals(false, g.late(CoreState(phase = Phase.READY, key = "a", paused = false, video = video, dropped = if (t < 3) t * 20L else 60L), t < 4, t * 1000L))
        assertEquals(-1, glazed(9) { t, s -> s.copy(seeking = t % 2 == 0) })
    }
}
