// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Lang
import com.audiophileheaven.video.core.Said
import com.audiophileheaven.video.core.dec
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.tn
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.lib.Places
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Locale

class LangTest {
    @Before fun speak() = Files.speakEnglish()

    private fun phone(vararg tags: String) = Lang.match(tags.map(Locale::forLanguageTag))

    @Test fun theFirstOfThePhonesLanguagesThatWeHave() {
        // (English in Romania is English: only the language counts, never the country)
        assertEquals("en", phone("en-RO"))
        assertEquals("en", phone("en-RO", "ro-RO"))
        assertEquals("ro", phone("ro-RO", "en-US"))
        assertEquals("ro", phone("ro-MD"))
        assertEquals("de", phone("de-AT"))
        assertEquals("fr", phone("fr-CA", "en-CA"))
        assertEquals("es", phone("es-419"))
        assertEquals("pt-BR", phone("pt-PT"))
        assertEquals("the first is not there, the second is", "ja", phone("pl-PL", "ja-JP", "en-US"))
        assertEquals("none of them", "en", phone("pl-PL", "uk-UA"))
        assertEquals("en", phone())
    }

    @Test fun chineseByItsLetters() {
        assertEquals("zh-Hans", phone("zh-CN"))
        assertEquals("zh-Hans", phone("zh-SG"))
        assertEquals("zh-Hans", phone("zh"))
        for (c in listOf("zh-TW", "zh-HK", "zh-MO", "zh-Hant-CN", "yue-HK", "yue")) assertEquals(c, "zh-Hant", phone(c))
        assertEquals("the letters count more than the country", "zh-Hans", phone("zh-Hans-HK"))
    }

    @Test fun androidOffersTheSameLanguages() {
        val offered = Regex("android:name=\"([^\"]+)\"").findAll(File("src/main/res/xml/languages.xml").readText()).map { it.groupValues[1] }.toSet()
        assertEquals(Lang.OWN.map { it.first }.toSet(), offered)
    }

    /** What is there in a language has the places of the English, and its plural forms. What is missing is shown in English; a language that is given out misses nothing. */
    @Test fun everyLanguageHasEveryText() {
        val en = Files("en")
        val place = Regex("""%\d\$[sd]""")
        fun places(s: String) = place.findAll(s).map { it.value }.sorted().toList()
        for ((tag, _) in Lang.OWN) {
            if (tag == Lang.ENGLISH || !File("src/main/res/${Files.dir(tag)}/strings.xml").exists()) continue
            val f = Files(tag)
            assertEquals("$tag: missing", emptySet<String>(), en.one.keys - en.free - f.one.keys + (en.many.keys - f.many.keys))
            assertEquals("$tag: unknown", emptySet<String>(), f.one.keys - en.one.keys + (f.many.keys - en.many.keys))
            for ((n, s) in f.one) {
                assertEquals("$tag $n", places(en.one.getValue(n)), places(s))
                // (a lone per cent sign would end the app)
                assertTrue("$tag $n: %", !place.replace(s, "").replace("%%", "").contains('%'))
            }
            val forms = when (tag) { "ja", "ko", "zh-Hans", "zh-Hant" -> setOf("other"); "ro" -> setOf("one", "few", "other"); else -> setOf("one", "other") }
            for ((n, m) in f.many) {
                assertEquals("$tag $n", forms, m.keys)
                for (s in m.values) assertEquals("$tag $n", places(en.many.getValue(n).getValue("other")), places(s))
            }
        }
    }

    @Test fun aSentenceIsAFactUntilItIsShown() {
        val a = Said(R.string.motion_said_late, Said(R.string.motion_now_rate, 60))
        assertEquals("Smooth motion is too much for this film here: now at 60 pictures a second", "$a")
        assertEquals(a, Said(R.string.motion_said_late, Said(R.string.motion_now_rate, 60)))
        assertTrue(a != Said(R.string.motion_said_late, Said(R.string.motion_now_rate, 120)))
        // (another language from here on: the same sentence, its words anew; and for our log English still)
        Lang.now = object : com.audiophileheaven.video.core.Texts by Files("en") {
            override val tag = "de"
            override val locale: Locale = Locale.GERMAN
            override fun one(id: Int) = "<" + Lang.english.one(id) + ">"
        }
        assertEquals("<Smooth motion is too much for this film here: now <at 60 pictures a second>>", "$a")
        assertEquals("Smooth motion is too much for this film here: now at 60 pictures a second", Lang.inEnglish { "$a" })
        assertEquals("1,25", dec(1.25, 2))
        assertEquals("1.25", Lang.inEnglish { dec(1.25, 2) })
        assertEquals("<1,5 GB>", Names.size(1_500_000_000))
        assertEquals("23,976", Names.fps(23.976f))
    }

    @Test fun numbersAndFolders() {
        assertEquals("1 video", tn(R.plurals.videos, 1))
        assertEquals("1500 videos", tn(R.plurals.videos, 1500))
        assertEquals("4 minutes 36 seconds", Names.spoken(276_400))
        assertEquals("1 hour 1 second", Names.spoken(3_601_000))
        assertEquals("0 seconds", Names.spoken(0))
        assertEquals("100 %", t(R.string.percent, 100))
        assertEquals("Movies/x", Places.shown("Movies/x"))
        assertEquals("SD card/Films", Places.shown(Places.CARD + "/Films"))
        assertEquals("Phone storage", Places.shown(Places.PHONE))
        assertEquals("Videos", Places.shown(Places.VIDEOS))
    }
}
