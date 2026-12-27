package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AutoMixEnergyDecision
import com.music.bitchord.djmix.core.contracts.PersonalizationDecision
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.playback.engine.Tape
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.PhraseMaps
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.DjLevel

/** One armed placement's inputs only. No session, renderer, compiled script or old clock survives a move.
 * The two mix windows are kept as positions on the tapes, not as samples: a set lives from arming to the
 * handover, and its planar copy was ~36 MB of heap per mix (soak 5) for a seek that rarely comes. */
internal class EngineSeekAssets private constructor(
    private val context: PrepRequest,
    private val a: Tape, private val b: Tape,
    private val outEvidence: TrackAnalysisV3, private val inEvidence: TrackAnalysisV3,
    private val placement: TransitionPlanV1,
    private val level: DjLevel, private val energy: Int, private val decision: AutoMixEnergyDecision?,
    private val overrides: DevOverrides.Snapshot,
    private val outWindow: Window, private val inWindow: Window,
    private val outStems: StemSet?, private val inStems: StemSet?, private val dry: Boolean,
) {
    /** Whole frames, so reading it back from the same tape returns the samples the placement was verified on. */
    private class Window(val start: Double, val frames: Int) {
        fun read(tape: Tape): LoopRegion? = runCatching { tape.region(start to start + frames / 48000.0) }.getOrNull()
            ?.takeIf { it.left.size == frames && it.start == start }
    }

    companion object {
        fun capture(request: PrepRequest, a: Tape, b: Tape, pair: PreparedPair): EngineSeekAssets? {
            val plan = pair.transitionPlanV1 ?: return null
            if (request.occurrenceToken == null || request.machineGeneration != pair.generation ||
                request.outTrack.id != a.id || request.inTrack.id != b.id || pair.sampleRate != request.sampleRate ||
                plan.generation != pair.generation || plan.outTrackId != a.id || plan.inTrackId != b.id ||
                pair.outPcmVersion != a.asset || pair.inPcmVersion != b.asset ||
                pair.outRegion?.assetVersion != a.asset || pair.inRegion?.assetVersion != b.asset) return null
            return EngineSeekAssets(request.copy(positionSec = 0.0, machineGeneration = null), a, b,
                pair.frozenOutAnalysisV3 ?: return null, pair.frozenInAnalysisV3 ?: return null,
                plan.copy(planId = "", generation = 0, attachedStems = null, acousticVerification = null,
                    terminalHandoff = null, candidateEvidence = null, topScores = emptyList(),
                    personalization = PersonalizationDecision()),
                pair.djLevel, pair.mixEnergy, pair.autoEnergyDecision, DevOverrides.snapshot(),
                Window(pair.outRegion.start, pair.outRegion.left.size),
                Window(pair.inRegion.start, pair.inRegion.left.size), pair.outStems, pair.inStems,
                pair.useNoStemVariant || pair.preparedSessionNoStem)
        }
    }

    private fun bind(request: PrepRequest, outgoing: Tape, incoming: Tape, sourceMs: Long,
        out: TrackAnalysisV3, into: TrackAnalysisV3): TransitionPlanV1? {
        val gen = request.machineGeneration ?: return null
        if (a != outgoing || b != incoming || overrides != DevOverrides.snapshot() ||
            context != request.copy(positionSec = 0.0, machineGeneration = null)) return null
        // Equality includes the measured phrase grids, pickup, cue, vocal spans and protected events.
        // Reuse that exact placement or search again; never slide it to fit the remaining time.
        if (out != outEvidence || into != inEvidence) return null
        val exit = placement.frozenExitMs
        val cue = placement.frozenEntryMs
        val now = maxOf(sourceMs, (request.positionSec * 1000).toLong())
        // The club planner requires minimum lead, not the legacy four-bar READY cutoff.
        // Integrity floors and opening pickups were already resolved on this exact evidence.
        if (exit - now < MixMachineConfig.DEFAULT.minCommitLeadMs || exit < (request.minExitMs ?: 0) ||
            exit >= a.frames / 48 || cue >= b.frames / 48) return null
        val prefix = if (placement.isFloor) "floor" else "plan"
        return placement.copy(generation = gen, planId = "$prefix-$gen-${placement.recipeId}-seek-$exit-$cue")
    }

    fun rebuild(
        request: PrepRequest, outgoing: Tape, incoming: Tape, sourceMs: Long,
        out: TrackAnalysis, into: TrackAnalysis, outMap: SongMap?, inMap: SongMap?,
        sungOut: List<LoopMix.Span>?, sungIn: List<LoopMix.Span>?, caps: Int, stemsEnabled: Boolean,
    ): PreparedPair? {
        val outV3 = toV3ForPlanner(a.id, out, PhraseMaps.get(a.id), outMap, request.outTrack.durationSec)
        val inV3 = toV3ForPlanner(b.id, into, PhraseMaps.get(b.id), inMap, request.inTrack.durationSec)
        val placement = bind(request, outgoing, incoming, sourceMs, outV3, inV3) ?: return null
        if (placement.requiredStems.isNotEmpty() && (!stemsEnabled ||
                !ChoreoCaps.has(caps, ChoreoCaps.STEMS))) return null
        val input = PlanInput(request.outTrack, request.inTrack,
            out.copy(duration = request.outTrack.durationSec), into.copy(duration = request.inTrack.durationSec),
            outMap, inMap, sungOut, sungIn, level, request.sampleRate,
            sourceMs / 1000.0, request.albumOrder, !dry, caps = caps, mixEnergy = energy,
            machineGeneration = placement.generation, preferNoStemVariant = dry)
        val selected = DefaultTransitionPlanSelector().buildConcreteFromPlanV1(placement, input,
            input.outAnalysis.duration, input.inAnalysis.duration, preview = false) ?: return null
        return PreparedPair(a.id, b.id, djLevel = level, state = PrepState.PREPARED,
            outTitle = request.outTrack.title, outArtist = request.outTrack.artist,
            inTitle = request.inTrack.title, inArtist = request.inTrack.artist,
            generation = placement.generation, sampleRate = request.sampleRate, albumOrder = request.albumOrder,
            mixEnergy = energy, energyMode = request.energyMode, autoEnergyDecision = decision,
            outAnalysis = input.outAnalysis, inAnalysis = input.inAnalysis, outSongMap = outMap, inSongMap = inMap,
            sungOut = input.sungOut, sungIn = input.sungIn, frozenOutAnalysisV3 = outV3, frozenInAnalysisV3 = inV3,
            plan = selected.plan ?: return null, transitionPlanV1 = selected.transitionPlanV1 ?: return null,
            phraseScript = selected.phraseScript, v2Prep = selected.v2Prep, frozenRecipe = selected.frozenRecipe,
            plannedWindowStartSec = placement.frozenExitMs / 1000.0,
            plannedWindowEndSec = (placement.frozenExitMs + placement.overlapDurationMs) / 1000.0,
            straightRateMode = selected.straightRateMode, entryCueSec = placement.frozenEntryMs / 1000.0,
            outRegion = outWindow.read(a) ?: return null, inRegion = inWindow.read(b) ?: return null, outPcmVersion = a.asset, inPcmVersion = b.asset,
            outStems = outStems, inStems = inStems, useNoStemVariant = dry)
    }
}
