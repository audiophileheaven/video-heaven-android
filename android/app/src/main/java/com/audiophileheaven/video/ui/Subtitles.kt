// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.play.Player
import com.audiophileheaven.video.play.SubStyle
import com.audiophileheaven.video.subs.Cue
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Where plain-text subtitles sit: the desktop's `subs.rs`, with one rule more for a phone held upright. Pixels. */
object SubPlace {
    private const val BASE = 38f
    const val FONT = 44f
    private const val TWO_LINES = 1.7f * 1.25f

    /** The unit both sizes grow with: the screen's shorter side over 720. */
    fun unit(w: Float, h: Float) = min(w, h) / 720f

    /** Distance of the last line's foot from the screen's foot. */
    fun film(w: Float, h: Float, picture: Rect, size: Float): Float {
        val u = unit(w, h)
        val base = BASE * u
        val below = max(0f, h - picture.bottom)
        val low = 0.25f * base
        val two = TWO_LINES * size
        return when {
            below <= 1f -> base
            // upright: see [hang]
            hang(w, h, picture, size) >= 0f -> base
            // a wide film: in its black bar when two lines fit there, else wholly on the picture; never across its edge
            below >= two + low + 0.1f * base -> low
            else -> below + 0.6f * base
        }
    }

    /** Upright the picture is a band in the middle: how far above the screen's foot the words begin, right under it; else -1. */
    fun hang(w: Float, h: Float, picture: Rect, size: Float): Float {
        val base = BASE * unit(w, h)
        val below = max(0f, h - picture.bottom)
        return if (below > TWO_LINES * size * 1.6f + base) below - 0.35f * base else -1f
    }

    /** The foot's place for words that [hang] and are [tall]: never into the bar while it is there, nor off the screen. */
    fun foot(w: Float, h: Float, hang: Float, tall: Float, bar: Float, rise: Float): Float {
        val u = unit(w, h)
        return max(hang - tall, 0.4f * BASE * u + (bar + 0.1f * BASE * u) * rise)
    }

    /** How far they rise to clear the control bar. */
    fun lift(w: Float, h: Float, film: Float, bar: Float) = max(0f, bar + 0.5f * BASE * unit(w, h) - film)
}

/**
 * Subtitles for cores that do not draw them. [barTop] is the control bar's height from the foot, [rise] 0..1 how far it is in.
 * [room]: the width left of an open panel (the words move into it). [floor]: how high from the foot a panel reaches that they
 * have to clear. [shown]: 0 while a panel leaves no place for them. [covered]: that panel's place; lines with places of their own
 * stay where they are and are not drawn behind its glass.
 */
@Composable
fun Subtitles(player: Player, width: Float, height: Float, picture: Rect, barTop: Float, room: Float, floor: () -> Float, shown: () -> Float, covered: () -> Rect?, rise: () -> Float) {
    val core = player.core
    val state by core.look()
    val on = state.tracks.any { it.kind == TrackKind.SUBTITLE && it.selected }
    var cues by remember { mutableStateOf(emptyList<Cue>()) }
    LaunchedEffect(on, state.key, core) {
        cues = emptyList()
        if (!on) return@LaunchedEffect
        while (true) {
            cues = core.cues(core.positionMs() - player.subDelay())
            delay(25)
        }
    }
    if (cues.isEmpty()) return
    val chosen by player.settings.now.collectAsState()
    // (upright the line is short: a little smaller, so it breaks less)
    val size = SubPlace.FONT * SubPlace.unit(width, height) * chosen.subSize * (if (height > width * 1.2f) 0.84f else 1f)
    val film = SubPlace.film(width, height, picture, size)
    val lift = SubPlace.lift(width, height, film, barTop)
    val wide by androidx.compose.animation.core.animateFloatAsState(room, Motion.spring(Motion.TAP), label = "room")
    Box(Modifier.width(with(LocalDensity.current) { wide.toDp() }).fillMaxHeight().graphicsLayer { alpha = shown() }.clearAndSetSemantics { }) {
        val plain = cues.filter { it.own == null }
        val low = plain.filter { it.align <= 3 }
        val high = plain.filter { it.align > 3 }
        // upright the words hang from the picture's lower edge, all of them under it, however many lines; only a low bar pushes them up
        val hang = SubPlace.hang(width, height, picture, size)
        if (low.isNotEmpty()) Lines(low, size, chosen.subStyle, wide, Modifier.align(Alignment.BottomCenter).graphicsLayer {
            val f = floor()
            translationY = if (hang < 0f) -film - max(lift * rise(), SubPlace.lift(width, height, film, f))
            else -max(SubPlace.foot(width, height, hang, this.size.height, barTop, rise()), if (f > 1f) SubPlace.foot(width, height, hang, this.size.height, f, 1f) else 0f)
        })
        if (high.isNotEmpty()) Lines(high, size, chosen.subStyle, wide, Modifier.align(Alignment.TopCenter).graphicsLayer { translationY = max(picture.top, 0f) + 14.dp.toPx() })
    }
    val own = cues.filter { it.own != null }
    val hole = Modifier.drawWithContent {
        val r = covered()
        if (r == null) drawContent() else clipRect(r.left, r.top, r.right, r.bottom, androidx.compose.ui.graphics.ClipOp.Difference) { this@drawWithContent.drawContent() }
    }
    if (own.isNotEmpty()) Box(Modifier.fillMaxSize().then(hole).clearAndSetSemantics { }) { Placed(own, picture, chosen.subSize) }
}

@Composable
private fun Lines(cues: List<Cue>, px: Float, style: SubStyle, width: Float, modifier: Modifier) {
    val d = LocalDensity.current
    Box(modifier.padding(horizontal = with(d) { (width * 0.06f).toDp() })) {
        val text = buildAnnotatedString {
            cues.forEachIndexed { i, c ->
                if (i > 0) append('\n')
                for (r in c.runs) withStyle(SpanStyle(fontStyle = if (r.italic) FontStyle.Italic else null, fontWeight = if (r.bold) FontWeight(800) else null)) { append(r.text) }
            }
        }
        val fs: TextUnit = with(d) { px.toSp() }
        val base = TextStyle(fontFamily = Manrope, fontWeight = FontWeight(700), fontSize = fs, lineHeight = 1.25.em, letterSpacing = 0.008.em, textAlign = TextAlign.Center, color = Tok.text, lineBreak = LineBreak(LineBreak.Strategy.Balanced, LineBreak.Strictness.Default, LineBreak.WordBreak.Default))
        when (style) {
            // a soft dark halo, no hard edge
            SubStyle.SHADOW -> {
                BasicText(text, style = base.copy(color = Color.Black.copy(alpha = 0.28f), drawStyle = Stroke(px * 0.11f, join = StrokeJoin.Round)))
                BasicText(text, style = base.copy(shadow = Shadow(Color.Black.copy(alpha = 0.95f), blurRadius = px * 0.30f)))
                BasicText(text, style = base.copy(shadow = Shadow(Color.Black.copy(alpha = 0.85f), blurRadius = px * 0.16f)))
            }
            SubStyle.OUTLINE -> {
                BasicText(text, style = base.copy(color = Color(0xE6101114), drawStyle = Stroke(px * 0.09f, join = StrokeJoin.Round), shadow = Shadow(Color(0x66000000), androidx.compose.ui.geometry.Offset(0f, px * 0.03f), px * 0.05f)))
                BasicText(text, style = base)
            }
            SubStyle.BOX -> Box(Modifier.clip(RoundedCornerShape(with(d) { (px * 0.22f).toDp() })).background(Color(0xB8101114)).padding(horizontal = with(d) { (px * 0.36f).toDp() }, vertical = with(d) { (px * 0.10f).toDp() })) {
                BasicText(text, style = base)
            }
        }
    }
}

/** ASS lines at their own places, in their own sizes and colours, as plain text can show them. */
@Composable
private fun Placed(cues: List<Cue>, picture: Rect, scale: Float) {
    val d = LocalDensity.current
    val sorted = cues.sortedWith(compareBy({ it.own!!.layer }, { it.order }))
    Layout(content = {
        for (c in sorted) {
            val o = c.own!!
            val px = (o.size * picture.height * 0.82f * (if (c.x == null) scale else 1f)).coerceAtLeast(with(d) { 9.dp.toPx() })
            val text = buildAnnotatedString {
                for (r in c.runs) withStyle(SpanStyle(fontStyle = if (r.italic) FontStyle.Italic else null, fontWeight = FontWeight(if (r.bold) 800 else 600))) { append(r.text) }
            }
            val base = TextStyle(
                fontFamily = Manrope, fontSize = with(d) { px.toSp() }, lineHeight = 1.2.em, color = Color(o.color),
                textAlign = when (c.align % 3) { 1 -> TextAlign.Start; 0 -> TextAlign.End; else -> TextAlign.Center },
            )
            Box {
                BasicText(text, style = base.copy(color = Color.Black.copy(alpha = 0.8f), drawStyle = Stroke(px * 0.12f, join = StrokeJoin.Round)))
                BasicText(text, style = base)
            }
        }
    }) { measurables, c ->
        val most = (picture.width * 0.94f).roundToInt().coerceAtLeast(1)
        val placed = measurables.map { it.measure(Constraints(maxWidth = most)) }
        layout(c.maxWidth, c.maxHeight) {
            // lines without a place stack up from their edge, the first one nearest to it
            var foot = picture.bottom - picture.height * 0.045f
            var head = picture.top + picture.height * 0.045f
            placed.forEachIndexed { i, p ->
                val cue = sorted[i]
                val h = (cue.align - 1) % 3
                val v = (cue.align - 1) / 3
                val x: Float
                val y: Float
                if (cue.x != null && cue.y != null) {
                    x = picture.left + cue.x * picture.width - p.width * h / 2f
                    y = picture.top + cue.y * picture.height - p.height * (2 - v) / 2f
                } else {
                    x = when (h) { 0 -> picture.left + picture.width * 0.03f; 2 -> picture.right - picture.width * 0.03f - p.width; else -> picture.center.x - p.width / 2f }
                    when (v) {
                        0 -> { foot -= p.height; y = foot }
                        2 -> { y = head; head += p.height }
                        else -> y = picture.center.y - p.height / 2f
                    }
                }
                p.place(x.roundToInt(), y.roundToInt())
            }
        }
    }
}
