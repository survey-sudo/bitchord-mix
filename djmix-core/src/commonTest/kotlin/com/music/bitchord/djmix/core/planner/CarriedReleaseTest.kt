package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CarriedReleaseTest {
    private val barMs = 1_580L
    private val endMs = 126_610L

    private fun track(peak: Boolean = false): TrackAnalysisV3 = TrackAnalysisV3(
        trackId = "synthetic", durationMs = 129_770L, audibleEndMs = 126_750L,
        bpm = 60_000.0 / 395.0, gridConfidence = 0.9f,
        downbeatsMs = (210L until 129_770L step barMs).toList(),
        vocalPresence50fps = List(6_489) { 0f },
        structure = SongStructureV3(
            sections = listOf(
                StructureSectionV3(210L, 107_650L, type = if (peak) SectionType.CHORUS else SectionType.VERSE),
                StructureSectionV3(107_650L, endMs, type = SectionType.VERSE),
                StructureSectionV3(endMs, 129_770L, type = SectionType.SILENCE),
            ),
            drops = listOf(DropEventV3(107_650L)),
        ),
    )

    private fun request() = PlannerRequest(1L, track(), track(), djLevel = DjLevel.SUBTLE, positionMs = 0L,
        preferNoStemVariant = true)
    private val recipe get() = BuiltInRecipeCatalog.S1

    @Test fun dropAsStartUsesContainingSectionEnd() {
        assertEquals(endMs, PlacementEvaluator.finishedMaterialFromMs(track(), barMs, barMs * 8))
    }

    @Test fun labelledPeakPreservesHistoricalDropBehaviour() {
        assertEquals(107_650L, PlacementEvaluator.finishedMaterialFromMs(track(true), barMs, barMs * 8))
    }

    @Test fun carriedReleasePassesAndShortReleaseFails() {
        val exit = endMs - 8 * barMs
        val candidate = TransitionCandidate(exit, 210L, exit + 4 * barMs, 8, 8 * barMs, barMs, TransitionGeometry.STRAIGHT)
        assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request(), candidate, recipe, 0.0, 1.0))
        val short = candidate.copy(exitMs = exit - 1, swapMs = candidate.swapMs - 1)
        val rejected = assertIs<PlacementVerdict.Rejected>(PlacementEvaluator.evaluate(request(), short, recipe, 0.0, 1.0))
        assertEquals(RefusalReason.NO_ELIGIBLE_BOUNDARY, rejected.reason)
    }

    private fun candidates() = CandidateGenerator.generateForRecipe(request(), recipe, barMs, barMs, 0.0)

    @Test fun exactSectionEndReleaseIsGenerated() {
        assertTrue(candidates().any { it.exitMs == endMs - 8 * barMs && it.exitMs + it.overlapDurationMs == endMs })
    }

    @Test fun fourAndEightBarExactReleasesAreReachable() {
        val candidates = candidates()
        for (bars in listOf(4, 8)) {
            val candidate = candidates.first { it.overlapBars == bars && it.exitMs + it.overlapDurationMs == endMs }
            assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request(), candidate, recipe, 0.0, 1.0))
        }
    }

    @Test fun exactReleaseCandidateNeverExceedsSafeOutEnd() {
        val r = request()
        val safeEnd = TrackSignalOps.safeOutEndMs(r.outTrack)
        val generated = CandidateGenerator.generateForRecipe(r, recipe, barMs, barMs, 0.0)
        assertTrue(generated.any {
            it.exitReasonTag == "Release at section end" && it.exitMs + it.overlapDurationMs == endMs
        })
        assertTrue(generated.all { it.exitMs + it.overlapDurationMs <= safeEnd },
            "Candidate ends beyond safe outgoing end")
    }

    @Test fun gridExitWithNoRoomProducesNoCandidates() {
        assertTrue(CandidateGenerator.overlapBarOptions(recipe, null, barMs - 1, barMs).isEmpty())
    }

    @Test fun gridExitStillOffersFittingBarCounts() {
        assertEquals(listOf(2), CandidateGenerator.overlapBarOptions(recipe, null, 2 * barMs, barMs))
    }

    @Test fun exactReleaseStillQualifiesIncomingOverlap() {
        val r = request()
        val candidate = candidates().first { it.exitMs + it.overlapDurationMs == endMs }
            .copy(entryMs = TrackSignalOps.safeInEndMs(r.inTrack) - barMs)
        val result = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(r, candidate, recipe, 0.0, 1.0),
        )
        assertEquals(RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT, result.reason)
        assertTrue(result.detail.startsWith("incoming overlap end"))
    }

    @Test fun carriedBlendIsNotPenalisedForLateSwap() {
        val exit = endMs - 8 * barMs
        val carried = TransitionCandidate(exit, 210L, endMs - barMs, 8, 8 * barMs, barMs, TransitionGeometry.STRAIGHT)
        val earlySwap = carried.copy(swapMs = exit, overlapDurationMs = carried.overlapDurationMs - 1L)
        val carriedScore = PlacementEvaluator.scoreForDiagnostics(request(), carried, recipe, 0.0, 1.0)
        val earlyScore = PlacementEvaluator.scoreForDiagnostics(request(), earlySwap, recipe, 0.0, 1.0)
        assertEquals(earlyScore.components.exitScore, carriedScore.components.exitScore, 0.000001)
        assertTrue(carriedScore.placementScore >= earlyScore.placementScore)
    }

    private fun vocalRequest(releaseVocal: Float, incomingVocal: Float): PlannerRequest {
        val out = track()
        val incoming = track()
        return PlannerRequest(
            1L,
            out.copy(vocalPresence50fps = out.vocalPresence50fps.indices.map {
                when {
                    it >= (endMs / 20L).toInt() -> releaseVocal
                    it * 20L >= endMs - (4 * barMs * 35 / 100) -> 0.43f
                    else -> 0.87f
                }
            }),
            incoming.copy(vocalPresence50fps = incoming.vocalPresence50fps.indices.map {
                incomingVocal
            }),
            djLevel = DjLevel.SUBTLE, positionMs = 0L, preferNoStemVariant = false,
        )
    }

    private fun vocalCandidate() = TransitionCandidate(
        endMs - 4 * barMs, 210L, endMs - 2 * barMs, 4, 4 * barMs, barMs,
        TransitionGeometry.STRAIGHT,
    )

    private fun catalogWithLane(points: List<WaypointV2>): RecipeCatalogEntry {
        val base = RecipeRegistry.builtIn("S1")!!
        val lane = RecipeStepV2.LaneCurve(DeckTarget.IN, EnvelopeKind.STEM_VOCALS, points = points)
        return BuiltInRecipeCatalog.fromRecipeV2(base.copy(
            steps = base.steps + lane,
            requirements = base.requirements.copy(
                requiredStems = setOf(DeckStemRequirement(DeckTarget.IN, StemKind.VOCALS)),
            ),
            placementPrefs = base.placementPrefs.copy(avoidVocalEntry = false),
        ))
    }
    private fun point(anchor: RecipeAnchor, gain: Float, param: Double = 0.0) =
        WaypointV2(StepTimeV2(anchor, param = param), gain)
    private val heldRecipe get() = catalogWithLane(listOf(
        point(RecipeAnchor.ZERO, 0f), point(RecipeAnchor.SWAP, 0f), point(RecipeAnchor.RELEASE, 1f),
    ))
    private val noLaneRecipe get() = recipe.copy(avoidVocalEntry = false)

    private fun fullVoiceRequest(): PlannerRequest {
        val r = vocalRequest(0.43f, 0.78f)
        return r.copy(outTrack = r.outTrack.copy(vocalPresence50fps =
            r.outTrack.vocalPresence50fps.mapIndexed { i, v -> if (i < (endMs / 20L).toInt()) 0.87f else v }))
    }

    @Test fun twoLeadGateAppliesAuthoredOutGainSymmetrically() {
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(fullVoiceRequest(), vocalCandidate(), heldRecipe, 0.0, 1.0),
        )
    }

    @Test fun twoLeadGateStillRefusesWhenBothDecksGenuinelyAudible() {
        val unattenuated = heldRecipe.copy(outgoingGainLane = null)
        val verdict = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(fullVoiceRequest(), vocalCandidate(), unattenuated, 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, verdict.reason)
        assertTrue(verdict.detail.startsWith("Two strong leads"))
    }

    @Test fun twoLeadGateRefusesWhenOutGainStaysHigh() {
        val flat = RecipeStepV2.LaneCurve(
            DeckTarget.OUT, EnvelopeKind.GAIN,
            points = listOf(point(RecipeAnchor.ZERO, 1f), point(RecipeAnchor.RELEASE, 1f)),
        )
        val verdict = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(fullVoiceRequest(), vocalCandidate(), heldRecipe.copy(outgoingGainLane = flat), 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, verdict.reason)
        assertTrue(verdict.detail.startsWith("Two strong leads"))
    }

    @Test fun outGainEvaluationMatchesRenderedEnvelope() {
        val candidate = vocalCandidate().copy(overlapDurationMs = 3_160L)
        val knots = PlacementEvaluator.outgoingGainKnots(candidate, heldRecipe, noStem = false)
        val expected = listOf(0L to 1.0, 198L to 0.995, 988L to 0.882, 2_765L to 0.195, 3_160L to 0.0)
        for ((timeMs, gain) in expected) {
            assertEquals(gain, PlacementEvaluator.incomingVocalGainAt(knots, timeMs / 3_160.0), 0.01)
        }
    }

    @Test fun authoredOutGainReducesOverlapPenalty() {
        val r = fullVoiceRequest()
        val c = vocalCandidate()
        val faded = PlacementEvaluator.scoreForDiagnostics(r, c, heldRecipe, 0.0, 1.0)
        val raw = PlacementEvaluator.scoreForDiagnostics(r, c, heldRecipe.copy(outgoingGainLane = null), 0.0, 1.0)
        assertTrue(faded.components.vocalPenalty < raw.components.vocalPenalty)
    }

    @Test fun authoredHoldSuppressesIncomingVocalThroughSwap() {
        val knots = PlacementEvaluator.incomingVocalKnots(vocalCandidate(), heldRecipe)
        assertEquals(0.0, PlacementEvaluator.incomingVocalGainAt(knots, 0.5), 0.00001)
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(vocalRequest(0.43f, 0.78f), vocalCandidate(), heldRecipe, 0.0, 1.0),
        )
    }

    @Test fun earlyRisingAuthoredLaneIsRefused() {
        val early = catalogWithLane(listOf(
            point(RecipeAnchor.ZERO, 0f), point(RecipeAnchor.OVERLAP_FRAC, 1f, 0.1),
            point(RecipeAnchor.RELEASE, 1f),
        ))
        val result = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(vocalRequest(0.43f, 0.78f), vocalCandidate(), early, 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, result.reason)
        assertTrue(result.detail.startsWith("Two strong leads during overlap at "))
    }

    @Test fun noAuthoredLaneUsesRawIncomingVocal() {
        val result = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(vocalRequest(0.43f, 0.78f), vocalCandidate(),
                noLaneRecipe.copy(requiredStems = setOf(DeckStemRequirement(DeckTarget.IN, StemKind.VOCALS))), 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, result.reason)
        assertTrue(result.detail.startsWith("Two strong leads"))
    }

    @Test fun incomingInstrumentalIsAdmittedWithoutAnyLane() {
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(vocalRequest(0.43f, 0f), vocalCandidate(), noLaneRecipe, 0.0, 1.0),
        )
    }

    @Test fun authoredIncomingVocalHoldRemovesClashPenalty() {
        val lane = catalogWithLane(listOf(
            point(RecipeAnchor.ZERO, 0f), point(RecipeAnchor.OVERLAP_FRAC, 0f, 0.9),
            point(RecipeAnchor.RELEASE, 1f),
        ))
        val request = vocalRequest(0.43f, 0.78f).let { r ->
            r.copy(
                outTrack = r.outTrack.copy(vocalPresence50fps = r.outTrack.vocalPresence50fps.mapIndexed { i, v ->
                    if (i * 20L in (endMs - 2_000L) until endMs) 0f else v
                }),
                inTrack = r.inTrack.copy(vocalPresence50fps = r.inTrack.vocalPresence50fps.mapIndexed { i, v ->
                    if (i * 20L < 3_000L) 0f else v
                }),
            )
        }
        val short = vocalCandidate()
        val long = short.copy(exitMs = endMs - 8 * barMs, swapMs = endMs - 4 * barMs,
            overlapBars = 8, overlapDurationMs = 8 * barMs)
        val a = assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request, short, lane, 0.0, 1.0))
        val b = assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(request, long, lane, 0.0, 1.0))
        assertTrue(b.components.vocalPenalty <= a.components.vocalPenalty)
    }

    @Test fun authoredLaneCannotRescueAStillLeadingOutgoing() {
        val result = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(vocalRequest(0.87f, 0.78f), vocalCandidate(), heldRecipe, 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, result.reason)
        assertTrue(result.detail.startsWith("Outgoing release vocal mean"))
    }

    @Test fun nonCarriedEarlyExitStillRefusesOnExitVocal() {
        val candidate = vocalCandidate().let { it.copy(exitMs = it.exitMs - barMs, swapMs = it.swapMs - barMs) }
        val result = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(vocalRequest(0.43f, 0.78f), candidate, recipe, 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, result.reason)
        assertTrue(result.detail.startsWith("Outgoing vocal"))
    }

    @Test fun releaseGateUsesPostReleaseBeatMeanNotSingleFrame() {
        val request = vocalRequest(0.43f, 0f)
        val curve = request.outTrack.vocalPresence50fps.toMutableList()
        curve[(endMs / 20L).toInt()] = 0.52f
        val decaying = request.copy(outTrack = request.outTrack.copy(vocalPresence50fps = curve))
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(decaying, vocalCandidate(), heldRecipe, 0.0, 1.0),
        )
        val lead = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(vocalRequest(0.87f, 0.78f), vocalCandidate(), heldRecipe, 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, lead.reason)
        assertTrue(lead.detail.startsWith("Outgoing release vocal mean"))
    }

    @Test fun releaseGateRefusesWhenVoiceStillLeadingAfterRelease() {
        val result = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(vocalRequest(0.87f, 0.78f), vocalCandidate(), heldRecipe, 0.0, 1.0),
        )
        assertEquals(RefusalReason.EXIT_MID_VOCAL, result.reason)
        assertTrue(result.detail.startsWith("Outgoing release vocal mean"))
    }

    @Test fun realEndingOutranksMidSongBreakdownCut() {
        val outTrack = TrackAnalysisV3(
            trackId = "keybeats-shape", durationMs = 129_770L, audibleEndMs = 126_750L,
            bpm = 60_000.0 / 395.0, gridConfidence = 0.9f,
            downbeatsMs = (210L until 129_770L step barMs).toList(),
            vocalPresence50fps = List(6_489) { 0f },
            structure = SongStructureV3(
                sections = listOf(
                    StructureSectionV3(210L, 76_050L, type = SectionType.VERSE),
                    StructureSectionV3(76_050L, 88_690L, type = SectionType.BREAKDOWN),
                    StructureSectionV3(88_690L, 107_650L, type = SectionType.VERSE),
                    StructureSectionV3(107_650L, endMs, type = SectionType.VERSE),
                    StructureSectionV3(endMs, 129_770L, type = SectionType.SILENCE),
                ),
                drops = listOf(DropEventV3(107_650L)),
            ),
        )
        val req = PlannerRequest(1L, outTrack, track(), djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = false)
        val c3 = BuiltInRecipeCatalog.C3
        val earlyBreakdown = TransitionCandidate(82_370L, 210L, 85_530L, 4, 4 * barMs, barMs, TransitionGeometry.STRAIGHT)
        val realEnding = TransitionCandidate(endMs - 8 * barMs, 210L, endMs - 4 * barMs, 8, 8 * barMs, barMs, TransitionGeometry.STRAIGHT)
        val earlyScore = assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(req, earlyBreakdown, c3, 0.0, 1.0)).placementScore
        val endScore = assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(req, realEnding, c3, 0.0, 1.0)).placementScore
        assertTrue(endScore > earlyScore, "Real carried ending ($endScore) must outrank 38s-early breakdown exit ($earlyScore)")
    }
}
