package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Envelope-domain bass continuity for one placement: predicted audible sub (bassAt, fader,
 * deck-B trim, filter thinning) under an ownership exchange. Used to (a) choose a feasible
 * exchange centre and (b) gate the LR4 skirt per deck, from one shared model. The predicted
 * span below is a measurement surface for verification only; it is deliberately not a
 * ranking term, so cue selection and technique order are unchanged. Planner inputs only;
 * no PCM, no track identities.
 */
internal object BassContinuity {
    const val AUDIBLE_FLOOR_DB = -55.0
    const val OWNER_GAP_DB = 12.0
    const val EXCHANGE_WIDTH_BEATS = 0.5

    /** Max predicted regression vs the strike baseline anywhere in the full [centre, strike] window. */
    const val FULL_WINDOW_MAX_REGRESSION_DB = 3.0

    /** Min predicted lift of the worst in-window deficit for an earlier centre to fire. */
    const val FULL_WINDOW_MIN_LIFT_DB = 0.5

    /**
     * Hard cap on every geometry-driven sampling loop, independent of a plan's authored
     * overlap: a corrupted/huge overlap widens the step instead of hanging or OOMing.
     */
    const val MAX_SAMPLES = 4096

    /** Shapes whose authored low lane hands bass over at one centre and may carry a skirt stamp. */
    private val SKIRT_SCOPED_TECHNIQUES = setOf(DjTechnique.LR4_BASS_SWAP, DjTechnique.SPLIT_MID_SWEEP)

    private fun dbOfGain(gain: Double): Double = 20 * log10(max(gain, 1e-4))

    private fun powerDb(db: Double) = 10.0.pow(db / 10)
    private fun dbOfPower(p: Double) = 10 * log10(max(p, 1e-12))

    private fun audible(track: TrackAnalysisV3, sourceMs: Long, gain: Double, trimDb: Double, attenDb: Double): Double? =
        track.bassAt(sourceMs)?.let { it + dbOfGain(gain) + trimDb + attenDb }

    /**
     * The one predicted-audible definition shared by centre, skirt and span measurement:
     * source sub, fader, trim and filter thinning always; raw LR4 low-lane gain only when
     * [includeLowLane] (the rendered-span model, where the authored exchange has already
     * been applied). The thinning term covers HPF lanes and, for OUT SPLIT_MID_SWEEP, the
     * native sweep reconstruction, so no caller can double-count or omit a thinning stage.
     */
    private fun laneAudible(
        request: PlannerRequest, plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, deck: DeckTarget, tSec: Double,
        includeLowLane: Boolean, includeFilterThinning: Boolean = true,
    ): Double? {
        val tMs = tSec * 1000
        val track = if (deck == DeckTarget.OUT) request.outTrack else request.inTrack
        val dryGain = if (deck == DeckTarget.OUT) lanes.outDryGain(tSec) else lanes.inDryGain(tSec)
        val lowGain = if (!includeLowLane) 1.0 else lanes.lowGain(deck, tSec)
        val trim = if (deck == DeckTarget.OUT) 0.0
            else (plan.choreography?.deckBAutoTrimDb ?: 0f).toDouble()
        // Rendered source positions: under an outgoing loop-carry the render wraps the
        // loop, so the unwrapped position would read bars that never play.
        val sourceMs = if (deck == DeckTarget.OUT) plan.outgoingRhythmAt(tMs) else plan.incomingAt(tMs)
        return audible(track, sourceMs, dryGain * lowGain, trim,
            if (includeFilterThinning) filterAttenDb(plan, curves, lanes, deck, tSec) else 0.0)
    }

    /** Pre-LR4 audible sub of one deck at mix [tSec]: source sub, fader, trim, filter thinning. */
    private fun preLaneAudible(
        request: PlannerRequest, plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, deck: DeckTarget, tSec: Double,
        includeFilterThinning: Boolean = true,
    ): Double? = laneAudible(request, plan, curves, lanes, deck, tSec,
        includeLowLane = false, includeFilterThinning = includeFilterThinning)

    /** Sub attenuation from the deck's thinning filter lane (HPF, or the native SPLIT_MID sweep). */
    private fun filterAttenDb(
        plan: TransitionPlanV1, curves: ClubEngineCurves, lanes: ClubEngineCurves.CompiledLanes,
        deck: DeckTarget, tSec: Double,
    ): Double {
        if (deck == DeckTarget.OUT && plan.choreography?.technique == DjTechnique.SPLIT_MID_SWEEP) {
            val start = plan.approachMs / 1000.0
            val end = plan.overlapDurationMs / 1000.0
            val u = if (end > start) ((tSec - start) / (end - start)).coerceIn(0.0, 1.0) else 0.0
            val hz = 420.0 + (curves.tensionHz.toDouble() - 420.0) * u
            return dbOfGain(ClubEngineCurves.CompiledLanes.hpfSubAtten(hz))
        }
        val lane = if (deck == DeckTarget.OUT) lanes.outFilter else lanes.inFilter
        if (lane?.kind != EnvelopeKind.HIGH_PASS_HZ) return 0.0
        val hz = ChoreoGuard.evaluateLaneAt(lane, tSec).toDouble()
        return dbOfGain(ClubEngineCurves.CompiledLanes.hpfSubAtten(hz))
    }

    private fun meanDb(values: List<Double>): Double? =
        values.takeIf { it.isNotEmpty() }?.let { dbOfPower(it.sumOf(::powerDb) / it.size) }

    /**
     * Sample times in [fromSec, toSec] at about [stepSec], never more than [MAX_SAMPLES]:
     * a zero/non-finite step or reversed window yields none, and an oversized window widens
     * the step so the whole span is still covered.
     */
    private fun boundedTimes(fromSec: Double, toSec: Double, stepSec: Double): List<Double> {
        if (!fromSec.isFinite() || !toSec.isFinite() || !stepSec.isFinite() || stepSec <= 0.0 || toSec < fromSec) {
            return emptyList()
        }
        val span = toSec - fromSec
        if (span <= 0.0) return listOf(fromSec)
        val intervals = minOf(MAX_SAMPLES.toDouble(), span / stepSec).toInt().coerceAtLeast(1)
        val step = span / intervals
        return (0..intervals).map { index -> if (index == intervals) toSec else fromSec + index * step }
    }

    private fun samples(
        request: PlannerRequest, plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, deck: DeckTarget, fromSec: Double, toSec: Double, stepSec: Double,
    ): List<Double> = boundedTimes(fromSec, toSec, stepSec)
        .mapNotNull { t -> preLaneAudible(request, plan, curves, lanes, deck, t) }

    /** Equal-power ownership blend over [centre-w/2, centre+w/2]; power after the switch is IN's. */
    private fun totalSubDb(outDb: Double?, inDb: Double?, tSec: Double, centreSec: Double, widthSec: Double): Double? {
        if (outDb == null && inDb == null) return null
        val phase = ((tSec - (centreSec - widthSec / 2)) / max(widthSec, 1e-9)).coerceIn(0.0, 1.0)
        val eased = phase * phase * (3 - 2 * phase)
        val angle = eased * PI / 2
        val gOut = cos(angle)
        val gIn = sin(angle)
        val p = (outDb?.let { powerDb(it) * gOut * gOut } ?: 0.0) + (inDb?.let { powerDb(it) * gIn * gIn } ?: 0.0)
        return dbOfPower(p)
    }

    private fun ownershipSeries(
        request: PlannerRequest, plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, centreSec: Double, widthSec: Double, stepSec: Double,
    ): List<Pair<Double, Double>> {
        val release = plan.overlapDurationMs / 1000.0
        return boundedTimes(0.0, release, stepSec).mapNotNull { t ->
            totalSubDb(
                preLaneAudible(request, plan, curves, lanes, DeckTarget.OUT, t),
                preLaneAudible(request, plan, curves, lanes, DeckTarget.IN, t),
                t, centreSec, widthSec)?.let { t to it }
        }
    }

    /**
     * Latest strike-anchored beat centre at/before the first sustained (>= 1 beat, > 12 dB below
     * the series median) predicted ownership deficit whose incoming deck is sustained-material:
     * every sample for two beats after the centre audible and within 12 dB of the outgoing mean
     * before it, and the full [centre, strike] window lifts the worst in-window deficit without
     * regressing anywhere below the strike baseline ([fullWindowCompliant]). Null keeps the
     * strike: no deficit, or no feasible earlier centre.
     */
    fun chooseExchangeCentreSec(
        request: PlannerRequest, plan: TransitionPlanV1, strikeSec: Double,
    ): Double? {
        if (!strikeSec.isFinite()) return null
        val move = plan.choreography ?: return null
        if (move.nativeDrop || move.soleBassOwner != null || move.sparseBridgeDeck == DeckTarget.IN) return null
        val curves = ClubEngineCurves(plan, move, hasFullGrooveStems(request, plan))
        val lanes = curves.compiledLanes()
        val beatSec = (plan.barDurationMs / 4000.0).coerceAtLeast(.05)
        val widthSec = EXCHANGE_WIDTH_BEATS * beatSec
        val stepSec = beatSec / 2
        val holdSec = plan.recipeParams["incomingHoldSec"] ?: curves.hold
        val earliest = max(holdSec, plan.approachMs / 1000.0) + widthSec / 2
        val releaseSec = plan.overlapDurationMs / 1000.0
        if (!releaseSec.isFinite() || releaseSec <= 0.0) return null
        val series = ownershipSeries(request, plan, curves, lanes, strikeSec, widthSec, stepSec)
        if (series.size < 4) return null
        val sorted = series.map { it.second }.sorted()
        val median = sorted[sorted.size / 2]
        var onset: Double? = null
        var runStart: Double? = null
        var prevT = Double.NaN
        for ((t, db) in series) {
            if (db < median - OWNER_GAP_DB) {
                // A gap in known samples breaks the sustain: the run restarts at this sample.
                if (runStart == null || !prevT.isFinite() || t - prevT > stepSec * 1.5) runStart = t
                if (t - runStart >= beatSec) { onset = runStart; break }
            } else runStart = null
            prevT = t
        }
        val onsetSec = onset?.takeIf { it + widthSec / 2 < strikeSec } ?: return null
        var k = 0
        while (k <= 512) {
            val centre = strikeSec - k * beatSec
            if (centre > onsetSec) { k++; continue }
            if (centre < earliest - 1e-9) return null
            if (material(request, plan, curves, lanes, centre, beatSec) &&
                fullWindowCompliant(request, plan, curves, lanes, centre, strikeSec, widthSec, stepSec)) return centre
            k++
        }
        return null
    }

    private fun material(
        request: PlannerRequest, plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, centreSec: Double, beatSec: Double,
    ): Boolean {
        val step = beatSec / 2
        val post = samples(request, plan, curves, lanes, DeckTarget.IN, centreSec, centreSec + 2 * beatSec, step)
        if (post.size < 3 || post.any { it <= AUDIBLE_FLOOR_DB }) return false
        val pre = samples(request, plan, curves, lanes, DeckTarget.OUT, centreSec - 2 * beatSec, centreSec, step)
        val preMean = meanDb(pre) ?: return true
        if (preMean <= AUDIBLE_FLOOR_DB) return true
        return post.all { it >= preMean - OWNER_GAP_DB }
    }

    /**
     * Full-window [centre, strike] acceptance check: the candidate exchange is compared
     * against the strike baseline at every sampled time in the window, modeling both
     * decks' fader, trim, filter thinning and source sub (the same predicted-audible
     * model as [ownershipSeries]). Accepted only when (1) the candidate lifts the worst
     * predicted deficit inside the window by at least [FULL_WINDOW_MIN_LIFT_DB] and
     * (2) it never falls more than [FULL_WINDOW_MAX_REGRESSION_DB] below the strike
     * envelope anywhere in the window — so OUT low is never retired into an IN pocket
     * beyond the 2-beat materiality horizon. Samples with no sub evidence on either
     * deck are skipped (as in [ownershipSeries]); NaN evidence fails closed.
     *
     * Under an outgoing loop-carry the rendered deck takes the legacy bridge path,
     * which stamps no high-pass envelope for the carry deck, so the modelled deck-HPF
     * thinning is not applied to the looped sub in the render. Thinning credit is
     * therefore not certifiable there: the candidate must additionally hold the whole
     * window with zero thinning applied, at the same regression bound.
     */
    private fun fullWindowCompliant(
        request: PlannerRequest, plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, centreSec: Double, strikeSec: Double,
        widthSec: Double, stepSec: Double,
    ): Boolean {
        if (centreSec >= strikeSec || !centreSec.isFinite() || !strikeSec.isFinite()) return false
        val releaseSec = plan.overlapDurationMs / 1000.0
        if (centreSec < 0.0 || strikeSec > releaseSec) return false
        val loopCarried = plan.choreography?.let { move ->
            val start = move.outgoingLoopStartSec
            val end = move.outgoingLoopEndSec
            start != null && end != null && end > start
        } ?: false
        var windowMinCandidate = Double.POSITIVE_INFINITY
        var windowMinStrike = Double.POSITIVE_INFINITY
        var compared = 0
        for (t in boundedTimes(0.0, releaseSec, stepSec)) {
            if (t < centreSec || t > strikeSec) continue
            val outDb = preLaneAudible(request, plan, curves, lanes, DeckTarget.OUT, t)
            val inDb = preLaneAudible(request, plan, curves, lanes, DeckTarget.IN, t)
            val candidate = totalSubDb(outDb, inDb, t, centreSec, widthSec) ?: continue
            val baseline = totalSubDb(outDb, inDb, t, strikeSec, widthSec) ?: continue
            if (candidate.isNaN() || baseline.isNaN()) return false
            compared++
            if (loopCarried) {
                val rawOut = preLaneAudible(request, plan, curves, lanes, DeckTarget.OUT, t,
                    includeFilterThinning = false)
                val rawIn = preLaneAudible(request, plan, curves, lanes, DeckTarget.IN, t,
                    includeFilterThinning = false)
                val rawCandidate = totalSubDb(rawOut, rawIn, t, centreSec, widthSec)
                val rawBaseline = totalSubDb(rawOut, rawIn, t, strikeSec, widthSec)
                if (rawCandidate != null && rawBaseline != null &&
                    (rawCandidate.isNaN() || rawBaseline.isNaN() ||
                        rawCandidate < rawBaseline - FULL_WINDOW_MAX_REGRESSION_DB)) return false
            }
            if (candidate < baseline - FULL_WINDOW_MAX_REGRESSION_DB) return false
            windowMinCandidate = minOf(windowMinCandidate, candidate)
            windowMinStrike = minOf(windowMinStrike, baseline)
        }
        if (compared == 0) return false
        return windowMinCandidate >= windowMinStrike + FULL_WINDOW_MIN_LIFT_DB
    }

    /**
     * True when [deck]'s raw LR4 low lane actually hands over at [centreSec]: within one beat
     * on its non-owner side the lane reaches near-zero, and within one beat on its owner side
     * it reaches ownership. A lane that never zeroes (or never owns) is not a handoff lane, so
     * its skirt is left exactly as authored. Evaluated on the plan whose lanes will render
     * (the stamped candidate), never on the pre-stamp plan.
     */
    private fun lowLaneHandoff(
        lanes: ClubEngineCurves.CompiledLanes, deck: DeckTarget,
        centreSec: Double, beatSec: Double, releaseSec: Double,
    ): Boolean {
        val (farFrom, farTo, nearFrom, nearTo) = if (deck == DeckTarget.OUT) {
            arrayOf(centreSec, minOf(centreSec + beatSec, releaseSec), maxOf(centreSec - beatSec, 0.0), centreSec)
        } else {
            arrayOf(maxOf(centreSec - beatSec, 0.0), centreSec, centreSec, minOf(centreSec + beatSec, releaseSec))
        }
        fun laneMin(from: Double, to: Double): Double =
            boundedTimes(from, to, beatSec / 4).minOfOrNull { lanes.lowGain(deck, it) } ?: 1.0
        fun laneMax(from: Double, to: Double): Double =
            boundedTimes(from, to, beatSec / 4).maxOfOrNull { lanes.lowGain(deck, it) } ?: 0.0
        return laneMin(farFrom, farTo) <= .25 && laneMax(nearFrom, nearTo) >= .5
    }

    /**
     * Per-deck skirt stamps: clean a zeroed lane only while the other deck audibly carries sub.
     * Scoped to the shapes that author a single-centre low handoff (craft blends, LR4_BASS_SWAP,
     * SPLIT_MID_SWEEP) and gated on that deck's lane really handing over at the centre, so
     * non-craft plans without a zeroed low lane (phrase blends, beds, controls) are never
     * altered. [plan] must be the stamped candidate whose lanes will render.
     */
    fun skirtStamps(
        request: PlannerRequest, plan: TransitionPlanV1, centreSec: Double,
    ): Pair<Boolean, Boolean> {
        val move = plan.choreography ?: return false to false
        if (move.nativeDrop || move.soleBassOwner != null || move.sparseBridgeDeck == DeckTarget.IN) {
            return false to false
        }
        val scoped = move.craft != null || move.technique.signatureMove in SKIRT_SCOPED_TECHNIQUES
        if (!scoped || !centreSec.isFinite()) return false to false
        val curves = ClubEngineCurves(plan, move, hasFullGrooveStems(request, plan))
        val lanes = curves.compiledLanes()
        val beatSec = (plan.barDurationMs / 4000.0).coerceAtLeast(.05)
        val step = beatSec / 2
        val holdSec = plan.recipeParams["incomingHoldSec"] ?: curves.hold
        val releaseSec = plan.overlapDurationMs / 1000.0
        if (!releaseSec.isFinite() || releaseSec <= 0.0 || centreSec <= holdSec || centreSec >= releaseSec) {
            return false to false
        }
        val outTease = samples(request, plan, curves, lanes, DeckTarget.OUT, holdSec, centreSec, step)
        val inAfter = samples(request, plan, curves, lanes, DeckTarget.IN, centreSec, releaseSec, step)
        val outMean = meanDb(outTease)
        val inMean = meanDb(inAfter)
        val outThinned = (meanAttenDb(plan, curves, lanes, holdSec, centreSec) ?: 0.0) < -6.0
        val outHandoff = lowLaneHandoff(lanes, DeckTarget.OUT, centreSec, beatSec, releaseSec)
        val inHandoff = lowLaneHandoff(lanes, DeckTarget.IN, centreSec, beatSec, releaseSec)
        val inSkirt = inHandoff && outMean != null && outMean > AUDIBLE_FLOOR_DB && !outThinned
        val outSkirt = outHandoff && inMean != null && inMean > AUDIBLE_FLOOR_DB
        return outSkirt to inSkirt
    }

    private fun meanAttenDb(
        plan: TransitionPlanV1, curves: ClubEngineCurves,
        lanes: ClubEngineCurves.CompiledLanes, fromSec: Double, toSec: Double,
    ): Double? {
        val beatSec = (plan.barDurationMs / 4000.0).coerceAtLeast(.05)
        val values = boundedTimes(fromSec, toSec, beatSec / 2)
            .map { t -> filterAttenDb(plan, curves, lanes, DeckTarget.OUT, t) }
        return meanDb(values)
    }

    /**
     * Predicted audible-sub span (400 ms trailing energy mean, 100 ms step) under the plan's
     * authored lanes. Measurement only (verification and tests); not wired into ranking.
     * Null when most samples lack sub evidence.
     */
    fun predictedSubSpanDb(request: PlannerRequest, plan: TransitionPlanV1): Double? {
        val move = plan.choreography ?: return null
        if (plan.recipeParams["clubEngine"] != 1.0) return null
        val curves = ClubEngineCurves(plan, move, hasFullGrooveStems(request, plan))
        val lanes = curves.compiledLanes()
        val releaseSec = plan.overlapDurationMs / 1000.0
        if (!releaseSec.isFinite() || releaseSec <= 0.0) return null
        // 100 ms steps, widened if needed so the loop stays under MAX_SAMPLES on any geometry.
        val stepSec = maxOf(0.1, releaseSec / MAX_SAMPLES)
        val times = boundedTimes(0.0, releaseSec, stepSec)
        val totals = ArrayList<Double>()
        var known = 0
        for (t in times) {
            // Same predicted-audible model as centre/skirt, with the authored low lane applied:
            // filter thinning (HPF lanes and the OUT SPLIT_MID sweep alike) is included once.
            val a = laneAudible(request, plan, curves, lanes, DeckTarget.OUT, t, includeLowLane = true)
            val b = laneAudible(request, plan, curves, lanes, DeckTarget.IN, t, includeLowLane = true)
            if (a != null || b != null) {
                known++
                val p = (a?.let(::powerDb) ?: 0.0) + (b?.let(::powerDb) ?: 0.0)
                totals += dbOfPower(p)
            }
        }
        val sampled = times.size
        // Null when over half the samples lack sub evidence (known*2 < sampled, odd-safe).
        if (sampled == 0 || known * 2 < sampled || totals.isEmpty()) return null
        val window = max(1, (0.4 / stepSec).roundToLong().toInt())
        var min = Double.POSITIVE_INFINITY
        var maxDb = Double.NEGATIVE_INFINITY
        for (i in totals.indices) {
            val from = max(0, i - window + 1)
            val mean = dbOfPower(totals.subList(from, i + 1).sumOf(::powerDb) / (i + 1 - from))
            min = minOf(min, mean)
            maxDb = max(maxDb, mean)
        }
        return if (min.isFinite() && maxDb.isFinite()) maxDb - min else null
    }
}
