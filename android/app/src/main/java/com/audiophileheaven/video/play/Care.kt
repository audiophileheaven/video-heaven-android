// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.core.Clarity

/**
 * How much of the chosen [Clarity] the phone gets to do. The viewer's choice stays what it is; this says what is drawn now, and
 * why it is less. Less by itself, one step at a time; more again only with another film, a new choice, or when battery saver
 * ends: never back and forth in the middle of a film.
 */
class Care {
    enum class Why { LATE, WARM, SAVER, CANNOT }
    data class Now(val look: Clarity, val why: Why? = null)

    /** Kinds of films whose pictures came late, and the most this phone manages with them. */
    private val late = ArrayList<Pair<Kind, Int>>()
    private var warm = MOST
    var saver = false
    /** What this phone's graphics can draw at all. */
    var can: Set<Clarity> = Clarity.entries.toSet()

    fun now(chosen: Clarity, kind: Kind?): Now {
        if (chosen == Clarity.ORIGINAL) return Now(chosen)
        if (saver) return Now(Clarity.ORIGINAL, Why.SAVER)
        var look = chosen
        var why: Why? = null
        if (look !in can) {
            look = if (Clarity.CLEAN in can) Clarity.CLEAN else Clarity.ORIGINAL
            why = Why.CANNOT
        }
        val pictures = late.filter { kind != null && it.first.like(kind) }.minOfOrNull { it.second } ?: MOST
        if (minOf(pictures, warm) < look.level) {
            why = if (warm <= pictures) Why.WARM else Why.LATE
            while (look.level > minOf(pictures, warm)) look = look.lighter
        }
        return Now(look, why)
    }

    /** What was too much, to be kept: a weak phone need not stumble over the same film every day. */
    var kept: Set<String>
        get() = late.map { (k, n) -> k.word(n) }.toSet()
        set(v) {
            late.clear()
            late += v.mapNotNull(::kindOf)
        }

    /** Pictures came late with [look]: from now on less, for films like this one. */
    fun tooMuch(kind: Kind, look: Clarity) {
        // (one word for each kind, the lowest: the list stays short)
        late.removeAll { it.first == kind }
        late += kind to look.lighter.level
    }

    /** Android's word for the phone's heat (0 none, 1 light, 2 moderate: it slows down, 3 severe …). It only takes away here. */
    fun heat(status: Int) {
        warm = minOf(warm, allowed(status))
    }

    /** Another film begins: what the heat took away comes back when the phone is cool again. */
    fun another(status: Int) {
        warm = allowed(status)
    }

    /** The viewer chose anew: tried again, whatever was too much before. */
    fun chosen(kind: Kind?, status: Int) {
        if (kind != null) late.removeAll { it.first.like(kind) }
        warm = allowed(status)
    }

    companion object {
        private const val MOST = 2

        /** Said once when less is drawn from now on. */
        fun said(before: Clarity, now: Now, moving: Boolean = false): String = when (now.why) {
            Why.LATE -> "${before.word} is too much ${if (moving) "beside smooth motion" else "for this film"} here: now ${now.look.word}"
            Why.WARM -> "The phone gets warm: the picture is now ${now.look.word}"
            Why.SAVER -> "Battery saver: the picture is Original until it is off"
            Why.CANNOT -> "This phone's graphics do not draw ${before.word}: now ${now.look.word}"
            null -> ""
        }

        /** The line under the choice. [enlarged]: how many times its own size the film is shown, 0 when nobody knows. */
        fun line(chosen: Clarity, now: Now, mpv: Boolean, enlarged: Float): String = when {
            chosen == Clarity.ORIGINAL -> chosen.line
            !mpv -> "Only the mpv core does this; Android's own plays now."
            now.why == Why.LATE -> "Too much for this phone with this film: ${now.look.word} is drawn. Tap ${chosen.word} to try again."
            now.why == Why.WARM -> "The phone is warm: ${now.look.word} is drawn, until the next film. Tap ${chosen.word} to try again."
            now.why == Why.SAVER -> "Rests while battery saver is on."
            now.why == Why.CANNOT -> "This phone's graphics do not draw it: ${now.look.word} is drawn."
            chosen == Clarity.DETAIL && enlarged > 0 && enlarged <= Clarity.ENLARGED -> "Rests with this film, which is shown at ${"%.1f".format(java.util.Locale.ROOT, enlarged)} times its size: it works from 1.3. Clean is drawn."
            else -> chosen.line
        }

        /** What can stand there while the panel is open, for its room: nothing below may move when another look is chosen, or one becomes less by itself. */
        fun notes(looks: Collection<Clarity>): List<String> = looks.flatMap { c ->
            val less = if (c.level > 0) listOf(Now(c.lighter, Why.LATE), Now(c.lighter, Why.WARM)) else emptyList()
            // (the next film may be a small one or a large one)
            (less + Now(c)).flatMap { n -> listOf(1f, 2f).map { under(c, n, true, it, looks) } }
        }

        /** All that stands under the choice: the line, what the looks cost, and which of them this phone cannot draw ([looks]: those it can). */
        fun under(chosen: Clarity, now: Now, mpv: Boolean, enlarged: Float, looks: Collection<Clarity>): String {
            val missing = Clarity.entries.filter { it !in looks }.map { it.word }
            return listOf(
                line(chosen, now, mpv, enlarged),
                if (chosen == Clarity.ORIGINAL) "The others ask more of the phone: it gets warmer and uses more battery."
                else if (now.why == null && mpv) "It asks more of the phone, which gets warmer and uses more battery." else "",
                if (missing.isEmpty() || now.why == Why.CANNOT) "" else "${missing.joinToString(" and ")} ${if (missing.size > 1) "are" else "is"} not offered: this phone's graphics cannot draw ${if (missing.size > 1) "them" else "it"}.",
            ).filter { it.isNotEmpty() }.joinToString(" ")
        }
    }

    private fun allowed(status: Int) = if (status >= 3) 0 else if (status == 2) 1 else MOST
}
