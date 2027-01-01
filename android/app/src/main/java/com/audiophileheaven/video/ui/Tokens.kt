// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.intl.LocaleList
import com.audiophileheaven.video.core.Lang
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.audiophileheaven.video.R

/** The desktop's tokens (`ui/tokens.slint`, dark column), with a page of true black for the phone's OLED. */
object Tok {
    val page = Color.Black
    val text = Color(0xFFF2F3F5)
    /** Unchosen names, icons at rest. */
    val soft = Color(0xFFC5CAD1)
    /** Hints, paths, counts. */
    val muted = Color(0xFF9EA6B0)
    /** The seek progress and one true state a screen; never decoration. */
    val gold = Color(0xFFFFD47A)
    /** Open or selected: the lighter surface's only meaning. */
    val sel = Color(0x1AFFFFFF)
    /** Where a control lives (a choice's track, a field). */
    val quiet = Color(0x0DFFFFFF)
    val fill = Color(0xD9F2F3F5)
    val track = Color(0x29FFFFFF)
    val line = Color(0x14FFFFFF)
    val ink = Color(0xFF14161A)
    /** The glass over the blurred picture: with what our graphics add below it (0.6), the desktop's 0.86. */
    val glass = Color(0xA614161A)
    /** The same panel where nothing can be blurred under it. */
    val glassPlain = Color(0xF214161A)
    /** An empty thumbnail. */
    val well = Color(0xFF121419)
    /** The page's own sheets (Settings, menus over the library). */
    val raised = Color(0xFF1A1D22)
    val press = Color(0x0AFFFFFF)
    val error = Color(0xFFE5484D)

    val panelRadius = 12.dp
    val chipRadius = 8.dp
}

@OptIn(ExperimentalTextApi::class)
private fun manrope(w: Int) = Font(R.font.manrope, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))

val Manrope = FontFamily(listOf(400, 500, 600, 700, 800).map(::manrope))

@OptIn(ExperimentalTextApi::class)
val Mono = FontFamily(Font(R.font.jetbrains_mono, FontWeight(450), variationSettings = FontVariation.Settings(FontVariation.weight(450))))

/** Tabular figures everywhere: a clock never dances. */
object Type {
    private fun s(size: Float, line: Float, w: Int, track: Float = 0f) = TextStyle(
        fontFamily = Manrope, fontFeatureSettings = "tnum, lnum", fontSize = size.sp, lineHeight = (size * line).sp,
        fontWeight = FontWeight(w), letterSpacing = track.em,
    )

    val screen = s(26f, 1.15f, 800, -0.025f)
    val section = s(17f, 1.2f, 800, -0.015f)
    /** A folder's path over its videos. */
    val path = s(14f, 1.3f, 700)
    val cell = s(14f, 1.3f, 600)
    val meta = s(12.5f, 1.3f, 600)
    val word = s(14f, 1.2f, 700)
    val body = s(14.5f, 1.45f, 500)
    /** On the glass. */
    val title = s(16f, 1.25f, 700)
    val time = s(14.5f, 1.2f, 600)
    val panel = s(17f, 1.2f, 800)
    val group = s(12.5f, 1.2f, 700)
    val row = s(15f, 1.3f, 700)
    val hint = s(13f, 1.35f, 500)
    val choice = s(13.5f, 1.2f, 700)
    val toast = s(14.5f, 1.3f, 600)
    val big = s(22f, 1.2f, 800, -0.01f)
    val mono = TextStyle(fontFamily = Mono, fontSize = 11.5.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum")
}

/** The letters of the language the app speaks: Japanese and Chinese write the same sign in different shapes, and the font chooses by this. English leaves it to the phone. */
fun TextStyle.spoken(): TextStyle = Lang.now.tag.let {
    when (it) {
        Lang.ENGLISH -> this
        // (no line begins with a sign that belongs to the one before it, and words stay whole where Android knows how: for Japanese from 13 on)
        "ja", "ko" -> copy(localeList = LocaleList(it), lineBreak = LineBreak(LineBreak.Strategy.HighQuality, LineBreak.Strictness.Strict, LineBreak.WordBreak.Phrase))
        "zh-Hans", "zh-Hant" -> copy(localeList = LocaleList(it), lineBreak = LineBreak(LineBreak.Strategy.HighQuality, LineBreak.Strictness.Strict, LineBreak.WordBreak.Default))
        else -> copy(localeList = LocaleList(it))
    }
}

@Composable
fun Txt(
    text: String, style: TextStyle, color: Color = Tok.text, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE,
    align: TextAlign = TextAlign.Unspecified, middle: Boolean = false,
) {
    val seen = Seen.mark()?.also { it.text = text; it.ghost = color.alpha < 0.01f }
    BasicText(
        text, with(Seen) { modifier.seen(seen) }, style.spoken().copy(color = color, textAlign = align),
        onTextLayout = if (seen == null) null else ({ seen.laid = it }),
        overflow = if (middle && maxLines == 1) TextOverflow.StartEllipsis else TextOverflow.Ellipsis, maxLines = maxLines,
    )
}
