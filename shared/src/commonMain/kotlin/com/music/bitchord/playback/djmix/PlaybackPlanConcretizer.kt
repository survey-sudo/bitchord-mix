package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.loopmix.PlaybackDeckGeometry
import com.music.bitchord.playback.loopmix.PlaybackGeometryQualification
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.PhraseConfig
import com.music.bitchord.playback.smart.PhrasePlanner
import com.music.bitchord.playback.smart.PhraseScript
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionMoves
import com.music.bitchord.playback.smart.alignTempoOctave
import com.music.bitchord.playback.smart.camelotCode
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.PlaybackChoreoPreparation
import com.music.bitchord.playback.smart.choreo.RecipeId
import com.music.bitchord.playback.smart.choreo.StructureView
import com.music.bitchord.playback.smart.entryKeyConfidence
import com.music.bitchord.playback.smart.entryKeyForMix
import com.music.bitchord.playback.smart.exitKeyConfidence
import com.music.bitchord.playback.smart.exitKeyForMix
import com.music.bitchord.playback.smart.regionalCamelotSteps
import com.music.bitchord.playback.smart.shouldDeclineToMix
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The production concrete-plan builder for an already frozen core planner decision. */
object PlaybackPlanConcretizer {
    data class Input(
        val outId: String,
        val inId: String,
        val outAnalysis: TrackAnalysis,
        val inAnalysis: TrackAnalysis,
        val outSongMap: SongMap?,
        val inSongMap: SongMap?,
        val sungOut: List<LoopMix.Span>?,
        val sungIn: List<LoopMix.Span>?,
        val djLevel: DjLevel,
        val sampleRate: Int,
        val positionSec: Double,
        val albumOrder: Boolean,
        val stemsExpected: Boolean,
        val preferStraight: Boolean = false,
        val excludedRecipes: Set<RecipeId> = emptySet(),
        val caps: Int = 0,
        val preferNoStemVariant: Boolean = false,
    )

    data class ConcretePlan(
        val plan: LoopMix.Plan?,
        val phraseScript: PhraseScript? = null,
        val v2Prep: PlaybackChoreoPreparation.Prep? = null,
        val exitWindowSec: ClosedFloatingPointRange<Double>? = null,
        val entryCueSec: Double? = null,
        val pathHint: String = "v2-native",
        val fallbackReason: String = "",
        val straightRateMode: StraightRateMode? = null,
        /** Optional legacy display preview; canonical execution still uses the frozen recipe. */
        val previewRecipe: RecipeId? = null,
        val transitionPlanV1: TransitionPlanV1? = null,
        val frozenRecipe: RecipeV2? = null,
        val refusalReason: RefusalReason? = null,
    )

    fun buildConcreteFromPlanV1(
        v1: TransitionPlanV1,
        input: Input,
        outDur: Double,
        inDur: Double,
        configuration: PlaybackChoreoPreparation.Configuration,
        history: PlaybackChoreoPreparation.History,
        onPreparationFailure: (Throwable) -> Unit = {},
    ): ConcretePlan? {
        val frozen = quantizeLoopDeclarations(v1, input.sampleRate, outDur, inDur) ?: return ConcretePlan(
            plan = null, transitionPlanV1 = v1, frozenRecipe = RecipeRegistry.byId(v1.recipeId),
            fallbackReason = "canonical_loop_source_unavailable", refusalReason = RefusalReason.HANDOFF_INVALID_GEOMETRY,
        )
        return buildQuantizedFromPlanV1(frozen, input, outDur, inDur, configuration, history, onPreparationFailure)
    }

    /** Keep source bounds and event times on the same sample grid as native geometry. */
    private fun quantizeLoopDeclarations(v1: TransitionPlanV1, sr: Int, outDur: Double, inDur: Double): TransitionPlanV1? {
        val move = v1.choreography ?: return v1
        if (sr <= 0) return null
        fun sample(sec: Double) = (sec * sr).roundToLong() / sr.toDouble()
        fun loop(start: Double?, end: Double?, from: Double?, until: Double?, duration: Double): List<Double>? {
            val values = listOf(start, end, from, until)
            if (values.all { it == null }) return emptyList()
            if (values.any { it == null || !it.isFinite() || it < 0 } || !duration.isFinite()) return null
            val a = sample(start!!)
            val b = sample(end!!)
            val on = sample(from!!)
            val off = sample(until!!)
            // Preserve a whole captured phrase; do not shrink a four-bar loop
            // into a fractional bar merely to satisfy a radio edit's EOF.
            if (b <= a || b + .008 > duration + 1.0 / sr || off <= on ||
                off > v1.overlapDurationMs / 1000.0 + 1.0 / sr) return null
            return listOf(a, b, on, off)
        }
        val out = loop(move.outgoingLoopStartSec, move.outgoingLoopEndSec,
            move.outgoingLoopStartMixSec, move.outgoingLoopReleaseMixSec, outDur) ?: return null
        val inn = loop(move.incomingLoopStartSec, move.incomingLoopEndSec,
            move.incomingLoopStartMixSec, move.incomingLoopReleaseMixSec, inDur) ?: return null
        return v1.copy(choreography = move.copy(
            outgoingLoopStartSec = out.getOrNull(0), outgoingLoopEndSec = out.getOrNull(1),
            outgoingLoopStartMixSec = out.getOrNull(2), outgoingLoopReleaseMixSec = out.getOrNull(3),
            incomingLoopStartSec = inn.getOrNull(0), incomingLoopEndSec = inn.getOrNull(1),
            incomingLoopStartMixSec = inn.getOrNull(2), incomingLoopReleaseMixSec = inn.getOrNull(3),
        ))
    }

    private fun buildQuantizedFromPlanV1(
        v1: TransitionPlanV1,
        input: Input,
        outDur: Double,
        inDur: Double,
        configuration: PlaybackChoreoPreparation.Configuration,
        history: PlaybackChoreoPreparation.History,
        onPreparationFailure: (Throwable) -> Unit,
    ): ConcretePlan? {
        val outA = input.outAnalysis
        val inA = input.inAnalysis
        val exitSec = v1.frozenExitMs / 1000.0
        val barSec = (v1.barDurationMs / 1000.0).coerceAtLeast(0.5)
        val overlapBars = (v1.overlapDurationMs.toDouble() / v1.barDurationMs.coerceAtLeast(500L))
            .roundToInt().coerceIn(1, 16)
        val requestedRecipe = RecipeId.fromCode(v1.recipeId)
        val frozenRecipe = RecipeRegistry.byId(v1.recipeId)
        val effectiveNoStem = input.preferNoStemVariant || !input.stemsExpected || v1.requiredStems.isEmpty()

        // Try matching LOOP geometry via candidate builder only when aligned to PairPlanner's frozen window.
        if (!input.preferStraight && v1.geometry == TransitionGeometry.LOOP) {
            val crown = LoopMix.plan(
                out = outA,
                outDuration = outDur,
                inn = inA,
                inDuration = inDur,
                earliestOutSec = (exitSec - barSec).coerceAtLeast(input.positionSec + 0.5),
                sungOut = input.sungOut,
                sungIn = input.sungIn,
                playableOutDurationSec = outDur,
            )
            if (crown != null && matchesFrozenSources(v1, crown, input)) {
                val stamped = carryFrozenHold(v1, stamp(crown, outA, inA))
                    ?: return holdRefusal(v1, frozenRecipe)
                val prep = runCatching { PlaybackChoreoPreparation.prepare(
                    plan = stamped,
                    script = null,
                    outAnalysis = outA,
                    inAnalysis = inA,
                    outSongMap = input.outSongMap,
                    inSongMap = input.inSongMap,
                    level = input.djLevel,
                    outId = input.outId,
                    inId = input.inId,
                    sampleRate = input.sampleRate,
                    albumOrder = input.albumOrder,
                    stemsExpected = !effectiveNoStem,
                    excludedRecipes = input.excludedRecipes,
                    caps = input.caps,
                    configuration = configuration, history = history,
                ) }.onFailure(onPreparationFailure).getOrNull()?.let { base ->
                    PlaybackChoreoPreparation.Prep(
                        plan = applyAdoptionAtOverride(base.plan, v1),
                        forced = base.forced,
                        forcedRecipe = requestedRecipe,
                        caps = base.caps,
                        level = base.level,
                        outStructure = base.outStructure,
                        inStructure = base.inStructure,
                        pairKey = base.pairKey,
                        albumOrder = base.albumOrder,
                        note = base.note,
                        sampleRate = base.sampleRate,
                        straightRateMode = base.straightRateMode,
                        excludedRecipes = base.excludedRecipes,
                    )
                }
                if (prep != null && prep.plan.handoff == null && matchesFrozenSources(v1, prep.plan, input)) {
                    return ConcretePlan(
                        plan = prep.plan,
                        phraseScript = null,
                        v2Prep = prep,
                        exitWindowSec = prep.plan.out.loopStart..(prep.plan.out.loopStart + LoopMix.Clock(prep.plan).releaseAt),
                        entryCueSec = prep.plan.inn.loopStart,
                        pathHint = "v2-native",
                        transitionPlanV1 = freezeRuntimeRecipeParams(v1, prep.plan),
                        frozenRecipe = frozenRecipe,
                    )
                }
            }
            // Deterministic direct fallback: build the frozen LOOP plan from
            // TransitionPlanV1 itself instead of hoping legacy LoopMix.plan
            // picks the same millisecond.
            buildLoopFromV1(v1, input, outDur, inDur, overlapBars, requestedRecipe)?.let { return it }
        }

        // Try matching BRIDGE geometry via PhrasePlanner / LoopMix.bridge only when aligned to PairPlanner's window.
        if (!input.preferStraight && v1.geometry == TransitionGeometry.BRIDGE) {
            val steps = regionalCamelotSteps(outA, inA)
            val phraseChoice = if (PhraseConfig.PHRASE_PLANNER_ENABLED && !shouldDeclineToMix(outA, inA)) {
                runCatching {
                    PhrasePlanner.select(
                        input.outSongMap,
                        input.inSongMap,
                        steps,
                        outA.bpm,
                        inA.bpm,
                        earliestExitSec = (exitSec - barSec).coerceAtLeast(input.positionSec + 0.5),
                        playableOutDurationSec = outDur,
                        outAnalysis = outA,
                        inAnalysis = inA,
                    )
                }.getOrNull()
            } else null
            if (phraseChoice != null) {
                val script = TransitionMoves.compile(
                    phraseChoice, outA.bpm, inA.bpm,
                    outgoingId = input.outId,
                    incomingId = input.inId,
                )
                if (matchesFrozenSources(v1, script.plan, input)) {
                    val stamped = carryFrozenHold(v1, stamp(script.plan, outA, inA), script.incomingHoldSec)
                        ?: return holdRefusal(v1, frozenRecipe)
                    val base = runCatching { PlaybackChoreoPreparation.prepare(
                        plan = stamped,
                        script = script,
                        outAnalysis = outA,
                        inAnalysis = inA,
                        outSongMap = input.outSongMap,
                        inSongMap = input.inSongMap,
                        level = input.djLevel,
                        outId = input.outId,
                        inId = input.inId,
                        sampleRate = input.sampleRate,
                        albumOrder = input.albumOrder,
                        stemsExpected = !effectiveNoStem,
                        excludedRecipes = input.excludedRecipes,
                        caps = input.caps,
                        configuration = configuration, history = history,
                    ) }.onFailure(onPreparationFailure).getOrNull()
                    if (base != null && base.plan.handoff == null && matchesFrozenSources(v1, base.plan, input)) {
                        val prep = PlaybackChoreoPreparation.Prep(
                            plan = applyAdoptionAtOverride(base.plan, v1),
                            forced = base.forced,
                            forcedRecipe = requestedRecipe,
                            caps = base.caps,
                            level = base.level,
                            outStructure = base.outStructure,
                            inStructure = base.inStructure,
                            pairKey = base.pairKey,
                            albumOrder = base.albumOrder,
                            note = base.note,
                            sampleRate = base.sampleRate,
                            straightRateMode = base.straightRateMode,
                            excludedRecipes = base.excludedRecipes,
                        )
                        return ConcretePlan(
                            plan = prep.plan,
                            phraseScript = script,
                            v2Prep = prep,
                            exitWindowSec = prep.plan.out.loopStart..(prep.plan.out.loopStart + LoopMix.Clock(prep.plan).releaseAt),
                            entryCueSec = prep.plan.inn.loopStart,
                            pathHint = "v2-native",
                            transitionPlanV1 = freezeRuntimeRecipeParams(v1, prep.plan),
                            frozenRecipe = frozenRecipe,
                        )
                    }
                }
            }
            val bridge = LoopMix.bridge(
                out = outA,
                outDuration = outDur,
                inn = inA,
                inDuration = inDur,
                earliestOutSec = (exitSec - barSec).coerceAtLeast(input.positionSec + 0.5),
                sungOut = input.sungOut,
                sungIn = input.sungIn,
                playableOutDurationSec = outDur,
            )
            if (bridge != null && bridge.handoff == null && matchesFrozenSources(v1, bridge, input)) {
                val stamped = carryFrozenHold(v1, stamp(bridge, outA, inA))
                    ?: return holdRefusal(v1, frozenRecipe)
                val base = runCatching { PlaybackChoreoPreparation.prepare(
                    plan = stamped,
                    script = null,
                    outAnalysis = outA,
                    inAnalysis = inA,
                    outSongMap = input.outSongMap,
                    inSongMap = input.inSongMap,
                    level = input.djLevel,
                    outId = input.outId,
                    inId = input.inId,
                    sampleRate = input.sampleRate,
                    albumOrder = input.albumOrder,
                    stemsExpected = !effectiveNoStem,
                    excludedRecipes = input.excludedRecipes,
                    caps = input.caps,
                    configuration = configuration, history = history,
                ) }.onFailure(onPreparationFailure).getOrNull()
                if (base != null && matchesFrozenSources(v1, base.plan, input)) {
                    val prep = PlaybackChoreoPreparation.Prep(
                        plan = applyAdoptionAtOverride(base.plan, v1),
                        forced = base.forced,
                        forcedRecipe = requestedRecipe,
                        caps = base.caps,
                        level = base.level,
                        outStructure = base.outStructure,
                        inStructure = base.inStructure,
                        pairKey = base.pairKey,
                        albumOrder = base.albumOrder,
                        note = base.note,
                        sampleRate = base.sampleRate,
                        straightRateMode = base.straightRateMode,
                        excludedRecipes = base.excludedRecipes,
                    )
                    return ConcretePlan(
                        plan = prep.plan,
                        phraseScript = null,
                        v2Prep = prep,
                        exitWindowSec = prep.plan.out.loopStart..(prep.plan.out.loopStart + LoopMix.Clock(prep.plan).releaseAt),
                        entryCueSec = prep.plan.inn.loopStart,
                        pathHint = "v2-native",
                        transitionPlanV1 = freezeRuntimeRecipeParams(v1, prep.plan),
                        frozenRecipe = frozenRecipe,
                    )
                }
            }
            // Deterministic direct fallback: build the frozen BRIDGE plan from
            // TransitionPlanV1 itself (no recipe allowlist) instead of hoping
            // legacy PhrasePlanner/LoopMix.bridge picks the same millisecond.
            buildBridgeFromV1(v1, input, outDur, inDur, overlapBars, requestedRecipe)?.let { return it }
        }

        // A frozen loop/bridge cannot be replaced by a straight plan or a different recipe.
        return (if (v1.geometry == TransitionGeometry.STRAIGHT) {
            buildStraightFromV1(v1, input, outDur, inDur, overlapBars, requestedRecipe)
        } else null) ?: ConcretePlan(
            plan = null,
            transitionPlanV1 = v1,
            frozenRecipe = frozenRecipe,
            fallbackReason = "canonical_frozen_geometry_unavailable:${v1.recipeId}",
            refusalReason = RefusalReason.HANDOFF_INVALID_GEOMETRY,
        )
    }

    internal fun applyAdoptionAtOverride(plan: LoopMix.Plan, v1: TransitionPlanV1): LoopMix.Plan {
        val defaultClock = LoopMix.Clock(plan)
        if (defaultClock.beats <= 0 || plan.out.beatSec <= 0.0) return plan
        val swapBeats = ((v1.swapDownbeatMs - v1.frozenExitMs).toDouble() / (plan.out.beatSec * 1000.0))
            .coerceIn(0.0, defaultClock.beats.toDouble())
        val k = swapBeats.toInt().coerceIn(0, defaultClock.beats - 1)
        val frac = swapBeats - k
        val swapMixSec = defaultClock.beatTimes[k] + frac * (defaultClock.beatTimes[k + 1] - defaultClock.beatTimes[k])
        return when {
            swapMixSec >= defaultClock.releaseAt - 2.0 ->
                plan.copy(adoptionAtOverrideSec = defaultClock.releaseAt)
            swapMixSec > defaultClock.handoffAt + 0.5 ->
                plan.copy(adoptionAtOverrideSec = swapMixSec.coerceIn(defaultClock.handoffAt, defaultClock.releaseAt))
            else -> plan
        }
    }

    private fun buildStraightFromV1(
        v1: TransitionPlanV1,
        input: Input,
        outDur: Double,
        inDur: Double,
        requestedBars: Int,
        requestedRecipe: RecipeId?,
    ): ConcretePlan? {
        val outA = input.outAnalysis
        val inA = input.inAnalysis
        val outBpm = outA.tailBeats?.bpm?.takeIf { it.isFinite() && it > 1.0 }
            ?: outA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: 120.0
        val inBpm = inA.headBeats?.bpm?.takeIf { it.isFinite() && it > 1.0 }
            ?: inA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: outBpm
        val vc108Timing = v1.choreography?.takeIf { move ->
            v1.recipeParams["clubEngine"] == 1.0 || move.family == DjArchetypeFamily.TEMPO_BRIDGE ||
                move.family == DjArchetypeFamily.CLEAN_PHRASE_HANDOVER
        }?.let { move ->
            val trimRunway = if (move.deckBAutoTrimDb != 0f) 32 * (v1.recipeParams["incomingBeatSec"] ?: 60 / inBpm) else 0.0
            fun source(start: Double?, end: Double?) = if (start != null && end != null) start..end else null
            LoopMix.Vc108Timing(v1.overlapDurationMs / 1000.0, move.outgoingRate, move.approachSeconds,
                maxOf(move.tempoGlide?.settleSeconds ?: 0.0, trimRunway),
                source(move.outgoingLoopStartSec, move.outgoingLoopEndSec),
                source(move.incomingLoopStartSec, move.incomingLoopEndSec),
                move.incomingLoopReleaseMixSec, move.incomingRate,
                landingTailEndSec = RecipeInterpreter.landingTailEndSec(v1),
                trackOutgoingBeats = move.beatMatched && !move.nativeDrop && move.bedCarry == null &&
                    (move.technique.signatureMove != DjTechnique.LOOP_ROLL_DROP_SLAM || v1.recipeParams["beatRollSafe"] == 0.0),
                trackIncomingBeats = move.beatMatched && !move.nativeDrop && move.incomingSourceNudgeMs == 0.0,
                incomingTempoSettleSeconds = move.tempoGlide?.settleSeconds ?: 0.0)
        }
        val rateMode = if (vc108Timing != null) StraightRateMode.RATE_ONE else StraightRatePolicy.rateMode(outA, inA,
            // The plan's own level: a Festival request that degraded to Club or Subtle was placed
            // under that level's tempo limits, and must be concretized under them too.
            DjLevel.entries.firstOrNull { it.name == v1.djLevel.name } ?: input.djLevel)
        // These straight candidates were selected as beat-matched blends, not
        // permission to silently degrade to unrelated native-rate playback.
        if (v1.recipeParams["clubEngine"] != 1.0 && v1.recipeId in setOf("S1", "S6", "C1", "C3", "C4", "F3", "F4", "F12") &&
            rateMode != StraightRateMode.BEAT_MATCH) return null
        val folded = alignTempoOctave(outBpm, inBpm)
        val fold = if (rateMode == StraightRateMode.BEAT_MATCH) inBpm / folded else 1.0
        val exitSec = (v1.frozenExitMs / 1000.0).coerceAtLeast(0.0)
        val entrySec = (v1.frozenEntryMs / 1000.0).coerceAtLeast(0.0)
        val outStruct = StructureView.best(input.outSongMap, outA)
        val inStruct = StructureView.best(input.inSongMap, inA)
        // The canonical planner recipe is authoritative. Do not silently replace a
        // newly-added recipe with an older shared-runtime alias (ADR 0011/R2).
        val recipeForStraight = requestedRecipe

        val bars = requestedBars
        if (bars !in 1..16 || v1.barDurationMs <= 0L ||
            (vc108Timing == null && v1.overlapDurationMs != bars * v1.barDurationMs)
        ) return null
        // PairPlanner freezes wall-clock bars at OUT tempo. Keep that master clock
        // throughout the overlap; beat-match IN to it, then the existing IN settle
        // knots return to rate one. A tempo ramp would change the frozen release.
        val clockBpm = v1.choreography?.tempoGlide?.overlapBpm ?: 240_000.0 / v1.barDurationMs
        val outBeatSec = 60.0 / clockBpm
        val availableOutTailSec = (outDur - (exitSec + v1.overlapDurationMs / 1000.0) - 0.5).coerceAtLeast(0.0)
        val echoTailSec = outEchoTailSeconds(v1, input, outBeatSec, availableOutTailSec, looping = false)
        val enter = if (bars >= 4) 1 else 0
        val exit = if (bars >= 2) 1 else 0
        val placed = LoopMix.Plan(
            out = LoopMix.Pick(exitSec, exitSec, 0, 60.0 / outBpm, clockBpm, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(entrySec, entrySec, 0, 60.0 / inBpm, inBpm, 0.0, LoopMix.Check.MASK),
            fold = fold,
            enterBars = enter,
            rampBars = bars - enter - exit,
            exitBars = exit,
            totalBars = bars,
            outLoops = false,
            inLoops = false,
            nativeIncoming = rateMode == StraightRateMode.RATE_ONE,
            targetBpmOverride = clockBpm,
            incomingHoldSec = v1.recipeParams["incomingHoldSec"] ?: 0.0,
            exitTailSeconds = echoTailSec,
            rung = v1.recipeName.ifBlank { "Straight" },
            alternativeKind = "v2-straight",
            vc108Timing = vc108Timing,
        )
        val req = runCatching {
            PlaybackGeometryQualification.decodeRequirements(placed, input.sampleRate, outA, inA, rateMode, input.djLevel)
        }.getOrNull() ?: return null
        val move = v1.choreography
        val release = v1.overlapDurationMs / 1000.0
        val handover = LoopMix.Clock(placed).elementAt
        val inRelease = move?.incomingLoopReleaseMixSec
        val inLoopEnd = move?.incomingLoopEndSec
        val physicalInEnd = if (inLoopEnd != null && inRelease != null) {
            inLoopEnd + (release - inRelease).coerceAtLeast(0.0) * move.incomingRate +
                (handover - release).coerceAtLeast(0.0) * maxOf(1.0, move.incomingRate) + .025
        } else entrySec + (release - placed.incomingHoldSec).coerceAtLeast(0.0) * (move?.incomingRate ?: 1.0) +
            (handover - release).coerceAtLeast(0.0) * maxOf(1.0, move?.incomingRate ?: 1.0) + .025
        val outRequired = move?.outgoingLoopEndSec?.plus(.008) ?: (exitSec + release)
        // req.inTo includes optional decode padding. Only physical playback,
        // the retained trim/tempo glide and the terminal fade must fit EOF.
        if (outRequired > outDur + 0.5 ||
            entrySec >= inDur || (if (vc108Timing != null) physicalInEnd else req.inTo) > inDur + 1.0 / input.sampleRate ||
            !matchesFrozenTiming(v1, placed, input, rateMode)
        ) return null
        val stamped = stamp(placed, outA, inA)
        if (!matchesFrozenSources(v1, stamped, input, rateMode)) return null
        val prep = PlaybackChoreoPreparation.Prep(
            plan = stamped,
            forced = null,
            forcedRecipe = recipeForStraight,
            caps = input.caps,
            level = input.djLevel,
            outStructure = outStruct,
            inStructure = inStruct,
            pairKey = "${input.outId}->${input.inId}",
            albumOrder = input.albumOrder,
            note = "core-planner:${v1.recipeId}:${rateMode.name.lowercase()}",
            sampleRate = input.sampleRate,
            straightRateMode = rateMode,
            excludedRecipes = input.excludedRecipes,
        )
        val span = LoopMix.Clock(stamped).releaseAt
        return ConcretePlan(
            plan = stamped,
            v2Prep = prep,
            entryCueSec = stamped.inn.loopStart,
            exitWindowSec = stamped.out.loopStart..(stamped.out.loopStart + span),
            pathHint = "v2-straight",
            straightRateMode = rateMode,
            fallbackReason = if (v1.isLastResort) "last-resort-musical-exit" else "",
            previewRecipe = recipeForStraight,
            transitionPlanV1 = freezeRuntimeRecipeParams(v1, stamped),
            frozenRecipe = RecipeRegistry.byId(v1.recipeId),
        )
    }

    private fun buildBridgeFromV1(
        v1: TransitionPlanV1,
        input: Input,
        outDur: Double,
        inDur: Double,
        overlapBars: Int,
        requestedRecipe: RecipeId?,
    ): ConcretePlan? {
        val outA = input.outAnalysis
        val inA = input.inAnalysis
        if (v1.barDurationMs <= 0L) return null
        val outBpm = outA.tailBeats?.bpm?.takeIf { it.isFinite() && it > 1.0 }
            ?: outA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: 120.0
        val inBpm = inA.headBeats?.bpm?.takeIf { it.isFinite() && it > 1.0 }
            ?: inA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: outBpm
        val exitSec = (v1.frozenExitMs / 1000.0).coerceAtLeast(0.0)
        val entrySec = (v1.frozenEntryMs / 1000.0).coerceAtLeast(0.0)
        val clockBpm = 240_000.0 / v1.barDurationMs
        val outBeatSec = 60.0 / clockBpm
        val bars = overlapBars
        if (bars !in 1..16) return null
        val enter = if (bars >= 4) 1 else 0
        val exit = if (bars >= 2) 1 else 0
        val availableOutTailSec = (outDur - (exitSec + v1.overlapDurationMs / 1000.0) - 0.5).coerceAtLeast(0.0)
        val echoTailSec = outEchoTailSeconds(v1, input, outBeatSec, availableOutTailSec, looping = false)
        val placed = LoopMix.Plan(
            out = LoopMix.Pick(exitSec, exitSec, 0, outBeatSec, clockBpm, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(entrySec, entrySec, 0, 60.0 / inBpm, inBpm, 0.0, LoopMix.Check.MASK),
            fold = inBpm / alignTempoOctave(outBpm, inBpm),
            enterBars = enter,
            rampBars = bars - enter - exit,
            exitBars = exit,
            totalBars = bars,
            outLoops = false,
            inLoops = false,
            nativeIncoming = false,
            targetBpmOverride = clockBpm,
            incomingHoldSec = v1.recipeParams["incomingHoldSec"] ?: 0.0,
            exitTailSeconds = echoTailSec,
            rung = v1.recipeName.ifBlank { "Bridge" },
            alternativeKind = "v2-bridge",
        )
        runCatching {
            PlaybackGeometryQualification.decodeRequirements(placed, input.sampleRate, outA, inA, straightRateMode = null, input.djLevel)
        }.getOrNull() ?: return null
        if (abs(LoopMix.Clock(placed).releaseAt - v1.overlapDurationMs / 1000.0) > 1e-6) return null
        val stamped = applyAdoptionAtOverride(stamp(placed, outA, inA), v1)
        if (!matchesFrozenSources(v1, stamped, input, rateMode = null)) return null
        val outStruct = StructureView.best(input.outSongMap, outA)
        val inStruct = StructureView.best(input.inSongMap, inA)
        // Direct Prep: never PlaybackChoreoPreparation.prepare (drop-retime shift).
        val prep = PlaybackChoreoPreparation.Prep(
            plan = stamped,
            forced = null,
            forcedRecipe = requestedRecipe,
            caps = input.caps,
            level = input.djLevel,
            outStructure = outStruct,
            inStructure = inStruct,
            pairKey = "${input.outId}->${input.inId}",
            albumOrder = input.albumOrder,
            note = "core-planner:${v1.recipeId}:bridge",
            sampleRate = input.sampleRate,
            straightRateMode = null,
            excludedRecipes = input.excludedRecipes,
        )
        val span = LoopMix.Clock(stamped).releaseAt
        return ConcretePlan(
            plan = stamped,
            v2Prep = prep,
            entryCueSec = stamped.inn.loopStart,
            exitWindowSec = stamped.out.loopStart..(stamped.out.loopStart + span),
            pathHint = "v2-bridge",
            straightRateMode = null,
            fallbackReason = if (v1.isLastResort) "last-resort-musical-exit" else "",
            previewRecipe = requestedRecipe,
            transitionPlanV1 = freezeRuntimeRecipeParams(v1, stamped),
            frozenRecipe = RecipeRegistry.byId(v1.recipeId),
        )
    }

    private fun buildLoopFromV1(
        v1: TransitionPlanV1,
        input: Input,
        outDur: Double,
        inDur: Double,
        overlapBars: Int,
        requestedRecipe: RecipeId?,
    ): ConcretePlan? {
        val outA = input.outAnalysis
        val inA = input.inAnalysis
        if (v1.barDurationMs <= 0L) return null
        val outBpm = outA.tailBeats?.bpm?.takeIf { it.isFinite() && it > 1.0 }
            ?: outA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: 120.0
        val inBpm = inA.headBeats?.bpm?.takeIf { it.isFinite() && it > 1.0 }
            ?: inA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: outBpm
        val exitSec = (v1.frozenExitMs / 1000.0).coerceAtLeast(0.0)
        val entrySec = (v1.frozenEntryMs / 1000.0).coerceAtLeast(0.0)
        val clockBpm = 240_000.0 / v1.barDurationMs
        val outBeatSec = 60.0 / clockBpm
        val barSec = 4.0 * outBeatSec
        val bars = overlapBars
        if (bars !in 1..16) return null
        // vc104: only clean 2- or 4-bar loops. A 1-bar loop is too short to read as a musical
        // hold and tends to flam the seam; the native renderer's 12 ms default seam
        // (loop_mix_renderer.cpp kLoopSeamSeconds, clamped [12,32] ms) provides the crossfade.
        val loopBars = listOf(4, 2).firstOrNull { it <= overlapBars && exitSec + it * barSec <= outDur + 0.05 } ?: return null
        val enter = if (bars >= 4) 1 else 0
        val exit = if (bars >= 2) 1 else 0
        val availableOutTailSec = (outDur - (exitSec + loopBars * barSec) - 0.5).coerceAtLeast(0.0)
        val echoTailSec = outEchoTailSeconds(v1, input, outBeatSec, availableOutTailSec, looping = true)
        val placed = LoopMix.Plan(
            out = LoopMix.Pick(exitSec, exitSec + loopBars * barSec, loopBars, outBeatSec, clockBpm, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(entrySec, entrySec, 0, 60.0 / inBpm, inBpm, 0.0, LoopMix.Check.MASK),
            fold = inBpm / alignTempoOctave(outBpm, inBpm),
            enterBars = enter,
            rampBars = bars - enter - exit,
            exitBars = exit,
            totalBars = bars,
            outLoops = true,
            inLoops = false,
            nativeIncoming = false,
            targetBpmOverride = clockBpm,
            incomingHoldSec = v1.recipeParams["incomingHoldSec"] ?: 0.0,
            exitTailSeconds = echoTailSec,
            rung = v1.recipeName.ifBlank { "Loop" },
            alternativeKind = "v2-loop",
        )
        runCatching {
            PlaybackGeometryQualification.decodeRequirements(placed, input.sampleRate, outA, inA, straightRateMode = null, input.djLevel)
        }.getOrNull() ?: return null
        if (abs(LoopMix.Clock(placed).releaseAt - v1.overlapDurationMs / 1000.0) > 1e-6) return null
        val stamped = applyAdoptionAtOverride(stamp(placed, outA, inA), v1)
        if (!matchesFrozenSources(v1, stamped, input, rateMode = null)) return null
        val outStruct = StructureView.best(input.outSongMap, outA)
        val inStruct = StructureView.best(input.inSongMap, inA)
        // Direct Prep: never PlaybackChoreoPreparation.prepare (drop-retime shift).
        val prep = PlaybackChoreoPreparation.Prep(
            plan = stamped,
            forced = null,
            forcedRecipe = requestedRecipe,
            caps = input.caps,
            level = input.djLevel,
            outStructure = outStruct,
            inStructure = inStruct,
            pairKey = "${input.outId}->${input.inId}",
            albumOrder = input.albumOrder,
            note = "core-planner:${v1.recipeId}:loop",
            sampleRate = input.sampleRate,
            straightRateMode = null,
            excludedRecipes = input.excludedRecipes,
        )
        val span = LoopMix.Clock(stamped).releaseAt
        return ConcretePlan(
            plan = stamped,
            v2Prep = prep,
            entryCueSec = stamped.inn.loopStart,
            exitWindowSec = stamped.out.loopStart..(stamped.out.loopStart + span),
            pathHint = "v2-loop",
            straightRateMode = null,
            fallbackReason = if (v1.isLastResort) "last-resort-musical-exit" else "",
            previewRecipe = requestedRecipe,
            transitionPlanV1 = freezeRuntimeRecipeParams(v1, stamped),
            frozenRecipe = RecipeRegistry.byId(v1.recipeId),
        )
    }

    /**
     * Grants post-release tail runway when the frozen recipe schedules an outgoing
     * ECHO/REVERB throw (so `compileFrozen` covers `sSec + 0.20` and echo tails ring
     * out audibly), bounded by available outgoing PCM runway.
     */
    private fun outEchoTailSeconds(
        v1: TransitionPlanV1,
        input: Input,
        outBeatSec: Double,
        availableOutTailSec: Double,
        looping: Boolean,
    ): Double {
        val recipe = RecipeRegistry.byId(v1.recipeId) ?: return 0.0
        val noStem = input.preferNoStemVariant || !input.stemsExpected || v1.requiredStems.isEmpty()
        val steps = if (noStem && recipe.noStemSteps.isNotEmpty()) recipe.noStemSteps else recipe.steps
        val hasOutTailFx = steps.any { step ->
            step is RecipeStepV2.ConfigureFx && step.deck == DeckTarget.OUT &&
                (step.fx == RecipeFxType.ECHO || step.fx == RecipeFxType.REVERB || step.fallbackFx == RecipeFxType.ECHO)
        }
        if (!hasOutTailFx) return 0.0
        val desired = minOf(2.0 * outBeatSec, 1.5).coerceAtLeast(0.25)
        return if (looping) {
            minOf(desired, availableOutTailSec.coerceAtLeast(0.25))
        } else {
            minOf(desired, availableOutTailSec)
        }
    }

    /** Same source-to-millisecond projection as ScriptExecutionGuard, including tracked knots. */
    fun matchesFrozenSources(
        v1: TransitionPlanV1, plan: LoopMix.Plan, input: Input, rateMode: StraightRateMode? = null,
    ): Boolean = runCatching {
        val clock = LoopMix.Clock(plan)
        val outStop = clock.releaseAt + 0.05 +
            (if (plan.echoTail) plan.out.beatSec * 8 else 0.0) + plan.exitTailSeconds
        val tailRate = if (clock.beats > 0) {
            (plan.out.beatSec / (clock.beatTimes[clock.beats] - clock.beatTimes[clock.beats - 1])
                .coerceAtLeast(1e-6)).coerceIn(0.85, 1.15)
        } else 1.0
        val knots = PlaybackDeckGeometry.buildDeckKnots(
            plan, clock, input.sampleRate, input.outAnalysis, input.inAnalysis,
            !plan.outLoops && outStop > clock.releaseAt + 1e-6, outStop, tailRate, rateMode, input.djLevel,
        )
        (knots.outPositionsSec.first() * 1000.0).roundToLong() == v1.frozenExitMs &&
            (knots.inPositionsSec.first() * 1000.0).roundToLong() == v1.frozenEntryMs
    }.getOrDefault(false)

    /** Validate before PlanFrozen: no shortened bars, shifted hold, or incompatible knot clock. */
    fun matchesFrozenTiming(
        v1: TransitionPlanV1, plan: LoopMix.Plan, input: Input, rateMode: StraightRateMode,
    ): Boolean = runCatching {
        val clock = LoopMix.Clock(plan)
        val release = v1.overlapDurationMs / 1000.0
        if (v1.barDurationMs <= 0L || v1.overlapDurationMs <= 0L ||
            abs(clock.releaseAt - release) > 1e-9 ||
            abs(clock.incomingHoldSec - (v1.recipeParams["incomingHoldSec"] ?: 0.0)) > 1e-9 ||
            !clock.incomingHoldSec.isFinite() || clock.incomingHoldSec !in 0.0..release
        ) return@runCatching false
        // Building the actual straight knots enforces the existing DJ-level rate
        // limits, including the post-overlap settle, before the plan is published.
        val knots = PlaybackDeckGeometry.buildDeckKnots(
            plan, clock, input.sampleRate, input.outAnalysis, input.inAnalysis,
            true, release + 0.05 + plan.exitTailSeconds, 1.0, rateMode, input.djLevel,
        )
        clock.beatTimes.all { it.isFinite() } &&
            abs(knots.inFrames.last() / input.sampleRate - clock.elementAt) <= 1e-9 &&
            matchesFrozenSources(v1, plan, input, rateMode)
    }.getOrDefault(false)

    /**
     * The frozen plan's `incomingHoldSec` is authoritative when it declares one. A non-straight
     * runtime candidate derives its own hold from the ramp
     * ([com.music.bitchord.playback.smart.TransitionMoves]); writing that value over a declared
     * frozen hold would silently rewrite the frozen clock after freezing. So:
     *  - declared hold valid and equal to the candidate's -> carry it unchanged;
     *  - declared hold valid but different -> carry the declared one (never the runtime value);
     *  - declared hold invalid (non-finite / negative / beyond release) -> refuse.
     * When the plan declares no hold (the ordinary case: `PairPlanner` freezes none), the
     * candidate's own geometry hold stands and is declared explicitly by
     * [freezeRuntimeRecipeParams], which is what `ScriptExecutionGuard`'s
     * `frozen_initial_hold_mismatch` check requires.
     */
    private fun carryFrozenHold(
        v1: TransitionPlanV1,
        plan: LoopMix.Plan,
        compiledHold: Double? = null,
    ): LoopMix.Plan? {
        val declared = v1.recipeParams["incomingHoldSec"] ?: return plan
        val release = v1.overlapDurationMs / 1000.0
        if (!declared.isFinite() || declared < 0.0 || declared > release) return null
        // A compiled phrase script bakes its ramp hold into the sheet, and
        // PlaybackChoreoPreparation re-reads script.incomingHoldSec over the plan's value.
        // Re-stamping the plan alone therefore cannot change what executes: a declared frozen
        // hold that disagrees with the compiled one is a real conflict, so refuse rather than
        // let the compiler's value silently replace the frozen one.
        if (compiledHold != null && compiledHold != declared) return null
        return if (plan.incomingHoldSec == declared) plan else plan.copy(incomingHoldSec = declared)
    }

    private fun holdRefusal(v1: TransitionPlanV1, frozenRecipe: RecipeV2?): ConcretePlan = ConcretePlan(
        plan = null,
        transitionPlanV1 = v1,
        frozenRecipe = frozenRecipe,
        fallbackReason = "canonical_frozen_hold_invalid:${v1.recipeId}",
        refusalReason = RefusalReason.HANDOFF_HOLD_MISMATCH,
    )

    fun stamp(plan: LoopMix.Plan, out: TrackAnalysis, inn: TrackAnalysis): LoopMix.Plan {
        val steps = regionalCamelotSteps(out, inn)
        val left = camelotCode(exitKeyForMix(out))
        val right = camelotCode(entryKeyForMix(inn))
        val keys = if (left != null && right != null) "$left→$right" else plan.keys
        val outConf = exitKeyConfidence(out)
        val inConf = entryKeyConfidence(inn)
        val keyClash = steps != null && steps > 2 && outConf >= 0.5 && inConf >= 0.5
        val clash = plan.clash || (plan.rung != "Echo" && keyClash)
        val carve = plan.carve || (plan.rung == "Beat blend" && keyClash)
        return plan.copy(clash = clash, carve = carve, keys = keys)
    }

    fun freezeRuntimeRecipeParams(v1: TransitionPlanV1, plan: LoopMix.Plan): TransitionPlanV1 =
        v1.copy(recipeParams = v1.recipeParams + ("incomingHoldSec" to plan.incomingHoldSec))
}
