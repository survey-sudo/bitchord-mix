package com.music.bitchord.playback.smart

/**
 * Runs Nirovi and Syvenu on one shared [MelSpectrogram.Spectrogram].
 *
 * Together they use [NpuSession.CONCURRENT_INTRA_OP_THREADS] each. A solo run uses
 * [NpuSession.SOLO_INTRA_OP_THREADS]. Overlapping the two forwards is the point; the phone log
 * decides whether the wall time falls.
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
        val both = runVocals
        val beatThreads = NpuSession.analysisIntraOpThreads(concurrentSibling = both)
        val vocalThreads = NpuSession.analysisIntraOpThreads(concurrentSibling = both)
        var grid: BeatTracker.Grid? = null
        var presence: FloatArray? = null
        var niroviMs = 0L
        var syvenuMs = 0L
        var vocalFailure: Throwable? = null

        val vocalWorker = if (!both) null else Thread({
            val started = System.currentTimeMillis()
            try {
                synchronized(vocalLock) {
                    if (!yield() && !shouldAbort()) {
                        val raw = vocalPresence.track(
                            spectrogram,
                            shouldAbort = shouldAbort,
                            intraOpThreads = vocalThreads,
                        )
                        presence = raw?.let(publishPresence)
                    }
                }
            } catch (failure: Throwable) {
                vocalFailure = failure
            } finally {
                syvenuMs = System.currentTimeMillis() - started
            }
        }, "BitChord-syvenu")

        vocalWorker?.start()
        val beatStarted = System.currentTimeMillis()
        try {
            synchronized(beatLock) {
                if (!yield() && !shouldAbort()) {
                    grid = tracker.track(
                        spectrogram,
                        offsetSeconds = offsetSeconds,
                        melMs = melMs,
                        shouldAbort = shouldAbort,
                        intraOpThreads = beatThreads,
                    )
                }
            }
        } finally {
            niroviMs = System.currentTimeMillis() - beatStarted
            vocalWorker?.join()
        }
        vocalFailure?.let { throw it }
        return Outcome(grid, presence, niroviMs, syvenuMs)
    }
}
