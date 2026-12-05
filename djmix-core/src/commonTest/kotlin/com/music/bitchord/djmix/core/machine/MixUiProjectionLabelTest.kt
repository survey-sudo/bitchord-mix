package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlin.test.Test
import kotlin.test.assertEquals

class MixUiProjectionLabelTest {
    private val pair = PairKey(outTrackId = "out-A", inTrackId = "in-A")
    private val config = MixMachineConfig()

    private fun plan(name: String, technique: DjTechnique? = null) = TransitionPlanV1(
        planId = "plan-ui", generation = 1L, outTrackId = "out-A", inTrackId = "in-A",
        djLevel = DjLevel.FESTIVAL, geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = 180_000L, frozenEntryMs = 164_000L, swapDownbeatMs = 180_000L,
        overlapDurationMs = 16_000L, barDurationMs = 2_000L,
        recipeId = "F11", recipeName = name,
        choreography = technique?.let { Vc108Choreography(technique = it) },
    )

    private fun running(p: TransitionPlanV1) =
        MixUiProjection.uiStateFor(MixState.Running(pair, 1L, DjLevel.FESTIVAL, p, startedAtMs = 160_000L, lastPositionMs = 160_000L), config)

    @Test
    fun namedMoveIsShownAsIs() {
        assertEquals("Mixing · Loop Roll Drop Slam", running(plan("Loop Roll Drop Slam", DjTechnique.LOOP_ROLL_DROP_SLAM)).chipText)
    }

    @Test
    fun genericRecipeNameFallsBackToTechniqueName() {
        assertEquals("Mixing · Vocal Relay", running(plan("Crossfade", DjTechnique.VOCAL_RELAY)).chipText)
        assertEquals("Mixing · Polyrhythmic Drop Bridge",
            running(plan("Classic crossfade", DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)).chipText)
        assertEquals("Mixing · Crossfade", running(plan("Crossfade")).chipText)
    }
}
