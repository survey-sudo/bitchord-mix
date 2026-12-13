package com.music.bitchord.playback.smart

import com.music.bitchord.playback.djmix.PrepPriority
import com.music.bitchord.playback.loopmix.LoopRegion
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class StemPrefetchTest {
    @Test fun disabledUserSettingOrKillSwitchNeverStartsBackgroundWork() {
        for ((userEnabled, killed) in listOf(false to false, true to true, false to true)) {
            prefetchStemWindows(
                windows = listOf(0.0 to 24.0), enabled = { userEnabled && !killed }, shouldAbort = { false },
                decode = { _, _ -> error("Disabled stems must not decode") },
                cached = { error("Disabled stems must not load") },
                separate = { error("Disabled stems must not separate") },
                onResult = { _, _, _ -> error("Disabled stems must not publish") },
            )
        }
    }

    @Test fun disablingAfterDecodePreventsInferenceAndPublication() {
        var enabled = true
        prefetchStemWindows(
            windows = listOf(0.0 to 24.0), enabled = { enabled }, shouldAbort = { false },
            decode = { _, _ -> enabled = false; LoopRegion(FloatArray(10), FloatArray(10), 0.0) },
            cached = { error("Disabled during decode") }, separate = { error("Disabled during decode") },
            onResult = { _, _, _ -> error("Disabled during decode") },
        )
    }

    @Test fun cachedWindowsSkipInferenceAndCancelledWorkStopsBeforeTheNextWindow() {
        var cancelled = false
        val statuses = mutableListOf<String>()
        prefetchStemWindows(
            windows = listOf(0.0 to 24.0, 12.0 to 36.0), enabled = { true }, shouldAbort = { cancelled },
            decode = { start, _ -> LoopRegion(FloatArray(10), FloatArray(10), start) },
            cached = { pcm -> StemSet(10, 10, pcm.start, emptyMap(), emptyMap(), 4, .9f) },
            separate = { error("Cache hit must not separate") },
            onResult = { _, status, _ -> statuses += status; cancelled = true },
        )
        assertEquals(listOf("cached"), statuses)
    }

    @Test fun headAndTailCoverageIsBoundedAndOverlapsWithoutGaps() {
        val saved = AutomixV2Stems.maxRegionSeconds
        try {
            AutomixV2Stems.maxRegionSeconds = 48.0
            val tail = stemPrefetchWindows(200.0, 198.0, outgoing = true)
            val head = stemPrefetchWindows(200.0, 198.0, outgoing = false)
            assertEquals(110.0, tail.first().first, 1e-6)
            assertEquals(198.0, tail.last().second, 1e-6)
            assertEquals(0.0, head.first().first, 1e-6)
            assertEquals(90.0, head.last().second, 1e-6)
            for (windows in listOf(tail, head)) {
                assertTrue(windows.all { (from, to) -> to > from && to - from <= 48.000001 })
                assertTrue(windows.zipWithNext().all { (a, b) -> a.second - b.first >= 28.0 - 1e-6 })
                // A full 24 s overlap plus its 4 s vocal release must fit across chunk boundaries.
                var from = windows.first().first
                while (from + 28.0 <= windows.last().second) {
                    assertTrue(windows.any { (a, b) -> a <= from + 1e-6 && b >= from + 28.0 - 1e-6 })
                    from += .25
                }
            }
            assertEquals(27.0, stemPrefetchWindows(60.0, null, false).last().second, 1e-6)
        } finally { AutomixV2Stems.maxRegionSeconds = saved }
    }

    @Test fun stemsYieldToMixThenRenderThenAnalysisThenDecodeAndOtherwiseRun() {
        assertEquals("mix", stemYieldReason(mixCritical = true, renderBuilding = true, analysisPending = true, decodePending = true))
        assertEquals("render", stemYieldReason(mixCritical = false, renderBuilding = true, analysisPending = true, decodePending = true))
        assertEquals("analysis", stemYieldReason(mixCritical = false, renderBuilding = false, analysisPending = true, decodePending = true))
        assertEquals("decode", stemYieldReason(mixCritical = false, renderBuilding = false, analysisPending = false, decodePending = true))
        assertNull("nothing pair-critical pending: stems run", stemYieldReason(false, false, false, false))
    }

    @Test fun aPendingFloorHoldsStemsAfterAnalysisAndBeforePlanningAndDecode() {
        assertEquals("floor", stemYieldReason(mixCritical = false, renderBuilding = false, analysisPending = false,
            decodePending = true, planningPending = true, floorPending = true))
        assertEquals("analysis", stemYieldReason(mixCritical = false, renderBuilding = false, analysisPending = true,
            decodePending = false, floorPending = true))
        assertNull("a floor that is PREPARED no longer holds stems", stemYieldReason(false, false, false, false, floorPending = false))
    }

    @Test fun floorPreparationIsNeverQueuedBehindAStemWindow() {
        // Reserved when the pair is admitted, released at PREPARED: in between no window is admitted, so
        // none holds the lane or the heavy-job permit, and the floor's own heavy work runs at once.
        val owner = Any()
        PrepPriority.reserveFloor(owner, 1L)
        val windowsAdmitted = AtomicInteger(0)
        try {
            runBlocking {
                val admitted = async {
                    val ok = awaitStemAdmission(
                        yieldReason = { stemYieldReason(false, false, false, false, floorPending = PrepPriority.floorReservedBy(owner)) },
                        giveUp = { false },
                        pollMs = 5L,
                    )
                    if (ok) windowsAdmitted.incrementAndGet()
                    ok
                }
                delay(60L)
                assertFalse("no stem window is admitted while the floor is pending", admitted.isCompleted)
                // The floor's render-lane work is not behind anything.
                com.music.bitchord.playback.djmix.DjmixHeavyJobLock.submitRender { }.get(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
                assertEquals(0, windowsAdmitted.get())
                PrepPriority.releaseFloor(owner)
                assertTrue("stems resume as soon as the floor is PREPARED", withTimeout(2_000L) { admitted.await() })
            }
        } finally {
            PrepPriority.releaseFloor(owner)
        }
        assertEquals(1, windowsAdmitted.get())
    }

    @Test fun admissionHoldsWhileAnalysisIsPendingThenOpensWithoutGivingUp() {
        val analysisPending = AtomicBoolean(true)
        val polls = AtomicInteger(0)
        val announced = CopyOnWriteArrayList<String>()
        runBlocking {
            val admitted = async {
                awaitStemAdmission(
                    yieldReason = {
                        polls.incrementAndGet()
                        stemYieldReason(false, false, analysisPending.get(), false)
                    },
                    giveUp = { false },
                    pollMs = 5L,
                    onWaiting = { announced += it },
                )
            }
            delay(60L)
            assertFalse("stems must not be admitted while analysis is pending", admitted.isCompleted)
            analysisPending.set(false)
            assertTrue(withTimeout(2_000L) { admitted.await() })
        }
        assertTrue("it polled while held", polls.get() > 2)
        assertEquals("one distinct reason is reported once, not every poll", listOf("analysis"), announced.toList())
    }

    @Test fun admissionReportsEachDistinctReasonAndNeverStartsWorkWhenGivenUp() {
        val reason = AtomicInteger(0)
        val announced = CopyOnWriteArrayList<String>()
        val gaveUp = AtomicBoolean(false)
        val admitted = runBlocking {
            awaitStemAdmission(
                yieldReason = {
                    when (reason.getAndIncrement()) {
                        in 0..2 -> "analysis"
                        in 3..5 -> "decode"
                        else -> { gaveUp.set(true); "analysis" }
                    }
                },
                giveUp = { gaveUp.get() },
                pollMs = 1L,
                onWaiting = { announced += it },
            )
        }
        assertFalse("giving up means the window is never admitted", admitted)
        assertEquals(listOf("analysis", "decode", "analysis"), announced.toList())
    }

    @Test fun admissionGivesUpImmediatelyWhenThePairIsNoLongerWantedEvenIfNothingYields() {
        val admitted = runBlocking {
            awaitStemAdmission(yieldReason = { null }, giveUp = { true }, pollMs = 1L)
        }
        assertFalse(admitted)
    }

    @Test fun aWindowThatYieldsAfterDecodeNeitherSeparatesNorPublishesAndCanBeRunAgain() {
        // The running window stops at a chunk boundary when analysis arrives; the caller re-admits it later.
        val yieldNow = AtomicBoolean(false)
        val separated = AtomicInteger(0)
        val published = CopyOnWriteArrayList<String>()
        fun run() = prefetchStemWindows(
            windows = listOf(0.0 to 24.0), enabled = { true }, shouldAbort = { yieldNow.get() },
            decode = { start, _ -> yieldNow.set(true); LoopRegion(FloatArray(10), FloatArray(10), start) },
            cached = { null },
            separate = { separated.incrementAndGet(); null },
            onResult = { _, status, _ -> published += status },
        )
        run()
        assertEquals("yielded before inference", 0, separated.get())
        assertTrue("nothing is published for a yielded window", published.isEmpty())
        yieldNow.set(false)
        prefetchStemWindows(
            windows = listOf(0.0 to 24.0), enabled = { true }, shouldAbort = { yieldNow.get() },
            decode = { start, _ -> LoopRegion(FloatArray(10), FloatArray(10), start) },
            cached = { null },
            separate = { separated.incrementAndGet(); StemSet(10, 10, 0.0, emptyMap(), emptyMap(), 4, .9f) },
            onResult = { _, status, _ -> published += status },
        )
        assertEquals(1, separated.get())
        assertEquals(listOf("computed"), published.toList())
    }

    /** What a cache holding exactly [regions] reports for a window: the latest end of a region containing it. */
    private fun cacheOf(regions: List<Pair<Double, Double>>): (Double, Double) -> Double? = { from, span ->
        regions.filter { it.first <= from + 1e-9 && it.second >= from + span - 1e-9 }.maxOfOrNull { it.second }
    }

    /** True when every [span]-long window inside [start]..[end] lies wholly inside one of [regions]. */
    private fun servesEveryWindow(regions: List<Pair<Double, Double>>, start: Double, end: Double, span: Double): Boolean {
        var from = start
        while (from + span <= end + 1e-9) {
            if (regions.none { it.first <= from + 1e-6 && it.second >= from + span - 1e-6 }) return false
            from += .05
        }
        return true
    }

    @Test fun aPlanResumesWhereAlreadyCachedRegionsStopServingWindows() {
        val saved = AutomixV2Stems.maxRegionSeconds
        try {
            AutomixV2Stems.maxRegionSeconds = 48.0
            val fresh = stemPrefetchWindows(200.0, 198.0, outgoing = true)
            assertEquals(3, fresh.size)

            // The first tile already exists: only what it cannot serve is separated.
            val resumed = stemPrefetchWindows(200.0, 198.0, outgoing = true, coveredThrough = cacheOf(fresh.take(1)))
            assertEquals(fresh.drop(1), resumed)

            // The last tile exists: the earlier ones are still needed, the later ones are not.
            val tailCached = stemPrefetchWindows(200.0, 198.0, outgoing = true, coveredThrough = cacheOf(fresh.takeLast(1)))
            assertEquals(2, tailCached.size)
            assertEquals(fresh.first(), tailCached.first())

            // Everything cached: nothing to separate.
            assertTrue(stemPrefetchWindows(200.0, 198.0, outgoing = true, coveredThrough = cacheOf(fresh)).isEmpty())
        } finally { AutomixV2Stems.maxRegionSeconds = saved }
    }

    @Test fun aPlanNeverSeparatesWhatEarlierDifferentlyAlignedRegionsAlreadyCover() {
        val saved = AutomixV2Stems.maxRegionSeconds
        try {
            AutomixV2Stems.maxRegionSeconds = 48.0
            // Regions an earlier run separated when the track's audible end was 184 s and its tiles were spread
            // evenly: none of them is contained by the tiles a plan for end 198 s would ask for.
            val earlier = listOf(110.0 to 158.0, 123.0 to 171.0, 136.0 to 184.0)
            val fromScratch = stemPrefetchWindows(200.0, 198.0, outgoing = true)
            assertEquals(3, fromScratch.size)

            val needed = stemPrefetchWindows(200.0, 198.0, outgoing = true, coveredThrough = cacheOf(earlier))
            assertEquals("only the stretch beyond the cache's reach is separated", 1, needed.size)
            assertEquals(198.0, needed.single().second, 1e-6)
            assertTrue(
                "cached plus new regions still serve every window",
                servesEveryWindow(earlier + needed, 110.0, 198.0, 28.0),
            )
            assertTrue(needed.all { (from, to) -> to > from && to - from <= 48.000001 })
        } finally { AutomixV2Stems.maxRegionSeconds = saved }
    }

    @Test fun coverageAwarePlansAlwaysTerminateAndKeepEveryWindowServed() {
        val saved = AutomixV2Stems.maxRegionSeconds
        try {
            for (cap in listOf(48.0, 30.0, 26.0)) {
                AutomixV2Stems.maxRegionSeconds = cap
                for (audibleEnd in listOf(150.0, 171.3, 198.0, 200.0)) {
                    val start = 200.0 * .55
                    val required = if (cap > 28.0) 28.0 else cap / 2
                    val plan = stemPrefetchWindows(200.0, audibleEnd, outgoing = true)
                    assertTrue("cap $cap end $audibleEnd", plan.isNotEmpty() && plan.all { it.second - it.first <= cap + 1e-6 })
                    if (plan.size > 1) assertTrue(servesEveryWindow(plan, start, audibleEnd, required))
                    // With an arbitrary region cached, the rest of the plan plus that region still serves everything.
                    val cached = listOf((start + 7.3) to (start + 7.3 + cap).coerceAtMost(audibleEnd))
                    val rest = stemPrefetchWindows(200.0, audibleEnd, outgoing = true, coveredThrough = cacheOf(cached))
                    if (plan.size > 1) assertTrue("cap $cap end $audibleEnd", servesEveryWindow(cached + rest, start, audibleEnd, required))
                }
            }
        } finally { AutomixV2Stems.maxRegionSeconds = saved }
    }
}
