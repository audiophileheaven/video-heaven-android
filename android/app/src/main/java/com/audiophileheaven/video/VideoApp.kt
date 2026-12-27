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
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
    }
}
