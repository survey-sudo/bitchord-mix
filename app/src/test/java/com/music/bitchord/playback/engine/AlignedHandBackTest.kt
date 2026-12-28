package com.music.bitchord.playback.engine

import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The timing contract of [AlignedHandBack] on a virtual clock: no silence, no audible jump, one owner. */
class AlignedHandBackTest {
    /** ExoPlayer as a phone shows it: late to sound, on codec frames, and with a clock that is wrong after a seek. */
    private class Phone(
        val startDelayMs: Long = 180,
        val clockErrorMs: Double = 40.0,
        val frameMs: Double = 26.12,
        val delayJitterMs: Int = 0,
        /** A clock that also wanders for seconds after a seek: harder than any phone seen so far. */
        val wanderMs: Double = 0.0,
        /** What is already in ExoPlayer's output buffer still plays at the old speed. */
        val bufferMs: Long = 500,
        seed: Long = 1,
    ) {
        val random = Random(seed)
        val phase = random.nextDouble() * 6.28
        var now = 0L
        var stop: String? = null
        var engineStart = 60_000.0
        var engineGain = 1f
        var exoGain = 0f
        var exoStarts = Long.MAX_VALUE
        var exoFrom = 0.0
        var seeks = 0
        var audibleNudges = 0
        var fadeMs = 0L
        var silentOrDoubled = 0
        var worstOffsetWhileFading = 0.0
        var at: (Phone) -> Unit = {}

        fun engine() = engineStart + now
        var asked = 1f
        var taken = 1f
        val seedPhase = seed * 37 % PASS_MS
        val rates = ArrayDeque<Pair<Long, Float>>()
        var rate = 1f
        var exoGained = 0.0
        fun exo(): Double? = if (now >= exoStarts) exoFrom + (now - exoStarts) + exoGained else null
        private fun jitter() = random.nextDouble() * 2 - 1

        val handBack = AlignedHandBack(
            engineHeardMs = { engine() + jitter() },
            exoHeardMs = {
                exo()?.let { real ->
                    val age = now - exoStarts
                    // The device's timestamps arrive after 200 ms; the error then fades over a second.
                    val wrong = clockErrorMs * (1.0 - ((age - 200) / 1_000.0).coerceIn(0.0, 1.0))
                    val wander = wanderMs * sin(phase + age / 140.0) * exp(-age / 2_500.0)
                    floor(real + wrong + wander + jitter())
                }
            },
            startExoAt = { target ->
                seeks++
                exoStarts = now + startDelayMs + if (delayJitterMs > 0) random.nextInt(delayJitterMs) else 0
                exoFrom = floor(target / frameMs) * frameMs
                exoGained = 0.0
                rates.clear()
                rate = asked
                taken = asked
            },
            exoRate = { r -> asked = r; if (exoGain > 0f) audibleNudges++ },
            gains = { e, x -> engineGain = e; exoGain = x },
            stopReason = { stop },
            nowMs = { now },
            sleep = { ms -> repeat(ms.toInt()) { tick() } },
        )

        /** What reaches the ear in this millisecond. */
        private fun tick() {
            now++
            // ExoPlayer takes a new speed up at its next pass; of two asked for in between, only the last counts.
            if (now % PASS_MS == seedPhase && asked != taken) { taken = asked; rates.addLast(now + bufferMs to taken) }
            while (rates.isNotEmpty() && rates.first().first <= now) rate = rates.removeFirst().second
            if (now > exoStarts) exoGained += rate - 1.0
            at(this)
            val sounding = engineGain + if (exo() != null) exoGain else 0f
            if (abs(sounding - 1f) > 1e-6f) silentOrDoubled++
            if (exoGain > 0f && engineGain > 0f) {
                fadeMs++
                worstOffsetWhileFading = maxOf(worstOffsetWhileFading, abs(exo()!! - engine()))
            }
        }

        fun run() = runBlocking { handBack.run() }
    }

    private companion object { const val PASS_MS = 250L }

    private fun Phone.assertUntouched(reason: String) {
        assertEquals(reason, run())
        assertEquals("the engine must be at full gain", 1f, engineGain, 0f)
        assertEquals("ExoPlayer must be silent", 0f, exoGain, 0f)
        assertEquals("silent or doubled ms", 0, silentOrDoubled)
        assertEquals("ExoPlayer must be back at the listener's speed", 1f, asked, 0f)
    }

    @Test fun theSongGoesOnWithoutAGapOnSlowAndFastPhones() {
        var refused = 0
        for (delay in listOf(20L, 120L, 180L, 450L, 900L)) for (error in listOf(-80.0, -15.0, 0.0, 15.0, 80.0)) {
            for (seed in 1L..40L) {
                val phone = Phone(delay, error, delayJitterMs = 12, seed = seed)
                val result = phone.run()
                val at = "delay=$delay error=$error seed=$seed offsets=${phone.handBack.offsets}"
                assertEquals("silent or doubled ms, $at", 0, phone.silentOrDoubled)
                assertTrue("took ${phone.now} ms, $at", phone.now <= AlignedHandBack.BUDGET_MS + 100)
                if (result != null) {
                    // Unlucky landings until the time ran out: the caller hands back as it did before.
                    assertEquals(at, 1f, phone.engineGain, 0f)
                    assertEquals(at, 0f, phone.exoGain, 0f)
                    refused++
                    continue
                }
                assertTrue("jump ${phone.worstOffsetWhileFading} ms, $at", phone.worstOffsetWhileFading <= 24.0)
                assertTrue("fade ${phone.fadeMs} ms", phone.fadeMs in 1..25)
                assertEquals(1f, phone.exoGain, 0f)
                assertEquals(0f, phone.engineGain, 0f)
            }
        }
        assertTrue("$refused of 1000 refused", refused <= 10)
    }

    /** The M6, 28 Dec: every seek sounds up to 70 ms early or late, and six in a row missed. */
    @Test fun aPhoneThatLandsAtRandomIsBroughtInTimeWithoutSeekingAgainAndAgain() {
        val took = ArrayList<Long>()
        for (buffer in listOf(250L, 500L, 2_000L)) for (seed in 1L..200L) {
            val phone = Phone(startDelayMs = 230, delayJitterMs = 140, bufferMs = buffer, seed = seed)
            val at = "buffer=$buffer seed=$seed offsets=${phone.handBack.offsets}"
            assertNull(at, phone.run())
            assertTrue("jump ${phone.worstOffsetWhileFading} ms, $at", phone.worstOffsetWhileFading <= 10.0)
            assertTrue("${phone.seeks} seeks, $at", phone.seeks <= 2)
            // With a very long output buffer the tail of a change may still play: under a hundredth, for a moment.
            assertEquals("the listener must not hear a changed speed, $at", 1f, phone.rate, .01f)
            assertEquals(at, 0, phone.audibleNudges)
            assertEquals("silent or doubled ms, $at", 0, phone.silentOrDoubled)
            took += phone.now
        }
        assertTrue("slowest ${took.max()} ms", took.max() <= 12_000L)
        println("took median ${took.sorted()[took.size / 2]} ms, slowest ${took.max()} ms")
    }

    @Test fun aWanderingClockIsWaitedOutOrRefused() {
        for (seed in 1L..100L) {
            val phone = Phone(wanderMs = 18.0, delayJitterMs = 140, seed = seed)
            if (phone.run() == null) assertTrue("jump ${phone.worstOffsetWhileFading}", phone.worstOffsetWhileFading <= 24.0)
            else assertEquals(1f, phone.engineGain, 0f)
            assertEquals(0, phone.silentOrDoubled)
            assertEquals(1f, phone.asked, 0f)
        }
    }

    @Test fun aCalmButWrongEarlyClockIsNotBelieved() {
        // Right on target by its own early clock, 60 ms off in truth.
        val phone = Phone(startDelayMs = 120, clockErrorMs = 60.0, frameMs = 1.0)
        assertNull(phone.run())
        assertTrue("jump ${phone.worstOffsetWhileFading}", phone.worstOffsetWhileFading <= 24.0)
    }

    @Test fun whateverEndsItWhileAligningLeavesTheEnginePlaying() {
        for (reason in listOf("setting_restored", "paused", "song_changed", "queue_changed", "mix_started")) {
            for (ms in listOf(5L, 150L, 700L, 1_300L)) {
                Phone().apply { at = { if (it.now == ms) it.stop = reason } }.assertUntouched(reason)
            }
        }
    }

    @Test fun whateverEndsItInsideTheFadeGivesTheEngineItsGainBack() {
        for (step in 1..4) {
            val phone = Phone().apply { at = { if (it.fadeMs == step * 5L - 2) it.stop = "song_changed" } }
            assertEquals("song_changed", phone.run())
            assertEquals(1f, phone.engineGain, 0f)
            assertEquals(0f, phone.exoGain, 0f)
            assertEquals(0, phone.silentOrDoubled)
        }
    }

    @Test fun aPlayerThatNeverSoundsIsGivenUpInTime() {
        val phone = Phone(startDelayMs = 1_000_000)
        phone.assertUntouched("exo_not_steady")
        assertTrue(phone.now <= AlignedHandBack.BUDGET_MS + 20)
    }

    @Test fun aPlayerThatLandsSomewhereElseEveryTimeIsRefused() {
        val phone = Phone(clockErrorMs = 0.0, delayJitterMs = 600, seed = 5)
        val result = phone.run()
        if (result == null) assertTrue(phone.worstOffsetWhileFading <= 24.0)
        else { assertEquals(1f, phone.engineGain, 0f); assertEquals(0f, phone.exoGain, 0f) }
        assertEquals(0, phone.silentOrDoubled)
    }
}
