package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replay-style coverage of the Wave 6 stem schedule gate, built from the two
 * M6 traces (cand 4340d527 cold/warm): prefetch must stop when the exact
 * target is issued, nothing for the pair may run after the miss, later-pair
 * prefetch waits out commit→handover, and estimates only refuse when measured.
 */
class StemScheduleGateTest {

    private val pair = "out" to "in"
    private val nextPair = "in" to "next"

    @Test
    fun coldReplayPrefetchIsSupersededByTargetThenClosedAtMiss() {
        val gate = StemScheduleGate()
        // Prefetch warming generic tiles before any plan/target exists.
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.PREFETCH, pair, estimatedMs = null, remainingMs = null),
        )
        // engine.stem_target: the exact windows supersede the generic tile.
        gate.onTargetIssued(pair)
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            gate.decide(StemPurpose.PREFETCH, pair, estimatedMs = null, remainingMs = null),
        )
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = 62_700L, remainingMs = 120_000L),
        )
        // engine.stem_upgrade_missed: neither lane may work for this pair again.
        gate.onPairClosed(pair)
        assertEquals(
            StemGateDecision.STOP_PAIR_CLOSED,
            gate.decide(StemPurpose.PREFETCH, pair, estimatedMs = null, remainingMs = null),
        )
        assertEquals(
            StemGateDecision.STOP_PAIR_CLOSED,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = null, remainingMs = null),
        )
    }

    @Test
    fun warmReplayLaterPairPrefetchWaitsFromCommitToHandover() {
        val gate = StemScheduleGate()
        gate.onTargetIssued(pair)
        // A later pair's prefetch is allowed while the current pair is merely armed.
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.PREFETCH, nextPair, estimatedMs = null, remainingMs = null),
        )
        // SCRIPT_COMMITTED: current pair closes, later-pair prefetch waits.
        gate.onCommitHandoverStart()
        gate.onPairClosed(pair)
        assertEquals(
            StemGateDecision.STOP_COMMIT_HANDOVER,
            gate.decide(StemPurpose.PREFETCH, nextPair, estimatedMs = null, remainingMs = null),
        )
        // HANDOVER: the interval ends; the next pair's prefetch may resume.
        gate.onHandover()
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.PREFETCH, nextPair, estimatedMs = null, remainingMs = null),
        )
        // ...but the handed-over pair itself stays closed.
        assertEquals(
            StemGateDecision.STOP_PAIR_CLOSED,
            gate.decide(StemPurpose.PREFETCH, pair, estimatedMs = null, remainingMs = null),
        )
    }

    @Test
    fun measuredEstimateRefusesOnlyWhenItMissesTheCutoff() {
        val gate = StemScheduleGate()
        gate.onTargetIssued(pair)
        // Unknown estimate: never refuse on a guess, however little time remains.
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = null, remainingMs = 0L),
        )
        // Known estimate (the cold trace's 62.7 s target) vs remaining time.
        assertEquals(
            StemGateDecision.STOP_ESTIMATED_LATE,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = 62_700L, remainingMs = 60_000L),
        )
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = 62_700L, remainingMs = 62_700L),
        )
        // Prefetch has no cutoff arithmetic: estimates alone never refuse it.
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.PREFETCH, nextPair, estimatedMs = 999_000L, remainingMs = 0L),
        )
    }

    @Test
    fun newTargetReopensItsOwnPair() {
        val gate = StemScheduleGate()
        gate.onPairClosed(pair)
        assertEquals(
            StemGateDecision.STOP_PAIR_CLOSED,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = null, remainingMs = null),
        )
        // Seeking back to the same songs issues a fresh target for the pair.
        gate.onTargetIssued(pair)
        assertEquals(
            StemGateDecision.RUN,
            gate.decide(StemPurpose.TARGET, pair, estimatedMs = null, remainingMs = null),
        )
    }

    @Test
    fun prefetchTilesOrderByProximityToLikelyAnchor() {
        // Generic tiles for a 183 s outgoing track; the analysed mix-out anchor
        // (~137.7 s in the cold trace) must warm its containing tile first.
        val tiles = listOf(100.0 to 148.0, 124.5 to 172.5, 131.0 to 179.0)
        val ordered = orderStemWindowsByAnchor(tiles, anchorSec = 137.7)
        // All three contain the anchor; the nearest start (131.0) wins the tie.
        assertEquals(131.0 to 179.0, ordered.first())
        // Same set, only reordered.
        assertEquals(tiles.toSet(), ordered.toSet())
        // Containing window wins over merely-near ones; unusable anchors keep order.
        assertEquals(tiles, orderStemWindowsByAnchor(tiles, anchorSec = 0.0))
        assertEquals(tiles, orderStemWindowsByAnchor(tiles, anchorSec = Double.NaN))
        // Incoming anchor at the head keeps ascending order.
        val incoming = listOf(0.0 to 48.0, 24.0 to 72.0)
        assertEquals(incoming, orderStemWindowsByAnchor(incoming, anchorSec = 8.347))
    }

    @Test
    fun timingTrackerLearnsFromCompletedWindowsOnly() {
        val tracker = StemTimingTracker()
        assertNull(tracker.estimateMs(48.0))
        tracker.record(audioSeconds = 48.0, elapsedMs = 62_700L)
        assertEquals(62_700L, tracker.estimateMs(48.0))
        assertEquals(31_350L, tracker.estimateMs(24.0))
        // Second sample blends 50/50; invalid samples never poison the estimate.
        tracker.record(audioSeconds = 48.0, elapsedMs = 47_700L)
        assertEquals(55_200L, tracker.estimateMs(48.0))
        tracker.record(audioSeconds = 0.0, elapsedMs = 999_999L)
        tracker.record(audioSeconds = 48.0, elapsedMs = 0L)
        assertEquals(55_200L, tracker.estimateMs(48.0))
        assertTrue(tracker.estimateMs(-1.0) == null)
    }
}
