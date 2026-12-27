// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import com.audiophileheaven.video.play.Level
import com.audiophileheaven.video.play.Steps
import com.audiophileheaven.video.ui.Way
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The volume over outputs that do what Android's do, the odd ones included. */
class LevelTest {
    /** One thing that sounds. [does]: what it makes of the step it is asked for; [gives]: how loud it is at a step (straight, for the test). */
    private class Out(val name: String, var stands: Int, val does: (Int, Int) -> Int = { asked, _ -> asked }, val gives: (Int) -> Float = { it / 15f })

    /** The phone with what is plugged in, and an ear: sound lowered at one moment reaches the output 300 ms later, Android's step at once. */
    private class Desk(vararg val outs: Out, override val fixed: Boolean = false, kept: Map<String, String> = emptyMap()) : Steps {
        override val most = 15
        var plays = outs[0]
        var asked = 0
        /** Is the app's news of another output still on its way? */
        var late = false
        override var at: Int
            get() = plays.stands
            set(v) { asked++; plays.stands = plays.does(v, plays.stands); hear() }
        var share = 1f
        var ease = 1f
        var clock = 0L
        private val waiting = ArrayList<Pair<Long, () -> Unit>>()
        private val way = ArrayList<Pair<Long, Float>>()
        var loudest = 0f
        var gentle = 0
        var refused = 0
        /** Our own USB driver has the DAC. */
        var ours = false
        // (as in the player: asking where the sound goes brings the news of it at once, before the answer)
        val level: Level = Level(this, { share = it; note() }, { ms, f -> waiting += clock + ms to f }, { gentle++; ease = 0.06f; note() }, { if (ours) null else plays.name.also { hears(it) } })
        private fun hears(name: String) = level.goesTo(name)

        private fun note() { way += clock to share * ease; hear() }
        fun hear(): Float = (plays.gives(plays.stands) * (way.lastOrNull { it.first <= clock - 300 }?.second ?: way.firstOrNull()?.second ?: 1f)).also { loudest = maxOf(loudest, it) }
        fun pass(ms: Long) {
            repeat((ms / 10).toInt()) {
                clock += 10
                waiting.filter { it.first <= clock }.forEach { waiting -= it; it.second() }
                hear()
            }
        }
        fun easeOver() { ease = 1f; note(); pass(1000); loudest = 0f }
        /** Another output takes over; [news]: the app is told at once. */
        fun plug(o: Out, news: Boolean = true) {
            plays = o
            if (news) level.goesTo(o.name)
        }
        init {
            level.onRefused = { refused++ }
            level.keep(kept)
            level.goesTo(plays.name)
            pass(1500)
            loudest = 0f
        }
    }

    private val either = { asked: Int, _: Int -> if (asked == 0) 0 else 15 }
    private val deaf = { _: Int, _: Int -> 0 }
    private fun speaker(at: Int = 8) = Out("phone", at)
    private fun tv(at: Int = 15) = Out("tv:a", at, either)
    /** Reads 0 and plays at full. */
    private fun mute() = Out("tv:b", 0, deaf) { 1f }

    @Test fun anOrdinaryOutputStandsWhereItIsPut() {
        val d = Desk(speaker())
        assertEquals(8 / 15f, d.level.now(), 1e-6f)
        for (i in 0..200) {
            val v = i / 200f
            d.level.to(v)
            assertEquals(v, d.level.now(), 1e-4f)
            assertEquals(v, d.at * d.share / 15f, 1e-4f)
            assertFalse(d.level.alone)
        }
        d.level.to(0f)
        assertEquals(0, d.at)
        assertEquals(1f / 15, d.level.step(true), 1e-6f)
        assertEquals(2f / 15, d.level.step(true), 1e-6f)
        assertEquals(1f / 15, d.level.step(false), 1e-6f)
        assertEquals(0, d.refused)
    }

    @Test fun hdmiThatIsEitherFullOrMutedIsNeverLouderThanAsked() {
        // 0.3.1: 4 % asked, Android takes the full step, the app left 60 % of it
        val d = Desk(tv())
        assertEquals(1f, d.level.now(), 0f)
        d.level.to(0.04f)
        assertEquals(0.04f, d.level.now(), 1e-4f)
        assertEquals(0.04f, d.at / 15f * d.share, 1e-4f)
        assertTrue(d.level.alone)
        assertEquals(1, d.refused)
        val asked = d.asked
        for (v in listOf(0.5f, 0.2f, 0f, 0.31f, 1f)) {
            d.level.to(v)
            assertEquals(v, d.level.now(), 1e-4f)
            assertEquals(v, d.share, 1e-4f)
        }
        assertEquals("Android is left alone from then on", asked, d.asked)
        assertEquals(1, d.refused)
    }

    @Test fun mutedHdmiComesBackWithoutABlast() {
        // muted here, or found muted
        for (d in listOf(Desk(tv()).also { it.level.to(0f) }, Desk(tv(0)))) {
            assertEquals(0f, d.level.now(), 0f)
            d.pass(1000)
            d.loudest = 0f
            // (a finger: many small steps up)
            for (i in 1..10) { d.level.to(i / 100f); d.pass(20) }
            assertEquals(0.1f, d.level.now(), 1e-4f)
            d.pass(2000)
            assertEquals(0.1f, d.hear(), 1e-3f)
            assertTrue("heard ${d.loudest}", d.loudest <= 0.101f)
        }
    }

    @Test fun mutedHereAndTurnedUpElsewhere() {
        val o = Out("bt:x", 6)
        val d = Desk(o)
        d.level.to(0f)
        assertEquals(0f, d.share, 0f)
        assertEquals(0f, d.level.now(), 0f)
        // the phone's own panel
        o.stands = 5
        assertEquals(5 / 15f, d.level.now(), 1e-6f)
        assertEquals(1f, d.share, 0f)
        assertEquals("gently", 1, d.gentle)
        // while something else was plugged in
        val e = Desk(Out("bt:x", 6), speaker(3))
        e.level.to(0f)
        e.plug(e.outs[1])
        e.outs[0].stands = 4
        e.plug(e.outs[0])
        assertEquals(4 / 15f, e.level.now(), 1e-6f)
    }

    @Test fun aKeyHeldDownDoesNotAddUpUnheard() {
        val d = Desk(tv())
        d.level.to(0f)
        d.pass(1000)
        repeat(8) { d.level.step(true); d.pass(50) }
        assertEquals(1f / 15, d.level.now(), 1e-4f)
        d.pass(1000)
        assertEquals(2f / 15, d.level.step(true), 1e-4f)
    }

    @Test fun anOutputThatReads0IsAskedInSilence() {
        // 0.3.1: 0 % for good, whatever is asked, and it cannot be turned down
        val d = Desk(speaker(5), mute())
        d.plug(d.outs[1])
        assertEquals("a moment's silence", 0f, d.share, 0f)
        d.pass(1500)
        assertEquals(1f, d.level.now(), 0f)
        assertTrue(d.level.alone)
        assertEquals("it plays far louder than the speaker did", 1, d.gentle)
        assertEquals(14f / 15, d.level.step(false), 1e-5f)
        d.level.to(0f)
        d.pass(400)
        assertEquals(0f, d.hear(), 0f)
        d.level.to(0.3f)
        assertEquals(0.3f, d.share, 1e-5f)
    }

    @Test fun downIsHeardEvenWhileItIsAsked() {
        val d = Desk(speaker(5), mute())
        d.plug(d.outs[1])
        d.pass(100)
        // "0 %" and it is too loud: down
        d.level.step(false)
        d.pass(1500)
        assertEquals(0f, d.level.now(), 0f)
        assertEquals(0f, d.hear(), 0f)
        assertTrue(d.level.step(true) > 0)
    }

    @Test fun anOutputThatIsReallyAt0() {
        val d = Desk(speaker(5), Out("bt:x", 0))
        d.plug(d.outs[1])
        d.pass(1500)
        assertEquals(0f, d.level.now(), 0f)
        assertEquals(0, d.at)
        assertFalse(d.level.alone)
        assertEquals(0, d.gentle)
        assertEquals(1f / 15, d.level.step(true), 1e-5f)
        assertEquals(1f, d.share, 0f)
    }

    @Test fun thePhoneHeldSilentSaysSoAndComesBack() {
        // "do not disturb": the phone's own speaker reads 0 and means it
        var quiet = true
        val d = Desk(Out("phone", 0, { a, was -> if (quiet) was else a }))
        assertEquals("not 100 %", 0f, d.level.step(true), 0f)
        assertEquals(1, d.refused)
        assertFalse(d.level.alone)
        quiet = false
        assertEquals(1f / 15, d.level.step(true), 1e-5f)
        assertEquals(1f / 15, d.at / 15f * d.share, 1e-5f)
    }

    @Test fun oneThatAnswersAfterAllIsOrdinaryAgainAndBeginsQuietly() {
        var asleep = true
        val o = Out("bt:x", 0, { a, _ -> if (asleep) 0 else a })
        val d = Desk(speaker(2), o)
        d.plug(o)
        d.pass(1500)
        assertEquals(1f, d.level.now(), 0f)
        asleep = false
        d.level.step(true)
        assertEquals(1f / 15, d.level.now(), 1e-5f)
        assertFalse(d.level.alone)
        // moved by somebody else: what the app lowered stays
        asleep = true
        o.stands = 0
        val e = Desk(speaker(2), o)
        e.plug(o)
        e.pass(1500)
        e.level.to(0.4f)
        asleep = false
        o.stands = 6
        assertEquals(6 * 0.4f / 15, e.level.now(), 1e-5f)
        assertFalse(e.level.alone)
    }

    @Test fun aVolumeThatMayNotMoveIsLoweredHere() {
        val d = Desk(Out("phone", 9, { _, was -> was }))
        d.level.to(0.2f)
        assertEquals(0.2f, d.level.now(), 1e-4f)
        assertEquals(0.2f, 9 / 15f * d.share, 1e-4f)
        d.level.to(1f)
        assertEquals("no more than Android allows", 0.6f, d.level.now(), 1e-4f)
        d.level.to(0f)
        assertEquals(0f, d.share, 0f)
        d.level.to(0.4f)
        assertEquals(0.4f, d.level.now(), 1e-4f)
    }

    @Test fun aDeviceWithoutAVolumeKeepsItsShareAcrossOutputs() {
        val still = { _: Int, was: Int -> was }
        val d = Desk(Out("phone", 15, still), Out("bt:x", 15, still), fixed = true)
        assertEquals(1f, d.level.now(), 0f)
        d.level.to(0.1f)
        assertEquals(0.1f, d.level.now(), 0f)
        d.pass(1000)
        d.loudest = 0f
        d.plug(d.outs[1])
        d.pass(1000)
        assertEquals(0.1f, d.level.now(), 0f)
        assertTrue("heard ${d.loudest}", d.loudest <= 0.101f)
        assertEquals(0, d.asked)
    }

    @Test fun aTelevisionComesBackAsItWasLeft() {
        for (told in listOf(true, false)) {
            val d = Desk(tv(), speaker(5))
            d.level.to(0.2f)
            d.pass(1000)
            d.plug(d.outs[1], news = told)
            // (the bar asks before the news of the change has come)
            assertEquals(5 / 15f, d.level.now(), 1e-6f)
            d.level.goesTo("phone")
            assertEquals("the speaker begins gently", 1, d.gentle)
            d.easeOver()
            d.plug(d.outs[0], news = told)
            d.level.goesTo("tv:a")
            assertEquals(0.2f, d.level.now(), 1e-6f)
            d.pass(2000)
            assertEquals(0.2f, d.share, 1e-6f)
            assertEquals(0.2f, d.hear(), 1e-4f)
            assertTrue("told $told: heard ${d.loudest}", d.loudest <= 0.334f)
        }
    }

    @Test fun aTelevisionThatFlapsIsNotLeftSilent() {
        for (gap in listOf(50L, 200L, 650L, 900L)) {
            val d = Desk(tv(), speaker(8))
            d.level.to(0.2f)
            d.pass(1000)
            d.plug(d.outs[1])
            d.easeOver()
            d.plug(d.outs[0]); d.pass(gap)
            d.plug(d.outs[1]); d.pass(gap)
            d.plug(d.outs[0]); d.pass(2000)
            assertEquals("$gap", 15, d.at)
            assertEquals(0.2f, d.level.now(), 1e-6f)
            d.easeOver()
            assertEquals(0.2f, d.hear(), 1e-4f)
            assertTrue(d.loudest <= 8 / 15f + 1e-3f)
        }
    }

    @Test fun oneThatIsAskedAndFlapsIsAskedAgain() {
        for (gap in listOf(50L, 300L, 650L)) {
            val d = Desk(speaker(5), mute())
            d.plug(d.outs[1]); d.pass(gap)
            d.plug(d.outs[0]); d.pass(gap)
            d.plug(d.outs[1]); d.pass(2000)
            assertEquals("$gap", 1f, d.level.now(), 0f)
            assertEquals(Level.Kind.DEAF, d.level.kind)
        }
    }

    @Test fun aTelevisionPulledInTheLastMomentIsStillOwedItsStep() {
        // (0.3.2: Android's step was read when it was the speaker's already, and taken for the television's: that came back silent)
        for (pulled in listOf(100L, 400L, 650L, 690L)) for (news in listOf(20L, 60L, 100L)) {
            val tv = tv()
            val phone = speaker()
            val d = Desk(tv)
            d.level.to(0.3f)
            d.plug(phone)
            d.pass(2000)
            d.plug(tv)
            assertEquals("silent until what was lowered less has gone by", 0, tv.stands)
            d.pass(pulled)
            // Android plays on the phone again, the app hears of it a moment later
            d.plug(phone, news = false)
            d.pass(news)
            d.level.goesTo(phone.name)
            d.pass(2000)
            assertEquals("the phone's own step is not touched", 8, phone.stands)
            assertEquals(8 / 15f, d.level.now(), 1e-4f)
            d.loudest = 0f
            d.plug(tv)
            d.pass(1500)
            val what = "pulled after $pulled ms, heard of it $news ms later"
            assertEquals(what, 15, tv.stands)
            assertEquals(what, 0.3f, d.level.now(), 1e-4f)
            assertTrue("$what: ${d.loudest}", d.loudest <= 0.3f + 1e-3f)
        }
    }

    /** [tv], left at 90 %, is plugged in and pulled again [pulled] ms later, in the last moment of its silence; from then on Android plays on [next]. Up to the end of the 0.7 s. */
    private fun pulledLate(tv: Out, next: Out, pulled: Long, kept: Map<String, String> = emptyMap()): Desk {
        val d = Desk(speaker(15), kept = kept + (tv.name to Desk(tv()).also { it.level.to(0.9f) }.level.kept().getValue("tv:a")))
        d.plug(tv)
        assertEquals("silent at first", 0, tv.stands)
        d.pass(pulled)
        d.plug(next, news = false)
        d.pass(690 - pulled)
        // (the moment itself, which brings the news: until then the other one plays with what was meant for this, whoever is asked. From here on it counts)
        d.pass(10)
        d.loudest = 0f
        return d
    }
    private fun leftAt(share: Float) = Desk(tv()).also { it.level.to(share) }.level.kept().getValue("tv:a")

    @Test fun anotherTelevisionInTheLastMomentIsNoLouderThanItWasLeft() {
        for (pulled in listOf(630L, 660L, 680L)) {
            val other = Out("tv:c", 15, either)
            val d = pulledLate(tv(), other, pulled, mapOf("tv:c" to leftAt(0.1f)))
            assertEquals("silent at once", 0, other.stands)
            d.pass(2000)
            assertTrue("pulled after $pulled ms: ${d.loudest}", d.loudest <= 0.1f + 1e-3f)
            assertEquals(15, other.stands)
            assertEquals(0.1f, d.level.now(), 1e-4f)
        }
    }

    @Test fun anotherTelevisionThatIsMutedStaysMuted() {
        for (pulled in listOf(630L, 660L, 680L)) {
            val other = Out("tv:c", 0, either)
            val d = pulledLate(tv(), other, pulled, mapOf("tv:c" to leftAt(0.4f)))
            d.pass(2000)
            assertEquals("pulled after $pulled ms", 0, other.stands)
            assertEquals(0f, d.loudest, 0f)
            assertEquals(0f, d.level.now(), 0f)
        }
    }

    @Test fun ourOwnDriverTakesItWhileItsStepIsOnItsWay() {
        for (byTheSpeaker in listOf(true, false)) {
            val dac = tv()
            val phone = speaker(15)
            val d = Desk(phone, kept = mapOf(dac.name to leftAt(0.4f)))
            d.plug(dac)
            d.pass(400)
            // (it is ours: Android plays on the phone, and what it says of its level is the phone's)
            d.ours = true
            d.plays = phone
            d.pass(1000)
            assertEquals("Android's side is left alone while it is ours", 0, dac.stands)
            assertEquals(15, phone.stands)
            d.ours = false
            if (byTheSpeaker) {
                d.plug(phone); d.pass(1000)
                d.plug(dac); d.pass(2000)
                assertEquals("still owed its step", 0.4f, d.level.now(), 1e-4f)
                d.easeOver()
                assertEquals(0.4f, d.hear(), 1e-4f)
            } else {
                // (given back under the name it had: silent, and says so, until somebody turns it up. Quietly then)
                d.plug(dac); d.pass(2000)
                assertEquals(0f, d.level.now(), 0f)
                d.level.step(true); d.pass(1500)
                assertEquals(1 / 15f, d.level.now(), 1e-4f)
                d.easeOver()
                assertEquals(1 / 15f, d.hear(), 1e-4f)
            }
            assertEquals(15, dac.stands)
        }
    }

    @Test fun aTelevisionThatIsOwedItsStepBeginsGently() {
        val d = Desk(tv(), speaker(5))
        d.level.to(0.9f)
        d.plug(d.outs[1])
        d.easeOver()
        // (in and out again at once, back much later)
        d.level.to(0.95f)
        d.plug(d.outs[0]); d.pass(100)
        d.plug(d.outs[1]); d.pass(5000)
        d.level.to(0.33f)
        val g = d.gentle
        d.plug(d.outs[0])
        assertTrue(d.gentle > g)
        d.pass(2000)
        assertEquals(0.9f, d.level.now(), 1e-6f)
        // muted in Android's own panel: that stays, also after it was unplugged
        d.at = 0
        d.plug(d.outs[1]); d.pass(1000)
        d.plug(d.outs[0]); d.pass(2000)
        assertEquals(0, d.at)
        assertEquals(0f, d.level.now(), 0f)
    }

    @Test fun ourOwnDriverTakesItWhileItIsAsked() {
        val dac = Out("usb:x", 0, deaf) { 1f }
        val d = Desk(speaker(2), dac)
        d.plug(dac)
        d.pass(100)
        d.level.to(0.6f)
        // Android plays through the speaker again, and the level is the driver's
        d.ours = true
        d.plays = d.outs[0]
        d.pass(2000)
        assertEquals(2, d.outs[0].stands)
        assertEquals(1f, d.share, 0f)
    }

    @Test fun aWishForTheTelevisionIsNoneForTheSpeaker() {
        for (o in listOf(tv(), mute())) {
            val d = Desk(o, speaker(5))
            d.level.to(0.9f)
            d.plug(d.outs[1], news = false)
            d.level.to(0.9f)
            assertEquals(5, d.outs[1].stands)
        }
    }

    @Test fun silentHereAndTurnedUpThereIsHeardWhateverItWas() {
        var no = false
        val o = Out("bt:x", 6, { a, w -> if (no) w else a })
        val d = Desk(o)
        d.level.to(0f)
        no = true
        d.level.step(true)
        assertEquals(0f, d.level.now(), 0f)
        no = false
        o.stands = 6
        assertEquals(6 / 15f, d.level.now(), 1e-6f)
        assertEquals(1f, d.share, 0f)
    }

    @Test fun lookedAtInTheGapItStillBeginsGently() {
        val d = Desk(speaker(4), Out("bt:x", 12))
        d.level.now()
        d.plug(d.outs[1], news = false)
        assertEquals(12 / 15f, d.level.now(), 1e-6f)
        assertEquals(1, d.gentle)
        d.level.goesTo("bt:x")
        assertEquals(1, d.gentle)
    }

    @Test fun aFingerThatBeganOnTheSpeakerSetsNothingOnTheHeadphones() {
        val d = Desk(speaker(14), Out("bt:x", 3), tv())
        d.level.to(0.9f)
        for (o in listOf(d.outs[1], d.outs[2])) {
            val stood = o.stands
            d.plug(o, news = false)
            d.level.to(0.8f)
            assertEquals(stood, o.stands)
            assertEquals(Level.Kind.STEPS, d.level.kind)
        }
        assertEquals(0, d.refused)
    }

    @Test fun aLouderOutputBeginsGently() {
        val d = Desk(speaker(4), Out("bt:x", 12), Out("wired", 3))
        d.plug(d.outs[1])
        assertEquals(1, d.gentle)
        d.plug(d.outs[2])
        assertEquals(1, d.gentle)
        assertEquals(3 / 15f, d.level.now(), 1e-6f)
    }

    @Test fun betweenTwoStepsIsRememberedAndNeverLouder() {
        val d = Desk(speaker(1), Out("wired", 6))
        d.level.to(0.01f)
        d.plug(d.outs[1])
        d.plug(d.outs[0])
        assertEquals(0.01f, d.level.now(), 1e-4f)
        // the phone's keys, in another app
        d.plug(d.outs[1])
        d.outs[0].stands = 4
        d.plug(d.outs[0])
        assertEquals(4 * 0.15f / 15, d.level.now(), 1e-4f)
        // turned down there: Android's step alone, which is lower than before
        d.level.to(0.5f)
        d.plug(d.outs[1])
        d.outs[0].stands = 7
        d.plug(d.outs[0])
        assertEquals(7 / 15f, d.level.now(), 1e-4f)
    }

    @Test fun nothingGetsLouderWhenTheAppStartsAnew() {
        val d = Desk(tv())
        d.level.to(0.2f)
        assertTrue(d.level.takeNews())
        assertFalse(d.level.takeNews())
        val e = Desk(tv(), kept = d.level.kept())
        assertEquals(0.2f, e.share, 1e-6f)
        assertEquals(0.2f, e.level.now(), 1e-6f)
        val f = Desk(speaker(1)).also { it.level.to(0.02f) }
        assertEquals(0.02f, Desk(speaker(1), kept = f.level.kept()).level.now(), 1e-4f)
        assertTrue(Desk(speaker(0), kept = mapOf("a" to "", "b" to "FULL x 3", "c" to "NOBODY 0.1 1", "d" to "FULL NaN 1", "e" to "FULL 7 1")).level.kept().isEmpty())
    }

    @Test fun whateverIsDoneInWhateverOrder() {
        val r = Random(20261225)
        fun some(n: Int) = when (n % 5) {
            0 -> Out("wired", r.nextInt(16))
            1 -> tv(r.nextInt(2) * 15)
            2 -> mute()
            3 -> Out("phone", r.nextInt(1, 16), { _, w -> w })
            else -> Out("bt:x", r.nextInt(11), { a, _ -> minOf(a, 10) })
        }
        repeat(6000) { n ->
            // (never two of one name: Android has one step for both)
            val d = Desk(some(n), some(if (n / 5 % 5 == n % 5) n + 1 else n / 5))
            val left = HashMap<String, Float>()
            repeat(14) {
                val before = d.level.now()
                d.loudest = 0f
                val heard = d.hear()
                val what = r.nextInt(5)
                var touched = true
                when (what) {
                    0 -> d.level.step(true)
                    1 -> assertTrue(d.level.step(false) <= before + 1e-4f)
                    // (the news may come late, and somebody asks or presses before it)
                    2 -> { d.plug(d.outs[r.nextInt(2)], news = r.nextBoolean()); touched = r.nextBoolean(); if (touched) d.level.step(false) else d.level.now(); d.pass(r.nextLong(200)); d.level.goesTo(d.plays.name) }
                    else -> d.level.to(r.nextFloat())
                }
                val now = d.level.now()
                assertTrue(now in 0f..1f)
                d.pass(r.nextLong(1500))
                // between two of Android's steps the upper one may be heard for a moment, never more
                if (what != 2) assertTrue("$n ${d.plays.name}: heard $heard, then ${d.loudest}, shown $now", d.loudest <= maxOf(heard, before, now) + 1f / 15 + 2e-3f)
                d.pass(2000)
                if (d.ease < 1f) d.easeOver()
                val shown = d.level.now()
                // nobody touched it: it is as it was left, not silent either
                // (a "down" in the moment before the news came may have been the other one's: quieter, never louder)
                if (!touched) left[d.plays.name]?.let { assertTrue("$n ${d.plays.name}: left at $it, now $shown", shown <= it + 2e-3f && (shown > 0f || it <= 1f / 15 + 2e-3f)) }
                left[d.plays.name] = shown
                assertEquals("$n ${d.plays.name}: what is shown is what is heard", shown, d.hear(), 2e-3f)
            }
        }
    }

    // ---- the way to a new level, which 0.3.1 broke off at its first step ----

    @Test fun aMoveBeginsHoweverLongNothingMovedBefore() {
        val s = 1_000_000_000L
        val w = Way()
        w.begin(0.5f)
        assertTrue(w.goesOn(100 * s))
        // the controls were away for ten minutes: a key is pressed
        w.begin(0.5f)
        w.at.target = 0.6f
        assertTrue(w.goesOn(700 * s))
        assertTrue(w.goesOn(700 * s + 16_000_000))
        assertTrue(w.at.step(0.016f, 40f))
        // the screen goes dark in the middle of it: over
        assertFalse(w.goesOn(702 * s))
    }
}
