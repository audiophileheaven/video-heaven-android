// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.Said
import com.audiophileheaven.video.core.Lang
import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.core.droid.Decoders
import com.audiophileheaven.video.lib.Access
import com.audiophileheaven.video.play.Leaving
import com.audiophileheaven.video.play.PlaybackService
import com.audiophileheaven.video.play.Session
import com.audiophileheaven.video.play.Shortcuts
import com.audiophileheaven.video.play.Turning
import com.audiophileheaven.video.ui.LibraryDoors
import com.audiophileheaven.video.ui.LibraryScreen
import com.audiophileheaven.video.ui.LocalCompositor
import com.audiophileheaven.video.ui.LocalReducedMotion
import com.audiophileheaven.video.ui.LocalSheet
import com.audiophileheaven.video.ui.Motion
import com.audiophileheaven.video.ui.Panel
import com.audiophileheaven.video.ui.PlayerDoors
import com.audiophileheaven.video.ui.PlayerScreen
import com.audiophileheaven.video.ui.PlayerState
import com.audiophileheaven.video.ui.SettingsScreen
import com.audiophileheaven.video.ui.Tok
import com.audiophileheaven.video.ui.goOn
import com.audiophileheaven.video.ui.look
import com.audiophileheaven.video.ui.openFrom
import com.audiophileheaven.video.ui.rememberPresence
import com.audiophileheaven.video.ui.rememberTapSafeOverscroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val player get() = (application as VideoApp).player
    private val ui by lazy { PlayerState(player) }
    private var small by mutableStateOf(false)
    private var access by mutableStateOf(Access.NONE)
    /** Refused for good: only Android's own settings can change it. */
    private var refused by mutableStateOf(false)
    private var spoken by mutableStateOf(false)
    private var settingsOpen by mutableStateOf(false)
    private var picture = Rect.Zero
    /** The small window was closed with its ×, not opened to full size. */
    private var leftWindow = false
    /** One of our own questions (a file, a folder, Android's settings) covers the player: that is no leaving. */
    private var asks = false
    /** It played when that question came. */
    private var goOnAfter = false

    /** Android's file picker or settings: not there on every device (some TVs). */
    private fun outside(open: () -> Unit) {
        asks = true
        windowParams()
        try {
            open()
        } catch (e: android.content.ActivityNotFoundException) {
            asks = false
            android.widget.Toast.makeText(this, t(R.string.say_no_picker), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun askFolder() = outside { pickFolder.launch(null) }
    private fun askFile() = outside { pickFile.launch(arrayOf("video/*", "application/x-matroska", "application/octet-stream")) }
    private fun askSubs() = outside { pickSubs.launch(arrayOf("*/*")) }
    private val heard = AccessibilityManager.TouchExplorationStateChangeListener { spoken = it }

    private val asking = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        player.settings.change { it.copy(asked = true) }
        look()
        // the second question only once the first is answered (Android would put it first by itself)
        if (Build.VERSION.SDK_INT >= 33 && access != Access.NONE && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) askKeys.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    private val askKeys = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) openUri(u, keep = true) }
    private val pickSubs = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) player.addSubs(u, nameOf(u)) }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) {
            runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            player.settings.change { it.copy(trees = it.trees + u.toString()) }
            player.library.refresh()
        }
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val clear = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(SystemBarStyle.dark(clear), SystemBarStyle.dark(clear))
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        val am = getSystemService(AccessibilityManager::class.java)
        spoken = am.isTouchExplorationEnabled
        am.addTouchExplorationStateChangeListener(heard)
        setContent { Root() }
        // (opened again from the recent apps: Android hands over the old wish, which is done)
        if (saved == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) take(intent)
        lifecycleScope.launch {
            // awake only while a picture plays
            combine(player.states, player.playing) { s, p -> p.item != null && !s.paused && s.video != null && (s.phase == Phase.READY || s.phase == Phase.OPENING) }
                .distinctUntilChanged().collect { on -> if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        lifecycleScope.launch { combine(player.states, player.playing, player.settings.now) { s, p, c -> listOf(s.paused || s.phase == Phase.ENDED, p.item?.source?.key, p.items.size, c.leaving, wantsWindow()) }.distinctUntilChanged().collect { windowParams() } }
        lifecycleScope.launch { player.playing.collect { if (it.item == null) { settingsOpen = false; ui.turned = null } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        take(intent)
    }

    private fun take(i: Intent?) {
        if (BuildConfig.DEBUG && i != null) {
            // for the emulator tests: a decoder that "breaks", controls that stay
            i.getStringExtra("break")?.let { Decoders.breakPrefix = it }
            i.getStringExtra("language")?.let { player.language.choose(if (it == "phone") "" else it) }
            // (a text by its name, as "say_part_repeats|1:02|1:30": at the top as a message, or in the window that says why a video cannot play)
            i.getStringExtra("say")?.let { player.say(textForTest(it)) }
            i.getStringExtra("wrong")?.let { ui.wrongForTest = if (it == "off") null else textForTest(it) }
            i.getStringExtra("panel")?.let { p -> ui.panel = Panel.entries.firstOrNull { it.name == p }; ui.wake() }
            if (i.hasExtra("settings")) settingsOpen = i.getBooleanExtra("settings", false)
            if (i.hasExtra("lock")) { ui.locked = i.getBooleanExtra("lock", false); ui.lockShown = ui.locked }
            if (i.hasExtra("speed")) player.setSpeed(i.getFloatExtra("speed", 1f))
            if (i.hasExtra("stubborn")) player.stubborn = i.getBooleanExtra("stubborn", false)
            if (i.hasExtra("motion")) player.pickMotion(i.getIntExtra("motion", 0))
            // (what the motion's engine is said to have counted: "level:2;reason:frames dropped;dropped:4"; "off": its own numbers again)
            i.getStringExtra("counts")?.let { w -> player.said = if (w == "off") null else w.split(';').associate { x -> x.substringBefore(':') to x.substringAfter(':').let { v -> v.toDoubleOrNull() ?: v } } }
            // (one step held by hand, as the trial's row does it: "60 1080"; "off": by itself)
            i.getStringExtra("held")?.let { w -> player.tryMotion(com.audiophileheaven.video.play.Ease.First.SMALLER, w.split(' ').mapNotNull(String::toIntOrNull).takeIf { it.size == 2 }?.let { com.audiophileheaven.video.play.Step(it[0], it[1]) }) }
            if (i.hasExtra("sixty")) player.tryMotion(if (i.getBooleanExtra("sixty", false)) com.audiophileheaven.video.play.Ease.First.SIXTY else com.audiophileheaven.video.play.Ease.First.SMALLER, null)
            i.getStringExtra("comb")?.let { player.combs.pick(com.audiophileheaven.video.play.Deinterlacing.valueOf(it)) }
            if (i.getBooleanExtra("swap", false)) player.combs.swap()
            if (i.getBooleanExtra("toowoven", false)) player.combs.lighter()
            i.getStringExtra("turning")?.let { t -> player.settings.change { it.copy(turning = Turning.valueOf(t)) } }
            if (i.hasExtra("comblines")) { player.settings.change { it.copy(combLines = i.getBooleanExtra("comblines", true)) }; player.combs.again() }
            if (i.getBooleanExtra("paint", false)) player.compositor.value?.setPainter(Class.forName("com.audiophileheaven.video.TestPainter").getDeclaredConstructor().newInstance() as com.audiophileheaven.video.core.Painter)
            if (i.hasExtra("sleep")) player.sleep.set(i.getIntExtra("sleep", 0))
            i.getStringExtra("decoder")?.let { d -> player.settings.change { it.copy(decoder = com.audiophileheaven.video.core.droid.Decoders.Prefer.valueOf(d)) } }
            i.getStringExtra("engine")?.let { e -> player.settings.change { it.copy(engine = com.audiophileheaven.video.play.Engine.valueOf(e)) } }
            if (i.getBooleanExtra("change", false)) player.changeForTest()
            if (i.getBooleanExtra("plain", false)) player.withoutGraphics("a test")
            i.getStringExtra("pretend")?.let { player.own.pretend(it != "off", when (it) { "small" -> 0; "refuses" -> 2; else -> 1 }, i.getIntExtra("stands", 0).toDouble()) }
            if (i.hasExtra("own")) player.settings.change { it.copy(ownDriver = i.getBooleanExtra("own", false)) }
            if (i.hasExtra("level")) player.own.setLevel(i.getIntExtra("level", 50) / 100f)
            if (i.hasExtra("slowtake")) player.own.slowTakeForTest = i.getIntExtra("slowtake", 0).toLong()
            if (i.hasExtra("slowback")) player.own.slowForTest = i.getIntExtra("slowback", 0).toLong()
            i.getStringExtra("dac")?.let { android.util.Log.i("ahv-own", "test: ${player.own.pretendDo(it.takeIf { w -> w != "unplug" })}") }
            // (what a screen says of itself need not be what it takes: DeX's monitor says 60 while the beat is the phone's own panel's)
            if (i.hasExtra("claims")) player.compositor.value?.refresh = i.getIntExtra("claims", 60).toFloat()
            if (i.hasExtra("before")) player.compositor.value?.asBefore = i.getBooleanExtra("before", false)
            if (i.hasExtra("plate")) player.compositor.value?.plain = i.getBooleanExtra("plate", false)
            if (i.hasExtra("hold")) ui.stay = i.getBooleanExtra("hold", false)
            i.getStringExtra("volume")?.let { player.pretendForTest(if (it == "off") "" else it) }
            i.getStringExtra("mpvlog")?.let(player::mpvLogForTest)
            if (i.hasExtra("paused")) player.core.setPaused(i.getBooleanExtra("paused", true))
            // (the film closed as the key in the bar does it, the app stays)
            if (i.getBooleanExtra("close", false)) player.close()
            if (i.hasExtra("card")) player.settings.change { it.copy(card = i.getBooleanExtra("card", false)) }
            i.getStringExtra("clarity")?.let { player.pickClarity(com.audiophileheaven.video.core.Clarity.valueOf(it)) }
            if (i.hasExtra("seek")) player.core.seek(i.getIntExtra("seek", 0).toLong(), com.audiophileheaven.video.core.SeekTo.EXACT)
        }
        when (i?.action) {
            Intent.ACTION_VIEW -> i.data?.let { openUri(it, keep = false) }
            Shortcuts.GO_ON -> i?.getStringExtra(Shortcuts.KEY)?.let { settingsOpen = false; player.goOn(it) }
            Intent.ACTION_SEND -> @Suppress("DEPRECATION") (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM))?.let { openUri(it, keep = false) }
        }
    }

    @android.annotation.SuppressLint("DiscouragedApi")
    private fun textForTest(w: String) = w.split('|').let { p -> Said(resources.getIdentifier(p[0], "string", packageName), *p.drop(1).map<String, Any> { it.toIntOrNull() ?: it }.toTypedArray()) }

    private fun openUri(u: Uri, keep: Boolean) {
        // (sent while the settings are open: the video is what is wanted now)
        settingsOpen = false
        if (keep) runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        // (the app that sent it is asked for its name: it may take its time, the screen does not wait)
        lifecycleScope.launch { player.openFrom(withContext(Dispatchers.IO) { Source(u, nameOf(u), player.library.pathOf(u)) }) }
    }

    private fun nameOf(u: Uri): String {
        if (u.scheme == "content") runCatching {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { return it } }
        }
        return u.lastPathSegment?.substringAfterLast('/') ?: t(R.string.video_unnamed)
    }

    /** Emulator tests: the sound's place as mpv says it. Not waited for long: while a film opens mpv may wait for this very thread to give it a window. */
    private fun heard(): String? = (player.core as? com.audiophileheaven.video.core.mpv.MpvCore)?.let { c -> aside(300) { c.option("audio-pts") } }

    private fun <T> aside(ms: Long, f: () -> T): T? = java.util.concurrent.FutureTask { f() }.let { t ->
        Thread(t).start()
        runCatching { t.get(ms, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
    }

    /** `adb shell dumpsys activity <this activity>`: the player's state in one line, for the emulator tests. */
    override fun dump(prefix: String, fd: java.io.FileDescriptor?, w: java.io.PrintWriter, args: Array<out String>?) {
        // (the trial tells its numbers to whoever holds the phone on a cable, nothing else; the app that is given out tells nothing)
        if (!BuildConfig.DEBUG && !(BuildConfig.TRIAL && args?.contains("numbers") == true)) return super.dump(prefix, fd, w, args)
        // (every text on the page that lies on top: tools/look)
        if (args?.contains("forget") == true) return com.audiophileheaven.video.ui.Seen.forget()
        if (args?.contains("look") == true) return w.println("AHV-LOOK " + com.audiophileheaven.video.ui.Seen.told(if (settingsOpen) "settings" else if (player.playing.value.item != null) "player" else "library", ui.panelAt.takeIf { ui.panel != null }))
        // (what mpv itself says, while something hangs)
        if (args?.contains("mpv") == true) return w.println("AHV-MPV " + aside(3_000) { player.mpvForTest() })
        if (args?.contains("numbers") == true) return w.println("AHV-NUMBERS\n" + if (args.contains("all")) player.numbers.text() else player.numbers.head())
        val s = player.core.state.value
        val p = player.playing.value
        w.println(
            "AHV file=${p.item?.source?.name} n=${p.index + 1}/${p.items.size} phase=${s.phase} paused=${s.paused} pos=${player.core.positionMs()} dur=${s.durationMs} seeking=${s.seeking} waiting=${s.waiting} " +
                "speed=${s.speed} vol=${"%.3f".format(player.volume())} light=${ui.brightness} fill=${player.settings.value.fill} controls=${ui.controls} panel=${ui.panel} locked=${ui.locked} pill=${ui.pill} says=${ui.pill?.let(ui::pillWords)?.replace(' ', '_')} small=$small " +
                "decoder=${s.video?.decoder} fps=${s.video?.fps} rate=${s.video?.rate} ${player.combs.forTest()} hdr=${s.video?.hdr} dolby=${s.video?.dolby}/${(player.core as? com.audiophileheaven.video.core.mpv.MpvCore)?.numbered} wrong=${s.video?.wrongColours} core=${player.core.name} shown=${s.shown} dropped=${s.dropped} subs=${s.tracks.firstOrNull { it.selected && it.kind.name == "SUBTITLE" }?.let { it.file ?: it.id }} " +
                "sound=${s.tracks.firstOrNull { it.selected && it.kind.name == "AUDIO" }?.id} audio=${s.audio?.codec} cues=${player.core.cues(player.core.positionMs() - player.subDelay()).joinToString("|") { it.text.replace('\n', ' ') }} " +
                "delay=${player.store.outputDelay(player.outputs.now.value.key)} subdelay=${player.subDelay()} err=${s.error ?: ""} note=${s.soundNote ?: ""} ${player.own.forTest()} orient=$askedTurn glframes=${player.compositor.value?.frames} " +
                player.compositor.value?.let { c -> listOf("up" to c.glazed, "bare" to c.bare).joinToString(" ") { (n, x) -> "$n.n=${x.pictures} $n.ms=${x.ns / 1_000_000} $n.wait=${x.waitNs / 1_000_000} $n.max=${x.slowest / 1_000_000} $n.extra=${x.extra} $n.blurs=${x.blurs}" } + " plain=${c.plain}" } +
                (if (!player.canMove) "" else player.compositor.value?.let { c -> " motion=${player.engine.value}/${c.smooth?.rate} lines=${player.motion.value.lines} clarity=${player.clarity.value.look} why=${player.motion.value.why} stands=${c.stands.first}x${c.stands.second} draws=${player.draws.value} beat=${c.smooth?.period} spare=${c.spare} wished=${c.wished} heard=${heard()} report=${c.smooth?.report}" }.orEmpty())
        )
    }

    // ---- the library's rights ----

    private fun look() {
        access = player.library.access()
        val first = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
        refused = access == Access.NONE && player.settings.value.asked && !shouldShowRequestPermissionRationale(first)
        if (access != Access.NONE || player.settings.value.trees.isNotEmpty()) player.library.refresh()
    }

    private fun ask() {
        val need = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        // (after two refusals Android answers for the user without a question: then only its settings help)
        if (refused) {
            outside { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        } else asking.launch(need)
    }

    override fun onStart() {
        super.onStart()
        player.visible = true
        leftWindow = false
        if (goOnAfter) player.play()
        goOnAfter = false
        player.focus.back()
        look()
        player.outputs.again()
        player.core.setPicture(true)
    }

    /** (The recent apps lie over a film that still counts as running: only the focus tells.) */
    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        player.front = has
    }

    override fun onPause() {
        super.onPause()
        player.front = false
    }

    override fun onResume() {
        super.onResume()
        player.front = hasWindowFocus()
        if (asks) {
            asks = false
            windowParams()
        }
    }

    override fun onStop() {
        super.onStop()
        player.visible = false
        player.remember()
        if (player.playing.value.item == null || isChangingConfigurations) return
        val screenOff = !getSystemService(PowerManager::class.java).isInteractive
        val c = player.settings.value
        val goOn = if (screenOff) c.soundWithScreenOff else !leftWindow && c.leaving == Leaving.SOUND
        goOnAfter = asks && !player.paused
        // (a call holds it: its own screen covers ours now. What happens after the call is decided when it ends)
        // (nothing to hear: nothing to go on with, it waits where it is)
        val heard = player.core.state.value.phase == Phase.OPENING || player.soundTracks().any { it.selected }
        if ((!goOn || !heard) && !player.focus.goOn) player.pause()
        player.core.setPicture(false)
    }

    override fun onDestroy() {
        getSystemService(AccessibilityManager::class.java).removeTouchExplorationStateChangeListener(heard)
        if (isFinishing) {
            // (the DAC first: with the film closed Android may end the app in the same breath)
            player.own.leaveNow()
            player.close()
        }
        super.onDestroy()
    }

    // ---- the small window ----

    private val canWindow by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }

    private fun wantsWindow() = canWindow && !asks && player.playing.value.item != null && player.core.state.value.let { !it.paused && it.video != null && it.phase == Phase.READY } && player.settings.value.leaving == Leaving.WINDOW

    private fun windowParams(): PictureInPictureParams? {
        if (!canWindow) return null
        fun act(icon: Int, title: String, what: String) =
            RemoteAction(Icon.createWithResource(this, icon), title, title, PendingIntent.getService(this, what.hashCode(), Intent(this, PlaybackService::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE))
        val s = player.core.state.value
        val still = s.paused || s.phase == Phase.ENDED
        val a = (s.video?.aspect ?: (16f / 9f)).coerceIn(0.42f, 2.38f)
        val many = player.playing.value.items.size > 1
        val b = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((a * 1000).toInt(), 1000))
            .setActions(
                listOfNotNull(
                    if (many) act(R.drawable.ic_n_prev, t(R.string.video_previous), Session.PREV) else null,
                    if (still) act(R.drawable.ic_n_play, t(R.string.play), Session.TOGGLE) else act(R.drawable.ic_n_pause, t(R.string.pause), Session.TOGGLE),
                    if (many) act(R.drawable.ic_n_next, t(R.string.video_next), Session.NEXT) else null,
                )
            )
        if (picture.width > 1f) b.setSourceRectHint(android.graphics.Rect(picture.left.toInt().coerceAtLeast(0), picture.top.toInt().coerceAtLeast(0), picture.right.toInt(), picture.bottom.toInt()))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsWindow()).setSeamlessResizeEnabled(true)
        return b.build().also { p -> runCatching { setPictureInPictureParams(p) } }
    }

    private fun enterWindow() {
        ui.rest()
        windowParams()?.let { p -> if (!runCatching { enterPictureInPictureMode(p) }.getOrDefault(false)) player.say(Said(R.string.say_no_window)) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && wantsWindow()) enterWindow()
    }

    override fun onPictureInPictureModeChanged(isIn: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isIn, newConfig)
        small = isIn
        if (isIn) ui.rest()
        else if (lifecycle.currentState == Lifecycle.State.CREATED) leftWindow = true
        else ui.wake()
        if (!isIn && leftWindow) player.pause()
    }

    // ---- keys: keyboards, remotes, the phone's own ----

    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        player.touchedAt = android.os.SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(e)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val here = player.playing.value.item != null && !small && !settingsOpen
        // (Android gives a pause key to whoever played SOUND last, so a film without any never got it. With sound all is as Android does it)
        if (here && e.keyCode in MEDIA && player.silent && player.session.control?.dispatchMediaButtonEvent(e) == true) return true
        if (here && e.keyCode in intArrayOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (e.action == KeyEvent.ACTION_DOWN) ui.volumeKey(e.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
            return true
        }
        if (here && !ui.locked && e.action == KeyEvent.ACTION_DOWN && key(e)) return true
        return super.dispatchKeyEvent(e)
    }

    private val MEDIA = intArrayOf(
        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND,
    )

    private fun key(e: KeyEvent): Boolean {
        val open = ui.panel != null
        when (e.keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K -> if (open && e.keyCode == KeyEvent.KEYCODE_SPACE) return false else player.toggle()
            KeyEvent.KEYCODE_DPAD_LEFT -> if (open || ui.controls && spoken) return false else ui.jump(if (e.isShiftPressed) -60 else -5)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (open || ui.controls && spoken) return false else ui.jump(if (e.isShiftPressed) 60 else 5)
            KeyEvent.KEYCODE_PAGE_UP -> player.next(false)
            KeyEvent.KEYCODE_PAGE_DOWN -> player.next(true)
            KeyEvent.KEYCODE_F -> player.settings.change { it.copy(fill = !it.fill) }
            KeyEvent.KEYCODE_B -> player.part.tap()
            KeyEvent.KEYCODE_P -> player.keep.picture()
            KeyEvent.KEYCODE_I -> player.settings.change { it.copy(card = !it.card) }
            KeyEvent.KEYCODE_L -> ui.open(Panel.PLAYLIST)
            KeyEvent.KEYCODE_S -> ui.open(Panel.SUBS)
            KeyEvent.KEYCODE_A -> ui.open(Panel.SOUND)
            KeyEvent.KEYCODE_Z -> player.nudgeSubs(if (e.isShiftPressed) -10 else -50)
            KeyEvent.KEYCODE_X -> player.nudgeSubs(if (e.isShiftPressed) 10 else 50)
            KeyEvent.KEYCODE_MINUS -> if (e.isCtrlPressed) player.nudgeSound(if (e.isShiftPressed) -10 else -50) else return false
            KeyEvent.KEYCODE_EQUALS -> if (e.isCtrlPressed) player.nudgeSound(if (e.isShiftPressed) 10 else 50) else return false
            KeyEvent.KEYCODE_LEFT_BRACKET -> player.setSpeed((player.core.state.value.speed - 0.25f).coerceAtLeast(0.25f))
            KeyEvent.KEYCODE_RIGHT_BRACKET -> player.setSpeed((player.core.state.value.speed + 0.25f).coerceAtMost(4f))
            KeyEvent.KEYCODE_MOVE_HOME -> player.startOver()
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (ui.controls) return false else ui.wake()
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (ui.controls || open) return false else ui.wake()
            else -> return false
        }
        return true
    }

    // ---- the picture's direction ----

    /** Phones only: tablets, foldables opened flat and Chromebooks stay as they are held. */
    private fun turn(aspect: Float, turning: Turning, turned: Boolean?, inPlayer: Boolean) {
        val big = resources.configuration.smallestScreenWidthDp >= 600
        val want = when {
            !inPlayer || small -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            turned != null -> if (turned) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            big || turning == Turning.PHONE -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            turning == Turning.WIDE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            aspect <= 0f -> askedTurn
            aspect > 1.05f -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            aspect < 0.95f -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (want != askedTurn) requestedOrientation = want
        askedTurn = want
    }

    private var askedTurn = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    // ---- the screens ----

    @Composable
    private fun Root() {
        val comp by player.compositor.collectAsState()
        val reduced = remember { Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
        CompositionLocalProvider(LocalCompositor provides comp, LocalReducedMotion provides reduced, LocalOverscrollFactory provides rememberTapSafeOverscroll()) {
            val playing by player.playing.collectAsState()
            val state by player.core.look()
            val chosen by player.settings.now.collectAsState()
            val inPlayer = playing.item != null
            var folder by rememberSaveable { mutableStateOf<String?>(null) }
            var query by rememberSaveable { mutableStateOf<String?>(null) }
            val picked = remember { androidx.compose.runtime.mutableStateListOf<String>() }
            val all = rememberLazyGridState()
            val one = remember(folder) { androidx.compose.foundation.lazy.grid.LazyGridState() }
            val here = rememberPresence(inPlayer, 22f)

            LaunchedEffect(inPlayer) {
                val c = WindowInsetsControllerCompat(window, window.decorView)
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (inPlayer) c.hide(WindowInsetsCompat.Type.systemBars()) else c.show(WindowInsetsCompat.Type.systemBars())
                if (inPlayer) ui.wake() else ui.brightness = null
            }
            LaunchedEffect(playing.item?.source?.key) {
                ui.newFile()
                ui.turned = null
                val i = playing.item
                if (i != null) player.session.setArt(i.source.key, player.thumbs.load(com.audiophileheaven.video.lib.Video(i.source, i.title, "", i.durationMs, 0, 0, 0)))
            }
            LaunchedEffect(inPlayer, state.video?.aspect, chosen.turning, ui.turned, small) { turn(state.video?.aspect ?: 0f, chosen.turning, ui.turned, inPlayer) }
            LaunchedEffect(ui.brightness) { brighten(ui.brightness) }
            // (the small window's keys have names too)
            LaunchedEffect(Lang.now) { windowParams() }

            Box(Modifier.fillMaxSize().background(Tok.page)) {
                // (under the settings lies the rest, seen by nobody: a screen reader does not find it either)
                Box(Modifier.fillMaxSize().then(if (settingsOpen) Modifier.clearAndSetSemantics { } else Modifier)) {
                if (here.value < 0.995f) CompositionLocalProvider(LocalSheet provides "library") {
                    LibraryScreen(
                        player, LibraryDoors(access, refused, ::ask, ::askFolder, ::askFile, { settingsOpen = true }),
                        if (folder == null && query == null) all else one, folder, { folder = it }, query, { query = it }, picked,
                    )
                    BackHandler(!inPlayer && (picked.isNotEmpty() || folder != null || query != null)) { if (picked.isNotEmpty()) picked.clear() else if (query != null) query = null else folder = null }
                }
                if (here.value > 0.001f) Box(Modifier.fillMaxSize().graphicsLayer { alpha = here.value }.background(Color.Black)) {
                    // (the picture's own surface cannot fade: it comes when the page is black)
                    if (inPlayer && here.value > 0.9f || small) CompositionLocalProvider(LocalSheet provides "player") { PlayerScreen(
                        player, ui, small, spoken,
                        PlayerDoors(::leave, { ui.turned = !(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) }, if (canWindow) ::enterWindow else null, { settingsOpen = true }, ::askSubs, ::light),
                    ) { r -> if (r != picture) { picture = r; windowParams() } } }
                }
                }
                BackHandler(inPlayer && !settingsOpen) {
                    when {
                        ui.locked -> ui.lockShown = true
                        ui.panel != null -> { ui.panel = null; ui.wake() }
                        else -> leave()
                    }
                }
                val sheet = rememberPresence(settingsOpen, Motion.TAP)
                val page = t(R.string.settings)
                if (sheet.value > 0.001f) Box(Modifier.fillMaxSize().semantics { paneTitle = page }.graphicsLayer { alpha = sheet.value; translationY = (1f - sheet.value) * 6 * density }) {
                    CompositionLocalProvider(LocalSheet provides "settings") { SettingsScreen(player, canWindow, { settingsOpen = false }, ::askFolder) }
                }
                BackHandler(settingsOpen) { settingsOpen = false }
            }
        }
    }

    /** Out of the player: back to the library, or to the app that sent the file. */
    private fun leave() {
        val outside = player.playing.value.outside
        ui.panel = null
        player.close()
        if (outside && !isTaskRoot || outside && player.library.folders.value == null) finish()
        else if (outside) moveTaskToBack(true)
    }

    private fun brighten(v: Float?) {
        window.attributes = window.attributes.apply { screenBrightness = v ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }

    /** The phone's own light now, 0..1, as a place to start from. */
    private fun light(): Float = runCatching { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f).coerceIn(0.02f, 1f)
}
