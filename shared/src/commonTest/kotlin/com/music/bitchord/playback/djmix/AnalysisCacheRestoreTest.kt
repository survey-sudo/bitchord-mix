package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A restored analysis must carry the same beat-grid evidence as the fresh one it was
 * persisted from, and must never claim more coverage than the stored row proves: a
 * head/tail window union, a downbeat-derived grid, or a row written before coverage was
 * recorded is not a whole-track grid.
 */
class AnalysisCacheRestoreTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val durationSec = 120.0
    private val beatSec = 0.5

    private fun beats(fromSec: Double, toSec: Double): List<Double> =
        generateSequence(fromSec) { it + beatSec }.takeWhile { it <= toSec }.toList()

    private fun side(beats: List<Double>) = BeatSide(
        beats = beats,
        downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 },
        bpm = 120.0,
        confidence = 0.9,
    )

    private fun base() = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = "cache-1",
        duration = durationSec,
        bpm = 120.0,
        beatConfidence = 0.9,
        quality = TrackAnalysis.QUALITY_FULL,
        beatsPerBar = 4,
    )

    /** What the whole-file pass produces: one measured grid over the full track. */
    private fun wholeTrack(): TrackAnalysis {
        val grid = beats(0.0, durationSec)
        return base().copy(
            wholeTrackBeats = grid,
            downbeats = grid.filterIndexed { index, _ -> index % 4 == 0 },
            perBeatSubBassRmsDb = List(grid.size) { if (it < 100) -40f else -14f },
        )
    }

    /** FULL readiness with beats only over the head and tail windows (tracks past the whole-file limit). */
    private fun windowed(): TrackAnalysis {
        val head = beats(0.0, 30.0)
        val tail = beats(90.0, durationSec)
        return base().copy(
            headBeats = side(head),
            tailBeats = side(tail),
            downbeats = side(head).downbeats + side(tail).downbeats,
            perBeatSubBassRmsDb = List(head.size + tail.size) { -20f },
        )
    }

    private fun headOnly() = base().copy(
        quality = TrackAnalysis.QUALITY_HEAD,
        headBeats = side(beats(0.0, 30.0)),
        downbeats = side(beats(0.0, 30.0)).downbeats,
    )

    /** No beat list anywhere: the mapper expands each downbeat into a bar of beats. */
    private fun derived() = base().copy(downbeats = (0..58).map { it * 2.0 })

    private fun persist(v3: TrackAnalysisV3): TrackAnalysisV3 =
        json.decodeFromString(TrackAnalysisV3.serializer(), json.encodeToString(TrackAnalysisV3.serializer(), v3))

    private fun toPersistedV3(analysis: TrackAnalysis): TrackAnalysisV3 =
        persist(TrackAnalysisV3Mapper.toV3("cache-1", "hash-1", analysis, null, emptyMap()))

    @Test
    fun wholeTrackGridIsRestoredWithItsPerBeatEvidenceStillAligned() {
        val fresh = wholeTrack()
        val v3 = toPersistedV3(fresh)
        assertTrue(v3.beatsWholeTrack)

        val restored = TrackAnalysisV3Mapper.fromV3(v3)
        assertContentEquals(fresh.wholeTrackBeats, restored.wholeTrackBeats)
        assertEquals(restored.wholeTrackBeats.size, restored.perBeatSubBassRmsDb.size)
        assertEquals(AnalysisLevel.FULL, v3.analysisLevel)
        assertEquals(TrackAnalysis.QUALITY_FULL, restored.quality)
    }

    @Test
    fun repersistingARestoredWholeTrackGridKeepsItWhole() {
        val v3 = toPersistedV3(wholeTrack())
        val again = TrackAnalysisV3Mapper.toV3("cache-1", "hash-1", TrackAnalysisV3Mapper.fromV3(v3), null, emptyMap())
        assertTrue(again.beatsWholeTrack)
        assertEquals(v3.beatsMs, again.beatsMs)
    }

    @Test
    fun partialOrDerivedGridsAreNeverRestoredAsWholeTrack() {
        for ((name, fresh) in listOf("windowed" to windowed(), "head-only" to headOnly(), "derived" to derived())) {
            val v3 = toPersistedV3(fresh)
            assertTrue(v3.beatsMs.isNotEmpty(), "$name keeps a planner-visible beat list")
            assertFalse(v3.beatsWholeTrack, "$name must not be recorded as whole-track")

            val restored = TrackAnalysisV3Mapper.fromV3(v3)
            assertTrue(restored.wholeTrackBeats.isEmpty(), "$name must not be restored as whole-track")
            assertNotNull(restored.headBeats ?: restored.tailBeats, "$name still exposes its beats through the sides")

            // What the planner sees after a restore is exactly what was stored.
            val replanned = TrackAnalysisV3Mapper.toV3("cache-1", "hash-1", restored, null, emptyMap())
            assertEquals(v3.beatsMs, replanned.beatsMs, "$name beat list survives restore")
            assertFalse(replanned.beatsWholeTrack, "$name stays not-whole after a second persist")
        }
    }

    @Test
    fun rowWrittenBeforeCoverageWasRecordedRestoresAsNotWholeButStaysUsable() {
        // A vc108-era row: perception arrays present, no beatsWholeTrack key.
        val grid = beats(0.0, durationSec).map { (it * 1000.0).toLong() }
        val legacy = """
            {"schema":3,"trackId":"legacy-2","durationMs":120000,"bpm":120.0,"analysisLevel":"FULL",
             "gridConfidence":0.9,"beatsMs":${grid},"downbeatsMs":[0,2000,4000],"beatsPerBar":4,
             "perBeatSubBassRmsDb":${List(grid.size) { -15.0 }}}
        """.trimIndent()
        val decoded = json.decodeFromString(TrackAnalysisV3.serializer(), legacy)
        assertFalse(decoded.beatsWholeTrack)

        val restored = TrackAnalysisV3Mapper.fromV3(decoded)
        assertTrue(restored.isUsable)
        assertTrue(restored.wholeTrackBeats.isEmpty())
        assertEquals(decoded.beatsMs, TrackAnalysisV3Mapper.toV3("legacy-2", "", restored, null, emptyMap()).beatsMs)
    }
}
