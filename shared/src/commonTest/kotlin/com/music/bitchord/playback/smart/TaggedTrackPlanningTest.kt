package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/**
 * Title, album and artist text never decides whether a pair is mixed: a track tagged
 * "(Live)" or "Podcast" is planned from its measured audio like any other, and an
 * unreliable grid (live tempo drift, spoken word) is handled by the grid-confidence
 * gates rather than by a metadata veto.
 */
class TaggedTrackPlanningTest {
    private fun track(id: String, bpm: Double, beatConfidence: Double, sparse: Boolean = false): TrackAnalysis {
        val duration = 180.0
        val beat = 60.0 / bpm
        val all = List(((duration / (4.0 * beat)) + 1).toInt()) { it * 4.0 * beat + 0.5 }
        val downbeats = if (sparse) all.take(4) else all
        return TrackAnalysis(
            status = TrackAnalysis.STATUS_READY, trackId = id, duration = duration, bpm = bpm,
            beatInterval = beat, beatConfidence = beatConfidence, downbeats = downbeats,
            phraseBoundaries = downbeats.filterIndexed { i, _ -> i % 8 == 0 }, firstBeat = 0.5,
            key = "C major", keyConfidence = 0.9, audibleStartTime = 0.5, introEndTime = 10.0,
            contentEndTime = duration - 2.0,
            energyCurve = List(duration.toInt()) { EnergySample(it.toDouble(), 1.0) },
            vocalActivityMask = List(duration.toInt()) { 0.05 }, vocalProbability = 0.05,
            quality = TrackAnalysis.QUALITY_FULL,
        )
    }

    private fun plan(out: TrackAnalysis, inn: TrackAnalysis, outTitle: String, outAlbum: String, inTitle: String) =
        planTransition(
            analysis = out, nextAnalysis = inn,
            currentTrack = TransitionTrackInfo(out.trackId, 180_000L, title = outTitle, album = outAlbum),
            nextTrack = TransitionTrackInfo(inn.trackId, 180_000L, title = inTitle),
            currentTime = 10.0, duration = 180.0, mode = CrossfadeMode.SMART, advanced = true,
        )

    @Test
    fun liveAndSpokenTagsGoThroughNormalPlanning() {
        val out = track("out", 124.0, 0.92)
        val inn = track("inn", 124.5, 0.90)
        val plain = plan(out, inn, "Song", "Album", "Other")
        val tagged = plan(out, inn, "Song (Live)", "Live at Wembley", "Podcast Episode 3")
        assertFalse(tagged.blocked, "a tag must not veto the mix (${tagged.reason})")
        assertEquals(plain.transitionStyle, tagged.transitionStyle)
        assertEquals(plain.reason, tagged.reason)

        // A live recording whose grid is unreliable is not beat-matched, and is still planned.
        val drifting = plan(track("out", 124.0, 0.1, sparse = true), inn, "Song (Live)", "Live at Wembley", "Other")
        assertFalse(drifting.blocked, "a weak grid is planned, not refused (${drifting.reason})")
        assertNotEquals(TransitionStyle.DJ_BLEND, drifting.transitionStyle)
    }
}
