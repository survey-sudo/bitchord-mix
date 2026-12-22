package com.music.bitchord.playback.smart

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch 8A: Nirovi and Syvenu must never overlap. Concurrent forwards stacked their
 * transient native activation workspaces (+66.7 MiB peak on POCO M6 Pro, Wave 4);
 * sequential solo-threads execution bounds the peak to the larger single transient.
 *
 * The model-path lambdas are the observation points: each tracker resolves its model
 * path exactly once per track call, inside its own lock, before any inference. Blocking
 * the beat lambda therefore proves whether the vocal pass can start early.
 */
class SharedSpectrogramInferenceTest {
    private fun spec(frames: Int = 10) =
        MelSpectrogram.Spectrogram(FloatArray(frames * 128), frames = frames, mels = 128)

    @Test
    fun beatAndVocalPassesRunSequentiallyBeatFirst() {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val beatEntered = CountDownLatch(1)
        val releaseBeat = CountDownLatch(1)
        val vocalEntered = CountDownLatch(1)
        val tracker = BeatTracker(modelPath = {
            order.add("beat")
            beatEntered.countDown()
            releaseBeat.await(5, TimeUnit.SECONDS)
            "/nonexistent/nirovi_int8.ort"
        })
        val vocalPresence = VocalPresence(modelPath = {
            order.add("vocal")
            vocalEntered.countDown()
            "/nonexistent/syvenu.ort"
        })

        var outcome: SharedSpectrogramInference.Outcome? = null
        var failure: Throwable? = null
        val worker = Thread {
            try {
                outcome = SharedSpectrogramInference.infer(
                    spectrogram = spec(),
                    tracker = tracker,
                    vocalPresence = vocalPresence,
                    runVocals = true,
                    offsetSeconds = 0.0,
                    melMs = 0L,
                    shouldAbort = { false },
                    yield = { false },
                    beatLock = Any(),
                    vocalLock = Any(),
                )
            } catch (t: Throwable) {
                failure = t
            }
        }
        worker.start()
        assertTrue(beatEntered.await(5, TimeUnit.SECONDS), "beat pass started")
        Thread.sleep(200L)
        assertEquals(1L, vocalEntered.count, "vocal pass must not start while the beat pass is in flight")
        releaseBeat.countDown()
        worker.join(10_000L)
        assertFalse(worker.isAlive, "inference finished after the beat pass was released")
        assertNull(failure)
        assertEquals(listOf("beat", "vocal"), order.toList(), "beat first, then vocals, never overlapped")
        assertNull(outcome?.grid, "missing beat model resolves to no grid")
        assertNull(outcome?.presence, "missing vocal model resolves to no presence")
    }

    @Test
    fun abortedPassOpensNeitherModel() {
        val beatOpens = AtomicInteger(0)
        val vocalOpens = AtomicInteger(0)
        val tracker = BeatTracker(modelPath = { beatOpens.incrementAndGet(); "/nonexistent/nirovi_int8.ort" })
        val vocalPresence = VocalPresence(modelPath = { vocalOpens.incrementAndGet(); "/nonexistent/syvenu.ort" })

        val outcome = SharedSpectrogramInference.infer(
            spectrogram = spec(),
            tracker = tracker,
            vocalPresence = vocalPresence,
            runVocals = true,
            offsetSeconds = 0.0,
            melMs = 0L,
            shouldAbort = { true },
            yield = { false },
            beatLock = Any(),
            vocalLock = Any(),
        )
        assertEquals(0, beatOpens.get(), "cancelled pass must not open the beat model")
        assertEquals(0, vocalOpens.get(), "cancelled pass must not open the vocal model")
        assertNull(outcome.grid)
        assertNull(outcome.presence)
    }

    @Test
    fun vocalsAreSkippedEntirelyWhenNotRequested() {
        val beatOpens = AtomicInteger(0)
        val vocalOpens = AtomicInteger(0)
        val tracker = BeatTracker(modelPath = { beatOpens.incrementAndGet(); "/nonexistent/nirovi_int8.ort" })
        val vocalPresence = VocalPresence(modelPath = { vocalOpens.incrementAndGet(); "/nonexistent/syvenu.ort" })

        SharedSpectrogramInference.infer(
            spectrogram = spec(),
            tracker = tracker,
            vocalPresence = vocalPresence,
            runVocals = false,
            offsetSeconds = 0.0,
            melMs = 0L,
            shouldAbort = { false },
            yield = { false },
            beatLock = Any(),
            vocalLock = Any(),
        )
        assertEquals(1, beatOpens.get())
        assertEquals(0, vocalOpens.get(), "runVocals=false must not touch the vocal model")
    }
}
