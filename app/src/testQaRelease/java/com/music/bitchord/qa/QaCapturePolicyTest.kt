package com.music.bitchord.qa

import com.music.bitchord.playback.djmix.EngineMixReceipt
import com.music.bitchord.playback.engine.QaCaptureTimebase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QaCapturePolicyTest {

    @Test fun postRollBelongsToTheCompletedMixInsideThisTap() {
        val receipt = EngineMixReceipt(
            planId = "mix", generation = 7L, outcome = "DONE", safetyNet = false,
            originFrame = 48_000L, firstInFrame = 72_000L, takeoverFrame = 192_000L,
            handoverFrame = 240_000L,
        )
        val tap = QaCaptureTimebase(12_000L, 336_000L, 0L, 0L, false)
        fun tail(t: QaCaptureTimebase, r: EngineMixReceipt = receipt, written: Long? = null) =
            QaCapturePolicy.capturedTailFrames(t, r, written)

        // The incoming song is already displayed. It still shares the mix.
        assertNull(tail(tap.copy(endFrame = 220_000L)))
        assertEquals(0L, tail(tap.copy(endFrame = receipt.handoverFrame)))
        assertEquals(96_000L, tail(tap, written = 324_000L))
        assertNull(tail(tap.copy(startFrame = 48_001L)))
        assertNull(tail(tap, receipt.copy(originFrame = 1L, handoverFrame = 11_999L)))
        assertNull(tail(tap, receipt.copy(outcome = "FALLBACK")))
        assertNull(tail(tap, receipt.copy(safetyNet = true)))
        // A push racing STOP leaves the file a block short. Its own end decides, not the tap's.
        assertEquals(95_520L, tail(tap, written = 323_520L))
        assertEquals(0L, tail(tap, written = 228_000L))
        assertNull(tail(tap, written = 227_999L))
        assertNull(tail(tap, written = 0L))
        assertNull(tail(tap, written = 324_001L))
        assertNull(tail(tap.copy(droppedFrames = 1L)))
        assertNull(tail(tap.copy(discontinuities = 1L)))
        assertNull(tail(tap.copy(failed = true)))
    }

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

    @Test fun genericPairResolvesLibraryIdsAndRefusesUnknownMediaId() {
        val tracks = listOf(
            QaCapturePolicy.LibraryTrack("out1", "Outgoing Song", "Artist A", durationMs = 200_000L),
            QaCapturePolicy.LibraryTrack("in1", "Incoming Song", "Artist B", durationMs = 180_000L),
        )
        val found = QaCapturePolicy.resolvePair(tracks, outId = "out1", inId = "in1")
        assertTrue(found is QaCapturePolicy.PairMatch.Found)
        val pair = found as QaCapturePolicy.PairMatch.Found
        assertEquals("out1", pair.outId)
        assertEquals("in1", pair.inId)
        assertEquals("Outgoing Song", pair.outTitle)

        val missingOut = QaCapturePolicy.resolvePair(tracks, outId = "missing", inId = "in1")
        assertTrue(missingOut is QaCapturePolicy.PairMatch.Refused)
        assertTrue((missingOut as QaCapturePolicy.PairMatch.Refused).reason.contains("Unknown library mediaId: missing"))

        val missingIn = QaCapturePolicy.resolvePair(tracks, outId = "out1", inId = "nope")
        assertTrue(missingIn is QaCapturePolicy.PairMatch.Refused)
        assertTrue((missingIn as QaCapturePolicy.PairMatch.Refused).reason.contains("Unknown library mediaId: nope"))

        val noIds = QaCapturePolicy.resolvePair(tracks, outId = null, inId = null)
        assertTrue(noIds is QaCapturePolicy.PairMatch.Refused)
    }

    @Test fun genericPairTitleFallbackAndDurationParse() {
        val tracks = listOf(
            QaCapturePolicy.LibraryTrack("out1", "One Kiss", "Dua Lipa", durationMs = 209_000L),
            QaCapturePolicy.LibraryTrack("in1", "This Is What You Came For", "Calvin Harris", durationMs = 222_000L),
        )
        val byTitle = QaCapturePolicy.resolvePair(
            tracks, outId = null, inId = null,
            outTitle = "one kiss", inTitle = "THIS IS WHAT YOU CAME FOR",
        )
        assertTrue(byTitle is QaCapturePolicy.PairMatch.Found)
        assertEquals("out1", (byTitle as QaCapturePolicy.PairMatch.Found).outId)
        assertEquals("in1", byTitle.inId)

        // Id wins even when a title is present; unknown id refuses rather than falling back.
        val idWins = QaCapturePolicy.resolvePair(
            tracks, outId = "in1", inId = "out1",
            outTitle = "One Kiss", inTitle = "This Is What You Came For",
        )
        assertEquals("in1", (idWins as QaCapturePolicy.PairMatch.Found).outId)
        val unknownId = QaCapturePolicy.resolvePair(
            tracks, outId = "missing", inId = "in1", outTitle = "One Kiss",
        )
        assertTrue(unknownId is QaCapturePolicy.PairMatch.Refused)

        assertEquals(209_000L, QaCapturePolicy.parseDurationMs("3:29"))
        assertEquals(3_723_000L, QaCapturePolicy.parseDurationMs("1:02:03"))
        assertNull(QaCapturePolicy.parseDurationMs(null))
        assertNull(QaCapturePolicy.parseDurationMs(""))
        assertNull(QaCapturePolicy.parseDurationMs("bad"))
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
