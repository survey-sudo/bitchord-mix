package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.StructurePassOutcome
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import io.mockk.*
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.*
import org.junit.Test

class WholeTrackStructureScopeTest {
    @Test fun hourLongEnrichmentBoundsDecodeBeforeAllocationAndKeepsPartialWitness() {
        val duration = 3_600.0
        val cap = 480.0 // Existing structure scope; guard the decoder boundary, not a post-decode slice.
        val context = mockk<Context>(relaxed = true)
        every { context.getSystemService(PowerManager::class.java) } returns null
        val source = mockk<MediaDataSource>(relaxed = true)
        val uri = mockk<Uri>()
        val copy = AudioCopy("complete-copy", null, open = { source })
        val pipeline = WholeTrackPipeline(
            context, mockk<AudioCache>(), mockk<BeatTracker>(), mockk<VocalPresence>(), Any(), Any(),
            mutableSetOf(), mutableSetOf(), ConcurrentHashMap(), ConcurrentHashMap(),
            { false }, { false }, {}, { false }, { false }, { _, _, _, _, _, _ -> null },
            { 0L }, { _, _, _ -> copy },
        )
        val analysis = TrackAnalysis(trackId = "hour", status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_FULL, duration = duration, bpm = 120.0,
            downbeats = (0..239).map { it * 2.0 })
        val oldEnabled = AutomixV2Structure.enabled
        AutomixV2Structure.enabled = true
        mockkObject(AudioDecoder)
        var calls = 0
        every { AudioDecoder.decodeRegion(source, any(), any(), "hour", "whole_analysis", any()) } answers {
            calls++
            assertEquals(0.0, secondArg<Double>(), 0.0)
            val end = thirdArg<Double>()
            // This assertion happens BEFORE the fake allocates PCM, reproducing the resource boundary.
            assertEquals(cap, end, 0.0)
            val rate = TrackFeatures.sampleRate
            Pcm(FloatArray((end * rate).toInt()) { i ->
                if (i % (rate / 2).toInt() < 100) .5f else .01f
            }, rate) to 0.0
        }
        try {
            val enriched = requireNotNull(pipeline.enrichRestoredStructure("hour", uri, analysis) { false })
            val witness = requireNotNull(enriched.map.structurePass)
            assertEquals(1, calls)
            assertTrue(enriched.map.partial)
            assertEquals(StructurePassOutcome.PARTIAL, witness.outcome)
            assertEquals(0L, witness.coveredStartMs)
            assertEquals((cap * 1_000).toLong(), witness.coveredEndMs)
            assertEquals(3_600_000L, witness.sourceDurationMs)
            assertEquals(duration, enriched.map.durationSec, 0.0)
            verify(exactly = 1) { source.close() }
        } finally {
            unmockkObject(AudioDecoder)
            AutomixV2Structure.enabled = oldEnabled
        }
    }
}
