package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemMath
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.shouldFallbackToErbUnmasker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 8C: residualRatio preservation, fixed 20 s window, and ERB fallback wiring. */
class Vc168StemResidualErbFallbackTest {
    private val rate = 8_000

    private fun stemSet(
        frames: Int,
        startSec: Double,
        residualRatio: Double,
        confidence: Float,
        kinds: List<StemKind> = StemKind.entries,
    ): StemSet {
        val left = kinds.associateWith { FloatArray(frames) { 0.01f } }
        val right = kinds.associateWith { FloatArray(frames) { 0.01f } }
        return StemSet(
            sampleRate = rate,
            frames = frames,
            regionStartSec = startSec,
            left = left,
            right = right,
            stemCount = if (kinds.size >= 4) 4 else 2,
            confidence = confidence,
            residualRatio = residualRatio,
        )
    }

    private fun plan(technique: DjTechnique? = DjTechnique.PHRASE_BLEND, requiresVocalStem: Boolean = false) =
        TransitionPlanV1(
            planId = "p",
            generation = 1L,
            outTrackId = "out",
            inTrackId = "in",
            djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 60_000L,
            frozenEntryMs = 0L,
            swapDownbeatMs = 68_000L,
            overlapDurationMs = 16_000L,
            barDurationMs = 2_000L,
            recipeId = "S2",
            recipeName = "Bass swap",
            choreography = technique?.let { Vc108Choreography(it, requiresVocalStem = requiresVocalStem) },
        )

    @Test
    fun sliceStemSetPreservesResidualRatioAndConfidence() {
        val stems = stemSet(frames = rate * 2, startSec = 10.0, residualRatio = 0.31, confidence = 0.42f)
        val sliced = requireNotNull(StemWindowPlanner.sliceStemSet(stems, 10.5, 11.5))
        assertEquals(rate, sliced.frames)
        assertEquals(10.5, sliced.regionStartSec, 1e-9)
        assertEquals(0.31, sliced.residualRatio, 1e-9)
        assertEquals(0.42f, sliced.confidence, 1e-6f)
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(sliced))
    }

    @Test
    fun padOverlapStemsPreservesResidualRatioAndConfidence() {
        val region = LoopRegion(FloatArray(rate * 2), FloatArray(rate * 2), 10.0)
        val overlap = stemSet(frames = rate, startSec = 11.0, residualRatio = 0.37, confidence = 0.44f)
        val padded = StemWindowPlanner.padOverlapStems(region, overlap, rate)
        assertEquals(region.left.size, padded.frames)
        assertEquals(10.0, padded.regionStartSec, 1e-9)
        assertEquals(0.37, padded.residualRatio, 1e-9)
        assertEquals(0.44f, padded.confidence, 1e-6f)
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(padded))

        val composed = StemWindowPlanner.compositeStemSetForRegion(region, overlap, rate)
        assertEquals(0.37, composed.residualRatio, 1e-9)
        assertEquals(0.44f, composed.confidence, 1e-6f)
    }

    @Test
    fun shouldFallbackStemsToErbUnmaskerMatchesSharedContractBoundaries() {
        assertFalse(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(null))
        assertFalse(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.0, 1.0f)))
        assertFalse(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.2499, 0.9f)))
        assertFalse(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.0, 0.55f)))
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.25, 1.0f)))
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.0, 0.5499f)))
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, Double.NaN, 1.0f)))
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.0, Float.NaN)))
        // Valid 2-stem umxhq2 (confidence 0.5, residual 0.0) stays usable; degraded 2-stem falls back.
        assertFalse(
            StemWindowPlanner.shouldFallbackStemsToErbUnmasker(
                stemSet(rate, 0.0, 0.0, 0.5f, kinds = listOf(StemKind.VOCALS, StemKind.OTHER)),
            ),
        )
        assertTrue(
            StemWindowPlanner.shouldFallbackStemsToErbUnmasker(
                stemSet(rate, 0.0, 0.0, 0.30f, kinds = listOf(StemKind.VOCALS, StemKind.OTHER)),
            ),
        )
        // Mirrors StemSet.shouldFallbackToErbUnmasker.
        for ((residual, confidence) in listOf(
            0.05 to 0.9f, 0.25 to 0.9f, 0.05 to 0.45f, 0.05 to 0.55f, Double.POSITIVE_INFINITY to 0.9f,
        )) {
            val stems = stemSet(rate, 0.0, residual, confidence)
            assertEquals(
                "residual=$residual confidence=$confidence",
                stems.shouldFallbackToErbUnmasker(),
                StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stems),
            )
        }
    }

    @Test
    fun boundedTwentySecStemWindowStaysWithinRegionAndKeepsFullWidthWhenPossible() {
        assertEquals(90.0 to 110.0, StemWindowPlanner.boundedTwentySecStemWindow(100.0, 60.0, 140.0))
        assertEquals(60.0 to 80.0, StemWindowPlanner.boundedTwentySecStemWindow(65.0, 60.0, 140.0))
        assertEquals(60.0 to 80.0, StemWindowPlanner.boundedTwentySecStemWindow(-10.0, 60.0, 140.0))
        assertEquals(120.0 to 140.0, StemWindowPlanner.boundedTwentySecStemWindow(135.0, 60.0, 140.0))
        assertEquals(120.0 to 140.0, StemWindowPlanner.boundedTwentySecStemWindow(1_000.0, 60.0, 140.0))
        // Region shorter than 20 s yields the whole region.
        assertEquals(100.0 to 112.0, StemWindowPlanner.boundedTwentySecStemWindow(106.0, 100.0, 112.0))
        assertEquals(100.0 to 120.0, StemWindowPlanner.boundedTwentySecStemWindow(110.0, 100.0, 120.0))
        // Non-finite centre falls back to a centred window inside the region.
        assertEquals(90.0 to 110.0, StemWindowPlanner.boundedTwentySecStemWindow(Double.NaN, 60.0, 140.0))
        // Degenerate/empty regions collapse to a finite point instead of NaN.
        assertEquals(10.0 to 10.0, StemWindowPlanner.boundedTwentySecStemWindow(10.0, 10.0, 10.0))
        assertEquals(20.0 to 20.0, StemWindowPlanner.boundedTwentySecStemWindow(10.0, 20.0, 10.0))
        assertEquals(0.0 to 0.0, StemWindowPlanner.boundedTwentySecStemWindow(10.0, Double.NaN, Double.NaN))
        assertEquals(StemMath.FIXED_WINDOW_SECONDS, 20.0, 1e-9)

        for (center in listOf(-50.0, 0.0, 5.0, 19.99, 30.0, 59.5, 60.0, 500.0, Double.NaN)) {
            for ((start, end) in listOf(0.0 to 60.0, 60.0 to 140.0, 100.0 to 112.0, 100.0 to 120.0)) {
                val (from, to) = StemWindowPlanner.boundedTwentySecStemWindow(center, start, end)
                assertTrue("finite for center=$center region=$start..$end", from.isFinite() && to.isFinite())
                assertTrue("start >= region start", from >= start - 1e-9)
                assertTrue("end <= region end", to <= end + 1e-9)
                assertTrue("start <= end", from <= to + 1e-9)
                assertTrue(
                    "width <= min(20, region)",
                    to - from <= minOf(StemMath.FIXED_WINDOW_SECONDS, end - start) + 1e-9,
                )
            }
        }
    }

    @Test
    fun stemRegionRefCarriesQualityFromStemSetAndDrivesErbFallbackDecision() {
        val region = LoopRegion(FloatArray(rate * 2), FloatArray(rate * 2), 10.0)
        val noisy = stemSet(
            frames = region.left.size,
            startSec = region.start,
            residualRatio = 0.30,
            confidence = 0.8f,
            kinds = StemKind.entries,
        )
        val refs: List<StemRegionRef> = stemRegionRefsWithQuality("in", DeckTarget.IN, region, noisy, rate)
        assertEquals(StemKind.entries.size, refs.size)
        assertTrue(refs.all {
            it.deck == DeckTarget.IN && it.trackId == "in" &&
                it.confidence == 0.8f && it.residualRatio == 0.30 &&
                it.startMs == 10_000L && it.endMs == 12_000L && it.sampleRateHz == rate
        })
        assertTrue(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(noisy))

        val clean = stemSet(region.left.size, region.start, residualRatio = 0.05, confidence = 0.9f)
        val cleanRefs = stemRegionRefsWithQuality("in", DeckTarget.IN, region, clean, rate)
        assertTrue(cleanRefs.all { it.confidence == 0.9f && it.residualRatio == 0.05 })

        // Non-stem-dependent moves defer degraded decks to the dry ERB unmasker.
        assertEquals(setOf(DeckTarget.IN), erbFallbackDecks(plan(), null, noisy))
        assertEquals(setOf(DeckTarget.OUT), erbFallbackDecks(plan(), noisy, clean))
        assertEquals(emptySet<DeckTarget>(), erbFallbackDecks(plan(), clean, clean))
        assertEquals(emptySet<DeckTarget>(), erbFallbackDecks(null, null, null))
        // Stem-dependent moves keep their stems; a dry rendition would be a different move.
        assertTrue(erbFallbackDecks(plan(DjTechnique.ACAPELLA_RIDE), noisy, noisy).isEmpty())
        assertTrue(erbFallbackDecks(plan(DjTechnique.PHRASE_BLEND, requiresVocalStem = true), noisy, null).isEmpty())

        // Single-owner plan rewrite: one-deck ERB fallback drops only the degraded deck from
        // requiredStems, keeps the surviving clean deck, and marks erbVocalFallback=1.0.
        val outReq = com.music.bitchord.djmix.core.contracts.DeckStemRequirement(
            DeckTarget.OUT, com.music.bitchord.djmix.core.contracts.StemKind.VOCALS,
        )
        val inReq = com.music.bitchord.djmix.core.contracts.DeckStemRequirement(
            DeckTarget.IN, com.music.bitchord.djmix.core.contracts.StemKind.VOCALS,
        )
        val twoDeckPlan = plan().copy(requiredStems = setOf(outReq, inReq))
        val effective = requireNotNull(applyErbFallbackPlan(twoDeckPlan, setOf(DeckTarget.OUT), noisy, clean))
        assertEquals(setOf(inReq), effective.requiredStems)
        assertEquals(1.0, effective.recipeParams["erbVocalFallback"])
    }

    /** Batch 8C: planner tier delegate (CERTIFIED <= 0.12, CAPPED < 0.25, else REJECTED). */
    @Test
    fun stemTierForMatchesThreeTierGate() {
        assertEquals(
            com.music.bitchord.playback.smart.StemTier.STEM_RESIDUAL_REJECTED,
            StemWindowPlanner.stemTierFor(null),
        )
        assertEquals(
            com.music.bitchord.playback.smart.StemTier.STEM_CERTIFIED,
            StemWindowPlanner.stemTierFor(stemSet(rate, 0.0, 0.12, 0.9f)),
        )
        assertEquals(
            com.music.bitchord.playback.smart.StemTier.STEM_CAPPED,
            StemWindowPlanner.stemTierFor(stemSet(rate, 0.0, 0.20, 0.9f)),
        )
        assertEquals(
            com.music.bitchord.playback.smart.StemTier.STEM_RESIDUAL_REJECTED,
            StemWindowPlanner.stemTierFor(stemSet(rate, 0.0, 0.25, 0.9f)),
        )
        // CAPPED stems stay playable (no ERB fallback); REJECTED stems fall back.
        assertFalse(StemWindowPlanner.shouldFallbackStemsToErbUnmasker(stemSet(rate, 0.0, 0.20, 0.9f)))
        assertEquals(0.5011872f, StemMath.STEM_CAPPED_GAIN_FLOOR, 0f)
    }
}
