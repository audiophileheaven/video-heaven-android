// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import kotlin.math.ceil
import kotlin.math.floor

/** The volume over our own USB driver, 0 to 1, and what it is in dB below full (docs/USB-LOUDNESS.md; `soft_place` in native/usb). */
object Loud {
    /** From the lowest place to the highest. Below the lowest there is silence. */
    const val SPAN = 60
    /** Of the keys: 2 dB each. */
    const val STEPS = 30
    /** "Safe level for a new DAC": the music app's words, value and bounds. */
    const val SAFE_DB = -30
    const val SAFE_MIN = -60
    const val SAFE_MAX = -10

    /**
     * Android's own sound after ours: how much lower it begins, in dB. At least 24, and never above what was heard last ([ours] and
     * [android], both in dB on the same DAC; either may be unknown).
     */
    fun below(ours: Double, android: Double) = (if (ours.isNaN() || android.isNaN()) 0.0 else ours - android).coerceIn(-70.0, -24.0)

    /** What a DAC's level is kept under. Never a word of ours that changes with the language: a level from weeks ago would come back with it. */
    fun keyOf(name: String, vendor: Int, product: Int, serial: String) = "${name.ifEmpty { NAMELESS }} $vendor:$product $serial".trim()

    /** A DAC that says neither its name nor its maker's. Levels are kept under it since the first version of this driver: it stays in English, letter for letter. */
    const val NAMELESS = "USB DAC"

    /** It takes this long to come up: three seconds for 24 dB, more for more. */
    fun easeMs(below: Double) = (below / -24 * 3_000).toInt()

    /** [x]: 0 to 1 of that time. Even to the ear, from rest to rest. */
    fun eased(x: Float, below: Double): Float {
        val t = x.coerceIn(0f, 1f)
        return if (t >= 1f) 1f else Math.pow(10.0, below * (1 - t * t * (3 - 2 * t)) / 20).toFloat()
    }

    fun place(db: Double) = (1 + db / SPAN).coerceIn(1.0 / SPAN, 1.0).toFloat()
    fun db(place: Float) = if (place <= 0f) Double.NEGATIVE_INFINITY else SPAN * (place - 1.0)

    /** One press of a key: to the next even place, never past it the other way. */
    fun step(at: Float, up: Boolean) = ((if (up) floor(at * STEPS + 1.001f) else ceil(at * STEPS - 1.001f)) / STEPS).coerceIn(0f, 1f)

    /**
     * "Sound on" after "mute": the level of before, less by as much as the DAC's own volume went up meanwhile ([stood] then, [stands] now, in dB; NaN: unknown).
     */
    fun again(before: Float, stood: Double, stands: Double): Float =
        if (stood.isNaN() || stands.isNaN() || stands <= stood) before else (before - (stands - stood) / SPAN).coerceAtLeast(1.0 / SPAN).toFloat()

    /**
     * Where a DAC nobody has heard here yet begins: the safe level, or lower when Android played through it more quietly just now
     * ([android], its media volume on that DAC in dB). A phone turned right down does not make it unhearable.
     */
    fun first(safeDb: Int, android: Double) = place(minOf(safeDb.toDouble(), if (android.isNaN()) 0.0 else android.coerceAtLeast(-50.0)))
}

/** Whose volume a finger moves. When the sound goes elsewhere meanwhile, the finger no longer counts until it is lifted. */
class Grip {
    private var on = ""
    private var let = false

    /** True while it still moves the output it began on. */
    fun holds(output: String): Boolean {
        if (let) return false
        if (on.isEmpty()) on = output
        if (on != output) let = true
        return !let
    }

    /** What it asks for cannot be done now: it no longer counts until it is lifted. */
    fun drop() {
        let = true
    }

    fun lift() {
        on = ""
        let = false
    }
}
