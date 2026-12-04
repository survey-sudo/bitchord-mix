package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.playback.smart.BeatTracker
import com.music.bitchord.playback.smart.MelSpectrogram
import kotlinx.serialization.json.*
import java.io.File
import java.io.PrintStream

/** Independent inference on rendered PCM. No track analysis, plan, BPM or source grid is accepted. */
internal object RenderedBeatAuditCli {
    fun run(args: Array<String>, output: PrintStream = System.out, errors: PrintStream = System.err): Int = try {
        val options = cliOptions(args, setOf("non-beatmatched"))
        require(options.keys - "non-beatmatched" == setOf("wav", "model", "out")) { "Expected --wav FILE --model beat_this_final0_q8.onnx --out JSON" }
        val model = File(options.required("model")).absoluteFile
        require(model.isFile && model.name == "beat_this_final0_q8.onnx") { "Independent Beat This final0 model is required" }
        val wav = File(options.required("wav"))
        val pcm = WavReader.readStereoWav(wav)
        val mono = FloatArray(pcm.frames) { (pcm.left[it] + pcm.right[it]) * .5f }
        val resampled = if (pcm.sampleRate.toDouble() == MelSpectrogram.sampleRate) mono else
            checkNotNull(MelSpectrogram.resample(mono, pcm.sampleRate.toDouble())) { "Native model resampling unavailable" }
        val spectrogram = checkNotNull(MelSpectrogram.compute(resampled)) { "Native mel frontend unavailable" }
        var execution: BeatTracker.Execution? = null
        var rawBeats = emptyList<Double>()
        val tracker = BeatTracker(modelPath = { model.path }, inferenceThreads = { 2 })
        val grid = tracker.trackWithInference(spectrogram) { receipt, beats -> execution = receipt; rawBeats = beats }
        val receipt = checkNotNull(execution) { "Missing inference execution receipt" }
        check(receipt.modelTag == "beat_this" && receipt.modelPath == model.path && receipt.coveredFrames == receipt.inputFrames)
        require(grid != null || "non-beatmatched" in options) { "Beat This returned no usable rendered-WAV grid" }
        val json = buildJsonObject {
            put("source", "RENDERED_WAV_BEAT_THIS"); put("wavSha256", PcmIdentity.file(wav))
            put("modelPath", model.path); put("modelSha256", PcmIdentity.file(model)); put("backend", receipt.backend)
            put("inputFrames", receipt.inputFrames); put("coveredFrames", receipt.coveredFrames)
            put("gridUsable", grid != null)
            put("beatLockApplicable", "non-beatmatched" !in options)
            grid?.let { put("bpm", it.bpm); put("confidence", it.beatConfidence) }
            put("beatsSec", buildJsonArray { (grid?.beats ?: rawBeats).forEach { add(it) } })
            put("downbeatsSec", buildJsonArray { grid?.downbeats?.forEach { add(it) } })
        }
        writeJsonAtomically(File(options.required("out")), json.toString())
        output.println("Beat This inferred ${rawBeats.size} rendered-WAV peaks; usable grid=${grid != null}")
        0
    } catch (failure: Exception) {
        errors.println("RenderedBeatAuditCli: ${failure.message}")
        1
    }
}
