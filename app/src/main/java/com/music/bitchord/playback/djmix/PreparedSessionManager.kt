package com.music.bitchord.playback.djmix

import android.util.Log
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.AcousticProbeProvider
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ExecutorService
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.StemSet
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Narrow host seam supplying state, executors, and playback preferences to [PreparedSessionManager]
 * without exposing [PairPreparer] internals or controller references.
 */
internal interface PreparedSessionHost {
    val stateFlow: MutableStateFlow<PreparedPair?>
    val scope: CoroutineScope
    val executor: ExecutorService
    fun isReleased(): Boolean
    fun currentGeneration(): Long
    fun awaitPrepThermalBudget(gen: Long): Boolean = true
    fun nowMs(): Long
    fun mixExecutor(): MixExecutor?
    fun inLevel(outId: String, inId: String): Float
    fun highQuality(): Boolean
    fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair)
}

/**
 * Owns off-thread `LoopMixSession` construction, single-winner consumption, and asynchronous
 * cleanup of superseded native sessions for [PairPreparer] (M9 slice P-2).
 */
internal class PreparedSessionManager(
    private val host: PreparedSessionHost,
    /** JVM tests can supply the native ABI without loading Android JNI. */
    private val nativeProbe: AcousticProbeProvider? = null,
) {

    /** Atomically claims and removes the prepared [LoopMixSession] matching the active pair and generation. */
    fun consumePreparedSession(
        outId: String,
        inId: String,
        expectedGeneration: Long,
        useNoStemVariant: Boolean = false,
    ): LoopMixSession? {
        val state = host.stateFlow
        while (true) {
            val cur = state.value ?: return null
            if (cur.outId != outId || cur.inId != inId || cur.generation != expectedGeneration) return null
            val session = cur.preparedSession ?: return null
            if (cur.preparedSessionNoStem != useNoStemVariant) return null
            if (state.compareAndSet(cur, cur.copy(preparedSession = null))) {
                return session.takeIf { it.claimPreparedOwnership() }
            }
        }
    }

    /** Builds `LoopMixSession` + `nativePrepare()` off the main/audio thread during `PREPARING -> READY`. */
    fun prepareRenderer(
        frozen: PreparedPair,
        useNoStemVariant: Boolean = frozen.useNoStemVariant,
        onRefusal: ((String) -> Unit)? = null,
    ): LoopMixSession? {
        if (frozen.plan == null) return null.also { onRefusal?.invoke("prepared_plan_missing") }
        if (frozen.sampleRate <= 0) return null.also { onRefusal?.invoke("invalid_sample_rate") }
        frozen.preparedSession?.let { existing ->
            if (frozen.preparedSessionNoStem == useNoStemVariant) return existing
            closeSessionAsync(existing)
        }
        val session = buildShadowSession(frozen, useNoStemVariant, onRefusal) ?: return null
        host.publishIfCurrent(frozen.generation) { cur ->
            if (cur.outId != frozen.outId || cur.inId != frozen.inId) cur
            else {
                if (cur.preparedSession !== session) closeSessionAsync(cur.preparedSession)
                cur.withPreparedSession(session, useNoStemVariant)
            }
        }
        return session
    }

    /** Builds a distinct renderer without publishing it or retiring any existing session. */
    fun buildShadowSession(
        frozen: PreparedPair,
        useNoStemVariant: Boolean,
        onRefusal: ((String) -> Unit)? = null,
    ): LoopMixSession? {
        val verified = verifyNativePair(frozen, useNoStemVariant, onRefusal) ?: return null
        return buildUncheckedSession(verified, useNoStemVariant, onRefusal)?.also {
            it.acousticVerifiedPlan = verified.transitionPlanV1
        }
    }

    /** Runs on Lane 0, before any renderer-ready event can be emitted. No envelope fallback. */
    internal fun verifyNativePair(
        frozen: PreparedPair,
        useNoStemVariant: Boolean,
        onRefusal: ((String) -> Unit)? = null,
    ): PreparedPair? {
        // Standalone JVM callers keep their historical no-JNI behaviour. Live
        // preparation refuses an unavailable renderer in prepareRendererBody.
        if (!LoopMixRenderer.available && nativeProbe == null) return frozen
        val plan = frozen.transitionPlanV1 ?: return null.also { onRefusal?.invoke("native_probe_plan_missing") }
        val out = frozen.frozenOutAnalysisV3 ?: frozen.outAnalysis?.let {
            toV3ForPlanner(frozen.outId, it, null, frozen.outSongMap, it.duration)
        } ?: return null.also { onRefusal?.invoke("native_probe_out_analysis_missing") }
        val incoming = frozen.frozenInAnalysisV3 ?: frozen.inAnalysis?.let {
            toV3ForPlanner(frozen.inId, it, null, frozen.inSongMap, it.duration)
        } ?: return null.also { onRefusal?.invoke("native_probe_in_analysis_missing") }
        val probeBase by lazy { downsampleForProbe(frozen) }
        val provider = nativeProbe ?: LoopMixRenderer.acousticProbeProvider { _, candidate ->
            val prepared = materializeCandidate(probeBase, candidate, useNoStemVariant, recompile = true)
                ?: return@acousticProbeProvider null
            buildUncheckedSession(prepared, useNoStemVariant, onRefusal, probeOnly = true)?.renderer
        }
        val request = PlannerRequest(frozen.generation, out, incoming, djLevel = plan.djLevel,
            positionMs = (frozen.plannedWindowStartSec * 1000).toLong().coerceAtLeast(0),
            preferNoStemVariant = useNoStemVariant, acousticProbeProvider = provider)
        val verified = DjmixHeavyJobLock.withRenderLane { AcousticMixVerifier.verifyWithRepair(request, plan, provider) }
        val report = verified.acousticVerification
        // vc110: continuous admission. The best-scoring musical candidate is calibrated
        // once (p90 deck trim + gentle ENERGY_GAIN + -1 dBTP rack ceiling inside
        // verifyWithRepair) and then promoted. Advisory gate failures and missing
        // evidence never throw a native session away; only unsafe measured PCM
        // (non-finite samples, clipping above -0.95 dBTP) or a missing probe does.
        NativeSessionAdmission.refusal(report)?.let { refusal ->
            onRefusal?.invoke("native_acoustic_verification:$refusal")
            return null
        }
        return materializeCandidate(frozen, verified, useNoStemVariant)
            ?: null.also { onRefusal?.invoke("native_repair_geometry_unavailable") }
    }

    /** Integrate source sample cells so decimation filters energy above the probe Nyquist. */
    internal fun downsampleForProbe(pair: PreparedPair): PreparedPair {
        val target = 22_050.coerceAtMost(pair.sampleRate)
        if (target == pair.sampleRate) return pair
        val ratio = pair.sampleRate.toDouble() / target
        fun channel(source: FloatArray): FloatArray = FloatArray((source.size / ratio).roundToInt()) { index ->
            val start = index * ratio
            val end = minOf(source.size.toDouble(), start + ratio)
            var sum = 0.0
            for (frame in floor(start).toInt() until kotlin.math.ceil(end).toInt())
                sum += source[frame] * (minOf(end, frame + 1.0) - maxOf(start, frame.toDouble()))
            (sum / (end - start)).toFloat()
        }
        fun region(value: LoopRegion?) = value?.let { LoopRegion(channel(it.left), channel(it.right), it.start) }
        fun stems(value: StemSet?) = value?.let { StemSet(target, (it.frames / ratio).roundToInt(), it.regionStartSec,
            it.left.mapValues { (_, pcm) -> channel(pcm) }, it.right.mapValues { (_, pcm) -> channel(pcm) },
            it.stemCount, it.confidence) }
        return pair.copy(sampleRate = target, outRegion = region(pair.outRegion), inRegion = region(pair.inRegion),
            outStems = stems(pair.outStems), inStems = stems(pair.inStems), canonicalScript = null,
            canonicalNoStemScript = null, renderGeometry = null, preparedSession = null)
    }

    internal fun materializeCandidate(frozen: PreparedPair, candidate: TransitionPlanV1, noStem: Boolean,
        recompile: Boolean = false): PreparedPair? {
        // Retain the preparation identity; repairs alter its frozen execution,
        // never the generation/ownership token used to reject stale callbacks.
        val fixed = candidate.copy(planId = frozen.transitionPlanV1?.planId ?: candidate.planId)
        if (!recompile && fixed.copy(acousticVerification = null) == frozen.transitionPlanV1?.copy(acousticVerification = null))
            return frozen.copy(transitionPlanV1 = fixed)
        val out = frozen.outAnalysis ?: return null
        val incoming = frozen.inAnalysis ?: return null
        val input = PlanInput(PrepTrack(frozen.outId, out.duration), PrepTrack(frozen.inId, incoming.duration),
            out, incoming, frozen.outSongMap, frozen.inSongMap, frozen.sungOut, frozen.sungIn,
            frozen.djLevel, frozen.sampleRate, 0.0, frozen.albumOrder, !noStem,
            caps = frozen.v2Prep?.caps ?: 0, preferNoStemVariant = noStem)
        val concrete = DefaultTransitionPlanSelector().buildConcreteFromPlanV1(fixed, input, out.duration, incoming.duration)
            ?.takeIf { it.plan != null } ?: return null
        return frozen.copy(plan = concrete.plan, phraseScript = concrete.phraseScript, v2Prep = concrete.v2Prep,
            straightRateMode = concrete.straightRateMode, transitionPlanV1 = concrete.transitionPlanV1 ?: fixed,
            frozenRecipe = concrete.frozenRecipe ?: RecipeRegistry.byId(fixed.recipeId),
            canonicalScript = null, canonicalNoStemScript = null, renderGeometry = null,
            preparedSession = null, plannedWindowStartSec = fixed.frozenExitMs / 1000.0,
            plannedWindowEndSec = (fixed.frozenExitMs + fixed.overlapDurationMs) / 1000.0,
            entryCueSec = fixed.frozenEntryMs / 1000.0)
    }

    private fun buildUncheckedSession(
        frozen: PreparedPair,
        useNoStemVariant: Boolean,
        onRefusal: ((String) -> Unit)? = null,
        probeOnly: Boolean = false,
    ): LoopMixSession? {
        val plan = frozen.plan ?: return null.also { onRefusal?.invoke("prepared_plan_missing") }
        val sampleRate = frozen.sampleRate
        if (sampleRate <= 0) return null.also { onRefusal?.invoke("invalid_sample_rate") }
        val inLevel = runCatching { host.inLevel(frozen.outId, frozen.inId) }
            .getOrDefault(1f).takeIf { it.isFinite() && it > 0f } ?: 1f
        val highQuality = runCatching { host.highQuality() }.getOrDefault(true)
        val planId = frozen.transitionPlanV1?.planId.orEmpty()
        val capturePlayerEpoch = if (probeOnly) null else host.mixExecutor()?.capturePreparationEpoch()
        val captureEnabled = capturePlayerEpoch != null
        var refusal: String? = null
        val lockWaitStartedMs = host.nowMs()
        // Lane 0 holds the reserved render permit only. A Lane 2 SCNet job on the shared
        // budget must not delay Tier-0 assembly. The decoded LoopRegion buffers on [frozen]
        // are passed through by reference, so a later Tier-1 build does not copy PCM.
        val session = DjmixHeavyJobLock.withRenderLane {
            val lockWaitMs = (host.nowMs() - lockWaitStartedMs).coerceAtLeast(0L)
            if (lockWaitMs > 500L) {
                Log.w("BitChordMix", "renderer lane waited ${lockWaitMs}ms gen=${frozen.generation} plan=$planId")
            }
            if (frozen.straightRateMode != null) {
                LoopMixSession.buildStraight(
                    prepared = frozen,
                    outId = frozen.outId,
                    inId = frozen.inId,
                    sampleRate = sampleRate,
                    inLevel = inLevel,
                    highQuality = highQuality,
                    onRefusal = { refusal = it },
                    useNoStemVariant = useNoStemVariant,
                    planId = planId,
                    captureEnabled = captureEnabled,
                    capturePlayerEpoch = capturePlayerEpoch,
                )
            } else {
                LoopMixSession.build(
                    plan = plan,
                    outId = frozen.outId,
                    inId = frozen.inId,
                    sampleRate = sampleRate,
                    inLevel = inLevel,
                    highQuality = highQuality,
                    script = frozen.phraseScript,
                    outAnalysis = frozen.outAnalysis,
                    inAnalysis = frozen.inAnalysis,
                    sungOut = frozen.sungOut,
                    sungIn = frozen.sungIn,
                    onRefusal = { refusal = it },
                    outSongMap = frozen.outSongMap,
                    inSongMap = frozen.inSongMap,
                    djLevel = frozen.djLevel,
                    albumOrder = frozen.albumOrder,
                    preparedPrep = frozen.v2Prep,
                    preparedOutStems = if (useNoStemVariant) null else frozen.outStems,
                    preparedInStems = if (useNoStemVariant) null else frozen.inStems,
                    preparedScript = frozen.script,
                    preparedCanonicalScript = if (useNoStemVariant) frozen.canonicalNoStemScript else frozen.canonicalScript,
                    preparedCanonicalGeometry = frozen.renderGeometry,
                    preparedOutRegion = frozen.outRegion,
                    preparedInRegion = frozen.inRegion,
                    preparedOnly = true,
                    preparedSampleRate = sampleRate,
                    straightRateMode = null,
                    preparationGeneration = frozen.generation,
                    useNoStemVariant = useNoStemVariant,
                    planId = planId,
                    preparedGeneration = frozen.generation,
                    preparedPlanId = planId,
                    canonicalPlan = frozen.transitionPlanV1,
                    canonicalRecipe = frozen.frozenRecipe,
                    captureEnabled = captureEnabled,
                    capturePlayerEpoch = capturePlayerEpoch,
                    decode = { _, _, _ -> null },
                )
            }
        }
        if (session == null) {
            onRefusal?.invoke(refusal ?: "session_build_failed")
            return null
        }
        return session
    }

    /** Executes `MixEffect.PrepareRenderer` off-thread on `djmix-prep`. */
    fun prepareRendererOffThread(
        planId: String,
        targetGeneration: Long,
        useNoStemVariant: Boolean,
        tier: RendererTier? = null,
    ) {
        if (host.isReleased()) return
        val submitted = runCatching {
            DjmixHeavyJobLock.submitRender {
                // The build body runs asynchronously: an exception here escapes `execute`'s
                // submission try/catch entirely and would otherwise silently strand the machine in
                // PREPARING. Contain it at the actual runnable boundary and report it truthfully.
                try {
                    prepareRendererBody(planId, targetGeneration, useNoStemVariant, tier)
                } catch (cancelled: CancellationException) {
                    // Obsolete/cancelled work: never report it as a current renderer failure.
                    throw cancelled
                } catch (error: Throwable) {
                    refuseLive(
                        targetGeneration,
                        "renderer_prepare_threw:${error.message ?: error::class.java.simpleName}",
                    )
                }
            }
        }
        val rejection = submitted.exceptionOrNull() ?: return
        if (rejection is CancellationException) return
        refuseLive(
            targetGeneration,
            "executor_rejected:${rejection.message ?: rejection::class.java.simpleName}",
        )
    }

    private fun prepareRendererBody(
        planId: String,
        targetGeneration: Long,
        useNoStemVariant: Boolean,
        requestedTier: RendererTier? = null,
    ) {
        if (!host.awaitPrepThermalBudget(targetGeneration)) {
            refuseLive(targetGeneration, "thermal_budget_refused")
            return
        }
        if (host.isReleased() || host.currentGeneration() != targetGeneration) return
        val cur = host.stateFlow.value
        if (cur == null) {
            refuseLive(targetGeneration, "prepared_session_missing")
            return
        }
        if (cur.generation != targetGeneration) return
        if (cur.plan == null) {
            refuseLive(targetGeneration, "prepared_plan_missing")
            return
        }
        if (cur.v2Prep == null || cur.outRegion == null || cur.inRegion == null) {
            refuseLive(targetGeneration, "pcm_missing")
            return
        }
        var pair = cur
        if (cur.script == null && useNoStemVariant) {
            val v2 = cur.v2Prep
            if (cur.transitionPlanV1 != null) {
                val recipe = cur.frozenRecipe
                if (recipe == null || recipe.id != cur.transitionPlanV1.recipeId) {
                    refuseLive(targetGeneration, "frozen_recipe_identity_mismatch")
                    return
                }
                if (cur.canonicalScript != null && cur.renderGeometry != null) {
                    when (val outcome = ChoreoSessionGlue.compileSameRecipeNoStem(
                        recipe, cur.transitionPlanV1, cur.renderGeometry, cur.canonicalScript,
                        FxCapability.fromMask(v2.caps),
                    )) {
                        is MixOutcome.Ok -> pair = cur.copy(
                            canonicalNoStemScript = outcome.value,
                            useNoStemVariant = useNoStemVariant,
                        )
                        is MixOutcome.Refused -> {
                            refuseLive(targetGeneration, "canonical_no_stem_${outcome.detail}")
                            return
                        }
                        is MixOutcome.Failed -> {
                            refuseLive(targetGeneration, "canonical_no_stem_${outcome.message}")
                            return
                        }
                    }
                }
            }
            if (pair !== cur) host.publishIfCurrent(targetGeneration) { pair }
        }

        if (pair.script == null && pair.canonicalScript == null && pair.canonicalNoStemScript == null &&
            !(pair.transitionPlanV1 != null && pair.frozenRecipe?.id == pair.transitionPlanV1.recipeId)) {
            refuseLive(targetGeneration, "no_script_for_renderer")
            return
        }
        if (!LoopMixRenderer.available) {
            // Without native JNI, live MixExecutor enters Failed -> classic fallback;
            // standalone PairPreparer keeps PREPARED cleanly for JVM unit tests (no executor).
            refuseLive(targetGeneration, "renderer_unavailable")
            return
        }
        if (!host.awaitPrepThermalBudget(targetGeneration)) {
            refuseLive(targetGeneration, "thermal_budget_refused")
            return
        }
        noteBuildStarted(targetGeneration)
        val buildStarted = host.nowMs()
        var refusalReason: String? = null
        var usedNoStem = useNoStemVariant
        var session = prepareRenderer(pair, useNoStemVariant = usedNoStem) { refusalReason = it }
        if (session == null && !usedNoStem && pair.transitionPlanV1?.hasNoStemVariant == true) {
            if (!host.awaitPrepThermalBudget(targetGeneration)) {
                refuseLive(targetGeneration, "thermal_budget_refused")
                return
            }
            usedNoStem = true
            refusalReason = null
            session = prepareRenderer(pair.copy(useNoStemVariant = true), useNoStemVariant = true) { refusalReason = it }
        }
        if (host.isReleased() || host.currentGeneration() != targetGeneration) {
            closeSessionAsync(session)
            return
        }
        if (session == null) {
            refuseLive(targetGeneration, refusalReason ?: "renderer_prepare_failed")
            return
        }
        usedNoStem = usedNoStem || session.canonicalNoStemVariant
        val buildMs = (host.nowMs() - buildStarted).coerceAtLeast(0L)
        val tier = requestedTier ?: when {
            usedNoStem && pair.transitionPlanV1?.requiredStems?.isNotEmpty() == true &&
                pair.outStems == null && pair.inStems == null -> RendererTier.SAFE_TIER0
            !usedNoStem && pair.rendererTier == RendererTier.SAFE_TIER0 -> RendererTier.HERO_TIER1
            else -> null
        }
        host.publishIfCurrent(targetGeneration) { s ->
            val previousSafe = s.safeSession ?: s.preparedSession?.takeIf {
                tier == RendererTier.HERO_TIER1 && s.rendererTier == RendererTier.SAFE_TIER0
            }
            if (tier == RendererTier.HERO_TIER1 && s.preparedSession != null && s.preparedSession !== session &&
                s.rendererTier == RendererTier.SAFE_TIER0
            ) {
                closeSessionAsync(s.preparedSession)
            }
            s.copy(
                state = if (s.state.ordinal < PrepState.PREPARED.ordinal) PrepState.PREPARED else s.state,
                useNoStemVariant = if (tier == RendererTier.HERO_TIER1) false else usedNoStem,
                preparedSession = session,
                preparedSessionNoStem = if (tier == RendererTier.HERO_TIER1) false else usedNoStem,
                safeSession = if (tier == RendererTier.SAFE_TIER0) session else previousSafe,
                rendererTier = tier ?: s.rendererTier,
                canonicalScript = if (usedNoStem) s.canonicalScript else session.canonicalScript ?: s.canonicalScript,
                canonicalNoStemScript = if (session.canonicalNoStemVariant) session.canonicalScript ?: s.canonicalNoStemScript else s.canonicalNoStemScript,
                renderGeometry = session.canonicalGeometry ?: s.renderGeometry,
                timings = s.timings.copy(
                    buildMs = buildMs,
                    move = if (session.canonicalScript != null) session.choreoMove else s.timings.move,
                    fxCount = if (session.canonicalScript != null) session.choreoFxCount else s.timings.fxCount,
                    stems = if (session.canonicalScript != null) session.choreoStemsUsed else s.timings.stems,
                ),
            )
        }
        host.mixExecutor()?.dispatch(MixEvent.RendererPrepared(planId, targetGeneration, usedNoStem, tier,
            verifiedPlan = session.acousticVerifiedPlan))
    }

    /** Live-generation failures wake [com.music.bitchord.djmix.core.machine.MixMachine] immediately. Stale or released work stays silent. */
    private fun refuseLive(generation: Long, reason: String) {
        if (host.isReleased() || host.currentGeneration() != generation) return
        Log.w("BitChordMix", "renderer build refused gen=$generation reason=$reason")
        host.mixExecutor()?.dispatch(MixEvent.RendererBuildRefused(generation, reason))
    }

    /** Stamps the compute clock only once native assembly is about to run on this thread. */
    private fun noteBuildStarted(generation: Long) {
        if (host.isReleased() || host.currentGeneration() != generation) return
        host.mixExecutor()?.dispatch(MixEvent.RendererBuildStarted(generation, host.nowMs()))
    }

    /** Closes any stale prepared session owned by a prior generation. */
    fun closeSupersededSession(pair: PreparedPair?, newGen: Long) {
        val session = pair?.preparedSession ?: return
        if (pair.generation != newGen) closeSessionAsync(session)
    }

    /** No cancelled-player-scope dependency: native destruction already runs on its retirement worker. */
    fun closeSessionAsync(session: LoopMixSession?) {
        session?.closeIfStillPrepared()
    }
}

internal fun PreparedPair.withPreparedSession(session: LoopMixSession, useNoStemVariant: Boolean): PreparedPair {
    val useNoStem = useNoStemVariant || session.canonicalNoStemVariant
    return copy(
        plan = session.plan,
        transitionPlanV1 = session.acousticVerifiedPlan ?: transitionPlanV1,
        frozenRecipe = session.acousticVerifiedPlan?.let { RecipeRegistry.byId(it.recipeId) } ?: frozenRecipe,
        plannedWindowStartSec = session.acousticVerifiedPlan?.frozenExitMs?.div(1000.0) ?: plannedWindowStartSec,
        plannedWindowEndSec = session.acousticVerifiedPlan?.let { (it.frozenExitMs + it.overlapDurationMs) / 1000.0 } ?: plannedWindowEndSec,
        preparedSession = session,
        preparedSessionNoStem = useNoStem,
        canonicalScript = if (useNoStem) canonicalScript else session.canonicalScript ?: canonicalScript,
        canonicalNoStemScript = if (session.canonicalNoStemVariant) {
            session.canonicalScript ?: canonicalNoStemScript
        } else canonicalNoStemScript,
        renderGeometry = session.canonicalGeometry ?: renderGeometry,
        timings = if (session.canonicalScript != null) timings.copy(
            move = session.choreoMove, fxCount = session.choreoFxCount, stems = session.choreoStemsUsed,
        ) else timings,
    )
}
