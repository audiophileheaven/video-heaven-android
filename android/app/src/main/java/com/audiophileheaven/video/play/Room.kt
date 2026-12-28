// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import java.io.File

/**
 * Has the graphics chip room for the next step up? Looks once a second, as [Verdict] does, and says yes only after [STEADY] seconds without any fault, when what it does now,
 * times what the next step costs more, stays well inside its time. The numbers come from one phone (docs/MOTION-0.6.2.md).
 */
class Room {
    private var clean = 0
    private var sum = 0.0
    private var own = -1L
    private var lost = -1L
    var why = ""
        private set

    fun begin() {
        clean = 0
        sum = 0.0
        own = -1
        lost = -1
    }

    /** [share]: of the chip's time now, [speed]: its clock now, of the most it can, null: not told; [dearer]: so many times the work. */
    fun look(l: Verdict.Look, share: Double, speed: Float?, dearer: Float): Boolean {
        val quiet = own >= 0 && l.own == own && l.lost == lost && l.level == 0 && l.drawn >= FULL * 1000 / l.beat
        own = l.own
        lost = l.lost
        // (a chip that does not tell its clock runs as slowly as it can, so it looks busier than it is: more of its time may be taken then, but only what is there now)
        if (!quiet || share <= 0) {
            clean = 0
            sum = 0.0
            return false
        }
        // (on average: a clock jumps from one second to the next)
        sum += share * dearer * (speed ?: 1f)
        if (++clean < STEADY) return false
        val then = sum / clean
        if (then >= if (speed != null) KNOWN else UNKNOWN) {
            clean = 0
            sum = 0.0
            return false
        }
        why = "${Math.round(100 * then)} % of the chip will do" + if (speed == null) " (its clock is not told)" else ""
        begin()
        return true
    }

    companion object {
        const val STEADY = 8
        const val FULL = 0.96
        /**
         * Of the chip's time at its full clock, as the engine's own clocks count it. On the phone that was measured they said 0.16 to 0.2 where the chip was busy for 0.31 to 0.34;
         * and after minutes of work it ran at 0.42 of its speed and stayed there. So a little under half of what lasts by its own word.
         */
        const val KNOWN = 0.22
        const val UNKNOWN = 0.85
    }
}

/** The graphics chip's clock, where a phone lets an app read it (Qualcomm's do, few others). */
object Chip {
    private val now = listOf("/sys/class/kgsl/kgsl-3d0/gpuclk", "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq", "/sys/kernel/gpu/gpu_clock", "/sys/class/misc/mali0/device/clock")
    private val most = listOf("/sys/class/kgsl/kgsl-3d0/max_gpuclk", "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq", "/sys/kernel/gpu/gpu_max_clock")
    private fun read(l: List<String>) = l.firstNotNullOfOrNull { p -> runCatching { File(p).readText().trim().toLong() }.getOrNull()?.takeIf { it > 0 }?.let(::megahertz) }

    /** Some drivers count in hertz, some in thousands, some in millions. */
    fun megahertz(v: Long): Long = if (v > 10_000_000) v / 1_000_000 else if (v > 10_000) v / 1_000 else v
    fun clock(): Long? = read(now)
    /** Of the most it can: 0 to 1. */
    fun speed(): Float? = clock()?.let { n -> read(most)?.let { m -> (n.toFloat() / m).coerceIn(0.05f, 1f) } }
    fun words() = clock()?.let { n -> read(most)?.let { "$n of $it MHz" } ?: "$n MHz" } ?: "not told"
}
