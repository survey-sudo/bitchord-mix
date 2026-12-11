package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.loopmix.LoopRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** An exact cache query carries the producing asset across the overlap slice. */
class StemReadinessTest {
    @Test fun slicingToTheExactWindowKeepsTheDecodedAssetVersion() {
        val decoded = LoopRegion(FloatArray(4800), FloatArray(4800), 12.0, assetVersion = "rendition@revision-2")
        val window = StemWindowPlanner.sliceLoopRegion(decoded, 800, 13.0, 17.0)
        assertNotNull(window)
        assertEquals(decoded.assetVersion, window!!.assetVersion)
        assertEquals(13.0, window.start, 1e-9)
        assertEquals(3200, window.left.size)
    }
}
