package com.music.bitchord.playback

import com.music.bitchord.playback.djmix.engineSafetyNetStatus
import com.music.bitchord.playback.engine.AutomixScreenState
import com.music.bitchord.ui.player.ScrubSeekIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The engine is the one authority for what the player screen shows: one atomic clock per track
 * (C4), a seek bar that does not cancel a mix before a seek commits (C6), an honest safety-net
 * status (C8) and Mix Now / Remix that never read the emptied ExoPlayer (C9).
 */
class EngineUiAuthorityTest {

    // ---- C4: one clock, one track ------------------------------------------------------------

    private fun live(
        mediaId: String?,
        entryId: String? = null,
        positionMs: Long = 61_000L,
        durationMs: Long = 200_000L,
        playing: Boolean = true,
    ) = StableSessionPlayer.LiveSnapshot(mediaId, entryId, positionMs, durationMs, playing)

    @Test
    fun matchingLiveSnapshotSuppliesPositionAndDurationTogether() {
        val clock = resolvePolledClock(
            shownMediaId = "B", shownEntryId = null,
            live = live("B", positionMs = 5_000L, durationMs = 180_000L),
            controllerMediaId = "A", controllerPositionMs = 99_000L, controllerDurationMs = 240_000L,
            controllerPlaying = false,
        )
        assertEquals(PolledClock(5_000L, 180_000L, true), clock)
    }

    @Test
    fun liveOnAnotherTrackFallsBackToControllerOnlyWhenControllerIsOnTheShownTrack() {
        // The service is already on B; the screen still shows A and the controller still reports A.
        val clock = resolvePolledClock(
            shownMediaId = "A", shownEntryId = null,
            live = live("B", positionMs = 1_000L, durationMs = 150_000L),
            controllerMediaId = "A", controllerPositionMs = 190_000L, controllerDurationMs = 200_000L,
            controllerPlaying = true,
        )
        // Position and duration both A's: never B's 1 s against A's 200 s, or A's against B's.
        assertEquals(PolledClock(190_000L, 200_000L, true), clock)
    }

    @Test
    fun neitherSourceOnTheShownTrackSkipsTheTick() {
        assertNull(
            resolvePolledClock(
                shownMediaId = "A", shownEntryId = null,
                live = live("B"),
                controllerMediaId = "C", controllerPositionMs = 3_000L, controllerDurationMs = 90_000L,
                controllerPlaying = true,
            ),
        )
    }

    @Test
    fun noShownTrackAppliesNothing() {
        assertNull(
            resolvePolledClock(
                shownMediaId = null, shownEntryId = null,
                live = live("A"),
                controllerMediaId = "A", controllerPositionMs = 1L, controllerDurationMs = 2L,
                controllerPlaying = true,
            ),
        )
    }

    @Test
    fun sameSongQueuedTwiceIsToldApartByQueueEntry() {
        // Same media id, different entries: the live reading is the other copy, not the shown one.
        val clock = resolvePolledClock(
            shownMediaId = "A", shownEntryId = "entry-1",
            live = live("A", entryId = "entry-2", positionMs = 2_000L, durationMs = 111_000L),
            controllerMediaId = "A", controllerPositionMs = 180_000L, controllerDurationMs = 200_000L,
            controllerPlaying = true,
        )
        assertEquals(PolledClock(180_000L, 200_000L, true), clock)
        // ... and the same entry passes.
        val same = resolvePolledClock(
            shownMediaId = "A", shownEntryId = "entry-1",
            live = live("A", entryId = "entry-1", positionMs = 2_000L, durationMs = 111_000L),
            controllerMediaId = "X", controllerPositionMs = 0L, controllerDurationMs = 0L,
            controllerPlaying = false,
        )
        assertEquals(PolledClock(2_000L, 111_000L, true), same)
    }

    @Test
    fun unknownEntryOnEitherSideDoesNotBlockAMediaIdMatch() {
        assertNotNull(
            resolvePolledClock("A", null, live("A", entryId = "e"), null, 0L, 0L, false),
        )
        assertNotNull(
            resolvePolledClock("A", "e", live("A", entryId = null), null, 0L, 0L, false),
        )
    }

    @Test
    fun unsetDurationAndNegativePositionAreClamped() {
        val clock = resolvePolledClock(
            shownMediaId = "A", shownEntryId = null,
            live = live("A", positionMs = -5L, durationMs = androidx.media3.common.C.TIME_UNSET),
            controllerMediaId = null, controllerPositionMs = 0L, controllerDurationMs = 0L,
            controllerPlaying = false,
        )
        assertEquals(PolledClock(0L, 0L, true), clock)
    }

    // ---- C6: touching the seek bar does not cancel the mix visuals ---------------------------

    @Test
    fun draggingTheScrubberNeverAnnouncesASeek() {
        var announced = 0
        val intent = ScrubSeekIntent(controlsLocked = { false }, announceSeek = { announced++ })
        repeat(50) { intent.onDrag() }
        assertEquals(0, announced)
    }

    @Test
    fun aCommittedSeekAnnouncesOnceAndALockedOneNever() {
        var announced = 0
        var locked = false
        val intent = ScrubSeekIntent(controlsLocked = { locked }, announceSeek = { announced++ })
        intent.onDrag()
        intent.onCommit()
        assertEquals(1, announced)
        locked = true
        intent.onCommit()
        assertEquals(1, announced)
    }

    // ---- C8: the safety-net fade is "mixing", not "waiting" -----------------------------------

    private fun screen(safetyNet: Boolean, phase: AutomixScreenState.Phase) = AutomixScreenState(
        run = AutomixScreenState.Run("fallback-3", 3L, "A", "B", 0L),
        safetyNet = safetyNet,
        phase = phase,
        secondsToMix = -1.0,
        takeoverSeconds = 2.0,
        endSeconds = 4.0,
        barMs = 0L,
    )

    @Test
    fun safetyNetFadeIsReportedAsMixing() {
        for (phase in listOf(AutomixScreenState.Phase.MIXING, AutomixScreenState.Phase.LANDED)) {
            val status = engineSafetyNetStatus(screen(safetyNet = true, phase = phase), tempoPct = 0f)
            assertNotNull(status)
            assertEquals("mixing", status!!.state)
            assertEquals("Crossfade", status.planType)
            assertTrue(status.headline.contains("Crossfad"))
        }
    }

    @Test
    fun nothingElseIsClaimedAsASafetyNetMix() {
        assertNull(engineSafetyNetStatus(null))
        assertNull(engineSafetyNetStatus(screen(safetyNet = true, phase = AutomixScreenState.Phase.UPCOMING)))
        assertNull(engineSafetyNetStatus(screen(safetyNet = true, phase = AutomixScreenState.Phase.DONE)))
        // A planned mix has its own status from the plan; this helper is only for the net.
        assertNull(engineSafetyNetStatus(screen(safetyNet = false, phase = AutomixScreenState.Phase.MIXING)))
    }

    // ---- C9: Mix Now / Remix never read the emptied ExoPlayer ----------------------------------

    @Test
    fun legacyInspectorActionsNeverReadTheEmptiedExoPlayerWhileTheEngineOwnsPlayback() {
        var read = false
        val position = legacyInspectorPositionMs(engineOwnsPlayback = true) { read = true; 0L }
        assertNull(position)
        assertTrue("the emptied ExoPlayer's clock must not even be read", !read)
    }

    @Test
    fun legacyInspectorActionsReadTheActivePlayerWhenTheEngineDoesNotOwnPlayback() {
        assertEquals(42_000L, legacyInspectorPositionMs(engineOwnsPlayback = false) { 42_000L })
    }
}
