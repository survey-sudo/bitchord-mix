package com.music.bitchord.playback.djmix.diagnostics

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.AudioRegionRef
import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc108DeckConfig
import com.music.bitchord.djmix.core.contracts.Vc108RackConfig
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.playback.audio.OutputMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MixFlagSummaryTest {

    // Fixture: exit at 100 s on the out track, strike (swap downbeat) at mix 16 s, 2 s bars.
    private fun plan() = TransitionPlanV1(
        planId = "plan-12-C7", generation = 12L, outTrackId = "out", inTrackId = "in",
        outTitle = "Out Song", inTitle = "In Song", djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 100_000L, frozenEntryMs = 30_000L, swapDownbeatMs = 116_000L, overlapDurationMs = 32_000L,
        barDurationMs = 2_000L, recipeId = "C7", recipeName = "Loop-Roll Drop Slam",
        choreography = Vc108Choreography(technique = DjTechnique.LOOP_ROLL_DROP_SLAM),
    )

    private fun deck(start: Double) = DeckRenderSetupV1(
        regionStartSec = start, frameCount = 1_536_000, loopStartFrame = 0L, loopEndFrame = 0L,
        releaseAtFrame = null, knotFrames = listOf(0.0, 1_536_000.0), knotPositions = listOf(0.0, 1_536_000.0),
        runOn = false, stopAtMixSec = 32.0, prerollSec = 0.025, levelGain = 1f, fadeOutTrackSec = null,
    )

    private fun script(
        outGain: EnvelopeLane = EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GAIN, listOf(0.0, 15.99, 16.0, 32.0), listOf(1f, 1f, 0f, 0f)),
    ) = TransitionScriptV1(
        planId = "plan-12-C7", generation = 12L,
        outRegion = AudioRegionRef(DeckTarget.OUT, "out", 100_000L, 132_000L),
        inRegion = AudioRegionRef(DeckTarget.IN, "in", 30_000L, 62_000L),
        envelopes = listOf(
            outGain,
            EnvelopeLane(DeckTarget.IN, EnvelopeKind.GAIN, listOf(0.0, 8.0, 16.0), listOf(0f, 0.4f, 1f)),
            EnvelopeLane(DeckTarget.OUT, EnvelopeKind.ECHO_SEND, listOf(0.0), listOf(0f)),
            EnvelopeLane(DeckTarget.OUT, EnvelopeKind.HIGH_PASS_HZ, listOf(0.0, 15.0, 16.0), listOf(20f, 20f, 1500f)),
        ),
        renderGeometry = RenderGeometryV1(deck(100.0), deck(30.0), 32.0, 62.0, 8.0, 38.0, true),
        vc108Rack = Vc108RackConfig(
            beatSec = 0.5,
            outgoing = Vc108DeckConfig(lanes = listOf(Vc109AutomationLane(Vc109LaneKind.LR4_LOW_GAIN, listOf(0.0, 15.98, 16.0), listOf(1f, 1f, 0f)))),
        ),
    )

    private fun analysis(id: String, bpm: Double, key: String) = TrackAnalysisV3(
        trackId = id, durationMs = 215_000L, analysisLevel = AnalysisLevel.FULL, bpm = bpm, gridConfidence = 0.93f, keyCamelot = key,
    )

    private val fireTs = 1_700_000_000_000L

    private val nativeEvents = listOf(
        """{"ts":$fireTs,"seq":1,"ev":"mix.fire","outId":"out","inId":"in","stage":"executed","executionMarker":"native-takeover-observed","mode":"loop","path":"prepared","engine":"v2-native","level":"FESTIVAL","stems":4,"fxCount":3,"fallbackReason":"","plannedStartMs":99990,"actualStartMs":100012,"deltaMs":22}""",
        """{"ts":${fireTs + 32_000},"seq":2,"ev":"mix.complete","outId":"out","inId":"in","stage":"terminal","outcome":"completed","handoff":true,"tookOver":true,"reason":""}""",
        """{"ts":$fireTs,"seq":3,"ev":"mix.fire","outId":"other","inId":"elsewhere","stage":"executed","engine":"classic"}""",
    )

    /** Strike lands at fireTs + (16.0 - 0.012) s on the wall clock; high band falls 40 dB there. */
    private fun zapMeter(): List<OutputMeter.Row> {
        val landing = fireTs + 15_988L
        return (-30..30).map { k ->
            val wall = landing + k * 50L
            OutputMeter.Row("A", wall, 115_000L + k * 50L, "out", true, -12f, -14f, if (k < 0) -22f else -62f)
        } + (-30..30).map { k -> OutputMeter.Row("B", landing + k * 50L + 7L, 40_000L + k * 50L, "in", false, -120f, -120f, -120f) }
    }

    private fun input(
        script: TransitionScriptV1? = script(),
        events: List<String> = nativeEvents,
        meter: List<OutputMeter.Row> = zapMeter(),
        pill: String? = "Mixing · Loop-Roll Drop Slam",
    ) = MixFlagSummary.Input(
        appVersion = "1.10.1-mix+19", createdAtMs = fireTs + 40_000L, plan = plan(), script = script,
        outAnalysis = analysis("out", 124.0, "8A"), inAnalysis = analysis("in", 126.0, "9A"),
        pillLabel = pill, automixEvents = events, meter = meter,
    )

    @Test fun queuedStemWorkDoesNotDescribeTheDryRenderer() {
        val queued = """{"ts":$fireTs,"ev":"mix.stems","trackId":"out","stage":"window","status":"computed","elapsedMs":900}"""
        val summary = MixFlagSummary.build(input(events = nativeEvents + queued))
        assertTrue(summary.contains("stems OUT: none attached"))
        assertFalse(summary.contains("stems OUT: computed"))
    }

    @Test
    fun tenMillisecondCutIsFlaggedAbruptAndGentleLanesAreNot() {
        val reports = MixFlagSummary.laneReports(script(), plan(), strikeMix = 16.0).associateBy { it.label }
        val gain = reports.getValue("OUT gain")
        assertTrue(gain.abrupt)
        assertEquals(1.0, gain.maxStep, 1e-6)
        assertEquals(15.99, gain.stepAtSec, 0.002)
        assertEquals(listOf(1.0, 1.0, 0.0, 0.0, 0.0), gain.values)
        assertTrue("20 ms LR4 swap is 0.5 per 10 ms", reports.getValue("OUT LR4 low").abrupt)
        assertFalse("8 s fade-in", reports.getValue("IN gain").abrupt)
        assertFalse("1 s exponential HPF sweep", reports.getValue("OUT HPF Hz").abrupt)
    }

    @Test
    fun aTwentyMillisecondFaderStillTripsAndAHalfSecondFadeDoesNot() {
        fun abrupt(times: List<Double>) = MixFlagSummary.laneReports(
            script(EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GAIN, times, listOf(1f, 1f, 0f, 0f))), plan(), 16.0,
        ).first { it.label == "OUT gain" }.abrupt
        assertTrue(abrupt(listOf(0.0, 15.99, 16.01, 32.0)))   // 1 -> 0 in 20 ms = 0.5 per 10 ms
        assertFalse(abrupt(listOf(0.0, 15.75, 16.25, 32.0)))  // 500 ms ramp = 0.02 per 10 ms
    }

    @Test
    fun summaryFlagsTheCutNamesTheMoveAndStaysUnderEightyLines() {
        val text = MixFlagSummary.build(input())
        println(text)
        val lines = text.trimEnd().lines()
        assertTrue("lines=${lines.size}", lines.size <= 80)
        assertTrue(text.contains("app 1.10.1-mix+19"))
        assertTrue(text.contains("move: \"Mixing · Loop-Roll Drop Slam\""))
        assertTrue(text.contains("DJ level FESTIVAL"))
        assertTrue(text.contains("technique LOOP_ROLL_DROP_SLAM"))
        assertTrue(text.contains("OUT \"Out Song\" [out] bpm 124.00 (grid 0.93) key 8A analysis FULL"))
        assertTrue(text.contains("IN  \"In Song\" [in] bpm 126.00 (grid 0.93) key 9A analysis FULL"))
        val gainLine = lines.single { it.startsWith("OUT gain") }
        assertTrue(gainLine, gainLine.endsWith("ABRUPT") && gainLine.contains("@15.990s"))
        assertFalse(lines.single { it.startsWith("IN gain") }.contains("ABRUPT"))
        assertTrue(lines.any { it.startsWith("ABRUPT lanes: OUT gain") })
        assertTrue("constant lanes listed", lines.any { it.startsWith("constant within") && it.contains("OUT echo send") })
    }

    @Test
    fun timesAreGivenInMixAndTrackSecondsForBothDecks() {
        val text = MixFlagSummary.build(input())
        // exit: out 100 s; strike: mix 16, out 116, in 30 + 16 = 46; handover: mix 32, out 132, in 62.
        assertTrue(text.lines().single { it.startsWith("exit ") }.contains("100.000"))
        val strike = text.lines().single { it.startsWith("strike ") }
        assertTrue(strike, strike.contains("16.000") && strike.contains("116.000") && strike.contains("46.000"))
        val handover = text.lines().single { it.startsWith("handover ") }
        assertTrue(handover, handover.contains("32.000") && handover.contains("132.000") && handover.contains("62.000"))
        assertEquals(46.0, MixFlagSummary.trackSecAt(deck(30.0), 48_000, 16.0)!!, 1e-9)
        assertEquals(16.0, MixFlagSummary.mixSecAt(deck(30.0), 48_000, 46.0)!!, 1e-9)
    }

    @Test
    fun nativeRunIsReportedFromMixFireAndOtherPairsAreIgnored() {
        val text = MixFlagSummary.build(input())
        assertTrue(text.contains("EXECUTION route=NATIVE"))
        assertTrue(text.contains("executionMarker=native-takeover-observed"))
        assertTrue(text.contains("mix.complete"))
        assertFalse(text.contains("elsewhere"))
    }

    @Test
    fun classicFallbackAndWatchdogCarryTheirReasons() {
        val classic = listOf(
            """{"ts":$fireTs,"seq":1,"ev":"mix.classic.reason","reason":"native-renderer-unavailable","outId":"out","inId":"in","smart":true,"stage":"start-fade"}""",
            """{"ts":${fireTs + 10},"seq":2,"ev":"mix.fire","outId":"out","inId":"in","stage":"executed","executionMarker":"classic-fade-fired","engine":"classic","path":"classic","fallbackReason":"no renderer","actualStartMs":100000}""",
        )
        val text = MixFlagSummary.build(input(events = classic))
        assertTrue(text.contains("EXECUTION route=CLASSIC"))
        assertTrue(text.contains("classic: native-renderer-unavailable"))
        assertTrue(text.contains("fallback: no renderer"))

        val watchdog = classic + """{"ts":${fireTs + 5_000},"seq":3,"ev":"mix.watchdog","reason":"stalled-handover","outId":"out","inId":"in","path":"classic","remainingMs":900}"""
        val dog = MixFlagSummary.build(input(events = watchdog))
        assertTrue(dog.contains("route=WATCHDOG(classic)"))
        assertTrue(dog.contains("watchdog: stalled-handover"))

        assertTrue(MixFlagSummary.build(input(events = emptyList())).contains("route=UNKNOWN"))
    }

    @Test
    fun thermalDeferralIsListedAsAReasonAndNotUnknown() {
        val deferred = listOf(
            """{"ts":$fireTs,"seq":1,"ev":"engine.thermal_deferred","outId":"out","inId":"in","step":"UPGRADE","detail":"step=UPGRADE prepMs=0 exitLeadMs=null"}""",
        )
        val text = MixFlagSummary.build(input(events = deferred))
        assertTrue(text.contains("engine: thermal_deferred step=UPGRADE prepMs=0 exitLeadMs=null"))
        assertTrue(text.contains("EXECUTION route=ENGINE (THERMAL DEFERRED)"))
        assertFalse(text.contains("route=UNKNOWN"))
    }

    @Test
    fun telemetryV3FailureSurfacesAsFailedRoute() {
        val failed = """{"schema":3,"engine":"3.0.0","timestampMs":$fireTs,"eventType":"MIX_FAILED","planId":"plan-12-C7","generation":12,"state":"FAILED","reason":null,"detail":"renderer-threw"}"""
        val text = MixFlagSummary.build(input().copy(telemetryV3 = listOf(failed), automixEvents = emptyList()))
        assertTrue(text.contains("EXECUTION route=FAILED"))
        assertTrue(text.contains("mix.failed: renderer-threw"))
        // An undecodable line must not crash the summary.
        assertTrue(MixFlagSummary.build(input().copy(telemetryV3 = listOf("not json", "{}"))).contains("BitChord mix flag"))
    }

    @Test
    fun landingWindowShowsAThirtyFiveDbHighBandDropAsText() {
        val text = MixFlagSummary.build(input())
        val lines = text.lines()
        val high = lines.single { it.startsWith("high ") }
        assertTrue(high, high.contains("-22") && high.contains("-62"))
        assertTrue(text, text.contains("ABRUPT output drops (>= 20 dB in 100 ms): high -40 dB within 100 ms from t="))
        assertFalse(lines.single { it.startsWith("low ") }.contains("-62"))
        assertTrue(text.contains("OUTPUT METER: 122 blocks of 50 ms (Ax61 Bx61)"))
    }

    @Test
    fun withoutAFireEventTheWindowIsExplainedNotInvented() {
        val text = MixFlagSummary.build(input(events = emptyList()))
        assertTrue(text.contains("landing window: unavailable"))
    }

    @Test fun asynchronousStandbySilenceCannotFabricateOutputDrops() {
        val landing = fireTs + 15_988L
        val rows = (-20..20).flatMap { k ->
            listOfNotNull(
                if (k % 2 == 0) OutputMeter.Row("A", landing + k * 50L, 0, "out", true, -12f, -14f, -22f) else null,
                OutputMeter.Row("B", landing + k * 50L + 7, 0, "in", false, -120f, -120f, -120f),
            )
        }
        val text = MixFlagSummary.build(input(meter = rows))
        assertFalse(text, text.contains("ABRUPT output drops"))
        for (band in listOf("low ", "mid ", "high "))
            assertFalse(text, text.lines().single { it.startsWith(band) }.contains("-99"))
    }

    @Test fun bothSinksDroppingStillReportsTheRealHole() {
        val landing = fireTs + 15_988L
        val rows = (-20..20).flatMap { k -> listOf("A", "B").map { sink ->
            val db = if (k < 0) -15f else -120f
            OutputMeter.Row(sink, landing + k * 50L, 0, "song", true, db, db, db)
        } }
        assertTrue(MixFlagSummary.build(input(meter = rows)).contains("ABRUPT output drops"))
    }

    @Test fun sinkPowerIsSummedOnceAndStaleBlocksExpire() {
        val rows = listOf(
            OutputMeter.Row("A", 10_000, 0, "out", true, -12f, -12f, -12f),
            OutputMeter.Row("B", 10_050, 0, "in", true, -12f, -12f, -12f),
        )
        val merged = MixFlagSummary.mergedOutputPower(rows.reversed(), 200, 5)
        val db = 10 * kotlin.math.log10(merged.getValue(201)[0])
        assertEquals(-8.9897, db, .0001)
        assertFalse(merged.containsKey(204))
    }

    @Test
    fun missingPlanOrScriptDegradesInsteadOfThrowing() {
        val noPlan = MixFlagSummary.build(input().copy(plan = null, script = null))
        assertTrue(noPlan.contains("No transition plan was retained"))
        val noScript = MixFlagSummary.build(input(script = null))
        assertTrue(noScript.contains("LANES: no script retained"))
    }

    @Test
    fun meterCsvHasOneLinePerBlockWithQuotedMediaIds() {
        val csv = MixFlagSummary.meterCsv(
            listOf(OutputMeter.Row("A", 1700000000050L, 1200L, "id,with\"quote", true, -12.34f, -20f, -120f)),
        ).lines()
        assertEquals("sink,wall_ms,pos_ms,media_id,audible,low_dbfs,mid_dbfs,high_dbfs", csv[0])
        assertEquals("A,1700000000050,1200,\"id,with\"\"quote\",1,-12.3,-20.0,-120.0", csv[1])
        assertNotNull(csv.getOrNull(2))
    }
}
