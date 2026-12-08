package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StemPerceptionTimelineTest {
    @Test fun applyStemPerceptionOverlaysTheTailWithoutClobberingTrackZeroOrLaterFrames() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { false },
            capabilities = { 0 },
            planSelector = TransitionPlanSelector { error("planning is not part of stem perception") },
            decodeRegion = { _, _, _, _ -> null },
            separateStems = { _, _, _, _, _, _ -> null },
            mainDispatcher = Dispatchers.Unconfined,
            telemetryEvent = { _, _ -> },
        )
        try {
            val original = List(10 * 50) { 0.1f + it * 0.001f }
            val analysis = TrackAnalysis(trackId = "tail", duration = 10.0, vocalPresence50fps = original)
            val vocal = FloatArray(1_000) { 0.1f }
            val stems = StemSet(
                sampleRate = 1_000,
                frames = vocal.size,
                regionStartSec = 8.0,
                left = mapOf(StemKind.VOCALS to vocal),
                right = mapOf(StemKind.VOCALS to vocal),
                stemCount = 2,
                confidence = 1f,
            )
            val mix = LoopRegion(FloatArray(1_000) { 0.2f }, FloatArray(1_000) { 0.2f }, 8.0)
            val updated = preparer.applyStemPerception(analysis, stems, mix)
            assertEquals(500, updated.vocalPresence50fps.size)
            assertEquals(original.subList(0, 400), updated.vocalPresence50fps.subList(0, 400))
            assertEquals(original.subList(450, 500), updated.vocalPresence50fps.subList(450, 500))
            assertTrue(updated.vocalPresence50fps.subList(400, 450).all { it > 0.9f })
            assertEquals("the published input stays immutable", 0.5f, original[400], 0.00001f)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test fun shortOrMissingExistingCurveGetsAWholeTrackSizedSafeOverlay() {
        for (existing in listOf(emptyList(), List(20) { 0.4f })) {
            val merged = mergeStemVocalPresence(existing, FloatArray(50) { 0.9f }, 8.0, 9.0, 10.0)
            assertEquals(500, merged.size)
            assertEquals(existing, merged.take(existing.size))
            assertTrue(merged.subList(existing.size, 400).all { it == 0f })
            assertTrue(merged.subList(400, 450).all { it == 0.9f })
            assertTrue(merged.drop(450).all { it == 0f })
        }
    }

    @Test fun fractionalWindowOnlyOwnsGlobalFramesInsideItsHalfOpenBounds() {
        val original = List(10) { 0.1f }
        val merged = mergeStemVocalPresence(original, floatArrayOf(0.7f, 0.8f), 0.015, 0.055, 0.2)
        // Global timestamps are 0, .02, .04, .06 ...; only .02 and .04 are in the window.
        assertEquals(listOf(0.1f, 0.7f, 0.8f, 0.1f), merged.take(4))
        assertEquals(original.drop(3), merged.drop(3))
    }

    @Test fun windowsBeyondTrackBoundsAndShortMeasurementsNeverClobberOtherFrames() {
        val original = List(100) { 0.2f }
        val atEnd = mergeStemVocalPresence(original, floatArrayOf(0.8f, 0.9f, 1f), 1.98, 2.2, 2.0)
        assertEquals(original.take(99), atEnd.take(99))
        assertEquals(0.8f, atEnd[99], 0f)
        val short = mergeStemVocalPresence(original, floatArrayOf(0.8f), 1.0, 1.2, 2.0)
        assertEquals(0.8f, short[50], 0f)
        assertEquals(original.drop(51), short.drop(51))
        assertSame(original, mergeStemVocalPresence(original, floatArrayOf(1f), 3.0, 3.1, 1.0))
        assertSame(original, mergeStemVocalPresence(original, floatArrayOf(1f), Double.NaN, 3.1, 2.0))
        assertEquals(emptyList<Float>(), mergeStemVocalPresence(emptyList(), floatArrayOf(1f), 1.0, 1.1, 0.0))
    }
}
