package com.music.bitchord.playback.djmix.diagnostics

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.audio.OutputMeter
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/** The bundle carries the pasteable summary first and the output meter table, both listed in the manifest. */
class DiagnosticsFlagSummaryTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun plan() = TransitionPlanV1(
        planId = "p-1", generation = 1L, outTrackId = "out", inTrackId = "in", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 10_000L, frozenEntryMs = 2_000L,
        swapDownbeatMs = 10_500L, overlapDurationMs = 1_000L, barDurationMs = 500L,
        recipeId = "S1", recipeName = "Straight",
    )

    @Test
    fun bundleLeadsWithSummaryAndIncludesTheMeterTable() {
        val root = kotlin.io.path.createTempDirectory("djmix-flag-summary").toFile()
        val rows = listOf(OutputMeter.Row("A", 1_700_000_000_050L, 4_200L, "out", true, -12f, -15f, -30f))
        var asked: Triple<String, String, Long>? = null
        val bundler = DiagnosticsBundler(
            File(root, "reports"), clock = { 1_700_000_100_000L }, appVersion = "9.9.9-test",
            meterSource = { rows },
            automixEventSource = { o, i, since -> asked = Triple(o, i, since); emptyList() },
        )
        val zipFile = requireNotNull(bundler.bundle(plan = plan(), pillLabel = "Mixing · Straight"))

        ZipFile(zipFile).use { zip ->
            assertEquals("summary.txt", zip.entries().nextElement().name)
            val summary = zip.getInputStream(zip.getEntry("summary.txt")).reader().readText()
            assertTrue(summary.contains("app 9.9.9-test"))
            assertTrue(summary.contains("move: \"Mixing · Straight\""))
            val csv = zip.getInputStream(zip.getEntry("output_meter.csv")).reader().readText().lines()
            assertEquals("sink,wall_ms,pos_ms,media_id,audible,low_dbfs,mid_dbfs,high_dbfs", csv[0])
            assertEquals("A,1700000000050,4200,out,1,-12.0,-15.0,-30.0", csv[1])
            val manifest = json.decodeFromString<DiagnosticsManifest>(zip.getInputStream(zip.getEntry("manifest.json")).reader().readText())
            assertTrue(manifest.entries.getValue("summary.txt").available)
            assertTrue(manifest.entries.getValue("output_meter.csv").available)
            assertTrue("bundle stays small", zipFile.length() < 2_000_000L)
        }
        assertEquals(Triple("out", "in", 1_700_000_100_000L - 15 * 60_000L), asked)
        assertEquals(bundler.readSummary(zipFile)?.lines()?.first(), "BitChord mix flag | app 9.9.9-test | engine 3.0.0 | 2023-11-14T22:15:00.000Z")
    }

    @Test
    fun failingMeterOrEventSourceNeverBlocksTheBundle() {
        val root = kotlin.io.path.createTempDirectory("djmix-flag-summary-fail").toFile()
        val bundler = DiagnosticsBundler(
            File(root, "reports"), meterSource = { error("meter down") }, automixEventSource = { _, _, _ -> error("file gone") },
        )
        val zipFile = bundler.bundle(plan = plan())
        assertNotNull(zipFile)
        assertTrue(bundler.readSummary(requireNotNull(zipFile))!!.contains("OUTPUT METER: no rows"))
    }

    @Test
    fun readSummaryIsNullForAMissingFile() {
        assertNull(DiagnosticsBundler(File("/nonexistent-djmix")).readSummary(File("/nonexistent-djmix/x.zip")))
    }
}
