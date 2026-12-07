package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReachabilityPhase1Test {
    // VOCAL_RELAY, TENSION_SWAP, APPROACH_TEMPO_RAMP, POLYRHYTHMIC_ECHO_LOCK,
    // HALF_DOUBLE_TIME_LOCK and SPLIT_TIMELINE_LOOP_CARRY remain deferred.
    @Test fun backedCandidatesRetainTheirActualRecipes() {
        val request = request()
        val plans = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        for (technique in listOf(DjTechnique.SPLIT_MID_SWEEP, DjTechnique.GROOVE_TRADE,
                DjTechnique.BASS_TRADE, DjTechnique.HARMONIC_RISER)) {
            val plan = assertNotNull(plans.firstOrNull { it.choreography?.technique == technique }, "$technique")
            assertNotNull(RecipeRegistry.builtIn(plan.recipeId))
            if (technique == DjTechnique.BASS_TRADE) {
                assertEquals("S2", plan.recipeId)
                assertTrue(plan.requiredStems.isEmpty())
                assertEquals(1, assertNotNull(plan.choreography).bassEdges.orEmpty().size)
            }
            if (technique == DjTechnique.HARMONIC_RISER) {
                assertEquals("F1", plan.recipeId)
                val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
                assertTrue(TrackSignalOps.musicalArrivals(request.inTrack).any { kotlin.math.abs(it - plan.incomingAt(strike)) <= 40 })
            }
        }
    }

    @Test fun stemPreferenceCannotStandInForInstrumentalBedExecution() {
        val generated = ClubEnginePlanner.generateCandidates(request(), BuiltInRecipeCatalog.entries)
        assertTrue(generated.candidates.none { it.choreography?.technique == DjTechnique.INSTRUMENTAL_BED })
        assertEquals("C4", DjTechnique.INSTRUMENTAL_BED.trueDjRecipeId)
        val ready = request().copy(stemsExpected = true, lyricsIn = listOf(LyricSpanMs(4_000, 6_000)))
        val bed = assertNotNull(ClubEnginePlanner.generateCandidates(ready, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.INSTRUMENTAL_BED })
        assertEquals(setOf(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
            DeckStemRequirement(DeckTarget.OUT, StemKind.OTHER)), bed.requiredStems)
        assertFalse(bed.hasNoStemVariant)
        assertTrue(assertNotNull(bed.recipeParams["vocalEntrySec"]) > 0)
        val dry = ClubEnginePlanner.generateCandidates(request().copy(preferNoStemVariant = true), BuiltInRecipeCatalog.entries)
        assertTrue(dry.candidates.none { it.choreography?.technique == DjTechnique.INSTRUMENTAL_BED })
        assertTrue(dry.candidates.any { it.choreography?.technique == DjTechnique.BASS_TRADE })
        val lowGrid = request().let { it.copy(outTrack = it.outTrack.copy(gridConfidence = .4f)) }
        assertTrue(ClubEnginePlanner.generateCandidates(lowGrid, BuiltInRecipeCatalog.entries).candidates.none {
            it.choreography?.technique in setOf(DjTechnique.GROOVE_TRADE, DjTechnique.BASS_TRADE)
        })
        val incompatible = request().let { it.copy(inTrack = it.inTrack.copy(keyCamelot = "2B")) }
        // Key clashes retain the move and clear A's melody; neither song is transposed.
        val clashTrade = assertNotNull(ClubEnginePlanner.generateCandidates(incompatible, BuiltInRecipeCatalog.entries).candidates.firstOrNull {
            it.choreography?.technique == DjTechnique.GROOVE_TRADE
        })
        assertTrue(clashTrade.choreography?.melodySwap == true)
        assertEquals(0, clashTrade.outgoingPitchSemitones)
        assertEquals(0, clashTrade.incomingPitchSemitones)
    }

    @Test fun absentBassOrArrivalsCannotManufactureTradeOrRiserEvidence() {
        val noBass = request().let { it.copy(inTrack = it.inTrack.copy(perBeatSubBassRmsDb = emptyList())) }
        assertTrue(ClubEnginePlanner.generateCandidates(noBass, BuiltInRecipeCatalog.entries).candidates.none {
            it.choreography?.technique == DjTechnique.BASS_TRADE
        })
        val noArrival = request().let { it.copy(inTrack = it.inTrack.copy(structure = SongStructureV3())) }
        assertTrue(ClubEnginePlanner.generateCandidates(noArrival, BuiltInRecipeCatalog.entries).candidates.none {
            it.choreography?.technique == DjTechnique.HARMONIC_RISER
        })
    }

    @Test fun nonGlideDoubleDropNeedsMeasuredAttacksAndStructuralLanding() {
        val request = request(incomingBpm = 140.0)
        assertNull(TempoBridgePlanner.sharedGlide(request.outTrack.bpm, request.inTrack.bpm))
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.DOUBLE_DROP })
        assertNull(plan.choreography?.tempoGlide)
        assertNull(MusicalEventAlignment.nonGlideDoubleDropRefusal(request, plan, requireTransient = false))
        assertEquals("double-drop-transient-evidence-unavailable", MusicalEventAlignment.nonGlideDoubleDropRefusal(request, plan, requireTransient = true))

        // Synthetic reports exercise admission only; these are not renderer or listening evidence.
        fun measured(lagMs: Double) = plan.copy(acousticVerification = AcousticVerificationReport(
            gates = AcousticGate.entries.associateWith { true },
            metrics = mapOf("doubleDropStrikeTransientLagMs" to lagMs, "doubleDropStrikeTransientObservations" to 1.0),
            source = AcousticProbeSource.NATIVE_PCM, verdict = AcousticVerdict.PASSED,
        ))
        assertNull(MusicalEventAlignment.nonGlideDoubleDropRefusal(request, measured(5.0), requireTransient = true))
        assertEquals("double-drop-transient-misalignment", MusicalEventAlignment.nonGlideDoubleDropRefusal(request, measured(35.0), requireTransient = true))
        assertEquals("double-drop-transient-evidence-unavailable", MusicalEventAlignment.nonGlideDoubleDropRefusal(request,
            measured(5.0).let { it.copy(acousticVerification = it.acousticVerification!!.copy(source = AcousticProbeSource.ENVELOPE_SIMULATION)) }, requireTransient = true))
        val offBeat = measured(5.0).copy(recipeParams = plan.recipeParams + (MusicalEventAlignment.IN_SOURCE_MS to 13_000.0))
        assertEquals("double-drop-downbeat-landing", MusicalEventAlignment.nonGlideDoubleDropRefusal(request, offBeat, requireTransient = true))
        assertFalse(MaestroJointRanker.rank(request, listOf(measured(35.0)), 1).any())
    }

    @Test fun instrumentalBedVocalClearingPassesDualVocalCheckAndStyleTilt() {
        val base = request()
        val withVocals = base.copy(
            stemsExpected = true,
            outTrack = base.outTrack.copy(vocalPresence50fps = List(6_400) { .8f }),
            inTrack = base.inTrack.copy(vocalPresence50fps = List(6_400) { 0f }),
            lyricsOut = listOf(LyricSpanMs(96_000, 126_000)),
            lyricsIn = listOf(LyricSpanMs(4_000, 16_000)),
        )
        val bed = assertNotNull(ClubEnginePlanner.generateCandidates(withVocals, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.INSTRUMENTAL_BED })
        val report = AcousticMixVerifier.verify(withVocals, bed, EnvelopeAcousticProbeProvider)
        assertEquals(true, report.gates[AcousticGate.G2_DUAL_VOCAL], "$report")
        assertTrue(MaestroJointRanker.styleTilt(100, DjTechnique.INSTRUMENTAL_BED, earnedPeak = true) > 0.0)
        assertTrue(MaestroJointRanker.styleTilt(100, DjTechnique.HARMONIC_RISER, earnedPeak = true) > 0.0)
        assertTrue(MaestroJointRanker.styleTilt(100, DjTechnique.GROOVE_TRADE, earnedPeak = true) > 0.0)
        assertTrue(MaestroJointRanker.styleTilt(0, DjTechnique.BASS_TRADE, earnedPeak = false) > 0.0)
        assertEquals(0.0, MaestroJointRanker.styleTilt(0, DjTechnique.SPLIT_MID_SWEEP, earnedPeak = false))
    }

    private fun request(incomingBpm: Double = 120.0): PlannerRequest = PlannerRequest(
        1, track("out", 120.0, 112_000), track("in", incomingBpm, (32 * 60_000 / incomingBpm).roundToLong()),
        djLevel = DjLevel.FESTIVAL, positionMs = 60_000, preferNoStemVariant = false,
    )

    private fun track(id: String, bpm: Double, arrival: Long): TrackAnalysisV3 {
        val beats = List((128_000 * bpm / 60_000).toInt()) { (it * 60_000.0 / bpm).roundToLong() }
        return TrackAnalysisV3(trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = .95f, beatsMs = beats, downbeatsMs = beats.filterIndexed { i, _ -> i % 4 == 0 },
            keyCamelot = "8A", keyConfidence = .95f, perBeatSubBassRmsDb = List(beats.size) { -18f },
            energyCurve = List(128) { .7f }, vocalPresence50fps = List(6_400) { 0f },
            structure = SongStructureV3(phrases = beats.mapIndexedNotNull { i, ms ->
                PhraseBoundaryV3(ms, i / 4, confidence = .95f).takeIf { i % 32 == 0 }
            }, drops = listOf(DropEventV3(arrival))))
    }
}
