package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.ClubEnginePlanner
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment.ARRIVAL_LIFT_DB
import com.music.bitchord.djmix.core.planner.PlannerRequest
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Execution invariants for the flagged blend shapes; these do not constrain move selection. */
class MoveExecutionSafetyTest {
    private fun curves(technique: DjTechnique, release: Double = 32.0, hold: Double = 2.0,
        beatMatched: Boolean = technique != DjTechnique.DUB_ECHO_FREEZE,
        strikeSec: Double = release / 2.0, liftDb: Double = 0.0, incomingBeatSec: Double? = null, outgoingBeatSec: Double? = null,
        nativeDrop: Boolean = technique in setOf(DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP, DjTechnique.DUB_ECHO_FREEZE)): ClubEngineCurves {
        val fixture = CanonicalFixture(release = release, hold = hold)
        val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val move = Vc108Choreography(technique, beatMatched = beatMatched, bassSwap = true,
            harmonicWash = technique == DjTechnique.DUB_ECHO_FREEZE,
            nativeDrop = nativeDrop)
        val plan = base.copy(swapDownbeatMs = base.frozenExitMs + (strikeSec * 1000.0).roundToLong(),
            choreography = move, barDurationMs = outgoingBeatSec?.let { (it * 4000).roundToLong() } ?: base.barDurationMs,
            recipeParams = base.recipeParams + ("clubEngine" to 1.0) + ("incomingHoldSec" to hold) + (ARRIVAL_LIFT_DB to liftDb) +
                (incomingBeatSec?.let { mapOf("incomingBeatSec" to it) } ?: emptyMap()))
        return ClubEngineCurves(plan, move)
    }

    private fun at(lane: EnvelopeLane, time: Double) = ChoreoGuard.evaluateLaneAt(lane, time)

    private fun at(lane: Vc109AutomationLane, time: Double): Float {
        if (time <= lane.timesSec.first()) return lane.values.first()
        if (time >= lane.timesSec.last()) return lane.values.last()
        val index = lane.timesSec.indexOfFirst { it >= time }.coerceAtLeast(1)
        val start = lane.timesSec[index - 1]
        val phase = ((time - start) / (lane.timesSec[index] - start)).toFloat()
        return lane.values[index - 1] + (lane.values[index] - lane.values[index - 1]) * phase
    }

    @Test
    fun phraseBlendFadersNeverCreateMoreThanOneDbOfPowerHole() {
        val c = curves(DjTechnique.PHRASE_BLEND)
        val a = c.fader(DeckTarget.OUT)
        val b = c.fader(DeckTarget.IN)
        for (step in 0..640) {
            val time = c.release * step / 640.0
            val power = at(a, time) * at(a, time) + at(b, time) * at(b, time)
            assertTrue(power >= .79f, "fader power $power at $time s")
        }
    }

    @Test
    fun bassTradeIncomingLevelIsWithinTwoDbAtTheBassHandover() {
        val c = curves(DjTechnique.BASS_TRADE)
        val a = at(c.fader(DeckTarget.OUT), c.strike)
        val b = at(c.fader(DeckTarget.IN), c.strike)
        val differenceDb = abs(20.0 * log10(b.toDouble() / a.toDouble()))
        assertTrue(differenceDb <= 2.0, "B/A at strike is ${differenceDb} dB (A=$a, B=$b)")
    }

    @Test
    fun riserLaneBuildsAcrossTheSixteenBeatFourBarWindow() {
        val c = curves(DjTechnique.RISER_BUILD_DROP, release = 16.0)
        val lane = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
        assertEquals(16 * c.beat, c.strike - c.riserStart, 1e-6)
        assertTrue(at(lane, c.riserStart + c.beat) >= .19f, "riser must be established after its first build beat")
        assertTrue(lane.values.max() > .1f)
        assertEquals(0f, at(lane, c.riserEnd))
    }

    @Test
    fun riserClearsOutgoingBassBeforeTheStrikeWithoutFloodingItsWetBus() {
        val c = curves(DjTechnique.RISER_BUILD_DROP, release = 16.0)
        val hpf = assertNotNull(c.filterLane(DeckTarget.OUT))
        assertEquals(EnvelopeKind.HIGH_PASS_HZ, hpf.kind)
        assertEquals(20f, at(hpf, c.riserStart), 1e-4f)
        assertTrue(at(hpf, c.riserStart + 8 * c.beat) >= 150f, "A must clear bass during the build")
        assertTrue(at(hpf, c.strike - 2 * c.beat) in 200f..420f, "clear lows without hollowing A's mid-body")
        assertTrue(at(hpf, c.strike) in 260f..420f, "A must still carry the beat-one body")
        assertTrue(hpf.values.zipWithNext().all { (a, b) -> b >= a - 1e-4f })
        for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
            val send = c.landingSend(kind)
            assertEquals(0f, at(send, c.strike - c.beat))
            assertTrue(send.values.max() <= .18f, "A's $kind must leave room for the synth build")
            assertTrue(at(send, c.strike) > 0f, "the landing still has a phrase-ending tail")
            assertEquals(0f, at(send, minOf(c.release, c.strike + 4 * c.beat)))
        }
    }

    @Test
    fun beatMatchedLoopRollDoesNotLiftOrOpenTheIncomingSongBedDuringTheRoll() {
        val c = curves(DjTechnique.LOOP_ROLL_DROP_SLAM, liftDb = 12.0)
        val b = c.fader(DeckTarget.IN)
        val lpf = assertNotNull(c.filterLane(DeckTarget.IN))
        for (step in 0..16) {
            val time = c.rollStart + (c.arrivalStart - c.rollStart) * step / 16.0
            assertTrue(at(b, time) <= .1601f, "B bed leaked into the roll at $time s")
            assertTrue(at(lpf, time) <= 4001f, "B filter leaked open during the roll at $time s")
        }
    }

    @Test
    fun dropSwapMovesMidAndHighOwnershipInsteadOfLeavingBothDecksFullyOpen() {
        val c = curves(DjTechnique.DROP_SWAP, release = 16.0)
        for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN)) {
            val a = c.rackLanes(DeckTarget.OUT).single { it.kind == kind }
            val b = c.rackLanes(DeckTarget.IN).single { it.kind == kind }
            assertTrue(at(a, c.strike) < 1f, "OUT $kind remains fully open at strike")
            assertTrue(at(b, c.strike) < 1f, "IN $kind is fully open before handover")
            assertEquals(1f, at(b, c.arrivalEnd), 1e-5f)
        }
    }

    @Test
    fun tempoMismatchedDubEchoCarriesThroughTheStrikeAndFadesAfterIt() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, beatMatched = false)
        val echo = c.landingSend(EnvelopeKind.ECHO_SEND)
        assertTrue(at(echo, c.strike) > .5f, "echo must still feed the strike")
        val tail = minOf(c.release, c.strike + 4 * c.beat)
        assertEquals(0f, at(echo, tail))
        for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
            val send = c.landingSend(kind)
            for (millisecond in 0..(send.timesSec.last() * 1000).toInt()) {
                val time = millisecond / 1000.0
                assertTrue(abs(at(send, time + .010) - at(send, time)) <= .20f,
                    "$kind send cliff at $time")
            }
        }
        val samples = (0..32).map { index -> at(echo, c.strike + (tail - c.strike) * index / 32.0) }
        assertTrue(samples.zipWithNext().all { (before, after) -> after <= before + 1e-5f },
            "echo send must decay without a strike-time cut")
    }

    @Test
    fun tempoMismatchedDubEchoRepeatsOnTheIncomingPulseAndIsThrownWithB() {
        // A is 120 BPM in the fixture; B at 150, 100 and 40 BPM.
        for (incomingBeat in listOf(.4, .6, 1.5)) {
            val c = curves(DjTechnique.DUB_ECHO_FREEZE, release = 12.0, hold = 8.9, strikeSec = 9.5,
                beatMatched = false, incomingBeatSec = incomingBeat)
            val echoBeats = assertNotNull(c.pulseLockedEchoBeats)
            assertTrue(echoBeats in .125f..2f, "echo time $echoBeats A beats leaves the rack range")
            val pulses = echoBeats * c.beat / incomingBeat
            assertTrue(abs(pulses * 2 - kotlin.math.round(pulses * 2)) < 1e-3 && pulses >= .5,
                "echo period is $pulses B beats at B beat $incomingBeat s")
            for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
                val send = c.landingSend(kind)
                assertEquals(0f, at(send, c.strike - c.beat - .01), "$kind open while A is still alone on its own grid")
                assertTrue(at(send, c.strike) >= .2f, "$kind must be at its peak on the strike")
                assertEquals(0f, at(send, c.release))
                assertTrue(send.values.all { it in 0f..1f })
            }
        }
        assertEquals(null, curves(DjTechnique.DUB_ECHO_FREEZE, beatMatched = true, incomingBeatSec = .5).pulseLockedEchoBeats)
        assertEquals(null, curves(DjTechnique.DUB_ECHO_FREEZE, beatMatched = false).pulseLockedEchoBeats)
    }

    @Test
    fun tempoMismatchedDubThinsADuringBsEntranceWithoutTouchingASoloPhrase() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, release = 12.0, hold = 8.9, strikeSec = 9.5, beatMatched = false)
        val hpf = assertNotNull(c.filterLane(DeckTarget.OUT))
        assertEquals(20f, at(hpf, c.arrivalStart - .01), 1e-3f)
        assertTrue(at(hpf, c.arrivalImpact) in 120f..220f, "A should be thinned, not hollow, at the strike")
        assertTrue(at(hpf, c.release) <= c.tensionHz + 1f)
        val sweep = (0..400).map { at(hpf, c.release * it / 400.0) }
        assertTrue(sweep.zipWithNext().all { (before, after) -> after >= before - 1e-3f }, "A's high-pass must only rise")
    }

    @Test
    fun dubEchoKeepsOneIncomingBeatUnlessThePhysicalDelayRangeRequiresAFold() {
        for (aBeat in listOf(.15, .32, .5, .895, 2.0)) for (bBeat in listOf(.15, .375, .57, .895, 2.0)) {
            val c = curves(DjTechnique.DUB_ECHO_FREEZE, incomingBeatSec = bBeat, outgoingBeatSec = aBeat)
            val delay = assertNotNull(c.pulseLockedEchoBeats) * c.beat
            assertTrue(delay > 0 && delay <= 2.5, "physical delay $delay s")
            val pulses = delay / bBeat
            // Folding is by powers of two, never an unrelated outgoing beat period.
            val fold = kotlin.math.ln(pulses) / kotlin.math.ln(2.0)
            assertEquals(kotlin.math.round(fold), fold, 1e-5)
            if (bBeat / aBeat in .125..2.0) assertEquals(bBeat, delay, 1e-6)
            for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
                val send = c.landingSend(kind)
                val peak = send.values.max()
                for (millisecond in -100..2200) {
                    val t = c.strike + millisecond / 1000.0
                    assertTrue(abs(at(send, t + .01) - at(send, t)) / peak <= .20f,
                        "$kind 10 ms normalized cliff at A=$aBeat, B=$bBeat, t=$t")
                }
            }
        }
    }

    @Test
    fun dubTailRetainsMidBodyAndMakesASpectralPocketInsideBsFirstBar() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, release = 14.89, hold = 13.75,
            strikeSec = 14.32, incomingBeatSec = .57, outgoingBeatSec = .895)
        val a = assertNotNull(c.filterLane(DeckTarget.OUT))
        val b = assertNotNull(c.filterLane(DeckTarget.IN))
        assertEquals(20f, at(a, c.strike - .57), 1e-3f)
        assertTrue(at(a, c.release) in 250f..400f, "do not filter the phrase seed away before the echo repeats")
        assertTrue(at(b, c.release) < 18000f, "B must leave spectral room after A's dry deck retires")
        assertEquals(20000f, at(b, c.strike + 4 * .57), 1f)
        val lanes = c.rackLanes(DeckTarget.IN)
        val highMid = lanes.single { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
        val bass = lanes.single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertTrue(at(highMid, c.release) < 1f)
        assertEquals(1f, at(highMid, c.strike + 4 * .57), 1e-5f)
        assertEquals(1f, at(bass, c.strike), 1e-5f, "B's groove must not wait for A's echo to end")
        for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
            val send = c.landingSend(kind)
            assertEquals(0f, at(send, c.strike - .571), 1e-5f)
            assertTrue(at(send, c.strike) >= .2f)
            assertEquals(0f, at(send, c.release), 1e-5f)
        }
        val feedback = assertNotNull(c.dubEchoFeedback)
        assertTrue(feedback <= .8f && feedback * feedback * feedback >= .4f,
            "fourth repeat must retain the phrase without an unbounded freeze")
    }

    @Test
    fun lateHeldDubDoesNotRemoveASoloBodyBeforeBsGrooveExists() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, release = 25.905, hold = 25.28,
            strikeSec = 25.28, incomingBeatSec = .625, outgoingBeatSec = .8095)
        val hpf = assertNotNull(c.filterLane(DeckTarget.OUT))
        for (step in 0..100) assertEquals(20f, at(hpf, c.strike - .625 * step / 100), 1e-4f)
        assertTrue(at(hpf, c.release) in 250f..400f)
        assertTrue(c.fader(DeckTarget.IN).values.first() == 0f)
    }

    @Test
    fun compiledDubKeepsNativeDeckClocksAndNeutralHandoverWithBoundedReturns() {
        val f = CanonicalFixture(release = 12.0, hold = 2.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn("C2"))
        for (nativeDrop in listOf(false, true)) {
            val plan = f.plan(recipe, DjLevel.FESTIVAL).copy(swapDownbeatMs = 69_500,
                recipeParams = f.plan(recipe).recipeParams + mapOf("clubEngine" to 1.0, "incomingBeatSec" to .625),
                choreography = Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, nativeDrop = nativeDrop,
                    beatMatched = false, harmonicWash = true))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, f.geometry, f.sr)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
                f.region(DeckTarget.OUT, geometry), f.region(DeckTarget.IN, geometry), useNoStemVariant = true)).value
            val rack = assertNotNull(script.vc108Rack)
            assertEquals(.625, rack.beatSec * rack.outgoing.echoBeats, 1e-6)
            assertTrue(rack.outgoing.echoFeedback in .6f.. .8f && rack.outgoing.echoReturn in 0f.. .6f)
            // C2 cannot legally beat-match this pair. Preserve the native source maps; lock the repeat, not two dry grooves.
            assertEquals(geometry.out.knotFrames, assertNotNull(script.renderGeometry).out.knotFrames)
            assertEquals(geometry.out.knotPositions, assertNotNull(script.renderGeometry).out.knotPositions)
            assertEquals(geometry.inbound.knotFrames, assertNotNull(script.renderGeometry).inbound.knotFrames)
            assertEquals(geometry.inbound.knotPositions, assertNotNull(script.renderGeometry).inbound.knotPositions)
            assertIs<MixOutcome.Ok<TransitionScriptV1>>(ScriptExecutionGuard.validateFrozen(script, plan))
            val handover = assertNotNull(rack.handoverFrame).toDouble() / f.sr
            for (lane in rack.incoming.lanes.filter { it.kind in setOf(Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN) }) {
                assertEquals(1f, at(lane, handover), 1e-5f)
            }
        }
    }

    @Test
    fun tempoMismatchedDubFadersSharePowerAcrossTheAvailableLandingWindow() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, release = 16.12, hold = 14.92,
            strikeSec = 15.52, beatMatched = false)
        val a = c.fader(DeckTarget.OUT)
        val b = c.fader(DeckTarget.IN)
        for (step in 0..1000) {
            val t = c.hold + (c.release - c.hold) * step / 1000.0
            val power = at(a, t) * at(a, t) + at(b, t) * at(b, t)
            assertTrue(power in .99f..1.01f, "C2 fader power $power at $t")
            assertTrue(abs(at(a, t + .01) - at(a, t)) < .05f && abs(at(b, t + .01) - at(b, t)) < .05f,
                "10 ms fader cliff at $t")
        }
        val ga = at(a, c.strike)
        val gb = at(b, c.strike)
        val power = ga * ga + gb * gb
        assertTrue(power in .99f..1.01f, "combined fader power at strike is $power")
        assertTrue(ga in .65f.. .76f && gb in .65f.. .76f, "soft handover A=$ga B=$gb")
        assertTrue(at(a, c.release) < .001f && at(b, c.release) > .999f)
    }


    @Test
    fun beatMatchedDubEchoKeepsItsFavouredStrikeLanding() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, beatMatched = true)
        val echo = c.landingSend(EnvelopeKind.ECHO_SEND)
        assertTrue(at(echo, c.strike - c.beat) > .5f)
        assertEquals(0f, at(echo, c.strike))
    }

    @Test
    fun halfTimeDoubleDropPreservesPostStrikeMashupRideSnapsGridAndSculptsPocket() {
        // Real-world half-time pair (151.9 BPM -> 72.64 BPM) with slight local beat-grid drift
        // relative to average BPM (~19 ms over 4 bars on A, ~7 ms on B).
        fun driftedTrack(id: String, bpm: Double, durationMs: Long, driftPerBarMs: Double,
            arrivalBarIndex: Int): TrackAnalysisV3 {
            val beatMs = 60_000.0 / bpm
            val totalBeats = (durationMs / beatMs).toInt()
            val beats = (0 until totalBeats).map { idx ->
                val bar = idx / 4
                val drift = if (bar >= 2) (bar - 2) * driftPerBarMs else 0.0
                (idx * beatMs + drift).roundToLong()
            }
            val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
            val arrivalMs = downbeats[arrivalBarIndex]
            return TrackAnalysisV3(
                trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
                gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats, audibleEndMs = durationMs,
                vocalPresence50fps = List((durationMs / 20).toInt()) { 0f },
                energyCurve = List(128) { .80f },
                keyCamelot = "8A", keyConfidence = .9f,
                structure = SongStructureV3(
                    sections = listOf(
                        StructureSectionV3(0, arrivalMs, type = SectionType.BUILD, energy = .70f, loopable = true),
                        StructureSectionV3(arrivalMs, durationMs, type = SectionType.DROP, energy = .94f),
                    ),
                    phrases = downbeats.filterIndexed { i, _ -> i % 8 == 0 }.map { PhraseBoundaryV3(it, 0, .95f) },
                    drops = listOf(DropEventV3(arrivalMs)),
                ),
            )
        }
        val out = driftedTrack("fast", 151.9, 180_000L, driftPerBarMs = 4.5, arrivalBarIndex = 94)
        val incoming = driftedTrack("half", 72.64, 180_000L, driftPerBarMs = -3.5, arrivalBarIndex = 7)
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 20_000L,
            mixEnergy = 85, preferNoStemVariant = true)
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries)
            .candidates.firstOrNull { it.choreography?.technique == DjTechnique.DOUBLE_DROP })
        val strikeMs = plan.swapDownbeatMs - plan.frozenExitMs
        val postStrikeMs = plan.overlapDurationMs - strikeMs
        assertTrue(postStrikeMs >= 2 * plan.barDurationMs, "post-strike ride must not collapse: $postStrikeMs ms")
        assertTrue(out.downbeatsMs.any { abs(it - plan.frozenExitMs) <= 2 },
            "frozenExitMs=${plan.frozenExitMs} missed out beat grid")
        assertTrue(incoming.downbeatsMs.any { abs(it - plan.frozenEntryMs) <= 2 },
            "frozenEntryMs=${plan.frozenEntryMs} missed incoming beat grid")

        val c = ClubEngineCurves(plan, assertNotNull(plan.choreography))
        val outHpf = assertNotNull(c.filterLane(DeckTarget.OUT))
        val inLpf = assertNotNull(c.filterLane(DeckTarget.IN))
        assertTrue(at(outHpf, c.strike) in 260f..420f, "OUT HPF at strike=${at(outHpf, c.strike)}")
        assertTrue(at(outHpf, c.release) >= 650f, "OUT HPF at release=${at(outHpf, c.release)}")
        assertEquals(20000f, at(inLpf, c.strike), 1f)
        val outLowMid = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.LR4_LOW_MID_GAIN }
        val outHighMid = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
        assertTrue(at(outLowMid, c.strike) in .38f.. .46f)
        assertTrue(at(outHighMid, c.strike) in .52f.. .60f)
        val outGain = c.fader(DeckTarget.OUT)
        assertTrue(at(outGain, c.strike) >= .80f && at(outGain, c.strike + c.beat) >= .70f)
        val echo = c.landingSend(EnvelopeKind.ECHO_SEND)
        val reverb = c.landingSend(EnvelopeKind.REVERB_SEND)
        assertEquals(0f, at(echo, c.strike - .1))
        assertEquals(0f, at(reverb, c.strike - .1))
        assertTrue(echo.values.max() <= .25f && reverb.values.max() <= .17f)
        assertEquals(0f, at(echo, c.release))
        val riser = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL }
        assertTrue(riser.values.max() in .22f.. .40f)
    }

    @Test
    fun beatMatchedDropSwapAndDoubleDropTeaseIncomingBeforeStrikeWithoutSubBassClash() {
        val dropSwap = curves(DjTechnique.DROP_SWAP, release = 16.0, hold = 0.0, strikeSec = 10.0, nativeDrop = false)
        val dsIn = dropSwap.fader(DeckTarget.IN)
        val dsOut = dropSwap.fader(DeckTarget.OUT)
        val dsLpf = assertNotNull(dropSwap.filterLane(DeckTarget.IN))
        val dsLow = dropSwap.rackLanes(DeckTarget.IN).single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertTrue(at(dsIn, dropSwap.arrivalStart) >= .42f, "DROP_SWAP B tease too buried: ${at(dsIn, dropSwap.arrivalStart)}")
        assertTrue(at(dsLpf, dropSwap.arrivalStart) >= 6000f, "DROP_SWAP B filter too muffled: ${at(dsLpf, dropSwap.arrivalStart)}")
        assertEquals(0f, at(dsLow, dropSwap.arrivalStart - dropSwap.beat), 1e-5f)
        assertTrue(dropSwap.arrivalEnd - dropSwap.strike >= 3.5 * dropSwap.beat, "DROP_SWAP post-strike glide too short")
        assertTrue(at(dsOut, dropSwap.strike + 2 * dropSwap.beat) > .15f, "DROP_SWAP chopped A in 2 beats")

        val doubleDrop = curves(DjTechnique.DOUBLE_DROP, release = 18.0, hold = 0.0, strikeSec = 10.0)
        val ddIn = doubleDrop.fader(DeckTarget.IN)
        val ddLpf = assertNotNull(doubleDrop.filterLane(DeckTarget.IN))
        val ddLow = doubleDrop.rackLanes(DeckTarget.IN).single { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertTrue(at(ddIn, doubleDrop.strike - 4 * doubleDrop.beat) >= .50f,
            "DOUBLE_DROP B tease too buried 1 bar out: ${at(ddIn, doubleDrop.strike - 4 * doubleDrop.beat)}")
        assertTrue(at(ddIn, doubleDrop.strike - 2 * doubleDrop.beat) >= .70f,
            "DOUBLE_DROP B should arrive smoothly without a 1-beat cliff: ${at(ddIn, doubleDrop.strike - 2 * doubleDrop.beat)}")
        assertTrue(at(ddLpf, doubleDrop.strike - 2 * doubleDrop.beat) >= 10000f,
            "DOUBLE_DROP LPF should already be open before the drop: ${at(ddLpf, doubleDrop.strike - 2 * doubleDrop.beat)}")
        assertEquals(0f, at(ddLow, doubleDrop.strike - 2 * doubleDrop.beat), 1e-5f)
    }
}
