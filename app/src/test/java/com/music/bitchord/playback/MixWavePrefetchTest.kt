package com.music.bitchord.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixWavePrefetchTest {

    @Test
    fun `no waveform is decoded while no mix surface is open`() {
        assertFalse(shouldPrefetchMixWaves(viewOpen = false))
    }

    @Test
    fun `open mix view requests waveforms`() {
        assertTrue(shouldPrefetchMixWaves(viewOpen = true))
    }
}
