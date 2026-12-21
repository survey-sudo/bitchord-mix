package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shown-position clock a persistent MediaController extrapolates from, driven by a fake
 * DAC whose rate sits 260 ppm off wall clock (the rate the on-device traces measured).
 *
 * The controller model is Media3's: it holds the last published (position, wall) pair — the
 * session stamps `eventTimeMs` at publish — and runs the position forward at the shown speed
 * (1x) on wall clock until the next publish. The writer republishes its audio-clock snapshot
 * every 20 ms of wall time; the player poll runs every 20 ms, slipping up to ~110 ms under
 * load as the traces show.
 *
 * The legacy policy models the pre-fix player: the supplier returns the writer's raw frames
 * (up to one writer block stale beside the session's newer timestamp) and steady playback
 * never re-publishes. It must breach 20 ms — that is the bug. The production policy
 * ([ShownPositionClock]) must stay inside 20 ms across steady playback, a seek and a takeover.
 */
class ShownPositionClockTest {

    private companion object {
        const val DAC_RATE = 1.00026 // device playback head vs wall clock, from the traces
        const val WRITER_BLOCK_MS = 20L
        const val POLL_MS = 20L
        const val DURATION_MS = 180_000L
        const val SEEK_WALL_MS = 90_000L
        const val SEEK_JUMP_MS = 30_000L
        const val TAKEOVER_WALL_MS = 150_000L
        const val SPEED = 1f
        const val BOUND_MS = 20L
    }

    /** Heard source position (ms) of the fake DAC at a wall instant, per phase. */
    private fun heardMs(wallMs: Long): Long {
        val dacMs = wallMs * DAC_RATE
        return when {
            wallMs < SEEK_WALL_MS -> dacMs.toLong()
            wallMs < TAKEOVER_WALL_MS -> (dacMs + SEEK_JUMP_MS).toLong()
            // B's own axis from the takeover: B starts at its takeoverInSource offset.
            else -> ((wallMs - TAKEOVER_WALL_MS) * DAC_RATE + 45_000L).toLong()
        }
    }

    private fun snapshotAt(wallMs: Long): AudioPresentation {
        val frames = heardMs(wallMs) * ShownPositionClock.FRAMES_PER_MS
        return AudioPresentation(frames, frames, -1L, wallMs * 1_000_000L)
    }

    private data class Run(val maxErrorMs: Long, val refreshes: Int)

    /**
     * @param production true: the fixed policy (snapshot extrapolated to the build instant,
     * drift-gated re-publish from the poll). false: the legacy policy (raw writer frames,
     * publish on events only).
     */
    private fun run(production: Boolean): Run {
        var snapshot = snapshotAt(0L)
        var publishedPosMs = -1L
        var publishedWallMs = 0L
        var refreshes = 0

        fun publish(posMs: Long, wallMs: Long) {
            publishedPosMs = posMs
            publishedWallMs = wallMs
            refreshes++
        }

        fun shownAt(wallMs: Long, snapshot: AudioPresentation): Long =
            if (production) {
                ShownPositionClock.extrapolate(snapshot, wallMs * 1_000_000L, playing = true)
                    .sourceFrames / ShownPositionClock.FRAMES_PER_MS
            } else {
                snapshot.sourceFrames / ShownPositionClock.FRAMES_PER_MS
            }

        // Initial publish (play), as both policies do.
        publish(shownAt(0L, snapshot), 0L)

        var nextWriterWall = WRITER_BLOCK_MS
        var nextPollWall = POLL_MS
        var pollCount = 0
        var maxErrorMs = 0L
        var wallMs = 0L
        while (wallMs <= DURATION_MS) {
            if (wallMs == nextWriterWall) {
                snapshot = snapshotAt(wallMs)
                nextWriterWall += WRITER_BLOCK_MS
            }
            if (wallMs == SEEK_WALL_MS || wallMs == TAKEOVER_WALL_MS) {
                // A seek and a presentation both publish fresh state in the real player.
                snapshot = snapshotAt(wallMs)
                publish(shownAt(wallMs, snapshot), wallMs)
            } else if (wallMs == nextPollWall) {
                pollCount++
                if (production) {
                    val actualMs = shownAt(wallMs, snapshot)
                    if (ShownPositionClock.needsRefresh(actualMs, publishedPosMs, publishedWallMs, wallMs, SPEED)) {
                        publish(actualMs, wallMs)
                    }
                }
                // ~110 ms slip every 37th poll: the Main-thread load the traces show.
                val slip = if (pollCount % 37 == 0) 90L else 0L
                nextPollWall = wallMs + POLL_MS + slip
            }
            if (publishedPosMs >= 0L && wallMs % 10L == 0L) {
                val shownMs = ShownPositionClock.extrapolatedMs(publishedPosMs, publishedWallMs, wallMs, SPEED)
                val errorMs = kotlin.math.abs(shownMs - heardMs(wallMs))
                if (errorMs > maxErrorMs) maxErrorMs = errorMs
            }
            wallMs++
        }
        return Run(maxErrorMs, refreshes)
    }

    @Test
    fun legacyPolicyBreaches20msSteadySeekAndTakeover() {
        val legacy = run(production = false)
        assertTrue(
            "legacy policy must reproduce the bug (max ${legacy.maxErrorMs} ms)",
            legacy.maxErrorMs > BOUND_MS,
        )
    }

    @Test
    fun productionPolicyStaysWithin20msSteadySeekAndTakeover() {
        val fixed = run(production = true)
        assertTrue(
            "production policy exceeded the bound (max ${fixed.maxErrorMs} ms)",
            fixed.maxErrorMs <= BOUND_MS,
        )
        // Drift-gated, not a cadence: a handful of re-publishes over three minutes, never one per poll.
        assertTrue("expected some drift refreshes, got ${fixed.refreshes}", fixed.refreshes > 2)
        assertTrue("too many refreshes: ${fixed.refreshes}", fixed.refreshes < 100)
    }

    @Test
    fun extrapolateAdvancesOnlyWhilePlaying() {
        val snapshot = AudioPresentation(48_000L, 48_000L, 24_000L, 1_000_000_000L)
        val advanced = ShownPositionClock.extrapolate(snapshot, snapshot.wallNanos + 10_000_000L, playing = true)
        assertEquals(48_000L + 480L, advanced.headFrames)
        assertEquals(48_000L + 480L, advanced.sourceFrames)
        assertEquals(24_000L + 480L, advanced.incomingFrames)
        assertEquals(snapshot, ShownPositionClock.extrapolate(snapshot, snapshot.wallNanos + 10_000_000L, playing = false))
        assertEquals(snapshot, ShownPositionClock.extrapolate(snapshot, snapshot.wallNanos - 1L, playing = true))
    }

    @Test
    fun extrapolateKeepsAbsentIncomingAbsent() {
        val snapshot = AudioPresentation(48_000L, 48_000L, -1L, 0L)
        val advanced = ShownPositionClock.extrapolate(snapshot, 10_000_000L, playing = true)
        assertEquals(-1L, advanced.incomingFrames)
    }

    @Test
    fun needsRefreshAtBound() {
        // Published 60 s ago at 1x: a DAC 260 ppm fast has drifted 15.6 ms from the extrapolation.
        val now = 60_000L
        assertFalse(ShownPositionClock.needsRefresh(60_005L, 0L, 0L, now, SPEED))
        assertTrue(ShownPositionClock.needsRefresh(60_016L, 0L, 0L, now, SPEED))
        // A fresh publish never needs refresh.
        assertFalse(ShownPositionClock.needsRefresh(1_000L, 1_000L, now, now, SPEED))
    }
}
