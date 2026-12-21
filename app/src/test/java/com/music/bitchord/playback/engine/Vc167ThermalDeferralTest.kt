package com.music.bitchord.playback.engine

import android.content.Context
import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixMachine.EngineStep
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PrepRequest
import com.music.bitchord.playback.djmix.PrepThermalGate
import com.music.bitchord.playback.djmix.PrepTrack
import com.music.bitchord.playback.djmix.TransitionPlanSelector
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.DjLevel
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class Vc167ThermalDeferralTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vc167-thermal-test").toFile()
        setTelemetryDir(null)
        PrepThermalGate.shouldPause(null)
    }

    @After
    fun tearDown() {
        PrepThermalGate.shouldPause(null)
        unmockkAll()
        setTelemetryDir(null)
        tempDir.deleteRecursively()
    }

    private fun setTelemetryDir(dir: File?) {
        val field = AutomixTelemetry::class.java.getDeclaredField("dir")
        field.isAccessible = true
        field.set(AutomixTelemetry, dir)
    }

    @Test
    fun engineSessionDefersImmediatelyWhenSevereThermalBeforeAnyPlanningOrStemWork() = runBlocking {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analysisCalls = AtomicInteger(0)
        val planCalls = AtomicInteger(0)
        val decodeCalls = AtomicInteger(0)
        val stemCalls = AtomicInteger(0)
        val songMapCalls = AtomicInteger(0)

        val preparer = PairPreparer(
            scope = scope,
            analysisFor = {
                analysisCalls.incrementAndGet()
                TrackAnalysis(trackId = it, status = TrackAnalysis.STATUS_READY)
            },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { _, _ ->
                songMapCalls.incrementAndGet()
                null
            },
            planSelector = TransitionPlanSelector {
                planCalls.incrementAndGet()
                error("Thermally deferred engineSession must never invoke planner")
            },
            decodeRegion = { _, _, _, _ ->
                decodeCalls.incrementAndGet()
                error("Thermally deferred engineSession must never decode")
            },
            separateStems = { _, _, _, _, _, _ ->
                stemCalls.incrementAndGet()
                error("Thermally deferred engineSession must never separate stems")
            },
            thermalStatus = { PowerManager.THERMAL_STATUS_SEVERE },
            mainDispatcher = dispatcher,
        )
        try {
            val request = PrepRequest(
                outTrack = PrepTrack("track-a", 200.0),
                inTrack = PrepTrack("track-b", 200.0),
                djLevel = DjLevel.CLUB,
                positionSec = 10.0,
                sampleRate = 48_000,
                machineGeneration = 42L,
            )
            val tapeA = Tape(id = "track-a", path = "/unused/a.pcm", asset = "asset-a", frames = 200L * 48_000L)
            val tapeB = Tape(id = "track-b", path = "/unused/b.pcm", asset = "asset-b", frames = 200L * 48_000L)
            var refusal: String? = null

            val session = preparer.engineSession(
                request = request,
                a = tapeA,
                b = tapeB,
                previous = null,
                step = EngineStep.UPGRADE,
                anchor = null,
                selected = { error("Thermally deferred engineSession must not select a plan") },
                aborted = { false },
                refused = { refusal = it },
            )

            assertNull(session)
            assertEquals(PairPreparer.THERMAL_DEFERRED_REASON, refusal)
            assertEquals("thermal_deferred", refusal)
            assertEquals(0, analysisCalls.get())
            assertEquals(0, songMapCalls.get())
            assertEquals(0, planCalls.get())
            assertEquals(0, decodeCalls.get())
            assertEquals(0, stemCalls.get())
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun nextEngineStepAfterMissBreaksToTheRealCrossfadeOnThermalOrLateAndOnlyTrueGaplessFallsToGapless() {
        for (step in listOf(EngineStep.UPGRADE, EngineStep.FLOOR, EngineStep.LATER_FLOOR)) {
            assertEquals(
                "thermalDeferred must drop $step to the real fallback CROSSFADE",
                EngineStep.CROSSFADE,
                nextEngineStepAfterMiss(current = step, tooLate = false, thermalDeferred = true),
            )
            assertEquals(
                "tooLate must drop $step to the real fallback CROSSFADE",
                EngineStep.CROSSFADE,
                nextEngineStepAfterMiss(current = step, tooLate = true, thermalDeferred = false),
            )
            assertEquals(
                "tooLate + thermalDeferred must drop $step to CROSSFADE",
                EngineStep.CROSSFADE,
                nextEngineStepAfterMiss(current = step, tooLate = true, thermalDeferred = true),
            )
            assertEquals(
                "a genuinely gapless pair (album in order / repeat one / no room) still ends GAPLESS",
                EngineStep.GAPLESS,
                nextEngineStepAfterMiss(current = step, tooLate = false, thermalDeferred = false, trueGapless = true),
            )
        }

        assertEquals(
            EngineStep.FLOOR,
            nextEngineStepAfterMiss(current = EngineStep.UPGRADE, tooLate = false, thermalDeferred = false),
        )
        assertEquals(
            EngineStep.LATER_FLOOR,
            nextEngineStepAfterMiss(current = EngineStep.FLOOR, tooLate = false, thermalDeferred = false),
        )
        assertEquals(
            EngineStep.CROSSFADE,
            nextEngineStepAfterMiss(current = EngineStep.LATER_FLOOR, tooLate = false, thermalDeferred = false),
        )
    }

    @Test
    fun engineVerdictIsClosedAndKeepsCrossfadeAsFloorAndOnlySourceFaultAsAbstain() {
        val floorPlan = TransitionPlanV1(
            planId = "floor", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 60_000, frozenEntryMs = 0, swapDownbeatMs = 68_000,
            overlapDurationMs = 8_000, barDurationMs = 2_000, recipeId = "S5", recipeName = "Simple Fade",
            isFloor = true,
        )
        val plannedPlan = floorPlan.copy(planId = "planned", isFloor = false)
        assertEquals(MixVerdict.Planned(plannedPlan), engineMixVerdict(EngineStep.UPGRADE, plannedPlan, false))
        assertEquals(MixVerdict.Floor(floorPlan), engineMixVerdict(EngineStep.UPGRADE, floorPlan, false))
        for (step in listOf(EngineStep.UPGRADE, EngineStep.FLOOR, EngineStep.LATER_FLOOR)) {
            assertNull("$step is still preparing", engineMixVerdict(step, null, false))
        }
        val crossfade = engineMixVerdict(EngineStep.CROSSFADE, null, false)
        assertEquals(MixVerdict.Floor(plan = null, detail = "fallback_crossfade"), crossfade)
        assertEquals("FLOOR", crossfade?.tier)
        val hot = engineMixVerdict(EngineStep.CROSSFADE, null, true)
        assertEquals("THERMAL_DEFERRED", hot?.tier)
        assertTrue(hot is MixVerdict.ThermalDeferred)
        val gapless = engineMixVerdict(EngineStep.GAPLESS, null, false)
        assertEquals("ABSTAIN_GAPLESS", gapless?.tier)
        assertEquals(RefusalReason.GAPLESS_HANDOFF, (gapless as MixVerdict.AbstainGapless).reason)
        val fault = engineMixVerdict(EngineStep.EXO_BOUNDARY, null, false)
        assertEquals(RefusalReason.SOURCE_UNAVAILABLE, (fault as MixVerdict.AbstainGapless).reason)
    }

    @Test
    fun recentMixEventsIncludesEngineThermalDeferred() {
        val context = mockk<Context>(relaxed = true)
        every { context.getExternalFilesDir(null) } returns tempDir
        AutomixTelemetry.init(context)

        val before = System.currentTimeMillis() - 10L
        AutomixTelemetry.event(
            "engine.thermal_deferred",
            mapOf("outId" to "track-a", "inId" to "track-b", "step" to "UPGRADE", "detail" to "step=UPGRADE prepMs=0 exitLeadMs=null"),
        )

        val matched = AutomixTelemetry.recentMixEvents("track-a", "track-b", sinceMs = before)
        assertTrue(
            "Expected engine.thermal_deferred in $matched",
            matched.any { it.contains("\"ev\":\"engine.thermal_deferred\"") },
        )
    }
}
