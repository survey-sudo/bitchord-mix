package com.music.bitchord.playback.engine

import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.AutomixAnalysisSource
import com.music.bitchord.playback.smart.DecodeTelemetry
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalysisProvenance
import com.music.bitchord.playback.smart.TrackAnalyzer
import com.music.bitchord.playback.smart.resolveLiveTapeRoute
import com.music.bitchord.playback.smart.tapeMatchesAnalysis
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class TapeSourcePipelineTest {

    // ---- R1: source / rendition reconciliation & no cross-rendition mixing ----

    @Test fun liveYouTubeRoutePinsCanonicalOpusAndIgnoresAltPlaybackKey() {
        val route = resolveLiveTapeRoute(
            trackId = "vid12345678",
            resolvedUriString = "bitchord://watch?v=vid12345678",
            scheme = "bitchord",
            videoId = "vid12345678",
            sourceMediaId = "vid12345678",
            playbackCacheKey = "vid12345678#alt",
        )
        assertEquals(AutomixAnalysisSource.opusUri("vid12345678"), route.streamUri)
        assertEquals("vid12345678", route.cacheKey)
        assertNull("canonical YouTube Opus bypasses DirectSourceGate", route.gateMediaId)
    }

    @Test fun liveMatchedSourceRowUsesCanonicalYouTubeOpusInsteadOfAddonRow() {
        val matched = AutomixAnalysisSource.opusUri("ytMatched99")
        val route = resolveLiveTapeRoute(
            trackId = "saavn:999",
            resolvedUriString = matched,
            scheme = "bitchord",
            videoId = "ytMatched99",
            sourceMediaId = "ytMatched99",
            playbackCacheKey = "saavn|999",
        )
        assertEquals(matched, route.streamUri)
        assertEquals("ytMatched99", route.cacheKey)
        assertNull(route.gateMediaId)
    }

    @Test fun livePendingOrPickedSourceRowUsesOwnCacheKeyAndRequiresGate() {
        val uri = "bitchord://source?s=saavn&t=42"
        val route = resolveLiveTapeRoute(
            trackId = "saavn:42",
            resolvedUriString = uri,
            scheme = "bitchord",
            videoId = null,
            sourceMediaId = "saavn:42",
            playbackCacheKey = "saavn|42",
        )
        assertEquals(uri, route.streamUri)
        assertEquals("saavn|42", route.cacheKey)
        assertEquals("saavn:42", route.gateMediaId)
    }

    @Test fun providerFailureDuringGateProbeIsATapeMiss() = runBlocking {
        val result = tapeOrMiss<String> {
            decodeWithGate(
                activeTimeoutMs = 3000, aborted = { false },
                resolveGateId = { throw SecurityException("permission changed") },
                isAdmitted = { error("must not bypass gate") }, awaitOpen = {}, awaitUpdate = {},
                nowMs = { 0L }, runDecode = { error("must not decode") },
            )
        }
        assertNull(result)
    }

    @Test fun callerCancellationDuringProbeNeverReturnsAMiss() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var fellBack = false
        val task = async {
            tapeOrMiss<String> {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            fellBack = true
        }
        started.await()
        task.cancel()
        task.join()
        assertTrue(task.isCancelled)
        assertFalse(fellBack)
    }

    @Test fun standbyRechecksSourceMatchEvenWhenTheUpdatePrecededPublication() {
        val pending = Tape("source:1", "path", "asset", 48000, canonical = false)
        val matches = mutableSetOf<String>()
        assertFalse(pending.needsCanonicalRestage(matches::contains))
        matches += "source:2"
        assertFalse(pending.needsCanonicalRestage(matches::contains))
        matches += pending.id // No incoming tape was registered when the update fired.
        assertTrue(pending.needsCanonicalRestage(matches::contains))
        assertFalse(pending.copy(canonical = true).needsCanonicalRestage(matches::contains))
    }

    @Test fun tapeMatchesAnalysisBlocksCrossRenditionGridStemsAndTrim() {
        val ytAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = "saavn:42",
            bpm = 128.0,
            audibleStartTime = 0.4,
            provenance = TrackAnalysisProvenance(sourceHash = "hash-yt99"),
        )
        val provisionalAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = "saavn:42",
            bpm = 128.0,
            audibleStartTime = 0.15,
            provenance = TrackAnalysisProvenance(sourceHash = "hash-saavn42"),
        )
        val legacyCanonicalAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = "saavn:42",
            bpm = 128.0,
            audibleStartTime = 0.4,
            provenance = TrackAnalysisProvenance(sourceHash = null),
        )

        // Same rendition hash matches.
        assertTrue(
            tapeMatchesAnalysis("yt99", "hash-yt99", true, ytAnalysis, false, false, "saavn|42", true),
        )
        // Pending source tape must NOT use canonical YouTube analysis (grid/stems/trim).
        assertFalse(
            tapeMatchesAnalysis("saavn|42", "hash-saavn42", false, ytAnalysis, false, false, "saavn|42", true),
        )
        // Canonical YouTube tape must NOT use stale provisional source analysis.
        assertFalse(
            tapeMatchesAnalysis("yt99", "hash-yt99", true, provisionalAnalysis, true, true, "saavn|42", false),
        )
        // Pending source tape matches its own provisional analysis while pending.
        assertTrue(
            tapeMatchesAnalysis("saavn|42", "hash-saavn42", false, provisionalAnalysis, true, true, "saavn|42", false),
        )
        // Pending source tape must NOT use a legacy detached canonical row either.
        assertFalse(
            tapeMatchesAnalysis("saavn|42", "hash-saavn42", false, legacyCanonicalAnalysis, false, false, "saavn|42", true),
        )
        // Canonical tape still accepts legacy detached canonical row when no provisional mismatch exists.
        assertTrue(
            tapeMatchesAnalysis("yt99", "hash-yt99", true, legacyCanonicalAnalysis, false, false, null, false),
        )
        // Unverified ephemeral tape (no sourceHash) must NOT use a fingerprinted analysis.
        assertFalse(
            tapeMatchesAnalysis("yt99", null, true, ytAnalysis, false, false, null, false),
        )
    }

    // ---- R2: duration hint vs true EOF, bounded capacity, swallowed IO detection ----

    @Test fun capacityPlanningAllowsOverrunAndMissingHintWithinCapAndRejectsExcess() {
        // Live 180s metadata hint gets generous headroom (+120s -> 300s) so tracks longer than metadata don't truncate.
        val liveCap = planTapeCapacityFrames(180.0, streaming = true, availableBytes = TAPE_CACHE_CAP_BYTES)
        assertNotNull(liveCap)
        assertTrue("live capacity must exceed 180s+1s hint", liveCap!! >= 300L * TAPE_SAMPLE_RATE)
        assertTrue(TAPE_HEADER_BYTES + liveCap * TAPE_FRAME_BYTES <= TAPE_CACHE_CAP_BYTES)

        // Missing or zero duration hint is allowed with a bounded non-sparse window.
        val unknownCap = planTapeCapacityFrames(0.0, streaming = true, availableBytes = TAPE_CACHE_CAP_BYTES)
        assertNotNull(unknownCap)
        assertTrue(unknownCap!! >= 4L * 60L * TAPE_SAMPLE_RATE)
        assertTrue(TAPE_HEADER_BYTES + unknownCap * TAPE_FRAME_BYTES <= TAPE_CACHE_CAP_BYTES)

        // Locked active tapes clamp capacity cleanly to remaining space when minimum fits.
        val lockedRemaining = 100_000_000L // ~260s left in 600MB cap
        val clamped = planTapeCapacityFrames(180.0, streaming = true, availableBytes = lockedRemaining)
        assertNotNull(clamped)
        assertTrue(TAPE_HEADER_BYTES + clamped!! * TAPE_FRAME_BYTES <= lockedRemaining)

        // Tracks exceeding the 600MB cap or remaining budget fail cleanly.
        assertNull(planTapeCapacityFrames(2000.0, streaming = true, availableBytes = TAPE_CACHE_CAP_BYTES))
        assertNull(planTapeCapacityFrames(180.0, streaming = true, availableBytes = 10_000_000L))
        assertNull(planTapeCapacityFrames(Double.POSITIVE_INFINITY, streaming = true, availableBytes = TAPE_CACHE_CAP_BYTES))
    }

    @Test fun aCleanEarlyDecoderEofIsNotProofOfACompleteTrack() {
        val short = 14_400L * 48
        val full = 153L * 48000
        assertFalse(validTapeLength(short, 153.0, 14.4))
        assertFalse(validTapeLength(short, null, 153.0))
        assertFalse(validTapeLength(full - 12001, 153.0, 0.0))
        assertTrue(validTapeLength(full - 12000, 153.0, 200.0))
        assertTrue(validTapeLength(full, null, 155.0))
        assertTrue(validTapeLength(full, 153.0, 10.0))
        assertTrue(validTapeLength(full, null, Double.NaN))
        assertFalse(validTapeLength(0L, null, 0.0))
    }

    @Test fun runTapeDecodeRejectsSwallowedIoFailureAndSkipsMediaCodecFallback() {
        var readFailed = true
        var resets = 0
        var codecCalls = 0
        val telemetry = DecodeTelemetry("t1", "engine_tape", 0.0, 180.0, emit = {})

        // MediaExtractor swallowed IOException and FFmpeg returned non-null as if EOF was clean.
        val swallowed = AudioDecoder.runTapeDecode(
            abort = { false },
            readFailed = { readFailed },
            telemetry = telemetry,
            hasOutput = { true },
            reset = { resets++ },
            ffmpeg = { 48000.0 to 0.0 },
            mediaCodec = { codecCalls++; 48000.0 to 0.0 },
        )
        assertFalse("swallowed IO failure must never commit as clean EOF", swallowed)
        assertEquals(0, resets)
        assertEquals(0, codecCalls)

        // FFmpeg returned null after IO failure: must NOT reset or fall back to MediaCodec.
        val failedMidStream = AudioDecoder.runTapeDecode(
            abort = { false },
            readFailed = { true },
            telemetry = DecodeTelemetry("t1", "engine_tape", 0.0, 180.0, emit = {}),
            hasOutput = { true },
            reset = { resets++ },
            ffmpeg = { null },
            mediaCodec = { codecCalls++; 48000.0 to 0.0 },
        )
        assertFalse(failedMidStream)
        assertEquals(0, resets)
        assertEquals(0, codecCalls)

        // Overflow abort during FFmpeg: must NOT reset or fall back to MediaCodec.
        var overflowed = false
        val overflowResult = AudioDecoder.runTapeDecode(
            abort = { overflowed },
            readFailed = { false },
            telemetry = DecodeTelemetry("t1", "engine_tape", 0.0, 180.0, emit = {}),
            hasOutput = { true },
            reset = { resets++ },
            ffmpeg = { overflowed = true; null },
            mediaCodec = { codecCalls++; 48000.0 to 0.0 },
        )
        assertFalse(overflowResult)
        assertEquals(0, resets)
        assertEquals(0, codecCalls)

        // Genuine FFmpeg skip with no IO failure falls back cleanly to MediaCodec.
        readFailed = false
        val fallbackOk = AudioDecoder.runTapeDecode(
            abort = { false },
            readFailed = { readFailed },
            telemetry = DecodeTelemetry("t1", "engine_tape", 0.0, 180.0, emit = {}),
            hasOutput = { true },
            reset = { resets++ },
            ffmpeg = { it.outcome = "skipped"; it.reason = "unsupported_format"; null },
            mediaCodec = { codecCalls++; 48000.0 to 0.0 },
        )
        assertTrue(fallbackOk)
        assertEquals(1, resets)
        assertEquals(1, codecCalls)
    }

    // ---- R3 / R6: DirectSourceGate selective wait, cancellation & revalidation ----

    @Test fun decodeWithGateNeverDelaysCompleteStandby() = runBlocking {
        var gateWaits = 0
        val result = decodeWithGate(
            activeTimeoutMs = null,
            aborted = { false },
            resolveGateId = { null }, // complete on disk or canonical Opus
            isAdmitted = { false },
            awaitOpen = { gateWaits++ },
            awaitUpdate = { CompletableDeferred<Unit>().await() },
            nowMs = { 0L },
            runDecode = { "complete-tape" },
        )
        assertEquals("complete-tape", result)
        assertEquals(0, gateWaits)
    }

    @Test fun decodeWithGateRevalidatesWhenAnalysisMatchLandsDuringStandbyWait() = runBlocking {
        var needsGate = true
        val matchLanded = CompletableDeferred<Unit>()
        val gateOpened = CompletableDeferred<Unit>()
        var decodeRuns = 0

        val job = async {
            decodeWithGate(
                activeTimeoutMs = null,
                aborted = { false },
                resolveGateId = { if (needsGate) "saavn:42" else null },
                isAdmitted = { false },
                awaitOpen = { gateOpened.await() },
                awaitUpdate = { matchLanded.await() },
                nowMs = { 0L },
                runDecode = { decodeRuns++; "matched-canonical-tape" },
            )
        }
        yield()
        assertEquals(0, decodeRuns)
        // YouTube match lands while standby is waiting at the gate: revalidation drops the gate requirement.
        needsGate = false
        matchLanded.complete(Unit)
        assertEquals("matched-canonical-tape", job.await())
        assertEquals(1, decodeRuns)
    }

    @Test fun decodeWithGateHonorsCancellationStaleGenerationAndBoundedActiveTimeout() = runBlocking {
        // 1. Cancelled standby cancels gate wait cleanly without running decode.
        val gateEntered = CompletableDeferred<Unit>()
        val neverOpens = CompletableDeferred<Unit>()
        var decodeRuns = 0
        val cancelledJob = async {
            decodeWithGate(
                activeTimeoutMs = null,
                aborted = { false },
                resolveGateId = { "saavn:42" },
                isAdmitted = { false },
                awaitOpen = { gateEntered.complete(Unit); neverOpens.await() },
                awaitUpdate = { CompletableDeferred<Unit>().await() },
                nowMs = { 0L },
                runDecode = { decodeRuns++; "should-not-run" },
            )
        }
        gateEntered.await()
        cancelledJob.cancel()
        assertEquals(0, decodeRuns)

        // 2. Stale generation on wakeup aborts before entering decode.
        var stale = false
        val gateSignal = CompletableDeferred<Unit>()
        val staleJob = async {
            decodeWithGate(
                activeTimeoutMs = null,
                aborted = { stale },
                resolveGateId = { "saavn:42" },
                isAdmitted = { gateSignal.isCompleted },
                awaitOpen = { gateSignal.await() },
                awaitUpdate = { CompletableDeferred<Unit>().await() },
                nowMs = { 0L },
                runDecode = { decodeRuns++; "should-not-run" },
            )
        }
        yield()
        stale = true
        gateSignal.complete(Unit)
        assertNull(staleJob.await())
        assertEquals(0, decodeRuns)

        // 3. Active timeout remains bounded even if spurious updates wake the loop.
        var now = 1000L
        val spurious = AtomicInteger(0)
        val timedOut = decodeWithGate(
            activeTimeoutMs = 100L,
            aborted = { false },
            resolveGateId = { "saavn:42" },
            isAdmitted = { false },
            awaitOpen = { CompletableDeferred<Unit>().await() },
            awaitUpdate = {
                spurious.incrementAndGet()
                now += 60L
            },
            nowMs = { now },
            runDecode = { decodeRuns++; "should-not-run" },
        )
        assertNull(timedOut)
        assertEquals(0, decodeRuns)
        assertTrue(spurious.get() in 1..2)
    }

    // ---- R7: stable versioned identity, published path preservation, non-aliasing, cleanup ----

    @Test fun unpublishedLiveTapePromotesToStablePathAndPublishedPreservesDeckPath() {
        val dir = Files.createTempDirectory("tape-finalize-test").toFile()
        try {
            val completedPaths = ConcurrentHashMap<String, String>()
            val stableAsset = "canonical:vid1|vid1:1000:1000:2"
            val stableKeyHex = tapeKeyHex(tapeKeyBytes("vid1", stableAsset, "vid1"))
            val identity = TrackAnalyzer.CompletedTapeIdentity(stableAsset, "hash-vid1")

            // 1. Unpublished live tape (e.g. standby) is promoted to stable <keyHex>.pcm for reuse.
            val standbyFile = File(dir, "${TAPE_LIVE_PREFIX}standby.pcm").apply { writeBytes(ByteArray(32)) }
            val promoted = finalizeLiveTape(
                dir = dir,
                id = "vid1",
                copyKey = "vid1",
                ephemeralFile = standbyFile,
                ephemeralAsset = "live:uuid-1",
                written = 480000L,
                published = false,
                stableIdentity = identity,
                completedPaths = completedPaths,
                tapeComplete = { 0L },
                tapeReap = { false },
                evict = { File(it).delete() },
            )
            val expectedStable = File(dir, "$stableKeyHex.pcm")
            assertEquals(expectedStable.path, promoted.path)
            assertEquals(stableAsset, promoted.asset)
            assertEquals("hash-vid1", promoted.sourceHash)
            assertTrue(expectedStable.exists())
            assertFalse(standbyFile.exists())

            // 2. Published live tape keeps exact deck path while adopting stable asset and registering reuse.
            val activeAsset = "canonical:vid2|vid2:2000:2000:1"
            val activeKeyHex = tapeKeyHex(tapeKeyBytes("vid2", activeAsset, "vid2"))
            val activeFile = File(dir, "${TAPE_LIVE_PREFIX}active.pcm").apply { writeBytes(ByteArray(32)) }
            val finalizedActive = finalizeLiveTape(
                dir = dir,
                id = "vid2",
                copyKey = "vid2",
                ephemeralFile = activeFile,
                ephemeralAsset = "live:uuid-2",
                written = 960000L,
                published = true,
                stableIdentity = TrackAnalyzer.CompletedTapeIdentity(activeAsset, "hash-vid2"),
                completedPaths = completedPaths,
                tapeComplete = { 0L },
                tapeReap = { false },
                evict = { File(it).delete() },
            )
            assertEquals("published path must never change", activeFile.path, finalizedActive.path)
            assertTrue(activeFile.exists())
            assertEquals(activeAsset, finalizedActive.asset)
            assertEquals("hash-vid2", finalizedActive.sourceHash)
            assertEquals(activeFile.path, completedPaths[activeKeyHex])

            // 3. Incomplete or epoch-changed cache stays ephemeral and never aliases a stable key.
            val uncachedFile = File(dir, "${TAPE_LIVE_PREFIX}uncached.pcm").apply { writeBytes(ByteArray(32)) }
            val ephemeral = finalizeLiveTape(
                dir = dir,
                id = "vid3",
                copyKey = "vid3",
                ephemeralFile = uncachedFile,
                ephemeralAsset = "live:uuid-3",
                written = 240000L,
                published = false,
                stableIdentity = null,
                completedPaths = completedPaths,
                tapeComplete = { 0L },
                tapeReap = { false },
                evict = { File(it).delete() },
            )
            assertEquals(uncachedFile.path, ephemeral.path)
            assertEquals("live:uuid-3", ephemeral.asset)
            assertNull(ephemeral.sourceHash)
            assertFalse(completedPaths.containsValue(uncachedFile.path))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun livePromotionNeverReplacesALeasedOrConcurrentlyCreatedTarget() {
        val dir = Files.createTempDirectory("tape-lease").toFile()
        try {
            val identity = TrackAnalyzer.CompletedTapeIdentity("canonical:one", "hash")
            val key = tapeKeyHex(tapeKeyBytes("one", identity.asset, "one"))
            val stable = File(dir, "$key.pcm")
            for (race in listOf(false, true)) {
                stable.writeText("leased")
                val live = File(dir, "live-test.pcm").apply { writeText("new") }
                val tape = finalizeLiveTape(
                    dir, "one", "one", live, "live:one", 1L, false, identity, ConcurrentHashMap(),
                    tapeComplete = { 0L },
                    tapeReap = {
                        if (race) {
                            assertTrue(stable.delete())
                            stable.writeText("other writer")
                        }
                        race
                    },
                    evict = { error("No completed duplicate to evict") },
                )
                assertEquals(if (race) "other writer" else "leased", stable.readText())
                assertEquals(live.path, tape.path)
                assertEquals("new", live.readText())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun reapEphemeralTapesDeletesUnleasedOrphansAndSparesReferencedOrLeasedFiles() {
        val dir = Files.createTempDirectory("tape-reap-test").toFile()
        try {
            val orphan = File(dir, "${TAPE_LIVE_PREFIX}orphan.pcm").apply { writeBytes(ByteArray(16)) }
            val leased = File(dir, "${TAPE_LIVE_PREFIX}leased.pcm").apply { writeBytes(ByteArray(16)) }
            val reusedComplete = File(dir, "${TAPE_LIVE_PREFIX}reused.pcm").apply { writeBytes(ByteArray(16)) }
            val reusedIncomplete = File(dir, "${TAPE_LIVE_PREFIX}broken.pcm").apply { writeBytes(ByteArray(16)) }
            val stable = File(dir, "abcdef.pcm").apply { writeBytes(ByteArray(16)) }

            val completedPaths = ConcurrentHashMap<String, String>().apply {
                put("key-reused", reusedComplete.path)
                put("key-broken", reusedIncomplete.path)
            }

            reapEphemeralTapes(
                dir = dir,
                completedPaths = completedPaths,
                tapeComplete = { path -> if (path == reusedComplete.path) 48000L else 0L },
                tapeReap = { path ->
                    if (path == leased.path) false else File(path).delete()
                },
                evict = { path ->
                    if (path == leased.path) false else File(path).delete()
                },
            )

            assertFalse("unreferenced unleased ephemeral must be evicted", orphan.exists())
            assertTrue("leased ephemeral still in use must be spared", leased.exists())
            assertTrue("referenced complete ephemeral must stay reusable", reusedComplete.exists())
            assertFalse("referenced incomplete ephemeral must be reaped", reusedIncomplete.exists())
            assertNull("reaped alias must be pruned from completedPaths", completedPaths["key-broken"])
            assertEquals(reusedComplete.path, completedPaths["key-reused"])
            assertTrue("stable tape files are unaffected by ephemeral sweep", stable.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
