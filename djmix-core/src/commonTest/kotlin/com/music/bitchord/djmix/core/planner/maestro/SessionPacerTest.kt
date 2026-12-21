package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.PlannerRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionPacerTest {
    private val blendReport = AcousticVerificationReport(
        AcousticGate.entries.associateWith { it != AcousticGate.G5_KICK_LOCK },
        emptyMap(), AcousticProbeSource.ENVELOPE_SIMULATION, verdict = AcousticVerdict.PASSED,
        unavailableEvidence = setOf(AcousticGate.G2_DUAL_VOCAL), qualityScore = .5,
    )

    @Test
    fun policiesFollowPerLevelCooldownAndToleranceWindows() {
        assertEquals(SessionPacer.Policy(trickCooldown = 5, recipeWindow = 4, scoreTolerance = .08),
            SessionPacer.policyFor(DjLevel.SUBTLE))
        assertEquals(SessionPacer.Policy(trickCooldown = 4, recipeWindow = 3, scoreTolerance = .06),
            SessionPacer.policyFor(DjLevel.CLUB))
        assertEquals(SessionPacer.Policy(trickCooldown = 3, recipeWindow = 3, scoreTolerance = .06),
            SessionPacer.policyFor(DjLevel.FESTIVAL))
        assertEquals(SessionPacer.policyFor(DjLevel.SUBTLE), SessionPacer.policyForEnergy(0))
        assertEquals(SessionPacer.policyFor(DjLevel.SUBTLE), SessionPacer.policyForEnergy(33))
        assertEquals(SessionPacer.policyFor(DjLevel.CLUB), SessionPacer.policyForEnergy(34))
        assertEquals(SessionPacer.policyFor(DjLevel.CLUB), SessionPacer.policyForEnergy(66))
        assertEquals(SessionPacer.policyFor(DjLevel.FESTIVAL), SessionPacer.policyForEnergy(67))
        assertEquals(SessionPacer.policyFor(DjLevel.FESTIVAL), SessionPacer.policyForEnergy(100))
    }

    @Test
    fun recentRecipesAndTricksUseTheLevelWindow() {
        val base = request(50)
        val recipes = base.copy(recentRecipeIds = listOf("C1", "C2", "C3", "C4", "C5"))
        assertEquals(setOf("C2", "C3", "C4", "C5"), SessionPacer.recentRecipes(recipes.copy(mixEnergy = 0)))
        assertEquals(setOf("C3", "C4", "C5"), SessionPacer.recentRecipes(recipes.copy(mixEnergy = 50)))
        assertEquals(setOf("C3", "C4", "C5"), SessionPacer.recentRecipes(recipes.copy(mixEnergy = 100)))
        val viaTechniques = base.copy(recentTechniques = listOf(
            DjTechnique.DOUBLE_DROP, DjTechnique.LR4_BASS_SWAP, DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.RISER_BUILD_DROP,
        ))
        assertEquals(
            viaTechniques.recentTechniques.map { it.trueDjRecipeId }.takeLast(4).toSet(),
            SessionPacer.recentRecipes(viaTechniques.copy(mixEnergy = 0)),
        )
        assertEquals(
            viaTechniques.recentTechniques.map { it.trueDjRecipeId }.takeLast(3).toSet(),
            SessionPacer.recentRecipes(viaTechniques.copy(mixEnergy = 100)),
        )

        val trick = DjTechnique.RISER_BUILD_DROP
        val filler = DjTechnique.LOOP_EXTEND_RIDE
        val threeBetween = listOf(trick, filler, filler, filler)
        assertFalse(trick in SessionPacer.recentTricks(request(100).copy(recentTechniques = threeBetween)))
        assertTrue(trick in SessionPacer.recentTricks(request(50).copy(recentTechniques = threeBetween)))
        assertTrue(trick in SessionPacer.recentTricks(request(0).copy(recentTechniques = threeBetween)))
        val fourBetween = listOf(trick, filler, filler, filler, filler)
        assertFalse(trick in SessionPacer.recentTricks(request(50).copy(recentTechniques = fourBetween)))
        assertTrue(trick in SessionPacer.recentTricks(request(0).copy(recentTechniques = fourBetween)))
        val fiveBetween = listOf(trick, filler, filler, filler, filler, filler)
        assertFalse(trick in SessionPacer.recentTricks(request(0).copy(recentTechniques = fiveBetween)))
    }

    @Test
    fun festivalLetsATrickReturnAfterThreeInterveningTransitionsWhileClubAndChillCoolIt() {
        val trick = DjTechnique.RISER_BUILD_DROP
        val fresh = DjTechnique.MUFFLE_FILTER_OPEN
        val history = listOf(
            trick, DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.LOOP_EXTEND_RIDE,
        )
        val (festivalTrick, festivalFresh) = tunedPair(trick, fresh, energy = 100, delta = .02)
        val festival = MaestroJointRanker.rank(
            request(100).copy(recentTechniques = history), listOf(festivalFresh, festivalTrick), 1,
        ).single()
        assertEquals(trick.name, festival.planId)

        val (clubTrick, clubFresh) = tunedPair(trick, fresh, energy = 50, delta = .02)
        val club = MaestroJointRanker.rank(
            request(50).copy(recentTechniques = history), listOf(clubFresh, clubTrick), 1,
        ).single()
        assertEquals(fresh.name, club.planId)

        val (chillTrick, chillFresh) = tunedPair(trick, fresh, energy = 0, delta = .02)
        val chill = MaestroJointRanker.rank(
            request(0).copy(recentTechniques = history), listOf(chillFresh, chillTrick), 1,
        ).single()
        assertEquals(fresh.name, chill.planId)
    }

    @Test
    fun clearlyStrongerRecentTrickWinsBeyondTolerance() {
        val trick = DjTechnique.RISER_BUILD_DROP
        val fresh = DjTechnique.MUFFLE_FILTER_OPEN
        val (recent, freshPlan) = tunedPair(trick, fresh, energy = 100, delta = .15)
        val request = request(100).copy(recentTechniques = listOf(trick))
        assertTrue(trick in SessionPacer.recentTricks(request))
        val winner = MaestroJointRanker.rank(request, listOf(freshPlan, recent), 1).single()
        assertEquals(trick.name, winner.planId)
    }

    @Test
    fun confirmedLongBlendAndNaturalFadeStayExemptFromRecipeCooldown() {
        val fresh = recipeCandidate("C2", .892)
        for (repeat in listOf(
            recipeCandidate("S2", .937, defaultLongBlend = true),
            recipeCandidate("S2", .937, naturalFadeOut = true),
        )) {
            val entries = listOf(repeat, fresh)
            assertEquals(entries, MaestroJointRanker.avoidRecentRecipes(entries, setOf("S2"), 100))
        }
        // A clearly stronger repeat beyond tolerance still keeps its place.
        val strong = recipeCandidate("S2", .971)
        val entries = listOf(strong, fresh)
        assertEquals(entries, MaestroJointRanker.avoidRecentRecipes(entries, setOf("S2"), 100))
    }

    private fun tunedPair(
        recentMove: DjTechnique,
        freshMove: DjTechnique,
        energy: Int,
        delta: Double,
    ): Pair<TransitionPlanV1, TransitionPlanV1> {
        val request = request(energy)
        val level = legacyLevelForEnergy(energy)
        val baseFresh = plan(freshMove, level, energy, .5)
        val baseRecent = plan(recentMove, level, energy, .5)
        val freshFit = MaestroJointRanker.scored(request, listOf(baseFresh)).single().second.fit
        val probeFit = MaestroJointRanker.scored(request, listOf(baseRecent)).single().second.fit
        // Acoustic quality enters fit with weight .30; place both qualities symmetrically inside [0, 1].
        val spread = (delta - (probeFit - freshFit)) / .30
        assertTrue(kotlin.math.abs(spread) <= .98, "quality spread $spread out of range")
        val qRecent = .5 + spread / 2
        val qFresh = .5 - spread / 2
        val fresh = baseFresh.copy(acousticVerification = baseFresh.acousticVerification!!.copy(qualityScore = qFresh))
        val recent = baseRecent.copy(acousticVerification = baseRecent.acousticVerification!!.copy(qualityScore = qRecent))
        val recentFit = MaestroJointRanker.scored(request, listOf(recent)).single().second.fit
        val freshFitTuned = MaestroJointRanker.scored(request, listOf(fresh)).single().second.fit
        assertEquals(delta, recentFit - freshFitTuned, 1e-6)
        return recent to fresh
    }

    private fun request(energy: Int): PlannerRequest {
        val beats = (0L until 128_000L step 500).toList()
        // B carries a measured drop at 12_000, exactly where plan() lands its riser,
        // so the tuned RISER_BUILD_DROP candidates are payoff-earned and scored.
        fun track(id: String) = TrackAnalysisV3(
            trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0, gridConfidence = .95f, beatsMs = beats,
            downbeatsMs = beats.filter { it % 2_000 == 0L },
            keyCamelot = "8A", keyConfidence = .9f,
            energyCurve = List(128) { .7f }, vocalPresence50fps = List(6400) { 0f },
            structure = if (id == "b") SongStructureV3(drops = listOf(DropEventV3(12_000))) else SongStructureV3(),
        )
        return PlannerRequest(
            1, track("a"), track("b"), djLevel = legacyLevelForEnergy(energy), positionMs = 0,
            mixEnergy = energy, preferNoStemVariant = true,
        )
    }

    private fun plan(move: DjTechnique, level: DjLevel, energy: Int, quality: Double): TransitionPlanV1 =
        TransitionPlanV1(
            planId = move.name, generation = 1, outTrackId = "a", inTrackId = "b", djLevel = level,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 70_000, frozenEntryMs = 6_000,
            swapDownbeatMs = 76_000, overlapDurationMs = 8_000, barDurationMs = 2_000,
            recipeId = move.trueDjRecipeId, recipeName = move.name, mixEnergy = energy,
            acousticVerification = blendReport.copy(qualityScore = quality),
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0),
            choreography = Vc108Choreography(move, approachSeconds = 0.0, beatMatched = true, bassSwap = true),
        )

    private fun recipeCandidate(
        id: String,
        fit: Double,
        defaultLongBlend: Boolean = false,
        naturalFadeOut: Boolean = false,
    ): Pair<TransitionPlanV1, MaestroJointRanker.CandidateScore> {
        val plan = TransitionPlanV1(
            planId = id, generation = 1, outTrackId = "out", inTrackId = "in", djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 164_000, frozenEntryMs = 0,
            swapDownbeatMs = 172_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
            recipeId = id, recipeName = id,
            recipeParams = if (naturalFadeOut) mapOf("naturalFadeOut" to 1.0) else emptyMap(),
        )
        return plan to MaestroJointRanker.CandidateScore(fit, fit, mapOf(
            "phrase" to .85,
            "defaultLongBlend" to if (defaultLongBlend) 1.0 else 0.0,
        ))
    }
}
