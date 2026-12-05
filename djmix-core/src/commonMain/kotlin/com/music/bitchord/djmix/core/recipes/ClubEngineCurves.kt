package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.RollFxParams
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.pow

internal class ClubEngineCurves(private val plan: TransitionPlanV1, private val move: Vc108Choreography) {
    val approach = move.approachSeconds
    val release = plan.overlapDurationMs / 1000.0
    val strike = ((plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0).takeIf { it > approach && it < release }
        ?: (approach + (release - approach) * .75)
    val beat = plan.barDurationMs / 4000.0
    val hold = plan.recipeParams["incomingHoldSec"] ?: approach
    private val duration = release - approach
    private val technique = move.technique.signatureMove
    private val festival = plan.djLevel == DjLevel.FESTIVAL
    val muffle = move.incomingLoopStartSec != null || technique in setOf(DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.HOOK_INTERPOLATION_TEASE,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    val tensionDrop = technique in setOf(DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    val loopRide = technique == DjTechnique.LOOP_EXTEND_RIDE
    val gapStart = (strike - minOf(beat * .125, .055)).coerceAtLeast(approach)
    val rollStart = (gapStart - 8 * beat).coerceAtLeast(approach)
    val riserStart = if (technique == DjTechnique.LOOP_ROLL_DROP_SLAM) rollStart else
        (strike - 32 * beat).coerceAtLeast(approach)
    val riserEnd = strike
    private val secondStage = approach + duration * .25
    private val thirdStage = approach + duration * .5
    private val fourthStage = approach + duration * .75
    private val bassEdges = when (technique) {
        DjTechnique.DOUBLE_DROP -> listOf(approach + 16 * beat)
        DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE, DjTechnique.BASS_TRADE ->
            listOf(approach + 16 * beat, approach + 24 * beat, strike)
        DjTechnique.STAGGERED_STEM_SHUFFLE -> listOf(thirdStage)
        else -> listOf(strike)
    }.filter { it > hold + .02 && it < release - .02 }.distinct().sorted().let { edges ->
        if (edges.size % 2 == 0 && edges.size > 1) edges.dropLast(1) else edges.ifEmpty { listOf(strike) }
    }

    private fun band(kind: Vc109LaneKind, vararg points: Pair<Double, Float>): Vc109AutomationLane {
        val values = points.associate { (time, value) -> time.coerceIn(0.0, release) to value }.toList().sortedBy { it.first }
        return Vc109AutomationLane(kind, values.map { it.first }, values.map { it.second })
    }

    private fun low(deck: DeckTarget): Vc109AutomationLane {
        val out = deck == DeckTarget.OUT
        val low = Vc109LaneKind.LR4_LOW_GAIN
        move.soleBassOwner?.let { owner ->
            val owned = if (deck == owner) 1f else 0f
            return band(low, 0.0 to if (out) 1f else owned, .020 to owned,
                (release - .020).coerceAtLeast(.020) to owned, release to if (out) 0f else 1f)
        }
        if (!move.bassSwap && !muffle && !tensionDrop && !loopRide && technique != DjTechnique.LR4_BASS_SWAP &&
            technique != DjTechnique.STAGGERED_STEM_SHUFFLE && technique != DjTechnique.ACAPELLA_RIDE &&
            technique != DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) {
            val open = if (move.nativeDrop || technique == DjTechnique.DROP_SWAP || technique == DjTechnique.LOOP_ROLL_DROP_SLAM ||
                technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE) strike + .02 else release
            return if (out) band(low, 0.0 to 1f, release to 1f) else
                band(low, 0.0 to 0f, (open - .02).coerceAtLeast(hold) to 0f, open to 1f, release to 1f)
        }
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        var aOwns = true
        val exchanges = (move.bassEdges?.map { it.mixMs / 1000.0 } ?: bassEdges)
            .filter { it >= .01 && it <= release - .01 }.distinct().sorted()
        for (center in exchanges) {
            for (step in 0..8) {
                val phase = PI / 2 * step / 8
                points += (center - .01 + .020 * step / 8) to
                    (if (out == aOwns) cos(phase) else sin(phase)).toFloat()
            }
            aOwns = !aOwns
        }
        if (aOwns) points += (release - .02) to if (out) 1f else 0f
        points += release to if (out) 0f else 1f
        return band(low, *points.toTypedArray())
    }

    fun drumTrade(deck: DeckTarget): EnvelopeLane? {
        if (technique != DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) return null
        val lane = low(deck)
        return EnvelopeLane(deck, EnvelopeKind.STEM_DRUMS, lane.timesSec, lane.values)
    }

    fun stemShuffle(deck: DeckTarget): List<EnvelopeLane> {
        if (technique != DjTechnique.STAGGERED_STEM_SHUFFLE) return emptyList()
        val out = deck == DeckTarget.OUT
        return listOf(EnvelopeKind.STEM_DRUMS to secondStage, EnvelopeKind.STEM_OTHER to fourthStage).map { (kind, center) ->
            EnvelopeLane(deck, kind, listOf(0.0, center - .01, center + .01, release),
                if (out) listOf(1f, 1f, 0f, 0f) else listOf(0f, 0f, 1f, 1f))
        }
    }

    /** Dense smoothstep points survive the renderer's linear envelope interpolation. */
    fun filterLane(deck: DeckTarget): EnvelopeLane? {
        val out = deck == DeckTarget.OUT
        val anchors: List<Pair<Double, Float>>
        val kind: EnvelopeKind
        if (!out && muffle) {
            kind = EnvelopeKind.LOW_PASS_HZ
            val start = (move.incomingLoopStartMixSec ?: hold).coerceAtMost((strike - .020).coerceAtLeast(0.0))
            val hook = technique == DjTechnique.HOOK_INTERPOLATION_TEASE
            anchors = listOf(0.0 to if (hook) 450f else if (plan.djLevel == DjLevel.SUBTLE) 850f else 280f,
                start to if (hook) 450f else if (plan.djLevel == DjLevel.SUBTLE) 850f else 280f,
                (start + (strike - start) * .45) to if (hook) 850f else 850f,
                (strike - .020).coerceAtLeast(start) to if (hook) 1800f else 4000f,
                strike to 20000f, release to 20000f)
        } else if (out && (muffle || tensionDrop || loopRide || technique == DjTechnique.LR4_BASS_SWAP)) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            val from = if (technique == DjTechnique.LOOP_ROLL_DROP_SLAM) rollStart else approach
            val end = when { tensionDrop -> gapStart; loopRide -> release; else -> strike }
            val bottom = when { technique == DjTechnique.RISER_BUILD_DROP -> 40f; loopRide -> 80f; else -> 20f }
            anchors = listOf(0.0 to 20f, from.coerceAtLeast(.020) to bottom, end to when {
                loopRide -> 2400f; tensionDrop -> 950f; else -> if (plan.djLevel == DjLevel.SUBTLE) 180f else 420f
            }, release to if (loopRide) 2400f else if (tensionDrop) 950f else 420f)
        } else return null
        val sorted = anchors.associate { it.first.coerceIn(0.0, release) to it.second }.toList().sortedBy { it.first }
        val points = mutableListOf(sorted.first())
        for ((a, b) in sorted.zipWithNext()) for (step in 1..16) {
            val t = step / 16.0
            val ease = t * t * (3 - 2 * t)
            points += (a.first + (b.first - a.first) * t) to
                (a.second * (b.second / a.second).toDouble().pow(ease)).toFloat()
        }
        return EnvelopeLane(deck, kind, points.map { it.first }, points.map { it.second })
    }

    fun rackLanes(deck: DeckTarget): List<Vc109AutomationLane> {
        val out = deck == DeckTarget.OUT
        val shuffle = technique == DjTechnique.STAGGERED_STEM_SHUFFLE
        val vocal = shuffle || technique == DjTechnique.STEM_MASHUP_VOCAL_OVER || technique == DjTechnique.ACAPELLA_RIDE
        val early = if (shuffle) secondStage else (approach + duration * .25).coerceAtLeast(hold)
        val layer = if (festival) .37f else .68f
        return buildList {
            add(low(deck))
            add(if (technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) low(deck).copy(kind = Vc109LaneKind.LR4_LOW_MID_GAIN)
            else if (out && shuffle) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f,
                (fourthStage - .01) to 1f, (fourthStage + .01) to .23f, release to .12f)
            else if (!out && shuffle) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 0f,
                (fourthStage - .01) to 0f, (fourthStage + .01) to .85f, release to 1f)
            else if (out) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, early to 1f,
                (if (shuffle) thirdStage else strike) to if (vocal) .23f else .7f, release to if (festival) .12f else .7f)
             else band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to if (technique == DjTechnique.LR4_BASS_SWAP) .708f else 0f,
                 early to if (technique == DjTechnique.LR4_BASS_SWAP) .708f else layer, strike to .85f, release to 1f))
            add(if (out && shuffle) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f,
                (fourthStage - .01) to 1f, (fourthStage + .01) to 0f, release to 0f)
            else if (!out && shuffle) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 0f,
                (fourthStage - .01) to 0f, (fourthStage + .01) to .85f, release to 1f)
            // A low-passed teaser cannot replace the outgoing melody yet. Exchange
            // its owner when the incoming filter opens, not at teaser approach.
            else if (out && move.melodySwap && muffle) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f,
                (strike - .020).coerceAtLeast(approach) to 1f, strike to 0f, release to 0f)
            else if (out) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, approach to 1f,
                (if (move.melodySwap) (approach + .020).coerceAtMost(early) else early) to if (move.melodySwap) 0f else if (vocal) 1f else .75f,
                fourthStage to if (move.melodySwap) 0f else if (vocal) .9f else .36f, release to if (move.melodySwap) 0f else .2f)
            else band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 0f, early to if (vocal) .15f else .38f,
                strike to .85f, release to 1f))
            add(if (out) band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, thirdStage to .86f, release to .48f)
            else band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to .12f, early to .65f, thirdStage to .88f, release to 1f))
            if (out && tensionDrop) add(band(Vc109LaneKind.HARMONIC_RISER_LEVEL, 0.0 to 0f, riserStart to 0f,
                (riserStart + (gapStart - riserStart) * .75) to .20f, (gapStart - .01).coerceAtLeast(riserStart) to .38f,
                gapStart to 0f, riserEnd to 0f,
                (riserEnd + .020).coerceAtMost(release) to 0f, release to 0f))
        }
    }

    fun fader(deck: DeckTarget): EnvelopeLane {
        val out = deck == DeckTarget.OUT
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        fun add(time: Double, gain: Float) { points += time.coerceIn(0.0, release) to gain }
        when {
            tensionDrop -> {
                if (out) { add(rollStart, 1f); add(gapStart - .01, .91f); add(gapStart, 0f) }
                else {
                    add(move.incomingLoopStartMixSec ?: hold, 0f)
                    if (move.incomingLoopStartSec != null) { add(secondStage, .48f); add(gapStart - .01, .55f) }
                    add(gapStart, 0f); add(strike, 0f); add(strike + .02, 1f)
                }
            }
            technique == DjTechnique.DROP_SWAP || move.nativeDrop || technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> {
                if (out) { add(strike - .02, 1f); add(strike + .02, 0f) }
                else { val start = move.incomingLoopStartMixSec ?: hold
                    add(start, 0f)
                    add(maxOf(secondStage, start + .020).coerceAtMost(strike - .02), if (move.nativeDrop) 0f else .46f)
                    add(strike - .02, if (move.nativeDrop) 0f else .55f); add(strike + .02, 1f) }
            }
            muffle || loopRide || technique == DjTechnique.LR4_BASS_SWAP || technique == DjTechnique.ACAPELLA_RIDE -> {
                if (out) { add(approach, 1f); add(strike, .94f); add(release, 0f) }
                else { add(move.incomingLoopStartMixSec ?: hold, 0f)
                    add(maxOf(secondStage, (move.incomingLoopStartMixSec ?: hold) + .020).coerceAtMost(strike), .62f)
                    add(strike - .02, .78f); add(strike + .02, 1f) }
            }
            festival -> {
                val ride = when (technique) {
                    DjTechnique.STEM_MASHUP_VOCAL_OVER -> .83f
                    DjTechnique.STAGGERED_STEM_SHUFFLE -> .73f
                    DjTechnique.DOUBLE_DROP -> .82f
                    else -> 1f
                }
                add(hold, if (out) 1f else 0f)
                add(secondStage, if (out) ride else .55f)
                add(fourthStage, if (out) ride else .91f)
                add(strike, if (out) ride else 1f)
            }
            else -> for (index in 0..24) {
                val phase = PI * index / 48
                add(approach + duration * index / 24, (if (out) cos(phase) else sin(phase)).toFloat())
            }
        }
        add(release, if (out) 0f else 1f)
        val sorted = points.toMap().toList().sortedBy { it.first }
        return EnvelopeLane(deck, EnvelopeKind.GAIN, sorted.map { it.first }, sorted.map { (time, gain) ->
            val phase = ((time - approach) / duration.coerceAtLeast(.001)).coerceIn(0.0, 1.0)
            (gain * 10.0.pow(move.energyCompensationDb * sin(PI * phase) / 20)).toFloat()
        })
    }

    fun loopFx(): RollFxParams? = when {
        technique == DjTechnique.LOOP_ROLL_DROP_SLAM && plan.recipeParams["beatRollSafe"] != 0.0 &&
            gapStart - rollStart > .1 -> RollFxParams(
            enabled = true, startMixSec = rollStart, releaseMixSec = gapStart, beatSec = beat,
            totalBeats = (gapStart - rollStart) / beat, scheduleBeats = listOf(4.0, 2.0, 1.0, .5),
            hpfStartHz = 20f, hpfEndHz = 20f, boostDb = 0f)
        move.bedCarry != null && move.bedCarry.startMixMs / 1000.0 < release -> RollFxParams(
            enabled = true, startMixSec = move.bedCarry.startMixMs / 1000.0, releaseMixSec = release,
            beatSec = beat, totalBeats = (release - move.bedCarry.startMixMs / 1000.0) / beat,
            scheduleBeats = listOf(move.bedCarry.beats.toDouble()), hpfStartHz = 20f, hpfEndHz = 20f,
            boostDb = 0f, instrumentalBed = true)
        else -> null
    }
}
