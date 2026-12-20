package com.music.bitchord.playback.smart

import android.app.Application
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.playback.djmix.PrepThermalGate
import com.music.bitchord.playback.djmix.analysisLevelOf
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.store.DjmixDatabase
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * vc167 long-track completeness: a bounded head+tail pass counts as complete
 * only once both ends were measured, and the store round trip preserves that
 * state (including remote tracks with no source hash).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class Vc167LongTrackCompletenessTest {

    private lateinit var tempDir: File
    private lateinit var db: DjmixDatabase
    private lateinit var store: DjmixAnalysisStore
    private lateinit var neuralVersion: String
    private lateinit var currentModels: Map<String, String>

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vc167-long-complete").toFile()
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
        PrepThermalGate.shouldPause(null)
    }

    @After
    fun tearDown() {
        PrepThermalGate.shouldPause(null)
        db.close()
        tempDir.deleteRecursively()
    }

    private fun newBridge(
        results: ConcurrentHashMap<String, TrackAnalysis>,
        hashes: Map<String, String>,
        provisional: MutableSet<String> = mutableSetOf(),
        remoteTracks: Set<String> = emptySet(),
        expectedDurations: Map<String, Double> = emptyMap(),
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
        isRemoteTrack = { it in remoteTracks },
        expectedDurationSec = { expectedDurations[it] },
        structureNeuralVersion = { neuralVersion },
    )

    private val boundedModels: Map<String, String>
        get() = currentModels - setOf("structure_neural", "structure_v2", "craft")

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

    private fun boundedAnalysis(
        trackId: String,
        sourceHash: String?,
        withTail: Boolean = true,
        bounded: Boolean = withTail,
        quality: String = TrackAnalysis.QUALITY_HEAD,
    ): TrackAnalysis {
        val head = side(0.5, 30.0)
        val tail = if (withTail) side(870.5, 900.0) else null
        val provenance = TrackAnalysisProvenance.producerCaptured(
            sourceFingerprintHash = sourceHash,
            declaredModelVersions = if (bounded) boundedModels else currentModels,
            schemaVersion = 3,
        ).copy(boundedHeadTail = bounded)
        return TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = 900.0,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.95,
            downbeats = head.downbeats + tail?.downbeats.orEmpty(),
            firstBeat = 0.5,
            key = "8A",
            keyConfidence = 0.9,
            contentEndTime = 899.0,
            introEndTime = 16.0,
            outroStartTime = 870.0,
            loudSectionP90Lufs = -8f,
            headBeats = head,
            tailBeats = tail,
            quality = quality,
            provenance = provenance,
        )
    }

    @Test
    fun isCompleteTruthTableCoversFullPlainHeadAndBoundedEnds() {
        val end = side(0.5, 30.0)
        val bounded = TrackAnalysisProvenance.producerCaptured("h", currentModels, 3).copy(boundedHeadTail = true)
        fun analysis(
            quality: String,
            provenance: TrackAnalysisProvenance?,
            head: BeatSide?,
            tail: BeatSide?,
        ) = TrackAnalysis(quality = quality, provenance = provenance, headBeats = head, tailBeats = tail)

        assertTrue(
            "full pass is complete",
            analysis(TrackAnalysis.QUALITY_FULL, null, null, null).isComplete,
        )
        assertFalse(
            "plain head with both ends is still provisional",
            analysis(TrackAnalysis.QUALITY_HEAD, null, end, end).isComplete,
        )
        assertFalse(
            "head with non-bounded provenance is still provisional",
            analysis(
                TrackAnalysis.QUALITY_HEAD,
                TrackAnalysisProvenance.producerCaptured("h", currentModels, 3),
                end,
                end,
            ).isComplete,
        )
        assertTrue(
            "bounded head with both ends is complete",
            analysis(TrackAnalysis.QUALITY_HEAD, bounded, end, end).isComplete,
        )
        assertTrue(
            "a measured end without beats is still measured",
            analysis(TrackAnalysis.QUALITY_HEAD, bounded, end, null).isComplete,
        )
        assertFalse(
            "bounded flag on with quality none is not complete",
            analysis(TrackAnalysis.QUALITY_NONE, bounded, end, end).isComplete,
        )
    }

    @Test
    fun boundedLocalTrackRoundTripsThroughDjmixStore() {
        val id = "vc167-bounded-local"
        val hash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/long900.flac:900000:1"))
        val analysis = boundedAnalysis(id, hash)
        val hashes = mapOf(id to hash)

        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, hashes)
        bridge.persistToDjmixStore(id, analysis)

        val restoredResults = ConcurrentHashMap<String, TrackAnalysis>()
        val provisional = mutableSetOf<String>()
        val restoreBridge = newBridge(restoredResults, hashes, provisional)
        assertTrue(restoreBridge.restoreFromDjmixStore(id))
        assertFalse("complete bounded restore must not be provisional", id in provisional)
        val restored = requireNotNull(restoredResults[id])
        assertTrue(restored.isComplete)
        assertEquals(TrackAnalysis.QUALITY_HEAD, restored.quality)
        assertTrue(restored.provenance?.boundedHeadTail == true)
        assertNotNull(restored.headBeats)
        assertNotNull(restored.tailBeats)
        // Complete means never measured again, so what the fresh pass found must still be there.
        assertEquals(-8f, restored.loudSectionP90Lufs!!, 0.01f)
        assertEquals(16.0, restored.introEndTime, 2.5)
        assertEquals(870.0, restored.outroStartTime, 8.0)
        assertEquals(AnalysisLevel.FULL, analysisLevelOf(restored))
    }

    @Test
    fun boundedRemoteTrackRoundTripsThroughDjmixStore() {
        val id = "vc167-bounded-remote"
        val analysis = boundedAnalysis(id, sourceHash = null)
        val remote = setOf(id)
        val durations = mapOf(id to 900.0)

        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, emptyMap(), remoteTracks = remote, expectedDurations = durations)
        bridge.persistToDjmixStore(id, analysis)

        val restoredResults = ConcurrentHashMap<String, TrackAnalysis>()
        val provisional = mutableSetOf<String>()
        val restoreBridge = newBridge(
            restoredResults,
            emptyMap(),
            provisional,
            remoteTracks = remote,
            expectedDurations = durations,
        )
        assertTrue(restoreBridge.restoreFromDjmixStore(id))
        assertFalse("complete bounded remote restore must not be provisional", id in provisional)
        val restored = requireNotNull(restoredResults[id])
        assertTrue(restored.isComplete)
        assertEquals(TrackAnalysis.QUALITY_HEAD, restored.quality)
        assertTrue(restored.provenance?.boundedHeadTail == true)
        assertNotNull(restored.headBeats)
        assertNotNull(restored.tailBeats)
    }

    @Test
    fun anEarlyOpeningIsNotPersistedOverComplete() {
        val id = "vc167-bounded-no-tail-overwrite"
        val hash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/long900.flac:900000:2"))
        val hashes = mapOf(id to hash)
        val complete = boundedAnalysis(id, hash, withTail = true)
        val opening = boundedAnalysis(id, hash, withTail = false)

        val results = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, complete) }
        val bridge = newBridge(results, hashes)
        bridge.persistToDjmixStore(id, complete)
        bridge.persistToDjmixStore(id, opening)

        val restoredResults = ConcurrentHashMap<String, TrackAnalysis>()
        val provisional = mutableSetOf<String>()
        val restoreBridge = newBridge(restoredResults, hashes, provisional)
        assertTrue(restoreBridge.restoreFromDjmixStore(id))
        assertFalse(id in provisional)
        val restored = requireNotNull(restoredResults[id])
        assertTrue("store must still hold the complete bounded result", restored.isComplete)
        assertTrue(restored.provenance?.boundedHeadTail == true)
        assertNotNull(restored.tailBeats)
    }

    @Test
    fun anEarlyOpeningRestoresProvisionalSoItGetsFinished() {
        val id = "vc167-bounded-no-tail-alone"
        val hash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/long900.flac:900000:3"))
        val hashes = mapOf(id to hash)
        val opening = boundedAnalysis(id, hash, withTail = false)
        assertFalse(opening.isComplete)

        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, hashes)
        bridge.persistToDjmixStore(id, opening)

        val restoredResults = ConcurrentHashMap<String, TrackAnalysis>()
        val provisional = mutableSetOf<String>()
        val restoreBridge = newBridge(restoredResults, hashes, provisional)
        assertFalse("incomplete bounded restore must report false", restoreBridge.restoreFromDjmixStore(id))
        assertTrue("incomplete bounded restore must be provisional for retry", id in provisional)
        val restored = requireNotNull(restoredResults[id])
        assertFalse(restored.isComplete)
        assertNull(restored.tailBeats)
    }

    @Test
    fun plainHeadPersistNeverOverwritesCompleteBoundedResult() {
        val id = "vc167-plain-head-no-overwrite"
        val hash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(id, "file:/music/long900.flac:900000:4"))
        val hashes = mapOf(id to hash)
        val complete = boundedAnalysis(id, hash, withTail = true)
        val plainHead = boundedAnalysis(id, hash, withTail = false, bounded = false)
        assertFalse(plainHead.isComplete)

        val results = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, complete) }
        val bridge = newBridge(results, hashes)
        bridge.persistToDjmixStore(id, complete)
        bridge.persistToDjmixStore(id, plainHead)

        val restoredResults = ConcurrentHashMap<String, TrackAnalysis>()
        val provisional = mutableSetOf<String>()
        val restoreBridge = newBridge(restoredResults, hashes, provisional)
        assertTrue(restoreBridge.restoreFromDjmixStore(id))
        assertFalse(id in provisional)
        val restored = requireNotNull(restoredResults[id])
        assertTrue("store must still hold the complete bounded result", restored.isComplete)
        assertTrue(restored.provenance?.boundedHeadTail == true)
        assertNotNull(restored.tailBeats)
    }
}
