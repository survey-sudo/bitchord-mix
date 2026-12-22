package com.music.bitchord.playback.smart

import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Wave 5 PSS: on the host JVM there is no `bitchord_analysis` library, so
 * both entry points must degrade to a safe `false` (nothing reclaimed)
 * instead of throwing UnsatisfiedLinkError into the idle reap.
 */
class NativeMemoryTrimTest {

    @Test
    fun purgeIsSafeNoOpOnHost() {
        assertFalse(NativeMemoryTrim.purgeNativeHeap())
    }

    @Test
    fun dropFilePageCacheIsSafeNoOpOnHost() {
        assertFalse(NativeMemoryTrim.dropFilePageCache("/nonexistent/tape.bin"))
        assertFalse(NativeMemoryTrim.dropFilePageCache(""))
    }
}
