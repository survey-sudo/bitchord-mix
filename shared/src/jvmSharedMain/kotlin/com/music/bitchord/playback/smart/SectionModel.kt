package com.music.bitchord.playback.smart

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.music.bitchord.playback.smart.structure.SectionCutter
import com.music.bitchord.playback.smart.structure.SectionMap
import java.nio.FloatBuffer
import kotlin.coroutines.cancellation.CancellationException

/**
 * Hears a song's parts with `sections_int8.ort`: for every beat, the odds that a part starts there and which of
 * nine kinds it belongs to. [SectionCutter] turns those odds into parts.
 *
 * Input: `beats` float32 `[1, beats, 160]` from [NativeTrackDsp.sectionFeatures] and `bar_position` float32
 * `[1, beats, 5]`, one-hot. Output: `boundary` `[1, beats]` and `label` `[1, beats, 9]`, both already 0..1.
 * One pass takes tens of milliseconds, so it stays on the CPU. Trained on the Harmonix Set.
 */
class SectionModel(
    private val modelPath: () -> String,
    private val threads: Int = DEFAULT_INTRA_OP_THREADS,
) {
    private val lock = Any()
    private var session: OrtSession? = null
    private var sessionPath: String? = null

    /** Null when the model or the native front end is missing, or the song has no steady bars to cut on. */
    fun analyze(pcm: FloatArray, rate: Int, beatsMs: List<Long>, downbeatsMs: List<Long>, beatsPerBar: Int, endMs: Long): SectionMap? =
        analyzeFeatures(rate, beatsMs, downbeatsMs, beatsPerBar, endMs) { beats ->
            NativeTrackDsp.sectionFeatures(pcm, rate, beats)
        }

    /** Streaming int16 overload so 196–480 s tracks keep inline neural sections without a 42 MiB float buffer. */
    fun analyzePcm16(
        pcm: ShortArray,
        sampleCount: Int,
        rate: Int,
        beatsMs: List<Long>,
        downbeatsMs: List<Long>,
        beatsPerBar: Int,
        endMs: Long,
    ): SectionMap? = analyzeFeatures(rate, beatsMs, downbeatsMs, beatsPerBar, endMs) { beats ->
        NativeTrackDsp.sectionFeaturesPcm16(pcm, sampleCount, rate, beats)
    }

    private inline fun analyzeFeatures(
        rate: Int,
        beatsMs: List<Long>,
        downbeatsMs: List<Long>,
        beatsPerBar: Int,
        endMs: Long,
        computeFeatures: (List<Long>) -> FloatArray?,
    ): SectionMap? {
        val beats = beatsMs.distinct().sorted()
        if (beats.size < SectionCutter.MIN_BEATS || downbeatsMs.isEmpty()) return null
        return try {
            val features = computeFeatures(beats)
            if (features == null) {
                // Falling back in silence is how a missing native build would go unnoticed.
                runCatching { AnalysisLog.warn("No section features at $rate Hz for ${beats.size} beats") }
                return null
            }
            val position = SectionCutter.barPositions(beats, downbeatsMs.sorted(), beatsPerBar)
            val (boundary, label) = infer(features, position) ?: return null
            SectionCutter.cut(beats, endMs, boundary, label, position, beatsPerBar)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            runCatching { AnalysisLog.warn("Section model failed", failure) }
            null
        }
    }

    private fun infer(features: FloatArray, position: IntArray): Pair<FloatArray, FloatArray>? = synchronized(lock) {
        val active = open() ?: return null
        val count = position.size
        val oneHot = FloatArray(count * POSITIONS)
        for (i in position.indices) oneHot[i * POSITIONS + position[i] - 1] = 1f
        val environment = OrtEnvironment.getEnvironment()
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(features), longArrayOf(1, count.toLong(), WIDTH.toLong())).use { beats ->
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(oneHot), longArrayOf(1, count.toLong(), POSITIONS.toLong())).use { bars ->
                active.run(mapOf("beats" to beats, "bar_position" to bars)).use { out ->
                    val boundary = (out.get("boundary").orElse(null) as? OnnxTensor)?.floatBuffer ?: return null
                    val label = (out.get("label").orElse(null) as? OnnxTensor)?.floatBuffer ?: return null
                    if (boundary.remaining() != count || label.remaining() != count * SectionCutter.KINDS.size) return null
                    FloatArray(count).also(boundary::get) to FloatArray(count * SectionCutter.KINDS.size).also(label::get)
                }
            }
        }
    }

    private fun open(): OrtSession? {
        val path = try {
            modelPath()
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            runCatching { AnalysisLog.warn("Section model path unavailable", failure) }
            return null
        }
        if (path.isBlank()) {
            runCatching { AnalysisLog.warn("Section model path is blank") }
            return null
        }
        session?.let { if (path == sessionPath) return it }
        release()
        return NpuSession.openCpu(path, threads).also { session = it; sessionPath = path }
    }

    fun release() {
        synchronized(lock) {
            session?.let { runCatching { NpuSession.close(it) } }
            session = null
            sessionPath = null
        }
    }

    companion object {
        const val MODEL_ASSET = "sections_int8.ort"
        const val DEFAULT_INTRA_OP_THREADS = 2
        const val WIDTH = 160
        private const val POSITIONS = 5
    }
}
