package com.music.bitchord.qa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun rawFramesConvertAtEngineRateTruncating() {
        // 48 frames per ms at the fixed engine rate; truncation mirrors the
        // engine's own /48 (sub-ms), including toward zero for negatives.
        assertEquals(0L, QaCapturePolicy.framesToMsRaw(0L))
        assertEquals(0L, QaCapturePolicy.framesToMsRaw(47L))
        assertEquals(1L, QaCapturePolicy.framesToMsRaw(48L))
        assertEquals(1_000L, QaCapturePolicy.framesToMsRaw(48_000L))
        assertEquals(1_000L, QaCapturePolicy.framesToMsRaw(48_047L))
        assertEquals(0L, QaCapturePolicy.framesToMsRaw(-47L))
        assertEquals(-1L, QaCapturePolicy.framesToMsRaw(-48L))
    }

    @Test fun liveIdentityGuardMatchesUiPollRule() {
        // Same item + entry (or entry unknown on a side): match.
        assertEquals(
            true,
            QaCapturePolicy.liveMatchesController("in1", "entry-b", "in1", "entry-b"),
        )
        assertEquals(true, QaCapturePolicy.liveMatchesController("in1", null, "in1", "entry-b"))
        assertEquals(true, QaCapturePolicy.liveMatchesController("in1", "entry-b", "in1", null))
        // Different mediaId, or same media queued as a different entry: no match.
        assertEquals(
            false,
            QaCapturePolicy.liveMatchesController("out1", "entry-a", "in1", "entry-a"),
        )
        assertEquals(
            false,
            QaCapturePolicy.liveMatchesController("song", "entry-1", "song", "entry-2"),
        )
        // A missing mediaId on either side is unknown, not a mismatch.
        assertNull(QaCapturePolicy.liveMatchesController(null, "entry-b", "in1", "entry-b"))
        assertNull(QaCapturePolicy.liveMatchesController("in1", "entry-b", null, "entry-b"))
        assertNull(QaCapturePolicy.liveMatchesController(null, null, null, null))
    }

    @Test fun displayedMinusLiveOnlyOnIdentityMatch() {
        assertEquals(
            7L,
            QaCapturePolicy.displayedMinusLiveMs(1_007L, 1_000L, identityMatchesController = true),
        )
        assertEquals(
            -3L,
            QaCapturePolicy.displayedMinusLiveMs(997L, 1_000L, identityMatchesController = true),
        )
        // Mismatch or unknown identity: never diff two tracks' playheads.
        assertNull(QaCapturePolicy.displayedMinusLiveMs(1_007L, 1_000L, identityMatchesController = false))
        assertNull(QaCapturePolicy.displayedMinusLiveMs(1_007L, 1_000L, identityMatchesController = null))
        assertNull(QaCapturePolicy.displayedMinusLiveMs(null, 1_000L, identityMatchesController = true))
        assertNull(QaCapturePolicy.displayedMinusLiveMs(1_007L, null, identityMatchesController = true))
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
