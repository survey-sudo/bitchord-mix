package com.music.bitchord.djmix.core.planner

import kotlin.math.abs

/**
 * One analysed shuffle candidate for [SmartShuffle].
 *
 * [openingLufs]/[closingLufs] are short-term loudness relative to the track's
 * loud-section level (0 = as loud as the loud section), NaN when unknown.
 * [openingVocal]/[closingVocal] are sung shares (0..1) over the first/last 20 s.
 */
data class SmartShuffleTrack(
    val id: String,
    val artist: String,
    val bpm: Double,
    val gridConfidence: Float,
    val camelot: CamelotKey?,
    val openingLufs: Double = Double.NaN,
    val closingLufs: Double = Double.NaN,
    val openingVocal: Double = 0.0,
    val closingVocal: Double = 0.0,
)

/**
 * Bounded A→B→C ordering of an already shuffled upcoming pool so neighbouring
 * songs mix well without greedy dead-end pairings. Pure and deterministic; only
 * permutes the pool. The caller keeps the armed A→B script outside this pool.
 */
object SmartShuffle {
    /**
     * The songs behind the next one that may trade places (master plan 10A); never requests more analysis.
     * On 400 random 80-song libraries, 24 instead of 12 leaves 5.9 joins with a tempo gap over 18 % instead of 8.7.
     * Those joins are the ones that end up as short mixes. [MAX_LATE_PUSH] still bounds how long a song can wait.
     */
    const val POOL_LIMIT: Int = 24
    const val MAX_LATE_PUSH: Int = 12

    private const val TEMPO_WEIGHT = 0.40
    private const val KEY_WEIGHT = 0.25
    private const val ENERGY_WEIGHT = 0.20
    private const val VOCAL_WEIGHT = 0.15
    private const val SAME_ARTIST_COST = 0.15
    private const val LOOKAHEAD_WEIGHT = 0.5
    private const val STAY_PUT_BIAS = 0.01
    private const val TEMPO_FULL_GAP = 0.12
    private const val ENERGY_FULL_GAP_DB = 12.0
    private const val MIN_GRID_CONFIDENCE = 0.35f
    private const val UNKNOWN_COST = 0.5

    /** Pairwise transition cost in `0..1`. */
    fun cost(a: SmartShuffleTrack, b: SmartShuffleTrack): Double {
        val tempo = tempoCost(a, b)
        val key = keyCost(a, b)
        val energy = energyCost(a, b)
        val vocal = a.closingVocal.coerceIn(0.0, 1.0) * b.openingVocal.coerceIn(0.0, 1.0)
        var total = TEMPO_WEIGHT * tempo + KEY_WEIGHT * key + ENERGY_WEIGHT * energy + VOCAL_WEIGHT * vocal
        if (a.artist.isNotBlank() && a.artist.trim().equals(b.artist.trim(), ignoreCase = true)) {
            total += SAME_ARTIST_COST
        }
        return total.coerceIn(0.0, 1.0)
    }

    /** The Craft 8 objective for one candidate B and its best available follower C. */
    internal fun twoHopCost(a: SmartShuffleTrack, b: SmartShuffleTrack, c: SmartShuffleTrack): Double =
        cost(a, b) + LOOKAHEAD_WEIGHT * cost(b, c)

    /** Reordered pool tracks; with [anchor] null the first pool entry stays in place. */
    fun order(anchor: SmartShuffleTrack?, pool: List<SmartShuffleTrack>): List<SmartShuffleTrack> =
        orderIndices(anchor, pool).map { pool[it] }

    /**
     * Reorder slots where null entries have no usable cached analysis and keep
     * their exact slots. Returns the list unchanged for fewer than three
     * analysed entries.
     */
    fun orderSlots(anchor: SmartShuffleTrack?, slots: List<SmartShuffleTrack?>): List<SmartShuffleTrack?> {
        val analysed = slots.indices.filter { slots[it] != null }
        if (analysed.size < 3) return slots
        val pool = analysed.map { slots[it]!! }
        val order = orderIndices(anchor, pool)
        val result = slots.toMutableList()
        analysed.forEachIndexed { slot, position -> result[position] = pool[order[slot]] }
        return result
    }

    /**
     * New order as indices into [pool]. Returns the identity order for fewer
     * than three entries. Ties keep the pool's existing order.
     */
    fun orderIndices(anchor: SmartShuffleTrack?, pool: List<SmartShuffleTrack>): List<Int> {
        if (pool.size < 3) return pool.indices.toList()
        val result = IntArray(pool.size)
        val remaining = ArrayList<Int>(pool.size)
        var current: SmartShuffleTrack
        var slot: Int
        if (anchor == null) {
            result[0] = 0
            current = pool[0]
            for (index in 1 until pool.size) remaining += index
            slot = 1
        } else {
            current = anchor
            for (index in pool.indices) remaining += index
            slot = 0
        }

        while (remaining.isNotEmpty()) {
            // A song may not land more than MAX_LATE_PUSH slots after its shuffle slot.
            val expiring = remaining.filter { it + MAX_LATE_PUSH <= slot }
            val candidates = if (expiring.isNotEmpty()) expiring else remaining
            var best = -1
            var bestScore = Double.MAX_VALUE
            for (candidate in candidates) {
                val remainingAfter = remaining.filter { it != candidate }
                val follower = remainingAfter.minByOrNull { cost(pool[candidate], pool[it]) }
                val twoHop = follower?.let { twoHopCost(current, pool[candidate], pool[it]) }
                    ?: cost(current, pool[candidate])
                val score = twoHop + STAY_PUT_BIAS * abs(candidate - slot)
                if (score < bestScore) {
                    bestScore = score
                    best = candidate
                }
            }
            result[slot] = best
            remaining.remove(best)
            current = pool[best]
            slot += 1
        }
        return result.toList()
    }

    private fun tempoCost(a: SmartShuffleTrack, b: SmartShuffleTrack): Double {
        if (a.bpm <= 0.0 || b.bpm <= 0.0 ||
            a.gridConfidence < MIN_GRID_CONFIDENCE || b.gridConfidence < MIN_GRID_CONFIDENCE
        ) return UNKNOWN_COST
        val ratio = b.bpm / a.bpm
        val relativeGap = minOf(
            abs(1.0 - ratio),
            abs(1.0 - ratio * 2.0),
            abs(1.0 - ratio * 0.5),
        )
        return (relativeGap / TEMPO_FULL_GAP).coerceIn(0.0, 1.0)
    }

    private fun keyCost(a: SmartShuffleTrack, b: SmartShuffleTrack): Double {
        val aKey = a.camelot ?: return UNKNOWN_COST
        val bKey = b.camelot ?: return UNKNOWN_COST
        return 1.0 - aKey.compatibilityScore(bKey)
    }

    private fun energyCost(a: SmartShuffleTrack, b: SmartShuffleTrack): Double {
        if (!a.closingLufs.isFinite() || !b.openingLufs.isFinite()) return UNKNOWN_COST
        return (abs(a.closingLufs - b.openingLufs) / ENERGY_FULL_GAP_DB).coerceIn(0.0, 1.0)
    }
}
