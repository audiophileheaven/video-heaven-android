// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.tn
import com.audiophileheaven.video.core.dec
import com.audiophileheaven.video.core.listed
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.min
import androidx.compose.ui.viewinterop.AndroidView
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.play.Loud
import com.audiophileheaven.video.play.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** The picture's place on a screen of [w] by [h]: whole at [fill] 0, the screen filled at 1. As the compositor places it. */
fun pictureRect(w: Float, h: Float, aspect: Float, fill: Float): Rect {
    val a = if (aspect > 0.01f) aspect else w / h
    val whole = minOf(w / a, h)
    val full = maxOf(w / a, h)
    val ph = whole + (full - whole) * fill
    val pw = ph * a
    return Rect((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2)
}

/** What the screen may ask of the activity. */
class PlayerDoors(val back: () -> Unit, val turn: () -> Unit, val window: (() -> Unit)?, val settings: () -> Unit, val addSubs: () -> Unit, val light: () -> Float)

@Composable
fun PlayerScreen(player: Player, ui: PlayerState, small: Boolean, spoken: Boolean, doors: PlayerDoors, onPicture: (Rect) -> Unit) {
    val state by player.core.look()
    val chosen by player.settings.now.collectAsState()
    val comp = LocalCompositor.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = with(density) { maxWidth.toPx() }
        val h = with(density) { maxHeight.toPx() }
        // the desktop's one row: lying down, and on anything as wide as a tablet
        val wide = maxWidth >= 600.dp || maxWidth > maxHeight * 1.05f && maxWidth >= 520.dp
        val fill = remember { Animatable(if (chosen.fill) 1f else 0f) }
        val aspect = state.video?.aspect ?: 0f

        LaunchedEffect(chosen.fill, small) { fill.animateTo(if (chosen.fill && !small) 1f else 0f, Motion.spring(Motion.WATCHED)) }
        LaunchedEffect(comp, density.density) { comp?.density = density.density }
        val view = LocalView.current
        LaunchedEffect(comp, w, h) { view.display?.refreshRate?.let { comp?.refresh = it } }
        // (drawn by the compositor: a changed place is only a wish and a new frame)
        LaunchedEffect(comp) {
            androidx.compose.runtime.snapshotFlow { fill.value }.collect {
                comp?.fill = it
                comp?.invalidate()
            }
        }
        LaunchedEffect(w, h, aspect, chosen.fill) { onPicture(pictureRect(w, h, aspect, if (chosen.fill) 1f else 0f)) }

        Picture(player, w, h, aspect) { fill.value }
        val picture = pictureRect(w, h, aspect, fill.value)

        // everything that follows a finger or a clock steps here, only while something shows
        LaunchedEffect(ui, ui.controls, ui.moving) {
            if (ui.controls || ui.moving) while (true) {
                withFrameNanos(ui::frame)
                if (!ui.lively) delay(60)
            }
        }
        // (test builds, to compare: until 0.3.1 every move of a mouse drew this whole screen anew)
        if (com.audiophileheaven.video.gl.Compositor.before) ui.woken.let {}
        // the controls leave by themselves while a video plays; paused, or with a panel open, they stay
        LaunchedEffect(ui.controls, state.paused, ui.panel, ui.holding, spoken, state.phase, ui.stay) {
            if (!ui.stay && ui.controls && !state.paused && ui.panel == null && !ui.holding && !spoken && state.phase == Phase.READY) {
                // (counted here, not as a reason to draw this whole screen anew: a moving mouse says it sixty times a second)
                androidx.compose.runtime.snapshotFlow { ui.woken }.collectLatest {
                    delay(3200)
                    ui.rest()
                }
            }
        }
        LaunchedEffect(ui.pillN) {
            if (ui.pill == null) return@LaunchedEffect
            // (time to read it: a step's word is seen at a glance, a whole sentence is not)
            delay((ui.pill as? Pill.Words)?.let { (1_700 + (reading(it.text.toString()) - 25).coerceAtLeast(0) * 55L).coerceAtMost(6_500) } ?: 900)
            while (ui.holding && ui.pill !is Pill.Words) delay(100)
            ui.dropPill()
        }
        LaunchedEffect(Unit) {
            player.toast.collect { it ->
                if (it != null) {
                    ui.say(it.text)
                    player.hush()
                }
            }
        }

        val cut = WindowInsets.displayCutout.asPaddingValues()
        val dir = LocalLayoutDirection.current
        val side = max(12.dp, max(cut.calculateLeftPadding(dir), cut.calculateRightPadding(dir)) + 4.dp)
        val top = max(12.dp, cut.calculateTopPadding() + 4.dp)
        val foot = if (wide) 12.dp else 20.dp
        val barWidth = min(maxWidth - side * 2, 880.dp)
        var barHeight by remember { mutableFloatStateOf(0f) }
        val barTop = barHeight + with(density) { foot.toPx() }

        // a low screen (a phone lying down, a flip phone's outer screen): the panel takes the whole height and the bar steps back
        val low = wide && maxHeight < 520.dp && maxWidth > maxHeight || barHeight > 0f && maxHeight - with(density) { barTop.toDp() } - top - 24.dp < 260.dp
        val sideways = ui.panel != null && low
        // on tall ones it ends below the title; where that leaves too little the title goes
        val titleFoot = top + 64.dp * density.fontScale.coerceIn(1f, 1.5f)
        val under = maxHeight - with(density) { barTop.toDp() } - titleFoot - 20.dp
        val titleStays = wide && under >= 420.dp
        // (one of the two stands in the lower right corner at a time: the one that leaves goes first)
        var panelThere by remember { mutableStateOf(false) }
        val barShown = ui.controls && !ui.locked && !small && !sideways && !(panelThere && low)
        val bar = rememberPresence(barShown)
        val title = rememberPresence((ui.controls || flash(state.key)) && !ui.locked && !small && !(sideways && maxWidth < 700.dp) && !(ui.panel != null && !sideways && !titleStays))
        val beside = rememberPresence(sideways)
        // the subtitles rise from rest a little quicker than the bar, and come down with it
        val rise = remember { Animatable(0f) }
        LaunchedEffect(barShown) { if (barShown) rise.animateTo(1f, Motion.spring(Motion.TAP)) else rise.animateTo(0f, tween(Motion.FALL_MS, easing = Motion.fall)) }

        // The words keep clear of an open panel: beside it where a line still has room there, else above it, else they wait.
        val open = ui.panel
        val beside0 = with(density) { (if (sideways) (if (wide) maxWidth - 352.dp - side else 0.dp) else if (open == null) maxWidth else (maxWidth + barWidth) / 2 - panelWidth(open, wide, barWidth)).toPx() }
        val letter = SubPlace.FONT * SubPlace.unit(w, h) * chosen.subSize
        val room = if (open == null || beside0 >= 12f * letter) minOf(beside0, w) else w
        val panelTop = if (open != null && room == w) ui.panelAt?.top ?: h else h
        val hides = open != null && room == w && panelTop < h * 0.3f
        val floor = remember { Animatable(0f) }
        LaunchedEffect(panelTop, hides) { floor.animateTo(if (hides) 0f else h - panelTop, Motion.spring(Motion.TAP)) }
        val told by androidx.compose.animation.core.animateFloatAsState(if (hides) 0f else 1f, Motion.spring(Motion.TAP), label = "words")

        // (what mpv draws is part of its picture: it goes above the bar with the same spring, and never over the edge of a filled screen)
        val drawing = player.core.takeIf { it.drawsSubtitles }
        val barNow by rememberUpdatedState(barTop)
        LaunchedEffect(drawing, w, h, aspect) {
            if (drawing != null) androidx.compose.runtime.snapshotFlow {
                val r = pictureRect(w, h, aspect, fill.value)
                val below = h - r.bottom
                val up = maxOf(-below, 0f) + maxOf(rise.value * barNow, floor.value).let { maxOf(it - maxOf(below, 0f), 0f) }
                if (r.height > 0) kotlin.math.round(up / r.height * 200) / 200 else 0f
            }.collect { drawing.liftSubtitles(it) }
        }
        if (drawing == null) Subtitles(player, w, h, picture, barTop, room, { floor.value }, { told }, { if (ui.panelSolid) ui.panelAt else null }) { rise.value }
        if (small) return@BoxWithConstraints

        Fingers(player, ui, w, h, doors, fill = { fill.value }, onPinch = { f -> scope.launch { fill.snapTo(f) } }) { to ->
            // let go: the nearer of the two shapes, on the watched spring, with a word about which
            player.settings.change { it.copy(fill = to) }
            scope.launch { fill.animateTo(if (to) 1f else 0f, Motion.spring(Motion.WATCHED)) }
            ui.say(t(if (to) R.string.player_fills else R.string.player_whole))
        }
        Glow(ui)

        // (where a panel needs its place the card steps aside: two plates of glass over each other read as neither)
        var cardFoot by remember { mutableFloatStateOf(0f) }
        val clash = ui.panel != null && (!wide || (ui.panelAt?.top ?: Float.MAX_VALUE) < cardFoot)
        val card = rememberPresence(chosen.card && ui.controls && !ui.locked && !sideways && !clash)
        // (one line across the screen; it draws in with the same move as what comes to stand beside it)
        val alone = maxWidth - side * 2
        val drawn = if (!wide) alone else lerp(min(alone, maxWidth * 0.8f), min(maxWidth * 0.56f, alone - 364.dp), maxOf(beside.value, card.value))
        // (upright the card hangs under the title, however tall that is: two lines, a chapter, large letters, and for six seconds "Resumed at" below it)
        var titleEnd by remember { mutableFloatStateOf(0f) }
        if (title.value > 0.001f) Title(player, ui, title::value, doors, if (wide) 1 else 2, Modifier.align(Alignment.TopStart).onSizeChanged { titleEnd = it.height.toFloat() }.padding(start = side, top = top).widthIn(max = drawn))
        val lower by androidx.compose.animation.core.animateFloatAsState(if (wide) 0f else with(density) { (titleEnd - (top + 64.dp).toPx()).coerceAtLeast(0f) }, Motion.spring(Motion.WATCHED), label = "card")
        if (card.value > 0.001f) Card(
            player, card::value,
            Modifier.align(if (wide) Alignment.TopEnd else Alignment.TopStart).offset { IntOffset(0, lower.roundToInt()) }.onSizeChanged { cardFoot = it.height.toFloat() }.padding(start = side, end = side, top = if (wide) top else top + 72.dp),
        )
        if (bar.value > 0.001f) {
            CappedType(1.3f) {
                Bar(player, ui, wide, barWidth, bar::value, doors, Modifier.align(Alignment.BottomCenter).padding(bottom = foot).onSizeChanged { barHeight = it.height.toFloat() })
            }
        }
        Panels(player, ui, wide, sideways, { !sideways || bar.value < 0.12f }, { panelThere = it }, maxHeight, barWidth, side, with(density) { barTop.toDp() }, if (titleStays) titleFoot - 4.dp else top, doors)
        TopPill(player, ui, Modifier.align(Alignment.TopCenter).padding(top = if (wide) (if (title.value > 0.5f) top + 60.dp else top + 24.dp) else top + 76.dp, start = side, end = if (sideways) side + 364.dp else if (wide) side + 392.dp * card.value else side))
        LockKey(ui, spoken, Modifier.align(Alignment.BottomCenter).padding(bottom = foot + 24.dp))
        val wrong = ui.wrongForTest ?: state.error
        if (wrong != null) Failed(player, state.phase != Phase.FAILED, "$wrong", Modifier.align(Alignment.Center).padding(horizontal = side))
        else if (state.phase == Phase.OPENING || state.waiting) Waiting(Modifier.align(Alignment.Center))
    }
}

/** True for a moment after each new file: its name shows, whatever the controls do. */
@Composable
private fun flash(key: String): Boolean {
    var on by remember(key) { mutableStateOf(key.isNotEmpty()) }
    LaunchedEffect(key) {
        if (key.isEmpty()) return@LaunchedEffect
        on = true
        delay(2600)
        on = false
    }
    return on
}

/** Where the picture is drawn: the compositor's surface, or the decoder's own when the graphics refused. */
@Composable
private fun BoxScope.Picture(player: Player, w: Float, h: Float, aspect: Float, fill: () -> Float) {
    val comp = LocalCompositor.current
    if (comp != null) {
        AndroidView(factory = { c ->
            SurfaceView(c).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(s: SurfaceHolder) = Unit
                    override fun surfaceChanged(s: SurfaceHolder, f: Int, sw: Int, sh: Int) = comp.setWindow(s.surface, sw, sh)
                    override fun surfaceDestroyed(s: SurfaceHolder) = comp.dropWindow()
                })
            }
        }, modifier = Modifier.fillMaxSize())
    } else {
        val d = LocalDensity.current
        val r = pictureRect(w, h, aspect, fill())
        AndroidView(factory = { c ->
            SurfaceView(c).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(s: SurfaceHolder) = player.plainSurface(s.surface)
                    override fun surfaceChanged(s: SurfaceHolder, f: Int, sw: Int, sh: Int) = Unit
                    override fun surfaceDestroyed(s: SurfaceHolder) = player.plainSurface(null)
                })
            }
        }, modifier = Modifier.offset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }.size(with(d) { r.width.toDp() }, with(d) { r.height.toDp() }))
    }
}

/**
 * All touches on the picture. One finger: a tap answers at once (controls come or go); a second quick one steps back or ahead
 * at the sides and pauses in the middle; sideways seeks; up and down is brightness on the left half and volume on the right;
 * a held finger plays at double speed. Two fingers: the picture's size.
 */
@Composable
private fun Fingers(
    player: Player, ui: PlayerState, w: Float, h: Float, doors: PlayerDoors, fill: () -> Float, onPinch: (Float) -> Unit, onPinchEnd: (Boolean) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val d = LocalDensity.current
    val dir = LocalLayoutDirection.current
    val edges = WindowInsets.systemGestures
    val el = edges.getLeft(d, dir)
    val er = edges.getRight(d, dir)
    val et = with(d) { 28.dp.toPx() }
    val slop = LocalViewConfiguration.current.touchSlop
    val now by rememberUpdatedState(doors)
    val chosen by player.settings.now.collectAsState()
    val step = chosen.step
    Box(
        Modifier.fillMaxSize()
            .semantics {
                contentDescription = t(R.string.player_video)
                // (what a finger does by swiping and double tapping, as words a screen reader or a switch can choose)
                fun act(name: String, f: () -> Unit) = CustomAccessibilityAction(name) { f(); true }
                if (ui.locked) onClick(t(R.string.player_show_unlock)) { ui.lockShown = true; true }
                else {
                    onClick(t(R.string.player_toggle)) { ui.toggle(); true }
                    customActions = listOf(
                        act(t(R.string.player_play_pause)) { ui.say(t(if (player.paused) R.string.player_playing else R.string.player_paused)); player.toggle() },
                        act(tn(R.plurals.player_back_seconds, step)) { ui.jump(-step) }, act(tn(R.plurals.player_ahead_seconds, step)) { ui.jump(step) },
                        act(t(R.string.player_louder)) { ui.step(true, true, 0f) }, act(t(R.string.player_quieter)) { ui.step(true, false, 0f) },
                        act(t(R.string.player_brighter)) { ui.step(false, true, ui.brightness ?: now.light()) }, act(t(R.string.player_darker)) { ui.step(false, false, ui.brightness ?: now.light()) },
                    )
                }
                isTraversalGroup = true
                traversalIndex = -1f
            }
            .pointerInput(ui, w, h) { wheelAndHover(player, ui) }
            .pointerInput(ui, w, h, el, er) {
                var lastUp = 0L
                var lastX = 0f
                var chain = 0
                var hadControls = false
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (ui.locked) {
                        waitUp()
                        ui.lockShown = true
                        return@awaitEachGesture
                    }
                    val start = down.position
                    val edge = start.x < el || start.x > w - er || start.y < et || start.y > h - et
                    var kind = Kind.TAP
                    var speedBefore = 1f
                    var pinch0 = 0f
                    var fill0 = 0f
                    var startLevel = 0f
                    var startMs = 0L
                    var pos = start
                    try {
                        while (true) {
                            val left = if (kind == Kind.TAP) (down.uptimeMillis + HOLD_MS - System.nanoTime() / 1_000_000 - clockOff()).coerceAtLeast(1) else Long.MAX_VALUE / 4
                            val e = withTimeoutOrNull(if (kind == Kind.TAP) left else 60_000) { awaitPointerEvent() }
                            if (e == null) {
                                if (kind == Kind.TAP && !player.paused && player.core.state.value.phase == Phase.READY) {
                                    kind = Kind.FAST
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    speedBefore = player.core.state.value.speed
                                    player.setSpeed(FAST, quiet = true)
                                    ui.holding = true
                                    ui.say(t(R.string.player_fast, Player.speedWord(FAST)))
                                } else if (kind == Kind.TAP) kind = Kind.NOTHING
                                continue
                            }
                            val pressed = e.changes.filter { it.pressed }
                            if (pressed.size >= 2 && (kind == Kind.TAP || kind == Kind.PINCH)) {
                                val span = (pressed[0].position - pressed[1].position).getDistance()
                                if (kind != Kind.PINCH) {
                                    kind = Kind.PINCH
                                    pinch0 = span
                                    fill0 = fill()
                                } else if (pinch0 > 10f) onPinch((fill0 + (span / pinch0 - 1f) * 1.7f).coerceIn(-0.04f, 1.04f))
                                e.changes.forEach { it.consume() }
                                continue
                            }
                            val c = e.changes.firstOrNull { it.id == down.id }
                            if (c == null || !c.pressed) {
                                // (an up that somebody already used is no up: the phone took the touch over, for a notification or
                                // its own edge gesture. Then it was no tap, and no seek)
                                if (c?.isConsumed == true && (kind == Kind.TAP || kind == Kind.SEEK)) {
                                    if (kind == Kind.SEEK) ui.letGo()
                                    kind = Kind.NOTHING
                                }
                                e.changes.forEach { it.consume() }
                                if (pressed.isNotEmpty()) continue
                                break
                            }
                            pos = c.position
                            val move = pos - start
                            if (kind == Kind.TAP && move.getDistance() > slop && !edge) {
                                if (abs(move.x) > abs(move.y) * 1.2f) {
                                    if (player.core.state.value.durationMs > 0) {
                                        kind = Kind.SEEK
                                        ui.dragStart()
                                        startMs = ui.dragTo ?: 0
                                    } else kind = Kind.NOTHING
                                } else {
                                    kind = if (start.x < w / 2) Kind.LIGHT else Kind.VOLUME
                                    ui.holding = true
                                    startLevel = if (kind == Kind.LIGHT) ui.brightness ?: now.light() else player.volume()
                                }
                            } else if (kind == Kind.TAP && move.getDistance() > slop) kind = Kind.NOTHING
                            if (c.positionChanged()) c.consume()
                            // (from where the finger began to count, so nothing leaps when the direction is clear)
                            val dx = move.x - slop * sign(move.x)
                            val dy = move.y - slop * sign(move.y)
                            when (kind) {
                                Kind.SEEK -> {
                                    val dur = player.core.state.value.durationMs
                                    val span = (dur / 3).coerceIn(60_000, 300_000)
                                    ui.drag(startMs + (dx / w * span).toLong(), pill = true)
                                }
                                Kind.LIGHT -> ui.lightTo(startLevel - dy / (h * 0.75f), now.light())
                                Kind.VOLUME -> ui.volumeTo(startLevel - dy / (h * 0.75f))
                                else -> Unit
                            }
                        }
                    } finally {
                        when (kind) {
                            Kind.SEEK -> ui.dragEnd()
                            Kind.LIGHT, Kind.VOLUME -> ui.holding = false
                            Kind.FAST -> {
                                ui.holding = false
                                player.setSpeed(speedBefore, quiet = true)
                                ui.dropPill()
                            }
                            Kind.PINCH -> onPinchEnd(fill() > 0.5f)
                            else -> Unit
                        }
                    }
                    if (kind != Kind.TAP) {
                        lastUp = 0
                        return@awaitEachGesture
                    }
                    // a tap: answered now; a second one soon after turns the answer back and does its own thing
                    val t = System.nanoTime() / 1_000_000
                    val sideOf = if (start.x < w * 0.36f) -1 else if (start.x > w * 0.64f) 1 else 0
                    val quick = t - lastUp < DOUBLE_MS && abs(start.x - lastX) < w * 0.25f
                    lastUp = t
                    lastX = start.x
                    if (!quick) {
                        chain = 0
                        hadControls = ui.controls
                        ui.toggle()
                        return@awaitEachGesture
                    }
                    if (chain == 0 && ui.controls != hadControls) if (hadControls) ui.wake() else ui.rest()
                    chain++
                    if (sideOf == 0) {
                        if (chain == 1) player.toggle()
                    } else {
                        ui.jump(sideOf * player.settings.value.step)
                        ui.litSide = sideOf
                        ui.litN++
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                }
            },
    )
}

private enum class Kind { TAP, SEEK, LIGHT, VOLUME, FAST, PINCH, NOTHING }

private const val HOLD_MS = 420L
private const val DOUBLE_MS = 280L
private const val FAST = 2f

private fun sign(f: Float) = if (f > 0) 1f else if (f < 0) -1f else 0f

/** Event times count the phone's uptime; System.nanoTime does too, on every Android phone. Kept apart in case one differs. */
private fun clockOff() = android.os.SystemClock.uptimeMillis() - System.nanoTime() / 1_000_000

private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.waitUp() {
    do {
        val e = awaitPointerEvent()
        e.changes.forEach { it.consume() }
    } while (e.changes.any { it.pressed })
}

/** A mouse (Chromebooks, tablets with a desk): moving it brings the controls, its wheel is the volume. */
private suspend fun PointerInputScope.wheelAndHover(player: Player, ui: PlayerState) = awaitPointerEventScope {
    var last = Offset.Unspecified
    var since = 0L
    val far = 8.dp.toPx()
    while (true) {
        val e = awaitPointerEvent(PointerEventPass.Initial)
        val c = e.changes.firstOrNull() ?: continue
        if (e.type == PointerEventType.Scroll) {
            ui.volumeBy(-c.scrollDelta.y * 0.04f)
            c.consume()
        } else if (e.type == PointerEventType.Move && c.type == PointerType.Mouse && !c.pressed && !ui.locked) {
            // (a hand that moves it, not a mouse that trembles where it lies: so far within half a second)
            if (last == Offset.Unspecified || c.uptimeMillis - since > 500) {
                last = c.position
                since = c.uptimeMillis
            } else if ((c.position - last).getDistance() > far) {
                last = c.position
                since = c.uptimeMillis
                ui.wake()
            }
        }
    }
}

/** The side a double tap touched lights up softly and lets go again. */
@Composable
private fun Glow(ui: PlayerState) {
    val a = remember { Animatable(0f) }
    LaunchedEffect(ui.litN) {
        if (ui.litN == 0) return@LaunchedEffect
        a.animateTo(1f, Motion.spring(Motion.TAP))
        a.animateTo(0f, tween(420, easing = Motion.glide))
    }
    if (a.value > 0.002f) Canvas(Modifier.fillMaxSize()) {
        val left = ui.litSide < 0
        drawRect(
            Brush.radialGradient(
                listOf(Color.White.copy(alpha = 0.13f * a.value), Color.Transparent),
                center = Offset(if (left) 0f else size.width, size.height / 2), radius = size.width * 0.34f,
            )
        )
    }
}

@Composable
private fun Title(player: Player, ui: PlayerState, alpha: () -> Float, doors: PlayerDoors, lines: Int, modifier: Modifier) {
    val p by player.playing.collectAsState()
    val s by player.core.look()
    val resumed by player.resumed.collectAsState()
    val item = p.item ?: return
    CappedType(1.5f) {
        Column(modifier.semantics { isTraversalGroup = true; traversalIndex = -3f }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Glass("title", alpha) {
                Row(Modifier.solid().heightIn(min = 52.dp).padding(end = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    BarButton(Ic.BACK, t(R.string.player_library), glyph = 24.dp, onClick = doors.back)
                    Column(Modifier.weight(1f, fill = false).padding(vertical = 8.dp)) {
                        // (the file's own title only when it says more than its name)
                        val own = s.title.takeIf { it.isNotBlank() && !item.source.name.startsWith(it) }
                        Txt(own ?: item.title, Type.title, maxLines = lines)
                        if (s.chapters.isNotEmpty()) ChapterNow(s.chapters, ui)
                    }
                    if (p.items.size > 1) Txt("${p.index + 1} / ${p.items.size}", Type.meta, Tok.muted, Modifier.padding(start = 14.dp).clearAndSetSemantics { contentDescription = t(R.string.player_video_of, p.index + 1, p.items.size) }, maxLines = 1)
                }
            }
            val chip = rememberPresence(resumed > 0 && recent(resumed, s.key))
            if (chip.value > 0.001f) Glass("resumed", { chip.value * alpha() }) {
                Row(Modifier.solid().padding(start = 18.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    // (the key keeps its words whole; what stands before it takes a second line where both are too long)
                    Txt(t(R.string.player_resumed, Names.time(resumed)), Type.toast, Tok.soft, Modifier.weight(1f, fill = false).padding(vertical = 8.dp))
                    Box(Modifier.heightIn(min = 48.dp).press { player.startOver() }.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) { Txt(t(R.string.player_start_over), Type.toast.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(800))) }
                }
            }
        }
    }
}

/** "4 of 15 · Seasons" under the title, on files that have chapters. */
private fun chapterLine(chapters: List<com.audiophileheaven.video.core.Chapter>, at: Long): String? {
    if (chapters.isEmpty()) return null
    val i = chapters.indexOfLast { it.startMs <= at + 200 }.coerceAtLeast(0)
    return t(R.string.player_chapter_of, i + 1, chapters.size) + chapters[i].title.let { if (it.isBlank()) "" else " · $it" }
}

/** True for six seconds from the moment a file was taken up again. */
@Composable
private fun recent(at: Long, key: String): Boolean {
    var on by remember(at, key) { mutableStateOf(true) }
    LaunchedEffect(at, key) {
        delay(6000)
        on = false
    }
    return on
}

/** The information card: five plain lines of truth, as on the desktop. */
@Composable
private fun Card(player: Player, alpha: () -> Float, modifier: Modifier) {
    val s by player.core.look()
    val out by player.outputs.now.collectAsState()
    Glass("card", alpha, modifier.widthIn(max = 380.dp)) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val v = s.video
            val a = s.audio
            // (not known yet, or there is nothing to know)
            val none = if (s.phase == Phase.OPENING) t(R.string.card_opening) else if (s.phase == Phase.READY && s.error == null) "…" else t(R.string.card_none)
            val look by player.clarity.collectAsState()
            val rows = listOfNotNull(
                t(R.string.card_video) to if (v == null) none else listed(listOfNotNull(
                    "${v.codec} ${v.width}×${v.height}",
                    if (v.fps > 0) "${Names.fps(v.fps)} fps" else null,
                    if (v.dolby > 0) "Dolby Vision ${v.dolby}".let { if (v.wrongColours) t(R.string.card_colours, it) else it }
                    else if (v.hdr.ordinal > 0) (if (v.hdr.ordinal == 1) "HDR10" else "HLG") else null,
                )),
                t(R.string.card_decoder) to if (v == null || v.decoder.isEmpty()) none else
                    (t(if (v.hardware) R.string.card_hardware else R.string.card_software) + (if (v.decoder == "software") "" else " · ${v.decoder}")).let { if (v.note != null) t(R.string.with_note, it, "${v.note}") else it },
                t(R.string.card_sound) to when {
                    a != null -> listed(listOf("${a.codec} ${khz(a.rate)} kHz ${channels(a.channels)}", bits(a.format)))
                    s.phase == Phase.OPENING || s.phase == Phase.FAILED -> none
                    s.tracks.none { it.kind == com.audiophileheaven.video.core.TrackKind.AUDIO } -> t(R.string.sound_none)
                    s.soundNote != null -> t(R.string.sound_no_decoder)
                    else -> none
                },
                t(R.string.card_output) to "${out.name} · ${t(R.string.card_mixer)}",
                if (look.look == Clarity.ORIGINAL) null else t(R.string.more_clarity) to look.look.word.let { w -> player.enlarged().let { if (it > 0) t(R.string.list_and, w, t(R.string.card_enlarged, dec(it.toDouble(), 2))) else w } },
            )
            // (the names grow with the letters somebody has chosen on the phone, and with the language: as wide as the longest of them, or they would be cut off)
            val density = androidx.compose.ui.platform.LocalDensity.current
            val paper = androidx.compose.ui.text.rememberTextMeasurer()
            val style = Type.meta.spoken()
            val names = rows.map { it.first } + listOf(t(R.string.card_motion), t(R.string.card_render))
            val widest = remember(names, density.density, density.fontScale) { with(density) { names.maxOf { paper.measure(it, style, maxLines = 1).size.width }.toDp() } }
            val name = Modifier.width(maxOf(66.dp * density.fontScale.coerceIn(1f, 1.6f), widest + 12.dp))
            for ((n, row) in rows.withIndex()) {
                Row {
                    Txt(row.first, Type.meta, Tok.muted, name, maxLines = 1)
                    Txt(row.second, Type.mono, Tok.soft, maxLines = 3)
                }
                // (always there while 60 or 120 is chosen: what is made, or why nothing is. Second, so that it stays above the bar in the largest letters too)
                if (n == 0 && player.settings.now.collectAsState().value.motion > 0 && player.canMove) Row {
                    Txt(t(R.string.card_motion), Type.meta, Tok.muted, name, maxLines = 1)
                    Moves(player)
                }
            }
            Row {
                Txt(t(R.string.card_render), Type.meta, Tok.muted, name, maxLines = 1)
                Counts(player)
            }
        }
    }
}

/** Looked at once a second, and nothing around it is drawn anew for it. */
@Composable
private fun Counts(player: Player) {
    fun words() = (player.core.state.value.let { t(R.string.card_counts, it.shown, it.dropped) } + " · " + t(R.string.card_core, player.core.name)).let { if (player.compositor.value == null) t(R.string.list_and, it, t(R.string.card_straight)) else it }
    var now by remember { mutableStateOf(words()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); now = words() } }
    Txt(now, Type.mono, Tok.soft, maxLines = 3)
}

/** The same for smooth motion, from the engine's own count; it stands still while the film does. */
@Composable
private fun Moves(player: Player) {
    val now by player.motion.collectAsState()
    val state by player.engine.collectAsState()
    var made by remember { mutableStateOf(player.motionMade) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            if (!player.core.state.value.paused) made = player.motionMade
        }
    }
    Txt(com.audiophileheaven.video.play.Ease.card(now, state, player.filmRate, made), Type.mono, Tok.soft, maxLines = 3)
}

fun khz(r: Int): String = if (r % 1000 == 0) "${r / 1000}" else dec(r / 1000.0, 1)
fun channels(n: Int): String = when (n) { 1 -> t(R.string.card_mono); 2 -> t(R.string.card_stereo); 6 -> "5.1"; 8 -> "7.1"; else -> tn(R.plurals.card_channels, n) }

/** How long a sentence is to read, in our letters: one Chinese or Japanese sign says as much as two of them, and more. */
private fun reading(text: String) = text.sumOf { if (it >= '\u2E80') 2L else 1L }

/** "16-bit" as the cores write it, in words; "float" and the like stay as they are. */
private fun bits(format: String) = format.removeSuffix("-bit").toIntOrNull()?.takeIf { format.endsWith("-bit") }?.let { t(R.string.card_bits, it) } ?: format

/** The desktop's control bar. Sideways: the seek line, then one row. Upright: the seek line, the transport, the tools. */
@Composable
private fun Bar(player: Player, ui: PlayerState, wide: Boolean, width: Dp, alpha: () -> Float, doors: PlayerDoors, modifier: Modifier) {
    val s by player.core.look()
    val c by player.settings.now.collectAsState()
    val p by player.playing.collectAsState()
    val part by player.part.now.collectAsState()
    val many = p.items.size > 1
    val playing = !s.paused && s.phase != Phase.ENDED && s.phase != Phase.FAILED
    fun act(f: () -> Unit) = { ui.wake(); f() }
    Glass("bar", alpha, modifier.width(width).semantics { isTraversalGroup = true }) {
        Column(Modifier.solid().padding(horizontal = if (wide) 10.dp else 8.dp).padding(top = 6.dp, bottom = if (wide) 6.dp else 8.dp)) {
            // (sideways the volume stands beside the seek line, as on the desktop. Under it, a press a little too low set the volume)
            val volume = volumeInBar(wide, width)
            Row(Modifier.padding(horizontal = 6.dp).height(if (wide) 42.dp else 40.dp), verticalAlignment = Alignment.CenterVertically) {
                val d = s.durationMs
                Gone(player, ui, d, c.remaining)
                // (a screen reader says every change of what it rests on: while a film plays it hears of whole minutes only)
                val now = if (d > 120_000) 60_000L else 20_000L
                fun told() = if (playing && ui.dragTo == null) ui.clock / now * now else ui.clock
                Slider(
                    { ui.progress }, t(R.string.player_position), { if (d <= 0) "" else t(R.string.player_position_of, if (playing && told() == 0L) t(R.string.player_beginning) else Names.spoken(told()), Names.spoken(d)) }, Modifier.weight(1f).height(48.dp).padding(horizontal = 8.dp).onSizeChanged { ui.linePx = it.width.toFloat() }, Tok.gold,
                    marks = if (d > 0) s.chapters.drop(1).map { it.startMs.toFloat() / d } else emptyList(),
                    part = part?.takeIf { d > 0 }?.let { androidx.compose.ui.geometry.Offset(it.from.toFloat() / d, if (it.to < 0) -1f else it.to.toFloat() / d) },
                    onStart = { if (d > 0) ui.dragStart() },
                    onMove = { f -> if (d > 0) ui.drag((f * d).toLong(), pill = false) },
                    onEnd = { ui.dragEnd() },
                    told = { if (d > 0) told().toFloat() / d else 0f }, steps = (d / 30_000).toInt().coerceIn(19, 199),
                )
                Clock(if (d > 0) Names.time(d) else "–:––", Names.time(d), Alignment.CenterEnd, Tok.muted, t(R.string.player_length, Names.spoken(d))) { player.settings.change { it.copy(remaining = !it.remaining) } }
                if (volume) VolumeTrack(player, ui)
            }
            val chapters = s.chapters.isNotEmpty()
            if (wide) {
                val room = width - 20.dp
                val need = 54.dp + 48.dp * (2 + 2 + 5 + if (chapters) 1 else 0)
                val tight = room < need
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BarButton(Ic.PREV, t(R.string.video_previous), enabled = many, onClick = act { player.next(false) })
                    PlayButton(playing, 54.dp, 32.dp, onClick = act { player.toggle() })
                    BarButton(Ic.NEXT, t(R.string.video_next), enabled = many, onClick = act { player.next(true) })
                    if (!tight) {
                        BarButton(Ic.SHUFFLE, t(R.string.player_shuffle), toggle = c.shuffle, onClick = act { player.shuffle(!c.shuffle) })
                        BarButton(Ic.REPEAT, t(R.string.player_repeat), toggle = c.repeat, onClick = act { player.repeat(!c.repeat) })
                    }
                    Spacer(Modifier.weight(1f))
                    Tools(ui, chapters, playlist = room >= need - 96.dp, doors)
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                    BarButton(Ic.SHUFFLE, t(R.string.player_shuffle), toggle = c.shuffle, onClick = act { player.shuffle(!c.shuffle) })
                    BarButton(Ic.PREV, t(R.string.video_previous), 52.dp, 28.dp, enabled = many, onClick = act { player.next(false) })
                    PlayButton(playing, 62.dp, 36.dp, onClick = act { player.toggle() })
                    BarButton(Ic.NEXT, t(R.string.video_next), 52.dp, 28.dp, enabled = many, onClick = act { player.next(true) })
                    BarButton(Ic.REPEAT, t(R.string.player_repeat), toggle = c.repeat, onClick = act { player.repeat(!c.repeat) })
                }
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) { Tools(ui, chapters, playlist = true, doors) }
            }
        }
    }
}

@Composable
private fun Tools(ui: PlayerState, chapters: Boolean, playlist: Boolean, doors: PlayerDoors) {
    if (chapters) BarButton(Ic.CHAPTERS, Panel.CHAPTERS.title, open = ui.panel == Panel.CHAPTERS) { ui.open(Panel.CHAPTERS) }
    if (playlist) BarButton(Ic.PLAYLIST, Panel.PLAYLIST.title, open = ui.panel == Panel.PLAYLIST) { ui.open(Panel.PLAYLIST) }
    BarButton(Ic.SUBS, Panel.SUBS.title, open = ui.panel == Panel.SUBS) { ui.open(Panel.SUBS) }
    BarButton(Ic.SOUND, Panel.SOUND.title, open = ui.panel == Panel.SOUND) { ui.open(Panel.SOUND) }
    BarButton(Ic.MORE, Panel.MORE.title, open = ui.panel == Panel.MORE) { ui.open(Panel.MORE) }
    BarButton(Ic.TURN, t(R.string.player_turn)) {
        ui.wake()
        doors.turn()
    }
}

@Composable
private fun VolumeTrack(player: Player, ui: PlayerState) {
    var v by remember { mutableFloatStateOf(player.volume()) }
    // (each look is a question to Android: often only while it moves)
    LaunchedEffect(ui.controls, ui.pillN) { while (true) { v = player.volume(); delay(if (ui.moving) 100 else 800) } }
    var before by remember { mutableFloatStateOf(0.4f) }
    var beforeOf by remember { mutableStateOf("") }
    var stood by remember { mutableDoubleStateOf(Double.NaN) }
    // (between the seek line's end and the speaker lie the end time and this: a slip past the end does not reach the volume)
    BarButton(if (v <= 0.001f) Ic.MUTED else Ic.VOLUME, t(if (v <= 0.001f) R.string.player_unmute else R.string.player_mute), glyph = 22.dp, modifier = Modifier.padding(start = 10.dp)) {
        if (v > 0.001f) {
            before = v
            beforeOf = player.soundGoes
            stood = player.dacStands
            ui.volumeTap(0f)
        } else ui.volumeTap(if (beforeOf == player.soundGoes) Loud.again(before, stood, player.dacStands) else minOf(before, 0.25f))
    }
    Slider({ v }, t(R.string.player_volume), { t(R.string.player_volume_percent, (v * 100).roundToInt()) }, Modifier.width(100.dp).height(48.dp), onStart = { ui.holding = true }, onMove = { v = it; ui.volumeTo(it) }, onEnd = { ui.holding = false; ui.wake() })
    // (it ends as far from the bar's edge as the time on the other side begins)
    Box(Modifier.padding(start = 10.dp).clearAndSetSemantics { }, contentAlignment = Alignment.CenterEnd) {
        Txt(t(R.string.player_muted), Type.meta, Color.Transparent, maxLines = 1)
        // (a language with a short word for it: as wide as the largest number then)
        Txt(t(R.string.percent, 100), Type.meta, Color.Transparent, maxLines = 1)
        Txt(if (v <= 0.001f) t(R.string.player_muted) else t(R.string.percent, (v * 100).roundToInt()), Type.meta, Tok.muted, maxLines = 1)
    }
}

/** The time gone, or left. By itself: the rest of the bar is not drawn anew every second for it. */
@Composable
private fun Gone(player: Player, ui: PlayerState, d: Long, remaining: Boolean) {
    val left = remaining && d > 0
    Clock(
        if (left) "−" + Names.time(d - ui.clock) else Names.time(ui.clock), (if (remaining) "−" else "") + Names.time(maxOf(d, ui.clock)), Alignment.CenterStart, Tok.text,
        if (left) t(R.string.player_left, Names.spoken(d - ui.clock)) else t(R.string.player_at, Names.spoken(ui.clock)),
    ) { player.settings.change { it.copy(remaining = !it.remaining) } }
}

@Composable
private fun ChapterNow(chapters: List<com.audiophileheaven.video.core.Chapter>, ui: PlayerState) {
    chapterLine(chapters, ui.clock)?.let { Txt(it, Type.meta, Tok.muted, maxLines = 1) }
}

/** A time that keeps its place whatever it says: as wide as the longest it will be. */
@Composable
private fun Clock(text: String, widest: String, align: Alignment, color: Color, spoken: String, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 34.dp).press(spoken, plate = false, onClick = onClick), contentAlignment = align) {
        Txt(widest, Type.time, Color.Transparent, maxLines = 1)
        Txt(text, Type.time, color, maxLines = 1)
    }
}

@Composable
private fun TopPill(player: Player, ui: PlayerState, modifier: Modifier) {
    val on = rememberPresence(ui.pill != null, Motion.TAP)
    var last by remember { mutableStateOf<Pill?>(null) }
    ui.pill?.let { last = it }
    val p = last ?: return
    if (on.value <= 0.001f) return
    // (said aloud: a word about what happened; not the levels, which are said where they are set)
    Glass("pill", { on.value }, modifier.semantics { if (p is Pill.Words) liveRegion = LiveRegionMode.Polite }) {
        Row(Modifier.heightIn(min = 44.dp).padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            when (p) {
                // (never cut: it grows with the language and the letters somebody has chosen)
                is Pill.Words -> Txt(p.text.toString(), Type.toast)
                is Pill.Level -> {
                    Icon(p.icon, Tok.text, 22.dp)
                    Canvas(Modifier.padding(horizontal = 12.dp).size(132.dp, 5.dp)) {
                        val r = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
                        drawRoundRect(Tok.track, cornerRadius = r)
                        drawRoundRect(Tok.fill, size = size.copy(width = maxOf(size.height, size.width * ui.level)), cornerRadius = r)
                    }
                    Box(contentAlignment = Alignment.CenterEnd) {
                        Txt(t(R.string.percent, 100), Type.toast, Color.Transparent)
                        Txt(ui.pillWords(p), Type.toast)
                    }
                }
                is Pill.Seek -> {
                    val s by player.core.look()
                    val at = ui.dragTo ?: ui.clock
                    Txt(Names.time(at), Type.big)
                    Txt((if (p.delta >= 0) "+" else "−") + Names.time(abs(p.delta)), Type.toast, Tok.soft, Modifier.padding(start = 12.dp))
                    s.chapters.getOrNull(s.chapters.indexOfLast { it.startMs <= at + 200 }.coerceAtLeast(0))?.title?.takeIf { it.isNotBlank() }?.let { Txt(it, Type.toast, Tok.muted, Modifier.padding(start = 12.dp).widthIn(max = 220.dp), maxLines = 1) }
                }
            }
        }
    }
}

/** Locked: touches do nothing until this key, which a tap shows for a while. */
@Composable
private fun LockKey(ui: PlayerState, spoken: Boolean, modifier: Modifier) {
    LaunchedEffect(ui.lockShown, ui.locked) {
        if (ui.lockShown) {
            delay(2600)
            ui.lockShown = false
        }
    }
    val on = rememberPresence(ui.locked && (ui.lockShown || spoken), Motion.TAP)
    if (on.value > 0.001f) Glass("lock", { on.value }, modifier) {
        Row(
            Modifier.press(t(R.string.player_unlock_spoken)) {
                ui.locked = false
                ui.lockShown = false
                ui.wake()
            }.heightIn(min = 52.dp).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Ic.LOCK, Tok.text, 22.dp)
            Txt(t(R.string.player_unlock), Type.toast, modifier = Modifier.padding(start = 10.dp))
        }
    }
}

/** Not there yet: a quiet arc that gathers speed, and only after half a second, so quick openings never flicker. */
@Composable
private fun Waiting(modifier: Modifier) {
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(550)
        late = true
    }
    if (!late) return
    val on = rememberPresence(true, Motion.HOVERISH)
    val turn = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = 0L
        val speed = Damped(0f).apply { target = 300f }
        while (true) withFrameNanos { n ->
            val dt = if (last == 0L) 0f else (n - last) / 1e9f
            last = n
            speed.step(dt, 6f)
            turn.floatValue += speed.value * dt
        }
    }
    Canvas(modifier.size(44.dp)) {
        rotate(turn.floatValue) {
            drawArc(Color.White.copy(alpha = 0.75f * on.value), 0f, 90f, false, style = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
    }
}

@Composable
private fun Failed(player: Player, heard: Boolean, words: String, modifier: Modifier) {
    val p by player.playing.collectAsState()
    val on = rememberPresence(true)
    Glass("failed", { on.value }, modifier.widthIn(max = 440.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.solid().padding(20.dp)) {
            Txt(t(if (heard) R.string.player_sound_only else R.string.player_cannot), Type.panel)
            Txt(if (heard) t(R.string.player_sound_goes_on, words) else words, Type.body, Tok.soft, Modifier.padding(top = 6.dp))
            p.item?.let { Txt(it.source.name, Type.mono, Tok.muted, Modifier.padding(top = 10.dp), maxLines = 3) }
        }
    }
}
