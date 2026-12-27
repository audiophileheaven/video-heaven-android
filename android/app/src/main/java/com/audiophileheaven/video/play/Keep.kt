// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.lib.Names
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The picture on the screen kept as a file: as large as the film has it, without the controls, without loss. */
class Keep(private val app: Application, private val player: Player, private val scope: CoroutineScope) {
    private var busy = false

    fun picture() {
        val s = player.core.state.value
        val v = s.video ?: return player.say("There is no picture to save")
        val c = player.compositor.value ?: return player.say("This phone's graphics cannot hand the picture over")
        if (busy || s.phase != Phase.READY && s.phase != Phase.ENDED) return
        busy = true
        val title = player.playing.value.item?.title ?: "Video"
        val at = player.core.positionMs()
        val (w, h) = size(v.width, v.height, v.aspect)
        c.shoot(w, h) { b ->
            scope.launch {
                val ok = b != null && withContext(Dispatchers.IO) { runCatching { write(b, name(title, at)) }.onFailure { Log.w("ahv-keep", "not saved: ${it.message}") }.isSuccess }
                b?.recycle()
                busy = false
                player.say(if (ok) "Picture saved in $SHOWN" else "The picture could not be saved")
            }
        }
    }

    private fun write(b: Bitmap, name: String) {
        val r = app.contentResolver
        val u = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: error("Android gives no place for it")
        try {
            r.openOutputStream(u).use { o -> check(o != null && b.compress(Bitmap.CompressFormat.PNG, 100, o)) { "not written" } }
            r.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { r.delete(u, null, null) }
            throw e
        }
    }

    companion object {
        // (until 0.2.1 "Heaven Video": what was saved there stays there)
        private const val FOLDER = "Video Heaven"
        const val SHOWN = "Pictures, $FOLDER"

        /** As it is seen: turned, and with square pixels (the shorter way is made longer, never the longer one shorter). */
        fun size(width: Int, height: Int, aspect: Float): Pair<Int, Int> {
            val turned = aspect > 0 && (aspect < 1f) != (width < height)
            val w = if (turned) height else width
            val h = if (turned) width else height
            if (aspect <= 0.01f) return w to h
            val wide = Math.round(h * aspect)
            return if (wide >= w) wide to h else w to Math.round(w / aspect)
        }

        /** "Film 1.02.03.jpg": what no file system or gallery stumbles over. */
        fun name(title: String, ms: Long) = title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ").replace(Regex(" +"), " ").trim().take(80).trim().ifEmpty { "Video" } + " " + Names.time(ms).replace(':', '.') + ".png"
    }
}
