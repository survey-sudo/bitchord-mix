package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.FlangerFxParams
import com.music.bitchord.djmix.core.contracts.GateFxParams
import com.music.bitchord.djmix.core.contracts.PhaserFxParams
import com.music.bitchord.djmix.core.contracts.PumpFxParams
import com.music.bitchord.djmix.core.contracts.RollFxParams
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109AutomationLane
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.contracts.energyFraction
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment.ARRIVAL_LIFT_DB
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/** One measured phrase in mix seconds, carried in the existing frozen recipe parameters. */
internal data class MuffleWindow(val start: Double, val end: Double, val levelMatch: Double) {
    fun params(key: String) = mapOf("${key}StartSec" to start, "${key}EndSec" to end, "${key}LevelMatch" to levelMatch)

    companion object {
        const val BED = "muffleBed"
        const val REPLY = "muffleReply"
        fun read(params: Map<String, Double>, key: String): MuffleWindow? {
            val start = params["${key}StartSec"] ?: return null
            val end = params["${key}EndSec"] ?: return null
            val match = params["${key}LevelMatch"] ?: return null
            return MuffleWindow(start, end, match).takeIf { end > start && match.isFinite() && match > 0 }
        }
    }
}

internal class ClubEngineCurves(private val plan: TransitionPlanV1, private val move: Vc108Choreography,
    private val grooveStemMode: Boolean = false) {
    val approach = move.approachSeconds
    val release = plan.overlapDurationMs / 1000.0
    /** A three-phase craft blend (tease, landing, carry) owns its own curves when present. */
    val craft: CraftBlend? = move.craft
    // A zero-carry craft move lands on its release; the general fallback would move the strike early.
    val strike = ((plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0)
        .takeIf { it > approach && (it < release || (craft != null && it <= release)) }
        ?: (approach + (release - approach) * .75)
    val beat = plan.barDurationMs / 4000.0
    /**
     * Both voices are separate stems and do not overlap after A's exit: either B's waits for A's last word,
     * or A leaves on a fitted four-beat chop inside B's vocal gap. Past A's exit, what is left of A does not sing.
     */
    val voicesApart: Boolean = move.craft?.move == CraftMove.MARRIED && plan.recipeParams["craftVocalDuck"] == 1.0 &&
        move.vocalFinishOffsetMs != null &&
        (move.incomingVocalDelayMs >= move.vocalFinishOffsetMs || plan.recipeParams[VocalTakeoff.FITTED_PARAM] == 1.0) &&
        DeckTarget.entries.all { deck -> plan.requiredStems.any { it.deck == deck && it.stem == StemKind.VOCALS } }
    private val craftTiming = CraftTiming(strike, release, beat, plan.barDurationMs / 1000.0, BlendTempoClock.from(plan),
        loopStart = move.outgoingLoopStartMixSec ?: 0.0,
        voicesApart = voicesApart)
    val craftOutgoingFilter: EnvelopeKind? get() = craft?.let {
        CraftCurves.filter(DeckTarget.OUT, craftTiming, it, move.vocalForeground)?.kind
    }
    val craftIncomingFilter: EnvelopeKind? get() = craft?.let {
        CraftCurves.filter(DeckTarget.IN, craftTiming, it, move.vocalForeground)?.kind
    }
    val hold = plan.recipeParams["incomingHoldSec"] ?: approach
    /**
     * Planner-stamped feasible ownership centre; the musical strike still anchors faders/filters.
     * A persisted/hand-built stamp is honoured only where the incoming deck is already held
     * audible and the overlap is still running; anything else falls back to the strike, so a
     * plan can never swap bass before the incoming deck enters.
     */
    val bassExchangeSec = plan.recipeParams["bassExchangeSec"]
        ?.takeIf { it.isFinite() && it > 0.0 && it >= maxOf(hold, approach) && it < release } ?: strike
    private val duration = release - approach
    val codaEnd = move.outgoingCodaEndMs?.let { it / 1000.0 }?.takeIf { it > approach && it <= release }
    // signatureMove groups history only. These gestures now have their own audio.
    private val technique = if (move.technique in setOf(DjTechnique.BASS_TRADE, DjTechnique.HARMONIC_RISER))
        move.technique else move.technique.signatureMove
    val grooveDry = technique == DjTechnique.GROOVE_TRADE && !grooveStemMode
    val harmonicRiser = technique == DjTechnique.HARMONIC_RISER
    private val bed = technique == DjTechnique.INSTRUMENTAL_BED
    private val energy = energyFraction(plan.mixEnergy).toFloat()
    /** Planner stamp: false suppresses unearned riser/flanger lanes; absent keeps legacy direct-curve use. */
    private val dropPayoffVerified = plan.recipeParams[ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM]?.let { it != 0.0 } ?: true
    val muffle = move.incomingLoopStartSec != null || technique in setOf(DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.HOOK_INTERPOLATION_TEASE,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    val tensionDrop = technique in setOf(DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP, DjTechnique.HARMONIC_RISER, DjTechnique.LOOP_ROLL_DROP_SLAM,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    val dropSwap = technique == DjTechnique.DROP_SWAP
    val dropArrival = tensionDrop || dropSwap
    private val doubleDrop = technique == DjTechnique.DOUBLE_DROP
    /** Planner-stamped true double drop: verified stored drops on both decks (see ForbiddenFxGuard). */
    private val trueDD = doubleDrop && plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0

    /** Clashing-keys variant: B eases in muffled and bassless before the drop, A rides top-only after it. */
    private val clashDD = trueDD && plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM] == 1.0

    /** B stays muffled until the last beat while A's top sinks into a hall, and both open on the drop. */
    private val clashTunnel = clashDD && plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_TUNNEL_PARAM] == 1.0

    // Clashing-keys variant: both lead-ins are the owner's pick by ear (27 Dec). They run into the drop
    // without the half beat of air; everything that belongs to the drop (B's bass, the band boosts)
    // changes in the last [clashSnap] beats. After the strike the OUT filter keeps only the top end
    // (HPF 1.7 kHz rising to 5 kHz at the release).
    private val clashSnap = .12
    /** Planner found B singing through a loop roll: keep B closed until the slam (ClubEnginePlanner). */
    val rollIncomingClosed = technique == DjTechnique.LOOP_ROLL_DROP_SLAM &&
        plan.recipeParams["rollIncomingClosed"] == 1.0
    private val hookTease = technique == DjTechnique.HOOK_INTERPOLATION_TEASE
    /** The whole handover is one crossover sliding down the spectrum, dry: see [Vc108Choreography.longSweep]. */
    val longSweep = move.longSweep
    /**
     * A's own recorded fade-out carries the handover (see ClubEnginePlanner.naturalFadeOuts): A's gain is
     * never touched, no filter or isolator moves, and B only needs a gentle fade-in when it does not rise itself.
     */
    val naturalFadeOut = technique == DjTechnique.PHRASE_BLEND && plan.recipeParams["naturalFadeOut"] == 1.0
    /** A's audible tail is under 5 s: A alone gets a smooth reverb send, never an echo. */
    val naturalShortTail = naturalFadeOut && plan.recipeParams["naturalFadeShortTail"] == 1.0
    private val naturalFadeInB = naturalFadeOut && plan.recipeParams["naturalFadeInB"] == 1.0
    val landingTail = craft == null && !longSweep && !naturalFadeOut &&
        technique !in setOf(DjTechnique.BREATH_CROSSFADE, DjTechnique.CLEAN_PHRASE_HANDOVER)
    val incomingHallReturn = if (landingTail) .12f + .08f * energy else 0f
    val tensionHz = if (doubleDrop) 700f else if (dropSwap) 900f + 450f * energy else if (dropArrival) 1500f + 500f * energy else 750f + 250f * energy
    val loopRide = technique == DjTechnique.LOOP_EXTEND_RIDE
    /** Beat-matched EQ blend: B in under A, bass swap over one beat at [strike], A high-passed out. */
    val phraseBlend = technique == DjTechnique.PHRASE_BLEND
    private val structuralExchange = technique == DjTechnique.CLEAN_PHRASE_HANDOVER &&
        plan.recipeParams["structuralPhraseExchange"] == 1.0
    private val briefStructuralRise = structuralExchange && plan.recipeParams["structuralBriefRise"] == 1.0
    /** Where A's closing high-pass starts: its last four bars, never before the bass swap. */
    private val blendHighPassStart = maxOf(strike, release - 16 * beat)
    /**
     * Wide-BPM native handover (no shared tempo clock) of the three moves that have to carry A's phrase tail
     * across a large tempo jump with B held until one beat before the strike. Beat-matched blends, rolls,
     * riser builds, dubs and the harmonic riser keep their own gestures.
     */
    val nativeBridge = move.nativeDrop && technique in setOf(DjTechnique.DOUBLE_DROP, DjTechnique.DROP_SWAP,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
    /** 0 at a ballad (E40 and below) rising to 1 at E85+; scales how club-like the bridge's build is. */
    private val bridgeClub = ((energy - .40f) / .45f).coerceIn(0f, 1f)
    val gapStart = (strike - minOf(beat * .125, .055)).coerceAtLeast(approach)
    val rollStart = (gapStart - 8 * beat).coerceAtLeast(approach)
    val riserStart = when {
        technique == DjTechnique.LOOP_ROLL_DROP_SLAM -> rollStart
        harmonicRiser -> maxOf(hold, approach) + (strike - maxOf(hold, approach)) * .5
        // B is held until a beat before the strike, so clamping by [hold] left the riser under one beat.
        nativeBridge -> maxOf(approach, strike - 8 * beat).coerceAtMost(strike)
        doubleDrop || dropSwap -> maxOf(hold, approach, strike - 8 * beat).coerceAtMost(strike)
        else -> (strike - 16 * beat).coerceAtLeast(approach)
    }
    val riserEnd = strike + minOf(.12, beat / 4)
    val tailEnd = release + (if (dropArrival) 8 else 6) * beat
    // An unheard/low-passed teaser cannot replace A's body. The strike is an
    // accent inside an ownership exchange, not a 35 ms full-band handover.
    val arrivalContinuity = !phraseBlend && !harmonicRiser && (dropArrival || hookTease || move.nativeDrop || muffle)
    private val audibleStart = (move.incomingLoopStartMixSec ?: hold).coerceIn(0.0, release)
    private val unmatchedNativeMuffle = technique == DjTechnique.MUFFLE_FILTER_OPEN && move.nativeDrop && !move.beatMatched &&
        move.incomingLoopStartSec == null && move.incomingLoopStartMixSec == null &&
        plan.recipeParams["${MuffleWindow.REPLY}StartSec"] == null
    private val unmatchedNativeArrival = technique in setOf(DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP) &&
        move.nativeDrop && !move.beatMatched &&
        move.incomingLoopStartSec == null && move.incomingLoopStartMixSec == null
    val arrivalStart = maxOf(approach, audibleStart,
        if (unmatchedNativeMuffle || unmatchedNativeArrival) approach else strike - beat
    ).coerceAtMost(release)
    val arrivalImpact = maxOf(strike, audibleStart).coerceAtMost(release)
    private val dropSwapTease = dropSwap && !move.nativeDrop && arrivalStart - audibleStart >= 3 * beat
    val arrivalEnd = minOf(release, arrivalImpact + (if (doubleDrop || muffle || dropSwapTease) 4 else 2) * beat)
    private val reply = if (technique == DjTechnique.MUFFLE_FILTER_OPEN)
        MuffleWindow.read(plan.recipeParams, MuffleWindow.REPLY)?.takeIf {
            it.start >= audibleStart && it.end <= arrivalStart
        } else null
    val hasMuffleReply: Boolean get() = reply != null
    private val bedWindow = reply?.let { answer ->
        MuffleWindow.read(plan.recipeParams, MuffleWindow.BED)?.takeIf {
            it.start >= audibleStart && it.end < answer.start
        }
    }

    // Native calibration may revise B's trim after planning. Preserve the local level relationship,
    // not a fader value computed against the tentative trim. Keep A carrying the bass through both.
    private fun MuffleWindow.inGain(backing: Boolean): Float {
        val ratio = if (backing) .39 else .62
        val limit = if (backing) .43 else .65
        return (levelMatch * ratio * 10.0.pow(-move.deckBAutoTrimDb / 20.0)).coerceIn(.18, limit).toFloat()
    }

    private fun MuffleWindow.pulse(rest: Float, level: Float): List<Pair<Double, Float>> {
        val edge = minOf(beat * .5, (end - start) / 3)
        return ramp(start, start + edge, rest, level) + ramp(end - edge, end, level, rest)
    }

    private val secondStage = approach + duration * .25
    private val thirdStage = approach + duration * .5
    private val fourthStage = approach + duration * .75
    /** B's quiet layer under A before an arrival (it needs a beat of runway to be heard). */
    private val arrivalLayer = if (hookTease) .48f else if (doubleDrop) .42f else .16f
    private val arrivalPreGain = if (arrivalStart - audibleStart.coerceAtMost(arrivalStart) >= beat) arrivalLayer else 0f
    /**
     * How much louder B's landing is than A's last bar (planner-measured, B trim applied).
     * 0 = level landing; 1 = B lands 12 dB or more above a mellow A.
     */
    private val climb = (((plan.recipeParams[ARRIVAL_LIFT_DB] ?: 0.0) - 3.0) / 9.0)
        .takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 0f
    /**
     * Beat-matched Drop Swaps with a multi-bar runway tease B's groove/instruments over the last
     * bars so B never teleports in from -24 dB on the final beat; loud landings (climb > 0) start
     * earlier and climb higher so energy builds smoothly instead of stepping at the strike.
     * Double drops, loop rolls, riser builds and hook teases keep their own gestures.
     */
    private val buildStart: Double? = when {
        !arrivalContinuity || !dropArrival || technique in setOf(DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM) ||
            doubleDrop || hookTease || arrivalPreGain <= 0f -> null
        dropSwapTease -> {
            val spanBeats = if (climb > 0f) 16.0 else 12.0
            maxOf(audibleStart + beat, if (climb > 0f) audibleStart + beat else secondStage, strike - spanBeats * beat)
                .takeIf { arrivalStart - it >= 2 * beat }
        }
        climb > 0f -> maxOf(audibleStart + beat, secondStage, strike - 16 * beat)
            .takeIf { arrivalStart - it >= 2 * beat }
        else -> null
    }
    private val buildGain = when {
        dropSwapTease -> .46f + (.68f - .46f) * climb
        else -> arrivalPreGain + (.55f - arrivalPreGain) * climb
    }
    private val drumSwap = shuffleDownbeat(hold + (strike - hold) * .66).coerceIn(hold, strike)
    private fun shuffleDownbeat(stage: Double): Double {
        val bar = 4 * beat
        val nearest = strike + round((stage - strike) / bar) * bar
        return nearest.takeIf { it - beat / 2 >= maxOf(approach, hold) && it + beat / 2 <= release } ?: stage
    }

    private val bassEdges = when (technique) {
        DjTechnique.DOUBLE_DROP -> listOf(strike)
        DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE ->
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

    /** Modulation carries through the strike and retires over the landing; gates release before the drop. */
    fun creativeFxLanes(): List<EnvelopeLane> {
        if (craft != null) return emptyList()
        if (trueDD) {
            // The scheduled two-bar chop (owner-approved, stamped plans only): 8ths in bar -3
            // deepening .45->.78, 16ths in bar -2 deepening .78->.95 (native sweep 2->4 at the
            // lane midpoint), then open air. Independent of the energy dial, unlike the swell.
            val barSec = 4 * beat
            val w0 = strike - 3 * barSec
            val mid = strike - 2 * barSec
            val w1 = strike - barSec
            if (w0 <= approach || w1 <= w0) return emptyList()
            val eps = minOf(.001, barSec / 100)
            // Under a clash lead-in B is audible in the chop's gaps: a light pulse, not a hard cut.
            val depth = if (clashDD) .4f else 1f
            val points = (listOf(0.0 to 0f, (w0 - eps) to 0f) + ramp(w0, mid, .45f * depth, .78f * depth) +
                ramp(mid, w1, .78f * depth, .95f * depth) + listOf((w1 + eps) to 0f))
                .toMap().toList().sortedBy { it.first }
            return listOf(EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GATE_DEPTH,
                points.map { it.first }, points.map { it.second }))
        }
        val end = strike - minOf(.040, beat / 8)
        val retireEnd = minOf(release, strike + 4 * beat)
        if (end <= approach || energy <= 0f) return emptyList()
        fun swell(kind: EnvelopeKind, deck: DeckTarget, peak: Float, finalBeats: Int? = null): EnvelopeLane? {
            val start = maxOf(approach, if (deck == DeckTarget.IN) move.incomingLoopStartMixSec ?: hold else 0.0,
                finalBeats?.let { strike - it * beat } ?: approach)
            if (peak <= 0f || end - start < .120) return null
            if (kind != EnvelopeKind.GATE_DEPTH && retireEnd <= strike) return null
            val top = end - minOf(2 * beat, (end - start) * .35)
            val landing = if (kind == EnvelopeKind.GATE_DEPTH) ramp(top, end, peak, 0f) else
                ramp(top, strike, peak, peak * .8f) + ramp(strike, retireEnd, peak * .8f, 0f)
            val points = (listOf(0.0 to 0f) + ramp(start, top, 0f, peak) + landing)
                .toMap().toList().sortedBy { it.first }
            return EnvelopeLane(deck, kind, points.map { it.first }, points.map { it.second })
        }
        // Thresholds affect depth continuously; eligibility never changes with energy.
        val groove = ((energy - .55f) / .45f).coerceIn(0f, 1f)
        val tension = ((energy - .70f) / .30f).coerceIn(0f, 1f)
        return listOfNotNull(
            if (technique in setOf(DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.STAGGERED_STEM_SHUFFLE) && dropPayoffVerified)
                swell(EnvelopeKind.FLANGER_WET, DeckTarget.OUT, energy * (.22f + .20f * energy)) else null,
            if (technique in setOf(DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.HOOK_INTERPOLATION_TEASE))
                swell(EnvelopeKind.PHASER_WET, DeckTarget.OUT, energy * (.12f + .22f * energy)) else null,
            if (technique in setOf(DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.DOUBLE_DROP,
                    DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_EXTEND_RIDE))
                swell(EnvelopeKind.PUMP_DEPTH,
                    if (technique == DjTechnique.STEM_MASHUP_VOCAL_OVER) DeckTarget.IN else DeckTarget.OUT,
                    groove * (.20f + .25f * groove)) else null,
            if (technique in setOf(DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP))
                swell(EnvelopeKind.GATE_DEPTH, DeckTarget.OUT, tension * (.35f + .20f * tension), finalBeats = 8) else null,
            if (harmonicRiser) {
                val start = maxOf(approach, hold + (strike - hold) * .75)
                if (end - start >= .120) {
                    val top = minOf(hold + (strike - hold) * .875, (start + end) * .5)
                    val points = (listOf(0.0 to 0f) + ramp(start, top, 0f, .95f * energy) +
                        ramp(top, end, .95f * energy, 0f)).toMap().toList().sortedBy { it.first }
                    EnvelopeLane(DeckTarget.OUT, EnvelopeKind.GATE_DEPTH, points.map { it.first }, points.map { it.second })
                } else null
            } else null,
        )
    }

    fun creativeFxParams(): ScriptFxParams {
        val lanes = creativeFxLanes().associateBy { it.kind }
        return ScriptFxParams(
            flanger = lanes[EnvelopeKind.FLANGER_WET]?.let { FlangerFxParams(enabled = true, deck = it.deck,
                lfoCyclesPerBars = 1.0, lfoHz = 1.0 / (4 * beat), depthSec = .0018,
                feedback = .30f, wetPeak = it.values.max(), stereoOffsetDeg = 90f) },
            phaser = lanes[EnvelopeKind.PHASER_WET]?.let { PhaserFxParams(enabled = true, deck = it.deck,
                stages = 6, rateBeats = 8.0, depth = .45f, feedback = .30f, wetPeak = it.values.max()) },
            pump = lanes[EnvelopeKind.PUMP_DEPTH]?.let { PumpFxParams(enabled = true, deck = it.deck,
                beatSec = beat, fullBand = true) },
            gate = lanes[EnvelopeKind.GATE_DEPTH]?.let { GateFxParams(enabled = true, deck = it.deck,
                beatSec = beat, divisionStepsPerBeat = if (harmonicRiser) 4f else 2f, depthPeak = it.values.max(), rampBars = 2.0) },
        )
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

    /**
     * A straight blend's single bass swap breathes, the way Apple's AutoMix hands over (owner's
     * reference clips 2 and 7): A's low end leaves about 2 s (2-4 whole beats) before the strike and
     * B's bass lands on it into a clean low end, instead of the two basses trading at the strike.
     * Peak moves, loops, stem and isolator moves keep their exchange as authored.
     */
    private val bassBreath get() = (2.0 / beat).roundToInt().coerceIn(2, 4) * beat

    /** Centre of A's bass leaving a phrase blend, never before B is audible. */
    private val breathStart get() = (strike - bassBreath).coerceAtLeast(hold.coerceAtMost(strike) + beat / 2)

    /** Mix seconds where a phrase blend has no bass of its own, or null when there is no breath. */
    internal val breathWindow: ClosedFloatingPointRange<Double>?
        get() = if (phraseBlend && !longSweep && !naturalFadeOut && move.sparseBridgeDeck != DeckTarget.IN && strike - breathStart >= beat)
            breathStart..strike else null

    private fun swapPoints(center: Double, widthBeats: Double, from: Float, to: Float) = exchange(
        (center - beat * widthBeats / 2).coerceAtLeast(0.0),
        (center + beat * widthBeats / 2).coerceAtMost(release), from, to,
    )

    private fun low(deck: DeckTarget): Vc109AutomationLane {
        val out = deck == DeckTarget.OUT
        val low = Vc109LaneKind.LR4_LOW_GAIN
        craft?.let { return band(low, *CraftCurves.low(deck, craftTiming, it, bassExchangeSec).toTypedArray()) }
        if (move.sparseBridgeDeck == DeckTarget.IN) {
            val start = strike - beat / 2
            return band(low, 0.0 to if (out) 1f else 0f,
                *exchange(start, strike, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        if (phraseBlend) {
            // One bass line at a time: B's bass is held off until the swap and arrives over a beat
            // centred on the strike (B's drop or main section, when it has one). A's bass leaves a
            // breath earlier (see [bassBreath]), never before B is audible.
            val at = if (out) breathStart else strike
            val kept = move.bassBreathFloor.coerceIn(0f, 1f)
            if (out && kept > 0f && breathWindow != null) {
                // A bass-led song has little else to hold the level: part of its bass stays until B's lands.
                return band(low, 0.0 to 1f, *swapPoints(at, 1.0, 1f, kept).toTypedArray(),
                    *swapPoints(strike, 1.0, kept, 0f).toTypedArray(), release to 0f)
            }
            return band(low, 0.0 to if (out) 1f else 0f,
                *swapPoints(at, 1.0, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        if (bed || technique == DjTechnique.BASS_TRADE || technique == DjTechnique.GROOVE_TRADE) {
            return band(low, 0.0 to if (out) 1f else 0f,
                *swapPoints(strike, .25, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        move.soleBassOwner?.let { owner ->
            val owned = if (deck == owner) 1f else 0f
            val openingEnd = minOf(beat * .5, release * .5)
            return band(low, *exchange(0.0, openingEnd, if (out) 1f else owned, owned).toTypedArray(),
                *exchange(maxOf(openingEnd, release - 4 * beat), release, owned, if (out) 0f else 1f).toTypedArray())
        }
        if (arrivalContinuity) {
            if (technique == DjTechnique.DUB_ECHO_FREEZE && !move.beatMatched) {
                val start = maxOf(hold, strike - 2 * beat).coerceAtMost(strike)
                val end = minOf(release, strike + 2 * beat).coerceAtLeast(start)
                return band(low, 0.0 to if (out) 1f else 0f,
                    *exchange(start, end, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                    release to if (out) 0f else 1f)
            }
            if (clashDD && !out) return band(low, 0.0 to 0f, strike - clashSnap * beat to 0f, strike to 1f, release to 1f)
            if (trueDD) {
                // Bass only from the incoming song. The exchange finishes inside the
                // silent half beat (both faders 0 there), so B's bass is fully open
                // on the first kick instead of arriving a quarter beat late.
                val from = if (out) 1f else 0f
                val exFrom = strike - beat / 2
                val exTo = strike - .02 * beat
                return band(low, 0.0 to from, exFrom to from,
                    *exchange(exFrom, exTo, from, 1f - from).toTypedArray(),
                    release to 1f - from)
            }
            if (audibleStart >= strike) {
                if (!out) return band(low, 0.0 to 1f)
                return band(low, 0.0 to 1f, arrivalImpact to 1f,
                    *exchange(arrivalImpact, minOf(release, arrivalImpact + beat / 2), 1f, 0f).toTypedArray(), release to 0f)
            }
            val start = maxOf(arrivalStart, arrivalImpact - beat / 2)
            return band(low, 0.0 to if (out) 1f else 0f,
                *exchange(start, arrivalImpact, if (out) 1f else 0f, if (out) 0f else 1f).toTypedArray(),
                release to if (out) 0f else 1f)
        }
        val exchanges = (move.bassEdges?.map { it.mixMs / 1000.0 } ?: if (move.bassSwap || muffle || loopRide ||
            technique in setOf(DjTechnique.LR4_BASS_SWAP, DjTechnique.SPLIT_MID_SWEEP, DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.ACAPELLA_RIDE,
                DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)) bassEdges else emptyList())
            .ifEmpty { if (technique in setOf(DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE))
                bassEdges else emptyList() }
            .filter { it > 0.0 && it < release }.distinct().sorted()
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        var aOwns = true
        val breath = if (exchanges.size == 1 && technique.family == DjArchetypeFamily.CLEAN_PHRASE_HANDOVER) bassBreath else 0.0
        for ((index, center) in exchanges.withIndex()) {
            val before = exchanges.getOrNull(index - 1) ?: 0.0
            val after = exchanges.getOrNull(index + 1) ?: release
            val halfWidth = minOf(beat / 8, (center - before) / 2, (after - center) / 2)
            val at = if (out && breath > 0.0) (center - breath).coerceAtLeast(maxOf(hold, before) + halfWidth) else center
            points += swapPoints(at, 2 * halfWidth / beat, if (out == aOwns) 1f else 0f, if (out == aOwns) 0f else 1f)
            aOwns = !aOwns
        }
        if (aOwns) points += exchange(maxOf(points.last().first, hold, release - 4 * beat), release,
            if (out) 1f else 0f, if (out) 0f else 1f)
        points += release to if (out) 0f else 1f
        return band(low, *points.toTypedArray())
    }

    fun drumTrade(deck: DeckTarget): EnvelopeLane? {
        if (technique == DjTechnique.GROOVE_TRADE && grooveStemMode) {
            val points = if (deck == DeckTarget.OUT) listOf(0.0 to 1f) + swapPoints(drumSwap, .12, 1f, 0f) + (release to 0f)
                else listOf(0.0 to 1f, release to 1f)
            return EnvelopeLane(deck, EnvelopeKind.STEM_DRUMS, points.map { it.first }, points.map { it.second })
        }
        if (technique != DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) return null
        val lane = low(deck)
        return EnvelopeLane(deck, EnvelopeKind.STEM_DRUMS, lane.timesSec, lane.values)
    }

    /** vc94 C1: drums arrive first; accompaniment opens at the bass swap, voice follows. */
    fun grooveBacking(): List<EnvelopeLane> {
        if (technique != DjTechnique.GROOVE_TRADE || !grooveStemMode) return emptyList()
        val after = strike + (release - strike) * .5
        return listOf(
            EnvelopeLane(DeckTarget.IN, EnvelopeKind.STEM_OTHER, listOf(0.0, drumSwap, strike, release).distinct(),
                listOf(0f, 0f, 1f, 1f)),
            EnvelopeLane(DeckTarget.IN, EnvelopeKind.STEM_VOCALS, listOf(0.0, strike, after, release), listOf(0f, 0f, 1f, 1f)),
        )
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
        if (naturalFadeOut) return null
        if (craft != null) return craftFilterLane(deck, handover)
        if (longSweep) return crossoverLane(out, handover)
        // SPLIT_MID owns its native sweep. An HPF envelope would overwrite that
        // gesture (or be refused for disagreeing with the declared filter mode).
        if (out && technique == DjTechnique.SPLIT_MID_SWEEP) return null
        val anchors: List<Pair<Double, Float>>
        val kind: EnvelopeKind
        if (out && phraseBlend) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            anchors = listOf(0.0 to 20f, blendHighPassStart to 20f, release to 700f)
        } else if (grooveDry || harmonicRiser) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            anchors = if (grooveDry) {
                if (out) listOf(0.0 to 20f, drumSwap to 20f, release to 800f)
                else listOf(0.0 to 320f, drumSwap to 320f, strike to 20f, handover to 20f)
            } else {
                if (out) listOf(0.0 to 20f, riserStart to 20f, strike to 1200f, release to 1200f)
                else listOf(0.0 to 350f, hold to 350f, strike to 20f, handover to 20f)
            }
        } else if (!out && doubleDrop && clashDD) {
            // Muffled from its first note, fully open from the strike.
            kind = EnvelopeKind.LOW_PASS_HZ
            val bar = 4 * beat
            anchors = listOf(0.0 to 350f) + (if (clashTunnel) listOf(
                (strike - 2 * bar) to 350f, (strike - bar) to 520f, (strike - beat) to 1100f,
                (strike - clashSnap * beat) to 2600f)
            else listOf(
                (strike - 8 * bar) to 350f, (strike - 4 * bar) to 700f, (strike - 2 * bar) to 1800f,
                (strike - bar) to 4200f, (strike - beat) to 7500f, (strike - clashSnap * beat) to 9500f)) +
                listOf(strike to 20000f, handover to 20000f)
        } else if (!out && doubleDrop) {
            kind = EnvelopeKind.LOW_PASS_HZ
            val start = audibleStart.coerceAtMost(strike)
            val runway = (strike - start).coerceAtLeast(0.0)
            anchors = when {
                trueDD -> listOf(0.0 to 350f, start to 350f,
                    (strike - 16 * beat) to 1100f, (strike - 4 * beat) to 4500f,
                    (strike - 2 * beat) to 7000f, strike to 20000f, handover to 20000f)
                runway >= 4 * beat -> {
                    val teaseStart = maxOf(start, strike - 16 * beat)
                    val teaseMid = teaseStart + (strike - teaseStart) * .5
                    val preStrike = maxOf(teaseStart, strike - 2 * beat)
                    listOf(0.0 to 1800f, start to 1800f) +
                        (if (teaseStart > start + .02) listOf(teaseStart to 2400f) else emptyList()) +
                        listOf(teaseMid to 5500f, preStrike to 11500f, strike to 20000f, handover to 20000f)
                }
                runway > beat + .02 ->
                    listOf(0.0 to 1800f, start to 1800f, strike - beat to 7500f, strike to 20000f, handover to 20000f)
                runway > .02 -> listOf(0.0 to 1800f, start to 1800f, strike to 20000f, handover to 20000f)
                else -> listOf(0.0 to 1800f, minOf(handover, start + beat * .5) to 20000f, handover to 20000f)
            }
        } else if (!out && reply != null) {
            kind = EnvelopeKind.LOW_PASS_HZ
            fun open(window: MuffleWindow, hz: Float) = with(window) {
                val edge = minOf(beat * .5, (end - start) / 3)
                listOf(start to 1500f, start + edge to hz, end - edge to hz, end to 1800f)
            }
            anchors = listOf(0.0 to 450f, audibleStart to 450f) +
                bedWindow?.let { open(it, 8500f) }.orEmpty() + open(reply, 8000f) +
                listOf(arrivalStart to 1800f, arrivalImpact to 12000f, arrivalEnd to 20000f, handover to 20000f)
        } else if (!out && arrivalContinuity) {
            kind = EnvelopeKind.LOW_PASS_HZ
            val startHz = if (muffle) 450f else if (dropSwapTease) 2200f else 2000f
            // Let a real precursor introduce the spectrum before its downbeat.
            // When B starts on the strike, keep A while this opening completes.
            val openHz = if (muffle) 1800f else 4000f
            // A building arrival opens B's filter with its fader (classic filter build).
            val builtHz = if (dropSwapTease) 6800f + 3700f * climb else startHz + (if (muffle) 3500f else 5000f) * climb
            // A wide-tempo native handover holds B silent until just before the strike so two beats never
            // clash, and its overlap releases right after it, so B opened from silence to full band within
            // about half a second (vc150 owner flag, 85->120 BPM Split-Mid Filter Sweep "jumpscare"). A is
            // gone after the strike: B arrives muffled there and opens over one of its own bars instead.
            // Drop arrivals and muffle moves keep their own openings.
            val inBar = 4 * (plan.recipeParams["incomingBeatSec"] ?: beat)
            val squeezed = !move.beatMatched && move.nativeDrop && !dropArrival && !muffle && buildStart == null &&
                reply == null && arrivalImpact - minOf(audibleStart, arrivalStart) < inBar
            val openedAt = (arrivalImpact + inBar).coerceAtMost(handover)
            anchors = if (rollIncomingClosed) {
                // B stays muffled until the slam, then opens with the arrival that follows it.
                listOf(0.0 to startHz, arrivalImpact to startHz, arrivalEnd to 20000f, handover to 20000f)
            } else if (squeezed && openedAt > arrivalImpact + .02) {
                listOf(0.0 to startHz, minOf(audibleStart, arrivalStart) to startHz, arrivalImpact to openHz,
                    openedAt to 20000f) + (if (handover > openedAt + 1e-6) listOf(handover to 20000f) else emptyList())
            } else listOf(0.0 to startHz, minOf(audibleStart, arrivalStart) to startHz) +
                (buildStart?.let { listOf(it to startHz) } ?: emptyList()) + listOf(
                arrivalStart to if (buildStart != null) maxOf(openHz, builtHz) else openHz,
                arrivalImpact to 12000f, arrivalEnd to 20000f, handover to 20000f)
        } else if (out && nativeBridge) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            // A is the only deck for most of this blend and B enters at a very different tempo: clear its
            // sub/bass progressively over the last six beats instead of cutting it dry at the strike. A ballad
            // keeps its warm body (240 Hz at the strike); a club mix clears to ~500 Hz.
            val hpfStart = maxOf(approach, strike - 6 * beat)
            val midHz = 90f + 90f * bridgeClub
            val strikeHz = 240f + 260f * bridgeClub
            val endHz = if (energy <= .45f) 480f else tensionHz
            anchors = listOf(0.0 to 20f, hpfStart to 20f, (hpfStart + (strike - hpfStart) * .5) to midHz,
                strike to strikeHz, release to endHz)
        } else if (out && doubleDrop) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            val hpfStart = maxOf(approach, strike - beat * .5)
            anchors = if (clashDD) listOf(0.0 to 20f) + (if (clashTunnel) listOf((strike - beat * .5) to 20f)
                else listOf((strike - 16 * beat) to 20f, (strike - 14 * beat) to 60f, (strike - 8 * beat) to 220f,
                    (strike - 4 * beat) to 480f, (strike - beat) to 950f)) +
                listOf(strike to 1700f, (strike + 32 * beat) to 2300f, release to 5000f)
            else if (trueDD) listOf(0.0 to 20f, (strike - beat * .5) to 20f, strike to 190f,
                (strike + 16 * beat) to 350f, release to 700f)
            else if (hpfStart < strike - .02) {
                listOf(0.0 to 20f, hpfStart to 20f, strike to 320f, release to 700f)
            } else {
                listOf(0.0 to 20f, strike to 20f, minOf(release, strike + beat * .5) to 320f, release to 700f)
            }
        } else if (out && technique == DjTechnique.RISER_BUILD_DROP) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            // Clear sub/low masking for the synthesized build, but retain A's
            // mid-body to carry beat one. The high sweep belongs to its retirement,
            // not the build: 1.5--2 kHz at strike hollows the only established deck.
            val buildSpan = strike - riserStart
            anchors = listOf(0.0 to 20f, riserStart to 20f,
                (riserStart + buildSpan * .5) to 160f, strike to 320f,
                arrivalEnd to tensionHz, release to tensionHz)
        } else if (out && arrivalContinuity) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            // Build tension above the sub without hollowing the only audible
            // deck. Bass ownership trades separately; the body retires with B.
            anchors = listOf(0.0 to 20f, arrivalImpact to 20f, arrivalEnd to tensionHz, release to tensionHz)
        } else if (out && (loopRide || move.harmonicWash || technique == DjTechnique.LR4_BASS_SWAP)) {
            kind = EnvelopeKind.HIGH_PASS_HZ
            val from = when {
                technique == DjTechnique.LOOP_ROLL_DROP_SLAM -> rollStart
                dropArrival -> maxOf(approach, strike - 4 * beat)
                else -> approach
            }
            val end = when {
                doubleDrop -> maxOf(approach, strike - beat * .75)
                dropArrival -> gapStart
                loopRide -> release
                else -> strike
            }
            val bottom = if (loopRide) 80f else 20f
            anchors = listOf(0.0 to 20f, from.coerceIn(minOf(end, beat / 2), end) to bottom, end to tensionHz) +
                (if (doubleDrop) listOf(strike to 90f) else emptyList()) + (release to tensionHz)
        } else return null
        // Two anchors a rounding error apart are one moment. Subdividing that gap repeats a time, and the
        // build refuses the whole mix for it.
        val sorted = anchors.associate { it.first.coerceIn(0.0, if (out) release else handover) to it.second }
            .toList().sortedBy { it.first }.fold(emptyList<Pair<Double, Float>>()) { kept, next ->
                if (kept.isNotEmpty() && next.first - kept.last().first < 1e-6)
                    kept.dropLast(1) + (kept.last().first to next.second) else kept + next
            }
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
     * A's low-pass and B's high-pass follow the same cutoff from 20 kHz down, so the pair always adds up to one
     * full-range song: B's hats come in first, then its voice and chords, while A darkens underneath. The cutoff
     * falls quickly at first and slowly near the end, leaving A's bass line alone until the last beat, when it
     * changes hands for B's landing.
     */
    private fun craftFilterLane(deck: DeckTarget, handover: Double): EnvelopeLane? {
        val blend = craft ?: return null
        if (CraftCurves.effectiveMove(blend) == CraftMove.CROSSING_FILTERS) {
            return crossoverLane(deck == DeckTarget.OUT, handover)
        }
        val spec = CraftCurves.filter(deck, craftTiming, blend, move.vocalForeground) ?: return null
        val points = spec.points.map { it.first.coerceIn(0.0, release) to it.second }
            .toMap().toList().sortedBy { it.first }
        return EnvelopeLane(deck, spec.kind, points.map { it.first }, points.map { it.second })
    }

    private fun crossoverLane(out: Boolean, handover: Double): EnvelopeLane {
        val blend = craft
        if (blend != null && CraftCurves.effectiveMove(blend) == CraftMove.CROSSING_FILTERS) {
            val deck = if (out) DeckTarget.OUT else DeckTarget.IN
            val spec = CraftCurves.filter(deck, craftTiming, blend, move.vocalForeground)
            if (spec != null) {
                val points = spec.points.map { it.first.coerceIn(0.0, release) to it.second }
                    .toMap().toList().sortedBy { it.first }
                return EnvelopeLane(deck, spec.kind, points.map { it.first }, points.map { it.second })
            }
        }
        val start = hold.coerceAtMost(strike)
        val swap = (strike - beat).coerceAtLeast(start)
        val end = if (out) release else maxOf(handover, strike)
        val points = mutableListOf(0.0 to OPEN_HZ)
        for (step in 0..CROSSOVER_STEPS) {
            val u = step / CROSSOVER_STEPS.toDouble()
            val hz = OPEN_HZ + (CROSSOVER_FLOOR_HZ - OPEN_HZ) * (1 - (1 - u) * (1 - u)).toFloat()
            points += (start + (swap - start) * u) to hz
        }
        if (out) points += end to CROSSOVER_FLOOR_HZ
        else {
            for (step in 1..16) points += (swap + (strike - swap) * step / 16) to
                (CROSSOVER_FLOOR_HZ * (20f / CROSSOVER_FLOOR_HZ).toDouble().pow(step / 16.0)).toFloat()
            points += end to 20f
        }
        val lane = points.toMap().toList().sortedBy { it.first }
        return EnvelopeLane(if (out) DeckTarget.OUT else DeckTarget.IN,
            if (out) EnvelopeKind.LOW_PASS_HZ else EnvelopeKind.HIGH_PASS_HZ, lane.map { it.first }, lane.map { it.second })
    }

    private fun craftRackLanes(deck: DeckTarget): List<Vc109AutomationLane> {
        val blend = craft ?: return emptyList()
        val curves = CraftCurves.bandCurves(deck, craftTiming, blend, move.vocalForeground,
            plan.recipeParams["phraseDrumLead"] == 1.0, bassExchangeSec)
        val bands = listOf(Vc109LaneKind.LR4_LOW_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN,
            Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN).map { kind ->
            val points = curves.getValue(kind)
            band(kind, *points.toTypedArray())
        }
        if (deck != DeckTarget.OUT || blend.move != CraftMove.HOOK_BUILD_DROP) return bands
        return bands + CraftCurves.flangerLanes(craftTiming, blend).map { (kind, points) ->
            band(kind, *points.toTypedArray())
        }
    }

    fun rackLanes(deck: DeckTarget): List<Vc109AutomationLane> {
        val out = deck == DeckTarget.OUT
        if (craft != null) return craftRackLanes(deck)
        // The crossover does all of the spectral work; the bands stay open.
        if (naturalFadeOut && !longSweep && release > NATURAL_BASS_SWAP_SEC) {
            // A fades exactly as recorded and B is not beat-matched to it, so two basses would only beat against each
            // other: B's stays tucked until A's is gone, then the bass changes hands once. Every other band is open.
            val swap = (plan.recipeParams["naturalFadeBassSwapSec"] ?: (release / 2)).coerceIn(0.0, release - NATURAL_BASS_SWAP_SEC)
            val low = (0..8).map { step ->
                val angle = step / 8.0 * PI / 2
                swap + NATURAL_BASS_SWAP_SEC * step / 8 to
                    (if (out) cos(angle) else maxOf(NATURAL_BASS_TUCKED.toDouble(), sin(angle))).toFloat()
            }
            val lowPoints = listOf(0.0 to if (out) 1f else NATURAL_BASS_TUCKED) + low + (release to if (out) 0f else 1f)
            return listOf(band(Vc109LaneKind.LR4_LOW_GAIN, *lowPoints.toTypedArray())) +
                listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN)
                    .map { band(it, 0.0 to 1f, release to 1f) }
        }
        if (longSweep || naturalFadeOut) return listOf(Vc109LaneKind.LR4_LOW_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN,
            Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN).map { band(it, 0.0 to 1f, release to 1f) }
        val shuffle = technique == DjTechnique.STAGGERED_STEM_SHUFFLE
        val vocal = shuffle || technique == DjTechnique.STEM_MASHUP_VOCAL_OVER || technique == DjTechnique.ACAPELLA_RIDE
        val early = if (shuffle) secondStage else (approach + duration * .25).coerceAtLeast(hold)
        val layer = if (vocal || dropArrival) .37f else .68f
        // The complementary faders own the body exchange. Multiplying another
        // body-band fade into it causes a hole followed by a bright level jump.
        val lateArrival = dropArrival || move.nativeDrop || hold >= arrivalStart - beat
        val melodyStart = maxOf(approach, hold, move.incomingLoopStartMixSec ?: hold).coerceAtMost(strike)
        fun shuffleBand(kind: Vc109LaneKind, to: Float, end: Float): Vc109AutomationLane {
            val from = if (out) 1f else 0f
            val center = if (out && move.melodySwap) maxOf(shuffleDownbeat(fourthStage), melodyStart + beat / 2)
                else shuffleDownbeat(fourthStage)
            return band(kind, 0.0 to from, *swapPoints(center, 1.0, from, to).toTypedArray(), release to end)
        }
        if (reply != null) {
            // B lends A the top rhythm, then A yields the melodic band for B's reply.
            // A remains the bass owner and neither voice is treated as an isolated stem.
            fun trade(kind: Vc109LaneKind, backing: Float, answer: Float): Vc109AutomationLane {
                val points = bedWindow?.pulse(1f, backing).orEmpty() + reply.pulse(1f, answer)
                return band(kind, 0.0 to 1f, *points.toTypedArray(), release to 1f)
            }
            return listOf(low(deck),
                trade(Vc109LaneKind.LR4_LOW_MID_GAIN, if (out) 1f else .45f, if (out) .80f else .85f),
                trade(Vc109LaneKind.LR4_HIGH_MID_GAIN, if (out) 1f else .34f, if (out) .26f else 1f),
                trade(Vc109LaneKind.LR4_AIR_GAIN, if (out) .78f else 1f, if (out) .70f else 1f))
        }
        if (phraseBlend) return phraseBlendBands(deck)
        if (codaEnd != null) return listOf(low(deck),
            band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, release to 1f),
            band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, release to 1f),
            band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, release to 1f))
        if (bed || technique == DjTechnique.BASS_TRADE || technique == DjTechnique.GROOVE_TRADE) {
            // vc94 S2/C1/C4: one low-band handover; the retained body retires after it.
            // C1's dry tier carves the midrange while the stem tier exchanges instruments.
            val after = strike + (release - strike) * .5
            val bodyEnd = when { technique == DjTechnique.BASS_TRADE -> .316f; grooveDry -> .316f; else -> 1f }
            return listOf(low(deck),
                if (out) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, after to 1f, release to bodyEnd)
                else band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, release to 1f),
                if (out) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, after to 1f, release to bodyEnd)
                else band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, release to 1f),
                if (out && technique == DjTechnique.BASS_TRADE) band(Vc109LaneKind.LR4_AIR_GAIN,
                    0.0 to 1f, strike to 1f, release to .398f)
                else band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, release to 1f))
        }
        return buildList {
            add(low(deck))
            if (arrivalContinuity) {
                if (doubleDrop && trueDD) {
                    // Approved-recipe band balance (M1 rebalance): lanes hold at 1.0 until
                    // the silent half beat and jump inside it, so nothing ramps through the
                    // build. Both faders sit at the headroom level on the beat, where the
                    // engine makeup is neutral; values below reproduce the approved
                    // A/B balance in 800-3000 Hz and highs-vs-bass (measured, S1/M1).
                    val barSec = 4 * beat
                    val at4 = strike + 4 * barSec
                    val at8 = strike + 8 * barSec
                    val airOpen = strike - .6 * beat
                    val snap = strike - clashSnap * beat
                    fun boosted(kind: Vc109LaneKind, atStrike: Float, at4v: Float, at8v: Float) =
                        band(kind, 0.0 to 1f, snap to 1f, strike to atStrike,
                            at4 to at4v, at8 to at8v, release to 1f)
                    /** The tunnel: this band of A sinks to [low] by the last beat, then carries the drop's top. */
                    fun sunk(kind: Vc109LaneKind, mid: Float, low: Float, atStrike: Float, at4v: Float, at8v: Float) =
                        band(kind, 0.0 to 1f, strike - 2 * barSec to 1f, strike - barSec to mid, strike - beat to low,
                            snap to low, strike to atStrike, at4 to at4v, at8 to at8v, release to 1f)
                    fun held(kind: Vc109LaneKind, v: Float) =
                        band(kind, 0.0 to 1f, airOpen to 1f, strike to v, at4 to v,
                            *ramp(at4, release, v, 1f).toTypedArray(), release to 1f)
                    if (out) {
                        if (clashDD) {
                            // A's low-mid is killed by the HPF lane; its top carries the lead
                            // over B's drop in the approved balance (2.5 -> 1 by the release).
                            add(band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, release to 1f))
                            if (clashTunnel) {
                                add(sunk(Vc109LaneKind.LR4_HIGH_MID_GAIN, .42f, .10f, 1.95f, 1.72f, 1.48f))
                                add(sunk(Vc109LaneKind.LR4_AIR_GAIN, .25f, .03f, 2.25f, 1.98f, 1.71f))
                            } else {
                                add(boosted(Vc109LaneKind.LR4_HIGH_MID_GAIN, 1.95f, 1.72f, 1.48f))
                                add(boosted(Vc109LaneKind.LR4_AIR_GAIN, 2.25f, 1.98f, 1.71f))
                            }
                        } else {
                            add(held(Vc109LaneKind.LR4_LOW_MID_GAIN, 1.585f))
                            add(held(Vc109LaneKind.LR4_HIGH_MID_GAIN, 1.585f))
                            add(held(Vc109LaneKind.LR4_AIR_GAIN, 1.585f))
                        }
                    } else {
                        if (clashDD) {
                            add(boosted(Vc109LaneKind.LR4_LOW_MID_GAIN, 1.77f, 1.70f, 1.53f))
                            add(boosted(Vc109LaneKind.LR4_HIGH_MID_GAIN, 1.77f, 1.70f, 1.53f))
                            add(boosted(Vc109LaneKind.LR4_AIR_GAIN, 2.30f, 2.21f, 1.99f))
                        } else {
                            add(held(Vc109LaneKind.LR4_LOW_MID_GAIN, 1.26f))
                            add(held(Vc109LaneKind.LR4_HIGH_MID_GAIN, .84f))
                            add(held(Vc109LaneKind.LR4_AIR_GAIN, 1.414f))
                        }
                    }
                } else if (doubleDrop) {
                    val preStart = audibleStart.coerceAtMost(strike)
                    val runway = (strike - preStart).coerceAtLeast(0.0)
                    val teaseStart = maxOf(preStart, strike - 16 * beat)
                    val preStrike = maxOf(teaseStart, strike - 2 * beat)
                    val carveFrom = maxOf(approach, strike - beat * .5)
                    val carveStart = if (carveFrom < strike - .02) carveFrom else strike
                    val carveTo = if (carveFrom < strike - .02) strike else minOf(release, strike + beat * .5)
                    if (out) {
                        val courtesyStart = maxOf(approach, preStart, strike - 8 * beat).takeIf {
                            runway >= 4 * beat && carveStart > it + .05
                        }
                        fun carve(pre: Float, mid: Float, end: Float) =
                            (listOf(0.0 to 1f) +
                                (if (courtesyStart != null) ramp(courtesyStart, carveStart, 1f, pre) + ramp(carveStart, carveTo, pre, mid)
                                else ramp(carveStart, carveTo, 1f, mid)) +
                                (if (release > carveTo + .01) ramp(carveTo, release, mid, end) else listOf(release to end)))
                                .toTypedArray()
                        add(band(Vc109LaneKind.LR4_LOW_MID_GAIN, *carve(.84f, .42f, .30f)))
                        add(band(Vc109LaneKind.LR4_HIGH_MID_GAIN, *carve(.88f, .56f, .42f)))
                        add(band(Vc109LaneKind.LR4_AIR_GAIN, *carve(.94f, .84f, .65f)))
                    } else if (runway >= 4 * beat) {
                        fun teaseBand(startVal: Float, preVal: Float) =
                            (listOf(0.0 to startVal, teaseStart to startVal) +
                                ramp(teaseStart, preStrike, startVal, preVal) +
                                ramp(preStrike, strike, preVal, 1f) +
                                listOf(release to 1f)).toTypedArray()
                        add(band(Vc109LaneKind.LR4_LOW_MID_GAIN, *teaseBand(.66f, .90f)))
                        add(band(Vc109LaneKind.LR4_HIGH_MID_GAIN, *teaseBand(.72f, .92f)))
                        add(band(Vc109LaneKind.LR4_AIR_GAIN, *teaseBand(.82f, 1f)))
                    } else if (preStart < strike - .02) {
                        val openStart = maxOf(preStart, strike - beat)
                        fun teaseBand(pre: Float) =
                            (listOf(0.0 to pre, openStart to pre) + ramp(openStart, strike, pre, 1f) +
                                listOf(release to 1f)).toTypedArray()
                        add(band(Vc109LaneKind.LR4_LOW_MID_GAIN, *teaseBand(.66f)))
                        add(band(Vc109LaneKind.LR4_HIGH_MID_GAIN, *teaseBand(.72f)))
                        add(band(Vc109LaneKind.LR4_AIR_GAIN, *teaseBand(.82f)))
                    } else {
                        for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN,
                            Vc109LaneKind.LR4_AIR_GAIN)) add(band(kind, 0.0 to 1f, release to 1f))
                    }
                } else if (dropSwap && arrivalStart < release - .02 && arrivalEnd > arrivalStart + .02) {
                    // Keep the peak exchange from stacking two fully open mid/high bodies.
                    // The bass ownership exchange remains independent and both faders retain
                    // their equal-power handover, so this sculpts the overlap without a mute.
                    val teaseAt = buildStart ?: audibleStart.coerceAtMost(arrivalStart)
                    if (out) {
                        for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN)) {
                            add(band(kind, 0.0 to 1f, arrivalStart to 1f,
                                arrivalImpact to .68f, arrivalEnd to .36f, release to .18f))
                        }
                        add(band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, arrivalStart to 1f,
                            arrivalImpact to .72f, arrivalEnd to .52f, release to .42f))
                    } else if (dropSwapTease) {
                        add(band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to .62f, teaseAt to .62f,
                            arrivalStart to .78f, arrivalImpact to .88f, arrivalEnd to 1f, release to 1f))
                        add(band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to .65f, teaseAt to .65f,
                            arrivalStart to .82f, arrivalImpact to .90f, arrivalEnd to 1f, release to 1f))
                        add(band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to .75f, teaseAt to .75f,
                            arrivalStart to .90f, arrivalImpact to .95f, arrivalEnd to 1f, release to 1f))
                    } else {
                        for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN)) {
                            add(band(kind, 0.0 to 1f, arrivalStart to .55f,
                                arrivalImpact to .82f, arrivalEnd to 1f, release to 1f))
                        }
                        add(band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, arrivalStart to .65f,
                            arrivalImpact to .90f, arrivalEnd to 1f, release to 1f))
                    }
                } else {
                    for (kind in listOf(Vc109LaneKind.LR4_LOW_MID_GAIN, Vc109LaneKind.LR4_HIGH_MID_GAIN,
                        Vc109LaneKind.LR4_AIR_GAIN)) add(band(kind, 0.0 to 1f, release to 1f))
                }
            } else {
            add(if (out && lateArrival) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, strike to 1f, release to .12f)
            else if (technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) low(deck).copy(kind = Vc109LaneKind.LR4_LOW_MID_GAIN)
            else if (shuffle) shuffleBand(Vc109LaneKind.LR4_LOW_MID_GAIN, if (out) .23f else .85f, if (out) .12f else 1f)
            else if (out) band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to 1f, early to 1f,
                (if (shuffle) thirdStage else strike) to if (vocal) .23f else .7f, release to .12f)
             else band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to if (technique == DjTechnique.LR4_BASS_SWAP) .708f else 0f,
                 early to if (technique == DjTechnique.LR4_BASS_SWAP) .708f else layer, strike to 1f, release to 1f))
            add(if (out && lateArrival) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, strike to 1f,
                *ramp(strike, release, 1f, if (move.melodySwap) 0f else .2f).toTypedArray())
            else if (shuffle) shuffleBand(Vc109LaneKind.LR4_HIGH_MID_GAIN, if (out) 0f else .85f, if (out) 0f else 1f)
            // A low-passed teaser cannot replace the outgoing melody yet. Exchange
            // its owner when the incoming filter opens, not at teaser approach.
            else if (out && move.melodySwap) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f,
                *when {
                    muffle -> ramp(maxOf(melodyStart, strike - beat / 2), minOf(release, strike + beat / 2), 1f, 0f)
                    // B only rises to the strike here. Taking A's melody at B's first sound left neither deck
                    // with one; it changes hands over the last beat instead.
                    technique == DjTechnique.CLEAN_PHRASE_HANDOVER && strike - melodyStart > beat ->
                        ramp(strike - beat, strike, 1f, 0f)
                    else -> ramp(melodyStart, minOf(release, melodyStart + beat), 1f, 0f)
                }.toTypedArray(),
                release to 0f)
            else if (out) band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 1f, approach to 1f,
                early to if (vocal) 1f else .75f,
                fourthStage to if (vocal) .9f else .36f, release to .2f)
            else band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to 0f, early to if (vocal) .15f else .38f,
                strike to 1f, release to 1f))
            add(if (out) band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to 1f, thirdStage to .86f, release to .48f)
            else band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to .12f, early to .65f, thirdStage to .88f, strike to 1f, release to 1f))
            }
            if (out && dropArrival && dropPayoffVerified) {
                val restrained = doubleDrop || dropSwap
                // The wide-BPM bridge has no beat-matched layer under A, so its riser is the build. It scales
                // with the energy dial from a warm breath on a ballad to a clear sweep in a club mix.
                val peak = when {
                    nativeBridge && restrained -> .08f + .44f * bridgeClub
                    nativeBridge -> .10f + .52f * bridgeClub
                    restrained -> .22f + .16f * energy
                    else -> .55f + .20f * energy
                }
                val atStrike = if (nativeBridge && restrained) .04f + .035f * bridgeClub else if (restrained) .05f else .075f
                val peakAt = maxOf(riserStart, strike - minOf(beat / 4, .12))
                // A short onset, then a sustained four-bar climb, not a faint
                // back-loaded hint. Other drop gestures retain their own curve.
                val climbPoints = when {
                    peakAt <= riserStart + .02 -> listOf(riserStart to 0f, strike to atStrike)
                    technique == DjTechnique.RISER_BUILD_DROP || nativeBridge -> {
                        val span = peakAt - riserStart
                        ramp(riserStart, riserStart + minOf(beat, span * .25), 0f, peak * .35f) + listOf(
                            (riserStart + span * .25) to peak * .60f,
                            (riserStart + span * .50) to peak * .80f,
                            (riserStart + span * .75) to peak * .95f, peakAt to peak)
                    }
                    else -> listOf(riserStart to 0f, (riserStart + (peakAt - riserStart) * .75) to peak * .45f, peakAt to peak)
                }
                val intoStrike = if (peakAt <= riserStart + .02) emptyList() else ramp(peakAt, strike, peak, atStrike)
                add(band(Vc109LaneKind.HARMONIC_RISER_LEVEL, 0.0 to 0f, *climbPoints.toTypedArray(),
                    *intoStrike.toTypedArray(),
                    *ramp(strike, riserEnd, atStrike, 0f).toTypedArray()))
            }
        }
    }

    /**
     * Phrase blend EQ. B arrives a little scooped (mids and highs eased in, so it sits under A rather
     * than on top of it) and is fully open by the swap. A keeps its mids and highs until the swap,
     * then gives them up gradually. Clashing keys move A's melody band out earlier.
     */
    fun phraseDrumLead(): List<EnvelopeLane> {
        if (plan.recipeParams["phraseDrumLead"] != 1.0 || release <= strike) return emptyList()
        if (!phraseBlend && craft == null) return emptyList()
        // Craft 7: B's drums alone own bars 0..7.5; tonal stems open across 7.5..8.25
        // (the last half bar before the landing through the first beat after it).
        val openStart = (strike - beat * 2).coerceAtLeast(0.0)
        val openEnd = minOf(release, strike + beat).coerceAtLeast(openStart)
        val times = listOf(0.0, openStart, openEnd).distinct()
        val values = times.map { t ->
            if (openEnd <= openStart + 1e-9) 1f
            else ((t - openStart) / (openEnd - openStart)).toFloat().coerceIn(0f, 1f)
        }
        return listOf(EnvelopeKind.STEM_VOCALS, EnvelopeKind.STEM_OTHER, EnvelopeKind.STEM_BASS).map { kind ->
            EnvelopeLane(DeckTarget.IN, kind, times, values)
        }
    }

    private fun phraseBlendBands(deck: DeckTarget): List<Vc109AutomationLane> {
        if (craft != null) return craftRackLanes(deck)
        val out = deck == DeckTarget.OUT
        val start = hold.coerceAtMost(strike)
        val firstHalf = start + (strike - start) * .5
        val melodyOut = if (move.melodySwap) .30f else .55f
        if (plan.recipeParams["phraseKeyClash"] == 1.0) {
            // Verified key clash: the same long blend, layered so the clash is never heard. With B's
            // stems ready, B leads with its drums only (phraseDrumLead mutes the rest until the strike);
            // dry, B's tonal mids stay under A until the strike. A's harmony leaves within one beat of
            // it, so the two keys barely overlap. Unconfident keys keep the ordinary melody-swap bands below.
            val open = minOf(release, strike + beat)
            val confirmedDrums = plan.recipeParams["phraseDrumLead"] == 1.0
            val mid = if (confirmedDrums) 1f else .18f
            return listOf(low(deck),
                band(Vc109LaneKind.LR4_LOW_MID_GAIN, 0.0 to if (out) 1f else mid,
                    strike to if (out) .78f else mid, open to if (out) .2f else 1f, release to if (out) 0f else 1f),
                band(Vc109LaneKind.LR4_HIGH_MID_GAIN, 0.0 to if (out) 1f else mid,
                    strike to if (out) .78f else mid, open to if (out) .2f else 1f, release to if (out) 0f else 1f),
                band(Vc109LaneKind.LR4_AIR_GAIN, 0.0 to if (out) 1f else .8f, strike to if (out) .9f else .8f,
                    release to if (out) .5f else 1f))
        }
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
        if (craft != null) return EnvelopeLane(DeckTarget.OUT, kind,
            listOf(0.0, release.coerceAtLeast(.001)), listOf(0f, 0f))
        if (naturalFadeOut) {
            // Reverb on A alone, only under a short tail; never an echo. Close the send in the last 50 ms
            // alongside A's dry edge so boundary neutrality holds while the hall rings cleanly over B.
            if (kind != EnvelopeKind.REVERB_SEND || !naturalShortTail || release <= NATURAL_EDGE_SEC * 2) {
                return EnvelopeLane(DeckTarget.OUT, kind, listOf(0.0, release.coerceAtLeast(.001)), listOf(0f, 0f))
            }
            val closeStart = release - NATURAL_EDGE_SEC
            val rise = minOf(NATURAL_FADE_RAMP_SEC, closeStart)
            val points = (ramp(0.0, rise, 0f, NATURAL_REVERB_SEND) +
                (closeStart to NATURAL_REVERB_SEND) + (release to 0f)).toMap()
                .toList().sortedBy { it.first }
            return EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
        }
        if (reply != null) {
            // Accentuate A's final beat instead of echoing the entire reply back over B.
            val peak = if (kind == EnvelopeKind.ECHO_SEND) .24f else .16f
            val points = listOf(0.0 to 0f) + ramp(arrivalStart, strike - beat / 2, 0f, peak) +
                ramp(strike - beat / 2, strike, peak, 0f).drop(1)
            return EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
        }
        if (codaEnd != null) {
            val start = maxOf(approach, codaEnd - 2 * beat)
            val peak = (codaEnd - beat / 2).coerceAtLeast(start)
            val points = (listOf(0.0 to 0f) + ramp(start, peak, 0f, .72f) +
                ramp(peak, codaEnd, .72f, .55f) + ramp(codaEnd, release, .55f, 0f)).toMap()
            return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
        }
        if (nativeBridge) {
            // Throw A's last three beats into the echo and hall THROUGH the strike and close them at the
            // release; the returns keep ringing after the send shuts, carrying A's tail over the tempo jump.
            val echo = kind == EnvelopeKind.ECHO_SEND
            val ballad = energy <= .45f
            val start = (strike - 3 * beat).coerceAtLeast(approach)
            if (release - start < .08) return EnvelopeLane(DeckTarget.OUT, kind, listOf(0.0, release), listOf(0f, 0f))
            val peakAt = (strike - beat * .15).coerceIn(start + .02, (release - .02).coerceAtLeast(start + .02))
            val settled = maxOf(peakAt, strike)
            val holdUntil = minOf(release - .04, strike + minOf(beat * .25, (release - strike) * .45)).coerceAtLeast(settled)
            val poly = technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
            val peak = when {
                echo && ballad -> .55f
                ballad -> .82f
                echo -> if (poly) .92f else .88f
                else -> .62f
            }
            val held = when {
                echo && ballad -> .50f
                ballad -> .78f
                echo -> .80f
                else -> .56f
            }
            val points = (listOf(0.0 to 0f) + ramp(start, peakAt, 0f, peak) + ramp(peakAt, settled, peak, held) +
                listOf(settled to held, holdUntil to held) + ramp(holdUntil, release, held, 0f))
                .toMap().toList().sortedBy { it.first }
            return EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
        }
        if (trueDD) {
            // Echo tail into the air gap: A (ungated in its last bar) throws half-beat repeats
            // that are cut with the air; the rack delay/feedback shape the taps. Only the tunnel has a hall.
            if (clashTunnel && kind == EnvelopeKind.REVERB_SEND && strike > 8 * beat) {
                val points = listOf(0.0 to 0f, (strike - 8 * beat) to 0f, (strike - 4 * beat) to .35f,
                    (strike - beat) to .8f, strike to .5f, minOf(release, strike + 2 * beat) to 0f, release to 0f)
                    .toMap().toList().sortedBy { it.first }
                return EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
            }
            if (kind != EnvelopeKind.ECHO_SEND) {
                return EnvelopeLane(DeckTarget.OUT, kind, listOf(0.0, release.coerceAtLeast(.001)), listOf(0f, 0f))
            }
            val start = strike - 1.5 * beat
            if (strike - .55 * beat <= start) {
                return EnvelopeLane(DeckTarget.OUT, kind, listOf(0.0, release.coerceAtLeast(.001)), listOf(0f, 0f))
            }
            val points = (listOf(0.0 to 0f, start to 0f) +
                ramp(start, strike - .6 * beat, 0f, 1f) +
                ramp(strike - .6 * beat, strike - .55 * beat, 1f, 0f) +
                listOf(release to 0f)).toMap().toList().sortedBy { it.first }
            return EnvelopeLane(DeckTarget.OUT, kind, points.map { it.first }, points.map { it.second })
        }
        if (doubleDrop) {
            val start = maxOf(strike, release - 2 * beat)
            if (release - start < .08) return EnvelopeLane(DeckTarget.OUT, kind, listOf(0.0, release), listOf(0f, 0f))
            val peakAt = start + (release - start) * .5
            val amount = if (kind == EnvelopeKind.ECHO_SEND) .24f else .16f
            val points = (listOf(0.0 to 0f) + ramp(start, peakAt, 0f, amount) +
                ramp(peakAt, release, amount, 0f)).toMap()
            return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
        }
        if (dropSwap) {
            val start = (strike - 2 * beat).coerceAtLeast(0.0)
            val tail = minOf(release, strike + 2 * beat)
            if (tail - start < .08) return EnvelopeLane(DeckTarget.OUT, kind, listOf(0.0, release), listOf(0f, 0f))
            val peakAt = (strike - beat * .25).coerceIn(start + .02, tail - .02)
            val amount = if (kind == EnvelopeKind.ECHO_SEND) .22f else .14f
            val points = (listOf(0.0 to 0f) + ramp(start, peakAt, 0f, amount) +
                ramp(peakAt, tail, amount, 0f)).toMap()
            return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
        }
        if (technique == DjTechnique.RISER_BUILD_DROP) {
            // Do not fill the riser's bus with full-volume A echo + hall during
            // its climb. A small phrase-ending tail blooms into the landing.
            val start = (strike - beat).coerceAtLeast(0.0)
            val tail = minOf(release, strike + 4 * beat)
            val amount = if (kind == EnvelopeKind.ECHO_SEND) .18f else .12f
            val points = (listOf(0.0 to 0f) + ramp(start, strike, 0f, amount) +
                ramp(strike, tail, amount, 0f)).toMap()
            return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
        }
        if (technique == DjTechnique.DUB_ECHO_FREEZE) {
            val start = (strike - 4 * beat).coerceAtLeast(0.0)
            val peak = (strike - beat).coerceAtLeast(start)
            // Damped tail: never ring more than 3.0 s past the freeze.
            val tail = minOf(release, strike + minOf(3.0, 4 * beat))
            val peakSend = if (kind == EnvelopeKind.ECHO_SEND) .78f else .22f
            val strikeSend = if (kind == EnvelopeKind.ECHO_SEND) .68f else .18f
            val points = (listOf(0.0 to 0f) + ramp(start, peak, 0f, peakSend) +
                ramp(peak, strike, peakSend, strikeSend) + ramp(strike, tail, strikeSend, 0f)).toMap()
            return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
        }
        val start = (strike - 4 * beat).coerceAtLeast(0.0)
        val close = minOf(beat / 2, strike / 2)
        val points = (listOf(0.0 to 0f) + ramp(start, strike - close, 0f, 1f) +
            ramp(strike - close, strike, 1f, 0f)).toMap()
        return EnvelopeLane(DeckTarget.OUT, kind, points.keys.toList(), points.values.toList())
    }

    fun incomingLandingSend(handover: Double): EnvelopeLane? {
        if (incomingHallReturn == 0f) return null
        val start = maxOf(move.incomingLoopStartMixSec ?: hold,
            if (technique == DjTechnique.RISER_BUILD_DROP) strike else strike - beat)
        val end = minOf(strike + 2 * beat, handover - 4 * beat)
        if (end <= start) return EnvelopeLane(DeckTarget.IN, EnvelopeKind.REVERB_SEND, listOf(0.0), listOf(0f))
        val peak = strike.coerceIn(start + (end - start) * .25, start + (end - start) * .65)
        val amount = if (dropArrival) .75f else .55f
        val points = (listOf(0.0 to 0f) + ramp(start, peak, 0f, amount) + ramp(peak, end, amount, 0f)).toMap()
        return EnvelopeLane(DeckTarget.IN, EnvelopeKind.REVERB_SEND, points.keys.toList(), points.values.toList())
    }

    fun fader(deck: DeckTarget): EnvelopeLane {
        val out = deck == DeckTarget.OUT
        val points = mutableListOf(0.0 to if (out) 1f else 0f)
        fun add(time: Double, gain: Float) { points += time.coerceIn(0.0, release) to gain }
        when {
            craft != null -> points += CraftCurves.fader(deck, craftTiming, craft)
            naturalFadeOut -> {
                // A is left exactly as recorded (it is already fading); only the last 50 ms close it click-free.
                // A rising B opens click-free over 50 ms (keeping t=0 muted for ChoreoGuard) then stays at 1.0.
                if (out) add(release - NATURAL_EDGE_SEC, 1f)
                else if (!naturalFadeInB) {
                    if (hold > 0.0) add(hold, 0f)
                    add(minOf(release, hold + NATURAL_EDGE_SEC), 1f)
                } else {
                    if (hold > 0.0) add(hold, 0f)
                    val rise = minOf(NATURAL_FADE_RAMP_SEC, (release - hold).coerceAtLeast(.001))
                    for (index in 1..16) {
                        val u = index / 16.0
                        add(hold + rise * u, sin(u * PI / 2).toFloat())
                    }
                }
            }
            longSweep -> if (out) points += exchange((strike - beat).coerceAtLeast(hold), strike, 1f, 0f)
                else points += ramp(hold, minOf(strike, hold + .3), 0f, 1f)
            move.sparseBridgeDeck == DeckTarget.IN -> {
                val exchangeStart = maxOf(hold, strike - 2 * beat)
                val bed = (.48 * 10.0.pow(-move.deckBAutoTrimDb / 20.0)).coerceIn(.25, .65).toFloat()
                val incoming = ramp(hold, minOf(exchangeStart, hold + 4 * beat), 0f, bed) +
                    exchange(exchangeStart, strike, bed, 1f)
                points += if (out) incoming.map { (time, gain) -> time to sqrt((1f - gain * gain).coerceAtLeast(0f)) } else incoming
            }
            codaEnd != null -> {
                // Bring B up as backing. Link the faders so A yielding to B doesn't first
                // double the power over the last syllable. B's level trim is already on the rack.
                val rise = maxOf(hold, codaEnd - 2 * beat)
                val bedGain = (.42 * 10.0.pow(-move.deckBAutoTrimDb / 20.0)).coerceIn(.16, .55).toFloat()
                val incoming = ramp(hold, minOf(rise, hold + 4 * beat), 0f, bedGain) +
                    exchange(rise, release, bedGain, 1f)
                points += if (out) incoming.map { (time, gain) -> time to sqrt((1f - gain * gain).coerceAtLeast(0f)) } else incoming
            }
            bed || technique == DjTechnique.BASS_TRADE || technique == DjTechnique.GROOVE_TRADE || harmonicRiser -> {
                // Port the vc94 recipe gains, with a continuous ownership exchange at release.
                val end = when {
                    bed -> minOf(strike, hold + 2 * beat)
                    technique == DjTechnique.GROOVE_TRADE -> if (grooveStemMode) minOf(strike, hold + 4 * beat) else drumSwap
                    harmonicRiser -> minOf(strike - .02, hold + (strike - hold) * .5)
                    else -> minOf(strike, hold + 8 * beat)
                }.coerceAtLeast(hold)
                val peak = when { bed -> 1f; harmonicRiser -> .65f; technique == DjTechnique.GROOVE_TRADE -> .82f; else -> .95f }
                if (out) {
                    val from = if (bed || technique == DjTechnique.GROOVE_TRADE) strike + (release - strike) * .5 else strike
                    add(from, 1f)
                    points += exchange(from, release, 1f, 0f)
                } else {
                    add(hold, 0f)
                    points += exchange(hold, end, 0f, peak)
                    add(strike, peak)
                    points += exchange(strike, release, peak, 1f)
                }
            }
            technique == DjTechnique.DUB_ECHO_FREEZE && !move.beatMatched &&
                !(arrivalContinuity && arrivalStart == arrivalImpact) -> {
                // DUB uses a phrase-sized handover around its strike. The planner
                // gives B a four-beat runway and the outgoing echo a four-beat tail;
                // keep the decks exchanging across that whole landing window.
                val start = maxOf(approach, audibleStart, strike - 4 * beat).coerceAtMost(release)
                if (out) points += exchange(start, release, 1f, 0f)
                else {
                    add(start, 0f)
                    points += exchange(start, release, 0f, 1f)
                }
            }
            phraseBlend || structuralExchange -> {
                // Native structural exchanges share the sustained phrase faders,
                // but not the beat-matched clock, filters or drop/roll gestures.
                // The faders meet at SWAP_LEVEL when the bass lines swap: B rises under A with its
                // bass held off, A eases down to meet it; after the swap A falls away and B opens up.
                // Unshared clocks with both decks sung/driving over the lead-in (no sparsity evidence
                // from the planner): B is already playing, but only comes up over the last bar.
                val start = hold.coerceAtMost(strike)
                val rise = if (briefStructuralRise) maxOf(start, strike - 4 * beat) else start
                if (rise > start) add(start, if (out) 1f else 0f)
                for (index in 0..16) {
                    val u = index / 16.0
                    val gain = if (out) 1.0 - (1.0 - SWAP_LEVEL) * ease(u) else SWAP_LEVEL * sin(u * PI / 2)
                    add(rise + (strike - rise) * u, gain.toFloat())
                }
                for (index in 1..16) {
                    val u = index / 16.0
                    val gain = if (out) SWAP_LEVEL * cos(u * PI / 2) else SWAP_LEVEL + (1.0 - SWAP_LEVEL) * ease(u)
                    add(strike + (release - strike) * u, gain.toFloat())
                }
            }
            trueDD -> {
                // Reference shape: B enters muffled at -8 bars and opens gradually to the
                // shared drop; half a beat of air (both decks silent) right before it; A
                // carries full level through bar 4, then yields to gone by the release.
                val barSec = 4 * beat
                val start = audibleStart.coerceAtMost(strike)
                val airOpen = strike - .6 * beat
                val airShut = strike - .5 * beat
                val airEnd = strike - .02 * beat
                if (out) {
                    // Ride the outgoing song (and with it the build) down smoothly from full
                    // level at the mix start to the measured headroom depth by bar -4 and hold,
                    // so the last build bar sits below the master ceiling (no limiter refill)
                    // and the shared drop steps up cleanly. Both decks land at the headroom
                    // level (x0.708) on the beat; the air hides the restore. Depth is the
                    // smallest ride that reaches the +4.5..5.5 dB master step (measured).
                    val rideDepth = (plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_RIDE_PARAM]
                        ?.toFloat() ?: .35f).coerceIn(.05f, 1f)
                    points += ramp(strike - 8 * barSec, strike - 4 * barSec, 1f, rideDepth)
                    if (clashDD) {
                        // No air: A gives way to B through the last bars and hands over on the beat.
                        val steps = if (clashTunnel) listOf(2 * barSec to 1f, barSec to .95f, beat to .8f, clashSnap * beat to .7f)
                            else listOf(2 * barSec to .92f, beat to .66f, clashSnap * beat to .6f)
                        for ((before, share) in steps) add(strike - before, rideDepth * share)
                        // Top end only over the drop: +5 dB over headroom at the strike easing
                        // to +3 dB by bar 8 and -20 dB at the release (HPF lane thins it).
                        add(strike, 1.259f)
                        add(strike + 4 * barSec, 1.122f)
                        add(strike + 8 * barSec, 1f)
                        add(release, .071f)
                    } else {
                        add(airOpen, rideDepth)
                        add(airShut, 0f)
                        add(airEnd, 0f)
                        add(strike, .708f)
                        add(strike + 4 * barSec, .708f)
                        points += ramp(strike + 4 * barSec, strike + 8 * barSec, .708f, .496f)
                        points += ramp(strike + 8 * barSec, release, .496f, 0f)
                    }
                } else {
                    if (clashDD) {
                        // Silent at the splice, audible under A from bar -7, rising into the drop.
                        if (start > 0.0) add(start, 0f)
                        val steps = if (clashTunnel) listOf(7 * barSec to .14f, 4 * barSec to .22f, 2 * barSec to .30f,
                            barSec to .45f, beat to .56f, clashSnap * beat to .56f)
                        else listOf(7 * barSec to .16f, 4 * barSec to .27f, 2 * barSec to .40f,
                            beat to .52f, clashSnap * beat to .52f)
                        for ((before, gain) in steps) if (strike - before > start) add(strike - before, gain)
                    } else {
                        if (start > 0.0) add(start, 0f)
                        points += ramp(start, strike - 4 * barSec, 0f, .342f)
                        points += ramp(strike - 4 * barSec, strike - barSec, .342f, .483f)
                        points += ramp(strike - barSec, airOpen, .483f, .609f)
                        add(airShut, 0f)
                        add(airEnd, 0f)
                    }
                    // Land at headroom level on the beat, glide back to exactly 1.0 by the
                    // release (the deck's normal level when the script hands back).
                    add(strike, .708f)
                    points += ramp(strike, release, .708f, 1f)
                }
            }
            doubleDrop -> {
                val start = audibleStart.coerceAtMost(strike)
                val runway = (strike - start).coerceAtLeast(0.0)
                val teaseStart = maxOf(start, strike - 16 * beat)
                val teaseMid = teaseStart + (strike - teaseStart) * .5
                val preStrike = maxOf(teaseStart, strike - 2 * beat)
                val midRide = strike + (release - strike) * .5
                if (out) {
                    if (runway >= 4 * beat) {
                        val courtesyStart = maxOf(approach, teaseMid)
                        add(courtesyStart, 1f)
                        if (strike > courtesyStart + .02) points += ramp(courtesyStart, strike, 1f, .82f)
                        else add(strike, .82f)
                    } else {
                        val preDip = maxOf(start, strike - beat)
                        add(preDip, 1f)
                        if (strike > preDip + .02) points += ramp(preDip, strike, 1f, .82f) else add(strike, .82f)
                    }
                    if (release > strike + .02) {
                        points += ramp(strike, midRide, .82f, .64f)
                        points += exchange(midRide, release, .64f, 0f)
                    }
                } else {
                    if (start > 0.0) add(start, 0f)
                    if (runway >= 4 * beat) {
                        val teaseFloor = if (teaseStart > start + .02) {
                            points += ramp(start, teaseStart, 0f, .24f)
                            .24f
                        } else 0f
                        points += ramp(teaseStart, teaseMid, teaseFloor, .46f)
                        points += ramp(teaseMid, preStrike, .46f, .74f)
                        points += ramp(preStrike, strike, .74f, 1f)
                    } else if (runway >= 2 * beat) {
                        points += ramp(start, preStrike, 0f, .68f)
                        points += ramp(preStrike, strike, .68f, 1f)
                    } else if (runway > .02) {
                        points += ramp(start, strike, 0f, 1f)
                    } else {
                        points += ramp(start, minOf(release, start + beat), 0f, 1f)
                    }
                }
            }
            arrivalContinuity -> {
                val start = audibleStart.coerceAtMost(arrivalStart)
                val preGain = arrivalPreGain
                if (!out) {
                    add(start, 0f)
                    val first = bedWindow?.start ?: reply?.start ?: buildStart ?: arrivalStart
                    if (!rollIncomingClosed) add(maxOf(secondStage, start + beat).coerceAtMost(first), preGain)
                }
                if (reply != null) {
                    // Trade power, not two full bodies on top of each other.
                    fun share(window: MuffleWindow, backing: Boolean) {
                        val levels = window.pulse(preGain, window.inGain(backing))
                        points += if (!out) levels else levels.map { (time, gain) ->
                            time to sqrt(((1f - gain * gain) / (1f - preGain * preGain)).coerceIn(0f, 1f))
                        }
                    }
                    bedWindow?.let { share(it, true) }
                    share(reply, false)
                }
                val impactGain = if (doubleDrop) .64f else if (muffle) .74f else .80f
                val launch = if (buildStart != null) buildGain else preGain
                val build = buildStart?.let { ramp(it, arrivalStart, preGain, buildGain).dropLast(1) } ?: emptyList()
                val incoming = build + ramp(arrivalStart, arrivalImpact, launch, impactGain) +
                    exchange(arrivalImpact, arrivalEnd, impactGain, 1f).drop(1)
                if (arrivalStart == arrivalImpact || rollIncomingClosed) {
                    // The incoming transport is held until this onset. Hold Deck B
                    // silent until 1 ms before the impact (48-sample anti-click fade-in,
                    // avoiding both a 1 us hard step and pre-strike bleed), then let the
                    // ordinary landing curve carry it onward.
                    if (out) points += exchange(arrivalImpact, arrivalEnd, 1f, 0f)
                    else {
                        add((arrivalImpact - .001).coerceAtLeast(0.0), 0f)
                        add(arrivalImpact, impactGain)
                        points += exchange(arrivalImpact, arrivalEnd, impactGain, 1f).drop(1)
                    }
                } else points += incoming.map { (time, gain) -> time to if (out)
                    sqrt(((1f - gain * gain) / (1f - preGain * preGain)).coerceAtLeast(0f)) else gain }
            }
            muffle || loopRide || technique == DjTechnique.LR4_BASS_SWAP || technique == DjTechnique.ACAPELLA_RIDE -> {
                if (out) { add(approach, 1f); add(strike, .94f); add(release, 0f) }
                else { add(move.incomingLoopStartMixSec ?: hold, 0f)
                    add(maxOf(secondStage, (move.incomingLoopStartMixSec ?: hold) + .020).coerceAtMost(strike), .62f)
                    points += ramp(maxOf(move.incomingLoopStartMixSec ?: hold, strike - beat),
                        minOf(release, strike + beat), .62f, 1f) }
            }
            technique in setOf(DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE,
                DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) -> {
                val ride = when (technique) {
                    DjTechnique.STEM_MASHUP_VOCAL_OVER -> .83f
                    DjTechnique.STAGGERED_STEM_SHUFFLE -> .73f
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
            if (arrivalContinuity || craft != null) gain
            else (gain * 10.0.pow(move.energyCompensationDb * sin(PI * phase) / 20)).toFloat()
        })
    }

    /** Exact first mix second where deck IN's fader reaches [threshold] (linearly interpolated on the lane). */
    fun firstAudibleInMixSec(threshold: Float = 0.15f): Double {
        val lane = fader(DeckTarget.IN)
        val ts = lane.timesSec
        val vs = lane.values
        if (ts.isEmpty()) return hold.coerceIn(0.0, release)
        if (vs.first() >= threshold) return ts.first().coerceIn(0.0, release)
        for (i in 1 until ts.size) {
            val v0 = vs[i - 1]
            val v1 = vs[i]
            if (v1 >= threshold) {
                val dv = v1 - v0
                val t = if (dv <= 1e-6f) ts[i] else ts[i - 1] + (ts[i] - ts[i - 1]) * ((threshold - v0) / dv).toDouble()
                return t.coerceIn(0.0, release)
            }
        }
        return release
    }

    internal class CompiledLanes(curves: ClubEngineCurves) {
        val outFader: EnvelopeLane = curves.fader(DeckTarget.OUT)
        val inFader: EnvelopeLane = curves.fader(DeckTarget.IN)
        private val outRack = curves.rackLanes(DeckTarget.OUT).associateBy { it.kind }
        private val inRack = curves.rackLanes(DeckTarget.IN).associateBy { it.kind }
        private val outLow = outRack[Vc109LaneKind.LR4_LOW_GAIN]
        private val inLow = inRack[Vc109LaneKind.LR4_LOW_GAIN]
        private val outHighMid = outRack[Vc109LaneKind.LR4_HIGH_MID_GAIN]
        private val inHighMid = inRack[Vc109LaneKind.LR4_HIGH_MID_GAIN]
        val outFilter: EnvelopeLane? = curves.filterLane(DeckTarget.OUT)
        val inFilter: EnvelopeLane? = curves.filterLane(DeckTarget.IN)

        fun outDryGain(tSec: Double): Double = ChoreoGuard.evaluateLaneAt(outFader, tSec).toDouble().coerceIn(0.0, 4.0)
        fun inDryGain(tSec: Double): Double = ChoreoGuard.evaluateLaneAt(inFader, tSec).toDouble().coerceIn(0.0, 4.0)

        /** Raw LR4 low-lane gain (no HPF thinning); 1 when the plan authors no low lane. */
        fun outLowGain(tSec: Double): Double = evalRack(outLow, tSec).coerceIn(0.0, 1.0)
        fun inLowGain(tSec: Double): Double = evalRack(inLow, tSec).coerceIn(0.0, 1.0)
        fun lowGain(deck: DeckTarget, tSec: Double): Double =
            if (deck == DeckTarget.OUT) outLowGain(tSec) else inLowGain(tSec)

        fun outBassGain(tSec: Double): Double {
            val lowGain = evalRack(outLow, tSec)
            val hpfHz = outFilter?.takeIf { it.kind == EnvelopeKind.HIGH_PASS_HZ }
                ?.let { ChoreoGuard.evaluateLaneAt(it, tSec).toDouble() } ?: 20.0
            return (lowGain * hpfSubAtten(hpfHz)).coerceIn(0.0, 1.0)
        }

        fun inBassGain(tSec: Double): Double {
            val lowGain = evalRack(inLow, tSec)
            val hpfHz = inFilter?.takeIf { it.kind == EnvelopeKind.HIGH_PASS_HZ }
                ?.let { ChoreoGuard.evaluateLaneAt(it, tSec).toDouble() } ?: 20.0
            return (lowGain * hpfSubAtten(hpfHz)).coerceIn(0.0, 1.0)
        }

        fun outHighMidGain(tSec: Double): Double {
            val hm = evalRack(outHighMid, tSec)
            val hpfHz = outFilter?.takeIf { it.kind == EnvelopeKind.HIGH_PASS_HZ }
                ?.let { ChoreoGuard.evaluateLaneAt(it, tSec).toDouble() } ?: 20.0
            val lpfHz = outFilter?.takeIf { it.kind == EnvelopeKind.LOW_PASS_HZ }
                ?.let { ChoreoGuard.evaluateLaneAt(it, tSec).toDouble() } ?: 20_000.0
            return (hm * hpfMidAtten(hpfHz) * lpfMidAtten(lpfHz)).coerceIn(0.0, 1.0)
        }

        fun inHighMidGain(tSec: Double): Double {
            val hm = evalRack(inHighMid, tSec)
            val hpfHz = inFilter?.takeIf { it.kind == EnvelopeKind.HIGH_PASS_HZ }
                ?.let { ChoreoGuard.evaluateLaneAt(it, tSec).toDouble() } ?: 20.0
            val lpfHz = inFilter?.takeIf { it.kind == EnvelopeKind.LOW_PASS_HZ }
                ?.let { ChoreoGuard.evaluateLaneAt(it, tSec).toDouble() } ?: 20_000.0
            return (hm * hpfMidAtten(hpfHz) * lpfMidAtten(lpfHz)).coerceIn(0.0, 1.0)
        }

        /** Mean squared LR4 band gain; a broadband power factor for the simulated envelope probe. */
        fun outBandPower(tSec: Double): Double = bandPower(outRack, tSec)
        fun inBandPower(tSec: Double): Double = bandPower(inRack, tSec)

        private fun bandPower(rack: Map<Vc109LaneKind, Vc109AutomationLane>, tSec: Double): Double {
            val kinds = listOf(Vc109LaneKind.LR4_LOW_GAIN, Vc109LaneKind.LR4_LOW_MID_GAIN,
                Vc109LaneKind.LR4_HIGH_MID_GAIN, Vc109LaneKind.LR4_AIR_GAIN)
            var power = 0.0
            for (kind in kinds) {
                val gain = evalRack(rack[kind], tSec)
                power += gain * gain
            }
            return (power / kinds.size).coerceIn(0.0, 1.0)
        }

        companion object {
            private fun evalRack(lane: Vc109AutomationLane?, tSec: Double): Double {
                if (lane == null || lane.timesSec.isEmpty() || lane.values.isEmpty()) return 1.0
                val ts = lane.timesSec
                val vs = lane.values
                if (tSec <= ts.first()) return vs.first().toDouble()
                if (tSec >= ts.last()) return vs.last().toDouble()
                var lo = 0
                var hi = ts.lastIndex
                while (hi - lo > 1) {
                    val mid = (lo + hi) ushr 1
                    if (ts[mid] <= tSec) lo = mid else hi = mid
                }
                val dt = ts[hi] - ts[lo]
                if (dt <= 1e-12) return vs[hi].toDouble()
                val u = ((tSec - ts[lo]) / dt).coerceIn(0.0, 1.0)
                return vs[lo] + (vs[hi] - vs[lo]) * u
            }

            /** 2nd-order Butterworth HPF magnitude at sub-bass center (~85 Hz). */
            fun hpfSubAtten(hpfHz: Double): Double {
                if (!hpfHz.isFinite() || hpfHz <= 20.0) return 1.0
                val r = hpfHz / 85.0
                return 1.0 / sqrt(1.0 + r * r * r * r)
            }

            /** 2nd-order Butterworth HPF magnitude at vocal/high-mid center (~1500 Hz). */
            fun hpfMidAtten(hpfHz: Double): Double {
                if (!hpfHz.isFinite() || hpfHz <= 20.0) return 1.0
                val r = hpfHz / 1500.0
                return 1.0 / sqrt(1.0 + r * r * r * r)
            }

            /** 2nd-order Butterworth LPF magnitude at vocal/high-mid center (~1500 Hz). */
            fun lpfMidAtten(lpfHz: Double): Double {
                if (!lpfHz.isFinite() || lpfHz >= 18_000.0) return 1.0
                val r = 1500.0 / lpfHz.coerceAtLeast(20.0)
                return 1.0 / sqrt(1.0 + r * r * r * r)
            }
        }
    }

    internal fun compiledLanes(): CompiledLanes = CompiledLanes(this)

    private companion object {
        /** Fader level both decks meet at for the bass swap (about +1 dB combined, both clearly present). */
        const val SWAP_LEVEL = .8
        const val OPEN_HZ = 20_000f
        /** Where the crossover rests until the bass changes hands: A keeps its bass line, B everything above. */
        const val CROSSOVER_FLOOR_HZ = 180f
        const val CROSSOVER_STEPS = 64
        /** Apple's smart cross-fade: B fades in, and A's reverb send rises, over two seconds. */
        const val NATURAL_FADE_RAMP_SEC = 2.0
        const val NATURAL_REVERB_SEND = .75f
        /** The only gain change A ever gets in a natural fade-out: the last 50 ms. */
        const val NATURAL_EDGE_SEC = .05
        const val NATURAL_BASS_SWAP_SEC = .25
        /** -24 dB. */
        const val NATURAL_BASS_TUCKED = .063f
    }

    fun loopFx(): RollFxParams? = when {
        craft != null -> null
        harmonicRiser && plan.recipeParams["beatRollSafe"] == 1.0 && strike - rollStart > .1 -> RollFxParams(
            enabled = true, startMixSec = rollStart, releaseMixSec = strike, beatSec = beat,
            totalBeats = (strike - rollStart) / beat, scheduleBeats = listOf(4.0, 2.0, 1.0, .5),
            hpfStartHz = 20f, hpfEndHz = 20f, boostDb = 0f, stopOnDownbeat = false)
        technique == DjTechnique.LOOP_ROLL_DROP_SLAM && plan.recipeParams["beatRollSafe"] == 1.0 &&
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
