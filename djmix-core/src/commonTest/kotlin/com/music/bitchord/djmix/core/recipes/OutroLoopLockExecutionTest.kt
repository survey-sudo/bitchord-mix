package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.QuantizedLoopSlice
import com.music.bitchord.djmix.core.planner.lockOutroLoop
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A real outro bar is rarely the track's average bar. A captured 2575 ms / 4-beat loop on a pair whose
 * mix bar is 2648.151 ms (owner flag ap7, 93.02 -> 88.24 BPM, 15.68 s approach) used to loop at the
 * planner's average-BPM rate: 5.13 ms of slip per bar, a 15 ms strike error and a refused handover.
 */
class OutroLoopLockExecutionTest {
    private val sr = 48_000
    private val exit = 118_765L
    private val loopStart = 134_265L
    private val loopEnd = 136_840L
    private val loopLength = (loopEnd - loopStart).toDouble()
    private val mixBar = 2648.151
    private val beat = mixBar / 4
    private val outBpm = 93.02325581395355
    private val inBpm = 88.23529411764618
    private val averageRate = 60_000 / (outBpm * beat)
    private val approach = 15_682L
    private val release = 58_052L
    private val beforeStrike = (7 * mixBar).roundToLong()
    private val slice = QuantizedLoopSlice(loopStart, loopEnd, 4)

    @Test fun firstWrapUsesTheSameHalfFrameAgreementAsTheExecutionGuard() {
        val end = 1_628_160L
        assertEquals(end.toDouble(), outgoingReleaseFrame(1_628_159.6999999983, end))
        assertEquals(end.toDouble(), outgoingReleaseFrame(end - .5, end))
        assertEquals(end - .51, outgoingReleaseFrame(end - .51, end))
        assertEquals(end + .25, outgoingReleaseFrame(end + .25, end))
        assertEquals(end - .25, outgoingReleaseFrame(end - .25, null))
    }

    private fun lock() = assertNotNull(lockOutroLoop(slice, exit, approach, release, beforeStrike, beat, averageRate,
        runwayEnd = exit + 1_000_000L))

    @Test
    fun lockedLoopCyclesAreExactlyOneMixBarAndStrikeLandsOnABoundary() {
        // The unlocked plan reproduces the reported drift.
        assertTrue(abs(loopLength / averageRate - mixBar) > 5.0, "unlocked cycle must drift ~5 ms per bar")

        val lock = lock()
        val cycle = loopLength / lock.outgoingRate
        assertEquals(mixBar, cycle, 1e-6, "one loop cycle is exactly one mix bar")
        assertTrue(abs(lock.approachMs - approach) <= 120, "approach is only trimmed by a few ms: ${lock.approachMs}")
        assertEquals(lock.approachMs - approach, lock.releaseMs - release, "release moves with the approach")
        assertTrue(lock.loopStartMixMs >= lock.approachMs, "loop engages after the glide, never before it")

        val cycles = (lock.loopReleaseMixMs - lock.loopStartMixMs) / cycle
        assertEquals(cycles.roundToLong().toDouble(), cycles, 1e-6, "loop release is a whole number of cycles")
        assertTrue(lock.loopReleaseMixMs <= lock.releaseMs)

        val lead = lock.approachMs * (1 + lock.outgoingRate) / 2
        val strikeIntoLoop = exit + lead + beforeStrike * lock.outgoingRate - loopStart
        val phase = strikeIntoLoop % loopLength
        val offBoundary = if (phase > loopLength / 2) phase - loopLength else phase
        assertTrue(abs(offBoundary) <= 3.0, "strike is ${offBoundary} ms off a loop boundary")
        // Plan rounds to whole ms, geometry wraps on frames: just before a wrap they read opposite sides.
        assertTrue(offBoundary !in -.65..0.08, "strike must not sit on the wrap hazard: $offBoundary")
    }

    @Test
    fun loopIsLeftAloneWhenItsCycleIsNotAMixBar() {
        // A loop 20% longer than the mix bar is not a tempo this deck can be moved to: keep the unlocked plan.
        val far = QuantizedLoopSlice(loopStart, loopStart + (loopLength * 1.2).roundToLong(), 4)
        assertNull(lockOutroLoop(far, exit, approach, release, beforeStrike, beat, averageRate, exit + 1_000_000L))
    }

    private fun track(id: String, bpm: Double, first: Double, count: Int): TrackAnalysisV3 {
        val step = 60_000.0 / bpm
        val beats = (-count..count).map { (first + it * step).roundToLong() }.filter { it > 0 }
        return TrackAnalysisV3(trackId = id, durationMs = 400_000, bpm = bpm, gridConfidence = .95f,
            analysisLevel = AnalysisLevel.FULL, beatsMs = beats, downbeatsMs = beats.filterIndexed { i, _ -> i % 4 == 0 },
            structure = SongStructureV3(sections = listOf(StructureSectionV3(0, 400_000, type = SectionType.INSTRUMENTAL,
                energy = .75f)), drops = listOf(DropEventV3(300_000)), phrases = emptyList()))
    }

    private class Built(val plan: TransitionPlanV1, val geometry: RenderGeometryV1, val out: TrackAnalysisV3, val inn: TrackAnalysisV3)

    /** Planner-shaped plan + nominal geometry for ap7, carrying the locked rate/approach/loop numbers. */
    private fun build(): Built {
        val lock = lock()
        val entryMs = 20_000L
        val inBeat = 60_000.0 / inBpm
        val incomingRate = inBeat / beat
        val hold = lock.approachMs / 1000.0
        val strikeMs = lock.approachMs + beforeStrike
        val move = Vc108Choreography(DjTechnique.DROP_SWAP, outgoingRate = lock.outgoingRate, incomingRate = incomingRate,
            approachSeconds = lock.approachMs / 1000.0, beatMatched = true, nativeDrop = false,
            outgoingLoopStartSec = loopStart / 1000.0, outgoingLoopEndSec = loopEnd / 1000.0,
            outgoingLoopStartMixSec = lock.loopStartMixMs / 1000.0, outgoingLoopReleaseMixSec = lock.loopReleaseMixMs / 1000.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn(DjTechnique.DROP_SWAP.trueDjRecipeId))
        val base = TransitionPlanV1(planId = "ap7-lock", generation = 1, outTrackId = "out", inTrackId = "in",
            djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exit, frozenEntryMs = entryMs,
            swapDownbeatMs = exit + strikeMs, overlapDurationMs = lock.releaseMs, barDurationMs = mixBar.roundToLong(),
            recipeId = recipe.id, recipeName = recipe.name,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to hold, "incomingBeatSec" to inBeat / 1000.0),
            choreography = move)
        val out = track("out", outBpm, loopStart.toDouble(), 600).copy(
            beatsMs = (-300..300).map { (loopStart + it * loopLength / 4).roundToLong() }.filter { it > 0 })
        val inn = track("in", inBpm, entryMs.toDouble(), 300)
        val plan = MusicalEventAlignment.freeze(base, out, inn)

        val release = lock.releaseMs / 1000.0
        val outOrigin = 100.0
        val outP0 = (exit / 1000.0 - outOrigin) * sr
        val inOrigin = 10.0
        val inP0 = (entryMs / 1000.0 - inOrigin) * sr
        val handoverMix = release + 1.0
        val inLast = inP0 + (handoverMix - hold) * sr * incomingRate
        val handoverTrack = inOrigin + inLast / sr
        val outDeck = DeckRenderSetupV1(regionStartSec = outOrigin, frameCount = 4_000_000,
            loopStartFrame = ((loopStart / 1000.0 - outOrigin) * sr).roundToLong(),
            loopEndFrame = ((loopEnd / 1000.0 - outOrigin) * sr).roundToLong(), releaseAtFrame = null,
            knotFrames = listOf(0.0, release * sr), knotPositions = listOf(outP0, outP0 + release * sr * lock.outgoingRate),
            runOn = false, stopAtMixSec = release + 2.0, prerollSec = 0.025, levelGain = 1f, fadeOutTrackSec = null)
        val inDeck = DeckRenderSetupV1(regionStartSec = inOrigin, frameCount = 4_000_000, loopStartFrame = 0, loopEndFrame = 0,
            releaseAtFrame = null, knotFrames = listOf(0.0, hold * sr, handoverMix * sr),
            knotPositions = listOf(inP0, inP0, inLast), runOn = true, stopAtMixSec = release + 1.05, prerollSec = 0.025,
            levelGain = 1f, fadeOutTrackSec = handoverTrack)
        val geometry = RenderGeometryV1(out = outDeck, inbound = inDeck, handoverMixSec = handoverMix,
            handoverTrackSec = handoverTrack, incomingStartMixSec = 0.5,
            incomingStartTrackSec = maxOf(0.0, handoverTrack - (release + 0.5)), highQuality = true)
        return Built(plan, geometry, out, inn)
    }

    @Test
    fun frozenGeometryKeepsTheStrikeOnTheLoopAndKicksOnTheIncomingBeatsAcrossEveryCycle() {
        val built = build()
        val frozen = RecipeInterpreter.freezeVc108DeckRates(built.plan, built.geometry, sr)

        val aligned = MusicalEventAlignment.evaluate(built.plan, frozen, sr)
        assertTrue(aligned.aligned, "$aligned")
        assertTrue(abs(assertNotNull(aligned.outgoingErrorMs)) <= 1.5, "strike error ${aligned.outgoingErrorMs} ms (was 15.154)")
        assertEquals(0.0, assertNotNull(aligned.incomingErrorMs), 1000.0 / sr)

        val lags = MusicalEventAlignment.beatLagsMs(built.plan, frozen, built.out, built.inn, sr)
        assertTrue(lags.size >= 8, "expected a lag observation per beat across the overlap, got ${lags.size}")
        assertTrue(lags.all { abs(it) <= 3.0 }, "kick lag must stay bounded: $lags")
        // Unlocked, the loop slipped 5 ms per bar: 16 bars = 80 ms. Locked is constant; the beat lists are
        // whole-millisecond, so allow their rounding (+-0.5 ms per deck) and nothing cumulative.
        assertTrue(lags.max() - lags.min() <= 1.5, "no cumulative slip across cycles: ${lags.min()}..${lags.max()}")
    }

    @Test
    fun lockedOutroCompilesAndPassesTheFrozenGuards() {
        val built = build()
        val frozen = RecipeInterpreter.freezeVc108DeckRates(built.plan, built.geometry, sr)
        val recipe = assertNotNull(RecipeRegistry.builtIn(DjTechnique.DROP_SWAP.trueDjRecipeId))
        val fixture = CanonicalFixture()
        val compiled = RecipeInterpreter.compileFrozen(recipe, built.plan, frozen,
            fixture.region(DeckTarget.OUT, frozen), fixture.region(DeckTarget.IN, frozen), useNoStemVariant = true)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(compiled, "$compiled").value
        assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, built.plan))
    }
}
