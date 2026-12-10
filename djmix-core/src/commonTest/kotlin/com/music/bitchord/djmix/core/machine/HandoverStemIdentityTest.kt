package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The session that played is the session described, through the handover and not only up to it. */
class HandoverStemIdentityTest {
    private val pair = PairKey("out", "in")
    private val wishList = StemKind.entries.map { DeckStemRequirement(DeckTarget.OUT, it) }.toSet()

    private fun plan(attached: Set<DeckStemRequirement>?) = TransitionPlanV1(
        planId = "p", generation = 1, outTrackId = "out", inTrackId = "in", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.BRIDGE, frozenExitMs = 100_000, frozenEntryMs = 4_000, swapDownbeatMs = 108_000,
        overlapDurationMs = 16_000, barDurationMs = 2_000, recipeId = "C3", recipeName = "Acapella Ride",
        requiredStems = wishList, attachedStems = attached,
    )

    @Test fun aDryRunningSessionIsStillDryWhenTheHandoverBegins() {
        val p = plan(attached = emptySet())
        val running = MixState.Running(pair, 1, p.djLevel, p, startedAtMs = 100_000, usingNoStemVariant = true)
        val (handing, effects) = MixMachine.reduce(running, MixEvent.Tick(p.frozenExitMs + p.overlapDurationMs, true))
        val state = assertIs<MixState.HandingOver>(handing)
        val telemetry = effects.filterIsInstance<MixEffect.Emit>().map { it.telemetry }.single { it.eventType == TelemetryEventType.MIX_HANDOVER }
        assertEquals("stems=none", telemetry.detail, "telemetry says what the status line says")
        assertTrue(state.usingNoStemVariant)
        assertTrue(state.usesNoStemVariant, "one reading of the flag for every consumer")
        assertEquals(emptySet(), state.plan.attachedStems, "the plan keeps the session's attachment, not its wish list")
    }

    @Test fun aStemSessionStaysAStemSessionThroughTheHandover() {
        val p = plan(attached = wishList)
        val running = MixState.Running(pair, 1, p.djLevel, p, startedAtMs = 100_000, usingNoStemVariant = false)
        val handing = assertIs<MixState.HandingOver>(MixMachine.reduce(running, MixEvent.Tick(116_000, true)).first)
        assertFalse(handing.usesNoStemVariant)
        assertEquals(wishList, handing.plan.attachedStems)
        val telemetry = MixMachine.reduce(running, MixEvent.Tick(116_000, true)).second
            .filterIsInstance<MixEffect.Emit>().map { it.telemetry }.single { it.eventType == TelemetryEventType.MIX_HANDOVER }
        assertEquals("stems=" + wishList.joinToString("+") { "${it.deck.name}:${it.stem.name}" }, telemetry.detail)
    }

    @Test fun aLateStemUpgradeReplacesAStemlessReadyPlanOnlyBeforeArming() {
        val stemless = plan(attached = emptySet()).copy(planId = "stemless", recipeId = "S2", recipeName = "Bass Swap",
            requiredStems = emptySet(), frozenExitMs = 200_000, swapDownbeatMs = 208_000)
        val upgrade = stemless.copy(planId = "stem-upgrade", recipeId = "C3", recipeName = "Acapella Ride", requiredStems = wishList)
        val event = MixEvent.PlanUpgradeReady(stemless.planId, upgrade, 1, usedNoStemVariant = false)

        val ready = MixState.Ready(pair, 1, stemless.djLevel, stemless, rendererPrepared = true, lastPositionMs = 10_000)
        assertEquals("stem-upgrade", assertIs<MixState.Ready>(MixMachine.reduce(ready, event).first).plan.planId)

        val armed = MixState.Armed(pair, 1, stemless.djLevel, stemless, lastPositionMs = 190_000)
        val (after, effects) = MixMachine.reduce(armed, event)
        assertEquals(armed, after, "identity never swaps after arming")
        assertTrue(effects.isEmpty())
        val late = ready.copy(lastPositionMs = 185_000)
        assertEquals(late, MixMachine.reduce(late, event).first, "nor inside the commit lead")
    }

    @Test fun anUnbuiltPlanSaysNothingAboutAttachment() {
        assertNull(plan(attached = null).attachedStems)
        assertFalse(MixState.Idle().usesNoStemVariant)
    }
}
