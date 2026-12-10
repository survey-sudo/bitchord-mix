package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.deriveAutoMixEnergy
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.PhraseSection
import com.music.bitchord.playback.smart.SectionFn
import com.music.bitchord.playback.smart.SectionRole
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.StartKind
import com.music.bitchord.playback.smart.EndingKind
import com.music.bitchord.playback.smart.StructureAnalyzer
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMixEnergyEvidenceTest {
    @Test fun syntheticSongMapDoesNotBecomeMeasuredEnergyBassOrLoudness() {
        val analysis = TrackAnalysis(trackId = "A", duration = 180.0, bpm = 120.0)
        val evidence = autoEnergyEvidence(analysis, SongMaps.fromAnalysis("A", analysis), 60.0, null)
        assertNull(evidence.localEnergy)
        assertNull(evidence.wholeTrackEnergy)
        assertNull(evidence.loudnessLufs)
        assertNull(evidence.bass)
        assertNull(evidence.percussion)
        assertNull(evidence.structureConfidence)
        assertNull(evidence.genre)
    }

    @Test fun localLoudnessFollowsCueRatherThanLoudestSectionOrWholeTrack() {
        val analysis = TrackAnalysis(duration = 100.0,
            energyCurve = List(100) { EnergySample(it.toDouble(), 0.8) },
            shortTermLufsCurve = List(100) { if (it < 30) -26f else -8f }, loudSectionP90Lufs = -7f)
        val quiet = autoEnergyEvidence(analysis, null, 5.0, "Rock")
        val loud = autoEnergyEvidence(analysis, null, 60.0, "Rock")
        assertEquals(-26.0, requireNotNull(quiet.loudnessLufs), 0.001)
        assertEquals(-8.0, requireNotNull(loud.loudnessLufs), 0.001)
        assertTrue(requireNotNull(quiet.localEnergy) < requireNotNull(loud.localEnergy))
        assertEquals(quiet.wholeTrackEnergy, loud.wholeTrackEnergy)
        assertEquals("Rock", quiet.genre)
    }

    @Test fun perBeatSubBassUsesRealBeatTimesAroundTheCue() {
        val analysis = TrackAnalysis(wholeTrackBeats = List(10) { it * 10.0 },
            perBeatSubBassRmsDb = List(10) { if (it < 3) -45f else -15f })
        val low = autoEnergyEvidence(analysis, null, 10.0, null)
        val high = autoEnergyEvidence(analysis, null, 60.0, null)
        assertTrue(requireNotNull(low.bass) < requireNotNull(high.bass))
        assertNull(autoEnergyEvidence(analysis.copy(wholeTrackBeats = emptyList()), null, 60.0, null).bass)
    }

    @Test fun cacheRestoreKeepsTheSubBassEvidenceOnlyForAWholeTrackGrid() {
        val fresh = TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "t", duration = 100.0, bpm = 120.0,
            beatConfidence = 0.9, quality = TrackAnalysis.QUALITY_FULL, wholeTrackBeats = List(10) { it * 10.0 },
            perBeatSubBassRmsDb = List(10) { if (it < 3) -45f else -15f })
        fun restore(analysis: TrackAnalysis) =
            TrackAnalysisV3Mapper.fromV3(TrackAnalysisV3Mapper.toV3("t", "h", analysis, null, emptyMap()))

        val restored = restore(fresh)
        for (cue in listOf(10.0, 60.0)) {
            assertEquals(autoEnergyEvidence(fresh, null, cue, null).bass, autoEnergyEvidence(restored, null, cue, null).bass)
        }
        assertNotNull(autoEnergyEvidence(restored, null, 60.0, null).bass)

        // Beats that only cover head/tail windows are not a whole-track clock: no sub-bass time table.
        fun side(beats: List<Double>) = BeatSide(beats, beats.filterIndexed { i, _ -> i % 4 == 0 }, 120.0, 0.9)
        val windowed = fresh.copy(wholeTrackBeats = emptyList(),
            headBeats = side(List(3) { it * 10.0 }), tailBeats = side(List(3) { 70.0 + it * 10.0 }),
            perBeatSubBassRmsDb = List(6) { -15f })
        assertNull(autoEnergyEvidence(restore(windowed), null, 70.0, null).bass)
    }

    /** A PCM-style map: structure grid offset from the beat tracker's downbeats, measured section loudness and onsets. */
    private fun measuredAnalysisAndMap(): Pair<TrackAnalysis, SongMap> {
        val analysis = TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "t", duration = 120.0, bpm = 120.0,
            beatConfidence = 0.9, quality = TrackAnalysis.QUALITY_FULL, beatsPerBar = 4,
            downbeats = List(58) { it * 2.0 + 0.1 }, energyCurve = List(60) { EnergySample(it * 2.0, 0.3 + 0.01 * it) })
        fun sec(a: Int, b: Int, fn: SectionFn, energy: Float, lufs: Float, onset: Float) = PhraseSection(
            a, b, fn, SectionRole.GROOVE, 0.5f, 0, 0, energy, 5, 0f, 0f, 0.2f, 0.4f, false, lufs, onset)
        val map = SongMap(trackKey = "t", durationSec = 120.0, bpm = 120.0, beatsPerBar = 4,
            downbeats = DoubleArray(60) { it * 2.0 + 0.3 }, gridConfidence = 0.9f, tempoStable = true, phraseAnchor = 0,
            phraseLen = 8, sections = listOf(sec(0, 20, SectionFn.INTRO, 0.3f, -20f, 1.5f), sec(20, 40, SectionFn.CHORUS, 0.8f, -8f, 5f)),
            sungBars = BooleanArray(60), firstVocalBar = null, lastVocalBar = null, pickupBeats = 0f,
            startKind = StartKind.INTRO_INSTRUMENTAL, endingKind = EndingKind.UNKNOWN, contentEndSec = 118.0,
            labelConfidence = 0.6f, structMs = 800, structureVersion = 2)
        return analysis to map
    }

    @Test fun cacheRestoreGivesAutoTheSameMeasuredMapEvidenceAsTheFreshMap() {
        val (analysis, map) = measuredAnalysisAndMap()
        val row = TrackAnalysisV3Mapper.toV3("t", "h", analysis, map, map, emptyMap())
        val restored = TrackAnalysisV3Mapper.fromV3(row)
        val restoredMap = requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row))
        for (cue in listOf(8.0, 30.0, 75.0)) {
            val fresh = autoEnergyEvidence(analysis, map, cue, null)
            assertNotNull(fresh.percussion)
            assertEquals("cue $cue", fresh, autoEnergyEvidence(restored, restoredMap, cue, null))
        }
    }

    @Test fun rowsWithoutSectionAcousticsStillReadAsAnUnmeasuredMapNotAFabricatedOne() {
        val (analysis, map) = measuredAnalysisAndMap()
        val row = TrackAnalysisV3Mapper.toV3("t", "h", analysis, map, map, emptyMap())
        val legacy = row.copy(structure = row.structure.copy(barGridMs = emptyList(),
            sections = row.structure.sections.map { it.copy(lufs = -14f, onsetRate = 0f) }))
        val evidence = autoEnergyEvidence(TrackAnalysisV3Mapper.fromV3(legacy), TrackAnalysisV3Mapper.toPhraseMap(legacy), 30.0, null)
        assertNull(evidence.percussion)
        assertNull(evidence.structureConfidence)
    }

    @Test fun bpmFlowsIntoEvidenceOnlyWhenValidAndVc80SectionsAreRetained() {
        val sections = listOf(
            PhraseSection(0, 8, SectionFn.INTRO, SectionRole.GROOVE, 0.40f, 0, 0, 0.25f, 3, -0.1f, 0f, 0f, 0.12f, false, lufs = -16f, onsetRate = 0.8f),
            PhraseSection(8, 16, SectionFn.VERSE, SectionRole.NARRATIVE, 0.30f, 1, 0, 0.30f, 4, 0f, 0f, 0.6f, 0.15f, false, lufs = -15.5f, onsetRate = 1.0f),
        )
        val map = SongMap(
            trackKey = "vc80", durationSec = 32.0, bpm = 85.0, beatsPerBar = 4,
            downbeats = DoubleArray(17) { it * 2.0 }, gridConfidence = 0.8f, tempoStable = true,
            phraseAnchor = 0, phraseLen = 8, sections = sections, sungBars = BooleanArray(16) { it >= 8 },
            firstVocalBar = 8, lastVocalBar = 15, pickupBeats = 0f,
            startKind = StartKind.INTRO_INSTRUMENTAL, endingKind = EndingKind.OUTRO_VOCAL,
            contentEndSec = 32.0, labelConfidence = 0.35f, structMs = 25,
        )
        val evidence = autoEnergyEvidence(TrackAnalysis(bpm = 85.0), map, 4.0, "R&B")
        assertEquals(85.0, requireNotNull(evidence.bpm), 1e-6)
        assertNotNull(evidence.localEnergy)
        assertNotNull(evidence.wholeTrackEnergy)
        assertNotNull(evidence.bass)
        assertNotNull(evidence.percussion)
        assertNull(autoEnergyEvidence(TrackAnalysis(bpm = 0.0), null, 4.0, null).bpm)
    }

    @Test fun endToEndChillPcmPairScoresSmoothAndChillToHypeBridges() {
        val sr = 22050
        val chillSec = 16.0
        val chillPcm = FloatArray((chillSec * sr).toInt()) { i ->
            val t = i / sr.toDouble()
            (0.008 * sin(2 * PI * 6100.0 * t) +
                0.12 * sin(2 * PI * 220.0 * t) +
                0.10 * sin(2 * PI * 277.2 * t) +
                0.08 * sin(2 * PI * 329.6 * t)).toFloat()
        }
        val scaleChill = 0.158489 / sqrt(chillPcm.sumOf { it.toDouble() * it } / chillPcm.size)
        for (i in chillPcm.indices) chillPcm[i] = (chillPcm[i] * scaleChill).toFloat()
        val chillMap = StructureAnalyzer.fromPcm("chill", chillPcm, sr, 85.0).copy(labelConfidence = 0.8f)
        val chillAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY, trackId = "chill", duration = chillSec, bpm = 85.0,
            shortTermLufsCurve = List(16) { -16f }, quality = TrackAnalysis.QUALITY_FULL,
        )
        val chillEvidence = autoEnergyEvidence(chillAnalysis, chillMap, 8.0, "R&B")
        assertNotNull(chillEvidence.structureConfidence)
        assertNotNull(chillEvidence.bass)
        assertTrue("chill lufs should read ~ -16, got ${chillEvidence.loudnessLufs}",
            requireNotNull(chillEvidence.loudnessLufs) in -17.5..-14.5)
        val chillPair = deriveAutoMixEnergy(chillEvidence, chillEvidence)
        assertTrue("two -16 LUFS 85 BPM chill tracks must score <= 32, got ${chillPair.energy} (${chillPair.signals})",
            chillPair.energy <= 32)

        val hypeSec = 16.0
        val beatH = 60.0 / 128.0
        val rng = Random(7)
        val hypePcm = FloatArray((hypeSec * sr).toInt()) { i ->
            val t = i / sr.toDouble()
            val beatPos = t % beatH
            val kick = if (beatPos < 0.18) 0.9 * exp(-15.0 * beatPos) * sin(2 * PI * 55.0 * beatPos) else 0.0
            val hatPos = t % (beatH / 4.0)
            val hat = if (hatPos < 0.03) 0.25 * exp(-80.0 * hatPos) * (rng.nextDouble() * 2.0 - 1.0) else 0.0
            (kick + hat + 0.35 * sin(2 * PI * 55.0 * t) + 0.18 * sin(2 * PI * 220.0 * t)).toFloat()
        }
        val scaleHype = 0.398107 / sqrt(hypePcm.sumOf { it.toDouble() * it } / hypePcm.size)
        for (i in hypePcm.indices) hypePcm[i] = (hypePcm[i] * scaleHype).toFloat()
        val hypeMap = StructureAnalyzer.fromPcm("hype", hypePcm, sr, 128.0).copy(labelConfidence = 0.85f)
        val hypeAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY, trackId = "hype", duration = hypeSec, bpm = 128.0,
            shortTermLufsCurve = List(16) { -8.5f }, quality = TrackAnalysis.QUALITY_FULL,
        )
        val hypeEvidence = autoEnergyEvidence(hypeAnalysis, hypeMap, 8.0, "House")
        assertNotNull(hypeEvidence.structureConfidence)
        assertNotNull(hypeEvidence.bass)
        assertNotNull(hypeEvidence.percussion)
        val bridge = deriveAutoMixEnergy(chillEvidence, hypeEvidence)
        val hypePair = deriveAutoMixEnergy(hypeEvidence, hypeEvidence)
        assertTrue("chill->hype bridge must land in 35..55, got ${bridge.energy}", bridge.energy in 35..55)
        assertTrue("128 BPM hype pair must score >= 68, got ${hypePair.energy}", hypePair.energy >= 68)
    }
}
