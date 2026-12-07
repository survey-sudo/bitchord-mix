package com.music.bitchord.playback.smart

import com.music.bitchord.playback.loopmix.LoopRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StemPrefetchTest {
    @Test fun disabledUserSettingOrKillSwitchNeverStartsBackgroundWork() {
        for ((userEnabled, killed) in listOf(false to false, true to true, false to true)) {
            prefetchStemWindows(
                windows = listOf(0.0 to 24.0), enabled = { userEnabled && !killed }, shouldAbort = { false },
                decode = { _, _ -> error("Disabled stems must not decode") },
                cached = { error("Disabled stems must not load") },
                separate = { error("Disabled stems must not separate") },
                onResult = { _, _, _ -> error("Disabled stems must not publish") },
            )
        }
    }

    @Test fun disablingAfterDecodePreventsInferenceAndPublication() {
        var enabled = true
        prefetchStemWindows(
            windows = listOf(0.0 to 24.0), enabled = { enabled }, shouldAbort = { false },
            decode = { _, _ -> enabled = false; LoopRegion(FloatArray(10), FloatArray(10), 0.0) },
            cached = { error("Disabled during decode") }, separate = { error("Disabled during decode") },
            onResult = { _, _, _ -> error("Disabled during decode") },
        )
    }

    @Test fun cachedWindowsSkipInferenceAndCancelledWorkStopsBeforeTheNextWindow() {
        var cancelled = false
        val statuses = mutableListOf<String>()
        prefetchStemWindows(
            windows = listOf(0.0 to 24.0, 12.0 to 36.0), enabled = { true }, shouldAbort = { cancelled },
            decode = { start, _ -> LoopRegion(FloatArray(10), FloatArray(10), start) },
            cached = { pcm -> StemSet(10, 10, pcm.start, emptyMap(), emptyMap(), 4, .9f) },
            separate = { error("Cache hit must not separate") },
            onResult = { _, status, _ -> statuses += status; cancelled = true },
        )
        assertEquals(listOf("cached"), statuses)
    }

    @Test fun headAndTailCoverageIsBoundedAndOverlapsWithoutGaps() {
        val saved = AutomixV2Stems.maxRegionSeconds
        try {
            AutomixV2Stems.maxRegionSeconds = 48.0
            val tail = stemPrefetchWindows(200.0, 198.0, outgoing = true)
            val head = stemPrefetchWindows(200.0, 198.0, outgoing = false)
            assertEquals(110.0, tail.first().first, 1e-6)
            assertEquals(198.0, tail.last().second, 1e-6)
            assertEquals(0.0, head.first().first, 1e-6)
            assertEquals(90.0, head.last().second, 1e-6)
            for (windows in listOf(tail, head)) {
                assertTrue(windows.all { (from, to) -> to > from && to - from <= 48.000001 })
                assertTrue(windows.zipWithNext().all { (a, b) -> a.second - b.first >= 28.0 - 1e-6 })
                // A full 24 s overlap plus its 4 s vocal release must fit across chunk boundaries.
                var from = windows.first().first
                while (from + 28.0 <= windows.last().second) {
                    assertTrue(windows.any { (a, b) -> a <= from + 1e-6 && b >= from + 28.0 - 1e-6 })
                    from += .25
                }
            }
            assertEquals(27.0, stemPrefetchWindows(60.0, null, false).last().second, 1e-6)
        } finally { AutomixV2Stems.maxRegionSeconds = saved }
    }
}
