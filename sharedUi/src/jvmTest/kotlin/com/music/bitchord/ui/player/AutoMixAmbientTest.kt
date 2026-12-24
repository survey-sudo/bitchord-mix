package com.music.bitchord.ui.player

import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.playback.AutoMixArtworkTuning
import com.music.bitchord.playback.AutoMixVisualPhase
import com.music.bitchord.playback.AutoMixVisualState
import com.music.bitchord.playback.AutoMixVisualTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AutoMixAmbientTest {
    private val outgoing = QueueEntryIdentity("a", null, 0)
    private val incoming = QueueEntryIdentity("b", null, 0)
    private val other = QueueEntryIdentity("c", null, 0)
    private val mix = AutoMixVisualState(
        1L, AutoMixVisualTrack(outgoing, 0, null), AutoMixVisualTrack(incoming, 1, null),
        phase = AutoMixVisualPhase.MIXING,
    )
    private val off = AutoMixArtworkGate(enabled = false)

    @Test
    fun theBackdropSnapsAtTheSwapOnlyWhenThereWasNoLeadTimeToFadeWith() {
        // No window (manual skip / seek into the mix): snap with cover and title.
        assertEquals(1f, ambientHandoverEase(swapped = true, currentIsIncoming = true, hasWindow = false))
        // With a window the fade was started early and finishes at the swap by
        // following its own progress — no one-frame jump to 100%.
        assertNull(ambientHandoverEase(swapped = true, currentIsIncoming = true, hasWindow = true))
        assertNull(ambientHandoverEase(swapped = false, currentIsIncoming = true, hasWindow = false))
        assertNull(ambientHandoverEase(swapped = true, currentIsIncoming = false, hasWindow = false))
    }

    /**
     * The precondition the backdrop fade relies on, against the pre-existing
     * [com.music.bitchord.playback.AutoMixArtworkTuning.windowAfter]: a mix
     * armed in good time gets a window that ends at the takeover, so following
     * its progress finishes the backdrop fade at the swap. A late arm (seek
     * into the mix) gets no window — the snap case.
     */
    @Test
    fun theArtworkWindowEndsAtTheTakeoverWhenThereWasLeadTime() {
        val takeover = 100.0
        val earlySwap = takeover - AutoMixArtworkTuning.START_LAG_AFTER_SWAP - AutoMixArtworkTuning.WINDOW_SECONDS
        val window = AutoMixArtworkTuning.windowAfter(earlySwap, takeover, preparedForSeconds = 10.0)
        assertEquals(takeover, window!!.endSeconds, 0.0)
        assertTrue(window.startSeconds < takeover)
        assertNull(AutoMixArtworkTuning.windowAfter(takeover - 0.5, takeover, preparedForSeconds = 10.0))
    }

    @Test
    fun onlyTheFullArtworkGateControlsAmbientHandoff() {
        val miniOff = AutoMixArtworkPreferences(artTransition = true, miniPlayerTransition = false).gate(automix = true)
        assertNull(directAutoMixAmbientSelection(mix, incoming, miniOff, null))
        assertEquals(1L to incoming, directAutoMixAmbientSelection(mix, incoming, off, null))
        assertNull(directAutoMixAmbientSelection(mix.copy(phase = AutoMixVisualPhase.ARMED), outgoing, off, null))
        assertNull(directAutoMixAmbientSelection(mix, other, off, null))
    }

    @Test
    fun reenableDoesNotReplayAndLateAssetsStillSettleWithoutAFade() {
        val reenabled = AutoMixArtworkGate(skipThrough = mix.generation)
        val selected = directAutoMixAmbientSelection(mix, outgoing, reenabled, null)
        val completed = mix.copy(phase = AutoMixVisualPhase.COMPLETED, swapSeconds = 1.0)
        val handedOff = directAutoMixAmbientSelection(completed, incoming, reenabled, selected)
        assertEquals(1L to incoming, handedOff)
        val ambient = AutoMixAmbient(direct = handedOff)
        assertEquals(handedOff, ambient.direct)
        assertNull(ambient.snapKey(targetReady = false), "A direct selection must not replace the backdrop's composition identity")
        assertNull(ambient.mixFor(targetReady = false))
        assertEquals(handedOff, AutoMixAmbient(settled = handedOff).snapKey(targetReady = true))
        assertEquals(handedOff, directAutoMixAmbientSelection(null, incoming, reenabled, handedOff))
        assertNull(directAutoMixAmbientSelection(completed, other, reenabled, handedOff))
        assertNull(directAutoMixAmbientSelection(completed, incoming, reenabled, null))
        assertNull(directAutoMixAmbientSelection(mix.copy(generation = 2L, outgoing = mix.incoming), incoming, reenabled, handedOff))
    }

    @Test
    fun terminalSampleOvertakingMetadataStillSnapsOnce() {
        val cancelled = mix.copy(phase = AutoMixVisualPhase.CANCELLED, swapSeconds = 1.0)
        assertEquals(1L to incoming, directAutoMixAmbientSelection(cancelled, incoming, off, null, outgoing))
        assertNull(directAutoMixAmbientSelection(cancelled, incoming, off, null, other))
        assertNull(directAutoMixAmbientSelection(cancelled.copy(swapSeconds = null), incoming, off, null, outgoing))
    }

    @Test
    fun onlyTheExactSettledTrackCanCarryItsPreparedBackdropIntoTheNextMix() {
        val prepared = PreparedAutoMixAmbient(mix.generation, "b-art")
        val next = AutoMixVisualState(
            2L, mix.incoming, AutoMixVisualTrack(other, 2, null), previousArtworkGeneration = mix.generation,
        )
        val gate = AutoMixArtworkGate()
        assertSame(prepared, continuedArtworkAmbient(next, incoming, "b-art", gate, prepared))
        assertNull(continuedArtworkAmbient(next, outgoing, "b-art", gate, prepared))
        assertNull(continuedArtworkAmbient(next, incoming, "not-b-art", gate, prepared))
        assertNull(continuedArtworkAmbient(next, incoming, "b-art", off, prepared))
        assertNull(continuedArtworkAmbient(next.copy(previousArtworkGeneration = null), incoming, "b-art", gate, prepared))
    }

    @Test
    fun preferenceCleanupDropsOnlyBlockedPreparedAmbient() {
        val original = preparedAutoMixAmbient
        try {
            val prepared = PreparedAutoMixAmbient(mix.generation, "incoming")
            preparedAutoMixAmbient = prepared
            val miniOff = AutoMixArtworkPreferences(artTransition = true, miniPlayerTransition = false).gate(automix = true)
            discardBlockedAutoMixAmbient(miniOff::allows)
            assertSame(prepared, preparedAutoMixAmbient)
            discardBlockedAutoMixAmbient(off::allows)
            assertNull(preparedAutoMixAmbient)
        } finally {
            preparedAutoMixAmbient = original
        }
    }
}
