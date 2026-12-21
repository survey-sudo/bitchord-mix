package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Songs too far apart in tempo for an ordinary blend are handed over gradually, never cut. */
class SweepBlendTest {
    @Test fun bothSongsKeepOneBeatThroughTheLongSweepAndLandTogether() {
        for ((outBpm, inBpm) in listOf(100.0 to 120.0, 155.14 to 95.24, 95.24 to 151.9, 128.0 to 100.0)) {
            val out = track("a", outBpm)
            val incoming = track("b", inBpm)
            val plan = sweep(out, incoming)
            val move = assertNotNull(plan.choreography)
            assertTrue(move.longSweep && move.beatMatched, "$outBpm → $inBpm: ${plan.planId}")
            val clock = assertNotNull(BlendTempoClock.from(plan))
            val entry = assertNotNull(clock.incomingEntrySeconds)
            val strike = (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
            val outBeat = 60.0 / outBpm
            assertEquals(8 * 4.0, (clock.advance(DeckTarget.OUT, strike) - clock.advance(DeckTarget.OUT, entry)) / outBeat, .02)
            // The sparser beat of the two, while both are heard: each lands on a beat of both songs.
            for (time in clock.coincidenceTimes(60 / outBpm, 60 / inBpm, 0.0)
                .dropWhile { it < entry - .001 }.takeWhile { it <= strike + .01 }) {
                val a = plan.frozenExitMs + clock.advance(DeckTarget.OUT, time) * 1000
                val b = plan.frozenEntryMs + clock.advance(DeckTarget.IN, time) * 1000
                assertTrue(out.beatsMs.minOf { abs(it - a) } < 6, "$outBpm → $inBpm: A off its beat at $time")
                assertTrue(incoming.beatsMs.minOf { abs(it - b) } < 6, "$outBpm → $inBpm: B off its beat at $time")
            }
            assertTrue(incoming.structure.phrases.any { abs(it.timeMs - plan.incomingAt(strike * 1000)) <= 3 })
            // No step in speed anywhere, and B ends at its own.
            assertEquals(1.0, clock.rate(DeckTarget.OUT, 0.0))
            assertEquals(1.0, clock.rate(DeckTarget.IN, clock.releaseSeconds))
            assertEquals(clock.releaseSeconds, plan.overlapDurationMs / 1000.0 + assertNotNull(move.tempoGlide).settleSeconds, .002)
        }
    }

    @Test fun temposNothingCanShareGetAShortHandoverAtTheirOwnSpeedsBelowFestival() {
        val out = track("a", 100.0)
        val incoming = track("b", 136.0)
        // Below CLUB the gated echo is tier-blocked, so the soft sweep hands over.
        val subtle = winner(out, incoming, DjLevel.SUBTLE)
        val subtleMove = assertNotNull(subtle.choreography)
        assertTrue(subtleMove.longSweep && !subtleMove.beatMatched, "SUBTLE: ${subtle.planId}")
        assertNull(subtleMove.blendTempoClock)
        assertEquals(1.0, subtleMove.outgoingRate)
        assertEquals(1.0, subtleMove.incomingRate)
        assertTrue(subtle.swapDownbeatMs - subtle.frozenExitMs in 3_000..6_500, "${subtle.swapDownbeatMs - subtle.frozenExitMs}")
        assertTrue(out.structure.phrases.any { abs(it.timeMs - subtle.swapDownbeatMs) <= 1 })

        // At CLUB a higher-scoring legal gated echo wins over the long sweep, still
        // handing over at native speeds with no tempo manipulation anywhere.
        val club = winner(out, incoming, DjLevel.CLUB)
        val clubMove = assertNotNull(club.choreography)
        assertEquals(DjTechnique.DUB_ECHO_FREEZE, clubMove.technique, "CLUB: ${club.planId}")
        assertEquals(1.0, club.recipeParams[ForbiddenFxGuard.ECHO_GUARD_APPROVED_PARAM])
        assertTrue(!clubMove.beatMatched)
        assertNull(clubMove.blendTempoClock)
        assertEquals(1.0, clubMove.outgoingRate)
        assertEquals(1.0, clubMove.incomingRate)
    }

    @Test fun aSongWithoutASteadyBeatIsNeverStretchedOntoAnother() {
        val steady = track("a", 100.0)
        var at = 0.0
        val wandering = buildList {
            var index = 0
            while (at < 219_000) { add(at.roundToLong()); at += 500 * (1 + .12 * kotlin.math.sin(index++ / 3.0)) }
        }
        val incoming = track("b", 120.0).copy(beatsMs = wandering, downbeatsMs = wandering.filterIndexed { i, _ -> i % 4 == 0 })
        val plan = winner(steady, incoming, DjLevel.CLUB)
        // Never stretched onto the shared grid: at CLUB the winner is the soft sweep
        // or a legal gated echo over it, both unjustified-tempo-free handovers.
        val move = assertNotNull(plan.choreography)
        assertTrue(move.beatMatched == false && move.outgoingRate == 1.0 && move.incomingRate == 1.0 &&
            move.blendTempoClock == null, plan.planId)
        assertTrue(move.longSweep || move.technique == DjTechnique.DUB_ECHO_FREEZE, plan.planId)
        if (move.technique == DjTechnique.DUB_ECHO_FREEZE) {
            assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.ECHO_GUARD_APPROVED_PARAM])
        }
    }

    @Test fun theTwoFiltersAlwaysAddUpToOneSong() {
        for (inBpm in listOf(120.0, 136.0)) {
            val plan = sweep(track("a", 100.0), track("b", inBpm))
            val curves = ClubEngineCurves(plan, assertNotNull(plan.choreography))
            val a = assertNotNull(curves.filterLane(DeckTarget.OUT))
            val b = assertNotNull(curves.filterLane(DeckTarget.IN))
            assertEquals(EnvelopeKind.LOW_PASS_HZ, a.kind)
            assertEquals(EnvelopeKind.HIGH_PASS_HZ, b.kind)
            val lastBeat = curves.strike - curves.beat
            val shared = a.timesSec.indices.filter { a.timesSec[it] in curves.hold..lastBeat }
            assertTrue(shared.size > 32)
            for (i in shared) {
                val j = b.timesSec.indices.minBy { abs(b.timesSec[it] - a.timesSec[i]) }
                assertEquals(0.0, ln(a.values[i] / b.values[j].toDouble()), 1e-3)
            }
            assertTrue(a.values.zipWithNext().all { (x, y) -> y <= x })
            assertEquals(20f, b.values.last())
        }
    }

    @Test fun tempoRatiosFoldAndStopAtTheLimit() {
        assertEquals(1.2, assertNotNull(TempoBridgePlanner.longSweepRatio(100.0, 120.0)), 1e-9)
        assertEquals(190.48 / 155.14, assertNotNull(TempoBridgePlanner.longSweepRatio(155.14, 95.24)), 1e-9)
        assertEquals(75.95 / 95.24, assertNotNull(TempoBridgePlanner.longSweepRatio(95.24, 151.9)), 1e-9)
        assertNotNull(TempoBridgePlanner.longSweepRatio(100.0, 133.2))
        assertNull(TempoBridgePlanner.longSweepRatio(100.0, 133.4))
        assertNull(TempoBridgePlanner.longSweepRatio(Double.NaN, 120.0))
    }

    @Test fun oneSteadyLineOutlivesMissedAndSlippedBeats() {
        val beat = 60_000 / 130.0
        val beats = (0 until 500).filter { it !in 200..215 }.map { i ->
            // A quiet passage where detection slipped half a beat.
            ((i + if (i in 260..290) .5 else 0.0) * beat + (i * 7 % 5 - 2)).roundToLong()
        }
        val pulse = SongPulse(beats, 130.4)
        fun at(i: Int) = pulse.at((i * beat + 25).roundToLong(), ((i - 32) * beat).roundToLong(), ((i + 4) * beat).roundToLong())
        assertEquals(SongPulse.Evidence.HELD, at(100).evidence)
        assertEquals(beat, at(100).beatMs, .01)
        assertEquals(100 * beat, at(100).beatAtMs, 3.0)
        assertEquals(SongPulse.Evidence.UNSTEADY, at(288).evidence)
        // Even there the line itself is known from the rest of the song.
        assertEquals(288 * beat, at(288).beatAtMs, 3.0)
    }

    @Test fun aDriftingSongIsFollowedLocallyOrNotAtAll() {
        var at = 0.0
        // A slow, even push from 100 to 104 BPM: no single line, yet steady around any one moment.
        val pushed = (0 until 360).map { i -> at.roundToLong().also { at += 60_000 / (100 + 4.0 * i / 360) } }
        val near = SongPulse(pushed, 102.0).at(pushed[180], pushed[148], pushed[184])
        assertEquals(SongPulse.Evidence.HELD, near.evidence)
        assertEquals(60_000 / 101.8, near.beatMs, 1.0)
        val loose = pushed.mapIndexed { i, ms -> ms + if (i % 3 == 0) 90 else -60 }
        assertEquals(SongPulse.Evidence.UNSTEADY, SongPulse(loose, 102.0).at(loose[180], loose[148], loose[184]).evidence)
    }

    /** The sweep the planner offers: a married blend now wins where one fits, so the sweep is read from the candidates. */
    private fun sweep(out: TrackAnalysisV3, incoming: TrackAnalysisV3): TransitionPlanV1 {
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000)
        return assertNotNull(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.longSweep == true })
    }

    private fun winner(out: TrackAnalysisV3, incoming: TrackAnalysisV3, level: DjLevel): TransitionPlanV1 {
        val portfolio = PairPlanner.planPortfolio(PlannerRequest(1, out, incoming, djLevel = level, positionMs = 20_000))
        return assertNotNull(portfolio.winner, portfolio.refusalDetail)
    }

    private fun track(id: String, bpm: Double): TrackAnalysisV3 {
        val duration = 220_000L
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (duration / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, duration, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }
}
