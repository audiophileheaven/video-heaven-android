// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The desktop player's own icons (`ui/player.slint`, component Icon): a 24-unit grid, one stroked path and one filled
 * path, 1.7 strokes with round ends. [solid] fills are stroked too, which rounds their corners.
 */
enum class Ic(private val stroke: String = "", private val fill: String = "", val solid: Boolean = false) {
    PLAY(fill = "M 9.12 6.71 L 17.83 12 L 9.12 17.29 Z", solid = true),
    PAUSE(fill = "M 8.35 6.35 L 9.65 6.35 L 9.65 17.65 L 8.35 17.65 Z M 14.35 6.35 L 15.65 6.35 L 15.65 17.65 L 14.35 17.65 Z", solid = true),
    PREV("M 6 5.5 L 6 18.5", "M 18 6 L 9 12 L 18 18 Z", true),
    NEXT("M 18 5.5 L 18 18.5", "M 6 6 L 15 12 L 6 18 Z", true),
    VOLUME("M 4 9.5 L 7.5 9.5 L 12 6 L 12 18 L 7.5 14.5 L 4 14.5 Z M 15.8 9.2 A 4 4 0 0 1 15.8 14.8 M 18.3 6.7 A 7.5 7.5 0 0 1 18.3 17.3"),
    MUTED("M 4 9.5 L 7.5 9.5 L 12 6 L 12 18 L 7.5 14.5 L 4 14.5 Z M 15.5 9.5 L 20.5 14.5 M 20.5 9.5 L 15.5 14.5"),
    SUBS("M 6 6 L 18 6 A 2 2 0 0 1 20 8 L 20 16 A 2 2 0 0 1 18 18 L 6 18 A 2 2 0 0 1 4 16 L 4 8 A 2 2 0 0 1 6 6 Z M 7 12.5 L 10.5 12.5 M 12.5 12.5 L 17 12.5 M 7 15 L 14 15"),
    PICTURE("M 12 4 A 8 8 0 1 1 12 20 A 8 8 0 1 1 12 4 Z M 12 7.6 A 4.4 4.4 0 0 0 12 16.4", "M 12 7.6 A 4.4 4.4 0 0 1 12 16.4 Z"),
    SOUND("M 5 10 L 5 14 M 8.5 7.5 L 8.5 16.5 M 12 5 L 12 19 M 15.5 8 L 15.5 16 M 19 10 L 19 14"),
    FULL("M 4.5 9 L 4.5 4.5 L 9 4.5 M 15 4.5 L 19.5 4.5 L 19.5 9 M 19.5 15 L 19.5 19.5 L 15 19.5 M 9 19.5 L 4.5 19.5 L 4.5 15"),
    UNFULL("M 9 4.5 L 9 9 L 4.5 9 M 15 4.5 L 15 9 L 19.5 9 M 19.5 15 L 15 15 L 15 19.5 M 9 19.5 L 9 15 L 4.5 15"),
    FOLDER("M 3.5 7 L 9.5 7 L 11.5 9 L 20.5 9 L 20.5 19 L 3.5 19 Z"),
    CLOSE("M 6.5 6.5 L 17.5 17.5 M 17.5 6.5 L 6.5 17.5"),
    SHUFFLE("M 4 7 L 7.5 7 C 11.5 7 12.5 17 16.5 17 L 20 17 M 4 17 L 7.5 17 C 9.1 17 10.2 15.4 11.1 13.6 M 13 10.4 C 13.9 8.6 15 7 16.5 7 L 20 7 M 17.5 4.5 L 20 7 L 17.5 9.5 M 17.5 14.5 L 20 17 L 17.5 19.5"),
    REPEAT("M 5 11 L 5 9 A 3 3 0 0 1 8 6 L 19 6 M 16 3 L 19 6 L 16 9 M 19 13 L 19 15 A 3 3 0 0 1 16 18 L 5 18 M 8 21 L 5 18 L 8 15"),
    TICK("M 5.5 12.5 L 9.5 16.5 L 18.5 7.5"),
    PLAYLIST("M 4 6.5 L 20 6.5 M 4 12 L 12 12 M 4 17.5 L 12 17.5 M 15.5 11 L 15.5 18.5 L 21 14.75 Z"),
    MORE(fill = "M 4.9 12 A 1.6 1.6 0 1 1 8.1 12 A 1.6 1.6 0 1 1 4.9 12 Z M 10.4 12 A 1.6 1.6 0 1 1 13.6 12 A 1.6 1.6 0 1 1 10.4 12 Z M 15.9 12 A 1.6 1.6 0 1 1 19.1 12 A 1.6 1.6 0 1 1 15.9 12 Z"),
    /** The open book of the desktop's chapters frames, drawn on the same grid. */
    CHAPTERS("M 12 7 C 10 5.4 7 5.2 4 5.6 L 4 17.6 C 7 17.2 10 17.4 12 19 C 14 17.4 17 17.2 20 17.6 L 20 5.6 C 17 5.2 14 5.4 12 7 Z M 12 7 L 12 19"),
    // the phone's own few, on the same grid and stroke
    BACK("M 14.5 6 L 8.5 12 L 14.5 18"),
    RIGHT("M 9.5 6 L 15.5 12 L 9.5 18"),
    SEARCH("M 4.5 10.8 A 6.3 6.3 0 1 1 17.1 10.8 A 6.3 6.3 0 1 1 4.5 10.8 Z M 15.4 15.4 L 20 20"),
    SETTINGS("M 4 7 L 12.4 7 M 16.6 7 L 20 7 M 4 17 L 7.4 17 M 11.6 17 L 20 17 M 12.4 7 A 2.1 2.1 0 1 1 16.6 7 A 2.1 2.1 0 1 1 12.4 7 Z M 7.4 17 A 2.1 2.1 0 1 1 11.6 17 A 2.1 2.1 0 1 1 7.4 17 Z"),
    /** Turn the picture: a phone lying down with the arrow of the turn. */
    TURN("M 4.6 12.5 L 19.4 12.5 A 1.6 1.6 0 0 1 21 14.1 L 21 18.4 A 1.6 1.6 0 0 1 19.4 20 L 4.6 20 A 1.6 1.6 0 0 1 3 18.4 L 3 14.1 A 1.6 1.6 0 0 1 4.6 12.5 Z M 6 9 A 7.5 7.5 0 0 1 18.4 6.6 M 18.8 3 L 18.8 7 L 14.8 7"),
    /** The language: a globe. */
    GLOBE("M 12 3.8 A 8.2 8.2 0 1 1 12 20.2 A 8.2 8.2 0 1 1 12 3.8 Z M 12 3.8 C 7.4 8.4 7.4 15.6 12 20.2 C 16.6 15.6 16.6 8.4 12 3.8 Z M 3.8 12 L 20.2 12"),
    LOCK("M 7 11 L 17 11 A 1.8 1.8 0 0 1 18.8 12.8 L 18.8 18.2 A 1.8 1.8 0 0 1 17 20 L 7 20 A 1.8 1.8 0 0 1 5.2 18.2 L 5.2 12.8 A 1.8 1.8 0 0 1 7 11 Z M 8.4 11 L 8.4 7.8 A 3.6 3.6 0 0 1 15.6 7.8 L 15.6 11"),
    SUN("M 8 12 A 4 4 0 1 1 16 12 A 4 4 0 1 1 8 12 Z M 12 3.6 L 12 5.4 M 12 18.6 L 12 20.4 M 3.6 12 L 5.4 12 M 18.6 12 L 20.4 12 M 6.1 6.1 L 7.3 7.3 M 16.7 16.7 L 17.9 17.9 M 17.9 6.1 L 16.7 7.3 M 7.3 16.7 L 6.1 17.9"),
    ;

    val line: Path? by lazy { stroke.ifEmpty { null }?.let { PathParser().parsePathString(it).toPath() } }
    val body: Path? by lazy { fill.ifEmpty { null }?.let { PathParser().parsePathString(it).toPath() } }
}

private val pen = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)

fun DrawScope.drawIcon(icon: Ic, color: Color, side: Float = size.minDimension, scale: Float = 1f) {
    val k = side / 24f * scale
    withTransform({
        translate(size.width / 2f, size.height / 2f)
        scale(k, k, Offset.Zero)
        translate(-12f, -12f)
    }) {
        icon.line?.let { drawPath(it, color, style = pen) }
        icon.body?.let {
            drawPath(it, color)
            if (icon.solid) drawPath(it, color, style = pen)
        }
    }
}

@Composable
fun Icon(icon: Ic, color: Color, size: Dp = 24.dp, modifier: Modifier = Modifier) = Canvas(modifier.size(size)) { drawIcon(icon, color) }
