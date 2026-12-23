package com.music.bitchord.playback.djmix

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pair-critical preparation work that background stem separation must yield to.
 *
 * The next pair's analysis and decodes always outrank stems: stems are an upgrade that is
 * computed when the cores are free, never a reason for a pair to miss its floor blend. This only
 * records that such work is in flight; the stem scheduler decides how to yield (hold off, or
 * stop at a chunk boundary and resume later). It never disables or shortens stems.
 *
 * The coarse fact is the floor reservation: a pair preparation is pending from the moment it is
 * admitted until its floor (the prepared, playable blend) is PREPARED. Everything inside that
 * span, analysis restore, planning, decoding, the renderer build, is pair-critical, so stems are
 * neither admitted nor kept running for it. The finer planning/decoding markers below cover
 * pair-critical work that happens outside a pending floor (an upgrade re-plan on a ready pair).
 */
object PrepPriority {
    /**
     * A reservation that has outlived this is treated as stale and stops holding stems off. The
     * machine abandons a prep long before (planless 90 s), so this only guards a lifecycle bug
     * from silencing stems for good.
     */
    const val FLOOR_RESERVATION_MAX_MS = 120_000L

    private class Reservation(val generation: Long, val sinceNs: Long)

    private val floors = ConcurrentHashMap<Any, Reservation>()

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

    /**
     * Records that [owner]'s preparation for [generation] has not reached PREPARED yet. Idempotent
     * per generation (a repeat does not extend the hold), and a new generation starts a fresh one.
     */
    fun reserveFloor(owner: Any, generation: Long) {
        floors.compute(owner) { _, held ->
            if (held != null && held.generation == generation) held else Reservation(generation, System.nanoTime())
        }
    }

    /** The floor of [owner]'s pair is PREPARED, or its preparation ended. Stems may run again. */
    fun releaseFloor(owner: Any) {
        floors.remove(owner)
    }

    /**
     * Releases [owner]'s floor only while it is still held for [generation]. A stale publisher
     * finishing generation N after generation N+1 has reserved must not drop the newer hold.
     */
    fun releaseFloor(owner: Any, generation: Long) {
        floors.computeIfPresent(owner) { _, held -> if (held.generation == generation) null else held }
    }

    /**
     * Reserves [generation] unless a newer generation is already held. For the late-running
     * paths (CAS-failure restore, the floor collector) that can execute after a newer trigger
     * has reserved: an unconditional [reserveFloor] there would resurrect the stale generation,
     * and the newer generation's guarded [releaseFloor] would then miss the held entry and leak
     * the floor until [FLOOR_RESERVATION_MAX_MS] expiry. Advancing to a newer generation is
     * allowed; going backwards never is. A repeat for the held generation keeps its start time.
     */
    fun reserveFloorIfNotStale(owner: Any, generation: Long) {
        floors.compute(owner) { _, held ->
            if (held != null && generation <= held.generation) held
            else Reservation(generation, System.nanoTime())
        }
    }

    /** True while any preparation holds an unexpired floor reservation. */
    fun floorPending(maxHoldMs: Long = FLOOR_RESERVATION_MAX_MS): Boolean {
        if (floors.isEmpty()) return false
        val now = System.nanoTime()
        return floors.values.any { now - it.sinceNs < maxHoldMs * 1_000_000L }
    }

    /** True while [owner] itself holds a floor reservation, expired or not. */
    fun floorReservedBy(owner: Any): Boolean = floors.containsKey(owner)
}
