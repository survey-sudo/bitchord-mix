package com.music.bitchord.playback.djmix

import android.app.Application
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.QueueWindow
import com.music.bitchord.playback.WINDOW_AHEAD
import com.music.bitchord.playback.djmix.store.AnalysisLookupResult
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.store.DjmixDatabase
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.CraftMeasure
import com.music.bitchord.playback.smart.PhraseMaps
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalysisProvenance
import com.music.bitchord.playback.smart.buildStructureNeuralVersion
import com.music.bitchord.playback.smart.stripStructureVersions
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import com.music.bitchord.playback.visibleQueueMatchesWindow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * vc168 craft upgrade invalidation in djmix.db plus the SmartShuffle restart guard
 * after a manual queue drag.
 *
 * Uses Robolectric + real [DjmixDatabase]/[DjmixAnalysisStore]/[TrackStoreBridge]
 * and plain fakes (no MockK/ByteBuddy).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class Vc168CraftUpgradeAndSmartShuffleTest {

    private lateinit var db: DjmixDatabase
    private lateinit var store: DjmixAnalysisStore
    private lateinit var neuralVersion: String
    private lateinit var currentModels: Map<String, String>

    @Before
    fun setUp() {
        db = DjmixDatabase(RuntimeEnvironment.getApplication())
        store = DjmixAnalysisStore(db)
        val sectionsSha8 = AutomixModels.SECTIONS.sha256.take(8)
        neuralVersion = buildStructureNeuralVersion(sectionsSha8, null)
        currentModels = mapOf(
            "nirovi" to AutomixModels.NIROVI.sha256,
            "syvenu" to AutomixModels.SYVENU.sha256,
            "structure_v2" to AutomixV2Structure.VERSION.toString(),
            "structure_neural" to neuralVersion,
            "craft" to CraftMeasure.VERSION,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun newBridge(
        results: ConcurrentHashMap<String, TrackAnalysis>,
        hashes: Map<String, String>,
        provisional: MutableSet<String> = mutableSetOf(),
        updates: MutableList<String> = mutableListOf(),
    ): TrackStoreBridge = TrackStoreBridge(
        context = RuntimeEnvironment.getApplication(),
        ioExecutor = Executor { it.run() },
        results = results,
        provisional = provisional,
        restoreAttempted = mutableSetOf(),
        onAnalysisUpdated = { updates += it },
        contentHashForTrack = { hashes[it] },
        storeProvider = { store },
        structureNeuralVersion = { neuralVersion },
    )

    private fun fullV3Row(
        trackId: String,
        contentHash: String,
        models: Map<String, String>,
        craft: CraftFeaturesV1? = null,
        durationMs: Long = 120_000L,
    ) = TrackAnalysisV3(
        trackId = trackId,
        contentHash = contentHash,
        durationMs = durationMs,
        analysisLevel = AnalysisLevel.FULL,
        bpm = 120.0,
        gridConfidence = 0.95f,
        beatsMs = (0L until durationMs step 500L).toList(),
        downbeatsMs = (0L until durationMs step 2_000L).toList(),
        modelVersions = models,
        craft = craft,
    )

    private fun populatedCraft() = CraftFeaturesV1(
        barStartMs = listOf(0L, 2_000L, 4_000L, 6_000L),
        endMs = 8_000L,
        phraseOffset = 1,
        phraseOffset8 = 5,
        phraseConfidence = 0.87f,
        subDb = listOf(-18f, -16f, -14f, -15f),
        lowMidDb = listOf(-15f, -14f, -13f, -14f),
        midDb = listOf(-12f, -11f, -10f, -11f),
        highDb = listOf(-20f, -19f, -18f, -19f),
        rmsDb = listOf(-10f, -9f, -8f, -9f),
        onsetRate = listOf(2.5f, 3f, 4f, 3.5f),
        vocal = listOf(0.1f, 0.2f, 0.7f, 0.3f),
        payoff = listOf(0.2f, 0.4f, 0.9f, 0.5f),
        coreRmsDb = -9.5f,
        payoffs = listOf(
            PayoffBar(
                bar = 2,
                timeMs = 4_000L,
                kind = PayoffKind.DROP,
                score = 0.91f,
                subRiseDb = 4.5f,
                buildTension = 0.7f,
            ),
        ),
        loops = listOf(
            HookLoop(
                startBar = 2,
                bars = 2,
                startMs = 4_000L,
                endMs = 8_000L,
                score = 0.85f,
                vocalClosure = 0.9f,
                hookSalience = 0.8f,
                vocal = 0.4f,
            ),
        ),
        hats16 = List(16) { it / 16f },
        swing = 0.63f,
        percussive = 0.42f,
    )

    private fun side(from: Double, to: Double, bpm: Double = 120.0): BeatSide {
        val step = 60.0 / bpm
        val beats = generateSequence(from) { it + step }.takeWhile { it < to }.toList()
        return BeatSide(
            beats = beats,
            downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 },
            bpm = bpm,
            confidence = 0.95,
        )
    }

    @Test
    fun preVc168RowMissingCraftDeclarationIsStaleAndNeverRestored() {
        val id = "vc168-pre-craft"
        val hash = requireNotNull(
            TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/pre-craft.flac:1:1"),
        )
        val preCraftModels = currentModels - "craft"
        val row = fullV3Row(id, hash, preCraftModels)
        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))

        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, mapOf(id to hash))
        assertEquals(currentModels, bridge.currentModelVersions())
        assertTrue(bridge.currentModelVersions().containsKey("craft"))

        assertFalse("pre-vc168 djmix.db row must be stale and re-analyzed", bridge.restoreFromDjmixStore(id))
        assertTrue("stale row must not populate results", results.isEmpty())
        assertNull(PhraseMaps.get(id))
    }

    @Test
    fun vc168RowWithCraftFeaturesRoundTripsThroughDjmixDatabaseAndBridge() {
        val id = "vc168-craft-roundtrip"
        val hash = requireNotNull(
            TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/craft.flac:2:2"),
        )
        val craft = populatedCraft()
        val row = fullV3Row(id, hash, currentModels, craft = craft)
        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))

        // Verify the persisted JSON payload itself carries the craft features.
        val direct = store.getAnalysis(id, hash, emptyMap())
        assertTrue("Expected Fresh direct lookup, got $direct", direct is AnalysisLookupResult.Fresh)
        assertEquals(craft, (direct as AnalysisLookupResult.Fresh).analysis.craft)

        // Clear in-memory state and restore through the production bridge.
        assertNull(PhraseMaps.get(id))
        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, mapOf(id to hash))
        assertTrue(bridge.restoreFromDjmixStore(id))

        val restored = requireNotNull(results[id])
        assertEquals(TrackAnalysis.QUALITY_FULL, restored.quality)
        assertEquals(craft, restored.craft)
        assertEquals(CraftMeasure.VERSION, restored.provenance?.declaredModelVersions?.get("craft"))
    }

    @Test
    fun vc168RowWithNullCraftFeaturesStaysFreshAndDoesNotReanalyzeForever() {
        val id = "vc168-craft-null"
        val hash = requireNotNull(
            TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/waltz.flac:3:3"),
        )
        val row = fullV3Row(id, hash, currentModels, craft = null)
        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))

        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, mapOf(id to hash))
        assertTrue(
            "evaluated craft with a legitimate null result (e.g. 3/4 or short track) must restore fresh",
            bridge.restoreFromDjmixStore(id),
        )
        val restored = requireNotNull(results[id])
        assertEquals(TrackAnalysis.QUALITY_FULL, restored.quality)
        assertNull(restored.craft)
        assertEquals(CraftMeasure.VERSION, restored.provenance?.declaredModelVersions?.get("craft"))
    }

    @Test
    fun boundedHeadTailRowOmittingCraftStaysFreshAndStripRemovesCraft() {
        val stripped = requireNotNull(stripStructureVersions(currentModels))
        assertEquals(
            currentModels - setOf("structure_neural", "structure_v2", "craft"),
            stripped,
        )
        assertFalse(stripped.containsKey("craft"))
        assertFalse(stripped.containsKey("structure_v2"))
        assertFalse(stripped.containsKey("structure_neural"))

        val id = "vc168-bounded-no-craft"
        val hash = requireNotNull(
            TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/long900.flac:4:4"),
        )
        val head = side(0.5, 30.0)
        val tail = side(870.5, 900.0)
        val provenance = TrackAnalysisProvenance.producerCaptured(
            sourceFingerprintHash = hash,
            declaredModelVersions = stripped,
            schemaVersion = 3,
        ).copy(boundedHeadTail = true)
        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = id,
            duration = 900.0,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.95,
            downbeats = head.downbeats + tail.downbeats,
            firstBeat = 0.5,
            contentEndTime = 899.0,
            introEndTime = 16.0,
            outroStartTime = 870.0,
            loudSectionP90Lufs = -8f,
            headBeats = head,
            tailBeats = tail,
            quality = TrackAnalysis.QUALITY_HEAD,
            provenance = provenance,
        )

        val writer = newBridge(ConcurrentHashMap<String, TrackAnalysis>(), mapOf(id to hash))
        writer.persistToDjmixStore(id, analysis)

        val storedLookup = store.getAnalysis(id, hash, emptyMap())
        assertTrue("Expected Fresh stored bounded row, got $storedLookup", storedLookup is AnalysisLookupResult.Fresh)
        val stored = (storedLookup as AnalysisLookupResult.Fresh).analysis
        assertEquals(AnalysisLevel.HEAD_TAIL, stored.analysisLevel)
        assertFalse(TrackAnalysisProvenance.declaredModels(stored.modelVersions).containsKey("craft"))
        assertTrue(
            TrackAnalysisProvenance.storeDeclared(stored.contentHash, stored.modelVersions, stored.schema).boundedHeadTail,
        )

        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, mapOf(id to hash))
        assertTrue("bounded >600 s row without craft must remain Fresh", bridge.restoreFromDjmixStore(id))
        val restored = requireNotNull(results[id])
        assertEquals(TrackAnalysis.QUALITY_HEAD, restored.quality)
        assertTrue(restored.provenance?.boundedHeadTail == true)
        assertTrue(restored.isComplete)
        assertNull(restored.craft)
        assertFalse(restored.provenance?.declaredModelVersions.orEmpty().containsKey("craft"))
    }

    @Test
    fun smartShuffleRestartAfterManualReorderKeepsVisibleQueueOrder() {
        val window = QueueWindow(12, shuffleSeed = 77L).startAt(0, shuffle = true)
        val upcoming = window.upcoming(WINDOW_AHEAD, repeatAll = false)
        assertTrue("need enough upcoming rows to exercise the pool", upcoming.size >= 4)
        val visibleBefore = upcoming.map { it.canonicalIndex }

        // Matching visible queue: SmartShuffle is allowed to run.
        assertTrue(visibleQueueMatchesWindow(visibleBefore, upcoming))

        // Manual drag reorder on the player queue moves the first upcoming row after the third.
        val dragged = visibleBefore.toMutableList().apply {
            val moved = removeAt(0)
            add(2, moved)
        }
        assertTrue(dragged != visibleBefore)

        // App restart restores the logical window unchanged; the suppression token is fresh (null),
        // so only the visible-vs-window guard protects the listener's manual order.
        val restarted = QueueWindow.restore(window.snapshot())
        val restartedUpcoming = restarted.upcoming(WINDOW_AHEAD, repeatAll = false)
        assertEquals(upcoming, restartedUpcoming)
        assertEquals(visibleBefore, restartedUpcoming.map { it.canonicalIndex })

        assertFalse(
            "visible order differing from window.upcoming must block SmartShuffle after restart",
            visibleQueueMatchesWindow(dragged, restartedUpcoming),
        )

        // Even a single adjacent swap refuses.
        val swapped = visibleBefore.toMutableList().apply {
            val first = this[0]
            this[0] = this[1]
            this[1] = first
        }
        assertFalse(visibleQueueMatchesWindow(swapped, restartedUpcoming))
    }

    @Test
    fun staleCraftStampRefreshesLoopsOnlyAndKeepsStoredPayoffs() {
        // Stored perception frames (1000 hops of 1024) + a craft block measured with
        // live section hints the stored structure does not carry: recomputation
        // alone cannot reproduce its payoffs, so refresh must keep them exactly
        // and replace only the loops.
        val frames = CraftFeatureExtractor.BandFrames(
            size = 1024,
            ms = FloatArray(1000 * 17) { (it % 17 + 1) * 0.001f },
            ssq = FloatArray(1000) { 0.5f },
            flux = FloatArray(1000) { 0.01f },
            grooveEnv = FloatArray(8000) { 0.02f },
        )
        val storedCraft = populatedCraft()
        val row = fullV3Row(
            "craft-refresh", "hash-craft-refresh",
            currentModels + ("craft" to "vc168-craft1"),
            craft = storedCraft, durationMs = 46_439L,
        ).copy(
            craftBandFrames = frames.toV3(),
            perBeatChroma = List(93) { List(12) { 0f } },
        )
        val expectedLoops = CraftFeatureExtractor.extractStored(
            row.durationMs, 22_050, row.beatsMs, row.downbeatsMs, 4,
            row.perBeatChroma, FloatArray(0), emptyList(), frames,
        )?.loops
        assertTrue(expectedLoops != null)

        val refreshed = CraftMeasure.refresh(row)
        assertTrue(refreshed != null)
        assertEquals(storedCraft.payoffs, refreshed!!.craft?.payoffs)
        assertEquals(expectedLoops, refreshed.craft?.loops)
        assertEquals(CraftMeasure.VERSION, refreshed.modelVersions["craft"])

        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))
        val fresh = store.getAnalysis("craft-refresh", "hash-craft-refresh", currentModels)
            as AnalysisLookupResult.Fresh
        assertEquals(storedCraft.payoffs, fresh.analysis.craft?.payoffs)
        assertEquals(expectedLoops, fresh.analysis.craft?.loops)
        assertEquals(CraftMeasure.VERSION, fresh.analysis.modelVersions["craft"])
    }

    @Test
    fun staleCraftWithoutStoredFramesFallsBackAndRowSurvives() {
        val row = fullV3Row(
            "craft-no-frames", "hash-craft-no-frames",
            currentModels + ("craft" to "vc168-craft1"),
            craft = populatedCraft(), durationMs = 46_439L,
        )
        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))
        val first = store.getAnalysis("craft-no-frames", "hash-craft-no-frames", currentModels)
        assertEquals("craft refresh unavailable", (first as AnalysisLookupResult.Stale).reason)
        // The failed refresh must not delete or overwrite the usable row.
        val second = store.getAnalysis("craft-no-frames", "hash-craft-no-frames", currentModels)
        assertEquals("craft refresh unavailable", (second as AnalysisLookupResult.Stale).reason)
    }

    @Test
    fun legacyRowWithoutCraftStampStillLoadsFresh() {
        // No declared craft version: not craft-stale, loads as before so the
        // bridge's witness-only path stays reachable with the real store.
        val row = fullV3Row(
            "legacy-witness", "hash-legacy-witness",
            currentModels - "craft", craft = null,
        )
        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))
        val fresh = store.getAnalysis("legacy-witness", "hash-legacy-witness", currentModels)
            as AnalysisLookupResult.Fresh
        assertNull(fresh.analysis.craft)
    }

    @Test
    fun boundedHeadTailRowSkipsCraftRefresh() {
        val row = fullV3Row(
            "craft-bounded", "hash-craft-bounded",
            currentModels + ("craft" to "vc168-craft1"),
            craft = null, durationMs = 900_000L,
        ).copy(analysisLevel = AnalysisLevel.HEAD_TAIL)
        assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))
        val fresh = store.getAnalysis("craft-bounded", "hash-craft-bounded", currentModels)
            as AnalysisLookupResult.Fresh
        assertNull(fresh.analysis.craft)
    }
}
