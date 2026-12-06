package com.music.bitchord.playback.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.TransitionFilterProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

/** The meter is fed from the sink's post-DSP block: what it reads is what the delegate is given. */
@androidx.annotation.OptIn(UnstableApi::class)
class PrecisionAudioSinkMeterTest {

    private fun sink(meter: OutputMeter, audible: () -> Boolean = { true }) = PrecisionAudioSink(
        delegate = PrecisionAudioSinkTest.FakeAudioSink(),
        dspChain = DspChain(SpatialAudioProcessor(), EqualizerProcessor(), TransitionFilterProcessor()),
        enableFloatOutput = true,
        isAudible = audible,
        meter = meter,
    ).also {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .setChannelCount(2).setSampleRate(48_000).build()
        it.configure(AudioSink.AudioSinkConfig.Builder(format).build())
    }

    private fun feed(sink: PrecisionAudioSink, seconds: Double, startUs: Long, hz: Double = 1_000.0, amplitude: Float = 0.5f) {
        val chunkFrames = 4_096
        val total = (seconds * 48_000).toInt()
        var done = 0
        while (done < total) {
            val frames = minOf(chunkFrames, total - done)
            val buffer = ByteBuffer.allocate(frames * 8).order(ByteOrder.nativeOrder())
            for (i in 0 until frames) {
                val v = (amplitude * sin(2.0 * PI * hz * (done + i) / 48_000)).toFloat()
                buffer.putFloat(v).putFloat(v)
            }
            buffer.flip()
            assertTrue(sink.handleBuffer(buffer, startUs + done * 1_000_000L / 48_000, 1))
            done += frames
        }
    }

    @Test
    fun meterReadsTheSinksOutputWithItsTrackPosition() {
        var wall = 1_700_000_000_000L
        val meter = OutputMeter("B") { wall += 50; wall }
        val sink = sink(meter)
        feed(sink, 0.5, startUs = 20_000_000L)
        val rows = meter.snapshot()
        assertEquals(10, rows.size)
        assertEquals(20_000L, rows.first().posMs)
        assertEquals(20_450L, rows.last().posMs)
        assertTrue(rows.all { it.sink == "B" && it.audible })
        val expected = 20 * log10(0.5 / Math.sqrt(2.0))
        for (r in rows.drop(4)) assertEquals(expected, r.midDb.toDouble(), 1.0)
    }

    @Test
    fun rowsRecordWhetherThisSinkWasTheAudibleOne() {
        val meter = OutputMeter("A") { 1L }
        var audible = true
        val sink = sink(meter) { audible }
        feed(sink, 0.1, startUs = 0L)
        audible = false
        feed(sink, 0.1, startUs = 100_000L)
        assertEquals(listOf(true, true, false, false), meter.snapshot().map { it.audible })
    }

    @Test
    fun flushDropsAPartialBlockButKeepsPublishedRows() {
        val meter = OutputMeter("A") { 1L }
        val sink = sink(meter)
        feed(sink, 0.075, startUs = 0L) // one full 50 ms block and half of the next
        sink.flush()
        feed(sink, 0.05, startUs = 5_000_000L)
        assertEquals(listOf(0L, 5_000L), meter.snapshot().map { it.posMs })
    }
}
