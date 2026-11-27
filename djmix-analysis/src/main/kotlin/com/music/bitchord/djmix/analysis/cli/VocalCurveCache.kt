package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.analysis.ModelExecutionEvidence
import com.music.bitchord.djmix.analysis.StemSeparatorJvm
import com.music.bitchord.djmix.analysis.VocalExecutionResult
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64

private const val CACHE_SCHEMA = 1

@Serializable
internal data class CachedVocalCurve(
    @Required val cacheSchema: Int = CACHE_SCHEMA,
    val sourcePcmSha256: String,
    val modelSha256: String,
    val modelTag: String,
    val sampleRate: Int,
    val pcmFrames: Int,
    val curveLength: Int,
    val curveFloat32LeBase64: String,
    val provider: String,
    val inputFrames: Int,
    val coveredFrames: Int,
)

/** Disk cache for verified SCNet vocal curves, independent of track IDs and model paths. */
internal object VocalCurveCache {
    fun defaultDir(): File = System.getenv("BITCHORD_ANALYSIS_CACHE_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File("/tmp/opencode/bitchord-analysis-cache")

    fun read(
        cacheDir: File, sourcePcmSha256: String, modelSha256: String, modelPath: String, sampleRate: Int, pcmFrames: Int,
    ): VocalExecutionResult? {
        if (sampleRate < StemSeparatorJvm.VOCAL_FPS || pcmFrames <= 0) return null
        return try {
            val entry = keyFile(cacheDir, sourcePcmSha256, modelSha256, sampleRate, pcmFrames)
            val cached = Json.decodeFromString(CachedVocalCurve.serializer(), entry.readText())
            if (cached.cacheSchema != CACHE_SCHEMA || cached.sourcePcmSha256 != sourcePcmSha256 ||
                cached.modelSha256 != modelSha256 || cached.modelTag != StemSeparatorJvm.VOCAL_MODEL_TAG ||
                cached.sampleRate != sampleRate || cached.pcmFrames != pcmFrames ||
                cached.curveLength != StemSeparatorJvm.vocalFrameCount(pcmFrames, sampleRate)
            ) return null

            val decoded = Base64.getDecoder().decode(cached.curveFloat32LeBase64)
            if (decoded.size.toLong() != cached.curveLength.toLong() * Float.SIZE_BYTES) return null
            val bytes = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN)
            val curve = FloatArray(cached.curveLength) { Float.fromBits(bytes.getInt()) }
            if (!curve.all { it.isFinite() }) return null
            VocalExecutionResult(curve, ModelExecutionEvidence(
                cached.modelTag, modelPath, "${cached.provider} [cached]",
                inputFrames = cached.inputFrames, coveredFrames = cached.coveredFrames,
            ))
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null // Invalid JSON or base64.
        } catch (_: SecurityException) {
            null
        }
    }

    fun write(
        cacheDir: File, sourcePcmSha256: String, modelSha256: String, sampleRate: Int, pcmFrames: Int,
        result: VocalExecutionResult,
    ) {
        val execution = result.execution ?: return
        val curve = result.presence ?: return
        if (execution.modelTag != StemSeparatorJvm.VOCAL_MODEL_TAG ||
            sampleRate < StemSeparatorJvm.VOCAL_FPS || pcmFrames <= 0 ||
            curve.size != StemSeparatorJvm.vocalFrameCount(pcmFrames, sampleRate) || !curve.all { it.isFinite() }
        ) return

        val bytes = ByteBuffer.allocate(curve.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        curve.forEach { bytes.putInt(it.toRawBits()) }
        val cached = CachedVocalCurve(
            sourcePcmSha256 = sourcePcmSha256, modelSha256 = modelSha256, modelTag = execution.modelTag,
            sampleRate = sampleRate, pcmFrames = pcmFrames, curveLength = curve.size,
            curveFloat32LeBase64 = Base64.getEncoder().encodeToString(bytes.array()), provider = execution.backend,
            inputFrames = execution.inputFrames, coveredFrames = execution.coveredFrames,
        )
        val entry = keyFile(cacheDir, sourcePcmSha256, modelSha256, sampleRate, pcmFrames)
        try {
            writeJsonAtomically(entry, Json.encodeToString(CachedVocalCurve.serializer(), cached))
        } catch (failure: IOException) {
            System.err.println("[vocal-cache] Could not write $entry: ${failure.message}")
        } catch (failure: SecurityException) {
            System.err.println("[vocal-cache] Could not write $entry: ${failure.message}")
        }
    }

    private fun keyFile(cacheDir: File, sourcePcmSha256: String, modelSha256: String, sampleRate: Int, pcmFrames: Int): File {
        val key = "$sourcePcmSha256|$modelSha256|$sampleRate|$pcmFrames|vocal-cache-v1"
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return File(cacheDir, "$hash.json")
    }
}
