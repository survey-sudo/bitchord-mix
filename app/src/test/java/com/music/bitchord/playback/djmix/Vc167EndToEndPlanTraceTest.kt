package com.music.bitchord.playback.djmix

import android.app.Application
import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructurePassOutcome
import com.music.bitchord.djmix.core.contracts.StructurePassWitness
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixMachine.EngineStep
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.playback.djmix.diagnostics.MixFlagSummary
import com.music.bitchord.playback.djmix.store.AnalysisLookupResult
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.store.DjmixDatabase
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import com.music.bitchord.playback.engine.Tape
import com.music.bitchord.playback.smart.AnalysisStore
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.CraftMeasure
import com.music.bitchord.playback.smart.PhraseMaps
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalysisProvenance
import com.music.bitchord.playback.smart.buildStructureNeuralVersion
import com.music.bitchord.playback.smart.choreo.DjLevel as RuntimeLevel
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

/**
 * End-to-end vc167 provenance trace:
 * versioned cache/store state -> immutable [TransitionPlanV1] -> [EngineMixReceipt] -> [MixFlagSummary].
 *
 * Covers FRESH, RESTORED, STALE, PARTIAL, FALLBACK, and THERMAL_DEFERRED paths without
 * requiring on-device decoding or ORT inference.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class Vc167EndToEndPlanTraceTest {

    private lateinit var tempDir: File
    private lateinit var db: DjmixDatabase
    private lateinit var store: DjmixAnalysisStore
    private lateinit var sectionsSha8: String
    private lateinit var neuralVersion: String
    private lateinit var currentModels: Map<String, String>

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vc167-e2e-trace").toFile()
        db = DjmixDatabase(RuntimeEnvironment.getApplication())
        store = DjmixAnalysisStore(db)
        sectionsSha8 = AutomixModels.SECTIONS.sha256.take(8)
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

    private fun noopDeckAdapter(): MixDeckAdapter = Proxy.newProxyInstance(
        MixDeckAdapter::class.java.classLoader,
        arrayOf(MixDeckAdapter::class.java),
    ) { _, method, _ ->
        when (method.returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            else -> null
        }
    } as MixDeckAdapter

    private fun seedFullV3(
        trackId: String,
        contentHash: String,
        models: Map<String, String>,
        bpm: Double = 120.0,
        durationMs: Long = 120_000L,
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).roundToLong()
        val barMs = beatMs * 4L
        val beats = (0L until durationMs step beatMs).toList()
        val downbeats = (0L until durationMs step barMs).toList()
        val phrases = (0L until durationMs step barMs * 8L).mapIndexed { idx, t ->
            PhraseBoundaryV3(t, idx * 8, confidence = 0.9f)
        }
        val sections = listOf(
            StructureSectionV3(
                startMs = 0L, endMs = 32_000L, startBar = 0, endBar = 16,
                type = SectionType.INTRO, confidence = 0.9f, energy = 0.45f, vocal = 0.05f, lufs = -14f,
            ),
            StructureSectionV3(
                startMs = 32_000L, endMs = 80_000L, startBar = 16, endBar = 40,
                type = SectionType.CHORUS, confidence = 0.95f, energy = 0.8f, vocal = 0.08f, lufs = -10f,
            ),
            StructureSectionV3(
                startMs = 80_000L, endMs = durationMs, startBar = 40, endBar = downbeats.size,
                type = SectionType.OUTRO, confidence = 0.92f, energy = 0.4f, vocal = 0.05f, lufs = -13f,
            ),
        )
        return TrackAnalysisV3(
            schema = 3,
            trackId = trackId,
            contentHash = contentHash,
            durationMs = durationMs,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            gridConfidence = 0.95f,
            beatsMs = beats,
            downbeatsMs = downbeats,
            keyCamelot = "8A",
            keyConfidence = 0.9f,
            integratedLufs = -12f,
            loudSectionP90Lufs = -10f,
            energyCurve = List(60) { 0.5f },
            vocalPresence50fps = List((durationMs / 20L).toInt()) { 0.05f },
            structure = SongStructureV3(
                sections = sections,
                phrases = phrases,
                phraseLenBars = 8,
                phraseAnchorBar = 0,
                phraseConfidence = 0.92f,
                labelConfidence = 0.9f,
                barGridMs = downbeats,
                structurePass = StructurePassWitness(
                    algorithmVersion = AutomixV2Structure.VERSION,
                    inputFingerprint = contentHash,
                    outcome = StructurePassOutcome.COMPLETE,
                    coveredStartMs = 0L,
                    coveredEndMs = durationMs,
                    sourceDurationMs = durationMs,
                ),
            ),
            silentIntroEndMs = 0L,
            audibleEndMs = durationMs,
            modelVersions = models,
            beatsPerBar = 4,
            beatsWholeTrack = true,
        )
    }

    private fun newBridge(
        results: ConcurrentHashMap<String, TrackAnalysis>,
        hashes: Map<String, String>,
        updates: MutableList<String> = mutableListOf(),
    ): TrackStoreBridge = TrackStoreBridge(
        context = RuntimeEnvironment.getApplication(),
        ioExecutor = Executor { it.run() },
        results = results,
        provisional = mutableSetOf(),
        restoreAttempted = mutableSetOf(),
        onAnalysisUpdated = { updates += it },
        contentHashForTrack = { hashes[it] },
        storeProvider = { store },
        structureNeuralVersion = { neuralVersion },
    )

    private fun evictPhraseMaps(vararg ids: String) {
        val dummy = seedFullV3("evict-dummy", "evict-hash", currentModels)
        val map = requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(dummy))
        repeat(28) { idx -> PhraseMaps.put("vc167-evict-$idx", map) }
        for (id in ids) assertNull("PhraseMaps must be evicted for $id", PhraseMaps.get(id))
    }

    private fun requireOkPlan(verdict: MixVerdict): TransitionPlanV1 = when (verdict) {
        is MixVerdict.Planned -> verdict.plan
        is MixVerdict.Floor -> verdict.plan ?: error("Floor has no plan: ${verdict.detail}")
        is MixVerdict.AbstainGapless -> error("Expected a plan, abstained ${verdict.reason}: ${verdict.detail}")
        is MixVerdict.ThermalDeferred -> error("Expected a plan, thermally deferred ${verdict.reason}: ${verdict.detail}")
    }

    private fun partialHeadOutgoing(id: String) = TrackAnalysisV3(
        trackId = id,
        durationMs = 177_598L,
        analysisLevel = AnalysisLevel.HEAD_TAIL,
        bpm = 69.36416184971083,
        gridConfidence = 0.94592583f,
        beatsMs = List(27) { (440 + it * 60_000.0 / 69.36416184971083).roundToLong() },
        downbeatsMs = List(7) { (440 + it * 240_000.0 / 69.36416184971083).roundToLong() },
        structure = SongStructureV3(
            sections = listOf(
                StructureSectionV3(0L, 8_000L, startBar = 0, endBar = 2, type = SectionType.INTRO),
                StructureSectionV3(8_000L, 24_000L, startBar = 2, endBar = 7, type = SectionType.VERSE),
                StructureSectionV3(153_000L, 177_598L, startBar = 44, endBar = 51, type = SectionType.OUTRO),
            ),
        ),
    )

    private fun fullIncomingForPartial(id: String) = TrackAnalysisV3(
        trackId = id,
        durationMs = 152_683L,
        analysisLevel = AnalysisLevel.FULL,
        bpm = 150.34090909090847,
        gridConfidence = 0.9336314f,
        beatsMs = List(338) { (9_400 + it * 60_000.0 / 150.34090909090847).roundToLong() },
        downbeatsMs = List(85) { (9_400 + it * 240_000.0 / 150.34090909090847).roundToLong() },
        silentIntroEndMs = 9_400L,
        structure = SongStructureV3(
            sections = List(24) { i ->
                StructureSectionV3(
                    startMs = i * 6_000L,
                    endMs = minOf(152_683L, (i + 1) * 6_000L),
                    type = if (i < 3) SectionType.INTRO else SectionType.VERSE,
                )
            },
            phrases = List(30) { PhraseBoundaryV3((9_400 + it * 2 * 240_000.0 / 150.34090909090847).roundToLong(), it * 2) },
        ),
    )

    @Test
    fun boundedRestoreRequiresBothEdgesAndCurrentEdgeModels() {
        val models = currentModels - setOf("structure_neural", "structure_v2", "craft")
        for (mode in listOf("both", "head", "stale")) {
            val id = "bounded-$mode"
            val hash = "hash-$mode"
            val versions = when (mode) {
                "stale" -> models + ("syvenu" to "old")
                "head" -> currentModels // an ordinary opening is judged by every model, or it is merely stale
                else -> models
            }
            val provenance = TrackAnalysisProvenance.producerCaptured(hash, versions, schemaVersion = 3)
                .copy(boundedHeadTail = mode != "head")
            val row = seedFullV3(id, hash, models, durationMs = 900_000L).copy(
                analysisLevel = AnalysisLevel.HEAD_TAIL,
                beatsWholeTrack = false,
                beatsMs = listOf(0L, 500L, 1000L) + if (mode == "head") emptyList() else listOf(899000L, 899500L),
                modelVersions = provenance.toModelVersions(),
            )
            assertTrue(store.putAnalysis(row, createdAtMs = 1_700_000_000_000L))
            val results = ConcurrentHashMap<String, TrackAnalysis>()
            val bridge = newBridge(results, mapOf(id to hash))
            assertEquals(mode, mode == "both", bridge.restoreFromDjmixStore(id))
            if (mode == "both") assertEquals(TrackAnalysis.QUALITY_HEAD, results[id]?.quality)
            // An opening comes back to be finished; a row of another model does not come back at all.
            assertEquals(mode, mode != "stale", results.containsKey(id))
            assertEquals(mode, mode == "both", results[id]?.isComplete == true)
        }
    }

    @Test
    fun freshAndRestoredProduceIdenticalImmutablePlanAndReceiptTrace() = runBlocking {
        val outId = "vc167-e2e-out"
        val inId = "vc167-e2e-in"
        val outHash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(outId, "file:/music/out.flac:1000:1"))
        val inHash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(inId, "file:/music/in.flac:2000:2"))
        val hashes = mapOf(outId to outHash, inId to inHash)

        // ---- 1. FRESH: producer-stamped analysis -> djmix.db -> TransitionPlanV1 -> EngineMixReceipt -> MixFlagSummary
        val seedOut = seedFullV3(outId, outHash, currentModels)
        val seedIn = seedFullV3(inId, inHash, currentModels)
        val freshOut = TrackAnalysisV3Mapper.fromV3(seedOut).copy(
            provenance = TrackAnalysisProvenance.producerCaptured(outHash, currentModels, schemaVersion = 3),
        )
        val freshIn = TrackAnalysisV3Mapper.fromV3(seedIn).copy(
            provenance = TrackAnalysisProvenance.producerCaptured(inHash, currentModels, schemaVersion = 3),
        )
        PhraseMaps.put(outId, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(seedOut)))
        PhraseMaps.put(inId, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(seedIn)))

        val freshResults = ConcurrentHashMap<String, TrackAnalysis>().apply {
            put(outId, freshOut)
            put(inId, freshIn)
        }
        val freshBridge = newBridge(freshResults, hashes)
        assertEquals(currentModels, freshBridge.currentModelVersions())
        freshBridge.persistToDjmixStore(outId, freshOut)
        freshBridge.persistToDjmixStore(inId, freshIn)

        val freshOutV3 = TrackAnalysisV3Mapper.toV3(outId, freshOut, PhraseMaps.get(outId))
        val freshInV3 = TrackAnalysisV3Mapper.toV3(inId, freshIn, PhraseMaps.get(inId))
        assertEquals(outHash, freshOutV3.contentHash)
        assertEquals(inHash, freshInV3.contentHash)
        assertEquals(currentModels, TrackAnalysisProvenance.declaredModels(freshOutV3.modelVersions))
        assertEquals(currentModels, TrackAnalysisProvenance.declaredModels(freshInV3.modelVersions))

        val freshGeneration = 41L
        val freshPlan = requireOkPlan(
            PairPlanner.plan(
                PlannerRequest(
                    generation = freshGeneration,
                    outTrack = freshOutV3,
                    inTrack = freshInV3,
                    outTitle = "Alpha",
                    inTitle = "Beta",
                    djLevel = DjLevel.CLUB,
                    positionMs = 0L,
                ),
            ),
        )
        val freshPlanSnapshot = freshPlan.copy()
        assertEquals(freshGeneration, freshPlan.generation)
        assertEquals(outId, freshPlan.outTrackId)
        assertEquals(inId, freshPlan.inTrackId)

        val originFrame = freshPlan.frozenExitMs * 48L
        val firstInFrame = originFrame + 480L
        val takeoverFrame = originFrame + (freshPlan.overlapDurationMs * 24L)
        val heardTakeoverFrame = takeoverFrame + 96L
        val handoverFrame = firstInFrame + (freshPlan.overlapDurationMs * 48L)
        val doneReceipt = EngineMixReceipt(
            planId = freshPlan.planId,
            generation = freshPlan.generation,
            outcome = "DONE",
            safetyNet = false,
            originFrame = originFrame,
            firstInFrame = firstInFrame,
            takeoverFrame = takeoverFrame,
            handoverFrame = handoverFrame,
            heardTakeoverFrame = heardTakeoverFrame,
            plannedOverlapMs = freshPlan.overlapDurationMs,
        )

        val freshRecords = CopyOnWriteArrayList<TerminalTransitionRecord>()
        val freshExecutor = MixExecutor(
            deckAdapter = noopDeckAdapter(),
            clockMs = { 1_700_000_010_000L },
            transitionRecorder = { rec ->
                freshRecords += rec
                freshRecords.size.toLong()
            },
        )
        freshExecutor.recordEngineMix(freshPlan, outcome = "DONE", receipt = doneReceipt)
        freshExecutor.close()
        freshExecutor.awaitClosed()

        assertEquals(doneReceipt, freshExecutor.heardReceiptFor(freshPlan.planId, freshPlan.generation))
        assertEquals(1, freshRecords.size)
        assertEquals(freshPlan.planId, freshRecords[0].planId)
        val freshTimings = Json.parseToJsonElement(freshRecords[0].timingsJson).jsonObject
        assertEquals(freshGeneration, freshTimings.getValue("generation").jsonPrimitive.long)
        val freshHeard = freshTimings.getValue("heardReceipt").jsonObject
        assertEquals(freshPlan.planId, freshHeard.getValue("planId").jsonPrimitive.content)
        assertEquals(freshGeneration, freshHeard.getValue("generation").jsonPrimitive.long)
        assertEquals("DONE", freshHeard.getValue("outcome").jsonPrimitive.content)
        assertFalse(freshHeard.getValue("safetyNet").jsonPrimitive.boolean)
        assertEquals(heardTakeoverFrame, freshHeard.getValue("heardTakeoverFrame").jsonPrimitive.long)
        assertEquals(freshPlan.overlapDurationMs, freshHeard.getValue("actualHeardOverlapMs").jsonPrimitive.long)

        val freshSummary = MixFlagSummary.build(
            MixFlagSummary.Input(
                appVersion = "vc167-test",
                createdAtMs = 1_700_000_020_000L,
                plan = freshPlan,
                script = null,
                outAnalysis = freshOutV3,
                inAnalysis = freshInV3,
                heardReceipt = doneReceipt,
            ),
        )
        assertTrue(freshSummary, freshSummary.contains("plan ${freshPlan.planId} (gen ${freshPlan.generation})"))
        assertTrue(freshSummary, freshSummary.contains("EXECUTION route=ENGINE (DONE)"))
        assertTrue(
            freshSummary,
            freshSummary.contains(
                "heard: outcome=DONE safetyNet=false origin=$originFrame firstIn=$firstInFrame " +
                    "takeover=$takeoverFrame heardTakeover=$heardTakeoverFrame handover=$handoverFrame " +
                    "overlap=${freshPlan.overlapDurationMs}ms (planned ${freshPlan.overlapDurationMs}ms, delta +0ms)",
            ),
        )
        assertEquals("FRESH plan must remain immutable after receipt & summary", freshPlanSnapshot, freshPlan)

        // ---- 2. RESTORED: warm djmix.db hit with cleared memory & evicted PhraseMaps
        val directOut = store.getAnalysis(outId, outHash, emptyMap())
        val directIn = store.getAnalysis(inId, inHash, emptyMap())
        assertTrue("Expected Fresh lookup for out track, got $directOut", directOut is AnalysisLookupResult.Fresh)
        assertTrue("Expected Fresh lookup for in track, got $directIn", directIn is AnalysisLookupResult.Fresh)
        assertEquals(currentModels, TrackAnalysisProvenance.declaredModels((directOut as AnalysisLookupResult.Fresh).analysis.modelVersions))
        assertEquals(currentModels, TrackAnalysisProvenance.declaredModels((directIn as AnalysisLookupResult.Fresh).analysis.modelVersions))

        evictPhraseMaps(outId, inId)
        val restoredResults = ConcurrentHashMap<String, TrackAnalysis>()
        val restoredUpdates = mutableListOf<String>()
        val restoredBridge = newBridge(restoredResults, hashes, restoredUpdates)
        assertTrue(restoredBridge.restoreFromDjmixStore(outId))
        assertTrue(restoredBridge.restoreFromDjmixStore(inId))
        assertEquals(listOf(outId, inId), restoredUpdates)

        val restoredOut = requireNotNull(restoredResults[outId])
        val restoredIn = requireNotNull(restoredResults[inId])
        assertEquals(outHash, restoredOut.provenance?.sourceHash)
        assertEquals(inHash, restoredIn.provenance?.sourceHash)
        assertEquals("matching_declared_hash_unverified", restoredOut.provenance?.hashCompatibility)
        assertEquals("matching_declared_hash_unverified", restoredIn.provenance?.hashCompatibility)
        assertEquals(currentModels, restoredOut.provenance?.declaredModelVersions)
        assertEquals(currentModels, restoredIn.provenance?.declaredModelVersions)

        val restoredOutV3 = TrackAnalysisV3Mapper.toV3(outId, restoredOut, PhraseMaps.get(outId))
        val restoredInV3 = TrackAnalysisV3Mapper.toV3(inId, restoredIn, PhraseMaps.get(inId))
        val restoredPlan = requireOkPlan(
            PairPlanner.plan(
                PlannerRequest(
                    generation = freshGeneration,
                    outTrack = restoredOutV3,
                    inTrack = restoredInV3,
                    outTitle = "Alpha",
                    inTitle = "Beta",
                    djLevel = DjLevel.CLUB,
                    positionMs = 0L,
                ),
            ),
        )
        assertEquals(freshPlan.planId, restoredPlan.planId)
        assertEquals(freshPlan.generation, restoredPlan.generation)
        assertEquals(freshPlan.outTrackId, restoredPlan.outTrackId)
        assertEquals(freshPlan.inTrackId, restoredPlan.inTrackId)
        assertEquals(freshPlan.recipeId, restoredPlan.recipeId)
        assertEquals(freshPlan.frozenExitMs, restoredPlan.frozenExitMs)
        assertEquals(freshPlan.frozenEntryMs, restoredPlan.frozenEntryMs)
        assertEquals(freshPlan.swapDownbeatMs, restoredPlan.swapDownbeatMs)
        assertEquals(freshPlan.overlapDurationMs, restoredPlan.overlapDurationMs)

        val restoredRecords = CopyOnWriteArrayList<TerminalTransitionRecord>()
        val restoredExecutor = MixExecutor(
            deckAdapter = noopDeckAdapter(),
            clockMs = { 1_700_000_010_000L },
            transitionRecorder = { rec ->
                restoredRecords += rec
                restoredRecords.size.toLong()
            },
        )
        restoredExecutor.recordEngineMix(restoredPlan, outcome = "DONE", receipt = doneReceipt)
        restoredExecutor.close()
        restoredExecutor.awaitClosed()

        assertEquals(freshRecords[0].planId, restoredRecords[0].planId)
        assertEquals(freshRecords[0].timingsJson, restoredRecords[0].timingsJson)
        val restoredSummary = MixFlagSummary.build(
            MixFlagSummary.Input(
                appVersion = "vc167-test",
                createdAtMs = 1_700_000_020_000L,
                plan = restoredPlan,
                script = null,
                outAnalysis = restoredOutV3,
                inAnalysis = restoredInV3,
                heardReceipt = doneReceipt,
            ),
        )
        assertTrue(restoredSummary, restoredSummary.contains("plan ${freshPlan.planId} (gen ${freshPlan.generation})"))
        assertTrue(restoredSummary, restoredSummary.contains("EXECUTION route=ENGINE (DONE)"))
        assertEquals("RESTORED plan must remain immutable", restoredPlan.copy(), restoredPlan)
    }

    @Test
    fun staleLegacyJsonAndMismatchedStructureNeuralAreRejectedAndNeverLeakIntoPlans() {
        // (a) Pre-vc166 AnalysisStore JSON (full-ort-1.31.0-cpu-keyfix1) must be discarded & deleted.
        val legacyId = "vc167-stale-legacy-json"
        val analysisStore = AnalysisStore { tempDir }
        val legacyAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = legacyId,
            duration = 120.0,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.92,
            firstBeat = 0.5,
            downbeats = (0..59).map { it * 2.0 },
            quality = TrackAnalysis.QUALITY_FULL,
        )
        analysisStore.save(legacyId, legacyAnalysis)
        val legacyDir = File(tempDir, "smart_analysis")
        val legacyFile = legacyDir.listFiles()!!.single { it.name.endsWith(".json") }
        val downgraded = legacyFile.readText()
            .replace("full-ort-1.31.0-cpu-vc173-craft2", "full-ort-1.31.0-cpu-keyfix1")
        assertTrue("Fixture must carry pre-vc166 provenance", downgraded.contains("full-ort-1.31.0-cpu-keyfix1"))
        legacyFile.writeText(downgraded)

        assertNull("Pre-vc166 AnalysisStore JSON must be rejected", analysisStore.load(legacyId))
        assertFalse("Pre-vc166 JSON file must be deleted on rejection", legacyFile.exists())

        // (b) Stale structure_neural mismatch in djmix.db must be rejected by both store and bridge.
        val staleDbId = "vc167-stale-neural-db"
        val staleHash = requireNotNull(TrackStoreBridge.contentHashFromFingerprint(staleDbId, "file:/music/stale.flac:1:1"))
        val staleModels = currentModels + ("structure_neural" to "${AutomixV2Structure.NEURAL_VERSION}:deadbeef")
        val staleRow = seedFullV3(staleDbId, staleHash, staleModels)
        assertTrue(store.putAnalysis(staleRow, createdAtMs = 1_700_000_000_000L))

        val lookup = store.getAnalysis(staleDbId, staleHash, currentModels)
        assertTrue("Expected Stale lookup, got $lookup", lookup is AnalysisLookupResult.Stale)
        assertTrue(
            "Expected structure_neural reason, got ${(lookup as AnalysisLookupResult.Stale).reason}",
            lookup.reason.contains("structure_neural"),
        )

        evictPhraseMaps(staleDbId)
        val results = ConcurrentHashMap<String, TrackAnalysis>()
        val bridge = newBridge(results, mapOf(staleDbId to staleHash))
        assertFalse("Bridge must reject stale structure_neural row", bridge.restoreFromDjmixStore(staleDbId))
        assertNull("Stale row must not leak into results", results[staleDbId])
        assertNull("Stale row must not leak into PhraseMaps", PhraseMaps.get(staleDbId))

        // (c) Discarded analysis (AnalysisLevel.NONE) must refuse planning rather than inventing a plan.
        val emptyOut = TrackAnalysisV3(trackId = staleDbId, durationMs = 120_000L, analysisLevel = AnalysisLevel.NONE)
        val validIn = seedFullV3("vc167-valid-in", "valid-hash", currentModels)
        val refused = PairPlanner.plan(
            PlannerRequest(
                generation = 55L,
                outTrack = emptyOut,
                inTrack = validIn,
                djLevel = DjLevel.CLUB,
                positionMs = 0L,
            ),
        )
        assertTrue("Discarded analysis must return AbstainGapless, got $refused", refused is MixVerdict.AbstainGapless)
        assertEquals(RefusalReason.WAITING_ON_ANALYSIS, (refused as MixVerdict.AbstainGapless).reason)
    }

    @Test
    fun partialFallbackAndThermalDeferralNeverForgeDonePlannedReceipt() = runBlocking {
        // (a) PARTIAL (HEAD_TAIL) degrades strictly to a dry floor, never a stem move.
        val partialOut = partialHeadOutgoing("vc167-partial-out")
        val partialIn = fullIncomingForPartial("vc167-partial-in")
        val partialPlan = requireOkPlan(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 60L,
                    outTrack = partialOut,
                    inTrack = partialIn,
                    djLevel = DjLevel.CLUB,
                    mixEnergy = 55,
                    positionMs = 33_550L,
                    preferNoStemVariant = false,
                    stemsExpected = true,
                ),
            ),
        )
        assertTrue("HEAD_TAIL track must produce dry floor plan", partialPlan.isFloor)
        assertTrue("HEAD_TAIL floor must not require stems", partialPlan.requiredStems.isEmpty())

        // (b) Explicit FALLBACK receipt is persisted & rendered as FALLBACK, never DONE.
        val fallbackPlan = TransitionPlanV1(
            planId = "fallback-61",
            generation = 61L,
            outTrackId = partialOut.trackId,
            inTrackId = partialIn.trackId,
            outTitle = "Partial A",
            inTitle = "Full B",
            djLevel = DjLevel.SUBTLE,
            geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 150_000L,
            frozenEntryMs = 0L,
            swapDownbeatMs = 154_000L,
            overlapDurationMs = 8_000L,
            barDurationMs = 2_000L,
            recipeId = "FALLBACK_FADE",
            recipeName = "Safety-net crossfade",
            isLastResort = true,
        )
        val fallbackReceipt = EngineMixReceipt(
            planId = fallbackPlan.planId,
            generation = fallbackPlan.generation,
            outcome = "FALLBACK",
            safetyNet = true,
            originFrame = 7_200_000L,
            firstInFrame = 7_200_000L,
            takeoverFrame = 7_392_000L,
            handoverFrame = 7_536_000L,
            heardTakeoverFrame = null,
            plannedOverlapMs = 8_000L,
        )
        val records = CopyOnWriteArrayList<TerminalTransitionRecord>()
        val executor = MixExecutor(
            deckAdapter = noopDeckAdapter(),
            clockMs = { 1_700_000_050_000L },
            transitionRecorder = { rec ->
                records += rec
                records.size.toLong()
            },
        )
        executor.recordEngineMix(fallbackPlan, outcome = "FALLBACK", receipt = fallbackReceipt)

        val fallbackSummary = MixFlagSummary.build(
            MixFlagSummary.Input(
                appVersion = "vc167-test",
                createdAtMs = 1_700_000_060_000L,
                plan = fallbackPlan,
                script = null,
                outAnalysis = partialOut,
                inAnalysis = partialIn,
                heardReceipt = fallbackReceipt,
            ),
        )
        assertTrue(fallbackSummary, fallbackSummary.contains("EXECUTION route=ENGINE (FALLBACK)"))
        assertTrue(fallbackSummary, fallbackSummary.contains("heard: outcome=FALLBACK safetyNet=true"))
        assertFalse(fallbackSummary, fallbackSummary.contains("route=ENGINE (DONE)"))
        assertFalse(fallbackSummary, fallbackSummary.contains("outcome=DONE"))

        // (c) THERMAL_DEFERRED refuses before planning/decoding/stems and records no DONE receipt.
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val planCalls = AtomicInteger(0)
        val decodeCalls = AtomicInteger(0)
        val stemCalls = AtomicInteger(0)
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it, status = TrackAnalysis.STATUS_READY) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { _, _ -> null },
            planSelector = TransitionPlanSelector {
                planCalls.incrementAndGet()
                error("Thermally deferred session must never plan")
            },
            decodeRegion = { _, _, _, _ ->
                decodeCalls.incrementAndGet()
                error("Thermally deferred session must never decode")
            },
            separateStems = { _, _, _, _, _, _ ->
                stemCalls.incrementAndGet()
                error("Thermally deferred session must never separate stems")
            },
            thermalStatus = { PowerManager.THERMAL_STATUS_SEVERE },
            mainDispatcher = dispatcher,
        )
        val deferredGeneration = 62L
        val deferredPlanId = "deferred-62"
        var refusal: String? = null
        try {
            val session = preparer.engineSession(
                request = PrepRequest(
                    outTrack = PrepTrack("vc167-therm-a", 180.0),
                    inTrack = PrepTrack("vc167-therm-b", 180.0),
                    djLevel = RuntimeLevel.CLUB,
                    positionSec = 10.0,
                    sampleRate = 48_000,
                    machineGeneration = deferredGeneration,
                ),
                a = Tape(id = "vc167-therm-a", path = "/unused/a.pcm", asset = "asset-a", frames = 180L * 48_000L),
                b = Tape(id = "vc167-therm-b", path = "/unused/b.pcm", asset = "asset-b", frames = 180L * 48_000L),
                previous = null,
                step = EngineStep.UPGRADE,
                anchor = null,
                selected = { error("Thermally deferred session must not select a plan") },
                aborted = { false },
                refused = { refusal = it },
            )
            assertNull(session)
            assertEquals(PairPreparer.THERMAL_DEFERRED_REASON, refusal)
            assertEquals(0, planCalls.get())
            assertEquals(0, decodeCalls.get())
            assertEquals(0, stemCalls.get())
        } finally {
            preparer.release()
            scope.cancel()
        }

        executor.close()
        executor.awaitClosed()

        assertEquals(1, records.size)
        val fbJson = Json.parseToJsonElement(records[0].timingsJson).jsonObject
        assertEquals("FALLBACK", fbJson.getValue("heardReceipt").jsonObject.getValue("outcome").jsonPrimitive.content)
        assertTrue(fbJson.getValue("heardReceipt").jsonObject.getValue("safetyNet").jsonPrimitive.boolean)
        assertNull("THERMAL_DEFERRED must never forge a DONE receipt", executor.heardReceiptFor(deferredPlanId, deferredGeneration))
        assertTrue(
            "No terminal record may claim DONE for deferred generation",
            records.none { it.planId == deferredPlanId || it.outcome == "DONE" },
        )
    }
}
