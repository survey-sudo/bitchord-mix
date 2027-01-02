package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.SharedTempoGlide
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.InstrumentalBedCarry
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.MIX_MAX_ENTRY_SKIP_SECONDS
import com.music.bitchord.djmix.core.contracts.MIX_MAX_STRETCH
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.planner.maestro.SessionPacer
import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import com.music.bitchord.djmix.core.planner.maestro.isVocalStemMove
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import com.music.bitchord.djmix.core.recipes.MuffleWindow
import com.music.bitchord.djmix.core.recipes.VocalTakeoff
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToLong

internal object ClubEnginePlanner {
    const val NORMAL_PLACEMENTS_PER_MODE = 12
    private const val SECTION_ATTEMPTS = 4
    const val COMPACT_PLACEMENTS_PER_MODE = 6
    /** Bars of muffled B before A's hook loop starts repeating (both decks advance naturally). */
    private const val HOOK_PREROLL_BARS = 4
    /**
     * Craft 7 separated-drum lead on key clashes. Off: on three real pairs the stem never beat the
     * dry band masks by the required 10 dB, and the gain-matched check failed too. The interpreter
     * keeps its drum-lead support. Turn on only after a real render passes acceptance.
     */
    const val KEY_CLASH_DRUM_LEAD_ENABLED = false
    const val MAX_TECHNIQUES = 20
    const val MAX_EVALUATED_PLACEMENTS = 720
    private const val MOMENT_PLACEMENTS_PER_MOVE = 90
    /** They choose their own landing (a verified drop in both songs) or are searched on section interiors. */
    private val MOMENT_EXCLUDED = setOf(DjTechnique.DOUBLE_DROP, DjTechnique.CLEAN_PHRASE_HANDOVER)
    private const val RADIO_EDIT_DURATION_MS = 195_000L
    private const val MIN_BLEND_GRID_CONFIDENCE = .45f
    private const val LONG_SWEEP_ANCHORS = 4
    private const val SOFT_SWEEP_MS = 4_500.0
    private const val MARRIED_MIN_GRID_CONFIDENCE = .55f
    private const val MARRIED_MAX_JITTER_MS = 20.0
    private const val MARRIED_ANCHORS = 4
    private const val MARRIED_PLANS = 6
    private const val MAX_OPENING_CUE_SKIP_MS = 32_000L
    private const val NATURAL_FADE_MIN_DROP_DB = 6.0
    private const val NATURAL_FADE_FALL_STEP_DB = 0.25
    private const val NATURAL_FADE_MIN_TAIL_MS = 2_000L
    private const val NATURAL_FADE_MAX_OVERLAP_MS = 16_000L
    private const val NATURAL_FADE_SHORT_TAIL_MS = 5_000L
    private const val NATURAL_FADE_AUDIBLE_LUFS = -60.0
    /** A fast short-tail fade must be a real fall: a 3 s chord decay (about 7 dB) is not. */
    private const val NATURAL_FADE_SHORT_MIN_DROP_DB = 10.0
    private const val NATURAL_FADE_LONG_MIN_DROP_DB = 12.0
    private const val NATURAL_FADE_MAX_CLOSING_LUFS = -24.0
    private const val NATURAL_FADE_MIN_SLOPE_DB = 0.30
    private const val NATURAL_FADE_MIN_LINEARITY = 0.85
    private const val NATURAL_FADE_SHORT_MIN_CLOSING_DROP_DB = 12.0
    /** The decoder keeps this much PCM back from the safe end (see [PlacementContext.outEnd]). */
    private const val NATURAL_BASS_EARLIEST_MS = 1_500L
    private const val NATURAL_BASS_LATEST_BEFORE_END_MS = 2_500L
    private const val NATURAL_FADE_PCM_RESERVE_MS = 550L
    /** Longest gridless equal-power fallback crossfade: four nominal 2 s bars. */
    private const val GRIDLESS_CROSSFADE_MAX_MS = 8_000L
    /** [TrackAnalysisV3.shortTermLufsCurve] entry i is the 3 s window centred at 1.5 s + i s. */
    private const val LUFS_WINDOW_CENTRE_MS = 1_500L

    internal class SearchStats {
        var evaluatedPlacements: Int = 0
            private set

        internal fun evaluated() {
            evaluatedPlacements++
        }
    }

    private class SearchBudget(
        private val stats: SearchStats?,
        private val maxEvaluations: Int = MAX_EVALUATED_PLACEMENTS,
    ) {
        var used: Int = 0
            private set

        fun remaining(): Int = (maxEvaluations - used).coerceAtLeast(0)

        fun tryAcquire(): Boolean {
            if (used >= maxEvaluations) return false
            used++
            stats?.evaluated()
            return true
        }
    }

    private val arrivalMoves = setOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP)
    private val glideMoves = listOf(DjTechnique.PHRASE_BLEND, DjTechnique.VELVET_BLEND, DjTechnique.LR4_BASS_SWAP,
        DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.HOOK_INTERPOLATION_TEASE, DjTechnique.ACAPELLA_RIDE,
        DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
    private val wideGlideClockMoves = setOf(DjTechnique.PHRASE_BLEND, DjTechnique.VELVET_BLEND,
        DjTechnique.LR4_BASS_SWAP, DjTechnique.BASS_TRADE)
    private val loopExtendableMoves = setOf(DjTechnique.PHRASE_BLEND, DjTechnique.VELVET_BLEND,
        DjTechnique.LR4_BASS_SWAP, DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.HOOK_INTERPOLATION_TEASE,
        DjTechnique.MUFFLE_FILTER_OPEN)

    private class PlacementContext(request: PlannerRequest, val fading: Long?) {
        val out = request.outTrack.withExternalLyrics(request.lyricsOut)
        val incoming = request.inTrack.withExternalLyrics(request.lyricsIn)
        val outBar = TrackSignalOps.barDurationMs(out)
        val incomingBar = TrackSignalOps.barDurationMs(incoming)
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE,
            request.outSteadyMs?.endMs?.takeIf { it < out.beatsMs.last() } ?: Long.MAX_VALUE) - 550
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE,
            request.inSteadyMs?.endMs?.takeIf { it < incoming.beatsMs.last() } ?: Long.MAX_VALUE) - 550
        val marks = loopDownbeats(out)
        val outPhraseMarks = phraseMarks(out, marks, outBar)
        val incomingMarks = loopDownbeats(incoming)
        val inPhraseMarks = phraseMarks(incoming, incomingMarks, incomingBar)
        val outgoingArrivals = TrackSignalOps.musicalArrivals(out)
        val outgoingBuildEnds = TrackSignalOps.effectiveBuilds(out).map { it.endMs }
        val incomingArrivals = TrackSignalOps.musicalArrivals(incoming)
        val openingFloor = maxOf(incoming.silentIntroEndMs, request.inDecodeRangeMs?.startMs ?: 0,
            request.inSteadyMs?.startMs?.takeIf { it > incoming.beatsMs.first() } ?: 0)
        val baseInFloor = maxOf(openingFloor, incoming.recommendedCueInMs)
        val longAmbientIntroEnd = verifiedLongAmbientIntroEnd(incoming, openingFloor, incomingBar, inEnd)
        val longIntroCueCeiling = longAmbientIntroEnd?.plus(incomingBar) ?: 0L
        val openingWindowMs = maxOf(MAX_OPENING_CUE_SKIP_MS, 16 * incomingBar).coerceAtMost(36_000L)
        val entryCueCeiling = maxOf(baseInFloor, minOf(inEnd,
            maxOf(baseInFloor + incomingBar, openingFloor + openingWindowMs,
                longIntroCueCeiling)))
        val headBuildupStart = TrackSignalOps.headBuildup(incoming)?.startMs
        val introStart = TrackSignalOps.firstIntroDownbeatMs(incoming)
        val grooveBudget = (entryCueCeiling - introStart).coerceAtLeast(0L)
        val candidateGroove = TrackSignalOps.firstGrooveArrivalMs(incoming, incomingBar, grooveBudget)
            ?: headBuildupStart?.takeIf {
                it <= entryCueCeiling &&
                    (TrackSignalOps.meanEnergyInWindow(incoming, baseInFloor, baseInFloor + 2 * incomingBar) ?: 1.0) < .48
            }
        val openingCue = inPhraseMarks.firstOrNull { it >= openingFloor }
            ?: incomingMarks.firstOrNull { it >= openingFloor }
            ?: openingFloor
        val openingTeaser = if (openingCue - openingFloor <= incomingBar) {
            AutoIntroTeaser.capture(incoming, openingCue, inEnd)
        } else null
        val hasImmediateOpeningVocal = (TrackSignalOps.maxVocalInWindow(
            incoming,
            openingFloor,
            minOf(inEnd, openingFloor + 2 * incomingBar),
        ) ?: 0f) >= .45f
        // A song is looped only because it is short. A full-length song that fades is handed over
        // under its own fade (see naturalFadeOuts), never looped ahead of it (vc167).
        val canExtendRadioEditLoops = out.durationMs < RADIO_EDIT_DURATION_MS ||
            incoming.durationMs < RADIO_EDIT_DURATION_MS
        val outroSectionStartMs: Long? = run {
            val lastPeakEnd = out.structure.sections.filter {
                it.type == SectionType.CHORUS || it.type == SectionType.DROP || it.type == SectionType.HOOK
            }.maxOfOrNull { it.endMs } ?: 0L
            out.structure.sections.lastOrNull {
                it.type == SectionType.OUTRO || it.type == SectionType.FADE_OUT
            }?.takeIf { lastPeakEnd > 0L && it.startMs >= lastPeakEnd - outBar }?.startMs
        }
        private val outEnergyCache = HashMap<Long, Double?>()
        private val inEnergyCache = HashMap<Long, Double?>()

        fun outLocalEnergy(startMs: Long): Double? {
            if (out.energyCurve.isEmpty()) return null
            val bucket = (startMs / 200L) * 200L
            return outEnergyCache.getOrPut(bucket) {
                TrackSignalOps.meanEnergyInWindow(out, bucket, minOf(outEnd, bucket + 4 * outBar))
            }
        }

        fun inLocalEnergy(cueMs: Long): Double? {
            if (incoming.energyCurve.isEmpty()) return null
            val bucket = (cueMs / 200L) * 200L
            return inEnergyCache.getOrPut(bucket) {
                TrackSignalOps.meanEnergyInWindow(incoming, bucket, minOf(inEnd, bucket + 4 * incomingBar))
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun portfolio(request: PlannerRequest, catalog: List<RecipeCatalogEntry>, limit: Int,
        includeSubtle: Boolean = false): TransitionPortfolio {
        val pool = candidatePool(request, catalog)
        val ranked = MaestroJointRanker.rankWithEvidence(pool.request, pool.candidates, limit,
            counterfactual = pool.counterfactual, readinessLabel = pool.readinessLabel)?.withEvidence().orEmpty()
        return if (ranked.isNotEmpty()) TransitionPortfolio(ranked) else pool.generated.copy(candidates = emptyList())
    }

    internal class CandidatePool(
        val request: PlannerRequest,
        val generated: TransitionPortfolio,
        val candidates: List<TransitionPlanV1> = generated.candidates,
        val counterfactual: MaestroJointRanker.Counterfactual? = null,
        val readinessLabel: String? = null,
    )

    internal fun candidatePool(request: PlannerRequest, catalog: List<RecipeCatalogEntry>, trace: PlanTrace? = null): CandidatePool {
        val readiness = request.stemReadiness
            ?: return CandidatePool(request, generateCandidates(request, catalog, trace))
        // Give the dry search its own placement budget and strict/soft admission. An unrelated
        // cache entry cannot remove dry C1 or change which dry candidates were generated.
        val dryRequest = request.copy(stemsExpected = false, preferNoStemVariant = true)
        val dry = generateCandidates(dryRequest, catalog, trace)
        val memo = mutableMapOf<String, Boolean>()
        val checked = StemReadiness { plan ->
            memo.getOrPut(plan.planId) {
                request.stemsExpected && !request.preferNoStemVariant &&
                    plan.planId !in request.excludedPlanIds && plan.requiredStems.isNotEmpty() && readiness.ready(plan)
            }
        }
        val assumption = request.copy(stemsExpected = true, preferNoStemVariant = false, stemReadiness = checked)
        val enabled = generateCandidates(assumption, catalog)
        val stemMoves = enabled.candidates.filter { it.requiredStems.isNotEmpty() }
        // The one pool both answers use: the dry search plus the stem moves counted as in hand. The stem-enabled
        // search spends its placement budget differently and can miss the very blend that wins once stems arrive;
        // ranked alone it sent the phone off to separate stems for a mix that then lost to that blend.
        fun pool(stems: List<TransitionPlanV1>) =
            if (stems.isEmpty()) dry.candidates else dry.candidates.filterNot { it.isFloor } + stems
        val stemCandidates = stemMoves.filter { checked.ready(it) }
        val candidates = pool(stemCandidates)
        return CandidatePool(if (stemCandidates.isEmpty()) dryRequest else assumption, dry, candidates,
            MaestroJointRanker.Counterfactual(assumption, pool(stemMoves)), "exact")
    }

    /**
     * [relaxedMarried] swaps only the married blends' beat evidence for the stray-tolerant
     * form (isolated stray detections pass; runs of four-plus strays and steady drift still
     * refuse). It exists for the narrow second pass in PairPlanner: the strict evidence
     * always runs first and is unchanged when this is false.
     */
    fun generateCandidates(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry>,
        trace: PlanTrace? = null,
        searchStats: SearchStats? = null,
        relaxedMarried: Boolean = false,
    ): TransitionPortfolio {
        val out = request.outTrack
        val incoming = request.inTrack
        if (out.analysisLevel == AnalysisLevel.NONE || incoming.analysisLevel == AnalysisLevel.NONE) {
            trace?.hookDrop?.hit("no-analysis")
            return TransitionPortfolio(emptyList(), RefusalReason.WAITING_ON_ANALYSIS)
        }
        // Analysis finished for both tracks but at least one has no usable steady beat grid.
        // A measured closing fade on A still plays natively; otherwise this is an explicit
        // low-grid abstention, never "waiting on analysis".
        if (!out.isUsable || !incoming.isUsable) {
            trace?.hookDrop?.hit("gridless")
            return gridlessPortfolio(request, catalog)
        }
        val why = trace ?: PlanTrace()
        val keys = LayeringHarmony.forPair(request)
        val grid = minOf(out.gridConfidence, incoming.gridConfidence)
        val sharedGlide = TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm, grid)
        val glide = sharedGlide.takeIf { grid >= MIN_BLEND_GRID_CONFIDENCE }
        val fading = fadingStart(out)
        val earliestExit = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(out))
        val earliestEntry = maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs)
        if (request.outDecodeRangeMs?.let { it.endMs <= maxOf(it.startMs, earliestExit) + 550 } == true ||
            request.inDecodeRangeMs?.let { it.endMs <= maxOf(it.startMs, earliestEntry) + 550 } == true) {
            trace?.hookDrop?.hit("decode-range")
            return TransitionPortfolio(emptyList(), RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT,
                "Decoded PCM ends before the earliest permitted musical handover")
        }
        val recipes = catalog.filter { it.enabled && it.abruptness != AbruptnessClass.ABRUPT &&
            it.id !in request.excludedRecipeIds && ForbiddenFxGuard.refusal(it) == null }
            .associateBy { it.id }
        val bridgeGrid = minOf(out.gridConfidence, incoming.gridConfidence) >=
            TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE
        val ratio = TempoBridgePlanner.ratioBridge(out.bpm, incoming.bpm).takeIf { bridgeGrid && glide == null }
        if (glide == null) why.reject(DjTechnique.PHRASE_BLEND, if (grid < MIN_BLEND_GRID_CONFIDENCE) "low-grid" else "no-glide")
        val choices = buildList {
            if (glide != null) addAll(glideMoves)
            else {
                if (ratio != null) add(ratio.technique)
                if (bridgeGrid) add(DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
            }
            add(DjTechnique.MUFFLE_FILTER_OPEN)
            // Echo-out is gated: Club and above only, spaced as a bold move, and admitted only when
            // the acoustic S4 preconditions pass (checked on each concrete plan by ForbiddenFxGuard).
            if (ForbiddenFxGuard.echoTierAllowed(request.djLevel) &&
                !SessionPacer.boldOnCooldown(request, DjTechnique.DUB_ECHO_FREEZE)
            ) add(DjTechnique.DUB_ECHO_FREEZE)
            add(DjTechnique.SPLIT_MID_SWEEP)
            if (!request.preferNoStemVariant && request.stemsExpected) add(DjTechnique.INSTRUMENTAL_BED)
            if (bridgeGrid) {
                add(DjTechnique.GROOVE_TRADE)
                add(DjTechnique.BASS_TRADE)
            }
            addAll(arrivalMoves)
            add(DjTechnique.LOOP_ROLL_DROP_SLAM)
            add(DjTechnique.HARMONIC_RISER)
            if (sharedGlide == null) add(DjTechnique.CLEAN_PHRASE_HANDOVER)
        }.take(MAX_TECHNIQUES)
        val context = PlacementContext(request, fading)
        val budget = SearchBudget(searchStats)

        fun moveFor(technique: DjTechnique) = when {
            technique == DjTechnique.CLEAN_PHRASE_HANDOVER -> Vc108Choreography(technique)
            technique == ratio?.technique -> ratio.copy(nativeDrop = true, harmonicWash = true)
            glide != null -> Vc108Choreography(technique, glide.outgoingRate, approachSeconds = glide.approachSeconds,
                incomingRate = glide.incomingRate, tempoGlide = glide, beatMatched = true,
                requiresVocalStem = technique.isVocalStemMove)
            else -> Vc108Choreography(technique, nativeDrop = true, harmonicWash = true)
        }

        fun collectPass(relaxedAdmission: Boolean): List<TransitionPlanV1> = choices.flatMap { technique ->
            if (request.preferNoStemVariant && technique.isStemDependentMove) {
                return@flatMap if (relaxedAdmission) emptyList() else why.skip(technique, "stem-pref")
            }
            if (technique in setOf(DjTechnique.GROOVE_TRADE, DjTechnique.BASS_TRADE) && glide == null) {
                return@flatMap if (relaxedAdmission) emptyList() else why.skip(technique, "trade-requires-matched-rhythm")
            }
            val id = technique.trueDjRecipeId
            val recipe = recipes[id] ?: return@flatMap if (relaxedAdmission) emptyList() else why.skip(technique, "no-recipe")
            ForbiddenFxGuard.modeRefusal(request.djLevel, id)?.let {
                return@flatMap if (relaxedAdmission) emptyList() else why.skip(technique, "guard:" + it.substringBefore(':'))
            }
            val sectionHandover = technique == DjTechnique.CLEAN_PHRASE_HANDOVER
            val move = moveFor(technique)
            val rejected = mutableSetOf<Pair<Long, Long>>()
            val gates = PlacementGates()
            val straight = buildList {
                for (attempt in 0 until 3) {
                    if (budget.remaining() <= 0) break
                    val plan = place(request, recipe, move, context, rejected, compact = false,
                        gates = gates, budget = budget, relaxedAdmission = relaxedAdmission, sectionHandover = sectionHandover)
                        ?: place(request, recipe, move, context, rejected, compact = true,
                            gates = gates, budget = budget, relaxedAdmission = relaxedAdmission, sectionHandover = sectionHandover)
                        ?: break
                    rejected += plan.frozenExitMs to plan.frozenEntryMs
                    val qualified = keys?.qualify(plan) ?: plan
                    val placed = qualified.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, id))
                    add(placed)
                    if (sectionHandover) vocalCodaOverIntro(request, context, placed)?.let { add(it) }
                }
            }
            // Extra candidates only: the established search above keeps its own attempts and entries.
            val landed = if (technique == DjTechnique.PHRASE_BLEND && glide != null && !relaxedAdmission) {
                buildList {
                    val tried = mutableSetOf<Pair<Long, Long>>()
                    for (attempt in 0 until 3) {
                        if (budget.remaining() <= 0) break
                        val plan = place(request, recipe, move, context, tried, compact = false,
                            gates = PlacementGates(), budget = budget, landOnArrival = true) ?: break
                        tried += plan.frozenExitMs to plan.frozenEntryMs
                        if (straight.any { it.frozenExitMs == plan.frozenExitMs && it.frozenEntryMs == plan.frozenEntryMs &&
                                it.overlapDurationMs == plan.overlapDurationMs }) continue
                        add((keys?.qualify(plan) ?: plan).copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, id)))
                    }
                    // Bounded seed recovery: the geometry an unearned DROP_SWAP would have
                    // taken on this pair (derived before the payoff guard discards it) is
                    // offered to this anchored search as an exact start/cue seed on the
                    // legacy clock, so seeded candidates never displace blend-clock ones. The seeded
                    // placement runs every ordinary S2 guard in place(); nothing is renamed
                    // or rescored, and the seed source itself is never collected. At most
                    // three derivations (attempt rotation, compact fallback included), all
                    // budget-guarded and sharing the tried set with the attempts above.
                    val dropSwapRecipe = recipes[DjTechnique.DROP_SWAP.trueDjRecipeId]
                    if (dropSwapRecipe != null &&
                        ForbiddenFxGuard.modeRefusal(request.djLevel, dropSwapRecipe.id) == null) {
                        val dropSwapMove = Vc108Choreography(DjTechnique.DROP_SWAP, glide.outgoingRate,
                            approachSeconds = glide.approachSeconds, incomingRate = glide.incomingRate,
                            tempoGlide = glide, beatMatched = true,
                            requiresVocalStem = DjTechnique.DROP_SWAP.isVocalStemMove)
                        val seedRejected = mutableSetOf<Pair<Long, Long>>()
                        for (attempt in 0 until 3) {
                            if (budget.remaining() <= 0) break
                            val seed = place(request, dropSwapRecipe, dropSwapMove, context, seedRejected,
                                compact = false, gates = PlacementGates(), budget = budget,
                                deriveDiscardedGeometry = true) ?:
                                place(request, dropSwapRecipe, dropSwapMove, context, seedRejected,
                                    compact = true, gates = PlacementGates(), budget = budget,
                                    deriveDiscardedGeometry = true) ?: break
                            seedRejected += seed.frozenExitMs to seed.frozenEntryMs
                            val seeded = place(request, recipe, move, context, tried, compact = false,
                                gates = PlacementGates(), budget = budget, blendClock = false,
                                seededStartMs = seed.frozenExitMs, seededCueMs = seed.frozenEntryMs) ?: continue
                            tried += seeded.frozenExitMs to seeded.frozenEntryMs
                            if ((straight + this).any { it.frozenExitMs == seeded.frozenExitMs &&
                                    it.frozenEntryMs == seeded.frozenEntryMs &&
                                    it.overlapDurationMs == seeded.overlapDurationMs }) continue
                            add((keys?.qualify(seeded) ?: seeded).copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, id)))
                        }
                    }
                }
            } else emptyList()
            // The blend a DJ would set up: A hands over as one of its sections ends, B takes over as one of its own starts.
            val onSections = if (technique == DjTechnique.PHRASE_BLEND && glide != null && !relaxedAdmission) {
                buildList {
                    val tried = mutableSetOf<Pair<Long, Long>>()
                    for (attempt in 0 until SECTION_ATTEMPTS) {
                        if (budget.remaining() <= 0) break
                        val plan = place(request, recipe, move, context, tried, compact = false,
                            gates = PlacementGates(), budget = budget, landOnSections = true) ?: break
                        tried += plan.frozenExitMs to plan.frozenEntryMs
                        if ((straight + landed).any { it.frozenExitMs == plan.frozenExitMs &&
                                it.frozenEntryMs == plan.frozenEntryMs && it.overlapDurationMs == plan.overlapDurationMs }) continue
                        add((keys?.qualify(plan) ?: plan).copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, id)))
                    }
                }
            } else emptyList()
            val extended = if (!relaxedAdmission && context.canExtendRadioEditLoops &&
                technique in loopExtendableMoves && budget.remaining() > 0
            ) {
                buildList {
                    for (attempt in 0 until 2) {
                        if (budget.remaining() <= 0) break
                        val plan = place(request, recipe, move, context, rejected, compact = false,
                            gates = PlacementGates(), budget = budget, blendClock = false,
                            extendLoops = true, relaxedAdmission = false)
                            ?: break
                        rejected += plan.frozenExitMs to plan.frozenEntryMs
                        val qualified = keys?.qualify(plan) ?: plan
                        add(qualified.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, id)))
                    }
                }
            } else emptyList()
            val bridge = if (sectionHandover && !relaxedAdmission && budget.remaining() > 0) {
                sparsePhraseBridges(request, context, recipe).mapNotNull { plan ->
                    if (!budget.tryAcquire()) null else (keys?.qualify(plan) ?: plan).copy(
                        tasteAdjustment = PairPlanner.tasteAdjustment(request, id))
                }
            } else emptyList()
            val placed = straight + landed + onSections + extended + bridge
            if (!relaxedAdmission) {
                if (placed.isEmpty()) why.reject(technique, "place-null:" + (gates.dominant() ?: "none"))
                why.gates.add(gates)
            }
            placed
        }

        // Two-pass admission: keep Pass 1 strict so healthy pairs are unchanged;
        // run Pass 2 soft-admission ONLY if Pass 1 finds zero legal candidates.
        val strict = collectPass(relaxedAdmission = false)
        val soft = strict.isEmpty()
        val existing = if (soft) collectPass(relaxedAdmission = true) else strict
        // Structural coverage is additive to the established strict/soft pool.
        // Inserting it into Pass 1 could hide otherwise valid Pass 2 drops/rolls.
        val structuralRecipe = recipes[DjTechnique.CLEAN_PHRASE_HANDOVER.trueDjRecipeId]
        val structural = if (DjTechnique.CLEAN_PHRASE_HANDOVER in choices && structuralRecipe != null &&
            ForbiddenFxGuard.modeRefusal(request.djLevel, structuralRecipe.id) == null &&
            budget.remaining() > 0
        ) structuralPhraseHandovers(request, context, structuralRecipe, budget, relaxedAdmission = soft).map { plan ->
            (keys?.qualify(plan) ?: plan).copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, structuralRecipe.id))
        } else emptyList()
        val sweepRecipe = recipes[DjTechnique.PHRASE_BLEND.trueDjRecipeId]
        val sweeps = if (glide == null && sweepRecipe != null && ForbiddenFxGuard.modeRefusal(request.djLevel, sweepRecipe.id) == null
        ) (longSweeps(request, context, sweepRecipe) + softSweeps(request, context, sweepRecipe)).map { plan ->
            plan.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, sweepRecipe.id))
        } else emptyList()
        // Additive and strictly gated: only a song whose measured loudness really falls away to its end.
        val naturalFades = if (sweepRecipe != null && ForbiddenFxGuard.modeRefusal(request.djLevel, sweepRecipe.id) == null
        ) naturalFadeOuts(request, if (request.outSteadyMs == null) context
            else PlacementContext(request.copy(outSteadyMs = null), fading), sweepRecipe).map { plan ->
            plan.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, sweepRecipe.id))
        } else emptyList()
        // Every pair that can share a beat also gets the married blend; the ranker decides whether it replaces anything.
        // The married search runs on its own bounded budget: sharing the ordinary
        // placement budget lets a dense pair exhaust all 720 evaluations on ordinary
        // placement checks before marriedBlends starts, silently starving every
        // craft blend (and with it the floors the ranker promotes) on exactly the
        // pairs with the most anchors.
        val married = if (sweepRecipe != null && ForbiddenFxGuard.modeRefusal(request.djLevel, sweepRecipe.id) == null
        ) marriedBlends(request, context, sweepRecipe, SearchBudget(searchStats), why, relaxedMarried).map { plan ->
            (keys?.qualify(plan) ?: plan).copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, sweepRecipe.id))
        } else {
            why.hookDrop.hit(if (sweepRecipe == null) "no-sweep-recipe" else "sweep-mode-refused")
            emptyList()
        }
        // Where first, how second: the best exits and landings, each tried with every move that suits the pair.
        val moments = if (request.trueMoments) MixMoments.of(request, context.out, context.incoming, context.outEnd,
            context.baseInFloor, context.entryCueCeiling) { fallsAwayAfter(context.incoming, it) } else null
        val atMoments = if (moments == null) emptyList() else choices.filter { it !in MOMENT_EXCLUDED &&
            !(request.preferNoStemVariant && it.isStemDependentMove) &&
            !(it in setOf(DjTechnique.GROOVE_TRADE, DjTechnique.BASS_TRADE) && glide == null) &&
            ForbiddenFxGuard.modeRefusal(request.djLevel, it.trueDjRecipeId) == null }.flatMap { technique ->
            val recipe = recipes[technique.trueDjRecipeId] ?: return@flatMap emptyList()
            // Each move has its own share, so the first ones cannot use up the search of the last.
            val momentBudget = SearchBudget(searchStats, MOMENT_PLACEMENTS_PER_MOVE)
            moments.pairs.flatMap { (a, b) -> listOf(16, 8).mapNotNull { bars ->
                if (momentBudget.remaining() <= 0) null else place(request, recipe, moveFor(technique), context,
                    budget = momentBudget, landOutMs = a, landInMs = b, longestBars = bars)?.let { keys?.qualify(it) ?: it }
            }.distinctBy { it.overlapDurationMs } }
        }
        val marriedAtMoments = if (moments == null || sweepRecipe == null ||
            ForbiddenFxGuard.modeRefusal(request.djLevel, sweepRecipe.id) != null) emptyList()
            else marriedBlends(request, context, sweepRecipe, SearchBudget(searchStats), moments = moments)
                .map { keys?.qualify(it) ?: it }
        // The guard records a dropped hook plan's own refusal code on the trace (see guardPlan).
        val guardedMarried = married.mapNotNull { ForbiddenFxGuard.guardPlan(request, it, why) }
        // Every move has had its try at the real landings, so one that brings B in mid-part is no longer needed.
        val landed = atMoments + marriedAtMoments
        val general = if (moments == null || landed.isEmpty()) existing else existing.filter(moments::landsOnPart)
        val guardedCreative = (naturalFades + sweeps + general + atMoments + marriedAtMoments).mapNotNull { ForbiddenFxGuard.guardPlan(request, it) } +
            guardedMarried
        val guardedStructural = structural.mapNotNull { ForbiddenFxGuard.guardPlan(request, it) }
        if (guardedCreative.isNotEmpty()) {
            return TransitionPortfolio(guardedCreative + guardedStructural, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, why.detail(request))
        }
        // Creative placement needs measured landmarks; the prepared floor only
        // needs a usable source clock. Keep it reachable with a partial head grid,
        // without introducing guessed landmarks into any successful upgrade pool.
        // Structural exchanges are upgrades over that floor, never a replacement for it.
        val floor = PairPlanner.planFloorAtAvailableBoundary(request, catalog)
        val floors = (floor as? MixOutcome.Ok)?.value?.let { listOf(it) }.orEmpty()
        val guardedFloor = (guardedStructural + floors.mapNotNull { ForbiddenFxGuard.guardPlan(request, it) })
        return if (guardedFloor.isNotEmpty()) TransitionPortfolio(guardedFloor)
        else TransitionPortfolio(emptyList(), RefusalReason.CHOREOGRAPHY_UNAVAILABLE, why.detail(request))
    }

    /** Pass-1 vocal-entry rule: a cue other than the opening may not land on a sung line. */
    private fun safeVocalCue(request: PlannerRequest, incoming: TrackAnalysisV3, baseInFloor: Long, cue: Long,
        relaxedAdmission: Boolean) = relaxedAdmission || !request.preferNoStemVariant ||
        (TrackSignalOps.vocalAtMs(incoming, cue) ?: 0f) <= .4f ||
        cue <= baseInFloor + 40 ||
        incoming.lyricSpans.any { abs(it.startMs - cue) <= 40 }

    private fun PlanTrace.skip(technique: DjTechnique, cause: String): List<TransitionPlanV1> {
        reject(technique, cause)
        return emptyList()
    }

    private fun absoluteExitFloor(track: TrackAnalysisV3): Long = (TrackSignalOps.safeOutEndMs(track) * .62).toLong()

    /**
     * A later direct entry is justified only by a labeled, measured long intro
     * that remains quiet and vocal-free. A weak first eight bars alone can also
     * be an opening verse, so it cannot move a cue past the ordinary 30-second
     * window.
     */
    private fun verifiedLongAmbientIntroEnd(
        track: TrackAnalysisV3,
        openingFloor: Long,
        barMs: Long,
        safeEnd: Long,
    ): Long? {
        val minimumEnd = openingFloor + MAX_OPENING_CUE_SKIP_MS
        val maxEnd = openingFloor + (MIX_MAX_ENTRY_SKIP_SECONDS * 1000).roundToLong()
        val intro = track.structure.sections.asSequence()
            .filter { it.type == SectionType.INTRO && (it.confidence == 0f || it.confidence >= .35f) }
            .firstOrNull { it.startMs <= openingFloor + barMs && it.endMs > minimumEnd }
            ?: return null
        val end = minOf(intro.endMs, safeEnd, maxEnd)
        if (end <= minimumEnd) return null
        val energy = TrackSignalOps.meanEnergyInWindow(track, openingFloor, end) ?: intro.energy.toDouble()
        val vocal = TrackSignalOps.maxVocalInWindow(track, openingFloor, end) ?: intro.vocal
        if (intro.energy >= .48f || energy >= .48 || vocal >= .35f ||
            track.lyricSpans.any { it.startMs < end && it.endMs > openingFloor }) {
            return null
        }
        return end
    }

    private fun previousHandoffExitFloorMs(request: PlannerRequest): Long {
        val frame = request.previousHandoff?.firstStillPlayableInFrame ?: return 0L
        return if (frame <= 0L) 0L else (frame * 1_000L) / 48_000L
    }

    /** B's landing has to hold the floor alone: not a spot where its own arrangement stops or drops back. */
    private fun fallsAwayAfter(track: TrackAnalysisV3, at: Long): Boolean {
        val before = track.shortTermLufsAt(at - 1_500) ?: return false
        val after = (1_500L..7_500L step 1_000).mapNotNull { track.shortTermLufsAt(at + it) }
        return after.isNotEmpty() && (after.min() < track.loudSectionP90Lufs - 14 || after.average() < before - 4)
    }

    /** A has already faded to a murmur: a handover there leaves a hole before it. */
    private fun spent(track: TrackAnalysisV3, at: Long): Boolean =
        listOf(6_500L, 3_500L, 1_500L).mapNotNull { track.shortTermLufsAt(at - it) }
            .let { it.isNotEmpty() && it.min() < track.loudSectionP90Lufs - 9 }

    /** Where a sweep may hand over: A's phrase and section ends, and the starts of B's sections, best first. */
    private class SweepLandings(val out: List<Long>, val incoming: List<Long>, val exitFloor: Long)

    private fun sweepLandings(request: PlannerRequest, context: PlacementContext,
        outLead: Long, outSpan: Long, inLead: Long, inSpan: Long, runway: Long): SweepLandings {
        val out = context.out
        val incoming = context.incoming
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), request.outDecodeRangeMs?.startMs ?: 0)
        // A's landing floor, not its start: its last twelve bars play at full level and belong to the song.
        val landingFloor = maxOf(absoluteExitFloor(out), TrackSignalOps.exitFloorMs(out))
        val preferred = out.durationMs * .86
        fun beforeFade(at: Long) = context.fading == null || at <= context.fading + 2 * context.outBar
        fun spent(at: Long) = spent(out, at)
        val outSections = out.structure.sections.map { it.endMs }
        val landingsOut = (context.outPhraseMarks + context.marks.filter { mark -> outSections.any { abs(it - mark) <= 60 } })
            .distinct().filter { it >= landingFloor && it - outLead >= exitFloor && it - outLead + outSpan <= context.outEnd }
            .sortedWith(compareBy<Long> { if (beforeFade(it) && !spent(it)) 0 else 1 }
                .thenBy { if (request.outgoingPhraseAt(it).exitBlocked) 1 else 0 }
                .thenBy { at -> if (outSections.any { abs(it - at) <= 60 }) 0 else 1 }
                .thenBy { abs(it - preferred) })
            .let { all -> all.filter { it >= out.durationMs * .74 && !spent(it) }.ifEmpty { all } }
        val latest = minOf(60_000L, (incoming.durationMs - 30_000L) / 2).coerceAtLeast(context.baseInFloor + inLead)
        fun landsInB(at: Long) = at - inLead >= context.baseInFloor && at <= latest + context.incomingBar &&
            at - inLead + inSpan + runway <= context.inEnd
        val boundaries = incoming.structure.sections.drop(1).filter { it.type != SectionType.OUTRO &&
            it.type != SectionType.FADE_OUT && it.type != SectionType.SILENCE }.map { it.startMs } + context.incomingArrivals
        val landingsIn = boundaries.mapNotNull { mark -> context.incomingMarks.minByOrNull { abs(it - mark) }
            ?.takeIf { abs(it - mark) <= context.incomingBar / 2 } }.distinct().filter(::landsInB).sorted()
            .ifEmpty { context.inPhraseMarks.filter(::landsInB).sorted() }
            .ifEmpty { context.incomingMarks.filter(::landsInB).sorted().take(1) }
            .let { all -> all.filter { !fallsAwayAfter(incoming, it) }.ifEmpty { all } }
        return SweepLandings(landingsOut, landingsIn, exitFloor)
    }

    /**
     * Songs too far apart in tempo for an ordinary blend but within [TempoBridgePlanner.LONG_SWEEP_MAX_GAP]: both
     * change speed together over 16 bars. A drops out at the end of one of its phrases, twelve bars in, exactly as
     * one of B's sections starts; B has four more bars to ease to its own speed.
     */
    private fun longSweeps(request: PlannerRequest, context: PlacementContext, recipe: RecipeCatalogEntry): List<TransitionPlanV1> {
        val out = context.out
        val incoming = context.incoming
        if (minOf(out.gridConfidence, incoming.gridConfidence) < MIN_BLEND_GRID_CONFIDENCE ||
            out.beatsPerBar != 4 || incoming.beatsPerBar != 4) return emptyList()
        val typical = LongSweepTiming.of(out.bpm, incoming.bpm) ?: return emptyList()
        val outLead = typical.outLeadMs
        val outSpan = typical.outSpanMs
        val inLead = typical.inLeadMs
        val inSpan = typical.inSpanMs
        val inBeatSec = 60.0 / incoming.bpm
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs).takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val base = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true, deckBAutoTrimDb = trim, longSweep = true)
        val runway = (1000 * maxOf(8 * inBeatSec, base.trimRecoverySeconds(inBeatSec))).roundToLong()

        val landings = sweepLandings(request, context, outLead, outSpan, inLead, inSpan, runway)
        // Both songs are heard together for the eight bars before the landing: that is where their beats must hold.
        // A landing where too few beats were found to tell is used only when no other is left.
        fun proven(marks: List<Long>, pulse: (Long) -> SongPulse.At): List<Pair<Long, SongPulse.At>> {
            val all = marks.map { it to pulse(it) }
            return all.filter { it.second.evidence == SongPulse.Evidence.HELD }
                .ifEmpty { all.filter { it.second.evidence == SongPulse.Evidence.TOO_FEW_BEATS } }.take(LONG_SWEEP_ANCHORS)
        }
        val songA = SongPulse(out.beatsMs, out.bpm)
        val songB = SongPulse(incoming.beatsMs, incoming.bpm)
        val pulsesIn = proven(landings.incoming) { songB.at(it, it - inLead, it + context.incomingBar) }
        return proven(landings.out) { songA.at(it, it - 8 * context.outBar, it + context.outBar) }
            .flatMap { (markA, pulseA) -> pulsesIn.mapNotNull { (_, pulseB) ->
            val timing = LongSweepTiming.of(pulseA.bpm, pulseB.bpm) ?: return@mapNotNull null
            val clock = timing.clock
            val exit = pulseA.beatAtMs.roundToLong() - timing.outLeadMs
            val cue = pulseB.beatAtMs.roundToLong() - timing.inLeadMs
            if (exit < landings.exitFloor || exit + timing.outSpanMs > context.outEnd || cue < context.baseInFloor ||
                cue + timing.inSpanMs + runway > context.inEnd) return@mapNotNull null
            val move = base.copy(outgoingRate = timing.ratio, incomingRate = 1 / timing.ratio, blendTempoClock = clock,
                tempoGlide = timing.glide)
            val plan = TransitionPlanV1(
                planId = "plan-${request.generation}-${recipe.id}-long-sweep-$exit-$cue-${timing.releaseMs}",
                generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
                outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
                mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
                frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + timing.strikeMs,
                overlapDurationMs = timing.releaseMs, barDurationMs = timing.overlapBarMs,
                tempoKnots = listOf(TempoKnot(0, exit, pulseA.bpm),
                    TempoKnot(timing.strikeMs, exit + timing.outLeadMs, pulseA.bpm * clock.rate(DeckTarget.OUT, timing.strikeMs / 1000.0)),
                    TempoKnot(timing.releaseMs, exit + timing.outSpanMs, pulseA.bpm * clock.rate(DeckTarget.OUT, timing.releaseMs / 1000.0))),
                recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
                hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = markA,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to timing.entrySec, "incomingBeatSec" to inBeatSec,
                    "overlapBars" to LongSweepTiming.OUT_BARS.toDouble()),
                choreography = move, placementReasons = listOf("Long sweep: both songs change speed together"))
            stampAudibleExposure(MusicalEventAlignment.freeze(plan, out, incoming), request, context.baseInFloor, context.incomingBar)
        } }
    }

    /**
     * Songs that cannot share a beat: too far apart in tempo, or one of them keeps no steady one. The same sliding
     * crossover hands over in a few seconds, both at their own speed. Two drum parts are never both in full, and
     * B's section still starts where A's phrase ends.
     */
    private fun softSweeps(request: PlannerRequest, context: PlacementContext, recipe: RecipeCatalogEntry): List<TransitionPlanV1> {
        val out = context.out
        val incoming = context.incoming
        val outBeat = context.outBar / 4.0
        val inBeatSec = 60.0 / incoming.bpm
        val beats = listOf(4, 8, 16).minBy { abs(ln(it * outBeat / SOFT_SWEEP_MS)) }
        val lead = (beats * outBeat).roundToLong()
        val release = lead + context.outBar
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs).takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, deckBAutoTrimDb = trim, longSweep = true)
        val runway = (1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec))).roundToLong()
        val landings = sweepLandings(request, context, lead, release, lead, release, runway)
        return landings.out.take(LONG_SWEEP_ANCHORS).flatMap { a -> landings.incoming.take(LONG_SWEEP_ANCHORS).map { b ->
            val exit = a - lead
            val cue = b - lead
            val plan = TransitionPlanV1(
                planId = "plan-${request.generation}-${recipe.id}-soft-sweep-$exit-$cue-$release",
                generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
                outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
                mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
                frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = a, overlapDurationMs = release,
                barDurationMs = context.outBar,
                tempoKnots = listOf(TempoKnot(0, exit, out.bpm), TempoKnot(release, exit + release, out.bpm)),
                recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
                hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = a,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingBeatSec" to inBeatSec,
                    "overlapBars" to release.toDouble() / context.outBar),
                choreography = move, placementReasons = listOf("Soft sweep: each song keeps its own speed"))
            stampAudibleExposure(MusicalEventAlignment.freeze(plan, out, incoming), request, context.baseInFloor, context.incomingBar)
        } }
    }

    /**
     * The blend a DJ marries two songs with: B plays under A for a tease, lands on a phrase of its own, and A carries
     * under it before it goes (see [MarriedTiming]). Tried for every pair whose beats can be shared, longest first:
     * 8+8 bars, then 8+4 and 4+4 when the runway is too short. Never with a loop to make up the runway.
     */
    private fun marriedBlends(request: PlannerRequest, context: PlacementContext, recipe: RecipeCatalogEntry,
        budget: SearchBudget, trace: PlanTrace? = null, relaxed: Boolean = false,
        moments: MixMoments? = null): List<TransitionPlanV1> {
        val ht = trace?.hookDrop
        val out = context.out
        val incoming = context.incoming
        if (minOf(out.gridConfidence, incoming.gridConfidence) < MARRIED_MIN_GRID_CONFIDENCE ||
            out.beatsPerBar != 4 || incoming.beatsPerBar != 4) {
            ht?.hit("married-grid")
            return emptyList()
        }
        val gap = MarriedTiming.gap(out.bpm, incoming.bpm)
        if (gap == null) {
            ht?.hit("married-gap-null")
            return emptyList()
        }
        val songA = SongPulse(out.beatsMs, out.bpm)
        val songB = SongPulse(incoming.beatsMs, incoming.bpm)
        val lagRequest = if (relaxed) request.copy(outTrack = out.copy(beatsMs = songA.throughBreaks()),
            inTrack = incoming.copy(beatsMs = songB.throughBreaks())) else request
        val inBeatSec = 60.0 / incoming.bpm
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs).takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), request.outDecodeRangeMs?.startMs ?: 0)
        // A's landing floor as for the sweeps: its last bars play at full level and belong to the song.
        val landingFloor = maxOf(absoluteExitFloor(out), TrackSignalOps.exitFloorMs(out))
        val routineFloor = PlacementEvaluator.routineTier1FloorMs(out)
        val fading = context.fading
        fun beforeFade(at: Long) = fading == null || at <= fading + 2 * context.outBar
        // A song with no measured structure at all is not left before its material is finished.
        val structurelessFloor = if (fading == null && out.craft == null &&
            out.structure.sections.isEmpty() && out.structure.phrases.isEmpty())
            PlacementEvaluator.finishedMaterialFromMs(out, context.outBar, context.outBar * TrackSignalOps.phraseBars(out)) else 0L
        var shortMask = false
        val floors = (MarriedTiming.lengths(gap) + (4 to 4)).distinct().map { (t, c) -> CraftBlend(CraftMove.MARRIED, t, c) }
        val result = mutableListOf<TransitionPlanV1>()
        for (blend in floors + CraftPlanner.upgrades(request, gap, trace)) {
            val (kind, tease, carry) = blend
            val isHook = kind == CraftMove.HOOK_BUILD_DROP
            if (isHook) ht?.stage = "floor"
            val floor = kind == CraftMove.MARRIED
            val floorCount = result.count { it.choreography?.craft?.move == CraftMove.MARRIED }
            if (floor && floorCount >= 2) continue
            if (!floor && floorCount == 0) {
                if (isHook) ht?.hit("no-married-floor")
                continue
            }
            if (isHook) ht?.stage = "hooks"
            val hooks = CraftPlanner.hooks(out, kind, trace)
            val looping = kind == CraftMove.PHRASE_LOOP_CARRY || kind == CraftMove.HOOK_BUILD_DROP
            if (looping && hooks.isEmpty()) {
                if (isHook) ht?.hit("hooks-empty")
                continue
            }
            if (tease == 4 && gap > MarriedTiming.TIGHT_GAP && !shortMask) continue
            val typical = if (isHook) MarriedTiming.hookPreroll(out.bpm, incoming.bpm, tease, HOOK_PREROLL_BARS)
                else MarriedTiming.of(out.bpm, incoming.bpm, tease, carry, shortMask)
            if (typical == null) {
                if (isHook) ht?.hit("typical-timing")
                continue
            }
            // Landing anchors floor against the tease-only cue: a landing whose twelve-bar
            // cue would fall below the cue floor still plays with a clamped pre-roll.
            val typicalTeaseInLeadMs = if (isHook)
                MarriedTiming.of(out.bpm, incoming.bpm, tease, carry, shortMask)?.inLeadMs ?: typical.inLeadMs
            else typical.inLeadMs
            val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true, deckBAutoTrimDb = trim,
                craft = blend)
            val runway = (1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec))).roundToLong()
            // A held grid can still contain isolated bad beats. Require max jitter within spec over
            // the full overlap (<= 15 ms looped, <= 20 ms unlooped) BEFORE soft floor/fade preferences
            // so a clean phrase is never dropped in favour of a late phrase with a stray beat.
            val limit = if (looping) 15.0 else MARRIED_MAX_JITTER_MS
            fun SongPulse.At.usable(requirePeak: Boolean = true) =
                evidence == SongPulse.Evidence.HELD && jitterMs <= limit && (!requirePeak || peakJitterMs <= limit)
            // Relaxed evidence (second pass only): the robust HELD/jitter pair, but a run of
            // four or more consecutive stray beats (about a bar off the line) or steady signed
            // drift toward the window end still refuses the anchor. Looped moves never relax:
            // the same slice beats repeat every cycle, so they keep the peak check above.
            fun SongPulse.At.usableRelaxed() =
                evidence == SongPulse.Evidence.HELD && jitterMs <= limit &&
                    strayRunBeyondMs < 4 && abs(endDriftMs) <= limit
            val flooredHooks = if (looping) {
                if (isHook) {
                    // HOOK_BUILD_DROP only: the hard window is the spec take-off window
                    // CraftAnchors.outgoing enforces for unlooped anchors (strike bar at or
                    // after 55% of A's bars, 50% on long songs; a loop's strike bar is its
                    // start plus the tease it repeats through). The landing/routine floors
                    // stay soft preferences below, exactly as the unlooped chain treats them,
                    // instead of silently discarding every earlier hook.
                    val share = if (out.durationMs > 300_000L) .50 else .55
                    val hard = hooks.filter {
                        it.exitBeatMs >= exitFloor && it.endMs <= context.outEnd &&
                            it.startBar + tease >= share * (out.craft?.bars ?: 0)
                    }
                    hard.filter { it.exitBeatMs >= landingFloor }.ifEmpty { hard }
                        .let { preferred -> preferred.filter { it.exitBeatMs >= routineFloor }.ifEmpty { preferred } }
                } else {
                    // PHRASE_LOOP_CARRY keeps the hard exit/routine/landing take-off floor:
                    // it carries A's phrase under B's tease and never had a selection bug.
                    // The reserved detector slot is hook-and-drop eligibility only: feeding
                    // it to loop-carry shortened earned blends (survey-proven), so it never
                    // anchors a carry.
                    hooks.filter {
                        !it.reservedSlot &&
                            it.startMs >= maxOf(exitFloor, routineFloor, landingFloor) && it.endMs <= context.outEnd
                    }
                }
            } else hooks
            val pulsesOut = if (looping) {
                // Anchor budget is taken in list order: hook-and-drop candidates go most-isolated
                // first so an isolated phrase loop is never crowded out by earlier continuous bars.
                val orderedHooks = if (kind == CraftMove.HOOK_BUILD_DROP)
                    flooredHooks.sortedByDescending { CraftPlanner.loopIsolation(out, it) } else flooredHooks
                orderedHooks.mapNotNull { hook ->
                    // Hook-and-drop prefers phrase-isolated loops (complete adlib phrases that
                    // decay at their end) over bars cut out of continuous singing, at anchoring
                    // and again at ranking; loop-carry keeps score order untouched.
                    val anchor = CraftAnchors.Anchor(hook.startBar, hook.startMs, hook.score.toDouble() +
                        if (kind == CraftMove.HOOK_BUILD_DROP) 0.5 * CraftPlanner.loopIsolation(out, hook) else 0.0)
                    // Only the looped hook slice repeats; check its beats without including unplayed lead-in bars.
                    val pulse = songA.at(hook.startMs, hook.startMs - 50, hook.endMs + 50).let {
                        if (it.evidence == SongPulse.Evidence.TOO_FEW_BEATS)
                            songA.at(hook.startMs, hook.startMs - typical.outLeadMs, hook.endMs)
                        else it
                    }
                    pulse.takeIf { it.usable(requirePeak = false) && (!it.peakJitterMs.isFinite() || it.peakJitterMs <= limit) }
                        ?.let { anchor to it }
                }.take(MARRIED_ANCHORS)
            } else {
                CraftAnchors.outgoing(out, tease, carry, context.outEnd, absoluteExitFloor(out) - carry * context.outBar)
                    .filter { it.startMs - typical.outLeadMs >= exitFloor }
                    .mapNotNull { a ->
                        songA.at(a.startMs, a.startMs - typical.outLeadMs, a.startMs + carry * context.outBar)
                            .takeIf { if (relaxed) it.usableRelaxed() else it.usable() }?.let { a to it }
                    }
                    .filter { moments == null || moments.leaves(it.first.startMs) }
                    .let { all -> if (moments != null) all else
                        all.filter { it.first.startMs >= landingFloor - carry * context.outBar }.ifEmpty { all } }
                    .let { all -> if (moments != null) all else
                        all.filter { it.first.startMs >= routineFloor }.ifEmpty { all } }
                    .let { all -> all.filter { beforeFade(it.first.startMs + carry * context.outBar) }.ifEmpty { all } }
                    .take(MARRIED_ANCHORS)
            }
            if (isHook) {
                ht?.stage = "landing"
                if (flooredHooks.isEmpty()) ht?.hit("hooks-below-floor")
                else if (pulsesOut.isEmpty()) ht?.hit("hooks-pulse")
            }
            // HOOK_BUILD_DROP only: a build landing's tease legitimately traverses B's quiet
            // intro into its DROP (the verified DROP with positive build tension), so the
            // silent-intro end drops for the hook; every other craft move keeps the ordinary
            // opening floor (silent intro, recommended cue and decode start together).
            val inAnchors = CraftAnchors.incoming(incoming, tease)
            val craftCueFloor = if (isHook)
                maxOf(incoming.recommendedCueInMs, request.inDecodeRangeMs?.startMs ?: 0L)
            else context.baseInFloor
            val inFloored = inAnchors.filter { it.startMs - typicalTeaseInLeadMs >= craftCueFloor &&
                (moments == null || moments.lands(it.startMs)) }
            val pulsesIn = inFloored
                .filter { CraftPlanner.landing(incoming, it, kind, trace) }
                .mapNotNull { b ->
                    songB.at(b.startMs, b.startMs - typical.inLeadMs, b.startMs + carry * context.incomingBar)
                        .takeIf { if (relaxed) it.usableRelaxed() else it.usable() }?.let { b to it }
                }.take(MARRIED_ANCHORS)
            if (isHook && pulsesIn.isEmpty()) {
                ht?.hit(if (inFloored.isEmpty()) "landings-below-floor" else "landings-pulse")
            }
            val blocked = pulsesOut.associate { (a, _) -> a to request.outgoingPhraseAt(a.startMs + carry * context.outBar).exitBlocked }
            val sungOut = out.sungSpans(request.lyricsOut)
            val sungIn = incoming.sungSpans(request.lyricsIn)
            val plans = buildList {
                val pairs = pulsesOut.flatMap { (a, pulseA) -> pulsesIn.map { (b, pulseB) -> Triple(a, b, pulseA to pulseB) } }
                    .sortedByDescending { (a, b, _) -> a.score + b.score - if (blocked[a] == true) .3 else 0.0 }
                if (isHook && pairs.isNotEmpty()) ht?.stage = "pairs"
                for ((a, b, pulses) in pairs) {
                    if (size >= MARRIED_PLANS || budget.remaining() <= 0) break
                    val pulseA = pulses.first
                    val pulseB = pulses.second
                    val hook = hooks.firstOrNull { it.startMs == a.startMs }
                    val bpmA = hook?.let { 240000.0 * it.bars / (it.endMs - it.startMs) } ?: pulseA.bpm
                    // Pre-roll clamped to the runway both decks actually have above their
                    // floors (cue floor for B, exit floors for A), so a late landing or an
                    // early loop keeps its hook with a shorter muffled entry.
                    val hookBeatIdx = if (isHook && hook != null) out.beatsMs.indexOf(hook.exitBeatMs) else -1
                    val prerollBars = if (isHook && hook != null) {
                        val landingBeatIdx = incoming.beatsMs.indexOfFirst { it >= pulseB.beatAtMs }
                        val cueFloorIdx = incoming.beatsMs.indexOfFirst { it >= craftCueFloor }
                        val availB = if (landingBeatIdx >= 0 && cueFloorIdx >= 0)
                            (landingBeatIdx - tease * 4 - cueFloorIdx) / 4 else 0
                        val exitFloorIdx = out.beatsMs.indexOfFirst { it >= maxOf(exitFloor, structurelessFloor) }
                        val availA = if (hookBeatIdx >= 0 && exitFloorIdx >= 0)
                            (hookBeatIdx - exitFloorIdx) / 4 else 0
                        minOf(HOOK_PREROLL_BARS, availB, availA).coerceIn(0, HOOK_PREROLL_BARS)
                    } else 0
                    val timing = if (isHook) MarriedTiming.hookPreroll(bpmA, pulseB.bpm, tease, prerollBars)
                        else MarriedTiming.of(bpmA, pulseB.bpm, tease, carry, shortMask)
                    if (timing == null) {
                        if (isHook) ht?.hit("pair-timing")
                        continue
                    }
                    if (looping && abs(timing.ratio - pulseB.bpm / bpmA) > .001) {
                        if (isHook) ht?.hit("pair-ratio")
                        continue
                    }
                    // Exit stays on the loop's beat grid; a dip-shifted cut point moves only the
                    // loop bounds (choreography below), so the first pass plays naturally
                    // from the beat and every repeat lands back on the grid. Hook-and-drop
                    // enters prerollBars earlier on the same grid: B is already audible
                    // (muffled) while A plays forward into the loop, then opens over the loop.
                    val hookExit = hook?.let { h ->
                        if (isHook) {
                            if (hookBeatIdx >= 4 * prerollBars) out.beatsMs[hookBeatIdx - 4 * prerollBars] else null
                        } else h.exitBeatMs
                    }
                    if (isHook && hook != null && hookExit == null) {
                        ht?.hit("pair-hook-preroll")
                        continue
                    }
                    val exit = hookExit ?: (pulseA.beatAtMs.roundToLong() - timing.outLeadMs)
                    val cue = pulseB.beatAtMs.roundToLong() - timing.inLeadMs
                    // Under a loud A, B does not start from a mellow intro: it is teased from its groove, as in a blend.
                    // A hook build is the exception by design: B's quiet build bars are the runway the
                    // landing gate verified (DROP with positive build tension), muffled under A's loop.
                    val groove = context.candidateGroove
                    val mellowStart = !isHook && groove != null && cue < minOf(groove, context.baseInFloor + 4 * context.incomingBar) &&
                        (context.outLocalEnergy(exit) ?: .7) >= .55
                    // Same short-circuit as the combined gate it names: the budget is acquired
                    // only when every placement condition already passed.
                    val pairGate = when {
                        exit < maxOf(exitFloor, structurelessFloor) -> "pair-exit-floor"
                        (hook?.endMs ?: (exit + timing.outSpanMs)) > context.outEnd -> "pair-hook-end"
                        cue < craftCueFloor -> "pair-cue-floor"
                        mellowStart -> "pair-mellow"
                        cue + timing.inSpanMs + runway > context.inEnd -> "pair-in-runway"
                        else -> null
                    }
                    if (pairGate != null || !budget.tryAcquire()) {
                        if (isHook) ht?.hit(pairGate ?: "pair-budget")
                        continue
                    }
                    val clock = timing.clock
                    // Riser chop: repeats shorten over the build only on a verified rising
                    // landing (the same DROP + positive tension + sub-rise evidence the hook
                    // landing gate already requires); every other plan keeps steady repeats.
                    val riserLens = if (isHook && hook != null) {
                        val payoff = incoming.craft?.payoffs?.firstOrNull { it.bar == b.bar }
                        if (payoff?.kind == PayoffKind.DROP && payoff.buildTension > 0f && payoff.subRiseDb >= 5.6f) {
                            val beatSec = (hook.endMs - hook.startMs) / 1000.0 / (4.0 * hook.bars)
                            MarriedTiming.riserChopLensBeats(tease * 4).map { it * beatSec }
                                .takeIf { it.isNotEmpty() }
                        } else null
                    } else null
                    val tempo = move.copy(outgoingRate = timing.ratio, incomingRate = 1 / timing.ratio,
                        blendTempoClock = clock, tempoGlide = timing.glide,
                        outgoingLoopStartSec = hook?.startMs?.div(1000.0), outgoingLoopEndSec = hook?.endMs?.div(1000.0),
                        outgoingLoopStartMixSec = hook?.let {
                            if (isHook) clock.mixTimeAtAdvance(DeckTarget.OUT, prerollBars * 240.0 / bpmA) else 0.0
                        },
                        loopRepeatLensSec = riserLens,
                        outgoingLoopReleaseMixSec = hook?.let { clock.releaseSeconds })
                    val plan = TransitionPlanV1(
                        planId = "plan-${request.generation}-${recipe.id}-${kind.name.lowercase()}-$exit-$cue-${timing.releaseMs}",
                        generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
                        outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
                        mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
                        frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + timing.strikeMs,
                        overlapDurationMs = timing.releaseMs, barDurationMs = timing.barMs,
                        tempoKnots = listOf(TempoKnot(0, exit, bpmA),
                            TempoKnot(timing.strikeMs, exit + timing.outLeadMs, bpmA * clock.rate(DeckTarget.OUT, timing.strikeMs / 1000.0)),
                            TempoKnot(timing.releaseMs, exit + timing.outSpanMs, bpmA * clock.rate(DeckTarget.OUT, timing.releaseMs / 1000.0))).distinctBy { it.mixTimeMs },
                        recipeId = recipe.id, recipeName = kind.displayName ?: move.technique.displayName, recipeDescription = recipe.description,
                        hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot,
                        lastPhraseDownbeatMs = pulseA.beatAtMs.roundToLong(),
                        recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0, "incomingBeatSec" to inBeatSec,
                            "overlapBars" to (tease + carry + prerollBars).toDouble(),
                            "teaseBars" to tease.toDouble(), "carryBars" to carry.toDouble(),
                            "prerollBars" to prerollBars.toDouble()),
                        choreography = tempo,
                        placementReasons = listOfNotNull(
                            if (isHook) "$kind: B enters muffled $HOOK_PREROLL_BARS bars before A's loop, teased $tease bars to its drop, A carried $carry bars"
                            else "$kind: B teased $tease bars, lands on its phrase, A carried $carry bars",
                            CandidateGenerator.ENTRY_GROOVE_TAG.takeIf { groove != null && abs(pulseB.beatAtMs - groove) <= 40 }))
                    // Same key, vocal and bass handling as every other blend.
                    val frozen = MusicalEventAlignment.freeze(plan, out, incoming)
                    // Strict pass: maximum grid lag over the overlap, as before. Relaxed pass
                    // (second pass only, unlooped): 80th-percentile lag, no run of four or more
                    // consecutive coincidences beyond the limit, and no steady signed drift
                    // from the first beats to the last — isolated stray detections pass,
                    // a bar of drifting kicks does not. Looped moves keep the maximum even
                    // when relaxed: the same slice beats repeat every cycle.
                    // The relaxed pass also plays through a break the detector lost (see SongPulse.throughBreaks).
                    val signedLags = AcousticMixVerifier.gridKickLags(lagRequest, frozen)
                    val lagRefused = if (!relaxed || looping) {
                        signedLags.maxOfOrNull { abs(it) }?.let { it > limit } == true
                    } else {
                        val absLags = signedLags.map { abs(it) }.sorted()
                        val lagP80 = absLags.getOrNull(((absLags.size - 1) * .8).toInt())
                        var run = 0
                        var longestRun = 0
                        for (lag in signedLags) {
                            if (abs(lag) > limit) {
                                run++
                                if (run > longestRun) longestRun = run
                            } else run = 0
                        }
                        val edge = minOf(4, signedLags.size)
                        val drift = if (edge > 0)
                            signedLags.takeLast(edge).average() - signedLags.take(edge).average()
                        else 0.0
                        (lagP80 != null && lagP80 > limit) || longestRun >= 4 || abs(drift) > limit
                    }
                    if (lagRefused) {
                        if (isHook) ht?.hit("pair-beat-lag")
                        continue
                    }
                    // A full blend parts the voices wherever the lyrics say both sing, as the ranker counts them.
                    val mask = if (kind == CraftMove.MARRIED) TeaseMaskResolver.resolve(out, incoming, frozen, sungOut, sungIn)
                        else TeaseMaskResolver.resolve(out, incoming, frozen)
                    // Spec eligibility, not a blanket mask ban. Stage 4 hard gates:
                    // CROSSING_FILTERS_8 requires "no GROOVE_CLASH; bothVocalSec <= 0.8 s",
                    // PHRASE_LOOP_CARRY forbids only "B sings heavily in run-up, mid-phrase
                    // loop cut, key clash, or cooldown" (its vocal gate is the run-up check
                    // in CraftPlanner.landing), and Tier 2 (bothVocalSec > 1.2 s) prescribes
                    // attenuating the secondary vocal band inside the blend -- for
                    // HOOK_BUILD_DROP a "Warm Muffled LPF (950 Hz -> 1,800 Hz) on Deck B ...
                    // so B's vocal sits recognizably muffled beneath A's looping ad-lib".
                    // CraftCurves implements exactly those dips, so a vocal mask disqualifies
                    // only CROSSING_FILTERS_8; key and groove exclusions are unchanged.
                    if (!floor && (mask.keyClash || mask.grooveClash ||
                            (mask.vocalClash && kind == CraftMove.CROSSING_FILTERS))) {
                        if (isHook) {
                            if (mask.keyClash) ht?.hit("mask-key")
                            if (mask.grooveClash) ht?.hit("mask-groove")
                        }
                        continue
                    }
                    if (mask.keyClash && mask.grooveClash && tease > 4) {
                        shortMask = true
                        continue
                    }
                    if (tease == 4 && gap > MarriedTiming.TIGHT_GAP && !(mask.keyClash && mask.grooveClash)) continue
                    val masked = requireNotNull(frozen.choreography).copy(craft = requireNotNull(tempo.craft).copy(mask = mask))
                    val shaped = harmonicAndBass(request, frozen.copy(choreography = masked), masked,
                        timing.strikeMs, timing.releaseMs)
                    if (shaped == null) {
                        if (isHook) ht?.hit("harmonic-bass")
                        continue
                    }
                    if (isHook) {
                        ht?.stage = "generated"
                        ht?.hit("generated")
                    }
                    add(stampAudibleExposure(shaped, request, context.baseInFloor, context.incomingBar))
                }
            }
            result += plans
        }
        return result
    }

    /** Runway shortfall at a collapse that is rounding, not music: under half a beat and never above 250 ms. */
    internal fun subBeatRunwayToleranceMs(beatMs: Double): Double = minOf(beatMs * 0.5, 250.0)

    /**
     * Whether the blend needs an artificial outro loop. A runway only a sub-beat short of the blend, while the blend
     * still ends inside A, is played through naturally instead of stretching A with a loop.
     */
    internal fun needsOutroLoop(naturalRunwayMs: Double, neededRunwayMs: Double, endsInsideA: Boolean, beatMs: Double): Boolean =
        naturalRunwayMs + (if (endsInsideA) subBeatRunwayToleranceMs(beatMs) else 0.0) < neededRunwayMs

    /** A closing fade that measurement confirms: where it starts and how long it stays above -60 LUFS. */
    internal class NaturalFade(val startMs: Long, val audibleTailMs: Long)

    /**
     * A song's own closing fade, only when measured loudness proves it. The short-term LUFS curve has to fall
     * every second from one point all the way to the end of the audible part, finish at least 6 dB under the
     * song's loud body, and have dropped at least 6 dB on the way (10 dB and 12 dB when the audible tail is
     * under 5 s). Labels alone never qualify (flat endings with a late dip, mid-song dips and plain quiet outros
     * are not fades). The returned start is the centre of the last plateau window before that unbroken fall,
     * strictly inside the audible end, with at least 2 s of tail after it and before the 550 ms PCM reserve.
     */
    internal fun naturalFade(track: TrackAnalysisV3): NaturalFade? {
        val curve = track.shortTermLufsCurve
        if (curve.size < 8) return null
        val body = track.loudSectionP90Lufs.toDouble().takeIf { it.isFinite() } ?: return null
        val safeEnd = TrackSignalOps.safeOutEndMs(track)
        if (safeEnd <= NATURAL_FADE_MIN_TAIL_MS) return null
        fun level(i: Int): Double = curve[i].toDouble().takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        var last = minOf(curve.lastIndex, ((safeEnd - LUFS_WINDOW_CENTRE_MS) / 1_000L).toInt())
        while (last > 0 && level(last) < NATURAL_FADE_AUDIBLE_LUFS) last--
        if (last < 3) return null
        var first = last
        while (first > 0 && level(first - 1).isFinite() && level(first - 1) - level(first) >= NATURAL_FADE_FALL_STEP_DB) first--
        if (last - first < 2) return null
        val closing = level(last)
        val drop = level(first) - closing
        // The fall starts at the centre of the last plateau window [first, first + 3 s].
        val start = LUFS_WINDOW_CENTRE_MS + 1_000L * first
        if (start < track.durationMs / 2) return null
        val audibleEnd = minOf(safeEnd, 1_000L * last + 3_000L)
        val tail = audibleEnd - start
        // naturalFadeOuts() ends at safeEnd - PCM reserve; never return a fade it would silently drop.
        if (start >= safeEnd || tail < NATURAL_FADE_MIN_TAIL_MS ||
            safeEnd - NATURAL_FADE_PCM_RESERVE_MS - start < NATURAL_FADE_MIN_TAIL_MS) return null
        // Under 5 s of tail only a steep, deep fall counts; a mild 3 s chord decay is not a fade.
        val short = tail < NATURAL_FADE_SHORT_TAIL_MS
        val minDrop = if (short) NATURAL_FADE_SHORT_MIN_DROP_DB else NATURAL_FADE_LONG_MIN_DROP_DB
        val minClosingDrop = if (short) NATURAL_FADE_SHORT_MIN_CLOSING_DROP_DB else NATURAL_FADE_MIN_DROP_DB
        if (drop < minDrop || closing > minOf(body - minClosingDrop, NATURAL_FADE_MAX_CLOSING_LUFS)) return null
        // A fade falls in a line. A last chord that rings out holds its level and then drops: the song ends, and the
        // blend belongs before it.
        val n = last - first + 1
        val midX = (n - 1) / 2.0
        val midY = (first..last).sumOf { level(it) } / n
        val xy = (first..last).sumOf { (it - first - midX) * (level(it) - midY) }
        val xx = (0 until n).sumOf { (it - midX) * (it - midX) }
        val yy = (first..last).sumOf { (level(it) - midY) * (level(it) - midY) }
        if (xy / xx > -NATURAL_FADE_MIN_SLOPE_DB || xy * xy / (xx * yy) < NATURAL_FADE_MIN_LINEARITY) return null
        return NaturalFade(start, tail)
    }

    /** B already comes up by itself: its level rises 6 dB at its first section edge, or it opens quiet and builds. */
    private fun risesNaturally(track: TrackAnalysisV3, cue: Long, edge: Long?): Boolean {
        if (edge != null) {
            val before = track.shortTermLufsAt(edge - LUFS_WINDOW_CENTRE_MS)
            val after = track.shortTermLufsAt(edge + LUFS_WINDOW_CENTRE_MS)
            if (before != null && after != null && after - before >= NATURAL_FADE_MIN_DROP_DB) return true
        }
        val opening = track.shortTermLufsAt(cue + 2_000L) ?: return false
        val later = track.shortTermLufsAt(cue + 5_000L) ?: return false
        return opening < track.loudSectionP90Lufs - 8.0 && later > opening
    }

    /**
     * A's recorded fade plays untouched at its own speed (no filters, no tempo change, no loop) while B's opening
     * sits under it, so B's first section edge lands as A finishes. B comes in at full level when it already rises
     * by itself, else over a 2 s equal-power fade; A gets a reverb send only when its audible tail is under 5 s.
     * Dropped when the overlap would be under 2 s.
     */
    private fun naturalFadeOuts(request: PlannerRequest, context: PlacementContext,
        recipe: RecipeCatalogEntry): List<TransitionPlanV1> {
        val out = context.out
        val incoming = context.incoming
        val fade = naturalFade(out) ?: return emptyList()
        if (incoming.bpm <= 1.0 || context.outBar <= 0L) return emptyList()
        val end = context.outEnd
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(out), request.outDecodeRangeMs?.startMs ?: 0)
        val cue = context.baseInFloor
        val start = maxOf(fade.startMs, exitFloor)
        val edge = incoming.structure.sections.map { it.startMs }.filter { it > cue + 1_000L }.minOrNull()
        val body = out.loudSectionP90Lufs.toDouble().takeIf { it.isFinite() }
        var overlap = minOf(end - start, NATURAL_FADE_MAX_OVERLAP_MS)
        var exit = if (body != null && (out.shortTermLufsAt(start + overlap) ?: Double.POSITIVE_INFINITY) <= body - 10.0) {
            start
        } else {
            end - overlap
        }
        var landsOnEdge = false
        if (edge != null && edge - cue in NATURAL_FADE_MIN_TAIL_MS..overlap) {
            val edgeOverlap = edge - cue
            val startEndLevel = out.shortTermLufsAt(start + edgeOverlap)
            val endStartLevel = out.shortTermLufsAt(end - edgeOverlap)
            if (body != null && startEndLevel != null && startEndLevel <= body - 10.0) {
                overlap = edgeOverlap
                exit = start
                landsOnEdge = true
            } else if (body == null || endStartLevel == null || endStartLevel >= body - 6.0) {
                overlap = edgeOverlap
                exit = end - edgeOverlap
                landsOnEdge = true
            }
        }
        if (overlap < NATURAL_FADE_MIN_TAIL_MS) return emptyList()
        val inBeatSec = 60.0 / incoming.bpm
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, deckBAutoTrimDb = trim)
        val runway = (1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec))).roundToLong()
        if (cue + overlap + runway > context.inEnd) return emptyList()
        val shortTail = fade.audibleTailMs < NATURAL_FADE_SHORT_TAIL_MS
        val risesAlone = risesNaturally(incoming, cue, edge.takeIf { landsOnEdge })
        // One bass at a time: it changes hands where A's has faded to the level of B's, so the low end never drops out,
        // and 2.5 s before the end if it never gets there.
        val latestSwap = maxOf(NATURAL_BASS_EARLIEST_MS, overlap - NATURAL_BASS_LATEST_BEFORE_END_MS).coerceAtMost(overlap)
        val bassSwap = (NATURAL_BASS_EARLIEST_MS..latestSwap step 100L).firstOrNull { at ->
            val bassA = out.bassAt(exit + at) ?: return@firstOrNull false
            val bassB = incoming.bassAt(cue + at) ?: return@firstOrNull false
            bassA <= bassB + trim
        } ?: latestSwap
        // The strike must sit strictly inside the overlap: B's first section edge, or B's first moments.
        val strikeMs = if (landsOnEdge) overlap - 100L else 100L
        val plan = TransitionPlanV1(
            planId = "plan-${request.generation}-${recipe.id}-natural-fade-$exit-$cue-$overlap",
            generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
            outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
            mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + strikeMs, overlapDurationMs = overlap,
            barDurationMs = context.outBar,
            tempoKnots = listOf(TempoKnot(0, exit, out.bpm), TempoKnot(overlap, exit + overlap, out.bpm)),
            recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
            hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = fade.startMs,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0, "incomingBeatSec" to inBeatSec,
                "overlapBars" to overlap.toDouble() / context.outBar,
                "naturalFadeOut" to 1.0,
                "naturalFadeShortTail" to (if (shortTail) 1.0 else 0.0),
                "naturalFadeBassSwapSec" to bassSwap / 1000.0,
                "naturalFadeInB" to (if (risesAlone) 0.0 else 1.0)),
            choreography = move,
            placementReasons = listOf("Natural fade-out: A's own fade plays untouched, B enters under it"))
        return listOf(stampAudibleExposure(plan, request, context.baseInFloor, context.incomingBar))
    }

    /**
     * Both tracks finished analysis but one has no usable beat grid. If A carries a measured closing
     * fade, hand over under it at native speed without beat-matching (dry, floor); otherwise play
     * the cheapest real transition that needs no grid: a restrained equal-power crossfade (S5
     * Simple fade) ending at A's content end. Only when even that has no room (or its recipe is
     * excluded) is this a typed LOW_GRID_CONFIDENCE refusal.
     */
    private fun gridlessPortfolio(request: PlannerRequest, catalog: List<RecipeCatalogEntry>): TransitionPortfolio {
        fun allowed(entry: RecipeCatalogEntry): Boolean = entry.enabled &&
            entry.abruptness != AbruptnessClass.ABRUPT && entry.id !in request.excludedRecipeIds &&
            ForbiddenFxGuard.refusal(entry) == null && ForbiddenFxGuard.modeRefusal(request.djLevel, entry.id) == null
        val recipe = catalog.firstOrNull { allowed(it) && it.id == DjTechnique.PHRASE_BLEND.trueDjRecipeId }
        if (recipe != null) {
            val fades = gridlessNaturalFadeOut(request, recipe)
            if (fades.isNotEmpty()) return TransitionPortfolio(fades.map { plan ->
                plan.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, recipe.id))
            })
        }
        val crossfadeRecipe = catalog.firstOrNull {
            allowed(it) && it.id == DjTechnique.CLEAN_PHRASE_HANDOVER.trueDjRecipeId
        }
        if (crossfadeRecipe != null) {
            val crossfades = gridlessFallbackCrossfade(request, crossfadeRecipe)
            if (crossfades.isNotEmpty()) return TransitionPortfolio(crossfades.map { plan ->
                plan.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, crossfadeRecipe.id))
            })
        }
        return TransitionPortfolio(emptyList(), RefusalReason.LOW_GRID_CONFIDENCE, "no_usable_beat_grid")
    }

    /**
     * Gridless pairs whose outgoing track has no measured closing fade still get a real transition:
     * a restrained equal-power crossfade (S5 Simple fade) ending at A's content end, B entering at
     * its opening cue. No beat grid is used: a nominal 2 s bar keeps the plan shape, both decks run
     * at native speed, no stems, no filters, no loops. Bold/creative moves stay declined; only the
     * no-mix outcome goes.
     */
    private fun gridlessFallbackCrossfade(request: PlannerRequest, recipe: RecipeCatalogEntry): List<TransitionPlanV1> {
        val out = request.outTrack
        val incoming = request.inTrack
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) -
            NATURAL_FADE_PCM_RESERVE_MS
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) -
            NATURAL_FADE_PCM_RESERVE_MS
        if (outEnd <= 0L || inEnd <= 0L) return emptyList()
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(out), request.outDecodeRangeMs?.startMs ?: 0)
        val openingFloor = maxOf(incoming.silentIntroEndMs, request.inDecodeRangeMs?.startMs ?: 0)
        val cue = maxOf(openingFloor, incoming.recommendedCueInMs)
        if (cue >= inEnd) return emptyList()
        val barMs = 2_000L
        val inBeatSec = if (incoming.bpm > 1.0) 60.0 / incoming.bpm else barMs / 4_000.0
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val move = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER, deckBAutoTrimDb = trim, beatMatched = false)
        val runway = (1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec))).roundToLong()
        val room = minOf(outEnd - exitFloor, inEnd - cue - runway)
        if (room < barMs) return emptyList()
        val overlap = minOf(GRIDLESS_CROSSFADE_MAX_MS, room)
        // The fade ends at A's content end. If A still carries measured phrase/downbeat marks,
        // start on the last one within a nominal bar of the target (a phrase-safe point).
        val target = outEnd - overlap
        val marks = (out.structure.phrases.map { it.timeMs } + out.downbeatsMs)
            .filter { it in exitFloor..target && target - it <= barMs }
        val exit = marks.maxOrNull() ?: target
        val release = outEnd - exit
        if (exit < exitFloor || release < barMs || exit + release > outEnd) return emptyList()
        if (cue + release + runway > inEnd) return emptyList()
        val plan = TransitionPlanV1(
            planId = "plan-${request.generation}-${recipe.id}-gridless-crossfade-$exit-$cue-$release",
            generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
            outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
            mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + release / 2, overlapDurationMs = release,
            barDurationMs = barMs,
            tempoKnots = listOf(TempoKnot(0, exit, out.bpm), TempoKnot(release, exit + release, out.bpm)),
            recipeId = recipe.id, recipeName = recipe.displayName, recipeDescription = recipe.description,
            hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = null,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0, "incomingBeatSec" to inBeatSec,
                "overlapBars" to release.toDouble() / barMs, "gridlessCrossfade" to 1.0),
            choreography = move, isFloor = true,
            placementReasons = listOf("Gridless fallback: equal-power crossfade ending at A's content end"),
        )
        return listOf(stampAudibleExposure(plan, request, cue, TrackSignalOps.barDurationMs(incoming)))
    }

    /**
     * A's own measured fade plays untouched while B enters under it, both at native speed. Unlike
     * [naturalFadeOuts], neither track needs a beat grid, so the nominal bar is a non-beatmatched 2 s.
     */
    private fun gridlessNaturalFadeOut(request: PlannerRequest, recipe: RecipeCatalogEntry): List<TransitionPlanV1> {
        val out = request.outTrack
        val incoming = request.inTrack
        val fade = naturalFade(out) ?: return emptyList()
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) -
            NATURAL_FADE_PCM_RESERVE_MS
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) -
            NATURAL_FADE_PCM_RESERVE_MS
        if (outEnd <= 0L || inEnd <= 0L) return emptyList()
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(out), request.outDecodeRangeMs?.startMs ?: 0)
        val openingFloor = maxOf(incoming.silentIntroEndMs, request.inDecodeRangeMs?.startMs ?: 0)
        val cue = maxOf(openingFloor, incoming.recommendedCueInMs)
        if (cue >= inEnd) return emptyList()
        val start = maxOf(fade.startMs, exitFloor)
        if (start >= outEnd) return emptyList()
        val edge = incoming.structure.sections.map { it.startMs }.filter { it > cue + 1_000L }.minOrNull()
        val body = out.loudSectionP90Lufs.toDouble().takeIf { it.isFinite() }
        var overlap = minOf(outEnd - start, NATURAL_FADE_MAX_OVERLAP_MS)
        var exit = if (body != null && (out.shortTermLufsAt(start + overlap) ?: Double.POSITIVE_INFINITY) <= body - 10.0) {
            start
        } else {
            outEnd - overlap
        }
        var landsOnEdge = false
        if (edge != null && edge - cue in NATURAL_FADE_MIN_TAIL_MS..overlap) {
            val edgeOverlap = edge - cue
            val startEndLevel = out.shortTermLufsAt(start + edgeOverlap)
            val endStartLevel = out.shortTermLufsAt(outEnd - edgeOverlap)
            if (body != null && startEndLevel != null && startEndLevel <= body - 10.0) {
                overlap = edgeOverlap
                exit = start
                landsOnEdge = true
            } else if (body == null || endStartLevel == null || endStartLevel >= body - 6.0) {
                overlap = edgeOverlap
                exit = outEnd - edgeOverlap
                landsOnEdge = true
            }
        }
        if (overlap < NATURAL_FADE_MIN_TAIL_MS) return emptyList()
        val barMs = 2_000L
        val inBeatSec = if (incoming.bpm > 1.0) 60.0 / incoming.bpm else barMs / 4_000.0
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val move = Vc108Choreography(DjTechnique.PHRASE_BLEND, deckBAutoTrimDb = trim, beatMatched = false)
        val runway = (1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec))).roundToLong()
        if (cue + overlap + runway > inEnd) return emptyList()
        if (exit < exitFloor || exit + overlap > outEnd) return emptyList()
        val shortTail = fade.audibleTailMs < NATURAL_FADE_SHORT_TAIL_MS
        val risesAlone = risesNaturally(incoming, cue, edge.takeIf { landsOnEdge })
        val latestSwap = maxOf(NATURAL_BASS_EARLIEST_MS, overlap - NATURAL_BASS_LATEST_BEFORE_END_MS).coerceAtMost(overlap)
        val bassSwap = (NATURAL_BASS_EARLIEST_MS..latestSwap step 100L).firstOrNull { at ->
            val bassA = out.bassAt(exit + at) ?: return@firstOrNull false
            val bassB = incoming.bassAt(cue + at) ?: return@firstOrNull false
            bassA <= bassB + trim
        } ?: latestSwap
        val strikeMs = if (landsOnEdge) overlap - 100L else 100L
        val plan = TransitionPlanV1(
            planId = "plan-${request.generation}-${recipe.id}-natural-fade-$exit-$cue-$overlap",
            generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
            outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
            mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + strikeMs, overlapDurationMs = overlap,
            barDurationMs = barMs,
            tempoKnots = listOf(TempoKnot(0, exit, out.bpm), TempoKnot(overlap, exit + overlap, out.bpm)),
            recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
            hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = fade.startMs,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0, "incomingBeatSec" to inBeatSec,
                "overlapBars" to overlap.toDouble() / barMs,
                "naturalFadeOut" to 1.0,
                "naturalFadeShortTail" to (if (shortTail) 1.0 else 0.0),
                "naturalFadeBassSwapSec" to bassSwap / 1000.0,
                "naturalFadeInB" to (if (risesAlone) 0.0 else 1.0)),
            choreography = move, isFloor = true,
            placementReasons = listOf("Natural fade-out: A's own fade plays untouched, B enters under it"))
        return listOf(stampAudibleExposure(plan, request, cue, TrackSignalOps.barDurationMs(incoming)))
    }

    /** An instrumental outro label can end before a final sung line. Keep the piano entrance
     * and the planned bass exchange; offer the natural ending as a second possible release. */
    private fun vocalCodaOverIntro(request: PlannerRequest, context: PlacementContext, plan: TransitionPlanV1): TransitionPlanV1? {
        val move = plan.choreography ?: return null
        if (move.outgoingLoopStartSec != null || move.incomingLoopStartSec != null || move.bedCarry != null) return null
        val out = context.out
        val incoming = context.incoming
        val shortEnd = plan.frozenExitMs + plan.overlapDurationMs
        val end = TrackSignalOps.safeOutEndMs(out)
        if (end - shortEnd !in context.outBar / 4..4 * context.outBar) return null
        // The deck may read past the audible ending while its send decays. Reserve physical PCM.
        if (end + 550 > minOf(out.durationMs, request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE)) return null
        val release = end - plan.frozenExitMs
        val pianoEnd = plan.frozenEntryMs + release
        val inBeatSec = plan.recipeParams.getValue("incomingBeatSec")
        if (pianoEnd + 1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec)) > context.inEnd) return null
        val backing = loopVocalEvidence(incoming, plan.frozenEntryMs, pianoEnd) ?: return null
        if (backing.peak >= .4f || incoming.lyricSpans.any { it.startMs < pianoEnd && it.endMs > plan.frozenEntryMs }) return null

        val tail = loopVocalEvidence(out, shortEnd, end) ?: return null
        if (tail.peak < TrackSignalOps.VOCAL_MID_LINE_THRESHOLD) return null
        val frame = TrackSignalOps.VOCAL_FRAME_MS
        val lastSung = (end / frame * frame downTo shortEnd step frame).firstOrNull { at ->
            (TrackSignalOps.vocalAtMs(out, at) ?: 0f) >= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        } ?: return null
        val precedingBeat = TrackSignalOps.meanVocalInWindow(out, lastSung - context.outBar / 4, lastSung)
        if (precedingBeat == null || precedingBeat < .4f || end - lastSung > context.outBar) return null

        return plan.copy(planId = "${plan.planId}-coda", overlapDurationMs = release,
            tempoKnots = listOf(plan.tempoKnots.first(), TempoKnot(release, end, out.bpm)),
            recipeParams = plan.recipeParams + ("overlapBars" to release.toDouble() / context.outBar),
            choreography = move.copy(outgoingCodaEndMs = (lastSung + frame).coerceAtMost(end) - plan.frozenExitMs,
                melodySwap = false), acousticVerification = null)
    }

    /** Let the tracks keep their own clocks when one deck supplies a sparse lead-in or coda.
     * Anchor on source events, not an arbitrary number of bars followed by a one-beat cut. */
    private fun sparsePhraseBridges(request: PlannerRequest, context: PlacementContext,
        recipe: RecipeCatalogEntry): List<TransitionPlanV1> = buildList {
        val a = context.out
        val b = context.incoming
        if (minOf(a.gridConfidence, b.gridConfidence) < TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE) return@buildList
        val aBar = context.outBar
        val bBar = context.incomingBar
        val aEnd = TrackSignalOps.safeOutEndMs(a)
        if (aEnd + 550 > minOf(a.durationMs, request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE)) return@buildList
        val endingLabel = TrackSignalOps.sectionAt(a, aEnd)?.type in
            setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.INSTRUMENTAL)
        // Section analysis can stop at the last regularly spaced bar, before the closing breath.
        val measuredEnding = a.structure.sections.lastOrNull()?.endMs?.let { it in aEnd - aBar..aEnd } == true &&
            a.breathPocketsMs.any { it.startMs in aEnd - aBar / 2..aEnd - 80 && it.endMs >= aEnd }
        if (!endingLabel && !measuredEnding) return@buildList
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(a), TrackSignalOps.exitFloorMs(a), request.outDecodeRangeMs?.startMs ?: 0)
        val bBeatSec = 60.0 / b.bpm
        val trim = (a.loudSectionP90Lufs - b.loudSectionP90Lufs).takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val native = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER, deckBAutoTrimDb = trim)
        val runway = 1000 * maxOf(8 * bBeatSec, native.trimRecoverySeconds(bBeatSec))
        val label = TrackSignalOps.firstChorusOrDropMs(b) ?: return@buildList
        if (label !in context.baseInFloor..context.inEnd) return@buildList

        fun addBridge(start: Long, end: Long, entry: Long, hold: Long, strike: Long, sparse: DeckTarget, sungUntil: Long? = null) {
            val release = end - start
            if (start < exitFloor || hold !in 0 until strike || strike >= release ||
                entry < context.baseInFloor || entry + release - hold + runway > context.inEnd ||
                !TrackSignalOps.entryStrictAllowed(b, entry, false)) return
            val move = native.copy(sparseBridgeDeck = sparse, outgoingCodaEndMs = sungUntil?.minus(start))
            add(stampAudibleExposure(MusicalEventAlignment.freeze(TransitionPlanV1(
                planId = "plan-${request.generation}-${recipe.id}-sparse-bridge-$start-$entry",
                generation = request.generation, outTrackId = a.trackId, inTrackId = b.trackId,
                outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
                mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
                frozenExitMs = start, frozenEntryMs = entry, swapDownbeatMs = start + strike,
                overlapDurationMs = release, barDurationMs = aBar,
                tempoKnots = listOf(TempoKnot(0, start, a.bpm), TempoKnot(release, end, a.bpm)),
                recipeId = recipe.id, recipeName = native.technique.displayName, recipeDescription = recipe.description,
                hasNoStemVariant = true, incomingKeyCamelot = b.keyCamelot,
                recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to hold / 1000.0,
                    "incomingBeatSec" to bBeatSec, "overlapBars" to release.toDouble() / aBar),
                choreography = move, placementReasons = listOf("Sparse ${sparse.name.lowercase()} phrase bridge"),
            ), a, b), request, context.baseInFloor, bBar))
        }

        // A's closing vocal over B's real opening (which may already have a groove).
        val opening = context.incomingMarks.firstOrNull { it >= context.baseInFloor }
        val beat = aBar / 4
        val sung = (aEnd / TrackSignalOps.VOCAL_FRAME_MS * TrackSignalOps.VOCAL_FRAME_MS downTo aEnd - aBar
            step TrackSignalOps.VOCAL_FRAME_MS).firstOrNull { at ->
            (TrackSignalOps.vocalAtMs(a, at) ?: 0f) >= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        }
        if (opening != null && opening <= context.baseInFloor + bBar && sung != null &&
            (TrackSignalOps.meanVocalInWindow(a, sung - beat, sung) ?: 0f) >= .4f) {
            val intro = TrackSignalOps.sectionAt(b, opening)?.takeIf { it.type == SectionType.INTRO }
            val points = context.incomingMarks.filter { it in opening + bBar..minOf(label, opening + 4 * bBar) }
            for (end in points.asReversed()) {
                val start = aEnd - (end - opening)
                val swap = points.lastOrNull { it < end } ?: continue
                if (intro == null || end > intro.endMs || label - end !in 1..2 * bBar || sung <= start ||
                    loopVocalEvidence(b, opening, end)?.peak?.let { it < .4f } != true ||
                    b.lyricSpans.any { it.startMs < end && it.endMs > opening } ||
                    !sparsePulse(a, start, aEnd, pulseSamples(a, start - 4 * aBar, start).maxOrNull())) continue
                addBridge(start, aEnd, opening, 0, swap - opening, DeckTarget.OUT,
                    (sung + TrackSignalOps.VOCAL_FRAME_MS).coerceAtMost(aEnd))
                break
            }
        }

        // B's own buildup previews its groove. A plays through its ending, not the middle of a chorus.
        // A mislabelled chorus can still be a quiet lead-in. Use the first structural peak with a
        // measured impact; overriding its preceding section label requires continuously weak bass.
        val earlyDrop = TrackSignalOps.effectiveDrops(b).firstOrNull { it.strength >= .60f }?.timeMs
        val arrival = listOfNotNull(label, earlyDrop).distinct().asSequence()
            .map { TrackSignalOps.musicalArrivalAt(b, it) }
            .firstOrNull { at -> at in context.baseInFloor..context.inEnd &&
                context.incomingMarks.any { abs(it - at) <= 40 } && (b.bassAt(at + 40) ?: -120.0) >= -26.0 }
            ?: return@buildList
        val leadInLabel = TrackSignalOps.sectionAt(b, arrival - bBar)?.type in
            setOf(SectionType.INTRO, SectionType.BUILD, SectionType.PRE_CHORUS, SectionType.BREAKDOWN)
        // A genuinely instrumental last cadence can land before the final fade to silence.
        val cadence = a.structure.phrases.lastOrNull { p ->
            p.confidence >= .65f && p.timeMs in (aEnd - 2 * aBar)..(aEnd - 80) &&
                TrackSignalOps.sectionAt(a, p.timeMs)?.type in setOf(SectionType.OUTRO, SectionType.INSTRUMENTAL) &&
                (loopVocalEvidence(a, p.timeMs - aBar, p.timeMs + 80)?.peak ?: 1f) < .4f &&
                a.lyricSpans.none { it.startMs < p.timeMs + 80 && it.endMs > p.timeMs - aBar }
        }?.timeMs
        // If the last line spans the nominal strike, wait for the first clear frame. There
        // is still real PCM for the closing send, but no reason to cut the line 80 ms early.
        val frame = TrackSignalOps.VOCAL_FRAME_MS
        val strikeSource = cadence ?: ((aEnd - 80)..(aEnd - frame) step frame)
            .firstOrNull { !request.outgoingPhraseAt(it).exitBlocked } ?: return@buildList
        if (cadence != null && request.outgoingPhraseAt(strikeSource).exitBlocked) return@buildList
        val releaseSource = cadence?.plus(80) ?: aEnd
        val impact = b.bassAt(arrival + 40)?.toFloat()
        val entries = context.incomingMarks.filter { it in context.baseInFloor..context.entryCueCeiling &&
            arrival - it in (3 * bBar - 40)..(6 * bBar + 40) }.sortedBy { abs(it - (arrival - 4 * bBar)) }
        for (entry in entries) {
            if (!sparsePulse(b, entry, arrival, impact, allowFills = leadInLabel)) continue
            val bStartsAt = strikeSource - (arrival - entry)
            val start = context.marks.lastOrNull { it <= bStartsAt && it >= exitFloor } ?: continue
            addBridge(start, releaseSource, entry, bStartsAt - start, strikeSource - start, DeckTarget.IN)
            if (size >= 3) break
        }
    }

    /**
     * A native-rate exchange is not a drop with an eight-bar wait. Pair a measured
     * outgoing closure with B's next structural event, playing its actual lead-in.
     * Unlike the contained instrumental/outro placement, a closing phrase may cross
     * a section label. These are alternatives, not replacements for drops or loops.
     */
    private fun structuralPhraseHandovers(request: PlannerRequest, context: PlacementContext,
        recipe: RecipeCatalogEntry, budget: SearchBudget, relaxedAdmission: Boolean): List<TransitionPlanV1> = buildList {
        val out = context.out
        val incoming = context.incoming
        val outBar = context.outBar
        val inBar = context.incomingBar
        val floor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(out), TrackSignalOps.exitFloorMs(out), request.outDecodeRangeMs?.startMs ?: 0)
        val trim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val move = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER, deckBAutoTrimDb = trim)
        val inBeatSec = 60.0 / incoming.bpm
        val runway = 1000 * maxOf(8 * inBeatSec, move.trimRecoverySeconds(inBeatSec))
        val tail = minOf(outBar, inBar)
        // Keep the audible opening itself, including a pickup before its first downbeat.
        // A later section/phrase start is a separate source choice, never its substitute.
        val inEvents = (incoming.structure.sections.map { it.startMs } +
            incoming.structure.phrases.map { it.timeMs }).distinct().sorted()
        val cues = (listOf(context.baseInFloor) + inEvents).distinct().filter { cue ->
            cue in context.baseInFloor..context.entryCueCeiling &&
                (cue == context.baseInFloor || cue - context.baseInFloor >= inBar) &&
                // B's opening is the entry every pool already offers. Any later cue meets the same
                // entry/vocal rules as the pool it is appended to, strict while Pass 1 is healthy.
                (cue == context.baseInFloor || (if (relaxedAdmission) TrackSignalOps.entryAllowed(incoming, cue, false)
                    else TrackSignalOps.entryStrictAllowed(incoming, cue, false)) &&
                    safeVocalCue(request, incoming, context.baseInFloor, cue, relaxedAdmission))
        }
        val closures = (out.structure.sections.map { it.endMs } + out.structure.phrases.map { it.timeMs })
            .distinct().filter { it in floor..(context.outEnd - tail) && !request.outgoingPhraseAt(it).exitBlocked }
            .sortedBy { abs(it - out.durationMs * .82) }
        var evaluated = 0
        for (cue in cues) {
            // Avoid near-duplicate detector marks. Give B at least one bar of its
            // own phrase and no more than the existing eight-bar placement horizon.
            val arrival = inEvents.firstOrNull { it - cue in inBar..8 * inBar } ?: continue
            val leadIn = arrival - cue
            if (arrival + tail + runway > context.inEnd) continue
            for (closure in closures) {
                if (evaluated >= NORMAL_PLACEMENTS_PER_MODE || !budget.tryAcquire()) return@buildList
                evaluated++
                val incomingStart = closure - leadIn
                // A is already running. Start automation at its preceding measured
                // bar, and hold B only for that alignment remainder (never a phrase).
                val start = context.marks.lastOrNull { it <= incomingStart && it >= floor } ?: continue
                val hold = incomingStart - start
                if (hold !in 0..outBar) continue
                val strike = closure - start
                val release = strike + tail
                if (cue + release - hold + runway > context.inEnd || start + release > context.outEnd ||
                    request.outgoingPhraseAt(start + release).exitBlocked) continue
                // Unshared clocks give no beat-matched blend. B may only rise slowly under A when a
                // deck out of the way (sparse pulse, no sung line) is evidenced; otherwise the rise is
                // brief and the long lead-in plays unheard rather than as two full grooves/vocals.
                val longRise = quietLeadIn(out, start, closure, outBar, incoming, cue, arrival)
                val plan = TransitionPlanV1(
                    planId = "plan-${request.generation}-${recipe.id}-structural-$start-$cue-$closure",
                    generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
                    outTitle = request.outTitle, inTitle = request.inTitle,
                    djLevel = legacyLevelForEnergy(request.mixEnergy), mixEnergy = request.mixEnergy,
                    geometry = TransitionGeometry.STRAIGHT, frozenExitMs = start, frozenEntryMs = cue,
                    swapDownbeatMs = closure, overlapDurationMs = release, barDurationMs = outBar,
                    tempoKnots = listOf(TempoKnot(0, start, out.bpm), TempoKnot(release, start + release, out.bpm)),
                    recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
                    hasNoStemVariant = true, incomingKeyCamelot = incoming.keyCamelot,
                    recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to hold / 1000.0,
                        "incomingBeatSec" to inBeatSec, "overlapBars" to release.toDouble() / outBar,
                        "structuralPhraseExchange" to 1.0) +
                        if (longRise) emptyMap() else mapOf("structuralBriefRise" to 1.0),
                    choreography = move,
                    placementReasons = listOf("Native structural phrase exchange",
                        if (cue == context.baseInFloor) "Incoming opening preserved" else "Incoming structural phrase start",
                        if (longRise) "Sparse lead-in: sustained rise" else "Both decks active: brief rise"),
                )
                val frozen = MusicalEventAlignment.freeze(plan, out, incoming)
                val shaped = harmonicAndBass(request, frozen, move, strike, release) ?: continue
                add(stampAudibleExposure(shaped, request, context.baseInFloor, inBar))
                // Cover different incoming phrases rather than filling the budget
                // with every outgoing bar paired to the same opening.
                break
            }
            if (size >= 3) break
        }
    }

    /**
     * Same evidence as [sparsePhraseBridges]: the deck that sits underneath must be vocal-free with a
     * sparse pulse across the lead-in. Missing vocal or per-beat evidence is "not evidenced", which
     * only shortens the rise; it never rejects the placement.
     */
    private fun quietLeadIn(out: TrackAnalysisV3, outFrom: Long, outTo: Long, outBar: Long,
        incoming: TrackAnalysisV3, inFrom: Long, inTo: Long): Boolean {
        fun quiet(track: TrackAnalysisV3, from: Long, to: Long, reference: Float?): Boolean {
            val vocal = loopVocalEvidence(track, from, to) ?: return false
            return vocal.peak < .4f && track.lyricSpans.none { it.startMs < to && it.endMs > from } &&
                sparsePulse(track, from, to, reference)
        }
        // `out` already carries the request's external lyric spans (see generateCandidates).
        return quiet(incoming, inFrom, inTo, incoming.bassAt(inTo + 40)?.toFloat()) ||
            quiet(out, outFrom, outTo, pulseSamples(out, outFrom - 4 * outBar, outFrom).maxOrNull())
    }

    private fun pulseSamples(track: TrackAnalysisV3, from: Long, to: Long): List<Float> {
        if (track.perBeatSubBassRmsDb.size != track.beatsMs.size) return emptyList()
        return track.beatsMs.indices.filter { track.beatsMs[it] in from until to }
            .map { track.perBeatSubBassRmsDb[it] }.filter { it.isFinite() }
    }

    private fun sparsePulse(track: TrackAnalysisV3, from: Long, to: Long, referenceDb: Float?,
        allowFills: Boolean = true): Boolean {
        if (referenceDb == null || referenceDb < -26f) return false
        val bass = pulseSamples(track, from, to)
        val measuredEnd = (track.beatsMs.lastOrNull() ?: return false) + TrackSignalOps.beatDurationMs(track)
        // Some grids stop at the last real beat. Only carry farther across a measured quiet tail.
        if (to > measuredEnd && (to - measuredEnd > TrackSignalOps.barDurationMs(track) ||
                (TrackSignalOps.meanEnergyInWindow(track, measuredEnd, to) ?: 1.0) > .45)) return false
        // Use per-beat evidence, not the section's normalized energy. Isolated fills are fine;
        // a bass line sustained across the lead-in is not (the low band never has two owners).
        val ceiling = minOf(-22f, referenceDb - 14f)
        val strong = bass.map { it > ceiling }
        return strong.size >= 4 && if (!allowFills) strong.none { it }
            else strong.count { it } <= strong.size / 3 && strong.windowed(3).none { it.all { present -> present } }
    }

    internal fun pivot(request: PlannerRequest, plan: TransitionPlanV1, technique: DjTechnique): TransitionPlanV1? {
        val id = technique.trueDjRecipeId
        val recipe = BuiltInRecipeCatalog.byId(id) ?: return null
        if (!recipe.enabled || id in request.excludedRecipeIds || ForbiddenFxGuard.modeRefusal(request.djLevel, id) != null) return null
        val move = when (technique) {
            DjTechnique.LOOP_ROLL_DROP_SLAM -> Vc108Choreography(technique, nativeDrop = true)
            DjTechnique.DUB_ECHO_FREEZE -> Vc108Choreography(technique, harmonicWash = true, nativeDrop = true)
            DjTechnique.CLEAN_PHRASE_HANDOVER -> Vc108Choreography(technique)
            else -> (plan.choreography ?: return null).copy(technique = technique, craft = null)
        }
        val context = PlacementContext(request, fadingStart(request.outTrack))
        val budget = SearchBudget(null)
        val placed = place(request, recipe, move, context, budget = budget) ?: return null
        val guarded = ForbiddenFxGuard.guardPlan(request, placed) ?: return null
        val keys = LayeringHarmony.forPair(request)
        return keys?.qualify(guarded) ?: guarded
    }

    /**
     * Local tempo around a verified drop: robust line fit of beatsMs over the 48 beats
     * after the drop, beats numbered by rounding to the median interval so a missing
     * beat does no harm. Used only when it differs from the stored whole-song bpm by
     * more than the .05% deadband and less than 1%, with a regular grid; otherwise the
     * stored bpm stands (steady songs move by nothing).
     */
    private fun localTempoBpm(track: TrackAnalysisV3, dropMs: Long): Double {
        val stored = track.bpm
        if (stored <= 1.0 || dropMs < 0) return stored
        val windowMs = 48 * 60_000.0 / stored
        val beats = track.beatsMs.filter { it.toDouble() in dropMs.toDouble()..(dropMs + windowMs) }
        if (beats.size < 24) return stored
        val intervals = beats.zipWithNext { a, b -> (b - a).toDouble() }.filter { it > 0.0 }.sorted()
        if (intervals.size < 12) return stored
        val median = intervals[intervals.size / 2]
        if (median <= 0.0) return stored
        val xs = beats.map { (it - beats.first()).toDouble() / median }
        val n = beats.size.toDouble()
        val meanX = xs.average()
        val meanY = beats.map { it.toDouble() }.average()
        var sxy = 0.0
        var sxx = 0.0
        for (i in beats.indices) {
            val dx = xs[i].roundToLong().toDouble() - meanX
            sxy += dx * (beats[i] - meanY)
            sxx += dx * dx
        }
        if (sxx <= 0.0) return stored
        val slope = sxy / sxx
        if (slope <= 0.0) return stored
        // Regularity: every beat within a quarter interval of the fit.
        var maxResidual = 0.0
        for (i in beats.indices) {
            val predicted = meanY + slope * (xs[i].roundToLong() - meanX)
            maxResidual = maxOf(maxResidual, abs(beats[i] - predicted))
        }
        if (maxResidual > median * .25) return stored
        val local = 60_000.0 / slope
        val relDiff = abs(local - stored) / stored
        return if (relDiff > .0005 && relDiff < .01) local else stored
    }

    private fun place(
        request: PlannerRequest,
        recipe: RecipeCatalogEntry,
        requestedMove: Vc108Choreography,
        context: PlacementContext,
        rejected: Set<Pair<Long, Long>> = emptySet(),
        compact: Boolean = false,
        gates: PlacementGates = PlacementGates(),
        blendClock: Boolean = true,
        extendLoops: Boolean = false,
        relaxedAdmission: Boolean = false,
        budget: SearchBudget = SearchBudget(null),
        sectionHandover: Boolean = false,
        landOnArrival: Boolean = false,
        landOnSections: Boolean = false,
        // Seeded placement (bounded PHRASE_BLEND fallback): restrict the exit search to
        // exactly this start/cue, derived by the caller from a discarded placement of
        // another technique on this same pair. Every other guard in place() still applies.
        seededStartMs: Long? = null,
        seededCueMs: Long? = null,
        // Derive a would-be placement geometry without the payoff gate (seed sourcing
        // only; the derived plan itself is never offered).
        deriveDiscardedGeometry: Boolean = false,
        // A hands over exactly here and B lands exactly here (see MixMoments); nothing else is searched.
        landOutMs: Long? = null,
        landInMs: Long? = null,
        longestBars: Int = 16,
    ): TransitionPlanV1? {
        // A pivot may hand us an already frozen blend. Reconstruct its legacy
        // seed from the track tempos; dividing its endpoint rates would square
        // the intended gap on every re-placement.
        val originalMove = if (requestedMove.blendTempoClock != null) {
            val grid = minOf(request.outTrack.gridConfidence, request.inTrack.gridConfidence)
            val legacy = TempoBridgePlanner.sharedGlide(request.outTrack.bpm, request.inTrack.bpm, grid) ?: return null
            requestedMove.copy(outgoingRate = legacy.outgoingRate, incomingRate = legacy.incomingRate,
                approachSeconds = legacy.approachSeconds, tempoGlide = legacy, blendTempoClock = null)
        } else requestedMove
        // True double drop (owner-approved shape): both landings are verified stored drops
        // with a bass breakdown before each. Without that pair DOUBLE_DROP is not placed at
        // all (an intro landing is not a double drop); other techniques still serve the pair.
        // The move plays A at its native tempo, B at A's folded tempo, and settles B back to
        // its own tempo over 12 bars after the shared drop (the settle glide in the clock).
        val alignedDD = originalMove.technique == DjTechnique.DOUBLE_DROP && !deriveDiscardedGeometry &&
            ForbiddenFxGuard.doubleDropPairVerified(context.out, context.incoming)
        // Clashing keys take the hats/top-only shape instead of the aligned one.
        val clashDD = originalMove.technique == DjTechnique.DOUBLE_DROP && !deriveDiscardedGeometry &&
            !alignedDD && ForbiddenFxGuard.doubleDropClashVerified(context.out, context.incoming)
        val trueDD = alignedDD || clashDD
        if (originalMove.technique == DjTechnique.DOUBLE_DROP && !trueDD) return null
        val verifiedOutDrops = if (trueDD) ForbiddenFxGuard.verifiedDoubleDrops(context.out, outgoingSide = true)
            else emptyList()
        val verifiedInDrops = if (trueDD) ForbiddenFxGuard.verifiedDoubleDrops(context.incoming, outgoingSide = false)
            else emptyList()
        // The double drop lands each song's strongest verified drop (biggest sub-bass rise):
        // the two biggest drops collide. Weaker verified drops belong to the other arrival
        // moves; a second pairing of the same technique would only compete on score noise.
        // P3: filter the outgoing drops to those still playable (exit at/after the trueDD
        // floor, 12-bar tail inside the song) BEFORE take(1), so a strong-but-passed drop
        // does not veto a usable later one after a seek or late re-plan.
        val verifiedOutByRise = if (trueDD) {
            val outBarMs = 240_000.0 / context.out.bpm
            val ddFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS,
                request.minExitMs ?: 0, previousHandoffExitFloorMs(request), absoluteExitFloor(context.out),
                request.outDecodeRangeMs?.startMs ?: 0)
            verifiedOutDrops.filter { payoff ->
                payoff.timeMs - 8 * outBarMs >= ddFloor.toDouble() &&
                    payoff.timeMs + 12 * outBarMs <= context.outEnd.toDouble()
            }.sortedByDescending {
                ForbiddenFxGuard.doubleDropSubRiseDb(context.out, it) ?: 0f
            }.take(1)
        } else emptyList()
        val verifiedInByRise = if (trueDD) verifiedInDrops.sortedByDescending {
            ForbiddenFxGuard.doubleDropSubRiseDb(context.incoming, it) ?: 0f
        }.take(1) else emptyList()
        val shared = originalMove.tempoGlide
        val endRate = shared?.let { it.outgoingRate / it.incomingRate } ?: 1.0
        val startRate = if (endRate > 0.0) 1.0 / endRate else 1.0
        val alignedGap = abs(endRate - 1.0)
        // Above 12% folded gap, only gradual fader blends use the moving clock (masking extreme start/end rates)
        // and only while both endpoints stay safely inside native active/tail-clamp bounds.
        val wideClockAllowed = alignedGap <= MIX_MAX_STRETCH + 1e-9 ||
            (originalMove.technique in wideGlideClockMoves &&
                endRate in 0.855..1.17 && startRate in 0.855..1.17)
        val duringBlend = !trueDD && blendClock && !extendLoops && shared != null && originalMove.beatMatched &&
            originalMove.family != DjArchetypeFamily.TEMPO_BRIDGE &&
            alignedGap > 1e-6 && wideClockAllowed && originalMove.outgoingLoopStartSec == null &&
            originalMove.incomingLoopStartSec == null && originalMove.bedCarry == null && !originalMove.splitTimelineLoopCarry
        // Protect loop/teaser choices before changing geometry. Their source cycles
        // and releases stay on exactly the placement they already used.
        val established = if (duringBlend) place(request, recipe, originalMove, context, rejected, compact,
            PlacementGates(), blendClock = false, extendLoops = false, relaxedAdmission = relaxedAdmission, budget = budget,
            landOnArrival = landOnArrival, landOnSections = landOnSections,
            seededStartMs = seededStartMs, seededCueMs = seededCueMs,
            deriveDiscardedGeometry = deriveDiscardedGeometry, landOutMs = landOutMs, landInMs = landInMs, longestBars = longestBars) else null
        val establishedMove = established?.choreography
        if (establishedMove != null && (establishedMove.outgoingLoopStartSec != null ||
                establishedMove.incomingLoopStartSec != null || establishedMove.bedCarry != null ||
                establishedMove.splitTimelineLoopCarry || established?.recipeParams?.get("beatRollSafe") == 1.0)) return established
        val move = if (trueDD) {
            val fold = TempoBridgePlanner.octaveFold(context.out.bpm, context.incoming.bpm)
            // Match B to A's tempo AT the drop, not its whole-song average: a song whose
            // local tempo differs by ~0.25% otherwise drifts 30-50ms over the 12-bar carry.
            // Playback tracking pulls B back to the overlapBpm grid, so both numbers move.
            val outLocalBpm = verifiedOutByRise.firstOrNull()?.let { localTempoBpm(context.out, it.timeMs) }
                ?: context.out.bpm
            val inLocalBpm = verifiedInByRise.firstOrNull()?.let { localTempoBpm(context.incoming, it.timeMs) }
                ?: context.incoming.bpm
            val sharedBpm = outLocalBpm
            val inRate = sharedBpm / (inLocalBpm * fold)
            Vc108Choreography(DjTechnique.DOUBLE_DROP, outgoingRate = 1.0, incomingRate = inRate,
                approachSeconds = 0.0,
                tempoGlide = SharedTempoGlide(sharedBpm, outgoingRate = 1.0, incomingRate = inRate,
                    approachSeconds = 0.0, settleSeconds = 48 * 60.0 / sharedBpm),
                beatMatched = true)
        } else if (duringBlend && shared != null) {
            originalMove.copy(outgoingRate = endRate, incomingRate = startRate, approachSeconds = 0.0,
                tempoGlide = shared.copy(overlapBpm = request.outTrack.bpm * (1.0 + endRate) / 2.0,
                    outgoingRate = endRate, incomingRate = startRate, approachSeconds = 0.0, settleSeconds = 0.0))
        } else originalMove
        fun legacyPlacement() = established
        if (request.preferNoStemVariant && move.technique.isStemDependentMove) return null
        val out = context.out
        val incoming = context.incoming
        val fading = context.fading
        val beat = if (trueDD) 60_000 / move.tempoGlide!!.overlapBpm else if (duringBlend) 60_000 / move.tempoGlide!!.overlapBpm else
            60_000 / out.bpm.takeIf { it > 1 }.orDefault(120.0) / move.outgoingRate
        val incomingBeat = 60_000 / incoming.bpm.takeIf { it > 1 }.orDefault(120.0) / move.incomingRate
        val incomingNativeBeat = incomingBeat * move.incomingRate
        val autoTrim = if (trueDD) {
            // Match B's drop level to A's drop level (the reference shape), not whole-song
            // loud sections: mean short-term LUFS over the 4 bars after each verified drop.
            fun dropLufs(track: TrackAnalysisV3, atMs: Long): Float? {
                val values = (1..16).mapNotNull { track.shortTermLufsAt(atMs + it * 500L) }
                return if (values.isEmpty()) null else values.average().toFloat()
            }
            val outDrop = verifiedOutByRise.firstOrNull()
            val inDrop = verifiedInByRise.firstOrNull()
            val la = outDrop?.let { dropLufs(out, it.timeMs) }
            val lb = inDrop?.let { dropLufs(incoming, it.timeMs) }
            if (la != null && lb != null && (la - lb).isFinite()) (la - lb).coerceIn(-9f, 9f)
            else (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
                .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        } else (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        // M4 ride depth from stored loudness: A's level in the 4 bars before its drop
        // minus B's 4 bars after its drop (less 6.5), clamped 0..9.1 dB. Fallback .35.
        val rideGain: Float = if (trueDD) {
            val outDrop = verifiedOutByRise.firstOrNull()
            val inDrop = verifiedInByRise.firstOrNull()
            fun beforeLufs(track: TrackAnalysisV3, atMs: Long): Float? {
                val values = (1..16).mapNotNull { track.shortTermLufsAt(atMs - it * 500L) }
                return if (values.isEmpty()) null else values.average().toFloat()
            }
            val before = outDrop?.let { beforeLufs(out, it.timeMs) }
            val after = inDrop?.let { d ->
                (1..16).mapNotNull { incoming.shortTermLufsAt(d.timeMs + it * 500L) }
                    .takeIf { it.isNotEmpty() }?.average()?.toFloat()
            }
            if (before != null && after != null && before.isFinite() && after.isFinite()) {
                val rideDb = (before - (after - 6.5f)).coerceIn(0f, 9.1f)
                10f.pow(-rideDb / 20f)
            } else .35f
        } else .35f
        val settleRunwayMs = maxOf((move.tempoGlide?.settleSeconds ?: 0.0) * 1_030,
            if (compact) incomingNativeBeat else maxOf(8 * incomingNativeBeat,
                move.copy(deckBAutoTrimDb = autoTrim).trimRecoverySeconds(incomingNativeBeat / 1000.0) * 1000))
        val bar = (4 * beat).roundToLong()
        val outBar = context.outBar
        val approachMeanRate = (1 + move.outgoingRate) / 2
        val sourceBar = 4 * beat * move.outgoingRate
        val approach = if (move.tempoGlide != null && move.approachSeconds > 0) {
            (ceil(move.approachSeconds * 1000 * approachMeanRate / sourceBar) * sourceBar / approachMeanRate).roundToLong()
        } else (move.approachSeconds * 1000).roundToLong()
        val lead = approach * approachMeanRate
        val outPhrase = outBar * TrackSignalOps.phraseBars(out)
        val economyFloor = PlacementEvaluator.minMusicalExitMs(out, outBar, outPhrase)
        val structurelessFloor = if (fading == null &&
            out.structure.sections.isEmpty() && out.structure.phrases.isEmpty())
            PlacementEvaluator.finishedMaterialFromMs(out, outBar, outPhrase) else 0L
        // minSafeExitMs is an integrity floor that must never outrank having room for a blend, or a song that
        // ends on its final chorus could not be mixed out (see TrackSignalOps.exitFloorMs).
        val hardFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            previousHandoffExitFloorMs(request), absoluteExitFloor(out),
            TrackSignalOps.exitFloorMs(out, lead.roundToLong()), request.outDecodeRangeMs?.startMs ?: 0,
            (structurelessFloor - lead).roundToLong())
        val modern = out.durationMs < RADIO_EDIT_DURATION_MS
        val preferredMinimum = (out.durationMs * .74).roundToLong()
        val phraseMinimum = context.outroSectionStartMs?.let { minOf(preferredMinimum, it) } ?: preferredMinimum
        val preferredMaximum = (out.durationMs * .90).roundToLong()
        // A true double drop starts before A's verified drop by construction (the strike is
        // that drop, and A then plays 12 bars past it), so the generic exit floors that keep
        // blends out of the final peak span (exitFloorMs on minSafeExitMs, structureless
        // finished-material) would veto the reference pair outright (s08: floor 163400 vs
        // exit 128617). The physical floors (commit lead, absolute 62%, decode range) stay.
        val trueDDFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS,
            request.minExitMs ?: 0, previousHandoffExitFloorMs(request), absoluteExitFloor(out),
            request.outDecodeRangeMs?.startMs ?: 0)
        val minimum = if (trueDD) trueDDFloor else if (compact) hardFloor else maxOf(hardFloor, phraseMinimum,
            if (modern) 0 else minOf((economyFloor - lead).roundToLong(), preferredMaximum))
        // Leaving before the final chorus is a choice the ranking weighs, not a limit of the search.
        val atMoment = landOutMs != null && landInMs != null
        val momentFloor = maxOf(trueDDFloor, request.outSteadyMs?.startMs ?: 0)
        val outEnd = context.outEnd
        val inEnd = context.inEnd
        val openingFloor = context.openingFloor
        val baseInFloor = context.baseInFloor
        val entryCueCeiling = context.entryCueCeiling
        val incomingBar = context.incomingBar
        val candidateGroove = context.candidateGroove
        val marks = context.marks
        val outPhraseMarks = context.outPhraseMarks
        val incomingMarks = context.incomingMarks
        val inPhraseMarks = context.inPhraseMarks
        val openingCue = context.openingCue
        val openingTeaser = context.openingTeaser
        val landingTeaser = if (openingTeaser != null && move.nativeDrop &&
            TempoBridgePlanner.isWideGap(out.bpm, incoming.bpm)) {
            incoming.structure.sections.asSequence()
                .filter { it.type == SectionType.DROP || it.type == SectionType.CHORUS }
                .filter { it.startMs in (openingTeaser.endMs + 1)..inEnd }
                .mapNotNull { AutoIntroTeaser.beforeLanding(incoming, openingFloor, it.startMs) }
                .firstOrNull()
        } else null
        val roll = move.technique == DjTechnique.LOOP_ROLL_DROP_SLAM
        // First outgoing-safe loop-roll placement whose incoming side sings through the roll,
        // kept only as a fallback (executed with B closed until the slam) if no placement
        // is vocal-free on both sides. See the beatRollSafe block below.
        var rollClosedFallback: TransitionPlanV1? = null
        val pairedArrival = move.technique == DjTechnique.DOUBLE_DROP
        val needsArrival = move.technique.signatureMove in arrivalMoves ||
            (move.nativeDrop && move.technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
        val hook = move.technique == DjTechnique.HOOK_INTERPOLATION_TEASE
        val dropsAll = context.incomingArrivals.filter { it in baseInFloor until inEnd }.distinct().sorted()
        // Payoff-gated moves search B's actual verified drops (>= the real-drop threshold),
        // strongest first; every other arrival cue below must still pass the same entry,
        // vocal, groove and fit-limit checks as before.
        val payoffGated = move.technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES && !deriveDiscardedGeometry
        val payoffDrops = if (payoffGated) ForbiddenFxGuard.realDrops(incoming) else emptyList()
        val hasGrooveSplit = !relaxedAdmission && candidateGroove != null && out.energyCurve.isNotEmpty()
        val defaultDrops = if (trueDD) verifiedInDrops.map { it.timeMs }
        else if (!relaxedAdmission && candidateGroove != null && !hasGrooveSplit) {
            dropsAll.filter { it >= candidateGroove }
        } else dropsAll
        if ((needsArrival && defaultDrops.isEmpty()) || (hook && openingTeaser == null) ||
            (payoffGated && payoffDrops.isEmpty())) return null
        val phraseBlend = move.technique == DjTechnique.PHRASE_BLEND
        val maxBars = if (phraseBlend || move.technique in setOf(DjTechnique.STAGGERED_STEM_SHUFFLE,
                DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.INSTRUMENTAL_BED, DjTechnique.GROOVE_TRADE)) 16 else 8
        val longest = minOf(longestBars, if (openingTeaser != null && move.nativeDrop) minOf(maxBars, 8) else maxBars)
        val lengths = when {
            trueDD -> listOf(20)
            sectionHandover -> if (compact) listOf(2, 1) else listOf(4, 2)
            extendLoops -> listOf(longest, 8).distinct()
            else -> listOf(longest, 8, 4).distinct() + if (compact) listOf(2, 1) else emptyList()
        }
        val modeCap = if (compact) COMPACT_PLACEMENTS_PER_MODE else NORMAL_PLACEMENTS_PER_MODE
        var checksInMode = 0

        for ((lengthIndex, bars) in lengths.withIndex()) {
            if (checksInMode >= modeCap || budget.remaining() <= 0) break
            val remainingLengths = lengths.size - lengthIndex
            val perBarCap = maxOf(2, (modeCap - checksInMode) / remainingLengths)
            var checksInBar = 0

            val active = (bars * 4 * beat + when {
                move.technique == DjTechnique.DUB_ECHO_FREEZE && move.nativeDrop -> maxOf(incomingBeat, 4 * beat)
                move.nativeDrop -> incomingBeat
                bars == 4 && needsArrival -> 4 * beat
                else -> 0.0
            }).roundToLong()
            val tail = when {
                move.technique == DjTechnique.DUB_ECHO_FREEZE && move.nativeDrop ->
                    maxOf(incomingBeat, 4 * beat).roundToLong()
                move.nativeDrop -> active - (bars * 4 * beat).roundToLong()
                phraseBlend -> active - (bars * 2 * beat).roundToLong()
                trueDD -> 12 * bar
                pairedArrival && active >= 6 * bar -> minOf(4 * bar, active / 2)
                else -> (beat * 4).roundToLong().coerceAtMost(active / 2)
            }
            val openingCandidates = when {
                landingTeaser != null -> AutoIntroTeaser.beforeLandingCandidates(
                    incoming, openingFloor, landingTeaser.endMs)
                openingTeaser != null -> AutoIntroTeaser.captureCandidates(incoming, openingCue, inEnd)
                else -> emptyList()
            }
            val teaserSpanForFit = if (move.technique == DjTechnique.DUB_ECHO_FREEZE && move.nativeDrop) {
                (active - tail).toDouble()
            } else maxOf(active - tail, (16 * beat).roundToLong()).toDouble()
            val opening = if (bars >= 4 && (hook || move.nativeDrop)) {
                if (hook) openingCandidates.firstOrNull()
                else AutoIntroTeaser.closestRateSafe(openingCandidates, teaserSpanForFit, move.incomingRate)
            } else null
            val baseTeaser = if (bars >= 4 && !move.nativeDrop && needsArrival && !trueDD) {
                val arrivalFloor = if (candidateGroove != null && !hasGrooveSplit) maxOf(baseInFloor, candidateGroove) else baseInFloor
                val arrivalDrops = (if (payoffGated) payoffDrops.map { it.first } else dropsAll).filter { it >= arrivalFloor }
                val runOn = ((maxOf(active - tail, (16 * beat).roundToLong()) - (16 * beat).roundToLong()) * move.incomingRate).roundToLong()
                arrivalDrops.asSequence().mapNotNull { drop ->
                    val candidates = AutoIntroTeaser.beforeLandingCandidates(incoming, openingFloor, drop - runOn)
                        .filter { it.startMs <= entryCueCeiling &&
                            it.endMs + runOn + tail * move.incomingRate + settleRunwayMs < inEnd }
                    AutoIntroTeaser.closestRateSafe(candidates, (16 * beat).toDouble(), move.incomingRate)
                }.firstOrNull()
            } else if (needsArrival) null else opening
            if (duringBlend && baseTeaser != null) return legacyPlacement()
            if (hook && baseTeaser == null) continue
            val hookCycleMs = baseTeaser?.takeIf { hook }?.let { (it.endMs - it.startMs) / move.incomingRate }
            val rawBeforeStrike = if (hookCycleMs != null) {
                val cycles = ((active - tail) / hookCycleMs).toInt().coerceAtLeast(1)
                (cycles * hookCycleMs).roundToLong().takeIf { it < active } ?: continue
            } else maxOf(active - tail, if (baseTeaser == null || move.technique == DjTechnique.DUB_ECHO_FREEZE) 0
                else (16 * beat).roundToLong())
            val jointBar = maxOf(4 * beat, 4 * incomingBeat)
            val candidateBeforeStrike = if (!trueDD && !duringBlend && move.beatMatched && !move.nativeDrop && hookCycleMs == null) {
                (floor(rawBeforeStrike / jointBar + 1e-6) * jointBar).roundToLong()
                    .takeIf { it > 0 && it < active } ?: rawBeforeStrike
            } else rawBeforeStrike
            val baseTeaserHold = baseTeaser?.let { (approach + 16 * beat).roundToLong() }
            val release = approach + active
            fun safeVocalCue(cue: Long) = safeVocalCue(request, incoming, baseInFloor, cue, relaxedAdmission)
            fun entryPermitted(atMs: Long, isDrop: Boolean) = if (trueDD) {
                // The cue is derived backwards from a verified B drop; the structural
                // opening preference (written for short overlaps) must not veto it.
                TrackSignalOps.entryAllowed(incoming, atMs, isDrop)
            } else if (relaxedAdmission) {
                TrackSignalOps.entryAllowed(incoming, atMs, isDrop)
            } else {
                TrackSignalOps.entryStrictAllowed(incoming, atMs, isDrop)
            }
            fun nativeDropLeadFits(arrivalLead: Long): Boolean {
                val candidateHold = approach + (candidateBeforeStrike - arrivalLead).coerceAtLeast(0)
                val strikeAdvance = ((approach + candidateBeforeStrike - candidateHold) * move.incomingRate).roundToLong()
                val advance = (release - candidateHold) * move.incomingRate
                val limit = inEnd - (advance + settleRunwayMs)
                return dropsAll.any { drop ->
                    val cue = drop - strikeAdvance
                    cue in baseInFloor..entryCueCeiling && cue <= limit &&
                        entryPermitted(cue, true) && safeVocalCue(drop)
                }
            }
            val baseHold = when {
                baseTeaserHold != null -> if (move.nativeDrop || hook) approach + candidateBeforeStrike else baseTeaserHold
                move.nativeDrop -> {
                    val beatLead = incomingBeat.roundToLong()
                    val arrivalLead = when {
                        move.technique == DjTechnique.DUB_ECHO_FREEZE && !move.beatMatched -> tail
                        move.technique in setOf(DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP) && !move.beatMatched -> {
                            val barLead = (4.0 * incomingBeat).roundToLong()
                            barLead.takeIf { it > beatLead && it <= candidateBeforeStrike && nativeDropLeadFits(it) } ?: beatLead
                        }
                        else -> beatLead
                    }
                    approach + (candidateBeforeStrike - arrivalLead).coerceAtLeast(0)
                }
                else -> approach
            }
            val tempoClock = if (duringBlend) BlendTempoClock.create(baseHold / 1000.0, release / 1000.0,
                move.outgoingRate, move.incomingRate) ?: return legacyPlacement() else null
            val beforeStrike = if (tempoClock != null && !move.nativeDrop) {
                val sourceBarMs = maxOf(240_000 / out.bpm, 240_000 / incoming.bpm * move.outgoingRate)
                val sourceAtStrike = tempoClock.advance(DeckTarget.OUT, candidateBeforeStrike / 1000.0) * 1000.0
                val minPostStrike = when {
                    pairedArrival && active >= 6 * bar -> minOf(2 * bar, tail)
                    needsArrival -> minOf(2 * beat.roundToLong(), tail).coerceAtLeast(1L)
                    else -> minOf(beat.roundToLong(), active / 4).coerceAtLeast(1L)
                }
                val maxBeforeStrike = (active - minPostStrike).coerceAtLeast(1L)
                val maxSourceAtStrike = tempoClock.advance(DeckTarget.OUT, maxBeforeStrike / 1000.0) * 1000.0
                val sourceBars = minOf(
                    (sourceAtStrike / sourceBarMs).roundToLong(),
                    floor(maxSourceAtStrike / sourceBarMs + 1e-6).toLong(),
                )
                val sourceBeat = sourceBars * sourceBarMs
                if (sourceBeat > 0) (tempoClock.mixTimeAtAdvance(DeckTarget.OUT, sourceBeat / 1000.0) * 1000).roundToLong()
                    .coerceIn(1, maxBeforeStrike) else candidateBeforeStrike.coerceIn(1, maxBeforeStrike)
            } else candidateBeforeStrike
            val strikeInAdvance = (tempoClock?.advance(DeckTarget.IN, (approach + beforeStrike) / 1000.0)?.times(1000)
                ?: ((approach + beforeStrike - baseHold) * move.incomingRate)).roundToLong()
            val incomingAdvance = tempoClock?.advance(DeckTarget.IN, release / 1000.0)?.times(1000)
                ?: ((release - baseHold) * move.incomingRate)
            val fitLimit = inEnd - (incomingAdvance + settleRunwayMs)

            fun cuesForExit(energeticExit: Boolean): List<Long> {
                // Seeded quiet entries (cue before B's groove) may only take over on the
                // groove arrival itself: the first measured arrival at or after the groove
                // onset. Later arrivals are reached by the ordinary searches; seeding them
                // would spend B's quiet intro under A without landing on the groove.
                if (seededCueMs != null && candidateGroove != null && seededCueMs < candidateGroove) {
                    val firstGrooveArrival = context.incomingArrivals.filter { it >= candidateGroove }.minOrNull()
                        ?: candidateGroove
                    if (seededCueMs + strikeInAdvance != firstGrooveArrival) return emptyList()
                }
                val effectiveGroove = if (energeticExit && !relaxedAdmission) candidateGroove else null
                // B's arrival is where the handover should finish, not where B should start. With a loud A the
                // groove floor below keeps B out of its quiet intro, which spends the arrival underneath A.
                // This pass counts back from the arrival instead, and the exit search requires A to hold until then.
                if (landInMs != null) return if (baseTeaser != null) emptyList() else listOf(landInMs - strikeInAdvance)
                    // B is brought up under A from the cue and takes over at the landing, so the landing is what a
                    // listener hears begin: the song may be entered as deep as any mix is allowed to go.
                    .filter { cue -> cue in baseInFloor..maxOf(entryCueCeiling,
                        openingFloor + (MIX_MAX_ENTRY_SKIP_SECONDS * 1000).roundToLong()) && cue <= fitLimit &&
                        TrackSignalOps.entryAllowed(incoming, cue, needsArrival) }
                if (landOnSections) {
                    if (baseTeaser != null || incoming.gridConfidence < MIN_BLEND_GRID_CONFIDENCE) return emptyList()
                    return TrackSignalOps.sectionStarts(incoming)
                        .filter { !fallsAwayAfter(incoming, it) }
                        .map { TrackSignalOps.snapToDownbeat(incoming, it, incomingBar) - strikeInAdvance }.distinct()
                        .filter { cue -> cue in baseInFloor..entryCueCeiling && cue <= fitLimit &&
                            safeVocalCue(cue) && entryPermitted(cue, false) &&
                            incoming.beatsMs.any { abs(it - cue) <= 40L } }
                }
                if (landOnArrival) {
                    if (effectiveGroove == null || baseTeaser != null ||
                        incoming.gridConfidence < TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE) return emptyList()
                    return landingArrivals(incoming, effectiveGroove, context.incomingArrivals, incomingBar)
                        .map { it - strikeInAdvance }
                        .filter { cue -> cue in baseInFloor..entryCueCeiling && cue <= fitLimit &&
                            safeVocalCue(cue) && entryPermitted(cue, false) &&
                            incoming.beatsMs.any { abs(it - cue) <= 40L } }
                }
                val inFloor = maxOf(baseInFloor, effectiveGroove ?: 0L)
                val dropCues = (if (trueDD) verifiedInByRise.map { it.timeMs }
                    else if (payoffGated) payoffDrops.map { it.first } else dropsAll).mapNotNull { drop ->
                    val rawCue = drop - strikeInAdvance
                    val cue = if (move.nativeDrop) rawCue else snapToBeatGrid(incoming, rawCue, incomingNativeBeat)
                    val quietPreroll = !relaxedAdmission && effectiveGroove != null && cue < effectiveGroove &&
                        (TrackSignalOps.meanEnergyInWindow(incoming, cue, cue + 4 * incomingBar) ?: 1.0) < .58
                    // Soft admission relaxes the vocal/structural tests only. B's opening window (and its
                    // paired-arrival and verified-ambient-intro exceptions) holds in both passes.
                    // A drop verified in both songs may be reached deeper into B. The energy setting decides how
                    // much such a peak is worth in the ranking, never whether it is found: AUTO almost never
                    // resolves to Festival, so a Festival-only reach hid these mixes from it. Calm sets keep out.
                    val pairedDropBudget = openingFloor + (MIX_MAX_ENTRY_SKIP_SECONDS * 1000).roundToLong()
                    val cueCeiling = when {
                        pairedArrival && request.djLevel != DjLevel.SUBTLE -> minOf(inEnd, maxOf(entryCueCeiling, pairedDropBudget))
                        else -> entryCueCeiling
                    }
                    if (cue in baseInFloor..cueCeiling && !quietPreroll && cue + incomingAdvance < inEnd &&
                        // Stamped plans: B is inaudible at the cue (fader 0, then muffled/hats
                        // only), so the sung-line cue rule cannot apply to the pre-roll entry.
                        (trueDD || safeVocalCue(if (move.nativeDrop) drop else cue)) &&
                        entryPermitted(cue, true)
                    ) cue else null
                }
                fun eligibleOtherCue(atMs: Long): Boolean =
                    atMs in inFloor..entryCueCeiling && safeVocalCue(atMs) && entryPermitted(atMs, false)
                fun cueForMark(mark: Long): Long = if (move.nativeDrop) mark - strikeInAdvance
                    else snapToBeatGrid(incoming, mark, incomingNativeBeat)
                val otherCues = inPhraseMarks.map(::cueForMark).filter(::eligibleOtherCue)
                    .ifEmpty { incomingMarks.map(::cueForMark).filter(::eligibleOtherCue) }
                // Entry and bass handoff are separate events. For beat-matched phrase blends,
                // work backward from real B phrase downbeats as well as trying the existing
                // entry cues. Keep original candidates and all entry/runway admission checks.
                val phraseLandings = if (phraseBlend && move.beatMatched && baseTeaser == null &&
                    incoming.gridConfidence >= MIN_BLEND_GRID_CONFIDENCE) {
                    (inPhraseMarks + context.incomingArrivals).mapNotNull { mark ->
                        incoming.downbeatsMs.minByOrNull { abs(it - mark) }?.takeIf { abs(it - mark) <= 40L }
                    }.distinct().sorted()
                } else emptyList()
                val anchoredCues = phraseLandings.asSequence().map { it - strikeInAdvance }
                    .filter { cue -> cue <= fitLimit && eligibleOtherCue(cue) &&
                        incoming.beatsMs.any { abs(it - cue) <= 40L } }
                    .take(3).toList()
                val existing = if (needsArrival) dropCues else otherCues + dropCues
                val primary = (anchoredCues + existing).distinct().filter { it <= fitLimit }
                if (baseTeaser != null) {
                    return if (baseTeaser.endMs <= fitLimit &&
                        baseTeaser.endMs + incomingAdvance + settleRunwayMs <= inEnd &&
                        (relaxedAdmission || safeVocalCue(baseTeaser.startMs))
                    ) listOf(baseTeaser.startMs) else emptyList()
                }
                val snappedFloor = snapToBeatGrid(incoming, baseInFloor, incomingNativeBeat)
                    .takeIf { it >= baseInFloor } ?: baseInFloor
                val resolved = primary.ifEmpty {
                    if (needsArrival) emptyList()
                    else (listOf(snappedFloor) + if (compact || relaxedAdmission) listOf(openingCue) else emptyList())
                        .distinct()
                        .filter { eligibleOtherCue(it) && it <= fitLimit }
                }
                if (!relaxedAdmission) return resolved
                // Score each cue once; a comparator would re-run the structural-entry scan per comparison.
                return resolved.map { cue ->
                    cue to (TrackSignalOps.entryPreferencePenalty(incoming, cue, needsArrival) +
                        TrackSignalOps.vocalEntryPenalty(incoming, cue))
                }.sortedWith(compareBy<Pair<Long, Double>> { it.second }.thenBy { it.first }).map { it.first }
            }

            val energeticCues by lazy(LazyThreadSafetyMode.NONE) { cuesForExit(energeticExit = true) }
            val calmCues by lazy(LazyThreadSafetyMode.NONE) { cuesForExit(energeticExit = false) }
            val introCues = if (sectionHandover) calmCues.filter { cue ->
                val section = TrackSignalOps.sectionAt(incoming, cue)
                section != null && section.type == SectionType.INTRO && cue + incomingAdvance <= section.endMs
            }.sorted() else emptyList()
            val missingCues = if (sectionHandover) introCues.isEmpty() else
                energeticCues.isEmpty() && (!hasGrooveSplit || calmCues.isEmpty())
            if (missingCues) {
                gates.cue++
                continue
            }

            val leadAndActive = tempoClock?.advance(DeckTarget.OUT, release / 1000.0)?.times(1000)
                ?: (lead + active * move.outgoingRate)
            val sourceBeforeStrike = tempoClock?.advance(DeckTarget.OUT, (approach + beforeStrike) / 1000.0)?.times(1000)
                ?: (lead + beforeStrike * move.outgoingRate)
            val buildEnds = if (needsArrival) context.outgoingBuildEnds else emptyList()
            val preferredArrivals = if (trueDD) verifiedOutByRise.map { it.timeMs }
            else if (pairedArrival) buildEnds.filter { end ->
                context.outgoingArrivals.any { abs(it - end) <= 40 }
            } + context.outgoingArrivals else buildEnds
            val outBeatMs = 60_000.0 / out.bpm.takeIf { it > 1 }.orDefault(120.0)
            val preferredStarts = preferredArrivals.distinct().map {
                // A true double drop starts from the stored payoff time itself: resolving it
                // through musicalArrivalAt can shift the strike a whole beat off A's drop.
                val arrival = if (trueDD) it else TrackSignalOps.musicalArrivalAt(out, it)
                snapToBeatGrid(out, (arrival - sourceBeforeStrike).roundToLong(), outBeatMs)
            }
            fun startsAt(anchors: List<Long>) = anchors.map {
                val raw = (it - if (move.nativeDrop) sourceBeforeStrike else lead).roundToLong()
                if (move.nativeDrop || lead > 0.0) snapToBeatGrid(out, raw, outBeatMs) else raw
            }
            val naturalTarget = out.durationMs * .82
            val target = if (extendLoops) naturalTarget
                else minOf(naturalTarget, (outEnd - leadAndActive).coerceAtLeast(minimum.toDouble()))
            val phraseStarts = startsAt(outPhraseMarks).sortedBy { abs(it - target) }
            val allStarts = if (seededStartMs != null) listOf(seededStartMs)
            else if (landOutMs != null) listOf(snapToBeatGrid(out, (landOutMs - sourceBeforeStrike).roundToLong(), outBeatMs))
            else if (landOnSections) TrackSignalOps.sectionEnds(out)
                .filter { it >= minimum && !spent(out, it) }.sortedBy { abs(it - out.durationMs * .86) }
                .map { snapToBeatGrid(out, (it - sourceBeforeStrike).roundToLong(), outBeatMs) }.distinct()
            else (preferredStarts + if (pairedArrival) emptyList() else
                phraseStarts + startsAt(marks).sortedBy { abs(it - target) } +
                    if (compact && marks.isEmpty()) listOf(hardFloor) else emptyList()).distinct()

            var body: QuantizedLoopSlice? = null
            var autoOutro: QuantizedLoopSlice? = null
            var loopReleaseMixMs: Double? = null
            var chosenCue = -1L
            var chosenEnergetic = true
            var chosenRunwayEnd = outEnd

            val exit = allStarts.firstOrNull { start ->
                if (checksInBar >= perBarCap || checksInMode >= modeCap || budget.remaining() <= 0) {
                    return@firstOrNull false
                }
                if (start < if (atMoment) momentFloor else if (landOnSections) hardFloor else minimum) { gates.floor++; return@firstOrNull false }
                if (start + lead >= outEnd) { gates.end++; return@firstOrNull false }
                // This extra candidate pairs a complete instrumental passage with an intro.
                // Keep the existing candidates and the recovery placement on their own paths.
                if (sectionHandover) {
                    val section = TrackSignalOps.sectionAt(out, start) ?: return@firstOrNull false
                    if (section.type != SectionType.INSTRUMENTAL && section.type != SectionType.OUTRO ||
                        start + leadAndActive > section.endMs) return@firstOrNull false
                }
                val energeticExit: Boolean
                val localExitEnergy: Double?
                if (hasGrooveSplit) {
                    val sampleAt = (if (move.nativeDrop) start + sourceBeforeStrike - 4 * outBar else start + lead)
                        .roundToLong().coerceIn(0L, maxOf(0L, outEnd - 1L))
                    localExitEnergy = context.outLocalEnergy(sampleAt) ?: context.outLocalEnergy(start)
                    energeticExit = (localExitEnergy ?: .7) >= .55
                } else {
                    localExitEnergy = null
                    energeticExit = true
                }
                val startCues = when {
                    sectionHandover -> introCues
                    energeticExit -> energeticCues
                    else -> calmCues
                }
                if (startCues.isEmpty()) { gates.cue++; return@firstOrNull false }
                // B may start in its quiet intro only under an A that keeps playing until the handover.
                val quietStart = landOnSections && candidateGroove != null && startCues.all { it < candidateGroove }
                val seededQuiet = seededCueMs != null && candidateGroove != null && seededCueMs < candidateGroove
                if ((landOnArrival || quietStart) && !holdsUntilLanding(out, (start + lead).roundToLong(),
                        (start + sourceBeforeStrike).roundToLong(), outBar)) { gates.cue++; return@firstOrNull false }
                val cueCandidate = if (seededCueMs != null) seededCueMs
                else if (!sectionHandover && !energeticExit && !relaxedAdmission && localExitEnergy != null) {
                    startCues.filter { (start to it) !in rejected }
                        .minWithOrNull(compareBy<Long> { next -> rejected.count { it.second == next } }
                            .thenBy { next -> abs((context.inLocalEnergy(next) ?: .5) - localExitEnergy) })
                } else {
                    startCues.filter { (start to it) !in rejected }
                        .minByOrNull { next -> rejected.count { it.second == next } }
                }
                if (cueCandidate == null) { gates.rejected++; return@firstOrNull false }
                if (!budget.tryAcquire()) return@firstOrNull false
                checksInBar++
                checksInMode++

                val collapse = if (sectionHandover) null else listOfNotNull(fading,
                    out.phraseSpans.firstOrNull { it.role == DjPhraseRole.BREAKDOWN_BEATLESS &&
                        it.endMs > start && it.startMs < start + leadAndActive }?.startMs).minOrNull()
                val afterApproach = ceil(start + lead).toLong()
                val afterCollapse = collapse?.let {
                    AutoOutroExtender.capture(out, afterApproach,
                        minOf(it, outEnd, (start + sourceBeforeStrike).roundToLong()))
                }
                val runwayEnd = minOf(outEnd, collapse ?: outEnd)
                val naturalRunway = runwayEnd - (start + lead)
                val neededRunway = if (tempoClock != null) leadAndActive - lead else
                    (if (modern && !atMoment) maxBars * 4 * beat else active.toDouble()) * move.outgoingRate
                // A runway a hair short of the blend at a collapse (rounding of a beat grid or dropout edge) is not a
                // reason to stretch the outro: tolerate under half a beat (<= 250 ms) while the blend still ends inside A.
                val subBeatTol = subBeatRunwayToleranceMs(outBeatMs)
                val endsInsideA = start + leadAndActive <= outEnd + 1
                val needsLoop = needsOutroLoop(naturalRunway, neededRunway, endsInsideA, outBeatMs)
                // A that reaches the end of the blend on its own needs no bed carried under it either.
                body = afterCollapse?.takeIf { needsLoop }
                val outroEarliest = if (extendLoops) maxOf(afterApproach, outEnd - 60_000L) else afterApproach
                val outroLatest = minOf(runwayEnd, maxOf(afterApproach + outBar, (start + leadAndActive).roundToLong()))
                // A whole-bar phrase-start A-loop extension is the good form and stays uncapped.
                // When the runway is short and no such valid loop exists, the 16-bar placement fails
                // its fit check and the normal lengths loop falls back to the 8-bar placement.
                autoOutro = if ((needsLoop || extendLoops) && !pairedArrival && outroEarliest < outroLatest) {
                    AutoOutroExtender.capture(out, outroEarliest, outroLatest)?.takeIf { validOutroLoop(out, it) }
                } else null
                loopReleaseMixMs = autoOutro?.let { slice ->
                    val startMix = (approach + (slice.startMs - start - lead) / move.outgoingRate)
                        .coerceAtLeast(approach.toDouble())
                    quantizedLoopReleaseMixMs(slice, startMix, release.toDouble(), move.outgoingRate)
                }
                val acousticEnd = (start + leadAndActive).roundToLong()
                val protected = !request.outgoingPhraseAt(acousticEnd).exitBlocked ||
                    landOutMs != null && !request.outgoingPhraseAt(landOutMs).exitBlocked
                val loopEnd = autoOutro?.endMs
                val loopRelease = loopReleaseMixMs
                val loopFits = loopEnd != null && loopRelease != null &&
                    loopEnd + (release - loopRelease) * move.outgoingRate <= runwayEnd + 1
                if (!loopFits) loopReleaseMixMs = null
                val fitTol = if (!compact && endsInsideA) subBeatTol.toLong() else 0L
                val fits = loopFits || acousticEnd <= (if (compact) outEnd else runwayEnd + fitTol)
                // Seeded quiet entries: A must remain audible over the whole played span
                // to the strike, loop wraps included (see seededQuietHolds).
                val seededReleasePlayed = if (loopFits) loopReleaseMixMs?.let { rel ->
                    (start + approach * (1 + move.outgoingRate) / 2 + (rel - approach) * move.outgoingRate).roundToLong()
                } else null
                if (seededQuiet && !seededQuietHolds(out, (start + lead).roundToLong(),
                        (start + sourceBeforeStrike).roundToLong(), if (loopFits) autoOutro else null, outBar,
                        seededReleasePlayed)) {
                    gates.cue++; return@firstOrNull false
                }
                if (!(protected || compact)) gates.phrase++ else if (!fits) gates.fit++
                if ((protected || compact) && fits) {
                    chosenCue = cueCandidate
                    chosenEnergetic = energeticExit
                    chosenRunwayEnd = runwayEnd
                    true
                } else {
                    // In the compact fallback, a shorter phrase blend whose earlier starts fail only
                    // on runway fit must not exhaust the per-bar cap before a fitting start is tried.
                    if (!fits && compact && phraseBlend && bars <= 8) {
                        checksInBar--
                        checksInMode--
                    }
                    false
                }
            } ?: continue

            var extTeaser: QuantizedLoopSlice? = baseTeaser
            var extTeaserReleaseMixMs: Double? = null
            var hold = baseHold

            if (extendLoops && extTeaser == null && !needsArrival && !hook && !context.hasImmediateOpeningVocal &&
                chosenCue <= minOf(inEnd, openingFloor + 45_000L)
            ) {
                val captured = AutoIntroTeaser.capture(incoming, chosenCue, minOf(inEnd, openingFloor + 45_000L))
                    ?.takeIf { it.startMs == chosenCue || (it.startMs in baseInFloor..entryCueCeiling &&
                        entryPermitted(it.startMs, false) && safeVocalCue(it.startMs)) }
                val maxTeaserEndMix = (approach + beforeStrike - bar).coerceAtLeast(approach).toDouble()
                if (captured != null && beforeStrike > bar) {
                    val relMix = quantizedLoopReleaseMixMs(captured, approach.toDouble(),
                        maxTeaserEndMix, move.incomingRate)
                    val newHold = relMix?.roundToLong()
                    if (newHold != null && newHold > approach && newHold <= approach + beforeStrike - 20 &&
                        captured.endMs + (release - newHold) * move.incomingRate + settleRunwayMs <= inEnd
                    ) {
                        extTeaser = captured
                        extTeaserReleaseMixMs = relMix
                        hold = newHold
                    }
                }
            }

            if (extTeaser != null && (extTeaser.endMs + (release - hold) * move.incomingRate + settleRunwayMs > inEnd)) {
                gates.cue++
                continue
            }
            // capture() may advance to the next downbeat. Freeze the source the deck
            // actually loops, including in the plan identity and subsequent scoring.
            val cue = extTeaser?.startMs ?: chosenCue
            val usableOutro = autoOutro.takeIf { loopReleaseMixMs != null }
            if (extendLoops && usableOutro == null && extTeaser == null) continue

            // A real outro bar is rarely the track's average bar. Lock the captured loop to the shared mix
            // beat so every kick stays on the incoming deck's beats instead of slipping a few ms per cycle.
            // Everything on the mix clock moves together by the (tiny) approach trim.
            val outroLock = usableOutro?.takeIf { tempoClock == null }?.let {
                lockOutroLoop(it, exit, approach, release, beforeStrike, beat, move.outgoingRate, chosenRunwayEnd)
            }
            val shift = outroLock?.let { it.approachMs - approach } ?: 0L
            val planApproach = approach + shift
            val planRelease = outroLock?.releaseMs ?: release
            val planHold = hold + shift
            val planRate = outroLock?.outgoingRate ?: move.outgoingRate
            val planLead = if (outroLock != null) planApproach * (1 + planRate) / 2 else lead
            val planLeadAndActive = if (outroLock != null) planLead + active * planRate else leadAndActive
            val planSourceBeforeStrike = if (outroLock != null) planLead + beforeStrike * planRate else sourceBeforeStrike
            val planBeatBpm = if (outroLock != null) 60_000 / beat * planRate / move.outgoingRate else 60_000 / beat
            val swap = planApproach + beforeStrike
            // A loop/hold that ends after the handoff cannot execute this candidate.
            // Reject it here without aborting the entire portfolio.
            if (planHold > swap) continue
            val bed = body?.takeIf { !roll && usableOutro == null }?.let { slice ->
                val start = approach + (slice.startMs - exit - lead) / move.outgoingRate
                val cycle = slice.beats * beat
                val cycles = ((release - start) / cycle).roundToLong()
                if (cycles > 0 && abs(start + cycles * cycle - release) <= 1 &&
                    abs(cycle * move.outgoingRate - (slice.endMs - slice.startMs)) <= 2) {
                    InstrumentalBedCarry(start.roundToLong(), slice.beats)
                } else null
            }
            if (duringBlend && (usableOutro != null || bed != null)) return legacyPlacement()
            val localMove = move.copy(outgoingRate = planRate, approachSeconds = planApproach / 1000.0, bedCarry = bed,
                deckBAutoTrimDb = autoTrim,
                tempoGlide = if (outroLock != null) move.tempoGlide?.copy(outgoingRate = planRate) else move.tempoGlide,
                blendTempoClock = tempoClock,
                outgoingLoopStartSec = usableOutro?.startMs?.div(1000.0), outgoingLoopEndSec = usableOutro?.endMs?.div(1000.0),
                outgoingLoopStartMixSec = outroLock?.let { it.loopStartMixMs / 1000.0 }
                    ?: usableOutro?.let { (approach + (it.startMs - exit - lead) / move.outgoingRate).coerceAtLeast(approach.toDouble()) / 1000.0 },
                outgoingLoopReleaseMixSec = (outroLock?.loopReleaseMixMs ?: loopReleaseMixMs)?.div(1000.0),
                incomingLoopStartSec = extTeaser?.startMs?.div(1000.0), incomingLoopEndSec = extTeaser?.endMs?.div(1000.0),
                incomingLoopStartMixSec = extTeaser?.let { planApproach / 1000.0 },
                incomingLoopReleaseMixSec = extTeaserReleaseMixMs?.plus(shift)?.div(1000.0) ?: extTeaser?.let { planHold / 1000.0 })
            val plan = TransitionPlanV1(
                planId = "plan-${request.generation}-${recipe.id}-${move.technique}-$exit-$cue-$planRelease" +
                    if (move.technique == DjTechnique.GROOVE_TRADE && request.stemsExpected && !request.preferNoStemVariant) "-stems" else "",
                generation = request.generation,
                outTrackId = out.trackId, inTrackId = incoming.trackId, outTitle = request.outTitle, inTitle = request.inTitle,
                djLevel = legacyLevelForEnergy(request.mixEnergy), mixEnergy = request.mixEnergy,
                geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exit, frozenEntryMs = cue,
                swapDownbeatMs = exit + swap, overlapDurationMs = planRelease, barDurationMs = bar,
                tempoKnots = listOfNotNull(TempoKnot(0, exit, out.bpm),
                    TempoKnot(planApproach, (exit + planLead).roundToLong(), planBeatBpm).takeIf { planApproach > 0 },
                    TempoKnot(planRelease, (exit + planLeadAndActive).roundToLong(),
                        if (tempoClock != null) out.bpm * move.outgoingRate else planBeatBpm)),
                recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
                // A stem move has no dry rendition of itself: without its stems the planner ranks again.
                hasNoStemVariant = !move.technique.isStemDependentMove,
                recipeParams = mapOf("overlapBars" to bars.toDouble(), "incomingHoldSec" to planHold / 1000.0,
                    "clubEngine" to 1.0, "incomingBeatSec" to incomingNativeBeat / 1000.0) +
                    (if (trueDD) mapOf(ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM to 1.0,
                        ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM to 1.0,
                        ForbiddenFxGuard.TRUE_DOUBLE_DROP_RIDE_PARAM to rideGain.toDouble()) +
                        (if (clashDD) mapOf(ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM to 1.0)
                        else emptyMap()) else emptyMap()),
                incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = (exit + planSourceBeforeStrike).roundToLong(),
                choreography = localMove, placementReasons = listOfNotNull(move.technique.displayName,
                    CandidateGenerator.ENTRY_GROOVE_TAG.takeIf { !relaxedAdmission && chosenEnergetic && candidateGroove != null },
                    CandidateGenerator.ENTRY_BUILDUP_TAG.takeIf { context.headBuildupStart == cue },
                    "Outro energy rescue".takeIf { bed != null },
                    "Auto-outro ${usableOutro?.beats?.div(4)}-bar rhythmic loop".takeIf { usableOutro != null },
                    "Muffled auto-intro hook teaser".takeIf { extTeaser != null }),
            )
            // Freeze source/event identity as well as a wall-clock timestamp.
            // Final render geometry can then prove that it plays the chosen
            // musical event, including native-rate/open-format arrivals.
            var eventPlan = MusicalEventAlignment.freeze(plan, out, incoming)
            if (clashDD) {
                // The gradual opening lets B's voice through in the last two bars. If both songs sing there,
                // B stays in the tunnel until the drop instead.
                val from = (beforeStrike - 2 * bar).toDouble() + planApproach
                val to = swap.toDouble()
                val aFrom = eventPlan.outgoingRhythmAt(from); val aTo = eventPlan.outgoingRhythmAt(to)
                val bFrom = eventPlan.incomingAt(from); val bTo = eventPlan.incomingAt(to)
                if (out.lyricSpans.any { it.startMs < aTo && it.endMs > aFrom } &&
                    incoming.lyricSpans.any { it.startMs < bTo && it.endMs > bFrom }) {
                    eventPlan = eventPlan.copy(recipeParams = eventPlan.recipeParams +
                        (ForbiddenFxGuard.DOUBLE_DROP_TUNNEL_PARAM to 1.0))
                }
            }
            var closeIncoming = false
            val safePlan = if (roll || move.technique == DjTechnique.HARMONIC_RISER) {
                val curves = ClubEngineCurves(eventPlan, localMove)
                val startMs = eventPlan.outgoingRhythmAt(curves.rollStart * 1000.0)
                val endMs = eventPlan.outgoingRhythmAt(curves.gapStart * 1000.0)
                val vocal = loopVocalEvidence(out, startMs, endMs)
                val safe = out.gridConfidence >= .65f && usableOutro == null && vocal != null &&
                    vocal.mean < .22f && vocal.peak < .45f && loopSectionIsSafe(out, startMs, endMs) &&
                    out.lyricSpans.none { it.startMs < endMs && it.endMs > startMs }
                if (!safe && roll) continue
                if (safe && duringBlend) return legacyPlacement()
                // B's fader and filter both open into the strike, so a voice in B over the
                // same window sounds underneath A's roll even when A itself is clean. Apply
                // the outgoing thresholds to B's mapped window: prefer a placement that is
                // vocal-free on both sides, and only fall back to keeping B closed until
                // the slam (rollIncomingClosed, executed in ClubEngineCurves) when none exists.
                // An empty mapped window means B is still held silent before its hold point.
                val inStartMs = eventPlan.incomingAt(curves.rollStart * 1000.0)
                val inEndMs = eventPlan.incomingAt(curves.gapStart * 1000.0)
                val inVocal = if (roll) loopVocalEvidence(incoming, inStartMs, inEndMs) else null
                val inSafe = !roll || inEndMs <= inStartMs ||
                    (incoming.gridConfidence >= .65f && inVocal != null &&
                        inVocal.mean < .22f && inVocal.peak < .45f &&
                        incoming.lyricSpans.none { it.startMs < inEndMs && it.endMs > inStartMs })
                closeIncoming = roll && safe && !inSafe
                if (safe) eventPlan.copy(recipeParams = eventPlan.recipeParams + ("beatRollSafe" to 1.0) +
                    if (closeIncoming) mapOf("rollIncomingClosed" to 1.0) else emptyMap()) else eventPlan
            } else eventPlan
            val placed = harmonicAndBass(request, safePlan, localMove, swap, planRelease)
                ?.let { arrangeMuffle(it, context) }
                ?.let { stampAudibleExposure(it, request, baseInFloor, incomingBar) } ?: continue
            // The deeper reach below Festival takes the slot from a blend that holds its beat, so it has to hold it as
            // well: s04 > tiwycf lands both drops and then runs 40-60 ms apart to the end. Festival keeps its choice.
            if (trueDD && cue > entryCueCeiling && request.djLevel != DjLevel.FESTIVAL) {
                val lags = AcousticMixVerifier.gridKickLags(request, placed).map { abs(it) }.sorted()
                val most = lags.getOrNull(((lags.size - 1) * .8).toInt())
                if (most == null || most > MARRIED_MAX_JITTER_MS) continue
            }
            // A long native hold may span a real outgoing breakdown or fade.
            // Try the next shorter phrase here, rather than spending every
            // placement attempt on eight bars that cannot carry their energy.
            if (move.nativeDrop) {
                val report = AcousticMixVerifier.verify(request, placed, EnvelopeAcousticProbeProvider)
                val catastrophic = report.gates[AcousticGate.G4_ENERGY] == false &&
                    AcousticHardDefect.ENERGY_HOLE in report.hardDefects &&
                    (report.metrics["energyDipLu"] ?: 0.0) >= 24.0
                if ((!relaxedAdmission && report.verdict == AcousticVerdict.FAILED) || catastrophic) continue
            }
            // Backstop for teaser/loop detours: a payoff-gated move whose frozen landing
            // is not on a real B drop is not placed at this length; keep searching.
            if (payoffGated && ForbiddenFxGuard.payoffScore(incoming,
                    ForbiddenFxGuard.planLandingMs(request, placed)) < ForbiddenFxGuard.REAL_DROP_MIN_SCORE) continue
            if (trueDD && !ForbiddenFxGuard.hasVerifiedDoubleDrop(incoming,
                    ForbiddenFxGuard.planLandingMs(request, placed), outgoingSide = false)) continue
            if (closeIncoming) {
                if (rollClosedFallback == null) rollClosedFallback = placed
                continue
            }
            return placed
        }
        return rollClosedFallback ?: if (duringBlend) legacyPlacement() else null
    }

    private fun harmonicAndBass(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        move: Vc108Choreography,
        swap: Long,
        release: Long,
    ): TransitionPlanV1? {
        val out = request.outTrack
        val incoming = request.inTrack
        val outAt = plan.outgoingAt(swap.toDouble())
        val inAt = plan.incomingAt(swap.toDouble())
        val outStem = out.structure.stemBarChroma.getOrNull(out.beatIndexAt(outAt) / 4)
        val inStem = incoming.structure.stemBarChroma.getOrNull(incoming.beatIndexAt(inAt) / 4)
        val melody = outStem?.vocal?.takeIf { outStem.vocalDb > -75f && it.size == 12 && it.any { v -> v > 0f } }
            ?: outStem?.other?.takeIf { it.size == 12 && it.any { v -> v > 0f } }
            ?: out.perBeatChroma.getOrNull(out.beatIndexAt(outAt))
            ?: out.structure.barChroma12.getOrNull(out.beatIndexAt(outAt) / 4)
        val backing = inStem?.other?.takeIf { it.size == 12 } ?: incoming.perBeatChroma.getOrNull(incoming.beatIndexAt(inAt))
            ?: incoming.structure.barChroma12.getOrNull(incoming.beatIndexAt(inAt) / 4)
        val harmony = if (melody != null && backing != null) VocalChordConsonance.evaluateHarmonyOptions(melody, backing) else null
        val vocalDelta = if (outStem != null && inStem != null && minOf(outStem.vocalDb, inStem.vocalDb) > -75f)
            outStem.vocalDb - inStem.vocalDb else 0f
        val bed = move.technique == DjTechnique.INSTRUMENTAL_BED
        val holdMs = ((plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000).roundToLong()
        val tempoClock = BlendTempoClock.from(plan)
        val vocalEntry = if (bed) {
            // vc94 C4 clears A's voice one bar before B's actual vocal entry.
            // Use detected entries, never a made-up section/genre assumption.
            val from = plan.incomingAt(holdMs.toDouble())
            val until = plan.incomingAt(release.toDouble())
            val entries = incoming.withExternalLyrics(request.lyricsIn).lyricSpans.map { it.startMs } +
                incoming.beatsMs.filter { it in from..until &&
                    (TrackSignalOps.vocalAtMs(incoming, it) ?: 0f) >= .45f &&
                    (TrackSignalOps.vocalAtMs(incoming, (it - 250).coerceAtLeast(0)) ?: 0f) < .45f }
            entries.asSequence().filter { it in from..until }.map {
                tempoClock?.mixTimeAtAdvance(DeckTarget.IN, (it - plan.frozenEntryMs) / 1000.0)
                    ?.times(1000)?.roundToLong() ?: (holdMs + ((it - from) / move.incomingRate).roundToLong())
            }.filter { it >= holdMs + plan.barDurationMs && it < release - 40 }.minOrNull() ?: return null
        } else null
        val finish = if (bed) null else request.outgoingVocalFinishAt(outAt, plan.frozenExitMs,
            plan.outgoingAt((release - VOCAL_RELEASE_MS).toDouble()))?.let { finishAt ->
            (tempoClock?.mixTimeAtAdvance(DeckTarget.OUT, (finishAt - plan.frozenExitMs) / 1000.0)
                ?.times(1000)?.roundToLong() ?: (swap + (finishAt - outAt) / move.outgoingRate).roundToLong())
                .takeIf { it in 0..(release - VOCAL_RELEASE_MS) }
        }
        val globalKeyClash = move.technique == DjTechnique.PHRASE_BLEND && move.beatMatched && !move.nativeDrop &&
            out.keyConfidence >= .65f && incoming.keyConfidence >= .65f &&
            CamelotKey.compatibilityScore(out.keyCamelot, incoming.keyCamelot, out.keyConfidence, incoming.keyConfidence) < .5
        val craft = move.craft
        val craftKeyClash = craft != null && craft.move == CraftMove.MARRIED && craft.mask.keyClash
        val keyClashBlend = globalKeyClash || craftKeyClash
        // Craft 7: the separated drum lead failed its bleed acceptance on every real key-clash pair,
        // so key clashes always take the dry band masks. See KEY_CLASH_DRUM_LEAD_ENABLED.
        val drumsOnlyLead = KEY_CLASH_DRUM_LEAD_ENABLED && keyClashBlend &&
            request.stemsExpected && !request.preferNoStemVariant
        // With both vocal splits prepared, a vocal-clashing craft tease keeps B's voice out of A's way
        // through its own vocal stem. Dry renders keep the existing craft curves untouched.
        val craftVocalDuck = !keyClashBlend && craft?.mask?.vocalClash == true &&
            request.stemsExpected && !request.preferNoStemVariant
        val fittedChopFinish = if (!bed && finish == null && craft?.move == CraftMove.MARRIED && craftVocalDuck &&
            (move.tempoGlide?.settleSeconds ?: 0.0) <= 0.0
        ) request.fittedVocalChopFinishMs(plan, swap, release) else null
        val vocalFinish = finish ?: fittedChopFinish
        val stemTargets = if (request.preferNoStemVariant) emptySet() else buildSet {
            when (move.technique) {
                DjTechnique.PHRASE_BLEND -> when {
                    drumsOnlyLead -> StemKind.entries.forEach { add(DeckStemRequirement(DeckTarget.IN, it)) }
                    craftVocalDuck -> {
                        add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS))
                        add(DeckStemRequirement(DeckTarget.IN, StemKind.VOCALS))
                    }
                }
                DjTechnique.INSTRUMENTAL_BED -> {
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS))
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.OTHER))
                }
                DjTechnique.GROOVE_TRADE -> if (request.stemsExpected) {
                    for (deck in DeckTarget.entries) StemKind.entries.forEach { add(DeckStemRequirement(deck, it)) }
                }
                DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER ->
                    StemKind.entries.forEach { add(DeckStemRequirement(DeckTarget.OUT, it)) }
                DjTechnique.LOOP_EXTEND_RIDE -> if (finish != null) add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)) else Unit
                DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE -> {
                    for (deck in DeckTarget.entries) {
                        add(DeckStemRequirement(deck, StemKind.DRUMS))
                        if (move.technique == DjTechnique.STAGGERED_STEM_SHUFFLE) {
                            add(DeckStemRequirement(deck, StemKind.OTHER))
                            if (finish != null) add(DeckStemRequirement(deck, StemKind.VOCALS))
                        }
                    }
                }
                else -> Unit
            }
        }
        val approach = plan.approachMs.roundToLong()
        val beatMs = plan.barDurationMs / 4.0
        val incomingHoldMs = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
        val swaps = when (move.technique) {
            DjTechnique.DOUBLE_DROP -> listOf(swap to DeckTarget.IN)
            DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE -> listOf((approach + 16 * beatMs).roundToLong() to DeckTarget.IN,
                (approach + 24 * beatMs).roundToLong() to DeckTarget.OUT, swap to DeckTarget.IN)
            DjTechnique.STAGGERED_STEM_SHUFFLE -> listOf(approach + (release - approach) / 4 to DeckTarget.IN)
            else -> listOf(swap to DeckTarget.IN)
        }.filter { (time, _) -> time in (incomingHoldMs.roundToLong() + 20)..(release - 20) }.sortedBy { it.first }
        fun windowedBassP75(track: TrackAnalysisV3, fromMixMs: Double, toMixMs: Double, sourceAt: (Double) -> Long): Double? {
            if (track.perBeatSubBassRmsDb.isEmpty() || track.beatsMs.isEmpty()) return null
            val stepMs = beatMs.coerceAtLeast(150.0)
            val samples = mutableListOf<Double>()
            var t = fromMixMs
            while (t <= toMixMs + 1.0) {
                track.bassAt(sourceAt(t))?.let { samples += it }
                t += stepMs
            }
            if (samples.isEmpty()) return null
            samples.sort()
            val idx = ((samples.size - 1) * 0.75).roundToLong().toInt().coerceIn(0, samples.lastIndex)
            return samples[idx]
        }
        var bassOwner = DeckTarget.OUT
        val bassEdges = if (move.nativeDrop) emptyList() else swaps.mapNotNull { (time, target) ->
            // Beat-matched overlaps use windowed P75 sub-bass presence across +-2 bars so a single-beat
            // kick rest never leaves dual basslines uncarved; non-beatmatched structural handovers keep
            // the instant check to preserve owner-approved Take 1B/AP5/AP8 curves.
            val (outgoingBass, incomingBass, maxDeltaDb) = if (move.beatMatched) {
                val winStart = maxOf(incomingHoldMs, time - 2.0 * plan.barDurationMs)
                val winEnd = minOf(release.toDouble(), time + 2.0 * plan.barDurationMs)
                Triple(
                    windowedBassP75(out, winStart, winEnd) { plan.outgoingRhythmAt(it) },
                    windowedBassP75(incoming, winStart, winEnd) { plan.incomingAt(it) },
                    14.0,
                )
            } else {
                Triple(
                    out.bassAt(plan.outgoingAt(time.toDouble())),
                    incoming.bassAt(plan.incomingAt(time.toDouble())),
                    12.0,
                )
            }
            if (target != bassOwner && outgoingBass != null && incomingBass != null &&
                minOf(outgoingBass, incomingBass) > -55 && abs(outgoingBass - incomingBass) <= maxDeltaDb
            ) {
                bassOwner = target
                LinkedBassEdge(time, target)
            } else null
        }.distinctBy { it.mixMs }
        if (move.technique == DjTechnique.BASS_TRADE && bassEdges.isEmpty()) return null
        // Coordinate centre and skirt from one predicted-audible model: refine a single
        // ownership centre only where the incoming deck is sustained-material, and stamp the
        // per-deck skirt so a zeroed lane is cleaned only while the owner audibly carries sub.
        // The centre may only move an exchange the gate above actually authored: with no edge
        // (or several) the strike exchange stands, so bassSwap, bassEdges and bassExchangeSec
        // always describe the same rendered handoff, and a refined single edge keeps its
        // original owner. Both decisions are evaluated on this stamped candidate lineage —
        // the centre search on the strike-stamped candidate, the skirt stamps on the
        // refined candidate whose lanes will render — never on the pre-stamp plan.
        // Selection and ranking are untouched: no cue cost is applied here.
        val strikeSec = swap / 1000.0
        val stamped = plan.copy(planId = when {
                drumsOnlyLead -> plan.planId + "-drumlead"
                craftVocalDuck -> plan.planId + "-vocduck"
                else -> plan.planId
            },
            requiredStems = stemTargets, hasNoStemVariant = plan.hasNoStemVariant && stemTargets.isEmpty(),
            recipeParams = plan.recipeParams + (vocalEntry?.let { mapOf("vocalEntrySec" to it / 1000.0) } ?: emptyMap()) +
                (if (globalKeyClash || (craftKeyClash && drumsOnlyLead))
                    mapOf("phraseKeyClash" to 1.0, "phraseDrumLead" to if (drumsOnlyLead) 1.0 else 0.0)
                    else emptyMap()) +
                (if (craftVocalDuck) mapOf("craftVocalDuck" to 1.0) else emptyMap()) +
                (if (fittedChopFinish != null) mapOf(VocalTakeoff.FITTED_PARAM to 1.0) else emptyMap()) +
                mapOf("bassExchangeSec" to strikeSec),
            outgoingPitchSemitones = 0, choreography = move.copy(bassSwap = bassEdges.isNotEmpty(), bassEdges = bassEdges,
            melodySwap = harmony?.let { it.recommendMelodySwap || it.bestShiftSemitones != 0 } ?: run {
                val a = CamelotKey.parse(out.keyCamelot)
                val b = CamelotKey.parse(incoming.keyCamelot)
                a != null && b != null && a.compatibilityScore(b) < .5
            },
            vocalFinishOffsetMs = vocalFinish,
            outgoingVocalMuteMs = vocalEntry?.minus(40) ?: move.outgoingVocalMuteMs,
            incomingVocalDelayMs = if (bed || move.technique == DjTechnique.GROOVE_TRADE) 0 else
                maxOf(finish?.let { maxOf(it, swap) } ?: 0, release.takeIf { (move.tempoGlide?.settleSeconds ?: 0.0) > 0 } ?: 0),
            outgoingVocalMatchDb = (-vocalDelta).coerceIn(-8f, 0f), incomingVocalMatchDb = vocalDelta.coerceIn(-8f, 0f)))
        val refinedCentre = if (bassEdges.size == 1)
            BassContinuity.chooseExchangeCentreSec(request, stamped, strikeSec) else null
        val exchangeSec = refinedCentre ?: strikeSec
        val refined = if (refinedCentre != null) stamped.copy(
            recipeParams = stamped.recipeParams + mapOf("bassExchangeSec" to exchangeSec),
            choreography = requireNotNull(stamped.choreography).copy(
                bassEdges = listOf(bassEdges.single().copy(mixMs = (refinedCentre * 1000).roundToLong())))) else stamped
        val (bassSkirtOut, bassSkirtIn) = BassContinuity.skirtStamps(request, refined, exchangeSec)
        return refined.copy(recipeParams = refined.recipeParams + mapOf(
            "bassSkirtOut" to if (bassSkirtOut) 1.0 else 0.0,
            "bassSkirtIn" to if (bassSkirtIn) 1.0 else 0.0))
    }

    /** Let B answer a dip in A's line, not just the drop. Freeze the windows before scoring so the
     * verifier, preview and player all hear the same arrangement. No inferred silence in missing data. */
    private fun arrangeMuffle(plan: TransitionPlanV1, context: PlacementContext): TransitionPlanV1 {
        val move = plan.choreography ?: return plan
        if (move.technique != DjTechnique.MUFFLE_FILTER_OPEN || !move.beatMatched || move.nativeDrop ||
            move.outgoingLoopStartSec != null || move.incomingLoopStartSec != null || move.bedCarry != null ||
            context.out.beatsPerBar != 4 || context.incoming.beatsPerBar != 4 ||
            minOf(context.out.gridConfidence, context.incoming.gridConfidence) < TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE
        ) return plan
        val clock = BlendTempoClock.from(plan)
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        val beat = plan.barDurationMs / 4.0
        val start = maxOf(plan.approachMs, (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000)
        val sourceBeat = plan.recipeParams["incomingBeatSec"] ?: return plan
        val advance = clock?.advance(DeckTarget.IN, strike / 1000) ?: 0.0
        // Count half-bars back from the frozen downbeat, including the changing tempo of a glide.
        fun at(beats: Int) = clock?.mixTimeAtAdvance(DeckTarget.IN, advance - beats * sourceBeat)?.times(1000)
            ?: (strike - beats * beat)
        data class Cell(val from: Double, val to: Double, val a: LoopVocalEvidence, val b: LoopVocalEvidence,
            val aLine: Boolean, val bLine: Boolean, val match: Double) {
            fun window(end: Double = to) = MuffleWindow(from / 1000, end / 1000, match)
        }
        val cells = (4..24 step 2).mapNotNull { beats ->
            val from = at(beats)
            val to = at(beats - 2)
            if (from < start + beat || to > strike - beat || to - from < beat) return@mapNotNull null
            val a0 = plan.outgoingAt(from); val a1 = plan.outgoingAt(to)
            val b0 = plan.incomingAt(from); val b1 = plan.incomingAt(to)
            val a = loopVocalEvidence(context.out, a0, a1) ?: return@mapNotNull null
            val b = loopVocalEvidence(context.incoming, b0, b1) ?: return@mapNotNull null
            val aDb = context.out.shortTermLufsAt((a0 + a1) / 2) ?: return@mapNotNull null
            val bDb = context.incoming.shortTermLufsAt((b0 + b1) / 2) ?: return@mapNotNull null
            if (bDb < context.incoming.loudSectionP90Lufs - 12) return@mapNotNull null
            Cell(from, to, a, b, context.out.lyricSpans.any { it.startMs < a1 && it.endMs > a0 },
                context.incoming.lyricSpans.any { it.startMs < b1 && it.endMs > b0 },
                10.0.pow((aDb - bDb) / 20))
        }
        // A sustained change relative to the preceding line, not a single low vocal frame.
        fun Cell.room() = !aLine && a.mean < .39f && a.peak < .60f
        val reply = cells.filter { it.room() && it.from >= strike - 16 * beat }.mapNotNull { cell ->
            val prior = cells.firstOrNull { it.to == cell.from } ?: return@mapNotNull null
            val dip = prior.a.mean - cell.a.mean
            if (dip < .08f) null else cell to dip
        }.maxByOrNull { it.second }?.first ?: return plan
        var end = reply.to
        for (cell in cells.asReversed()) if (cell.from == end && cell.room()) end = cell.to
        // Where B is less sung, give its rhythm the top band underneath A's preceding line.
        val rhythm = cells.filter { !it.bLine && it.to + 2 * beat <= reply.from && it.b.mean < .30f &&
            it.b.peak < .60f && it.a.mean > it.b.mean + .10f }
        val backing = rhythm.maxByOrNull { it.a.mean - it.b.mean }?.let { bed ->
            var tail = bed.to
            for (cell in rhythm.asReversed()) if (cell.from == tail) tail = cell.to
            bed.window(tail)
        }
        val params = reply.window(end).params(MuffleWindow.REPLY) + backing?.params(MuffleWindow.BED).orEmpty()
        return plan.copy(recipeParams = plan.recipeParams + params,
            placementReasons = plan.placementReasons + "Incoming reply under outgoing bass")
    }

    private fun stampAudibleExposure(
        plan: TransitionPlanV1,
        request: PlannerRequest,
        baseInFloor: Long,
        incomingBar: Long,
    ): TransitionPlanV1 {
        val move = plan.choreography ?: return plan
        if (plan.recipeParams["clubEngine"] != 1.0) return plan
        val curves = ClubEngineCurves(plan, move, hasFullGrooveStems(request, plan))
        val firstAudibleMixSec = curves.firstAudibleInMixSec(0.15f)
        val firstAudibleSourceMs = plan.incomingAt(firstAudibleMixSec * 1000.0)
        val silentAdvanceMs = (firstAudibleSourceMs - plan.frozenEntryMs).coerceAtLeast(0L)
        val reasons = if ("Incoming opening preserved" in plan.placementReasons &&
            firstAudibleSourceMs > baseInFloor + incomingBar
        ) {
            plan.placementReasons.map {
                if (it == "Incoming opening preserved") "Late fader rise at ${firstAudibleSourceMs}ms source" else it
            }
        } else plan.placementReasons
        return plan.copy(
            recipeParams = plan.recipeParams + mapOf(
                "firstAudibleInMixSec" to firstAudibleMixSec,
                "firstAudibleInSourceMs" to firstAudibleSourceMs.toDouble(),
                "silentAdvanceMs" to silentAdvanceMs.toDouble(),
            ),
            placementReasons = reasons,
        )
    }

    /** Places worth finishing a handover on: B's groove, its strong arrivals and confident loud section starts. */
    private fun landingArrivals(track: TrackAnalysisV3, grooveMs: Long, arrivals: List<Long>, barMs: Long): List<Long> {
        val closing = setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.SILENCE)
        val sections = track.structure.sections.filter { section ->
            section.confidence >= .65f && section.type !in closing &&
                (TrackSignalOps.meanEnergyInWindow(track, section.startMs, section.startMs + 4 * barMs) ?: 0.0) >= .60
        }.map { it.startMs }
        // The groove detector reacts once the music is already loud, up to two bars after the event that started it.
        val onset = arrivals.filter { it in (grooveMs - 2 * barMs)..grooveMs }.minOrNull() ?: grooveMs
        return (listOf(onset) + arrivals + sections).filter { it >= onset }
            .map { TrackSignalOps.snapToDownbeat(track, it, barMs) }.distinct().sorted()
    }

    /** A carries B's quiet run-up only if none of its two-bar windows drops away before the landing. */
    /**
     * A-audibility over the full played span of a seeded quiet entry, loop wraps
     * included: the pre-loop segment, the loop slice itself (repeated), and — only
     * when the loop actually releases before the strike — the post-loop source
     * range played after that release. Each played segment must hold the same
     * per-window energy floor as [holdsUntilLanding]; empty segments pass.
     */
    internal fun seededQuietHolds(out: TrackAnalysisV3, fromMs: Long, strikePlayedMs: Long,
        loop: QuantizedLoopSlice?, barMs: Long, loopReleasePlayedMs: Long? = null): Boolean {
        if (loop == null || loop.endMs <= loop.startMs) {
            return holdsUntilLanding(out, fromMs, strikePlayedMs, barMs)
        }
        val preEnd = minOf(loop.startMs, strikePlayedMs)
        if (preEnd > fromMs && !holdsUntilLanding(out, fromMs, preEnd, barMs)) return false
        if (strikePlayedMs <= loop.startMs) return true
        if (!holdsUntilLanding(out, loop.startMs, loop.endMs, barMs)) return false
        val releasePlayed = loopReleasePlayedMs ?: return true
        if (releasePlayed >= strikePlayedMs) return true
        return holdsUntilLanding(out, loop.endMs, loop.endMs + (strikePlayedMs - releasePlayed), barMs)
    }

    private fun holdsUntilLanding(track: TrackAnalysisV3, fromMs: Long, landingMs: Long, barMs: Long): Boolean {
        if (track.energyCurve.isEmpty() || barMs <= 0L || landingMs <= fromMs) return false
        return generateSequence(fromMs) { it + 2 * barMs }.takeWhile { it < landingMs }.all { at ->
            (TrackSignalOps.meanEnergyInWindow(track, at, minOf(landingMs, at + 2 * barMs)) ?: 0.0) >= .50
        }
    }

    /**
     * Where A's closing fade begins, or null. Only measured loudness counts (see [naturalFade]): an
     * OUTRO_FADING span or FADE_OUT label alone, a plain quieter outro or a 4 dB dip no longer qualifies.
     * A sub-bass drop-out at the very end is kept as a separate, non-fade collapse point.
     */
    private fun fadingStart(track: TrackAnalysisV3): Long? {
        naturalFade(track)?.let { return it.startMs }
        val bass = track.perBeatSubBassRmsDb
        if (bass.size >= 32 && bass.size == track.beatsMs.size && bass.dropLast(16).takeLast(16).any { it > -42f } &&
            bass.takeLast(8).all { it < -54f }) {
            val dropout = bass.indexOfLast { it > -54f } + 1
            return track.beatsMs.getOrNull(dropout)?.takeIf { it < TrackSignalOps.safeOutEndMs(track) }
        }
        return null
    }

    /**
     * Put B's takeover on B's own grid. The cue is chosen on a bar, but tempo glides and joint-bar
     * rounding can carry the strike up to a couple of beats off B's downbeat (West End -> Fig Leaf
     * landed 806 ms off while every check passed). Shift B's source by the residual so the strike
     * lands on B's nearest phrase start, else its nearest downbeat, within half a bar. Moves with an
     * incoming loop or a native-rate drop own their own landing and are left alone.
     */
    internal fun snapIncomingLanding(plan: TransitionPlanV1, incoming: TrackAnalysisV3, strikeMixMs: Double): TransitionPlanV1 {
        val move = plan.choreography ?: return plan
        if (!move.beatMatched || move.nativeDrop || move.incomingLoopStartSec != null ||
            move.incomingLoopStartMixSec != null || incoming.gridConfidence < .45f || incoming.downbeatsMs.isEmpty()) return plan
        val source = plan.incomingAt(strikeMixMs).toDouble()
        // A landing already on one of B's own arrivals (a drop or a section start) is the event the move
        // was built for; snapping it to a grid line would pull the strike off the drop.
        if (incoming.structure.drops.any { abs(it.timeMs - source) <= 60 } ||
            incoming.structure.sections.any { abs(it.startMs - source) <= 60 }) return plan
        val halfBar = TrackSignalOps.barDurationMs(incoming) / 2.0
        val phrase = incoming.structure.phrases.asSequence().filter { it.confidence >= .5f }.map { it.timeMs.toDouble() }
            .filter { abs(it - source) <= halfBar }.minByOrNull { abs(it - source) }
        val target = phrase ?: incoming.downbeatsMs.asSequence().map { it.toDouble() }
            .filter { abs(it - source) <= halfBar }.minByOrNull { abs(it - source) } ?: return plan
        val delta = (target - source).roundToLong()
        if (abs(delta) <= 15) return plan
        val entry = plan.frozenEntryMs + delta
        if (entry < 0 || entry >= incoming.durationMs) return plan
        return plan.copy(frozenEntryMs = entry)
    }

    private fun snapToBeatGrid(track: TrackAnalysisV3, targetMs: Long, beatMs: Double): Long {
        if (track.gridConfidence < MIN_BLEND_GRID_CONFIDENCE || !beatMs.isFinite() || beatMs <= 0.0) return targetMs
        val toleranceMs = minOf((0.35 * beatMs).roundToLong(), 40L).coerceAtLeast(1L)
        val downbeat = track.downbeatsMs.minByOrNull { abs(it - targetMs) }
            ?.takeIf { abs(it - targetMs) <= toleranceMs }
        if (downbeat != null) return downbeat
        return track.beatsMs.minByOrNull { abs(it - targetMs) }
            ?.takeIf { abs(it - targetMs) <= toleranceMs }
            ?: targetMs
    }

    private fun Double?.orDefault(default: Double) = this ?: default
}

private fun TrackAnalysisV3.withExternalLyrics(lyrics: List<LyricSpanMs>): TrackAnalysisV3 =
    if (lyrics.isEmpty()) this else copy(lyricSpans = lyricSpans + lyrics.map { LyricPhraseSpan(it.startMs, it.endMs) })

/**
 * When A has no line end before the blend closes, A can still leave on a fitted four-beat vocal chop
 * if A is singing at the landing and B has a clean four-beat gap before its own voice enters.
 * Returns A's chop end in mix ms, or null when either side does not fit.
 */
internal fun PlannerRequest.fittedVocalChopFinishMs(
    plan: TransitionPlanV1,
    swapMs: Long,
    releaseMs: Long,
): Long? {
    if (outTrack.beatsPerBar != 4 || inTrack.beatsPerBar != 4) return null
    val chopEndMs = swapMs + plan.barDurationMs
    if (chopEndMs > releaseMs - VOCAL_RELEASE_MS) return null
    val outAt = plan.outgoingAt(swapMs.toDouble())
    val outSinging = (TrackSignalOps.meanVocalInWindow(outTrack, outAt - 250L, outAt + 500L) ?: 0f) >= 0.45f ||
        outTrack.withExternalLyrics(lyricsOut).lyricSpans.any { outAt in it.startMs until it.endMs }
    if (!outSinging) return null
    val inAt = plan.incomingAt(swapMs.toDouble())
    val inBeatMs = plan.recipeParams["incomingBeatSec"]?.times(1000.0)
        ?: TrackSignalOps.beatDurationMs(inTrack).toDouble()
    if (!inBeatMs.isFinite() || inBeatMs <= 0.0) return null
    val gapStartMs = inAt + (inBeatMs * 0.75).roundToLong()
    val meanStartMs = inAt + inBeatMs.roundToLong()
    val meanEndMs = inAt + (inBeatMs * 3.25).roundToLong()
    val guardEndMs = inAt + (inBeatMs * 3.45).roundToLong()
    val lyricEndMs = inAt + (inBeatMs * 3.5).roundToLong()
    val curve = inTrack.vocalPresence50fps
    if (curve.isEmpty() || guardEndMs > inTrack.durationMs) return null
    val meanVocal = TrackSignalOps.meanVocalInWindow(inTrack, meanStartMs, meanEndMs) ?: return null
    if (meanVocal >= 0.15f) return null
    if (inTrack.withExternalLyrics(lyricsIn).lyricSpans.any { it.startMs < lyricEndMs && it.endMs > meanStartMs }) return null
    val firstFrame = (gapStartMs.coerceAtLeast(0L) / TrackSignalOps.VOCAL_FRAME_MS).toInt()
    val lastFrame = ((guardEndMs - 1L) / TrackSignalOps.VOCAL_FRAME_MS).toInt()
    if (firstFrame < 0 || lastFrame < firstFrame || lastFrame >= curve.size) return null
    val maxRun = 8 // 160 ms at 50 fps
    var run = 0
    for (i in firstFrame..lastFrame) {
        val frameMs = i * TrackSignalOps.VOCAL_FRAME_MS
        if (inTrack.vocalCoverageMs.isNotEmpty() &&
            inTrack.vocalCoverageMs.none { frameMs >= it.startMs && frameMs < it.endMs }
        ) return null
        val v = curve[i]
        if (!v.isFinite()) return null
        if (v >= 0.45f) {
            run++
            if (run >= maxRun) return null
        } else {
            run = 0
        }
    }
    return chopEndMs
}

/** Absolute source bounds; both ends are analyzed downbeats, never rounded seconds. */
data class QuantizedLoopSlice(val startMs: Long, val endMs: Long, val beats: Int)

private fun loopDownbeats(track: TrackAnalysisV3): List<Long> = track.downbeatsMs.ifEmpty {
    track.beatsMs.filterIndexed { index, _ -> index % track.beatsPerBar.coerceIn(2, 12) == 0 }
}.distinct().sorted()

private fun phraseMarks(track: TrackAnalysisV3, marks: List<Long>, barMs: Long): List<Long> {
    val phraseBars = TrackSignalOps.phraseBars(track)
    val anchor = track.structure.phraseAnchorBar.coerceAtLeast(0)
    val snappedPhrases = track.structure.phrases.map { TrackSignalOps.snapToDownbeat(track, it.timeMs, barMs) }
    val stridedMarks = marks.filterIndexed { index, _ -> ((index - anchor) % phraseBars + phraseBars) % phraseBars == 0 }
    return (snappedPhrases + stridedMarks).distinct().sorted().ifEmpty { marks }
}

internal fun quantizedLoopReleaseMixMs(
    slice: QuantizedLoopSlice,
    startMixMs: Double,
    releaseMixMs: Double,
    outgoingRate: Double,
): Double? {
    val cycleMs = (slice.endMs - slice.startMs) / outgoingRate
    if (!cycleMs.isFinite() || cycleMs <= 0.0 || !startMixMs.isFinite() || startMixMs >= releaseMixMs) return null
    val cycles = floor((releaseMixMs - startMixMs + 1e-6) / cycleMs).toLong()
    if (cycles < 1) return null
    return (startMixMs + cycles * cycleMs).coerceAtMost(releaseMixMs)
}

/** A captured outro loop re-timed onto the shared mix beat: rate, approach and release move together. */
internal class OutroLoopLock(
    val outgoingRate: Double,
    val approachMs: Long,
    val releaseMs: Long,
    val loopStartMixMs: Double,
    val loopReleaseMixMs: Double,
)

private const val LOOP_LOCK_TRIM_MS = 120L
private const val LOOP_LOCK_MAX_STRIKE_OFFSET_MS = 3.0

/**
 * Plan rounds the strike source to whole milliseconds while geometry wraps the loop on exact frames.
 * A strike landing this close BEFORE a wrap is read on opposite sides by the two, a whole loop apart.
 */
private val LOOP_LOCK_WRAP_HAZARD_MS = -.65..0.08

/**
 * A real outro bar is rarely the track's average bar, so the loop's own cycle (`end - start`) is the
 * tempo the outgoing deck must play for its kicks to stay on the incoming deck's beats. The source is
 * unchanged; only the playback rate, and the approach/release by a few milliseconds, move so the strike
 * lands on a loop boundary. Returns null (caller keeps the unlocked plan) when no trim lands cleanly.
 */
internal fun lockOutroLoop(
    slice: QuantizedLoopSlice,
    exit: Long,
    approach: Long,
    release: Long,
    beforeStrike: Long,
    beat: Double,
    outgoingRate: Double,
    runwayEnd: Long,
): OutroLoopLock? {
    val length = (slice.endMs - slice.startMs).toDouble()
    val rate = length / (slice.beats * beat)
    if (!rate.isFinite() || rate !in .75..1.35 || abs(rate - outgoingRate) > .05 * outgoingRate) return null
    val active = release - approach
    val trims: LongRange = if (approach > 0) -LOOP_LOCK_TRIM_MS..LOOP_LOCK_TRIM_MS else 0L..0L
    var best: OutroLoopLock? = null
    var bestScore = Double.MAX_VALUE
    for (trim in trims) {
        val trimmedApproach = approach + trim
        if (approach > 0 && trimmedApproach < 1) continue
        val lead = trimmedApproach * (1 + rate) / 2
        val gap = slice.startMs - exit - lead
        val strikeIntoLoop = exit + lead + beforeStrike * rate - slice.startMs
        if (gap < 0.0 || strikeIntoLoop < 0.0) continue
        val phase = strikeIntoLoop % length
        val offBoundary = if (phase > length / 2) phase - length else phase
        if (offBoundary in LOOP_LOCK_WRAP_HAZARD_MS || abs(offBoundary) > LOOP_LOCK_MAX_STRIKE_OFFSET_MS) continue
        val score = abs(offBoundary) + 1e-3 * abs(trim)
        if (score >= bestScore) continue
        val startMix = trimmedApproach + gap / rate
        val trimmedRelease = trimmedApproach + active
        val loopRelease = quantizedLoopReleaseMixMs(slice, startMix, trimmedRelease.toDouble(), rate) ?: continue
        if (slice.endMs + (trimmedRelease - loopRelease) * rate > runwayEnd + 1) continue
        bestScore = score
        best = OutroLoopLock(rate, trimmedApproach, trimmedRelease, startMix, loopRelease)
    }
    return best
}

private data class LoopVocalEvidence(val mean: Float, val peak: Float)

private fun loopVocalEvidence(track: TrackAnalysisV3, startMs: Long, endMs: Long): LoopVocalEvidence? {
    val curve = track.vocalPresence50fps
    if (curve.isEmpty() || endMs <= startMs) return null
    val first = (startMs / 20L).toInt().coerceAtLeast(0)
    val requestedLast = ((endMs - 1L) / 20L).toInt()
    if (first >= curve.size || requestedLast > curve.lastIndex) return null
    var sum = 0.0
    var peak = 0f
    var count = 0
    for (frame in first..requestedLast) {
        val at = frame * 20L
        if (track.vocalCoverageMs.isNotEmpty() && track.vocalCoverageMs.none { at >= it.startMs && at < it.endMs }) return null
        val value = curve[frame]
        if (!value.isFinite() || value !in 0f..1f) return null
        sum += value
        peak = maxOf(peak, value)
        count++
    }
    return if (count > 0) LoopVocalEvidence((sum / count).toFloat(), peak) else null
}

private fun phraseWorthyStart(track: TrackAnalysisV3, startMs: Long, sliceBeats: Int): Boolean {
    val toleranceMs = (TrackSignalOps.beatDurationMs(track) / 3L).coerceAtLeast(40L)
    if (track.structure.phrases.any { abs(it.timeMs - startMs) <= toleranceMs }) return true
    if (track.structure.sections.isEmpty()) return false
    val downs = track.downbeatsMs.distinct().sorted()
    val index = downs.indexOfFirst { abs(it - startMs) <= toleranceMs }
    val barsPerLoop = sliceBeats / track.beatsPerBar.coerceIn(2, 12)
    val anchor = track.structure.phraseAnchorBar
    return index >= 0 && barsPerLoop in setOf(1, 2, 4) &&
        ((index - anchor) % 4 + 4) % 4 == 0
}

private fun loopSectionIsSafe(track: TrackAnalysisV3, startMs: Long, endMs: Long): Boolean {
    if (track.structure.breakdowns.any { it.startMs < endMs && it.endMs > startMs } ||
        TrackSignalOps.effectiveDrops(track).any { it.timeMs in startMs until endMs } ||
        track.phraseSpans.any { it.startMs < endMs && it.endMs > startMs &&
            it.role in setOf(DjPhraseRole.BREAKDOWN_BEATLESS, DjPhraseRole.DEAD_SILENCE, DjPhraseRole.OUTRO_FADING,
                DjPhraseRole.VERSE_VOCAL) }
    ) return false
    val overlapping = track.structure.sections.filter { it.startMs < endMs && it.endMs > startMs }
    if (overlapping.size != 1) return false
    val section = overlapping.single()
    if (section.startMs > startMs || section.endMs < endMs || section.type in setOf(
            SectionType.SILENCE, SectionType.BREAKDOWN, SectionType.BUILD, SectionType.PRE_CHORUS, SectionType.FADE_OUT,
        )
    ) return false
    val grooveSection = section.loopable || section.type in setOf(
        SectionType.INTRO, SectionType.VERSE, SectionType.OUTRO, SectionType.INSTRUMENTAL,
        SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP,
    )
    val energy = section.energy.takeIf { it.isFinite() && it > 0f }?.toDouble()
        ?: TrackSignalOps.meanEnergyInWindow(track, startMs, endMs)
    val minEnergy = if (section.loopable || section.type in setOf(SectionType.INTRO, SectionType.OUTRO)) .25 else .35
    return grooveSection && energy != null && energy >= minEnergy
}

private fun loopEnergySeamIsSmooth(track: TrackAnalysisV3, startMs: Long, endMs: Long): Boolean {
    val barMs = minOf(TrackSignalOps.barDurationMs(track), (endMs - startMs) / 2)
    val headLufs = track.shortTermLufsAt(startMs + barMs / 2)
    val tailLufs = track.shortTermLufsAt(endMs - barMs / 2)
    if (headLufs != null && tailLufs != null && abs(headLufs - tailLufs) > 3.0) return false
    val head = TrackSignalOps.meanEnergyInWindow(track, startMs, startMs + barMs - 1) ?: return false
    val tail = TrackSignalOps.meanEnergyInWindow(track, endMs - barMs, endMs - 1) ?: return false
    return abs(head - tail) <= .18
}

private fun wrapChromaIsConsonant(track: TrackAnalysisV3, startMs: Long, endMs: Long): Boolean {
    val chroma = track.perBeatChroma
    if (chroma.isEmpty()) return true
    val headIndex = track.beatIndexAt(startMs)
    val tailTime = (endMs - TrackSignalOps.beatDurationMs(track)).coerceAtLeast(startMs)
    val tailIndex = track.beatIndexAt(tailTime)
    val head = chroma.getOrNull(headIndex)?.takeIf { it.size == 12 } ?: return false
    val tail = chroma.getOrNull(tailIndex)?.takeIf { it.size == 12 } ?: return false
    if ((head + tail).any { !it.isFinite() }) return false
    val dot = head.indices.sumOf { head[it].toDouble() * tail[it] }
    val norms = kotlin.math.sqrt(head.sumOf { it.toDouble() * it } * tail.sumOf { it.toDouble() * it })
    return norms > 1e-9 && dot / norms >= .72
}

private fun cleanPhraseSlice(track: TrackAnalysisV3, slice: QuantizedLoopSlice): Boolean {
    val vocal = loopVocalEvidence(track, slice.startMs, slice.endMs) ?: return false
    val lyricOverlap = track.lyricSpans.any { it.startMs < slice.endMs && it.endMs > slice.startMs }
    val beatStart = track.beatIndexAt(slice.startMs)
    val beatEnd = track.beatIndexAt(slice.endMs)
    if (beatEnd - beatStart != slice.beats || track.beatsMs.getOrNull(beatStart) != slice.startMs ||
        track.beatsMs.getOrNull(beatEnd) != slice.endMs) return false
    return vocal.mean < .22f && vocal.peak < .45f && !lyricOverlap &&
        phraseWorthyStart(track, slice.startMs, slice.beats) &&
        loopSectionIsSafe(track, slice.startMs, slice.endMs) &&
        loopEnergySeamIsSmooth(track, slice.startMs, slice.endMs) &&
        wrapChromaIsConsonant(track, slice.startMs, slice.endMs)
}

/**
 * An outro A-loop is legal only as whole bars starting on a phrase start. AutoOutroExtender's
 * cleanPhraseSlice already enforces phraseWorthyStart; this guards the whole-bar requirement so a
 * partial-bar slice is never treated as a valid extension.
 */
private fun validOutroLoop(track: TrackAnalysisV3, slice: QuantizedLoopSlice): Boolean {
    val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
    if (slice.beats <= 0 || slice.beats % beatsPerBar != 0) return false
    return phraseWorthyStart(track, slice.startMs, slice.beats)
}

object AutoOutroExtender {
    fun capture(track: TrackAnalysisV3, earliestMs: Long, latestMs: Long): QuantizedLoopSlice? {
        if (!(track.gridConfidence >= .65f) || track.downbeatsMs.isEmpty()) return null
        val downbeats = track.downbeatsMs.distinct().sorted()
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        val slices = listOf(4, 2, 1).map { it * beatsPerBar }.flatMap { beats -> downbeats.indices.mapNotNull { index ->
            if (beats % beatsPerBar != 0) return@mapNotNull null
            val bars = beats / beatsPerBar
            val start = downbeats[index]
            val end = downbeats.getOrNull(index + bars) ?: return@mapNotNull null
            if (start < earliestMs || end > latestMs || end <= start) return@mapNotNull null
            QuantizedLoopSlice(start, end, beats).takeIf { cleanPhraseSlice(track, it) }
        } }
        return slices.minByOrNull { slice ->
            val vocal = loopVocalEvidence(track, slice.startMs, slice.endMs)?.mean ?: 1f
            val energy = TrackSignalOps.meanEnergyInWindow(track, slice.startMs, slice.endMs) ?: 0.0
            val bar = TrackSignalOps.barDurationMs(track)
            val head = TrackSignalOps.meanEnergyInWindow(track, slice.startMs, slice.startMs + bar) ?: energy
            val tail = TrackSignalOps.meanEnergyInWindow(track, slice.endMs - bar, slice.endMs) ?: energy
            vocal * 4.0 + abs(head - tail) - energy - (if (slice.beats == 16) .15 else 0.0)
        }
    }
}

object AutoIntroTeaser {
    internal fun beforeLanding(track: TrackAnalysisV3, openingFloor: Long, landing: Long): QuantizedLoopSlice? =
        beforeLandingCandidates(track, openingFloor, landing).firstOrNull()

    internal fun beforeLandingCandidates(
        track: TrackAnalysisV3,
        openingFloor: Long,
        landing: Long,
    ): List<QuantizedLoopSlice> {
        if (!(track.gridConfidence >= .65f) || track.downbeatsMs.isEmpty()) return emptyList()
        val marks = track.downbeatsMs.distinct().sorted()
        val index = marks.indexOfFirst { abs(it - landing) <= 40 }
        if (index < 0) return emptyList()
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        return listOf(2, 4, 1).mapNotNull { bars ->
            val beats = bars * beatsPerBar
            val start = marks.getOrNull(index - beats / beatsPerBar) ?: return@mapNotNull null
            if (start < openingFloor) return@mapNotNull null
            QuantizedLoopSlice(start, marks[index], beats).takeIf { cleanPhraseSlice(track, it) }
        }
    }

    internal fun closestRateSafe(
        candidates: List<QuantizedLoopSlice>,
        teaserSpanMs: Double,
        playbackRate: Double,
    ): QuantizedLoopSlice? {
        if (!teaserSpanMs.isFinite() || teaserSpanMs <= 0.0 || !playbackRate.isFinite() || playbackRate <= 0.0) return null
        return candidates.mapNotNull { slice ->
            val loopLengthMs = (slice.endMs - slice.startMs).toDouble()
            if (loopLengthMs <= 0.0) return@mapNotNull null
            val cycles = (teaserSpanMs * playbackRate / loopLengthMs).roundToLong().coerceAtLeast(1)
            val realizedRate = cycles.toDouble() * loopLengthMs / teaserSpanMs
            if (!realizedRate.isFinite() || realizedRate !in .75..1.35) return@mapNotNull null
            slice to abs(realizedRate - playbackRate)
        }.minWithOrNull(compareBy<Pair<QuantizedLoopSlice, Double>> { it.second }.thenByDescending { it.first.beats })
            ?.first
    }

    fun capture(track: TrackAnalysisV3, cueMs: Long, latestMs: Long = track.durationMs): QuantizedLoopSlice? =
        captureCandidates(track, cueMs, latestMs).firstOrNull()

    internal fun captureCandidates(
        track: TrackAnalysisV3,
        cueMs: Long,
        latestMs: Long = track.durationMs,
    ): List<QuantizedLoopSlice> {
        if (!(track.gridConfidence >= .65f) || track.downbeatsMs.isEmpty()) return emptyList()
        val beat = TrackSignalOps.beatDurationMs(track)
        val cueEnd = minOf(latestMs, cueMs + 4 * beat)
        if (track.vocalPresence50fps.isEmpty() || loopVocalEvidence(track, cueMs, cueEnd)?.let { it.peak >= .45f } != false ||
            track.lyricSpans.any { it.startMs < cueEnd && it.endMs > cueMs }) return emptyList()
        val marks = track.downbeatsMs.distinct().sorted()
        val index = marks.indexOfFirst { it >= cueMs }
        if (index < 0) return emptyList()
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        return listOf(2, 4, 1).mapNotNull { bars ->
            val beats = bars * beatsPerBar
            val end = marks.getOrNull(index + beats / beatsPerBar) ?: return@mapNotNull null
            if (end <= latestMs) {
                val slice = QuantizedLoopSlice(marks[index], end, beats)
                slice.takeIf { cleanPhraseSlice(track, it) }
            } else null
        }
    }
}
