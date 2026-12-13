package com.music.bitchord.playback.djmix

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pair-critical preparation work that background stem separation must yield to.
 *
 * The next pair's analysis and decodes always outrank stems: stems are an upgrade that is
 * computed when the cores are free, never a reason for a pair to miss its floor blend. This only
 * records that such work is in flight; the stem scheduler decides how to yield (hold off, or
 * stop at a chunk boundary and resume later). It never disables or shortens stems.
 */
object PrepPriority {
    @PublishedApi
    internal val decodes = AtomicInteger(0)

    /** Monotonic start of the outermost decode in flight, 0 when none. */
    @PublishedApi
    internal val decodingSinceNs = AtomicLong(0L)

    @PublishedApi
    internal val plans = AtomicInteger(0)

    /** Monotonic start of the outermost pair planning call in flight, 0 when none. */
    @PublishedApi
    internal val planningSinceNs = AtomicLong(0L)

    /** True while a required pair PCM decode is running. */
    val decodePending: Boolean get() = decodes.get() > 0

    /** True while active pair planning/ranking is running. */
    val planningPending: Boolean get() = plans.get() > 0

    /**
     * True when a required decode has been in flight for at least [graceMs]. A quick decode never
     * disturbs a running stem window; one that lingers is waiting for source bytes or starved of
     * cores, and the stem window gives them up rather than keep competing.
     */
    fun decodeStalled(graceMs: Long): Boolean {
        val since = decodingSinceNs.get()
        return decodes.get() > 0 && since != 0L && System.nanoTime() - since >= graceMs * 1_000_000L
    }

    /** True when pair planning has been in flight for at least [graceMs] and needs cores back from stems. */
    fun planningStalled(graceMs: Long): Boolean {
        val since = planningSinceNs.get()
        return plans.get() > 0 && since != 0L && System.nanoTime() - since >= graceMs * 1_000_000L
    }

    /** Marks [block] as a required decode for the pair being prepared. Reentrant and exception-safe. */
    inline fun <T> decoding(block: () -> T): T {
        if (decodes.incrementAndGet() == 1) decodingSinceNs.set(System.nanoTime())
        try {
            return block()
        } finally {
            if (decodes.decrementAndGet() == 0) decodingSinceNs.set(0L)
        }
    }

    /** Marks [block] as active pair planning so background stems yield cores until the floor plan lands. */
    inline fun <T> planning(block: () -> T): T {
        if (plans.incrementAndGet() == 1) planningSinceNs.set(System.nanoTime())
        try {
            return block()
        } finally {
            if (plans.decrementAndGet() == 0) planningSinceNs.set(0L)
        }
    }
}
