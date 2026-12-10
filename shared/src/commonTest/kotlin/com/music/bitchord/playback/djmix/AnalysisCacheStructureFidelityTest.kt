package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.EndingKind
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.PhraseSection
import com.music.bitchord.playback.smart.SectionFn
import com.music.bitchord.playback.smart.SectionKind
import com.music.bitchord.playback.smart.SectionRole
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.StartKind
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.structure.BarEvent
import com.music.bitchord.playback.smart.structure.BarSpan
import com.music.bitchord.playback.smart.structure.EdgeInfo
import com.music.bitchord.playback.smart.structure.PhraseTag
import com.music.bitchord.playback.smart.structure.StructureMode
import com.music.bitchord.playback.smart.structure.StructureMood
import com.music.bitchord.playback.smart.structure.StructureResult
import com.music.bitchord.playback.smart.structure.V2Section
import kotlinx.serialization.json.Json
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Planning from a cache-restored analysis must see the structure the fresh analysis persisted. The fixture mirrors what a
 * PCM-analysed track really holds: a structure bar grid that is not the beat tracker's downbeat list, per-boundary phrase
 * confidence with a re-anchor, per-bar chroma, a mode/mood and measured section loudness. Invariants only: nothing here
 * says which technique or cue the planner should choose.
 */
class AnalysisCacheStructureFidelityTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val durationSec = 200.0

    /** The beat tracker's downbeats: raw, slightly irregular, and short of the structure grid. */
    private val trackerDownbeats = (0 until 90).map { it * 2.0 + 0.12 + if (it % 7 == 0) 0.03 else 0.0 }

    /** The structure analyser's uniform bar grid: a different phase and more bars than the tracker found. */
    private val structureGrid = DoubleArray(100) { 0.35 + it * 2.0 }

    private fun analysis() = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY, trackId = "fid-1", duration = durationSec, bpm = 120.0, beatConfidence = 0.9,
        quality = TrackAnalysis.QUALITY_FULL, beatsPerBar = 4, downbeats = trackerDownbeats,
        phraseBoundaries = listOf(16.35, 32.35, 48.35), energyCurve = List(100) { EnergySample(it * 2.0, 0.4) },
        loudSectionP90Lufs = -9f,
    )

    private fun section(startBar: Int, endBar: Int, fn: SectionFn, lufs: Float, onset: Float) = PhraseSection(
        startBar, endBar, fn, SectionRole.GROOVE, 0.5f, startBar / 8, 0, 0.5f, 5, 0.1f, 0.02f, 0.3f, 0.35f, false, lufs, onset,
    )

    private fun v2() = StructureResult(
        version = 2, downbeats = structureGrid, barSec = 2.0,
        sections = listOf(
            V2Section(0, 8, SectionKind.INTRO, 0.6f, -1, 0, PhraseTag.INTRO, 0.9f),
            V2Section(8, 24, SectionKind.VERSE, 0.6f, -1, 0, PhraseTag.VERSE, 0.8f),
            V2Section(24, 40, SectionKind.DROP, 0.8f, 0, 0, PhraseTag.CHORUS, 0.8f),
        ),
        boundaries = intArrayOf(0, 8, 24, 40), boundaryConfidence = floatArrayOf(0.9f, 0.7f, 0.4f, 0.8f),
        novelty = FloatArray(101), drops = listOf(BarEvent(24, 0.9f)), builds = listOf(BarSpan(20, 24, 0.8f)),
        breakdowns = listOf(BarSpan(30, 36, 0.6f)), families = listOf(intArrayOf(24, 48)), reanchors = intArrayOf(8),
        phraseConfidence = 0.71, labelConfidence = 0.62, mode = StructureMode.DANCE, mood = StructureMood.HIGH,
        intro = EdgeInfo.NONE, outro = EdgeInfo.NONE, vocalMeasured = true, hasChorusFamily = true, applied = true,
        barChroma12 = List(100) { bar -> List(12) { (bar + it) % 12 / 12f } },
    )

    private fun map() = SongMap(
        trackKey = "fid-1", durationSec = durationSec, bpm = 120.0, beatsPerBar = 4, downbeats = structureGrid,
        gridConfidence = 0.9f, tempoStable = true, phraseAnchor = 0, phraseLen = 8, anchors = intArrayOf(0, 8, 16, 24),
        sections = listOf(
            section(0, 8, SectionFn.INTRO, -19f, 2.1f), section(8, 24, SectionFn.VERSE, -13f, 3.5f),
            section(24, 40, SectionFn.CHORUS, -8f, 5.2f),
        ),
        sungBars = BooleanArray(100) { it in 8..40 }, vocalEnergy = FloatArray(100) { 0.5f }, firstVocalBar = 8, lastVocalBar = 40,
        pickupBeats = 0f, startKind = StartKind.INTRO_INSTRUMENTAL, endingKind = EndingKind.OUTRO_INSTRUMENTAL,
        contentEndSec = 196.0, labelConfidence = 0.62f, structMs = 840, drops = listOf(48.35), builds = listOf(40.0..48.0),
        breakdowns = listOf(60.0..72.0), chorusRepeats = listOf(listOf(48.35, 96.35)), phraseConfidence = 0.71,
        structureVersion = 2, structure = v2(),
    )

    private fun persist(v3: TrackAnalysisV3): TrackAnalysisV3 =
        json.decodeFromString(TrackAnalysisV3.serializer(), json.encodeToString(TrackAnalysisV3.serializer(), v3))

    private fun stored(): TrackAnalysisV3 = persist(TrackAnalysisV3Mapper.toV3("fid-1", "h", analysis(), map(), map(), emptyMap()))

    @Test
    fun planningFromARestoredMapSeesExactlyTheStructureThatWasStored() {
        val row = stored()
        // The point of the fixture: the planner-facing grid really differs from the downbeat list.
        assertTrue(row.structure.barGridMs.isNotEmpty())
        assertTrue(row.structure.phrases.map { it.confidence }.distinct().size > 1, "per-boundary confidence is persisted")

        val restored = TrackAnalysisV3Mapper.fromV3(row)
        val restoredMap = requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row))
        val replanned = TrackAnalysisV3Mapper.toV3("fid-1", "h", restored, restoredMap, restoredMap, emptyMap())

        assertEquals(row.structure, replanned.structure, "restore -> toV3 must reproduce the persisted structure")
        assertEquals(row.integratedLufs, replanned.integratedLufs)
        assertEquals(row.downbeatsMs, replanned.downbeatsMs)
        assertEquals(row.beatsMs, replanned.beatsMs)
    }

    @Test
    fun aRestoredMapKeepsTheStructureGridAndMeasuredSectionAcoustics() {
        val row = stored()
        val restoredMap = requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row))
        val fresh = map()

        assertContentEquals(structureGrid.map { (it * 1000.0).roundToLong() }, restoredMap.downbeats.map { (it * 1000.0).roundToLong() })
        assertEquals(fresh.sections.map { it.lufs }, restoredMap.sections.map { it.lufs })
        assertEquals(fresh.sections.map { it.onsetRate }, restoredMap.sections.map { it.onsetRate })
        for (bar in listOf(0, 8, 24, 40, 99)) {
            assertEquals((fresh.barTime(bar) * 1000.0).roundToLong(), (restoredMap.barTime(bar) * 1000.0).roundToLong(), "bar $bar")
        }
    }

    @Test
    fun theBarGridIsOnlyStoredWhenItIsNotTheDownbeatList() {
        val sameGrid = analysis().copy(downbeats = structureGrid.toList())
        val row = persist(TrackAnalysisV3Mapper.toV3("fid-1", "h", sameGrid, map().copy(structure = null), emptyMap()))
        assertTrue(row.structure.barGridMs.isEmpty(), "grid equal to the downbeats adds nothing to the row")
        val restoredMap = requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row))
        assertContentEquals(row.downbeatsMs.map { it / 1000.0 }, restoredMap.downbeats.toList())
    }

    @Test
    fun rowsWrittenBeforeTheseFieldsRestoreAsTheyAlwaysDid() {
        // No barGridMs, no section lufs/onsetRate, and a structure the legacy objects re-derive from.
        val legacy = """
            {"schema":3,"trackId":"old-1","durationMs":200000,"bpm":120.0,"analysisLevel":"FULL","gridConfidence":0.9,
             "beatsMs":[0,500,1000,1500,2000],"downbeatsMs":[120,2120,4120,6120,8120,10120],"beatsPerBar":4,
             "structure":{"sections":[{"startMs":0,"endMs":16000,"startBar":0,"endBar":8,"type":"INTRO","confidence":0.5,
                "energy":0.3,"vocal":0.1,"bass":0.3},
               {"startMs":16000,"endMs":48000,"startBar":8,"endBar":24,"type":"VERSE","confidence":0.5,"energy":0.5,
                "vocal":0.6,"bass":0.4}],
              "phrases":[{"timeMs":0,"barIndex":0,"confidence":0.9},{"timeMs":16000,"barIndex":8,"confidence":0.4}],
              "phraseConfidence":0.7}}
        """.trimIndent()
        val row = json.decodeFromString(TrackAnalysisV3.serializer(), legacy)
        assertTrue(row.structure.barGridMs.isEmpty())
        assertEquals(listOf(-14f, -14f), row.structure.sections.map { it.lufs })
        assertEquals(listOf(0f, 0f), row.structure.sections.map { it.onsetRate })

        val restoredMap = requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row))
        assertContentEquals(row.downbeatsMs.map { it / 1000.0 }, restoredMap.downbeats.toList())
        assertEquals(listOf(-14f, -14f), restoredMap.sections.map { it.lufs })
        assertEquals(listOf(0f, 0f), restoredMap.sections.map { it.onsetRate })
        // The stored phrases still load, and re-persisting them is a fixed point.
        val again = TrackAnalysisV3Mapper.toV3("old-1", "", TrackAnalysisV3Mapper.fromV3(row), restoredMap, restoredMap, emptyMap())
        assertEquals(row.structure.phrases, again.structure.phrases)
    }
}
