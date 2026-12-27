// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core

/**
 * What the graphics chip does for the picture beyond showing it: the desktop player's presets, in the phone's words. [level]:
 * how much it asks of the phone; stepping down goes to the next lower one.
 */
enum class Clarity(val word: String, val line: String, val level: Int) {
    ORIGINAL("Original", "The picture exactly as the file has it.", 0),
    CLEAN("Clean", "Skies and dark walls without steps in their shades.", 1),
    DETAIL("Detail", "Restores fine detail in films with real people and places, where they are enlarged. Clean is in it.", 2),
    DRAWN("Drawn", "For animation and drawings: firmer lines. Clean is in it.", 2);

    /** One step down. */
    val lighter: Clarity get() = if (level == 2) CLEAN else ORIGINAL

    companion object {
        /** [DETAIL] works where a film is shown more than this much larger than it is. */
        const val ENLARGED = 1.3f
    }
}
