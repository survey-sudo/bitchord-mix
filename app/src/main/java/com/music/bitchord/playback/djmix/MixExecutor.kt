package com.music.bitchord.playback.djmix

import android.util.Log
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.ENGINE_VERSION
import com.music.bitchord.djmix.core.contracts.ExecutionPath
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.MixTelemetryV3
import com.music.bitchord.djmix.core.contracts.withFrozenScore
import com.music.bitchord.djmix.core.contracts.MixUiState
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.learning.RapidBrowseFilter
import com.music.bitchord.djmix.core.learning.TasteModel
import com.music.bitchord.djmix.core.learning.TasteSignal
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.djmix.core.machine.MixEffect
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.smart.CommittedExecutionFacts
import com.music.bitchord.playback.smart.CommittedPhase
import com.music.bitchord.playback.smart.LastMixHeard
import com.music.bitchord.playback.smart.attachedStemKinds
import com.music.bitchord.playback.smart.describeCommitted
import com.music.bitchord.playback.smart.plannedStemKinds
import com.music.bitchord.playback.djmix.diagnostics.DiagnosticsBundler
import com.music.bitchord.playback.djmix.diagnostics.DjmixFlags
import com.music.bitchord.playback.djmix.diagnostics.FlagsSnapshot
import com.music.bitchord.playback.djmix.diagnostics.TelemetryV3Writer
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Actual heard native execution receipt captured from `MixTimeline`, `present()`, and `cross()`.
 * Frame coordinates are on the continuous 48 kHz engine clock.
 */
data class EngineMixReceipt(
    val planId: String,
    val generation: Long,
    val outcome: String,
    val safetyNet: Boolean,
    val originFrame: Long,
    val firstInFrame: Long,
    val takeoverFrame: Long,
    val handoverFrame: Long,
    val heardTakeoverFrame: Long? = null,
    val plannedOverlapMs: Long = 0L,
    val actualHeardOverlapMs: Long = computeActualHeardOverlapMs(firstInFrame, handoverFrame),
    /** Active DSP assist for this receipt (four/two-stem, ERB, filter or gapless). */
    val activeDspAssist: String = "",
    /** Active runtime execution provider for the assist, e.g. CPU / CPU+XNNPACK / QNN HTP. */
    val executionProvider: String = "",
) {
    companion object {
        private const val ENGINE_FRAMES_PER_MS = 48L

        fun computeActualHeardOverlapMs(firstInFrame: Long, handoverFrame: Long): Long =
            if (firstInFrame >= 0L && handoverFrame >= firstInFrame) {
                (handoverFrame - firstInFrame) / ENGINE_FRAMES_PER_MS
            } else {
                0L
            }
    }
}

/**
 * Builds the popup's Last mix row from the engine's actual receipt. A fallback or safety-net
 * receipt names the crossfade that was heard, never the move that was only planned.
 */
internal fun lastMixHeardFrom(plan: TransitionPlanV1, receipt: EngineMixReceipt): LastMixHeard {
    val fallback = receipt.outcome == "FALLBACK" || receipt.safetyNet
    val fallbackPlan = plan.recipeId == "FALLBACK_FADE"
    val moveHeard = if (fallback) {
        if (receipt.safetyNet || fallbackPlan) "Safety-net crossfade" else "Fallback crossfade"
    } else if (plan.choreography?.craft != null) {
        plan.recipeName
    } else {
        describeCommitted(
            CommittedExecutionFacts(
                phase = CommittedPhase.HANDING_OVER,
                attachedStemKinds = plan.attachedStemKinds(),
                plannedStemKinds = plan.plannedStemKinds(),
                overlapMs = plan.overlapDurationMs,
                overlapBars = (plan.overlapDurationMs / plan.barDurationMs.coerceAtLeast(1L)).toInt(),
                recipeId = plan.recipeId,
                recipeName = plan.recipeName,
                technique = plan.choreography?.technique,
                bassSwap = plan.choreography?.bassSwap == true,
                djLevel = plan.djLevel,
            ),
        ).honestMoveName.ifBlank { plan.recipeName.ifBlank { "Mix" } }
    }
    val measured = receipt.firstInFrame >= 0L && receipt.handoverFrame >= receipt.firstInFrame
    val durationMs = if (measured) receipt.actualHeardOverlapMs else null
    val plannedMs = receipt.plannedOverlapMs
    val durationMismatch = durationMs != null && plannedMs > 0L && durationMs != plannedMs
    val moveMismatch = fallback && !fallbackPlan
    val mismatchReason = when {
        fallback && fallbackPlan && durationMismatch -> "Safety-net crossfade played"
        fallback && !fallbackPlan && (durationMismatch || moveMismatch) -> "Planned mix fell back to a crossfade"
        else -> null
    }
    return LastMixHeard(
        planId = plan.planId,
        generation = plan.generation,
        moveHeard = moveHeard,
        durationMs = durationMs,
        plannedDurationMs = plannedMs,
        mismatchReason = mismatchReason,
    )
}

/** Detached history payload shared by the Android store adapter and deterministic integration tests. */
data class TerminalTransitionRecord(
    val outId: String, val inId: String, val planId: String, val recipe: String, val level: String,
    val path: String, val timingsJson: String, val outcome: String, val createdAtMs: Long,
)

/**
 * Deck surface [MixExecutor] drives. Implemented in Wave 3C-2 by the
 * `CrossfadeController` / `PairPreparer` wiring; deliberately free of any
 * import of `CrossfadeController` so the executor stays testable and the
 * dependency direction stays executor -> adapter.
 *
 * Implementations must be thread-safe: [MixExecutor] may call these from the
 * playback tick thread (render prep must therefore be offloaded by the
 * implementation itself, see [prepareRendererOffThread]).
 */
interface MixDeckAdapter {
    fun startPrepare(
        pair: PairKey,
        generation: Long,
        djLevel: DjLevel,
        positionMs: Long,
        minExitMs: Long?,
        preferNoStemVariant: Boolean,
        excludedRecipeIds: Set<String>,
    )

    fun cancelPrepare(generation: Long)

    /** Reuses the normal preparation pipeline with an exact frozen floor anchor. */
    fun startFloorPrepare(request: MixEffect.StartPrepare) {
        error("Native floor preparation is not wired on this adapter")
    }

    fun startStemRecovery(request: MixEffect.StartPrepare) = startPrepare(
        request.pair, request.generation, request.djLevel, request.positionMs, request.minExitMs,
        request.preferNoStemVariant, request.excludedRecipeIds,
    )

    fun prepareRendererOffThread(planId: String, generation: Long, useNoStemVariant: Boolean)

    /**
     * Lane 0 build that names a tier. Default keeps adapters that only implement
     * [prepareRendererOffThread] working, including tests.
     */
    fun prepareTieredRenderer(
        planId: String,
        generation: Long,
        useNoStemVariant: Boolean,
        tier: RendererTier?,
    ) {
        prepareRendererOffThread(planId, generation, useNoStemVariant)
    }

    /** Stops Lane 2 without retiring a Tier-0 session that is already armed. */
    fun cancelStemCompute(generation: Long) {}

    fun armTransition(planId: String, generation: Long, atMs: Long, btLatencyOffsetMs: Long)

    fun disarmTransition(planId: String, generation: Long)

    fun startTransition(planId: String, generation: Long)

    fun pauseBothInSync(generation: Long, byUser: Boolean)

    fun resumeBothInSync(generation: Long)

    /** Retires a deck for an interruption or prep cancellation. */
    fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean)

    /** Natural completion may use the renderer's exit-gate handover path. */
    fun retireDeck(
        deck: DeckTarget,
        generation: Long,
        preserveSurvivor: Boolean,
        naturalHandover: Boolean,
    ) = retireDeck(deck, generation, preserveSurvivor)

    fun completeHandover(planId: String, generation: Long)
}

/**
 * App-side executor for the pure [MixMachine] (AE3 Stage 3C).
 *
 * Owns the single mutable [MixState], reduces every [MixEvent] through
 * [MixMachine.reduce] under one lock, executes the returned [MixEffect]s on
 * [deckAdapter] in order, publishes [uiState]/[stateFlow]/
 * [isTransitioningFlow], logs every `Emit` to [AutomixTelemetry], and records
 * terminal DONE/FAILED transitions into [store].
 *
 * AE3 M8 additions (all constructor parameters are optional and default to
 * "off", keeping every existing caller and test source-compatible):
 * `Emit` and terminal DONE/FAILED transitions also land in the rotating
 * [TelemetryV3Writer] JSONL sink; [flagCurrentOrLastMix] writes the owner's
 * "Flag this mix" zip through [DiagnosticsBundler]; and mix outcomes, skips,
 * seeks and explicit thumbs are recorded into the [TasteModel] — always
 * behind the [DjmixFlags] snapshot's learning gate and recipe allow-list, so
 * safe mode / kill switch / disabled-learning states are honored cleanly.
 *
 * The lock is held while effects run: `synchronized` is re-entrant, so an
 * adapter that synchronously dispatches a completion event (e.g. a test
 * double, or a renderer that prepares inline) recurses safely against the
 * already-updated state, and concurrent ticks cannot interleave effects.
 */
class MixExecutor(
    private val deckAdapter: MixDeckAdapter,
    private val config: MixMachineConfig = MixMachineConfig.DEFAULT,
    private val store: DjmixAnalysisStore? = null,
    // ---- AE3 M8: diagnostics, telemetry, taste and flags (null = off) ----------
    private val telemetryWriter: TelemetryV3Writer? = null,
    private val diagnosticsBundler: DiagnosticsBundler? = null,
    private val tasteModel: TasteModel? = null,
    private val flags: DjmixFlags? = null,
    private val flagsProvider: () -> FlagsSnapshot = { flags?.flags?.value ?: FlagsSnapshot.defaults() },
    private val learningPolicyProvider: () -> Boolean = { true },
    private val onTasteStateChanged: ((Map<String, Double>) -> Unit)? = null,
    private val onContextFeedback: ((String, Long, TasteSignal, Long, Long?, Long?, Long) -> Unit)? = null,
    private val tasteEpochProvider: () -> Long = { 0L },
    private val onTasteStateChangedForEpoch: ((Long, Map<String, Double>) -> Unit)? = null,
    private val tasteCallbackDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retainedMixContextProvider: () -> RetainedMixContext? = { null },
    private val recipeProvider: ((String) -> RecipeV2?)? = RecipeRegistry::byId,
    private val onTransitionRecorded: ((ExplicitRatingIdentity) -> Unit)? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    initialGeneration: Long = 0L,
    private val playerEpoch: Long? = null,
    private val callbackAdmission: () -> Boolean = { true },
    private val onGenerationChanged: (Long) -> Unit = {},
    /**
     * Highest mix generation minted anywhere in the process (the continuous engine mints its own while it
     * owns playback). An Idle machine is lifted to it before reducing, so the next pair it opens outranks
     * every engine mix; otherwise retention refuses it as stale and the flag finds no context.
     */
    private val generationFloor: () -> Long = { 0L },
    private val onTerminalEntered: (TransitionPlanV1) -> Unit = {},
    private val onDebugEvent: (String, Long, String) -> Unit = { _, _, _ -> },
    private val transitionRecorder: ((TerminalTransitionRecord) -> Long)? = null,
    private val captureIntentProvider: () -> Boolean = { false },
    private val onCaptureSessionAdmitted: (LoopMixSession) -> Boolean = { false },
    private val onCaptureFreezeRequested: (LoopMixRenderer, String) -> Unit = { _, _ -> },
    private val onCaptureRetirement: (LoopMixRenderer, Long) -> Boolean = { _, _ -> false },
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()

    private var state: MixState = MixState.Idle(generation = initialGeneration)
    private var closed = false
    private var shownCountdown: ShownCountdown? = null
    private var criticalToken: Any? = null
    private var criticalRelease: Job? = null

    internal fun capturePreparationEpoch(): Long? = synchronized(lock) {
        playerEpoch?.takeIf { !closed && callbackAdmission() && captureIntentProvider() }
    }

    internal fun admitCaptureSession(session: LoopMixSession): Boolean = synchronized(lock) {
        !closed && callbackAdmission() && session.captureConfigured && onCaptureSessionAdmitted(session)
    }

    internal fun requestCaptureFreeze(renderer: LoopMixRenderer, reason: String) {
        // Already admitted captures belong to the process, including after this executor closes.
        onCaptureFreezeRequested(renderer, reason)
    }

    internal fun retireCaptureRenderer(renderer: LoopMixRenderer, delayMs: Long = 0L): Boolean =
        onCaptureRetirement(renderer, delayMs)
    private val pendingTerminalWrites = AtomicInteger()
    private val asyncWorkFailures = AtomicLong()

    /** The plan of the last terminal (DONE/FAILED) mix, for [flagCurrentOrLastMix]. */
    private var lastMixPlan: TransitionPlanV1? = null

    /** Bounded in-memory ring of recent app events (JSONL lines) for a flag bundle. */
    private val recentEvents = ArrayDeque<String>()
    private val completedMixes = LinkedHashSet<String>()
    private val heardReceipts = LinkedHashMap<Pair<String, Long>, EngineMixReceipt>()
    private val implicitTasteTracker = ImplicitTasteTracker()
    private val rapidBrowseFilter = RapidBrowseFilter()
    private val workerJob: CompletableJob = SupervisorJob()
    private val tasteScope = CoroutineScope(workerJob + tasteCallbackDispatcher)
    private val tasteChanges = Channel<TastePersistenceSnapshot>(Channel.CONFLATED)
    private val terminalWrites = Channel<TerminalWrite>(TERMINAL_QUEUE_CAPACITY)
    private val telemetryTasks = Channel<() -> Unit>(256)

    private val _uiState = MutableStateFlow(MixMachine.uiStateFor(state, config))
    val uiState: StateFlow<MixUiState> = _uiState.asStateFlow()

    private val _stateFlow = MutableStateFlow(state)
    val stateFlow: StateFlow<MixState> = _stateFlow.asStateFlow()

    /** Invoked synchronously when an Armed/Running/HandingOver mix stops being the live pair (except normal HandoverComplete to Done), with its generation. */
    internal var onArmedMixExited: ((Long) -> Unit)? = null

    private val _isTransitioning = MutableStateFlow(false)
    val isTransitioningFlow: StateFlow<Boolean> = _isTransitioning.asStateFlow()

    init {
        tasteScope.launch {
            for (change in tasteChanges) {
                runCatching { onTasteStateChangedForEpoch?.invoke(change.epoch, change.weights) }
                    .onFailure { recordAsyncFailure("taste_epoch_callback", it) }
                runCatching { onTasteStateChanged?.invoke(change.weights) }
                    .onFailure { recordAsyncFailure("taste_callback", it) }
            }
        }
        tasteScope.launch {
            for (task in telemetryTasks) runCatching { task() }.onFailure { recordAsyncFailure("telemetry_callback", it) }
        }
        tasteScope.launch {
            for (write in terminalWrites) {
                try {
                    recordTerminal(write)
                } catch (error: Exception) {
                    recordAsyncFailure("terminal_history", error)
                } finally { pendingTerminalWrites.decrementAndGet() }
            }
        }
    }

    private fun recordTerminal(write: TerminalWrite) {
        if (transitionRecorder == null && store == null) return
        val record = TerminalTransitionRecord(
            outId = write.pair.outTrackId, inId = write.pair.inTrackId, planId = write.plan.planId,
            recipe = write.plan.recipeId, level = write.djLevel.name, path = write.path,
            timingsJson = buildJsonObject {
                put("frozenExitMs", write.plan.frozenExitMs)
                put("frozenEntryMs", write.plan.frozenEntryMs)
                put("overlapDurationMs", write.plan.overlapDurationMs)
                put("barDurationMs", write.plan.barDurationMs)
                put("generation", write.generation)
                playerEpoch?.let { put("playerEpoch", it) }
                write.receipt?.let { receipt ->
                    put("heardReceipt", buildJsonObject {
                        put("planId", receipt.planId)
                        put("generation", receipt.generation)
                        put("outcome", receipt.outcome)
                        put("safetyNet", receipt.safetyNet)
                        put("originFrame", receipt.originFrame)
                        put("firstInFrame", receipt.firstInFrame)
                        put("takeoverFrame", receipt.takeoverFrame)
                        put("handoverFrame", receipt.handoverFrame)
                        receipt.heardTakeoverFrame?.let { put("heardTakeoverFrame", it) }
                        put("plannedOverlapMs", receipt.plannedOverlapMs)
                        put("actualHeardOverlapMs", receipt.actualHeardOverlapMs)
                        receipt.activeDspAssist.takeIf { it.isNotBlank() }?.let { put("activeDspAssist", it) }
                        receipt.executionProvider.takeIf { it.isNotBlank() }?.let { put("executionProvider", it) }
                    })
                }
            }.toString(),
            outcome = write.outcome, createdAtMs = write.createdAtMs,
        )
        val recordId = transitionRecorder?.invoke(record) ?: store?.recordTransition(
            outId = record.outId, inId = record.inId, planId = record.planId, recipe = record.recipe,
            level = record.level, path = record.path, timingsJson = record.timingsJson,
            outcome = record.outcome, createdAtMs = record.createdAtMs,
        ) ?: -1L
        check(recordId > 0L) { "terminal history write failed" }
        val retained = retainedMixContextProvider()?.takeIf { it.planId == write.plan.planId && it.generation == write.generation }
        onTransitionRecorded?.invoke(ExplicitRatingIdentity(recordId, write.plan.planId, write.generation, write.plan.recipeId, retained?.genreClass))
    }

    /** Returns the recorded heard execution receipt for `(planId, generation)`, if any. */
    fun heardReceiptFor(planId: String, generation: Long): EngineMixReceipt? =
        synchronized(lock) { heardReceipts[planId to generation] }

    /**
     * The continuous engine plays its mixes outside this machine, so none of them reached the history:
     * Settings -> History had no row to rate or flag. Records the mix the engine just handed over through
     * the same writer and rating binding as this machine's own terminal mixes (path ENGINE).
     */
    fun recordEngineMix(plan: TransitionPlanV1, outcome: String = "DONE", receipt: EngineMixReceipt? = null) {
        synchronized(lock) {
            if (closed) return
            if (!completedMixes.add("${plan.planId}:${plan.generation}")) return
            while (completedMixes.size > TERMINAL_DEDUPE_LIMIT) completedMixes.remove(completedMixes.first())
            if (receipt != null) {
                heardReceipts[plan.planId to plan.generation] = receipt
                while (heardReceipts.size > TERMINAL_DEDUPE_LIMIT) heardReceipts.remove(heardReceipts.keys.first())
            }
        }
        val write = TerminalWrite(plan, PairKey(plan.outTrackId, plan.inTrackId), plan.djLevel, plan.generation,
            outcome, "ENGINE", clockMs(), receipt = receipt)
        pendingTerminalWrites.incrementAndGet()
        if (terminalWrites.trySend(write).isFailure) {
            pendingTerminalWrites.decrementAndGet()
            asyncWorkFailures.incrementAndGet()
        }
    }

    /**
     * Native playback owns its own state machine, so its already-classified user signal is bound
     * directly to the exact frozen plan. No recipe-only or reconstructed preference is updated.
     */
    internal fun recordEngineFeedback(
        plan: TransitionPlanV1,
        signal: TasteSignal,
        fromMs: Long? = null,
        toMs: Long? = null,
    ) {
        synchronized(lock) {
            if (closed || !callbackAdmission() || plan.planId.isBlank() || plan.generation < 0L ||
                !tasteSignalAllowed(plan.recipeId)
            ) return
            // §4.2 rapid-browse burst: ≥3 skips in 10 s discounts the negative reward
            // to 0.0. Backward seeks are discounted by the same burst without counting
            // as skips; replays and explicit signals always pass.
            if (signal == TasteSignal.EarlySkipWithin15s) {
                if (rapidBrowseFilter.recordSkip(monotonicClockMs())) return
            } else if (signal == TasteSignal.SeekBackDuringMix) {
                if (rapidBrowseFilter.isSuppressed(monotonicClockMs())) return
            }
            onContextFeedback?.invoke(
                plan.planId, plan.generation, signal, clockMs(), fromMs, toMs, tasteEpochProvider(),
            )
        }
    }

    /**
     * Explicit "Remix / Different Transition" tap (§4.2): a direct −1.0 rejection of
     * the frozen [plan]'s archetype. Never rapid-browse discounted.
     */
    internal fun recordRemixRejection(plan: TransitionPlanV1) {
        synchronized(lock) {
            if (closed || !callbackAdmission() || plan.planId.isBlank() || plan.generation < 0L ||
                !tasteSignalAllowed(plan.recipeId)
            ) return
            onContextFeedback?.invoke(
                plan.planId, plan.generation, TasteSignal.RemixRejected, clockMs(), null, null,
                tasteEpochProvider(),
            )
        }
    }

    private fun recordAsyncFailure(operation: String, error: Throwable) {
        asyncWorkFailures.incrementAndGet()
        AutomixTelemetry.recordFailure(operation, error)
    }

    /** Current machine state (lock-safe). */
    fun currentState(): MixState = synchronized(lock) { state }

    /**
     * Reduces [event], updates all flows, and executes every effect.
     * Returns the new state and the exact effect list the machine produced.
     * Never throws for a misbehaving adapter: a failed effect is logged and
     * the remaining effects still run.
     */
    fun dispatch(event: MixEvent): Pair<MixState, List<MixEffect>> = dispatchWithPublication(event)

    private fun dispatchWithPublication(
        event: MixEvent,
        publish: ((MixState, List<MixEffect>) -> Boolean)? = null,
    ): Pair<MixState, List<MixEffect>> {
        // Android promotion must describe the very session that was probed.
        // JNI-less JVM tests retain their deterministic machine-only adapter.
        if (event is MixEvent.RendererPrepared && LoopMixRenderer.available) {
            // vc110: admission is measured safety only (see NativeSessionAdmission).
            // A missing probe still refuses; advisory gates and missing evidence do not.
            refusalForRejectedPrepared(event)?.let {
                return if (publish == null) dispatch(it) else currentState() to emptyList()
            }
        }
        val changes = ArrayList<TastePersistenceSnapshot>(1)
        val terminalRecords = ArrayList<TerminalWrite>(1)
        val result = synchronized(lock) {
            if (closed || !callbackAdmission()) {
                implicitTasteTracker.invalidate()
                return state to emptyList()
            }
            // Admit no new opportunity while the bounded archival lane is saturated.
            if (event is MixEvent.NextKnown && pendingTerminalWrites.get() >= TERMINAL_QUEUE_CAPACITY) {
                asyncWorkFailures.incrementAndGet()
                return state to emptyList()
            }
            val current = state
            val previous = if (current is MixState.Idle) {
                val floor = generationFloor()
                if (floor > current.generation) current.copy(generation = floor).also { state = it } else current
            } else current
            val timedEvent = if (event is MixEvent.Tick && event.elapsedMs == null) {
                event.copy(elapsedMs = monotonicClockMs())
            } else event
            // A skip names the audible track before reduction/effects can advance the pair.
            recordPostCompletionSkip(previous, event, changes)
            val (next, initialEffects) = MixMachine.reduce(previous, timedEvent, config)
            val policyRefusal = policyRefusal(previous, event)
            // `PrepAbandoned` is already a typed, generation-scoped prep outcome: rewriting it into
            // the generationless `RendererError` would launder a stale refusal into the live pair.
            val launderable = event !is MixEvent.RendererError && event !is MixEvent.PrepAbandoned
            val reduced = if (policyRefusal != null && launderable && next !is MixState.Failed) {
                val error = MixEvent.RendererError(
                    code = FailureKind.RENDERER_PREPARE_ERROR,
                    message = "policy_refused:$policyRefusal",
                )
                val (failed, failureEffects) = MixMachine.reduce(next, error, config)
                failed to failureEffects
            } else next to initialEffects
            val finalNext = reduced.first
            val effects = if (policyRefusal != null && launderable) reduced.second else initialEffects
            // Optional hero inputs/session are made visible only if reduction admits them,
            // and before READY/ARMED effects can observe the host snapshot.
            if (publish != null && !publish(finalNext, effects)) return previous to emptyList()
            state = finalNext
            updateCriticalWindow(previous, event, finalNext)
            onGenerationChanged(finalNext.generation)
            _stateFlow.value = finalNext
            // Recompute rather than trusting only ShowUi payloads: the
            // machine emits ShowUi on most paths but not on every pause/
            // resume/tick path, and uiStateFor is the single source of truth.
            _uiState.value = MixMachine.uiStateFor(finalNext, config)
            _isTransitioning.value = finalNext is MixState.Running || finalNext is MixState.HandingOver
            if (previous is MixState.Armed || previous is MixState.Running || previous is MixState.HandingOver) {
                val samePair = finalNext.generation == previous.generation &&
                    finalNext.plan?.planId == previous.plan?.planId
                val stillLive = samePair &&
                    (finalNext is MixState.Armed || finalNext is MixState.Running || finalNext is MixState.HandingOver)
                // BailFallbackHandler calls markDone (recordCompletedPlan) before HandoverComplete.
                val settledByDone = samePair && previous is MixState.HandingOver &&
                    finalNext is MixState.Done && event is MixEvent.HandoverComplete
                if (!stillLive && !settledByDone) onArmedMixExited?.invoke(previous.generation)
            }

            checkCountdownHonesty(previous, event, effects)

            for (effect in effects) {
                val failed = runCatching { execute(effect) }.exceptionOrNull()
                if (failed != null) {
                    enqueueTelemetry {
                        AutomixTelemetry.event(
                            "mix.executor.effect_failed",
                            mapOf(
                                "engine" to ENGINE_VERSION,
                                "eventType" to "mix.executor.effect_failed",
                                "state" to finalNext.stateKind.name,
                                "generation" to finalNext.generation,
                                "planId" to finalNext.plan?.planId,
                                "effect" to effect::class.simpleName,
                                "detail" to (failed.message ?: failed::class.simpleName),
                            ),
                        )
                    }
                    emitAdapterFailure(effect, failed, finalNext)
                    if (effect is MixEffect.Arm || effect is MixEffect.Start || effect is MixEffect.Handover) {
                        val failedState = state
                        if (failedState !is MixState.Done && failedState !is MixState.Failed) {
                            dispatch(
                                MixEvent.RendererError(
                                    code = FailureKind.RENDERER_PREPARE_ERROR,
                                    message = "adapter_${effect::class.simpleName?.lowercase()}_failed:${failed.message ?: failed::class.simpleName}",
                                ),
                            )
                        }
                        break
                    }
                }
            }

            // Observe after effects; Start is only a request, not proof of a fire.
            runCatching { checkShownCountdown(event, effects) }

            // AE3 M8: recent-event ring for "Flag this mix", implicit taste
            // signals from user events, and terminal records.
            recordDebugEvent(event, state)
            recordUserTasteSignals(previous, event, state, changes)
            recordTerminalIfEntered(previous, event, state, effects, changes, terminalRecords)
            if (policyRefusal != null) emitPolicyRefusal(finalNext, policyRefusal)
            changes.forEach { tasteChanges.trySend(it) }
            terminalRecords.forEach {
                pendingTerminalWrites.incrementAndGet()
                if (terminalWrites.trySend(it).isFailure) {
                    pendingTerminalWrites.decrementAndGet()
                    asyncWorkFailures.incrementAndGet()
                }
            }
            state to effects
        }
        return result
    }

    /**
     * Publishes execution inputs only after the reducer accepts their exact plan/revision.
     * Keep publication under the same monitor as ticks: READY/ARMED can never observe a
     * different candidate between acceptance and publication. Rejected async work is inert.
     */
    internal fun publishPlanIfAccepted(event: MixEvent, publish: () -> Unit): Boolean = synchronized(lock) {
        val plan = when (event) {
            is MixEvent.PlanFrozen -> event.plan
            is MixEvent.PlanUpgradeReady -> event.plan
            else -> error("Only frozen or fully prepared upgrade plans may be published")
        }
        val (_, effects) = dispatch(event)
        val accepted = effects.any {
            it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_PLAN_FROZEN &&
                it.telemetry.planId == plan.planId && it.telemetry.generation == plan.generation
        } && state.generation == plan.generation && state.plan?.planId == plan.planId
        if (accepted) publish()
        accepted
    }

    internal fun canStageCachedHero(ready: MixState.Ready, positionMs: Long): Boolean = synchronized(lock) {
        val live = state as? MixState.Ready ?: return@synchronized false
        live.generation == ready.generation && live.plan == ready.plan && live.variantRevision == ready.variantRevision &&
            MixMachine.canAcceptCachedHero(live, positionMs, config)
    }

    internal fun publishCachedHeroIfAccepted(event: MixEvent.StemsReady, publish: (Long) -> Boolean): Boolean {
        require(event.cacheArrivalPositionMs != null)
        val nextRevision = requireNotNull(event.variantRevision) + 1
        var accepted = false
        dispatchWithPublication(event) { next, effects ->
            accepted = next is MixState.Ready && next.variantRevision == nextRevision && effects.any {
                it is MixEffect.PrepareRenderer && it.tier == RendererTier.HERO_TIER1
            } && publish(next.variantRevision)
            accepted
        }
        return accepted
    }

    internal fun publishRendererIfAccepted(event: MixEvent.RendererPrepared, publish: () -> Boolean): Boolean {
        var accepted = false
        dispatchWithPublication(event) { next, _ ->
            val rendererPrepared = when (next) {
                is MixState.Preparing -> next.rendererPrepared
                is MixState.Moved -> next.rendererPrepared
                is MixState.Ready -> next.rendererPrepared
                is MixState.Armed -> next.rendererPrepared
                is MixState.LastResort -> next.rendererPrepared
                is MixState.Running -> true // clock-only last-resort may fire immediately
                else -> false
            }
            accepted = rendererPrepared && next.generation == event.generation && next.plan?.planId == event.planId &&
                (event.variantRevision == null || next.variantRevision == event.variantRevision) && publish()
            accepted
        }
        return accepted
    }

    internal fun publishHeroRendererIfAccepted(
        event: MixEvent.RendererPrepared,
        positionMs: Long,
        publish: () -> Boolean,
    ): Boolean = synchronized(lock) {
        val ready = state as? MixState.Ready ?: return@synchronized false
        if (!MixMachine.beforeHeroCommit(ready, positionMs, config)) return@synchronized false
        var accepted = false
        dispatchWithPublication(event) { next, effects ->
            accepted = next is MixState.Ready && next.rendererTier == RendererTier.HERO_TIER1 && effects.any {
                it is MixEffect.Emit && it.telemetry.eventType == TelemetryEventType.MIX_READY
            } && publish()
            accepted
        }
        accepted
    }

    /**
     * Rewrites a rejected [MixEvent.RendererPrepared] into its typed refusal.
     * Every revision stamp is forwarded so `MixMachine`'s generation + planId +
     * variantRevision guard can make a stale rejected build inert instead of
     * failing the live pair. Null means the prepared session is admitted.
     */
    internal fun refusalForRejectedPrepared(event: MixEvent.RendererPrepared): MixEvent.RendererBuildRefused? {
        val refusal = NativeSessionAdmission.refusal(event.verifiedPlan?.acousticVerification) ?: return null
        return MixEvent.RendererBuildRefused(
            generation = event.generation,
            reason = "native_acoustic_report_missing_or_failed:$refusal",
            planId = event.planId,
            variantRevision = event.variantRevision,
            tier = event.tier,
        )
    }

    // Dispatch runs on the control lane, never the audio callback.
    private fun updateCriticalWindow(previous: MixState, event: MixEvent, next: MixState) {
        if (event is MixEvent.UserSeek || event is MixEvent.UserSkip || event is MixEvent.QueueEdited ||
            next is MixState.Failed || next is MixState.Idle || next is MixState.Suspended) {
            releaseCriticalWindow()
            return
        }
        if (event is MixEvent.HandoverComplete && previous is MixState.HandingOver && next is MixState.Done) {
            if (criticalToken != null) {
                criticalRelease?.cancel()
                criticalRelease = tasteScope.launch {
                    delay(2_000L)
                    synchronized(lock) { releaseCriticalWindow() }
                }
            }
            return
        }
        val approaching = when (next) {
            is MixState.Ready -> next.isPlaying && next.plan.frozenExitMs - next.lastPositionMs <= 8_000L
            is MixState.Armed -> next.isPlaying && next.armAtMs - next.lastPositionMs <= 8_000L
            else -> false
        }
        if (approaching || next is MixState.Running || next is MixState.HandingOver) {
            criticalRelease?.cancel()
            criticalRelease = null
            val token = criticalToken
            if (token == null || !DjmixHeavyJobLock.audioCriticalWindow.renew(token)) {
                criticalToken = DjmixHeavyJobLock.audioCriticalWindow.enter("mix transition")
            }
        } else if ((previous is MixState.Armed || previous is MixState.Ready) ||
            next is MixState.Armed || next is MixState.Ready) {
            releaseCriticalWindow()
        }
    }

    private fun releaseCriticalWindow() {
        criticalRelease?.cancel()
        criticalRelease = null
        criticalToken?.let { DjmixHeavyJobLock.audioCriticalWindow.exit(it) }
        criticalToken = null
    }

    /** Stops callback work when the epoch owner is disposed. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            releaseCriticalWindow()
            implicitTasteTracker.invalidate()
            tasteChanges.close()
            terminalWrites.close()
            telemetryTasks.close()
            // Completing the parent drains admitted work and then releases every epoch worker.
            workerJob.complete()
        }
    }

    /** Nonblocking lifecycle join for tests/control lanes after [close]. */
    suspend fun awaitClosed() = workerJob.join()

    fun asyncWorkFailureCount(): Long = asyncWorkFailures.get()

    private fun enqueueTelemetry(task: () -> Unit) {
        if (telemetryTasks.trySend(task).isFailure) asyncWorkFailures.incrementAndGet()
    }

    /** Confirms earlier telemetry callbacks have drained; intended for tests and control lanes. */
    fun flushTelemetryAsync(): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        if (telemetryTasks.trySend { done.complete(Unit) }.isFailure) {
            done.completeExceptionally(IllegalStateException("executor closed"))
        }
        return done
    }

    private fun policyRefusal(previous: MixState, event: MixEvent): String? {
        if (event !is MixEvent.PlanFrozen) return null
        if (previous !is MixState.Preparing && previous !is MixState.Moved) return null
        if (event.generation != previous.generation || event.plan.generation != previous.generation ||
            previous.pair?.outTrackId != event.plan.outTrackId || previous.pair?.inTrackId != event.plan.inTrackId
        ) return null
        val snapshot = runCatching { flagsProvider().detached() }
            .getOrElse { FlagsSnapshot(safeMode = true, learningEnabled = false) }
        val candidate = event.plan
        val recipe = runCatching { recipeProvider?.invoke(candidate.recipeId) }.getOrNull()
        val excluded = when (previous) {
            is MixState.Preparing -> previous.excludedRecipeIds
            is MixState.Moved -> previous.excludedRecipeIds
            else -> emptySet()
        }
        return when {
            candidate.recipeId in excluded -> "recipe_excluded:${candidate.recipeId}"
            recipeProvider != null && recipe == null -> "recipe_unavailable:${candidate.recipeId}"
            else -> snapshot.executionRefusal(candidate, recipe)
        }
    }

    private fun emitPolicyRefusal(state: MixState, refusal: String) {
        enqueueTelemetry {
            runCatching {
                telemetryWriter?.emit(
                    eventType = TelemetryEventType.MIX_REFUSED,
                    state = state.stateKind.name,
                    planId = state.plan?.planId,
                    generation = state.generation,
                    outId = state.pair?.outTrackId.orEmpty(),
                    inId = state.pair?.inTrackId.orEmpty(),
                    recipeId = state.plan?.recipeId,
                    reason = RefusalReason.RENDERER_UNAVAILABLE,
                    detail = "policy_refused:$refusal",
                )
            }
        }
        enqueueTelemetry {
            AutomixTelemetry.event("mix.executor.policy_refused", mapOf("reason" to refusal, "planId" to state.plan?.planId, "generation" to state.generation))
        }
    }

    private fun emitAdapterFailure(effect: MixEffect, error: Throwable, state: MixState) {
        val critical = effect is MixEffect.Arm || effect is MixEffect.Start || effect is MixEffect.Handover
        enqueueTelemetry {
            runCatching {
                telemetryWriter?.emit(
                    eventType = if (critical) TelemetryEventType.MIX_FAILED else TelemetryEventType.MIX_REFUSED,
                    state = state.stateKind.name,
                    planId = state.plan?.planId,
                    generation = state.generation,
                    outId = state.pair?.outTrackId.orEmpty(),
                    inId = state.pair?.inTrackId.orEmpty(),
                    recipeId = state.plan?.recipeId,
                    path = if (critical) ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE else null,
                    reason = RefusalReason.RENDERER_UNAVAILABLE,
                    detail = "effect=${effect::class.simpleName} error=${error.message ?: error::class.simpleName}",
                )
            }
        }
    }

    private fun execute(effect: MixEffect) {
        when (effect) {
            is MixEffect.StartPrepare -> if (effect.stemRecoveryFrom != null) deckAdapter.startStemRecovery(effect)
                else if (effect.floorFrom != null) deckAdapter.startFloorPrepare(effect) else deckAdapter.startPrepare(
                pair = effect.pair,
                generation = effect.generation,
                djLevel = effect.djLevel,
                positionMs = effect.positionMs,
                minExitMs = effect.minExitMs,
                preferNoStemVariant = effect.preferNoStemVariant,
                excludedRecipeIds = effect.excludedRecipeIds,
            )
            is MixEffect.CancelPrepare -> deckAdapter.cancelPrepare(effect.generation)
            is MixEffect.CancelStemCompute -> {
                // Scoped to this effect's generation: a late cancel for an older
                // attempt must never stop a newer attempt's stem token.
                DjmixHeavyJobLock.cancelActiveStems(effect.generation)
                deckAdapter.cancelStemCompute(effect.generation)
            }
            is MixEffect.PrepareRenderer -> deckAdapter.prepareTieredRenderer(
                planId = effect.planId,
                generation = effect.generation,
                useNoStemVariant = effect.useNoStemVariant,
                tier = effect.tier,
            )
            is MixEffect.Arm -> deckAdapter.armTransition(
                planId = effect.planId,
                generation = effect.generation,
                atMs = effect.atMs,
                btLatencyOffsetMs = effect.btLatencyOffsetMs,
            )
            is MixEffect.Disarm -> deckAdapter.disarmTransition(effect.planId, effect.generation)
            is MixEffect.Start -> deckAdapter.startTransition(
                planId = effect.planId,
                generation = effect.generation,
            )
            is MixEffect.PauseSync -> deckAdapter.pauseBothInSync(
                generation = effect.generation,
                byUser = effect.byUser,
            )
            is MixEffect.ResumeSync -> deckAdapter.resumeBothInSync(effect.generation)
            is MixEffect.Retire -> deckAdapter.retireDeck(
                deck = effect.deck,
                generation = effect.generation,
                preserveSurvivor = effect.preserveSurvivor,
                naturalHandover = effect.naturalHandover,
            )
            is MixEffect.Handover -> deckAdapter.completeHandover(
                planId = effect.planId,
                generation = effect.generation,
            )
            is MixEffect.ShowUi -> Unit // Already published via uiStateFor above.
            is MixEffect.Emit -> {
                // AE3 M8: the structured record goes to the rotating JSONL sink
                // (and the 5-minute ring a flag bundle ships) in addition to the
                // existing AutomixTelemetry logging. Writer failures must never
                // break effect execution.
                val frozen = listOfNotNull(state.plan, lastMixPlan).firstOrNull {
                    it.planId == effect.telemetry.planId && it.generation == effect.telemetry.generation
                }
                val telemetry = effect.telemetry.withFrozenScore(frozen)
                enqueueTelemetry {
                    runCatching { telemetryWriter?.write(telemetry) }
                    logTelemetry(telemetry)
                }
            }
        }
    }

    private fun logTelemetry(telemetry: MixTelemetryV3) {
        AutomixTelemetry.event(
            telemetry.eventType.wireName,
            mapOf(
                "engine" to ENGINE_VERSION,
                "eventType" to telemetry.eventType.wireName,
                "timestampMs" to telemetry.timestampMs,
                "planId" to telemetry.planId,
                "generation" to telemetry.generation,
                "state" to telemetry.state,
                "outId" to telemetry.outId,
                "inId" to telemetry.inId,
                "djLevel" to telemetry.djLevel?.name,
                "path" to telemetry.path?.name,
                "recipeId" to telemetry.recipeId,
                "countdownBroken" to telemetry.countdownBroken,
                "reason" to telemetry.reason?.name,
                "detail" to telemetry.detail,
            ),
        )
    }

    /**
     * Countdown honesty: a `Start` fired from `Armed` on a [MixEvent.Tick]
     * must land within [MixMachineConfig.countdownToleranceMs] of
     * `armAtMs`. The machine only fires at or after `armAtMs - tolerance`,
     * so a late tick that jumps well past the arm instant is the one way to
     * exceed the window; log it as `mix.countdown.broken` (target: never).
     */
    private fun checkCountdownHonesty(previous: MixState, event: MixEvent, effects: List<MixEffect>) {
        if (event !is MixEvent.Tick) return
        if (previous !is MixState.Armed) return
        if (effects.none { it is MixEffect.Start }) return
        val driftMs = abs(event.positionMs - previous.armAtMs)
        if (driftMs <= config.countdownToleranceMs) return
        enqueueTelemetry {
            AutomixTelemetry.event(
                "mix.countdown.broken",
                mapOf(
                    "engine" to ENGINE_VERSION,
                    "eventType" to "mix.countdown.broken",
                    "planId" to previous.plan.planId,
                    "generation" to previous.generation,
                    "state" to previous.stateKind.name,
                    "countdownBroken" to true,
                    "detail" to "positionMs=${event.positionMs} armAtMs=${previous.armAtMs} driftMs=$driftMs toleranceMs=${config.countdownToleranceMs}",
                ),
            )
        }
    }

    /**
     * Watch the deadline actually advertised in READY/ARMED, including a Start
     * whose adapter never fires. The UI projection clamps its text to >= 1s;
     * shown=0 denotes that advertised deadline expiring, not a synthetic UI edit.
     * Use the existing post-deadline playback ticks, with no timer or recovery.
     */
    private fun checkShownCountdown(event: MixEvent, effects: List<MixEffect>) {
        if (event is MixEvent.UserSeek || event is MixEvent.UserSkip || event is MixEvent.QueueEdited ||
            state is MixState.Idle || state is MixState.Suspended
        ) {
            shownCountdown = null
            return
        }
        val pending = shownCountdown
        if (pending != null && !pending.resolved && state.pair == pending.pair && state.generation == pending.generation) {
            val fire = MixFireObservation.latest(pending.pair)?.takeIf {
                it.sequence > pending.fireSequence &&
                    (it.generation == null || it.generation == pending.generation) &&
                    (it.planId.isNullOrBlank() || it.planId == pending.planId)
            }
            val positionMs = fire?.positionMs ?: (event as? MixEvent.Tick)?.positionMs
            val playingTick = event is MixEvent.Tick && event.isPlaying && !state.userPaused
            // Let this dispatch's Start reach the existing controller fire seam first.
            val overdue = positionMs != null && positionMs - pending.targetMs > COUNTDOWN_FIRE_GRACE_MS
            if (overdue && (fire != null || (playingTick && effects.none { it is MixEffect.Start }))) {
                pending.resolved = true
                Log.i("BitChordMix", "BitChordMix countdown.broken shown=0 state=${state.stateKind.name}")
            }
            if (fire != null) pending.resolved = true
        }
        val ui = _uiState.value
        val targetMs = when (val current = state) {
            is MixState.Ready -> current.plan.frozenExitMs
            is MixState.Armed -> current.armAtMs
            else -> null
        }
        val plan = state.plan
        val pair = state.pair
        if (ui.countdownVisible && ui.countdownSec != null && targetMs != null && plan != null && pair != null) {
            if (pending == null || pending.planId != plan.planId || pending.generation != state.generation || pending.targetMs != targetMs) {
                shownCountdown = ShownCountdown(pair, plan.planId, state.generation, targetMs, MixFireObservation.latest(pair)?.sequence ?: 0L)
            }
        } else if (state !is MixState.Running && state !is MixState.HandingOver) {
            shownCountdown = null
        }
    }

    /**
     * Records DONE/FAILED exactly once per entry into a terminal state.
     *
     * AE3 M8: also remembers the terminal plan for [flagCurrentOrLastMix],
     * writes a terminal `mix.done` / `mix.failed` JSONL record when this
     * dispatch produced no matching `Emit` of its own (paths that did are
     * already covered by the `Emit` routing, so the record is never
     * duplicated), and feeds the outcome into [TasteModel].
     */
    private fun recordTerminalIfEntered(
        previous: MixState,
        event: MixEvent,
        next: MixState,
        effects: List<MixEffect>,
        changes: MutableList<TastePersistenceSnapshot>,
        terminalRecords: MutableList<TerminalWrite>,
    ) {
        val terminal = when (next) {
            is MixState.Done -> "DONE"
            is MixState.Failed -> "FAILED"
            else -> if (previous.plan != null && next.plan == null) "CANCELLED" else null
        } ?: return
        if (previous is MixState.Done || previous is MixState.Failed) return
        val terminalState = if (terminal == "CANCELLED") previous else next
        val plan = terminalState.plan ?: return
        val key = "${plan.planId}:${plan.generation}"
        if (!completedMixes.add(key)) return
        while (completedMixes.size > TERMINAL_DEDUPE_LIMIT) completedMixes.remove(completedMixes.first())
        lastMixPlan = plan
        if (event is MixEvent.HandoverComplete && previous is MixState.HandingOver && next is MixState.Done &&
            previous.generation == next.generation && previous.plan.planId == next.plan.planId
        ) {
            rememberSuccessfulCompletion(next)
        } else {
            implicitTasteTracker.invalidate()
        }
        onTerminalEntered(plan)
        val alreadyEmitted = effects.any { effect ->
            effect is MixEffect.Emit && (
                (terminal == "DONE" && effect.telemetry.eventType == TelemetryEventType.MIX_DONE) ||
                    (terminal == "FAILED" && effect.telemetry.eventType == TelemetryEventType.MIX_FAILED) ||
                    (terminal == "CANCELLED" && effect.telemetry.eventType == TelemetryEventType.MIX_REFUSED)
                )
        }
        val pair = terminalState.pair
        if (!alreadyEmitted) {
            enqueueTelemetry {
                recordTerminalTelemetry(terminalState, terminal)
            }
        }
        if (pair != null) {
            val path = when (next) {
                // A prep-stage refusal is not a renderer fault; only the renderer's own
                // unavailability may be recorded as the classic-renderer fallback path.
                is MixState.Failed -> if (next.reason == RefusalReason.RENDERER_UNAVAILABLE) {
                    "CLASSIC_RENDERER_UNAVAILABLE"
                } else {
                    "PREPARER_FROZEN"
                }
                else -> if (plan.isLastResort) "LAST_RESORT_MUSICAL_EXIT" else "PREPARER_FROZEN"
            }
            terminalRecords += TerminalWrite(plan, pair, terminalState.djLevel, plan.generation, terminal, path, clockMs())
        }
    }

    // ---- AE3 M8: telemetry / taste / "Flag this mix" helpers ---------------------

    /** Effective flag snapshot; code defaults when no flag source is wired. */
    private fun flagsSnapshot(): FlagsSnapshot = runCatching { flagsProvider().detached() }
        .getOrElse { flags?.flags?.value?.detached() ?: FlagsSnapshot(safeMode = true, learningEnabled = false) }

    /**
     * Taste-learning gate: honors the [FlagsSnapshot] cleanly — learning only
     * while `learningEnabled`, and only for recipes the snapshot allows, so
     * safe mode (S1/S5 straight blends only) or a pinned recipe can never be
     * steered by signals the flags disallow. Null taste model = off.
     */
    private fun tasteSignalAllowed(recipeId: String?): Boolean {
        if (recipeId.isNullOrBlank() || tasteModel == null) return false
        val snapshot = flagsSnapshot()
        return snapshot.learningEnabled && runCatching { learningPolicyProvider() }.getOrDefault(false) && snapshot.isRecipeAllowed(recipeId)
    }

    /** Model mutation and detached persistence snapshot share the owner's explicit monitor. */
    private fun applyTasteSignal(signal: TasteSignal, recipeId: String, genreClass: String? = null, changes: MutableList<TastePersistenceSnapshot>) {
        // R8: capture the exact frozen generation; never mutate recipe preferences.
        val plan = state.plan ?: lastMixPlan ?: return
        if (plan.recipeId != recipeId || !tasteSignalAllowed(recipeId)) return
        onContextFeedback?.invoke(plan.planId, plan.generation, signal, clockMs(), null, null, tasteEpochProvider())
    }

    /** Only an admitted clean handover establishes a post-completion skip window. */
    private fun rememberSuccessfulCompletion(next: MixState.Done) {
        val model = tasteModel
        val completed = if (model == null) null else runCatching {
            synchronized(model) {
                val plan = next.plan
                if (closed || !callbackAdmission() || !tasteSignalAllowed(plan.recipeId) ||
                    plan.generation != next.generation || plan.outTrackId != next.pair.outTrackId ||
                    plan.inTrackId != next.pair.inTrackId
                ) return@synchronized null
                ImplicitTasteTracker.CompletedMix(
                    planId = plan.planId, generation = plan.generation, recipeId = plan.recipeId,
                    outTrackId = plan.outTrackId, inTrackId = plan.inTrackId,
                    completedAtMs = monotonicClockMs(), tasteEpoch = tasteEpochProvider(),
                )
            }
        }.getOrNull()
        implicitTasteTracker.recordCompletion(next.generation, completed)
    }

    /** Consume before effects; reset validation and model mutation share the model monitor. */
    private fun recordPostCompletionSkip(previous: MixState, event: MixEvent, changes: MutableList<TastePersistenceSnapshot>) {
        if (!implicitTasteTracker.hasPendingCompletion) return
        val model = tasteModel ?: return
        runCatching {
            synchronized(model) {
                val nowMs = runCatching { monotonicClockMs() }.getOrNull()
                val observation = implicitTasteTracker.observe(
                    state = previous,
                    nowMs = nowMs,
                    tasteEpoch = runCatching { tasteEpochProvider() }.getOrNull(),
                    executorCurrent = !closed && callbackAdmission(),
                    learningAllowed = ::tasteSignalAllowed,
                    userSkip = event is MixEvent.UserSkip,
                ) ?: return@synchronized
                // §4.2 rapid-browse burst discounts post-completion skip negatives to 0.0.
                if (observation.signal == ImplicitTasteTracker.Signal.EARLY_SKIP &&
                    nowMs != null && rapidBrowseFilter.recordSkip(nowMs)
                ) return@synchronized
                val signal = when (observation.signal) {
                    ImplicitTasteTracker.Signal.EARLY_SKIP -> TasteSignal.EarlySkipWithin15s
                    ImplicitTasteTracker.Signal.PLAYED_THROUGH -> TasteSignal.PostMixPlayedThrough
                }
                onContextFeedback?.invoke(observation.mix.planId, observation.mix.generation, signal,
                    clockMs(), null, null, observation.mix.tasteEpoch)
            }
        }.onFailure { implicitTasteTracker.invalidate() }
    }

    /**
     * Terminal `mix.done` / `mix.failed` record for this transition; only
     * called when the machine produced no matching `Emit` itself.
     */
    private fun recordTerminalTelemetry(next: MixState, terminal: String) {
        val writer = telemetryWriter ?: return
        val plan = next.plan
        val pair = next.pair
        val path = when {
            next is MixState.Failed && next.reason == RefusalReason.RENDERER_UNAVAILABLE ->
                ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE
            next is MixState.Failed -> ExecutionPath.PREPARER_FROZEN
            plan?.isLastResort == true -> ExecutionPath.LAST_RESORT_MUSICAL_EXIT
            else -> ExecutionPath.PREPARER_FROZEN
        }
        runCatching {
            writer.emit(
                eventType = when (terminal) {
                    "DONE" -> TelemetryEventType.MIX_DONE
                    "CANCELLED" -> TelemetryEventType.MIX_REFUSED
                    else -> TelemetryEventType.MIX_FAILED
                },
                state = next.stateKind.name,
                planId = plan?.planId,
                generation = next.generation,
                outId = pair?.outTrackId.orEmpty(),
                inId = pair?.inTrackId.orEmpty(),
                djLevel = next.djLevel,
                path = path,
                recipeId = plan?.recipeId,
                reason = (next as? MixState.Failed)?.reason,
                scoreParts = plan?.scoreParts?.toMap(),
                personalization = plan?.personalization,
                detail = when (next) {
                    is MixState.Failed -> next.message.ifBlank { "outcome=failed kind=${next.kind.name}" }
                    else -> "outcome=${terminal.lowercase()}"
                },
            )
        }
    }

    /**
     * A backwards seek while the blend runs is one [TasteSignal.SeekBackDuringMix].
     * Post-completion skips are handled separately before effects advance the pair.
     */
    private fun recordUserTasteSignals(
        previous: MixState,
        event: MixEvent,
        next: MixState,
        changes: MutableList<TastePersistenceSnapshot>,
    ) {
        if (tasteModel == null) return
        val inTransition = previous is MixState.Running || previous is MixState.HandingOver ||
            next is MixState.Running || next is MixState.HandingOver
        val signalPlan = previous.plan ?: next.plan
        val recipeId = signalPlan?.recipeId ?: lastMixPlan?.recipeId ?: return
        when (event) {
            is MixEvent.UserSeek -> run {
                if (!inTransition) return@run
                val positionMs = when (val active = previous) {
                    is MixState.Running -> active.lastPositionMs
                    is MixState.HandingOver -> active.lastPositionMs
                    else -> when (val updated = next) {
                        is MixState.Running -> updated.lastPositionMs
                        is MixState.HandingOver -> updated.lastPositionMs
                        else -> return@run
                    }
                }
                if (event.toMs < positionMs) {
                    if (signalPlan != null && tasteSignalAllowed(signalPlan.recipeId) &&
                        !rapidBrowseFilter.isSuppressed(monotonicClockMs())
                    ) onContextFeedback?.invoke(
                        signalPlan.planId, signalPlan.generation, TasteSignal.SeekBackDuringMix,
                        clockMs(), positionMs, event.toMs, tasteEpochProvider())
                }
            }
            is MixEvent.UserSkip -> run {
                val plan = when (val active = previous) {
                    is MixState.Running -> active.plan.takeIf { active.lastPositionMs >= it.incomingAudibleAtMs() }
                    is MixState.HandingOver -> active.plan
                    else -> null
                } ?: return@run
                if (tasteSignalAllowed(plan.recipeId) && !rapidBrowseFilter.recordSkip(monotonicClockMs()))
                    onContextFeedback?.invoke(
                        plan.planId, plan.generation, TasteSignal.EarlySkipWithin15s,
                        clockMs(), null, null, tasteEpochProvider())
            }
            else -> Unit
        }
    }

    private fun TransitionPlanV1.incomingAudibleAtMs(): Long {
        val approach = (choreography?.approachSeconds ?: 0.0).coerceAtLeast(0.0) * 1_000.0
        val hold = (choreography?.incomingLoopReleaseMixSec ?: recipeParams["incomingHoldSec"] ?: 0.0) * 1_000.0
        return frozenExitMs + maxOf(approach, hold).roundToLong()
    }

    /** One JSONL app-event line into the bounded ring (ticks excluded as noise). */
    private fun recordDebugEvent(event: MixEvent, next: MixState) {
        if (event is MixEvent.Tick) return
        enqueueTelemetry {
            val line = runCatching {
                buildJsonObject {
                    put("ts", clockMs())
                    put("event", event.eventKind.name)
                    put("state", next.stateKind.name)
                    put("generation", next.generation)
                    put("planId", next.plan?.planId)
                    put("outId", next.pair?.outTrackId)
                    put("inId", next.pair?.inTrackId)
                }.toString()
            }.getOrNull() ?: return@enqueueTelemetry
            synchronized(lock) {
                recentEvents.addLast(line)
                while (recentEvents.size > RECENT_EVENT_LIMIT) recentEvents.removeFirst()
            }
            next.plan?.let { onDebugEvent(it.planId, next.generation, line) }
        }
    }

    /**
     * "Flag this mix" (AE3 M8): writes the diagnostics zip for the mix in
     * flight or the last terminal one through [DiagnosticsBundler] and
     * returns it, or null when no bundler is wired / nothing was ever mixed /
     * the bundle could not be written. The caller (M7 owner action) may pass
     * the renderer's [script], the pair's [outAnalysis]/[inAnalysis] and the
     * 40 s [audioCapture]; plan, recent events and the telemetry ring come
     * from this executor and its [TelemetryV3Writer]. Zip I/O happens outside
     * this executor's lock.
     */
    fun flagCurrentOrLastMix(
        script: TransitionScriptV1? = null,
        outAnalysis: TrackAnalysisV3? = null,
        inAnalysis: TrackAnalysisV3? = null,
        audioCapture: File? = null,
    ): File? {
        val bundler = diagnosticsBundler ?: return null
        // Snapshot under the lock; the zip I/O below runs outside it.
        val retained = runCatching { retainedMixContextProvider()?.detached() }.getOrNull()
        val (plan, events) = synchronized(lock) {
            if (retained != null) return@synchronized retained.transitionPlanV1 to (recentEvents.toList() + retained.recentEvents)
            val currentPlan = state.plan ?: lastMixPlan ?: return null
            currentPlan to recentEvents.toList()
        }
        val telemetry = runCatching { telemetryWriter?.recentLines() }.getOrNull() ?: emptyList()
        return runCatching {
            bundler.bundle(
                plan = plan,
                script = script ?: retained?.transitionScript,
                events5min = events,
                telemetry5min = telemetry + retained?.telemetryLines.orEmpty(),
                outAnalysis = outAnalysis ?: retained?.analysisA,
                inAnalysis = inAnalysis ?: retained?.analysisB,
                audioCapture = audioCapture ?: retained?.audioCaptureRef,
                frozenRecipe = retained?.frozenRecipe,
                renderGeometry = retained?.renderGeometry,
                flagsSnapshot = retained?.flagsSnapshot ?: flagsSnapshot(),
                tasteSnapshot = retained?.tasteSnapshot ?: tasteModel?.let { synchronized(it) { it.snapshot() } },
                assetSha256 = retained?.assetSha256.orEmpty(),
                modelSha256 = retained?.modelSha256.orEmpty(),
                retainedContext = retained,
            )
        }.onFailure {
            AutomixTelemetry.event(
                "mix.executor.bundle_failed",
                mapOf(
                    "engine" to ENGINE_VERSION,
                    "eventType" to "mix.executor.bundle_failed",
                    "planId" to plan.planId,
                    "detail" to (it.message ?: it::class.simpleName),
                ),
            )
        }.getOrNull()
    }

    /** Flag action variant that moves zip creation/compression completely off the caller lane. */
    suspend fun flagCurrentOrLastMixAsync(): File? = withContext(Dispatchers.IO) { flagCurrentOrLastMix() }

    /**
     * Records an explicit Inspector thumbs-[thumbsUp] rating (Part B8.1) for
     * [recipeId], or the current / last mix's recipe when null, into the
     * [TasteModel]. A no-op when no taste model is wired or the flags gate
     * disallows learning for the recipe.
     */
    fun recordUserTasteOverride(thumbsUp: Boolean, recipeId: String? = null) {
        val changes = ArrayList<TastePersistenceSnapshot>(1)
        synchronized(lock) {
            if (closed || !callbackAdmission()) return
            val id = recipeId ?: state.plan?.recipeId ?: lastMixPlan?.recipeId ?: return
            applyTasteSignal(if (thumbsUp) TasteSignal.ExplicitThumbsUp else TasteSignal.ExplicitThumbsDown, id, changes = changes)
            changes.forEach { tasteChanges.trySend(it) }
        }
    }

    /** Applies feedback only when the visible UI still names this exact frozen generation. */
    fun recordUserTasteOverride(identity: ExplicitRatingIdentity, thumbsUp: Boolean): Boolean {
        val changes = ArrayList<TastePersistenceSnapshot>(1)
        val accepted = synchronized(lock) {
            if (closed || !callbackAdmission()) return false
            val plan = state.plan ?: lastMixPlan ?: return false
            if (identity.planId != plan.planId || identity.generation != plan.generation || identity.recipeId != plan.recipeId) return false
            applyTasteSignal(
                if (thumbsUp) TasteSignal.ExplicitThumbsUp else TasteSignal.ExplicitThumbsDown,
                identity.recipeId, identity.genreClass, changes,
            )
            changes.forEach { tasteChanges.trySend(it) }
            true
        }
        return accepted && onContextFeedback != null
    }

    private companion object {
        /** Bound on the in-memory app-event ring handed to a diagnostics bundle. */
        const val RECENT_EVENT_LIMIT = 256
        const val TERMINAL_DEDUPE_LIMIT = 512
        const val TERMINAL_QUEUE_CAPACITY = 64
        const val RAPID_BROWSE_WINDOW_MS = RapidBrowseFilter.WINDOW_MS
        const val RAPID_BROWSE_SKIP_COUNT = RapidBrowseFilter.SKIP_COUNT
        // Diagnostic grace only; do not change the machine's countdownToleranceMs.
        const val COUNTDOWN_FIRE_GRACE_MS = 50L
    }

    private data class ShownCountdown(
        val pair: PairKey,
        val planId: String,
        val generation: Long,
        val targetMs: Long,
        val fireSequence: Long,
        var resolved: Boolean = false,
    )

    private data class TastePersistenceSnapshot(val epoch: Long, val weights: Map<String, Double>)
    private data class TerminalWrite(
        val plan: TransitionPlanV1,
        val pair: PairKey,
        val djLevel: DjLevel,
        val generation: Long,
        val outcome: String,
        val path: String,
        val createdAtMs: Long,
        val receipt: EngineMixReceipt? = null,
    )
}

/** Bounded diagnostic-only bridge from the two existing actual-fire markers. */
internal object MixFireObservation {
    data class Fire(val sequence: Long, val positionMs: Long?, val planId: String?, val generation: Long?)
    private val fires = LinkedHashMap<PairKey, Fire>()
    private var sequence = 0L

    @Synchronized
    fun record(pair: PairKey, positionMs: Long?, planId: String?, generation: Long?) {
        fires.remove(pair)
        fires[pair] = Fire(++sequence, positionMs, planId, generation)
        while (fires.size > 64) fires.remove(fires.keys.first())
    }

    @Synchronized
    fun latest(pair: PairKey): Fire? =
        fires[pair] ?: pair.occurrenceToken?.let { fires[pair.copy(occurrenceToken = null)] }
}
