package com.music.bitchord.playback.engine

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.common.util.concurrent.Futures
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.djmix.EngineMixReceipt
import com.music.bitchord.playback.djmix.EngineSeekAssets
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PrepRequest
import com.music.bitchord.playback.djmix.PrepTrack
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalyzer
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * End-to-end engine entry after ExoPlayer already started an online-style song: real [EnginePlayer]
 * on the native engine with [FakeSpeakerTrack], real [EngineEntryCoordinator] and
 * [EngineMidSongSwitch]. Nothing calls prev/next inside a scenario: once A is entered naturally,
 * the pair's mix must actually sound at handoff (completeEngineMix outcome DONE with the armed
 * planId and generation, native HANDOVER event, no safety net, no fallback).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class, FakeAudioManager::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineEntryCoordinatorTest {
    private companion object { const val FRAMES: Long = 2_880_000L }
    private val app = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private val songs = HashMap<String, Tape>()
    private val sourceLeft = HashMap<String, FloatArray>()
    private val createdEngines = Collections.synchronizedList(mutableListOf<EnginePlayer>())
    private val releasedEngines = Collections.newSetFromMap(IdentityHashMap<EnginePlayer, Boolean>())

    @Before fun setUp() {
        Speaker.reset()
        dir = Files.createTempDirectory("engine-entry-coord").toFile()
        listOf("ea" to 11, "eb" to 22, "ec" to 33).forEach { (id, seed) ->
            val random = Random(seed * 7919L)
            val mono = FloatArray(FRAMES.toInt())
            for (i in mono.indices) mono[i] = (random.nextDouble() * 0.4 - 0.2).toFloat()
            sourceLeft[id] = mono
            val pcm = FloatArray(FRAMES.toInt() * 2)
            for (i in mono.indices) {
                pcm[i * 2] = mono[i]
                pcm[i * 2 + 1] = mono[i]
            }
            val file = File(dir, "$id.pcm")
            val writer = NativeEngine.tapeCreate(file.path, FRAMES, ByteArray(32) { id.hashCode().toByte() })
            var off = 0
            val block = 48_000 * 2
            while (off < pcm.size) {
                val len = minOf(block, pcm.size - off)
                val part = pcm.copyOfRange(off, off + len)
                check(NativeEngine.tapeAppend(writer, part, len / 2))
                off += len
            }
            check(writer != 0L && NativeEngine.tapeFinish(writer, FRAMES))
            NativeEngine.tapeClose(writer, true)
            songs[id] = Tape(id, file.path, "asset-$id", FRAMES)
        }
    }

    private val decodeGates = Collections.synchronizedList(mutableListOf<java.util.concurrent.CountDownLatch>())

    private fun newDecodeGate(): java.util.concurrent.CountDownLatch =
        java.util.concurrent.CountDownLatch(1).also { decodeGates += it }

    @After fun tearDown() {
        for (g in decodeGates) g.countDown()
        decodeGates.clear()
        shadowOf(Looper.getMainLooper()).idle()
        for (p in createdEngines) {
            synchronized(releasedEngines) {
                if (releasedEngines.add(p)) runCatching { p.release() }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(30)
        Speaker.reset()
        // MockK's registry holds answers lambdas (capturing Rig -> this instance -> the
        // 34.6 MB sourceLeft arrays) with strong values: every test instance stays reachable
        // for the whole shared transport JVM unless the registry is cleared here.
        clearAllMocks()
        sourceLeft.clear()
        songs.clear()
        unmockkAll()
        dir.deleteRecursively()
    }

    // ---- Acceptance: both event orders, natural vs manual, plan really used ----

    @Test fun sourceCheckSettlingAfterAudibleEntrySwitchesWithoutCutAndUsesPlan() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            var sourceReady = false
            rig.preflightHook = { if (sourceReady) null else "no_playable_source" }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("entry to report waiting on source preflight") {
                rig.statuses.lastOrNull() == "Preparing audio for AutoMix"
            }
            rig.pumpTicks(15)
            assertTrue("A must still be on Exo before source settles", rig.activeEngine == null)
            assertEquals(0, rig.fakeExoState.pauseCalls)
            assertEquals(0, rig.fakeExoState.stopCalls)
            assertTrue(rig.fakeExoState.posMs > 800L)

            sourceReady = true
            rig.qualityFlow.tryEmit("ea")
            rig.pumpUntil("engine to take over over audible Exo", maxTicks = 900) { rig.activeEngine != null }

            assertEquals("Exo must not have been paused before engine commit", 0, rig.exoPauseCallsBeforeCommit)
            assertEquals(1, rig.fakeExoState.pauseCalls)
            assertEquals(1, rig.fakeExoState.stopCalls)
            assertTrue("commit position gap ${rig.commitPosDiffMs}ms too large",
                abs(rig.commitPosDiffMs) <= 35L)
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertEquals(0, rig.fakeExoState.userSeekCalls)
            assertEquals(0, rig.fakeExoState.prevNextCalls)

            val engine = rig.activeEngine!!
            rig.pumpUntil("planned pair mix to arm") {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix
            assertNotNull("planned mix must arm before exit\n${rig.dump()}", armed)
            assertEquals(10_800L, armed!!.frozenExitMs)
            rig.pumpUntil("planned mix to sound at handoff", maxTicks = 1_600) {
                rig.completions.any { it.second == "DONE" }
            }
            assertDoneMixUsed(rig, requireNotNull(armed))
        } finally {
            rig.close()
        }
    }

    @Test fun bKnownBeforeAnalysisReadyMixesOnceAnalysisLands() {
        val rig = Rig()
        try {
            rig.readyIds.remove("eb")
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over while B analysis pending", maxTicks = 900) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            rig.pumpUntil("A to reach mid-song with B still unanalysed") {
                engine.currentMediaItemIndex != 0 || engine.currentPosition >= 4_200L || rig.completions.isNotEmpty()
            }
            assertEquals(0, engine.currentMediaItemIndex)
            assertTrue("engine should not be handed back while analysis is pending", rig.fallbacks.isEmpty())

            rig.readyIds.add("eb")
            assertTrue(rig.analyzerUpdates.tryEmit("eb"))

            rig.pumpUntil("plan to arm after B analysis lands", maxTicks = 900) {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix
            assertNotNull("planned mix must arm once B analysis is ready\n${rig.dump()}", armed)
            rig.pumpUntil("planned mix to sound at handoff", maxTicks = 1_600) {
                rig.completions.any { it.second == "DONE" }
            }
            assertDoneMixUsed(rig, requireNotNull(armed))
        } finally {
            rig.close()
        }
    }

    @Test fun analysisReadyBeforeBKnownWakesOnQueueArrivalAndUsesPlan() {
        val rig = Rig()
        try {
            var bKnown = false
            rig.fakeExoState.setQueue(listOf(rig.item("ea")), startIndex = 0, startPos = 600L)
            rig.preflightHook = { if (bKnown && fakeItemHasB(rig)) null else "queue_window_open" }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("waiting status while B unknown") { rig.statuses.lastOrNull() == "Preparing audio for AutoMix" }
            rig.pumpTicks(5)
            assertNull(rig.activeEngine)

            bKnown = true
            rig.fakeExoState.addTail(rig.item("eb"))
            c.wake()
            rig.pumpUntil("engine to enter A once B is known", maxTicks = 900) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            assertEquals(listOf("ea", "eb"), (0 until engine.mediaItemCount).map { engine.getMediaItemAt(it).mediaId })
            rig.pumpUntil("planned mix to arm", maxTicks = 900) {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix
            assertNotNull("planned mix must arm after B arrival\n${rig.dump()}", armed)
            rig.pumpUntil("planned mix to sound at handoff", maxTicks = 1_600) {
                rig.completions.any { it.second == "DONE" }
            }
            assertDoneMixUsed(rig, requireNotNull(armed))
        } finally {
            rig.close()
        }
    }

    @Test fun naturalEntryMatchesManualNavigationIntoSamePair() {
        val natural = runPairUntilHandover(manual = false)
        val manual = runPairUntilHandover(manual = true)
        assertEquals(0, natural.prevNextCalls)
        assertEquals(0, natural.userSeekCalls)
        assertEquals(0, manual.prevNextCalls)
        assertEquals(1, manual.userSeekCalls)
        assertTrue("natural entry positions ${natural.entryPosMs} vs ${manual.entryPosMs}",
            abs(natural.entryPosMs - manual.entryPosMs) <= 120L)
        assertEquals(manual.frozenExitMs, natural.frozenExitMs)
        assertEquals(manual.overlapMs, natural.overlapMs)
        assertEquals(manual.recipeId, natural.recipeId)
        assertEquals(manual.planGeneration, natural.planGeneration)
    }

    @Test fun neverEntersDuringLegacyFadeAndWakesWhenPhaseClears() {
        val looper = shadowOf(Looper.getMainLooper())
        var phase: String? = "FADING"
        var directCalls = 0
        var midCalls = 0
        val exo = FakeExoState().also {
            it.setQueue(listOf(item("ea"), item("eb")), 0, 100L)
            it.playing = false
            it.playWhenReady = false
        }
        val statuses = mutableListOf<String?>()
        val flow = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val c = EngineEntryCoordinator(
            scope = scope,
            exoProvider = { exo.proxy() },
            canConsiderEntry = { true },
            verdictFor = { target, allowAudible ->
                engineEntryVerdict(EngineEntryState(
                    flagOn = true, killSwitch = false, automixOn = true, speedUnity = true, skipSilenceOff = true,
                    breakerOpen = false, bitPerfectOff = true, engineActive = false,
                    targetMediaId = target, currentMediaId = exo.items.getOrNull(exo.index)?.mediaId,
                    controllerReady = true, legacyPhase = phase, versionSwapActive = false, speakersActive = false,
                    itemAudibleMs = if (!allowAudible && !directEntryAllowed(
                            exo.posMs, exo.playing, exo.playWhenReady, exo.heardPastGraceNow(),
                        )) exo.posMs else null,
                ))
            },
            preflight = { _, _ -> null },
            streamAllowed = { true },
            canMidSongRendition = { true },
            directEnter = { directCalls++; null },
            midSongEnter = { _, _ -> midCalls++; null },
            note = { _, _, _, _ -> },
            onStatus = { statuses += it },
            qualityChanges = flow,
        )
        try {
            c.start("ea", 0)
            repeat(10) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            assertEquals(0, directCalls)
            assertEquals(0, midCalls)
            assertEquals("Finishing the current fade", statuses.last())

            phase = null
            c.wake()
            repeat(10) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            assertEquals(1, directCalls)
            assertNull(statuses.last())
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    @Test fun qualityUpgradeFlowEmissionWakesCoordinatorWithoutPrevNext() {
        val looper = shadowOf(Looper.getMainLooper())
        var needsUpgrade = true
        var directCalls = 0
        val exo = FakeExoState().also {
            it.setQueue(listOf(item("ea"), item("eb")), 0, 100L)
        }
        val flow = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val c = EngineEntryCoordinator(
            scope = scope,
            exoProvider = { exo.proxy() },
            canConsiderEntry = { true },
            verdictFor = { target, _ ->
                engineEntryVerdict(EngineEntryState(
                    flagOn = true, killSwitch = false, automixOn = true, speedUnity = true, skipSilenceOff = true,
                    breakerOpen = false, bitPerfectOff = true, engineActive = false,
                    targetMediaId = target, currentMediaId = exo.items.getOrNull(exo.index)?.mediaId,
                    controllerReady = true, legacyPhase = null, versionSwapActive = false, speakersActive = false,
                    needsExoSource = needsUpgrade,
                ))
            },
            preflight = { _, _ -> null },
            streamAllowed = { true },
            canMidSongRendition = { true },
            directEnter = { directCalls++; null },
            midSongEnter = { _, _ -> null },
            note = { _, _, _, _ -> },
            onStatus = {},
            qualityChanges = flow,
        )
        try {
            c.start("ea", 0)
            repeat(10) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            assertEquals(0, directCalls)

            needsUpgrade = false
            flow.tryEmit("ea")
            repeat(10) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            assertEquals(1, directCalls)
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    // ---- Q1: audio quality / pending better-copy lookup ----

    @Test fun runningLookupFinishesBeforeEntryInsteadOfBeingCancelled() {
        val looper = shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val exo = FakeExoState().also { it.setQueue(listOf(item("ea"), item("eb")), 0, 600L) }
        var lookupCancelled = false
        var lookupFinished = false
        val lookupJob = scope.launch {
            try {
                delay(1_200)
                lookupFinished = true
            } catch (c: kotlinx.coroutines.CancellationException) {
                lookupCancelled = true
                throw c
            }
        }
        var enteredWhileLookupOpen = false
        var midCalls = 0
        val c = EngineEntryCoordinator(
            scope = scope, exoProvider = { exo.proxy() }, canConsiderEntry = { true },
            verdictFor = { _, allowAudible ->
                if (allowAudible) EngineEntryVerdict.ALLOWED else EngineEntryVerdict("exo_audible(600)", false)
            },
            preflight = { _, _ -> null }, streamAllowed = { true }, canMidSongRendition = { true },
            directEnter = { fail("audible path must use mid-song entry"); null },
            midSongEnter = { _, _ ->
                midCalls++
                if (!lookupFinished) enteredWhileLookupOpen = true
                null
            },
            note = { _, _, _, _ -> }, onStatus = {}, qualityChanges = MutableSharedFlow(),
            awaitUpgradeLookup = { lookupJob.join() },
        )
        try {
            c.start("ea", 0)
            repeat(40) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(2) }
            assertTrue("lookup should still be running part-way through first pass", !lookupFinished)
            val deadline = System.currentTimeMillis() + 10_000L
            while ((lookupJob.isActive || midCalls == 0) && System.currentTimeMillis() < deadline) {
                looper.idleFor(Duration.ofMillis(20))
                Thread.sleep(5)
            }
            repeat(10) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            assertTrue("already running lookup must not be cancelled by entry", !lookupCancelled && lookupFinished)
            assertFalse("entry must wait for lookup completion", enteredWhileLookupOpen)
            assertEquals(1, midCalls)
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    @Test fun runningLookupProvingBetterCopyKeepsBetterCopyOnExoAfterAwait() {
        val looper = shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val exo = FakeExoState().also { it.setQueue(listOf(item("ea"), item("eb")), 0, 600L) }
        var cacheTagNow: String? = null
        val lookupJob = scope.launch {
            delay(800)
            // Simulates PlaybackService swapIn marking item URI with &q= rendition marker.
            cacheTagNow = "flac"
        }
        var midCalls = 0
        val reasons = CopyOnWriteArrayList<String>()
        val c = EngineEntryCoordinator(
            scope = scope, exoProvider = { exo.proxy() }, canConsiderEntry = { true },
            verdictFor = { _, _ ->
                if (cacheTagNow != null) EngineEntryVerdict("source_upgrade", true) else EngineEntryVerdict.ALLOWED
            },
            preflight = { _, _ -> null }, streamAllowed = { true }, canMidSongRendition = { true },
            directEnter = { midCalls++; null },
            midSongEnter = { _, _ -> midCalls++; null },
            note = { _, _, _, r -> reasons += r }, onStatus = {}, qualityChanges = MutableSharedFlow(),
            awaitUpgradeLookup = { lookupJob.join() },
        )
        try {
            c.start("ea", 0)
            repeat(90) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            assertTrue(cacheTagNow != null && lookupJob.isCompleted)
            assertEquals("better copy swapped into Exo must not be replaced by engine tape", 0, midCalls)
            assertTrue(reasons.any { it.contains("source_upgrade") })
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    @Test fun midSongEntryWaitsForActiveLookupAndNeverCancelsItAtCommit() {
        val rig = Rig()
        try {
            var lookupCancelled = false
            var lookupFinished = false
            rig.upgradeJob = rig.scope.launch {
                try {
                    delay(2_000)
                    lookupFinished = true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    lookupCancelled = true
                    throw e
                }
            }
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(30)
            assertNull("engine must not build switch engine while lookup job is active", rig.lastSwitchEngine)
            assertNull(rig.activeEngine)

            rig.pumpUntil("engine to enter after lookup finishes", maxTicks = 900) { rig.activeEngine != null }
            assertTrue(lookupFinished)
            assertFalse("lookup must not have been cancelled by entry", lookupCancelled)
            assertFalse("switch engine must only be built after lookup completed",
                rig.upgradeActiveAtFirstSwitchEngine)
            assertEquals(1, rig.fakeExoState.pauseCalls)
        } finally {
            rig.close()
        }
    }

    // ---- Q2: the switch (PCM measurement + ramp + loudness) ----

    @Test fun midSongSwitchAlignsHeardPcmAndAppliesMatchingGainAtCommit() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 900) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            rig.pumpUntil("post-commit PCM heard", maxTicks = 200) { rig.heardFramesAfterCommit() >= 8_000L }

            val exoPos = rig.exoPosAtCommitMs!!
            val firstHeardIndex = rig.heardFrameIndexAtCommit
            val bestFrame = correlateSourceFrame(rig.heardPcm.toFloatArray(), firstHeardIndex, (exoPos * 48L).toLong(), 9_600)
            val heardSourceMs = bestFrame / 48.0
            val pcmJumpMs = heardSourceMs - exoPos
            println("PCM_SWITCH_MEASURE pcmJumpMs=%.3f reportedCommitDiffMs=%s toleranceMs=15 rampMs=%d firstHeardSrcMs=%.3f exoPosAtCommitMs=%.3f"
                .format(pcmJumpMs, rig.commitPosDiffMs.toString(), 25, heardSourceMs, exoPos))

            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertEquals(rig.savedExoVolumeAtCommit!!, engine.volume, 0.001f)
            assertTrue("engine volume after commit must equal original Exo volume",
                abs(engine.volume - 1f) < 0.001f)
            assertTrue("equal-power ramp must pass through intermediate gains on Exo: ${rig.fakeExoState.volumeLog}",
                rig.fakeExoState.volumeLog.any { it in 0.05f..0.95f })
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms".format(pcmJumpMs), abs(pcmJumpMs) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun volumeChangedDuringWarmupIsTheVolumeUsedAtCommit() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            // User changes the player volume while the silent prewarm is still running.
            rig.onMakeSwitchEngine = { rig.fakeExoState.volume = 0.4f }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over at changed volume", maxTicks = 900) { rig.activeEngine != null }
            assertEquals("commit must use the volume current at ramp start, not the one from switch start",
                0.4f, rig.savedExoVolumeAtCommit!!, 0.001f)
            assertEquals(0.4f, rig.activeEngine!!.volume, 0.001f)
        } finally {
            rig.close()
        }
    }

    @Test fun volumeChangedDuringWarmupIsWhatRampAbortRestores() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            rig.onMakeSwitchEngine = { rig.fakeExoState.volume = 0.4f }
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                rig.fakeExoState.pause()
                c.wake()
            }
            c.start("ea", 0)
            rig.pumpFineUntil(20_000) { fired }
            assertTrue("ramp phase was never reached", fired)
            var settle = 0
            while (rig.midSongInFlight > 0 && settle < 400) { rig.pumpTicks(1); settle++ }
            rig.pumpTicks(10)
            assertNull(rig.activeEngine)
            assertFalse(rig.fakeExoState.tornDown)
            assertEquals("ramp abort must restore the volume current when the ramp began, not the stale switch-start volume",
                0.4f, rig.fakeExoState.volume, 0.001f)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)
            assertAllPrewarmEnginesReleased(rig)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun commitRefusalCleansUpAndLeavesExoPlaying() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            rig.commitRefused = true
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpFineUntil(30_000) { rig.notes.any { it.contains("commit_unavailable") } }
            assertTrue("refused commit must be reported: ${rig.notes}", rig.notes.any { it.contains("commit_unavailable") })
            var settle = 0
            while (rig.midSongInFlight > 0 && settle < 400) { rig.pumpTicks(1); settle++ }
            rig.pumpTicks(10)
            assertNull("refused commit must not leave an engine owner", rig.activeEngine)
            assertFalse("refused commit must not tear down Exo", rig.fakeExoState.tornDown)
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)
            assertAllPrewarmEnginesReleased(rig)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun queueTailEditedDuringRampReachesEngineAtCommit() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                rig.fakeExoState.addTail(rig.item("ec"))
            }
            c.start("ea", 0)
            rig.pumpFineUntil(20_000) { fired || rig.activeEngine != null }
            assertTrue("ramp phase was never reached", fired)
            rig.pumpUntil("engine to take over after ramp tail edit", maxTicks = 600) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            val ids = (0 until engine.mediaItemCount).map { engine.getMediaItemAt(it).mediaId }
            assertEquals("song appended during the ramp must be in the committing engine's queue",
                listOf("ea", "eb", "ec"), ids)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun sleepTimerFlipDuringRampIsDeliveredToCommittedEngine() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                // "Pause after this song" flips while the takeover is pending: the armed mix
                // into B must be withdrawn at commit, before it can ever play.
                rig.sleepAfterTrack = true
            }
            c.start("ea", 0)
            rig.pumpFineUntil(20_000) { fired || rig.activeEngine != null }
            assertTrue("ramp phase was never reached", fired)
            rig.pumpUntil("engine takeover after sleep-timer flip", maxTicks = 900) { rig.activeEngine != null }
            assertNull("pending stop-after-track must withdraw the armed mix at commit",
                rig.activeEngine!!.planId())
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun midSongCommitHasNoSilenceHoleWithSlowSpeakerStart() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            // The writer needs real time to prime the device before play() (23520 frames in
            // 480-frame blocks at 3 ms each): a switch that ramps on the stationary seek
            // target commits into that priming window and leaves a hole.
            Speaker.writeDelayMs = 3
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            var ticks = 0
            var commitTick = -1
            var firstHeardTick = -1
            while (firstHeardTick < 0 && ticks < 900) {
                rig.pumpTicks(1)
                ticks++
                if (commitTick < 0 && rig.activeEngine != null) commitTick = ticks
                if (rig.activeEngine != null && rig.heardFramesAfterCommit() > 0) firstHeardTick = ticks
            }
            assertTrue("engine never committed\n${rig.dump()}", commitTick >= 0)
            assertTrue("no engine audio heard after commit\n${rig.dump()}", firstHeardTick >= 0)
            val silenceMs = (firstHeardTick - commitTick) * 20L
            println("SILENCE_HOLE_MEASURE silenceMs=$silenceMs commitTick=$commitTick firstHeardTick=$firstHeardTick")
            assertTrue("silence hole of ${silenceMs}ms across the commit", silenceMs <= 40L)

            rig.pumpUntil("post-commit PCM heard", maxTicks = 200) { rig.heardFramesAfterCommit() >= 8_000L }
            val exoPos = rig.exoPosAtCommitMs!!
            val bestFrame = correlateSourceFrame(rig.heardPcm.toFloatArray(), rig.heardFrameIndexAtCommit, (exoPos * 48L).toLong(), 9_600)
            val pcmJumpMs = bestFrame / 48.0 - exoPos
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms (repeat)".format(pcmJumpMs), abs(pcmJumpMs) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun midSongAlignmentCompensatesOutputLatency() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            Speaker.latencyFrames = 4_800 // 100 ms of mixer/HAL latency (speaker-like; Bluetooth is worse)
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 900) { rig.activeEngine != null }
            rig.pumpUntil("post-commit PCM heard", maxTicks = 300) { rig.heardFramesAfterCommit() >= 24_000L }
            // Heard positions were aligned, so the engine RAW head must lead Exo's heard
            // position by roughly the output latency. Aligning raw-to-heard would repeat
            // that much music at the takeover.
            assertTrue("raw commit diff ${rig.commitPosDiffMs}ms does not lead by the 100ms output latency",
                rig.commitPosDiffMs in 80L..120L)
            val exoPos = rig.exoPosAtCommitMs!!
            // First frame of the final segment in the tap (commit index minus what this
            // segment already delivered before the commit instant). Its source must match
            // Exo's position when that frame was delivered.
            val deliveredSinceFlush = maxOf(0L, rig.pushedSinceFlushAtCommit - Speaker.latencyFrames)
            val segmentStartIndex = rig.heardFrameIndexAtCommit - deliveredSinceFlush.toInt()
            // Exo's would-be position when that first segment frame is delivered: it advances
            // (latency - pushedSinceFlush) further frames between commit and that delivery.
            val expectedMs = exoPos + (Speaker.latencyFrames - rig.pushedSinceFlushAtCommit) / 48.0
            val bestFrame = correlateSourceFrame(rig.heardPcm.toFloatArray(), segmentStartIndex, (expectedMs * 48L).toLong(), 9_600)
            val pcmJumpMs = bestFrame / 48.0 - expectedMs
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms (repeat)".format(pcmJumpMs), abs(pcmJumpMs) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun midSongAlignmentFallsBackToHalLatencyWhenNoTimestamp() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            Speaker.timestampValid = false
            Speaker.latencyFrames = 1_920 // one HAL buffer (40 ms): the fallback estimate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 900) { rig.activeEngine != null }
            rig.pumpUntil("post-commit PCM heard", maxTicks = 300) { rig.heardFramesAfterCommit() >= 24_000L }
            assertTrue("raw commit diff ${rig.commitPosDiffMs}ms does not lead by the ~40ms HAL fallback latency",
                rig.commitPosDiffMs in 25L..55L)
            val exoPos = rig.exoPosAtCommitMs!!
            val deliveredSinceFlush = maxOf(0L, rig.pushedSinceFlushAtCommit - Speaker.latencyFrames)
            val segmentStartIndex = rig.heardFrameIndexAtCommit - deliveredSinceFlush.toInt()
            // Exo's would-be position when that first segment frame is delivered: it advances
            // (latency - pushedSinceFlush) further frames between commit and that delivery.
            val expectedMs = exoPos + (Speaker.latencyFrames - rig.pushedSinceFlushAtCommit) / 48.0
            val bestFrame = correlateSourceFrame(rig.heardPcm.toFloatArray(), segmentStartIndex, (expectedMs * 48L).toLong(), 9_600)
            val pcmJumpMs = bestFrame / 48.0 - expectedMs
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms (repeat)".format(pcmJumpMs), abs(pcmJumpMs) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun sleepTimerClearedDuringRampRestagesNextSongAtCommit() {
        val rig = Rig()
        try {
            rig.sleepAfterTrack = true // on when the takeover starts: stage() prepares nothing
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                rig.sleepAfterTrack = false // user switches "pause after this song" off mid-takeover
            }
            c.start("ea", 0)
            rig.pumpFineUntil(20_000) { fired || rig.activeEngine != null }
            assertTrue("ramp phase was never reached", fired)
            rig.pumpUntil("engine takeover after sleep-timer cleared", maxTicks = 900) { rig.activeEngine != null }
            // The switch-off must be replayed at commit so the next song gets staged again.
            rig.pumpUntil("next song staged after commit replay", maxTicks = 900) {
                rig.activeEngine!!.upcomingMix != null
            }
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    /** Source jump at the splice: first final-segment tap frame vs Exo's position when it was delivered. */
    private fun segmentSpliceJumpMs(rig: Rig): Double {
        val exoPos = rig.exoPosAtCommitMs!!
        val deliveredSinceFlush = maxOf(0L, rig.pushedSinceFlushAtCommit - Speaker.latencyFrames)
        val segmentStartIndex = rig.heardFrameIndexAtCommit - deliveredSinceFlush.toInt()
        val expectedMs = exoPos + (Speaker.latencyFrames - rig.pushedSinceFlushAtCommit) / 48.0
        val bestFrame = correlateSourceFrame(rig.heardPcm.toFloatArray(), segmentStartIndex, (expectedMs * 48L).toLong(), 9_600)
        return bestFrame / 48.0 - expectedMs
    }

    @Test fun pausedHeardSongSurvivesQueueEditRemoval() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("eb"), rig.item("ea")), startIndex = 1, startPos = 30_000L)
            rig.fakeExoState.advanceFrames(48_000) // sounding past the grace in this load
            rig.fakeExoState.pause()
            rig.fakeExoState.removeAt(0) // earlier song removed while paused: index 1 -> 0
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(40)
            assertNull("really-heard paused song must not direct-enter after a queue edit", rig.activeEngine)
            assertEquals(0, rig.directCalls)

            rig.fakeExoState.playing = true
            rig.fakeExoState.playWhenReady = true
            c.wake()
            rig.pumpUntil("mid-song takeover once played", maxTicks = 1_200) { rig.activeEngine != null }
            assertTrue(rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun lateTimestampLatencyConvergesAt180ms() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            Speaker.latencyFrames = 8_640 // 180 ms
            Speaker.timestampValidFromPlayed = 14_400 // timestamps only after 300 ms of output
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 1_500) { rig.activeEngine != null }
            rig.pumpUntil("post-commit PCM heard", maxTicks = 300) { rig.heardFramesAfterCommit() >= 24_000L }
            assertTrue("raw commit diff ${rig.commitPosDiffMs}ms does not lead by the 180ms latency",
                rig.commitPosDiffMs in 160L..200L)
            val jump = segmentSpliceJumpMs(rig)
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms (repeat)".format(jump), abs(jump) <= 15.0)
        } finally {
            rig.close()
        }
    }

    /** The M6 moves its playback head 2,048 frames (43 ms) at a time. Every takeover there failed to align. */
    @Test fun steppedPlaybackHeadStillAlignsMidSongAt20ms() = steppedHeadAligns(latencyFrames = 960)
    @Test fun steppedPlaybackHeadStillAlignsMidSongAt100ms() = steppedHeadAligns(latencyFrames = 4_800)
    @Test fun steppedPlaybackHeadStillAlignsMidSongAt180ms() = steppedHeadAligns(latencyFrames = 8_640)
    @Test fun steppedPlaybackHeadStillAlignsMidSongWithoutTimestamps() =
        steppedHeadAligns(latencyFrames = 4_800, timestamps = false)

    private fun steppedHeadAligns(latencyFrames: Long, timestamps: Boolean = true) {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            Speaker.headStepFrames = 2_048
            Speaker.latencyFrames = latencyFrames
            Speaker.timestampValid = timestamps
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 1_500) { rig.activeEngine != null }
            assertTrue("refused on the way: ${rig.notes}", rig.notes.none { "position_not_aligned" in it })
            rig.pumpUntil("post-commit PCM heard", maxTicks = 300) { rig.heardFramesAfterCommit() >= 24_000L }
            val jump = segmentSpliceJumpMs(rig)
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms".format(jump), abs(jump) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun neverTimestampUsesReportedLatencyAt250ms() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            Speaker.timestampValid = false
            Speaker.latencyFrames = 12_000 // 250 ms true latency; getLatency shadow reports it + buffer
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 1_500) { rig.activeEngine != null }
            rig.pumpUntil("post-commit PCM heard", maxTicks = 300) { rig.heardFramesAfterCommit() >= 24_000L }
            assertTrue("raw commit diff ${rig.commitPosDiffMs}ms does not lead by the reported 250ms latency",
                rig.commitPosDiffMs in 230L..270L)
            val jump = segmentSpliceJumpMs(rig)
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms (repeat)".format(jump), abs(jump) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun agedTimestampDoesNotInflateLatency() {
        val rig = Rig()
        try {
            rig.trackHeardPcm = true
            Speaker.latencyFrames = 2_880 // 60 ms
            Speaker.timestampAgeMs = 20 // reported position is 20 ms old
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 1_500) { rig.activeEngine != null }
            rig.pumpUntil("post-commit PCM heard", maxTicks = 300) { rig.heardFramesAfterCommit() >= 24_000L }
            assertTrue("raw commit diff ${rig.commitPosDiffMs}ms inflated by timestamp age (true latency 60ms)",
                rig.commitPosDiffMs in 45L..75L)
            val jump = segmentSpliceJumpMs(rig)
            assertTrue("heard PCM jump at switch %.3f ms exceeds 15 ms".format(jump), abs(jump) <= 15.0)
        } finally {
            rig.close()
        }
    }

    @Test fun rampVolumesSumToOne() {
        val rig = Rig()
        try {
            val sums = CopyOnWriteArrayList<Float>()
            rig.fakeExoState.onVolumeChanged = { exoV ->
                if (!rig.fakeExoState.tornDown) sums += exoV + (rig.lastSwitchEngine?.volume ?: 0f)
            }
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over", maxTicks = 1_500) { rig.activeEngine != null }
            assertTrue("ramp never sampled: $sums", sums.isNotEmpty())
            val maxSum = sums.maxOrNull()!!
            assertTrue("same-song ramp gains sum to $maxSum (level rise)", maxSum <= 1.02f)
        } finally {
            rig.close()
        }
    }

    @Test fun focusLossKeepsEngineRequestForResumeOnGain() {
        FakeAudioManager.reset()
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            rig.rampHook = { FakeAudioManager.deliverTransientLoss() }
            c.start("ea", 0)
            rig.pumpFineUntil(30_000) { rig.midSongInFlight == 0 && rig.lastSwitchEngine != null }
            rig.pumpTicks(20)
            assertNull(rig.activeEngine)
            assertFalse("Exo must be silent after the missed loss", rig.fakeExoState.playing)
            assertTrue("service must be told this pause is a focus loss (party sync)", rig.missedLossPauseNotified)
            assertNotNull("engine focus must be handed off for resume", rig.focusHandedOff)
            assertTrue("engine focus request must stay registered for resume, stack=${FakeAudioManager.stack.size}",
                FakeAudioManager.stack.isNotEmpty())
            FakeAudioManager.deliverGain()
            rig.pumpTicks(5)
            assertTrue("Exo resumes on the real gain", rig.fakeExoState.playWhenReady)
            assertTrue("kept request abandoned after the gain", FakeAudioManager.stack.isEmpty())
        } finally {
            rig.close()
        }
    }

    @Test fun permanentFocusLossDuringRampStaysPaused() {
        FakeAudioManager.reset()
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            rig.rampHook = { FakeAudioManager.deliverPermanentLoss() }
            c.start("ea", 0)
            rig.pumpFineUntil(30_000) { rig.midSongInFlight == 0 && rig.lastSwitchEngine != null }
            rig.pumpTicks(20)
            assertNull(rig.activeEngine)
            assertFalse("permanent loss: Exo stays paused", rig.fakeExoState.playing)
            assertFalse(rig.fakeExoState.playWhenReady)
            assertTrue("permanent loss releases the engine request", FakeAudioManager.stack.isEmpty())
            FakeAudioManager.deliverGain() // nothing registered: must not resurrect playback
            rig.pumpTicks(5)
            assertFalse(rig.fakeExoState.playWhenReady)
        } finally {
            rig.close()
        }
    }

    @Test fun joinSurvivesSecondWakeDuringRampSeekToStart() {
        val rig = Rig()
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            rig.fakeExoState.advanceFrames(48_000) // heard past grace (restart protection applies)
            val c = rig.coordinator()
            rig.rampHook = {
                // Previous-as-restart inside the ramp: discontinuity + state + isPlaying wakes.
                rig.fakeExoState.userSeekTo(0L)
                c.cancelForTransition()
                c.wake()
                c.wake()
                c.wake()
            }
            c.start("ea", 0)
            rig.pumpTicks(15)
            gate.countDown()
            rig.decodeGate = null
            rig.pumpUntil("takeover after restart seek", maxTicks = 2_000) { rig.activeEngine != null }
            assertEquals("restart during ramp must not direct-enter", 0, rig.directCalls)
            assertTrue("every build after the first must happen only after prior releases: ${rig.buildReleaseSnapshots}",
                rig.buildReleaseSnapshots.size >= 2 && rig.buildReleaseSnapshots.drop(1).all { snap -> snap.all { it } })
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun betterCopyArrivingDuringTapeCheckBlocksDirectEntry() {
        val rig = Rig()
        try {
            rig.canMidSongRenditionFlag = true
            rig.preflightHook = {
                rig.canMidSongRenditionFlag = false // a better copy lands while checkTape runs
                null
            }
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 100L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(40)
            assertNull("late better copy must block the direct entry", rig.activeEngine)
            assertEquals(0, rig.directCalls)
            assertTrue(rig.notes.any { it.contains("source_rendition") })
        } finally {
            rig.close()
        }
    }

    @Test fun sleepTimerOnOffDuringWarmupRestagesNextSong() {
        val rig = Rig()
        try {
            rig.sleepAfterTrack = false
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                rig.sleepAfterTrack = false // turned off again before commit
            }
            c.start("ea", 0)
            rig.pumpTicks(15) // switch built, decode still gated: timer capture already done (off)
            rig.sleepAfterTrack = true // on during warm-up: stage() must block (and remember)
            gate.countDown()
            rig.decodeGate = null
            rig.pumpFineUntil(30_000) { fired || rig.activeEngine != null }
            assertTrue("ramp phase was never reached", fired)
            rig.pumpUntil("engine takeover", maxTicks = 1_500) { rig.activeEngine != null }
            assertTrue("stage() must have recorded the block, or staging already proceeded",
                rig.stageBlockedAtCommit || rig.upcomingAtCommit)
            rig.pumpUntil("next song staged after commit replay", maxTicks = 1_500) {
                rig.activeEngine!!.upcomingMix != null
            }
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun skipBackToFailedSongGetsFreshFaultBudget() {
        val looper = shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val exo = FakeExoState().also { it.setQueue(listOf(item("ea"), item("eb")), 0, 2_000L) }
        var midCalls = 0
        val c = EngineEntryCoordinator(
            scope = scope, exoProvider = { exo.proxy() }, canConsiderEntry = { true },
            verdictFor = { _, allowAudible ->
                if (allowAudible) EngineEntryVerdict.ALLOWED else EngineEntryVerdict("exo_audible(2000)", false)
            },
            preflight = { _, _ -> null }, streamAllowed = { true }, canMidSongRendition = { true },
            directEnter = { null },
            midSongEnter = { _, _ -> midCalls++; "position_not_aligned" },
            note = { _, _, _, _ -> }, onStatus = {}, qualityChanges = MutableSharedFlow(),
        )
        try {
            c.start("ea", 0)
            // Drive the first visit to the cap of 3 (in-job retries + wakes).
            var guard = 0
            while (midCalls < 3 && guard < 60) {
                c.wake()
                looper.idleFor(Duration.ofSeconds(1))
                Thread.sleep(2)
                guard++
            }
            assertEquals(3, midCalls)
            // Leave by a skip/discontinuity, then come back the same way.
            exo.setQueue(listOf(item("eb"), item("ea")), 0, 2_000L)
            exo.userSeekTo(1_000L)
            repeat(3) { exo.tickBuffering() } // seek refill completes
            c.wake()
            exo.setQueue(listOf(item("ea"), item("eb")), 0, 2_000L)
            exo.userSeekTo(1_000L)
            repeat(3) { exo.tickBuffering() }
            c.wake()
            guard = 0
            while (midCalls < 4 && guard < 600) {
                looper.idleFor(Duration.ofMillis(20))
                Thread.sleep(2)
                guard++
            }
            assertEquals("returning by skip must get a fresh fault budget", 4, midCalls)
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    @Test fun newDownloadedIdsOnlyNewSincePrevious() {
        assertEquals(listOf("ea"), newDownloadedIds(emptySet(), mapOf("ea" to "u1")))
        assertEquals(emptyList<String>(), newDownloadedIds(setOf("ea"), mapOf("ea" to "u1")))
        assertEquals(listOf("eb"), newDownloadedIds(setOf("ea"), mapOf("ea" to "u1", "eb" to "u2")))
        assertEquals(emptyList<String>(), newDownloadedIds(setOf("ea", "eb"), mapOf("ea" to "u1")))
    }

    @Test fun liveStartGateHeld20sStillTakeover() {
        val rig = Rig()
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(15)
            assertNotNull(rig.lastSwitchEngine)
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                rig.pumpTicks(1)
            }
            gate.countDown()
            rig.decodeGate = null
            rig.pumpUntil("takeover after long gated decode", maxTicks = 2_000) { rig.activeEngine != null }
            assertTrue(rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    // ---- Q3: order near planned mix / end of song ----

    @Test fun nearSongEndNeverStartsMidSongTakeoverAndLeavesExoBoundaryIntact() {
        val rig = Rig()
        try {
            // 14 s remaining (< 20 s cutoff): stand down so Exo's boundary crossfade/transition owns handoff.
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 46_000L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(60)
            assertNull(rig.activeEngine)
            assertEquals(0, rig.fakeExoState.pauseCalls)
            assertEquals(0, rig.fakeExoState.stopCalls)
            assertTrue(rig.fakeExoState.isPlayingProxy())
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)
            assertTrue(rig.notes.any { it.contains("near_song_end") })
            assertNull(rig.currentStatus)

            // Legacy crossfade starting later must also be honoured and never interrupted.
            rig.legacyPhase = "FADING"
            rig.fakeExoState.posMs = 52_000L
            c.wake()
            rig.pumpTicks(20)
            assertNull(rig.activeEngine)
            assertEquals(0, rig.fakeExoState.pauseCalls)
        } finally {
            rig.close()
        }
    }

    @Test fun switchAlreadyWarmingUpAbortsCleanlyWhenSongCrossesNearEndCutoff() {
        val rig = Rig()
        try {
            // Starts with >20 s remaining (21.5 s), crosses the 20 s line during warm-up via hook.
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 38_500L)
            rig.onMakeSwitchEngine = { rig.fakeExoState.posMs = 40_500L }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(30)
            assertNull("takeover must stop trying once inside the last-20 s cutoff", rig.activeEngine)
            assertEquals(0, rig.fakeExoState.pauseCalls)
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)
            assertAllPrewarmEnginesReleased(rig)
            assertTrue(rig.notes.any { it.contains("near_song_end") })
        } finally {
            rig.close()
        }
    }

    // ---- Q4: lifecycle during warm-up AND during ramp ----

    @Test fun pauseDuringWarmupAndRampLeavesNoAudibleEngineAndRestoresState() {
        assertInterruptedCleanly("warmup", abortExpected = true) { rig, c, _ ->
            rig.fakeExoState.pause()
            c.wake() // PlaybackService.onIsPlayingChanged(false)
        }
        assertInterruptedCleanly("ramp", abortExpected = true) { rig, c, _ ->
            rig.fakeExoState.pause()
            c.wake()
        }
    }

    @Test fun seekDuringWarmupAndRampAbortsOldSwitchAndNeverLeavesBadState() {
        assertInterruptedCleanly("warmup", abortExpected = false) { rig, c, _ ->
            rig.fakeExoState.userSeekTo(12_000L)
            c.cancelForTransition() // PlaybackService.onPositionDiscontinuity(SEEK)
            c.wake()
        }
        assertInterruptedCleanly("ramp", abortExpected = false) { rig, c, _ ->
            rig.fakeExoState.userSeekTo(12_000L)
            c.cancelForTransition()
            c.wake()
        }
    }

    @Test fun skipDuringWarmupAndRampLeavesExoOnNewSongAndReleasesEngine() {
        assertInterruptedCleanly("warmup", abortExpected = true) { rig, c, _ ->
            rig.fakeExoState.onBufferingCleared = null // isolate the abort; refill-wake is covered by restart/join tests
            rig.fakeExoState.skipToNext()
            c.cancelForTransition() // PlaybackService.onMediaItemTransition
        }
        assertInterruptedCleanly("ramp", abortExpected = true) { rig, c, _ ->
            rig.fakeExoState.onBufferingCleared = null
            rig.fakeExoState.skipToNext()
            c.cancelForTransition()
        }
    }

    @Test fun queueEditDuringWarmupAndRampKeepsOneAudibleOwnerAndNoLeakedEngine() {
        assertInterruptedCleanly("warmup", abortExpected = false) { rig, c, _ ->
            rig.fakeExoState.addTail(rig.item("ec"))
            c.wake() // PlaybackService.onTimelineChanged(PLAYLIST_CHANGED)
        }
        assertInterruptedCleanly("ramp", abortExpected = false) { rig, c, _ ->
            rig.fakeExoState.addTail(rig.item("ec"))
            c.wake()
        }
    }

    @Test fun focusLossOrCallDuringWarmupAndRampRestoresFocusHandlingAndOneOwner() {
        // During warm-up Exo still owns focus handling and pauses on call/focus loss.
        assertInterruptedCleanly("warmup", abortExpected = true) { rig, c, _ ->
            assertTrue("Exo must still handle audio focus during warm-up", rig.fakeExoState.handlesFocus)
            rig.fakeExoState.focusLossPause()
            c.wake()
        }
        // During ramp Exo is yielding focus to engine; a focus loss that pauses engine aborts takeover.
        assertInterruptedCleanly("ramp", abortExpected = false) { rig, c, switchEngine ->
            switchEngine?.pause()
            rig.fakeExoState.focusLossPause()
            c.wake()
        }
    }

    // ---- Finding 1: a heard song must never be direct-entered just because Exo is momentarily
    // not playing (call/focus loss/rebuffer/pause during prewarm). Stand down; retry when playing. ----

    @Test fun focusLossDuringPrewarmStandsDownUntilFocusReturns() {
        runStandDownDuringHeldPrewarm { rig, c ->
            rig.fakeExoState.focusLossPause() // Exo still owns focus handling during warm-up
            c.wake()
        }
    }

    @Test fun rebufferDuringPrewarmStandsDownUntilPlayingAgain() {
        runStandDownDuringHeldPrewarm { rig, c ->
            rig.fakeExoState.playing = false // buffering: playWhenReady stays true
            c.wake()
        }
    }

    private fun runStandDownDuringHeldPrewarm(trigger: (Rig, EngineEntryCoordinator) -> Unit) {
        val rig = Rig()
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(15)
            assertNotNull("switch should be warming before the trigger", rig.lastSwitchEngine)
            assertNull(rig.activeEngine)

            trigger(rig, c)
            gate.countDown()
            rig.decodeGate = null
            rig.pumpTicks(40)
            assertNull("heard song must not be direct-entered while Exo is momentarily not playing", rig.activeEngine)
            assertEquals("Exo must not be stopped by a stand-down pass", 0, rig.fakeExoState.stopCalls)
            assertEquals("Exo queue must survive a stand-down pass", 2, rig.fakeExoState.items.size)
            assertFalse(rig.fakeExoState.tornDown)

            // Playback/focus returns: the next wake runs the mid-song switch, not a direct entry.
            rig.fakeExoState.playing = true
            rig.fakeExoState.playWhenReady = true
            c.wake()
            rig.pumpUntil("mid-song takeover after playback resumes", maxTicks = 1_200) { rig.activeEngine != null }
            assertTrue("resumed entry must be the gapless mid-song switch", rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun pausedHeardSongStandsDownUntilPlayed() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            rig.fakeExoState.pause() // song already heard (600 ms), now paused
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(30)
            assertNull("paused heard song must stand down, not direct-enter", rig.activeEngine)
            assertEquals(0, rig.fakeExoState.stopCalls)
            assertEquals(2, rig.fakeExoState.items.size)

            rig.fakeExoState.playing = true
            rig.fakeExoState.playWhenReady = true
            c.wake()
            rig.pumpUntil("mid-song takeover once played", maxTicks = 1_200) { rig.activeEngine != null }
            assertTrue("played entry must use the mid-song switch", rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun pausedFreshSongStillDirectEntersBeforeAudible() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 100L)
            rig.fakeExoState.playing = false
            rig.fakeExoState.playWhenReady = false
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("paused fresh entry before audible", maxTicks = 600) { rig.activeEngine != null }
            assertFalse("fresh paused entry uses the direct path", rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    // ---- Finding 2: unplug/call inside the focus handoff window. Neither player may keep
    // sounding, music must not move to the loudspeaker, and takeover must not restart alone. ----

    @Test fun headphoneUnplugDuringRampPausesExoAndDoesNotRestartOnLoudspeaker() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            var noisyDuringRamp: Boolean? = null
            rig.rampHook = {
                fired = true
                noisyDuringRamp = rig.fakeExoState.noisy
                rig.lastSwitchEngine?.pause() // engine noisy receiver trips and pauses the engine
                rig.fakeExoState.noisyLoss() // Exo hears the same broadcast if its handling is on
                c.wake()
            }
            c.start("ea", 0)
            rig.pumpFineUntil(20_000) { fired }
            assertTrue("ramp phase was never reached", fired)
            assertTrue("Exo becoming-noisy handling must stay ON during the handoff window", noisyDuringRamp == true)
            var settle = 0
            while (rig.midSongInFlight > 0 && settle < 400) { rig.pumpTicks(1); settle++ }
            rig.pumpTicks(10)
            assertNull(rig.activeEngine)
            assertFalse("neither player may keep sounding after unplug", rig.fakeExoState.playing)
            assertFalse(rig.fakeExoState.tornDown)
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)
            assertAllPrewarmEnginesReleased(rig)
            assertSingleAudibleOwner(rig)

            // onAudioDevicesRemoved -> requestOutputReconfiguration -> wake: still no restart.
            c.wake()
            rig.pumpTicks(30)
            assertNull("takeover must not restart by itself after unplug", rig.activeEngine)
            assertFalse(rig.fakeExoState.playing)
            assertFalse(rig.fakeExoState.tornDown)

            // User replugs / presses play: Exo resumes audibly, then takeover may proceed.
            rig.fakeExoState.playing = true
            rig.fakeExoState.playWhenReady = true
            c.wake()
            rig.pumpUntil("takeover after replug and play", maxTicks = 1_200) { rig.activeEngine != null }
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun focusLossDuringRampSilencesExoAndResumesOnGain() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                rig.fakeExoState.focusHeldByOther = true // a call gains focus; engine listener pauses it
                rig.lastSwitchEngine?.pause()
                c.wake()
            }
            c.start("ea", 0)
            rig.pumpFineUntil(20_000) { fired }
            assertTrue("ramp phase was never reached", fired)
            var settle = 0
            while (rig.midSongInFlight > 0 && settle < 400) { rig.pumpTicks(1); settle++ }
            rig.pumpTicks(10)
            assertNull(rig.activeEngine)
            assertFalse("Exo must not keep sounding into the call after the missed focus loss", rig.fakeExoState.playing)
            assertFalse("cleanup must pause Exo BEFORE its focus handling returns, so Media3 makes no fresh GAIN request",
                rig.fakeExoState.playWhenReady)
            assertFalse(rig.fakeExoState.tornDown)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)
            assertAllPrewarmEnginesReleased(rig)
            assertSingleAudibleOwner(rig)

            // Transient loss ends: Exo resumes as plain playback would, then takeover may proceed.
            rig.fakeExoState.focusGain()
            c.wake()
            rig.pumpUntil("takeover after focus regained", maxTicks = 1_200) { rig.activeEngine != null }
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    // ---- Finding 4: head-of-queue edits during a pending takeover must not be lost. ----

    @Test fun headRemovedDuringRampAbortsAndRetriesWithFreshQueue() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb"), rig.item("ec")), startIndex = 1, startPos = 600L)
            val c = rig.coordinator()
            var fired = false
            rig.rampHook = {
                fired = true
                rig.fakeExoState.removeAt(0) // user deletes the song before the current one
                c.wake()
            }
            c.start("eb", 1)
            rig.pumpFineUntil(20_000) { fired || rig.activeEngine != null }
            assertTrue("ramp phase was never reached", fired)
            rig.pumpUntil("takeover with the edited queue", maxTicks = 1_500) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            val ids = (0 until engine.mediaItemCount).map { engine.getMediaItemAt(it).mediaId }
            assertEquals("deleted head song must never come back in the committed engine", listOf("eb", "ec"), ids)
            assertEquals(0, engine.currentMediaItemIndex)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun headRemovedWhilePrewarmHeldAbortsAndRetriesWithFreshQueue() {
        val rig = Rig()
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb"), rig.item("ec")), startIndex = 1, startPos = 600L)
            val c = rig.coordinator()
            c.start("eb", 1)
            rig.pumpTicks(15)
            assertNotNull("switch should be warming before the edit", rig.lastSwitchEngine)
            rig.fakeExoState.removeAt(0)
            c.wake()
            gate.countDown()
            rig.decodeGate = null
            rig.pumpUntil("takeover with the edited queue", maxTicks = 1_500) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            val ids = (0 until engine.mediaItemCount).map { engine.getMediaItemAt(it).mediaId }
            assertEquals("deleted head song must never come back in the committed engine", listOf("eb", "ec"), ids)
            assertEquals(0, engine.currentMediaItemIndex)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun pausedRestoredSongNeverSoundedDirectEntersPastGrace() {
        val rig = Rig()
        try {
            // Queue restored paused at 30 s: never sounded in this load, playWhenReady=false.
            // (Loaded paused: isPlaying never true, unlike a user pause after sounding.)
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 30_000L)
            rig.fakeExoState.playing = false
            rig.fakeExoState.playWhenReady = false
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("direct entry for paused never-sounded restored song", maxTicks = 900) { rig.activeEngine != null }
            assertEquals(1, rig.directCalls)
            assertFalse("never-sounded paused entry uses the direct path", rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun pausedHeardSongPastGraceStillStandsDown() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 30_000L)
            rig.fakeExoState.markHeardPastGraceNow() // really heard in this load, then paused
            rig.fakeExoState.pause()
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(30)
            assertNull("really-heard paused song must not direct-enter", rig.activeEngine)
            assertEquals(0, rig.directCalls)
            assertEquals(0, rig.fakeExoState.stopCalls)

            rig.fakeExoState.playing = true
            rig.fakeExoState.playWhenReady = true
            c.wake()
            rig.pumpUntil("mid-song takeover once played", maxTicks = 1_200) { rig.activeEngine != null }
            assertTrue(rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun restartSeekDuringTakeoverDoesNotDirectEnterOverSoundingExo() {
        val rig = Rig()
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 2_000L)
            rig.fakeExoState.markHeardPastGraceNow() // Exo is sounding this song past the grace
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(15)
            assertNotNull(rig.lastSwitchEngine)
            assertNull(rig.activeEngine)

            rig.fakeExoState.userSeekTo(0L) // previous = restart to 0
            c.cancelForTransition() // PlaybackService.onPositionDiscontinuity(SEEK)
            c.wake()
            gate.countDown()
            rig.decodeGate = null
            rig.pumpUntil("prepared takeover after restart", maxTicks = 1_500) { rig.activeEngine != null }
            assertEquals("restart over sounding Exo must use the prepared switch, never a cold direct entry", 0, rig.directCalls)
            assertTrue("entry must be the gapless mid-song commit", rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun cancelledAttemptIsJoinedBeforeNextAttemptBuilds() {
        val rig = Rig()
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(15)
            assertNotNull(rig.lastSwitchEngine)

            rig.fakeExoState.userSeekTo(12_000L)
            c.cancelForTransition()
            // Exo not playing at wake: takes the cancel-and-relaunch path (join), not wakeAgain.
            rig.fakeExoState.pause()
            c.wake()
            gate.countDown()
            rig.decodeGate = null
            rig.fakeExoState.playing = true
            rig.fakeExoState.playWhenReady = true
            c.wake()
            rig.pumpUntil("takeover after seek", maxTicks = 1_500) { rig.activeEngine != null }
            assertTrue("a new attempt must not build its engine before the cancelled one is released: ${rig.buildReleaseSnapshots}",
                rig.buildReleaseSnapshots.size >= 2 && rig.buildReleaseSnapshots.drop(1).all { snap -> snap.all { it } })
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun substituteSongIsNotDirectEntered() {
        val rig = Rig()
        try {
            rig.canMidSongRenditionFlag = false // a better copy already chosen at resolve time
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 100L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(40)
            assertNull("a chosen better copy must never be swapped for the engine tape", rig.activeEngine)
            assertEquals(0, rig.directCalls)
            assertEquals(0, rig.fakeExoState.stopCalls)
            assertTrue(rig.notes.any { it.contains("source_rendition") })
        } finally {
            rig.close()
        }
    }

    @Test fun bluetoothRouteChangeDuringWarmupAndRampRestoresAttributesAndStopsSwitch() {
        assertInterruptedCleanly("warmup", abortExpected = true) { rig, c, _ ->
            rig.routeOk = false // PlaybackService route-change guard (cancelForTransition + wake)
            c.cancelForTransition()
        }
        assertInterruptedCleanly("ramp", abortExpected = true) { rig, c, _ ->
            rig.routeOk = false
            c.cancelForTransition()
        }
    }

    @Test fun autoMixSwitchedOffDuringWarmupAndRampStopsTryingImmediately() {
        assertInterruptedCleanly("warmup", abortExpected = true) { rig, c, _ ->
            rig.automixOn = false
            c.wake() // PlaybackService settings combine collector
        }
        assertInterruptedCleanly("ramp", abortExpected = true) { rig, c, _ ->
            rig.automixOn = false
            c.wake()
        }
    }

    @Test fun appKilledDuringWarmupAndRampReleasesPrewarmEngineAndRestoresVolume() {
        assertInterruptedCleanly("warmup", abortExpected = true) { rig, c, _ ->
            c.stop()
            rig.scope.cancel() // service onDestroy: coordinator.stop() and scope cancellation
        }
        assertInterruptedCleanly("ramp", abortExpected = true) { rig, c, _ ->
            c.stop()
            rig.scope.cancel()
        }
    }

    // ---- Same-song seek race during warm-up and ramp ----

    @Test fun sameSongSeekForwardWhilePrewarmHeldNeverPlaysPreSeekAudio() {
        runSameSongSeekWhilePrewarmHeld(startPos = 2_000L, targetMs = 15_000L, minHeardMs = 14_000.0, maxHeardMs = 20_000.0)
    }

    @Test fun sameSongSeekBackWhilePrewarmHeldNeverPlaysPreSeekAudio() {
        runSameSongSeekWhilePrewarmHeld(startPos = 9_000L, targetMs = 3_000L, minHeardMs = 0.0, maxHeardMs = 7_000.0)
    }

    @Test fun sameSongSeekDuringRampNeverPlaysPreSeekAudioAndAlignsTakeover() {
        val rig = Rig()
        rig.mixFromFrames = 1_632_000L
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 2_000L)
            rig.trackHeardPcm = true
            val c = rig.coordinator()
            var sought = false
            rig.rampHook = {
                // Seek synchronously inside the first ramp step; no cancelForTransition() from service here,
                // so only the seek epoch + Exo event wake can stop this switch before commit.
                rig.fakeExoState.userSeekTo(15_000L)
                rig.heardPcm.clear()
                sought = true
            }
            c.start("ea", 0)
            rig.pumpFineUntil(60_000) { sought }
            assertTrue("ramp phase was never reached for same-song seek", sought)
            rig.pumpTicks(10)

            // Now let the coordinator's normal post-seek pass run (service calls wake() on seek discontinuity).
            c.wake()
            rig.pumpUntil("post-seek engine takeover to commit", maxTicks = 1_200) { rig.activeEngine != null }
            rig.pumpUntil("post-seek PCM heard after commit", maxTicks = 600) { rig.heardFramesAfterCommit() >= 24_000L }

            assertPostSeekPcmContinuous(rig, minHeardMs = 14_500.0, maxHeardMs = 20_000.0, maxJumpMs = 25.0)
            assertEquals(0, rig.fakeExoState.prevNextCalls)
            assertTrue(rig.fakeExoState.tornDown && !rig.fakeExoState.playing)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    private fun runSameSongSeekWhilePrewarmHeld(
        startPos: Long,
        targetMs: Long,
        minHeardMs: Double,
        maxHeardMs: Double,
    ) {
        val rig = Rig()
        rig.mixFromFrames = 1_632_000L // keep 10.8 s script origin far from the 15 s seek target
        try {
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.trackHeardPcm = true
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = startPos)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(15)
            val staleEngine = rig.lastSwitchEngine
            assertNotNull("switch engine should have started warming before decode gate released", staleEngine)
            assertNull("warm engine must not own playback while held", rig.activeEngine)
            assertEquals(0, rig.fakeExoState.pauseCalls)

            // Seek within the SAME song (mediaId and queue unchanged) without service cancel: the
            // seek epoch + Exo event signal alone must invalidate the held warm-up.
            rig.fakeExoState.userSeekTo(targetMs)
            rig.heardPcm.clear()
            rig.pumpTicks(10)
            assertTrue("held prewarm engine must be dropped (or never reused unaligned)", staleEngine == null || isReleased(staleEngine))
            assertNull(rig.activeEngine)
            assertEquals(0, rig.fakeExoState.pauseCalls)
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)
            assertTrue(rig.fakeExoState.handlesFocus && rig.fakeExoState.noisy)

            gate.countDown()
            rig.decodeGate = null
            rig.heardPcm.clear()
            c.wake() // PlaybackService.onPositionDiscontinuity wakes coordinator after seek
            rig.pumpUntil("engine takeover aligned to post-seek position", maxTicks = 1_200) { rig.activeEngine != null }
            rig.pumpUntil("post-seek PCM heard after commit", maxTicks = 600) { rig.heardFramesAfterCommit() >= 24_000L }

            assertPostSeekPcmContinuous(rig, minHeardMs = minHeardMs, maxHeardMs = maxHeardMs, maxJumpMs = 25.0)
            assertEquals(0, rig.fakeExoState.prevNextCalls)
            assertTrue("Exo must be handed off cleanly once", rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    /**
     * Verifies from speaker PCM (never status text or position getters) that:
     * (a) the first post-commit heard frame is within [maxJumpMs] of Exo's position at commit,
     * (b) every subsequent 50 ms window of post-commit heard PCM cross-correlates (normalized peak
     *     >= 0.65) to the continuous source position right after the previous window (never jumping
     *     back), and (c) every window's source position stays inside the post-seek band.
     */
    private fun assertPostSeekPcmContinuous(rig: Rig, minHeardMs: Double, maxHeardMs: Double, maxJumpMs: Double) {
        val heard = rig.heardPcm.toFloatArray()
        val first = rig.heardFrameIndexAtCommit
        val exoPos = rig.exoPosAtCommitMs!!
        val firstFrame = correlateSourceFrame(heard, first, (exoPos * 48.0).toLong(), 4_800)
        val firstMs = firstFrame / 48.0
        println("SEEK_PCM_CHECK firstHeardMs=%.2f exoAtCommitMs=%.2f norm=%.3f".format(firstMs, exoPos, lastCorrelationNorm))
        assertTrue("post-seek PCM match norm=${lastCorrelationNorm} too low (not real continuous source)", lastCorrelationNorm >= 0.65)
        assertTrue("takeover must align to post-seek Exo position: jump=${firstMs - exoPos} ms", abs(firstMs - exoPos) <= maxJumpMs)
        assertTrue("first heard source position $firstMs outside post-seek band [$minHeardMs,$maxHeardMs]",
            firstMs in minHeardMs..maxHeardMs)

        var cursorFrame = firstFrame
        var offset = first
        val hopFrames = 2_400 // 50 ms chunks
        var windows = 0
        while (offset + 2_048 < heard.size) {
            val expected = firstFrame + (offset - first)
            val best = correlateSourceFrame(heard, offset, expected, 2_400)
            val bestMs = best / 48.0
            assertTrue("post-seek PCM window norm=${lastCorrelationNorm} low at ms=$bestMs expectedMs=${expected / 48.0}\n${rig.dump()}",
                lastCorrelationNorm >= 0.65)
            assertTrue("heard source position $bestMs outside post-seek band [$minHeardMs,$maxHeardMs]",
                bestMs in minHeardMs..maxHeardMs)
            assertTrue("heard position jumped: expected near $expected (${expected / 48.0} ms), got $best",
                abs(best - expected) <= 2_400L)
            cursorFrame = best
            offset += hopFrames
            windows++
        }
        assertTrue("too few PCM windows checked: $windows", windows >= 5)
        assertTrue("position never jumps back: first=${first / 48.0} last=${cursorFrame / 48.0}",
            cursorFrame / 48.0 >= firstMs - 1.0)
    }

    // ---- Q5: cost & restart bound ----

    @Test fun faultyMidSongSwitchRestartsAtMostThreeTimesPerItem() {
        val looper = shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val exo = FakeExoState().also { it.setQueue(listOf(item("ea"), item("eb")), 0, 2_000L) }
        var midCalls = 0
        val reasons = CopyOnWriteArrayList<String>()
        val flow = MutableSharedFlow<String>(extraBufferCapacity = 16)
        val c = EngineEntryCoordinator(
            scope = scope, exoProvider = { exo.proxy() }, canConsiderEntry = { true },
            verdictFor = { _, allowAudible ->
                if (allowAudible) EngineEntryVerdict.ALLOWED else EngineEntryVerdict("exo_audible(2000)", false)
            },
            preflight = { _, _ -> null }, streamAllowed = { true }, canMidSongRendition = { true },
            directEnter = { null },
            midSongEnter = { _, _ -> midCalls++; "position_not_aligned" },
            note = { _, _, _, r -> reasons += r }, onStatus = {}, qualityChanges = flow,
        )
        try {
            c.start("ea", 0)
            // In-job backoff retries (5 s, then 15 s) reach the cap by themselves...
            repeat(40) {
                if (midCalls >= 3) return@repeat
                looper.idleFor(Duration.ofSeconds(1)); Thread.sleep(2)
            }
            assertEquals(3, midCalls)
            // ...and external wakes (quality events, playback ticks) must not exceed it.
            repeat(20) {
                flow.tryEmit("ea")
                repeat(5) { looper.idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
            }
            looper.idleFor(Duration.ofSeconds(20)); Thread.sleep(5)
            assertEquals(3, midCalls)
            assertTrue(reasons.any { it.contains("mid_song_unavailable") })
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    @Test fun faultedTakeoverRetriesByItselfWithBackoffAndStatusClears() {
        val looper = shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val exo = FakeExoState().also { it.setQueue(listOf(item("ea"), item("eb")), 0, 2_000L) }
        var midCalls = 0
        var lastStatus: String? = null
        val c = EngineEntryCoordinator(
            scope = scope, exoProvider = { exo.proxy() }, canConsiderEntry = { true },
            verdictFor = { _, allowAudible ->
                if (allowAudible) EngineEntryVerdict.ALLOWED else EngineEntryVerdict("exo_audible(2000)", false)
            },
            preflight = { _, _ -> null }, streamAllowed = { true }, canMidSongRendition = { true },
            directEnter = { null },
            midSongEnter = { _, _ -> midCalls++; "position_not_aligned" },
            note = { _, _, _, _ -> }, onStatus = { lastStatus = it },
            qualityChanges = MutableSharedFlow(),
        )
        try {
            c.start("ea", 0)
            // No external events at all: virtual time alone must drive the retries
            // (5 s backoff, then 15 s) up to the unchanged cap of 3.
            repeat(30) { looper.idleFor(Duration.ofSeconds(1)); Thread.sleep(2) }
            assertEquals("faulted takeover must retry by itself inside the same job", 3, midCalls)
            assertNull("status must clear when nothing is running or planned", lastStatus)
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    @Test fun prewarmKeepsWaitingWhileTapeStillGrowing() {
        val rig = Rig()
        try {
            rig.prewarmTimeoutMsForTest = 250
            val gate = newDecodeGate()
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(15)
            assertNotNull("switch should be warming", rig.lastSwitchEngine)
            Thread.sleep(120) // still inside the stall window, no frames written yet
            gate.countDown()
            rig.decodeGate = null
            // The decode now grows past the original 250 ms deadline: waiting must continue
            // while frames arrive instead of timing out at a fixed wall-clock deadline.
            rig.pumpUntil("takeover despite slow growing decode", maxTicks = 1_500) { rig.activeEngine != null }
            assertTrue(rig.fakeExoState.tornDown)
            assertSingleAudibleOwner(rig)
        } finally {
            rig.close()
        }
    }

    @Test fun prewarmStallStillTimesOut() {
        val rig = Rig()
        val gate = newDecodeGate()
        try {
            rig.prewarmTimeoutMsForTest = 300
            rig.decodeGate = gate
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpTicks(10)
            // Gate never releases: no frames written, so the stall deadline must still fire.
            repeat(600) { rig.pumpTicks(1); Thread.sleep(1) }
            rig.pumpTicks(20)
            assertTrue("stalled prewarm must time out: ${rig.notes}", rig.notes.any { it.contains("prewarm_timeout") })
            assertNull(rig.activeEngine)
            assertEquals(0, rig.fakeExoState.stopCalls)
        } finally {
            gate.countDown()
            rig.close()
        }
    }

    @Test fun prewarmCostMeasuredAndAbortReleasesResources() {
        val rig = Rig()
        try {
            System.gc() // What earlier tests left behind must not be freed during the measurement.
            val pssBeforeKb = pssKb()
            val threadsBefore = threadCount()
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            rig.onMakeSwitchEngine = { }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("engine to take over (for cost run) or observe prewarm", maxTicks = 900) {
                rig.activeEngine != null
            }
            val pssPeakKb = rig.maxPrewarmPssKb
            val threadsPeak = rig.maxPrewarmThreads
            val pssAfterCommitKb = pssKb()
            println("PREWARM_COST pssBeforeMb=${pssBeforeKb / 1024} pssAtCommitMb=${pssAfterCommitKb / 1024} " +
                "maxPrewarmPssDeltaMb=${if (pssBeforeKb > 0 && pssPeakKb > 0) (pssPeakKb - pssBeforeKb) / 1024 else -1} " +
                "threadsBefore=$threadsBefore threadsDuring=$threadsPeak")
            if (pssBeforeKb > 0) {
                assertTrue("prewarm PSS was never sampled while prewarm engine settled", pssPeakKb > 0)
                val deltaMb = (pssPeakKb - pssBeforeKb) / 1024
                assertTrue("added prewarm PSS ${deltaMb} MB must stay well within 300-500 MB budget", deltaMb <= 350)
            }
        } finally {
            rig.close()
        }

        // Second part: aborted warm-up releases engine without growing queue of live engines.
        val rig2 = Rig()
        try {
            rig2.fakeExoState.setQueue(listOf(rig2.item("ea"), rig2.item("eb")), startIndex = 0, startPos = 600L)
            rig2.onMakeSwitchEngine = { rig2.routeOk = false }
            val c2 = rig2.coordinator()
            c2.start("ea", 0)
            rig2.pumpTicks(40)
            assertNull(rig2.activeEngine)
            assertAllPrewarmEnginesReleased(rig2)
        } finally {
            rig2.close()
        }
    }

    // ---- Helpers ----



    private fun assertInterruptedCleanly(
        phase: String,
        abortExpected: Boolean,
        trigger: (Rig, EngineEntryCoordinator, EnginePlayer?) -> Unit,
    ) {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            val c = rig.coordinator()
            if (phase == "warmup") {
                var fired = false
                rig.onMakeSwitchEngine = {
                    if (!fired) {
                        fired = true
                        assertFalse("switch must not have committed before warm-up trigger", rig.fakeExoState.tornDown)
                        trigger(rig, c, rig.lastSwitchEngine)
                    }
                }
                c.start("ea", 0)
                rig.pumpTicks(25)
            } else {
                var fired = false
                rig.rampHook = {
                    if (!fired) {
                        fired = true
                        assertFalse("ramp hook must fire before commit", rig.fakeExoState.tornDown)
                        trigger(rig, c, rig.lastSwitchEngine)
                    }
                }
                c.start("ea", 0)
                rig.pumpFineUntil(20_000) { fired || rig.fakeExoState.tornDown }
                assertTrue("ramp phase was never reached for lifecycle trigger", fired)
                rig.pumpTicks(25)
            }
            // Let any follow-up pass settle, then verify global invariants.
            var settleTicks = 0
            while (rig.midSongInFlight > 0 && settleTicks < 400) {
                rig.pumpTicks(1)
                settleTicks++
            }
            if (rig.midSongInFlight > 0) {
                c.cancelForTransition()
                rig.pumpTicks(5)
            }
            if (abortExpected) {
                rig.pumpTicks(5)
                assertNull("engine must not own playback after $phase abort", rig.activeEngine)
                assertFalse("Exo must not be torn down by aborted switch", rig.fakeExoState.tornDown)
                assertEquals(1f, rig.fakeExoState.volume, 0.001f)
                assertTrue("Exo handleAudioFocus must be restored", rig.fakeExoState.handlesFocus)
                assertTrue("Exo becoming-noisy handling must be restored", rig.fakeExoState.noisy)
                assertAllPrewarmEnginesReleased(rig)
                assertSingleAudibleOwner(rig)
            } else {
                assertEquals(1f, rig.fakeExoState.volume, 0.001f)
                assertTrue("Exo handleAudioFocus must be restored", rig.fakeExoState.handlesFocus)
                assertTrue("Exo becoming-noisy handling must be restored", rig.fakeExoState.noisy)
                assertSingleAudibleOwner(rig)
                assertAllPrewarmEnginesReleased(rig)
                if (rig.activeEngine != null) {
                    assertTrue("engine commit implies Exo paused", !rig.fakeExoState.playing)
                    assertTrue(abs(rig.commitPosDiffMs) <= 35L)
                } else {
                    assertFalse(rig.fakeExoState.tornDown)
                    // A missed-loss cleanup pause resumes only on a real gain (service listener).
                    if (rig.fakeExoState.focusLossPaused) {
                        rig.fakeExoState.focusGain()
                        rig.pumpTicks(3)
                    }
                    assertTrue("Exo must still be playing when switch aborted", rig.fakeExoState.playing)
                }
            }
        } finally {
            rig.close()
        }
    }

    private fun assertSingleAudibleOwner(rig: Rig) {
        if (rig.activeEngine != null) {
            assertFalse("Exo must not sound once engine owns session", rig.fakeExoState.playing)
        }
        // Count live (non-released) engines: at most one, and it must be activeEngine.
        val live = rig.builtEngines.filterNot { isReleased(it) }
        assertTrue("leaked un-released prewarm engines: live=${live.size} active=${rig.activeEngine != null}",
            live.size <= 1 && (live.isEmpty() || live.single() === rig.activeEngine))
    }

    private fun assertAllPrewarmEnginesReleased(rig: Rig) {
        for (e in rig.builtEngines) {
            if (e !== rig.activeEngine) {
                assertTrue("prewarm engine must be released after switch ends without it", isReleased(e))
            }
        }
    }

    private fun isReleased(p: EnginePlayer): Boolean {
        val f = EnginePlayer::class.java.getDeclaredField("closed").apply { isAccessible = true }
        return f.getBoolean(p)
    }

    private fun pssKb(): Long = runCatching {
        File("/proc/self/smaps_rollup").readLines()
            .firstOrNull { it.startsWith("Pss:") }
            ?.substringAfter("Pss:")?.trim()?.substringBefore(" ")?.toLong() ?: -1L
    }.getOrDefault(-1L)

    private fun threadCount(): Int = File("/proc/self/task").list()?.size ?: -1

    private var lastCorrelationNorm = 0.0

    /** Normalized cross-correlation of heard mono segment against source tape around expected frame. */
    private fun correlateSourceFrame(heard: FloatArray, startIndex: Int, expectedFrame: Long, searchFrames: Int): Long {
        val window = 2_048
        val src = sourceLeft.getValue("ea")
        require(startIndex + window <= heard.size) { "not enough heard samples: ${heard.size - startIndex}" }
        var meanH = 0.0
        for (i in 0 until window) meanH += heard[startIndex + i]
        meanH /= window
        var varH = 0.0
        for (i in 0 until window) { val d = heard[startIndex + i] - meanH; varH += d * d }

        val minLag = (expectedFrame - searchFrames).coerceAtLeast(0L)
        val maxLag = (expectedFrame + searchFrames).coerceAtMost(src.size - window - 1L)
        var bestLag = minLag
        var bestScore = Double.NEGATIVE_INFINITY
        var lag = minLag
        while (lag <= maxLag) {
            var sum = 0.0
            for (i in 0 until window step 2) {
                sum += (heard[startIndex + i] - meanH) * src[(lag + i).toInt()]
            }
            if (sum > bestScore) { bestScore = sum; bestLag = lag }
            lag++
        }
        var fineBest = bestLag
        var fineScore = Double.NEGATIVE_INFINITY
        for (l in (bestLag - 3).coerceAtLeast(minLag)..(bestLag + 3).coerceAtMost(maxLag)) {
            val mS = meanS(src, l, window)
            var sum = 0.0
            for (i in 0 until window) sum += (heard[startIndex + i] - meanH) * (src[(l + i).toInt()] - mS)
            if (sum > fineScore) { fineScore = sum; fineBest = l }
        }
        var meanS = 0.0
        for (i in 0 until window) meanS += src[(fineBest + i).toInt()]
        meanS /= window
        var varS = 0.0
        var cov = 0.0
        for (i in 0 until window) {
            val hs = heard[startIndex + i] - meanH
            val ss = src[(fineBest + i).toInt()] - meanS
            cov += hs * ss
            varS += ss * ss
        }
        lastCorrelationNorm = if (varH > 0 && varS > 0) cov / sqrt(varH * varS) else 0.0
        return fineBest
    }

    private fun meanS(src: FloatArray, l: Long, window: Int): Double {
        var s = 0.0
        for (i in 0 until window) s += src[(l + i).toInt()]
        return s / window
    }

    private class PairResult(
        val entryPosMs: Long,
        val userSeekCalls: Int,
        val prevNextCalls: Int,
        val frozenExitMs: Long,
        val overlapMs: Long,
        val recipeId: String,
        val planGeneration: Long,
    )

    private fun runPairUntilHandover(manual: Boolean): PairResult {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 300L)
            if (manual) {
                rig.fakeExoState.userSeekTo(900L)
                val c = rig.coordinator()
                c.cancelForTransition()
                c.start("ea", 0)
            } else {
                var settled = false
                rig.preflightHook = { if (settled) null else "probing" }
                val c = rig.coordinator()
                c.start("ea", 0)
                rig.pumpUntil("natural preflight probe to pass grace") { rig.fakeExoState.posMs >= 900L }
                settled = true
                rig.qualityFlow.tryEmit("ea")
            }
            rig.pumpUntil("engine to take over A ($manual)", maxTicks = 900) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            val entryPos = engine.currentPosition
            rig.pumpUntil("planned mix to arm ($manual)", maxTicks = 900) {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix ?: error("no planned mix armed\n${rig.dump()}")
            rig.pumpUntil("handover mix ($manual)", maxTicks = 1_600) { rig.completions.any { it.second == "DONE" } }
            assertDoneMixUsed(rig, requireNotNull(armed))
            return PairResult(entryPos, rig.fakeExoState.userSeekCalls, rig.fakeExoState.prevNextCalls,
                armed.frozenExitMs, armed.overlapDurationMs, armed.recipeId, armed.generation)
        } finally {
            rig.close()
        }
    }

    private fun assertDoneMixUsed(rig: Rig, armed: TransitionPlanV1) {
        assertTrue("unexpected fallback callbacks: ${rig.fallbacks} boundary=${rig.boundaryFallbacks}",
            rig.fallbacks.isEmpty() && rig.boundaryFallbacks.isEmpty())
        val done = rig.completions.filter { it.second == "DONE" }
        assertEquals("expected exactly one DONE mix completion: ${rig.completions.map { it.second }}\n${rig.dump()}",
            1, done.size)
        val (plan, _, receipt) = done.single()
        assertNotNull(receipt)
        assertFalse("safety net must not have replaced the plan", receipt!!.safetyNet)
        assertEquals(armed.planId, plan.planId)
        assertEquals(armed.generation, plan.generation)
        assertEquals(armed.planId, receipt.planId)
        assertEquals(armed.generation, receipt.generation)
        assertEquals("ea", plan.outTrackId)
        assertEquals("eb", plan.inTrackId)
        assertEquals(10_800L, plan.frozenExitMs)
        assertEquals(2_000L, plan.overlapDurationMs)
        val snapshot = rig.activeEngine!!.recentSnapshot()
        assertTrue("native HANDOVER event for generation ${plan.generation} not found:\n${snapshot.joinToString("\n")}",
            snapshot.any { it.startsWith("HANDOVER ") && it.contains("generation=${plan.generation}") })
    }

    private fun fakeItemHasB(rig: Rig): Boolean =
        (0 until rig.fakeExoState.items.size).any { rig.fakeExoState.items[it].mediaId == "eb" }

    private fun item(id: String): MediaItem = MediaItem.Builder().setMediaId(id)
        .setUri(Uri.parse("bitchord://watch?v=$id")).build()

    private inner class Rig {
        val analyzerUpdates = MutableSharedFlow<String>(extraBufferCapacity = 64)
        val qualityFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)
        val readyIds = mutableSetOf("ea", "eb", "ec")
        val analyzingIds = mutableSetOf<String>()
        val pinnedExoIds = mutableSetOf<String>()
        val needsSourceIds = mutableSetOf<String>()
        var legacyPhase: String? = null
        var versionSwap = false
        var automixOn = true
        var routeOk = true
        var midSongInFlight = 0
            private set
        var currentStatus: String? = null
            private set
        var decodeGate: java.util.concurrent.CountDownLatch? = null
        var preflightHook: suspend (MediaItem) -> String? = { null }
        var onMakeSwitchEngine: ((EnginePlayer) -> Unit)? = null
        var rampHook: (() -> Unit)? = null
        var lastSwitchEngine: EnginePlayer? = null
        var trackHeardPcm = false
        val heardPcm = ArrayList<Float>()
        var heardFrameIndexAtCommit = -1
        var upgradeJob: Job? = null
        var upgradeActiveAtFirstSwitchEngine = true
        private var sawSwitchEngineBuilt = false
        var exoPosAtCommitMs: Double? = null
        var savedExoVolumeAtCommit: Float? = null
        var maxPrewarmPssKb = -1L
        var maxPrewarmThreads = -1
        var mixFromFrames = 518_400L
        var commitRefused = false
        var sleepAfterTrack = false
        var directCalls = 0
        val buildReleaseSnapshots = CopyOnWriteArrayList<List<Boolean>>()
        var canMidSongRenditionFlag = true
        var missedLossPauseNotified = false
        var focusHandedOff: EngineFocus? = null
        var prewarmTimeoutMsForTest = 10_000L
        private var lastAudioNs = System.nanoTime()
        private var lastLooperMs = 0L

        fun heardFramesAfterCommit(): Long =
            if (heardFrameIndexAtCommit < 0) 0L else (heardPcm.size - heardFrameIndexAtCommit).toLong()

        var activeEngine: EnginePlayer? = null
        val builtEngines = CopyOnWriteArrayList<EnginePlayer>()
        var exoPauseCallsBeforeCommit = -1
        var commitPosDiffMs = Long.MAX_VALUE
        var pushedSinceFlushAtCommit = 0L
        var stageBlockedAtCommit = false
        var upcomingAtCommit = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val notes = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<String>()
        val fallbacks = CopyOnWriteArrayList<String>()
        val boundaryFallbacks = CopyOnWriteArrayList<String>()
        val completions = CopyOnWriteArrayList<Triple<TransitionPlanV1, String, EngineMixReceipt?>>()
        private val generations = AtomicLong(100_000)
        val fakeExoState = FakeExoState()
        private val analyzer = mockk<TrackAnalyzer>(relaxed = true)
        private val preparer = mockk<PairPreparer>(relaxed = true)
        private val controller = mockk<CrossfadeController>(relaxed = true)

        fun item(id: String) = this@EngineEntryCoordinatorTest.item(id)

        init {
            Speaker.reset()
            FakeAudioManager.reset()
            fakeExoState.onVolumeChanged = { v ->
                if (v < 0.999f && v > 0f && !fakeExoState.tornDown) {
                    val h = rampHook
                    rampHook = null
                    h?.invoke()
                }
            }
            Speaker.heard = { l, _ ->
                if (trackHeardPcm) heardPcm.add(l)
            }
            every { analyzer.analysisUpdates } returns analyzerUpdates
            every { analyzer.analysisFor(any()) } answers {
                val id = firstArg<String>()
                if (id in readyIds) {
                    TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = id, quality = TrackAnalysis.QUALITY_FULL)
                } else {
                    TrackAnalysis(trackId = id)
                }
            }
            every { analyzer.isAnalysing(any()) } answers { firstArg<String>() in analyzingIds }
            every { analyzer.shouldDeferAnalysisForLiveTape(any(), any(), any()) } returns false
            every { analyzer.tapeGateMediaId(any(), any(), any()) } returns null
            every { analyzer.hasCanonicalTapeSource(any()) } returns false
            every { analyzer.analysisMatchesSource(any(), any(), any(), any()) } returns true
            every { analyzer.stemsEnabled() } returns false
            mockkConstructor(TapeStore::class)
            every { anyConstructed<TapeStore>().get(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                decodeGate?.await()
                songs.getValue(firstArg<String>())
            }
            mockkObject(EngineSeekAssets.Companion, EngineStemTarget.Companion)
            every { EngineSeekAssets.capture(any(), any(), any(), any()) } returns null
            every { EngineStemTarget.from(any(), any()) } returns null
            every { controller.enginePreparer() } returns preparer
            every { controller.engineRequest(any()) } answers {
                val p = firstArg<Player>()
                val a = p.currentMediaItem?.mediaId
                val b = p.nextMediaItemIndex.takeIf { it >= 0 }?.let { p.getMediaItemAt(it).mediaId }
                if (a == null || b == null || a == b) null else PrepRequest(
                    PrepTrack(a, 60.0), PrepTrack(b, 60.0),
                    com.music.bitchord.playback.smart.choreo.DjLevel.entries.last(), 0.0,
                )
            }
            coEvery { preparer.engineSession(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val request = firstArg<PrepRequest>()
                val a = secondArg<Tape>()
                val b = thirdArg<Tape>()
                if (a.id == b.id || a.id !in readyIds || b.id !in readyIds) return@answers null
                return@answers session(request, a, b, arg(6), arg(8))
            }
            every { preparer.completeEngineMix(any(), any(), any()) } answers {
                completions += Triple(firstArg<TransitionPlanV1>(), secondArg<String>(), arg(2))
                Unit
            }
        }

        private fun session(
            request: PrepRequest,
            a: Tape,
            b: Tape,
            selected: (TransitionPlanV1) -> Unit,
            ready: (PreparedPair) -> Unit,
        ): LoopMixSession? {
            val gen = request.machineGeneration ?: return null
            val length = 96_000
            val from = mixFromFrames
            val handle = HostScripts.fade(a.path, b.path, from, length)
            if (handle == 0L) return null
            val exit = from / 48
            val plan = TransitionPlanV1(
                planId = "plan-$gen", generation = gen, outTrackId = a.id, inTrackId = b.id,
                djLevel = CoreDjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
                frozenExitMs = exit, frozenEntryMs = 0, swapDownbeatMs = exit,
                overlapDurationMs = length / 48L, barDurationMs = 2_000,
                recipeId = "F4", recipeName = "Mashup",
            )
            val pair = mockk<PreparedPair>(relaxed = true)
            every { pair.transitionPlanV1 } returns plan
            every { pair.preparedSessionNoStem } returns false
            val renderer = mockk<LoopMixRenderer>(relaxed = true)
            every { renderer.takeForEngine() } returns handle
            val session = mockk<LoopMixSession>(relaxed = true)
            every { session.renderer } returns renderer
            every { session.handoverMixSec } returns length / 48_000.0
            every { session.handoverTrack } returns length / 48_000.0
            selected(plan)
            ready(pair)
            return session
        }

        fun buildEngine(
            fb: (Int, Long, String?, Boolean) -> Unit,
            bfb: (Int, Long, String?, Boolean, Boolean) -> Unit,
        ): Pair<EnginePlayer, DspChain> {
            val dsp = DspChain()
            val e = EnginePlayer(
                app, analyzer, controller, dsp, null,
                loudness = { 1f }, enabled = { true },
                needsExoSource = { it.mediaId in pinnedExoIds },
                fallback = { i, ms, id, failed ->
                    fallbacks += "engine:$i/$ms/$id/$failed"
                    fb(i, ms, id, failed)
                },
                nextGeneration = { generations.incrementAndGet() },
                stopAfterTrack = { false },
                onBoundaryFallback = { i, ms, id, failed, ended ->
                    boundaryFallbacks += "engineB:$i/$ms/$id/$failed/$ended"
                    bfb(i, ms, id, failed, ended)
                },
            )
            createdEngines += e
            builtEngines += e
            return e to dsp
        }

        fun coordinator(): EngineEntryCoordinator {
            val exo = fakeExoState.proxy()
            return EngineEntryCoordinator(
                scope = scope,
                exoProvider = { exo },
                canConsiderEntry = { activeEngine == null && automixOn && routeOk },
                canDirectEnter = {
                    directEntryAllowed(it.currentPosition, it.isPlaying, it.playWhenReady, fakeExoState.heardPastGraceNow())
                },
                verdictFor = { target, allowAudible ->
                    val cur = fakeExoState.items.getOrNull(fakeExoState.index)
                    engineEntryVerdict(EngineEntryState(
                        flagOn = true, killSwitch = false, automixOn = automixOn, speedUnity = true, skipSilenceOff = true,
                        breakerOpen = false, bitPerfectOff = true, engineActive = activeEngine != null,
                        targetMediaId = target, currentMediaId = cur?.mediaId, controllerReady = true,
                        legacyPhase = legacyPhase, versionSwapActive = versionSwap, speakersActive = false,
                        itemAudibleMs = if (!allowAudible && !directEntryAllowed(
                                fakeExoState.posMs, fakeExoState.playing, fakeExoState.playWhenReady,
                                fakeExoState.heardPastGraceNow(),
                            )) fakeExoState.posMs else null,
                        needsExoSource = cur?.mediaId in needsSourceIds,
                    ))
                },
                preflight = { item, _ -> preflightHook(item) },
                streamAllowed = { true },
                canMidSongRendition = { canMidSongRenditionFlag },
                directEnter = { p ->
                    directCalls++
                    val queue = (0 until p.mediaItemCount).map(p::getMediaItemAt)
                    val idx = p.currentMediaItemIndex
                    val pos = p.currentPosition
                    val (next, _) = buildEngine({ _, _, _, _ -> }, { _, _, _, _, _ -> })
                    next.volume = p.volume
                    p.pause()
                    p.stop()
                    p.clearMediaItems()
                    next.setMediaItems(queue, idx, pos)
                    next.prepare()
                    next.playWhenReady = true
                    activeEngine = next
                    null
                },
                midSongEnter = { p, target ->
                    val switch = EngineMidSongSwitch(
                        checkStillValid = { e, cur ->
                            activeEngine == null && automixOn && routeOk && !(upgradeJob?.isActive == true) &&
                                !fakeExoState.tornDown && e.isPlaying &&
                                e.currentMediaItem?.mediaId == cur.mediaId &&
                                legacyPhase == null && !versionSwap &&
                                engineEntryVerdict(EngineEntryState(
                                    flagOn = true, killSwitch = false, automixOn = automixOn, speedUnity = true,
                                    skipSilenceOff = true, breakerOpen = false, bitPerfectOff = true, engineActive = false,
                                    targetMediaId = cur.mediaId, currentMediaId = e.currentMediaItem?.mediaId,
                                    controllerReady = true, legacyPhase = legacyPhase, versionSwapActive = versionSwap,
                                    speakersActive = false, needsExoSource = cur.mediaId in needsSourceIds,
                                )).reason == null
                        },
                        makeEngine = { fb, bfb ->
                            if (!sawSwitchEngineBuilt) {
                                sawSwitchEngineBuilt = true
                                upgradeActiveAtFirstSwitchEngine = upgradeJob?.isActive == true
                            }
                            buildEngine(fb, bfb).also { (engine, _) ->
                                lastSwitchEngine = engine
                                buildReleaseSnapshots += builtEngines.dropLast(1).map { isReleased(it) }
                                onMakeSwitchEngine?.invoke(engine)
                            }
                        },
                        rememberLengths = { _, _ -> },
                        onFallback = { i, ms, id, f -> fallbacks += "switch:$i/$ms/$id/$f" },
                        onBoundaryFallback = { i, ms, id, f, end -> boundaryFallbacks += "switchB:$i/$ms/$id/$f/$end" },
                        commit = { next, _, exoPlayer, savedVolume ->
                            if (commitRefused) {
                                savedExoVolumeAtCommit = savedVolume
                                false
                            } else {
                                exoPauseCallsBeforeCommit = fakeExoState.pauseCalls
                                commitPosDiffMs = next.rawPositionMs - exoPlayer.currentPosition
                                exoPosAtCommitMs = exoPlayer.currentPosition.toDouble()
                                savedExoVolumeAtCommit = savedVolume
                                heardFrameIndexAtCommit = heardPcm.size
                                pushedSinceFlushAtCommit = Speaker.pushedSinceFlush()
                                stageBlockedAtCommit = next.stageBlockedBySleepTimer
                                upcomingAtCommit = next.upcomingMix != null
                                fakeExoState.tornDown = true
                                next.volume = savedVolume
                                activeEngine = next
                                exoPlayer.pause()
                                exoPlayer.stop()
                                exoPlayer.clearMediaItems()
                                exoPlayer.volume = savedVolume
                                true
                            }
                        },
                        setExoFocusHandling = { handle ->
                            // Production-equivalent: focus only; becoming-noisy stays handled.
                            p.setAudioAttributes(
                                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), handle,
                            )
                        },
                        prewarmTimeoutMs = prewarmTimeoutMsForTest,
                        // The virtual clock runs up to ten times faster than the fake speaker plays and than the
                        // real writer thread fills it. A stepped head needs 430 of these ms for its first step
                        // alone, so 800 failed on a fast machine. The app itself waits 1,500 real ms.
                        primeTimeoutMs = 5_000L,
                        alignAttempts = 12,
                        minRemainingMs = 20_000L,
                        exoHeardMs = { _, atNanos -> fakeExoState.heardMsAt(atNanos) },
                        seekEpoch = { fakeExoState.seekEpoch },
                        stopAfterTrackPending = { sleepAfterTrack },
                        onMissedFocusLossPause = { missedLossPauseNotified = true },
                        onFocusHandedOff = { handed -> focusHandedOff = handed },
                    )
                    midSongInFlight++
                    try {
                        switch.switch(p, target).also { println("ALIGN ${it ?: "took over"} ${switch.alignment}") }
                    } finally {
                        midSongInFlight--
                    }
                },
                note = { mediaId, index, attempts, outcome -> notes += "$mediaId@$index#$attempts $outcome" },
                onStatus = { text -> currentStatus = text; if (text != null) statuses += text },
                qualityChanges = qualityFlow,
                downloadChanges = qualityFlow,
                awaitUpgradeLookup = { upgradeJob?.takeIf { it.isActive }?.join() },
                minMidSongRemainingMs = { 20_000L },
            ).also { c -> fakeExoState.onBufferingCleared = { c.wake() } }
        }

        fun pumpTicks(n: Int) = repeat(n) { pumpOnce() }

        fun pumpUntil(what: String, maxTicks: Int = 1_500, cond: () -> Boolean) {
            val startReal = System.nanoTime()
            var ticks = 0
            while (!cond()) {
                if (ticks >= maxTicks || System.nanoTime() - startReal > 90_000_000_000L) {
                    fail("timed out waiting for $what after $ticks ticks\n${dump()}")
                }
                pumpOnce()
                ticks++
            }
        }

        fun pumpFineUntil(maxVirtualMs: Int, cond: () -> Boolean) {
            val looper = shadowOf(Looper.getMainLooper())
            var elapsed = 0L
            while (!cond() && elapsed < maxVirtualMs) {
                elapsed += 2
                looper.idleFor(Duration.ofMillis(2))
                Thread.sleep(0, 150_000)
                looper.idle()
                subStepAudio(96, 2)
            }
            looper.idle()
        }

        private fun subStepAudio(frames: Int, dtMs: Int) {
            fakeExoState.tickBuffering()
            val looper = shadowOf(Looper.getMainLooper())
            // Consume like a real AudioTrack: frames track elapsed wall time, never faster than the tick.
            val nowNs = System.nanoTime()
            val wallFrames = ((nowNs - lastAudioNs) * 48L / 1_000_000_000L).toInt()
            lastAudioNs = nowNs
            val stepFrames = if (midSongInFlight > 0) wallFrames.coerceIn(48, frames) else frames
            val eng = activeEngine ?: lastSwitchEngine?.takeIf { it.isPlaying && !isReleased(it) }
            if (eng != null) {
                eng.paceWhileLoadingNext(dtMs.toLong(), false)
                if (Speaker.isPlaying()) {
                    val until = System.nanoTime() + 500_000_000L
                    while (Speaker.queued() < stepFrames && eng.isPlaying && System.nanoTime() < until) {
                        Thread.sleep(0, 200_000)
                        looper.idle()
                    }
                    val n = Speaker.advance(stepFrames)
                    if (fakeExoState.playing) fakeExoState.advanceFrames(n.toLong())
                } else {
                    if (fakeExoState.playing) fakeExoState.advanceFrames(stepFrames.toLong())
                }
            } else {
                Speaker.advance(stepFrames)
                if (fakeExoState.playing) fakeExoState.advanceFrames(stepFrames.toLong())
            }
            lastSwitchEngine?.let { se ->
                if (activeEngine == null && se.prewarmSettled) {
                    val pss = pssKb()
                    if (pss > maxPrewarmPssKb) maxPrewarmPssKb = pss
                    val tc = threadCount()
                    if (tc > maxPrewarmThreads) maxPrewarmThreads = tc
                }
            }
        }

        private fun pumpOnce() {
            val looper = shadowOf(Looper.getMainLooper())
            looper.idleFor(Duration.ofMillis(10))
            Thread.sleep(0, 200_000)
            looper.idle()
            subStepAudio(480, 10)
            looper.idleFor(Duration.ofMillis(10))
            Thread.sleep(0, 100_000)
            looper.idle()
            subStepAudio(480, 10)
            lastLooperMs += 20
        }

        fun dump(): String {
            val e = activeEngine ?: lastSwitchEngine
            val lines = e?.recentSnapshot()?.takeLast(25)?.joinToString("\n") { "  $it" } ?: ""
            return "pos=${e?.currentPosition} idx=${e?.currentMediaItemIndex} playing=${e?.isPlaying} " +
                "upcoming=${e?.upcomingMix?.planId} statuses=$statuses notes=${notes.takeLast(12)}\n" +
                "completions=${completions.map { it.second }}\nfallbacks=$fallbacks\nengine lines:\n$lines"
        }

        fun close() { scope.cancel() }
    }

    private class FakeExoState {
        val items = mutableListOf<MediaItem>()
        var index = 0
        private var posFrames = 0L
        // Sink-pass readings (instant, position), as production's HeardPosition keeps the last one.
        // The history matters in this rig: passes happen only when the test pumps the speaker, and
        // the engine writer accounts a pump just before this fake records it, so the position at an
        // engine presentation instant is the first pass timestamped at or after that instant.
        // Carrying across real-time gaps between pumps would invent advance that no pump produced,
        // by an amount that depends on how loaded the machine is.
        private val anchors = ArrayList<Pair<Long, Double>>()
        private fun anchor() {
            synchronized(this) {
                anchors += System.nanoTime() to posFrames * 1000.0 / 48_000.0
                if (anchors.size > 4096) anchors.subList(0, anchors.size / 2).clear()
            }
        }
        /**
         * What this ExoPlayer sounds at [atNanos]: the position of the first pass at or after that
         * instant, or of the last pass before it. No real-time carry: between pumps this fake's
         * position does not move, however much real time passes, and the engine's played head is
         * frozen over the same span, so the pair stays in the pump domain at any machine speed.
         */
        fun heardMsAt(atNanos: Long): Double = synchronized(this) {
            anchors.firstOrNull { it.first >= atNanos }?.second
                ?: anchors.lastOrNull()?.second
                ?: posMs.toDouble()
        }
        var posMs: Long
            get() = posFrames * 1000L / 48_000L
            set(value) { posFrames = value * 48L; anchor() }
        var durationMs = 60_000L
        private var playingInternal = true
        /** Media3: isPlaying is false while BUFFERING after a seek, though play intent stands. */
        var bufferingTicks = 0
        var playing: Boolean
            get() = playingInternal && bufferingTicks <= 0
            set(value) { playingInternal = value }
        var playWhenReady = true
        var volume = 1f
        var repeatMode = Player.REPEAT_MODE_OFF
        var pauseCalls = 0
        var stopCalls = 0
        var tornDown = false
        var handlesFocus = true
        var noisy = true
        var userSeekCalls = 0
        var prevNextCalls = 0
        var seekEpoch = 0L

        /** Heard mark, keyed on mediaId like production (cleared on a real item transition). */
        private var heardKey: String? = null

        fun heardKeyOfCurrent(): String? = items.getOrNull(index)?.mediaId

        fun heardPastGraceNow(): Boolean = heardKey != null && heardKey == heardKeyOfCurrent()

        fun markHeardPastGraceNow() { heardKey = heardKeyOfCurrent() }

        /** Service-equivalent wake when a seek's refill completes (READY again). */
        var onBufferingCleared: (() -> Unit)? = null

        fun tickBuffering() {
            if (bufferingTicks > 0 && --bufferingTicks == 0) {
                emit()
                onBufferingCleared?.invoke()
            }
        }

        fun advanceFrames(frames: Long) {
            posFrames += frames
            anchor()
            if (playing && posMs >= ENGINE_ENTRY_DIRECT_GRACE_MS) markHeardPastGraceNow()
        }
        val volumeLog = CopyOnWriteArrayList<Float>()
        var onVolumeChanged: ((Float) -> Unit)? = null
        private val listeners = CopyOnWriteArrayList<Player.Listener>()
        private val events = Player.Events(FlagSet.Builder().build())
        private var proxyInstance: ExoPlayer? = null

        fun isPlayingProxy() = playing

        fun setQueue(list: List<MediaItem>, startIndex: Int, startPos: Long) {
            items.clear()
            items.addAll(list)
            index = startIndex
            posMs = startPos
            playing = true
            playWhenReady = true
            bufferingTicks = 0
            heardKey = null
            focusLossPaused = false
            focusHeldByOther = false
        }

        fun addTail(item: MediaItem) {
            items.add(item)
            emit()
        }

        fun removeAt(at: Int) {
            items.removeAt(at)
            if (at < index) index--
            emit()
        }

        fun pause() {
            pauseCalls++
            // Mirrors the service's pause-transition marking: sounding past the grace counts
            // as heard in this load even if the periodic tick has not fired yet.
            if (playing && posMs >= ENGINE_ENTRY_DIRECT_GRACE_MS) markHeardPastGraceNow()
            playing = false
            playWhenReady = false
            // Switch cleanup pauses Exo after a missed loss; the service resumes it on gain.
            focusLossPaused = true
            emit()
        }

        fun focusLossPause() {
            if (handlesFocus) {
                if (playing && posMs >= ENGINE_ENTRY_DIRECT_GRACE_MS) markHeardPastGraceNow()
                playing = false
                playWhenReady = false
            }
            emit()
        }

        /** Another app (call) currently holds audio focus. */
        var focusHeldByOther = false

        /** Headphones unplugged: Media3 pauses Exo itself iff its becoming-noisy handling is on. */
        fun noisyLoss() {
            if (noisy) {
                playing = false
                playWhenReady = false
            }
            emit()
        }

        /** Set when the switch cleanup pauses us after a missed focus loss (resume on gain only). */
        var focusLossPaused = false

        /**
         * Focus regained. If the switch cleanup paused us after a missed loss, the service's
         * resume-on-gain listener restarts playback; else Media3 resumes iff intent survived.
         */
        fun focusGain() {
            focusHeldByOther = false
            if (focusLossPaused) {
                focusLossPaused = false
                playWhenReady = true
                playing = true
            } else if (playWhenReady) {
                playing = true
            }
            emit()
        }

        fun userSeekTo(targetMs: Long) {
            userSeekCalls++
            seekEpoch++
            posMs = targetMs
            // Media3 masks READY to BUFFERING inside seekTo: isPlaying false until refilled.
            bufferingTicks = 3
            emit()
        }

        fun skipToNext() {
            seekEpoch++
            if (index + 1 < items.size) {
                index++
                posMs = 0L
                bufferingTicks = 3
            }
            prevNextCalls++
            emit()
        }

        fun proxy(): ExoPlayer {
            proxyInstance?.let { return it }
            val selfRef = arrayOfNulls<ExoPlayer>(1)
            val p = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "equals" -> selfRef[0] === a.getOrNull(0)
                    "hashCode" -> System.identityHashCode(selfRef[0])
                    "toString" -> "FakeExo($posMs, playing=$playing)"
                    "getCurrentMediaItem" -> items.getOrNull(index)
                    "getCurrentMediaItemIndex" -> if (items.isEmpty()) C.INDEX_UNSET else index
                    "getNextMediaItemIndex" -> if (index + 1 < items.size) index + 1 else C.INDEX_UNSET
                    "getMediaItemCount" -> items.size
                    "getMediaItemAt" -> items[a[0] as Int]
                    "getCurrentPosition", "getPosition", "getBufferedPosition", "getContentPosition" -> this@FakeExoState.posMs
                    "getDuration" -> durationMs
                    "isPlaying" -> playing
                    "getPlayWhenReady" -> playWhenReady
                    "setPlayWhenReady" -> {
                        playWhenReady = a[0] as Boolean
                        playing = playWhenReady
                        emit()
                        null
                    }
                    "getPlaybackState" -> when { items.isEmpty() -> Player.STATE_IDLE; bufferingTicks > 0 -> Player.STATE_BUFFERING; else -> Player.STATE_READY }
                    "getVolume" -> volume
                    "setVolume" -> {
                        volume = a[0] as Float
                        volumeLog.add(volume)
                        onVolumeChanged?.invoke(volume)
                        null
                    }
                    "getRepeatMode" -> repeatMode
                    "setRepeatMode" -> { repeatMode = a[0] as Int; null }
                    "getShuffleModeEnabled" -> false
                    "pause" -> { pause(); null }
                    "stop" -> { stopCalls++; playing = false; playWhenReady = false; emit(); null }
                    "clearMediaItems" -> { items.clear(); index = 0; emit(); null }
                    "seekTo" -> {
                        val target: Long
                        if (a.size >= 2 && a[1] is Long) {
                            index = (a[0] as Int).coerceIn(0, (items.size - 1).coerceAtLeast(0))
                            target = a[1] as Long
                        } else target = a[0] as Long
                        userSeekCalls++
                        seekEpoch++
                        posMs = target
                        emit()
                        null
                    }
                    "seekToNext", "seekToNextMediaItem" -> { skipToNext(); null }
                    "seekToPrevious", "seekToPreviousMediaItem" -> {
                        prevNextCalls++
                        if (index > 0) index--
                        posMs = 0L
                        emit()
                        null
                    }
                    "addListener" -> { listeners.add(a[0] as Player.Listener); null }
                    "removeListener" -> { listeners.remove(a[0]); null }
                    "setAudioAttributes" -> {
                        // Real Media3 semantics: restoring handling with playWhenReady=true makes
                        // a fresh GAIN request, which Android grants over any holder except a
                        // call (DELAYED there, also mapped to playing by Media3). No silent wait.
                        if (a.size >= 2 && a[1] is Boolean) handlesFocus = a[1] as Boolean
                        null
                    }
                    "getAudioAttributes" -> AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
                    "setHandleAudioBecomingNoisy" -> { noisy = a[0] as Boolean; null }
                    "getAudioSessionId" -> C.AUDIO_SESSION_ID_UNSET
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        java.lang.Float.TYPE -> 0f
                        java.lang.Double.TYPE -> 0.0
                        java.lang.Short.TYPE -> 0.toShort()
                        java.lang.Byte.TYPE -> 0.toByte()
                        java.lang.Character.TYPE -> ' '
                        com.google.common.util.concurrent.ListenableFuture::class.java -> Futures.immediateFuture(null)
                        else -> null
                    }
                }
            } as ExoPlayer
            selfRef[0] = p
            proxyInstance = p
            return p
        }

        private fun emit() {
            val p = proxyInstance ?: return
            for (l in listeners.toList()) runCatching { l.onEvents(p, events) }
        }
    }
}
