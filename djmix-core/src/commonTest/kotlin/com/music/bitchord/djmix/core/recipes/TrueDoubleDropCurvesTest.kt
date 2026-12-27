package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.*
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TrueDoubleDropCurvesTest {

    private fun plan(stamped: Boolean, energy: Int = 85, clash: Boolean = false, tunnel: Boolean = false) = TransitionPlanV1(
        planId = "true-dd-test", generation = 1, outTrackId = "a", inTrackId = "b",
        djLevel = DjLevel.FESTIVAL, mixEnergy = energy, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 144_000, frozenEntryMs = 23_000, swapDownbeatMs = 160_000,
        overlapDurationMs = 40_000, barDurationMs = 2_000,
        recipeId = "F8", recipeName = "Double Drop",
        recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0,
            "incomingBeatSec" to .47619) + if (stamped) mapOf(
            ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM to 1.0,
            ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM to 1.0) +
            (if (clash) mapOf(ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM to 1.0) else emptyMap()) +
            (if (tunnel) mapOf(ForbiddenFxGuard.DOUBLE_DROP_TUNNEL_PARAM to 1.0) else emptyMap())
            else emptyMap(),
        choreography = Vc108Choreography(DjTechnique.DOUBLE_DROP, outgoingRate = 1.0,
            incomingRate = 120.0 / 126.0, approachSeconds = 0.0, beatMatched = true,
            tempoGlide = SharedTempoGlide(120.0, 1.0, 120.0 / 126.0, 0.0, 24.0)),
    )

    private fun curves(stamped: Boolean, energy: Int = 85, clash: Boolean = false, tunnel: Boolean = false): ClubEngineCurves {
        val plan = plan(stamped, energy, clash, tunnel)
        return ClubEngineCurves(plan, requireNotNull(plan.choreography))
    }

    private fun at(lane: EnvelopeLane, t: Double): Float = ChoreoGuard.evaluateLaneAt(lane, t)

    private fun rackAt(lane: Vc109AutomationLane, t: Double): Float {
        if (t <= lane.timesSec.first()) return lane.values.first()
        for (index in 1 until lane.timesSec.size) {
            if (t <= lane.timesSec[index]) {
                val u = ((t - lane.timesSec[index - 1]) /
                    (lane.timesSec[index] - lane.timesSec[index - 1]).coerceAtLeast(1e-9)).toFloat()
                return lane.values[index - 1] + (lane.values[index] - lane.values[index - 1]) * u
            }
        }
        return lane.values.last()
    }

    @Test fun scheduledGateChopsTwoBarsBeforeTheStrike() {
        val curves = curves(stamped = true)
        val gate = curves.creativeFxLanes().single { it.kind == EnvelopeKind.GATE_DEPTH && it.deck == DeckTarget.OUT }
        val bar = 4 * curves.beat
        val nonzero = gate.timesSec.zip(gate.values).filter { it.second > 0f }
        assertTrue(nonzero.first().first >= curves.strike - 3 * bar - 1e-6,
            "gate opens at bar -3: ${nonzero.first().first} vs ${curves.strike - 3 * bar}")
        assertTrue(nonzero.last().first <= curves.strike - bar + 1e-6,
            "gate closes at bar -1: ${nonzero.last().first} vs ${curves.strike - bar}")
        assertEquals(.95f, gate.values.max(), 1e-4f)
        assertTrue(at(gate, curves.strike - 2.5 * bar) in .45f.. .75f,
            "8ths deepen through bar -3: ${at(gate, curves.strike - 2.5 * bar)}")
        assertTrue(at(gate, curves.strike - 1.5 * bar) in .78f.. .95f,
            "16ths deepen through bar -2: ${at(gate, curves.strike - 1.5 * bar)}")
        assertEquals(0f, at(gate, curves.strike), 1e-6f)
        val params = curves.creativeFxParams().gate
        assertNotNull(params)
        assertEquals(2f, params.divisionStepsPerBeat)
        assertEquals(false, params.isStutter)
        assertEquals(.95f, params.depthPeak, 1e-4f)
        // The scheduled chop does not depend on the energy dial.
        val quietGate = curves(stamped = true, energy = 0).creativeFxLanes()
            .single { it.kind == EnvelopeKind.GATE_DEPTH }
        assertEquals(.95f, quietGate.values.max(), 1e-4f)
    }

    @Test fun clashingKeysShapeEasesInAndRidesTopOnly() {
        val curves = curves(stamped = true, clash = true)
        val bar = 4 * curves.beat
        // B is muffled at first and opens step by step, fully open from the strike.
        val inFilter = assertNotNull(curves.filterLane(DeckTarget.IN))
        assertEquals(EnvelopeKind.LOW_PASS_HZ, inFilter.kind)
        assertEquals(700f, at(inFilter, curves.strike - 4 * bar), 1f)
        assertEquals(1800f, at(inFilter, curves.strike - 2 * bar), 1f)
        assertEquals(20000f, at(inFilter, curves.strike + bar), 1f)
        // A rides top-only after the drop: HPF 1700 -> 2300 by bar 8 -> 5000 at release.
        val outFilter = assertNotNull(curves.filterLane(DeckTarget.OUT))
        assertEquals(1700f, at(outFilter, curves.strike), 1.0f)
        assertEquals(2300f, at(outFilter, curves.strike + 8 * bar), 25f)
        assertEquals(5000f, at(outFilter, curves.release), 1e-3f)
        // No sudden reveal: B never jumps by more than 6 dB in half a beat up to the drop, and no air gap.
        val inFader = curves.fader(DeckTarget.IN)
        val outFader = curves.fader(DeckTarget.OUT)
        val heard = generateSequence(curves.strike - 7 * bar) { it + curves.beat / 2 }.takeWhile { it <= curves.strike }.toList()
        for ((a, b) in heard.zipWithNext()) {
            assertTrue(at(inFader, a) > .1f && at(outFader, a) > .1f, "both songs sound at $a")
            assertTrue(at(inFader, b) / at(inFader, a) in .9f..2f, "B moves smoothly at $b")
        }
        assertEquals(1.259f, at(outFader, curves.strike), 1e-3f)
        val inLow = curves.rackLanes(DeckTarget.IN).single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertEquals(0f, rackAt(inLow, curves.strike - .5 * curves.beat), 1e-3f, "B's bass belongs to the drop")
        assertEquals(1f, rackAt(inLow, curves.strike), 1e-3f)
        assertEquals(.38f, curves.creativeFxLanes().single { it.kind == EnvelopeKind.GATE_DEPTH }.values.max(), 1e-3f)
        // M1 rebalance: B bands boosted over the drop (approved balance), easing to
        // unity by the release; A top bands carry over it (2.5 at the strike).
        val lowMid = curves.rackLanes(DeckTarget.IN)
            .single { it.kind == Vc109LaneKind.LR4_LOW_MID_GAIN }
        assertEquals(1.77f, rackAt(lowMid, curves.strike), 1e-3f)
        assertEquals(1.70f, rackAt(lowMid, curves.strike + 4 * bar), 1e-3f)
        assertEquals(1.53f, rackAt(lowMid, curves.strike + 8 * bar), 1e-3f)
        assertEquals(1f, rackAt(lowMid, curves.release), 1e-3f)
        val outHighMid = curves.rackLanes(DeckTarget.OUT)
            .single { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
        assertEquals(1.95f, rackAt(outHighMid, curves.strike), 1e-3f)
        assertEquals(1f, rackAt(outHighMid, curves.release), 1e-3f)
    }

    @Test fun tunnelKeepsTheIncomingSongMuffledUpToTheDrop() {
        val curves = curves(stamped = true, clash = true, tunnel = true)
        val bar = 4 * curves.beat
        val inFilter = assertNotNull(curves.filterLane(DeckTarget.IN))
        assertEquals(EnvelopeKind.LOW_PASS_HZ, inFilter.kind)
        assertEquals(520f, at(inFilter, curves.strike - bar), 1f)
        assertTrue(at(inFilter, curves.strike - .2 * curves.beat) < 3_400f)
        assertEquals(20000f, at(inFilter, curves.strike), 1f)
        // A's top sinks into the hall and returns with the drop.
        val air = curves.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.LR4_AIR_GAIN }
        assertEquals(.03f, rackAt(air, curves.strike - .5 * curves.beat), 1e-3f)
        assertEquals(2.25f, rackAt(air, curves.strike), 1e-3f)
        val hall = curves.landingSend(EnvelopeKind.REVERB_SEND)
        assertEquals(.8f, at(hall, curves.strike - curves.beat), 1e-3f)
        assertEquals(0f, at(hall, curves.strike + bar), 1e-3f)
        assertEquals(0f, curves(stamped = true, clash = true).landingSend(EnvelopeKind.REVERB_SEND).values.max())
    }

    @Test fun unstampedPlansKeepBuildCLanesExactly() {
        // Scope pin: without the stamp no ride/headroom/clash shape may leak into the lanes.
        val curves = curves(stamped = false)
        val bar = 4 * curves.beat
        val outFader = curves.fader(DeckTarget.OUT)
        val inFader = curves.fader(DeckTarget.IN)
        assertEquals(1f, at(outFader, 0.0), 1e-4f)
        assertEquals(1f, at(outFader, curves.strike - 4 * bar), 1e-4f)
        assertEquals(.82f, at(outFader, curves.strike), 1e-3f)
        assertEquals(1f, at(inFader, curves.strike), 1e-4f)
        assertEquals(1f, at(inFader, curves.release), 1e-4f)
        val gate = curves.creativeFxLanes().firstOrNull { it.kind == EnvelopeKind.GATE_DEPTH }
        assertTrue((gate?.values?.max() ?: 0f) <= ForbiddenFxGuard.GATE_SWELL_MAX_PEAK,
            "unstamped gate stays the legacy swell")
    }

    @Test fun unstampedDoubleDropKeepsTheLegacySwellGate() {
        val curves = curves(stamped = false)
        val gate = curves.creativeFxLanes().firstOrNull { it.kind == EnvelopeKind.GATE_DEPTH }
        assertTrue((gate?.values?.max() ?: 0f) <= ForbiddenFxGuard.GATE_SWELL_MAX_PEAK,
            "legacy swell stays in its energy-scaled bounds")
        assertTrue(at(curves.fader(DeckTarget.OUT), curves.strike - .25 * curves.beat) > 0f,
            "no air gap without the stamp")
    }

    @Test fun muffledPreRollAirAndMidLeadTrade() {
        val curves = curves(stamped = true)
        val bar = 4 * curves.beat
        val inFader = curves.fader(DeckTarget.IN)
        val outFader = curves.fader(DeckTarget.OUT)
        // B enters at -22 dB class level and opens gradually, bass-less (low lane shut).
        assertTrue(at(inFader, curves.strike - 7 * bar) in .03f.. .11f,
            "B entry buried: ${at(inFader, curves.strike - 7 * bar)}")
        assertTrue(at(inFader, curves.strike - 4 * bar) in .30f.. .40f,
            "B at -4 bars: ${at(inFader, curves.strike - 4 * bar)}")
        // Half a beat of air on both decks, full level back at the strike.
        assertEquals(0f, at(outFader, curves.strike - .25 * curves.beat), 1e-4f)
        assertEquals(0f, at(inFader, curves.strike - .25 * curves.beat), 1e-4f)
        // Both decks land at the headroom level (x0.708) on the beat.
        assertEquals(.708f, at(outFader, curves.strike), 1e-4f)
        assertEquals(.708f, at(inFader, curves.strike), 1e-4f)
        // Outgoing ride-down: exactly full level at the mix start and at bar -8, down to
        // the measured depth by bar -4, held to the air.
        assertEquals(1f, at(outFader, curves.strike - 8 * bar), 1e-3f)
        assertEquals(.35f, at(outFader, curves.strike - 4 * bar), 1e-3f)
        assertEquals(.35f, at(outFader, curves.strike - 2 * bar), 1e-3f)
        assertEquals(.35f, at(outFader, curves.strike - .6 * curves.beat), 1e-3f)
        // Bass only from B at the drop.
        val outLow = curves.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        val inLow = curves.rackLanes(DeckTarget.IN).single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertEquals(1f, rackAt(outLow, curves.strike - curves.beat), 1e-4f)
        assertEquals(0f, rackAt(inLow, curves.strike - curves.beat), 1e-4f)
        assertEquals(0f, rackAt(outLow, curves.strike + curves.beat), 1e-4f)
        assertEquals(1f, rackAt(inLow, curves.strike + curves.beat), 1e-4f)
        // M1 rebalance: both decks' bands boosted over the drop (approved balance),
        // tapering back to unity by the release.
        fun mid(deck: DeckTarget, kind: Vc109LaneKind, t: Double): Float =
            rackAt(curves.rackLanes(deck).single { it.kind == kind }, t)
        assertEquals(1.585f, mid(DeckTarget.OUT, Vc109LaneKind.LR4_LOW_MID_GAIN, curves.strike + 2 * bar), 1e-3f)
        assertEquals(1.26f, mid(DeckTarget.IN, Vc109LaneKind.LR4_LOW_MID_GAIN, curves.strike + 2 * bar), 1e-3f)
        assertTrue(mid(DeckTarget.OUT, Vc109LaneKind.LR4_LOW_MID_GAIN, curves.strike + 8 * bar) in 1.2f..1.4f,
            "OUT low-mid tapering by bar 8: ${mid(DeckTarget.OUT, Vc109LaneKind.LR4_LOW_MID_GAIN, curves.strike + 8 * bar)}")
        assertTrue(mid(DeckTarget.IN, Vc109LaneKind.LR4_LOW_MID_GAIN, curves.strike + 8 * bar) in 1.05f..1.2f,
            "IN low-mid tapering by bar 8: ${mid(DeckTarget.IN, Vc109LaneKind.LR4_LOW_MID_GAIN, curves.strike + 8 * bar)}")
        // A is gone by the release (bar 12); B carries on.
        assertEquals(0f, at(outFader, curves.release), 1e-4f)
        assertEquals(1f, at(inFader, curves.release), 1e-4f)
        // Muffled opening: B's filter starts near 350 Hz and is open at the strike.
        val inLpf = assertNotNull(curves.filterLane(DeckTarget.IN))
        assertTrue(abs(at(inLpf, curves.strike - 8 * bar) - 350f) < 60f,
            "B LPF at entry: ${at(inLpf, curves.strike - 8 * bar)}")
        assertEquals(20_000f, at(inLpf, curves.strike), 1f)
        val outHpf = assertNotNull(curves.filterLane(DeckTarget.OUT))
        assertEquals(190f, at(outHpf, curves.strike), 1f)
        assertEquals(700f, at(outHpf, curves.release), 1f)
        // Pre-strike echo send, cut with the air; no hall send on OUT.
        val echo = curves.landingSend(EnvelopeKind.ECHO_SEND)
        assertTrue(at(echo, curves.strike - curves.beat) > .3f,
            "echo send open before the air: ${at(echo, curves.strike - curves.beat)}")
        assertEquals(0f, at(echo, curves.strike), 1e-4f)
        assertEquals(0f, curves.landingSend(EnvelopeKind.REVERB_SEND).values.max(), 1e-4f)
    }
}
