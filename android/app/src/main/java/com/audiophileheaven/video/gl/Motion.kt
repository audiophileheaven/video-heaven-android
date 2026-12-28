// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.gl

import com.audiophileheaven.video.BuildConfig
import com.audiophileheaven.video.core.Painter
import kotlin.math.roundToInt

/**
 * New pictures between the film's own. What makes them is a part of its own (`native/motion`), which a build has or has not (the switch
 * `motion` in android/app/build.gradle.kts); without it [make] answers null and nothing here is ever used. Everything runs on the
 * compositor's thread, except where it says otherwise.
 */
interface Motion {
    /** Any thread. Pictures a second that are wanted, 0: none are made, each of the film's own stands at its time. */
    var rate: Int
    var playing: Boolean
    var speed: Double
    var fps: Double

    /** Its own numbers, once a second while it runs (JSON), for any thread. */
    val report: String
    /** Why it cannot be on this phone; "" while nothing speaks against it. */
    var refused: String
    /** Its library is in this build and loads here. */
    val there: Boolean
    /** Between [begin] and [end]. */
    val ready: Boolean
    /** Seconds from one beat of the screen to the next. */
    val period: Double

    /** Any other thread, once, before the first [begin]: gets the graphics driver ready. Null: well; else what went wrong. */
    fun warm(w: Int, h: Int, look: Boolean): String?
    fun begin(w: Int, h: Int): Boolean
    /** [lost]: the graphics context is gone already. */
    fun end(lost: Boolean = false)
    /** The painter has a picture: in with it, [w] by [h], or away. */
    fun take(p: Painter, w: Int, h: Int)
    /** The film is closed: none of its pictures may come any more. */
    fun forget()
    /** The picture seen at [seen], on a screen that beats every [periodNs]: 0 none yet, 1 drawn, 2 the one before. [always]: drawn in any case. */
    fun draw(seen: Long, periodNs: Long, fbo: Int, w: Int, h: Int, always: Boolean): Int
    /** Whether the engine really moves anything on this phone, looked at while it was warmed up (asked for: warm); empty before. */
    val looked: String
    /** Any thread: a stumble is over, the engine leaves its lighter ways and begins anew with the next beat. */
    fun anew()

    companion object {
        /** The part that makes them, when this build has it. By name: the app is whole without it. Its library is loaded once somebody asks for [there], not before. */
        fun make(): Motion? = if (!BuildConfig.MOTION) null else runCatching { Class.forName("com.audiophileheaven.video.motion.Smooth").getDeclaredConstructor().newInstance() as Motion }.getOrNull()

        /** The pictures are wanted so many seconds of the film before their sound: three pictures of a film with 24 a second. */
        const val LEAD = 0.125
        /** The most it works on: more is not worth a phone's warmth. */
        private const val LONG = 1920
        private const val SHORT = 1080
        private const val MOST = 1440

        /** Is [next] a picture that comes after [last] in the film, with at most a few lost between them? [each]: seconds a picture stands. */
        fun follows(last: Double, next: Double, each: Double) = next > last && next - last < maxOf(0.2, 4.5 * each)

        /** How large the pictures are that go in: as the film stands on this screen lying down, never more than so many [lines]. */
        fun size(aspect: Float, screenLong: Int, screenShort: Int, lines: Int = SHORT): Pair<Int, Int> {
            val most = lines.coerceIn(240, MOST)
            val a = (if (aspect > 0.01f) aspect else 16 / 9f).coerceIn(0.1f, 10f)
            val lying = a >= 1
            val boxW = if (lying) minOf(LONG * most / SHORT, screenLong) else minOf(most, screenShort)
            val boxH = if (lying) minOf(most, screenShort) else minOf(LONG * most / SHORT, screenLong)
            val w = minOf(boxW.toFloat(), boxH * a)
            fun even(v: Float) = maxOf(32, (v / 2).roundToInt() * 2)
            return even(w) to even(w / a)
        }
    }
}
