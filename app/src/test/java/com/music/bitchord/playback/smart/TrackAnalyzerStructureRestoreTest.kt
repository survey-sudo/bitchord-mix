package com.music.bitchord.playback.smart

import android.content.Context
import android.net.Uri
import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.store.*
import io.mockk.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Exercise the real request/requireFull worker; only source/model execution is stubbed. */
class TrackAnalyzerStructureRestoreTest {
    private val id = "restore-structure"
    private val json = Json { encodeDefaults = true }
    private lateinit var directory: File
    private lateinit var analyzer: TrackAnalyzer
    private lateinit var pipeline: WholeTrackPipeline
    private lateinit var uri: Uri
    private lateinit var results: ConcurrentHashMap<String, TrackAnalysis>
    private lateinit var provisional: MutableSet<String>
    private lateinit var executor: ExecutorService
    private lateinit var bridge: TrackStoreBridge
    private lateinit var cache: AudioCache
    // Process statics behind TrackAnalyzer's `stopped` gate. Another class in this JVM may have
    // left them set; save/clear/restore them so this class measures the worker, not suite order.
    // (`leaveParty()` needs Android prefs/IO, so the party state is swapped via its backing flow.)
    private val listenTogetherState = ListenTogether::class.java.getDeclaredField("_state")
        .apply { isAccessible = true }.get(ListenTogether) as kotlinx.coroutines.flow.MutableStateFlow<ListenTogether.State>
    private var savedKaraoke = false
    private var savedPartyState: ListenTogether.State = ListenTogether.State()
    private var entryKaraoke = false
    private var entryInParty = false
    private var entryModelsReady = false

    @Before fun setUp() {
        entryKaraoke = AppSettings.karaokeEnabled.value
        entryInParty = ListenTogether.state.value.inParty
        savedKaraoke = entryKaraoke
        AppSettings.karaokeEnabled.value = false
        savedPartyState = listenTogetherState.value
        listenTogetherState.value = ListenTogether.State()
        directory = Files.createTempDirectory("structure-restore").toFile()
        mockkObject(AutomixModels)
        every { AutomixModels.isReady() } returns true
        entryModelsReady = AutomixModels.isReady()
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns directory
        every { context.cacheDir } returns directory
        every { context.noBackupFilesDir } returns directory
        every { context.applicationContext } returns context
        uri = mockk<Uri>()
        every { uri.scheme } returns "https"
        every { uri.authority } returns "example.test"
        every { uri.isOpaque } returns false
        every { uri.getQueryParameter(any()) } returns null
        every { uri.toString() } returns "https://example.test/track"
        val copy = AudioCache.Rendition("copy", 100, 100)
        cache = mockk<AudioCache>(relaxed = true)
        every { cache.renditionsOf(uri) } returns listOf(copy)
        every { cache.analysisSourceVersion(uri) } returns "source-v1"
        analyzer = TrackAnalyzer(context, cache)
        pipeline = mockk(relaxed = true)
        every { pipeline.analyze(id, uri, 120.0, any(), any()) } returns WholeTrack(TrackAnalysisV3Mapper.fromV3(row()))
        every { pipeline.enrichRestoredStructure(any(), any(), any(), any()) } returns null
        setField("wholeTrackPipeline", pipeline)
        setField("npuStemBridge", mockk<NpuAndStemBridge>(relaxed = true))
        val head = mockk<HeadAnalyzer>(relaxed = true)
        every { head.availableRenditions(uri) } returns listOf(copy)
        setField("headAnalyzer", head)
        bridge = mockk(relaxed = true)
        setField("storeBridge", bridge)
        results = field("results")
        provisional = field("provisional")
        executor = field("executor")
        // Boundary-vocal refinement is unrelated; do not let its native work run in this test.
        field<ExecutorService>("boundaryVocalExecutor").shutdownNow()
        field<ConcurrentHashMap<String, Uri>>("analysisUris")[id] = uri
    }

    @After fun tearDown() {
        if (::analyzer.isInitialized) {
            drain()
            analyzer.release()
        }
        AppSettings.karaokeEnabled.value = savedKaraoke
        listenTogetherState.value = savedPartyState
        unmockkAll()
        directory.deleteRecursively()
    }

    @Test fun restoredHeadTailWithScalarMapRequireFullRunsWholeTrackAndReportsFull() = runBlocking {
        val head = row(AnalysisLevel.HEAD_TAIL)
        results[id] = TrackAnalysisV3Mapper.fromV3(head)
        PhraseMaps.put(id, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(head)))
        assertTrue(
            "ensureFullAnalysis refused (entry karaoke=$entryKaraoke inParty=$entryInParty modelsReady=$entryModelsReady)",
            withTimeout(5_000) { analyzer.ensureFullAnalysis(id) }
        )
        drain()
        assertFullPromotion()
    }

    @Test fun provisionalFullWithScalarMapRequireFullRunsWholeTrackAndReportsFull() = runBlocking {
        results[id] = TrackAnalysisV3Mapper.fromV3(row())
        provisional.add(id)
        PhraseMaps.put(id, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row())))
        assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
        drain()
        assertFullPromotion()
    }

    @Test fun workerRechecksHeadTailBeforeTakingStructureOnlyReturn() = workerRecheck(headTail = true)
    @Test fun workerRechecksProvisionalBeforeTakingStructureOnlyReturn() = workerRecheck(headTail = false)

    private fun workerRecheck(headTail: Boolean) = runBlocking {
        results[id] = TrackAnalysisV3Mapper.fromV3(row())
        PhraseMaps.put(id, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row())))
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        executor.execute { started.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        try {
            // FULL at admission, but not a usable non-provisional FULL when the queued worker lands.
            assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
            if (headTail) results[id] = TrackAnalysisV3Mapper.fromV3(row(AnalysisLevel.HEAD_TAIL))
            else provisional.add(id)
        } finally { resume.countDown() }
        drain()
        assertFullPromotion()
    }

    @Test fun evictedCompleteEmptyDiskWitnessRehydratesWithoutAnyDecode() = runBlocking {
        val witness = StructurePassWitness(2, "source-hash", StructurePassOutcome.COMPLETE, 0, 120_000, 120_000)
        val stored = row().copy(contentHash = "", structure = SongStructureV3(structurePass = witness))
        val file = File(directory, "stored-v3.json")
        file.writeText(json.encodeToString(TrackAnalysisV3.serializer(), stored))
        val store = mockk<DjmixAnalysisStore>()
        every { store.getAnalysis(id, any(), any()) } answers {
            AnalysisLookupResult.Fresh(json.decodeFromString(TrackAnalysisV3.serializer(), file.readText()))
        }
        val bridge = TrackStoreBridge(
            mockk<Context>(), Executor { }, results, provisional, mutableSetOf(), {},
            contentHashForTrack = { "source-hash" }, storeProvider = { store },
            structureNeuralVersion = { "test-neural" },
        )
        setField("storeBridge", bridge)
        val scalar = TrackAnalysisV3Mapper.fromV3(stored)
        results[id] = scalar // Regular whole-track analysis already published this scalar.
        PhraseMaps.put(id, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(stored)))
        repeat(25) { n -> PhraseMaps.put("evict-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row().copy(trackId = "evict-$n")))) }
        assertNull(PhraseMaps.get(id))
        // Verify the stored V3 witness is usable before exercising the production worker request.
        assertTrue(bridge.restoreFromDjmixStore(id))
        assertEquals(witness, requireNotNull(PhraseMaps.get(id)).structurePass)
        repeat(25) { n -> PhraseMaps.put("evict-again-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row().copy(trackId = "evict-again-$n")))) }
        assertNull(PhraseMaps.get(id))

        repeat(2) { attempt ->
            if (attempt == 1) {
                // Rehydration is still needed if a previous optional pass recorded this key.
                field<ConcurrentHashMap<String, String>>("structureAttempts")[id] =
                    "$uri:${AutomixModels.availabilityGeneration.value}:source-v1"
                repeat(25) { n -> PhraseMaps.put("again-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row().copy(trackId = "again-$n")))) }
                assertNull(PhraseMaps.get(id))
            }
            assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
            drain()
            val map = requireNotNull(PhraseMaps.get(id))
            assertEquals(witness, map.structurePass)
            assertTrue(map.drops.isEmpty())
            assertTrue(map.builds.isEmpty())
            assertFalse(StructureRestorePolicy.needsEnrichment(map, 120_000))
            assertSame(scalar, results[id])
        }
        verify(atLeast = 1) { store.getAnalysis(id, any(), any()) }
        verify(exactly = 0) { pipeline.enrichRestoredStructure(any(), any(), any(), any()) }
        verify(exactly = 0) { pipeline.analyze(any(), any(), any(), any(), any()) }
    }

    @Test fun fullScalarMissingStoredPassStillUsesOnlyEnrichment() = runBlocking {
        results[id] = TrackAnalysisV3Mapper.fromV3(row())
        PhraseMaps.put(id, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row())))
        assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
        drain()
        verify(exactly = 1) { pipeline.enrichRestoredStructure(id, uri, any(), any()) }
        verify(exactly = 0) { pipeline.analyze(any(), any(), any(), any(), any()) }
    }

    @Test fun legacyFullScalarWithNoMapAnywhereRunsOnlyEnrichment() = runBlocking {
        // Legacy AnalysisStore restore: usable scalar FULL, no resident map and no V3 row.
        results[id] = TrackAnalysisV3Mapper.fromV3(row())
        repeat(25) { n -> PhraseMaps.put("legacy-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row().copy(trackId = "legacy-$n")))) }
        assertNull(PhraseMaps.get(id))
        assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
        drain()
        verify(exactly = 1) { pipeline.enrichRestoredStructure(id, uri, any(), any()) }
        verify(exactly = 0) { pipeline.analyze(any(), any(), any(), any(), any()) }
    }


    @Test fun unchangedRestoreMissDoesNotReclaimTheWorkerOnEveryRequest() = runBlocking {
        // A successful partial pass recorded its attempt, then its V3 write failed and the map was evicted.
        results[id] = TrackAnalysisV3Mapper.fromV3(row())
        field<ConcurrentHashMap<String, String>>("structureAttempts")[id] =
            "$uri:${AutomixModels.availabilityGeneration.value}:source-v1"
        repeat(25) { n -> PhraseMaps.put("miss-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row().copy(trackId = "miss-$n")))) }
        assertNull(PhraseMaps.get(id))
        repeat(12) {
            assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
            drain()
        }
        // One lookup finds nothing; the unchanged miss is then honoured, and no PCM work is invented.
        verify(exactly = 1) { bridge.restoreFromDjmixStore(id) }
        verify(exactly = 0) { pipeline.enrichRestoredStructure(any(), any(), any(), any()) }
        verify(exactly = 0) { pipeline.analyze(any(), any(), any(), any(), any()) }

        // A changed input invalidates the miss: exactly one more lookup, then quiet again.
        every { cache.analysisSourceVersion(uri) } returns "source-v2"
        repeat(3) { assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) }); drain() }
        verify(exactly = 2) { bridge.restoreFromDjmixStore(id) }

        // A pair change is an occurrence boundary and resets it too.
        analyzer.setForegroundPair(id, "other", "occurrence")
        repeat(3) { assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) }); drain() }
        verify(exactly = 3) { bridge.restoreFromDjmixStore(id) }
    }

    @Test fun restoreMissIsDroppedWhenTheStoreIsWritten() = runBlocking {
        results[id] = TrackAnalysisV3Mapper.fromV3(row())
        field<ConcurrentHashMap<String, String>>("structureAttempts")[id] =
            "$uri:${AutomixModels.availabilityGeneration.value}:source-v1"
        repeat(25) { n -> PhraseMaps.put("miss2-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row().copy(trackId = "miss2-$n")))) }
        repeat(3) { assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) }); drain() }
        verify(exactly = 1) { bridge.restoreFromDjmixStore(id) }
        // The analyzer's own store write may now supply the map the miss was missing.
        val persist = TrackAnalyzer::class.java.getDeclaredMethod("persistAnalysis", String::class.java, TrackAnalysis::class.java)
            .apply { isAccessible = true }
        persist.invoke(analyzer, id, results.getValue(id))
        repeat(3) { assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) }); drain() }
        verify(exactly = 2) { bridge.restoreFromDjmixStore(id) }
    }

    private fun assertFullPromotion() {
        assertEquals(TrackAnalysis.QUALITY_FULL, analyzer.analysisFor(id).quality)
        assertFalse(id in provisional)
        verify(exactly = 1) { pipeline.analyze(id, uri, 120.0, any(), any()) }
        verify(exactly = 0) { pipeline.enrichRestoredStructure(any(), any(), any(), any()) }
    }

    private fun row(level: AnalysisLevel = AnalysisLevel.FULL) = TrackAnalysisV3(
        trackId = id, contentHash = "source-hash", durationMs = 120_000, analysisLevel = level,
        bpm = 120.0, gridConfidence = .95f, beatsMs = (0L..119_500L step 500).toList(),
        downbeatsMs = (0L..118_000L step 2_000).toList(),
        modelVersions = mapOf(
            "nirovi" to AutomixModels.NIROVI.sha256,
            "structure_neural" to "test-neural",
            "craft" to CraftMeasure.VERSION,
        ),
    )

    private fun drain() { executor.submit {}.get(10, TimeUnit.SECONDS) }
    @Suppress("UNCHECKED_CAST") private fun <T> field(name: String): T =
        TrackAnalyzer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(analyzer) as T
    private fun setField(name: String, value: Any) {
        TrackAnalyzer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(analyzer, value)
    }
}
