package com.music.bitchord.playback.djmix

import androidx.media3.common.MediaItem
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.machine.MixEffect
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.ChoreoScript
import com.music.bitchord.playback.smart.choreo.DjLevel as AppDjLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.math.ceil

/** A forced selection isolates preparation lifecycle from ranking or recipe taste. No JNI needed. */
class StemMissLifecycleTest {
    @Test fun stemMissKeepsFrozenRecipeExitEntryAndRegionsWhenItsDryVariantCompiles() {
        Rig().use { r ->
            r.run()
            val ready = r.pair
            assertEquals(PrepState.PREPARED, ready.state)
            assertEquals(1, r.inputs.size)
            assertEquals(r.original.transitionPlanV1, ready.transitionPlanV1)
            assertSame(r.original.plan, ready.plan)
            assertSame(r.decoded.getValue("out"), ready.outRegion)
            assertSame(r.decoded.getValue("in"), ready.inRegion)
            assertTrue(ready.useNoStemVariant)
            assertEquals("stem-miss-same-recipe-no-stem", ready.timings.path)
            assertEquals(listOf("same_recipe_no_stem"), r.rungs())
            val event = r.degradationEvents().single()
            assertEquals(ready.transitionPlanV1?.frozenExitMs, event["exitMs"])
            assertEquals(ready.transitionPlanV1?.frozenEntryMs, event["entryMs"])
            assertEquals(2, r.decodeCalls)
        }
    }

    @Test fun refusedSameRecipeDryCompileRequestsFloorAtFrozenExitAndCueBeforeAnyRerank() {
        Rig(refuseDryCompile = true).use { r ->
            r.run()
            assertEquals(2, r.inputs.size)
            val floorInput = r.inputs.last()
            val anchor = requireNotNull(r.original.transitionPlanV1)
            assertEquals(anchor, floorInput.floorFrom)
            assertTrue(floorInput.preferNoStemVariant)
            assertFalse(floorInput.stemsExpected)
            assertNotNull(floorInput.outDecodeRangeMs)
            assertNotNull(floorInput.inDecodeRangeMs)
            assertEquals(PrepState.PREPARED, r.pair.state)
            val floor = requireNotNull(r.pair.transitionPlanV1)
            assertTrue(floor.isFloor)
            assertNotEquals(anchor.planId, floor.planId)
            assertEquals(anchor.frozenExitMs, floor.frozenExitMs)
            assertEquals(anchor.frozenEntryMs, floor.frozenEntryMs)
            assertEquals("stem-miss-floor-native", r.pair.timings.path)
            assertEquals(listOf("anchored_floor"), r.rungs())
        }
    }

    @Test fun onlyAnUnavailableAnchoredFloorAllowsDryReselection() {
        Rig(refuseDryCompile = true, refuseFloor = true).use { r ->
            r.run()
            assertEquals(3, r.inputs.size)
            assertNotNull(r.inputs[1].floorFrom)
            assertNull(r.inputs[2].floorFrom)
            assertTrue(r.inputs[2].preferNoStemVariant)
            assertEquals(PrepState.PREPARED, r.pair.state)
            assertEquals(listOf("anchored_floor", "reselect"), r.rungs())
        }
    }

    @Test fun dryPreparationRequestsDryRendererForSameIdentityAndStaleCompletionIsInert() {
        Rig().use { r ->
            r.run()
            val plan = requireNotNull(r.pair.transitionPlanV1)
            val preparing = MixState.Preparing(
                PairKey("out", "in"), plan.generation, plan.djLevel,
                plan = plan, regionsReady = true, stemsRequired = plan.requiredStems.size,
            )
            val event = MixEvent.StemsReady(plan.planId, plan.generation, 0, 0,
                useNoStemVariant = r.pair.useNoStemVariant)
            val (after, effects) = MixMachine.reduce(preparing, event)
            assertTrue((after as MixState.Preparing).usingNoStemVariant)
            assertEquals(listOf(MixEffect.PrepareRenderer(plan.planId, plan.generation, true)),
                effects.filterIsInstance<MixEffect.PrepareRenderer>())
            val stale = MixMachine.reduce(preparing, event.copy(generation = plan.generation - 1))
            assertEquals(preparing, stale.first)
            assertTrue(stale.second.isEmpty())
        }
    }

    private class Rig(
        private val refuseDryCompile: Boolean = false,
        private val refuseFloor: Boolean = false,
    ) : StemWindowHost, AutoCloseable {
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val mainDispatcher = Dispatchers.Unconfined
        override val stemExecutor = Executors.newSingleThreadExecutor()
        override val stemLock = Any()
        val inputs = mutableListOf<PlanInput>()
        val decoded = mutableMapOf<String, LoopRegion>()
        private val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        var decodeCalls = 0
        private var position = 10.0
        val request = PrepRequest(PrepTrack("out", 240.0), PrepTrack("in", 240.0),
            AppDjLevel.FESTIVAL, position, sampleRate = 8_000)
        val out = analysis("out")
        val incoming = analysis("in")
        lateinit var original: SelectedPlan
        var pair = PreparedPair("out", "in", djLevel = request.djLevel, state = PrepState.ANALYZING)
        private val selector = DefaultTransitionPlanSelector()

        fun run() = StemWindowPlanner(this).planDecodeAndLaunchStems(
            7, request, PairTimings(prepStartMs = 1), out, incoming, reuseFrom = null,
        )
        fun degradationEvents() = events.filter { it.first == "mix.stems.degraded" }.map { it.second }
        fun rungs() = degradationEvents().map { it["rung"] }
        override fun selectPlan(input: PlanInput): SelectedPlan? {
            inputs += input
            if (input.floorFrom != null) return if (refuseFloor) null else selector.select(input)
            if (inputs.size > 1) {
                // The final rung returns a different executable plan deterministically;
                // only reaching this branch matters, not which technique a ranker likes today.
                val anchor = requireNotNull(original.transitionPlanV1)
                return selector.select(input.copy(floorFrom = anchor))
            }
            assertTrue(input.stemsExpected)
            val recipe = requireNotNull(RecipeRegistry.byId("F4"))
            val frozen = TransitionPlanV1(
                planId = "forced-stem-move", generation = input.machineGeneration,
                outTrackId = "out", inTrackId = "in", djLevel = DjLevel.FESTIVAL,
                geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 160_000, frozenEntryMs = 8_000,
                swapDownbeatMs = 168_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
                recipeId = recipe.id, recipeName = recipe.name,
                requiredStems = recipe.requirements.requiredStems, hasNoStemVariant = true,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0),
                choreography = Vc108Choreography(DjTechnique.STEM_MASHUP_VOCAL_OVER, beatMatched = true),
            )
            original = requireNotNull(selector.buildConcreteFromPlanV1(frozen, input, 240.0, 240.0)).let {
                // Make the compiler genuinely refuse this frozen value (its own frozen_recipe_id_mismatch
                // check); RecipeV2's constructor rejects malformed values before any compile.
                if (refuseDryCompile) it.copy(frozenRecipe = recipe.copy(id = "${recipe.id}-refused")) else it
            }
            assertNotNull(original.plan)
            return original
        }
        override fun isAborted(gen: Long) = false
        override fun nowMs() = 100L
        override fun positionSec() = position
        override fun songMapFor(trackId: String, analysis: TrackAnalysis): SongMap? = null
        override fun sungFor(trackId: String) = null
        override fun canUseStems() = false
        override fun capabilities() = ChoreoCaps.ALL
        override fun recentRecipeIdsSnapshot() = emptyList<String>()
        override fun currentTransitionsSinceLastAbrupt() = 999
        // Provisional cache hit, exact-window miss: the CPU-only miss from the live session.
        override fun hasCachedStems(trackId: String, sampleRate: Int, startSec: Double, endSec: Double) = true
        override fun resolveTransitionPlanV1(selected: SelectedPlan, request: PrepRequest, gen: Long,
            outA: TrackAnalysis, inA: TrackAnalysis, script: ChoreoScript?) = selected.transitionPlanV1
        override fun decodeRegion(track: PrepTrack, fromSec: Double, toSec: Double, sampleRate: Int): LoopRegion {
            decodeCalls++
            position = 155.0 // Decode consumed runway; it must not cause a fresh choice of moment.
            val frames = ceil((toSec - fromSec) * sampleRate).toInt() + 1
            return LoopRegion(FloatArray(frames), FloatArray(frames), fromSec).also { decoded[track.id] = it }
        }
        override fun separateStems(trackId: String, left: FloatArray, right: FloatArray, sampleRate: Int,
            regionStartSec: Double, shouldAbort: () -> Boolean): StemSet? = error("CPU miss must not launch inference")
        override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) { pair = transform(pair) }
        override fun mixExecutor(): MixExecutor? = null
        override fun onArtworkPrefetch(item: MediaItem) = Unit
        override fun prepareRendererIfCurrent(gen: Long, useNoStemVariant: Boolean) = Unit
        override fun telemetryEvent(name: String, fields: Map<String, Any?>) { events += name to fields }
        override fun close() { scope.cancel(); stemExecutor.shutdownNow() }

        private fun analysis(id: String) = TrackAnalysis(
            trackId = id, status = TrackAnalysis.STATUS_READY, quality = TrackAnalysis.QUALITY_FULL,
            duration = 240.0, bpm = 120.0, beatInterval = 0.5, beatConfidence = 0.95,
            downbeats = List(120) { it * 2.0 }, contentEndTime = 239.0,
        )
    }
}
