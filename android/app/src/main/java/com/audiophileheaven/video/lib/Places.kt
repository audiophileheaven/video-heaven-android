// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t

/**
 * Folders as they are shown. What a folder is called on the disk stays; where a word of ours stands in its path ("SD card/Films"), the path holds a sign instead,
 * and the word is put in when somebody looks: so a folder is the same one in every language.
 */
object Places {
    const val CARD = "\u0001card"
    const val CARD_UNNAMED = "\u0001unnamed"
    const val PHONE = "\u0001phone"
    const val VIDEOS = "\u0001videos"
    const val FOLDER = "\u0001folder"

    fun shown(path: String): String {
        if (!path.startsWith('\u0001')) return path
        val sign = path.substringBefore('/')
        return t(
            when (sign) {
                CARD -> R.string.place_card
                CARD_UNNAMED -> R.string.place_card_unnamed
                PHONE -> R.string.place_phone
                FOLDER -> R.string.place_folder
                else -> R.string.place_videos
            }
        ) + path.removePrefix(sign)
    }
}
