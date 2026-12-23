package com.music.bitchord.playback.smart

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
 * Admission counts ALL remaining required windows plus the replan estimate;
 * mid-window, only estimated *remaining* work is compared with the time left,
 * so an admitted job running at estimate speed is never killed by its own
 * full-window estimate, and an overrunning job is stopped only by the hard
 * cutoff (the caller's deadline), never by estimate alone. Unknown estimates
 * never refuse.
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
)

/** Measured ms-per-audio-second from completed windows (EMA). Null until measured. */
internal class StemTimingTracker {
    private var msPerSecond: Double? = null

    @Synchronized
    fun record(audioSeconds: Double, elapsedMs: Long) {
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0 || elapsedMs <= 0L) return
        val sample = elapsedMs / audioSeconds
        val previous = msPerSecond
        msPerSecond = if (previous == null) sample else previous * 0.5 + sample * 0.5
    }

    @Synchronized
    fun estimateMs(audioSeconds: Double): Long? {
        val rate = msPerSecond ?: return null
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0) return null
        return (rate * audioSeconds).toLong().coerceAtLeast(0L)
    }
}

/** Measured replan+build time after stems are ready (EMA). Null until measured. */
internal class StemReplanTracker {
    private var emaMs: Double? = null

    @Synchronized
    fun record(elapsedMs: Long) {
        if (elapsedMs <= 0L) return
        val previous = emaMs
        emaMs = if (previous == null) elapsedMs.toDouble() else previous * 0.5 + elapsedMs * 0.5
    }

    @Synchronized
    fun estimateMs(): Long? = emaMs?.toLong()
}

/**
 * Purpose/cutoff state for both lanes plus the measured estimators. Thread-safe;
 * all decisions are pure functions of the supplied clocks so unit tests can
 * simulate elapsed/remaining time without sleeping.
 */
internal class StemSchedule {
    val timings = StemTimingTracker()
    val replan = StemReplanTracker()

    private var seqCounter = 0L
    private var activeTarget: StemToken? = null
    private val closedAttempts = LinkedHashSet<Pair<Pair<String, String>, Long>>()
    private var commitGeneration: Long? = null
    private var latestGeneration = Long.MIN_VALUE

    private class InFlight(val token: StemToken, val startSec: Double, val endSec: Double, val startedMs: Long)

    private var inFlight: InFlight? = null

    /** Target window bounds per track, set once EnginePlayer computes them. */
    private var targetWindows: Map<String, Pair<Double, Double>> = emptyMap()

    @Synchronized
    fun onTargetWindows(token: StemToken, windows: Map<String, Pair<Double, Double>>) {
        if (activeTarget == token) targetWindows = windows
    }

    @Synchronized
    fun targetWindowFor(trackId: String): Pair<Double, Double>? = targetWindows[trackId]

    /** A target was issued for (pair, generation). Reopens that attempt. */
    @Synchronized
    fun onTargetIssued(pair: Pair<String, String>, generation: Long): StemToken {
        latestGeneration = maxOf(latestGeneration, generation)
        expireCommitIfSuperseded(generation)
        closedAttempts.remove(pair to generation)
        val token = StemToken(pair, generation, ++seqCounter)
        activeTarget = token
        targetWindows = emptyMap()
        return token
    }

    /** Prefetch identity: snapshots the latest generation seen for the pair. */
    @Synchronized
    fun beginPrefetch(pair: Pair<String, String>): StemToken =
        StemToken(pair, latestGeneration, ++seqCounter)

    /** This attempt missed (any reason, incl. superseded): closes only itself. */
    @Synchronized
    fun onAttemptClosed(token: StemToken) = onAttemptClosed(token.pair, token.generation)

    @Synchronized
    fun onAttemptClosed(pair: Pair<String, String>, generation: Long) {
        latestGeneration = maxOf(latestGeneration, generation)
        closedAttempts.add(pair to generation)
        if (closedAttempts.size > 32) closedAttempts.remove(closedAttempts.first())
        if (activeTarget?.pair == pair && activeTarget?.generation == generation) {
            activeTarget = null
            targetWindows = emptyMap()
        }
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

    @Synchronized
    fun onPrefetchWindowStarted(token: StemToken, startSec: Double, endSec: Double, nowMs: Long) {
        inFlight = InFlight(token, startSec, endSec, nowMs)
    }

    @Synchronized
    fun onPrefetchWindowFinished(token: StemToken) {
        if (inFlight?.token == token) inFlight = null
    }

    /**
     * Estimated remaining work for a target: the current window's remaining
     * estimate (full estimate minus elapsed, floored at 0) plus every later
     * required window plus the measured replan — or null when any component is
     * unmeasured (unknown estimates never refuse).
     *
     * @param remainingWindowSecs seconds of audio per remaining required window,
     *   current window first.
     */
    fun estimatedRemainingMs(remainingWindowSecs: List<Double>, elapsedInWindowMs: Long): Long? {
        if (remainingWindowSecs.isEmpty()) return null
        val replanMs = replan.estimateMs() ?: return null
        var total = replanMs
        for ((index, sec) in remainingWindowSecs.withIndex()) {
            val est = timings.estimateMs(sec) ?: return null
            total += if (index == 0) maxOf(0L, est - elapsedInWindowMs) else est
        }
        return total
    }

    /**
     * @param estimatedMs total estimated remaining work (see [estimatedRemainingMs]),
     *   null when unmeasured.
     * @param remainingMs time left before the cutoff in the caller's timeline,
     *   null when unknown (target lane only).
     * @param windowStartSec/windowEndSec this job's window (prefetch containment).
     * @param targetWindowSec the target window bounds, when a target is active.
     * @param nowMs caller clock matching [onPrefetchWindowStarted]'s.
     */
    @Synchronized
    fun decide(
        purpose: StemPurpose,
        token: StemToken,
        estimatedMs: Long?,
        remainingMs: Long?,
        windowStartSec: Double = 0.0,
        windowEndSec: Double = 0.0,
        targetWindowSec: Pair<Double, Double>? = null,
        nowMs: Long = 0L,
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
        if (committed != null && token.generation >= committed) return StemGateDecision.STOP_COMMIT_HANDOVER
        val target = activeTarget
        if (target != null && target.pair == token.pair) {
            // Superseded — unless this very window is in flight, contains the
            // target window, and is estimated ready first (throwing away a
            // nearly-done containing tile to restart would waste the work).
            val flight = inFlight
            if (flight != null && flight.token == token && targetWindowSec != null &&
                flight.startSec <= targetWindowSec.first && flight.endSec >= targetWindowSec.second &&
                windowStartSec == flight.startSec && windowEndSec == flight.endSec
            ) {
                val flightRemaining = timings.estimateMs(flight.endSec - flight.startSec)
                    ?.let { maxOf(0L, it - (nowMs - flight.startedMs)) }
                val targetEstimate = timings.estimateMs(targetWindowSec.second - targetWindowSec.first)
                if (flightRemaining != null && targetEstimate != null && flightRemaining < targetEstimate) {
                    return StemGateDecision.RUN
                }
            }
            return StemGateDecision.STOP_PURPOSE_SUPERSEDED
        }
        return StemGateDecision.RUN
    }
}
