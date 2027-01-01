// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.droid

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.Said
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import com.audiophileheaven.video.core.AudioInfo
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.core.Track
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.core.VideoCore
import com.audiophileheaven.video.core.VideoInfo
import com.audiophileheaven.video.core.comb.Plan
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.subs.Cue
import com.audiophileheaven.video.subs.CueList
import com.audiophileheaven.video.subs.Mkv
import com.audiophileheaven.video.subs.Mp4
import com.audiophileheaven.video.subs.SubText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

/**
 * Playback with Android's own decoders: MediaExtractor, MediaCodec and AudioTrack. The stand-in until libmpv is in, and the
 * fallback after that.
 *
 * One open file is one [Session]: a thread for the picture, a thread for the sound, and a [Clock] both follow. The sound
 * leads the clock when there is any. All commands run in order on one control thread; nothing here blocks the caller.
 */
class DroidCore(private val context: Context) : VideoCore {
    override val name = "Android"
    override val drawsSubtitles = false

    private val _state = MutableStateFlow(CoreState())
    override val state: StateFlow<CoreState> = _state
    private val _cues = MutableStateFlow(0)
    override val cuesVersion: StateFlow<Int> = _cues

    private val thread = HandlerThread("ahv-core").apply { start() }
    private val ctl = Handler(thread.looper)

    @Volatile private var session: Session? = null
    @Volatile private var output: Surface? = null
    @Volatile private var pictureOn = true
    @Volatile private var soundDelayMs = 0
    @Volatile private var gain = 1f
    @Volatile private var speed = 1f
    @Volatile private var pausedWish = true
    /** Where the last asked seek goes, shown until the picture is there. */
    @Volatile private var goingTo = -1L
    /** Seeks waiting on the control thread: only the newest runs. */
    @Volatile private var seekAsked = 0
    @Volatile private var doneSeeks = 0
    @Volatile private var generation = 0

    override var onEmpty: (() -> Unit)? = null

    override fun load(source: Source, startMs: Long, play: Boolean, sound: (List<Track>) -> Track?) {
        val mine = ++generation
        pausedWish = !play
        goingTo = startMs
        doneSeeks = ++seekAsked
        _state.value = CoreState(phase = Phase.OPENING, key = source.key, paused = !play, waiting = play, speed = speed)
        ctl.post {
            session?.close()
            session = null
            onEmpty?.invoke()
            if (mine != generation) return@post
            try {
                val s = Session(source, mine)
                session = s
                s.begin(startMs, sound)
            } catch (e: Exception) {
                Log.w(TAG, "cannot open: ${e.message}")
                session?.close()
                session = null
                if (mine == generation) _state.update { it.copy(phase = Phase.FAILED, waiting = false, error = why(e)) }
            }
        }
    }

    private fun why(e: Exception) = Said(
        when (e) {
            is java.io.FileNotFoundException -> R.string.error_gone
            is SecurityException -> R.string.error_right
            is NoTracks -> R.string.error_nothing_phone
            is IOException -> R.string.error_kind_phone
            else -> R.string.error_open
        }
    )

    private class NoTracks : IOException()

    override fun stop() {
        generation++
        goingTo = -1
        _state.value = CoreState(speed = speed)
        ctl.post {
            session?.close()
            session = null
            onEmpty?.invoke()
        }
    }

    override fun release() {
        stop()
        ctl.post { thread.quitSafely() }
    }

    override fun setPaused(paused: Boolean) {
        pausedWish = paused
        _state.update { it.copy(paused = paused) }
        ctl.post { session?.apply() }
    }

    override fun seek(ms: Long, how: SeekTo) {
        val s = _state.value
        if (s.phase != Phase.READY && s.phase != Phase.ENDED) return
        val to = ms.coerceIn(0, maxOf(0, s.durationMs - 1))
        goingTo = to
        val n = ++seekAsked
        _state.update { it.copy(seeking = true) }
        ctl.post {
            if (n == seekAsked) {
                doneSeeks = n
                session?.seek(to, how)
            }
        }
    }

    override fun positionMs(): Long {
        val g = goingTo
        if (g >= 0) return g
        val s = session ?: return 0
        val d = _state.value.durationMs
        return s.clock.now().div(1000).coerceIn(0, if (d > 0) d else Long.MAX_VALUE)
    }

    override fun setSpeed(speed: Float) {
        this.speed = speed
        _state.update { it.copy(speed = speed) }
        ctl.post { session?.apply() }
    }

    @Volatile private var comb: Pair<String, Plan>? = null

    /** What the pictures say of a file counts more than its own header. (Here the drawing takes the lines out, one picture for each frame: `gl/Compositor.kt`.) */
    private fun combed(v: VideoInfo): VideoInfo {
        val plan = comb?.takeIf { it.first == _state.value.key }?.second ?: return v
        return if (plan.works) v.copy(combed = true, note = v.note ?: Fields.SOFTENED) else v.copy(combed = false, note = v.note.takeIf { it != Fields.SOFTENED })
    }

    override fun setComb(key: String, plan: Plan?) {
        comb = plan?.let { key to it }
        _state.update { s -> if (s.key == key && s.video != null) s.copy(video = combed(s.video)) else s }
    }

    override fun setGain(gain: Float) {
        this.gain = gain.coerceIn(0f, 1f)
        session?.sound?.gainChanged()
    }

    override fun setSoundDelay(ms: Int) {
        soundDelayMs = ms
    }

    override fun selectSound(id: Int) {
        ctl.post { session?.selectSound(id) }
    }

    override fun selectSubtitles(id: Int?) {
        ctl.post { session?.selectSubtitles(id) }
    }

    override fun addSubtitles(source: Source, select: Boolean) {
        ctl.post { session?.addSubtitles(source, select) }
    }

    override fun cues(ms: Long): List<Cue> = session?.cues?.at(ms) ?: emptyList()

    override fun setPicture(on: Boolean) {
        if (pictureOn == on) return
        pictureOn = on
        ctl.post { session?.pictureChanged() }
    }

    override fun setOutput(surface: Surface?) {
        if (output === surface) return
        output = surface
        ctl.post { session?.outputChanged() }
    }

    // ---------------------------------------------------------------------------------------------------------------

    /** One open file. Its fields are the control thread's; the loops ask through `@Volatile` ones and locks. */
    private inner class Session(val source: Source, val number: Int) : PictureLoop.Host, SoundLoop.Host {
        override val clock = Clock()
        val cues = CueList()
        private val fd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(source.uri, "r") ?: throw IOException("no file")
        private var picture: PictureLoop? = null
        @Volatile var sound: SoundLoop? = null
        private val subs = SubtitleTracks()
        @Volatile private var closed = false
        @Volatile private var pictureEnded = false
        @Volatile private var soundEnded = false
        private val soundTracks = ArrayList<Pair<Track, MediaFormat?>>()

        override val gain get() = this@DroidCore.gain
        override val soundDelayUs get() = soundDelayMs * 1000L
        override val speed get() = this@DroidCore.speed

        /** Each reader opens the file for itself: copies of one descriptor share one reading place, and two threads would pull it away from each other. */
        override fun extractor(): MediaExtractor {
            val x = MediaExtractor()
            try {
                (context.contentResolver.openFileDescriptor(source.uri, "r") ?: throw IOException("no file")).use { x.setDataSource(it.fileDescriptor) }
            } catch (e: Exception) {
                x.release()
                throw if (e is IOException) e else IOException(e)
            }
            return x
        }

        fun begin(startMs: Long, wanted: (List<Track>) -> Track?) {
            val x = extractor()
            val formats = (0 until x.trackCount).map { x.getTrackFormat(it) }
            x.release()
            val channel = java.io.FileInputStream(fd.fileDescriptor).channel
            val mkv = Mkv.open(channel)
            val mp4 = if (mkv == null) Mp4.read(channel) else null
            fun mime(f: MediaFormat) = f.getString(MediaFormat.KEY_MIME).orEmpty()
            val v = formats.indexOfFirst { mime(it).startsWith("video/") }
            fillSoundTracks(formats, mkv)
            subs.fill(formats, mkv)
            val duration = formats.maxOfOrNull { if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) else 0L } ?: 0L
            if (v < 0 && soundTracks.none { it.first.playable }) {
                close()
                publish { it.copy(phase = Phase.FAILED, waiting = false, error = why(NoTracks())) }
                return
            }
            val first = soundTracks.map { it.first }.let { l -> wanted(l)?.takeIf { it.playable } ?: l.firstOrNull { it.playable && it.default } ?: l.firstOrNull { it.playable } }
            val startUs = startMs * 1000
            clock.hold(startUs)
            pictureEnded = v < 0
            soundEnded = first == null
            val videoFormat = if (v >= 0) formats[v] else null
            publish {
                it.copy(
                    phase = Phase.READY, durationMs = duration / 1000, title = mkv?.title?.ifEmpty { null } ?: mp4?.title.orEmpty(),
                    chapters = (mkv?.chapters ?: mp4?.chapters ?: emptyList()).filter { c -> c.startMs < duration / 1000 || duration == 0L }.takeIf { c -> c.size > 1 } ?: emptyList(),
                    video = videoFormat?.let { f -> combed(PictureLoop.describe(f, null, null, 0f, null)) },
                    soundNote = noSoundNote(first, mp4?.sounds ?: 0),
                )
            }
            synchronized(this) {
                pictureReady = v < 0
                soundReady = first == null
            }
            if (first != null) startSound(first.id, startUs, waitPicture = v >= 0)
            if (v >= 0) picture = PictureLoop(this, v, videoFormat!!, startUs, 0).also { it.start() }
            tracksChanged()
            if (v < 0) settle()
        }

        private fun noSoundNote(chosen: Track?, inFile: Int): Said? {
            if (chosen != null) return null
            // (Android leaves out of its list what it cannot even name)
            if (soundTracks.isEmpty()) return if (inFile > 0) Said(R.string.error_sound_unread) else null
            return Said(R.string.error_sound_decoder, soundTracks.map { it.first.codec }.distinct().map<String, Any> { it }.reduce { a, b -> Said(R.string.list_or, a, b) })
        }

        private fun fillSoundTracks(formats: List<MediaFormat>, mkv: Mkv?) {
            val real = formats.withIndex().filter { it.value.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
            val named = mkv?.tracks?.filter { it.type == 2 }
            if (named == null) {
                for ((n, f) in real.withIndex()) {
                    val mime = f.value.getString(MediaFormat.KEY_MIME).orEmpty()
                    soundTracks.add(
                        Track(
                            f.index, TrackKind.AUDIO, Names.codec(mime), Names.language(f.value.text(MediaFormat.KEY_LANGUAGE)),
                            default = n == 0, playable = Decoders.canPlay(f.value), code = f.value.text(MediaFormat.KEY_LANGUAGE).orEmpty(),
                        ) to f.value
                    )
                }
                return
            }
            // Matroska: Android leaves out the tracks it does not know; the rest come in the same order
            val left = real.toMutableList()
            for ((n, e) in named.withIndex()) {
                val codec = mkvSound(e.codec)
                val f = left.firstOrNull()?.takeIf { Names.codec(it.value.getString(MediaFormat.KEY_MIME).orEmpty()) == codec || named.size == real.size }
                if (f != null) left.removeAt(0)
                soundTracks.add(
                    Track(
                        f?.index ?: (1000 + n), TrackKind.AUDIO, codec, Names.language(e.lang), e.name, default = e.default && named.count { it.default } == 1 || n == 0 && named.count { it.default } != 1,
                        playable = f != null && Decoders.canPlay(f.value), code = e.lang,
                    ) to f?.value
                )
            }
        }

        private fun mkvSound(id: String) = when {
            id.startsWith("A_AAC") -> "AAC"
            id.startsWith("A_AC3") -> "AC-3"
            id.startsWith("A_EAC3") -> "E-AC-3"
            id.startsWith("A_DTS") -> "DTS"
            id.startsWith("A_MPEG/L3") -> "MP3"
            id.startsWith("A_PCM") -> "PCM"
            else -> Names.codec(id.substringAfter('_'))
        }

        private fun startSound(id: Int, atUs: Long, waitPicture: Boolean) {
            val f = soundTracks.firstOrNull { it.first.id == id }?.second ?: return
            soundEnded = false
            sound = SoundLoop(this, id, f, atUs, ticket, waitPicture).also { it.start() }
        }

        private fun tracksChanged() = publish { s ->
            val on = sound?.track
            s.copy(tracks = soundTracks.map { it.first.copy(selected = it.first.id == on) } + subs.list())
        }

        fun selectSound(id: Int) {
            if (closed || sound?.track == id) return
            val at = clock.now()
            sound?.close()
            sound = null
            clock.free(at, !pausedWish && !_state.value.seeking)
            synchronized(this) { soundReady = false }
            startSound(id, at, waitPicture = false)
            tracksChanged()
        }

        fun apply() {
            if (closed) return
            if (!pausedWish && pictureEnded && soundEnded) {
                // play after the end: from the start
                goingTo = 0
                seek(0, SeekTo.EXACT)
                return
            }
            settle()
        }

        // (the first picture and the first sound count as a seek: nothing runs before both are there)
        private var seeking = true
        private var pictureReady = false
        private var soundReady = false
        private var ticket = 0
        private val openedAt = android.os.SystemClock.elapsedRealtime()
        private var toldOpen = false

        fun seek(ms: Long, how: SeekTo) {
            if (closed) return
            val from = clock.now()
            clock.hold(ms * 1000)
            pictureEnded = picture == null
            soundEnded = sound == null
            val withPicture = picture != null && pictureOn
            val mine = synchronized(this) {
                seeking = true
                pictureReady = !withPicture
                soundReady = sound == null
                ++ticket
            }
            publish { it.copy(phase = Phase.READY) }
            sound?.halt()
            if (withPicture) picture!!.seek(ms * 1000, how, mine, from)
            else {
                landed(ms * 1000, mine)
                settle()
            }
        }

        /** The picture's first frame after an opening or a seek is known (from its thread): the sound goes to the same place. */
        override fun landed(us: Long, ticket: Int) {
            if (closed || synchronized(this) { this.ticket != ticket }) return
            clock.hold(us)
            sound?.seek(us, ticket)
        }

        override fun pictureReady(ticket: Int) {
            synchronized(this) {
                if (this.ticket != ticket) return
                pictureReady = true
            }
            ctl.post { settle() }
        }

        override fun soundReady(ticket: Int) {
            synchronized(this) {
                if (this.ticket != ticket) return
                soundReady = true
            }
            ctl.post { settle() }
        }

        /** Runs or holds the clock and the sound, as far as everything needed is there. */
        private fun settle() {
            if (closed) return
            val ready = synchronized(this) { pictureReady && soundReady }
            if (ready) {
                synchronized(this) { seeking = false }
                if (!toldOpen) {
                    toldOpen = true
                    Log.i(TAG, "first picture after ${android.os.SystemClock.elapsedRealtime() - openedAt} ms")
                }
                // (a newer seek may already wait on this thread: then the place stays that one's)
                if (_state.value.key == source.key && doneSeeks == seekAsked) goingTo = -1
            }
            publish { it.copy(seeking = if (ready) doneSeeks != seekAsked else it.seeking, waiting = !ready && !pausedWish) }
            val run = ready && !pausedWish
            sound?.play(run)
            clock.setRate(speed)
            if (!run) clock.pause() else if (sound == null || soundEnded) clock.go()
            picture?.wake()
        }

        override fun ended(isPicture: Boolean) {
            if (isPicture) pictureEnded = true else soundEnded = true
            ctl.post {
                if (closed || synchronized(this) { seeking }) return@post
                if (soundEnded && !pictureEnded && sound != null) clock.free(clock.now(), !pausedWish)
                if (pictureEnded && soundEnded) {
                    clock.pause()
                    publish { it.copy(phase = Phase.ENDED, waiting = false) }
                }
            }
        }

        override fun output(): Surface? = if (pictureOn) output else null

        fun pictureChanged() {
            if (closed) return
            picture?.outputChanged()
        }

        fun outputChanged() {
            if (closed) return
            picture?.outputChanged()
        }

        override fun videoInfo(info: VideoInfo) = publish { it.copy(video = combed(info)) }
        override fun audioInfo(info: AudioInfo) = publish { it.copy(audio = info) }
        override fun frames(shown: Long, dropped: Long) = publish { it.copy(shown = shown, dropped = dropped) }

        override fun pictureFailed(words: Said) {
            ctl.post {
                if (closed) return@post
                // (its thread is over: from here on this file is sound only, seeks included)
                picture = null
                pictureEnded = true
                synchronized(this) { pictureReady = true }
                if (sound == null) publish { it.copy(phase = Phase.FAILED, waiting = false, seeking = false, error = words) }
                else {
                    publish { it.copy(error = words) }
                    if (synchronized(this) { !soundReady }) sound?.seek(clock.now(), ticket)
                    settle()
                }
            }
        }

        override fun soundFailed(words: Said) {
            ctl.post {
                if (closed) return@post
                val at = clock.now()
                sound?.close()
                sound = null
                soundEnded = true
                synchronized(this) { soundReady = true }
                clock.free(at, false)
                publish { it.copy(soundNote = words, audio = null) }
                tracksChanged()
                settle()
            }
        }

        fun selectSubtitles(id: Int?) = subs.select(id)
        fun addSubtitles(s: Source, select: Boolean) = subs.add(s, select)

        private inline fun publish(change: (CoreState) -> CoreState) {
            if (number != generation) return
            _state.update { if (it.key == source.key) change(it) else it }
        }

        fun close() {
            closed = true
            subs.close()
            picture?.close()
            sound?.close()
            picture = null
            sound = null
            runCatching { fd.close() }
        }

        /** The text subtitles in the file and beside it. */
        private inner class SubtitleTracks {
            private inner class Item(var track: Track, val entry: Mkv.Entry? = null, val index: Int = -1, val file: Source? = null)

            private val items = ArrayList<Item>()
            private var on: Int? = null
            @Volatile private var reading = 0
            private var nextFile = 5000

            fun list() = items.map { it.track.copy(selected = it.track.id == on) }

            fun fill(formats: List<MediaFormat>, mkv: Mkv?) {
                if (mkv != null) {
                    for ((n, e) in mkv.tracks.filter { it.type == 0x11 }.withIndex()) {
                        val codec = when {
                            e.codec.endsWith("ASS") -> "ASS"
                            e.codec.endsWith("SSA") -> "ASS"
                            e.codec == "S_TEXT/WEBVTT" -> "WebVTT"
                            e.codec.startsWith("S_TEXT") -> "SRT"
                            e.codec == "S_HDMV/PGS" -> "PGS"
                            e.codec == "S_VOBSUB" -> "DVD"
                            else -> e.codec.substringAfter('_')
                        }
                        items.add(Item(Track(3000 + n, TrackKind.SUBTITLE, codec, Names.language(e.lang), e.name, default = e.default, forced = e.forced, playable = e.isText, code = e.lang), entry = e))
                    }
                    return
                }
                for ((i, f) in formats.withIndex()) {
                    val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (!mime.startsWith("text/") && mime != "application/x-subrip") continue
                    items.add(Item(Track(3000 + i, TrackKind.SUBTITLE, Names.codec(mime), Names.language(f.text(MediaFormat.KEY_LANGUAGE)), playable = true, code = f.text(MediaFormat.KEY_LANGUAGE).orEmpty()), index = i))
                }
            }

            fun add(s: Source, select: Boolean) {
                val old = items.firstOrNull { it.file?.key == s.key }
                val item = old ?: Item(Track(nextFile++, TrackKind.SUBTITLE, Names.codec(Names.ext(s.name)), title = s.name, file = s.name), file = s).also { items.add(it) }
                if (select) select(item.track.id) else tracksChanged()
            }

            fun select(id: Int?) {
                if (id != null && items.none { it.track.id == id && it.track.playable }) return
                on = id
                val mine = ++reading
                cues.clear()
                _cues.update { it + 1 }
                tracksChanged()
                val item = items.firstOrNull { it.track.id == id } ?: return
                Thread({
                    // (below everything that plays: a long film is a lot to step through)
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    runCatching { read(item, mine) }.onFailure { Log.w(TAG, "subtitles: ${it.message}") }
                    if (mine == reading) _cues.update { it + 1 }
                }, "ahv-subs").start()
            }

            private fun read(item: Item, mine: Int) {
                val go = { mine == reading && !closed }
                val put = { c: Cue -> if (go()) cues.add(c) }
                when {
                    item.file != null -> {
                        val bytes = context.contentResolver.openInputStream(item.file.uri)?.use { it.readNBytesUpTo(20 shl 20) } ?: return
                        val text = SubText.decode(bytes) { b -> SubText.guess(b, java.util.Locale.getDefault().language) }
                        SubText.parse(text, Names.ext(item.file.name)).forEach(put)
                    }
                    item.entry != null -> context.contentResolver.openFileDescriptor(source.uri, "r")?.use { p ->
                        java.io.FileInputStream(p.fileDescriptor).channel.use { ch ->
                            var n = 0
                            val from = android.os.SystemClock.elapsedRealtime()
                            Mkv.open(ch)?.read(item.entry, positionMs(), go) {
                                if (n == 0) Log.i(TAG, "subtitles: the first line, of ${it.start / 1000} s, after ${android.os.SystemClock.elapsedRealtime() - from} ms")
                                put(it)
                                if (++n % 50 == 1) _cues.update { v -> v + 1 }
                            }
                            Log.i(TAG, "subtitles: $n lines after ${android.os.SystemClock.elapsedRealtime() - from} ms")
                        }
                    }
                    else -> {
                        val x = extractor()
                        try {
                            x.selectTrack(item.index)
                            val b = java.nio.ByteBuffer.allocate(256 * 1024)
                            var last: Pair<Long, String>? = null
                            while (go()) {
                                val n = x.readSampleData(b, 0)
                                if (n < 0) break
                                val t = x.sampleTime / 1000
                                // (Apple's text sample: two bytes of length, then the words)
                                val len = if (n >= 2) ((b.get(0).toInt() and 0xFF) shl 8 or (b.get(1).toInt() and 0xFF)).coerceAtMost(n - 2) else 0
                                val words = ByteArray(len).also { a -> b.position(2.coerceAtMost(n)); b.get(a, 0, len) }.toString(Charsets.UTF_8)
                                b.clear()
                                last?.let { (s, w) -> if (w.isNotBlank()) put(SubText.plain(s, t, w)) }
                                last = t to words
                                if (!x.advance()) break
                            }
                            last?.let { (s, w) -> if (w.isNotBlank()) put(SubText.plain(s, s + 5000, w)) }
                        } finally {
                            x.release()
                        }
                    }
                }
            }

            fun close() {
                reading++
            }
        }
    }

    private companion object {
        const val TAG = "ahv-core"
    }
}

internal fun MediaFormat.text(key: String): String? = if (containsKey(key)) getString(key) else null
internal fun MediaFormat.int(key: String, or: Int): Int = if (containsKey(key)) runCatching { getInteger(key) }.getOrElse { runCatching { getFloat(key).toInt() }.getOrDefault(or) } else or

private fun java.io.InputStream.readNBytesUpTo(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val b = ByteArray(64 * 1024)
    while (out.size() < max) {
        val n = read(b)
        if (n < 0) break
        out.write(b, 0, n)
    }
    return out.toByteArray()
}
