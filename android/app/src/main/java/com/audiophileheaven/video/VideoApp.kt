// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import android.app.Application
import com.audiophileheaven.video.play.Player

class VideoApp : Application() {
    lateinit var player: Player
        private set

    override fun onCreate() {
        super.onCreate()
        player = Player(this)
        if (BuildConfig.DEBUG) {
            val names = java.util.concurrent.ConcurrentHashMap<Int, String>()
            com.audiophileheaven.video.core.Lang.onAsked = { id, words -> com.audiophileheaven.video.ui.Seen.ask(names.getOrPut(id) { resources.getResourceEntryName(id) }, words) }
        }
    }

    /** The phone speaks another language, or Android's settings chose one for this app. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        player.language.again()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
    }
}
