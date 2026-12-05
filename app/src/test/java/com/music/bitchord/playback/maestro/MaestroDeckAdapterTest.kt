package com.music.bitchord.playback.maestro

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaestroDeckAdapterTest {
    private val clock = MaestroOutputClock()
    private val deck = MaestroDeckAdapter(4, 16, clock)

    @Test
    fun backpressureAdvancesOnlyAcceptedFramesAndWrapsWithoutReordering() {
        deck.play()
        val source = stereo(1f, 2f, 3f, 4f, 5f, 6f)
        assertFalse(deck.handleBuffer(source, 100_000, deck.generation))
        assertEquals(4 * MAESTRO_FRAME_BYTES, source.position())
        assertFalse(deck.handleBuffer(source, 100_000, deck.generation))
        assertEquals(4 * MAESTRO_FRAME_BYTES, source.position())

        assertArrayEquals(floatArrayOf(1f, -1f, 2f, -2f, 3f, -3f), render(0, 3), 0f)
        assertTrue(deck.handleBuffer(source, 100_000, deck.generation))
        assertEquals(source.limit(), source.position())
        assertArrayEquals(floatArrayOf(4f, -4f, 5f, -5f, 6f, -6f, 0f, 0f), render(3, 4), 0f)

        clock.recordWrite(7)
        clock.updatePlaybackHead(5)
        assertEquals(100_104L, deck.getCurrentPositionUs())
        clock.updatePlaybackHead(7)
        assertEquals(100_125L, deck.getCurrentPositionUs())
    }

    @Test
    fun flushDiscardsQueuedAndStalePcmWithoutOverwritingInFlightSlots() {
        deck.play()
        val oldGeneration = deck.generation
        val stale = stereo(1f, 2f, 3f, 4f, 5f)
        assertFalse(deck.handleBuffer(stale, 10_000, oldGeneration))
        assertArrayEquals(floatArrayOf(1f, -1f), render(0, 1), 0f)
        clock.recordWrite(1)

        val currentGeneration = deck.flush(50_000)
        assertEquals(oldGeneration + 1, currentGeneration)
        assertFalse(deck.hasPendingData())
        assertTrue(deck.handleBuffer(stale, 10_000, oldGeneration))
        assertEquals(stale.limit(), stale.position())

        val current = stereo(6f, 7f)
        assertFalse(deck.handleBuffer(current, 50_000, currentGeneration))
        assertEquals(MAESTRO_FRAME_BYTES, current.position())
        assertArrayEquals(floatArrayOf(6f, -6f), render(1, 1), 0f)
        assertTrue(deck.handleBuffer(current, 50_000, currentGeneration))
        assertArrayEquals(floatArrayOf(7f, -7f), render(2, 1), 0f)

        clock.recordWrite(2)
        clock.updatePlaybackHead(1)
        assertEquals(50_000L, deck.getCurrentPositionUs())
        clock.updatePlaybackHead(3)
        assertEquals(50_042L, deck.getCurrentPositionUs())
    }

    @Test
    fun pauseStarvationAndEosFollowHeardFramesAndUseEffectiveSpeed() {
        deck.play()
        deck.setPlaybackParameters(1.5f, 1.1f)
        assertTrue(deck.handleBuffer(stereo(1f, 2f, 3f), 10_000, deck.generation))
        render(0, 2)
        deck.pause()
        assertArrayEquals(FloatArray(4), render(2, 2), 0f)
        deck.play()
        deck.playToEndOfStream()
        assertArrayEquals(floatArrayOf(3f, -3f, 0f, 0f), render(4, 2), 0f)

        assertEquals(MaestroDeckAdapter.POSITION_NOT_SET, deck.getCurrentPositionUs())
        clock.recordWrite(6)
        clock.updatePlaybackHead(1)
        assertEquals(10_031L, deck.getCurrentPositionUs())
        clock.updatePlaybackHead(4)
        assertEquals(10_063L, deck.getCurrentPositionUs())
        assertTrue(deck.hasPendingData())
        assertFalse(deck.isEnded())
        clock.updatePlaybackHead(5)
        assertTrue(deck.isEnded())
        assertFalse(deck.hasPendingData())
        assertEquals(10_094L, deck.getCurrentPositionUs())
        clock.updatePlaybackHead(6)
        assertEquals(10_094L, deck.getCurrentPositionUs())
        deck.flush()
        assertFalse(deck.isEnded())
        deck.playToEndOfStream()
        assertTrue(deck.isEnded())
    }

    private fun render(frame: Long, count: Int): FloatArray =
        FloatArray(count * 2).also { deck.render(frame, it, count) }
}

internal fun stereo(vararg left: Float): ByteBuffer =
    ByteBuffer.allocate(left.size * MAESTRO_FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
        for (sample in left) {
            putFloat(sample)
            putFloat(-sample)
        }
        flip()
    }
