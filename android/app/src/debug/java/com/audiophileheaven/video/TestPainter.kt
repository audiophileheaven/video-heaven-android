// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import android.opengl.GLES30.*
import com.audiophileheaven.video.core.Painter
import java.util.Timer
import kotlin.concurrent.timer

/**
 * Emulator tests only (`start --ez paint true`): a painter as mpv will be one, 25 pictures a second. A red corner at the upper
 * left, green upper right, blue lower left, white lower right, a one-pixel frame all around, a bar that travels to the right.
 */
class TestPainter : Painter {
    override var onFrame: (() -> Unit)? = null
    private var clock: Timer? = null
    private var n = 0

    override fun open(floats: Boolean, computes: Boolean): Boolean {
        clock = timer("test-painter", daemon = true, period = 40) { onFrame?.invoke() }
        return true
    }

    override fun fresh() = true

    override fun paint(fbo: Int, w: Int, h: Int, tenBits: Boolean) {
        n++
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glEnable(GL_SCISSOR_TEST)
        fun box(x: Int, y: Int, bw: Int, bh: Int, r: Float, g: Float, b: Float) {
            glScissor(x, y, bw, bh)
            glClearColor(r, g, b, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
        }
        box(0, 0, w, h, 1f, 1f, 1f)
        box(1, 1, w - 2, h - 2, 0.15f, 0.2f, 0.3f)
        val s = h / 5
        box(1, 1, s, s, 0.8f, 0.1f, 0.1f)
        box(w - 1 - s, 1, s, s, 0.1f, 0.7f, 0.2f)
        box(1, h - 1 - s, s, s, 0.1f, 0.2f, 0.9f)
        box(w - 1 - s, h - 1 - s, s, s, 0.9f, 0.9f, 0.9f)
        box(n * 8 % w, h / 2, w / 40, h / 6, 0.9f, 0.7f, 0.3f)
        // (left behind on purpose, as another drawer might: the compositor must set its own things again)
        glEnable(GL_BLEND)
    }

    override fun shown() = Unit

    override fun close() {
        clock?.cancel()
    }
}
