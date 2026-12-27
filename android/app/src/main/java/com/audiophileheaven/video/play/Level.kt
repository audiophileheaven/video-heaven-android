// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Android's media volume, for the output that plays now, in Android's own few steps. */
interface Steps {
    val most: Int
    /** Where it stands. 0 also where Android has nothing better to say: a sound held silent, an output with a volume of its own. */
    var at: Int
    /** This device leaves the volume to what is plugged into it. */
    val fixed: Boolean
}

/**
 * The volume over Android's mixer, 0 to 1. Android has 15 steps or so; what lies between two of them is lowered here ([share]).
 *
 * Android does not say whether a step reaches the output. Most stand where they are put (a phone's speaker, headphones). Some are
 * "either max or muted" (HDMI on many phones): asked for step 1 they take the last one. Some may read 0 whatever is asked, and play all
 * the same. So every step is read back, and what Android did not do is done here, only ever by lowering. Where a step does nothing at
 * all the app's share alone is the volume ([alone]): 100 % is then everything the output gives.
 *
 * Nothing gets louder than it was asked to: when Android goes up, the share goes down first. What was lowered is on its way to the
 * output for some tenths of a second, so between two of Android's steps the upper one is heard for that long, as with every press of
 * a volume key; anything that could be more than one step (an output that knows only silence and full) waits for [LATE] ms.
 *
 * Outputs come and go, and the news of it comes a little late: before anything is learned about an output, or Android's step is moved,
 * [where] says which one it is now.
 *
 * [where] says null while somebody else has the output (our own USB driver): then nothing is asked and nothing learned.
 *
 * [put]: the share to be drawn from the sound now. [later]: something in so many milliseconds. [gently]: what plays from now on may be
 * louder than what was heard: it has to begin far below; called before the share goes up. Main thread only.
 */
class Level(
    private val android: Steps, private val put: (Float) -> Unit, private val later: (Long, () -> Unit) -> Unit,
    private val gently: () -> Unit = {}, private val where: () -> String? = { null },
) {
    enum class Kind {
        /** Stands where it is put. */
        STEPS,
        /** Silence or everything, nothing between. */
        FULL,
        /** Reads 0 and stays there. */
        DEAF,
    }

    /** What is known of one output. [step]: where Android stood when it was looked at last; -1: never. */
    data class Stand(val kind: Kind = Kind.STEPS, val share: Float = 1f, val step: Int = -1) {
        fun word() = "$kind $share $step"

        companion object {
            fun read(word: String): Stand? {
                val p = word.split(' ')
                val share = p.getOrNull(1)?.toFloatOrNull()?.takeIf { it in 0f..1f } ?: return null
                return Stand(Kind.entries.firstOrNull { it.name == p[0] } ?: return null, share, p.getOrNull(2)?.toIntOrNull() ?: return null)
            }
        }
    }

    private val stands = HashMap<String, Stand>()
    /** Where the sound goes. */
    var output = ""
        private set
    private var here = Stand()
    /** The number last known here: once the output has changed Android answers for the new one. */
    private var last = 0f
    /** Goes up with every change of the output: what was to be done later for the one before is not done. */
    private var turn = 0
    /** The output's full step is on its way. */
    private var coming = false
    /** Outputs whose Android step was taken to 0 here and is to be given back: one may leave and return before that is done. */
    private val owed = HashSet<String>()
    /** The sound is held silent for a moment, to ask an output that reads 0 whether it means it; [wish]: what was asked for meanwhile. */
    private var asking = false
    private var wish = Float.NaN
    /** Somebody moves the volume, and Android does not do it: said once for each output (for the phone's own at every try). */
    var onRefused: (() -> Unit)? = null
    private val told = HashSet<String>()
    private fun tell() { if (told.add(output) || !far) onRefused?.invoke() }

    /** What the app lowers now, 0 to 1. */
    val share get() = here.share
    val kind get() = here.kind

    /** The app's share is all of the volume that can be moved from here. */
    val alone: Boolean get() { look(); return android.fixed || here.kind != Kind.STEPS }

    /** Something was set since this was asked last: worth keeping. */
    private var news = false
    fun takeNews() = news.also { news = false }

    fun kept(): Map<String, String> = (stands + (output to here)).filter { it.key.isNotEmpty() && it.value.step >= 0 }.mapValues { it.value.word() }
    fun keep(words: Map<String, String>) = words.forEach { (k, w) -> Stand.read(w)?.let { stands[k] = it } }

    /** Turned down to nothing here, on both sides. Asked once a second, for the time nobody looks at the number. */
    val hushed get() = here.kind == Kind.STEPS && here.step == 0 && here.share == 0f

    /** The phone's own speaker and its plain headphone socket mean it when they read 0. */
    private val far get() = ':' in output

    /** The sound goes to [to] from now on. */
    fun goesTo(to: String) {
        if (to == output) return
        val from = here
        val first = output.isEmpty()
        if (!first) stands[output] = here
        output = to
        turn++
        coming = false
        asking = false
        wish = Float.NaN
        val at = android.at
        val known = stands[to]
        here = when {
            // (one share for all of them there: a new one begins as low as the one before)
            android.fixed -> known ?: from
            // (or it left again before it was asked)
            known == null || known.step < 0 -> Stand()
            known.kind != Kind.STEPS || known.step == at -> known
            // (moved by somebody else meanwhile. Up: what the app lowered stays, as it does while the output stays. Down: that is lower already)
            else -> Stand(share = if (known.step in 1..at) known.share else 1f, step = at)
        }
        // (one that stands on its own again needs no step back. One that is owed it says 0 only until it has it)
        if (at > 0) owed -= to
        val owes = here.kind == Kind.FULL && here.share > 0f && to in owed
        if (!first && (from.kind != Kind.STEPS || (if (owes) here.share else number(at)) > last + 0.01f)) gently()
        when {
            !first && here.kind == Kind.FULL && at > 0 && here.share < from.share -> {
                // (what is on its way to it now was lowered less: silent until that has gone by)
                android.at = 0
                put(here.share)
                full()
            }
            owes -> {
                put(here.share)
                full()
            }
            here.kind == Kind.STEPS && here.step < 0 && at == 0 && far && !android.fixed -> wonder(if (first) 1f else last)
            else -> put(here.share)
        }
        last = number(android.at)
    }

    /** The news of another output has not come yet, and what is asked now is about the one before. */
    private fun moved(): Boolean {
        val before = output
        where()?.let(::goesTo)
        return output != before
    }

    /** An output nobody set yet reads 0. If it means it nothing is heard anyway; if not it plays at full: a moment's silence, then it is asked. */
    private fun wonder(before: Float) {
        asking = true
        put(0f)
        val mine = turn
        later(LATE) {
            if (mine != turn || moved()) return@later
            asking = false
            if (where() == null) {
                // (our own driver took it meanwhile: whatever Android plays now is not what this was about)
                wish = Float.NaN
                put(here.share)
                return@later
            }
            if (android.at == 0) {
                android.at = 1
                val got = android.at
                if (got > 0) android.at = 0
                here = Stand(if (got == 0) Kind.DEAF else if (got > 1 && got == android.most) Kind.FULL else Kind.STEPS, 1f, 0)
                news = true
            }
            if (number(android.at) > before + 0.01f) gently()
            put(here.share)
            last = number(android.at)
            val w = wish
            wish = Float.NaN
            if (!w.isNaN()) to(w)
        }
    }

    /** An output that answers after all is one like every other. What the app lowers stays: it does not get louder by that. */
    private fun look() {
        if (android.fixed) return
        if (here.kind == Kind.STEPS) {
            // (silent on both sides, see [steps]: somebody else turned Android's up again, so it is to be heard)
            if (hushed) android.at.let { if (it > 0 && !moved()) freed(it) }
            return
        }
        val at = android.at
        if (at > 0 && (here.kind == Kind.DEAF || at < android.most) && !moved()) if (here.share == 0f) freed(at) else here = here.copy(kind = Kind.STEPS, step = at)
    }

    /** Silent here, and turned up by somebody else: whoever did that wants to hear it. */
    private fun freed(at: Int) {
        here = Stand(step = at)
        gently()
        put(1f)
    }

    private fun number(at: Int) = when {
        asking -> 0f
        android.fixed || here.kind == Kind.DEAF -> here.share
        here.kind == Kind.FULL -> if (at == 0 && !coming) 0f else here.share
        else -> (at * here.share / android.most.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    /** 0 to 1. */
    fun now(): Float {
        look()
        var n = number(android.at)
        // (another number than before: perhaps it is another output's)
        if (abs(n - last) > 0.0005f && moved()) n = number(android.at)
        last = n
        return n
    }

    fun to(v: Float) {
        if (v.isNaN()) return
        val whose = output
        look()
        // (it was meant for the one before)
        if (output != whose) return
        val want = v.coerceIn(0f, 1f) + 0f   // (no "minus nothing")
        when {
            asking -> wish = want
            android.fixed -> lower(want, android.at)
            // (asked for as much as there is, or more: perhaps it answers by now. Then its quietest step is the beginning)
            here.kind == Kind.DEAF -> if (want < here.share || !answers()) lower(want, 0)
            here.kind == Kind.FULL -> {
                lower(want, android.most)
                if (want > 0f && android.at == 0) full()
            }
            else -> steps(want)
        }
        if (here.kind != Kind.STEPS) tell()
        last = number(android.at)
    }

    private fun steps(want: Float) {
        val most = android.most.coerceAtLeast(1)
        val before = android.at
        val at = want * most
        val step = ceil(at - 0.001f).toInt().coerceIn(0, most)
        // (a wish that was about another output. Before a step is moved, and when Android does not stand where it was seen last)
        if ((step != before || here.step >= 0 && here.step != before) && moved()) return
        if (step != before) {
            if (step > before) put(minOf(here.share, at / step))
            android.at = step
        }
        val got = if (step == before) before else android.at
        when {
            // (at 0 what is on its way to a television is silent too: should it be one that knows only full, waking it is no blast)
            got == step || got in 1 until most -> lower(if (got > 0) minOf(1f, at / got) else if (far) 0f else 1f, got)
            moved() -> Unit
            got > 0 -> {
                // asked for less it takes everything
                here = here.copy(kind = Kind.FULL)
                if (before == 0) android.at = 0
                lower(want, most)
                if (before == 0) full()
                tell()
            }
            else -> {
                // asked for more it stays at 0. The phone's own means it (somebody holds the sound silent); another output may play all the same,
                // and whatever is heard of it is all there is, as loud as it was
                if (far) here = here.copy(kind = Kind.DEAF)
                lower(here.share, 0)
                tell()
            }
        }
    }

    /** One that read 0 is asked once more. */
    private fun answers(): Boolean {
        if (moved()) return true
        android.at = 1
        val got = android.at
        if (got == 0) return false
        if (got > 1 && got == android.most) {
            android.at = 0
            here = here.copy(kind = Kind.FULL)
            lower(minOf(here.share, 1f / got), got)
            full()
        } else {
            here = Stand()
            lower(1f, got)
        }
        return true
    }

    /** One press of a volume key: a whole step of Android's. */
    fun step(up: Boolean): Float {
        // (while a full step is on its way nothing is heard: a key held down would add up unheard)
        if (up && coming) return now()
        val most = android.most.coerceAtLeast(1)
        val at = now() * most
        to((if (up) floor(at + 1.001f) else ceil(at - 1.001f)) / most)
        return now()
    }

    private fun lower(share: Float, step: Int) {
        val next = here.copy(share = share, step = step)
        if (next != here) news = true
        here = next
        put(share)
    }

    /** An output that knows only silence and full: its full step, once the sound that was not lowered yet has gone by. */
    private fun full() {
        if (coming) return
        coming = true
        owed += output
        val mine = turn
        later(LATE) {
            if (!coming || mine != turn) return@later
            coming = false
            // (it left in this very moment, or our own driver has it: what Android says now is about another one, and this one is still owed its step.
            // In this order: asking where() brings the news at once, and moved() after it would see no change)
            if (moved() || where() == null) return@later
            if (android.at > 0) owed -= output
            // (the smallest step: it takes everything by itself, and one that was misjudged stays at its quietest)
            if (here.kind == Kind.FULL && here.share > 0f && android.at == 0 && !moved() && where() != null) {
                android.at = 1
                owed -= output
            }
        }
    }

    /** For the page with the numbers. */
    fun words(): String {
        val v = now()
        fun p(f: Float) = "${Math.round(f * 100)} %"
        return "${p(v)} (Android ${android.at} of ${android.most}, the app's share ${p(share)}; " + when {
            android.fixed -> "this device has no volume"
            here.kind == Kind.FULL -> "the output knows only full or silent"
            here.kind == Kind.DEAF -> "the output does not answer"
            else -> "the output follows"
        } + ")"
    }

    companion object {
        /** Longer than any way to an output that was measured (0.35 s over HDMI on a phone). */
        const val LATE = 700L
    }
}
