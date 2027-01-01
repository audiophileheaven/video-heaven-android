// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.listed
import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberPlatformOverscrollFactory
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.VideoCore
import com.audiophileheaven.video.gl.Compositor
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Draws the glass under the panels; null: panels are plain dark. */
val LocalCompositor = staticCompositionLocalOf<Compositor?> { null }

/**
 * Touch answer for everything touchable: it sinks to 97 % and lightens 4 % within the first frame, springs back without a
 * bounce, and the action starts at the release whatever the motion does.
 *
 * [label]: what a screen reader says instead of the words inside (both would be said twice); null: the words themselves.
 * [said]: more for it, such as whether this one is chosen.
 */
@Composable
fun Modifier.press(
    label: String? = null, enabled: Boolean = true, role: Role = Role.Button, plate: Boolean = true, onLong: (() -> Unit)? = null,
    said: SemanticsPropertyReceiver.() -> Unit = {}, onClick: () -> Unit,
): Modifier {
    var down by remember { mutableStateOf(false) }
    var dropped by remember { mutableStateOf(false) }
    val action by rememberUpdatedState(onClick)
    val long by rememberUpdatedState(onLong)
    val deep = if (LocalReducedMotion.current) 0.006f else 0.03f
    val v by animateFloatAsState(if (down) 1f else 0f, Motion.spring(if (down || dropped) Motion.PRESS else Motion.RELEASE), label = "press")
    val seen = Seen.mark()?.also { it.text = label.orEmpty(); it.said = true }
    return with(Seen) { this@press.seen(seen) }
        .graphicsLayer { val s = 1f - deep * v; scaleX = s; scaleY = s }
        .drawWithContent {
            drawContent()
            if (plate && v > 0.001f) drawRect(Color.White.copy(alpha = 0.04f * v))
        }
        .pointerInput(enabled, onLong != null) {
            if (!enabled) return@pointerInput
            var held = false
            detectTapGestures(
                onPress = {
                    held = false
                    dropped = false
                    down = true
                    val up = tryAwaitRelease()
                    dropped = !up || held
                    down = false
                    if (up && !held) action()
                },
                onLongPress = if (onLong == null) null else {
                    { held = true; long?.invoke() }
                },
            )
        }
        .then(
            if (label != null) Modifier.clearAndSetSemantics {
                this.role = role
                contentDescription = label
                if (enabled) onClick { action(); true } else disabled()
                said()
            } else Modifier.semantics(mergeDescendants = true) {
                this.role = role
                if (enabled) onClick { action(); true } else disabled()
                said()
            }
        )
}

/**
 * Touches here do not reach what lies under it. Being touchable is enough for that (of two things that overlap only the upper
 * one hears a touch). It must never use a touch up: the buttons and lists on it give theirs away when somebody around them has
 * used even the smallest movement, and a real finger always trembles.
 */
fun Modifier.solid() = pointerInput(Unit) { }

/**
 * A panel of glass over the picture. The compositor blurs the picture under it and draws its tint, edge and shadow; here only
 * what sits on it. [alpha] may change every frame.
 */
@Composable
fun Glass(id: String, alpha: () -> Float, modifier: Modifier = Modifier, radius: Dp = Tok.panelRadius, content: @Composable BoxScope.() -> Unit) {
    val c = LocalCompositor.current
    val r = with(LocalDensity.current) { radius.toPx() }
    val view = LocalView.current
    val under = remember(c, id, view) { c?.let { Under(it, view, id) } }
    DisposableEffect(under) { onDispose { under?.drop() } }
    Box(
        modifier
            .onGloballyPositioned { p ->
                val at = p.positionInRoot()
                under?.place(at.x, at.y, p.size.width.toFloat(), p.size.height.toFloat(), r)
            }
            .graphicsLayer {
                val a = alpha().coerceIn(0f, 1f)
                this.alpha = a
                under?.alpha(a)
            }
            .clip(RoundedCornerShape(radius))
            .plate(if (c == null) Tok.glassPlain else Tok.glass, radius),
        content = content,
    )
}

/**
 * What our own graphics draw under one plate. They are quicker than the interface, whose frame still has to be drawn: so its
 * values are handed on only when Android says that frame is out. The blur then never comes before the plate and its words.
 */
private class Under(private val c: com.audiophileheaven.video.gl.Compositor, private val view: android.view.View, private val id: String) {
    private class At(val x: Float, val y: Float, val w: Float, val h: Float, val r: Float)

    @Volatile private var at: At? = null
    @Volatile private var a = 0f
    @Volatile private var gone = false
    @Volatile private var waits = false
    private val late = Runnable { hand() }

    fun place(x: Float, y: Float, w: Float, h: Float, r: Float) {
        at = At(x, y, w, h, r)
        soon()
    }

    fun alpha(v: Float) {
        if (v == a) return
        a = v
        soon()
    }

    fun drop() {
        gone = true
        c.dropGlass(id)
    }

    private fun soon() {
        if (waits) return
        waits = true
        runCatching { view.viewTreeObserver.registerFrameCommitCallback(::hand) }
        // (a frame may already be past the point where it takes such wishes, and none may follow it)
        view.removeCallbacks(late)
        view.postDelayed(late, 200)
    }

    /** From the interface's drawing thread, or late from the main one. */
    private fun hand() {
        waits = false
        if (gone) return
        at?.let { c.glass(id, it.x, it.y, it.w, it.h, it.r) }
        c.glassAlpha(id, a)
        if (gone) c.dropGlass(id)
    }
}

/** The glass's own colour and its lit upper edge (white at 7 %, one dp), drawn with what lies on it. */
private fun Modifier.plate(color: Color, radius: Dp) = drawWithCache {
    val r = CornerRadius(radius.toPx())
    val whole = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, r)) }
    val lower = Path().apply { addRoundRect(RoundRect(0f, 1.dp.toPx(), size.width, size.height + 2 * radius.toPx(), r)) }
    val edge = Path.combine(PathOperation.Difference, whole, lower)
    onDrawBehind {
        drawPath(whole, color)
        drawPath(edge, Color.White.copy(alpha = 0.07f))
    }
}

/** A bar button of the desktop: no plate at rest, the lighter plate while its panel is open, a gold dot under a toggle that is on. */
@Composable
fun BarButton(
    icon: Ic, label: String, size: Dp = 48.dp, glyph: Dp = 25.dp, open: Boolean = false, toggle: Boolean? = null, light: Boolean = false,
    enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val plate by animateColorAsState(if (light) Color(0xEBF2F3F5) else if (open) Tok.sel else Tok.sel.copy(alpha = 0f), tween(Motion.GLIDE_MS, easing = Motion.glide), label = "plate")
    val lit by animateFloatAsState(if (toggle == null || toggle) 1f else 0f, tween(Motion.GLIDE_MS, easing = Motion.glide), label = "lit")
    val bright by animateFloatAsState(if (open || toggle == true) 1f else 0f, tween(Motion.GLIDE_MS, easing = Motion.glide), label = "bright")
    Box(
        modifier.size(size)
            .press(
                label, enabled, if (toggle != null) Role.Switch else Role.Button, plate = false,
                said = { if (toggle != null) stateDescription = t(if (toggle) R.string.on else R.string.off) else if (open) stateDescription = t(R.string.opened) }, onClick = onClick,
            )
            .drawBehind { drawCircle(plate) },
        contentAlignment = Alignment.Center,
    ) {
        val ink = if (light) Tok.ink else lerp(Tok.soft, Tok.text, bright).copy(alpha = if (!enabled) 0.35f else if (toggle == null) 1f else 0.55f + 0.45f * lit)
        Canvas(Modifier.size(size)) {
            drawIcon(icon, ink, glyph.toPx())
            if (toggle != null && lit > 0.001f) drawCircle(Tok.gold.copy(alpha = lit), 2.2.dp.toPx(), Offset(this.size.width / 2, this.size.height * 0.84f))
        }
    }
}

/** Play and pause change into each other: one sinks away while the other rises, about 0.12 s. */
@Composable
fun PlayButton(playing: Boolean, size: Dp, glyph: Dp, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val p by animateFloatAsState(if (playing) 1f else 0f, Motion.spring(Motion.TAP), label = "play")
    Box(
        modifier.size(size).press(t(if (playing) R.string.pause else R.string.play), plate = false, onClick = onClick).drawBehind { drawCircle(Color(0xEBF2F3F5)) },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size)) {
            if (p < 0.999f) drawIcon(Ic.PLAY, Tok.ink.copy(alpha = 1f - p), glyph.toPx(), 1f - 0.2f * p)
            if (p > 0.001f) drawIcon(Ic.PAUSE, Tok.ink.copy(alpha = p), glyph.toPx(), 0.8f + 0.2f * p)
        }
    }
}

/** One quiet track, the choice in use on the lighter surface. The surface travels to a new choice on its spring. [chosen]: what was chosen, where something else is in use now: it keeps an outline. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Segments(words: List<String>, on: Int, modifier: Modifier = Modifier, what: String = "", chosen: Int = on, beside: Dp = if (words.size > 5) 7.dp else 11.dp, onPick: (Int) -> Unit) {
    Box(modifier.selectableGroup().clip(RoundedCornerShape(10.dp)).background(Tok.quiet).padding(3.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            words.forEachIndexed { i, w ->
                val plate by animateColorAsState(if (i == on) Tok.sel else Tok.sel.copy(alpha = 0f), tween(Motion.GLIDE_MS, easing = Motion.glide), label = "seg")
                val ink by animateColorAsState(if (i == on) Tok.text else Tok.soft, tween(Motion.GLIDE_MS, easing = Motion.glide), label = "ink")
                val ring by animateColorAsState(if (i == chosen && i != on) Tok.muted else Tok.muted.copy(alpha = 0f), tween(Motion.GLIDE_MS, easing = Motion.glide), label = "ring")
                Box(
                    Modifier.clip(RoundedCornerShape(8.dp)).background(plate).border(1.dp, ring, RoundedCornerShape(8.dp)).press(if (what.isEmpty()) w else t(R.string.choice, what, w), role = Role.RadioButton, said = { selected = i == chosen }) { onPick(i) }.defaultMinSize(44.dp, 42.dp).padding(horizontal = beside),
                    contentAlignment = Alignment.Center,
                ) { Txt(w, Type.choice, ink, maxLines = 1) }
            }
        }
    }
}

/** The desktop's delay control: − | value | +; a touch on the value goes back to 0. [less], [more]: texts that say what the two keys do to [what]. */
@Composable
fun Stepper(value: String, zero: Boolean, what: String, onMinus: () -> Unit, onPlus: () -> Unit, less: Int = R.string.delay_earlier, more: Int = R.string.delay_later, onZero: (() -> Unit)?) {
    Row(Modifier.clip(RoundedCornerShape(10.dp)).background(Tok.quiet).padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp, 42.dp).clip(RoundedCornerShape(8.dp)).press(t(less, what)) { onMinus() }, contentAlignment = Alignment.Center) { Txt("−", Type.row, Tok.soft) }
        Box(
            Modifier.clip(RoundedCornerShape(8.dp)).background(Tok.sel).then(if (onZero == null) Modifier.semantics { contentDescription = t(R.string.delay_value, what, value) } else Modifier.press(t(if (zero) R.string.delay_value else R.string.delay_value_zero, what, value)) { onZero() })
                .defaultMinSize(92.dp, 42.dp).padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Txt(value, Type.choice, Tok.text, maxLines = 1) }
        Box(Modifier.size(48.dp, 42.dp).clip(RoundedCornerShape(8.dp)).press(t(more, what)) { onPlus() }, contentAlignment = Alignment.Center) { Txt("+", Type.row, Tok.soft) }
    }
}

@Composable
fun Switch(on: Boolean) {
    val at by animateFloatAsState(if (on) 1f else 0f, Motion.spring(Motion.HOVERISH), label = "switch")
    val body by animateColorAsState(if (on) Tok.fill else Tok.track, tween(160, easing = Motion.glide), label = "switch")
    val knob by animateColorAsState(if (on) Tok.raised else Tok.muted, tween(160, easing = Motion.glide), label = "knob")
    Canvas(Modifier.size(42.dp, 24.dp)) {
        drawRoundRect(body, cornerRadius = CornerRadius(size.height / 2))
        drawCircle(knob, 9.dp.toPx(), Offset(12.dp.toPx() + at * 18.dp.toPx(), size.height / 2))
    }
}

/** A row that says something and may do something. [on]: chosen, on the lighter surface's bright words. */
@Composable
fun PanelRow(
    title: String, hint: String = "", on: Boolean = false, enabled: Boolean = true, fact: Boolean = false, switch: Boolean? = null, icon: Ic? = null,
    trailing: String = "", onClick: () -> Unit = {},
) {
    val ink by animateColorAsState(
        if (!enabled) Tok.muted.copy(alpha = 0.6f) else if (on || fact || switch == true) Tok.text else Tok.soft, tween(Motion.GLIDE_MS, easing = Motion.glide), label = "row",
    )
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
            .then(
                if (fact || !enabled) Modifier.semantics(mergeDescendants = true) { if (!enabled) disabled() }
                else Modifier.press(
                    listed(listOf(title, hint, trailing).filter { it.isNotEmpty() }), role = if (switch != null) Role.Switch else Role.Button,
                    said = { if (switch != null) stateDescription = t(if (switch) R.string.on else R.string.off) else if (on) selected = true }, onClick = onClick,
                )
            )
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, ink, 22.dp)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Txt(title, Type.row, ink, maxLines = 3)
            // (never cut: a sentence of ours that ends in the middle says nothing, and other languages need more room than English)
            if (hint.isNotEmpty()) Txt(hint, Type.hint, Tok.muted, Modifier.padding(top = 1.dp))
        }
        if (trailing.isNotEmpty()) Txt(trailing, Type.choice, Tok.muted, Modifier.padding(start = 12.dp), maxLines = 1)
        if (switch != null) Box(Modifier.padding(start = 12.dp)) { Switch(switch) }
        else if (on && !fact) Icon(Ic.TICK, Tok.text, 20.dp, Modifier.padding(start = 10.dp))
    }
}

@Composable
fun GroupLabel(text: String) = Txt(text, Type.group, Tok.muted, Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 4.dp))

@Composable
fun Hairline(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().padding(vertical = 5.dp).height(1.dp).background(Tok.line))

/**
 * Is a finger that came down ([d]) on a bar in a panel that scrolls meant for the bar? What it was when it showed that: still down, it moves
 * aside, more than up or down; lifted, it was a tap, short and on one place. Null: it is not, and never will be: the panel took it, it went up
 * or down first, or it only rested here (the sound may have been turned down by a key meanwhile: lifting it must not bring that back).
 * Compose's own waiting for a move aside knows no angle, and goes over to a second finger.
 */
private suspend fun AwaitPointerEventScope.meant(d: PointerInputChange): PointerInputChange? {
    // (added up step by step: should the bar itself move under a finger that rests, that is no way of the finger's)
    var way = Offset.Zero
    while (true) {
        val c = awaitPointerEvent().changes.firstOrNull { it.id == d.id } ?: return null
        if (c.isConsumed) return null
        way += c.position - c.previousPosition
        val far = way.getDistance() > viewConfiguration.touchSlop
        if (!c.pressed && (far || c.uptimeMillis - d.uptimeMillis >= viewConfiguration.longPressTimeoutMillis)) return null
        if (far && kotlin.math.abs(way.x) <= kotlin.math.abs(way.y)) return null
        if (!c.pressed || far) return c.also { it.consume() }
        // (the panel looks at it after the bar)
        awaitPointerEvent(PointerEventPass.Final)
        if (c.isConsumed) return null
    }
}

/** A thin track a finger can press and drag. [value] is read while drawing. [scrolls]: it stands in a panel that scrolls, and takes only what is [meant] for it. */
@Composable
fun Slider(
    value: () -> Float, label: String, state: () -> String, modifier: Modifier = Modifier, color: Color = Tok.fill, marks: List<Float> = emptyList(),
    /** A part that repeats, 0..1: a lighter band with a post at each end (the second below 0 while it is not set). */
    part: Offset? = null,
    onStart: () -> Unit = {}, onMove: (Float) -> Unit, onEnd: (Float) -> Unit, knobAlways: Boolean = false,
    /** For a screen reader: the value it is told (one that runs by itself changes rarely, or it would talk without end), its steps. */
    told: () -> Float = value, steps: Int = 0,
    scrolls: Boolean = false,
) {
    var held by remember { mutableStateOf(false) }
    val grow by animateFloatAsState(if (held) 1f else 0f, Motion.spring(Motion.HOVERISH), label = "grow")
    val start by rememberUpdatedState(onStart)
    val move by rememberUpdatedState(onMove)
    val end by rememberUpdatedState(onEnd)
    Canvas(
        modifier.fillMaxWidth()
            .pointerInput(scrolls) {
                awaitEachGesture {
                    val d = awaitFirstDown()
                    var f = (d.position.x / size.width).coerceIn(0f, 1f)
                    // (told at the first touch, whatever comes of it: a finger that rests here first still belongs to what it came down on)
                    start()
                    try {
                        if (scrolls) {
                            val c = meant(d) ?: return@awaitEachGesture
                            if (!c.pressed) {
                                move(f)
                                return@awaitEachGesture
                            }
                            f = (c.position.x / size.width).coerceIn(0f, 1f)
                        } else d.consume()
                        held = true
                        move(f)
                        while (true) {
                            val e = awaitPointerEvent()
                            val c = e.changes.firstOrNull { it.id == d.id } ?: break
                            f = (c.position.x / size.width).coerceIn(0f, 1f)
                            if (!c.pressed) {
                                c.consume()
                                break
                            }
                            if (c.position != c.previousPosition) {
                                c.consume()
                                move(f)
                            }
                        }
                    } finally {
                        held = false
                        end(f)
                    }
                }
            }
            .semantics {
                contentDescription = label
                stateDescription = state()
                progressBarRangeInfo = ProgressBarRangeInfo(told().coerceIn(0f, 1f), 0f..1f, steps)
                setProgress { start(); move(it); end(it); true }
            },
    ) {
        val v = value().coerceIn(0f, 1f)
        val thick = (4f + 2f * grow).dp.toPx()
        val y = size.height / 2
        val round = CornerRadius(thick / 2)
        drawRoundRect(Tok.track, Offset(0f, y - thick / 2), Size(size.width, thick), round)
        drawRoundRect(color, Offset(0f, y - thick / 2), Size(maxOf(thick, size.width * v), thick), round)
        if (part != null) {
            fun post(f: Float) = drawRoundRect(Tok.text, Offset(size.width * f - 1.5.dp.toPx(), y - 8.dp.toPx()), Size(3.dp.toPx(), 16.dp.toPx()), CornerRadius(1.5.dp.toPx()))
            if (part.y >= 0) drawRect(Tok.text.copy(alpha = 0.28f), Offset(size.width * part.x, y - thick / 2), Size(size.width * (part.y - part.x), thick))
            post(part.x)
            if (part.y >= 0) post(part.y)
        }
        for (m in marks) drawRect(Tok.text.copy(alpha = 0.55f), Offset(size.width * m - 1.dp.toPx(), y - thick / 2 - 2.5.dp.toPx()), Size(1.5.dp.toPx(), thick + 5.dp.toPx()))
        val k = if (knobAlways) 1f else grow
        if (k > 0.01f) drawCircle(if (knobAlways) Tok.text else color, 7.5.dp.toPx() * k, Offset(size.width * v, y))
    }
}

/**
 * What the core says, for the screen: without its counts of pictures. They change many times a second while a film plays, and once more
 * with every picture that is lost: a screen that listened to them drew itself anew for each, and so lost the next one (0.3.2).
 */
@Composable
fun VideoCore.look(): State<CoreState> {
    fun still(s: CoreState) = if (com.audiophileheaven.video.gl.Compositor.before) s else s.copy(shown = 0, dropped = 0)
    val flow = remember(this) { state.map(::still).distinctUntilChanged() }
    return flow.collectAsState(still(state.value))
}

/** Keeps very large font settings from breaking the bar over the picture; everything else follows them in full. */
@Composable
fun CappedType(max: Float, content: @Composable () -> Unit) {
    val d = LocalDensity.current
    androidx.compose.runtime.CompositionLocalProvider(LocalDensity provides Density(d.density, minOf(d.fontScale, max)), content = content)
}

/**
 * Android's edge stretch, with the music app's guard: Compose takes a touch for a drag while the stretch says it is in
 * progress, and it can say so for good after a fling into a list's end. Here it counts for 0.8 s after the last scroll.
 */
@Composable
fun rememberTapSafeOverscroll(): OverscrollFactory {
    val platform = rememberPlatformOverscrollFactory()
    return remember(platform) { TapSafe(platform) }
}

private class TapSafe(private val inner: OverscrollFactory) : OverscrollFactory {
    override fun createOverscrollEffect(): OverscrollEffect = TapSafeEffect(inner.createOverscrollEffect())
    override fun equals(other: Any?) = other is TapSafe && other.inner == inner
    override fun hashCode() = inner.hashCode() * 31 + 1
}

private class TapSafeEffect(private val inner: OverscrollEffect) : OverscrollEffect {
    private var at = 0L
    override fun applyToScroll(delta: Offset, source: NestedScrollSource, performScroll: (Offset) -> Offset): Offset {
        at = SystemClock.uptimeMillis()
        return inner.applyToScroll(delta, source, performScroll)
    }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        at = SystemClock.uptimeMillis()
        try {
            inner.applyToFling(velocity, performFling)
        } finally {
            at = SystemClock.uptimeMillis()
        }
    }

    override val isInProgress get() = inner.isInProgress && SystemClock.uptimeMillis() - at < 800
    override val node: DelegatableNode get() = inner.node
}

/** 0..1 for something that comes and goes: in on a spring from rest, out on the fall. */
@Composable
fun rememberPresence(shown: Boolean, omega: Float = Motion.REVEAL): Animatable<Float, *> {
    val a = remember { Animatable(0f) }
    LaunchedEffect(shown) {
        if (shown) a.animateTo(1f, Motion.spring(omega))
        else a.animateTo(0f, tween(Motion.FALL_MS, easing = Motion.fall))
    }
    return a
}
