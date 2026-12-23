package com.music.bitchord.playback.smart.structure

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.music.bitchord.playback.smart.AnalysisLog
import com.music.bitchord.playback.smart.NpuSession
import com.music.bitchord.playback.smart.SectionKind
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException

/**
 * ONNX Runtime CPU implementation of [StructureModel] for staged external `All-In-One`
 * (`allinone_harmonix_fold0.onnx` / `.int8.onnx`) or `Kestrel` structure models.
 *
 * Zero APK bloat: no model weights are bundled. When no valid ONNX file is staged on disk
 * inside [modelsDir] / `filesDir`, [predict] returns `null` immediately without allocating ORT
 * state so [StructureV2] falls back cleanly to its upgraded DSP heuristic.
 *
 * Inference runs on CPU via [NpuSession.openCpu] capped to 2 intra-op threads and background
 * thread priority so real-time audio rendering is never starved.
 */
class OrtStructureModel(
    private val modelFileProvider: () -> File?,
    private val threads: Int = DEFAULT_INTRA_OP_THREADS,
    private val onEnterInference: () -> Unit = DEFAULT_BACKGROUND_PRIORITY,
) : StructureModel {

    private data class OpenedSession(
        val session: OrtSession,
        val path: String,
        val lengthBytes: Long,
        val lastModified: Long,
    )

    private val lock = Any()
    @Volatile private var cached: OpenedSession? = null

    fun isModelAvailable(): Boolean = resolveValidFile() != null

    /** Stable version tag for store invalidation when an external model is staged or updated. */
    fun activeModelVersionTag(): String? {
        val f = resolveValidFile() ?: return null
        return "${f.name}:${f.length()}"
    }

    /** QA-only native-heap snapshot (KiB); reflective so this shared module gains no Android
     *  dependency (same pattern as OrtStemEngine). Returns -1 off Android. */
    private fun qaNativeHeapKb(): Long = runCatching {
        val debug = Class.forName("android.os.Debug")
        (debug.getMethod("getNativeHeapAllocatedSize").invoke(null) as Long) / 1024L
    }.getOrDefault(-1L)

    override fun predict(bars: List<V2Bar>, stems: StemBars?, bpm: Double): StructureModelOutput? {
        if (bars.isEmpty() || !bpm.isFinite() || bpm <= 0.0) return null
        val file = resolveValidFile() ?: return null
        return synchronized(lock) {
            val qaNativeBeforeKb = qaNativeHeapKb()
            val qaStartedMs = System.currentTimeMillis()
            val active = ensureSessionLocked(file) ?: return@synchronized null
            val previousPriority = Thread.currentThread().priority
            try {
                onEnterInference()
                val qaResult = infer(active.session, bars, stems, bpm)
                runCatching {
                    AnalysisLog.warn(
                        "structure predict ${file.name} bars=${bars.size} durMs=${System.currentTimeMillis() - qaStartedMs} " +
                            "t=${System.currentTimeMillis()} nativeBeforeKb=$qaNativeBeforeKb nativeAfterKb=${qaNativeHeapKb()}",
                    )
                }
                qaResult
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                warnSafely("OrtStructureModel inference failed for ${file.name}", failure)
                null
            } finally {
                runCatching { Thread.currentThread().priority = previousPriority }
            }
        }
    }

    fun release() {
        synchronized(lock) {
            cached?.let { runCatching { NpuSession.close(it.session) } }
            cached = null
        }
    }

    private fun resolveValidFile(): File? = runCatching {
        modelFileProvider()?.takeIf { it.isFile && it.length() > 0L }
    }.getOrNull()

    private fun ensureSessionLocked(file: File): OpenedSession? {
        val len = file.length()
        val mtime = file.lastModified()
        val existing = cached
        if (existing != null &&
            existing.path == file.absolutePath &&
            existing.lengthBytes == len &&
            existing.lastModified == mtime
        ) {
            return existing
        }
        existing?.let { runCatching { NpuSession.close(it.session) } }
        cached = null
        return try {
            val session = NpuSession.openCpu(file.absolutePath, threads.coerceIn(1, 2))
            OpenedSession(session, file.absolutePath, len, mtime).also { cached = it }
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            warnSafely("OrtStructureModel openCpu failed for ${file.name}", failure)
            null
        }
    }

    private fun infer(
        session: OrtSession,
        bars: List<V2Bar>,
        stems: StemBars?,
        bpm: Double,
    ): StructureModelOutput? {
        val inputNames = session.inputNames.toList()
        if (inputNames.isEmpty()) return null
        val inputName = inputNames.firstOrNull {
            it.equals("stem_log_spec", ignoreCase = true) || it.equals("input", ignoreCase = true)
        } ?: inputNames.first()
        val info = session.inputInfo[inputName]?.info as? TensorInfo ?: return null
        if (info.type != OnnxJavaType.FLOAT) return null
        val shape = info.shape
        return when (shape.size) {
            4 -> inferAllInOneSpec(session, inputName, shape, bars, stems, bpm)
            3 -> inferBarFeatureModel(session, inputName, shape, bars, stems, bpm)
            else -> null
        }
    }

    /**
     * All-In-One ONNX contract (`test_allinone_onnx.py`):
     * - Input `[1, 4, T, 81]` where channels = `[bass, drums, other, vocals]` at 100 fps
     *   and `T >= 10240` (shorter tracks padded to 10240 and sliced back to `[:realFrames]`).
     * - Outputs: `prob_beat` `[1, T]`, `prob_downbeat` `[1, T]`, `prob_section` `[1, T]`,
     *   `prob_function` `[1, 10, T]` (or `[1, T, 10]`).
     */
    private fun inferAllInOneSpec(
        session: OrtSession,
        inputName: String,
        inputShape: LongArray,
        bars: List<V2Bar>,
        stems: StemBars?,
        bpm: Double,
    ): StructureModelOutput? {
        val channels = if (inputShape[1] > 0L) inputShape[1].toInt() else 4
        val freqBins = if (inputShape[3] > 0L) inputShape[3].toInt() else ALLINONE_FREQ_BINS
        if (channels != 4 || freqBins != ALLINONE_FREQ_BINS) return null

        val n = bars.size
        val barSec = (4.0 * 60.0 / bpm.coerceAtLeast(30.0)).coerceIn(0.4, 8.0)
        val rawFramesPerBar = (barSec * ALLINONE_FPS).roundToInt().coerceIn(20, 600)
        val scale = if (n * rawFramesPerBar > MAX_ALLINONE_FRAMES) {
            MAX_ALLINONE_FRAMES.toDouble() / (n * rawFramesPerBar)
        } else {
            1.0
        }
        val framesPerBar = max(8, (rawFramesPerBar * scale).roundToInt())
        val realFrames = n * framesPerBar
        val fixedT = inputShape[2].takeIf { it > 0L }?.toInt()
        val totalFrames = fixedT ?: max(realFrames, MIN_ALLINONE_FRAMES)

        val spec = buildBarAlignedStemLogSpec(bars, stems, framesPerBar, totalFrames)
        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1L, 4L, totalFrames.toLong(), ALLINONE_FREQ_BINS.toLong())

        OnnxTensor.createTensor(env, FloatBuffer.wrap(spec), shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { outputs ->
                val outNames = session.outputNames.toList()
                val secIdx = findOutputIndex(outNames, listOf("prob_section", "section", "logits_section"), defaultIdx = 2)
                val fnIdx = findOutputIndex(outNames, listOf("prob_function", "function", "logits_function"), defaultIdx = 3)
                if (secIdx !in 0 until outputs.size() || fnIdx !in 0 until outputs.size()) return null

                val secTensor = outputs.get(secIdx) as? OnnxTensor ?: return null
                val fnTensor = outputs.get(fnIdx) as? OnnxTensor ?: return null
                val secFlat = readFloatArray(secTensor) ?: return null
                val fnShape = fnTensor.info.shape
                val fnFlat = readFloatArray(fnTensor) ?: return null

                if (secFlat.size < realFrames) return null
                val sectionProb = FloatArray(realFrames) { t ->
                    val raw = secFlat[t]
                    if (raw < 0f || raw > 1f) sigmoid(raw) else raw
                }

                // Parse function probabilities as [numClasses][realFrames]
                val numClasses: Int
                val classFrameMajor: Boolean
                when {
                    fnShape.size == 3 && fnShape[1] in 6L..16L -> {
                        numClasses = fnShape[1].toInt()
                        classFrameMajor = true // [1, C, T]
                    }
                    fnShape.size == 3 && fnShape[2] in 6L..16L -> {
                        numClasses = fnShape[2].toInt()
                        classFrameMajor = false // [1, T, C]
                    }
                    else -> return null
                }
                val fnStrideT = if (classFrameMajor) {
                    (fnFlat.size / numClasses).coerceAtLeast(realFrames)
                } else {
                    totalFrames
                }
                if (fnFlat.size < numClasses * realFrames) return null

                val boundary = FloatArray(n + 1)
                val win = max(2, framesPerBar / 4)
                for (b in 1 until n) {
                    val center = b * framesPerBar
                    val from = max(0, center - win)
                    val until = min(realFrames, center + win + 1)
                    var peak = 0f
                    for (t in from until until) {
                        if (sectionProb[t] > peak) peak = sectionProb[t]
                    }
                    // Calibrate Harmonix section sigmoid peak (0.05..0.40) into 0..1 boundary strength.
                    boundary[b] = (peak / 0.35f).coerceIn(0f, 1f)
                }
                boundary[0] = 1f
                boundary[n] = 1f

                val labels = initEmptyLabelMap(n)
                val barClassProbs = FloatArray(numClasses)
                for (b in 0 until n) {
                    val f0 = b * framesPerBar
                    val f1 = min(realFrames, (b + 1) * framesPerBar)
                    val cnt = (f1 - f0).coerceAtLeast(1)
                    barClassProbs.fill(0f)
                    var needsSoftmax = false
                    for (t in f0 until f1) {
                        for (c in 0 until numClasses) {
                            val idx = if (classFrameMajor) c * fnStrideT + t else t * numClasses + c
                            val v = fnFlat[idx]
                            if (v < 0f || v > 1f) needsSoftmax = true
                            barClassProbs[c] += v
                        }
                    }
                    for (c in 0 until numClasses) barClassProbs[c] /= cnt
                    if (needsSoftmax) softmaxInPlace(barClassProbs)

                    if (numClasses == 10) {
                        // HARMONIX_LABELS = [start, end, intro, outro, break, bridge, inst, solo, verse, chorus]
                        val introP = (if (b <= 1) barClassProbs[0] else 0f) + barClassProbs[2]
                        val outroP = (if (b >= n - 2) barClassProbs[1] else 0f) + barClassProbs[3]
                        labels.getValue(SectionKind.INTRO)[b] = introP.coerceIn(0f, 1f)
                        labels.getValue(SectionKind.OUTRO)[b] = outroP.coerceIn(0f, 1f)
                        labels.getValue(SectionKind.BREAKDOWN)[b] = barClassProbs[4].coerceIn(0f, 1f)
                        labels.getValue(SectionKind.BRIDGE)[b] = barClassProbs[5].coerceIn(0f, 1f)
                        labels.getValue(SectionKind.INST)[b] = (barClassProbs[6] + barClassProbs[7]).coerceIn(0f, 1f)
                        labels.getValue(SectionKind.VERSE)[b] = barClassProbs[8].coerceIn(0f, 1f)
                        labels.getValue(SectionKind.CHORUS)[b] = barClassProbs[9].coerceIn(0f, 1f)
                    } else if (numClasses == 8) {
                        // Kestrel 8-class head: [INTRO, VERSE, PRE_CHORUS, CHORUS, BRIDGE, BUILD, BREAKDOWN, OUTRO]
                        for (c in 0 until 8) {
                            labels.getValue(KESTREL_KINDS[c])[b] = barClassProbs[c].coerceIn(0f, 1f)
                        }
                    }
                }
                return StructureModelOutput(boundary = boundary, labels = labels)
            }
        }
    }

    /**
     * Compact Kestrel-style bar-feature ONNX contract:
     * - Input `[1, nBars, featDim]` (float32)
     * - Outputs: boundary `[1, nBars + 1]` (or `[1, nBars]`) and labels `[1, 8, nBars]` (or `[1, nBars, 8]`).
     */
    private fun inferBarFeatureModel(
        session: OrtSession,
        inputName: String,
        inputShape: LongArray,
        bars: List<V2Bar>,
        stems: StemBars?,
        bpm: Double,
    ): StructureModelOutput? {
        val n = bars.size
        val featDim = if (inputShape[2] > 0L) inputShape[2].toInt() else BAR_FEATURE_DIM
        if (featDim <= 0 || featDim > 256) return null
        val features = FloatArray(n * featDim)
        val p90Rms = percentile(bars.map { it.rmsDb.toDouble() }, 0.9)
        val p90Low = percentile(bars.map { it.lowDb.toDouble() }, 0.9)
        val p90High = percentile(bars.map { it.highDb.toDouble() }, 0.9)

        for (b in 0 until n) {
            val bar = bars[b]
            val base = b * featDim
            var k = 0
            fun put(v: Float) {
                if (k < featDim) features[base + k++] = if (v.isFinite()) v else 0f
            }
            put(((bar.rmsDb - p90Rms) / 24.0).toFloat().coerceIn(-2f, 1f))
            put(((bar.lowDb - p90Low) / 24.0).toFloat().coerceIn(-2f, 1f))
            put(((bar.highDb - p90High) / 24.0).toFloat().coerceIn(-2f, 1f))
            put((bar.onsetRate / 4f).coerceIn(0f, 2f))
            put((bar.clarity / 6f).coerceIn(0f, 2f))
            put((bpm / 180.0).toFloat().coerceIn(0.2f, 1.5f))
            put(b.toFloat() / max(1, n - 1))
            for (c in 0 until 12) put(bar.chroma.getOrElse(c) { 0f })
            for (t in 0 until 12) put((bar.timbre.getOrElse(t) { 0f } / 20f).coerceIn(-2f, 2f))
            if (stems != null && stems.covered(b)) {
                put(((stems.vocalsDb[b] + 60f) / 60f).coerceIn(0f, 1f))
                put(((stems.drumsDb[b] + 60f) / 60f).coerceIn(0f, 1f))
                put(((stems.bassDb[b] + 60f) / 60f).coerceIn(0f, 1f))
                put(((stems.otherDb[b] + 60f) / 60f).coerceIn(0f, 1f))
            }
        }

        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1L, n.toLong(), featDim.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { outputs ->
                if (outputs.size() < 2) return null
                val outNames = session.outputNames.toList()
                val secIdx = findOutputIndex(outNames, listOf("boundary", "prob_section", "section"), defaultIdx = 0)
                val fnIdx = findOutputIndex(outNames, listOf("labels", "prob_function", "function"), defaultIdx = 1)
                val secFlat = (outputs.get(secIdx) as? OnnxTensor)?.let(::readFloatArray) ?: return null
                val fnTensor = outputs.get(fnIdx) as? OnnxTensor ?: return null
                val fnShape = fnTensor.info.shape
                val fnFlat = readFloatArray(fnTensor) ?: return null
                if (secFlat.size < n) return null

                val boundary = FloatArray(n + 1)
                for (b in 0..n) {
                    val v = secFlat.getOrElse(b) { if (b == 0 || b == n) 1f else 0f }
                    boundary[b] = if (v < 0f || v > 1f) sigmoid(v) else v.coerceIn(0f, 1f)
                }

                val classFrameMajor = fnShape.size == 3 && fnShape[1] in 6L..10L
                val numClasses = if (classFrameMajor) fnShape[1].toInt() else fnShape.getOrElse(2) { 0L }.toInt()
                if (numClasses !in listOf(8, 10) || fnFlat.size < numClasses * n) return null
                val labels = initEmptyLabelMap(n)
                val probs = FloatArray(numClasses)
                for (b in 0 until n) {
                    var needsSoftmax = false
                    for (c in 0 until numClasses) {
                        val v = if (classFrameMajor) fnFlat[c * n + b] else fnFlat[b * numClasses + c]
                        if (v < 0f || v > 1f) needsSoftmax = true
                        probs[c] = v
                    }
                    if (needsSoftmax) softmaxInPlace(probs)
                    for (c in 0 until min(numClasses, KESTREL_KINDS.size)) {
                        labels.getValue(KESTREL_KINDS[c])[b] = probs[c].coerceIn(0f, 1f)
                    }
                }
                return StructureModelOutput(boundary = boundary, labels = labels)
            }
        }
    }

    /**
     * Converts per-bar [V2Bar] and optional [StemBars] into a `(1, 4, totalFrames, 81)`
     * log-filtered spectrogram on All-In-One's `log10(amp + 1)` scale.
     */
    internal fun buildBarAlignedStemLogSpec(
        bars: List<V2Bar>,
        stems: StemBars?,
        framesPerBar: Int,
        totalFrames: Int,
    ): FloatArray {
        val n = bars.size
        val out = FloatArray(4 * totalFrames * ALLINONE_FREQ_BINS)
        val p90Rms = percentile(bars.map { it.rmsDb.toDouble() }, 0.9)
        val p90Low = percentile(bars.map { it.lowDb.toDouble() }, 0.9)
        val p90High = percentile(bars.map { it.highDb.toDouble() }, 0.9)

        val channelStride = totalFrames * ALLINONE_FREQ_BINS
        for (b in 0 until n) {
            val bar = bars[b]
            val eLin = dbDeltaToAmp((bar.rmsDb - p90Rms).coerceIn(-60.0, 6.0))
            val lLin = dbDeltaToAmp((bar.lowDb - p90Low).coerceIn(-60.0, 6.0))
            val hLin = dbDeltaToAmp((bar.highDb - p90High).coerceIn(-60.0, 6.0))

            val bassAmp: Double
            val drumAmp: Double
            val otherAmp: Double
            val vocalAmp: Double
            if (stems != null && stems.covered(b)) {
                val pB = dbToLinear(stems.bassDb[b])
                val pD = dbToLinear(stems.drumsDb[b])
                val pO = dbToLinear(stems.otherDb.getOrElse(b) { -60f })
                val pV = dbToLinear(stems.vocalsDb[b])
                val scale = eLin / max(1e-6, pB + pD + pO + pV)
                bassAmp = pB * scale
                drumAmp = pD * scale
                otherAmp = pO * scale
                vocalAmp = pV * scale
            } else {
                val tonal = ((bar.clarity - 1.2f) / 3.0f).coerceIn(0f, 1f).toDouble()
                val onsetNorm = (bar.onsetRate / 3f).coerceIn(0f, 1.5f).toDouble()
                bassAmp = lLin * 0.85
                drumAmp = (0.55 * hLin + 0.45 * eLin * onsetNorm) * (1.15 - 0.35 * tonal)
                otherAmp = eLin * (0.35 + 0.45 * tonal)
                vocalAmp = eLin * tonal * 0.45
            }

            val fStart = b * framesPerBar
            val fEnd = min(totalFrames, (b + 1) * framesPerBar)
            for (bin in 0 until ALLINONE_FREQ_BINS) {
                val pc = ((bin + 4) % 12)
                val chromaGain = 0.5 + 1.5 * bar.chroma.getOrElse(pc) { 0f }.coerceIn(0f, 1f)
                val bVal = log10(1.0 + bassAmp * bassWeight(bin)).toFloat()
                val dVal = log10(1.0 + drumAmp * drumWeight(bin)).toFloat()
                val oVal = log10(1.0 + otherAmp * otherWeight(bin) * chromaGain).toFloat()
                val vVal = log10(1.0 + vocalAmp * vocalWeight(bin) * chromaGain).toFloat()
                for (t in fStart until fEnd) {
                    val row = t * ALLINONE_FREQ_BINS + bin
                    out[0 * channelStride + row] = bVal
                    out[1 * channelStride + row] = dVal
                    out[2 * channelStride + row] = oVal
                    out[3 * channelStride + row] = vVal
                }
            }
        }
        return out
    }

    private fun initEmptyLabelMap(n: Int): LinkedHashMap<SectionKind, FloatArray> = LinkedHashMap<SectionKind, FloatArray>().apply {
        put(SectionKind.INTRO, FloatArray(n))
        put(SectionKind.VERSE, FloatArray(n))
        put(SectionKind.PRE_CHORUS, FloatArray(n))
        put(SectionKind.CHORUS, FloatArray(n))
        put(SectionKind.BRIDGE, FloatArray(n))
        put(SectionKind.BUILD, FloatArray(n))
        put(SectionKind.BREAKDOWN, FloatArray(n))
        put(SectionKind.OUTRO, FloatArray(n))
        put(SectionKind.INST, FloatArray(n))
    }

    private fun findOutputIndex(names: List<String>, preferred: List<String>, defaultIdx: Int): Int {
        for (target in preferred) {
            val idx = names.indexOfFirst { it.equals(target, ignoreCase = true) }
            if (idx >= 0) return idx
        }
        return defaultIdx
    }

    private fun readFloatArray(tensor: OnnxTensor): FloatArray? {
        if (tensor.info.type != OnnxJavaType.FLOAT) return null
        val buf = tensor.floatBuffer
        val out = FloatArray(buf.remaining())
        buf.get(out)
        return out
    }

    private fun bassWeight(bin: Int): Double = when {
        bin <= 18 -> 1.8
        bin <= 30 -> 0.6
        else -> 0.08
    }

    private fun drumWeight(bin: Int): Double = when {
        bin <= 12 -> 1.3
        bin in 13..35 -> 0.5
        bin in 36..72 -> 1.4
        else -> 0.7
    }

    private fun otherWeight(bin: Int): Double = when {
        bin in 12..58 -> 1.2
        bin < 12 -> 0.3
        else -> 0.4
    }

    private fun vocalWeight(bin: Int): Double = when {
        bin in 20..56 -> 1.5
        bin in 57..68 -> 0.7
        else -> 0.05
    }

    private fun dbDeltaToAmp(deltaDb: Double): Double = 10.0.pow((deltaDb + 12.0) / 20.0) * 18.0

    private fun dbToLinear(db: Float): Double =
        if (db.isNaN() || db < -120f) 0.0 else 10.0.pow(db / 20.0)

    private fun percentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = (q * (sorted.size - 1)).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()

    private fun softmaxInPlace(x: FloatArray) {
        var maxV = Float.NEGATIVE_INFINITY
        for (v in x) if (v > maxV) maxV = v
        var sum = 0.0
        for (i in x.indices) {
            val e = exp((x[i] - maxV).toDouble())
            x[i] = e.toFloat()
            sum += e
        }
        val inv = if (sum > 1e-12) (1.0 / sum).toFloat() else 1f / x.size.coerceAtLeast(1)
        for (i in x.indices) x[i] *= inv
    }

    private fun warnSafely(message: String, failure: Throwable? = null) {
        try {
            if (failure == null) AnalysisLog.warn(message) else AnalysisLog.warn(message, failure)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
        }
    }

    companion object {
        const val DEFAULT_INTRA_OP_THREADS = 2
        const val ALLINONE_FPS = 100
        const val ALLINONE_FREQ_BINS = 81
        const val MIN_ALLINONE_FRAMES = 10_240
        const val MAX_ALLINONE_FRAMES = 32_768
        const val BAR_FEATURE_DIM = 35

        val CANDIDATE_FILENAMES = listOf(
            "allinone_harmonix_fold0.onnx",
            "allinone_harmonix_fold0.int8.onnx",
            "allinone.onnx",
            "kestrel_structure.onnx",
            "structure.onnx",
        )

        private val KESTREL_KINDS = arrayOf(
            SectionKind.INTRO,
            SectionKind.VERSE,
            SectionKind.PRE_CHORUS,
            SectionKind.CHORUS,
            SectionKind.BRIDGE,
            SectionKind.BUILD,
            SectionKind.BREAKDOWN,
            SectionKind.OUTRO,
        )

        private val DEFAULT_BACKGROUND_PRIORITY: () -> Unit = {
            runCatching {
                val processCls = Class.forName("android.os.Process")
                val setPriority = processCls.getMethod("setThreadPriority", Int::class.javaPrimitiveType)
                setPriority.invoke(null, 10) // THREAD_PRIORITY_BACKGROUND
            }.onFailure {
                runCatching { Thread.currentThread().priority = Thread.MIN_PRIORITY.coerceAtLeast(1) }
            }
        }

        /** Searches [filesDir], `filesDir/models`, and `filesDir/stems` for a staged structure ONNX model. */
        fun findModelFile(filesDir: File?): File? {
            if (filesDir == null || !filesDir.isDirectory) return null
            val dirs = listOf(filesDir, File(filesDir, "models"), File(filesDir, "stems"))
            for (dir in dirs) {
                if (!dir.isDirectory) continue
                for (name in CANDIDATE_FILENAMES) {
                    val f = File(dir, name)
                    if (f.isFile && f.length() > 0L) return f
                }
            }
            return null
        }

        fun fromDirectory(
            filesDir: () -> File?,
            threads: Int = DEFAULT_INTRA_OP_THREADS,
            onEnterInference: () -> Unit = DEFAULT_BACKGROUND_PRIORITY,
        ): OrtStructureModel = OrtStructureModel(
            modelFileProvider = { findModelFile(filesDir()) },
            threads = threads,
            onEnterInference = onEnterInference,
        )
    }
}
