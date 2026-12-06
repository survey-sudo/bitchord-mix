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
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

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
    val dropSwap = technique == DjTechnique.DROP_SWAP || move.nativeDrop
    val dropArrival = tensionDrop || dropSwap
    val landingTail = technique !in setOf(DjTechnique.BREATH_CROSSFADE, DjTechnique.CLEAN_PHRASE_HANDOVER)
    val incomingHallReturn = if (!landingTail) 0f else when {
        plan.djLevel == DjLevel.SUBTLE -> .12f
        dropArrival -> .16f
        festival -> .15f
        else -> .13f
    }
    val loopRide = technique == DjTechnique.LOOP_EXTEND_RIDE
    /** Beat-matched EQ blend: B in under A, bass swap over one beat at [strike], A high-passed out. */
    val phraseBlend = technique == DjTechnique.PHRASE_BLEND
    /** Where A's closing high-pass starts: its last four bars, never before the bass swap. */
    private val blendHighPassStart = maxOf(strike, release - 16 * beat)
    val gapStart = (strike - minOf(beat * .125, .055)).coerceAtLeast(approach)
    val rollStart = (gapStart - 8 * beat).coerceAtLeast(approach)
    val riserStart = if (technique == DjTechnique.LOOP_ROLL_DROP_SLAM) rollStart else
        (strike - 32 * beat).coerceAtLeast(approach)
    val riserEnd = strike + beat
    val tailEnd = release + (if (dropArrival) 8 else 6) * beat
    private val arrivalEnd = minOf(release, strike + minOf(beat / 6, .085))
    private val secondStage = approach + duration * .25
    private val thirdStage = approach + duration * .5
    private val fourthStage = approach + duration * .75
    private fun shuffleDownbeat(stage: Double): Double {
        val bar = 4 * beat
        val nearest = strike + round((stage - strike) / bar) * bar
        return nearest.takeIf { it - beat / 2 >= maxOf(approach, hold) && it + beat / 2 <= release } ?: stage
    }

    private val bassEdges = when (technique) {
        DjTechnique.DOUBLE_DROP -> listOf(approach + 16 * beat)
        DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE, DjTechnique.BASS_TRADE ->
            listOf(approach + 16 * beat, approach + 24 * beat, strike)
        DjTechnique.STAGGERED_STEM_SHUFFLE -> listOf(shuffleDownbeat(thirdStage))
        else -> listOf(strike)
    }.filter { it > hold + .02 && it < release - .02 }.distinct().sorted().let { edges ->
        if (edges.size % 2 == 0 && edges.size > 1) edges.dropLast(1) else edges.ifEmpty { listOf(strike) }
    }

    private fun band(kind: Vc109LaneKind, vararg points: Pair<Double, Float>): Vc109AutomationLane {
        val end = if (kind == Vc109LaneKind.HARMONIC_RISER_LEVEL) maxOf(release, riserEnd) else release
        val values = points.associate { (time, value) -> time.coerceIn(0.0, end) to value }.toList().sortedBy { it.first }
        return Vc109AutomationLane(kind, values.map { it.first }, values.map { it.second })
    }

    private fun ease(phase: Double) = phase * phase * (3 - 2 * phase)

    private fun ramp(start: Double, end: Double, from: Float, to: Float): List<Pair<Double, Float>> =
        (0..16).map { step ->
            val phase = step / 16.0
            (start + (end - start) * phase) to (from + (to - from) * ease(phase)).toFloat()
        }

    private fun exchange(start: Double, end: Double, from: Float, to: Float): List<Pair<Double, Float>> =
        (0..16).map { step ->
            val phase = step / 16.0
            val angle = ease(phase) * PI / 2
            val gain = when (step) {
                0 -> from
                16 -> to
                else -> sqrt((from * cos(angle)).pow(2) + (to * sin(angle)).pow(2)).toFloat()
            }
            (start + (end - start) * phase) to gain
        }

    private fun swapPoints(center: Double, widthBeats: Double, from: Float, to: Float) = exchange(
        (center - beat * widthBeats / 2).coerceAtLeast(0.0),
        (center + beat * widthBeats / 2).coerceAtMost(release), from, to,
    )

    private fun low(deck: DeckTarget): Vc109AutomationLane {
        val out = deck == DeckTarget.OUT
        val low = Vc109LaneKind.LR4_LOW_GAIN
        if (phraseBlend) {
            // One bass line at a time: B's bass is held off until the swap, then the two trade
            // over a single beat centred on the strike (B's drop or main section, when it has one).
            return band(low, 0.0 to if (out) 1f else 0f,
                *swapPoints(strike, 1.0, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        move.soleBassOwner?.let { owner ->
            val owned = if (deck == owner) 1f else 0f
            val openingEnd = minOf(beat * .5, release * .5)
            return band(low, *exchange(0.0, openingEnd, if (out) 1f else owned, owned).toTypedArray(),
                *exchange(maxOf(openingEnd, release - 4 * beat), release, owned, if (out) 0f else 1f).toTypedArray())
        }
        if (tensionDrop) {
            if (!out && (move.incomingLoopStartMixSec ?: hold) >= strike) return band(low, 0.0 to 1f)
            val start = maxOf(approach, strike - beat / 4)
            return band(low, 0.0 to if (out) 1f else 0f,
                *ramp(start, strike, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        if (dropSwap) {
            if (!out && (move.incomingLoopStartMixSec ?: hold) >= strike) return band(low, 0.0 to 1f)
            val start = maxOf(approach, strike - beat / 2)
            val end = if (hold < strike || move.incomingLoopStartMixSec?.let { it < strike } == true) strike
                else arrivalEnd
            return band(low, 0.0 to if (out) 1f else 0f,
                *exchange(start, end, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        val exchanges = (move.bassEdges?.map { it.mixMs / 1000.0 } ?: if (move.bassSwap || muffle || loopRide ||
            technique in setOf(DjTechnique.LR4_BASS_SWAP, DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.ACAPELLA_RIDE,
                DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)) bassEdges else emptyList())
            .ifEmpty { if (technique in setOf(DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE))
                bassEdges else emptyList() }
            .filter { it > 0.0 && it < release }.distinct().sorted()
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        var aOwns = true
        for ((index, center) in exchanges.withIndex()) {
            val before = exchanges.getOrNull(index - 1) ?: 0.0
            val after = exchanges.getOrNull(index + 1) ?: release
            val halfWidth = minOf(beat / 8, (center - before) / 2, (after - center) / 2)
            points += swapPoints(center, 2 * halfWidth / beat, if (out == aOwns) 1f else 0f, if (out == aOwns) 0f else 1f)
            aOwns = !aOwns
        }
        if (aOwns) points += exchange(maxOf(points.last().first, hold, release - 4 * beat), release,
            if (out) 1f else 0f, if (out) 0f else 1f)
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
            val from = if (out) 1f else 0f
            val to = 1f - from
            val points = (listOf(0.0 to from) + swapPoints(shuffleDownbeat(center), 1.0, from, to) + (release to to)).toMap()
            EnvelopeLane(deck, kind, points.keys.toList(), points.values.toList())
        }
    }

    fun vocalRideBacking(): List<EnvelopeLane> {
        if (technique !in setOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER)) return emptyList()
        val end = minOf(strike, approach + 8 * beat)
        val start = minOf(end, approach)
        val points = (listOf(0.0 to 1f) + ramp(start, end, 1f, 0f)).toMap().toList()
        return listOf(EnvelopeKind.STEM_DRUMS, EnvelopeKind.STEM_BASS, EnvelopeKind.STEM_OTHER).map { kind ->
            EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
        }
    }

    /** Dense smoothstep points survive the renderer's linear envelope interpolation. */
    fun filterLane(deck: DeckTarget, handover: Double = tailEnd): EnvelopeLane? {
        val out = deck == DeckTarget.OUT
        val anchors: List<Pair<Double, Float>>
        val kind: EnvelopeKind
        if (out && phraseBlend) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            anchors = listOf(0.0 to 20f, blendHighPassStart to 20f, release to 700f)
        } else if (!out && dropArrival) {
            kind = EnvelopeKind.LOW_PASS_HZ
            val startHz = if (muffle) 450f else 2000f
            anchors = listOf(0.0 to startHz, (strike - beat).coerceAtLeast(0.0) to startHz,
                strike to 2100f, minOf(handover, strike + 1.5 * beat) to 20000f)
        } else if (!out && muffle) {
            kind = EnvelopeKind.LOW_PASS_HZ
            val open = (strike - beat / 2).coerceAtLeast(0.0)
            val start = (move.incomingLoopStartMixSec ?: hold).coerceAtMost(open)
            val hook = technique == DjTechnique.HOOK_INTERPOLATION_TEASE
            anchors = listOf(0.0 to if (hook) 450f else if (plan.djLevel == DjLevel.SUBTLE) 850f else 280f,
                start to if (hook) 450f else if (plan.djLevel == DjLevel.SUBTLE) 850f else 280f,
                (start + (open - start) * .45) to 850f,
                open to if (hook) 1800f else 4000f,
                strike to 20000f, release to 20000f)
        } else if (out && (muffle || tensionDrop || loopRide || technique == DjTechnique.LR4_BASS_SWAP)) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            val from = if (technique == DjTechnique.LOOP_ROLL_DROP_SLAM) rollStart else approach
            val end = when { tensionDrop -> gapStart; loopRide -> release; else -> strike }
            val bottom = when { technique == DjTechnique.RISER_BUILD_DROP -> 40f; loopRide -> 80f; else -> 20f }
            anchors = listOf(0.0 to 20f, from.coerceIn(minOf(end, beat / 2), end) to bottom, end to when {
                loopRide -> 2400f; tensionDrop -> 950f; else -> if (plan.djLevel == DjLevel.SUBTLE) 180f else 420f
            }, release to if (loopRide) 2400f else if (tensionDrop) 950f else 420f)
        } else return null
        val sorted = anchors.associate { it.first.coerceIn(0.0, if (out) release else handover) to it.second }
            .toList().sortedBy { it.first }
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
        fun shuffleBand(kind: Vc109LaneKind, to: Float, end: Float): Vc109AutomationLane {
            val from = if (out) 1f else 0f
            return band(kind, 0.0 to from, *swapPoints(shuffleDownbeat(fourthStage), 1.0, from, to).toTypedArray(), release to end)
        }
        if (phraseBlend) return phraseBlendBands(deck)
        return buildList {
            add(low(deck))
            add(if (technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) low(deck).copy(kind = Vc109LaneKind.LR4_LOW_MID_GAIN)
            else if (shuffle) shuffleBand(Vc109LaneKind.LR4_LOW_MID_GAIN, if (out) .23f else .85f, if (out) .12f else 1f)
            else if (out) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, early to 1f,
                (if (shuffle) thirdStage else strike) to if (vocal) .23f else .7f, release to if (festival) .12f else .7f)
             else band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to if (technique == DjTechnique.LR4_BASS_SWAP) .708f else 0f,
                 early to if (technique == DjTechnique.LR4_BASS_SWAP) .708f else layer, strike to .85f, release to 1f))
            add(if (shuffle) shuffleBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, if (out) 0f else .85f, if (out) 0f else 1f)
            // A low-passed teaser cannot replace the outgoing melody yet. Exchange
            // its owner when the incoming filter opens, not at teaser approach.
            else if (out && move.melodySwap && muffle) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f,
                *swapPoints(strike, 1.0, 1f, 0f).toTypedArray(), release to 0f)
            else if (out) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, approach to 1f,
                (if (move.melodySwap) (approach + beat).coerceAtMost(early) else early) to if (move.melodySwap) 0f else if (vocal) 1f else .75f,
                fourthStage to if (move.melodySwap) 0f else if (vocal) .9f else .36f, release to if (move.melodySwap) 0f else .2f)
            else band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 0f, early to if (vocal) .15f else .38f,
                strike to .85f, release to 1f))
            add(if (out) band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, thirdStage to .86f, release to .48f)
            else band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to .12f, early to .65f, thirdStage to .88f, release to 1f))
            if (out && tensionDrop) add(band(Vc109LaneKind.HARMONIC_RISER_LEVEL, 0.0 to 0f, riserStart to 0f,
                (riserStart + (gapStart - riserStart) * .75) to .20f, (gapStart - .01).coerceAtLeast(riserStart) to .38f,
                *ramp(strike, riserEnd, .40f, 0f).toTypedArray()))
        }
    }

    /**
     * Phrase blend EQ. B arrives a little scooped (mids and highs eased in, so it sits under A rather
     * than on top of it) and is fully open by the swap. A keeps its mids and highs until the swap,
     * then gives them up gradually. Clashing keys move A's melody band out earlier.
     */
    private fun phraseBlendBands(deck: DeckTarget): List<Vc109AutomationLane> {
        val out = deck == DeckTarget.OUT
        val start = hold.coerceAtMost(strike)
        val firstHalf = start + (strike - start) * .5
        val melodyOut = if (move.melodySwap) .30f else .55f
        return listOf(
            low(deck),
            if (out) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, strike to .85f, release to .45f)
            else band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to .55f, start to .55f, firstHalf to .75f, strike to 1f, release to 1f),
            if (out) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, start to 1f,
                strike to if (move.melodySwap) .55f else .9f, release to melodyOut * .6f)
            else band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to .5f, start to .5f, firstHalf to .7f, strike to 1f, release to 1f),
            if (out) band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, strike to .9f, release to .5f)
            else band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to .7f, start to .7f, strike to 1f, release to 1f),
        )
    }

    fun landingSend(kind: EnvelopeKind): EnvelopeLane {
        val start = (strike - 4 * beat).coerceAtLeast(0.0)
        val close = minOf(beat / 2, strike / 2)
        val points = (listOf(0.0 to 0f) + ramp(start, strike - close, 0f, 1f) +
            ramp(strike - close, strike, 1f, 0f)).toMap()
        return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
    }

    fun incomingLandingSend(handover: Double): EnvelopeLane? {
        if (incomingHallReturn == 0f) return null
        val start = maxOf(move.incomingLoopStartMixSec ?: hold, strike - beat)
        val end = minOf(strike + 2 * beat, handover - 4 * beat)
        if (end <= start) return EnvelopeLane(DeckTarget.IN, EnvelopeKind.REVERB_SEND, listOf(0.0), listOf(0f))
        val peak = strike.coerceIn(start + (end - start) * .25, start + (end - start) * .65)
        val amount = if (dropArrival) .75f else .55f
        val points = (listOf(0.0 to 0f) + ramp(start, peak, 0f, amount) + ramp(peak, end, amount, 0f)).toMap()
        return EnvelopeLane(DeckTarget.IN, EnvelopeKind.REVERB_SEND, points.keys.toList(), points.values.toList())
    }

    private fun cosineArrival(): List<Pair<Double, Float>> = (0..16).map { step ->
        val phase = step / 16.0
        (strike + (arrivalEnd - strike) * phase) to ((1 - cos(PI * phase)) * .5).toFloat()
    }

    fun fader(deck: DeckTarget): EnvelopeLane {
        val out = deck == DeckTarget.OUT
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        fun add(time: Double, gain: Float) { points += time.coerceIn(0.0, release) to gain }
        when {
            phraseBlend -> {
                // The faders meet at SWAP_LEVEL when the bass lines swap: B rises under A with its
                // bass held off, A eases down to meet it; after the swap A falls away and B opens up.
                val start = hold.coerceAtMost(strike)
                for (index in 0..16) {
                    val u = index / 16.0
                    val gain = if (out) 1.0 - (1.0 - SWAP_LEVEL) * ease(u) else SWAP_LEVEL * sin(u * PI / 2)
                    add(start + (strike - start) * u, gain.toFloat())
                }
                for (index in 1..16) {
                    val u = index / 16.0
                    val gain = if (out) SWAP_LEVEL * cos(u * PI / 2) else SWAP_LEVEL + (1.0 - SWAP_LEVEL) * ease(u)
                    add(strike + (release - strike) * u, gain.toFloat())
                }
            }
            tensionDrop -> {
                val fall = maxOf(approach, strike - beat / 4)
                if (out) { add(rollStart, 1f); points += ramp(fall, strike, .91f, 0f) }
                else {
                    val start = move.incomingLoopStartMixSec ?: hold
                    add(start, 0f)
                    if ((!move.nativeDrop || move.incomingLoopStartSec != null) && start < fall) {
                        add(maxOf(secondStage, start + .020).coerceAtMost(fall), .44f)
                        points += ramp(fall, strike, .44f, 0f)
                    } else add(strike, 0f)
                    points += cosineArrival()
                }
            }
            dropSwap -> {
                val fall = maxOf(approach, strike - beat / 2)
                if (out) points += exchange(fall, strike, 1f, 0f)
                else {
                    val start = move.incomingLoopStartMixSec ?: hold
                    add(start, 0f)
                    if (start < strike) {
                        val rise = maxOf(start, fall)
                        val hasBuildup = !move.nativeDrop && rise > start
                        if (hasBuildup) add(maxOf(secondStage, start + .020).coerceAtMost(rise), .46f)
                        points += exchange(rise, strike, if (hasBuildup) .55f else 0f, 1f)
                    } else {
                        points += cosineArrival()
                    }
                }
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

    private companion object {
        /** Fader level both decks meet at for the bass swap (about +1 dB combined, both clearly present). */
        const val SWAP_LEVEL = .8
    }

    fun loopFx(): RollFxParams? = when {
        technique == DjTechnique.LOOP_ROLL_DROP_SLAM && plan.recipeParams["beatRollSafe"] != 0.0 &&
            strike - rollStart > .1 -> RollFxParams(
            enabled = true, startMixSec = rollStart, releaseMixSec = strike, beatSec = beat,
            totalBeats = (strike - rollStart) / beat, scheduleBeats = listOf(4.0, 2.0, 1.0, .5),
            hpfStartHz = 20f, hpfEndHz = 20f, boostDb = 0f)
        move.bedCarry != null && move.bedCarry.startMixMs / 1000.0 < release -> RollFxParams(
            enabled = true, startMixSec = move.bedCarry.startMixMs / 1000.0, releaseMixSec = release,
            beatSec = beat, totalBeats = (release - move.bedCarry.startMixMs / 1000.0) / beat,
            scheduleBeats = listOf(move.bedCarry.beats.toDouble()), hpfStartHz = 20f, hpfEndHz = 20f,
            boostDb = 0f, instrumentalBed = true)
        else -> null
    }
}
