package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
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
 * Why a planning attempt produced nothing, collected while it ran and only rendered if it refused. It is a
 * handful of counters and short strings per rung, so passing one is always cheap.
 */
internal class PlanTrace(initial: DjLevel) {
    private class Rung(val level: DjLevel) {
        val causes = LinkedHashMap<String, MutableList<String>>()
        val gates = PlacementGates()
        val notes = ArrayList<String>()
    }

    private val rungs = arrayListOf(Rung(initial))
    private var current = rungs.first()

    /** Gate totals of the rung being planned. */
    val gates: PlacementGates get() = current.gates

    fun beginRung(level: DjLevel) {
        if (current.level == level) return
        current = Rung(level)
        rungs += current
    }

    fun reject(technique: DjTechnique, cause: String) = reject(technique.name, cause)

    /** Records a candidate that was generated but then dropped, under its technique (or recipe) name. */
    fun reject(plan: TransitionPlanV1, cause: String) =
        reject(plan.choreography?.technique?.name ?: "recipe:${plan.recipeId}", cause)

    private fun reject(label: String, cause: String) {
        val names = current.causes.getOrPut(cause) { ArrayList() }
        if (label !in names) names += label
    }

    fun note(text: String) {
        if (text.isNotBlank()) current.notes += text.take(NOTE_CHARS)
    }

    /**
     * Leading text kept for telemetry greps, then the analysis snapshot, then one section per rung tried. A
     * technique that failed for the same cause on an earlier rung is not spelled out again ("+3 as above"), which
     * keeps a three-rung refusal near 600 characters.
     */
    fun detail(request: PlannerRequest): String {
        val spelledOut = HashMap<String, MutableSet<String>>()
        val text = buildString {
            append(HEADLINE).append(" | ").append(snapshot(request))
            for (rung in rungs) {
                append(" | ").append(rung.level.name).append('[')
                val causes = rung.causes.map { (cause, names) ->
                    val before = spelledOut.getOrPut(cause) { HashSet() }
                    val fresh = names.filter { before.add(it) }
                    val repeated = names.size - fresh.size
                    "$cause=" + (fresh + listOfNotNull("+$repeated as above".takeIf { repeated > 0 })).joinToString(",")
                }
                val parts = causes + rung.notes +
                    listOfNotNull(rung.gates.summary().takeIf { it.isNotEmpty() }?.let { "gates $it" })
                append(parts.joinToString("; ").ifEmpty { "nothing tried" }).append(']')
            }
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
        private const val NOTE_CHARS = 90
    }
}
