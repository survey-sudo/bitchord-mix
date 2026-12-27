package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.analysis.BeatVerificationRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The verifier's private BeatTracker session used to be releasable by
 * nobody: the analyzer's idle reaper and shutdown closed every other
 * holder, but the beat_this weights/workspace stayed resident for the
 * life of the process once consulted. [BeatThisGridVerifier.release]
 * now closes it (without initializing it just to release it), and the
 * next verification reopens lazily.
 */
class BeatThisGridVerifierReleaseTest {

    private fun request() = BeatVerificationRequest(
        beatsMs = listOf(500L, 1_000L, 1_500L, 2_000L),
        downbeatsMs = listOf(500L),
        bpm = 120.0,
        beatsPerBar = 4,
        gridConfidence = 0.5f,
        pcmMono = FloatArray(4_410),
        sampleRate = 44_100,
    )

    @Test
    fun releaseBeforeAnyVerifyDoesNotTouchTheModelPathOrThrow() {
        val calls = AtomicInteger(0)
        val verifier = BeatThisGridVerifier(modelPath = {
            calls.incrementAndGet()
            "/nonexistent/beat_this_final0_q8.onnx"
        })
        verifier.release()
        verifier.release()
        assertEquals(0, calls.get(), "release must not initialize the tracker just to close it")
    }

    @Test
    fun releaseAfterUnavailableVerifyKeepsVerifyWorking() {
        val verifier = BeatThisGridVerifier(modelPath = { "/nonexistent/beat_this_final0_q8.onnx" })
        val before = verifier.verify(request())
        assertFalse(before.trusted)
        verifier.release()
        val after = verifier.verify(request())
        assertFalse(after.trusted)
        assertEquals(before.note, after.note)
    }

    @Test
    fun longSongsUseTheSpectrogramTheyWereGiven() {
        // Their PCM is 11,025 Hz, the spectrogram is not. Without any PCM only the spectrogram can have been used:
        // the broken model file then gives no grid, where the PCM path would have said there is nothing to check.
        val dir = Files.createTempDirectory("beat-this-spectrogram").toFile()
        try {
            val model = File(dir, "beat_this_final0_q8.onnx").apply { writeBytes(ByteArray(64)) }
            val verifier = BeatThisGridVerifier(modelPath = { model.absolutePath })
            val spectrogram = MelSpectrogram.Spectrogram(FloatArray(100 * 128), frames = 100, mels = 128)
            val song = request().copy(pcmMono = FloatArray(0), sampleRate = 11_025)
            assertEquals("beat-this-no-grid", verifier.verify(song, spectrogram) { false }.note)
            assertEquals("beat-this-unavailable", verifier.verify(song, null) { false }.note)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun releaseAfterFailedOpenReopensOnNextVerify() {
        // A present-but-invalid model file: available, tracker initializes,
        // session open fails cleanly, and release must leave the verifier
        // able to retry the open on the next verification.
        val dir = Files.createTempDirectory("beat-this-release").toFile()
        try {
            val bogus = File(dir, "beat_this_final0_q8.onnx")
            bogus.writeBytes(byteArrayOf(0x1, 0x2, 0x3, 0x4))
            val calls = AtomicInteger(0)
            val verifier = BeatThisGridVerifier(modelPath = {
                calls.incrementAndGet()
                bogus.absolutePath
            })
            assertTrue(verifier.isAvailable())
            val first = verifier.verify(request())
            assertFalse(first.trusted)
            val callsAfterFirst = calls.get()
            assertTrue(callsAfterFirst > 0, "verify must consult the model path")
            verifier.release()
            verifier.release()
            val second = verifier.verify(request())
            assertFalse(second.trusted)
            assertTrue(
                calls.get() > callsAfterFirst,
                "verify after release must retry opening the session",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
