package com.music.bitchord.playback.djmix

import java.util.concurrent.locks.ReentrantLock

/**
 * Process-wide single-permit heavy-job lock (vc104 PR-4 / ClubCraft resilience doctrine).
 *
 * Whole-track analysis (decode + ORT structure inference), SCNet stem separation and native
 * `LoopMixSession.prepare()` each raise peak RSS by tens of megabytes for one or two seconds.
 * Running any two at once is what pushes a 8 GB POCO F6 past its LMK kill threshold and
 * force-closes the app mid-mix. This lock serialises them so only one heavy job holds the
 * working set at a time; light work (planner, UI, telemetry, PCM slices) is never gated.
 *
 * Lock ordering: a holder of this lock may acquire the model/stem locks inside it, but a job that
 * already holds a lower-level lock must never wait for this one while another thread can hold this
 * lock and wait for that lower-level lock. Callers therefore take this lock *around* the whole
 * heavy body, never while blocking on another heavy job's completion.
 *
 * Fairness: `ReentrantLock(true)` keeps the stem/prep jobs from starving behind repeated analysis
 * passes. Reentrancy is supported because the native session build runs on the prep thread.
 */
object DjmixHeavyJobLock {

    @PublishedApi
    internal val lock = ReentrantLock(true)

    /** True while any heavy job holds the lock (diagnostics / tests). */
    val held: Boolean get() = lock.isLocked

    /** True when the current thread already holds the lock (diagnostics / tests). */
    val heldByCurrentThread: Boolean get() = lock.isHeldByCurrentThread

    /** True when another job is waiting to acquire the lock (diagnostics / tests). */
    val hasQueuedJobs: Boolean get() = lock.hasQueuedThreads()

    /**
     * Runs [block] with exclusive ownership of the heavy-job slot. Inline so callers may use
     * labelled non-local returns (e.g. `return@submit`) inside a heavy-job body.
     */
    inline fun <T> withHeavyJobLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** Runs [block] only when no other heavy job owns the slot; null when it is busy. */
    inline fun <T> tryWithHeavyJobLock(block: () -> T): T? {
        if (!lock.tryLock()) return null
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
