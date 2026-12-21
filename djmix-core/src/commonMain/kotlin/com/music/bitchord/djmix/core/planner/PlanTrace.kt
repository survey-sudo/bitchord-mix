package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * How many (length, start) placements each hard gate of `ClubEnginePlanner.place` rejected. Only the final
 * ("compact") pass is counted, because that is the pass whose failure ends a technique's attempt.
 */
internal class PlacementGates {
    /** No incoming cue (or incoming runway for the settle) fits this blend length. */
    var cue = 0
    /** The (exit, cue) pair was already rejected by an earlier attempt. */
    var rejected = 0
    /** Exit start below the effective floor. */
    var floor = 0
    /** Overlap would begin at or after the outgoing safe end. */
    var end = 0
    /** Overlap begins past the preferred 74-90% band (normal pass only). */
    var ceiling = 0
    /** Exit blocked by an outgoing vocal phrase. */
    var phrase = 0
    /** The outgoing runway cannot hold the blend or its loop. */
    var fit = 0

    private fun entries(): List<Pair<String, Int>> = listOf("cue" to cue, "rej" to rejected, "floor" to floor,
        "end" to end, "ceil" to ceiling, "phrase" to phrase, "fit" to fit)

    fun add(other: PlacementGates) {
        cue += other.cue; rejected += other.rejected; floor += other.floor; end += other.end
        ceiling += other.ceiling; phrase += other.phrase; fit += other.fit
    }

    /** The gate that rejected the most placements; ties resolve in pipeline order. Null when nothing was tried. */
    fun dominant(): String? = entries().filter { it.second > 0 }.maxByOrNull { it.second }?.first

    fun summary(): String = entries().filter { it.second > 0 }.joinToString(",") { "${it.first}=${it.second}" }
}

/**
 * How far a HOOK_BUILD_DROP got for one pair and which real gate stopped it, as short codes only:
 * no track ids, titles or audio-derived series. [stage] is the furthest funnel step reached
 * (craft -> offered -> floor -> hooks -> landing -> pairs -> generated); [hits] counts every
 * gate refusal along the way, in funnel order; [rank] is the last craft-order outcome when a
 * generated hook plan reached ranking. The best values are maxima over the loops/payoffs the
 * real gates already examined (loops that cleared every loop gate except score/salience, and
 * DROP payoffs at candidate landings), so a margin to the floor is visible without raw data.
 */
internal class HookDropTrace {
    var stage = "none"
    var rank = ""
    var bestLoopScore = 0f
    var bestSalience = 0f
    var bestDropScore = 0f
    private val hits = LinkedHashMap<String, Int>()

    fun hit(code: String) {
        hits[code] = (hits[code] ?: 0) + 1
    }

    fun noteLoop(loop: HookLoop) {
        if (loop.score > bestLoopScore) bestLoopScore = loop.score
        if (loop.hookSalience > bestSalience) bestSalience = loop.hookSalience
    }

    fun noteDrop(score: Float) {
        if (score > bestDropScore) bestDropScore = score
    }

    fun summary(): String {
        val text = buildString {
            append("stage=").append(stage)
            if (rank.isNotEmpty()) append(" rank=").append(rank)
            if (hits.isNotEmpty()) append(" hits=")
                .append(hits.entries.joinToString(",") { "${it.key}=${it.value}" })
            if (bestLoopScore > 0f) append(" loopBest=").append(hundredth(bestLoopScore))
                .append('/').append(hundredth(bestSalience))
            if (bestDropScore > 0f) append(" dropBest=").append(hundredth(bestDropScore))
        }
        return text
    }

    private fun hundredth(value: Float): String =
        if (value.isFinite()) ((value * 100).roundToInt() / 100.0).toString() else "?"
}

/**
 * Why a planning attempt produced nothing, collected while it ran and only rendered if it refused. It is a
 * handful of counters and short strings, so passing one is always cheap.
 */
internal class PlanTrace {
    private val causes = LinkedHashMap<String, MutableList<String>>()
    val gates = PlacementGates()
    /** HOOK_BUILD_DROP funnel for this pair; see [HookDropTrace]. Diagnostic only, never gates a plan. */
    val hookDrop = HookDropTrace()

    fun reject(technique: DjTechnique, cause: String) = reject(technique.name, cause)

    /**
     * Records a candidate that was generated but then dropped, under its craft move when it has one
     * (so a hook plan is not hidden behind the shared PHRASE_BLEND technique), else its technique name.
     * A dropped hook plan also leaves a hit on [hookDrop] under the same cause.
     */
    fun reject(plan: TransitionPlanV1, cause: String) {
        val move = plan.choreography?.craft?.move
        reject(move?.name ?: plan.choreography?.technique?.name ?: "recipe:${plan.recipeId}", cause)
        if (move == CraftMove.HOOK_BUILD_DROP) hookDrop.hit("scored:" + cause.substringBefore(':'))
    }

    private fun reject(label: String, cause: String) {
        val names = causes.getOrPut(cause) { ArrayList() }
        if (label !in names) names += label
    }

    fun detail(request: PlannerRequest): String {
        val text = buildString {
            append(HEADLINE).append(" | ").append(snapshot(request))
            // The hook funnel rides early so the 800-char cap cannot crowd it out of a refusal.
            append(" | hook=").append(hookDrop.summary())
            append(" | energy=").append(request.mixEnergy).append('[')
            val parts = causes.map { (cause, names) -> "$cause=${names.joinToString(",")}" } +
                listOfNotNull(gates.summary().takeIf { it.isNotEmpty() }?.let { "gates $it" })
            append(parts.joinToString("; ").ifEmpty { "nothing tried" }).append(']')
        }
        return if (text.length <= MAX_CHARS) text else text.take(MAX_CHARS - 1) + "…"
    }

    private fun snapshot(request: PlannerRequest): String {
        val out = request.outTrack
        val inn = request.inTrack
        return "out=${one(out.bpm)}bpm in=${one(inn.bpm)}bpm grid=${hundredth(min(out.gridConfidence, inn.gridConfidence))} " +
            "dur=${out.durationMs} pos=${request.positionMs} inIntro=${inn.silentIntroEndMs} " +
            "minSafe=${out.minSafeExitMs} exitFloor=${TrackSignalOps.exitFloorMs(out)} safeEnd=${TrackSignalOps.safeOutEndMs(out)}" +
            (request.minExitMs?.let { " minExit=$it" } ?: "") + " struct=${structure(out)}/${structure(inn)}"
    }

    private fun structure(track: TrackAnalysisV3): String =
        if (track.structure.sections.isEmpty() && track.structure.phrases.isEmpty()) "empty"
        else "${track.structure.sections.size}s${track.structure.phrases.size}p"

    private fun one(value: Double): String = if (value.isFinite()) ((value * 10).roundToLong() / 10.0).toString() else "?"

    private fun hundredth(value: Float): String = if (value.isFinite()) ((value * 100).roundToInt() / 100.0).toString() else "?"

    companion object {
        /** Existing telemetry greps match this prefix; keep it. */
        const val HEADLINE = "No mode-compatible placement without a measured acoustic defect"
        private const val MAX_CHARS = 800

        /** `verifier:<defect>` for a plan the acoustic verifier measured as unsafe to ship. */
        fun verifierCause(decision: NativeSessionAdmissionDecision): String = when (decision) {
            NativeSessionAdmissionDecision.Admitted -> "verifier:none"
            NativeSessionAdmissionDecision.NonFinitePcm -> "verifier:non-finite-pcm"
            is NativeSessionAdmissionDecision.PeakClipping ->
                "verifier:clipping" + (decision.truePeakDbtp?.takeIf { it.isFinite() }
                    ?.let { "@" + (it * 10).roundToLong() / 10.0 + "dBTP" } ?: "")
        }
    }
}
