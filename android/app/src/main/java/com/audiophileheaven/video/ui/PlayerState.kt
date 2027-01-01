// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.play.Grip
import com.audiophileheaven.video.play.Player

enum class Panel(private val name_: Int) {
    PLAYLIST(R.string.playlist_title), SOUND(R.string.sound_title), SUBS(R.string.subs_title), CHAPTERS(R.string.chapters_title), MORE(R.string.more_title);

    val title get() = t(name_)
}

/** The one line of glass at the top: what a finger is doing right now, or a word about what happened. */
sealed interface Pill {
    /** [text]: a [com.audiophileheaven.video.core.Said], or plain words. */
    data class Words(val text: Any) : Pill
    /** [light]: the screen's, else the sound's. */
    data class Level(val icon: Ic, val light: Boolean = false) : Pill
    data class Seek(val delta: Long) : Pill
}

/** What the player's screen shows besides the picture. Shared by touches, keys and the activity. */
@Stable
class PlayerState(private val player: Player) {
    var controls by mutableStateOf(true)
        private set
    /** Goes up with every sign of life; the controls leave a while after the last one. */
    var woken by mutableIntStateOf(0)
        private set
    var panel by mutableStateOf<Panel?>(null)
    /** Where the open panel is, in the screen's pixels. */
    /** The panel stands there well enough to hide what is behind it. */
    var panelSolid by mutableStateOf(false)
    var panelAt by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var locked by mutableStateOf(false)
    var lockShown by mutableStateOf(false)
    /** A finger holds something: nothing leaves under it. */
    var holding: Boolean
        get() = finger
        set(v) {
            // (every touch begins and ends here)
            finger = v
            grip.lift()
        }
    private var finger by mutableStateOf(false)
    private val grip = Grip()
    /** Whose volume moves now. */
    private var volumeFor = ""
    var pill by mutableStateOf<Pill?>(null)
        private set
    var pillN by mutableIntStateOf(0)
        private set
    /** The level the pill shows (0..1), on its spring. */
    var level by mutableFloatStateOf(0f)
    /** Which side a double tap lit, −1 or 1, and how often. */
    var litSide by mutableIntStateOf(0)
    var litN by mutableIntStateOf(0)
    /** Turned by hand for this file: true sideways, false upright, null as the settings say. */
    var turned by mutableStateOf<Boolean?>(null)
    /** Where the seek line stands, 0..1, and the time beside it. */
    var progress by mutableFloatStateOf(0f)
    /** How long that line is, in the screen's pixels. */
    var linePx = 1000f
        set(v) { field = v.coerceIn(100f, 8000f) }
    var clock by mutableLongStateOf(0L)

    private val line = Damped(0f)
    private val volumeWay = Way()
    private val volume get() = volumeWay.at
    private val light = Damped(0f)
    private var volumeMoves = false
    /** What was asked for last, once the finger rests. */
    private var volumeSent = Float.NaN
    private var lightMoves by mutableStateOf(false)
    private var volumeOn by mutableStateOf(false)
    /** The screen's own light; null: the phone's. */
    var brightness by mutableStateOf<Float?>(null)

    /** Tests only: said as the reason why the video cannot play. */
    var wrongForTest by mutableStateOf<Any?>(null)

    /** Tests only: the controls do not leave by themselves. */
    var stay by mutableStateOf(false)

    fun wake() {
        controls = true
        woken++
    }

    fun rest() {
        controls = false
        panel = null
    }

    fun toggle() {
        if (panel != null) panel = null
        else if (controls) rest()
        else wake()
        woken++
    }

    fun open(p: Panel) {
        panel = if (panel == p) null else p
        wake()
    }

    fun show(p: Pill) {
        pill = p
        pillN++
    }

    fun say(text: Any) = show(Pill.Words(text))

    /** A step's word: how far in all, and where to; once it has landed on its keyframe, where it really is. */
    fun jump(seconds: Int) {
        val sum = player.jump(seconds)
        val sign = if (sum >= 0) "+" else "−"
        val words = { "$sign${kotlin.math.abs(sum)} s · ${Names.time(player.core.positionMs())}" }
        say(words())
        landing = words
    }

    private var landing: (() -> String)? = null

    fun dropPill() {
        pill = null
        // (what the number just shown means on this output: once, and only when the finger is done)
        player.takeRefused()?.let(::say)
    }

    fun newFile() {
        line.snap(0f)
        progress = 0f
        clock = 0
        // (said of the film before, it would be wrong of this one)
        if ((pill as? Pill.Words)?.text in Player.OF_THE_FILM) pill = null
        letGo()
    }

    /** Whatever a finger was doing to the time belongs to the file before, or was taken over by the phone. */
    fun letGo() {
        // (the finger may still be down: what it holds of the volume it goes on holding)
        finger = false
        dragTo = null
        pending = null
        dragKey = ""
    }

    // ---- seeking with a finger: at most one seek on its way, the newest place next ----

    var dragTo by mutableStateOf<Long?>(null)
        private set
    private var pending: Long? = null
    private var sentAt = 0L
    private var dragFrom = 0L
    /** The file the finger began on: a drag never reaches into the next one. */
    private var dragKey = ""

    private fun sameFile() = dragKey.isNotEmpty() && dragKey == player.playing.value.item?.source?.key

    fun dragStart() {
        holding = true
        dragKey = player.playing.value.item?.source?.key.orEmpty()
        dragFrom = player.core.positionMs()
        dragTo = dragFrom
    }

    fun drag(ms: Long, pill: Boolean) {
        if (!sameFile()) return letGo()
        val d = player.core.state.value.durationMs
        val to = ms.coerceIn(0, maxOf(0, d - 1))
        if (to == dragTo) return
        dragTo = to
        pending = to
        if (pill) show(Pill.Seek(to - dragFrom))
    }

    fun dragEnd() {
        holding = false
        val to = dragTo ?: return
        if (!sameFile()) return letGo()
        if (kotlin.math.abs(to - dragFrom) > 150) player.seekTo(to, SeekTo.EXACT)
        pending = null
        dragTo = null
        wake()
    }

    // ---- levels ----

    /** A finger came down on a volume bar and nobody knows yet what it wants: if it is the volume, then of the output that plays now, however long it rests first. */
    fun volumeTouch() {
        grip.holds(player.soundGoes)
    }

    /** A finger on the right half: [v] is where it wants the volume. */
    fun volumeTo(v: Float) {
        // (a level is one output's: a finger that began on the phone's speaker sets nothing on a DAC taken meanwhile)
        if (!grip.holds(player.soundGoes)) {
            volumeOn = false
            return
        }
        volumeFor = player.soundGoes
        // (after a key the number still glides to where the volume is already)
        if (volumeOn && !volumeMoves) volume.snap(player.volume())
        begin()
        volumeMoves = true
        volume.target = v.coerceIn(0f, 1f)
        show(Pill.Level(if (v <= 0.001f) Ic.MUTED else Ic.VOLUME))
    }

    /** A tap that sets the volume (mute, a tenth more): no finger stays on it. */
    fun volumeTap(v: Float) {
        grip.lift()
        volumeTo(v)
        grip.lift()
    }

    /** Where the volume stands now is what its number says from its first frame on. */
    private fun begin() {
        if (volumeOn) return
        volumeSent = Float.NaN
        volumeWay.begin(player.volume())
        level = volume.value
        volumeOn = true
    }

    /** So much more or less than where it is going: the notches of a wheel add up. */
    fun volumeBy(by: Float) = volumeTap((if (volumeOn) volume.target else player.volume()) + by)

    fun volumeKey(up: Boolean) {
        // (a finger that is down somewhere no longer counts until it is lifted: the quieter the key made it stays. Not for "louder": whoever
        // pulls the volume down and brushes that key is still heard)
        if (!up) grip.drop()
        begin()
        val v = player.stepVolume(up)
        volumeMoves = false
        volume.target = v
        show(Pill.Level(if (v <= 0.001f) Ic.MUTED else Ic.VOLUME))
    }

    fun lightTo(v: Float, from: Float) {
        if (!lightMoves) {
            light.snap(from)
            level = from
        }
        lightMoves = true
        light.target = v.coerceIn(0.01f, 1f)
        show(Pill.Level(Ic.SUN, light = true))
    }

    /** The screen's light is the phone's own again. */
    fun ownLight() {
        lightMoves = false
        brightness = null
    }

    /** Louder, brighter and back in tenths, for whoever cannot swipe. */
    fun step(volume: Boolean, up: Boolean, light: Float) {
        val by = if (up) 0.1f else -0.1f
        if (volume) volumeBy(by) else lightTo((if (lightMoves) this.light.target else light) + by, light)
    }

    val moving get() = holding || volumeOn || lightMoves || pill != null

    /** Something follows a finger or settles: every refresh counts. Else a few looks a second are enough. */
    val lively get() = holding || volumeOn || lightMoves || pending != null || dragTo != null || landing != null || kotlin.math.abs(line.value - line.target) > 0.0005f

    private var lastNs = 0L

    /** Once per frame while anything shows: everything that follows something takes one step of its spring. */
    fun frame(ns: Long) {
        val dt = if (lastNs == 0L || ns - lastNs > 100_000_000) 1f / 120 else (ns - lastNs) / 1e9f
        // (the screen was dark, or the app away, in the middle of a move: that move is over)
        if (volumeOn && (!volumeWay.goesOn(ns) || volumeMoves && volumeFor != player.soundGoes)) volumeOn = false
        lastNs = ns
        val s = player.core.state.value
        val d = s.durationMs
        val now = dragTo ?: player.core.positionMs()
        pending?.let { p ->
            if (!s.seeking || ns - sentAt > 250_000_000) {
                pending = null
                sentAt = ns
                player.core.seek(p, SeekTo.NEAREST)
            }
        }
        val t = if (d > 0) (now.toFloat() / d).coerceIn(0f, 1f) else 0f
        line.target = t
        line.step(dt, Motion.FOLLOW)
        // (plain playing moves less than a pixel a frame: then the line is the clock itself)
        val at = if (kotlin.math.abs(line.value - t) < 0.0005f && dragTo == null) t.also { line.snap(it) } else line.value
        // (written only when the line really moves on the screen, by a whole pixel: each write draws the interface again)
        if (kotlin.math.abs(at - progress) >= (if (com.audiophileheaven.video.gl.Compositor.before) 0.0004f else 1f / linePx) || dragTo != null) progress = at
        if (now / 1000 != clock / 1000 || dragTo != null) clock = now
        landing?.let { f ->
            if (pill !is Pill.Words) landing = null
            else if (!s.seeking) {
                pill = Pill.Words(f())
                landing = null
            }
        }
        if (volumeOn) {
            val going = volume.step(dt, Motion.FOLLOW)
            // (it ends where it was sent: silence is silence, not nearly)
            // (a finger that rests asks once, not at every picture)
            val asks = volumeMoves && (going || volumeSent != volume.target)
            val done = !asks || player.setVolume(if (going) volume.value else volume.target)
            if (asks) volumeSent = if (going) Float.NaN else volume.target
            if (!done) grip.drop()
            // (the number is what came of it, not what was wished: Android may hold it back)
            if ((pill as? Pill.Level)?.light == false && (asks || !volumeMoves)) level = if (volumeMoves || !going) player.volume() else volume.value
            if (!done || !going && !holding) {
                volumeOn = false
                player.keepLevels()
            }
        } else if ((pill as? Pill.Level)?.light == false) {
            // (an output that was being asked answers a moment later)
            level = player.volume()
        }
        if (lightMoves) {
            val going = light.step(dt, Motion.FOLLOW)
            brightness = light.value
            if ((pill as? Pill.Level)?.light == true) level = light.value
            if (!going && !holding) lightMoves = false
        }
    }

    fun pillWords(p: Pill): String = when (p) {
        is Pill.Words -> p.text.toString()
        is Pill.Level -> t(R.string.percent, Math.round(level * 100))
        is Pill.Seek -> Names.time(dragTo ?: clock)
    }
}
