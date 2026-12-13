/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.music.bitchord.playback.smart

import android.media.MediaDataSource
import android.util.Log
import androidx.annotation.Keep
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import java.util.function.BooleanSupplier
import kotlin.math.sqrt

/** A local [MediaDataSource] that can lend its descriptor for the duration of one decode.
 * The source remains open on the calling thread; native duplicates it, and never changes its offset.
 */
internal interface NativeAudioFileDescriptor {
    val audioFileDescriptor: Int
}

/** In-process libavformat/libavcodec decode. The caller owns and closes the source. */
internal object NativeFastDecoder {
    private const val TAG = "BitChordAudioDecoder"
    private const val BACKEND = "ffmpeg_native_avio"

    @Volatile private var missingSymbols = false

    @OptIn(UnstableApi::class)
    private val libraryAvailable by lazy {
        runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
    }

    internal val isAvailable: Boolean get() = !missingSymbols && libraryAvailable

    @Keep // Constructed by name and JVM descriptor in fast_decoder_jni.cc.
    class Result(
        val sampleRate: Int,
        val actualStartSeconds: Double,
        val containerDurationSeconds: Double,
        val decodedSeconds: Double,
        val primary: FloatArray,
        val secondary: FloatArray?,
        private val levelRms: DoubleArray?,
        private val fluxRms: DoubleArray?,
    ) {
        // Whole-track RMS bins retain AudioMath's native sample clock and sample stride.
        fun levelWindow(): CurveWindow? = levelRms?.let { rms ->
            CurveWindow(0.0, LEVEL_FRAME_RATE, FloatArray(rms.size) { levelFromRms(rms[it]).toFloat() })
        }

        fun onsets(): List<Double> {
            val rms = fluxRms ?: return emptyList()
            if (rms.size < 8) return emptyList()
            val flux = FloatArray(rms.size)
            var previous = 0.0
            var mean = 0.0
            for (i in rms.indices) {
                val energy = rms[i]
                val delta = energy - previous
                flux[i] = if (delta > 0) delta.toFloat() else 0f
                mean += flux[i]
                previous = energy
            }
            mean /= flux.size
            var variance = 0.0
            for (value in flux) {
                val delta = value - mean
                variance += delta * delta
            }
            val threshold = mean + sqrt(variance / flux.size)
            val hop = (sampleRate / 200).coerceAtLeast(1)
            return buildList {
                for (i in 1 until flux.lastIndex) {
                    if (flux[i] >= threshold && flux[i] >= flux[i - 1] && flux[i] > flux[i + 1]) {
                        add(i.toLong() * hop / sampleRate.toDouble())
                    }
                }
            }
        }
    }

    internal data class Attempt(val result: Result?, val telemetry: DecodeTelemetry.Attempt)

    fun monoWindow(source: MediaDataSource, start: Double, end: Double, abort: () -> Boolean, telemetry: DecodeTelemetry): Attempt =
        run(source, abort, telemetry) { fd, size, stop -> nativeDecodeMonoWindow(source, fd, size, start, end, stop) }

    fun stereoRegion(source: MediaDataSource, start: Double, end: Double, abort: () -> Boolean, telemetry: DecodeTelemetry): Attempt =
        run(source, abort, telemetry) { fd, size, stop -> nativeDecodeStereoRegion(source, fd, size, start, end, stop) }

    fun wholeTrack(
        source: MediaDataSource,
        end: Double,
        featureRate: Int,
        modelRate: Int,
        abort: () -> Boolean,
        telemetry: DecodeTelemetry,
    ): Attempt = run(source, abort, telemetry) { fd, size, stop ->
        nativeDecodeWholeTrackDualRate(source, fd, size, end, featureRate, modelRate, stop)
    }

    private inline fun run(
        source: MediaDataSource,
        crossinline abort: () -> Boolean,
        telemetry: DecodeTelemetry,
        decode: (Int, Long, BooleanSupplier) -> Result?,
    ): Attempt {
        val attempt = telemetry.begin(BACKEND, "preferred")
        var cancelled = false
        val shouldAbort = BooleanSupplier {
            cancelled = cancelled || Thread.currentThread().isInterrupted || abort()
            cancelled
        }
        var result: Result? = null
        try {
            if (!isAvailable) {
                attempt.outcome = "skipped"
                attempt.reason = if (missingSymbols) "missing_symbols" else "library_unavailable"
            } else if (!shouldAbort.getAsBoolean()) {
                val fd = (source as? NativeAudioFileDescriptor)?.audioFileDescriptor ?: -1
                val decoded = decode(fd, source.size, shouldAbort)
                val readFailed = (source as? TapeReadStatus)?.readFailure != null
                shouldAbort.getAsBoolean()
                if (readFailed) {
                    attempt.reason = "read_failed"
                } else if (decoded != null && !cancelled) {
                    result = decoded
                    attempt.outcome = "decoded"
                    attempt.reason = "decoded"
                    attempt.frames = (decoded.decodedSeconds * decoded.sampleRate + 0.5).toLong()
                } else {
                    attempt.reason = "declined"
                }
            }
        } catch (_: LinkageError) {
            missingSymbols = true
            attempt.outcome = "skipped"
            attempt.reason = "missing_symbols"
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Native AVIO decode declined", error)
        } finally {
            if (cancelled || Thread.currentThread().isInterrupted) {
                attempt.outcome = "aborted"
                attempt.reason = "aborted"
            }
            telemetry.ended(attempt)
        }
        return Attempt(result, attempt)
    }

    private external fun nativeDecodeMonoWindow(
        source: MediaDataSource, fd: Int, size: Long, start: Double, end: Double, abort: BooleanSupplier,
    ): Result?

    private external fun nativeDecodeStereoRegion(
        source: MediaDataSource, fd: Int, size: Long, start: Double, end: Double, abort: BooleanSupplier,
    ): Result?

    private external fun nativeDecodeWholeTrackDualRate(
        source: MediaDataSource, fd: Int, size: Long, end: Double, featureRate: Int, modelRate: Int, abort: BooleanSupplier,
    ): Result?
}
