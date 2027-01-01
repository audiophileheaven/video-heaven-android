// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.lib.Delay
import com.audiophileheaven.video.lib.Names
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NamesTest {
    @org.junit.Before fun speak() = Files.speakEnglish()

    @Test fun display_drops_the_tag_the_extension_and_the_id() {
        assertEquals("Some Band - Some Song (Official Video)", Names.display("Some Band - Some Song (Official Video) (1080p_24fps_VP9-160kbit_Opus).webm"))
        assertEquals("[Песня на русском] Evening (Cover by Somebody)", Names.display("[Песня на русском] Evening (Cover by Somebody) [7-bCdEfg_hI].webm"))
        assertEquals("SOMEBODY『夕方の歌』Cover", Names.display("SOMEBODY『夕方の歌』Cover.webm"))
        assertEquals("a (2019)", Names.display("a (2019).mkv"))
        assertEquals("no dot", Names.display("no dot"))
        assertEquals(".mkv", Names.display(".mkv"))
    }

    @Test fun natural_order() {
        val v = listOf("ep 10", "ep 2", "Ep 1", "ep 02 b", "a", "B").sortedWith(Names::natural)
        assertEquals(listOf("a", "B", "Ep 1", "ep 2", "ep 02 b", "ep 10"), v)
        assertTrue(Names.natural("x", "x") == 0)
        assertEquals(listOf("A", "A/z", "A B", "B"), listOf("B", "A B", "A/z", "A").sortedWith(Names::naturalPath))
    }

    @Test fun words() {
        assertEquals("4:36", Names.time(276_400))
        assertEquals("1:02:03", Names.time(3_723_000))
        assertEquals("−1.25 s", Delay.short(-1250))
        assertEquals("150 ms", Delay.size(-150))
        assertEquals("2 s", Delay.size(2000))
        assertEquals(-150, Delay.step(-100, -50, Delay.SOUND_MAX))
        assertEquals(2000, Delay.step(1990, 50, Delay.SOUND_MAX))
        assertEquals("Japanese", Names.language("jpn"))
        assertEquals("German", Names.language("ger"))
        assertEquals("", Names.language("und"))
        assertEquals("4K", Names.quality(3840, 1606))
        assertEquals("1080p", Names.quality(1920, 800))
        assertEquals("480p", Names.quality(854, 480))
        assertEquals("H.264", Names.codec("video/avc"))
        assertEquals("AMR", Names.codec("audio/3gpp"))
        assertEquals("1.5 GB", Names.size(1_500_000_000))
    }
}
