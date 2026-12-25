package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Execution invariants for the flagged blend shapes; these do not constrain move selection. */
class MoveExecutionSafetyTest {
    private fun curves(technique: DjTechnique, release: Double = 32.0, hold: Double = 2.0,
        beatMatched: Boolean = technique != DjTechnique.DUB_ECHO_FREEZE,
        strikeSec: Double = release / 2.0, liftDb: Double = 0.0,
        nativeDrop: Boolean = technique in setOf(DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP, DjTechnique.DUB_ECHO_FREEZE)): ClubEngineCurves {
        val fixture = CanonicalFixture(release = release, hold = hold)
        val recipe = assertNotNull(RecipeRegistry.builtIn(technique.trueDjRecipeId))
        val base = fixture.plan(recipe, DjLevel.FESTIVAL)
        val move = Vc108Choreography(technique, beatMatched = beatMatched, bassSwap = true,
            harmonicWash = technique == DjTechnique.DUB_ECHO_FREEZE,
            nativeDrop = nativeDrop)
        val plan = base.copy(swapDownbeatMs = base.frozenExitMs + (strikeSec * 1000.0).roundToLong(),
            choreography = move,
            recipeParams = base.recipeParams + ("clubEngine" to 1.0) + ("incomingHoldSec" to hold) + (ARRIVAL_LIFT_DB to liftDb))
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
    fun tempoMismatchedDubFadersSharePowerAcrossTheAvailableLandingWindow() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, release = 16.12, hold = 14.92,
            strikeSec = 15.52, beatMatched = false)
        val a = c.fader(DeckTarget.OUT)
        val b = c.fader(DeckTarget.IN)
        val ga = at(a, c.strike)
        val gb = at(b, c.strike)
        val power = ga * ga + gb * gb
        assertTrue(power in .99f..1.01f, "combined fader power at strike is $power")
        assertTrue(ga in .65f.. .76f && gb in .65f.. .76f, "soft handover A=$ga B=$gb")
        assertTrue(at(a, c.release) < .001f && at(b, c.release) > .999f)
    }


    @Test
    fun beatMatchedDubEchoBloomsAcrossStrikeAndDecaysCleanly() {
        val c = curves(DjTechnique.DUB_ECHO_FREEZE, beatMatched = true)
        val echo = c.landingSend(EnvelopeKind.ECHO_SEND)
        assertTrue(at(echo, c.strike - c.beat) > .5f)
        assertTrue(at(echo, c.strike) > .4f, "dub echo must carry through the strike instead of vanishing before payoff")
        assertEquals(0f, at(echo, c.release))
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
            val craft = com.music.bitchord.djmix.core.contracts.CraftFeaturesV1(
                barStartMs = downbeats, endMs = durationMs,
                phraseOffset = 0, phraseOffset8 = 0, phraseConfidence = 1f,
                subDb = List(downbeats.size) { bar ->
                    when {
                        bar in (arrivalBarIndex - 4) until arrivalBarIndex -> -35f
                        bar in arrivalBarIndex until arrivalBarIndex + 4 -> -10f
                        else -> -20f
                    }
                }, lowMidDb = List(downbeats.size) { -20f },
                midDb = List(downbeats.size) { -20f }, highDb = List(downbeats.size) { -24f },
                rmsDb = List(downbeats.size) { -14f }, onsetRate = List(downbeats.size) { 4f },
                vocal = List(downbeats.size) { 0f }, payoff = List(downbeats.size) { 0f },
                coreRmsDb = -14f,
                payoffs = listOf(com.music.bitchord.djmix.core.contracts.PayoffBar(
                    bar = arrivalBarIndex, timeMs = arrivalMs,
                    kind = com.music.bitchord.djmix.core.contracts.PayoffKind.DROP,
                    score = .8f, subRiseDb = 20f, buildTension = .8f)),
            )
            return TrackAnalysisV3(
                trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
                gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats, audibleEndMs = durationMs,
                vocalPresence50fps = List((durationMs / 20).toInt()) { 0f },
                energyCurve = List(128) { .80f },
                keyCamelot = "8A", keyConfidence = .9f, craft = craft,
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
        val incoming = driftedTrack("half", 72.64, 180_000L, driftPerBarMs = -3.5, arrivalBarIndex = 16)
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
        assertTrue(at(outHpf, c.strike) in 150f..250f, "OUT HPF at strike=${at(outHpf, c.strike)}")
        assertTrue(at(outHpf, c.release) >= 650f, "OUT HPF at release=${at(outHpf, c.release)}")
        assertEquals(20000f, at(inLpf, c.strike), 1f)
        val outLowMid = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.LR4_LOW_MID_GAIN }
        val outHighMid = c.rackLanes(DeckTarget.OUT).single { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
        // True double drop: A leads the mids at the shared drop, then yields over bars 4-8.
        assertEquals(1.585f, at(outLowMid, c.strike), 1e-4f)
        assertEquals(1.585f, at(outHighMid, c.strike), 1e-4f)
        assertTrue(at(outLowMid, c.strike + 32 * c.beat) in 1.2f..1.4f,
            "OUT low-mid tapers toward unity by bar 8: ${at(outLowMid, c.strike + 32 * c.beat)}")
        val outGain = c.fader(DeckTarget.OUT)
        assertTrue(at(outGain, c.strike) >= .65f && at(outGain, c.strike + c.beat) >= .60f)
        val echo = c.landingSend(EnvelopeKind.ECHO_SEND)
        val reverb = c.landingSend(EnvelopeKind.REVERB_SEND)
        assertEquals(0f, at(echo, c.strike - .1))
        assertEquals(0f, at(reverb, c.strike - .1))
        // True double drop: full echo send inside the pre-strike window, silent hall.
        assertEquals(1f, echo.values.max(), 1e-4f)
        assertEquals(0f, reverb.values.max(), 1e-4f)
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
