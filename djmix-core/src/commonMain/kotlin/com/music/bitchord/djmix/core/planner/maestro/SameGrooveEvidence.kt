package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.TempoBridgePlanner
import com.music.bitchord.djmix.core.planner.TrackSignalOps
import com.music.bitchord.djmix.core.planner.approachMs
import com.music.bitchord.djmix.core.planner.beatIndexAt
import com.music.bitchord.djmix.core.planner.incomingAt
import com.music.bitchord.djmix.core.planner.outgoingAt
import com.music.bitchord.djmix.core.planner.outgoingRhythmAt
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong

/** Positive evidence for a ranking comparison only. Unknown is never evidence against a move. */
internal class SameGrooveEvidence(private val request: PlannerRequest) {
    private val out = request.outTrack
    private val incoming = request.inTrack

    fun steadyIncomingBass(cueMs: Long, landmarkMs: Long): Boolean {
        val cue = incoming.nearbyBeat(cueMs) ?: return false
        val landing = incoming.nearbyBeat(landmarkMs) ?: return false
        val bar = incoming.beatsPerBar.takeIf { it in 2..12 } ?: return false
        if (cue > landing) return false
        val after = incoming.bassBar(landing, bar) ?: return false
        val before = incoming.bassBar(landing - bar, bar) ?: return false
        val intro = incoming.bassBar(cue, bar) ?: return false
        // A near-level bar is positive continuity evidence, not merely the absence
        // of a drop label. Also preserve a first-beat attack within an otherwise full bar.
        return after.sustained && before.sustained && intro.sustained &&
            abs(after.levelDb - before.levelDb) <= LEVEL_CHANGE_DB &&
            abs(after.levelDb - intro.levelDb) <= LEVEL_CHANGE_DB &&
            after.firstBeatDb <= before.peakDb + ATTACK_CHANGE_DB
    }

    /** A real A-side attack carried under B for a bar is a different payoff from a strike cue alone. */
    fun layeredOutgoingAttack(plan: TransitionPlanV1): Long? {
        val move = plan.choreography ?: return null
        if (plan.recipeParams["clubEngine"] != 1.0 || move.outgoingLoopStartSec != null || move.bedCarry != null) return null
        val strike = plan.strikeMs
        val through = strike + plan.barDurationMs
        if (strike <= plan.approachMs || through >= plan.overlapDurationMs) return null
        val attack = plan.outgoingStrikeSourceMs().takeIf { it.isFinite() } ?: return null
        val a = out.nearbyBeat(attack.roundToLong()) ?: return null
        val bar = out.beatsPerBar.takeIf { it in 2..12 } ?: return null
        val before = out.bassBar(a - bar, bar) ?: return null
        val after = out.bassBar(a, bar) ?: return null
        // A resolution label alone is already in phrase fit; require a measured
        // attack and the new bass phrase still present while B is layered in.
        if (!after.sustained || after.firstBeatDb < ACTIVE_BASS_DBFS ||
            after.levelDb - before.levelDb < CLEAR_EMERGENCE_DB ||
            after.firstBeatDb < before.peakDb + ATTACK_CHANGE_DB) return null
        val faders = faders(plan)
        if (faders.any { lane ->
                lane.gainAt(strike) < AUDIBLE_GAIN || lane.gainAt(through) < AUDIBLE_GAIN ||
                    lane.timesSec.indices.any { i -> lane.timesSec[i] * 1000 in strike..through && lane.values[i] < AUDIBLE_GAIN }
            }) return null
        return out.beatsMs[a]
    }

    fun preservesOutgoingAttack(relay: TransitionPlanV1, attackMs: Long): Boolean =
        abs(relay.outgoingStrikeSourceMs() - attackMs) <= LANDMARK_TOLERANCE_MS

    fun relayFraction(plan: TransitionPlanV1, landmark: Long): Double {
        val move = plan.choreography ?: return 0.0
        val strike = plan.strikeMs
        // A planner-refined exchange centre (bassExchangeSec stamped ahead of the strike, with
        // the single bass edge moved to match) is the same relay, earlier: accept the edge at
        // the strike or exactly at the stamped centre, never a bare early edge with no stamp.
        // This preserves the baseline relay credit; it adds no new ranking lever.
        val stampedMs = plan.recipeParams["bassExchangeSec"]
            ?.takeIf { it.isFinite() }?.let { (it * 1000).roundToLong() }
        val relayEdge = move.bassEdges?.singleOrNull()?.let { edge ->
            edge.owner == DeckTarget.IN &&
                (edge.mixMs.toDouble() == strike ||
                    (stampedMs != null && edge.mixMs == stampedMs && edge.mixMs.toDouble() < strike))
        } == true
        // With no authored fader/ordinary source clock, the audible relay isn't established.
        if (!move.beatMatched || move.nativeDrop || move.sparseBridgeDeck != null || move.harmonicWash ||
            move.outgoingLoopStartSec != null || move.incomingLoopStartSec != null || move.bedCarry != null ||
            plan.recipeParams["clubEngine"] != 1.0 || !relayEdge ||
            !(minOf(out.gridConfidence, incoming.gridConfidence) >= TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE)) return 0.0
        val beatsPerBar = out.beatsPerBar.takeIf { it in 2..12 && it == incoming.beatsPerBar } ?: return 0.0
        val beatMs = plan.barDurationMs.toDouble() / beatsPerBar
        val start = maxOf(plan.approachMs, (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000)
        val end = plan.overlapDurationMs.toDouble()
        if (!(strike > start && strike < end)) return 0.0
        val report = plan.acousticVerification ?: return 0.0
        if (!report.passed || report.gates[AcousticGate.G2_DUAL_VOCAL] != true || report.gates[AcousticGate.G6_HARMONY] != true ||
            CORE_GATES.any {
                report.gates[it] != true || it in report.unavailableEvidence
            }) return 0.0

        val aBeat = out.nearbyBeat(plan.outgoingAt(strike)) ?: return 0.0
        val bBeat = incoming.nearbyBeat(plan.incomingAt(strike)) ?: return 0.0
        if (abs(incoming.beatsMs[bBeat] - landmark) > LANDMARK_TOLERANCE_MS ||
            !steadyIncomingBass(plan.frozenEntryMs, landmark) ||
            out.bassBar(aBeat - beatsPerBar, beatsPerBar)?.sustained != true) return 0.0

        val faders = faders(plan)
        fun audible(ms: Double): Boolean = faders.all { it.gainAt(ms) >= AUDIBLE_GAIN }
        if (!audible(strike)) return 0.0
        val phraseMs = TrackSignalOps.phraseBars(out) * plan.barDurationMs.toDouble()
        fun audibleEdge(bound: Double, step: Double): Double {
            var at = strike
            while (abs(at - strike) < phraseMs) {
                val next = (at + step).coerceIn(minOf(bound, strike), maxOf(bound, strike))
                if (next == at || !audible(next)) break
                at = next
            }
            return at
        }
        val from = audibleEdge(start, -beatMs / 2)
        val to = audibleEdge(end, beatMs / 2)
        if (to - from < 2.0 * plan.barDurationMs) return 0.0

        // Pair consecutive source beats around the relay, never nearest-phase modulo a
        // beat. That distinguishes a 1:1 lock from half-time and from a coincidental strike.
        val tolerance = minOf(LANDMARK_TOLERANCE_MS.toDouble(), .10 * beatMs)
        var prevA: Double? = null
        for (offset in -beatsPerBar..beatsPerBar) {
            val a = out.beatsMs.getOrNull(aBeat + offset)?.let { projectBeat(it, from, to, plan::outgoingAt) } ?: return 0.0
            val b = incoming.beatsMs.getOrNull(bBeat + offset)?.let { projectBeat(it, from, to, plan::incomingAt) } ?: return 0.0
            if (abs(a - b) > tolerance || prevA?.let { (a - it) / beatMs !in .75..1.25 } == true) return 0.0
            prevA = a
        }
        if (AcousticGate.G6_HARMONY in report.unavailableEvidence) {
            // Older maps can still have BAR chroma. Don't treat a missing per-beat
            // probe (or the neutral unknown-key score) as a harmonic pass.
            val harmony = TrackSignalOps.localOverlapHarmony(out, incoming, plan.outgoingAt(from), plan.incomingAt(from),
                ((to - from) / plan.barDurationMs).toInt().coerceIn(2, TrackSignalOps.phraseBars(out)),
                TrackSignalOps.barDurationMs(out), TrackSignalOps.barDurationMs(incoming))
            if (harmony == null || harmony < .65) return 0.0
        }
        // Dry probes without lyrics/stems can't measure dual vocals. Check the
        // source vocal curves in that case; an uncovered interval is not silence.
        if (AcousticGate.G2_DUAL_VOCAL in report.unavailableEvidence && !vocalsClear(plan, from, to)) return 0.0
        return ((to - from) / phraseMs).coerceAtMost(1.0)
    }

    private val TransitionPlanV1.strikeMs: Double get() = (swapDownbeatMs - frozenExitMs).toDouble()

    private fun TransitionPlanV1.outgoingStrikeSourceMs(): Double =
        recipeParams[MusicalEventAlignment.OUT_SOURCE_MS] ?: outgoingRhythmAt(strikeMs).toDouble()

    private fun faders(plan: TransitionPlanV1): List<EnvelopeLane> {
        val curves = ClubEngineCurves(plan, requireNotNull(plan.choreography))
        return listOf(curves.fader(DeckTarget.OUT), curves.fader(DeckTarget.IN))
    }

    private fun EnvelopeLane.gainAt(mixMs: Double): Float = ChoreoGuard.evaluateLaneAt(this, mixMs / 1000)

    private fun vocalsClear(plan: TransitionPlanV1, from: Double, to: Double): Boolean {
        val frameMs = TrackSignalOps.VOCAL_FRAME_MS
        var clashMs = 0L
        for (time in from.roundToLong() until to.roundToLong() step frameMs) {
            val a = plan.outgoingAt(time.toDouble())
            val b = plan.incomingAt(time.toDouble())
            val aVocal = TrackSignalOps.vocalAtMs(out, a) ?: return false
            val bVocal = TrackSignalOps.vocalAtMs(incoming, b) ?: return false
            val aActive = aVocal >= .5f || out.lyricSpans.any { it.contains(a) } || request.lyricsOut.any { a in it.startMs until it.endMs }
            val bActive = bVocal >= .5f || incoming.lyricSpans.any { it.contains(b) } || request.lyricsIn.any { b in it.startMs until it.endMs }
            clashMs = if (aActive && bActive) clashMs + frameMs else 0L
            if (clashMs > 400) return false // Same sustained dual-vocal limit as the acoustic probe.
        }
        return true
    }

    /** Invert the planned source mapping on the active, non-looping interval. */
    private fun projectBeat(sourceMs: Long, from: Double, to: Double, at: (Double) -> Long): Double? {
        if (sourceMs < at(from) || sourceMs > at(to)) return null
        var lo = from
        var hi = to
        while (hi - lo > 1.0) {
            val mid = (lo + hi) / 2
            if (at(mid) < sourceMs) lo = mid else hi = mid
        }
        return (lo + hi) / 2
    }

    private fun TrackAnalysisV3.nearbyBeat(sourceMs: Long): Int? {
        val prev = beatIndexAt(sourceMs)
        return listOf(prev, prev + 1).filter { it in beatsMs.indices }
            .minByOrNull { abs(beatsMs[it] - sourceMs) }?.takeIf { abs(beatsMs[it] - sourceMs) <= LANDMARK_TOLERANCE_MS }
    }

    private data class BassBar(val levelDb: Double, val firstBeatDb: Float, val peakDb: Float, val sustained: Boolean)

    private fun TrackAnalysisV3.bassBar(first: Int, count: Int): BassBar? {
        if (first < 0 || first + count > beatsMs.size || perBeatSubBassRmsDb.size != beatsMs.size) return null
        val bass = perBeatSubBassRmsDb.subList(first, first + count)
        // Require bass over multiple beats; a single loud bin or noise floor is not a groove.
        if (bass.any { !it.isFinite() }) return null
        return BassBar(10 * log10(bass.sumOf { 10.0.pow(it / 10.0) } / count), bass.first(), bass.max(),
            sustained = 2 * bass.count { it >= ACTIVE_BASS_DBFS } >= count)
    }

    private companion object {
        const val LANDMARK_TOLERANCE_MS = 40L // Same source-beat snap used at freeze time.
        const val AUDIBLE_GAIN = .25f // About -12 dB: count a real layer, not a muted approach/tail.
        const val ACTIVE_BASS_DBFS = -26f // The planner's sparse-bridge impact reference.
        const val LEVEL_CHANGE_DB = 3.0 // At most a doubling of mean low-band power.
        const val ATTACK_CHANGE_DB = 6f // A fourfold first-beat power increase is independent evidence.
        const val CLEAR_EMERGENCE_DB = 12.0 // The existing low-band dominance margin.
        val CORE_GATES = setOf(AcousticGate.G1_PHRASE, AcousticGate.G3_SUB_BASS, AcousticGate.G4_ENERGY)
    }
}
