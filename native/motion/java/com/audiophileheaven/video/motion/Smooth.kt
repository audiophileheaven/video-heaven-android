// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.motion

import android.opengl.EGL14
import android.opengl.EGLExt
import android.util.Log
import com.audiophileheaven.video.core.Painter
import com.audiophileheaven.video.gl.Motion
import com.audiophileheaven.video.gl.Motion.Companion.LEAD
import com.audiophileheaven.video.gl.Motion.Companion.follows

/** The desktop player's motion engine (ah-interp, GPL: parts of it are Futatabi's), through ../../../../../ahv_motion.c. */
internal object Engine {
    /** The library is in this build and this phone can load it. */
    val there: Boolean by lazy { runCatching { System.loadLibrary("ahv_motion") }.onFailure { Log.i("ahv-motion", "not here: ${it.message}") }.isSuccess }

    external fun make(w: Int, h: Int): Long
    external fun why(): ByteArray
    external fun free(e: Long, lost: Boolean)
    external fun set(e: Long, mode: Int, every: Int, load: Float)
    external fun rate(e: Long, fps: Double): Boolean
    external fun ahead(e: Long): Double
    external fun resize(e: Long, w: Int, h: Int): Boolean
    external fun look(e: Long, upright: Boolean): ByteArray
    external fun begin(e: Long, now: Double): Long
    external fun end(e: Long, slot: Int, seen: Double, media: Double, now: Double)
    external fun still(e: Long, slot: Int, media: Double, now: Double)
    external fun draw(e: Long, now: Double, seen: Double, period: Double, playing: Boolean, fbo: Int, w: Int, h: Int, always: Boolean): Int
    external fun pause(e: Long, on: Boolean, now: Double)
    external fun flush(e: Long, now: Double, film: Boolean)
    external fun shown(e: Long): Double
    external fun stats(e: Long): ByteArray
}

/**
 * The film's pictures go in with the times they belong to, a picture for every beat of the screen comes out. On the compositor's
 * thread, except where it says otherwise. The sound is not touched: mpv hands the pictures over [LEAD] seconds of the film before
 * their sound, and here they are held as long.
 */
/** Made by name, by [Motion.make]: nothing else in the app knows this class. */
class Smooth : Motion {
    /** Any thread. Pictures a second that are wanted, 0: none are made, each of the film's own stands at its time. */
    @Volatile override var rate = 0
    @Volatile override var playing = false
    @Volatile override var speed = 1.0
    @Volatile override var fps = 0.0
    @Volatile override var looked = ""
        private set

    /** The engine's own numbers, once a second while it runs (JSON), for any thread. */
    @Volatile override var report = ""
        private set
    /** Why there is no engine on this phone. */
    @Volatile override var refused = ""
    override val there get() = Engine.there
    @Volatile override var ready = false
        private set
    /** Seconds from one beat of the screen to the next, as Android tells it (never measured by our own drawing: too slow a phone would pass for a slow screen). */
    @Volatile override var period = 1 / 60.0
        private set

    private var e = 0L
    private var w = 0
    private var h = 0
    private var film = -1
    private var place = -1
    /** After a jump: its first picture has not come yet. */
    private var awaited = false
    /** The moment of the film that came last. */
    private var second = Double.NaN
    private var toldRate = 0.0
    private var toldMode = -1
    private var toldEvery = 0
    private var paused = false
    private var reportedAt = 0.0

    private fun s(ns: Long) = ns / 1e9

    /** The engine is made; false: it cannot be, [refused] says why. */
    override fun begin(w: Int, h: Int): Boolean {
        if (e != 0L) return true
        val from = System.nanoTime()
        e = Engine.make(w, h)
        if (e == 0L) {
            refused = Engine.why().toString(Charsets.UTF_8).ifEmpty { "no reason given" }
            Log.w(TAG, "no engine: $refused")
            return false
        }
        this.w = w
        this.h = h
        toldRate = 0.0
        toldMode = -1
        ready = true
        Log.i(TAG, "ready for $w by $h in ${(System.nanoTime() - from) / 1_000_000} ms")
        return true
    }

    /** [lost]: the graphics context is gone already. */
    override fun end(lost: Boolean) {
        if (e != 0L) Engine.free(e, lost)
        e = 0
        ready = false
        report = ""
    }

    /** The film is closed: none of its pictures may come any more. */
    override fun forget() {
        if (e != 0L) Engine.flush(e, s(System.nanoTime()), true)
        film = -1
        second = Double.NaN
    }

    /** The painter has a picture: into the engine, or away with it. */
    override fun take(p: Painter, w: Int, h: Int) {
        val now = s(System.nanoTime())
        val t = p.timing()
        if (w != this.w || h != this.h) {
            check(Engine.resize(e, w, h)) { "no room for motion at $w by $h" }
            this.w = w
            this.h = h
            toldRate = 0.0
        }
        val otherFilm = t.film != film
        if (otherFilm || t.place != place) awaited = true
        film = t.film
        place = t.place
        // (what is held is let go when a picture comes that does not follow the last one: a jump is announced while pictures from before
        // it are still on their way, and two places must never be mixed)
        val each = 1 / (if (fps in 1.0..300.0) fps else 25.0)
        if (otherFilm || !t.again && !follows(second, t.seconds, each)) Engine.flush(e, now, otherFilm)
        if (!t.again) second = t.seconds
        tell()
        pause(now)
        // (paused, mpv draws its own picture once more, which is ahead of the one on the screen: only the first after a jump, one that was
        // already on its way, or another look is one to show)
        val still = paused && (awaited && !t.again || t.asked)
        if (!still && (t.again || paused && t.seenNs == 0L)) return p.skip()
        if (!t.again) awaited = false
        val at = Engine.begin(e, now)
        if (at == 0L) return p.skip()
        p.paint((at ushr 32).toInt(), w, h, tenBits = true)
        val slot = at.toInt()
        if (still) Engine.still(e, slot, t.seconds, now)
        else Engine.end(e, slot, (if (t.seenNs > 0) s(t.seenNs) else now) + LEAD / speed.coerceAtLeast(0.01), t.seconds, now)
        p.shown()
    }

    /**
     * The picture that will be seen at [seen] into [fbo], on a screen that beats every [periodNs]: 0 there is none yet, 1 drawn, 2 it is
     * the one before. [always]: drawn in any case.
     */
    override fun draw(seen: Long, periodNs: Long, fbo: Int, w: Int, h: Int, always: Boolean): Int {
        val now = System.nanoTime()
        period = s(periodNs).coerceIn(1 / 250.0, 1 / 20.0)
        tell()
        pause(s(now))
        val r = Engine.draw(e, s(now), s(seen), period, playing, fbo, w, h, always)
        if (s(now) - reportedAt >= 1) {
            reportedAt = s(now)
            report = Engine.stats(e).toString(Charsets.UTF_8)
        }
        return r
    }

    private fun pause(now: Double) {
        if (paused == !playing) return
        paused = !playing
        Engine.pause(e, paused, now)
    }

    @Volatile private var fresh = false

    override fun anew() {
        fresh = true
    }

    private fun tell() {
        val r = (if (fps in 1.0..300.0) fps else 25.0) * speed.coerceIn(0.1, 8.0)
        if (r != toldRate) {
            toldRate = r
            check(Engine.rate(e, r)) { "no room to hold pictures for motion" }
        }
        val mode = if (rate > 0) 2 else 0
        // (sixty on a screen that beats 120 times: a new one every second beat)
        val every = if (rate in 1..75 && period < 1 / 95.0) 2 else 1
        if (mode != toldMode || every != toldEvery || fresh) {
            fresh = false
            toldMode = mode
            toldEvery = every
            // (being told anything, the engine goes back to all it can)
            Engine.set(e, mode, every, com.audiophileheaven.video.play.Verdict.LOAD)
        }
    }

    companion object {
        private const val TAG = "ahv-motion"
    }

    /**
     * The driver keeps what it made of the engine's shaders. Made once in a context of its own on another thread, while the film
     * plays on: the real one then begins in a moment instead of in seconds.
     */
    override fun warm(w: Int, h: Int, look: Boolean): String? = runCatching {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val c = arrayOfNulls<android.opengl.EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(d, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, c, 0, 1, n, 0) && n[0] > 0) { "no configuration" }
        val g = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        val s = EGL14.eglCreatePbufferSurface(d, c[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(d, s, s, g)) { "no second context" }
        val from = System.nanoTime()
        val e = Engine.make(w, h)
        val why = if (e == 0L) Engine.why().toString(Charsets.UTF_8) else null
        // (a driver can leave out a step without a word: then every new picture is only two laid over each other, with torn edges. So it is looked at, not believed)
        if (e != 0L && look) Engine.look(e, h > w).toString(Charsets.UTF_8).let { l ->
            looked = (when (l.firstOrNull()) { '1' -> "it moves: "; '0' -> "IT DOES NOT MOVE: "; else -> "not to be told: " }) + l.drop(1)
            if (l.startsWith("0")) refused = "their driver loses the movement"
            Log.i(TAG, looked)
        }
        Engine.free(e, false)
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(d, s)
        EGL14.eglDestroyContext(d, g)
        Log.i(TAG, "warmed up in ${(System.nanoTime() - from) / 1_000_000} ms${why?.let { ": $it" } ?: ""}")
        why
    }.getOrElse { it.message ?: "no second context" }
}
