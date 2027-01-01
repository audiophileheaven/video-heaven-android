// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.Said
import com.audiophileheaven.video.play.Care.Why

/** One way to make the motion: so many pictures a second, 0: none, drawn into so many lines at most (of a film lying down). */
data class Step(val rate: Int, val lines: Int = WHOLE) {
    /**
     * What it asks of the graphics chip, in thousandths of its time at full speed, for a film of 24 on a screen that draws [screen] a second: measured on one phone
     * (docs/measurements/2026-12-28-phone-bench). On others the numbers differ, the order hardly.
     */
    fun cost(screen: Float) = if (rate == 0) 0f else 24 * PAIR + minOf(rate.toFloat(), screen) * (0.00167f * lines - 0.6f)
    /** For the log, in English always. */
    fun named() = if (rate == 0) "as filmed" else "$rate at $lines lines"

    companion object {
        /** Milliseconds for each picture of the film. */
        private const val PAIR = 4.4f
        const val FULL = 1440
        const val WHOLE = 1080
        const val SMALLER = 720
        val FILMED = Step(0)
    }
}

/**
 * How much of the chosen smooth motion the phone gets to do. The same manners as [Care]: less by itself, one step at a time. What is too much, [Verdict] says. More comes back
 * only when it was heat and that has passed ([cool]), or as long as nothing was too much yet: a phone that nobody knows begins in the middle and climbs where it has [Room].
 * What it held for two minutes is remembered, and films of that kind, and all that ask no more, begin there from then on.
 *
 * [opening]: this run of the app, [day]: today, each as a number; [version]: of the app and of the phone's system. With another one everything is asked anew.
 */
class Ease(private val opening: Long = 0, private val version: String = "", private val day: Long = 0) {
    data class Now(val rate: Int, val why: Why? = null, val lines: Int = Step.WHOLE) {
        val step get() = Step(rate, lines)
    }

    /** What comes first when 120 in the whole size is too much: the same number drawn smaller, or 60 of them in the whole size. They cost nearly the same; the eye decides (docs/MOTION-0.6.2.md). */
    enum class First(/** For the log. */ val word: String) { SMALLER("120, smaller"), SIXTY("60, sharp") }

    var first = First.SMALLER

    /** So many lines the screen has, the phone lying down. */
    var screenLines = Step.FULL

    /** THE ORDER of the steps, here and nowhere else. */
    private fun order(chosen: Int): List<Step> {
        val r = if (chosen <= 60) 60 else 120
        return listOf(Step(r, Step.FULL)) + when {
            r == 60 -> listOf(Step(60), Step(60, Step.SMALLER))
            first == First.SMALLER -> listOf(Step(120), Step(120, Step.SMALLER), Step(60, Step.SMALLER))
            else -> listOf(Step(120), Step(60), Step(60, Step.SMALLER))
        } + Step.FILMED
    }

    /** The same without what is no step here: where the screen draws 60 a second, 120 and 60 are the same work; where it has 1080 lines, none is drawn with more. */
    fun ladder(chosen: Int, screen: Float): List<Step> = order(chosen).map { s ->
        // (a screen of 720 lines shows nothing smaller; the engine never makes more than the screen has)
        if (s.lines == Step.SMALLER && screenLines <= Step.SMALLER) s.copy(lines = Step.WHOLE) else s.copy(lines = minOf(s.lines, maxOf(screenLines, Step.WHOLE)))
    }.distinctBy { it.cost(screen) }

    /** Where a phone begins that nobody knows yet. */
    private fun middle(chosen: Int) = Step(if (chosen <= 60) 60 else 120)

    /** What held for films of a [kind], [times]: in so many runs of the app; [on]: it counts now. */
    private class Held(val kind: Kind, val step: Step, val times: Int, val opening: Long, val day: Long, val on: Boolean)

    private val held = ArrayList<Held>()

    /** So far it has climbed, for films of a kind, and [seconds] it has run there in this run of the app; [good]: for long enough to begin there the next time. */
    private class Up(val step: Step, var seconds: Int = 0, var good: Boolean = false)
    private val climbed = HashMap<Kind, Up>()
    private var warm = MOST
    var saver = false

    /** The trial's comparison: this step, whatever the phone manages. */
    var forced: Step? = null

    private fun most(kind: Kind?, screen: Float) = held.filter { it.on && kind != null && it.kind.like(kind) }.minOfOrNull { it.step.cost(screen) } ?: Float.MAX_VALUE

    fun now(chosen: Int, kind: Kind?, screen: Float = MOST.toFloat()): Now {
        if (chosen == 0) return Now(0)
        if (saver) return Now(0, Why.SAVER)
        forced?.let { return Now(it.rate, null, it.lines) }
        val ladder = ladder(chosen, screen)
        val middle = middle(chosen).cost(screen)
        val most = most(kind, screen)
        // (by what it costs: what was climbed to with 120 chosen counts for 60 as well, the other way round only as far as it goes)
        val up = climbed.filterKeys { kind != null && (it.like(kind) || it.covers(kind)) }.maxOfOrNull { it.value.step.cost(screen) } ?: 0f
        val step = ladder.first { it.cost(screen) <= minOf(most, maxOf(up, middle)) }
        return when {
            step.rate == 0 -> Now(0, Why.LATE)
            warm == 0 -> Now(0, Why.WARM)
            warm < MOST -> Now(minOf(step.rate, warm), Why.WARM, minOf(step.lines, Step.WHOLE))
            else -> Now(step.rate, if (step.cost(screen) >= middle) null else Why.LATE, step.lines)
        }
    }

    /** Too slow, steadily, with what there is [now]: one step down from there. */
    fun tooMuch(kind: Kind, chosen: Int, now: Step, screen: Float) {
        val next = ladder(chosen, screen).firstOrNull { it.cost(screen) < now.cost(screen) } ?: Step.FILMED
        val old = held.firstOrNull { it.kind == kind }
        held.remove(old)
        val times = if (old == null) 1 else if (old.opening == opening) old.times else old.times + 1
        held += Held(kind, next, times, opening, day, true)
        // (it had only been tried, or what once held was too much in two runs of the app: it does not begin there again)
        climbed.entries.removeAll { (k, u) -> (k.like(kind) || k.covers(kind)) && u.step.cost(screen) > next.cost(screen) && (!u.good || times >= 2) }
    }

    /** The next step up, where nothing speaks against it: not warm, and never to what was too much once, be it in an earlier run of the app: a trial that fails is seen. */
    fun above(kind: Kind?, chosen: Int, screen: Float): Step? {
        if (kind == null || chosen == 0 || saver || forced != null || warm < MOST) return null
        val at = now(chosen, kind, screen).step.cost(screen)
        val most = held.filter { it.kind.like(kind) }.minOfOrNull { it.step.cost(screen) } ?: Float.MAX_VALUE
        return ladder(chosen, screen).lastOrNull { it.cost(screen) > at }?.takeIf { it.cost(screen) <= most && at >= middle(chosen).cost(screen) }
    }

    fun climb(kind: Kind, to: Step) {
        climbed.keys.removeAll { it.like(kind) }
        climbed[kind] = Up(to)
    }

    /** One more second without a fault at a [step] above the middle. True, once: it has held, and the next time it begins there. */
    fun holds(kind: Kind, chosen: Int, step: Step, screen: Float): Boolean {
        if (forced != null || step.cost(screen) <= middle(chosen).cost(screen)) return false
        // (a film that began there because a heavier one had: from now on in its own right)
        if (climbed.none { (k, u) -> k.like(kind) && u.step == step }) climb(kind, step)
        val u = climbed.entries.first { it.key.like(kind) }.value
        if (u.good || ++u.seconds < HOLDS) return false
        u.good = true
        return true
    }

    /**
     * To be kept beyond the app's end. One evening is no verdict: what was too slow counts again only when it was so in two runs of the app, and even that is
     * tried again after a week. What held is kept for longer, until the app or the phone's system is another version.
     */
    var kept: Set<String>
        get() = held.map { h -> "${h.kind.word(h.step.rate)}|${h.step.lines}|${h.times}|${h.opening}|${h.day}|$version" }.toSet() +
            climbed.filterValues { it.good }.map { (k, u) -> "${k.word(u.step.rate)}|${u.step.lines}|$HELD|0|0|$version" }
        set(v) {
            held.clear()
            climbed.clear()
            for (w in v) {
                val p = w.split('|')
                if (p.size != 10 || p[9] != version) continue
                val (kind, rate) = kindOf(p.take(5).joinToString("|")) ?: continue
                val step = Step(rate, p[5].toIntOrNull() ?: continue)
                if (p[6] == HELD) { climbed[kind] = Up(step, HOLDS, true); continue }
                val times = p[6].toIntOrNull() ?: continue
                val h = Held(kind, step, times, p[7].toLongOrNull() ?: 0, p[8].toLongOrNull() ?: 0, times >= 2)
                if (day - h.day in 0..WEEK) held += h
            }
        }

    /** Since when it could be more again, and how long that has to last: a minute, longer each time it was too early. */
    private var coolSince = 0L
    private var wait = MINUTE
    private var backAt = 0L

    fun heat(status: Int, at: Long = 0) {
        if (allowed(status) >= warm) return
        // (hardly back, and too warm again: the next time it waits longer, so that nothing goes to and fro)
        if (backAt > 0 && at - backAt < 5 * wait) wait = minOf(2 * wait, 16 * MINUTE)
        backAt = 0
        coolSince = 0
        warm = allowed(status)
    }

    /** Once a second, [at] in milliseconds. True: the phone has been cool for long enough, and more is made again. */
    fun cool(status: Int, at: Long): Boolean {
        if (allowed(status) <= warm) { coolSince = 0; return false }
        if (coolSince == 0L) coolSince = maxOf(1, at)
        if (at - coolSince < wait) return false
        warm = allowed(status)
        coolSince = 0
        backAt = at
        return true
    }

    fun another(status: Int) {
        warm = allowed(status)
        coolSince = 0
    }

    fun chosen(kind: Kind?, status: Int) {
        if (kind != null) held.removeAll { it.kind.like(kind) }
        warm = allowed(status)
        coolSince = 0
    }

    private fun allowed(status: Int) = if (status >= 3) 0 else if (status == 2) 60 else MOST

    /** What the engine did in the last second, by its own count: [drawn] pictures, [wanted] of them, [blended]: that part of them only two pictures of the film laid over each other. */
    data class Made(val drawn: Double, val wanted: Double, val blended: Double)

    companion object {
        private const val MOST = 120
        private const val WEEK = 7
        private const val MINUTE = 60_000L
        /** Seconds, all together: after two minutes of full work the phone that was measured had pulled its chip down to 0.4 of its speed. */
        const val HOLDS = 120
        private const val HELD = "held"
        val CHOICES = listOf(0, 60, 120)

        /** How many pictures a second are to be made for this film: 0 when it has as many already, or when mpv draws words into it, which would bend. */
        fun made(now: Now, fps: Float, words: Boolean): Int = if (words || fps >= now.rate - 1) 0 else now.rate

        /** Which of the choices is what runs now: the one that is lit. The one that was chosen keeps an outline. */
        fun lit(chosen: Int, now: Now, state: State): Int = when (state) {
            State.RUNS -> if (chosen == 0) 0 else now.rate
            // (soon it runs: nothing blinks for the seconds it takes)
            State.WARMING -> now.rate
            else -> 0
        }

        private fun word(now: Now) = if (now.rate == 0) Said(R.string.motion_now_filmed) else Said(if (now.lines < Step.WHOLE) R.string.motion_now_rate_smaller else R.string.motion_now_rate, now.rate)

        /** Why the graphics do not do it, as the engine says it: the three reasons a phone was seen to have in our words, any other in its own. */
        private fun reason(why: String): String = when {
            why.startsWith(OLD_ES) -> t(R.string.motion_why_es, why.removePrefix(OLD_ES))
            why == "no picture in between came" -> t(R.string.motion_why_none_came)
            why == "their driver loses the movement" -> t(R.string.motion_why_loses)
            else -> t(R.string.motion_why_raw, why)
        }

        private const val OLD_ES = "needs OpenGL ES 3.1: this is "

        /** Said once, when it becomes less. */
        fun said(now: Now): Said? = when (now.why) {
            Why.LATE -> Said(R.string.motion_said_late, word(now))
            Why.WARM -> Said(R.string.motion_said_warm, word(now))
            Why.SAVER -> Said(R.string.motion_said_saver)
            Why.CANNOT, null -> null
        }

        /** Said once at the beginning of a film for which it rests from the start. */
        fun rests(chosen: Int) = Said(R.string.motion_said_rests, chosen)

        /**
         * The line under the choice. [state]: what the engine is doing; [fps]: the film's pictures a second as played; [screen]: so many a second the
         * screen draws, as Android's beat tells it, not what it could.
         */
        fun line(chosen: Int, now: Now, state: State, fps: Float, screen: Float, why: String): String = when {
            chosen == 0 -> t(R.string.motion_filmed_line)
            state == State.NO_CORE -> t(R.string.motion_core)
            state == State.CANNOT -> t(R.string.motion_cannot, reason(why))
            now.why == Why.SAVER -> t(R.string.clarity_saver)
            now.why == Why.WARM -> t(R.string.motion_warm, word(now))
            now.why == Why.LATE && now.rate == 0 -> t(R.string.motion_late, chosen)
            state == State.WORDS -> t(R.string.motion_words)
            fps >= now.rate - 1 -> t(R.string.motion_enough, fps.toInt())
            now.why == Why.LATE -> t(if (now.lines < Step.WHOLE) R.string.motion_less_smaller else R.string.motion_less, minOf(now.rate, Math.round(screen)), chosen)
            state == State.WARMING -> t(R.string.motion_warming)
            screen < now.rate - 1 -> t(R.string.motion_screen, Math.round(screen))
            // (what runs, not what was chosen: a trial can hold another step)
            else -> t(if (now.lines < Step.WHOLE) R.string.motion_runs_smaller else R.string.motion_runs, now.rate)
        }

        /** What can stand there while the panel is open, for its room. */
        fun notes(screen: Float): List<String> = CHOICES.flatMap { c ->
            listOf(
                Now(c) to State.RUNS, Now(c) to State.WARMING, Now(c) to State.WORDS, Now(0, Why.LATE) to State.RESTS, Now(60, Why.WARM) to State.RUNS,
                Now(120, Why.LATE, Step.SMALLER) to State.RUNS,
            ).flatMap { (n, s) -> listOf(24f, 120f).flatMap { f -> listOf(screen, 60f).map { line(c, n, s, f, it, "") } } }
        }

        /** The information card's words, short: they have to stand on an upright phone in the largest letters. [m]: null while the engine has said nothing yet. */
        fun card(now: Now, state: State, fps: Float, m: Made?): String = when {
            state == State.NO_CORE -> t(R.string.motion_card_core)
            state == State.CANNOT -> t(R.string.motion_card_cannot)
            now.why == Why.SAVER -> t(R.string.motion_card_saver)
            now.rate == 0 -> t(if (now.why == Why.WARM) R.string.motion_card_warm else R.string.motion_card_late)
            state == State.WORDS -> t(R.string.motion_card_words)
            state == State.WARMING -> t(R.string.motion_card_warming)
            state != State.RUNS -> t(R.string.motion_card_enough, fps.toInt())
            m == null || m.wanted <= 0 -> t(R.string.motion_card_begins)
            m.blended >= 0.1 -> t(R.string.motion_card_blended, Math.round(minOf(m.drawn, m.wanted)), Math.round(m.wanted), Math.round(m.blended * 100))
            else -> t(if (now.lines < Step.WHOLE) R.string.motion_card_smaller else R.string.motion_card_made, Math.round(minOf(m.drawn, m.wanted)), Math.round(m.wanted))
        }
    }

    enum class State { OFF, NO_CORE, CANNOT, WORDS, RESTS, WARMING, RUNS }
}
