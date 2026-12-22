package com.music.bitchord.playback.smart

/**
 * Runs Nirovi ([BeatTracker]) and Syvenu ([VocalPresence]) on one shared [MelSpectrogram.Spectrogram].
 *
 * The two passes run **sequentially**, both at [NpuSession.SOLO_INTRA_OP_THREADS]. Batch 8A
 * (cold `mix.analysis.work` native-heap peak `<= 25 MiB`): running them concurrently stacked
 * their transient ORT activation workspaces, measuring +66.7 MiB peak growth on POCO M6 Pro
 * (Wave 4 task 5, zero concurrent decode/stems) — the sum of both peaks, ~18 MiB (Nirovi) +
 * ~48 MiB (Syvenu at the old 6000-frame chunk). Sequentially the peak is the max of the two
 * solo transients, not the sum, and 4 intra-op threads in one session no longer fight a
 * second session's threads over the 2 big cores (Helio G99). Wall time is near-identical:
 * the concurrent pair already serialized on those cores at 2 threads each.
 *
 * Order, locks, and abort/yield semantics are unchanged from the concurrent version: beat
 * first under [beatLock], then vocals under [vocalLock], each gated on `!yield() &&
 * !shouldAbort()` before its first chunk, with per-chunk abort checks inside each tracker.
 */
object SharedSpectrogramInference {
    data class Outcome(
        val grid: BeatTracker.Grid?,
        val presence: FloatArray?,
        val niroviMs: Long,
        val syvenuMs: Long,
    )

    fun infer(
        spectrogram: MelSpectrogram.Spectrogram,
        tracker: BeatTracker,
        vocalPresence: VocalPresence,
        runVocals: Boolean,
        offsetSeconds: Double,
        melMs: Long,
        shouldAbort: () -> Boolean,
        yield: () -> Boolean,
        beatLock: Any,
        vocalLock: Any,
        publishPresence: (FloatArray) -> FloatArray = { it },
    ): Outcome {
        val threads = NpuSession.analysisIntraOpThreads(concurrentSibling = false)
        var grid: BeatTracker.Grid? = null
        var presence: FloatArray? = null
        var niroviMs = 0L
        var syvenuMs = 0L

        val beatStarted = System.currentTimeMillis()
        try {
            synchronized(beatLock) {
                if (!yield() && !shouldAbort()) {
                    grid = tracker.track(
                        spectrogram,
                        offsetSeconds = offsetSeconds,
                        melMs = melMs,
                        shouldAbort = shouldAbort,
                        intraOpThreads = threads,
                    )
                }
            }
        } finally {
            niroviMs = System.currentTimeMillis() - beatStarted
        }

        if (runVocals) {
            val vocalStarted = System.currentTimeMillis()
            try {
                synchronized(vocalLock) {
                    if (!yield() && !shouldAbort()) {
                        val raw = vocalPresence.track(
                            spectrogram,
                            shouldAbort = shouldAbort,
                            intraOpThreads = threads,
                        )
                        presence = raw?.let(publishPresence)
                    }
                }
            } finally {
                syvenuMs = System.currentTimeMillis() - vocalStarted
            }
        }
        return Outcome(grid, presence, niroviMs, syvenuMs)
    }
}
