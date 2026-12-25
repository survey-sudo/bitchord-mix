package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment

import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.AudioRegionRef
import com.music.bitchord.djmix.core.contracts.BrakeFxParams
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.CurveShapeV2
import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.energyFraction
import com.music.bitchord.djmix.core.contracts.EchoFxParams
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.EnergyGainPoint
import com.music.bitchord.djmix.core.contracts.FlangerFxParams
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.GateFxParams
import com.music.bitchord.djmix.core.contracts.ImpactFxParams
import com.music.bitchord.djmix.core.contracts.LoopBounds
import com.music.bitchord.djmix.core.contracts.LoopFxParams
import com.music.bitchord.djmix.core.contracts.LoudnessSettings
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhaserFxParams
import com.music.bitchord.djmix.core.contracts.PumpFxParams
import com.music.bitchord.djmix.core.contracts.RecipeAnchor
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.ReverbFxParams
import com.music.bitchord.djmix.core.contracts.RiserFxParams
import com.music.bitchord.djmix.core.contracts.RollFxParams
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.SpinbackFxParams
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TerminalHandoffState
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.StepTimeV2
import com.music.bitchord.djmix.core.contracts.SweepFxParams
import com.music.bitchord.djmix.core.contracts.TapeStopFxParams
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TempoGlideCurve
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc105GracefulReleaseConfig
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc108DeckConfig
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.Vc108RackConfig
import com.music.bitchord.djmix.core.contracts.Vc108TempoRamp
import com.music.bitchord.djmix.core.contracts.Vc105RackConfig
import com.music.bitchord.djmix.core.contracts.VocalForegroundSpan
import com.music.bitchord.djmix.core.contracts.WaypointV2
import com.music.bitchord.djmix.core.planner.CamelotKey
import com.music.bitchord.djmix.core.planner.CamelotMode
import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Pure-KMP interpreter converting a declarative [RecipeV2] and frozen [TransitionPlanV1]
 * into a [TransitionScriptV1]. Complete execution uses [compileFrozen]; [interpret] is the
 * compatibility/metadata/linter path and cannot execute until exact geometry is supplied.
 */
// Spread even multi-dB makeup over 120 ms at entry and 200 ms at exit.
private const val ENERGY_ATTACK_SEC = 0.120
private const val ENERGY_RELEASE_SEC = 0.200
private val CATALOG_DROP_IDS = setOf("C7", "C8", "F10", "F11")

// The unmasker cuts at most 6 dB in a band; .6 of that clears a voice without hollowing the other song out.
private const val VOCAL_FOREGROUND_AMOUNT = .6f
private const val VOCAL_FOREGROUND_RAMP_SEC = .300
/** Soft level for an incoming vocal stem under a vocal-clashing craft tease; opens to 1 by the strike. */
private const val CRAFT_VOCAL_DUCK_GAIN = .35f

/**
 * 8C contract constants mirroring `StemMath` in `shared` (`djmix-core` does not depend on
 * `shared`). Keep these values in sync with `StemMath.ERB_UNMASK_RESIDUAL_THRESHOLD`,
 * `StemMath.MIN_USABLE_STEM_CONFIDENCE`, and `StemMath.MIN_USABLE_TWO_STEM_CONFIDENCE`.
 */
internal const val STEM_ERB_FALLBACK_RESIDUAL_THRESHOLD: Double = 0.25
internal const val STEM_MIN_USABLE_CONFIDENCE: Float = 0.55f
internal const val STEM_MIN_USABLE_TWO_STEM_CONFIDENCE: Float = 0.35f

/** 8C fallback amount for the dry ERB vocal unmasker when stems are too degraded to play. */
private const val STEM_ERB_FALLBACK_UNMASK_AMOUNT: Float = 0.45f

/**
 * Pure 8C quality gate over declared stem regions. Returns true when any matching stem has a
 * non-finite or >= [STEM_ERB_FALLBACK_RESIDUAL_THRESHOLD] residual ratio, or a non-finite or
 * below-threshold confidence (calibrated by [StemRegionRef.stemCount]: 0.35 for 2-stem umxhq2,
 * 0.55 for 4-stem models). When [deck] is non-null only that deck's stems are checked; otherwise
 * every stem is checked. Defaults (0.0 residual, 1.0 confidence, 4 stems) are clean.
 */
internal fun hasDegradedStemQuality(stems: List<StemRegionRef>, deck: DeckTarget? = null): Boolean =
    stems.any { stem ->
        (deck == null || stem.deck == deck) && run {
            val minConfidence = if (stem.stemCount <= 2) STEM_MIN_USABLE_TWO_STEM_CONFIDENCE else STEM_MIN_USABLE_CONFIDENCE
            !stem.residualRatio.isFinite() || stem.residualRatio >= STEM_ERB_FALLBACK_RESIDUAL_THRESHOLD ||
                !stem.confidence.isFinite() || stem.confidence < minConfidence
        }
    }

internal fun vocalForegroundLane(spans: List<VocalForegroundSpan>, deck: DeckTarget, releaseSec: Double): Vc109AutomationLane? {
    val times = mutableListOf(0.0)
    val values = mutableListOf(0f)
    for (span in spans.filter { it.deck == deck }.sortedBy { it.startMs }) {
        val start = maxOf(span.startMs / 1000.0, times.last() + .001)
        val end = minOf(span.endMs / 1000.0, releaseSec)
        if (end - start <= 2 * VOCAL_FOREGROUND_RAMP_SEC) continue
        times += listOf(start, start + VOCAL_FOREGROUND_RAMP_SEC, end - VOCAL_FOREGROUND_RAMP_SEC, end)
        values += listOf(0f, VOCAL_FOREGROUND_AMOUNT, VOCAL_FOREGROUND_AMOUNT, 0f)
    }
    return if (times.size == 1) null else Vc109AutomationLane(Vc109LaneKind.VOCAL_FOREGROUND, times, values)
}

internal fun energyGainLane(points: List<EnergyGainPoint>, handoverSec: Double): Vc109AutomationLane? {
    if (points.isEmpty() || !handoverSec.isFinite() || handoverSec <= 0.0) return null
    val attackEnd = minOf(ENERGY_ATTACK_SEC, handoverSec / 2.0)
    val releaseStart = maxOf(attackEnd, handoverSec - ENERGY_RELEASE_SEC)
    val times = mutableListOf(0.0, attackEnd)
    val values = mutableListOf(1f, 10.0.pow(points.first().gainDb / 20.0).toFloat())
    for (point in points) {
        val time = point.mixMs / 1000.0
        if (time <= attackEnd) continue
        val gain = 10.0.pow(point.gainDb / 20.0).toFloat()
        if (time >= releaseStart) {
            if (releaseStart > times.last()) {
                val fraction = ((releaseStart - times.last()) / (time - times.last())).toFloat()
                values += values.last() + (gain - values.last()) * fraction
                times += releaseStart
            }
            break
        }
        times += time
        values += gain
    }
    if (releaseStart > times.last()) {
        times += releaseStart
        values += values.last()
    }
    times += handoverSec
    values += 1f
    return Vc109AutomationLane(Vc109LaneKind.ENERGY_GAIN, times, values)
}

object RecipeInterpreter {
    fun landingTailEndSec(plan: TransitionPlanV1): Double? {
        if (plan.overlapDurationMs <= 0 || plan.barDurationMs <= 0) return null
        val move = plan.choreography
        val landing = when {
            plan.recipeParams["clubEngine"] == 1.0 && move != null ->
                ClubEngineCurves(plan, move).takeIf { it.landingTail }?.tailEnd
            plan.recipeId in CATALOG_DROP_IDS -> {
                val strikeMs = (plan.swapDownbeatMs - plan.frozenExitMs).coerceIn(0, plan.overlapDurationMs)
                strikeMs / 1000.0 + 2 * (plan.barDurationMs / 1000.0)
            }
            else -> null
        }
        if (plan.incomingPitchSemitones == 0 || move == null || move.family == DjArchetypeFamily.TEMPO_BRIDGE) return landing
        val incomingBar = 4 * (plan.recipeParams["incomingBeatSec"] ?: plan.barDurationMs / 4000.0)
        return maxOf(landing ?: 0.0, plan.overlapDurationMs / 1000.0 + incomingBar)
    }

    private fun extendLandingTail(plan: TransitionPlanV1, geometry: RenderGeometryV1, sampleRate: Int): RenderGeometryV1 {
        val target = landingTailEndSec(plan) ?: return geometry
        val inbound = geometry.inbound
        if (target <= geometry.handoverMixSec || inbound.knotFrames.isEmpty() || inbound.knotPositions.isEmpty()) return geometry
        val lastFrame = inbound.knotFrames.last()
        val physicalEnd = (geometry.handoverTrackSec - inbound.regionStartSec) * sampleRate
        val extraFrames = minOf(kotlin.math.ceil(target * sampleRate) - lastFrame,
            kotlin.math.floor(inbound.frameCount - physicalEnd - .025 * sampleRate)).coerceAtLeast(0.0)
        if (extraFrames <= 0) return geometry
        val handoverMixSec = (lastFrame + extraFrames) / sampleRate
        val handoverTrackSec = geometry.handoverTrackSec + extraFrames / sampleRate
        return geometry.copy(
            inbound = inbound.copy(knotFrames = inbound.knotFrames + (lastFrame + extraFrames),
                knotPositions = inbound.knotPositions + (inbound.knotPositions.last() + extraFrames),
                fadeOutTrackSec = handoverTrackSec, stopAtMixSec = inbound.stopAtMixSec + extraFrames / sampleRate),
            handoverMixSec = handoverMixSec, handoverTrackSec = handoverTrackSec,
            incomingStartTrackSec = (handoverTrackSec - (handoverMixSec - geometry.incomingStartMixSec)).coerceAtLeast(0.0),
        )
    }

    private fun preserveTrackedOverlap(
        deck: DeckRenderSetupV1, frames: List<Double>, nominal: List<Double>,
        start: Double, end: Double, rate: Double, sampleRate: Int,
    ): List<Double> {
        if (!deck.trackedBeatKnots || end <= start || rate !in .75..1.35) return nominal
        val targets = deck.knotFrames.map { it.roundToLong() }.zip(deck.knotPositions).toMap()
        val startIndex = frames.indexOf(start)
        val endIndex = frames.indexOf(end)
        if (startIndex < 0 || endIndex <= startIndex + 1) return nominal
        val lowerRate = maxOf(.75, rate * .975)
        val upperRate = minOf(1.35, rate * 1.025)
        val phaseTolerance = .005 * sampleRate
        val maxBeatRateDelta = .002
        // The tracked release is a source anchor too. Carry its phase into
        // native-rate solo playback rather than catching up in the final beat.
        val endTarget = targets[frames[endIndex].roundToLong()]
            ?.takeIf { it.isFinite() && abs(it - nominal[endIndex]) <= .080 * sampleRate }
            ?: nominal[endIndex]
        val residual = endTarget - nominal[endIndex]
        val baseline = nominal.mapIndexed { index, value ->
            value + residual * ((frames[index] - start) / (end - start)).coerceIn(0.0, 1.0)
        }
        val baselineRate = rate + residual / (end - start)
        if (baselineRate !in lowerRate..upperRate) return nominal
        val tracked = baseline.toMutableList()
        for (index in startIndex + 1 until endIndex) {
            tracked[index] = targets[frames[index].roundToLong()]?.takeIf { it.isFinite() } ?: baseline[index]
        }
        val positions = tracked.toDoubleArray()
        // Project adjacent slopes toward the bound, sharing the correction over
        // three knots. Keep both frozen anchors fixed and stay in the beat's 5 ms window.
        for (pass in 0 until 64) {
            var adjusted = false
            for (index in startIndex + 1 until endIndex) {
                val before = frames[index] - frames[index - 1]
                val after = frames[index + 1] - frames[index]
                val left = after / (before + after)
                val right = 1.0 - left
                val offset = positions[index] - (left * positions[index - 1] + right * positions[index + 1])
                val limit = maxBeatRateDelta * before * left
                val excess = offset - offset.coerceIn(-limit, limit)
                if (abs(excess) < 1e-7) continue
                adjusted = true
                val freeLeft = if (index - 1 > startIndex) left else 0.0
                val freeRight = if (index + 1 < endIndex) right else 0.0
                val correction = excess / (1.0 + freeLeft * freeLeft + freeRight * freeRight)
                positions[index - 1] += freeLeft * correction
                positions[index] -= correction
                positions[index + 1] += freeRight * correction
            }
            if (!adjusted) break
            for (index in startIndex + 1 until endIndex) {
                positions[index] = positions[index].coerceIn(tracked[index] - phaseTolerance, tracked[index] + phaseTolerance)
            }
        }
        // Moving toward the constant overlap clock scales every rate deviation
        // and adjacent rate delta together, while preserving both endpoints.
        fun rateFitFraction(positions: DoubleArray, deltaLimit: Double): Double {
            var fraction = 1.0
            var previousRate: Double? = null
            for (index in startIndex + 1..endIndex) {
                val slope = (positions[index] - positions[index - 1]) / (frames[index] - frames[index - 1])
                if (slope < lowerRate) fraction = minOf(fraction, (baselineRate - lowerRate) / (baselineRate - slope))
                if (slope > upperRate) fraction = minOf(fraction, (upperRate - baselineRate) / (slope - baselineRate))
                previousRate?.let {
                    val delta = abs(slope - it)
                    if (delta > deltaLimit) fraction = minOf(fraction, deltaLimit / delta)
                }
                previousRate = slope
            }
            return fraction
        }
        val fraction = rateFitFraction(positions, maxBeatRateDelta)
        val fitted = baseline.mapIndexed { index, clock -> clock + fraction * (positions[index] - clock) }
        if ((startIndex + 1 until endIndex).all { abs(fitted[it] - tracked[it]) <= phaseTolerance }) return fitted
        // Sustained drift can be too curved for the tighter fit across a long
        // beat. Keep coherent beats exactly and let native interpolate their rates.
        return if (rateFitFraction(tracked.toDoubleArray(), .005) == 1.0) tracked else nominal
    }

    private fun settleEndFrame(plan: TransitionPlanV1, move: Vc108Choreography, sampleRate: Int, lastFrame: Double): Long =
        ((plan.overlapDurationMs / 1000.0 + (move.tempoGlide?.settleSeconds ?: 0.0)) * sampleRate)
            .roundToLong().coerceAtMost(lastFrame.toLong())

    fun freezeVc108DeckRates(plan: TransitionPlanV1, geometry: RenderGeometryV1, sampleRate: Int): RenderGeometryV1 =
        freezeVc108DeckRates(plan, geometry, sampleRate, includeLandingTail = true)

    fun freezeVc108DeckRates(
        plan: TransitionPlanV1, geometry: RenderGeometryV1, sampleRate: Int, includeLandingTail: Boolean,
    ): RenderGeometryV1 {
        fun withLanding(geometry: RenderGeometryV1) =
            if (includeLandingTail) extendLandingTail(plan, geometry, sampleRate) else geometry
        val move = plan.choreography ?: return withLanding(geometry)
        val blendClock = BlendTempoClock.from(plan)
        val clubEngine = plan.recipeParams["clubEngine"] == 1.0
        if (!clubEngine && move.family != DjArchetypeFamily.TEMPO_BRIDGE) return withLanding(geometry)
        if ((geometry.out.loopEndFrame > geometry.out.loopStartFrame && move.outgoingLoopStartSec == null) ||
            (geometry.inbound.loopEndFrame > geometry.inbound.loopStartFrame && move.incomingLoopStartSec == null) ||
            geometry.out.knotFrames.size < 2 || geometry.inbound.knotFrames.size < 2 ||
            geometry.out.knotPositions.isEmpty() || geometry.inbound.knotPositions.isEmpty()) return geometry
        val outStart = geometry.out.knotPositions.first()
        val inStart = geometry.inbound.knotPositions.first()
        val hold = ((move.incomingLoopStartMixSec ?: plan.recipeParams["incomingHoldSec"] ?: 0.0) * sampleRate).roundToLong().toDouble()
        val rampEnd = (move.approachSeconds * sampleRate).roundToLong().toDouble()
        val release = (plan.overlapDurationMs / 1000.0 * sampleRate).roundToLong().toDouble()
        val strike = ((plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0 * sampleRate).roundToLong().toDouble()
        fun eventFrame(deck: DeckRenderSetupV1, key: String, start: Double, loopStart: Double?): Double? =
            strike.takeIf { plan.recipeParams[key]?.isFinite() == true && it > start && it <= release &&
                loopStart == null && deck.loopEndFrame <= deck.loopStartFrame }
        val outAnchor = if (blendClock != null) hold else rampEnd
        val outEvent = eventFrame(geometry.out, MusicalEventAlignment.OUT_SOURCE_MS, outAnchor, move.outgoingLoopStartSec)
        val inEvent = eventFrame(geometry.inbound, MusicalEventAlignment.IN_SOURCE_MS, hold, move.incomingLoopStartSec)
        fun pinEvent(deck: DeckRenderSetupV1, frames: List<Double>, positions: List<Double>,
            event: Double?, start: Double, key: String): List<Double> {
            if (event == null) return positions
            val index = frames.indexOf(event)
            if (index < 0) return positions
            val target = (plan.recipeParams.getValue(key) / 1000.0 - deck.regionStartSec) * sampleRate
            val residual = target - positions[index]
            // Event identity is not tracked-grid status. Apply it to the final
            // source clock, preserving the cue/hold and carrying phase through
            // release/landing. A lone strike knot followed by nominal positions
            // would immediately undo the correction. Physical loops retain their
            // cycle/release mapping and are checked, never re-anchored here.
            return positions.mapIndexed { i, position ->
                val u = ((frames[i] - start) / (event - start)).coerceIn(0.0, 1.0)
                position + residual * (0.5 - 0.5 * cos(PI * u))
            }
        }
        fun sampleKnots(frames: List<Double>, endpoint: Double): List<Double> {
            val last = endpoint.roundToLong()
            return frames.map { it.roundToLong() }.filter { it in 0..last }.distinct().sorted()
                .map { if (it == last) endpoint else it.toDouble() }
        }
        val outClockFrames = blendClock?.knotTimes(geometry.out.knotFrames.last() / sampleRate)?.map { it * sampleRate }.orEmpty()
        val outFrames = sampleKnots(geometry.out.knotFrames + outClockFrames + listOfNotNull(hold.takeIf { blendClock != null }, rampEnd, release, outEvent,
            move.outgoingLoopStartMixSec?.let { (it * sampleRate).roundToLong().toDouble() },
            move.outgoingLoopReleaseMixSec?.let { (it * sampleRate).roundToLong().toDouble() }), geometry.out.knotFrames.last())
        val outNominal = outFrames.map { frame ->
            val rampAdvance = TempoGlideCurve.advance(1.0, move.outgoingRate, rampEnd, frame)
            outStart + (blendClock?.advance(DeckTarget.OUT, frame / sampleRate)?.times(sampleRate)
                ?: (rampAdvance + (frame - rampEnd).coerceAtLeast(0.0) * move.outgoingRate))
        }
        // Tracked-overlap fitting assumes one constant rate and would flatten this glide.
        val outMapped = if (blendClock == null && move.outgoingLoopStartSec == null && move.bedCarry == null &&
            (!clubEngine || ClubEngineCurves(plan, move).loopFx() == null))
            preserveTrackedOverlap(geometry.out, outFrames, outNominal, rampEnd, release, move.outgoingRate, sampleRate)
        else outNominal
        val outPositions = pinEvent(geometry.out, outFrames, outMapped, outEvent, outAnchor, MusicalEventAlignment.OUT_SOURCE_MS)
        val settle = if (blendClock != null) 0.0 else
            (settleEndFrame(plan, move, sampleRate, geometry.inbound.knotFrames.last()) - release).coerceAtLeast(0.0)
        // A correction larger than 20ms must not reverse the source clock in
        // its first 20ms segment. Spread it over enough advancing source audio.
        val inLoopStart = move.incomingLoopStartSec?.let { ((it - geometry.inbound.regionStartSec) * sampleRate).roundToLong() }
        val inLoopEnd = move.incomingLoopEndSec?.let { ((it - geometry.inbound.regionStartSec) * sampleRate).roundToLong() }
        val teaserRelease = move.incomingLoopReleaseMixSec?.let { (it * sampleRate).roundToLong().toDouble() }
        val teaserSpan = teaserRelease?.minus(hold)
        val teaserLength = if (inLoopStart != null && inLoopEnd != null) inLoopEnd - inLoopStart else 0L
        val teaserAdvance = if (teaserLength > 0 && teaserSpan != null && teaserSpan > 0.0 &&
            move.incomingRate.isFinite() && move.incomingRate > 0.0) {
            val cycles = (teaserSpan * move.incomingRate / teaserLength).roundToLong().coerceAtLeast(1)
            val advance = cycles.toDouble() * teaserLength
            val realizedRate = advance / teaserSpan
            // A loop must reach its wrap boundary without asking the renderer to
            // clamp the implied source rate. Planner-selected teaser slices should
            // satisfy this; legacy or malformed geometry falls through to straight
            // source playback instead of creating a pitch/rate discontinuity.
            advance.takeIf { realizedRate.isFinite() && realizedRate in .75..1.35 }
        } else null
        val hasTeaserLoop = inLoopStart != null && inLoopEnd != null && teaserAdvance != null
        val nudgeFrames = if (teaserAdvance == null) move.incomingSourceNudgeMs * sampleRate / 1000.0 else 0.0
        val nudgeRamp = maxOf(sampleRate * .020, kotlin.math.abs(nudgeFrames) * 10 / move.incomingRate)
        val inClockFrames = blendClock?.knotTimes(geometry.inbound.knotFrames.last() / sampleRate)?.map { it * sampleRate }.orEmpty()
        val inFrames = if (clubEngine || settle > 0.0 || inEvent != null || blendClock != null) sampleKnots(geometry.inbound.knotFrames + inClockFrames +
            listOfNotNull(hold, release, release + settle, teaserRelease, inEvent,
                (hold + nudgeRamp).takeIf { nudgeFrames != 0.0 }), geometry.inbound.knotFrames.last())
            else geometry.inbound.knotFrames
        val inNominal = inFrames.map { frame ->
            val during = if (teaserAdvance != null && teaserRelease != null && teaserSpan != null) {
                (teaserAdvance * ((frame - hold) / teaserSpan).coerceIn(0.0, 1.0)) +
                    (minOf(frame, release) - teaserRelease).coerceAtLeast(0.0) * move.incomingRate
            } else (minOf(frame, release) - hold).coerceAtLeast(0.0) * move.incomingRate
            val after = (frame - release).coerceAtLeast(0.0)
            val glideTime = minOf(after, settle)
            val advance = TempoGlideCurve.advance(move.incomingRate, 1.0, settle, glideTime)
            // Keep the frozen cue/held knot exact, with a positive source rate.
            val nudge = -nudgeFrames * ((frame - hold) / nudgeRamp).coerceIn(0.0, 1.0)
            if (blendClock != null) inStart + blendClock.advance(DeckTarget.IN, frame / sampleRate) * sampleRate + nudge else
                (if (teaserAdvance != null) inLoopStart!!.toDouble() else inStart) + during + advance + after - glideTime + nudge
        }
        val inMapped = if (blendClock == null && teaserAdvance == null && move.incomingLoopStartSec == null && nudgeFrames == 0.0)
            preserveTrackedOverlap(geometry.inbound, inFrames, inNominal, hold, release, move.incomingRate, sampleRate)
        else inNominal
        val inPositions = pinEvent(geometry.inbound, inFrames, inMapped, inEvent, hold, MusicalEventAlignment.IN_SOURCE_MS)
        fun positionAt(frames: List<Double>, positions: List<Double>, mixSec: Double): Double {
            val at = (mixSec * sampleRate).roundToLong().toDouble()
            val upper = frames.indexOfFirst { it >= at }.coerceAtLeast(1)
            val hi = upper.coerceAtMost(frames.lastIndex)
            val lo = hi - 1
            return positions[lo] + (positions[hi] - positions[lo]) *
                ((at - frames[lo]) / (frames[hi] - frames[lo]))
        }
        val outLoopStart = move.outgoingLoopStartSec?.let { ((it - geometry.out.regionStartSec) * sampleRate).roundToLong() }
        val outLoopEnd = move.outgoingLoopEndSec?.let { ((it - geometry.out.regionStartSec) * sampleRate).roundToLong() }
        val outRelease = move.outgoingLoopReleaseMixSec?.let {
            outgoingReleaseFrame(positionAt(outFrames, outPositions, it), outLoopEnd)
        }
        val inRelease = when {
            hasTeaserLoop -> inLoopStart!! + teaserAdvance!!
            inLoopStart == null -> move.incomingLoopReleaseMixSec?.let { positionAt(inFrames, inPositions, it) }
            else -> null
        }
        // Native keeps an advancing, unwrapped source clock; wrapping and release
        // affect only its physical read position, never the frozen source anchor.
        val inHandover = if (inLoopEnd != null && inRelease != null)
            inLoopEnd + inPositions.last() - inRelease else inPositions.last()
        val handoverTrackSec = geometry.inbound.regionStartSec + inHandover / sampleRate
        val riserStopSec = if (clubEngine) ClubEngineCurves(plan, move).takeIf { it.dropArrival }
            ?.let { maxOf(it.riserEnd, it.strike + .350) } ?: 0.0 else 0.0
        return withLanding(geometry.copy(
            out = geometry.out.copy(knotFrames = outFrames, knotPositions = outPositions,
                trackedBeatKnots = blendClock == null && geometry.out.trackedBeatKnots,
                loopStartFrame = outLoopStart ?: geometry.out.loopStartFrame,
                loopEndFrame = outLoopEnd ?: geometry.out.loopEndFrame,
                releaseAtFrame = outRelease ?: geometry.out.releaseAtFrame,
                stopAtMixSec = maxOf(geometry.out.stopAtMixSec, riserStopSec)),
            inbound = geometry.inbound.copy(
                knotFrames = inFrames,
                knotPositions = inPositions,
                trackedBeatKnots = blendClock == null && geometry.inbound.trackedBeatKnots,
                fadeOutTrackSec = handoverTrackSec,
                loopStartFrame = when {
                    inLoopStart == null -> geometry.inbound.loopStartFrame
                    hasTeaserLoop -> inLoopStart
                    else -> 0L
                },
                loopEndFrame = when {
                    inLoopEnd == null -> geometry.inbound.loopEndFrame
                    hasTeaserLoop -> inLoopEnd
                    else -> 0L
                },
                releaseAtFrame = when {
                    inLoopStart == null -> inRelease ?: geometry.inbound.releaseAtFrame
                    hasTeaserLoop -> inRelease
                    else -> null
                }),
            handoverTrackSec = handoverTrackSec,
            incomingStartTrackSec = (handoverTrackSec - (geometry.handoverMixSec - geometry.incomingStartMixSec)).coerceAtLeast(0.0),
        ))
    }

    fun mandatoryOutgoingPcmFrames(plan: TransitionPlanV1, geometry: RenderGeometryV1, sampleRate: Int): Double {
        val move = plan.choreography
        val fader = move?.takeIf { plan.recipeParams["clubEngine"] == 1.0 &&
            !it.requiresVocalStem && it.technique != DjTechnique.ACAPELLA_RIDE }
            ?.let { ClubEngineCurves(plan, it).fader(DeckTarget.OUT) }
        return ScriptExecutionGuard.outgoingRequiredPcmFrames(geometry.out, fader, sampleRate)
    }


    private const val PREROLL_SEC: Double = 0.025

    /**
     * Compiles [recipe] against [plan] and deck audio regions into a validated [TransitionScriptV1].
     *
     * Selects [RecipeV2.noStemSteps] when [useNoStemVariant] is true; otherwise verifies that every
     * required stem in [RecipeV2.requirements] is attached in [stems].
     */
    fun interpret(
        recipe: RecipeV2,
        plan: TransitionPlanV1,
        outRegion: AudioRegionRef,
        inRegion: AudioRegionRef,
        stems: List<StemRegionRef> = emptyList(),
        useNoStemVariant: Boolean = false,
        dropWindowMs: TimeRangeMs? = null,
        availableCapabilities: Set<FxCapability> = FxCapability.entries.toSet(),
    ): MixOutcome<TransitionScriptV1> = compile(
        recipe, plan, outRegion, inRegion, stems, useNoStemVariant, dropWindowMs,
        availableCapabilities, geometry = null,
    )

    /**
     * Compiles the exact recipe and final geometry retained by a frozen generation. The shared
     * compiler resolves anchors against that geometry; it never extends a stop or invents loops.
     * Region execution fields must already be checked rounded-ms projections of [geometry].
     */
    fun compileFrozen(
        recipe: RecipeV2,
        plan: TransitionPlanV1,
        geometry: RenderGeometryV1,
        outRegion: AudioRegionRef,
        inRegion: AudioRegionRef,
        stems: List<StemRegionRef> = emptyList(),
        useNoStemVariant: Boolean = false,
        availableCapabilities: Set<FxCapability> = FxCapability.entries.toSet(),
        dropWindowMs: TimeRangeMs? = null,
    ): MixOutcome<TransitionScriptV1> {
        if (recipe.lengthOptionsBars.isEmpty() || recipe.lengthOptionsBars.any { it <= 0 }) {
            return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "recipe_length_options_invalid")
        }
        return compile(
            recipe.frozenCopy(), plan, outRegion, inRegion, stems.toList(), useNoStemVariant,
            dropWindowMs, availableCapabilities.toSet(), geometry.copy(
                out = geometry.out.copy(knotFrames = geometry.out.knotFrames.toList(), knotPositions = geometry.out.knotPositions.toList()),
                inbound = geometry.inbound.copy(knotFrames = geometry.inbound.knotFrames.toList(), knotPositions = geometry.inbound.knotPositions.toList()),
            ),
        )
    }

    private fun compile(
        recipe: RecipeV2,
        plan: TransitionPlanV1,
        outRegion: AudioRegionRef,
        inRegion: AudioRegionRef,
        stems: List<StemRegionRef>,
        useNoStemVariant: Boolean,
        dropWindowMs: TimeRangeMs?,
        availableCapabilities: Set<FxCapability>,
        geometry: RenderGeometryV1?,
    ): MixOutcome<TransitionScriptV1> {
        ForbiddenFxGuard.refusal(recipe)?.let {
            return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, it)
        }
        if (!recipe.enabled) {
            return MixOutcome.Refused(
                RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                "Recipe '${recipe.id}' is disabled",
            )
        }
        if (geometry != null) {
            ForbiddenFxGuard.modeRefusal(plan.djLevel, recipe.id)?.let {
                return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, it)
            }
            ForbiddenFxGuard.s4CompileRefusal(plan, recipe.id)?.let {
                return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, it)
            }
        }
        val clubEngine = plan.recipeParams["clubEngine"] == 1.0 && plan.choreography != null
        val catalogDrop = !clubEngine && recipe.id in CATALOG_DROP_IDS
        if (geometry != null && recipe.id == "C8" && (!clubEngine ||
                plan.choreography?.technique != DjTechnique.HOOK_INTERPOLATION_TEASE ||
                plan.choreography.incomingLoopStartSec == null)) {
            return MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "hook_tease_requires_qualified_incoming_loop")
        }
        if (plan.overlapDurationMs <= 0L || plan.barDurationMs <= 0L) {
            return MixOutcome.Refused(
                RefusalReason.HANDOFF_INVALID_GEOMETRY,
                "Plan overlap (${plan.overlapDurationMs}ms) and bar (${plan.barDurationMs}ms) must be positive",
            )
        }
        if (outRegion.deck != DeckTarget.OUT || inRegion.deck != DeckTarget.IN ||
            outRegion.trackId != plan.outTrackId || inRegion.trackId != plan.inTrackId
        ) {
            return MixOutcome.Refused(
                RefusalReason.HANDOFF_INVALID_GEOMETRY,
                "AudioRegionRef tracks/decks do not match TransitionPlanV1",
            )
        }
        if (outRegion.sampleRateHz != inRegion.sampleRateHz) {
            return MixOutcome.Refused(
                RefusalReason.HANDOFF_INVALID_GEOMETRY,
                "Deck sample rates differ (${outRegion.sampleRateHz} vs ${inRegion.sampleRateHz})",
            )
        }
        if (recipe.abruptness == AbruptnessClass.ABRUPT) {
            return MixOutcome.Refused(
                RefusalReason.ABRUPT_DISALLOWED,
                "Hard cut '${recipe.id}' is not a musical transition",
            )
        }

        val stepList = if (clubEngine) emptyList() else if (useNoStemVariant) recipe.noStemSteps else recipe.steps
        if (geometry != null) {
            ScriptExecutionGuard.recipeRefusal(recipe, plan, stepList, useNoStemVariant, availableCapabilities)?.let { return it }
            if (!clubEngine && recipe.requirements.requiresOutLoop && geometry.out.loopEndFrame <= geometry.out.loopStartFrame) {
                return MixOutcome.Refused(RefusalReason.HANDOFF_INVALID_GEOMETRY, "frozen_recipe_requires_out_loop")
            }
            val setup = TransitionScriptV1(
                planId = plan.planId, generation = plan.generation, sampleRateHz = outRegion.sampleRateHz,
                outRegion = outRegion, inRegion = inRegion, stems = stems, renderGeometry = geometry,
            )
            ScriptExecutionGuard.geometryRefusal(setup, plan)?.let { return it }
        }
        if (stepList.isEmpty() && !clubEngine) {
            val reason = if (useNoStemVariant) {
                RefusalReason.NO_STEM_RECIPE_UNAVAILABLE
            } else {
                RefusalReason.CHOREOGRAPHY_UNAVAILABLE
            }
            return MixOutcome.Refused(reason, "Recipe '${recipe.id}' has empty step list (noStem=$useNoStemVariant)")
        }

        // 8C: degraded stem sets on non-stem-dependent moves fall back to the dry deck plus the
        // ERB vocal unmasker instead of playing leaky/artifacted stem lanes. Clean stems (including
        // legacy defaults 0.0 residual / 1.0 confidence) keep the exact previous path.
        val choreo = plan.choreography
        val stemDependentMove = choreo?.technique?.isStemDependentMove == true || choreo?.requiresVocalStem == true
        val degradedDecks = if (useNoStemVariant) emptySet() else
            DeckTarget.entries.filterTo(mutableSetOf()) { hasDegradedStemQuality(stems, it) }
        val erbFallbackDecks = if (!stemDependentMove) degradedDecks else emptySet()
        val erbStemFallback = erbFallbackDecks.isNotEmpty()
        val effectiveStems = if (useNoStemVariant) emptyList() else
            stems.filterNot { it.deck in erbFallbackDecks }
        val clubBed = clubEngine && plan.choreography?.technique == DjTechnique.INSTRUMENTAL_BED
        val isC4OutSplitTier = !useNoStemVariant &&
            recipe.id.equals("C4", ignoreCase = true) &&
            effectiveStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS } &&
            effectiveStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.OTHER }
        val hasOutgoingVocalSplit = effectiveStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        if (clubBed && (!hasOutgoingVocalSplit || effectiveStems.none { it.deck == DeckTarget.OUT && it.stem == StemKind.OTHER })) {
            return MixOutcome.Refused(RefusalReason.STEM_DUCK_UNAVAILABLE, "instrumental-bed-outgoing-vocal-split-unavailable")
        }
        val vc108ReleaseRequested = plan.choreography?.vocalFinishOffsetMs != null || plan.recipeParams["outVocalReleaseSec"] != null
        val canUseVocalResidual = hasOutgoingVocalSplit && vc108ReleaseRequested &&
            effectiveStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.OTHER }
        if (!clubEngine && !useNoStemVariant && !isC4OutSplitTier && !canUseVocalResidual) {
            if (geometry != null && effectiveStems.map { it.deck to it.stem }.toSet().size < recipe.requirements.minStemCount) {
                return MixOutcome.Refused(RefusalReason.STEM_DUCK_UNAVAILABLE, "recipe_min_stem_count_unavailable")
            }
            for (req in recipe.requirements.requiredStems) {
                if (effectiveStems.none { it.deck == req.deck && it.stem == req.stem }) {
                    return MixOutcome.Refused(
                        RefusalReason.STEM_DUCK_UNAVAILABLE,
                        "Missing required stem ${req.deck}/${req.stem} for recipe '${recipe.id}'",
                    )
                }
            }
        }

        val legacyOutVocalRelease = plan.recipeParams["outVocalReleaseSec"]?.takeIf { it.isFinite() && it > 0.0 }
        val vc108Move = plan.choreography?.let { move ->
            if (move.vocalFinishOffsetMs == null && legacyOutVocalRelease != null && hasOutgoingVocalSplit) {
                move.copy(vocalFinishOffsetMs = (legacyOutVocalRelease * 1000).roundToLong())
            } else move
        }
        // A vocal-stem move without its vocal split is not that move. Rewriting it into a muffle or
        // groove template kept the plan's name, recipe and score for audio nobody ranked; refuse, so the
        // caller ranks again among arrangements that can play.
        if (vc108Move != null && !hasOutgoingVocalSplit &&
            (vc108Move.requiresVocalStem || vc108Move.technique == DjTechnique.ACAPELLA_RIDE)) {
            return MixOutcome.Refused(RefusalReason.STEM_DUCK_UNAVAILABLE, "vocal_stem_move_requires_outgoing_vocal_split")
        }
        val actualMove = vc108Move
        // Activate the dry ERB vocal unmasker when degraded stems replaced a vocal treatment:
        // vocal masking/clash/finish, or any vocal stem was attached (even if now dropped).
        val erbVocalFallback = erbStemFallback && actualMove != null && (
            actualMove.requiresVocalStem || actualMove.vocalFinishOffsetMs != null ||
                choreo?.vocalFinishOffsetMs != null || legacyOutVocalRelease != null ||
                actualMove.outgoingVocalMuteMs != null || actualMove.incomingVocalDelayMs > 0 ||
                actualMove.hardVocalCut || actualMove.craft?.mask?.vocalClash == true ||
                plan.recipeParams["craftVocalDuck"] == 1.0 || actualMove.vocalForeground.isNotEmpty() ||
                stems.any { it.stem == StemKind.VOCALS }
        )
        val grooveStemMode = DeckTarget.entries.all { deck -> StemKind.entries.all { kind ->
            effectiveStems.any { it.deck == deck && it.stem == kind }
        } }
        val curves = actualMove?.takeIf { clubEngine }?.let { ClubEngineCurves(plan, it, grooveStemMode) }
        val synthesizeFaders = clubEngine || actualMove?.family in setOf(DjArchetypeFamily.TEMPO_BRIDGE, DjArchetypeFamily.CLEAN_PHRASE_HANDOVER)
        val compiler = Compiler(
            plan = plan,
            outRegion = outRegion,
            stems = effectiveStems,
            useNoStemVariant = useNoStemVariant,
            allowPartialStemLanes = isC4OutSplitTier || canUseVocalResidual,
            availableCapabilities = availableCapabilities,
            stepList = if (synthesizeFaders) emptyList() else stepList,
            geometry = geometry,
            catalogDrop = catalogDrop && !synthesizeFaders,
            droppedStemDecks = erbFallbackDecks,
        )
        if (!synthesizeFaders) for (step in stepList) compiler.apply(step)
        compiler.refusal?.let { return it }

        val outVocalReleaseSec = plan.recipeParams["outVocalReleaseSec"]
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.coerceIn(0.0, compiler.ctx.rSec)

        val safeOutEndSec = if (geometry != null) compiler.maxCoveredOutGainSec() else compiler.ctx.rSec
        val vc108Rack = if (geometry != null && actualMove != null) {
            val result = buildVc108Rack(plan, geometry, actualMove, outRegion.sampleRateHz, hasOutgoingVocalSplit,
                effectiveStems.any { it.deck == DeckTarget.IN && it.stem == StemKind.VOCALS }, curves,
                erbVocalFallback)
            result ?: return MixOutcome.Refused(RefusalReason.HANDOFF_RENDER_BUDGET, "vc108_preroll_or_vocal_pcm_unavailable")
        } else null
        val rackConfig = if (geometry != null && vc108Rack == null) {
            buildVc105RackConfig(
                recipe = recipe,
                plan = plan,
                geometry = geometry,
                fxParams = compiler.fxParams,
                stems = effectiveStems,
                useNoStemVariant = useNoStemVariant,
                outVocalReleaseSec = outVocalReleaseSec,
                safeOutEndSec = safeOutEndSec,
            )
        } else {
            null
        }
        val graceful = rackConfig?.gracefulRelease
        if (vc108Rack != null && actualMove != null) {
            compiler.applyVc108Lanes(actualMove, vc108Rack, synthesizeFaders, curves)
            // vc94 C4's actual stem script is the bed. The unified faders/rack
            // retain clock and FX ownership; only its instrument lanes are ported.
            if (clubBed) recipe.steps.filterIsInstance<RecipeStepV2.LaneCurve>()
                .filter { it.kind.isStem }.forEach(compiler::apply)
        } else if (graceful != null) {
            compiler.applyNativeGracefulReleaseLanes(graceful, safeOutEndSec)
        } else if (outVocalReleaseSec != null) {
            compiler.applyGracefulOutgoingVocalRelease(outVocalReleaseSec, hasRack = rackConfig != null)
        }
        if (catalogDrop && !synthesizeFaders && vc108Rack == null && rackConfig == null) {
            compiler.applyCatalogDropEcho()
        }

        val preserveS3ProbeFilter = recipe.id.equals("S3", ignoreCase = true)
        val finalFxParams = if (vc108Rack != null) {
            val filtersInRack = vc108Rack.outgoing.filterMode != Vc108FilterMode.BYPASS ||
                vc108Rack.incoming.filterMode != Vc108FilterMode.BYPASS
            compiler.fxParams.copy(
                echo = null, reverb = null, isolate = false,
                roll = curves?.loopFx() ?: compiler.fxParams.roll,
                sweep = compiler.fxParams.sweep.takeUnless { filtersInRack },
                incomingSweep = compiler.fxParams.incomingSweep.takeUnless { filtersInRack },
                outSvfQ = compiler.fxParams.outSvfQ.takeUnless { filtersInRack },
                inSvfQ = compiler.fxParams.inSvfQ.takeUnless { filtersInRack },
            )
        } else if (rackConfig != null) {
            compiler.fxParams.copy(
                echo = null,
                reverb = null,
                riser = null,
                impact = null,
                pump = null,
                isolate = false,
                outSvfQ = if (preserveS3ProbeFilter) compiler.fxParams.outSvfQ else null,
                inSvfQ = if (preserveS3ProbeFilter) compiler.fxParams.inSvfQ else null,
                flanger = if (graceful != null) null else compiler.fxParams.flanger,
            )
        } else {
            compiler.fxParams
        }
        val finalEnvelopes = if (vc108Rack != null) {
            compiler.orderedLanes().filter { lane ->
                val deck = if (lane.deck == DeckTarget.OUT) vc108Rack.outgoing else vc108Rack.incoming
                when (lane.kind) {
                    EnvelopeKind.ECHO_SEND -> deck.echoReturn > 0f
                    EnvelopeKind.REVERB_SEND -> deck.hallReturn > 0f
                    else -> !lane.kind.isStem || effectiveStems.any { it.deck == lane.deck &&
                        "STEM_${it.stem.name}" == lane.kind.name }
                }
            }
        } else if (rackConfig != null) {
            val rawLanes = compiler.orderedLanes()
            val decksWithBassStem = rawLanes
                .filter { it.kind == EnvelopeKind.STEM_BASS && !(graceful != null && it.deck == DeckTarget.OUT) }
                .map { it.deck }
                .toSet()
            rawLanes.filterNot {
                it.kind == EnvelopeKind.ECHO_SEND ||
                    it.kind == EnvelopeKind.REVERB_SEND ||
                    it.kind == EnvelopeKind.RISER_LEVEL ||
                    it.kind == EnvelopeKind.PUMP_DEPTH ||
                    it.kind == EnvelopeKind.MID_DB ||
                    it.kind == EnvelopeKind.HIGH_DB ||
                    it.kind == EnvelopeKind.FILTER_KNOB ||
                    it.kind == EnvelopeKind.FILTER_RES ||
                    (it.kind == EnvelopeKind.LOW_DB && it.deck in decksWithBassStem) ||
                    (graceful != null && (
                        it.kind == EnvelopeKind.FLANGER_WET ||
                            (it.deck == DeckTarget.OUT && it.kind.isStem) ||
                            (it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_VOCALS)
                        )) ||
                    ((graceful != null || !preserveS3ProbeFilter) &&
                        (it.kind == EnvelopeKind.HIGH_PASS_HZ || it.kind == EnvelopeKind.LOW_PASS_HZ))
            }
        } else {
            compiler.orderedLanes()
        }

        val outStopMs = (compiler.ctx.outStopSec * 1000.0).roundToLong().coerceAtLeast(plan.overlapDurationMs)
        val finalOutRegion = if (geometry != null || (outRegion.stopAtMixMs != null && outRegion.stopAtMixMs >= outStopMs)) {
            outRegion
        } else {
            outRegion.copy(stopAtMixMs = outStopMs)
        }
        val dropBump = if (recipe.energyDelta > 0.1f) (recipe.energyDelta * 2f).coerceIn(0f, 1.5f) else 0f
        val script = TransitionScriptV1(
            planId = plan.planId,
            generation = plan.generation,
            sampleRateHz = outRegion.sampleRateHz,
            outRegion = finalOutRegion,
            inRegion = inRegion,
            knots = if (geometry != null) emptyList() else plan.tempoKnots,
            loopBounds = if (geometry != null) null else compiler.loopBounds,
            envelopes = finalEnvelopes,
            fxParams = finalFxParams,
            stems = effectiveStems,
            loudness = LoudnessSettings(dropBumpLu = if (vc108Rack?.unified == true) 0f else dropBump),
            dropWindowMs = dropWindowMs,
            renderGeometry = geometry,
            vc105Rack = rackConfig,
            vc108Rack = vc108Rack,
            archetypeTechnique = vc108Move?.technique?.takeIf { vc108Rack != null },
            djLevel = plan.djLevel.takeIf { geometry != null },
            recipeId = recipe.id.takeIf { geometry != null },
            terminalHandoff = geometry?.let { TerminalHandoffState.fromGeometry(it, outRegion.sampleRateHz) },
        )

        if (geometry != null) return ScriptExecutionGuard.validateFrozen(script, plan, availableCapabilities)
        return ChoreoGuard.validate(
            script = script,
            plan = plan,
            swapsBass = !recipe.id.equals("S5", ignoreCase = true),
            requireStemsOnStemLanes = !useNoStemVariant,
        )
    }

    private data class AnchorContext(
        val rSec: Double,
        val sSec: Double,
        val aSec: Double,
        val barSec: Double,
        val beatSec: Double,
        val outStopSec: Double,
        val vocalEntrySec: Double,
        val fadeStartSec: Double,
    ) {
        fun rawAnchor(anchor: RecipeAnchor, param: Double = 0.0): Double = when (anchor) {
            RecipeAnchor.ZERO -> 0.0
            RecipeAnchor.IN_AUDIBLE -> aSec
            RecipeAnchor.SWAP -> sSec
            RecipeAnchor.RELEASE -> rSec
            RecipeAnchor.OUT_STOP -> outStopSec
            RecipeAnchor.PRE_FRAC -> aSec + param.coerceIn(0.0, 1.0) * max(0.0, sSec - aSec)
            RecipeAnchor.POST_FRAC -> sSec + param.coerceIn(0.0, 1.0) * max(0.0, rSec - sSec)
            RecipeAnchor.OVERLAP_FRAC -> param.coerceIn(0.0, 1.0) * rSec
            RecipeAnchor.A_PLUS_CAPPED_S -> min(sSec, aSec + param * barSec)
            RecipeAnchor.S_PLUS_CAPPED_R -> min(rSec, sSec + param * barSec)
            RecipeAnchor.SWAP_BACK_A -> max(aSec, sSec - param * barSec)
            RecipeAnchor.SWAP_BACK_ZERO -> max(0.0, sSec - param * barSec)
            RecipeAnchor.RELEASE_BACK_S -> max(sSec, rSec - param * barSec)
            RecipeAnchor.VOCAL_ENTRY -> vocalEntrySec
            RecipeAnchor.FADE_START -> fadeStartSec
        }

        fun resolve(time: StepTimeV2, deck: DeckTarget, maxOverride: Double? = null): Double {
            val ceiling = maxOverride ?: if (deck == DeckTarget.IN) rSec else outStopSec
            var t = rawAnchor(time.anchor, time.param) +
                time.offsetBars * barSec +
                time.offsetBeats * beatSec +
                time.offsetSec
            time.minAt?.let { t = max(t, rawAnchor(it)) }
            time.maxAt?.let { t = min(t, rawAnchor(it)) }
            return t.coerceIn(0.0, ceiling)
        }
    }

    private fun buildVc108Rack(
        plan: TransitionPlanV1,
        geometry: RenderGeometryV1,
        move: Vc108Choreography,
        sampleRate: Int,
        hasOutgoingVocalSplit: Boolean,
        hasIncomingVocalSplit: Boolean,
        curves: ClubEngineCurves?,
        erbVocalFallback: Boolean = false,
    ): Vc108RackConfig? {
        val out = geometry.out
        val releaseSec = plan.overlapDurationMs / 1000.0
        val swapSec = curves?.strike ?: (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
        val beatSec = curves?.beat ?: plan.barDurationMs / (4000.0 * move.outgoingRate)
        fun frame(sec: Double) = (sec * sampleRate).roundToLong()
        val blendClock = BlendTempoClock.from(plan)
        val approach = if (blendClock == null && move.approachSeconds > 0 && kotlin.math.abs(move.outgoingRate - 1.0) > 1e-6) {
            val rampEnd = frame(move.approachSeconds)
            if (frame(ctxHold(plan)) < rampEnd || rampEnd >= frame(releaseSec) ||
                out.knotFrames.none { it == rampEnd.toDouble() }) return null
            Vc108TempoRamp(0, rampEnd, endRate = move.outgoingRate)
        } else null
        val vocalFinish = move.vocalFinishOffsetMs?.takeIf { hasOutgoingVocalSplit }?.let { millis ->
            val endSec = millis / 1000.0 + .450
            val required = out.knotPositions.first() + (blendClock?.advance(DeckTarget.OUT, endSec)
                ?: (endSec * move.outgoingRate)) * sampleRate
            if (millis < 0 || endSec > geometry.handoverMixSec + .001 || required >= out.frameCount) return null
            frame(millis / 1000.0)
        }
        val energy = energyFraction(plan.mixEnergy).toFloat()
        val technique = move.technique.signatureMove
        val craft = curves?.craft
        val roll = technique == DjTechnique.LOOP_ROLL_DROP_SLAM
        val dropEffectsAllowed = ForbiddenFxGuard.dropPayoffAllowsEffects(plan)
        val tension = craft == null && curves?.dropArrival == true && dropEffectsAllowed
        val landingTail = if (craft != null) false else curves?.landingTail == true || (curves == null && plan.recipeId in CATALOG_DROP_IDS)
        val muffle = curves?.muffle == true
        val naturalShortTail = curves?.naturalShortTail == true
        val loopRide = curves?.loopRide == true
        val splitSweep = move.technique == DjTechnique.SPLIT_MID_SWEEP
        val wash = craft == null && !splitSweep && (move.harmonicWash || tension)
        val split = move.technique == DjTechnique.SPLIT_MID_SWEEP || move.melodySwap
        val echo = craft == null && (wash || vocalFinish != null || curves?.codaEnd != null || loopRide ||
            technique == DjTechnique.ACAPELLA_RIDE || technique == DjTechnique.HOOK_INTERPOLATION_TEASE)
        val hall = craft == null && wash
        val releaseFrame = frame(releaseSec)
        val inbound = geometry.inbound
        // A landing extension adds unity-speed audio after the frozen glide.
        // It must not lengthen a glide that was limited by the original handover.
        val lastChanging = inbound.knotFrames.indices.lastOrNull { i ->
            i > 0 && inbound.knotFrames[i] > releaseFrame &&
                abs((inbound.knotPositions[i] - inbound.knotPositions[i - 1]) -
                    (inbound.knotFrames[i] - inbound.knotFrames[i - 1])) > 1e-6
        }
        val glideEnd = settleEndFrame(plan, move, sampleRate,
            lastChanging?.let { inbound.knotFrames[it] } ?: inbound.knotFrames.last())
        val incomingRamp = glideEnd.takeIf { blendClock == null && it > releaseFrame }?.let {
            Vc108TempoRamp(releaseFrame, it, startRate = move.incomingRate, endRate = 1.0)
        }
        val nativeBBeat = plan.recipeParams["incomingBeatSec"] ?: beatSec
        val key = CamelotKey.parse(plan.incomingKeyCamelot)
        val pitchClass = key?.let { ((it.number - 8) * 7 + if (it.mode == CamelotMode.A) 9 else 0).mod(12) } ?: 0
        val wetGain = 10.0.pow((move.wetReturnDb.coerceAtMost(-7f) + 7f) / 20.0).toFloat()
        // The wide-BPM native bridge has to carry A's phrase tail across a tempo jump on its own, so its wet
        // returns are stronger than the subtle ones tuned for beat-matched overlaps (which stay untouched).
        val bridge = curves?.nativeBridge == true
        val poly = technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
        val echoReturn = when {
            bridge -> (if (poly) .48f + .16f * energy else .38f + .20f * energy).coerceAtMost(.75f)
            energy <= .5f -> .20f + .28f * energy
            else -> .34f + .22f * (energy - .5f)
        }
        val echoMove = technique == DjTechnique.DUB_ECHO_FREEZE || plan.recipeId.equals("S4", ignoreCase = true)
        val rawEchoFeedback = when {
            bridge -> (if (poly) .58f + .12f * energy else .52f + .14f * energy).coerceAtMost(.72f)
            energy <= .5f -> .38f + .24f * energy
            else -> .50f + .20f * (energy - .5f)
        }
        val echoFeedback = if (echoMove) minOf(rawEchoFeedback, ForbiddenFxGuard.ECHO_MAX_FEEDBACK)
            else rawEchoFeedback
        val hallBase = if (bridge) (.24f + .16f * energy).coerceAtMost(.45f) else .14f + .12f * energy
        // An unmatched-tempo move keeps B silent until just before the strike so two beats never
        // clash, which squeezed B's whole low-pass open into that last half second: B arrived from
        // silence to full band at once (vc150 owner flag, 85->120 BPM C2 "jumpscare"). A is gone
        // after the strike, so B finishes opening over one of its own bars there instead. Drop arrivals
        // (drop swap, double drop, riser, roll slam) keep their full-band strike; muffle moves keep theirs.
        val inHoldSec = move.incomingLoopStartMixSec ?: ctxHold(plan)
        val inBarSec = 4 * nativeBBeat
        val inOpenEndSec = if (!move.beatMatched && move.nativeDrop && curves?.dropArrival != true &&
            curves?.muffle != true && swapSec - inHoldSec < inBarSec)
            minOf(inHoldSec + inBarSec, geometry.handoverMixSec).coerceAtLeast(swapSec) else swapSec
        val vocalUnmaskAmount = if (
            (hasOutgoingVocalSplit && hasIncomingVocalSplit && (vocalFinish != null ||
                craft?.mask?.vocalClash == true || plan.recipeParams["craftVocalDuck"] == 1.0 ||
                technique in setOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER,
                    DjTechnique.STAGGERED_STEM_SHUFFLE))) ||
            erbVocalFallback || plan.recipeParams["erbVocalFallback"] == 1.0
        ) STEM_ERB_FALLBACK_UNMASK_AMOUNT else 0f
        // Scheduled riser-chop repeats (hook-and-drop only): segment lengths and seam rings in
        // region frames. The first segment is four beats by construction, which sets the beat.
        val schedLens = move.loopRepeatLensSec
        val loopLenFrames = geometry.out.loopEndFrame - geometry.out.loopStartFrame
        val schedPair: Pair<List<Long>, List<Long>> = if (schedLens != null && schedLens.isNotEmpty() && loopLenFrames > 0) {
            val beatFrames = schedLens.first() * sampleRate / 4.0
            val ends = schedLens.map { (it * sampleRate).roundToLong() }
            val seams = ends.indices.map { k ->
                if (k == 0 || beatFrames <= 0.0) 0L else {
                    val prevBeats = ends[k - 1] / beatFrames
                    // Frame rounding can land a true 1-beat repeat a hair below 1.0
                    // (up to ~5e-4 at low rates); the sub-beat repeat is 0.5, far away.
                    val seamBeats = if (prevBeats >= 1.0 - 1e-3) minOf(.75, prevBeats * .5) else .12
                    (seamBeats * beatFrames).roundToLong().coerceIn(0L, ends[k - 1])
                }
            }
            if (ends.all { it in 1..loopLenFrames }) ends to seams else emptyList<Long>() to emptyList()
        } else emptyList<Long>() to emptyList()
        return Vc108RackConfig(
            beatSec = beatSec.coerceIn(.1, 4.0),
            vocalUnmaskAmount = vocalUnmaskAmount,
            vocalReleaseEndFrame = vocalFinish,
            unified = true,
            deckBAutoTrimDb = move.deckBAutoTrimDb,
            postHandoverTrimGlideSec = move.trimRecoverySeconds(nativeBBeat),
            handoverFrame = frame(geometry.handoverMixSec),
            dryReleaseFrame = frame(releaseSec),
            outgoing = Vc108DeckConfig(
                filterMode = when {
                    craft != null -> when (curves?.craftOutgoingFilter) {
                        EnvelopeKind.HIGH_PASS_HZ -> Vc108FilterMode.HPF
                        EnvelopeKind.LOW_PASS_HZ -> Vc108FilterMode.LPF24
                        else -> Vc108FilterMode.BYPASS
                    }
                    curves?.naturalFadeOut == true -> Vc108FilterMode.BYPASS
                    curves?.longSweep == true -> Vc108FilterMode.LPF24
                    splitSweep -> Vc108FilterMode.SPLIT_MID
                    curves?.grooveDry == true || curves?.harmonicRiser == true -> Vc108FilterMode.HPF
                    curves?.arrivalContinuity == true || loopRide || curves?.phraseBlend == true || technique == DjTechnique.LR4_BASS_SWAP -> Vc108FilterMode.HPF
                    wash -> Vc108FilterMode.HPF; split -> Vc108FilterMode.SPLIT_MID; else -> Vc108FilterMode.BYPASS },
                filterStartHz = if (loopRide) 80f else if (technique == DjTechnique.RISER_BUILD_DROP) 40f
                    else if (wash || muffle || technique == DjTechnique.LR4_BASS_SWAP) 20f else 420f,
                filterEndHz = curves?.tensionHz ?: if (wash) 850f else 1250f,
                filterStartFrame = if (roll && curves != null) frame(curves.rollStart) else if (wash)
                    frame((swapSec - .10).coerceAtLeast(-out.prerollSec)) else frame(move.approachSeconds),
                filterEndFrame = if (roll && curves != null) frame(curves.gapStart) else if (wash)
                    frame((swapSec + .06).coerceAtMost(releaseSec)) else frame(releaseSec),
                // melodySwap alone must not lend an ordinary phrase blend's high-pass the split sweep's Q.
                filterResonance = if (plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM] == 1.0) .707f
                    else if (craft != null) .707f
                    else if (curves?.dropArrival == true) .95f + .35f * energy
                    else if (splitSweep || (split && curves?.phraseBlend != true)) .95f else .707f,
                echoSend = if (landingTail) 1f else if (echo) .7f else 0f,
                echoReturn = if (landingTail || echo) echoReturn * wetGain else 0f,
                echoBeats = when {
                    plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0 -> .5f
                    technique == DjTechnique.STAGGERED_STEM_SHUFFLE -> .875f
                    technique == DjTechnique.ACAPELLA_RIDE -> .75f
                    landingTail && move.family != DjArchetypeFamily.TEMPO_BRIDGE -> move.echoBeats.coerceIn(.75f, 1f)
                    else -> move.echoBeats
                },
                echoFeedback = echoFeedback,
                hallSend = if (landingTail || naturalShortTail) 1f else if (hall) .45f else 0f,
                hallReturn = if (landingTail || hall || naturalShortTail) hallBase * wetGain else 0f,
                hallFreezeFrame = if (hall && !landingTail) frame((swapSec + .09).coerceAtMost(releaseSec)) else null,
                tempoRamp = approach,pitchSemitones = plan.outgoingPitchSemitones.coerceIn(-2, 2).toFloat(),
                vocalMatchDb = move.outgoingVocalMatchDb,
                // The outgoing long-sweep/craft LPF24 is a plain crossover: the warmth bell is for muffle moves only.
                muffleWarmth = if (curves?.longSweep == true || craft != null) 0f else 1f,
                // Hook-and-drop seams ring the previous tail half a beat under the new head;
                // the native asymmetric join keeps the head attack clean and lows single-owner.
                // Every other move keeps the 5 ms micro-seam.
                microCrossfadeMs = if (craft?.move == com.music.bitchord.djmix.core.contracts.CraftMove.HOOK_BUILD_DROP) (beatSec * 500.0).coerceIn(32.0, 500.0) else 5.0,
                loopScheduleEnds = schedPair.first,
                loopScheduleSeams = schedPair.second,
                lowCutSkirt = craft != null || plan.recipeParams["bassSkirtOut"] == 1.0,
                splitTimelineLoopCarry = move.bedCarry != null || move.splitTimelineLoopCarry,
                riserPitchClass = pitchClass,
                riserStartFrame = if (tension && curves != null) frame(curves.riserStart) else 0,
                riserEndFrame = if (tension && curves != null) frame(curves.riserEnd) else 0,
                riserImpactEnabled = tension,
                riserImpactFrame = if (tension) frame(swapSec) else -1,
                lanes = curves?.rackLanes(DeckTarget.OUT).orEmpty() +
                    listOfNotNull(energyGainLane(move.energyGain, geometry.handoverMixSec),
                        vocalForegroundLane(move.vocalForeground, DeckTarget.OUT, releaseSec)),
            ),
            incoming = Vc108DeckConfig(tempoRamp = incomingRamp, vocalMatchDb = move.incomingVocalMatchDb,
                filterMode = if (craft != null) when (curves?.craftIncomingFilter) {
                    EnvelopeKind.HIGH_PASS_HZ -> Vc108FilterMode.HPF
                    EnvelopeKind.LOW_PASS_HZ -> Vc108FilterMode.LPF24
                    else -> Vc108FilterMode.BYPASS
                } else if (curves?.longSweep == true || curves?.grooveDry == true || curves?.harmonicRiser == true ||
                    plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM] == 1.0) Vc108FilterMode.HPF
                    else if (curves?.arrivalContinuity == true) Vc108FilterMode.LPF24 else Vc108FilterMode.BYPASS,
                filterStartHz = when (technique) {
                    DjTechnique.HOOK_INTERPOLATION_TEASE -> 450f
                    DjTechnique.DOUBLE_DROP ->
                        if (plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM] == 1.0) 4200f
                        else if (plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0) 350f else 900f
                    else -> 700f
                },
                filterEndHz = if (plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM] == 1.0) 20f else 18000f,
                filterStartFrame = frame(inHoldSec),
                filterEndFrame = frame(inOpenEndSec), filterResonance = .707f,
                muffleWarmth = if (craft != null) 0f else if (muffle) 1f else 0f,
                lowCutSkirt = craft != null || plan.recipeParams["bassSkirtIn"] == 1.0,
                hallSend = if ((curves?.incomingHallReturn ?: 0f) > 0f) 1f else 0f,
                hallReturn = (curves?.incomingHallReturn ?: 0f) * wetGain,
                lanes = curves?.rackLanes(DeckTarget.IN).orEmpty() +
                    listOfNotNull(vocalForegroundLane(move.vocalForeground, DeckTarget.IN, releaseSec)),
                pitchSemitones = if (move.family == DjArchetypeFamily.TEMPO_BRIDGE) 0f else plan.incomingPitchSemitones.coerceIn(-2, 2).toFloat()),
        )
    }

    private fun ctxHold(plan: TransitionPlanV1): Double = plan.recipeParams["incomingHoldSec"] ?: 0.0

    private class Compiler(
        private val plan: TransitionPlanV1,
        private val outRegion: AudioRegionRef,
        private val stems: List<StemRegionRef>,
        private val useNoStemVariant: Boolean,
        private val allowPartialStemLanes: Boolean,
        private val availableCapabilities: Set<FxCapability>,
        stepList: List<RecipeStepV2>,
        private val geometry: RenderGeometryV1?,
        private val catalogDrop: Boolean,
        private val droppedStemDecks: Set<DeckTarget> = emptySet(),
    ) {
        val ctx: AnchorContext
        var fxParams: ScriptFxParams = ScriptFxParams()
        var loopBounds: LoopBounds? = null
        var refusal: MixOutcome.Refused? = null
        private val lanes = LinkedHashMap<Pair<DeckTarget, EnvelopeKind>, EnvelopeLane>()

        init {
            val rSec = plan.overlapDurationMs / 1000.0
            val barSec = if (geometry != null) plan.barDurationMs / 1000.0 else (plan.barDurationMs / 1000.0).coerceAtLeast(0.25)
            val beatSec = barSec / 4.0
            val sSec = ((plan.swapDownbeatMs - plan.frozenExitMs).coerceIn(0L, plan.overlapDurationMs)) / 1000.0
            val aSec = if (geometry != null) plan.recipeParams["incomingHoldSec"] ?: 0.0 else {
                (plan.recipeParams["incomingHoldSec"] ?: 0.0).coerceIn(0.0, max(0.0, sSec - 0.05))
            }
            val vocalEntrySec = (plan.recipeParams["vocalEntrySec"] ?: sSec).coerceIn(0.0, rSec)
            val fadeSec = (plan.recipeParams["fadeSec"] ?: (2.0 * barSec)).coerceIn(min(0.5, rSec), rSec)
            val fadeStartSec = (rSec - fadeSec).coerceIn(0.0, max(0.0, rSec - 0.2))
            val hasSwapTail = stepList.any { step ->
                step is RecipeStepV2.ConfigureFx && step.deck == DeckTarget.OUT &&
                    (step.fx == RecipeFxType.ECHO || step.fx == RecipeFxType.REVERB || step.fallbackFx == RecipeFxType.ECHO)
            } && sSec + 0.15 > rSec
            // Actually-selected curve: when the required capability is missing
            // the fallback curve is what will render, so judge the tail on it.
            val hasActiveOutTail = stepList.any { step ->
                step is RecipeStepV2.ConfigureFx && step.deck == DeckTarget.OUT && run {
                    val capMissing = step.requiredCap != null && step.requiredCap !in availableCapabilities
                    val activeFx = if (capMissing) step.fallbackFx else step.fx
                    val activeCurve = if (capMissing && !step.fallbackWetCurve.isNullOrEmpty()) {
                        step.fallbackWetCurve
                    } else {
                        step.wetCurve
                    }
                    (activeFx == RecipeFxType.ECHO || activeFx == RecipeFxType.REVERB) &&
                        !activeCurve.isNullOrEmpty()
                }
            }
            val baseOutStop = max(rSec, (outRegion.stopAtMixMs ?: plan.overlapDurationMs) / 1000.0)
            val requiredStopSec = if (hasSwapTail) max(rSec, sSec + 0.20) else rSec
            val outStopSec = geometry?.out?.stopAtMixSec ?: when {
                catalogDrop -> max(baseOutStop, sSec + 2 * barSec)
                hasActiveOutTail -> max(baseOutStop, rSec + min(2.0 * beatSec, 1.5))
                else -> baseOutStop
            }
            if (geometry != null && outStopSec < requiredStopSec - 1e-9) {
                refusal = MixOutcome.Refused(RefusalReason.HANDOFF_RENDER_BUDGET, "frozen_out_stop_cannot_cover_recipe_tail")
            }
            ctx = AnchorContext(
                rSec = rSec,
                sSec = sSec,
                aSec = aSec,
                barSec = barSec,
                beatSec = beatSec,
                outStopSec = outStopSec,
                vocalEntrySec = vocalEntrySec,
                fadeStartSec = fadeStartSec,
            )
        }

        fun orderedLanes(): List<EnvelopeLane> = lanes.values.toList()

        fun applyCatalogDropEcho() {
            val strike = ctx.sSec
            if (strike <= 0.0 || ctx.outStopSec < strike + ctx.beatSec) return
            fxParams = fxParams.copy(echo = EchoFxParams(enabled = true, delayBeats = .875,
                delaySec = .875 * ctx.beatSec, feedback = .50f, wet = .35f, wetHpfHz = 300f))
            lanes[DeckTarget.OUT to EnvelopeKind.ECHO_SEND] = catalogDropSend(EnvelopeKind.ECHO_SEND)
        }

        private fun catalogDropSend(kind: EnvelopeKind): EnvelopeLane {
            val strike = ctx.sSec.coerceAtMost(ctx.outStopSec)
            val start = maxOf(0.0, strike - ctx.barSec)
            val peak = strike - minOf(ctx.beatSec / 2, (strike - start) / 3)
            val points = listOf(0.0 to 0f, start to 0f, peak to 1f, strike to 0f).toMap()
            return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
        }

        fun applyVc108Lanes(move: Vc108Choreography, rack: Vc108RackConfig, synthesizeFaders: Boolean, curves: ClubEngineCurves?) {
            val release = ctx.rSec
            if (synthesizeFaders || move.technique == DjTechnique.VELVET_BLEND || move.energyCompensationDb != 0.0) {
                val fadeStart = if (synthesizeFaders) ctx.aSec else 0.0
                for (deck in DeckTarget.entries) {
                    val times = (listOf(0.0) + (0..16).map { fadeStart + (release - fadeStart) * it / 16.0 }).distinct()
                    val values = times.map { time ->
                        val phase = ((time - fadeStart) / (release - fadeStart).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0) * PI / 2
                        val gain = if (deck == DeckTarget.OUT) cos(phase) else sin(phase)
                        val lift = 10.0.pow(move.energyCompensationDb * sin(phase * 2) / 20.0)
                        (gain * lift).toFloat()
                    }
                    lanes[deck to EnvelopeKind.GAIN] = EnvelopeLane(deck, EnvelopeKind.GAIN, times, values)
                }
            }
            for (deck in DeckTarget.entries) {
                if (curves != null) lanes.remove(deck to EnvelopeKind.STEM_OTHER)
                if (curves != null) lanes[deck to EnvelopeKind.GAIN] = curves.fader(deck)
                if (stems.any { it.deck == deck }) curves?.stemShuffle(deck)?.forEach { lane ->
                    lanes[deck to lane.kind] = lane
                }
                if (stems.any { it.deck == deck && it.stem == StemKind.DRUMS }) curves?.drumTrade(deck)?.let { lane ->
                    lanes[deck to lane.kind] = lane
                }
                if (move.technique != DjTechnique.ACAPELLA_RIDE) lanes.remove(deck to EnvelopeKind.STEM_BASS)
                if (deck == DeckTarget.OUT) curves?.vocalRideBacking()?.forEach { lane ->
                    lanes[deck to lane.kind] = lane
                }
                lanes.remove(deck to EnvelopeKind.LOW_DB)
                if (curves == null && move.melodySwap && deck == DeckTarget.OUT && stems.any { it.deck == deck && it.stem == StemKind.OTHER }) {
                    val end = (move.approachSeconds + .020).coerceAtMost(release)
                    lanes[deck to EnvelopeKind.STEM_OTHER] = EnvelopeLane(deck, EnvelopeKind.STEM_OTHER,
                        listOf(0.0, end), listOf(1f, 0f))
                }
                if (curves == null && move.bassSwap && release > .004) {
                    val center = ctx.sSec.coerceIn(.001, release - .001)
                    val edge = minOf(.025, center / 2, (release - center) / 2)
                    val times = listOf(0.0, center - edge, center + edge, release)
                    val db = if (deck == DeckTarget.OUT) listOf(0f, 0f, -32f, -32f) else listOf(-32f, -32f, 0f, 0f)
                    lanes[deck to EnvelopeKind.LOW_DB] = EnvelopeLane(deck, EnvelopeKind.LOW_DB, times, db)
                }
            }
            curves?.grooveBacking()?.forEach { lane -> lanes[lane.deck to lane.kind] = lane }
            if (StemKind.entries.all { kind -> stems.any { it.deck == DeckTarget.IN && it.stem == kind } }) {
                curves?.phraseDrumLead()?.forEach { lane -> lanes[lane.deck to lane.kind] = lane }
            }
            if (rack.outgoing.filterMode != Vc108FilterMode.BYPASS) {
                for (deck in DeckTarget.entries) for (kind in listOf(EnvelopeKind.HIGH_PASS_HZ, EnvelopeKind.LOW_PASS_HZ,
                    EnvelopeKind.FILTER_KNOB, EnvelopeKind.FILTER_RES)) lanes.remove(deck to kind)
            }
            val handover = geometry?.handoverMixSec ?: release
            for (deck in DeckTarget.entries) curves?.filterLane(deck, handover)?.let { lane ->
                lanes[deck to lane.kind] = lane
            }
            if (curves != null) {
                val creative = curves.creativeFxParams()
                fxParams = fxParams.copy(flanger = creative.flanger, phaser = creative.phaser,
                    pump = creative.pump, gate = creative.gate)
                curves.creativeFxLanes().forEach { lane -> lanes[lane.deck to lane.kind] = lane }
            }
            curves?.incomingLandingSend(handover)?.let { lane -> lanes[lane.deck to lane.kind] = lane }
            if (rack.vocalReleaseEndFrame != null) lanes.remove(DeckTarget.OUT to EnvelopeKind.STEM_VOCALS)
            if (rack.vocalReleaseEndFrame == null && move.outgoingVocalMuteMs != null &&
                stems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
            ) {
                val end = (move.outgoingVocalMuteMs / 1000.0).coerceIn(.025, release)
                lanes[DeckTarget.OUT to EnvelopeKind.STEM_VOCALS] = EnvelopeLane(DeckTarget.OUT, EnvelopeKind.STEM_VOCALS,
                    listOf(0.0, end - .020, end), listOf(1f, 1f, 0f))
            }
            if (move.incomingVocalDelayMs > 0 && stems.any { it.deck == DeckTarget.IN && it.stem == StemKind.VOCALS }) {
                val rise = minOf(ctx.beatSec * .5, .25, handover)
                val start = (move.incomingVocalDelayMs / 1000.0 + (move.tempoGlide?.settleSeconds ?: 0.0))
                    .coerceIn(0.0, handover - rise)
                val points = (listOf(0.0 to 0f) + (0..16).map { step ->
                    val phase = step / 16.0
                    minOf(handover, start + rise * phase) to (phase * phase * (3 - 2 * phase)).toFloat()
                }).toMap().toList()
                lanes[DeckTarget.IN to EnvelopeKind.STEM_VOCALS] = EnvelopeLane(DeckTarget.IN, EnvelopeKind.STEM_VOCALS,
                    points.map { it.first }, points.map { it.second })
            }
            // A vocal-clashing craft tease with B's vocal stem prepared softly ducks it under A and
            // opens it onto the strike. An explicit incoming vocal delay lane already owns this stem.
            if (move.craft?.mask?.vocalClash == true && plan.recipeParams["phraseDrumLead"] != 1.0 &&
                move.incomingVocalDelayMs <= 0 && stems.any { it.deck == DeckTarget.IN && it.stem == StemKind.VOCALS }
            ) {
                val strike = (curves?.strike ?: ctx.sSec).coerceIn(0.0, handover)
                val duck = CRAFT_VOCAL_DUCK_GAIN
                val points = ArrayList<Pair<Double, Float>>()
                if (strike > 1e-6) {
                    points += 0.0 to duck
                    for (step in 1..16) {
                        val u = step / 16.0
                        val time = strike * u
                        if (time <= points.last().first + 1e-7) continue
                        val value = if (step == 16) 1f else duck + (1f - duck) * (u * u * (3 - 2 * u)).toFloat()
                        points += time to value
                    }
                } else {
                    points += 0.0 to 1f
                }
                if (handover > points.last().first + 1e-7) points += handover to 1f
                lanes[DeckTarget.IN to EnvelopeKind.STEM_VOCALS] = EnvelopeLane(DeckTarget.IN, EnvelopeKind.STEM_VOCALS,
                    points.map { it.first }, points.map { it.second })
            }
            if (rack.outgoing.echoReturn > 0 || rack.outgoing.hallReturn > 0) {
                val stop = minOf(ctx.outStopSec, maxOf(release,
                    rack.vocalReleaseEndFrame?.let { it.toDouble() / outRegion.sampleRateHz + .450 } ?: 0.0))
                for (kind in listOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND)) {
                    val enabled = if (kind == EnvelopeKind.ECHO_SEND) rack.outgoing.echoReturn > 0 else rack.outgoing.hallReturn > 0
                    if (!enabled) continue
                    lanes[DeckTarget.OUT to kind] = if (curves != null && (curves.landingTail || curves.codaEnd != null || curves.naturalFadeOut)) curves.landingSend(kind) else if (catalogDrop) {
                        catalogDropSend(kind)
                    } else {
                        val start = if (synthesizeFaders) (ctx.sSec - ctx.beatSec * .5).coerceIn(0.0, stop * .7) else 0.0
                        val dubFreeze = move.technique == DjTechnique.DUB_ECHO_FREEZE
                        val rampEnd = minOf(start + if (dubFreeze) .080 else .025, stop * .75)
                        val peak = if (dubFreeze) minOf((rampEnd - start) / .080, stop * .2 / .050, 1.0).toFloat() else 1f
                        val points = listOf(0.0 to 0f, start to 0f, rampEnd to peak, stop * .8 to peak, stop to 0f)
                            .distinctBy { it.first }
                        EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
                    }
                }
            }
            // 8C: degraded stem decks stay dry and unmasked by the ERB vocal unmasker.
            if (droppedStemDecks.isNotEmpty()) {
                val iterator = lanes.entries.iterator()
                while (iterator.hasNext()) {
                    val key = iterator.next().key
                    if (key.first in droppedStemDecks && key.second.isStem) iterator.remove()
                }
            }
        }

        fun apply(step: RecipeStepV2) {
            if (refusal != null) return
            when (step) {
                is RecipeStepV2.EnableIsolator -> {
                    fxParams = fxParams.copy(isolate = true)
                }
                is RecipeStepV2.LaneCurve -> applyLaneCurve(step)
                is RecipeStepV2.SwapLows -> applySwapLows(step)
                is RecipeStepV2.ConfigureFx -> applyConfigureFx(step)
            }
        }

        private fun applyLaneCurve(step: RecipeStepV2.LaneCurve) {
            if (step.kind.isStem) {
                if (step.deck in droppedStemDecks) return
                val stemKind = ChoreoGuard.stemKindFor(step.kind) ?: return
                if (useNoStemVariant || stems.none { it.deck == step.deck && it.stem == stemKind }) {
                    if (allowPartialStemLanes && !useNoStemVariant) {
                        return
                    }
                    if (geometry != null) refusal = MixOutcome.Refused(
                        RefusalReason.STEM_DUCK_UNAVAILABLE, "stem_lane_unavailable:${step.deck}/$stemKind",
                    )
                    return
                }
            }
            val lane = buildLane(
                deck = step.deck,
                kind = step.kind,
                shape = step.shape,
                waypoints = step.points,
                steps = step.steps,
                holdNeutralAtStart = step.holdNeutralAtStart,
                ensureNeutralAtReleaseForIn = step.ensureNeutralAtReleaseForIn,
                scaleDepth = (.60 + .40 * energyFraction(plan.mixEnergy)).toFloat(),
            ) ?: return
            lanes[step.deck to step.kind] = lane
            maybeAttachSweepMetadata(step.deck, step.kind, lane)
        }

        private fun maybeAttachSweepMetadata(deck: DeckTarget, kind: EnvelopeKind, lane: EnvelopeLane) {
            // A lane is already executable automation, never a second inferred native sweep.
            if (geometry != null) return
            val isHp = when (kind) {
                EnvelopeKind.HIGH_PASS_HZ, EnvelopeKind.FILTER_KNOB -> true
                EnvelopeKind.LOW_PASS_HZ -> false
                else -> return
            }
            val existing = if (deck == DeckTarget.OUT) fxParams.sweep else fxParams.incomingSweep
            val updated = (existing ?: SweepFxParams(deck = deck)).copy(
                enabled = true,
                deck = deck,
                isHighPass = isHp,
                startHz = lane.values.first(),
                endHz = lane.values.last(),
                exponential = lane.exponential,
            )
            fxParams = if (deck == DeckTarget.OUT) {
                fxParams.copy(sweep = updated)
            } else {
                fxParams.copy(incomingSweep = updated)
            }
        }

        private fun applySwapLows(step: RecipeStepV2.SwapLows) {
            val center = ctx.resolve(step.at, DeckTarget.OUT, maxOverride = ctx.rSec)
            val halfW = (step.widthBeats * ctx.beatSec * 0.5).coerceAtLeast(0.005)
            var tEnd = min(ctx.rSec, center + halfW)
            var tStart = max(0.0, tEnd - 2.0 * halfW)
            if (ctx.rSec > 0.02 && tStart < 0.001) {
                tStart = 0.001
                tEnd = min(ctx.rSec, max(tEnd, tStart + 0.005))
            }
            val hasOutBass = stems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.BASS }
            val hasInBass = stems.any { it.deck == DeckTarget.IN && it.stem == StemKind.BASS }
            if (step.useBassStems && !useNoStemVariant && hasOutBass && hasInBass) {
                val inBefore = dbToLinear(step.inLowBeforeDb).coerceIn(0f, 1f)
                val outAfter = if (step.outLowAfterDb <= -23f) 0f else dbToLinear(step.outLowAfterDb).coerceIn(0f, 1f)
                lanes[DeckTarget.OUT to EnvelopeKind.STEM_BASS] = EnvelopeLane(
                    deck = DeckTarget.OUT,
                    kind = EnvelopeKind.STEM_BASS,
                    timesSec = listOf(0.0, tStart, tEnd),
                    values = listOf(1f, 1f, outAfter),
                )
                lanes[DeckTarget.IN to EnvelopeKind.STEM_BASS] = EnvelopeLane(
                    deck = DeckTarget.IN,
                    kind = EnvelopeKind.STEM_BASS,
                    timesSec = listOf(0.0, tStart, tEnd),
                    values = listOf(inBefore, inBefore, 1f),
                )
            } else {
                lanes[DeckTarget.OUT to EnvelopeKind.LOW_DB] = EnvelopeLane(
                    deck = DeckTarget.OUT,
                    kind = EnvelopeKind.LOW_DB,
                    timesSec = listOf(0.0, tStart, tEnd),
                    values = listOf(0f, 0f, step.outLowAfterDb),
                )
                lanes[DeckTarget.IN to EnvelopeKind.LOW_DB] = EnvelopeLane(
                    deck = DeckTarget.IN,
                    kind = EnvelopeKind.LOW_DB,
                    timesSec = listOf(0.0, tStart, tEnd),
                    values = listOf(step.inLowBeforeDb, step.inLowBeforeDb, 0f),
                )
            }
        }

        private fun applyConfigureFx(step: RecipeStepV2.ConfigureFx) {
            val capMissing = step.requiredCap != null && step.requiredCap !in availableCapabilities
            if (capMissing && step.fallbackFx == null) return
            val activeFx = if (capMissing) step.fallbackFx!! else step.fx
            val rawCurve = if (capMissing) step.fallbackWetCurve ?: step.wetCurve else step.wetCurve
            val p = step.params
            val depth = (.60 + .40 * energyFraction(plan.mixEnergy)).toFloat()
            when (activeFx) {
                RecipeFxType.LOOP -> configureLoop(step, p)
                RecipeFxType.ROLL, RecipeFxType.LOOP_ROLL -> configureRoll(step, p)
                RecipeFxType.SWEEP -> configureSweep(step, p)
                RecipeFxType.SVF_Q -> configureSvfQ(step, p)
                RecipeFxType.ECHO -> configureEcho(step, p, depth, rawCurve)
                RecipeFxType.REVERB -> configureReverb(step, p, depth, rawCurve)
                RecipeFxType.FLANGER -> configureFlanger(step, p, depth, rawCurve)
                RecipeFxType.PHASER -> configurePhaser(step, p, depth, rawCurve)
                RecipeFxType.RISER -> configureRiser(step, p, depth, rawCurve)
                RecipeFxType.IMPACT -> configureImpact(step, p)
                RecipeFxType.BRAKE -> configureBrake(step, p, rawCurve)
                RecipeFxType.TAPE_STOP -> configureTapeStop(step, p, rawCurve)
                RecipeFxType.SPINBACK -> configureSpinback(step, p, rawCurve)
                RecipeFxType.GATE -> configureGate(step, p, depth, rawCurve)
                RecipeFxType.PUMP -> configurePump(step, p, depth, rawCurve)
            }
        }

        private fun configureLoop(step: RecipeStepV2.ConfigureFx, p: Map<String, Double>) {
            val bars = (p["bars"] ?: 4.0).toInt().coerceAtLeast(1)
            fxParams = fxParams.copy(
                loop = LoopFxParams(
                    enabled = true,
                    bars = bars,
                    seamCrossfadeMs = p["seamCrossfadeMs"] ?: 8.0,
                    holdPhrases = (p["holdPhrases"] ?: 0.0).toInt().coerceAtLeast(0),
                ),
            )
            if (geometry != null) {
                val deck = if (step.deck == DeckTarget.OUT) geometry.out else geometry.inbound
                if (deck.loopEndFrame <= deck.loopStartFrame) {
                    refusal = MixOutcome.Refused(RefusalReason.HANDOFF_INVALID_GEOMETRY, "frozen_loop_required_${step.deck}")
                }
                return
            }
            if (step.deck == DeckTarget.OUT &&
                (plan.geometry == TransitionGeometry.LOOP || outRegion.endMs > outRegion.startMs)
            ) {
                val loopBarsMs = bars.toLong() * plan.barDurationMs
                val startMs = (plan.frozenExitMs - loopBarsMs).coerceAtLeast(outRegion.startMs)
                val endMs = if (startMs < plan.frozenExitMs) {
                    plan.frozenExitMs
                } else {
                    (plan.frozenExitMs + loopBarsMs).coerceAtMost(outRegion.endMs)
                }
                if (endMs > startMs) {
                    loopBounds = LoopBounds(
                        outLoopStartMs = startMs,
                        outLoopEndMs = endMs,
                        outReleaseAtMixMs = plan.overlapDurationMs,
                    )
                }
            }
        }

        private fun configureRoll(step: RecipeStepV2.ConfigureFx, p: Map<String, Double>) {
            val startSec = step.startTime?.let { ctx.resolve(it, step.deck) }
                ?: max(0.0, ctx.sSec - 2.0 * ctx.barSec)
            val endSec = step.endTime?.let { ctx.resolve(it, step.deck) } ?: ctx.sSec
            fxParams = fxParams.copy(
                roll = RollFxParams(
                    enabled = true,
                    deck = step.deck,
                    startMixSec = startSec,
                    releaseMixSec = max(startSec, endSec),
                    beatSec = ctx.beatSec,
                    totalBeats = p["totalBeats"] ?: max(1.0, (endSec - startSec) / ctx.beatSec),
                    hpfStartHz = (p["hpfStartHz"] ?: 200.0).toFloat(),
                    hpfEndHz = (p["hpfEndHz"] ?: 2000.0).toFloat(),
                    boostDb = (p["boostDb"] ?: 2.0).toFloat(),
                    stopOnDownbeat = (p["stopOnDownbeat"] ?: 1.0) >= 0.5,
                ),
            )
        }

        private fun configureSweep(step: RecipeStepV2.ConfigureFx, p: Map<String, Double>) {
            val base = if (step.deck == DeckTarget.OUT) fxParams.sweep else fxParams.incomingSweep
            val isHp = !step.flag
            val end = step.endTime?.let { ctx.resolve(it, step.deck) } ?: ctx.sSec
            val start = step.startTime?.let { ctx.resolve(it, step.deck) }
                ?: max(0.0, end - (p["bars"] ?: 8.0) * ctx.barSec)
            if (geometry != null && end <= start) {
                refusal = MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "sweep_interval_empty")
                return
            }
            val updated = (base ?: SweepFxParams(deck = step.deck)).copy(
                enabled = true,
                deck = step.deck,
                isHighPass = isHp,
                startHz = (p["startHz"] ?: if (isHp) 20.0 else 20000.0).toFloat(),
                endHz = (p["endHz"] ?: if (isHp) 1500.0 else 300.0).toFloat(),
                qStart = (p["qStart"] ?: 0.707).toFloat(),
                qEnd = (p["qEnd"] ?: 1.2).toFloat(),
                bars = (p["bars"] ?: 8.0).toInt().coerceAtLeast(1),
                startMixSec = if (geometry != null) start else null,
                endMixSec = if (geometry != null) end else null,
            )
            fxParams = if (step.deck == DeckTarget.OUT) {
                fxParams.copy(sweep = updated)
            } else {
                fxParams.copy(incomingSweep = updated)
            }
        }

        private fun configureSvfQ(step: RecipeStepV2.ConfigureFx, p: Map<String, Double>) {
            val qVal = (p["q"] ?: 0.9).toFloat()
            fxParams = if (step.deck == DeckTarget.OUT) {
                fxParams.copy(outSvfQ = qVal)
            } else {
                fxParams.copy(inSvfQ = qVal)
            }
        }

        private fun configureEcho(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            val echoMove = plan.recipeId.equals("S4", ignoreCase = true) ||
                plan.choreography?.technique == DjTechnique.DUB_ECHO_FREEZE
            val rawFeedback = legacyClamp((p["feedback"] ?: 0.60).toFloat(), 0f, 0.95f)
            val rawLpf = (p["wetLpfHz"] ?: 6000.0).toFloat()
            fxParams = fxParams.copy(
                echo = EchoFxParams(
                    enabled = true,
                    deck = step.deck,
                    delayBeats = p["delayBeats"] ?: 0.5,
                    delaySec = if (geometry != null && (p["delaySec"] ?: 0.0) == 0.0) {
                        (p["delayBeats"] ?: 0.5) * ctx.beatSec
                    } else p["delaySec"] ?: 0.0,
                    feedback = if (echoMove) minOf(rawFeedback, ForbiddenFxGuard.ECHO_MAX_FEEDBACK) else rawFeedback,
                    wet = legacyClamp(((p["wet"] ?: 0.55) * depth).toFloat(), 0f, 1.2f),
                    wetHpfHz = (p["wetHpfHz"] ?: 250.0).toFloat(),
                    wetLpfHz = if (echoMove) minOf(rawLpf, ForbiddenFxGuard.ECHO_MAX_LOW_PASS_HZ) else rawLpf,
                    pingPong = (p["pingPong"] ?: if (step.flag) 1.0 else 0.0) >= 0.5,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.ECHO_SEND, rawCurve, depth)
        }

        private fun configureReverb(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            fxParams = fxParams.copy(
                reverb = ReverbFxParams(
                    enabled = true,
                    deck = step.deck,
                    roomSize = (p["roomSize"] ?: 2.2).toFloat(),
                    damping = (p["damping"] ?: 0.55).toFloat(),
                    wet = legacyClamp(((p["wet"] ?: 0.35) * depth).toFloat(), 0f, 1.2f),
                ),
            )
            addWetLane(step.deck, EnvelopeKind.REVERB_SEND, rawCurve, depth)
        }

        private fun configureFlanger(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            fxParams = fxParams.copy(
                flanger = FlangerFxParams(
                    enabled = true,
                    deck = step.deck,
                    lfoCyclesPerBars = p["lfoCyclesPerBars"] ?: 2.0,
                    lfoHz = if (geometry != null && (p["lfoHz"] ?: 0.0) == 0.0) {
                        1.0 / ((p["lfoCyclesPerBars"] ?: 2.0) * ctx.barSec)
                    } else p["lfoHz"] ?: 0.0,
                    depthSec = p["depthSec"] ?: 0.003,
                    feedback = legacyClamp((p["feedback"] ?: 0.64).toFloat(), 0f, 0.95f),
                    wetPeak = legacyClamp(((p["wetPeak"] ?: 0.60) * depth).toFloat(), 0f, 1.2f),
                    stereoOffsetDeg = (p["stereoOffsetDeg"] ?: 90.0).toFloat(),
                ),
            )
            addWetLane(step.deck, EnvelopeKind.FLANGER_WET, rawCurve, depth)
        }

        private fun configurePhaser(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            fxParams = fxParams.copy(
                phaser = PhaserFxParams(
                    enabled = true,
                    deck = step.deck,
                    stages = (p["stages"] ?: 6.0).toInt().coerceIn(2, 12),
                    rateBeats = p["rateBeats"] ?: 4.0,
                    depth = legacyClamp(((p["depth"] ?: 0.70) * depth).toFloat(), 0f, 1.0f),
                    feedback = legacyClamp((p["feedback"] ?: 0.60).toFloat(), 0f, 0.95f),
                    wetPeak = legacyClamp(((p["wetPeak"] ?: 0.70) * depth).toFloat(), 0f, 1.2f),
                    stereoOffsetDeg = (p["stereoOffsetDeg"] ?: 90.0).toFloat(),
                ),
            )
            addWetLane(step.deck, EnvelopeKind.PHASER_WET, rawCurve, depth)
        }

        private fun configureRiser(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            fxParams = fxParams.copy(
                riser = RiserFxParams(
                    enabled = true,
                    deck = step.deck,
                    beatSec = ctx.beatSec,
                    lengthBeats = p["lengthBeats"] ?: 16.0,
                    noiseSweepStartHz = (p["noiseSweepStartHz"] ?: 300.0).toFloat(),
                    noiseSweepEndHz = (p["noiseSweepEndHz"] ?: 8000.0).toFloat(),
                    noiseLevelPeak = legacyClamp(((p["noiseLevelPeak"] ?: 0.70) * depth).toFloat(), 0f, 1.4f),
                    uplifterOctaves = (p["uplifterOctaves"] ?: 1.0).toFloat(),
                    includeSnareRoll = (p["includeSnareRoll"] ?: 0.0) >= 0.5,
                    reverseReverbTailBeats = p["reverseReverbTailBeats"] ?: 1.0,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.RISER_LEVEL, rawCurve, depth)
        }

        private fun configureImpact(step: RecipeStepV2.ConfigureFx, p: Map<String, Double>) {
            val trigSec = step.startTime?.let { ctx.resolve(it, step.deck) } ?: ctx.sSec
            fxParams = fxParams.copy(
                impact = ImpactFxParams(
                    enabled = true,
                    deck = step.deck,
                    triggerMixSec = trigSec,
                    peakDbfs = (p["peakDbfs"] ?: -6.0).toFloat(),
                    lowThumpHz = (p["lowThumpHz"] ?: 55.0).toFloat(),
                    noiseBurstMs = p["noiseBurstMs"] ?: 180.0,
                ),
            )
        }

        private fun configureBrake(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            rawCurve: List<WaypointV2>?,
        ) {
            val startSec = step.startTime?.let { ctx.resolve(it, step.deck) }
                ?: max(0.0, ctx.sSec - 1.5 * ctx.beatSec)
            val endSec = step.endTime?.let { ctx.resolve(it, step.deck) } ?: ctx.sSec
            fxParams = fxParams.copy(
                brake = BrakeFxParams(
                    enabled = true,
                    deck = step.deck,
                    startMixSec = startSec,
                    lengthSec = if (geometry != null) endSec - startSec else max(0.05, endSec - startSec),
                    endRate = (p["endRate"] ?: 0.05).toFloat(),
                    lpfStartHz = (p["lpfStartHz"] ?: 18000.0).toFloat(),
                    lpfEndHz = (p["lpfEndHz"] ?: 800.0).toFloat(),
                    endFadeMs = p["endFadeMs"] ?: 10.0,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.BRAKE, rawCurve, scaleDepth = 1f)
        }

        private fun configureTapeStop(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            rawCurve: List<WaypointV2>?,
        ) {
            val startSec = step.startTime?.let { ctx.resolve(it, step.deck) }
                ?: max(0.0, ctx.sSec - 2.0 * ctx.beatSec)
            val endSec = step.endTime?.let { ctx.resolve(it, step.deck) } ?: ctx.sSec
            fxParams = fxParams.copy(
                tapeStop = TapeStopFxParams(
                    enabled = true,
                    deck = step.deck,
                    startMixSec = startSec,
                    lengthSec = if (geometry != null) endSec - startSec else max(0.05, endSec - startSec),
                    wowDepth = (p["wowDepth"] ?: 0.03).toFloat(),
                    wowRateHz = (p["wowRateHz"] ?: 5.0).toFloat(),
                    lpfStartHz = (p["lpfStartHz"] ?: 18000.0).toFloat(),
                    lpfEndHz = (p["lpfEndHz"] ?: 600.0).toFloat(),
                    endFadeMs = p["endFadeMs"] ?: 10.0,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.BRAKE, rawCurve, scaleDepth = 1f)
        }

        private fun configureSpinback(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            rawCurve: List<WaypointV2>?,
        ) {
            val startSec = step.startTime?.let { ctx.resolve(it, step.deck) }
                ?: max(0.0, ctx.sSec - 1.5 * ctx.beatSec)
            val endSec = step.endTime?.let { ctx.resolve(it, step.deck) }
                ?: max(startSec + 0.05, ctx.sSec - ctx.beatSec)
            val silenceGapBeats = p["silenceGapBeats"] ?: 1.0
            // Authoritative frozen OUT-bar clock: compiled once, no live bpm recomputation.
            val silenceGapSec = silenceGapBeats * ctx.beatSec
            fxParams = fxParams.copy(
                spinback = SpinbackFxParams(
                    enabled = true,
                    deck = step.deck,
                    startMixSec = startSec,
                    lengthSec = if (geometry != null) endSec - startSec else max(0.05, endSec - startSec),
                    peakReverseSpeed = p["peakReverseSpeed"] ?: 3.0,
                    silenceGapBeats = silenceGapBeats,
                    silenceGapSec = silenceGapSec,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.BRAKE, rawCurve, scaleDepth = 1f)
        }

        private fun configureGate(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            fxParams = fxParams.copy(
                gate = GateFxParams(
                    enabled = true,
                    deck = step.deck,
                    beatSec = ctx.beatSec,
                    divisionStepsPerBeat = (p["divisionStepsPerBeat"] ?: 4.0).toFloat(),
                    swing = (p["swing"] ?: 0.0).toFloat(),
                    isStutter = (p["isStutter"] ?: if (step.flag) 1.0 else 0.0) >= 0.5,
                    depthPeak = legacyClamp(((p["depthPeak"] ?: 1.0) * depth).toFloat(), 0f, 1.0f),
                    rampBars = p["rampBars"] ?: 2.0,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.GATE_DEPTH, rawCurve, depth)
        }

        private fun configurePump(
            step: RecipeStepV2.ConfigureFx,
            p: Map<String, Double>,
            depth: Float,
            rawCurve: List<WaypointV2>?,
        ) {
            fxParams = fxParams.copy(
                pump = PumpFxParams(
                    enabled = true,
                    deck = step.deck,
                    beatSec = ctx.beatSec,
                    fullBand = (p["fullBand"] ?: if (step.flag) 1.0 else 0.0) >= 0.5,
                ),
            )
            addWetLane(step.deck, EnvelopeKind.PUMP_DEPTH, rawCurve, depth)
        }

        private fun addWetLane(
            deck: DeckTarget,
            kind: EnvelopeKind,
            rawCurve: List<WaypointV2>?,
            scaleDepth: Float,
        ) {
            if (rawCurve.isNullOrEmpty()) return
            val lane = buildLane(
                deck = deck,
                kind = kind,
                shape = CurveShapeV2.LINEAR,
                waypoints = rawCurve,
                steps = 12,
                holdNeutralAtStart = (deck == DeckTarget.OUT),
                ensureNeutralAtReleaseForIn = (deck == DeckTarget.IN),
                scaleDepth = scaleDepth,
            ) ?: return
            lanes[deck to kind] = lane
        }

        private fun buildLane(
            deck: DeckTarget,
            kind: EnvelopeKind,
            shape: CurveShapeV2,
            waypoints: List<WaypointV2>,
            steps: Int,
            holdNeutralAtStart: Boolean,
            ensureNeutralAtReleaseForIn: Boolean,
            scaleDepth: Float,
        ): EnvelopeLane? {
            if (waypoints.isEmpty()) return null
            val maxTime = if (deck == DeckTarget.IN || kind == EnvelopeKind.GAIN) ctx.rSec else ctx.outStopSec
            val resolved = ArrayList<Pair<Double, Float>>(waypoints.size + 3)
            for (wp in waypoints) {
                val valScaled = if (wp.scaleByFxDepth) {
                    wp.depthBase + scaleDepth * (wp.value - wp.depthBase)
                } else {
                    wp.value
                }
                val t = ctx.resolve(wp.time, deck, maxOverride = maxTime)
                resolved += (t to valScaled)
            }

            if (holdNeutralAtStart && resolved.first().first > 0.002) {
                val holdVal = if (deck == DeckTarget.IN && kind == EnvelopeKind.GAIN) 0f else kind.neutralValue
                resolved.add(0, 0.0 to holdVal)
            } else if (deck == DeckTarget.IN && kind == EnvelopeKind.GAIN && resolved.first().first > 0.002) {
                resolved.add(0, 0.0 to 0f)
            } else if (deck == DeckTarget.OUT && kind == EnvelopeKind.GAIN &&
                resolved.first().first <= 0.002 && !ChoreoGuard.isNeutral(EnvelopeKind.GAIN, resolved.first().second)
            ) {
                if (geometry != null) {
                    refusal = MixOutcome.Refused(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, "out_gain_splice_non_neutral")
                    return null
                }
                resolved[0] = 0.0 to 1f
            }

            if (deck == DeckTarget.IN && ensureNeutralAtReleaseForIn &&
                !ChoreoGuard.isNeutral(kind, resolved.last().second)
            ) {
                resolved += (ctx.rSec to kind.neutralValue)
            }

            val normalized = normalizeStrictTimes(resolved, minTime = 0.0, maxTime = maxTime)
            if (normalized.isEmpty()) return null
            val minEdgeSeconds = when {
                kind.isStem -> ctx.beatSec
                catalogDrop && deck == DeckTarget.OUT && kind in setOf(EnvelopeKind.GAIN, EnvelopeKind.LOW_DB) -> ctx.beatSec / 4
                kind in setOf(EnvelopeKind.ECHO_SEND, EnvelopeKind.REVERB_SEND,
                    EnvelopeKind.FLANGER_WET, EnvelopeKind.PHASER_WET, EnvelopeKind.RISER_LEVEL) -> ctx.beatSec * .5
                else -> 0.0
            }
            val dropAttack = catalogDrop && deck == DeckTarget.IN && kind == EnvelopeKind.GAIN &&
                normalized.last().second == 1f && abs(normalized.last().first - ctx.sSec) < .030
            val widened = if (dropAttack && ctx.sSec < maxTime) {
                listOf(0.0 to 0f, ctx.sSec to 0f, minOf(ctx.sSec + .025, maxTime) to 1f).distinctBy { it.first }
            } else widenRecipeEdges(normalized, minEdgeSeconds, maxTime, kind.isStem)
            val expanded = expandShape(widened, shape, steps)
            val preroll = geometry?.out?.prerollSec ?: PREROLL_SEC
            val withPreroll = if (deck == DeckTarget.OUT && kind == EnvelopeKind.GAIN && preroll > 0.0) {
                val head = expanded.first()
                if (head.first > 0.0) {
                    listOf(-preroll to 0f, 0.0 to 1f) + expanded
                } else {
                    listOf(-preroll to 0f, 0.0 to 1f) + expanded.drop(1)
                }
            } else {
                expanded
            }
            val strictFinal = normalizeStrictTimes(
                withPreroll,
                minTime = if (deck == DeckTarget.OUT && kind == EnvelopeKind.GAIN) -preroll else 0.0,
                maxTime = maxTime,
            )
            return EnvelopeLane(
                deck = deck,
                kind = kind,
                timesSec = strictFinal.map { it.first },
                values = strictFinal.map { it.second },
                exponential = shape == CurveShapeV2.EXPONENTIAL || kind.defaultExponential,
            )
        }

        private fun widenRecipeEdges(
            points: List<Pair<Double, Float>>, width: Double, horizon: Double, centered: Boolean,
        ): List<Pair<Double, Float>> {
            if (width <= 0.0 || points.size < 2) return points
            val result = points.toMutableList()
            for (index in 1..result.lastIndex) {
                val (start, from) = result[index - 1]
                val (end, to) = result[index]
                val missing = width - (end - start)
                if (missing <= 0.0 || end - start >= width * .60 || abs(from - to) < .01f) continue
                val before = result.getOrNull(index - 2)
                val after = result.getOrNull(index + 1)
                val earliest = when {
                    before == null -> 0.0
                    before.second == from || start - before.first > width -> before.first + .001
                    else -> start
                }
                val latest = when {
                    after == null -> horizon
                    after.second == to || after.first - end > width -> after.first - .001
                    else -> end
                }
                val allowedBefore = (start - earliest).coerceAtLeast(0.0)
                val allowedAfter = (latest - end).coerceAtLeast(0.0)
                val earlier = minOf(allowedBefore, if (centered) maxOf(missing / 2, missing - allowedAfter) else missing)
                result[index - 1] = (start - earlier) to from
                result[index] = (end + minOf(missing - earlier, allowedAfter)) to to
            }
            return result
        }

        private fun normalizeStrictTimes(
            raw: List<Pair<Double, Float>>,
            minTime: Double,
            maxTime: Double,
        ): List<Pair<Double, Float>> {
            if (raw.isEmpty()) return emptyList()
            val n = raw.size
            val ts = DoubleArray(n) { raw[it].first.coerceIn(minTime, maxTime) }
            val vs = FloatArray(n) { raw[it].second }
            for (i in 1 until n) {
                if (ts[i] < ts[i - 1]) ts[i] = ts[i - 1]
            }
            val coalesced = ArrayList<Pair<Double, Float>>(n)
            for (i in 0 until n) {
                val prev = coalesced.lastOrNull()
                if (prev != null && abs(ts[i] - prev.first) <= 1e-6 && abs(vs[i] - prev.second) <= 1e-6f) {
                    continue
                }
                coalesced += (ts[i] to vs[i])
            }
            if (coalesced.size <= 1) return coalesced
            val outT = DoubleArray(coalesced.size) { coalesced[it].first }
            val outV = FloatArray(coalesced.size) { coalesced[it].second }
            val eps = 0.001
            for (i in outT.lastIndex - 1 downTo 0) {
                if (outT[i] >= outT[i + 1] - 1e-6) {
                    outT[i] = max(minTime, outT[i + 1] - eps)
                }
            }
            for (i in 1 until outT.size) {
                if (outT[i] <= outT[i - 1] + 1e-6) {
                    outT[i] = min(maxTime, outT[i - 1] + eps)
                }
            }
            val res = ArrayList<Pair<Double, Float>>(outT.size)
            for (i in outT.indices) {
                val prev = res.lastOrNull()
                if (prev == null || outT[i] > prev.first + 1e-9) {
                    res += (outT[i] to outV[i])
                } else if (i == outT.lastIndex && res.size >= 2) {
                    res[res.lastIndex] = prev.first to outV[i]
                }
            }
            return res
        }

        private fun expandShape(
            pts: List<Pair<Double, Float>>,
            shape: CurveShapeV2,
            steps: Int,
        ): List<Pair<Double, Float>> {
            if (shape != CurveShapeV2.EQUAL_POWER_RISE && shape != CurveShapeV2.EQUAL_POWER_FALL) {
                return pts
            }
            if (pts.size <= 1) return pts
            val nSteps = steps.coerceIn(2, 32)
            val out = ArrayList<Pair<Double, Float>>(pts.size * nSteps)
            out += pts.first()
            for (i in 1 until pts.size) {
                val (t0, v0) = pts[i - 1]
                val (t1, v1) = pts[i]
                val dt = t1 - t0
                if (dt <= 0.005 || abs(v1 - v0) <= 1e-4f) {
                    out += (t1 to v1)
                    continue
                }
                for (k in 1..nSteps) {
                    val u = k.toDouble() / nSteps.toDouble()
                    val t = t0 + dt * u
                    val w = if (shape == CurveShapeV2.EQUAL_POWER_RISE) {
                        sin(u * PI * 0.5)
                    } else {
                        1.0 - cos(u * PI * 0.5)
                    }
                    val v = v0 + (v1 - v0) * w.toFloat()
                    out += (t to v)
                }
            }
            return out
        }

        private fun legacyClamp(value: Float, lo: Float, hi: Float): Float =
            if (geometry == null) value.coerceIn(lo, hi) else value

        private fun dbToLinear(db: Float): Float =
            if (!db.isFinite() || db <= -48f) 0f else 10.0.pow(db / 20.0).toFloat()

        fun applyNativeGracefulReleaseLanes(grace: Vc105GracefulReleaseConfig, safeOutEndSec: Double) {
            val dryEnd = max(grace.vocalStartSec + grace.vocalDurationSec, grace.backingEndSec)
            val preroll = geometry?.out?.prerollSec ?: PREROLL_SEC
            val tailEnd = min(ctx.rSec, safeOutEndSec)
            val pts = ArrayList<Pair<Double, Float>>(12)
            if (preroll > 0.0) pts += (-preroll to 0f)
            pts += (0.0 to 1f)
            pts += (dryEnd to 1f)
            val steps = 6
            for (k in 1..steps) {
                val u = k.toDouble() / steps.toDouble()
                val t = dryEnd + (tailEnd - dryEnd) * u
                val v = (0.5 * (1.0 + cos(PI * u))).toFloat().coerceIn(0f, 1f)
                pts += (t to if (k == steps) 0f else v)
            }
            val strictGain = normalizeStrictTimes(
                pts,
                minTime = if (preroll > 0.0) -preroll else 0.0,
                maxTime = tailEnd,
            )
            if (strictGain.isNotEmpty()) {
                lanes[DeckTarget.OUT to EnvelopeKind.GAIN] = EnvelopeLane(
                    deck = DeckTarget.OUT,
                    kind = EnvelopeKind.GAIN,
                    timesSec = strictGain.map { it.first },
                    values = strictGain.map { it.second },
                    exponential = false,
                )
            }
            // OUT STEM_BASS is stripped for native GracefulRelease; ensure OUT LOW_DB swaps bass cleanly at swapSec.
            val halfW = (0.25 * ctx.beatSec).coerceAtLeast(0.005)
            var tEnd = min(ctx.rSec, ctx.sSec + halfW)
            var tStart = max(0.001, tEnd - 2.0 * halfW)
            if (tEnd <= tStart) tEnd = min(ctx.rSec, tStart + 0.005)
            if ((DeckTarget.OUT to EnvelopeKind.LOW_DB) !in lanes && tEnd > tStart) {
                lanes[DeckTarget.OUT to EnvelopeKind.LOW_DB] = EnvelopeLane(
                    deck = DeckTarget.OUT,
                    kind = EnvelopeKind.LOW_DB,
                    timesSec = listOf(0.0, tStart, tEnd),
                    values = listOf(0f, 0f, -14f),
                )
            }
            if ((DeckTarget.IN to EnvelopeKind.STEM_BASS) !in lanes &&
                (DeckTarget.IN to EnvelopeKind.LOW_DB) !in lanes &&
                tEnd > tStart
            ) {
                lanes[DeckTarget.IN to EnvelopeKind.LOW_DB] = EnvelopeLane(
                    deck = DeckTarget.IN,
                    kind = EnvelopeKind.LOW_DB,
                    timesSec = listOf(0.0, tStart, tEnd),
                    values = listOf(-14f, -14f, 0f),
                )
            }
        }

        fun applyGracefulOutgoingVocalRelease(outVocalReleaseSec: Double, hasRack: Boolean = false) {
            val outVocKey = DeckTarget.OUT to EnvelopeKind.STEM_VOCALS
            val vocLane = lanes[outVocKey]
            val hasOutVocStem = vocLane != null && stems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
            val holdEnd = min(outVocalReleaseSec, ctx.rSec - 0.25).coerceAtLeast(0.05)

            if (vocLane != null && hasOutVocStem) {
                val earlyDuck = vocLane.timesSec.indices.firstOrNull {
                    vocLane.timesSec[it] >= 0.0 && vocLane.values[it] < 0.85f
                }
                if (earlyDuck != null && vocLane.timesSec[earlyDuck] < outVocalReleaseSec - 0.02) {
                    val fadeEnd = min(ctx.rSec, max(holdEnd + 0.30, outVocalReleaseSec))
                    val pts = ArrayList<Pair<Double, Float>>(12)
                    pts += (0.0 to 1.0f)
                    pts += (holdEnd to 1.0f)
                    val steps = 8
                    for (k in 1..steps) {
                        val u = k.toDouble() / steps.toDouble()
                        val t = holdEnd + (fadeEnd - holdEnd) * u
                        val v = (0.5 * (1.0 + cos(PI * u))).toFloat().coerceIn(0f, 1f)
                        pts += (t to if (k == steps) 0f else v)
                    }
                    val strict = normalizeStrictTimes(pts, minTime = 0.0, maxTime = ctx.rSec)
                    if (strict.isNotEmpty()) {
                        lanes[outVocKey] = EnvelopeLane(
                            deck = DeckTarget.OUT,
                            kind = EnvelopeKind.STEM_VOCALS,
                            timesSec = strict.map { it.first },
                            values = strict.map { it.second },
                            exponential = false,
                        )
                    }
                }
            }

            val outGainKey = DeckTarget.OUT to EnvelopeKind.GAIN
            val outGain = lanes[outGainKey] ?: return
            val earlyGainDropIdx = outGain.timesSec.indices.firstOrNull {
                outGain.timesSec[it] >= 0.0 && outGain.values[it] <= 0.50f
            } ?: return
            val earlyGainDropT = outGain.timesSec[earlyGainDropIdx]
            val safeEndSec = maxCoveredOutGainSec()
            val targetReleaseSec = min(ctx.rSec, safeEndSec)
            if (earlyGainDropT >= min(outVocalReleaseSec, targetReleaseSec - 0.05)) return

            val preroll = geometry?.out?.prerollSec ?: PREROLL_SEC
            val duckStart = min(earlyGainDropT, ctx.sSec).coerceIn(0.04, max(0.04, targetReleaseSec - 0.30))
            val vocalHoldEnd = min(outVocalReleaseSec, targetReleaseSec - 0.25).coerceAtLeast(duckStart + 0.04)
            val kneeGain = if (hasRack) 1.0f else if (hasOutVocStem) 0.88f else 0.78f
            val pts = ArrayList<Pair<Double, Float>>(16)
            if (preroll > 0.0) pts += (-preroll to 0f)
            pts += (0.0 to 1f)
            pts += (duckStart to 1f)
            pts += (vocalHoldEnd to kneeGain)
            val tailSteps = 10
            for (k in 1..tailSteps) {
                val u = k.toDouble() / tailSteps.toDouble()
                val t = vocalHoldEnd + (targetReleaseSec - vocalHoldEnd) * u
                val v = (kneeGain * 0.5 * (1.0 + cos(PI * u))).toFloat().coerceIn(0f, 1f)
                pts += (t to if (k == tailSteps) 0f else v)
            }
            val strictGain = normalizeStrictTimes(
                pts,
                minTime = if (preroll > 0.0) -preroll else 0.0,
                maxTime = ctx.rSec,
            )
            if (strictGain.isNotEmpty()) {
                lanes[outGainKey] = EnvelopeLane(
                    deck = DeckTarget.OUT,
                    kind = EnvelopeKind.GAIN,
                    timesSec = strictGain.map { it.first },
                    values = strictGain.map { it.second },
                    exponential = false,
                )
            }

            // Smooth gentle backing/HPF glide so Song A backs out warm instead of slamming.
            val backingEnd = min(targetReleaseSec, max(vocalHoldEnd + 0.35, ctx.sSec + ctx.barSec))
            for (kind in listOf(EnvelopeKind.STEM_DRUMS, EnvelopeKind.STEM_OTHER)) {
                val stemKind = ChoreoGuard.stemKindFor(kind) ?: continue
                if (useNoStemVariant || stems.none { it.deck == DeckTarget.OUT && it.stem == stemKind }) continue
                val existing = lanes[DeckTarget.OUT to kind]
                if (existing != null && existing.timesSec.last() < backingEnd - 0.1) {
                    val stemPts = normalizeStrictTimes(
                        listOf(0.0 to 1f, duckStart to 1f, backingEnd to 0f),
                        minTime = 0.0,
                        maxTime = ctx.rSec,
                    )
                    if (stemPts.isNotEmpty()) {
                        lanes[DeckTarget.OUT to kind] = EnvelopeLane(
                            deck = DeckTarget.OUT,
                            kind = kind,
                            timesSec = stemPts.map { it.first },
                            values = stemPts.map { it.second },
                            exponential = false,
                        )
                    }
                }
            }
            if (!hasRack && (DeckTarget.OUT to EnvelopeKind.HIGH_PASS_HZ) !in lanes && duckStart < targetReleaseSec - 0.2) {
                val hpPts = normalizeStrictTimes(
                    listOf(0.0 to 20f, duckStart to 20f, targetReleaseSec to 220f),
                    minTime = 0.0,
                    maxTime = ctx.rSec,
                )
                if (hpPts.isNotEmpty()) {
                    lanes[DeckTarget.OUT to EnvelopeKind.HIGH_PASS_HZ] = EnvelopeLane(
                        deck = DeckTarget.OUT,
                        kind = EnvelopeKind.HIGH_PASS_HZ,
                        timesSec = hpPts.map { it.first },
                        values = hpPts.map { it.second },
                        exponential = true,
                    )
                }
            }
        }

        fun maxCoveredOutGainSec(): Double {
            val gOut = geometry?.out ?: return ctx.rSec
            if (gOut.loopEndFrame > gOut.loopStartFrame) return ctx.rSec
            val sr = outRegion.sampleRateHz.toDouble()
            val fs = gOut.knotFrames
            val ps = gOut.knotPositions
            if (fs.size < 2 || ps.size != fs.size) return ctx.rSec
            fun posAtFrame(frame: Double): Double {
                if (frame >= fs.last()) {
                    val dt = (fs.last() - fs[fs.lastIndex - 1]).coerceAtLeast(1.0)
                    val rate = ((ps.last() - ps[ps.lastIndex - 1]) / dt).coerceIn(0.85, 1.15)
                    return ps.last() + (frame - fs.last()) * rate
                }
                val i = fs.indexOfFirst { it >= frame }.coerceAtLeast(1)
                return ps[i - 1] + (ps[i] - ps[i - 1]) * (frame - fs[i - 1]) / (fs[i] - fs[i - 1])
            }
            if (posAtFrame(ctx.rSec * sr) <= gOut.frameCount + 1.0) return ctx.rSec
            var lo = 0.0
            var hi = ctx.rSec
            repeat(20) {
                val mid = 0.5 * (lo + hi)
                if (posAtFrame(mid * sr) <= gOut.frameCount + 1.0) lo = mid else hi = mid
            }
            return lo
        }
    }

    private fun buildVc105RackConfig(
        recipe: RecipeV2,
        plan: TransitionPlanV1,
        geometry: RenderGeometryV1,
        fxParams: ScriptFxParams,
        stems: List<StemRegionRef>,
        useNoStemVariant: Boolean,
        outVocalReleaseSec: Double?,
        safeOutEndSec: Double,
    ): Vc105RackConfig? {
        if (!recipe.enabled) return null
        // Preserve custom/test-injected legacy sweep/phaser/gate/roll/brake effects without conflict.
        val hasUnsupportedLegacyFx = fxParams.sweep?.enabled == true ||
            fxParams.incomingSweep?.enabled == true ||
            fxParams.phaser?.enabled == true ||
            fxParams.gate?.enabled == true ||
            fxParams.roll?.enabled == true ||
            fxParams.brake?.enabled == true ||
            fxParams.tapeStop?.enabled == true ||
            fxParams.spinback?.enabled == true
        if (hasUnsupportedLegacyFx) return null

        val id = recipe.id.uppercase()
        val profile = when (id) {
            "F_LOOP_CARRY", "C5" -> "loopCarry"
            "F1", "F8", "C7", "F11" -> "buildup"
            "C3", "F4", "C4" -> "vocalRide"
            "S4" -> "freezeExit"
            "C2", "C1", "F3", "F12", "S2" -> "grooveTrade"
            "S1", "S3", "S6", "S5" -> "velvetBlend"
            else -> return null
        }

        val beatSec = (plan.barDurationMs / 4000.0).coerceIn(0.2, 1.5)
        val endSec = (plan.overlapDurationMs / 1000.0).coerceIn(0.1, min(120.0, geometry.handoverMixSec))
        var swapSec = ((plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0).coerceIn(0.04, endSec)
        if ((profile == "buildup" || profile == "loopCarry") && outVocalReleaseSec != null && outVocalReleaseSec > swapSec) {
            swapSec = outVocalReleaseSec.coerceIn(0.04, endSec)
        }

        val beatmatched = recipe.requirements.requiresBeatMatch
        val outPitch = if (beatmatched) plan.outgoingPitchSemitones.toDouble().coerceIn(-2.0, 2.0) else 0.0
        val inPitch = if (beatmatched) plan.incomingPitchSemitones.toDouble().coerceIn(-2.0, 2.0) else 0.0
        val rootHz = camelotToRootHz(plan.incomingKeyCamelot, inPitch).coerceIn(55.0, 440.0)

        val gracefulRelease = buildGracefulReleaseConfig(
            profile = profile,
            geometry = geometry,
            plan = plan,
            stems = stems,
            useNoStemVariant = useNoStemVariant,
            outVocalReleaseSec = outVocalReleaseSec,
            beatSec = beatSec,
            swapSec = swapSec,
            endSec = endSec,
            safeOutEndSec = safeOutEndSec,
        )

        val (hallWet, echoWet, washWet, unmaskSub, unmaskVoc) = when (profile) {
            "freezeExit" -> RackTuning(hall = 0.38, echo = 0.54, wash = 0.0, sub = 0.65, voc = 0.65)
            "vocalRide" -> RackTuning(
                hall = if (gracefulRelease != null || id == "F4") 0.34 else 0.30,
                echo = if (gracefulRelease != null) 0.54 else if (id == "C4") 0.44 else 0.50,
                wash = 0.0,
                sub = 0.72,
                voc = 0.82,
            )
            "buildup" -> RackTuning(
                hall = 0.36,
                echo = if (id == "F11" || id == "C7") 0.34 else 0.50,
                wash = if (id == "C7") 0.18 else 0.26,
                sub = 0.80,
                voc = 0.68,
            )
            "loopCarry" -> RackTuning(
                hall = 0.28,
                echo = if (id == "F_LOOP_CARRY") 0.42 else 0.26,
                wash = 0.0,
                sub = 0.68,
                voc = 0.65,
            )
            "grooveTrade" -> RackTuning(
                hall = if (id == "S2") 0.22 else 0.28,
                echo = if (id in setOf("C1", "C2", "F3")) 0.44 else 0.20,
                wash = 0.0,
                sub = 0.78,
                voc = 0.66,
            )
            else -> RackTuning(
                hall = if (id == "S1" || id == "S5") 0.18 else 0.24,
                echo = 0.0,
                wash = 0.0,
                sub = 0.65,
                voc = 0.58,
            )
        }

        return Vc105RackConfig(
            profile = profile,
            beatSec = beatSec,
            swapSec = swapSec,
            endSec = endSec,
            rootHz = rootHz,
            outPitchSemi = outPitch,
            inPitchSemi = inPitch,
            hallWet = hallWet,
            echoWet = echoWet,
            washWet = washWet,
            unmaskSub = unmaskSub,
            unmaskVoc = unmaskVoc,
            isolator4Band = true,
            gracefulRelease = gracefulRelease,
        )
    }

    private fun buildGracefulReleaseConfig(
        profile: String,
        geometry: RenderGeometryV1,
        plan: TransitionPlanV1,
        stems: List<StemRegionRef>,
        useNoStemVariant: Boolean,
        outVocalReleaseSec: Double?,
        beatSec: Double,
        swapSec: Double,
        endSec: Double,
        safeOutEndSec: Double,
    ): Vc105GracefulReleaseConfig? {
        if (useNoStemVariant || outVocalReleaseSec == null) return null
        if (profile !in setOf("vocalRide", "grooveTrade", "buildup")) return null
        if (geometry.out.loopEndFrame > geometry.out.loopStartFrame) return null
        val hasAllOutStems = StemKind.entries.all { kind ->
            stems.any { it.deck == DeckTarget.OUT && it.stem == kind }
        }
        val hasAllInStems = StemKind.entries.all { kind ->
            stems.any { it.deck == DeckTarget.IN && it.stem == kind }
        }
        if (!hasAllOutStems || !hasAllInStems) return null

        val maxDryEnd = minOf(endSec - 0.06, safeOutEndSec - 0.06, geometry.out.stopAtMixSec - 0.06)
        val handover = geometry.handoverMixSec
        val maxVocalEnd = min(maxDryEnd, handover - 0.38)
        if (maxVocalEnd < 0.45) return null

        val vocalDur = 0.4
        val vocalEnd = outVocalReleaseSec.coerceIn(0.45, maxVocalEnd)
        val vocalStart = (vocalEnd - vocalDur).coerceAtLeast(0.05)
        val actualVocalEnd = vocalStart + vocalDur

        val barSec = 4.0 * beatSec
        val backingBars = min(3.0, max(2.0, (maxDryEnd / barSec) * 0.45))
        val backingDur = backingBars * barSec
        if (maxDryEnd < backingDur + 0.02) return null

        val targetBackingEnd = if (profile == "buildup") {
            min(maxDryEnd, max(actualVocalEnd, swapSec))
        } else {
            min(maxDryEnd, max(actualVocalEnd, min(swapSec + 1.5 * barSec, maxDryEnd)))
        }
        val backingEnd = max(backingDur, targetBackingEnd)
        if (backingEnd > maxDryEnd) return null
        val backingStart = (backingEnd - backingDur).coerceAtLeast(0.0)

        val inVocalStart = max(actualVocalEnd + 0.04, plan.recipeParams["vocalEntrySec"] ?: (actualVocalEnd + 0.05))
        val inVocalDur = min(0.7, handover - inVocalStart - 0.02)
        if (inVocalDur < 0.30) return null
        if (max(actualVocalEnd, backingEnd) > endSec) return null

        return Vc105GracefulReleaseConfig(
            vocalStartSec = vocalStart,
            vocalDurationSec = vocalDur,
            backingStartSec = backingStart,
            backingEndSec = backingEnd,
            incomingVocalStartSec = inVocalStart,
            incomingVocalDurationSec = inVocalDur,
        )
    }

    private data class RackTuning(
        val hall: Double,
        val echo: Double,
        val wash: Double,
        val sub: Double,
        val voc: Double,
    )

    private fun camelotToRootHz(camelot: String?, shiftSemitones: Double): Double {
        val parsed = CamelotKey.parse(camelot) ?: return 220.0
        // Pitch class per Camelot number (1..12): A (minor) vs B (major).
        // 8B = C major (0 -> C4 = 261.625565 Hz), 8A = A minor (9 -> A3 = 220.0 Hz).
        val minorPitchClass = intArrayOf(8, 3, 10, 5, 0, 7, 2, 9, 4, 11, 6, 1)
        val majorPitchClass = intArrayOf(11, 6, 1, 8, 3, 10, 5, 0, 7, 2, 9, 4)
        val pc = if (parsed.mode == CamelotMode.A) {
            minorPitchClass[parsed.number - 1]
        } else {
            majorPitchClass[parsed.number - 1]
        }
        // Keep pitch class centered cleanly around A3..G#4 (MIDI 57..68 -> 220..415 Hz; C4 = MIDI 60).
        val baseMidi = if (pc >= 9) 48 + pc else 60 + pc
        return 440.0 * 2.0.pow((baseMidi + shiftSemitones - 69.0) / 12.0)
    }
}

// Mix time is quantized to a whole output sample before interpolation. A release
// intended at the first wrap can therefore fall just below the integer source
// boundary. Use the same half-frame agreement as ScriptExecutionGuard. Do not
// move later releases or hide a genuinely incomplete cycle.
internal fun outgoingReleaseFrame(position: Double, loopEnd: Long?): Double =
    if (loopEnd != null && position < loopEnd && loopEnd - position <= 0.5) loopEnd.toDouble()
    else position
