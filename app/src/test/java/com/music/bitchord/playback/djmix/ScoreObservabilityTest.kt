package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.playback.djmix.diagnostics.DiagnosticsBundler
import com.music.bitchord.playback.djmix.diagnostics.TelemetryV3Writer
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.util.zip.ZipFile

class ScoreObservabilityTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun track(id: String) = TrackAnalysisV3(trackId = id, contentHash = "hash-$id", durationMs = 180_000,
        analysisLevel = AnalysisLevel.FULL, bpm = 120.0, gridConfidence = .95f,
        beatsMs = (0..359).map { it * 500L }, downbeatsMs = (0..89).map { it * 2000L },
        vocalPresence50fps = List(9000) { 0f }, energyCurve = List(180) { .7f },
        structure = SongStructureV3(sections = listOf(StructureSectionV3(0, 180_000, type = SectionType.INSTRUMENTAL, energy = .7f)),
            phrases = (0..11).map { PhraseBoundaryV3(it * 16000L, it * 8) }))
    private fun plan() = requireNotNull(PairPlanner.planPortfolio(PlannerRequest(1, track("a"), track("b"),
        djLevel = DjLevel.CLUB, mixEnergy = 55, positionMs = 30_000, preferNoStemVariant = true)).winner)

    @Test fun rankedScoresReconstructMusicalWithoutTasteAndLegacyInjectionIsNeutral() {
        val out = track("a"); val incoming = track("b")
        val req = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, mixEnergy = 55, positionMs = 30_000, preferNoStemVariant = true)
        val neutral = PairPlanner.planPortfolio(req)
        val stale = PairPlanner.planPortfolio(req.copy(tasteWeights = mapOf("C2" to .30, "F1" to -.05)))
        assertEquals(neutral, stale)
        for (p in neutral.candidates) for (s in p.topScores + p.candidateEvidence!!.assumed) {
            assertEquals(0.0, s.parts.getValue("taste"), 0.0)
            assertEquals(s.score, s.parts.getValue("musical") + s.parts.getValue("taste"), 1e-12)
            val v = s.parts
            val fit = .30*v.getValue("acoustic") + .18*v.getValue("phrase") + .20*v.getValue("vocal") +
                .12*v.getValue("harmony") + .10*v.getValue("energy") + .10*v.getValue("tempo") + v.getValue("song") +
                listOf("compact", "entry", "opening", "simulatedEnergyCost", "harmonyCost", "dualVocalCost", "liftCost", "arrival", "grooveContinuity").sumOf { v.getValue(it) }
            assertEquals(fit + v.getValue("tilt"), v.getValue("musical"), 1e-12)
        }
    }

    @Test fun planFlagAndTelemetryCarryIdenticalFrozenScoreAndReason() {
        val plan = plan()
        val root = kotlin.io.path.createTempDirectory("r8-scores").toFile()
        try {
            val writer = TelemetryV3Writer(root.resolve("telemetry"))
            for (type in listOf(TelemetryEventType.MIX_PLAN_FROZEN, TelemetryEventType.MIX_READY, TelemetryEventType.MIX_DONE)) {
                assertTrue(writer.write(MixTelemetryV3(timestampMs = 1, eventType = type, state = "READY",
                    planId = plan.planId, generation = plan.generation).withFrozenScore(plan)))
            }
            val bundle = requireNotNull(DiagnosticsBundler(root.resolve("reports")).bundle(plan = plan, telemetry5min = writer.recentLines()))
            ZipFile(bundle).use { zip ->
                val restored = json.decodeFromString(TransitionPlanV1.serializer(), zip.getInputStream(zip.getEntry("plan.json")).reader().readText())
                val summary = zip.getInputStream(zip.getEntry("summary.txt")).reader().readText()
                assertEquals(plan.scoreParts, restored.scoreParts)
                assertTrue(summary.contains("musical=${plan.scoreParts.getValue("musical")}"))
                assertTrue(summary.contains("taste=0.0 reason=legacy_bypassed"))
                assertTrue(summary.contains("tasteReason=legacy_bypassed"))
                for (event in writer.recentRecords()) {
                    assertEquals(restored.scoreParts, event.scoreParts)
                    assertEquals(restored.personalization, event.personalization)
                    assertEquals(plan.planId, event.planId); assertEquals(plan.generation, event.generation)
                }
            }
            val foreign = MixTelemetryV3(timestampMs = 1, eventType = TelemetryEventType.MIX_READY, state = "READY", planId = "other", generation = 1)
            assertNull(foreign.withFrozenScore(plan).scoreParts)
        } finally { root.deleteRecursively() }
    }

    @Test fun olderPlansAndTelemetryDecodeWithSafeDefaults() {
        val old = json.encodeToString(TransitionPlanV1.serializer(), plan()).replace(Regex("\\\"scoreParts\\\":\\{[^}]*},"), "")
        assertEquals("legacy_bypassed", json.decodeFromString(TransitionPlanV1.serializer(), old).personalization.reason)
        val event = json.decodeFromString(MixTelemetryV3.serializer(), """{"timestampMs":1,"eventType":"MIX_READY","state":"READY","futureField":42}""")
        assertNull(event.scoreParts); assertNull(event.personalization)
    }
}
