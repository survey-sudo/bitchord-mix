package com.music.bitchord.playback.smart

import com.music.bitchord.playback.djmix.StemBudgetGate
import com.music.bitchord.playback.loopmix.LoopRegion
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Replay-style coverage of the stem schedule gate (real production decisions:
 * [StemSchedule.admission]/[StemSchedule.abortCause] are the exact functions
 * `runStemWindows` calls, and [awaitStemAdmission]/[prefetchStemWindows] are
 * the real lane plumbing around them), built from the two M6 traces plus the
 * independent-review findings B1/B2/H1/M1/M2.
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
        val newToken = target(s, gen = 6L)
        s.onAttemptClosed(oldToken)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, newToken, null, null))
        assertEquals(StemGateDecision.STOP_PAIR_CLOSED, s.decide(StemPurpose.TARGET, oldToken, null, null))
        val nextPrefetch = s.beginPrefetch(pair)
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            s.decide(StemPurpose.PREFETCH, nextPrefetch, null, null),
        )
        s.onAttemptClosed(newToken)
        assertEquals(
            StemGateDecision.STOP_PAIR_CLOSED,
            s.decide(StemPurpose.PREFETCH, nextPrefetch, null, null),
        )
        s.onGeneration(7L)
        val freshPrefetch = s.beginPrefetch(pair)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, freshPrefetch, null, null))
    }

    @Test
    fun seekBackRepeatOneAndReviveGetFreshAttempt() {
        val s = StemSchedule()
        val first = target(s, gen = 5L)
        s.onCommit(pair, generation = 5L)
        assertEquals(StemGateDecision.STOP_PAIR_CLOSED, s.decide(StemPurpose.TARGET, first, null, null))
        // In-place seek back, same generation, script kept armed: revive.
        s.onAttemptRevived(pair, generation = 5L)
        val prefetch = s.beginPrefetch(pair)
        // Revived: not closed, and the gen-5 commit hold is lifted.
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, prefetch, null, null))
        // New generation attempts are unaffected by the old closure either way.
        s.onGeneration(6L)
        val again = target(s, gen = 7L)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, again, null, null))
        val later = target(s, gen = 9L)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, later, null, null))
        assertEquals(StemGateDecision.STOP_STALE_TOKEN, s.decide(StemPurpose.TARGET, again, null, null))
    }

    @Test
    fun commitHoldExpiresOnEveryExitPath() {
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
        scenario({ it.onHandover(pair, generation = 5L) }, StemGateDecision.RUN)
        scenario({ it.onGeneration(6L) }, StemGateDecision.RUN)
        scenario({ it.onTargetIssued(nextPair, generation = 6L) }, StemGateDecision.STOP_PURPOSE_SUPERSEDED)
        scenario({ it.onHandover(nextPair, generation = 6L) }, StemGateDecision.STOP_PAIR_CLOSED)
    }

    @Test
    fun laterPairPrefetchAllowedOutsideCommitHandover() {
        val s = StemSchedule()
        target(s, gen = 5L)
        val nextPrefetch = s.beginPrefetch(nextPair)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, nextPrefetch, null, null))
    }

    /**
     * B1: a next-pair prefetch requested between commit and handover waits in
     * the real admission loop (yield, no polling of its own, no lost request)
     * and runs by itself when handover lands; superseding the pair cancels
     * the wait via giveUp.
     */
    @Test
    fun commitHeldPrefetchWaitsInAdmissionThenRunsAtHandover() = runBlocking {
        val s = StemSchedule()
        target(s, gen = 5L)
        s.onCommit(pair, generation = 5L)
        val waiting = s.beginPrefetch(nextPair)
        val heldLatch = CountDownLatch(1)
        val handoverThread = Thread {
            // Ensure the admission loop actually observed the hold first.
            heldLatch.await(5L, TimeUnit.SECONDS)
            s.onHandover(pair, generation = 5L)
        }
        var waited = false
        handoverThread.start()
        val admitted = awaitStemAdmission(
            yieldReason = {
                if (s.decide(StemPurpose.PREFETCH, waiting, null, null) == StemGateDecision.STOP_COMMIT_HANDOVER) {
                    "commit_handover"
                } else null
            },
            giveUp = { false },
            pollMs = 5L,
            onWaiting = { reason ->
                if (reason == "commit_handover") {
                    waited = true
                    heldLatch.countDown()
                }
            },
        )
        handoverThread.join(5_000L)
        assertTrue("admission must pass once handover lands", admitted)
        assertTrue("the hold must actually have yielded first", waited)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, waiting, null, null))

        // Cancellable when the pair is superseded while waiting.
        val s2 = StemSchedule()
        target(s2, gen = 5L)
        s2.onCommit(pair, generation = 5L)
        val waiting2 = s2.beginPrefetch(nextPair)
        val superseded = AtomicBoolean(false)
        val flippers = Thread {
            // Flip superseded shortly after admission starts waiting.
            Thread.sleep(30L)
            superseded.set(true)
        }
        flippers.start()
        val admitted2 = awaitStemAdmission(
            yieldReason = {
                if (s2.decide(StemPurpose.PREFETCH, waiting2, null, null) == StemGateDecision.STOP_COMMIT_HANDOVER) {
                    "commit_handover"
                } else null
            },
            giveUp = { superseded.get() },
            pollMs = 5L,
        )
        flippers.join(5_000L)
        assertTrue("superseded pair must cancel the wait", !admitted2)
        Unit
    }

    @Test
    fun abortCauseYieldsCommitHoldAndStopsOtherRefusals() {
        val s = StemSchedule()
        s.timings.record(audioSeconds = 25.0, elapsedMs = 50_000L)
        s.replan.record(10_000L, frozenPlan = false)
        val token = target(s)
        val uncovered = listOf(25.0)
        // Admitted at estimate: no cause.
        assertNull(s.abortCause(StemPurpose.TARGET, token, uncovered, 0L, 70_000L, frozenPlan = false))
        // Estimate now misses by a lot: terminal stop.
        assertEquals(
            "schedule_stop",
            s.abortCause(StemPurpose.TARGET, token, uncovered, 0L, 10_000L, frozenPlan = false),
        )
        // Prefetch under commit hold: yield (retry after handover), not stop.
        val s2 = StemSchedule()
        target(s2, gen = 5L)
        s2.onCommit(pair, generation = 5L)
        val prefetch = s2.beginPrefetch(nextPair)
        assertEquals(
            "yield_commit_handover",
            s2.abortCause(StemPurpose.PREFETCH, prefetch, listOf(48.0), 0L, null, frozenPlan = false),
        )
        s2.onHandover(pair, generation = 5L)
        assertNull(s2.abortCause(StemPurpose.PREFETCH, prefetch, listOf(48.0), 0L, null, frozenPlan = false))
        // Superseded prefetch: terminal stop.
        val s3 = StemSchedule()
        val p3 = s3.beginPrefetch(pair)
        target(s3)
        assertEquals(
            "schedule_stop",
            s3.abortCause(StemPurpose.PREFETCH, p3, listOf(48.0), 0L, null, frozenPlan = false),
        )
    }

    @Test
    fun admittedJobRunsToCompletionIncludingTwentyPercentOverrun() {
        val s = StemSchedule()
        val token = target(s)
        s.timings.record(audioSeconds = 25.0, elapsedMs = 50_000L)
        s.replan.record(10_000L, frozenPlan = false)
        val windows = listOf(25.0)
        assertEquals(60_000L, s.estimatedRemainingMs(windows, elapsedInWindowMs = 0L, frozenPlan = false))
        assertEquals(
            StemGateDecision.RUN,
            s.admission(StemPurpose.TARGET, token, windows, remainingMs = 70_000L, frozenPlan = false),
        )
        var elapsed = 0L
        while (elapsed < 60_000L) {
            elapsed += 10_000L
            assertEquals(
                StemGateDecision.RUN,
                s.decide(
                    StemPurpose.TARGET, token,
                    estimatedMs = s.estimatedRemainingMs(windows, elapsed, frozenPlan = false),
                    remainingMs = 70_000L - elapsed,
                ),
            )
        }
        assertEquals(10_000L, s.estimatedRemainingMs(windows, elapsedInWindowMs = 60_000L, frozenPlan = false))
    }

    @Test
    fun admissionCountsUncachedWindowsPlusReplanOnly() {
        val s = StemSchedule()
        val token = target(s)
        s.timings.record(audioSeconds = 48.0, elapsedMs = 62_700L) // cold-trace rate
        s.replan.record(13_600L, frozenPlan = false)
        val bothDecks = listOf(28.0, 28.0)
        // Two uncached decks genuinely cannot fit 70 s.
        assertEquals(
            StemGateDecision.STOP_ESTIMATED_LATE,
            s.admission(StemPurpose.TARGET, token, bothDecks, remainingMs = 70_000L, frozenPlan = false),
        )
        // B2: the second deck is already cached — it must leave the estimate.
        val uncovered = uncoveredRemainingSecs(listOf(137.7 to 165.7, 0.0 to 28.0), fromIndex = 0) { idx -> idx == 1 }
        assertEquals(listOf(28.0), uncovered)
        assertEquals(
            StemGateDecision.RUN,
            s.admission(StemPurpose.TARGET, token, uncovered, remainingMs = 70_000L, frozenPlan = false),
        )
        // Frozen-plan replan is measured separately and does not blend with full.
        s.replan.record(2_000L, frozenPlan = true)
        assertEquals(2_000L, s.replan.estimateMs(frozenPlan = true))
        assertEquals(13_600L, s.replan.estimateMs(frozenPlan = false))
        // Unknown replan counts as 0 (review-2 N2): the rate-only lower bound
        // still refuses, and never wrongly — it omits only the replan.
        val fresh = StemSchedule()
        val freshToken = target(fresh)
        fresh.timings.record(audioSeconds = 48.0, elapsedMs = 62_700L)
        assertEquals(
            73_150L,
            fresh.estimatedRemainingMs(bothDecks, elapsedInWindowMs = 0L, frozenPlan = false),
        )
        assertEquals(
            StemGateDecision.STOP_ESTIMATED_LATE,
            fresh.admission(StemPurpose.TARGET, freshToken, bothDecks, remainingMs = 1_000L, frozenPlan = false),
        )
        val blind = StemSchedule()
        val blindToken = target(blind)
        assertEquals(
            StemGateDecision.RUN,
            blind.decide(StemPurpose.TARGET, blindToken, null, remainingMs = 0L),
        )
    }

    @Test
    fun inFlightContainingTileIsStillSupersededByTarget() {
        // H1 resolved by dropping the keep rule: a containing tile — however
        // far along — is superseded when the exact target is issued (the
        // simpler, provably safe behavior; the evidence legs favored fresh
        // separation on time anyway). The old keep-rule returned RUN here.
        val s = StemSchedule()
        s.timings.record(audioSeconds = 48.0, elapsedMs = 107_520L)
        val prefetch = s.beginPrefetch(pair)
        target(s)
        assertEquals(
            StemGateDecision.STOP_PURPOSE_SUPERSEDED,
            s.decide(StemPurpose.PREFETCH, prefetch, null, null),
        )
        assertEquals(
            "schedule_stop",
            s.abortCause(StemPurpose.PREFETCH, prefetch, listOf(48.0), 95_000L, null, frozenPlan = false),
        )
    }

    /**
     * Drives the real `prefetchStemWindows` stage plumbing with a `shouldAbort`
     * built from the schedule exactly as runStemWindows builds its abort
     * (token-scoped abortCause): a 20%-overrun target completes; a superseded
     * prefetch stops at the next stage check.
     */
    @Test
    fun abortPathStopsSupersededPrefetchButNotOverrunningTarget() {
        fun region(start: Double) = LoopRegion(FloatArray(10), FloatArray(10), start)
        fun fakeStems(start: Double) = StemSet(10, 10, start, emptyMap(), emptyMap(), 4, .9f)

        run {
            val s = StemSchedule()
            val token = target(s)
            s.timings.record(audioSeconds = 25.0, elapsedMs = 50_000L)
            s.replan.record(10_000L, frozenPlan = false)
            var elapsed = 0L
            var abortedMidWindow = false
            val results = mutableListOf<String>()
            val abortNow = {
                s.abortCause(
                    StemPurpose.TARGET, token, listOf(25.0), elapsed,
                    remainingMs = 70_000L - elapsed, frozenPlan = false,
                ) != null
            }
            prefetchStemWindows(
                windows = listOf(137.7 to 162.7),
                enabled = { true },
                shouldAbort = abortNow,
                decode = { a, _ -> region(a) },
                cached = { null },
                separate = { pcm ->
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

        run {
            val s = StemSchedule()
            val prefetch = s.beginPrefetch(pair)
            var issued = false
            val results = mutableListOf<String>()
            prefetchStemWindows(
                windows = listOf(124.5 to 172.5),
                enabled = { true },
                shouldAbort = {
                    s.abortCause(StemPurpose.PREFETCH, prefetch, listOf(48.0), 0L, null, frozenPlan = false) != null
                },
                decode = { a, _ -> region(a) },
                cached = { null },
                separate = {
                    issued = true
                    target(s)
                    null
                },
                onResult = { _, status, _ -> results.add(status) },
            )
            assertEquals(listOf("absent"), results)
            assertTrue(issued)
            assertEquals(
                StemGateDecision.STOP_PURPOSE_SUPERSEDED,
                s.decide(StemPurpose.PREFETCH, prefetch, null, null),
            )
        }
    }

    @Test
    fun timingSamplesOnlyFromComputedCompleteCurrentWindows() {
        // Cache hits never sample; partial Stage-A (not window-ready) never samples.
        assertTrue(!shouldRecordTimingSample("cached", windowReady = true, tokenCurrent = true))
        assertTrue(!shouldRecordTimingSample("computed", windowReady = false, tokenCurrent = true))
        assertTrue(!shouldRecordTimingSample("computed", windowReady = true, tokenCurrent = false))
        assertTrue(!shouldRecordTimingSample("absent", windowReady = true, tokenCurrent = true))
        // Freshly computed + complete + current samples — even when too late
        // for the cutoff (dropping slow samples would bias the rate fast).
        assertTrue(shouldRecordTimingSample("computed", windowReady = true, tokenCurrent = true))

        val s = StemSchedule()
        val token = target(s)
        assertTrue(s.isCurrentAttempt(StemPurpose.TARGET, token))
        val stale = target(s, gen = 6L)
        assertTrue(!s.isCurrentAttempt(StemPurpose.TARGET, token))
        assertTrue(s.isCurrentAttempt(StemPurpose.TARGET, stale))
        s.onAttemptClosed(stale)
        assertTrue(!s.isCurrentAttempt(StemPurpose.TARGET, stale))
    }

    @Test
    fun leadRuleNeverAppliesToTarget() {
        // M2 + review-2 N2: lead gates prefetch always; a target only at the
        // START while the separation rate is unmeasured; never mid-window.
        assertEquals(
            Long.MAX_VALUE,
            leadTimeForPurpose(StemPurpose.TARGET, leadMs = 1_000L, rateMeasured = true, admission = true),
        )
        assertEquals(
            Long.MAX_VALUE,
            leadTimeForPurpose(StemPurpose.TARGET, leadMs = 1_000L, rateMeasured = false, admission = false),
        )
        assertEquals(
            Long.MAX_VALUE,
            leadTimeForPurpose(StemPurpose.TARGET, leadMs = null, rateMeasured = true, admission = true),
        )
        assertEquals(
            1_000L,
            leadTimeForPurpose(StemPurpose.TARGET, leadMs = 1_000L, rateMeasured = false, admission = true),
        )
        assertEquals(
            1_000L,
            leadTimeForPurpose(StemPurpose.PREFETCH, leadMs = 1_000L, rateMeasured = true, admission = false),
        )
        assertNull(leadTimeForPurpose(StemPurpose.PREFETCH, leadMs = null, rateMeasured = true, admission = true))

        assertEquals(
            "lead",
            StemBudgetGate.deferReason(
                thermalStatus = StemBudgetGate.NOMINAL_THERMAL_STATUS,
                batteryPercent = 100,
                leadTimeMs = 1_000L,
                peakIncrementBytes = 0L,
            ),
        )
        assertNull(
            StemBudgetGate.deferReason(
                thermalStatus = StemBudgetGate.NOMINAL_THERMAL_STATUS,
                batteryPercent = 100,
                leadTimeMs = leadTimeForPurpose(
                    StemPurpose.TARGET, leadMs = 1_000L, rateMeasured = true, admission = true,
                ),
                peakIncrementBytes = 0L,
            ),
        )
        // Unmeasured replan counts as 0 (lower bound): rate-only estimate
        // still refuses work that cannot fit.
        val s = StemSchedule()
        val token = target(s)
        s.timings.record(audioSeconds = 48.0, elapsedMs = 62_700L)
        assertEquals(
            73_150L,
            s.estimatedRemainingMs(listOf(28.0, 28.0), elapsedInWindowMs = 0L, frozenPlan = false),
        )
        assertEquals(
            StemGateDecision.STOP_ESTIMATED_LATE,
            s.admission(StemPurpose.TARGET, token, listOf(28.0, 28.0), remainingMs = 1_000L, frozenPlan = false),
        )
    }

    @Test
    fun prefetchTilesOrderByProximityToLikelyAnchor() {
        val tiles = listOf(100.0 to 148.0, 124.5 to 172.5, 131.0 to 179.0)
        val ordered = orderStemWindowsByAnchor(tiles, anchorSec = 137.7)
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
