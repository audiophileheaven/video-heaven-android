// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core

import com.audiophileheaven.video.R

/**
 * What the graphics chip does for the picture beyond showing it: the desktop player's presets, in the phone's words. [level]:
 * how much it asks of the phone; stepping down goes to the next lower one.
 */
enum class Clarity(private val name_: Int, private val line_: Int, val level: Int) {
    ORIGINAL(R.string.clarity_original, R.string.clarity_original_line, 0),
    CLEAN(R.string.clarity_clean, R.string.clarity_clean_line, 1),
    DETAIL(R.string.clarity_detail, R.string.clarity_detail_line, 2),
    DRAWN(R.string.clarity_drawn, R.string.clarity_drawn_line, 2);

    val word get() = t(name_)
    val line get() = t(line_)
    /** For our log. */
    val plain get() = Lang.inEnglish { word }
    /** Its word as a part of a sentence. */
    val said get() = Said(name_)

    /** One step down. */
    val lighter: Clarity get() = if (level == 2) CLEAN else ORIGINAL

    companion object {
        /** [DETAIL] works where a film is shown more than this much larger than it is. */
        const val ENLARGED = 1.3f
    }
}
