package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.LyricSpanMs
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.onTrueGrid
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.defaultEnergyFor
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.LyricCue
import com.music.bitchord.playback.smart.PhraseMaps
import com.music.bitchord.playback.smart.PhraseScript
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.ChoreoScript
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.RecipeId
import kotlin.math.roundToLong

/** Frozen planning inputs supplied to [TransitionPlanSelector] for a `(outTrack, inTrack)` pair. */
data class PlanInput(
    val outTrack: PrepTrack,
    val inTrack: PrepTrack,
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
    val fallbackSeconds: Double = 8.0,
    val lyricsOut: List<LyricCue> = emptyList(),
    val lyricsIn: List<LyricCue> = emptyList(),
    val caps: Int = 0,
    val recentRecipeIds: List<String> = emptyList(),
    val transitionsSinceLastAbrupt: Int = 999,
    val minExitMs: Long? = null,
    val preferNoStemVariant: Boolean = false,
    val tasteWeights: Map<String, Double> = emptyMap(),
    val tasteShape: List<Double>? = null,
    val machineGeneration: Long = 0L,
    val outDecodeRangeMs: TimeRangeMs? = null,
    val inDecodeRangeMs: TimeRangeMs? = null,
    val excludedRecipeIds: Set<String> = emptySet(),
    val excludedPlanIds: Set<String> = emptySet(),
    /** A stem replacement must try only ranked upgrades here; the caller owns its anchored floor. */
    val rankOnly: Boolean = false,
    val exactStemInputs: ((SelectedPlan) -> Boolean)? = null,
    /** Up to three tracks after this pair, for the set-arc look-ahead. */
    val upcomingTracks: List<com.music.bitchord.djmix.core.planner.UpcomingTrackSummary> = emptyList(),
    val mixEnergy: Int = defaultEnergyFor(toCoreDjLevel(djLevel)),
    val floorFrom: TransitionPlanV1? = null,
    /** Per-candidate "its stems are in hand" check; absent, the planner takes stems on faith. */
    val stemReadiness: com.music.bitchord.djmix.core.planner.StemReadiness? = null,
    /** Terminal handoff state from the immediately preceding transition, when outTrack was its incoming deck. */
    val previousHandoff: com.music.bitchord.djmix.core.contracts.TerminalHandoffState? = null,
    /** Negative-only metadata filter; a hit still needs exact PCM/window validation. */
    val mayHaveStemInputs: ((TransitionPlanV1) -> Boolean)? = null,
    /** Speculative next-pair selection for lookahead stems: read-only, tagged in telemetry. */
    val lookahead: Boolean = false,
)

/** Selected transition geometry, concrete `LoopMix.Plan`, and frozen V1 contract for [PairPreparer]. */
data class SelectedPlan(
    val plan: LoopMix.Plan?,
    val phraseScript: PhraseScript? = null,
    val v2Prep: ChoreoSessionGlue.Prep? = null,
    val exitWindowSec: ClosedFloatingPointRange<Double>? = null,
    val entryCueSec: Double? = null,
    val pathHint: String = "v2-native",
    val fallbackReason: String = "",
    val straightRateMode: StraightRateMode? = null,
    val previewScript: ChoreoScript? = null,
    val transitionPlanV1: TransitionPlanV1? = null,
    /** Exact registry value selected by [transitionPlanV1]; never a legacy recipe alias. */
    val frozenRecipe: RecipeV2? = null,
    val refusalReason: RefusalReason? = null,
    /** Exact projected inputs passed to PairPlanner; absent for paths that did not use it. */
    val plannerOutAnalysis: TrackAnalysisV3? = null,
    val plannerInAnalysis: TrackAnalysisV3? = null,
)

/** One line of what the ranker saw, for telemetry; the full parts travel in the plan itself. */
internal fun com.music.bitchord.djmix.core.contracts.CandidateEvidence.compact(): String {
    fun one(c: com.music.bitchord.djmix.core.contracts.CandidateScoreSummary) =
        "${c.technique.ifBlank { c.recipeId }}:${"%.3f".format(java.util.Locale.ROOT, c.score)}" +
            "@${c.exitMs}/${c.entryMs}/${c.overlapMs}" + "[tasteReason=${c.personalization.reason}]" +
            (if (c.needsStems) "[stems=${c.stemsReady}]" else "") +
            c.parts.toSortedMap().entries.joinToString(",", "{", "}") { (name, value) ->
                "$name=${"%.4f".format(java.util.Locale.ROOT, value)}"
            }
    return "readiness=$stemReadiness assumed=${assumed.joinToString(";", transform = ::one)} " +
        "executable=${executable.joinToString(";", transform = ::one)} bestStemless=${bestStemless?.let(::one)}"
}

/** Strategy interface that selects and freezes a transition plan from [PlanInput]. */
fun interface TransitionPlanSelector {
    fun select(input: PlanInput): SelectedPlan?
}

/**
 * Sole transition planner: consults `:djmix-core` [PairPlanner] first for `{exit window, entry cue,
 * geometry, recipe, requiredStems}`, then constructs the concrete `LoopMix.Plan` and
 * [ChoreoSessionGlue.Prep] aligned strictly to that frozen decision.
 */
class DefaultTransitionPlanSelector(
    private val flagsProvider: () -> com.music.bitchord.playback.djmix.diagnostics.FlagsSnapshot = { DjmixServices.processFlagsSnapshot() },
    private val straightFallback: (PlanInput) -> SelectedPlan? = { StraightMixGeometry.select(it, it.caps) },
) : TransitionPlanSelector {
    private fun floorRequest(request: PlannerRequest): PlannerRequest {
        val flags = flagsProvider().detached()
        val disabled = com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog.entries
            .filterNot { flags.isRecipeAllowed(it.id) }.map { it.id }
        return request.copy(excludedRecipeIds = request.excludedRecipeIds + disabled, tasteShape = null)
    }

    override fun select(input: PlanInput): SelectedPlan? {
        val outA = input.outAnalysis
        val inA = input.inAnalysis
        val classic = StraightMixGeometry.classicPlan(input)
        if (StraightMixGeometry.policyExcluded(classic, input.albumOrder)) {
            return SelectedPlan(
                plan = null,
                fallbackReason = if (input.albumOrder) "album-order-excluded" else classic.reason,
                refusalReason = if (input.albumOrder) RefusalReason.ALBUM_ORDER_EXCLUDED else null,
            )
        }
        val outDur = input.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: outA.duration
        val inDur = input.inTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: inA.duration
        val excludedRecipeIds = input.excludedRecipeIds + input.excludedRecipes.map { it.code }
        if (input.preferStraight && (!outA.isUsable || !inA.isUsable)) {
            val fallback = straightFallback(input) ?: return null
            val recipeId = fallback.transitionPlanV1?.recipeId ?: fallback.previewScript?.recipeId
            if (recipeId != null && recipeId in excludedRecipeIds) return SelectedPlan(
                plan = null, fallbackReason = "straight_recipe_excluded:$recipeId",
                refusalReason = RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
            )
            return fallback
        }

        val devOverrides = DevOverrides.snapshot()
        val heardOut = toV3ForPlanner(input.outTrack.id, outA, PhraseMaps.get(input.outTrack.id), input.outSongMap, outDur,
            keepFrames = devOverrides.trueMoments)
        val heardIn = toV3ForPlanner(input.inTrack.id, inA, PhraseMaps.get(input.inTrack.id), input.inSongMap, inDur,
            keepFrames = devOverrides.trueMoments)
        val positionMs = (input.positionSec * 1000.0).roundToLong().coerceAtLeast(0L)
        val effectiveMixEnergy = devOverrides.forceMixEnergy ?: input.mixEnergy
        val effectiveStemsExpected = devOverrides.stemsEnabledOverride ?: input.stemsExpected
        val plannerReq = PlannerRequest(
            generation = input.machineGeneration.coerceAtLeast(0L),
            outTrack = heardOut,
            inTrack = heardIn,
            outTitle = input.outTrack.title,
            inTitle = input.inTrack.title,
            djLevel = toCoreDjLevel(input.djLevel),
            mixEnergy = effectiveMixEnergy,
            positionMs = positionMs,
            minExitMs = input.minExitMs,
            recentRecipeIds = input.recentRecipeIds,
            transitionsSinceLastAbrupt = input.transitionsSinceLastAbrupt,
            excludedRecipeIds = excludedRecipeIds,
            excludedPlanIds = input.excludedPlanIds,
            preferNoStemVariant = input.preferNoStemVariant || !effectiveStemsExpected,
            stemsExpected = effectiveStemsExpected,
            tasteWeights = input.tasteWeights,
            tasteShape = input.tasteShape,
            outDecodeRangeMs = input.outDecodeRangeMs,
            inDecodeRangeMs = input.inDecodeRangeMs,
            lyricsOut = input.lyricsOut.toCoreLyricSpans(),
            lyricsIn = input.lyricsIn.toCoreLyricSpans(),
            upcomingTracks = input.upcomingTracks,
            stemReadiness = input.exactStemInputs?.let { exact ->
                com.music.bitchord.djmix.core.planner.StemReadiness { candidate ->
                    input.mayHaveStemInputs?.invoke(candidate) != false &&
                        buildConcreteFromPlanV1(candidate, input, outDur, inDur, preview = false)?.let(exact) == true
                }
            } ?: input.stemReadiness,
            previousHandoff = input.previousHandoff,
            trueMoments = devOverrides.trueMoments,
        ).onTrueGrid()
        val outV3 = plannerReq.outTrack
        val inV3 = plannerReq.inTrack

        input.floorFrom?.let { anchor ->
            return when (val floor = PairPlanner.planFloor(floorRequest(plannerReq), anchor)) {
                is MixOutcome.Ok -> buildConcreteFromPlanV1(floor.value, input, outDur, inDur)?.copy(
                    plannerOutAnalysis = outV3, plannerInAnalysis = inV3,
                    pathHint = "floor-native", fallbackReason = "floor_after:${anchor.recipeId}",
                )
                is MixOutcome.Refused -> SelectedPlan(null, fallbackReason = floor.detail, refusalReason = floor.reason)
                is MixOutcome.Failed -> SelectedPlan(null, fallbackReason = floor.message, refusalReason = RefusalReason.RENDERER_UNAVAILABLE)
            }
        }

        var excluded = excludedRecipeIds
        var lastRefusal: SelectedPlan? = null
        repeat(3) { attempt ->
            val req = plannerReq.copy(excludedRecipeIds = excluded)
            val (portfolio, traceDetail) = PairPlanner.planPortfolioWithTrace(req, maxCandidates = 3)
            if (attempt == 0) {
                runCatching {
                    val top = portfolio.candidates.joinToString("; ") { c ->
                        "${c.recipeId}:${c.choreography?.technique?.name ?: "none"}@${c.frozenExitMs}->${c.frozenEntryMs}/${c.overlapDurationMs}ms"
                    }
                    AutomixTelemetry.event("mix.plan.trace", mapOf(
                        "lookahead" to input.lookahead,
                        "generation" to req.generation,
                        "outId" to outV3.trackId,
                        "inId" to inV3.trackId,
                        "djLevel" to req.djLevel.name,
                        "mixEnergy" to req.mixEnergy,
                        "outLevel" to outV3.analysisLevel.name,
                        "inLevel" to inV3.analysisLevel.name,
                        "outGridConf" to outV3.gridConfidence,
                        "inGridConf" to inV3.gridConfidence,
                        "outBpm" to outV3.bpm,
                        "inBpm" to inV3.bpm,
                        "outBeats" to outV3.beatsMs.size,
                        "inBeats" to inV3.beatsMs.size,
                        "outSections" to outV3.structure.sections.size,
                        "inSections" to inV3.structure.sections.size,
                        "stemsExpected" to req.stemsExpected,
                        "preferNoStemVariant" to req.preferNoStemVariant,
                        "recentRecipes" to req.recentRecipeIds.joinToString(","),
                        "excludedRecipes" to req.excludedRecipeIds.joinToString(","),
                        "tasteWeights" to req.tasteWeights.entries.joinToString(",") { "${it.key}=${"%.3f".format(java.util.Locale.ROOT, it.value)}" },
                        "candidates" to top,
                        "evidence" to portfolio.winner?.candidateEvidence?.compact(),
                        "trace" to traceDetail,
                        "refusal" to (portfolio.refusalDetail ?: ""),
                    ))
                }
            }
            var outcome: MixOutcome<TransitionPlanV1> = portfolio.winner?.let { MixOutcome.Ok(it) } ?: MixOutcome.Refused(
                portfolio.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                portfolio.refusalDetail ?: "No verified choreography",
            )
            if (!input.rankOnly && outcome is MixOutcome.Refused && outcome.reason !in setOf(RefusalReason.WAITING_ON_ANALYSIS, RefusalReason.TRACK_TOO_SHORT, RefusalReason.ALBUM_ORDER_EXCLUDED, RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT)) {
                val lastResort = PairPlanner.planLastResortMusicalExit(floorRequest(req))
                if (lastResort is MixOutcome.Ok) {
                    outcome = lastResort
                }
            }
            if (outcome !is MixOutcome.Ok) {
                val refused = outcome as? MixOutcome.Refused
                return SelectedPlan(
                    plan = null,
                    fallbackReason = refused?.detail ?: "no-v2-plan",
                    refusalReason = refused?.reason ?: RefusalReason.NO_ELIGIBLE_BOUNDARY,
                )
            }

            // Also enforce exclusions on the last-resort result: it must not revive
            // a recipe excluded by the current remix request or an earlier attempt.
            if (input.rankOnly && (outcome.value.isFloor || outcome.value.isLastResort)) return null
            val recipeId = outcome.value.recipeId
            if (recipeId in req.excludedRecipeIds) return SelectedPlan(
                plan = null, fallbackReason = "canonical_recipe_excluded:$recipeId",
                refusalReason = RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
            )

            val concrete = buildConcreteFromPlanV1(outcome.value, input, outDur, inDur)?.copy(
                plannerOutAnalysis = outV3,
                plannerInAnalysis = inV3,
            )
            if (concrete?.plan != null) return concrete
            if (outcome.value.isFloor) return concrete
            if (input.rankOnly) {
                lastRefusal = concrete
                excluded += recipeId
                return@repeat
            }
            // A failed concretization must not reroll the same creative geometry.
            val floor = PairPlanner.planFloor(floorRequest(req), outcome.value)
            if (floor is MixOutcome.Ok) {
                val preparedFloor = buildConcreteFromPlanV1(floor.value, input, outDur, inDur)
                if (preparedFloor?.plan != null) return preparedFloor.copy(
                    plannerOutAnalysis = outV3, plannerInAnalysis = inV3,
                    pathHint = "floor-native", fallbackReason = "floor_after:${recipeId}",
                )
            }
            lastRefusal = concrete
            excluded = excluded + recipeId
        }
        return lastRefusal
    }

    internal fun buildConcreteFromPlanV1(
        v1: TransitionPlanV1,
        input: PlanInput,
        outDur: Double,
        inDur: Double,
        preview: Boolean = true,
    ): SelectedPlan? {
        val concrete = PlaybackPlanConcretizer.buildConcreteFromPlanV1(
            v1, input.toPlaybackInput(), outDur, inDur,
            configuration = ChoreoSessionGlue.preparationConfiguration(),
            history = ChoreoSessionGlue.preparationHistory("${input.outTrack.id}->${input.inTrack.id}"),
            onPreparationFailure = ChoreoSessionGlue::recordPreparationFailure,
        ) ?: return null
        val prep = concrete.v2Prep?.let(ChoreoSessionGlue::fromSharedPreparation)
        val plan = concrete.plan
        val previewScript = concrete.previewRecipe?.takeIf { preview }?.let { legacyRecipe ->
            if (prep == null || plan == null) null else ChoreoSessionGlue.withoutStems(
                prep, plan, LoopMix.Clock(plan), input.sampleRate, input.outAnalysis, input.inAnalysis,
                input.sungOut, input.sungIn, legacyRecipe, requirePlannedRecipe = true,
            )
        }
        return SelectedPlan(
            plan = plan, phraseScript = concrete.phraseScript, v2Prep = prep,
            exitWindowSec = concrete.exitWindowSec, entryCueSec = concrete.entryCueSec,
            pathHint = concrete.pathHint, fallbackReason = concrete.fallbackReason,
            straightRateMode = concrete.straightRateMode, previewScript = previewScript,
            transitionPlanV1 = concrete.transitionPlanV1, frozenRecipe = concrete.frozenRecipe,
            refusalReason = concrete.refusalReason,
        )
    }

    /** Same source-to-millisecond projection as ScriptExecutionGuard, including tracked knots. */
    internal fun matchesFrozenSources(
        v1: TransitionPlanV1, plan: LoopMix.Plan, input: PlanInput, rateMode: StraightRateMode? = null,
    ): Boolean = PlaybackPlanConcretizer.matchesFrozenSources(v1, plan, input.toPlaybackInput(), rateMode)

    /** Validate before PlanFrozen: no shortened bars, shifted hold, or incompatible knot clock. */
    internal fun matchesFrozenTiming(
        v1: TransitionPlanV1, plan: LoopMix.Plan, input: PlanInput, rateMode: StraightRateMode,
    ): Boolean = PlaybackPlanConcretizer.matchesFrozenTiming(v1, plan, input.toPlaybackInput(), rateMode)

    private fun PlanInput.toPlaybackInput(): PlaybackPlanConcretizer.Input = PlaybackPlanConcretizer.Input(
        outId = outTrack.id, inId = inTrack.id, outAnalysis = outAnalysis, inAnalysis = inAnalysis,
        outSongMap = outSongMap, inSongMap = inSongMap, sungOut = sungOut, sungIn = sungIn,
        djLevel = djLevel, mixEnergy = mixEnergy, sampleRate = sampleRate, positionSec = positionSec,
        albumOrder = albumOrder, stemsExpected = stemsExpected, preferStraight = preferStraight,
        excludedRecipes = excludedRecipes, caps = caps, preferNoStemVariant = preferNoStemVariant,
    )
}

/**
 * vc110 native session admission — the single rule that decides whether a probed
 * native plan may be promoted.
 *
 * Missing evidence (`unavailableEvidence`) and a failed advisory gate are musical
 * ranking inputs, never vetoes: a real song whose kick lock the probe could not
 * measure is still a song we can mix. Only a measurement that proves the output is
 * unsafe, or a genuine audio-engine failure, keeps a session out:
 *
 *  - non-finite PCM (`NaN`/`Inf`) in the rendered probe,
 *  - hard peak clipping above `-0.95 dBTP`,
 *  - no native measurement at all (the renderer never produced a probe).
 *
 * Loudness holes/jumps are repaired by the one calibration pass
 * ([com.music.bitchord.djmix.core.planner.AcousticMixVerifier.verifyWithRepair]):
 * p90 deck auto-trim, gentle `ENERGY_GAIN`, `-1.0 dBTP` rack ceiling.
 */
internal object NativeSessionAdmission {
    fun safetyDefects(report: AcousticVerificationReport?): Set<AcousticHardDefect> =
        NativeSessionAdmissionDecision.safetyDefects(report)

    /** Null when [report] may ship; otherwise the exact refusal reason. */
    fun refusal(report: AcousticVerificationReport?): String? =
        when (val decision = NativeSessionAdmissionDecision.of(report)) {
            NativeSessionAdmissionDecision.Admitted -> null
            NativeSessionAdmissionDecision.NonFinitePcm -> "native_pcm_non_finite"
            is NativeSessionAdmissionDecision.PeakClipping ->
                "native_peak_clipping:${decision.truePeakDbtp?.let { "%.2f".format(java.util.Locale.ROOT, it) }}"
        }

    fun shipSafe(report: AcousticVerificationReport?): Boolean = refusal(report) == null
}

/** Maps runtime [DjLevel] to `:djmix-core` [CoreDjLevel]. */
internal fun toCoreDjLevel(level: DjLevel): CoreDjLevel = when (level) {
    DjLevel.SUBTLE -> CoreDjLevel.SUBTLE
    DjLevel.CLUB -> CoreDjLevel.CLUB
    DjLevel.FESTIVAL -> CoreDjLevel.FESTIVAL
}

/** Classifies [TrackAnalysis] completeness into `:djmix-core` [AnalysisLevel]. */
internal fun analysisLevelOf(analysis: TrackAnalysis): AnalysisLevel = when {
    !analysis.isUsable -> AnalysisLevel.NONE
    analysis.isComplete -> AnalysisLevel.FULL
    else -> AnalysisLevel.HEAD_TAIL
}

/** Converts app [TrackAnalysis] + maps to [TrackAnalysisV3] with synthesized beat fallback when needed. */
internal fun toV3ForPlanner(
    trackId: String,
    analysis: TrackAnalysis,
    phraseMap: SongMap?,
    songMap: SongMap?,
    fallbackDurationSec: Double,
    keepFrames: Boolean = false,
): TrackAnalysisV3 {
    val durSec = fallbackDurationSec.takeIf { it.isFinite() && it > 1.0 } ?: analysis.duration
    val normalizedAnalysis = if (durSec > 1.0 && durSec != analysis.duration) {
        analysis.copy(duration = durSec)
    } else analysis
    val v3 = TrackAnalysisV3Mapper.toV3(
        trackId = trackId,
        contentHash = "",
        // The planner reads stored craft features, never the band frames: drop them so a
        // restored analysis carrying frames does not pay a base64 re-encode here.
        analysis = if (keepFrames) normalizedAnalysis else normalizedAnalysis.copy(craftBandFrames = null),
        phraseMap = phraseMap,
        songMap = songMap,
        modelVersions = emptyMap(),
    ).snapshotForPlanner()
    if (normalizedAnalysis.isUsable && v3.beatsMs.isEmpty() && v3.bpm > 1.0 && v3.durationMs > 0L) {
        val beatMs = (60_000.0 / v3.bpm).roundToLong().coerceAtLeast(250L)
        val firstMs = (normalizedAnalysis.firstBeat.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
            .let { (it * 1000.0).roundToLong().coerceIn(0L, v3.durationMs) }
        val beats = ArrayList<Long>()
        var t = firstMs
        while (t <= v3.durationMs && beats.size < 2048) {
            beats += t
            t += beatMs
        }
        return v3.copy(
            analysisLevel = if (v3.analysisLevel == AnalysisLevel.NONE) AnalysisLevel.HEAD_TAIL else v3.analysisLevel,
            beatsMs = beats.toList(),
            // A BPM-derived clock is usable for conservative preparation, but it is
            // not measured bar phase or high-confidence beat evidence.
            gridConfidence = minOf(v3.gridConfidence, 0.3f),
        )
    }
    return v3
}

/** Detach every V3 collection before planning so later analysis/map mutation cannot relabel a plan. */
private fun TrackAnalysisV3.snapshotForPlanner(): TrackAnalysisV3 = copy(
    beatsMs = beatsMs.toList(),
    downbeatsMs = downbeatsMs.toList(),
    shortTermLufsCurve = shortTermLufsCurve.toList(),
    energyCurve = energyCurve.toList(),
    vocalPresence50fps = vocalPresence50fps.toList(),
    vocalCoverageMs = vocalCoverageMs.toList(),
    modelVersions = modelVersions.toMap(),
    structure = structure.copy(
        sections = structure.sections.toList(),
        phrases = structure.phrases.toList(),
        builds = structure.builds.toList(),
        drops = structure.drops.toList(),
        breakdowns = structure.breakdowns.toList(),
        chorusFamilies = structure.chorusFamilies.map { it.copy(occurrenceStartMs = it.occurrenceStartMs.toList()) },
        barChroma12 = structure.barChroma12.map { it.toList() },
        stemBarChroma = structure.stemBarChroma.map {
            it.copy(vocal = it.vocal.toList(), bass = it.bass.toList(), other = it.other.toList())
        },
    ),
)

internal fun List<LyricCue>.toCoreLyricSpans(): List<LyricSpanMs> =
    filter { it.startSec.isFinite() && it.endSec.isFinite() && it.startSec >= 0.0 && it.endSec >= it.startSec }
        .map { cue ->
            val start = (cue.startSec * 1000.0).roundToLong().coerceAtLeast(0L)
            val end = (cue.endSec * 1000.0).roundToLong().coerceAtLeast(start)
            LyricSpanMs(startMs = start, endMs = end)
        }
