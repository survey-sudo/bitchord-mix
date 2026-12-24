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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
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
 * the pair's mix must actually sound at handoff (completeEngineMix outcome DONE, not safety net).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineEntryCoordinatorTest {
    private val app = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private val songs = HashMap<String, Tape>()
    private val createdEngines = Collections.synchronizedList(mutableListOf<EnginePlayer>())
    private val releasedEngines = Collections.newSetFromMap(IdentityHashMap<EnginePlayer, Boolean>())

    @Before fun setUp() {
        Speaker.reset()
        dir = Files.createTempDirectory("engine-entry-coord").toFile()
        listOf("ea" to 80.0, "eb" to 110.0, "ec" to 140.0).forEach { (id, hz) ->
            val frames = 672_000L
            val pcm = FloatArray(frames.toInt() * 2)
            for (i in 0 until frames.toInt()) {
                val v = (0.2 * sin(2 * PI * hz * i / 48_000)).toFloat()
                pcm[i * 2] = v
                pcm[i * 2 + 1] = v
            }
            val file = File(dir, "$id.pcm")
            val writer = NativeEngine.tapeCreate(file.path, frames, ByteArray(32) { id.hashCode().toByte() })
            check(writer != 0L && NativeEngine.tapeAppend(writer, pcm, frames.toInt()) && NativeEngine.tapeFinish(writer, frames))
            NativeEngine.tapeClose(writer, true)
            songs[id] = Tape(id, file.path, "asset-$id", frames)
        }
    }

    @After fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        for (p in createdEngines) {
            synchronized(releasedEngines) {
                if (releasedEngines.add(p)) runCatching { p.release() }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        Speaker.reset()
        unmockkAll()
        dir.deleteRecursively()
    }

    @Test fun sourceCheckSettlingAfterAudibleEntrySwitchesWithoutCutAndUsesPlan() {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 600L)
            @Volatile var sourceReady = false
            rig.preflightHook = { if (sourceReady) null else "no_playable_source" }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("entry to report waiting on source preflight") {
                rig.statuses.lastOrNull() == "Preparing audio for AutoMix"
            }
            rig.pumpTicks(15) // A plays audibly on Exo well past the 250 ms grace
            assertTrue("A must still be on Exo before source settles", rig.activeEngine == null)
            assertEquals(0, rig.fakeExoState.pauseCalls)
            assertEquals(0, rig.fakeExoState.stopCalls)
            assertTrue(rig.fakeExoState.posMs > 800L)

            sourceReady = true
            // Source check settling arrives through an event, never a retry timer or prev/next.
            rig.qualityFlow.tryEmit("ea")
            rig.pumpUntil("engine to take over over audible Exo", maxTicks = 900) { rig.activeEngine != null }

            assertEquals("Exo must not have been paused before engine commit", 0, rig.exoPauseCallsBeforeCommit)
            assertEquals(1, rig.fakeExoState.pauseCalls)
            assertEquals(1, rig.fakeExoState.stopCalls)
            assertTrue("commit position gap ${rig.commitPosDiffMs}ms too large",
                abs(rig.commitPosDiffMs) <= 50L)
            assertEquals(1f, rig.fakeExoState.volume, 0.001f)

            val engine = rig.activeEngine!!
            rig.pumpUntil("planned pair mix to arm") {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix
            assertNotNull("planned mix must arm before exit\n${rig.dump()}", armed)
            assertEquals(10_800L, armed!!.frozenExitMs)
            rig.pumpUntil("planned mix to sound at handoff", maxTicks = 1_400) {
                rig.completions.any { it.second == "DONE" }
            }
            assertDoneMixUsed(rig, armed)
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

            rig.pumpUntil("plan to arm after B analysis lands", maxTicks = 600) {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix
            assertNotNull("planned mix must arm once B analysis is ready\n${rig.dump()}", armed)
            rig.pumpUntil("planned mix to sound at handoff", maxTicks = 1_400) {
                rig.completions.any { it.second == "DONE" }
            }
            assertDoneMixUsed(rig, armed)
        } finally {
            rig.close()
        }
    }

    @Test fun analysisReadyBeforeBKnownWakesOnQueueArrivalAndUsesPlan() {
        val rig = Rig()
        try {
            var bKnown = false
            rig.fakeExoState.setQueue(listOf(rig.item("ea")), startIndex = 0, startPos = 600L)
            // A's tape preflight waits on the queue window while the next item is not yet resolved.
            rig.preflightHook = { if (bKnown && fakeItemHasB(rig)) null else "queue_window_open" }
            val c = rig.coordinator()
            c.start("ea", 0)
            rig.pumpUntil("waiting status while B unknown") { rig.statuses.lastOrNull() == "Preparing audio for AutoMix" }
            rig.pumpTicks(5)
            assertNull(rig.activeEngine)

            bKnown = true
            rig.fakeExoState.addTail(rig.item("eb"))
            // Exactly what PlaybackService.onTimelineChanged(PLAYLIST_CHANGED) calls.
            c.wake()
            rig.pumpUntil("engine to enter A once B is known", maxTicks = 900) { rig.activeEngine != null }
            val engine = rig.activeEngine!!
            assertEquals(listOf("ea", "eb"), (0 until engine.mediaItemCount).map { engine.getMediaItemAt(it).mediaId })
            rig.pumpUntil("planned mix to arm", maxTicks = 600) {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix
            assertNotNull("planned mix must arm after B arrival\n${rig.dump()}", armed)
            rig.pumpUntil("planned mix to sound at handoff", maxTicks = 1_400) {
                rig.completions.any { it.second == "DONE" }
            }
            assertDoneMixUsed(rig, armed)
        } finally {
            rig.close()
        }
    }

    @Test fun naturalEntryMatchesManualNavigationIntoSamePair() {
        val natural = runPairUntilHandover(manual = false)
        val manual = runPairUntilHandover(manual = true)
        assertEquals(0, natural.manualTransitions)
        assertEquals(0, manual.manualTransitions) // simulator itself calls no prev/next APIs
        assertTrue("natural entry positions ${natural.entryPosMs} vs ${manual.entryPosMs}",
            abs(natural.entryPosMs - manual.entryPosMs) <= 60L)
        assertEquals(manual.frozenExitMs, natural.frozenExitMs)
        assertEquals(manual.overlapMs, natural.overlapMs)
        assertEquals(manual.recipeId, natural.recipeId)
    }

    @Test fun neverEntersDuringLegacyFadeAndWakesWhenPhaseClears() {
        val looper = shadowOf(Looper.getMainLooper())
        var phase: String? = "FADING"
        var directCalls = 0
        var midCalls = 0
        val exo = FakeExoState().also {
            it.setQueue(listOf(item("ea"), item("eb")), 0, 400L)
            it.playing = false
            it.playWhenReady = false
        }
        val statuses = mutableListOf<String>()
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
                    itemAudibleMs = if (!allowAudible && exo.playing) exo.posMs else null,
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
            repeat(10) { looper.idleFor(Duration.ofMillis(20)) }
            assertEquals(0, directCalls)
            assertEquals(0, midCalls)
            assertEquals("Finishing the current fade", statuses.last())

            phase = null
            // CrossfadeController.onLegacyPhaseChanged calls engineEntryCoordinator.wake().
            c.wake()
            repeat(10) { looper.idleFor(Duration.ofMillis(20)) }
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
            it.setQueue(listOf(item("ea"), item("eb")), 0, 400L)
            it.playing = false
            it.playWhenReady = false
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
            repeat(10) { looper.idleFor(Duration.ofMillis(20)) }
            assertEquals(0, directCalls)

            needsUpgrade = false
            flow.tryEmit("ea") // QualityUpgrade.changes emission only, no explicit wake() or navigation.
            repeat(10) { looper.idleFor(Duration.ofMillis(20)) }
            assertEquals(1, directCalls)
        } finally {
            c.stop()
            scope.cancel()
        }
    }

    private class PairResult(
        val entryPosMs: Long,
        val manualTransitions: Int,
        val frozenExitMs: Long,
        val overlapMs: Long,
        val recipeId: String,
    )

    private fun runPairUntilHandover(manual: Boolean): PairResult {
        val rig = Rig()
        try {
            rig.fakeExoState.setQueue(listOf(rig.item("ea"), rig.item("eb")), startIndex = 0, startPos = 300L)
            if (manual) {
                // Simulate manual navigation into A: coordinator is cancelled and started for A
                // from an entry position already above the audible grace window.
                rig.fakeExoState.posMs = 900L
                rig.coordinator().also {
                    it.cancelForTransition()
                    it.start("ea", 0)
                }
            } else {
                // Natural uninterrupted entry with preflight still running past the grace window.
                var settled = false
                rig.preflightHook = { if (settled) null else "probing" }
                val c = rig.coordinator()
                c.start("ea", 0)
                rig.pumpUntil("natural preflight probe to pass grace") { rig.fakeExoState.posMs >= 900L }
                settled = true
                rig.qualityFlow.tryEmit("ea")
            }
            rig.pumpUntil("engine to take over A (${if (manual) "manual" else "natural"})", maxTicks = 900) {
                rig.activeEngine != null
            }
            val engine = rig.activeEngine!!
            val entryPos = engine.currentPosition
            rig.pumpUntil("planned mix to arm ($manual)", maxTicks = 600) {
                engine.upcomingMix != null || rig.completions.isNotEmpty()
            }
            val armed = engine.upcomingMix ?: error("no planned mix armed\n${rig.dump()}")
            rig.pumpUntil("handover mix ($manual)", maxTicks = 1_400) { rig.completions.any { it.second == "DONE" } }
            assertDoneMixUsed(rig, armed)
            return PairResult(entryPos, 0, armed.frozenExitMs, armed.overlapDurationMs, armed.recipeId)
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
        assertEquals(armed.planId, receipt.planId)
        assertEquals("ea", plan.outTrackId)
        assertEquals("eb", plan.inTrackId)
        assertEquals(10_800L, plan.frozenExitMs)
        assertEquals(2_000L, plan.overlapDurationMs)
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
        var preflightHook: suspend (MediaItem) -> String? = { null }
        var activeEngine: EnginePlayer? = null
        var exoPauseCallsBeforeCommit = -1
        var commitPosDiffMs = Long.MAX_VALUE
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
            every { analyzer.analysisUpdates } returns analyzerUpdates
            every { analyzer.analysisFor(any()) } answers {
                val id = firstArg<String>()
                if (id in readyIds) {
                    TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = id, bpm = 120.0,
                        duration = 14.0, quality = TrackAnalysis.QUALITY_FULL)
                } else {
                    TrackAnalysis(status = "analysing", trackId = id, bpm = 0.0,
                        duration = 14.0, quality = TrackAnalysis.QUALITY_NONE)
                }
            }
            every { analyzer.isAnalysing(any()) } answers { firstArg<String>() in analyzingIds }
            every { analyzer.shouldDeferAnalysisForLiveTape(any(), any(), any()) } returns false
            every { analyzer.tapeGateMediaId(any(), any(), any()) } returns null
            every { analyzer.hasCanonicalTapeSource(any()) } returns false
            every { analyzer.analysisMatchesSource(any(), any(), any(), any()) } returns true
            every { analyzer.stemsEnabled() } returns false
            every { analyzer.tapeRefusal(any(), any()) } returns null
            mockkConstructor(TapeStore::class)
            every { anyConstructed<TapeStore>().get(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                songs.getValue(firstArg<String>())
            }
            mockkObject(EngineSeekAssets.Companion, EngineStemTarget.Companion)
            every { EngineSeekAssets.capture(any(), any(), any(), any()) } returns null
            every { EngineStemTarget.from(any(), any()) } returns null
            every { controller.enginePreparer() } returns preparer
            coEvery { preparer.engineSession(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val request = firstArg<PrepRequest>()
                val a = secondArg<Tape>()
                val b = thirdArg<Tape>()
                if (a.id == b.id || a.id !in readyIds || b.id !in readyIds) return@answers null
                session(request, a, b, arg(6), arg(8))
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
            val from = 518_400L // 10.8 s into a 14 s song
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
            return e to dsp
        }

        fun coordinator(): EngineEntryCoordinator {
            val exo = fakeExoState.proxy()
            return EngineEntryCoordinator(
                scope = scope,
                exoProvider = { exo },
                canConsiderEntry = { activeEngine == null },
                verdictFor = { target, allowAudible ->
                    val cur = fakeExoState.items.getOrNull(fakeExoState.index)
                    engineEntryVerdict(EngineEntryState(
                        flagOn = true, killSwitch = false, automixOn = true, speedUnity = true, skipSilenceOff = true,
                        breakerOpen = false, bitPerfectOff = true, engineActive = activeEngine != null,
                        targetMediaId = target, currentMediaId = cur?.mediaId, controllerReady = true,
                        legacyPhase = legacyPhase, versionSwapActive = versionSwap, speakersActive = false,
                        itemAudibleMs = if (!allowAudible && fakeExoState.playing && fakeExoState.posMs >= 250L)
                            fakeExoState.posMs else null,
                        needsExoSource = cur?.mediaId in needsSourceIds,
                    ))
                },
                preflight = { item, _ -> preflightHook(item) },
                streamAllowed = { true },
                canMidSongRendition = { true },
                directEnter = { p ->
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
                    EngineMidSongSwitch(
                        checkStillValid = { e, cur ->
                            activeEngine == null && !fakeExoState.tornDown && e.isPlaying &&
                                e.currentMediaItem?.mediaId == cur.mediaId &&
                                legacyPhase == null && !versionSwap &&
                                engineEntryVerdict(EngineEntryState(
                                    flagOn = true, killSwitch = false, automixOn = true, speedUnity = true,
                                    skipSilenceOff = true, breakerOpen = false, bitPerfectOff = true, engineActive = false,
                                    targetMediaId = cur.mediaId, currentMediaId = e.currentMediaItem?.mediaId,
                                    controllerReady = true, legacyPhase = null, versionSwapActive = false,
                                    speakersActive = false, needsExoSource = cur.mediaId in needsSourceIds,
                                )).reason == null
                        },
                        makeEngine = ::buildEngine,
                        rememberLengths = { _, _ -> },
                        onFallback = { i, ms, id, f -> fallbacks += "switch:$i/$ms/$id/$f" },
                        onBoundaryFallback = { i, ms, id, f, end -> boundaryFallbacks += "switchB:$i/$ms/$id/$f/$end" },
                        commit = { next, _, exoPlayer, savedVolume ->
                            exoPauseCallsBeforeCommit = fakeExoState.pauseCalls
                            commitPosDiffMs = next.currentPosition - exoPlayer.currentPosition
                            fakeExoState.tornDown = true
                            next.volume = savedVolume
                            activeEngine = next
                            exoPlayer.pause()
                            exoPlayer.stop()
                            exoPlayer.clearMediaItems()
                            exoPlayer.volume = savedVolume
                        },
                        prewarmTimeoutMs = 10_000L,
                        primeTimeoutMs = 800L,
                        alignAttempts = 6,
                    ).switch(p, target)
                },
                note = { mediaId, index, attempts, outcome -> notes += "$mediaId@$index#$attempts $outcome" },
                onStatus = { text -> if (text != null) statuses += text },
                qualityChanges = qualityFlow,
            )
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

        private fun pumpOnce() {
            val looper = shadowOf(Looper.getMainLooper())
            looper.idleFor(Duration.ofMillis(20))
            Thread.sleep(0, 300_000)
            looper.idle()
            if (Speaker.isPlaying()) {
                val until = System.nanoTime() + 300_000_000L
                while (Speaker.queued() < 960 && System.nanoTime() < until) {
                    Thread.sleep(0, 100_000)
                    looper.idle()
                }
                Speaker.advance(960)
            }
            if (fakeExoState.playing) fakeExoState.posMs += 20L
            looper.idle()
        }

        fun dump(): String {
            val e = activeEngine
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
        var posMs = 0L
        var playing = true
        var playWhenReady = true
        var volume = 1f
        var repeatMode = Player.REPEAT_MODE_OFF
        var pauseCalls = 0
        var stopCalls = 0
        var tornDown = false
        var handlesFocus = true
        var noisy = true
        private val listeners = CopyOnWriteArrayList<Player.Listener>()
        private val events = Player.Events(FlagSet.Builder().build())
        private var proxyInstance: ExoPlayer? = null

        fun setQueue(list: List<MediaItem>, startIndex: Int, startPos: Long) {
            items.clear()
            items.addAll(list)
            index = startIndex
            posMs = startPos
            playing = true
            playWhenReady = true
        }

        fun addTail(item: MediaItem) {
            items.add(item)
            emit()
        }

        fun proxy(): ExoPlayer {
            proxyInstance?.let { return it }
            val p = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "equals" -> p === a.getOrNull(0)
                    "hashCode" -> System.identityHashCode(p)
                    "toString" -> "FakeExo($posMs, playing=$playing)"
                    "getCurrentMediaItem" -> items.getOrNull(index)
                    "getCurrentMediaItemIndex" -> if (items.isEmpty()) C.INDEX_UNSET else index
                    "getNextMediaItemIndex" -> if (index + 1 < items.size) index + 1 else C.INDEX_UNSET
                    "getMediaItemCount" -> items.size
                    "getMediaItemAt" -> items[a[0] as Int]
                    "getCurrentPosition", "getPosition" -> posMs
                    "isPlaying" -> playing
                    "getPlayWhenReady" -> playWhenReady
                    "setPlayWhenReady" -> {
                        playWhenReady = a[0] as Boolean
                        playing = playWhenReady
                        emit()
                        null
                    }
                    "getPlaybackState" -> if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_READY
                    "getVolume" -> volume
                    "setVolume" -> { volume = a[0] as Float; null }
                    "getRepeatMode" -> repeatMode
                    "setRepeatMode" -> { repeatMode = a[0] as Int; null }
                    "getShuffleModeEnabled" -> false
                    "pause" -> { pauseCalls++; playing = false; playWhenReady = false; emit(); null }
                    "stop" -> { stopCalls++; playing = false; playWhenReady = false; emit(); null }
                    "clearMediaItems" -> { items.clear(); index = 0; emit(); null }
                    "addListener" -> { listeners.add(a[0] as Player.Listener); null }
                    "removeListener" -> { listeners.remove(a[0]); null }
                    "setAudioAttributes" -> {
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
            proxyInstance = p
            return p
        }

        private fun emit() {
            val p = proxyInstance ?: return
            for (l in listeners.toList()) runCatching { l.onEvents(p, events) }
        }
    }
}
