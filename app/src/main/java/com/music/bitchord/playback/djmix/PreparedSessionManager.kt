package com.music.bitchord.playback.djmix

import android.util.Log
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ExecutorService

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
internal class PreparedSessionManager(private val host: PreparedSessionHost) {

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
        val plan = frozen.plan ?: return null.also { onRefusal?.invoke("prepared_plan_missing") }
        val sampleRate = frozen.sampleRate
        if (sampleRate <= 0) return null.also { onRefusal?.invoke("invalid_sample_rate") }
        val inLevel = runCatching { host.inLevel(frozen.outId, frozen.inId) }
            .getOrDefault(1f).takeIf { it.isFinite() && it > 0f } ?: 1f
        val highQuality = runCatching { host.highQuality() }.getOrDefault(true)
        val planId = frozen.transitionPlanV1?.planId.orEmpty()
        val capturePlayerEpoch = host.mixExecutor()?.capturePreparationEpoch()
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
        host.mixExecutor()?.dispatch(MixEvent.RendererPrepared(planId, targetGeneration, usedNoStem, tier))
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
