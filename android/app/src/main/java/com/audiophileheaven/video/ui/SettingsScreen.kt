// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.Lang
import com.audiophileheaven.video.lib.Places
import com.audiophileheaven.video.core.Clarity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.audiophileheaven.video.BuildConfig
import com.audiophileheaven.video.core.droid.Decoders
import com.audiophileheaven.video.play.Leaving
import com.audiophileheaven.video.play.Loud
import com.audiophileheaven.video.play.Player
import com.audiophileheaven.video.play.Resume
import com.audiophileheaven.video.play.SubStyle
import com.audiophileheaven.video.play.Engine
import com.audiophileheaven.video.play.Turning

/** Settings, and the pages one step behind it. */
private enum class Page(val title: Int) { MAIN(R.string.settings), LANGUAGE(R.string.set_language), NUMBERS(R.string.numbers_title), PRIVACY(R.string.set_privacy), LICENCES(R.string.set_licences) }

@Composable
fun SettingsScreen(player: Player, canWindow: Boolean, onBack: () -> Unit, onAddFolder: () -> Unit) {
    val c by player.settings.now.collectAsState()
    var at by remember { mutableStateOf(Page.MAIN) }
    var touches by remember { mutableStateOf(0) }
    androidx.activity.compose.BackHandler(at != Page.MAIN) { at = Page.MAIN }
    fun set(f: (com.audiophileheaven.video.play.Chosen) -> com.audiophileheaven.video.play.Chosen) = player.settings.change(f)
    Column(Modifier.fillMaxSize().background(Tok.page).windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            BarButton(Ic.BACK, t(R.string.back)) { if (at != Page.MAIN) at = Page.MAIN else onBack() }
            Txt(if (at == Page.LANGUAGE) languageWord() else t(at.title), Type.screen, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
        }
        val main = rememberScrollState()
        val page = androidx.compose.runtime.key(at) { rememberScrollState() }
        Box(Modifier.fillMaxSize().verticalScroll(if (at != Page.MAIN) page else main), contentAlignment = Alignment.TopCenter) {
            if (at == Page.LICENCES) Licences(player)
            else if (at == Page.PRIVACY) Privacy(player)
            else if (at == Page.NUMBERS) NumbersPage(player)
            else if (at == Page.LANGUAGE) Languages(player)
            else Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 32.dp)) {
                if (BuildConfig.TRIAL) {
                    PanelRow("This is a trial, for this phone only", "It stands beside Video Heaven and leaves that one alone. Smooth motion: in a film, More, Motion. Under it \"Trial: held at\" lets you compare. Please keep it to yourself: its source is not public yet.", fact = true)
                    PanelRow("The numbers of this phone", "Speed, heat and lost pictures of the films you watched here, to copy or to photograph", icon = Ic.RIGHT, onClick = { at = Page.NUMBERS })
                }
                // (first of all, with a sign that needs no words: whoever reads none of the others finds it)
                PanelRow(languageWord(), languageNow(player), icon = Ic.GLOBE, onClick = { at = Page.LANGUAGE })

                Group(t(R.string.set_playing))
                ChoiceRow(t(R.string.set_resume), Resume.entries.map { it.word }, c.resume.ordinal, t(R.string.set_resume_hint)) { i -> set { it.copy(resume = Resume.entries[i]) } }
                val steps = listOf(5, 10, 15, 30)
                ChoiceRow(t(R.string.set_double_tap), steps.map { t(R.string.seconds_short, "$it") }, steps.indexOf(c.step)) { i -> set { it.copy(step = steps[i]) } }
                ChoiceRow(t(R.string.set_turning), Turning.entries.map { it.word }, c.turning.ordinal, t(R.string.set_turning_hint)) { i -> set { it.copy(turning = Turning.entries[i]) } }

                Group(t(R.string.set_leaving))
                val leave = if (canWindow) Leaving.entries.toList() else Leaving.entries.filter { it != Leaving.WINDOW }
                ChoiceRow(t(R.string.set_leaving_video), leave.map { it.word }, leave.indexOf(c.leaving)) { i -> set { it.copy(leaving = leave[i]) } }
                PanelRow(t(R.string.set_screen_off), t(R.string.set_screen_off_hint), switch = c.soundWithScreenOff, onClick = { set { it.copy(soundWithScreenOff = !it.soundWithScreenOff) } })

                Group(t(R.string.subs_title))
                ChoiceRow(t(R.string.subs_size), SIZE_WORDS.map { t(it) }, SIZES.indexOfFirst { kotlin.math.abs(it - c.subSize) < 0.01f }) { i -> set { it.copy(subSize = SIZES[i]) } }
                ChoiceRow(t(R.string.subs_style), SubStyle.entries.map { it.word }, c.subStyle.ordinal) { i -> set { it.copy(subStyle = SubStyle.entries[i]) } }

                Group(t(R.string.more_picture))
                PanelRow(t(R.string.comb_title), t(R.string.set_comb_hint), switch = c.combLines, onClick = {
                    set { it.copy(combLines = !it.combLines) }
                    player.combs.again()
                })

                Group(t(R.string.set_folders))
                Txt(t(R.string.set_folders_hint), Type.hint, Tok.muted, Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                for (f in c.trees) PanelRow(treeName(player, f), t(R.string.set_folder_remove), icon = Ic.FOLDER, onClick = {
                    set { it.copy(trees = it.trees - f) }
                    player.library.refresh()
                })
                PanelRow(t(R.string.add_folder), t(R.string.set_folder_add_hint), icon = Ic.FOLDER, onClick = onAddFolder)
                PanelRow(t(R.string.set_forget), t(R.string.set_forget_hint), onClick = {
                    player.store.forgetPositions()
                    player.shortcuts.refresh(0)
                    player.say(t(R.string.say_places_forgotten))
                })

                Group(t(R.string.set_what_plays))
                if (player.own.there) Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp)) {
                    // (the phone music app's words)
                    BesideOrUnder(t(R.string.set_safe)) {
                        Stepper(decibels(c.safeDb.toDouble()), false, t(R.string.set_safe_spoken), { set { it.copy(safeDb = (it.safeDb - 2).coerceAtLeast(Loud.SAFE_MIN)) } }, { set { it.copy(safeDb = (it.safeDb + 2).coerceAtMost(Loud.SAFE_MAX)) } }, R.string.sound_lower, R.string.sound_higher, null)
                    }
                    Txt(t(R.string.set_safe_hint), Type.hint, Tok.muted, Modifier.padding(top = 6.dp, bottom = 10.dp))
                }
                if (player.hasMpv) ChoiceRow(
                    t(R.string.set_core), Engine.entries.map { it.word }, c.engine.ordinal, t(R.string.sentences, t(R.string.set_core_hint), t(if (player.core.name == "mpv") R.string.set_core_mpv else R.string.set_core_android)),
                ) { i -> set { it.copy(engine = Engine.entries[i]) } }
                else PanelRow(t(R.string.set_core), t(R.string.set_core_only), fact = true)
                ChoiceRow(t(R.string.set_decoder), listOf(t(R.string.decoder_automatic), t(R.string.decoder_hardware), t(R.string.decoder_software)), c.decoder.ordinal, t(R.string.set_decoder_hint)) { i -> set { it.copy(decoder = Decoders.Prefer.entries[i]) } }

                Group(t(R.string.set_about))
                // (five touches: what playing costs on this phone, for whoever sets the limits)
                PanelRow(if (BuildConfig.TRIAL) "Video Heaven trial" else "Audiophile Heaven Video Player", t(R.string.set_version, BuildConfig.VERSION_NAME), onClick = {
                    if (++touches >= 5) {
                        touches = 0
                        at = Page.NUMBERS
                    }
                })
                PanelRow(t(R.string.set_privacy), t(R.string.set_privacy_hint), onClick = { at = Page.PRIVACY })
                PanelRow(t(R.string.set_licences), t(R.string.set_licences_hint), onClick = { at = Page.LICENCES })
            }
        }
    }
}

@Composable
private fun Group(name: String) = Txt(name, Type.section, modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 26.dp, bottom = 6.dp).semantics { heading() })

/** "Sprache · Language": whoever cannot read the one finds the other. */
private fun languageWord(): String {
    val here = t(R.string.set_language)
    val english = Lang.inEnglish { t(R.string.set_language) }
    return if (here == english) here else "$here · $english"
}

@Composable
private fun languageNow(player: Player): String {
    val chosen by player.language.chosen.collectAsState()
    val phone by player.language.phone.collectAsState()
    return if (chosen.isEmpty()) t(R.string.set_language_phone, Lang.nameOf(phone)) else Lang.nameOf(chosen)
}

/** As the phone first, then each by its own name. A touch, and every word is another one; whatever plays goes on. */
@Composable
private fun Languages(player: Player) {
    val chosen by player.language.chosen.collectAsState()
    val phone by player.language.phone.collectAsState()
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        PanelRow(t(R.string.set_language_phone, Lang.nameOf(phone)), on = chosen.isEmpty()) { player.language.choose("") }
        Hairline()
        for ((tag, name) in Lang.OWN) PanelRow(name, on = chosen == tag) { player.language.choose(tag) }
    }
}

private fun treeName(player: Player, tree: String): String {
    val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(tree)) }.getOrDefault(tree)
    val v = id.substringBefore(':', "")
    val rest = id.substringAfter(':', id)
    return if (v == "primary") rest.ifEmpty { t(R.string.place_phone) } else Places.shown(player.library.shown("/storage/$v/$rest"))
}

/** What playing costs on this phone. Text on purpose: it is made to be copied. */
@Composable
private fun NumbersPage(player: Player) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { text = player.numbers.text(); kotlinx.coroutines.delay(2_000) } }
    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        PanelRow(t(R.string.numbers_copy), t(if (copied) R.string.numbers_copied else R.string.numbers_copy_hint), onClick = {
            val c = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            c.setPrimaryClip(android.content.ClipData.newPlainText("Video player numbers", player.numbers.text()))
            copied = true
        })
        PanelRow(t(R.string.numbers_anew), t(R.string.numbers_anew_hint), onClick = {
            player.numbers.forget()
            text = player.numbers.text()
            copied = false
        })
        Txt(text, Type.mono, Tok.soft, Modifier.padding(14.dp))
    }
}

/** A few true sentences, and the way to the whole policy: Google Play asks for its link inside the app. */
@Composable
private fun Privacy(player: Player) {
    val context = LocalContext.current
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        Paragraph(t(R.string.privacy_1))
        Paragraph(t(R.string.privacy_2))
        Paragraph(t(R.string.privacy_3))
        PanelRow(t(R.string.privacy_all), t(R.string.in_browser, Public.PRIVACY.substringAfter("//www.")), icon = Ic.RIGHT, onClick = { browse(context, player, Public.PRIVACY) })
    }
}

private fun browse(context: android.content.Context, player: Player, address: String) = try {
    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(address)))
} catch (e: android.content.ActivityNotFoundException) {
    player.say(t(R.string.say_no_browser))
}

/** A paragraph to read, which can be marked and copied. */
@Composable
private fun Paragraph(text: String) = androidx.compose.foundation.text.selection.SelectionContainer { Txt(text, Type.body, Tok.soft, Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) }

@Composable
private fun Licences(player: Player) {
    val context = LocalContext.current
    // (the part, its licence, the file with all of it. Names of licences are names: they stay as they are in every language)
    val parts = listOfNotNull(
        Triple("Audiophile Heaven Video Player", t(R.string.lic_gpl_row, "© 2026 Audiophile Heaven"), "gpl-3.0.txt"),
        // (not in a build without it: native/motion)
        if (BuildConfig.MOTION) Triple(t(R.string.lic_motion_name), t(R.string.lic_motion), "gpl-3.0.txt") else null,
        Triple(t(R.string.lic_kotlin), "Apache License 2.0", "apache-2.0.txt"),
        Triple("FFmpeg, mpv, libplacebo, FriBidi", t(R.string.lic_lgpl_row), "lgpl-2.1.txt"),
        Triple(t(R.string.lic_usb_name), t(R.string.lic_usb), "sound-engine.txt"),
        Triple(t(R.string.lic_look, "ArtCNN", Clarity.DETAIL.word), t(R.string.lic_look_mit, "© João Chrisóstomo"), "artcnn.txt"),
        Triple(t(R.string.lic_look, "Anime4K", Clarity.DRAWN.word), t(R.string.lic_look_mit, "© bloc97"), "anime4k.txt"),
        Triple("libass", "ISC License", "libass.txt"),
        Triple("dav1d", "BSD 2-Clause License", "dav1d.txt"),
        Triple("FreeType", "The FreeType License. Portions of this software are copyright © The FreeType Project (www.freetype.org). All rights reserved", "freetype.txt"),
        Triple("HarfBuzz", t(R.string.lic_style), "harfbuzz.txt"),
        Triple("Fontconfig", t(R.string.lic_style), "fontconfig.txt"),
        Triple("libunibreak", "zlib License", "libunibreak.txt"),
        Triple("libxml2", "MIT License", "libxml2.txt"),
        Triple("Manrope", "SIL Open Font License 1.1", "manrope-OFL.txt"),
        Triple("JetBrains Mono", "SIL Open Font License 1.1", "jetbrains-mono-OFL.txt"),
    )
    val whole = remember { parts.map { p -> p.third }.distinct().associateWith { f -> runCatching { context.assets.open("licenses/$f").bufferedReader().readText() }.getOrDefault("") } }
    var open by remember { mutableStateOf(-1) }
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        // (the app's own licence, DECISIONS D7; the name and the logo are kept out of it as section 7e of the GPL allows)
        Paragraph(t(R.string.lic_app))
        // (what the LGPL 2.1 asks for in its section 6: the notice, the right to change and to look inside, their copyright beside ours, and the written offer of 6c)
        Paragraph(t(R.string.lic_lgpl))
        Paragraph(t(R.string.lic_offer, Public.MAIL, BuildConfig.VERSION_NAME))
        if (Public.SOURCE.isNotEmpty()) PanelRow(t(R.string.lic_source), t(R.string.in_browser, Public.SOURCE.substringAfter("//")), icon = Ic.RIGHT, onClick = { browse(context, player, Public.SOURCE) })
        // (their copyright lines, letter for letter as they ask)
        Paragraph("© 2000-2026 the FFmpeg developers. © 2000-2026 mpv/MPlayer/mplayer2 projects. libplacebo © Niklas Haas and others. FriBidi © Dov Grobgeld, Behdad Esfahbod, Sharif FarsiWeb, Inc. and others.")
        Paragraph(t(R.string.lic_dolby))
        parts.forEachIndexed { i, (name, licence, file) ->
            PanelRow(name, licence, onClick = { open = if (open == i) -1 else i })
            // (a long one in pieces: one text of 30 KB takes a phone too long to lay out)
            if (open == i) for (part in whole[file].orEmpty().lines().chunked(60)) Txt(part.joinToString("\n"), Type.mono, Tok.soft, Modifier.padding(horizontal = 14.dp))
        }
    }
}
