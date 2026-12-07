package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LastResortRecipeExclusionTest {

    private fun makeTrack(
        id: String,
        bpm: Double = 120.0,
        durationMs: Long = 120_000L,
        gridConf: Float = 0.85f,
        key: String = "8A",
        silentIntroEndMs: Long = 0L,
        audibleEndMs: Long = durationMs,
        vocalFrames: List<Float> = List((durationMs / 20L).toInt()) { 0.05f },
        sections: List<StructureSectionV3> = emptyList(),
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).toLong()
        val barMs = beatMs * 4L
        val beats = (0L until durationMs step beatMs).toList()
        val downs = (0L until durationMs step barMs).toList()
        val phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) }
        val resolvedSections = sections.ifEmpty {
            listOf(
                StructureSectionV3(0L, durationMs / 3L, type = SectionType.INTRO),
                StructureSectionV3(durationMs / 3L, (durationMs * 2L) / 3L, type = SectionType.CHORUS),
                StructureSectionV3((durationMs * 2L) / 3L, durationMs, type = SectionType.OUTRO),
            )
        }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = gridConf, beatsMs = beats, downbeatsMs = downs,
            keyCamelot = key, keyConfidence = 0.85f, vocalPresence50fps = vocalFrames,
            structure = SongStructureV3(sections = resolvedSections, phrases = phrases),
            silentIntroEndMs = silentIntroEndMs, audibleEndMs = audibleEndMs,
        )
    }

    private fun requireOk(outcome: MixOutcome<TransitionPlanV1>): TransitionPlanV1 =
        (outcome as? MixOutcome.Ok<TransitionPlanV1>)?.value ?: error("Expected Ok, got $outcome")

    private fun requireRefused(outcome: MixOutcome<TransitionPlanV1>): MixOutcome.Refused =
        (outcome as? MixOutcome.Refused) ?: error("Expected Refused, got $outcome")

    private fun lastResortRequest(
        djLevel: DjLevel,
        excludedRecipeIds: Set<String> = emptySet(),
        generation: Long = 100L,
        positionMs: Long = 99_500L,
    ): PlannerRequest = PlannerRequest(
        generation = generation,
        outTrack = makeTrack("out-lr-$djLevel-${excludedRecipeIds.sorted().joinToString("_")}", bpm = 120.0, durationMs = 120_000L, audibleEndMs = 119_000L),
        inTrack = makeTrack("in-lr-$djLevel-${excludedRecipeIds.sorted().joinToString("_")}", bpm = 120.0, silentIntroEndMs = 2_000L),
        djLevel = djLevel,
        positionMs = positionMs,
        excludedRecipeIds = excludedRecipeIds,
    )

    @Test
    fun creativeExclusionsDoNotRemoveTheNativeFloor() {
        val floorIds = setOf(com.music.bitchord.djmix.core.contracts.DjTechnique.PHRASE_BLEND.trueDjRecipeId,
            com.music.bitchord.djmix.core.contracts.DjTechnique.CLEAN_PHRASE_HANDOVER.trueDjRecipeId)
        val excluded = BuiltInRecipeCatalog.entries.map { it.id }.toSet() - floorIds
        val request = lastResortRequest(DjLevel.SUBTLE, excludedRecipeIds = excluded)
        val plan = requireOk(PairPlanner.planLastResortMusicalExit(request))
        assertEquals(request.mixEnergy, plan.mixEnergy)
        assertTrue(plan.isFloor)
        assertTrue(plan.recipeId in floorIds && plan.recipeId != "S4")
        assertEquals(null, ForbiddenFxGuard.transitionRefusal(plan.recipeId, plan.choreography?.technique))
    }

    @Test
    fun allClubMovesExcludedReturnsTypedRefusalAndNeverRevivesS4() {
        assertNoAllowedMoves(DjLevel.CLUB)
    }

    @Test
    fun allFestivalMovesExcludedReturnsTypedRefusalAndNeverRevivesS4() {
        assertNoAllowedMoves(DjLevel.FESTIVAL)
    }

    private fun assertNoAllowedMoves(level: DjLevel) {
        val allowedIds = com.music.bitchord.djmix.core.contracts.DjTechnique.entries.mapNotNull { move ->
            move.trueDjRecipeId.takeIf { ForbiddenFxGuard.modeRefusal(level, it, move) == null }
        }.toSet()
        val outcome = PairPlanner.planLastResortMusicalExit(lastResortRequest(level, allowedIds))
        assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, requireRefused(outcome).reason)
    }

    @Test
    fun excludingLegacyC2StillBuildsADistinctNativeFloor() {
        for (level in listOf(DjLevel.CLUB, DjLevel.FESTIVAL)) {
            val request = lastResortRequest(level, setOf("C2"))
            val plan = requireOk(PairPlanner.planLastResortMusicalExit(request))
            assertTrue(plan.isFloor)
            assertTrue(requireOk(PairPlanner.plan(request)).planId != plan.planId)
            assertTrue(plan.recipeId != "C2" && !plan.isLastResort)
            assertEquals(null, ForbiddenFxGuard.modeRefusal(level, plan.recipeId, plan.choreography?.technique))
        }
    }

    @Test
    fun excludingBannedEchoOutStillAllowsBeatMatchedBlend() {
        val plan = requireOk(
            PairPlanner.planLastResortMusicalExit(
                lastResortRequest(DjLevel.SUBTLE, excludedRecipeIds = setOf("S4")),
            ),
        )
        assertEquals("S2", plan.recipeId)
        assertTrue(plan.choreography?.beatMatched == true)
    }

    @Test
    fun excludingS4DoesNotChangeEitherExpressiveModeWinner() {
        for (level in listOf(DjLevel.CLUB, DjLevel.FESTIVAL)) {
            val request = lastResortRequest(level)
            val normal = requireOk(PairPlanner.planLastResortMusicalExit(request))
            val excluded = requireOk(PairPlanner.planLastResortMusicalExit(request.copy(excludedRecipeIds = setOf("S4"))))
            assertEquals(normal, excluded)
            assertTrue(excluded.choreography?.beatMatched == true)
        }
    }

    @Test
    fun emptyExclusionsPreserveSubtleBeatmatchedFirstChoice() {
        val subtle = requireOk(PairPlanner.planLastResortMusicalExit(lastResortRequest(DjLevel.SUBTLE, emptySet())))
        assertEquals("S2", subtle.recipeId)

        assertTrue(subtle.choreography?.beatMatched == true)
    }

    @Test
    fun exactStringIdsAndArbitraryIgnoredStringsRemainExact() {
        val request = lastResortRequest(DjLevel.CLUB)
        val normal = requireOk(PairPlanner.planLastResortMusicalExit(request))
        val id = normal.recipeId
        val ignored = setOf(id.lowercase(), " $id", "$id ", "${id}X", "random", "")
        assertEquals(normal, requireOk(PairPlanner.planLastResortMusicalExit(request.copy(excludedRecipeIds = ignored))))
        val exact = requireOk(PairPlanner.planLastResortMusicalExit(request.copy(excludedRecipeIds = ignored + id)))
        assertTrue(exact.isFloor)
        assertTrue(exact.recipeId != id)
        assertEquals(null, ForbiddenFxGuard.modeRefusal(request.djLevel, exact.recipeId, exact.choreography?.technique))
    }

    @Test
    fun expressiveFallbackHonorsMinimumExitEvenWhenLegacyMovesAreExcluded() {
        for (level in listOf(DjLevel.CLUB, DjLevel.FESTIVAL)) {
            val request = lastResortRequest(level, setOf("C2", "S4")).copy(minExitMs = 110_000)
            val plan = requireOk(PairPlanner.planLastResortMusicalExit(request))
            assertTrue(plan.frozenExitMs >= 110_000 && plan.choreography?.beatMatched == true)
            assertEquals(null, ForbiddenFxGuard.modeRefusal(level, plan.recipeId, plan.choreography?.technique))
        }
    }
}
