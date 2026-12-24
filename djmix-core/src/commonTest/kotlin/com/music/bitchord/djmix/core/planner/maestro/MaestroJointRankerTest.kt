package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ranking invariants for the craft arrangements that sit beside the ordinary long blend. */
class MaestroJointRankerTest {
    @Test
    fun lowScoringCraftUpgradeCannotJumpCleanMarriedOrLongBlend() {
        val request = request()
        val longBlend = entry("phrase-blend", overlapMs = 57_723, total = .995,
            parts = mapOf("beforeBars" to 7.1, "afterBars" to 7.0, "incomingLandingFit" to .72,
                "defaultLongBlend" to 1.0))
        val married = married("married-8-8", 8, 8, overlapMs = 35_198, total = .571)
        val upgrade = entry("phrase-loop-carry", overlapMs = 26_406, total = .325,
            craft = CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4))
        val ordered = MaestroJointRanker.craftOrder(request, listOf(longBlend, married, upgrade), null)
        assertEquals("married-8-8", ordered.first().first.planId)
        assertEquals(listOf("married-8-8", "phrase-blend"), ordered.take(2).map { it.first.planId })
    }

    @Test
    fun loopCarrySurvivesWhenItDoesNotCollapseCleanLongBlend() {
        val request = request()
        val longBlend = entry("phrase-blend", overlapMs = 42_945, total = .966,
            parts = mapOf("beforeBars" to 7.9, "afterBars" to 7.9, "incomingLandingFit" to .72,
                "defaultLongBlend" to 1.0))
        val married = married("married-8-8", 8, 8, overlapMs = 32_819, total = .613)
        val upgrade = entry("phrase-loop-carry", overlapMs = 24_589, total = .423,
            craft = CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4))
        val ordered = MaestroJointRanker.craftOrder(request, listOf(longBlend, married, upgrade), null)
        assertEquals("phrase-loop-carry", ordered.first().first.planId)
    }

    @Test
    fun loopCarryBlockedWhenItCollapsesCleanLongBlend() {
        val request = request()
        val longBlend = entry("phrase-blend", overlapMs = 57_723, total = .995,
            parts = mapOf("beforeBars" to 8.0, "afterBars" to 8.0, "incomingLandingFit" to .72,
                "defaultLongBlend" to 1.0))
        val married = married("married-8-8", 8, 8, overlapMs = 35_198, total = .571)
        val upgrade = entry("phrase-loop-carry", overlapMs = 26_406, total = .325,
            craft = CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4))
        val ordered = MaestroJointRanker.craftOrder(request, listOf(longBlend, married, upgrade), null)
        assertEquals(listOf("married-8-8", "phrase-blend"), ordered.take(2).map { it.first.planId })
    }

    @Test
    fun crossingFiltersHalvesACleanMarriedBlendOnlyWhenCompetitive() {
        val request = request()
        val short = entry("short-blend", overlapMs = 9_000, total = .30, parts = mapOf("stitch" to 1.0))
        val married = married("married-8-8", 8, 8, overlapMs = 30_555, total = .907)
        fun crossing(total: Double) = entry("crossing-filters", overlapMs = 15_278, total = total,
            craft = CraftBlend(CraftMove.CROSSING_FILTERS, 4, 4))
        fun first(total: Double) = MaestroJointRanker.craftOrder(
            request, listOf(married, crossing(total), short), null).first().first.planId
        assertEquals("married-8-8", first(.424))
        assertEquals("crossing-filters", first(.88))
    }

    @Test
    fun unearnedShortRollKeepsItsSlotOnlyWhenItScoresAtLeastTheMarriedBlend() {
        val request = request()
        val roll = entry("roll", overlapMs = 2_411, total = .677, technique = DjTechnique.LOOP_ROLL_DROP_SLAM,
            nativeDrop = true, parts = mapOf("bothAudibleBars" to .32, "tilt" to .022))
        fun first(total: Double) = MaestroJointRanker.craftOrder(
            request, listOf(married("married-8-8", 8, 8, overlapMs = 32_219, total = total), roll), null)
        assertEquals("married-8-8", first(.867).first().first.planId)
        assertTrue(first(.867).any { it.first.planId == "roll" }, "the roll stays available")
        assertEquals("roll", first(.60).first().first.planId)
    }

    @Test
    fun cleanMaskedMarriedFloorReplacesMuffleInChosenForTheSameVocalClash() {
        val request = request()
        val muffle = entry("muffle-in", overlapMs = 16_000, total = .99,
            technique = DjTechnique.MUFFLE_FILTER_OPEN)
        val masked = entry("married-vocal-mask", overlapMs = 32_000, total = .571,
            craft = CraftBlend(CraftMove.MARRIED, 8, 8, TeaseMask(vocalClash = true)),
            parts = mapOf("bothAudibleBars" to 16.0, "beforeBars" to 8.0, "afterBars" to 8.0,
                "incomingLandingFit" to 1.0))
        val ordered = MaestroJointRanker.craftOrder(request, listOf(muffle, masked), null)
        assertEquals("married-vocal-mask", ordered.first().first.planId)

        // Without the vocal mask the muffle keeps its lead: the floor has no answer to
        // the clash the muffle was chosen for.
        val unmasked = entry("married-plain", overlapMs = 32_000, total = .571,
            craft = CraftBlend(CraftMove.MARRIED, 8, 8),
            parts = mapOf("bothAudibleBars" to 16.0, "beforeBars" to 8.0, "afterBars" to 8.0,
                "incomingLandingFit" to 1.0))
        val plain = MaestroJointRanker.craftOrder(request, listOf(muffle, unmasked), null)
        assertEquals("muffle-in", plain.first().first.planId)
    }

    @Test
    fun cleanMarriedBlendsPreferLongerWithinTightScoreMargin() {
        val request = request()
        val longBlend = entry("phrase-blend", overlapMs = 45_287, total = 1.042,
            parts = mapOf("beforeBars" to 6.2, "afterBars" to 7.9, "incomingLandingFit" to .72,
                "defaultLongBlend" to 1.0))
        val fourFour = married("married-4-4", 4, 4, overlapMs = 16_410, total = 1.043)
        val eightFour = married("married-8-4", 8, 4, overlapMs = 24_614, total = 1.039)
        val ordered = MaestroJointRanker.craftOrder(request, listOf(longBlend, fourFour, eightFour), null)
        assertEquals("married-8-4", ordered.first().first.planId)
        assertEquals("married-4-4", ordered[1].first.planId)

        // Beyond the tight margin the better-scoring blend keeps its lead.
        val shortBlend = entry("short-blend", overlapMs = 20_000, total = .9, parts = mapOf("stitch" to 1.0))
        val strongerShort = married("married-4-4-strong", 4, 4, overlapMs = 16_410, total = 1.10)
        val beyondMargin = MaestroJointRanker.craftOrder(request, listOf(shortBlend, strongerShort, eightFour), null)
        assertEquals("married-4-4-strong", beyondMargin.first().first.planId)
    }

    @Test
    fun longCleanBlendIsNotReplacedByShorterMarriedBlend() {
        val request = request()
        val longBlend = entry("phrase-blend", overlapMs = 69_901, total = .955,
            parts = mapOf("beforeBars" to 7.05, "afterBars" to 7.02, "incomingLandingFit" to .72,
                "defaultLongBlend" to 1.0), outgoingLoopStartSec = 100.0)
        val eightFour = married("married-8-4", 8, 4, overlapMs = 25_694, total = .890)
        val eightEight = married("married-8-8", 8, 8, overlapMs = 34_259, total = .931)
        val ordered = MaestroJointRanker.craftOrder(request, listOf(eightFour, eightEight, longBlend), null)
        assertEquals("phrase-blend", ordered.first().first.planId)
    }

    @Test
    fun higherScoringLegalEchoOutranksLongSweepAtDifferentPlacement() {
        // Echo geometry is the proven legal shape (exit 60_000 -> out-end 76_000, landing
        // on downbeat 8_000); the sweep sits at a different placement entirely.
        val request = request()
        val sweep = entry("sweep", overlapMs = 20_000, total = .652, technique = DjTechnique.PHRASE_BLEND,
            longSweep = true, beatMatched = false, exitMs = 50_000, entryMs = 10_000,
            parts = mapOf("defaultLongBlend" to 1.0, "stitch" to 1.0))
        val echo = echoEntry("echo", overlapMs = 16_000, total = .680)
        val tiers = MaestroJointRanker.sweepTiers(request, listOf(sweep, echo), null)
        // The echo joins the sweep's tier; with the higher total it then wins that tier.
        assertEquals(tiers[0], tiers[1], "legal higher-scoring echo joins the sweep tier: $tiers")
        assertTrue(echo.second.total > sweep.second.total)
    }

    @Test
    fun legalEchoDoesNotCollapseACleanLongBlendOrWinWhenLowerScoringOrIllegal() {
        val request = request()
        val cleanSweep = entry("clean-sweep", overlapMs = 40_000, total = .650, technique = DjTechnique.PHRASE_BLEND,
            longSweep = true, beatMatched = false, exitMs = 40_000, entryMs = 0,
            parts = mapOf("defaultLongBlend" to 1.0, "stitch" to 0.0))
        val collapsingEcho = echoEntry("echo-collapse", overlapMs = 10_000, total = .680)
        val blocked = MaestroJointRanker.sweepTiers(request, listOf(cleanSweep, collapsingEcho), null)
        assertTrue(blocked[1] < blocked[0], "echo collapsing a clean long blend keeps sweep protection: $blocked")

        val sweep = entry("sweep", overlapMs = 20_000, total = .652, technique = DjTechnique.PHRASE_BLEND,
            longSweep = true, beatMatched = false, exitMs = 50_000, entryMs = 10_000,
            parts = mapOf("defaultLongBlend" to 1.0, "stitch" to 1.0))
        val weakerEcho = echoEntry("echo-weaker", overlapMs = 16_000, total = .600)
        val weaker = MaestroJointRanker.sweepTiers(request, listOf(sweep, weakerEcho), null)
        assertTrue(weaker[1] < weaker[0], "lower-scoring echo does not outrank the sweep: $weaker")

        val sungTiers = MaestroJointRanker.sweepTiers(echoRequest(sungOut = true), listOf(sweep,
            echoEntry("echo-illegal", overlapMs = 16_000, total = .680)), null)
        assertTrue(sungTiers[1] < sungTiers[0], "echo failing an S4 precondition is not elevated: $sungTiers")

        // A tier-0 rival sweep (simulated energy cost) gives the echo nowhere to join:
        // its tier is unchanged, so non-sweep moves keep their score order against it.
        val costlySweep = entry("costly-sweep", overlapMs = 20_000, total = .652, technique = DjTechnique.PHRASE_BLEND,
            longSweep = true, beatMatched = false, exitMs = 50_000, entryMs = 10_000,
            parts = mapOf("defaultLongBlend" to 1.0, "stitch" to 1.0, "simulatedEnergyCost" to 1.0))
        val flatTiers = MaestroJointRanker.sweepTiers(request, listOf(costlySweep,
            echoEntry("echo-flat", overlapMs = 16_000, total = .680)), null)
        assertEquals(0, flatTiers[0])
        assertEquals(0, flatTiers[1], "echo does not jump tiers against a tier-0 sweep: $flatTiers")

        // A stitch-counted rival (audible bars under a long sweep clock) is still a
        // clean long blend for collapse purposes: half its overlap or less, dropping
        // at least 8 s, keeps the sweep's protection.
        val stitchSweep = entry("stitch-sweep", overlapMs = 26_056, total = .740, technique = DjTechnique.PHRASE_BLEND,
            longSweep = true, beatMatched = false, exitMs = 50_000, entryMs = 10_000,
            parts = mapOf("defaultLongBlend" to 1.0, "stitch" to 1.0))
        val stitchTiers = MaestroJointRanker.sweepTiers(request, listOf(stitchSweep,
            echoEntry("echo-stitch", overlapMs = 9_231, total = .762)), null)
        assertTrue(stitchTiers[1] < stitchTiers[0],
            "echo collapsing a stitch-counted long blend is not elevated: $stitchTiers")
    }

    /**
     * §4.2: taste executes strictly after ForbiddenFxGuard and only shifts the
     * musical score by ±15% — saturated weights in either direction can reorder
     * the legal pool but can never admit a forbidden recipe or break the cap.
     */
    @Test
    fun tasteAppliesAfterGuardWithinFifteenPercentAndNeverAdmitsForbidden() {
        val legal = entry("legal-blend", overlapMs = 57_723, total = .9).first
        val banned = entry(
            "banned-f2", overlapMs = 57_723, total = .99, recipeId = "F2",
            outgoingLoopStartSec = 1.0,
        ).first
        val candidates = listOf(legal, banned)
        for (weights in listOf<List<Double>?>(null, List(6) { 0.35 }, List(6) { -0.35 })) {
            val ranked = MaestroJointRanker.rank(
                request().copy(tasteShape = weights), candidates, limit = 10,
            )
            assertTrue(ranked.isNotEmpty(), "legal blend must survive for weights=$weights")
            assertTrue(
                ranked.none { it.planId == "banned-f2" },
                "guard must drop F2 before taste ever applies: weights=$weights",
            )
            assertTrue(ranked.all { ForbiddenFxGuard.modeRefusal(it.djLevel, it.recipeId) == null })
            for (plan in ranked) {
                val musical = plan.scoreParts["musical"] ?: continue
                assertTrue(
                    abs(plan.tasteAdjustment) <= 0.15 * abs(musical) + 1e-9,
                    "taste shift breached ±15%: musical=$musical taste=${plan.tasteAdjustment}",
                )
            }
        }
    }

    private fun echoRequest(sungOut: Boolean): PlannerRequest {
        val beats = (0L until 128_000L step 500).toList()
        fun track(id: String, sung: Boolean) = TrackAnalysisV3(
            trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0, gridConfidence = .95f, beatsMs = beats,
            downbeatsMs = beats.filter { it % 2_000 == 0L },
            keyCamelot = "8A", keyConfidence = .9f,
            energyCurve = List(128) { .7f },
            vocalPresence50fps = List(6400) { i -> if (sung && i * 20L in 75_000L..76_000L) .6f else 0f },
            structure = SongStructureV3(),
        )
        return PlannerRequest(1, track("a", sungOut), track("b", false), djLevel = DjLevel.CLUB,
            positionMs = 20_000, mixEnergy = 50, preferNoStemVariant = true)
    }

    private fun echoEntry(id: String, overlapMs: Long, total: Double) =
        entry(id, overlapMs = overlapMs, total = total, technique = DjTechnique.DUB_ECHO_FREEZE,
            recipeId = "C2", nativeDrop = true, exitMs = 60_000, entryMs = 0, swapMs = 8_000,
            recipeParams = mapOf("clubEngine" to 1.0))

    private fun request(): PlannerRequest {
        val beats = (0L until 128_000L step 500).toList()
        fun track(id: String) = TrackAnalysisV3(
            trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0, gridConfidence = .95f, beatsMs = beats,
            downbeatsMs = beats.filter { it % 2_000 == 0L },
            keyCamelot = "8A", keyConfidence = .9f,
            energyCurve = List(128) { .7f }, vocalPresence50fps = List(6400) { 0f },
            structure = SongStructureV3(),
        )
        return PlannerRequest(
            1, track("a"), track("b"), djLevel = DjLevel.CLUB, positionMs = 0,
            mixEnergy = 50, preferNoStemVariant = true,
        )
    }

    private fun married(id: String, tease: Int, carry: Int, overlapMs: Long, total: Double) =
        entry(id, overlapMs = overlapMs, total = total,
            craft = CraftBlend(CraftMove.MARRIED, tease, carry),
            parts = mapOf("bothAudibleBars" to (tease + carry).toDouble(),
                "beforeBars" to tease.toDouble(), "afterBars" to carry.toDouble(),
                "incomingLandingFit" to 1.0))

    private fun entry(
        id: String,
        overlapMs: Long,
        total: Double,
        craft: CraftBlend? = null,
        parts: Map<String, Double> = emptyMap(),
        outgoingLoopStartSec: Double? = null,
        technique: DjTechnique = DjTechnique.PHRASE_BLEND,
        recipeId: String = "S2",
        beatMatched: Boolean = true,
        longSweep: Boolean = false,
        nativeDrop: Boolean = false,
        exitMs: Long = 200_000,
        entryMs: Long = 10_000,
        swapMs: Long = 20_000,
        recipeParams: Map<String, Double> = emptyMap(),
    ): Pair<TransitionPlanV1, MaestroJointRanker.CandidateScore> {
        val allParts = mapOf(
            "simulatedEnergyCost" to 0.0, "dualVocalCost" to 0.0, "inLandsOnBar" to 1.0,
            "beforeBars" to 4.0, "afterBars" to 4.0, "incomingLandingFit" to 1.0,
            "bothAudibleBars" to 12.0, "defaultLongBlend" to 0.0, "stitch" to 0.0,
        ) + parts
        val plan = TransitionPlanV1(
            planId = id, generation = 1, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exitMs, frozenEntryMs = entryMs,
            swapDownbeatMs = exitMs + swapMs, overlapDurationMs = overlapMs, barDurationMs = 2_000,
            recipeId = recipeId, recipeName = recipeId, recipeParams = recipeParams,
            choreography = Vc108Choreography(technique, beatMatched = beatMatched, longSweep = longSweep,
                nativeDrop = nativeDrop, outgoingLoopStartSec = outgoingLoopStartSec, craft = craft),
        )
        return plan to MaestroJointRanker.CandidateScore(total = total, fit = total, parts = allParts)
    }
}
