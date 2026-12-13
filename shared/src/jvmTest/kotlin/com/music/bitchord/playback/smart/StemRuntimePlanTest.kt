package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StemRuntimePlanTest {
    @Test
    fun legacyTwoThreadRequestUsesTheDeviceCeilingUpToFour() {
        assertEquals(4, OrtStemEngine.stemWorkerThreads(requested = 2, processors = 8))
        assertEquals(2, OrtStemEngine.stemWorkerThreads(requested = 2, processors = 2))
        assertEquals(3, OrtStemEngine.stemWorkerThreads(requested = 3, processors = 8))
        assertEquals(4, OrtStemEngine.stemWorkerThreads(requested = 8, processors = 8))
    }

    @Test
    fun syvenuKeepsTheReceptiveFieldAndGrowsTheDynamicChunk() {
        assertEquals(250, VocalPresence.BORDER_FRAMES)
        assertEquals(6_000, VocalPresence.CHUNK_FRAMES)
        val stride = VocalPresence.CHUNK_FRAMES - 2 * VocalPresence.BORDER_FRAMES
        assertTrue(stride > 5_000)
        assertTrue(stride.toDouble() / VocalPresence.CHUNK_FRAMES > 0.9)
    }

    @Test
    fun warmStemSessionsAreTheDefault() {
        assertEquals(false, AutomixV2Stems.releaseSessionsAfterUse)
        assertEquals(90_000L, AutomixV2Stems.sessionIdleMillis)
    }
}
