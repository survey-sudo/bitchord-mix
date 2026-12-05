package com.music.bitchord.playback.djmix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixTransitionView
import com.music.bitchord.data.settings.StemLaneView
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.MixUiPhase
import com.music.bitchord.djmix.core.contracts.MixUiState
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc105RackConfig
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.CommittedExecutionFacts
import com.music.bitchord.playback.smart.CommittedPhase
import com.music.bitchord.playback.smart.MixInspectorFeed
import com.music.bitchord.playback.smart.describeCommitted
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.MixInspectorState
import com.music.bitchord.playback.smart.choreo.ChoreoScript
import com.music.bitchord.playback.smart.choreo.EnvKind
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualTrack
import com.music.bitchord.playback.queueEntryId
import com.music.bitchord.playback.queueTier
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln


/** State observed or updated by [VisualFeedPublisher]; all access stays on the controller thread. */
@OptIn(UnstableApi::class)
internal interface VisualFeedPublisherHost : CoordinatorCallbacks {
    var handedOff: Boolean
    var incoming: ExoPlayer?
    val mixExecutor: MixExecutor
    val loopSession: LoopMixSession?
    var outgoing: ExoPlayer?
    val pairPreparer: com.music.bitchord.playback.djmix.PairPreparer?
    var visualCurrentIndex: Int
    var visualGeneration: Long?
    var visualQueue: List<MediaItem>
}

/** Publishes and validates artwork generations and overlays execution state on the inspector feed. */
@MainThread
@OptIn(UnstableApi::class)
internal class VisualFeedPublisher(private val host: VisualFeedPublisherHost) {
    /** Deduplicates the one-shot failure notice per (pair, reason). */
    private var lastFailureNoticeKey: String? = null

    val visualDeckErrors: Player.Listener = with(host) { object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) = this@VisualFeedPublisher.cancelAutoMixVisual()
    }
    }

    fun cancelAutoMixVisual() = with(host) {
        AutoMixVisualFeed.cancel(visualGeneration)
    }

    fun armAutoMixVisual(out: ExoPlayer, into: ExoPlayer, nextIndex: Int, items: List<MediaItem>) {
        with(host) {
            fun trackAt(index: Int): AutoMixVisualTrack? {
                val item = items.getOrNull(index) ?: return null
                val entryId = item.queueEntryId
                val ordinal = (0 until index).count {
                    val prior = items[it]
                    prior.mediaId == item.mediaId && prior.queueEntryId == entryId
                }
                return AutoMixVisualTrack(
                    QueueEntryIdentity(item.mediaId, entryId, ordinal),
                    index,
                    item.mediaMetadata.artworkUri?.toString(),
                )
            }
            val from = trackAt(out.currentMediaItemIndex) ?: return
            val to = trackAt(nextIndex) ?: return
            visualQueue = items
            visualCurrentIndex = from.armedIndex
            visualGeneration = AutoMixVisualFeed.arm(from, to)
            out.addListener(visualDeckErrors)
            into.addListener(visualDeckErrors)
        }
    }

    fun clearAutoMixVisual() {
        with(host) {
            if (visualGeneration == null) return
            this@VisualFeedPublisher.cancelAutoMixVisual()
            outgoing?.removeListener(visualDeckErrors)
            incoming?.removeListener(visualDeckErrors)
            visualGeneration = null
            visualQueue = emptyList()
            visualCurrentIndex = C.INDEX_UNSET
        }
    }

    // MediaMetadata.equals does not compare the contents of extras.
    fun sameVisualQueueItem(expected: MediaItem, actual: MediaItem?): Boolean = with(host) {
        actual != null && expected == actual && expected.queueEntryId == actual.queueEntryId &&
                expected.queueTier == actual.queueTier
    }

    /**
     * Raw playlist mutations can bypass the session wrapper. Allow the controller's pure
     * append reconciliation and the service's post-handoff history trim/rotation, but
     * not a replaced or reordered snapshot. Accepted user edits use the intent hook.
     */
    fun checkAutoMixVisualTimeline(player: ExoPlayer) {
        with(host) {
            val visual = AutoMixVisualFeed.pending(visualGeneration) ?: return
            val index = player.currentMediaItemIndex
            val trim = visualCurrentIndex - index
            val retained = visualQueue.size - trim
            if (index !in 0 until player.mediaItemCount || trim < 0 || (!handedOff && trim != 0) ||
                retained > player.mediaItemCount || (0 until retained).any {
                    !this@VisualFeedPublisher.sameVisualQueueItem(visualQueue[it + trim], player.getMediaItemAt(it))
                } || (!handedOff && player.nextMediaItemIndex != visual.incoming.armedIndex)
            ) {
                this@VisualFeedPublisher.cancelAutoMixVisual()
            } else {
                visualQueue = (0 until player.mediaItemCount).map(player::getMediaItemAt)
                visualCurrentIndex = index
            }
        }
    }

    fun syncInspectorWithUiState(ui: MixUiState) {
        with(host) {
            // A terminal refusal must not look like "no mix was planned". Say why once, on
            // the player, so the exact decode/geometry reason is visible without logcat.
            if (ui.phase == MixUiPhase.FAILED) {
                val key = "${ui.recipeName}|${ui.inspectorReason}"
                if (key != lastFailureNoticeKey) {
                    lastFailureNoticeKey = key
                    val reason = ui.inspectorReason.trim().ifBlank { "unknown" }
                    runCatching {
                        com.music.bitchord.ui.player.PlayerPlatform.host.showMessage("Mix unavailable: $reason")
                    }
                }
            }
            val mState = mixExecutor.currentState()
            val liveSession = loopSession?.takeIf { it.outPort?.tookOver == true }
            val pair = liveSession?.let { PairKey(it.outId, it.inId) } ?: mState.pair
            val phase = if (liveSession != null && ui.phase != MixUiPhase.HANDING_OVER) MixUiPhase.RUNNING else ui.phase
            if (phase == MixUiPhase.IDLE || pair == null) {
                if (mState is MixState.Idle && (pairPreparer == null || MixInspectorFeed.state.value != null)) {
                    MixInspectorFeed.publish(null)
                }
                return
            }
            // Keep "Mixing" lit cleanly through the post-artwork-switch tail (visualSwitchAt -> elementAt).
            if (phase == MixUiPhase.RUNNING || phase == MixUiPhase.HANDING_OVER) {
                if (!AppSettings.smartMixInProgress.value) {
                    AppSettings.smartMixInProgress.value = true
                }
            }
            val choreoDjLevel = com.music.bitchord.playback.smart.choreo.DjLevel.entries.firstOrNull {
                it.name == mState.djLevel.name
            }
            val pairSnap = pairPreparer?.snapshotFor(pair.outTrackId, pair.inTrackId, choreoDjLevel)
            val usingNoStem = when (mState) {
                is MixState.Preparing -> mState.usingNoStemVariant
                is MixState.Moved -> mState.usingNoStemVariant
                is MixState.Ready -> mState.usingNoStemVariant
                is MixState.Armed -> mState.usingNoStemVariant
                is MixState.Running -> mState.usingNoStemVariant
                else -> false
            } || pairSnap?.preparedSessionNoStem == true || pairSnap?.useNoStemVariant == true
            val canonicalScript = liveSession?.canonicalScript ?: pairSnap?.let {
                if (usingNoStem) it.canonicalNoStemScript else it.canonicalScript
            } ?: pairSnap?.canonicalScript
            val legacyScript = pairSnap?.script?.takeIf { canonicalScript == null }
            val cur = MixInspectorFeed.state.value
            val fxLabels = resolveFxLabels(canonicalScript, legacyScript, liveSession?.choreoFxNames ?: cur?.effects.orEmpty())
            val updatedInspector = if (cur != null && cur.current.mediaId == pair.outTrackId && cur.next.mediaId == pair.inTrackId) {
                val mappedPhase = when (phase) {
                    MixUiPhase.IDLE -> MixInspectorPhase.IDLE
                    MixUiPhase.PREPARING -> if (cur.phase.ordinal < MixInspectorPhase.PREPARED.ordinal) cur.phase else MixInspectorPhase.PREPARED
                    MixUiPhase.MOVED -> MixInspectorPhase.PLANNED
                    MixUiPhase.READY -> MixInspectorPhase.PREPARED
                    MixUiPhase.ARMED -> MixInspectorPhase.ARMED
                    MixUiPhase.RUNNING, MixUiPhase.HANDING_OVER -> MixInspectorPhase.RUNNING
                    MixUiPhase.DONE -> MixInspectorPhase.DONE
                    MixUiPhase.LAST_RESORT -> MixInspectorPhase.BUILDING
                    MixUiPhase.SUSPENDED, MixUiPhase.FAILED -> MixInspectorPhase.CANCELLED
                }
                val plan = mState.plan
                val recipeId = liveSession?.choreoRecipeId?.takeIf { it.isNotBlank() } ?: plan?.recipeId ?: cur.recipeId
                val resolvedEffects = fxLabels.ifEmpty { cur.effects }
                val described = describeCommitted(committedFactsFor(mState, phase, usingNoStem, ui.inspectorReason))
                cur.copy(
                    phase = mappedPhase,
                    recipeId = recipeId,
                    recipeName = described.honestMoveName.ifBlank { cur.recipeName },
                    honestMoveName = described.honestMoveName,
                    archetypeFamily = described.archetypeFamily,
                    tempoKeyStrategy = described.tempoKeyStrategy,
                    engineTierLabel = described.engineTierLabel,
                    acousticPassed = described.passedStamps,
                    acousticUnavailable = described.unavailableLabels,
                    technicalDiagnostics = described.technicalDiagnostics,
                    actualDeckOverlapMs = described.facts.overlapMs,
                    cleanHandover = described.overlapCopy == "Clean Handover",
                    heroUpgradeOpen = described.facts.heroUpgradeOpen,
                    nativeSessionReady = mState is MixState.Ready,
                    portfolioRecipeIds = pairSnap?.portfolioCandidates?.map { it.recipeId } ?: cur.portfolioRecipeIds,
                    effects = resolvedEffects,
                    fxCount = if (resolvedEffects.isNotEmpty()) resolvedEffects.size else cur.fxCount,
                    reason = ui.inspectorReason.takeIf { it.isNotBlank() } ?: cur.reason,
                    stemsReady = if (ui.readiness.stemsRequired == 0) true else (ui.readiness.stemsReady >= ui.readiness.stemsRequired),
                    remixAvailable = ui.canRemix && cur.phase < MixInspectorPhase.ARMED,
                    remixUnavailableReason = if (ui.canRemix) null else (cur.remixUnavailableReason ?: "Remix unavailable in ${ui.phase.name.lowercase()}."),
                ).also { updated ->
                    if (updated != cur) {
                        MixInspectorFeed.publish(updated)
                    }
                }
            } else {
                cur
            }
            enrichTransitionViews(
                ui = ui,
                mState = mState,
                liveSession = liveSession,
                pairSnap = pairSnap,
                usingNoStem = usingNoStem,
                canonicalScript = canonicalScript,
                legacyScript = legacyScript,
                fxLabels = fxLabels,
                inspector = updatedInspector,
            )
        }
    }

    private fun VisualFeedPublisherHost.enrichTransitionViews(
        ui: MixUiState,
        mState: MixState,
        liveSession: LoopMixSession?,
        pairSnap: PreparedPair?,
        usingNoStem: Boolean,
        canonicalScript: TransitionScriptV1?,
        legacyScript: ChoreoScript?,
        fxLabels: List<String>,
        inspector: MixInspectorState?,
    ) {
        val liveView = AppSettings.smartMixView.value
        val previewView = AppSettings.smartMixPreview.value
        if (liveView == null && previewView == null) return

        val mPlan = mState.plan
        val posMs = lastPositionMsOf(mState)
        val countdownSec = when (ui.phase) {
            MixUiPhase.READY, MixUiPhase.ARMED -> ui.countdownSec
                ?: mPlan?.let { ceil(((it.frozenExitMs - posMs) / 1000.0).coerceAtLeast(1.0)).toInt() }
            MixUiPhase.PREPARING, MixUiPhase.MOVED -> if (mPlan != null && mPlan.frozenExitMs > posMs) {
                ceil(((mPlan.frozenExitMs - posMs) / 1000.0).coerceAtLeast(1.0)).toInt()
            } else {
                null
            }
            else -> null
        }

        val activeFxLabel = fxLabels.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        val planBars = mPlan?.let { (it.overlapDurationMs / it.barDurationMs.coerceAtLeast(1L)).toInt() } ?: 0
        val rack = canonicalScript?.vc105Rack?.takeIf {
            it.profile.isNotBlank() && !it.profile.equals("off", ignoreCase = true)
        }
        val describedMove = describeCommitted(committedFactsFor(mState, ui.phase, usingNoStem, ui.inspectorReason)).honestMoveName
        val moveProfile = describedMove.ifBlank {
            vc105MoveProfile(
                recipeId = liveSession?.choreoRecipeId?.takeIf { it.isNotBlank() } ?: mPlan?.recipeId ?: inspector?.recipeId,
                recipeName = liveSession?.choreoRecipeName?.takeIf { it.isNotBlank() } ?: mPlan?.recipeName ?: ui.recipeName ?: inspector?.recipeName,
                overlapBars = liveSession?.plan?.totalBars ?: planBars,
                fxNames = fxLabels,
            )
        }
        // A rack profile groups several recipes (for example F3 and C1 both use
        // grooveTrade). Keep the recipe-specific move name on user-facing views.
        val rackProfile = moveProfile ?: rack?.let(::formatVc105RackProfile)
        val pitchMorphSemi = if (rack != null) {
            if (abs(rack.inPitchSemi) >= abs(rack.outPitchSemi)) {
                rack.inPitchSemi.toFloat()
            } else {
                rack.outPitchSemi.toFloat()
            }
        } else {
            val outSemi = mPlan?.outgoingPitchSemitones ?: 0
            val inSemi = mPlan?.incomingPitchSemitones ?: 0
            (if (abs(inSemi) >= abs(outSemi)) inSemi else outSemi).toFloat()
        }

        val stemsReadyInSnapshot = pairSnap != null && !usingNoStem && (
            pairSnap.outStems != null ||
                pairSnap.inStems != null ||
                pairSnap.timings.stems > 0 ||
                (ui.readiness.stemsRequired > 0 && ui.readiness.stemsReady >= ui.readiness.stemsRequired)
            )
        val outStemsAttached = stemsReadyInSnapshot && (
            pairSnap!!.outStems != null ||
                canonicalScript?.stems?.any { it.deck == DeckTarget.OUT } == true ||
                mPlan?.requiredStems?.any { it.deck == DeckTarget.OUT } == true ||
                legacyScript?.outUsesStems == true
            )
        val inStemsAttached = stemsReadyInSnapshot && (
            pairSnap!!.inStems != null ||
                canonicalScript?.stems?.any { it.deck == DeckTarget.IN } == true ||
                mPlan?.requiredStems?.any { it.deck == DeckTarget.IN } == true ||
                legacyScript?.inUsesStems == true
            )
        val stemActivityAvailable = outStemsAttached || inStemsAttached

        val overlapSec = (mPlan?.overlapDurationMs ?: 0L) / 1000.0
        val mixProgress = when (ui.phase) {
            MixUiPhase.RUNNING -> AppSettings.smartMixProgress.value.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
                ?: (ui.progressPct / 100f).coerceIn(0f, 1f)
            MixUiPhase.HANDING_OVER -> 1f
            else -> 0f
        }
        val mixSec = if (overlapSec > 0.0) mixProgress * overlapSec else 0.0

        val outStemLanes = if (outStemsAttached) {
            buildStemLanes(
                deckTarget = DeckTarget.OUT,
                script = canonicalScript,
                legacyScript = legacyScript,
                stemCount = pairSnap?.outStems?.stemCount ?: 4,
                mixSec = mixSec,
            )
        } else {
            emptyList()
        }
        val inStemLanes = if (inStemsAttached) {
            buildStemLanes(
                deckTarget = DeckTarget.IN,
                script = canonicalScript,
                legacyScript = legacyScript,
                stemCount = pairSnap?.inStems?.stemCount ?: 4,
                mixSec = mixSec,
            )
        } else {
            emptyList()
        }

        val commitLeadMs = mPlan?.let { MixMachineConfig.DEFAULT.commitLeadMs(it.barDurationMs) } ?: 0L
        val commitAtMs = mPlan?.let { it.frozenExitMs - commitLeadMs } ?: 0L
        val canMixNow = mState is MixState.Ready && mPlan != null && commitAtMs > 0L && posMs < commitAtMs - 1_500L
        val mixNowTargetMs = if (canMixNow) (commitAtMs - 500L).coerceAtLeast(0L) else null

        fun MixTransitionView.matchesPair(): Boolean =
            inspector == null || (outgoing.title == inspector.current.title && incoming.title == inspector.next.title)

        if (liveView != null && liveView.matchesPair()) {
            AppSettings.smartMixView.value = liveView.withLiveHud(
                countdownSec = null,
                vc105RackProfile = rackProfile,
                pitchMorphSemi = pitchMorphSemi,
                stemActivityAvailable = stemActivityAvailable,
                outStemLanes = outStemLanes,
                inStemLanes = inStemLanes,
                activeFxLabel = activeFxLabel,
                canMixNow = false,
                mixNowTargetMs = null,
            )
        }
        if (previewView != null && previewView.matchesPair()) {
            AppSettings.smartMixPreview.value = previewView.withLiveHud(
                countdownSec = countdownSec,
                vc105RackProfile = rackProfile,
                pitchMorphSemi = pitchMorphSemi,
                stemActivityAvailable = stemActivityAvailable,
                outStemLanes = outStemLanes,
                inStemLanes = inStemLanes,
                activeFxLabel = activeFxLabel,
                canMixNow = canMixNow,
                mixNowTargetMs = mixNowTargetMs,
            )
        }
    }

    private fun committedFactsFor(
        mState: MixState,
        phase: MixUiPhase,
        usingNoStem: Boolean,
        diagnostics: String,
    ): CommittedExecutionFacts {
        val plan = mState.plan
        val tier = when (mState) {
            is MixState.Ready -> mState.rendererTier
            is MixState.Armed -> mState.rendererTier
            else -> null
        }
        val heroOpen = when (mState) {
            is MixState.Ready -> mState.heroUpgradeOpen
            is MixState.Armed -> mState.heroUpgradeOpen
            else -> false
        }
        val committedPhase = when (phase) {
            MixUiPhase.READY -> CommittedPhase.READY
            MixUiPhase.ARMED -> CommittedPhase.ARMED
            MixUiPhase.RUNNING -> CommittedPhase.RUNNING
            MixUiPhase.HANDING_OVER -> CommittedPhase.HANDING_OVER
            else -> CommittedPhase.OTHER
        }
        return CommittedExecutionFacts(
            phase = committedPhase,
            usingNoStemVariant = usingNoStem,
            rendererTier = tier,
            heroUpgradeOpen = heroOpen,
            requiredStemKinds = plan?.requiredStems?.map { it.stem.name }?.toSet().orEmpty(),
            overlapMs = plan?.overlapDurationMs ?: -1L,
            overlapBars = plan?.let { (it.overlapDurationMs / it.barDurationMs.coerceAtLeast(1L)).toInt() } ?: 0,
            placementCleanHandover = plan?.recipeName?.contains("Clean Handover", ignoreCase = true) == true ||
                plan?.placementReasons?.any { it.contains("clean_handover") } == true,
            recipeId = plan?.recipeId,
            recipeName = plan?.recipeName,
            technique = plan?.choreography?.technique,
            bassSwap = plan?.choreography?.bassSwap == true,
            gates = plan?.acousticVerification?.gates.orEmpty(),
            unavailableGates = plan?.acousticVerification?.unavailableEvidence.orEmpty(),
            acousticReport = plan?.acousticVerification,
            djLevel = plan?.djLevel ?: com.music.bitchord.djmix.core.contracts.DjLevel.SUBTLE,
            rawDiagnostics = diagnostics,
        )
    }

    private fun lastPositionMsOf(state: MixState): Long = when (state) {
        is MixState.Preparing -> state.lastPositionMs
        is MixState.Moved -> state.lastPositionMs
        is MixState.Ready -> state.lastPositionMs
        is MixState.Armed -> state.lastPositionMs
        is MixState.Running -> state.lastPositionMs
        is MixState.HandingOver -> state.lastPositionMs
        is MixState.LastResort -> state.lastPositionMs
        else -> 0L
    }

    private fun formatVc105RackProfile(rack: Vc105RackConfig): String = when (rack.profile) {
        "loopCarry" -> "Loop Carry"
        "buildup" -> "Buildup"
        "vocalRide" -> "Vocal Ride"
        "freezeExit" -> "Freeze Exit"
        "grooveTrade" -> "Groove Trade"
        "velvetBlend" -> "Velvet Blend"
        else -> rack.profile
    }

    private fun resolveFxLabels(
        script: TransitionScriptV1?,
        legacyScript: ChoreoScript?,
        inspectorEffects: List<String>,
    ): List<String> {
        if (script != null) {
            val rackLabels = ChoreoScriptBuilder.rackFxNames(script.vc105Rack)
            val fx = script.fxParams
            val hasDjmFilter = fx.sweep?.enabled == true || fx.incomingSweep?.enabled == true ||
                script.envelopes.any {
                    it.kind == EnvelopeKind.FILTER_KNOB ||
                        it.kind == EnvelopeKind.HIGH_PASS_HZ ||
                        it.kind == EnvelopeKind.LOW_PASS_HZ
                }
            val hasVocalEcho = fx.echo?.enabled == true &&
                script.stems.any { it.stem == StemKind.VOCALS }
            val paramLabels = listOfNotNull(
                "DJM Filter".takeIf { hasDjmFilter && rackLabels.isEmpty() },
                "FDN Hall".takeIf { fx.reverb?.enabled == true && "FDN Hall" !in rackLabels },
                (if (hasVocalEcho) "Vocal Echo" else "Echo").takeIf {
                    fx.echo?.enabled == true && "Dub Echo" !in rackLabels
                },
                "Flanger".takeIf { fx.flanger?.enabled == true },
                "Phaser".takeIf { fx.phaser?.enabled == true },
                "Loop Roll".takeIf { fx.roll?.enabled == true },
                "Beat Loop".takeIf { fx.loop?.enabled == true },
                "Build Riser".takeIf { fx.riser?.enabled == true },
                "Drop Impact".takeIf { fx.impact?.enabled == true },
                "Beat Gate".takeIf { fx.gate?.enabled == true },
                "Sidechain Pump".takeIf { fx.pump?.enabled == true },
            )
            val labels = (rackLabels + paramLabels).distinct()
            if (labels.isNotEmpty()) return labels
        }
        if (legacyScript != null) {
            val raw = (legacyScript.outFx.activeFxNames + legacyScript.inFx.activeFxNames).distinct()
            if (raw.isNotEmpty()) return raw
        }
        return inspectorEffects
    }

    private fun buildStemLanes(
        deckTarget: DeckTarget,
        script: TransitionScriptV1?,
        legacyScript: ChoreoScript?,
        stemCount: Int,
        mixSec: Double,
    ): List<StemLaneView> {
        val kinds = if (stemCount == 2) {
            listOf(
                Triple("Vocals", EnvelopeKind.STEM_VOCALS, EnvKind.STEM_VOCALS),
                Triple("Other", EnvelopeKind.STEM_OTHER, EnvKind.STEM_OTHER),
            )
        } else {
            listOf(
                Triple("Vocals", EnvelopeKind.STEM_VOCALS, EnvKind.STEM_VOCALS),
                Triple("Drums", EnvelopeKind.STEM_DRUMS, EnvKind.STEM_DRUMS),
                Triple("Bass", EnvelopeKind.STEM_BASS, EnvKind.STEM_BASS),
                Triple("Other", EnvelopeKind.STEM_OTHER, EnvKind.STEM_OTHER),
            )
        }
        val deckGain = when {
            script != null -> script.envelopes.firstOrNull {
                it.deck == deckTarget && it.kind == EnvelopeKind.GAIN
            }?.let { evalEnvelope(it, mixSec) } ?: (if (deckTarget == DeckTarget.OUT) 1f else 0f)
            legacyScript != null -> {
                val lanes = if (deckTarget == DeckTarget.OUT) legacyScript.outLanes else legacyScript.inLanes
                lanes[EnvKind.GAIN]?.at(mixSec) ?: (if (deckTarget == DeckTarget.OUT) 1f else 0f)
            }
            else -> if (deckTarget == DeckTarget.OUT) 1f else 0f
        }.coerceIn(0f, 1f)

        return kinds.map { (label, canonKind, legacyKind) ->
            val stemGain = when {
                script != null -> script.envelopes.firstOrNull {
                    it.deck == deckTarget && it.kind == canonKind
                }?.let { evalEnvelope(it, mixSec) } ?: 1f
                legacyScript != null -> {
                    val lanes = if (deckTarget == DeckTarget.OUT) legacyScript.outLanes else legacyScript.inLanes
                    lanes[legacyKind]?.at(mixSec) ?: 1f
                }
                else -> 1f
            }.coerceIn(0f, 1f)
            val level = (stemGain * deckGain).coerceIn(0f, 1f)
            val active = stemGain > 0.05f && deckGain > 0.05f
            StemLaneView(
                name = label,
                level = level,
                active = active,
                muted = stemGain <= 0.05f,
            )
        }
    }

    private fun evalEnvelope(lane: EnvelopeLane, tSec: Double): Float {
        val times = lane.timesSec
        val values = lane.values
        if (times.isEmpty() || values.isEmpty()) return lane.kind.neutralValue
        if (tSec <= times.first()) return values.first()
        val last = times.lastIndex
        if (tSec >= times[last]) return values[last]
        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= tSec) lo = mid else hi = mid
        }
        val t0 = times[lo]
        val t1 = times[hi]
        if (t1 <= t0) return values[hi]
        val frac = ((tSec - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
        val v0 = values[lo]
        val v1 = values[hi]
        return if (lane.exponential && v0 > 0f && v1 > 0f) {
            exp(ln(v0.toDouble()) + (ln(v1.toDouble()) - ln(v0.toDouble())) * frac).toFloat()
        } else {
            (v0 + (v1 - v0) * frac).toFloat()
        }
    }
}
