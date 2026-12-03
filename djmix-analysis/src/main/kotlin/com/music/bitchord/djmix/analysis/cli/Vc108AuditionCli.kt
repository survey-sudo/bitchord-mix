package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.analysis.cli.AuditionPlanDriver.requireOk
import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.AcousticProbe
import com.music.bitchord.djmix.core.planner.AcousticProbeProvider
import com.music.bitchord.djmix.core.planner.AcousticProbeWindow
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.djmix.core.recipes.ScriptExecutionGuard
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import kotlinx.serialization.json.*
import java.io.File
import java.io.PrintStream
import kotlin.math.abs
import kotlin.math.log10
import kotlin.time.TimeSource

internal object Vc108AuditionCli {
    private const val RATE = 48_000

    fun run(args: Array<String>, output: PrintStream, errors: PrintStream): Int = try {
        val options = cliOptions(args, setOf("help"))
        if ("help" in options) {
            output.println("AuditionPlanDriver --vc108 --pair-id ID --style SUBTLE|CLUB|FESTIVAL " +
                "--out-analysis A.json --in-analysis B.json --out-wav A.wav --in-wav B.wav --out-dir DIR " +
                "[--renderer BIN] [--position-ms MS] [--out-genre GENRE --in-genre GENRE]")
        } else {
            export(options)
            output.println("Wrote vc108 audition to ${options.required("out-dir")}")
        }
        0
    } catch (failure: Exception) {
        errors.println("Vc108AuditionCli: ${failure.message ?: failure::class.simpleName}")
        1
    }

    private data class Deck(val analysis: TrackAnalysisV3, val pcm: WavReader.Stereo)

    private fun deck(options: Map<String, String>, side: String): Deck {
        val analysis = auditionJson.decodeFromString<TrackAnalysisV3>(File(options.required("$side-analysis")).readText())
        val pcm = WavReader.readStereoWav(File(options.required("$side-wav")))
        require(pcm.sampleRate == RATE && analysis.isUsable && analysis.trackId.isNotBlank()) { "$side needs usable V3 and 48 kHz WAV" }
        require(PcmIdentity.stereo(pcm) == analysis.contentHash && abs(pcm.frames / 48.0 - analysis.durationMs) <= 1.0) {
            "$side WAV does not match the analysis PCM identity or duration"
        }
        return Deck(analysis, pcm)
    }

    private fun export(options: Map<String, String>) {
        val allowed = setOf("pair-id", "style", "out-analysis", "in-analysis", "out-wav", "in-wav", "out-dir",
            "renderer", "position-ms", "out-genre", "in-genre")
        require(options.keys.all { it in allowed }) { "Unknown vc108 options: ${options.keys - allowed}" }
        val pairId = options.required("pair-id")
        val level = DjLevel.valueOf(options.required("style").uppercase())
        val dir = File(options.required("out-dir")).absoluteFile
        val renderer = options["renderer"]?.let { File(it).absoluteFile.also { bin -> require(bin.canExecute()) { "Renderer is not executable: $bin" } } }
        val prepare = TimeSource.Monotonic.markNow()
        val out = deck(options, "out")
        val incoming = deck(options, "in")
        val request = PlannerRequest(1, out.analysis, incoming.analysis, djLevel = level,
            positionMs = options["position-ms"]?.toLong() ?: 0, outGenus = options["out-genre"], inGenus = options["in-genre"],
            preferNoStemVariant = true)
        val portfolio = PairPlanner.planPortfolio(request, BuiltInRecipeCatalog.mergeOverrides(RecipeRegistry.all()))
        writeJsonAtomically(File(dir, "portfolio.json"), auditionJson.encodeToString(TransitionPortfolio.serializer(), portfolio))
        val winner = checkNotNull(portfolio.winner) { "Portfolio refused ${portfolio.refusalReason}: ${portfolio.refusalDetail}" }
        val recipe = checkNotNull(RecipeRegistry.byId(winner.recipeId)) { "Portfolio winner recipe missing: ${winner.recipeId}" }
        val material = AuditionPlanDriver.materialize(winner, recipe,
            TrackAnalysisV3Mapper.fromV3(out.analysis), TrackAnalysisV3Mapper.fromV3(incoming.analysis),
            TrackAnalysisV3Mapper.toSongMap(out.analysis), TrackAnalysisV3Mapper.toSongMap(incoming.analysis),
            out.pcm, incoming.pcm, request.positionMs, stemsExpected = false, freezeVc108Rates = true)
        val plan = material.plan
        val outPath = AuditionPlanDriver.writeSlice(out.pcm, material.geometry.out, File(dir, "out.f32"))
        val inPath = AuditionPlanDriver.writeSlice(incoming.pcm, material.geometry.inbound, File(dir, "in.f32"))
        val noStemVariant = recipe.requirements.requiredStems.isNotEmpty() || recipe.requirements.minStemCount > 0
        val compiled = requireOk(RecipeInterpreter.compileFrozen(recipe, plan, material.geometry,
            material.outRegion.copy(pcmPath = outPath.path), material.inRegion.copy(pcmPath = inPath.path),
            useNoStemVariant = noStemVariant), "compileFrozen")
        val script = requireOk(ScriptExecutionGuard.validateFrozen(compiled, plan), "canonical execution guard")
        val contract = auditionJson.encodeToJsonElement(TransitionScriptV1.serializer(), script).jsonObject
        val json = buildJsonObject {
            contract.forEach { (key, value) -> if (key != "vc108Rack") put(key, value) }
            script.vc108Rack?.let { put("vc108Rack", hostRack(it)) }
            put("engine", ENGINE_VERSION)
            put("recipeId", plan.recipeId)
            put("djLevel", level.name)
            put("stemMode", "dry")
            put("assetHashes", buildJsonObject { for (file in listOf(outPath, inPath)) put(file.path, PcmIdentity.file(file)) })
        }
        val scriptFile = File(dir, "script.json")
        writeJsonAtomically(scriptFile, json.toString())
        writeJsonAtomically(File(dir, "script.contract.json"), contract.toString())
        writeJsonAtomically(File(dir, "plan.json"), auditionJson.encodeToString(TransitionPlanV1.serializer(), plan))
        val prepareMs = prepare.elapsedNow().inWholeMilliseconds
        val evidence = renderer?.let { nativeEvidence(it, dir, scriptFile, json, request, plan) }
        val planner = winner.acousticVerification ?: AcousticMixVerifier.verify(request, winner)
        val actualTechnique = script.archetypeTechnique
        val scorecard = buildJsonObject {
            put("pairId", pairId); put("djLevel", level.name); put("selectedRecipeId", plan.recipeId)
            put("plannedTechnique", winner.choreography?.technique?.name)
            put("archetypeFamily", actualTechnique?.family?.name); put("archetypeTechnique", actualTechnique?.name)
            put("tempoStrategy", if (actualTechnique?.family == DjArchetypeFamily.TEMPO_BRIDGE) actualTechnique.name else plan.geometry.name)
            put("bpmA", out.analysis.bpm); put("bpmB", incoming.analysis.bpm)
            put("keyA", out.analysis.keyCamelot); put("keyB", incoming.analysis.keyCamelot)
            put("engineTier", if (script.vc108Rack != null) "VC108_DRY" else if (script.vc105Rack != null) "VC105_DRY" else "CANONICAL_DRY")
            put("overlapDurationMs", plan.overlapDurationMs); put("hasVc108Rack", script.vc108Rack != null)
            put("classicFallback", script.vc108Rack == null || actualTechnique == null || plan.isLastResort)
            put("portfolioCandidateCount", portfolio.candidates.size)
            put("frozenExitMs", plan.frozenExitMs); put("frozenEntryMs", plan.frozenEntryMs)
            put("minSafeExitMs", out.analysis.minSafeExitMs); put("prepare_wall_ms", prepareMs)
            put("acousticVerification", acousticScore(planner, evidence?.report))
            put("renderedAudioMetrics", evidence?.let { JsonObject(it.metrics + ("prepare_wall_ms" to JsonPrimitive(prepareMs))) } ?: JsonNull)
        }
        writeJsonAtomically(File(dir, "scorecard.json"), scorecard.toString())
    }

    private data class NativeEvidence(val report: AcousticVerificationReport, val metrics: JsonObject)

    internal fun hostRack(rack: Vc108RackConfig): JsonObject = buildJsonObject {
        val settings = auditionJson.encodeToJsonElement(Vc108RackConfig.serializer(), rack).jsonObject
        settings.forEach { (key, value) -> if (key !in setOf("outgoing", "incoming") && value != JsonNull) put(key, value) }
        put("decks", buildJsonArray {
            for (side in listOf("outgoing", "incoming")) add(buildJsonObject {
                settings.getValue(side).jsonObject.forEach { (key, value) ->
                    if (value != JsonNull) {
                        put(key, if (key != "tempoRamp") value else buildJsonObject {
                            value.jsonObject.forEach { (name, field) ->
                                put(when (name) {
                                    "startFrame" -> "rampStartFrame"
                                    "endFrame" -> "rampEndFrame"
                                    else -> name
                                }, field)
                            }
                        })
                    }
                }
            })
        })
    }

    private fun nativeEvidence(
        renderer: File, dir: File, script: File, json: JsonObject, request: PlannerRequest, plan: TransitionPlanV1,
    ): NativeEvidence {
        val wave = File(dir, "transition.wav")
        val render = TimeSource.Monotonic.markNow()
        val receipt = execute(renderer, script, wave, File(dir, "render.log"))
        val renderMs = render.elapsedNow().inWholeMilliseconds
        val violations = checkNotNull(Regex("(?m)^rendered .+ frames=(\\d+) sr=(\\d+) violations=(\\d+)$").find(receipt)) {
            "Native exit-gate receipt missing"
        }.groupValues
        val pcm = WavReader.readStereoWav(wave)
        require(violations[1].toInt() == pcm.frames && violations[2].toInt() == pcm.sampleRate && pcm.sampleRate == RATE) {
            "Native receipt does not match rendered WAV"
        }
        val maxSample = maxOf(pcm.left.maxOf { abs(it) }, pcm.right.maxOf { abs(it) }).toDouble()
        val probeScript = File(dir, "probe.script.json")
        writeJsonAtomically(probeScript, JsonObject(json + ("acousticProbeOnly" to JsonPrimitive(true))).toString())
        val probeFile = File(dir, "probe.json")
        val probeTime = TimeSource.Monotonic.markNow()
        execute(renderer, probeScript, probeFile, File(dir, "probe.log"))
        val probeMs = probeTime.elapsedNow().inWholeMilliseconds
        val native = decodeProbe(probeFile.readText())
        require(native.windows.first().startFrame == 0L && native.windows.last().let { it.startFrame + it.frameCount } == pcm.frames.toLong()) {
            "Native probe does not cover the same timeline as the rendered WAV"
        }
        val report = AcousticMixVerifier.verify(request, plan, AcousticProbeProvider { _, _ -> native })
        val windows = native.windows.filter { it.startFrame * 1000 < plan.overlapDurationMs * RATE }
        val metrics = buildJsonObject {
            put("true_peak_dbtp", native.windows.maxOf { it.truePeakDbtp })
            put("lufs_dip_db", report.metrics["energyDipLu"])
            put("lufs_spike_db", report.metrics["energySpikeLu"])
            put("vocal_cut_margin_db", JsonNull); put("dual_vocal_overlap_ms", JsonNull)
            put("summed_sub_bass_peak_db", JsonNull); put("summed_sub_bass_dip_db", JsonNull)
            put("deck_sub_bass_peak_dbfs", buildJsonArray {
                add(db(windows.maxOf { it.outgoingSubBassRms })); add(db(windows.maxOf { it.incomingSubBassRms }))
            })
            put("finite_samples", true)
            put("zero_clip", maxSample < 32767.0 / 32768.0)
            put("sample_peak_dbfs", db(maxSample))
            put("exit_gate_violations", violations[3].toInt()); put("wav_frames", pcm.frames)
            put("render_wall_ms", renderMs); put("probe_wall_ms", probeMs)
        }
        return NativeEvidence(report, metrics)
    }

    private fun acousticScore(planner: AcousticVerificationReport, native: AcousticVerificationReport?): JsonObject = buildJsonObject {
        val unmeasured = if (native == null) AcousticGate.entries.toSet() else native.unavailableEvidence + setOf(
            AcousticGate.G1_PHRASE, AcousticGate.G2_DUAL_VOCAL, AcousticGate.G3_SUB_BASS,
            AcousticGate.G5_KICK_LOCK, AcousticGate.G6_HARMONY,
        )
        put("planner", auditionJson.encodeToJsonElement(AcousticVerificationReport.serializer(), planner))
        put("nativeVerifier", native?.let { auditionJson.encodeToJsonElement(AcousticVerificationReport.serializer(), it) } ?: JsonNull)
        put("gates", buildJsonObject {
            for (gate in AcousticGate.entries) put(gate.name, if (gate in unmeasured) JsonNull else JsonPrimitive(native?.gates?.get(gate) == true))
        })
        put("verdict", when {
            native == null || native.verdict == AcousticVerdict.NO_PROBE -> "NO_PROBE"
            native.gates.any { (gate, passed) -> gate !in unmeasured && !passed } -> "FAILED"
            unmeasured.isNotEmpty() -> "INCOMPLETE_EVIDENCE"
            else -> native.verdict.name
        })
        put("repairPasses", planner.repairPasses)
        put("unavailableEvidence", buildJsonArray { unmeasured.sortedBy { it.ordinal }.forEach { add(it.name) } })
        put("limitations", "Dry native vocal taps cannot separate singers; no summed bass, kick lag, harmonic roughness or pre-transition LUFS in host ABI. " +
            "Native verifier may use V3 baseline/grid/chroma; no native repair or APK/SCNet validation was performed.")
    }

    private fun execute(renderer: File, script: File, output: File, log: File): String {
        val process = ProcessBuilder(renderer.path, "--render", script.path, "--out", output.path)
            .redirectErrorStream(true).redirectOutput(log).start()
        val status = process.waitFor()
        val receipt = log.readText()
        check(status == 0 && output.length() > 0) { "Native ${output.name} failed ($status): ${receipt.trim()}" }
        return receipt
    }

    internal fun decodeProbe(text: String): AcousticProbe {
        val root = Json.parseToJsonElement(text).jsonObject
        val rate = root.getValue("sampleRateHz").jsonPrimitive.int
        require(rate == RATE)
        val packed = root.getValue("windows").jsonArray.flatMap { item ->
            val row = item.jsonObject
            val start = row.getValue("startFrame").jsonPrimitive.long
            val frames = row.getValue("frameCount").jsonPrimitive.int
            require(start in -(1L shl 48)..(1L shl 48) && frames in 1..(rate / 10)) { "Invalid native probe window geometry" }
            buildList {
                add(start.toDouble()); add(frames.toDouble())
                for (key in listOf("dryRms", "vocalRms", "subBassRms", "kickOnsetPeak")) {
                    val pair = row.getValue(key).jsonArray
                    require(pair.size == 2) { "Expected OUT/IN native taps for $key" }
                    addAll(pair.map { it.jsonPrimitive.double.also { value -> require(value >= 0) } })
                }
                add(row.getValue("summedLufs").jsonPrimitive.double)
                add(row.getValue("truePeakDbtp").jsonPrimitive.double)
            }
        }
        val windows = AcousticProbeWindow.decodeNative(packed.toDoubleArray())
        require(windows.isNotEmpty() && windows.zipWithNext().all { (left, right) -> left.startFrame + left.frameCount == right.startFrame }) {
            "Invalid or discontinuous native probe"
        }
        return AcousticProbe(rate, windows, AcousticProbeSource.NATIVE_PCM)
    }

    private fun db(amplitude: Double): Double = 20 * log10(amplitude.coerceAtLeast(1e-6))
}
