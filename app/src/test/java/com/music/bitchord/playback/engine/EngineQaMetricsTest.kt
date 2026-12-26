package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The QA render-probe layout (native RenderProbe::kExport): an 8-value header, then slow
 * blocks of 17 values. The header's last two values are the window minima sampled at block
 * starts since the previous snapshot: output-ring queued frames (ready-played) and AudioTrack
 * frames in flight (written minus playback head); -1 means no sample in the window.
 */
class EngineQaMetricsTest {

    private fun probeValues(
        entries: Int,
        minQueuedWindow: Long,
        minInflightWindow: Long,
        slowestWalls: List<Long>,
    ): LongArray {
        val values = LongArray(8 + 16 * 17)
        values[0] = 4000
        values[1] = 3
        values[2] = 1
        values[3] = -19
        values[4] = 0
        values[5] = entries.toLong()
        values[6] = minQueuedWindow
        values[7] = minInflightWindow
        slowestWalls.forEachIndexed { entry, wall ->
            val row = 8 + entry * 17
            values[row] = wall
            values[row + 15] = 480L * entry
            values[row + 16] = 9600L - entry * 480
        }
        return values
    }

    @Test
    fun windowMinimaAndSlowestColumnsAreExposed() {
        val fields = EngineQaMetrics.renderProbeFields(
            probeValues(entries = 2, minQueuedWindow = 960, minInflightWindow = 4800, slowestWalls = listOf(2_000_000, 5_000_000)),
            count = 8 + 2 * 17,
        )
        assertEquals(4000L, fields["renderProbeBlocks"])
        assertEquals(960L, fields["renderWindowMinQueuedFrames"])
        assertEquals(4800L, fields["renderWindowMinInflightFrames"])
        val slowest = fields["renderSlowest"] as String
        // Slowest first: the 5 ms block leads, carrying its own runway pair.
        assertTrue(slowest.startsWith("wallNs=5000000"))
        assertTrue(slowest.contains("ringQueuedFrames=480"))
        assertTrue(slowest.contains("audioTrackInflightFrames=9120"))
        assertTrue(slowest.contains("wallNs=2000000"))
    }

    @Test
    fun emptyWindowReportsNullMinima() {
        val fields = EngineQaMetrics.renderProbeFields(
            probeValues(entries = 0, minQueuedWindow = -1, minInflightWindow = -1, slowestWalls = emptyList()),
            count = 8,
        )
        assertNull(fields["renderWindowMinQueuedFrames"])
        assertNull(fields["renderWindowMinInflightFrames"])
        assertEquals("", fields["renderSlowest"])
    }

    @Test
    fun shortCountStaysEmpty() {
        // Prod builds return 0 values; a truncated header must not be parsed.
        assertTrue(EngineQaMetrics.renderProbeFields(LongArray(280), count = 0).isEmpty())
        assertTrue(EngineQaMetrics.renderProbeFields(LongArray(280), count = 7).isEmpty())
    }
}
