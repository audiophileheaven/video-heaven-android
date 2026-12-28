// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.core.mpv

import android.view.Surface
import com.audiophileheaven.video.core.AudioInfo
import com.audiophileheaven.video.core.Chapter
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Hdr
import com.audiophileheaven.video.core.Painter
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.core.Track
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.core.VideoCore
import com.audiophileheaven.video.core.VideoInfo
import com.audiophileheaven.video.core.comb.Part
import com.audiophileheaven.video.core.comb.Plan
import com.audiophileheaven.video.core.comb.Reader
import com.audiophileheaven.video.core.comb.Weave
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.subs.Cue
import com.audiophileheaven.video.subs.SubText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.cbrt

/**
 * Playback with libmpv. Nothing here waits for mpv: wishes are queued in order, what came of them arrives on the event
 * thread, and the picture is painted when our compositor asks ([Painter]).
 *
 * mpv numbers every file it is given. Events count only while the file they belong to is the one asked for last, so quick
 * skipping never shows an older file's end or error.
 *
 * [address] turns a file into something mpv opens ("fdclose://12" or a path); it may throw what opening a file throws.
 */
class MpvCore(
    private val address: (Source) -> Address,
    options: List<Pair<String, String>> = emptyList(),
    /** mpv's word for the decoders to try. */
    private val decoder: () -> String = { "mediacodec,mediacodec-copy" },
    /** The phone's chip also for films made of fields, whose comb lines then stay (our own option: native/patches). */
    private val always: () -> Boolean = { false },
    /** The file with the shaders for a look, as mpv opens it; null: there is none. */
    private val shaders: (Clarity) -> String? = { null },
    /** Where words for us go (Android's log, or a test). */
    private val log: (String) -> Unit = { },
) : VideoCore, Painter {
    /** What mpv opens, and how to let go of it when mpv never did. */
    class Address(val url: String, val drop: () -> Unit = {})

    override val name = "mpv"
    /** ASS and picture subtitles are drawn by mpv, plain text by us: our place and look, and clear of our panels. */
    override val drawsSubtitles get() = drawn

    private val mpv = Mpv()
    private val h = mpv.create().also { check(it != 0L) { "mpv did not start" } }

    private val _state = MutableStateFlow(CoreState())
    override val state: StateFlow<CoreState> = _state
    private val _cues = MutableStateFlow(0)
    override val cuesVersion: StateFlow<Int> = _cues
    override var onEmpty: (() -> Unit)? = null
    override var onFrame: (() -> Unit)? = null

    private val requests = AtomicLong(FIRST_REQUEST)
    /** The answer to this one names the file asked for last. */
    @Volatile private var loading = 0L
    @Volatile private var source: Source? = null
    @Volatile private var wantedSound: (List<Track>) -> Track? = { null }
    @Volatile private var goingTo = -1L
    @Volatile private var seekRequest = 0L
    /** Where a step ahead was to go; mpv runs to the end of the film when no keyframe comes after it. */
    @Volatile private var aim = -1L
    private var landedAt = 0L
    /** The newest wish mpv has answered. */
    private var replied = 0L
    @Volatile private var drawn = false
    @Volatile private var words = ""
    @Volatile private var over = false
    @Volatile private var pictureOn = true
    /** The answer to [loading] has named mpv's number for the file: what happens now belongs to it. */
    @Volatile private var answered = -1L

    // mpv looks for something to draw with the moment it opens a file and goes on without a picture when there is nothing: so a
    // file waits here until the compositor has opened us
    private var canDraw = options.any { it.first == "vo" && it.second != "libmpv" }
    private var held: Pair<Long, Address>? = null
    /** Files given to mpv, by its numbers, until it begins with them. */
    private val given = HashMap<Double, Address>()
    private val asks = HashMap<Long, Address>()

    // the event thread's own
    private var entry = -1.0
    private var mine = false
    private var loaded = false
    @Volatile private var asked = false
    /** All that says how the picture looks has been heard: its size comes from the file's header, its turn and light later. */
    private var seen = false
    private var tracks = ""
    @Volatile private var video = Look()
    /** The film's colours through Android's decoder, and what Android said of them (our patch ffmpeg-01 says it); empty: no such decoder yet. */
    @Volatile internal var colours = ""
        private set
    private var sound = Hear()
    /** Pictures left out so far, before drawing and before decoding. */
    private var undrawn = 0L
    private var undecoded = 0L
    /** What mpv has said since this file began. It reports only what changes: what is like the file before is asked for once. */
    private val stands = HashMap<String, Stand>()

    private class Stand(val number: Double, val text: String, val has: Boolean)

    // where the picture is, and when that was true
    private class Place(val ms: Double, val ns: Long)
    @Volatile private var place = Place(0.0, 0)

    private class Look {
        var codec = ""; var w = 0; var h = 0; var aspect = 0.0; var turn = 0; var fps = 0.0; var gamma = ""; var decoder = ""
        /** Made of two fields, whose comb lines mpv takes away. */
        var fields = false
        /** [VideoInfo.dolby] */
        var dolby = 0
    }

    private class Hear {
        var codec = ""; var rate = 0; var channels = 0; var format = ""
    }

    init {
        for ((k, v) in USUAL + options) {
            val r = mpv.option(h, k.toByteArray(), v.toByteArray())
            // (an option this build does not know is no reason not to play)
            if (r < 0) log("option $k=$v: ${say(r)}")
        }
        val r = mpv.init(h)
        check(r >= 0) { "mpv did not start: ${say(r)}" }
        mpv.logs(h, "warn".toByteArray())
        WATCHED.forEachIndexed { i, (n, number) -> mpv.observe(h, i + 1L, n.toByteArray(), number) }
    }

    /** What [EASY] and [CLEAN] change, as mpv has it by itself. */
    private val usual = (EASY + CLEAN).map { it.first }.distinct().mapNotNull { k -> mpv.get(h, k.toByteArray())?.toString(Charsets.UTF_8)?.let { k to it } }.toMap() + (SHADERS to "")

    private val events = Thread({ listen() }, "ahv-mpv").apply { isDaemon = true; start() }
    private val frames = Thread({
        while (!over) if (mpv.frame(h, 1000)) onFrame?.invoke()
    }, "ahv-mpv-frames").apply { isDaemon = true; start() }

    private fun say(error: Int) = mpv.words(error)?.toString(Charsets.UTF_8).orEmpty()

    // ---- wishes ----

    private fun command(vararg a: String): Long {
        val n = requests.incrementAndGet()
        if (!over) mpv.command(h, n, Array(a.size) { a[it].toByteArray() })
        return n
    }

    private fun set(name: String, value: String) {
        if (!over) mpv.set(h, requests.incrementAndGet(), name.toByteArray(), value.toByteArray())
    }

    @Synchronized override fun load(source: Source, startMs: Long, play: Boolean, sound: (List<Track>) -> Track?) {
        // (first of all: from here on nothing the file before still says counts)
        loading = -1
        held?.second?.drop?.invoke()
        held = null
        this.source = source
        wantedSound = sound
        goingTo = startMs
        aim = -1
        _state.value = CoreState(phase = Phase.OPENING, key = source.key, paused = !play, waiting = play, speed = _state.value.speed)
        val at = try {
            address(source)
        } catch (e: Exception) {
            command("stop")
            onEmpty?.invoke()
            _state.update { it.copy(phase = Phase.FAILED, waiting = false, error = why(e)) }
            return
        }
        val plan = plan()
        woven = plan?.at(startMs / 1000.0) ?: Plan.WHOLE
        inPlay = false
        fetch = false
        late = false
        combs.clear()
        combs += wishes(plan, woven, false)
        set("hwdec", if (plan?.works == true) memory() else decoder())
        set("hwdec-interlaced", if (always()) "yes" else "no")
        // (kept off for the file before; without sound a file would then have nothing at all to play: see FILE_LOADED)
        set("vid", "auto")
        set("pause", if (play) "no" else "yes")
        for ((k, v) in listOf("start" to (if (startMs > 0) (startMs / 1000.0).toString() else "none"), "aid" to "auto", "sid" to "auto", "sub-delay" to "0", "ab-loop-a" to "no", "ab-loop-b" to "no")) set(k, v)
        // (subtitles are read from the first moment, unseen until somebody picks: a track switched on later has missed the lines
        // that already stand)
        // (the number is known before the command goes out, so its answer cannot be missed)
        val n = requests.incrementAndGet()
        loading = n
        if (canDraw) give(n, at) else held = n to at
    }

    private fun give(n: Long, at: Address) {
        if (over) return at.drop()
        synchronized(asks) { asks[n] = at }
        // (what holds for this file only goes with it; an ordinary one has nothing of the kind)
        val own = combs.entries.joinToString(",") { (k, v) -> "$k=%${v.length}%$v" }
        mpv.command(h, n, (listOf("loadfile", at.url, "replace") + if (own.isEmpty()) emptyList() else listOf("-1", own)).map { it.toByteArray() }.toTypedArray())
    }

    private fun why(e: Exception) = when (e) {
        is java.io.FileNotFoundException -> "This file is not there any more, or the app may not read it."
        is SecurityException -> "The app may not read this file. Open it again from the app it came from."
        else -> "This file could not be opened."
    }

    @Synchronized override fun stop() {
        loading = -1
        held?.second?.drop?.invoke()
        held = null
        source = null
        goingTo = -1
        _state.value = CoreState(speed = _state.value.speed)
        command("stop")
    }

    /** Afterwards nothing may be called any more. The compositor must have let go first ([close]). */
    override fun release() {
        if (over) return
        stop()
        over = true
        mpv.frameStop(h)
        mpv.wake(h)
        frames.join(2000)
        events.join(2000)
        if (!frames.isAlive && !events.isAlive) mpv.destroy(h) else log("mpv still busy: left to itself")
    }

    override fun setPaused(paused: Boolean) {
        // (what comes piece by piece cannot start over: it stays at its end)
        val again = !paused && _state.value.let { it.phase == Phase.ENDED && it.seekable }
        _state.update { it.copy(paused = paused, phase = if (again) Phase.READY else it.phase) }
        if (!paused) behind = lead
        if (again) seek(0, SeekTo.EXACT)
        set("pause", if (paused) "yes" else "no")
    }

    override fun seek(ms: Long, how: SeekTo) {
        val s = _state.value
        if (s.phase != Phase.READY && s.phase != Phase.ENDED || !s.seekable) return
        val to = ms.coerceIn(0, maxOf(0, s.durationMs - 1))
        val from = positionMs()
        goingTo = to
        aim = if (how == SeekTo.FORWARD) to else -1
        _state.update { it.copy(seeking = true, phase = Phase.READY) }
        weaveAt(to / 1000.0)
        seekRequest = when (how) {
            SeekTo.EXACT -> command("seek", "%.3f".format(java.util.Locale.ROOT, to / 1000.0), "absolute+exact")
            SeekTo.NEAREST -> command("seek", "%.3f".format(java.util.Locale.ROOT, to / 1000.0), "absolute+keyframes")
            // (a relative seek to keyframes lands on the far side of where it goes, so a step always moves)
            // (mpv reads the way from the sign, also when the last step already landed beyond this one's goal)
            SeekTo.BACK -> command("seek", "%.3f".format(java.util.Locale.ROOT, minOf(to - from, -1) / 1000.0), "relative+keyframes")
            SeekTo.FORWARD -> command("seek", "%.3f".format(java.util.Locale.ROOT, maxOf(to - from, 1) / 1000.0), "relative+keyframes")
        }
    }

    override fun positionMs(): Long {
        val g = goingTo
        if (g >= 0) return g
        val s = _state.value
        val p = place
        // between two reports the time runs on by itself, never far
        val run = if (s.paused || s.waiting || s.phase != Phase.READY) 0.0 else ((System.nanoTime() - p.ns) / 1e6).coerceIn(0.0, 250.0) * s.speed
        return (p.ms - behind * 1000 + run).toLong().coerceIn(0, if (s.durationMs > 0) s.durationMs else Long.MAX_VALUE)
    }

    override fun setSpeed(speed: Float) {
        _state.update { it.copy(speed = speed) }
        set("speed", speed.toString())
    }

    override fun setGain(gain: Float) {
        // (mpv's volume follows the ear, by the third power; ours is already the plain factor)
        set("volume", "%.3f".format(java.util.Locale.ROOT, 100 * cbrt(gain.coerceIn(0f, 1f).toDouble())))
    }

    override val takesOwnSound get() = true
    private var ownSound = false

    @Synchronized override fun soundToOwn(on: Boolean) {
        // (opened anew also when it stays: a DAC came or went behind it)
        if (on == ownSound) { if (on) command("ao-reload") } else set("ao", if (on) "heaven," else "")
        ownSound = on
    }

    private var delay = 0
    private var lead = 0.0
    /** The film's seconds that the picture on the screen is behind mpv's own. */
    @Volatile private var behind = 0.0

    @Synchronized override fun setSoundDelay(ms: Int) {
        delay = ms
        set("audio-delay", (delay / 1000.0 + lead).toString())
    }

    @Synchronized override fun setLead(seconds: Double) {
        if (seconds == lead) return
        lead = seconds
        behind = seconds
        set("audio-delay", (delay / 1000.0 + lead).toString())
    }

    override fun setSubtitleDelay(ms: Int) = set("sub-delay", (ms / 1000.0).toString())
    override fun liftSubtitles(part: Float) = set("sub-pos", "%.1f".format(java.util.Locale.ROOT, 100 - part.coerceIn(0f, 0.6f) * 100))
    override fun setSubtitleSize(scale: Float) = set("sub-scale", scale.toString())
    override fun setPart(from: Long, to: Long): Boolean {
        set("ab-loop-a", if (from >= 0) (from / 1000.0).toString() else "no")
        set("ab-loop-b", if (to >= 0) (to / 1000.0).toString() else "no")
        return true
    }

    @Volatile private var easy = false
    @Volatile private var tenBits = false
    @Volatile private var look = Clarity.ORIGINAL
    /** How mpv was told to draw. */
    private val told = HashMap(usual)

    /** All that says how the picture is drawn, from the three wishes at once: no order of them leaves anything behind. */
    @Synchronized private fun draw() {
        val want = LinkedHashMap(usual)
        if (tenBits) want += TEN_BITS
        if (easy) want += EASY
        else if (look != Clarity.ORIGINAL) {
            want += CLEAN
            shaders(look)?.let { want[SHADERS] = it }
        }
        for ((k, v) in want) if (told.put(k, v) != v) {
            relook = true
            set(k, v)
        }
    }

    @Volatile override var clarities: Set<Clarity> = Clarity.entries.toSet()
        private set
    override var onClarities: (() -> Unit)? = null

    override fun setClarity(look: Clarity) {
        val l = if (look in clarities) look else Clarity.ORIGINAL
        if (l == this.look) return
        this.look = l
        log("picture: ${l.word}")
        draw()
    }

    /** The graphics refused a shader: mpv would go on with a wrong picture. */
    private fun refused(words: String) {
        val l = look
        if (l.level < 2 || easy || l !in clarities) return
        log("${l.word} is not for these graphics: ${words.take(300)}")
        clarities = clarities - l
        look = Clarity.ORIGINAL
        draw()
        onClarities?.invoke()
    }

    override fun easier(): Boolean {
        if (easy) return false
        easy = true
        log("drawing with less effort")
        draw()
        return true
    }

    override fun fully() {
        if (!easy) return
        easy = false
        log("drawing with all effort again")
        draw()
    }

    // ---- comb lines: frames that hold two moments ([Plan], `native/comb`) ----

    /** What the file of this key needs; none: nobody knows. */
    @Volatile private var comb: Pair<String, Plan>? = null
    /** What is done now. */
    @Volatile private var woven = Plan.WHOLE
    /** What mpv was told of it for this file. */
    private val combs = HashMap<String, String>()
    /** The filters were put in while the film played on: before the next jump they are put in again as they are for reading from a place. */
    private var inPlay = false
    /** The pictures lie where only the graphics chip reaches them: the decoder is being told to hand them over, the filters wait for the first that comes. */
    @Volatile private var fetch = false
    /** Said while the file was still being opened. */
    @Volatile private var late = false
    /** The wish whose film the phone's decoder failed in ([loading]). */
    private var broke = -1L

    private fun plan() = comb?.takeIf { it.first == source?.key }?.second

    /** The same decoder, its pictures handed over in memory. */
    private fun memory() = if (decoder() == "no") "no" else "mediacodec-copy"

    /** An ordinary film gets not one option. */
    private fun wishes(plan: Plan?, p: Part, plays: Boolean): Map<String, String> {
        if (plan == null || !plan.works && !plan.quiet) return emptyMap()
        if (!plan.works) return mapOf("deinterlace" to "no")
        val whole = p.weave == Weave.WHOLE || plan.light
        // (reading exactly, no frame may be left out on the way: the filters would see others than when it plays. A beat wants two fives of frames before the place)
        return mapOf("deinterlace" to "no", "vf" to Reader.words(plan, p, plays), "hr-seek-framedrop" to (if (whole) "yes" else "no"), "hr-seek-demuxer-offset" to if (p.beat && !plan.light) "0.5" else "0")
    }

    @Synchronized override fun setComb(key: String, plan: Plan?) {
        comb = plan?.let { key to it }
        if (source?.key != key) return
        if (!asked || answered != loading) late = true else weave(positionMs() / 1000.0, !_state.value.paused)
    }

    @Synchronized private fun weave(seconds: Double, plays: Boolean) {
        // (another film was asked for meanwhile)
        if (!asked || answered != loading) return
        val plan = plan()
        val p = plan?.at(seconds) ?: Plan.WHOLE
        if (plan?.works == true && (fetch || video.decoder == SURFACE)) {
            // (the filters cannot reach these pictures; mpv goes to this very place again with the decoder that hands them over, so not in the middle of a jump: it would be lost)
            if (_state.value.seeking) late = true
            else if (!fetch) {
                fetch = true
                set("hwdec", memory())
            }
            return
        }
        woven = p
        // (what stands there already for reading from a place stays: the same filters made anew would lose the pictures they hold)
        val moving = plays && combs["vf"] != wishes(plan, p, false)["vf"]
        inPlay = moving && p.beat
        val want = wishes(plan, p, moving)
        for ((k, usual) in COMB) {
            val v = want[k] ?: usual
            if ((combs.put(k, v) ?: usual) != v) set("file-local-options/$k", v)
        }
        show()
    }

    /** It is about to go there. */
    @Synchronized private fun weaveAt(seconds: Double) {
        val p = plan()?.takeIf { it.works }?.at(seconds) ?: return
        if (!fetch && asked && (p != woven || inPlay)) weave(seconds, false)
    }

    /** One kind of picture turns into another while it plays: a little ahead, because what is on its way was filtered already. */
    private fun follow(seconds: Double) {
        val plan = plan() ?: return
        if (plan.parts.size < 2 || !plan.works || fetch || !asked) return
        val s = _state.value
        if (s.paused || s.seeking) return
        val t = seconds + EARLY * maxOf(1f, s.speed)
        if (plan.at(t) != woven) weave(t, true)
    }

    override fun selectSound(id: Int) = set("aid", id.toString())

    override fun selectSubtitles(id: Int?) {
        val t = _state.value.tracks.firstOrNull { it.kind == TrackKind.SUBTITLE && it.id == id }
        look(t)
        if (t?.selected != true || id == null) set("sid", if (id == null) "no" else (id - SUBS).toString())
    }

    /** Who draws what is chosen now. */
    private fun look(t: Track?) {
        val byMpv = t != null && t.codec !in OURS
        if (byMpv != drawn) _cues.update { it + 1 }
        drawn = byMpv
        set("sub-visibility", if (byMpv) "yes" else "no")
        if (t == null) words = ""
    }

    override fun addSubtitles(source: Source, select: Boolean) {
        // (with nothing playing mpv turns the wish down before it opens the file, and its handle would stay open for good)
        if (_state.value.phase != Phase.READY && _state.value.phase != Phase.ENDED) return
        val at = runCatching { address(source) }.getOrElse { log("subtitles: ${it.message}"); return }
        command("sub-add", at.url, if (select) "select" else "auto", source.name)
    }

    /** What mpv says is to be read now; the delay is already in it. */
    override fun cues(ms: Long): List<Cue> {
        val w = words
        return if (w.isBlank() || drawn) emptyList() else listOf(SubText.plain(0, Long.MAX_VALUE, w))
    }

    override fun setPicture(on: Boolean) {
        pictureOn = on
        // (found while there was no picture: the decoder that is made now must hand its pictures over)
        if (on && plan()?.works == true) set("hwdec", memory())
        if (on || hears()) set("vid", if (on) "auto" else "no")
    }

    /** Without sound the picture is all there is: taken away, the file would be over at once. */
    private fun hears() = _state.value.let { s -> s.phase != Phase.OPENING && s.tracks.any { it.kind == TrackKind.AUDIO && it.selected } }

    /** mpv paints for our compositor; it needs no surface. */
    override fun setOutput(surface: Surface?) = Unit

    // ---- what happens ----

    private fun listen() {
        val e = Mpv.Event()
        while (!over) {
            mpv.next(h, if (aim >= 0) 0.05 else 1.0, e)
            runCatching {
                heard(e)
                // (for a moment after a step ahead: did it run to the end? Paused, mpv does not say so by itself)
                if (aim >= 0 && !_state.value.seeking && mineNow) if (System.nanoTime() - landedAt > STEP_NS) aim = -1 else if (atEnd()) ended()
            }.onFailure { log("event ${e.id}: $it") }
            if (e.id == Mpv.SHUTDOWN) return
        }
    }

    /** Only for the file asked for last, and only once mpv has named it. */
    private inline fun change(f: (CoreState) -> CoreState) {
        val n = answered
        val key = source?.key ?: return
        _state.update { if (n == loading && n > 0 && it.key == key) f(it) else it }
    }

    private val mineNow get() = mine && answered == loading

    private fun heard(e: Mpv.Event) {
        when (e.id) {
            Mpv.COMMAND_REPLY -> {
                if (e.request > replied) replied = e.request
                val at = synchronized(asks) { asks.remove(e.request) }
                if (at != null) if (e.has) given[e.number] = at else at.drop()
                if (e.request == loading) {
                    // (the file before is still being closed: until the new one begins nothing that is said is about it)
                    mine = false
                    loaded = false
                    asked = false
                    entry = if (e.has) e.number else -1.0
                    answered = e.request
                    if (e.error < 0) change { it.copy(phase = Phase.FAILED, waiting = false, error = "This file could not be opened.") }
                } else if (e.error < 0) {
                    log("asked for something mpv refused: ${say(e.error)}")
                    if (e.request == seekRequest) landed()
                }
            }
            Mpv.START_FILE -> {
                // (what was replaced before mpv came to it was never opened: let go of it. This one mpv closes by itself)
                given.remove(e.number)
                given.keys.filter { it < e.number }.forEach { given.remove(it)?.drop?.invoke() }
                mine = e.number == entry && answered == loading && loading > 0
                loaded = false
                asked = false
                seen = false
                colours = ""
                painted = 0
                numbered = 0
                undrawn = 0
                undecoded = 0
                tracks = ""
                words = ""
                stands.clear()
                video = Look()
                sound = Hear()
                films++
                onEmpty?.invoke()
            }
            Mpv.FILE_LOADED -> if (mineNow) {
                loaded = true
                for ((n, v) in stands.toMap()) if (n != "eof-reached" && n != "track-list") property(n, v)
                readTracks()
                val s = _state.value
                val nth = wantedSound(s.tracks.filter { it.kind == TrackKind.AUDIO })
                if (nth != null && !nth.selected) selectSound(nth.id)
                if (!pictureOn && _state.value.tracks.any { it.kind == TrackKind.AUDIO }) set("vid", "no")
                change { it.copy(phase = Phase.READY, error = if (picture() == null) "There is no picture in this file." else "") }
            }
            Mpv.SEEK -> places++
            Mpv.PLAYBACK_RESTART -> if (mineNow) {
                if (!asked) {
                    // the first picture and sound are there: everything asked for once, whatever was reported or not
                    asked = true
                    fetch = false
                    for ((n, number) in WATCHED) if (n !in MOMENTARY) {
                        val t = mpv.get(h, n.toByteArray())?.toString(Charsets.UTF_8)
                        property(n, Stand(if (number) t?.toDoubleOrNull() ?: 0.0 else 0.0, t.orEmpty(), t != null).also { stands[n] = it })
                    }
                    seen = true
                    show()
                    // (mpv goes on with the sound alone when it cannot decode the picture)
                    if (pictureOn && picture() == false) change { it.copy(error = "This picture cannot be decoded here.") }
                } else if (fetch && word("hwdec-current").let { it != SURFACE && (it.isNotEmpty() || !pictureOn) }) {
                    fetch = false
                    video.decoder = word("hwdec-current").let { if (it == "no") "" else it }
                    weave(positionMs() / 1000.0, !_state.value.paused)
                }
                // (at the end of a film mpv goes to its last picture by itself, on its own account: that is not where our seek lands)
                if (replied >= seekRequest) landed()
                if (late) {
                    late = false
                    weave(positionMs() / 1000.0, !_state.value.paused)
                }
            }
            Mpv.END_FILE -> if (e.number == entry && e.reason == Mpv.ENDED_BY_ERROR) {
                log("not played: ${say(e.error)}")
                val text = when (e.error) {
                    UNKNOWN_FORMAT -> "This is not a video, or a kind this player does not know."
                    NOTHING_TO_PLAY -> "There is no picture or sound in this file that can be played."
                    else -> "This file could not be opened."
                }
                change { it.copy(phase = Phase.FAILED, waiting = false, seeking = false, error = text) }
            } else if (e.number == entry) mine = false
            Mpv.PROPERTY -> {
                val name = WATCHED.getOrNull((e.request - 1).toInt())?.first ?: return
                val v = Stand(if (e.has) e.number else 0.0, if (e.has) e.words else "", e.has)
                stands[name] = v
                // (what belongs to the file before, or to one still being opened, waits)
                if (mineNow && loaded) property(name, v)
            }
            Mpv.LOG -> {
                val words = e.words.trim()
                log("${e.name?.toString(Charsets.UTF_8)}: $words")
                if ("colours: " in words) colours = words.substringAfter("colours: ")
                // (only a shader that could not be built: "OpenGL error" alone may be about anything, the emulator says it of a mere hint)
                if ("log (status=0)" in words) refused(words)
                // The phone's decoder failed in the middle of a film and mpv takes the next one, which has none of the packets since the last key picture: the picture would
                // stand until the next, while the sound goes on. So once more to this very place. (At a film's start mpv keeps the packets and says this more quietly.)
                if (words.startsWith("Error while decoding frame (hardware")) broke = loading
                if (words.startsWith("Attempting next decoding method") && broke == loading) {
                    broke = -1
                    // (in the middle of a jump: to where it goes)
                    if (mineNow && asked && !fetch && pictureOn) seek(goingTo.takeIf { it >= 0 } ?: positionMs(), SeekTo.EXACT)
                }
            }
        }
    }

    /**
     * The end is reached and the last picture stands. Paused there the film is not over yet: it is when it goes on, and mpv
     * says nothing then, because nothing changes for it.
     */
    private fun ended() {
        val s = _state.value
        if (!mineNow || s.seeking || s.phase != Phase.READY || missed() || s.paused) return
        change { it.copy(phase = Phase.ENDED, waiting = false) }
    }

    /** A step ahead found no keyframe any more and ran to the end: then to the very place that was asked for. */
    private fun missed(): Boolean {
        val a = aim
        aim = -1
        if (a < 0 || a > _state.value.durationMs - 1_000 || System.nanoTime() - landedAt > STEP_NS) return false
        seek(a, SeekTo.EXACT)
        return true
    }

    /** For tests, and for the page with the numbers: any of mpv's own words. Waits for mpv. */
    internal fun option(name: String) = if (over) null else mpv.get(h, name.toByteArray())?.toString(Charsets.UTF_8)

    /** What drawing costs the graphics chip. Waits for the picture's thread: only while a film plays on the screen. */
    internal fun passes(): Passes? = option("vo-passes")?.let(Passes::read)

    /** For tests, while something hangs: what mpv says of itself, and what is waited for here. */
    internal fun forTest() = listOf("volume", "time-pos", "seeking", "eof-reached", "core-idle", "idle-active", "pause", "hwdec-current", "demuxer-cache-idle", "demuxer-cache-time", "audio-pts", "avsync", "estimated-vf-fps", "current-ao", "aid", "vid", "deinterlace", "hr-seek-framedrop", "hr-seek-demuxer-offset", "vf")
        .joinToString(" ") { "$it=${option(it)}" } + " | asked=$seekRequest replied=$replied goingTo=$goingTo aim=$aim mine=$mine answered=$answered loading=$loading"

    internal fun logForTest(level: String) = mpv.logs(h, level.toByteArray())

    private fun atEnd() = mpv.get(h, "eof-reached".toByteArray())?.toString(Charsets.UTF_8) == "yes"

    private fun picture() = picture(mpv.get(h, "track-list".toByteArray())?.toString(Charsets.UTF_8) ?: "[]")

    private fun landed() {
        // (asked for now: the next report of the time is a frame away, and the line would jump back for it)
        mpv.get(h, "time-pos".toByteArray())?.toString(Charsets.UTF_8)?.toDoubleOrNull()?.let { place = Place(it * 1000, System.nanoTime()) }
        goingTo = -1
        change { it.copy(seeking = false, waiting = false) }
        landedAt = System.nanoTime()
        // (paused, the picture is the very one mpv has now)
        behind = if (_state.value.paused) 0.0 else lead
        if (mineNow && atEnd()) ended()
    }

    private fun property(name: String, e: Stand) {
        val n = e.number
        val t = e.text
        when (name) {
            "time-pos" -> if (e.has) {
                place = Place(n * 1000, System.nanoTime())
                follow(n)
            }
            "sub-text/ass" -> words = simple(t)
            "duration" -> change { it.copy(durationMs = (n * 1000).toLong()) }
            // (keep-open: the last frame stays, and this says that the end is reached)
            // (this news may be late, and the film somewhere else by now)
            "eof-reached" -> if (t == "yes" && atEnd()) ended()
            "pause" -> if (t == "no" && atEnd()) ended()
            "seekable" -> change { it.copy(seekable = t != "no") }
            // (before the first picture and sound it waits for those, whatever the card does)
            "paused-for-cache" -> if (mine && asked && _state.value.phase == Phase.READY) change { it.copy(waiting = t == "yes") }
            "track-list" -> if (mine && t != tracks) readTracks(t)
            "chapter-list" -> change { s -> s.copy(chapters = chapters(t)) }
            "metadata/by-key/title" -> change { it.copy(title = t) }
            "frame-drop-count", "decoder-frame-drop-count" -> {
                // (the second only where the decoder has to leave pictures out: films made for Dolby Vision alone, native/patches/mpv-07)
                if (name == "frame-drop-count") undrawn = n.toLong() else undecoded = n.toLong()
                change { it.copy(dropped = undrawn + undecoded) }
            }
            "video-format" -> look { codec = Names.codec(t) }
            "video-params/w" -> look { w = n.toInt() }
            "video-params/h" -> look { this.h = n.toInt() }
            "video-params/aspect" -> look { aspect = n }
            "video-params/rotate" -> look { turn = n.toInt() }
            "video-params/gamma" -> look { gamma = t }
            "container-fps" -> look { fps = n }
            "deinterlace-active" -> look { fields = t == "yes" }
            "hwdec-current" -> look { this.decoder = if (t == "no") "" else t }
            "audio-codec-name" -> hear { codec = Names.codec(t) }
            "audio-params/samplerate" -> hear { rate = n.toInt() }
            "audio-params/channel-count" -> hear { channels = n.toInt() }
            "audio-params/format" -> hear { format = t.removeSuffix("p").replace("s16", "16-bit").replace("s32", "32-bit") }
        }
    }

    private fun Look.whole() = w > 0 && h > 0 && gamma.isNotEmpty() && codec.isNotEmpty()

    /**
     * Before the first picture two things can be wrong: half of it (an upright film would lie down for a moment, and the phone
     * would turn and turn back), and the film before (mpv hands over changed values later than the news of a new file). So it
     * counts when it is whole, and when mpv says the same if asked now.
     */
    private inline fun look(f: Look.() -> Unit) {
        video.f()
        if (!seen) {
            if (!video.whole()) return
            video = now()
            if (!video.whole()) return
        }
        show()
    }

    private fun word(n: String) = mpv.get(h, n.toByteArray())?.toString(Charsets.UTF_8).orEmpty()
    private fun number(n: String) = word(n).toDoubleOrNull() ?: 0.0

    /** The picture's look as mpv says it now (it is waited for). */
    private fun now() = Look().apply {
        codec = Names.codec(word("video-format"))
        w = number("video-params/w").toInt()
        h = number("video-params/h").toInt()
        aspect = number("video-params/aspect")
        turn = number("video-params/rotate").toInt()
        gamma = word("video-params/gamma")
        fps = number("container-fps")
        fields = word("deinterlace-active") == "yes"
        decoder = word("hwdec-current").let { if (it == "no") "" else it }
        dolby = dolby(tracks)
    }

    private fun show() {
        val v = video
        if (v.w <= 0 || v.h <= 0) return
        val a = (if (v.aspect > 0.01) v.aspect else v.w.toDouble() / v.h).let { if (v.turn % 180 != 0) 1 / it else it }
        val hdr = when (v.gamma) { "pq" -> Hdr.PQ; "hlg" -> Hdr.HLG; else -> Hdr.NONE }
        val plan = plan()?.takeIf { it.works && !fetch && asked }
        // (some files count their fields: twice as many as there are frames)
        val fps = if (plan != null && plan.fps > 0) plan.fps else v.fps
        val note = if (plan != null) plan.words(woven) else if (v.fields) "comb lines removed" else ""
        val pictures = if (plan != null) plan.pictures(woven) else if (v.fields) 2f else 1f
        // (asked for in the very moment the state changes: the picture's thread says it too, in [paint])
        change { it.copy(video = VideoInfo(v.codec, v.w, v.h, kotlin.math.round(a * 1e5).toFloat() / 1e5f, fps.toFloat(), hdr, v.decoder.ifEmpty { "software" }, v.decoder.isNotEmpty(), note, pictures = pictures, dolby = v.dolby, wrongColours = numbered < 0)) }
    }

    private inline fun hear(f: Hear.() -> Unit) {
        sound.f()
        val a = sound
        if (a.rate > 0 && a.channels > 0 && a.codec.isNotEmpty() && a.format.isNotEmpty()) change { it.copy(audio = AudioInfo(a.codec, a.rate, a.channels, "mpv", a.format)) }
    }

    /** Waits for mpv for a moment (this is the event thread, which nothing waits for). */
    private fun readTracks(t: String = mpv.get(h, "track-list".toByteArray())?.toString(Charsets.UTF_8).orEmpty()) {
        tracks = t
        video.dolby = dolby(t)
        val list = tracks(t)
        val sounds = list.filter { it.kind == TrackKind.AUDIO }
        change { it.copy(tracks = list, soundNote = if (sounds.isNotEmpty() && sounds.none { s -> s.playable }) "The sound in this file cannot be played." else "") }
        look(list.firstOrNull { it.kind == TrackKind.SUBTITLE && it.selected })
    }

    // ---- the picture (the compositor's thread) ----

    override fun open(floats: Boolean, computes: Boolean): Boolean {
        // (without floats mpv keeps ten bits, and then nothing in linear light, which would show as steps in dark scenes)
        tenBits = !floats
        // (the shaders keep numbers below zero between their steps: they need the floats)
        clarities = Clarity.entries.filter { it.level < 2 || floats && (computes || it != Clarity.DETAIL) && shaders(it) != null }.toSet()
        if (look !in clarities) look = Clarity.ORIGINAL
        draw()
        onClarities?.invoke()
        val r = mpv.renderOpen(h)
        if (r < 0) log("no drawing: ${say(r)}")
        else synchronized(this) {
            canDraw = true
            held?.let { (n, at) -> give(n, at) }
            held = null
        }
        return r >= 0
    }

    @Synchronized override fun holdOn() { canDraw = false }

    override fun fresh() = !over && mpv.renderUpdate(h)
    @Volatile private var films = 0
    @Volatile private var places = 0
    @Volatile private var relook = false

    override fun timing(): Painter.Timing {
        val t = mpv.renderTime(h)
        return Painter.Timing(maxOf(0, t), t < 0, films, places, relook, mpv.renderSecond(h).takeIf { !it.isNaN() } ?: (place.ms / 1000))
    }

    override fun skip() {
        mpv.renderSkip(h)
        mpv.renderShown(h)
    }

    override fun paint(fbo: Int, w: Int, h: Int, tenBits: Boolean) {
        relook = false
        val r = mpv.render(this.h, fbo, w, h, if (tenBits) GL_RGB10_A2 else GL_RGBA8)
        if (r < 0) return log("not painted: ${say(r)}")
        val n = mpv.renderDolby(this.h)
        if (n == numbered) return
        numbered = n
        change { it.copy(video = it.video?.copy(wrongColours = numbered < 0)) }
    }

    /** The picture on the screen: 1 made for Dolby Vision alone and drawn with its numbers, -1 drawn without them, 0 any other. */
    @Volatile internal var numbered = 0
        private set

    @Volatile private var painted = 0L

    override fun shown() {
        mpv.renderShown(h)
        if (++painted % 24 == 0L) change { it.copy(shown = painted) }
    }
    override fun close() {
        synchronized(this) { canDraw = false }
        mpv.renderClose(h)
    }

    companion object {
        private const val FIRST_REQUEST = 1000L
        /** So long after a step ahead the end of the film means that the step found nothing to land on. */
        private const val STEP_NS = 1_500_000_000L
        private const val NOTHING_TO_PLAY = -16
        private const val UNKNOWN_FORMAT = -17
        private const val GL_RGBA8 = 0x8058
        private const val GL_RGB10_A2 = 0x8059
        /** mpv counts sound and subtitles apart from one each; the app wants every number once. */
        private const val SUBS = 3000

        /** Plain-text kinds, drawn by us. */
        private val OURS = setOf("SRT", "WebVTT", "Text")

        private val USUAL = listOf(
            "vo" to "libmpv", "config" to "no", "terminal" to "no", "osd-level" to "0", "input-default-bindings" to "no", "input-vo-keyboard" to "no",
            // the last frame stays at the end; pausing is ours alone
            "idle" to "yes", "keep-open" to "yes", "keep-open-pause" to "no",
            // what lies beside a file is found by the app, which may read more places than mpv
            "sub-auto" to "no", "audio-file-auto" to "no", "cover-art-auto" to "no", "autoload-files" to "no",
            // every film gets an output for its own bits and is heard to its end (mpv would keep the one before open, and cut)
            "gapless-audio" to "no",
            // the frame we give it has the picture's own shape
            "keepaspect" to "no", "sub-visibility" to "no",
            // old television recordings: the comb lines go (the phone's own decoder does not say that a film has them)
            "deinterlace" to "auto",
            // a phone's memory
            "demuxer-max-bytes" to "64MiB", "demuxer-max-back-bytes" to "24MiB",
        )

        private val TEN_BITS = listOf("fbo-format" to "rgb10_a2", "linear-downscaling" to "no", "sigmoid-upscaling" to "no")

        /** What mpv's own "fast" profile changes, as far as a phone feels it. */
        private val EASY = listOf(
            "scale" to "bilinear", "dscale" to "bilinear", "cscale" to "bilinear", "dither" to "no", "correct-downscaling" to "no", "linear-downscaling" to "no",
            "sigmoid-upscaling" to "no", "hdr-compute-peak" to "no", "allow-delayed-peak-detect" to "yes",
        )

        private const val SHADERS = "glsl-shaders"

        /** What [weave] sets, and as it is without. */
        private val COMB = mapOf("deinterlace" to "auto", "vf" to "", "hr-seek-framedrop" to "yes", "hr-seek-demuxer-offset" to "0")
        /** mpv's name for the phone's decoder whose pictures never pass through memory. */
        private const val SURFACE = "mediacodec"
        /** Seconds. */
        private const val EARLY = 0.15

        /**
         * The desktop player's "Clean" (its threshold and grain in mpv's own measure), without its enlarging filter: that one
         * (ewa_lanczossharp) reads the picture at places so exact that some graphics miss them, and a fine grid shows. mpv's own
         * looks the same on a phone and costs less. [Clarity.DETAIL] and [Clarity.DRAWN] stand on this.
         */
        private val CLEAN = listOf("deband" to "yes", "deband-iterations" to "2", "deband-threshold" to "65.536", "deband-range" to "16", "deband-grain" to "32.768")

        /** Everything we hear about: its name, and whether it is a number. */
        private val WATCHED = listOf(
            "time-pos" to true, "duration" to true, "eof-reached" to false, "pause" to false, "seekable" to false, "paused-for-cache" to false, "track-list" to false, "chapter-list" to false,
            "metadata/by-key/title" to false, "frame-drop-count" to true, "decoder-frame-drop-count" to true, "video-format" to false, "video-params/w" to true, "video-params/h" to true,
            "video-params/aspect" to true, "video-params/rotate" to true, "video-params/gamma" to false, "container-fps" to true, "hwdec-current" to false, "deinterlace-active" to false,
            "audio-codec-name" to false, "audio-params/samplerate" to true, "audio-params/channel-count" to true, "audio-params/format" to false, "sub-text/ass" to false,
        )

        private val MOMENTARY = setOf("time-pos", "pause", "eof-reached", "paused-for-cache", "sub-text/ass", "frame-drop-count", "decoder-frame-drop-count")

        internal fun chapters(json: String): List<Chapter> = Json.rows(json).mapNotNull { m -> (m["time"] as? Double)?.let { Chapter((it * 1000).toLong(), m["title"] as? String ?: "") } }.takeIf { it.size > 1 } ?: emptyList()

        internal fun tracks(json: String): List<Track> = Json.rows(json).mapNotNull { m ->
            val kind = when (m["type"]) { "audio" -> TrackKind.AUDIO; "sub" -> TrackKind.SUBTITLE; else -> return@mapNotNull null }
            val id = (m["id"] as? Double)?.toInt() ?: return@mapNotNull null
            val title = m["title"] as? String ?: ""
            // (added with their file's name as their title)
            val beside = if (m["external"] == true) title.ifEmpty { "Subtitles" } else null
            Track(
                if (kind == TrackKind.SUBTITLE) SUBS + id else id, kind, codec(m["codec"] as? String ?: ""), Names.language(m["lang"] as? String), if (beside != null) beside else title,
                selected = m["selected"] == true, file = beside, default = m["default"] == true, forced = m["forced"] == true,
            )
        }

        /** Is there a picture in it (null: none), and is it shown? */
        internal fun picture(json: String): Boolean? = Json.rows(json).filter { it["type"] == "video" }.ifEmpty { null }?.any { it["selected"] == true }

        /** The profile, when the picture is made for Dolby Vision alone; else 0, also for the kinds that hold an ordinary picture. (From the file's own list, so also while the picture rests because the screen is off.) */
        internal fun dolby(json: String): Int = Json.rows(json).filter { it["type"] == "video" }.let { v -> v.firstOrNull { it["selected"] == true } ?: v.firstOrNull() }
            ?.takeIf { it["dolby-vision-alone"] == true }?.let { (it["dolby-vision-profile"] as? Double)?.toInt() } ?: 0

        /** mpv hands plain subtitles over in ASS writing; back to the few marks [SubText.plain] knows. */
        internal fun simple(ass: String) = ass.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", "\u00A0")
            .replace(Regex("""\{[^{}]*\\([ib])([01])[^{}]*\}""")) { m -> "<" + (if (m.groupValues[2] == "0") "/" else "") + m.groupValues[1] + ">" }

        /** FFmpeg's names as people know them. */
        internal fun codec(id: String) = when (id) {
            "text" -> "SRT"
            "dvb_subtitle" -> "DVB"
            else -> Names.codec(id)
        }
    }
}
