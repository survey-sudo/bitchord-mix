package com.music.bitchord.playback.smart

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Test

@Suppress("DEPRECATION")
class MemoryTrimPolicyTest {
    @Test
    fun onlyAHiddenUiIsNotMemoryPressure() {
        // level to (cancels stem preparation, trims UI caches)
        val expected = mapOf(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE to (false to false),
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW to (true to true),
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL to (true to true),
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN to (false to true),
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND to (true to true),
            ComponentCallbacks2.TRIM_MEMORY_MODERATE to (true to true),
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE to (true to true),
        )
        assertEquals(listOf(5, 10, 15, 20, 40, 60, 80), expected.keys.toList())
        for ((level, want) in expected) {
            assertEquals("level $level", want,
                MemoryTrimPolicy.isMemoryPressure(level) to MemoryTrimPolicy.shouldTrimUiCaches(level))
        }
    }
}
