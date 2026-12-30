package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** SMB -> Cool With You (owner-accepted 4-beat fitted chop): A exits in B's real gap without delaying B. */
class FittedVocalChopTest {
    private val bpm = 135.0
    private val beatMs = 60_000.0 / bpm
    private val barMs = (beatMs * 4).toLong() // 1777 ms
    private val swapMs = barMs * 8
    private val releaseMs = swapMs + barMs * 4

    private val plan = TransitionPlanV1(
        planId = "fitted", generation = 1, outTrackId = "a", inTrackId = "b",
        djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 0L, frozenEntryMs = 0L,
        swapDownbeatMs = swapMs, overlapDurationMs = releaseMs, barDurationMs = barMs,
        recipeId = "S2", recipeName = "Phrase Blend",
        recipeParams = mapOf("clubEngine" to 1.0, "incomingBeatSec" to beatMs / 1000.0),
        choreography = Vc108Choreography(
            DjTechnique.PHRASE_BLEND, bassSwap = true, beatMatched = true,
            craft = CraftBlend(CraftMove.MARRIED, 8, 4, TeaseMask(vocalClash = true)),
        ),
    )

    private fun vocalCurve(durationMs: Long, valueAt: (Long) -> Float): List<Float> =
        List((durationMs / 20L).toInt()) { idx -> valueAt(idx * 20L) }

    private fun request(
        outValue: (Long) -> Float = { 0.8f },
        inValue: (Long) -> Float = { ms ->
            val beat = (ms - swapMs) / beatMs
            when {
                beat < 0.7 -> 0.7f // ending tail of previous phrase
                beat < 3.6 -> 0.02f // clean gap for the 4-beat chop
                else -> 0.9f // new vocal enters at beat 4
            }
        },
        lyricsIn: List<LyricSpanMs> = emptyList(),
        inCoverage: List<TimeRangeMs> = emptyList(),
        inBeatsPerBar: Int = 4,
    ): PlannerRequest {
        val durationMs = 30_000L
        return PlannerRequest(
            generation = 1,
            outTrack = TrackAnalysisV3(trackId = "a", durationMs = durationMs, bpm = bpm, vocalPresence50fps = vocalCurve(durationMs, outValue)),
            inTrack = TrackAnalysisV3(
                trackId = "b", durationMs = durationMs, bpm = bpm, beatsPerBar = inBeatsPerBar,
                vocalPresence50fps = vocalCurve(durationMs, inValue), vocalCoverageMs = inCoverage,
            ),
            djLevel = DjLevel.CLUB, positionMs = 0L, lyricsIn = lyricsIn,
        )
    }

    @Test fun fitsFourBeatChopIntoIncomingVocalGap() {
        assertEquals(swapMs + barMs, request().fittedVocalChopFinishMs(plan, swapMs, releaseMs))
    }

    @Test fun skipsWhenIncomingSingsInsideTheGap() {
        val early = request(inValue = { ms -> if ((ms - swapMs) / beatMs >= 2.7) 0.8f else 0.02f })
        assertNull(early.fittedVocalChopFinishMs(plan, swapMs, releaseMs))
    }

    @Test fun skipsWhenLyricsOverlapTheGap() {
        val lyricAt = swapMs + (beatMs * 2.0).toLong()
        assertNull(request(lyricsIn = listOf(LyricSpanMs(lyricAt, lyricAt + 600L))).fittedVocalChopFinishMs(plan, swapMs, releaseMs))
    }

    @Test fun skipsWhenOutgoingIsSilentOrCarryTooShort() {
        assertNull(request(outValue = { 0.05f }).fittedVocalChopFinishMs(plan, swapMs, releaseMs))
        assertNull(request().fittedVocalChopFinishMs(plan, swapMs, swapMs + barMs))
    }

    @Test fun skipsWhenIncomingVocalDataIsUncoveredOrNonFourFour() {
        assertNull(request(inCoverage = listOf(TimeRangeMs(0L, swapMs))).fittedVocalChopFinishMs(plan, swapMs, releaseMs))
        assertNull(request(inBeatsPerBar = 3).fittedVocalChopFinishMs(plan, swapMs, releaseMs))
    }
}
