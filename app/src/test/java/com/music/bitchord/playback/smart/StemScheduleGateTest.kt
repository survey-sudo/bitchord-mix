package com.music.bitchord.playback.smart

import com.music.bitchord.playback.loopmix.LoopRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replay-style coverage of the stem schedule gate, built from the two M6
 * traces (cand 4340d527 cold/warm) plus the lead-review blockers:
 * attempt-token identity (stale miss cannot kill a newer target), the
 * commit→handover hold expiring on newer generations, remaining-work
 * mid-window estimates (admitted jobs are not killed by their full-window
 * estimate; a 20% overrun that still beats the cutoff completes), total
 * admission scope (all required windows + measured replan), and the
 * in-flight containing tile being kept only when ready first.
 */
class StemScheduleGateTest {

    private val pair = "out" to "in"
    private val nextPair = "in" to "next"

    private fun target(schedule: StemSchedule, pair: Pair<String, String> = this.pair, gen: Long = 5L) =
        schedule.onTargetIssued(pair, gen)

    @Test
    fun coldReplayPrefetchSupersededThenAttemptClosedAtMiss() {
        val s = StemSchedule()
        val prefetch = s.beginPrefetch(pair)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, prefetch, null, null))
        val token = target(s)
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            s.decide(StemPurpose.PREFETCH, prefetch, null, null),
        )
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, token, null, null))
        s.onAttemptClosed(token)
        assertEquals(StemGateDecision.STOP_PAIR_CLOSED, s.decide(StemPurpose.TARGET, token, null, null))
        assertEquals(StemGateDecision.STOP_PAIR_CLOSED, s.decide(StemPurpose.PREFETCH, prefetch, null, null))
    }

    @Test
    fun oldMissAfterNewTargetDoesNotCloseNewAttempt() {
        val s = StemSchedule()
        val oldToken = target(s, gen = 5L)
        // Replan/seek: newer generation issues its own target for the same songs.
        val newToken = target(s, gen = 6L)
        // The old attempt's late miss lands now (superseded/request_changed paths).
        s.onAttemptClosed(oldToken)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, newToken, null, null))
        // The old token is closed by its own miss, and must not run.
        assertEquals(StemGateDecision.STOP_PAIR_CLOSED, s.decide(StemPurpose.TARGET, oldToken, null, null))
        // Prefetch for the pair's next attempt (gen 6 snapshot) is not blocked by gen 5's miss.
        val nextPrefetch = s.beginPrefetch(pair)
        // (still superseded while the gen-6 target is active — by design)
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            s.decide(StemPurpose.PREFETCH, nextPrefetch, null, null),
        )
        s.onAttemptClosed(newToken)
        // That prefetch belonged to the gen-6 attempt era: closed with it.
        assertEquals(
            StemGateDecision.STOP_PAIR_CLOSED,
            s.decide(StemPurpose.PREFETCH, nextPrefetch, null, null),
        )
        // A prefetch begun under the NEXT generation is a fresh attempt.
        s.onGeneration(7L)
        val freshPrefetch = s.beginPrefetch(pair)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, freshPrefetch, null, null))
    }

    @Test
    fun seekBackAndRepeatOneGetFreshAttempt() {
        val s = StemSchedule()
        val first = target(s, gen = 5L)
        s.onCommit(pair, generation = 5L)
        assertEquals(StemGateDecision.STOP_PAIR_CLOSED, s.decide(StemPurpose.TARGET, first, null, null))
        // Seek back / repeat-one: generation moves on, same pair re-issued.
        s.onGeneration(6L)
        val again = target(s, gen = 7L)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, again, null, null))
        // A-B-A queue: pair recurs later under a newer generation.
        val later = target(s, gen = 9L)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, later, null, null))
        assertEquals(StemGateDecision.STOP_STALE_TOKEN, s.decide(StemPurpose.TARGET, again, null, null))
    }

    @Test
    fun commitHoldExpiresOnEveryExitPath() {
        // Each scenario: commit at gen 5, then an exit. The commit hold must be
        // gone afterwards (decision != STOP_COMMIT_HANDOVER); where no target
        // supersedes it, the waiting prefetch runs again.
        fun scenario(exit: (StemSchedule) -> Unit, expected: StemGateDecision) {
            val s = StemSchedule()
            target(s, gen = 5L)
            s.onCommit(pair, generation = 5L)
            val waiting = s.beginPrefetch(nextPair)
            assertEquals(
                StemGateDecision.STOP_COMMIT_HANDOVER,
                s.decide(StemPurpose.PREFETCH, waiting, null, null),
            )
            exit(s)
            assertEquals(
                "commit hold must expire on exit",
                expected,
                s.decide(StemPurpose.PREFETCH, waiting, null, null),
            )
        }
        scenario({ it.onHandover(pair, generation = 5L) }, StemGateDecision.RUN) // normal handover
        scenario({ it.onGeneration(6L) }, StemGateDecision.RUN) // seek/stop/replan/new pair (funnel)
        // Next pair's own target supersedes its prefetch (cold logic), but the
        // commit hold itself is expired — not STOP_COMMIT_HANDOVER, not stuck.
        scenario({ it.onTargetIssued(nextPair, generation = 6L) }, StemGateDecision.STOP_PURPOSE_SUPERSEDED)
        // Handover of the next pair closes its attempt; hold is expired too.
        scenario({ it.onHandover(nextPair, generation = 6L) }, StemGateDecision.STOP_PAIR_CLOSED)
    }

    @Test
    fun laterPairPrefetchAllowedOutsideCommitHandover() {
        val s = StemSchedule()
        target(s, gen = 5L)
        val nextPrefetch = s.beginPrefetch(nextPair)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, nextPrefetch, null, null))
    }

    @Test
    fun admittedJobRunsToCompletionIncludingTwentyPercentOverrun() {
        // Simulated clock: estimate is 50 s of work, 70 s remain to cutoff.
        // The job actually takes 60 s (20% overrun) and beats the cutoff.
        // Mid-window, estimated REMAINING work must never exceed remaining
        // time in a way that kills it (the old full-window comparison did).
        val s = StemSchedule()
        val token = target(s)
        s.timings.record(audioSeconds = 25.0, elapsedMs = 50_000L) // 2 s per audio-second
        s.replan.record(10_000L)
        val windows = listOf(25.0)
        assertEquals(60_000L, s.estimatedRemainingMs(windows, elapsedInWindowMs = 0L))
        // Admission: 60 s estimated (50 work + 10 replan) vs 70 s remaining.
        assertEquals(
            StemGateDecision.RUN,
            s.decide(StemPurpose.TARGET, token, s.estimatedRemainingMs(windows, 0L), remainingMs = 70_000L),
        )
        // Poll every 10 s of simulated elapsed; position advances in real time.
        var elapsed = 0L
        while (elapsed < 60_000L) {
            elapsed += 10_000L
            val decision = s.decide(
                StemPurpose.TARGET, token,
                estimatedMs = s.estimatedRemainingMs(windows, elapsed),
                remainingMs = 70_000L - elapsed,
                windowStartSec = 137.7, windowEndSec = 162.7,
            )
            assertEquals(StemGateDecision.RUN, decision)
        }
        // At completion the estimate of remaining work floors at the replan only.
        assertEquals(10_000L, s.estimatedRemainingMs(windows, elapsedInWindowMs = 60_000L))
    }

    @Test
    fun admissionCountsAllRemainingWindowsPlusReplan() {
        val s = StemSchedule()
        val token = target(s)
        s.timings.record(audioSeconds = 48.0, elapsedMs = 62_700L)
        // Two 28 s decks at the cold trace's rate + a 13.6 s-class measured replan.
        s.replan.record(13_600L)
        val bothDecksEst = s.estimatedRemainingMs(listOf(28.0, 28.0), elapsedInWindowMs = 0L)
        assertTrue(bothDecksEst != null && bothDecksEst > 62_700L)
        // Deck 1 alone would fit a 70 s cutoff; the complete target cannot.
        assertEquals(
            StemGateDecision.STOP_ESTIMATED_LATE,
            s.decide(StemPurpose.TARGET, token, bothDecksEst, remainingMs = 70_000L),
        )
        // Unknown replan (nothing measured yet): never refuse on a partial estimate.
        val fresh = StemSchedule()
        val freshToken = target(fresh)
        fresh.timings.record(audioSeconds = 48.0, elapsedMs = 62_700L)
        assertNull(fresh.estimatedRemainingMs(listOf(28.0, 28.0), elapsedInWindowMs = 0L))
        assertEquals(
            StemGateDecision.RUN,
            fresh.decide(StemPurpose.TARGET, freshToken, fresh.estimatedRemainingMs(listOf(28.0, 28.0), 0L), remainingMs = 1_000L),
        )
        // Unknown window rate: never refuse either.
        val blind = StemSchedule()
        val blindToken = target(blind)
        assertEquals(
            StemGateDecision.RUN,
            blind.decide(StemPurpose.TARGET, blindToken, null, remainingMs = 0L),
        )
    }

    @Test
    fun inFlightContainingTileKeptOnlyWhenReadyFirst() {
        // Cold-trace geometry: in-flight tile [124.5, 172.5], target [137.7, 165.7].
        val s = StemSchedule()
        s.timings.record(audioSeconds = 48.0, elapsedMs = 107_520L) // 2.24 s per audio-second (cold target rate)
        val prefetch = s.beginPrefetch(pair)
        s.onPrefetchWindowStarted(prefetch, startSec = 124.5, endSec = 172.5, nowMs = 1_000L)
        val token = target(s)
        s.onTargetWindows(token, mapOf("out" to (137.7 to 165.7)))
        // 8.5 s in (cold trace): remaining est ~99 s vs fresh target ~63 s -> superseded.
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            s.decide(
                StemPurpose.PREFETCH, prefetch, estimatedMs = null, remainingMs = null,
                windowStartSec = 124.5, windowEndSec = 172.5,
                targetWindowSec = 137.7 to 165.7, nowMs = 9_500L,
            ),
        )
        // 95 s in: remaining est ~12 s < fresh ~63 s -> keep the in-flight tile.
        assertEquals(
            StemGateDecision.RUN,
            s.decide(
                StemPurpose.PREFETCH, prefetch, estimatedMs = null, remainingMs = null,
                windowStartSec = 124.5, windowEndSec = 172.5,
                targetWindowSec = 137.7 to 165.7, nowMs = 96_000L,
            ),
        )
        // A different (next) tile of the same lane is still superseded.
        s.onPrefetchWindowFinished(prefetch)
        s.onPrefetchWindowStarted(prefetch, startSec = 96.0, endSec = 144.0, nowMs = 96_000L)
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            s.decide(
                StemPurpose.PREFETCH, prefetch, estimatedMs = null, remainingMs = null,
                windowStartSec = 96.0, windowEndSec = 144.0,
                targetWindowSec = 137.7 to 165.7, nowMs = 97_000L,
            ),
        )
    }

    /**
     * Drives the actual abort plumbing (`prefetchStemWindows` stage checks with a
     * `shouldAbort` built from the schedule exactly as runStemWindows builds its
     * abort lambda): an admitted target job whose separation runs 20% over its
     * estimate still completes; a superseded prefetch is stopped mid-window.
     */
    @Test
    fun abortPathStopsSupersededPrefetchButNotOverrunningTarget() {
        fun region(start: Double) = LoopRegion(FloatArray(10), FloatArray(10), start)
        fun fakeStems(start: Double) = StemSet(10, 10, start, emptyMap(), emptyMap(), 4, .9f)

        // --- Target: 20% overrun completes (estimate 50 s, actual 60 s, cutoff 70 s).
        run {
            val s = StemSchedule()
            val token = target(s)
            s.timings.record(audioSeconds = 25.0, elapsedMs = 50_000L)
            s.replan.record(10_000L)
            var elapsed = 0L
            var abortedMidWindow = false
            val results = mutableListOf<String>()
            val abortNow = {
                s.decide(
                    StemPurpose.TARGET, token,
                    s.estimatedRemainingMs(listOf(25.0), elapsed),
                    remainingMs = 70_000L - elapsed,
                ) != StemGateDecision.RUN
            }
            prefetchStemWindows(
                windows = listOf(137.7 to 162.7),
                enabled = { true },
                shouldAbort = abortNow,
                decode = { a, _ -> region(a) },
                cached = { null },
                separate = { pcm ->
                    // Simulate chunked separation polling the abort between chunks,
                    // exactly as runStemWindows' abort lambda is polled by the engine.
                    var stopped = false
                    while (elapsed < 60_000L && !stopped) {
                        elapsed += 5_000L
                        stopped = elapsed < 60_000L && abortNow()
                    }
                    abortedMidWindow = stopped
                    if (stopped) null else fakeStems(pcm.start)
                },
                onResult = { _, status, _ -> results.add(status) },
            )
            assertEquals(listOf("computed"), results)
            assertTrue(!abortedMidWindow)
        }

        // --- Prefetch: target issued mid-window stops it at the next stage check.
        run {
            val s = StemSchedule()
            val prefetch = s.beginPrefetch(pair)
            var issued = false
            val results = mutableListOf<String>()
            prefetchStemWindows(
                windows = listOf(124.5 to 172.5),
                enabled = { true },
                shouldAbort = {
                    s.decide(StemPurpose.PREFETCH, prefetch, null, null) != StemGateDecision.RUN
                },
                decode = { a, _ -> region(a) },
                cached = { null },
                separate = {
                    issued = true // target lands while this window separates
                    target(s)
                    null
                },
                onResult = { _, status, _ -> results.add(status) },
            )
            // separate aborted (null), and the following stage checks see superseded.
            assertEquals(listOf("absent"), results)
            assertTrue(issued)
            assertEquals(
                StemGateDecision.STOP_PURPOSE_SUPERSEDED,
                s.decide(StemPurpose.PREFETCH, prefetch, null, null),
            )
        }
    }

    @Test
    fun prefetchTilesOrderByProximityToLikelyAnchor() {
        val tiles = listOf(100.0 to 148.0, 124.5 to 172.5, 131.0 to 179.0)
        val ordered = orderStemWindowsByAnchor(tiles, anchorSec = 137.7)
        // All three contain the anchor; the nearest start (131.0) wins the tie.
        assertEquals(131.0 to 179.0, ordered.first())
        assertEquals(tiles.toSet(), ordered.toSet())
        assertEquals(tiles, orderStemWindowsByAnchor(tiles, anchorSec = 0.0))
        assertEquals(tiles, orderStemWindowsByAnchor(tiles, anchorSec = Double.NaN))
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
        tracker.record(audioSeconds = 48.0, elapsedMs = 47_700L)
        assertEquals(55_200L, tracker.estimateMs(48.0))
        tracker.record(audioSeconds = 0.0, elapsedMs = 999_999L)
        tracker.record(audioSeconds = 48.0, elapsedMs = 0L)
        assertEquals(55_200L, tracker.estimateMs(48.0))
        assertTrue(tracker.estimateMs(-1.0) == null)
    }
}
