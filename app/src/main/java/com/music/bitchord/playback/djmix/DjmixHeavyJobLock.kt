package com.music.bitchord.playback.djmix

import android.os.Process
import com.music.bitchord.playback.smart.AudioCriticalWindow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * Three decoupled heavy-work lanes plus a small memory budget.
 *
 * Lane 0 (`djmix-render-build`) builds and verifies a native `LoopMixSession`. It holds a
 * reserved permit and never waits on stem separation or whole-track analysis.
 * Lane 1 (`djmix-fast-prep`) is two threads: cache/decode I/O, and light perception.
 * Lane 2 (`djmix-stems`) runs interruptible SCNet. It shares one memory permit with
 * legacy [withHeavyJobLock] callers (analysis) so those two working sets still do not
 * stack, while Lane 0 stays free.
 *
 * [withHeavyJobLock] and [tryWithHeavyJobLock] keep the historical exclusive, reentrant,
 * fair slot so callers outside this wave (whole-track analysis) compile and stay safe.
 */
object DjmixHeavyJobLock {

    val audioCriticalWindow get() = AudioCriticalWindow

    const val RENDER_THREAD = "djmix-render-build"
    const val FAST_IO_THREAD = "djmix-fast-prep-io"
    const val FAST_MIR_THREAD = "djmix-fast-prep-mir"
    const val STEM_THREAD = "djmix-stems"

    /** Target for a cooperative stem cancel once the user skips or the commit lead arrives. */
    const val STEM_CANCEL_TARGET_MS = 250L

    enum class Lane { RENDER_BUILD, FAST_IO, FAST_MIR, STEMS }

    /**
     * Polled by Lane 2 before and between stem chunks. Cancel is sticky until the token
     * is replaced by the next stem job. [generation] scopes the token to one player
     * attempt: a cancel addressed to an older generation must never land on a newer
     * job's token (late-cancel ownership), and unscoped (-1) tokens are never
     * cancelled by a scoped request.
     */
    class StemCancellationToken(val generation: Long = -1L) {
        private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        var cancelledAtNs: Long = 0L
            private set

        val isCancelled: Boolean get() = cancelled.get()

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                cancelledAtNs = System.nanoTime()
                AudioCriticalWindow.wakeWaiters()
            }
        }

        /** Returns false once cancellation has been requested. Safe to call between chunks. */
        fun beforeChunk(): Boolean = !isCancelled
    }

    @PublishedApi
    internal val sharedLock = ReentrantLock(true)

    /** Reserved for Lane 0. Stem and analysis jobs never acquire it. */
    @PublishedApi
    internal val renderPermit = ReentrantLock(false)

    private val fastIoSubmissionsCounter = AtomicInteger(0)
    private val activeStemToken = AtomicReference<StemCancellationToken?>(null)

    val fastIoSubmissions: Int get() = fastIoSubmissionsCounter.get()

    private val renderExecutor: ExecutorService = newLane(RENDER_THREAD, androidPriority = Process.THREAD_PRIORITY_URGENT_DISPLAY, slots = 1)
    private val fastIoExecutor: ExecutorService = newLane(FAST_IO_THREAD, androidPriority = Process.THREAD_PRIORITY_BACKGROUND, slots = 1)
    private val fastMirExecutor: ExecutorService = newLane(FAST_MIR_THREAD, androidPriority = Process.THREAD_PRIORITY_BACKGROUND, slots = 1)
    private val stemExecutor: ExecutorService = newLane(STEM_THREAD, androidPriority = Process.THREAD_PRIORITY_BACKGROUND, slots = 1)

    /** True while a legacy or Lane 2 job holds the shared memory permit. */
    val held: Boolean get() = sharedLock.isLocked

    /** True when the current thread holds the shared memory permit. */
    val heldByCurrentThread: Boolean get() = sharedLock.isHeldByCurrentThread

    /** True when another job is waiting on the shared memory permit. */
    val hasQueuedJobs: Boolean get() = sharedLock.hasQueuedThreads()

    /** True while Lane 0 is building a native session; background stem prefetch holds off meanwhile. */
    val renderBuildActive: Boolean get() = renderPermit.isLocked

    fun callingFromRenderLane(): Boolean = Thread.currentThread().name == RENDER_THREAD

    fun activeStemToken(): StemCancellationToken? = activeStemToken.get()

    /**
     * Opens the token Lane 2 will poll, scoped to [generation]. Replaces any previous token.
     * If [generation] was already cancelled while this job waited to start, the
     * returned token is pre-cancelled so the job skips native work entirely —
     * unless [honorRememberedCancels] is false. Callers that open their token
     * synchronously at submit time (StemWindowPlanner.separateBounded) opt out:
     * remembered cancels are keyed by generation numbers that are unique in
     * production but reuse small values across unit-test instances, and their
     * own `isAborted(generation)` check already covers the tiny open race.
     */
    fun openStemWork(generation: Long = -1L, honorRememberedCancels: Boolean = true): StemCancellationToken {
        val token = StemCancellationToken(generation)
        activeStemToken.set(token)
        if (honorRememberedCancels && generation >= 0L && generation in cancelledGenerations) token.cancel()
        return token
    }

    /**
     * Generations cancelled while their job was still queued (token not yet
     * opened by the lane thread). Without this memory a skip racing task
     * start would be lost and the queued job would run anyway. Bounded FIFO;
     * generations are monotonic per attempt so stale entries are inert.
     */
    private val cancelledGenerations = java.util.Collections.synchronizedSet(LinkedHashSet<Long>())

    /**
     * Signals the active Lane 2 job of [generation] to stop between chunks.
     * Identity-scoped: a late cancel for an older generation is a no-op if a
     * newer job's token is active, so it can never stop (or be charged to)
     * the current attempt. The generation is also remembered so a job whose
     * task has not started yet opens a pre-cancelled token instead of running.
     * Does not take the render permit.
     */
    fun cancelActiveStems(generation: Long) {
        if (generation >= 0L) {
            synchronized(cancelledGenerations) {
                cancelledGenerations.add(generation)
                while (cancelledGenerations.size > 64) cancelledGenerations.remove(cancelledGenerations.first())
            }
        }
        val token = activeStemToken.get()
        if (token != null && token.generation == generation) token.cancel()
    }

    /** Clears the active token only if it is still [token] (identity retire). */
    fun retireStemToken(token: StemCancellationToken) {
        if (activeStemToken.get() === token) activeStemToken.compareAndSet(token, null)
    }

    /**
     * Runs [block] on the shared memory permit. Reentrant and fair. This is the
     * backwards-compatible slot used by whole-track analysis and by Lane 2.
     */
    inline fun <T> withHeavyJobLock(block: () -> T): T {
        sharedLock.lock()
        try {
            return block()
        } finally {
            sharedLock.unlock()
        }
    }

    /** Cancellation stops waiting, never unlocks a native call owned by another thread. */
    inline fun <T> withHeavyJobLock(shouldAbort: () -> Boolean, block: () -> T): T? {
        while (!shouldAbort() && !Thread.currentThread().isInterrupted) {
            if (!sharedLock.tryLock(50L, TimeUnit.MILLISECONDS)) continue
            try {
                if (shouldAbort() || Thread.currentThread().isInterrupted) return null
                return block()
            } finally {
                sharedLock.unlock()
            }
        }
        return null
    }

    /** Runs [block] only when the shared permit is free; null when analysis or stems hold it. */
    inline fun <T> tryWithHeavyJobLock(block: () -> T): T? {
        if (!sharedLock.tryLock()) return null
        try {
            return block()
        } finally {
            sharedLock.unlock()
        }
    }

    /**
     * Lane 0 budget. Never acquires [sharedLock], so a stuck SCNet job cannot delay a
     * Tier-0 session build.
     */
    inline fun <T> withRenderLane(block: () -> T): T {
        renderPermit.lock()
        try {
            return block()
        } finally {
            renderPermit.unlock()
        }
    }

    fun submit(lane: Lane, block: () -> Unit): Future<*> = when (lane) {
        Lane.RENDER_BUILD -> submitRender(block)
        Lane.FAST_IO -> submitFastIo(block)
        Lane.FAST_MIR -> submitFastMir(block)
        Lane.STEMS -> submitStems(block)
    }

    fun submitRender(block: () -> Unit): Future<*> = renderExecutor.submit { withRenderLane(block) }

    fun submitFastIo(block: () -> Unit): Future<*> {
        fastIoSubmissionsCounter.incrementAndGet()
        return fastIoExecutor.submit(block)
    }

    fun submitFastMir(block: () -> Unit): Future<*> = fastMirExecutor.submit(block)

    fun submitStems(block: () -> Unit): Future<*> = submitStems(onSkipped = {}) { block() }

    /** A suspending queue owner must also be completed when cancellation skips admission. */
    fun submitStems(onSkipped: () -> Unit, block: (StemCancellationToken) -> Unit): Future<*> =
        submitStems(onSkipped, generation = -1L, block)

    /**
     * [generation] scopes the opened token to one player attempt (see
     * [StemCancellationToken]): the lane's abort/cancel addressing uses it, so a
     * late cancel for a previous attempt can never land on this job.
     */
    fun submitStems(onSkipped: () -> Unit, generation: Long, block: (StemCancellationToken) -> Unit): Future<*> = stemExecutor.submit {
        val token = openStemWork(generation)
        try {
            val ran = if (token.beforeChunk()) withHeavyJobLock({ token.isCancelled }) { block(token); true } else null
            if (ran != true) onSkipped()
        } finally {
            retireStemToken(token)
        }
    }

    /**
     * Runs [chunks] of [block], returning on the first chunk that observes cancellation.
     * The check sits before every chunk so a skip lands inside [STEM_CANCEL_TARGET_MS]
     * when each chunk itself stays under that budget.
     */
    fun runStemChunks(token: StemCancellationToken, chunks: Int, block: (Int) -> Unit): Int {
        var finished = 0
        for (index in 0 until chunks) {
            if (!token.beforeChunk()) break
            block(index)
            finished += 1
            if (!token.beforeChunk()) break
        }
        return finished
    }

    private fun newLane(name: String, androidPriority: Int, slots: Int): ExecutorService {
        val factory = { runnable: Runnable ->
            Thread({
                Thread.currentThread().priority = if (name == RENDER_THREAD) Thread.MAX_PRIORITY else Thread.NORM_PRIORITY
                runCatching { Process.setThreadPriority(androidPriority) }
                runCatching { runnable.run() }.onFailure { error ->
                    android.util.Log.w("BitChordMix", "$name task failed", error)
                }
            }, name).apply { isDaemon = true }
        }
        return if (slots == 1) Executors.newSingleThreadExecutor(factory) else Executors.newFixedThreadPool(slots, factory)
    }
}
