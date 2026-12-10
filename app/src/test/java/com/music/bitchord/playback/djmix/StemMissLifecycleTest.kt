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
    @Test fun aStemMoveWithoutItsStemsIsRankedAgainstNotRewrittenIntoADryCopyOfItself() {
        Rig().use { r ->
            r.run()
            val ready = r.pair
            val failed = requireNotNull(r.original.transitionPlanV1)
            assertEquals(PrepState.PREPARED, ready.state)
            // A fresh ranking among what can play: stems may still compete on their own readiness, the floor is not asked.
            assertEquals(2, r.inputs.size)
            assertNull(r.inputs[1].floorFrom)
            assertFalse(r.inputs[1].preferNoStemVariant)
            assertNotNull(r.inputs[1].stemReadiness)
            val chosen = requireNotNull(ready.transitionPlanV1)
            assertNotEquals("fresh plan id", failed.planId, chosen.planId)
            assertFalse("a better stemless move exists, so the floor does not stand in", chosen.isFloor)
            assertTrue(chosen.requiredStems.isEmpty())
            assertNotEquals(DjTechnique.STEM_MASHUP_VOCAL_OVER, chosen.choreography?.technique)
            assertFalse(ready.useNoStemVariant)
            assertEquals("stems_unavailable_reranked", ready.timings.fallbackReason)
            val event = r.events.single { it.first == "mix.plan.reranked" }.second
            assertEquals(failed.planId, event["fromPlanId"])
            assertEquals(false, event["stemlessOnly"])
            assertEquals(0, r.separations)
        }
    }

    @Test fun onlyWhenNothingBetterCanPlayDoesTheAnchoredFloorStandInAtTheMovesOwnExitAndEntry() {
        Rig(rerank = Rerank.NOTHING).use { r ->
            r.run()
            val anchor = requireNotNull(r.original.transitionPlanV1)
            val floorInput = r.inputs.last()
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
            assertEquals("stem-rerank-floor-native", r.pair.timings.path)
        }
    }

    @Test fun aReRankedStemMoveThatAlsoMissesIsRankedAgainstStemlessSoTheLoopEnds() {
        Rig(rerank = Rerank.STEM_AGAIN).use { r ->
            r.run()
            assertEquals(3, r.inputs.size)
            assertFalse(r.inputs[1].preferNoStemVariant)
            assertTrue("the second miss ranks stemless only", r.inputs[2].preferNoStemVariant)
            assertTrue(requireNotNull(r.pair.transitionPlanV1).requiredStems.isEmpty())
            assertEquals(listOf(false, true), r.events.filter { it.first == "mix.plan.reranked" }.map { it.second["stemlessOnly"] })
        }
    }

    @Test fun aStemPlanHasNoDryVariantSoTheMachineNeverDegradesItInPlace() {
        val frozen = Rig().use { r -> r.run(); requireNotNull(r.original.transitionPlanV1) }
        fun effectsAtDegradeLead(plan: TransitionPlanV1): List<MixEffect.PrepareRenderer> {
            val preparing = MixState.Preparing(PairKey("out", "in"), plan.generation, plan.djLevel, plan = plan,
                regionsReady = true, stemsRequired = plan.requiredStems.size, lastPositionMs = 140_000)
            // Inside the last six seconds before commit with the stems still missing.
            return MixMachine.reduce(preparing, MixEvent.Tick(147_000, true)).second.filterIsInstance<MixEffect.PrepareRenderer>()
        }
        assertTrue("control: a plan with a dry variant still degrades in place",
            effectsAtDegradeLead(frozen.copy(hasNoStemVariant = true)).any { it.useNoStemVariant })
        assertTrue("a stem move has none: it is ranked against, never played as a dry copy of itself",
            effectsAtDegradeLead(frozen.copy(hasNoStemVariant = false)).none { it.useNoStemVariant })
    }

    private enum class Rerank { STEMLESS, NOTHING, STEM_AGAIN }

    private class Rig(
        private val rerank: Rerank = Rerank.STEMLESS,
        private val refuseFloor: Boolean = false,
    ) : StemWindowHost, AutoCloseable {
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val mainDispatcher = Dispatchers.Unconfined
        override val stemExecutor = Executors.newSingleThreadExecutor()
        override val stemLock = Any()
        val inputs = mutableListOf<PlanInput>()
        val decoded = mutableMapOf<String, LoopRegion>()
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        var separations = 0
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
            if (inputs.size == 1) {
                assertTrue(input.stemsExpected)
                return stemPlan(input, "forced-stem-move").also { original = it }
            }
            // The re-rank. Which technique a ranker likes today is not under test: only how the lifecycle reacts.
            return when (rerank) {
                Rerank.NOTHING -> null
                Rerank.STEMLESS -> stemlessPlan(input)
                Rerank.STEM_AGAIN -> if (!input.preferNoStemVariant) stemPlan(input, "second-stem-move") else stemlessPlan(input)
            }
        }

        private fun frozen(input: PlanInput, id: String, recipeId: String, move: Vc108Choreography, stems: Set<com.music.bitchord.djmix.core.contracts.DeckStemRequirement>): TransitionPlanV1 {
            val recipe = requireNotNull(RecipeRegistry.byId(recipeId))
            return TransitionPlanV1(
                planId = id, generation = input.machineGeneration,
                outTrackId = "out", inTrackId = "in", djLevel = DjLevel.FESTIVAL,
                geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 160_000, frozenEntryMs = 8_000,
                swapDownbeatMs = 168_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
                recipeId = recipe.id, recipeName = recipe.name, requiredStems = stems,
                hasNoStemVariant = stems.isEmpty(),
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0), choreography = move,
            )
        }

        private fun stemPlan(input: PlanInput, id: String): SelectedPlan {
            val recipe = requireNotNull(RecipeRegistry.byId("F4"))
            return requireNotNull(selector.buildConcreteFromPlanV1(
                frozen(input, id, "F4", Vc108Choreography(DjTechnique.STEM_MASHUP_VOCAL_OVER, beatMatched = true),
                    recipe.requirements.requiredStems), input, 240.0, 240.0)).also { assertNotNull(it.plan) }
        }

        private fun stemlessPlan(input: PlanInput): SelectedPlan =
            requireNotNull(selector.buildConcreteFromPlanV1(
                frozen(input, "reranked-stemless", "S2", Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true), emptySet()),
                input, 240.0, 240.0)).also { assertNotNull(it.plan) }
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
            regionStartSec: Double, shouldAbort: () -> Boolean): StemSet? { separations++; error("a stem move must not wait on live separation") }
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
