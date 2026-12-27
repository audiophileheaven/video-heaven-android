// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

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
private enum class Page(val title: String) { MAIN("Settings"), NUMBERS("Numbers"), PRIVACY("Privacy Policy"), LICENCES("Licences") }

@Composable
fun SettingsScreen(player: Player, canWindow: Boolean, onBack: () -> Unit, onAddFolder: () -> Unit) {
    val c by player.settings.now.collectAsState()
    var at by remember { mutableStateOf(Page.MAIN) }
    var touches by remember { mutableStateOf(0) }
    androidx.activity.compose.BackHandler(at != Page.MAIN) { at = Page.MAIN }
    fun set(f: (com.audiophileheaven.video.play.Chosen) -> com.audiophileheaven.video.play.Chosen) = player.settings.change(f)
    Column(Modifier.fillMaxSize().background(Tok.page).windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            BarButton(Ic.BACK, "Back") { if (at != Page.MAIN) at = Page.MAIN else onBack() }
            Txt(at.title, Type.screen, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
        }
        val main = rememberScrollState()
        val page = androidx.compose.runtime.key(at) { rememberScrollState() }
        Box(Modifier.fillMaxSize().verticalScroll(if (at != Page.MAIN) page else main), contentAlignment = Alignment.TopCenter) {
            if (at == Page.LICENCES) Licences(player)
            else if (at == Page.PRIVACY) Privacy(player)
            else if (at == Page.NUMBERS) NumbersPage(player)
            else Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 32.dp)) {
                if (BuildConfig.TRIAL) {
                    PanelRow("This is a trial, for this phone only", "It stands beside Video Heaven and leaves that one alone. Smooth motion is off until you choose it: in a film, More, Motion. Please keep it to yourself: its source is not public yet.", fact = true)
                    PanelRow("The numbers of this phone", "Speed, heat and lost pictures of the films you watched here, to copy or to photograph", icon = Ic.RIGHT, onClick = { at = Page.NUMBERS })
                }
                Group("Playing")
                ChoiceRow("Take up where you left off", Resume.entries.map { it.word }, c.resume.ordinal, "Long videos: 20 minutes and more. Continue Watching always does.") { i -> set { it.copy(resume = Resume.entries[i]) } }
                val steps = listOf(5, 10, 15, 30)
                ChoiceRow("Double tap at the side", steps.map { "$it s" }, steps.indexOf(c.step)) { i -> set { it.copy(step = steps[i]) } }
                ChoiceRow("The screen turns", Turning.entries.map { it.word }, c.turning.ordinal, "As the video: a wide video lies down, a tall one stands. The bar's last key turns it by hand.") { i -> set { it.copy(turning = Turning.entries[i]) } }

                Group("When You Leave")
                val leave = if (canWindow) Leaving.entries.toList() else Leaving.entries.filter { it != Leaving.WINDOW }
                ChoiceRow("With a video playing", leave.map { it.word }, leave.indexOf(c.leaving)) { i -> set { it.copy(leaving = leave[i]) } }
                PanelRow("Sound goes on with the screen off", "Its keys are on the lock screen", switch = c.soundWithScreenOff, onClick = { set { it.copy(soundWithScreenOff = !it.soundWithScreenOff) } })

                Group("Subtitles")
                val sizes = listOf(0.85f, 1f, 1.2f, 1.4f)
                ChoiceRow("Size", listOf("Smaller", "Normal", "Larger", "Largest"), sizes.indexOfFirst { kotlin.math.abs(it - c.subSize) < 0.01f }) { i -> set { it.copy(subSize = sizes[i]) } }
                ChoiceRow("Style", SubStyle.entries.map { it.word }, c.subStyle.ordinal) { i -> set { it.copy(subStyle = SubStyle.entries[i]) } }

                Group("Picture")
                PanelRow("Deinterlacing", "Old television, DVDs, camcorders: their comb lines are found and taken out. An ordinary video is not touched. For one video: More, while it plays", switch = c.combLines, onClick = {
                    set { it.copy(combLines = !it.combLines) }
                    player.combs.again()
                })

                Group("Folders")
                Txt("Android lists the videos it knows by itself. Folders added here are read too, with the subtitle files in them.", Type.hint, Tok.muted, Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                for (t in c.trees) PanelRow(treeName(player, t), "Tap to take it out of the library", icon = Ic.FOLDER, onClick = {
                    set { it.copy(trees = it.trees - t) }
                    player.library.refresh()
                })
                PanelRow("Add a folder", "Your video folder, a card, a USB drive", icon = Ic.FOLDER, onClick = onAddFolder)
                PanelRow("Forget where I stopped", "In every video", onClick = {
                    player.store.forgetPositions()
                    player.shortcuts.refresh(0)
                    player.say("All places forgotten")
                })

                Group("What Plays")
                if (player.own.there) Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp)) {
                    // (the phone music app's words)
                    BesideOrUnder("Safe level for a new DAC") {
                        Stepper(decibels(c.safeDb.toDouble()), false, "The safe level", { set { it.copy(safeDb = (it.safeDb - 2).coerceAtLeast(Loud.SAFE_MIN)) } }, { set { it.copy(safeDb = (it.safeDb + 2).coerceAtMost(Loud.SAFE_MAX)) } }, "lower", "higher", null)
                    }
                    Txt("A DAC used for the first time starts this much below full, to protect your ears and headphones. With our own USB driver; a louder level from another day comes up from here in three seconds.", Type.hint, Tok.muted, Modifier.padding(top = 6.dp, bottom = 10.dp))
                }
                if (player.hasMpv) ChoiceRow("Player core", Engine.entries.map { it.word }, c.engine.ordinal, "mpv knows nearly every file, styled subtitles and HDR. Automatic uses it as long as this phone keeps up, then Android's own. " + (if (player.core.name == "mpv") "mpv plays now." else "Android's own plays now.")) { i -> set { it.copy(engine = Engine.entries[i]) } }
                else PanelRow("Player core", "Android's own decoders. This build has no mpv core for this device.", fact = true)
                ChoiceRow("Decoder", listOf("Automatic", "Hardware", "Software"), c.decoder.ordinal, "Automatic: the phone's own chip, and software by itself where the chip fails.") { i -> set { it.copy(decoder = Decoders.Prefer.entries[i]) } }

                Group("About")
                // (five touches: what playing costs on this phone, for whoever sets the limits)
                PanelRow(if (BuildConfig.TRIAL) "Video Heaven trial" else "Audiophile Heaven Video Player", "Version ${BuildConfig.VERSION_NAME}. No internet access, no tracking.", onClick = {
                    if (++touches >= 5) {
                        touches = 0
                        at = Page.NUMBERS
                    }
                })
                PanelRow("Privacy Policy", "Nothing is collected. What is kept on this phone, and how to remove it", onClick = { at = Page.PRIVACY })
                PanelRow("Licences", "This app's own, those of the open parts in it, and the source", onClick = { at = Page.LICENCES })
            }
        }
    }
}

@Composable
private fun Group(name: String) = Txt(name, Type.section, modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 26.dp, bottom = 6.dp).semantics { heading() })

private fun treeName(player: Player, tree: String): String {
    val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(tree)) }.getOrDefault(tree)
    val v = id.substringBefore(':', "")
    val rest = id.substringAfter(':', id)
    return if (v == "primary") rest.ifEmpty { "Phone storage" } else player.library.shown("/storage/$v/$rest")
}

/** What playing costs on this phone. Text on purpose: it is made to be copied. */
@Composable
private fun NumbersPage(player: Player) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var said by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { text = player.numbers.text(); kotlinx.coroutines.delay(2_000) } }
    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        PanelRow("Copy all of it", said.ifEmpty { "As text, for a message" }, onClick = {
            val c = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            c.setPrimaryClip(android.content.ClipData.newPlainText("Video player numbers", player.numbers.text()))
            said = "Copied"
        })
        if (player.canMove) PanelRow("Measure each step of the motion", "While a film with smooth motion is open. The picture stands still for a moment", onClick = {
            player.compositor.value?.measureMotion { t -> player.scope.launch { player.numbers.steps = t.ifEmpty { "Smooth motion does not run now. Choose it once more in the film, then measure at once." }; text = player.numbers.text() } }
        })
        PanelRow("Begin anew", "Forgets what was measured", onClick = {
            player.numbers.forget()
            text = player.numbers.text()
            said = ""
        })
        Txt(text, Type.mono, Tok.soft, Modifier.padding(14.dp))
    }
}

/** A few true sentences, and the way to the whole policy: Google Play asks for its link inside the app. */
@Composable
private fun Privacy(player: Player) {
    val context = LocalContext.current
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        Said("This app collects nothing and shares nothing. It has no internet access, shows no ads and needs no account.")
        Said("What it remembers, such as the names of your videos and where you stopped, is kept on this phone only. “Forget where I stopped” in Settings removes the places. Uninstalling the app removes the rest.")
        Said("Pictures you saved from a video stay in your phone's Pictures folder until you delete them.")
        PanelRow("Read all of it on our website", Public.PRIVACY.substringAfter("//www.") + ", in your browser", icon = Ic.RIGHT, onClick = { browse(context, player, Public.PRIVACY) })
    }
}

private fun browse(context: android.content.Context, player: Player, address: String) = try {
    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(address)))
} catch (e: android.content.ActivityNotFoundException) {
    player.say("This device has no browser")
}

/** A paragraph to read, which can be marked and copied. */
@Composable
private fun Said(text: String) = androidx.compose.foundation.text.selection.SelectionContainer { Txt(text, Type.body, Tok.soft, Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) }

@Composable
private fun Licences(player: Player) {
    val context = LocalContext.current
    val texts = remember {
        listOfNotNull(
            "Audiophile Heaven Video Player: GNU General Public License 3 or later, © 2026 Audiophile Heaven" to "gpl-3.0.txt",
            // (not in a build without it: native/motion)
            if (BuildConfig.MOTION) "Smooth motion: GNU General Public License 3 or later. Its movement search comes from Futatabi, © Steinar H. Gunderson" to "gpl-3.0.txt" else null,
            "Jetpack Compose, AndroidX, Kotlin and its coroutines: Apache License 2.0" to "apache-2.0.txt",
            "FFmpeg, mpv, libplacebo, FriBidi: GNU Lesser General Public License 2.1 or later. In library files of their own; their source on request, as said above" to "lgpl-2.1.txt",
            "The USB sound driver: Audiophile Heaven's own, GNU General Public License 3 or later, with two open parts under the MIT License" to "sound-engine.txt",
            "ArtCNN, behind the clarity choice Detail: MIT License, © João Chrisóstomo. Changed for phones" to "artcnn.txt",
            "Anime4K, behind the clarity choice Drawn: MIT License, © bloc97. Changed for phones" to "anime4k.txt",
            "libass: ISC License" to "libass.txt",
            "dav1d: BSD 2-Clause License" to "dav1d.txt",
            "FreeType: The FreeType License. Portions of this software are copyright © The FreeType Project (www.freetype.org). All rights reserved" to "freetype.txt",
            "HarfBuzz: MIT-style licence" to "harfbuzz.txt",
            "Fontconfig: MIT-style licence" to "fontconfig.txt",
            "libunibreak: zlib License" to "libunibreak.txt",
            "libxml2: MIT License" to "libxml2.txt",
            "Manrope: SIL Open Font License 1.1" to "manrope-OFL.txt",
            "JetBrains Mono: SIL Open Font License 1.1" to "jetbrains-mono-OFL.txt",
        ).map { (n, f) -> n to runCatching { context.assets.open("licenses/$f").bufferedReader().readText() }.getOrDefault("") }
    }
    var open by remember { mutableStateOf(-1) }
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 6.dp).padding(bottom = 32.dp)) {
        // (the app's own licence, DECISIONS D7; the name and the logo are kept out of it as section 7e of the GPL allows)
        Said("Audiophile Heaven Video Player, © 2026 Audiophile Heaven, is free software: you may use it, look inside, change it and pass it on under the GNU General Public License, version 3 or, if you prefer, any later one. It comes without any warranty. The name Audiophile Heaven, the logo and the app's icon are not given with it: a changed version needs its own.")
        // (what the LGPL 2.1 asks for in its section 6: the notice, the right to change and to look inside, their copyright beside ours, and the written offer of 6c)
        Said("It uses FFmpeg, mpv, libplacebo and FriBidi under the GNU Lesser General Public License, version 2.1 or later; its text is below. They lie in library files of their own: you may change them, put your own build in their place, and take the app apart to find faults in such a change.")
        Said("The exact source is sent to everybody who asks, free of charge, for at least three years after you got this version: that of the app itself, and that of these libraries, complete, with our changes and the scripts that build them, and with the source of libass, dav1d, FreeType, HarfBuzz, Fontconfig, libunibreak and libxml2. Write to ${Public.MAIL} and name the version, ${BuildConfig.VERSION_NAME}.")
        if (Public.SOURCE.isNotEmpty()) PanelRow("The app's own source", Public.SOURCE.substringAfter("//") + ", in your browser", icon = Ic.RIGHT, onClick = { browse(context, player, Public.SOURCE) })
        Said("© 2000-2026 the FFmpeg developers. © 2000-2026 mpv/MPlayer/mplayer2 projects. libplacebo © Niklas Haas and others. FriBidi © Dov Grobgeld, Behdad Esfahbod, Sharif FarsiWeb, Inc. and others.")
        texts.forEachIndexed { i, (n, t) ->
            PanelRow(n.substringBefore(':'), n.substringAfter(": "), onClick = { open = if (open == i) -1 else i })
            // (a long one in pieces: one text of 30 KB takes a phone too long to lay out)
            if (open == i) for (part in t.lines().chunked(60)) Txt(part.joinToString("\n"), Type.mono, Tok.soft, Modifier.padding(horizontal = 14.dp))
        }
    }
}
