package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VocalCoverageAndMeterTest {

    @Test
    fun unmeasuredLongTrackInteriorNeverLabelsNoVocalOverlap() {
        val durationMs = 600_000L
        val barMs = 2_000L
        val bpm = 120.0
        val downbeats = (0L..durationMs step barMs).toList()
        val beats = (0L..durationMs step 500L).toList()
        // Long track: head [0, 60s) and tail [540s, 600s) measured; interior [60s, 540s) is 0f placeholder.
        val curve = List((durationMs / 20L).toInt()) { 0f }
        val coverage = listOf(TimeRangeMs(0L, 60_000L), TimeRangeMs(540_000L, 600_000L))

        val outTrack = TrackAnalysisV3(
            trackId = "long-out",
            durationMs = durationMs,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            gridConfidence = 0.9f,
            beatsMs = beats,
            downbeatsMs = downbeats,
            vocalPresence50fps = curve,
            vocalCoverageMs = coverage,
        )
        val inTrack = TrackAnalysisV3(
            trackId = "in-full",
            durationMs = 200_000L,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            gridConfidence = 0.9f,
            beatsMs = (0L..200_000L step 500L).toList(),
            downbeatsMs = (0L..200_000L step barMs).toList(),
            vocalPresence50fps = List(10_000) { 0f },
            vocalCoverageMs = listOf(TimeRangeMs(0L, 200_000L)),
        )

        // TrackSignalOps must return null in the unmeasured interior and finite values in covered regions.
        assertNull(TrackSignalOps.vocalAtMs(outTrack, 300_000L))
        assertNull(TrackSignalOps.maxVocalInWindow(outTrack, 290_000L, 310_000L))
        assertNull(TrackSignalOps.meanVocalInWindow(outTrack, 290_000L, 310_000L))
        assertEquals(0f, TrackSignalOps.vocalAtMs(outTrack, 10_000L))
        assertEquals(0f, TrackSignalOps.vocalAtMs(outTrack, 560_000L))

        val recipe = BuiltInRecipeCatalog.S1
        val request = PlannerRequest(
            generation = 1L,
            outTrack = outTrack,
            inTrack = inTrack,
            djLevel = DjLevel.CLUB,
            positionMs = 0L,
            preferNoStemVariant = true,
        )

        // Overlap placed in the unmeasured interior at 300_000 ms must report "vocal unmeasured" with >= 0.25 penalty.
        val interiorCandidate = TransitionCandidate(
            exitMs = 300_000L,
            entryMs = 0L,
            swapMs = 300_000L + 4 * barMs,
            overlapBars = 8,
            overlapDurationMs = 8 * barMs,
            barDurationMs = barMs,
            geometry = TransitionGeometry.STRAIGHT,
        )
        val interiorVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.scoreForDiagnostics(request, interiorCandidate, recipe, 0.0, 1.0),
        )
        assertTrue(
            interiorVerdict.reasons.any { it.contains("vocal unmeasured") },
            "Expected 'vocal unmeasured' in reasons=${interiorVerdict.reasons}",
        )
        assertFalse(
            interiorVerdict.reasons.any { it.contains("no vocal overlap") },
            "Unmeasured interior must NEVER report 'no vocal overlap': ${interiorVerdict.reasons}",
        )
        assertTrue(
            interiorVerdict.components.vocalPenalty >= 0.25,
            "Expected vocalPenalty >= 0.25, got ${interiorVerdict.components.vocalPenalty}",
        )

        // Overlap placed inside covered tail [540s, 600s) with 0f measured vocal DOES report "no vocal overlap".
        val coveredCandidate = TransitionCandidate(
            exitMs = 560_000L,
            entryMs = 0L,
            swapMs = 560_000L + 4 * barMs,
            overlapBars = 8,
            overlapDurationMs = 8 * barMs,
            barDurationMs = barMs,
            geometry = TransitionGeometry.STRAIGHT,
        )
        val coveredVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.scoreForDiagnostics(request, coveredCandidate, recipe, 0.0, 1.0),
        )
        assertTrue(
            coveredVerdict.reasons.any { it.contains("no vocal overlap") },
            "Covered zero-vocal tail should report 'no vocal overlap', got ${coveredVerdict.reasons}",
        )
        assertNotNull(TrackSignalOps.maxVocalInWindow(outTrack, 560_000L, 576_000L))
    }

    @Test
    fun threeFourTrackBarDurationUsesThreeBeatsPerBar() {
        val waltz = TrackAnalysisV3(
            trackId = "waltz",
            durationMs = 180_000L,
            analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0,
            beatsPerBar = 3,
        )
        assertEquals(1_500L, TrackSignalOps.barDurationMs(waltz))

        val commonTime = waltz.copy(beatsPerBar = 4)
        assertEquals(2_000L, TrackSignalOps.barDurationMs(commonTime))
    }
}
