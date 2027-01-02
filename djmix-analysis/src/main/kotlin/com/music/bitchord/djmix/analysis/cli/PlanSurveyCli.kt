package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.djmix.core.planner.PlanSurvey
import com.music.bitchord.djmix.core.planner.PlannerRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.PrintStream

/**
 * Planning survey over many real pairs: every admitted candidate with its score parts.
 * Planning only (no render). Usage:
 *   --plan-survey --analysis-dir DIR --pairs FILE [--mix-energy N] [--position-ms N] [--assume-stems] [--true-moments]
 * FILE holds one "outId inId" pair per line; DIR holds <id>.json TrackAnalysisV3 exports.
 * Prints one JSON object per pair. With --verify-wav-dir DIR, instead compile each top
 * dry portfolio selection against its verified 48 kHz WAVs. No acoustic repair or render.
 * Returns 1 if any pair fails. Use --position-ms 0 to match the audition CLI.
 */
object PlanSurveyCli {
    fun run(args: Array<String>, output: PrintStream = System.out, errors: PrintStream = System.err): Int = try {
        val options = parseOptions(args)
        val dir = File(options.getValue("analysis-dir"))
        val energy = (options["mix-energy"] ?: "55").toInt().coerceIn(0, 100)
        val position = (options["position-ms"] ?: "30000").toLong()
        val pairs = File(options.getValue("pairs")).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.split(Regex("\\s+")).let { parts -> parts[0] to parts[1] } }
        val cache = HashMap<String, TrackAnalysisV3>()
        fun load(id: String) = cache.getOrPut(id) {
            auditionJson.decodeFromString(TrackAnalysisV3.serializer(), File(dir, "$id.json").readText())
        }
        val verifier = options["verify-wav-dir"]?.let { dirName ->
            require(pairs.isNotEmpty()) { "No pairs to verify" }
            require("assume-stems" !in options) { "WAV geometry verification requires dry inputs" }
            DryVerifier(File(dirName))
        }
        var failed = false
        for ((outId, inId) in pairs) {
            val line = runCatching {
                // A song the analyser could not read is a verdict (the app plays it gapless), not a tool fault.
                if (verifier == null && listOf(outId, inId).any { !File(dir, "$it.json").isFile })
                    return@runCatching JsonObject(mapOf("out" to JsonPrimitive(outId), "in" to JsonPrimitive(inId),
                        "verdict" to JsonPrimitive(com.music.bitchord.djmix.core.contracts.MixVerdict.AbstainGapless(
                            RefusalReason.WAITING_ON_ANALYSIS, "analysis_missing").tier),
                        "refusal" to JsonPrimitive(RefusalReason.WAITING_ON_ANALYSIS.name), "rows" to JsonArray(emptyList())))
                val out = load(outId)
                val inn = load(inId)
                val request = PlannerRequest(
                    generation = 1, outTrack = out, inTrack = inn, outTitle = outId, inTitle = inId,
                    djLevel = legacyLevelForEnergy(energy), mixEnergy = energy, positionMs = position,
                    preferNoStemVariant = "assume-stems" !in options, stemsExpected = "assume-stems" in options,
                    trueMoments = "true-moments" in options,
                )
                if (verifier != null) return@runCatching verifier.checkPair(request, outId, inId)
                val result = PlanSurvey.explain(request)
                JsonObject(mapOf(
                    "out" to JsonPrimitive(outId), "in" to JsonPrimitive(inId),
                    "verdict" to JsonPrimitive(result.verdict.tier),
                    "outBpm" to JsonPrimitive(out.bpm), "inBpm" to JsonPrimitive(inn.bpm),
                    "generated" to JsonPrimitive(result.generated),
                    "evaluatedPlacements" to JsonPrimitive(result.evaluatedPlacements),
                    "refusal" to (result.refusal?.let(::JsonPrimitive) ?: JsonNull),
                    "trace" to JsonPrimitive(result.trace),
                    "rows" to JsonArray(result.rows.map { row ->
                        JsonObject(mapOf(
                            "technique" to JsonPrimitive(row.technique), "recipe" to JsonPrimitive(row.recipeId),
                            "total" to JsonPrimitive(row.total), "fit" to JsonPrimitive(row.fit),
                            "exitMs" to JsonPrimitive(row.exitMs), "entryMs" to JsonPrimitive(row.entryMs),
                            "overlapMs" to JsonPrimitive(row.overlapMs),
                            "parts" to JsonObject(row.parts.mapValues { (_, v) ->
                                if (v.isFinite()) JsonPrimitive(v) else JsonNull }),
                        ))
                    }),
                ))
            }.getOrElse { error ->
                failed = true
                JsonObject(mapOf("out" to JsonPrimitive(outId), "in" to JsonPrimitive(inId),
                    "error" to JsonPrimitive(error.toString())))
            }
            output.println(line.toString())
        }
        if (verifier != null && failed) 1 else 0
    } catch (error: Exception) {
        errors.println("plan-survey: ${error.message}")
        2
    }

    private class DryVerifier(private val dir: File) {
        // Cache decoded recordings, never pair decisions. Leave room for the working pair.
        private val cache = LinkedHashMap<String, WavReader.Stereo>(32, .75f, true)
        private val limit = Runtime.getRuntime().maxMemory() / 2
        private var cachedBytes = 0L

        private fun audio(id: String, track: TrackAnalysisV3): WavReader.Stereo {
            require(track.trackId == id && track.isUsable) { "Wrong or unavailable analysis for $id" }
            cache[id]?.let { return it }
            val wav = WavReader.readStereoWav(File(dir, "$id.wav"))
            require(wav.sampleRate == 48_000 && kotlin.math.abs(wav.frames / 48.0 - track.durationMs) <= 1 &&
                PcmIdentity.stereo(wav) == track.contentHash) { "PCM mismatch for $id" }
            val size = wav.frames * 8L
            if (size <= limit) {
                while (cachedBytes + size > limit) {
                    cachedBytes -= cache.remove(cache.keys.first())!!.frames * 8L
                }
                cache[id] = wav
                cachedBytes += size
            }
            return wav
        }

        fun checkPair(req: PlannerRequest, outId: String, inId: String): JsonObject {
            val out = req.outTrack
            val inn = req.inTrack
            val portfolio = PairPlanner.planPortfolio(req, BuiltInRecipeCatalog.mergeOverrides(RecipeRegistry.all()))
            val top = checkNotNull(portfolio.candidates.firstOrNull()) { "No candidate: ${portfolio.refusalDetail}" }
            val recipe = checkNotNull(RecipeRegistry.byId(top.recipeId))
            val material = AuditionPlanDriver.materialize(top, recipe,
                TrackAnalysisV3Mapper.fromV3(out), TrackAnalysisV3Mapper.fromV3(inn),
                TrackAnalysisV3Mapper.toSongMap(out), TrackAnalysisV3Mapper.toSongMap(inn),
                audio(outId, out), audio(inId, inn), req.positionMs, stemsExpected = false)
            Vc108AuditionCli.checkedScript(recipe, material, emptyList())
            return JsonObject(mapOf("out" to JsonPrimitive(out.trackId), "in" to JsonPrimitive(inn.trackId),
                "recipe" to JsonPrimitive(top.recipeId), "exitMs" to JsonPrimitive(top.frozenExitMs),
                "entryMs" to JsonPrimitive(top.frozenEntryMs), "compiled" to JsonPrimitive(true)))
        }
    }

    private fun parseOptions(args: Array<String>): Map<String, String> {
        val options = LinkedHashMap<String, String>()
        var index = 0
        while (index < args.size) {
            val key = args[index].removePrefix("--")
            val value = args.getOrNull(index + 1)?.takeIf { !it.startsWith("--") }
            options[key] = value ?: "true"
            index += if (value != null) 2 else 1
        }
        return options
    }
}
