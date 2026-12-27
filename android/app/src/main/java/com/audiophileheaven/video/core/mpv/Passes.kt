// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.mpv

/** What one new picture costs the graphics chip, step by step, by mpv's own clocks ("vo-passes"). */
internal class Passes(val all: List<Pass>) {
    class Pass(val what: String, val ms: Float, val peak: Float)

    val ms get() = all.sumOf { it.ms.toDouble() }.toFloat()
    val peak get() = all.sumOf { it.peak.toDouble() }.toFloat()

    /** "gradients 0.4, Detail 3.1 (8 passes: 0.4 0.5 …), enlarging 0.3, the rest 0.2" */
    fun words(): String = all.groupBy { it.what }.entries.sortedBy { ORDER.indexOf(it.key) }.joinToString(", ") { (what, l) ->
        "$what ${f(l.sumOf { it.ms.toDouble() })}" + if (l.size > 1 && what != REST) " (${l.size} passes: ${l.joinToString(" ") { f(it.ms.toDouble()) }})" else ""
    }

    private fun f(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)

    companion object {
        private const val REST = "the rest"
        private val ORDER = listOf("gradients", "Detail", "Drawn", "enlarging", REST)

        /** [json]: mpv's whole answer; it gives no parts of it. Null when this chip has no clocks. */
        fun read(json: String): Passes? {
            @Suppress("UNCHECKED_CAST")
            val fresh = ((Json.read(json) as? Map<*, *>)?.get("fresh") as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return null
            val l = fresh.map { p ->
                val d = p["desc"] as? String ?: ""
                fun ms(k: String) = ((p[k] as? Double) ?: 0.0).toFloat() / 1e6f
                Pass(
                    when {
                        d.startsWith("debanding") -> "gradients"
                        "ArtCNN" in d -> "Detail"
                        "Anime4K" in d -> "Drawn"
                        d.startsWith("scale=") -> "enlarging"
                        else -> REST
                    },
                    ms("avg"), ms("peak"),
                )
            }
            return Passes(l).takeIf { it.ms > 0 }
        }
    }
}
