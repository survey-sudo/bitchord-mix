package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.CandidateEvidence
import com.music.bitchord.djmix.core.contracts.CandidateScoreSummary
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.djmix.StemBudgetGate
import com.music.bitchord.playback.engine.EngineStemTarget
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
    fun oldMissDoesNotCloseANewerTargetOfTheSameGeneration() {
        val s = StemSchedule()
        val old = target(s, gen = 5L)
        s.onAttemptClosed(pair, 5L)
        val replanned = target(s, gen = 5L)
        s.onAttemptClosed(old)
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.TARGET, replanned, null, null))
        assertEquals(StemGateDecision.STOP_STALE_TOKEN, s.decide(StemPurpose.TARGET, old, null, null))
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
    fun onlyThroughMixWorkPassesTheCommitHoldAndItsOwnTargetStillWins() {
        val s = StemSchedule()
        target(s, gen = 5L)
        s.onCommit(pair, generation = 5L)
        val held = s.beginPrefetch(nextPair)
        val through = s.beginPrefetch(nextPair, throughMix = true)
        assertEquals(StemGateDecision.STOP_COMMIT_HANDOVER, s.decide(StemPurpose.PREFETCH, held, null, null))
        assertEquals(StemGateDecision.RUN, s.decide(StemPurpose.PREFETCH, through, null, null))
        target(s, nextPair, gen = 6L)
        assertEquals(StemGateDecision.STOP_PURPOSE_SUPERSEDED, s.decide(StemPurpose.PREFETCH, through, null, null))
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
        // An interrupted window costs only the chunks it still lacks.
        val resumed = uncoveredRemainingSecs(listOf(137.7 to 165.7), 0, chunksDone = { 2 }) { false }
        assertEquals(1, StemChunks.count(resumed.single()))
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
            74_058L,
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
            74_058L,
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
        // 24 s is three SCNet chunks (20.68 s boundary), plus the first-chunk extra.
        assertEquals(39_982L, tracker.estimateMs(24.0))
        tracker.record(audioSeconds = 48.0, elapsedMs = 47_700L)
        assertEquals(55_199L, tracker.estimateMs(48.0))
        tracker.record(audioSeconds = 0.0, elapsedMs = 999_999L)
        tracker.record(audioSeconds = 48.0, elapsedMs = 0L)
        assertEquals(55_199L, tracker.estimateMs(48.0))
        assertTrue(tracker.estimateMs(-1.0) == null)
    }

    /** M6, cold29: 84 s of lookahead work was judged as 212 s after a restart and dropped with 107 s left. */
    @Test
    fun theRateOutlivesTheAppForLookaheadOnly() {
        var saved: Double? = null
        StemTimingTracker(remember = { saved = it }).record(audioSeconds = 20.0, elapsedMs = 42_720L)
        val restarted = StemTimingTracker(remembered = { saved })
        assertEquals(42_720.0, restarted.rememberedEstimateMs(20.0)!!.toDouble(), 1.0)
        assertNull(restarted.estimateMs(20.0))
    }

    @Test
    fun chunkCountsAndChunkBoundariesMatchScnetGeometry() {
        assertEquals(1, StemChunks.count(11.0))
        assertEquals(2, StemChunks.count(11.1))
        assertEquals(2, StemChunks.count(20.0))
        assertEquals(2, StemChunks.count(20.68))
        assertEquals(3, StemChunks.count(20.69))
        assertEquals(3, StemChunks.count(23.6))
        assertEquals(3, StemChunks.count(28.0))
        assertEquals(3, StemChunks.count(30.36))
        assertEquals(4, StemChunks.count(30.37))
        assertEquals(5, StemChunks.count(48.0))
        assertEquals(2, StemChunks.count(StemChunks.maxSeconds(2)))
        assertEquals(3, StemChunks.count(StemChunks.maxSeconds(3)))
    }

    @Test
    fun targetWindowsTrimSlackToTheChunkBoundaryAndKeepTheExactWindow() {
        // A 15.6 s overlap needs a 19.6 s exact window (2 chunks); the old 2 s each side
        // made 23.6 s (3 chunks). The trimmed window stays 2 chunks and still contains exact.
        val hint = CandidateScoreSummary(
            recipeId = "F3", recipeName = "Stem shuffle", score = 1.0,
            exitMs = 201_326L, entryMs = 12_580L, overlapMs = 15_608L,
            needsStems = true, stemsReady = false,
            requiredStemDecks = setOf(DeckTarget.OUT, DeckTarget.IN),
        )
        val dry = stemLeadPlan(frozenExitMs = 201_326L, evidence = CandidateEvidence(assumed = listOf(hint)))
        val target = requireNotNull(EngineStemTarget.from(dry, dryVariant = false))
        val (out, inn) = target.estimatedWindows(300.0, 300.0)
        for ((deck, window) in listOf("out" to requireNotNull(out), "in" to requireNotNull(inn))) {
            val exactStart = if (deck == "out") 201.326 else 12.580
            val exact = exactStart - 2.0 to exactStart + 15.608 + 2.0
            assertEquals(2, StemChunks.count(window.second - window.first))
            assertTrue("$deck contains exact", window.first <= exact.first + 1e-6 && window.second >= exact.second - 1e-6)
            assertEquals(20.68, window.second - window.first, 1e-4)
            assertTrue("$deck: tempo moves the end, so the room is there", window.second - exact.second > 0.85)
        }
        // An exact window above the two-chunk boundary keeps the full 2 s slack on each side.
        val longHint = hint.copy(overlapMs = 18_000L)
        val longDry = stemLeadPlan(frozenExitMs = 201_326L, evidence = CandidateEvidence(assumed = listOf(longHint)))
        val longTarget = requireNotNull(EngineStemTarget.from(longDry, dryVariant = false))
        val (longOut, _) = longTarget.estimatedWindows(300.0, 300.0)
        val longWindow = requireNotNull(longOut)
        assertEquals(3, StemChunks.count(longWindow.second - longWindow.first))
        assertEquals(26.0, longWindow.second - longWindow.first, 1e-4)
    }

    // ---- N2 exit-endpoint correction: the 45 s cold lead judges the transition
    // start (EngineStemTarget.exitMs), never the commit deadline. The helpers
    // below mirror TrackAnalyzer's production compositions exactly:
    // admission = leadTimeForPurpose(TARGET, targetLead ?: analysisLead,
    //   rateMeasured, admission = true); boundary = boundaryLeadMs(TARGET,
    //   transitionStartMs, position, analysisLead, rateMeasured); both then
    // pass through StemBudgetGate.deferReason. Endpoint VALUES come from real
    // EngineStemTarget objects built the way EnginePlayer builds them.

    private fun boundaryDefer(
        schedule: StemSchedule,
        transitionStartMs: Long?,
        positionMs: Long?,
        analysisLeadMs: Long?,
    ): String? = StemBudgetGate.deferReason(
        thermalStatus = StemBudgetGate.NOMINAL_THERMAL_STATUS,
        batteryPercent = 100,
        leadTimeMs = boundaryLeadMs(
            StemPurpose.TARGET, transitionStartMs, positionMs, analysisLeadMs,
            rateMeasured = schedule.timings.estimateMs(1.0) != null,
        ),
        peakIncrementBytes = 0L,
    )

    private fun admissionDefer(
        schedule: StemSchedule,
        transitionStartMs: Long?,
        positionMs: Long?,
        analysisLeadMs: Long?,
    ): String? {
        val effectiveLeadMs = targetLeadMs(transitionStartMs, positionMs) ?: analysisLeadMs
        return StemBudgetGate.deferReason(
            thermalStatus = StemBudgetGate.NOMINAL_THERMAL_STATUS,
            batteryPercent = 100,
            leadTimeMs = leadTimeForPurpose(
                StemPurpose.TARGET, effectiveLeadMs,
                rateMeasured = schedule.timings.estimateMs(1.0) != null,
                admission = true,
            ),
            peakIncrementBytes = 0L,
        )
    }

    private fun stemLeadPlan(
        frozenExitMs: Long = 200_000L,
        barDurationMs: Long = 2_000L,
        requiredStems: Set<DeckStemRequirement> = emptySet(),
        evidence: CandidateEvidence? = null,
    ) = TransitionPlanV1(
        planId = "plan-exit", generation = 5L, outTrackId = "out", inTrackId = "in",
        djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = frozenExitMs, frozenEntryMs = 8_000L, swapDownbeatMs = 0L,
        overlapDurationMs = 16_000L, barDurationMs = barDurationMs,
        recipeId = "recipe-exit", recipeName = "Mix", requiredStems = requiredStems, candidateEvidence = evidence,
    )

    private fun samePlanExitTarget(): EngineStemTarget {
        val required = setOf(
            DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
            DeckStemRequirement(DeckTarget.IN, StemKind.DRUMS),
        )
        return requireNotNull(EngineStemTarget.from(stemLeadPlan(requiredStems = required), dryVariant = true))
    }

    private fun fullUpgradeExitTarget(): EngineStemTarget {
        val hint = CandidateScoreSummary(
            recipeId = "recipe-exit", recipeName = "Mix", score = 1.0,
            exitMs = 200_000L, entryMs = 8_000L, overlapMs = 16_000L,
            needsStems = true, stemsReady = false,
            requiredStemDecks = setOf(DeckTarget.OUT, DeckTarget.IN),
        )
        val dry = stemLeadPlan(evidence = CandidateEvidence(assumed = listOf(hint)))
        return requireNotNull(EngineStemTarget.from(dry, dryVariant = false))
    }

    /**
     * Same-plan production values (120 BPM): exit 200 s, deadline 192 s
     * (commit lead 8 s). At position 150 s the exit lead is 50 s (admit) but
     * the deadline lead is 42 s (the earlier patch refused). Both cold
     * admission and the fresh-separation boundary must admit on the exit.
     */
    @Test
    fun samePlanExitLeadAdmitsAt50sToExitBelow45sToDeadline() {
        val target = samePlanExitTarget()
        assertTrue(target.samePlan)
        assertEquals(200_000L, target.exitMs)
        assertEquals(192_000L, target.deadlineMs())
        val s = StemSchedule()
        target(s)
        val positionMs = 150_000L
        val analysisLeadMs = 260_000L - positionMs
        assertEquals(50_000L, targetLeadMs(target.exitMs, positionMs))
        assertEquals(42_000L, targetLeadMs(target.deadlineMs(), positionMs))
        assertNull(admissionDefer(s, target.exitMs, positionMs, analysisLeadMs))
        assertNull(boundaryDefer(s, transitionStartMs = target.exitMs, positionMs = positionMs, analysisLeadMs = analysisLeadMs))
        // The deadline endpoint would refuse — the split is what admits.
        assertEquals("lead", boundaryDefer(s, transitionStartMs = target.deadlineMs(), positionMs = positionMs, analysisLeadMs = analysisLeadMs))
    }

    /**
     * Full-upgrade production values (120 BPM): exit 200 s, deadline 177 s
     * (commit lead 8 s + 15 s safety margin). At position 150 s: exit lead
     * 50 s admits; deadline lead 27 s would refuse.
     */
    @Test
    fun fullUpgradeExitLeadAdmitsAt50sToExitBelow45sToDeadline() {
        val target = fullUpgradeExitTarget()
        assertTrue(!target.samePlan)
        assertEquals(200_000L, target.exitMs)
        assertEquals(177_000L, target.deadlineMs())
        val s = StemSchedule()
        target(s)
        val positionMs = 150_000L
        val analysisLeadMs = 260_000L - positionMs
        assertEquals(50_000L, targetLeadMs(target.exitMs, positionMs))
        assertEquals(27_000L, targetLeadMs(target.deadlineMs(), positionMs))
        assertNull(admissionDefer(s, target.exitMs, positionMs, analysisLeadMs))
        assertNull(boundaryDefer(s, transitionStartMs = target.exitMs, positionMs = positionMs, analysisLeadMs = analysisLeadMs))
        assertEquals("lead", boundaryDefer(s, transitionStartMs = target.deadlineMs(), positionMs = positionMs, analysisLeadMs = analysisLeadMs))
    }

    /** Inclusive 45 s boundary on the exit: 45 000 admits, 44 999 refuses. */
    @Test
    fun exact45sLeadToExitPassesAnd44_999Refuses() {
        assertEquals(45_000L, StemBudgetGate.MIN_LEAD_TIME_MS)
        val target = samePlanExitTarget()
        val s = StemSchedule()
        target(s)
        val analysisLeadMs = 999_000L
        assertNull(admissionDefer(s, target.exitMs, target.exitMs - 45_000L, analysisLeadMs))
        assertNull(boundaryDefer(s, transitionStartMs = target.exitMs, positionMs = target.exitMs - 45_000L, analysisLeadMs = analysisLeadMs))
        assertEquals("lead", admissionDefer(s, target.exitMs, target.exitMs - 44_999L, analysisLeadMs))
        assertEquals("lead", boundaryDefer(s, transitionStartMs = target.exitMs, positionMs = target.exitMs - 44_999L, analysisLeadMs = analysisLeadMs))
    }

    /**
     * Stale-early analysis veto removed at admission: the analysis exit
     * (100 s) is earlier than the real transition start (200 s), so at
     * position 150 s the analysis lead alone would veto ("lead"), but the
     * real exit lead is 50 s. Unknown real timing keeps the analysis veto.
     */
    @Test
    fun staleEarlyAnalysisExitDoesNotVetoColdAdmission() {
        val s = StemSchedule()
        target(s)
        val positionMs = 150_000L
        val staleAnalysisLeadMs = 100_000L - positionMs
        assertEquals(
            "lead",
            StemBudgetGate.deferReason(
                StemBudgetGate.NOMINAL_THERMAL_STATUS, 100, staleAnalysisLeadMs, peakIncrementBytes = 0L,
            ),
        )
        assertNull(admissionDefer(s, transitionStartMs = 200_000L, positionMs = positionMs, analysisLeadMs = staleAnalysisLeadMs))
        // Retained unknown fallback: no transition start / no position supplier
        // value (paused) rejudges the analysis lead unchanged.
        assertEquals("lead", admissionDefer(s, transitionStartMs = null, positionMs = positionMs, analysisLeadMs = staleAnalysisLeadMs))
        assertEquals("lead", admissionDefer(s, transitionStartMs = 200_000L, positionMs = null, staleAnalysisLeadMs))
        assertNull(admissionDefer(s, transitionStartMs = null, positionMs = positionMs, analysisLeadMs = 50_000L))
    }

    /**
     * Boundary on real exit timing: stale-late analysis (200 s) passes while
     * the real exit (100 s) has 40 s at position 60 s — boundary refuses;
     * unavailable real timing falls back to the analysis lead.
     */
    @Test
    fun coldTargetBoundaryUsesRealExitNotStaleAnalysisExit() {
        val s = StemSchedule()
        target(s)
        val positionMs = 60_000L
        val analysisLeadMs = 200_000L - positionMs
        assertEquals(40_000L, targetLeadMs(transitionStartMs = 100_000L, positionMs = positionMs))
        assertEquals(
            40_000L,
            boundaryLeadMs(StemPurpose.TARGET, transitionStartMs = 100_000L, positionMs = positionMs, analysisLeadMs = analysisLeadMs, rateMeasured = false),
        )
        assertNull(
            StemBudgetGate.deferReason(
                StemBudgetGate.NOMINAL_THERMAL_STATUS, 100, analysisLeadMs, peakIncrementBytes = 0L,
            ),
        )
        assertEquals("lead", boundaryDefer(s, transitionStartMs = 100_000L, positionMs = positionMs, analysisLeadMs = analysisLeadMs))
        assertNull(targetLeadMs(transitionStartMs = null, positionMs = positionMs))
        assertEquals(
            analysisLeadMs,
            boundaryLeadMs(StemPurpose.TARGET, transitionStartMs = null, positionMs = positionMs, analysisLeadMs = analysisLeadMs, rateMeasured = false),
        )
        assertEquals(
            analysisLeadMs,
            boundaryLeadMs(StemPurpose.TARGET, transitionStartMs = 100_000L, positionMs = null, analysisLeadMs = analysisLeadMs, rateMeasured = false),
        )
        assertNull(boundaryDefer(s, transitionStartMs = null, positionMs = positionMs, analysisLeadMs = analysisLeadMs))
    }

    /**
     * Time lost waiting: admission passes at 50 s to the exit, the lane/permit
     * wait advances playback to 10 s, and the first separation must not start.
     */
    @Test
    fun timeLostWaitingRefusesBeforeFirstSeparation() {
        fun region(start: Double) = LoopRegion(FloatArray(10), FloatArray(10), start)
        fun fakeStems(start: Double) = StemSet(10, 10, start, emptyMap(), emptyMap(), 4, .9f)
        val s = StemSchedule()
        val token = target(s)
        val transitionStartMs = 100_000L
        var positionMs = 50_000L
        assertNull(admissionDefer(s, transitionStartMs, positionMs, 200_000L - positionMs))
        assertNull(boundaryDefer(s, transitionStartMs, positionMs, 200_000L - positionMs))
        positionMs = 90_000L
        var separationEntered = false
        val results = mutableListOf<String>()
        prefetchStemWindows(
            windows = listOf(137.7 to 162.7),
            enabled = { true },
            shouldAbort = {
                s.abortCause(StemPurpose.TARGET, token, listOf(25.0), 0L, null, frozenPlan = false) != null
            },
            decode = { a, _ -> region(a) },
            cached = { null },
            separate = { pcm ->
                if (boundaryDefer(s, transitionStartMs, positionMs, 200_000L - positionMs) != null) null
                else {
                    separationEntered = true
                    fakeStems(pcm.start)
                }
            },
            onResult = { _, status, _ -> results.add(status) },
        )
        assertEquals(listOf("absent"), results)
        assertTrue(!separationEntered)
    }

    /**
     * Admitted work continuing: once separation starts, the exit lead
     * collapsing mid-window must not stop it (abort poll admission=false).
     */
    @Test
    fun admittedTargetContinuesWhenExitLeadShortensMidWindow() {
        fun region(start: Double) = LoopRegion(FloatArray(10), FloatArray(10), start)
        fun fakeStems(start: Double) = StemSet(10, 10, start, emptyMap(), emptyMap(), 4, .9f)
        val s = StemSchedule()
        val token = target(s)
        val transitionStartMs = 100_000L
        var positionMs = 50_000L
        assertNull(boundaryDefer(s, transitionStartMs, positionMs, 200_000L - positionMs))
        var abortedMidWindow = false
        val abortNow = {
            s.abortCause(StemPurpose.TARGET, token, listOf(25.0), 0L, null, frozenPlan = false) != null
        }
        val results = mutableListOf<String>()
        prefetchStemWindows(
            windows = listOf(137.7 to 162.7),
            enabled = { true },
            shouldAbort = abortNow,
            decode = { a, _ -> region(a) },
            cached = { null },
            separate = { pcm ->
                var stopped = false
                while (positionMs < 95_000L && !stopped) {
                    positionMs += 5_000L
                    stopped = abortNow()
                }
                abortedMidWindow = stopped
                if (stopped) null else fakeStems(pcm.start)
            },
            onResult = { _, status, _ -> results.add(status) },
        )
        assertEquals(listOf("computed"), results)
        assertTrue(!abortedMidWindow)
        assertEquals(5_000L, targetLeadMs(transitionStartMs, positionMs))
        assertEquals("lead", boundaryDefer(s, transitionStartMs, positionMs, 200_000L - positionMs))
    }

    /**
     * Cancellation unchanged: closing the attempt mid-window makes the abort
     * poll fire (STOP_PAIR_CLOSED); the window yields no stems.
     */
    @Test
    fun cancelledAttemptStopsWindowMidSeparation() {
        fun region(start: Double) = LoopRegion(FloatArray(10), FloatArray(10), start)
        fun fakeStems(start: Double) = StemSet(10, 10, start, emptyMap(), emptyMap(), 4, .9f)
        val s = StemSchedule()
        val token = target(s)
        val transitionStartMs = 100_000L
        val positionMs = 50_000L
        assertNull(boundaryDefer(s, transitionStartMs, positionMs, 200_000L - positionMs))
        val abortNow = {
            s.abortCause(StemPurpose.TARGET, token, listOf(25.0), 0L, null, frozenPlan = false) != null
        }
        var stoppedByAbort = false
        val results = mutableListOf<String>()
        prefetchStemWindows(
            windows = listOf(137.7 to 162.7),
            enabled = { true },
            shouldAbort = abortNow,
            decode = { a, _ -> region(a) },
            cached = { null },
            separate = { pcm ->
                // Cancellation lands after entry: attempt closed, abort poll fires.
                s.onAttemptClosed(token)
                stoppedByAbort = abortNow()
                if (stoppedByAbort) null else fakeStems(pcm.start)
            },
            onResult = { _, status, _ -> results.add(status) },
        )
        assertTrue(stoppedByAbort)
        assertEquals(listOf("absent"), results)
        assertTrue(!s.isCurrentAttempt(StemPurpose.TARGET, token))
    }

    /**
     * Measured rate: cold lead off at admission and boundary; the estimate
     * still refuses against remaining-to-DEADLINE (endpoint unchanged).
     */
    @Test
    fun measuredRateSkipsColdExitLeadButDeadlineEstimateStillRefuses() {
        val s = StemSchedule()
        val token = target(s)
        val target = samePlanExitTarget()
        s.timings.record(audioSeconds = 48.0, elapsedMs = 62_700L)
        assertEquals(
            Long.MAX_VALUE,
            boundaryLeadMs(StemPurpose.TARGET, transitionStartMs = 65_000L, positionMs = 60_000L, analysisLeadMs = 140_000L, rateMeasured = true),
        )
        assertNull(boundaryDefer(s, transitionStartMs = 65_000L, positionMs = 60_000L, analysisLeadMs = 140_000L))
        assertNull(admissionDefer(s, transitionStartMs = 65_000L, positionMs = 60_000L, analysisLeadMs = 140_000L))
        // Same 5 s to the deadline with a measured estimate that cannot fit.
        val remainingToDeadlineMs = target.deadlineMs() - (target.deadlineMs() - 5_000L)
        assertEquals(5_000L, remainingToDeadlineMs)
        assertEquals(
            StemGateDecision.STOP_ESTIMATED_LATE,
            s.admission(StemPurpose.TARGET, token, listOf(28.0, 28.0), remainingMs = remainingToDeadlineMs, frozenPlan = false),
        )
    }

    /** Cache and prefetch preserved: cached hits skip the boundary; prefetch keeps its analysis lead. */
    @Test
    fun cachedWindowBypassesColdBoundaryAndPrefetchKeepsAnalysisLead() {
        fun region(start: Double) = LoopRegion(FloatArray(10), FloatArray(10), start)
        fun fakeStems(start: Double) = StemSet(10, 10, start, emptyMap(), emptyMap(), 4, .9f)
        val s = StemSchedule()
        target(s)
        assertEquals("lead", boundaryDefer(s, transitionStartMs = 65_000L, positionMs = 60_000L, analysisLeadMs = 140_000L))
        var separationEntered = false
        val results = mutableListOf<String>()
        prefetchStemWindows(
            windows = listOf(137.7 to 162.7),
            enabled = { true },
            shouldAbort = { false },
            decode = { a, _ -> region(a) },
            cached = { pcm -> fakeStems(pcm.start) },
            separate = {
                separationEntered = true
                fakeStems(it.start)
            },
            onResult = { _, status, _ -> results.add(status) },
        )
        assertEquals(listOf("cached"), results)
        assertTrue(!separationEntered)
        // Prefetch: real target timing is ignored, analysis lead governs.
        assertEquals(
            1_000L,
            boundaryLeadMs(StemPurpose.PREFETCH, transitionStartMs = 200_000L, positionMs = 150_000L, analysisLeadMs = 1_000L, rateMeasured = false),
        )
        assertEquals(
            1_000L,
            boundaryLeadMs(StemPurpose.PREFETCH, transitionStartMs = null, positionMs = null, analysisLeadMs = 1_000L, rateMeasured = true),
        )
    }

    /** A song restored from the store without an outro section must not read as having no time left. */
    @Test
    fun aSongWithoutAnOutroIsLeftAtItsEnd() {
        val restored = TrackAnalysis(trackId = "out", duration = 167.0, contentEndTime = 165.0)
        assertEquals(165_000L, latestExitMs(restored))
        assertEquals(167_000L, latestExitMs(restored.copy(contentEndTime = 0.0)))
        assertEquals(140_000L, latestExitMs(restored.copy(outroStartTime = 140.0)))
        assertNull(latestExitMs(TrackAnalysis(trackId = "out")))
    }
}
