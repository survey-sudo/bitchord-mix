package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.StemKind as CoreStemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.smart.StemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stems are "ready" when the exact kinds exist for the plan's own windows on its own tracks; nothing else counts. */
class StemReadinessTest {
    private val allKinds = CoreStemKind.entries.map { DeckStemRequirement(DeckTarget.OUT, it) }.toSet()

    private fun plan(stems: Set<DeckStemRequirement>) = TransitionPlanV1(
        planId = "p", generation = 1, outTrackId = "A", inTrackId = "B", djLevel = DjLevel.FESTIVAL,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 160_000, frozenEntryMs = 8_000,
        swapDownbeatMs = 168_000, overlapDurationMs = 16_000, barDurationMs = 2_000,
        recipeId = "C3", recipeName = "Acapella Ride", requiredStems = stems,
    )

    private fun readiness(has: (String, Double, Double, Collection<StemKind>) -> Boolean) =
        StemWindowPlanner.stemReadiness(8_000, { 240.0 }) { id, _, start, end, kinds -> has(id, start, end, kinds) }

    @Test fun aWindowThatCoversThePlansOwnOverlapWithEveryRequiredKindIsReady() {
        val ready = readiness { id, start, end, kinds ->
            id == "A" && start <= 158.0 && end >= 178.0 && kinds.toSet() == StemKind.entries.toSet()
        }
        assertTrue(ready.ready(plan(allKinds)))
    }

    @Test fun anUnrelatedCachedWindowOnTheSameTrackIsNotReadiness() {
        // The old probe accepted any 12 s window in the outro zone of either track.
        val ready = readiness { _, start, end, _ -> start >= 0.0 && end <= 12.0 }
        assertFalse(ready.ready(plan(allKinds)))
    }

    @Test fun aMissingKindIsNotReady() {
        val ready = readiness { _, _, _, kinds -> kinds.all { it == StemKind.VOCALS || it == StemKind.OTHER } }
        assertFalse("drums and bass were required", ready.ready(plan(allKinds)))
    }

    @Test fun eachDeckIsCheckedOnItsOwnTrackAndWindow() {
        val both = setOf(DeckStemRequirement(DeckTarget.OUT, CoreStemKind.DRUMS), DeckStemRequirement(DeckTarget.IN, CoreStemKind.DRUMS))
        val asked = mutableListOf<Triple<String, Double, Double>>()
        val ready = readiness { id, start, end, _ -> asked += Triple(id, start, end); true }
        assertTrue(ready.ready(plan(both)))
        assertEquals(setOf("A", "B"), asked.map { it.first }.toSet())
        val out = asked.first { it.first == "A" }
        val incoming = asked.first { it.first == "B" }
        assertTrue("A's window is around its exit", out.second in 140.0..160.0 && out.third in 176.0..200.0)
        assertTrue("B's window is around its entry", incoming.second <= 8.0 && incoming.third in 24.0..40.0)
    }

    @Test fun anIncomingOnlyRequirementNeverAsksAboutTheOutgoingTrack() {
        val asked = mutableListOf<String>()
        val ready = readiness { id, _, _, _ -> asked += id; true }
        assertTrue(ready.ready(plan(setOf(DeckStemRequirement(DeckTarget.IN, CoreStemKind.VOCALS)))))
        assertEquals(listOf("B"), asked)
    }

    @Test fun aPlanNeedingNoStemsIsTriviallyReadyAndAnUnknownDurationIsNot() {
        assertTrue(readiness { _, _, _, _ -> false }.ready(plan(emptySet())))
        val unknown = StemWindowPlanner.stemReadiness(8_000, { Double.NaN }) { _, _, _, _, _ -> true }
        assertFalse(unknown.ready(plan(allKinds)))
    }
}
