package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedMixEnergyTest {
    private val energies = listOf(0, 25, 50, 75, 100)
    private val catalog = BuiltInRecipeCatalog.entries

    @Test
    fun creativeDepthIsContinuousAcrossEnergyThresholdsAndQuietAtBothBoundaries() {
        val base = request()
        val template = ClubEnginePlanner.generateCandidates(base, catalog).candidates.first()
        for ((technique, kind, threshold) in listOf(
            Triple(DjTechnique.LOOP_EXTEND_RIDE, EnvelopeKind.FLANGER_WET, 0),
            Triple(DjTechnique.MUFFLE_FILTER_OPEN, EnvelopeKind.PHASER_WET, 0),
            Triple(DjTechnique.STEM_MASHUP_VOCAL_OVER, EnvelopeKind.PUMP_DEPTH, 55),
            Triple(DjTechnique.DOUBLE_DROP, EnvelopeKind.GATE_DEPTH, 70),
        )) {
            val peaks = (0..100).map { energy ->
                val move = Vc108Choreography(technique)
                val curves = ClubEngineCurves(template.copy(mixEnergy = energy, choreography = move), move)
                val lane = curves.creativeFxLanes().singleOrNull { it.kind == kind }
                lane?.let {
                    assertEquals(0f, it.values.first())
                    assertEquals(0f, it.values.last())
                    if (kind == EnvelopeKind.GATE_DEPTH) assertTrue(it.timesSec.last() < curves.strike)
                    else assertTrue(it.timesSec.last() > curves.strike && it.timesSec.last() <= curves.release)
                }
                lane?.values?.max() ?: 0f
            }
            assertTrue(peaks.take(threshold + 1).all { it == 0f })
            assertTrue(peaks.zipWithNext().all { (a, b) -> b >= a && b - a < .03f })
            assertTrue(peaks.last() > .30f)
        }
    }

    @Test
    fun shortInstrumentalCapturesKeepVocalGridSectionAndSeamGuards() {
        val clean = track("short", 192_000)
        for (bars in listOf(4, 2, 1)) {
            val start = 16_000L
            val end = start + bars * 2_000L
            val limited = clean.copy(structure = SongStructureV3(
                phrases = listOf(PhraseBoundaryV3(start, 8)),
                sections = listOf(StructureSectionV3(start, end, type = SectionType.INSTRUMENTAL,
                    energy = .7f, loopable = true))))
            val bed = assertNotNull(AutoOutroExtender.capture(limited, start, end))
            assertEquals(bars * 4, bed.beats)
            assertEquals(start, bed.startMs)
            assertEquals(end, bed.endMs)
            assertNotNull(AutoIntroTeaser.capture(limited, start, end))
            for (unsafe in listOf(limited.copy(gridConfidence = .64f),
                limited.copy(vocalPresence50fps = List(11_000) { .9f }),
                limited.copy(structure = limited.structure!!.copy(sections = listOf(
                    StructureSectionV3(start, end, type = SectionType.BUILD, energy = .7f, loopable = true)))))) {
                assertNull(AutoOutroExtender.capture(unsafe, start, end))
                assertNull(AutoIntroTeaser.capture(unsafe, start, end))
            }
        }
    }

    @Test
    fun qualificationAndTempoPolicyDoNotDependOnEnergyOrLegacyLevel() {
        val base = verifiedRequest()
        val control = ClubEnginePlanner.generateCandidates(base, catalog).candidates
        assertTrue(control.mapNotNull { it.choreography?.technique }.toSet().containsAll(setOf(
            DjTechnique.PHRASE_BLEND, DjTechnique.DOUBLE_DROP, DjTechnique.HOOK_INTERPOLATION_TEASE,
        )))
        for (energy in energies) {
            val input = base.copy(mixEnergy = energy, djLevel = DjLevel.FESTIVAL)
            val pool = ClubEnginePlanner.generateCandidates(input, catalog).candidates
            assertEquals(control, pool.map { it.copy(mixEnergy = 0, djLevel = DjLevel.SUBTLE) })
            val qualified = MaestroJointRanker.rank(input, pool, Int.MAX_VALUE)
            // Ranking retains one variant per history signature; distinct riser/bass
            // variants may exchange rank as depth changes without changing eligibility.
            assertEquals(MaestroJointRanker.rank(base, control, Int.MAX_VALUE)
                .map { it.choreography?.technique?.signatureMove }.toSet(),
                qualified.map { it.choreography?.technique?.signatureMove }.toSet())
            assertTrue(qualified.all { it.mixEnergy == energy && it.djLevel == legacyLevelForEnergy(energy) })
            assertTrue(qualified.none { it.placementReasons.any { reason -> reason.startsWith("Degraded from") } })
        }
        for (level in DjLevel.entries) {
            assertNotNull(TempoBridgePlanner.sharedGlide(120.0, 134.4, level))
            assertNotNull(TempoBridgePlanner.sharedGlide(120.0, 67.2, level))
            assertNotNull(TempoBridgePlanner.sharedGlide(120.0, 135.0, level))
            assertNull(TempoBridgePlanner.sharedGlide(120.0, 141.0, level))
        }
        assertEquals(0, base.copy(mixEnergy = -1).mixEnergy)
        assertEquals(100, base.copy(mixEnergy = 101).mixEnergy)
    }

    @Test
    fun styleTiltsContinuouslyWithoutSpendingBlendSlotsOnTrickCooldown() {
        val smooth = DjTechnique.PHRASE_BLEND
        val peak = DjTechnique.DOUBLE_DROP
        val tilts = energies.map { MaestroJointRanker.styleTilt(it, peak, true) - MaestroJointRanker.styleTilt(it, smooth, true) }
        assertTrue(tilts.zipWithNext().all { (previous, next) -> previous < next })
        assertTrue(tilts.first() < 0.0 && tilts.last() > 0.0)
        assertEquals(0.0, MaestroJointRanker.styleTilt(100, peak, false))
        // The long blend is the floor: it stays a positive choice at every energy.
        assertTrue(energies.all { MaestroJointRanker.styleTilt(it, smooth, false) > 0.0 })
        val base = verifiedRequest()
        val candidates = ClubEnginePlanner.generateCandidates(base, catalog).candidates
        val plans = listOf(
            assertNotNull(candidates.firstOrNull { it.choreography?.technique == smooth }),
            assertNotNull(candidates.firstOrNull { it.choreography?.technique == peak }),
        )
        // Production path: rankWithEvidence + craftOrder, spaced history. In this flat-energy
        // fixture the envelope simulation caps the stamped double drop's acoustic score for
        // its designed ride/air shape, so the clean sixteen-bar phrase blend stays best and
        // is not replaceable; on real analyses the double drop is best ordinary and wins.
        // The tilt crossover itself is pinned above and below.
        val winners = energies.map {
            MaestroJointRanker.rankWithEvidence(base.copy(mixEnergy = it, transitionsSinceLastAbrupt = 99), plans, 1)
                ?.plans?.singleOrNull()?.choreography?.technique
        }
        assertEquals(smooth, winners.first())
        assertEquals(smooth, winners.last())
        for (energy in energies) {
            val input = base.copy(mixEnergy = energy, recentTechniques = listOf(peak, smooth, smooth, smooth))
            assertEquals(setOf(peak), AcousticMixVerifier.recentSignatures(input))
            assertEquals(smooth, MaestroJointRanker.rank(input, plans, 1).single().choreography?.technique)
        }
    }

    @Test
    fun universalBansAndMeasuredClippingAreIndependentOfEnergy() {
        val base = request()
        val clashing = base.inTrack.copy(keyCamelot = "9B")
        val clipped = AcousticProbeProvider { input, plan ->
            val probe = EnvelopeAcousticProbeProvider.probe(input, plan)
            probe.copy(windows = probe.windows.map { it.copy(truePeakDbtp = 0.0) }, source = AcousticProbeSource.CUSTOM)
        }
        for (energy in energies) {
            val level = legacyLevelForEnergy(energy)
            for (recipe in listOf("F2", "F7", "F9")) {
                assertNotNull(ForbiddenFxGuard.modeRefusal(level, recipe), recipe)
            }
            assertNull(ForbiddenFxGuard.modeRefusal(level, "C2"))
            assertNull(ForbiddenFxGuard.modeRefusal(level, "S1"))
            for (floor in listOf(DjTechnique.PHRASE_BLEND, DjTechnique.CLEAN_PHRASE_HANDOVER, DjTechnique.BREATH_CROSSFADE)) {
                assertNull(ForbiddenFxGuard.modeRefusal(level, floor.trueDjRecipeId))
            }
            val input = base.copy(mixEnergy = energy, inTrack = clashing)
            val layered = ClubEnginePlanner.generateCandidates(input, catalog).candidates.filter {
                it.choreography?.technique in setOf(DjTechnique.PHRASE_BLEND, DjTechnique.DOUBLE_DROP, DjTechnique.HOOK_INTERPOLATION_TEASE)
            }
            assertTrue(layered.isNotEmpty())
            assertTrue(layered.all { it.choreography?.melodySwap == true &&
                it.outgoingPitchSemitones == 0 && it.incomingPitchSemitones == 0 })
            assertNull(PairPlanner.planPortfolio(base.copy(mixEnergy = energy, acousticProbeProvider = clipped)).winner)
        }
    }

    @Test
    fun doubleDropSolvesBothArrivalsAtStrikeAndRollRequiresAnExecutableWindow() {
        val base = verifiedRequest()
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(base, catalog).candidates.firstOrNull {
            it.choreography?.technique == DjTechnique.DOUBLE_DROP
        })
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        assertEquals(192_000L, plan.outgoingAt(strike))
        assertEquals(32_000L, plan.incomingAt(strike))
        assertTrue(plan.incomingAt(strike - 1000) < 32_000L)
        val hook = assertNotNull(ClubEnginePlanner.generateCandidates(base, catalog).candidates.firstOrNull {
            it.choreography?.technique == DjTechnique.HOOK_INTERPOLATION_TEASE
        })
        val hookMove = assertNotNull(hook.choreography)
        assertNotNull(hookMove.incomingLoopStartSec)
        assertEquals((hook.swapDownbeatMs - hook.frozenExitMs) / 1000.0, hookMove.incomingLoopReleaseMixSec)
        val vocalOut = base.outTrack.copy(vocalPresence50fps = List(11_000) { .9f })
        assertTrue(ClubEnginePlanner.generateCandidates(base.copy(outTrack = vocalOut), catalog).candidates.none {
            it.choreography?.technique == DjTechnique.LOOP_ROLL_DROP_SLAM
        })
    }

    private fun request() = PlannerRequest(1, track("a", 192_000L), track("b", 32_000L),
        djLevel = DjLevel.SUBTLE, positionMs = 20_000, preferNoStemVariant = true)

    /** The same pair with stored, breakdown-backed drops both sides (true double drop reach). */
    private fun verifiedRequest(): PlannerRequest {
        fun craft(arrival: Long) = com.music.bitchord.djmix.core.contracts.CraftFeaturesV1(
            barStartMs = (0 until 110).map { it * 2_000L }, endMs = 220_000L,
            phraseOffset = 0, phraseOffset8 = 0, phraseConfidence = 1f,
            subDb = List(110) { bar ->
                val at = (arrival / 2_000).toInt()
                when {
                    bar in (at - 4) until at -> -35f
                    bar in at until at + 4 -> -10f
                    else -> -20f
                }
            }, lowMidDb = List(110) { -20f }, midDb = List(110) { -20f },
            highDb = List(110) { -24f }, rmsDb = List(110) { -14f }, onsetRate = List(110) { 4f },
            vocal = List(110) { 0f }, payoff = List(110) { 0f }, coreRmsDb = -14f,
            payoffs = listOf(com.music.bitchord.djmix.core.contracts.PayoffBar(
                bar = (arrival / 2_000).toInt(), timeMs = arrival,
                kind = com.music.bitchord.djmix.core.contracts.PayoffKind.DROP,
                score = .8f, subRiseDb = 20f, buildTension = .8f)),
        )
        val req = request()
        return req.copy(outTrack = req.outTrack.copy(craft = craft(192_000L)),
            inTrack = req.inTrack.copy(craft = craft(32_000L)))
    }

    private fun track(id: String, arrival: Long): TrackAnalysisV3 {
        val duration = 220_000L
        val beats = (0L..duration step 500).toList()
        val downbeats = (0L..duration step 2_000).toList()
        val buildStart = arrival - 16_000
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats, audibleEndMs = duration,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f }, keyCamelot = "8A", keyConfidence = .95f,
            energyCurve = List(128) { .75f },
            structure = SongStructureV3(
                phrases = downbeats.filterIndexed { index, _ -> index % 4 == 0 }.map { PhraseBoundaryV3(it, (it / 2000).toInt()) },
                sections = listOf(
                    StructureSectionV3(0, buildStart, type = SectionType.INSTRUMENTAL, energy = .70f, loopable = true),
                    StructureSectionV3(buildStart, arrival, type = SectionType.BUILD, energy = .65f),
                    StructureSectionV3(arrival, duration, type = SectionType.CHORUS, energy = .94f),
                ),
            ),
        )
    }
}
