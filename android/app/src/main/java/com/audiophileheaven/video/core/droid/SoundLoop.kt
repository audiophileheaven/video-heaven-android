// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.droid

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Process
import android.util.Log
import com.audiophileheaven.video.BuildConfig
import com.audiophileheaven.video.core.AudioInfo
import com.audiophileheaven.video.lib.Names
import java.nio.ByteBuffer

/**
 * The sound's thread: reads, decodes and hands the samples to Android, and tells the clock where the ear is. Starting and
 * stopping fade over about 20 ms, so nothing clicks.
 */
class SoundLoop(private val host: Host, val track: Int, private val format: MediaFormat, startUs: Long, ticket: Int, wait: Boolean) : Thread("ahv-sound") {
    interface Host {
        val clock: Clock
        val gain: Float
        val speed: Float
        /** How much later (+) the sound is wanted against the picture. */
        val soundDelayUs: Long
        fun extractor(): MediaExtractor
        fun soundReady(ticket: Int)
        fun ended(isPicture: Boolean)
        fun audioInfo(info: AudioInfo)
        fun soundFailed(words: Said)
    }

    private class Go(val us: Long, val ticket: Int)

    private val lock = Object()
    private var wish: Go? = if (wait) null else Go(startUs, ticket)
    /** Nothing plays until the picture says where it landed. */
    private var halted = wait
    private var wantRun = false
    private var closed = false

    // the thread's own
    private var codec: MediaCodec? = null
    private var out: AudioTrack? = null
    private val plain = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW
    private var rate = 0
    private var channels = 0
    private var encoding = AudioFormat.ENCODING_PCM_16BIT
    private var frameBytes = 4
    private var fed = false
    /** This decoder has put something out. */
    private var gave = false
    private var pending: ByteBuffer? = null
    private var pendingIndex = -1
    private var silence = 0L
    private var shift = 0L
    private var baseUs = Long.MIN_VALUE
    private var written = 0L
    private var skipTo = 0L
    private var ready: Go? = null
    private var inputDone = false
    private var outputDone = false
    private var drained = false
    private var toldEnd = false
    private var playing = false
    private var startedNs = 0L
    private var speedSet = 1f
    private var level = 0f
    private var levelSet = -1f
    /** Android closed the output under us. */
    private var lost = false
    private var reopened = 0
    private var heardAt = 0L
    private var synced = false
    private val stamp = AudioTimestamp()
    private val info = MediaCodec.BufferInfo()
    private val nothing = ByteBuffer.allocateDirect(16 * 1024)

    fun halt() = tell { halted = true }
    fun seek(us: Long, ticket: Int) = tell { wish = Go(us, ticket); halted = false }
    /** Named so because Thread has its own `run`. */
    fun play(on: Boolean) = tell { wantRun = on }
    fun gainChanged() = tell { }
    fun close() {
        tell { closed = true }
        if (currentThread() !== this) join(1500)
    }

    private inline fun tell(what: () -> Unit) = synchronized(lock) {
        what()
        lock.notifyAll()
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var x: MediaExtractor? = null
        try {
            x = host.extractor()
            x.selectTrack(track)
            loop(x)
        } catch (e: Exception) {
            if (!synchronized(lock) { closed }) {
                Log.w(TAG, "sound failed", e)
                host.soundFailed(Said(R.string.error_sound_play, Names.codec(format.getString(MediaFormat.KEY_MIME).orEmpty())))
            }
        } finally {
            fade(0f)
            runCatching { out?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { x?.release() }
        }
    }

    private fun open(): MediaCodec {
        var last: Exception? = null
        for (d in Decoders.list(format)) {
            try {
                val c = MediaCodec.createByCodecName(d.name)
                try {
                    val f = MediaFormat(format)
                    f.setString(MediaFormat.KEY_MIME, d.mime)
                    // the decoder's full precision where it offers it. Never for plain samples: Android's "decoder" for those
                    // only copies them, and would call whole numbers floats (full-scale noise)
                    if (!plain) f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                    c.configure(f, null, null, 0)
                    c.start()
                    gave = false
                    Log.i(TAG, "sound: ${d.name}" + if (plain) " for $format" else "")
                    return c
                } catch (e: Exception) {
                    c.release()
                    throw e
                }
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("no decoder")
    }

    private fun loop(x: MediaExtractor) {
        codec = open()
        while (true) {
            var go: Go?
            var stay: Boolean
            var run: Boolean
            synchronized(lock) {
                if (closed) return
                go = wish
                wish = null
                stay = halted && go == null
                run = wantRun
            }
            go?.let { place(x, it) }
            val c = codec!!
            if (stay) {
                hush()
                synchronized(lock) { if (!closed && wish == null && halted) lock.wait(500) }
                continue
            }
            var moved = feed(c, x)
            moved = drain(c) || moved
            moved = write() || moved
            if (lost) {
                // the output went away (a cable pulled, Android's sound restarted): a new one, from where the film is
                lost = false
                check(++reopened <= 5) { "the output keeps going away" }
                playing = false
                runCatching { out?.release() }
                out = null
                place(x, Go(host.clock.now() - host.soundDelayUs, -1))
                continue
            }
            checkReady()
            if (!toldEnd) {
                if (run && ready == null) {
                    sing()
                    follow()
                } else hush()
            }
            if (level != host.gain && playing) fade(host.gain)
            finish()
            if (!moved) synchronized(lock) { if (!closed && wish == null) lock.wait(if (playing) 20 else 60) }
        }
    }

    private fun place(x: MediaExtractor, g: Go) {
        hush()
        pending = null
        pendingIndex = -1
        // (a flush before anything came out would lose the codec's header: then a fresh start)
        if (fed) if (gave) codec!!.flush() else {
            codec!!.release()
            codec = open()
        }
        fed = false
        x.seekTo(g.us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        shift = maxOf(0L, -x.sampleTime.let { if (it == -1L) 0L else it })
        out?.flush()
        written = 0
        silence = 0
        baseUs = Long.MIN_VALUE
        skipTo = g.us
        inputDone = false
        outputDone = false
        drained = false
        toldEnd = false
        synced = false
        ready = g
    }

    private fun feed(c: MediaCodec, x: MediaExtractor): Boolean {
        var any = false
        while (!inputDone) {
            val i = c.dequeueInputBuffer(0)
            if (i < 0) break
            val n = try {
                x.readSampleData(c.getInputBuffer(i)!!, 0)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "a piece of the sound left out: ${e.message}")
                0
            }
            if (n < 0) {
                c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
            } else {
                c.queueInputBuffer(i, 0, n, (x.sampleTime + shift).coerceAtLeast(0), 0)
                x.advance()
            }
            fed = true
            any = true
        }
        return any
    }

    private fun drain(c: MediaCodec): Boolean {
        if (pending != null || silence > 0 || outputDone) return false
        val i = c.dequeueOutputBuffer(info, 0)
        if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            gave = true
            shape(c.outputFormat, c.name)
            return true
        }
        if (i < 0) return false
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
        if (info.size <= 0) {
            c.releaseOutputBuffer(i, false)
            return true
        }
        if (out == null) shape(c.outputFormat, c.name)
        var b = c.getOutputBuffer(i)!!
        b.position(info.offset).limit(info.offset + info.size)
        val own = deep > 0
        if (own) {
            b = floats(b)
            c.releaseOutputBuffer(i, false)
        }
        fun drop() = if (own) Unit else c.releaseOutputBuffer(i, false)
        var us = info.presentationTimeUs - shift
        val frames = b.remaining() / frameBytes
        // before the place asked for: cut to the sample
        if (us < skipTo) {
            val cut = ((skipTo - us) * rate / 1_000_000).coerceAtMost(frames.toLong())
            b.position(b.position() + (cut * frameBytes).toInt())
            us += cut * 1_000_000 / rate
        }
        if (!b.hasRemaining()) {
            drop()
            return true
        }
        if (baseUs == Long.MIN_VALUE) baseUs = skipTo
        // a hole in the file's sound stays a hole; an overlap is cut
        val expected = baseUs + written * 1_000_000 / rate
        val gap = us - expected
        if (gap > 60_000) silence = (gap.coerceAtMost(600_000_000) * rate / 1_000_000)
        else if (gap < -60_000) {
            val cut = (-gap * rate / 1_000_000).coerceAtMost((b.remaining() / frameBytes).toLong())
            b.position(b.position() + (cut * frameBytes).toInt())
        }
        if (!b.hasRemaining()) {
            drop()
            silence = 0
            return true
        }
        if (BuildConfig.DEBUG && !measured) measure(b)
        pending = b
        pendingIndex = if (own) -1 else i
        return true
    }

    private var measured = false

    /** Emulator tests only: how loud the first sound is and in what form, since no test plays any. */
    private fun measure(b: ByteBuffer) {
        measured = true
        val v = b.duplicate().order(java.nio.ByteOrder.nativeOrder())
        var peak = 0f
        while (v.remaining() >= 4) peak = maxOf(peak, kotlin.math.abs(
            when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> v.float
                AudioFormat.ENCODING_PCM_8BIT -> ((v.get().toInt() and 0xFF) - 128) / 128f
                else -> v.short / 32768f
            }))
        Log.i(TAG, "sound: peak %.4f, encoding %d".format(peak, encoding))
    }

    /**
     * Plain samples: how the file wrote them, by the track itself. The "decoder" passes them on untouched and may name them
     * wrongly (24-bit in Matroska came as "16-bit", which is loud noise: found 22 Dec).
     */
    private fun written(otherwise: Int): Int = when {
        format.containsKey(MediaFormat.KEY_PCM_ENCODING) -> format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else -> when (format.int("bits-per-sample", 0)) {
            8 -> AudioFormat.ENCODING_PCM_8BIT
            16 -> AudioFormat.ENCODING_PCM_16BIT
            24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            32 -> AudioFormat.ENCODING_PCM_32BIT
            else -> otherwise
        }
    }

    /** Bytes of one whole-number sample that is turned into a float on the way: Android takes 24 and 32-bit ones only from version 12 on. */
    private var deep = 0
    private val backwards = plain && format.int("pcm-big-endian", 0) == 1

    private fun floats(b: ByteBuffer): ByteBuffer {
        val n = b.remaining() / deep
        val o = ByteBuffer.allocateDirect(n * 4).order(java.nio.ByteOrder.nativeOrder())
        repeat(n) {
            var v = 0
            // (gathered from the highest byte down, into the top of the number)
            val at = b.position()
            for (k in 0 until deep) v = v or ((b.get(at + if (backwards) k else deep - 1 - k).toInt() and 0xFF) shl (24 - 8 * k))
            b.position(at + deep)
            o.putFloat(v / 2147483648f)
        }
        o.flip()
        return o
    }

    /** The samples' own shape is known: open Android's output for it. */
    private fun shape(f: MediaFormat, decoder: String) {
        val r = f.int(MediaFormat.KEY_SAMPLE_RATE, 48000)
        val n = f.int(MediaFormat.KEY_CHANNEL_COUNT, 2)
        var e = f.int(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT).let { if (plain) written(it) else it }
        deep = when (e) { AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3; AudioFormat.ENCODING_PCM_32BIT -> 4; else -> 0 }
        if (deep > 0) e = AudioFormat.ENCODING_PCM_FLOAT
        if (out != null && r == rate && n == channels && e == encoding) return
        val before = out
        rate = r
        channels = n
        encoding = e
        val bytes = when (e) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        frameBytes = bytes * n
        val mask = when (n) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
            else -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        }
        val least = AudioTrack.getMinBufferSize(r, mask, e).coerceAtLeast(0)
        val size = maxOf(least * 2, r * 4 / 10 * frameBytes)
        val t = AudioTrack.Builder()
            .setAudioAttributes(ATTRIBUTES)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(r).setChannelMask(mask).setEncoding(e).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(size / frameBytes * frameBytes)
            .build()
        check(t.state == AudioTrack.STATE_INITIALIZED) { "Android opened no output for $r Hz, $n channels" }
        if (Build.VERSION.SDK_INT >= 31) runCatching { t.setStartThresholdInFrames(r / 50) }
        // (a file that changes its sound midway: the new output goes on from there)
        if (before != null && baseUs != Long.MIN_VALUE) {
            baseUs = (info.presentationTimeUs - shift).takeIf { info.presentationTimeUs > 0 } ?: (baseUs + written * 1_000_000 / rate)
            written = 0
        }
        before?.release()
        out = t
        playing = false
        levelSet = -1f
        speedSet = 1f
        host.audioInfo(AudioInfo(Names.codec(format.getString(MediaFormat.KEY_MIME).orEmpty()), r, n, decoder, if (deep > 0) "${deep * 8}-bit" else if (e == AudioFormat.ENCODING_PCM_FLOAT) "float" else "${bytes * 8}-bit"))
    }

    private fun write(): Boolean {
        val t = out ?: return false
        if (silence > 0) {
            nothing.clear()
            nothing.limit(minOf(nothing.capacity().toLong() / frameBytes, silence).toInt() * frameBytes)
            val n = t.write(nothing, nothing.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            if (n == AudioTrack.ERROR_DEAD_OBJECT) return false.also { lost = true }
            check(n >= 0) { "output error $n" }
            silence -= n / frameBytes
            written += n / frameBytes
            return n > 0
        }
        val b = pending ?: return false
        val n = t.write(b, b.remaining(), AudioTrack.WRITE_NON_BLOCKING)
        if (n == AudioTrack.ERROR_DEAD_OBJECT) return false.also { lost = true }
        check(n >= 0) { "output error $n" }
        written += n / frameBytes
        if (!b.hasRemaining()) {
            if (pendingIndex >= 0) codec?.releaseOutputBuffer(pendingIndex, false)
            pending = null
            pendingIndex = -1
        }
        return n > 0
    }

    private fun checkReady() {
        val g = ready ?: return
        val t = out
        val full = t != null && written >= minOf(t.bufferSizeInFrames * 3L / 4, rate / 6L)
        if (full || (outputDone && pending == null)) {
            ready = null
            host.soundReady(g.ticket)
        }
    }

    private fun sing() {
        val t = out ?: return
        host.clock.setRate(host.speed)
        if (host.speed != speedSet) {
            runCatching { t.playbackParams = PlaybackParams().setSpeed(host.speed).setPitch(1f).setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_DEFAULT) }
                .onFailure { Log.w(TAG, "speed ${host.speed}: ${it.message}") }
            speedSet = host.speed
        }
        if (playing) return
        if (drained) {
            // (paused in the sound's last moment: a stopped output does not go on, so this was its end)
            toldEnd = true
            host.ended(false)
            return
        }
        setLevel(0f)
        t.play()
        playing = true
        synced = false
        startedNs = System.nanoTime()
        fade(host.gain)
    }

    private fun hush() {
        val t = out
        if (playing && t != null) {
            fade(0f)
            t.pause()
        }
        if (playing) host.clock.pause()
        playing = false
    }

    /** Where the ear is, told to the clock. */
    private fun follow() {
        val t = out ?: return
        val now = System.nanoTime()
        if (synced && now - heardAt < 100_000_000) return
        if (baseUs == Long.MIN_VALUE) return
        if (t.getTimestamp(stamp) && stamp.nanoTime > startedNs && stamp.framePosition > 0) {
            heardAt = now
            synced = true
            host.clock.sync(baseUs + stamp.framePosition * 1_000_000 / rate + host.soundDelayUs, stamp.nanoTime)
        } else if (!synced && now - startedNs > 250_000_000) {
            // no time stamps on this output: by what it has taken in, less a usual buffer
            val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (head > 0) {
                heardAt = now
                synced = now - startedNs > 1_500_000_000
                host.clock.sync(baseUs + (head * 1_000_000 / rate - 40_000).coerceAtLeast(0) + host.soundDelayUs, now)
            }
        } else if (synced) heardAt = now
    }

    /** The last sample is out: say so once. */
    private fun finish() {
        if (!outputDone || pending != null || silence > 0 || toldEnd || ready != null) return
        val t = out
        if (t != null) {
            if (!playing) return
            if (!drained) {
                drained = true
                runCatching { t.stop() }
            }
            val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val end = if (baseUs == Long.MIN_VALUE) 0 else baseUs + written * 1_000_000 / rate + host.soundDelayUs
            if (head < written && host.clock.now() < end + 200_000) return
        }
        toldEnd = true
        playing = false
        host.ended(false)
    }

    private fun setLevel(v: Float) {
        level = v
        if (v == levelSet) return
        levelSet = v
        out?.setVolume(v)
    }

    private fun fade(to: Float) {
        if (out == null) return
        val from = level
        if (from == to) return setLevel(to)
        for (i in 1..5) {
            setLevel(from + (to - from) * i / 5f)
            sleep(4)
        }
    }

    companion object {
        private const val TAG = "ahv-core"
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    }
}
