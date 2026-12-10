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


/** Real MP3/AAC/Opus decoders commonly end 10-50 ms short of container duration metadata. */
internal const val LOOP_PCM_EOF_TOLERANCE_SEC: Double = 0.15

/** A non-null partial decoder result is still a miss for an exact prepared deck window. */
internal fun loopPcmCovers(
    requestedFrom: Double,
    requestedTo: Double,
    decodedFrom: Double,
    frames: Int,
    sampleRate: Double,
    durationSeconds: Double = Double.NaN,
    sourceComplete: Boolean = false,
    eofToleranceSec: Double = LOOP_PCM_EOF_TOLERANCE_SEC,
): Boolean {
    if (!requestedFrom.isFinite() || !requestedTo.isFinite() || !decodedFrom.isFinite() ||
        !sampleRate.isFinite() || sampleRate <= 0.0 || frames <= 0 || requestedTo <= requestedFrom) return false
    val halfFrame = 0.5 / sampleRate
    // Track-start decodes with codec priming delay are zero-padded to 0.0 immediately after.
    val effectiveStart = if (requestedFrom <= 0.05 && decodedFrom > 0.0 && decodedFrom <= 0.080) 0.0 else decodedFrom
    val decodedEnd = decodedFrom + frames / sampleRate
    val effectiveTo = if (
        sourceComplete &&
        durationSeconds.isFinite() && durationSeconds > requestedFrom &&
        requestedTo >= durationSeconds - eofToleranceSec
    ) {
        minOf(requestedTo, durationSeconds) - eofToleranceSec
    } else {
        requestedTo - halfFrame
    }
    return effectiveStart <= requestedFrom + halfFrame && decodedEnd >= effectiveTo
}
