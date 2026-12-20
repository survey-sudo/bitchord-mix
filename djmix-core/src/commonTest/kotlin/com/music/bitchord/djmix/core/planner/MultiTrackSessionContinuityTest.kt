package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TerminalHandoffState
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch 5 P2: planner and multi-track continuity. Every rule under test is a general signal rule (loudness, beat
 * positions, track length); no fixture depends on a song identity.
 */
class MultiTrackSessionContinuityTest {
    // ---- 1. bassAt() past the last detected beat ---------------------------------------------------------------

    @Test fun bassAtPastTheLastBeatFollowsTheFadingLoudnessInsteadOfExtrapolatingTheStaleBass() {
        val beats = (1_000L..100_000L step 500).toList()
        // Loud until 98 s, then 2.8 LU a second down to -53 LUFS: the drums stopped, the tail rings out.
        val curve = List(120) { i -> if (i <= 98) -25f else maxOf(-53f, -25f - 2.8f * (i - 98)) }
        val fading = track("fading", 120.0, durationMs = 121_000L, beats = beats, curve = curve, subBassDb = -24f)
        val last = beats.last()

        // Inside the detected grid, and within one beat of its last beat, nothing changes.
        assertEquals(-24.0, assertNotNull(fading.bassAt(50_000L)), 1e-9)
        assertEquals(-24.0, assertNotNull(fading.bassAt(last)), 1e-9)
        assertEquals(-24.0, assertNotNull(fading.bassAt(last + 400L)), 1e-9)

        // Past it the stale -24 dB must follow the loudness down and never exceed the current LUFS + 6 dB.
        val silentTail = assertNotNull(fading.bassAt(112_000L))
        assertTrue(silentTail <= -47.0, "a -53 LUFS tail must not claim -24 dB sub-bass: $silentTail")
        var previous = assertNotNull(fading.bassAt(last))
        for (ms in last + 600L..last + 12_000L step 500) {
            val bass = assertNotNull(fading.bassAt(ms), "ms=$ms")
            val lufs = assertNotNull(fading.shortTermLufsAt(ms))
            assertTrue(bass <= previous + 1e-9, "bass never rises as the tail falls: $previous -> $bass at $ms")
            assertTrue(bass <= lufs + 6.0 + 1e-9, "bass $bass over the tail's own loudness $lufs at $ms")
            previous = bass
        }

        // A tail that stays as loud as the last beat keeps the last beat's bass (a sustained pad is not silence).
        val sustained = fading.copy(shortTermLufsCurve = List(120) { -25f })
        assertEquals(-24.0, assertNotNull(sustained.bassAt(last + 3_000L)), 1e-9)
    }

    @Test fun bassAtWithoutALoudnessCurveIsUnknownBeyondTwoBeatsAndNothingBeforeTheFirstBeat() {
        val beats = (1_000L..100_000L step 500).toList()
        val bare = track("bare", 120.0, durationMs = 121_000L, beats = beats, curve = emptyList(), subBassDb = -24f)
        val last = beats.last()
        assertEquals(-24.0, assertNotNull(bare.bassAt(last + 400L)), 1e-9)
        assertEquals(-24.0, assertNotNull(bare.bassAt(last + 700L)), 1e-9)
        assertNull(bare.bassAt(last + 1_100L), "past two beats with no loudness curve the bass is unknown, not -24 dB")
        assertNull(bare.bassAt(last + 30_000L))
        // Before the first beat nothing is extrapolated backwards.
        assertNull(bare.bassAt(beats.first() - 1L))
        assertNull(bare.bassAt(0L))
        assertEquals(-24.0, assertNotNull(bare.bassAt(beats.first())), 1e-9)
        // No grid at all stays unknown.
        assertNull(bare.copy(beatsMs = emptyList(), perBeatSubBassRmsDb = emptyList()).bassAt(5_000L))
    }

    @Test fun aBreakWithoutBeatsInTheMiddleOfASongIsReadLikeATailNotAsTheLastBassHeard() {
        val beats = (1_000L..40_000L step 500).toList() + (70_000L..100_000L step 500)
        val curve = List(120) { i -> if (i in 42..68) -45f else -12f }
        val song = track("break", 120.0, durationMs = 121_000L, beats = beats, curve = curve, subBassDb = -14f)
        assertEquals(-14.0, assertNotNull(song.bassAt(40_000L)), 1e-9)
        assertTrue(assertNotNull(song.bassAt(55_000L)) <= -39.0, "a -45 LUFS break carries no -14 dB bass")
        assertEquals(-14.0, assertNotNull(song.bassAt(80_000L)), 1e-9)
        assertNull(song.copy(shortTermLufsCurve = emptyList()).bassAt(55_000L))
    }

    // ---- 2. natural fade-out: A untouched, B's sub-bass eases in, the bass overlap stays bounded -----------------

    @Test fun naturalFadeKeepsDeckAFlatEasesDeckBsSubBassAndBoundsTheBassOverlap() {
        val out = track("a", 120.0, curve = longFade())
        val incoming = track("b", 122.0)
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000)
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.recipeParams["naturalFadeOut"] == 1.0 })
        val move = assertNotNull(plan.choreography)
        val curves = ClubEngineCurves(plan, move)
        val release = curves.release

        for (lane in curves.rackLanes(DeckTarget.OUT)) assertTrue(lane.values.all { it == 1f }, "A ${lane.kind} is never coloured")
        val inLanes = curves.rackLanes(DeckTarget.IN)
        for (lane in inLanes.filter { it.kind != Vc109LaneKind.LR4_LOW_GAIN }) {
            assertTrue(lane.values.all { it == 1f }, "B ${lane.kind} stays open")
        }
        val low = inLanes.single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertEquals(1f, low.values.last(), "B's low band is neutral at the handover")
        assertTrue(low.timesSec.last() <= release + 1e-9)
        assertTrue(low.values.zipWithNext().all { (a, b) -> b >= a - 1e-6f }, "B's sub-bass only ever eases up: ${low.values}")
        if (release - curves.hold > .1) assertEquals(.15f, low.values.min(), 1e-5f)
        // A's gain curve itself is untouched: natural fade still carries the handover.
        val lowLanes = curves.compiledLanes()
        assertEquals(1.0, lowLanes.outBassGain(release / 2), 1e-9)
        assertTrue(lowLanes.inBassGain(curves.hold + .05) <= .25, "B's bass is tucked under the loud opening of A's fade")
        assertEquals(1.0, lowLanes.inBassGain(release), 1e-6)

        // Percussion stops during the fade: the last detected beat of A is just after the exit.
        val lastBeat = out.beatsMs.last { it <= plan.frozenExitMs + 1_000L }
        val probeOut = out.copy(beatsMs = out.beatsMs.filter { it <= lastBeat },
            perBeatSubBassRmsDb = List(out.beatsMs.count { it <= lastBeat }) { -24f })
        val probeIn = incoming.copy(perBeatSubBassRmsDb = List(incoming.beatsMs.size) { -24f })
        val probe = EnvelopeAcousticProbeProvider.probe(request.copy(outTrack = probeOut, inTrack = probeIn), plan)
        val opening = probe.windows.filter { it.startFrame in 0L..300L }
        assertTrue(opening.isNotEmpty())
        assertTrue(opening.all { it.incomingSubBassRms <= amp(-24.0) * .25 }, "B's sub-bass is held back at the start")
        // Six seconds after the last beat A's bass has followed its own 3.5 dB/s fade, not stayed at -24 dB.
        val lastBeatMix = lastBeat - plan.frozenExitMs
        val late = probe.windows.filter { it.startFrame >= lastBeatMix + 6_000L && it.startFrame < plan.overlapDurationMs - 100L }
        assertTrue(late.all { it.outgoingSubBassRms <= amp(-24.0) * .5 }, "A's tail bass: ${late.map { it.outgoingSubBassRms }}")
    }

    // ---- 3. sub-beat runway tolerance ------------------------------------

    @Test fun aSubBeatRunwayShortfallDoesNotForceAnArtificialOutroLoop() {
        // 30 967 ms of natural runway against 30 969 ms needed: 2 ms of rounding, the blend still ends inside A.
        assertFalse(ClubEnginePlanner.needsOutroLoop(30_967.0, 30_969.0, endsInsideA = true, beatMs = 484.0))
        // The tolerance is half a beat, capped at 250 ms.
        assertEquals(242.0, ClubEnginePlanner.subBeatRunwayToleranceMs(484.0), 1e-9)
        assertEquals(250.0, ClubEnginePlanner.subBeatRunwayToleranceMs(2_000.0), 1e-9)
        assertFalse(ClubEnginePlanner.needsOutroLoop(30_969.0 - 240.0, 30_969.0, endsInsideA = true, beatMs = 484.0))
        // A real shortfall, or a blend that would run past A's end, still loops.
        assertTrue(ClubEnginePlanner.needsOutroLoop(30_969.0 - 400.0, 30_969.0, endsInsideA = true, beatMs = 484.0))
        assertTrue(ClubEnginePlanner.needsOutroLoop(30_967.0, 30_969.0, endsInsideA = false, beatMs = 484.0))
        assertFalse(ClubEnginePlanner.needsOutroLoop(31_000.0, 30_969.0, endsInsideA = false, beatMs = 484.0))
    }

    // ---- 4. a beat the detector missed is not drift ---------------------------------------------------------------

    @Test fun aMomentWithNoDetectedBeatNearItHasNoBeat() {
        val beats = (0L..60_000L step 500).filterNot { it in 20_000L..21_500L }
        assertEquals(10_000L, MusicalEventAlignment.detectedBeatAt(beats, 10_020.0, 120.0))
        assertEquals(10_000L, MusicalEventAlignment.detectedBeatAt(beats, 10_240.0, 120.0))
        assertNull(MusicalEventAlignment.detectedBeatAt(beats, 20_500.0, 120.0), "inside a run of missed beats")
        assertNull(MusicalEventAlignment.detectedBeatAt(beats, 63_000.0, 120.0), "three seconds after the last beat")
        assertNull(MusicalEventAlignment.detectedBeatAt(emptyList(), 1_000.0, 120.0))
        assertNull(MusicalEventAlignment.detectedBeatAt(beats, Double.NaN, 120.0))
    }

    @Test fun missedBeatsLeaveALockedBlendLockedAndARealOffsetIsStillMeasured() {
        val incoming = track("in", 120.0)
        val all = track("out", 120.0)
        fun lag(beats: List<Long>): Pair<Double?, Double> {
            val report = AcousticMixVerifier.verify(
                PlannerRequest(1, track("out", 120.0, beats = beats), incoming, djLevel = DjLevel.CLUB, positionMs = 0),
                blendPlan().copy(acousticVerification = null))
            return report.metrics["kickLagMs"] to report.metrics.getValue("kickLagObservations")
        }
        val (clean, observed) = lag(all.beatsMs)
        assertEquals(0.0, assertNotNull(clean), 2.0)
        // Four missed beats, and a detector that stops eight seconds before the blend ends: fewer observations, same lock.
        val (missed, fewer) = lag(all.beatsMs.filterNot { it in 126_000L..127_500L || it > 136_000L })
        assertEquals(0.0, assertNotNull(missed), 2.0)
        assertTrue(fewer < observed, "$fewer of $observed")
        // Negative control: the same song 60 ms off its grid is 60 ms off, with or without missed beats.
        val (shifted, _) = lag(all.beatsMs.map { it + 60 }.filterNot { it in 126_000L..127_600L })
        assertEquals(60.0, kotlin.math.abs(assertNotNull(shifted)), 3.0)
    }

    @Test fun missedBeatsDoNotSwapTheLongBlendForAShortFade() {
        val incoming = track("b", 125.0)
        val whole = track("a", 124.0)
        // Every fourth bar of the second half lost one beat to the detector; the song itself never moves.
        val holes = track("a", 124.0, beats = whole.beatsMs.filterIndexed { index, ms -> ms < 110_000L || index % 16 != 7 })
        fun plan(out: TrackAnalysisV3) = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000))).value
        val expected = plan(whole)
        val actual = plan(holes)
        // Without this the test would also pass on two equally short fades.
        val bar = 4 * 60_000.0 / 124.0
        assertEquals(DjTechnique.PHRASE_BLEND, expected.choreography?.technique)
        assertTrue(expected.overlapDurationMs >= 12 * bar, "${expected.overlapDurationMs / bar} bars")
        assertEquals(expected.choreography?.technique, actual.choreography?.technique)
        assertTrue(actual.choreography?.longSweep != true, actual.planId)
        val heard = assertNotNull(actual.acousticVerification)
        assertEquals(true, heard.gates[AcousticGate.G5_KICK_LOCK], "${heard.metrics}")
        assertTrue(actual.overlapDurationMs >= expected.overlapDurationMs * .9,
            "${expected.overlapDurationMs} -> ${actual.overlapDurationMs}")
    }

    // ---- 5. five-track session --------------------------------------------------------------------------------

    @Test fun aFiveTrackSessionChainsLegalTransitionsAcrossHandoffsWithoutDegeneracy() {
        val tracks = listOf(
            track("t1-club", 124.0, curve = flat(220_000L)),
            track("t2-fade", 124.0, curve = longFade()),
            track("t3-quiet-rise", 126.0, curve = List(218) { if (it < 7) -30f else -14f }),
            track("t4-uncertain", 126.0, grid = .35f),
            track("t5-radio-edit", 126.0, durationMs = 150_000L),
        )
        var handoff: TerminalHandoffState? = null
        var recent = emptyList<DjTechnique>()
        val plans = mutableListOf<TransitionPlanV1>()
        for (i in 0 until tracks.lastIndex) {
            val out = tracks[i]
            val incoming = tracks[i + 1]
            val floorMs = handoff?.firstStillPlayableInFrame?.let { it * 1_000L / 48_000L } ?: 0L
            val request = PlannerRequest(i + 1L, out, incoming, djLevel = DjLevel.CLUB,
                positionMs = maxOf(20_000L, floorMs), previousHandoff = handoff, recentTechniques = recent)
            val outcome = PairPlanner.plan(request)
            val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(outcome, "transition $i (${out.trackId} -> ${incoming.trackId}): $outcome").value
            val label = "transition $i (${out.trackId} -> ${incoming.trackId})"

            assertEquals(out.trackId, plan.outTrackId, label)
            assertEquals(incoming.trackId, plan.inTrackId, label)
            assertTrue(plan.frozenExitMs >= floorMs, "$label exits at ${plan.frozenExitMs}, before the previous handoff floor $floorMs")
            assertTrue(plan.overlapDurationMs > 0L, label)
            assertTrue(plan.frozenExitMs + plan.overlapDurationMs <= TrackSignalOps.safeOutEndMs(out), "$label overruns A")
            assertTrue(plan.frozenEntryMs >= 0L && plan.incomingAt(plan.overlapDurationMs.toDouble()) <= TrackSignalOps.safeInEndMs(incoming),
                "$label overruns B")
            assertNotNull(plan.choreography, label)

            when (i) {
                // A song with no fade: an ordinary blend, never a natural fade.
                0 -> assertTrue(plan.recipeParams["naturalFadeOut"] != 1.0, label)
                // A song that really fades hands over under its own fade, unlooped.
                1 -> {
                    assertEquals(1.0, plan.recipeParams["naturalFadeOut"], label)
                    assertNull(plan.choreography?.outgoingLoopStartSec, label)
                }
                // Into a radio edit: B's consumed span still fits inside its 150 s.
                3 -> assertTrue(plan.incomingAt(plan.overlapDurationMs.toDouble()) <= 150_000L, label)
            }

            plans += plan
            recent = recent + (plan.choreography?.technique ?: DjTechnique.PHRASE_BLEND)
            // The next transition's A is this transition's B; it cannot be left before B's consumed span ends.
            val inEndMs = plan.incomingAt(plan.overlapDurationMs.toDouble())
            handoff = TerminalHandoffState(
                firstStillPlayableInFrame = inEndMs * 48L,
                outConsumedStartFrame = plan.frozenExitMs * 48L,
                outConsumedEndFrame = (plan.frozenExitMs + plan.overlapDurationMs) * 48L,
                inConsumedStartFrame = plan.frozenEntryMs * 48L,
                inConsumedEndFrame = inEndMs * 48L,
                handoverRenderFrame = plan.overlapDurationMs * 48L,
            )
        }
        assertEquals(4, plans.size)
        assertEquals(plans.size, plans.map { it.planId }.toSet().size, "no transition repeats an identity")
        val strategies = plans.map { plan ->
            if (plan.recipeParams["naturalFadeOut"] == 1.0) "natural-fade"
            else (plan.choreography?.technique?.name ?: "?") + if (plan.choreography?.longSweep == true) "-sweep" else ""
        }
        assertTrue(strategies.toSet().size >= 2, "the session exercises more than one strategy: $strategies")
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private fun amp(db: Double) = 10.0.pow(db / 20.0)

    private fun flat(durationMs: Long) = List((durationMs / 1_000L - 2).toInt()) { -14f }

    /** Loudness holds until 205 s, then falls 3.5 dB a second to the end of a 220 s song. */
    private fun longFade(): List<Float> = List(218) { i -> if (i <= 205) -14f else (-14f - 3.5f * (i - 205)) }

    private val passedReport = AcousticVerificationReport(AcousticGate.entries.associateWith { it != AcousticGate.G5_KICK_LOCK },
        emptyMap(), AcousticProbeSource.ENVELOPE_SIMULATION, verdict = AcousticVerdict.PASSED,
        unavailableEvidence = setOf(AcousticGate.G2_DUAL_VOCAL), qualityScore = .84)

    /** A beat-matched phrase blend at the same cue. */
    private fun blendPlan(overlapMs: Long = 24_000L) = TransitionPlanV1(
        planId = "blend-$overlapMs", generation = 1, outTrackId = "out", inTrackId = "in",
        djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 120_000L, frozenEntryMs = 8_000L,
        swapDownbeatMs = 120_000L + overlapMs / 2, overlapDurationMs = overlapMs, barDurationMs = 2_000L,
        recipeId = DjTechnique.PHRASE_BLEND.trueDjRecipeId, recipeName = "blend", acousticVerification = passedReport,
        recipeParams = mapOf("overlapBars" to overlapMs / 2_000.0),
        choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true),
    )

    private fun structure(durationMs: Long) = SongStructureV3(
        sections = listOf(
            StructureSectionV3(0, 8_000, type = SectionType.INTRO, energy = .4f, confidence = .8f),
            StructureSectionV3(8_000, durationMs, type = SectionType.VERSE, energy = .7f, confidence = .8f),
        ),
    )

    private fun track(id: String, bpm: Double, durationMs: Long = 220_000L, grid: Float = .95f,
        curve: List<Float>? = null, beats: List<Long>? = null, subBassDb: Float? = null): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val beatList = beats ?: (0 until (durationMs / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beatList.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, audibleEndMs = durationMs, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = grid, beatsMs = beatList, downbeatsMs = downbeats,
            vocalPresence50fps = List((durationMs / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            shortTermLufsCurve = curve ?: flat(durationMs), integratedLufs = -14f, loudSectionP90Lufs = -14f,
            perBeatSubBassRmsDb = subBassDb?.let { value -> List(beatList.size) { value } } ?: emptyList(),
            structure = structure(durationMs).copy(phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) }),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }
}
