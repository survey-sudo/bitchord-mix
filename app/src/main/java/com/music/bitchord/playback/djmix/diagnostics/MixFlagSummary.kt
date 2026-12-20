package com.music.bitchord.playback.djmix.diagnostics

import com.music.bitchord.playback.djmix.EngineMixReceipt
import com.music.bitchord.playback.djmix.compact
import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.ENGINE_VERSION
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.MixTelemetryV3
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.playback.audio.OutputMeter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The human-readable `summary.txt` at the top of a "Flag this mix" bundle, and the `output_meter.csv`
 * next to it. Pure functions over the same frozen plan / script / telemetry the bundle already
 * carries, so the owner can paste ~60 lines of plain text instead of a zip.
 *
 * Time vocabulary: *mix time* is seconds on the script's lane clock, where 0 is the planned exit on
 * the outgoing deck. *Strike* is the swap downbeat, where the incoming drop lands (the plan's
 * `swapDownbeatMs`, mix time `(swap - exit)`), the same definition the curve compiler uses.
 */
object MixFlagSummary {

    data class Input(
        val appVersion: String,
        val createdAtMs: Long,
        val plan: TransitionPlanV1?,
        val script: TransitionScriptV1?,
        val outAnalysis: TrackAnalysisV3?,
        val inAnalysis: TrackAnalysisV3?,
        /** Label the pill showed when the owner flagged; falls back to the plan's recipe name. */
        val pillLabel: String? = null,
        /** `MixTelemetryV3` JSONL lines (the 5 minute ring). */
        val telemetryV3: List<String> = emptyList(),
        /** `AutomixTelemetry` JSONL lines: mix.fire, mix.classic.reason, mix.watchdog, mix.complete. */
        val automixEvents: List<String> = emptyList(),
        val meter: List<OutputMeter.Row> = emptyList(),
        /** Actual heard native execution receipt from `EnginePlayer`, when available. */
        val heardReceipt: EngineMixReceipt? = null,
    )

    /** One lane evaluated around the strike. */
    data class LaneReport(
        val label: String,
        val unit: LaneUnit,
        val values: List<Double>,
        val maxStep: Double,
        val stepFrom: Double,
        val stepTo: Double,
        val stepAtSec: Double,
        val abrupt: Boolean,
    )

    enum class LaneUnit(val abruptAt: Double, val decimals: Int) {
        /** Linear gain / send / wet in roughly 0..1: 0.25 per 10 ms empties a fader in 40 ms. */
        LINEAR(0.25, 2),
        DB(6.0, 1),
        /** Hz or a Q multiplier: judged as a ratio, two-fold per 10 ms. */
        RATIO(2.0, 0),
    }

    const val ABRUPT_DROP_DB = 20.0
    private const val LANE_ROW_CAP = 20
    private const val BLOCK_MS = OutputMeter.BLOCK_MS.toLong()
    private const val WINDOW_BLOCKS = 40
    private val SKIP_KEYS = setOf(
        "ts", "seq", "ev", "attemptId", "scrubEpoch", "planRevision", "buildGeneration", "outId", "inId",
        "outRenditionRevision", "inRenditionRevision", "outAnalysisRevision", "inAnalysisRevision",
        "executionScope", "key",
    )
    private val json = Json { ignoreUnknownKeys = true }

    fun build(input: Input): String = buildString {
        val plan = input.plan
        append("BitChord mix flag | app ").append(input.appVersion)
        append(" | engine ").append(ENGINE_VERSION)
        append(" | ").appendLine(utc(input.createdAtMs))
        if (plan == null) {
            appendLine("No transition plan was retained for this flag; see manifest.json warnings.")
            appendMeterTail(input, null)
            return@buildString
        }
        val pill = input.pillLabel?.takeIf { it.isNotBlank() } ?: plan.recipeName
        appendLine("plan ${plan.planId} (gen ${plan.generation})")
        appendLine(
            "move: \"$pill\" | recipe ${plan.recipeId} \"${plan.recipeName}\" | " +
                "technique ${plan.choreography?.technique ?: input.script?.archetypeTechnique ?: "?"} | " +
                "DJ level ${plan.djLevel} | geometry ${plan.geometry}" + if (plan.isLastResort) " | LAST RESORT" else "",
        )
        appendLine(trackLine("OUT", plan.outTrackId, plan.outTitle, input.outAnalysis))
        appendLine(trackLine("IN ", plan.inTrackId, plan.inTitle, input.inAnalysis))
        val attached = input.script?.stems?.map { it.deck to it.stem }?.toSet()
            ?: plan.attachedStems?.map { it.deck to it.stem }?.toSet()
        for (deck in listOf(DeckTarget.OUT, DeckTarget.IN)) {
            val kinds = attached?.filter { it.first == deck }?.map { it.second.name }?.sorted()
            val detail = when {
                kinds == null -> "unknown (no committed renderer evidence)"
                kinds.isEmpty() -> "none attached"
                else -> kinds.joinToString(",") + " attached"
            }
            appendLine("stems ${deck.name}: $detail")
        }
        appendLine("score: musical=${plan.scoreParts["musical"]} taste=${plan.scoreParts["taste"] ?: plan.tasteAdjustment} reason=${plan.personalization.reason}")
        plan.candidateEvidence?.let { appendLine("ranked: ${it.compact()}") }
        plan.acousticVerification?.let { report ->
            appendLine("acoustic: ${report.source} ${report.verdict}" + (report.probeNote?.let { " | $it" } ?: ""))
        }

        val geometry = input.script?.renderGeometry
        val sr = input.script?.sampleRateHz ?: 48_000
        val exitSec = plan.frozenExitMs / 1000.0
        val strikeMix = (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
        appendLine()
        appendLine("TIMES (seconds; mix 0 = planned exit; strike = swap downbeat = where B lands)")
        appendLine("%-9s %8s %10s %10s".format("event", "mix", "out-track", "in-track"))
        fun timeRow(name: String, mix: Double?, out: Double?, inn: Double?) =
            appendLine("%-9s %8s %10s %10s".format(name, fmt(mix, 3), fmt(out, 3), fmt(inn, 3)))
        fun outAt(mix: Double) = geometry?.out?.let { trackSecAt(it, sr, mix) } ?: (exitSec + mix)
        fun inAt(mix: Double) = geometry?.inbound?.let { trackSecAt(it, sr, mix) }
        timeRow("exit", 0.0, exitSec, null)
        if (geometry != null) timeRow("in-start", geometry.incomingStartMixSec, outAt(geometry.incomingStartMixSec), geometry.incomingStartTrackSec)
        else timeRow("in-cue", null, null, plan.frozenEntryMs / 1000.0)
        timeRow("strike", strikeMix, plan.swapDownbeatMs / 1000.0, inAt(strikeMix))
        val handoverMix = geometry?.handoverMixSec ?: (plan.overlapDurationMs / 1000.0)
        timeRow("handover", handoverMix, outAt(handoverMix), geometry?.handoverTrackSec)
        appendLine("bar %.3fs, beat %.3fs, overlap %.3fs".format(plan.barDurationMs / 1000.0, plan.barDurationMs / 4000.0, plan.overlapDurationMs / 1000.0))

        val exec = Execution.from(input, plan)
        appendLine()
        appendLine("EXECUTION route=${exec.route}" + if (exec.reasons.isNotEmpty()) " | why: ${exec.reasons.joinToString("; ")}" else "")
        exec.heardLine?.let(::appendLine)
        exec.lines.forEach(::appendLine)

        val script = input.script
        val reports = if (script != null) laneReports(script, plan, strikeMix) else emptyList()
        appendLaneSection(reports, plan, strikeMix, script != null)

        appendMeterTail(input, exec.landingWallMs(plan, geometry, sr, strikeMix))
    }

    // ---- tracks / times ---------------------------------------------------------------------

    private fun trackLine(tag: String, id: String, title: String, a: TrackAnalysisV3?): String {
        val name = title.ifBlank { "?" }
        val analysis = if (a == null) "analysis n/a" else
            "bpm %.2f (grid %.2f) key %s analysis %s".format(Locale.US, a.bpm, a.gridConfidence, a.keyCamelot ?: "?", a.analysisLevel)
        return "$tag \"$name\" [$id] $analysis"
    }

    /** Track seconds on a deck at [mixSec], interpolating the deck's knots (extrapolating the end segments). */
    internal fun trackSecAt(setup: DeckRenderSetupV1, sampleRate: Int, mixSec: Double): Double? {
        val frames = setup.knotFrames
        val positions = setup.knotPositions
        if (frames.size < 2 || frames.size != positions.size) return null
        val at = mixSec * sampleRate
        var hi = frames.indexOfFirst { it >= at }
        if (hi < 1) hi = if (hi == 0) 1 else frames.lastIndex
        val lo = hi - 1
        val span = frames[hi] - frames[lo]
        if (span <= 0.0) return null
        val pos = positions[lo] + (positions[hi] - positions[lo]) * ((at - frames[lo]) / span)
        return setup.regionStartSec + pos / sampleRate
    }

    /** Inverse of [trackSecAt]: mix seconds at which the deck reaches [trackSec]. */
    internal fun mixSecAt(setup: DeckRenderSetupV1, sampleRate: Int, trackSec: Double): Double? {
        val frames = setup.knotFrames
        val positions = setup.knotPositions
        if (frames.size < 2 || frames.size != positions.size) return null
        val pos = (trackSec - setup.regionStartSec) * sampleRate
        var hi = positions.indexOfFirst { it >= pos }
        if (hi < 1) hi = if (hi == 0) 1 else positions.lastIndex
        val lo = hi - 1
        val span = positions[hi] - positions[lo]
        if (span <= 0.0) return null
        return (frames[lo] + (frames[hi] - frames[lo]) * ((pos - positions[lo]) / span)) / sampleRate
    }

    // ---- automation lanes -------------------------------------------------------------------

    private class Lane(val label: String, val unit: LaneUnit, val times: List<Double>, val values: List<Float>, val exponential: Boolean)

    private fun lanesOf(script: TransitionScriptV1): List<Lane> {
        val out = ArrayList<Lane>()
        for (lane in script.envelopes) {
            val deck = if (lane.deck == DeckTarget.OUT) "OUT" else "IN"
            out += Lane("$deck ${envelopeName(lane.kind)}", envelopeUnit(lane.kind), lane.timesSec, lane.values, lane.exponential)
        }
        fun rack(deck: String, lanes: List<Vc109AutomationLane>) {
            for (lane in lanes) out += Lane("$deck ${rackName(lane.kind)}", LaneUnit.LINEAR, lane.timesSec, lane.values, false)
        }
        script.vc108Rack?.let { rack("OUT", it.outgoing.lanes); rack("IN", it.incoming.lanes) }
        return out
    }

    private fun envelopeName(kind: EnvelopeKind): String = when (kind) {
        EnvelopeKind.GAIN -> "gain"
        EnvelopeKind.LOW_DB -> "low dB"
        EnvelopeKind.MID_DB -> "mid dB"
        EnvelopeKind.HIGH_DB -> "high dB"
        EnvelopeKind.HIGH_PASS_HZ -> "HPF Hz"
        EnvelopeKind.LOW_PASS_HZ -> "LPF Hz"
        EnvelopeKind.ECHO_SEND -> "echo send"
        EnvelopeKind.REVERB_SEND -> "reverb send"
        EnvelopeKind.RISER_LEVEL -> "riser"
        EnvelopeKind.STEM_VOCALS -> "stem vocals"
        EnvelopeKind.STEM_DRUMS -> "stem drums"
        EnvelopeKind.STEM_BASS -> "stem bass"
        EnvelopeKind.STEM_OTHER -> "stem other"
        else -> kind.name.lowercase(Locale.US).replace('_', ' ')
    }

    private fun envelopeUnit(kind: EnvelopeKind): LaneUnit = when (kind) {
        EnvelopeKind.LOW_DB, EnvelopeKind.MID_DB, EnvelopeKind.HIGH_DB -> LaneUnit.DB
        EnvelopeKind.HIGH_PASS_HZ, EnvelopeKind.LOW_PASS_HZ, EnvelopeKind.FILTER_RES -> LaneUnit.RATIO
        else -> LaneUnit.LINEAR
    }

    private fun rackName(kind: Vc109LaneKind): String = when (kind) {
        Vc109LaneKind.LR4_LOW_GAIN -> "LR4 low"
        Vc109LaneKind.LR4_LOW_MID_GAIN -> "LR4 low-mid"
        Vc109LaneKind.LR4_HIGH_MID_GAIN -> "LR4 high-mid"
        Vc109LaneKind.LR4_AIR_GAIN -> "LR4 air"
        Vc109LaneKind.HARMONIC_RISER_LEVEL -> "harmonic riser"
        Vc109LaneKind.ENERGY_GAIN -> "energy"
        Vc109LaneKind.VOCAL_FOREGROUND -> "vocal foreground"
        Vc109LaneKind.FLANGER_LANE_WET -> "flanger wet"
        Vc109LaneKind.FLANGER_LANE_FEEDBACK -> "flanger feedback"
        Vc109LaneKind.FLANGER_LANE_PERIOD -> "flanger period"
    }

    /** Piecewise-linear lane value at [t], held before the first and after the last point. */
    internal fun laneValueAt(times: List<Double>, values: List<Float>, exponential: Boolean, t: Double): Double {
        if (t <= times.first()) return values.first().toDouble()
        if (t >= times.last()) return values.last().toDouble()
        var hi = 1
        while (times[hi] < t) hi++
        val t0 = times[hi - 1]
        val t1 = times[hi]
        val v0 = values[hi - 1].toDouble()
        val v1 = values[hi].toDouble()
        if (t1 <= t0) return v1
        val f = (t - t0) / (t1 - t0)
        return if (exponential && v0 > 0.0 && v1 > 0.0) v0 * (v1 / v0).pow(f) else v0 + (v1 - v0) * f
    }

    private fun stepSize(unit: LaneUnit, from: Double, to: Double): Double = when (unit) {
        LaneUnit.RATIO -> if (from > 0.0 && to > 0.0) max(from / to, to / from) else if (from == to) 1.0 else Double.POSITIVE_INFINITY
        else -> abs(to - from)
    }

    /** Lane values at strike -1 bar / -1 beat / 0 / +1 beat / +1 bar and the steepest 10 ms change within +-1 bar. */
    fun laneReports(script: TransitionScriptV1, plan: TransitionPlanV1, strikeMix: Double): List<LaneReport> {
        val bar = plan.barDurationMs / 1000.0
        val beat = bar / 4.0
        val probes = listOf(strikeMix - bar, strikeMix - beat, strikeMix, strikeMix + beat, strikeMix + bar)
        return lanesOf(script).filter { it.times.isNotEmpty() && it.times.size == it.values.size }.map { lane ->
            val values = probes.map { laneValueAt(lane.times, lane.values, lane.exponential, it) }
            var best = if (lane.unit == LaneUnit.RATIO) 1.0 else 0.0
            var from = values[2]
            var to = values[2]
            var at = strikeMix
            val steps = ((2 * bar) * 1000).toInt()
            for (i in 0..steps) {
                val t = strikeMix - bar + i / 1000.0
                val a = laneValueAt(lane.times, lane.values, lane.exponential, t)
                val b = laneValueAt(lane.times, lane.values, lane.exponential, t + 0.010)
                val size = stepSize(lane.unit, a, b)
                if (size > best) { best = size; from = a; to = b; at = t }
            }
            LaneReport(lane.label, lane.unit, values, best, from, to, at, best >= lane.unit.abruptAt)
        }
    }

    private fun StringBuilder.appendLaneSection(reports: List<LaneReport>, plan: TransitionPlanV1, strikeMix: Double, haveScript: Boolean) {
        appendLine()
        if (!haveScript) {
            appendLine("LANES: no script retained")
            return
        }
        val bar = plan.barDurationMs / 1000.0
        appendLine("LANES around strike (%.3fs): value at -1 bar | -1 beat | strike | +1 beat | +1 bar ; steepest change in any 10 ms within +-1 bar".format(Locale.US, strikeMix))
        val moving = reports.filter { it.maxStep > baseline(it.unit) || it.values.max() != it.values.min() }
        val constant = reports - moving.toSet()
        val shown = if (moving.size <= LANE_ROW_CAP) moving else
            moving.sortedByDescending { it.maxStep / it.unit.abruptAt }.take(LANE_ROW_CAP).sortedBy { moving.indexOf(it) }
        for (r in shown) {
            val cells = r.values.joinToString(" ") { fmt(it, r.unit.decimals).padStart(7) }
            appendLine(
                "%-18s %s | max 10ms: %s -> %s (%s) @%.3fs%s".format(
                    r.label, cells, fmt(r.stepFrom, r.unit.decimals), fmt(r.stepTo, r.unit.decimals),
                    stepText(r), r.stepAtSec, if (r.abrupt) "  ABRUPT" else "",
                ),
            )
        }
        if (moving.size > shown.size) appendLine("(+${moving.size - shown.size} quieter moving lanes not shown)")
        if (constant.isNotEmpty()) appendLine("constant within +-1 bar: " + constant.joinToString(", ") { it.label })
        val abrupt = reports.filter { it.abrupt }.sortedByDescending { it.maxStep / it.unit.abruptAt }
        appendLine(
            if (abrupt.isEmpty()) "ABRUPT lanes (>= per-10ms limit): none (bar %.3fs)".format(Locale.US, bar)
            else "ABRUPT lanes: " + abrupt.take(4).joinToString("; ") { "${it.label} ${stepText(it)}@${"%.3f".format(Locale.US, it.stepAtSec)}s" } +
                if (abrupt.size > 4) " (+${abrupt.size - 4} more)" else "",
        )
    }

    private fun baseline(unit: LaneUnit) = if (unit == LaneUnit.RATIO) 1.0 else 0.0

    private fun stepText(r: LaneReport) = when (r.unit) {
        LaneUnit.RATIO -> "x%.1f".format(Locale.US, r.maxStep)
        LaneUnit.DB -> "%.1f dB".format(Locale.US, r.maxStep)
        LaneUnit.LINEAR -> "d%.2f".format(Locale.US, r.maxStep)
    }

    // ---- execution route --------------------------------------------------------------------

    private class Event(val name: String, val ts: Long, val fields: Map<String, String?>)

    private class Execution(
        val route: String,
        val reasons: List<String>,
        val lines: List<String>,
        val heardLine: String?,
        val fireTs: Long?,
        val fireActualStartMs: Long?,
    ) {
        /** Wall time the strike reaches the sink, from when mix.fire saw the out deck at a known position. */
        fun landingWallMs(plan: TransitionPlanV1, geometry: com.music.bitchord.djmix.core.contracts.RenderGeometryV1?, sr: Int, strikeMix: Double): Long? {
            val ts = fireTs ?: return null
            val actual = fireActualStartMs
            val fireMix = when {
                actual == null -> 0.0
                geometry != null -> mixSecAt(geometry.out, sr, actual / 1000.0) ?: ((actual - plan.frozenExitMs) / 1000.0)
                else -> (actual - plan.frozenExitMs) / 1000.0
            }
            return ts + ((strikeMix - fireMix) * 1000.0).toLong()
        }

        companion object {
            fun from(input: Input, plan: TransitionPlanV1): Execution {
                val events = input.automixEvents.mapNotNull(::parseEvent)
                    .filter { it.fields["outId"]?.let { id -> id == plan.outTrackId } != false }
                    .filter { it.fields["inId"]?.let { id -> id == plan.inTrackId } != false }
                    .sortedBy { it.ts }
                val v3 = input.telemetryV3.mapNotNull { line ->
                    runCatching { json.decodeFromString(MixTelemetryV3.serializer(), line) }.getOrNull()
                }.filter { it.planId == plan.planId }
                val fires = events.filter { it.name == "mix.fire" && it.fields["stage"] == "executed" }
                // The continuous engine logs its own route: the script it started (with its ladder step)
                // and any return to ExoPlayer. Its start stands in for mix.fire on the meter's clock.
                val engineStarts = events.filter { it.name == "engine.script_started" }
                val engineFallbacks = events.filter {
                    it.name == "engine.fallback_armed" || it.name == "engine.fallback_started" ||
                        it.name == "engine.fallback_refused" || it.name == "engine.fallback_skipped"
                }
                val engineBoundaries = events.filter {
                    it.name == "engine.handover" || it.name == "engine.gapless_boundary" || it.name == "engine.gapless_ready"
                }
                val engineMissed = events.filter {
                    it.name == "engine.engine_attempt_missed" || it.name == "engine.tape_starved" ||
                        it.name == "engine.thermal_deferred"
                }
                val engineThermalDeferred = events.filter { it.name == "engine.thermal_deferred" }
                val classicReasons = events.filter { it.name == "mix.classic.reason" }
                val floorReasons = events.filter { it.name == "mix.floor.reason" }
                val watchdogs = events.filter { it.name == "mix.watchdog" }
                val completes = events.filter { it.name == "mix.complete" }
                val failed = v3.filter { it.eventType == TelemetryEventType.MIX_FAILED || it.eventType == TelemetryEventType.MIX_REFUSED }
                val nativeFire = fires.any {
                    it.fields["executionMarker"] == "native-takeover-observed" || it.fields["engine"] == "v2-native"
                }
                val classicFire = fires.any {
                    it.fields["executionMarker"] == "classic-fade-fired" || it.fields["engine"] == "classic" || it.fields["path"] == "classic"
                } || classicReasons.isNotEmpty() || v3.any { it.eventType == TelemetryEventType.MIX_CLASSIC }
                val reasons = LinkedHashSet<String>()
                classicReasons.forEach { e -> e.fields["reason"]?.takeIf { it.isNotBlank() && it != "none" }?.let { reasons += "classic: $it" } }
                floorReasons.forEach { e -> e.fields["reason"]?.let { reasons += "floor: $it" } }
                fires.forEach { e -> e.fields["fallbackReason"]?.takeIf { it.isNotBlank() && it != "none" }?.let { reasons += "fallback: $it" } }
                watchdogs.forEach { e -> e.fields["reason"]?.takeIf { it.isNotBlank() }?.let { reasons += "watchdog: $it" } }
                failed.forEach { e -> reasons += "${e.eventType.wireName}: ${e.reason ?: e.detail ?: "?"}" }
                completes.forEach { e ->
                    if (e.fields["outcome"].let { it != null && it != "ok" && it != "completed" && it != "handoff" })
                        e.fields["reason"]?.takeIf { it.isNotBlank() && it != "null" }?.let { reasons += "complete: $it" }
                }
                engineMissed.forEach { e -> reasons += "engine: ${e.name.removePrefix("engine.")} ${e.fields["detail"].orEmpty()}".trim() }
                engineFallbacks.forEach { e ->
                    if (e.name == "engine.fallback_started") reasons += "engine: fallback_fade started"
                    else if (e.name == "engine.fallback_refused" || e.name == "engine.fallback_skipped") {
                        reasons += "engine: ${e.name.removePrefix("engine.")} ${e.fields["detail"].orEmpty()}".trim()
                    }
                }
                engineBoundaries.forEach { e ->
                    if (e.name == "engine.gapless_boundary") {
                        val detail = e.fields["detail"].orEmpty()
                        reasons += if (detail.contains("fallback_fade")) "engine: gapless_boundary fallback_fade" else "engine: gapless_boundary"
                    }
                }
                val receipt = input.heardReceipt
                val route = when {
                    engineStarts.isNotEmpty() && fires.isEmpty() && !classicFire ->
                        "ENGINE (${engineStarts.last().fields["step"] ?: "?"})"
                    fires.isEmpty() && !classicFire &&
                        (engineFallbacks.any { it.name == "engine.fallback_started" } ||
                            receipt?.let { it.safetyNet || it.outcome == "FALLBACK" } == true) ->
                        "ENGINE (FALLBACK)"
                    fires.isEmpty() && !classicFire &&
                        engineBoundaries.any { it.name == "engine.gapless_boundary" || it.name == "engine.gapless_ready" } ->
                        "ENGINE (GAPLESS)"
                    fires.isEmpty() && !classicFire && receipt != null ->
                        "ENGINE (${receipt.outcome})"
                    nativeFire && !classicFire && (fires.any { it.fields["route"] == "FLOOR" } || plan.isFloor) -> "FLOOR"
                    failed.isNotEmpty() -> "FAILED"
                    watchdogs.isNotEmpty() -> "WATCHDOG" + if (nativeFire && !classicFire) "(native)" else if (classicFire) "(classic)" else ""
                    classicFire && nativeFire -> "NATIVE then CLASSIC"
                    nativeFire -> "NATIVE"
                    classicFire -> "CLASSIC"
                    engineThermalDeferred.isNotEmpty() -> "ENGINE (THERMAL DEFERRED)"
                    else -> "UNKNOWN (no mix.fire for this pair in the log)"
                }
                val heardLine = if (receipt != null) {
                    val deltaMs = if (receipt.plannedOverlapMs > 0L) receipt.actualHeardOverlapMs - receipt.plannedOverlapMs else null
                    val deltaText = deltaMs?.let { if (it >= 0L) "+${it}ms" else "${it}ms" } ?: "n/a"
                    val heardTakeover = receipt.heardTakeoverFrame?.toString() ?: "none"
                    "heard: outcome=${receipt.outcome} safetyNet=${receipt.safetyNet} origin=${receipt.originFrame} " +
                        "firstIn=${receipt.firstInFrame} takeover=${receipt.takeoverFrame} heardTakeover=$heardTakeover " +
                        "handover=${receipt.handoverFrame} overlap=${receipt.actualHeardOverlapMs}ms " +
                        "(planned ${receipt.plannedOverlapMs}ms, delta $deltaText)"
                } else {
                    val observed = (engineBoundaries + engineFallbacks).lastOrNull {
                        it.name == "engine.handover" || it.name == "engine.fallback_started" || it.name == "engine.gapless_boundary"
                    }
                    observed?.let { e ->
                        val frame = e.fields["frame"] ?: "?"
                        val detail = e.fields["detail"]?.takeIf { it.isNotBlank() } ?: "-"
                        "heard: ev=${e.name} frame=$frame detail=$detail (planned overlap ${plan.overlapDurationMs}ms)"
                    }
                }
                val origin = events.firstOrNull()?.ts ?: 0L
                val lines = ArrayList<String>()
                for (e in (fires + engineStarts + engineFallbacks + engineBoundaries + engineMissed + classicReasons + floorReasons + watchdogs + completes).sortedBy { it.ts }.take(8)) {
                    lines += "  ${e.name} t+%.1fs ".format(Locale.US, (e.ts - origin) / 1000.0) + describe(e)
                }
                for (e in failed.take(3)) lines += "  v3 ${e.eventType.wireName} state=${e.state} reason=${e.reason ?: "-"} detail=${e.detail ?: "-"}"
                if (lines.isEmpty()) lines += "  (no mix.fire / mix.classic.reason / mix.watchdog / mix.complete / mix.failed events matched this pair)"
                val fire = fires.lastOrNull()
                if (fire == null && engineStarts.isNotEmpty()) {
                    // The engine starts its script at the plan's exit; its log time leads the speaker by the
                    // output ring, so the landing estimate is coarser than a sink's mix.fire.
                    return Execution(route, reasons.toList(), lines, heardLine, engineStarts.last().ts, null)
                }
                return Execution(route, reasons.toList(), lines, heardLine, fire?.ts, fire?.fields?.get("actualStartMs")?.toDoubleOrNull()?.toLong())
            }

            private fun describe(e: Event): String {
                val picked = e.fields.entries.filter { (k, v) -> k !in SKIP_KEYS && v != null && v != "null" && v.isNotEmpty() }
                    .joinToString(" ") { (k, v) -> "$k=$v" }
                return if (picked.length > 150) picked.take(147) + "..." else picked
            }

            private fun parseEvent(line: String): Event? = runCatching {
                val obj: JsonObject = json.parseToJsonElement(line).jsonObject
                val fields = obj.mapValues { (_, v) -> if (v is JsonNull) null else (v as? JsonPrimitive)?.contentOrNull ?: v.toString() }
                Event(fields["ev"] ?: return null, fields["ts"]?.toLongOrNull() ?: 0L, fields)
            }.getOrNull()
        }
    }

    // ---- output meter -----------------------------------------------------------------------

    private fun StringBuilder.appendMeterTail(input: Input, landingWallMs: Long?) {
        appendLine()
        val rows = input.meter
        if (rows.isEmpty()) {
            appendLine("OUTPUT METER: no rows (nothing metered yet, or the bit-perfect route was active)")
            return
        }
        val sinks = rows.groupingBy { it.sink }.eachCount().entries.joinToString(" ") { "${it.key}x${it.value}" }
        val newest = rows.maxOf { it.wallMs }
        appendLine("OUTPUT METER: ${rows.size} blocks of 50 ms (${sinks}), newest ${utc(newest)}; full table in output_meter.csv")
        if (landingWallMs == null) {
            appendLine("landing window: unavailable (needs a mix.fire event to place the strike on the meter's wall clock)")
            return
        }
        val bucketMs = BLOCK_MS
        val centre = Math.floorDiv(landingWallMs, bucketMs)
        val first = centre - WINDOW_BLOCKS / 2
        val merged = mergedOutputPower(rows, first, WINDOW_BLOCKS)
        appendLine(
            "landing window: strike estimated at wall ${utc(landingWallMs)} from mix.fire (about +-0.3 s: the meter stamps blocks as they reach the sink). " +
                "Merged A+B dBFS RMS per 50 ms (latest block per sink, held at most 150 ms); t in 50 ms ticks, 0 = estimate.",
        )
        if (merged.isEmpty()) {
            appendLine("  no meter rows inside +-1 s of the estimate")
            return
        }
        fun level(b: Long, band: Int): Int? = merged[b]?.get(band)?.let { dbOf(it) }?.roundToInt()
        fun row(label: String, cells: List<String>) = appendLine("%-5s".format(label) + cells.joinToString("") { it.padStart(4) })
        row("t", (0 until WINDOW_BLOCKS).map { (it - WINDOW_BLOCKS / 2).toString() })
        val names = listOf("low", "mid", "high")
        for (band in 0..2) row(names[band], (0 until WINDOW_BLOCKS).map { level(first + it, band)?.coerceAtLeast(-99)?.toString() ?: "." })
        val findings = ArrayList<String>()
        for (band in 0..2) {
            var worst = 0.0
            var at = 0
            for (k in 0 until WINDOW_BLOCKS - 2) {
                val a = merged[first + k]?.get(band)?.let(::dbOf) ?: continue
                val b = merged[first + k + 2]?.get(band)?.let(::dbOf) ?: continue
                if (a - b > worst) { worst = a - b; at = k - WINDOW_BLOCKS / 2 }
            }
            if (worst >= ABRUPT_DROP_DB) findings += "${names[band]} -%.0f dB within 100 ms from t=%d".format(Locale.US, worst, at)
        }
        appendLine(if (findings.isEmpty()) "drops >= ${ABRUPT_DROP_DB.toInt()} dB within 100 ms: none" else "ABRUPT output drops (>= ${ABRUPT_DROP_DB.toInt()} dB in 100 ms): ${findings.joinToString("; ")}")
    }

    /** Sink callbacks have independent wall clocks. Standby silence must not erase active output. */
    internal fun mergedOutputPower(rows: List<OutputMeter.Row>, first: Long, count: Int): Map<Long, DoubleArray> {
        val sorted = rows.sortedBy { it.wallMs }
        val latest = HashMap<String, OutputMeter.Row>()
        val merged = HashMap<Long, DoubleArray>()
        var index = 0
        for (bucket in first until first + count) {
            val endMs = (bucket + 1) * BLOCK_MS
            while (index < sorted.size && sorted[index].wallMs < endMs) {
                val row = sorted[index++]
                // Even silence replaces this sink's old loud block. Holding only
                // audible rows would conceal a real simultaneous A+B dropout.
                latest[row.sink] = row
            }
            val concurrent = latest.values.filter { endMs - it.wallMs <= 150L }
            if (concurrent.isEmpty()) continue
            merged[bucket] = doubleArrayOf(concurrent.sumOf { power(it.lowDb) },
                concurrent.sumOf { power(it.midDb) }, concurrent.sumOf { power(it.highDb) })
        }
        return merged
    }

    private fun power(db: Float): Double = 10.0.pow(db / 10.0)
    private fun dbOf(power: Double): Double = if (power <= 1e-12) -120.0 else 10.0 * kotlin.math.log10(power)

    /** `output_meter.csv`: every retained 50 ms block of both sinks, oldest first. */
    fun meterCsv(rows: List<OutputMeter.Row>): String = buildString {
        appendLine("sink,wall_ms,pos_ms,media_id,audible,low_dbfs,mid_dbfs,high_dbfs")
        for (r in rows) {
            append(r.sink).append(',').append(r.wallMs).append(',').append(r.posMs).append(',')
            append(csv(r.mediaId)).append(',').append(if (r.audible) 1 else 0).append(',')
            append("%.1f,%.1f,%.1f".format(Locale.US, r.lowDb, r.midDb, r.highDb)).append('\n')
        }
    }

    private fun csv(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\n' }) "\"" + value.replace("\"", "\"\"") + "\"" else value

    private fun fmt(value: Double?, decimals: Int): String = if (value == null || !value.isFinite()) "-" else "%.${decimals}f".format(Locale.US, value)

    private fun utc(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

}
