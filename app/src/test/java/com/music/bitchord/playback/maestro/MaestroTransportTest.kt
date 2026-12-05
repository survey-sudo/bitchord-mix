package com.music.bitchord.playback.maestro

import com.music.bitchord.djmix.core.console.ConsoleGainEvent
import com.music.bitchord.djmix.core.console.ConsoleGainLane
import com.music.bitchord.djmix.core.console.MaestroConsoleCore
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MaestroTransportTest {
    @Test
    fun automationSealsBlocksAndKeepsSameFrameEventsInOrderAcrossWraparound() {
        val queue = MaestroAutomationQueue(2)
        val first = event(4)
        val second = event(4)
        assertEquals(MaestroScheduleResult.QUEUED, queue.schedule(first))
        assertEquals(MaestroScheduleResult.QUEUED, queue.schedule(second))
        assertEquals(MaestroScheduleResult.FULL, queue.schedule(event(6)))
        assertTrue(queue.claimBlock(5))
        assertEquals(5L, queue.firstUncommittedOutputFrame)
        assertEquals(MaestroScheduleResult.LATE, queue.schedule(event(4)))
        assertSame(first, queue.peek())
        queue.removeFirst()
        val next = event(7)
        assertEquals(MaestroScheduleResult.QUEUED, queue.schedule(next))
        assertEquals(MaestroScheduleResult.OUT_OF_ORDER, queue.schedule(event(6)))
        assertSame(second, queue.peek())
        queue.removeFirst()
        assertNull(queue.peek())
        assertTrue(queue.claimBlock(8))
        assertSame(next, queue.peek())
        queue.removeFirst()
        for (frame in 8L..65_544L) {
            val wrapped = event(frame)
            assertEquals(MaestroScheduleResult.QUEUED, queue.schedule(wrapped))
            assertTrue(queue.claimBlock(frame + 1))
            assertSame(wrapped, queue.peek())
            queue.removeFirst()
            assertNull(queue.peek())
        }
    }

    @Test
    fun clockExtendsUnsignedHeadAndIgnoresOutOfRangeReadings() {
        val clock = MaestroOutputClock()
        repeat(2) {
            clock.recordWrite(Int.MAX_VALUE)
            clock.updatePlaybackHead(clock.submittedFrames.toInt())
        }
        assertEquals(0xffff_fffeL, clock.heardFrames)
        clock.recordWrite(5)
        clock.updatePlaybackHead(-1)
        assertEquals(0xffff_ffffL, clock.heardFrames)
        clock.updatePlaybackHead(2)
        assertEquals(0x1_0000_0002L, clock.heardFrames)
        clock.updatePlaybackHead(1)
        clock.updatePlaybackHead(4)
        assertEquals(0x1_0000_0002L, clock.heardFrames)
        clock.updatePlaybackHead(3)
        assertEquals(clock.submittedFrames, clock.heardFrames)
    }

    @Test
    fun singleOutputSurvivesShortWritesAndTracksPerDeckEosThroughLookahead() {
        val clock = MaestroOutputClock()
        val queue = MaestroAutomationQueue(4)
        val core = MaestroConsoleCore()
        val pump = MaestroRenderPump(core, clock, queue, trackBufferFrames = 8, blockFrames = 64, deckCapacityFrames = 4)
        val track = ShortWrites()
        val deckA = pump.deckA
        val deckB = pump.deckB
        deckA.play()
        deckB.play()
        assertTrue(deckA.handleBuffer(stereo(0.1f, 0.2f), 10_000, deckA.generation))
        deckA.playToEndOfStream()
        assertTrue(deckB.handleBuffer(stereo(0.3f, 0.4f, 0.5f), 20_000, deckB.generation))
        deckB.playToEndOfStream()
        assertEquals(MaestroScheduleResult.QUEUED, queue.schedule(event(0)))

        assertTrue(pump.step(track))
        assertTrue(pump.step(track))
        assertEquals(0L, clock.submittedFrames)
        assertFalse(pump.step(track))
        assertEquals(192L, queue.firstUncommittedOutputFrame)
        assertFalse(deckA.isEnded())
        assertFalse(deckB.isEnded())
        assertEquals(MaestroDeckAdapter.POSITION_NOT_SET, deckA.getCurrentPositionUs())
        assertTrue(pump.step(track))
        assertEquals(2L, clock.submittedFrames)
        assertEquals(0L, clock.heardFrames)
        assertEquals(listOf(0.1f, -0.1f, 0.4f, -0.4f), track.samples)

        track.head = 2
        assertTrue(pump.step(track))
        assertEquals(10_042L, deckA.getCurrentPositionUs())
        assertEquals(20_042L, deckB.getCurrentPositionUs())
        assertTrue(deckA.isEnded())
        assertFalse(deckB.isEnded())
        assertEquals(listOf(0.5f, -0.5f, 0f, 0f), track.samples.drop(4))

        val generationB = deckB.generation
        deckA.flush(50_000)
        track.head = 3
        pump.step(track)
        assertEquals(generationB, deckB.generation)
        assertEquals(50_000L, deckA.getCurrentPositionUs())
        assertEquals(20_063L, deckB.getCurrentPositionUs())
        assertTrue(deckB.isEnded())
        assertFalse(deckA.isEnded())

        repeat(12) { pump.step(track) }
        assertEquals(11L, clock.submittedFrames)
        assertFalse(pump.step(track))
    }

    private fun event(frame: Long) = ConsoleGainEvent(frame, ConsoleGainLane.CROSSFADE, 1f, 1)

    private class ShortWrites : MaestroPcmOutput {
        val samples = mutableListOf<Float>()
        var head = 0
        private var ready = false

        override fun playbackHead(): Int = head

        override fun write(pcm: ByteBuffer, bytes: Int): Int {
            if (!ready) {
                ready = true
                return 0
            }
            val count = minOf(bytes, MAESTRO_FRAME_BYTES * 2)
            repeat(count / Float.SIZE_BYTES) { samples.add(pcm.float) }
            return count
        }
    }
}
