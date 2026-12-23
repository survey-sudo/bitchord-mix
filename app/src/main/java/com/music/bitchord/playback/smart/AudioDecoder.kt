/*
 * Modeled on Orchard's own AudioDecoder (https://github.com/SFG5453/Orchard),
 * scoped down to the platform MediaCodec path — Orchard prefers a native
 * libopus decode with the platform decoder as its documented fallback; this
 * only needs the fallback, since BitChord has no reason to carry a second
 * Opus decoder purely for background analysis.
 *
 * Copyright (C) 2026 Kushagra Singh
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.smart

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Decodes a region of a cached track to mono float PCM, for [TrackAnalyzer].
 *
 * Only a region: a transition only ever reads the tail of the outgoing track
 * and the head of the incoming one, not either track in full, and decoding a
 * whole album's worth of audio to analyse thirty seconds of it would cost
 * battery for nothing.
 *
 * Everything here is best-effort. A codec that will not configure, a
 * container Android cannot parse, a region past the end — all return null,
 * and the caller falls back to no analysis, which the transition policy
 * already handles as its bottom rung.
 */
/** Optional IO/interruption status on a [MediaDataSource], so whole-tape decodes can
 * distinguish a swallowed read failure from clean EOF. */
internal interface TapeReadStatus {
    val readFailure: Throwable?
}

object AudioDecoder {
    /** Decode work must never compete with the audio callback (Wave 5 cbMax):
     * run at THREAD_PRIORITY_BACKGROUND and restore the caller's priority. */
    private inline fun <T> atBackgroundPriority(block: () -> T): T {
        val previous = Process.getThreadPriority(Process.myTid())
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        try {
            return block()
        } finally {
            Process.setThreadPriority(previous)
        }
    }

    /**
     * A view of [source] that survives [MediaExtractor.release].
     *
     * Releasing an extractor closes the [MediaDataSource] it was given. A probe
     * that is followed by another reader of the same source (the FFmpeg attempt
     * before the MediaCodec fallback, the duration read before a decode) would
     * otherwise hand that reader a closed file: on FLAC, which the bundled FFmpeg
     * skips, MediaCodec then failed in a few milliseconds and analysis was lost.
     * The caller still owns and closes [source].
     */
    private class KeepOpen(private val source: MediaDataSource) : MediaDataSource() {
        override fun getSize(): Long = source.size
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            source.readAt(position, buffer, offset, size)
        override fun close() = Unit
    }

    /** Survives [MediaExtractor.release] and latches any read/size exception even if
     * native MediaExtractor swallows it and surfaces -1 as end of stream. */
    private class TapeSourceTracker(private val source: MediaDataSource) : MediaDataSource() {
        @Volatile private var thrown: Throwable? = null

        fun readFailure(): Throwable? = thrown ?: (source as? TapeReadStatus)?.readFailure

        override fun getSize(): Long = try {
            source.size
        } catch (error: Throwable) {
            if (thrown == null) thrown = error
            throw error
        }

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = try {
            source.readAt(position, buffer, offset, size)
        } catch (error: Throwable) {
            if (thrown == null) thrown = error
            throw error
        }

        override fun close() = Unit
    }


    private const val TAG = "BitChordAudioDecoder"
    private const val TIMEOUT_US = 10_000L

    /**
     * Reads the audio duration a fully-cached container advertises, without
     * decoding it. Queue metadata isn't always trustworthy, so this is the
     * fallback [TrackAnalyzer] reaches for when a track's own duration is
     * missing or non-finite.
     */
    fun containerDurationSeconds(source: MediaDataSource): Double? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(KeepOpen(source))
            (0 until extractor.trackCount)
                .mapNotNull { index ->
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: return@mapNotNull null
                    if (!mime.startsWith("audio/") || !format.containsKey(MediaFormat.KEY_DURATION)) {
                        return@mapNotNull null
                    }
                    format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }?.div(1_000_000.0)
                }
                .maxOrNull()
                ?.takeIf { it.isFinite() && it > 0 }
        } catch (error: Exception) {
            Log.w(TAG, "Could not read duration from cached media", error)
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Decodes [startSeconds] to [endSeconds] of [source], downmixed to mono at
     * the container's native rate.
     *
     * Native AVIO trims to the requested interval. The fallback extractor
     * can return sync preroll instead, so keep the real offset in both cases
     * to map frame indices to track times.
     *
     * [abort] is polled during the decode loop; answering true
     * abandons the decode as if it had failed. A whole-track decode is the
     * longest single thing analysis does, and it holds tens of megabytes of
     * PCM while it runs, so the caller that no longer wants the answer wants
     * it stopped rather than merely ignored.
     */
    fun decodeRegion(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        trackId: String? = null,
        decodeKind: String = "mono_region",
        abort: () -> Boolean = { false },
    ): Pair<Pcm, Double>? = decodeRegion(source, startSeconds, endSeconds, trackId, decodeKind, true, abort)

    // The whole-track pipeline already attempted dual-rate JNI. Do not repeat it as
    // a full-rate JNI decode if the source/library declined.
    internal fun decodeWholeTrackLegacy(
        source: MediaDataSource, endSeconds: Double, trackId: String, abort: () -> Boolean,
    ): Pair<Pcm, Double>? = decodeRegion(source, 0.0, endSeconds, trackId, "whole_analysis", false, abort)

    internal fun decodeWholeTrackDualRate(
        source: MediaDataSource, endSeconds: Double, trackId: String,
        featureRate: Int, modelRate: Int, abort: () -> Boolean,
    ): NativeFastDecoder.Result? {
        val telemetry = DecodeTelemetry(trackId, "whole_analysis", 0.0, endSeconds)
        try {
            val native = NativeFastDecoder.wholeTrack(source, endSeconds, featureRate, modelRate, abort, telemetry)
            val decoded = native.result ?: return null
            if (modelRate > 0 && decoded.secondary == null) return null
            telemetry.selected(native.telemetry)
            telemetry.returnedPcm()
            return decoded
        } finally {
            telemetry.finish()
        }
    }

    /**
     * Whole-track single-rate decode to compact 22,050 Hz int16 PCM.
     * One resampler pass, one ShortArray (20.19 MiB at 480 s), no 11,025 Hz
     * secondary copy. The native decoder quantizes streaming blocks directly
     * into the Java array and returns the source-rate level/flux RMS frames.
     */
    internal fun decodeWholeTrackSingleRate22k(
        source: MediaDataSource, endSeconds: Double, trackId: String, abort: () -> Boolean,
    ): NativeFastDecoder.Pcm16Result? {
        val telemetry = DecodeTelemetry(trackId, "whole_analysis", 0.0, endSeconds)
        try {
            val targetRate = MelSpectrogram.sampleRate.toInt()
            val native = NativeFastDecoder.wholeTrackPcm16(
                source, endSeconds, targetRate, abort, telemetry,
            )
            val decoded = native.result ?: return null
            if (decoded.primary.isEmpty() || decoded.sampleCount <= 0 || decoded.pcmSampleRate <= 0) return null
            telemetry.selected(native.telemetry)
            telemetry.returnedPcm()
            return decoded
        } finally {
            telemetry.finish()
        }
    }

    private fun decodeRegion(
        source: MediaDataSource, startSeconds: Double, endSeconds: Double, trackId: String?,
        decodeKind: String, preferNative: Boolean, abort: () -> Boolean,
    ): Pair<Pcm, Double>? = decodeMonoRegion(
        startSeconds, abort, DecodeTelemetry(trackId, decodeKind, startSeconds, endSeconds),
        ffmpeg = { attempt, chunks ->
            decodeRawFfmpeg(source, startSeconds, endSeconds, abort, attempt) { buffer, channels, _ ->
                chunks += toMonoFloat(buffer, channels)
            }
        },
        mediaCodec = { attempt, chunks ->
            decodeRaw(source, startSeconds, endSeconds, abort, attempt) { buffer, info, channels, _ ->
                chunks += toMono(buffer, info, channels)
            }
        },
        native = if (preferNative) ({ NativeFastDecoder.monoWindow(source, startSeconds, endSeconds, abort, it) }) else null,
    )

    /** Same accumulator, fallback and alignment for production and the focused routing test. */
    internal fun decodeMonoRegion(
        startSeconds: Double,
        abort: () -> Boolean,
        telemetry: DecodeTelemetry,
        ffmpeg: (DecodeTelemetry.Attempt, MutableList<FloatArray>) -> Pair<Double, Double>?,
        mediaCodec: (DecodeTelemetry.Attempt, MutableList<FloatArray>) -> Pair<Double, Double>?,
        native: ((DecodeTelemetry) -> NativeFastDecoder.Attempt)? = null,
    ): Pair<Pcm, Double>? {
        val chunks = ArrayList<FloatArray>()
        try {
            val fast = native?.invoke(telemetry)
            fast?.result?.let { decoded ->
                val rate = decoded.sampleRate.toDouble()
                alignTimeline(listOf(decoded.primary), startSeconds, decoded.actualStartSeconds, rate)?.let { aligned ->
                    telemetry.selected(fast.telemetry)
                    telemetry.returnedPcm()
                    return Pcm(aligned.first.single(), rate) to aligned.second
                }
            }
            if (fast != null && (fast.telemetry.outcome == "aborted" || abort() || Thread.currentThread().isInterrupted)) return null
            var attempt = telemetry.begin("ffmpeg", fast?.let { "native_${it.telemetry.reason}" } ?: "preferred")
            val decoded = try { ffmpeg(attempt, chunks) } finally { telemetry.ended(attempt) } ?: run {
                if (abort() || Thread.currentThread().isInterrupted) return null
                chunks.clear()
                attempt = telemetry.begin("mediacodec", "ffmpeg_${attempt.reason}")
                try { mediaCodec(attempt, chunks) } finally { telemetry.ended(attempt) }
            } ?: return null
            telemetry.selected(attempt)
            val aligned = alignTimeline(listOf(flatten(chunks)), startSeconds, decoded.second, decoded.first)
                ?: return null
            val result = Pcm(aligned.first.single(), decoded.first) to aligned.second
            telemetry.returnedPcm()
            return result
        } finally {
            telemetry.finish()
        }
    }

    /**
     * As [decodeRegion], but keeping the two channels apart.
     *
     * Only the vocal front end needs this: open-unmix was trained on stereo,
     * and handing it a duplicated mono mix throws away the very stereo
     * information it uses to tell a centred vocal from the instruments
     * around it.
     */
    /**
     * Decodes a whole tape from track origin to true EOF (duration metadata is only a
     * telemetry hint, never an artificial cutoff). Distinguishes IO/interrupted read
     * failures from clean EOF even when [MediaExtractor] swallows exceptions.
     */
    fun decodeTape(source: MediaDataSource, id: String, seconds: Double, abort: () -> Boolean,
                   reset: () -> Unit, containerDuration: (Double) -> Unit,
                   sink: (FloatArray, FloatArray, Int) -> Unit): Boolean {
        val tracked = TapeSourceTracker(source)
        val hint = seconds.takeIf { it.isFinite() && it > 0.0 } ?: Double.NaN
        val telemetry = DecodeTelemetry(id, "engine_tape", 0.0, hint)
        val scratch = FloatScratch()
        val left = ArrayList<FloatArray>()
        val right = ArrayList<FloatArray>()
        var first: Double? = null
        var origin = 0.0
        fun emit(rate: Int) {
            if (left.isEmpty()) return
            if (first == null) {
                // Retain enough samples to trim a negative decoder timestamp across packets.
                if (left.sumOf { it.size } <= -origin * rate) return
                val aligned = alignTimeline(listOf(flatten(left), flatten(right)), 0.0, origin, rate.toDouble())
                    ?: error("invalid tape origin")
                require(aligned.second == 0.0)
                first = origin
                sink(aligned.first[0], aligned.first[1], rate)
            } else sink(left.single(), right.single(), rate)
            left.clear()
            right.clear()
        }
        return atBackgroundPriority { runTapeDecode(
            abort = abort,
            readFailed = { tracked.readFailure() != null },
            telemetry = telemetry,
            hasOutput = { first != null },
            reset = {
                reset()
                first = null
                left.clear()
                right.clear()
            },
            ffmpeg = { attempt ->
                decodeRawFfmpeg(tracked, 0.0, Double.POSITIVE_INFINITY, abort, attempt, { origin = it }, containerDuration) { buffer, channels, rate ->
                    toStereoFloat(buffer, channels, left, right, scratch)
                    emit(rate)
                }
            },
            mediaCodec = { attempt ->
                decodeRaw(tracked, 0.0, Double.POSITIVE_INFINITY, abort, attempt, containerDuration) { buffer, info, channels, rate ->
                    if (left.isEmpty() && first == null) origin = info.presentationTimeUs / 1_000_000.0
                    toStereo(buffer, info, channels, left, right)
                    emit(rate)
                }
            },
        )
        }
    }

    /** Shared fallback, EOF and read-failure verdict for production and focused JVM tests. */
    internal fun runTapeDecode(
        abort: () -> Boolean,
        readFailed: () -> Boolean,
        telemetry: DecodeTelemetry,
        hasOutput: () -> Boolean,
        reset: () -> Unit,
        ffmpeg: (DecodeTelemetry.Attempt) -> Pair<Double, Double>?,
        mediaCodec: (DecodeTelemetry.Attempt) -> Pair<Double, Double>?,
    ): Boolean {
        try {
            var attempt = telemetry.begin("ffmpeg", "preferred")
            val decoded = try {
                ffmpeg(attempt)
            } finally {
                telemetry.ended(attempt)
            } ?: run {
                if (abort() || readFailed() || Thread.currentThread().isInterrupted) return false
                reset()
                attempt = telemetry.begin("mediacodec", "ffmpeg_${attempt.reason}")
                try {
                    mediaCodec(attempt)
                } finally {
                    telemetry.ended(attempt)
                }
            } ?: return false
            if (readFailed() || abort() || Thread.currentThread().isInterrupted) return false
            telemetry.selected(attempt)
            telemetry.returnedPcm()
            return hasOutput() && decoded.first > 0.0
        } finally {
            telemetry.finish()
        }
    }

    fun decodeRegionStereo(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        trackId: String? = null,
        decodeKind: String = "stereo_region",
        abort: () -> Boolean = { false },
    ): Pair<StereoPcm, Double>? {
        val scratch = FloatScratch()
        val left = ArrayList<FloatArray>()
        val right = ArrayList<FloatArray>()
        if (endSeconds <= startSeconds) return null
        val seekStart = max(0.0, startSeconds - 0.25)
        val decodeEnd = endSeconds + 0.25
        val telemetry = DecodeTelemetry(trackId, decodeKind, startSeconds, endSeconds)
        try {
            val fast = NativeFastDecoder.stereoRegion(source, startSeconds, endSeconds, abort, telemetry)
            fast.result?.let { decoded ->
                val rightPcm = decoded.secondary
                if (rightPcm != null) {
                    val rate = decoded.sampleRate.toDouble()
                    val start = decoded.actualStartSeconds
                    // Native samples already cover the region on the source clock, to
                    // within one sample. Only align for the existing priming/half-frame
                    // coverage contract; don't re-copy a pair that already meets it.
                    if (startSeconds > 0.05 && start <= startSeconds + 0.5 / rate) {
                        telemetry.selected(fast.telemetry)
                        telemetry.returnedPcm()
                        return StereoPcm(decoded.primary, rightPcm, rate) to start
                    }
                    val aligned = alignTimeline(listOf(decoded.primary, rightPcm), startSeconds, start, rate)
                    if (aligned != null) {
                        telemetry.selected(fast.telemetry)
                        telemetry.returnedPcm()
                        return StereoPcm(aligned.first[0], aligned.first[1], rate) to aligned.second
                    }
                }
            }
            if (fast.telemetry.outcome == "aborted" || abort() || Thread.currentThread().isInterrupted) return null
            var attempt = telemetry.begin("ffmpeg", "native_${fast.telemetry.reason}")
            val decoded = try {
                decodeRawFfmpeg(source, seekStart, decodeEnd, abort, attempt) { buffer, channels, _ ->
                    toStereoFloat(buffer, channels, left, right, scratch)
                }
            } finally { telemetry.ended(attempt) } ?: run {
                if (abort() || Thread.currentThread().isInterrupted) return null
                left.clear()
                right.clear()
                attempt = telemetry.begin("mediacodec", "ffmpeg_${attempt.reason}")
                try {
                    decodeRaw(source, seekStart, decodeEnd, abort, attempt) { buffer, info, channels, _ ->
                        toStereo(buffer, info, channels, left, right)
                    }
                } finally { telemetry.ended(attempt) }
            } ?: return null
            telemetry.selected(attempt)
            val aligned = alignTimeline(listOf(flatten(left), flatten(right)), startSeconds, decoded.second, decoded.first)
                ?: return null
            val result = StereoPcm(aligned.first[0], aligned.first[1], decoded.first) to aligned.second
            telemetry.returnedPcm()
            return result
        } finally {
            telemetry.finish()
        }
    }

    /**
     * One timeline contract for mono analysis and stereo playback: pad short codec
     * priming gaps, trim negative pre-roll, and retain a genuinely late start.
     * Every channel receives the same sample shift, without changing its content.
     */
    internal fun alignTimeline(
        channels: List<FloatArray>,
        requestedStart: Double,
        actualStart: Double,
        sampleRate: Double,
    ): Pair<List<FloatArray>, Double>? {
        if (channels.isEmpty() || channels.any { it.isEmpty() } || !requestedStart.isFinite() ||
            !actualStart.isFinite() || !sampleRate.isFinite() || sampleRate <= 0.0
        ) return null
        var start = actualStart
        var pad = 0
        // Up to 80 ms at the beginning is encoder priming, not a missing region.
        if (requestedStart <= 0.05 && start > 0.0 && start <= 0.080) {
            pad = (start * sampleRate).roundToInt()
            if (pad > 0) start = 0.0
        }
        // Preserve the existing stereo mid-region codec-priming allowance.
        if (start > requestedStart && start - requestedStart <= 0.15) {
            val extra = kotlin.math.ceil((start - requestedStart) * sampleRate).toInt()
            pad += extra
            start -= extra / sampleRate
        }
        val padded = if (pad > 0) channels.map { FloatArray(pad) + it } else channels
        if (start < 0.0) {
            val drop = kotlin.math.ceil(-start * sampleRate).toInt().coerceAtLeast(0)
            if (padded.any { drop >= it.size }) return null
            return padded.map { it.copyOfRange(drop, it.size) } to 0.0
        }
        return padded to start
    }

    /**
     * Whole-track DSP APIs index PCM from track zero. Keep a non-zero decoder
     * offset by materialising its missing prefix, rather than relabelling the
     * first real sample as t=0. Region callers keep their explicit offset instead.
     */
    internal fun atTrackOrigin(pcm: Pcm, actualStart: Double): Pcm? {
        if (!actualStart.isFinite() || actualStart < 0.0 || !pcm.sampleRate.isFinite() || pcm.sampleRate <= 0.0) return null
        if (actualStart == 0.0) return pcm
        val prefixFrames = actualStart * pcm.sampleRate
        if (!prefixFrames.isFinite() || prefixFrames > Int.MAX_VALUE - pcm.samples.size) return null
        val pad = prefixFrames.roundToInt()
        return Pcm(FloatArray(pad) + pcm.samples, pcm.sampleRate)
    }

    /**
     * Drops audio decoded before timeline zero and re-anchors the region at 0.
     * Returns null when the whole region is pre-roll (nothing real to play).
     */
    internal fun dropNegativeLead(
        left: FloatArray,
        right: FloatArray,
        startSec: Double,
        sampleRate: Double,
    ): Triple<FloatArray, FloatArray, Double>? {
        if (startSec >= 0.0) return Triple(left, right, startSec)
        val aligned = alignTimeline(listOf(left, right), 0.0, startSec, sampleRate) ?: return null
        return Triple(aligned.first[0], aligned.first[1], aligned.second)
    }

    /**
     * As [decodeRegion], but handing each decoded mono chunk to [onChunk] instead
     * of keeping it, so a caller that only reduces the audio never holds the
     * region. Returns the output rate paired with the region's real start.
     */
    fun streamRegion(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
        trackId: String? = null,
        onChunk: (samples: FloatArray, atSeconds: Double, sampleRate: Int) -> Unit,
    ): Pair<Double, Double>? {
        val telemetry = DecodeTelemetry(trackId, "mono_stream", startSeconds, endSeconds)
        val attempt = telemetry.begin("mediacodec", "stream_mediacodec_only")
        try {
            val result = decodeRaw(source, startSeconds, endSeconds, abort, attempt) { buffer, info, channels, rate ->
                onChunk(toMono(buffer, info, channels), info.presentationTimeUs / 1_000_000.0, rate)
            }
            if (result != null) {
                telemetry.selected(attempt)
                telemetry.returnedPcm()
            }
            return result
        } finally {
            telemetry.ended(attempt)
            telemetry.finish()
        }
    }

    /** Concatenates the decoded chunks into one contiguous buffer. */
    private fun flatten(chunks: List<FloatArray>): FloatArray {
        val samples = FloatArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(samples, offset)
            offset += chunk.size
        }
        return samples
    }

    /**
     * Runs the decode loop, handing each output buffer to [onBuffer], and
     * returns the output sample rate paired with the region's real start.
     *
     * Shared by the mono and stereo entry points so there is one dequeue loop
     * to get right rather than two that can drift apart; all that differs
     * between them is how a buffer is reduced, which is what [onBuffer] owns.
     */
    private fun decodeRaw(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean,
        attempt: DecodeTelemetry.Attempt,
        containerDuration: ((Double) -> Unit)? = null,
        onBuffer: (ByteBuffer, MediaCodec.BufferInfo, Int, Int) -> Unit,
    ): Pair<Double, Double>? {
        if (endSeconds <= startSeconds) {
            attempt.outcome = "skipped"
            attempt.reason = "invalid_range"
            return null
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: run { attempt.reason = "no_audio_track"; return null }
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            if (containerDuration != null && format.containsKey(MediaFormat.KEY_DURATION)) {
                val us = format.getLong(MediaFormat.KEY_DURATION)
                if (us > 0) containerDuration(us / 1_000_000.0)
            }
            val mime = format.getString(MediaFormat.KEY_MIME) ?: run { attempt.reason = "missing_mime"; return null }

            val startUs = (startSeconds * 1_000_000).toLong()
            val endUs = if (endSeconds.isFinite()) (endSeconds * 1_000_000).toLong() else Long.MAX_VALUE
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            codec = runCatching { MediaCodec.createDecoderByType(mime) }
                .onFailure { Log.w(TAG, "No decoder for $mime", it) }
                .getOrNull() ?: run { attempt.reason = "decoder_unavailable"; return null }
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var outputChannels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1
            var outputRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 0
            var actualStartSeconds = -1.0
            var sawFirstSample = false
            var inputDone = false
            var outputDone = false
            var packetCounter = 0
            val progress = DecodeProgressDeadline(System.nanoTime())

            while (!outputDone) {
                // Poll abort every 32 packets (~640 ms of Opus audio) instead of on every
                // individual frame to avoid 20,000+ thread-name / lock checks per song.
                if ((packetCounter++ and 31) == 0) {
                    if (abort() || Thread.currentThread().isInterrupted) {
                        attempt.outcome = "aborted"
                        attempt.reason = "aborted"
                        return null
                    }
                    if (progress.expired(System.nanoTime())) throw DecodeStalledException()
                }
                // Every free input slot is filled, and every ready output
                // drained, before anything waits. Feeding one packet and then
                // blocking for its frame left the loop waiting on the codec's
                // latency once per 20 ms Opus frame: about 6 ms each, which is
                // most of what decoding a region cost. It only blocks now when
                // neither side could move.
                var progressed = false
                while (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(0L)
                    if (inputIndex < 0) break
                    val inputBuffer = codec.getInputBuffer(inputIndex) ?: break
                    progressed = true
                    progress.progressed(System.nanoTime())
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleSize < 0 || (sampleTimeUs in 0..Long.MAX_VALUE && sampleTimeUs > endUs)) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                        extractor.advance()
                    }
                }

                var timeout = if (progressed) 0L else TIMEOUT_US
                while (!outputDone) {
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeout)
                    if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    timeout = 0L
                    when (outputIndex) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = codec.outputFormat
                            outputRate = newFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: outputRate
                            outputChannels = newFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: outputChannels
                        }
                        MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                        else -> if (outputIndex >= 0) {
                            progress.progressed(System.nanoTime())
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                            if (bufferInfo.size > 0) {
                                if (!sawFirstSample) {
                                    actualStartSeconds = bufferInfo.presentationTimeUs / 1_000_000.0
                                    sawFirstSample = true
                                }
                                codec.getOutputBuffer(outputIndex)?.let { output ->
                                    onBuffer(output, bufferInfo, outputChannels, outputRate)
                                    attempt.frames += bufferInfo.size.toLong() / (2L * outputChannels.coerceAtLeast(1))
                                }
                                if (bufferInfo.presentationTimeUs > endUs) outputDone = true
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            if (!sawFirstSample || outputRate <= 0) {
                attempt.reason = "no_output"
                return null
            }
            attempt.outcome = "decoded"
            attempt.reason = "decoded"
            return outputRate.toDouble() to actualStartSeconds
        } catch (error: Exception) {
            attempt.reason = when (error) {
                is DecodeStalledException -> "stalled"
                is InterruptedException -> "interrupted"
                else -> "decode_error"
            }
            if (error is DecodeStalledException) throw error
            Log.w(TAG, "Region decode failed", error)
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Downmixes one 16-bit PCM output buffer to mono float in [-1, 1]. */
    private fun toMono(buffer: ByteBuffer, info: MediaCodec.BufferInfo, channels: Int): FloatArray {
        val safeChannels = max(1, channels)
        val shorts = buffer.duplicate().apply {
            order(ByteOrder.LITTLE_ENDIAN)
            position(info.offset)
            limit(info.offset + info.size)
        }.asShortBuffer()
        val frames = shorts.remaining() / safeChannels
        val mono = FloatArray(frames)
        val frame = ShortArray(safeChannels)
        for (index in 0 until frames) {
            shorts.get(frame, 0, safeChannels)
            var sum = 0
            for (value in frame) sum += value
            mono[index] = (sum / safeChannels.toFloat()) / 32768f
        }
        return mono
    }

    /**
     * Splits one 16-bit PCM output buffer into planar left/right float in
     * [-1, 1], appending each to its own accumulator.
     *
     * A mono source is widened by giving both sides the same samples, and
     * anything above two channels keeps only the first two: the model's input
     * is stereo, and a downmix of a 5.1 track would put the centre channel —
     * where the vocal usually is — into both sides at half level, which is
     * the opposite of helpful for telling a vocal apart from the bed.
     */
    private fun toStereo(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        left: MutableList<FloatArray>,
        right: MutableList<FloatArray>,
    ) {
        val safeChannels = max(1, channels)
        val shorts = buffer.duplicate().apply {
            order(ByteOrder.LITTLE_ENDIAN)
            position(info.offset)
            limit(info.offset + info.size)
        }.asShortBuffer()
        val frames = shorts.remaining() / safeChannels
        val leftChunk = FloatArray(frames)
        val rightChunk = FloatArray(frames)
        val frame = ShortArray(safeChannels)
        for (index in 0 until frames) {
            shorts.get(frame, 0, safeChannels)
            leftChunk[index] = frame[0] / 32768f
            rightChunk[index] = (if (safeChannels > 1) frame[1] else frame[0]) / 32768f
        }
        left += leftChunk
        right += rightChunk
    }

    /**
     * In-process native FFmpeg decode path (libffmpegJNI.so) for Opus/AAC/MP3/Vorbis/FLAC.
     * Outputs 32-bit float PCM directly. Returns null to fall back cleanly to MediaCodec;
     * actual backend selection and elapsed time are recorded per region, not inferred from eligibility.
     */
    @OptIn(UnstableApi::class)
    private fun decodeRawFfmpeg(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean,
        attempt: DecodeTelemetry.Attempt,
        firstTimestamp: ((Double) -> Unit)? = null,
        containerDuration: ((Double) -> Unit)? = null,
        onFloatBuffer: (ByteBuffer, Int, Int) -> Unit,
    ): Pair<Double, Double>? = atBackgroundPriority {
        decodeRawFfmpegBody(source, startSeconds, endSeconds, abort, attempt, firstTimestamp, containerDuration, onFloatBuffer)
    }

    @OptIn(UnstableApi::class)
    private fun decodeRawFfmpegBody(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean,
        attempt: DecodeTelemetry.Attempt,
        firstTimestamp: ((Double) -> Unit)? = null,
        containerDuration: ((Double) -> Unit)? = null,
        onFloatBuffer: (ByteBuffer, Int, Int) -> Unit,
    ): Pair<Double, Double>? {
        if (endSeconds <= startSeconds) {
            attempt.outcome = "skipped"
            attempt.reason = "invalid_range"
            return null
        }
        val available = runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
        if (!available) {
            attempt.outcome = "skipped"
            attempt.reason = "library_unavailable"
            return null
        }
        val extractor = MediaExtractor()
        var decoder: FfmpegAudioDecoder? = null
        try {
            extractor.setDataSource(KeepOpen(source))
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: run { attempt.reason = "no_audio_track"; return null }
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            if (containerDuration != null && format.containsKey(MediaFormat.KEY_DURATION)) {
                val us = format.getLong(MediaFormat.KEY_DURATION)
                if (us > 0) containerDuration(us / 1_000_000.0)
            }
            val mime = format.getString(MediaFormat.KEY_MIME) ?: run { attempt.reason = "missing_mime"; return null }
            if (!runCatching { FfmpegLibrary.supportsFormat(mime) }.getOrDefault(false)) {
                attempt.outcome = "skipped"
                attempt.reason = "unsupported_format"
                return null
            }

            val initData = buildList {
                for (i in 0..2) {
                    val key = "csd-$i"
                    if (!format.containsKey(key)) break
                    val buf = format.getByteBuffer(key)?.duplicate() ?: break
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    add(bytes)
                }
            }
            if ((mime == MimeTypes.AUDIO_OPUS || mime == MimeTypes.AUDIO_AAC ||
                    mime == MimeTypes.AUDIO_ALAC) && initData.isEmpty()
            ) {
                attempt.outcome = "skipped"
                attempt.reason = "missing_initialization_data"
                return null
            }
            if (mime == MimeTypes.AUDIO_VORBIS && initData.size < 2) {
                attempt.outcome = "skipped"
                attempt.reason = "missing_initialization_data"
                return null
            }

            val sampleRateHint = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 48_000
            val channelCountHint = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 2
            val maxInput = (format.intOrNull(MediaFormat.KEY_MAX_INPUT_SIZE) ?: 65_536).coerceIn(16_384, 512 * 1024)
            val media3Format = Format.Builder()
                .setSampleMimeType(mime)
                .setSampleRate(sampleRateHint)
                .setChannelCount(channelCountHint)
                .setInitializationData(initData)
                .build()

            val startUs = (startSeconds * 1_000_000).toLong()
            val endUs = if (endSeconds.isFinite()) (endSeconds * 1_000_000).toLong() else Long.MAX_VALUE
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            decoder = FfmpegAudioDecoder(media3Format, 8, 8, maxInput, /* outputFloat = */ true)
            var outputRate = sampleRateHint
            var outputChannels = channelCountHint
            var actualStartSeconds = -1.0
            var sawFirstSample = false
            var inputDone = false
            var outputDone = false
            var packetCounter = 0
            val progress = DecodeProgressDeadline(System.nanoTime())

            while (!outputDone) {
                if ((packetCounter++ and 31) == 0) {
                    if (abort() || Thread.currentThread().isInterrupted) {
                        attempt.outcome = "aborted"
                        attempt.reason = "aborted"
                        return null
                    }
                    if (progress.expired(System.nanoTime())) throw DecodeStalledException()
                }
                var progressed = false
                while (!inputDone) {
                    val inBuf = decoder.dequeueInputBuffer() ?: break
                    progressed = true
                    progress.progressed(System.nanoTime())
                    inBuf.ensureSpaceForWrite(maxInput)
                    val data = inBuf.data ?: break
                    data.clear()
                    val sampleSize = extractor.readSampleData(data, 0)
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleSize < 0 || (sampleTimeUs in 0..Long.MAX_VALUE && sampleTimeUs > endUs)) {
                        inBuf.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                        data.position(0)
                        data.limit(0)
                        decoder.queueInputBuffer(inBuf)
                        inputDone = true
                    } else {
                        data.position(0)
                        data.limit(sampleSize)
                        inBuf.timeUs = sampleTimeUs
                        decoder.queueInputBuffer(inBuf)
                        extractor.advance()
                    }
                }
                while (!outputDone) {
                    val outBuf = decoder.dequeueOutputBuffer() ?: break
                    progressed = true
                    progress.progressed(System.nanoTime())
                    try {
                        if (outBuf.isEndOfStream) {
                            outputDone = true
                        } else if (!outBuf.shouldBeSkipped) {
                            val outData = outBuf.data
                            if (outData != null && outData.remaining() > 0) {
                                if (!sawFirstSample) {
                                    actualStartSeconds = outBuf.timeUs / 1_000_000.0
                                    firstTimestamp?.invoke(actualStartSeconds)
                                    sawFirstSample = true
                                }
                                val rate = decoder.sampleRate.takeIf { it > 0 } ?: outputRate
                                val ch = decoder.channelCount.takeIf { it > 0 } ?: outputChannels
                                outputRate = rate
                                outputChannels = ch
                                val frames = outData.remaining().toLong() / (4L * ch.coerceAtLeast(1))
                                onFloatBuffer(outData, ch, rate)
                                attempt.frames += frames
                                if (outBuf.timeUs > endUs) outputDone = true
                            }
                        }
                    } finally {
                        outBuf.release()
                    }
                }
                if (!progressed && !outputDone) {
                    Thread.sleep(1L)
                }
            }
            if (!sawFirstSample || outputRate <= 0) {
                attempt.reason = "no_output"
                return null
            }
            attempt.outcome = "decoded"
            attempt.reason = "decoded"
            return outputRate.toDouble() to actualStartSeconds
        } catch (error: Exception) {
            attempt.reason = when (error) {
                is DecodeStalledException -> "stalled"
                is InterruptedException -> "interrupted"
                else -> "decode_error"
            }
            if (error is DecodeStalledException) throw error
            Log.w(TAG, "FFmpeg region decode fallback to MediaCodec", error)
            return null
        } finally {
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Downmixes one 32-bit float PCM buffer to mono float in [-1, 1]. */
    private fun toMonoFloat(buffer: ByteBuffer, channels: Int): FloatArray {
        val safeChannels = max(1, channels)
        val floats = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val frames = floats.remaining() / safeChannels
        val mono = FloatArray(frames)
        if (safeChannels == 1) {
            floats.get(mono, 0, frames)
            return mono
        }
        val interleaved = FloatArray(frames * safeChannels)
        floats.get(interleaved)
        val inv = 1f / safeChannels
        for (index in 0 until frames) {
            val base = index * safeChannels
            var sum = 0f
            for (channel in 0 until safeChannels) sum += interleaved[base + channel]
            mono[index] = sum * inv
        }
        return mono
    }

    /** Splits one 32-bit float PCM buffer into planar left/right float chunks. */
    /** One decode's interleaved buffer, reused from packet to packet. */
    private class FloatScratch {
        private var data = FloatArray(0)
        fun atLeast(size: Int): FloatArray = if (data.size >= size) data else FloatArray(size).also { data = it }
    }

    private fun toStereoFloat(
        buffer: ByteBuffer,
        channels: Int,
        left: MutableList<FloatArray>,
        right: MutableList<FloatArray>,
        scratch: FloatScratch,
    ) {
        val safeChannels = max(1, channels)
        val floats = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val frames = floats.remaining() / safeChannels
        val leftChunk = FloatArray(frames)
        val rightChunk = FloatArray(frames)
        if (safeChannels == 1) {
            floats.get(leftChunk)
            leftChunk.copyInto(rightChunk)
        } else {
            val interleaved = scratch.atLeast(frames * safeChannels)
            floats.get(interleaved, 0, frames * safeChannels)
            for (index in 0 until frames) {
                val base = index * safeChannels
                leftChunk[index] = interleaved[base]
                rightChunk[index] = interleaved[base + 1]
            }
        }
        left += leftChunk
        right += rightChunk
    }

    private fun MediaFormat.intOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null
}
