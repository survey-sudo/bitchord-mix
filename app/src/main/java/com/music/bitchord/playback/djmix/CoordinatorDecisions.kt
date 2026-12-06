package com.music.bitchord.playback.djmix

import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.LocalBlendAdmission
import com.music.bitchord.playback.smart.LyricCue
import com.music.bitchord.playback.smart.shouldDeclineToMix
import com.music.bitchord.playback.smart.DeckBudget
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import kotlinx.coroutines.launch
import kotlin.math.roundToLong


/** Pure admission, watchdog, and terminal decisions shared by coordinator execution. */
internal object CoordinatorDecisions {
    /** Called only after the genuine crown attempt. A displayed native countdown keeps its family. */
    fun nativePlanAfterCrown(
        crown: LoopMix.Plan?,
        classic: TransitionPlan,
        out: TrackAnalysis,
        inn: TrackAnalysis,
        committedNative: Boolean,
        lyricsOut: List<LyricCue> = emptyList(),
        lyricsIn: List<LyricCue> = emptyList(),
        bridge: () -> LoopMix.Plan?,
    ): LoopMix.Plan? = crown ?: if (!committedNative &&
        LocalBlendAdmission.isQualified(classic, out, inn, lyricsOut, lyricsIn)) null else bridge()

    fun adaptivePrimeLeadMs(nextStreamReady: Boolean, blendArmLeadMs: Long): Long =
        if (nextStreamReady) ADAPTIVE_PRIME_LEAD_MAX_MS
        else blendArmLeadMs.coerceIn(ADAPTIVE_PRIME_LEAD_MIN_MS, ADAPTIVE_PRIME_LEAD_MAX_MS)

    fun shouldYieldColdLoopForContentEnd(
        contentEndMs: Long,
        currentPositionMs: Long,
        outBpm: Double,
        earliestExitMs: Long?,
    ): Boolean {
        val barSec = if (outBpm.isFinite() && outBpm > 1.0) 240.0 / outBpm else 0.0
        val byBarsMs = (10.0 * barSec * 1000.0).roundToLong().coerceAtLeast(28_000L)
        val byContentEndMs = contentEndMs - currentPositionMs
        if (byContentEndMs in 0L..byBarsMs) return true
        if (earliestExitMs != null) {
            val byExitMs = earliestExitMs - currentPositionMs
            if (byExitMs in 0L..30_000L) return true
        }
        return false
    }

    /**
     * Exact handover target (djmix18, Bug&nbsp;2): the incoming deck's heard position is truth when
     * it is valid (a rendered block, at or past `plan.inn.loopStart - 0.05`), else the clock's
     * `handoverTrackSec`. With `incomingHoldSec &gt; 0` both land at
     * `inn.loopStart + (elementAt - incomingHoldSec)` — never `inn.loopStart + elementAt`.
     * Pure scalar; unit-tested in `Djmix18AppHandoffTest`.
     */
    fun handoverTargetSec(
        heardInSec: Double?,
        clockHandoverSec: Double,
        innLoopStartSec: Double,
    ): Double {
        val heard = heardInSec
        return if (heard != null && heard.isFinite() && heard >= innLoopStartSec - 0.05) heard
        else clockHandoverSec
    }

    fun fadingStallShouldBail(
        stalledMs: Long,
        progressAtLeastOne: Boolean,
        incomingReady: Boolean,
        outAboutToEof: Boolean,
        incomingBuffering: Boolean,
    ): Boolean =
        progressAtLeastOne && !incomingReady && !outAboutToEof && incomingBuffering &&
            stalledMs >= FADING_STALL_BAIL_MS

    /**
     * djmix24 Rung 0 consecutive-album guard (pure, scalars only). Same non-blank
     * album title/id AND trackNumber > 0 AND next == current + 1 -> GAPLESS.
     * Singles / blank album -> AutoMix. Exposed for Djmix24AppTest.
     */
    /**
     * djmix26 (Task 2A): classic scrubber marker & status-pill gate.
     * Does NOT wipe smartTransitionWindow on `!nextStreamReady` or on `QUALITY_HEAD`
     * (`REFINING`) when we already have an actionable non-fallback plan, a
     * committed countdown, or a loop fallback in progress.
     */
    fun isClassicMarkable(
        blocked: Boolean,
        markerVisible: Boolean,
        durationMs: Long,
        currentState: TrackAnalysisState,
        nextState: TrackAnalysisState,
        reason: String,
        alreadyCommittedClassic: Boolean,
        fallbackAdopted: Boolean,
    ): Boolean {
        if (blocked || !markerVisible || durationMs <= 0L) return false
        if (alreadyCommittedClassic || fallbackAdopted) return true
        val nextReady = nextState == TrackAnalysisState.ANALYSED || nextState == TrackAnalysisState.REFINING
        if (!nextReady) return false
        if (currentState == TrackAnalysisState.ANALYSED) return true
        return currentState == TrackAnalysisState.REFINING && !reason.contains("fallback")
    }

    /**
     * djmix26 (Task 2A): skip heavy stem separation (`separateTransitionWindow`)
     * when within ~2.0–2.5 s of the loop splice so optional separation never
     * stalls `startLoopBuild` past takeover.
     */
    fun shouldSkipStemNearSplice(
        remainingToSpliceMs: Long,
        deadlineMs: Long,
        nowMs: Long,
    ): Boolean {
        if (remainingToSpliceMs <= 2_500L) return true
        return deadlineMs != DeckBudget.NO_DEADLINE_MS && deadlineMs > 0L && (deadlineMs - nowMs) <= 2_000L
    }

    /**
     * vc74 (djmix32): true when loop-deck stem separation must be skipped at build
     * launch. The analysis that the planner needs is worth more than an optional
     * stem split on a contended phone; the deck falls back to the dry region
     * exactly as it already does when separation returns null.
     *
     * vc77: a primed build (`armWhenReady` false) has 35-45 s of lead and no
     * immediate takeover, so contention alone must not permanently null the stem
     * functions for that build — the per-window [shouldSkipStemNearSplice] check
     * live at separation time still enforces the splice/deadline protection. The
     * busy gate applies only to an arm-time build (`armWhenReady` true), which
     * must finish before takeover.
     */
    fun shouldSkipStemAtLaunch(
        remainingToSpliceMs: Long,
        deadlineMs: Long,
        nowMs: Long,
        analysisBusy: Boolean,
        armWhenReady: Boolean,
    ): Boolean = shouldSkipStemNearSplice(remainingToSpliceMs, deadlineMs, nowMs) || (analysisBusy && armWhenReady)

    /** One terminal classification shared by normal classic and native completion paths. */
    fun automixTerminalOutcome(
        isTerminal: Boolean,
        executed: Boolean,
        handedOff: Boolean,
        reason: String,
    ): String = when {
        !isTerminal -> "unknown"
        executed && handedOff && reason in setOf(
            "finish",
            "loop-complete",
            "planned",
            "planned-fade-done",
            "loop-handover-drift-recovery",
            "loop-handover-unstarted-recovery",
        ) -> "completed"
        reason.contains("scrub") || reason.contains("seek") || reason == "interrupted" -> "cancelled"
        else -> "unknown"
    }

    /**
     * D3b: phrase planner (M6) must never hijack a declined pair in [nativeBridge];
     * declined pairs flow into [LoopMix.bridge] (TransitionAlternatives / Echo).
     */
    fun shouldRunPhrasePlannerForBridge(
        currentAnalysis: TrackAnalysis,
        nextAnalysis: TrackAnalysis,
    ): Boolean = !shouldDeclineToMix(currentAnalysis, nextAnalysis)
}

/**
 * A failure is worth retrying only when something it depended on can change. A planner
 * refusal (no placement, track too short, no boundary) is a pure function of the two analyses
 * and the position: the same request refuses again, so retrying only re-runs preparation (63 of
 * 63 retries failed again on the owner's phone) and burns the time the fallback needs.
 * Missing analysis, a transient decode/probe failure and a cancelled prep can recover.
 */
internal fun isRetryableRefusal(reason: com.music.bitchord.djmix.core.contracts.RefusalReason?): Boolean =
    when (reason) {
        com.music.bitchord.djmix.core.contracts.RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
        com.music.bitchord.djmix.core.contracts.RefusalReason.TRACK_TOO_SHORT,
        com.music.bitchord.djmix.core.contracts.RefusalReason.NO_ELIGIBLE_BOUNDARY -> false
        else -> true
    }

/**
 * A terminal mix failure is recoverable when [isRetryableRefusal]: retry the same pair while its
 * track is still current, bounded, with a cooldown so a genuinely impossible pair cannot spin.
 * Without this, one refusal (an analysis still landing, a transient decode/probe
 * failure, a stale placement) left that pair without any mix for the whole song.
 *
 * Only while a fresh preparation can still finish: a retry re-admits the pair, and a pair in
 * preparation does not take the classic crossfade. vc116 retried down to 18 s before the end;
 * a slow (locked-phone) preparation then outlived the song and the track hard-cut.
 */
internal fun shouldRetryFailedPair(
    samePair: Boolean,
    failed: Boolean,
    nativeRendererAvailable: Boolean,
    attempts: Int,
    sinceFailureMs: Long,
    remainingMs: Long,
    retryable: Boolean = true,
): Boolean = samePair && failed && nativeRendererAvailable && retryable &&
    attempts < FAILED_PAIR_MAX_ATTEMPTS && sinceFailureMs >= FAILED_PAIR_RETRY_COOLDOWN_MS &&
    remainingMs >= FAILED_PAIR_RETRY_MIN_REMAINING_MS

/**
 * A preparation that still has no plan this close to the end can no longer mix natively.
 * It yields to the classic crossfade so the song never ends on a hard cut.
 */
internal fun shouldYieldPlanlessPrep(planless: Boolean, remainingMs: Long): Boolean =
    planless && remainingMs <= PLANLESS_PREP_YIELD_MS

/**
 * The position at which the hard watchdog forces an emergency mix for the current pair.
 *
 * [plannedStartMs] must belong to THIS pair (null when nothing is planned for it). It used to
 * be read from controller fields that outlive the pair they were set for, so the previous song's
 * exit (121398, 168887) fired the emergency 50 to 106 s early in the next song. With no plan for
 * the pair only the end-of-song deadline applies, and that deadline is the guarantee that a
 * song never ends without a transition.
 */
internal fun hardWatchdogTriggerPosMs(durationMs: Long, twoBarsMs: Long, plannedStartMs: Long?): Long {
    val eofDeadlineMs = durationMs - maxOf(twoBarsMs, HARD_WATCHDOG_MIN_EOF_MS)
    val planDeadlineMs = plannedStartMs?.takeIf { it in 1L until durationMs }?.let { it - twoBarsMs }
    return if (planDeadlineMs != null) minOf(planDeadlineMs, eofDeadlineMs) else eofDeadlineMs
}

private const val FAILED_PAIR_RETRY_COOLDOWN_MS = 8_000L
private const val FAILED_PAIR_MAX_ATTEMPTS = 6
private const val FAILED_PAIR_RETRY_MIN_REMAINING_MS = 60_000L
private const val PLANLESS_PREP_YIELD_MS = 25_000L
