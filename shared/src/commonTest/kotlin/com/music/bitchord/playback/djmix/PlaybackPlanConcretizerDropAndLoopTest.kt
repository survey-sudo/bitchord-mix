package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.djmix.core.recipes.ScriptExecutionGuard
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.loopmix.GridSource
import com.music.bitchord.playback.loopmix.PlaybackDeckGeometry
import com.music.bitchord.playback.loopmix.PlaybackGeometryQualification
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.DjLevel as SharedDjLevel
import com.music.bitchord.playback.smart.choreo.PlaybackChoreoPreparation
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.PI
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackPlanConcretizerDropAndLoopTest {
    private val sampleRate = 48_000

    @Test fun loopTailReachingTheSourceEndIsSilenceNotMissingPcm() {
        // Loop roll on the last phrase: the echo/exit tail runs into the file's end.
        val out = LoopMix.Pick(160.0, 167.5, 4, .5, 120.0, 0.0, LoopMix.Check.MASK)
        val plan = LoopMix.Plan(out, out.copy(loopStart = 16.0, loopEnd = 24.0),
            1.0, 4, 8, 4, 16, outLoops = true, inLoops = false)
        val bounds = LoopMix.RegionBounds(160.0, 168.0, 16.0, 24.0)
        val analysis = legacyTrack("out", 120.0).copy(duration = 168.0)

        // Decoded to the real end (0.3 s short of the container duration): the tail is
        // silence, exactly as the local-file decode pads it. Must be admitted.
        assertNull(PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            region(160.0, 167.7), region(16.0, 24.0), analysis, bounds))

        // A genuinely truncated source (3 s short) stays refused.
        assertEquals("prepared_out_pcm_incomplete", PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            region(160.0, 165.0), region(16.0, 24.0), analysis, bounds))
    }

    @Test fun millisecondAnalysisEofDoesNotDemandNonexistentSamples() {
        val pick = LoopMix.Pick(160.0, 168.0, 4, .5, 120.0, 0.0, LoopMix.Check.MASK)
        val plan = LoopMix.Plan(pick, pick.copy(loopStart = 16.0, loopEnd = 24.0),
            1.0, 4, 8, 4, 16, outLoops = false, inLoops = false)
        val bounds = LoopMix.RegionBounds(160.0, 170.0, 16.0, 24.0)
        val analysis = legacyTrack("out", 120.0).copy(duration = 168.0004)
        assertNull(PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            region(160.0, 168.0), region(16.0, 24.0), analysis, bounds))
        assertEquals("prepared_out_pcm_incomplete", PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            region(160.0, 167.99), region(16.0, 24.0), analysis, bounds))
    }

    @Test
    fun clubBridgePreservesTheSustainedClockAndDecodesTheApproachLead() {
        assertClubEngineClock(86.0, 126.0, CoreDjLevel.CLUB, SharedDjLevel.CLUB, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    }

    @Test
    fun festivalSharedClockSurvivesConcretizationAndFrozenCompilation() {
        assertClubEngineClock(140.0, 150.0, CoreDjLevel.FESTIVAL, SharedDjLevel.FESTIVAL,
            DjTechnique.PHRASE_BLEND, requireBlendClock = true)
    }

    @Test fun sharedGlidesKeepBothGeometryLayersWithinOneSampleAndPinAnalyzedStrikes() {
        for ((a, b) in listOf(124.0 to 128.0, 120.0 to 126.0)) {
            assertClubEngineClock(a, b, CoreDjLevel.CLUB, SharedDjLevel.CLUB, null, requireBlendClock = true)
        }
    }

    @Test fun vc128NativeMetricBridgeKeepsItsFrozenEventAfterFinalRateTransforms() {
        // Owner bundle plan-22-F10: the nominal OUT integral at 22.405 s
        // is 157050.668 ms, 15.668 MILLISECONDS past the chosen beat.
        val outgoing = legacyTrack("out", 148.14814814814773)
        val incoming = legacyTrack("in", 96.0)
        val move = Vc108Choreography(DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
            outgoingRate = .9720000000000028, approachSeconds = 9.072,
            echoBeats = 1.5f, bassSwap = false, beatMatched = false, harmonicWash = true, nativeDrop = true)
        // Also retain an explicitly declared off-grid pickup, without snapping
        // it to the nearby 13145 ms beat during execution.
        for (inEvent in listOf(13_145.0, 13_172.0)) {
            val frozen = TransitionPlanV1(planId = "vc128-f10", generation = 22, outTrackId = "out", inTrackId = "in",
                djLevel = CoreDjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
                frozenExitMs = 135_146, frozenEntryMs = 12_520, swapDownbeatMs = 157_551,
                overlapDurationMs = 23_030, barDurationMs = 1667, recipeId = "F10", recipeName = "Polyrhythmic Drop Bridge",
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 21.78, "incomingBeatSec" to .625,
                    MusicalEventAlignment.OUT_SOURCE_MS to 157_035.0, MusicalEventAlignment.IN_SOURCE_MS to inEvent),
                choreography = move)
            val input = PlaybackPlanConcretizer.Input(outAnalysis = outgoing, inAnalysis = incoming,
                outId = "out", inId = "in", sampleRate = sampleRate, djLevel = SharedDjLevel.FESTIVAL,
                preferStraight = true, outSongMap = null, inSongMap = null, sungOut = null, sungIn = null,
                positionSec = 120.0, albumOrder = false, stemsExpected = false)
            val config = PlaybackChoreoPreparation.Configuration(true, true, true, 1L, geometryLevel = input.djLevel)
            val concrete = assertNotNull(PlaybackPlanConcretizer.buildConcreteFromPlanV1(frozen, input, 240.0, 240.0,
                config, PlaybackChoreoPreparation.History(emptyList(), emptyList())))
            val plan = assertNotNull(concrete.plan)
            val clock = LoopMix.Clock(plan)
            val stop = PlaybackChoreoPreparation.outgoingStopAt(plan, clock)
            val bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, outgoing, incoming,
                concrete.straightRateMode, input.djLevel)
            val knots = PlaybackDeckGeometry.buildDeckKnots(plan, clock, sampleRate, outgoing, incoming,
                stop > clock.releaseAt, stop, move.outgoingRate, concrete.straightRateMode, input.djLevel)
            assertEquals(GridSource.CLOCK, knots.outGridSource)
            assertEquals(GridSource.CLOCK, knots.inGridSource)
            val outRegion = region(bounds.outFrom, bounds.outTo)
            val inRegion = region(bounds.inFrom, bounds.inTo)
            val raw = CanonicalGeometryBuilder.canonicalGeometry(plan, clock, knots, outRegion, inRegion,
                sampleRate, 1f, true, stop)
            val before = MusicalEventAlignment.evaluate(frozen, raw, sampleRate)
            assertEquals(15.668, assertNotNull(before.outgoingErrorMs), .001)
            assertFalse(before.aligned)

            val geometry = RecipeInterpreter.freezeVc108DeckRates(frozen, raw, sampleRate)
            assertFalse(geometry.out.trackedBeatKnots, "event identity must not counterfeit a tracked beat grid")
            val aligned = MusicalEventAlignment.evaluate(frozen, geometry, sampleRate)
            assertTrue(aligned.aligned)
            assertEquals(0.0, assertNotNull(aligned.outgoingErrorMs), 1000.0 / sampleRate)
            assertEquals(0.0, assertNotNull(aligned.incomingErrorMs), 1000.0 / sampleRate)
            assertEquals(135_146.0, assertNotNull(MusicalEventAlignment.sourceAt(geometry.out, 0.0, sampleRate)), .001)
            assertEquals(12_520.0, assertNotNull(MusicalEventAlignment.sourceAt(geometry.inbound, 21_780.0, sampleRate)), .001)
            // The event's phase survives release and the incoming solo landing;
            // the source never jumps back to the nominal pre-anchor clock.
            assertEquals(157_035.0 + 625 * move.outgoingRate,
                assertNotNull(MusicalEventAlignment.sourceAt(geometry.out, 23_030.0, sampleRate)), .001)
            for (at in listOf(23_030.0, 24_030.0, geometry.handoverMixSec * 1000)) {
                assertEquals(inEvent + at - 22_405.0,
                    assertNotNull(MusicalEventAlignment.sourceAt(geometry.inbound, at, sampleRate)), .001)
            }
            val (outRef, inRef) = CanonicalGeometryBuilder.canonicalRegionRefs("out", "in", outRegion, inRegion, sampleRate, geometry)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(
                assertNotNull(concrete.frozenRecipe), frozen, geometry, outRef, inRef, useNoStemVariant = true)).value
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, frozen))
            // Move only the event knot by 35 ms: neighbouring segments stay
            // inside the deck-rate envelope, so the frozen event identity is
            // the wrong part and the event guard is what must refuse it.
            val strikeFrame = (frozen.swapDownbeatMs - frozen.frozenExitMs) / 1000.0 * sampleRate
            val shifted = geometry.copy(out = geometry.out.copy(knotPositions = geometry.out.knotPositions.mapIndexed { i, p ->
                p + if (abs(geometry.out.knotFrames[i] - strikeFrame) < 1e-6) .035 * sampleRate else 0.0
            }))
            val refusal = assertIs<MixOutcome.Refused>(ScriptExecutionGuard.validateFrozen(script.copy(renderGeometry = shifted), frozen))
            assertTrue(refusal.detail.orEmpty().startsWith("frozen_strike_source_mismatch"), "$refusal")
        }
    }

    @Test fun foldedNativeDriftingGridsSurviveEightAndSixteenBarBlends() {
        for (bars in listOf(8, 16)) for (inBeat in listOf(.25, 1.0)) {
            val release = bars * 2.0 + 2.0
            val outCue = 160.0
            val inCue = 16.0
            val hold = 2.0
            val pulse = .5
            val outRate = .99
            val inRate = 1.01
            val outNativeBeat = pulse * outRate
            val inNativeBeat = inBeat * inRate
            val approachAdvance = hold * (1 + outRate) / 2
            val anchor = outCue + approachAdvance
            fun side(start: Double, step: Double, span: Double, sign: Double): BeatSide {
                val count = ceil(span / step).toInt()
                val beats = (0..count).map { index ->
                    start + index * step + sign * .027 * sin(2 * PI * index * step / span)
                }
                return BeatSide(beats, beats.filterIndexed { index, _ -> index % 4 == 0 }, 60 / step, .95)
            }
            val outBeatSide = side(anchor, outNativeBeat, (release - hold) * outRate, 1.0)
            val inBeatSide = side(inCue, inNativeBeat, (release - hold) * inRate, -1.0)
            val outgoing = legacyTrack("out", 60 / outNativeBeat).copy(tailBeats = outBeatSide)
            val incoming = legacyTrack("in", 60 / inNativeBeat).copy(headBeats = inBeatSide)
            fun pick(cue: Double, beat: Double) = LoopMix.Pick(cue, cue, 0, beat, 60 / beat, 0.0, LoopMix.Check.MASK)
            val timing = LoopMix.Vc108Timing(release, outRate, hold, incomingSettleSeconds = 1.0,
                incomingRate = inRate, landingTailEndSec = release + 3, trackOutgoingBeats = true,
                trackIncomingBeats = true, incomingTempoSettleSeconds = 1.0)
            val plan = LoopMix.Plan(pick(outCue, outNativeBeat), pick(inCue, inNativeBeat), 1.0, 1,
                bars - 2, 1, bars, outLoops = false, inLoops = false, nativeIncoming = true,
                targetBpmOverride = 120.0, incomingHoldSec = hold, vc108Timing = timing)
            val clock = LoopMix.Clock(plan)
            val stop = release + .05
            val level = SharedDjLevel.CLUB
            val knots = PlaybackDeckGeometry.buildDeckKnots(plan, clock, sampleRate, outgoing, incoming,
                true, stop, outRate, StraightRateMode.RATE_ONE, level)
            assertEquals(GridSource.TRACKED, knots.outGridSource)
            assertEquals(GridSource.TRACKED, knots.inGridSource)
            val bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, outgoing, incoming,
                StraightRateMode.RATE_ONE, level)
            val outRegion = region(bounds.outFrom, bounds.outTo)
            val inRegion = region(bounds.inFrom, bounds.inTo)
            assertNull(PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate, outRegion, inRegion,
                outgoing, bounds, incoming))
            val raw = CanonicalGeometryBuilder.canonicalGeometry(plan, clock, knots, outRegion, inRegion,
                sampleRate, 1f, highQuality = true, outStopAtSec = stop)
            val glide = SharedTempoGlide(120.0, outRate, inRate, hold, 1.0)
            val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, outRate, approachSeconds = hold, incomingRate = inRate,
                tempoGlide = glide, beatMatched = true)
            val frozen = TransitionPlanV1(planId = "drift", generation = 1, outTrackId = "out", inTrackId = "in",
                djLevel = CoreDjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 160_000,
                frozenEntryMs = 16_000, swapDownbeatMs = 160_000 + (hold * 1000 + bars * 1000).roundToLong(),
                overlapDurationMs = (release * 1000).roundToLong(), barDurationMs = 2000,
                recipeId = "S2", recipeName = "Phrase Blend", choreography = move,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to hold))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(frozen, raw, sampleRate)
            fun check(deck: DeckRenderSetupV1, rate: Double, step: Double, beats: List<Double>) {
                for (index in 1 until deck.knotFrames.size) {
                    val start = deck.knotFrames[index - 1] / sampleRate
                    val end = deck.knotFrames[index] / sampleRate
                    if (start >= hold && end <= release) {
                        val slope = (deck.knotPositions[index] - deck.knotPositions[index - 1]) /
                            (deck.knotFrames[index] - deck.knotFrames[index - 1])
                        assertTrue(slope in (rate * .975 - 1e-8)..(rate * 1.025 + 1e-8))
                    }
                    if (end > hold && end < release) {
                        val target = beats[((end - hold) / step).roundToLong().toInt()]
                        assertEquals(target, deck.regionStartSec + deck.knotPositions[index] / sampleRate, .005)
                    }
                }
            }
            check(geometry.out, outRate, pulse, outBeatSide.beats)
            check(geometry.inbound, inRate, inBeat, inBeatSide.beats)
            assertEquals(geometry.inbound.knotPositions.first(), geometry.inbound.knotPositions[1])
            assertEquals(raw.out.knotPositions.first(), geometry.out.knotPositions.first())
            val baseHandover = inCue + (release - hold) * inRate + (1 + inRate) / 2 + clock.elementAt - release - 1
            assertEquals(baseHandover + geometry.handoverMixSec - clock.elementAt, geometry.handoverTrackSec, 1.0 / sampleRate)
            val (outRef, inRef) = CanonicalGeometryBuilder.canonicalRegionRefs("out", "in", outRegion, inRegion,
                sampleRate, geometry)
            val script = RecipeInterpreter.compileFrozen(assertNotNull(RecipeRegistry.builtIn("S2")), frozen, geometry, outRef, inRef)
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(script, "bars=$bars, incoming beat=$inBeat: $script")
        }
    }

    @Test fun alternatingIntervalErrorsRejectTheTrackedGrid() {
        val beats = listOf(10.0, 10.46, 11.0, 11.46, 12.0)
        assertNull(PlaybackGeometryQualification.trackedBeatsInWindow(beats, 10.0, 4, .5))
    }

    @Test fun measuredReleasePhaseCarriesThroughTheFirstFourSoloBars() {
        val release = 16.0
        val hold = 0.0
        val step = .5
        fun side(cue: Double): BeatSide {
            // A coherent local grid finishes 20 ms later than the average-BPM
            // clock. The last beat and the solo handover must not snap back.
            val beats = (0..40).map { index -> cue + index * step + minOf(index, 32) * .020 / 32 }
            return BeatSide(beats, beats.filterIndexed { index, _ -> index % 4 == 0 }, 120.0, .95)
        }
        val outSide = side(160.0)
        val inSide = side(16.0)
        val out = legacyTrack("out", 120.0).copy(tailBeats = outSide)
        val incoming = legacyTrack("in", 120.0).copy(headBeats = inSide)
        fun pick(cue: Double) = LoopMix.Pick(cue, cue, 0, step, 120.0, 0.0, LoopMix.Check.MASK)
        val timing = LoopMix.Vc108Timing(release, 1.0, hold, incomingSettleSeconds = 8.0,
            trackOutgoingBeats = true, trackIncomingBeats = true)
        val plan = LoopMix.Plan(pick(160.0), pick(16.0), 1.0, 1, 6, 1, 8,
            outLoops = false, inLoops = false, nativeIncoming = true, targetBpmOverride = 120.0,
            incomingHoldSec = hold, vc108Timing = timing)
        val clock = LoopMix.Clock(plan)
        val knots = PlaybackDeckGeometry.buildDeckKnots(plan, clock, sampleRate, out, incoming,
            true, release + .05, 1.0, StraightRateMode.RATE_ONE, SharedDjLevel.CLUB)
        assertEquals(GridSource.TRACKED, knots.inGridSource)
        fun sourceAt(time: Double): Double {
            val frame = time * sampleRate
            val hi = knots.inFrames.indexOfFirst { it >= frame }.coerceAtLeast(1)
            val lo = hi - 1
            val u = (frame - knots.inFrames[lo]) / (knots.inFrames[hi] - knots.inFrames[lo])
            return knots.inPositionsSec[lo] + u * (knots.inPositionsSec[hi] - knots.inPositionsSec[lo])
        }
        assertEquals(32.020, sourceAt(release), 1.0 / sampleRate)
        for (bar in 1..4) assertEquals(32.020 + bar * 2, sourceAt(release + bar * 2), 1.0 / sampleRate)

        val bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, out, incoming,
            StraightRateMode.RATE_ONE, SharedDjLevel.CLUB)
        val raw = CanonicalGeometryBuilder.canonicalGeometry(plan, clock, knots,
            region(bounds.outFrom, bounds.outTo), region(bounds.inFrom, bounds.inTo), sampleRate,
            1f, highQuality = true, outStopAtSec = release + .05)
        val frozen = TransitionPlanV1(planId = "release-phase", generation = 1, outTrackId = "out", inTrackId = "in",
            djLevel = CoreDjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 160_000,
            frozenEntryMs = 16_000, swapDownbeatMs = 168_000, overlapDurationMs = 16_000,
            barDurationMs = 2000, recipeId = "S2", recipeName = "Phrase Blend",
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true),
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0))
        val installed = RecipeInterpreter.freezeVc108DeckRates(frozen, raw, sampleRate, includeLandingTail = false)
        for (bar in 0..4) assertEquals((32.020 + bar * 2) * 1000,
            assertNotNull(MusicalEventAlignment.sourceAt(installed.inbound, (release + bar * 2) * 1000, sampleRate)),
            1000.0 / sampleRate)
    }

    @Test fun aHoldThatRoundsOntoABeatIsOneKnot() {
        // Nine 1.84 s bars: beat 28 is 12.879999999999999 s and the hold is 12.88 s.
        fun pick(cue: Double, beat: Double) = LoopMix.Pick(cue, cue, 0, beat, 60 / beat, 0.0, LoopMix.Check.MASK)
        val plan = LoopMix.Plan(pick(160.0, .46), pick(40.0, .57), 1.0, 1, 7, 1, 9,
            outLoops = false, inLoops = false, nativeIncoming = true, targetBpmOverride = 60 / .46,
            incomingHoldSec = 12.88, vc108Timing = LoopMix.Vc108Timing(16.56, 1.0, 0.0, incomingSettleSeconds = 1.0))
        val clock = LoopMix.Clock(plan)
        assertTrue(clock.beatTimes.any { it != 12.88 && kotlin.math.abs(it - 12.88) < 1e-9 }, "fixture must round")
        val knots = PlaybackDeckGeometry.buildDeckKnots(plan, clock, sampleRate, legacyTrack("out", 60 / .46),
            legacyTrack("in", 60 / .57), true, 16.61, 1.0, StraightRateMode.RATE_ONE, SharedDjLevel.CLUB)
        assertTrue(knots.inFrames.toList().zipWithNext().all { (a, b) -> b > a }, knots.inFrames.toList().toString())
        assertNotNull(PlaybackGeometryQualification.knotSourceAt(
            knots.inFrames, knots.inPositionsSec, clock.releaseAt, sampleRate))
    }

    @Test fun decodeIncludesExtendedLandingAndClampsAtIncomingEof() {
        val release = 16.0
        val cue = 10.0
        val out = LoopMix.Pick(160.0, 160.0, 0, 1.25, 48.0, 0.0, LoopMix.Check.MASK)
        val inn = LoopMix.Pick(cue, cue, 0, .3125, 192.0, 0.0, LoopMix.Check.MASK)
        val timing = LoopMix.Vc108Timing(release, 1.0, 0.0, landingTailEndSec = release + 10.0)
        val plan = LoopMix.Plan(out, inn, 1.0, 1, 2, 1, 4, outLoops = false, inLoops = false,
            nativeIncoming = true, targetBpmOverride = 48.0, vc108Timing = timing)
        val outgoing = legacyTrack("out", 48.0)
        val incoming = legacyTrack("in", 192.0)
        fun bounds(inAnalysis: TrackAnalysis) = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate,
            outgoing, inAnalysis, StraightRateMode.RATE_ONE, SharedDjLevel.FESTIVAL)
        assertTrue(bounds(incoming).inTo >= cue + release + 10.025 - 1e-9)
        val short = incoming.copy(duration = cue + release + 7.0)
        val clamped = bounds(short)
        assertEquals(short.duration, clamped.inTo)
        assertNull(PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            region(clamped.outFrom, clamped.outTo), region(clamped.inFrom, clamped.inTo), outgoing, clamped, short))
        assertTrue(PlaybackGeometryQualification.coversPreparedIncoming(plan, sampleRate,
            region(clamped.inFrom, clamped.inTo), short, clamped), "The EOF-clamped preparation must be reused")
        assertFalse(PlaybackGeometryQualification.coversPreparedIncoming(plan, sampleRate,
            region(clamped.inFrom, assertNotNull(clamped.mandatoryInTo) - .010), short, clamped), "The splice still needs decoding")
        val extended = bounds(incoming)
        assertTrue(PlaybackGeometryQualification.coversPreparedIncoming(plan, sampleRate,
            region(extended.inFrom, clamped.inTo), incoming, extended), "Optional landing can shorten despite longer metadata")
        val roundedEof = short.copy(duration = short.duration + .0004)
        val roundedBounds = bounds(roundedEof)
        assertTrue(PlaybackGeometryQualification.coversPreparedIncoming(plan, sampleRate,
            region(clamped.inFrom, clamped.inTo), roundedEof, roundedBounds), "Millisecond metadata cannot invalidate sample-exact EOF")
    }

    @Test fun f11TeaserNeedsFrozenSpliceButCanReuseShorterLanding() {
        val rateMode = StraightRateMode.RATE_ONE
        val level = SharedDjLevel.FESTIVAL
        val move = Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true,
            incomingLoopStartSec = .5, incomingLoopEndSec = 1.5,
            incomingLoopStartMixSec = .5, incomingLoopReleaseMixSec = 4.0, incomingRate = 1.25)
        val frozen = TransitionPlanV1(planId = "teaser", generation = 1, outTrackId = "out", inTrackId = "in",
            djLevel = CoreDjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 60_000,
            frozenEntryMs = 500, swapDownbeatMs = 66_000, overlapDurationMs = 8_000, barDurationMs = 2_400,
            recipeId = "F11", recipeName = "F11", recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to .5,
                MusicalEventAlignment.OUT_SOURCE_MS to 66_000.0, MusicalEventAlignment.IN_SOURCE_MS to 4_000.0),
            choreography = move)
        val out = LoopMix.Pick(60.0, 60.0, 0, .5, 120.0, 0.0, LoopMix.Check.MASK)
        val inn = out.copy(loopStart = .5, loopEnd = .5)
        val timing = LoopMix.Vc108Timing(8.0, 1.0, 0.0, incomingLoopSource = .5..1.5,
            incomingLoopReleaseSec = 4.0, incomingRate = 1.25, landingTailEndSec = 16.0, frozenPlan = frozen)
        val plan = LoopMix.Plan(out, inn, 1.0, 1, 2, 1, 4, outLoops = false, inLoops = false,
            nativeIncoming = true, incomingHoldSec = .5, vc108Timing = timing)
        val clock = LoopMix.Clock(plan)
        val outAnalysis = legacyTrack("out", 120.0)
        val inAnalysis = legacyTrack("in", 120.0)
        val bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, outAnalysis, inAnalysis, rateMode, level)
        val requiredIn = assertNotNull(bounds.mandatoryInTo)
        val requiredOut = assertNotNull(bounds.mandatoryOutTo)
        val outRegion = region(bounds.outFrom, bounds.outTo)
        val shortened = region(bounds.inFrom, requiredIn + .250)
        val tooShort = region(bounds.inFrom, requiredIn - .010)
        val stop = clock.releaseAt + .05
        val knots = PlaybackDeckGeometry.buildDeckKnots(plan, clock, sampleRate, outAnalysis, inAnalysis,
            true, stop, 1.0, rateMode, level)
        fun compile(inRegion: LoopRegion): MixOutcome<TransitionScriptV1> {
            val raw = CanonicalGeometryBuilder.canonicalGeometry(plan, clock, knots, outRegion, inRegion, sampleRate, 1f, false, stop)
            val geometry = RecipeInterpreter.freezeVc108DeckRates(frozen, raw, sampleRate)
            val (outRef, inRef) = CanonicalGeometryBuilder.canonicalRegionRefs("out", "in", outRegion, inRegion, sampleRate, geometry)
            return RecipeInterpreter.compileFrozen(assertNotNull(RecipeRegistry.builtIn("F11")), frozen, geometry, outRef, inRef)
        }
        assertTrue(requiredIn > 1.5 + .008 && bounds.inTo > requiredIn + .250)
        assertEquals("prepared_in_pcm_incomplete", PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            outRegion, tooShort, outAnalysis, bounds, inAnalysis))
        assertEquals("prepared_out_pcm_incomplete", PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            region(bounds.outFrom, requiredOut - .010), shortened, outAnalysis, bounds, inAnalysis))
        assertNull(PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            outRegion, shortened, outAnalysis, bounds, inAnalysis))
        val refused = assertIs<MixOutcome.Refused>(compile(tooShort))
        assertEquals("in_loop_or_handover_pcm_incomplete", refused.detail)
        val geometry = assertNotNull(assertIs<MixOutcome.Ok<TransitionScriptV1>>(compile(shortened)).value.renderGeometry)
        assertEquals(1_500.0, assertNotNull(MusicalEventAlignment.sourceAt(geometry.inbound, 4_000.0, sampleRate)), .001,
            "final event anchoring must preserve the physical loop END release")
        assertEquals(4_000.0, assertNotNull(MusicalEventAlignment.sourceAt(geometry.inbound, 6_000.0, sampleRate)), .001)
        assertEquals(requiredIn, geometry.handoverTrackSec + .025 - .250, 2.0 / sampleRate)
        assertTrue(geometry.handoverMixSec < timing.landingTailEndSec!!)
    }

    @Test fun mp3AacThirtyMsDecodedEofShortfallPassesMandatoryCoverageWhileRealShortfallFails() {
        val rateMode = StraightRateMode.RATE_ONE
        val level = SharedDjLevel.FESTIVAL
        val move = Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true,
            incomingLoopStartSec = .5, incomingLoopEndSec = 1.5,
            incomingLoopStartMixSec = .5, incomingLoopReleaseMixSec = 4.0, incomingRate = 1.25)
        val frozen = TransitionPlanV1(planId = "mp3-eof", generation = 1, outTrackId = "out", inTrackId = "in",
            djLevel = CoreDjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 60_000,
            frozenEntryMs = 500, swapDownbeatMs = 66_000, overlapDurationMs = 8_000, barDurationMs = 2_400,
            recipeId = "F11", recipeName = "F11", recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to .5),
            choreography = move)
        val out = LoopMix.Pick(60.0, 60.0, 0, .5, 120.0, 0.0, LoopMix.Check.MASK)
        val inn = out.copy(loopStart = .5, loopEnd = .5)
        val timing = LoopMix.Vc108Timing(8.0, 1.0, 0.0, incomingLoopSource = .5..1.5,
            incomingLoopReleaseSec = 4.0, incomingRate = 1.25, landingTailEndSec = 16.0, frozenPlan = frozen)
        val plan = LoopMix.Plan(out, inn, 1.0, 1, 2, 1, 4, outLoops = false, inLoops = false,
            nativeIncoming = true, incomingHoldSec = .5, vc108Timing = timing)
        val baseOut = legacyTrack("out", 120.0)
        val baseIn = legacyTrack("in", 120.0)
        val nominalBounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, baseOut, baseIn, rateMode, level)
        val requiredOut = assertNotNull(nominalBounds.mandatoryOutTo)
        val requiredIn = assertNotNull(nominalBounds.mandatoryInTo)
        // Container metadata reports 10 ms past the mandatory splice, while real MP3/AAC decoded PCM
        // stops 30 ms earlier than container duration (20 ms before the mandatory boundary).
        val mp3OutAnalysis = baseOut.copy(duration = requiredOut + 0.010)
        val mp3InAnalysis = baseIn.copy(duration = requiredIn + 0.010)
        val mp3Bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, mp3OutAnalysis, mp3InAnalysis, rateMode, level)
        val decodedOutRegion = region(mp3Bounds.outFrom, mp3OutAnalysis.duration - 0.030)
        val decodedInRegion = region(mp3Bounds.inFrom, mp3InAnalysis.duration - 0.030)
        assertNull(PlaybackGeometryQualification.preparedCoverageRefusal(plan, sampleRate,
            decodedOutRegion, decodedInRegion, mp3OutAnalysis, mp3Bounds, mp3InAnalysis))
        assertTrue(PlaybackGeometryQualification.coversPreparedOutgoing(plan, sampleRate,
            decodedOutRegion, mp3OutAnalysis, mp3Bounds))
        assertTrue(PlaybackGeometryQualification.coversPreparedIncoming(plan, sampleRate,
            decodedInRegion, mp3InAnalysis, mp3Bounds))

        // Genuine shortfall well before container EOF (0.5 s short) must remain refused.
        val realShortOut = region(mp3Bounds.outFrom, mp3OutAnalysis.duration - 0.500)
        val realShortIn = region(mp3Bounds.inFrom, mp3InAnalysis.duration - 0.500)
        assertEquals("prepared_out_pcm_incomplete", PlaybackGeometryQualification.preparedCoverageRefusal(
            plan, sampleRate, realShortOut, decodedInRegion, mp3OutAnalysis, mp3Bounds, mp3InAnalysis))
        assertEquals("prepared_in_pcm_incomplete", PlaybackGeometryQualification.preparedCoverageRefusal(
            plan, sampleRate, decodedOutRegion, realShortIn, mp3OutAnalysis, mp3Bounds, mp3InAnalysis))
    }

    @Test fun flaggedQuarterDbDropUsesOneLandingTailInsteadOfEightBarTrimRunway() {
        val a = legacyTrack("out", 92.3076923076915)
        val b = legacyTrack("in", 108.10810810810678)
        val frozen = TransitionPlanV1(planId = "vc126-flag", generation = 5, outTrackId = "out", inTrackId = "in",
            djLevel = CoreDjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 114_615, frozenEntryMs = 26_539, swapDownbeatMs = 134_860,
            overlapDurationMs = 20_800, barDurationMs = 2_600, recipeId = "F1", recipeName = "Drop Swap",
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 19.690, "incomingBeatSec" to .555),
            choreography = Vc108Choreography(DjTechnique.DROP_SWAP, nativeDrop = true, harmonicWash = true,
                melodySwap = true, deckBAutoTrimDb = -.24985695f))
        val input = PlaybackPlanConcretizer.Input(outAnalysis = a, inAnalysis = b, outId = "out", inId = "in",
            sampleRate = sampleRate, djLevel = SharedDjLevel.FESTIVAL,
            preferStraight = true, outSongMap = null, inSongMap = null, sungOut = null, sungIn = null,
            positionSec = 20.0, albumOrder = false, stemsExpected = false)
        val config = PlaybackChoreoPreparation.Configuration(true, true, true, 1L, geometryLevel = input.djLevel)
        val concrete = assertNotNull(PlaybackPlanConcretizer.buildConcreteFromPlanV1(frozen, input, 240.0, 240.0,
            config, PlaybackChoreoPreparation.History(emptyList(), emptyList())))
        val plan = assertNotNull(concrete.plan)
        val clock = LoopMix.Clock(plan)
        assertEquals(4.44, plan.vc108Timing!!.incomingSettleSeconds, .001)
        assertEquals(25.24, clock.elementAt, .001)
        val stop = PlaybackChoreoPreparation.outgoingStopAt(plan, clock)
        val bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, a, b, concrete.straightRateMode,
            SharedDjLevel.FESTIVAL)
        val knots = PlaybackDeckGeometry.buildDeckKnots(plan, clock, sampleRate, a, b, stop > clock.releaseAt, stop,
            1.0, concrete.straightRateMode, SharedDjLevel.FESTIVAL)
        val raw = CanonicalGeometryBuilder.canonicalGeometry(plan, clock, knots, region(bounds.outFrom, bounds.outTo),
            region(bounds.inFrom, bounds.inTo), sampleRate, 1f, true, stop)
        val geometry = RecipeInterpreter.freezeVc108DeckRates(frozen, raw, sampleRate)
        assertEquals(26.0, geometry.handoverMixSec, .001, "landing tail is an absolute end, never an added settle")
        assertTrue(geometry.handoverMixSec >= stop)
    }

    private fun assertClubEngineClock(outBpm: Double, inBpm: Double, coreLevel: CoreDjLevel,
        sharedLevel: SharedDjLevel, technique: DjTechnique?, requireBlendClock: Boolean = false) {
        // Leave room for the legacy approach too: a short runway can legitimately
        // preserve an auto-outro loop instead of opting into the shared clock.
        val duration = if (requireBlendClock) 300.0 else 240.0
        fun exactGrid(id: String, bpm: Double): TrackAnalysisV3 {
            val track = dropSectionTrack(id, bpm, lateDrop = false, durationMs = (duration * 1000).roundToLong())
            val beats = track.beatsMs.indices.map { (it * 60_000.0 / bpm).roundToLong() }
                .takeWhile { it < track.durationMs }
            return track.copy(beatsMs = beats, downbeatsMs = beats.filterIndexed { index, _ -> index % 4 == 0 })
        }
        val outgoing = exactGrid("out", outBpm).copy(loudSectionP90Lufs = -8f)
        val incoming = exactGrid("in", inBpm).copy(loudSectionP90Lufs = -18f)
        // This checks concretization, not portfolio taste. Festival may rank an
        // earned move above the blend, so select the recipe under test explicitly.
        val catalog = if (technique == null) BuiltInRecipeCatalog.entries else
            BuiltInRecipeCatalog.entries.filter { it.id == technique.trueDjRecipeId }
        val choice = assertNotNull(PairPlanner.planPortfolio(PlannerRequest(
            1, outgoing, incoming, djLevel = coreLevel, positionMs = 40_000, preferNoStemVariant = true,
        ), catalog).winner)
        val move = assertNotNull(choice.choreography)
        if (technique != null) assertEquals(technique, move.technique)
        val outLegacy = legacyTrack("out", outBpm, duration)
        val inLegacy = legacyTrack("in", inBpm, duration)
        val input = PlaybackPlanConcretizer.Input(
            outAnalysis = outLegacy, inAnalysis = inLegacy, outId = "out", inId = "in",
            sampleRate = sampleRate, djLevel = sharedLevel, preferStraight = true,
            outSongMap = null, inSongMap = null, sungOut = null, sungIn = null, positionSec = 40.0,
            albumOrder = false, stemsExpected = false,
        )
        val config = PlaybackChoreoPreparation.Configuration(
            enabled = true, overridePhraseScripts = true, retimeEntry = true, seed = 1L, geometryLevel = input.djLevel,
        )
        val history = PlaybackChoreoPreparation.History(moves = emptyList(), recipes = emptyList())
        val concrete = assertNotNull(PlaybackPlanConcretizer.buildConcreteFromPlanV1(choice, input, duration, duration, config, history))
        val plan = assertNotNull(concrete.plan, concrete.fallbackReason)
        val clock = LoopMix.Clock(plan)
        assertEquals(choice.overlapDurationMs / 1000.0, clock.releaseAt, 1e-9)
        assertTrue(clock.releaseAt > move.approachSeconds + choice.barDurationMs * 7 / 1000.0)
        assertTrue(plan.nativeIncoming)
        val runtime = assertNotNull(concrete.transitionPlanV1)
        assertEquals(choice.recipeParams["incomingHoldSec"], runtime.recipeParams["incomingHoldSec"])
        val rateMode = concrete.straightRateMode
        val stop = PlaybackChoreoPreparation.outgoingStopAt(plan, clock)
        val bounds = PlaybackGeometryQualification.decodeRequirements(plan, sampleRate, outLegacy, inLegacy,
            rateMode, sharedLevel)
        assertTrue(bounds.outTo > plan.out.loopStart + move.approachSeconds * (1 + move.outgoingRate) / 2)
        val knots = PlaybackChoreoPreparation.knotsFor(plan, clock, sampleRate, outLegacy, inLegacy, rateMode, sharedLevel)
        assertTrue(bounds.outTo >= knots.outPositionsSec.max() + .5,
            "$outBpm -> $inBpm: $bounds, outgoing knot end=${knots.outPositionsSec.max()}")
        val outRegion = region(bounds.outFrom, bounds.outTo)
        val inRegion = region(bounds.inFrom, bounds.inTo)
        val rawGeometry = CanonicalGeometryBuilder.canonicalGeometry(plan, clock, knots, outRegion, inRegion,
            sampleRate, 1f, highQuality = true, outStopAtSec = stop)
        val blendClock = BlendTempoClock.from(runtime)
        if (requireBlendClock) assertNotNull(blendClock)
        if (blendClock != null) {
            assertEquals(knots.outPositionsSec.max() + .5, bounds.outTo, 1.0 / sampleRate)
            assertEquals(0.0, plan.vc108Timing!!.incomingTempoSettleSeconds)
            assertEquals(GridSource.CLOCK, knots.outGridSource)
            assertEquals(GridSource.CLOCK, knots.inGridSource)
            val withoutEventPins = runtime.copy(recipeParams = runtime.recipeParams -
                setOf(MusicalEventAlignment.OUT_SOURCE_MS, MusicalEventAlignment.IN_SOURCE_MS))
            val integralGeometry = RecipeInterpreter.freezeVc108DeckRates(withoutEventPins, rawGeometry, sampleRate)
            for ((target, raw, frozen) in listOf(Triple(DeckTarget.OUT, rawGeometry.out, integralGeometry.out),
                Triple(DeckTarget.IN, rawGeometry.inbound, integralGeometry.inbound))) {
                for (deck in listOf(raw, frozen)) for (index in deck.knotFrames.indices) {
                    assertEquals(deck.knotPositions.first() + blendClock.advance(target,
                        deck.knotFrames[index] / sampleRate) * sampleRate, deck.knotPositions[index], 1.0)
                }
                for (i in 0..100) {
                    val time = minOf(raw.knotFrames.last(), frozen.knotFrames.last()) / sampleRate * i / 100
                    val expectedMs = (raw.regionStartSec + raw.knotPositions.first() / sampleRate +
                        blendClock.advance(target, time)) * 1000
                    assertEquals(expectedMs, assertNotNull(MusicalEventAlignment.sourceAt(raw, time * 1000, sampleRate)),
                        1000.0 / sampleRate)
                    assertEquals(expectedMs, assertNotNull(MusicalEventAlignment.sourceAt(frozen, time * 1000, sampleRate)),
                        1000.0 / sampleRate)
                }
            }
        }
        val geometry = RecipeInterpreter.freezeVc108DeckRates(runtime, rawGeometry, sampleRate)
        assertTrue(MusicalEventAlignment.evaluate(runtime, geometry, sampleRate).aligned)
        val (outRef, inRef) = CanonicalGeometryBuilder.canonicalRegionRefs(
            runtime.outTrackId, runtime.inTrackId, outRegion, inRegion, sampleRate, geometry,
        )
        val recipe = assertNotNull(concrete.frozenRecipe)
        val result = RecipeInterpreter.compileFrozen(recipe, runtime, geometry, outRef, inRef, useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "$result").value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(9f, rack.deckBAutoTrimDb)
        assertEquals(32 * 60.0 / inBpm, rack.postHandoverTrimGlideSec, 1e-9)
        assertTrue(geometry.handoverMixSec - clock.releaseAt + 1e-9 >= rack.postHandoverTrimGlideSec)
        if (blendClock != null) {
            assertNull(rack.outgoing.tempoRamp)
            assertNull(rack.incoming.tempoRamp)
            assertEquals(1.0, blendClock.rate(DeckTarget.OUT, blendClock.holdSeconds))
            assertEquals(1.0, blendClock.rate(DeckTarget.IN, clock.releaseAt))
            for (bar in 1..4) assertEquals(4 * bar * 60.0 / inBpm,
                clock.inTrackTimeAt(clock.releaseAt + 4 * bar * 60.0 / inBpm) - clock.inTrackTimeAt(clock.releaseAt), 1e-9)
        } else {
            val ramp = assertNotNull(rack.outgoing.tempoRamp)
            assertEquals(0L, ramp.startFrame)
            assertEquals((move.approachSeconds * sampleRate).roundToLong(), ramp.endFrame)
        }
        move.tempoGlide?.takeIf { blendClock == null }?.let { glide ->
            val settle = assertNotNull(rack.incoming.tempoRamp)
            assertEquals((clock.releaseAt * sampleRate).roundToLong(), settle.startFrame)
            assertTrue(kotlin.math.abs((glide.settleSeconds * sampleRate).roundToLong() -
                (settle.endFrame - settle.startFrame)) <= 1)
            assertEquals(1.0, settle.endRate)
        }
    }

    private fun dropSectionTrack(id: String, bpm: Double, lateDrop: Boolean = id == "out",
        durationMs: Long = 240_000L, lateOutDrop: Boolean = false, withCraft: Boolean = false): TrackAnalysisV3 {
        val barMs = (240_000.0 / bpm).roundToLong().coerceAtLeast(1000L)
        val beatMs = barMs / 4L
        val totalBars = (durationMs / barMs).toInt()
        // lateOutDrop: the outgoing drop sits past the planner's absolute exit floor, as a
        // true double drop's anchored exit requires.
        val dropBar = if (lateOutDrop && id == "out") 88 else if (id == "out") 32 else 24
        fun sec(startBar: Int, endBar: Int, type: SectionType, energy: Float) = StructureSectionV3(
            startMs = startBar * barMs, endMs = endBar * barMs,
            startBar = startBar, endBar = endBar, type = type, energy = energy,
        )
        val barStarts = (0 until totalBars).map { it * barMs }
        // Only the true-double-drop case needs craft features; elsewhere the fixture stays
        // exactly the structure-only track the other cases were written against.
        val craft = if (!withCraft) null else com.music.bitchord.djmix.core.contracts.CraftFeaturesV1(
            barStartMs = barStarts, endMs = durationMs,
            phraseOffset = 0, phraseOffset8 = 0, phraseConfidence = 1f,
            subDb = List(totalBars) { bar ->
                when {
                    bar in (dropBar - 4) until dropBar -> -35f
                    bar in dropBar until dropBar + 4 -> -10f
                    else -> -20f
                }
            }, lowMidDb = List(totalBars) { -20f }, midDb = List(totalBars) { -20f },
            highDb = List(totalBars) { -24f }, rmsDb = List(totalBars) { -14f },
            onsetRate = List(totalBars) { 4f }, vocal = List(totalBars) { 0f },
            payoff = List(totalBars) { 0f }, coreRmsDb = -14f,
            payoffs = listOf(com.music.bitchord.djmix.core.contracts.PayoffBar(
                bar = dropBar, timeMs = dropBar * barMs,
                kind = com.music.bitchord.djmix.core.contracts.PayoffKind.DROP,
                score = .9f, subRiseDb = 20f, buildTension = .8f)),
        )
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = 0.9f,
            beatsMs = (0L until durationMs step beatMs).toList(),
            downbeatsMs = (0L until durationMs step barMs).toList(),
            keyCamelot = "8A", keyConfidence = 0.85f, craft = craft,
            vocalPresence50fps = List((durationMs / 20L).toInt()) { 0.05f },
            structure = SongStructureV3(
                sections = if (lateOutDrop && id == "out") listOf(
                    sec(0, 16, SectionType.INTRO, 0.5f),
                    sec(16, dropBar, SectionType.CHORUS, 0.8f),
                    sec(dropBar, dropBar + 11, SectionType.DROP, 0.9f),
                    sec(dropBar + 11, totalBars, SectionType.OUTRO, 0.5f),
                ) else listOf(
                    sec(0, 16, SectionType.INTRO, 0.5f),
                    sec(16, dropBar, SectionType.CHORUS, 0.8f),
                    sec(dropBar, 40, SectionType.DROP, 0.9f),
                    sec(40, if (lateDrop) 96 else totalBars, SectionType.OUTRO, 0.5f),
                ) + if (lateDrop) listOf(
                    sec(96, 100, SectionType.DROP, 0.9f),
                    sec(100, totalBars, SectionType.OUTRO, 0.5f),
                ) else emptyList(),
                phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) },
                drops = emptyList(),
            ),
            silentIntroEndMs = 0L, audibleEndMs = durationMs,
        )
    }

    private fun legacyTrack(id: String, bpm: Double, duration: Double = 240.0): TrackAnalysis {
        val beat = 60.0 / bpm
        val barSec = 4.0 * beat
        val downbeats = buildList {
            var t = 0.0
            while (t <= duration) {
                add(t)
                t += barSec
            }
        }
        val energy = (0..duration.toInt()).map { EnergySample(it.toDouble(), 0.8) }
        val mask = energy.map { 0.05 }
        return TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = id,
            duration = duration,
            bpm = bpm,
            beatInterval = beat,
            beatConfidence = 0.9,
            downbeats = downbeats,
            phraseBoundaries = (0L until (duration * 1000).roundToLong() step (barSec * 8 * 1000).toLong())
                .map { it / 1000.0 },
            firstBeat = 0.0,
            key = "8A",
            keyConfidence = 0.85,
            contentEndTime = duration,
            energyCurve = energy,
            vocalActivityMask = mask,
            vocalProbability = 0.05,
            lowEnergyCurve = energy,
            quality = TrackAnalysis.QUALITY_FULL,
        )
    }

    private fun sharedLevel(core: CoreDjLevel): SharedDjLevel = when (core) {
        CoreDjLevel.SUBTLE -> SharedDjLevel.SUBTLE
        CoreDjLevel.CLUB -> SharedDjLevel.CLUB
        CoreDjLevel.FESTIVAL -> SharedDjLevel.FESTIVAL
    }

    private fun region(fromSec: Double, toSec: Double): LoopRegion {
        val startFrame = (fromSec * sampleRate).toLong().coerceAtLeast(0L)
        val endFrame = ceil(toSec * sampleRate).toLong().coerceAtLeast(startFrame + 1L)
        val frames = (endFrame - startFrame).toInt()
        return LoopRegion(FloatArray(frames), FloatArray(frames), startFrame.toDouble() / sampleRate)
    }

    @Test
    fun adoptionAtMapsThroughRampedMixClockNotRawSourceSeconds() {
        val out = LoopMix.Pick(160.0, 168.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK)
        val inBeatSec = 60.0 / 129.6
        val inn = out.copy(loopStart = 16.0, loopEnd = 16.0 + 16 * inBeatSec, beatSec = inBeatSec, bpm = 129.6)
        val plan = LoopMix.Plan(out, inn, 1.0, 4, 8, 4, 16, targetBpmOverride = null)
        val clock = LoopMix.Clock(plan)
        val v1 = TransitionPlanV1(
            planId = "ramped-f1", generation = 1L, outTrackId = "out", inTrackId = "in",
            djLevel = CoreDjLevel.FESTIVAL, geometry = TransitionGeometry.LOOP,
            frozenExitMs = 160_000L, frozenEntryMs = 16_000L, swapDownbeatMs = 190_000L,
            overlapDurationMs = 32_000L, barDurationMs = 2_000L,
            recipeId = "F1", recipeName = requireNotNull(RecipeRegistry.byId("F1")).name,
        )

        val late = LoopMix.Clock(PlaybackPlanConcretizer.applyAdoptionAtOverride(plan, v1))
        val expectedLate = clock.beatTimes[60].takeIf { it < clock.releaseAt - 2.0 } ?: clock.releaseAt
        assertEquals(expectedLate, late.adoptionAt)
        assertTrue(kotlin.math.abs(late.adoptionAt - 30.0) > 0.01)

        val earlier = LoopMix.Clock(PlaybackPlanConcretizer.applyAdoptionAtOverride(plan, v1.copy(swapDownbeatMs = 184_000L)))
        assertEquals(clock.beatTimes[48], earlier.adoptionAt)
        assertTrue(kotlin.math.abs(earlier.adoptionAt - 24.0) > 0.01)
    }

    @Test
    fun lateRiserSwapDelaysAdoptionAndKeepsTheMusicalHandoff() {
        for ((recipeId, level, overlapMs) in listOf(
            Triple("F1", CoreDjLevel.FESTIVAL, 32_000L),
            Triple("C7", CoreDjLevel.CLUB, 16_000L),
        )) {
            val input = PlaybackPlanConcretizer.Input(
                outId = "out", inId = "in",
                outAnalysis = legacyTrack("out", 120.0), inAnalysis = legacyTrack("in", 120.0),
                outSongMap = null, inSongMap = null, sungOut = null, sungIn = null,
                djLevel = sharedLevel(level), sampleRate = sampleRate, positionSec = 0.0,
                albumOrder = false, stemsExpected = false,
            )
            val config = PlaybackChoreoPreparation.Configuration(
                enabled = false, overridePhraseScripts = true, retimeEntry = true, seed = 1L, geometryLevel = input.djLevel,
            )
            val history = PlaybackChoreoPreparation.History(moves = emptyList(), recipes = emptyList())
            val exitMs = 160_000L
            val v1 = TransitionPlanV1(
                planId = recipeId, generation = 1L, outTrackId = "out", inTrackId = "in",
                djLevel = level, geometry = TransitionGeometry.LOOP,
                frozenExitMs = exitMs, frozenEntryMs = 16_000L,
                swapDownbeatMs = exitMs + overlapMs - 2_000L, overlapDurationMs = overlapMs, barDurationMs = 2_000L,
                recipeId = recipeId, recipeName = requireNotNull(RecipeRegistry.byId(recipeId)).name,
            )
            fun concretize(plan: TransitionPlanV1): PlaybackPlanConcretizer.ConcretePlan =
                assertNotNull(PlaybackPlanConcretizer.buildConcreteFromPlanV1(plan, input, 240.0, 240.0, config, history))
            val baseline = assertNotNull(concretize(v1.copy(swapDownbeatMs = exitMs)).plan)
            val concrete = concretize(v1)
            val plan = assertNotNull(concrete.plan)
            val clock = LoopMix.Clock(plan)

            assertNull(baseline.adoptionAtOverrideSec)
            assertEquals(baseline.copy(adoptionAtOverrideSec = clock.releaseAt), plan)
            assertEquals(plan, concrete.v2Prep?.plan)
            assertEquals(LoopMix.Clock(baseline).handoffAt, clock.handoffAt)
            assertEquals(clock.releaseAt, clock.adoptionAt)
            assertTrue(clock.adoptionAt > clock.handoffAt + 0.5)
        }
    }

    @Test
    fun dropRecipesConcretizeDeterministicallyOnBothBpmPairs() {
        val cases = listOf(
            Triple("F1", TransitionGeometry.STRAIGHT, CoreDjLevel.FESTIVAL),
            Triple("F8", TransitionGeometry.BRIDGE, CoreDjLevel.FESTIVAL),
            Triple("F11", TransitionGeometry.STRAIGHT, CoreDjLevel.CLUB),
        )
        for ((outBpm, inBpm) in listOf(124.0 to 124.0, 126.0 to 124.0)) {
            val outLegacy = legacyTrack("out", outBpm)
            val inLegacy = legacyTrack("in", inBpm)
            for ((recipeId, expectedGeometry, level) in cases) {
                // Only the true-double-drop case needs the outgoing drop past the exit floor
                // and verified craft drops on both sides.
                val outV3 = dropSectionTrack("out", outBpm, lateOutDrop = recipeId == "F8",
                    withCraft = recipeId == "F8")
                val inV3 = dropSectionTrack("in", inBpm, withCraft = recipeId == "F8")
                val entry = requireNotNull(BuiltInRecipeCatalog.byId(recipeId))
                val request = PlannerRequest(
                    1L, outV3, inV3, djLevel = level, positionMs = 0L, preferNoStemVariant = true,
                )
                val outcome = PairPlanner.plan(request, listOf(entry))
                val v1 = when (outcome) {
                    is MixVerdict.Planned -> outcome.plan
                    is MixVerdict.Floor -> outcome.plan ?: error("$recipeId ${outBpm}->$inBpm floor has no plan: ${outcome.detail}")
                    is MixVerdict.AbstainGapless -> error("$recipeId ${outBpm}->$inBpm abstained ${outcome.reason}: ${outcome.detail}")
                    is MixVerdict.ThermalDeferred -> error("$recipeId ${outBpm}->$inBpm thermally deferred ${outcome.reason}")
                }
                assertTrue(v1.recipeId == recipeId, "$recipeId ${outBpm}->$inBpm got ${v1.recipeId}")
                val allowedGeometries = if (recipeId == "F1") {
                    setOf(TransitionGeometry.STRAIGHT, TransitionGeometry.LOOP)
                } else if (recipeId == "F8") {
                    setOf(TransitionGeometry.STRAIGHT)
                } else setOf(expectedGeometry)
                assertTrue(v1.geometry in allowedGeometries, "$recipeId ${outBpm}->$inBpm geometry ${v1.geometry}")

                val shared = sharedLevel(level)
                val input = PlaybackPlanConcretizer.Input(
                    outId = "out", inId = "in",
                    outAnalysis = outLegacy, inAnalysis = inLegacy,
                    outSongMap = null, inSongMap = null,
                    sungOut = null, sungIn = null, djLevel = shared,
                    sampleRate = sampleRate, positionSec = 0.0,
                    albumOrder = false, stemsExpected = false,
                    preferStraight = false, preferNoStemVariant = true, caps = 0,
                )
                val configuration = PlaybackChoreoPreparation.Configuration(
                    enabled = true, overridePhraseScripts = true, retimeEntry = true,
                    seed = 1L, geometryLevel = shared,
                )
                val history = PlaybackChoreoPreparation.History(moves = emptyList(), recipes = emptyList())
                val concrete = assertNotNull(
                    PlaybackPlanConcretizer.buildConcreteFromPlanV1(
                        v1, input, 240.0, 240.0, configuration, history,
                    ),
                    "$recipeId ${outBpm}->$inBpm concretize null: ${v1}",
                )
                val plan = assertNotNull(concrete.plan, "$recipeId ${outBpm}->$inBpm plan null ${concrete.fallbackReason}")
                if (recipeId == "F8") {
                    // PB-4: the stamped 20-bar ceiling must actually reach the concretized
                    // plan (the generic 16-bar clamp runs first), and the stamp survives.
                    assertEquals(1.0, v1.recipeParams["trueDoubleDrop"],
                        "$recipeId ${outBpm}->$inBpm stamped true double drop")
                    assertEquals(20, plan.totalBars, "$recipeId ${outBpm}->$inBpm totalBars reaches the stamped 20")
                }
                val runtimePlan = assertNotNull(concrete.transitionPlanV1)
                val clock = LoopMix.Clock(plan)
                assertTrue(
                    abs(clock.releaseAt - runtimePlan.overlapDurationMs / 1000.0) <= 1e-6,
                    "$recipeId ${outBpm}->$inBpm release ${clock.releaseAt} vs ${runtimePlan.overlapDurationMs / 1000.0}",
                )

                // Mirror the production glue: real deck knots, then canonical
                // geometry with loopStartFrame/loopEndFrame derived from them.
                val outStop = PlaybackChoreoPreparation.outgoingStopAt(plan, clock)
                val tailRate = if (clock.beats >= 1) {
                    (plan.out.beatSec / (clock.beatTimes[clock.beats] - clock.beatTimes[clock.beats - 1])
                        .coerceAtLeast(1e-6)).coerceIn(0.85, 1.15)
                } else 1.0
                val outHasTail = !plan.outLoops && outStop > clock.releaseAt + 1e-6
                val knots = PlaybackDeckGeometry.buildDeckKnots(
                    plan, clock, sampleRate, outLegacy, inLegacy,
                    outHasTail, outStop, tailRate, straightRateMode = null, level = shared,
                )
                val bounds = PlaybackGeometryQualification.decodeRequirements(
                    plan, sampleRate, outLegacy, inLegacy, straightRateMode = null, level = shared,
                )
                val outRegion = region(bounds.outFrom, bounds.outTo)
                val inRegion = region(bounds.inFrom, bounds.inTo)
                val inLevel = PlaybackGeometryQualification.regionalIncomingLevel(
                    plan, outRegion, inRegion, sampleRate, 1f,
                )
                val rawGeometry = CanonicalGeometryBuilder.canonicalGeometry(
                    plan, clock, knots, outRegion, inRegion, sampleRate, inLevel,
                    highQuality = true, outStopAtSec = outStop,
                )
                val geometry = RecipeInterpreter.freezeVc108DeckRates(runtimePlan, rawGeometry, sampleRate)
                if (recipeId == "F8") {
                    // Both decks sit exactly on their verified drops at the strike frame.
                    val strikeFrame = (runtimePlan.swapDownbeatMs - runtimePlan.frozenExitMs) / 1000.0 * sampleRate
                    fun knotAt(deck: com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1, srcMs: Double, what: String) {
                        val idx = deck.knotFrames.indices.minByOrNull { abs(deck.knotFrames[it] - strikeFrame) }
                        assertNotNull(idx, "$recipeId ${outBpm}->$inBpm $what knot at strike")
                        assertTrue(abs(deck.knotFrames[idx] - strikeFrame) <= 2.0,
                            "$recipeId ${outBpm}->$inBpm $what knot frame ${deck.knotFrames[idx]} vs strike $strikeFrame")
                        val srcSec = deck.regionStartSec + deck.knotPositions[idx] / sampleRate
                        assertTrue(abs(srcSec * 1000.0 - srcMs) <= 40.0,
                            "$recipeId ${outBpm}->$inBpm $what knot source ${srcSec * 1000.0} vs drop $srcMs")
                    }
                    knotAt(geometry.out, runtimePlan.recipeParams["strikeOutSourceMs"] ?: -1.0, "out")
                    knotAt(geometry.inbound, runtimePlan.recipeParams["strikeInSourceMs"] ?: -1.0, "in")
                }
                if (v1.geometry == TransitionGeometry.LOOP) {
                    assertTrue(plan.out.bars == 2 || plan.out.bars == 4, "outgoing loop must be 2 or 4 bars")
                    assertEquals(plan.out.bars * 4.0 * plan.out.beatSec,
                        plan.out.loopEnd - plan.out.loopStart, 1e-6, "loop marker span must match its beat count")
                    assertTrue(
                        geometry.out.loopEndFrame > geometry.out.loopStartFrame,
                        "$recipeId ${outBpm}->$inBpm LOOP needs out loop frames",
                    )
                }
                val (outRef, inRef) = CanonicalGeometryBuilder.canonicalRegionRefs(
                    runtimePlan.outTrackId, runtimePlan.inTrackId, outRegion, inRegion, sampleRate, geometry,
                )
                val recipe = concrete.frozenRecipe ?: requireNotNull(RecipeRegistry.builtIn(recipeId))
                val compileOutcome = RecipeInterpreter.compileFrozen(
                    recipe, runtimePlan, geometry, outRef, inRef, useNoStemVariant = true,
                )
                val compiled = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
                    compileOutcome,
                    "$recipeId ${outBpm}->$inBpm compileFrozen failed: $compileOutcome",
                ).value
                val guardOutcome = ScriptExecutionGuard.validate(compiled)
                assertIs<MixOutcome.Ok<TransitionScriptV1>>(
                    guardOutcome,
                    "$recipeId ${outBpm}->$inBpm ScriptExecutionGuard.validate failed: $guardOutcome",
                )
            }
        }
    }

    /**
     * vc104 Stage 1A: a plan the core planner froze as beat-matched within the FESTIVAL stretch
     * budget (9.3%) must concretize. Before the fix the shared StraightRatePolicy used a stricter
     * 8% cap, forced RATE_ONE, and returned `canonical_frozen_geometry_unavailable:F3/F12` on
     * oxy->burningup (anchor2) and burningup->oxy (g09).
     */
    @Test
    fun ninePercentBeatmatchedStraightRecipesConcretizeInsteadOfFailingGeometry() {
        val outBpm = 153.8461538461536
        val inBpm = 139.53488372093264
        val outV3 = dropSectionTrack("out", outBpm)
        val inV3 = dropSectionTrack("in", inBpm)
        val outLegacy = legacyTrack("out", outBpm)
        val inLegacy = legacyTrack("in", inBpm)
        // Both native moves consume separated drums; this test exercises their tempo geometry.
        for (recipeId in listOf("F3", "F12")) {
            val entry = requireNotNull(BuiltInRecipeCatalog.byId(recipeId))
            val request = PlannerRequest(
                1L, outV3, inV3, djLevel = CoreDjLevel.FESTIVAL, positionMs = 0L,
                preferNoStemVariant = false,
            )
            val v1 = when (val verdict = PairPlanner.plan(request, listOf(entry))) {
                is MixVerdict.Planned -> verdict.plan
                is MixVerdict.Floor -> verdict.plan ?: error("$recipeId plan floor has no plan: ${verdict.detail}")
                is MixVerdict.AbstainGapless -> error("$recipeId plan abstained ${verdict.reason}: ${verdict.detail}")
                is MixVerdict.ThermalDeferred -> error("$recipeId plan thermally deferred ${verdict.reason}")
            }
            assertTrue(v1.recipeId == recipeId, "$recipeId got ${v1.recipeId}")
            assertEquals(TransitionGeometry.STRAIGHT, v1.geometry)
            assertNotNull(v1.choreography?.tempoGlide)
            assertTrue(
                kotlin.math.abs(
                    (inBpm / com.music.bitchord.playback.smart.alignTempoOctave(outBpm, inBpm)) / outBpm - 1.0,
                ) > 0.08,
                "fixture must exercise a gap the old 8% cap rejected",
            )

            val shared = SharedDjLevel.FESTIVAL
            val input = PlaybackPlanConcretizer.Input(
                outId = "out", inId = "in",
                outAnalysis = outLegacy, inAnalysis = inLegacy,
                outSongMap = null, inSongMap = null, sungOut = null, sungIn = null,
                djLevel = shared, sampleRate = sampleRate, positionSec = 0.0,
                albumOrder = false, stemsExpected = true, preferStraight = false,
                preferNoStemVariant = false, caps = 0,
            )
            val configuration = PlaybackChoreoPreparation.Configuration(
                enabled = true, overridePhraseScripts = true, retimeEntry = true,
                seed = 1L, geometryLevel = shared,
            )
            val history = PlaybackChoreoPreparation.History(moves = emptyList(), recipes = emptyList())
            val concrete = assertNotNull(
                PlaybackPlanConcretizer.buildConcreteFromPlanV1(v1, input, 240.0, 240.0, configuration, history),
            )
            assertNotNull(
                concrete.plan,
                "$recipeId concretization must succeed, not '${concrete.fallbackReason}'",
            )
            assertTrue(
                concrete.fallbackReason != "canonical_frozen_geometry_unavailable:$recipeId",
                "$recipeId must not fail with canonical_frozen_geometry_unavailable",
            )
        }
    }
}
