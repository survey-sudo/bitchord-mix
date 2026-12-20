package com.music.bitchord.playback.djmix

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.PowerManager
import androidx.media3.common.Player
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowPowerManager
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.djmix.diagnostics.MixFlagSummary
import com.music.bitchord.playback.engine.EngineFocus
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.choreo.DjLevel as RuntimeLevel
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class Vc167ReceiptAndTelemetryTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vc167-test").toFile()
        setTelemetryDir(null)
    }

    @After
    fun tearDown() {
        unmockkAll()
        setTelemetryDir(null)
        tempDir.deleteRecursively()
    }

    private fun setTelemetryDir(dir: File?) {
        val field = AutomixTelemetry::class.java.getDeclaredField("dir")
        field.isAccessible = true
        field.set(AutomixTelemetry, dir)
    }

    private fun samplePlan(
        planId: String = "plan-7-S1",
        generation: Long = 7L,
        overlapMs: Long = 16_000L,
    ) = TransitionPlanV1(
        planId = planId,
        generation = generation,
        outTrackId = "track-a",
        inTrackId = "track-b",
        outTitle = "Alpha",
        inTitle = "Beta",
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 100_000L,
        frozenEntryMs = 10_000L,
        swapDownbeatMs = 108_000L,
        overlapDurationMs = overlapMs,
        barDurationMs = 2_000L,
        recipeId = "S1",
        recipeName = "Smooth blend",
    )

    private fun sampleAnalysis(id: String) = TrackAnalysisV3(
        trackId = id,
        durationMs = 180_000L,
        analysisLevel = AnalysisLevel.FULL,
        bpm = 120.0,
        gridConfidence = 0.95f,
        keyCamelot = "8A",
    )

    @Test
    fun receiptSerializesIntoTimingsJsonAndRendersInMixFlagSummaryForDoneAndFallback() = runBlocking {
        val records = CopyOnWriteArrayList<TerminalTransitionRecord>()
        val executor = MixExecutor(
            deckAdapter = mockk<MixDeckAdapter>(relaxed = true),
            clockMs = { 1_700_000_000_000L },
            transitionRecorder = { record ->
                records += record
                records.size.toLong()
            },
        )
        val donePlan = samplePlan(planId = "plan-7-S1", generation = 7L, overlapMs = 16_000L)
        val doneReceipt = EngineMixReceipt(
            planId = donePlan.planId,
            generation = donePlan.generation,
            outcome = "DONE",
            safetyNet = false,
            originFrame = 4_800_000L,
            firstInFrame = 4_800_480L,
            takeoverFrame = 5_184_000L,
            handoverFrame = 5_568_480L,
            heardTakeoverFrame = 5_184_144L,
            plannedOverlapMs = 16_000L,
        )
        val fallbackPlan = samplePlan(planId = "fallback-8", generation = 8L, overlapMs = 8_000L)
        val fallbackReceipt = EngineMixReceipt(
            planId = fallbackPlan.planId,
            generation = fallbackPlan.generation,
            outcome = "FALLBACK",
            safetyNet = true,
            originFrame = 9_600_000L,
            firstInFrame = 9_600_000L,
            takeoverFrame = 9_792_000L,
            handoverFrame = 9_936_000L,
            heardTakeoverFrame = null,
            plannedOverlapMs = 8_000L,
        )

        executor.recordEngineMix(donePlan, outcome = "DONE", receipt = doneReceipt)
        executor.recordEngineMix(fallbackPlan, outcome = "FALLBACK", receipt = fallbackReceipt)
        executor.close()
        executor.awaitClosed()

        assertEquals(doneReceipt, executor.heardReceiptFor(donePlan.planId, donePlan.generation))
        assertEquals(fallbackReceipt, executor.heardReceiptFor(fallbackPlan.planId, fallbackPlan.generation))
        assertEquals(2, records.size)

        val doneJson = Json.parseToJsonElement(records[0].timingsJson).jsonObject
        assertEquals(7L, doneJson.getValue("generation").jsonPrimitive.long)
        val doneHeard = doneJson.getValue("heardReceipt").jsonObject
        assertEquals("DONE", doneHeard.getValue("outcome").jsonPrimitive.content)
        assertFalse(doneHeard.getValue("safetyNet").jsonPrimitive.boolean)
        assertEquals(4_800_000L, doneHeard.getValue("originFrame").jsonPrimitive.long)
        assertEquals(4_800_480L, doneHeard.getValue("firstInFrame").jsonPrimitive.long)
        assertEquals(5_184_000L, doneHeard.getValue("takeoverFrame").jsonPrimitive.long)
        assertEquals(5_184_144L, doneHeard.getValue("heardTakeoverFrame").jsonPrimitive.long)
        assertEquals(5_568_480L, doneHeard.getValue("handoverFrame").jsonPrimitive.long)
        assertEquals(16_000L, doneHeard.getValue("actualHeardOverlapMs").jsonPrimitive.long)

        val fallbackJson = Json.parseToJsonElement(records[1].timingsJson).jsonObject
        val fallbackHeard = fallbackJson.getValue("heardReceipt").jsonObject
        assertEquals("FALLBACK", fallbackHeard.getValue("outcome").jsonPrimitive.content)
        assertTrue(fallbackHeard.getValue("safetyNet").jsonPrimitive.boolean)
        assertEquals(7_000L, fallbackHeard.getValue("actualHeardOverlapMs").jsonPrimitive.long)

        val doneSummary = MixFlagSummary.build(
            MixFlagSummary.Input(
                appVersion = "test",
                createdAtMs = 1_700_000_020_000L,
                plan = donePlan,
                script = null,
                outAnalysis = sampleAnalysis("track-a"),
                inAnalysis = sampleAnalysis("track-b"),
                heardReceipt = doneReceipt,
            ),
        )
        assertTrue(doneSummary, doneSummary.contains("EXECUTION route=ENGINE (DONE)"))
        assertTrue(
            doneSummary,
            doneSummary.contains(
                "heard: outcome=DONE safetyNet=false origin=4800000 firstIn=4800480 " +
                    "takeover=5184000 heardTakeover=5184144 handover=5568480 " +
                    "overlap=16000ms (planned 16000ms, delta +0ms)",
            ),
        )

        val fallbackSummary = MixFlagSummary.build(
            MixFlagSummary.Input(
                appVersion = "test",
                createdAtMs = 1_700_000_020_000L,
                plan = fallbackPlan,
                script = null,
                outAnalysis = sampleAnalysis("track-a"),
                inAnalysis = sampleAnalysis("track-b"),
                heardReceipt = fallbackReceipt,
            ),
        )
        assertTrue(fallbackSummary, fallbackSummary.contains("EXECUTION route=ENGINE (FALLBACK)"))
        assertTrue(
            fallbackSummary,
            fallbackSummary.contains(
                "heard: outcome=FALLBACK safetyNet=true origin=9600000 firstIn=9600000 " +
                    "takeover=9792000 heardTakeover=none handover=9936000 " +
                    "overlap=7000ms (planned 8000ms, delta -1000ms)",
            ),
        )
    }

    @Test
    fun recentMixEventsIncludesFallbackAndGaplessEngineEvents() {
        val context = mockk<Context>(relaxed = true)
        every { context.getExternalFilesDir(null) } returns tempDir
        AutomixTelemetry.init(context)

        val before = System.currentTimeMillis() - 10L
        AutomixTelemetry.event("engine.fallback_started", mapOf("outId" to "track-a", "inId" to "track-b", "detail" to "safety"))
        AutomixTelemetry.event("engine.gapless_boundary", mapOf("outId" to "track-a", "inId" to "track-b", "detail" to "fallback_fade"))
        AutomixTelemetry.event("engine.fallback_armed", mapOf("outId" to "track-a", "inId" to "track-b"))
        AutomixTelemetry.event("engine.fallback_refused", mapOf("outId" to "track-a", "inId" to "track-b", "detail" to "past_start"))
        AutomixTelemetry.event("engine.fallback_skipped", mapOf("outId" to "track-a", "inId" to "track-b", "detail" to "album_order"))
        AutomixTelemetry.event("engine.gapless_ready", mapOf("outId" to "track-a", "inId" to "track-b"))

        val matched = AutomixTelemetry.recentMixEvents("track-a", "track-b", sinceMs = before)
        assertTrue(matched.any { it.contains("\"ev\":\"engine.fallback_started\"") })
        assertTrue(matched.any { it.contains("\"ev\":\"engine.gapless_boundary\"") })
        assertTrue(matched.any { it.contains("\"ev\":\"engine.fallback_armed\"") })
        assertTrue(matched.any { it.contains("\"ev\":\"engine.fallback_refused\"") })
        assertTrue(matched.any { it.contains("\"ev\":\"engine.fallback_skipped\"") })
        assertTrue(matched.any { it.contains("\"ev\":\"engine.gapless_ready\"") })
    }

    @Test
    fun engineFocusTransientLossReacquiresWithoutDoubleRegisteringNoisyAndTripsNoisyFirst() {
        val baseContext = RuntimeEnvironment.getApplication()
        val powerManager = baseContext.getSystemService(PowerManager::class.java)!!
        val requestSlot = slot<AudioFocusRequest>()
        var requestFocusCalls = 0
        val audioManager = mockk<AudioManager>(relaxed = true)
        every { audioManager.requestAudioFocus(capture(requestSlot)) } answers {
            requestFocusCalls++
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        var capturedReceiver: BroadcastReceiver? = null
        var registerCount = 0
        var unregisterCount = 0
        val context = object : ContextWrapper(baseContext) {
            override fun getSystemService(name: String): Any? = when (name) {
                Context.AUDIO_SERVICE -> audioManager
                Context.POWER_SERVICE -> powerManager
                else -> super.getSystemService(name)
            }
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                capturedReceiver = receiver
                registerCount++
                return null
            }
            override fun unregisterReceiver(receiver: BroadcastReceiver?) {
                unregisterCount++
            }
        }

        val order = mutableListOf<String>()
        val focus = EngineFocus(
            context = context,
            duck = {},
            onNoisy = { order += "onNoisy" },
        ) { ready, reason ->
            order += "change:$ready:$reason"
        }

        assertTrue(focus.acquire())
        assertEquals(1, requestFocusCalls)
        assertEquals(1, registerCount)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)

        // Simulate transient focus loss while receiver stays registered.
        val listener = AudioFocusRequest::class.java
            .getDeclaredMethod("getOnAudioFocusChangeListener")
            .apply { isAccessible = true }
            .invoke(requestSlot.captured) as AudioManager.OnAudioFocusChangeListener
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(listOf("change:false:${Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS}"), order)

        // User presses Play during transient loss: must re-request focus without double-registering receiver.
        assertTrue(focus.acquire())
        assertEquals(2, requestFocusCalls)
        assertEquals(1, registerCount)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)

        // Becoming noisy must trip the immediate pause hook before releasing and notifying.
        order.clear()
        val receiver = capturedReceiver
        assertNotNull(receiver)
        receiver!!.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        assertEquals(
            listOf("onNoisy", "change:false:${Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY}"),
            order,
        )
        assertEquals(1, unregisterCount)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun downsampleForProbePreservesAssetVersionOnBothRegions() {
        val outPcm = FloatArray(48_000) { 0.25f }
        val inPcm = FloatArray(48_000) { -0.25f }
        val original = PreparedPair(
            outId = "track-a",
            inId = "track-b",
            djLevel = RuntimeLevel.CLUB,
            state = PrepState.PREPARED,
            sampleRate = 48_000,
            outRegion = LoopRegion(outPcm, outPcm, 12.0, assetVersion = "out-asset-v1"),
            inRegion = LoopRegion(inPcm, inPcm, 3.0, assetVersion = "in-asset-v2"),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val host = object : PreparedSessionHost {
                override val stateFlow = MutableStateFlow<PreparedPair?>(original)
                override val scope = scope
                override val executor = executor
                override fun isReleased() = false
                override fun currentGeneration() = original.generation
                override fun nowMs() = 0L
                override fun mixExecutor(): MixExecutor? = null
                override fun inLevel(outId: String, inId: String) = 1f
                override fun highQuality() = false
                override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {}
            }
            val probe = PreparedSessionManager(host).downsampleForProbe(original)
            assertEquals(22_050, probe.sampleRate)
            val outProbe = probe.outRegion!!
            val inProbe = probe.inRegion!!
            assertEquals("out-asset-v1", outProbe.assetVersion)
            assertEquals("in-asset-v2", inProbe.assetVersion)
            assertEquals(12.0, outProbe.start, 0.0)
            assertEquals(3.0, inProbe.start, 0.0)
            assertEquals(22_050, outProbe.left.size)
            assertEquals(22_050, inProbe.left.size)
        } finally {
            scope.cancel()
            executor.shutdownNow()
        }
    }
}
