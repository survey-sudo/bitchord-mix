package com.music.bitchord.playback.smart

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StemModelStoreTurboTest {

    @Test
    fun pinnedTiersAreVocalsThenScnetAndUnpinnedDynInt8IsNotSelectable() {
        assertEquals(
            listOf("VOCALS_UMXHQ", "QUALITY_SCNET"),
            StemModelTier.entries.map { it.name },
        )
        assertTrue(StemModels.candidates.all { it.isPinned() })
        assertEquals(listOf("scnet-musdb18-int8w", "umxhq-vocals-int8"), StemModels.candidates.map { it.id })
        assertTrue(StemModels.SCNET_DYN_INT8.files.all { it.sha256.isEmpty() })
        assertTrue(!StemModels.SCNET_DYN_INT8.isPinned())

        val dir = File.createTempFile("stems", "").apply {
            delete()
            mkdirs()
        }
        try {
            val store = StemModelStore(directory = { dir })
            assertNull(store.resolveTier(StemModelTier.VOCALS_UMXHQ))
            assertNull(store.resolveTier(StemModelTier.QUALITY_SCNET))
            assertNull(store.resolve(StemModels.SCNET_DYN_INT8))
            val empty = store.resolveTwoStage()
            assertNull(empty.stageA)
            assertNull(empty.stageB)

            val vocalFile = File(dir, "vocals_umxhq_int8.onnx")
            vocalFile.writeBytes(byteArrayOf(7, 7, 7, 7))
            val vocalHash = StemModelStore.sha256Hex(vocalFile)!!
            val vocals = StemModels.VOCALS_UMXHQ.withVerification(vocalHash, vocalFile.length())
            val vocalHit = store.resolveTier(StemModelTier.VOCALS_UMXHQ, vocals = vocals)
            assertEquals("umxhq-vocals-int8", vocalHit?.first?.id)
            assertEquals(vocalFile.absolutePath, vocalHit?.second?.single()?.absolutePath)

            val scnet = File(dir, "scnet.int8.onnx")
            scnet.writeBytes(byteArrayOf(1, 2, 3, 4))
            val scnetHash = StemModelStore.sha256Hex(scnet)!!
            val quality = StemModels.SCNET_INT8.withVerification(scnetHash, scnet.length())
            val both = store.resolveTwoStage(stageA = vocals, stageB = quality)
            assertEquals("umxhq-vocals-int8", both.stageA?.first?.id)
            assertEquals("scnet-musdb18-int8w", both.stageB?.first?.id)
            assertEquals("scnet-musdb18-int8w", store.firstReady(listOf(quality, vocals))?.first?.id)

            val dyn = File(dir, "scnet_dyn_int8.onnx")
            dyn.writeBytes(byteArrayOf(5, 5, 5, 5))
            assertNull(store.resolve(StemModels.SCNET_DYN_INT8))
            assertNull(store.firstReady(listOf(StemModels.SCNET_DYN_INT8, StemModels.UMXHQ4_INT8)))
        } finally {
            dir.deleteRecursively()
        }
    }
}
