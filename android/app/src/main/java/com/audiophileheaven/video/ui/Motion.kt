// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.math.abs
import kotlin.math.exp

/**
 * Motion with weight, the desktop's `ah-motion`: springs are critically damped (from rest, no overshoot), exits fall
 * (they accelerate), colours glide. The speeds are the desktop's own angular frequencies; a spring is within 1 % of its
 * target after about 6.6 / omega seconds. Compose's stiffness is omega squared (mass 1).
 */
object Motion {
    /** Tap answers, panels a tap summons: done in about 0.12 s. */
    const val TAP = 55f
    /** The control bar rising: about 0.22 s. */
    const val REVEAL = 30f
    /** What follows a finger (seek, volume, brightness, pinch). */
    const val FOLLOW = 40f
    /** Knobs, handles growing: about 0.18 s. */
    const val HOVERISH = 36f
    const val PRESS = 66f
    const val RELEASE = 27f
    /** Things that are watched settling: the picture finding its size, a thumbnail opening. */
    const val WATCHED = 17f

    fun <T> spring(omega: Float): SpringSpec<T> = spring(Spring.DampingRatioNoBouncy, omega * omega)

    val glide = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
    val fall = CubicBezierEasing(0.5f, 0f, 0.75f, 0f)

    const val GLIDE_MS = 140
    /** The bar and the panels leaving. */
    const val FALL_MS = 180
}

/** True when the phone asks for less motion: things travel less, the curves stay. */
val LocalReducedMotion = staticCompositionLocalOf { false }

/**
 * A level on its way to where a key, a wheel or a finger wants it. It is stepped only while something shows, so between two moves any
 * time may pass; in the middle of one a long gap means that the screen was dark or the app away, and that move is over.
 */
class Way {
    val at = Damped(0f)
    private var lastNs = 0L

    fun begin(from: Float) {
        at.snap(from)
        lastNs = 0
    }

    /** Asked at every step. */
    fun goesOn(ns: Long): Boolean {
        val gap = if (lastNs == 0L) 0 else ns - lastNs
        lastNs = ns
        return gap <= 1_000_000_000
    }
}

/**
 * One value on a critically damped spring, stepped by hand (gestures outside Compose's clock, the subtitles' rise). Closed
 * form, so any frame time is exact. Turning around mid-flight keeps the speed.
 */
class Damped(var value: Float) {
    var velocity = 0f
        private set
    var target = value

    val settled get() = abs(value - target) < 1e-4f && abs(velocity) < 1e-3f

    fun snap(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    /** Returns true while it still moves. */
    fun step(dt: Float, omega: Float): Boolean {
        if (settled) {
            value = target
            velocity = 0f
            return false
        }
        val t = dt.coerceIn(0f, 0.1f)
        val d = value - target
        val b = velocity + omega * d
        val e = exp(-omega * t)
        value = target + (d + b * t) * e
        velocity = (velocity - omega * b * t) * e
        return !settled
    }
}
