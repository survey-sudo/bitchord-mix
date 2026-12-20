package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.PowerManager
import com.music.bitchord.djmix.core.analysis.BeatVerificationRequest
import com.music.bitchord.djmix.core.analysis.BeatVerificationResult
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.store.AnalysisLookupResult
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for vc167 cache consistency, section readiness, and spectrogram reuse. */
class Vc167CacheAndSectionsTest {

    private lateinit var directory: File

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { directory = it }

    @After
    fun tearDown() {
        unmockkAll()
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun fullLegacyAnalysis(trackId: String) = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = trackId,
        duration = 120.0,
        bpm = 120.0,
        beatInterval = 0.5,
        beatConfidence = 0.9,
        firstBeat = 0.5,
        downbeats = (0..59).map { it * 2.0 },
        energyCurve = listOf(EnergySample(0.0, 0.5), EnergySample(10.0, 0.7)),
        tailBeats = BeatSide(listOf(110.0, 110.5), listOf(110.0), 120.0, 0.9),
        quality = TrackAnalysis.QUALITY_FULL,
    )

    private fun remoteUri(value: String): Uri = mockk<Uri>().also { uri ->
        every { uri.scheme } returns "https"
        every { uri.authority } returns "example.test"
        every { uri.isOpaque } returns false
        every { uri.getQueryParameter(any()) } returns null
        every { uri.toString() } returns value
    }

    private fun v3Row(trackId: String, hash: String, models: Map<String, String>) = TrackAnalysisV3(
        trackId = trackId,
        contentHash = hash,
        durationMs = 120_000,
        analysisLevel = AnalysisLevel.FULL,
        bpm = 120.0,
        gridConfidence = 0.95f,
        beatsMs = (0L..119_500L step 500).toList(),
        downbeatsMs = (0L..118_000L step 2_000).toList(),
        modelVersions = models,
    )

    @Test
    fun vc165ToVc166NonMediaStoreUpgradeTrapRejectsLegacyJsonAndRunsWholeTrack() = runBlocking {
        val dir = tempDir("vc166-upgrade-trap")
        val id = "remote-vc165"
        val currentId = "remote-current-json"
        val uri = remoteUri("https://example.test/$id")
        val analysisStore = AnalysisStore { dir }

        // Write a legacy vc165 JSON entry (keyfix1 provenance, empty wholeTrackBeats).
        analysisStore.save(id, fullLegacyAnalysis(id))
        val legacyDir = File(dir, "smart_analysis")
        val vc165File = legacyDir.listFiles()!!.single { it.name.endsWith(".json") }
        val vc165Text = vc165File.readText()
            .replace("full-ort-1.31.0-cpu-vc168-craft1", "full-ort-1.31.0-cpu-keyfix1")
        assertTrue(vc165Text.contains("full-ort-1.31.0-cpu-keyfix1"))
        vc165File.writeText(vc165Text)

        // Write a matching-provenance JSON entry to prove restoreOnce rejects it whenever djmix.db is active.
        analysisStore.save(currentId, fullLegacyAnalysis(currentId))

        val realNirovi = AutomixModels.NIROVI
        val realSections = AutomixModels.SECTIONS
        mockkObject(AutomixModels)
        every { AutomixModels.NIROVI } returns realNirovi
        every { AutomixModels.SECTIONS } returns realSections
        every { AutomixModels.isReady() } returns true
        every { AutomixModels.verifiedPathOrNull(realSections) } returns "/tmp/sections_int8.ort"

        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns dir
        every { context.cacheDir } returns dir
        every { context.noBackupFilesDir } returns dir
        every { context.applicationContext } returns context

        val copy = AudioCache.Rendition("copy", 100, 100)
        val cache = mockk<AudioCache>(relaxed = true)
        every { cache.renditionsOf(uri) } returns listOf(copy)
        every { cache.analysisSourceVersion(uri) } returns "source-v1"

        val analyzer = TrackAnalyzer(context, cache)
        analyzerField<ExecutorService>(analyzer, "ioExecutor").shutdownNow()
        val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        setAnalyzerField(analyzer, "ioExecutor", ioExecutor)
        val executor = analyzerField<ExecutorService>(analyzer, "executor")
        val results = analyzerField<ConcurrentHashMap<String, TrackAnalysis>>(analyzer, "results")
        val provisional = analyzerField<MutableSet<String>>(analyzer, "provisional")
        val restoreAttempted = analyzerField<MutableSet<String>>(analyzer, "restoreAttempted")
        analyzerField<ExecutorService>(analyzer, "boundaryVocalExecutor").shutdownNow()

        try {
            val djmixStore = mockk<DjmixAnalysisStore>(relaxed = true)
            every { djmixStore.getAnalysis(any(), any(), any()) } returns
                AnalysisLookupResult.Stale("structure_neural mismatch")
            val bridge = TrackStoreBridge(
                context = context,
                ioExecutor = Executor { it.run() },
                results = results,
                provisional = provisional,
                restoreAttempted = restoreAttempted,
                onAnalysisUpdated = {},
                contentHashForTrack = { "source-hash" },
                storeProvider = { djmixStore },
                isRemoteTrack = { true },
                expectedDurationSec = { 120.0 },
                structureNeuralVersion = {
                    buildStructureNeuralVersion(AutomixModels.SECTIONS.sha256.take(8), null)
                },
            )
            setAnalyzerField(analyzer, "storeBridge", bridge)
            setAnalyzerField(analyzer, "npuStemBridge", mockk<NpuAndStemBridge>(relaxed = true))
            val head = mockk<HeadAnalyzer>(relaxed = true)
            every { head.availableRenditions(uri) } returns listOf(copy)
            setAnalyzerField(analyzer, "headAnalyzer", head)
            val pipeline = mockk<WholeTrackPipeline>(relaxed = true)
            val freshFull = TrackAnalysisV3Mapper.fromV3(
                v3Row(
                    id,
                    "source-hash",
                    mapOf(
                        "nirovi" to AutomixModels.NIROVI.sha256,
                        "structure_neural" to buildStructureNeuralVersion(AutomixModels.SECTIONS.sha256.take(8), null),
                    ),
                ),
            )
            every { pipeline.analyze(id, uri, 120.0, any(), any()) } returns WholeTrack(freshFull)
            setAnalyzerField(analyzer, "wholeTrackPipeline", pipeline)

            val uris = analyzerField<ConcurrentHashMap<String, Uri>>(analyzer, "analysisUris")
            uris[id] = uri
            uris[currentId] = remoteUri("https://example.test/$currentId")
            analyzerField<ConcurrentHashMap<String, Double>>(analyzer, "analysisDurations")[id] = 120.0

            val restoreOnce = TrackAnalyzer::class.java.getDeclaredMethod("restoreOnce", String::class.java)
                .apply { isAccessible = true }
            restoreOnce.invoke(analyzer, id)
            restoreOnce.invoke(analyzer, currentId)
            ioExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertNull("stale vc165 JSON must not revive when djmix.db is active", results[id])
            assertNull("legacy JSON must not revive even with current provenance when djmix.db is active", results[currentId])

            // Old vc165 JSON must also be deleted on direct AnalysisStore.load().
            assertNull(analysisStore.load(id))
            assertFalse("vc165 JSON file must be deleted on load", vc165File.exists())

            // Full analysis with sections_int8.ort runs cleanly instead of being bypassed.
            assertTrue(withTimeout(5_000) { analyzer.ensureFullAnalysis(id) })
            executor.submit {}.get(10, TimeUnit.SECONDS)
            verify(exactly = 1) { pipeline.analyze(id, uri, 120.0, any(), any()) }
            verify(exactly = 0) { pipeline.enrichRestoredStructure(any(), any(), any(), any()) }

            // When djmixStore == null, current-provenance legacy fallback remains intact.
            val nullDbBridge = TrackStoreBridge(
                context = context,
                ioExecutor = Executor { it.run() },
                results = results,
                provisional = provisional,
                restoreAttempted = restoreAttempted,
                onAnalysisUpdated = {},
                storeProvider = { null },
            )
            setAnalyzerField(analyzer, "storeBridge", nullDbBridge)
            restoreAttempted.remove(currentId)
            restoreOnce.invoke(analyzer, currentId)
            ioExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertNotNull("legacy JSON fallback must stay active when djmixStore == null", results[currentId])
        } finally {
            executor.submit {}.get(10, TimeUnit.SECONDS)
            ioExecutor.shutdownNow()
            analyzer.release()
        }
    }

    @Test
    fun structureNeuralTagOmitsSectionsWhenUnverifiedAndInvalidatesWhenAvailable() {
        val sectionsSha8 = AutomixModels.SECTIONS.sha256.take(8)
        val withoutSections = buildStructureNeuralVersion(null, null)
        val withSections = buildStructureNeuralVersion(sectionsSha8, null)
        val withSectionsAndTag = buildStructureNeuralVersion(sectionsSha8, "m1")

        assertEquals(AutomixV2Structure.NEURAL_VERSION, withoutSections)
        assertFalse(withoutSections.contains(sectionsSha8))
        assertEquals("${AutomixV2Structure.NEURAL_VERSION}:$sectionsSha8", withSections)
        assertEquals("${AutomixV2Structure.NEURAL_VERSION}:$sectionsSha8:m1", withSectionsAndTag)

        val stripped = stripSectionsVersion(
            mapOf("nirovi" to AutomixModels.NIROVI.sha256, "structure_neural" to withSectionsAndTag),
            sectionsSha8,
        )!!
        assertEquals("${AutomixV2Structure.NEURAL_VERSION}:m1", stripped["structure_neural"])
        assertEquals(AutomixModels.NIROVI.sha256, stripped["nirovi"])
        assertEquals(
            AutomixV2Structure.NEURAL_VERSION,
            stripSectionsVersion(mapOf("structure_neural" to withSections), sectionsSha8)!!["structure_neural"],
        )
        assertNull(stripSectionsVersion(null, sectionsSha8))

        val id = "sections-cache-tag"
        val hash = "hash-sections"
        var sectionsAvailable = false
        val rowWithoutSections = v3Row(
            id,
            hash,
            mapOf(
                "nirovi" to AutomixModels.NIROVI.sha256,
                "structure_neural" to withoutSections,
                "craft" to CraftMeasure.VERSION,
            ),
        )
        val store = mockk<DjmixAnalysisStore>(relaxed = true)
        every { store.getAnalysis(id, hash, any()) } returns AnalysisLookupResult.Fresh(rowWithoutSections)
        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = TrackStoreBridge(
            context = mockk<Context>(relaxed = true),
            ioExecutor = Executor { },
            results = results,
            provisional = mutableSetOf(),
            restoreAttempted = mutableSetOf(),
            onAnalysisUpdated = {},
            contentHashForTrack = { hash },
            storeProvider = { store },
            structureNeuralVersion = {
                buildStructureNeuralVersion(if (sectionsAvailable) sectionsSha8 else null, null)
            },
        )

        // While SECTIONS is absent, row stamped without SECTIONS is a cache hit.
        assertTrue(bridge.restoreFromDjmixStore(id))
        results.clear()

        // Once SECTIONS becomes available, row stamped without SECTIONS is stale and triggers re-analysis.
        sectionsAvailable = true
        assertFalse(bridge.restoreFromDjmixStore(id))
        assertTrue(results.isEmpty())

        // Once re-analysed and stamped WITH SECTIONS, cache hits again.
        val rowWithSections = v3Row(
            id,
            hash,
            mapOf(
                "nirovi" to AutomixModels.NIROVI.sha256,
                "structure_neural" to withSections,
                "craft" to CraftMeasure.VERSION,
            ),
        )
        every { store.getAnalysis(id, hash, any()) } returns AnalysisLookupResult.Fresh(rowWithSections)
        assertTrue(bridge.restoreFromDjmixStore(id))
    }

    @Test
    fun sectionModelOpenLogsWarningWhenPathFailsOrIsBlank() {
        val sinkField = AnalysisLog::class.java.getDeclaredField("sink").apply { isAccessible = true }
        val previousSink = sinkField.get(AnalysisLog)
        val warnings = mutableListOf<Pair<String, Throwable?>>()
        AnalysisLog.install { message, error -> warnings += message to error }
        try {
            val open = SectionModel::class.java.getDeclaredMethod("open").apply { isAccessible = true }
            val throwing = SectionModel(modelPath = { throw IllegalStateException("missing asset") })
            assertNull(open.invoke(throwing))
            assertEquals(1, warnings.size)
            assertTrue(warnings[0].first.contains("unavailable", ignoreCase = true))
            assertTrue(warnings[0].second is IllegalStateException)

            val blank = SectionModel(modelPath = { "   " })
            assertNull(open.invoke(blank))
            assertEquals(2, warnings.size)
            assertTrue(warnings[1].first.contains("blank", ignoreCase = true))
            assertNull(warnings[1].second)
        } finally {
            sinkField.set(AnalysisLog, previousSink)
        }
    }

    @Test
    fun enrichRestoredStructureUsesAudibleEndAndAllowsPrimingPadding() {
        val duration = 480.0
        val audibleEnd = 472.0
        val context = mockk<Context>(relaxed = true)
        every { context.getSystemService(PowerManager::class.java) } returns null
        val source = mockk<MediaDataSource>(relaxed = true)
        val uri = remoteUri("https://example.test/480s")
        val copy = AudioCopy("complete-480", null, open = { source })
        val sectionModel = mockk<SectionModel>()
        var capturedRate = -1
        var capturedEndMs = -1L
        every { sectionModel.analyze(any(), any(), any(), any(), any(), any()) } answers {
            capturedRate = secondArg()
            capturedEndMs = arg(5)
            null
        }
        val pipeline = WholeTrackPipeline(
            context, mockk<AudioCache>(), mockk<BeatTracker>(), mockk<VocalPresence>(), Any(), Any(),
            mutableSetOf(), mutableSetOf(), ConcurrentHashMap(), ConcurrentHashMap(),
            { false }, { false }, {}, { false }, { false }, { _, _, _, _, _, _ -> null },
            { 0L }, { _, _, _ -> copy },
            sectionModel = sectionModel,
        )
        val analysis = TrackAnalysis(
            trackId = "track-480",
            status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_FULL,
            duration = duration,
            contentEndTime = audibleEnd,
            bpm = 120.0,
            wholeTrackBeats = (0 until 960).map { it * 0.5 },
            downbeats = (0 until 240).map { it * 2.0 },
        )
        val oldEnabled = com.music.bitchord.playback.smart.structure.AutomixV2Structure.enabled
        com.music.bitchord.playback.smart.structure.AutomixV2Structure.enabled = true
        mockkObject(AudioDecoder)
        mockkObject(MelSpectrogram)
        every { AudioDecoder.decodeWholeTrackLegacy(source, any(), "track-480", any()) } answers {
            val rate = TrackFeatures.sampleRate
            // Simulate 0.25 s of codec priming padding above 480.0 s.
            Pcm(FloatArray((480.25 * rate).toInt()) { i ->
                if (i % (rate / 2).toInt() < 100) 0.5f else 0.01f
            }, rate) to 0.0
        }
        every { MelSpectrogram.resample(any(), any(), any()) } returns FloatArray(2048)
        try {
            val enriched = requireNotNull(pipeline.enrichRestoredStructure("track-480", uri, analysis) { false })
            assertEquals(MelSpectrogram.sampleRate.toInt(), capturedRate)
            assertEquals((audibleEnd * 1000.0).toLong(), capturedEndMs)
            assertTrue(
                "eligible track where sectionModel returned null must flag sectionsAttemptedAndMissed",
                enriched.sectionsAttemptedAndMissed,
            )
        } finally {
            unmockkObject(AudioDecoder)
            unmockkObject(MelSpectrogram)
            com.music.bitchord.playback.smart.structure.AutomixV2Structure.enabled = oldEnabled
        }
    }

    @Test
    fun measurePerceptionSkipsSectionModelAt11025Hz() {
        val sectionModel = mockk<SectionModel>()
        every { sectionModel.analyze(any(), any(), any(), any(), any(), any()) } returns null
        val replacedBeats = (0L until 120L).map { it * 500L }
        val replacedDowns = (0L until 30L).map { it * 2_000L }
        val pipeline = WholeTrackPipeline(
            mockk<Context>(relaxed = true), mockk<AudioCache>(), mockk<BeatTracker>(), mockk<VocalPresence>(),
            Any(), Any(), mutableSetOf(), mutableSetOf(), ConcurrentHashMap(), ConcurrentHashMap(),
            { false }, { false }, {}, { false }, { false }, { _, _, _, _, _, _ -> null },
            { 0L }, { _, _, _ -> null },
            verifyBeatGrid = { _, _, _ ->
                BeatVerificationResult(
                    trusted = true,
                    confidence = 0.9f,
                    adjustedBpm = 120.0,
                    adjustedBeatsMs = replacedBeats,
                    adjustedDownbeatsMs = replacedDowns,
                    note = "beat-this-replaced",
                )
            },
            sectionModel = sectionModel,
        )
        val method = WholeTrackPipeline::class.java.declaredMethods.single { it.name == "measurePerception" }
            .apply { isAccessible = true }
        val pcm11k = FloatArray(11_025 * 2)
        val sideBeats = (0 until 120).map { it * 0.5 }
        val downbeats = (0 until 30).map { it * 2.0 }

        // 8-10 min BeatThisGridVerifier-replaced track running at 11,025 Hz without modelPcm.
        method.invoke(
            pipeline, "long-track", pcm11k, 11_025, 540.0, 535.0, 120.0, 0.3, 4,
            emptyList<Double>(), sideBeats, downbeats, emptyList<Float>(), { false }, false, null,
        )
        verify(exactly = 0) { sectionModel.analyze(any(), any(), any(), any(), any(), any()) }

        // Same grid with modelPcm at 22,050 Hz must call sectionModel.analyze.
        val pcm22k = FloatArray(22_050 * 2)
        method.invoke(
            pipeline, "whole-track", pcm22k, 22_050, 120.0, 115.0, 120.0, 0.3, 4,
            sideBeats, emptyList<Double>(), downbeats, emptyList<Float>(), { false }, true, null,
        )
        verify(exactly = 1) { sectionModel.analyze(pcm22k, 22_050, any(), any(), 4, 115_000L) }
    }

    @Test
    fun beatThisGridVerifierReusesPrecomputedSpectrogramWithoutRecomputingMel() {
        val dir = tempDir("beat-verifier-spec")
        val model = File(dir, "beat_this_final0_q8.onnx").apply { writeBytes(byteArrayOf(1)) }
        val verifier = BeatThisGridVerifier(modelPath = { model.absolutePath })
        val request = BeatVerificationRequest(
            beatsMs = (0L..10_000L step 500L).toList(),
            downbeatsMs = (0L..10_000L step 2_000L).toList(),
            bpm = 120.0,
            beatsPerBar = 4,
            gridConfidence = 0.3f,
            pcmMono = FloatArray(22_050),
            sampleRate = 22_050,
        )
        val spectrogram = MelSpectrogram.Spectrogram(FloatArray(16 * 128), frames = 16, mels = 128)
        mockkObject(MelSpectrogram)
        every { MelSpectrogram.compute(any(), any()) } returns null
        every { MelSpectrogram.resample(any(), any(), any()) } returns null
        try {
            verifier.verify(request, spectrogram) { false }
            verify(exactly = 0) { MelSpectrogram.compute(any(), any()) }
            verify(exactly = 0) { MelSpectrogram.resample(any(), any(), any()) }

            verifier.verify(request, null) { false }
            verify(exactly = 1) { MelSpectrogram.compute(request.pcmMono, any()) }
        } finally {
            unmockkObject(MelSpectrogram)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> analyzerField(analyzer: TrackAnalyzer, name: String): T =
        TrackAnalyzer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(analyzer) as T

    private fun setAnalyzerField(analyzer: TrackAnalyzer, name: String, value: Any) {
        TrackAnalyzer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(analyzer, value)
    }
}
