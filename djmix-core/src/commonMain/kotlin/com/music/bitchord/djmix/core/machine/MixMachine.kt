package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.ExecutionPath
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.MixTelemetryV3
import com.music.bitchord.djmix.core.contracts.MixUiState
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.ThermalLevel
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1

/**
 * Pure transition state machine reducer (`(MixState, MixEvent) -> Pair<MixState, List<MixEffect>>`).
 *
 * Holds zero mutable state, performs zero I/O, and reads zero clocks: playback position,
 * thermal status, route latency, and async preparation completions arrive solely as [MixEvent]s.
 */
object MixMachine {
    /** Execution only. The selector still owns every placement including later exits.
     * An armed slot is never withdrawn merely because an upgrade failed.
     *
     * The bottom rung is [CROSSFADE]: a real equal-power fallback crossfade (the native
     * safety-net fade) for pairs with no beat-matched plan — weak grid, late analysis or
     * a too-late exit. [GAPLESS] is reserved for a genuinely continuous album played in
     * order, a single song on repeat, or when no fade has room to run; [EXO_BOUNDARY] is
     * a missing tape. A routine refusal never ends as a hard cut. */
    enum class EngineStep { UPGRADE, FLOOR, LATER_FLOOR, CROSSFADE, GAPLESS, EXO_BOUNDARY }

    fun engineStep(hasTape: Boolean, armed: EngineStep?, failed: EngineStep?): EngineStep = when {
        !hasTape -> EngineStep.EXO_BOUNDARY
        armed != null -> armed
        failed == null -> EngineStep.UPGRADE
        failed == EngineStep.UPGRADE -> EngineStep.FLOOR
        failed == EngineStep.FLOOR -> EngineStep.LATER_FLOOR
        failed == EngineStep.LATER_FLOOR -> EngineStep.CROSSFADE
        failed == EngineStep.CROSSFADE -> EngineStep.CROSSFADE
        else -> EngineStep.GAPLESS
    }

    private const val FULL_UPGRADE_SAFETY_MARGIN_MS = 15_000L

    /** Latest position (exclusive) at which a FULL analysis plan can replace a ready plan. */
    fun fullUpgradeDeadlineMs(
        currentPlan: TransitionPlanV1,
        replacement: TransitionPlanV1,
        config: MixMachineConfig = MixMachineConfig.DEFAULT,
    ): Long = minOf(currentPlan.frozenExitMs, replacement.frozenExitMs) -
        (config.commitLeadMs(replacement.barDurationMs) + FULL_UPGRADE_SAFETY_MARGIN_MS)

    /** Reduces [state] and [event] under [config] into the next [MixState] and ordered [MixEffect] list. */
    fun reduce(
        state: MixState,
        event: MixEvent,
        config: MixMachineConfig = MixMachineConfig.DEFAULT,
    ): Pair<MixState, List<MixEffect>> = when (event) {
        is MixEvent.NextKnown -> onNextKnown(state, event, config)
        is MixEvent.QueueEdited -> onQueueEdited(state, event, config)
        is MixEvent.AnalysisReady -> onAnalysisReady(state, event, config)
        is MixEvent.AnalysisUpgradeAvailable -> onAnalysisUpgradeAvailable(state, event, config)
        is MixEvent.PlanFrozen -> onPlanFrozen(state, event, config)
        is MixEvent.PlanUpgradeReady -> onPlanUpgradeReady(state, event, config)
        is MixEvent.RegionsReady -> onRegionsReady(state, event, config)
        is MixEvent.StemsReady -> onStemsReady(state, event, config)
        is MixEvent.RendererPrepared -> onRendererPrepared(state, event, config)
        is MixEvent.Tick -> onTick(state, event, config)
        is MixEvent.UserSeek -> onUserSeek(state, event, config)
        is MixEvent.UserSkip -> onUserSkip(state, config)
        is MixEvent.UserPause -> onUserPause(state)
        is MixEvent.UserResume -> onUserResume(state, config)
        is MixEvent.AudioFocusLost -> onAudioFocusLost(state, event, config)
        is MixEvent.RouteChanged -> onRouteChanged(state, event)
        is MixEvent.Backgrounded -> onBackgrounded(state, event, config)
        is MixEvent.ThermalChanged -> onThermalChanged(state, event, config)
        is MixEvent.RendererError -> onRendererError(state, event, config)
        is MixEvent.HandoverComplete -> onHandoverComplete(state, config)
        is MixEvent.LevelChanged -> onLevelChanged(state, event, config)
        is MixEvent.RemixRequested -> onRemixRequested(state, config)
        is MixEvent.PrepAbandoned -> onPrepAbandoned(state, event, config)
        is MixEvent.RendererBuildStarted -> onRendererBuildStarted(state, event, config)
        is MixEvent.RendererBuildRefused -> onRendererBuildRefused(state, event, config)
    }

    /** Replays [events] starting from [initial], returning every transition step for diagnostics and tests. */
    fun replay(
        initial: MixState,
        events: List<MixEvent>,
        config: MixMachineConfig = MixMachineConfig.DEFAULT,
    ): List<ReplayStep> {
        val steps = ArrayList<ReplayStep>(events.size)
        var current = initial
        for (i in events.indices) {
            val ev = events[i]
            val (next, effects) = reduce(current, ev, config)
            steps += ReplayStep(i, current, ev, next, effects)
            current = next
        }
        return steps
    }

    /** Projects any [MixState] to its honest [MixUiState]. */
    fun uiStateFor(state: MixState, config: MixMachineConfig = MixMachineConfig.DEFAULT): MixUiState =
        MixUiProjection.uiStateFor(state, config)

    // ---- Shared representation of Preparing / Moved prep fields --------------------------------

    private data class PrepFields(
        val pair: PairKey,
        val generation: Long,
        val djLevel: DjLevel,
        val outAnalysisLevel: AnalysisLevel,
        val inAnalysisLevel: AnalysisLevel,
        val plan: TransitionPlanV1?,
        val regionsReady: Boolean,
        val stemsReady: Boolean,
        val stemsRequired: Int,
        val stemsCompleted: Int,
        val rendererPrepared: Boolean,
        val usingNoStemVariant: Boolean,
        val preferNoStemVariant: Boolean,
        val excludedRecipeIds: Set<String>,
        val lastPositionMs: Long,
        val isPlaying: Boolean,
        val btLatencyMs: Long,
        val thermalLevel: ThermalLevel,
        val backgrounded: Boolean,
        val userPaused: Boolean,
        val focusPaused: Boolean,
        val movedFromExitMs: Long?,
        val movedNewExitMs: Long?,
        val movedAtPositionMs: Long,
        val movedReason: RefusalReason,
        /**
         * First monotonic observation of the planless stage for this generation, or null before
         * any elapsed-bearing tick and when a plan exists. Never refreshed afterwards, so retries
         * and a frozen playhead cannot extend the planless budget.
         */
        val planlessSinceMs: Long? = null,
        /** First monotonic observation of the renderer-eligible stage, or null before then. */
        val rendererSinceMs: Long? = null,
        /**
         * First monotonic observation of this generation's preparation. Bounds the stages that are
         * neither planless nor renderer-eligible, so a far cue or a frozen playhead cannot leave
         * PREPARING unbounded.
         */
        val prepSinceMs: Long? = null,
        val seekInsideArmWindow: Boolean = false,
        /** Native build start. Null until [MixEvent.RendererBuildStarted]. */
        val buildStartMs: Long? = null,
        val variantRevision: Long = 0L,
        val movedReasonText: String? = null,
        val floorFrom: TransitionPlanV1? = null,
        val floorAttempted: Boolean = false,
        val stemRecoveryFrom: TransitionPlanV1? = null,
    ) {
        fun toState(): MixState = if (movedNewExitMs != null && movedFromExitMs != null) {
            MixState.Moved(
                pair, generation, djLevel, movedFromExitMs, movedNewExitMs, movedAtPositionMs, movedReason,
                outAnalysisLevel, inAnalysisLevel, plan, regionsReady, stemsReady, stemsRequired,
                stemsCompleted, rendererPrepared, usingNoStemVariant, preferNoStemVariant, excludedRecipeIds,
                lastPositionMs, isPlaying, btLatencyMs, thermalLevel, backgrounded, userPaused, focusPaused,
                planlessSinceMs = planlessSinceMs, rendererSinceMs = rendererSinceMs, prepSinceMs = prepSinceMs,
                seekInsideArmWindow = seekInsideArmWindow, buildStartMs = buildStartMs,
                variantRevision = variantRevision,
                movedReason = movedReasonText,
                floorFrom = floorFrom,
                floorAttempted = floorAttempted,
            )
        } else {
            MixState.Preparing(
                pair, generation, djLevel, outAnalysisLevel, inAnalysisLevel, plan, regionsReady,
                stemsReady, stemsRequired, stemsCompleted, rendererPrepared, usingNoStemVariant,
                preferNoStemVariant, excludedRecipeIds, lastPositionMs, isPlaying, btLatencyMs,
                thermalLevel, backgrounded, userPaused, focusPaused,
                planlessSinceMs = planlessSinceMs, rendererSinceMs = rendererSinceMs, prepSinceMs = prepSinceMs,
                seekInsideArmWindow = seekInsideArmWindow, buildStartMs = buildStartMs,
                variantRevision = variantRevision,
                floorFrom = floorFrom,
                floorAttempted = floorAttempted,
                stemRecoveryFrom = stemRecoveryFrom,
            )
        }
    }

    private fun asPrep(state: MixState): PrepFields? = when (state) {
        is MixState.Preparing -> PrepFields(
            state.pair, state.generation, state.djLevel, state.outAnalysisLevel, state.inAnalysisLevel,
            state.plan, state.regionsReady, state.stemsReady, state.stemsRequired, state.stemsCompleted,
            state.rendererPrepared, state.usingNoStemVariant, state.preferNoStemVariant, state.excludedRecipeIds,
            state.lastPositionMs, state.isPlaying, state.btLatencyMs, state.thermalLevel, state.backgrounded,
            state.userPaused, state.focusPaused, null, null, 0L, RefusalReason.COMMIT_DEADLINE_MISSED,
            state.planlessSinceMs, state.rendererSinceMs, state.prepSinceMs, state.seekInsideArmWindow,
            state.buildStartMs,
            state.variantRevision,
            null,
            state.floorFrom,
            state.floorAttempted,
            state.stemRecoveryFrom,
        )
        is MixState.Moved -> PrepFields(
            state.pair, state.generation, state.djLevel, state.outAnalysisLevel, state.inAnalysisLevel,
            state.plan, state.regionsReady, state.stemsReady, state.stemsRequired, state.stemsCompleted,
            state.rendererPrepared, state.usingNoStemVariant, state.preferNoStemVariant, state.excludedRecipeIds,
            state.lastPositionMs, state.isPlaying, state.btLatencyMs, state.thermalLevel, state.backgrounded,
            state.userPaused, state.focusPaused, state.fromExitMs, state.newExitMs, state.movedAtPositionMs,
            state.reason, state.planlessSinceMs, state.rendererSinceMs, state.prepSinceMs, state.seekInsideArmWindow,
            state.buildStartMs,
            state.variantRevision,
            state.movedReason,
            state.floorFrom,
            state.floorAttempted,
        )
        else -> null
    }

    // ---- Event handlers ------------------------------------------------------------------------

    private fun onNextKnown(state: MixState, event: MixEvent.NextKnown, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (state is MixState.Running) {
            val lvl = event.djLevel ?: state.pendingNextLevel
            return if (lvl == state.pendingNextLevel) state to emptyList() else state.copy(pendingNextLevel = lvl) to emptyList()
        }
        if (state is MixState.HandingOver) {
            val lvl = event.djLevel ?: state.pendingNextLevel
            return if (lvl == state.pendingNextLevel) state to emptyList() else state.copy(pendingNextLevel = lvl) to emptyList()
        }
        val effectiveLevel = event.djLevel ?: state.djLevel
        if (!event.isRepeatedMediaOccurrence && state.pair == event.pair && effectiveLevel == state.djLevel && state.stateKind in ACTIVE_PREP_OR_ARMED) {
            return state to emptyList()
        }
        return startPrep(
            previous = state, newPair = event.pair, newLevel = effectiveLevel, positionMs = event.positionMs,
            isPlaying = event.isPlaying, excludedRecipes = emptySet(),
            cancelExisting = state.stateKind in ACTIVE_PREP_OR_ARMED || state is MixState.Failed,
            retireIncoming = needsIncomingRetire(state),
            telemetryType = TelemetryEventType.MIX_PREP_STARTED, config = config,
            resetFloorAttempt = event.isRepeatedMediaOccurrence,
        )
    }

    private fun onQueueEdited(state: MixState, event: MixEvent.QueueEdited, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (state is MixState.Running || state is MixState.HandingOver) return state to emptyList()
        if (state is MixState.Failed && event.nextTrackId == null) {
            val idle = toIdle(state, bumpGeneration = false)
            return idle to listOf(MixEffect.ShowUi(uiStateFor(idle, config)))
        }
        val pair = state.pair ?: return state to emptyList()
        val occurrenceChanged = event.isRepeatedMediaOccurrence ||
            (event.occurrenceToken != null && event.occurrenceToken != pair.occurrenceToken)
        if (state.stateKind !in ACTIVE_PREP_OR_ARMED && state !is MixState.Failed) return state to emptyList()
        if (!occurrenceChanged && event.nextTrackId == pair.inTrackId) return state to emptyList()
        if (event.nextTrackId == null) return cancelToIdle(state, RefusalReason.QUEUE_CHANGED, "Queue cleared", config)
        return startPrep(
            previous = state, newPair = PairKey(pair.outTrackId, event.nextTrackId, event.occurrenceToken ?: pair.occurrenceToken), newLevel = state.djLevel,
            positionMs = event.positionMs, isPlaying = stateIsPlaying(state), excludedRecipes = emptySet(),
            cancelExisting = true, retireIncoming = needsIncomingRetire(state),
            telemetryType = TelemetryEventType.MIX_PREP_STARTED, config = config,
            resetFloorAttempt = occurrenceChanged,
        )
    }

    private fun onAnalysisReady(state: MixState, event: MixEvent.AnalysisReady, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (event.generation != null && event.generation != state.generation) return state to emptyList()
        val p = asPrep(state) ?: return state to emptyList()
        val isOut = event.trackId == p.pair.outTrackId
        val isIn = event.trackId == p.pair.inTrackId
        if (!isOut && !isIn) return state to emptyList()
        // A producer that knows analysis ended unusable passes a refusal reason; that is a
        // terminal preparation outcome, not a level update. Producers that merely report an
        // intermediate unusable level leave the reason null and stay non-terminal.
        if (!event.usable && event.refusalReason != null) {
            return abandonPrep(
                p, event.refusalReason, "analysis_unusable:${event.trackId}", "analysis-unusable",
                config, FailureKind.ANALYSIS_ERROR,
            )
        }
        val next = p.copy(
            outAnalysisLevel = if (isOut && !event.usable) AnalysisLevel.NONE
                else if (isOut && event.level.ordinal > p.outAnalysisLevel.ordinal) event.level else p.outAnalysisLevel,
            inAnalysisLevel = if (isIn && !event.usable) AnalysisLevel.NONE
                else if (isIn && event.level.ordinal > p.inAnalysisLevel.ordinal) event.level else p.inAnalysisLevel,
        ).toState()
        return emitUiIfChanged(state, next, config)
    }

    private fun onAnalysisUpgradeAvailable(
        state: MixState,
        event: MixEvent.AnalysisUpgradeAvailable,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        if (state !is MixState.Failed || state.plan != null || event.generation != state.generation ||
            event.pair != state.pair || state.reason !in setOf(
                RefusalReason.CHOREOGRAPHY_UNAVAILABLE, RefusalReason.WAITING_ON_ANALYSIS,
            ) || event.outLevel == AnalysisLevel.NONE || event.inLevel == AnalysisLevel.NONE ||
            event.outLevel.ordinal < state.outAnalysisLevel.ordinal || event.inLevel.ordinal < state.inAnalysisLevel.ordinal ||
            (event.outLevel == state.outAnalysisLevel && event.inLevel == state.inAnalysisLevel) ||
            event.positionMs < 0L || event.barDurationMs <= 0L ||
            event.exitMs - event.positionMs <= config.commitLeadMs(event.barDurationMs) + FULL_UPGRADE_SAFETY_MARGIN_MS
        ) return state to emptyList()

        val (next, effects) = startPrep(
            state, event.pair, state.djLevel, event.positionMs, isPlaying = !state.userPaused,
            excludedRecipes = emptySet(), cancelExisting = false, retireIncoming = false,
            telemetryType = TelemetryEventType.MIX_PREP_STARTED, config = config,
            telemetryDetail = "replanned_on_analysis_upgrade|previousGeneration=${state.generation}|" +
                "out=${state.outAnalysisLevel}->${event.outLevel}|in=${state.inAnalysisLevel}->${event.inLevel}",
        )
        // Seed the admitted evidence before StartPrepare runs, so a second refusal cannot retry it.
        return (next as MixState.Preparing).copy(outAnalysisLevel = event.outLevel, inAnalysisLevel = event.inLevel) to effects
    }

    private fun onPlanFrozen(state: MixState, event: MixEvent.PlanFrozen, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (event.generation != state.generation || event.plan.generation != state.generation) return state to emptyList()
        val pair = state.pair ?: return state to emptyList()
        if (event.plan.outTrackId != pair.outTrackId || event.plan.inTrackId != pair.inTrackId) return state to emptyList()
        if (event.plan.planId == state.plan?.planId && event.variantRevision == state.variantRevision) return state to emptyList()
        val p = asPrep(state) ?: return state to emptyList()
        if (event.plan.isFloor && p.stemRecoveryFrom?.let { anchor ->
                event.plan.frozenExitMs != anchor.frozenExitMs || event.plan.frozenEntryMs != anchor.frozenEntryMs
            } == true) return state to emptyList()
        if (event.plan.isFloor && p.floorAttempted && p.floorFrom == null && p.stemRecoveryFrom == null && p.plan?.isFloor != true) {
            return refusePlan(p.copy(plan = event.plan), RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                "floor_already_attempted", "floor-plan-refused", config)
        }
        // A current-generation plan always supersedes a pending floor request (the generation check
        // above already discards stale work); refusing it here could strand preparation.
        val useNoStem = (p.preferNoStemVariant || shouldDegradeStems(state)) && event.plan.hasNoStemVariant
        val updated = p.copy(
            plan = event.plan,
            djLevel = event.plan.djLevel,
            variantRevision = event.variantRevision,
            // Readiness belongs to the frozen plan, not merely the pair/generation.
            // Its replacement has different decode/stem windows and must publish them first.
            regionsReady = false,
            stemsReady = false,
            stemsCompleted = 0,
            stemsRequired = if (useNoStem) 0 else event.plan.requiredStems.size,
            usingNoStemVariant = useNoStem,
            rendererPrepared = false,
            // A new plan opens a fresh renderer budget; the previous request's stamp is stale.
            rendererSinceMs = null,
            buildStartMs = null,
            seekInsideArmWindow = false,
            floorAttempted = p.floorAttempted || event.plan.isFloor,
            floorFrom = null,
        )
        return finalizePrepUpdate(p, updated, TelemetryEventType.MIX_PLAN_FROZEN, config)
    }

    private fun onPlanUpgradeReady(
        state: MixState,
        event: MixEvent.PlanUpgradeReady,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        val plan = event.plan
        val report = plan.acousticVerification
        // A hot-swapped plan has no fresh build behind it, so a user-requested upgrade
        // still needs real native evidence. A built session (RendererPrepared) may carry
        // a measurement gap; this swap may not.
        if (event.userRequested && (report?.source != AcousticProbeSource.NATIVE_PCM ||
                !NativeSessionAdmissionDecision.of(report).admitted)) return state to emptyList()
        if (event.mixNow && (!event.userRequested || plan.overlapDurationMs > 4 * plan.barDurationMs ||
            plan.choreography?.technique != state.plan?.choreography?.technique)) return state to emptyList()
        val deadline = if (event.userRequested && state is MixState.Ready)
            minOf(state.plan.frozenExitMs, plan.frozenExitMs) -
                (if (event.mixNow) config.commitLeadMs(plan.barDurationMs) else maxOf(20_000L, config.commitLeadMs(plan.barDurationMs)))
            else if (state is MixState.Ready) fullUpgradeDeadlineMs(state.plan, plan, config) else Long.MIN_VALUE
        if (state !is MixState.Ready || event.generation != state.generation || plan.generation != state.generation ||
            state.plan.planId != event.previousPlanId || plan.planId == state.plan.planId ||
            plan.outTrackId != state.pair.outTrackId || plan.inTrackId != state.pair.inTrackId ||
            state.lastPositionMs >= deadline
        ) return state to emptyList()
        val currentHasStems = !state.usingNoStemVariant &&
            (state.stemsCompleted > 0 || state.plan.requiredStems.isNotEmpty())
        if (!event.userRequested && currentHasStems && (event.usedNoStemVariant || plan.requiredStems.isEmpty())) {
            return state to emptyList()
        }

        val stems = if (event.usedNoStemVariant) 0 else plan.requiredStems.size
        val upgraded = state.copy(
            plan = plan,
            djLevel = plan.djLevel,
            variantRevision = event.variantRevision ?: state.variantRevision,
            usingNoStemVariant = event.usedNoStemVariant,
            stemsRequired = stems,
            stemsCompleted = stems,
            rendererTier = if (event.userRequested) {
                if (event.usedNoStemVariant) RendererTier.SAFE_TIER0 else RendererTier.HERO_TIER1
            } else state.rendererTier,
        )
        val path = if (event.usedNoStemVariant) ExecutionPath.PREPARER_NO_STEM_FALLBACK else ExecutionPath.PREPARER_FROZEN
        return upgraded to listOf(
            emitTelemetry(upgraded, TelemetryEventType.MIX_PLAN_FROZEN),
            emitTelemetry(upgraded, TelemetryEventType.MIX_READY, path = path),
            MixEffect.ShowUi(uiStateFor(upgraded, config)),
        )
    }

    private fun onRegionsReady(state: MixState, event: MixEvent.RegionsReady, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val p = matchingPrepPlan(state, event.planId, event.generation) ?: return state to emptyList()
        if (event.variantRevision != null && event.variantRevision != p.variantRevision) return state to emptyList()
        val ready = p.copy(regionsReady = true)
        if (event.stemCacheMiss) startStemRecovery(ready, p.preferNoStemVariant, "cache_miss", config)?.let { return it }
        return finalizePrepUpdate(p, ready, null, config)
    }

    private fun onStemsReady(state: MixState, event: MixEvent.StemsReady, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (event.variantRevision != null && event.variantRevision != state.variantRevision) return state to emptyList()
        if (event.cacheArrivalPositionMs != null) return onTieredStemsReady(state, event, config)
        val p = matchingPrepPlan(state, event.planId, event.generation) ?: return onTieredStemsReady(state, event, config)
        val done = p.stemsReady || event.stemsCompleted >= event.stemsRequired
        val useNoStem = p.usingNoStemVariant || (event.useNoStemVariant && p.plan?.hasNoStemVariant == true)
        val updated = p.copy(
            stemsCompleted = maxOf(p.stemsCompleted, event.stemsCompleted),
            stemsRequired = if (useNoStem) 0 else event.stemsRequired.coerceAtLeast(0),
            stemsReady = done,
            usingNoStemVariant = useNoStem,
        )
        return finalizePrepUpdate(p, updated, null, config)
    }

    private fun onRendererPrepared(state: MixState, event: MixEvent.RendererPrepared, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (event.generation != state.generation) return state to emptyList()
        if (event.planId != state.plan?.planId) return state to emptyList()
        if (event.variantRevision != null && event.variantRevision != state.variantRevision) return state to emptyList()
        if (state is MixState.LastResort && event.planId == state.plan.planId) {
            val updated = state.copy(rendererPrepared = true)
            return if (canFireAt(updated.userPaused, updated.focusPaused, updated.isPlaying, updated.lastPositionMs, updated.targetDownbeatMs, config)) {
                fireLastResort(updated, updated.lastPositionMs, config)
            } else {
                updated to listOf(MixEffect.ShowUi(uiStateFor(updated, config)))
            }
        }
        val original = matchingPrepPlan(state, event.planId, event.generation) ?: return upgradeTierInPlace(state, event, config)
        val verified = event.verifiedPlan
        if (verified != null && (verified.planId != event.planId || verified.generation != event.generation ||
                verified.outTrackId != original.plan?.outTrackId || verified.inTrackId != original.plan?.inTrackId ||
                !NativeSessionAdmissionDecision.of(verified.acousticVerification).admitted))
            return state to emptyList()
        val p = if (verified == null) original else original.copy(plan = verified)
        if (event.tier == RendererTier.SAFE_TIER0) {
            val heroStillOpen = p.plan?.requiredStems?.isNotEmpty() == true && (!p.stemsReady || p.stemsCompleted > 0)
            val seeded = p.copy(rendererPrepared = true, usingNoStemVariant = true)
            val (promoted, effects) = promoteIfPrepared(seeded, config)
            val stamped = stampRendererTier(promoted, RendererTier.SAFE_TIER0, heroStillOpen)
            val upgrade = if (stamped is MixState.Ready && heroStillOpen && p.stemsReady) listOf(
                MixEffect.PrepareRenderer(requireNotNull(p.plan).planId, p.generation, false, RendererTier.HERO_TIER1),
            ) else emptyList()
            return stamped to (effects + upgrade)
        }
        if (event.tier == RendererTier.HERO_TIER1) {
            val seeded = p.copy(
                rendererPrepared = true,
                usingNoStemVariant = false,
                stemsReady = true,
                stemsCompleted = maxOf(p.stemsCompleted, p.stemsRequired),
            )
            val (promoted, effects) = promoteIfPrepared(seeded, config)
            return stampRendererTier(promoted, RendererTier.HERO_TIER1, heroUpgradeOpen = false) to effects
        }
        return promoteIfPrepared(p.copy(rendererPrepared = true, usingNoStemVariant = p.usingNoStemVariant || event.usedNoStemVariant), config)
    }

    private fun onTick(state: MixState, event: MixEvent.Tick, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        asPrep(state)?.let { return onPrepTick(state, it, event, config) }
        return when (state) {
            is MixState.Ready -> onReadyTick(state, event, config)
            is MixState.Armed -> onArmedTick(state, event, config)
            is MixState.LastResort -> onLastResortTick(state, event, config)
            is MixState.Running -> onRunningTick(state, event, config)
            else -> state to emptyList()
        }
    }

    fun preservesPreparationOnSeek(state: MixState, event: MixEvent.UserSeek): Boolean {
        if (event.transitionAudible) return false
        val exitMs = when (state) {
            is MixState.Preparing -> state.plan?.frozenExitMs
            is MixState.Moved -> state.plan?.frozenExitMs ?: state.newExitMs
            is MixState.Ready -> state.plan.frozenExitMs
            is MixState.Armed -> state.plan.frozenExitMs
            else -> return false
        }
        return exitMs == null || event.toMs < exitMs - SCRUB_EXIT_GUARD_MS
    }

    private fun seekInsideArmWindow(plan: TransitionPlanV1?, positionMs: Long, config: MixMachineConfig): Boolean =
        plan != null && positionMs >= plan.frozenExitMs - config.commitLeadMs(plan.barDurationMs) - STEM_DEGRADE_LEAD_MS

    private fun onUserSeek(state: MixState, event: MixEvent.UserSeek, config: MixMachineConfig): Pair<MixState, List<MixEffect>> = when (state) {
        is MixState.Running -> retireOutToDone(state, state.pair, state.generation, state.djLevel, state.pendingNextLevel, state.plan, event.toMs, config)
        is MixState.HandingOver -> retireOutToDone(state, state.pair, state.generation, state.djLevel, state.pendingNextLevel, state.plan, event.toMs, config)
        is MixState.Armed -> if (preservesPreparationOnSeek(state, event)) {
            val ready = MixState.Ready(
                pair = state.pair, generation = state.generation, djLevel = state.djLevel, plan = state.plan,
                rendererPrepared = state.rendererPrepared, usingNoStemVariant = state.usingNoStemVariant,
                stemsRequired = state.stemsRequired, stemsCompleted = state.stemsCompleted,
                excludedRecipeIds = state.excludedRecipeIds, lastPositionMs = event.toMs, isPlaying = state.isPlaying,
                btLatencyMs = state.btLatencyMs, thermalLevel = state.thermalLevel, backgrounded = state.backgrounded,
                userPaused = state.userPaused, focusPaused = state.focusPaused,
                rendererTier = state.rendererTier, heroUpgradeOpen = state.heroUpgradeOpen,
                variantRevision = state.variantRevision,
                floorAttempted = state.floorAttempted,
            )
            ready to listOf(MixEffect.Disarm(state.plan.planId, state.generation), MixEffect.ShowUi(uiStateFor(ready, config)))
        } else startPrep(state, state.pair, state.djLevel, event.toMs, state.isPlaying, state.excludedRecipeIds, cancelExisting = true, retireIncoming = true, TelemetryEventType.MIX_PREP_STARTED, config)
        is MixState.Ready -> {
            if (!preservesPreparationOnSeek(state, event)) {
                startPrep(state, state.pair, state.djLevel, event.toMs, state.isPlaying, state.excludedRecipeIds, cancelExisting = true, retireIncoming = true, TelemetryEventType.MIX_PREP_STARTED, config)
            } else emitUiIfChanged(state, state.copy(lastPositionMs = event.toMs), config)
        }
        is MixState.LastResort -> {
            val commitLead = config.commitLeadMs(state.plan.barDurationMs)
            if (event.toMs >= state.targetDownbeatMs || event.toMs < state.targetDownbeatMs - commitLead) {
                startPrep(state, state.pair, state.djLevel, event.toMs, state.isPlaying, emptySet(), cancelExisting = true, retireIncoming = state.rendererPrepared, TelemetryEventType.MIX_PREP_STARTED, config)
            } else state.copy(lastPositionMs = event.toMs) to emptyList()
        }
        is MixState.Preparing -> {
            if (!preservesPreparationOnSeek(state, event)) {
                startPrep(state, state.pair, state.djLevel, event.toMs, state.isPlaying, state.excludedRecipeIds, cancelExisting = true, retireIncoming = state.rendererPrepared, TelemetryEventType.MIX_PREP_STARTED, config)
            } else emitUiIfChanged(state, state.copy(
                lastPositionMs = event.toMs, seekInsideArmWindow = seekInsideArmWindow(state.plan, event.toMs, config),
            ), config)
        }
        is MixState.Moved -> {
            if (!preservesPreparationOnSeek(state, event)) {
                startPrep(state, state.pair, state.djLevel, event.toMs, state.isPlaying, state.excludedRecipeIds, cancelExisting = true, retireIncoming = state.rendererPrepared, TelemetryEventType.MIX_PREP_STARTED, config)
            } else emitUiIfChanged(state, state.copy(
                lastPositionMs = event.toMs, seekInsideArmWindow = seekInsideArmWindow(state.plan, event.toMs, config),
            ), config)
        }
        is MixState.Failed -> {
            val pair = state.pair
            if (pair == null) state to emptyList()
            else startPrep(
                state, pair, state.djLevel, event.toMs, isPlaying = !state.userPaused,
                emptySet(), cancelExisting = false, retireIncoming = false,
                TelemetryEventType.MIX_PREP_STARTED, config,
            )
        }
        else -> state to emptyList()
    }

    private fun onUserSkip(state: MixState, config: MixMachineConfig): Pair<MixState, List<MixEffect>> = when (state) {
        is MixState.Idle -> state to emptyList()
        is MixState.Done, is MixState.Suspended, is MixState.Failed -> {
            val idle = toIdle(state, bumpGeneration = false)
            idle to listOf(MixEffect.ShowUi(uiStateFor(idle, config)))
        }
        is MixState.Running -> retireSurvivorToIdle(state, state.pendingNextLevel ?: state.djLevel, state.lastPositionMs, config)
        is MixState.HandingOver -> retireSurvivorToIdle(state, state.pendingNextLevel ?: state.djLevel, state.lastPositionMs, config)
        else -> cancelToIdle(state, RefusalReason.USER_CANCELLED, "User skipped track", config)
    }

    private fun onUserPause(state: MixState): Pair<MixState, List<MixEffect>> =
        applyPauseFlags(state, setUserPaused = true, setFocusPaused = null, isPlaying = false, byUser = true)

    private fun onUserResume(state: MixState, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (!state.userPaused && !stateFocusPaused(state)) return state to emptyList()
        val (resumed, effects) = applyPauseFlags(state, setUserPaused = false, setFocusPaused = false, isPlaying = true, byUser = true)
        return when (resumed) {
            is MixState.Ready -> if (resumed.lastPositionMs >= resumed.plan.frozenExitMs - config.countdownToleranceMs) {
                val (run, runFx) = fireReadyDirect(resumed, resumed.lastPositionMs, config)
                run to (effects + runFx)
            } else resumed to effects
            is MixState.Armed -> if (resumed.lastPositionMs >= resumed.armAtMs - config.countdownToleranceMs) {
                val (run, runFx) = fireArmed(resumed, resumed.lastPositionMs, config)
                run to (effects + runFx)
            } else resumed to effects
            is MixState.LastResort -> if (resumed.rendererPrepared && resumed.lastPositionMs >= resumed.targetDownbeatMs - config.countdownToleranceMs) {
                val (run, runFx) = fireLastResort(resumed, resumed.lastPositionMs, config)
                run to (effects + runFx)
            } else resumed to effects
            else -> resumed to effects
        }
    }

    private fun onAudioFocusLost(state: MixState, event: MixEvent.AudioFocusLost, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (event.transient) {
            return applyPauseFlags(state, setUserPaused = null, setFocusPaused = true, isPlaying = false, byUser = false)
        }
        if (state.stateKind !in ACTIVE_NON_TERMINAL) return state to emptyList()
        val effects = buildList {
            if (state is MixState.Running || state is MixState.HandingOver) {
                add(MixEffect.Retire(DeckTarget.OUT, state.generation, preserveSurvivor = true))
            } else {
                add(MixEffect.CancelPrepare(state.generation))
                if (needsIncomingRetire(state)) add(MixEffect.Retire(DeckTarget.IN, state.generation, preserveSurvivor = true))
            }
        }
        val next = MixState.Suspended(
            reason = RefusalReason.AUDIO_FOCUS_LOST, detail = "Permanent audio focus loss", pair = state.pair,
            generation = state.generation, djLevel = pendingOrCurrentLevel(state), plan = state.plan,
            btLatencyMs = state.btLatencyMs, thermalLevel = state.thermalLevel, backgrounded = state.backgrounded,
            userPaused = state.userPaused,
        )
        return next to (effects + emitTelemetry(state, TelemetryEventType.MIX_SUSPENDED, reason = RefusalReason.AUDIO_FOCUS_LOST, detail = "Permanent audio focus loss") + MixEffect.ShowUi(uiStateFor(next, config)))
    }

    private fun onRouteChanged(state: MixState, event: MixEvent.RouteChanged): Pair<MixState, List<MixEffect>> {
        val next = updateEnv(state, btLatencyMs = event.btLatencyMs)
        return if (next is MixState.Armed) {
            next to listOf(MixEffect.Arm(next.plan.planId, next.generation, next.armAtMs, event.btLatencyMs))
        } else next to emptyList()
    }

    private fun onBackgrounded(state: MixState, event: MixEvent.Backgrounded, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val updated = updateEnv(state, backgrounded = event.isBackgrounded)
        return if (event.isBackgrounded) applyStemDegradation(updated, "backgrounded", config) else updated to emptyList()
    }

    private fun onThermalChanged(state: MixState, event: MixEvent.ThermalChanged, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val updated = updateEnv(state, thermalLevel = event.status)
        return if (event.status.requiresStemDegradation) applyStemDegradation(updated, "thermal=${event.status.name}", config) else updated to emptyList()
    }

    private fun onRendererError(state: MixState, event: MixEvent.RendererError, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (event.generation != null && event.generation != state.generation) return state to emptyList()
        if (state.stateKind !in ACTIVE_NON_TERMINAL) return state to emptyList()
        val detail = event.message.ifEmpty { event.code.name }
        val cleanup: List<MixEffect> = if (state is MixState.Running || state is MixState.HandingOver) {
            listOf(MixEffect.Retire(DeckTarget.OUT, state.generation, preserveSurvivor = true))
        } else {
            buildList {
                add(MixEffect.CancelPrepare(state.generation))
                if (needsIncomingRetire(state)) add(MixEffect.Retire(DeckTarget.IN, state.generation, preserveSurvivor = true))
            }
        }
        val failed = MixState.Failed(
            kind = event.code, reason = RefusalReason.RENDERER_UNAVAILABLE, message = event.message,
            pair = state.pair, generation = state.generation, djLevel = pendingOrCurrentLevel(state), plan = state.plan,
            btLatencyMs = state.btLatencyMs, thermalLevel = state.thermalLevel, backgrounded = state.backgrounded,
            userPaused = state.userPaused,
            floorAttempted = state.floorAttempted,
        )
        return failed to (cleanup + listOf(
            emitTelemetry(state, TelemetryEventType.MIX_FAILED, path = ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE, reason = RefusalReason.RENDERER_UNAVAILABLE, detail = detail),
            emitTelemetry(state, TelemetryEventType.MIX_CLASSIC, path = ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE, reason = RefusalReason.RENDERER_UNAVAILABLE, detail = detail),
            MixEffect.ShowUi(uiStateFor(failed, config)),
        ))
    }

    private fun onHandoverComplete(state: MixState, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        if (state !is MixState.HandingOver) return state to emptyList()
        return retireOutToDone(
            state, state.pair, state.generation, state.djLevel, state.pendingNextLevel,
            state.plan, state.lastPositionMs, config, detail = null, naturalHandover = true,
        )
    }

    private fun onLevelChanged(state: MixState, event: MixEvent.LevelChanged, config: MixMachineConfig): Pair<MixState, List<MixEffect>> = when (state) {
        is MixState.Idle -> if (state.djLevel == event.level) state to emptyList() else state.copy(djLevel = event.level) to emptyList()
        is MixState.Done -> if (state.djLevel == event.level) state to emptyList() else state.copy(djLevel = event.level) to emptyList()
        is MixState.Suspended -> if (state.djLevel == event.level) state to emptyList() else state.copy(djLevel = event.level) to emptyList()
        is MixState.Failed -> when {
            !event.energyModeChanged && state.djLevel == event.level && (event.mixEnergy == null || state.plan?.mixEnergy == event.mixEnergy) -> state to emptyList()
            state.pair == null -> state.copy(djLevel = event.level) to emptyList()
            else -> startPrep(
                state, state.pair, event.level, event.positionMs ?: statePositionMs(state), event.isPlaying ?: stateIsPlaying(state),
                emptySet(), cancelExisting = true, retireIncoming = false,
                TelemetryEventType.MIX_PREP_STARTED, config,
            )
        }
        is MixState.Running -> state.copy(pendingNextLevel = event.level) to emptyList()
        is MixState.HandingOver -> state.copy(pendingNextLevel = event.level) to emptyList()
        is MixState.Armed -> state to emptyList()
        else -> if (!event.energyModeChanged && state.djLevel == event.level && (event.mixEnergy == null || state.plan?.mixEnergy == event.mixEnergy)) state to emptyList() else {
            startPrep(
                state, requireNotNull(state.pair), event.level, event.positionMs ?: statePositionMs(state), event.isPlaying ?: stateIsPlaying(state),
                emptySet(), cancelExisting = true, retireIncoming = needsIncomingRetire(state),
                TelemetryEventType.MIX_PREP_STARTED, config,
            )
        }
    }

    private fun onRemixRequested(state: MixState, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val pair = when (state) {
            is MixState.Preparing -> state.pair
            is MixState.Ready -> state.pair
            else -> return state to emptyList()
        }
        val activePlan = state.plan ?: return state to emptyList()
        val positionMs = statePositionMs(state)
        if (!MixUiProjection.isRemixAllowed(activePlan, positionMs, config)) return state to emptyList()
        val existing = (state as? MixState.Preparing)?.excludedRecipeIds ?: (state as? MixState.Ready)?.excludedRecipeIds ?: emptySet()
        return startPrep(
            previous = state, newPair = pair, newLevel = state.djLevel, positionMs = positionMs,
            isPlaying = stateIsPlaying(state), excludedRecipes = existing + activePlan.recipeId,
            cancelExisting = true, retireIncoming = false, telemetryType = TelemetryEventType.MIX_REMIXED, config = config,
        )
    }

    // ---- Tick & preparation helpers ------------------------------------------------------------

    private fun matchingPrepPlan(state: MixState, planId: String, generation: Long): PrepFields? {
        if (generation != state.generation) return null
        val p = asPrep(state) ?: return null
        if (p.plan?.planId != planId) return null
        return p
    }

    private fun isRendererEligible(p: PrepFields): Boolean {
        val plan = p.plan ?: return false
        return p.regionsReady && !p.rendererPrepared &&
            (p.stemsReady || p.usingNoStemVariant || plan.requiredStems.isEmpty() ||
                (p.preferNoStemVariant && plan.hasNoStemVariant))
    }

    private fun finalizePrepUpdate(
        previous: PrepFields,
        p: PrepFields,
        telemetryType: TelemetryEventType?,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        val preState = p.toState()
        val prefix = if (telemetryType != null) listOf(emitTelemetry(preState, telemetryType)) else emptyList()
        val plan = p.plan
        if (p.rendererPrepared && plan != null && p.regionsReady && (p.stemsReady || p.usingNoStemVariant || plan.requiredStems.isEmpty())) {
            val (promoted, promoFx) = promoteIfPrepared(p, config)
            return promoted to (prefix + promoFx)
        }
        // Each plan requests its renderer on entry to eligibility. A no-stem
        // build requested at commit or during degradation already made it eligible.
        if (plan != null && isRendererEligible(p) &&
            (previous.plan?.planId != plan.planId || !isRendererEligible(previous))
        ) {
            val useNoStem = p.usingNoStemVariant || (p.preferNoStemVariant && plan.hasNoStemVariant)
            val next = p.copy(usingNoStemVariant = useNoStem, stemsRequired = if (useNoStem) 0 else p.stemsRequired).toState()
            return next to (prefix + listOf(
                MixEffect.PrepareRenderer(plan.planId, p.generation, useNoStemVariant = useNoStem),
                MixEffect.ShowUi(uiStateFor(next, config)),
            ))
        }
        return preState to (prefix + MixEffect.ShowUi(uiStateFor(preState, config)))
    }

    private fun promoteIfPrepared(p: PrepFields, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val plan = p.plan ?: return p.toState() to emptyList()
        val stemsSatisfied = p.stemsReady || p.usingNoStemVariant || plan.requiredStems.isEmpty()
        if (!p.regionsReady || !stemsSatisfied) {
            val s = p.toState()
            return s to listOf(MixEffect.ShowUi(uiStateFor(s, config)))
        }
        if (p.lastPositionMs >= plan.frozenExitMs - config.countdownToleranceMs) {
            return handleMissedCommit(p, plan, config)
        }
        val path = if (p.usingNoStemVariant) ExecutionPath.PREPARER_NO_STEM_FALLBACK else ExecutionPath.PREPARER_FROZEN
        val commitAtMs = plan.frozenExitMs - config.commitLeadMs(plan.barDurationMs)
        if (p.lastPositionMs >= commitAtMs && !p.userPaused && !p.focusPaused && p.isPlaying) {
            val armed = MixState.Armed(
                p.pair, p.generation, p.djLevel, plan, plan.frozenExitMs, true, p.usingNoStemVariant,
                p.lastPositionMs, p.isPlaying, p.btLatencyMs, p.thermalLevel, p.backgrounded, p.userPaused, p.focusPaused,
                stemsRequired = p.stemsRequired, stemsCompleted = p.stemsCompleted, excludedRecipeIds = p.excludedRecipeIds,
                variantRevision = p.variantRevision,
                floorAttempted = p.floorAttempted,
            )
            return armed to listOf(
                MixEffect.Arm(plan.planId, armed.generation, armed.armAtMs, armed.btLatencyMs),
                emitTelemetry(armed, TelemetryEventType.MIX_READY, timestampMs = p.lastPositionMs, path = path),
                emitTelemetry(armed, TelemetryEventType.MIX_ARMED, timestampMs = p.lastPositionMs, path = path),
                MixEffect.ShowUi(uiStateFor(armed, config)),
            )
        }
        val ready = MixState.Ready(
            p.pair, p.generation, p.djLevel, plan, true, p.usingNoStemVariant,
            p.stemsRequired, p.stemsCompleted, p.excludedRecipeIds, p.lastPositionMs, p.isPlaying,
            p.btLatencyMs, p.thermalLevel, p.backgrounded, p.userPaused, p.focusPaused,
            variantRevision = p.variantRevision,
            floorAttempted = p.floorAttempted,
        )
        return ready to listOf(
            emitTelemetry(ready, TelemetryEventType.MIX_READY, timestampMs = p.lastPositionMs, path = path),
            MixEffect.ShowUi(uiStateFor(ready, config)),
        )
    }

    /**
     * Tier-1 stems finished after a Tier-0 session was already promoted. Ask the host to
     * build the hero session on Lane 0 when the commit lead has not arrived yet.
     *
     * The hero door is open from the original preparation, or reopens for the dry floor of a plan
     * that wanted stems: stems that reach the cache after the plan degraded are the same plan's
     * hero tier, not a new plan (plan ids do not encode the stem variant).
     */
    private fun onTieredStemsReady(
        state: MixState,
        event: MixEvent.StemsReady,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        val ready = state as? MixState.Ready ?: return state to emptyList()
        if (event.generation != ready.generation || event.planId != ready.plan.planId) return state to emptyList()
        val done = !event.useNoStemVariant && event.stemsRequired > 0 && event.stemsCompleted >= event.stemsRequired
        val cachedPosition = event.cacheArrivalPositionMs
        if (cachedPosition != null) {
            if (!canAcceptCachedHero(ready, cachedPosition, config) || !done ||
                event.variantRevision != ready.variantRevision || event.stemsRequired != ready.plan.requiredStems.size ||
                event.stemsCompleted != event.stemsRequired
            ) return state to emptyList()
        } else if (!ready.heroUpgradeOpen) return state to emptyList()
        if (!done) {
            val progressed = ready.copy(stemsCompleted = maxOf(ready.stemsCompleted, event.stemsCompleted))
            return emitUiIfChanged(ready, progressed, config)
        }
        val commitAtMs = ready.plan.frozenExitMs - config.commitLeadMs(ready.plan.barDurationMs)
        if (ready.lastPositionMs >= commitAtMs) {
            val closed = ready.copy(heroUpgradeOpen = false)
            return closed to listOf(
                MixEffect.CancelStemCompute(ready.generation),
                MixEffect.ShowUi(uiStateFor(closed, config)),
            )
        }
        val waiting = ready.copy(
            stemsCompleted = maxOf(ready.stemsCompleted, event.stemsCompleted),
            stemsRequired = event.stemsRequired,
            heroUpgradeOpen = true,
            variantRevision = if (cachedPosition != null) ready.variantRevision + 1 else ready.variantRevision,
        )
        return waiting to listOf(
            MixEffect.PrepareRenderer(
                planId = ready.plan.planId,
                generation = ready.generation,
                useNoStemVariant = false,
                tier = RendererTier.HERO_TIER1,
            ),
            MixEffect.ShowUi(uiStateFor(waiting, config)),
        )
    }

    fun canAcceptCachedHero(ready: MixState.Ready, positionMs: Long, config: MixMachineConfig): Boolean =
        ready.rendererPrepared && ready.usingNoStemVariant && ready.plan.requiredStems.isNotEmpty() &&
            ready.stemsCompleted < ready.plan.requiredStems.size &&
            beforeHeroCommit(ready, positionMs, config)

    fun beforeHeroCommit(ready: MixState.Ready, positionMs: Long, config: MixMachineConfig): Boolean =
        maxOf(ready.lastPositionMs, positionMs) < ready.plan.frozenExitMs - config.commitLeadMs(ready.plan.barDurationMs)

    /** Hot-swap READY_SAFE -> READY_HERO, or ignore a tier event that does not match. */
    private fun upgradeTierInPlace(
        state: MixState,
        event: MixEvent.RendererPrepared,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        if (event.tier != RendererTier.HERO_TIER1 || event.usedNoStemVariant) return state to emptyList()
        val ready = state as? MixState.Ready ?: return state to emptyList()
        if (!ready.heroUpgradeOpen || event.generation != ready.generation || event.planId != ready.plan.planId) {
            return state to emptyList()
        }
        val verified = event.verifiedPlan
        if (verified != null && (verified.planId != ready.plan.planId || verified.generation != ready.generation ||
                verified.outTrackId != ready.plan.outTrackId || verified.inTrackId != ready.plan.inTrackId ||
                verified.recipeId != ready.plan.recipeId || verified.geometry != ready.plan.geometry ||
                verified.frozenExitMs != ready.plan.frozenExitMs || verified.frozenEntryMs != ready.plan.frozenEntryMs ||
                verified.swapDownbeatMs != ready.plan.swapDownbeatMs || verified.overlapDurationMs != ready.plan.overlapDurationMs ||
                verified.tempoKnots != ready.plan.tempoKnots || verified.requiredStems != ready.plan.requiredStems ||
                !NativeSessionAdmissionDecision.of(verified.acousticVerification).admitted))
            return state to emptyList()
        val commitAtMs = ready.plan.frozenExitMs - config.commitLeadMs(ready.plan.barDurationMs)
        if (ready.lastPositionMs >= commitAtMs) {
            val closed = ready.copy(heroUpgradeOpen = false)
            return closed to listOf(
                MixEffect.CancelStemCompute(ready.generation),
                MixEffect.ShowUi(uiStateFor(closed, config)),
            )
        }
        val upgraded = ready.copy(
            plan = verified ?: ready.plan,
            rendererTier = RendererTier.HERO_TIER1,
            heroUpgradeOpen = false,
            usingNoStemVariant = false,
            stemsCompleted = maxOf(ready.stemsCompleted, ready.stemsRequired),
        )
        return upgraded to listOf(
            emitTelemetry(upgraded, TelemetryEventType.MIX_READY, timestampMs = ready.lastPositionMs, path = ExecutionPath.PREPARER_FROZEN),
            MixEffect.ShowUi(uiStateFor(upgraded, config)),
        )
    }

    private fun stampRendererTier(state: MixState, tier: RendererTier, heroUpgradeOpen: Boolean): MixState = when (state) {
        is MixState.Ready -> state.copy(rendererTier = tier, heroUpgradeOpen = heroUpgradeOpen)
        is MixState.Armed -> state.copy(rendererTier = tier, heroUpgradeOpen = false)
        else -> state
    }

    private fun onPrepTick(prevState: MixState, p: PrepFields, event: MixEvent.Tick, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val elapsed = event.elapsedMs
        // Stage-entry stamps are recorded once per generation and never refreshed by later ticks.
        val prepSince = p.prepSinceMs ?: elapsed
        val planlessSince = p.planlessSinceMs ?: elapsed?.takeIf { p.plan == null }
        val rendererSince = p.rendererSinceMs ?: elapsed?.takeIf { isRendererEligible(p) }
        val updated = p.copy(
            lastPositionMs = event.positionMs,
            isPlaying = event.isPlaying,
            prepSinceMs = prepSince,
            planlessSinceMs = planlessSince,
            rendererSinceMs = rendererSince,
        )
        val nextState = updated.toState()
        val floorExit = updated.floorFrom?.frozenExitMs ?: updated.plan?.takeIf { it.isFloor }?.frozenExitMs
        if (floorExit != null && !updated.rendererPrepared && event.isPlaying && !updated.userPaused && !updated.focusPaused &&
            floorExit - event.positionMs <= config.minArmFloorMs) {
            return refusePlan(updated, RefusalReason.RENDERER_UNAVAILABLE,
                "floor_min_arm_floor_ms=${config.minArmFloorMs}", "floor-build-deadline", config)
        }
        // Deadlines are monotonic elapsed budgets: they are evaluated on every elapsed observation,
        // paused or not, so a frozen playhead can never hide an expired preparation. They only ever
        // cancel/retire/telemetry/UI — [abandonPrep] never starts audio and never touches transport.
        if (elapsed != null) {
            val plan = updated.plan
            if (plan == null) {
                val since = planlessSince ?: prepSince
                if (since != null && elapsed - since >= config.planlessPrepDeadlineMs) {
                    if (updated.floorFrom != null) return refusePlan(updated, RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                        "floor_plan_deadline_ms=${config.planlessPrepDeadlineMs}", "floor-plan-deadline", config)
                    return abandonPrep(
                        updated, RefusalReason.WAITING_ON_ANALYSIS,
                        "planless_prep_deadline_ms=${config.planlessPrepDeadlineMs}", "planless-deadline", config,
                        FailureKind.ANALYSIS_ERROR,
                    )
                }
            } else if (isRendererEligible(updated)) {
                val refusal = rendererBudgetRefusal(updated, plan, event.positionMs, elapsed, config)
                if (refusal != null) {
                    return refusePlan(
                        updated, RefusalReason.RENDERER_UNAVAILABLE,
                        refusal.detail, refusal.telemetry, config,
                    )
                }
            }
            // Hard wall-clock cap for every other prep shape (notably a frozen plan with no regions).
            if (prepSince != null && elapsed - prepSince >= config.prepWallClockDeadlineMs) {
                startStemRecovery(updated, true, "prep_pending_stems", config)?.let { return it }
                if (updated.regionsReady && !updated.stemsReady && !updated.usingNoStemVariant &&
                    plan != null && plan.requiredStems.isNotEmpty() && plan.hasNoStemVariant && !plan.requiresRankedStemRecovery() &&
                    !updated.rendererPrepared
                ) {
                    val degraded = updated.copy(
                        usingNoStemVariant = true,
                        preferNoStemVariant = true,
                        stemsRequired = 0,
                        rendererSinceMs = null,
                        buildStartMs = null,
                    ).toState()
                    return degraded to listOf(
                        MixEffect.PrepareRenderer(plan.planId, updated.generation, useNoStemVariant = true),
                        MixEffect.ShowUi(uiStateFor(degraded, config)),
                    )
                }
                // Renderer-eligible work has its own bounded budget. Once a decoded stem plan
                // selects its no-stem variant, give that renderer its configured build window.
                if (!isRendererEligible(updated)) {
                    if (plan != null && !updated.regionsReady && updated.stemRecoveryFrom == null && !plan.requiresRankedStemRecovery()) {
                        tryLaterPhrase(updated, plan, config)?.let { return it }
                    }
                    return abandonPrep(
                        updated, RefusalReason.COMMIT_DEADLINE_MISSED,
                        "prep_wall_clock_deadline_ms=${config.prepWallClockDeadlineMs}", "prep-deadline", config,
                    )
                }
            }
        }
        if (updated.userPaused || updated.focusPaused || !event.isPlaying) {
            // No commit handling, no arm, no fire while paused: only the truthful status.
            return emitUiIfChanged(prevState, nextState, config)
        }
        val plan = updated.plan ?: return emitUiIfChanged(prevState, nextState, config)
        val commitAtMs = if (plan.isFloor) plan.frozenExitMs - config.minArmFloorMs
            else if (updated.seekInsideArmWindow) plan.frozenExitMs - SCRUB_EXIT_GUARD_MS
            else plan.frozenExitMs - config.commitLeadMs(plan.barDurationMs)
        // If a stem-requiring plan hasn't finished SCNet six seconds before commit,
        // compile and arm the native beatmatched no-stem variant instead of falling back.
        if (!updated.seekInsideArmWindow && updated.regionsReady && !updated.stemsReady && !updated.usingNoStemVariant &&
            plan.requiredStems.isNotEmpty() && plan.hasNoStemVariant && !updated.rendererPrepared &&
            event.positionMs >= commitAtMs - STEM_DEGRADE_LEAD_MS && event.positionMs < commitAtMs
        ) {
            val degraded = updated.copy(
                usingNoStemVariant = true,
                preferNoStemVariant = true,
                stemsRequired = 0,
                rendererSinceMs = null,
                buildStartMs = null,
            ).toState()
            return degraded to listOf(
                MixEffect.PrepareRenderer(plan.planId, updated.generation, useNoStemVariant = true),
                MixEffect.ShowUi(uiStateFor(degraded, config)),
            )
        }
        return if (event.positionMs < commitAtMs) emitUiIfChanged(prevState, nextState, config) else handleMissedCommit(updated, plan, config)
    }

    private data class RendererRefusal(val detail: String, val telemetry: String)

    /**
     * Three independent clocks. None of them is `elapsed >= remainingLead` (that identity fires
     * at half the lead, because elapsed rises while lead falls).
     *
     * 1. Compute cap: only after [MixEvent.RendererBuildStarted], measured from [PrepFields.buildStartMs].
     * 2. Wall clock: [MixMachineConfig.rendererPrepareDeadlineMs] from the queue stamp, never shortened by lead.
     * 3. Arming floor: a still-unbuilt session is abandoned only when remaining lead is inside
     *    [MixMachineConfig.minArmFloorMs] and still positive. Lead of zero belongs to commit handling.
     */
    private fun rendererBudgetRefusal(
        updated: PrepFields,
        plan: TransitionPlanV1,
        positionMs: Long,
        elapsed: Long,
        config: MixMachineConfig,
    ): RendererRefusal? {
        val floorClassDryInFlight = plan.isFloor ||
            (updated.buildStartMs != null && (plan.requiredStems.isEmpty() || updated.usingNoStemVariant) &&
                (plan.recipeId == "S2" || plan.recipeId == "S5"))
        val commitAt = if (floorClassDryInFlight) plan.frozenExitMs else plan.frozenExitMs - config.commitLeadMs(plan.barDurationMs)
        val remainingLead = (commitAt - positionMs).coerceAtLeast(0L)
        val buildElapsed = updated.buildStartMs?.let { (elapsed - it).coerceAtLeast(0L) }
        val queuedSince = updated.rendererSinceMs
        val queuedElapsed = queuedSince?.let { (elapsed - it).coerceAtLeast(0L) }
        val buildText = buildElapsed?.toString() ?: "na"
        val common = "remaining_lead_ms=$remainingLead|min_arm_floor_ms=${config.minArmFloorMs}|build_elapsed_ms=$buildText|compute_cap_ms=${config.rendererBuildComputeCapMs}"
        if (updated.buildStartMs != null && buildElapsed != null && buildElapsed >= config.rendererBuildComputeCapMs) {
            return RendererRefusal(common, "renderer-compute-cap")
        }
        if (queuedSince != null && queuedElapsed != null && queuedElapsed >= config.rendererPrepareDeadlineMs) {
            return RendererRefusal(
                "renderer_prepare_deadline_ms=${config.rendererPrepareDeadlineMs}|queued_elapsed_ms=$queuedElapsed|$common",
                "renderer-deadline",
            )
        }
        if (remainingLead > 0L && remainingLead <= config.minArmFloorMs) {
            return RendererRefusal(common, "renderer-arm-floor")
        }
        return null
    }

    private fun onRendererBuildStarted(
        state: MixState,
        event: MixEvent.RendererBuildStarted,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        if (event.generation != state.generation) return state to emptyList()
        if (event.planId != null && event.planId != state.plan?.planId) return state to emptyList()
        if (event.variantRevision != null && event.variantRevision != state.variantRevision) return state to emptyList()
        val prep = asPrep(state) ?: return state to emptyList()
        if (prep.rendererPrepared || prep.buildStartMs != null) return state to emptyList()
        val next = prep.copy(buildStartMs = event.elapsedMs).toState()
        return next to listOf(MixEffect.ShowUi(uiStateFor(next, config)))
    }

    private fun onRendererBuildRefused(
        state: MixState,
        event: MixEvent.RendererBuildRefused,
        config: MixMachineConfig,
    ): Pair<MixState, List<MixEffect>> {
        if (event.generation != state.generation) return state to emptyList()
        if (event.planId != null && event.planId != state.plan?.planId) return state to emptyList()
        if (event.variantRevision != null && event.variantRevision != state.variantRevision) return state to emptyList()
        event.rejectedPlan?.let { rejected ->
            val plan = state.plan ?: return state to emptyList()
            if (rejected.planId != plan.planId || rejected.recipeId != plan.recipeId ||
                rejected.generation != state.generation || rejected.outTrackId != state.pair?.outTrackId ||
                rejected.inTrackId != state.pair?.inTrackId) return state to emptyList()
        }
        // Optional enrichment is never allowed to retire a usable dry performance.
        if (state is MixState.Ready && state.rendererPrepared) {
            val kept = state.copy(heroUpgradeOpen = false)
            return kept to listOf(MixEffect.CancelStemCompute(state.generation), MixEffect.ShowUi(uiStateFor(kept, config)))
        }
        val prep = asPrep(state)?.let { if (event.positionMs == null) it else it.copy(lastPositionMs = event.positionMs) }
        if (prep != null) {
            if (prep.rendererPrepared) return state to emptyList()
            val reason = event.reason.ifBlank { "renderer_build_refused" }
            if (reason == "renderer_unavailable") return abandonPrep(prep, RefusalReason.RENDERER_UNAVAILABLE,
                reason, "renderer-unavailable", config)
            if (reason == "ranked_stems_not_attached") {
                startStemRecovery(prep.copy(stemsReady = false), shouldDegradeStems(state), reason, config)?.let { return it }
            }
            val rejected = event.rejectedPlan
            val plan = prep.plan
            // A refusal belongs to this upgrade; preserve the moment with the floor.
            val measuredDecline = rejected != null && plan != null && rejected.planId == plan.planId && rejected.recipeId == plan.recipeId &&
                rejected.generation == prep.generation &&
                rejected.outTrackId == prep.pair.outTrackId && rejected.inTrackId == prep.pair.inTrackId &&
                rejected.acousticVerification?.source == AcousticProbeSource.NATIVE_PCM &&
                !NativeSessionAdmissionDecision.of(rejected.acousticVerification).admitted
            return refusePlan(prep, if (measuredDecline) RefusalReason.CHOREOGRAPHY_UNAVAILABLE else RefusalReason.RENDERER_UNAVAILABLE,
                reason, "renderer-build-refused", config)
        }
        if (state is MixState.LastResort && !state.rendererPrepared) {
            val failed = MixState.Failed(
                kind = FailureKind.RENDERER_PREPARE_ERROR,
                reason = RefusalReason.RENDERER_UNAVAILABLE,
                message = event.reason,
                pair = state.pair,
                generation = state.generation,
                djLevel = state.djLevel,
                plan = state.plan,
                btLatencyMs = state.btLatencyMs,
                thermalLevel = state.thermalLevel,
                backgrounded = state.backgrounded,
                userPaused = state.userPaused,
            )
            return failed to listOf(
                MixEffect.CancelPrepare(state.generation),
                emitTelemetry(
                    state, TelemetryEventType.MIX_FAILED,
                    reason = RefusalReason.RENDERER_UNAVAILABLE,
                    detail = "renderer-build-refused|${event.reason}",
                ),
                MixEffect.ShowUi(uiStateFor(failed, config)),
            )
        }
        return state to emptyList()
    }

    /**
     * Terminates the active generation truthfully: cancels its preparation, retires a prepared
     * incoming deck, and publishes a terminal `FAILED` record with the typed [reason].
     *
     * `FAILED` is deliberate over `IDLE`: it clears the stale preparation UI and stops the
     * coordinator from re-admitting the same pair every tick (which an `IDLE` result would cause,
     * since the queue entry has not changed). A different upcoming pair still re-admits normally.
     * No audio starts and no playback is restarted; the surviving deck is preserved.
     */
    private fun abandonPrep(
        p: PrepFields,
        reason: RefusalReason,
        detail: String,
        telemetryDetail: String,
        config: MixMachineConfig,
        kind: FailureKind = FailureKind.RENDERER_PREPARE_ERROR,
    ): Pair<MixState, List<MixEffect>> {
        val prepState = p.toState()
        val failed = MixState.Failed(
            kind = kind, reason = reason, message = detail,
            pair = p.pair, generation = p.generation, djLevel = p.djLevel, plan = p.plan,
            btLatencyMs = p.btLatencyMs, thermalLevel = p.thermalLevel, backgrounded = p.backgrounded,
            userPaused = p.userPaused,
            floorAttempted = p.floorAttempted,
            outAnalysisLevel = p.outAnalysisLevel,
            inAnalysisLevel = p.inAnalysisLevel,
        )
        val effects = buildList {
            add(MixEffect.CancelPrepare(p.generation))
            if (needsIncomingRetire(prepState)) add(MixEffect.Retire(DeckTarget.IN, p.generation, preserveSurvivor = true))
            add(emitTelemetry(prepState, TelemetryEventType.MIX_FAILED, reason = reason, detail = "$telemetryDetail|$detail"))
            add(MixEffect.ShowUi(uiStateFor(failed, config)))
        }
        return failed to effects
    }

    /** A stem placement cannot be rewritten dry. This reducer owns its one replacement search. */
    private fun startStemRecovery(p: PrepFields, dryOnly: Boolean, detail: String,
        config: MixMachineConfig): Pair<MixState, List<MixEffect>>? {
        val anchor = p.plan ?: return null
        if (p.stemRecoveryFrom != null || p.rendererPrepared || !p.regionsReady || p.stemsReady ||
            !anchor.requiresRankedStemRecovery() || p.lastPositionMs >= anchor.frozenExitMs + config.countdownToleranceMs) return null
        val generation = p.generation + 1
        val next = MixState.Preparing(p.pair, generation, p.djLevel, p.outAnalysisLevel, p.inAnalysisLevel,
            preferNoStemVariant = dryOnly, excludedRecipeIds = p.excludedRecipeIds,
            lastPositionMs = p.lastPositionMs, isPlaying = p.isPlaying, btLatencyMs = p.btLatencyMs,
            thermalLevel = p.thermalLevel, backgrounded = p.backgrounded, userPaused = p.userPaused,
            focusPaused = p.focusPaused, floorAttempted = p.floorAttempted, stemRecoveryFrom = anchor)
        return next to listOf(
            MixEffect.StartPrepare(p.pair, generation, p.djLevel, p.lastPositionMs, preferNoStemVariant = dryOnly,
                excludedRecipeIds = p.excludedRecipeIds, stemRecoveryFrom = anchor),
            emitTelemetry(next, TelemetryEventType.MIX_PREP_STARTED, detail = "route=STEM_RECOVERY|from=${anchor.planId}|$detail"),
            MixEffect.ShowUi(uiStateFor(next, config)),
        )
    }

    private fun TransitionPlanV1.requiresRankedStemRecovery(): Boolean =
        choreography?.technique?.isStemDependentMove == true ||
            (recipeParams["clubEngine"] == 1.0 && requiredStems.isNotEmpty())

    /** Script-specific failure: retained PCM floor once, then a fresh later placement, then fault. */
    private fun refusePlan(p: PrepFields, reason: RefusalReason, detail: String, telemetryDetail: String,
        config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        p.stemRecoveryFrom?.let { anchor ->
            // The replacement did not render. Try the one retained-PCM floor at the original
            // moment, not a newly placed floor or later phrase. Explicit floor work never loops.
            if (p.floorFrom == null && p.plan?.isFloor != true && p.regionsReady && !p.rendererPrepared &&
                p.lastPositionMs < anchor.frozenExitMs - config.minArmFloorMs) {
                val generation = p.generation + 1
                val next = MixState.Preparing(p.pair, generation, p.djLevel, p.outAnalysisLevel, p.inAnalysisLevel,
                    preferNoStemVariant = true, excludedRecipeIds = p.excludedRecipeIds, lastPositionMs = p.lastPositionMs,
                    isPlaying = p.isPlaying, btLatencyMs = p.btLatencyMs, thermalLevel = p.thermalLevel,
                    backgrounded = p.backgrounded, userPaused = p.userPaused, focusPaused = p.focusPaused,
                    floorFrom = anchor, stemRecoveryFrom = anchor, floorAttempted = true)
                return next to listOf(
                    MixEffect.StartPrepare(p.pair, generation, p.djLevel, p.lastPositionMs, preferNoStemVariant = true,
                        excludedRecipeIds = p.excludedRecipeIds, floorFrom = anchor, stemRecoveryFrom = anchor),
                    emitTelemetry(next, TelemetryEventType.MIX_PREP_STARTED, detail = "route=STEM_RECOVERY_FLOOR|$telemetryDetail|$detail"),
                    MixEffect.ShowUi(uiStateFor(next, config)),
                )
            }
            return abandonPrep(p, reason, detail, telemetryDetail, config)
        }
        tryFloor(p, "$telemetryDetail|$detail", config)?.let { return it }
        (p.floorFrom ?: p.plan)?.let { tryLaterPhrase(p, it, config)?.let { result -> return result } }
        return abandonPrep(p, reason, detail, telemetryDetail, config)
    }

    /** One floor attempt per queue occurrence, using only usable analysis and already decoded PCM. */
    private fun tryFloor(p: PrepFields, detail: String, config: MixMachineConfig): Pair<MixState, List<MixEffect>>? {
        val anchor = p.plan ?: return null
        if (p.floorAttempted || anchor.isFloor || p.floorFrom != null || p.rendererPrepared || !p.regionsReady ||
            p.outAnalysisLevel == AnalysisLevel.NONE || p.inAnalysisLevel == AnalysisLevel.NONE ||
            anchor.frozenExitMs - p.lastPositionMs < maxOf(2_500L, config.minArmFloorMs + config.countdownToleranceMs)) return null
        val generation = p.generation + 1
        val next = MixState.Preparing(
            pair = p.pair, generation = generation, djLevel = p.djLevel,
            outAnalysisLevel = p.outAnalysisLevel, inAnalysisLevel = p.inAnalysisLevel,
            preferNoStemVariant = true, excludedRecipeIds = p.excludedRecipeIds,
            lastPositionMs = p.lastPositionMs, isPlaying = p.isPlaying, btLatencyMs = p.btLatencyMs,
            thermalLevel = p.thermalLevel, backgrounded = p.backgrounded,
            userPaused = p.userPaused, focusPaused = p.focusPaused, floorFrom = anchor,
            floorAttempted = true,
        )
        return next to listOf(
            // StartPrepare supersedes the old generation and reuses its retained PCM. A separate
            // CancelPrepare would clear those regions in the adapter before the floor can use them.
            MixEffect.StartPrepare(p.pair, generation, p.djLevel, p.lastPositionMs,
                preferNoStemVariant = true, excludedRecipeIds = p.excludedRecipeIds, floorFrom = anchor),
            emitTelemetry(next, TelemetryEventType.MIX_PREP_STARTED, detail = "route=FLOOR|$detail"),
            MixEffect.ShowUi(uiStateFor(next, config)),
        )
    }

    /**
     * A preparation outcome that will never become a usable transition. Generation-scoped: a stale
     * outcome from a superseded request is inert, so it can neither fail the current generation nor
     * disturb a Running/HandingOver blend. It is not a renderer fault, so it never routes through
     * the generationless [MixEvent.RendererError] path.
     */
    private fun onPrepAbandoned(state: MixState, event: MixEvent.PrepAbandoned, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val p = asPrep(state) ?: return state to emptyList()
        if (event.generation != p.generation) return state to emptyList()
        if (event.kind == FailureKind.RENDERER_PREPARE_ERROR && event.reason in setOf(
                RefusalReason.CHOREOGRAPHY_UNAVAILABLE, RefusalReason.HANDOFF_INVALID_GEOMETRY,
                RefusalReason.HANDOFF_HOLD_MISMATCH, RefusalReason.HANDOFF_RENDER_BUDGET,
            )) return refusePlan(p, event.reason, event.detail.ifEmpty { event.reason.name }, "prep_abandoned", config)
        return abandonPrep(
            p, event.reason, event.detail.ifEmpty { event.reason.name }, "prep_abandoned", config, event.kind,
        )
    }

    private fun handleMissedCommit(p: PrepFields, plan: TransitionPlanV1, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val pos = p.lastPositionMs
        startStemRecovery(p, true, "commit_pending_stems", config)?.let { return it }
        if (p.stemRecoveryFrom != null || (plan.requiresRankedStemRecovery() && !p.stemsReady && !p.rendererPrepared)) {
            // Do not burn the original anchor on a later-phrase retry while the bounded
            // stem recovery is still preparing (or just about to finish decoding its anchor).
            if (pos < plan.frozenExitMs + config.countdownToleranceMs) return p.toState() to emptyList()
            return abandonPrep(p, RefusalReason.COMMIT_DEADLINE_MISSED, "stem_recovery_missed_exit", "commit", config)
        }
        // Regions decoded, stems lagging, same-arrangement dry variant available before exit.
        if (p.regionsReady && (p.usingNoStemVariant || !p.stemsReady) && plan.hasNoStemVariant && !p.rendererPrepared &&
            pos < plan.frozenExitMs - config.countdownToleranceMs
        ) {
            if (p.usingNoStemVariant) return p.toState() to emptyList()
            val updated = p.copy(
                usingNoStemVariant = true, preferNoStemVariant = true, stemsRequired = 0,
                rendererSinceMs = null, buildStartMs = null,
            ).toState()
            return updated to listOf(
                MixEffect.PrepareRenderer(plan.planId, p.generation, useNoStemVariant = true),
                MixEffect.ShowUi(uiStateFor(updated, config)),
            )
        }
        // Missing/slow PCM needs a later placement, not a new same-exit floor decode.
        tryLaterPhrase(p, plan, config)?.let { return it }
        // 3) Commit lead is not the audible start. With no later placement,
        // allow the in-flight decode/build to complete at the original anchor.
        // RegionsReady remains the only admission to a new renderer request.
        if (pos < plan.frozenExitMs - config.countdownToleranceMs) {
            return p.toState() to emptyList()
        }
        // 4) Past audible end or no eligible boundary left.
        val failed = MixState.Failed(
            FailureKind.RENDERER_PREPARE_ERROR, RefusalReason.NO_ELIGIBLE_BOUNDARY,
            "No eligible boundary remaining before audible end", p.pair, p.generation, p.djLevel, plan,
            p.btLatencyMs, p.thermalLevel, p.backgrounded, p.userPaused,
            floorAttempted = p.floorAttempted,
        )
        return failed to listOf(
            MixEffect.CancelPrepare(p.generation),
            MixEffect.Retire(DeckTarget.IN, p.generation, preserveSurvivor = true),
            emitTelemetry(failed, TelemetryEventType.MIX_FAILED, timestampMs = pos, path = ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE, reason = RefusalReason.NO_ELIGIBLE_BOUNDARY),
            MixEffect.ShowUi(uiStateFor(failed, config)),
        )
    }

    private fun tryLaterPhrase(p: PrepFields, plan: TransitionPlanV1, config: MixMachineConfig): Pair<MixState, List<MixEffect>>? {
        val pos = p.lastPositionMs
        val commitLead = config.commitLeadMs(plan.barDurationMs)
        val nextPhrase = listOfNotNull(plan.nextEligiblePhraseMs, plan.lastPhraseDownbeatMs).firstOrNull {
            it > plan.frozenExitMs && it - commitLead > pos && (p.movedNewExitMs == null || it > p.movedNewExitMs)
        } ?: return null
        val generation = p.generation + 1
        val degrade = p.preferNoStemVariant || shouldDegradeStems(p.toState())
        val moved = MixState.Moved(
            p.pair, generation, p.djLevel, plan.frozenExitMs, nextPhrase, pos, RefusalReason.COMMIT_DEADLINE_MISSED,
            p.outAnalysisLevel, p.inAnalysisLevel, preferNoStemVariant = degrade, excludedRecipeIds = p.excludedRecipeIds,
            lastPositionMs = pos, isPlaying = p.isPlaying, btLatencyMs = p.btLatencyMs, thermalLevel = p.thermalLevel,
            backgrounded = p.backgrounded, userPaused = p.userPaused, focusPaused = p.focusPaused,
            floorAttempted = p.floorAttempted || plan.isFloor,
        )
        return moved to listOf(
            MixEffect.CancelPrepare(p.generation),
            MixEffect.StartPrepare(p.pair, generation, p.djLevel, pos, nextPhrase, degrade, p.excludedRecipeIds),
            emitTelemetry(moved, TelemetryEventType.MIX_MOVED, timestampMs = pos, reason = RefusalReason.COMMIT_DEADLINE_MISSED,
                detail = "from=${plan.frozenExitMs} to=$nextPhrase"),
            MixEffect.ShowUi(uiStateFor(moved, config)),
        )
    }

    private fun onReadyTick(state: MixState.Ready, event: MixEvent.Tick, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val updated = state.copy(lastPositionMs = event.positionMs, isPlaying = event.isPlaying)
        if (updated.userPaused || updated.focusPaused || !event.isPlaying) return emitUiIfChanged(state, updated, config)
        if (event.positionMs >= updated.plan.frozenExitMs - config.countdownToleranceMs) {
            return fireReadyDirect(updated, event.positionMs, config)
        }
        val commitAtMs = updated.plan.frozenExitMs - config.commitLeadMs(updated.plan.barDurationMs)
        if (event.positionMs >= commitAtMs) {
            val cancelHero = updated.heroUpgradeOpen
            val armed = MixState.Armed(
                updated.pair, updated.generation, updated.djLevel, updated.plan, updated.plan.frozenExitMs, true,
                updated.usingNoStemVariant, event.positionMs, event.isPlaying, updated.btLatencyMs,
                updated.thermalLevel, updated.backgrounded, updated.userPaused, updated.focusPaused,
                stemsRequired = updated.stemsRequired, stemsCompleted = updated.stemsCompleted,
                excludedRecipeIds = updated.excludedRecipeIds,
                rendererTier = updated.rendererTier,
                heroUpgradeOpen = false,
                variantRevision = updated.variantRevision,
                floorAttempted = updated.floorAttempted,
            )
            return armed to buildList {
                if (cancelHero) add(MixEffect.CancelStemCompute(updated.generation))
                add(MixEffect.Arm(armed.plan.planId, armed.generation, armed.armAtMs, armed.btLatencyMs))
                add(emitTelemetry(armed, TelemetryEventType.MIX_ARMED, timestampMs = event.positionMs))
                add(MixEffect.ShowUi(uiStateFor(armed, config)))
            }
        }
        return emitUiIfChanged(state, updated, config)
    }

    private fun onArmedTick(state: MixState.Armed, event: MixEvent.Tick, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val updated = state.copy(lastPositionMs = event.positionMs, isPlaying = event.isPlaying)
        return if (canFireAt(updated.userPaused, updated.focusPaused, event.isPlaying, event.positionMs, updated.armAtMs, config)) {
            fireArmed(updated, event.positionMs, config)
        } else emitUiIfChanged(state, updated, config)
    }

    private fun onLastResortTick(state: MixState.LastResort, event: MixEvent.Tick, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val updated = state.copy(lastPositionMs = event.positionMs, isPlaying = event.isPlaying)
        if (!canFireAt(updated.userPaused, updated.focusPaused, event.isPlaying, event.positionMs, updated.targetDownbeatMs, config)) {
            return updated to emptyList()
        }
        if (updated.rendererPrepared) return fireLastResort(updated, event.positionMs, config)
        val failed = MixState.Failed(
            FailureKind.RENDERER_PREPARE_ERROR, RefusalReason.RENDERER_UNAVAILABLE,
            "Last-resort renderer preparation did not finish before downbeat", updated.pair, updated.generation,
            updated.djLevel, updated.plan, updated.btLatencyMs, updated.thermalLevel, updated.backgrounded, updated.userPaused,
        )
        return failed to listOf(
            MixEffect.CancelPrepare(updated.generation),
            MixEffect.Retire(DeckTarget.IN, updated.generation, preserveSurvivor = true),
            emitTelemetry(failed, TelemetryEventType.MIX_FAILED, timestampMs = event.positionMs, path = ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE, reason = RefusalReason.RENDERER_UNAVAILABLE),
            emitTelemetry(failed, TelemetryEventType.MIX_CLASSIC, timestampMs = event.positionMs, path = ExecutionPath.CLASSIC_RENDERER_UNAVAILABLE, reason = RefusalReason.RENDERER_UNAVAILABLE),
            MixEffect.ShowUi(uiStateFor(failed, config)),
        )
    }

    private fun onRunningTick(state: MixState.Running, event: MixEvent.Tick, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val updated = state.copy(lastPositionMs = event.positionMs, isPlaying = event.isPlaying)
        if (updated.userPaused || updated.focusPaused || !event.isPlaying) return updated to emptyList()
        val handoverAtMs = updated.plan.frozenExitMs + updated.plan.overlapDurationMs
        if (event.positionMs >= handoverAtMs) {
            val ho = MixState.HandingOver(
                updated.pair, updated.generation, updated.djLevel, updated.plan, event.positionMs, DeckTarget.IN,
                updated.pendingNextLevel, updated.btLatencyMs, updated.thermalLevel, updated.backgrounded,
                updated.userPaused, updated.focusPaused, usingNoStemVariant = updated.usingNoStemVariant,
            )
            return ho to listOf(
                MixEffect.Handover(ho.plan.planId, ho.generation),
                emitTelemetry(ho, TelemetryEventType.MIX_HANDOVER, timestampMs = event.positionMs,
                    detail = "stems=" + stemIdentity(ho.plan, ho.usingNoStemVariant)),
                MixEffect.ShowUi(uiStateFor(ho, config)),
            )
        }
        val overlap = updated.plan.overlapDurationMs.coerceAtLeast(1L)
        val pct = (((event.positionMs - updated.startedAtMs).coerceAtLeast(0L) * 100L) / overlap).toInt().coerceIn(0, 100)
        return emitUiIfChanged(state, updated.copy(progressPct = pct), config)
    }

    /** The stems the committed session carried, in the words the status line and flag report use. */
    private fun stemIdentity(plan: TransitionPlanV1, noStem: Boolean): String {
        val attached = plan.attachedStems
        return when {
            attached != null -> attached.joinToString("+") { "${it.deck.name}:${it.stem.name}" }.ifEmpty { "none" }
            noStem -> "none"
            else -> "unbuilt"
        }
    }

    private fun fireReadyDirect(s: MixState.Ready, posMs: Long, cfg: MixMachineConfig) =
        fireToRunning(s.pair, s.generation, s.djLevel, s.plan, posMs, s.usingNoStemVariant, s.btLatencyMs, s.thermalLevel, s.backgrounded, s.userPaused, s.focusPaused, if (s.usingNoStemVariant) ExecutionPath.PREPARER_NO_STEM_FALLBACK else ExecutionPath.PREPARER_FROZEN, emitArm = true, cfg)

    private fun fireArmed(s: MixState.Armed, posMs: Long, cfg: MixMachineConfig) =
        fireToRunning(s.pair, s.generation, s.djLevel, s.plan, posMs, s.usingNoStemVariant, s.btLatencyMs, s.thermalLevel, s.backgrounded, s.userPaused, s.focusPaused, if (s.usingNoStemVariant) ExecutionPath.PREPARER_NO_STEM_FALLBACK else ExecutionPath.PREPARER_FROZEN, emitArm = false, cfg)

    private fun fireLastResort(s: MixState.LastResort, posMs: Long, cfg: MixMachineConfig) =
        fireToRunning(s.pair, s.generation, s.djLevel, s.plan, posMs, true, s.btLatencyMs, s.thermalLevel, s.backgrounded, s.userPaused, s.focusPaused, ExecutionPath.LAST_RESORT_MUSICAL_EXIT, emitArm = false, cfg)

    private fun fireToRunning(
        pair: PairKey,
        generation: Long,
        djLevel: DjLevel,
        plan: TransitionPlanV1,
        positionMs: Long,
        usingNoStem: Boolean,
        btLatencyMs: Long,
        thermalLevel: ThermalLevel,
        backgrounded: Boolean,
        userPaused: Boolean,
        focusPaused: Boolean,
        path: ExecutionPath,
        emitArm: Boolean,
        config: MixMachineConfig,
    ): Pair<MixState.Running, List<MixEffect>> {
        val running = MixState.Running(
            pair, generation, djLevel, plan, startedAtMs = positionMs, lastPositionMs = positionMs, progressPct = 0,
            usingNoStemVariant = usingNoStem, isPlaying = true, survivingDeck = DeckTarget.IN, pendingNextLevel = null,
            btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded,
            userPaused = userPaused, focusPaused = focusPaused,
        )
        val effects = buildList {
            if (emitArm) {
                add(MixEffect.Arm(plan.planId, generation, plan.frozenExitMs, btLatencyMs))
            }
            add(MixEffect.Start(plan.planId, generation))
            if (emitArm) {
                add(emitTelemetry(running, TelemetryEventType.MIX_ARMED, timestampMs = positionMs, path = path))
            }
            add(emitTelemetry(running, TelemetryEventType.MIX_FIRE, timestampMs = positionMs, path = path, countdownBroken = false))
            add(MixEffect.ShowUi(uiStateFor(running, config)))
        }
        return running to effects
    }

    // ---- Shared state transformation helpers ---------------------------------------------------

    private fun startPrep(
        previous: MixState,
        newPair: PairKey,
        newLevel: DjLevel,
        positionMs: Long,
        isPlaying: Boolean,
        excludedRecipes: Set<String>,
        cancelExisting: Boolean,
        retireIncoming: Boolean,
        telemetryType: TelemetryEventType,
        config: MixMachineConfig,
        resetFloorAttempt: Boolean = false,
        telemetryDetail: String? = null,
    ): Pair<MixState, List<MixEffect>> {
        val newGen = previous.generation + 1
        val degrade = shouldDegradeStems(previous)
        val prep = MixState.Preparing(
            pair = newPair, generation = newGen, djLevel = newLevel, preferNoStemVariant = degrade,
            excludedRecipeIds = excludedRecipes, lastPositionMs = positionMs, isPlaying = isPlaying,
            btLatencyMs = previous.btLatencyMs, thermalLevel = previous.thermalLevel,
            backgrounded = previous.backgrounded, userPaused = previous.userPaused,
            floorAttempted = !resetFloorAttempt && previous.pair == newPair && previous.floorAttempted,
        )
        val effects = buildList {
            if (cancelExisting) add(MixEffect.CancelPrepare(previous.generation))
            if (retireIncoming) add(MixEffect.Retire(DeckTarget.IN, previous.generation, preserveSurvivor = true))
            add(MixEffect.StartPrepare(newPair, newGen, newLevel, positionMs, null, degrade, excludedRecipes))
            add(emitTelemetry(prep, telemetryType, timestampMs = positionMs, detail = telemetryDetail))
            add(MixEffect.ShowUi(uiStateFor(prep, config)))
        }
        return prep to effects
    }

    private fun cancelToIdle(state: MixState, reason: RefusalReason, detail: String, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val idle = toIdle(state, bumpGeneration = true)
        val effects = buildList {
            add(MixEffect.CancelPrepare(state.generation))
            if (needsIncomingRetire(state)) add(MixEffect.Retire(DeckTarget.IN, state.generation, preserveSurvivor = true))
            add(emitTelemetry(state, TelemetryEventType.MIX_REFUSED, reason = reason, detail = detail))
            add(MixEffect.ShowUi(uiStateFor(idle, config)))
        }
        return idle to effects
    }

    private fun retireOutToDone(
        state: MixState,
        pair: PairKey,
        generation: Long,
        djLevel: DjLevel,
        pendingNextLevel: DjLevel?,
        plan: TransitionPlanV1,
        positionMs: Long,
        config: MixMachineConfig,
        detail: String? = "user_seek",
        naturalHandover: Boolean = false,
    ): Pair<MixState, List<MixEffect>> {
        val done = MixState.Done(
            pair, generation, pendingNextLevel ?: djLevel, plan,
            state.btLatencyMs, state.thermalLevel, state.backgrounded, state.userPaused,
        )
        return done to listOf(
            MixEffect.Retire(
                DeckTarget.OUT, generation, preserveSurvivor = true,
                naturalHandover = naturalHandover,
            ),
            emitTelemetry(done, TelemetryEventType.MIX_DONE, timestampMs = positionMs, path = ExecutionPath.PREPARER_FROZEN, detail = detail),
            MixEffect.ShowUi(uiStateFor(done, config)),
        )
    }

    private fun retireSurvivorToIdle(state: MixState, nextLevel: DjLevel, posMs: Long, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val idle = toIdle(state, bumpGeneration = true, overrideLevel = nextLevel)
        return idle to listOf(
            MixEffect.Retire(DeckTarget.OUT, state.generation, preserveSurvivor = true),
            emitTelemetry(state, TelemetryEventType.MIX_DONE, timestampMs = posMs, detail = "user_skip"),
            MixEffect.ShowUi(uiStateFor(idle, config)),
        )
    }

    private fun applyStemDegradation(state: MixState, detail: String, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val p = asPrep(state)
        if (p != null) {
            val degraded = p.copy(preferNoStemVariant = true)
            val plan = degraded.plan
            startStemRecovery(degraded, true, detail, config)?.let { return it }
            if (plan != null && !plan.requiresRankedStemRecovery() && degraded.regionsReady && !degraded.stemsReady &&
                !degraded.rendererPrepared && plan.hasNoStemVariant && !degraded.usingNoStemVariant
            ) {
                val noStem = degraded.copy(
                    usingNoStemVariant = true, stemsRequired = 0, rendererSinceMs = null, buildStartMs = null,
                ).toState()
                return noStem to listOf(
                    MixEffect.PrepareRenderer(plan.planId, p.generation, useNoStemVariant = true),
                    emitTelemetry(noStem, TelemetryEventType.MIX_THERMAL_DEGRADED, detail = detail),
                    MixEffect.ShowUi(uiStateFor(noStem, config)),
                )
            }
            val next = degraded.toState()
            return next to listOf(emitTelemetry(next, TelemetryEventType.MIX_THERMAL_DEGRADED, detail = detail))
        }
        return if (state is MixState.Ready) {
            state to listOf(emitTelemetry(state, TelemetryEventType.MIX_THERMAL_DEGRADED, detail = detail))
        } else state to emptyList()
    }

    private fun applyPauseFlags(
        state: MixState,
        setUserPaused: Boolean?,
        setFocusPaused: Boolean?,
        isPlaying: Boolean,
        byUser: Boolean,
    ): Pair<MixState, List<MixEffect>> {
        val nextUser = setUserPaused ?: state.userPaused
        val nextFocus = setFocusPaused ?: stateFocusPaused(state)
        val next = when (state) {
            is MixState.Idle -> state.copy(userPaused = nextUser)
            is MixState.Done -> state.copy(userPaused = nextUser)
            is MixState.Suspended -> state.copy(userPaused = nextUser)
            is MixState.Failed -> state.copy(userPaused = nextUser)
            is MixState.Preparing -> state.copy(userPaused = nextUser, focusPaused = nextFocus, isPlaying = isPlaying)
            is MixState.Ready -> state.copy(userPaused = nextUser, focusPaused = nextFocus, isPlaying = isPlaying)
            is MixState.Armed -> state.copy(userPaused = nextUser, focusPaused = nextFocus, isPlaying = isPlaying)
            is MixState.Moved -> state.copy(userPaused = nextUser, focusPaused = nextFocus, isPlaying = isPlaying)
            is MixState.LastResort -> state.copy(userPaused = nextUser, focusPaused = nextFocus, isPlaying = isPlaying)
            is MixState.Running -> state.copy(userPaused = nextUser, focusPaused = nextFocus, isPlaying = isPlaying)
            is MixState.HandingOver -> state.copy(userPaused = nextUser, focusPaused = nextFocus)
        }
        if (state.stateKind !in ACTIVE_NON_TERMINAL) return next to emptyList()
        val fx = if (isPlaying) MixEffect.ResumeSync(state.generation) else MixEffect.PauseSync(state.generation, byUser = byUser)
        return next to listOf(fx)
    }

    private fun updateEnv(
        state: MixState,
        btLatencyMs: Long = state.btLatencyMs,
        thermalLevel: ThermalLevel = state.thermalLevel,
        backgrounded: Boolean = state.backgrounded,
    ): MixState = when (state) {
        is MixState.Idle -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Preparing -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Ready -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Armed -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Running -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.HandingOver -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Done -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Moved -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.LastResort -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Suspended -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
        is MixState.Failed -> state.copy(btLatencyMs = btLatencyMs, thermalLevel = thermalLevel, backgrounded = backgrounded)
    }

    private fun emitUiIfChanged(prev: MixState, next: MixState, config: MixMachineConfig): Pair<MixState, List<MixEffect>> {
        val nextUi = uiStateFor(next, config)
        return if (uiStateFor(prev, config) != nextUi) next to listOf(MixEffect.ShowUi(nextUi)) else next to emptyList()
    }

    private fun toIdle(state: MixState, bumpGeneration: Boolean, overrideLevel: DjLevel = state.djLevel): MixState.Idle =
        MixState.Idle(
            generation = if (bumpGeneration) state.generation + 1 else state.generation,
            djLevel = overrideLevel, btLatencyMs = state.btLatencyMs, thermalLevel = state.thermalLevel,
            backgrounded = state.backgrounded, userPaused = state.userPaused,
        )

    private fun emitTelemetry(
        state: MixState,
        eventType: TelemetryEventType,
        timestampMs: Long = statePositionMs(state),
        path: ExecutionPath? = null,
        reason: RefusalReason? = null,
        detail: String? = null,
        countdownBroken: Boolean? = null,
    ): MixEffect.Emit = MixEffect.Emit(
        MixTelemetryV3(
            timestampMs = timestampMs, eventType = eventType, planId = state.plan?.planId, generation = state.generation,
            state = state.stateKind.name, outId = state.pair?.outTrackId.orEmpty(), inId = state.pair?.inTrackId.orEmpty(),
            djLevel = state.djLevel, path = path, recipeId = state.plan?.recipeId, countdownBroken = countdownBroken,
            reason = reason, detail = if (state.plan?.isFloor == true &&
                eventType !in setOf(TelemetryEventType.MIX_FAILED, TelemetryEventType.MIX_CLASSIC, TelemetryEventType.MIX_REFUSED))
                "route=FLOOR" + (detail?.let { "|$it" } ?: "") else detail,
        ),
    )

    private fun canFireAt(userPaused: Boolean, focusPaused: Boolean, isPlaying: Boolean, positionMs: Long, targetMs: Long, cfg: MixMachineConfig): Boolean =
        !userPaused && !focusPaused && isPlaying && positionMs >= targetMs - cfg.countdownToleranceMs

    private fun needsIncomingRetire(state: MixState): Boolean =
        state is MixState.Armed || state is MixState.Ready || (state is MixState.LastResort && state.rendererPrepared)

    private fun shouldDegradeStems(state: MixState): Boolean =
        state.backgrounded || state.thermalLevel.requiresStemDegradation

    private fun pendingOrCurrentLevel(state: MixState): DjLevel =
        (state as? MixState.Running)?.pendingNextLevel ?: (state as? MixState.HandingOver)?.pendingNextLevel ?: state.djLevel

    private fun statePositionMs(state: MixState): Long = when (state) {
        is MixState.Preparing -> state.lastPositionMs
        is MixState.Ready -> state.lastPositionMs
        is MixState.Armed -> state.lastPositionMs
        is MixState.Running -> state.lastPositionMs
        is MixState.HandingOver -> state.lastPositionMs
        is MixState.Moved -> state.lastPositionMs
        is MixState.LastResort -> state.lastPositionMs
        else -> 0L
    }

    private fun stateIsPlaying(state: MixState): Boolean = when (state) {
        is MixState.Preparing -> state.isPlaying
        is MixState.Ready -> state.isPlaying
        is MixState.Armed -> state.isPlaying
        is MixState.Running -> state.isPlaying
        is MixState.Moved -> state.isPlaying
        is MixState.LastResort -> state.isPlaying
        else -> true
    }

    private fun stateFocusPaused(state: MixState): Boolean = when (state) {
        is MixState.Preparing -> state.focusPaused
        is MixState.Ready -> state.focusPaused
        is MixState.Armed -> state.focusPaused
        is MixState.Running -> state.focusPaused
        is MixState.HandingOver -> state.focusPaused
        is MixState.Moved -> state.focusPaused
        is MixState.LastResort -> state.focusPaused
        else -> false
    }

    private const val SCRUB_EXIT_GUARD_MS = 1_500L
    private const val STEM_DEGRADE_LEAD_MS = 6_000L

    private val ACTIVE_PREP_OR_ARMED = setOf(
        MixStateKind.PREPARING, MixStateKind.READY, MixStateKind.ARMED, MixStateKind.MOVED, MixStateKind.LAST_RESORT,
    )

    private val ACTIVE_NON_TERMINAL = ACTIVE_PREP_OR_ARMED + setOf(MixStateKind.RUNNING, MixStateKind.HANDING_OVER)
}
