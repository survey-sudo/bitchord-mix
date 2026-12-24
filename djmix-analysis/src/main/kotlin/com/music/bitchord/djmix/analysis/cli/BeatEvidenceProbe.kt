package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.playback.smart.BeatTracker
import com.music.bitchord.playback.smart.MelSpectrogram
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File

/** Research-only raw logit probe; does not write app data or alter beat picking. */
fun main(args: Array<String>) {
    val wallStart = System.currentTimeMillis()
    require(args.size == 3) { "BeatEvidenceProbe WAV NIROVI_MODEL OUT_BIN" }
    val wav = File(args[0]); val model = File(args[1]); val out = File(args[2])
    val stereo = WavReader.readStereoWav(wav)
    val mono = FloatArray(stereo.frames) { (stereo.left[it] + stereo.right[it]) * .5f }
    val resampled = if (stereo.sampleRate.toDouble() == MelSpectrogram.sampleRate) mono else
        checkNotNull(MelSpectrogram.resample(mono, stereo.sampleRate.toDouble())) { "resample unavailable" }
    var logits: Pair<FloatArray, FloatArray>? = null
    val tracker = BeatTracker(modelPath = { model.path }, inferenceThreads = { 2 })
    val t0 = System.currentTimeMillis()
    val grid = tracker.trackWithEvidence(resampled, { b, d -> logits = b to d })
    val ms = System.currentTimeMillis() - t0
    checkNotNull(grid) { "no grid" }; val (b, d) = checkNotNull(logits) { "no logits" }
    check(b.size == d.size)
    DataOutputStream(BufferedOutputStream(out.outputStream())).use { s ->
        s.writeBytes("BTEF1"); s.writeInt(b.size); s.writeInt(tracker.lastModelTag.length)
        s.writeBytes(tracker.lastModelTag)
        for (x in b) s.writeFloat(x)
        for (x in d) s.writeFloat(x)
    }
    File(out.path + ".txt").writeText(buildString {
        appendLine("elapsedMs=${System.currentTimeMillis() - wallStart} bpm=${grid.bpm} conf=${grid.beatConfidence} bpb=${grid.beatsPerBar}")
        appendLine("beats " + grid.beats.joinToString(" "))
        appendLine("downbeats " + grid.downbeats.joinToString(" "))
    })
    println("PROBE frames=${b.size} beats=${grid.beats.size} downbeats=${grid.downbeats.size} bpm=${grid.bpm} bpb=${grid.beatsPerBar} conf=${grid.beatConfidence} model=${tracker.lastModelTag} elapsedMs=$ms")
}
