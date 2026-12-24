package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.machine.RendererTier
import kotlin.test.*

class ClubEngineTruthfulUxTest {
    private val native = AcousticVerificationReport(AcousticGate.entries.associateWith { true },
        mapOf("truePeakDbtp" to -1.0), AcousticProbeSource.NATIVE_PCM, verdict = AcousticVerdict.PASSED)

    @Test fun stampsRequireNativeMeasuredPassingEvidenceIncludingPeak() {
        assertEquals(emptyList(), passedAcousticStamps(null))
        for (source in listOf(AcousticProbeSource.ENVELOPE_SIMULATION, AcousticProbeSource.CUSTOM))
            assertEquals(emptyList(), passedAcousticStamps(native.copy(source = source)))
        assertEquals(listOf("Phrase Safe", "Single Bass", "Beat Locked", "Harmonic", "Loudness Balanced"), passedAcousticStamps(native))
        val badges = mapOf(AcousticGate.G1_PHRASE to "Phrase Safe", AcousticGate.G2_DUAL_VOCAL to "Phrase Safe",
            AcousticGate.G3_SUB_BASS to "Single Bass", AcousticGate.G4_ENERGY to "Loudness Balanced",
            AcousticGate.G5_KICK_LOCK to "Beat Locked", AcousticGate.G6_HARMONY to "Harmonic")
        for ((gate, badge) in badges) {
            assertFalse(badge in passedAcousticStamps(native.copy(unavailableEvidence = setOf(gate))))
            assertFalse(badge in passedAcousticStamps(native.copy(gates = native.gates + (gate to false))))
        }
        for (peak in listOf(-0.9, Double.NaN, Double.POSITIVE_INFINITY))
            assertFalse("Loudness Balanced" in passedAcousticStamps(native.copy(metrics = mapOf("truePeakDbtp" to peak))))
        assertFalse("Loudness Balanced" in passedAcousticStamps(native.copy(metrics = emptyMap())))
    }

    @Test fun allEightFlagshipsNameActualTier() {
        val names = mapOf(DjTechnique.DROP_SWAP to "Drop Swap", DjTechnique.DOUBLE_DROP to "Double Drop",
            DjTechnique.STEM_MASHUP_VOCAL_OVER to "Stem Mashup", DjTechnique.LOOP_ROLL_DROP_SLAM to "Loop-Roll Drop Slam",
            DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE to "Bass & Drum Trade",
            DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2 to "Loop-Extend Ride",
            DjTechnique.STAGGERED_STEM_SHUFFLE to "Staggered Stem Shuffle",
            DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE to "3:2 Riser Drop")
        for ((technique, name) in names) for (stems in listOf(0, 2, 4)) {
            val tier = if (technique in setOf(DjTechnique.LOOP_ROLL_DROP_SLAM,
                    DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)) "Native"
                else when (stems) { 0 -> "LR4 EQ"; 2 -> "Vocal-Stem"; else -> "4-Stem" }
            val described = describeCommitted(facts(technique).copy(stemCount = stems,
                rendererTier = if (stems == 0) RendererTier.SAFE_TIER0 else RendererTier.HERO_TIER1))
            val actualName = when {
                stems == 0 && technique == DjTechnique.STEM_MASHUP_VOCAL_OVER -> "Phrase Ride"
                stems == 0 && technique == DjTechnique.STAGGERED_STEM_SHUFFLE -> "Staggered LR4 Shuffle"
                else -> name
            }
            assertEquals("$actualName · $tier", described.honestMoveName)
            assertEquals(tier, described.engineTierLabel)
        }
        assertEquals("Velvet Blend · Organic", describeCommitted(facts(DjTechnique.VELVET_BLEND)).honestMoveName)
        assertEquals("Clean Handover", describeCommitted(facts(DjTechnique.CLEAN_PHRASE_HANDOVER).copy(overlapMs = 350)).honestMoveName)
        assertNotEquals("Clean Handover", describeCommitted(facts(DjTechnique.CLEAN_PHRASE_HANDOVER).copy(overlapMs = 351)).honestMoveName)
        assertNotEquals("Clean Handover", describeCommitted(facts(DjTechnique.DROP_SWAP).copy(djLevel = DjLevel.FESTIVAL, overlapMs = 300)).honestMoveName)
    }

    @Test fun musicalCountdownIsLiveAndClean() {
        val ready = facts(DjTechnique.DROP_SWAP).copy(secondsLeft = 18, barsRemaining = 8,
            audibleOverlapSec = 16.0, audibleOverlapBars = 8.0,
            outgoingBpm = 124, incomingBpm = 126, rawDiagnostics = "renderMs=5 kickLagMs=2 lufsDelta=-1 cpuUs=3 tier=0 NATIVE_PCM")
        assertEquals("Mix in 0:18 · 8 bars · Drop Swap", describeCommitted(ready).headline)
        assertEquals("Approaching · 124→126 BPM", describeCommitted(ready.copy(phase = CommittedPhase.ARMED, secondsLeft = 8)).headline)
        assertEquals("Approaching · 124 BPM", describeCommitted(ready.copy(secondsLeft = 7, incomingBpm = 124)).headline)
        assertEquals("Mixing · Drop Swap", describeCommitted(ready.copy(phase = CommittedPhase.RUNNING)).headline)
        assertEquals("Handover", describeCommitted(ready.copy(phase = CommittedPhase.HANDING_OVER)).headline)
        val (copy, diagnostics) = splitUserFacingCopy("Mixing · Drop Swap | ${ready.rawDiagnostics}")
        assertEquals("Mixing · Drop Swap", copy)
        for (token in listOf("renderMs", "kickLagMs", "lufsDelta", "cpuUs", "tier", "NATIVE_PCM")) {
            assertFalse(token in copy)
            assertTrue(token in diagnostics)
        }
    }

    @Test fun portfolioDeduplicatesTechniquesRatherThanRecipesAndCyclesThreeWays() {
        val candidates = listOf(PortfolioCandidateRef("a", "F1", "DROP_SWAP"),
            PortfolioCandidateRef("duplicate", "OTHER", "DROP_SWAP"),
            PortfolioCandidateRef("b", "F3", "STAGGERED_STEM_SHUFFLE"),
            PortfolioCandidateRef("c", "F11", "LOOP_ROLL_DROP_SLAM"))
        val moves = listOf("a", "b", "c", "a")
        for ((from, to) in moves.zipWithNext()) {
            val current = candidates.first { it.planId == from }
            assertEquals(to, assertIs<TryAnotherMoveDecision.Cycled>(decideTryAnotherMove(candidates,
                from, current.recipeId, current.technique, 30_000, false)).planId)
        }
        assertEquals(portfolioKey("F1", "DROP_SWAP"), portfolioKey("OTHER", "DROP_SWAP"))
    }

    @Test fun compressedMixNowHasFourBarsAndCannotReuseOldAcousticEvidence() {
        val original = TransitionPlanV1(planId = "long", generation = 5, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.BRIDGE, frozenExitMs = 120_000,
            frozenEntryMs = 0, swapDownbeatMs = 136_000, overlapDurationMs = 32_000, barDurationMs = 2_000,
            recipeId = "F1", recipeName = "Drop Swap", acousticVerification = native,
            choreography = Vc108Choreography(DjTechnique.DROP_SWAP, bassSwap = true))
        val compressed = compressedFourBarPlan(original)
        assertEquals(8_000L, compressed.overlapDurationMs)
        assertEquals(124_000L, compressed.swapDownbeatMs)
        assertEquals(original.frozenExitMs, compressed.frozenExitMs)
        assertEquals(original.choreography!!.technique, compressed.choreography!!.technique)
        assertNull(compressed.acousticVerification)
        assertNotEquals(original.planId, compressed.planId)
        assertSame(compressed, compressedFourBarPlan(compressed))
        assertSame(native, original.acousticVerification)
    }

    private fun facts(technique: DjTechnique) = CommittedExecutionFacts(CommittedPhase.READY,
        technique = technique, overlapMs = 16_000, overlapBars = 8)
}
