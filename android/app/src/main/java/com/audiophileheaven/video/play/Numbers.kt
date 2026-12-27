// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.audiophileheaven.video.BuildConfig
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.mpv.MpvCore
import com.audiophileheaven.video.gl.Compositor
import com.audiophileheaven.video.lib.Names
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What playing costs on this phone, film by film: pictures lost, decoder, core, load, heat, battery. For the hidden page that
 * says where Automatic should change cores (Settings, About: five touches on the version). Stays on the phone; it leaves it
 * only when somebody copies it. Looks once a second while a film plays on the screen, and does nothing else.
 */
class Numbers(private val app: Application, private val player: Player, scope: CoroutineScope) {
    /** One film on one core, as long as nothing about it changed. */
    private class Row(val key: String, val name: String, val core: String, val look: Clarity, val motion: Int) {
        var beat = ""
        var moved = ""
        val began = Date()
        var film = ""
        var decoder = ""
        var colours = ""
        var fps = 0f
        var seconds = 0
        var shown = 0L
        var dropped = 0L
        var worst = 0f
        var speed = 1f
        var cpuMs = 0L
        var wallMs = 0L
        var paints = 0L
        var paintNs = 0L
        var paintMax = 0L
        var gpu = ""
        var gpuMs = 0f
        var gpuPeak = 0f
        var memory = 0
        var amps = 0L
        var ampsN = 0
        var plugged = false
        var heat = 0
        var warm = 0f
        val events = ArrayList<String>()
        /** The time with the controls on the screen, and without. */
        val up = Side()
        val bare = Side()
        var screen = ""
    }

    private class Side {
        var seconds = 0
        var lost = 0L
        var pictures = 0L
        var ns = 0L
        var waitNs = 0L
        var slowest = 0L
        var extra = 0L

        fun words(name: String): String {
            fun f(v: Float) = "%.1f".format(Locale.ROOT, v)
            return "  $name: $seconds s, lost $lost" + if (pictures > 0) "; each picture ${f(ns / 1e6f / pictures)} ms (${f(waitNs / 1e6f / pictures)} of it waiting for the screen), slowest ${f(slowest / 1e6f)} ms; $extra screens between pictures" else ""
        }
    }

    /** What the drawing had counted when it was looked at last: pictures, time, waiting, extra screens. */
    private class Counted(val c: Compositor.Cost?) { val n = c?.pictures ?: 0; val ns = c?.ns ?: 0; val wait = c?.waitNs ?: 0; val extra = c?.extra ?: 0 }
    private var counted = Counted(null) to Counted(null)

    private fun Side.add(from: Counted, to: Counted) {
        if (to.n < from.n) return
        pictures += to.n - from.n
        ns += to.ns - from.ns
        waitNs += to.wait - from.wait
        extra += to.extra - from.extra
        to.c?.let { slowest = maxOf(slowest, it.slowest); it.slowest = 0 }
    }

    private val rows = ArrayList<Row>()
    private val kept = File(app.filesDir, "numbers.txt")
    /** What was measured before the app was last closed. */
    private var before = ""

    private val battery = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val activity = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    init {
        scope.launch(Dispatchers.IO) {
            before = runCatching { kept.readText() }.getOrDefault("").take(30_000)
            var from: Sample? = null
            while (true) {
                delay(1_000)
                val s = player.core.state.value
                if (!player.visible || s.phase != Phase.READY || s.paused || s.video == null) {
                    if (from != null) save()
                    from = null
                    continue
                }
                from = runCatching { look(from) }.getOrNull()
            }
        }
    }

    private class Sample(val key: String, val core: String, val look: Clarity, val motion: Int, val at: Long, val cpu: Long, val shown: Long, val dropped: Long, val paints: Long, val paintNs: Long, val spanAt: Long, val spanDropped: Long)

    private fun look(from: Sample?): Sample {
        val core = player.core
        val s = core.state.value
        val c = player.compositor.value
        val now = Sample(
            s.key, core.name, player.clarity.value.look, made(), SystemClock.elapsedRealtime(), Process.getElapsedCpuTime(), s.shown, s.dropped, c?.paints ?: 0, c?.paintNs ?: 0,
            from?.spanAt ?: SystemClock.elapsedRealtime(), from?.spanDropped ?: s.dropped,
        )
        val counts = Counted(c?.glazed) to Counted(c?.bare)
        val was = counted
        counted = counts
        val v = s.video ?: return now
        val r = row(s.key, core.name, now.look, now.motion)
        r.film = "${v.codec} ${v.width}×${v.height}, ${Names.fps(v.fps)} fps" + when (v.hdr) { Hdr.NONE -> ""; Hdr.PQ -> ", HDR10"; Hdr.HLG -> ", HLG" }
        r.decoder = (if (v.hardware) "phone's chip" else "software") + " (${v.decoder}${if (v.note.isEmpty()) "" else ", " + v.note})"
        // (0.3.1: 4K films were too red where Android guessed their colours. This line shows it)
        r.colours = if (v.hardware && core is MpvCore) core.colours else ""
        r.fps = v.rate
        r.speed = s.speed
        if (from == null || from.key != now.key || from.core != now.core || from.look != now.look || from.motion != now.motion || now.dropped < from.dropped) return now
        r.seconds += ((now.at - from.at + 500) / 1000).toInt()
        r.cpuMs += now.cpu - from.cpu
        r.wallMs += now.at - from.at
        r.shown += (now.shown - from.shown).coerceAtLeast(0)
        r.dropped += now.dropped - from.dropped
        (if (c?.glassUp == true) r.up else r.bare).let { it.seconds += ((now.at - from.at + 500) / 1000).toInt(); it.lost += now.dropped - from.dropped }
        r.up.add(was.first, counts.first)
        r.bare.add(was.second, counts.second)
        c?.let { r.screen = "${it.stands.first}×${it.stands.second} on a screen of ${"%.0f".format(Locale.ROOT, it.refresh)} a second" }
        r.paints += now.paints - from.paints
        r.paintNs += now.paintNs - from.paintNs
        c?.let { r.paintMax = maxOf(r.paintMax, it.takeSlowest()) }
        if (player.settings.value.motion != 0) r.beat = "${"%.0f".format(Locale.ROOT, app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate ?: 0f)} a second" + (c?.wished?.takeIf { it > 0 }?.let { " (asked for ${"%.1f".format(Locale.ROOT, it)})" } ?: "")
        player.moved?.let { r.moved = moved(it) + "; ready ${"%.0f".format(Locale.ROOT, c?.spare ?: 0f)} ms before they are seen" }
        // the same span as the rule that changes cores: four seconds
        var span = now
        if (now.at - from.spanAt >= Pace.SPAN) {
            val lost = (now.dropped - from.spanDropped) / ((if (v.rate in 1f..300f) v.rate else 25f) * s.speed * (now.at - from.spanAt) / 1000f)
            if (r.seconds > 4) r.worst = maxOf(r.worst, lost)
            span = Sample(now.key, now.core, now.look, now.motion, now.at, now.cpu, now.shown, now.dropped, now.paints, now.paintNs, now.at, now.dropped)
        }
        if (r.seconds % 5 == 0) {
            // (mpv stands still until the picture's thread has answered: often only at a film's start)
            if (r.seconds < 30 || r.seconds % 60 == 0) {
                if (core is MpvCore) core.passes()?.let { p -> r.gpuMs = p.ms; r.gpuPeak = maxOf(r.gpuPeak, p.peak); r.gpu = p.words() }
                r.memory = (activity.getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()?.totalPss ?: 0) / 1024
            }
            val a = battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (a != Long.MIN_VALUE) { r.amps += a; r.ampsN++ }
            r.plugged = r.plugged || battery.isCharging
            r.heat = maxOf(r.heat, power.currentThermalStatus)
            r.warm = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.div(10f) ?: 0f
        }
        return span
    }

    /** Pictures a second that smooth motion makes now. */
    private fun made() = player.compositor.value?.smooth?.let { if (it.ready) it.rate else 0 } ?: 0

    /** The motion engine's report in words. */
    private fun moved(m: Map<*, *>): String {
        fun n(k: String) = (m[k] as? Double) ?: 0.0
        fun f(k: String, d: Int = 1) = "%.${d}f".format(Locale.ROOT, n(k))
        return "motion: ${f("out_fps", 0)} pictures a second of ${f("wanted_fps", 0)} wanted; ${f0(100 * n("made"))} % made, ${f0(100 * n("held"))} % the film's own, ${f0(100 * n("smooth"))} % blended; " +
            "missed ${f("late", 0)} (${f("late_ours", 0)} by the engine), ${f("cuts", 0)} cuts; graphics chip ${f("gpu_ms", 2)} ms a beat, 95 of 100 under ${f("gpu_ms_p95", 2)}, allowed ${f("budget_ms", 2)}; " +
            "one pair of pictures ${f("pair_ms", 2)} ms; ${m["size"]}, movement ${m["flow"]}; ${f("memory_mb", 0)} MB; step ${f("level", 0)}" + ((m["reason"] as? String)?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "")
    }

    private fun f0(v: Double) = "%.0f".format(Locale.ROOT, v)

    @Synchronized private fun row(key: String, core: String, look: Clarity = player.clarity.value.look, motion: Int = made()): Row = rows.lastOrNull()?.takeIf { it.key == key && it.core == core && it.look == look && it.motion == motion } ?: Row(key, key.substringAfterLast('/').take(80), core, look, motion).also {
        rows += it
        if (rows.size > 40) rows.removeAt(0)
    }

    /** Why something changed by itself, with the time. */
    @Synchronized fun note(key: String, core: String, what: String) {
        if (key.isEmpty()) return
        val r = row(key, core)
        r.events += SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()) + " " + what
        if (r.events.size > 12) r.events.removeAt(0)
    }

    private fun save() {
        runCatching { kept.writeText(films().ifEmpty { return }) }
    }

    @Synchronized fun forget() {
        rows.clear()
        before = ""
        kept.delete()
    }

    fun head(): String {
        val d = app.getSystemService(Context.DISPLAY_SERVICE).let { it as android.hardware.display.DisplayManager }.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val m = d?.mode
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
        val c = player.settings.value
        return (if (BuildConfig.TRIAL) "Video Heaven trial" else "Audiophile Heaven Video Player") + " ${BuildConfig.VERSION_NAME}, ${Build.SUPPORTED_ABIS.firstOrNull()}\n" +
            "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, $soc, ${Runtime.getRuntime().availableProcessors()} cores\n" +
            "Screen ${m?.physicalWidth}×${m?.physicalHeight}, ${m?.refreshRate?.let { "%.0f".format(Locale.ROOT, it) }} pictures a second\n" +
            "Player core: ${c.engine.word}. Decoder: ${c.decoder.name.lowercase().replaceFirstChar { it.uppercase() }}. Clarity: ${c.clarity.word}." + (if (BuildConfig.MOTION) " Motion: ${if (c.motion == 0) "as filmed" else "${c.motion}"}." else "") + "\n" +
            "Sound goes to: ${player.outputs.now.value.key.substringBefore(':')}, volume ${player.volumeWords()}." + (if (player.graphicsNote.isEmpty()) "" else " Straight to the screen: ${player.graphicsNote}.") + "\n" +
            "Automatic changes when more than 1 picture in 12 (8.3 %) is lost in two spans of ${Pace.SPAN / 1000} s, one after the other."
    }

    @Synchronized private fun films(): String = rows.filter { it.seconds > 0 || it.events.isNotEmpty() }.reversed().joinToString("\n\n") { r ->
        fun f(v: Float) = "%.1f".format(Locale.ROOT, v)
        val all = r.fps * r.speed * r.seconds
        buildString {
            append(SimpleDateFormat("d MMM HH:mm", Locale.ENGLISH).format(r.began)).append("  ").append(r.name).append('\n')
            append("  ${r.film}\n  ${r.core} core, ${r.decoder}; clarity ${r.look.word}${if (r.motion == 0) "" else "; motion ${r.motion} a second"}; ${r.seconds} s watched" + if (r.speed != 1f) " at ${Player.speedWord(r.speed)}" else "").append('\n')
            if (r.colours.isNotEmpty()) append("  colours: ${r.colours}\n")
            append("  lost: ${r.dropped}" + (if (all > 0) " of about ${all.toInt()} (${f(100 * r.dropped / all)} %)" else "") + ", worst 4 s: ${f(100 * r.worst)} %\n")
            if (r.paints > 0) append("  drawing: ${f(r.paintNs / 1e6f / r.paints)} ms each, slowest ${f(r.paintMax / 1e6f)} ms" + (if (r.gpuMs > 0) "; graphics chip ${f(r.gpuMs)} ms, at most ${f(r.gpuPeak)} ms" else "; graphics chip: not told") + "\n")
            if (r.screen.isNotEmpty()) append("  drawn at ${r.screen}\n")
            if (r.up.seconds > 0) append(r.up.words("with the controls") + "\n" + r.bare.words("without them") + "\n")
            if (r.gpu.isNotEmpty()) append("  step by step, in ms: ${r.gpu}\n")
            if (r.beat.isNotEmpty()) append("  screen: ${r.beat}\n")
            if (r.moved.isNotEmpty()) append("  ${r.moved}\n")
            append("  processor: ${if (r.wallMs > 0) 100 * r.cpuMs / r.wallMs else 0} % of one core; memory ${r.memory} MB\n")
            append("  battery: " + (if (r.ampsN > 0) "${r.amps / r.ampsN / 1000} mA" else "not told") + (if (r.plugged) " (charging: says nothing)" else "") + ", ${f(r.warm)} °C; heat: ${HEAT.getOrElse(r.heat) { "?" }}")
            for (e in r.events) append("\n  $e")
        }
    }

    /** What each step of the motion cost when it was last measured (ms on the graphics chip). */
    @Volatile var steps = ""

    fun text(): String = head() + "\n\n" + (if (steps.isEmpty()) "" else "Smooth motion, step by step (ms on the graphics chip):\n" + steps.trim().lines().joinToString("\n") { "  $it" } + "\n\n") + films().ifEmpty { "Nothing measured since the app was opened. Play a film for a minute, then look again." } + if (before.isEmpty()) "" else "\n\nBefore the app was last closed:\n\n$before"

    private companion object {
        val HEAT = listOf("none", "light", "moderate (the phone slows down)", "severe", "critical", "emergency", "shutdown")
    }
}
