package com.music.bitchord.playback.smart

/** Identity, rather than media ID alone, owns publication and cleanup of a pass. */
internal class AnalysisWorkRegistry {
    class Work(val trackId: String, val queuedAtMs: Long) {
        @Volatile var cancelled = false
            private set
        @Volatile var startedAtMs: Long? = null
            private set

        fun cancel() { cancelled = true }
        fun start(nowMs: Long) { startedAtMs = nowMs }
        fun expired(nowMs: Long, budgetMs: Long): Boolean =
            startedAtMs?.let { nowMs - it >= budgetMs } == true
    }

    private val current = HashMap<String, Work>()
    // Cancelled native calls remain here until their own finally runs. Never release their budget early.
    private val executing = HashSet<Work>()

    @Synchronized fun claim(trackId: String, nowMs: Long): Work? {
        if (current[trackId]?.cancelled == false) return null
        return Work(trackId, nowMs).also { current[trackId] = it }
    }

    @Synchronized fun start(work: Work, nowMs: Long): Boolean {
        if (!isCurrent(work)) return false
        work.start(nowMs)
        executing.add(work)
        return true
    }

    @Synchronized fun isCurrent(work: Work): Boolean = current[work.trackId] === work && !work.cancelled
    @Synchronized fun publishIfCurrent(work: Work, publish: () -> Unit): Boolean {
        if (!isCurrent(work)) return false
        publish()
        return true
    }
    @Synchronized operator fun contains(trackId: String): Boolean = current[trackId]?.cancelled == false
    @Synchronized fun isEmpty(): Boolean = current.values.none { !it.cancelled } && executing.isEmpty()
    fun isNotEmpty(): Boolean = !isEmpty()
    @Synchronized fun any(predicate: (String) -> Boolean): Boolean = current.values.any { !it.cancelled && predicate(it.trackId) }

    @Synchronized fun cancel(trackId: String) { current.remove(trackId)?.cancel() }
    @Synchronized fun retain(trackIds: Set<String>): List<String> {
        val removed = current.keys.filter { it !in trackIds }
        removed.forEach { current.remove(it)?.cancel() }
        return removed
    }

    @Synchronized fun finish(work: Work) {
        if (current[work.trackId] === work) current.remove(work.trackId)
        executing.remove(work)
    }
}

/**
 * Runs [release] once the owner has been idle for [delayMs].
 *
 * A check that fires while work is still running reschedules itself another
 * [delayMs] out instead of dropping the release: previously the single
 * scheduled check was consumed by the miss, and nothing scheduled the next
 * one, so warm native sessions stayed resident indefinitely whenever the
 * check happened to land during a long pass. [cancel] (new work arriving)
 * drops the pending check; the next completion schedules a fresh one.
 */
internal class IdleReleaseScheduler(
    private val delayMs: Long,
    private val executor: java.util.concurrent.ScheduledExecutorService,
    private val release: () -> Unit,
) {
    private val lock = Any()
    private var future: java.util.concurrent.ScheduledFuture<*>? = null

    /** Schedules a check [delayMs] out, replacing any pending one. No-op while [isIdle] is false. */
    fun scheduleIfIdle(isIdle: () -> Boolean) {
        if (!isIdle()) return
        schedule(isIdle)
    }

    /** Drops the pending check without releasing. */
    fun cancel() {
        synchronized(lock) {
            try {
                future?.cancel(false)
            } catch (_: Throwable) {
            }
            future = null
        }
    }

    private fun schedule(isIdle: () -> Boolean) {
        synchronized(lock) {
            try {
                future?.cancel(false)
            } catch (_: Throwable) {
            }
            future = executor.schedule(
                {
                    if (isIdle()) {
                        synchronized(lock) { future = null }
                        release()
                    } else {
                        // Missed the idle window: check again after another delay
                        // rather than abandoning the release until the next
                        // completion happens to schedule one.
                        schedule(isIdle)
                    }
                },
                delayMs,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
        }
    }
}

/** Bounded transient retry. Pair/occurrence changes reset it; ticks do not. */
internal class AnalysisRetryGate {
    private data class Failure(val key: String, val count: Int, val retryAtMs: Long)
    private val failures = HashMap<String, Failure>()

    @Synchronized fun allow(trackId: String, key: String, nowMs: Long): Boolean {
        val failure = failures[trackId]?.takeIf { it.key == key } ?: return true
        return failure.count < 2 && nowMs >= failure.retryAtMs
    }
    @Synchronized fun failed(trackId: String, key: String, nowMs: Long) {
        val count = failures[trackId]?.takeIf { it.key == key }?.count ?: 0
        if (failures.size >= 512) failures.clear()
        failures[trackId] = Failure(key, count + 1, nowMs + 8_000L)
    }
    @Synchronized fun reset(trackId: String) { failures.remove(trackId) }
}

/**
 * A V3 lookup that found no usable structure map for an unchanged input. Kept apart from the
 * PCM attempt so an unchanged miss is not re-claimed on every idle tick: it is honoured for
 * [recheckMs], and dropped when the input key changes, the store is written, or the pair changes.
 */
internal class StructureRestoreMisses(private val recheckMs: Long = 60_000L) {
    private data class Miss(val key: String, val atMs: Long)
    private val misses = HashMap<String, Miss>()

    @Synchronized fun recorded(trackId: String, key: String, nowMs: Long): Boolean =
        misses[trackId]?.let { it.key == key && nowMs - it.atMs < recheckMs } == true
    @Synchronized fun miss(trackId: String, key: String, nowMs: Long) {
        if (misses.size >= 512) misses.clear()
        misses[trackId] = Miss(key, nowMs)
    }
    @Synchronized fun reset(trackId: String) { misses.remove(trackId) }
}
