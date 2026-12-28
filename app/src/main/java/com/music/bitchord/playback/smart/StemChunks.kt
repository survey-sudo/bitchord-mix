package com.music.bitchord.playback.smart

import kotlin.math.floor
import kotlin.math.max

/**
 * SCNet's real work goes in whole model chunks: a window's cost is its chunk count, not its
 * duration. The model runs at 44.1 kHz with [StemModels.SCNET_INT8.segmentSamples] useful samples
 * (11.0 s) per chunk and [AutomixV2Stems.minChunkOverlap] (12%) overlap, a 9.68 s step, so the
 * two-chunk boundary is 20.68 s and the three-chunk boundary 30.36 s of source audio. A window
 * just over a boundary pays a whole extra chunk.
 */
internal object StemChunks {
    private const val SOURCE_RATE = 48_000
    private const val MODEL_RATE = 44_100
    private const val EPSILON_SEC = 1e-6

    private val usefulSamples: Long =
        StemModels.SCNET_INT8.segmentSamples.takeIf { it > 0 }?.toLong()
            ?: ((StemModels.SCNET_INT8.frames - 1) * 1024L)

    private fun stepSamples(): Long {
        val overlap = AutomixV2Stems.minChunkOverlap.coerceIn(0.0, 0.9)
        return max(1L, floor(usefulSamples * (1.0 - overlap)).toLong())
    }

    private fun modelFrames(windowSec: Double, sampleRate: Int): Long {
        if (!windowSec.isFinite() || windowSec <= 0.0 || sampleRate <= 0) return 0L
        val frames = StemMath.samplesAt(windowSec, sampleRate)
        return floor(frames.toDouble() * MODEL_RATE / sampleRate).toLong()
    }

    /** Chunks [com.music.bitchord.playback.smart.StemSeparator.fourStem] actually runs for this window. */
    fun count(windowSec: Double, sampleRate: Int = SOURCE_RATE): Int {
        val total = modelFrames(windowSec, sampleRate)
        if (total <= 0L) return if (windowSec.isFinite() && windowSec > 0.0) 1 else 0
        if (total <= usefulSamples) return 1
        val step = stepSamples()
        return (((total - usefulSamples) + step - 1) / step + 1).toInt()
    }

    /** Longest window that still costs only [chunks] chunks (the chunk boundary itself). */
    fun maxSeconds(chunks: Int): Double {
        if (chunks < 1) return 0.0
        val step = stepSamples()
        val maxModel = if (chunks == 1) usefulSamples else usefulSamples + (chunks - 1L) * step
        return maxModel.toDouble() / MODEL_RATE - EPSILON_SEC
    }
}
