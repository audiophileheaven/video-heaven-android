// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Pictures of the videos: Android's own thumbnail (kept on disk by the system), else a frame read here. */
class Thumbs(private val context: Context) {
    private val kept = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6 / 1024).toInt().coerceIn(16 * 1024, 96 * 1024)) {
        override fun sizeOf(key: String, value: Bitmap) = value.width * value.height * 4 / 1024
    }
    private val none = java.util.Collections.synchronizedSet(HashSet<String>())
    private val doors = Semaphore(2)

    fun now(v: Video): Bitmap? = kept.get(id(v))
    fun hopeless(v: Video) = id(v) in none
    private fun id(v: Video) = "${v.key}@${v.modified}"

    suspend fun load(v: Video): Bitmap? {
        now(v)?.let { return it }
        if (hopeless(v)) return null
        return doors.withPermit {
            now(v) ?: withContext(Dispatchers.IO) {
                val b = runCatching { context.contentResolver.loadThumbnail(v.source.uri, Size(640, 640), null) }.getOrNull() ?: frame(v)
                val soft = b?.let { runCatching { it.copy(Bitmap.Config.HARDWARE, false) }.getOrNull() ?: it }
                if (soft != null) kept.put(id(v), soft) else none.add(id(v))
                soft
            }
        }
    }

    private fun frame(v: Video): Bitmap? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, v.source.uri)
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            r.getScaledFrameAtTime(ms * 1000 / 3, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640)
        } finally {
            r.release()
        }
    }.getOrNull()
}
