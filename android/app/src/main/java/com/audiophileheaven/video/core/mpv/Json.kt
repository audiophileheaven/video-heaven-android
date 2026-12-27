// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.mpv

/** mpv's lists (tracks, chapters) as it writes them. A small reader of our own, so it runs in plain tests too. */
internal object Json {
    /** Maps, lists, String, Double, Boolean or null; null as well for what is no JSON. */
    fun read(s: String): Any? = runCatching { P(s).run { value().also { skip(); require(i == s.length) } } }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    fun rows(s: String): List<Map<String, Any?>> = (read(s) as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty() as List<Map<String, Any?>>

    private class P(val s: String) {
        var i = 0

        fun skip() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun take(c: Char): Boolean {
            skip()
            return (i < s.length && s[i] == c).also { if (it) i++ }
        }

        fun value(depth: Int = 0): Any? {
            require(depth < 32)
            skip()
            return when (val c = s[i]) {
                '{' -> {
                    i++
                    val m = LinkedHashMap<String, Any?>()
                    if (take('}')) return m
                    do {
                        skip()
                        val k = text()
                        require(take(':'))
                        m[k] = value(depth + 1)
                    } while (take(','))
                    require(take('}'))
                    m
                }
                '[' -> {
                    i++
                    val l = ArrayList<Any?>()
                    if (take(']')) return l
                    do l.add(value(depth + 1)) while (take(','))
                    require(take(']'))
                    l
                }
                '"' -> text()
                't', 'f', 'n' -> listOf("true" to true, "false" to false, "null" to null).first { s.startsWith(it.first, i) }.let { i += it.first.length; it.second }
                else -> {
                    require(c == '-' || c.isDigit())
                    val from = i
                    while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
                    s.substring(from, i).toDouble()
                }
            }
        }

        private fun text(): String {
            require(s[i] == '"')
            i++
            val b = StringBuilder()
            while (true) {
                val c = s[i++]
                if (c == '"') return b.toString()
                if (c != '\\') {
                    b.append(c)
                    continue
                }
                when (val e = s[i++]) {
                    'n' -> b.append('\n')
                    't' -> b.append('\t')
                    'r' -> b.append('\r')
                    'b' -> b.append('\b')
                    'f' -> b.append('\u000C')
                    'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> b.append(e)
                }
            }
        }
    }
}
