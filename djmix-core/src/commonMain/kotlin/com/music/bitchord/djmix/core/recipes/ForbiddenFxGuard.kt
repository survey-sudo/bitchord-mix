package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.planner.CamelotKey
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.PlanTrace
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.RecipeCatalogEntry
import com.music.bitchord.djmix.core.planner.TrackSignalOps
import com.music.bitchord.djmix.core.planner.approachMs
import com.music.bitchord.djmix.core.planner.bassAt
import com.music.bitchord.djmix.core.planner.incomingAt
import com.music.bitchord.djmix.core.planner.outgoingAt
import com.music.bitchord.djmix.core.planner.outgoingRhythmAt
import com.music.bitchord.djmix.core.planner.maestro.SessionPacer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * BitChord 1.10-mix+1: the brake / vinyl-stop (tape stop) / spinback / slam family is
 * banned for the whole product. It is refused at selection, at frozen recipe compilation
 * and at script materialization, so no canonical, legacy, preview, no-stem or fallback
 * route can execute it and no route may silently replace it with another effect.
 *
 * Craft Step 4 extends the same single gate with the owner's acoustic firewalls: the bad
 * forms are banned (echo bridge, muffle-and-drop, unearned risers/flanger sweeps, mid-phrase
 * loops), while the good forms stay legal behind their acoustic preconditions (damped S4
 * echo-out, muffle under an audible B, loops on a clean phrase start, short-runway 8-bar clamp).
 */
object ForbiddenFxGuard {

    val bannedRecipeIds: Set<String> = setOf("F2", "F7", "F9")
    val bannedTypes: Set<RecipeFxType> =
        setOf(RecipeFxType.BRAKE, RecipeFxType.TAPE_STOP, RecipeFxType.SPINBACK)
    val bannedCapabilities: Set<FxCapability> = setOf(FxCapability.BRAKE, FxCapability.SPINBACK)
    val bannedEnvelopeKinds: Set<EnvelopeKind> = setOf(EnvelopeKind.BRAKE)
    val bannedNames: Set<String> =
        setOf("brake", "tapestop", "tape_stop", "tape-stop", "vinylstop", "vinyl_stop", "vinylvstop", "spinback")

    // ---- Craft Step 4 acoustic firewalls (Hafizh's decision) -----------------------------------------

    const val ECHO_WIDE_TEMPO_GAP_PCT: Double = 10.0
    const val ECHO_VOCAL_SILENT_MAX: Float = 0.25f
    const val ECHO_VOCAL_TAIL_SEC: Double = 1.0
    const val ECHO_MAX_FEEDBACK: Float = 0.55f
    const val ECHO_MAX_LOW_PASS_HZ: Float = 2_800f
    const val ECHO_MAX_TAIL_SEC: Double = 3.0
    const val ECHO_BRIDGE_MAX_B_SILENCE_BARS: Double = 1.0

    /** Muffle-and-drop is banned only when Deck A is muffled while B is absent or below -14 dB. */
    const val MUFFLE_MAX_LOW_PASS_HZ: Float = 2_000f
    const val MUFFLE_B_AUDIBLE_GAIN: Float = 0.20f

    /** A real drop is a verified DROP payoff at or above the Master Plan threshold. */
    const val REAL_DROP_MIN_SCORE: Float = 0.70f

    /** Loops are whole bars from a phrase start with a clean vocal closure. */
    const val LOOP_MIN_VOCAL_CLOSURE: Float = 0.65f
    const val LOOP_MIN_SCORE: Float = 0.72f
    const val HOOK_BUILD_DROP_MIN_SCORE: Float = 0.75f

    /** Short-runway blend clamp: never fabricate an outro loop for a 16-bar blend. */
    const val SHORT_RUNWAY_BLEND_BARS: Int = 8

    const val ECHO_GUARD_APPROVED_PARAM: String = "echoGuardApproved"
    const val ECHO_FEEDBACK_PARAM: String = "echoGuardFeedback"
    const val ECHO_LOW_PASS_PARAM: String = "echoGuardLpfHz"
    const val ECHO_TAIL_PARAM: String = "echoGuardTailSec"
    const val DROP_PAYOFF_VERIFIED_PARAM: String = "dropPayoffVerified"

    /** Planner stamp: this DOUBLE_DROP lands both already-verified stored drops (see below). */
    const val TRUE_DOUBLE_DROP_PARAM: String = "trueDoubleDrop"

    /** Measured outgoing ride depth (linear gain) for a stamped plan; curves fall back to .35. */
    const val TRUE_DOUBLE_DROP_RIDE_PARAM: String = "trueDDRideGain"

    /** Folded tempo gap a true double drop must beat-match inside (about 6%, octave-folded). */
    const val DOUBLE_DROP_MAX_TEMPO_GAP: Double = 0.06

    /** Deepest B drop (share of B's duration) a true double drop may land on. */
    const val DOUBLE_DROP_MAX_IN_DEPTH: Double = 0.45

    /** Bars of A that must remain after its drop for the shared-drop carry-out. */
    const val DOUBLE_DROP_MIN_OUT_BARS_AFTER: Int = 12

    /**
     * Sub-bass rise that proves a bass breakdown before a drop, recomputed from the stored
     * per-bar sub curve: mean of the 4 bars from the payoff minus the smallest mean of the
     * last 1, 2, or 4 bars before it. A one-bar bass dip therefore counts (s07's breakdown
     * before its drop is a single bar); the stored subRiseDb field alone misses those.
     */
    const val DOUBLE_DROP_MIN_SUB_RISE_DB: Float = 5.6f

    /**
     * The clashing-keys shape. The incoming song eases in muffled and without its bass, opening either
     * over the last bars (the outgoing song thins away) or, with [DOUBLE_DROP_TUNNEL_PARAM], only at the
     * drop. After the drop the outgoing song keeps only its top end (high-pass about 1.7 kHz rising to
     * 5 kHz). A hats-only tease (high-pass 4.2 kHz) came before: its reveal was too sudden for the owner.
     */
    const val DOUBLE_DROP_CLASH_PARAM: String = "doubleDropClashShape"

    /** Clash shape whose incoming song stays muffled up to the drop: both songs sing right before it. */
    const val DOUBLE_DROP_TUNNEL_PARAM: String = "doubleDropTunnel"

    /** Today's GATE_DEPTH swell peak ceiling: tension*(.35+.20*tension) at tension=1. */
    const val GATE_SWELL_MAX_PEAK: Float = 0.55f

    fun banned(recipeId: String?): Boolean =
        recipeId != null && recipeId.trim().uppercase() in bannedRecipeIds

    fun recipeRefusal(recipeId: String?): String? =
        if (banned(recipeId)) "forbidden_effect_family:brake_spinback:$recipeId" else null

    /** S4 is mode-legal at CLUB and above; lower tiers remain blocked. */
    fun echoTierAllowed(level: DjLevel?): Boolean = level != null && level.atLeast(DjLevel.CLUB)

    /** The product-wide ban, plus the S4 echo-out tier contract (CLUB+, subject to echoRefusal). */
    fun modeRefusal(level: DjLevel?, recipeId: String?): String? {
        recipeRefusal(recipeId)?.let { return it }
        val id = recipeId?.trim()?.uppercase()
        return if (id == "S4" && !echoTierAllowed(level)) "forbidden_hard_echo_out:$id" else null
    }

    /** True when the recipe/technique pair is the gated echo-out family (S4 or DUB_ECHO_FREEZE). */
    fun isEchoOut(recipeId: String?, technique: DjTechnique?): Boolean =
        recipeId?.trim()?.equals("S4", ignoreCase = true) == true ||
            technique?.signatureMove == DjTechnique.DUB_ECHO_FREEZE

    fun bannedType(types: Iterable<RecipeFxType>): RecipeFxType? = types.firstOrNull { it in bannedTypes }

    fun refusal(entry: RecipeCatalogEntry): String? {
        recipeRefusal(entry.id)?.let { return it }
        bannedType(entry.fxTags)?.let { return "forbidden_effect_family:${it.name.lowercase()}:${entry.id}" }
        return null
    }

    fun refusal(recipe: RecipeV2): String? {
        recipeRefusal(recipe.id)?.let { return it }
        val steps = recipe.steps + recipe.noStemSteps
        for (step in steps) {
            if (step !is RecipeStepV2.ConfigureFx) continue
            val direct = bannedType(listOfNotNull(step.fx, step.fallbackFx))
            if (direct != null) return "forbidden_effect_family:${direct.name.lowercase()}:${recipe.id}"
            if (step.requiredCap in bannedCapabilities) {
                return "forbidden_effect_capability:${step.requiredCap}:${recipe.id}"
            }
        }
        val capability = recipe.requirements.requiredCapabilities.firstOrNull { it in bannedCapabilities }
        if (capability != null) return "forbidden_effect_capability:$capability:${recipe.id}"
        return null
    }

    fun refusal(fx: ScriptFxParams): String? {
        if (fx.brake?.enabled == true) return "forbidden_effect_family:brake"
        if (fx.tapeStop?.enabled == true) return "forbidden_effect_family:tape_stop"
        if (fx.spinback?.enabled == true) return "forbidden_effect_family:spinback"
        return null
    }

    fun refusal(script: TransitionScriptV1): String? {
        recipeRefusal(script.recipeId)?.let { return it }
        refusal(script.fxParams)?.let { return it }
        if (script.renderGeometry != null || script.djLevel != null) {
            modeRefusal(script.djLevel, script.recipeId)?.let { return it }
            val rack = script.vc108Rack
            val fx = script.fxParams
            if (script.recipeId?.trim()?.equals("S4", ignoreCase = true) == true) {
                val echo = fx.echo
                val rackEcho = rack?.outgoing?.echoReturn ?: 0f
                if (echo?.enabled != true && rackEcho <= 0f) return "forbidden_hard_echo_out:S4"
                if (echo?.enabled == true && (echo.feedback > ECHO_MAX_FEEDBACK || echo.wetLpfHz > ECHO_MAX_LOW_PASS_HZ)) {
                    return "forbidden_hard_echo_out:S4"
                }
                if (rackEcho > 0f && (rack?.outgoing?.echoFeedback ?: 0f) > ECHO_MAX_FEEDBACK) {
                    return "forbidden_hard_echo_out:S4"
                }
            }
            if (fx.sweep?.enabled == true || fx.incomingSweep?.enabled == true || fx.isolate ||
                script.envelopes.any { lane ->
                    val mode = if (lane.deck == DeckTarget.OUT) rack?.outgoing?.filterMode else rack?.incoming?.filterMode
                    when (lane.kind) {
                        EnvelopeKind.LOW_DB, EnvelopeKind.FILTER_KNOB -> true
                        EnvelopeKind.HIGH_PASS_HZ -> mode != Vc108FilterMode.HPF
                        EnvelopeKind.LOW_PASS_HZ -> mode != Vc108FilterMode.LPF24
                        else -> false
                    }
                }
            ) return "forbidden_legacy_filter"
            if (script.archetypeTechnique != null && rack?.unified != true) return "forbidden_unguarded_rack"
            val dryBlend = script.archetypeTechnique == null || script.archetypeTechnique in setOf(
                DjTechnique.PHRASE_BLEND, DjTechnique.CLEAN_PHRASE_HANDOVER, DjTechnique.BREATH_CROSSFADE)
            if (rack?.unified == true && !dryBlend) {
                val flatDeck = listOf(DeckTarget.OUT to rack.outgoing, DeckTarget.IN to rack.incoming).any { (target, deck) ->
                    deck.lanes.none { it.values.distinct().size > 1 } &&
                        script.envelopes.none { it.deck == target && it.kind != EnvelopeKind.GAIN && it.values.distinct().size > 1 }
                }
                if (flatDeck) return "forbidden_flat_rack"
            }
        }
        script.envelopes.firstOrNull { it.kind in bannedEnvelopeKinds }?.let {
            return "forbidden_effect_lane:brake:${it.deck}"
        }
        return null
    }

    // ---- Rule 1/2: gated echo-out (S4 / DUB_ECHO_FREEZE) ---------------------------------------------

    data class EchoOutFacts(
        val level: DjLevel?,
        val tempoGapPct: Double,
        val hasBeatSteadyOutro: Boolean,
        val finalSecondVocalPeak: Float,
        val echoFeedback: Float,
        val echoLowPassHz: Float,
        val tailDecaySec: Double,
        val landsOnBeatOne: Boolean,
        val bassClash: Boolean,
        val bSilentBarsUnderEcho: Double = 0.0,
        val previousTransitionWasEcho: Boolean = false,
    )

    fun echoRefusal(facts: EchoOutFacts): String? {
        if (!echoTierAllowed(facts.level)) return "forbidden_hard_echo_out:S4"
        if (facts.previousTransitionWasEcho) return "forbidden_echo_consecutive"
        if (facts.bSilentBarsUnderEcho > ECHO_BRIDGE_MAX_B_SILENCE_BARS) return "forbidden_echo_bridge"
        if (!(facts.tempoGapPct > ECHO_WIDE_TEMPO_GAP_PCT || !facts.hasBeatSteadyOutro)) {
            return "forbidden_echo_no_wide_gap_or_steady_outro"
        }
        if (facts.finalSecondVocalPeak >= ECHO_VOCAL_SILENT_MAX) return "forbidden_echo_vocal_active"
        val dampedTail = facts.echoFeedback <= ECHO_MAX_FEEDBACK &&
            facts.tailDecaySec <= ECHO_MAX_TAIL_SEC &&
            (facts.echoLowPassHz <= ECHO_MAX_LOW_PASS_HZ || facts.tailDecaySec <= ECHO_MAX_TAIL_SEC)
        if (!dampedTail) return "forbidden_echo_undamped_tail"
        if (!facts.landsOnBeatOne) return "forbidden_echo_not_beat_one"
        if (facts.bassClash) return "forbidden_echo_bass_clash"
        return null
    }

    fun echoTailDamped(feedback: Float, lowPassHz: Float, tailSec: Double): Boolean =
        feedback <= ECHO_MAX_FEEDBACK && tailSec <= ECHO_MAX_TAIL_SEC &&
            (lowPassHz <= ECHO_MAX_LOW_PASS_HZ || tailSec <= ECHO_MAX_TAIL_SEC)

    fun hasBeatSteadyOutro(track: TrackAnalysisV3): Boolean {
        val craft = track.craft
        if (craft != null && craft.bars > 0) {
            val n = craft.bars
            val window = max(1, min(4, n))
            val from = n - window
            var steady = 0
            for (b in from until n) {
                val rms = craft.rmsDb.getOrNull(b) ?: continue
                val onset = craft.onsetRate.getOrNull(b) ?: 0f
                if (rms >= craft.coreRmsDb - 9f && onset >= 1.0f) steady++
            }
            return steady >= max(1, window - 1)
        }
        val sections = track.structure.sections.filter {
            it.type != com.music.bitchord.djmix.core.contracts.SectionType.SILENCE
        }
        val last = sections.maxByOrNull { it.endMs }
        if (last != null) {
            val fading = last.type == com.music.bitchord.djmix.core.contracts.SectionType.FADE_OUT ||
                last.type == com.music.bitchord.djmix.core.contracts.SectionType.SILENCE
            val steadyType = last.type in setOf(
                com.music.bitchord.djmix.core.contracts.SectionType.OUTRO,
                com.music.bitchord.djmix.core.contracts.SectionType.CHORUS,
                com.music.bitchord.djmix.core.contracts.SectionType.DROP,
                com.music.bitchord.djmix.core.contracts.SectionType.HOOK,
                com.music.bitchord.djmix.core.contracts.SectionType.INSTRUMENTAL,
                com.music.bitchord.djmix.core.contracts.SectionType.POST_CHORUS,
            )
            if (!fading && steadyType && last.energy >= .75f) return true
        }
        return false
    }

    fun finalSecondVocalPeak(track: TrackAnalysisV3, endMs: Long): Float {
        val end = endMs.coerceIn(0L, max(track.durationMs, 0L))
        val from = (end - (ECHO_VOCAL_TAIL_SEC * 1000).toLong()).coerceAtLeast(0L)
        return TrackSignalOps.maxVocalInWindow(track, from, end) ?: 0f
    }

    fun landsOnBeatOne(incoming: TrackAnalysisV3, landingSourceMs: Long, toleranceMs: Long = 80L): Boolean {
        if (incoming.downbeatsMs.any { abs(it - landingSourceMs) <= toleranceMs }) return true
        val first = incoming.beatsMs.firstOrNull() ?: return false
        return abs(first - landingSourceMs) <= toleranceMs
    }

    fun echoBridgeBars(plan: TransitionPlanV1, move: Vc108Choreography): Double {
        val curves = ClubEngineCurves(plan, move)
        val send = curves.landingSend(EnvelopeKind.ECHO_SEND)
        val outFader = curves.fader(DeckTarget.OUT)
        val inFader = curves.fader(DeckTarget.IN)
        val release = curves.release
        if (release <= 0.0) return 0.0
        val step = 0.02
        var span = 0.0
        var longest = 0.0
        var t = 0.0
        while (t <= release + 1e-9) {
            val echo = ChoreoGuard.evaluateLaneAt(send, t) > 0.01f
            val aGain = ChoreoGuard.evaluateLaneAt(outFader, t)
            val bGain = ChoreoGuard.evaluateLaneAt(inFader, t)
            if (echo && aGain < 0.10f && bGain < MUFFLE_B_AUDIBLE_GAIN) {
                span += step
                if (span > longest) longest = span
            } else span = 0.0
            t += step
        }
        val barSec = (plan.barDurationMs / 1000.0).coerceAtLeast(0.25)
        return longest / barSec
    }

    /**
     * Dual-bass overlap measured from the tracks' own sub-bass evidence and the compiled low-band
     * gains (the same acoustic definition the ranker uses): both decks audible, both low bands
     * carried, both measured bass lines active and within 14 dB for more than one beat (0.35 s).
     */
    fun bassClashAroundStrike(request: PlannerRequest, plan: TransitionPlanV1, move: Vc108Choreography): Boolean {
        val out = request.outTrack
        val incoming = request.inTrack
        val curves = ClubEngineCurves(plan, move)
        val lanes = curves.compiledLanes()
        val duration = plan.overlapDurationMs.toDouble().coerceAtLeast(1.0)
        val stepMs = 200.0
        var overlap = 0.0
        var startMs = 0.0
        while (startMs < duration) {
            val spanMs = min(stepMs, duration - startMs)
            val t = startMs + spanMs * 0.5
            val tSec = t / 1000.0
            val outDry = lanes.outDryGain(tSec)
            val inDry = lanes.inDryGain(tSec)
            if (min(outDry, inDry) > 0.15) {
                // Harmonic wash carves A's low end during the echo-out, matching the ranker's evidence.
                val wash = move.harmonicWash && t >= plan.approachMs && lanes.outFilter == null
                val outSub = outDry * lanes.outBassGain(tSec) * (if (wash) 0.08 else 1.0)
                val inSub = inDry * lanes.inBassGain(tSec)
                if (min(outSub, inSub) > 0.25) {
                    val outBassDb = out.bassAt(plan.outgoingRhythmAt(t))
                    val inBassDb = incoming.bassAt(plan.incomingAt(t))
                    if (outBassDb != null && inBassDb != null && outBassDb > -55.0 && inBassDb > -55.0) {
                        val audOutDb = outBassDb + 20.0 * log10(outSub)
                        val audInDb = inBassDb + 20.0 * log10(inSub)
                        if (min(audOutDb, audInDb) > -55.0 && abs(audOutDb - audInDb) <= 14.0) {
                            overlap += spanMs / 1000.0
                        }
                    }
                }
            }
            startMs += spanMs
        }
        return overlap > 0.35
    }

    fun echoFactsForPlan(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        move: Vc108Choreography? = plan.choreography,
        previousTransitionWasEcho: Boolean = SessionPacer.lastTransitionWasEcho(request),
    ): EchoOutFacts {
        val out = request.outTrack
        val incoming = request.inTrack
        val overlap = plan.overlapDurationMs.toDouble().coerceAtLeast(1.0)
        val strikeMix = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble().coerceIn(0.0, overlap)
        val outAtEnd = plan.outgoingAt(overlap)
        val inAtStrike = plan.incomingAt(strikeMix)
        val curves = move?.let { ClubEngineCurves(plan, it) }
        val feedback = plan.recipeParams[ECHO_FEEDBACK_PARAM]?.toFloat()
            ?: minOf(ECHO_MAX_FEEDBACK, (plan.recipeParams["echoFeedback"]?.toFloat() ?: ECHO_MAX_FEEDBACK))
        val lpf = plan.recipeParams[ECHO_LOW_PASS_PARAM]?.toFloat() ?: ECHO_MAX_LOW_PASS_HZ
        val tail = plan.recipeParams[ECHO_TAIL_PARAM]
            ?: curves?.let { c ->
                val send = c.landingSend(EnvelopeKind.ECHO_SEND)
                val strike = c.strike
                val lastPositive = send.timesSec.zip(send.values)
                    .filter { it.second > 0.01f }.maxOfOrNull { it.first } ?: strike
                (lastPositive - strike).coerceAtLeast(0.0)
            } ?: 0.0
        val bridgeBars = curves?.let { echoBridgeBars(plan, move) } ?: 0.0
        val bassClash = if (curves != null && move != null) bassClashAroundStrike(request, plan, move) else false
        return EchoOutFacts(
            level = request.djLevel,
            tempoGapPct = TrackSignalOps.tempoDeltaPct(out.bpm, incoming.bpm),
            hasBeatSteadyOutro = hasBeatSteadyOutro(out),
            finalSecondVocalPeak = finalSecondVocalPeak(out, outAtEnd),
            echoFeedback = feedback,
            echoLowPassHz = lpf,
            tailDecaySec = tail,
            landsOnBeatOne = landsOnBeatOne(incoming, inAtStrike),
            bassClash = bassClash,
            bSilentBarsUnderEcho = bridgeBars,
            previousTransitionWasEcho = previousTransitionWasEcho,
        )
    }

    fun echoPlanRefusal(request: PlannerRequest, plan: TransitionPlanV1): String? {
        val technique = plan.choreography?.technique
        if (!isEchoOut(plan.recipeId, technique)) return null
        modeRefusal(request.djLevel, plan.recipeId)?.let { return it }
        if (technique == DjTechnique.DUB_ECHO_FREEZE && !echoTierAllowed(request.djLevel)) {
            return "forbidden_hard_echo_out:${plan.recipeId}"
        }
        return echoRefusal(echoFactsForPlan(request, plan))
    }

    fun s4CompileRefusal(plan: TransitionPlanV1, recipeId: String): String? {
        if (!recipeId.trim().equals("S4", ignoreCase = true)) return null
        modeRefusal(plan.djLevel, recipeId)?.let { return it }
        return if (plan.recipeParams[ECHO_GUARD_APPROVED_PARAM] == 1.0) null else "forbidden_hard_echo_out:S4"
    }

    // ---- Rule 4: muffle-and-drop ---------------------------------------------------------------

    data class MuffleSample(val outgoingLowPassHz: Float?, val incomingGain: Float)

    fun muffleAndDropRefusal(samples: Iterable<MuffleSample>): String? {
        for (sample in samples) {
            val lpf = sample.outgoingLowPassHz
            if (lpf != null && lpf < MUFFLE_MAX_LOW_PASS_HZ && sample.incomingGain < MUFFLE_B_AUDIBLE_GAIN) {
                return "forbidden_muffle_and_drop"
            }
        }
        return null
    }

    fun muffleAndDropRefusal(plan: TransitionPlanV1, move: Vc108Choreography?): String? {
        val curves = move?.let { ClubEngineCurves(plan, it) } ?: return null
        val outFilter = curves.filterLane(DeckTarget.OUT) ?: return null
        if (outFilter.kind != EnvelopeKind.LOW_PASS_HZ) return null
        val inFader = curves.fader(DeckTarget.IN)
        val release = curves.release
        if (release <= 0.0) return null
        val steps = max(20, (release / 0.02).toInt())
        val samples = ArrayList<MuffleSample>(steps + 1)
        for (i in 0..steps) {
            val t = release * i / steps
            samples += MuffleSample(
                ChoreoGuard.evaluateLaneAt(outFilter, t),
                ChoreoGuard.evaluateLaneAt(inFader, t),
            )
        }
        return muffleAndDropRefusal(samples)
    }

    // ---- Rule 5: risers and Deck A flanger sweeps only on a real drop --------------------------

    /** Tolerated landing error for a real-drop payoff, in source milliseconds. */
    const val PAYOFF_TOLERANCE_MS: Long = 80L

    /** Techniques that may fire only on a verified B drop at the landing. */
    val PAYOFF_GATED_TECHNIQUES: Set<DjTechnique> = setOf(
        DjTechnique.RISER_BUILD_DROP, DjTechnique.HARMONIC_RISER, DjTechnique.DROP_SWAP,
    )

    /**
     * The strongest verified DROP payoff at [landingMs] (0 when none lands there):
     * craft DROP payoffs within ±[toleranceMs]; without craft features, the measured
     * structure drops/peak sections within one bar, mirroring [hasRealDrop].
     */
    fun payoffScore(incoming: TrackAnalysisV3, landingMs: Long, toleranceMs: Long = PAYOFF_TOLERANCE_MS): Float {
        val craft = incoming.craft
        if (craft != null) {
            return craft.payoffs
                .filter { it.kind == PayoffKind.DROP && abs(it.timeMs - landingMs) <= toleranceMs }
                .maxOfOrNull { it.score } ?: 0f
        }
        val barMs = TrackSignalOps.barDurationMs(incoming).toLong().coerceAtLeast(250L)
        val window = maxOf(toleranceMs, barMs)
        val scores = ArrayList<Float>()
        for (drop in incoming.structure.drops) {
            if (abs(drop.timeMs - landingMs) <= window) scores += drop.strength.coerceIn(0f, 1f)
        }
        for (section in incoming.structure.sections) {
            if (section.type in setOf(
                    com.music.bitchord.djmix.core.contracts.SectionType.DROP,
                    com.music.bitchord.djmix.core.contracts.SectionType.CHORUS,
                ) && abs(section.startMs - landingMs) <= window
            ) {
                // A measured peak section at the landing earns the drop; floor it at the
                // same threshold the boolean check has always granted it.
                scores += maxOf(section.energy.coerceIn(0f, 1f), REAL_DROP_MIN_SCORE)
            }
        }
        return scores.maxOrNull() ?: 0f
    }

    /** Every reachable-grade B drop at or above the real-drop threshold, strongest first. */
    fun realDrops(incoming: TrackAnalysisV3): List<Pair<Long, Float>> {
        val craft = incoming.craft
        if (craft != null) {
            return craft.payoffs
                .filter { it.kind == PayoffKind.DROP && it.score >= REAL_DROP_MIN_SCORE }
                .map { it.timeMs to it.score.coerceIn(0f, 1f) }
                .distinctBy { it.first }
                .sortedWith(compareByDescending<Pair<Long, Float>> { it.second }.thenBy { it.first })
        }
        // Structure labels can sit off the audible impact; resolve each to the musical
        // arrival on the measured grid, exactly as musicalArrivals does for its cues.
        val byTime = LinkedHashMap<Long, Float>()
        for (drop in incoming.structure.drops) {
            if (drop.strength >= REAL_DROP_MIN_SCORE) {
                val at = TrackSignalOps.musicalArrivalAt(incoming, drop.timeMs)
                byTime[at] = maxOf(byTime[at] ?: 0f, drop.strength.coerceIn(0f, 1f))
            }
        }
        for (section in incoming.structure.sections) {
            if (section.type in setOf(
                    com.music.bitchord.djmix.core.contracts.SectionType.DROP,
                    com.music.bitchord.djmix.core.contracts.SectionType.CHORUS,
                )
            ) {
                val score = maxOf(section.energy.coerceIn(0f, 1f), REAL_DROP_MIN_SCORE)
                val at = TrackSignalOps.musicalArrivalAt(incoming, section.startMs)
                byTime[at] = maxOf(byTime[at] ?: 0f, score)
            }
        }
        return byTime.entries.map { it.key to it.value }
            .sortedWith(compareByDescending<Pair<Long, Float>> { it.second }.thenBy { it.first })
    }

    fun hasRealDrop(incoming: TrackAnalysisV3, landingMs: Long, toleranceMs: Long = PAYOFF_TOLERANCE_MS): Boolean =
        payoffScore(incoming, landingMs, toleranceMs) >= REAL_DROP_MIN_SCORE

    // ---- True double drop: both landings are stored, breakdown-backed drops -------------------
    //
    // The lead's reach census definition (double-drop/reach.py, HOOK-GENERAL R3): a stored
    // payoff — DROP or CHORUS_PAYOFF — whose sub-bass rises at least
    // [DOUBLE_DROP_MIN_SUB_RISE_DB] dB from its bass breakdown (recomputed from craft.subDb:
    // next-4-bar mean minus the smallest of the last 1/2/4-bar means, so a one-bar dip
    // counts) to the four bars after it. No score or tension floor: the reference incoming
    // drop scores .56, below REAL_DROP_MIN_SCORE, and s07's drop has a one-bar breakdown
    // the stored subRiseDb field (4-bar window) understates.

    /** Recomputed sub-bass rise at [payoff], or null when the stored bars cannot say. */
    fun doubleDropSubRiseDb(track: TrackAnalysisV3, payoff: PayoffBar): Float? {
        val sub = track.craft?.subDb ?: return null
        val bar = payoff.bar
        if (bar !in 1 until sub.size) return null
        val now = sub.subList(bar, minOf(bar + 4, sub.size)).average().toFloat()
        val before = listOf(1, 2, 4).minOf { q ->
            val from = maxOf(0, bar - q)
            sub.subList(from, bar).average().toFloat()
        }
        return now - before
    }

    /** Stored drops on [track] that can anchor one side of a true double drop. */
    fun verifiedDoubleDrops(track: TrackAnalysisV3, outgoingSide: Boolean): List<PayoffBar> {
        val craft = track.craft ?: return emptyList()
        if (track.bpm <= 1.0 || track.durationMs <= 0L) return emptyList()
        val barMs = 240_000.0 / track.bpm
        val verified = craft.payoffs.filter { payoff ->
            (doubleDropSubRiseDb(track, payoff) ?: 0f) >= DOUBLE_DROP_MIN_SUB_RISE_DB &&
                track.beatsMs.count { it < payoff.timeMs } >= 32 &&
                if (outgoingSide) track.durationMs - payoff.timeMs >= DOUBLE_DROP_MIN_OUT_BARS_AFTER * barMs
                else payoff.timeMs <= DOUBLE_DROP_MAX_IN_DEPTH * track.durationMs
        }
        if (outgoingSide || verified.isEmpty()) return verified.sortedBy { it.timeMs }
        // Incoming side only: the landing must carry real bass (it owns the bass from
        // the strike). A quiet first bass entry can out-rise the real drop from
        // silence (s05: 31.5 dB rise to a level 11.7 dB under the song's own bass).
        // Keep drops whose 4-bar sub mean sits within 8 dB of the song's 75th
        // percentile sub level; if none remain, there is no double drop for the pair.
        val sub = craft.subDb
        if (sub.size < 8) return verified.sortedBy { it.timeMs }
        val sortedSub = sub.sorted()
        val p75 = sortedSub[((sortedSub.size - 1) * .75f).roundToInt().coerceIn(0, sortedSub.lastIndex)]
        val carrying = verified.filter { payoff ->
            val from = payoff.bar.coerceIn(0, sub.lastIndex)
            val to = minOf(sub.lastIndex, from + 3)
            sub.subList(from, to + 1).average().toFloat() >= p75 - 8f
        }
        return carrying.sortedBy { it.timeMs }
    }

    /** True when a verified drop for this side sits within tolerance of [landingMs]. */
    fun hasVerifiedDoubleDrop(track: TrackAnalysisV3, landingMs: Long, outgoingSide: Boolean,
        toleranceMs: Long = PAYOFF_TOLERANCE_MS): Boolean =
        verifiedDoubleDrops(track, outgoingSide).any { abs(it.timeMs - landingMs) <= toleranceMs }

    /** Octave-folded tempo gap (0 = identical after folding by powers of two). */
    fun foldedTempoGap(outBpm: Double, inBpm: Double): Double {
        if (!outBpm.isFinite() || !inBpm.isFinite() || minOf(outBpm, inBpm) <= 1.0) return Double.MAX_VALUE
        val r = ln(inBpm / outBpm) / ln(2.0)
        return abs(2.0.pow(r - r.roundToInt()) - 1.0)
    }

    /**
     * Whether this pair can produce a true double drop at all: a verified drop with runway on
     * both sides, beat-matchable tempo (folded gap about 6% or less, both grids steady), and
     * fitting keys by name. Stored keyConfidence is near zero everywhere, so no confidence
     * floor is applied (it would zero the census); instead both parsed key names must sit
     * within one step on the Camelot wheel (circular distance, relative major/minor and the
     * diagonal neighbours included). Unparseable keys do not verify.
     */
    fun doubleDropPairVerified(out: TrackAnalysisV3, incoming: TrackAnalysisV3): Boolean {
        if (minOf(out.gridConfidence, incoming.gridConfidence) < .65f) return false
        if (foldedTempoGap(out.bpm, incoming.bpm) > DOUBLE_DROP_MAX_TEMPO_GAP) return false
        val outKey = CamelotKey.parse(out.keyCamelot) ?: return false
        val inKey = CamelotKey.parse(incoming.keyCamelot) ?: return false
        if (outKey.circularDistance(inKey) > 1) return false
        return verifiedDoubleDrops(out, outgoingSide = true).isNotEmpty() &&
            verifiedDoubleDrops(incoming, outgoingSide = false).isNotEmpty()
    }

    /**
     * Clashing-keys variant eligibility (owner-approved python CL branch): the same verified
     * drops and tempo fit as [doubleDropPairVerified], but the keys do not fit — they clash
     * (circular distance > 1) or either key cannot be read. The shape keeps B muffled and
     * bassless before the drop and A top-only after it, so the two basses never meet. Fitting
     * keys take the aligned shape; the aligned shape never runs on clashing keys.
     */
    fun doubleDropClashVerified(out: TrackAnalysisV3, incoming: TrackAnalysisV3): Boolean {
        if (minOf(out.gridConfidence, incoming.gridConfidence) < .65f) return false
        if (foldedTempoGap(out.bpm, incoming.bpm) > DOUBLE_DROP_MAX_TEMPO_GAP) return false
        val outKey = CamelotKey.parse(out.keyCamelot)
        val inKey = CamelotKey.parse(incoming.keyCamelot)
        if (outKey != null && inKey != null && outKey.circularDistance(inKey) <= 1) return false
        return verifiedDoubleDrops(out, outgoingSide = true).isNotEmpty() &&
            verifiedDoubleDrops(incoming, outgoingSide = false).isNotEmpty()
    }

    /** A DOUBLE_DROP plan that is not stamped, or whose frozen landings are not verified drops. */
    fun doubleDropRefusal(request: PlannerRequest, plan: TransitionPlanV1): String? {
        if (plan.recipeParams[TRUE_DOUBLE_DROP_PARAM] != 1.0) return "forbidden_unearned_double_drop"
        val out = request.outTrack
        val incoming = request.inTrack
        val clash = plan.recipeParams[DOUBLE_DROP_CLASH_PARAM] == 1.0
        val pairOk = if (clash) doubleDropClashVerified(out, incoming)
            else doubleDropPairVerified(out, incoming)
        if (!pairOk) return "forbidden_unearned_double_drop"
        val strikeMix = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        val outLanding = plan.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS]?.takeIf { it.isFinite() }
            ?.roundToLong() ?: plan.outgoingRhythmAt(strikeMix)
        if (!hasVerifiedDoubleDrop(out, outLanding, outgoingSide = true)) {
            return "forbidden_unearned_double_drop"
        }
        if (!hasVerifiedDoubleDrop(incoming, planLandingMs(request, plan), outgoingSide = false)) {
            return "forbidden_unearned_double_drop"
        }
        return null
    }

    /**
     * The one scheduled gate a true double drop may use (owner-approved 24 Dec): a two-bar
     * 8ths->16ths chop on OUT ending one bar before the shared strike. Today's swell gate
     * (peak at most [GATE_SWELL_MAX_PEAK]) is untouched; anything deeper is this scheduled
     * gate or it is refused. Stutter slices (negative division) stay refused everywhere.
     */
    fun scheduledGateRefusal(plan: TransitionPlanV1, script: TransitionScriptV1): String? {
        // The scheduled chop is a double-drop shape; legacy swell peaks on other techniques
        // are untouched by the allowance below.
        if (plan.choreography?.technique?.signatureMove != DjTechnique.DOUBLE_DROP) return null
        val lane = script.envelopes.firstOrNull {
            it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.GATE_DEPTH
        } ?: return null
        val peak = lane.values.maxOrNull() ?: 0f
        if (peak <= GATE_SWELL_MAX_PEAK) return null
        if (plan.recipeParams[TRUE_DOUBLE_DROP_PARAM] != 1.0) return "forbidden_unearned_gate_chop"
        val gate = script.fxParams.gate
        if (gate == null || !gate.enabled || gate.isStutter || gate.divisionStepsPerBeat != 2f) {
            return "forbidden_unearned_gate_chop"
        }
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
        val bar = plan.barDurationMs.coerceAtLeast(1L) / 1000.0
        val windowStart = strike - 3 * bar
        val windowEnd = strike - bar
        val nonzero = lane.timesSec.zip(lane.values).filter { it.second > 0f }
        if (nonzero.isEmpty()) return "forbidden_unearned_gate_chop"
        if (nonzero.first().first < windowStart - 1e-6 || nonzero.last().first > windowEnd + 1e-6) {
            return "forbidden_unearned_gate_chop"
        }
        return if (peak in 0f..1f) null else "forbidden_unearned_gate_chop"
    }

    /** B's source position at the swap: the frozen strike event when present, else the played clock. */
    @Suppress("UNUSED_PARAMETER")
    fun planLandingMs(request: PlannerRequest, plan: TransitionPlanV1): Long {
        plan.recipeParams[MusicalEventAlignment.IN_SOURCE_MS]?.let { frozen ->
            if (frozen.isFinite()) return frozen.roundToLong()
        }
        val overlap = plan.overlapDurationMs.toDouble().coerceAtLeast(1.0)
        val strikeMix = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble().coerceIn(0.0, overlap)
        return plan.incomingAt(strikeMix)
    }

    fun riserRefusal(incoming: TrackAnalysisV3, landingMs: Long, technique: DjTechnique?): String? {
        if (technique !in setOf(DjTechnique.RISER_BUILD_DROP, DjTechnique.HARMONIC_RISER)) return null
        return if (hasRealDrop(incoming, landingMs)) null else "forbidden_unearned_riser:${technique?.name}"
    }

    /** [PAYOFF_GATED_TECHNIQUES] never fire absent a real B drop at the landing. */
    fun dropMoveRefusal(incoming: TrackAnalysisV3, landingMs: Long, technique: DjTechnique?): String? {
        if (technique !in PAYOFF_GATED_TECHNIQUES) return null
        if (hasRealDrop(incoming, landingMs)) return null
        return if (technique == DjTechnique.DROP_SWAP) "forbidden_unearned_drop_swap"
        else "forbidden_unearned_riser:${technique?.name}"
    }

    /**
     * The craft detector's DROP label at [landingMs], or null when the track carries no craft
     * features. The label already encodes the sustained sub-bass return and bass continuity (at
     * the composite threshold, or at the section-hinted floor for a drop that cuts in); the craft
     * HOOK_BUILD_DROP landing gate accepts that label with the spec's sub-rise and positive-build
     * floors, so its flanger earns from the same label instead of re-gating the composite score.
     */
    fun hasCraftDropLabel(incoming: TrackAnalysisV3, landingMs: Long, toleranceMs: Long = PAYOFF_TOLERANCE_MS): Boolean? =
        incoming.craft?.payoffs?.any { it.kind == PayoffKind.DROP && abs(it.timeMs - landingMs) <= toleranceMs }

    fun flangerRefusal(incoming: TrackAnalysisV3, landingMs: Long): String? =
        if (hasCraftDropLabel(incoming, landingMs) ?: hasRealDrop(incoming, landingMs)) null
        else "forbidden_unearned_flanger"

    fun planLandsOnRealDrop(request: PlannerRequest, plan: TransitionPlanV1): Boolean =
        hasRealDrop(request.inTrack, planLandingMs(request, plan))

    fun dropPayoffAllowsEffects(plan: TransitionPlanV1): Boolean =
        plan.recipeParams[DROP_PAYOFF_VERIFIED_PARAM]?.let { it != 0.0 } ?: true

    // ---- Rule 6: loops are whole bars from a phrase start ---------------------------------------

    fun loopRefusal(
        loop: HookLoop,
        features: CraftFeaturesV1,
        track: TrackAnalysisV3? = null,
        move: CraftMove? = null,
    ): String? {
        if (loop.bars !in 1..2) return "forbidden_loop_not_whole_bars"
        // Beat-offset loops (pickup-beat starts) keep whole-bar length and closure; phrase/bar
        // alignment is replaced by beat alignment, hook-and-drop only (see CraftPlanner.hooks).
        val beatOffset = loop.startBeatInBar > 0
        if (!beatOffset && !features.isPhraseStart(loop.startBar)) return "forbidden_loop_mid_phrase"
        if (beatOffset && move != CraftMove.HOOK_BUILD_DROP) return "forbidden_loop_mid_phrase"
        val endBar = loop.startBar + loop.bars
        val start = features.barStartMs.getOrNull(loop.startBar) ?: return "forbidden_loop_out_of_range"
        val end = features.barStartMs.getOrNull(endBar) ?: features.endMs
        if ((!beatOffset && (loop.startMs != start || loop.endMs != end)) || loop.endMs <= loop.startMs) return "forbidden_loop_not_whole_bars"
        if (beatOffset && track != null && track.beatsMs.none {
                val d = loop.startMs - it
                // On its beat, within the detector's two-frame valley micro-adjustment.
                abs(d) <= 50L
            }) return "forbidden_loop_not_whole_bars"
        if (loop.vocalClosure < LOOP_MIN_VOCAL_CLOSURE) return "forbidden_loop_mid_word"
        val floor = if (move == CraftMove.HOOK_BUILD_DROP) HOOK_BUILD_DROP_MIN_SCORE else LOOP_MIN_SCORE
        if (loop.score < floor) return "forbidden_loop_low_score"
        if (move == CraftMove.HOOK_BUILD_DROP && loop.hookSalience < .5f) return "forbidden_loop_low_hook_salience"
        if (track != null && track.bpm > 1.0) {
            val expected = 240_000.0 * loop.bars / track.bpm
            if (abs(loop.endMs - loop.startMs - expected) > 15.0) return "forbidden_loop_not_whole_bars"
        }
        return null
    }

    fun planRefusal(request: PlannerRequest, plan: TransitionPlanV1): String? {
        echoPlanRefusal(request, plan)?.let { return it }
        val move = plan.choreography
        val technique = move?.technique
        val landingMs = planLandingMs(request, plan)
        if (technique in PAYOFF_GATED_TECHNIQUES) {
            dropMoveRefusal(request.inTrack, landingMs, technique)?.let { return it }
        }
        if (technique == DjTechnique.DOUBLE_DROP) {
            doubleDropRefusal(request, plan)?.let { return it }
        }
        if (move?.craft?.move == CraftMove.HOOK_BUILD_DROP) {
            flangerRefusal(request.inTrack, landingMs)?.let { return it }
        }
        muffleAndDropRefusal(plan, move)?.let { return it }
        val craftMove = move?.craft?.move
        if (craftMove in setOf(CraftMove.PHRASE_LOOP_CARRY, CraftMove.HOOK_BUILD_DROP)) {
            val features = request.outTrack.craft
            val startSec = move?.outgoingLoopStartSec
            val endSec = move?.outgoingLoopEndSec
            if (features == null || startSec == null || endSec == null) return "forbidden_loop_missing"
            val loop = features.loops.firstOrNull {
                abs(it.startMs - startSec * 1000.0) <= 2.0 && abs(it.endMs - endSec * 1000.0) <= 2.0
            } ?: return "forbidden_loop_not_found"
            loopRefusal(loop, features, request.outTrack, craftMove)?.let { return it }
        }
        return null
    }

    private val DROP_PAYOFF_EFFECT_TECHNIQUES = setOf(
        DjTechnique.RISER_BUILD_DROP, DjTechnique.HARMONIC_RISER, DjTechnique.DROP_SWAP,
        DjTechnique.DOUBLE_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
        DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.STAGGERED_STEM_SHUFFLE,
    )

    fun guardPlan(request: PlannerRequest, plan: TransitionPlanV1): TransitionPlanV1? =
        guardPlan(request, plan, null)

    internal fun guardPlan(request: PlannerRequest, plan: TransitionPlanV1, trace: PlanTrace?): TransitionPlanV1? {
        val refusal = planRefusal(request, plan)
        if (refusal != null) {
            // Diagnostic only: the refusal just computed here is the code the hook trace records.
            if (trace != null && plan.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP) {
                trace.hookDrop.hit("guard:" + refusal.substringBefore(':'))
            }
            return null
        }
        val move = plan.choreography
        val technique = move?.technique
        var params = plan.recipeParams
        if (isEchoOut(plan.recipeId, technique)) {
            val facts = echoFactsForPlan(request, plan, move)
            val tail = min(facts.tailDecaySec, ECHO_MAX_TAIL_SEC)
            val feedback = min(facts.echoFeedback, ECHO_MAX_FEEDBACK)
            params = params + mapOf(
                ECHO_GUARD_APPROVED_PARAM to 1.0,
                ECHO_FEEDBACK_PARAM to feedback.toDouble(),
                ECHO_TAIL_PARAM to tail,
                ECHO_LOW_PASS_PARAM to min(facts.echoLowPassHz, ECHO_MAX_LOW_PASS_HZ).toDouble(),
            )
        }
        if (technique in DROP_PAYOFF_EFFECT_TECHNIQUES || move?.craft?.move == CraftMove.HOOK_BUILD_DROP) {
            val landingMs = planLandingMs(request, plan)
            // A stamped true double drop already re-verified both landings in planRefusal
            // above; its incoming drop may legitimately score below the single-drop floor.
            val realDrop = (if (move?.craft?.move == CraftMove.HOOK_BUILD_DROP) {
                hasCraftDropLabel(request.inTrack, landingMs) ?: hasRealDrop(request.inTrack, landingMs)
            } else hasRealDrop(request.inTrack, landingMs)) ||
                (technique == DjTechnique.DOUBLE_DROP && plan.recipeParams[TRUE_DOUBLE_DROP_PARAM] == 1.0)
            params = params + (DROP_PAYOFF_VERIFIED_PARAM to if (realDrop) 1.0 else 0.0)
        }
        return if (params == plan.recipeParams) plan else plan.copy(recipeParams = params)
    }
}
