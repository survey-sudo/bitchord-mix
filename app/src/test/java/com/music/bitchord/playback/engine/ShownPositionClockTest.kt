package com.music.bitchord.playback.engine

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RED-BEFORE evidence against the candidate at 353e5228 (no production changes).
 *
 * This file must compile on that base, where neither `ShownPositionClock` nor
 * `AudioPresentation` exists — referencing them (as the green-branch version of this test
 * does) is exactly what made run 50849853750 fail to compile
 * (`'operator' modifier is required on 'fun <T> Comparable<T>.compareTo'` at the
 * `errorMs > maxErrorMs` comparison, downstream of the unresolved references).
 *
 * So the policy under test here is an in-test replica of the candidate's behaviour,
 * taken from the code at 353e5228:
 * - `EnginePlayer.shownPosition()` returns the writer's raw source frames (`out.source`)
 *   beside the session's newer `elapsedRealtime()` stamp — no extrapolation of the
 *   writer reading to the state-build instant;
 * - steady playback never re-publishes (periodic session updates are off; the 20 ms poll
 *   invalidates only on events: seek, play/pause, present/cross);
 * - a persistent MediaController therefore extrapolates the last published
 *   `(position, wall)` pair at 1x on wall clock for minutes.
 *
 * Driven by a fake DAC 260 ppm off wall clock (the rate the on-device traces measured),
 * that policy must breach the 20 ms shown-vs-heard bound for the sync reason: DAC-vs-wall
 * rate drift accumulating unbounded between event publishes. The first test asserts the
 * bound and FAILS on the candidate; on the fixed branch the production policy
 * (atomic audio-clock snapshot extrapolated to the build instant, drift-gated re-publish)
 * holds it — see the green-branch `ShownPositionClockTest` there.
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

    /** The writer reading a controller-facing supplier gets at [wallMs]: the last completed block. */
    private fun writerPositionMs(wallMs: Long): Long =
        heardMs(wallMs - wallMs % WRITER_BLOCK_MS)

    /**
     * Max |controller-shown − heard| under the candidate policy: raw writer frames at
     * publish, publishes on events only (initial play, the seek, the takeover), and
     * wall-clock extrapolation at 1x between publishes.
     */
    private fun currentPolicyMaxErrorMs(): Long {
        var publishedPosMs = -1L
        var publishedWallMs = 0L
        var maxErrorMs = 0L
        var wallMs = 0L
        while (wallMs <= DURATION_MS) {
            if (wallMs == 0L || wallMs == SEEK_WALL_MS || wallMs == TAKEOVER_WALL_MS) {
                publishedPosMs = writerPositionMs(wallMs)
                publishedWallMs = wallMs
            }
            if (publishedPosMs >= 0L && wallMs % 10L == 0L) {
                val shownMs = publishedPosMs +
                    ((wallMs - publishedWallMs).coerceAtLeast(0L) * SPEED).toLong()
                val errorMs = kotlin.math.abs(shownMs - heardMs(wallMs))
                if (errorMs > maxErrorMs) maxErrorMs = errorMs
            }
            wallMs++
        }
        return maxErrorMs
    }

    /** Control: the fake DAC really does drift from wall clock past the bound in a long stretch. */
    @Test
    fun fakeDacDriftsPastBoundBetweenPublishes() {
        val stretchMs = SEEK_WALL_MS
        val driftMs = kotlin.math.abs(heardMs(stretchMs - 1L) - (stretchMs - 1L))
        assertTrue("fake DAC should drift past $BOUND_MS ms over $stretchMs ms, drift=$driftMs",
            driftMs > BOUND_MS)
    }

    /**
     * The invariant, asserted against the candidate's policy. Expected RED on 353e5228:
     * the controller's wall-clock extrapolation and the DAC part company by more than
     * [BOUND_MS] before the seek publish (260 ppm over ~90 s), i.e. shown lags/heard
     * outruns — the screen-sync bug, not a compile or harness failure.
     */
    @Test
    fun steadyPlaybackStaysWithin20msSteadySeekAndTakeover() {
        val maxErrorMs = currentPolicyMaxErrorMs()
        assertTrue(
            "candidate shown-vs-heard exceeded ${BOUND_MS} ms (max $maxErrorMs ms): " +
                "raw writer frames published on events only drift at DAC-vs-wall rate",
            maxErrorMs <= BOUND_MS,
        )
    }
}
