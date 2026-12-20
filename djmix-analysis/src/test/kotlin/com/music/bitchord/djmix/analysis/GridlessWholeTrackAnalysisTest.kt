package com.music.bitchord.djmix.analysis

import com.music.bitchord.djmix.analysis.fixtures.FixtureWriter
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.smart.BeatTracker
import com.music.bitchord.playback.smart.MelSpectrogram
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.*

/** A clean whole-file Nirovi pass with no steady grid still publishes a ready FULL analysis. */
class GridlessWholeTrackAnalysisTest {
    private val rate = 11_025
    private fun audio(seconds: Int = 8) = FloatArray(rate * seconds) { (0.2 * sin(2 * PI * 220 * it / rate)).toFloat() }

    private fun gridlessBeat() = object : BeatBackend {
        override fun track(pcm: FloatArray, sampleRate: Double, offsetSeconds: Double): BeatTracker.Grid? =
            error("unexpected PCM inference")
        override fun track(spectrogram: MelSpectrogram.Spectrogram, offsetSeconds: Double): BeatTracker.Grid? = null
        override fun trackWithExecution(spectrogram: MelSpectrogram.Spectrogram, offsetSeconds: Double): BeatExecutionResult =
            BeatExecutionResult(null, ModelExecutionEvidence("nirovi", "/models/nirovi_int8.ort", "CPU",
                spectrogram.frames, spectrogram.frames))
    }

    private fun vocalBackend() = object : VocalBackend {
        override fun track(pcm: FloatArray, sampleRate: Double): FloatArray? = error("unexpected PCM inference")
        override fun track(spectrogram: MelSpectrogram.Spectrogram): FloatArray = FloatArray(spectrogram.frames) { 0.3f }
        override fun trackWithExecution(spectrogram: MelSpectrogram.Spectrogram): VocalExecutionResult =
            VocalExecutionResult(FloatArray(spectrogram.frames) { 0.3f },
                ModelExecutionEvidence("syvenu", "/models/syvenu.ort", "CPU", spectrogram.frames, spectrogram.frames))
    }

    @Test fun gridlessWholeTrackPublishesReadyFullAnalysisAndValidV3Json() {
        val production = AnalysisPipeline.analyzeProduction(
            trackId = "gridless", pcm = audio(), sampleRate = rate,
            beatBackend = gridlessBeat(), vocalBackend = vocalBackend(),
            nowMs = { 1000L }, contentHash = "a".repeat(64),
        )
        val analysis = production.analysis
        assertEquals(TrackAnalysis.STATUS_READY, analysis.status)
        assertEquals(TrackAnalysis.QUALITY_FULL, analysis.quality)
        assertEquals(0.0, analysis.bpm)
        assertEquals(0.0, analysis.beatInterval)
        assertEquals(0.0, analysis.beatConfidence)
        assertTrue(analysis.wholeTrackBeats.isEmpty())
        assertTrue(analysis.downbeats.isEmpty())
        assertNull(analysis.headBeats)
        assertNull(analysis.tailBeats)
        assertEquals(8.0, analysis.duration, 1e-6)
        assertTrue(analysis.contentEndTime > 0.0 && analysis.contentEndTime <= 8.0)
        assertTrue(analysis.energyCurve.isNotEmpty())
        assertTrue(analysis.lowEnergyCurve.isNotEmpty())
        assertTrue(analysis.shortTermLufsCurve.isNotEmpty())
        assertTrue(analysis.shortTermLufsCurve.all { it.isFinite() })
        assertNotNull(analysis.loudSectionP90Lufs)
        assertTrue(analysis.loudSectionP90Lufs!!.isFinite())
        assertTrue(analysis.vocalPresence50fps.isNotEmpty())
        assertTrue(analysis.vocalPresence50fps.all { it.isFinite() && it in 0f..1f })
        assertTrue(analysis.vocalWindows.isNotEmpty())
        assertTrue(analysis.levelWindows.isNotEmpty())
        assertTrue(analysis.vocalActivityMask.isNotEmpty())
        assertTrue(analysis.keyConfidence.isFinite())

        val evidence = assertNotNull(production.execution)
        assertEquals("whole-file", evidence.coverage)
        assertNotNull(evidence.beat)
        assertNotNull(evidence.vocal)
        assertTrue(evidence.beatTimesSec.isEmpty())
        assertNull(production.songMap)

        val exported = production.exported
        assertEquals(AnalysisLevel.FULL, exported.analysisLevel)
        assertEquals(0.0, exported.bpm)
        assertTrue(exported.beatsMs.isEmpty())
        assertEquals(0f, exported.gridConfidence)
        assertTrue(exported.shortTermLufsCurve.isNotEmpty())
        assertTrue(exported.shortTermLufsCurve.all { it.isFinite() })
        assertEquals(analysis.shortTermLufsCurve, exported.shortTermLufsCurve)
        assertTrue(exported.loudSectionP90Lufs.isFinite())
        assertEquals(analysis.loudSectionP90Lufs, exported.loudSectionP90Lufs)
        assertTrue(exported.vocalPresence50fps.isNotEmpty())
        assertEquals(8_000L, exported.durationMs)

        val json = FixtureWriter.toJson(exported)
        val decoded = Json.decodeFromString(TrackAnalysisV3.serializer(), json)
        assertEquals(exported, decoded)
    }

    @Test fun cleanGridlessWindowCallStillReturnsVocalAndLevelEvidence() {
        val pipeline = WholeTrackPipeline(gridlessBeat(), vocalBackend(), nowMs = { 1000L })
        val region = assertNotNull(pipeline.analyzeMonoWindow(audio(4), rate.toDouble(), 0.0, 4.0))
        assertNull(region.grid)
        assertNotNull(region.vocalWindow)
        assertNotNull(region.levelWindow)
    }
}
