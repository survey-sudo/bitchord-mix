package com.music.bitchord.playback.engine

import kotlin.math.abs
import kotlin.math.floor
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Why `displayedMinusLiveMs` cannot be brought under 20 ms by changing the
 * MediaController position-publication policy alone, while the live UI clock
 * must stay untouched.
 *
 * Evidence from the M6 Wave 1/2 captures (POCO M6 Pro):
 * - `dumpsys media.audio_flinger` reports `HAL frame count: 2048` and
 *   `Normal frame count: 2048`.
 * - Every sampled raw `sourceFrame` is congruent modulo 2048 frames
 *   (e.g. GX1: 1903 mod 2048 across 74 samples / 200 s); the AudioTrack
 *   `playbackHeadPosition` the writer reads therefore advances in 2048-frame
 *   steps = 42.667 ms at 48 kHz.
 * - `EngineOutput.presentation` carries that quantized source/head together
 *   with the writer pass wall instant (refreshed every <= 10 ms), so
 *   `livePositionMs` is a 42.667 ms staircase plus 0..10 ms of writer-pass
 *   extrapolation. `livePositionMs - sourceClockMsRaw = [0, +10] ms` passes
 *   because both sides share the same quantized source snapshot.
 * - A MediaController (Media3 `MediaUtils.getUpdatedCurrentPositionMs`)
 *   extrapolates its last published `(position, eventTime)` pair linearly at
 *   playback speed 1x until the next publish. That line cannot follow a
 *   42.667 ms staircase: over any full HAL step a smooth 1x line has a
 *   minimum possible worst-case deviation of half a step = 21.33 ms, already
 *   above the 20 ms gate even before the 0..10 ms writer-pass term and the
 *   small DAC-vs-wall rate difference. That is the 23-29% breach rate
 *   observed in Wave 1/2 (44/172 rows), not a stale-publish bug.
 *
 * The tests below pin both halves of that boundary:
 * 1. the staircase itself (and that the passing live-vs-raw gate does not
 *    make the live clock smooth);
 * 2. the irreducible >20 ms worst-case of any smooth MediaController line
 *    against it;
 * 3. that on a continuous clock model a drift-gated controller publication
 *    policy would hold <= 20 ms, so the remaining gap is the live clock's
 *    quantization, which the supervisor guardrail requires to stay
 *    strictly unchanged.
 */
class MediaControllerQuantizationBoundaryTest {

    private companion object {
        const val FRAMES_PER_MS = 48L
        const val HAL_FRAME_COUNT = 2048L // POCO M6 Pro HAL/Normal frame count
        const val HAL_STEP_MS = HAL_FRAME_COUNT.toDouble() / FRAMES_PER_MS // 42.6667 ms
        const val WRITER_PASS_MS = 10L // writer loop publish cadence (<= horizon)
        const val SAMPLE_INTERVAL_MS = 2_600.0
        const val DURATION_MS = 200_000.0
        const val BOUND_MS = 20.0
    }

    /** Quantized raw engine source clock (ms): 2048-frame AudioTrack head steps. */
    private fun rawStaircaseMs(tMs: Double, phaseMs: Double): Double {
        if (tMs < phaseMs) return 0.0
        return HAL_STEP_MS * (floor((tMs - phaseMs) / HAL_STEP_MS) + 1.0)
    }

    /**
     * The writer's last published quantized source reading: `status()` and the
     * engine snapshot both read that latest pass, never the mid-pass wall instant.
     */
    private fun rawAtLatestPassMs(tMs: Double, phaseMs: Double): Double {
        val passStart = floor(tMs / WRITER_PASS_MS) * WRITER_PASS_MS
        return rawStaircaseMs(passStart, phaseMs)
    }

    /**
     * Live UI clock as `EngineOutput.presentation` + `ShownPositionClock.extrapolate`
     * actually produce it: quantized source from the latest writer pass, advanced
     * at nominal 48 frames/ms only by the <= 10 ms since that pass.
     */
    private fun liveMs(tMs: Double, phaseMs: Double): Double {
        val passStart = floor(tMs / WRITER_PASS_MS) * WRITER_PASS_MS
        return rawAtLatestPassMs(tMs, phaseMs) + (tMs - passStart)
    }

    /** MediaController extrapolation of its last published pair until the next publish. */
    private fun controllerMs(publishedMs: Double, publishedAtMs: Double, nowMs: Double, speed: Double = 1.0): Double =
        publishedMs + (nowMs - publishedAtMs) * speed

    @Test
    fun liveClockIsA2048FrameStaircaseYetLiveMinusRawStaysWithinTenMs() {
        var maxLiveMinusRaw = 0.0
        var distinctSteps = 0L
        var lastStep: Long? = null
        var t = 0.0
        while (t < DURATION_MS) {
            val raw = rawAtLatestPassMs(t, phaseMs = 7.3)
            val live = liveMs(t, phaseMs = 7.3)
            val delta = live - raw
            assertTrue("live must not trail raw: $delta at $t", delta >= -1e-9)
            if (delta > maxLiveMinusRaw) maxLiveMinusRaw = delta
            // Track steps of the quantized audio clock itself across pass samples.
            val passStart = floor(t / WRITER_PASS_MS) * WRITER_PASS_MS
            val step = floor((passStart - 7.3) / HAL_STEP_MS).toLong()
            val prev = lastStep
            if (prev != null && step != prev) {
                assertTrue("raw head step must move forward", step > prev)
                distinctSteps += step - prev
            }
            lastStep = step
            t += 1.0
        }
        assertTrue("live - raw stayed within the passing [0, +10] ms gate (was $maxLiveMinusRaw)", maxLiveMinusRaw <= 10.0 + 1e-9)
        assertTrue("source clock really is 2048-frame stepped ($distinctSteps steps over 200 s)", distinctSteps > 4000)
    }

    @Test
    fun smoothControllerLineCannotStayWithin20MsOfTheQuantizedLiveClock() {
        // Best possible smooth 1x line against a 42.667 ms staircase: scan the
        // phase/offset over one full HAL step; worst-case deviation is >= half a step.
        var bestWorst = Double.MAX_VALUE
        var offset = 0.0
        while (offset <= HAL_STEP_MS) {
            var worst = 0.0
            var t = 0.0
            while (t <= HAL_STEP_MS * 3) {
                val live = rawStaircaseMs(t, phaseMs = 0.0)
                val line = t + offset
                val err = abs(line - live)
                if (err > worst) worst = err
                t += 0.05
            }
            if (worst < bestWorst) bestWorst = worst
            offset += 0.5
        }
        assertTrue(
            "smooth 1x controller vs ${HAL_STEP_MS} ms staircase: best worst-case ${bestWorst} ms must exceed $BOUND_MS ms",
            bestWorst >= HAL_STEP_MS / 2.0 - 1e-6,
        )
        assertTrue("half HAL step is already >20 ms (${bestWorst} ms)", bestWorst > BOUND_MS)

        // Reproduce the observed steady-state breach rate: controller anchored
        // once at t=0 then free-running at 1x while live staircases; sample at
        // ~2.6 s intervals as the QA receiver does.
        var anchoredMs = liveMs(0.0, phaseMs = 7.3)
        var n = 0
        var breaches = 0
        var worstErr = 0.0
        var t = SAMPLE_INTERVAL_MS
        while (t < DURATION_MS) {
            val displayed = controllerMs(anchoredMs, 0.0, t)
            val live = liveMs(t, phaseMs = 7.3)
            val err = abs(displayed - live)
            if (err > BOUND_MS) breaches++
            if (err > worstErr) worstErr = err
            n++
            t += SAMPLE_INTERVAL_MS
        }
        assertTrue("must reproduce Wave-1/2 breach shape (breaches=$breaches/$n worst=$worstErr)",
            breaches > 0 && breaches >= n / 10)
        assertTrue("worst error approaches a full HAL step ($worstErr ms)", worstErr > HAL_STEP_MS * 0.75)
    }

    @Test
    fun driftGatedControllerPublicationWouldHold20MsOnAContinuousClock() {
        // Counterfactual: if the audio clock were continuous (a smooth DAC at
        // 1.00026x wall rate, the existing ShownPositionClockTest model), a
        // controller publication that re-anchors whenever its wall-clock
        // extrapolation drifts >8 ms from the live clock would hold <=10 ms
        // across steady playback, a seek and a takeover. This isolates the
        // publication-age component from the 2048-frame quantization boundary.
        val dacRate = 1.00026
        val writerMs = 20L
        val seekWallMs = 90_000L
        val seekJumpMs = 30_000L
        val takeoverWallMs = 150_000L
        fun heardMs(wallMs: Long): Long {
            val dac = wallMs * dacRate
            return when {
                wallMs < seekWallMs -> dac.toLong()
                wallMs < takeoverWallMs -> (dac + seekJumpMs).toLong()
                else -> ((wallMs - takeoverWallMs) * dacRate + 45_000L).toLong()
            }
        }
        fun writerSnapshotMs(wallMs: Long): Long = heardMs(wallMs - wallMs % writerMs)
        var publishedMs = writerSnapshotMs(0L).toDouble()
        var publishedWallMs = 0L
        var maxErr = 0.0
        var wall = 0L
        while (wall <= 180_000L) {
            if (wall == seekWallMs || wall == takeoverWallMs) {
                publishedMs = writerSnapshotMs(wall).toDouble()
                publishedWallMs = wall
            } else if (wall % 20L == 0L) {
                val actual = heardMs(wall - wall % writerMs).toDouble()
                val extrapolated = controllerMs(publishedMs, publishedWallMs.toDouble(), wall.toDouble())
                if (abs(actual - extrapolated) > 8.0) {
                    publishedMs = actual
                    publishedWallMs = wall
                }
            }
            val displayed = controllerMs(publishedMs, publishedWallMs.toDouble(), wall.toDouble())
            val err = abs(displayed - heardMs(wall))
            if (err > maxErr) maxErr = err
            wall++
        }
        assertTrue("drift-gated controller publication on a continuous clock must stay <=20 ms (max $maxErr ms)",
            maxErr <= BOUND_MS)
        assertTrue("and within the <=10 ms target in this model (max $maxErr ms)", maxErr <= 10.0)
    }
}
