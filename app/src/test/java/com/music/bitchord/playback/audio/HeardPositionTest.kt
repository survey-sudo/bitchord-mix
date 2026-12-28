package com.music.bitchord.playback.audio

import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.TransitionFilterProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Two players can only be compared on a clock that keeps moving between the player's own passes. */
@androidx.annotation.OptIn(UnstableApi::class)
class HeardPositionTest {
    @Test
    fun aReadingMovesOnWithTheSongAndExpires() {
        val reading = HeardPosition(positionUs = 60_000_000L, atNanos = 1_000_000_000L)
        assertEquals(60_000.0, reading.msAt(1_000_000_000L, 1f)!!, 0.001)
        // A quarter of a second later, with no new pass: the M6 case.
        assertEquals(60_250.0, reading.msAt(1_250_000_000L, 1f)!!, 0.001)
        assertEquals(60_375.0, reading.msAt(1_250_000_000L, 1.5f)!!, 0.001)
        assertNull(reading.msAt(4_100_000_000L, 1f))
        // An instant before the reading carries backwards along the same line, and expires too.
        assertEquals(59_750.0, reading.msAt(750_000_000L, 1f)!!, 0.001)
        assertEquals(59_625.0, reading.msAt(750_000_000L, 1.5f)!!, 0.001)
        assertNull(reading.msAt(-2_100_000_000L, 1f))
    }

    @Test
    fun theSinkPublishesTheSongsOwnPositionAndForgetsItOnAFlush() {
        val filter = TransitionFilterProcessor()
        val sink = PrecisionAudioSink(
            delegate = PrecisionAudioSinkTest.FakeAudioSink(),
            dspChain = DspChain(SpatialAudioProcessor(), EqualizerProcessor(), filter),
            enableFloatOutput = false,
        )
        assertNull(filter.heard)
        sink.setOutputStreamOffsetUs(-20_000_000L) // the fake stands at 0 in player time: 20 s into the song
        sink.getCurrentPositionUs(false)
        assertEquals(20_000.0, filter.heard!!.msAt(System.nanoTime(), 1f)!!, 1_000.0)
        sink.flush()
        assertNull(filter.heard)
    }
}
