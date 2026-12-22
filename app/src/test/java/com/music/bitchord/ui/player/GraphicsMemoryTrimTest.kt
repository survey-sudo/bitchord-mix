package com.music.bitchord.ui.player

import org.junit.Test

/**
 * Wave 5 PSS: the reflective graphics trim must never crash its caller —
 * on the host JVM the hidden-API classes are stubs/absent, on device they
 * may be blocked. Either way every level is a quiet no-op here.
 */
class GraphicsMemoryTrimTest {

    @Test
    fun trimIsANoOpThatNeverThrowsOnHost() {
        for (level in listOf(0, 10, 15, 20, 40, 80)) {
            GraphicsMemoryTrim.trim(level)
        }
    }
}
