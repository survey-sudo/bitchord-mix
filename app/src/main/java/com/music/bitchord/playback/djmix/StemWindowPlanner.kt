package com.music.bitchord.playback.djmix

import android.util.Log
import androidx.media3.common.MediaItem
import com.music.bitchord.djmix.core.contracts.DeckTarget as CoreDeckTarget
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.StemKind as CoreStemKind
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.playback.ProcessMemory
import com.music.bitchord.playback.engine.EngineQaMetrics
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemMath
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.StemTier
import com.music.bitchord.playback.smart.shouldFallbackToErbUnmasker
import com.music.bitchord.playback.smart.stemTier
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.AutomixV2Choreo
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.ChoreoScript
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.Choreographer
import com.music.bitchord.playback.smart.choreo.DeckTarget
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.RecipeId
import com.music.bitchord.playback.smart.choreo.RecipeStep
import com.music.bitchord.playback.smart.choreo.Recipes
import com.music.bitchord.playback.smart.choreo.StemAdapter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Narrow host seam providing decode, stem separation, planning, and state publishing services
 * to [StemWindowPlanner] without coupling back to [PairPreparer].
 */
internal interface StemWindowHost {
    val scope: CoroutineScope
    val mainDispatcher: CoroutineDispatcher
    val stemExecutor: ExecutorService
    val stemLock: Any
    val variantRevision: Long get() = 0L
    fun isAborted(gen: Long): Boolean
    fun awaitPrepThermalBudget(gen: Long): Boolean = true
    fun nowMs(): Long
    fun positionSec(): Double
    fun songMapFor(trackId: String, analysis: TrackAnalysis): SongMap?
    fun sungFor(trackId: String): List<LoopMix.Span>?
    fun canUseStems(): Boolean
    fun stemsEnabled(): Boolean = true
    /** Craft 7 fresh-inference budget (NOMINAL thermal, battery > 20%, >= 45 s lead); null admits. */
    fun freshStemDeferReason(plan: TransitionPlanV1?, positionSec: Double): String? = null
    fun capabilities(): Int
    fun recentRecipeIdsSnapshot(planningGeneration: Long): List<String>
    fun currentTransitionsSinceLastAbrupt(): Int
    fun tasteWeights(
        outTrackId: String,
        outAnalysis: TrackAnalysis,
        inTrackId: String,
        inAnalysis: TrackAnalysis,
    ): Map<String, Double> = emptyMap()
    fun selectPlan(input: PlanInput): SelectedPlan?
    fun telemetryEvent(name: String, fields: Map<String, Any?>) = Unit
    /**
     * Drops the cached analysis for [track] so the next preparation re-earns it.
     * Returns false when it cannot re-analyse, or the track was already refreshed.
     */
    fun forceReanalysis(track: PrepTrack): Boolean = false
    fun resolveTransitionPlanV1(
        selected: SelectedPlan,
        request: PrepRequest,
        gen: Long,
        outA: TrackAnalysis,
        inA: TrackAnalysis,
        script: ChoreoScript?,
    ): TransitionPlanV1?
    fun decodeRegion(track: PrepTrack, fromSec: Double, toSec: Double, sampleRate: Int): LoopRegion?
    fun separateStems(
        trackId: String,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        shouldAbort: () -> Boolean,
    ): StemSet?
    /**
     * P1 #8: cache-only stem lookup for [startSec..endSec]. Never launches
     * inference. Default null for fakes, so test hosts keep current behavior.
     */
    fun pcmVersion(track: PrepTrack): String? = track.uri?.toString() ?: track.id
    fun lookupStems(id: String, dry: LoopRegion, rate: Int, kinds: Collection<StemKind>): StemSet? = null
    /** Metadata may avoid a decode; it is never counted as readiness. */
    fun mayHaveStems(track: PrepTrack, analysis: TrackAnalysis, outgoing: Boolean,
        rate: Int, kinds: Collection<StemKind>): Boolean = true
    fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair)
    fun mixExecutor(): MixExecutor?
    fun onArtworkPrefetch(item: MediaItem)
    fun prepareRendererIfCurrent(gen: Long, useNoStemVariant: Boolean)

    /** Builds the Tier-0 dry session on Lane 0 as soon as PCM exists. Default no-op for fakes. */
    fun scheduleSafeTierBuild(gen: Long, planId: String) = Unit

    /**
     * Queues another PCM decode for the same generation after a transient coverage miss.
     * Returns false unless the host actually queued one, so fakes keep the terminal refusal.
     */
    fun schedulePcmRetry(
        gen: Long,
        request: PrepRequest,
        reason: String,
        nextAttempt: Int,
        delayMs: Long,
    ): Boolean = false

    /** Stem VMR, breath pockets, and drums+bass beat refine. Default keeps the analysis. */
    fun applyStemPerception(analysis: TrackAnalysis, stems: StemSet?, region: LoopRegion?): TrackAnalysis = analysis
}

/**
 * Containment-aware PCM decode planning, overlap-window stem separation, and final pair
 * publication extracted from [PairPreparer] (M9 slice P-3).
 */
internal class StemWindowPlanner(private val host: StemWindowHost) {
    private val revisions = AtomicLong(0)
    private var activeWork: Job? = null

    /** Cancels just this owner's decode/stem work; canonical resources remain cached. */
    @Synchronized fun cancel() {
        activeWork?.cancel()
        activeWork = null
    }

    /** Runs stages PLANNED -> decode -> STEMMING -> PREPARED for [request] at generation [gen]. */
    fun planDecodeAndLaunchStems(
        gen: Long,
        request: PrepRequest,
        initialTimings: PairTimings,
        rawOut: TrackAnalysis,
        rawIn: TrackAnalysis,
        reuseFrom: PreparedPair?,
        pcmRetryAttempt: Int = 0,
    ) {
        val work = SupervisorJob(host.scope.coroutineContext[Job])
        synchronized(this) {
            activeWork?.cancel()
            activeWork = work
        }
        val revision = if (pcmRetryAttempt > 0 && reuseFrom != null) reuseFrom.variantRevision
            else maxOf(revisions.incrementAndGet(), (reuseFrom?.variantRevision ?: 0L) + 1L)
        revisions.updateAndGet { maxOf(it, revision) }
        val scopedHost = object : StemWindowHost by host {
            override val scope = CoroutineScope(host.scope.coroutineContext + work)
            override val variantRevision = revision
            override fun isAborted(gen: Long) = !work.isActive || host.isAborted(gen)
            override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
                if (isAborted(gen)) return
                host.publishIfCurrent(gen) { current -> if (isAborted(gen) || current.variantRevision > revision) current else transform(current) }
            }
        }
        try {
            StemWindowPlanner(scopedHost).executePlan(gen, request, initialTimings, rawOut, rawIn, reuseFrom, pcmRetryAttempt)
        } finally {
            work.complete() // Children (including bounded SCNet) retain this job until they finish.
        }
    }

    private fun executePlan(
        gen: Long,
        request: PrepRequest,
        initialTimings: PairTimings,
        rawOut: TrackAnalysis,
        rawIn: TrackAnalysis,
        reuseFrom: PreparedPair?,
        pcmRetryAttempt: Int,
        forceNoStem: Boolean = false,
        selectedOverride: SelectedPlan? = null,
        onFloorUnavailable: ((String) -> Unit)? = null,
        /** Set when this is a fresh ranking because that plan's stems were not in hand. */
        rerankedFrom: TransitionPlanV1? = request.stemRecoveryFrom?.takeIf { request.floorFrom == null },
        excludedPlacement: TransitionPlanV1? = rerankedFrom,
    ) {
        fun isAborted(): Boolean = host.isAborted(gen)
        val outVersion = host.pcmVersion(request.outTrack)
        val inVersion = host.pcmVersion(request.inTrack)
        val retained = reuseFrom?.takeIf {
            it.outId == request.outTrack.id && it.inId == request.inTrack.id && it.sampleRate == request.sampleRate &&
                (it.outPcmVersion == outVersion && outVersion != null ||
                    it.generation == gen && it.outPcmVersion == null && outVersion == null) &&
                (it.inPcmVersion == inVersion && inVersion != null ||
                    it.generation == gen && it.inPcmVersion == null && inVersion == null)
        }
        val retainedOnly = (request.stemRecoveryFrom != null && request.floorFrom != null) ||
            (rerankedFrom != null && (!host.awaitPrepThermalBudget(gen) || selectedOverride?.transitionPlanV1?.isFloor == true))
        if (isAborted()) return
        if (!retainedOnly && !admitDecode(gen, request)) return

        val outMap = if (rawOut.isUsable) host.songMapFor(request.outTrack.id, rawOut) else null
        val inMap = if (rawIn.isUsable) host.songMapFor(request.inTrack.id, rawIn) else null
        val analysisMs = (host.nowMs() - initialTimings.prepStartMs).coerceAtLeast(0L)
        val sig = PairPreparer.analysisSignature(rawOut, rawIn)
        // Physical durations come from what plays; musical evidence remains intact.
        val outA = rawOut.copy(duration = request.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: rawOut.duration)
        val inA = rawIn.copy(duration = request.inTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: rawIn.duration)
        val sungOut = host.sungFor(request.outTrack.id)
        val sungIn = host.sungFor(request.inTrack.id)

        // --- Stage 2: PLANNED ---
        val planStartMs = host.nowMs()
        // A PCM retry must reuse the plan already frozen for this generation. Selecting again
        // would mint a new plan id and MixMachine.onPlanFrozen would replace the admitted plan.
        // Same-planId PlanFrozen is a no-op, but skipping the dispatch keeps the retry on decode.
        val resumedFrom = if (forceNoStem) null else reuseFrom?.takeIf {
            pcmRetryAttempt > 0 &&
                it.generation == gen &&
                it.outId == request.outTrack.id &&
                it.inId == request.inTrack.id &&
                it.plan != null
        }
        val caps = host.capabilities()
        val readinessLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val metadata = mutableMapOf<Pair<Boolean, List<StemKind>>, Boolean>()
        fun possible(outgoing: Boolean, kinds: List<StemKind>) = metadata.getOrPut(outgoing to kinds) {
            host.mayHaveStems(if (outgoing) request.outTrack else request.inTrack, if (outgoing) outA else inA,
                outgoing, request.sampleRate, kinds)
        }
        val stemsAllowed = host.stemsEnabled() && !forceNoStem && !retainedOnly &&
            AutomixV2Choreo.useStems && ChoreoCaps.has(caps, ChoreoCaps.STEMS) && !request.preferNoStemVariant &&
            (possible(true, emptyList()) || possible(false, emptyList()))
        // A cache hit on one deck enables the search, not every arrangement. Reject
        // impossible deck/kind combinations before projecting clocks and decode windows.
        fun mayHaveInputs(v1: TransitionPlanV1): Boolean {
            if (!stemsAllowed || isAborted() || v1.outTrackId != request.outTrack.id ||
                v1.inTrackId != request.inTrack.id) return false
            val outKinds = requiredSharedKinds(v1.requiredStems, CoreDeckTarget.OUT)
            val inKinds = requiredSharedKinds(v1.requiredStems, CoreDeckTarget.IN)
            return (outKinds.isEmpty() || possible(true, outKinds)) &&
                (inKinds.isEmpty() || possible(false, inKinds))
        }
        fun concreteStems(considered: SelectedPlan): Boolean {
            fun refuse(reason: String, extra: Map<String, Any?> = emptyMap()): Boolean {
                val v1 = considered.transitionPlanV1
                if (v1 != null && v1.requiredStems.isNotEmpty() &&
                    readinessLogged.add("${v1.planId}|$reason")) {
                    host.telemetryEvent("mix.stems.readiness", mapOf(
                        "generation" to gen, "outId" to request.outTrack.id, "inId" to request.inTrack.id,
                        "planId" to v1.planId, "recipeId" to v1.recipeId, "reason" to reason) + extra +
                        ProcessMemory.snapshotFields() + EngineQaMetrics.erbFields())
                }
                return false
            }
            if (!stemsAllowed || isAborted() || !host.awaitPrepThermalBudget(gen)) return refuse("stems_not_allowed_or_aborted")
            val v1 = considered.transitionPlanV1 ?: return refuse("no_transition_plan_v1")
            val plan = considered.v2Prep?.plan ?: considered.plan ?: return refuse("no_concrete_plan")
            val rate = request.sampleRate
            val outKinds = requiredSharedKinds(v1.requiredStems, CoreDeckTarget.OUT)
            val inKinds = requiredSharedKinds(v1.requiredStems, CoreDeckTarget.IN)
            if (!mayHaveInputs(v1)) return refuse("may_have_inputs_false")
            val (outBounds, inBounds) = computeDecodeWindows(plan, considered.exitWindowSec, plan.inn.loopStart,
                outA.duration, inA.duration, outA, inA, rate, considered.straightRateMode, request.djLevel,
                landingTailEndSec = RecipeInterpreter.landingTailEndSec(v1))
            fun decode(track: PrepTrack, held: LoopRegion?, bounds: Pair<Double, Double>, kinds: List<StemKind>): LoopRegion? =
                if (kinds.isEmpty() || isAborted() || !host.awaitPrepThermalBudget(gen)) null else
                    sliceLoopRegion(held, rate, bounds.first, bounds.second)
                        ?: host.decodeRegion(track, bounds.first, bounds.second, rate)
            val outRegion = decode(request.outTrack, retained?.outRegion, outBounds, outKinds)
            if (outKinds.isNotEmpty() && outRegion == null) return refuse("out:decode_null")
            val inRegion = decode(request.inTrack, retained?.inRegion, inBounds, inKinds)
            if (inKinds.isNotEmpty() && inRegion == null) return refuse("in:decode_null")
            val (ow, iw) = computeStemOverlapWindows(plan, outRegion, inRegion, outA, inA, rate,
                considered.straightRateMode, request.djLevel, plan.out.loopStart, plan.out.loopEnd, plan.inn.loopStart,
                outExtraSec = gracefulStemExtra(considered.frozenRecipe?.name ?: v1.recipeName, outKinds.isNotEmpty()))
            if (outKinds.isNotEmpty()) {
                loadExactWindowChecked(request.outTrack.id, outRegion, ow, rate, outKinds, host::lookupStems).second
                    ?.let { return refuse("out:$it", mapOf("outWindow" to ow?.let { w -> "${w.first}-${w.second}" })) }
            }
            if (inKinds.isNotEmpty()) {
                loadExactWindowChecked(request.inTrack.id, inRegion, iw, rate, inKinds, host::lookupStems).second
                    ?.let { return refuse("in:$it", mapOf("inWindow" to iw?.let { w -> "${w.first}-${w.second}" })) }
            }
            return true
        }
        val input = PlanInput(
            outTrack = request.outTrack,
            inTrack = request.inTrack,
            outAnalysis = outA,
            inAnalysis = inA,
            outSongMap = outMap,
            inSongMap = inMap,
            sungOut = sungOut,
            sungIn = sungIn,
            djLevel = request.djLevel,
            mixEnergy = request.mixEnergy,
            sampleRate = request.sampleRate,
            positionSec = host.positionSec().coerceAtLeast(request.positionSec),
            albumOrder = request.albumOrder,
            stemsExpected = stemsAllowed,
            preferStraight = request.preferStraight,
            excludedRecipes = request.excludedRecipes,
            fallbackSeconds = request.fallbackSeconds,
            lyricsOut = request.lyricsOut,
            lyricsIn = request.lyricsIn,
            upcomingTracks = request.upcomingTracks,
            caps = caps,
            recentRecipeIds = host.recentRecipeIdsSnapshot(gen),
            transitionsSinceLastAbrupt = host.currentTransitionsSinceLastAbrupt(),
            minExitMs = request.minExitMs,
            preferNoStemVariant = request.preferNoStemVariant || !stemsAllowed,
            tasteWeights = host.tasteWeights(request.outTrack.id, outA, request.inTrack.id, inA).toMap(),
            machineGeneration = gen,
            excludedRecipeIds = request.excludedRecipeIds,
            excludedPlanIds = excludedPlacement?.let { failed ->
                setOf(failed.planId, failed.planId.replaceFirst("plan-${failed.generation}-", "plan-$gen-"))
            }.orEmpty(),
            rankOnly = rerankedFrom != null,
            outDecodeRangeMs = if (request.floorFrom == null && !retainedOnly) null else retained?.outRegion?.decodedRangeMs(request.sampleRate),
            inDecodeRangeMs = if (request.floorFrom == null && !retainedOnly) null else retained?.inRegion?.decodedRangeMs(request.sampleRate),
            mayHaveStemInputs = ::mayHaveInputs,
            exactStemInputs = ::concreteStems,
        )
        val picked = selectedOverride ?: if (resumedFrom != null) {
            SelectedPlan(
                plan = resumedFrom.plan,
                phraseScript = resumedFrom.phraseScript,
                v2Prep = resumedFrom.v2Prep,
                entryCueSec = resumedFrom.entryCueSec,
                pathHint = resumedFrom.timings.path.ifBlank { "v2-native" },
                straightRateMode = resumedFrom.straightRateMode,
                transitionPlanV1 = resumedFrom.transitionPlanV1,
                frozenRecipe = resumedFrom.frozenRecipe,
                plannerOutAnalysis = resumedFrom.frozenOutAnalysisV3,
                plannerInAnalysis = resumedFrom.frozenInAnalysisV3,
            )
        } else {
            host.selectPlan(input)
        }
        if (rerankedFrom != null && selectedOverride == null && !forceNoStem && !request.preferNoStemVariant &&
            picked?.transitionPlanV1?.planId in input.excludedPlanIds) {
            // Even a selector that returns the excluded identity cannot strand the old plan at
            // PlanFrozen deduplication. Use the one remaining dry pass, with the original fallback anchor.
            executePlan(gen, request.copy(preferNoStemVariant = true), initialTimings, rawOut, rawIn, retained,
                0, forceNoStem = true, rerankedFrom = rerankedFrom, excludedPlacement = excludedPlacement)
            return
        }
        val selected = picked?.takeUnless { choice -> selectedOverride == null && rerankedFrom != null &&
            (choice.transitionPlanV1?.let { it.isFloor || it.isLastResort || it.planId in input.excludedPlanIds } == true) }
        val planMs = if (resumedFrom != null) {
            resumedFrom.timings.planMs
        } else {
            (host.nowMs() - planStartMs).coerceAtLeast(0L)
        }
        if (isAborted()) return
        if (request.stemRecoveryFrom != null && rerankedFrom == excludedPlacement && selectedOverride == null) {
            host.telemetryEvent("mix.plan.reranked", mapOf(
                "generation" to gen, "fromPlanId" to rerankedFrom?.planId, "fromRecipeId" to rerankedFrom?.recipeId,
                "fromScore" to rerankedFrom?.candidateEvidence?.executable?.firstOrNull()?.score,
                "toPlanId" to selected?.transitionPlanV1?.planId, "stemlessOnly" to !stemsAllowed,
                "reason" to "machine_stem_recovery",
            ))
        }

        if (rerankedFrom != null && (selected == null || (selected.plan == null && selected.exitWindowSec == null)) &&
            selectedOverride == null && retained?.outRegion != null && retained.inRegion != null) {
            // Nothing better than the stem move can play. Only now does the floor stand in, at the move's own
            // exit and entry on the PCM already decoded.
            val floor = host.selectPlan(input.copy(
                floorFrom = rerankedFrom, stemsExpected = false, preferNoStemVariant = true,
                positionSec = host.positionSec().coerceAtLeast(input.positionSec),
                outDecodeRangeMs = retained.outRegion.decodedRangeMs(request.sampleRate),
                inDecodeRangeMs = retained.inRegion.decodedRangeMs(request.sampleRate),
                exactStemInputs = null,
            ))
            val floorV1 = floor?.transitionPlanV1
            if (isAborted()) return
            if (floor?.plan != null && floorV1?.isFloor == true &&
                floorV1.frozenExitMs == rerankedFrom.frozenExitMs && floorV1.frozenEntryMs == rerankedFrom.frozenEntryMs) {
                executePlan(gen, request.copy(preferNoStemVariant = true), initialTimings, rawOut, rawIn, retained,
                    pcmRetryAttempt = 0, forceNoStem = true, rerankedFrom = rerankedFrom,
                    selectedOverride = floor.copy(pathHint = "stem-rerank-floor-native",
                        fallbackReason = "stems_unavailable_nothing_better_than_floor"))
                return
            }
        }
        if (selected == null || (selected.plan == null && selected.exitWindowSec == null)) {
            val reason = selected?.fallbackReason?.ifBlank { "no-v2-plan" } ?: "no-v2-plan"
            // Placement/choreography refusals describe this geometry, not corrupt analysis.
            // Keep measured/cache evidence for alternative candidates and later occurrences.
            val missingAnalysis = selected?.refusalReason == RefusalReason.WAITING_ON_ANALYSIS
            val outRefreshed = missingAnalysis && !outA.isUsable && host.forceReanalysis(request.outTrack)
            val inRefreshed = missingAnalysis && !inA.isUsable && host.forceReanalysis(request.inTrack)
            val detail = if (outRefreshed || inRefreshed) "$reason|reanalysis_queued" else reason
            host.publishIfCurrent(gen) { cur ->
                cur.copy(
                    state = PrepState.IDLE,
                    outAnalysis = outA,
                    inAnalysis = inA,
                    outSongMap = outMap,
                    inSongMap = inMap,
                    sungOut = sungOut,
                    sungIn = sungIn,
                    analysisSignature = sig,
                    lastRefusalReason = selected?.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                    timings = cur.timings.copy(
                        analysisMs = analysisMs,
                        planMs = planMs,
                        path = selected?.pathHint.orEmpty(),
                        fallbackReason = detail,
                    ),
                )
            }
            // The machine admitted this generation and is still PREPARING: a planner that produced
            // nothing is a terminal outcome for it, not a silent IDLE. Generation-scoped, so a stale
            // refusal can never fail a newer generation or a running blend.
            host.mixExecutor()?.dispatch(
                MixEvent.PrepAbandoned(
                    generation = gen,
                    reason = selected?.refusalReason ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                    detail = detail,
                ),
            )
            return
        }

        val v2Prep = selected.v2Prep ?: selected.plan?.let { plan ->
            ChoreoSessionGlue.prepare(
                plan = plan,
                script = selected.phraseScript,
                outAnalysis = outA,
                inAnalysis = inA,
                outSongMap = outMap,
                inSongMap = inMap,
                level = request.djLevel,
                outId = request.outTrack.id,
                inId = request.inTrack.id,
                sampleRate = request.sampleRate,
                albumOrder = request.albumOrder,
                stemsExpected = stemsAllowed,
                straightRateMode = selected.straightRateMode,
                excludedRecipes = request.excludedRecipes,
                capsOverride = input.caps,
            )
        }
        val effectivePlan = v2Prep?.plan ?: selected.plan
        val windowStartSec = effectivePlan?.out?.loopStart
            ?: selected.exitWindowSec?.start
            ?: 0.0
        val windowEndSec = effectivePlan?.let {
            val c = LoopMix.Clock(it)
            it.out.loopStart + c.releaseAt + it.exitTailSeconds
        } ?: selected.exitWindowSec?.endInclusive ?: (windowStartSec + 8.0)
        val entryCueSec = effectivePlan?.inn?.loopStart ?: selected.entryCueSec ?: 0.0

        val planV1 = if (resumedFrom != null) {
            resumedFrom.transitionPlanV1
        } else {
            host.resolveTransitionPlanV1(selected, request, gen, outA, inA, selected.previewScript)
        }
        val plannedPair = PreparedPair(
            outId = request.outTrack.id,
            inId = request.inTrack.id,
            outTitle = request.outTrack.title,
            outArtist = request.outTrack.artist,
            inTitle = request.inTrack.title,
            inArtist = request.inTrack.artist,
            djLevel = request.djLevel,
            mixEnergy = request.mixEnergy,
            energyMode = request.energyMode,
            autoEnergyDecision = request.autoEnergyDecision,
            state = PrepState.PLANNED,
            plan = effectivePlan,
            phraseScript = selected.phraseScript,
            v2Prep = v2Prep,
            sampleRate = request.sampleRate,
            outAnalysis = outA,
            inAnalysis = inA,
            outSongMap = outMap,
            inSongMap = inMap,
            sungOut = sungOut,
            sungIn = sungIn,
            albumOrder = request.albumOrder,
            timings = initialTimings.copy(
                analysisMs = analysisMs,
                planMs = planMs,
                path = selected.pathHint,
            ),
            plannedWindowStartSec = windowStartSec,
            plannedWindowEndSec = windowEndSec,
            entryCueSec = entryCueSec,
            generation = gen,
            variantRevision = host.variantRevision,
            analysisSignature = sig,
            straightRateMode = selected.straightRateMode,
            transitionPlanV1 = planV1,
            frozenRecipe = selected.frozenRecipe,
            frozenOutAnalysisV3 = selected.plannerOutAnalysis,
            frozenInAnalysisV3 = selected.plannerInAnalysis,
            useNoStemVariant = request.preferNoStemVariant,
            outPcmVersion = outVersion,
            inPcmVersion = inVersion,
        )
        if (resumedFrom == null) {
            val execution = host.mixExecutor()
            if (execution == null) {
                host.publishIfCurrent(gen) { plannedPair }
            } else {
                // Selection/analysis can finish after the old plan became READY. A matching
                // generation alone does not admit a replacement: only MixMachine can freeze it.
                val accepted = planV1 != null && execution.publishPlanIfAccepted(
                    MixEvent.PlanFrozen(planV1, gen, variantRevision = host.variantRevision),
                ) { host.publishIfCurrent(gen) { plannedPair } }
                if (!accepted) {
                    host.telemetryEvent("mix.plan.discarded", mapOf(
                        "generation" to gen, "planId" to planV1?.planId,
                        "reason" to "machine_did_not_accept", "stage" to "plan-publication",
                        "acceptedPlanId" to execution.currentState().plan?.planId,
                    ))
                    return
                }
            }
        }
        if (isAborted()) return

        val (outBounds, inBounds) = computeDecodeWindows(
            effectivePlan = effectivePlan,
            exitWindowSec = selected.exitWindowSec,
            entryCueSec = entryCueSec,
            outDurationSec = request.outTrack.durationSec.takeIf { it > 0.0 } ?: outA.duration,
            inDurationSec = request.inTrack.durationSec.takeIf { it > 0.0 } ?: inA.duration,
            outAnalysis = outA,
            inAnalysis = inA,
            sampleRate = request.sampleRate,
            straightRateMode = selected.straightRateMode,
            level = request.djLevel,
            landingTailEndSec = planV1?.let(RecipeInterpreter::landingTailEndSec),
        )

        // Containment reuse of previously decoded PCM before decoding.
        val reusableSamePair = retained
        val outRegion = sliceLoopRegion(reusableSamePair?.outRegion, request.sampleRate, outBounds.first, outBounds.second)
            ?: if (retainedOnly) retained?.outRegion else run {
                if (!admitDecode(gen, request)) return
                host.decodeRegion(request.outTrack, outBounds.first, outBounds.second, request.sampleRate)
            }
        if (isAborted()) return
        host.publishIfCurrent(gen) { it.copy(outRegion = outRegion) }

        val inRegion = sliceLoopRegion(reusableSamePair?.inRegion, request.sampleRate, inBounds.first, inBounds.second)
            ?: if (retainedOnly) retained?.inRegion else run {
                if (!admitDecode(gen, request)) return
                host.decodeRegion(request.inTrack, inBounds.first, inBounds.second, request.sampleRate)
            }
        if (isAborted()) return

        val coverageReason = if (effectivePlan == null) {
            "prepared_script_geometry_missing"
        } else {
            LoopMixSession.preparedCoverageRefusal(
                effectivePlan, request.sampleRate, outRegion, inRegion,
                outA, inA, selected.straightRateMode, request.djLevel,
            )
        }
        if (coverageReason != null) {
            if (rerankedFrom != null && selectedOverride == null && retained?.outRegion != null && retained.inRegion != null) {
                executePlan(gen, request, initialTimings, rawOut, rawIn, retained, pcmRetryAttempt = 0,
                    forceNoStem = true, rerankedFrom = rerankedFrom, excludedPlacement = planV1 ?: excludedPlacement,
                    selectedOverride = host.selectPlan(input.copy(floorFrom = rerankedFrom, rankOnly = false,
                        preferNoStemVariant = true, stemsExpected = false, exactStemInputs = null,
                        outDecodeRangeMs = retained.outRegion.decodedRangeMs(request.sampleRate),
                        inDecodeRangeMs = retained.inRegion.decodedRangeMs(request.sampleRate)))
                        ?: SelectedPlan(null, fallbackReason = "stem_recovery_floor_unavailable"))
                return
            }
            if (onFloorUnavailable != null) {
                onFloorUnavailable(coverageReason)
                return
            }
            if (request.floorFrom == null && scheduleIncompletePcmRetry(
                    gen = gen,
                    request = request,
                    planV1 = planV1,
                    windowStartSec = windowStartSec,
                    outBounds = outBounds,
                    inBounds = inBounds,
                    outRegion = outRegion,
                    inRegion = inRegion,
                    coverageReason = coverageReason,
                    pcmRetryAttempt = pcmRetryAttempt,
                )
            ) {
                return
            }
            val coverageRefusal = if (request.floorFrom != null) RefusalReason.CHOREOGRAPHY_UNAVAILABLE else RefusalReason.PCM_COVERAGE_INCOMPLETE
            host.publishIfCurrent(gen) {
                it.copy(
                    state = PrepState.IDLE,
                    outRegion = outRegion,
                    inRegion = inRegion,
                    lastRefusalReason = coverageRefusal,
                    timings = it.timings.copy(fallbackReason = coverageReason),
                )
            }
            // Decoded PCM cannot cover the frozen geometry: terminal for this generation.
            // The toast/inspector and telemetry must carry the actual spans, otherwise
            // "coverage incomplete" is indistinguishable from a missing stream or a bad window.
            val coverageDetail = coverageReason +
                " outDecoded=${decodedSpan(outRegion, request.sampleRate)}" +
                " outRequested=[${outBounds.first}..${outBounds.second}]" +
                " inDecoded=${decodedSpan(inRegion, request.sampleRate)}" +
                " inRequested=[${inBounds.first}..${inBounds.second}]"
            host.mixExecutor()?.dispatch(
                MixEvent.PrepAbandoned(
                    generation = gen,
                    reason = coverageRefusal,
                    detail = coverageDetail,
                    kind = if (request.floorFrom != null) com.music.bitchord.djmix.core.contracts.FailureKind.RENDERER_PREPARE_ERROR
                        else com.music.bitchord.djmix.core.contracts.FailureKind.DECODE_ERROR,
                ),
            )
            return
        }

        // --- Stage 3: STEMMING ---
        host.publishIfCurrent(gen) { cur ->
            cur.copy(
                state = PrepState.STEMMING,
                outRegion = outRegion,
                inRegion = inRegion,
            )
        }

        val authoritativeV1 = selected.transitionPlanV1 != null && planV1 != null
        val (rawOutStems, rawInStems) = if (stemsAllowed && (outRegion != null || inRegion != null)) {
            if (authoritativeV1) {
                val outReq = planV1!!.requiredStems.any { it.deck == CoreDeckTarget.OUT }
                val inReq = planV1.requiredStems.any { it.deck == CoreDeckTarget.IN }
                outReq to inReq
            } else {
                requiredStemSides(
                    effectivePlan = effectivePlan,
                    v2Prep = v2Prep,
                    outA = outA,
                    inA = inA,
                    sungOut = sungOut,
                    sungIn = sungIn,
                    sampleRate = request.sampleRate,
                    caps = v2Prep?.caps ?: host.capabilities(),
                    level = request.djLevel,
                    outId = request.outTrack.id,
                    inId = request.inTrack.id,
                    albumOrder = request.albumOrder,
                )
            }
        } else {
            false to false
        }
        val recipeLabel = selected.frozenRecipe?.name ?: selected.frozenRecipe?.id
        val incomingIntroVocalFree = com.music.bitchord.playback.smart.vocalActivityBetween(
            inA, entryCueSec, entryCueSec + 8.0,
        )?.let { it <= 0.02 } == true
        val outVocalOnly = planV1?.requiredStems?.takeIf { it.isNotEmpty() }?.all {
            it.deck == CoreDeckTarget.OUT && it.stem == CoreStemKind.VOCALS
        } == true
        val rankedStemPlan = planV1?.let { it.choreography?.technique?.isStemDependentMove == true ||
            (it.recipeParams["clubEngine"] == 1.0 && it.requiredStems.isNotEmpty()) } == true
        val (needOutStems, needInStems) = if (rankedStemPlan) rawOutStems to rawInStems else selectiveStemSides(
            separateOut = rawOutStems,
            separateIn = rawInStems,
            outVocalOnly = outVocalOnly,
            incomingIntroVocalFree = incomingIntroVocalFree,
            dryMove = isDryStemMove(recipeLabel),
        )

        // Separate the exact overlap (±2 s), clamped to 16–24 s, not a blind 40 s window.
        val (outStemBounds, inStemBounds) = computeStemOverlapWindows(
            effectivePlan = effectivePlan,
            outRegion = outRegion,
            inRegion = inRegion,
            outA = outA,
            inA = inA,
            sampleRate = request.sampleRate,
            straightRateMode = selected.straightRateMode,
            level = request.djLevel,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            entryCueSec = entryCueSec,
            outExtraSec = gracefulStemExtra(recipeLabel ?: planV1?.recipeName, rawOutStems),
        )
        val outStemInput = if (needOutStems && outRegion != null && outStemBounds != null) {
            stemRegionForSeparation(outRegion, request.sampleRate, outStemBounds.first, outStemBounds.second)
        } else null
        val inStemInput = if (needInStems && inRegion != null && inStemBounds != null) {
            stemRegionForSeparation(inRegion, request.sampleRate, inStemBounds.first, inStemBounds.second)
        } else null
        val outStemStartSec = outStemInput?.start ?: 0.0
        val outStemEndSec = outStemInput?.let { it.start + it.left.size.toDouble() / request.sampleRate } ?: 0.0
        val inStemStartSec = inStemInput?.start ?: 0.0
        val inStemEndSec = inStemInput?.let { it.start + it.left.size.toDouble() / request.sampleRate } ?: 0.0

        val outCachedKinds = planV1?.let { requiredSharedKinds(it.requiredStems, CoreDeckTarget.OUT) }.orEmpty()
        val inCachedKinds = planV1?.let { requiredSharedKinds(it.requiredStems, CoreDeckTarget.IN) }.orEmpty()
        val effectiveOutStems = if (needOutStems && outRegion != null)
            loadExactWindow(request.outTrack.id, outRegion, outStemBounds, request.sampleRate, outCachedKinds, host::lookupStems)
                ?.first else null
        val effectiveInStems = if (needInStems && inRegion != null)
            loadExactWindow(request.inTrack.id, inRegion, inStemBounds, request.sampleRate, inCachedKinds, host::lookupStems)
                ?.first else null
        val needSepOut = needOutStems && effectiveOutStems == null && outRegion != null && outStemInput != null
        val needSepIn = needInStems && effectiveInStems == null && inRegion != null && inStemInput != null
        if (rankedStemPlan && planV1 != null &&
            ((outCachedKinds.isNotEmpty() && effectiveOutStems == null) ||
                (inCachedKinds.isNotEmpty() && effectiveInStems == null) || planV1.requiredStems.isEmpty())) {
            val ready = plannedPair.copy(outRegion = outRegion, inRegion = inRegion)
            host.publishIfCurrent(gen) { ready.copy(state = PrepState.STEMMING) }
            val execution = host.mixExecutor()
            if (rerankedFrom == null && execution != null && !request.preferNoStemVariant) {
                execution.dispatch(MixEvent.RegionsReady(planV1.planId, gen, stemCacheMiss = true,
                    variantRevision = host.variantRevision))
            } else if (!forceNoStem && !request.preferNoStemVariant) {
                rankAgainstMissingStems(gen, request, initialTimings, rawOut, rawIn,
                    reuse = retained ?: ready, failed = planV1, detail = "stems_not_in_hand",
                    anchor = rerankedFrom)
            } else {
                abandon(gen, request, RefusalReason.NO_STEM_RECIPE_UNAVAILABLE, "dry_recovery_returned_stem_plan")
            }
            return
        }

        fun compileVariant(noStem: Boolean): MixOutcome<ChoreoScriptBuilder.CanonicalCompilation>? {
            if (planV1 == null || effectivePlan == null || outRegion == null || inRegion == null) return null
            return ChoreoScriptBuilder.compileCanonical(
                planV1 = planV1,
                frozenRecipe = selected.frozenRecipe,
                effectivePlan = effectivePlan,
                outRegion = outRegion,
                inRegion = inRegion,
                outStems = if (noStem) null else effectiveOutStems,
                inStems = if (noStem) null else effectiveInStems,
                sampleRate = request.sampleRate,
                caps = (v2Prep?.caps ?: host.capabilities()).let { if (noStem) it and ChoreoCaps.STEMS.inv() else it },
                outAnalysis = outA,
                inAnalysis = inA,
                straightRateMode = selected.straightRateMode,
                level = request.djLevel,
                useNoStemVariant = noStem,
            )
        }

        // This is still pre-RegionsReady: a missing upgrade may replace the pending plan,
        // but must first try the same recipe and then the floor at its frozen exit/cue.
        var preparedRequest = request
        var preparedSelected = selected
        val freshStemDefer = planV1?.let { host.freshStemDeferReason(it, host.positionSec()) }
        val freshStemDeferred = freshStemDefer != null
        if (freshStemDeferred && (needSepOut || needSepIn)) {
            val deferredFields = mapOf(
                "generation" to gen, "planId" to planV1?.planId, "recipeId" to planV1?.recipeId,
                "outId" to request.outTrack.id, "inId" to request.inTrack.id,
                "reason" to freshStemDefer,
            ) + ProcessMemory.snapshotFields() + EngineQaMetrics.erbFields()
            host.telemetryEvent("mix.stems.deferred", if (freshStemDefer == StemBudgetGate.STEM_MEMORY_BUDGET_REASON) {
                deferredFields + mapOf(
                    "peakIncrementBytes" to StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES,
                    "budgetBytes" to StemBudgetGate.MAX_FRESH_STEM_PEAK_INCREMENT_BYTES,
                )
            } else {
                deferredFields
            })
        }
        // A stem move cannot wait on live separation: its exact stems come from the queue lane or the plan
        // was not executable to begin with. Anything else may still compute when the device can; fresh
        // Craft 7 stems additionally need the NOMINAL/battery/lead budget, else use the filter/ERB fallback.
        if ((!host.canUseStems() || freshStemDeferred) && (needSepOut || needSepIn) && !forceNoStem && !request.preferNoStemVariant) {
            val partialStemsCanCompile = (effectiveOutStems != null || effectiveInStems != null) &&
                compileVariant(noStem = false) is MixOutcome.Ok
            if (!partialStemsCanCompile) {
                fun recordRung(rung: String, detail: String = "") {
                    host.telemetryEvent("mix.stems.degraded", mapOf(
                        "generation" to gen, "planId" to planV1?.planId, "recipeId" to planV1?.recipeId,
                        "outId" to request.outTrack.id, "inId" to request.inTrack.id,
                        "exitMs" to planV1?.frozenExitMs, "entryMs" to planV1?.frozenEntryMs,
                        "rung" to rung, "status" to if (rung == "anchored_floor") "requested" else "selected",
                        "detail" to detail,
                    ) + ProcessMemory.snapshotFields() + EngineQaMetrics.erbFields())
                }
                val dry = if (planV1?.hasNoStemVariant == true) compileVariant(noStem = true) else null
                if (isAborted()) return
                if (dry is MixOutcome.Ok) {
                    // No selection, geometry change, or decode. Renderer preparation uses this
                    // same frozen recipe's dry variant (PREPARER_NO_STEM_FALLBACK).
                    recordRung("same_recipe_no_stem")
                    preparedRequest = request.copy(preferNoStemVariant = true)
                    preparedSelected = selected.copy(
                        pathHint = "stem-miss-same-recipe-no-stem",
                        fallbackReason = "stems_unavailable_using_same_recipe_no_stem",
                    )
                } else {
                    val reuseRegions = plannedPair.copy(outRegion = outRegion, inRegion = inRegion)
                    fun reselect(detail: String) {
                        if (isAborted()) return
                        recordRung("reselect", detail)
                        executePlan(gen, request.copy(preferNoStemVariant = true), initialTimings,
                            rawOut, rawIn, reuseRegions, pcmRetryAttempt = 0, forceNoStem = true)
                    }
                    val dryRefusal = when (dry) {
                        is MixOutcome.Refused -> dry.detail.ifBlank { dry.reason.name }
                        is MixOutcome.Failed -> dry.message
                        else -> "canonical_geometry_unavailable"
                    }
                    val floor = planV1?.let { anchor ->
                        recordRung("anchored_floor", dryRefusal)
                        host.selectPlan(input.copy(
                            floorFrom = anchor, stemsExpected = false, preferNoStemVariant = true,
                            positionSec = host.positionSec().coerceAtLeast(input.positionSec),
                            outDecodeRangeMs = outRegion?.decodedRangeMs(request.sampleRate),
                            inDecodeRangeMs = inRegion?.decodedRangeMs(request.sampleRate),
                        ))
                    }
                    if (isAborted()) return
                    val floorV1 = floor?.transitionPlanV1
                    if (floor?.plan != null && floorV1?.isFloor == true &&
                        floorV1.frozenExitMs == planV1?.frozenExitMs && floorV1.frozenEntryMs == planV1?.frozenEntryMs) {
                        executePlan(gen, request.copy(preferNoStemVariant = true), initialTimings,
                            rawOut, rawIn, reuseRegions, pcmRetryAttempt = 0, forceNoStem = true,
                            selectedOverride = floor.copy(pathHint = "stem-miss-floor-native",
                                fallbackReason = "stems_unavailable_using_anchored_floor"),
                            onFloorUnavailable = ::reselect)
                    } else {
                        reselect(floor?.fallbackReason?.ifBlank { "anchored_floor_unavailable" } ?: "anchored_floor_unavailable")
                    }
                    return
                }
            }
        }

        // A selected floor is not enough: its decoded concrete geometry must compile before
        // readiness is committed. If it cannot, only then allow the final dry re-selection.
        if (onFloorUnavailable != null && compileVariant(noStem = true) !is MixOutcome.Ok) {
            onFloorUnavailable("anchored_floor_compile_unavailable")
            return
        }
        if (isAborted()) return

        if (planV1 != null) {
            host.mixExecutor()?.dispatch(MixEvent.RegionsReady(planV1.planId, gen))
            if (isAborted()) return
        }

        if (host.canUseStems() && planV1?.hasNoStemVariant == true && (needSepOut || needSepIn)) {
            host.scheduleSafeTierBuild(gen, planV1.planId)
        }

        if (!needSepOut && !needSepIn) {
            val (initialCompleted, totalRequired) = countCompletedAndRequiredStems(
                authoritativeV1 = authoritativeV1,
                planV1 = planV1,
                needOutStems = needOutStems,
                needInStems = needInStems,
                outStems = effectiveOutStems,
                inStems = effectiveInStems,
            )
            finalizePreparedPair(
                gen = gen,
                request = request,
                selected = selected,
                effectivePlan = effectivePlan,
                planV1 = planV1,
                v2Prep = v2Prep,
                outA = host.applyStemPerception(outA, effectiveOutStems, outRegion),
                inA = host.applyStemPerception(inA, effectiveInStems, inRegion),
                sungOut = sungOut,
                sungIn = sungIn,
                outRegion = outRegion,
                inRegion = inRegion,
                outStems = effectiveOutStems,
                inStems = effectiveInStems,
                outStemWindowStartSec = outStemStartSec.takeIf { effectiveOutStems != null },
                outStemWindowEndSec = outStemEndSec.takeIf { effectiveOutStems != null },
                inStemWindowStartSec = inStemStartSec.takeIf { effectiveInStems != null },
                inStemWindowEndSec = inStemEndSec.takeIf { effectiveInStems != null },
                stemMsOut = 0L,
                stemMsIn = 0L,
                stemsCompleted = initialCompleted,
                stemsRequired = totalRequired,
                analysisMs = analysisMs,
                planMs = planMs,
                windowStartSec = windowStartSec,
                rerankedFrom = rerankedFrom,
            )
            return
        }

        // P1 #8: cache miss + no compute capacity -> dry fallback, never launch
        // CPU inference. Partial cache coverage is kept only when its frozen script compiled.
        if (preparedRequest.preferNoStemVariant || !host.canUseStems()) {
            val (dryCompleted, dryRequired) = countCompletedAndRequiredStems(
                authoritativeV1 = authoritativeV1,
                planV1 = planV1,
                needOutStems = needOutStems,
                needInStems = needInStems,
                outStems = effectiveOutStems,
                inStems = effectiveInStems,
            )
            finalizePreparedPair(
                gen = gen,
                request = preparedRequest,
                selected = preparedSelected,
                effectivePlan = effectivePlan,
                planV1 = planV1,
                v2Prep = v2Prep,
                outA = if (preparedRequest.preferNoStemVariant) outA else host.applyStemPerception(outA, effectiveOutStems, outRegion),
                inA = if (preparedRequest.preferNoStemVariant) inA else host.applyStemPerception(inA, effectiveInStems, inRegion),
                sungOut = sungOut,
                sungIn = sungIn,
                outRegion = outRegion,
                inRegion = inRegion,
                outStems = effectiveOutStems,
                inStems = effectiveInStems,
                outStemWindowStartSec = outStemStartSec.takeIf { effectiveOutStems != null },
                outStemWindowEndSec = outStemEndSec.takeIf { effectiveOutStems != null },
                inStemWindowStartSec = inStemStartSec.takeIf { effectiveInStems != null },
                inStemWindowEndSec = inStemEndSec.takeIf { effectiveInStems != null },
                stemMsOut = 0L,
                stemMsIn = 0L,
                stemsCompleted = dryCompleted,
                stemsRequired = dryRequired,
                analysisMs = analysisMs,
                planMs = planMs,
                windowStartSec = windowStartSec,
                rerankedFrom = rerankedFrom,
            )
            return
        }

        // Run slow SCNet inference on dedicated single-thread `djmix-stems` so `djmix-prep` stays free.
        host.scope.launch(Dispatchers.Default) {
            try {
                if (isAborted()) return@launch
                var outStems = effectiveOutStems
                var inStems = effectiveInStems
                var stemMsOut = 0L
                var stemMsIn = 0L

                val freshBudgetOk = {
                    planV1?.let { host.freshStemDeferReason(it, host.positionSec()) } == null
                }
                if (needSepOut && outRegion != null && outStemInput != null) {
                    val t0 = host.nowMs()
                    val rawOutStems = separateBounded(gen, request.outTrack.id, outStemInput, request.sampleRate, freshBudgetOk)
                        ?.takeIf { StemAdapter.matchesRegion(it, outStemInput.left.size, request.sampleRate) }
                    outStems = rawOutStems
                        ?.let { compositeStemSetForRegion(outRegion, it, request.sampleRate) }
                        ?.takeIf { StemAdapter.matchesRegion(it, outRegion.left.size, request.sampleRate) }
                    stemMsOut = (host.nowMs() - t0).coerceAtLeast(0L)
                }
                if (isAborted()) return@launch

                if (needSepIn && inRegion != null && inStemInput != null) {
                    val t0 = host.nowMs()
                    val rawInStems = separateBounded(gen, request.inTrack.id, inStemInput, request.sampleRate, freshBudgetOk)
                        ?.takeIf { StemAdapter.matchesRegion(it, inStemInput.left.size, request.sampleRate) }
                    inStems = rawInStems
                        ?.let { compositeStemSetForRegion(inRegion, it, request.sampleRate) }
                        ?.takeIf { StemAdapter.matchesRegion(it, inRegion.left.size, request.sampleRate) }
                    stemMsIn = (host.nowMs() - t0).coerceAtLeast(0L)
                }
                if (isAborted()) return@launch

                val (completed, required) = countCompletedAndRequiredStems(
                    authoritativeV1 = authoritativeV1,
                    planV1 = planV1,
                    needOutStems = needOutStems,
                    needInStems = needInStems,
                    outStems = outStems,
                    inStems = inStems,
                )
                finalizePreparedPair(
                    gen = gen,
                    request = request,
                    selected = selected,
                    effectivePlan = effectivePlan,
                    planV1 = planV1,
                    v2Prep = v2Prep,
                    outA = host.applyStemPerception(outA, outStems, outRegion),
                    inA = host.applyStemPerception(inA, inStems, inRegion),
                    sungOut = sungOut,
                    sungIn = sungIn,
                    outRegion = outRegion,
                    inRegion = inRegion,
                    outStems = outStems,
                    inStems = inStems,
                    outStemWindowStartSec = outStemStartSec.takeIf { outStems != null },
                    outStemWindowEndSec = outStemEndSec.takeIf { outStems != null },
                    inStemWindowStartSec = inStemStartSec.takeIf { inStems != null },
                    inStemWindowEndSec = inStemEndSec.takeIf { inStems != null },
                    stemMsOut = stemMsOut,
                    stemMsIn = stemMsIn,
                    stemsCompleted = completed,
                    stemsRequired = required,
                    analysisMs = analysisMs,
                    planMs = planMs,
                    windowStartSec = windowStartSec,
                    rerankedFrom = rerankedFrom,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Stems enrich an independently usable dry performance. A stem exception
                // follows the same no-stem completion path as a timed-out separation.
                finalizePreparedPair(gen, request, selected, effectivePlan, planV1, v2Prep,
                    outA, inA, sungOut, sungIn, outRegion, inRegion, null, null,
                    stemMsOut = 0L, stemMsIn = 0L, stemsCompleted = 0,
                    stemsRequired = planV1?.requiredStems?.size ?: 1,
                    analysisMs = analysisMs, planMs = planMs, windowStartSec = windowStartSec,
                    rerankedFrom = rerankedFrom)
            }
        }
    }

    /**
     * [failed]'s stems are not in hand, so it cannot play as the move that was ranked. Rank again, among
     * arrangements that can: a fresh plan id and a fresh score, keeping the exit and entry only if they win.
     * The anchored floor stands in only when nothing better can play (see [executePlan]).
     */
    private fun rankAgainstMissingStems(
        gen: Long,
        request: PrepRequest,
        timings: PairTimings,
        rawOut: TrackAnalysis,
        rawIn: TrackAnalysis,
        reuse: PreparedPair,
        failed: TransitionPlanV1,
        detail: String,
        anchor: TransitionPlanV1?,
    ) {
        val alreadyReranked = anchor != null
        host.telemetryEvent("mix.plan.reranked", mapOf(
            "generation" to gen, "fromPlanId" to failed.planId, "fromRecipeId" to failed.recipeId,
            "fromTechnique" to failed.choreography?.technique?.name,
            "fromScore" to failed.candidateEvidence?.executable?.firstOrNull()?.score,
            "requiredStems" to failed.requiredStems.joinToString(",") { "${it.deck.name}/${it.stem.name}" },
            "reason" to detail, "stemlessOnly" to alreadyReranked,
        ))
        if (host.isAborted(gen)) return
        // The first re-rank still lets a stem move compete, on its own stems being in hand. If that pick also
        // fails to attach, the next one is stemless: the loop ends in at most two passes.
        executePlan(gen, request.copy(preferNoStemVariant = alreadyReranked),
            timings.copy(fallbackReason = "stems_unavailable_reranked"), rawOut, rawIn, reuse,
            pcmRetryAttempt = 0, forceNoStem = alreadyReranked, rerankedFrom = anchor ?: failed, excludedPlacement = failed)
    }

    /** Await the dedicated worker without charging heavy-lock queueing against compute budget. */
    private suspend fun separateBounded(
        gen: Long,
        trackId: String,
        region: LoopRegion,
        sampleRate: Int,
        freshBudgetOk: () -> Boolean,
    ): StemSet? =
        suspendCancellableCoroutine { continuation ->
            val cancelled = AtomicBoolean(false)
            val resumed = AtomicBoolean(false)
            val computeDeadlineNs = AtomicLong(Long.MAX_VALUE)
            // Token opens synchronously here and preLockAbort checks host.isAborted(gen),
            // so remembered cancels (generation-keyed, collision-prone across test
            // instances with per-instance counters) must not pre-cancel this token.
            val stemToken = DjmixHeavyJobLock.openStemWork(gen, honorRememberedCancels = false)
            val preLockAbort = {
                cancelled.get() || stemToken.isCancelled || host.isAborted(gen) ||
                    !host.canUseStems() || !host.awaitPrepThermalBudget(gen) || !freshBudgetOk()
            }
            val shouldAbort = {
                !stemToken.beforeChunk() || preLockAbort() || System.nanoTime() >= computeDeadlineNs.get()
            }
            val timeoutJob = AtomicReference<Job?>(null)
            fun resumeOnce(result: StemSet?) {
                if (resumed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(result)
                }
            }
            val task = runCatching {
                host.stemExecutor.submit {
                    val stems = try {
                        runCatching {
                            // vc104 PR-4: SCNet separation is a heavy job. Take the process-wide
                            // slot *outside* stemLock so the lock order is always heavy -> stem.
                            if (preLockAbort()) null else DjmixHeavyJobLock.withHeavyJobLock(preLockAbort) {
                                if (preLockAbort()) null else synchronized(host.stemLock) {
                                    if (preLockAbort()) null else {
                                        // Measure compute deadline strictly AFTER acquiring heavy + stem locks.
                                        computeDeadlineNs.set(
                                            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STEM_COMPUTE_TIMEOUT_MS),
                                        )
                                        timeoutJob.set(
                                            host.scope.launch(Dispatchers.Default) {
                                                delay(STEM_COMPUTE_TIMEOUT_MS)
                                                cancelled.set(true)
                                                resumeOnce(null)
                                            },
                                        )
                                        host.separateStems(
                                            trackId, region.left, region.right, sampleRate, region.start, shouldAbort,
                                        )
                                    }
                                }
                            }
                        }.getOrNull()
                    } finally {
                        timeoutJob.getAndSet(null)?.cancel()
                        // Identity retire: never clears a newer job's active token.
                        DjmixHeavyJobLock.retireStemToken(stemToken)
                    }
                    resumeOnce(stems.takeUnless { shouldAbort() })
                }
            }.getOrNull()
            if (task == null) {
                resumeOnce(null)
            } else {
                continuation.invokeOnCancellation {
                    cancelled.set(true)
                    timeoutJob.getAndSet(null)?.cancel()
                    // The decoder/SCNet owns its native buffers until the next chunk
                    // observes shouldAbort. Interrupting it can bypass that teardown.
                    task.cancel(false)
                }
            }
        }

    /**
     * Keeps the generation in [PrepState.PLANNED] and asks the host to decode again.
     * Returns true only when a retry was queued. Otherwise the caller emits the terminal refusal.
     */
    private fun scheduleIncompletePcmRetry(
        gen: Long,
        request: PrepRequest,
        planV1: TransitionPlanV1?,
        windowStartSec: Double,
        outBounds: Pair<Double, Double>,
        inBounds: Pair<Double, Double>,
        outRegion: LoopRegion?,
        inRegion: LoopRegion?,
        coverageReason: String,
        pcmRetryAttempt: Int,
    ): Boolean {
        val rate = request.sampleRate.coerceAtLeast(1)
        fun span(region: LoopRegion?): String {
            if (region == null) return "null"
            val end = region.start + region.left.size.toDouble() / rate
            return "[${region.start}..$end]"
        }
        Log.w(
            "BitChordMix",
            "PCM coverage incomplete gen=$gen attempt=$pcmRetryAttempt reason=$coverageReason " +
                "outNull=${outRegion == null} inNull=${inRegion == null} " +
                "outDecoded=${span(outRegion)} outRequested=[${outBounds.first}..${outBounds.second}] " +
                "inDecoded=${span(inRegion)} inRequested=[${inBounds.first}..${inBounds.second}]",
        )
        val livePosMs = (host.positionSec().coerceAtLeast(request.positionSec) * 1000.0).toLong()
        val exitMs = planV1?.frozenExitMs ?: (windowStartSec * 1000.0).toLong()
        val barDurationMs = planV1?.barDurationMs?.takeIf { it > 0L } ?: 2_000L
        val remainingBeforeCommitMs = PairPreparer.retryLeadBudgetMs(exitMs, livePosMs, barDurationMs)
        val delays = longArrayOf(2_500L, 4_000L, 6_000L, 8_000L)
        if (pcmRetryAttempt < delays.size && remainingBeforeCommitMs > 12_000L) {
            val delayMs = minOf(
                delays[pcmRetryAttempt],
                (remainingBeforeCommitMs - 10_000L).coerceAtLeast(1_500L),
            )
            // Stay PLANNED. IDLE plus PrepAbandoned is what locks the rest of the song into classic.
            host.publishIfCurrent(gen) { cur ->
                cur.copy(
                    state = PrepState.PLANNED,
                    outRegion = outRegion ?: cur.outRegion,
                    inRegion = inRegion ?: cur.inRegion,
                    timings = cur.timings.copy(fallbackReason = coverageReason),
                )
            }
            if (host.schedulePcmRetry(gen, request, coverageReason, pcmRetryAttempt + 1, delayMs)) {
                return true
            }
        }
        return false
    }

    private fun decodedSpan(region: LoopRegion?, sampleRate: Int): String {
        if (region == null) return "null"
        val rate = sampleRate.coerceAtLeast(1)
        val end = region.start + region.left.size.toDouble() / rate
        return "[${region.start}..$end]"
    }

    private fun admitDecode(gen: Long, request: PrepRequest): Boolean {
        if (host.isAborted(gen)) return false
        if (host.awaitPrepThermalBudget(gen)) return true
        abandon(gen, request, RefusalReason.THERMAL_THROTTLED, "prep_thermal_throttled")
        return false
    }

    private fun abandon(
        gen: Long,
        request: PrepRequest,
        reason: RefusalReason,
        detail: String,
        kind: FailureKind = FailureKind.STEM_ERROR,
    ) {
        if (host.isAborted(gen)) return
        host.publishIfCurrent(gen) {
            it.copy(state = PrepState.IDLE, lastRefusalReason = reason, timings = it.timings.copy(fallbackReason = detail))
        }
        request.machineGeneration?.let { host.mixExecutor()?.dispatch(MixEvent.PrepAbandoned(it, reason, detail, kind)) }
    }

    private fun finalizePreparedPair(
        gen: Long,
        request: PrepRequest,
        selected: SelectedPlan,
        effectivePlan: LoopMix.Plan?,
        planV1: TransitionPlanV1?,
        v2Prep: ChoreoSessionGlue.Prep?,
        outA: TrackAnalysis,
        inA: TrackAnalysis,
        sungOut: List<LoopMix.Span>?,
        sungIn: List<LoopMix.Span>?,
        outRegion: LoopRegion?,
        inRegion: LoopRegion?,
        outStems: StemSet?,
        inStems: StemSet?,
        outStemWindowStartSec: Double? = null,
        outStemWindowEndSec: Double? = null,
        inStemWindowStartSec: Double? = null,
        inStemWindowEndSec: Double? = null,
        stemMsOut: Long,
        stemMsIn: Long,
        stemsCompleted: Int,
        stemsRequired: Int,
        analysisMs: Long,
        planMs: Long,
        windowStartSec: Double,
        rerankedFrom: TransitionPlanV1? = null,
    ) {
        if (host.isAborted(gen)) return
        val effectiveCaps = if (request.preferNoStemVariant) {
            (v2Prep?.caps ?: host.capabilities()) and ChoreoCaps.STEMS.inv()
        } else {
            v2Prep?.caps ?: host.capabilities()
        }
        val (script, top3) = ChoreoScriptBuilder.chooseFinalScript(
            effectivePlan = effectivePlan,
            v2Prep = v2Prep,
            outA = outA,
            inA = inA,
            sungOut = sungOut,
            sungIn = sungIn,
            outStems = if (request.preferNoStemVariant) null else outStems,
            inStems = if (request.preferNoStemVariant) null else inStems,
            sampleRate = request.sampleRate,
            caps = effectiveCaps,
            level = request.djLevel,
            outId = request.outTrack.id,
            inId = request.inTrack.id,
            albumOrder = request.albumOrder,
            preferredScript = if (planV1 != null) selected.previewScript else selected.previewScript.takeIf {
                request.preferNoStemVariant || (outStems == null && inStems == null)
            },
            frozenRecipeOnly = planV1 != null,
            frozenRecipeId = planV1?.recipeId,
        )
        if (host.isAborted(gen)) return

        val canonicalRecipe = selected.frozenRecipe?.takeIf { it.id == planV1?.recipeId }
        if ((planV1 != null && canonicalRecipe == null) || (planV1 == null && script == null)) {
            host.publishIfCurrent(gen) {
                it.copy(
                    state = PrepState.IDLE,
                    outRegion = outRegion,
                    inRegion = inRegion,
                    lastRefusalReason = RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                    timings = it.timings.copy(fallbackReason = if (planV1 != null) {
                        "canonical_frozen_recipe_missing_or_mismatched"
                    } else "same-level-choreography-unavailable"),
                )
            }
            host.mixExecutor()?.dispatch(
                MixEvent.PrepAbandoned(
                    generation = gen,
                    reason = RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                    detail = if (planV1 != null) "canonical_frozen_recipe_missing_or_mismatched" else "same-level-choreography-unavailable",
                ),
            )
            return
        }

        val rawPartialStemMissing = planV1 != null && (
            stemsCompleted < stemsRequired ||
                (planV1.recipeParams["clubEngine"] != 1.0 && planV1.requiredStems.isEmpty() &&
                    canonicalRecipe!!.requirements.requiredStems.isNotEmpty())
            )
        val partialStemsCanCompile = rawPartialStemMissing &&
            !request.preferNoStemVariant &&
            (outStems != null || inStems != null) &&
            effectivePlan != null && outRegion != null && inRegion != null &&
            ChoreoScriptBuilder.compileCanonical(
                planV1 = planV1!!,
                frozenRecipe = canonicalRecipe!!,
                effectivePlan = effectivePlan,
                outRegion = outRegion,
                inRegion = inRegion,
                outStems = outStems,
                inStems = inStems,
                sampleRate = request.sampleRate,
                caps = effectiveCaps,
                outAnalysis = outA,
                inAnalysis = inA,
                straightRateMode = selected.straightRateMode,
                level = request.djLevel,
                useNoStemVariant = false,
            ) is MixOutcome.Ok
        val nativeDryClubPlan = planV1?.recipeParams?.get("clubEngine") == 1.0 && planV1.requiredStems.isEmpty()
        val usedNoStemVariant = if (planV1 != null) {
            (request.preferNoStemVariant && !nativeDryClubPlan) || (rawPartialStemMissing && !partialStemsCanCompile)
        } else request.preferNoStemVariant || (script?.outUsesStems != true && script?.inUsesStems != true && stemsRequired > 0)
        if (usedNoStemVariant && planV1?.choreography?.technique?.isStemDependentMove == true && !request.preferNoStemVariant) {
            // A stem move without its stems is not that move. Rank again among what can play, with a new
            // technique/plan id, rather than rewrite it into dry PCM that keeps the stem move's name and score.
            val timings = PairTimings(outId = request.outTrack.id, inId = request.inTrack.id,
                prepStartMs = host.nowMs() - analysisMs, analysisMs = analysisMs, planMs = planMs,
                stemMsOut = stemMsOut, stemMsIn = stemMsIn,
                fallbackReason = "stems_unavailable_reranked")
            val reuse = PreparedPair(outId = request.outTrack.id, inId = request.inTrack.id, generation = gen,
                djLevel = request.djLevel, mixEnergy = request.mixEnergy,
                energyMode = request.energyMode, autoEnergyDecision = request.autoEnergyDecision,
                state = PrepState.PLANNED,
                sampleRate = request.sampleRate, outRegion = outRegion, inRegion = inRegion,
                outAnalysis = outA, inAnalysis = inA)
            rankAgainstMissingStems(gen, request, timings, outA, inA, reuse, planV1,
                "stems_incomplete completed=$stemsCompleted required=$stemsRequired", anchor = rerankedFrom)
            return
        }
        if (usedNoStemVariant && (planV1?.hasNoStemVariant == false || canonicalRecipe?.noStemSteps?.isEmpty() == true)) {
            abandon(gen, request, RefusalReason.NO_STEM_RECIPE_UNAVAILABLE, "required_stems_unavailable_no_dry_variant")
            return
        }
        val usedOutStems = if (request.preferNoStemVariant) null else outStems
        val usedInStems = if (request.preferNoStemVariant) null else inStems
        val stemsCount = if (usedNoStemVariant) 0 else maxOf(usedOutStems?.stemCount ?: 0, usedInStems?.stemCount ?: 0)
        if (!usedNoStemVariant && (usedOutStems != null || usedInStems != null) && host.mixExecutor() == null) {
            // Standalone JVM preparation has no renderer/session publication boundary. Keep its
            // historical evidence line for host diagnostics; live execution records consumption
            // only after the accepted renderer session is published.
            fun window(trackId: String, stems: StemSet?, start: Double?, end: Double?, computeMs: Long) = stems?.let {
                "$trackId@${start ?: it.regionStartSec}-${end ?: (it.regionStartSec + it.frames.toDouble() / it.sampleRate)}" +
                    " kinds=${it.left.keys.joinToString(",") { kind -> kind.name }} origin=${if (computeMs > 0L) "computed" else "cache"}"
            }
            host.telemetryEvent("mix.stems.consumed", mapOf(
                "generation" to gen, "planId" to planV1?.planId, "recipeId" to planV1?.recipeId,
                "technique" to planV1?.choreography?.technique?.name,
                "out" to window(request.outTrack.id, usedOutStems, outStemWindowStartSec, outStemWindowEndSec, stemMsOut),
                "in" to window(request.inTrack.id, usedInStems, inStemWindowStartSec, inStemWindowEndSec, stemMsIn),
            ) + ProcessMemory.snapshotFields() + EngineQaMetrics.erbFields())
        }
        val leadSec = (windowStartSec - host.positionSec()).coerceAtLeast(0.0)
        val readyAtMs = host.nowMs()

        // Queue the main-dispatcher artwork prefetch before publishing PREPARED, so any observer
        // that reacts to the published state can drain the main dispatcher and see it queued.
        request.inTrack.mediaItem?.let { item ->
            host.scope.launch(host.mainDispatcher) {
                if (!host.isAborted(gen)) host.onArtworkPrefetch(item)
            }
        }

        host.publishIfCurrent(gen) { cur ->
            cur.copy(
                state = if (cur.state.ordinal < PrepState.PREPARED.ordinal) PrepState.PREPARED else cur.state,
                script = script,
                topCandidates = top3,
                outStems = usedOutStems,
                inStems = usedInStems,
                outStemWindowStartSec = outStemWindowStartSec.takeIf { usedOutStems != null },
                outStemWindowEndSec = outStemWindowEndSec.takeIf { usedOutStems != null },
                inStemWindowStartSec = inStemWindowStartSec.takeIf { usedInStems != null },
                inStemWindowEndSec = inStemWindowEndSec.takeIf { usedInStems != null },
                outRegion = outRegion,
                inRegion = inRegion,
                preparedAtMs = readyAtMs,
                // Resource availability does not change which performance is READY.
                // Only the successful renderer swap can change its selected variant.
                useNoStemVariant = if (cur.preparedSession != null) cur.preparedSessionNoStem else usedNoStemVariant,
                timings = cur.timings.copy(
                    analysisMs = analysisMs,
                    planMs = planMs,
                    stemMsOut = stemMsOut,
                    stemMsIn = stemMsIn,
                    preparedLeadSec = leadSec,
                    path = selected.pathHint,
                    level = request.djLevel.name,
                    move = canonicalRecipe?.family?.name ?: script?.move?.name.orEmpty(),
                    fxCount = if (planV1 != null) 0 else script?.fxCount ?: 0,
                    stems = stemsCount,
                    fallbackReason = selected.fallbackReason.ifBlank {
                        if (usedNoStemVariant && stemsCompleted < stemsRequired) "stems_unavailable_using_no_stem_steps"
                        else cur.timings.fallbackReason
                    },
                ),
            )
        }

        if (planV1 != null) {
            val activeExecutor = host.mixExecutor()
            if (activeExecutor != null) {
                val dispatchedCompleted = if (partialStemsCanCompile) stemsCompleted.coerceAtLeast(1) else stemsCompleted
                val dispatchedRequired = when {
                    usedNoStemVariant -> 0
                    partialStemsCanCompile -> dispatchedCompleted
                    else -> stemsRequired
                }
                activeExecutor.dispatch(
                    MixEvent.StemsReady(
                        planId = planV1.planId,
                        generation = gen,
                        stemsCompleted = dispatchedCompleted,
                        stemsRequired = dispatchedRequired,
                        stemLatencyOutMs = stemMsOut.takeIf { it > 0L },
                        stemLatencyInMs = stemMsIn.takeIf { it > 0L },
                        useNoStemVariant = usedNoStemVariant,
                        variantRevision = host.variantRevision,
                    ),
                )
            } else if (LoopMixRenderer.available) {
                host.prepareRendererIfCurrent(gen, usedNoStemVariant)
            }
        }
    }

    companion object {
        private const val STEM_COMPUTE_TIMEOUT_MS = 18_000L

        private fun LoopRegion.decodedRangeMs(sampleRate: Int) = TimeRangeMs(
            (start * 1000).roundToLong(),
            ((start + left.size.toDouble() / sampleRate) * 1000).roundToLong(),
        )

        /** Computes the OUT/IN `[fromSec, toSec]` PCM decode windows padded around the planned transition. */
        internal fun computeDecodeWindows(
            effectivePlan: LoopMix.Plan?,
            exitWindowSec: ClosedFloatingPointRange<Double>?,
            entryCueSec: Double,
            outDurationSec: Double,
            inDurationSec: Double,
            outAnalysis: TrackAnalysis,
            inAnalysis: TrackAnalysis,
            sampleRate: Int,
            straightRateMode: StraightRateMode? = null,
            level: DjLevel = AutomixV2Choreo.level,
            landingTailEndSec: Double? = null,
        ): Pair<Pair<Double, Double>, Pair<Double, Double>> {
            val outBarSec = barSeconds(outAnalysis.bpm, effectivePlan?.out?.beatSec ?: 0.5)
            val inBarSec = barSeconds(inAnalysis.bpm, effectivePlan?.inn?.beatSec ?: 0.5)
            if (effectivePlan != null) {
                val bounds = LoopMixSession.decodeRequirements(effectivePlan, sampleRate, outAnalysis, inAnalysis, straightRateMode, level)
                val clock = LoopMix.Clock(effectivePlan)
                val echoHold = if (effectivePlan.echoTail) effectivePlan.out.beatSec * 8 else 0.0
                val outStop = clock.releaseAt + 0.05 + echoHold + effectivePlan.exitTailSeconds
                val tailRate = if (clock.beats >= 1) {
                    val b0 = clock.beatTimes[clock.beats - 1]
                    val b1 = clock.beatTimes[clock.beats]
                    (effectivePlan.out.beatSec / (b1 - b0).coerceAtLeast(1e-6)).coerceIn(0.85, 1.15)
                } else 1.0
                val outHasTailKnot = !effectivePlan.outLoops && outStop > clock.releaseAt + 1e-6
                val actualInTo = runCatching {
                    val knots = LoopMixSession.buildDeckKnots(
                        effectivePlan, clock, sampleRate, outAnalysis, inAnalysis,
                        outHasTailKnot, outStop, tailRate, straightRateMode, level,
                    )
                    val geom = LoopMixSession.incomingGeometry(effectivePlan, clock, knots)
                    val extra = ((landingTailEndSec ?: clock.elementAt) - clock.elementAt).coerceAtLeast(0.0)
                    maxOf(bounds.inTo, geom.requiredEnd + if (extra > 0) extra + .100 else 0.0)
                }.getOrDefault(bounds.inTo)

                // PCM decode keeps seek/resample margin even when the core is already at the
                // 40s stem cap. Stem separation below still uses the default cap.
                val outMaxRegion = maxOf(
                    AutomixV2Choreo.MAX_STEM_REGION_SEC,
                    (bounds.outTo - bounds.outFrom) + 4.0,
                )
                val inMaxRegion = maxOf(
                    AutomixV2Choreo.MAX_STEM_REGION_SEC,
                    (actualInTo - bounds.inFrom) + 4.0,
                )
                val outWin = paddedWindow(
                    coreFrom = bounds.outFrom,
                    coreTo = bounds.outTo,
                    padSec = 2.0 * outBarSec,
                    trackDurationSec = outDurationSec,
                    maxRegionSec = outMaxRegion,
                )
                val inWin = paddedWindow(
                    coreFrom = bounds.inFrom,
                    coreTo = actualInTo,
                    padSec = 2.0 * inBarSec,
                    trackDurationSec = inDurationSec,
                    maxRegionSec = inMaxRegion,
                )
                return outWin to inWin
            }
            val window = requireNotNull(exitWindowSec)
            val span = (window.endInclusive - window.start).coerceAtLeast(4.0)
            val outWin = paddedWindow(
                coreFrom = (window.start - 1.0).coerceAtLeast(0.0),
                coreTo = window.endInclusive + 1.0,
                padSec = 2.0 * outBarSec,
                trackDurationSec = outDurationSec,
            )
            val inWin = paddedWindow(
                coreFrom = (entryCueSec - 1.0).coerceAtLeast(0.0),
                coreTo = entryCueSec + span + 3.0,
                padSec = 2.0 * inBarSec,
                trackDurationSec = inDurationSec,
            )
            return outWin to inWin
        }

        /** Determines which deck sides require stem separation based on top-ranked candidate recipes. */
        internal fun requiredStemSides(
            effectivePlan: LoopMix.Plan?,
            v2Prep: ChoreoSessionGlue.Prep?,
            outA: TrackAnalysis,
            inA: TrackAnalysis,
            sungOut: List<LoopMix.Span>?,
            sungIn: List<LoopMix.Span>?,
            sampleRate: Int,
            caps: Int,
            level: DjLevel,
            outId: String,
            inId: String,
            albumOrder: Boolean,
        ): Pair<Boolean, Boolean> {
            if (effectivePlan == null) return true to true
            val inputs = ChoreoScriptBuilder.buildChoreoInputs(
                effectivePlan = effectivePlan,
                v2Prep = v2Prep,
                outA = outA,
                inA = inA,
                sungOut = sungOut,
                sungIn = sungIn,
                outStems = ChoreoScriptBuilder.dummyStemView(sampleRate),
                inStems = ChoreoScriptBuilder.dummyStemView(sampleRate),
                sampleRate = sampleRate,
                caps = caps,
                level = level,
                outId = outId,
                inId = inId,
                albumOrder = albumOrder,
                stemsExpected = true,
            )
            val top3 = Choreographer.rank(inputs).take(3).map { it.recipeId }.toMutableList()
            v2Prep?.forcedRecipe?.let { if (it !in top3) top3.add(0, it) }
            var needOut = false
            var needIn = false
            for (id in top3) {
                val recipe = Recipes.byId(id)
                val needsAny = recipe.requiresStems > 0 || recipe.stemModeMinStems > 0 ||
                    recipe.steps.any {
                        (it is RecipeStep.LaneCurve && it.kind.isStem) ||
                            (it is RecipeStep.SwapLows && it.useBassStems)
                    }
                if (needsAny) {
                    if (recipe.requiresStems > 0 || recipe.steps.any {
                            (it is RecipeStep.LaneCurve &&
                                it.deck == DeckTarget.OUT && it.kind.isStem) ||
                                (it is RecipeStep.SwapLows && it.useBassStems)
                        }
                    ) {
                        needOut = true
                    }
                    if ((recipe.requiresStems > 0 && id != RecipeId.C3 && id != RecipeId.F4) || recipe.steps.any {
                            (it is RecipeStep.LaneCurve &&
                                it.deck == DeckTarget.IN && it.kind.isStem) ||
                                (it is RecipeStep.SwapLows && it.useBassStems)
                        }
                    ) {
                        needIn = true
                    }
                }
            }
            return needOut to needIn
        }

        /**
         * PCM handed to SCNet. Never the whole decoded region: a missed slice used to separate
         * the prefetch tile (48 s, 5 chunks, 2,116,800 frames at 44.1 kHz) when the mix only
         * needs the overlap plus [STEM_OVERLAP_PAD_SEC].
         */
        internal fun stemRegionForSeparation(
            region: LoopRegion,
            sampleRate: Int,
            fromSec: Double,
            toSec: Double,
        ): LoopRegion? {
            val rate = sampleRate.coerceAtLeast(1)
            val regionEnd = region.start + region.left.size.toDouble() / rate
            val from = fromSec.coerceIn(region.start, regionEnd)
            val to = toSec.coerceIn(from, regionEnd)
            val sliced = sliceLoopRegion(region, rate, from, to) ?: return null
            val maxSec = STEM_WINDOW_MAX_SEC + GRACEFUL_RELEASE_EXTRA_SEC
            val dur = sliced.left.size.toDouble() / rate
            if (dur <= maxSec + 0.05) return sliced
            val mid = sliced.start + dur / 2.0
            val cappedFrom = (mid - maxSec / 2.0).coerceAtLeast(sliced.start)
            val cappedTo = (cappedFrom + maxSec).coerceAtMost(sliced.start + dur)
            return sliceLoopRegion(sliced, rate, cappedFrom, cappedTo)
        }

        /** Slices an already-decoded [LoopRegion] if it strictly covers `[fromSec, toSec]`. */
        internal fun sliceLoopRegion(
            region: LoopRegion?,
            sampleRate: Int,
            fromSec: Double,
            toSec: Double,
        ): LoopRegion? {
            if (region == null || sampleRate <= 0 || region.left.isEmpty() ||
                region.left.size != region.right.size || toSec <= fromSec
            ) return null
            val frames = region.left.size
            val endSec = region.start + frames.toDouble() / sampleRate
            if (fromSec + 0.5 / sampleRate < region.start || toSec - 0.5 / sampleRate > endSec) return null
            val startOffset = ((fromSec - region.start) * sampleRate).roundToLong().toInt().coerceIn(0, frames)
            val endOffset = ((toSec - region.start) * sampleRate).roundToLong().toInt().coerceIn(startOffset, frames)
            if (endOffset <= startOffset) return null
            return LoopRegion(
                left = region.left.copyOfRange(startOffset, endOffset),
                right = region.right.copyOfRange(startOffset, endOffset),
                start = region.start + startOffset.toDouble() / sampleRate,
                assetVersion = region.assetVersion,
            )
        }

        /** Slices an existing [StemSet] to `[fromSec, toSec]` when contained inside its bounds. */
        internal fun sliceStemSet(
            stems: StemSet?,
            fromSec: Double,
            toSec: Double,
        ): StemSet? {
            if (stems == null || stems.sampleRate <= 0 || stems.frames <= 0 || toSec <= fromSec) return null
            val sr = stems.sampleRate
            val endSec = stems.regionStartSec + stems.frames.toDouble() / sr
            if (fromSec + 0.5 / sr < stems.regionStartSec || toSec - 0.5 / sr > endSec) return null
            val startOffset = ((fromSec - stems.regionStartSec) * sr).roundToLong().toInt().coerceIn(0, stems.frames)
            val endOffset = ((toSec - stems.regionStartSec) * sr).roundToLong().toInt().coerceIn(startOffset, stems.frames)
            val newFrames = endOffset - startOffset
            if (newFrames <= 0) return null
            return StemSet(
                sampleRate = sr,
                frames = newFrames,
                regionStartSec = stems.regionStartSec + startOffset.toDouble() / sr,
                left = stems.left.mapValues { (_, arr) -> arr.copyOfRange(startOffset, endOffset) },
                right = stems.right.mapValues { (_, arr) -> arr.copyOfRange(startOffset, endOffset) },
                stemCount = stems.stemCount,
                confidence = stems.confidence,
                residualRatio = stems.residualRatio,
            )
        }

        /** 8C: true when these stems are too degraded/low-confidence to play and should use ERB. */
        internal fun shouldFallbackStemsToErbUnmasker(stems: StemSet?): Boolean =
            stems != null && stems.shouldFallbackToErbUnmasker()

        /**
         * Batch 8C: surgical-authority tier for [stems] (null -> REJECTED: nothing to play).
         * CAPPED decks keep stems with the -6 dB attenuation floor set by the session;
         * REJECTED decks take the existing ERB-unmasker fallback above.
         */
        internal fun stemTierFor(stems: StemSet?): StemTier =
            stems?.stemTier() ?: StemTier.STEM_RESIDUAL_REJECTED

        /**
         * 8C: fixed 20 s stem window centred on [centerSec], clamped inside the decoded region
         * `[regionStartSec, regionEndSec]`. Delegates edge-shifting and short-track behaviour to
         * [StemMath.fixedWindowBounds]; invalid/empty regions collapse to a finite empty point.
         */
        internal fun boundedTwentySecStemWindow(
            centerSec: Double,
            regionStartSec: Double,
            regionEndSec: Double,
        ): Pair<Double, Double> {
            if (!regionStartSec.isFinite() || !regionEndSec.isFinite() || regionEndSec <= regionStartSec) {
                val point = if (regionStartSec.isFinite()) regionStartSec
                    else if (regionEndSec.isFinite()) regionEndSec else 0.0
                return point to point
            }
            val (relStart, relEnd) = StemMath.fixedWindowBounds(
                centerSec = centerSec - regionStartSec,
                trackDurationSec = regionEndSec - regionStartSec,
                windowSec = StemMath.FIXED_WINDOW_SECONDS,
            )
            val start = (regionStartSec + relStart).coerceIn(regionStartSec, regionEndSec)
            val end = (regionStartSec + relEnd).coerceIn(start, regionEndSec)
            return start to end
        }

        /** 8C: builds stem refs carrying the source [StemSet]'s confidence and residual ratio. */
        internal fun stemRegionRefs(
            trackId: String,
            deck: CoreDeckTarget,
            region: LoopRegion,
            stems: StemSet?,
            sampleRate: Int,
        ): List<StemRegionRef> {
            if (stems == null || sampleRate <= 0 || stems.sampleRate != sampleRate ||
                !stems.regionStartSec.isFinite() || abs(stems.regionStartSec - region.start) > 0.5 / sampleRate ||
                stems.frames != region.left.size || stems.frames != region.right.size ||
                stems.left.keys != stems.right.keys ||
                stems.left.values.any { it.size != stems.frames } ||
                stems.right.values.any { it.size != stems.frames }
            ) return emptyList()
            fun kind(value: StemKind): CoreStemKind = when (value) {
                StemKind.VOCALS -> CoreStemKind.VOCALS
                StemKind.DRUMS -> CoreStemKind.DRUMS
                StemKind.BASS -> CoreStemKind.BASS
                StemKind.OTHER -> CoreStemKind.OTHER
            }
            val endMs = ((stems.regionStartSec + stems.frames.toDouble() / sampleRate) * 1000.0).roundToLong()
            return stems.left.keys.mapNotNull { stem ->
                if (stems.right[stem] == null) null else StemRegionRef(
                    deck = deck, stem = kind(stem), trackId = trackId,
                    startMs = (stems.regionStartSec * 1000.0).roundToLong(), endMs = endMs,
                    sampleRateHz = sampleRate,
                    confidence = stems.confidence,
                    residualRatio = stems.residualRatio,
                    stemCount = stems.stemCount,
                )
            }
        }

        /** Computes 4-beat bar duration in seconds from [bpm] or a positive [fallbackBeatSec]. */
        internal fun barSeconds(bpm: Double, fallbackBeatSec: Double): Double =
            if (bpm.isFinite() && bpm > 1.0) (240.0 / bpm) else (fallbackBeatSec.takeIf { it > 0.05 } ?: 0.5) * 4.0

        /** Overlap sent to SCNet. [paddedWindow] keeps [AutomixV2Choreo.MAX_STEM_REGION_SEC] here. */
        private fun overlapStemBounds(
            region: LoopRegion,
            regionEnd: Double,
            coreFrom: Double,
            coreTo: Double,
            padSec: Double,
        ): Pair<Double, Double> {
            val (rawFrom, rawTo) = paddedWindow(
                coreFrom = (coreFrom - region.start).coerceAtLeast(0.0),
                coreTo = (coreTo - region.start).coerceAtLeast(0.0),
                padSec = padSec,
                trackDurationSec = (regionEnd - region.start).coerceAtLeast(0.0),
            )
            val from = (region.start + rawFrom).coerceIn(region.start, regionEnd)
            val to = (region.start + rawTo).coerceIn(from, regionEnd)
            return if (to > from + 0.05) from to to else region.start to regionEnd
        }

        /** Narrows SCNet to the exact overlap, padded by [STEM_OVERLAP_PAD_SEC] (Song A may add Graceful Release). */
        internal fun computeStemOverlapWindows(
            effectivePlan: LoopMix.Plan?,
            outRegion: LoopRegion?,
            inRegion: LoopRegion?,
            outA: TrackAnalysis,
            inA: TrackAnalysis,
            sampleRate: Int,
            straightRateMode: StraightRateMode?,
            level: DjLevel,
            windowStartSec: Double,
            windowEndSec: Double,
            entryCueSec: Double,
            outExtraSec: Double = 0.0,
        ): Pair<Pair<Double, Double>?, Pair<Double, Double>?> {
            val sr = sampleRate.coerceAtLeast(1).toDouble()
            val outRegionEnd = outRegion?.let { it.start + it.left.size.toDouble() / sr } ?: 0.0
            val inRegionEnd = inRegion?.let { it.start + it.left.size.toDouble() / sr } ?: 0.0

            if (effectivePlan == null) {
                val span = (windowEndSec - windowStartSec).coerceAtLeast(4.0)
                val outBounds = outRegion?.let {
                    exactStemWindow(it.start, outRegionEnd, windowStartSec, windowEndSec, outExtraSec)
                }
                val inBounds = inRegion?.let {
                    exactStemWindow(it.start, inRegionEnd, entryCueSec, entryCueSec + span, 0.0)
                }
                return outBounds to inBounds
            }

            val clock = LoopMix.Clock(effectivePlan)
            val knots = runCatching {
                val echoHold = if (effectivePlan.echoTail) effectivePlan.out.beatSec * 8 else 0.0
                val outStop = clock.releaseAt + 0.05 + echoHold + effectivePlan.exitTailSeconds
                val tailRate = if (clock.beats >= 1) {
                    val b0 = clock.beatTimes[clock.beats - 1]
                    val b1 = clock.beatTimes[clock.beats]
                    (effectivePlan.out.beatSec / (b1 - b0).coerceAtLeast(1e-6)).coerceIn(0.85, 1.15)
                } else 1.0
                val outHasTailKnot = !effectivePlan.outLoops && outStop > clock.releaseAt + 1e-6
                LoopMixSession.buildDeckKnots(
                    effectivePlan, clock, sampleRate, outA, inA,
                    outHasTailKnot, outStop, tailRate, straightRateMode, level,
                )
            }.getOrNull()

            val outOverlapStart = effectivePlan.out.loopStart
            val outOverlapEnd = if (effectivePlan.outLoops) {
                effectivePlan.out.loopEnd
            } else {
                val releasePos = knots?.let {
                    ChoreoScriptBuilder.interpolateKnots(it.outFrames, it.outPositionsSec, clock.releaseAt * sr)
                } ?: (outOverlapStart + clock.releaseAt)
                maxOf(effectivePlan.out.loopEnd, releasePos)
            }

            val inOverlapStart = effectivePlan.inn.loopStart
            val inOverlapEnd = if (effectivePlan.inLoops) {
                effectivePlan.inn.loopEnd
            } else {
                val releasePos = knots?.let {
                    ChoreoScriptBuilder.interpolateKnots(it.inFrames, it.inPositionsSec, clock.releaseAt * sr)
                } ?: (inOverlapStart + clock.releaseAt)
                maxOf(effectivePlan.inn.loopEnd, releasePos)
            }

            val outBounds = outRegion?.let {
                exactStemWindow(it.start, outRegionEnd, outOverlapStart, outOverlapEnd, outExtraSec)
            }
            val inBounds = inRegion?.let {
                exactStemWindow(it.start, inRegionEnd, inOverlapStart, inOverlapEnd, 0.0)
            }
            return outBounds to inBounds
        }

        /**
         * Stem inference window is `[mixStart - 2s, mixEnd + 2s]`, held to 16–24 s.
         * [extraEndSec] is Song A's vocal-phrase tail and may extend slightly past 24 s.
         */
        internal fun exactStemWindow(
            regionStart: Double,
            regionEnd: Double,
            overlapStart: Double,
            overlapEnd: Double,
            extraEndSec: Double = 0.0,
        ): Pair<Double, Double> {
            val pad = STEM_OVERLAP_PAD_SEC
            val slack = extraEndSec.coerceIn(0.0, GRACEFUL_RELEASE_EXTRA_SEC)
            var from = (overlapStart - pad).coerceIn(regionStart, regionEnd)
            var to = (overlapEnd + pad + slack).coerceIn(from, regionEnd)
            val maxSpan = STEM_WINDOW_MAX_SEC + slack
            val span = to - from
            if (span > maxSpan) {
                val center = ((overlapStart + overlapEnd) / 2.0).coerceIn(regionStart, regionEnd)
                from = (center - STEM_WINDOW_MAX_SEC / 2.0).coerceAtLeast(regionStart)
                to = (from + maxSpan).coerceAtMost(regionEnd)
                from = (to - maxSpan).coerceAtLeast(regionStart)
            } else if (span + 1e-6 < STEM_WINDOW_MIN_SEC && regionEnd - regionStart >= STEM_WINDOW_MIN_SEC) {
                val deficit = STEM_WINDOW_MIN_SEC - span
                from = (from - deficit / 2.0).coerceAtLeast(regionStart)
                to = (from + STEM_WINDOW_MIN_SEC).coerceAtMost(regionEnd)
                from = (to - STEM_WINDOW_MIN_SEC).coerceAtLeast(regionStart)
            }
            if (to > from + 0.05) return from to to
            val mid = ((overlapStart + overlapEnd) / 2.0).coerceIn(regionStart, regionEnd)
            val half = STEM_WINDOW_MIN_SEC / 2.0
            val fallbackFrom = (mid - half).coerceAtLeast(regionStart)
            val fallbackTo = (fallbackFrom + STEM_WINDOW_MIN_SEC).coerceAtMost(regionEnd)
            return if (fallbackTo > fallbackFrom + 0.05) {
                fallbackFrom to fallbackTo
            } else {
                regionStart to minOf(regionEnd, regionStart + STEM_WINDOW_MAX_SEC)
            }
        }

        internal const val STEM_OVERLAP_PAD_SEC = 2.0
        internal const val STEM_WINDOW_MIN_SEC = 16.0
        internal const val STEM_WINDOW_MAX_SEC = 24.0
        internal const val GRACEFUL_RELEASE_EXTRA_SEC = 4.0

        /**
         * P1 #8: tight provisional cache probe. The canonical cache only answers
         * when the requested window is contained in one stored StemSet, and the
         * plan's exact stem window is unknowable pre-selection, so a single
         * 24 s tail/head guess validates almost nothing (a miss on [outDur-24,
         * outDur] is compatible with a cached [156,172] window). Probe small
         * 12 s windows sliding over the exit (outro) and entry (intro)
         * candidate zones instead: any contained window proves validated
         * compatible coverage for that track. False positives are harmless —
         * the exact required-window check still decides attachment, and a miss
         * keeps the dry fallback. Never launches inference.
         */
        private const val PROBE_WINDOW_SEC = 12.0
        private const val PROBE_STEP_SEC = 8.0

        internal fun cachedProbeWindows(
            durationSec: Double,
            analysis: TrackAnalysis,
            isOutgoing: Boolean,
        ): List<Pair<Double, Double>> {
            val dur = durationSec.takeIf { it.isFinite() } ?: analysis.duration
            if (!dur.isFinite() || dur < 4.0) return emptyList()
            if (dur <= PROBE_WINDOW_SEC) return listOf(0.0 to dur)
            val zone = if (isOutgoing) {
                val outro = analysis.outroStartTime.takeIf { it.isFinite() && it in 0.0..dur } ?: (dur - 24.0).coerceAtLeast(0.0)
                (outro - 24.0).coerceAtLeast(0.0) to dur
            } else {
                val intro = analysis.introEndTime.takeIf { it.isFinite() && it in 0.0..dur } ?: 24.0
                0.0 to (intro + 32.0).coerceAtMost(dur)
            }
            val windows = mutableListOf<Pair<Double, Double>>()
            var start = zone.first
            while (start + PROBE_WINDOW_SEC <= zone.second) {
                windows += start to start + PROBE_WINDOW_SEC
                start += PROBE_STEP_SEC
            }
            val edge = if (isOutgoing) (dur - PROBE_WINDOW_SEC).coerceAtLeast(0.0) to dur else 0.0 to PROBE_WINDOW_SEC.coerceAtMost(dur)
            if (edge !in windows) windows += edge
            return windows
        }

        @JvmName("hasCachedCoverageByCheck")
        internal fun hasCachedCoverage(
            hasCoverage: (trackId: String, sampleRate: Int, startSec: Double, endSec: Double) -> Boolean,
            trackId: String,
            sampleRate: Int,
            durationSec: Double,
            analysis: TrackAnalysis,
            isOutgoing: Boolean,
        ): Boolean = cachedProbeWindows(durationSec, analysis, isOutgoing)
            .any { (start, end) -> hasCoverage(trackId, sampleRate, start, end) }

        internal fun hasCachedCoverage(
            lookup: (trackId: String, sampleRate: Int, startSec: Double, endSec: Double) -> StemSet?,
            trackId: String,
            sampleRate: Int,
            durationSec: Double,
            analysis: TrackAnalysis,
            isOutgoing: Boolean,
        ): Boolean = hasCachedCoverage(
            hasCoverage = { id, rate, start, end -> lookup(id, rate, start, end) != null },
            trackId = trackId,
            sampleRate = sampleRate,
            durationSec = durationSec,
            analysis = analysis,
            isOutgoing = isOutgoing,
        )

        /** Shared-kind view of the V1 per-deck stem requirements. */
        internal fun requiredSharedKinds(
            required: Collection<DeckStemRequirement>,
            deck: CoreDeckTarget,
        ): List<StemKind> = required.filter { it.deck == deck }.map {
            when (it.stem) {
                CoreStemKind.VOCALS -> StemKind.VOCALS
                CoreStemKind.DRUMS -> StemKind.DRUMS
                CoreStemKind.BASS -> StemKind.BASS
                CoreStemKind.OTHER -> StemKind.OTHER
            }
        }

        /** Prefetch and attachment must use the same frozen source clocks, including release tails. */
        internal fun frozenStemWindows(pair: PreparedPair): Pair<Pair<Double, Double>?, Pair<Double, Double>?>? {
            val plan = pair.plan ?: return null
            val frozen = pair.transitionPlanV1 ?: return null
            val out = pair.outRegion ?: return null
            val incoming = pair.inRegion ?: return null
            val outA = pair.outAnalysis ?: return null
            val inA = pair.inAnalysis ?: return null
            val rate = pair.sampleRate
            val outKinds = requiredSharedKinds(frozen.requiredStems, CoreDeckTarget.OUT)
            val inKinds = requiredSharedKinds(frozen.requiredStems, CoreDeckTarget.IN)
            val (outBounds, inBounds) = computeStemOverlapWindows(
                plan, out, incoming, outA, inA, rate, pair.straightRateMode, pair.djLevel,
                pair.plannedWindowStartSec, pair.plannedWindowEndSec, pair.entryCueSec,
                outExtraSec = gracefulStemExtra(pair.frozenRecipe?.name ?: frozen.recipeName, outKinds.isNotEmpty()),
            )
            return outBounds.takeIf { outKinds.isNotEmpty() } to inBounds.takeIf { inKinds.isNotEmpty() }
        }

        /** Attach only complete, aligned cache windows to the admitted geometry. Keep the dry session untouched. */
        internal fun attachFrozenCache(
            pair: PreparedPair,
            lookup: (String, LoopRegion, Int, Collection<StemKind>) -> StemSet?,
        ): PreparedPair? {
            val frozen = pair.transitionPlanV1 ?: return null
            val out = pair.outRegion ?: return null
            val incoming = pair.inRegion ?: return null
            val rate = pair.sampleRate
            val outKinds = requiredSharedKinds(frozen.requiredStems, CoreDeckTarget.OUT)
            val inKinds = requiredSharedKinds(frozen.requiredStems, CoreDeckTarget.IN)
            val (outBounds, inBounds) = frozenStemWindows(pair) ?: return null
            val a = if (outKinds.isEmpty()) null else loadExactWindow(pair.outId, out, outBounds, rate, outKinds, lookup) ?: return null
            val b = if (inKinds.isEmpty()) null else loadExactWindow(pair.inId, incoming, inBounds, rate, inKinds, lookup) ?: return null
            return pair.copy(
                cachedHeroInputs = true,
                outStems = a?.first, inStems = b?.first,
                outStemWindowStartSec = a?.second?.start,
                outStemWindowEndSec = a?.second?.let { it.start + it.left.size.toDouble() / rate },
                inStemWindowStartSec = b?.second?.start,
                inStemWindowEndSec = b?.second?.let { it.start + it.left.size.toDouble() / rate },
            )
        }

        private fun gracefulStemExtra(name: String?, outRequired: Boolean): Double =
            songAGracefulExtensionSec(outRequired && name?.contains("Graceful", ignoreCase = true) == true)

        private fun loadExactWindow(id: String, region: LoopRegion?, bounds: Pair<Double, Double>?, rate: Int,
            kinds: Collection<StemKind>, lookup: (String, LoopRegion, Int, Collection<StemKind>) -> StemSet?,
        ): Pair<StemSet, LoopRegion>? = loadExactWindowChecked(id, region, bounds, rate, kinds, lookup).first

        /** [loadExactWindow] plus the first sub-check that refused, for readiness telemetry. */
        private fun loadExactWindowChecked(id: String, region: LoopRegion?, bounds: Pair<Double, Double>?, rate: Int,
            kinds: Collection<StemKind>, lookup: (String, LoopRegion, Int, Collection<StemKind>) -> StemSet?,
        ): Pair<Pair<StemSet, LoopRegion>?, String?> {
            if (region == null) return null to "no_region"
            if (bounds == null) return null to "no_bounds"
            val window = sliceLoopRegion(region, rate, bounds.first, bounds.second) ?: return null to "slice_null"
            val stems = lookup(id, window, rate, kinds) ?: return null to "lookup_null"
            if (!StemAdapter.matchesRegion(stems, window.left.size, rate)) return null to "size_mismatch"
            if (!hasRequiredKinds(stems, kinds)) {
                val missing = kinds.filter { stems.left[it]?.size != stems.frames || stems.right[it]?.size != stems.frames }
                return null to "kinds_missing:${missing.joinToString(",")}"
            }
            if (!stems.regionStartSec.isFinite()) return null to "start_not_finite"
            if (abs(stems.regionStartSec - window.start) > 0.5 / rate) return null to "misaligned"
            return (compositeStemSetForRegion(region, stems, rate) to window) to null
        }

        /** First reason [attachFrozenCache] would refuse [pair], or null when it would attach. Telemetry only. */
        internal fun attachFrozenCacheRefusal(
            pair: PreparedPair,
            lookup: (String, LoopRegion, Int, Collection<StemKind>) -> StemSet?,
        ): String? {
            pair.transitionPlanV1 ?: return "no_frozen_plan"
            val out = pair.outRegion ?: return "out:no_region"
            val incoming = pair.inRegion ?: return "in:no_region"
            val rate = pair.sampleRate
            val outKinds = requiredSharedKinds(pair.transitionPlanV1!!.requiredStems, CoreDeckTarget.OUT)
            val inKinds = requiredSharedKinds(pair.transitionPlanV1!!.requiredStems, CoreDeckTarget.IN)
            val (outBounds, inBounds) = frozenStemWindows(pair) ?: return "no_frozen_windows"
            if (outKinds.isNotEmpty()) {
                loadExactWindowChecked(pair.outId, out, outBounds, rate, outKinds, lookup).second?.let { return "out:$it" }
            }
            if (inKinds.isNotEmpty()) {
                loadExactWindowChecked(pair.inId, incoming, inBounds, rate, inKinds, lookup).second?.let { return "in:$it" }
            }
            return null
        }

        /** True when [stems] carries every required kind at full width (as [countCompletedAndRequiredStems] counts). */
        internal fun hasRequiredKinds(stems: StemSet?, required: Collection<StemKind>): Boolean =
            stems != null && required.all { stems.left[it]?.size == stems.frames && stems.right[it]?.size == stems.frames }

        /** Extra Song A audio when Graceful Release is holding a vocal phrase past the overlap. */
        internal fun songAGracefulExtensionSec(gracefulReleaseExtendsVocal: Boolean): Double =
            if (gracefulReleaseExtendsVocal) GRACEFUL_RELEASE_EXTRA_SEC else 0.0

        /**
         * Which decks actually need SCNet.
         * A vocal-only Song A move over a vocal-free Song B intro separates Song A only.
         * Dry EQ, Dub Echo, and Clean Handover separate nothing.
         */
        internal fun selectiveStemSides(
            separateOut: Boolean,
            separateIn: Boolean,
            outVocalOnly: Boolean,
            incomingIntroVocalFree: Boolean,
            dryMove: Boolean,
        ): Pair<Boolean, Boolean> {
            if (dryMove || (!separateOut && !separateIn)) return false to false
            if (outVocalOnly && incomingIntroVocalFree) return true to false
            return separateOut to separateIn
        }

        internal fun isDryStemMove(recipeName: String?): Boolean {
            val name = recipeName?.trim().orEmpty()
            return name.equals("Dub Echo", true) ||
                name.equals("Clean Handover", true) ||
                name.equals("dry EQ", true) ||
                name.equals("Dry EQ blend", true)
        }

        /** Composites overlap-window [overlapStems] back onto full-region [region] geometry. */
        internal fun compositeStemSetForRegion(
            region: LoopRegion,
            overlapStems: StemSet,
            sampleRate: Int,
        ): StemSet {
            val totalFrames = region.left.size
            if (overlapStems.frames == totalFrames &&
                abs(overlapStems.regionStartSec - region.start) <= 0.5 / sampleRate.coerceAtLeast(1)
            ) {
                return overlapStems
            }
            val offset = ((overlapStems.regionStartSec - region.start) * sampleRate)
                .roundToLong().toInt().coerceIn(0, totalFrames)
            val copyLen = minOf(overlapStems.frames, totalFrames - offset).coerceAtLeast(0)
            val leftMap = HashMap<StemKind, FloatArray>(overlapStems.left.size)
            val rightMap = HashMap<StemKind, FloatArray>(overlapStems.right.size)
            for ((kind, srcL) in overlapStems.left) {
                val srcR = overlapStems.right[kind] ?: continue
                val dstL = if (kind == StemKind.OTHER) region.left.copyOf() else FloatArray(totalFrames)
                val dstR = if (kind == StemKind.OTHER) region.right.copyOf() else FloatArray(totalFrames)
                if (copyLen > 0) {
                    System.arraycopy(srcL, 0, dstL, offset, minOf(copyLen, srcL.size))
                    System.arraycopy(srcR, 0, dstR, offset, minOf(copyLen, srcR.size))
                }
                leftMap[kind] = dstL
                rightMap[kind] = dstR
            }
            return StemSet(
                sampleRate = overlapStems.sampleRate,
                frames = totalFrames,
                regionStartSec = region.start,
                left = leftMap,
                right = rightMap,
                stemCount = overlapStems.stemCount,
                confidence = overlapStems.confidence,
                residualRatio = overlapStems.residualRatio,
            )
        }

        /** 8C alias for [compositeStemSetForRegion]: pads overlap stems onto the full region. */
        internal fun padOverlapStems(
            region: LoopRegion,
            overlapStems: StemSet,
            sampleRate: Int,
        ): StemSet = compositeStemSetForRegion(region, overlapStems, sampleRate)

        /** Counts completed vs. required stems under either V1 contract or heuristic fallback. */
        internal fun countCompletedAndRequiredStems(
            authoritativeV1: Boolean,
            planV1: TransitionPlanV1?,
            needOutStems: Boolean,
            needInStems: Boolean,
            outStems: StemSet?,
            inStems: StemSet?,
        ): Pair<Int, Int> {
            if (authoritativeV1 && planV1 != null) {
                val required = planV1.requiredStems.size
                val completed = planV1.requiredStems.count { req ->
                    val deckStems = if (req.deck == CoreDeckTarget.OUT) outStems else inStems
                    val sharedKind = when (req.stem) {
                        CoreStemKind.VOCALS -> StemKind.VOCALS
                        CoreStemKind.DRUMS -> StemKind.DRUMS
                        CoreStemKind.BASS -> StemKind.BASS
                        CoreStemKind.OTHER -> StemKind.OTHER
                    }
                    deckStems != null && deckStems.left[sharedKind]?.size == deckStems.frames &&
                        deckStems.right[sharedKind]?.size == deckStems.frames
                }
                return completed to required
            }
            val required = (if (needOutStems) 1 else 0) + (if (needInStems) 1 else 0)
            val completed = (if (outStems != null) 1 else 0) + (if (inStems != null) 1 else 0)
            return completed to required
        }

        /** Pads `[coreFrom, coreTo]` symmetrically within `[0, trackDurationSec]` and [maxRegionSec]. */
        internal fun paddedWindow(
            coreFrom: Double,
            coreTo: Double,
            padSec: Double,
            trackDurationSec: Double,
            maxRegionSec: Double = AutomixV2Choreo.MAX_STEM_REGION_SEC,
        ): Pair<Double, Double> {
            val maxEnd = if (trackDurationSec.isFinite() && trackDurationSec > 0.0) trackDurationSec else Double.POSITIVE_INFINITY
            val baseFrom = coreFrom.coerceIn(0.0, maxEnd)
            val baseTo = coreTo.coerceIn(baseFrom, maxEnd)
            val coreSpan = (baseTo - baseFrom).coerceAtLeast(0.0)
            if (coreSpan >= maxRegionSec) {
                return baseFrom to baseTo
            }
            val extraBudget = (maxRegionSec - coreSpan).coerceAtLeast(0.0)
            val eachSidePad = minOf(padSec.coerceAtLeast(0.0), extraBudget / 2.0)
            var from = (baseFrom - eachSidePad).coerceAtLeast(0.0)
            var to = minOf(maxEnd, baseTo + eachSidePad)
            val usedPad = (baseFrom - from) + (to - baseTo)
            val remainingPad = minOf(2.0 * padSec.coerceAtLeast(0.0), extraBudget) - usedPad
            if (remainingPad > 1e-6) {
                if (from <= 1e-6 && to < maxEnd) {
                    to = minOf(maxEnd, to + remainingPad)
                } else if (to >= maxEnd - 1e-6 && from > 0.0) {
                    from = (from - remainingPad).coerceAtLeast(0.0)
                }
            }
            return from to to
        }
    }
}
