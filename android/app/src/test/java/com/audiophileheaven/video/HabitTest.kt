// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Track
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.lib.Habit
import com.audiophileheaven.video.play.Keep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A track chosen in one episode, looked for in the next; and the names and sizes of saved pictures. */
class HabitTest {
    @org.junit.Before fun speak() = Files.speakEnglish()

    private fun t(id: Int, lang: String = "", title: String = "", playable: Boolean = true) = Track(id, TrackKind.AUDIO, "AAC", lang, title, playable = playable)
    private fun again(chosen: Int, first: List<Track>, next: List<Track>) = Habit.read(Habit.of(first[chosen], first).write())!!.pick(next)?.id

    @Test fun sameOrder() = assertEquals(2, again(1, listOf(t(1, "English"), t(2, "Japanese")), listOf(t(1, "English"), t(2, "Japanese"))))
    @Test fun otherOrder() = assertEquals(1, again(1, listOf(t(1, "English"), t(2, "Japanese")), listOf(t(1, "Japanese"), t(2, "English"))))
    @Test fun notThere() = assertNull(again(1, listOf(t(1, "English"), t(2, "Japanese")), listOf(t(1, "English"), t(2, "French"))))
    @Test fun commentary() = assertEquals(3, again(1, listOf(t(1, "English", "Film"), t(2, "English", "Commentary")), listOf(t(1, "English", "Film"), t(2, "French"), t(3, "English", "Commentary"))))
    @Test fun secondOfALanguage() = assertEquals(3, again(1, listOf(t(1, "English"), t(2, "English")), listOf(t(1, "French"), t(2, "English"), t(3, "English"))))
    @Test fun noNames() {
        assertEquals(2, again(1, listOf(t(1), t(2)), listOf(t(1), t(2))))
        // (another number of tracks without names: nothing to go by)
        assertNull(again(1, listOf(t(1), t(2)), listOf(t(1), t(2), t(3))))
    }
    @Test fun noDecoder() = assertNull(again(1, listOf(t(1, "English"), t(2, "Japanese")), listOf(t(1, "English"), t(2, "Japanese", playable = false))))
    @Test fun oddTitles() = assertEquals(2, again(1, listOf(t(1), t(2, "", "a\u001Fb")), listOf(t(1), t(2, "", "a b"))))
    @Test fun rubbish() = assertNull(Habit.read("off"))

    @Test fun picturesAsTheyAreSeen() {
        assertEquals(1920 to 1080, Keep.size(1920, 1080, 16 / 9f))
        // stored lying down, turned while playing
        assertEquals(1080 to 1920, Keep.size(1920, 1080, 9 / 16f))
        // a television recording: pixels that are not square
        assertEquals(1024 to 576, Keep.size(720, 576, 16 / 9f))
        assertEquals(720 to 540, Keep.size(720, 480, 4 / 3f))
    }

    @Test fun pictureNames() {
        assertEquals("What Why 1.02.03.png", Keep.name("What/Why?", 3_723_000))
        assertEquals("Video 0.00.png", Keep.name("::", 0))
    }
}
