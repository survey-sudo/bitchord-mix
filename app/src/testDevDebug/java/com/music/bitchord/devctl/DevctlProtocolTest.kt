package com.music.bitchord.devctl

import com.music.bitchord.djmix.core.contracts.*
import org.junit.Assert.*
import org.junit.Test

class DevctlProtocolTest {
    @Test fun allDocumentedActionsAreAccepted() {
        for (action in DevctlRequest.ACTIONS - setOf("pair", "next", "override", "reset-analysis", "seek-before", "configure")) DevctlRequest(action).validate()
        DevctlRequest("pair", outId = "A", inId = "B").validate()
        DevctlRequest("next", mediaId = "B").validate()
        DevctlRequest("reset-analysis", confirm = true).validate()
        DevctlRequest("seek-before", seconds = 5.0, planId = "p").validate()
    }

    @Test fun explicitConfigurationUsesBoundedSettingsWithoutImplicitDefaultChanges() {
        DevctlRequest("configure", automix = true, energyAuto = true).validate()
        DevctlRequest("configure", automix = false, energy = 85).validate()
        assertNull(DevctlRequest("status").automix)
        assertNull(DevctlRequest("pair", outId = "A", inId = "B").energy)
        for (request in listOf(DevctlRequest("configure"), DevctlRequest("configure", energy = 101),
            DevctlRequest("configure", energy = 40, energyAuto = true))) {
            try { request.validate(); fail(request.toString()) } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun badRequestsFailBeforeEffects() {
        for (request in listOf(DevctlRequest("unknown"), DevctlRequest("search", limit = 501),
            DevctlRequest("pair"), DevctlRequest("next"), DevctlRequest("seek", seconds = Double.NaN),
            DevctlRequest("seek-before", seconds = -1.0, planId = "p"), DevctlRequest("reset-analysis"),
            DevctlRequest("override", rank = 2), DevctlRequest("override", rank = 0, planId = "a"),
            DevctlRequest("override", rank = 2, recipe = "S1", planId = "a"))) {
            try { request.validate(); fail(request.toString()) } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun selectionNeverReordersOrRescoresThePortfolio() {
        val plans = listOf(plan("a", "S1"), plan("b", "C2"), plan("c", "S5"))
        val before = plans.toList()
        assertSame(plans[1], selectDevctlCandidate(plans, DevctlRequest("override", rank = 2, planId = "a")))
        assertSame(plans[2], selectDevctlCandidate(plans, DevctlRequest("override", recipe = "S5", planId = "a")))
        assertEquals(before, plans)
        try { selectDevctlCandidate(plans, DevctlRequest("override", recipe = "absent", planId = "a")); fail() }
        catch (_: IllegalStateException) { }
    }

    @Test fun explicitOverrideMarkerSurvivesFlagPlanSerializationWithoutChangingMusicOrScores() {
        val plan = plan("b", "C2")
        val marked = markDevctlOverride(plan, DevctlRequest("override", rank = 2, planId = "a"), 123L)
        assertEquals(plan, marked.copy(placementReasons = plan.placementReasons))
        val encoded = DevctlRequest.json.encodeToString(TransitionPlanV1.serializer(), marked)
        val decoded = DevctlRequest.json.decodeFromString(TransitionPlanV1.serializer(), encoded)
        assertEquals(marked, decoded)
        assertTrue(decoded.placementReasons.last().contains("DEVCTL_OVERRIDE adb rank=2 at=123 originalPlan=a rankingUnchanged=true"))
    }

    private fun plan(id: String, recipe: String) = TransitionPlanV1(
        planId = id, generation = 1, outTrackId = "A", inTrackId = "B", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 100000, frozenEntryMs = 0,
        swapDownbeatMs = 104000, overlapDurationMs = 8000, barDurationMs = 2000,
        recipeId = recipe, recipeName = recipe, topScores = listOf(CandidateScoreSummary(recipe, recipe, .7, parts = mapOf("fit" to .7))),
    )
}
