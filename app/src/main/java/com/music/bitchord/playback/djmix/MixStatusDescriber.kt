package com.music.bitchord.playback.djmix

import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.smart.AutomixReceiptUi
import com.music.bitchord.playback.smart.mixEnergyLabel
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.audibleOverlapBars
import com.music.bitchord.playback.smart.audibleOverlapSec
import com.music.bitchord.playback.smart.CommittedExecutionFacts
import com.music.bitchord.playback.smart.CommittedPhase
import com.music.bitchord.playback.smart.LastMixFeed
import com.music.bitchord.playback.smart.automixDspAssistFor
import com.music.bitchord.playback.smart.describeCommitted
import com.music.bitchord.playback.smart.attachedStemKinds
import com.music.bitchord.playback.smart.plannedStemKinds
import com.music.bitchord.playback.smart.DjEffect
import com.music.bitchord.playback.smart.splitUserFacingCopy
import com.music.bitchord.playback.MixDebug
import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.playback.smart.RetireGuard
import com.music.bitchord.playback.TransitionFilters
import com.music.bitchord.playback.TransitionFilterProcessor
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.usesNoStemVariant
import com.music.bitchord.djmix.core.contracts.MixUiPhase
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import com.music.bitchord.playback.smart.TransitionStyle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun formatCountdownMmSs(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

/** Human-readable vc105 DJ move badge derived from real recipe/FX metadata. */
internal fun vc105MoveProfile(
    recipeId: String?,
    recipeName: String?,
    overlapBars: Int = 0,
    fxNames: List<String> = emptyList(),
): String? {
    val id = recipeId?.trim()?.uppercase(Locale.ROOT).orEmpty()
    val hasReverbAndEcho = fxNames.any { it.contains("reverb", ignoreCase = true) || it.contains("hall", ignoreCase = true) } &&
        fxNames.any { it.contains("echo", ignoreCase = true) }
    return when (id) {
        "F_LOOP_CARRY" -> if (overlapBars > 0) "$overlapBars-Bar Loop Carry" else "Loop Carry"
        "F1" -> "Buildup to Drop"
        "F3" -> "Stem Shuffle"
        "F4" -> "Acapella Mashup"
        "F5" -> "Tunnel Wash"
        "F6" -> "Pump Rider"
        "F8" -> "Double Drop"
        "F10" -> "Echo Freeze"
        "F11" -> "Riser + Impact Cut"
        "F12" -> "Bass Trade"
        "C1" -> "Club Drum Swap"
        "C2" -> if (hasReverbAndEcho) "FDN Freeze Exit" else "Filter Wash · Echo"
        "C3" -> "Acapella Ride"
        "C4" -> "Instrumental Bed"
        "C5" -> if (overlapBars > 0) "$overlapBars-Bar Loop Extend" else "Loop Extend"
        "C6" -> "Phaser Dissolve"
        "C7" -> "Drop on the Beat"
        "C8" -> "Loop Roll Out"
        "C9" -> "Filter Ping-Pong"
        "S1" -> "Velvet Blend"
        "S2" -> "Bass Swap"
        "S3" -> "Muffle-In"
        "S4" -> "FDN Freeze Exit"
        "S5" -> "Simple Fade"
        "S6" -> "Breakdown Blend"
        else -> recipeName?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("crossfade", true) && !it.startsWith("classic crossfade", true) &&
                !it.startsWith("recovery crossfade", true)
        } ?: fxNames.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: id.takeIf { it.isNotEmpty() }
    }
}

/**
 * Narrow host seam supplying playback state, analysis, and filters
 * to [MixStatusDescriber] without exposing controller internals.
 */
internal interface MixStatusHost {
    fun active(): ExoPlayer
    /** See [CoordinatorCallbacks.enginePlayer]. */
    fun enginePlayer(): Player? = null
    val outgoing: ExoPlayer?
    val incoming: ExoPlayer?
    val tailTarget: ExoPlayer?
    val handedOff: Boolean
    fun isFading(): Boolean = false
    /** True when legacy ExoPlayer mixing is retired; non-engine players report plain playback. */
    val legacyMixingRetired: Boolean get() = false
    /** Plain-language reason engine entry is still waiting, or null for ordinary plain playback. */
    val engineEntryStatus: String? get() = null
    val blendArmLeadMs: Long
    val mixExecutor: MixExecutor
    val loopSession: LoopMixSession?
    val classicFallbackReason: String
    val lastSmartPlan: TransitionPlan?
    val lastSmartPlanStartMs: Long
    fun isNativeRendererAvailable(player: ExoPlayer): Boolean
    fun analysisFor(item: MediaItem): TrackAnalysis
    fun stateOf(item: MediaItem, analysis: TrackAnalysis): TrackAnalysisState
    val filters: TransitionFilters
    val tracks: TransitionFilters
}

/**
 * Owns Automix detail line formatting, countdown progress, tempo display,
 * and filter reopening discipline during exit/silence (M9 slice C-6).
 */
internal class MixStatusDescriber(private val host: MixStatusHost) {

    /**
     * The detailed Automix line under the stream stats: both songs' analysis
     * while it waits, then the planned mix and why a pair isn't beatmatched.
     */
    fun publishAutomixDetail() {
        // Best-effort UI detail: this runs from the uiState collector on every emission, and
        // a transient player-getter failure (ticker recovery probe, re-buffer) must not kill
        // that collector child. The ticker owns error reporting and recovery.
        // The engine holds the queue while it plays; the ExoPlayer it took over from is empty.
        val player = runCatching { host.enginePlayer() ?: host.active() }.getOrNull() ?: return
        val item = runCatching { player.currentMediaItem }.getOrNull()
        val status = when {
            !AppSettings.smartFadeEnabled.value || item == null || mixingHeld() -> null
            else -> runCatching { describeAutomix(player, item) }.getOrNull()
        }
        if (AppSettings.automixStatus.value != status) AppSettings.automixStatus.value = status
        val detail = status?.detail
        if (AppSettings.automixDetail.value != detail) AppSettings.automixDetail.value = detail
    }

    fun countdownProgress(secondsLeft: Double): Float {
        val lead = (host.blendArmLeadMs / 1000.0).coerceAtLeast(1.0)
        return (1.0 - secondsLeft / lead).toFloat().coerceIn(0f, 1f)
    }

    fun status(
        headline: String,
        detail: String,
        style: String,
        progress: Float,
        state: String = "",
        planType: String = "",
        bars: Int = 0,
        tempoPct: Float = 0f,
        locked: Boolean = false,
        rung: String = "",
        reason: String = "",
        overlapBars: Int = 0,
        actualDeckOverlapMs: Long = -1L,
        audibleOverlapSec: Double? = null,
        audibleOverlapBars: Double? = null,
        cleanHandover: Boolean = false,
        technicalDetail: String = "",
        honestMove: String = "",
        engineTierLabel: String = "",
        verdict: MixVerdict? = null,
        receipt: AutomixReceiptUi? = null,
    ): AutomixStatus = truthfulAutomixStatus(
        headline = headline,
        detail = detail,
        style = style,
        progress = progress,
        state = state,
        planType = planType,
        bars = bars,
        tempoPct = tempoPct,
        locked = locked,
        rung = rung,
        reason = reason,
        overlapBars = overlapBars,
        actualDeckOverlapMs = actualDeckOverlapMs,
        audibleOverlapSec = audibleOverlapSec,
        audibleOverlapBars = audibleOverlapBars,
        cleanHandover = cleanHandover,
        technicalDetail = technicalDetail,
        honestMove = honestMove,
        engineTierLabel = engineTierLabel,
        verdict = verdict,
        receipt = receipt,
    )

    /** Seconds until [startMs] on the player clock, never negative. */
    fun shownSeconds(player: Player, startMs: Long): Double =
        ((startMs - player.currentPosition) / 1000.0).coerceIn(0.0, 3600.0)

    fun describeAutomix(player: Player, item: MediaItem): AutomixStatus {
        if (player !is EnginePlayer && host.legacyMixingRetired) {
            // ExoPlayer is plain playback: never describe stale legacy executor/loop/classic state.
            val plainNextIndex = player.nextMediaItemIndex
            val plainNext = if (plainNextIndex == C.INDEX_UNSET) null else player.getMediaItemAt(plainNextIndex)
            val plainInBpm = plainNext?.let { host.analysisFor(it).bpm } ?: 0.0
            val entryStatus = host.engineEntryStatus?.takeIf { it.isNotBlank() }
            if (entryStatus != null) {
                return status(
                    headline = "Getting AutoMix ready",
                    detail = entryStatus,
                    style = "wait",
                    progress = 0f,
                    state = "waiting",
                    reason = entryStatus,
                    tempoPct = tempoPct(host.analysisFor(item).bpm, plainInBpm),
                )
            }
            return status(
                headline = "Plain playback",
                detail = "Continuous AutoMix inactive on this track",
                style = "plain",
                progress = 0f,
                state = "idle",
                tempoPct = tempoPct(host.analysisFor(item).bpm, plainInBpm),
            )
        }
        val ui = host.mixExecutor.uiState.value
        val mState = host.mixExecutor.currentState()
        val nextIndex = player.nextMediaItemIndex
        val next = if (nextIndex == C.INDEX_UNSET) null else player.getMediaItemAt(nextIndex)
        val mPlan = mState.plan
        val planBars = mPlan?.let { (it.overlapDurationMs / it.barDurationMs.coerceAtLeast(1L)).toInt() } ?: 0
        val outBpm = host.analysisFor(item).bpm
        val inBpm = next?.let { host.analysisFor(it).bpm } ?: 0.0
        val tempoMatchPct = tempoPct(outBpm, inBpm)
        // While the continuous engine owns playback the executor stays idle: describe the engine's own mix
        // (or its waiting/preparing state), never falling through to stale legacy executor/classic state.
        if (player is EnginePlayer) {
            player.upcomingMix?.let { return engineStatus(player, it, outBpm, inBpm, tempoMatchPct) }
            // The safety-net fade has no planned mix, but the pill already says "Mixing" for it:
            // never describe the same moment as "Waiting".
            val verdict = player.verdict()
            val safetyVerdict = verdict ?: MixVerdict.Floor(plan = null, detail = "fallback_crossfade")
            engineSafetyNetStatus(player.automixScreen, tempoMatchPct, verdict = safetyVerdict)?.let { net ->
                return net.copy(
                    receipt = engineReceipt(player, null, safetyVerdict, "Crossfade", ""),
                )
            }
            return engineWaitingStatus(player, item, next, tempoMatchPct)
        }
        val liveSession = host.loopSession?.takeIf { it.outPort?.tookOver == true }
        val session = liveSession ?: host.loopSession?.takeIf { it.preparationGeneration == mState.generation }
        val sessionFx = session?.choreoFxNames.orEmpty()
        val moveBadge = vc105MoveProfile(
            recipeId = session?.choreoRecipeId?.takeIf { it.isNotBlank() } ?: mPlan?.recipeId,
            recipeName = session?.choreoRecipeName?.takeIf { it.isNotBlank() } ?: mPlan?.recipeName ?: ui.recipeName,
            overlapBars = liveSession?.plan?.totalBars ?: planBars,
            fxNames = sessionFx,
        )
        val phase = if (liveSession != null && ui.phase != MixUiPhase.HANDING_OVER) MixUiPhase.RUNNING else ui.phase
        val diagnostics = listOf(ui.inspectorReason, host.classicFallbackReason)
            .filter { it.isNotBlank() }
            .joinToString(" | ")
        val mixEnergy = mPlan?.mixEnergy ?: AppSettings.effectiveMixEnergy()
        val autoEnergy = AppSettings.automixEnergyMode.value == com.music.bitchord.djmix.core.contracts.MixEnergyMode.AUTO
        val energyNote = (if (autoEnergy) "Auto · " else "") + "${mixEnergyLabel(mixEnergy)} · $mixEnergy"

        // Countdown and move names come from the armed session, not the planner badge.
        when (phase) {
            MixUiPhase.READY, MixUiPhase.ARMED -> {
                val sec = ui.countdownSec
                    ?: mPlan?.let { ceil(shownSeconds(player, it.frozenExitMs)).toInt().coerceAtLeast(1) }
                    ?: 0
                val committedPhase = if (phase == MixUiPhase.ARMED) CommittedPhase.ARMED else CommittedPhase.READY
                val described = describeCommitted(
                    committedFacts(mState, committedPhase, planBars, sec, outBpm, inBpm, diagnostics),
                )
                return status(
                    headline = described.headline,
                    detail = listOfNotNull(
                        described.tempoKeyStrategy.ifBlank { described.honestMoveName }.takeIf { it.isNotBlank() },
                        energyNote,
                    ).joinToString(" · "),
                    style = (mPlan?.geometry?.name ?: "mix").lowercase(),
                    progress = countdownProgress(sec.toDouble()),
                    state = if (phase == MixUiPhase.ARMED) "arming" else "ready",
                    planType = described.honestMoveName,
                    bars = planBars,
                    tempoPct = tempoMatchPct,
                    locked = phase == MixUiPhase.ARMED,
                    rung = described.honestMoveName,
                    reason = "",
                    overlapBars = planBars,
                    actualDeckOverlapMs = described.facts.overlapMs,
                    audibleOverlapSec = described.facts.audibleOverlapSec,
                    audibleOverlapBars = described.facts.audibleOverlapBars,
                    cleanHandover = described.overlapCopy == "Clean Handover",
                    technicalDetail = described.technicalDiagnostics,
                    honestMove = described.honestMoveName,
                    engineTierLabel = described.engineTierLabel,
                )
            }
            MixUiPhase.PREPARING, MixUiPhase.MOVED -> {
                val preparingFacts = committedFacts(mState, CommittedPhase.OTHER, planBars, null, outBpm, inBpm, diagnostics)
                val described = describeCommitted(preparingFacts)
                val countdownNote = if (ui.phase == MixUiPhase.PREPARING && mPlan != null && mPlan.frozenExitMs > player.currentPosition) {
                    val sec = ceil(shownSeconds(player, mPlan.frozenExitMs)).toInt().coerceAtLeast(1)
                    describeCommitted(preparingFacts.copy(phase = CommittedPhase.READY, secondsLeft = sec)).headline
                } else {
                    null
                }
                val tier0Holding = preparingFacts.rendererTier == RendererTier.SAFE_TIER0 && preparingFacts.heroUpgradeOpen
                val headline = when {
                    tier0Holding && !countdownNote.isNullOrBlank() -> countdownNote
                    else -> splitUserFacingCopy(ui.chipText).first.ifBlank { countdownNote ?: described.honestMoveName }
                }
                return status(
                    headline = headline,
                    detail = listOfNotNull(
                        countdownNote,
                        described.honestMoveName.takeIf { it.isNotBlank() },
                        ui.movedReason?.takeIf { it.isNotBlank() },
                        energyNote,
                    ).joinToString(" · ").ifBlank { headline },
                    style = if (ui.phase == MixUiPhase.MOVED) "moved" else "preparing",
                    progress = (ui.progressPct / 100f).coerceIn(0f, 1f),
                    state = "preparing",
                    planType = described.honestMoveName,
                    bars = planBars,
                    tempoPct = tempoMatchPct,
                    locked = false,
                    rung = described.honestMoveName,
                    reason = "",
                    overlapBars = planBars,
                    actualDeckOverlapMs = described.facts.overlapMs,
                    audibleOverlapSec = described.facts.audibleOverlapSec,
                    audibleOverlapBars = described.facts.audibleOverlapBars,
                    cleanHandover = described.overlapCopy == "Clean Handover",
                    technicalDetail = described.technicalDiagnostics,
                    honestMove = described.honestMoveName,
                    engineTierLabel = described.engineTierLabel,
                )
            }
            MixUiPhase.RUNNING, MixUiPhase.HANDING_OVER, MixUiPhase.LAST_RESORT -> {
                val committedPhase = when (phase) {
                    MixUiPhase.HANDING_OVER -> CommittedPhase.HANDING_OVER
                    MixUiPhase.LAST_RESORT -> CommittedPhase.OTHER
                    else -> CommittedPhase.RUNNING
                }
                val described = describeCommitted(
                    committedFacts(mState, committedPhase, planBars, null, outBpm, inBpm, diagnostics),
                )
                val aligned = session?.alignedErrorMs?.takeIf { it.isFinite() }
                    ?.let { " Handover ${"%+.1f".format(Locale.ROOT, it)} ms." }.orEmpty()
                val headline = if (phase == MixUiPhase.LAST_RESORT) {
                    splitUserFacingCopy(ui.chipText).first.ifBlank { "Ending with echo-out" }
                } else {
                    described.headline
                }
                return status(
                    headline = headline,
                    detail = listOfNotNull(
                        described.tempoKeyStrategy.takeIf { it.isNotBlank() },
                        described.honestMoveName.takeIf { it.isNotBlank() },
                        energyNote,
                    ).joinToString(" · "),
                    style = (mPlan?.geometry?.name ?: "mix").lowercase(),
                    progress = (ui.progressPct / 100f).coerceIn(0f, 1f),
                    state = if (phase == MixUiPhase.LAST_RESORT) "echo" else "mixing",
                    planType = described.honestMoveName.ifBlank { moveBadge.orEmpty() },
                    bars = planBars,
                    tempoPct = tempoMatchPct,
                    locked = true,
                    rung = described.honestMoveName,
                    reason = "",
                    overlapBars = planBars,
                    actualDeckOverlapMs = described.facts.overlapMs,
                    audibleOverlapSec = described.facts.audibleOverlapSec,
                    audibleOverlapBars = described.facts.audibleOverlapBars,
                    cleanHandover = described.overlapCopy == "Clean Handover",
                    technicalDetail = described.technicalDiagnostics,
                    honestMove = described.honestMoveName,
                    engineTierLabel = described.engineTierLabel,
                )
            }
            MixUiPhase.SUSPENDED -> {
                return status(
                    headline = "Automix suspended",
                    detail = ui.inspectorReason.ifBlank { "Suspended" },
                    style = "wait",
                    progress = -1f,
                    state = "suspended",
                    locked = false,
                    reason = ui.inspectorReason,
                )
            }
            MixUiPhase.FAILED, MixUiPhase.IDLE, MixUiPhase.DONE -> {
                // Fall through to classic unavailable display (when active) or waiting labels.
            }
        }

        val plan = host.lastSmartPlan
        val fading = host.isFading()
        if (plan != null && !plan.blocked && (fading || (next != null && AppSettings.smartTransitionWindow.value != null)) &&
            (fading || !host.isNativeRendererAvailable(host.active()) || mState is MixState.Failed)
        ) {
            val inSeconds = if (fading) 0.0 else ((host.lastSmartPlanStartMs - player.currentPosition) / 1000.0).coerceAtLeast(0.0)
            val bars = if (plan.beatSeconds > 0) (plan.fadeSeconds / (4 * plan.beatSeconds)).roundToInt() else 0
            val length = if (bars > 0) "$bars bars" else "${"%.1f".format(Locale.ROOT, plan.fadeSeconds)} s"
            val style = mixStyle(plan)
            val styleTitle = when {
                // The fault-path crossfade rides a filter decline; naming it "Filter Sweep" made every
                // refused planned mix look like a broken Filter Sweep (vc149 owner report).
                MatchedLoudnessHandover.MODE_FLAG in plan.policyReasons -> "Fallback Crossfade"
                plan.transitionStyle == TransitionStyle.DJ_FILTER -> "Filter Sweep"
                plan.bassSwap && plan.djEffect == DjEffect.NONE -> "Bass Swap"
                else -> style.replaceFirstChar { it.uppercase() }
            }
            val bridge = if (outBpm > 0 && inBpm > 0) "${outBpm.roundToInt()}→${inBpm.roundToInt()}" else ""
            val headline = if (inSeconds > 0) {
                val mmSs = formatCountdownMmSs(ceil(inSeconds).toInt().coerceAtLeast(1))
                listOf("Mixing in $mmSs", styleTitle, bridge).filter { it.isNotBlank() }.joinToString(" · ")
            } else {
                listOf("Mixing · $styleTitle", bridge).filter { it.isNotBlank() }.joinToString(" · ")
            }
            val overlapMs = (plan.fadeSeconds * 1000.0).roundToLong()
            val clean = plan.mixSummary.contains("Clean Handover", ignoreCase = true) ||
                plan.policyReasons.any { it.contains("clean_handover") } ||
                overlapMs in 0..com.music.bitchord.playback.smart.CLEAN_HANDOVER_MAX_OVERLAP_MS
            return status(
                headline = headline,
                detail = plan.mixSummary.ifBlank { "$styleTitle, $length" }.trim(),
                style = style,
                progress = if (inSeconds > 0) countdownProgress(inSeconds) else 1f,
                state = if (inSeconds > 0) "ready" else "mixing",
                planType = if (clean) "Clean Handover" else styleTitle,
                bars = if (clean) 0 else bars,
                tempoPct = tempoMatchPct,
                locked = false,
                rung = if (clean) "Clean Handover" else styleTitle,
                reason = host.classicFallbackReason.ifBlank { plan.reason },
                overlapBars = if (clean) 0 else bars,
                actualDeckOverlapMs = overlapMs,
                cleanHandover = clean,
                technicalDetail = host.classicFallbackReason,
            )
        }
        if (fading) {
            val bridge = if (outBpm > 0 && inBpm > 0) "${outBpm.roundToInt()}→${inBpm.roundToInt()}" else ""
            val headline = listOf("Mixing", bridge).filter { it.isNotBlank() }.joinToString(" · ")
            return status(
                headline = headline,
                detail = host.classicFallbackReason.ifBlank { "Classic crossfade" },
                style = "mix",
                progress = 1f,
                state = "mixing",
                rung = "Classic fallback",
                reason = host.classicFallbackReason,
                technicalDetail = host.classicFallbackReason,
            )
        }
        fun label(target: MediaItem?, outgoing: Boolean): String {
            if (target == null) return "none"
            val analysis = host.analysisFor(target)
            val state = host.stateOf(target, analysis)
            if (state == TrackAnalysisState.ANALYSING) return "analysing"
            if (state == TrackAnalysisState.WAITING) return "waiting"
            if (state == TrackAnalysisState.FAILED || !analysis.isUsable) return "failed"
            val side = if (outgoing) analysis.tailBeats else analysis.headBeats
            val bpm = side?.bpm ?: analysis.bpm
            val confidence = side?.confidence ?: analysis.beatConfidence
            val key = analysis.key.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            val grid = if (side != null) "model grid" else "dsp grid"
            val refining = if (state == TrackAnalysisState.REFINING) ", refining" else ""
            return "${bpm.roundToInt()} BPM$key, $grid ${"%.2f".format(Locale.ROOT, confidence)}$refining"
        }
        val detail = "This song: ${label(item, true)}. Next: ${label(next, false)}."
        val nextLabel = label(next, false)
        val overlapMs = mPlan?.overlapDurationMs ?: -1L
        val clean = overlapMs in 0..com.music.bitchord.playback.smart.CLEAN_HANDOVER_MAX_OVERLAP_MS
        return status(
            headline = "Next $nextLabel".take(42),
            detail = detail,
            style = "wait",
            progress = -1f,
            rung = if (clean) "Clean Handover" else "",
            reason = ui.inspectorReason.ifBlank { host.classicFallbackReason },
            overlapBars = if (clean) 0 else planBars,
            actualDeckOverlapMs = overlapMs,
            cleanHandover = clean,
            technicalDetail = host.classicFallbackReason,
        )
    }

    /** The engine's prepared [plan]: a countdown to its exit, then "Mixing" once the outgoing track reaches it. */
    private fun engineStatus(player: Player, plan: TransitionPlanV1, outBpm: Double, inBpm: Double, tempoPct: Float): AutomixStatus {
        val bars = (plan.overlapDurationMs / plan.barDurationMs.coerceAtLeast(1L)).toInt()
        // The screen's one AutoMix state when the engine holds this plan: "mixing" from B's first sound,
        // the countdown to it. Past the takeover the player already names B, so A's exit means nothing there.
        val screen = (player as? com.music.bitchord.playback.engine.EnginePlayer)?.automixScreen?.takeIf { it.mixId == plan.planId }
        val leftSec = when {
            screen != null -> screen.secondsToMix
            player.currentMediaItem?.mediaId != plan.outTrackId -> 0.0
            else -> (plan.frozenExitMs - player.currentPosition) / 1000.0
        }
        val mixing = leftSec <= 0.0
        val sec = if (mixing) null else ceil(leftSec).toInt().coerceAtLeast(1)
        val described = describeCommitted(planFacts(plan, if (mixing) CommittedPhase.RUNNING else CommittedPhase.READY,
            bars, sec, outBpm, inBpm, ""))
        val engine = player as? EnginePlayer
        val verdict = engine?.verdict() ?: if (plan.isFloor) MixVerdict.Floor(plan) else MixVerdict.Planned(plan)
        val receipt = engineReceipt(engine, plan, verdict, described.honestMoveName, described.archetypeFamily)
        return status(
            headline = described.headline,
            detail = described.tempoKeyStrategy.ifBlank { described.honestMoveName },
            style = plan.geometry.name.lowercase(),
            progress = if (mixing) 1f else countdownProgress(leftSec),
            state = if (mixing) "mixing" else "ready",
            planType = described.honestMoveName,
            bars = bars,
            tempoPct = tempoPct,
            rung = described.honestMoveName,
            overlapBars = bars,
            actualDeckOverlapMs = described.facts.overlapMs,
            audibleOverlapSec = described.facts.audibleOverlapSec,
            audibleOverlapBars = described.facts.audibleOverlapBars,
            cleanHandover = described.overlapCopy == "Clean Handover",
            technicalDetail = described.technicalDiagnostics,
            honestMove = described.honestMoveName,
            engineTierLabel = described.engineTierLabel,
            verdict = verdict,
            receipt = receipt,
        )
    }

    /** Waiting/analyzing/preparing status while the continuous engine owns playback without an armed plan yet. */
    private fun engineWaitingStatus(
        player: EnginePlayer,
        item: MediaItem,
        next: MediaItem?,
        tempoPct: Float,
    ): AutomixStatus {
        fun label(target: MediaItem?, outgoing: Boolean): String {
            if (target == null) return "none"
            val analysis = host.analysisFor(target)
            val state = host.stateOf(target, analysis)
            if (state == TrackAnalysisState.ANALYSING) return "analysing"
            if (state == TrackAnalysisState.WAITING) return "waiting"
            if (state == TrackAnalysisState.FAILED || !analysis.isUsable) return "failed"
            val side = if (outgoing) analysis.tailBeats else analysis.headBeats
            val bpm = side?.bpm ?: analysis.bpm
            val confidence = side?.confidence ?: analysis.beatConfidence
            val key = analysis.key.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            val grid = if (side != null) "model grid" else "dsp grid"
            val refining = if (state == TrackAnalysisState.REFINING) ", refining" else ""
            return "${bpm.roundToInt()} BPM$key, $grid ${"%.2f".format(Locale.ROOT, confidence)}$refining"
        }
        val prep = player.prepState()
        val thisAnalysis = host.analysisFor(item)
        val nextAnalysis = next?.let { host.analysisFor(it) }
        val thisState = host.stateOf(item, thisAnalysis)
        val nextState = next?.let { host.stateOf(it, nextAnalysis ?: thisAnalysis) }
        fun pending(state: TrackAnalysisState?): Boolean =
            state == TrackAnalysisState.WAITING || state == TrackAnalysisState.ANALYSING ||
                state == TrackAnalysisState.REFINING
        val analysisPending = pending(thisState) || pending(nextState)
        val analysisUnmeasured = thisState == TrackAnalysisState.WAITING || thisState == TrackAnalysisState.ANALYSING ||
            nextState == TrackAnalysisState.WAITING || nextState == TrackAnalysisState.ANALYSING ||
            !thisAnalysis.isUsable || nextAnalysis?.isUsable != true
        // One exhaustive mapping from the engine's closed verdict to the three waiting labels:
        // a real crossfade (Floor, or heat-deferred) is named, gapless is only true continuity,
        // and "No mix" is reserved for an EXO_BOUNDARY source fault.
        val verdict = player.verdict()
        val (crossfadeChosen, gapChosen, exoBoundary) = when (verdict) {
            null -> Triple(false, false, false)
            is MixVerdict.Planned -> Triple(false, false, false)
            is MixVerdict.Floor -> Triple(true, false, false)
            is MixVerdict.AbstainGapless ->
                if (verdict.reason == RefusalReason.SOURCE_UNAVAILABLE) Triple(false, false, true)
                else Triple(false, true, false)
            is MixVerdict.ThermalDeferred -> Triple(true, false, false)
        }
        val thisLabel = label(item, true)
        val nextLabel = label(next, false)
        val headline = when {
            next == null -> "Next none"
            // A refused ladder is not final while either track is still WAITING, ANALYSING
            // or REFINING: stay pending and let the analysis update re-run it.
            analysisPending -> if (analysisUnmeasured) "Analysing…" else "Preparing mix"
            crossfadeChosen -> {
                val screen = player.automixScreen
                val secs = screen?.takeIf {
                    it.safetyNet && it.phase == com.music.bitchord.playback.engine.AutomixScreenState.Phase.UPCOMING
                }?.secondsToMix?.takeIf { it.isFinite() && it > 0.0 }?.let { ceil(it).toInt().coerceAtLeast(1) }
                if (secs != null) "Crossfade in ${formatCountdownMmSs(secs)}" else "Crossfade"
            }
            exoBoundary -> "No mix · source unavailable"
            gapChosen -> "Straight into the next track"
            prep == PrepState.BUILDING || prep == PrepState.PLANNED -> "Preparing mix"
            else -> "Next $nextLabel".take(42)
        }
        val noMixReason = when {
            next == null || analysisPending -> ""
            crossfadeChosen -> "Simple crossfade"
            exoBoundary -> "Source unavailable"
            gapChosen -> "Straight into the next track"
            thisLabel == "failed" || nextLabel == "failed" -> "No clear beat"
            else -> ""
        }
        val preparing = prep == PrepState.BUILDING || (analysisPending && !crossfadeChosen)
        val receiptPlan = (verdict as? MixVerdict.Planned)?.plan ?: (verdict as? MixVerdict.Floor)?.plan
        val receipt = engineReceipt(
            player,
            receiptPlan,
            verdict,
            if (crossfadeChosen) "Crossfade" else "",
            "",
        )
        return status(
            headline = headline,
            detail = "This song: $thisLabel. Next: $nextLabel.",
            style = if (crossfadeChosen) "crossfade" else if (preparing) "preparing" else "wait",
            progress = -1f,
            state = if (crossfadeChosen) "ready" else if (preparing) "preparing" else "",
            planType = if (crossfadeChosen) "Crossfade" else "",
            rung = if (crossfadeChosen) "Crossfade" else "",
            tempoPct = tempoPct,
            reason = noMixReason,
            technicalDetail = "engine:${prep.name}",
            honestMove = if (crossfadeChosen) "Crossfade" else "",
            verdict = verdict,
            receipt = receipt,
        )
    }

    /** Builds the read-only snapshot the EngineMixReceipt sheet renders from real engine facts. */
    private fun engineReceipt(
        player: EnginePlayer?,
        plan: TransitionPlanV1?,
        verdict: MixVerdict?,
        move: String,
        archetype: String,
    ): AutomixReceiptUi {
        val heardReceipt = plan?.let { p ->
            runCatching { host.mixExecutor.heardReceiptFor(p.planId, p.generation) }.getOrNull()
        }
        val last = LastMixFeed.state.value
        val screen = player?.automixScreen
        val lastMatches = last != null && (
            (plan != null && last.planId == plan.planId && last.generation == plan.generation) ||
                (plan == null && screen != null && last.planId == "fallback-${screen.run.generation}")
            )
        val measuredHeard = heardReceipt?.takeIf {
            it.firstInFrame >= 0L && it.handoverFrame >= it.firstInFrame
        }?.actualHeardOverlapMs
        val actualHeard = measuredHeard ?: if (lastMatches) last?.durationMs else null
        val planned = plan?.overlapDurationMs
            ?: if (lastMatches) last?.plannedDurationMs?.takeIf { it > 0L } else null
        val assist = automixDspAssistFor(plan, verdict)
        val floorPlan = (verdict as? MixVerdict.Floor)?.plan
        return AutomixReceiptUi(
            planId = plan?.planId ?: heardReceipt?.planId ?: last?.planId.orEmpty(),
            generation = plan?.generation ?: heardReceipt?.generation ?: last?.generation ?: 0L,
            plannedOverlapMs = planned,
            actualHeardOverlapMs = actualHeard,
            audibleOverlapSec = plan.audibleOverlapSec(),
            audibleOverlapBars = plan.audibleOverlapBars(),
            move = move.trim().ifBlank { plan?.recipeName.orEmpty().ifBlank { last?.moveHeard.orEmpty() } },
            archetype = archetype.trim(),
            dspAssist = assist,
            executionProvider = automixExecutionProvider(assist),
            heard = actualHeard != null,
            safetyNet = heardReceipt?.safetyNet == true ||
                (verdict is MixVerdict.Floor && (floorPlan == null || floorPlan.isFloor)),
            outcome = heardReceipt?.outcome ?: when (verdict) {
                is MixVerdict.ThermalDeferred -> "THERMAL_DEFERRED"
                is MixVerdict.AbstainGapless -> "ABSTAIN_GAPLESS"
                is MixVerdict.Floor -> "FLOOR"
                is MixVerdict.Planned -> "PLANNED"
                null -> ""
            },
        )
    }

    private fun committedFacts(
        mState: MixState,
        phase: CommittedPhase,
        overlapBars: Int,
        secondsLeft: Int?,
        outBpm: Double,
        inBpm: Double,
        diagnostics: String,
    ): CommittedExecutionFacts = planFacts(
        mState.plan, phase, overlapBars, secondsLeft, outBpm, inBpm, diagnostics,
        usingNoStem = mState.usesNoStemVariant,
        tier = when (mState) {
            is MixState.Ready -> mState.rendererTier
            is MixState.Armed -> mState.rendererTier
            else -> null
        },
        heroOpen = when (mState) {
            is MixState.Ready -> mState.heroUpgradeOpen
            is MixState.Armed -> mState.heroUpgradeOpen
            else -> false
        },
    )

    private fun planFacts(
        plan: TransitionPlanV1?,
        phase: CommittedPhase,
        overlapBars: Int,
        secondsLeft: Int?,
        outBpm: Double,
        inBpm: Double,
        diagnostics: String,
        usingNoStem: Boolean = false,
        tier: RendererTier? = null,
        heroOpen: Boolean = false,
    ): CommittedExecutionFacts {
        val placementClean = plan?.recipeName?.contains("Clean Handover", ignoreCase = true) == true ||
            plan?.placementReasons?.any { it.contains("clean_handover") } == true
        return CommittedExecutionFacts(
            phase = phase,
            usingNoStemVariant = usingNoStem,
            rendererTier = tier,
            heroUpgradeOpen = heroOpen,
            attachedStemKinds = plan.attachedStemKinds(),
            plannedStemKinds = plan.plannedStemKinds(),
            overlapMs = plan?.overlapDurationMs ?: -1L,
            overlapBars = overlapBars,
            audibleOverlapSec = plan.audibleOverlapSec(),
            audibleOverlapBars = plan.audibleOverlapBars(),
            placementCleanHandover = placementClean,
            recipeId = plan?.recipeId,
            recipeName = plan?.recipeName,
            technique = plan?.choreography?.technique,
            bassSwap = plan?.choreography?.bassSwap == true,
            outgoingBpm = outBpm.roundToInt(),
            incomingBpm = inBpm.roundToInt(),
            secondsLeft = secondsLeft,
            gates = plan?.acousticVerification?.gates.orEmpty(),
            unavailableGates = plan?.acousticVerification?.unavailableEvidence.orEmpty(),
            acousticReport = plan?.acousticVerification,
            djLevel = plan?.djLevel ?: com.music.bitchord.djmix.core.contracts.DjLevel.SUBTLE,
            barsRemaining = if (secondsLeft != null && plan != null) {
                ceil(secondsLeft * 1000.0 / plan.barDurationMs.coerceAtLeast(1L)).toInt()
            } else null,
            rawDiagnostics = diagnostics,
        )
    }

    /** Tempo match of [from]->[to] in percent after octave folding. */
    fun tempoPct(from: Double, to: Double): Float {
        if (!(from > 0) || !(to > 0)) return 0f
        var r = from / to
        while (r > 2.0) r /= 2.0
        while (r < 0.5) r *= 2.0
        return (r * 100.0).toFloat()
    }

    fun loopTempo(plan: LoopMix.Plan): String {
        val from = plan.out.bpm.roundToInt()
        val to = plan.targetBpm.roundToInt()
        return if (from == to) "$from BPM" else "$from→$to"
    }

    fun mixStyle(plan: TransitionPlan): String = when (plan.djEffect) {
        DjEffect.ECHO -> "echo"
        DjEffect.LOOP_ROLL -> "roll"
        DjEffect.REVERB -> "reverb"
        DjEffect.FLANGER -> "blend"
        DjEffect.NONE -> when (plan.transitionStyle) {
            TransitionStyle.DJ_FILTER -> "filter"
            TransitionStyle.DJ_BLEND -> "blend"
            TransitionStyle.MUFFLE -> "muffle"
            TransitionStyle.DROP_IN -> "drop"
            TransitionStyle.BEATLESS_BRIDGE -> "bridge"
            TransitionStyle.EQUAL_POWER -> if (plan.bassSwap) "blend" else "crossfade"
            TransitionStyle.GAPLESS -> "gapless"
            TransitionStyle.NATURAL -> "natural handoff"
            else -> "mix"
        }
    }

    fun appSettingsMarkerShown(): Boolean =
        runCatching { AppSettings.smartTransitionWindow.value != null }.getOrDefault(false)

    /**
     * INVARIANT (vc70 Seam A): a transition exit path may never reopen
     * filters while any deck is audibly above zero gain.
     */
    fun anyDeckAudible(): Boolean {
        val outVol = host.outgoing?.volume ?: 0f
        val inVol = host.incoming?.volume ?: 0f
        val tailVol = host.tailTarget?.volume ?: 0f
        return RetireGuard.audible(outVol) || RetireGuard.audible(inVol) || RetireGuard.audible(tailVol)
    }

    /** Opens filters only once both decks are silent (see [anyDeckAudible]). */
    fun openFiltersWhenSilent() {
        if (anyDeckAudible()) return
        host.filters.open()
        host.tracks.incomingMidDb(0f)
        host.tracks.outgoingMidDb(0f)
    }

    /**
     * vc77 retiree gate (Seam A companion): the retiring (spare) filter is
     * [filters.outgoing] regardless of which track [tracks] currently routes.
     */
    fun retireeAudible(): Boolean {
        val retiring = if (host.handedOff) host.outgoing else host.incoming
        val retiringVol = retiring?.volume ?: 0f
        val tailVol = host.tailTarget?.volume ?: 0f
        return RetireGuard.audible(retiringVol) || RetireGuard.audible(tailVol)
    }

    /** Opens only the spare filter, once its retiree is silent. */
    fun openSpareFiltersWhenSilent() {
        if (retireeAudible()) return
        host.filters.outgoing(TransitionFilterProcessor.OPEN_HZ, TransitionFilterProcessor.OFF_HZ)
        host.filters.outgoingMidDb(0f)
    }

    /**
     * Abnormal-exit survivor recovery. When a blend ends before progress 1,
     * opens only the survivor's track via [tracks] once its retiree is silent.
     */
    fun openSurvivorFiltersWhenRetireeSilent() {
        if (retireeAudible()) return
        if (host.handedOff) {
            host.tracks.incoming(TransitionFilterProcessor.OPEN_HZ, TransitionFilterProcessor.OFF_HZ)
            host.tracks.incomingMidDb(0f)
        } else {
            host.tracks.outgoing(TransitionFilterProcessor.OPEN_HZ, TransitionFilterProcessor.OFF_HZ)
            host.tracks.outgoingMidDb(0f)
        }
    }
}

/**
 * The status for the engine's safety-net fade (a plain crossfade with no [TransitionPlanV1]): non-null
 * only while that fade is being heard or has just landed, so the line agrees with the pill's "Mixing".
 * A countdown-phase safety net, an ended one, or a planned mix returns null.
 */
internal fun engineSafetyNetStatus(
    screen: com.music.bitchord.playback.engine.AutomixScreenState?,
    tempoPct: Float = 0f,
    verdict: MixVerdict? = null,
    receipt: AutomixReceiptUi? = null,
): AutomixStatus? {
    val fade = screen?.takeIf {
        it.safetyNet && (it.phase == com.music.bitchord.playback.engine.AutomixScreenState.Phase.MIXING ||
            it.phase == com.music.bitchord.playback.engine.AutomixScreenState.Phase.LANDED)
    } ?: return null
    return truthfulAutomixStatus(
        headline = "Crossfading",
        detail = "Simple crossfade",
        style = "crossfade",
        progress = 1f,
        state = "mixing",
        planType = "Crossfade",
        tempoPct = tempoPct,
        rung = "Crossfade",
        honestMove = "Crossfade",
        technicalDetail = "engine:safetyNet:${fade.phase.name}",
        verdict = verdict,
        receipt = receipt,
    )
}

internal fun truthfulAutomixStatus(
    headline: String,
    detail: String,
    style: String,
    progress: Float,
    state: String = "",
    planType: String = "",
    bars: Int = 0,
    tempoPct: Float = 0f,
    locked: Boolean = false,
    rung: String = "",
    reason: String = "",
    overlapBars: Int = 0,
    actualDeckOverlapMs: Long = -1L,
    audibleOverlapSec: Double? = null,
    audibleOverlapBars: Double? = null,
    cleanHandover: Boolean = false,
    technicalDetail: String = "",
    honestMove: String = "",
    engineTierLabel: String = "",
    verdict: MixVerdict? = null,
    receipt: AutomixReceiptUi? = null,
): AutomixStatus {
    val (rawHead, rawBody) = MixDebug.decorate(headline, detail)
    val (head, headTech) = splitUserFacingCopy(rawHead)
    val (body, bodyTech) = splitUserFacingCopy(rawBody)
    val (cleanReason, reasonTech) = splitUserFacingCopy(reason)
    val (cleanRung, rungTech) = splitUserFacingCopy(honestMove.ifBlank { rung })
    val technical = listOf(technicalDetail, headTech, bodyTech, reasonTech, rungTech)
        .filter { it.isNotBlank() }
        .joinToString(" | ")
    return AutomixStatus(
        headline = head,
        detail = body,
        style = style,
        progress = progress,
        state = state,
        planType = planType,
        bars = bars,
        tempoPct = tempoPct,
        locked = locked,
        rung = cleanRung,
        reason = cleanReason,
        overlapBars = overlapBars,
        actualDeckOverlapMs = actualDeckOverlapMs,
        audibleOverlapSec = audibleOverlapSec,
        audibleOverlapBars = audibleOverlapBars,
        cleanHandover = cleanHandover,
        technicalDetail = technical,
        honestMove = cleanRung,
        engineTierLabel = engineTierLabel,
        verdict = verdict,
        receipt = receipt,
    )
}
