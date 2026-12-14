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
            output.println("AuditionPlanDriver --vc108 --pair-id ID [--mix-energy 0..100 | --style SUBTLE|CLUB|FESTIVAL] " +
                "--out-analysis A.json --in-analysis B.json --out-wav A.wav --in-wav B.wav --out-dir DIR " +
                "[--renderer BIN] [--candidate-rank N] [--position-ms MS] [--out-genre GENRE --in-genre GENRE]")
            output.println("--candidate-rank renders the Nth plan from the unchanged planner shortlist (one-based; default: 1).")
            output.println("--plan-id-contains TEXT walks the ranking past the shortlist and renders the best plan whose id contains TEXT.")
        } else {
            export(options)
            output.println("Wrote vc108 audition to ${options.required("out-dir")}")
        }
        0
    } catch (failure: Exception) {
        errors.println("Vc108AuditionCli: ${failure.message ?: failure::class.simpleName}")
        1
    }

    private data class Deck(val analysis: TrackAnalysisV3, val pcm: WavReader.Stereo,
        val stems: Map<StemKind, WavReader.Stereo> = emptyMap())

    private fun deck(options: Map<String, String>, side: String): Deck {
        val analysis = auditionJson.decodeFromString<TrackAnalysisV3>(File(options.required("$side-analysis")).readText())
        val pcm = WavReader.readStereoWav(File(options.required("$side-wav")))
        require(pcm.sampleRate == RATE && analysis.isUsable && analysis.trackId.isNotBlank()) { "$side needs usable V3 and 48 kHz WAV" }
        require(PcmIdentity.stereo(pcm) == analysis.contentHash && abs(pcm.frames / 48.0 - analysis.durationMs) <= 1.0) {
            "$side WAV does not match the analysis PCM identity or duration"
        }
        val stems = options["$side-synthetic-stems"]?.let { path ->
            val manifest = Json.parseToJsonElement(File(path).readText()).jsonObject
            require(manifest.getValue("fixture").jsonPrimitive.content == "synthetic-separated-components" &&
                manifest.getValue("sourcePcmSha256").jsonPrimitive.content == analysis.contentHash &&
                manifest.getValue("frameCount").jsonPrimitive.int == pcm.frames &&
                manifest.getValue("sampleRateHz").jsonPrimitive.int == RATE) { "Synthetic stem source identity differs" }
            manifest.getValue("stems").jsonObject.map { (kind, file) ->
                StemKind.valueOf(kind) to WavReader.readStereoPcm(File(file.jsonPrimitive.content), RATE).also {
                    require(it.frames == pcm.frames) { "Stem $kind does not cover the source PCM" }
                }
            }.toMap().also { require(it.keys == StemKind.entries.toSet()) { "Four real fixture components required" } }
        }.orEmpty()
        return Deck(analysis, pcm, stems)
    }

    private fun export(options: Map<String, String>) {
        val allowed = setOf("pair-id", "style", "mix-energy", "out-analysis", "in-analysis", "out-wav", "in-wav", "out-dir",
            "renderer", "candidate-rank", "position-ms", "out-genre", "in-genre", "out-synthetic-stems", "in-synthetic-stems",
            "generation", "recent-techniques", "plan-id-contains")
        require(options.keys.all { it in allowed }) { "Unknown vc108 options: ${options.keys - allowed}" }
        val pairId = options.required("pair-id")
        val candidateRank = (options["candidate-rank"] ?: "1").toIntOrNull()
        require(candidateRank != null && candidateRank > 0) { "--candidate-rank must be a positive integer" }
        val energy = options["mix-energy"]?.toInt()?.coerceIn(0, 100)
            ?: defaultEnergyFor(options["style"]?.let { DjLevel.valueOf(it.uppercase()) } ?: DjLevel.SUBTLE)
        val level = legacyLevelForEnergy(energy)
        val dir = File(options.required("out-dir")).absoluteFile
        val renderer = options["renderer"]?.let { File(it).absoluteFile.also { bin -> require(bin.canExecute()) { "Renderer is not executable: $bin" } } }
        val prepare = TimeSource.Monotonic.markNow()
        val out = deck(options, "out")
        val incoming = deck(options, "in")
        var probeNumber = 0
        val provider = renderer?.let { bin -> AcousticProbeProvider { req, candidate ->
            val attempt = File(dir, "native-probes/${probeNumber++}")
            writeJsonAtomically(File(attempt, "candidate.plan.json"), auditionJson.encodeToString(TransitionPlanV1.serializer(), candidate))
            try {
                val compiled = compileCandidate(candidate, req, out, incoming, attempt)
                val probeScript = File(attempt, "probe.script.json")
                writeJsonAtomically(probeScript, JsonObject(compiled.json + ("acousticProbeOnly" to JsonPrimitive(true))).toString())
                val probeFile = File(attempt, "probe.json")
                execute(bin, probeScript, probeFile, File(attempt, "probe.log"))
                val probe = decodeProbe(probeFile.readText())
                val report = AcousticMixVerifier.verify(req, candidate, AcousticProbeProvider { _, _ -> probe })
                writeJsonAtomically(File(attempt, "native-verdict.json"), auditionJson.encodeToString(AcousticVerificationReport.serializer(), report))
                probe
            } finally {
                // Retain evidence, including failed geometry; release reproducible raw regions.
                attempt.listFiles()?.filter { it.extension == "f32" }?.forEach { check(it.delete()) { "Cannot remove probe scratch ${it.name}" } }
            }
        } }
        require(out.stems.isEmpty() == incoming.stems.isEmpty()) { "Fixture stems must be supplied for both decks" }
        val request = PlannerRequest(options["generation"]?.toLong() ?: 1, out.analysis, incoming.analysis, djLevel = level,
            positionMs = options["position-ms"]?.toLong() ?: 0, outGenus = options["out-genre"], inGenus = options["in-genre"],
            preferNoStemVariant = out.stems.isEmpty(), mixEnergy = energy,
            recentTechniques = options["recent-techniques"]?.split(',')?.map { DjTechnique.valueOf(it) }.orEmpty())
        val portfolio = PairPlanner.planPortfolio(request, BuiltInRecipeCatalog.mergeOverrides(RecipeRegistry.all()))
        writeJsonAtomically(File(dir, "portfolio.json"), auditionJson.encodeToString(TransitionPortfolio.serializer(), portfolio))
        check(portfolio.candidates.isNotEmpty()) { "Portfolio refused ${portfolio.refusalReason}: ${portfolio.refusalDetail}" }
        // Audition only: walk the ranking three plans at a time (excluding plans already offered)
        // until one matches, so a candidate ranked below the shortlist can still be heard.
        val wanted = options["plan-id-contains"]
        var walkedRank = candidateRank
        val selected = if (wanted == null) {
            portfolio.candidates.getOrNull(candidateRank - 1)
                ?: error("Portfolio has ${portfolio.candidates.size} candidates; cannot audition rank $candidateRank")
        } else {
            val offered = mutableListOf<TransitionPlanV1>()
            var page = portfolio
            while (offered.none { wanted in it.planId } && page.candidates.isNotEmpty() && offered.size < 60) {
                offered += page.candidates
                page = PairPlanner.planPortfolio(request.copy(excludedPlanIds = offered.map { it.planId }.toSet()),
                    BuiltInRecipeCatalog.mergeOverrides(RecipeRegistry.all()))
            }
            val index = offered.indexOfFirst { wanted in it.planId }
            check(index >= 0) { "No ranked plan id contains '$wanted' among ${offered.size} offered" }
            walkedRank = index + 1
            writeJsonAtomically(File(dir, "walked-ranking.json"), JsonArray(offered.map { JsonPrimitive(it.planId) }).toString())
            offered[index]
        }
        // One fast native loudness-calibration pass on the auditioned candidate: p90 deck
        // auto-trim, gentle ENERGY_GAIN and the -1 dBTP ceiling are locked into the plan
        // that is then compiled and rendered. Advisory gates never veto the render.
        val calibrated = if (provider != null) AcousticMixVerifier.verifyWithRepair(request, selected, provider) else selected
        val compiled = compileCandidate(calibrated, request, out, incoming, dir)
        val plan = compiled.plan
        val script = compiled.script
        val contract = auditionJson.encodeToJsonElement(TransitionScriptV1.serializer(), script).jsonObject
        val json = compiled.json
        val scriptFile = File(dir, "script.json")
        writeJsonAtomically(scriptFile, json.toString())
        writeJsonAtomically(File(dir, "script.contract.json"), contract.toString())
        writeJsonAtomically(File(dir, "plan.json"), auditionJson.encodeToString(TransitionPlanV1.serializer(), plan))
        val prepareMs = prepare.elapsedNow().inWholeMilliseconds
        val evidence = renderer?.let { nativeEvidence(it, dir, scriptFile, json, request, plan) }
        val planner = calibrated.acousticVerification ?: selected.acousticVerification ?: AcousticMixVerifier.verify(request, selected)
        val actualTechnique = script.archetypeTechnique
        val scorecard = buildJsonObject {
            put("pairId", pairId); put("djLevel", plan.djLevel.name); put("mixEnergy", plan.mixEnergy)
            put("selectedRecipeId", plan.recipeId)
            put("plannedTechnique", selected.choreography?.technique?.name)
            put("archetypeFamily", actualTechnique?.family?.name); put("archetypeTechnique", actualTechnique?.name)
            put("tempoStrategy", if (actualTechnique?.family == DjArchetypeFamily.TEMPO_BRIDGE) actualTechnique.name else plan.geometry.name)
            put("bpmA", out.analysis.bpm); put("bpmB", incoming.analysis.bpm)
            put("keyA", out.analysis.keyCamelot); put("keyB", incoming.analysis.keyCamelot)
            put("engineTier", if (script.vc108Rack != null) "VC108_DRY" else if (script.vc105Rack != null) "VC105_DRY" else "CANONICAL_DRY")
            put("overlapDurationMs", plan.overlapDurationMs); put("hasVc108Rack", script.vc108Rack != null)
            put("classicFallback", script.vc108Rack == null || actualTechnique == null || plan.isLastResort)
            put("portfolioCandidateCount", portfolio.candidates.size); put("portfolioRank", walkedRank)
            put("stemCount", script.stems.size); put("stemMode", if (script.stems.isEmpty()) "dry" else "synthetic-separated")
            put("recentTechniques", buildJsonArray { request.recentTechniques.forEach { add(it.name) } })
            put("beatMatched", selected.choreography?.beatMatched == true)
            put("frozenExitMs", plan.frozenExitMs); put("frozenEntryMs", plan.frozenEntryMs)
            put("minSafeExitMs", out.analysis.minSafeExitMs); put("prepare_wall_ms", prepareMs)
            put("qualityScore", plan.choreography?.let { planner.qualityScore })
            put("deckBAutoTrimDb", plan.choreography?.deckBAutoTrimDb)
            put("energyGainPoints", plan.choreography?.energyGain?.size ?: 0)
            put("acousticVerification", acousticScore(planner, evidence?.report))
            put("renderedAudioMetrics", evidence?.let { JsonObject(it.metrics + ("prepare_wall_ms" to JsonPrimitive(prepareMs))) } ?: JsonNull)
        }
        writeJsonAtomically(File(dir, "scorecard.json"), scorecard.toString())
    }

    private data class NativeEvidence(val report: AcousticVerificationReport, val metrics: JsonObject)

    private data class HostCandidate(val plan: TransitionPlanV1, val script: TransitionScriptV1, val json: JsonObject)

    private fun compileCandidate(candidate: TransitionPlanV1, request: PlannerRequest, out: Deck, incoming: Deck, dir: File): HostCandidate {
        val recipe = checkNotNull(RecipeRegistry.byId(candidate.recipeId)) { "Candidate recipe missing: ${candidate.recipeId}" }
        val material = AuditionPlanDriver.materialize(candidate, recipe,
            TrackAnalysisV3Mapper.fromV3(out.analysis), TrackAnalysisV3Mapper.fromV3(incoming.analysis),
            TrackAnalysisV3Mapper.toSongMap(out.analysis), TrackAnalysisV3Mapper.toSongMap(incoming.analysis),
            out.pcm, incoming.pcm, request.positionMs, stemsExpected = out.stems.isNotEmpty())
        val plan = material.plan
        writeJsonAtomically(File(dir, "geometry.json"), auditionJson.encodeToString(RenderGeometryV1.serializer(), material.geometry))
        val outPath = AuditionPlanDriver.writeSlice(out.pcm, material.geometry.out, File(dir, "out.f32"))
        val inPath = AuditionPlanDriver.writeSlice(incoming.pcm, material.geometry.inbound, File(dir, "in.f32"))
        val stems = listOf(DeckTarget.OUT to out, DeckTarget.IN to incoming).flatMap { (target, deck) ->
            val setup = if (target == DeckTarget.OUT) material.geometry.out else material.geometry.inbound
            val region = if (target == DeckTarget.OUT) material.outRegion else material.inRegion
            deck.stems.map { (kind, audio) ->
                val path = AuditionPlanDriver.writeSlice(audio, setup, File(dir, "$target.$kind.f32"))
                StemRegionRef(target, kind, deck.analysis.trackId, region.startMs, region.endMs, path.path, RATE)
            }
        }
        val compiled = requireOk(RecipeInterpreter.compileFrozen(recipe, plan, material.geometry,
            material.outRegion.copy(pcmPath = outPath.path), material.inRegion.copy(pcmPath = inPath.path),
            stems = stems, useNoStemVariant = stems.isEmpty() &&
                (recipe.requirements.requiredStems.isNotEmpty() || recipe.requirements.minStemCount > 0)), "compileFrozen")
        val script = requireOk(ScriptExecutionGuard.validateFrozen(compiled, plan), "canonical execution guard")
        val contract = auditionJson.encodeToJsonElement(TransitionScriptV1.serializer(), script).jsonObject
        val json = buildJsonObject {
            put("standaloneAudition", true)
            contract.forEach { (key, value) -> if (key != "vc108Rack") put(key, value) }
            script.vc108Rack?.let { put("vc108Rack", hostRack(it)) }
            put("engine", ENGINE_VERSION); put("recipeId", plan.recipeId); put("djLevel", plan.djLevel.name)
            put("stemMode", if (stems.isEmpty()) "dry" else "synthetic-separated")
            put("assetHashes", buildJsonObject { for (file in listOf(outPath, inPath) + stems.map { File(it.pcmPath!!) }) put(file.path, PcmIdentity.file(file)) })
        }
        return HostCandidate(plan, script, json)
    }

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
        val mixWindows = native.windows.filter { it.contextFlag == 0.0 }
        require(mixWindows.first().startFrame == 0L && mixWindows.last().let { it.startFrame + it.frameCount } == pcm.frames.toLong()) {
            "Native probe does not cover the same timeline as the rendered WAV"
        }
        val measured = AcousticMixVerifier.verify(request, plan, AcousticProbeProvider { _, _ -> native })
        val report = measured.copy(repairsApplied = plan.acousticVerification?.repairsApplied.orEmpty(),
            repairPasses = plan.acousticVerification?.repairPasses ?: 0,
            verdict = if (measured.passed && (plan.acousticVerification?.repairPasses ?: 0) > 0) AcousticVerdict.REPAIRED else measured.verdict)
        val windows = mixWindows.filter { it.startFrame * 1000 < plan.overlapDurationMs * RATE }
        val metrics = buildJsonObject {
            put("true_peak_dbtp", mixWindows.maxOf { it.truePeakDbtp })
            put("lufs_dip_db", report.metrics["energyDipLu"])
            put("lufs_spike_db", report.metrics["energySpikeLu"])
            put("vocal_cut_margin_db", -20.0 - report.metrics.getValue("outVocalNearCutDbfs"))
            put("dual_vocal_overlap_ms", report.metrics["dualVocalMs"])
            put("summed_sub_bass_delta_db", report.metrics["subBassDeltaDb"])
            put("deck_sub_bass_peak_dbfs", buildJsonArray {
                add(db(windows.maxOf { it.outgoingSubBassRms })); add(db(windows.maxOf { it.incomingSubBassRms }))
            })
            put("finite_samples", true)
            put("zero_clip", maxSample < 32767.0 / 32768.0)
            put("sample_peak_dbfs", db(maxSample))
            // vc110 hard safety: finite PCM and a true peak at or below -0.95 dBTP.
            put("true_peak_ok", mixWindows.maxOf { it.truePeakDbtp } <= -0.95)
            put("safety_admitted", violations[3].toInt() == 0 &&
                mixWindows.maxOf { it.truePeakDbtp } <= -0.95 && maxSample < 32767.0 / 32768.0 &&
                pcm.left.all { it.isFinite() } && pcm.right.all { it.isFinite() })
            put("exit_gate_violations", violations[3].toInt()); put("wav_frames", pcm.frames)
            put("render_wall_ms", renderMs); put("probe_wall_ms", probeMs)
        }
        return NativeEvidence(report, metrics)
    }

    internal fun acousticScore(planner: AcousticVerificationReport, native: AcousticVerificationReport?): JsonObject = buildJsonObject {
        val unmeasured = native?.unavailableEvidence ?: AcousticGate.entries.toSet()
        val hardDefects = native?.hardDefects.orEmpty()
        put("planner", auditionJson.encodeToJsonElement(AcousticVerificationReport.serializer(), planner))
        put("nativeVerifier", native?.let { auditionJson.encodeToJsonElement(AcousticVerificationReport.serializer(), it) } ?: JsonNull)
        put("gates", buildJsonObject {
            for (gate in AcousticGate.entries) put(gate.name, if (gate in unmeasured) JsonNull else JsonPrimitive(native?.gates?.get(gate) == true))
        })
        // vc110: the verdict is a safety statement, not a gate tally. Missing evidence
        // and advisory gate failures are reported below, never used as a refusal.
        put("verdict", when {
            native == null || native.verdict == AcousticVerdict.NO_PROBE -> "NO_PROBE"
            else -> native.verdict.name
        })
        put("qualityScore", native?.qualityScore ?: planner.qualityScore)
        put("hardDefects", buildJsonArray { hardDefects.sortedBy { it.ordinal }.forEach { add(it.name) } })
        put("admitted", native?.source == AcousticProbeSource.NATIVE_PCM && native.passed)
        put("repairPasses", native?.repairPasses ?: planner.repairPasses)
        put("unavailableEvidence", buildJsonArray { unmeasured.sortedBy { it.ordinal }.forEach { add(it.name) } })
        put("limitations", "Dry vocal guides use calibrated band-filtered PCM. Host measurement does not establish APK/SCNet or device performance.")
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
        require(root.getValue("probeStride").jsonPrimitive.int == AcousticProbeWindow.NATIVE_STRIDE)
        val packed = root.getValue("windows").jsonArray.flatMap { item ->
            val row = item.jsonObject
            val start = row.getValue("startFrame").jsonPrimitive.long
            val frames = row.getValue("frameCount").jsonPrimitive.int
            require(start in -(1L shl 48)..(1L shl 48) && frames in 1..(rate / 10)) { "Invalid native probe window geometry" }
            buildList {
                add(start.toDouble()); add(frames.toDouble())
                fun pair(key: String) {
                    val pair = row.getValue(key).jsonArray
                    require(pair.size == 2) { "Expected OUT/IN native taps for $key" }
                    addAll(pair.map { it.jsonPrimitive.double.also { value -> require(value >= 0) } })
                }
                pair("dryRms"); pair("vocalRms"); pair("subBassRms")
                add(row.getValue("summedSubBassRms").jsonPrimitive.double)
                pair("kickOnsetPeak")
                val lag = row.getValue("kickLagMs")
                add(if (lag == JsonNull) Double.NaN else lag.jsonPrimitive.double)
                add(row.getValue("harmonicRoughness").jsonPrimitive.double)
                add(row.getValue("masterShortTermLufs").jsonPrimitive.double)
                add(row.getValue("masterTruePeakDbtp").jsonPrimitive.double)
                add(row.getValue("contextFlag").jsonPrimitive.double)
            }
        }
        val windows = AcousticProbeWindow.decodeNative(packed.toDoubleArray())
        val output = windows.filter { it.contextFlag in setOf(-1.0, 0.0, 1.0) }
        require(output.isNotEmpty() && output.zipWithNext().all { (left, right) -> left.startFrame + left.frameCount == right.startFrame }) {
            "Invalid or discontinuous native probe"
        }
        val master = output.filter { it.contextFlag == 0.0 }.associateBy { it.startFrame }
        require(windows.filter { it.contextFlag !in setOf(-1.0, 0.0, 1.0) }.all {
            it.contextFlag in setOf(2.0, 3.0, 4.0) && master[it.startFrame]?.frameCount == it.frameCount
        }) {
            "Invalid native probe source control rows"
        }
        return AcousticProbe(rate, windows, AcousticProbeSource.NATIVE_PCM)
    }

    private fun db(amplitude: Double): Double = 20 * log10(amplitude.coerceAtLeast(1e-6))
}
