package com.music.bitchord.playback.smart

/**
 * A failed cached read belongs to a byte snapshot, not a track/session. Repeating it
 * cannot improve the result; use a fresh canonical upstream reader until bytes change.
 * No PCM/null is cached here, and cancellation must never poison a future attempt.
 */
internal class LoopDecodeRecovery(private val maxEntries: Int = 64) {
    data class Key(val trackId: String, val sampleRate: Int, val fromSec: Double, val toSec: Double)
    private val failedSnapshots = LinkedHashMap<Key, String>()

    fun <T : Any> decode(
        key: Key,
        sourceVersion: String,
        shouldAbort: () -> Boolean,
        cached: () -> T?,
        streaming: (() -> T?)?,
    ): T? {
        if (shouldAbort()) return null
        // Local files have no alternative reader. A transient local read failure
        // must remain retryable rather than being remembered as a refused route.
        if (streaming == null) return cached().takeUnless { shouldAbort() }
        val tryCached = synchronized(this) { failedSnapshots[key] != sourceVersion }
        if (tryCached) {
            val result = cached()
            if (shouldAbort()) return null
            if (result != null) {
                synchronized(this) { failedSnapshots.remove(key) }
                return result
            }
            synchronized(this) {
                failedSnapshots[key] = sourceVersion
                while (failedSnapshots.size > maxEntries.coerceAtLeast(1)) {
                    failedSnapshots.remove(failedSnapshots.keys.first())
                }
            }
        }
        // Each alternate attempt owns a fresh upstream-only source, never the failed cached
        // reader. Do not retain upstream null: transient transport/codec pressure can recover
        // without a disk change, and the pair lifecycle already bounds how many tries run.
        return streaming().takeUnless { shouldAbort() }
    }

    @Synchronized fun clear() {
        failedSnapshots.clear()
    }
}


/** A non-null partial decoder result is still a miss for an exact prepared deck window. */
internal fun loopPcmCovers(
    requestedFrom: Double,
    requestedTo: Double,
    decodedFrom: Double,
    frames: Int,
    sampleRate: Double,
): Boolean {
    if (!requestedFrom.isFinite() || !requestedTo.isFinite() || !decodedFrom.isFinite() ||
        !sampleRate.isFinite() || sampleRate <= 0.0 || frames <= 0 || requestedTo <= requestedFrom) return false
    val halfFrame = 0.5 / sampleRate
    return decodedFrom <= requestedFrom + halfFrame &&
        decodedFrom + frames / sampleRate >= requestedTo - halfFrame
}
