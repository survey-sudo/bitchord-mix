package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.VocalForegroundSpan
import kotlin.math.abs
import kotlin.math.roundToInt

/** Source identity of the audible swap, independent of the outgoing wall-clock origin. */
object MusicalEventAlignment {
    internal const val VOCAL_SINGING = .50f
    const val OUT_SOURCE_MS = "strikeOutSourceMs"
    const val IN_SOURCE_MS = "strikeInSourceMs"
    /**
     * Short-term loudness B's landing adds over A's last bar before it, dB, with B's
     * auto-trim applied. Positive when a mellow A meets a loud B arrival.
     */
    const val ARRIVAL_LIFT_DB = "arrivalLiftDb"
    private const val VOCAL_STEP_MS = 250L
    private const val VOCAL_WINDOW_MS = 1_000L
    private const val MIN_FOREGROUND_MS = 1_000L
    private const val UNSUNG = .25f
    private const val MAX_EVENT_ERROR_MS = 15.0
    private const val EVENT_SNAP_MS = 40.0
    /** A beat further than this from the line through its neighbours is a detector slip, not a kick on the grid. */
    private const val LOCAL_LINE_TOLERANCE_MS = 20.0
    /** Neighbours agreeing with a candidate line this closely define it; a stray half-beat does not. */
    private const val LOCAL_LINE_INLIER_MS = 15.0
    private const val LOCAL_LINE_BEATS = 4
    /** Below [MAX_EVENT_ERROR_MS] so frame rounding in the built geometry cannot cross it. */
    private const val LOOPED_EVENT_SNAP_MS = 12.0

    /** The loudness step a listener hears at the strike, or null without loudness curves. */
    internal fun arrivalLiftDb(plan: TransitionPlanV1, out: TrackAnalysisV3, incoming: TrackAnalysisV3,
        outStrikeMs: Double, inStrikeMs: Double): Double? {
        // Short-term LUFS windows are 3 s wide; centre them clear of the strike itself.
        val before = out.shortTermLufsAt((outStrikeMs - 2_000).toLong()) ?: return null
        val after = incoming.shortTermLufsAt((inStrikeMs + 2_000).toLong()) ?: return null
        val trim = plan.choreography?.deckBAutoTrimDb?.toDouble() ?: 0.0
        return (after + trim - before).takeIf { it.isFinite() }
    }

    /** Plan with analyzed events; require the PCM attacks only at renderer admission. */
    fun nonGlideDoubleDropRefusal(request: PlannerRequest, plan: TransitionPlanV1, requireTransient: Boolean): String? {
        val move = plan.choreography ?: return null
        if (move.technique != DjTechnique.DOUBLE_DROP || move.tempoGlide != null) return null
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        val out = request.outTrack
        val incoming = request.inTrack
        val outStrike = plan.recipeParams[OUT_SOURCE_MS] ?: plan.outgoingRhythmAt(strike).toDouble()
        val inStrike = plan.recipeParams[IN_SOURCE_MS] ?: plan.incomingAt(strike).toDouble()
        if (!(minOf(out.gridConfidence, incoming.gridConfidence) >= TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE) ||
            !outStrike.isFinite() || !inStrike.isFinite() ||
            out.downbeatsMs.none { abs(it - outStrike) <= 15 } || incoming.downbeatsMs.none { abs(it - inStrike) <= 15 }) {
            return "double-drop-downbeat-landing"
        }
        val outPhrase = out.structure.phrases.any { it.confidence >= .65f && abs(it.timeMs - outStrike) <= 40 } ||
            TrackSignalOps.musicalArrivals(out).any { abs(it - outStrike) <= 40 }
        if (!outPhrase || TrackSignalOps.musicalArrivals(incoming).none { abs(it - inStrike) <= 40 }) {
            return "double-drop-phrase-landing"
        }
        val report = plan.acousticVerification
        if (!requireTransient && report?.source != AcousticProbeSource.NATIVE_PCM) return null
        val lag = report?.metrics?.get("doubleDropStrikeTransientLagMs")
        val observations = report?.metrics?.get("doubleDropStrikeTransientObservations") ?: 0.0
        if (report?.source != AcousticProbeSource.NATIVE_PCM ||
            !observations.isFinite() || observations < 1 || lag == null || !lag.isFinite()) {
            return "double-drop-transient-evidence-unavailable"
        }
        return if (abs(lag) > 15) "double-drop-transient-misalignment" else null
    }

    /**
     * Keep a nearby analyzed beat exact; a genuine off-grid pickup remains explicit. The build bends a straight
     * deck onto that beat, but a looping deck keeps its cycle and is only checked. Naming a beat a looping deck
     * cannot reach made the build refuse the plan and play the floor, so there the event is where the plan lands.
     */
    internal fun freeze(plan: TransitionPlanV1, out: TrackAnalysisV3, incoming: TrackAnalysisV3): TransitionPlanV1 {
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        fun event(track: TrackAnalysisV3, source: Long, looped: Boolean): Double {
            val reach = if (looped) LOOPED_EVENT_SNAP_MS else EVENT_SNAP_MS
            val beat = track.beatsMs.minByOrNull { abs(it - source) }
            return (beat?.takeIf { track.gridConfidence >= .45f && abs(it - source) <= reach } ?: source).toDouble()
        }
        val outEvent = event(out, plan.outgoingRhythmAt(strike), plan.choreography?.outgoingLoopStartSec != null)
        val inEvent = event(incoming, plan.incomingAt(strike), plan.choreography?.incomingLoopStartSec != null)
        return plan.copy(choreography = plan.choreography?.copy(vocalForeground = vocalForeground(plan, out, incoming)),
            recipeParams = plan.recipeParams + listOfNotNull(
            OUT_SOURCE_MS to outEvent,
            IN_SOURCE_MS to inEvent,
            arrivalLiftDb(plan, out, incoming, outEvent, inEvent)?.let { ARRIVAL_LIFT_DB to it },
        ))
    }

    /** Stretches of the overlap where only one of the songs is singing, from the measured vocal curves. */
    internal fun vocalForeground(plan: TransitionPlanV1, out: TrackAnalysisV3, incoming: TrackAnalysisV3): List<VocalForegroundSpan> {
        val move = plan.choreography ?: return emptyList()
        // A looped or muted voice is not where the straight source clock says it is.
        val outUntil = listOfNotNull(move.outgoingLoopStartMixSec?.times(1000)?.toLong(), move.outgoingVocalMuteMs,
            move.vocalFinishOffsetMs, plan.overlapDurationMs).min()
        val inFrom = maxOf(move.incomingVocalDelayMs, move.incomingLoopReleaseMixSec?.times(1000)?.toLong() ?: 0L)
        // A looped outgoing voice repeats inside [loopStart, loopEnd): sample it with the
        // loop-aware rhythm clock instead of treating it as silent after the loop starts.
        // Zeroing it made every looping plan look single-singer during the carry, so the
        // Tier-2 band dip (CraftCurves, keyed on both-singing spans) never engaged and the
        // scorer charged the full un-dipped dual-vocal clash against looping moves.
        val loopedOut = move.outgoingLoopStartSec != null && move.outgoingLoopStartMixSec != null
        val muteAt = listOfNotNull(move.outgoingVocalMuteMs, move.vocalFinishOffsetMs).minOrNull()
        fun owner(ms: Long): DeckTarget? {
            fun presence(track: TrackAnalysisV3, at: Long) =
                TrackSignalOps.meanVocalInWindow(track, at - VOCAL_WINDOW_MS / 2, at + VOCAL_WINDOW_MS / 2)
            val a = when {
                muteAt != null && ms >= muteAt -> 0f
                loopedOut -> presence(out, plan.outgoingRhythmAt(ms.toDouble())) ?: return null
                ms < outUntil -> presence(out, plan.outgoingAt(ms.toDouble())) ?: return null
                else -> 0f
            }
            val b = if (ms >= inFrom) presence(incoming, plan.incomingAt(ms.toDouble())) ?: return null else 0f
            return when {
                a >= VOCAL_SINGING && b < UNSUNG -> DeckTarget.OUT
                b >= VOCAL_SINGING && a < UNSUNG -> DeckTarget.IN
                else -> null
            }
        }
        return buildList {
            var deck: DeckTarget? = null
            var start = 0L
            for (ms in 0L..plan.overlapDurationMs step VOCAL_STEP_MS) {
                val now = if (ms + VOCAL_STEP_MS > plan.overlapDurationMs) null else owner(ms)
                if (now == deck) continue
                deck?.let { if (ms - start >= MIN_FOREGROUND_MS) add(VocalForegroundSpan(it, start, ms)) }
                deck = now
                start = ms
            }
        }
    }

    data class Report(
        val declared: Boolean,
        val outgoingErrorMs: Double?,
        val incomingErrorMs: Double?,
    ) {
        /** Event identity also applies to native drops; continuous kick-lock need not. */
        val aligned: Boolean get() = !declared || outgoingErrorMs != null && incomingErrorMs != null &&
            abs(outgoingErrorMs) <= MAX_EVENT_ERROR_MS && abs(incomingErrorMs) <= MAX_EVENT_ERROR_MS
    }

    /** Call on the FINAL frozen geometry, after deck-rate/loop/nudge transforms. */
    fun evaluate(plan: TransitionPlanV1, geometry: RenderGeometryV1, sampleRate: Int): Report {
        val out = plan.recipeParams[OUT_SOURCE_MS]
        val incoming = plan.recipeParams[IN_SOURCE_MS]
        if (out == null && incoming == null) return Report(false, null, null)
        val strikeMs = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        return Report(true,
            sourceAt(geometry.out, strikeMs, sampleRate, plan.choreography?.loopRepeatLensSec)
                ?.let { source -> out?.let { target ->
                    if (!plan.choreography?.loopRepeatLensSec.isNullOrEmpty()) source - target
                    else withinLoop(plan, source - target)
                } },
            sourceAt(geometry.inbound, strikeMs, sampleRate)?.let { source -> incoming?.let { source - it } })
    }

    /** A looping A wraps from its loop end to its loop start on one beat, so both ends are the same event. */
    private fun withinLoop(plan: TransitionPlanV1, errorMs: Double): Double {
        val move = plan.choreography ?: return errorMs
        val length = ((move.outgoingLoopEndSec ?: return errorMs) - (move.outgoingLoopStartSec ?: return errorMs)) * 1000
        return listOf(errorMs, errorMs - length, errorMs + length).minBy { abs(it) }
    }

    /**
     * The detected beat that belongs to [sourceMs], or null when none does. A beat more than half a beat away is a
     * neighbour of one the detector missed, or the last one before the drums stop: it says nothing about this moment.
     * A beat that is itself a stray off the line through its neighbours is a detector slip, not a kick on the grid.
     */
    fun detectedBeatAt(beats: List<Long>, sourceMs: Double, bpm: Double): Long? {
        if (!sourceMs.isFinite() || bpm <= 0.0) return null
        val index = beats.binarySearch(sourceMs.toLong())
        val next = if (index >= 0) index else -index - 1
        val candidates = listOfNotNull(
            beats.getOrNull(next - 1)?.let { next - 1 to it },
            beats.getOrNull(next)?.let { next to it },
        )
        val picked = candidates.minByOrNull { abs(it.second - sourceMs) } ?: return null
        if (abs(picked.second - sourceMs) > 30_000.0 / bpm) return null
        val stray = localBeatLineStrayMs(beats, picked.first, bpm)
        if (stray != null && abs(stray) > LOCAL_LINE_TOLERANCE_MS) return null
        return picked.second
    }

    /**
     * How far the beat at [index] lies from the straight line through its nearest neighbours, or null when the
     * neighbours do not establish one. Neighbours are numbered by the nominal beat so missed beats keep their place;
     * the line is chosen from the pair of neighbours that holds the most other neighbours within
     * [LOCAL_LINE_INLIER_MS], which keeps a stray half-beat or a single slipped detection from defining it.
     */
    private fun localBeatLineStrayMs(beats: List<Long>, index: Int, bpm: Double): Double? {
        val period = 60_000.0 / bpm
        if (!period.isFinite() || period <= 0.0) return null
        val centre = beats[index]
        val neighbours = ArrayList<Pair<Int, Long>>(2 * LOCAL_LINE_BEATS)
        for (j in maxOf(0, index - LOCAL_LINE_BEATS)..minOf(beats.lastIndex, index + LOCAL_LINE_BEATS)) {
            if (j == index) continue
            val n = ((beats[j] - centre) / period).roundToInt()
            if (n == 0 || abs(n) > LOCAL_LINE_BEATS) continue
            neighbours += n to beats[j]
        }
        if (neighbours.size < 2) return null
        var inliers: List<Pair<Int, Long>> = emptyList()
        var error = Double.MAX_VALUE
        for (a in neighbours.indices) for (b in a + 1 until neighbours.size) {
            val (n1, t1) = neighbours[a]
            val (n2, t2) = neighbours[b]
            if (n1 == n2) continue
            val slope = (t2 - t1).toDouble() / (n2 - n1)
            if (!slope.isFinite() || slope !in .85 * period..1.15 * period) continue
            val origin = t1 - slope * n1
            val fit = neighbours.filter { abs(it.second - (origin + slope * it.first)) <= LOCAL_LINE_INLIER_MS }
            val total = fit.sumOf { abs(it.second - (origin + slope * it.first)) }
            if (fit.size > inliers.size || fit.size == inliers.size && total < error) {
                inliers = fit
                error = total
            }
        }
        if (inliers.size < 2 || inliers.map { it.first }.distinct().size < 2) return null
        val meanN = inliers.sumOf { it.first } / inliers.size.toDouble()
        val meanT = inliers.sumOf { it.second } / inliers.size.toDouble()
        val spread = inliers.sumOf { (it.first - meanN) * (it.first - meanN) }
        if (spread <= 0.0) return null
        val slope = inliers.sumOf { (it.first - meanN) * (it.second - meanT) } / spread
        if (!slope.isFinite() || slope <= 0.0) return null
        val origin = meanT - meanN * slope
        return centre - origin
    }

    /** Beat-lock observations from installed source maps, never the planner's average-BPM clock. */
    fun beatLagsMs(
        plan: TransitionPlanV1, geometry: RenderGeometryV1, out: TrackAnalysisV3, incoming: TrackAnalysisV3,
        sampleRate: Int,
    ): List<Double> {
        val move = plan.choreography ?: return emptyList()
        if (!move.beatMatched || out.beatsMs.isEmpty() || incoming.beatsMs.isEmpty()) return emptyList()
        val outBeat = 60_000.0 / (out.bpm * move.outgoingRate)
        val inBeat = 60_000.0 / (incoming.bpm * move.incomingRate)
        // Half/double-time beats coincide on the slower pulse, not every
        // subdivision of the faster deck. Other polyrhythms are intentional
        // non-beatmatched bridges and carry event identity instead.
        val step = maxOf(outBeat, inBeat)
        if (!step.isFinite() || step <= 0.0) return emptyList()
        val start = maxOf(plan.approachMs,
            (move.incomingLoopReleaseMixSec ?: plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000)
        fun error(deck: DeckRenderSetupV1, track: TrackAnalysisV3, at: Double): Double? {
            val source = sourceAt(deck, at, sampleRate) ?: return null
            val before = sourceAt(deck, at - 1.0, sampleRate) ?: return null
            val after = sourceAt(deck, at + 1.0, sampleRate) ?: return null
            val rate = (after - before) / 2
            // A physical loop wrap is not a negative playback rate.
            if (!rate.isFinite() || rate !in .5..2.0) return null
            return (detectedBeatAt(track.beatsMs, source, track.bpm) ?: return null).minus(source) / rate
        }
        val clock = BlendTempoClock.from(plan)
        val observations = clock?.let { shared ->
            val (outBeatSec, inBeatSec) = coincidenceBeatSeconds(plan, out, incoming, shared)
            shared.coincidenceTimes(outBeatSec, inBeatSec, start / 1000)
        }?.map { it * 1000 } ?: generateSequence(start) { it + step }
        return observations.takeWhile { it <= plan.overlapDurationMs }
            .mapNotNull { at ->
                val a = error(geometry.out, out, at)
                val b = error(geometry.inbound, incoming, at)
                if (a != null && b != null) b - a else null
            }.toList()
    }

    /**
     * The beat periods the shared clock was fitted on: the outgoing pulse recorded on the plan's first tempo knot
     * (local to the landing when the planner fitted one, otherwise the track's average BPM), and the incoming pulse
     * that the clock's own ratio puts on the same basis. A half-time long sweep then samples its local grid instead
     * of drifting against global BPMs.
     */
    internal fun coincidenceBeatSeconds(
        plan: TransitionPlanV1, out: TrackAnalysisV3, incoming: TrackAnalysisV3, clock: BlendTempoClock,
    ): Pair<Double, Double> {
        val pulse = plan.tempoKnots.firstOrNull { it.mixTimeMs == 0L && it.bpm > 0.0 }?.bpm?.takeIf { it.isFinite() } ?: out.bpm
        val outgoing = 60.0 / pulse
        val fold = TempoBridgePlanner.octaveFold(out.bpm, incoming.bpm)
        val incomingBeat = if (outgoing.isFinite() && outgoing > 0.0 && clock.outgoingEndRate > 0.0)
            fold * outgoing / clock.outgoingEndRate else 60.0 / incoming.bpm
        return outgoing to incomingBeat
    }

    /** Physical source milliseconds, including captured loops and their END release. */
    fun sourceAt(deck: DeckRenderSetupV1, mixMs: Double, sampleRate: Int,
        scheduledLensSec: List<Double>? = null): Double? {
        if (sampleRate <= 0 || !mixMs.isFinite()) return null
        val frames = deck.knotFrames
        val positions = deck.knotPositions
        if (frames.size < 2 || frames.size != positions.size) return null
        val requested = mixMs * sampleRate / 1000.0
        // Seconds -> milliseconds -> frames can put an exact endpoint a few
        // floating-point bits outside its knot. This is far below one sample.
        if (requested < frames.first() - 1e-6 || requested > frames.last() + 1e-6) return null
        val at = requested.coerceIn(frames.first(), frames.last())
        val hi = frames.indexOfFirst { it >= at }.coerceAtLeast(1)
        val lo = hi - 1
        val span = frames[hi] - frames[lo]
        if (span <= 0.0) return null
        val unwrapped = positions[lo] + (positions[hi] - positions[lo]) * (at - frames[lo]) / span
        val length = deck.loopEndFrame - deck.loopStartFrame
        val release = deck.releaseAtFrame
        val physical = if (length <= 0 || unwrapped < deck.loopStartFrame) unwrapped else if (!scheduledLensSec.isNullOrEmpty() &&
            (release == null || unwrapped <= release + length)) {
            // Scheduled riser-chop repeats use the one shared mapping (native sampleAt
            // is the truth): segments restart at the loop attack, and past the last
            // segment the source continues from that segment's end through the open beat.
            val startMs = deck.regionStartSec * 1000.0 + deck.loopStartFrame * 1000.0 / sampleRate
            val sourceMs = deck.regionStartSec * 1000.0 + unwrapped * 1000.0 / sampleRate
            val physicalMs = scheduledSourcePosition(startMs, scheduledLensSec.map { it * 1000.0 }, sourceMs)
            deck.loopStartFrame + (physicalMs - startMs) * sampleRate / 1000.0
        } else when {
            release != null && unwrapped >= release -> deck.loopEndFrame + unwrapped - release
            else -> deck.loopStartFrame + (unwrapped - deck.loopStartFrame) % length
        }
        return (deck.regionStartSec * 1000.0 + physical * 1000.0 / sampleRate).takeIf { it.isFinite() }
    }
}
