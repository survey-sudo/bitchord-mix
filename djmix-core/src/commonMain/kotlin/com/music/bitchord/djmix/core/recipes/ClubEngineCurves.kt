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
import kotlin.math.sin

/**
 * Project Maestro curve compiler.
 *
 * Replaces vc110/vc112's abrupt 55 ms vacuum gap, -5.2 dB pre-strike gain cliffs,
 * 20 ms LR4 mid-band steps, and unshaped constant wet sends with:
 *  - musical club breath pockets (1/3-beat anticipation filled by post-fader reverb/echo),
 *  - continuous smoothstep/cosine fader & EQ lanes (zero sudden step jumps),
 *  - phrase-shaped post-fader Dub Echo and Club Hall Reverb send envelopes (clean during
 *    groove, blooming into the exit, closing cleanly so tails sail across Bars 1-2 of Deck B),
 *  - progressive HPF + perceptual loop-roll shaping.
 */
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
    val muffle = move.incomingLoopStartSec != null || technique in setOf(
        DjTechnique.MUFFLE_FILTER_OPEN,
        DjTechnique.HOOK_INTERPOLATION_TEASE,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
    )
    val tensionDrop = technique in setOf(
        DjTechnique.RISER_BUILD_DROP,
        DjTechnique.LOOP_ROLL_DROP_SLAM,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
    )
    val loopRide = technique == DjTechnique.LOOP_EXTEND_RIDE
    val atmosphericReset = technique == DjTechnique.DUB_ECHO_FREEZE
    // Musical pre-drop anticipation pocket (0.25 beat, capped 105 ms): crisp club breath
    // filled smoothly by post-fader Hall Reverb + Dub Echo tail without plunging to silence.
    val gapStart = (strike - minOf(beat * .25, .105)).coerceAtLeast(approach)
    val rollStart = (gapStart - 8 * beat).coerceAtLeast(approach)
    val riserStart = if (technique == DjTechnique.LOOP_ROLL_DROP_SLAM) rollStart else
        (strike - 16 * beat).coerceAtLeast(approach)
    val riserEnd = gapStart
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

    private fun smoothBand(kind: Vc109LaneKind, anchors: List<Pair<Double, Float>>, stepsPerSeg: Int = 8): Vc109AutomationLane {
        val sorted = anchors.associate { it.first.coerceIn(0.0, release) to it.second }.toList().sortedBy { it.first }
        if (sorted.size <= 1) return Vc109AutomationLane(kind, sorted.map { it.first }, sorted.map { it.second })
        val points = mutableListOf(sorted.first())
        for ((a, b) in sorted.zipWithNext()) {
            if (b.first - a.first <= 1e-4) {
                points += b
                continue
            }
            for (step in 1..stepsPerSeg) {
                val t = step.toDouble() / stepsPerSeg
                val ease = t * t * (3.0 - 2.0 * t)
                points += (a.first + (b.first - a.first) * t) to (a.second + (b.second - a.second) * ease).toFloat()
            }
        }
        val dedup = points.associate { it.first to it.second }.toList().sortedBy { it.first }
        return Vc109AutomationLane(kind, dedup.map { it.first }, dedup.map { it.second })
    }

    private fun low(deck: DeckTarget): Vc109AutomationLane {
        val out = deck == DeckTarget.OUT
        val low = Vc109LaneKind.LR4_LOW_GAIN
        move.soleBassOwner?.let { owner ->
            val owned = if (deck == owner) 1f else 0f
            return band(low, 0.0 to if (out) 1f else owned, .030 to owned,
                (release - .030).coerceAtLeast(.030) to owned, release to if (out) 0f else 1f)
        }
        if (!move.bassSwap && !muffle && !tensionDrop && !loopRide && !atmosphericReset &&
            technique != DjTechnique.LR4_BASS_SWAP &&
            technique != DjTechnique.STAGGERED_STEM_SHUFFLE && technique != DjTechnique.ACAPELLA_RIDE &&
            technique != DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) {
            val open = if (move.nativeDrop || technique == DjTechnique.DROP_SWAP || technique == DjTechnique.LOOP_ROLL_DROP_SLAM ||
                technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE) strike + .025 else release
            return if (out) band(low, 0.0 to 1f, release to 1f) else
                band(low, 0.0 to 0f, (open - .030).coerceAtLeast(hold) to 0f, open to 1f, release to 1f)
        }
        if (atmosphericReset) {
            return if (out) smoothBand(low, listOf(0.0 to 1f, approach to 1f, (strike - 2 * beat).coerceAtLeast(approach) to 0f, release to 0f))
            else band(low, 0.0 to 0f, (strike - .020).coerceAtLeast(0.0) to 0f, (strike + .020).coerceAtMost(release) to 1f, release to 1f)
        }
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        var aOwns = true
        val exchanges = (move.bassEdges?.map { it.mixMs / 1000.0 } ?: bassEdges)
            .filter { it >= .02 && it <= release - .02 }.distinct().sorted()
        for (center in exchanges) {
            // Crisp 36 ms equal-power bass swap on the downbeat (clean, punchy, click-free).
            for (step in 0..8) {
                val phase = PI / 2 * step / 8
                points += (center - .018 + .036 * step / 8) to
                    (if (out == aOwns) cos(phase) else sin(phase)).toFloat()
            }
            aOwns = !aOwns
        }
        if (aOwns) points += (release - .03) to if (out) 1f else 0f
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
        val halfRamp = minOf(beat * .5, .20)
        return listOf(EnvelopeKind.STEM_DRUMS to secondStage, EnvelopeKind.STEM_OTHER to fourthStage).map { (kind, center) ->
            val start = (center - halfRamp).coerceIn(0.0, release)
            val end = (center + halfRamp).coerceIn(start + .02, release)
            val points = mutableListOf(0.0 to if (out) 1f else 0f)
            if (start > 0.0) points += start to if (out) 1f else 0f
            for (step in 1..8) {
                val phase = PI / 2 * step / 8
                val v = if (out) cos(phase) else sin(phase)
                points += (start + (end - start) * step / 8) to v.toFloat()
            }
            points += release to if (out) 0f else 1f
            val dedup = points.associate { it.first to it.second }.toList().sortedBy { it.first }
            EnvelopeLane(deck, kind, dedup.map { it.first }, dedup.map { it.second })
        }
    }

    /** Dense smoothstep points in log-Hz space so ZDF filter sweeps sound liquid-smooth. */
    fun filterLane(deck: DeckTarget): EnvelopeLane? {
        val out = deck == DeckTarget.OUT
        val anchors: List<Pair<Double, Float>>
        val kind: EnvelopeKind
        if (!out && muffle) {
            kind = EnvelopeKind.LOW_PASS_HZ
            val start = (move.incomingLoopStartMixSec ?: hold).coerceAtMost((strike - .030).coerceAtLeast(0.0))
            val hook = technique == DjTechnique.HOOK_INTERPOLATION_TEASE
            anchors = listOf(
                0.0 to if (hook) 480f else if (plan.djLevel == DjLevel.SUBTLE) 900f else 320f,
                start to if (hook) 480f else if (plan.djLevel == DjLevel.SUBTLE) 900f else 320f,
                (start + (strike - start) * .50) to if (hook) 1100f else 1200f,
                (strike - .030).coerceAtLeast(start) to if (hook) 2600f else 4800f,
                strike to 20000f,
                release to 20000f,
            )
        } else if (out && (muffle || tensionDrop || loopRide || atmosphericReset || technique == DjTechnique.LR4_BASS_SWAP)) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            val from = when {
                technique == DjTechnique.LOOP_ROLL_DROP_SLAM -> rollStart
                loopRide -> maxOf(approach, hold)
                else -> approach
            }
            val end = when {
                tensionDrop -> gapStart
                atmosphericReset -> strike
                loopRide -> release
                else -> strike
            }
            val bottom = when {
                technique == DjTechnique.LOOP_ROLL_DROP_SLAM -> 60f
                technique == DjTechnique.RISER_BUILD_DROP -> 45f
                loopRide -> 55f
                else -> 20f
            }
            val top = when {
                loopRide -> 620f
                technique == DjTechnique.LOOP_ROLL_DROP_SLAM -> 850f
                tensionDrop -> 720f
                atmosphericReset -> 520f
                else -> if (plan.djLevel == DjLevel.SUBTLE) 160f else 360f
            }
            anchors = listOf(0.0 to 20f, from.coerceAtLeast(.020) to bottom, end to top, release to top)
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

    /**
     * Phrase-shaped post-fader Dub Echo send envelope on Deck A.
     * Stays clean (0.0) during the main groove, blooms smoothly across the final
     * 2-4 beats before exit/breath, and closes cleanly at the dry cut so the wet
     * echo tail rings out warmly across Bars 1-2 of Deck B.
     */
    fun echoSendLane(deck: DeckTarget): EnvelopeLane? {
        if (deck != DeckTarget.OUT) return null
        val edge = when {
            tensionDrop -> gapStart
            technique == DjTechnique.DROP_SWAP || move.nativeDrop || atmosphericReset -> strike
            else -> release
        }
        val bloomBeats = when {
            atmosphericReset -> 4.0
            tensionDrop -> 3.0
            technique == DjTechnique.DROP_SWAP || move.nativeDrop -> 2.5
            else -> 2.0
        }
        val bloomStart = (edge - bloomBeats * beat).coerceIn(approach, edge)
        val peakSend = when {
            atmosphericReset -> .95f
            tensionDrop -> .92f
            technique == DjTechnique.DROP_SWAP || move.nativeDrop -> .85f
            festival -> .55f
            else -> .38f
        }
        val closeAt = (edge + .035).coerceAtMost(release)
        val anchors = listOf(
            0.0 to 0f,
            bloomStart to 0f,
            (bloomStart + (edge - bloomStart) * .65) to (peakSend * .65f),
            edge to peakSend,
            closeAt to 0f,
            release to 0f,
        )
        val lane = smoothBand(Vc109LaneKind.LR4_AIR_GAIN, anchors, stepsPerSeg = 6)
        return EnvelopeLane(DeckTarget.OUT, EnvelopeKind.ECHO_SEND, lane.timesSec, lane.values)
    }

    /**
     * Phrase-shaped post-fader Club Hall Reverb send envelope on Deck A.
     * Builds shared acoustic space right before cuts/breaths so Deck A's last vocal
     * or chord glides over Deck B's opening bars (zero acoustic vacuum/jump scare).
     */
    fun reverbSendLane(deck: DeckTarget): EnvelopeLane? {
        if (deck != DeckTarget.OUT) return null
        val needsWash = tensionDrop || atmosphericReset || move.harmonicWash ||
            move.nativeDrop || technique == DjTechnique.DROP_SWAP || loopRide
        if (!needsWash) return null
        val edge = when {
            tensionDrop -> gapStart
            technique == DjTechnique.DROP_SWAP || move.nativeDrop || atmosphericReset -> strike
            else -> release
        }
        val bloomBeats = if (atmosphericReset) 4.0 else if (tensionDrop) 3.5 else 2.5
        val bloomStart = (edge - bloomBeats * beat).coerceIn(approach, edge)
        val peakSend = when {
            atmosphericReset -> .95f
            tensionDrop -> .92f
            else -> .75f
        }
        val closeAt = (edge + .040).coerceAtMost(release)
        val anchors = listOf(
            0.0 to 0f,
            bloomStart to 0f,
            (bloomStart + (edge - bloomStart) * .60) to (peakSend * .55f),
            edge to peakSend,
            closeAt to 0f,
            release to 0f,
        )
        val lane = smoothBand(Vc109LaneKind.LR4_AIR_GAIN, anchors, stepsPerSeg = 6)
        return EnvelopeLane(DeckTarget.OUT, EnvelopeKind.REVERB_SEND, lane.timesSec, lane.values)
    }

    fun rackLanes(deck: DeckTarget): List<Vc109AutomationLane> {
        val out = deck == DeckTarget.OUT
        val shuffle = technique == DjTechnique.STAGGERED_STEM_SHUFFLE
        val vocal = shuffle || technique == DjTechnique.STEM_MASHUP_VOCAL_OVER || technique == DjTechnique.ACAPELLA_RIDE
        val early = if (shuffle) secondStage else (approach + duration * .25).coerceAtLeast(hold)
        val layer = if (festival) .55f else .72f
        val eqRamp = minOf(beat * 1.5, .75)
        return buildList {
            add(low(deck))
            // Smooth musical Low-Mid sculpting (zero 20 ms step cliffs).
            add(when {
                technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE ->
                    low(deck).copy(kind = Vc109LaneKind.LR4_LOW_MID_GAIN)
                out && shuffle -> smoothBand(Vc109LaneKind.LR4_LOW_MID_GAIN, listOf(
                    0.0 to 1f, (fourthStage - eqRamp).coerceAtLeast(0.0) to 1f,
                    (fourthStage + eqRamp * .5).coerceAtMost(release) to .35f, release to .18f))
                !out && shuffle -> smoothBand(Vc109LaneKind.LR4_LOW_MID_GAIN, listOf(
                    0.0 to 0f, (fourthStage - eqRamp).coerceAtLeast(0.0) to 0f,
                    (fourthStage + eqRamp * .5).coerceAtMost(release) to .88f, release to 1f))
                out -> smoothBand(Vc109LaneKind.LR4_LOW_MID_GAIN, listOf(
                    0.0 to 1f, early to 1f,
                    (if (shuffle) thirdStage else strike) to if (vocal) .35f else .75f,
                    release to if (festival) .22f else .72f))
                else -> smoothBand(Vc109LaneKind.LR4_LOW_MID_GAIN, listOf(
                    0.0 to if (technique == DjTechnique.LR4_BASS_SWAP) .72f else 0f,
                    early to if (technique == DjTechnique.LR4_BASS_SWAP) .78f else layer,
                    strike to .90f, release to 1f))
            })
            // Smooth musical High-Mid sculpting (replaces abrupt 20 ms 1->0 melody cuts).
            add(when {
                out && shuffle -> smoothBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, listOf(
                    0.0 to 1f, (fourthStage - eqRamp).coerceAtLeast(0.0) to 1f,
                    (fourthStage + eqRamp * .5).coerceAtMost(release) to .15f, release to 0f))
                !out && shuffle -> smoothBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, listOf(
                    0.0 to 0f, (fourthStage - eqRamp).coerceAtLeast(0.0) to 0f,
                    (fourthStage + eqRamp * .5).coerceAtMost(release) to .88f, release to 1f))
                out && move.melodySwap && muffle -> smoothBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, listOf(
                    0.0 to 1f, (strike - minOf(beat, .45)).coerceAtLeast(approach) to 1f,
                    strike to .15f, (strike + .20).coerceAtMost(release) to 0f, release to 0f))
                out -> smoothBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, listOf(
                    0.0 to 1f, approach to 1f,
                    (if (move.melodySwap) (approach + eqRamp).coerceAtMost(early) else early) to
                        if (move.melodySwap) .25f else if (vocal) 1f else .80f,
                    fourthStage to if (move.melodySwap) .05f else if (vocal) .90f else .42f,
                    release to if (move.melodySwap) 0f else .22f))
                else -> smoothBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, listOf(
                    0.0 to 0f, early to if (vocal) .22f else .45f, strike to .90f, release to 1f))
            })
            add(if (out) smoothBand(Vc109LaneKind.LR4_AIR_GAIN, listOf(0.0 to 1f, thirdStage to .88f, release to .52f))
            else smoothBand(Vc109LaneKind.LR4_AIR_GAIN, listOf(0.0 to .18f, early to .68f, thirdStage to .90f, release to 1f)))
            // Organic Signal-Derived Swell + capped velvet air riser (smooth S-curve rise & 45 ms breath taper).
            if (out && tensionDrop) add(smoothBand(Vc109LaneKind.HARMONIC_RISER_LEVEL, listOf(
                0.0 to 0f,
                riserStart to 0f,
                (riserStart + (gapStart - riserStart) * .55) to .28f,
                (gapStart - .045).coerceAtLeast(riserStart) to .68f,
                gapStart to 0f,
                release to 0f,
            ), stepsPerSeg = 6))
        }
    }

    fun fader(deck: DeckTarget): EnvelopeLane {
        val out = deck == DeckTarget.OUT
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        fun add(time: Double, gain: Float) { points += time.coerceIn(0.0, release) to gain }
        fun addCosine(fromTime: Double, toTime: Double, fromGain: Float, toGain: Float, steps: Int = 8) {
            val t0 = fromTime.coerceIn(0.0, release)
            val t1 = toTime.coerceIn(t0, release)
            if (t1 - t0 <= 1e-4) {
                add(t1, toGain)
                return
            }
            for (s in 0..steps) {
                val u = s.toDouble() / steps
                val ease = 0.5 * (1.0 - cos(PI * u))
                add(t0 + (t1 - t0) * u, (fromGain + (toGain - fromGain) * ease).toFloat())
            }
        }
        when {
            atmosphericReset -> {
                if (out) {
                    add(approach, 1f)
                    addCosine((strike - 2 * beat).coerceAtLeast(approach), strike, 1f, 0f, steps = 12)
                } else {
                    add((strike - .025).coerceAtLeast(0.0), 0f)
                    addCosine((strike - .025).coerceAtLeast(0.0), (strike + .025).coerceAtMost(release), 0f, 1f, steps = 8)
                }
            }
            tensionDrop -> {
                if (out) {
                    add(rollStart, 1f)
                    addCosine((gapStart - .045).coerceAtLeast(rollStart), gapStart, .96f, 0f, steps = 8)
                } else {
                    val teaserStart = move.incomingLoopStartMixSec ?: hold
                    add(teaserStart, 0f)
                    if (move.incomingLoopStartSec != null) {
                        addCosine(teaserStart, secondStage, 0f, .58f, steps = 6)
                        addCosine(secondStage, (gapStart - .030).coerceAtLeast(secondStage), .58f, .72f, steps = 6)
                        addCosine((gapStart - .030).coerceAtLeast(secondStage), gapStart, .72f, .18f, steps = 6)
                        addCosine(strike - .015, (strike + .025).coerceAtMost(release), .18f, 1f, steps = 8)
                    } else {
                        add((strike - .015).coerceAtLeast(0.0), 0f)
                        addCosine((strike - .015).coerceAtLeast(0.0), (strike + .025).coerceAtMost(release), 0f, 1f, steps = 8)
                    }
                }
            }
            technique == DjTechnique.DROP_SWAP || move.nativeDrop || technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> {
                if (out) {
                    add((strike - .045).coerceAtLeast(approach), 1f)
                    addCosine((strike - .045).coerceAtLeast(approach), (strike + .025).coerceAtMost(release), 1f, 0f, steps = 8)
                } else {
                    val start = move.incomingLoopStartMixSec ?: hold
                    add(start, 0f)
                    if (move.nativeDrop) {
                        add((strike - .015).coerceAtLeast(start), 0f)
                        addCosine((strike - .015).coerceAtLeast(start), (strike + .025).coerceAtMost(release), 0f, 1f, steps = 8)
                    } else {
                        // Smooth equal-power rise up to 0.82 before strike (no -5.2 dB 0.55 cliff!).
                        val mid = maxOf(secondStage, start + .040).coerceAtMost((strike - .040).coerceAtLeast(start))
                        addCosine(start, mid, 0f, .64f, steps = 6)
                        addCosine(mid, (strike - .030).coerceAtLeast(mid), .64f, .82f, steps = 6)
                        addCosine((strike - .030).coerceAtLeast(mid), (strike + .025).coerceAtMost(release), .82f, 1f, steps = 6)
                    }
                }
            }
            muffle || loopRide || technique == DjTechnique.LR4_BASS_SWAP || technique == DjTechnique.ACAPELLA_RIDE -> {
                if (out) {
                    add(approach, 1f)
                    addCosine(approach, strike, 1f, .94f, steps = 6)
                    addCosine(strike, release, .94f, 0f, steps = 10)
                } else {
                    val start = move.incomingLoopStartMixSec ?: hold
                    add(start, 0f)
                    val mid = maxOf(secondStage, start + .040).coerceAtMost(strike)
                    addCosine(start, mid, 0f, .68f, steps = 6)
                    addCosine(mid, (strike - .025).coerceAtLeast(mid), .68f, .86f, steps = 6)
                    addCosine((strike - .025).coerceAtLeast(mid), (strike + .025).coerceAtMost(release), .86f, 1f, steps = 6)
                }
            }
            festival -> {
                val ride = when (technique) {
                    DjTechnique.STEM_MASHUP_VOCAL_OVER -> .86f
                    DjTechnique.STAGGERED_STEM_SHUFFLE -> .80f
                    DjTechnique.DOUBLE_DROP -> .85f
                    else -> 1f
                }
                if (out) {
                    add(hold, 1f)
                    addCosine(hold, secondStage, 1f, ride, steps = 6)
                    add(strike, ride)
                    addCosine(strike, release, ride, 0f, steps = 8)
                } else {
                    add(hold, 0f)
                    addCosine(hold, secondStage, 0f, .68f, steps = 6)
                    addCosine(secondStage, fourthStage, .68f, .92f, steps = 6)
                    addCosine(fourthStage, strike, .92f, 1f, steps = 4)
                }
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
        technique == DjTechnique.LOOP_ROLL_DROP_SLAM && gapStart - rollStart > .1 -> {
            val rollBeats = (gapStart - rollStart) / beat
            val schedule = if (rollBeats >= 11.5) listOf(4.0, 2.0, 1.0, .5) else listOf(2.0, 1.0, .5, .25)
            RollFxParams(
                enabled = true,
                startMixSec = rollStart,
                releaseMixSec = gapStart,
                beatSec = beat,
                totalBeats = rollBeats,
                scheduleBeats = schedule,
                hpfStartHz = 80f,
                hpfEndHz = 950f,
                boostDb = 0f,
            )
        }
        move.bedCarry != null && move.bedCarry.startMixMs / 1000.0 < release -> RollFxParams(
            enabled = true,
            startMixSec = move.bedCarry.startMixMs / 1000.0,
            releaseMixSec = release,
            beatSec = beat,
            totalBeats = (release - move.bedCarry.startMixMs / 1000.0) / beat,
            scheduleBeats = listOf(move.bedCarry.beats.toDouble()),
            hpfStartHz = 20f,
            hpfEndHz = 20f,
            boostDb = 0f,
            instrumentalBed = true,
        )
        else -> null
    }
}
