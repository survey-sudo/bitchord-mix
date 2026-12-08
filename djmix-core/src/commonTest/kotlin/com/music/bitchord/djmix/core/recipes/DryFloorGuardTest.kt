package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.*
import kotlin.test.*

class DryFloorGuardTest {
    private fun floor(): TransitionScriptV1 {
        val bands = Vc109LaneKind.entries.filter { it.nativeId in 20..23 }.map { kind ->
            Vc109AutomationLane(kind, listOf(0.0, 4.0), listOf(1f, 1f))
        }
        return TransitionScriptV1(planId = "floor", generation = 1,
            outRegion = AudioRegionRef(DeckTarget.OUT, "out", 0, 4_000),
            inRegion = AudioRegionRef(DeckTarget.IN, "in", 0, 4_000),
            djLevel = DjLevel.CLUB, recipeId = "S2", archetypeTechnique = DjTechnique.PHRASE_BLEND,
            vc108Rack = Vc108RackConfig(beatSec = .5, unified = true,
                outgoing = Vc108DeckConfig(lanes = bands), incoming = Vc108DeckConfig(lanes = bands)),
            envelopes = listOf(
                EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GAIN, listOf(0.0, 4.0), listOf(1f, 0f)),
                EnvelopeLane(DeckTarget.IN, EnvelopeKind.GAIN, listOf(0.0, 4.0), listOf(0f, 1f)),
            ))
    }

    @Test fun dryUnifiedFloorNeedsNoDecorativeDspMovement() {
        for (level in DjLevel.entries) for (technique in listOf(
            null, DjTechnique.PHRASE_BLEND, DjTechnique.CLEAN_PHRASE_HANDOVER, DjTechnique.BREATH_CROSSFADE,
        )) {
            assertNull(ForbiddenFxGuard.refusal(floor().copy(djLevel = level, archetypeTechnique = technique)),
                "$level/$technique dry Tier-0 must not need decorative DSP")
        }
    }

    @Test fun creativeIdentityCannotMasqueradeAsAUnityFloor() {
        for (technique in DjTechnique.entries.filter { it.festivalRecipeId != null } + listOf(
            DjTechnique.RISER_BUILD_DROP, DjTechnique.DUB_ECHO_FREEZE,
        )) {
            val script = floor().copy(recipeId = technique.trueDjRecipeId, archetypeTechnique = technique)
            assertEquals("forbidden_flat_rack", ForbiddenFxGuard.refusal(script), "$technique unity stub")
        }
    }

    @Test fun dryFloorDoesNotPermitProductBannedProcessorsOrRecipeAliases() {
        val script = floor()
        for (fx in listOf(
            ScriptFxParams(brake = BrakeFxParams(enabled = true)),
            ScriptFxParams(spinback = SpinbackFxParams(enabled = true)),
            ScriptFxParams(tapeStop = TapeStopFxParams(enabled = true)),
        )) assertNotNull(ForbiddenFxGuard.refusal(script.copy(fxParams = fx)))
        for (id in ForbiddenFxGuard.bannedRecipeIds)
            assertNotNull(ForbiddenFxGuard.refusal(script.copy(recipeId = id)))
        assertEquals("forbidden_unguarded_rack", ForbiddenFxGuard.refusal(script.copy(
            vc108Rack = script.vc108Rack!!.copy(unified = false))))
    }
}
