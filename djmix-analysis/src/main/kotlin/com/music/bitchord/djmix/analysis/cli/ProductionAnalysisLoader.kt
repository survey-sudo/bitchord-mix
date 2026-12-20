package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.analysis.AnalysisPipeline
import com.music.bitchord.djmix.analysis.BeatTracker
import com.music.bitchord.djmix.analysis.ModelExecutionEvidence
import com.music.bitchord.djmix.analysis.NoOpThermalPolicy
import com.music.bitchord.djmix.analysis.StemSeparatorJvm
import com.music.bitchord.djmix.analysis.VocalPresence
import com.music.bitchord.djmix.analysis.asBackend
import com.music.bitchord.playback.smart.SectionModel
import com.music.bitchord.playback.smart.StemModels
import java.io.File

/** The exporter's verified production models, retaining complete evidence for fresh geometry. */
object ProductionAnalysisLoader {
    internal const val SYVENU_FALLBACK_TAG = "syvenu-fallback"

    fun analyze(
        audio: WavReader.Stereo, trackId: String, modelDirectory: File, scnetModel: File? = null,
        cacheDir: File? = VocalCurveCache.defaultDir(), useCache: Boolean = true,
    ): AnalysisPipeline.ProductionAnalysis {
        val beatModel = verifiedModel(modelDirectory, "nirovi_int8.ort", 7_948_784L,
            "7454d98ab6a88c0b7fe5e91c556b4766ebfabfe3d31ebd61187a033fed489387")
        val sectionFile = verifiedModel(modelDirectory, SectionModel.MODEL_ASSET, 3_357_712L,
            "4012ef53cfbd1815f32805cb061c38c234d91cea7466aca5fdf98f8163bc799f")
        val fallbackModel by lazy {
            verifiedModel(modelDirectory, "syvenu.ort", 2_349_304L,
                "1866a5955ed6b0e80f807cb49f56af530121064b8ea5322026566126eb3cd4f3")
        }
        val scnetPin = StemModels.SCNET_INT8.files.single()
        val stemFile = (scnetModel ?: File(modelDirectory, scnetPin.fileName)).absoluteFile
        val contentHash = PcmIdentity.stereo(audio)
        val activeCache = cacheDir.takeIf { useCache }
        val beatBackend = BeatTracker(modelPath = { beatModel.file.absolutePath }).asBackend()
        val vocalBackend = VocalPresence(modelPath = { fallbackModel.file.absolutePath }).asBackend()
        val sectionModel = SectionModel(modelPath = { sectionFile.file.absolutePath })
        try {
            val result = AnalysisPipeline.analyzeProduction(
                trackId = trackId, pcm = audio.mono(), sampleRate = audio.sampleRate,
                durationSeconds = audio.frames.toDouble() / audio.sampleRate,
                beatBackend = beatBackend, vocalBackend = vocalBackend, thermalPolicy = NoOpThermalPolicy,
                modelVersions = mapOf("beat" to "${beatModel.file.name}:sha256=${beatModel.sha256}",
                    "sections" to "${sectionFile.file.name}:sha256=${sectionFile.sha256}",
                    "structure" to "playback-StructureV2"),
                sectionModel = sectionModel,
                contentHash = contentHash,
                stemVocal = {
                    if (!stemFile.isFile) null else try {
                        val model = verifiedModel(stemFile, scnetPin.bytes, scnetPin.sha256)
                        val cached = activeCache?.let {
                            VocalCurveCache.read(it, contentHash, model.sha256, model.file.absolutePath, audio.sampleRate, audio.frames)
                        }
                        val stem = if (cached != null) {
                            System.err.println("[vocal-cache] HIT $trackId (${contentHash.take(12)})")
                            cached
                        } else {
                            if (activeCache != null) System.err.println("[vocal-cache] MISS $trackId (${contentHash.take(12)})")
                            StemSeparatorJvm(model.file).use { it.measureVocalPresence(audio) }
                        }
                        val attested = stem.copy(execution = checkNotNull(bindVerifiedModel(stem.execution, model, StemSeparatorJvm.VOCAL_MODEL_TAG)) {
                            "SCNet execution could not be attested"
                        })
                        if (cached == null && activeCache != null) {
                            VocalCurveCache.write(activeCache, contentHash, model.sha256, audio.sampleRate, audio.frames, attested)
                        }
                        attested
                    } catch (failure: Exception) {
                        System.err.println("SCNet vocal curve unavailable for $trackId; trying Syvenu fallback: ${failure.message}")
                        null
                    }
                },
            )
            val usedScnet = result.execution?.vocal?.modelTag == StemSeparatorJvm.VOCAL_MODEL_TAG
            val vocalTag = if (usedScnet) StemSeparatorJvm.VOCAL_MODEL_TAG else SYVENU_FALLBACK_TAG
            val vocalSha256 = if (usedScnet) scnetPin.sha256 else fallbackModel.sha256
            val vocalSource = if (usedScnet) "Stereo vocal stem RMS, 50 fps, clipped -50 to -10 dBFS; not a probability"
                else "Syvenu fallback; not validated as vocal evidence"
            return result.copy(
                exported = result.exported.copy(modelVersions = result.exported.modelVersions + mapOf(
                    "vocal" to "$vocalTag:sha256=$vocalSha256", "vocalCurveSource" to vocalSource,
                )),
                execution = result.execution?.let {
                    val vocal = if (usedScnet) it.vocal else
                        bindVerifiedModel(it.vocal, fallbackModel, "syvenu")?.copy(modelTag = SYVENU_FALLBACK_TAG)
                    it.copy(beat = bindVerifiedModel(it.beat, beatModel, "nirovi"), vocal = vocal)
                },
            )
        } finally {
            beatBackend.release()
            vocalBackend.release()
            sectionModel.release()
        }
    }

    private data class VerifiedModel(val file: File, val sha256: String, val bytes: Long)

    private fun verifiedModel(directory: File, name: String, bytes: Long, sha256: String): VerifiedModel =
        verifiedModel(File(directory, name).absoluteFile, bytes, sha256)

    private fun verifiedModel(file: File, bytes: Long, sha256: String): VerifiedModel {
        require(file.isFile && file.length() == bytes) { "Missing or mismatched production model: ${file.name}" }
        val actualSha256 = PcmIdentity.file(file)
        require(actualSha256 == sha256) { "Missing or mismatched production model: ${file.name}" }
        return VerifiedModel(file, actualSha256, bytes)
    }

    private fun bindVerifiedModel(execution: ModelExecutionEvidence?, model: VerifiedModel, tag: String): ModelExecutionEvidence? {
        if (execution == null || execution.modelTag != tag || execution.modelPath != model.file.absolutePath) return null
        // The witness names the session's file, not a default tag. A changed/missing file cannot attest this export.
        val unchanged = runCatching {
            model.file.isFile && model.file.length() == model.bytes && PcmIdentity.file(model.file) == model.sha256
        }.getOrDefault(false)
        return execution.copy(modelSha256 = model.sha256).takeIf { unchanged }
    }
}
