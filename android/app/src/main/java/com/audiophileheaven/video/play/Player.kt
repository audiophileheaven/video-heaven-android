// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.dec
import com.audiophileheaven.video.core.Said
import com.audiophileheaven.video.core.Lang
import com.audiophileheaven.video.lib.Language
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Painter
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.core.Track
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.core.VideoCore
import com.audiophileheaven.video.core.droid.Decoders
import com.audiophileheaven.video.core.droid.DroidCore
import com.audiophileheaven.video.core.mpv.mpvCore
import com.audiophileheaven.video.gl.Compositor
import com.audiophileheaven.video.lib.Delay
import com.audiophileheaven.video.lib.Habit
import com.audiophileheaven.video.lib.Library
import com.audiophileheaven.video.lib.Names
import com.audiophileheaven.video.lib.Store
import com.audiophileheaven.video.lib.Thumbs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** One row of what plays next. */
data class Item(val source: Source, val title: String, val durationMs: Long = 0)

data class Playing(val items: List<Item> = emptyList(), val index: Int = -1, val folder: String = "", val outside: Boolean = false) {
    val item get() = items.getOrNull(index)
}

/** Words shown for a moment, a [Said] most of the time; [n] tells two of the same apart. */
data class Toast(val text: Any, val n: Int)

/** The app's one player: what plays, what is remembered, and everything that may happen to it. Main thread only. */
class Player(private val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = Settings(app)
    /** The language all of it speaks. (Before everything else: the others may have something to say already.) */
    val language = Language(app, { settings.value.language }, { l -> settings.change { it.copy(language = l) } })
    val store = Store(app)
    val library = Library(app, scope) { settings.value.trees }
    val thumbs = Thumbs(app)
    /** Android's own decoders: what plays when mpv is not in this build, or cannot draw on this phone. */
    private val ownDecoders by lazy { DroidCore(app) }
    /** mpv, when this build holds it and it starts here. */
    private val mpv by lazy { mpvCore(app) }
    val hasMpv get() = mpv != null
    /** The film on the screen has no sound that plays: none in the file, or none chosen. */
    val silent get() = core.state.value.let { s -> (s.phase == Phase.READY || s.phase == Phase.ENDED) && s.tracks.none { it.kind == TrackKind.AUDIO && it.selected } }
    private val cores = MutableStateFlow(if (settings.value.engine != Engine.PHONE) mpv ?: ownDecoders else ownDecoders)
    var core: VideoCore by mutableStateOf(cores.value)
        private set
    /** What the core says, whichever core it is by then. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val states: Flow<CoreState> = cores.flatMapLatest { it.state }
    val outputs = Outputs(app)

    private val _playing = MutableStateFlow(Playing())
    val playing: StateFlow<Playing> = _playing
    private val _toast = MutableStateFlow<Toast?>(null)
    val toast: StateFlow<Toast?> = _toast
    /** Where a file was taken up again; -1 when it began at its start. */
    private val _resumed = MutableStateFlow(-1L)
    val resumed: StateFlow<Long> = _resumed

    /** Null when the phone's graphics refused: then the decoder draws straight to the screen. */
    val compositor = MutableStateFlow<Compositor?>(null)
    @Volatile var graphicsNote = ""
        private set

    /** The list before it was shuffled. */
    private var ordered: List<Item>? = null
    private var chosenFor = ""
    private var savedAt = 0L
    val part = Part(this, scope)
    val sleep = Sleep(this, scope)
    val focus = Focus(app, this)
    val session = Session(app, this)
    /** A film's sound past Android, to a USB DAC. */
    val own = OwnDriver(app, this, scope)
    val keep = Keep(app, this, scope)
    val shortcuts = Shortcuts(app, this, scope)
    /** Interlaced videos: found by their pictures, or as the viewer says. */
    val combs = Combs(app, this, scope)
    /** What playing costs on this phone, for the hidden page. */
    val numbers = Numbers(app, this, scope)

    init {
        compositor.value = Compositor({ s -> scope.launch { decoded = s; if (compositor.value != null) core.setOutput(s) } }, { why -> scope.launch { withoutGraphics(why) } })
        // (the pictures go through the engine: mpv hands them over earlier, and the sound waits for them)
        compositor.value?.onTry = { firstTry.begins() }
        compositor.value?.lookedAt = settings.value.motionLooked.startsWith("$HERE|")
        compositor.value?.onSmooth = { on -> scope.launch { mpv?.setLead(if (on) com.audiophileheaven.video.gl.Motion.LEAD else 0.0); move() } }
        wire()
        Decoders.prefer = settings.value.decoder
        scope.launch { states.collect(::onState) }
        scope.launch {
            settings.now.map { it.decoder }.distinctUntilChanged().drop(1).collect {
                Decoders.prefer = it
                // (the file goes on where it was, with the decoder now wanted)
                reload()
            }
        }
        scope.launch {
            settings.now.map { it.engine }.distinctUntilChanged().drop(1).collect {
                heavy.clear()
                only.clear()
                gentle.clear()
                gentleFor = ""
                onlyFile = ""
                change(wanted(), "chosen in the settings")
            }
        }
        scope.launch {
            while (true) {
                delay(1_000)
                val now = SystemClock.elapsedRealtime()
                // (what the controls take from it is no word about the film: it is not judged while they show)
                if (compositor.value?.let { it.glassUp && !it.asBefore } == true) pace.again(now)
                if (visible && glazed.late(core.state.value, compositor.value?.glassUp == true, now)) plainGlass()
                // (two fields for one frame are the processor's work: told sooner than the rest, the picture stands otherwise)
                if (visible && (combs.works && woven.late(core.state.value, now) || pace.late(core.state.value, now))) lighter()
                if (!own.ours && level.share == 0f) level.now()
                keepLevels()
            }
        }
        own.begin()
        scope.launch { settings.now.map { it.ownDriver }.distinctUntilChanged().drop(1).collect { own.chosen() } }
        scope.launch {
            while (true) {
                delay(250)
                if (_playing.value.item != null) reach()
            }
        }
        scope.launch { settings.now.map { it.subSize }.distinctUntilChanged().collect { core.setSubtitleSize(it) } }
        scope.launch { outputs.now.collect { core.setSoundDelay(store.outputDelay(it.key)) } }
        scope.launch {
            while (true) {
                delay(5_000)
                if (!core.state.value.paused) remember()
            }
        }
    }

    // ---- a card or a stick is taken out ----

    /** Android ends an app that still holds a file on a card that leaves: so the file is let go the moment it is announced. */
    private val leaving = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val card = i?.data?.path?.trimEnd('/') ?: return
            val path = _playing.value.item?.source?.path ?: return
            if (!path.startsWith("$card/")) return
            close()
            android.widget.Toast.makeText(app, "The card with this video was taken out", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    init {
        androidx.core.content.ContextCompat.registerReceiver(
            app, leaving, IntentFilter(Intent.ACTION_MEDIA_EJECT).apply { addAction(Intent.ACTION_MEDIA_BAD_REMOVAL); addDataScheme("file") },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // ---- the screen's surface when our own graphics are not there ----

    private var plain: Surface? = null
    /** Our graphics' texture, where a decoder's pictures go. */
    private var decoded: Surface? = null

    /** The core and the drawing find each other. */
    private fun wire() {
        val c = core
        // (the last frame of the file before leaves exactly between two files)
        c.onEmpty = { compositor.value?.clear() }
        c.onClarities = { scope.launch { if (core === c) adjust() } }
        if (c is Painter) {
            // (it may still have the drawing it is about to lose: files wait until it has the new one)
            c.holdOn()
            compositor.value?.setPainter(c) {
                scope.launch {
                    cannotDraw = true
                    change(ownDecoders, "mpv cannot draw on this phone")
                }
            }
        } else {
            compositor.value?.setPainter(null)
            c.setOutput(if (compositor.value != null) decoded else plain)
        }
    }

    /** Another core takes over where the film is. */
    private fun change(to: VideoCore, why: String) {
        val from = core
        if (from === to) return
        Log.w(TAG, "from ${from.name} to ${to.name}: $why")
        numbers.note(from.state.value.key, from.name, "from ${from.name} to ${to.name}: $why")
        val at = from.positionMs()
        val play = !from.state.value.paused
        val speed = from.state.value.speed
        from.onEmpty = null
        from.onClarities = null
        from.stop()
        from.soundToOwn(false)
        core = to
        cores.value = to
        wire()
        // (the app may be away: then only the sound is wanted)
        to.setPicture(visible)
        gain()
        to.setSpeed(speed)
        adjust()
        to.setClarity(_clarity.value.look)
        to.setSubtitleSize(settings.value.subSize)
        to.setSoundDelay(store.outputDelay(outputs.now.value.key))
        val it = _playing.value.item
        // (to a core that does not know our driver: only once Android has the DAC again. Also with no film open: the DAC may still be ours from the last one)
        val wait = own.coreChanges(to.takesOwnSound, play && it != null)
        own.look()
        if (it == null) return
        chosenFor = ""
        gentleFor = ""
        openedAt = at
        to.setComb(it.source.key, combs.plan(it.source))
        to.load(it.source, at, play && !wait, soundFor(it.source))
        part.again()
    }

    private val pace = Pace()
    private val woven = Pace(2_000, 2_000)
    private val glazed = Glazed()

    /** The controls cost the film pictures: their glass is a plain plate from now on, until the next film. False when it is already. */
    private fun plainGlass(): Boolean {
        val c = compositor.value ?: return false
        if (c.plain || !c.glassUp || c.asBefore) return false
        c.plain = true
        numbers.note(core.state.value.key, core.name, "pictures get lost while the controls show: their glass is plain now")
        pace.again(SystemClock.elapsedRealtime())
        return true
    }

    /** Kinds of files mpv could not keep up with on this phone; they begin with Android's own core. */
    private val heavy = HashSet<Kind>()
    /** mpv is here and gets nothing to draw with. */
    private var cannotDraw = false

    private fun wanted(): VideoCore = (if (settings.value.engine != Engine.PHONE && compositor.value != null && !cannotDraw) mpv else null) ?: ownDecoders

    /** Kinds that Android's own core could not play either: mpv keeps those, at its own pace. */
    private val only = HashSet<Kind>()
    /** The file whose sound only mpv plays: it stays there, however slowly. */
    private var onlyFile = ""
    /** Kinds that mpv draws with less effort from their first picture on, and the file that was looked at last. */
    private val gentle = HashSet<Kind>()
    private var gentleFor = ""

    private fun effort(s: CoreState) {
        if (s.key == gentleFor || s.phase != Phase.READY) return
        val kind = Pace.kind(s) ?: return
        gentleFor = s.key
        if (gentle.has(kind)) core.easier() else core.fully()
        care.another(power.currentThermalStatus)
        motionCare.another(power.currentThermalStatus)
        verdict.begin(true)
        adjust()
        // (a film for which it rests from its beginning: said once, or nobody would know that nothing is made)
        if (visible && _engine.value == Ease.State.RESTS && _motion.value.let { it.why == Care.Why.LATE && it.rate == 0 }) say(Ease.rests(settings.value.motion))
    }

    // ---- clarity: what the graphics chip does for the picture, and how much of it ----

    private val care = Care()
    private val power by lazy { app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager }
    private val _clarity = MutableStateFlow(Care.Now(Clarity.ORIGINAL))
    /** What is drawn now, and why it is less than what was chosen. */
    val clarity: StateFlow<Care.Now> = _clarity

    private val motionCare = Ease(System.currentTimeMillis() / 1000, HERE, System.currentTimeMillis() / 86_400_000)
    private val verdict = Verdict()
    private val firstTry = FirstTry(java.io.File(app.filesDir, "motion-begins"), com.audiophileheaven.video.BuildConfig.VERSION_CODE, android.os.Process.myPid())
    private val _motion = MutableStateFlow(Ease.Now(0))
    /** How much of the chosen motion there is now, and why it is less. */
    val motion: StateFlow<Ease.Now> = _motion
    private val _engine = MutableStateFlow(Ease.State.OFF)
    val engine: StateFlow<Ease.State> = _engine

    // (here, not above: everything it touches has to exist)
    init {
        care.saver = power.isPowerSaveMode
        motionCare.saver = care.saver
        care.kept = settings.value.tooMuch
        motionCare.kept = settings.value.tooSlow
        power.addThermalStatusListener(app.mainExecutor) { care.heat(it); motionCare.heat(it, SystemClock.elapsedRealtime()); adjust() }
        androidx.core.content.ContextCompat.registerReceiver(
            app,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) { care.saver = power.isPowerSaveMode; motionCare.saver = care.saver; adjust() }
            },
            IntentFilter(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        clear()
        if (com.audiophileheaven.video.BuildConfig.MOTION) {
            firstTry.proven = settings.value.motionRan == HERE
            if (firstTry.failed(::crashed)) {
                Log.w(TAG, "the app ended while smooth motion was tried for the first time: not on this phone")
                settings.change { it.copy(motion = 0, noMotion = HERE) }
                say(Said(R.string.motion_said_ended))
            }
        }
        if (com.audiophileheaven.video.BuildConfig.MOTION) scope.launch {
            while (true) {
                delay(1_000)
                val film = core.state.value
                val warming = compositor.value?.warming == true
                val wanted = warming || compositor.value?.let { it.motion && it.smooth?.refused.isNullOrEmpty() } == true && _playing.value.item != null && (film.phase == Phase.READY || film.phase == Phase.OPENING)
                val plays = visible && film.phase == Phase.READY && !film.paused
                if (firstTry.second(plays && _engine.value == Ease.State.RUNS, warming || plays, wanted)) settings.change { it.copy(motionRan = HERE) }
                compositor.value?.smooth?.looked?.takeIf { it.startsWith("it moves") && settings.value.motionLooked != "$HERE|$it" }?.let { l -> settings.change { it.copy(motionLooked = "$HERE|$l") } }
                if (plays && !film.seeking && !film.waiting && _engine.value == Ease.State.RUNS) judge() else { verdict.begin(); room.begin() }
                if (motionCare.cool(power.currentThermalStatus, SystemClock.elapsedRealtime()) && settings.value.motion > 0) {
                    adjust()
                    numbers.motion("cool for long enough: ${_motion.value.step.named()} again", null)
                }
            }
        }
    }

    /** The phone saves its battery or is warm: nothing extra now. */
    val sparing get() = care.saver || power.currentThermalStatus >= 2

    // ---- smooth motion: only in a build that has the part for it ([com.audiophileheaven.video.gl.Motion]) ----

    /** This phone's graphics can do it, as far as anybody knows. (Refused just now, the reason stands under the choice until the app is closed.) */
    private val mayMove get() = compositor.value?.let { it.steps && (settings.value.noMotion != HERE || it.unable) } == true
    /** And this build has it: only then is it offered. (Loads the engine's library: asked where somebody looks for it, or has chosen it.) */
    val canMove get() = mayMove && hasMpv && compositor.value?.smooth?.there == true

    /** Did this process of ours crash, as Android tells it? Before Android 11 it does not. */
    private fun crashed(pid: Int): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        val e = runCatching { app.getSystemService(android.app.ActivityManager::class.java).getHistoricalProcessExitReasons(null, pid, 1).firstOrNull { it.pid == pid } }.getOrNull() ?: return false
        return when (e.reason) {
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, android.app.ApplicationExitInfo.REASON_CRASH, android.app.ApplicationExitInfo.REASON_ANR, android.app.ApplicationExitInfo.REASON_EXIT_SELF -> true
            // (a signal of the system's own, 9, is Android making room; the others are faults whose report never came)
            android.app.ApplicationExitInfo.REASON_SIGNALED -> e.status != 9
            // (Android ends what is on the screen last of all: the memory went here)
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> e.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            else -> false
        }
    }
    val motionRefused get() = compositor.value?.smooth?.refused.orEmpty()
    /** The motion engine's own numbers. */
    val moved: Map<*, *>? get() = compositor.value?.smooth?.takeIf { it.ready }?.report?.let { com.audiophileheaven.video.core.mpv.Json.read(it) as? Map<*, *> }

    /** What this screen can do as it is set now, in pictures a second. */
    fun screenRates(): List<Float> = app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)?.let { d ->
        val m = d.mode
        d.supportedModes.filter { it.physicalWidth == m.physicalWidth && it.physicalHeight == m.physicalHeight }.map { it.refreshRate }.distinct()
    }.orEmpty()

    /** The film's pictures a second as they are played. */
    val filmRate get() = core.state.value.let { s -> (s.video?.rate ?: 0f).let { if (it in 1f..300f) it * s.speed else 0f } }

    /** As much motion as was chosen and the phone can do now, and the screen's rate that goes with it. What has become less, in words. */
    private fun move(): Said? {
        val c = compositor.value ?: return null
        // (not in this build, or not for this phone: nothing about how films are shown, and nothing asked of the screen)
        val chosen = settings.value.motion
        if (chosen == 0 && _engine.value == Ease.State.OFF) return null
        val m = c.smooth?.takeIf { chosen == 0 || mayMove && it.there } ?: return null
        val s = core.state.value
        // (asked like this, not whether it is mpv: that would start mpv for whoever chose Android's own core)
        val ours = core is Painter
        app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate?.let { if (it in 20f..250f) c.beatNs = (1e9 / it).toLong() }
        val before = _motion.value
        if (c.screenShort > 0) motionCare.screenLines = c.screenShort
        val now = motionCare.now(chosen, Pace.kind(s), screenDraws)
        val fps = filmRate
        val made = Ease.made(now, fps, core.drawsSubtitles)
        val state = when {
            chosen == 0 -> Ease.State.OFF
            !ours -> Ease.State.NO_CORE
            m.refused.isNotEmpty() -> Ease.State.CANNOT
            core.drawsSubtitles -> Ease.State.WORDS
            made == 0 -> Ease.State.RESTS
            !m.ready -> Ease.State.WARMING
            else -> Ease.State.RUNS
        }
        // (with nothing to make the engine ends: every picture through it costs, and a phone too slow for it needs that back)
        c.lines = now.lines
        c.motion = made > 0 && ours
        // ("as filmed", chosen or because the phone needs it: every film is shown as the app without smooth motion shows it, and the screen's rate is left to Android)
        val beat = now.rate > 0 && ours && m.refused.isEmpty()
        c.pace(beat)
        m.fps = (s.video?.rate ?: 0f).toDouble()
        m.speed = s.speed.toDouble()
        m.rate = made
        c.playing(!s.paused && s.phase == Phase.READY)
        c.wish(if (!beat || s.video == null || s.phase != Phase.READY) 0f else Beat.wish(fps, screenRates(), if (state == Ease.State.RUNS) m.rate else 0), state == Ease.State.RUNS && m.rate > 60)
        // (the engine's start and end cost a picture or two: no word about how fast mpv is here)
        if (now.step != before.step || state != _engine.value) {
            pace.again(SystemClock.elapsedRealtime())
            verdict.begin()
        }
        _motion.value = now
        _engine.value = state
        if (c.unable && settings.value.noMotion != HERE) settings.change { it.copy(noMotion = HERE) }
        if (now.why == null || s.phase != Phase.READY || !ours) return null
        return if (now.step.cost(120f) < before.step.cost(120f)) Ease.said(now) else null
    }

    /** Both extras once more after something changed: what became less is said once. */
    private fun adjust() {
        val said = listOfNotNull(move(), clear()).reduceOrNull { a, b -> Said(R.string.say_both, a, b) } ?: return
        numbers.note(core.state.value.key, core.name, Lang.inEnglish { "$said" })
        if (visible) say(said)
    }

    /** Emulator tests only: smooth motion goes on, however slow the emulator is. */
    var stubborn = false
    /** When the screen was touched last. */
    @Volatile var touchedAt = 0L
    /** Emulator tests only: what the engine is said to have counted, in place of its own numbers. */
    var said: Map<String, Any>? = null

    /** What the look at the engine said, now or when this version of the app looked; empty: not looked at yet. */
    val motionLooked get() = compositor.value?.smooth?.looked.orEmpty().ifEmpty { settings.value.motionLooked.takeIf { it.startsWith("$HERE|") }?.substringAfter('|').orEmpty() }

    /** So many pictures a second the screen has drawn while 120 were asked of it; until that is known, what it says it can. */
    private val _draws = MutableStateFlow(0f)
    val draws: StateFlow<Float> = _draws
    /** So many it draws, for whoever has to say it. */
    val screenDraws get() = _draws.value.let { if (it > 0) it else screenRates().maxOrNull() ?: 60f }

    /** Once a second while the engine runs: is it too slow here, or did it stumble? */
    private fun judge() {
        val m = said ?: moved ?: return
        fun n(k: String) = m[k] as? Double ?: 0.0
        val c = compositor.value ?: return
        val smooth = c.smooth ?: return
        val wanted = n("wanted_fps").takeIf { it > 1 } ?: return
        // (Android's beat, once the wish had time to be heard)
        // (only while 120 are made: at 60 a screen may well draw 60, whatever it could)
        if (c.wished > 75 && _motion.value.rate > 60 && smooth.period > 0) (1 / smooth.period).toFloat().let { r ->
            beats = if (kotlin.math.abs(r - beat) < 5) beats + 1 else 0
            beat = r
            if (beats == 3 && kotlin.math.abs(r - screenDraws) > 5) {
                _draws.value = r
                adjust()
            }
        }
        val look = Verdict.Look(n("level").toInt(), m["reason"] as? String ?: "", n("gpu_ms_p95"), 1000 / wanted, n("out_fps"), (n("late_ours") + n("flow_late")).toLong(), n("dropped").toLong())
        when (verdict.look(look)) {
            Verdict.Act.NONE -> Unit
            Verdict.Act.ANEW -> {
                numbers.motion("a stumble, begun anew (${look.reason})", look)
                smooth.anew()
            }
            Verdict.Act.LIGHTER -> if (stubborn) verdict.begin() else if (!clarityFirst(verdict.why, look)) tooSlow(verdict.why, look)
        }
        // (one step up, where the chip has room for it: once for each kind of film)
        val kind = Pace.kind(core.state.value)
        if (kind != null && look.level == 0 && motionCare.holds(kind, settings.value.motion, _motion.value.step, screenDraws)) {
            settings.change { it.copy(tooSlow = motionCare.kept) }
            numbers.motion("it held for two minutes: such films begin at ${_motion.value.step.named()} from now on", look)
        }
        val up = motionCare.above(kind, settings.value.motion, screenDraws)
        if (up == null || kind == null || stubborn || power.currentThermalStatus > 0 || _clarity.value.look.level > 1) return room.begin()
        val now = _motion.value.step
        if (!room.look(look, share(m), Chip.speed(), up.cost(screenDraws) / now.cost(screenDraws))) return
        motionCare.climb(kind, up)
        adjust()
        numbers.motion("one step up, from ${now.named()} to ${up.named()}: ${room.why}", look)
    }

    private val room = Room()

    /** The part of its time that the graphics chip spends on motion, at the clock it has now: pairs of the film's pictures, and what is drawn of them. */
    private fun share(m: Map<*, *>): Double {
        fun n(k: String) = m[k] as? Double ?: 0.0
        return (n("pair_ms") * filmRate + n("gpu_ms") * n("out_fps")) / 1000
    }

    /** What the look that is drawn now takes of the chip for one picture of the film, as it was weighed; 0: not told. */
    private var lookMs = 0f

    /**
     * The chosen clarity costs more of the chip than motion does: then that gives way, not the motion. (On a fast phone Drawn took 15 ms for each picture of the film, motion half a
     * millisecond a beat, and motion was taken back twice.)
     */
    private fun clarityFirst(why: String, look: Verdict.Look?): Boolean {
        val drawn = _clarity.value.look
        if (drawn == Clarity.ORIGINAL || motionCare.forced != null) return false
        val mine = moved?.let(::share) ?: 0.0
        if (if (lookMs > 0) lookMs * filmRate / 1000 < mine else drawn.level < 2) return false
        tooMuch(drawn, "beside smooth motion: $why")
        verdict.begin()
        numbers.motion("${drawn.plain} gives way, motion stays: ${if (lookMs > 0) "${lookMs.toInt()} ms for each picture of the film" else "its cost is not told"}; $why", look)
        return true
    }

    private var beat = 0f
    private var beats = 0

    /** One step down for films like this one. */
    private fun tooSlow(why: String, look: Verdict.Look? = null) {
        if (stubborn) return pace.again(SystemClock.elapsedRealtime())
        val kind = Pace.kind(core.state.value) ?: return
        val from = _motion.value
        if (motionCare.forced != null) {
            verdict.begin()
            return numbers.motion("too slow, but the step is held by hand: $why", look)
        }
        motionCare.tooMuch(kind, settings.value.motion, from.step, screenDraws)
        settings.change { it.copy(tooSlow = motionCare.kept) }
        adjust()
        numbers.motion("one step down, from ${from.step.named()} to ${_motion.value.step.named()}: $why", look)
    }

    /** What the engine did in the last second, for the card and the line under the choice. */
    val motionMade: Ease.Made? get() = (said ?: moved)?.let { m -> Ease.Made(m["out_fps"] as? Double ?: 0.0, m["wanted_fps"] as? Double ?: 0.0, m["smooth"] as? Double ?: 0.0) }

    var tried: Step? = null
        private set

    /** The trial's comparison: what comes first after 120, and one step held by hand (null: the phone's own way). */
    fun tryMotion(first: Ease.First, step: Step?) {
        tried = step
        motionCare.first = first
        motionCare.forced = step
        verdict.begin()
        adjust()
        numbers.motion("by hand: " + (step?.named() ?: "the phone's own way, ${first.word} first"), null)
    }

    fun pickMotion(rate: Int) {
        motionCare.chosen(Pace.kind(core.state.value), power.currentThermalStatus)
        verdict.begin(true)
        settings.change { it.copy(motion = rate, tooSlow = motionCare.kept) }
        adjust()
    }

    /** The core draws what the phone can do now of what was chosen; what is less than a moment ago, in words. */
    private fun clear(): Said? {
        val s = core.state.value
        val before = _clarity.value.look
        care.can = core.clarities
        val now = care.now(settings.value.clarity, Pace.kind(s))
        _clarity.value = now
        if (now.look == before) return null
        core.setClarity(now.look)
        lookMs = 0f
        weigh()
        pace.again(SystemClock.elapsedRealtime())
        if (now.look.level >= before.level || now.why == null || s.phase != Phase.READY || core !== mpv) return null
        return Care.said(before, now, _engine.value == Ease.State.RUNS)
    }

    /** The film of which it was said that its colours are wrong here: once each time it is opened. */
    private var coloursSaid = ""
    private var slowSaid = ""

    /** Made for Dolby Vision alone, and this phone has no decoder for it, or one that did not take such a film: only mpv has its colours right, so it stays there, however slowly. */
    private fun stays(s: CoreState) = (s.video?.dolby ?: 0) > 0 && (!Decoders.dolby || Pace.kind(s)?.let(only::has) == true)

    private var weighing: kotlinx.coroutines.Job? = null

    /**
     * A look that is drawn from now on is weighed by the graphics chip's own clocks, where it has any: when a picture takes longer than
     * it stands, there is no need to watch the film stumble for the ten seconds that [Pace] wants to be sure.
     */
    private fun weigh() {
        weighing?.cancel()
        weighing = scope.launch {
            repeat(5) {
                delay(2_500)
                val s = core.state.value
                val look = _clarity.value.look
                if (look == Clarity.ORIGINAL || core !== mpv) return@launch
                val fps = (s.video?.rate ?: 0f) * s.speed
                if (!visible || s.phase != Phase.READY || s.paused || s.seeking || s.waiting || fps < 1) return@repeat
                val ms = kotlinx.coroutines.withContext(Dispatchers.IO) { mpv?.passes()?.ms } ?: return@launch
                if (_clarity.value.look == look) lookMs = ms
                if (_clarity.value.look == look && ms > 1000 / fps) tooMuch(look, "a picture takes ${ms.toInt()} ms and stands ${(1000 / fps).toInt()}")
                return@launch
            }
        }
    }

    private fun tooMuch(look: Clarity, why: String) {
        val kind = Pace.kind(core.state.value) ?: return
        numbers.note(core.state.value.key, core.name, "${look.plain}: $why")
        care.tooMuch(kind, look)
        settings.change { it.copy(tooMuch = care.kept) }
        adjust()
    }

    /** The looks this phone's graphics can draw: only those are offered. */
    val looks: List<Clarity> get() = Clarity.entries.filter { it in (mpv?.clarities ?: emptySet()) }

    /** Chosen by hand, also the same once more: tried again from the start. */
    fun pickClarity(c: Clarity) {
        val kind = Pace.kind(core.state.value)
        care.chosen(kind, power.currentThermalStatus)
        if (c.level == 2 && c.name !in settings.value.drawnBefore && core === mpv) {
            settings.change { it.copy(drawnBefore = it.drawnBefore + c.name) }
            say(Said(R.string.clarity_getting_ready, c.said))
        }
        if (kind != null && c != Clarity.ORIGINAL && core === mpv) {
            gentle.removeAll { it.like(kind) }
            core.fully()
        }
        settings.change { it.copy(clarity = c, tooMuch = care.kept) }
        adjust()
    }

    /** How many times its own size the film is shown (0: nobody knows yet). */
    fun enlarged(): Float {
        val v = core.state.value.video ?: return 0f
        val (w, h) = compositor.value?.stands ?: return 0f
        if (w == 0 || v.width == 0 || v.height == 0) return 0f
        return minOf(maxOf(w, h).toFloat() / maxOf(v.width, v.height), minOf(w, h).toFloat() / minOf(v.width, v.height))
    }

    /** The file mpv gave up last, and what it was. */
    private var gaveUp: Pair<String, Kind>? = null
    /** The file whose core has been settled: one change by itself per file, never back and forth. */
    private var settled = ""

    /**
     * Automatic: a file opens on whichever core is running, and once it is known what it is, the right one takes it. mpv,
     * unless its kind was too heavy; and mpv again for what Android's own core cannot play or hear.
     */
    private fun settle(s: CoreState) {
        if (settings.value.engine != Engine.AUTO || mpv == null || compositor.value == null || cannotDraw) return
        // (green is no picture either: the phone's Dolby Vision decoder did not take it, and the plain one under it plays)
        val green = core === ownDecoders && s.video?.wrongColours == true
        val noPicture = s.phase == Phase.FAILED || s.error != null || green
        val failed = noPicture || s.soundNote != null
        val kind = Pace.kind(s)
        val given = gaveUp?.takeIf { it.first == s.key }?.second
        // (which decoder took it is known a moment after the film counts as settled; it cannot go back and forth, its kind is kept in [only])
        if (core === ownDecoders && failed && (settled != s.key || given != null || green)) {
            // (a sound it cannot play says nothing about the next film with such a picture)
            if (noPicture) (given ?: kind)?.let { k ->
                heavy.removeAll { it.like(k) }
                only.add(k)
            } else onlyFile = s.key
            gaveUp = null
            settled = s.key
            return change(mpv!!, "Android's own core cannot play all of it")
        }
        if (settled == s.key || s.phase != Phase.READY || kind == null) return
        settled = s.key
        if (core === ownDecoders && (!heavy.has(kind) || stays(s))) change(mpv!!, "a file it keeps up with")
        else if (core === mpv && heavy.has(kind) && onlyFile != s.key && !stays(s)) {
            gaveUp = s.key to kind
            change(ownDecoders, "too heavy for mpv here before")
        }
    }

    /** Pictures get lost: first mpv draws with less effort, then (when the choice is ours) Android's own core takes over. */
    private fun lighter() {
        if (plainGlass() || core !== mpv) return
        // (a test that tells what the engine counted: an emulator's own slowness is not what is asked)
        if (said != null) return pace.again(SystemClock.elapsedRealtime())
        val kind = Pace.kind(core.state.value) ?: return
        // (first what is only an extra, and the dearer one before the other)
        // (not every picture that is lost was lost to the motion: only when its own numbers say so, or when nothing else is left to save)
        val moving = (compositor.value?.smooth?.rate ?: 0) > 0 && _engine.value == Ease.State.RUNS
        if (moving && clarityFirst("the film loses pictures", null)) return
        if (moving && motionMade.let { it == null || it.drawn < Verdict.FEW * it.wanted } || moving && ((moved?.get("gpu_ms_p95") as? Double ?: 0.0) * (motionMade?.wanted ?: 0.0) > 500)) return tooSlow("the film loses pictures, and the motion takes more than half of the chip")
        _clarity.value.look.takeIf { it != Clarity.ORIGINAL }?.let {
            return tooMuch(it, "pictures come late")
        }
        if (combs.lighter()) {
            numbers.note(core.state.value.key, core.name, "comb lines: pictures get lost, one for each frame now")
            pace.again(SystemClock.elapsedRealtime())
            return woven.again(SystemClock.elapsedRealtime())
        }
        if (core.easier()) {
            numbers.note(core.state.value.key, core.name, "pictures get lost: drawing with less effort")
            gentle.add(kind)
            care.tooMuch(kind, Clarity.CLEAN)
            settings.change { it.copy(tooMuch = care.kept) }
            return
        }
        if (moving) return tooSlow("the film loses pictures, and nothing else is left to save")
        // (nobody else here has its colours right: said once for each film, and it goes on)
        if (stays(core.state.value)) {
            if (slowSaid == core.state.value.key || !front) return
            slowSaid = core.state.value.key
            numbers.note(slowSaid, core.name, "Dolby Vision without the phone's chip: pictures get lost, nothing is left to save")
            return say(TOO_HEAVY)
        }
        // (styled subtitles are worth more than a lost picture now and then: only mpv draws them)
        if (settings.value.engine != Engine.AUTO || only.has(kind) || onlyFile == core.state.value.key || core.drawsSubtitles) return
        heavy.add(kind)
        settled = core.state.value.key
        gaveUp = settled to kind
        change(ownDecoders, "mpv does not keep up")
    }

    /** Emulator tests only: another core of the same kind takes over in the middle of a film. */
    fun changeForTest() = change(DroidCore(app), "a test")

    /** The phone's graphics refused: from now on the decoder draws straight to the screen. */
    fun withoutGraphics(why: String) {
        val c = compositor.value ?: return
        Log.w(TAG, "straight to the screen: $why")
        graphicsNote = why
        if (firstTry.open) settings.change { it.copy(motion = 0, noMotion = HERE) }
        // (mpv draws with those graphics only; Android's decoders reach the screen without them)
        if (core is Painter) change(ownDecoders, why)
        compositor.value = null
        core.setOutput(plain)
        c.release()
    }

    fun plainSurface(s: Surface?) {
        plain = s
        if (compositor.value == null) core.setOutput(s)
    }

    // ---- opening ----

    fun open(items: List<Item>, index: Int, folder: String = "", outside: Boolean = false, resume: Boolean = false) {
        if (items.isEmpty()) return
        remember()
        ordered = null
        byItself = false
        var list = items
        var at = index.coerceIn(items.indices)
        if (settings.value.shuffle && items.size > 1) {
            ordered = items
            val first = items[at]
            list = listOf(first) + (items - first).shuffled()
            at = 0
        }
        _playing.value = Playing(list, at, folder, outside)
        load(true, resume)
    }

    /** A file opened alone turns out to have neighbours (the library is read by now): they join the list, nothing stops. */
    fun join(items: List<Item>, folder: String) {
        val p = _playing.value
        val at = items.indexOfFirst { it.source.key == p.item?.source?.key }
        if (p.items.size != 1 || at < 0) return
        val now = p.items[0]
        val all = items.map { if (it.source.key == now.source.key) now else it }
        _playing.value = if (settings.value.shuffle && all.size > 1) {
            ordered = all
            p.copy(items = listOf(now) + (all - now).shuffled(), index = 0, folder = folder)
        } else p.copy(items = all, index = at, folder = folder)
    }

    private fun load(play: Boolean, resume: Boolean = false) {
        part.clear()
        coloursSaid = ""
        slowSaid = ""
        compositor.value?.plain = false
        val it = _playing.value.item ?: return
        val m = store.get(it.source.key)
        val c = settings.value
        val long = (m?.duration ?: 0) >= LONG_MS
        val allowed = resume || c.resume == Resume.ALWAYS || c.resume == Resume.LONG && long
        // (never in the first 10 s or the last 20 s: the desktop's rule)
        val start = m?.position?.takeIf { p -> allowed && p > 10_000 && (m.duration <= 0 || p < m.duration - 20_000) } ?: 0
        _resumed.value = if (start > 0) start else -1
        chosenFor = ""
        gain()
        core.setSoundDelay(store.outputDelay(outputs.now.value.key))
        val go = play && focus.gain()
        if (go) own.wake() else own.look()
        openedAt = start
        begin(it.source, start, go)
        store.update(it.source.key) { o -> o.copy(name = it.source.name, uri = it.source.uri.toString(), playedAt = System.currentTimeMillis()) }
        session.fileChanged(it)
        shortcuts.refresh()
    }

    /** The core first hears what is known of the file's pictures: then the very first of them is shown rightly. */
    private fun begin(s: Source, at: Long, play: Boolean) {
        core.setComb(s.key, combs.plan(s))
        core.load(s, at, play, soundFor(s))
    }

    private fun folderOf(s: Source) = s.path?.substringBeforeLast('/')

    /** The track chosen by hand in this file; else one like the last one chosen in its folder; else the file's own. */
    private fun soundFor(s: Source): (List<Track>) -> Track? {
        val own = store.get(s.key)?.sound ?: -1
        val habit = folderOf(s)?.let { Habit.read(store.habits(it).sound) }
        return { all -> if (own >= 0) all.getOrNull(own) else habit?.pick(all) }
    }

    private fun reload() {
        val it = _playing.value.item ?: return
        val at = core.positionMs()
        val play = !core.state.value.paused
        chosenFor = ""
        openedAt = at
        begin(it.source, at, play)
        part.again()
    }

    private val limit = Reach()
    private var opened = 0
    /** Where the file was last opened; every opening counts. */
    private var openedAt = 0L
        set(v) {
            field = v
            opened++
        }

    /** A jump that does not arrive is given up, and it is said where the film goes on. */
    private fun reach() {
        val s = core.state.value
        val at = core.positionMs()
        when (limit.look(s, at, openedAt, opened, SystemClock.elapsedRealtime())) {
            Reach.Next.WAIT -> return
            Reach.Next.KEY -> {
                Log.w(TAG, "no picture at $at after ${Reach.LIMIT} ms: to the nearest key picture")
                part.clear()
                core.seek(at, SeekTo.NEAREST)
                scope.launch {
                    val key = s.key
                    withTimeoutOrNull(Reach.LIMIT) { core.state.first { it.key != key || !it.seeking } } ?: return@launch
                    if (core.state.value.key == key) say(Said(R.string.say_seek_slow, Names.time(at), Names.time(core.positionMs())))
                }
            }
            Reach.Next.ANEW -> {
                Log.w(TAG, "no picture at $at at all: opened anew at ${limit.before}")
                chosenFor = ""
                _playing.value.item?.let { openedAt = limit.before; begin(it.source, openedAt, !s.paused) }
                say(Said(R.string.say_seek_failed, Names.time(at), Names.time(limit.before)))
            }
            Reach.Next.START -> {
                Log.w(TAG, "no picture at $openedAt after ${Reach.OPENING} ms: from the beginning")
                chosenFor = ""
                _resumed.value = -1
                val was = openedAt
                openedAt = 0
                _playing.value.item?.let { begin(it.source, 0, !s.paused) }
                say(Said(R.string.say_seek_start, Names.time(was)))
            }
        }
    }

    fun close() {
        remember()
        core.stop()
        focus.leave()
        part.clear()
        combs.closed()
        sleep.set(Sleep.OFF)
        _playing.value = Playing()
        _resumed.value = -1
        session.closed()
        own.look()
    }

    // ---- what the core says ----

    private var last = CoreState()
    /** The file now playing came after another one without anybody asking for it. */
    var byItself = false
        private set

    private fun onState(s: CoreState) {
        val before = last
        last = s
        val item = _playing.value.item
        if (item == null || s.key != item.source.key) return
        compositor.value?.let { c ->
            s.video?.let { v ->
                c.aspect = v.aspect
                c.hdr = v.hdr
                c.combed = v.combed
            }
        }
        if (s.phase == Phase.FAILED && before.phase != Phase.FAILED && byItself && _playing.value.items.size > 1) scope.launch {
            // reached by itself in the middle of a list: said, then the next one
            delay(2500)
            if (core.state.value.let { it.key == s.key && it.phase == Phase.FAILED } && !step(true, byHand = false)) core.setPaused(true)
        }
        move()
        if (s.phase != Phase.OPENING) {
            val was = core
            settle(s)
            if (core !== was) return
            effort(s)
            combs.heard(s, item.source)
        }
        if (s.phase == Phase.READY && chosenFor != s.key) {
            chosenFor = s.key
            core.setSubtitleDelay(store.get(s.key)?.subDelay ?: 0)
            choose(item.source)
            store.update(s.key) { it.copy(duration = s.durationMs) }
        }
        if (s.phase == Phase.ENDED && before.phase != Phase.ENDED) {
            store.update(s.key) { it.copy(position = 0) }
            _resumed.value = -1
            // (the next file: the lock screen hears of that one, never of an end in between. Told "ended", the service would
            // leave the front, and with the screen off Android lets it not come back)
            // (or it was to be the last one tonight)
            if (!sleep.endsHere() && step(true, byHand = false)) return
            core.setPaused(true)
            focus.leave()
        }
        s.soundNote?.let { if (it != before.soundNote) say(it) }
        // (in the small window, or behind something, no sentence can be read: it waits)
        if (s.video?.wrongColours == true && s.phase == Phase.READY && !s.waiting && front && coloursSaid != s.key) {
            coloursSaid = s.key
            numbers.note(s.key, core.name, "Dolby Vision, profile 5: its colours come out wrong here")
            say(if (settings.value.engine == Engine.PHONE && compositor.value != null && !cannotDraw) WRONG_THERE else WRONG_COLOURS)
        }
        session.stateChanged(s)
    }

    /** The subtitles this file played with last time, else the usual ones. */
    private fun choose(source: Source) {
        val m = store.get(source.key)
        val beside0 = m?.subFile?.takeIf { it.startsWith(BESIDE) }?.removePrefix(BESIDE)
        val own = m?.subFile?.takeIf { it.isNotEmpty() && beside0 == null }
        if (own != null) core.addSubtitles(Source(Uri.parse(own), nameOf(own)), select = false)
        scope.launch {
            val beside = kotlinx.coroutines.withContext(Dispatchers.IO) { library.subtitlesFor(source) }
            if (_playing.value.item?.source?.key != source.key) return@launch
            beside.forEach { core.addSubtitles(it, select = false) }
            // (the added ones are in the list a moment later, with a busy core a second later)
            val awaited = beside.map { it.name } + listOfNotNull(own?.let(::nameOf))
            for (i in 0 until 40) {
                if (subtitleTracks().mapNotNull { it.file }.containsAll(awaited)) break
                delay(50)
            }
            val subs = subtitleTracks()
            val by = m?.subs ?: -1
            // (nothing chosen in this file: as in the last one of this folder)
            val habit = if (by == -1 && own == null && beside0 == null) folderOf(source)?.let { store.habits(it).subs }.orEmpty() else ""
            val pick = when {
                by == -2 -> null
                beside0 != null && subs.any { it.file == beside0 } -> subs.first { it.file == beside0 }
                by >= 0 && by < subs.size -> subs[by]
                habit == Habit.OFF -> null
                habit == Habit.BESIDE -> subs.firstOrNull { it.file != null && it.playable } ?: usual(subs)
                habit.isNotEmpty() -> Habit.read(habit)?.pick(subs.filter { it.file == null }) ?: usual(subs)
                else -> usual(subs)
            }
            // (none wanted is said too: a core may have begun with the file's own choice)
            if (_playing.value.item?.source?.key == source.key) core.selectSubtitles(pick?.id)
        }
    }

    private fun nameOf(uri: String) = Uri.decode(uri).substringAfterLast('/').substringAfterLast(':')

    /** A subtitle file beside the video wins; then the language asked for; then what the file marks as its own. */
    private fun usual(subs: List<Track>): Track? {
        val ok = subs.filter { it.playable }
        val lang = settings.value.subLang
        return ok.firstOrNull { it.file != null }
            ?: ok.firstOrNull { lang.isNotEmpty() && it.lang == lang && !it.forced }
            ?: ok.firstOrNull { it.forced }
            ?: ok.firstOrNull { it.default }
    }

    fun soundTracks() = core.state.value.tracks.filter { it.kind == TrackKind.AUDIO }
    fun subtitleTracks() = core.state.value.tracks.filter { it.kind == TrackKind.SUBTITLE }

    // ---- remembering ----

    fun remember() {
        keepLevels()
        val s = core.state.value
        val key = _playing.value.item?.source?.key ?: return
        if (s.key != key || s.durationMs <= 0 || s.phase != Phase.READY && s.phase != Phase.ENDED) return
        val at = core.positionMs()
        val done = s.phase == Phase.ENDED || at >= s.durationMs - 20_000
        savedAt = SystemClock.elapsedRealtime()
        store.update(key) { it.copy(position = if (done) 0 else at, duration = s.durationMs) }
    }

    // ---- what the viewer does ----

    val paused get() = core.state.value.paused
    /** The app is what the viewer uses now (not merely seen: in the small window, or while choosing among open apps). */
    var front = false
        set(v) {
            field = v
            if (v) own.wake() else own.away()
        }
    /** Some part of the app is on screen. */
    var visible = false
        set(v) {
            field = v
            if (v) own.wake()
        }

    fun play() {
        if (_playing.value.item == null || !focus.gain()) return
        // (what another app handed over piece by piece cannot go back to its start: asked for once more)
        if (core.state.value.let { it.phase == Phase.ENDED && !it.seekable }) return load(true)
        own.wake()
        core.setPaused(false)
    }

    fun pause() {
        // (paused by hand or by leaving: the end of a call does not start it again)
        val waited = focus.goOn
        focus.forget()
        hold()
        if (waited) session.refresh()
    }

    /** Paused for another app's moment; [Focus] goes on after it. */
    fun hold() {
        core.setPaused(true)
        remember()
    }

    fun toggle() = if (paused || core.state.value.phase == Phase.ENDED) play() else pause()

    fun next(forward: Boolean) = step(forward, byHand = true)

    /** The next or previous file, never a chapter. */
    private fun step(forward: Boolean, byHand: Boolean): Boolean {
        val p = _playing.value
        val n = p.items.size
        val repeat = settings.value.repeat
        val to = when {
            n < 2 -> null
            forward && p.index + 1 < n -> p.index + 1
            forward && repeat -> 0
            !forward && p.index > 0 -> p.index - 1
            !forward && repeat -> n - 1
            else -> null
        }
        if (to == null) {
            if (byHand) say(Said(if (n < 2) R.string.say_list_one else if (forward) R.string.say_list_last else R.string.say_list_first))
            return false
        }
        val keepPaused = byHand && paused && core.state.value.phase != Phase.ENDED
        byItself = !byHand
        remember()
        if (forward && to == 0 && ordered != null) {
            // a shuffled list starts a new shuffle, never with the one that just played
            val just = p.items[p.index]
            val again = p.items.shuffled().let { if (it.first() == just) it.drop(1) + just else it }
            _playing.value = p.copy(items = again, index = 0)
        } else _playing.value = p.copy(index = to)
        load(!keepPaused)
        return true
    }

    fun playIndex(i: Int) {
        val p = _playing.value
        if (i !in p.items.indices || i == p.index) return
        remember()
        byItself = false
        _playing.value = p.copy(index = i)
        load(true)
    }

    fun shuffle(on: Boolean) {
        settings.change { it.copy(shuffle = on) }
        val p = _playing.value
        val now = p.item ?: return
        if (on) {
            ordered = p.items
            _playing.value = p.copy(items = listOf(now) + (p.items - now).shuffled(Random(SystemClock.uptimeMillis())), index = 0)
            say(Said(R.string.say_shuffled))
        } else {
            val back = ordered ?: return
            ordered = null
            _playing.value = p.copy(items = back, index = back.indexOf(now).coerceAtLeast(0))
            say(Said(R.string.say_in_order))
        }
    }

    fun repeat(on: Boolean) {
        settings.change { it.copy(repeat = on) }
        say(Said(if (on) R.string.say_repeat_on else R.string.say_repeat_off))
    }

    fun seekTo(ms: Long, how: SeekTo = SeekTo.EXACT) {
        if (!core.state.value.seekable) return say(Said(R.string.say_no_seek))
        _resumed.value = -1
        core.seek(ms, how)
    }

    private var jumpFrom = 0L
    private var jumpSum = 0
    private var jumpAt = 0L

    /** Steps add up while they come quickly; each lands on a keyframe, so the picture is there at once (the desktop's rule). */
    fun jump(seconds: Int): Int {
        val s = core.state.value
        if (s.durationMs <= 0 || !s.seekable) return 0.also { if (!s.seekable) seekTo(0) }
        val now = SystemClock.uptimeMillis()
        if (now - jumpAt > 900 || (jumpSum > 0) != (seconds > 0)) {
            jumpSum = 0
            jumpFrom = core.positionMs()
        }
        jumpAt = now
        jumpSum += seconds
        val to = (jumpFrom + jumpSum * 1000L).coerceIn(0, maxOf(0, s.durationMs - 500))
        seekTo(to, if (seconds > 0) (if (to > s.durationMs - 8_000) SeekTo.EXACT else SeekTo.FORWARD) else SeekTo.BACK)
        return jumpSum
    }

    fun startOver() = seekTo(0)

    fun setSpeed(speed: Float, quiet: Boolean = false) {
        core.setSpeed(speed)
        if (!quiet) say(Said(R.string.say_speed, speedWord(speed)))
    }

    fun nudgeSound(by: Int?) {
        val o = outputs.now.value
        val v = if (by == null) 0 else Delay.step(store.outputDelay(o.key), by, Delay.SOUND_MAX)
        store.setOutputDelay(o.key, v)
        core.setSoundDelay(v)
        say((if (v == 0) t(R.string.say_sound_sync) else t(if (v < 0) R.string.say_sound_earlier else R.string.say_sound_later, Delay.size(v))) + " · ${o.name}")
    }

    fun nudgeSubs(by: Int?) {
        val key = _playing.value.item?.source?.key ?: return
        val v = if (by == null) 0 else Delay.step(store.get(key)?.subDelay ?: 0, by, Delay.SUBS_MAX)
        store.update(key) { it.copy(subDelay = v) }
        core.setSubtitleDelay(v)
        say(if (v == 0) Said(R.string.say_subs_sync) else Said(if (v < 0) R.string.say_subs_earlier else R.string.say_subs_later, Delay.size(v)))
    }

    fun subDelay(): Int = _playing.value.item?.let { store.get(it.source.key)?.subDelay } ?: 0

    fun pickSound(t: Track) {
        val key = _playing.value.item?.source?.key ?: return
        core.selectSound(t.id)
        store.update(key) { it.copy(sound = soundTracks().indexOfFirst { s -> s.id == t.id }) }
        _playing.value.item?.source?.let(::folderOf)?.let { f -> store.setHabits(f) { it.copy(sound = Habit.of(t, soundTracks()).write()) } }
    }

    fun pickSubs(t: Track?) {
        val key = _playing.value.item?.source?.key ?: return
        core.selectSubtitles(t?.id)
        store.update(key) {
            when {
                t == null -> it.copy(subs = -2)
                // (a file beside the video by its name: its place among several may change)
                t.file != null -> it.copy(subs = -1, subFile = if (it.subFile.isNotEmpty() && nameOf(it.subFile) == t.file) it.subFile else BESIDE + t.file)
                else -> it.copy(subs = subtitleTracks().indexOfFirst { s -> s.id == t.id })
            }
        }
        _playing.value.item?.source?.let(::folderOf)?.let { f ->
            store.setHabits(f) { it.copy(subs = if (t == null) Habit.OFF else if (t.file != null) Habit.BESIDE else Habit.of(t, subtitleTracks().filter { s -> s.file == null }).write()) }
        }
        // a language picked by hand is the one wanted next time
        if (t != null && t.lang.isNotEmpty()) settings.change { it.copy(subLang = t.lang) }
    }

    fun addSubs(uri: Uri, name: String) {
        val key = _playing.value.item?.source?.key ?: return
        runCatching { app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        core.addSubtitles(Source(uri, name), select = true)
        store.update(key) { it.copy(subFile = uri.toString(), subs = -1) }
        say(Said(R.string.say_subs_added, name))
    }

    fun say(text: Any) {
        _toast.value = Toast(text, (_toast.value?.n ?: 0) + 1)
    }

    fun hush() {
        _toast.value = null
    }

    val audio: AudioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // the phone's volume has few steps; what lies between two of them is done here, and so is ducking under a voice
    private var trim = 1f
    private var duck = 1f
    private val steps = AndroidSteps(audio)
    private val level = Level(
        steps, { trim = it; gain() }, { ms, f -> scope.launch { delay(ms); f() } }, { gently() },
        // (our own USB driver keeps its DAC's level itself: while it has it, nothing changes here)
        { if (own.ours) null else { outputs.again(); outputs.now.value.key.takeIf { !it.startsWith("own:") } } },
    )
    private val levels = app.getSharedPreferences("volume", Context.MODE_PRIVATE)
    private var refused: Said? = null

    fun keepLevels() {
        if (level.takeNews()) levels.edit().apply { level.kept().forEach { (k, v) -> putString(k, v) } }.apply()
    }

    /** When Android did not do what it was asked: what the number means there. */
    fun takeRefused() = refused.also { refused = null }

    /** The volume is only what the app lowers: the rest is set on the output itself. */
    val aloneNow get() = !own.ours && level.alone
    fun volumeWords() = if (own.ours) "${Math.round(own.level() * 100)} %, our USB driver's" else level.words()
    fun pretendForTest(what: String) {
        steps.pretend = what
        outputs.pretend = if (what.isEmpty()) null else Output("tv:$what", Said(R.string.output_tv))
    }

    fun setDuck(v: Float) {
        duck = v
        gain()
    }

    /** What mpv itself lowers. While our own driver has the DAC, the volume between is the driver's. */
    fun gain() = core.setGain(lowered)
    val lowered get() = (if (own.ours) 1f else trim) * duck * night * ease

    /** Whose volume it is now: every change of the output is another one. */
    val soundGoes get() = "${own.turns} ${outputs.now.value.key}" + if (level.kind == Level.Kind.DEAF) " alone" else ""

    /** Where the DAC's own volume stands while our driver has it (dB); NaN: unknown, or not ours. */
    val dacStands get() = own.now.value.let { if (it.ours) it.stood else Double.NaN }

    private var ease = 1f
    private var easing: Job? = null

    /**
     * Android plays after our own driver did, at a level of its own that may be far higher: it begins [below] (dB, `Loud.below`) and comes
     * up slowly, so there is time for the volume keys.
     */
    fun gently(below: Double = Loud.below(Double.NaN, Double.NaN)) {
        // (never above a beginning that is still on its way up: our driver asks for far less than this, when it was turned far down)
        val deep = if (easing?.isActive == true) minOf(below, (20 * kotlin.math.log10(ease.toDouble())).coerceAtLeast(-70.0)) else below
        easing?.cancel()
        ease = Loud.eased(0f, deep)
        gain()
        easing = scope.launch {
            // (whichever core plays by then)
            states.first { it.phase == Phase.READY && !it.paused && !it.waiting && !it.seeking }
            var heard = 0
            while (heard < Loud.easeMs(deep)) {
                delay(50)
                if (core.state.value.let { it.paused || it.waiting || it.seeking || it.phase != Phase.READY }) continue
                heard += 50
                ease = Loud.eased(heard / Loud.easeMs(deep).toFloat(), deep)
                gain()
            }
            ease = 1f
            gain()
        }
    }

    /** Our driver has the DAC: it begins gently by itself. */
    fun ungently() {
        easing?.cancel()
        ease = 1f
        gain()
    }

    /** Nothing is lowered here for a moment (a voice over it, the sleep timer). */
    val undimmed get() = duck * night * ease == 1f

    /** The sleep timer lets the sound go out. */
    var night = 1f
        set(v) {
            field = v
            gain()
        }

    // (here, not above: everything it touches has to exist)
    init {
        language.onChange = { session.inOtherWords() }
        level.onRefused = { refused = if (level.kind == Level.Kind.STEPS && !steps.fixed) Said(R.string.say_volume_held) else Said(R.string.say_volume_there, outputs.now.value.called) }
        level.keep(levels.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap())
        scope.launch { outputs.now.collect { if (!own.ours && !it.key.startsWith("own:")) level.goesTo(it.key) } }
    }

    /** The phone's own volume, 0..1; where the phone's does not reach the output, the app's share. */
    fun volume(): Float = if (own.ours) own.level() else level.now()

    /** False: not now, it gets louder by itself in a moment. */
    fun setVolume(v: Float): Boolean {
        val whose = soundGoes
        if (v > volume() + 0.001f && louder()) return false
        // (asking showed that the sound goes elsewhere by now: the wish was about the output before)
        if (soundGoes != whose) return false
        if (own.ours) own.setLevel(v) else level.to(v)
        return true
    }

    /** One press of a volume key: a whole step of the phone's. */
    fun stepVolume(up: Boolean): Float {
        if (up && louder()) return volume()
        if (own.ours) {
            own.stepLevel(up)
            return own.level()
        }
        return level.step(up)
    }

    fun mpvForTest() = (core as? com.audiophileheaven.video.core.mpv.MpvCore)?.forTest() ?: "not mpv"
    fun mpvLogForTest(level: String) { (core as? com.audiophileheaven.video.core.mpv.MpvCore)?.logForTest(level) }

    /**
     * Somebody wants it louder, and hears less than the volume says: then it is not the volume that has to move. Silent while a DAC is
     * being taken: it would be the phone's own volume that goes up unheard. While a voice speaks over the film, or Android's sound still
     * comes up after ours: it gets louder by itself in a moment, and both together would be far too much. The sleep timer's fade: somebody is awake.
     */
    private fun louder(): Boolean {
        // (where nothing is heard at all nothing gets louder by itself)
        if (own.coming || (ease < 1f || duck < 1f) && !paused && volume() > 0.001f) return true
        if (night == 1f) return false
        if (sleep.fades) {
            sleep.set(Sleep.OFF)
            say(Said(R.string.say_sleep_off))
        }
        return true
    }

    companion object {
        /** "Long videos": the desktop's 20 minutes. */
        const val LONG_MS = 20 * 60_000L
        /** "1.5×", "2×" */
        fun speedWord(s: Float) = (if (s == s.toInt().toFloat()) s.toInt().toString() else dec(s.toDouble(), 2).trimEnd('0')) + "×"
        private const val TAG = "ahv-play"
        /** This version of the app on this version of the system, with its graphics driver. */
        private val HERE = "${com.audiophileheaven.video.BuildConfig.VERSION_CODE} ${android.os.Build.VERSION.INCREMENTAL}"
        private const val BESIDE = "beside:"
        private val WRONG_COLOURS = Said(R.string.say_dolby_colours)
        private val WRONG_THERE = Said(R.string.say_dolby_core)
        private val TOO_HEAVY = Said(R.string.say_dolby_heavy)
        /** Said of one film: gone with it. */
        internal val OF_THE_FILM = setOf<Any>(WRONG_COLOURS, WRONG_THERE, TOO_HEAVY)
    }
}

/** Android's media volume. [pretend] (test builds): outputs that some phones have and no emulator does. */
private class AndroidSteps(private val audio: AudioManager) : Steps {
    var pretend = ""
        set(v) {
            field = if (com.audiophileheaven.video.BuildConfig.DEBUG) v else ""
            stood = if (v == "either") most else if (v == "deaf") 0 else most / 2
        }
    private var stood = 0

    override val most by lazy { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    override val fixed get() = pretend == "fixed" || audio.isVolumeFixed
    override var at: Int
        get() = if (pretend.isNotEmpty()) stood else audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        set(v) {
            when (pretend) {
                // (refused under some rules for work phones: then it stays where it is, and that is what is read back)
                "" -> runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0) }
                "either" -> stood = if (v > 0) most else 0
                "deaf", "still", "fixed" -> Unit
            }
        }
}
