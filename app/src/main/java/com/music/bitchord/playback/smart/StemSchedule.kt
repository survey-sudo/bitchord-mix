package com.music.bitchord.playback.smart

import kotlin.math.roundToLong

/**
 * Why a separation job exists, and the gate that stops it the moment it can no
 * longer serve that purpose (stem scheduling).
 *
 * [TARGET] is the live upgrade path: EnginePlayer named the exact windows the
 * likely plan needs (`engine.stem_target`) and gave them a deadline on the
 * outgoing track's timeline. [PREFETCH] is speculative warming of generic
 * tiles for a pair whose plan is not yet known.
 *
 * Identity is attempt-scoped, never just the song pair: a target token carries
 * (pair, generation). A late miss from an old generation closes only its own
 * attempt; a stale token can never stop a newer target for the same pair, and
 * closing for "superseded" never blocks the next attempt or its prefetch.
 * The commit→handover interval is likewise tied to the committed generation
 * and expires on any newer generation, so seek/stop/queue-edit/new-pair exits
 * can never leave later prefetch permanently off.
 *
 * Estimates are measured (completed windows + measured replan/build time).
 * Admission counts all remaining *uncached* required windows plus the replan
 * estimate; mid-window, only estimated *remaining* work is compared with the
 * time left, so an admitted job running at estimate speed is never killed by
 * its own full-window estimate. An estimate stop can still fire when later
 * windows plus replan no longer fit before the cutoff — that is estimation
 * doing its job, distinct from the hard cutoff (the caller's deadline, which
 * applies regardless). An unmeasured separation rate never refuses; an
 * unmeasured replan counts as 0 (lower bound). A prefetch held by
 * commit→handover waits (yield) instead of refusing, and resumes by itself
 * when the hold expires; it is never dropped (it waits in the existing
 * admission poll, holding no lane or permit).
 *
 * Musical selection is untouched: the gate never chooses recipes or windows.
 * Cached stems never consult the gate (callers check coverage first).
 */
internal enum class StemPurpose { TARGET, PREFETCH }

internal enum class StemGateDecision {
    RUN,

    /** Prefetch for a pair whose exact target windows are now the job. */
    STOP_PURPOSE_SUPERSEDED,

    /** This attempt missed, committed, started, or handed over: purpose ended. */
    STOP_PAIR_CLOSED,

    /** A newer target for the same pair superseded this token. */
    STOP_STALE_TOKEN,

    /** Between script commit and handover of the committed generation. */
    STOP_COMMIT_HANDOVER,

    /** Measured remaining work cannot beat the cutoff. */
    STOP_ESTIMATED_LATE,
}

/** Attempt identity: song pair + player generation + issue sequence. */
internal data class StemToken(
    val pair: Pair<String, String>,
    val generation: Long,
    val seq: Long,
    /** Work for the pair after this one that goes on while the mix plays: the commit→handover hold does not apply. */
    val throughMix: Boolean = false,
)

/**
 * Measured cost per SCNet chunk (EMA). The phone measures a chunk's cold first pass at about
 * 38 s against about 25 s for the later chunks of the same run ([FIRST_CHUNK_EXTRA_RATIO] = 13/25);
 * the first chunk of a separation run pays that extra once, later windows in the run do not.
 * A sample records its total elapsed time and chunk count, so its steady per-chunk cost is
 * elapsed / (chunks + extra ratio) for a first window and elapsed / chunks for a warm later window.
 * Null until measured; callers never refuse on an unmeasured rate.
 *
 * [remembered] is this phone's rate from an earlier run of the app and [remember] stores each new one. It serves only
 * [rememberedEstimateMs], for lookahead work: a target is never refused on it, so a rate saved on a hot day cannot
 * keep itself alive.
 */
internal class StemTimingTracker(
    private val remembered: () -> Double? = { null },
    private val remember: (Double) -> Unit = {},
) {
    private var msPerChunk: Double? = null

    @Synchronized
    fun record(audioSeconds: Double, elapsedMs: Long, firstChunk: Boolean = true) {
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0 || elapsedMs <= 0L) return
        val chunks = StemChunks.count(audioSeconds)
        if (chunks <= 0) return
        val effectiveChunks = chunks + if (firstChunk) FIRST_CHUNK_EXTRA_RATIO else 0.0
        val sample = elapsedMs / effectiveChunks
        val previous = msPerChunk
        val next = if (previous == null) sample else previous * 0.5 + sample * 0.5
        msPerChunk = next
        remember(next)
    }

    /** [estimateMs], or before anything was measured in this run the estimate from the last one. */
    fun rememberedEstimateMs(audioSeconds: Double): Long? {
        estimateMs(audioSeconds)?.let { return it }
        val rate = remembered()?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0) return null
        val chunks = StemChunks.count(audioSeconds)
        return if (chunks <= 0) null else (rate * (chunks + FIRST_CHUNK_EXTRA_RATIO)).toLong()
    }

    @Synchronized
    fun estimateMs(audioSeconds: Double, firstChunk: Boolean = true): Long? {
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0) return null
        val chunks = StemChunks.count(audioSeconds)
        if (chunks <= 0) return null
        return estimateChunksMs(chunks, firstChunk)
    }

    /** Estimated cost of [chunks] chunks; the first chunk of a run includes its measured extra. */
    @Synchronized
    fun estimateChunksMs(chunks: Int, firstChunk: Boolean = true): Long? {
        val steady = msPerChunk ?: return null
        if (chunks <= 0) return null
        val effective = chunks + if (firstChunk) FIRST_CHUNK_EXTRA_RATIO else 0.0
        return (steady * effective).toLong().coerceAtLeast(0L)
    }
}

/** The phone's measured first-chunk premium: (38 s - 25 s) / 25 s. */
internal const val FIRST_CHUNK_EXTRA_RATIO = 0.52

/**
 * Measured replan+build time after stems are ready (EMA), kept separate for the
 * cheap frozen-plan rebuild (`engineStemSession`) and the full replan
 * (`engineSession`): mixing them in one average would let one frozen rebuild
 * roughly halve the figure used to judge a full replan. Null until measured.
 */
internal class StemReplanTracker {
    private var fullMs: Double? = null
    private var frozenMs: Double? = null

    @Synchronized
    fun record(elapsedMs: Long, frozenPlan: Boolean) {
        if (elapsedMs <= 0L) return
        if (frozenPlan) {
            frozenMs = blend(frozenMs, elapsedMs)
        } else {
            fullMs = blend(fullMs, elapsedMs)
        }
    }

    @Synchronized
    fun estimateMs(frozenPlan: Boolean): Long? = (if (frozenPlan) frozenMs else fullMs)?.toLong()

    private fun blend(previous: Double?, elapsedMs: Long): Double =
        if (previous == null) elapsedMs.toDouble() else previous * 0.5 + elapsedMs * 0.5
}

/**
 * Timing-sample guard: learn only from a freshly computed, complete window of
 * the *current* attempt. Cache hits and partial (aborted Stage B) results add
 * no sample; a window that finished too late for its cutoff still samples
 * (dropping slow samples would bias the rate fast), but a stale attempt's
 * sample never reaches the estimator.
 */
internal fun shouldRecordTimingSample(status: String, windowReady: Boolean, tokenCurrent: Boolean): Boolean =
    status == "computed" && windowReady && tokenCurrent

/**
 * The 45 s lead rule: always for prefetch; for a target only at the START
 * (admission) and only while the separation rate is unmeasured (no estimate
 * exists to judge the cutoff with). Never mid-window, so an admitted target
 * is never killed by the lead rule shortening as playback advances.
 */
internal fun leadTimeForPurpose(
    purpose: StemPurpose,
    leadMs: Long?,
    rateMeasured: Boolean,
    admission: Boolean,
): Long? = when {
    purpose == StemPurpose.PREFETCH -> leadMs
    admission && !rateMeasured -> leadMs
    else -> Long.MAX_VALUE
}

/**
 * Where the analysis expects this song to be left. An analysis restored from the store has no mix-out point, and a song
 * without an outro section has no outro either: such a song plays to its end. Null only when its length is unknown too,
 * which the lead rule reads as "no time left".
 */
internal fun latestExitMs(analysis: TrackAnalysis): Long? =
    listOf(analysis.mixOutTime, analysis.outroStartTime, analysis.contentEndTime, analysis.duration)
        .firstOrNull { it.isFinite() && it > 0.0 }?.let { (it * 1000.0).roundToLong() }

/**
 * Real target lead on the caller's timeline: transition start (the target's
 * [com.music.bitchord.playback.engine.EngineStemTarget.exitMs] — frozen exit same-plan,
 * hint exit for a full upgrade) minus live position, or null when either is
 * unknown. This is the quantity [com.music.bitchord.playback.djmix.StemBudgetGate.leadTimeMs]
 * judges (`frozenExitMs − positionMs`), NOT the commit deadline, which sits
 * one commit lead (plus the 15 s full-upgrade margin) earlier and remains the
 * measured-estimate/expiry cutoff only.
 */
internal fun targetLeadMs(transitionStartMs: Long?, positionMs: Long?): Long? =
    if (transitionStartMs == null || positionMs == null || positionMs < 0L) null else transitionStartMs - positionMs

/**
 * Lead judged at the fresh-separation boundary (review-2 N2 remainder): the
 * point after every wait — admission poll, stem lane, shared permit, decode —
 * and after the cache miss, immediately before the first separation call.
 * A cold target (unmeasured rate) is rejudged there against its real
 * transition-start timing, not the analysis exit admission saw earlier; when
 * real timing is unavailable the analysis-exit lead is rejudged instead. A
 * measured-rate target keeps the deadline estimate (no lead), prefetch keeps
 * its analysis lead, and mid-window polls never consult this — admitted work
 * is not lead-killed as playback advances.
 */
internal fun boundaryLeadMs(
    purpose: StemPurpose,
    transitionStartMs: Long?,
    positionMs: Long?,
    analysisLeadMs: Long?,
    rateMeasured: Boolean,
): Long? = when {
    purpose == StemPurpose.PREFETCH -> analysisLeadMs
    rateMeasured -> Long.MAX_VALUE
    else -> targetLeadMs(transitionStartMs, positionMs) ?: analysisLeadMs
}

/**
 * Purpose/cutoff state for both lanes plus the measured estimators. Thread-safe;
 * all decisions are pure functions of the supplied clocks so unit tests can
 * simulate elapsed/remaining time without sleeping.
 */
internal class StemSchedule(val timings: StemTimingTracker = StemTimingTracker()) {
    val replan = StemReplanTracker()

    private var seqCounter = 0L
    private var activeTarget: StemToken? = null
    private val closedAttempts = LinkedHashSet<Pair<Pair<String, String>, Long>>()
    private var commitGeneration: Long? = null
    private var latestGeneration = Long.MIN_VALUE

    /** A target was issued for (pair, generation). Reopens that attempt. */
    @Synchronized
    fun onTargetIssued(pair: Pair<String, String>, generation: Long): StemToken {
        latestGeneration = maxOf(latestGeneration, generation)
        expireCommitIfSuperseded(generation)
        closedAttempts.remove(pair to generation)
        val token = StemToken(pair, generation, ++seqCounter)
        activeTarget = token
        return token
    }

    /** Prefetch identity: snapshots the latest generation seen for the pair. */
    @Synchronized
    fun beginPrefetch(pair: Pair<String, String>, throughMix: Boolean = false): StemToken =
        StemToken(pair, latestGeneration, ++seqCounter, throughMix)

    /** This attempt missed (any reason, incl. superseded): closes only itself, never a newer target of its generation. */
    @Synchronized
    fun onAttemptClosed(token: StemToken) {
        val current = activeTarget
        if (current != null && current != token && current.pair == token.pair && current.generation == token.generation) return
        onAttemptClosed(token.pair, token.generation)
    }

    @Synchronized
    fun onAttemptClosed(pair: Pair<String, String>, generation: Long) {
        latestGeneration = maxOf(latestGeneration, generation)
        closedAttempts.add(pair to generation)
        if (closedAttempts.size > 32) closedAttempts.remove(closedAttempts.first())
        if (activeTarget?.pair == pair && activeTarget?.generation == generation) {
            activeTarget = null
        }
    }

    /**
     * In-place seek back with the script kept armed (generation unchanged):
     * the attempt's purpose returns, so un-close it and lift any commit hold
     * of this generation — otherwise a closed pair would stay closed for
     * prefetch until some unrelated generation change.
     */
    @Synchronized
    fun onAttemptRevived(pair: Pair<String, String>, generation: Long) {
        closedAttempts.remove(pair to generation)
        if (commitGeneration == generation) commitGeneration = null
    }

    /** SCRIPT_COMMITTED for [generation]: pair purpose ends, prefetch waits for handover. */
    @Synchronized
    fun onCommit(pair: Pair<String, String>, generation: Long) {
        onAttemptClosed(pair, generation)
        commitGeneration = generation
    }

    /** HANDOVER (or gapless/queue-end) for [generation]: the interval ends. */
    @Synchronized
    fun onHandover(pair: Pair<String, String>, generation: Long) {
        onAttemptClosed(pair, generation)
        val committed = commitGeneration
        if (committed != null && generation >= committed) commitGeneration = null
    }

    /** Any newer generation (seek, stop, replan, new pair) expires the commit hold. */
    @Synchronized
    fun onGeneration(generation: Long) {
        latestGeneration = maxOf(latestGeneration, generation)
        expireCommitIfSuperseded(generation)
    }

    private fun expireCommitIfSuperseded(generation: Long) {
        val committed = commitGeneration
        if (committed != null && generation > committed) commitGeneration = null
    }

    /**
     * Estimated remaining work for a target: the current window's remaining
     * estimate (full estimate minus elapsed, floored at 0) plus every later
     * *uncached* required window plus the measured replan for this plan kind —
     * or null when the separation rate is unmeasured. An unmeasured replan
     * counts as 0: the sum is then a lower bound, so it can never refuse
     * work that would actually fit (it can only miss a refusal it could not
     * have justified anyway).
     *
     * @param remainingWindowSecs seconds of audio per remaining uncached window,
     *   current window first. Cached windows must already be excluded by the
     *   caller (they cost no separation; counting them wrongly refuses work
     *   that would fit).
     * @param firstChunkExtra true when the first chunk of this remaining work is
     *   still a cold first pass (the start of a separation run); false for later
     *   windows of the same warm run.
     */
    fun estimatedRemainingMs(
        remainingWindowSecs: List<Double>,
        elapsedInWindowMs: Long,
        frozenPlan: Boolean,
        firstChunkExtra: Boolean = true,
    ): Long? {
        if (remainingWindowSecs.isEmpty()) return null
        val replanMs = replan.estimateMs(frozenPlan) ?: 0L
        var total = replanMs
        val firstChunks = StemChunks.count(remainingWindowSecs[0])
        if (firstChunks <= 0) return null
        val firstEst = timings.estimateChunksMs(firstChunks, firstChunkExtra) ?: return null
        total += maxOf(0L, firstEst - elapsedInWindowMs)
        var laterChunks = 0
        for (index in 1 until remainingWindowSecs.size) {
            val chunks = StemChunks.count(remainingWindowSecs[index])
            if (chunks <= 0) return null
            laterChunks += chunks
        }
        if (laterChunks > 0) {
            val laterEst = timings.estimateChunksMs(laterChunks, firstChunk = false) ?: return null
            total += laterEst
        }
        return total
    }

    /** Loop-top admission: total measured remaining work vs time to cutoff. */
    @Synchronized
    fun admission(
        purpose: StemPurpose,
        token: StemToken,
        uncoveredSecs: List<Double>,
        remainingMs: Long?,
        frozenPlan: Boolean,
        firstChunkExtra: Boolean = true,
    ): StemGateDecision = decide(
        purpose, token, estimatedRemainingMs(uncoveredSecs, 0L, frozenPlan, firstChunkExtra), remainingMs,
    )

    /**
     * Mid-window abort cause for the schedule, or null to keep running.
     * `yield_commit_handover` is a *yield* (the window retries after the hold
     * expires — prefetch is waited, never dropped); every other non-RUN is a
     * terminal `schedule_stop`.
     */
    @Synchronized
    fun abortCause(
        purpose: StemPurpose,
        token: StemToken,
        uncoveredSecs: List<Double>,
        elapsedInWindowMs: Long,
        remainingMs: Long?,
        frozenPlan: Boolean,
        firstChunkExtra: Boolean = true,
    ): String? = when (
        val decision = decide(
            purpose, token,
            estimatedRemainingMs(uncoveredSecs, elapsedInWindowMs, frozenPlan, firstChunkExtra), remainingMs,
        )
    ) {
        StemGateDecision.RUN -> null
        StemGateDecision.STOP_COMMIT_HANDOVER -> "yield_commit_handover"
        else -> "schedule_stop"
    }

    /** True when [token] still owns the current attempt (timing-sample currency). */
    @Synchronized
    fun isCurrentAttempt(purpose: StemPurpose, token: StemToken): Boolean {
        expireCommitIfSuperseded(token.generation)
        return if (purpose == StemPurpose.TARGET) {
            activeTarget == token && (token.pair to token.generation) !in closedAttempts
        } else {
            closedAttempts.none { (closedPair, closedGen) ->
                closedPair == token.pair && closedGen >= token.generation
            } && activeTarget?.let { it.pair != token.pair || it.generation < token.generation } != false
        }
    }

    /**
     * @param estimatedMs total estimated remaining work (see [estimatedRemainingMs]),
     *   null when unmeasured.
     * @param remainingMs time left before the cutoff in the caller's timeline,
     *   null when unknown (target lane only; also null while paused, when wall
     *   time is unlimited and estimate refusal would be wrong).
     */
    @Synchronized
    fun decide(
        purpose: StemPurpose,
        token: StemToken,
        estimatedMs: Long?,
        remainingMs: Long?,
    ): StemGateDecision {
        expireCommitIfSuperseded(token.generation)
        val attempt = token.pair to token.generation
        if (purpose == StemPurpose.TARGET) {
            if (attempt in closedAttempts) return StemGateDecision.STOP_PAIR_CLOSED
            if (activeTarget != token) return StemGateDecision.STOP_STALE_TOKEN
            if (estimatedMs != null && remainingMs != null && estimatedMs > remainingMs) {
                return StemGateDecision.STOP_ESTIMATED_LATE
            }
            return StemGateDecision.RUN
        }
        // PREFETCH: closed when an attempt for this pair at or after this
        // token's generation closed (a prefetch begun before that generation
        // was known still belongs to the closed era; one begun under a newer
        // generation is a fresh attempt and is not blocked by older closures).
        if (closedAttempts.any { (closedPair, closedGen) -> closedPair == token.pair && closedGen >= token.generation }) {
            return StemGateDecision.STOP_PAIR_CLOSED
        }
        val committed = commitGeneration
        if (committed != null && token.generation >= committed && !token.throughMix) return StemGateDecision.STOP_COMMIT_HANDOVER
        val target = activeTarget
        if (target != null && target.pair == token.pair) {
            return StemGateDecision.STOP_PURPOSE_SUPERSEDED
        }
        return StemGateDecision.RUN
    }
}

/** Lane result: every window ready, whether the schedule gate stopped it, and whether the device budget did. */
internal data class StemRunOutcome(val ready: Boolean, val scheduleRefused: Boolean, val budgetDeferred: Boolean = false)

/** prepareEngineStems verdict for EnginePlayer: a refused or deferred target never proceeds to the replan. */
internal enum class StemPrepOutcome { READY, SCHEDULE_REFUSED, BUDGET_DEFERRED, INCOMPLETE }
