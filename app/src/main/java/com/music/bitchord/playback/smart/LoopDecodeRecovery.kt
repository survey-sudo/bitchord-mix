package com.music.bitchord.playback.smart

/**
 * A failed cached read belongs to a byte snapshot, not a track/session. Repeating it
 * cannot improve the result; use playback's cache+upstream path until bytes change.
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
        // A fresh resolving reader can fetch a hole even while the prefetch writer
        // owns it; no identical twelve-second cache-only wait on every PCM retry.
        return streaming().takeUnless { shouldAbort() }
    }

    @Synchronized fun clear() = failedSnapshots.clear()
}
