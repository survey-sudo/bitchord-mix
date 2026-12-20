package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The screen follows the engine's live mix on every read: these pin that a seek (the engine moving
 * the mix's moments) and a pause (the heard frame standing still) change what is shown at once,
 * the failure vc160 shipped with (a countdown that kept running on moments from before a seek).
 */
class AutomixScreenTest {
    private val sec = 48_000L
    private fun mix(firstIn: Long, takeover: Long = firstIn + 4 * sec, outSilent: Long = firstIn + 8 * sec) =
        EnginePlayer.MixTimeline("p1", 1, "a", "b", firstIn, takeover, outSilent, outSilent + 2 * sec,
            takeoverInSource = 4 * sec, barMs = 2_000, safetyNet = false, running = false)

    @Test fun theCountdownIsTheDistanceToBsFirstSound() {
        val screen = AutomixScreen.derive(mix(firstIn = 100 * sec), heardFrame = 40 * sec)!!
        assertEquals(AutomixScreenState.Phase.UPCOMING, screen.phase)
        assertEquals(60.0, screen.secondsToMix, 1e-9)
        assertEquals(40_000L + 60_000L, screen.markerOnOutgoing(40_000L)!!.first)
    }

    @Test fun aSeekThatMovesTheMixMovesTheCountdown() {
        val heard = 40 * sec
        val before = AutomixScreen.derive(mix(firstIn = 100 * sec), heard)!!
        // Sought 30 s back: the engine re-anchors the same script 30 s later on its clock.
        val after = AutomixScreen.derive(mix(firstIn = 130 * sec), heard)!!
        assertEquals(30.0, after.secondsToMix - before.secondsToMix, 1e-9)
    }

    @Test fun aPauseHoldsEverything() {
        val t = mix(firstIn = 100 * sec)
        assertEquals(AutomixScreen.derive(t, 90 * sec), AutomixScreen.derive(t, 90 * sec))
    }

    @Test fun phasesFollowTheHeardFrame() {
        val t = mix(firstIn = 100 * sec)
        assertEquals(AutomixScreenState.Phase.MIXING, AutomixScreen.derive(t, 101 * sec)!!.phase)
        assertEquals(AutomixScreenState.Phase.LANDED, AutomixScreen.derive(t, 105 * sec)!!.phase)
        assertEquals(AutomixScreenState.Phase.DONE, AutomixScreen.derive(t, 109 * sec)!!.phase)
        assertNull(AutomixScreen.derive(t, 101 * sec)!!.markerOnOutgoing(10_000L))
    }

    @Test fun noMixOrNoOutputShowsNothing() {
        assertNull(AutomixScreen.derive(null, 0L))
        assertNull(AutomixScreen.derive(mix(firstIn = sec), null))
    }

    @Test fun theScriptIdHashMatchesTheNativeOne() {
        // FNV-1a 64 of "a" is 0xaf63dc4c8601ec8c.
        assertEquals(0xaf63dc4c8601ec8cuL.toLong(), scriptIdHash("a"))
    }

    @Test fun aFrozenMarkerBelongsToOnePlacementOfOnePlan() {
        val t = mix(firstIn = 100 * sec)
        val pending = AutomixScreen.derive(t, 99 * sec)!!
        val active = AutomixScreen.derive(t.copy(running = true), 101 * sec)!!
        assertEquals(true, active.retainsMarker(pending.run, "a"))
        assertEquals(false, active.retainsMarker(pending.run, "b"))
        assertEquals(false, active.retainsMarker(null, "a"))
        for (replacement in listOf(t.copy(generation = 2), t.copy(firstIn = 99 * sec),
            t.copy(id = "replacement"), t.copy(inId = "c"))) {
            val changed = AutomixScreen.derive(replacement, 101 * sec)!!
            assertEquals(false, changed.retainsMarker(pending.run, "a"))
        }
    }

    @Test fun renderAheadDoesNotEraseTheAudibleTakeover() {
        val t = mix(firstIn = 100 * sec).copy(running = true)
        val done = longArrayOf(5L, t.handover, t.generation)
        assertEquals(true, t.ownsHandover(done))
        assertEquals(false, t.shouldPresent(t.takeover - 1, done))
        assertEquals(true, t.shouldPresent(t.takeover, done))
        assertEquals(true, t.shouldPresent(t.handover - 1, done))
        assertEquals(false, t.shouldPresent(t.handover, done))
        assertEquals(false, t.copy(safetyNet = true).ownsHandover(done))
        assertEquals(false, t.copy(running = false).ownsHandover(done))
        assertEquals(false, t.copy(generation = 2).shouldPresent(t.takeover, done))
        assertEquals(false, t.copy(handover = t.handover + 1).ownsHandover(done))
        assertEquals(false, t.ownsHandover(null))
        assertEquals(false, t.ownsHandover(longArrayOf(9L, t.handover, t.generation)))
    }
}
