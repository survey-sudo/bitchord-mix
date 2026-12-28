package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.test.Test
import kotlin.test.assertEquals

/** The phone mix of 2026-12-28 cut the outgoing voice 0.25 s into a new four-word line. */
class OutgoingVocalFinishTest {
    private val words = listOf(235_300L to 236_000L, 236_650L to 236_900L, 236_900L to 237_300L, 237_300L to 238_500L)
    private val lines = listOf(LyricSpanMs(232_890, 236_000), LyricSpanMs(236_650, 238_500))

    private fun request(timedWords: Boolean) = PlannerRequest(1, TrackAnalysisV3(trackId = "out", durationMs = 243_000,
        lyricSpans = if (timedWords) words.map { LyricPhraseSpan(it.first, it.second) }
        else listOf(LyricPhraseSpan(232_890, 236_650), LyricPhraseSpan(236_650, 238_620))),
        TrackAnalysisV3(trackId = "in", durationMs = 240_000), djLevel = DjLevel.CLUB, positionMs = 200_000, lyricsOut = lines)

    @Test
    fun aLineThatFitsIsSungToItsEnd() =
        assertEquals(238_500L, request(true).outgoingVocalFinishAt(236_669, 223_545, 240_000))

    @Test
    fun aLineThatDoesNotFitNeverStarts() =
        assertEquals(236_000L, request(true).outgoingVocalFinishAt(236_669, 223_545, 238_094))

    @Test
    fun linesWithoutTimedWordsFadeBeforeTheNextOne() =
        assertEquals(236_200L, request(false).outgoingVocalFinishAt(236_669, 223_545, 238_094))

    @Test
    fun aLineThatBeginsInsideTheMixAfterAPauseNeverStartsEither() =
        assertEquals(236_100L, request(true).outgoingVocalFinishAt(236_669, 236_100, 238_094))
}
