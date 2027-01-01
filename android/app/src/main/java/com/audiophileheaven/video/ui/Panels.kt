// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.tn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.Track
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.lib.Delay
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.lib.Video
import com.audiophileheaven.video.play.Care
import com.audiophileheaven.video.play.Combs
import com.audiophileheaven.video.play.Deinterlacing
import com.audiophileheaven.video.play.Ease
import com.audiophileheaven.video.play.Step
import com.audiophileheaven.video.play.Item
import com.audiophileheaven.video.play.Keep
import com.audiophileheaven.video.play.Player
import com.audiophileheaven.video.play.Sleep
import com.audiophileheaven.video.play.SubStyle

/** The bar holds a volume line of its own, beside the seek line, when that one stays long enough to aim at: about 370 dp of it. */
fun volumeInBar(wide: Boolean, bar: Dp) = wide && bar >= 740.dp

/** How wide a panel is above the bar. */
fun panelWidth(p: Panel, wide: Boolean, bar: Dp): Dp = if (!wide) bar else min(if (p == Panel.PLAYLIST || p == Panel.CHAPTERS) 460.dp else 400.dp, bar)

/**
 * One panel at a time. On a phone lying down it stands at the right edge, as high as the screen, and the bar steps back; anywhere
 * with more room it sits above the bar, as on the desktop.
 */
@Composable
fun BoxScope.Panels(player: Player, ui: PlayerState, wide: Boolean, sideways: Boolean, free: () -> Boolean, onThere: (Boolean) -> Unit, height: Dp, barWidth: Dp, side: Dp, barTop: Dp, top: Dp, doors: PlayerDoors) {
    // (the one leaving keeps its content while it falls away)
    var shown by remember { mutableStateOf<Panel?>(null) }
    val open = ui.panel
    if (open != null) shown = open
    // (its place is [free] once the bar has gone, a few hundredths of a second after the tap)
    val nowFree by rememberUpdatedState(free)
    val may by remember { derivedStateOf { nowFree() } }
    var came by remember { mutableStateOf(false) }
    if (open == null) came = false else if (may) came = true
    val on = rememberPresence(open != null && came, Motion.TAP)
    val there = on.value > 0.12f
    LaunchedEffect(there) { onThere(there) }
    val solid = on.value > 0.7f
    LaunchedEffect(solid) { ui.panelSolid = solid }
    LaunchedEffect(open, on.value) { if (open == null && on.value <= 0.001f) shown = null }
    val p = shown ?: return
    if (on.value <= 0.001f && open == null) return
    // (which layout it has is decided while it is open: it must not jump on its way out)
    var stand by remember { mutableStateOf(sideways) }
    if (open != null) stand = sideways
    val place = when {
        stand -> Modifier.align(Alignment.CenterEnd).padding(end = side, top = 12.dp, bottom = 12.dp).width(if (wide) 352.dp else barWidth).fillMaxHeight()
        wide -> Modifier.align(Alignment.BottomCenter).padding(bottom = barTop + 12.dp).width(barWidth)
        else -> Modifier.align(Alignment.BottomCenter).padding(bottom = barTop + 10.dp).width(barWidth)
    }
    val room = height - barTop - top - 24.dp
    Box(place, contentAlignment = if (stand) Alignment.TopEnd else if (wide) Alignment.BottomEnd else Alignment.BottomCenter) {
        val rise = if (LocalReducedMotion.current) 1.dp else 6.dp
        Glass(
            "panel", { on.value },
            (if (stand) Modifier.fillMaxHeight().fillMaxWidth() else Modifier.heightIn(max = room).then(if (wide) Modifier.width(panelWidth(p, wide, barWidth)) else Modifier.fillMaxWidth()))
                .semantics {
                    paneTitle = p.title
                    isTraversalGroup = true
                    traversalIndex = -2f
                }
                .graphicsLayer { translationY = (1f - on.value) * rise.toPx() }
                .onGloballyPositioned { ui.panelAt = it.boundsInRoot() },
        ) {
            androidx.compose.runtime.DisposableEffect(Unit) { onDispose { ui.panelAt = null } }
            when (p) {
                Panel.PLAYLIST -> Playlist(player, ui)
                Panel.CHAPTERS -> Chapters(player, ui)
                Panel.SOUND -> Scrolling(p.title, ui) { Sound(player, ui, volume = stand || !volumeInBar(wide, barWidth)) }
                Panel.SUBS -> Scrolling(p.title, ui) { Subs(player, doors) }
                Panel.MORE -> Scrolling(p.title, ui) { More(player, ui, doors) }
            }
        }
    }
}

@Composable
private fun Head(title: String, more: String, ui: PlayerState) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(title, Type.panel, modifier = Modifier.semantics { heading() })
        Txt(more, Type.meta, Tok.muted, Modifier.weight(1f).padding(start = 12.dp), maxLines = 2)
        BarButton(Ic.CLOSE, t(R.string.close), glyph = 20.dp) { ui.panel = null; ui.wake() }
    }
}

@Composable
private fun Scrolling(title: String, ui: PlayerState, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.solid()) {
        Head(title, "", ui)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 6.dp, end = 6.dp, bottom = 12.dp), content = content)
    }
}

@Composable
private fun Sound(player: Player, ui: PlayerState, volume: Boolean) {
    val s by player.core.look()
    val out by player.outputs.now.collectAsState()
    val v by player.store.version.collectAsState()
    var alone by remember { mutableStateOf(player.aloneNow) }
    LaunchedEffect(out) { while (true) { alone = player.aloneNow; kotlinx.coroutines.delay(1_000) } }
    if (volume) {
        var now by remember { androidx.compose.runtime.mutableFloatStateOf(player.volume()) }
        LaunchedEffect(Unit) { while (true) { if (!ui.holding) now = player.volume(); kotlinx.coroutines.delay(if (ui.moving) 100 else 800) } }
        LevelRow(t(R.string.player_volume), { now }, t(R.string.percent, Math.round(now * 100)), ui, onTouch = ui::volumeTouch) { now = it; ui.volumeTo(it) }
        Hairline()
    }
    GroupLabel(t(R.string.sound_track))
    val tracks = s.tracks.filter { it.kind == TrackKind.AUDIO }
    when {
        tracks.isEmpty() -> PanelRow(t(R.string.sound_none), fact = true)
        tracks.size == 1 -> PanelRow(trackName(tracks[0], 0), if (tracks[0].playable) "" else t(R.string.sound_no_decoder), fact = true)
        else -> {
            tracks.forEachIndexed { i, a -> PanelRow(trackName(a, i), if (a.playable) "" else t(R.string.sound_no_decoder), on = a.selected, enabled = a.playable) { player.pickSound(a) } }
            Txt(t(R.string.sound_same_next), Type.hint, Tok.muted, Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 8.dp))
        }
    }
    Hairline()
    GroupLabel(t(R.string.sound_output))
    val own by player.own.now.collectAsState()
    var first by remember { mutableStateOf(false) }
    val c by player.settings.now.collectAsState()
    PanelRow(out.name, if (own.ours) t(R.string.sound_by_us, player.own.words(s)) else t(if (alone) R.string.sound_by_android_alone else R.string.sound_by_android), fact = true)
    if (player.own.there && (own.dac.isNotEmpty() || c.ownDriver)) PanelRow(
        t(R.string.sound_driver),
        own.why.let { why ->
            when {
                why != null -> t(R.string.sound_driver_why_android, why)
                !c.ownDriver -> t(R.string.sound_driver_off, own.dac)
                own.dac.isEmpty() -> t(R.string.sound_driver_waits)
                own.ours -> t(R.string.sound_driver_on)
                !player.core.takesOwnSound -> t(R.string.sound_driver_core)
                else -> t(R.string.sound_driver_soon)
            }
        }, switch = c.ownDriver,
    ) {
        if (!c.ownDriver && !c.ownTold) first = true
        player.settings.change { it.copy(ownDriver = !it.ownDriver, ownTold = true) }
    }
    // (on a phone that lies down there is no room under the switch: the panel goes to the sentence by itself)
    val seen = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(first, c.ownDriver) {
        if (first && c.ownDriver) {
            kotlinx.coroutines.delay(120)
            seen.bringIntoView()
        }
    }
    if (first && c.ownDriver) Txt(
        t(R.string.sound_driver_told, -c.safeDb),
        Type.hint, Tok.text, Modifier.bringIntoViewRequester(seen).padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 14.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (own.ours && !own.stood.isNaN()) Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp)) {
        val name = t(R.string.sound_dac_volume)
        BesideOrUnder(name) { Stepper(decibels(own.stood), false, name, { player.own.ownStep(false) }, { player.own.ownStep(true) }, R.string.sound_quieter, R.string.sound_louder, null) }
        Txt(t(R.string.sound_dac_volume_hint), Type.hint, Tok.muted, Modifier.padding(top = 6.dp, bottom = 4.dp))
    }
    Hairline()
    @Suppress("UNUSED_EXPRESSION") v
    val ms = player.store.outputDelay(out.key)
    DelayRow(
        t(R.string.sound_title), ms,
        if (ms == 0) t(if (out.wireless) R.string.delay_hint_wireless else R.string.delay_hint_sound) else t(if (ms < 0) R.string.delay_sound_earlier else R.string.delay_sound_later, Delay.size(ms)),
    ) { player.nudgeSound(it) }
}

@Composable
private fun DelayRow(what: String, ms: Int, hint: String, onStep: (Int?) -> Unit) {
    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp)) {
        BesideOrUnder(t(R.string.delay)) { Stepper(Delay.short(ms), ms == 0, what, { onStep(-Delay.STEP) }, { onStep(Delay.STEP) }, onZero = { onStep(null) }) }
        Txt(hint, Type.hint, Tok.muted, Modifier.padding(top = 6.dp, bottom = 4.dp))
    }
}

/** A level that a swipe on the picture sets too: here for whoever cannot swipe, or does not know it. A touch on the value lets go of it. */
@Composable
private fun LevelRow(name: String, value: () -> Float, words: String, ui: PlayerState, onOwn: (() -> Unit)? = null, onTouch: () -> Unit = {}, onMove: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(name, Type.word, Tok.soft, Modifier.clearAndSetSemantics { })
        Slider(value, name, { words }, Modifier.weight(1f).height(48.dp).padding(horizontal = 14.dp), onStart = { ui.holding = true; onTouch() }, onMove = onMove, onEnd = { ui.holding = false; ui.wake() }, scrolls = true)
        // (as wide as "100 %" always: the bar beside it must not grow or shrink under a finger)
        if (onOwn == null) Box(contentAlignment = Alignment.CenterEnd) {
            Txt(t(R.string.percent, 100), Type.choice, androidx.compose.ui.graphics.Color.Transparent, Modifier.clearAndSetSemantics { }, maxLines = 1)
            Txt(words, Type.choice, Tok.text, maxLines = 1)
        }
        else Box(Modifier.clip(RoundedCornerShape(8.dp)).background(Tok.quiet).press(t(R.string.more_brightness_phone_spoken), onClick = onOwn).heightIn(min = 48.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Txt(words, Type.choice, Tok.text, maxLines = 1) }
    }
}

/** "−30 dB", with a real minus. */
fun decibels(v: Double) = Math.round(v).let { if (it == 0L) "0 dB" else if (it < 0) "−${-it} dB" else "+$it dB" }

/** A name and its control on one line when both fit whole; else the control has the next line to itself. */
@Composable
fun BesideOrUnder(name: String, control: @Composable () -> Unit) = androidx.compose.ui.layout.Layout(
    content = {
        Txt(name, Type.word, Tok.soft, Modifier.padding(top = 6.dp, bottom = 6.dp))
        Box { control() }
    },
) { (label, body), c ->
    val gap = 12.dp.roundToPx()
    val l = label.measure(androidx.compose.ui.unit.Constraints(maxWidth = c.maxWidth))
    val want = body.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity)
    val b = body.measure(androidx.compose.ui.unit.Constraints(maxWidth = c.maxWidth))
    if (l.width + gap + want <= c.maxWidth) {
        val h = maxOf(l.height, b.height)
        layout(c.maxWidth, h) {
            l.placeRelative(0, (h - l.height) / 2)
            b.placeRelative(c.maxWidth - b.width, (h - b.height) / 2)
        }
    } else layout(c.maxWidth, l.height + b.height) {
        l.placeRelative(0, 0)
        b.placeRelative(0, l.height)
    }
}

@Composable
private fun Subs(player: Player, doors: PlayerDoors) {
    val s by player.core.look()
    val c by player.settings.now.collectAsState()
    val v by player.store.version.collectAsState()
    val tracks = s.tracks.filter { it.kind == TrackKind.SUBTITLE }
    PanelRow(t(R.string.subs_off), on = tracks.none { it.selected }) { player.pickSubs(null) }
    tracks.forEachIndexed { i, s ->
        PanelRow(
            if (s.file != null) s.file.ifEmpty { t(R.string.subs_title) } else trackName(s, i, codec = false),
            t(if (!s.playable) R.string.subs_in_file_pictures else if (s.file != null) R.string.subs_from_file else R.string.subs_in_file, s.codec),
            on = s.selected, enabled = s.playable,
        ) { player.pickSubs(s) }
    }
    PanelRow(t(R.string.subs_add), t(R.string.subs_add_hint), onClick = doors.addSubs)
    Hairline()
    ChoiceRow(t(R.string.subs_size), SIZE_WORDS.map { t(it) }, SIZES.indexOfFirst { kotlin.math.abs(it - c.subSize) < 0.01f }) { i -> player.settings.change { it.copy(subSize = SIZES[i]) } }
    // (what the core draws comes with its own looks)
    if (!player.core.drawsSubtitles) ChoiceRow(t(R.string.subs_style), SubStyle.entries.map { it.word }, c.subStyle.ordinal) { i -> player.settings.change { it.copy(subStyle = SubStyle.entries[i]) } }
    @Suppress("UNUSED_EXPRESSION") v
    val ms = player.subDelay()
    DelayRow(
        t(R.string.subs_title), ms, if (ms == 0) t(R.string.delay_hint_subs) else t(if (ms < 0) R.string.delay_subs_earlier else R.string.delay_subs_later, Delay.size(ms)),
    ) { player.nudgeSubs(it) }
}

/** How large subtitles can be, and what each is called. */
val SIZES = listOf(0.85f, 1f, 1.2f, 1.4f)
val SIZE_WORDS = listOf(R.string.subs_smaller, R.string.subs_normal, R.string.subs_larger, R.string.subs_largest)

@Composable
fun ChoiceRow(name: String, words: List<String>, on: Int, hint: String = "", room: List<String> = emptyList(), chosen: Int = on, onPick: (Int) -> Unit) {
    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)) {
        BesideOrUnder(name) { Segments(words, on, what = name, chosen = chosen, onPick = onPick) }
        // ([room]: every hint this one can turn into; then nothing under it moves when it does)
        if (room.isNotEmpty()) Note(hint, room, Modifier.padding(top = 5.dp, bottom = 2.dp))
        else if (hint.isNotEmpty()) Txt(hint, Type.hint, Tok.muted, Modifier.padding(top = 5.dp, bottom = 2.dp))
    }
}

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

@Composable
private fun More(player: Player, ui: PlayerState, doors: PlayerDoors) {
    val s by player.core.look()
    val c by player.settings.now.collectAsState()
    // (while the next film is being opened with this panel open, its rows stay as they were: they would go and come back, and all of it would move)
    val film = remember { arrayOf(s.video) }
    // (ready and paused, but its first picture is still on its way: also then. A file without a picture says so in its error)
    val known = s.phase != com.audiophileheaven.video.core.Phase.OPENING && !s.waiting && (s.phase != com.audiophileheaven.video.core.Phase.READY || s.error != null)
    if (s.video != null || known) film[0] = s.video
    ChoiceRow(t(R.string.more_speed), SPEEDS.map { Player.speedWord(it) }, SPEEDS.indexOfFirst { kotlin.math.abs(it - s.speed) < 0.01f }) { player.setSpeed(SPEEDS[it]) }
    ChoiceRow(t(R.string.more_picture), listOf(t(R.string.more_whole), t(R.string.more_filled)), if (c.fill) 1 else 0) { i -> player.settings.change { it.copy(fill = i == 1) } }
    if (player.hasMpv) {
        val now by player.clarity.collectAsState()
        // (what the graphics of this phone cannot draw is not offered; chosen on another phone and brought here, the next best stands lit)
        val looks = player.looks
        ChoiceRow(t(R.string.more_clarity), looks.map { it.word }, looks.indexOf(if (c.clarity in looks) c.clarity else now.look), Care.under(c.clarity, now, player.core.name == "mpv", player.enlarged(), looks), Care.notes(looks)) { player.pickClarity(looks[it]) }
    }
    if (player.canMove) {
        val now by player.motion.collectAsState()
        val state by player.engine.collectAsState()
        val draws by player.draws.collectAsState()
        val screen = if (draws > 0) draws else remember { player.screenDraws }
        // (lit is what runs now; what was chosen keeps an outline while the phone does less)
        ChoiceRow(
            t(R.string.more_motion), Ease.CHOICES.map { if (it == 0) t(R.string.more_as_filmed) else "$it" }, Ease.CHOICES.indexOf(Ease.lit(c.motion, now, state)), Ease.line(c.motion, now, state, player.filmRate, screen, player.motionRefused),
            Ease.notes(screen), Ease.CHOICES.indexOf(c.motion),
        ) { player.pickMotion(Ease.CHOICES[it]) }
        if (com.audiophileheaven.video.BuildConfig.TRIAL && c.motion > 0) {
            val steps = listOf(null, Step(120, Step.FULL), Step(120), Step(120, Step.SMALLER))
            var held by remember { mutableStateOf(player.tried) }
            ChoiceRow("Trial: held at", listOf("By itself", "Full", "Less", "Smaller"), steps.indexOf(held), "To compare: the same scene, once each. By itself: the phone finds its own.") {
                held = steps[it]
                player.tryMotion(Ease.First.SMALLER, steps[it])
            }
        }
    }
    LevelRow(t(R.string.more_brightness), { ui.brightness ?: doors.light() }, ui.brightness?.let { t(R.string.percent, Math.round(it * 100)) } ?: t(R.string.more_brightness_phone), ui, onOwn = { ui.ownLight() }) { ui.lightTo(it, doors.light()) }
    Hairline()
    val part by player.part.now.collectAsState()
    val p = part
    PanelRow(
        t(if (p == null) R.string.more_part else if (p.to < 0) R.string.more_part_end else R.string.more_part_stop),
        if (p == null) t(R.string.more_part_hint) else if (p.to < 0) t(R.string.more_part_begins, Names.time(p.from)) else t(R.string.more_part_from_to, Names.time(p.from), Names.time(p.to)),
        onClick = { player.part.tap() },
    )
    val asleep by player.sleep.set.collectAsState()
    val left by player.sleep.left.collectAsState()
    val times = listOf(Sleep.OFF, 15, 30, 60)
    ChoiceRow(
        t(R.string.more_sleep), listOf(R.string.more_sleep_off, R.string.more_sleep_15, R.string.more_sleep_30, R.string.more_sleep_60).map { t(it) }, if (asleep == Sleep.END) 0 else times.indexOf(asleep),
        if (asleep > 0) tn(R.plurals.more_sleep_hint, left) else "", listOf(tn(R.plurals.more_sleep_hint, 60)),
    ) { player.sleep.set(times[it]) }
    PanelRow(t(R.string.more_sleep_end), t(R.string.more_sleep_end_hint), switch = asleep == Sleep.END, onClick = { player.sleep.set(if (asleep == Sleep.END) Sleep.OFF else Sleep.END) })
    Hairline()
    if (film[0] != null) PanelRow(t(R.string.more_save), t(R.string.more_save_hint, Keep.SHOWN), onClick = {
        if (s.video != null) {
            ui.panel = null
            player.keep.picture()
        }
    })
    PanelRow(t(R.string.more_info), t(R.string.more_info_hint), switch = c.card, onClick = { player.settings.change { it.copy(card = !it.card) } })
    doors.window?.let { PanelRow(t(R.string.more_window), t(R.string.more_window_hint), icon = null, onClick = it) }
    PanelRow(t(R.string.more_lock), t(R.string.more_lock_hint), onClick = {
        ui.locked = true
        ui.lockShown = true
        ui.rest()
    })
    PanelRow(t(R.string.settings), onClick = doors.settings)
    // (last, so that all the others kept their places when it came)
    if (player.combs.offered(film[0])) {
        Hairline()
        CombRow(player)
    }
}

/** Deinterlacing. Whatever is found or chosen while the panel is open, only words change, in their place: the note's room and the button's are always kept. */
@Composable
private fun CombRow(player: Player) {
    val n by player.combs.now.collectAsState()
    // (a video that changes from one kind to another says what it is now)
    var at by remember { androidx.compose.runtime.mutableDoubleStateOf(player.core.positionMs() / 1000.0) }
    LaunchedEffect(n) { do { at = player.core.positionMs() / 1000.0; kotlinx.coroutines.delay(500) } while ((n.plan?.parts?.size ?: 0) > 1) }
    val byHand = n.choice == Deinterlacing.TELEVISION || n.choice == Deinterlacing.FILM
    val there by androidx.compose.animation.core.animateFloatAsState(if (byHand) 1f else 0f, androidx.compose.animation.core.tween(Motion.GLIDE_MS, easing = Motion.glide), label = "swap")
    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)) {
        // (beside each other where both fit whole, as everywhere: the word is long in every language)
        BesideOrUnder(t(R.string.comb_title)) {
            Box(
                Modifier.graphicsLayer { alpha = there }.then(if (byHand) Modifier else Modifier.clearAndSetSemantics { })
                    .press(t(R.string.comb_swap), enabled = byHand, plate = false) { player.combs.swap() }.heightIn(min = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                // (48 dp to the finger, less to the eye: it must not touch the choices under it)
                Box(Modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(8.dp)).background(Tok.quiet).padding(horizontal = 14.dp, vertical = 4.dp), contentAlignment = Alignment.Center) { Txt(t(R.string.comb_swap), Type.choice, Tok.text, maxLines = 1) }
            }
        }
        // (9 dp: all four in one line on a phone held upright)
        Segments(Deinterlacing.entries.map { it.word }, n.choice.ordinal, what = t(R.string.comb_title), beside = 9.dp) { player.combs.pick(Deinterlacing.entries[it]) }
        Note(Combs.line(n, at), Combs.notes + "\n", Modifier.padding(top = 5.dp, bottom = 2.dp))
    }
}

/** A hint whose words change and whose room does not: as high as the longest of [all]. */
@Composable
fun Note(text: String, all: List<String>, modifier: Modifier = Modifier) = Box(modifier) {
    // (the longest few will do: which of them needs the most lines is the paper's width to say)
    for (t in remember(all) { all.distinct().sortedByDescending { it.length }.take(4) + all.filter { it == "\n" } }) Txt(t, Type.hint, Color.Transparent, Modifier.clearAndSetSemantics { })
    Txt(text, Type.hint, Tok.muted)
}

@Composable
private fun Chapters(player: Player, ui: PlayerState) {
    val s by player.core.look()
    val at = s.chapters.indexOfLast { it.startMs <= ui.clock + 200 }.coerceAtLeast(0)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (at - 2).coerceAtLeast(0))
    Column(Modifier.solid()) {
        Head(t(R.string.chapters_title), "${s.chapters.size}", ui)
        LazyColumn(state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 6.dp, end = 6.dp, bottom = 12.dp)) {
            itemsIndexed(s.chapters) { i, c ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).press(null) { player.seekTo(c.startMs, SeekTo.EXACT); ui.wake() }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Txt("${i + 1}", Type.choice, if (i == at) Tok.gold else Tok.muted, Modifier.width(30.dp))
                    Txt(c.title.ifBlank { t(R.string.chapter_number, i + 1) }, Type.row, if (i == at) Tok.text else Tok.soft, Modifier.weight(1f), maxLines = 2)
                    Txt(Names.time(c.startMs), Type.meta, Tok.muted, Modifier.padding(start = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun Playlist(player: Player, ui: PlayerState) {
    val p by player.playing.collectAsState()
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (p.index - 1).coerceAtLeast(0))
    Column(Modifier.solid()) {
        Head(t(R.string.playlist_title), count(p.items.size), ui)
        LazyColumn(state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 6.dp, end = 6.dp, bottom = 12.dp)) {
            itemsIndexed(p.items, key = { _, i -> i.source.key }) { i, item ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).press(null) { player.playIndex(i); ui.wake() }.heightIn(min = 64.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Thumb(player, item, Modifier.size(92.dp, 52.dp))
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Txt(item.title, Type.cell, if (i == p.index) Tok.text else Tok.soft, maxLines = 2)
                        val more = listOfNotNull(if (i == p.index) t(R.string.playlist_now) else null, item.durationMs.takeIf { it > 0 }?.let(Names::time)).joinToString(" · ")
                        if (more.isNotEmpty()) Txt(more, Type.meta, Tok.muted, Modifier.padding(top = 2.dp), maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
fun Thumb(player: Player, item: Item, modifier: Modifier) {
    val v = remember(item) { Video(item.source, item.title, "", item.durationMs, 0, 0, 0) }
    VideoThumb(player, v, modifier)
}

@Composable
fun VideoThumb(player: Player, v: Video, modifier: Modifier, radius: Dp = 8.dp) {
    var b by remember(v.key) { mutableStateOf(player.thumbs.now(v)) }
    val had = remember(v.key) { b != null }
    var none by remember(v.key) { mutableStateOf(player.thumbs.hopeless(v)) }
    LaunchedEffect(v.key) {
        if (b == null) b = player.thumbs.load(v)
        none = b == null
    }
    // a picture that had to be read dissolves in; one from memory is simply there
    val a = remember(v.key) { androidx.compose.animation.core.Animatable(if (had) 1f else 0f) }
    LaunchedEffect(b != null) { if (b != null && a.value < 1f) a.animateTo(1f, androidx.compose.animation.core.tween(250, easing = Motion.glide)) }
    Box(modifier.clip(RoundedCornerShape(radius)).background(Tok.well), contentAlignment = Alignment.Center) {
        val i = b
        if (i != null) Image(i.asImageBitmap(), null, Modifier.matchParentSize().graphicsLayer { alpha = a.value }, contentScale = ContentScale.Crop)
        else if (none) Icon(Ic.PLAY, Tok.muted.copy(alpha = 0.5f), 28.dp)
    }
}

/** A track as shown: its own title, else its language, else its number; then the codec. */
fun trackName(a: Track, n: Int, codec: Boolean = true): String {
    val lang = Names.languageShown(a)
    val name = when {
        // (its title says it already, in the film's own words or in ours)
        a.title.isNotBlank() && lang.isNotEmpty() && !a.title.contains(a.lang, true) && !a.title.contains(lang, true) -> "$lang · ${a.title}"
        a.title.isNotBlank() -> a.title
        lang.isNotEmpty() -> lang
        else -> t(R.string.track_number, n + 1)
    }
    return if (codec && a.codec.isNotEmpty()) "$name · ${a.codec}" else name
}
