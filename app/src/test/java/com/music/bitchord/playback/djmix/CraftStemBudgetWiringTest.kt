package com.music.bitchord.playback.djmix

import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.StructureView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * Craft 7 eligibility wiring in the real PairPreparer/StemWindowPlanner lane:
 * fresh stems run only at NOMINAL thermal, battery > 20% and >= 45 s lead; any
 * failed resource falls back immediately (no blocking, no separateStems call).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CraftStemBudgetWiringTest {
    private val requiredPcm = ConcurrentHashMap<String, Pair<Double, Double>>()

    private data class Result(
        val state: PrepState?,
        val useNoStemVariant: Boolean?,
        val fallbackReason: String?,
        val stemCalls: Int,
        val deferredEvents: List<Map<String, Any?>>,
    )

    private fun run(
        thermalStatus: Int? = PowerManager.THERMAL_STATUS_NONE,
        batteryPercent: Int? = 100,
        positionSec: Double = 40.0,
        freshStemPeakBytes: Long = 0L,
    ): Result {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val stemCalls = AtomicInteger(0)
        val deferred = java.util.concurrent.CopyOnWriteArrayList<Map<String, Any?>>()
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { true },
            // Metadata says some window exists, so the planner may generate stem moves; the
            // exact C3 windows are a cache miss and need fresh separation.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            planSelector = TransitionPlanSelector { input ->
                val plan = testPlan()
                val prep = ChoreoSessionGlue.Prep(
                    plan = plan, forced = null, forcedRecipe = null, caps = ChoreoCaps.ALL,
                    level = input.djLevel,
                    outStructure = StructureView.best(input.outSongMap, input.outAnalysis),
                    inStructure = StructureView.best(input.inSongMap, input.inAnalysis),
                    pairKey = "${input.outTrack.id}->${input.inTrack.id}", albumOrder = false, note = "",
                )
                selectedPlan(input, plan, prep, "C3")
            },
            decodeRegion = { track, from, to, rate -> decodedRegion(track, from, to, rate) },
            separateStems = { _, left, _, rate, start, _ ->
                stemCalls.incrementAndGet()
                dummyStems(left.size, rate, start)
            },
            capabilities = { ChoreoCaps.ALL },
            positionSecProvider = { positionSec },
            thermalStatus = { thermalStatus },
            batteryPercent = { batteryPercent },
            freshStemPeakBytes = { freshStemPeakBytes },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
            telemetryEvent = { name, fields -> if (name == "mix.stems.deferred") deferred += fields },
        )
        try {
            preparer.trigger(PrepRequest(
                PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0,
                sampleRate = 8_000,
            ))
            val snap = latch {
                scheduler.advanceUntilIdle()
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED || it.lastRefusalReason != null }
            }
            assertNotNull("pair must terminate promptly without waiting for resources", snap)
            return Result(
                state = snap!!.state,
                useNoStemVariant = snap.useNoStemVariant,
                fallbackReason = snap.timings.fallbackReason,
                stemCalls = stemCalls.get(),
                deferredEvents = deferred.toList(),
            )
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun nominalBatteryAboveTwentyAndFortyFiveSecondLeadAdmitsFreshStems() {
        val result = run(thermalStatus = PowerManager.THERMAL_STATUS_NONE, batteryPercent = 21, positionSec = 115.0)
        assertEquals(PrepState.PREPARED, result.state)
        assertTrue("fresh SCNet/UMX should run at the inclusive boundaries", result.stemCalls >= 1)
        assertTrue(result.deferredEvents.isEmpty())
    }

    @Test
    fun batteryAtTwentyDefersImmediatelyToDryFallbackWithoutSeparating() {
        val result = run(batteryPercent = 20)
        assertEquals(PrepState.PREPARED, result.state)
        assertEquals(0, result.stemCalls)
        assertEquals(true, result.useNoStemVariant)
        assertTrue(result.fallbackReason.orEmpty().contains("stems_unavailable"))
        assertEquals(listOf("battery"), result.deferredEvents.map { it["reason"] })
    }

    @Test
    fun unknownBatteryDefersImmediately() {
        val result = run(batteryPercent = null)
        assertEquals(PrepState.PREPARED, result.state)
        assertEquals(0, result.stemCalls)
        assertEquals(listOf("battery"), result.deferredEvents.map { it["reason"] })
    }

    @Test
    fun thermalAboveNominalAndUnknownThermalDeferImmediately() {
        for (status in listOf(PowerManager.THERMAL_STATUS_LIGHT, PowerManager.THERMAL_STATUS_MODERATE, null)) {
            val result = run(thermalStatus = status)
            assertEquals("status=$status", PrepState.PREPARED, result.state)
            assertEquals("status=$status", 0, result.stemCalls)
            assertEquals("status=$status", listOf("thermal"), result.deferredEvents.map { it["reason"] })
        }
    }

    @Test
    fun cpuScnetMeasuredPeakRefusesBeforeSessionOpensAndStillPreparesDryTransition() {
        // Default fresh peak is CPU SCNet's measured ~1.34 GB chunk increment: even with
        // NOMINAL thermal, full battery and ample lead, no separation is attempted and
        // the same-recipe dry variant is prepared (no empty plan, no retry loop).
        val result = run(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryPercent = 100,
            positionSec = 40.0,
            freshStemPeakBytes = StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES,
        )
        assertEquals(PrepState.PREPARED, result.state)
        assertEquals(0, result.stemCalls)
        assertEquals(true, result.useNoStemVariant)
        assertTrue(result.fallbackReason.orEmpty().contains("stems_unavailable"))
        assertEquals(
            listOf(StemBudgetGate.STEM_MEMORY_BUDGET_REASON),
            result.deferredEvents.map { it["reason"] },
        )
        assertEquals(
            StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES,
            result.deferredEvents.single()["peakIncrementBytes"],
        )
        assertEquals(
            StemBudgetGate.MAX_FRESH_STEM_PEAK_INCREMENT_BYTES,
            result.deferredEvents.single()["budgetBytes"],
        )
    }

    @Test
    fun leadOneMillisecondShortDefersImmediatelyWhileExactBoundaryRuns() {
        val short = run(positionSec = 115.001)
        assertEquals(PrepState.PREPARED, short.state)
        assertEquals(0, short.stemCalls)
        assertEquals(listOf("lead"), short.deferredEvents.map { it["reason"] })
        assertTrue(short.fallbackReason.orEmpty().contains("stems_unavailable"))
    }

    private fun latch(predicate: () -> com.music.bitchord.playback.djmix.PreparedPair?): com.music.bitchord.playback.djmix.PreparedPair? {
        val deadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < deadline) {
            predicate()?.let { return it }
            Thread.sleep(10)
        }
        return predicate()
    }

    private fun selectedPlan(input: PlanInput, plan: LoopMix.Plan, prep: ChoreoSessionGlue.Prep, recipeId: String): SelectedPlan {
        val recipe = requireNotNull(RecipeRegistry.byId(recipeId))
        val bounds = LoopMixSession.decodeRequirements(plan, input.sampleRate, input.outAnalysis, input.inAnalysis, level = input.djLevel)
        requiredPcm[input.outTrack.id] = bounds.outFrom to bounds.outTo
        requiredPcm[input.inTrack.id] = bounds.inFrom to bounds.inTo
        val overlapMs = (LoopMix.Clock(plan).releaseAt * 1_000).roundToLong()
        val exitMs = (plan.out.loopStart * 1_000).roundToLong()
        val v1 = TransitionPlanV1(
            planId = "${input.outTrack.id}-${input.inTrack.id}-${input.machineGeneration}-$recipeId",
            generation = input.machineGeneration,
            outTrackId = input.outTrack.id, inTrackId = input.inTrack.id,
            djLevel = CoreDjLevel.valueOf(input.djLevel.name),
            mixEnergy = input.mixEnergy,
            geometry = if (plan.outLoops || plan.inLoops) TransitionGeometry.LOOP else TransitionGeometry.BRIDGE,
            frozenExitMs = exitMs, frozenEntryMs = (plan.inn.loopStart * 1_000).roundToLong(),
            swapDownbeatMs = exitMs + overlapMs / 2, overlapDurationMs = overlapMs,
            barDurationMs = (plan.out.beatSec * 4 * 1_000).roundToLong(),
            recipeId = recipe.id, recipeName = recipe.name,
            requiredStems = recipe.requirements.requiredStems,
            hasNoStemVariant = recipe.noStemSteps.isNotEmpty(),
        )
        return SelectedPlan(plan = plan, v2Prep = prep, transitionPlanV1 = v1, frozenRecipe = recipe, pathHint = "v2-native")
    }

    private fun decodedRegion(track: PrepTrack, from: Double, to: Double, rate: Int): LoopRegion {
        val bounds = requireNotNull(requiredPcm[track.id])
        val start = minOf(from, bounds.first)
        val end = maxOf(to, bounds.second)
        val frames = ceil((end - start) * rate).toInt() + 1
        return LoopRegion(FloatArray(frames) { 0.01f }, FloatArray(frames) { 0.01f }, start)
    }

    private fun usableAnalysis(id: String, bpm: Double = 124.0, duration: Double = 200.0): TrackAnalysis {
        val beat = 60.0 / bpm
        val beats = List((duration / beat).toInt() + 1) { it * beat }
        val bars = List((duration / (beat * 4.0)).toInt() + 1) { it * beat * 4.0 }
        val mask = FloatArray((duration * 4.0).toInt()) { 0f }
        return TrackAnalysis(
            trackId = id, status = TrackAnalysis.STATUS_READY, quality = TrackAnalysis.QUALITY_FULL,
            duration = duration, bpm = bpm, beatInterval = beat, beatConfidence = 0.9,
            key = "C major", keyConfidence = 0.9, downbeats = bars,
            vocalWindows = listOf(CurveWindow(0.0, 4.0, mask)),
            headBeats = BeatSide(beats.take(128), bars.take(32), bpm, 0.9),
            tailBeats = BeatSide(beats.takeLast(128), bars.takeLast(32), bpm, 0.9),
            introEndTime = 16.0, outroStartTime = duration - 24.0, contentEndTime = duration - 1.0,
        )
    }

    private fun dummyStems(frames: Int, sampleRate: Int, startSec: Double): StemSet {
        val left = hashMapOf(
            StemKind.VOCALS to FloatArray(frames), StemKind.OTHER to FloatArray(frames),
            StemKind.DRUMS to FloatArray(frames), StemKind.BASS to FloatArray(frames),
        )
        val right = hashMapOf(
            StemKind.VOCALS to FloatArray(frames), StemKind.OTHER to FloatArray(frames),
            StemKind.DRUMS to FloatArray(frames), StemKind.BASS to FloatArray(frames),
        )
        return StemSet(sampleRate, frames, startSec, left, right, stemCount = 4, confidence = 0.9f)
    }

    private fun testPlan(): LoopMix.Plan = LoopMix.Plan(
        out = LoopMix.Pick(160.0, 168.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
        inn = LoopMix.Pick(8.0, 16.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
        fold = 1.0, enterBars = 4, rampBars = 4, exitBars = 4, totalBars = 12,
    )
}
