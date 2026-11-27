package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.analysis.ModelExecutionEvidence
import com.music.bitchord.djmix.analysis.StemSeparatorJvm
import com.music.bitchord.djmix.analysis.VocalExecutionResult
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VocalCurveCacheTest {
    @get:Rule val temp = TemporaryFolder()

    private val pcmHash = "a".repeat(64)
    private val modelHash = "b".repeat(64)
    private val rate = 48_000
    private val frames = 3_840
    private val curve = floatArrayOf(0f, -0f, Float.MIN_VALUE, Float.fromBits(0x3f7fffff))
    private val evidence = ModelExecutionEvidence(StemSeparatorJvm.VOCAL_MODEL_TAG, "original.onnx", "CPU", 4, 4)

    @Test fun roundTripsRawFloatBitsAndReturnsCachedEvidence() {
        write()
        val entry = temp.root.listFiles()!!.single()
        assertEquals("370d610472b97f53706dd9bb9d097cbdfccaedfd8d6b4d27f8c48996eb70fd74.json",
            entry.name)
        val cached = Json.decodeFromString(CachedVocalCurve.serializer(), entry.readText())
        assertEquals("AAAAAAAAAIABAAAA//9/Pw==", cached.curveFloat32LeBase64)
        val hit = assertNotNull(read())
        assertEquals(curve.map { it.toRawBits() }, assertNotNull(hit.presence).map { it.toRawBits() })
        assertEquals(evidence.copy(modelPath = "verified.onnx", backend = "CPU [cached]"), hit.execution)
    }

    @Test fun differentPcmOrModelHashMisses() {
        write()
        assertNull(read(pcmHash = "c".repeat(64)))
        assertNull(read(modelHash = "d".repeat(64)))
    }

    @Test fun corruptJsonMissesAndCanBeReplaced() {
        write()
        temp.root.listFiles()!!.single().writeText("{broken")
        assertNull(read())
        write()
        assertNotNull(read())
    }

    @Test fun syvenuFallbackDoesNotCreateAnScnetEntry() {
        write(evidence.copy(modelTag = ProductionAnalysisLoader.SYVENU_FALLBACK_TAG))
        assertNull(read())
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    private fun write(execution: ModelExecutionEvidence = evidence) = VocalCurveCache.write(
        temp.root, pcmHash, modelHash, rate, frames, VocalExecutionResult(curve, execution),
    )

    private fun read(pcmHash: String = this.pcmHash, modelHash: String = this.modelHash) = VocalCurveCache.read(
        temp.root, pcmHash, modelHash, "verified.onnx", rate, frames,
    )
}
