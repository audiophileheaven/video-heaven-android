// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.audiophileheaven.video.core.Said
import com.audiophileheaven.video.ui.LocalSheet
import com.audiophileheaven.video.ui.PanelRow
import com.audiophileheaven.video.ui.Seen
import com.audiophileheaven.video.ui.Tok
import com.audiophileheaven.video.ui.Txt
import com.audiophileheaven.video.ui.Type

/**
 * Test builds only: texts that are rarely seen (a fault, a DAC, a slow phone), each in the room it has in earnest. [texts]: names with what stands in their places,
 * "usb_why_held;motion_late|120"; [as]: "hint" under a row of a panel, "card" on the information card, "row" as a row's own name.
 */
class Room : ComponentActivity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        show()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show()
    }

    private fun show() {
        val how = intent.getStringExtra("as") ?: "hint"
        val texts = intent.getStringExtra("texts").orEmpty().split(';').filter { it.isNotEmpty() }.map(::said)
        setContent {
            CompositionLocalProvider(LocalSheet provides "room") {
                // (a panel over the film is 352 dp wide, or as wide as an upright phone without its edges)
                val wide = minOf(352.dp, (resources.configuration.screenWidthDp - 24).dp)
                Column(Modifier.fillMaxSize().background(Tok.page).systemBarsPadding().verticalScroll(rememberScrollState()).padding(12.dp)) {
                    for (t in texts) when (how) {
                        "card" -> Row(Modifier.width(minOf(380.dp, wide + 28.dp)).padding(horizontal = 18.dp, vertical = 3.dp)) {
                            // (the names beside it are this wide in the language with the longest ones)
                            Txt("·", Type.meta, Tok.muted, Modifier.width(92.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)), maxLines = 1)
                            Txt("$t", Type.mono, Tok.soft, maxLines = 3)
                        }
                        "row" -> Column(Modifier.width(wide)) { PanelRow("$t") }
                        else -> Column(Modifier.width(wide)) { PanelRow("…", "$t", switch = true) }
                    }
                }
            }
        }
    }

    /** "name|a|b"; a place may hold another text: "sound_by_us|usb_form,48 kHz,24". */
    @android.annotation.SuppressLint("DiscouragedApi")
    private fun said(w: String, split: Char = '|'): Said = w.split(split).let { p ->
        Said(resources.getIdentifier(p[0], "string", packageName), *p.drop(1).map<String, Any> { a -> a.toIntOrNull() ?: if (split == '|' && a.contains('_')) said(a, ',') else a }.toTypedArray())
    }

    override fun dump(prefix: String, fd: java.io.FileDescriptor?, w: java.io.PrintWriter, args: Array<out String>?) {
        if (args?.contains("forget") == true) return Seen.forget()
        w.println("AHV-LOOK " + Seen.told("room"))
    }
}
