package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * vc104 Stage 2 acceptance contracts:
 *  - Law 2 earned-payoff exit economy (Tier-1 late outro vs Tier-2 showpiece band),
 *  - Law 3 festival/club audacity (S5/S4/C2 bans, BALLAD ±6% blend preservation),
 *  - EXIT_MID_VOCAL stem mitigation and vocal-over-instrumental pocket,
 *  - Law 4 buildup-to-buildup momentum lock.
 */
class Vc104ExitEconomyAndFestivalTest {

    private val barMs = 2_000L

    private fun track(
        id: String,
        bpm: Double = 120.0,
        durationMs: Long = 240_000L,
        audibleEndMs: Long = durationMs,
        gridConf: Float = 0.9f,
        key: String = "8A",
        vocal: Float = 0.05f,
        vocalFrames: List<Float>? = null,
        energyCurve: List<Float>? = null,
        sections: List<StructureSectionV3>? = null,
        drops: List<DropEventV3> = emptyList(),
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).toLong().coerceAtLeast(200L)
        val bar = beatMs * 4L
        // Default arc preserves the 240 s INTRO/CHORUS/OUTRO shape, but clamps the boundaries
        // to [durationMs] so short (80 s) fixtures stay valid (a section may not precede its
        // own start).
        val resolved = sections ?: buildList {
            val introEnd = minOf(durationMs, 32_000L)
            val chorusEnd = minOf(durationMs, 160_000L)
            add(StructureSectionV3(0L, introEnd, type = SectionType.INTRO, energy = 0.6f))
            if (chorusEnd > introEnd) {
                add(StructureSectionV3(introEnd, chorusEnd, type = SectionType.CHORUS, energy = 0.8f))
            }
            if (durationMs > chorusEnd) {
                add(StructureSectionV3(chorusEnd, durationMs, type = SectionType.OUTRO, energy = 0.6f))
            }
        }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = gridConf,
            beatsMs = (0L until durationMs step beatMs).toList(),
            downbeatsMs = (0L until durationMs step bar).toList(),
            keyCamelot = key, keyConfidence = 0.85f,
            vocalPresence50fps = vocalFrames ?: List((durationMs / 20L).toInt()) { vocal },
            energyCurve = energyCurve ?: List(240) { 0.7f },
            structure = SongStructureV3(
                sections = resolved,
                phrases = (0L until durationMs step bar * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) },
                drops = drops,
            ),
            silentIntroEndMs = 0L, audibleEndMs = audibleEndMs,
        )
    }

    private fun request(
        out: TrackAnalysisV3,
        inn: TrackAnalysisV3,
        level: DjLevel = DjLevel.CLUB,
        noStem: Boolean = true,
        outGenus: String? = null,
        inGenus: String? = null,
    ) = PlannerRequest(
        generation = 1L, outTrack = out, inTrack = inn, djLevel = level, positionMs = 0L,
        preferNoStemVariant = noStem, outGenus = outGenus, inGenus = inGenus,
    )

    private fun recipe(id: String): RecipeCatalogEntry =
        checkNotNull(BuiltInRecipeCatalog.byId(id)) { "missing recipe $id" }

    private fun harmony(out: TrackAnalysisV3, inn: TrackAnalysisV3): Double =
        CamelotKey.compatibilityScore(out.keyCamelot, inn.keyCamelot, out.keyConfidence, inn.keyConfidence)

    private fun plan(outcome: MixOutcome<TransitionPlanV1>): TransitionPlanV1 =
        (outcome as? MixOutcome.Ok<TransitionPlanV1>)?.value ?: error("Expected Ok, got $outcome")

    private fun candidate(
        exitMs: Long,
        entryMs: Long = 0L,
        swapMs: Long = exitMs + 2L * barMs,
        overlapBars: Int = 8,
        geometry: TransitionGeometry = TransitionGeometry.BRIDGE,
        bars: Long = barMs,
        entryTag: String = "",
    ) = TransitionCandidate(
        exitMs = exitMs, entryMs = entryMs, swapMs = swapMs, overlapBars = overlapBars,
        overlapDurationMs = overlapBars * bars, barDurationMs = bars, geometry = geometry,
        entryReasonTag = entryTag,
    )

    // ---- EngineVersion (Law 3 stretch caps) ---------------------------------------------------

    @Test
    fun djLevelStretchCapsMatchLaw3() {
        assertEquals(0.04, DjLevel.SUBTLE.maxStretch)
        assertEquals(0.09, DjLevel.CLUB.maxStretch)
        assertEquals(0.12, DjLevel.FESTIVAL.maxStretch)
    }

    // ---- Law 2 Tier-1 / Tier-2 ----------------------------------------------------------------

    @Test
    fun tier1FloorUsesFinalChorusLateOutroAndEarlyOutroGrace() {
        val earlyOutro = track(
            "early-outro", durationMs = 200_000L,
            sections = listOf(
                StructureSectionV3(0L, 140_000L, type = SectionType.CHORUS),
                StructureSectionV3(140_000L, 200_000L, type = SectionType.OUTRO),
            ),
        )
        // 0.80 * 199_940 = 159_952, but the real outro starts at 140_000 after a complete
        // final chorus: the natural Tier-1 floor is the outro start.
        assertEquals(140_000L, PlacementEvaluator.routineTier1FloorMs(earlyOutro))

        val lateOutro = track(
            "late-outro", durationMs = 200_000L,
            sections = listOf(
                StructureSectionV3(0L, 140_000L, type = SectionType.CHORUS),
                StructureSectionV3(140_000L, 180_000L, type = SectionType.VERSE),
                StructureSectionV3(180_000L, 200_000L, type = SectionType.OUTRO),
            ),
        )
        assertEquals(159_952L, PlacementEvaluator.routineTier1FloorMs(lateOutro))

        val shortTrack = track("short", durationMs = 80_000L)
        assertEquals(0L, PlacementEvaluator.routineTier1FloorMs(shortTrack), "short tracks keep softer floors")
    }

    @Test
    fun routineBlendIsStructurallyForbiddenInTheEarnedPayoffBand() {
        val out = track(
            "routine-out", durationMs = 240_000L,
            sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.6f),
                StructureSectionV3(32_000L, 176_000L, type = SectionType.VERSE, energy = 0.7f),
                StructureSectionV3(176_000L, 240_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val inn = track("routine-in", durationMs = 240_000L)
        val req = request(out, inn)
        val s2 = recipe("S2")
        val tempo = TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm)

        // Tier-1 floor = 0.80 * 239_940 = 191_952; the band is [155_961, 191_952).
        val band = candidate(exitMs = 182_000L, swapMs = 190_000L)
        val bandVerdict = PlacementEvaluator.evaluate(req, band, s2, tempo, 1.0)
        val rejected = assertIs<PlacementVerdict.Rejected>(bandVerdict, "routine S2 must not exit in the band")
        assertEquals(RefusalReason.NO_ELIGIBLE_BOUNDARY, rejected.reason)
        assertTrue("earned-payoff band" in rejected.detail, rejected.detail)

        // The late outro exit (>= 0.80) is Tier 1 and accepted.
        val late = candidate(exitMs = 192_000L, swapMs = 200_000L)
        assertIs<PlacementVerdict.Accepted>(PlacementEvaluator.evaluate(req, late, s2, tempo, 1.0))
    }

    @Test
    fun tier2ShowpieceUnlocksTheBandOnlyOnALandmarkWithSTierSynergy() {
        val out = track(
            "show-out", durationMs = 240_000L,
            sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.6f),
                StructureSectionV3(32_000L, 160_000L, type = SectionType.VERSE, energy = 0.7f),
                StructureSectionV3(160_000L, 184_000L, type = SectionType.CHORUS, energy = 0.85f),
                StructureSectionV3(184_000L, 200_000L, type = SectionType.VERSE, energy = 0.6f),
                StructureSectionV3(200_000L, 240_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val inn = track("show-in", durationMs = 240_000L)
        val f3 = recipe("F3")
        val tempo = TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm)

        // Band = [155_961, 191_952). 184_000 is the CHORUS end, a verified peak landmark.
        val onLandmark = candidate(exitMs = 184_000L, swapMs = 192_000L)
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(request(out, inn, noStem = false), onLandmark, f3, tempo, 1.0),
        )

        // Same exit positions but mid-VERSE (no verified landmark) must stay refused.
        val offLandmark = candidate(exitMs = 184_000L, swapMs = 192_000L)
        val offOut = track(
            "show-out-off", durationMs = 240_000L,
            sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.6f),
                StructureSectionV3(32_000L, 200_000L, type = SectionType.VERSE, energy = 0.7f),
                StructureSectionV3(200_000L, 240_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val offVerdict = PlacementEvaluator.evaluate(
            request(offOut, inn, noStem = false), offLandmark, f3, tempo, 1.0,
        )
        val offRejected = assertIs<PlacementVerdict.Rejected>(offVerdict)
        assertTrue("earned-payoff band" in offRejected.detail, offRejected.detail)

        // A key-clashed overlap (effective harmony 0.25) fails the S-tier synergy gate.
        val clashedIn = inn.copy(keyCamelot = "3B")
        assertEquals(0.25, harmony(out, clashedIn))
        val clashVerdict = PlacementEvaluator.evaluate(
            request(out, clashedIn, noStem = false), onLandmark, f3, tempo, harmony(out, clashedIn),
        )
        val clashRejected = assertIs<PlacementVerdict.Rejected>(clashVerdict)
        assertTrue("earned-payoff band" in clashRejected.detail, clashRejected.detail)
    }

    @Test
    fun tier2MarginSuppressesAnEarlyExitThatDoesNotDecisivelyBeatLateOutro() {
        val recipe = recipe("S2")
        val dummy = candidate(exitMs = 192_000L)
        fun eval(exitMs: Long, band: Boolean, score: Double) = PairPlanner.EvaluatedRecipeCandidate(
            recipe = recipe,
            candidate = candidate(exitMs = exitMs),
            totalScore = score,
            tasteAdjustment = 0.0,
            placementReasons = emptyList(),
            summaryReason = "S2",
            inEarnedPayoffBand = band,
        )
        val early = eval(182_000L, band = true, score = 2.0)
        val late = eval(192_000L, band = false, score = 1.8)
        // 2.0 < 1.8 + 0.30: the early exit is suppressed in favour of the late outro.
        assertEquals(late, PairPlanner.applyEarnedPayoffMargin(early, late))
        // A decisive payoff (>= +0.30) keeps the earned early exit.
        val decisive = early.copy(totalScore = 2.2)
        assertEquals(decisive, PairPlanner.applyEarnedPayoffMargin(decisive, late))
        // No late-outro candidate to beat: the earned exit stands.
        assertEquals(early, PairPlanner.applyEarnedPayoffMargin(early, null))
        assertEquals(late, PairPlanner.applyEarnedPayoffMargin(late, early))
        assertTrue(dummy.barDurationMs > 0L)
    }

    @Test
    fun planNeverSelectsARoutineBandExitWhenALateExitExists() {
        val out = track(
            "plan-band-out", durationMs = 240_000L,
            sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.6f),
                StructureSectionV3(32_000L, 176_000L, type = SectionType.VERSE, energy = 0.7f),
                StructureSectionV3(176_000L, 240_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val inn = track("plan-band-in", durationMs = 240_000L)
        val result = plan(PairPlanner.plan(request(out, inn), listOf(recipe("S2"))))
        assertEquals("S2", result.recipeId)
        assertTrue(
            result.frozenExitMs >= PlacementEvaluator.routineTier1FloorMs(out),
            "routine exit ${result.frozenExitMs}ms must clear the Tier-1 floor",
        )
    }

    // ---- Law 3 festival / club audacity -------------------------------------------------------

    @Test
    fun festivalHardBansS5S4AndUnbeatmatchedC2() {
        val out = track("fest-out")
        val inn = track("fest-in")

        for (id in listOf("S5", "S4", "C2")) {
            val outcome = PairPlanner.plan(request(out, inn, DjLevel.FESTIVAL), listOf(recipe(id)))
            // Never a Festival-labelled fade. The ladder may still hand back a plan planned at (and labelled) a
            // lower level, which says so; otherwise the request is refused as before.
            assertRefusedOrDegraded(outcome, DjLevel.FESTIVAL, "$id on a beatmatchable FESTIVAL pair")
            if (outcome is MixOutcome.Refused) assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, outcome.reason)
        }

        val sculpted = plan(PairPlanner.plan(request(out, inn, DjLevel.FESTIVAL), listOf(recipe("S2"))))
        // S2 is legal at Festival as a sculpted bass swap or as the beat-matched phrase blend, never as a plain fade.
        assertTrue(sculpted.choreography?.technique in setOf(DjTechnique.LR4_BASS_SWAP, DjTechnique.MUFFLE_FILTER_OPEN,
            DjTechnique.PHRASE_BLEND))
        assertTrue(sculpted.choreography?.technique != DjTechnique.PHRASE_BLEND || sculpted.choreography?.beatMatched == true)

        // Low grid confidence cannot unlock a passive Festival fallback.
        val ambient = PairPlanner.plan(
            request(track("amb-out", gridConf = 0.25f), track("amb-in", gridConf = 0.25f), DjLevel.FESTIVAL),
            listOf(recipe("S5")),
        )
        assertRefusedOrDegraded(ambient, DjLevel.FESTIVAL, "S5 on a low-grid FESTIVAL pair")
    }

    @Test
    fun festivalUnstretchablePairUsesBoldLoopSlam() {
        val out = track("gap-out", bpm = 117.647, durationMs = 240_000L)
        val inn = track("gap-in", bpm = 153.846, durationMs = 240_000L)
        val chosen = plan(
            PairPlanner.plan(
                request(out, inn, DjLevel.FESTIVAL),
                listOf(recipe("S5"), recipe("S4"), recipe("C2"), recipe("F11")),
            ),
        )
        assertEquals("F11", chosen.recipeId)
    }

    @Test
    fun balladWithinSixPercentKeepsANaturalBlendNeverAFade() {
        val out = track("ballad-out", bpm = 120.0)
        val inn = track("ballad-in", bpm = 123.0)
        val req = request(out, inn, DjLevel.CLUB, outGenus = "BALLAD", inGenus = "POP")
        val chosen = plan(
            PairPlanner.plan(req, listOf(recipe("S5"), recipe("S4"), recipe("C2"), recipe("S2"), recipe("S1"))),
        )
        assertTrue(chosen.recipeId in setOf("S1", "S2"), "±3% ballad must take a clean blend, got ${chosen.recipeId}")
        assertTrue(recipe(chosen.recipeId).requiresBeatMatch)

        // The fade itself is refused for the same close-tempo ballad pair.
        val onlyFade = PairPlanner.plan(
            request(out, inn, DjLevel.FESTIVAL, outGenus = "BALLAD", inGenus = "POP"),
            listOf(recipe("S5")),
        )
        assertRefusedOrDegraded(onlyFade, DjLevel.FESTIVAL, "S5 on a close-tempo FESTIVAL ballad")
    }

    // ---- EXIT_MID_VOCAL stem mitigation & vocal pocket ----------------------------------------

    @Test
    fun stemActiveF1LoopCarryAndC5AreNotRefusedForVocalExit() {
        val out = track(
            "stem-voc-out", durationMs = 80_000L, vocal = 0.9f,
            sections = listOf(
                StructureSectionV3(0L, 64_000L, type = SectionType.CHORUS, energy = 0.8f),
                StructureSectionV3(64_000L, 80_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val inn = track("stem-voc-in", durationMs = 80_000L, vocal = 0.9f)
        val stemReq = request(out, inn, DjLevel.FESTIVAL, noStem = false)
        val tempo = TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm)

        // F1 (stem-active: incoming lead muted until SWAP, outgoing gain cuts on swap).
        val f1 = candidate(exitMs = 60_000L, swapMs = 74_000L, geometry = TransitionGeometry.STRAIGHT)
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(stemReq, f1, recipe("F1"), tempo, 1.0),
        )

        // F_LOOP_CARRY strips the OUT vocal stem.
        val loopCarry = candidate(exitMs = 60_000L, swapMs = 68_000L, geometry = TransitionGeometry.LOOP)
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(stemReq, loopCarry, recipe("F_LOOP_CARRY"), tempo, 1.0),
        )

        // C5 strips the OUT vocal stem.
        val c5 = candidate(exitMs = 70_000L, swapMs = 74_000L, overlapBars = 4, geometry = TransitionGeometry.LOOP)
        assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(stemReq, c5, recipe("C5"), tempo, 1.0),
        )

        // The dry F1 variant keeps the vc103 Golden Rule: a 14 s unmitigated dual-lead bed
        // still refuses EXIT_MID_VOCAL.
        val dryReq = request(out, inn, DjLevel.FESTIVAL, noStem = true)
        val dryVerdict = PlacementEvaluator.evaluate(dryReq, f1, recipe("F1"), tempo, 1.0)
        val dryRejected = assertIs<PlacementVerdict.Rejected>(dryVerdict)
        assertEquals(RefusalReason.EXIT_MID_VOCAL, dryRejected.reason)
    }

    @Test
    fun vocalOverInstrumentalPocketNeverHardRejectsExitMidVocal() {
        val out = track(
            "pocket-out", durationMs = 80_000L, vocal = 0.9f,
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.4f),
                StructureSectionV3(16_000L, 48_000L, type = SectionType.VERSE, energy = 0.6f),
                StructureSectionV3(48_000L, 64_000L, type = SectionType.HOOK, energy = 0.7f),
                StructureSectionV3(64_000L, 80_000L, type = SectionType.VERSE, energy = 0.5f),
            ),
        )
        // Track B's opening overlap is vocal-free (0.30) then a lead enters.
        val pocketVocal = List(4_000) { i -> if (i * 20L < 4_000L) 0.30f else 0.90f }
        val innPocket = track("pocket-in", durationMs = 80_000L, vocalFrames = pocketVocal)
        val candidate = candidate(exitMs = 48_000L, swapMs = 52_000L, overlapBars = 4)

        val verdict = PlacementEvaluator.evaluate(
            request(out, innPocket, DjLevel.CLUB), candidate, recipe("S2"),
            TrackSignalOps.tempoDeltaPct(out.bpm, innPocket.bpm), 1.0,
        )
        val accepted = assertIs<PlacementVerdict.Accepted>(verdict, "vocal-over-instrumental pocket must be accepted")
        assertTrue(
            "solo outgoing vocal over incoming instrumental" in accepted.reasons,
            accepted.reasons.toString(),
        )

        // A wall-to-wall incoming lead is still a real clash.
        val innLead = track("pocket-lead", durationMs = 80_000L, vocal = 0.9f)
        val clashVerdict = PlacementEvaluator.evaluate(
            request(out, innLead, DjLevel.CLUB), candidate, recipe("S2"),
            TrackSignalOps.tempoDeltaPct(out.bpm, innLead.bpm), 1.0,
        )
        val rejected = assertIs<PlacementVerdict.Rejected>(clashVerdict)
        assertEquals(RefusalReason.EXIT_MID_VOCAL, rejected.reason)
    }

    // ---- Law 4 buildup-to-buildup momentum lock -----------------------------------------------

    @Test
    fun buildupExitLandingOnMellowIntroPaysTheCliffPenalty() {
        val out = track(
            "cliff-out", durationMs = 180_000L,
            energyCurve = List(180) { 0.80f },
            sections = listOf(
                StructureSectionV3(0L, 140_000L, type = SectionType.VERSE, energy = 0.8f),
                StructureSectionV3(140_000L, 148_000L, type = SectionType.BUILD, energy = 0.85f),
                StructureSectionV3(148_000L, 180_000L, type = SectionType.OUTRO, energy = 0.8f),
            ),
        )
        val inn = track(
            "cliff-in", durationMs = 180_000L,
            energyCurve = List(180) { t -> if (t < 8) 0.20f else if (t < 24) 0.50f else if (t < 32) 0.70f else 0.90f },
            sections = listOf(
                StructureSectionV3(0L, 8_000L, type = SectionType.INTRO, energy = 0.2f),
                StructureSectionV3(8_000L, 24_000L, type = SectionType.VERSE, energy = 0.5f),
                StructureSectionV3(24_000L, 32_000L, type = SectionType.BUILD, energy = 0.7f),
                StructureSectionV3(32_000L, 140_000L, type = SectionType.CHORUS, energy = 0.9f),
                StructureSectionV3(140_000L, 180_000L, type = SectionType.OUTRO, energy = 0.9f),
            ),
        )
        val req = request(out, inn, DjLevel.CLUB)
        val intoIntro = candidate(
            exitMs = 148_000L, entryMs = 0L, swapMs = 156_000L,
            entryTag = "Entry at intro bar 1",
        )
        val verdict = PlacementEvaluator.evaluate(
            req, intoIntro, recipe("S2"), TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm), 1.0,
        )
        val accepted = assertIs<PlacementVerdict.Accepted>(verdict)
        assertTrue("mellow-intro cliff penalty" in accepted.reasons, accepted.reasons.toString())
        assertTrue(accepted.components.energyScore <= -0.6, "energyScore=${accepted.components.energyScore}")
    }

    @Test
    fun landingOnIncomingBuildupEarnsTheLockAndPaysNoIntroTax() {
        val out = track(
            "lock-out", durationMs = 180_000L,
            energyCurve = List(180) { 0.80f },
            sections = listOf(
                StructureSectionV3(0L, 140_000L, type = SectionType.VERSE, energy = 0.8f),
                StructureSectionV3(140_000L, 148_000L, type = SectionType.BUILD, energy = 0.85f),
                StructureSectionV3(148_000L, 180_000L, type = SectionType.OUTRO, energy = 0.8f),
            ),
        )
        val inn = track(
            "lock-in", durationMs = 180_000L,
            energyCurve = List(180) { t -> if (t < 8) 0.20f else if (t < 24) 0.50f else if (t < 32) 0.70f else 0.90f },
            sections = listOf(
                StructureSectionV3(0L, 8_000L, type = SectionType.INTRO, energy = 0.2f),
                StructureSectionV3(8_000L, 24_000L, type = SectionType.VERSE, energy = 0.5f),
                StructureSectionV3(24_000L, 32_000L, type = SectionType.BUILD, energy = 0.7f),
                StructureSectionV3(32_000L, 140_000L, type = SectionType.CHORUS, energy = 0.9f),
                StructureSectionV3(140_000L, 180_000L, type = SectionType.OUTRO, energy = 0.9f),
            ),
        )
        val req = request(out, inn, DjLevel.CLUB)
        val tempo = TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm)
        val s2 = recipe("S2")

        val locked = candidate(
            exitMs = 148_000L, entryMs = 24_000L, swapMs = 156_000L,
            entryTag = CandidateGenerator.ENTRY_BUILDUP_TAG,
        )
        val lockedVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(req, locked, s2, tempo, 1.0),
        )
        assertTrue("buildup-to-buildup synergy" in lockedVerdict.reasons, lockedVerdict.reasons.toString())

        // The same entry/times with a plain tag pays the verse-skip tax and takes no lock.
        val plain = locked.copy(entryReasonTag = "Entry on phrase downbeat")
        val plainVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(req, plain, s2, tempo, 1.0),
        )
        assertTrue("buildup-to-buildup synergy" !in plainVerdict.reasons, plainVerdict.reasons.toString())
        assertTrue(
            lockedVerdict.components.entryScore >= plainVerdict.components.entryScore + 1.0,
            "locked=${lockedVerdict.components.entryScore} plain=${plainVerdict.components.entryScore}",
        )
    }

    @Test
    fun festivalCondemnsSubtleRecipesEvenUnderHeavyRepeatPenalties() {
        val out = track("condemn-out", bpm = 124.0, energyCurve = List(180) { 0.80f })
        val inn = track("condemn-in", bpm = 126.0, energyCurve = List(180) { 0.80f })
        val heavyHistory = listOf("F1", "F3", "F4", "F8", "F11", "F12", "F_LOOP_CARRY", "C1", "C3", "C4", "C5", "C7")
        for (noStem in listOf(false, true)) {
            val chosen = plan(
                PairPlanner.plan(
                    request(out, inn, DjLevel.FESTIVAL, noStem = noStem).copy(
                        recentRecipeIds = heavyHistory,
                    ),
                ),
            )
            // S1/S3/S4/S5/S6 stay condemned; the one S recipe Festival may play is the beat-matched S2 phrase blend.
            val move = chosen.choreography
            val beatMatchedBlend = chosen.recipeId == "S2" && move?.technique == DjTechnique.PHRASE_BLEND && move.beatMatched
            assertFalse(
                chosen.recipeId.startsWith("S") && !beatMatchedBlend,
                "FESTIVAL (noStem=$noStem) must never pick Subtle ${chosen.recipeId}/${move?.technique} when any F*/C* recipe is feasible",
            )
        }
    }

    @Test
    fun festivalDiversifiesAcrossIdealArchetypesWithNoSingleRecipeMonopoly() {
        val outBase = track("div-out", bpm = 124.0, durationMs = 180_000L, energyCurve = List(180) { 0.80f })
        val inBase = track("div-in", bpm = 124.0, durationMs = 180_000L, energyCurve = List(180) { 0.80f })
        // These ideal archetypes include real vocal/stem moves, so supply stems.
        // Pair 1: Vocal out over instrumental intro -> C3 / F4 / C4 vocal ride
        val vocOut = outBase.copy(vocalPresence50fps = List(9_000) { i -> if (i * 20L in 120_000L..162_000L) 0.85f else 0.05f })
        val instIn = inBase.copy(vocalPresence50fps = List(9_000) { 0.05f })
        val p1 = plan(PairPlanner.plan(request(vocOut, instIn, DjLevel.FESTIVAL, noStem = false)))

        // Pair 2: Key clash high-energy groove -> C1 / F3 / F12
        val clashIn = inBase.copy(keyCamelot = "3B")
        val p2 = plan(PairPlanner.plan(request(outBase, clashIn, DjLevel.FESTIVAL, noStem = false)))

        // Pair 3: Buildup-to-drop -> F1 / C7 / F8
        val buildOut = track(
            "div-build-out",
            bpm = 124.0,
            durationMs = 180_000L,
            energyCurve = List(180) { 0.80f },
            sections = listOf(
                StructureSectionV3(0L, 136_000L, type = SectionType.VERSE, energy = 0.7f),
                StructureSectionV3(136_000L, 144_000L, type = SectionType.BUILD, energy = 0.85f),
                StructureSectionV3(144_000L, 180_000L, type = SectionType.OUTRO, energy = 0.7f),
            ),
        )
        val dropIn = track(
            "div-drop-in",
            bpm = 124.0,
            durationMs = 180_000L,
            energyCurve = List(180) { 0.80f },
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.5f),
                StructureSectionV3(16_000L, 24_000L, type = SectionType.BUILD, energy = 0.78f),
                StructureSectionV3(24_000L, 120_000L, type = SectionType.DROP, energy = 0.92f),
            ),
            drops = listOf(DropEventV3(timeMs = 24_000L, strength = 0.9f)),
        )
        val p3 = plan(PairPlanner.plan(request(buildOut, dropIn, DjLevel.FESTIVAL, noStem = false)))

        val winners = setOf(p1.recipeId, p2.recipeId, p3.recipeId)
        assertTrue(winners.none { it.startsWith("S") }, "No Subtle winner allowed in FESTIVAL: $winners")
        assertTrue(winners.size >= 2, "Expected diverse recipes across distinct musical archetypes, got $winners")
    }
}
