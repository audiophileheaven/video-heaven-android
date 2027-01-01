// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.core.Clarity
import com.audiophileheaven.video.core.Phase
import com.audiophileheaven.video.core.SeekTo
import com.audiophileheaven.video.core.Source
import com.audiophileheaven.video.core.TrackKind
import com.audiophileheaven.video.core.comb.Found
import com.audiophileheaven.video.core.comb.Reader
import com.audiophileheaven.video.core.comb.Weave
import com.audiophileheaven.video.core.mpv.Json
import com.audiophileheaven.video.core.mpv.Mpv
import com.audiophileheaven.video.core.mpv.MpvCore
import com.audiophileheaven.video.play.Combs
import com.audiophileheaven.video.play.Deinterlacing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Files whose number somebody else closes: kept, or Java closes that number once more. */
private val given = ArrayList<java.io.RandomAccessFile>()

/** The mpv core against this PC's libmpv: no picture, no sound card, real files. Skipped where the bridge was not built. */
class MpvCoreTest {
    @org.junit.Before fun speak() = Files.speakEnglish()

    private val media = File(System.getProperty("ahv.media") ?: "")

    // (Android's Uri is an empty shell in plain tests: a Source is made without it, its path is its key)
    private fun source(f: File): Source {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val s = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, Source::class.java) as Source
        for ((n, v) in listOf("name" to f.name, "path" to f.path)) Source::class.java.getDeclaredField(n).apply { isAccessible = true }.set(s, v)
        return s
    }

    private fun until(what: String, s: Double = 8.0, f: () -> Boolean) {
        val end = System.nanoTime() + (s * 1e9).toLong()
        while (!f()) {
            assertTrue("waited $s s for: $what", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    private fun core(vararg more: Pair<String, String>): MpvCore {
        assumeTrue("native/host-test.sh was not run", Mpv.there)
        return MpvCore({ if (!File(it.path!!).exists()) throw java.io.FileNotFoundException() else MpvCore.Address(it.path!!) }, listOf("vo" to "null", "ao" to "null") + more, { "no" }) { println("mpv: $it") }
    }

    /** Looks, less effort and all effort again, in any order: what mpv is told is always one of the four whole sets. */
    @Test(timeout = 60_000) fun looks() {
        assumeTrue("native/host-test.sh was not run", Mpv.there)
        val c = MpvCore({ MpvCore.Address(it.path!!) }, listOf("vo" to "null", "ao" to "null"), { "no" }, shaders = { if (it.level == 2) "/x/${it.word}.glsl" else null }) { println("mpv: $it") }
        val names = listOf("scale", "deband", "deband-threshold", "glsl-shaders", "dither")
        fun now(): List<String?> { Thread.sleep(150); return names.map(c::option) }
        val plain = now()
        println("plain: $plain")
        c.setClarity(Clarity.CLEAN)
        val clean = now()
        assertEquals(listOf(plain[0], "yes"), clean.take(2))
        assertEquals(65.536f, clean[2]!!.toFloat(), 0.01f)
        assertEquals("", clean[3])
        c.setClarity(Clarity.DETAIL)
        assertEquals(clean.take(3) + "/x/Detail.glsl", now().take(4))
        c.easier()
        assertEquals(listOf("bilinear", "no", plain[2], "", "no"), now())
        c.setClarity(Clarity.DRAWN)
        assertEquals("less effort goes first", listOf("bilinear", "no", plain[2], "", "no"), now())
        c.fully()
        assertEquals(clean.take(3) + "/x/Drawn.glsl", now().take(4))
        c.setClarity(Clarity.ORIGINAL)
        assertEquals(plain, now())
        c.release()
    }

    private fun file(name: String): Source {
        val f = media.walk().firstOrNull { it.isFile && name in it.name }
        assumeTrue("no test clip $name", f != null)
        return source(f!!)
    }

    @Test fun json() {
        assertEquals(listOf(1.0, true, null, "a\"é\n", mapOf("k" to listOf(-2.5e3))), Json.read(""" [1, true, null, "a\"\u00e9\n", {"k":[-2.5e3]}] """))
        for (bad in listOf("", "[", "{\"a\"}", "[1,]", "tru", "\"", "[1] 2", "[".repeat(5000))) assertEquals(bad.take(9), null, Json.read(bad))
    }

    @Test fun mpvsWords() {
        val c = com.audiophileheaven.video.subs.SubText.plain(0, 1, MpvCore.simple("{\\an8}{\\i1}One{\\i0}\\Ntwo\\hthree"))
        assertEquals("One\ntwo\u00A0three", c.text)
        assertTrue(c.runs[0].italic && !c.runs.last().italic)
        assertEquals(8, c.align)
    }

    @Test(timeout = 60_000) fun plays() {
        val c = core()
        val a = file("01 Two sounds")
        c.load(a, 0, true)
        assertEquals(Phase.OPENING, c.state.value.phase)
        until("the first picture") { c.state.value.let { it.phase == Phase.READY && !it.waiting && it.durationMs > 0 && it.video != null && it.audio != null } }
        val s = c.state.value
        println("$s")
        assertEquals(a.path, s.key)
        assertEquals(2, s.tracks.count { it.kind == TrackKind.AUDIO })
        assertTrue(s.tracks.count { it.kind == TrackKind.SUBTITLE } >= 2)
        assertTrue(s.chapters.size > 1)
        // time runs
        val t = c.positionMs()
        Thread.sleep(600)
        assertTrue("from $t to ${c.positionMs()}", c.positionMs() - t in 400..900)
        // paused: it stands
        c.setPaused(true)
        Thread.sleep(200)
        val p = c.positionMs()
        Thread.sleep(300)
        assertEquals(p, c.positionMs())
        // an exact seek, paused
        c.seek(5_000, SeekTo.EXACT)
        assertEquals(5_000, c.positionMs())
        until("the seek") { !c.state.value.seeking }
        Thread.sleep(100)
        assertTrue("at ${c.positionMs()}", c.positionMs() in 4_900..5_100)
        // steps always go their way
        c.seek(c.positionMs() + 3_000, SeekTo.FORWARD)
        until("the step") { !c.state.value.seeking }
        Thread.sleep(100)
        assertTrue("ahead to ${c.positionMs()}", c.positionMs() > 5_100)
        // the other sound
        val other = c.state.value.tracks.first { it.kind == TrackKind.AUDIO && !it.selected }
        c.selectSound(other.id)
        until("the other sound") { c.state.value.tracks.any { it.id == other.id && it.selected } }
        // plain words are ours, ASS is mpv's
        val plain = c.state.value.tracks.first { it.kind == TrackKind.SUBTITLE && it.codec == "SRT" }
        c.setPaused(false)
        c.selectSubtitles(plain.id)
        c.seek(0, SeekTo.EXACT)
        until("words") { c.cues(0).isNotEmpty() }
        println("cue: ${c.cues(0)}")
        assertTrue(!c.drawsSubtitles && '\\' !in c.cues(0)[0].text)
        val ass = c.state.value.tracks.firstOrNull { it.kind == TrackKind.SUBTITLE && it.codec == "ASS" }
        if (ass != null) {
            c.selectSubtitles(ass.id)
            until("ASS by mpv") { c.drawsSubtitles && c.cues(0).isEmpty() }
        }
        c.selectSubtitles(null)
        until("no subtitles") { c.state.value.tracks.none { it.kind == TrackKind.SUBTITLE && it.selected } }
        c.release()
    }

    /** Every picture shape the app is told about, in order: an upright film never lies down first. */
    @Test(timeout = 60_000) fun turnedFromTheStart() {
        val c = core()
        val seen = java.util.Collections.synchronizedList(ArrayList<Float>())
        var on = true
        val upright = file("turned.mp4")
        val t = Thread { var last: Any? = null; while (on) c.state.value.let { s -> if (s.key == upright.path && s.video != null && s.video !== last) { last = s.video; seen += s.video.aspect } } }.apply { start() }
        c.load(file("02 Wide film"), 0, true)
        until("open") { c.state.value.let { it.phase == Phase.READY && !it.waiting && it.video != null } }
        c.load(upright, 0, true)
        until("open") { c.state.value.let { it.phase == Phase.READY && !it.waiting && it.video != null } }
        Thread.sleep(300)
        on = false; t.join()
        println("shapes: $seen")
        assertTrue("$seen", seen.isNotEmpty() && seen.all { it < 1f })
        c.release()
    }

    /** Paused, taken to the very end, then played: that is the end. A film with sound says nothing of its own then. */
    @Test(timeout = 60_000) fun endsWhenPausedAtItsEnd() {
        for (name in listOf("05 Sixty frames", "02 Wide film", "h264-aac.mp4", "soundonly.mp4")) {
            val c = core()
            c.load(file(name), 0, true)
            until("open $name") { c.state.value.let { it.phase == Phase.READY && !it.waiting && it.durationMs > 0 } }
            c.setPaused(true)
            c.seek(c.state.value.durationMs - 1, SeekTo.EXACT)
            until("the seek in $name") { !c.state.value.seeking }
            Thread.sleep(300)
            assertEquals("$name still waits", Phase.READY, c.state.value.phase)
            c.setPaused(false)
            until("the end of $name", 5.0) { c.state.value.phase == Phase.ENDED }
            // and from there again from the start
            c.setPaused(false)
            until("$name again") { c.state.value.let { it.phase == Phase.READY && !it.seeking } && c.positionMs() in 1..3_000 }
            c.release()
        }
    }

    /** A step ahead where no keyframe comes any more goes to the place itself, not to the end of the film. */
    @Test(timeout = 60_000) fun stepsAheadPastTheLastKeyframe() {
        val c = core()
        val t0 = System.nanoTime()
        val watch = Thread { var l = ""; while (!Thread.interrupted()) { val x = c.state.value.let { "${it.phase} paused=${it.paused} seeking=${it.seeking} waiting=${it.waiting}" }; if (x != l) { l = x; println("%5d ms %s at %d".format((System.nanoTime() - t0) / 1_000_000, x, c.positionMs())) } } }.apply { start() }
        c.load(file("one keyframe.mp4"), 0, true)
        until("open") { c.state.value.let { it.phase == Phase.READY && !it.waiting && it.durationMs > 0 } }
        for (paused in listOf(false, true)) {
            c.setPaused(paused)
            c.seek(3_000, SeekTo.EXACT)
            until("there") { !c.state.value.seeking }
            c.seek(13_000, SeekTo.FORWARD)
            Thread.sleep(100)
            until("the step") { !c.state.value.seeking }
            Thread.sleep(200)
            assertEquals(Phase.READY, c.state.value.phase)
            assertTrue("paused $paused: at ${c.positionMs()}", c.positionMs() in 12_800..14_500)
        }
        watch.interrupt()
        c.release()
    }

    @Test(timeout = 60_000) fun lessEffortAndBack() {
        val c = core()
        c.load(file("02 Wide film"), 0, true)
        until("open") { c.state.value.let { it.phase == Phase.READY && !it.waiting } }
        val before = c.option("scale") to c.option("dither")
        assertTrue(c.easier() && !c.easier())
        until("less") { c.option("scale") == "bilinear" }
        c.fully()
        until("all again") { c.option("scale") to c.option("dither") == before }
        println("usual: $before")
        assertTrue(c.easier())
        c.release()
    }

    @Test(timeout = 60_000) fun endsAndStartsAgain() {
        val c = core()
        c.load(file("02 Wide film"), 0, true)
        until("open") { c.state.value.phase == Phase.READY && !c.state.value.waiting && c.state.value.durationMs > 0 }
        c.seek(c.state.value.durationMs - 700, SeekTo.EXACT)
        until("the end") { c.state.value.phase == Phase.ENDED }
        assertTrue(!c.state.value.paused)
        c.setPaused(true)
        c.setPaused(false)
        until("from the start") { c.state.value.let { it.phase == Phase.READY && !it.seeking } && c.positionMs() < 3_000 }
        val t = c.positionMs()
        Thread.sleep(500)
        assertTrue(c.positionMs() > t)
        assertEquals(Phase.READY, c.state.value.phase)
        c.release()
    }

    /** Nothing goes to mpv before it can draw, and only the last file asked for then. What was replaced is let go of. */
    @Test(timeout = 60_000) fun waitsUntilItCanDraw() {
        assumeTrue("native/host-test.sh was not run", Mpv.there)
        val dropped = java.util.Collections.synchronizedList(ArrayList<String>())
        val c = MpvCore({ MpvCore.Address(it.path!!) { dropped.add(it.name) } }, listOf("ao" to "null"), { "no" }) { println("mpv: $it") }
        val a = file("06 No sound")
        val b = file("02 Wide film")
        c.load(a, 0, true)
        c.load(b, 0, true)
        Thread.sleep(400)
        assertEquals(Phase.OPENING, c.state.value.phase)
        assertEquals(listOf(a.name), dropped.toList())
        c.stop()
        assertEquals(listOf(a.name, b.name), dropped.toList())
        c.release()
    }

    /** A film whose sound goes on after its picture is over only when the last of it was heard (then the next film may begin). */
    @Test(timeout = 60_000) fun heardToItsEnd() {
        val c = core()
        val from = System.nanoTime()
        c.load(file("long sound.mp4"), 0, true)
        until("its end", 12.0) { c.state.value.phase == Phase.ENDED }
        val s = (System.nanoTime() - from) / 1e9
        c.release()
        assertTrue("four seconds of sound were over after $s", s >= 3.97)
    }

    /** A file that was cut off: a jump to where nothing is any more ends it, it does not wait for ever. */
    @Test(timeout = 60_000) fun endsWhereTheDataEnds() {
        val c = core()
        for (paused in listOf(false, true)) {
            c.load(file("cut off.mkv"), 0, true)
            until("the first picture") { c.state.value.let { it.phase == Phase.READY && !it.waiting && it.video != null } }
            if (paused) c.setPaused(true)
            c.seek(11_300, SeekTo.FORWARD)
            until("its end (paused: $paused)", 6.0) { c.state.value.phase == Phase.ENDED || paused && !c.state.value.seeking }
        }
        c.release()
    }

    @Test fun seesWhetherThereIsAPicture() {
        assertEquals(null, MpvCore.picture("""[{"type":"audio","id":1,"selected":true}]"""))
        assertEquals(true, MpvCore.picture("""[{"type":"video","id":1,"selected":true},{"type":"audio","id":1}]"""))
        assertEquals(false, MpvCore.picture("""[{"type":"video","id":1,"selected":false}]"""))
        // (made for Dolby Vision alone: of the picture that is shown, and also while it rests because the screen is off)
        assertEquals(5, MpvCore.dolby("""[{"type":"video","id":1,"selected":true,"dolby-vision-profile":5,"dolby-vision-level":4,"dolby-vision-alone":true},{"type":"audio","id":1}]"""))
        assertEquals(5, MpvCore.dolby("""[{"type":"video","id":1,"selected":false,"dolby-vision-profile":5,"dolby-vision-alone":true}]"""))
        assertEquals(10, MpvCore.dolby("""[{"type":"video","id":1,"selected":true,"dolby-vision-profile":10,"dolby-vision-alone":true}]"""))
        assertEquals("the one that is shown", 0, MpvCore.dolby("""[{"type":"video","id":1,"dolby-vision-profile":5,"dolby-vision-alone":true},{"type":"video","id":2,"selected":true}]"""))
        assertEquals("with an ordinary picture", 0, MpvCore.dolby("""[{"type":"video","id":1,"selected":true,"dolby-vision-profile":8,"dolby-vision-alone":false}]"""))
        for (t in listOf("", "[]", """[{"type":"video","id":1,"selected":true}]""", """[{"type":"audio","id":1,"dolby-vision-profile":5,"dolby-vision-alone":true}]""")) assertEquals(t, 0, MpvCore.dolby(t))
    }

    /** Steps go their way also when the last one landed beyond the next one's goal. */
    @Test(timeout = 60_000) fun stepsNeverTurnBack() {
        val c = core()
        c.load(file("A whole concert"), 60_000, false)
        until("open") { c.state.value.phase == Phase.READY && !c.state.value.seeking && !c.state.value.waiting && c.state.value.durationMs > 0 }
        var at = c.positionMs()
        val from = at
        for (i in 1..4) {
            c.seek(from + i * 1_000, SeekTo.FORWARD)
            until("step $i") { !c.state.value.seeking }
            Thread.sleep(60)
            assertTrue("step $i: from $at to ${c.positionMs()}", c.positionMs() >= at)
            at = c.positionMs()
        }
        assertTrue(at > from)
        c.release()
    }

    /** mpv tells only what changed: a second file just like the first must still have its length, tracks and codecs. */
    @Test(timeout = 60_000) fun twins() {
        val c = core()
        val one = file("05 Sixty")
        val two = File.createTempFile("ahv", ".mp4").also { File(one.path!!).copyTo(it, overwrite = true) }
        var first: com.audiophileheaven.video.core.CoreState? = null
        for (f in listOf(one, source(two), one)) {
            c.load(f, 0, true)
            until("all of it") { c.state.value.let { it.key == f.path && !it.waiting && it.durationMs > 0 && it.video != null && it.audio != null && it.tracks.isNotEmpty() } }
            assertTrue("starts at ${c.positionMs()}", c.positionMs() < 1500)
            val s = c.state.value.copy(key = "", dropped = 0)
            if (first == null) first = s else assertEquals(first, s)
            Thread.sleep(300)
        }
        c.release()
        two.delete()
    }

    @Test(timeout = 60_000) fun quickSkipsAndBadFiles() {
        val c = core()
        val good = listOf("02 Wide film", "05 Sixty", "06 No sound", "10 #weird").map(::file)
        repeat(3) { for (g in good) { c.load(g, 0, true); Thread.sleep((0L..60L).random()) } }
        until("the last one asked for") { c.state.value.let { it.key == good.last().path && it.phase == Phase.READY && !it.waiting } }
        Thread.sleep(500)
        assertEquals(Phase.READY, c.state.value.phase)
        assertTrue(c.positionMs() > 200)
        // no video at all, then a file that is gone, then a good one right after
        val text = File.createTempFile("ahv", ".mp4").apply { writeText("not a video, ".repeat(500)) }
        c.load(source(text), 0, true)
        until("the refusal") { c.state.value.phase == Phase.FAILED }
        println("refused: ${c.state.value.error}")
        c.load(source(File("/nowhere/x.mp4")), 0, true)
        assertEquals(Phase.FAILED, c.state.value.phase)
        c.load(source(text), 0, true)
        c.load(good[0], 3_000, false)
        until("the good one, paused at 3 s") { c.state.value.let { it.key == good[0].path && it.phase == Phase.READY && !it.seeking && it.durationMs > 0 } && c.positionMs() in 2_500..3_500 }
        Thread.sleep(300)
        assertEquals(null, c.state.value.error)
        assertTrue(c.state.value.paused)
        c.stop()
        until("nothing") { c.state.value.phase == Phase.IDLE }
        c.release()
        text.delete()
    }

    // ---- comb lines ----

    private fun comb(name: String) = File(media, "Comb/$name.mkv").also { assumeTrue("no test clip $name", it.isFile) }

    private fun found(f: File): Found {
        assumeTrue("native/host-test.sh was not run", Reader.there)
        val r = Reader()
        val h = r.make()
        val fd = java.io.RandomAccessFile(f, "r")
        // (the reader closes the number it is given; Java must not close it once more later, when it is somebody else's)
        given += fd
        val n = java.io.FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }.getInt(fd.fd)
        assertEquals(0, r.open(h, n, 0.0, Reader.TALLEST))
        while (r.look(h) > 0) Unit
        val v = Found.read(r.told(h).toString(Charsets.UTF_8))!!
        r.free(h)
        return v
    }

    private fun MpvCore.there(f: File) = until("the first picture of ${f.name}") { state.value.let { it.key == f.path && it.phase == Phase.READY && !it.waiting && it.video != null } }
    private fun MpvCore.vf() = option("vf").orEmpty()

    @Test(timeout = 120_000) fun combLines() {
        val c = core()
        val whole = file("02 Wide film")
        // an ordinary film: not one option, before and after
        fun ordinary(when_: String) {
            c.load(whole, 0, true)
            c.there(File(whole.path!!))
            assertEquals(when_, listOf("", "auto", "yes", "0.000000"), listOf(c.vf(), c.option("deinterlace"), c.option("hr-seek-framedrop"), c.option("hr-seek-demuxer-offset")))
            assertEquals(when_, null, c.state.value.video!!.note)
            assertEquals(when_, 1f, c.state.value.video!!.pictures)
        }
        ordinary("first")
        for ((name, rate, word) in listOf(Triple("tv-1080-tff-baked", 59.94f, "mode=send_field:parity=tff"), Triple("tv-576-bff-dv", 50f, "parity=bff"), Triple("film-1080-tff-baked", 23.976f, "decimate"), Triple("shifted-576-baked", 25f, "fieldmatch"))) {
            val f = comb(name)
            val s = source(f)
            // known from another time: right from its first picture on
            c.setComb(f.path, Combs.plan(Deinterlacing.AUTOMATIC, -1, found(f), 0f, 0, false))
            c.load(s, 0, true)
            c.there(f)
            assertTrue("$name: ${c.vf()}", word in c.vf())
            assertEquals("no", c.option("deinterlace"))
            // (the same said once more, as after its first picture: the filters are not made anew)
            val first = c.vf()
            c.setComb(f.path, Combs.plan(Deinterlacing.AUTOMATIC, -1, found(f), 0f, 0, false))
            Thread.sleep(1500)
            assertEquals(name, first, c.vf())
            val shown = c.option("estimated-vf-fps")!!.toFloat()
            println("$name: ${c.state.value.video} shown $shown a second, dropped ${c.state.value.dropped}")
            assertEquals("$name shows", rate, shown, 0.6f)
            assertEquals(name, rate, c.state.value.video!!.rate, 0.01f)
            // the lighter way, while it plays
            c.setComb(f.path, Combs.plan(Deinterlacing.AUTOMATIC, -1, found(f), 0f, 0, true))
            until("$name lighter") { "send_frame:parity" in c.vf() && "decimate" !in c.vf() }
            // and left as it is
            c.setComb(f.path, Combs.plan(Deinterlacing.OFF, -1, null, 0f, 0, false))
            until("$name off") { c.vf().isEmpty() }
            Thread.sleep(200)
            assertTrue(!c.state.value.waiting && c.state.value.error == null)
        }
        ordinary("after them")
        c.release()
    }

    /** Found out while it plays; and a film that turns into television, both ways and with jumps. */
    @Test(timeout = 120_000) fun combLinesThatChange() {
        val c = core()
        val f = comb("film-then-tv")
        val all = found(f)
        println(all)
        assertEquals(listOf(Weave.FILM, Weave.TELEVISION, Weave.FILM), all.parts.map { it.weave })
        val plan = Combs.plan(Deinterlacing.AUTOMATIC, -1, all, 0f, 0, false)!!
        c.load(source(f), 6_000, true)
        c.there(f)
        assertEquals("", c.vf())
        c.setComb(f.path, plan)
        until("the film's filters") { "decimate" in c.vf() }
        assertTrue("put in while it plays: no picture is held back", "gte(n,4)" !in c.vf())
        val turns = plan.parts[1].from * 1000
        until("television", 6.0) { "send_field" in c.vf() }
        assertTrue("at ${c.positionMs()} for $turns", c.positionMs() in (turns - 400).toLong()..(turns + 250).toLong())
        // (mpv's own measure takes some pictures to come round)
        until("60 pictures a second", 4.0) { c.option("estimated-vf-fps")!!.toFloat() in 58f..62f }
        assertEquals(59.94f, c.state.value.video!!.rate, 0.01f)
        // a jump back into the film: its filters are there before the picture is
        c.seek(2_000, SeekTo.EXACT)
        until("the jump") { !c.state.value.seeking }
        assertTrue(c.vf(), "decimate" in c.vf() && "gte(n,4)" in c.vf())
        assertTrue("at ${c.positionMs()}", c.positionMs() in 1_900..2_200)
        // paused, the same moment stays when somebody chooses otherwise
        c.setPaused(true)
        Thread.sleep(300)
        val at = c.positionMs()
        c.setComb(f.path, Combs.plan(Deinterlacing.TELEVISION, -1, all, 0f, 0, false))
        until("by hand") { "send_field" in c.vf() }
        Thread.sleep(600)
        assertTrue("from $at to ${c.positionMs()}", c.positionMs() - at in -45..45)
        assertEquals(Phase.READY, c.state.value.phase)
        // told in the middle of a jump: the jump still lands where it goes, and the filters are those of that place
        c.seek(12_000, SeekTo.EXACT)
        c.setComb(f.path, plan)
        until("the jump, told meanwhile") { !c.state.value.seeking && plan.at(c.positionMs() / 1000.0).let { p -> if (p.weave == Weave.TELEVISION) "send_field" in c.vf() else "fieldmatch" in c.vf() } }
        assertTrue("at ${c.positionMs()}", c.positionMs() in 11_900..12_200)
        // found while there is no picture: it comes back with its filters
        c.setPaused(false)
        c.setComb(f.path, null)
        c.setPicture(false)
        Thread.sleep(500)
        c.setComb(f.path, Combs.plan(Deinterlacing.TELEVISION, -1, all, 0f, 0, false))
        c.setPicture(true)
        until("60 pictures a second again", 6.0) { "send_field" in c.vf() && (c.option("estimated-vf-fps")?.toFloatOrNull() ?: 0f) in 58f..62f }
        c.release()
    }
}
