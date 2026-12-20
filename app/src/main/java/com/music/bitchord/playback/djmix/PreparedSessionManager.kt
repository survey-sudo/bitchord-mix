package com.music.bitchord.playback.djmix

import android.util.Log
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.playback.djmix.prep.CanonicalResourceCache
import com.music.bitchord.playback.djmix.prep.PreparedPerformanceStamp
import com.music.bitchord.playback.djmix.prep.performanceStamp
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.AcousticProbeProvider
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.MusicalEventAlignment
import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.loopmix.LoopQualification
import com.music.bitchord.playback.smart.choreo.ChoreoRendererBridge
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.PlaybackChoreoPreparation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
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
    /** Serializes publication and commit/consume on the playback controller. */
    val publicationDispatcher: CoroutineDispatcher get() = Dispatchers.Unconfined
    fun isReleased(): Boolean
    fun currentGeneration(): Long
    fun awaitPrepThermalBudget(gen: Long): Boolean = true
    fun nowMs(): Long
    fun mixExecutor(): MixExecutor?
    fun inLevel(outId: String, inId: String): Float
    fun highQuality(): Boolean
    fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair)
    /** Publish the exact verified script/geometry to the archival owner after the state CAS succeeds. */
    fun onSessionPublished(pair: PreparedPair) {}
    fun positionMs(): Long = 0L
    fun telemetryEvent(name: String, fields: Map<String, Any?>) {}
    /** Already-ranked alternatives; the manager still checks exact PCM coverage and lead. */
    fun recoveryCandidates(pair: PreparedPair): List<TransitionPlanV1> = emptyList()
}

/**
 * Owns off-thread `LoopMixSession` construction, single-winner consumption, and asynchronous
 * cleanup of superseded native sessions for [PairPreparer] (M9 slice P-2).
 */
internal class PreparedSessionManager(
    private val host: PreparedSessionHost,
    /** JVM tests can supply the native ABI without loading Android JNI. */
    private val nativeProbe: AcousticProbeProvider? = null,
    private val resources: CanonicalResourceCache = CanonicalResourceCache(),
) {
    private class BuildWork(
        val pair: PreparedPair,
        val stamp: PreparedPerformanceStamp,
        val lease: CanonicalResourceCache.Lease,
        val noStem: Boolean,
        val tier: RendererTier?,
    ) {
        var future: Future<*>? = null
        var started = false
        @Volatile var cancelled = false
        @Synchronized fun cancel() {
            cancelled = true
            future?.cancel(false) // JNI construction must finish before its lease is released.
            if (!started) lease.close()
        }
    }
    private val builds = mutableSetOf<BuildWork>()

    fun cancelObsoleteBuilds(stamp: PreparedPerformanceStamp? = null) {
        synchronized(builds) {
            builds.filter { stamp == null || it.stamp != stamp }.forEach { it.cancel() }
            builds.removeAll { it.cancelled && !it.started }
        }
    }

    /** Atomically claims and removes the prepared [LoopMixSession] matching the active pair, generation, and plan. */
    fun consumePreparedSession(
        outId: String,
        inId: String,
        expectedGeneration: Long,
        useNoStemVariant: Boolean = false,
        expectedPlanId: String? = null,
    ): LoopMixSession? {
        val state = host.stateFlow
        while (true) {
            val cur = state.value ?: return null
            if (cur.outId != outId || cur.inId != inId || cur.generation != expectedGeneration) return null
            if (expectedPlanId != null && cur.transitionPlanV1?.planId != expectedPlanId) return null
            val session = cur.preparedSession ?: return null
            if (cur.preparedSessionNoStem != useNoStemVariant) return null
            if (state.compareAndSet(cur, cur.copy(preparedSession = null, safeSession = null))) {
                if (cur.safeSession !== session) closeSessionAsync(cur.safeSession)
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
        }
        val session = buildShadowSession(frozen, useNoStemVariant, onRefusal = onRefusal) ?: return null
        while (true) {
            val cur = host.stateFlow.value
            if (host.isReleased() || host.currentGeneration() != frozen.generation ||
                !frozen.performanceStamp().matches(cur) || cur == null || cur.state in COMMITTED_STATES ||
                (frozen.preparedSession != null && cur.preparedSession == null)) {
                closeSessionAsync(session)
                return null
            }
            val next = cur.withPreparedSession(session, useNoStemVariant)
            if (host.stateFlow.compareAndSet(cur, next)) {
                host.onSessionPublished(next)
                if (cur.preparedSession !== session && cur.preparedSession !== cur.safeSession) closeSessionAsync(cur.preparedSession)
                return session
            }
        }
    }

    /** Builds a distinct renderer without publishing it or retiring any existing session. */
    fun buildShadowSession(
        frozen: PreparedPair,
        useNoStemVariant: Boolean,
        shouldAbort: () -> Boolean = { false },
        onRejectedPlan: ((TransitionPlanV1) -> Unit)? = null,
        onRefusal: ((String) -> Unit)? = null,
    ): LoopMixSession? {
        if (shouldAbort()) return null
        val verified = verifyNativePair(frozen, useNoStemVariant, shouldAbort = shouldAbort,
            onRejectedPlan = onRejectedPlan, onRefusal = onRefusal) ?: return null
        if (shouldAbort()) return null
        val session = buildUncheckedSession(verified, useNoStemVariant, onRefusal, shouldAbort = shouldAbort) ?: return null
        val plan = verified.transitionPlanV1
        val erbDecks = erbFallbackDecks(plan, verified.outStems, verified.inStems)
        val requiredStems = plan?.requiredStems?.filterNot { it.deck in erbDecks }.orEmpty()
        if (plan?.recipeParams?.get("clubEngine") == 1.0 && !session.attachedRenderStems.containsAll(requiredStems)) {
            closeSessionAsync(session)
            onRefusal?.invoke("ranked_stems_not_attached")
            return null
        }
        session.acousticVerifiedPlan = plan?.copy(attachedStems = session.attachedRenderStems)
        return session
    }

    /** Runs on Lane 0, before any renderer-ready event can be emitted. No envelope fallback. */
    internal fun verifyNativePair(
        frozen: PreparedPair,
        useNoStemVariant: Boolean,
        shouldAbort: () -> Boolean = { false },
        onRejectedPlan: ((TransitionPlanV1) -> Unit)? = null,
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
        // Which branch returned no probe: an empty report alone cannot say why nothing was measured.
        var emptyProbeBranch: String? = null
        val provider = nativeProbe ?: AcousticProbeProvider { _, candidate ->
            emptyProbeBranch = null
            if (shouldAbort()) return@AcousticProbeProvider null.also { emptyProbeBranch = "shouldAbort" }
            val prepared = materializeCandidate(probeBase, candidate, useNoStemVariant, recompile = true)
                ?: return@AcousticProbeProvider null.also { emptyProbeBranch = "materializeCandidate" }
            val session = buildUncheckedSession(prepared, useNoStemVariant, onRefusal, probeOnly = true, shouldAbort = shouldAbort)
                ?: return@AcousticProbeProvider null.also { emptyProbeBranch = "buildUncheckedSession" }
            session.renderer.use { renderer ->
                val frames = candidate.overlapDurationMs * renderer.sampleRate / 1_000
                renderer.renderDetachedAcousticProbe(0, frames)?.copy(finalGeometry = session.canonicalGeometry)
                    ?: null.also { emptyProbeBranch = "renderAcousticProbe_null" }
            }
        }
        val request = PlannerRequest(frozen.generation, out, incoming, djLevel = plan.djLevel,
            mixEnergy = plan.mixEnergy,
            positionMs = host.positionMs().coerceAtLeast(0),
            preferNoStemVariant = useNoStemVariant,
            stemsExpected = !useNoStemVariant && (frozen.outStems != null || frozen.inStems != null || plan.requiredStems.isNotEmpty()),
            acousticProbeProvider = provider)
        val materialized = materializeCandidate(frozen, plan, useNoStemVariant)
        val concrete = materialized?.plan
        val covered = concrete != null && (frozen.outRegion == null || frozen.inRegion == null ||
            LoopMixSession.preparedCoverageRefusal(concrete, frozen.sampleRate, frozen.outRegion, frozen.inRegion,
                frozen.outAnalysis, frozen.inAnalysis, materialized?.straightRateMode, frozen.djLevel) == null)
        if (!covered) {
            onRefusal?.invoke("native_repair_geometry_unavailable")
            return null
        }
        val verifiedRaw = DjmixHeavyJobLock.withRenderLane {
            AcousticMixVerifier.verifyWithRepair(request, plan, provider)
        }
        val verified = noProbeEvidence(verifiedRaw, emptyProbeBranch)
        if (shouldAbort()) return null
        val refusal = NativeSessionAdmission.refusal(verified.acousticVerification) ?:
            MusicalEventAlignment.nonGlideDoubleDropRefusal(request, verified, requireTransient = true)
        if (refusal == null) {
            materializeCandidate(frozen, verified, useNoStemVariant)?.let { return it }
        }
        // Local acoustic repairs keep this plan; a different performance needs the reducer's
        // new floor generation, preserving the exit/cue instead of swapping portfolio entries.
        onRejectedPlan?.invoke(verified)
        onRefusal?.invoke(if (refusal == null) "native_repair_geometry_unavailable" else "native_acoustic_verification:$refusal")
        return null
    }

    /**
     * An empty native probe keeps the planner's report (see [AcousticMixVerifier.verifyWithRepair]); say why it
     * was empty, in the plan and in telemetry, so NO_PROBE is never read as a measured pass.
     */
    private fun noProbeEvidence(plan: TransitionPlanV1, branch: String?): TransitionPlanV1 {
        val report = plan.acousticVerification ?: return plan
        val note = report.probeNote ?: return plan
        val prefix = note.substringBefore(':')
        if (prefix !in setOf("no_probe", "repair_no_probe")) return plan
        val detailed = if (branch != null) "$prefix:$branch" else note
        host.telemetryEvent("mix.probe.null", mapOf(
            "generation" to plan.generation, "planId" to plan.planId, "recipeId" to plan.recipeId,
            "attempt" to prefix, "branch" to detailed.substringAfter(':'), "keptReportSource" to report.source.name,
            "keptReportVerdict" to report.verdict.name,
        ))
        return plan.copy(acousticVerification = report.copy(probeNote = detailed))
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
        fun region(value: LoopRegion?) = value?.let { LoopRegion(channel(it.left), channel(it.right), it.start, it.assetVersion) }
        fun stems(value: StemSet?) = value?.let { StemSet(target, (it.frames / ratio).roundToInt(), it.regionStartSec,
            it.left.mapValues { (_, pcm) -> channel(pcm) }, it.right.mapValues { (_, pcm) -> channel(pcm) },
            it.stemCount, it.confidence, it.residualRatio) }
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
            caps = frozen.v2Prep?.caps ?: 0, preferNoStemVariant = noStem, mixEnergy = fixed.mixEnergy)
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
        shouldAbort: () -> Boolean = { false },
    ): LoopMixSession? {
        val plan = frozen.plan ?: return null.also { onRefusal?.invoke("prepared_plan_missing") }
        val sampleRate = frozen.sampleRate
        if (sampleRate <= 0) return null.also { onRefusal?.invoke("invalid_sample_rate") }
        val inLevel = runCatching { host.inLevel(frozen.outId, frozen.inId) }
            .getOrDefault(1f).takeIf { it.isFinite() && it > 0f } ?: 1f
        val highQuality = runCatching { host.highQuality() }.getOrDefault(true)
        val planId = frozen.transitionPlanV1?.planId.orEmpty()
        val erbDecks = if (useNoStemVariant) emptySet() else
            erbFallbackDecks(frozen.transitionPlanV1, frozen.outStems, frozen.inStems)
        val outStemsForBuild = if (useNoStemVariant || DeckTarget.OUT in erbDecks) null else frozen.outStems
        val inStemsForBuild = if (useNoStemVariant || DeckTarget.IN in erbDecks) null else frozen.inStems
        if (erbDecks.isNotEmpty()) {
            host.telemetryEvent("mix.stems.degraded", mapOf(
                "reason" to "stem_residual_erb_fallback",
                "generation" to frozen.generation,
                "planId" to planId,
                "outId" to frozen.outId,
                "inId" to frozen.inId,
                "decks" to erbDecks.joinToString(",") { it.name },
                "outResidualRatio" to frozen.outStems?.residualRatio,
                "outConfidence" to frozen.outStems?.confidence,
                "inResidualRatio" to frozen.inStems?.residualRatio,
                "inConfidence" to frozen.inStems?.confidence,
            ))
            Log.w(
                "BitChordMix",
                "stem_residual_erb_fallback gen=${frozen.generation} plan=$planId " +
                    "decks=${erbDecks.joinToString(",")} outResidual=${frozen.outStems?.residualRatio} " +
                    "outConfidence=${frozen.outStems?.confidence} inResidual=${frozen.inStems?.residualRatio} " +
                    "inConfidence=${frozen.inStems?.confidence}",
            )
        }
        // 8C: keep degraded stem buffers off the renderer and compile the canonical script from
        // the original quality metadata so RecipeInterpreter drops their lanes and enables the
        // dry ERB vocal unmasker instead. Clean stems keep the historical compile path untouched.
        val fallbackCompilation = if (erbDecks.isNotEmpty() && !useNoStemVariant &&
            frozen.outRegion != null && frozen.inRegion != null
        ) runCatching {
            compileErbFallbackScript(
                frozen = frozen,
                sourceOutStems = frozen.outStems,
                sourceInStems = frozen.inStems,
                buildOutStems = outStemsForBuild,
                buildInStems = inStemsForBuild,
                outRegion = frozen.outRegion,
                inRegion = frozen.inRegion,
                sampleRate = sampleRate,
                inLevel = inLevel,
                highQuality = highQuality,
                straightRateMode = frozen.straightRateMode,
            )
        }.getOrNull() else null
        if (erbDecks.isNotEmpty() && fallbackCompilation == null && !useNoStemVariant) {
            host.telemetryEvent("mix.stems.degraded", mapOf(
                "reason" to "stem_residual_erb_fallback_compile_unavailable",
                "generation" to frozen.generation,
                "planId" to planId,
                "decks" to erbDecks.joinToString(",") { it.name },
            ))
        }
        val preparedCanonicalScript = fallbackCompilation?.first
            ?: if (erbDecks.isEmpty()) {
                if (useNoStemVariant) frozen.canonicalNoStemScript else frozen.canonicalScript
            } else null
        val preparedCanonicalGeometry = fallbackCompilation?.second
            ?: if (erbDecks.isEmpty()) frozen.renderGeometry else null
        val preparedForStraight = if (erbDecks.isEmpty()) frozen else frozen.copy(
            outStems = outStemsForBuild,
            inStems = inStemsForBuild,
            canonicalScript = preparedCanonicalScript,
            renderGeometry = preparedCanonicalGeometry,
        )
        val capturePlayerEpoch = if (probeOnly) null else host.mixExecutor()?.capturePreparationEpoch()
        val captureEnabled = capturePlayerEpoch != null
        var refusal: String? = null
        val lockWaitStartedMs = host.nowMs()
        // Lane 0 holds the reserved render permit only. A Lane 2 SCNet job on the shared
        // budget must not delay Tier-0 assembly. The decoded LoopRegion buffers on [frozen]
        // are passed through by reference, so a later Tier-1 build does not copy PCM.
        val session = DjmixHeavyJobLock.withRenderLane {
            if (shouldAbort()) return@withRenderLane null
            val lockWaitMs = (host.nowMs() - lockWaitStartedMs).coerceAtLeast(0L)
            if (lockWaitMs > 500L) {
                Log.w("BitChordMix", "renderer lane waited ${lockWaitMs}ms gen=${frozen.generation} plan=$planId")
            }
            if (frozen.straightRateMode != null) {
                LoopMixSession.buildStraight(
                    prepared = preparedForStraight,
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
                    preparedOutStems = outStemsForBuild,
                    preparedInStems = inStemsForBuild,
                    preparedScript = frozen.script,
                    preparedCanonicalScript = preparedCanonicalScript,
                    preparedCanonicalGeometry = preparedCanonicalGeometry,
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
        if (shouldAbort()) {
            closeSessionAsync(session)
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
        if (host.isReleased() || host.currentGeneration() != targetGeneration) return
        val pair = host.stateFlow.value?.takeIf {
            it.generation == targetGeneration && it.transitionPlanV1?.planId == planId
        } ?: return
        val stamp = pair.performanceStamp()
        val lease = resources.lease(pair) ?: run {
            refuseLive(stamp, "renderer_resources_not_ready", tier)
            return
        }
        // Capture the complete non-null resource snapshot before crossing the async boundary.
        val frozen = pair.copy(outRegion = lease.outPcm, inRegion = lease.inPcm,
            outStems = lease.outStems, inStems = lease.inStems)
        val work = BuildWork(frozen, stamp, lease, useNoStemVariant, tier)
        synchronized(builds) {
            if (builds.any { !it.cancelled && it.stamp == stamp && it.noStem == useNoStemVariant && it.tier == tier }) {
                lease.close()
                return
            }
            builds.add(work)
        }
        val submitted = runCatching {
            DjmixHeavyJobLock.submitRender {
                // The build body runs asynchronously: an exception here escapes `execute`'s
                // submission try/catch entirely and would otherwise silently strand the machine in
                // PREPARING. Contain it at the actual runnable boundary and report it truthfully.
                try {
                    synchronized(work) {
                        if (work.cancelled) return@submitRender
                        work.started = true
                    }
                    if (!isCurrent(work.stamp)) return@submitRender
                    prepareRendererBody(work)
                } catch (cancelled: CancellationException) {
                    // Obsolete/cancelled work: never report it as a current renderer failure.
                    throw cancelled
                } catch (error: Throwable) {
                    if (!work.cancelled) refuseLive(stamp, "renderer_prepare_threw:${error.message ?: error::class.java.simpleName}", tier)
                } finally {
                    lease.close()
                    synchronized(builds) { builds.remove(work) }
                }
            }
        }
        synchronized(work) {
            work.future = submitted.getOrNull()
            if (work.cancelled) work.future?.cancel(false)
        }
        val rejection = submitted.exceptionOrNull() ?: return
        synchronized(builds) { builds.remove(work) }
        lease.close()
        if (rejection is CancellationException) return
        refuseLive(stamp, "executor_rejected:${rejection.message ?: rejection::class.java.simpleName}", tier)
    }

    private fun prepareRendererBody(
        work: BuildWork,
    ) {
        val stamp = work.stamp
        val planId = stamp.planId ?: return
        val targetGeneration = stamp.generation
        val useNoStemVariant = work.noStem
        val requestedTier = work.tier
        fun refuse(reason: String) { if (!work.cancelled) refuseLive(stamp, reason, requestedTier) }
        if (!host.awaitPrepThermalBudget(targetGeneration)) {
            refuse("thermal_budget_refused")
            return
        }
        if (work.cancelled || !isCurrent(stamp)) return
        val cur = work.pair
        if (cur.plan == null) {
            refuse("prepared_plan_missing")
            return
        }
        // The live pair stays dry until acceptance. Its straight-build flag must not override the
        // explicit hero request; compile the cache hero against the newly attached stem handles.
        var pair = if (requestedTier == RendererTier.HERO_TIER1) cur.copy(
            useNoStemVariant = false,
            canonicalScript = cur.canonicalScript.takeUnless { cur.cachedHeroInputs },
        ) else cur
        if (cur.script == null && cur.canonicalNoStemScript == null && useNoStemVariant) {
            val v2 = cur.v2Prep
            if (cur.transitionPlanV1 != null) {
                val recipe = cur.frozenRecipe
                if (recipe == null || recipe.id != cur.transitionPlanV1.recipeId) {
                    refuse("frozen_recipe_identity_mismatch")
                    return
                }
                if (cur.canonicalScript != null && cur.renderGeometry != null) {
                    when (val outcome = ChoreoSessionGlue.compileSameRecipeNoStem(
                        recipe, cur.transitionPlanV1, cur.renderGeometry, cur.canonicalScript,
                        v2?.let { FxCapability.fromMask(it.caps) } ?: FxCapability.entries.toSet(),
                    )) {
                        is MixOutcome.Ok -> pair = cur.copy(
                            canonicalNoStemScript = outcome.value,
                            useNoStemVariant = useNoStemVariant,
                        )
                        is MixOutcome.Refused -> {
                            refuse("canonical_no_stem_${outcome.detail}")
                            return
                        }
                        is MixOutcome.Failed -> {
                            refuse("canonical_no_stem_${outcome.message}")
                            return
                        }
                    }
                }
            }
        }

        if (pair.script == null && pair.canonicalScript == null && pair.canonicalNoStemScript == null &&
            !(pair.transitionPlanV1 != null && pair.frozenRecipe?.id == pair.transitionPlanV1.recipeId)) {
            refuse("no_script_for_renderer")
            return
        }
        if (!LoopMixRenderer.available) {
            // Without native JNI, live MixExecutor enters Failed -> classic fallback;
            // standalone PairPreparer keeps PREPARED cleanly for JVM unit tests (no executor).
            refuse("renderer_unavailable")
            return
        }
        if (!host.awaitPrepThermalBudget(targetGeneration)) {
            refuse("thermal_budget_refused")
            return
        }
        noteBuildStarted(stamp)
        val buildStarted = host.nowMs()
        var refusalReason: String? = null
        var rejectedPlan: TransitionPlanV1? = null
        var usedNoStem = useNoStemVariant
        val shouldAbort = { work.cancelled || !isCurrent(stamp) }
        var session = buildShadowSession(pair, useNoStemVariant = usedNoStem,
            onRefusal = { refusalReason = it }, onRejectedPlan = { rejectedPlan = it }, shouldAbort = shouldAbort)
        val liveDry = host.stateFlow.value?.preparedSession?.takeIf { host.stateFlow.value?.preparedSessionNoStem == true }
        if (session == null && !usedNoStem && liveDry == null && pair.transitionPlanV1?.hasNoStemVariant == true &&
            host.nowMs() - buildStarted < MixMachineConfig.DEFAULT.rendererBuildComputeCapMs - 1_000L) {
            if (!host.awaitPrepThermalBudget(targetGeneration)) {
                refuse("thermal_budget_refused")
                return
            }
            usedNoStem = true
            refusalReason = null
            session = buildShadowSession(pair, useNoStemVariant = true,
                onRefusal = { refusalReason = it }, onRejectedPlan = { rejectedPlan = it }, shouldAbort = shouldAbort)
        }
        if (work.cancelled || !isCurrent(stamp)) {
            closeSessionAsync(session)
            return
        }
        if (session == null) {
            if (!work.cancelled) refuseLive(stamp, refusalReason ?: "renderer_prepare_failed", requestedTier, rejectedPlan)
            return
        }
        usedNoStem = usedNoStem || session.canonicalNoStemVariant
        val buildMs = (host.nowMs() - buildStarted).coerceAtLeast(0L)
        val tier = requestedTier ?: when {
            usedNoStem && pair.transitionPlanV1?.requiredStems?.isNotEmpty() == true &&
                pair.outStems == null && pair.inStems == null -> RendererTier.SAFE_TIER0
            !usedNoStem && liveDry != null -> RendererTier.HERO_TIER1
            else -> null
        }
        if (tier == RendererTier.HERO_TIER1 && (usedNoStem ||
                (pair.cachedHeroInputs && pair.transitionPlanV1?.requiredStems?.all { requirement ->
                    session.canonicalScript?.stems?.any { it.deck == requirement.deck && it.stem == requirement.stem } == true
                } != true))
        ) {
            closeSessionAsync(session)
            refuse("optional_stem_variant_unavailable")
            return
        }
        val published = AtomicBoolean(false)
        host.scope.launch(host.publicationDispatcher) {
            publishCompletedBuild(work, pair, session, usedNoStem, tier, buildMs, published)
        }.invokeOnCompletion { if (!published.get()) closeSessionAsync(session) }
    }

    private fun publishCompletedBuild(
        work: BuildWork,
        pair: PreparedPair,
        session: LoopMixSession,
        usedNoStem: Boolean,
        tier: RendererTier?,
        buildMs: Long,
        published: AtomicBoolean,
    ) {
        val stamp = work.stamp
        while (true) {
            val s = host.stateFlow.value
            if (work.cancelled || !isCurrent(stamp) || s == null || s.state in COMMITTED_STATES ||
                (tier == RendererTier.HERO_TIER1 && !mayUpgrade(stamp)) ||
                (pair.preparedSession != null && s.preparedSession == null)) {
                closeSessionAsync(session)
                return
            }
            // A late dry result may never downgrade a successful stem performance.
            if (usedNoStem && s.preparedSession != null && !s.preparedSessionNoStem) {
                closeSessionAsync(session)
                return
            }
            val next = s.withPreparedSession(session, usedNoStem).copy(
                state = if (s.state.ordinal < PrepState.PREPARED.ordinal) PrepState.PREPARED else s.state,
                useNoStemVariant = usedNoStem,
                safeSession = if (usedNoStem) session else s.safeSession ?: s.preparedSession?.takeIf { s.preparedSessionNoStem },
                rendererTier = tier ?: s.rendererTier,
                timings = s.timings.copy(
                    buildMs = buildMs,
                    move = if (session.canonicalScript != null) session.choreoMove else s.timings.move,
                    fxCount = if (session.canonicalScript != null) session.choreoFxCount else s.timings.fxCount,
                    stems = if (session.canonicalScript != null) session.choreoStemsUsed else s.timings.stems,
                ),
            )
            val execution = host.mixExecutor()
            val event = MixEvent.RendererPrepared(requireNotNull(stamp.planId), stamp.generation, usedNoStem, tier,
                verifiedPlan = session.acousticVerifiedPlan, variantRevision = stamp.variantRevision)
            if (tier == RendererTier.HERO_TIER1 && execution != null) {
                if (!execution.publishHeroRendererIfAccepted(event, host.positionMs()) {
                        !work.cancelled && isCurrent(stamp) && host.stateFlow.compareAndSet(s, next)
                    }) {
                    if (host.stateFlow.value !== s && !work.cancelled && isCurrent(stamp)) continue
                    closeSessionAsync(session)
                    return
                }
            } else if (execution != null) {
                if (!execution.publishRendererIfAccepted(event) {
                        !work.cancelled && isCurrent(stamp) && host.stateFlow.compareAndSet(s, next)
                    }) {
                    if (host.stateFlow.value !== s && !work.cancelled && isCurrent(stamp)) continue
                    closeSessionAsync(session)
                    return
                }
            } else if (!host.stateFlow.compareAndSet(s, next)) continue
            published.set(true)
            host.onSessionPublished(next)
            if (s.preparedSession !== next.safeSession && s.preparedSession !== session) closeSessionAsync(s.preparedSession)
            return
        }
    }

    /** Live-generation failures wake [com.music.bitchord.djmix.core.machine.MixMachine] immediately. Stale or released work stays silent. */
    private fun refuseLive(stamp: PreparedPerformanceStamp, reason: String, tier: RendererTier? = null,
        rejectedPlan: TransitionPlanV1? = null) {
        if (!isCurrent(stamp)) return
        Log.w("BitChordMix", "renderer build refused stamp=$stamp reason=$reason")
        host.mixExecutor()?.dispatch(MixEvent.RendererBuildRefused(stamp.generation, reason, stamp.planId,
            stamp.variantRevision, tier, rejectedPlan))
    }

    /** Stamps the compute clock only once native assembly is about to run on this thread. */
    private fun noteBuildStarted(stamp: PreparedPerformanceStamp) {
        if (!isCurrent(stamp)) return
        host.mixExecutor()?.dispatch(MixEvent.RendererBuildStarted(stamp.generation, host.nowMs(), stamp.planId, stamp.variantRevision))
    }

    private fun isCurrent(stamp: PreparedPerformanceStamp): Boolean = !host.isReleased() &&
        host.currentGeneration() == stamp.generation && stamp.matches(host.stateFlow.value)

    private fun mayUpgrade(stamp: PreparedPerformanceStamp): Boolean {
        val machine = host.mixExecutor()?.currentState() ?: return true
        return machine is MixState.Ready && machine.generation == stamp.generation &&
            machine.plan.planId == stamp.planId && machine.variantRevision == stamp.variantRevision && machine.heroUpgradeOpen
    }

    /** Closes any stale prepared session owned by a prior generation. */
    fun closeSupersededSession(pair: PreparedPair?, newGen: Long) {
        if (pair != null && pair.generation != newGen) {
            cancelObsoleteBuilds()
            retirePreparedPair(pair)
        }
    }

    fun retirePreparedPair(pair: PreparedPair?) {
        closeSessionAsync(pair?.preparedSession)
        if (pair?.safeSession !== pair?.preparedSession) closeSessionAsync(pair?.safeSession)
    }

    /** No cancelled-player-scope dependency: native destruction already runs on its retirement worker. */
    fun closeSessionAsync(session: LoopMixSession?) {
        session?.closeIfStillPrepared()
    }

    private companion object {
        val COMMITTED_STATES = setOf(PrepState.BUILDING, PrepState.ARMED, PrepState.RUNNING, PrepState.DONE)
    }
}

/**
 * 8C: decks whose stems are too degraded or low-confidence to attach. Stem-dependent moves keep
 * their stems (a dry rendition is a different move); every other move defers to dry audio plus
 * the ERB vocal unmasker.
 */
internal fun erbFallbackDecks(
    plan: TransitionPlanV1?,
    outStems: StemSet?,
    inStems: StemSet?,
): Set<DeckTarget> {
    val move = plan?.choreography
    if (move?.technique?.isStemDependentMove == true || move?.requiresVocalStem == true) return emptySet()
    return buildSet {
        if (StemWindowPlanner.shouldFallbackStemsToErbUnmasker(outStems)) add(DeckTarget.OUT)
        if (StemWindowPlanner.shouldFallbackStemsToErbUnmasker(inStems)) add(DeckTarget.IN)
    }
}

/** 8C: builds [StemRegionRef]s carrying the source [StemSet]'s confidence and residual ratio. */
internal fun stemRegionRefsWithQuality(
    trackId: String,
    deck: DeckTarget,
    region: LoopRegion,
    stems: StemSet?,
    sampleRate: Int,
): List<StemRegionRef> = StemWindowPlanner.stemRegionRefs(trackId, deck, region, stems, sampleRate)

/**
 * Compiles the canonical script from the original (quality-carrying) stems so RecipeInterpreter
 * drops degraded deck lanes and enables the ERB vocal unmasker. The returned script's stem list
 * is normalized to exactly what `LoopMixSession` rebuilds from the clean [buildOutStems] /
 * [buildInStems], keeping the prepared-script identity check intact.
 */
private fun compileErbFallbackScript(
    frozen: PreparedPair,
    sourceOutStems: StemSet?,
    sourceInStems: StemSet?,
    buildOutStems: StemSet?,
    buildInStems: StemSet?,
    outRegion: LoopRegion,
    inRegion: LoopRegion,
    sampleRate: Int,
    inLevel: Float,
    highQuality: Boolean,
    straightRateMode: StraightRateMode?,
): Pair<TransitionScriptV1, RenderGeometryV1>? {
    val planV1 = frozen.transitionPlanV1 ?: return null
    val recipe = frozen.frozenRecipe ?: return null
    val runtimePlan = frozen.v2Prep?.plan ?: frozen.plan ?: return null
    if (runtimePlan.handoff != null) return null
    val effectiveHoldSec = planV1.recipeParams["incomingHoldSec"] ?: runtimePlan.incomingHoldSec
    val effectivePlan = if (effectiveHoldSec != runtimePlan.incomingHoldSec) {
        runtimePlan.copy(incomingHoldSec = effectiveHoldSec)
    } else runtimePlan
    val clock = LoopMix.Clock(effectivePlan)
    val level = if (planV1.recipeParams["clubEngine"] == 1.0) 1f else
        LoopQualification.regionalIncomingLevel(runtimePlan, outRegion, inRegion, sampleRate, inLevel)
    val outStop = PlaybackChoreoPreparation.outgoingStopAt(effectivePlan, clock)
    val knots = PlaybackChoreoPreparation.knotsFor(
        effectivePlan, clock, sampleRate, frozen.outAnalysis, frozen.inAnalysis,
        straightRateMode, frozen.djLevel,
    )
    val originalGeometry = ChoreoScriptBuilder.canonicalGeometry(
        effectivePlan, clock, knots, outRegion, inRegion, sampleRate, level, highQuality, outStop,
    )
    val geometry = RecipeInterpreter.freezeVc108DeckRates(planV1, originalGeometry, sampleRate)
    val (outRef, inRef) = ChoreoScriptBuilder.canonicalRegionRefs(
        planV1.outTrackId, planV1.inTrackId, outRegion, inRegion, sampleRate, geometry,
    )
    val qualityStems =
        stemRegionRefsWithQuality(planV1.outTrackId, DeckTarget.OUT, outRegion, sourceOutStems, sampleRate) +
            stemRegionRefsWithQuality(planV1.inTrackId, DeckTarget.IN, inRegion, sourceInStems, sampleRate)
    val outcome = RecipeInterpreter.compileFrozen(
        recipe = recipe,
        plan = planV1,
        geometry = geometry,
        outRegion = outRef,
        inRegion = inRef,
        stems = qualityStems,
        useNoStemVariant = false,
        availableCapabilities = FxCapability.fromMask(ChoreoRendererBridge.capabilities()),
    )
    if (outcome !is MixOutcome.Ok) return null
    val rebuiltStems = ChoreoScriptBuilder.canonicalStemRefs(
        planV1.outTrackId, DeckTarget.OUT, outRegion, buildOutStems, sampleRate,
    ) + ChoreoScriptBuilder.canonicalStemRefs(
        planV1.inTrackId, DeckTarget.IN, inRegion, buildInStems, sampleRate,
    )
    return outcome.value.copy(stems = rebuiltStems) to geometry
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
        canonicalNoStemScript = if (useNoStem) {
            session.canonicalScript ?: canonicalNoStemScript
        } else canonicalNoStemScript,
        renderGeometry = session.canonicalGeometry ?: renderGeometry,
        timings = if (session.canonicalScript != null) timings.copy(
            move = session.choreoMove, fxCount = session.choreoFxCount, stems = session.choreoStemsUsed,
        ) else timings,
    )
}
