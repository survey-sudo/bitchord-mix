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
import com.music.bitchord.djmix.core.contracts.ThermalLevel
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
            assertNotNull(r.inputs[1].exactStemInputs)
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

    @Test fun rankAndAttachAskForTheSameConcretePcmAndKinds() {
        Rig(cacheExact = true).use { r ->
            r.run()
            assertEquals(r.original.transitionPlanV1?.planId, r.pair.transitionPlanV1?.planId)
            assertTrue(r.cacheQueries.size >= 2)
            assertEquals(r.cacheQueries[0], r.cacheQueries[r.cacheQueries.size / 2])
            assertEquals(r.cacheQueries[1], r.cacheQueries[r.cacheQueries.size / 2 + 1])
            assertTrue(r.cacheQueries.first().second.contains(com.music.bitchord.playback.smart.StemKind.DRUMS))
            assertNotNull(r.pair.outStems)
        }
    }

    @Test fun stemReadinessRefusalIsLoggedPerCandidateAndDeckAndDeduped() {
        Rig().use { r ->
            r.run()
            val originalId = requireNotNull(r.original.transitionPlanV1).planId
            assertEquals(listOf(originalId to false), r.readinessChecked)
            fun logged() = r.events.filter { it.first == "mix.stems.readiness" }.map { it.second }
                .filter { it["planId"] == originalId }
            val refusal = logged().single()
            assertEquals(7L, refusal["generation"])
            assertEquals(originalId, refusal["planId"])
            assertEquals("out:lookup_null", refusal["reason"])
            assertNotNull(refusal["outWindow"])
            // The rig probed the same candidate twice; the refusal is logged once.
            assertEquals(1, logged().size)
        }
        Rig(cacheExact = true).use { r ->
            r.run()
            val originalId = requireNotNull(r.original.transitionPlanV1).planId
            assertTrue(r.events.none { it.first == "mix.stems.readiness" && it.second["planId"] == originalId })
        }
    }

    @Test fun duplicatePlacementStillAdvancesToTheDryPass() {
        Rig(rerank = Rerank.DUPLICATE).use { r ->
            r.run()
            assertTrue(r.original.transitionPlanV1!!.planId in r.inputs[1].excludedPlanIds)
            assertTrue(r.inputs[2].preferNoStemVariant)
            assertEquals(PrepState.PREPARED, r.pair.state)
            assertTrue(requireNotNull(r.pair.transitionPlanV1).requiredStems.isEmpty())
        }
    }

    @Test fun earlyBackgroundThermalOrCommitRequestsRankedDryRecoveryAndDoesNotMoveThePhrase() {
        val frozen = Rig().use { r -> r.run(); requireNotNull(r.original.transitionPlanV1) }
        val pending = MixState.Preparing(PairKey("out", "in"), frozen.generation, frozen.djLevel,
            plan = frozen.copy(nextEligiblePhraseMs = frozen.frozenExitMs + 20_000),
            regionsReady = true, stemsRequired = frozen.requiredStems.size, lastPositionMs = 140_000,
            variantRevision = 12, floorAttempted = true)
        val events = listOf(MixEvent.Backgrounded(true), MixEvent.ThermalChanged(
            ThermalLevel.SEVERE), MixEvent.Tick(frozen.frozenExitMs - 1_000, true),
            MixEvent.RegionsReady(frozen.planId, frozen.generation, stemCacheMiss = true, variantRevision = 12))
        for (event in events) {
            val (next, effects) = MixMachine.reduce(pending, event)
            val attempt = effects.filterIsInstance<MixEffect.StartPrepare>().single()
            assertEquals(pending.plan, attempt.stemRecoveryFrom)
            assertEquals(frozen.generation + 1, attempt.generation)
            assertEquals(event !is MixEvent.RegionsReady, attempt.preferNoStemVariant)
            assertTrue(effects.none { it is MixEffect.PrepareRenderer || it is MixEffect.CancelPrepare })
            assertEquals(next, MixMachine.reduce(next, MixEvent.PlanFrozen(frozen, frozen.generation, 12)).first)
            val floor = frozen.copy(isFloor = true, planId = "anchored-floor", generation = attempt.generation,
                requiredStems = emptySet(), hasNoStemVariant = true)
            assertEquals(floor, MixMachine.reduce(next, MixEvent.PlanFrozen(floor, attempt.generation, 13)).first.plan)
            assertNull(MixMachine.reduce(next, MixEvent.PlanFrozen(floor.copy(frozenExitMs = floor.frozenExitMs + 2000),
                attempt.generation, 13)).first.plan)
        }
        val ready = pending.copy(stemsReady = true)
        assertTrue(MixMachine.reduce(ready, MixEvent.Backgrounded(true)).second.none { it is MixEffect.StartPrepare })
    }

    private enum class Rerank { STEMLESS, NOTHING, STEM_AGAIN, DUPLICATE }

    private class Rig(
        private val rerank: Rerank = Rerank.STEMLESS,
        private val refuseFloor: Boolean = false,
        private val cacheExact: Boolean = false,
    ) : StemWindowHost, AutoCloseable {
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val mainDispatcher = Dispatchers.Unconfined
        override val stemExecutor = Executors.newSingleThreadExecutor()
        override val stemLock = Any()
        val inputs = mutableListOf<PlanInput>()
        val decoded = mutableMapOf<String, LoopRegion>()
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        val cacheQueries = mutableListOf<Pair<Triple<String, Double, Int>, Set<com.music.bitchord.playback.smart.StemKind>>>()
        val readinessChecked = mutableListOf<Pair<String?, Boolean>>()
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
                return stemPlan(input, "forced-stem-move").also {
                    original = it
                    if (cacheExact) assertTrue(input.exactStemInputs?.invoke(it) == true)
                    else {
                        val exact = input.exactStemInputs
                        readinessChecked += it.transitionPlanV1?.planId to (exact?.invoke(it) == true)
                        exact?.invoke(it) // second probe: the refusal must be deduped
                    }
                }
            }
            // The re-rank. Which technique a ranker likes today is not under test: only how the lifecycle reacts.
            return when (rerank) {
                // A generic selector returning a separately placed floor cannot consume the anchor fallback.
                Rerank.NOTHING -> stemlessPlan(input).let { it.copy(transitionPlanV1 = it.transitionPlanV1?.copy(isFloor = true)) }
                Rerank.STEMLESS -> stemlessPlan(input)
                Rerank.DUPLICATE -> if (!input.preferNoStemVariant) original else stemlessPlan(input)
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
        override fun recentRecipeIdsSnapshot(planningGeneration: Long) = emptyList<String>()
        override fun currentTransitionsSinceLastAbrupt() = 999
        override fun lookupStems(id: String, dry: LoopRegion, rate: Int,
            kinds: Collection<com.music.bitchord.playback.smart.StemKind>): StemSet? {
            if (!cacheExact) return null
            cacheQueries += Triple(id, dry.start, dry.left.size) to kinds.toSet()
            val channels = kinds.associateWith { FloatArray(dry.left.size) }
            return StemSet(rate, dry.left.size, dry.start, channels, channels, kinds.size, 1f)
        }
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
