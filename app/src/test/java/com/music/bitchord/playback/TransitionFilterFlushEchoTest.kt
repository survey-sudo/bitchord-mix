package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.smart.DjEffect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 #2 + P1 #7 processor proofs: seek flush must not replay pre-seek plate
 * audio, and an arm immediately followed by release must drain instead of
 * holding the DSP limiter with a silent ring.
 */
class TransitionFilterFlushEchoTest {

    private fun flush(processor: TransitionFilterProcessor) {
        val onFlush = TransitionFilterProcessor::class.java.getDeclaredMethod("onFlush")
        onFlush.isAccessible = true
        onFlush.invoke(processor)
    }

    private fun block(frames: Int): AudioBlock {
        val b = AudioBlock(channelCount = 2, capacityFrames = frames.coerceAtLeast(1))
        b.reset(frames)
        return b
    }

    @Test
    fun seekFlushClearsPlateHistorySoSilenceStaysSilent() {
        val processor = TransitionFilterProcessor()
        processor.configure(48_000, 2)
        processor.setColour(DjEffect.REVERB, 1f, 0.5f, 0f)
        // Fill the plate with an impulse, then let its tail ring.
        val impulse = block(4_800)
        impulse.samples[0] = 1f
        impulse.samples[1] = 1f
        processor.process(impulse)
        val tailOut = block(4_800)
        processor.process(tailOut)
        assertTrue("plate tail must be ringing", tailOut.samples.any { it != 0f })

        flush(processor)

        val afterFlush = block(4_800)
        processor.process(afterFlush)
        assertTrue(
            "no pre-seek plate replay after flush",
            afterFlush.samples.all { it == 0f },
        )
    }

    @Test
    fun armFollowedByImmediateReleaseDrainsInsteadOfHoldingLimiter() {
        val processor = TransitionFilterProcessor()
        processor.configure(48_000, 2)
        // Neutral arm as at arrival completion, released before any block.
        processor.setEcho(0.25f, 0f, 1f)
        assertTrue(processor.isEchoing)
        processor.releaseEcho()

        processor.process(block(4_800))
        assertFalse("released arm must auto-park", processor.isEchoing)
    }

    @Test
    fun plainArmWithoutReleaseStaysEngaged() {
        val processor = TransitionFilterProcessor()
        processor.configure(48_000, 2)
        processor.setEcho(0.25f, 0.6f, 0.4f)
        processor.process(block(4_800))
        assertTrue(processor.isEchoing)
    }

    @Test
    fun flushClearsEchoRingSoRingingTailGoesSilent() {
        // A seek flush hard-clears the echo ring (like the plate above): whatever
        // was ringing pre-seek must not be replayed after it. The next ride
        // re-arms the echo via setEcho(), so engagement state is not asserted
        // here; silence is the contract.
        val processor = TransitionFilterProcessor()
        processor.configure(48_000, 2)
        processor.setEcho(0.1f, 0.6f, 1f)
        val impulse = block(4_800)
        impulse.samples[0] = 1f
        impulse.samples[1] = 1f
        processor.process(impulse)
        val tailOut = block(4_800)
        processor.process(tailOut)
        assertTrue("echo repeat must be ringing", tailOut.samples.any { it != 0f })

        flush(processor)

        val afterFlush = block(4_800)
        processor.process(afterFlush)
        assertTrue(
            "no pre-seek echo replay after flush",
            afterFlush.samples.all { it == 0f },
        )
    }
}
