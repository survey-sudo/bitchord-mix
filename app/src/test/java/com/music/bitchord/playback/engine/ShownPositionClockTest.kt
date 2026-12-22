package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shown-position clock, driven by a fake DAC whose rate sits 260 ppm off wall clock
 * (the rate the on-device traces measured).
 *
 * Legacy policy (pre-fix player): the supplier returns the writer's raw frames (up to one
 * writer block stale beside the session's newer timestamp), steady playback never
 * re-publishes, and a reader that only sees publishes extrapolates the last
 * `(position, wall)` pair at 1x on wall clock until the next publish. It must breach
 * 20 ms — that is the bug.
 *
 * Production policy: shown position travels on a separate pull channel. Every read
 * (`currentPosition` from the UI poll, or the session supplier at its own publish
 * instants) extrapolates the writer's one atomic [AudioPresentation] to the read instant,
 * so the pair describes one instant and no reader free-runs a stale publish. Freshness
 * never emits transport state: publishes happen on events only (initial play, seek,
 * takeover), exactly as before the fix, and reads stay inside 20 ms across steady
 * playback, a seek and a takeover.
 */
class ShownPositionClockTest {

    private companion object {
        const val DAC_RATE = 1.00026 // device playback head vs wall clock, from the traces
        const val WRITER_BLOCK_MS = 20L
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
        return AudioPresentation(frames, frames, -1L, wallMs * 1_000_000L, 960L)
    }

    private data class Run(val maxErrorMs: Long, val publishes: Int)

    /** Media3 controller extrapolation of a published pair — the legacy reader model. */
    private fun extrapolatedMs(publishedMs: Long, publishedWallMs: Long, nowWallMs: Long): Long {
        val elapsedMs = (nowWallMs - publishedWallMs).coerceAtLeast(0L)
        return publishedMs + (elapsedMs * SPEED).toLong()
    }

    /**
     * @param production true: pull reads extrapolate the atomic snapshot to each read
     *   instant; transport publishes remain events-only. false: legacy policy (raw writer
     *   frames, publish on events only, readers extrapolate the last publish).
     */
    private fun run(production: Boolean): Run {
        var snapshot = snapshotAt(0L)
        var publishedPosMs = -1L
        var publishedWallMs = 0L
        var publishes = 0

        fun publish(posMs: Long, wallMs: Long) {
            publishedPosMs = posMs
            publishedWallMs = wallMs
            publishes++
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
            }
            if (publishedPosMs >= 0L && wallMs % 10L == 0L) {
                // Production readers pull the supplier live at each sample; legacy readers
                // only ever see the last publish and extrapolate it on wall clock.
                val shownMs = if (production) {
                    shownAt(wallMs, snapshot)
                } else {
                    extrapolatedMs(publishedPosMs, publishedWallMs, wallMs)
                }
                val errorMs = kotlin.math.abs(shownMs - heardMs(wallMs))
                if (errorMs > maxErrorMs) maxErrorMs = errorMs
            }
            wallMs++
        }
        return Run(maxErrorMs, publishes)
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
        // Pull channel only: transport publishes stay events-only (play, seek, takeover).
        assertEquals("expected events-only publishes, no position-driven emissions", 3, fixed.publishes)
    }

    @Test
    fun extrapolateAdvancesOnlyWhilePlaying() {
        val snapshot = AudioPresentation(48_000L, 48_000L, 24_000L, 1_000_000_000L, 960L)
        val advanced = ShownPositionClock.extrapolate(snapshot, snapshot.wallNanos + 10_000_000L, playing = true)
        assertEquals(48_000L + 480L, advanced.headFrames)
        assertEquals(48_000L + 480L, advanced.sourceFrames)
        assertEquals(24_000L + 480L, advanced.incomingFrames)
        assertEquals(snapshot, ShownPositionClock.extrapolate(snapshot, snapshot.wallNanos + 10_000_000L, playing = false))
        assertEquals(snapshot, ShownPositionClock.extrapolate(snapshot, snapshot.wallNanos - 1L, playing = true))
    }

    @Test
    fun stalledWriterCannotInventPlaybackBeyondOneBlockOrTheDeviceQueue() {
        val sample = AudioPresentation(4800L, 9600L, 2400L, 0L, 48000L)
        fun afterStall(frames: Long) = ShownPositionClock.extrapolate(
            sample.copy(queuedFrames = frames), 400_000_000L, playing = true,
        )
        assertEquals(10080L, afterStall(48000L).sourceFrames)
        assertEquals(2520L, afterStall(120L).incomingFrames)
        assertEquals(4800L, afterStall(0L).headFrames)
    }

    @Test
    fun extrapolateKeepsAbsentIncomingAbsent() {
        val snapshot = AudioPresentation(48_000L, 48_000L, -1L, 0L, 960L)
        val advanced = ShownPositionClock.extrapolate(snapshot, 10_000_000L, playing = true)
        assertEquals(-1L, advanced.incomingFrames)
    }
}
