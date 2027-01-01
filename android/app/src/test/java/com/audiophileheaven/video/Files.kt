// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Lang
import com.audiophileheaven.video.core.Texts
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The app's own text files (src/main/res/values…/strings.xml), read without a phone: the tests hold the words the app really says. */
class Files(override val tag: String) : Texts {
    override val locale: Locale = Locale.forLanguageTag(tag)
    val one = HashMap<String, String>()
    val many = HashMap<String, Map<String, String>>()
    /** The names of those that stay as they are in every language. */
    val free = HashSet<String>()

    init {
        val d = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/${dir(tag)}/strings.xml")).documentElement.childNodes
        for (i in 0 until d.length) {
            val e = d.item(i) as? Element ?: continue
            val name = e.getAttribute("name")
            if (e.tagName == "string") {
                one[name] = plain(e.textContent)
                if (e.getAttribute("translatable") == "false") free += name
            } else many[name] = e.getElementsByTagName("item").let { l -> (0 until l.length).associate { (l.item(it) as Element).getAttribute("quantity") to plain(l.item(it).textContent) } }
        }
    }

    override fun one(id: Int) = one.getValue(ONE.getValue(id))
    /** (Enough for English, which is what the tests speak.) */
    override fun many(id: Int, n: Int) = many.getValue(MANY.getValue(id)).let { if (n == 1) it.getValue("one") else it.getValue("other") }

    companion object {
        private fun names(c: Class<*>) = c.fields.associate { it.getInt(null) to it.name }
        private val ONE by lazy { names(R.string::class.java) }
        private val MANY by lazy { names(R.plurals::class.java) }

        fun dir(tag: String) = "values" + when (tag) { "en" -> ""; "pt-BR" -> "-pt-rBR"; "zh-Hans", "zh-Hant" -> "-b+" + tag.replace('-', '+'); else -> "-$tag" }

        /** As Android takes them out of the file: \' is ', \" is ". */
        private fun plain(s: String) = s.trim().replace(Regex("\\s*\n\\s*"), " ").replace(Regex("""\\(['"@?])"""), "$1").replace("\\n", "\n")

        /** For every test in which the app says something. */
        fun speakEnglish() {
            val e = Files("en")
            Lang.english = e
            Lang.now = e
        }
    }
}
