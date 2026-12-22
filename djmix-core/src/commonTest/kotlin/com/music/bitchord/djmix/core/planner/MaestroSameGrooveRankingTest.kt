package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MaestroSameGrooveRankingTest {
    @Test
    fun sustainedRelayWinsWhenBothMovesPreserveTheSameBassHeavyArrival() {
        val request = request()
        val ranked = MaestroJointRanker.scored(request, listOf(riser, relay))
        assertEquals(listOf(relay, riser), ranked.map { it.first })
        // The moves remain admitted and their real A-side alignment is unchanged.
        val alone = MaestroJointRanker.scored(request, listOf(riser)).single().second
        val contested = ranked.last().second
        assertEquals(alone.parts["phrase"], contested.parts["phrase"])
        assertEquals(alone.parts["song"], contested.parts["song"])
        assertTrue(contested.total < alone.total)
        val lowerEnergy = request.copy(mixEnergy = 20)
        val lowerRiser = MaestroJointRanker.scored(lowerEnergy, listOf(riser, relay)).single { it.first == riser }.second
        assertEquals(MaestroJointRanker.scored(lowerEnergy, listOf(riser)).single().second.parts["tilt"], lowerRiser.parts["tilt"])
    }

    // A planner-refined exchange centre (edge moved to the stamped bassExchangeSec) is
    // still the same-groove relay; a bare early edge with no stamp is not. This preserves
    // baseline relay credit under centre stamping; it adds no ranking lever.
    @Test
    fun refinedExchangeCentreKeepsRelayCredit() {
        val request = request()
        fun grooveOf(blend: TransitionPlanV1): Double =
            MaestroJointRanker.scored(request, listOf(riser, blend))
                .single { it.first == blend }.second.parts["grooveContinuity"] ?: Double.NaN
        val baseCredit = grooveOf(relay)
        assertTrue(baseCredit > 0.0, "baseline relay credit=$baseCredit")
        val earlyEdge = relay.copy(choreography = requireNotNull(relay.choreography).copy(
            bassEdges = listOf(LinkedBassEdge(10_000, DeckTarget.IN))))
        assertEquals(0.0, grooveOf(earlyEdge))
        val refined = earlyEdge.copy(
            recipeParams = relay.recipeParams + ("bassExchangeSec" to 10.0))
        assertEquals(baseCredit, grooveOf(refined))
    }

    @Test
    fun bassEmergenceFromASparseLeadInStillEarnsTheRiser() {
        val request = request { if (it < LANDING) -41f else -11f }
        assertNeutral(request)
        assertEquals(riser, MaestroJointRanker.rank(request, listOf(relay, riser), 1).single().withoutAudit())
    }

    @Test
    fun aSustainedLayeredOutgoingAttackIsDistinctEvenWithSteadyBassOnB() {
        val steady = request()
        val request = steady.copy(outTrack = steady.outTrack.copy(perBeatSubBassRmsDb =
            steady.outTrack.beatsMs.map { if (it in 74_000L until 76_000L) -44f else -12f }))
        val doubleDrop = riser.copy(recipeId = DjTechnique.DOUBLE_DROP.trueDjRecipeId, overlapDurationMs = 16_000,
            choreography = requireNotNull(riser.choreography).copy(technique = DjTechnique.DOUBLE_DROP,
                tempoGlide = SharedTempoGlide(120.0, 1.0, 1.0, 0.0, 0.0)),
            acousticVerification = blendReport.copy(qualityScore = .90))
        // The short Riser and the layered take resolve the same A attack, but
        // only the latter lets both tracks ride through the new bass phrase.
        assertEquals(relay, MaestroJointRanker.rank(request, listOf(riser, relay), 1).single().withoutAudit())
        val candidates = listOf(riser, relay, doubleDrop)
        val ranked = MaestroJointRanker.scored(request, candidates)
        assertEquals(doubleDrop, ranked.first().first)
        for ((plan, score) in ranked) {
            assertEquals(MaestroJointRanker.scored(request, listOf(plan)).single().second, score)
        }
    }

    @Test
    fun unmeasuredOrInconclusiveBassDoesNotChangeEitherScore() {
        val request = request()
        for (values in listOf(emptyList(), request.inTrack.perBeatSubBassRmsDb.dropLast(1),
            request.inTrack.beatsMs.map { if (it == riser.frozenEntryMs) Float.NaN else -11f },
            request.inTrack.beatsMs.map { if (it < LANDING) -16f else -11f })) {
            assertNeutral(request.copy(inTrack = request.inTrack.copy(perBeatSubBassRmsDb = values)))
        }
    }

    @Test
    fun aDifferentLandmarkDoesNotContestTheRiser() {
        val request = request().let { it.copy(inTrack = it.inTrack.copy(structure = SongStructureV3(
            drops = listOf(DropEventV3(LANDING), DropEventV3(LANDING + 2_000))))) }
        val other = relay.copy(frozenEntryMs = relay.frozenEntryMs + 2_000,
            recipeParams = relay.recipeParams + (MusicalEventAlignment.IN_SOURCE_MS to (LANDING + 2_000).toDouble()))
        assertNeutral(request, other)
    }

    @Test
    fun anAlignedStrikeAloneDoesNotEstablishLocalOneToOnePhase() {
        val request = request()
        val drifting = request.inTrack.beatsMs.map { if (it in (LANDING - 2_000) until LANDING) it + 90 else it }
        assertNeutral(request.copy(inTrack = request.inTrack.copy(beatsMs = drifting)))
    }

    @Test
    fun soloApproachAndUnsafeLayeringDoNotCountAsSustainedOverlap() {
        val request = request()
        // The long pre-roll cannot replace a full bar of layering after the relay.
        val short = relay.copy(overlapDurationMs = 12_500)
        assertNeutral(request, short)
        val badHarmony = relay.copy(acousticVerification = blendReport.copy(
            gates = blendReport.gates + (AcousticGate.G6_HARMONY to false)))
        assertNeutral(request, badHarmony)
        val vocalClash = request.copy(outTrack = request.outTrack.copy(vocalPresence50fps = List(6400) { .8f }),
            inTrack = request.inTrack.copy(vocalPresence50fps = List(6400) { .8f }))
        assertNeutral(vocalClash)
    }

    private fun TransitionPlanV1.withoutAudit() = copy(scoreParts = emptyMap(),
        personalization = com.music.bitchord.djmix.core.contracts.PersonalizationDecision())

    private fun assertNeutral(request: PlannerRequest, blend: TransitionPlanV1 = relay) {
        val both = MaestroJointRanker.scored(request, listOf(riser, blend)).toMap()
        assertEquals(setOf(riser, blend), both.keys)
        for (plan in listOf(riser, blend)) {
            assertEquals(MaestroJointRanker.scored(request, listOf(plan)).single().second, both[plan])
        }
    }

    private fun request(bassB: (Long) -> Float = { -11f }): PlannerRequest {
        val out = track("a", { -12f }, SongStructureV3(builds = listOf(TimeRangeMs(68_000, 76_000))))
        val incoming = track("b", bassB, SongStructureV3(drops = listOf(DropEventV3(LANDING))))
        return PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 0,
            mixEnergy = 85, preferNoStemVariant = true)
    }

    private fun track(id: String, bass: (Long) -> Float, structure: SongStructureV3): TrackAnalysisV3 {
        val beats = (0L until 128_000L step 500).toList()
        return TrackAnalysisV3(trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0, gridConfidence = .95f, beatsMs = beats, downbeatsMs = beats.filter { it % 2_000 == 0L },
            keyCamelot = "8A", keyConfidence = .9f, perBeatSubBassRmsDb = beats.map(bass),
            energyCurve = List(128) { .7f }, vocalPresence50fps = List(6400) { 0f }, structure = structure)
    }

    private val blendReport = AcousticVerificationReport(AcousticGate.entries.associateWith { it != AcousticGate.G5_KICK_LOCK },
        emptyMap(), AcousticProbeSource.ENVELOPE_SIMULATION, verdict = AcousticVerdict.PASSED,
        unavailableEvidence = setOf(AcousticGate.G2_DUAL_VOCAL), qualityScore = .84)

    private val riser = plan(DjTechnique.RISER_BUILD_DROP, 70_000, 6_000, 6_000, 8_000, 0,
        blendReport.copy(qualityScore = .76))
    private val relay = plan(DjTechnique.PHRASE_BLEND, 68_000, 8_000, 12_000, 22_000, 8_000, blendReport)

    private fun plan(move: DjTechnique, out: Long, incoming: Long, strike: Long, overlap: Long, hold: Long,
        report: AcousticVerificationReport): TransitionPlanV1 = TransitionPlanV1(
        planId = move.name, generation = 1, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.FESTIVAL,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = out, frozenEntryMs = incoming,
        swapDownbeatMs = out + strike, overlapDurationMs = overlap, barDurationMs = 2_000,
        recipeId = move.trueDjRecipeId, recipeName = move.name, mixEnergy = 85, acousticVerification = report,
        recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to hold / 1000.0,
            MusicalEventAlignment.IN_SOURCE_MS to LANDING.toDouble()),
        choreography = Vc108Choreography(move, approachSeconds = hold / 1000.0, beatMatched = true, bassSwap = true,
            bassEdges = listOf(LinkedBassEdge(strike, DeckTarget.IN))),
    )

    private companion object {
        const val LANDING = 12_000L
    }
}
