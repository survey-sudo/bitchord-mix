package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjPhraseSpan
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * vc108 Wave 1-C: the perception fields survive the V3 mapper in both
 * directions, and vc107 payloads without them decode to their safe defaults
 * (the djmix.db migration's readability guarantee).
 */
class PerceptionMapperRoundTripTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun enrichedAnalysis(): TrackAnalysis = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = "perception-1",
        duration = 210.0,
        bpm = 124.0,
        beatConfidence = 0.9,
        quality = TrackAnalysis.QUALITY_FULL,
        beatsPerBar = 4,
        perBeatSubBassRmsDb = listOf(-9.5f, -8.2f, -21.3f),
        perBeatChroma = listOf(
            List(12) { if (it == 0 || it == 4 || it == 7) 0.577f else 0f },
            List(12) { if (it == 4 || it == 8 || it == 11) 0.577f else 0f },
        ),
        phraseSpans = listOf(
            DjPhraseSpan(startMs = 0L, endMs = 32_000L, startBar = 0, endBar = 16, role = DjPhraseRole.INTRO_PERCUSSIVE, confidence = 0.6f),
            DjPhraseSpan(startMs = 32_000L, endMs = 190_000L, startBar = 16, endBar = 95, role = DjPhraseRole.CHORUS_VOCAL, confidence = 0.75f),
            DjPhraseSpan(startMs = 190_000L, endMs = 210_000L, startBar = 95, endBar = 105, role = DjPhraseRole.OUTRO_FADING, confidence = 0.8f),
        ),
        lyricSpans = listOf(LyricPhraseSpan(32_000L, 36_000L), LyricPhraseSpan(36_000L, 40_000L)),
        minSafeExitMs = 190_350L,
        recommendedCueInMs = 0L,
        shortTermLufsCurve = listOf(-20.1f, -13.4f, -12.8f, -70f),
    )

    @Test
    fun perceptionFieldsRoundTripThroughV3() {
        val analysis = enrichedAnalysis()
        val v3 = TrackAnalysisV3Mapper.toV3(
            trackId = "perception-1",
            contentHash = "hash-1",
            analysis = analysis,
            phraseMap = null,
            songMap = null,
            modelVersions = emptyMap(),
        )
        assertEquals(analysis.perBeatSubBassRmsDb, v3.perBeatSubBassRmsDb)
        assertEquals(analysis.perBeatChroma, v3.perBeatChroma)
        assertEquals(analysis.phraseSpans, v3.phraseSpans)
        assertEquals(analysis.lyricSpans, v3.lyricSpans)
        assertEquals(190_350L, v3.minSafeExitMs)
        assertEquals(0L, v3.recommendedCueInMs)
        assertEquals(analysis.shortTermLufsCurve, v3.shortTermLufsCurve)
        assertTrue(v3.shortTermLufsCurve.all { it.isFinite() })

        val restored = TrackAnalysisV3Mapper.fromV3(v3)
        assertEquals(analysis.perBeatSubBassRmsDb, restored.perBeatSubBassRmsDb)
        assertEquals(analysis.perBeatChroma, restored.perBeatChroma)
        assertEquals(analysis.phraseSpans, restored.phraseSpans)
        assertEquals(analysis.lyricSpans, restored.lyricSpans)
        assertEquals(analysis.minSafeExitMs, restored.minSafeExitMs)
        assertEquals(analysis.recommendedCueInMs, restored.recommendedCueInMs)
        assertEquals(analysis.shortTermLufsCurve, restored.shortTermLufsCurve)
    }

    @Test
    fun genuinePickupSurvivesPersistedV3RoundTripIncludingZeroTime() {
        for (pickup in listOf<Double?>(null, 0.0, 0.375, 2.125)) {
            val analysis = enrichedAnalysis().copy(pickupTime = pickup)
            val v3 = TrackAnalysisV3Mapper.toV3("pickup", analysis, null)
            val persisted = json.decodeFromString(TrackAnalysisV3.serializer(),
                json.encodeToString(TrackAnalysisV3.serializer(), v3))
            assertEquals(pickup, TrackAnalysisV3Mapper.fromV3(persisted).pickupTime)
            assertEquals(v3.pickupTimeMs, persisted.pickupTimeMs)
        }
    }

    @Test
    fun invalidPickupSentinelsDoNotBecomeRealPickups() {
        for (pickup in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY, 211.0)) {
            val v3 = TrackAnalysisV3Mapper.toV3("pickup", enrichedAnalysis().copy(pickupTime = pickup), null)
            assertEquals(null, v3.pickupTimeMs)
            assertEquals(null, TrackAnalysisV3Mapper.fromV3(v3).pickupTime)
        }
    }

    @Test
    fun vc107PayloadWithoutPerceptionFieldsDecodesWithSafeDefaults() {
        // A vc107-era row: no perception fields anywhere in the JSON.
        val legacyJson = """
            {"schema":3,"trackId":"legacy-1","durationMs":210000,"bpm":124.0,
             "analysisLevel":"FULL","beatsMs":[0,500,1000],"downbeatsMs":[0,2000],
             "beatsPerBar":4,"gridConfidence":0.9}
        """.trimIndent()
        val decoded = json.decodeFromString(TrackAnalysisV3.serializer(), legacyJson)
        assertTrue(decoded.perBeatSubBassRmsDb.isEmpty())
        assertTrue(decoded.perBeatChroma.isEmpty())
        assertTrue(decoded.phraseSpans.isEmpty())
        assertTrue(decoded.lyricSpans.isEmpty())
        assertTrue(decoded.shortTermLufsCurve.isEmpty())
        assertEquals(null, decoded.pickupTimeMs)
        assertEquals(0L, decoded.minSafeExitMs)
        assertEquals(0L, decoded.recommendedCueInMs)
        // And it still restores to a usable legacy analysis.
        val restored = TrackAnalysisV3Mapper.fromV3(decoded)
        assertTrue(restored.isUsable)
        assertTrue(restored.phraseSpans.isEmpty())
    }

    @Test
    fun defaultAnalysisMapsToEmptyPerceptionEvidence() {
        val plain = TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "plain", duration = 60.0, bpm = 120.0)
        val v3 = TrackAnalysisV3Mapper.toV3("plain", plain, null)
        assertTrue(v3.perBeatSubBassRmsDb.isEmpty())
        assertTrue(v3.perBeatChroma.isEmpty())
        assertTrue(v3.phraseSpans.isEmpty())
        assertTrue(v3.lyricSpans.isEmpty())
        assertEquals(0L, v3.minSafeExitMs)
        assertEquals(0L, v3.recommendedCueInMs)
    }
}
