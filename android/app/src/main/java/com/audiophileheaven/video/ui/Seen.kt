// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.TextLayoutResult
import com.audiophileheaven.video.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Which of the pages lying over each other something belongs to (the library, the film, the settings). */
val LocalSheet = compositionLocalOf { "" }

/**
 * Test builds only: where every text stands, how its lines break and how much of it is seen, for the program that looks at all pages in all languages. The app that
 * is given out keeps nothing of this.
 */
object Seen {
    class One(val sheet: String) {
        var text = ""
        /** A text nobody sees, which only keeps the room for the longest there can be. */
        var ghost = false
        /** What a screen reader says of something that can be touched. */
        var said = false
        var at: LayoutCoordinates? = null
        var laid: TextLayoutResult? = null
    }

    private val all: MutableSet<One> = ConcurrentHashMap.newKeySet()
    /** The texts asked for since the last [forget]: the words as they came out, and the names of the texts they are. */
    private val asked = ConcurrentHashMap<String, String>()

    fun forget() = asked.clear()

    fun ask(name: String, words: String) {
        asked[name + "\u0000" + words] = words
    }

    @Composable
    fun mark(): One? {
        if (!BuildConfig.DEBUG) return null
        val sheet = LocalSheet.current
        val o = remember(sheet) { One(sheet) }
        DisposableEffect(o) {
            all += o
            onDispose { all -= o }
        }
        return o
    }

    fun Modifier.seen(o: One?): Modifier = if (o == null) this else onGloballyPositioned { o.at = it }

    /** [sheet]: the page that lies on top now; [panel]: where the open panel is. Everything in the window's pixels. Main thread. */
    fun told(sheet: String, panel: Rect? = null): String {
        val list = JSONArray()
        for (o in all.filter { it.sheet == sheet }) {
            val at = o.at?.takeIf { it.isAttached } ?: continue
            val p = at.positionInWindow()
            val whole = Rect(p.x, p.y, p.x + at.size.width, p.y + at.size.height)
            val j = JSONObject().put("text", o.text).put("ghost", o.ghost).put("said", o.said).put("box", ints(whole)).put("seen", ints(at.boundsInWindow()))
            o.laid?.let { r ->
                val lines = JSONArray()
                for (i in 0 until r.lineCount) lines.put(o.text.substring(r.getLineStart(i).coerceAtMost(o.text.length), r.getLineEnd(i, true).coerceIn(r.getLineStart(i).coerceAtMost(o.text.length), o.text.length)))
                j.put("lines", lines).put("dots", (0 until r.lineCount).any(r::isLineEllipsized)).put("over", r.didOverflowWidth || r.didOverflowHeight)
                // (what the words need: where a word is wider than its room it breaks in its middle)
                j.put("needs", kotlin.math.ceil(r.multiParagraph.intrinsics.minIntrinsicWidth).toInt()).put("size", r.layoutInput.style.fontSize.value.toDouble()).put("most", r.layoutInput.maxLines)
                j.put("right", kotlin.math.ceil((0 until r.lineCount).maxOfOrNull { r.getLineRight(it) } ?: 0f).toInt())
            }
            list.put(j)
        }
        val names = JSONArray()
        for ((k, v) in asked) names.put(JSONArray().put(k.substringBefore('\u0000')).put(v))
        return JSONObject().put("sheet", sheet).put("panel", panel?.let(::ints) ?: JSONObject.NULL).put("texts", list).put("asked", names).toString()
    }

    private fun ints(r: Rect) = JSONArray(listOf(r.left, r.top, r.right, r.bottom).map { Math.round(it) })
}
