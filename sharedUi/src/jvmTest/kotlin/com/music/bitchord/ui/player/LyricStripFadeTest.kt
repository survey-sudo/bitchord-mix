package com.music.bitchord.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The lyric strip asks for a frame only while its line is actually fading. */
class LyricStripFadeTest {
    /** How many of the vsyncs over [playing] ask for the strip to be drawn again. */
    private fun redraws(playing: LongRange, alpha: (androidx.compose.runtime.MutableLongState) -> () -> Float): Int {
        val clock = mutableLongStateOf(playing.first)
        val read = alpha(clock)
        val scene = ImageComposeScene(40, 20) {
            Box(Modifier.graphicsLayer { this.alpha = read() }.fillMaxSize().background(Color.White))
        }
        try {
            var nanos = 0L
            repeat(5) { scene.render(nanos); nanos += 8_333_333L }
            return (playing step 8).drop(1).count { at ->
                clock.longValue = at
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                scene.hasInvalidations().also { scene.render(nanos); nanos += 8_333_333L }
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun aLineHoldingStillAsksForNoFrames() {
        // 10s..14s: the fade is the last 700ms.
        val held = 10_000L..13_200L
        val fading = 13_304L..13_992L
        val fixed: (androidx.compose.runtime.MutableLongState) -> () -> Float =
            { clock -> stripLineAlpha(clock, 10_000L, 14_000L).let { state -> { state.value } } }
        // The old way, as the control: the same alpha read straight off the clock.
        val direct: (androidx.compose.runtime.MutableLongState) -> () -> Float =
            { clock -> { 0.78f * ((14_000L - clock.longValue) / 700f).coerceIn(0f, 1f) } }
        assertEquals(0, redraws(held, fixed))
        assertTrue(redraws(held, direct) > 300, "the control should redraw every frame")
        assertTrue(redraws(fading, fixed) > 80, "the fade itself still runs at the display's rate")
    }

    @Test
    fun aTrackChangeSnapsInsteadOfSlidingTheOldLineOverTheNewOne() {
        assertTrue(lyricStripSnapTransition("track-a", "track-b", reduceAnimation = false))
        assertTrue(lyricStripSnapTransition("track-a", "track-a", reduceAnimation = true))
        assertTrue(!lyricStripSnapTransition("track-a", "track-a", reduceAnimation = false))
    }

    @Test
    fun theFadeIsTheOneItWas() {
        val clock = mutableLongStateOf(0L)
        val alpha = stripLineAlpha(clock, 10_000L, 14_000L)
        for (at in 9_000L..15_000L step 7) {
            clock.longValue = at
            assertEquals(0.78f * ((14_000L - at).toFloat() / 700f).coerceIn(0f, 1f), alpha.value)
        }
    }
}
