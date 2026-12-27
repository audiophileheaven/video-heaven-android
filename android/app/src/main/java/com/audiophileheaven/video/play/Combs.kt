// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import android.app.Application
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.core.comb.Found
import com.audiophileheaven.video.core.comb.Part
import com.audiophileheaven.video.core.comb.Plan
import com.audiophileheaven.video.core.comb.Reader
import com.audiophileheaven.video.core.comb.Weave
import com.audiophileheaven.video.lib.Seen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** What the viewer wants done about comb lines. */
enum class Deinterlacing(val word: String) { AUTOMATIC("Automatic"), OFF("Off"), TELEVISION("Television"), FILM("Film") }

/**
 * Comb lines: whether a video is interlaced is found out beside the film, by a few of its pictures, and never believed from its marks alone; then the core
 * is told what to do ([Plan]). An ordinary film is left as it is, to the last bit: nothing begins before its first picture is on the screen, and what is looked
 * at then is looked at once, with little of the processor, and kept.
 */
class Combs(private val app: Application, private val player: Player, private val scope: CoroutineScope) {
    /** What the page shows. [found]: what the pictures said, also where nothing is done about it. [usual]: chosen for all videos, not for this one. */
    data class Now(val choice: Deinterlacing, val plan: Plan?, val looking: Boolean, val found: Found? = null, val usual: Boolean = true)

    private val _now = MutableStateFlow(Now(Deinterlacing.AUTOMATIC, null, false))
    val now: StateFlow<Now> = _now

    private val store get() = player.store
    /** What this run knows, also of films that were not looked at to their end. */
    private val known = HashMap<String, Found>()
    private var look: Look? = null
    /** Of films like this one the phone does not manage all of it ([Kind.word]). */
    private val late = ArrayList<Kind>()

    private fun own(key: String): Deinterlacing? = store.get(key)?.comb?.let { Deinterlacing.entries.getOrNull(it - 1) }
    private val forAll get() = if (player.settings.value.combLines) Deinterlacing.AUTOMATIC else Deinterlacing.OFF
    fun choice(key: String) = own(key) ?: forAll

    /** For a file that is about to be opened: what is known of it from another time. */
    fun plan(s: Source): Plan? {
        if (look?.key != s.key) closed()
        // (another file under the same name, as far as its size tells; the date is looked at beside the film)
        val seen = store.seen(s.key)?.takeIf { s.size <= 0 || it.size == s.size }
        if (seen != null) Found.read(seen.found)?.let { known.putIfAbsent(s.key, it) }
        return plan(s.key)
    }

    private fun plan(key: String): Plan? {
        val s = player.core.state.value.takeIf { it.key == key }
        return plan(choice(key), store.get(key)?.combTop ?: -1, known[key], s?.video?.fps ?: 0f, s?.video?.height ?: 0, Pace.kind(s ?: CoreState())?.let { late.has(it) } == true)
    }

    /** The choice is there where it can mean something: no video of more lines is interlaced. */
    fun offered(v: com.audiophileheaven.video.core.VideoInfo?) = v != null && v.height in 1..Reader.TALLEST && Reader.there

    /** From every news of the core: has the file been seen, and is it time to look at it? */
    fun heard(s: CoreState, source: Source) {
        val v = s.video ?: return
        // (its first picture first)
        if (s.phase != Phase.READY || s.waiting && look?.key != s.key) return
        if (s.key != shownFor) {
            shownFor = s.key
            tell()
        }
        if (look?.key == s.key || v.height > Reader.TALLEST || choice(s.key) == Deinterlacing.OFF || !Reader.there) return
        look?.end()
        look = Look(source, player.core.positionMs() / 1000.0, v.fps).also { it.begin() }
    }

    private var shownFor = ""

    fun closed() {
        look?.end()
        look = null
        shownFor = ""
    }

    /** The core and the page hear what is known now. */
    private fun tell() {
        val key = player.playing.value.item?.source?.key ?: return
        val p = plan(key)
        // (still looking also before it has begun: "could not be looked at" is said only after it was tried)
        _now.value = Now(choice(key), p, look?.let { it.key == key && it.over } != true, known[key], own(key) == null)
        player.core.setComb(key, p)
    }

    /** Chosen by hand: it stays with this file. The same once more is another try with all of it. */
    fun pick(d: Deinterlacing) {
        val key = player.playing.value.item?.source?.key ?: return
        Pace.kind(player.core.state.value)?.let { k -> late.removeAll { it.like(k) } }
        keepLate()
        store.update(key) { it.copy(comb = if (d == forAll) 0 else d.ordinal + 1, combTop = -1) }
        again()
        player.say("Deinterlacing: " + said(_now.value, player.core.positionMs() / 1000.0))
    }

    /** The choice may be another one now, also the one for all videos. */
    fun again() {
        val item = player.playing.value.item ?: return
        if (choice(item.source.key) != Deinterlacing.OFF) heard(player.core.state.value, item.source)
        else if (own(item.source.key) == null) {
            look?.end()
            look = null
        }
        tell()
    }

    /** The other lines first: movement shook. */
    fun swap() {
        val key = player.playing.value.item?.source?.key ?: return
        // (while the next film opens the page still shows the one before)
        if (player.core.state.value.let { it.key != key || it.video == null }) return
        val top = _now.value.plan?.parts?.firstOrNull { it.weave != Weave.WHOLE }?.top ?: return
        store.update(key) { it.copy(combTop = if (top) 0 else 1) }
        tell()
    }

    /** Pictures get lost, and this asks for more than one picture for a frame, or puts halves together: from now on the lighter way. False when it is light already. */
    fun lighter(): Boolean {
        val plan = _now.value.plan ?: return false
        val here = plan.at(player.core.positionMs() / 1000.0)
        if (plan.light || here.weave == Weave.WHOLE || player.core.state.value.key != player.playing.value.item?.source?.key) return false
        val kind = Pace.kind(player.core.state.value) ?: return false
        late += kind
        keepLate()
        tell()
        player.say(tooMuch(plan, here))
        return true
    }

    /** Something is done to the pictures now. */
    val works get() = _now.value.plan?.at(player.core.positionMs() / 1000.0)?.weave.let { it != null && it != Weave.WHOLE }

    /** For the emulator tests. */
    fun forTest() = _now.value.let { n -> "comb=${n.choice}/${n.plan?.at(player.core.positionMs() / 1000.0)?.let { "${it.weave}${if (it.beat) "+beat" else ""}/${if (it.top) "top" else "bottom"}" }}/${n.plan?.parts?.size}${if (n.plan?.light == true) "/light" else ""}${if (n.looking) "/looking" else ""} says2=${player.core.state.value.video?.note?.replace(' ', '_')}" }

    private fun keepLate() = player.settings.change { it.copy(tooWoven = late.map { k -> k.word(0) }.toSet()) }

    init {
        late += player.settings.value.tooWoven.mapNotNull { kindOf(it)?.first }
    }

    // ---- looking ----

    /** One file, on threads of its own: the beginning at once where it can be interlaced by its rate, the rest slowly and in nobody's way. */
    private inner class Look(private val source: Source, private val start: Double, private val fps: Float) {
        val key = source.key
        @Volatile var over = false
            private set
        @Volatile private var ended = false
        private val reader = Reader()
        private val lock = Any()
        private var h = 0L

        fun end() {
            ended = true
            synchronized(lock) { if (h != 0L) reader.stop(h) }
        }

        fun begin() = Thread({
            // (a film of 24 is not television's: it is looked at later)
            val soon = fps <= 0 || fps in 24.5f..31f
            runCatching { all(soon) }.onFailure { Log.w(TAG, "not looked at: $it") }
            synchronized(lock) {
                if (h != 0L) reader.free(h)
                h = 0
            }
            over = true
            scope.launch { if (look === this@Look) tell() }
        }, "ahv-comb").apply { isDaemon = true }.start()

        private fun all(soon: Boolean) {
            Process.setThreadPriority(if (soon) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_BACKGROUND)
            val file = source.path?.let(::File)?.takeIf { it.exists() }
            val date = file?.lastModified() ?: 0
            val size = file?.length() ?: source.size
            val kept = store.seen(key)
            if (kept != null && (kept.size != size && size > 0 || kept.date != date)) {
                store.setSeen(key, null)
                scope.launch { known.remove(key); if (look === this@Look) tell() }
            } else if (kept?.all == true) {
                Found.read(kept.found)?.let { scope.launch { news(it) } }
                return
            }
            if (!soon) rest(LATER)
            if (ended) return
            val fd = app.contentResolver.openFileDescriptor(source.uri, "r") ?: return
            // (what comes piece by piece cannot be read twice)
            if (fd.statSize < 0) return fd.close()
            synchronized(lock) { h = reader.make() }
            val t0 = SystemClock.elapsedRealtime()
            val why = reader.open(h, fd.detachFd(), start, Reader.TALLEST)
            if (why != 0) return
            if (reader.threads(h, if (soon) 2 else 1) != 0) return
            var n = 0
            while (!ended) {
                val t = SystemClock.elapsedRealtime()
                val more = reader.look(h)
                val took = SystemClock.elapsedRealtime() - t
                val f = if (more >= 0) Found.read(reader.told(h).toString(Charsets.UTF_8)) else null
                if (f != null) scope.launch { news(f) }
                if (f != null && (more == 0 || n == 0)) store.setSeen(key, Seen(size, date, f.write(), more == 0))
                if (n++ == 0 || more <= 0) Log.i(TAG, "comb lines: ${f?.write() ?: "left"} after $n, ${SystemClock.elapsedRealtime() - t0} ms")
                if (more <= 0) return
                if (n == 1 && soon) {
                    // the rest of it is for later: the film has begun, and is seen rightly where it began
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    reader.threads(h, 1)
                    rest(LATER)
                }
                // (a tenth of one core: an ordinary film must lose nothing to this. A quarter where lines were found, because the places where one kind turns into another are only guessed
                //  until it is through, and for the second look at one that may be television: its beginning may have stood still. None of it while the phone is warm or saves its battery)
                rest(took * if (soon && n == 1 || f?.parts?.any { it.weave != Weave.WHOLE } == true) 3 else 9)
                while (!ended && player.sparing) rest(5_000)
            }
        }

        private fun rest(ms: Long) {
            val until = SystemClock.elapsedRealtime() + ms
            while (!ended && SystemClock.elapsedRealtime() < until) Thread.sleep(minOf(100, (until - SystemClock.elapsedRealtime()).coerceAtLeast(1)))
        }

        private fun news(f: Found) {
            if (look !== this || known[key] == f) return
            known[key] = f
            tell()
        }
    }

    companion object {
        private const val TAG = "ahv-comb"
        /** The film begins in peace. */
        private const val LATER = 3_000L

        /**
         * What is done with a file: the choice, which lines come first if the viewer said so (1 the upper, 0 the lower), what is known of it so far, and what the
         * player sees of it. The desktop's rule (its `comb.rs`). Null: nobody knows anything, it plays by its own marks.
         */
        fun plan(choice: Deinterlacing, top: Int, found: Found?, fps: Float, lines: Int, light: Boolean): Plan? {
            if (choice == Deinterlacing.OFF) return Plan(listOf(Plan.WHOLE), quiet = true)
            if (choice == Deinterlacing.AUTOMATIC && found == null) return null
            val rate = found?.fps?.takeIf { it > 0 } ?: fps.toDouble()
            // (nobody says: a television picture of 480 lines begins with the lower ones, nearly every other with the upper)
            val told = found?.parts?.firstOrNull { it.weave != Weave.WHOLE }?.top
            val first = if (top >= 0) top == 1 else told ?: found?.marked ?: (lines !in 470..490)
            val parts = when (choice) {
                Deinterlacing.TELEVISION -> listOf(Part(0.0, Weave.TELEVISION, first))
                // (30 frames a second hold 24 pictures; at 25 none is there twice)
                Deinterlacing.FILM -> {
                    val beats = found?.parts.orEmpty().filter { it.weave == Weave.FILM }
                    listOf(Part(0.0, Weave.FILM, first, if (beats.isEmpty()) rate in 29.0..31.0 else beats.any { it.beat }))
                }
                else -> found!!.parts
            }
            return Plan(parts, rate, found?.format.orEmpty(), light, quiet = found?.marked != null)
        }

        /** Said once when a choice was made. */
        fun said(n: Now, at: Double): String {
            val p = n.plan
            val here = p?.at(at)
            return when {
                n.choice == Deinterlacing.OFF -> "off"
                p == null || n.looking && !p.works -> "automatic"
                here == null || here.weave == Weave.WHOLE -> "automatic, nothing to do here"
                else -> p.words(here)
            }
        }

        fun tooMuch(plan: Plan, here: Part): String {
            val f = Math.round(plan.fps)
            return if (here.weave == Weave.TELEVISION && f > 0) "${f * 2} pictures a second are too much for this phone: now $f" else "Putting this film together is too much for this phone: now the lighter way"
        }

        /** The note under the choice. */
        fun line(n: Now, at: Double): String {
            val p = n.plan
            val here = p?.at(at)
            val f = Math.round(p?.fps ?: 0.0).toInt()
            val lines = n.found?.parts.orEmpty().any { it.weave != Weave.WHOLE }
            return when {
                n.choice == Deinterlacing.OFF -> if (lines) OFF_LINES else if (n.usual) OFF_ALL else OFF
                p == null -> if (n.looking) LOOKING else UNREAD
                here == null || !p.works -> if (n.looking && n.found == null) LOOKING else NOTHING
                p.light -> light(n.choice, f)
                n.choice == Deinterlacing.AUTOMATIC -> {
                    // (one video may be put together of several kinds)
                    val kinds = p.parts.map { it.weave }.distinct().filter { it != Weave.WHOLE }
                    if (p.parts.size > 1) mixed(kinds, here, f) else "Found: " + does(here, f) + "."
                }
                else -> does(here, f).replaceFirstChar { it.uppercase() } + SHAKES
            }
        }

        private const val LOOKING = "Looking at a few of its pictures for comb lines."
        private const val NOTHING = "Nothing to do: this video has no comb lines."
        private const val UNREAD = "Its pictures could not be looked at. It is shown as the file says."
        private const val OFF = "Off: shown as the file has it."
        private const val OFF_ALL = "Off for all videos, in Settings. A choice here is for this one."
        private const val OFF_LINES = "Off, though this video has comb lines. Automatic takes them out."
        private const val SHAKES = ". Movement shakes? Swap the lines."

        private fun does(p: Part, f: Int): String = when {
            p.weave == Weave.WHOLE -> "no comb lines"
            f == 0 -> if (p.weave == Weave.TELEVISION) "television, two pictures for each frame" else "film, its halves put together again"
            p.weave == Weave.TELEVISION -> "television, $f frames shown as ${f * 2} pictures"
            p.beat -> "film, $f frames shown as ${Math.round(f * 0.8)} pictures"
            else -> "film, its halves put together again"
        }

        private fun light(c: Deinterlacing, f: Int) = "Too much for this phone: ${if (f > 0) "$f pictures" else "one picture for each frame"}, still without comb lines. Tap ${c.word} to try again."

        private fun mixed(kinds: List<Weave>, here: Part, f: Int): String {
            val name = { w: Weave -> if (w == Weave.FILM) "film" else "television" }
            return "Partly ${kinds.joinToString(", partly ", transform = name)}. Now ${does(here, f)}."
        }

        /** Every note there can be, as long as it gets: the page keeps room for the longest, so nothing in it moves when the words change. */
        val notes: List<String> = listOf(LOOKING, NOTHING, UNREAD, OFF, OFF_ALL, OFF_LINES, light(Deinterlacing.AUTOMATIC, 30), light(Deinterlacing.TELEVISION, 30), light(Deinterlacing.TELEVISION, 0)) +
            Part(0.0, Weave.TELEVISION).let { tv -> Part(0.0, Weave.FILM, beat = true).let { film -> listOf(mixed(listOf(Weave.FILM, Weave.TELEVISION), tv, 30), does(tv, 30) + SHAKES, does(film, 30) + SHAKES, does(film.copy(beat = false), 30) + SHAKES) } }
    }
}
