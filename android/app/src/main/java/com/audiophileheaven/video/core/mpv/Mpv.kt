// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.mpv

/** libmpv, call by call: `native/jni/ahv_mpv.c`. Text travels as UTF-8 bytes. Who may call what stands at the top of that file. */
class Mpv {
    /** What [next] found; one object is used again and again. */
    class Event {
        @JvmField var id = 0
        @JvmField var request = 0L
        @JvmField var error = 0
        @JvmField var name: ByteArray? = null
        @JvmField var text: ByteArray? = null
        @JvmField var number = 0.0
        /** [text] or [number] holds something (a property may have no value). */
        @JvmField var has = false
        /** Why a file ended: 0 its end, 2 stopped, 4 an error. */
        @JvmField var reason = -1

        val words get() = text?.toString(Charsets.UTF_8).orEmpty()
    }

    external fun version(): Long
    external fun create(): Long
    external fun option(h: Long, name: ByteArray, value: ByteArray): Int
    external fun init(h: Long): Int
    external fun observe(h: Long, request: Long, name: ByteArray, number: Boolean): Int
    external fun logs(h: Long, level: ByteArray): Int
    external fun command(h: Long, request: Long, args: Array<ByteArray>): Int
    external fun set(h: Long, request: Long, name: ByteArray, value: ByteArray): Int
    external fun get(h: Long, name: ByteArray): ByteArray?
    external fun words(error: Int): ByteArray?
    external fun next(h: Long, seconds: Double, into: Event)
    external fun wake(h: Long)
    external fun renderOpen(h: Long): Int
    external fun frame(h: Long, ms: Int): Boolean
    external fun frameStop(h: Long)
    external fun renderUpdate(h: Long): Boolean
    external fun render(h: Long, fbo: Int, w: Int, h2: Int, format: Int): Int
    external fun renderTime(h: Long): Long
    external fun renderSecond(h: Long): Double
    external fun renderDolby(h: Long): Int
    external fun renderSkip(h: Long)
    external fun renderShown(h: Long)
    external fun renderClose(h: Long)
    external fun destroy(h: Long)

    companion object {
        /** The libraries are in this build (`native/build.sh`) and this phone can load them. */
        val there: Boolean by lazy { runCatching { System.loadLibrary("ahv") }.onFailure { why = it.message.orEmpty() }.isSuccess }

        /** Why they could not be loaded. */
        @Volatile var why = ""
            private set

        const val SHUTDOWN = 1
        const val LOG = 2
        const val COMMAND_REPLY = 5
        const val START_FILE = 6
        const val END_FILE = 7
        const val FILE_LOADED = 8
        const val SEEK = 20
        const val PLAYBACK_RESTART = 21
        const val PROPERTY = 22
        const val ENDED_BY_ERROR = 4
    }
}
