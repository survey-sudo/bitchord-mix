package com.music.bitchord.playback.engine

import android.app.Application
import android.media.AudioTrack
import com.music.bitchord.playback.AudioRouting
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineOutputBatch6Test {
    @Test fun bluetoothProfileStaysPowerSavingWithFullRingBufferFloor() {
        val profile = OutputBuffering.trackProfileFor(AudioRouting.Kind.BLUETOOTH, 0)
        assertEquals(AudioTrack.PERFORMANCE_MODE_POWER_SAVING, profile.performanceMode)
        assertEquals(OutputBuffering.DEFAULT_RING_FRAMES, profile.targetFrames)
        assertEquals(24_000, profile.targetFrames) // 500.0 ms @ 48 kHz
        assertEquals(24_000 * 8, profile.bufferBytes)

        // When ringFrames is small (0), the 80 ms / 2x HAL floor still holds.
        val floorOnly = OutputBuffering.trackProfileFor(AudioRouting.Kind.BLUETOOTH, 0, ringFrames = 0)
        assertEquals(AudioTrack.PERFORMANCE_MODE_POWER_SAVING, floorOnly.performanceMode)
        assertEquals(OutputBuffering.BLUETOOTH_TARGET_FRAMES, floorOnly.targetFrames)
        assertEquals(3_840, floorOnly.targetFrames) // 80.0 ms @ 48 kHz
        assertEquals(3_840 * 8, floorOnly.bufferBytes)

        // A larger HAL burst raises the target to two HAL periods when above ringFrames.
        val bigHal = OutputBuffering.trackProfileFor(AudioRouting.Kind.BLUETOOTH, 0, halFrames = 2_400, ringFrames = 0)
        assertEquals(AudioTrack.PERFORMANCE_MODE_POWER_SAVING, bigHal.performanceMode)
        assertEquals(4_800, bigHal.targetFrames)
        assertEquals(4_800 * 8, bigHal.bufferBytes)

        // A tiny HAL burst never lowers the 80 ms floor.
        val tinyHal = OutputBuffering.trackProfileFor(AudioRouting.Kind.BLUETOOTH, 0, halFrames = 64, ringFrames = 0)
        assertEquals(3_840, tinyHal.targetFrames)
        assertEquals(3_840 * 8, tinyHal.bufferBytes)
    }

    @Test fun directRoutesUseDefaultPerformanceModeAndRingBufferFloor() {
        val directKinds = listOf(
            AudioRouting.Kind.WIRED,
            AudioRouting.Kind.PHONE,
            AudioRouting.Kind.USB,
            AudioRouting.Kind.HDMI,
            AudioRouting.Kind.OTHER,
        )
        for (kind in directKinds) {
            val profile = OutputBuffering.trackProfileFor(kind, 0)
            assertEquals(kind.name, AudioTrack.PERFORMANCE_MODE_NONE, profile.performanceMode)
            assertEquals(kind.name, OutputBuffering.DEFAULT_RING_FRAMES, profile.targetFrames)
            assertEquals(kind.name, 24_000 * 8, profile.bufferBytes)

            val floorOnly = OutputBuffering.trackProfileFor(kind, 0, ringFrames = 0)
            assertEquals(kind.name, OutputBuffering.DIRECT_TARGET_FRAMES, floorOnly.targetFrames)
            assertEquals(kind.name, 2_048 * 8, floorOnly.bufferBytes)
        }
    }

    @Test fun platformMinimumIsAFloorAndNegativeValuesAreIgnored() {
        val btFloor = OutputBuffering.trackProfileFor(AudioRouting.Kind.BLUETOOTH, 1_000_000)
        assertEquals(1_000_000, btFloor.bufferBytes)
        assertEquals(24_000, btFloor.targetFrames)

        val directFloor = OutputBuffering.trackProfileFor(AudioRouting.Kind.WIRED, 1_000_000)
        assertEquals(1_000_000, directFloor.bufferBytes)
        assertEquals(24_000, directFloor.targetFrames)

        val negative = OutputBuffering.trackProfileFor(AudioRouting.Kind.PHONE, -50)
        assertEquals(24_000 * 8, negative.bufferBytes)
        val negativeBt = OutputBuffering.trackProfileFor(AudioRouting.Kind.BLUETOOTH, -50)
        assertEquals(24_000 * 8, negativeBt.bufferBytes)
    }

    @Test fun startThresholdReservesOneBlockAndNeverExceedsTheTrackBuffer() {
        // Full ring buffer: queue all but one render block before calling play().
        assertEquals(23_520, OutputBuffering.startThresholdFrames(24_000, 24_000))
        // A device buffer larger than the ring (the fake speaker in tests) still uses the ring threshold.
        assertEquals(23_520, OutputBuffering.startThresholdFrames(24_000, 48_000))
        // A platform-clamped smaller buffer (M6 Pro 4,104 frames) reserves one block inside it.
        assertEquals(3_624, OutputBuffering.startThresholdFrames(24_000, 4_104))
        // Tiny or missing buffers fall back to the whole buffer / disabled threshold.
        assertEquals(480, OutputBuffering.startThresholdFrames(24_000, 480))
        assertEquals(0, OutputBuffering.startThresholdFrames(24_000, 0))
        assertEquals(250L, OutputBuffering.PRIME_TIMEOUT_MS)
    }

    @Test fun adpfTargetIs1Point5MsAndFallsBackSafely() {
        assertEquals(1_500_000L, AdpfHintSession.TARGET_WORK_DURATION_NS)

        // No context / no thread ids must return null without throwing.
        assertNull(AdpfHintSession.open(null, intArrayOf(1)))
        val app = RuntimeEnvironment.getApplication()
        assertNull(AdpfHintSession.open(app, IntArray(0)))

        // Robolectric or a device without the service may return null; either way reporting must be safe.
        val session = AdpfHintSession.open(app, intArrayOf(1))
        if (session != null) {
            session.reportWorkDuration(0L)
            session.reportWorkDuration(-5L)
            session.close()
        }
    }

    @Test fun qaPreSinkTapIsNoOpWhenUnstarted() {
        val dir = Files.createTempDirectory("qa-tap-unstarted").toFile()
        val file = File(dir, "mix_capture.wav")
        val tap = QaPreSinkWavTap(file)
        tap.push(FloatArray(960) { it.toFloat() }, 480, 0L)
        assertEquals(0L, tap.close())
        assertFalse(file.exists())
        assertEquals(0L, tap.close())
    }

    @Test fun qaPreSinkTapReportsBreaksAndDropsOnTheEngineAxis() {
        val dir = Files.createTempDirectory("qa-tap-axis").toFile()
        val gap = QaPreSinkWavTap(File(dir, "gap.wav")).start()
        assertEquals(QaCaptureTimebase(-1L, -1L, 0L, 0L, false), gap.timebase())
        gap.push(FloatArray(960), 480, 1_000L)
        gap.push(FloatArray(960), 480, 1_481L)
        gap.close()
        assertEquals(QaCaptureTimebase(1_000L, 1_961L, 1L, 0L, false), gap.timebase())

        // One push larger than the 2 s ring must be counted, never silently shortened.
        val frames = 96_010
        val overflow = QaPreSinkWavTap(File(dir, "overflow.wav")).start()
        overflow.push(FloatArray(frames * 2), frames, 0L)
        assertEquals(96_000L, overflow.close())
        assertEquals(QaCaptureTimebase(0L, frames.toLong(), 0L, 10L, false), overflow.timebase())
    }

    @Test fun qaPreSinkTapWritesExactFloatWavAndPatchesHeader() {
        val dir = Files.createTempDirectory("qa-tap").toFile()
        val file = File(dir, "mix_capture.wav")
        val tap = QaPreSinkWavTap(file).start()
        val blockFrames = 480
        val first = FloatArray(blockFrames * 2) { i ->
            if (i % 2 == 0) (i / 2) * 0.25f + 0.125f else -((i / 2) * 0.5f + 0.0625f)
        }
        val second = FloatArray(blockFrames * 2) { i ->
            if (i % 2 == 0) -1.5f + i * 0.001f else 3.25f - i * 0.002f
        }
        tap.push(first, blockFrames, 7_000_123L)
        tap.push(second, blockFrames, 7_000_123L + blockFrames)
        val frames = tap.close()
        assertNull(tap.failure)
        assertEquals(QaCaptureTimebase(7_000_123L, 7_000_123L + frames, 0L, 0L, false), tap.timebase())
        assertEquals((blockFrames * 2).toLong(), frames)

        val raw = file.readBytes()
        assertEquals(44L + frames * 8L, raw.size.toLong())
        assertEquals("RIFF", String(raw, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(raw, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(raw, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(raw, 36, 4, Charsets.US_ASCII))

        val header = ByteBuffer.wrap(raw, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + (frames * 8).toInt(), header.getInt(4))
        assertEquals(16, header.getInt(16))
        assertEquals(3, header.getShort(20).toInt()) // IEEE float
        assertEquals(2, header.getShort(22).toInt()) // stereo
        assertEquals(48_000, header.getInt(24))
        assertEquals(48_000 * 8, header.getInt(28))
        assertEquals(8, header.getShort(32).toInt())
        assertEquals(32, header.getShort(34).toInt())
        assertEquals((frames * 8).toInt(), header.getInt(40))

        val samples = ByteBuffer.wrap(raw, 44, (frames * 8).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        val expected = first + second
        for (i in expected.indices) {
            assertEquals("sample $i", expected[i], samples.getFloat(), 0f)
        }
    }

    @Test fun fakeSpeakerByteBufferWriteAdvancesPositionAndDeliversExactSamples() {
        Speaker.reset()
        val heard = ArrayList<Pair<Float, Float>>()
        Speaker.heard = { l, r -> heard.add(l to r) }
        val frames = 4
        val source = FloatArray(frames * 2) { i -> (i + 1) * 0.125f - 0.5f }
        val direct = ByteBuffer.allocateDirect(frames * 8 + 8).order(ByteOrder.nativeOrder())
        direct.position(8) // leading padding must stay untouched
        for (v in source) direct.putFloat(v)
        direct.flip()
        direct.position(8)
        direct.limit(8 + frames * 8)

        val track = FakeSpeakerTrack()
        val size = frames * 8
        val accepted = track.write(direct, size, AudioTrack.WRITE_NON_BLOCKING)
        assertEquals(size, accepted)
        assertEquals(8 + size, direct.position())

        Speaker.play()
        assertEquals(frames, advanceAndPublish(frames))
        assertEquals(frames, heard.size)
        for (f in 0 until frames) {
            assertEquals(source[f * 2], heard[f].first, 0f)
            assertEquals(source[f * 2 + 1], heard[f].second, 0f)
        }

        // A non-frame-aligned sizeInBytes advances only by the whole accepted frame.
        val direct2 = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder())
        for (v in source) direct2.putFloat(v)
        direct2.flip()
        val accepted2 = track.write(direct2, 10, AudioTrack.WRITE_NON_BLOCKING)
        assertEquals(8, accepted2)
        assertEquals(8, direct2.position())
        heard.clear()
        assertEquals(1, advanceAndPublish(1))
        assertEquals(1, heard.size)
        assertEquals(source[0], heard[0].first, 0f)
        assertEquals(source[1], heard[0].second, 0f)
        assertTrue(heard.isNotEmpty())
    }

    /** Speaker.advance waits for the writer to observe the new head; play that writer role from here. */
    private fun advanceAndPublish(frames: Int): Int {
        var advanced = -1
        var failure: Throwable? = null
        val t = Thread {
            try {
                advanced = Speaker.advance(frames)
            } catch (e: Throwable) {
                failure = e
            }
        }
        t.start()
        val until = System.nanoTime() + 2_000_000_000L
        while (t.isAlive && System.nanoTime() < until) {
            Speaker.head()
            Thread.sleep(1)
        }
        t.join(1_000)
        failure?.let { throw it }
        return advanced
    }
}
