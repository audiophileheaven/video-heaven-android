// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.mpv

import android.app.Application
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.droid.Decoders
import java.io.File
import java.io.FileNotFoundException

/** The mpv core as a phone needs it; null when its libraries are not in this build or do not start here. */
fun mpvCore(app: Application): MpvCore? {
    if (!Mpv.there) {
        Log.i("ahv-mpv", "not in use: ${Mpv.why}")
        return null
    }
    return runCatching {
        fonts(app)
        val shaders = shaders(app)
        MpvCore(
            // (mpv gets a file handle of its own and closes it: a content address means nothing to it)
            address = { s ->
                val fd = (app.contentResolver.openFileDescriptor(s.uri, "r") ?: throw FileNotFoundException()).detachFd()
                MpvCore.Address("fdclose://$fd") { runCatching { ParcelFileDescriptor.adoptFd(fd).close() } }
            },
            options = listOf(
                "ao" to "audiotrack,aaudio", "audio-channels" to "auto-safe",
                "gpu-context" to "auto", "opengl-es" to "yes",
                // (our own option: a film made for Dolby Vision alone is decoded without the phone's chip, whatever was chosen. The chip does not hand over the numbers that come
                // with each picture, and without them everything is green)
                "hwdec-dovi-alone" to "no",
                "sub-font" to "sans-serif", "embeddedfonts" to "yes",
                // (what the graphics driver made of a shader is kept: the second time a look begins at once)
                "gpu-shader-cache-dir" to File(app.cacheDir, "shaders").apply { mkdirs() }.path,
            ),
            decoder = {
                when (Decoders.prefer) {
                    Decoders.Prefer.SOFTWARE -> "no"
                    else -> "mediacodec,mediacodec-copy"
                }
            },
            always = { Decoders.prefer == Decoders.Prefer.HARDWARE },
            shaders = { shaders[it] },
            log = { Log.i("ahv-mpv", it) },
        )
    }.onFailure { Log.w("ahv-mpv", "mpv does not start here", it) }.getOrNull()
}

/** mpv reads shaders from files: ours lie in the app, and beside it once this version has run. */
private fun shaders(app: Application): Map<Clarity, String> = listOf(Clarity.DETAIL to "detail.glsl", Clarity.DRAWN to "drawn.glsl").mapNotNull { (look, name) ->
    runCatching {
        val b = app.assets.open("clarity/$name").use { it.readBytes() }
        val f = File(File(app.filesDir, "clarity").apply { mkdirs() }, name)
        if (!f.exists() || !f.readBytes().contentEquals(b)) f.writeBytes(b)
        look to f.path
    }.onFailure { Log.w("ahv-mpv", "no $name", it) }.getOrNull()
}.toMap()

/** libass finds the phone's fonts through fontconfig, which wants a settings file and a place for its lists. */
private fun fonts(app: Application) {
    val cache = File(app.cacheDir, "fonts").apply { mkdirs() }
    val f = File(app.filesDir, "fonts.conf")
    f.writeText(
        """<?xml version="1.0"?><!DOCTYPE fontconfig SYSTEM "fonts.dtd"><fontconfig><dir>/system/fonts</dir><dir>/product/fonts</dir><cachedir>${cache.path}</cachedir>
<alias><family>sans-serif</family><prefer><family>Roboto</family><family>Noto Sans</family><family>Noto Sans CJK JP</family></prefer></alias>
<alias><family>serif</family><prefer><family>Noto Serif</family></prefer></alias>
<alias><family>Arial</family><accept><family>Roboto</family></accept></alias></fontconfig>"""
    )
    Os.setenv("FONTCONFIG_FILE", f.path, true)
}
