package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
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
 *   --plan-survey --analysis-dir DIR --pairs FILE [--mix-energy N] [--position-ms N] [--assume-stems]
 * FILE holds one "outId inId" pair per line; DIR holds <id>.json TrackAnalysisV3 exports.
 * Prints one JSON object per pair.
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
        for ((outId, inId) in pairs) {
            val line = runCatching {
                val out = load(outId)
                val inn = load(inId)
                val request = PlannerRequest(
                    generation = 1, outTrack = out, inTrack = inn, outTitle = outId, inTitle = inId,
                    djLevel = legacyLevelForEnergy(energy), mixEnergy = energy, positionMs = position,
                    preferNoStemVariant = "assume-stems" !in options, stemsExpected = "assume-stems" in options,
                )
                val result = PlanSurvey.explain(request)
                JsonObject(mapOf(
                    "out" to JsonPrimitive(outId), "in" to JsonPrimitive(inId),
                    "outBpm" to JsonPrimitive(out.bpm), "inBpm" to JsonPrimitive(inn.bpm),
                    "generated" to JsonPrimitive(result.generated),
                    "evaluatedPlacements" to JsonPrimitive(result.evaluatedPlacements),
                    "refusal" to (result.refusal?.let(::JsonPrimitive) ?: JsonNull),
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
                JsonObject(mapOf("out" to JsonPrimitive(outId), "in" to JsonPrimitive(inId),
                    "error" to JsonPrimitive(error.toString())))
            }
            output.println(line.toString())
        }
        0
    } catch (error: Exception) {
        errors.println("plan-survey: ${error.message}")
        2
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
