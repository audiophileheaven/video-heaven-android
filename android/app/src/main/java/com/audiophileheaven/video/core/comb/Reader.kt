// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.comb

/** A few pictures of a file, read beside the film that plays: `native/comb`. One thread at a time for one handle, but for [stop]. */
class Reader {
    external fun make(): Long
    /** 0, or why not: 1 no film of television's size in it, 2 it cannot be read, 3 stopped. The file handle [fd] is the reader's from here on. */
    external fun open(h: Long, fd: Int, start: Double, tallest: Int): Int
    external fun threads(h: Long, n: Int): Int
    /** Pictures at one place. 1: there may be more to see, 0: all is known, below 0: it cannot be read, or was stopped. */
    external fun look(h: Long): Int
    external fun stop(h: Long)
    /** What is known by now, for [Found.read]. */
    external fun told(h: Long): ByteArray
    external fun free(h: Long)
    /** mpv's `vf` for a part; null when it cannot be said. */
    external fun filters(kind: Int, top: Boolean, beat: Boolean, fps: Double, format: ByteArray, plays: Boolean): ByteArray?

    companion object {
        /** Taller than this there is no interlaced video, only one that was made from it: its lines lie at no even distance, and nothing here can mend that. */
        const val TALLEST = 1152

        val there: Boolean by lazy { runCatching { System.loadLibrary("ahv_comb") }.onFailure { why = it.message.orEmpty() }.isSuccess }

        @Volatile var why = ""
            private set

        /** mpv's filters for a part of a file, "" for none. [plays]: put in while the film plays on, not for reading it from some place. */
        fun words(plan: Plan, p: Part, plays: Boolean): String {
            if (p.weave == Weave.WHOLE || !there) return ""
            // (one picture for each frame: half the work of television's two, and an eighth of putting a film's halves together)
            if (plan.light) return "@ahcombin:format=fmt=${plan.format.ifEmpty { "yuv420p" }},@ahcomb:lavfi=[bwdif=mode=send_frame:parity=${if (p.top) "tff" else "bff"}:deint=all]"
            return Reader().filters(p.weave.ordinal, p.top, p.beat, plan.fps, plan.format.ifEmpty { "yuv420p" }.toByteArray(), plays)?.toString(Charsets.UTF_8).orEmpty()
        }
    }
}
