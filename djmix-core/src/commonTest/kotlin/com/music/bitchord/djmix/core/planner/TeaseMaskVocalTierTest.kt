package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Spec three-tier vocal policy in [TeaseMaskResolver]: clean / trading / submerged. */
class TeaseMaskVocalTierTest {
    // 4+4 bars at 120 BPM: a 16 s overlap, vocal frames at 50 fps from t=0 on both decks.
    private val plan: TransitionPlanV1 = run {
        val beatMs = 500.0
        val barMs = beatMs * 4
        TransitionPlanV1(
            planId = "tier", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 0, frozenEntryMs = 0,
            swapDownbeatMs = (barMs * 4).roundToLong(),
            overlapDurationMs = (barMs * 8).roundToLong(),
            barDurationMs = barMs.roundToLong(),
            recipeId = "S2", recipeName = "Phrase Blend",
            choreography = Vc108Choreography(
                DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
                craft = CraftBlend(CraftMove.MARRIED, 4, 4),
            ),
        )
    }

    /** Vocal presence [level] inside [fromSec, toSec), silent elsewhere in a 220 s track. */
    private fun vocal(fromSec: Double, toSec: Double, level: Float = .5f): List<Float> {
        val frames = 11_000
        val start = (fromSec * 50).roundToLong().toInt()
        val end = (toSec * 50).roundToLong().toInt()
        return List(frames) { if (it in start until end) level else 0f }
    }

    private fun track(vocal: List<Float>) = TrackAnalysisV3(
        trackId = "t", durationMs = 220_000L, analysisLevel = AnalysisLevel.FULL, bpm = 120.0,
        gridConfidence = .95f, beatsMs = (0 until 440).map { it * 500L },
        downbeatsMs = (0 until 440 step 4).map { it * 500L }, vocalPresence50fps = vocal,
    )

    private fun mask(out: List<Float>, incoming: List<Float>): TeaseMask =
        TeaseMaskResolver.resolve(track(out), track(incoming), plan)

    @Test
    fun submergedWhenBothSingTogetherBeyondTheTradingWindow() {
        val both = vocal(0.0, 16.0)
        val m = mask(both, both)
        assertTrue(m.vocalClash, "16 s of simultaneous singing is Tier 2")
        assertFalse(m.vocalTrading, "Tier 1 and Tier 2 are exclusive")
    }

    @Test
    fun tradingWhenSingersAlternateWithBriefOverlap() {
        // A sings 0-7 s, B sings 6-13 s: each sings 7 s, together for 1.0 s.
        val m = mask(vocal(0.0, 7.0), vocal(6.0, 13.0))
        assertFalse(m.vocalClash)
        assertTrue(m.vocalTrading, "alternating singers inside the trading window get Tier 1")
    }

    @Test
    fun tradingAtTheSubmergedBoundary() {
        // Together for 1.1 s (<= 1.2 s) with both singing well over 2 s.
        val m = mask(vocal(0.0, 8.0), vocal(6.9, 14.0))
        assertFalse(m.vocalClash)
        assertTrue(m.vocalTrading)
    }

    @Test
    fun cleanWhenOverlapStaysWithinEightTenths() {
        // Together for 0.7 s: Tier 0 even though both sing for 7 s.
        val m = mask(vocal(0.0, 7.0), vocal(6.3, 13.3))
        assertFalse(m.vocalClash)
        assertFalse(m.vocalTrading)
        // Perfect alternation: no simultaneous singing at all.
        val alternating = mask(vocal(0.0, 7.0), vocal(7.0, 14.0))
        assertFalse(alternating.vocalClash)
        assertFalse(alternating.vocalTrading)
    }

    @Test
    fun noTradingWhenOnlyOneDeckReallySings() {
        // Together for 1.0 s, but B sings only 1.5 s in the window: not a trade.
        val m = mask(vocal(0.0, 8.0), vocal(7.0, 8.5))
        assertFalse(m.vocalClash)
        assertFalse(m.vocalTrading)
    }

    @Test
    fun tradingUsesTheLaneSungThresholdNotVocalActive() {
        // .48 is above VOCAL_ACTIVE (.45) for vocalClash but below the lane's .50 sung threshold.
        val m = mask(vocal(0.0, 7.0, .48f), vocal(6.0, 13.0, .48f))
        assertFalse(m.vocalClash)
        assertFalse(m.vocalTrading, "trading must use the lane's .50 sung threshold")
    }

    @Test
    fun tierFlagsRideTheMaskEqualityShape() {
        assertEquals(TeaseMask(), TeaseMask(vocalTrading = false))
        assertTrue(TeaseMask(vocalTrading = true) != TeaseMask())
    }
}
