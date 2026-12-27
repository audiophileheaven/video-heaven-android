// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.lib.Access
import com.audiophileheaven.video.lib.Folder
import com.audiophileheaven.video.lib.Memory
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.lib.Video
import com.audiophileheaven.video.play.Item
import com.audiophileheaven.video.play.Order
import com.audiophileheaven.video.play.Player
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class LibraryDoors(val access: Access, val refused: Boolean, val ask: () -> Unit, val addFolder: () -> Unit, val openFile: () -> Unit, val settings: () -> Unit)

/**
 * All videos in one long list, in path order: each folder's path, then its videos as big pictures. Nothing is folded away; a
 * path tapped shows that folder alone. [folder]: the one shown alone. [picked]: a finger held on a video begins a list of one's
 * own: from then on a tap adds or takes away, in the order of the taps, until it is played or closed.
 */
@Composable
fun LibraryScreen(
    player: Player, doors: LibraryDoors, state: LazyGridState, folder: String?, onFolder: (String?) -> Unit, query: String?, onQuery: (String?) -> Unit,
    picked: androidx.compose.runtime.snapshots.SnapshotStateList<String>,
) {
    val folders by player.library.folders.collectAsState()
    val chosen by player.settings.now.collectAsState()
    val version by player.store.version.collectAsState()
    val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues()
    val dir = LocalLayoutDirection.current
    val left = bars.calculateStartPadding(dir) + 16.dp
    val right = bars.calculateEndPadding(dir) + 16.dp

    val found = remember(folders, folder, query, chosen.order) {
        val q = query?.trim().orEmpty()
        folders.orEmpty()
            .filter { folder == null || it.path == folder }
            .mapNotNull { f ->
                val v = if (q.isEmpty()) f.videos else f.videos.filter { match(it, q) }
                if (v.isEmpty()) null else Folder(f.path, player.library.sorted(v, chosen.order))
            }.let { player.library.foldersSorted(it, chosen.order) }
    }
    val going = remember(folders, version, folder, query) {
        if (folder != null || query != null) emptyList()
        else {
            val byKey = folders.orEmpty().flatMap { it.videos }.associateBy { it.key }
            // (films and episodes: a music video left halfway is no plan to go on)
            player.store.unfinished(12, 10 * 60_000L).mapNotNull { m -> byKey[m.key]?.let { it to m } }
        }
    }

    val choosing = picked.isNotEmpty()
    val feel = androidx.compose.ui.platform.LocalHapticFeedback.current
    val pick: (Video) -> Unit = { v ->
        if (picked.isEmpty()) feel.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
        if (!picked.remove(v.key)) picked.add(v.key)
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Tok.page)) {
        val type = LocalDensity.current.fontScale
        // two big pictures side by side on a phone, more where there is room, one with very large type
        val cell = (120.dp * type.coerceIn(1f, 2.2f)).coerceAtMost(maxWidth - left - right)
        val columns = (((maxWidth - left - right + 12.dp) / (cell + 12.dp)).toInt()).coerceAtLeast(1).let { if (maxWidth > 700.dp) minOf(it, (maxWidth / 210.dp).toInt().coerceAtLeast(3)) else minOf(it, 2) }
        LazyVerticalGrid(
            GridCells.Fixed(columns), Modifier.fillMaxSize(), state,
            contentPadding = PaddingValues(start = left, end = right, top = bars.calculateTopPadding() + 8.dp, bottom = bars.calculateBottomPadding() + if (choosing) 104.dp else 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "head", span = { GridItemSpan(maxLineSpan) }) {
                Head(player, folders, folder, query, onFolder, onQuery, doors)
            }
            if (doors.access == Access.NONE && chosen.trees.isEmpty()) {
                item(key = "ask", span = { GridItemSpan(maxLineSpan) }) { Ask(doors) }
            } else {
                if (going.isNotEmpty()) item(key = "going", span = { GridItemSpan(maxLineSpan) }) { Going(player, going, if (maxHeight < 480.dp) 168.dp else 212.dp, picked, pick) }
                if (folders != null && found.isEmpty()) item(key = "none", span = { GridItemSpan(maxLineSpan) }) { None(query, doors) }
                if (found.isNotEmpty()) item(key = "order", span = { GridItemSpan(maxLineSpan) }) { Orders(player, chosen.order) }
                for (f in found) {
                    item(key = "f:" + f.path, span = { GridItemSpan(maxLineSpan) }, contentType = "path") {
                        PathLine(f, alone = folder != null) { if (folder == null) onFolder(f.path) }
                    }
                    items(f.videos, key = { it.key }, contentType = { "video" }) { v ->
                        Cell(player, v, player.store.get(v.key), version, picked, pick) { player.open(f.videos.map(::item), f.videos.indexOf(v), f.path) }
                    }
                }
                if (doors.access == Access.SOME) item(key = "some", span = { GridItemSpan(maxLineSpan) }) {
                    PanelRow("Only some videos are shared with this app", "Choose more, or allow all of them", onClick = doors.ask)
                }
            }
        }
        // what scrolls by goes out before it reaches the clock and Android's own keys
        val head = bars.calculateTopPadding()
        val foot = bars.calculateBottomPadding()
        Box(Modifier.fillMaxWidth().height(head + 10.dp).background(Brush.verticalGradient(0f to Tok.page, 0.75f to Tok.page.copy(alpha = 0.92f), 1f to Color.Transparent)))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(foot + 24.dp).background(Brush.verticalGradient(0f to Color.Transparent, 0.5f to Tok.page.copy(alpha = 0.88f), 1f to Tok.page)))
        PickedBar(player, picked, Modifier.align(Alignment.BottomCenter).padding(start = left, end = right, bottom = foot + 12.dp))
    }
}

fun count(n: Int) = if (n == 1) "1 video" else "$n videos"

fun item(v: Video) = Item(v.source, v.title, v.durationMs)

private fun match(v: Video, q: String): Boolean = q.split(' ').filter { it.isNotEmpty() }.all { v.source.name.contains(it, true) || v.folder.contains(it, true) }

@Composable
private fun Head(player: Player, folders: List<Folder>?, folder: String?, query: String?, onFolder: (String?) -> Unit, onQuery: (String?) -> Unit, doors: LibraryDoors) {
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            if (query != null) {
                BarButton(Ic.BACK, "Close the search", modifier = Modifier.offset(x = (-12).dp)) { onQuery(null) }
                val f = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { f.requestFocus() } }
                Box(Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(Tok.sel).heightIn(min = 48.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Txt("Name or folder", Type.row.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(500)), Tok.muted, maxLines = 1)
                    BasicTextField(
                        query, { onQuery(it) }, Modifier.fillMaxWidth().focusRequester(f).semantics { contentDescription = "Search your videos" }, singleLine = true,
                        textStyle = Type.row.copy(color = Tok.text), cursorBrush = SolidColor(Tok.text), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    )
                }
                if (query.isNotEmpty()) BarButton(Ic.CLOSE, "Clear", glyph = 20.dp) { onQuery("") }
            } else {
                if (folder != null) BarButton(Ic.BACK, "All folders", modifier = Modifier.offset(x = (-12).dp)) { onFolder(null) }
                Txt(if (folder != null) folder.substringAfterLast('/') else "Videos", Type.screen, modifier = Modifier.weight(1f).offset(x = if (folder != null) (-8).dp else 0.dp).semantics { heading() }, maxLines = 2)
                BarButton(Ic.SEARCH, "Search") { onQuery("") }
                BarButton(Ic.FOLDER, "Open a file", onClick = doors.openFile)
                BarButton(Ic.SETTINGS, "Settings", onClick = doors.settings)
            }
        }
        if (query == null && folder == null && !folders.isNullOrEmpty()) {
            val n = folders.sumOf { it.videos.size }
            Txt("${count(n)} · ${Names.size(folders.sumOf { it.bytes })}", Type.meta, Tok.muted, Modifier.padding(bottom = 6.dp))
        }
    }
}

/** A folder's own line: its whole path, how many videos, how much. */
@Composable
private fun PathLine(f: Folder, alone: Boolean, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().then(if (alone) Modifier else Modifier.press("${f.path}, ${count(f.videos.size)}", said = { heading() }, onClick = onOpen)).heightIn(min = 48.dp).padding(top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Ic.FOLDER, Tok.muted, 20.dp)
        // (with very large type the two do not fit side by side: a word would break in its middle)
        val under = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Txt(f.path, Type.path, Tok.text, maxLines = 2)
            if (under) Txt("${f.videos.size} · ${Names.size(f.bytes)}", Type.meta, Tok.muted, maxLines = 1)
        }
        if (!under) Txt("${f.videos.size} · ${Names.size(f.bytes)}", Type.meta, Tok.muted, Modifier.padding(start = 12.dp), maxLines = 1)
        if (!alone) Icon(Ic.RIGHT, Tok.muted, 18.dp, Modifier.padding(start = 4.dp))
    }
}

/** What is chosen so far, and the key that plays it. Rises from below with the first one, sinks with the last. */
@Composable
private fun PickedBar(player: Player, picked: androidx.compose.runtime.snapshots.SnapshotStateList<String>, modifier: Modifier) {
    val up = rememberPresence(picked.isNotEmpty())
    if (up.value < 0.001f) return
    val videos = picked.mapNotNull { player.library.video(it) }
    // (on its way down it still says what it said)
    var words by remember { androidx.compose.runtime.mutableStateOf("") }
    if (videos.isNotEmpty()) words = listOf(count(videos.size), videos.sumOf { it.durationMs }.takeIf { it > 0 }?.let(Names::time)).filterNotNull().joinToString(" · ")
    Row(
        modifier.widthIn(max = 520.dp).graphicsLayer { translationY = (1f - up.value) * (size.height + 40.dp.toPx()); alpha = up.value }
            .clip(RoundedCornerShape(14.dp)).background(Tok.raised).solid().padding(start = 6.dp, end = 10.dp, top = 6.dp, bottom = 6.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarButton(Ic.CLOSE, "Choose none", glyph = 20.dp) { picked.clear() }
        Txt(words, Type.row, modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }, maxLines = 2)
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).background(Tok.fill).press("Play $words") {
                if (videos.isNotEmpty()) player.open(videos.map(::item), 0)
                picked.clear()
            }.heightIn(min = 48.dp).padding(start = 14.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Ic.PLAY, Tok.ink, 22.dp)
            Txt("Play", Type.row, Tok.ink, Modifier.padding(start = 6.dp), maxLines = 1)
        }
    }
}

/** Over a picture while a list is being chosen: its place in it, or an empty ring. */
@Composable
private fun Place(n: Int, choosing: Boolean) {
    val there by androidx.compose.animation.core.animateFloatAsState(if (choosing) 1f else 0f, Motion.spring(Motion.FOLLOW), label = "ring")
    val on by androidx.compose.animation.core.animateFloatAsState(if (n > 0) 1f else 0f, Motion.spring(Motion.FOLLOW), label = "chosen")
    if (there < 0.001f) return
    var last by remember { androidx.compose.runtime.mutableIntStateOf(n) }
    if (n > 0) last = n
    Box(
        Modifier.padding(8.dp).graphicsLayer { alpha = there; scaleX = 0.8f + 0.2f * there; scaleY = scaleX }.size(30.dp)
            .background(Color.Black.copy(alpha = 0.55f), androidx.compose.foundation.shape.CircleShape)
            .border(1.5.dp, Color.White.copy(alpha = 0.85f), androidx.compose.foundation.shape.CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = on; scaleX = 0.7f + 0.3f * on; scaleY = scaleX }.background(Color.White, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
            Txt("$last", Type.choice, Tok.ink, maxLines = 1)
        }
    }
}

private fun androidx.compose.ui.semantics.SemanticsPropertyReceiver.pickable(n: Int, choosing: Boolean, pick: () -> Unit) {
    if (choosing) stateDescription = if (n > 0) "Number $n in your list" else "Not in your list"
    else customActions = listOf(androidx.compose.ui.semantics.CustomAccessibilityAction("Begin a list with it") { pick(); true })
}

@Composable
private fun Cell(player: Player, v: Video, m: Memory?, @Suppress("UNUSED_PARAMETER") version: Int, picked: List<String>, onPick: (Video) -> Unit, onOpen: () -> Unit) {
    val n = picked.indexOf(v.key) + 1
    val choosing = picked.isNotEmpty()
    val said = listOf(v.title, if (v.durationMs > 0) Names.spoken(v.durationMs) else "", if (m != null && m.position > 0) "watched to ${Names.spoken(m.position)}" else "").filter { it.isNotEmpty() }.joinToString(", ")
    Column(Modifier.press(said, plate = false, onLong = { onPick(v) }, said = { pickable(n, choosing) { onPick(v) } }) { if (choosing) onPick(v) else onOpen() }.padding(bottom = 16.dp)) {
        Box {
            VideoThumb(player, v, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
            Place(n, choosing)
        }
        Mark(m)
        Txt(v.title, Type.cell, Tok.text, Modifier.padding(top = 7.dp), maxLines = 2)
        val facts = listOf(if (v.durationMs > 0) Names.time(v.durationMs) else "", v.quality, Names.size(v.source.size)).filter { it.isNotEmpty() }
        Txt(facts.joinToString(" · "), Type.meta, Tok.muted, Modifier.padding(top = 2.dp), maxLines = 1)
    }
}

/** How far it was watched: a thin line under the picture, never gold (the desktop's saved position). */
@Composable
private fun Mark(m: Memory?) {
    val f = if (m != null && m.position > 0 && m.duration > 0) (m.position.toFloat() / m.duration).coerceIn(0.02f, 1f) else 0f
    if (f <= 0f) return
    Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Tok.track)) {
        Box(Modifier.fillMaxWidth(f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Tok.fill.copy(alpha = 0.6f)))
    }
}

@Composable
private fun Going(player: Player, going: List<Pair<Video, Memory>>, wide: androidx.compose.ui.unit.Dp, picked: List<String>, onPick: (Video) -> Unit) {
    val choosing = picked.isNotEmpty()
    Column(Modifier.padding(bottom = 6.dp)) {
        Txt("Continue Watching", Type.section, modifier = Modifier.padding(top = 8.dp, bottom = 10.dp).semantics { heading() })
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(going, key = { it.first.key }) { (v, m) ->
                val n = picked.indexOf(v.key) + 1
                Column(Modifier.width(wide).press("${v.title}, ${Names.spoken(m.duration - m.position)} left", plate = false, onLong = { onPick(v) }, said = { pickable(n, choosing) { onPick(v) } }) { if (choosing) onPick(v) else player.openAndResume(v) }) {
                    Box {
                        VideoThumb(player, v, Modifier.fillMaxWidth().aspectRatio(16f / 9f), 12.dp)
                        Place(n, choosing)
                    }
                    Mark(m)
                    Txt(v.title, Type.cell, Tok.text, Modifier.padding(top = 7.dp), maxLines = 1)
                    Txt("${Names.time((m.duration - m.position).coerceAtLeast(0))} left", Type.meta, Tok.muted, Modifier.padding(top = 2.dp), maxLines = 1)
                }
            }
        }
    }
}

/** The order words, as in the desktop's playlist: a quiet row, the one in use on the lighter surface. */
@Composable
private fun Orders(player: Player, on: Order) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (o in Order.entries) {
            val plate by animateColorAsState(if (o == on) Tok.sel else Tok.sel.copy(alpha = 0f), tween(Motion.GLIDE_MS, easing = Motion.glide), label = "order")
            val ink by animateColorAsState(if (o == on) Tok.text else Tok.muted, tween(Motion.GLIDE_MS, easing = Motion.glide), label = "order")
            Box(
                Modifier.clip(RoundedCornerShape(8.dp)).background(plate).press("Order: ${o.word}", role = androidx.compose.ui.semantics.Role.RadioButton, said = { selected = o == on }) { player.settings.change { it.copy(order = o) } }.heightIn(min = 48.dp).padding(horizontal = 13.dp),
                contentAlignment = Alignment.Center,
            ) { Txt(o.word, Type.word, ink, maxLines = 1) }
        }
    }
}

/** Asked once, in plain words, before Android's own question. */
@Composable
private fun Ask(doors: LibraryDoors) {
    Column(Modifier.widthIn(max = 520.dp).padding(top = 40.dp)) {
        Txt("Your Videos, On This Phone", Type.big)
        Txt(
            "To list them, the app needs to see the videos stored here. It has no internet access, so it cannot send anything about them to anybody.",
            Type.body, Tok.soft, Modifier.padding(top = 10.dp),
        )
        if (android.os.Build.VERSION.SDK_INT >= 33) Txt(
            "Android then asks a second question about notifications: they carry the play and pause keys on the lock screen. Both are your choice.",
            Type.body, Tok.soft, Modifier.padding(top = 10.dp),
        )
        Box(
            Modifier.padding(top = 22.dp).clip(RoundedCornerShape(11.dp)).background(Tok.fill).press(null, onClick = doors.ask).heightIn(min = 52.dp).padding(horizontal = 26.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Txt(if (doors.refused) "Open Android's settings" else "Show my videos", Type.row, Tok.ink) }
        if (doors.refused) Txt("Android does not ask again after two refusals. In its settings, under Permissions, allow photos and videos.", Type.hint, Tok.muted, Modifier.padding(top = 10.dp))
        Spacer(Modifier.height(18.dp))
        Column(Modifier.offset(x = (-14).dp)) {
            PanelRow("Or add one folder", "Only that folder, chosen by you", icon = Ic.FOLDER, onClick = doors.addFolder)
            PanelRow("Or open one file", icon = Ic.PLAY, onClick = doors.openFile)
        }
    }
}

@Composable
private fun None(query: String?, doors: LibraryDoors) {
    Column(Modifier.widthIn(max = 520.dp).padding(top = 40.dp)) {
        if (!query.isNullOrBlank()) {
            Txt("Nothing Called “$query”", Type.big)
            Txt("The search looks at file names and folders.", Type.body, Tok.soft, Modifier.padding(top = 8.dp))
        } else {
            Txt("No Videos Here Yet", Type.big)
            Txt("Android's media index lists none. A folder it leaves out can be added by hand.", Type.body, Tok.soft, Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(12.dp))
            PanelRow("Add a folder", "A card, a USB drive, or a hidden folder", icon = Ic.FOLDER, onClick = doors.addFolder)
        }
    }
}

/** From Continue Watching: at the place kept, whatever the resume setting says. */
fun Player.openAndResume(v: Video) {
    val f = library.folders.value.orEmpty().firstOrNull { it.path == v.folder }
    val list = f?.let { library.sorted(it.videos, settings.value.order) } ?: listOf(v)
    open(list.map(::item), list.indexOfFirst { it.key == v.key }.coerceAtLeast(0), v.folder, resume = true)
}

/** From the app icon's long press: into that film where it was left, with its folder's others around it. */
fun Player.goOn(key: String) {
    val v = library.video(key)
    if (v != null) return openAndResume(v)
    val m = store.get(key) ?: return
    openFrom(Source(android.net.Uri.parse(m.uri), m.name, key.takeIf { it.startsWith("/") }), resume = true)
}

/** A file from another app: at once, with its folder's other videos as soon as the library knows them. */
fun Player.openFrom(source: Source, resume: Boolean = false) {
    fun around(all: List<Folder>?) = all?.firstOrNull { f -> f.videos.any { it.key == source.key } }
    fun list(f: Folder) = library.sorted(f.videos, settings.value.order).map(::item)
    val f = around(library.folders.value)
    if (f != null) {
        val l = list(f)
        open(l, l.indexOfFirst { it.source.key == source.key }, f.path, outside = !resume, resume = resume)
        return
    }
    open(listOf(Item(source, Names.display(source.name))), 0, outside = !resume, resume = resume)
    if (library.folders.value == null) scope.launch {
        val g = around(library.folders.filterNotNull().first()) ?: return@launch
        val l = list(g)
        // (the sender gave no right to read it, and the library may: the same file)
        if (core.state.value.phase == com.audiophileheaven.video.core.Phase.FAILED) open(l, l.indexOfFirst { it.source.key == source.key }, g.path, outside = !resume, resume = resume)
        else join(l, g.path)
    }
}
