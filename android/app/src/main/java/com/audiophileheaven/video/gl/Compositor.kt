// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.Painter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Draws the video and the frosted glass under the interface's panels on one surface, as the desktop's compositor does. The
 * decoder writes into a texture ([input]); each frame is drawn at its place, and where a panel shows, a blurred copy of the
 * picture is drawn under it with the glass's tint, its light upper edge and its shadow. The interface draws only what
 * sits on the glass.
 *
 * One thread owns everything here. Calls from outside only set wishes and ask for a frame.
 */
class Compositor(private val onReady: (Surface) -> Unit, private val onFailed: (String) -> Unit) {
    /** One panel's place, in the surface's pixels. */
    class Glass(@Volatile var x: Float, @Volatile var y: Float, @Volatile var w: Float, @Volatile var h: Float, @Volatile var radius: Float, @Volatile var alpha: Float)

    private val thread = HandlerThread("ahv-gl", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val gl = Handler(thread.looper)

    private val panels = ConcurrentHashMap<String, Glass>()
    /** Pixels to one dp, for the blur's and the shadow's size. */
    @Volatile var density = 2.5f
    /** The picture's shape as seen (width over height). */
    @Volatile var aspect = 0f
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }
    /** 0 whole picture, 1 the screen filled. */
    @Volatile var fill = 0f
    /** Lifts and turns of the picture that are still settling. */
    @Volatile var alpha = 1f
    @Volatile var hdr = Hdr.NONE
    /** The decoder's pictures are made of two fields: their comb lines are taken out here. */
    @Volatile var combed = false
    /** How often the glass and the picture were drawn, for the tests. */
    @Volatile var frames = 0L
        private set
    /** Pictures a painter painted here, and what they took in all (the processor's side of it). */
    @Volatile var paints = 0L
        private set
    @Volatile var paintNs = 0L
        private set
    @Volatile private var slowest = 0L

    /** The longest one since this was asked last. */
    fun takeSlowest() = slowest.also { slowest = 0 }

    /** What film pictures cost on this thread, apart for the time with glass on the screen and without: what the controls take from the film. */
    class Cost {
        @Volatile var pictures = 0L
        /** From the core's word that there is a picture until the screen has it; of that, waiting for the screen. */
        @Volatile var ns = 0L
        @Volatile var waitNs = 0L
        @Volatile var slowest = 0L
        /** Screens drawn between two pictures of a running film, for the glass alone. */
        @Volatile var extra = 0L
        /** Times the picture behind the glass was blurred. */
        @Volatile var blurs = 0L
    }
    val bare = Cost()
    val glazed = Cost()
    /** Glass was on the last screen. */
    @Volatile var glassUp = false
        private set
    /** Pictures the screen shows in a second. */
    @Volatile var refresh = 60f
    /** The film needs everything: from now on the glass is a plain dark plate, changed gently, until this is taken back. */
    @Volatile var plain = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }
    /** Test builds: as it was until 0.3.1, to compare (the interface asks too). */
    var asBefore: Boolean
        get() = before
        set(v) { before = v && com.audiophileheaven.video.BuildConfig.DEBUG }

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowOf: Surface? = null
    private var width = 0
    private var height = 0

    private var texture = 0
    private var frame: SurfaceTexture? = null
    private var input: Surface? = null
    private val matrix = FloatArray(16)
    private var hasPicture = false
    private var fresh = false

    // a core that paints by itself (mpv): its picture lands here, exactly as large as it stands on the screen
    private var painter: Painter? = null
    private var painted = 0
    // (two only while the pictures wait for their beat ([paced]): one is on the screen, the next is painted, however long before its time)
    private val canvas = IntArray(2)
    private val canvasTex = IntArray(2)
    private val canvasW = IntArray(2)
    private val canvasH = IntArray(2)
    private var front = 0

    /** What makes the pictures between, when this build has it. Null: everything here is as if there were no such thing. */
    val smooth: Motion? = Motion.make()

    private var picture = 0
    private var blur = 0
    private var glass = 0
    private var vao = 0
    private val small = IntArray(2)
    private val smallTex = IntArray(2)
    private var smallW = 0
    private var smallH = 0
    private var dead = false

    init {
        gl.post { runCatching { start() }.onFailure { fail(it) } }
    }

    // ---- wishes, from any thread ----

    fun setWindow(surface: Surface?, w: Int, h: Int) {
        gl.post {
            if (dead) return@post
            guarded {
                if (surface !== windowOf) attach(surface)
                val first = width == 0
                width = w
                height = h
                screenLong = maxOf(screenLong, w, h)
                screenShort = maxOf(screenShort, minOf(w, h))
                if (first) painter?.onFrame?.invoke()
                draw(null)
                if (moves) { resting = 0; beat() }
            }
        }
    }

    /** The surface is going away: returns once nothing of ours draws on it any more. */
    fun dropWindow() {
        val done = java.util.concurrent.CountDownLatch(1)
        if (!gl.post { guarded { attach(null) }; done.countDown() }) return
        done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** The picture comes from [p] from now on; null: from the decoder's surface again. [refused]: it cannot draw on this phone. */
    fun setPainter(p: Painter?, refused: () -> Unit = {}) {
        gl.post {
            if (dead) return@post
            guarded {
                painter?.let {
                    it.onFrame = null
                    it.close()
                    ours()
                }
                stopSmooth()
                painter = null
                due = 0
                another = false
                hasPicture = false
                if (p != null) {
                    if (painted == 0) painted = program(VERT, PAINTED)
                    glBindVertexArray(0)
                    val ok = p.open(floats, computes)
                    ours()
                    if (!ok) return@guarded refused()
                    painter = p
                    p.onFrame = {
                        gl.post {
                            guarded {
                                // (no size yet: nothing to paint for; the first window asks by itself)
                                if (painter === p && width > 0 && p.fresh()) {
                                    val from = System.nanoTime()
                                    if (moving()) {
                                        glBindTexture(GL_TEXTURE_2D, 0)
                                        glBindVertexArray(0)
                                        noted("before the motion takes a picture")
                                        steady { smooth?.take(p, slotW, slotH) }
                                        noted("the motion took a picture")
                                        counted(System.nanoTime() - from)
                                        beat()
                                    } else if (!paced) {
                                        paint(p)
                                        show(p, null, from)
                                    } else {
                                        // (while one still waits for its time the next waits for it)
                                        if (due != 0L) another = true else came(p, from)
                                    }
                                }
                            }
                        }
                    }
                }
                invalidate()
            }
        }
    }

    /** This driver paints into pictures of floats: every phone of the last ten years, but the rules of OpenGL ES 3.0 leave it open. */
    /** The graphics can read a decoder's own values (GL_EXT_YUV_target); null: not looked yet. For the page with the numbers. */
    @Volatile var raw: Boolean? = null
        private set

    private val floats by lazy { glGetString(GL_EXTENSIONS).orEmpty().let { "GL_EXT_color_buffer_float" in it || "GL_EXT_color_buffer_half_float" in it } }

    /** Compute shaders: OpenGL ES 3.1 or newer, what smooth motion needs at least. False too while nobody has looked yet. */
    @Volatile var steps = false
        private set

    /** The same with room for ArtCNN's groups: 12 by 16 at once, 16,128 bytes shared among them. */
    private val computes by lazy {
        if (!steps) return@lazy false
        val a = IntArray(2)
        glGetIntegerv(android.opengl.GLES31.GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS, a, 0)
        glGetIntegerv(android.opengl.GLES31.GL_MAX_COMPUTE_SHARED_MEMORY_SIZE, a, 1)
        while (glGetError() != GL_NO_ERROR) Unit
        Log.i(TAG, "compute shaders: ${a[0]} at once, ${a[1]} bytes shared")
        a[0] >= 192 && a[1] >= 16_128
    }

    @Volatile private var onScreen = 0 to 0
    /** How large the core paints the picture (as it stands on the screen, or as the motion takes it), for whoever asks from another thread. */
    val stands get() = if (moves) slotW to slotH else onScreen

    // ---- the screen's own rate ----

    @Volatile var wished = 0f
        private set

    /** So many pictures a second would suit what is played (0: no wish). Android decides, without any flicker, or leaves it. */
    fun wish(rate: Float, made: Boolean = false) {
        if (rate == wished && made == ownRate) return
        wished = rate
        ownRate = made
        gl.post { guarded { tellRate() } }
    }

    /**
     * We make the pictures ourselves, so many a second: then the wish is an app's own ("default"). A film's ("fixed source") counts only within the
     * range the phone keeps to by itself: where that ends at 60, such a wish for 120 changes nothing (Android's RefreshRateSelector, 11 to 17: only
     * default or exact wishes of the window in front may go beyond it). docs/MOTION-NOT-SEEN.md
     */
    @Volatile private var ownRate = false

    /** The window that was told a rate: only that one ever hears "no wish". "As filmed" asks Android nothing at all, as in 0.5.0. */
    private var toldTo: Surface? = null

    private fun tellRate() {
        val s = windowOf ?: return
        if (wished == 0f && toldTo !== s) return
        toldTo = if (wished == 0f) null else s
        if (android.os.Build.VERSION.SDK_INT >= 30 && s.isValid) runCatching { s.setFrameRate(wished, if (ownRate) Surface.FRAME_RATE_COMPATIBILITY_DEFAULT else Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }.onFailure { Log.i(TAG, "no rate of its own: ${it.message}") }
    }

    /** Another drawer used the context: everything we rely on set again. */
    private fun ours() {
        glBindVertexArray(vao)
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_DITHER)
        glDisable(GL_BLEND)
        glDisable(GL_SCISSOR_TEST)
        glDisable(GL_CULL_FACE)
        glColorMask(true, true, true, true)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glActiveTexture(GL_TEXTURE0)
    }

    // ---- smooth motion: pictures on the screen's beat ([Motion]) ----

    /** It works: the pictures go through it. */
    private val moves get() = smooth?.ready == true
    /** The viewer wants smooth motion: the engine is made as soon as there is a film, and stays while this is true. */
    @Volatile var motion = false
        set(v) {
            if (field == v) return
            field = v
            if (!v) gl.post { guarded { stopSmooth(); painter?.let { if (hasPicture && width > 0) again(it) } } }
        }
    /**
     * Every picture waits for the beat nearest to its time, and is painted meanwhile into a canvas of its own ([came]). Only while the viewer
     * wants smooth motion and the phone may do it; else each is shown the moment it comes, on the one canvas there is, as in 0.5.0.
     */
    private var paced = false
    @Volatile private var pacing = false

    /** Any thread. */
    fun pace(on: Boolean) {
        if (pacing == on) return
        pacing = on
        gl.post {
            guarded {
                val p = painter
                if (!on && p != null && due != 0L && !moves) {
                    // (one still waits in the other canvas, and perhaps a second behind it: both now, before there is only one canvas)
                    show(p, null, System.nanoTime())
                    if (another) {
                        paint(p)
                        show(p, null, System.nanoTime())
                    }
                }
                due = 0
                another = false
                paced = on
                if (!on) dropCanvas(1 - front)
            }
        }
    }

    /** The motion's pictures have so many lines at most, whatever the screen has. Any thread; from the film's next picture on. */
    @Volatile var lines = 1080
    @Volatile private var slotW = 0
    @Volatile private var slotH = 0
    private var screenLong = 0
    /** The most lines that were seen of this screen, the phone lying down. Any thread. */
    @Volatile var screenShort = 0
        private set
    /** The engine is being got ready beside the film. */
    @Volatile var warming = false
        private set
    private var beating = false
    private var drawToo = false
    private var resting = 0

    /** Is the engine there for this film? Makes it: once warmed up on a thread of its own, while the film plays on without it. */
    private fun moving(): Boolean {
        val smooth = smooth ?: return false
        if (!motion || smooth.refused.isNotEmpty() || aspect < 0.01f) return false
        val (w, h) = Motion.size(aspect, screenLong, screenShort, lines)
        slotW = w
        slotH = h
        if (smooth.ready) return true
        if (warming) return false
        if (warm == null) {
            onTry?.invoke()
            warming = true
            Thread({
                val why = smooth.warm(w, h, !lookedAt)
                gl.post {
                    warm = why.orEmpty()
                    warming = false
                    // (looked at, and it moves nothing here: tomorrow neither)
                    if (smooth.refused.isNotEmpty()) {
                        unable = true
                        onSmooth?.invoke(false)
                    }
                }
            }, "ahv-warm").start()
            return false
        }
        onTry?.invoke()
        val ok = smooth.begin(w, h)
        if (!ok) unable = true
        ours()
        onSmooth?.invoke(ok)
        return ok
    }

    /** Any thread hears it: the pictures go through the engine from now on (true), or not any more. */
    @Volatile var onSmooth: ((Boolean) -> Unit)? = null
    /** Called before the graphics driver gets something of the engine: its shaders to make ready, or the engine itself. */
    @Volatile var onTry: (() -> Unit)? = null
    /** This version of the app has seen the engine move something on this version of the system: not looked at again. Any thread. */
    @Volatile var lookedAt = false
    /** The driver did not take the engine; it will not take it tomorrow either. */
    @Volatile var unable = false
        private set

    /** What goes wrong in the engine ends the motion, never the picture. */
    private inline fun <T> steady(block: () -> T): T? = try {
        block()
    } catch (e: Throwable) {
        Log.w(TAG, "smooth motion ends: ${e.message}", e)
        smooth?.refused = e.message ?: e.javaClass.simpleName
        stopSmooth()
        null
    } finally {
        ours()
    }

    /** The canvas is a new one: nothing is in it yet. */
    private var blank = false

    /** How warming up ended ("": well). */
    private var warm: String? = null

    private fun stopSmooth() {
        if (!moves) return
        smooth?.end()
        ours()
        onSmooth?.invoke(false)
    }

    /** Milliseconds between a motion picture handed over and the moment it is to be seen, over the last ones. Below about one beat it comes late. */
    @Volatile var spare = 0f
        private set

    private var lastPeriod = 16_666_667L

    /** Nanoseconds from beat to beat; any thread sets it. Only used where Android does not tell it with each beat (before 13). */
    @Volatile var beatNs = 16_666_667L

    private val onBeat = Choreographer.FrameCallback { at -> beaten(at + 2 * beatNs, beatNs) } // (taken by Android at the next beat, seen at the one after)
    private val onVsync = if (android.os.Build.VERSION.SDK_INT < 33) null else Choreographer.VsyncCallback { d ->
        // (Android says when what is drawn now will be seen, and the ways after it, one beat apart)
        val t = d.frameTimelines
        val gap = if (t.size > 1) t[1].expectedPresentationTimeNanos - t[0].expectedPresentationTimeNanos else 0L
        beaten(d.preferredFrameTimeline.expectedPresentationTimeNanos, if (gap in 3_000_000L..60_000_000L) gap else beatNs)
    }

    private fun beaten(seen: Long, period: Long) {
        beating = false
        lastPeriod = period
        guarded {
            // (no screen: nothing beats until there is one again)
            val smooth = smooth?.takeIf { it.ready }
            if (due != 0L && smooth == null) return@guarded waiting(seen, period)
            due = 0
            another = false
            if (smooth == null || painter == null || width <= 0 || window == EGL14.EGL_NO_SURFACE) return@guarded
            val from = System.nanoTime()
            canvasFor(front)
            val anew = blank
            blank = false
            val r = steady { smooth.draw(seen, period, canvas[front], canvasW[front], canvasH[front], anew) } ?: return@guarded
            noted("the motion drew")
            if (r > 0) hasPicture = true
            if (r == 1 || drawToo) {
                drawToo = false
                // (and not a beat sooner, should it be ready early)
                draw(seen, if (r == 1) from else 0)
                spare += ((seen - System.nanoTime()) / 1e6f - spare) / 16
            }
            // (paused, it comes to rest within a moment; then nothing is drawn any more until something happens)
            resting = if (r == 1 || smooth.playing) 0 else resting + 1
            if (resting < 40) beat()
        }
    }

    /**
     * While motion is wanted and the engine rests or gets ready ([paced]): when the picture that waits in the other canvas is to be seen (0: none waits). mpv
     * hands each over about 50 ms before its time; shown at once they would come early and unevenly. Shown on the beat nearest to its time, 24 pictures a second stand five beats
     * each on a screen of 120. It is painted as soon as it comes: a heavy film keeps its head start.
     */
    private var due = 0L
    /** The one after it is there too. */
    private var another = false

    private fun came(p: Painter, from: Long) {
        val t = p.timing()
        paint(p)
        // (what is drawn now is seen about two beats from now: only one that would come too early waits)
        val early = t.seenNs - System.nanoTime() - 2 * lastPeriod
        if (playing && !t.again && early in lastPeriod / 2..150_000_000L) {
            due = t.seenNs
            beat()
        } else show(p, null, from)
    }

    /** What was painted last is on the screen from now on. */
    private fun show(p: Painter, at: Long?, from: Long) {
        due = 0
        front = other
        hasPicture = true
        draw(at, from)
        p.shown()
    }

    /** The film's picture once more, and at once: another size, another look. */
    private fun again(p: Painter) {
        paint(p)
        // (one waited for its beat, and mpv for the word that it was shown: this stands in for it)
        if (due != 0L) p.shown()
        due = 0
        another = false
        front = other
        draw(null)
    }

    private fun waiting(seen: Long, period: Long) {
        val p = painter ?: return
        // (the beat after this one would be nearer)
        if (due - seen > period / 2 && playing) return beat()
        show(p, seen, System.nanoTime())
        if (another) {
            another = false
            came(p, System.nanoTime())
        }
    }

    /** One more beat, and on from there by itself while anything moves. */
    private fun beat() {
        if (beating) return
        beating = true
        if (android.os.Build.VERSION.SDK_INT >= 33) Choreographer.getInstance().postVsyncCallback(onVsync!!)
        else Choreographer.getInstance().postFrameCallback(onBeat)
    }

    @Volatile private var playing = false

    /** The film goes on or stands: any thread. */
    fun playing(on: Boolean) {
        playing = on
        val smooth = smooth ?: return
        if (smooth.playing == on) return
        smooth.playing = on
        gl.post { resting = 0; if (moves) beat() }
    }

    private fun counted(ns: Long) {
        paints++
        paintNs += ns
        if (ns > slowest) slowest = ns
        if (ns > 150_000_000) Log.i(TAG, "a picture took ${ns / 1_000_000} ms")
    }

    /** The canvas the next picture is painted into: the one that is not on the screen; while nothing waits for its beat there is only one. */
    private val other get() = if (paced) 1 - front else front

    private fun dropCanvas(i: Int) {
        if (canvas[i] == 0) return
        glDeleteFramebuffers(1, canvas, i)
        glDeleteTextures(1, canvasTex, i)
        canvas[i] = 0
        canvasTex[i] = 0
        canvasW[i] = 0
        canvasH[i] = 0
    }

    private fun paint(p: Painter) {
        val back = other
        canvasFor(back)
        glBindTexture(GL_TEXTURE_2D, 0)
        glBindVertexArray(0)
        val from = System.nanoTime()
        noted("before painting")
        p.paint(canvas[back], canvasW[back], canvasH[back])
        noted("painting")
        counted(System.nanoTime() - from)
        ours()
    }

    /** This canvas, as large as the picture stands on the screen now. */
    /**
     * How large it is painted: as it stands on the screen. Through the motion never larger than the pictures that go into it: they hold no more, and the last pass
     * over the whole canvas at every beat is nearly all that the motion costs. (Put on the screen it is enlarged softly, as every canvas is.)
     */
    private fun asPainted(side: Float): Int = (side * if (moves && slotW > 0) minOf(1f, slotW / rect[2].coerceAtLeast(1f), slotH / rect[3].coerceAtLeast(1f)) else 1f).toInt().coerceIn(16, 8192)

    private fun canvasFor(i: Int) {
        place(width.toFloat().coerceAtLeast(16f), height.toFloat().coerceAtLeast(16f), rect)
        val w = asPainted(rect[2])
        val h = asPainted(rect[3])
        if (w != canvasW[i] || h != canvasH[i]) {
            dropCanvas(i)
            glGenFramebuffers(1, canvas, i)
            glGenTextures(1, canvasTex, i)
            glBindTexture(GL_TEXTURE_2D, canvasTex[i])
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glBindFramebuffer(GL_FRAMEBUFFER, canvas[i])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, canvasTex[i], 0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "no room for a picture of $w by $h" }
            canvasW[i] = w
            canvasH[i] = h
            onScreen = rect[2].toInt() to rect[3].toInt()
            blank = true
        }
    }

    fun glass(id: String, x: Float, y: Float, w: Float, h: Float, radius: Float) {
        val g = panels.getOrPut(id) { Glass(x, y, w, h, radius, 0f) }
        if (g.x == x && g.y == y && g.w == w && g.h == h && g.radius == radius) return
        g.x = x; g.y = y; g.w = w; g.h = h; g.radius = radius
        if (g.alpha > 0f) invalidate()
    }

    fun glassAlpha(id: String, alpha: Float) {
        val g = panels.getOrPut(id) { Glass(0f, 0f, 0f, 0f, 0f, 0f) }
        if (g.alpha == alpha) return
        g.alpha = alpha
        invalidate()
    }

    fun dropGlass(id: String) {
        if ((panels.remove(id)?.alpha ?: 0f) > 0f) invalidate()
    }

    /** The file is closed: black until the next picture. */
    fun clear() {
        gl.post {
            hasPicture = false
            // (one that still waits for its beat is never shown: or the film before would come back for a moment)
            if (due != 0L) painter?.shown()
            due = 0
            another = false
            if (moves) steady { smooth?.forget() }
            invalidate()
        }
    }

    @Volatile private var asked = false

    /** One frame soon (many wishes make one frame). */
    fun invalidate() {
        if (asked) return
        asked = true
        gl.post {
            if (dead) return@post
            // (on the motion's beat: two pictures for one beat would only wait for each other)
            if (moves && hasPicture) {
                asked = false
                drawToo = true
                resting = 0
                return@post beat()
            }
            Choreographer.getInstance().postFrameCallback {
                asked = false
                guarded { if (asBefore || room()) draw(null) else owe() }
            }
        }
    }

    // ---- the film first: when a screen may be drawn that shows no new picture ----

    /** When the running film's last picture was drawn, and how far apart they come (0: not known, or it does not run). */
    private var filmAt = 0L
    private var filmEvery = 0L
    private var swappedAt = 0L

    private fun runs(now: Long) = filmEvery > 0 && now - filmAt < 2 * filmEvery + 8_000_000

    /**
     * The screen takes one picture at a time, and a second one in the same moment makes the next film picture wait or miss its turn. So
     * while a film runs a change of the glass alone is drawn only where a whole turn of the screen lies free before the next picture.
     */
    private fun room(): Boolean {
        val now = System.nanoTime()
        if (!runs(now)) return true
        val turn = (1e9f / refresh.coerceIn(24f, 480f)).toLong()
        return now - swappedAt > turn * 7 / 10 && filmAt + filmEvery - now > turn * 5 / 4
    }

    /** The next film picture brings it; if none comes any more (paused just now), it is drawn by itself. */
    private val pay = Runnable { guarded { draw(null) } }

    private fun owe() {
        gl.removeCallbacks(pay)
        gl.postDelayed(pay, filmEvery / 1_000_000 * 3 / 2 + 10)
    }

    private fun filmCame(at: Long) {
        val gap = at - filmAt
        filmEvery = if (gap > 250_000_000) 0 else if (filmEvery == 0L) gap else (filmEvery * 7 + gap) / 8
        filmAt = at
    }

    /** The picture alone, without glass, at its own shape; null when there is none. */
    fun grab(maxSide: Int, then: (Bitmap?) -> Unit) {
        gl.post { then(runCatching { if (dead || !hasPicture) null else grabNow(maxSide) }.getOrNull()) }
    }

    /** The picture as the film has it, [w] by [h], without the glass and whatever size the screen is; null when there is none. */
    fun shoot(w: Int, h: Int, then: (Bitmap?) -> Unit) {
        gl.post {
            then(
                runCatching {
                    val p = painter
                    val most = IntArray(1).also { glGetIntegerv(GL_MAX_TEXTURE_SIZE, it, 0) }[0].coerceAtMost(8192)
                    val by = minOf(1f, most.toFloat() / maxOf(w, h))
                    val sw = (w * by).toInt().coerceAtLeast(1)
                    val sh = (h * by).toInt().coerceAtLeast(1)
                    when {
                        dead || !hasPicture -> null
                        // (with motion mpv's own picture is already the third one after this)
                        p == null || moves -> grabNow(maxOf(sw, sh))
                        else -> into(sw, sh) { f ->
                            glBindTexture(GL_TEXTURE_2D, 0)
                            glBindVertexArray(0)
                            p.paint(f, sw, sh)
                            ours()
                            glBindFramebuffer(GL_FRAMEBUFFER, f)
                        }.also {
                            // (it now draws for that size: the screen's own once more, a paused film has no next picture)
                            again(p)
                        }
                    }
                }.onFailure { Log.w(TAG, "no picture to keep: ${it.message}") }.getOrNull()
            )
        }
    }

    fun release() {
        gl.post {
            dead = true
            runCatching {
                stopSmooth()
                painter?.close()
                painter = null
                attach(null)
                input?.release()
                frame?.release()
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, idle)
                EGL14.eglDestroyContext(display, context)
            }
            thread.quitSafely()
        }
    }

    // ---- the thread's own ----

    private inline fun guarded(block: () -> Unit) {
        if (dead) return
        try {
            block()
        } catch (e: Throwable) {
            fail(e)
        }
    }

    private fun fail(e: Throwable) {
        if (dead) return
        dead = true
        Log.w(TAG, "graphics failed: ${e.message}", e)
        runCatching {
            if (window != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, window)
                window = EGL14.EGL_NO_SURFACE
            }
        }
        onFailed(e.message ?: e.javaClass.simpleName)
    }

    private fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no display" }
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "no EGL" }
        val want = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 0,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, want, 0, configs, 0, 1, n, 0) && n[0] > 0) { "no GLES 3 configuration" }
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "no GLES 3 context" }
        idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, idle, idle, context)) { "cannot start GLES 3" }
        Log.i(TAG, "GLES ${glGetString(GL_VERSION)} on ${glGetString(GL_RENDERER)}")
        raw = " GL_EXT_YUV_target " in " ${glGetString(GL_EXTENSIONS)} "
        steps = Regex("""ES (\d+)\.(\d+)""").find(glGetString(GL_VERSION).orEmpty())?.groupValues?.let { it[1].toInt() * 10 + it[2].toInt() >= 31 } == true

        picture = program(VERT, PICTURE)
        blur = program(VERT, BLUR)
        glass = program(VERT, GLASS)
        val a = IntArray(1)
        glGenVertexArrays(1, a, 0)
        vao = a[0]
        glBindVertexArray(vao)
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_DITHER)

        glGenTextures(1, a, 0)
        texture = a[0]
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(texture)
        st.setOnFrameAvailableListener({
            guarded {
                st.updateTexImage()
                // (a late frame of the decoders after a painter took over: used up, never shown)
                if (painter != null) return@guarded
                st.getTransformMatrix(matrix)
                hasPicture = true
                fresh = true
                draw(st.timestamp, System.nanoTime())
            }
        }, gl)
        frame = st
        val s = Surface(st)
        input = s
        onReady(s)
    }

    private fun attach(surface: Surface?) {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, idle, idle, context)
            EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
        }
        windowOf = null
        if (surface == null || !surface.isValid) return
        window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (window == EGL14.EGL_NO_SURFACE) {
            // (the surface went away again while the wish waited: the next one brings its own)
            Log.w(TAG, "no window surface: ${EGL14.eglGetError()}")
            return
        }
        check(EGL14.eglMakeCurrent(display, window, window, context)) { "cannot draw on the screen" }
        EGL14.eglSwapInterval(display, 1)
        windowOf = surface
        tellRate()
    }

    /** The picture's place: whole, or filling the screen, or anything between. */
    private fun place(w: Float, h: Float, out: FloatArray) {
        val a = if (aspect > 0.01f) aspect else w / h
        val whole = minOf(w / a, h)
        val full = maxOf(w / a, h)
        val ph = whole + (full - whole) * fill
        val pw = ph * a
        out[0] = (w - pw) / 2f
        out[1] = (h - ph) / 2f
        out[2] = pw
        out[3] = ph
        // (a painted picture has its size in whole pixels already: on whole pixels it stays as sharp as it was painted)
        if (painter != null) for (i in 0..3) out[i] = kotlin.math.round(out[i])
    }

    private val rect = FloatArray(4)

    private val anew = Runnable {
        guarded {
            val p = painter
            if (p != null && hasPicture) {
                if (moves) {
                    resting = 0
                    drawToo = true
                    beat()
                } else {
                    // (while one waits for its time the canvas is spoken for: draw() asks again)
                    if (due == 0L) again(p)
                }
            }
        }
    }

    /** When the picture behind the glass was blurred last; 0: there was no glass, or it is another picture's size. */
    private var softAt = 0L
    /** How far the glass is a plain plate, 0 to 1, and since when it goes there. */
    private var plate = 0f
    private var plateAt = 0L

    /** From rest to rest in 0.7 s. */
    private fun plateNow(now: Long): Float {
        val to = if (plain) 1f else 0f
        if (plate == to) { plateAt = 0; return to }
        if (plateAt == 0L) plateAt = now
        val t = ((now - plateAt) / 700e6f).coerceIn(0f, 1f)
        if (t >= 1f) { plate = to; plateAt = 0; return to }
        val e = t * t * (3 - 2 * t)
        invalidate()
        return if (plain) e else 1 - e
    }

    /** [film]: since when this new picture of the film is on its way; 0: the same picture once more, for the glass or a new size. */
    private fun draw(at: Long?, film: Long = 0) {
        if (window == EGL14.EGL_NO_SURFACE || width <= 0 || height <= 0) return
        val now = System.nanoTime()
        if (film > 0) filmCame(film)
        gl.removeCallbacks(pay)
        val w = width.toFloat()
        val h = height.toFloat()
        val shown = panels.values.filter { it.alpha > 0.002f && it.w > 1f }
        place(w, h, rect)
        if (shown.isEmpty()) { plate = if (plain) 1f else 0f; plateAt = 0 }
        val flat = if (shown.isEmpty()) plate else plateNow(now)
        // (what shows through the glass is a soft shimmer: twelve times a second is as good as sixty, and leaves the graphics to the film)
        if (shown.isEmpty()) softAt = 0
        else if (flat < 1f) {
            if (asBefore || softAt == 0L || smallW != maxOf(1, width / 8) || smallH != maxOf(1, height / 8) || !runs(now) || now - softAt > 80_000_000) {
                soften(w, h)
                softAt = now
                glazed.blurs++
            } else owe()
        }
        glassUp = shown.isNotEmpty()
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        if (hasPicture) drawPicture(w, h, alpha)
        // (painted for another size: once the size rests it is painted anew, also while the film is paused)
        if (painter != null && hasPicture && (asPainted(rect[2]) != canvasW[front] || asPainted(rect[3]) != canvasH[front])) {
            gl.removeCallbacks(anew)
            gl.postDelayed(anew, 90)
        }
        if (shown.isNotEmpty()) {
            glUseProgram(glass)
            glEnable(GL_BLEND)
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_2D, smallTex[0])
            glUniform1i(u(glass, "blurred"), 0)
            glUniform2f(u(glass, "screen"), w, h)
            glUniform1f(u(glass, "dp"), density)
            glUniform1f(u(glass, "plate"), flat)
            for (g in shown) {
                val m = 46f * density
                quad(glass, g.x - m, g.y - m, g.w + 2 * m, g.h + 2 * m, w, h)
                glUniform4f(u(glass, "panel"), g.x, g.y, g.w, g.h)
                glUniform1f(u(glass, "radius"), g.radius)
                glUniform1f(u(glass, "alpha"), g.alpha.coerceIn(0f, 1f))
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            }
            glDisable(GL_BLEND)
        }
        if (at != null && at > 0) EGLExt.eglPresentationTimeANDROID(display, window, at)
        noted("drawing")
        frames++
        val handed = System.nanoTime()
        val ok = EGL14.eglSwapBuffers(display, window)
        swappedAt = System.nanoTime()
        val c = if (glassUp) glazed else bare
        if (film > 0) {
            c.pictures++
            c.ns += swappedAt - film
            c.waitNs += swappedAt - handed
            if (swappedAt - film > c.slowest) c.slowest = swappedAt - film
        } else if (runs(now)) c.extra++
        if (!ok) {
            val e = EGL14.eglGetError()
            if (e == EGL14.EGL_BAD_SURFACE || e == EGL14.EGL_BAD_NATIVE_WINDOW) attach(null)
            else check(e != EGL14.EGL_CONTEXT_LOST) { "the graphics context was lost" }
        }
    }

    private fun drawPicture(w: Float, h: Float, a: Float) {
        if (painter != null) {
            glUseProgram(painted)
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_2D, canvasTex[front])
            glUniform1i(u(painted, "video"), 0)
            glUniform1f(u(painted, "alpha"), a)
            quad(painted, rect[0], rect[1], rect[2], rect[3], w, h)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            return
        }
        glUseProgram(picture)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        glUniform1i(u(picture, "video"), 0)
        glUniformMatrix4fv(u(picture, "turn"), 1, false, matrix, 0)
        glUniform1i(u(picture, "hdr"), hdr.ordinal)
        glUniform1i(u(picture, "combed"), if (combed) 1 else 0)
        glUniform1f(u(picture, "alpha"), a)
        glUniform2f(u(picture, "size"), rect[2], rect[3])
        quad(picture, rect[0], rect[1], rect[2], rect[3], w, h)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    /** The picture at an eighth of the size, blurred both ways: what shows through the glass. */
    private fun soften(w: Float, h: Float) {
        val sw = maxOf(1, width / 8)
        val sh = maxOf(1, height / 8)
        if (sw != smallW || sh != smallH) {
            if (small[0] != 0) {
                glDeleteFramebuffers(2, small, 0)
                glDeleteTextures(2, smallTex, 0)
            }
            glGenFramebuffers(2, small, 0)
            glGenTextures(2, smallTex, 0)
            for (i in 0..1) {
                glBindTexture(GL_TEXTURE_2D, smallTex[i])
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, sw, sh, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glBindFramebuffer(GL_FRAMEBUFFER, small[i])
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, smallTex[i], 0)
            }
            smallW = sw
            smallH = sh
        }
        glBindFramebuffer(GL_FRAMEBUFFER, small[0])
        glViewport(0, 0, sw, sh)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        if (hasPicture) drawPicture(w, h, alpha)
        glUseProgram(blur)
        glActiveTexture(GL_TEXTURE0)
        glUniform1i(u(blur, "src"), 0)
        // the desktop's 24 px at 1080 lines is 24 dp's weight here
        val step = 24f * density / 8f / 9f
        for (pass in 0..1) {
            glBindFramebuffer(GL_FRAMEBUFFER, small[1 - pass])
            glBindTexture(GL_TEXTURE_2D, smallTex[pass])
            glUniform2f(u(blur, "hop"), if (pass == 0) step / sw else 0f, if (pass == 1) step / sh else 0f)
            quad(blur, 0f, 0f, 1f, 1f, 1f, 1f)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    private fun grabNow(maxSide: Int): Bitmap {
        val a = if (aspect > 0.01f) aspect else 16f / 9f
        val gw = if (a >= 1f) maxSide else (maxSide * a).toInt().coerceAtLeast(1)
        val gh = if (a >= 1f) (maxSide / a).toInt().coerceAtLeast(1) else maxSide
        return into(gw, gh) {
            glViewport(0, 0, gw, gh)
            // (upside down on purpose: glReadPixels starts at the bottom)
            rect[0] = 0f; rect[1] = gh.toFloat(); rect[2] = gw.toFloat(); rect[3] = -gh.toFloat()
            drawPicture(gw.toFloat(), gh.toFloat(), 1f)
        }
    }

    /** Whatever [paint] draws into a buffer of this size, first row first. */
    private fun into(gw: Int, gh: Int, paint: (Int) -> Unit): Bitmap {
        val f = IntArray(1)
        val t = IntArray(1)
        glGenFramebuffers(1, f, 0)
        glGenTextures(1, t, 0)
        glBindTexture(GL_TEXTURE_2D, t[0])
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, gw, gh, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        glBindFramebuffer(GL_FRAMEBUFFER, f[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t[0], 0)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "no room for a picture of $gw by $gh" }
        paint(f[0])
        val px = ByteBuffer.allocateDirect(gw * gh * 4).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, gw, gh, GL_RGBA, GL_UNSIGNED_BYTE, px)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glDeleteFramebuffers(1, f, 0)
        glDeleteTextures(1, t, 0)
        return Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(px.rewind()) }
    }

    // ---- small tools ----

    /** Test builds: whose fault a complaint of OpenGL's is. (It stays until somebody asks, and then stands in the wrong place.) */
    private fun noted(where: String) {
        if (!com.audiophileheaven.video.BuildConfig.DEBUG) return
        while (true) {
            val e = glGetError()
            if (e == GL_NO_ERROR) return
            Log.w(TAG, "OpenGL error $e after $where")
        }
    }

    private val names = HashMap<String, Int>()
    private fun u(p: Int, name: String) = names.getOrPut("$p/$name") { glGetUniformLocation(p, name) }

    /** A rectangle in pixels from the top left, on a screen of [w] by [h]. */
    private fun quad(p: Int, x: Float, y: Float, qw: Float, qh: Float, w: Float, h: Float) =
        glUniform4f(u(p, "at"), x / w * 2f - 1f, 1f - y / h * 2f, (x + qw) / w * 2f - 1f, 1f - (y + qh) / h * 2f)

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = glCreateShader(type)
            glShaderSource(s, src)
            glCompileShader(s)
            val ok = IntArray(1)
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GL_TRUE) { "shader: " + glGetShaderInfoLog(s) }
            return s
        }
        val p = glCreateProgram()
        glAttachShader(p, shader(GL_VERTEX_SHADER, vs))
        glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
        glLinkProgram(p)
        val ok = IntArray(1)
        glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
        check(ok[0] == GL_TRUE) { "program: " + glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        private const val TAG = "ahv-gl"
        @Volatile var before = false
            private set

        private const val VERT = """#version 300 es
uniform vec4 at;
out vec2 uv;
void main() {
    vec2 c = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    uv = c;
    gl_Position = vec4(mix(at.xy, at.zw, c), 0.0, 1.0);
}"""

        // uv runs from the top left; the decoder's matrix expects a texture whose origin is at the bottom left.
        // Shrinking a big picture: four taps inside each screen pixel, so fine lines do not shimmer.
        // HDR: PQ or HLG light to the screen's ordinary range, 203 nits as white, highlights rolled off (BT.2390's idea),
        // BT.2020 colours to BT.709, written as SDR films are (BT.1886): an HDR film and its SDR twin look alike.
        private const val PICTURE = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES video;
uniform mat4 turn;
uniform int hdr;
uniform float alpha;
uniform vec2 size;
in vec2 uv;
out vec4 color;
uniform int combed;
// one line of a picture made of fields: the odd ones belong to another moment, and where one sticks out from both its
// neighbours the same way it is made of them
vec3 line(float x, float n, float lines) {
    vec3 a = texture(video, vec2(x, (n + 0.5) / lines)).rgb;
    if (mod(n, 2.0) < 0.5) return a;
    vec3 u = texture(video, vec2(x, (n - 0.5) / lines)).rgb;
    vec3 d = texture(video, vec2(x, (n + 1.5) / lines)).rgb;
    vec3 s = min(abs(a - u), abs(a - d)) * step(0.0, (a - u) * (a - d));
    return mix(a, 0.5 * (u + d), smoothstep(0.012, 0.047, max(s.r, max(s.g, s.b))));
}
vec3 tap(vec2 p) {
    vec2 t = (turn * vec4(p.x, 1.0 - p.y, 0.0, 1.0)).xy;
    if (combed == 0) return texture(video, t).rgb;
    float lines = float(textureSize(video, 0).y);
    float y = t.y * lines - 0.5;
    return mix(line(t.x, floor(y), lines), line(t.x, floor(y) + 1.0, lines), fract(y));
}
vec3 pq(vec3 e) {
    vec3 p = pow(max(e, 0.0), vec3(1.0 / 78.84375));
    return pow(max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * 10000.0;
}
vec3 hlg(vec3 e) {
    vec3 s = mix((exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0, e * e / 3.0, vec3(lessThanEqual(e, vec3(0.5))));
    float y = dot(s, vec3(0.2627, 0.6780, 0.0593));
    return s * pow(max(y, 1e-5), 0.2) * 1000.0;
}
void main() {
    vec2 q = 0.25 * fwidth(uv);
    vec3 c = 0.25 * (tap(uv + vec2(-q.x, -q.y)) + tap(uv + vec2(q.x, -q.y)) + tap(uv + vec2(-q.x, q.y)) + tap(uv + q));
    if (hdr != 0) {
        vec3 l = (hdr == 1 ? pq(c) : hlg(c)) / 203.0;
        l = mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187) * l;
        float m = max(max(l.r, l.g), max(l.b, 1e-4));
        float knee = 0.75;
        float t = m <= knee ? m : knee + (1.0 - knee) * (1.0 - exp(-(m - knee) / (1.0 - knee)));
        l = max(l * (t / m), 0.0);
        c = pow(l, vec3(1.0 / 2.4));
    }
    color = vec4(c * alpha, 1.0);
}"""

        // (a painted picture: right colours, right size, nothing left to do)
        private const val PAINTED = """#version 300 es
precision highp float;
uniform sampler2D video;
uniform float alpha;
in vec2 uv;
out vec4 color;
void main() { color = vec4(texture(video, uv).rgb * alpha, 1.0); }"""

        private const val BLUR = """#version 300 es
precision highp float;
uniform sampler2D src;
uniform vec2 hop;
in vec2 uv;
out vec4 color;
void main() {
    vec2 p = vec2(uv.x, 1.0 - uv.y);
    vec3 c = vec3(0.0);
    float sum = 0.0;
    for (int i = -9; i <= 9; i++) {
        float w = exp(-float(i * i) / 40.0);
        c += texture(src, p + hop * float(i)).rgb * w;
        sum += w;
    }
    color = vec4(c / sum, 1.0);
}"""

        // What lies under a plate: the blurred picture under part of the glass's colour, and a soft shadow around it. The rest of the
        // colour and the lit upper edge are drawn by the interface together with the words (Tok.glass): 0.6 here and 0.65 there make
        // the desktop's 0.86. So words never stand on the bare picture, and whichever of the two surfaces is a frame ahead looks
        // like glass already.
        private const val GLASS = """#version 300 es
precision highp float;
uniform sampler2D blurred;
uniform vec4 panel;
uniform vec2 screen;
uniform float radius;
uniform float alpha;
uniform float dp;
uniform float plate;
in vec2 uv;
out vec4 color;
float box(vec2 p, vec2 half_, float r) {
    vec2 q = abs(p) - half_ + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}
void main() {
    vec2 m = vec2(46.0 * dp);
    vec2 px = panel.xy - m + uv * (panel.zw + 2.0 * m);
    vec2 c = panel.xy + 0.5 * panel.zw;
    float d = box(px - c, 0.5 * panel.zw, radius);
    float inside = clamp(0.5 - d, 0.0, 1.0);
    vec3 back = texture(blurred, vec2(px.x / screen.x, 1.0 - px.y / screen.y)).rgb;
    float s = box(px - c - vec2(0.0, 6.0 * dp), 0.5 * panel.zw - 4.0 * dp, radius);
    float shadow = 0.34 * pow(1.0 - smoothstep(-18.0 * dp, 34.0 * dp, s), 2.0);
    float a = mix(shadow, 1.0, inside);
    vec3 body = mix(back, vec3(20.0, 22.0, 26.0) / 255.0, mix(0.6, 1.0, plate));
    color = vec4(body * inside, a) * alpha;
}"""
    }
}
