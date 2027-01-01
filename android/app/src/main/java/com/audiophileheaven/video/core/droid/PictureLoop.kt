// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.droid

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.VideoInfo
import com.audiophileheaven.video.lib.Names

/**
 * The picture's thread: reads, decodes and shows each frame at its time. It owns its extractor and decoder; others only leave
 * wishes under [lock] and wake it.
 */
class PictureLoop(private val host: Host, private val index: Int, private val format: MediaFormat, startUs: Long, ticket: Int) : Thread("ahv-picture") {
    interface Host {
        val clock: Clock
        fun extractor(): MediaExtractor
        /** Where to draw; null while the picture rests. */
        fun output(): Surface?
        /** The place a seek goes to is known; the first frame follows. */
        fun landed(us: Long, ticket: Int)
        fun pictureReady(ticket: Int)
        fun ended(isPicture: Boolean)
        fun videoInfo(info: VideoInfo)
        fun frames(shown: Long, dropped: Long)
        fun pictureFailed(words: Said)
    }

    private class Go(val us: Long, val how: SeekTo, val ticket: Int, val quiet: Boolean = false, val fromUs: Long = -1)

    private val lock = Object()
    // (taken up again: at the keyframe before the place kept, so it is there at once, a moment early)
    private var wish: Go? = Go(startUs, SeekTo.BACK, ticket)
    private var closed = false
    private var newOutput = false

    // the thread's own
    private lateinit var x: MediaExtractor
    private var codec: MediaCodec? = null
    private var on: Surface? = null
    private var choices = listOf<Decoders.Choice>()
    private var choice = 0
    private var note: Said? = null
    private var inputDone = false
    private var outputDone = false
    private var toldEnd = false
    /** Frames before this are decoded and not shown. */
    private var from = 0L
    private var needFirst: Go? = null
    private var shift = 0L
    private var held = -1
    private var heldUs = 0L
    private var shown = 0L
    private var dropped = 0L
    private var lastShownNs = 0L
    private var lastOutNs = 0L
    private var toldFrames = 0L
    private var fed = 0
    private var skipped = 0
    /** This decoder has given at least one frame. */
    private var everShown = false
    private var frameUs = 41_666L
    private val times = ArrayList<Long>()
    private var fps = 0f
    private var outFormat: MediaFormat? = null
    private val info = MediaCodec.BufferInfo()

    fun seek(us: Long, how: SeekTo, ticket: Int, fromUs: Long) = tell { wish = Go(us, how, ticket, fromUs = fromUs) }
    fun outputChanged() = tell { newOutput = true }
    fun wake() = tell { }
    fun close() {
        tell { closed = true }
        if (currentThread() !== this) join(1500)
    }

    private inline fun tell(what: () -> Unit) = synchronized(lock) {
        what()
        lock.notifyAll()
    }

    private val called get() = synchronized(lock) { closed || wish != null || newOutput }

    private fun rest(ms: Long) = synchronized(lock) { if (!(closed || wish != null || newOutput)) lock.wait(ms) }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        try {
            x = host.extractor()
            x.selectTrack(index)
        } catch (e: Exception) {
            host.pictureFailed(Said(R.string.error_picture_unread))
            return
        }
        choices = Decoders.list(format)
        if (choices.isEmpty()) {
            Log.w(TAG, "no decoder for ${format.getString(MediaFormat.KEY_MIME)}")
            host.pictureFailed(Said(R.string.error_picture_decoder, words(format)))
            x.release()
            return
        }
        try {
            while (true) {
                synchronized(lock) {
                    if (closed) return
                    if (newOutput) {
                        newOutput = false
                        null
                    } else null
                }
                val out = host.output()
                if (out == null || !out.isValid) {
                    restWithoutPicture()
                    continue
                }
                if (out !== on || codec == null) {
                    if (!openOn(out)) return
                }
                try {
                    turn()
                } catch (e: Exception) {
                    if (synchronized(lock) { closed }) return
                    if (host.output() !== on) continue
                    if (again(e)) continue
                    if (!next(e)) return
                }
            }
        } finally {
            closeCodec()
            x.release()
        }
    }

    /** The app is in the background: the decoder is given back, seeks land at once so the sound can go on. */
    private fun restWithoutPicture() {
        closeCodec()
        val w = synchronized(lock) { wish.also { wish = null } }
        // (a seek whose first frame was still on its way: nobody waits for that frame any more)
        val f = needFirst
        needFirst = null
        if (w != null && !w.quiet) {
            host.landed(w.us, w.ticket)
            host.pictureReady(w.ticket)
        } else if (f != null && !f.quiet) host.pictureReady(f.ticket)
        val dur = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else Long.MAX_VALUE
        if (host.clock.now() < dur - 50_000) toldEnd = false
        else if (!toldEnd) {
            toldEnd = true
            host.ended(true)
        }
        rest(500)
    }

    private fun openOn(out: Surface): Boolean {
        val c = codec
        if (c != null) {
            // the same decoder draws somewhere else (a new screen surface)
            val moved = runCatching { c.setOutputSurface(out) }.isSuccess
            if (moved) {
                on = out
                return true
            }
            closeCodec()
        }
        while (choice < choices.size) {
            val d = choices[choice]
            try {
                if (Decoders.breakPrefix.isNotEmpty() && d.name.startsWith(Decoders.breakPrefix)) error("told to break")
                val f = MediaFormat(format)
                f.setString(MediaFormat.KEY_MIME, d.mime)
                if (d.mime != format.getString(MediaFormat.KEY_MIME)) {
                    f.removeKey(MediaFormat.KEY_PROFILE)
                    f.removeKey(MediaFormat.KEY_LEVEL)
                }
                f.setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= 31 && d.mime == "video/dolby-vision") f.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                val n = MediaCodec.createByCodecName(d.name)
                try {
                    n.configure(f, out, null, 0)
                    n.start()
                } catch (e: Exception) {
                    n.release()
                    throw e
                }
                codec = n
                on = out
                outFormat = null
                everShown = false
                fed = 0
                lastOutNs = System.nanoTime()
                Log.i(TAG, "picture: ${d.name}${if (d.hardware) " (hardware)" else " (software)"}")
                host.videoInfo(describe(format, null, d, fps, note))
                // no seek waits: catch up with the sound (a seek whose first frame never came is asked for again)
                synchronized(lock) { if (wish == null) wish = unanswered() ?: Go(host.clock.now(), SeekTo.BACK, -1, quiet = true) }
                needFirst = null
                inputDone = false
                outputDone = false
                return true
            } catch (e: Exception) {
                if (!next(e)) return false
            }
        }
        return false
    }

    private fun unanswered() = needFirst?.takeIf { !it.quiet }?.let { Go(it.us, SeekTo.EXACT, it.ticket) }

    private var reopened = 0

    /** Android took the decoder back for another app, or asks to try again: the same one once more, not the next in the list. */
    private fun again(e: Exception): Boolean {
        val c = e as? MediaCodec.CodecException ?: return false
        if (c.errorCode != MediaCodec.CodecException.ERROR_RECLAIMED && !c.isTransient && !c.isRecoverable) return false
        if (++reopened > 5) return false
        Log.i(TAG, "decoder taken away or tired: opened again (${c.diagnosticInfo})")
        closeCodec()
        rest(200)
        return true
    }

    /** The decoder failed: the next one takes over where the film is. False when there is none left. */
    private fun next(e: Exception): Boolean {
        val bad = choices[choice]
        Log.w(TAG, "decoder ${bad.name} failed: ${e.message}")
        if (!everShown) Decoders.failed(bad.name)
        closeCodec()
        choice++
        if (choice >= choices.size) {
            host.pictureFailed(Said(R.string.error_picture_decoders, words(format)))
            return false
        }
        note = Said(if (bad.hardware && !choices[choice].hardware) R.string.note_hardware_failed else R.string.note_decoder_failed)
        synchronized(lock) {
            if (wish == null) wish = unanswered() ?: Go(host.clock.now(), SeekTo.BACK, -1, quiet = true)
        }
        needFirst = null
        return true
    }

    private fun closeCodec() {
        held = -1
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
        on = null
    }

    /** One round: a seek if asked, some reading, at most one frame. */
    private fun turn() {
        val c = codec ?: return
        synchronized(lock) { wish.also { wish = null } }?.let { place(c, it) }
        if (codec !== c) return
        feed(c)
        if (outputDone) {
            if (!toldEnd) {
                needFirst?.let {
                    // a seek past the last frame: the last one there is
                    if (held >= 0) show(c, held, 0) else host.pictureReady(it.ticket)
                    held = -1
                    ready()
                }
                // the last frame stays for its own time
                val due = host.clock.due(from.coerceAtLeast(heldUs) + frameUs)
                if (due == null || System.nanoTime() < due) {
                    rest(20)
                    return
                }
                toldEnd = true
                host.ended(true)
            }
            rest(200)
            return
        }
        // (paused, with its frame on screen: nothing more to decode)
        if (needFirst == null && !host.clock.isRunning) {
            rest(100)
            return
        }
        when (val i = c.dequeueOutputBuffer(info, 8_000)) {
            MediaCodec.INFO_TRY_AGAIN_LATER -> if (fed > 0 && System.nanoTime() - lastOutNs > (if (everShown) STALL_NS else STALL_NS / 2) && choice + 1 < choices.size && !inputDone) error("no picture from it")
            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                outFormat = c.outputFormat
                host.videoInfo(describe(format, outFormat, choices[choice], fps, note))
            }
            else -> if (i >= 0) {
                lastOutNs = System.nanoTime()
                if (!everShown) Decoders.worked(choices[choice].name)
                everShown = true
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val us = info.presentationTimeUs - shift
                if (info.size > 0 || !end) frame(c, i, us) else c.releaseOutputBuffer(i, false)
                if (end) outputDone = true
            }
        }
    }

    private fun place(old: MediaCodec, w: Go) {
        held = -1
        if (fed > 0) {
            // (a flush before the first picture would also throw away the file's codec header, and a hardware decoder then
            // waits for it for good: found on the emulator, 22 Dec. A fresh start instead.)
            if (everShown || outFormat != null) old.flush()
            else {
                val out = on ?: return
                closeCodec()
                synchronized(lock) { if (wish == null) wish = w }
                openOn(out)
                return
            }
        }
        lastOutNs = System.nanoTime()
        fed = 0
        inputDone = false
        outputDone = false
        toldEnd = false
        var exact = w.how == SeekTo.EXACT
        when (w.how) {
            SeekTo.EXACT -> x.seekTo(w.us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            SeekTo.NEAREST -> x.seekTo(w.us, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            // a step: the keyframe nearest to where it goes, as long as it really goes that way; else the next one there
            SeekTo.BACK, SeekTo.FORWARD -> {
                val ahead = w.how == SeekTo.FORWARD
                val need = if (w.fromUs < 0) 0 else kotlin.math.abs(w.us - w.fromUs) * 2 / 5
                fun good() = x.sampleTime >= 0 && (w.fromUs < 0 || if (ahead) x.sampleTime >= w.fromUs + need else x.sampleTime <= w.fromUs - need)
                if (w.fromUs >= 0) x.seekTo(w.us, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                if (w.fromUs < 0 || !good()) x.seekTo(w.us, if (ahead) MediaExtractor.SEEK_TO_NEXT_SYNC else MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                if (ahead && !good()) {
                    exact = true
                    x.seekTo(w.us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }
            }
        }
        val at = x.sampleTime
        // (a file cut without new encoding begins before its own zero: those frames are decoded, never shown. Decoders take no
        // negative times, so all times travel through them moved up)
        shift = maxOf(0L, -at)
        val land = if (exact || at < 0) w.us else at
        from = if (w.quiet) (if (at >= 0) at else w.us) else land
        needFirst = w
        if (!w.quiet) host.landed(land, w.ticket)
    }

    private fun feed(c: MediaCodec) {
        while (!inputDone) {
            val i = c.dequeueInputBuffer(0)
            if (i < 0) return
            val b = c.getInputBuffer(i) ?: return
            val n = try {
                x.readSampleData(b, 0)
            } catch (e: IllegalArgumentException) {
                // damaged, or larger than the decoder's own room: this frame is left out, the film goes on
                if (skipped++ == 0) Log.w(TAG, "a frame of ${x.sampleSize} bytes left out: ${e.message}")
                0
            }
            if (n < 0) {
                c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
                // (an end alone must be flushed away before the next seek too)
                fed++
            } else {
                c.queueInputBuffer(i, 0, n, (x.sampleTime + shift).coerceAtLeast(0), 0)
                fed++
                x.advance()
            }
        }
    }

    private fun frame(c: MediaCodec, i: Int, us: Long) {
        measure(us)
        val first = needFirst
        if (first != null) {
            // before the place asked for: decoded only, the newest one kept in case the film ends first
            val target = if (first.quiet) host.clock.now() - frameUs else from - frameUs / 2
            if (us < target) {
                if (held >= 0) c.releaseOutputBuffer(held, false)
                held = i
                heldUs = us
                return
            }
            if (held >= 0) c.releaseOutputBuffer(held, false)
            held = -1
            heldUs = us
            show(c, i, 0)
            ready()
            return
        }
        heldUs = us
        while (true) {
            if (called) {
                c.releaseOutputBuffer(i, false)
                return
            }
            val due = host.clock.due(us)
            if (due == null) {
                // paused with the next frame in hand: it waits
                rest(100)
                continue
            }
            val now = System.nanoTime()
            val left = due - now
            if (left > LEAD_NS) {
                feed(c)
                rest(((left - LEAD_NS) / 1_000_000).coerceIn(1, 20))
                continue
            }
            // too late to matter: let it go, but never leave the picture standing
            if (left < -LATE_NS && now - lastShownNs < 200_000_000) {
                c.releaseOutputBuffer(i, false)
                dropped++
            } else {
                show(c, i, due)
            }
            tellFrames()
            return
        }
    }

    private fun show(c: MediaCodec, i: Int, due: Long) {
        c.releaseOutputBuffer(i, if (due > 0) due else System.nanoTime())
        lastShownNs = System.nanoTime()
        shown++
    }

    private fun ready() {
        val f = needFirst ?: return
        needFirst = null
        if (!f.quiet) host.pictureReady(f.ticket)
    }

    /** The real frame rate, from the frames' own times. */
    private fun measure(us: Long) {
        if (times.size >= 25) return
        times.add(us)
        if (times.size < 25) return
        val gaps = times.sorted().zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
        if (gaps.isEmpty()) return
        val mid = gaps[gaps.size / 2]
        frameUs = mid
        // (whole milliseconds in Matroska: the average over the run is finer than one gap)
        val even = gaps.filter { it in mid * 3 / 4..mid * 5 / 4 }
        fps = nice(1e6f * even.size / even.sum())
        host.videoInfo(describe(format, outFormat, choices[choice], fps, note))
    }

    private fun nice(f: Float): Float = listOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 48f, 50f, 59.94f, 60f, 119.88f, 120f)
        .minBy { kotlin.math.abs(it - f) }.takeIf { kotlin.math.abs(it - f) / f < 0.0035f } ?: f

    private fun tellFrames() {
        val now = System.nanoTime()
        if (now - toldFrames < 1_000_000_000) return
        toldFrames = now
        host.frames(shown, dropped)
    }

    companion object {
        private const val TAG = "ahv-core"
        private const val LEAD_NS = 11_000_000L
        private const val LATE_NS = 45_000_000L
        private const val STALL_NS = 4_000_000_000L

        /** "HEVC 10-bit HDR", "MPEG-2". */
        fun words(f: MediaFormat): String {
            val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
            val v = describe(f, null, null, 0f, null)
            val p = f.int(MediaFormat.KEY_PROFILE, 0)
            val deep = v.hdr != Hdr.NONE || mime == "video/hevc" && p and 0x3002 != 0 || mime == "video/avc" && p and 0x10 != 0 || mime == "video/av01" && p and 0x3002 != 0
            return v.codec + (if (deep) " 10-bit" else "") + if (v.hdr != Hdr.NONE) " HDR" else ""
        }

        fun describe(f: MediaFormat, out: MediaFormat?, d: Decoders.Choice?, fps: Float, note: Said?): VideoInfo {
            val w = f.int(MediaFormat.KEY_WIDTH, 0)
            val h = f.int(MediaFormat.KEY_HEIGHT, 0)
            var a = if (w > 0 && h > 0) w.toFloat() / h else 16f / 9f
            val sw = f.int(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH, 0)
            val sh = f.int(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT, 0)
            if (sw > 0 && sh > 0) a *= sw.toFloat() / sh
            if (f.int(MediaFormat.KEY_ROTATION, 0) % 180 != 0) a = 1 / a
            val transfer = (out?.takeIf { it.containsKey(MediaFormat.KEY_COLOR_TRANSFER) } ?: f).int(MediaFormat.KEY_COLOR_TRANSFER, 0)
            val hdr = when (transfer) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> Hdr.PQ
                MediaFormat.COLOR_TRANSFER_HLG -> Hdr.HLG
                else -> Hdr.NONE
            }
            val combed = f.containsKey("csd-0") && Fields.of(f.getString(MediaFormat.KEY_MIME).orEmpty(), f.getByteBuffer("csd-0")!!.duplicate().let { b -> b.rewind(); ByteArray(b.remaining()).also(b::get) })
            val alone = f.getString(MediaFormat.KEY_MIME) == "video/dolby-vision" && f.int(MediaFormat.KEY_PROFILE, 0) == android.media.MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn
            return VideoInfo(
                Names.codec(f.getString(MediaFormat.KEY_MIME).orEmpty()), w, h, a, if (fps > 0) fps else f.int(MediaFormat.KEY_FRAME_RATE, 0).toFloat(),
                hdr, d?.name.orEmpty(), d?.hardware ?: false, note ?: Fields.SOFTENED.takeIf { combed }, combed,
                dolby = if (alone) 5 else 0,
                // (a phone's own Dolby Vision decoder is asked for ordinary colours; any other decoder does not know Dolby's numbers)
                wrongColours = alone && d != null && d.mime != "video/dolby-vision",
            )
        }
    }
}
