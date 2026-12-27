package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.machine.*
import com.music.bitchord.djmix.core.planner.*
import com.music.bitchord.playback.engine.EngineStemTarget
import com.music.bitchord.playback.engine.Tape
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.StemKind as RuntimeStem
import com.music.bitchord.playback.smart.choreo.DjLevel as RuntimeLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors

class NativePreparedSessionVerificationTest {
    private fun analysis(id: String) = TrackAnalysis(trackId = id, status = TrackAnalysis.STATUS_READY,
        quality = TrackAnalysis.QUALITY_FULL, duration = 180.0, bpm = 120.0, beatInterval = .5, beatConfidence = .99,
        downbeats = (0..90).map { it * 2.0 }, contentEndTime = 179.0,
        headBeats = BeatSide((0..180).map { it * .5 }, (0..45).map { it * 2.0 }, 120.0, .99),
        tailBeats = BeatSide((180..360).map { it * .5 }, (45..90).map { it * 2.0 }, 120.0, .99))

    private fun pair(): PreparedPair {
        val a = analysis("a")
        val b = analysis("b")
        val input = PlanInput(PrepTrack("a", 180.0), PrepTrack("b", 180.0), a, b, null, null, null, null,
            RuntimeLevel.CLUB, 48_000, 0.0, false, false, preferNoStemVariant = true, machineGeneration = 4)
        val selected = requireNotNull(DefaultTransitionPlanSelector().select(input))
        return PreparedPair("a", "b", djLevel = RuntimeLevel.CLUB, state = PrepState.PREPARED,
            plan = requireNotNull(selected.plan), v2Prep = selected.v2Prep, straightRateMode = selected.straightRateMode,
            outAnalysis = a, inAnalysis = b, generation = 4,
            transitionPlanV1 = requireNotNull(selected.transitionPlanV1), frozenRecipe = selected.frozenRecipe,
            frozenOutAnalysisV3 = selected.plannerOutAnalysis, frozenInAnalysisV3 = selected.plannerInAnalysis)
    }

    private class Host(pair: PreparedPair) : PreparedSessionHost, AutoCloseable {
        var candidates = emptyList<TransitionPlanV1>()
        var clock = 0L
        override val stateFlow = MutableStateFlow<PreparedPair?>(pair)
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val executor = Executors.newSingleThreadExecutor()
        override fun isReleased() = false
        override fun currentGeneration() = 4L
        override fun nowMs() = clock
        override fun recoveryCandidates(pair: PreparedPair) = candidates
        override fun mixExecutor(): MixExecutor? = null
        override fun inLevel(outId: String, inId: String) = 1f
        override fun highQuality() = false
        override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
            stateFlow.value = stateFlow.value?.let(transform)
        }
        override fun close() { scope.cancel(); executor.shutdownNow() }
    }

    private fun native(plan: TransitionPlanV1, spike: Boolean, peakDbtp: Double = -1.0,
        mixLufs: Double = -14.0): AcousticProbe {
        val packed = (-500L until plan.overlapDurationMs + 500 step 100).flatMap { time ->
            val flag = when { time < 0 -> -1.0; time >= plan.overlapDurationMs -> 1.0; else -> 0.0 }
            doubleArrayOf(time.toDouble(), 100.0, .2, .2, .01, .01, .1, .1, .1, .3, .3,
                0.0, .1, if (flag == 0.0 && spike) -10.0 else if (flag == 0.0) mixLufs else -14.0, peakDbtp, flag).toList()
        }.toDoubleArray()
        return AcousticProbe(1_000, AcousticProbeWindow.decodeNative(packed), AcousticProbeSource.NATIVE_PCM)
    }

    @Test fun floorRequestConcretizesAtFrozenExitAndCueInsteadOfSelectingTheUpgradeAgain() {
        val previous = pair()
        val original = requireNotNull(previous.transitionPlanV1)
        val input = PlanInput(PrepTrack("a", 180.0), PrepTrack("b", 180.0),
            requireNotNull(previous.outAnalysis), requireNotNull(previous.inAnalysis), null, null, null, null,
            RuntimeLevel.CLUB, 48_000, 0.0, false, false, preferNoStemVariant = true,
            machineGeneration = 5, floorFrom = original)
        val selected = requireNotNull(DefaultTransitionPlanSelector().select(input))
        assertNotNull(selected.plan)
        val floor = requireNotNull(selected.transitionPlanV1)
        assertTrue(floor.isFloor)
        assertEquals(5L, floor.generation)
        assertEquals(original.frozenExitMs, floor.frozenExitMs)
        assertEquals(original.frozenEntryMs, floor.frozenEntryMs)
        assertNotEquals(original.planId, floor.planId)
        assertEquals("floor-native", selected.pathHint)
    }

    @Test fun coldUpgradeWaitsOnlyForDecksNeededByTheRankedPlacement() {
        val dry = requireNotNull(pair().transitionPlanV1).copy(requiredStems = emptySet(), isFloor = false)
        fun windows(vararg decks: DeckTarget): Pair<Pair<Double, Double>?, Pair<Double, Double>?> {
            val hint = CandidateScoreSummary("candidate", "Mix", 1.0, exitMs = 140_000, entryMs = 8_000,
                overlapMs = 16_000, needsStems = true, stemsReady = false, requiredStemDecks = decks.toSet())
            val plan = dry.copy(candidateEvidence = CandidateEvidence(assumed = listOf(hint)))
            return requireNotNull(EngineStemTarget.from(plan, dryVariant = false)).estimatedWindows(180.0, 180.0)
        }
        val both = windows(DeckTarget.OUT, DeckTarget.IN)
        assertNotNull(both.first)
        assertNotNull(both.second)
        assertEquals(both.first to null, windows(DeckTarget.OUT))
        assertEquals(null to both.second, windows(DeckTarget.IN))
        assertEquals(both, windows()) // Legacy evidence lacked a deck list.
    }

    @Test fun lateStemVariantKeepsTheArmedIdentityAndRequiresEveryAttachment() {
        val vocals = DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)
        val drums = DeckStemRequirement(DeckTarget.IN, StemKind.DRUMS)
        val dry = requireNotNull(pair().transitionPlanV1).copy(requiredStems = setOf(vocals, drums),
            attachedStems = emptySet(), candidateEvidence = null)
        val target = requireNotNull(EngineStemTarget.from(dry, dryVariant = true))
        assertTrue(target.samePlan)
        assertEquals(dry.frozenExitMs - MixMachineConfig.DEFAULT.commitLeadMs(dry.barDurationMs), target.deadlineMs())
        assertFalse(target.accepts(dry))
        assertFalse(target.accepts(dry.copy(attachedStems = setOf(vocals))))
        val wet = dry.copy(attachedStems = dry.requiredStems)
        assertTrue(target.accepts(wet))
        assertNull(EngineStemTarget.from(wet, dryVariant = false))
        assertFalse(target.accepts(wet.copy(planId = "other")))
        assertFalse(target.accepts(wet.copy(generation = dry.generation + 1)))
        assertFalse(target.accepts(wet.copy(frozenEntryMs = dry.frozenEntryMs + 1)))
        assertFalse(target.accepts(wet.copy(frozenExitMs = dry.frozenExitMs + 1)))
    }

    @Test fun stemTargetRefusalNamesTheFirstFailedAcceptanceCondition() {
        val vocals = DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)
        val drums = DeckStemRequirement(DeckTarget.IN, StemKind.DRUMS)
        val dry = requireNotNull(pair().transitionPlanV1).copy(requiredStems = setOf(vocals, drums),
            attachedStems = emptySet(), candidateEvidence = null)
        val target = requireNotNull(EngineStemTarget.from(dry, dryVariant = true))
        val wet = dry.copy(attachedStems = dry.requiredStems)
        assertNull(target.refusalReason(wet))
        assertTrue(target.accepts(wet))
        fun refused(plan: TransitionPlanV1, reason: String) {
            assertEquals(reason, target.refusalReason(plan))
            assertFalse(target.accepts(plan))
        }
        refused(wet.copy(generation = dry.generation + 1), "generation")
        refused(wet.copy(outTrackId = "other"), "pair")
        refused(wet.copy(inTrackId = "other"), "pair")
        refused(wet.copy(recipeId = "other"), "recipe")
        refused(wet.copy(frozenExitMs = dry.frozenExitMs + 1), "exit")
        refused(wet.copy(frozenEntryMs = dry.frozenEntryMs + 1), "entry")
        refused(wet.copy(overlapDurationMs = dry.overlapDurationMs + 1), "overlap")
        refused(wet.copy(requiredStems = emptySet(), attachedStems = emptySet()), "no_required_stems")
        refused(dry, "not_attached")
        refused(wet.copy(attachedStems = null), "not_attached")
        refused(wet.copy(planId = "other"), "plan_id")
        refused(wet.copy(requiredStems = setOf(vocals)), "required_stems")
        refused(wet.copy(swapDownbeatMs = dry.swapDownbeatMs + 1), "swap_downbeat")
        refused(wet.copy(tempoKnots = dry.tempoKnots + TempoKnot(1L, 2L)), "tempo_knots")
    }

    @Test fun coldStemTargetRefusalIgnoresSamePlanIdentityFields() {
        val vocals = DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)
        val dry = requireNotNull(pair().transitionPlanV1).copy(requiredStems = emptySet(), isFloor = false)
        val hint = CandidateScoreSummary("candidate", "Mix", 1.0, exitMs = 140_000, entryMs = 8_000,
            overlapMs = 16_000, needsStems = true, stemsReady = false,
            requiredStemDecks = setOf(DeckTarget.OUT))
        val target = requireNotNull(EngineStemTarget.from(
            dry.copy(candidateEvidence = CandidateEvidence(assumed = listOf(hint))), dryVariant = false))
        assertFalse(target.samePlan)
        val accepted = dry.copy(recipeId = hint.recipeId, frozenExitMs = hint.exitMs,
            frozenEntryMs = hint.entryMs, overlapDurationMs = hint.overlapMs,
            requiredStems = setOf(vocals), attachedStems = setOf(vocals),
            planId = "different-plan", tempoKnots = dry.tempoKnots + TempoKnot(1L, 2L))
        assertNull(target.refusalReason(accepted))
        assertTrue(target.accepts(accepted))
        assertEquals("recipe", target.refusalReason(accepted.copy(recipeId = "other")))
        assertEquals("exit", target.refusalReason(accepted.copy(frozenExitMs = hint.exitMs + 1)))
        assertEquals("not_attached", target.refusalReason(accepted.copy(attachedStems = emptySet())))
    }

    @Test fun seekReusesOnlyTheSameFuturePlacementAndBuildsFreshExecutionState() {
        // The set keeps positions, so its samples must come back from the tape bit for bit.
        fun tape(id: String) = java.io.File.createTempFile("seek-$id", ".pcm").let { file ->
            file.deleteOnExit()
            val samples = java.nio.ByteBuffer.allocate(4096 + 8 * 4_000).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            samples.position(4096)
            repeat(8_000) { samples.putFloat((it * 7919 % 1000 + id[0].code) / 1200f) }
            file.writeBytes(samples.array())
            Tape(id, file.path, "$id-v1", 180L * 48000)
        }
        fun pcm(t: Tape) = requireNotNull(t.region(1_234 / 48000.0 to 3_777 / 48000.0))
        val a = tape("a")
        val b = tape("b")
        val original = pair().copy(outRegion = pcm(a), inRegion = pcm(b), outPcmVersion = a.asset, inPcmVersion = b.asset)
        val plan = requireNotNull(original.transitionPlanV1)
        val request = PrepRequest(PrepTrack("a", 180.0), PrepTrack("b", 180.0), RuntimeLevel.CLUB,
            positionSec = 0.0, machineGeneration = 4, occurrenceToken = "visit")
        val assets = requireNotNull(EngineSeekAssets.capture(request, a, b, original))
        fun rebuild(now: Long = plan.frozenExitMs - 12_000, next: Tape = b, visit: String = "visit",
            evidence: TrackAnalysis = analysis("b")) = assets.rebuild(
            request.copy(machineGeneration = 6, positionSec = now / 1000.0, occurrenceToken = visit),
            a, next, now, analysis("a"), evidence, null, null, null, null, 0, false)
        val fresh = requireNotNull(rebuild())
        val rebound = requireNotNull(fresh.transitionPlanV1)
        for ((kept, read) in listOf(original.outRegion to fresh.outRegion, original.inRegion to fresh.inRegion)) {
            assertEquals(2_543, kept!!.left.size)
            assertArrayEquals(kept.left, read!!.left, 0f)
            assertArrayEquals(kept.right, read.right, 0f)
            assertEquals(kept.start, read.start, 0.0)
            assertEquals(kept.assetVersion, read.assetVersion)
        }
        assertNotSame(original.plan, fresh.plan)
        assertEquals(6L, rebound.generation)
        assertNotEquals(plan.planId, rebound.planId)
        assertEquals(plan.frozenExitMs, rebound.frozenExitMs)
        assertEquals(plan.frozenEntryMs, rebound.frozenEntryMs)
        assertEquals(plan.overlapDurationMs, rebound.overlapDurationMs)
        assertNull(rebound.acousticVerification)
        assertNull(fresh.canonicalScript)
        // The armed placement can still fit inside the legacy four-bar preparation deadline.
        val minLead = MixMachineConfig.DEFAULT.minCommitLeadMs
        assertNotNull(rebuild(now = plan.frozenExitMs - minLead))
        assertNull(rebuild(now = plan.frozenExitMs - minLead + 1))
        assertNull(rebuild(now = plan.frozenExitMs))
        assertNull(rebuild(now = plan.frozenExitMs - 1))
        assertNull(rebuild(next = b.copy(asset = "b-v2")))
        assertNull(rebuild(visit = "repeat"))
        java.io.File(b.path).let { file ->
            val kept = file.readBytes()
            file.writeBytes(kept.copyOf(4096))
            assertNull("a tape that lost its window means a new search", rebuild())
            file.writeBytes(kept)
        }
        assertNull(rebuild(evidence = analysis("b").copy(recommendedCueInMs = plan.frozenEntryMs + 1)))
    }

    @Test fun laneZeroCalibratesOnceBeforeEitherTierBecomesReady() {
        for (tier in RendererTier.entries) {
            val pair = pair()
            var state: MixState = MixState.Preparing(PairKey("a", "b"), 4, djLevel = DjLevel.CLUB,
                plan = pair.transitionPlanV1, regionsReady = true, stemsRequired = 0, stemsReady = true)
            val samples = mutableListOf<Boolean>()
            Host(pair).use { host ->
                val manager = PreparedSessionManager(host, AcousticProbeProvider { _, candidate ->
                    assertTrue("native repair must precede promotion", state is MixState.Preparing)
                    assertTrue("reserved Lane 0 permit", DjmixHeavyJobLock.renderPermit.isHeldByCurrentThread)
                    samples += requireNotNull(candidate.choreography).energyGain.isNotEmpty()
                    native(candidate, true)
                })
                val verified = requireNotNull(manager.verifyNativePair(pair, useNoStemVariant = tier == RendererTier.SAFE_TIER0))
                val plan = requireNotNull(verified.transitionPlanV1)
                assertEquals(listOf(false), samples)
                assertEquals(1, plan.acousticVerification!!.repairPasses)
                assertEquals(AcousticProbeSource.NATIVE_PCM, plan.acousticVerification!!.source)
                state = MixMachine.reduce(state, MixEvent.RendererPrepared(plan.planId, 4,
                    usedNoStemVariant = tier == RendererTier.SAFE_TIER0, tier = tier, verifiedPlan = plan)).first
                assertTrue(state is MixState.Ready)
                assertEquals(tier, (state as MixState.Ready).rendererTier)
                assertEquals(plan.acousticVerification, state.plan!!.acousticVerification)
            }
        }
    }

    @Test fun nativeClippingRefusesReadinessRatherThanAttachingSimulation() {
        val pair = pair()
        var probes = 0
        val reasons = mutableListOf<String>()
        Host(pair).use { host ->
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, p -> probes++; native(p, false, -.5) })
            assertNull(manager.verifyNativePair(pair, true) { reasons += it })
            assertEquals(1, probes)
            assertTrue(reasons.single().startsWith("native_acoustic_verification:native_peak_clipping:"))
            assertNull(host.stateFlow.value!!.preparedSession)
        }
    }

    @Test fun measuredRefusalReturnsToReducerForFloorWithoutChangingExitOrCueInPlace() {
        val pair = pair()
        val original = requireNotNull(pair.transitionPlanV1)
        val alternative = original.copy(planId = "alternative", frozenEntryMs = original.frozenEntryMs + 2_000L)
        val observed = mutableListOf<Long>()
        val reasons = mutableListOf<String>()
        Host(pair).use { host ->
            host.candidates = listOf(original, alternative)
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, candidate ->
                observed += candidate.frozenEntryMs
                native(candidate, spike = false, peakDbtp = if (candidate.frozenEntryMs == original.frozenEntryMs) -.5 else -1.2)
            })
            val rejected = mutableListOf<TransitionPlanV1>()
            assertNull(manager.verifyNativePair(pair, true, onRefusal = { reasons += it }, onRejectedPlan = { rejected += it }))
            assertEquals(listOf(original.frozenEntryMs), observed)
            assertEquals(original.planId, rejected.single().planId)
            assertTrue(reasons.single().startsWith("native_acoustic_verification:"))
            assertSame(pair, host.stateFlow.value)
        }
    }

    @Test fun optionalVerificationFailureLeavesTheInstalledSessionAndCachedAnalysisAlone() {
        val pair = pair()
        val plan = requireNotNull(pair.transitionPlanV1)
        val ready = testPreparedLoopSession(requireNotNull(pair.plan), pair.outId, pair.inId,
            pair.sampleRate, pair.generation, plan.planId)
        val installed = pair.copy(preparedSession = ready, safeSession = ready, preparedSessionNoStem = true)
        try {
            Host(installed).use { host ->
                val manager = PreparedSessionManager(host, AcousticProbeProvider { _, candidate -> native(candidate, false, -.5) })
                assertNull(manager.verifyNativePair(installed, false))
                assertSame(installed, host.stateFlow.value)
                assertSame(ready, host.stateFlow.value?.preparedSession)
                assertSame(installed.outAnalysis, host.stateFlow.value?.outAnalysis)
            }
        } finally { ready.close() }
    }

    @Test fun measuredRefusalDoesNotRetryTheSameCandidateOrOutliveItsComputeBudget() {
        val pair = pair()
        val plan = requireNotNull(pair.transitionPlanV1)
        var probes = 0
        Host(pair).use { host ->
            host.candidates = listOf(plan, plan.copy(planId = "duplicate"),
                plan.copy(planId = "later", frozenEntryMs = plan.frozenEntryMs + 2_000L))
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, candidate ->
                probes++
                host.clock += 10_000L
                native(candidate, false, -.5)
            })
            assertNull(manager.verifyNativePair(pair, true))
            assertEquals(1, probes)
        }
    }

    @Test fun aSimulatedProbeIsAdvisoryNotAGate() {
        val pair = pair()
        Host(pair).use { host ->
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, p ->
                native(p, false).copy(source = AcousticProbeSource.ENVELOPE_SIMULATION)
            })
            assertNotNull(manager.verifyNativePair(pair, true))
        }
    }

    @Test fun initialProductionPlanningCanRankButDoesNotClaimNativePcmEvidence() {
        val report = requireNotNull(pair().transitionPlanV1!!.acousticVerification)
        assertEquals(AcousticProbeSource.ENVELOPE_SIMULATION, report.source)
        assertEquals(0, report.repairPasses)
    }

    @Test fun installedNativeArtifactsSurviveNoStemConsumptionAndRunningRetention() {
        val pair = pair()
        val plan = requireNotNull(pair.transitionPlanV1)
        val deck = DeckRenderSetupV1(0.0, 4_800_000, 0, 0, null,
            listOf(0.0, 48_000.0), listOf(0.0, 48_000.0), false, 1.0, .4, 1f, null)
        val geometry = RenderGeometryV1(deck, deck, 1.0, 1.0, 0.0, 0.0, true)
        val script = TransitionScriptV1(planId = plan.planId, generation = plan.generation,
            outRegion = AudioRegionRef(DeckTarget.OUT, pair.outId, 0, 100_000),
            inRegion = AudioRegionRef(DeckTarget.IN, pair.inId, 0, 100_000), renderGeometry = geometry,
            envelopes = listOf(EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GAIN, listOf(0.0, 1.0), listOf(1f, 0f))))
        val session = testPreparedLoopSession(requireNotNull(pair.plan), pair.outId, pair.inId, pair.sampleRate,
            pair.generation, plan.planId, canonicalScript = script)
        session.acousticVerifiedPlan = plan.copy(acousticVerification = AcousticMixVerifier.verify(
            PlannerRequest(4, pair.frozenOutAnalysisV3!!, pair.frozenInAnalysisV3!!,
                djLevel = plan.djLevel, positionMs = 0), plan,
            AcousticProbeProvider { _, p -> native(p, false) }))
        try {
            // The caller can choose a no-stem session even when attachment did not force a fallback.
            val installed = pair.withPreparedSession(session, useNoStemVariant = true)
            assertEquals(script, installed.canonicalNoStemScript)
            val consumed = installed.copy(preparedSession = null, safeSession = null, state = PrepState.RUNNING)
            val retained = requireNotNull(retainedContextFor(consumed,
                com.music.bitchord.playback.djmix.diagnostics.FlagsSnapshot.defaults(),
                com.music.bitchord.djmix.core.learning.TasteSnapshot()))
            assertEquals(AcousticProbeSource.NATIVE_PCM, retained.transitionPlanV1.acousticVerification!!.source)
            assertEquals(script, retained.transitionScript)
            assertEquals(geometry, retained.renderGeometry)
        } finally { session.close() }
    }

    @Test fun fourBarVariantRebuildsConcreteClockAndRunsFreshNativeVerification() {
        val original = pair().let { p ->
            p.copy(mixEnergy = 82, transitionPlanV1 = p.transitionPlanV1!!.copy(mixEnergy = 82))
        }
        val compressed = com.music.bitchord.playback.smart.compressedFourBarPlan(original.transitionPlanV1!!)
        var probes = 0
        Host(original).use { host ->
            val manager = PreparedSessionManager(host, AcousticProbeProvider { req, p ->
                probes++
                assertEquals(82, req.mixEnergy)
                assertTrue(p.overlapDurationMs <= 4 * p.barDurationMs)
                native(p, false)
            })
            val materialized = requireNotNull(manager.materializeCandidate(
                original.copy(transitionPlanV1 = compressed), compressed, noStem = true, recompile = true))
            val verified = requireNotNull(manager.verifyNativePair(materialized, true))
            assertEquals(82, verified.transitionPlanV1!!.mixEnergy)
            assertTrue(probes > 0)
            assertEquals(compressed.overlapDurationMs / 1000.0,
                com.music.bitchord.playback.smart.LoopMix.Clock(verified.plan!!).releaseAt, .001)
            assertEquals(AcousticProbeSource.NATIVE_PCM, verified.transitionPlanV1!!.acousticVerification!!.source)
        }
    }

    @Test fun probeDecimationPreservesRegionAndStemAlignmentWithoutMutatingPlaybackPcm() {
        val pcm = FloatArray(48_000) { .25f }
        val stems = StemSet(48_000, pcm.size, 110.0, mapOf(RuntimeStem.VOCALS to pcm),
            mapOf(RuntimeStem.VOCALS to pcm), 2, 1f)
        val original = pair().copy(sampleRate = 48_000, outRegion = LoopRegion(pcm, pcm, 110.0),
            inRegion = LoopRegion(pcm, pcm, 0.0), outStems = stems)
        Host(original).use { host ->
            val probe = PreparedSessionManager(host).downsampleForProbe(original)
            assertEquals(22_050, probe.sampleRate)
            assertEquals(22_050, probe.outRegion!!.left.size)
            assertEquals(110.0, probe.outRegion!!.start, 0.0)
            assertEquals(22_050, probe.outStems!!.frames)
            assertEquals(22_050, probe.outStems!!.sampleRate)
            assertEquals(110.0, probe.outStems!!.regionStartSec, 0.0)
            assertTrue(probe.outRegion!!.left.all { it == .25f })
            assertArrayEquals(probe.outRegion!!.left, probe.outStems!!.left.getValue(RuntimeStem.VOCALS), 0f)
            assertSame(pcm, original.outRegion!!.left)
            assertEquals(48_000, original.outRegion!!.left.size)
            assertNull(probe.canonicalScript)
            assertNull(probe.renderGeometry)
        }
    }

    @Test fun productionVerifierAdmitsMeasuredEnergyDiscontinuitiesWithTheirReport() {
        for ((defect, mixLufs) in listOf(
            AcousticHardDefect.ENERGY_HOLE to -23.0,
            AcousticHardDefect.ENERGY_JUMP to -6.0,
        )) {
            val pair = pair()
            Host(pair).use { host ->
                // Without source-aligned context 2/3 controls, broad energy stays advisory and passes READY -> RUNNING.
                val unalignedManager = PreparedSessionManager(host, AcousticProbeProvider { _, p ->
                    native(p, spike = false, mixLufs = mixLufs)
                })
                val verified = requireNotNull(unalignedManager.verifyNativePair(pair, useNoStemVariant = true))
                val plan = requireNotNull(verified.transitionPlanV1)
                assertEquals(AcousticVerdict.PASSED, plan.acousticVerification?.verdict)
                assertTrue(plan.acousticVerification!!.hardDefects.isEmpty())

                for (tier in listOf<RendererTier?>(null) + RendererTier.entries) {
                    val usedNoStem = tier != RendererTier.HERO_TIER1
                    val state: MixState = MixState.Preparing(PairKey("a", "b"), 4, djLevel = DjLevel.CLUB,
                        plan = plan, regionsReady = true, stemsReady = true, stemsRequired = 0, stemsCompleted = 0,
                        rendererPrepared = false, usingNoStemVariant = usedNoStem, preferNoStemVariant = true,
                        lastPositionMs = 0L, isPlaying = true, rendererSinceMs = 1_000L, prepSinceMs = 1_000L,
                        buildStartMs = 1_000L)
                    val (ready, readyEffects) = MixMachine.reduce(state, MixEvent.RendererPrepared(
                        plan.planId, 4, usedNoStemVariant = usedNoStem, tier = tier, verifiedPlan = plan))
                    assertTrue("$defect $tier must reach READY, was ${ready.stateKind}", ready is MixState.Ready)
                    assertTrue(readyEffects.none { it is MixEffect.CancelPrepare })

                    val (afterTenSeconds, tenSecondEffects) = MixMachine.reduce(
                        ready, MixEvent.Tick(positionMs = 10_000L, isPlaying = true, elapsedMs = 10_000L))
                    assertTrue("$defect $tier expired at 10s", afterTenSeconds is MixState.Ready)
                    assertTrue(tenSecondEffects.none { it is MixEffect.CancelPrepare })

                    val commitAtMs = plan.frozenExitMs - MixMachineConfig.DEFAULT.commitLeadMs(plan.barDurationMs)
                    val (armed, armedEffects) = MixMachine.reduce(
                        afterTenSeconds, MixEvent.Tick(positionMs = commitAtMs, isPlaying = true, elapsedMs = 20_000L))
                    assertTrue("$defect $tier must reach ARMED, was ${armed.stateKind}", armed is MixState.Armed)
                    assertEquals(1, armedEffects.count { it is MixEffect.Arm })
                    assertTrue(armedEffects.none { it is MixEffect.Start })

                    val (running, fireEffects) = MixMachine.reduce(
                        armed, MixEvent.Tick(positionMs = plan.frozenExitMs, isPlaying = true, elapsedMs = 30_000L))
                    assertTrue("$defect $tier must reach RUNNING, was ${running.stateKind}", running is MixState.Running)
                    assertEquals(1, fireEffects.count { it is MixEffect.Start })
                    assertTrue(fireEffects.none { it is MixEffect.Arm })
                }

                // Source-aligned 2/3 controls are raw, unfiltered sources: a planned filter carve reads
                // as a hole. The measured defect stays in the report for repair and ranking; it never
                // refuses the session (vc149 phone: this veto refused plans and floors into Classic).
                val refusals = mutableListOf<String>()
                val alignedManager = PreparedSessionManager(host, AcousticProbeProvider { _, p ->
                    val base = native(p, spike = false, mixLufs = mixLufs)
                    val controls = base.windows.filter { it.contextFlag == 0.0 }.flatMap { w ->
                        listOf(
                            w.copy(summedLufs = -14.0, contextFlag = 2.0),
                            w.copy(summedLufs = -14.0, contextFlag = 3.0),
                        )
                    }
                    base.copy(windows = base.windows + controls)
                })
                val aligned = requireNotNull(alignedManager.verifyNativePair(pair, useNoStemVariant = true) { refusals += it })
                assertTrue("$defect must stay reported", defect in aligned.transitionPlanV1!!.acousticVerification!!.hardDefects)
                assertTrue("$defect must not refuse, got $refusals", refusals.isEmpty())
            }
        }
    }

    @Test fun nativeProbeWithoutWindowsDoesNotVetoTheSession() {
        val pair = pair()
        val reasons = mutableListOf<String>()
        Host(pair).use { host ->
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, p ->
                native(p, spike = false).copy(windows = emptyList())
            })
            assertNotNull(
                "a probe with no measurable windows is advisory, not unsafe",
                manager.verifyNativePair(pair, useNoStemVariant = true) { reasons += it },
            )
            assertTrue("unexpected refusal: $reasons", reasons.isEmpty())
        }
    }
}
