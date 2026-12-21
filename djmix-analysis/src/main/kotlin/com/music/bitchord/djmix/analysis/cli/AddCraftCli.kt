package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.analysis.fixtures.FixtureWriter
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.analysis.toBandFrames
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.NativeTrackDsp
import java.io.File
import java.io.PrintStream
import kotlin.math.abs

/**
 * Refreshes a saved analysis with its craft features from the song's audio, on the grid it already holds, so no
 * model runs again. `--analysis A.json --wav W.wav --out O.json`, or `--batch FILE` with one such triple per line.
 */
internal object AddCraftCli {
    fun run(args: Array<String>, output: PrintStream = System.out, errors: PrintStream = System.err): Int = try {
        val options = cliOptions(args)
        val jobs = options["batch"]?.let { list ->
            File(list).readLines().filter { it.isNotBlank() }.map { line -> line.trim().split(Regex("\\s+")).also { require(it.size == 3) { "Expected 'analysis wav out': $line" } } }
        } ?: listOf(listOf(options.required("analysis"), options.required("wav"), options.required("out")))
        for ((analysis, wav, out) in jobs) addCraft(File(analysis), File(wav), File(out), output)
        0
    } catch (failure: Exception) {
        errors.println("AddCraft: ${failure.message ?: failure::class.simpleName}")
        1
    }

    private fun addCraft(analysisFile: File, wav: File, out: File, output: PrintStream) {
        val v3 = auditionJson.decodeFromString(TrackAnalysisV3.serializer(), analysisFile.readText())
        val audio = WavReader.readStereoWav(wav)
        // The pipelines read this at the model rate, so the numbers match what a fresh analysis would store.
        val modelRate = MelSpectrogram.sampleRate
        val mono = audio.mono()
        val pcm = if (audio.sampleRate.toDouble() == modelRate) mono else
            checkNotNull(MelSpectrogram.resample(mono, audio.sampleRate.toDouble(), modelRate)) { "Native resampling unavailable" }
        // Stored frames decode here, at load time, where the JSON parser used to materialize the float
        // arrays; the timed region below then starts from ready FloatArrays exactly as before base64.
        // Whole-track 4/4 rows only: the extractor returns null otherwise, so frame work is dead there.
        val storedFrames = if (!v3.beatsWholeTrack || v3.beatsPerBar != 4) null
            else v3.craftBandFrames?.let { runCatching { it.toBandFrames() }.getOrNull() }
        val started = System.nanoTime()
        // Same scope as before (model-rate PCM in, craft out). Rows without stored frames fall back to
        // computing the identical frames natively, still inside the timed region.
        val frames = storedFrames ?: if (!v3.beatsWholeTrack || v3.beatsPerBar != 4) null else NativeTrackDsp.craftFrames(pcm, modelRate.toInt())
        val craft = if (!v3.beatsWholeTrack) null else CraftFeatureExtractor.extract(
            pcm, modelRate.toInt(), v3.beatsMs, v3.downbeatsMs, v3.beatsPerBar, v3.perBeatChroma,
            v3.vocalPresence50fps.toFloatArray(), CraftFeatureExtractor.marksOf(v3.structure), frames,
        )
        val ms = (System.nanoTime() - started) / 1_000_000
        writeJsonAtomically(out, FixtureWriter.toJson(v3.copy(craft = craft)))
        val phrases = v3.structure.phrases.filter { it.confidence > 0f }
        val agree = if (craft == null || phrases.isEmpty()) "-" else {
            val hits = phrases.count { p ->
                val bar = craft.barStartMs.indices.minByOrNull { abs(craft.barStartMs[it] - p.timeMs) }!!
                craft.isPhraseStart(bar)
            }
            "$hits/${phrases.size}"
        }
        output.println(listOf(
            analysisFile.nameWithoutExtension, craft?.bars ?: "null", craft?.let { "${it.phraseOffset}/${it.phraseOffset8} c${it.phraseConfidence}" } ?: "-",
            "agree=$agree", craft?.payoffs?.joinToString(",") { "${it.timeMs / 1000}s:${it.kind.name.take(1)}${it.score}" } ?: "-",
            "loops=${craft?.loops?.size ?: 0}", "swing=${craft?.swing}", "perc=${craft?.percussive}", "${ms}ms",
        ).joinToString("\t"))
    }
}
