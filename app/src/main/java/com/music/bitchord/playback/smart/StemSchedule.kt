package com.music.bitchord.playback.smart

/**
 * Why a separation job exists, and the gate that stops it the moment it can no
 * longer serve that purpose (Wave 6 stem scheduling).
 *
 * [TARGET] is the live upgrade path: EnginePlayer named the exact windows the
 * likely plan needs (`engine.stem_target`) and gave them a deadline on the
 * outgoing track's timeline.
 *
 * [PREFETCH] is speculative warming of generic tiles for a pair whose plan is
 * not yet known. It is useful only until a target is issued for that pair, the
 * pair closes (miss / commit / script start / handover), or the player enters
 * the commit-to-handover interval — after which every core belongs to the
 * sound already committed.
 *
 * Musical selection is untouched: the gate never chooses recipes or windows,
 * it only refuses work that cannot be used. Cached stems never consult the
 * gate (callers check coverage first, as before).
 */
internal enum class StemPurpose { TARGET, PREFETCH }

internal enum class StemGateDecision {
    RUN,

    /** Prefetch for a pair whose exact target windows are now the job. */
    STOP_PURPOSE_SUPERSEDED,

    /** The pair missed, committed, started, or handed over: no purpose remains. */
    STOP_PAIR_CLOSED,

    /** Between script commit and handover: later-pair prefetch must stay off the cores. */
    STOP_COMMIT_HANDOVER,

    /** Measured estimate says this window cannot finish before its cutoff. */
    STOP_ESTIMATED_LATE,
}

/**
 * Measured separation speed, in wall-clock milliseconds per second of audio,
 * from windows that actually completed. Unknown until the first completion —
 * callers must not refuse on an unknown estimate.
 */
internal class StemTimingTracker {
    private var msPerSecond: Double? = null

    @Synchronized
    fun record(audioSeconds: Double, elapsedMs: Long) {
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0 || elapsedMs <= 0L) return
        val sample = elapsedMs / audioSeconds
        val previous = msPerSecond
        msPerSecond = if (previous == null) sample else previous * 0.5 + sample * 0.5
    }

    /** Estimated wall time for [audioSeconds], or null when nothing measured yet. */
    @Synchronized
    fun estimateMs(audioSeconds: Double): Long? {
        val rate = msPerSecond ?: return null
        if (!audioSeconds.isFinite() || audioSeconds <= 0.0) return null
        return (rate * audioSeconds).toLong().coerceAtLeast(0L)
    }
}

/** Thread-safe purpose/cutoff state for both stem lanes. Pure logic, JVM-testable. */
internal class StemScheduleGate {
    private var targetPair: Pair<String, String>? = null
    private val closedPairs = LinkedHashSet<Pair<String, String>>()
    private var commitToHandoverActive = false

    /**
     * A target was issued for [pair]: prefetch for that pair is superseded from
     * here on, and a previously closed pair (seek back to the same songs) is
     * explicitly reopened by the newer intent.
     */
    @Synchronized
    fun onTargetIssued(pair: Pair<String, String>) {
        targetPair = pair
        closedPairs.remove(pair)
    }

    /** Miss, commit, script start, or handover for [pair]: no purpose remains. */
    @Synchronized
    fun onPairClosed(pair: Pair<String, String>) {
        closedPairs.add(pair)
        if (closedPairs.size > 16) closedPairs.remove(closedPairs.first())
        if (targetPair == pair) targetPair = null
    }

    @Synchronized
    fun onCommitHandoverStart() {
        commitToHandoverActive = true
    }

    @Synchronized
    fun onHandover() {
        commitToHandoverActive = false
    }

    /**
     * @param estimatedMs predicted wall time for the window, null when unknown
     *   (unknown estimates never refuse).
     * @param remainingMs time left before the cutoff in the caller's timeline
     *   (target lane only), null when unknown.
     */
    @Synchronized
    fun decide(
        purpose: StemPurpose,
        pair: Pair<String, String>,
        estimatedMs: Long?,
        remainingMs: Long?,
    ): StemGateDecision {
        if (pair in closedPairs) return StemGateDecision.STOP_PAIR_CLOSED
        if (purpose == StemPurpose.PREFETCH) {
            if (pair == targetPair) return StemGateDecision.STOP_PURPOSE_SUPERSEDED
            if (commitToHandoverActive) return StemGateDecision.STOP_COMMIT_HANDOVER
        }
        if (purpose == StemPurpose.TARGET && estimatedMs != null && remainingMs != null &&
            estimatedMs > remainingMs
        ) {
            return StemGateDecision.STOP_ESTIMATED_LATE
        }
        return StemGateDecision.RUN
    }
}
