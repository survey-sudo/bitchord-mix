package com.music.bitchord.playback.smart

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StemModelStoreTurboTest {

    @Test
    fun turboSlotResolvesWhenPinnedAndFallsBackToScnetWhenMissing() {
        val dir = File.createTempFile("stems", "").apply {
            delete()
            mkdirs()
        }
        try {
            val store = StemModelStore(directory = { dir })
            assertNull(store.resolveTier(StemModelTier.TURBO_LIGHT))
            assertNull(store.resolveTier(StemModelTier.QUALITY_SCNET))

            val scnet = File(dir, "scnet.int8.onnx")
            scnet.writeBytes(byteArrayOf(1, 2, 3, 4))
            val scnetHash = StemModelStore.sha256Hex(scnet)!!
            val quality = StemModels.SCNET_INT8.withVerification(scnetHash, scnet.length())
            val qualityHit = store.resolveTier(StemModelTier.QUALITY_SCNET, quality = quality)
            assertEquals("scnet-musdb18-int8w", qualityHit?.first?.id)
            assertEquals(scnet.absolutePath, qualityHit?.second?.single()?.absolutePath)

            val missingTurbo = store.resolveTier(
                StemModelTier.TURBO_LIGHT,
                turbo = StemModels.TURBO_LIGHT.withVerification("deadbeef", 4L),
                quality = quality,
            )
            assertEquals("scnet-musdb18-int8w", missingTurbo?.first?.id)

            val turboFile = File(dir, "turbo_stem.int8.onnx")
            turboFile.writeBytes(byteArrayOf(9, 9, 9))
            val turboHash = StemModelStore.sha256Hex(turboFile)!!
            val turbo = StemModels.TURBO_LIGHT.withVerification(turboHash, turboFile.length())
            val turboHit = store.resolveTier(StemModelTier.TURBO_LIGHT, turbo = turbo, quality = quality)
            assertEquals("turbo-stem-4", turboHit?.first?.id)
            assertTrue(turboHit?.second?.single()?.name == "turbo_stem.int8.onnx")

            val wrong = store.resolveTier(
                StemModelTier.TURBO_LIGHT,
                turbo = StemModels.TURBO_LIGHT.withVerification("00".repeat(32), turboFile.length()),
                quality = quality,
            )
            assertEquals("scnet-musdb18-int8w", wrong?.first?.id)
        } finally {
            dir.deleteRecursively()
        }
    }
}
