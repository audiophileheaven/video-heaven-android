// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import android.app.Application
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Icon
import com.audiophileheaven.video.MainActivity
import com.audiophileheaven.video.R
import com.audiophileheaven.video.lib.Memory
import com.audiophileheaven.video.lib.Names
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The app icon's long press: the last films, each with its picture, one tap back into them. */
class Shortcuts(private val app: Application, private val player: Player, private val scope: CoroutineScope) {
    private val sm = app.getSystemService(ShortcutManager::class.java)
    private var job: Job? = null

    /** Soon, and once for a row of quick skips. */
    fun refresh(after: Long = 3_000) {
        if (sm == null) return
        job?.cancel()
        job = scope.launch {
            delay(after)
            val last = player.store.recent(HOW_MANY) { it.key.startsWith("/") }
            withContext(Dispatchers.IO) {
                runCatching { sm.dynamicShortcuts = last.mapIndexed { i, m -> shortcut(m, i) } }.onFailure { android.util.Log.w("ahv-play", "shortcuts: ${it.message}") }
            }
        }
    }

    private suspend fun shortcut(m: Memory, rank: Int): ShortcutInfo {
        val title = Names.display(m.name)
        val v = player.library.video(m.key)
        val b = v?.let { player.thumbs.load(it) }
        return ShortcutInfo.Builder(app, "film:" + m.key.hashCode())
            .setShortLabel(title.take(100)).setLongLabel(title.take(100)).setRank(rank)
            .setIcon(if (b != null) Icon.createWithAdaptiveBitmap(square(b)) else Icon.createWithResource(app, R.mipmap.ic_launcher))
            .setIntent(Intent(app, MainActivity::class.java).setAction(GO_ON).putExtra(KEY, m.key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            .build()
    }

    /** The middle of the picture on an adaptive icon's plate (its outer sixth on each side may be cut off). */
    private fun square(b: Bitmap): Bitmap {
        val soft = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        val side = 324
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val s = minOf(soft.width, soft.height)
        val x = (soft.width - s) / 2
        val y = (soft.height - s) / 2
        c.drawBitmap(soft, Rect(x, y, x + s, y + s), Rect(0, 0, side, side), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    companion object {
        const val GO_ON = "com.audiophileheaven.video.GO_ON"
        const val KEY = "key"
        private const val HOW_MANY = 3
    }
}
