package com.music.bitchord.qa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QaCapturePolicyTest {

    @Test fun durationClampsToOneShotBounds() {
        assertEquals(120, QaCapturePolicy.clampDurationSec(QaCapturePolicy.DEFAULT_DURATION_SEC))
        assertEquals(QaCapturePolicy.MIN_DURATION_SEC, QaCapturePolicy.clampDurationSec(0))
        assertEquals(QaCapturePolicy.MIN_DURATION_SEC, QaCapturePolicy.clampDurationSec(-30))
        assertEquals(240, QaCapturePolicy.clampDurationSec(240))
        assertEquals(QaCapturePolicy.MAX_DURATION_SEC, QaCapturePolicy.clampDurationSec(86_400))
    }

    private fun entry(title: String, id: String) = Triple(title, "Some Artist", id)

    @Test fun exactOneKissPairMatches() {
        val match = QaCapturePolicy.matchOneKissPair(
            listOf(
                entry("One Kiss", "out1"),
                entry("This Is What You Came For", "in1"),
                entry("Unrelated Song", "other"),
            ),
        )
        assertTrue(match is QaCapturePolicy.PairMatch.Found)
        val found = match as QaCapturePolicy.PairMatch.Found
        assertEquals("out1", found.outId)
        assertEquals("in1", found.inId)
    }

    @Test fun suffixedLibraryTitlesMatchInPinnedOrder() {
        val match = QaCapturePolicy.matchOneKissPair(
            listOf(
                entry("This Is What You Came For Festival", "in1"),
                entry("One Kiss (feat. Someone)", "out1"),
            ),
        )
        val found = match as QaCapturePolicy.PairMatch.Found
        assertEquals("out1", found.outId)
        assertEquals("in1", found.inId)
    }

    @Test fun missingEitherSideRefuses() {
        val noOut = QaCapturePolicy.matchOneKissPair(listOf(entry("This Is What You Came For", "in1")))
        assertTrue(noOut is QaCapturePolicy.PairMatch.Refused)
        val noIn = QaCapturePolicy.matchOneKissPair(listOf(entry("One Kiss", "out1")))
        assertTrue(noIn is QaCapturePolicy.PairMatch.Refused)
        val empty = QaCapturePolicy.matchOneKissPair(emptyList())
        assertTrue(empty is QaCapturePolicy.PairMatch.Refused)
    }

    @Test fun ambiguousEitherSideRefuses() {
        val twoOuts = QaCapturePolicy.matchOneKissPair(
            listOf(
                entry("One Kiss", "out1"),
                entry("One Kiss - Live", "out2"),
                entry("This Is What You Came For", "in1"),
            ),
        )
        assertTrue(twoOuts is QaCapturePolicy.PairMatch.Refused)
        val twoIns = QaCapturePolicy.matchOneKissPair(
            listOf(
                entry("One Kiss", "out1"),
                entry("This Is What You Came For", "in1"),
                entry("This Is What You Came For Festival", "in2"),
            ),
        )
        assertTrue(twoIns is QaCapturePolicy.PairMatch.Refused)
    }

    @Test fun lookalikeTitlesDoNotMatch() {
        // "One" alone, or the incoming phrase mid-title, must not match:
        // both titles anchor at the start of the library title.
        val match = QaCapturePolicy.matchOneKissPair(
            listOf(
                entry("One More Kiss Goodnight", "decoyOut"),
                entry("Live: This Is What You Came For", "decoyIn"),
            ),
        )
        assertTrue(match is QaCapturePolicy.PairMatch.Refused)
    }
}
