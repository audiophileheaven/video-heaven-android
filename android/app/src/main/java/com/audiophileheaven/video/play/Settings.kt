// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import android.content.Context
import android.content.SharedPreferences
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.droid.Decoders
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// (each with its text; on the disk stands the name of the choice itself)
enum class Resume(private val w: Int) { OFF(R.string.resume_off), LONG(R.string.resume_long), ALWAYS(R.string.resume_always); val word get() = t(w) }
enum class Turning(private val w: Int) { VIDEO(R.string.turning_video), PHONE(R.string.turning_phone), WIDE(R.string.turning_wide); val word get() = t(w) }
enum class Leaving(private val w: Int) { WINDOW(R.string.leaving_window), SOUND(R.string.leaving_sound), PAUSE(R.string.leaving_pause); val word get() = t(w) }
enum class Order(private val w: Int) { NAME(R.string.order_name), NEWEST(R.string.order_newest), OLDEST(R.string.order_oldest), LENGTH(R.string.order_longest), SIZE(R.string.order_largest); val word get() = t(w) }
enum class SubStyle(private val w: Int) { SHADOW(R.string.subs_shadow), OUTLINE(R.string.subs_outline), BOX(R.string.subs_box); val word get() = t(w) }

enum class Engine(private val w: Int) { AUTO(R.string.core_automatic), MPV(0), PHONE(R.string.core_android); val word get() = if (w == 0) "mpv" else t(w) }

/** What the viewer chose. One immutable picture of it all; [Settings.change] writes a new one. */
data class Chosen(
    val resume: Resume = Resume.LONG,
    val turning: Turning = Turning.VIDEO,
    val leaving: Leaving = Leaving.WINDOW,
    /** The screen goes off while a video plays: the sound goes on. */
    val soundWithScreenOff: Boolean = true,
    val step: Int = 10,
    val fill: Boolean = false,
    val repeat: Boolean = true,
    val shuffle: Boolean = false,
    val order: Order = Order.NAME,
    val folderList: Boolean = false,
    val subSize: Float = 1f,
    val subStyle: SubStyle = SubStyle.SHADOW,
    val subLang: String = "",
    val decoder: Decoders.Prefer = Decoders.Prefer.AUTO,
    val card: Boolean = false,
    val remaining: Boolean = false,
    /** Folders added by hand (Android's folder picker), as tree addresses. */
    val trees: Set<String> = emptySet(),
    val asked: Boolean = false,
    /** Who plays: mpv, or Android's own decoders alone. Automatic: mpv, as long as it keeps up. */
    val engine: Engine = Engine.AUTO,
    /** A USB DAC gets the film's sound from our own driver. */
    val ownDriver: Boolean = false,
    /** It was said once what that does. */
    val ownTold: Boolean = false,
    /** Where a DAC begins that our driver takes for the first time, in dB below full. */
    val safeDb: Int = Loud.SAFE_DB,
    /** What the graphics chip does for the picture; [Care] says how much of it is done now. */
    val clarity: Clarity = Clarity.ORIGINAL,
    /** Looks that were drawn here before: the graphics driver has their shaders ready. */
    val drawnBefore: Set<String> = emptySet(),
    /** What was too much for this phone ([Care.kept]). */
    val tooMuch: Set<String> = emptySet(),
    /** Pictures a second that smooth motion makes, 0: none. [Ease] says how many are made now. */
    val motion: Int = 0,
    /** What was too much motion for this phone ([Ease.kept]). (Until 0.6.1 "tooFast", from a verdict that was too quick: never read again.) */
    val tooSlow: Set<String> = emptySet(),
    /** Where smooth motion ran well enough, and where the graphics driver refused it or the app ended over it: this version of the app on this version of the system ([Player.HERE]). */
    val motionRan: String = "",
    /** What the look at the engine said ([com.audiophileheaven.video.gl.Motion.looked]), and for which versions of app and system: once for each. */
    val motionLooked: String = "",
    val noMotion: String = "",
    /** Interlaced videos are found and shown without comb lines. False: nothing is looked at, but for a video where it was chosen. */
    val combLines: Boolean = true,
    /** Films whose comb lines were too much work for this phone ([Combs]). */
    val tooWoven: Set<String> = emptySet(),
    /** The language chosen for the app, "" as the phone; only until Android 12: from 13 on Android keeps it ([com.audiophileheaven.video.lib.Language]). */
    val language: String = "",
)

class Settings(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _now = MutableStateFlow(read())
    val now: StateFlow<Chosen> = _now
    val value get() = _now.value

    @Synchronized fun change(f: (Chosen) -> Chosen) {
        val c = f(_now.value)
        if (c == _now.value) return
        _now.value = c
        p.edit().apply {
            putString("resume", c.resume.name); putString("turning", c.turning.name); putString("leaving", c.leaving.name)
            putBoolean("soundWithScreenOff", c.soundWithScreenOff); putInt("step", c.step); putBoolean("fill", c.fill)
            putBoolean("repeat", c.repeat); putBoolean("shuffle", c.shuffle); putString("order", c.order.name); putBoolean("folderList", c.folderList)
            putFloat("subSize", c.subSize); putString("subStyle", c.subStyle.name); putString("subLang", c.subLang)
            putString("decoder", c.decoder.name); putBoolean("card", c.card); putBoolean("remaining", c.remaining)
            putStringSet("trees", c.trees); putBoolean("asked", c.asked); putString("engine", c.engine.name); putBoolean("ownDriver", c.ownDriver)
            putBoolean("ownTold", c.ownTold); putInt("safeDb", c.safeDb); putString("clarity", c.clarity.name); putStringSet("drawnBefore", c.drawnBefore); putStringSet("tooMuch", c.tooMuch)
            putInt("motion", c.motion); putStringSet("tooSlow", c.tooSlow); remove("tooFast"); putString("motionRan", c.motionRan); putString("motionLooked", c.motionLooked); putString("noMotion", c.noMotion); putStringSet("tooWoven", c.tooWoven); putBoolean("combLines", c.combLines); putString("language", c.language)
        }.apply()
    }

    private inline fun <reified E : Enum<E>> pick(key: String, or: E): E = p.getString(key, null)?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: or

    private fun read(): Chosen = Chosen().let { d ->
        Chosen(
            pick("resume", d.resume), pick("turning", d.turning), pick("leaving", d.leaving), p.getBoolean("soundWithScreenOff", d.soundWithScreenOff),
            p.getInt("step", d.step).coerceIn(5, 60), p.getBoolean("fill", d.fill), p.getBoolean("repeat", d.repeat), p.getBoolean("shuffle", d.shuffle),
            pick("order", d.order), p.getBoolean("folderList", d.folderList), p.getFloat("subSize", d.subSize), pick("subStyle", d.subStyle),
            p.getString("subLang", d.subLang)!!, pick("decoder", d.decoder), p.getBoolean("card", d.card), p.getBoolean("remaining", d.remaining),
            p.getStringSet("trees", d.trees)!!.toSet(), p.getBoolean("asked", d.asked), pick("engine", d.engine), p.getBoolean("ownDriver", d.ownDriver),
            p.getBoolean("ownTold", d.ownTold), p.getInt("safeDb", d.safeDb).coerceIn(Loud.SAFE_MIN, Loud.SAFE_MAX), pick("clarity", d.clarity),
            p.getStringSet("drawnBefore", d.drawnBefore)!!.toSet(), p.getStringSet("tooMuch", d.tooMuch)!!.toSet(),
            p.getInt("motion", d.motion).takeIf { it in Ease.CHOICES } ?: 0, p.getStringSet("tooSlow", d.tooSlow)!!.toSet(), p.getString("motionRan", d.motionRan)!!, p.getString("motionLooked", d.motionLooked)!!, p.getString("noMotion", d.noMotion)!!, p.getBoolean("combLines", d.combLines), p.getStringSet("tooWoven", d.tooWoven)!!.toSet(), p.getString("language", d.language)!!,
        )
    }
}
