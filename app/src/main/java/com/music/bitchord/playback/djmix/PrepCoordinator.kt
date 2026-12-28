package com.music.bitchord.playback.djmix

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.djmix.prep.QueueOccurrence
import com.music.bitchord.djmix.core.planner.UpcomingTrackSummary
import com.music.bitchord.playback.smart.AudioCriticalWindow
import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.CountdownStabilizer
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.shouldDeclineToMix
import com.music.bitchord.playback.smart.PhraseScript
import com.music.bitchord.playback.smart.TransitionMoves
import com.music.bitchord.playback.smart.DeckBudget
import com.music.bitchord.playback.smart.RetireGuard
import com.music.bitchord.playback.smart.SeekAction
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToLong
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.isSelfTransition
import com.music.bitchord.playback.shouldBailOnTransition
import com.music.bitchord.playback.MixDebug


/** State observed or updated by [PrepCoordinator]; all access stays on the controller thread. */
@OptIn(UnstableApi::class)
internal interface PrepCoordinatorHost : CoordinatorCallbacks {
    val active: () -> ExoPlayer
    var activeMachineGeneration: Long
    val analysisFor: (MediaItem) -> TrackAnalysis
    var analysisReplanJob: Job?
    var blendArmLeadMs: Long
    var classicFallbackReason: String
    var classicHandledGeneration: Long
    val countdownStabilizer: CountdownStabilizer
    val deckTiming: DeckTiming
    var handedOff: Boolean
    var hardWatchdogCooldownUntil: Long
    var hardWatchdogTriggeredPair: String?
    var heldAtEnd: ExoPlayer?
    var incoming: ExoPlayer?
    var lastArmDeathKey: String?
    var lastDispatchedPairKey: PairKey?
    var lastEmittedPlanVerdict: String?
    var lastFallbackLogKey: String?
    var lastPlayWhenReadyChangeReason: Int
    var lastRejectedLogKey: String?
    var lastSmartPlan: TransitionPlan?
    var lastSmartPlanStartMs: Long
    var listeningTo: ExoPlayer?
    var loopBuildStartedAtMs: Long
    var loopInItem: MediaItem?
    var loopIncomingStarted: Boolean
    var loopPlanKey: String?
    var loopPlanned: LoopMix.Plan?
    val loopPortOf: (ExoPlayer) -> LoopMixPort?
    val loopRegionCached: (String, Int, Double, Double) -> Boolean
    var loopScript: PhraseScript?
    var loopSession: LoopMixSession?
    var loopSuppressedPair: String?
    var loopSuppressedUntil: Long
    var loopTarget: LoopMix.Plan?
    var loopTargetStartMs: Long
    val lyricSpans: java.util.concurrent.ConcurrentHashMap<String, LyricSpans>
    val mixExecutor: MixExecutor
    var nativeBinding: NativeBinding?
    var outgoing: ExoPlayer?
    var outgoingItemIndex: Int
    val pairPreparer: com.music.bitchord.playback.djmix.PairPreparer?
    val phaseName: String
    var pinnedCatchUpKey: String?
    var pinnedCatchUpPlan: TransitionPlan?
    var planGeneration: Long
    var plannedNextId: String?
    var primedKey: String?
    var primedSession: LoopMixSession?
    val scope: CoroutineScope
    var scrubEpoch: Long
    var scrubSettledAtMs: Long
    var shownCountdownKey: String?
    var shownLoopStartMs: Long
    var smartFadeActive: Boolean
    val standby: () -> ExoPlayer
    var straightPreparedPair: com.music.bitchord.playback.djmix.PreparedPair?
    val tempoEngine: EaseTempoEngine
    var terminalRecorded: Boolean
    val versionSwapActive: () -> Boolean
    var watchdogFired: Boolean
}

/**
 * Where the ExoPlayer playback threads are right now, for a `mix.error` that
 * carries a [StuckPlayerException]. That error says a deck reported playing
 * while its position did not move for the whole timeout; the position cannot
 * say whether the thread that feeds the sink was blocked on a lock, waiting for
 * the sink to drain, or running flat out, and which of those it was decides
 * where the fix belongs. Read only on that error, never on a healthy path.
 */
private fun playbackThreadStacks(): String =
    Thread.getAllStackTraces().entries
        .filter { it.key.name.startsWith("ExoPlayer:Playback") }
        .joinToString(" || ") { (thread, frames) ->
            "${thread.name} ${thread.state}: " + frames.take(14).joinToString(" < ")
        }
        .take(3000)

/** Coordinates preparation requests and controller-thread player and executor callbacks. */
@MainThread
@OptIn(UnstableApi::class)
internal class PrepCoordinator(
    private val host: PrepCoordinatorHost,
    private val callbackAdmission: () -> Boolean = { true },
) {
    private var incomingPreparedAt = 0L

    /** Last terminal mix failure for a pair, so a failure can be retried instead of dooming it. */
    private var failedPairKey: String? = null
    private var failedPairAtMs = 0L
    private var failedPairAttempts = 0

    private var prepListener: Player.Listener? = null

    fun notePrep(player: ExoPlayer) {
        with(host) {
            prepListener?.let { previous ->
                runCatching { player.removeListener(previous) }
            }
            incomingPreparedAt = nowMs()
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!callbackAdmission()) return
                    if (playbackState != Player.STATE_READY || incomingPreparedAt == 0L) return
                    val prep = nowMs() - incomingPreparedAt
                    incomingPreparedAt = 0L
                    blendArmLeadMs = com.music.bitchord.playback.smart.PrepLead.next(blendArmLeadMs, prep)
                    player.removeListener(this)
                    if (prepListener === this) prepListener = null
                }
            }
            prepListener = listener
            player.addListener(listener)
        }
    }

    fun toCoreLevel(level: com.music.bitchord.playback.smart.choreo.DjLevel): CoreDjLevel = with(host) {
        when (level) {
            com.music.bitchord.playback.smart.choreo.DjLevel.SUBTLE -> CoreDjLevel.SUBTLE
            com.music.bitchord.playback.smart.choreo.DjLevel.CLUB -> CoreDjLevel.CLUB
            com.music.bitchord.playback.smart.choreo.DjLevel.FESTIVAL -> CoreDjLevel.FESTIVAL
        }
    }

    fun toChoreoLevel(level: CoreDjLevel): com.music.bitchord.playback.smart.choreo.DjLevel = with(host) {
        when (level) {
            CoreDjLevel.SUBTLE -> com.music.bitchord.playback.smart.choreo.DjLevel.SUBTLE
            CoreDjLevel.CLUB -> com.music.bitchord.playback.smart.choreo.DjLevel.CLUB
            CoreDjLevel.FESTIVAL -> com.music.bitchord.playback.smart.choreo.DjLevel.FESTIVAL
        }
    }

    fun isNativeRendererAvailable(player: ExoPlayer): Boolean {
        with(host) {
            val outPort = loopPortOf(player) ?: return false
            if (!LoopMixRenderer.available || !outPort.supportsLoopMix) return false
            return loopPortOf(standby()) != null
        }
    }

    fun nativeUnavailabilityReason(player: ExoPlayer): String {
        with(host) {
            val outPort = loopPortOf(player)
            return when {
                !LoopMixRenderer.available -> "no renderer"
                outPort == null -> "no output port"
                !outPort.supportsLoopMix -> "this output can't take it"
                loopPortOf(standby()) == null -> "no standby sink"
                else -> "renderer_unavailable"
            }
        }
    }

    val mixDeckAdapter: MixDeckAdapter = with(host) { object : MixDeckAdapter {
        override fun startPrepare(
            pair: PairKey,
            generation: Long,
            djLevel: CoreDjLevel,
            positionMs: Long,
            minExitMs: Long?,
            preferNoStemVariant: Boolean,
            excludedRecipeIds: Set<String>,
        ) {
            startPrepareRequest(pair, generation, djLevel, positionMs, minExitMs, preferNoStemVariant, excludedRecipeIds, null)
        }

        override fun startFloorPrepare(request: com.music.bitchord.djmix.core.machine.MixEffect.StartPrepare) {
            startPrepareRequest(request.pair, request.generation, request.djLevel, request.positionMs,
                request.minExitMs, true, request.excludedRecipeIds, request.floorFrom)
        }

        override fun startStemRecovery(request: com.music.bitchord.djmix.core.machine.MixEffect.StartPrepare) {
            startPrepareRequest(request.pair, request.generation, request.djLevel, request.positionMs,
                request.minExitMs, request.preferNoStemVariant, request.excludedRecipeIds, request.floorFrom, request.stemRecoveryFrom)
        }

        private fun startPrepareRequest(
            pair: PairKey, generation: Long, djLevel: CoreDjLevel, positionMs: Long,
            minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>,
            floorFrom: TransitionPlanV1?,
            stemRecoveryFrom: TransitionPlanV1? = null,
        ) {
            // The machine can emit StartPrepare from an event dispatched on a worker lane (a floor or stem
            // recovery after a render-lane refusal). prepRequestFor reads the player, so that threw
            // "Player is accessed on the wrong thread" (vc144 M6, gen 7, thread djmix-render-build) and the
            // prepare was lost. Run it on the player's thread; a generation that moved on meanwhile drops it.
            this@PrepCoordinator.onControllerThread {
                startPrepareOnPlayerThread(pair, generation, djLevel, positionMs, minExitMs, preferNoStemVariant,
                    excludedRecipeIds, floorFrom, stemRecoveryFrom)
            }
        }

        private fun startPrepareOnPlayerThread(
            pair: PairKey, generation: Long, djLevel: CoreDjLevel, positionMs: Long,
            minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>,
            floorFrom: TransitionPlanV1?,
            stemRecoveryFrom: TransitionPlanV1?,
        ) {
            activeMachineGeneration = generation
            classicFallbackReason = ""
            lastSmartPlan = null
            lastSmartPlanStartMs = 0L
            AppSettings.smartTransitionWindow.value = null
            val preparer = pairPreparer
            if (preparer == null) {
                abandonUnserviceablePrepare(generation, RefusalReason.RENDERER_UNAVAILABLE, "preparer_missing")
                return
            }
            val player = runCatching { active() }.getOrNull()
            if (player == null) {
                abandonUnserviceablePrepare(generation, RefusalReason.RENDERER_UNAVAILABLE, "player_missing")
                return
            }
            val baseReq = this@PrepCoordinator.prepRequestFor(player, djLevelOverride = this@PrepCoordinator.toChoreoLevel(djLevel))
            if (baseReq == null) {
                // `prepRequestFor` refuses self-pairs, repeat-one, party, bit-perfect and
                // version swaps. The machine has already entered PREPARING for this generation, so a
                // silent return here is exactly how a self-pair stayed "Preparing" for 89s until the
                // near-EOF watchdog. Terminate it truthfully instead.
                abandonUnserviceablePrepare(generation, RefusalReason.QUEUE_CHANGED, "prep_request_refused")
                return
            }
            if (baseReq.outTrack.id != pair.outTrackId || baseReq.inTrack.id != pair.inTrackId) {
                abandonUnserviceablePrepare(generation, RefusalReason.QUEUE_CHANGED, "prep_pair_mismatch")
                return
            }
            val excluded = excludedRecipeIds.mapNotNull {
                com.music.bitchord.playback.smart.choreo.RecipeId.fromCode(it)
            }.toSet()
            preparer.trigger(
                baseReq.copy(
                    positionSec = positionMs.coerceAtLeast(0L) / 1000.0,
                    minExitMs = minExitMs,
                    preferNoStemVariant = preferNoStemVariant,
                    excludedRecipes = excluded,
                    excludedRecipeIds = excludedRecipeIds.toSet(),
                    machineGeneration = generation,
                    occurrenceToken = pair.occurrenceToken,
                    floorFrom = floorFrom,
                    stemRecoveryFrom = stemRecoveryFrom,
                    mixEnergy = (floorFrom ?: stemRecoveryFrom)?.mixEnergy ?: baseReq.mixEnergy,
                ),
                force = true,
            )
        }

        override fun cancelStemCompute(generation: Long) {
            if (pairPreparer?.state?.value?.generation == generation) pairPreparer?.cancelStemCompute()
        }

        override fun prepareTieredRenderer(
            planId: String,
            generation: Long,
            useNoStemVariant: Boolean,
            tier: com.music.bitchord.djmix.core.machine.RendererTier?,
        ) {
            submitRenderer(planId, generation, useNoStemVariant, tier)
        }

        override fun cancelPrepare(generation: Long) {
            val cur = pairPreparer?.state?.value
            if (cur != null && cur.generation == generation) {
                pairPreparer?.cancelPreparation(generation)
            }
            if (isIdle()) {
                discardPrime()
            }
        }

        /**
         * Terminalizes a generation the adapter cannot service. `PrepAbandoned` is generation
         * scoped, so it can only terminate the generation that actually failed to start.
         */
        private fun abandonUnserviceablePrepare(generation: Long, reason: RefusalReason, detail: String) {
            mixExecutor.dispatch(MixEvent.PrepAbandoned(generation = generation, reason = reason, detail = detail))
        }

        override fun prepareRendererOffThread(planId: String, generation: Long, useNoStemVariant: Boolean) {
            submitRenderer(planId, generation, useNoStemVariant, null)
        }

        private fun submitRenderer(
            planId: String,
            generation: Long,
            useNoStemVariant: Boolean,
            tier: com.music.bitchord.djmix.core.machine.RendererTier?,
        ) {
            val preparer = pairPreparer ?: return
            val player = runCatching { active() }.getOrNull()
            if (player != null && !this@PrepCoordinator.isNativeRendererAvailable(player)) {
                val reason = this@PrepCoordinator.nativeUnavailabilityReason(player)
                classicFallbackReason = reason
                AutomixTelemetry.event(
                    "mix.classic.reason",
                    mapOf("reason" to reason, "planId" to planId, "generation" to generation, "stage" to "prepare"),
                )
                mixExecutor.dispatch(
                    MixEvent.RendererBuildRefused(generation, reason, planId = planId,
                        variantRevision = preparer.state.value?.takeIf { it.transitionPlanV1?.planId == planId }?.variantRevision,
                        tier = tier),
                )
                return
            }
            preparer.prepareRendererOffThread(planId, generation, useNoStemVariant, tier)
        }

        override fun armTransition(planId: String, generation: Long, atMs: Long, btLatencyOffsetMs: Long) {
            this@PrepCoordinator.armFromExecutor(planId, generation, atMs)
        }

        override fun disarmTransition(planId: String, generation: Long) = onControllerThread {
            val current = mixExecutor.currentState()
            val session = loopSession
            if (current is MixState.Ready && current.plan.planId == planId && current.generation == generation &&
                isLoopArming() && session?.preparationGeneration == generation && session.planId == planId
            ) {
                session.outPort?.disarm()
                session.inPort?.disarm()
            }
        }

        override fun startTransition(planId: String, generation: Long) {
            this@PrepCoordinator.startFromExecutor(planId, generation)
        }

        override fun pauseBothInSync(generation: Long, byUser: Boolean) = onControllerThread {
            val out = outgoing ?: runCatching { active() }.getOrNull()
            val into = incoming
            out?.playWhenReady = false
            into?.playWhenReady = false
        }

        override fun resumeBothInSync(generation: Long) = onControllerThread {
            val out = outgoing
            val into = incoming
            if (handedOff) {
                into?.playWhenReady = true
                out?.playWhenReady = true
            } else if (out != null && into != null) {
                out.playWhenReady = true
                if (loopIncomingStarted || isFading()) {
                    into.playWhenReady = true
                }
            } else {
                runCatching { active().playWhenReady = true }
            }
        }

        override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean) =
            retireDeck(deck, generation, preserveSurvivor, naturalHandover = false)

        override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean, naturalHandover: Boolean) {
            if (!preserveSurvivor) return
            onControllerThread {
                when {
                    isLoopArming() || isLoopRunning() -> {
                        if (deck == DeckTarget.OUT && handedOff && naturalHandover) {
                            finishLoop()
                        } else {
                            loopBail(
                                "executor-retire-${deck.name.lowercase()}",
                                settle = false,
                                preserveSeek = true,
                                deferDisarm = handedOff,
                            )
                        }
                    }
                    isArming() -> cancelArming("executor-retire-${deck.name.lowercase()}")
                    isFading() -> bail(force = true)
                }
            }
        }

        override fun completeHandover(planId: String, generation: Long) = onControllerThread {
            val out = outgoing
            val into = incoming
            if (out != null && into != null && !handedOff) {
                if (isLoopRunning()) {
                    val session = loopSession
                    val now = System.nanoTime()
                    val m = session?.mixSeconds(now, out.isPlaying)
                    if (session != null && m != null && m >= session.clock.adoptionAt &&
                        session.outPort?.interrupted != true && session.canAdoptIncomingPlayer(into, loopIncomingStarted, now)
                    ) {
                        handOff(out, into, m, session.clock.releaseAt)
                    }
                } else if (isFading()) {
                    handOff(out, into)
                }
            }
        }
    }
    }

    fun onControllerThread( block: () -> Unit) {
        with(host) {
            if (!callbackAdmission()) return
            val admittedGeneration = mixExecutor.currentState().generation
            fun invokeIfCurrent() {
                if (callbackAdmission() && mixExecutor.currentState().generation == admittedGeneration) block()
            }
            val looperThread = runCatching { active().applicationLooper.thread }.getOrNull()
            if (looperThread == null || Thread.currentThread() === looperThread) {
                invokeIfCurrent()
            } else {
                scope.launch { invokeIfCurrent() }
            }
        }
    }

    fun armFromExecutor(planId: String, generation: Long, atMs: Long) = with(host) {
        onControllerThread {
            if (!AppSettings.smartFadeEnabled.value || mixingHeld() ||
                BitPerfectOutput.status.value.active || versionSwapActive()
            ) return@onControllerThread
            val retainedSession = loopSession?.takeIf { it.preparationGeneration == generation && it.planId == planId }
            if (isLoopArming() && retainedSession != null) {
                loopTargetStartMs = atMs.coerceAtLeast(0L)
                val outPort = retainedSession.outPort
                val inPort = retainedSession.inPort
                if (outPort != null && inPort != null && outPort.outArm == null) {
                    val player = active()
                    deckTiming.deadlineMs = DeckBudget.deadlineMs(nowMs(), player.isPlaying, loopTargetStartMs, player.currentPosition)
                    if (!retainedSession.rearmIncoming(inPort)) return@onControllerThread
                    retainedSession.attach(outPort, inPort)
                }
                return@onControllerThread
            }
            if (!isIdle() && !isLoopArming()) return@onControllerThread
            val player = runCatching { active() }.getOrNull() ?: return@onControllerThread
            if (!this@PrepCoordinator.isNativeRendererAvailable(player)) {
                val reason = this@PrepCoordinator.nativeUnavailabilityReason(player)
                classicFallbackReason = reason
                AutomixTelemetry.event(
                    "mix.classic.reason",
                    mapOf("reason" to reason, "planId" to planId, "generation" to generation, "stage" to "arm"),
                )
                mixExecutor.dispatch(MixEvent.RendererError(FailureKind.RENDERER_PREPARE_ERROR, reason, recoverable = false))
                return@onControllerThread
            }
            val currentItem = player.currentMediaItem ?: return@onControllerThread
            val nextIndex = player.nextMediaItemIndex
            if (nextIndex == C.INDEX_UNSET || nextIndex >= player.mediaItemCount) return@onControllerThread
            val nextItem = player.getMediaItemAt(nextIndex)
            val outPort = loopPortOf(player) ?: return@onControllerThread
            val into = standby()
            val inPort = loopPortOf(into) ?: return@onControllerThread
            if (player === into) return@onControllerThread
            val sampleRate = outPort.sampleRate
            if (sampleRate <= 0) return@onControllerThread

            val preparer = pairPreparer ?: return@onControllerThread
            val pair = preparer.frozen(currentItem.mediaId, nextItem.mediaId, generation)
                ?.takeIf { it.transitionPlanV1?.planId == planId }
                ?: preparer.snapshotFor(currentItem.mediaId, nextItem.mediaId)?.takeIf {
                    it.generation == generation && it.plan != null && it.transitionPlanV1?.planId == planId
                }
                ?: run {
                    mixExecutor.dispatch(
                        MixEvent.RendererError(
                            FailureKind.RENDERER_PREPARE_ERROR,
                            "frozen_pair_missing",
                            recoverable = false,
                        ),
                    )
                    return@onControllerThread
                }
            val plan = pair.plan ?: return@onControllerThread
            val mState = mixExecutor.currentState()
            val wantNoStem = when (mState) {
                is MixState.Armed -> mState.usingNoStemVariant
                is MixState.Ready -> mState.usingNoStemVariant
                is MixState.LastResort -> true
                else -> pair.useNoStemVariant
            }
            var armRefusal: String? = null
            val session = preparer.consumePreparedSession(currentItem.mediaId, nextItem.mediaId, generation, wantNoStem,
                expectedPlanId = planId)
                ?: preparer.consumePreparedSession(currentItem.mediaId, nextItem.mediaId, generation, !wantNoStem,
                    expectedPlanId = planId)
                ?: loopSession?.takeIf { it.preparationGeneration == generation && it.planId == planId }
                ?: preparer.prepareRenderer(pair, useNoStemVariant = wantNoStem, onRefusal = { armRefusal = it })
            if (session == null) {
                // "session" is the verified native renderer, not the listening/analysis session.
                // Keep the wire reason stable, but retain the actual refusal for the next flag.
                AutomixTelemetry.event("mix.arm.session_missing", mapOf(
                    "generation" to generation, "planId" to planId,
                    "pairGeneration" to pair.generation, "pairPlanId" to pair.transitionPlanV1?.planId,
                    "prepState" to pair.state.name, "preparedPresent" to (pair.preparedSession != null),
                    "preparedNoStem" to pair.preparedSessionNoStem, "wantedNoStem" to wantNoStem,
                    "outPcmPresent" to (pair.outRegion != null), "inPcmPresent" to (pair.inRegion != null),
                    "refusal" to (armRefusal ?: "prepared_renderer_not_claimable"),
                ))
                mixExecutor.dispatch(
                    MixEvent.RendererError(
                        FailureKind.RENDERER_PREPARE_ERROR,
                        "arm_session_null",
                        recoverable = false,
                    ),
                )
                return@onControllerThread
            }

            val durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: (pair.outAnalysis?.duration?.times(1000.0))?.roundToLong()
                ?: 0L
            val nextDurationMs = nextItemDurationMs(nextIndex, nextItem)
            rememberLoopPair(
                currentItem, nextItem,
                pair.outAnalysis ?: analysisFor(currentItem),
                pair.inAnalysis ?: analysisFor(nextItem),
                durationMs, nextDurationMs,
            )
            discardPrime()
            tempoEngine.endEase(clickless = false)
            MixDebug.reset()
            onLoopArming()
            smartFadeActive = true
            handedOff = false
            outgoing = player
            incoming = into
            outgoingItemIndex = player.currentMediaItemIndex
            loopPlanned = plan
            loopPlanKey = "${currentItem.mediaId}->${nextItem.mediaId}|${plan.out.loopStart}"
            loopTarget = plan
            loopTargetStartMs = atMs.coerceAtLeast(0L)
            loopScript = pair.phraseScript
            holdAtEnd(player)
            deckTiming.clear()
            deckTiming.deadlineMs = DeckBudget.deadlineMs(nowMs(), player.isPlaying, loopTargetStartMs, player.currentPosition)
            loopBuildStartedAtMs = 0L
            val context = ensureOpportunity(currentItem.mediaId, nextItem.mediaId)
            val revision = reviseRoute(plan)
            val coarseDecline = shouldDeclineToMix(
                pair.outAnalysis ?: analysisFor(currentItem),
                pair.inAnalysis ?: analysisFor(nextItem),
            )
            nativeBinding = NativeBinding(context, revision, generation.toInt(), coarseDecline)
            armLoop(session, player, into, nextIndex, outPort, inPort)
        }
    }

    fun startFromExecutor(planId: String, generation: Long) = with(host) {
        onControllerThread {
            if (isLoopRunning() && loopSession?.preparationGeneration == generation && loopSession?.planId == planId) return@onControllerThread
            if (loopSession == null || loopSession?.preparationGeneration != generation || loopSession?.planId != planId) {
                val targetAtMs = mixExecutor.currentState().plan?.let {
                    (it.lastPhraseDownbeatMs ?: it.frozenExitMs)
                } ?: runCatching { active().currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                this@PrepCoordinator.armFromExecutor(planId, generation, targetAtMs)
            }
            val session = loopSession ?: return@onControllerThread
            val out = outgoing ?: return@onControllerThread
            val outPort = session.outPort
            if (outPort != null && !outPort.tookOver && isLoopArming()) {
                Log.d(TAG, "executor Start planId=$planId gen=$generation pos=${out.currentPosition}ms tookOver=${outPort.tookOver}")
            }
        }
    }

    val listener: Player.Listener = with(host) { object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (!callbackAdmission()) return
            val incomingPort = listeningTo?.let { loopPortOf(it) }
            val sameOccurrence = oldPosition.mediaItemIndex == newPosition.mediaItemIndex &&
                oldPosition.windowUid == newPosition.windowUid && reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION
            if (!sameOccurrence && reason != Player.DISCONTINUITY_REASON_SEEK) {
                incomingPort?.cancelCompletedIncomingHandover()
            }
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                // The port already tracks the exact, single-use correction for
                // this deck. A real scrub immediately afterwards must replan.
                if (incomingPort?.onIncomingSeek(newPosition.positionMs * 1000L, sameOccurrence) == true) {
                    AutomixTelemetry.event(
                        "mix.seek",
                        mapOf(
                            "phase" to phaseName,
                            "positionBeforeMs" to oldPosition.positionMs,
                            "positionAfterMs" to newPosition.positionMs,
                            "action" to "handover-suppressed",
                            "planAgeMs" to planAgeMs(nowMs()),
                            "origin" to AutomixTelemetry.recentSeekOrigin(),
                        ),
                    )
                    return
                }
                val now = nowMs()
                val tookOver = loopSession?.outPort?.tookOver == true
                val seekPhase = seekPhase(tookOver)
                val sameMediaItem = oldPosition.mediaItemIndex == newPosition.mediaItemIndex
                val mState = mixExecutor.currentState()
                val sameItemPlayer = if (sameMediaItem) active() else null
                val matchingPair = sameItemPlayer?.let { player ->
                    val curId = player.currentMediaItem?.mediaId
                    val nextIdx = player.nextMediaItemIndex
                    val nextId = if (nextIdx in 0 until player.mediaItemCount) player.getMediaItemAt(nextIdx).mediaId else null
                    curId != null && nextId != null &&
                        mState.pair?.outTrackId == curId && mState.pair?.inTrackId == nextId
                } == true
                val preAudible = seekPhase == SeekAction.Phase.IDLE || seekPhase == SeekAction.Phase.LOOP_ARMING
                val seek = MixEvent.UserSeek(newPosition.positionMs, transitionAudible = !preAudible)
                if (matchingPair && preAudible && oldPosition.positionMs != newPosition.positionMs &&
                    MixMachine.preservesPreparationOnSeek(mState, seek)
                ) {
                    mixExecutor.dispatch(seek)
                    return
                }
                val crossedExitGuard = matchingPair && preAudible && oldPosition.positionMs != newPosition.positionMs &&
                    MixMachine.preservesPreparationOnSeek(mState, MixEvent.UserSeek(oldPosition.positionMs))
                if (!crossedExitGuard && SeekAction.shouldIgnoreSeek(seekPhase, oldPosition.positionMs, newPosition.positionMs, sameMediaItem)) {
                    AutomixTelemetry.event(
                        "mix.seek",
                        mapOf(
                            "phase" to phaseName,
                            "positionBeforeMs" to oldPosition.positionMs,
                            "positionAfterMs" to newPosition.positionMs,
                            "action" to "spurious-ignored",
                            "planAgeMs" to planAgeMs(now),
                            "origin" to AutomixTelemetry.recentSeekOrigin(),
                        ),
                    )
                    return
                }
                val action = SeekAction.decide(
                    seekPhase,
                    appSettingsMarkerShown() || shownCountdownKey != null,
                )
                tempoEngine.cancelPendingSpeedChange()
                AutomixTelemetry.event(
                    "mix.seek",
                    mapOf(
                        "phase" to phaseName,
                        "positionBeforeMs" to oldPosition.positionMs,
                        "positionAfterMs" to newPosition.positionMs,
                        "action" to action.name.lowercase(),
                        "planAgeMs" to planAgeMs(now),
                        "origin" to AutomixTelemetry.recentSeekOrigin(),
                    ),
                )
                when (action) {
                    SeekAction.Action.HONOUR -> Unit
                    SeekAction.Action.CANCEL -> {
                        cancelAutoMixVisual()
                        this@PrepCoordinator.resetPlansForScrub()
                        AutomixTelemetry.event("mix.plan.rejected", mapOf("rung" to "scrub-cancelled", "reason" to "scrub", "phase" to phaseName))
                        if (isArming()) cancelArming("scrub-cancelled") else bail(force = true)
                    }
                    SeekAction.Action.EMERGENCY_TAIL -> {
                        cancelAutoMixVisual()
                        this@PrepCoordinator.resetPlansForScrub()
                        val isLoopRunning = isLoopRunning() || loopSession?.outPort?.tookOver == true
                        if (isLoopRunning) {
                            val wasHandedOff = handedOff
                            val activePlayer = active()
                            val audibleSpare = if (wasHandedOff) outgoing else incoming
                            val session = loopSession
                            session?.let { s ->
                                val heardOut = runCatching { s.renderer.heard(LoopMixRenderer.OUT) }.getOrNull() ?: 0.0
                                val heardIn = runCatching { s.renderer.heard(LoopMixRenderer.IN) }.getOrNull() ?: 0.0
                                runCatching { s.renderer.setFadeOut(LoopMixRenderer.OUT, (heardOut + 0.35).coerceAtLeast(0.0)) }
                                runCatching { s.renderer.setFadeOut(LoopMixRenderer.IN, (heardIn + 0.35).coerceAtLeast(0.0)) }
                            }
                            loopBail("seek-emergency-tail", settle = false, preserveSeek = true, deferDisarm = true)
                            @Suppress("UNUSED_VARIABLE") val captured = activePlayer to audibleSpare
                        } else {
                            // P1 #2: classic seek during FADING must force-abort through
                            // the bail path (retire ramp + survivor-only reopen once
                            // the spare quiets). A non-forced bail() freezes while
                            // FADING, stranding the survivor filtered.
                            val spare = if (handedOff) outgoing else incoming
                            if (spare != null && RetireGuard.audible(spare.volume)) {
                                beginTailOrFinish(spare, "seek-emergency-tail", "discontinuity:" + phaseName)
                            } else {
                                bail(force = true)
                            }
                        }
                    }
                }
                if (sameMediaItem) {
                    val nativeSeek = sameItemPlayer?.let(this@PrepCoordinator::isNativeRendererAvailable) == true
                    val machineOwnsPrep = mState is MixState.Ready || mState is MixState.Preparing ||
                        mState is MixState.Armed || mState is MixState.Moved ||
                        mState is MixState.LastResort || mState is MixState.Failed
                    when {
                        nativeSeek && !matchingPair && machineOwnsPrep ->
                            mixExecutor.dispatch(MixEvent.QueueEdited(null, newPosition.positionMs))
                        nativeSeek || mState !is MixState.Failed -> mixExecutor.dispatch(seek)
                    }
                    if (!nativeSeek || mState is MixState.Idle || mState is MixState.Done) {
                        this@PrepCoordinator.notifyPairPreparer(fromSeek = true)
                    }
                }
            }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (!callbackAdmission()) return
            if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
            this@PrepCoordinator.onPlaylistChanged(timeline)
            this@PrepCoordinator.notifyPairPreparer()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (!callbackAdmission()) return
            runCatching { active() }.getOrNull()?.let(QueueOccurrence::advanced)
            tempoEngine.cancelPendingSpeedChange()
            when {
                shouldBailOnTransition(reason) -> bail(force = true)
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> {
                    if (!handedOff) cancelAutoMixVisual()
                    expireIdleOpportunity("natural-auto-advance")
                    this@PrepCoordinator.ranOutBeforeHandoff()
                }
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> {
                    cancelAutoMixVisual()
                    expireIdleOpportunity("natural-repeat")
                }
            }
            lastDispatchedPairKey = null
            this@PrepCoordinator.onTrackChanged()
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!callbackAdmission()) return
            val phase = phaseName
            val message = error.message.orEmpty()
            val state = mixExecutor.currentState()
            val ignoredIdle = phase == "IDLE" && when (state) {
                is MixState.Armed, is MixState.Running, is MixState.HandingOver -> false
                else -> true
            }
            val cause = error.cause
            val stuck = cause as? StuckPlayerException
            AutomixTelemetry.event(
                "mix.error",
                mapOf(
                    "error" to message,
                    "phase" to phase,
                    "ignoredIdle" to ignoredIdle,
                    "errorCode" to error.errorCode,
                    "errorCodeName" to error.errorCodeName,
                    "causeClass" to cause?.javaClass?.name,
                    "causeStackFrame" to cause?.stackTrace?.firstOrNull()?.toString(),
                    "stuckType" to stuck?.stuckType,
                    "stuckTimeoutMs" to stuck?.timeoutMs,
                    "playbackThreads" to stuck?.let { playbackThreadStacks() },
                    "planId" to state.plan?.planId,
                    "generation" to state.generation,
                ),
            )
            if (ignoredIdle) return
            mixExecutor.dispatch(
                MixEvent.RendererError(
                    FailureKind.RENDERER_RUNTIME_ERROR,
                    message,
                    recoverable = false,
                ),
            )
            bail()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!callbackAdmission() || enginePlayer() != null) return
            if (!playWhenReady) tempoEngine.cancelPendingSpeedChange()
            lastPlayWhenReadyChangeReason = reason
            when {
                !playWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) ->
                    mixExecutor.dispatch(MixEvent.UserPause)
                !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ->
                    mixExecutor.dispatch(MixEvent.AudioFocusLost(transient = true))
                playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ->
                    mixExecutor.dispatch(MixEvent.UserResume)
                playWhenReady && !mixExecutor.currentState().userPaused &&
                    reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM ->
                    mixExecutor.dispatch(MixEvent.UserResume)
            }
            if (playWhenReady || reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) return
            val held = heldAtEnd ?: return
            if (held !== listeningTo) return
            val into = incoming
            if (isFading() && !handedOff && into != null) {
                // The blend is running and the incoming track is already
                // playing under it: this is just the handoff, a little late.
                handOff(held, into)
                return
            }
            // No blend to hand to. Let the queue move on as it would have.
            releaseHold()
            if (isArming()) cancelArming("outgoing-ended-while-arming")
            held.play()
        }
    }
    }

    /**
     * The session player ran off the end of its track, unheld, before the
     * handoff took it off that track — so it is now playing the song this
     * transition was bringing in, from its first note, on the outgoing side.
     *
     * Still arming, that copy is simply the next track arriving the plain
     * way, but on a sink the arming ride had left low-passed for the blend,
     * and [driveArming] would go on to wait for the *new* song to reach the
     * old one's mix-out point and blend it into itself. So the transition is
     * dropped and the queue moves on as it would have. Mid-blend, the incoming
     * player already has the song at its cue: that is the handoff, late, and
     * the copy on the outgoing side is silenced as [ranOn] does.
     */
    /**
     * The queue changed under a plan. If the next track is no longer the one
     * the plan was built for, the prime is discarded and an in-flight blend
     * bails. A change that only touches items after next rebuilds the standby
     * snapshot instead. Every index is checked against [Timeline.windowCount].
     */
    fun onPlaylistChanged(timeline: Timeline) {
        with(host) {
            val player = listeningTo ?: return
            val count = timeline.windowCount
            val current = player.currentMediaItemIndex
            if (current < 0 || current >= count) {
                this@PrepCoordinator.dropForQueueEdit("current index $current outside $count windows")
                return
            }
            val next = current + 1
            val nextId = if (next < count) {
                val window = Timeline.Window()
                timeline.getWindow(next, window).mediaItem.mediaId
            } else {
                null
            }
            val expected = plannedNextId ?: loopInItem?.mediaId
            // djmix15: after the handoff the session player IS the incoming
            // track (i+1), so its "next" is i+2 by definition. Comparing that
            // to the armed expected (i+1) is a certain false queueEdit 1.7-6.9s
            // after every classic startFade (phone PIN-locked). Only the
            // pre-handoff window can judge next against the plan; the active
            // current-index check above still catches a user removing or
            // replacing the audible incoming track. See [SeekAction.isNextEdit].
            if (SeekAction.isNextEdit(handedOff, nextId, expected)) {
                this@PrepCoordinator.dropForQueueEdit("next is $nextId, plan wanted $expected")
                return
            }
            val out = outgoing
            val into = incoming
            // Same reason: after the handoff the standby snapshot is obsolete
            // (the retiring player may have been truncated at handOff), so a
            // diverged snapshot is not a user edit.
            if (!handedOff && out != null && into != null && !isIdle() && !reconcileQueue(out, into)) {
                this@PrepCoordinator.dropForQueueEdit("standby snapshot diverged")
            }
        }
    }

    /**
     * djmix14 scrub reset: every plan, lock and countdown is dropped so a
     * stale [loopPlanned] (past loopStart) can never short-circuit classic
     * begin() or re-lock a dead 0s countdown after a seek. Called on both
     * CANCEL and EMERGENCY_TAIL scrub paths.
     */
    fun resetPlansForScrub() {
        with(host) {
            if (isIdle() && opportunity != null && !terminalRecorded) {
                mixEvent("mix.plan.rejected", mapOf("stage" to "terminal", "outcome" to "cancelled",
                    "terminal" to true, "refusalCode" to "scrub-cancelled", "reason" to "scrub"))
                terminalRecorded = true
                opportunity = null
            }
            scrubEpoch++
            planGeneration++
            analysisReplanJob?.cancel()
            analysisReplanJob = null
            countdownStabilizer.reset()
            scrubSettledAtMs = nowMs() + SCRUB_SETTLE_MS
            pinnedCatchUpKey = null
            pinnedCatchUpPlan = null
            shownCountdownKey = null
            shownLoopStartMs = 0L
            watchdogFired = false
            loopPlanned = null
            loopPlanKey = null
            loopScript = null
            loopTargetStartMs = 0L
            loopTarget = null
            classicFallbackReason = ""
            classicHandledGeneration = -1L
            lastSmartPlan = null
            lastSmartPlanStartMs = 0L
            lastRejectedLogKey = null
            lastEmittedPlanVerdict = null
            lastFallbackLogKey = null
            lastArmDeathKey = null
            loopSuppressedPair = null
            loopSuppressedUntil = 0L
            AppSettings.smartTransitionWindow.value = null
            discardPrime()
        }
    }

    /** Minimum lead (s) a new loop start needs ahead of the playhead. */
    fun minLoopLeadSec(): Double {
        with(host) {
            val primed = primedSession != null && primedKey != null
            return if (primed) 0.8 else 4.5
        }
    }

    /**
     * djmix14-review: single fast-ready check for all 4 sites. True when the
     * decks are already primed for this exact key, or both exact PCM regions
     * are in the RAM cache (bounds match LoopMixSession.build exactly).
     */
    fun isLoopFastReady(
        plan: LoopMix.Plan,
        outItem: MediaItem,
        inItem: MediaItem,
        sampleRate: Int,
    ): Boolean {
        with(host) {
            if (primedSession != null && primedKey == primeKey(plan, outItem, inItem, sampleRate)) return true
            val straight = straightPreparedPair
            if (straight != null && ChoreoSessionGlue.isSamePlan(straight.plan ?: return false, plan) &&
                straight.sampleRate == sampleRate &&
                straight.outId == outItem.mediaId && straight.inId == inItem.mediaId
            ) return true
            val b = LoopMix.regionBounds(plan)
            return loopRegionCached(outItem.mediaId, sampleRate, b.outFrom, b.outTo) &&
                loopRegionCached(inItem.mediaId, sampleRate, b.inFrom, b.inTo)
        }
    }

    /** Lead for [plan] via the shared fast-ready check: 0.8 cached/primed, 4.5 cold. */
    fun fastLeadSec(
        plan: LoopMix.Plan,
        outItem: MediaItem,
        inItem: MediaItem,
        sampleRate: Int,
    ): Double = with(host) {
        if (this@PrepCoordinator.isLoopFastReady(plan, outItem, inItem, sampleRate)) 0.8 else 4.5
    }

    fun isStraightRoute(plan: LoopMix.Plan): Boolean = with(host) {
        plan.alternativeKind == "v2-straight"
    }

    /**
     * Returns the exact frozen preparation matching `(outItem, inItem, generation, level)`
     * from [PairPreparer], never triggering decode or transition-time re-planning.
     */
    fun frozenPreparedFor(
        outItem: MediaItem,
        inItem: MediaItem,
        generation: Long,
        sampleRate: Int,
        level: com.music.bitchord.playback.smart.choreo.DjLevel = AppSettings.automixDjLevel.value,
    ): PreparedPair? {
        with(host) {
            if (sampleRate <= 0 || generation <= 0L) return null
            val manual = AppSettings.automixEnergyMode.value == com.music.bitchord.djmix.core.contracts.MixEnergyMode.MANUAL
            return pairPreparer?.frozen(outItem.mediaId, inItem.mediaId, generation,
                level.takeIf { manual }, AppSettings.automixEnergy.value.takeIf { manual })
                ?.takeIf { it.sampleRate == sampleRate }
        }
    }

    fun dropForQueueEdit(why: String) {
        with(host) {
            Log.d(TAG, "playlist changed: $why")
            // djmix10: an audible mix keeps its plan (plan vars are only
            // cleared pre-audible); the blend finishes and hands off.
            val audible = isFading() || isLoopArming() || isLoopRunning() ||
                (isArming() && appSettingsMarkerShown())
            if (audible) {
                AutomixTelemetry.event("mix.freeze.queueEdit", mapOf("why" to why, "phase" to phaseName))
                return
            }
            if (isIdle() && opportunity != null && !terminalRecorded) {
                mixEvent("mix.plan.rejected", mapOf("stage" to "terminal", "outcome" to "cancelled",
                    "terminal" to true, "refusalCode" to "queue-edit", "reason" to why))
                terminalRecorded = true
                opportunity = null
            }
            planGeneration++
            analysisReplanJob?.cancel()
            analysisReplanJob = null
            lastSmartPlan = null
            discardPrime()
            loopPlanned = null
            loopScript = null
            loopPlanKey = null
            plannedNextId = null
            if (!isIdle()) bail()
        }
    }

    fun ranOutBeforeHandoff() {
        with(host) {
            if (handedOff) return
            when {
                isArming() -> cancelArming("outgoing-ran-on-while-arming")
                isLoopArming() || isLoopRunning() -> bail()
                isFading() -> {
                    val out = outgoing ?: return bail()
                    val into = incoming ?: return bail()
                    Log.d(TAG, "outgoing ran on into the next track before the handoff")
                    out.volume = 0f
                    handOff(out, into)
                }
                else -> Unit
            }
        }
    }

    /**
     * Keeps [listener] on whichever player is the session.
     *
     * It has to move rather than sit on both: arming loads a whole queue onto
     * the standby, which Media3 reports as the playlist changing, and a listener
     * attached there would read that as the queue being replaced out from under
     * the very transition it is setting up.
     */
    fun listenTo(target: ExoPlayer) {
        with(host) {
            if (listeningTo === target) return
            listeningTo?.removeListener(listener)
            target.addListener(listener)
            listeningTo = target
        }
    }

    fun onTrackChanged() {
        with(host) {
            runCatching {
                val player = active()
                val current = player.currentMediaItem
                val nextIndex = player.nextMediaItemIndex
                val next = if (nextIndex in 0 until player.mediaItemCount) player.getMediaItemAt(nextIndex) else null
                val outUri = current?.localConfiguration?.uri
                    ?: current?.mediaId?.takeIf { it.isNotBlank() }?.let { android.net.Uri.parse("bitchord://watch?v=$it") }
                val inUri = next?.localConfiguration?.uri
                    ?: next?.mediaId?.takeIf { it.isNotBlank() }?.let { android.net.Uri.parse("bitchord://watch?v=$it") }
                val durationSec = player.duration.takeIf { it > 0L }?.div(1000.0) ?: 0.0
                AudioCache.scheduleEarlyTransitionWarm(outUri, inUri, durationSec)
            }
            loopSuppressedPair = null
            loopSuppressedUntil = 0L
            countdownStabilizer.reset()
            hardWatchdogTriggeredPair = null
            hardWatchdogCooldownUntil = 0L
            this@PrepCoordinator.notifyPairPreparer()
        }
    }

    fun triggerRemixPrep() {
        with(host) {
            this@PrepCoordinator.notifyPairPreparer(force = true)
        }
    }

    /**
     * Remixes the coming transition: same pair, same level, a different allowed recipe.
     *
     * Only before anything is armed or sounding (a running renderer is never mutated), and only
     * with enough lead to re-decode and rebuild. Returns false without touching the existing
     * preparation when no other recipe fits, so the Inspector never shows a remix that did not
     * happen.
     */
    fun remixCurrentTransition(): Boolean {
        with(host) {
            val preparer = pairPreparer ?: return false
            if (isArming() || isFading() || isLoopArming() ||
                isLoopRunning() || isTail() || isBailing()
            ) return false
            val player = runCatching { active() }.getOrNull() ?: return false
            val mState = mixExecutor.currentState()
            val mPlan = mState.plan
            if (mPlan != null && (mState is MixState.Preparing || mState is MixState.Ready)) {
                val remainingMs = mPlan.frozenExitMs - player.currentPosition
                if (remainingMs < MixMachineConfig.DEFAULT.remixMinLeadMs) return false
                val (nextState, _) = mixExecutor.dispatch(MixEvent.RemixRequested)
                if (nextState.generation <= mState.generation) return false
                // §4.2: the tap itself is a −1.0 rejection of the replaced archetype.
                mixExecutor.recordRemixRejection(mPlan)
                AutomixTelemetry.event(
                    "mix.remix",
                    mapOf(
                        "outId" to mPlan.outTrackId,
                        "inId" to mPlan.inTrackId,
                        "level" to mState.djLevel.name,
                        "excludedRecipe" to mPlan.recipeId,
                        "remainingMs" to remainingMs,
                        "phase" to phaseName,
                    ),
                )
                discardPrime()
                return true
            }
            val request = this@PrepCoordinator.prepRequestFor(player) ?: return false
            val currentSnap = preparer.snapshotFor(
                request.outTrack.id, request.inTrack.id,
                request.djLevel.takeIf { request.energyMode == com.music.bitchord.djmix.core.contracts.MixEnergyMode.MANUAL },
            ) ?: return false
            val startMs = currentSnap.plan?.out?.loopStart?.let { (it * 1000.0).roundToLong() }
                ?: (currentSnap.plannedWindowStartSec * 1000.0).roundToLong().takeIf { it > 0L }
                ?: return false
            val remainingMs = startMs - player.currentPosition
            if (remainingMs < maxOf(blendArmLeadMs, LOOP_PRIME_RETRY_MS + 2_500L)) return false
            val excluded = com.music.bitchord.playback.smart.choreo.RecipeId.fromCode(currentSnap.script?.recipeId)
                ?: currentSnap.v2Prep?.forcedRecipe
            if (!preparer.onRemixRequested(request, excluded)) return false
            AutomixTelemetry.event(
                "mix.remix",
                mapOf(
                    "outId" to request.outTrack.id,
                    "inId" to request.inTrack.id,
                    "level" to request.djLevel.name,
                    "excludedRecipe" to excluded?.name,
                    "remainingMs" to remainingMs,
                    "phase" to phaseName,
                ),
            )
            discardPrime()
            return true
        }
    }

    /** The one request shape both ordinary preparation and a remix use for the shown pair. */
    fun prepRequestFor(
        player: Player,
        djLevelOverride: com.music.bitchord.playback.smart.choreo.DjLevel? = null,
    ): com.music.bitchord.playback.djmix.PrepRequest? {
        with(host) {
            if (!AppSettings.smartFadeEnabled.value || mixingHeld() ||
                BitPerfectOutput.status.value.active || versionSwapActive()
            ) return null
            if (player.repeatMode == Player.REPEAT_MODE_ONE) return null
            val currentItem = player.currentMediaItem ?: return null
            val currentIndex = player.currentMediaItemIndex
            val nextIndex = player.nextMediaItemIndex
            if (nextIndex !in 0 until player.mediaItemCount || isSelfTransition(currentIndex, nextIndex)) return null
            val nextItem = player.getMediaItemAt(nextIndex)
            // The one extra track the warm-up is allowed to analyse: next+1,
            // captured here on the player thread. PairPreparer admits it only
            // after the current pair drains and below MODERATE heat.
            val lookaheadTrack = (nextIndex + 1)
                .takeIf { it < player.mediaItemCount }
                ?.let { index -> player.getMediaItemAt(index) }
                ?.let { item ->
                    com.music.bitchord.playback.djmix.PrepTrack(
                        id = item.mediaId,
                        durationSec = nextItemDurationMs(nextIndex + 1, item).coerceAtLeast(0L) / 1000.0,
                        title = item.mediaMetadata.title?.toString().orEmpty(),
                        artist = item.mediaMetadata.artist?.toString().orEmpty(),
                        albumTitle = item.mediaMetadata.albumTitle?.toString().orEmpty(),
                        trackNumber = item.mediaMetadata.trackNumber ?: 0,
                        mediaItem = item,
                        uri = item.localConfiguration?.uri,
                    )
                }
            return prepRequestForItems(
                player, currentItem, currentIndex, nextItem, nextIndex,
                djLevelOverride = djLevelOverride,
                positionSec = player.currentPosition.coerceAtLeast(0L) / 1000.0,
                lookaheadTrack = lookaheadTrack,
                occurrenceToken = QueueOccurrence.token(player),
            )
        }
    }

    /**
     * Shared pair-request builder for [prepRequestFor] and the engine's speculative
     * next-pair stem lookahead. [prepRequestFor] passes the same fields as before;
     * lookahead supplies explicit B/C durations, position and no lookahead token.
     */
    internal fun prepRequestForItems(
        player: Player,
        outItem: MediaItem,
        outIndex: Int,
        inItem: MediaItem,
        inIndex: Int,
        djLevelOverride: com.music.bitchord.playback.smart.choreo.DjLevel? = null,
        positionSec: Double = player.currentPosition.coerceAtLeast(0L) / 1000.0,
        outDurationMs: Long? = null,
        inDurationMs: Long? = null,
        lookaheadTrack: com.music.bitchord.playback.djmix.PrepTrack? = null,
        occurrenceToken: String? = null,
    ): com.music.bitchord.playback.djmix.PrepRequest? {
        with(host) {
            if (!AppSettings.smartFadeEnabled.value || mixingHeld() ||
                BitPerfectOutput.status.value.active || versionSwapActive()
            ) return null
            if (player.repeatMode == Player.REPEAT_MODE_ONE) return null
            if (inIndex !in 0 until player.mediaItemCount || isSelfTransition(outIndex, inIndex)) return null
            val sameMediaDistinctOccurrence = inItem.mediaId == outItem.mediaId
            val outDurMs = outDurationMs ?: player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: queuedDurationMs(outItem).takeIf { it > 0L }
                ?: (analysisFor(outItem).duration * 1000.0).roundToLong().coerceAtLeast(0L)
            val inDurMs = inDurationMs ?: if (player is ExoPlayer) nextItemDurationMs(inIndex, inItem).coerceAtLeast(0L)
            else player.currentTimeline.getWindow(inIndex, androidx.media3.common.Timeline.Window()).durationMs.coerceAtLeast(0L)
            val sampleRate = (player as? ExoPlayer)?.let(loopPortOf)?.sampleRate?.takeIf { it > 0 } ?: 48_000
            val currentMetadata = outItem.mediaMetadata
            val nextMetadata = inItem.mediaMetadata
            val albumOrder = runCatching {
                TransitionMoves.isConsecutiveAlbumPair(
                    currentMetadata.albumTitle?.toString().orEmpty(),
                    currentMetadata.extras?.getString("bitchord.albumId").orEmpty(),
                    currentMetadata.trackNumber ?: 0,
                    nextMetadata.albumTitle?.toString().orEmpty(),
                    nextMetadata.extras?.getString("bitchord.albumId").orEmpty(),
                    nextMetadata.trackNumber ?: 0,
                    currentMetadata.discNumber ?: 0,
                    nextMetadata.discNumber ?: 0,
                    currentMetadata.albumArtist?.toString().orEmpty(),
                    nextMetadata.albumArtist?.toString().orEmpty(),
                )
            }.getOrDefault(false)
            val fallbackSeconds = configuredFadeMs().takeIf { it > 0L }?.div(1000.0)
                ?: DEFAULT_SMART_FALLBACK_SECONDS
            val energyMode = AppSettings.automixEnergyMode.value
            val effectiveDjLevel = djLevelOverride ?: if (energyMode == com.music.bitchord.djmix.core.contracts.MixEnergyMode.AUTO) {
                com.music.bitchord.playback.smart.choreo.DjLevel.CLUB
            } else AppSettings.automixDjLevel.value
            return com.music.bitchord.playback.djmix.PrepRequest(
                outTrack = com.music.bitchord.playback.djmix.PrepTrack(
                    id = outItem.mediaId,
                    durationSec = outDurMs / 1000.0,
                    title = outItem.mediaMetadata.title?.toString().orEmpty(),
                    artist = outItem.mediaMetadata.artist?.toString().orEmpty(),
                    albumTitle = outItem.mediaMetadata.albumTitle?.toString().orEmpty(),
                    trackNumber = currentMetadata.trackNumber ?: 0,
                    albumArtist = currentMetadata.albumArtist?.toString().orEmpty(),
                    mediaItem = outItem,
                    uri = outItem.localConfiguration?.uri,
                    genre = outItem.mediaMetadata.genre?.toString(),
                ),
                inTrack = com.music.bitchord.playback.djmix.PrepTrack(
                    id = inItem.mediaId,
                    durationSec = inDurMs / 1000.0,
                    title = inItem.mediaMetadata.title?.toString().orEmpty(),
                    artist = inItem.mediaMetadata.artist?.toString().orEmpty(),
                    albumTitle = inItem.mediaMetadata.albumTitle?.toString().orEmpty(),
                    trackNumber = nextMetadata.trackNumber ?: 0,
                    albumArtist = nextMetadata.albumArtist?.toString().orEmpty(),
                    mediaItem = inItem,
                    uri = inItem.localConfiguration?.uri,
                    genre = inItem.mediaMetadata.genre?.toString(),
                ),
                djLevel = effectiveDjLevel,
                mixEnergy = if (energyMode == com.music.bitchord.djmix.core.contracts.MixEnergyMode.AUTO) 50
                    else AppSettings.automixEnergy.value,
                energyMode = energyMode,
                positionSec = positionSec,
                sampleRate = sampleRate,
                albumOrder = albumOrder,
                preferStraight = false,
                fallbackSeconds = fallbackSeconds,
                lyricsOut = lyricSpans[outItem.mediaId]?.cues.orEmpty().toList(),
                lyricsIn = lyricSpans[inItem.mediaId]?.cues.orEmpty().toList(),
                upcomingTracks = upcomingAfter(player, inIndex),
                occurrenceToken = occurrenceToken,
                lookaheadTrack = lookaheadTrack,
                // Derived from the actual queue: distinct adjacent occurrences of one media item
                // share a mediaId but are different PCM windows, so the self-pair is mixable.
                sameMediaDistinctOccurrence = sameMediaDistinctOccurrence && inIndex != outIndex,
            )
        }
    }

    /**
     * Read-only request for the pair after the playing one, built by the same builder as
     * [prepRequestFor] with explicit B/C durations and the A->B entry position handed in.
     */
    internal fun lookaheadRequestFor(
        player: Player,
        outItem: MediaItem,
        outIndex: Int,
        inItem: MediaItem,
        inIndex: Int,
        positionSec: Double,
        outDurationMs: Long,
        inDurationMs: Long,
    ): com.music.bitchord.playback.djmix.PrepRequest? = prepRequestForItems(
        player, outItem, outIndex, inItem, inIndex,
        djLevelOverride = null,
        positionSec = positionSec,
        outDurationMs = outDurationMs,
        inDurationMs = inDurationMs,
        lookaheadTrack = null,
        occurrenceToken = null,
    )

    fun notifyPairPreparer(force: Boolean = false, fromSeek: Boolean = false) {
        with(host) {
            val preparer = pairPreparer ?: return
            val player = runCatching { active() }.getOrNull() ?: return
            val baseReq = this@PrepCoordinator.prepRequestFor(player) ?: return
            val mState = mixExecutor.currentState()
            val livePair = PairKey(baseReq.outTrack.id, baseReq.inTrack.id, baseReq.occurrenceToken)
            val matchingPair = mState.pair == livePair
            val req = if (matchingPair && activeMachineGeneration > 0L && activeMachineGeneration == mState.generation) {
                baseReq.copy(machineGeneration = activeMachineGeneration)
            } else baseReq
            when {
                force -> {
                    if (mState is MixState.Preparing || mState is MixState.Ready) {
                        mixExecutor.dispatch(MixEvent.RemixRequested)
                    } else {
                        preparer.onRemixRequested(req)
                    }
                }
                fromSeek -> preparer.onSeek(req)
                else -> {
                    // A terminal refusal must not doom the pair for the rest of the song: the
                    // analysis may still have been landing, or a transient decode/probe failure
                    // may be gone. Retry with a bounded cooldown instead of never again.
                    val pairKey = "${baseReq.outTrack.id}->${baseReq.inTrack.id}:${baseReq.occurrenceToken}"
                    val samePairFailed = matchingPair && mState is MixState.Failed
                    if (samePairFailed) {
                        if (pairKey != failedPairKey) {
                            failedPairKey = pairKey
                            failedPairAtMs = nowMs()
                            failedPairAttempts = 1
                        }
                    } else if (pairKey != failedPairKey) {
                        failedPairKey = null
                        failedPairAttempts = 0
                    }
                    val retryFailedPair = samePairFailed && shouldRetryFailedPair(
                        samePair = matchingPair,
                        failed = true,
                        nativeRendererAvailable = isNativeRendererAvailable(player),
                        attempts = failedPairAttempts,
                        sinceFailureMs = nowMs() - failedPairAtMs,
                        remainingMs = player.duration.takeIf { it > 0L }
                            ?.let { it - player.currentPosition.coerceAtLeast(0L) } ?: Long.MAX_VALUE,
                        retryable = isRetryableRefusal((mState as? MixState.Failed)?.reason),
                    )
                    if (retryFailedPair) {
                        failedPairAtMs = nowMs()
                        failedPairAttempts++
                        // Re-admit the current pair to the machine, not just the preparer.
                        // MixMachine.asPrep is null for Failed, so rebuilt AnalysisReady/
                        // PlanFrozen/RegionsReady/RendererPrepared events can never promote or
                        // arm it: a bare onTrackStart leaves the pair Failed for the whole song.
                        // NextKnown is the same real path TickEngine uses for WAITING_ON_ANALYSIS
                        // recovery: the reducer bumps the generation and emits exactly one
                        // StartPrepare, which the deck adapter turns into one preparer trigger.
                        mixExecutor.dispatch(
                            MixEvent.NextKnown(
                                pair = livePair,
                                positionMs = player.currentPosition.coerceAtLeast(0L),
                                djLevel = toCoreLevel(baseReq.djLevel),
                                isPlaying = player.isPlaying,
                            ),
                        )
                    } else if ((!matchingPair || mState is MixState.Idle || mState is MixState.Failed) &&
                        (!isNativeRendererAvailable(player) || (mState !is MixState.Idle && mState !is MixState.Failed))
                    ) {
                        preparer.onTrackStart(req)
                    }
                }
            }
            val durationMs = player.duration
            if (durationMs > 0L && player.currentPosition.toDouble() / durationMs >= PairPreparer.EARLY_STEM_PROGRESS &&
                !AudioCriticalWindow.isActive()
            ) {
                preparer.onEarlyStemProgress(player.currentPosition / 1000.0, durationMs / 1000.0)
            }
        }
    }

    /** The three queued tracks after Song B. */
    private fun upcomingAfter(player: Player, nextIndex: Int): List<UpcomingTrackSummary> {
        with(host) {
            val out = ArrayList<UpcomingTrackSummary>(3)
            for (step in 1..3) {
                val index = nextIndex + step
                if (index !in 0 until player.mediaItemCount) break
                val item = player.getMediaItemAt(index)
                val analysis = analysisFor(item)
                val energy = analysis.energyCurve.maxOfOrNull { it.energy.toFloat() }
                out += UpcomingTrackSummary(
                    trackId = item.mediaId,
                    bpm = analysis.bpm,
                    energy = energy,
                )
            }
            return out
        }
    }
}
