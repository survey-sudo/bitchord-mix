package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * vc167 long-track completeness at the planner gate: an outgoing bounded
 * head+tail analysis is complete once both ends are present, so requireFull
 * accepts it early in the track; the same analysis without its tail is not.
 */
class Vc167LongTrackCompletenessTest {

    private fun side(from: Double, to: Double, bpm: Double = 120.0): BeatSide {
        val step = 60.0 / bpm
        val beats = generateSequence(from) { it + step }.takeWhile { it < to }.toList()
        return BeatSide(
            beats = beats,
            downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 },
            bpm = bpm,
            confidence = 0.95,
        )
    }

    private fun boundedAnalysis(withTail: Boolean): TrackAnalysis = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = "long-900",
        duration = 900.0,
        bpm = 120.0,
        beatInterval = 0.5,
        beatConfidence = 0.95,
        downbeats = side(0.5, 30.0).downbeats,
        firstBeat = 0.5,
        key = "8A",
        keyConfidence = 0.9,
        contentEndTime = 899.0,
        outroStartTime = 870.0,
        headBeats = side(0.5, 30.0),
        tailBeats = if (withTail) side(870.5, 900.0) else null,
        quality = TrackAnalysis.QUALITY_HEAD,
        provenance = TrackAnalysisProvenance.producerCaptured("hash-long-900", emptyMap(), 3)
            .copy(boundedHeadTail = withTail),
    )

    @Test
    fun requireFullOutgoing900sAt100sAcceptsCompleteBoundedAndRejectsAnEarlyOpening() {
        val track = TransitionTrackInfo(id = "long-900", durationMs = 900_000L)
        val complete = boundedAnalysis(withTail = true)
        val noTail = boundedAnalysis(withTail = false)

        assertTrue(complete.isComplete)
        assertFalse(noTail.isComplete)
        assertTrue(
            plannerAnalysisReadyForTrack(
                complete,
                track,
                requireFull = true,
                durationSec = 900.0,
                currentSec = 100.0,
            ),
            "complete bounded analysis must be ready for requireFull at 100s",
        )
        assertFalse(
            plannerAnalysisReadyForTrack(
                noTail,
                track,
                requireFull = true,
                durationSec = 900.0,
                currentSec = 100.0,
            ),
            "an opening without the song's end must not be ready for requireFull at 100s",
        )
    }
}
