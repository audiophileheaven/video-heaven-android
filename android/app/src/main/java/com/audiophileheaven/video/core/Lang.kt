// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** Where the words come from: the app's text files (res/values…/strings.xml) in one language. A test reads the same files without a phone. */
interface Texts {
    /** One of [Lang.OWN]. */
    val tag: String
    val locale: Locale
    fun one(id: Int): String
    fun many(id: Int, n: Int): String
}

/** The languages the app speaks, and the one it speaks now. */
object Lang {
    const val ENGLISH = "en"

    /** Each by its own name, as the settings show them. English is the source of all: what another one lacks is shown in it. */
    val OWN = listOf(
        "de" to "Deutsch", ENGLISH to "English", "es" to "Español", "fr" to "Français", "it" to "Italiano", "pt-BR" to "Português (Brasil)", "ro" to "Română",
        "ja" to "日本語", "ko" to "한국어", "zh-Hans" to "简体中文", "zh-Hant" to "繁體中文",
    )

    /**
     * What the app speaks on a phone that speaks [wanted], best first: the first of them that we have, else English. Only the language counts, never the country
     * ("en-RO" is English); for Chinese its letters, and the country only where nobody says which letters.
     */
    fun match(wanted: List<Locale>): String {
        for (w in wanted) {
            val have = if (w.language == "zh" || w.language == "yue") {
                val old = when (w.script) {
                    "Hant" -> true
                    "Hans" -> false
                    else -> w.language == "yue" || w.country in setOf("TW", "HK", "MO")
                }
                if (old) "zh-Hant" else "zh-Hans"
            } else OWN.firstOrNull { it.first.substringBefore('-') == w.language }?.first
            if (have != null) return have
        }
        return ENGLISH
    }

    fun nameOf(tag: String) = OWN.firstOrNull { it.first == tag }?.second ?: tag

    /** The texts in use. Whoever reads them while drawing is drawn anew when the language changes: so words are asked for then, and never kept. */
    var now: Texts by mutableStateOf(Nothing)

    /** For what we read ourselves: the log, the page with the numbers. */
    @Volatile var english: Texts = Nothing

    private val plain = ThreadLocal<Boolean>()

    /** Test builds: told of every text that is asked for, and the words that came. */
    @Volatile var onAsked: ((id: Int, words: String) -> Unit)? = null

    /** Everything that [f] says, in English. */
    fun <T> inEnglish(f: () -> T): T {
        val before = plain.get()
        plain.set(true)
        try {
            return f()
        } finally {
            plain.set(before)
        }
    }

    internal val at: Texts get() = if (plain.get() == true) english else now

    /** The language the numbers are written in: 1.5 or 1,5. */
    val locale: Locale get() = at.locale

    private object Nothing : Texts {
        override val tag = ENGLISH
        override val locale: Locale = Locale.ENGLISH
        override fun one(id: Int) = ""
        override fun many(id: Int, n: Int) = ""
    }
}

/** A text in the language in use, with what stands in its [places]. */
fun t(id: Int, vararg places: Any): String = Lang.at.let { String.format(it.locale, it.one(id), *places) }.also { Lang.onAsked?.invoke(id, it) }

/** The same with a number, which comes first: each language has its own forms ("1 video", "3 videos"). */
fun tn(id: Int, n: Int, vararg more: Any): String = Lang.at.let { String.format(it.locale, it.many(id, n), n, *more) }.also { Lang.onAsked?.invoke(id, it) }

/** A number with [digits] behind the point, or behind the comma. */
fun dec(v: Double, digits: Int): String = String.format(Lang.locale, "%.${digits}f", v)

/** Several words as a list in one line. */
fun listed(words: List<String>): String = words.reduceOrNull { a, b -> t(com.audiophileheaven.video.R.string.list_and, a, b) }.orEmpty()

/**
 * One sentence as a fact: which text it is and what stands in its places (numbers, names, or a [Said] again). For whatever lives longer than a moment: its words
 * are made when it is shown, in the language in use then.
 */
class Said(val id: Int, vararg places: Any) {
    private val places = places.toList()

    override fun toString() = t(id, *places.toTypedArray())
    override fun equals(other: Any?) = other is Said && other.id == id && other.places == places
    override fun hashCode() = id * 31 + places.hashCode()
}
