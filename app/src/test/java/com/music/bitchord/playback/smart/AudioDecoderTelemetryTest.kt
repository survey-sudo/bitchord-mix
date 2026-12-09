package com.music.bitchord.playback.smart

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class AudioDecoderTelemetryTest {
    private class Trace {
        val events = ArrayList<Map<String, Any?>>()
        private var now = 0L
        val telemetry = DecodeTelemetry("track-123", "whole_analysis", 0.0, 10.0,
            clock = { now.also { now += 7_000_000L } }, emit = { events += it })
    }

    private fun DecodeTelemetry.Attempt.output(samples: FloatArray) {
        frames += samples.size
        outcome = "decoded"
        reason = "decoded"
    }

    @Test fun ffmpegAttributionRequiresReturnedPcmAndPreservesPrimingAlignment() {
        val trace = Trace()
        val samples = floatArrayOf(0.25f, -0.5f, 1f)
        val result = AudioDecoder.decodeMonoRegion(0.0, { false }, trace.telemetry,
            ffmpeg = { attempt, chunks ->
                chunks += samples
                attempt.output(samples)
                1_000.0 to 0.002
            },
            mediaCodec = { _, _ -> fail("Successful FFmpeg decode must not fall back"); null },
        )!!

        assertEquals(0.0, result.second, 0.0)
        assertEquals(1_000.0, result.first.sampleRate, 0.0)
        assertArrayEquals(floatArrayOf(0f, 0f, 0.25f, -0.5f, 1f), result.first.samples, 0f)
        val event = trace.events.single()
        assertEquals("track-123", event["trackId"])
        assertEquals("whole_analysis", event["kind"])
        assertEquals(0.0, event["startSec"])
        assertEquals(10.0, event["endSec"])
        assertEquals("ffmpeg", event["backend"])
        assertEquals("preferred", event["selectionReason"])
        assertEquals("returned_pcm", event["outcome"])
        assertEquals(3L, event["frames"])
        assertEquals(7L, event["elapsedMs"])
    }

    @Test fun skipReasonsSelectMediaCodecWithoutAttributingEligibilityToFfmpeg() {
        for (reason in listOf("library_unavailable", "unsupported_format", "missing_initialization_data")) {
            val trace = Trace()
            val pcm = floatArrayOf(1f, 2f, 3f)
            val result = AudioDecoder.decodeMonoRegion(0.0, { false }, trace.telemetry,
                ffmpeg = { attempt, _ -> attempt.outcome = "skipped"; attempt.reason = reason; null },
                mediaCodec = { attempt, chunks -> chunks += pcm; attempt.output(pcm); 1_000.0 to 0.0 },
            )!!
            assertArrayEquals(pcm, result.first.samples, 0f)
            assertEquals(listOf("skipped", "returned_pcm"), trace.events.map { it["outcome"] })
            assertEquals(reason, trace.events.first()["reason"])
            assertEquals("mediacodec", trace.events.last()["backend"])
            assertEquals("ffmpeg_$reason", trace.events.last()["selectionReason"])
        }
    }

    @Test fun failedPartialFfmpegPcmIsClearedBeforeFallbackAndNegativeLeadIsStillTrimmed() {
        val trace = Trace()
        val result = AudioDecoder.decodeMonoRegion(0.0, { false }, trace.telemetry,
            ffmpeg = { attempt, chunks ->
                val partial = floatArrayOf(99f, 99f)
                chunks += partial
                attempt.frames = partial.size.toLong()
                attempt.reason = "decode_error"
                null
            },
            mediaCodec = { attempt, chunks ->
                assertEquals(0, chunks.size)
                val pcm = floatArrayOf(1f, 2f, 3f, 4f)
                chunks += pcm
                attempt.output(pcm)
                1_000.0 to -0.002
            },
        )!!
        assertArrayEquals(floatArrayOf(3f, 4f), result.first.samples, 0f)
        assertEquals(0.0, result.second, 0.0)
        assertEquals(listOf("failed", "returned_pcm"), trace.events.map { it["outcome"] })
        assertEquals("ffmpeg_decode_error", trace.events.last()["selectionReason"])
    }

    @Test fun abortedDecodeDoesNotFallBackOrClaimPcmEvenAfterReceivingSamples() {
        val trace = Trace()
        var polls = 0
        val result = AudioDecoder.decodeMonoRegion(0.0, { polls++; true }, trace.telemetry,
            ffmpeg = { attempt, chunks ->
                chunks += floatArrayOf(1f)
                attempt.frames = 1L
                attempt.outcome = "aborted"
                attempt.reason = "aborted"
                null
            },
            mediaCodec = { _, _ -> fail("Abort must keep the existing no-fallback behavior"); null },
        )
        assertNull(result)
        assertEquals(1, polls)
        assertEquals("aborted", trace.events.single()["outcome"])
    }

    @Test fun metadataWithoutUsablePcmAndWhollyTrimmedPcmAreNeverAttributedAsReturned() {
        for (samples in listOf(floatArrayOf(), floatArrayOf(1f, 2f))) {
            val trace = Trace()
            val result = AudioDecoder.decodeMonoRegion(0.0, { false }, trace.telemetry,
                ffmpeg = { attempt, chunks ->
                    chunks += samples
                    attempt.output(samples)
                    1_000.0 to -0.010
                },
                mediaCodec = { _, _ -> fail("Alignment rejection must not add a new fallback"); null },
            )
            assertNull(result)
            assertEquals("discarded", trace.events.single()["outcome"])
            assertEquals(if (samples.isEmpty()) "no_usable_pcm" else "alignment_rejected", trace.events.single()["reason"])
        }
    }

    @Test fun stalledDecodeStillThrowsAndTelemetryCannotChangeTheResult() {
        val trace = Trace()
        val failure = DecodeStalledException()
        try {
            AudioDecoder.decodeMonoRegion(0.0, { false }, trace.telemetry,
                ffmpeg = { attempt, _ -> attempt.reason = "stalled"; throw failure },
                mediaCodec = { _, _ -> fail("A stall must still propagate"); null },
            )
            fail("Expected stall")
        } catch (error: DecodeStalledException) {
            assertSame(failure, error)
        }
        assertEquals("stalled", trace.events.single()["reason"])
        assertFalse(trace.events.any { it["outcome"] == "returned_pcm" })

        val brokenSink = DecodeTelemetry("track-123", "mono_region", 0.0, 1.0, emit = { error("sink failed") })
        val samples = floatArrayOf(1f, -1f)
        val result = AudioDecoder.decodeMonoRegion(0.0, { false }, brokenSink,
            ffmpeg = { attempt, chunks -> chunks += samples; attempt.output(samples); 1_000.0 to 0.0 },
            mediaCodec = { _, _ -> fail("Telemetry failure must not cause fallback"); null },
        )!!
        assertArrayEquals(samples, result.first.samples, 0f)
    }
}
