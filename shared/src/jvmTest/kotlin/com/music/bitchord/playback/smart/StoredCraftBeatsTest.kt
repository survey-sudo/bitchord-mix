package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlinx.serialization.json.Json
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** One Kiss as the phone stored it: reading the row steadies its beats again, by a few milliseconds. */
class StoredCraftBeatsTest {
    private val row = GZIPInputStream(
        File("../djmix-core/src/jvmTest/resources/hook-phone/analysis_out.json.gz").inputStream(),
    ).bufferedReader().use {
        Json { ignoreUnknownKeys = true }.decodeFromString(TrackAnalysisV3.serializer(), it.readText())
    }

    @Test fun aStoredSongKeepsItsHooksOnItsBeats() {
        val bpm = SteadyTempo.refine(row.bpm, row.beatsMs.map { it / 1000.0 })
        val beats = SteadyTempo.steady(row.beatsMs, bpm)
        val craft = assertNotNull(row.craft)
        assertTrue(craft.loops.any { it.exitBeatMs !in beats }, "the beats must move for this to show anything")
        val moved = SteadyTempo.follow(craft, row.beatsMs, beats)
        assertTrue(moved.loops.all { it.exitBeatMs in beats }, moved.loops.toString())
        assertEquals(SteadyTempo.follow(row.downbeatsMs, row.beatsMs, beats), moved.barStartMs)
        assertTrue(moved.loops.zip(craft.loops).all { (a, b) -> abs(a.startMs - b.startMs) <= 25 && abs(a.endMs - b.endMs) <= 25 })
    }
}
