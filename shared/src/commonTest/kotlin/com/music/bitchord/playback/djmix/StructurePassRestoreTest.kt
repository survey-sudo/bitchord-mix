package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.*
import kotlinx.serialization.json.Json
import kotlin.test.*

class StructurePassRestoreTest {
    private fun scalar() = TrackAnalysis(trackId = "restore", status = TrackAnalysis.STATUS_READY,
        quality = TrackAnalysis.QUALITY_FULL, duration = 120.0, bpm = 120.0, beatConfidence = .95,
        downbeats = (0..59).map { it * 2.0 })
    private fun fallback() = assertNotNull(SongMaps.fromAnalysis("restore", scalar()))
    private fun pass(outcome: StructurePassOutcome = StructurePassOutcome.COMPLETE) = StructurePassWitness(2, "source", outcome, 0, 120000, 120000)
    @Test fun scalarFallbackFullIsMissingEvenWithSectionsAndVersionNumber() {
        assertTrue(StructureRestorePolicy.needsEnrichment(null, 120000))
        assertTrue(StructureRestorePolicy.needsEnrichment(fallback().copy(structureVersion = 2), 120000))
    }
    @Test fun completeButEmptyNeverRetriesAndWitnessSurvivesRestart() {
        val map = fallback().copy(drops = emptyList(), builds = emptyList(), structurePass = pass())
        assertFalse(StructureRestorePolicy.needsEnrichment(map, 120000))
        val v3 = TrackAnalysisV3Mapper.toV3("restore", "source", scalar(), phraseMap = map, songMap = map, modelVersions = emptyMap())
        val json = Json { encodeDefaults = true }
        val restored = assertNotNull(TrackAnalysisV3Mapper.toPhraseMap(json.decodeFromString(TrackAnalysisV3.serializer(), json.encodeToString(TrackAnalysisV3.serializer(), v3))))
        assertEquals(pass(), restored.structurePass); assertTrue(restored.drops.isEmpty()); assertTrue(restored.builds.isEmpty())
        assertFalse(StructureRestorePolicy.needsEnrichment(restored, 120000))
    }
    @Test fun explicitSkippedFailedPartialOrIncompleteCoverageIsMissing() {
        for (outcome in listOf(StructurePassOutcome.SKIPPED, StructurePassOutcome.FAILED, StructurePassOutcome.PARTIAL))
            assertTrue(StructureRestorePolicy.needsEnrichment(fallback().copy(structurePass = pass(outcome)), 120000))
        assertTrue(StructureRestorePolicy.needsEnrichment(fallback().copy(structurePass = pass().copy(coveredEndMs = 100000)), 120000))
    }
    @Test fun legacyEnrichedStoredEvidenceIsKeptWithoutForgingCompletion() {
        for (evidence in listOf(StoredStructureEvidence(mode = "DANCE"), StoredStructureEvidence(mood = "BRIGHT"), StoredStructureEvidence(barChroma12 = listOf(List(12) { 0f })))) {
            val map = fallback().copy(storedStructure = evidence)
            assertFalse(StructureRestorePolicy.needsEnrichment(map, 120000)); assertNull(map.structurePass)
        }
        assertTrue(StructureRestorePolicy.needsEnrichment(fallback().copy(storedStructure = StoredStructureEvidence()), 120000))
    }
}
