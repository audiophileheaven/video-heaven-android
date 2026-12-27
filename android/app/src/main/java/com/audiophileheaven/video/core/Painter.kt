// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core

/**
 * A core that draws its picture itself, with OpenGL (mpv). The compositor asks for it: everything here but [onFrame] runs on
 * the compositor's thread with its context in use.
 */
interface Painter {
    /**
     * False when it cannot draw with this phone's graphics. [floats]: this driver paints into pictures of floats. [computes]: it
     * runs compute shaders as large as [Clarity.DETAIL]'s.
     */
    fun open(floats: Boolean, computes: Boolean): Boolean
    /** Any thread: what it draws with now may go away at any moment; [open] gives it anew. */
    fun holdOn() = Unit
    /** After [onFrame]: is there a new picture? */
    fun fresh(): Boolean
    /**
     * About the picture [fresh] spoke of. [seenNs]: when it is to be seen, on System.nanoTime()'s clock (0: at once). [again]: only the
     * one before once more. [film] and [place] change with every other film and every jump: what was held of before is worthless.
     * [asked]: it is drawn once more because something about its look was changed. [seconds]: which moment of the film it is.
     */
    class Timing(val seenNs: Long, val again: Boolean, val film: Int, val place: Int, val asked: Boolean, val seconds: Double)
    fun timing(): Timing = Timing(0, false, 0, 0, false, 0.0)
    /** That picture is not needed. */
    fun skip() = Unit

    /** The whole picture into a frame buffer of this size, its upper edge at the texture's first row. [tenBits]: into GL_RGB10_A2. */
    fun paint(fbo: Int, w: Int, h: Int, tenBits: Boolean = false)
    /** What was painted last is on the screen. */
    fun shown()
    fun close()
    /** Called from any thread when something may have to be painted. */
    var onFrame: (() -> Unit)?
}
