package com.music.bitchord.playback.djmix.store

import android.content.Context
import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.playback.smart.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

/** Map-only restore: source safety (RECHECK #1) and legacy completed witnesses (RECHECK #2). */
class TrackStoreBridgeStructureRestoreTest {
    private val hashA = "hash-a"
    private val hashB = "hash-b"

    private fun witness(fingerprint: String) =
        StructurePassWitness(2, fingerprint, StructurePassOutcome.COMPLETE, 0, 120_000, 120_000)

    private fun row(id: String, hash: String, bpm: Double, models: Map<String, String>) = TrackAnalysisV3(
        trackId = id, contentHash = hash, durationMs = 120_000, analysisLevel = AnalysisLevel.FULL,
        bpm = bpm, gridConfidence = .95f, beatsMs = (0L..119_500L step 500).toList(),
        downbeatsMs = (0L..118_000L step 2_000).toList(), modelVersions = models,
        structure = SongStructureV3(structurePass = witness(hash)),
    )

    private val currentModels get() = mapOf(
        "nirovi" to AutomixModels.NIROVI.sha256, "structure_neural" to "test-neural",
        "craft" to CraftMeasure.VERSION)

    private fun scalar(row: TrackAnalysisV3, sourceHash: String?) = TrackAnalysisV3Mapper.fromV3(row).copy(
        provenance = TrackAnalysisProvenance(
            sourceHash = sourceHash, sourceHashRole = AnalysisSourceHashRole.SOURCE_METADATA_FINGERPRINT))

    private fun bridge(
        store: DjmixAnalysisStore, results: ConcurrentHashMap<String, TrackAnalysis>,
        expectedHash: String?, updates: MutableList<String> = mutableListOf(),
    ) = TrackStoreBridge(
        mockk<Context>(), Executor { }, results, mutableSetOf(), mutableSetOf(), { updates.add(it) },
        contentHashForTrack = { expectedHash }, storeProvider = { store },
        structureNeuralVersion = { "test-neural" },
    )

    private fun evict(id: String) {
        repeat(25) { n -> PhraseMaps.put("evict-$id-$n", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(
            row("evict-$id-$n", "x", 120.0, emptyMap())))) }
        assertNull(PhraseMaps.get(id))
    }

    @Test fun mapOnlyRestoreRefusesUnpinnedFallbackFromAnotherRendition() {
        val id = "mismatch-track"
        val resident = scalar(row(id, hashA, 120.0, currentModels), hashA)
        val results = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, resident) }
        val store = mockk<DjmixAnalysisStore>()
        every { store.getAnalysis(id, hashA, any()) } returns AnalysisLookupResult.Missing
        every { store.getAnalysis(id, null, any()) } returns
            AnalysisLookupResult.Fresh(row(id, hashB, 100.0, currentModels))
        val updates = mutableListOf<String>()
        val remote = TrackStoreBridge(
            mockk<Context>(), Executor { }, results, mutableSetOf(), mutableSetOf(), { updates.add(it) },
            contentHashForTrack = { hashA }, storeProvider = { store }, isRemoteTrack = { true },
            expectedDurationSec = { 120.0 }, structureNeuralVersion = { "test-neural" },
        )
        assertNull(PhraseMaps.get(id))
        remote.restoreFromDjmixStore(id)
        assertNull("another rendition's map must not become the resident FULL's structure", PhraseMaps.get(id))
        assertSame(resident, results[id])
        assertTrue(updates.isEmpty())
    }

    @Test fun mapOnlyRestoreStillImportsTheSameSourceRow() {
        val id = "match-track"
        val resident = scalar(row(id, hashA, 120.0, currentModels), hashA)
        val results = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, resident) }
        val store = mockk<DjmixAnalysisStore>()
        every { store.getAnalysis(id, hashA, any()) } returns
            AnalysisLookupResult.Fresh(row(id, hashA, 120.0, currentModels))
        val updates = mutableListOf<String>()
        assertTrue(bridge(store, results, hashA, updates).restoreFromDjmixStore(id))
        assertEquals(witness(hashA), PhraseMaps.get(id)?.structurePass)
        assertSame(resident, results[id])
        assertEquals(listOf(id), updates)
    }

    @Test fun legacyScalarCompletedWitnessIsReadableAsMapOnly() {
        val id = "legacy-witness"
        val legacy = scalar(row(id, hashA, 120.0, emptyMap()), hashA)
        assertNull(legacy.provenance?.declaredModelVersions)
        // Write the row exactly as the real bridge persists a legacy scalar's structure pass.
        PhraseMaps.put(id, requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row(id, hashA, 120.0, emptyMap()))))
        val written = slot<TrackAnalysisV3>()
        val writer = mockk<DjmixAnalysisStore>()
        every { writer.putAnalysis(capture(written), any()) } returns true
        bridge(writer, ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, legacy) }, hashA)
            .persistToDjmixStore(id, legacy)
        assertTrue(TrackAnalysisProvenance.declaredModels(written.captured.modelVersions).isEmpty())
        assertEquals(hashA, written.captured.contentHash)
        assertEquals(StructurePassOutcome.COMPLETE, written.captured.structure.structurePass?.outcome)

        evict(id)
        val store = mockk<DjmixAnalysisStore>()
        every { store.getAnalysis(id, hashA, any()) } returns AnalysisLookupResult.Fresh(written.captured)
        val results = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, legacy) }
        val updates = mutableListOf<String>()
        assertTrue(bridge(store, results, hashA, updates).restoreFromDjmixStore(id))
        val map = requireNotNull(PhraseMaps.get(id))
        assertFalse(StructureRestorePolicy.needsEnrichment(map, 120_000))
        // The legacy scalar is kept as is: no newly measured grid, no invented declarations.
        assertSame(legacy, results[id])
        assertNull(results[id]?.provenance?.declaredModelVersions)
        assertEquals(listOf(id), updates)
    }

    @Test fun undeclaredRowIsNeverRestoredAsAGridOrAcrossSources() {
        val id = "legacy-witness-negative"
        val stored = row(id, hashA, 120.0, emptyMap())
        val store = mockk<DjmixAnalysisStore>()
        every { store.getAnalysis(id, hashA, any()) } returns AnalysisLookupResult.Fresh(stored)
        every { store.getAnalysis(id, null, any()) } returns AnalysisLookupResult.Missing
        // No resident scalar: an undeclared row must not become a new measured grid.
        val empty = ConcurrentHashMap<String, TrackAnalysis>()
        assertFalse(bridge(store, empty, hashA).restoreFromDjmixStore(id))
        assertTrue(empty.isEmpty())
        assertNull(PhraseMaps.get(id))
        // A resident scalar of another source hash never receives the map.
        val other = scalar(stored, hashB)
        val mismatched = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, other) }
        assertFalse(bridge(store, mismatched, hashA).restoreFromDjmixStore(id))
        assertNull(PhraseMaps.get(id))
        // A witness bound to a different source is not source-bound evidence.
        every { store.getAnalysis(id, hashA, any()) } returns AnalysisLookupResult.Fresh(
            stored.copy(structure = SongStructureV3(structurePass = witness(hashB))))
        val resident = ConcurrentHashMap<String, TrackAnalysis>().apply { put(id, scalar(stored, hashA)) }
        assertFalse(bridge(store, resident, hashA).restoreFromDjmixStore(id))
        assertNull(PhraseMaps.get(id))
    }
}
