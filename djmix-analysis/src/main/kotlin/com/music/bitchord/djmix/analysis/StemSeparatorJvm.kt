package com.music.bitchord.djmix.analysis

import com.music.bitchord.djmix.analysis.cli.PcmIdentity
import com.music.bitchord.djmix.analysis.cli.WavReader
import com.music.bitchord.playback.smart.OrtStemEngine
import com.music.bitchord.playback.smart.StemCache
import com.music.bitchord.playback.smart.StemModels
import com.music.bitchord.playback.smart.StemNative
import com.music.bitchord.playback.smart.StemProvider
import com.music.bitchord.playback.smart.StemSeparator as PlaybackStemSeparator
import java.io.Closeable
import java.io.File
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** I/O adapter to the playback separator, ORT engine and native DSP. No host STFT or resampler. */
class StemSeparatorJvm(private val model: File, threads: Int = 4) : StemSeparator, Closeable {
    val modelSha256 = PcmIdentity.file(model)
    private val spec = StemModels.candidates.firstOrNull { candidate ->
        candidate.files.size == 1 && candidate.files.single().let {
            it.sha256.isNotBlank() && model.length() == it.bytes && it.sha256 == modelSha256
        }
    } ?: error("SCNet model is unpinned or differs from the production StemModels identity")
    private val engine = OrtStemEngine(spec, listOf(model), StemNative, { threads })
    private val separator = PlaybackStemSeparator(engine = { engine }, legacy = null, cache = StemCache({ null }))

    override fun separate(pcm: FloatArray, sampleRate: Double): Map<String, FloatArray> {
        require(sampleRate.isFinite() && sampleRate > 0)
        return separateStereo(WavReader.Stereo(pcm, pcm, sampleRate.roundToInt())).mapValues { it.value.mono() }
    }

    fun separateStereo(pcm: WavReader.Stereo): Map<String, WavReader.Stereo> = separateWindow(pcm, 0, pcm.frames)

    fun separateWindow(pcm: WavReader.Stereo, startFrame: Int, endFrame: Int): Map<String, WavReader.Stereo> {
        check(StemNative.available) { "Production native stem DSP is unavailable" }
        return separateWindowUsing(pcm, startFrame, endFrame, separator)
    }

    /** Measure stereo vocal power on the source clock, using the same separator as stem export. */
    fun measureVocalPresence(pcm: WavReader.Stereo): VocalExecutionResult {
        require(pcm.frames > 0 && pcm.sampleRate >= VOCAL_FPS && spec == StemModels.SCNET_INT8)
        val count = vocalFrameCount(pcm.frames, pcm.sampleRate)
        val curve = FloatArray(count)
        fun sourceFrame(bin: Int) = ((bin.toLong() * pcm.sampleRate + VOCAL_FPS - 1) / VOCAL_FPS)
            .coerceAtMost(pcm.frames.toLong()).toInt()
        // Keep each separation bounded by the render separator's cap. Read surrounding audio for
        // context, but only measure the core, so no frame is duplicated or padded at a join.
        val padBins = 4 * VOCAL_FPS
        val coreBins = MAX_REGION_SECONDS * VOCAL_FPS - 2 * padBins
        for (firstBin in curve.indices step coreBins) {
            val endBin = minOf(count, firstBin + coreBins)
            val windowFirst = sourceFrame(maxOf(0, firstBin - padBins))
            val windowEnd = sourceFrame(minOf(count, endBin + padBins))
            val vocals = separateWindow(pcm, windowFirst, windowEnd).getValue("VOCALS")
            for (bin in firstBin until endBin) {
                val first = sourceFrame(bin) - windowFirst
                val end = sourceFrame(bin + 1) - windowFirst
                var power = 0.0
                for (i in first until end) {
                    val l = vocals.left[i].toDouble()
                    val r = vocals.right[i].toDouble()
                    power += l * l + r * r
                }
                val rms = sqrt(power / (2.0 * (end - first)))
                // Fixed absolute scale (-50 to -10 dBFS), not a classifier probability.
                curve[bin] = if (rms == 0.0) 0f else ((20 * log10(rms) + 50) / 40).coerceIn(0.0, 1.0).toFloat()
            }
        }
        return VocalExecutionResult(curve, ModelExecutionEvidence(
            VOCAL_MODEL_TAG, model.absolutePath, "CPU (ONNX Runtime; native SCNet separation + 50 fps RMS)",
            inputFrames = count, coveredFrames = curve.size,
        ))
    }

    override fun close() { separator.trim(); engine.release() }

    companion object {
        const val MODEL_RATE = 44_100
        const val MODEL_FRAMES = 476
        const val MAX_REGION_SECONDS = 48
        const val VOCAL_FPS = 50
        const val VOCAL_MODEL_TAG = "scnet-vocal-stem-rms"
        val KINDS = listOf("VOCALS", "DRUMS", "BASS", "OTHER")

        internal fun vocalFrameCount(frames: Int, rate: Int): Int = ((frames - 1L) * VOCAL_FPS / rate + 1).toInt()

        /** Tests exercise the actual window adapter and production StemProvider contract. */
        internal fun separateWindowUsing(
            pcm: WavReader.Stereo, startFrame: Int, endFrame: Int, provider: StemProvider,
        ): Map<String, WavReader.Stereo> {
            require(pcm.sampleRate > 0 && pcm.frames == pcm.right.size && startFrame >= 0 && endFrame > startFrame && endFrame <= pcm.frames)
            require(endFrame.toLong() - startFrame <= pcm.sampleRate.toLong() * MAX_REGION_SECONDS) { "SCNet overlap exceeds the 48 second cap" }
            val left = pcm.left.copyOfRange(startFrame, endFrame)
            val right = pcm.right.copyOfRange(startFrame, endFrame)
            require(left.all { it.isFinite() } && right.all { it.isFinite() })
            val result = checkNotNull(provider.separate(left, right, pcm.sampleRate, startFrame.toDouble() / pcm.sampleRate)) {
                "Production stem separator returned unavailable"
            }
            require(result.frames == endFrame - startFrame && result.sampleRate == pcm.sampleRate &&
                result.regionStartSec == startFrame.toDouble() / pcm.sampleRate && result.stemCount == 4) { "Misaligned production stems" }
            return com.music.bitchord.playback.smart.StemKind.entries.associate { kind ->
                val l = checkNotNull(result.left[kind]); val r = checkNotNull(result.right[kind])
                require(l.size == result.frames && r.size == result.frames && l.all { it.isFinite() } && r.all { it.isFinite() })
                kind.name to WavReader.Stereo(l, r, result.sampleRate)
            }
        }
    }
}
