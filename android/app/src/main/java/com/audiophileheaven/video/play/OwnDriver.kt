// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.play

import com.audiophileheaven.video.R
import com.audiophileheaven.video.core.t
import com.audiophileheaven.video.core.dec
import com.audiophileheaven.video.core.listed
import com.audiophileheaven.video.core.Said
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.audiophileheaven.video.core.CoreState
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.mpv.Mpv
import com.audiophileheaven.video.core.mpv.OwnSound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A film's sound through our own USB driver (docs/USB-SOUND.md). Main thread, but for the slow calls. One question decides
 * everything, [wanted]; [look] asks it again whenever something changes, and takes the DAC or gives it back.
 */
class OwnDriver(private val app: Application, private val player: Player, private val scope: CoroutineScope) {
    /** [dac]: a USB DAC is plugged in (its name). [ours]: our driver has it. [why]: why not, when it was asked for. [stood]: where the DAC's own volume stands, in dB (NaN: it has none). */
    data class Now(val dac: String = "", val ours: Boolean = false, val why: Said? = null, val path: Path? = null, val stood: Double = Double.NaN)

    /** What leaves the phone. */
    data class Path(val rate: Int, val channels: Int, val bits: Int, val whole: Boolean, val deeper: Boolean, val db: Double, val checked: Boolean)

    private val _now = MutableStateFlow(Now())
    val now: StateFlow<Now> = _now
    val ours get() = _now.value.ours

    private val sound by lazy { OwnSound().takeIf { Mpv.there && runCatching { it.load() }.getOrDefault(false) } }
    /** The library is in this build. */
    val there get() = sound != null

    private val um = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val levels = app.getSharedPreferences("own", Context.MODE_PRIVATE)
    private val gate = Mutex()
    private var held: Held? = null
    /** Asked Android's question for this plug; a no is a no until it is plugged in again or the switch is moved. */
    private val asked = HashSet<String>()
    /** Our driver could not play these: Android does, until they are plugged in again or the switch is moved. */
    private val bad = HashSet<String>()
    /** Emulator tests: a simulated DAC is "plugged in". */
    private var pretended = false
    private var pretendedBig = 1
    private var pretendedOwn = 0.0

    /** [key]: whose volume is remembered (two makes may both be called "USB Audio"). [device]: this plug. */
    private class Held(val name: String, val key: String, val connection: UsbDeviceConnection?, val claimed: List<UsbInterface>, val device: String)

    private var switchingUntil = 0L

    /** Android tells everybody that headphones went away when we take its DAC: that is us, nothing was pulled out. */
    val switching get() = SystemClock.elapsedRealtime() < switchingUntil

    private val plugs = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            @Suppress("DEPRECATION")
            val d = i?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (i?.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    asked.remove(d?.deviceName)
                    bad.remove(d?.deviceName)
                    if (d != null && d.deviceName == held?.device) lost()
                    else if (d != null && d.deviceName == taking) {
                        // (pulled out while it was being taken: never on by itself from the phone's speaker)
                        goOn = false
                        player.pause()
                        player.say(Said(R.string.usb_said_unplugged, nameOf(d)))
                    }
                }
                ALLOWED -> if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) Unit else _now.value = _now.value.copy(why = Said(R.string.usb_why_refused))
            }
            look()
        }
    }

    fun begin() {
        if (sound == null) return
        ContextCompat.registerReceiver(app, plugs, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED); addAction(ALLOWED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { gate.withLock { heal() } }
        look()
        scope.launch {
            while (isActive) {
                delay(if (held != null) 250 else 1_000)
                if (held != null) tell()
                // (whatever held it back is over, and nobody said so: a call by another app, say)
                else if (!gate.isLocked && wanted() && ready(device())) look()
                // (paused while it was not in front, from the lock screen or by a headset)
                away()
                // (kept only in case the next film follows, and somebody else begins to sound: theirs, at once)
                if (held != null && keepUntil > 0 && !wanted() && (calling() || am.isMusicActive)) {
                    keepUntil = 0
                    look()
                }
            }
        }
        // (where the DAC's own volume stands: a DAC may set it back by itself in a film's first moments, somebody may turn its knob later)
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(250)
                if (held != null && (watchSoon > SystemClock.elapsedRealtime() || SystemClock.elapsedRealtime() - watchedAt > 1_000)) {
                    watchedAt = SystemClock.elapsedRealtime()
                    sound?.watch()
                }
            }
        }
    }

    /** Whether the service must come back after a sudden end. */
    val must get() = ours && held?.connection != null

    /** Once [heal] has looked. */
    suspend fun healed() = gate.withLock { }

    /** Our last life ended with the DAC in hand: taken and let go once more, properly, and Android's sound card is there again. */
    private suspend fun heal() {
        val last = levels.getString(HELD, null) ?: return
        levels.edit().remove(HELD).apply()
        val d = device()?.takeIf { it.deviceName == last && um?.hasPermission(it) == true } ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                val c = um!!.openDevice(d) ?: return@runCatching
                val cfg = active(c, d)
                val audio = if (cfg == null) emptyList() else (0 until cfg.interfaceCount).map(cfg::getInterface).filter { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }.distinctBy { it.id }
                // (without force: whoever has it now, Android or another app, keeps it)
                val left = audio.filter { c.claimInterface(it, false) }
                free(c, left)
                if (left.isNotEmpty()) Log.i(TAG, "a DAC left behind is Android's again")
            }
        }
    }

    private fun calling() = am.mode != AudioManager.MODE_NORMAL

    /** The film is open, the sound is ours to make, mpv makes it, and the viewer wants it so. (A call needs the headset's microphone.) */
    private fun wanted() = player.settings.value.ownDriver && player.core.takesOwnSound && player.playing.value.item != null && player.focus.mine && !resting && !calling()

    /** Can be taken this moment. */
    private fun ready(d: UsbDevice?) = if (pretended) PRETEND !in bad else d != null && d.deviceName !in bad && um?.hasPermission(d) == true

    /** A film was closed or ended by itself: the next one often follows, and each way there and back costs half a second. */
    private var keepUntil = 0L

    private fun kept() = wanted() || player.settings.value.ownDriver && player.core.takesOwnSound && SystemClock.elapsedRealtime() < keepUntil

    fun linger() {
        if (!ours) return
        keepUntil = SystemClock.elapsedRealtime() + REST_MS
        scope.launch {
            delay(REST_MS + 50)
            look()
        }
    }

    /** Another app wants to be heard: no waiting. */
    fun drop() {
        keepUntil = 0
    }

    private var resting = false

    /**
     * Nothing plays, and the app is not in front any more: other apps may have the DAC. At once, because an app that is swiped
     * away while it is quiet is ended on the spot, and then nobody brings Android's sound card back.
     */
    fun away() {
        if (held == null || player.front || !player.core.state.value.paused) return
        resting = true
        keepUntil = 0
        look()
    }

    /** Sound is wanted this very moment: called before it starts, so that it starts at the right place. */
    fun wake() {
        resting = false
        // (at once, also while the DAC is still on its way back: mpv waits for it from the film's first moment)
        if (held == null && sound != null && wanted() && ready(device())) point()
        look()
    }

    /** mpv has been sent to our output and waits there. */
    private var pointed = false
    /** A film waits in silence for the DAC. */
    val coming get() = pointed && held == null
    /** The DAC that is being taken this moment. */
    private var taking = ""
    /** It is on its way back to Android this moment: not ours to play any more, and not Android's yet. */
    private var leaving = false
    /** Every time the sound came to our driver or left it. */
    var turns = 0
        private set
    @Volatile private var watchSoon = 0L
    @Volatile private var watchedAt = 0L

    private fun point() {
        sound?.expect(true)
        if (!pointed) steady { player.core.soundToOwn(true) }
        pointed = true
    }

    private fun toAndroid() {
        pointed = false
        steady { player.core.soundToOwn(false) }
    }

    /** Without a picture mpv's time is the sound's, and what waited in the old output would be skipped: back to where it was heard. */
    private fun steady(change: () -> Unit) {
        val at = player.core.positionMs()
        change()
        if (!player.visible && player.core.state.value.phase == Phase.READY) player.core.seek(at, SeekTo.EXACT)
    }

    /** The film was playing, or was to, when the DAC had to be let go or taken: it goes on once that is done. */
    private var goOn = false

    /** Another core takes over, also with no film open; true: it is to begin paused, because the DAC goes back to Android first. */
    fun coreChanges(takesOwn: Boolean, playing: Boolean): Boolean {
        pointed = false
        // (ours, still ours from the film before, just being taken, or on its way back: each time Android's own sound comes next)
        if (takesOwn || held == null && taking.isEmpty() && !leaving) return false
        // (whoever presses play before Android has it back hears Android's level, which may be far higher: it begins gently from here on, not only once that is done)
        player.gently(Loud.below(if (held == null && !leaving) Double.NaN else Loud.db(shown), androidAtMost()))
        // (already on its way: what becomes of the film is settled at the end of that, and said)
        if (held == null && leaving) return false
        goOn = playing
        return playing
    }

    fun look() {
        if (sound == null) return
        scope.launch {
            gate.withLock {
                settle()
                // (nobody comes, or it is there: either way mpv need not wait any longer)
                if (held != null || !(wanted() && ready(device()))) sound?.expect(false)
            }
        }
    }

    /** The switch was moved: a no to Android's question may be meant differently now. */
    fun chosen() {
        asked.clear()
        bad.clear()
        _now.value = _now.value.copy(why = null)
        look()
    }

    /** Once whoever calls is done: in the middle of losing the sound nothing else may pause the film. */
    fun lookSoon() {
        if (sound != null) scope.launch(Dispatchers.Main) { look() }
    }

    private suspend fun settle() {
        val d = if (pretended) null else device()
        val name = if (pretended) "Pretend DAC" else d?.let(::nameOf).orEmpty()
        if (held == null) _now.value = _now.value.copy(dac = name, ours = false, path = null, why = if (name.isEmpty() || !player.settings.value.ownDriver) null else _now.value.why)
        if (held != null && !kept()) giveBack()
        if (held != null || !wanted() || name.isEmpty() || (d?.deviceName ?: PRETEND) in bad) return
        if (d != null && um?.hasPermission(d) != true) {
            // (never over another app, or on a dark screen: asked when the film is in front again)
            if (player.visible && asked.add(d.deviceName)) um?.requestPermission(d, PendingIntent.getBroadcast(app, 0, Intent(ALLOWED).setPackage(app.packageName), PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)))
            return
        }
        take(d, name)
    }

    /** mpv closes its own output first and waits at ours: so not a moment of the film comes from the phone's speaker. */
    private suspend fun take(d: UsbDevice?, name: String) {
        val o = sound ?: return
        switchingUntil = SystemClock.elapsedRealtime() + 6_000
        listed = player.outputs.usb()
        point()
        // (two of the same make tell themselves apart only by a number that some of them have)
        val key = if (d == null) name else Loud.keyOf(plain(d), d.vendorId, d.productId, runCatching { d.serialNumber }.getOrNull().orEmpty())
        val known = levels.contains("level $key")
        // (the safe level, and never above what Android let through just now)
        val gentle = Loud.first(player.settings.value.safeDb, androidDb())
        val start = if (known) levels.getFloat("level $key", gentle) else gentle
        val stood = levels.getFloat("stood $key", Float.NaN).toDouble()
        taking = d?.deviceName ?: PRETEND
        // (mpv waits six seconds at our door, then goes to Android's: before that the film stands still)
        val slow = scope.launch {
            delay(4_500)
            if (!player.core.state.value.paused) {
                goOn = true
                player.core.setPaused(true)
            }
        }
        val r = withContext(Dispatchers.IO) {
            for (i in 0 until 50) {
                if (told()["waiting"] == "1") break
                delay(10)
            }
            if (com.audiophileheaven.video.BuildConfig.DEBUG && slowTakeForTest > 0) delay(slowTakeForTest)
            runCatching {
                if (d == null) {
                    o.pretend(pretendedBig, pretendedOwn, start.toDouble(), gentle.toDouble(), stood)?.let { error(it.toString(Charsets.UTF_8)) }
                    Held(name, key, null, emptyList(), PRETEND)
                } else claim(o, d, name, key, start.toDouble(), gentle.toDouble(), stood)
            }
        }
        slow.cancel()
        val pulled = d != null && um?.deviceList?.values?.none { it.deviceName == d.deviceName } == true
        taking = ""
        turns++
        held = r.getOrNull()
        val why = r.exceptionOrNull()?.message.orEmpty()
        _now.value = Now(name, held != null, r.exceptionOrNull()?.let { (it as? No)?.said ?: if (why.isEmpty()) null else Said(R.string.usb_why_raw, why) })
        if (held == null) {
            Log.w(TAG, "not taken: $why")
            bad += d?.deviceName ?: PRETEND
            // (mpv still waits at our door: Android's card first, else its sound came from the speaker)
            if (d != null && !pulled) {
                // (until then it is as on the way back after a film: whatever plays now begins gently)
                player.gently(Loud.below(Double.NaN, androidAtMost()))
                leaving = true
                try { backWithAndroid { false } } finally { leaving = false }
            }
            o.expect(false)
            toAndroid()
            if (!pulled) androidNow(Said(R.string.usb_said_could_not, name), goOn || !player.core.state.value.paused)
            goOn = false
        } else {
            val t = told()
            level = t["goal"]?.toFloatOrNull() ?: start
            keep(t, sure = true)
            shown = t["level"]?.toFloatOrNull() ?: level
            // (another core took over while it was being taken, one that cannot play through it: back it goes, and the film waits for Android)
            if (!player.core.takesOwnSound) {
                switchingUntil = SystemClock.elapsedRealtime() + 1_500
                return giveBack()
            }
            watchSoon = SystemClock.elapsedRealtime() + 2_500
            // (mpv's own volume steps aside: the driver's does it all)
            player.ungently()
            player.outputs.own = Output("own:${if (d == null) name else plain(d).ifEmpty { Loud.NAMELESS }}", name)
        }
        player.session.ownVolume()
        player.session.again()
        switchingUntil = SystemClock.elapsedRealtime() + 1_500
        // (it took so long that mpv went on to Android's output: to ours first, then the film)
        if (held != null && goOn && told()["waiting"] != "1" && told()["playing"] != "1" && player.core.state.value.audio != null) steady { player.core.soundToOwn(true) }
        if (goOn) {
            goOn = false
            if (player.playing.value.item != null && player.focus.mine) player.core.setPaused(false)
        }
        // (it took too long and mpv went on with Android's: now it is there)
        if (held != null) scope.launch {
            delay(1_000)
            if (ours && told().let { "rate" !in it && it["refused"].isNullOrEmpty() } && player.core.state.value.audio != null) player.core.soundToOwn(true)
        }
    }

    /** Android's media volume on the DAC, in dB below full: as loud as it was just now. */
    private fun androidDb(): Double {
        val t = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }?.type ?: return Double.NaN
        return runCatching { am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, am.getStreamVolume(AudioManager.STREAM_MUSIC), t).toDouble() }.getOrDefault(Double.NaN)
    }

    /** The same as far as it can be known: while a DAC is ours, many phones list none, and Android may stand at full then. */
    private fun androidAtMost() = androidDb().let { if (it.isNaN()) 0.0 else it }

    /**
     * Android plays from here on, at its own volume, which may be far above ours: never by itself in the middle of a film. It waits, says
     * so, and comes up slowly once somebody plays it.
     */
    private fun androidNow(why: Said?, going: Boolean) {
        player.gently(Loud.below(Loud.db(shown), androidAtMost()))
        if (going && player.playing.value.item != null) {
            player.pause()
            player.say(after(why, Said(R.string.usb_said_android_paused)))
        } else player.say(after(why, Said(R.string.usb_said_android)))
    }

    private fun after(why: Said?, then: Said) = if (why == null) then else Said(R.string.sentences, why, then)

    /** Why it was not taken, in our words; whatever else goes wrong says it in the system's or the driver's. */
    private class No(val said: Said) : Exception(com.audiophileheaven.video.core.Lang.inEnglish { "$said" })

    private fun no(id: Int): kotlin.Nothing = throw No(Said(id))

    private fun claim(o: OwnSound, d: UsbDevice, name: String, key: String, level: Double, gentle: Double, stood: Double): Held {
        val c = um?.openDevice(d) ?: no(R.string.usb_why_not_open)
        val claimed = ArrayList<UsbInterface>()
        try {
            val cfg = active(c, d) ?: no(R.string.usb_why_settings)
            val audio = (0 until cfg.interfaceCount).map(cfg::getInterface).filter { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }
            // what the driver needs, and every other audio control beside it: Android makes one sound card of the whole device and
            // brings it back only when all of it is free (learned by the music app)
            val need = o.interfaces(c.rawDescriptors ?: no(R.string.usb_why_silent), cfg.id)?.map { it.toInt() and 0xff }.orEmpty()
            val take = need.mapNotNull { id -> audio.filter { it.id == id }.let { a -> a.firstOrNull { it.alternateSetting == 0 } ?: a.firstOrNull() } }
            if (take.size < 2 || take.size < need.size) no(R.string.usb_why_nothing)
            for (f in take + audio.filter { it.interfaceSubclass == 1 && it.id !in need }.distinctBy { it.id }) {
                if (!c.claimInterface(f, true)) no(R.string.usb_why_held)
                claimed += f
            }
            levels.edit().putString(HELD, d.deviceName).commit()
            o.attach(c.fileDescriptor, name.toByteArray(), level, gentle, stood)?.let { error(it.toString(Charsets.UTF_8)) }
            return Held(name, key, c, claimed, d.deviceName)
        } catch (e: Throwable) {
            free(c, claimed)
            throw e
        }
    }

    private fun free(c: UsbDeviceConnection, claimed: List<UsbInterface>) {
        // (streams first, the control last: Android's driver begins at the control and takes the others itself)
        for (f in claimed.sortedByDescending { it.interfaceSubclass }) runCatching { c.releaseInterface(f) }
        c.close()
        // (written before anything else: the app may be ended the next moment)
        levels.edit().remove(HELD).commit()
    }

    /** Android had the DAC among its outputs before we took it. */
    private var listed = false

    /**
     * Waits for Android's own card of the DAC, three seconds at most; or until [enough]. A phone may go on listing the DAC while
     * it is ours, with nothing behind it (seen by the music app), so half a second is waited in any case; and a phone that never
     * listed it played through its speaker before, and may again.
     */
    private suspend fun backWithAndroid(enough: () -> Boolean): Boolean {
        for (i in 0 until 60) {
            if (enough()) return false
            if (i >= 10 && (!listed || player.outputs.usb())) return true
            delay(50)
        }
        return false
    }

    /** Back to Android: the film waits until Android has its sound card again, else its next words came from the speaker. [why]: a sentence. */
    private suspend fun giveBack(why: Said? = null) {
        val h = held ?: return
        val o = sound ?: return
        leaving = true
        try { bringBack(h, o, why) } finally { leaving = false }
    }

    private suspend fun bringBack(h: Held, o: OwnSound, why: Said?) {
        // (from this moment on whatever plays next may play at Android's level, whenever that is: another film, another core, after a pause of any length. It begins where ours stood.
        // Once the DAC is ours again this is taken back: [take])
        player.gently(Loud.below(Loud.db(shown), androidAtMost()))
        val going = goOn || !player.core.state.value.paused
        goOn = false
        if (!player.core.state.value.paused) player.core.setPaused(true)
        held = null
        if (com.audiophileheaven.video.BuildConfig.DEBUG && slowForTest > 0) delay(slowForTest)
        withContext(Dispatchers.IO) {
            o.giveBack()
            h.connection?.let { free(it, h.claimed) }
        }
        after(h)
        pointed = false
        val again = { wanted() && ready(device()) }
        val there = h.connection == null || backWithAndroid(again)
        Log.i(TAG, "back with Android: $there; it was playing: $going, wanted again: ${again()}, ours to play: ${player.focus.mine}")
        if (again()) {
            // (wanted once more already: taken again right after this, and the film goes on then)
            goOn = going
            return
        }
        o.expect(false)
        toAndroid()
        // (a call took the sound meanwhile: then it is [Focus] that goes on after it)
        if (player.playing.value.item == null) return
        if (!player.focus.mine || calling()) return player.gently()
        // (only laid down for a while, the switch still on: nothing to say)
        if (resting && player.settings.value.ownDriver && why == null) return player.gently()
        androidNow(if (there) why else Said(R.string.usb_said_not_back, h.name), going)
    }

    /** It refuses this film, or stopped in the middle: Android's way, and it is said. */
    private fun fallBack(h: Held, why: String) {
        if (!bad.add(h.device)) return
        Log.w(TAG, "given up: $why")
        scope.launch {
            gate.withLock {
                giveBack(Said(R.string.usb_said_refused, h.name))
                _now.value = _now.value.copy(why = Said(R.string.usb_why_not_ours))
            }
        }
    }

    /** The plug was pulled: the film pauses and says so. Never the phone's speaker by itself. */
    private fun lost() {
        val h = held ?: return
        held = null
        goOn = false
        player.pause()
        player.gently(Loud.below(Loud.db(shown), androidAtMost()))
        scope.launch(Dispatchers.IO) {
            sound?.giveBack()
            h.connection?.close()
            sound?.expect(false)
        }
        after(h)
        toAndroid()
        player.say(Said(R.string.usb_said_unplugged, h.name))
    }

    /**
     * The app is swiped away: a DAC still ours would stay silent for every other app. The service is in front as long as the DAC
     * is ours, so there is time; if the app ends in another way, Android starts the service once more and [heal] puts it right.
     */
    fun leaveNow() {
        val h = held ?: return
        held = null
        keepUntil = 0
        val t = Thread {
            sound?.giveBack()
            h.connection?.let { free(it, h.claimed) }
        }
        t.start()
        t.join(900)
        after(h)
    }

    private fun after(h: Held) {
        turns++
        // (the newest wish, on the disk before anything else can end the app)
        save(h.key, sure = true)
        _now.value = Now(if (h.connection == null) "Pretend DAC" else h.name)
        player.outputs.own = null
        player.gain()
        player.session.ownVolume()
        player.session.again()
        player.session.refresh()
    }

    // ---- volume, 0 to 1 (docs/USB-LOUDNESS.md) ----

    /** Chosen by a person; what is heard this moment may still be on its way there. */
    private var level = 0f
    private var shown = 0f
    private var stood = Double.NaN
    private var handAt = 0L
    private var saved = ""
    private var savedAt = 0L

    fun level(): Float = shown

    fun setLevel(v: Float) {
        if (held == null || v.isNaN()) {
            Log.i(TAG, "a level of $v while the DAC is not ours: nothing")
            return
        }
        level = v.coerceIn(0f, 1f)
        shown = level
        handAt = SystemClock.elapsedRealtime()
        sound?.level(level.toDouble())
        player.session.ownLevel(level)
        // (turned down, and the app ended the next moment: it is down the next time too. A finger on its way writes ten times a second)
        if (handAt - savedAt > 100) held?.let { save(it.key, sure = false) }
    }

    fun stepLevel(up: Boolean) {
        // (from what is heard, also in the middle of a gentle start)
        if (SystemClock.elapsedRealtime() - handAt > 300) told()["level"]?.toFloatOrNull()?.let { shown = it }
        setLevel(Loud.step(shown, up))
    }

    /** One step of the DAC's own volume: like a hand on its knob, and it stays there. */
    fun ownStep(up: Boolean) {
        scope.launch(Dispatchers.IO) { sound?.ownStep(up) }
    }

    /** What the driver says of the level, kept for the next time: the level and where the DAC's own volume stood belong together. */
    private fun keep(t: Map<String, String>, sure: Boolean = false) {
        val h = held ?: return
        // (a level is worth nothing without where the DAC's own volume stood: both, or what was kept before)
        if ("goal" !in t) return
        if (SystemClock.elapsedRealtime() - handAt > 400) {
            t["goal"]?.toFloatOrNull()?.let { level = it }
            t["level"]?.toFloatOrNull()?.let { if (kotlin.math.abs(it - shown) > 0.0005f) { shown = it; player.session.ownLevel(it) } }
        }
        stood = t["stood"]?.toDoubleOrNull() ?: Double.NaN
        save(h.key, sure)
    }

    private fun save(key: String, sure: Boolean) {
        val now = "$key $level $stood"
        if (now == saved) return
        saved = now
        savedAt = SystemClock.elapsedRealtime()
        levels.edit().putFloat("level $key", level).apply { if (stood.isNaN()) remove("stood $key") else putFloat("stood $key", stood.toFloat()) }.run { if (sure) commit() else apply() }
    }

    // ---- what is so ----

    private fun told(): Map<String, String> = sound?.told()?.toString(Charsets.UTF_8).orEmpty().split('\t').associate { it.substringBefore('=') to it.substringAfter('=', "") }

    private fun tell() {
        sound?.log()?.toString(Charsets.UTF_8)?.lines()?.filter { it.isNotBlank() }?.forEach { Log.i(TAG, it) }
        val t = told()
        val h = held ?: return
        if (t["gone"] == "1") return lost()
        keep(t)
        val no = t["refused"].orEmpty().ifEmpty { t["failed"]?.takeIf { it != "0" }?.let { "the driver stopped: $it" }.orEmpty() }
        if (no.isNotEmpty()) return fallBack(h, no)
        val says = t["says"].orEmpty()
        val rate = t["rate"]?.toIntOrNull()
        // (a new stream: its first seconds are looked at more often)
        val played = t["played"]?.toLongOrNull() ?: 0
        if (rate != null && played < 2L * rate) watchSoon = SystemClock.elapsedRealtime() + 600
        _now.value = _now.value.copy(stood = stood, path = rate?.let {
            Path(it, t["channels"]?.toIntOrNull() ?: 2, t["bits"]?.toIntOrNull() ?: 16, t["kind"] != "0", t["deeper"] == "1", t["db"]?.toDoubleOrNull() ?: 0.0, "confirmed" in says || "fixed-rate" in says)
        })
    }

    /** One line about what leaves the phone now, in plain words; never more than is known. */
    fun words(s: CoreState): String {
        val p = _now.value.path ?: return t(R.string.usb_ready)
        val a = s.audio
        val form = t(R.string.usb_form, kHz(p.rate), p.bits)
        val made = ArrayList<String>()
        if (s.speed != 1f) made += t(R.string.usb_speed, Player.speedWord(s.speed))
        if (a != null && a.channels > p.channels) made += t(R.string.usb_folded, a.channels, p.channels)
        if (a != null && a.rate > 0 && a.rate != p.rate) made += t(R.string.usb_resampled, kHz(a.rate), kHz(p.rate))
        if (p.deeper) made += t(R.string.usb_rounded, p.bits)
        if (p.db < 0) made += t(R.string.usb_by_app)
        if (!player.undimmed) made += t(R.string.usb_lowered)
        val lossless = a != null && a.codec.uppercase().let { c -> LOSSLESS.any { c.startsWith(it) } }
        return when {
            made.isNotEmpty() -> t(R.string.usb_line, form, listed(made))
            a == null -> form
            lossless && p.whole && p.checked -> t(R.string.list_and, form, t(R.string.usb_untouched))
            lossless -> form
            // (a lossy film has no whole numbers to keep: nothing is claimed)
            else -> t(R.string.usb_line, form, listed(listOfNotNull(t(R.string.usb_decoded, a.codec), if (p.bits < 24) t(R.string.usb_rounded, p.bits) else null)))
        }
    }

    private fun kHz(r: Int) = (if (r % 1000 == 0) (r / 1000).toString() else dec(r / 1000.0, 1)) + " kHz"

    // ---- which device ----

    private fun device(): UsbDevice? = um?.deviceList?.values?.firstOrNull { d ->
        (0 until d.interfaceCount).map(d::getInterface).any { f -> f.interfaceClass == UsbConstants.USB_CLASS_AUDIO && f.interfaceSubclass == 2 && (0 until f.endpointCount).map(f::getEndpoint).any { it.direction == UsbConstants.USB_DIR_OUT } }
    }

    /** What it says of itself, or nothing. */
    private fun plain(d: UsbDevice) = d.productName?.trim().orEmpty().ifEmpty { d.manufacturerName?.trim().orEmpty() }

    /** To be shown, never to be kept: a DAC without a name is called so in the app's language. */
    private fun nameOf(d: UsbDevice) = plain(d).ifEmpty { t(R.string.usb_dac) }

    private fun active(c: UsbDeviceConnection, d: UsbDevice): UsbConfiguration? {
        val all = (0 until d.configurationCount).map(d::getConfiguration)
        all.singleOrNull()?.let { return it }
        val b = ByteArray(1)
        val n = c.controlTransfer(UsbConstants.USB_DIR_IN, 0x08, 0, 0, b, 1, 500)
        return all.firstOrNull { n == 1 && it.id == (b[0].toInt() and 0xff) }
    }

    // ---- emulator tests ----

    fun pretend(on: Boolean, big: Int = 1, stands: Double = 0.0) {
        pretendedOwn = stands
        bad.remove(PRETEND)
        pretended = on
        pretendedBig = big
        look()
    }

    /** A real DAC takes its time to go back to Android: so many milliseconds, as a test. */
    var slowForTest = 0L
    /** The same for taking it. */
    var slowTakeForTest = 0L

    fun pretendDo(path: String?) = sound?.pretendDo(path?.toByteArray()) ?: -9

    fun forTest() = _now.value.let { "lowered=${"%.3f".format(java.util.Locale.ROOT, player.lowered)} visible=${player.visible} resting=$resting taking=${taking.isNotEmpty()} leaving=$leaving mine=${player.focus.mine} own=${it.ours} dac=${it.dac} why=${it.why} words=${words(player.core.state.value)}" } + " " + told().filterKeys { it in setOf("level", "db", "goal", "stood", "queued", "played", "underruns", "dry", "errors", "failed") }.entries.joinToString(" ") { "own.${it.key}=${it.value}" }

    companion object {
        private const val TAG = "ahv-own"
        private const val ALLOWED = "com.audiophileheaven.video.DAC_ALLOWED"
        private const val REST_MS = 5_000L
        private const val HELD = "held now"
        private const val PRETEND = "pretend"
        private val LOSSLESS = listOf("FLAC", "PCM", "ALAC", "TRUEHD", "MLP", "WAVPACK", "TTA", "APE", "MONKEY")
    }
}
