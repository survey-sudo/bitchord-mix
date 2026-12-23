package com.music.bitchord.playback.engine

import android.net.Uri
import androidx.media3.common.MediaItem
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.TapeReadStatus
import com.music.bitchord.playback.smart.TrackAnalyzer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

internal data class Tape(
    val id: String,
    val path: String,
    val asset: String,
    val frames: Long,
    val sourceKey: String = "",
    val sourceHash: String? = null,
    val canonical: Boolean = true,
) {
    val seconds get() = frames / 48000.0

    // Only the existing installer/acoustic verifier needs planar arrays. Playback
    // uses the same range directly from the mapping, including after handover.
    fun region(bounds: Pair<Double, Double>): LoopRegion? {
        val start = (bounds.first * 48000).roundToInt().coerceAtLeast(0)
        val n = minOf(frames.toInt(), (bounds.second * 48000).roundToInt()) - start
        if (n <= 0) return null
        return RandomAccessFile(path, "r").use { file ->
            val pcm = file.channel.map(FileChannel.MapMode.READ_ONLY, 4096 + 8L * start, 8L * n)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            LoopRegion(FloatArray(n) { pcm[it * 2] }, FloatArray(n) { pcm[it * 2 + 1] }, start / 48000.0, asset)
        }
    }
}

/** One decoder. A move may consume a prefix, but only complete tapes reach the planner. Native mappings
 * take shared flock leases; the evictor must acquire an exclusive lease before unlink. */
internal class TapeStore(cache: File, private val analyzer: TrackAnalyzer) {
    private val dir = File(cache, "automix/tapes")
    private val cap = TAPE_CACHE_CAP_BYTES
    private val completedPaths = ConcurrentHashMap<String, String>()

    fun get(
        id: String, uri: Uri, duration: Double, startFrame: Long,
        ready: ((Tape) -> Unit)?, abort: () -> Boolean,
        progress: ((Long) -> Unit)? = null,
        length: ((Double) -> Unit)? = null,
    ): Tape? {
        if (abort()) return null
        sweepPartials(dir)
        reapEphemeralTapes(dir, completedPaths, NativeEngine::tapeComplete, NativeEngine::tapeReap, NativeEngine::evict)
        val tapeInput = analyzer.tapeInput(id, uri, duration, abort) ?: return null
        val (copy, asset, streaming) = tapeInput
        dir.mkdirs()

        val key = tapeKeyBytes(id, asset, copy.key)
        val keyHex = tapeKeyHex(key)
        // The path is also the deck identity. Do not rename or truncate a published mapping.
        val target = if (streaming) File(dir, "$TAPE_LIVE_PREFIX$keyHex.pcm") else File(dir, "$keyHex.pcm")
        if (!streaming) {
            if (target.exists()) {
                val complete = NativeEngine.tapeComplete(target.path)
                if (complete > 0) {
                    target.setLastModified(System.currentTimeMillis())
                    return Tape(id, target.path, asset, complete, copy.key, tapeInput.sourceHash, tapeInput.canonical)
                }
                if (!NativeEngine.tapeReap(target.path)) return null
            }
            completedPaths[keyHex]?.let { aliasPath ->
                val alias = File(aliasPath)
                val complete = if (alias.exists()) NativeEngine.tapeComplete(alias.path) else 0L
                if (complete > 0) {
                    alias.setLastModified(System.currentTimeMillis())
                    return Tape(id, alias.path, asset, complete, copy.key, tapeInput.sourceHash, tapeInput.canonical)
                }
                completedPaths.remove(keyHex, aliasPath)
            }
        }

        val path = target.path
        val input = copy.open() ?: return null
        var handle = 0L
        var keep = false
        var published = false
        var written = 0L
        var overflowed = false
        var inputClosed = false
        try {
            // An extra MediaExtractor pass over a live source would open the network twice.
            var containerSeconds = if (streaming) null else AudioDecoder.containerDurationSeconds(input)
            containerSeconds?.let { length?.invoke(it) }
            val hintSeconds = containerSeconds ?: duration
            val capacity = reserveCapacity(hintSeconds, streaming, target) ?: return null
            val expected = if (hintSeconds.isFinite() && hintSeconds > 0.0) (hintSeconds * TAPE_SAMPLE_RATE).toLong() else 0L
            if (abort()) return null
            handle = NativeEngine.tapeCreate(path, capacity, key)
            if (handle == 0L) return null
            val decodeAbort = { abort() || overflowed }
            fun writer() = TapePcmWriter { stereo, n ->
                if (n <= 0) return@TapePcmWriter
                if (overflowed || n.toLong() > capacity - written || !NativeEngine.tapeAppend(handle, stereo, n)) {
                    overflowed = true
                    throw TapeOverflowException()
                }
                written += n
                progress?.invoke(written)
                // Keep equal to kPrebufferFrames (engine_jni.cpp), which must cover the native render-ahead ring.
                if (!published && ready != null && written - startFrame >= 24000 && !decodeAbort()) {
                    published = true
                    ready(Tape(id, path, asset, maxOf(expected, written), copy.key, tapeInput.sourceHash, tapeInput.canonical))
                }
            }
            var pcm = writer()
            val ok = AudioDecoder.decodeTape(input, id, hintSeconds, decodeAbort, {
                // A second decoder can have different timestamps/samples. Never splice
                // it onto a prefix already delivered to the speakers.
                check(!published) { "decoder changed after tape publication" }
                NativeEngine.tapeClose(handle, false)
                handle = 0L
                handle = NativeEngine.tapeCreate(path, capacity, key)
                check(handle != 0L)
                written = 0L
                pcm = writer()
            }, containerDuration = { containerSeconds = it; length?.invoke(it) }) { l, r, rate -> pcm.append(l, r, rate) }
            if (!ok || overflowed || abort()) return null
            try {
                pcm.finish()
            } catch (_: TapeOverflowException) {
                overflowed = true
                return null
            }
            // Close before inspecting cache completion so CacheDataSource commits its final
            // span and content length, then verify no IO/interrupted failure occurred.
            inputClosed = true
            input.close()
            val readFailed = (input as? TapeReadStatus)?.readFailure != null
            if (!validTapeLength(written, containerSeconds, duration)) {
                android.util.Log.w("BitChordEngine", "short_tape frames=$written container=$containerSeconds hint=$duration")
                return null
            }
            if (readFailed || overflowed || abort() ||
                (!streaming && !analyzer.assetVersionStillMatches(id, tapeInput)) ||
                !NativeEngine.tapeFinish(handle, written)
            ) return null
            keep = true
            // Release writer lease before promoting an unpublished live file.
            NativeEngine.tapeClose(handle, true)
            handle = 0L
            if (!streaming) {
                return Tape(id, path, asset, written, copy.key, tapeInput.sourceHash, tapeInput.canonical)
            }
            val finalized = finalizeLiveTape(
                dir = dir,
                id = id,
                copyKey = copy.key,
                ephemeralFile = target,
                ephemeralAsset = asset,
                written = written,
                published = published,
                stableIdentity = analyzer.completedTapeIdentity(id, tapeInput),
                completedPaths = completedPaths,
                tapeComplete = NativeEngine::tapeComplete,
                tapeReap = NativeEngine::tapeReap,
                evict = NativeEngine::evict,
            )
            return Tape(id, finalized.path, finalized.asset, finalized.frames, copy.key, finalized.sourceHash, tapeInput.canonical)
        } finally {
            if (!inputClosed) runCatching { input.close() }
            if (handle != 0L) NativeEngine.tapeClose(handle, keep)
        }
    }

    private companion object {
        private var swept = false

        /** First use in this process: no decode of ours can be running yet, so every `.part`
         * and prior-process `live-*.pcm` is orphaned and would otherwise count against the cap. */
        @Synchronized fun sweepPartials(dir: File) {
            if (swept) return
            swept = true
            dir.listFiles { file ->
                file.extension == "part" || (file.name.startsWith(TAPE_LIVE_PREFIX) && file.extension == "pcm")
            }?.forEach { it.delete() }
        }
    }

    private fun reserveCapacity(hintSeconds: Double, streaming: Boolean, exclude: File): Long? {
        val desiredCap = planTapeCapacityFrames(hintSeconds, streaming, cap, cap) ?: return null
        val desiredBytes = TAPE_HEADER_BYTES + desiredCap * TAPE_FRAME_BYTES
        val files = dir.listFiles().orEmpty().filter { it != exclude }.sortedBy { it.lastModified() }
        var used = files.sumOf { it.length() }
        for (file in files) {
            if (used + desiredBytes <= cap) break
            val size = file.length()
            if (file.extension == "pcm" && NativeEngine.evict(file.path)) {
                used -= size
                completedPaths.entries.removeIf { it.value == file.path }
            }
        }
        val available = (cap - used).coerceAtLeast(0L)
        return planTapeCapacityFrames(hintSeconds, streaming, available, cap)
    }

}

/** Keep the same integer-second phase and overlapping input as whole-tape decoding.
 * Emit the available half seconds early, leaving a guard for the 32-zero-crossing
 * kernel. The final window still uses the original resampler's exact output length.
 * [emit] gets interleaved stereo and its frame count, in a buffer that is reused: read it before returning. */
internal class TapePcmWriter(private val emit: (FloatArray, Int) -> Unit) {
    private val packet = FloatArray(STEP * 2)
    private val stereo by lazy { Array(2) { FloatArray(STEP) } }
    private lateinit var channels: Array<FloatArray>
    private var rate = 0
    private var size = 0
    private var prefix = 0

    fun append(left: FloatArray, right: FloatArray, hz: Int) {
        require(hz in 1000..768000 && left.size == right.size)
        if (rate == 0) {
            rate = hz
            if (hz != 48000) channels = Array(2) { FloatArray(3 * hz) }
        }
        require(hz == rate)
        if (rate == 48000) {
            for (from in left.indices step STEP) interleave(left, right, from, minOf(STEP, left.size - from))
            return
        }
        var pos = 0
        while (pos < left.size) {
            val n = minOf(left.size - pos, 3 * rate - size)
            left.copyInto(channels[0], size, pos, pos + n)
            right.copyInto(channels[1], size, pos, pos + n)
            size += n
            pos += n
            val guard = maxOf(64, rate / 100)
            val end = ((size - guard).coerceAtLeast(0) * 2 / rate) * 24000
            if (end > prefix) write(end)
            if (size == 3 * rate) {
                channels.forEach { it.copyInto(it, 0, rate) }
                size -= rate
                prefix -= 48000
            }
        }
    }

    fun finish() { if (size > 0) write(null) }

    private fun write(until: Int?) {
        while (until == null || prefix < until) {
            var made = 0
            for (c in 0..1) made =
                MelSpectrogram.resampleRange(channels[c], size, rate.toDouble(), 48000.0, prefix, stereo[c])
            // Every early prefix ends on a whole step, so only the last window comes up short.
            check(until == null || made == STEP)
            if (made == 0) return
            interleave(stereo[0], stereo[1], 0, made)
            prefix += made
        }
    }

    private fun interleave(l: FloatArray, r: FloatArray, from: Int, frames: Int) {
        for (i in 0 until frames) {
            packet[2 * i] = l[from + i]
            packet[2 * i + 1] = r[from + i]
        }
        emit(packet, frames)
    }

    private companion object { const val STEP = 24000 }
}

/** Seconds the tape decoder should expect for [item]: its metadata, else the `d` query hint, else unknown. */
internal fun tapeDurationSeconds(item: MediaItem): Double {
    val uri = item.localConfiguration?.uri
    return item.mediaMetadata.durationMs?.takeIf { it > 0 }?.div(1000.0)
        ?: runCatching { uri?.getQueryParameter("d")?.toDoubleOrNull() }.getOrNull() ?: 0.0
}

/**
 * No network access during entry checks. Cached and local sources remain preferred.
 * [streamAllowed] false accepts only a complete local or cached copy: used for an item whose tape
 * already failed after entry, so its stream is not tried again until the copy has finished caching.
 */
internal fun TrackAnalyzer.tapeRefusal(item: MediaItem, streamAllowed: Boolean = true): String? {
    val uri = item.localConfiguration?.uri ?: return "no_uri"
    return try {
        val input = tapeInput(item.mediaId, uri, tapeDurationSeconds(item), forPreflight = true)
        when {
            input == null -> "no_playable_source"
            input.streaming && !streamAllowed -> "stream_failed_earlier"
            else -> null
        }
    } catch (e: Exception) {
        android.util.Log.w("BitChordEngine", "Tape preflight failed", e)
        "source_probe_failed"
    }
}

internal const val TAPE_SAMPLE_RATE = 48_000L
internal const val TAPE_HEADER_BYTES = 4096L
internal const val TAPE_FRAME_BYTES = 8L
internal const val TAPE_CACHE_CAP_BYTES = 600_000_000L
internal const val TAPE_LIVE_PREFIX = "live-"

/** A positive sample rate is not proof that the extractor reached the real end.
 * Allow 250 ms of container padding. When only a queue hint exists, reject gross
 * truncation but tolerate ordinary metadata drift. Never cap longer decodes. */
internal fun validTapeLength(frames: Long, containerSeconds: Double?, hintSeconds: Double): Boolean {
    if (frames <= 0) return false
    val exact = containerSeconds?.takeIf { it.isFinite() && it > 0.0 }
    if (exact != null) return frames >= (exact * TAPE_SAMPLE_RATE).toLong() - 12000L
    return !hintSeconds.isFinite() || hintSeconds <= 0.0 || frames >= (hintSeconds * 0.9 * TAPE_SAMPLE_RATE).toLong()
}

internal class TapeOverflowException : RuntimeException("Tape capacity exceeded")

internal fun tapeKeyBytes(id: String, asset: String, copyKey: String): ByteArray =
    MessageDigest.getInstance("SHA-256")
        .digest("v1:AudioDecoder1:48000:$id:$asset:$copyKey".toByteArray())

internal fun tapeKeyHex(key: ByteArray): String = key.joinToString("") { "%02x".format(it) }

/**
 * Computes a bounded non-sparse capacity for a tape decode within [capBytes].
 * Duration metadata is only a hint: reserves headroom beyond the hint (or a bounded
 * default when missing) clamped to [availableBytes] after LRU eviction of unlocked tapes.
 */
internal fun planTapeCapacityFrames(
    hintSeconds: Double,
    streaming: Boolean,
    availableBytes: Long,
    capBytes: Long = TAPE_CACHE_CAP_BYTES,
): Long? {
    if (hintSeconds.isInfinite()) return null
    val maxCapFrames = ((capBytes - TAPE_HEADER_BYTES) / TAPE_FRAME_BYTES).coerceAtLeast(0L)
    val maxAvailFrames = (minOf(availableBytes, capBytes) - TAPE_HEADER_BYTES) / TAPE_FRAME_BYTES
    if (maxAvailFrames <= 0L) return null
    val validHint = hintSeconds.isFinite() && hintSeconds > 0.0
    val desiredFrames: Long
    val minFrames: Long
    if (validHint) {
        val hintFramesDouble = hintSeconds * TAPE_SAMPLE_RATE
        if (!hintFramesDouble.isFinite() || hintFramesDouble > maxCapFrames.toDouble()) return null
        val hintFrames = hintFramesDouble.toLong().coerceAtLeast(1L)
        val headroom = if (streaming) {
            maxOf(hintFrames / 2L, 120L * TAPE_SAMPLE_RATE)
        } else {
            maxOf(hintFrames / 10L, 30L * TAPE_SAMPLE_RATE)
        }
        desiredFrames = minOf(maxCapFrames, hintFrames + headroom)
        minFrames = minOf(maxCapFrames, hintFrames + 2L * TAPE_SAMPLE_RATE)
    } else {
        desiredFrames = minOf(maxCapFrames, 12L * 60L * TAPE_SAMPLE_RATE)
        minFrames = minOf(maxCapFrames, 4L * 60L * TAPE_SAMPLE_RATE)
    }
    if (maxAvailFrames < minFrames) return null
    return minOf(desiredFrames, maxAvailFrames)
}

internal data class FinalizedLiveTape(
    val path: String,
    val asset: String,
    val frames: Long,
    val sourceHash: String?,
)

/**
 * Transitions a cleanly finished live tape to its stable versioned identity without ever
 * renaming a published deck path or aliasing an incomplete/evicted cache revision.
 */
internal fun finalizeLiveTape(
    dir: File,
    id: String,
    copyKey: String,
    ephemeralFile: File,
    ephemeralAsset: String,
    written: Long,
    published: Boolean,
    stableIdentity: TrackAnalyzer.CompletedTapeIdentity?,
    completedPaths: ConcurrentHashMap<String, String>,
    tapeComplete: (String) -> Long,
    tapeReap: (String) -> Boolean,
    evict: (String) -> Boolean,
): FinalizedLiveTape {
    if (stableIdentity == null) {
        return FinalizedLiveTape(ephemeralFile.path, ephemeralAsset, written, null)
    }
    val stableKeyHex = tapeKeyHex(tapeKeyBytes(id, stableIdentity.asset, copyKey))
    if (published) {
        completedPaths[stableKeyHex] = ephemeralFile.path
        return FinalizedLiveTape(ephemeralFile.path, stableIdentity.asset, written, stableIdentity.sourceHash)
    }
    val stableTarget = File(dir, "$stableKeyHex.pcm")
    if (stableTarget.exists()) {
        val existing = tapeComplete(stableTarget.path)
        if (existing > 0) {
            stableTarget.setLastModified(System.currentTimeMillis())
            evict(ephemeralFile.path)
            return FinalizedLiveTape(stableTarget.path, stableIdentity.asset, existing, stableIdentity.sourceHash)
        }
        if (!tapeReap(stableTarget.path)) {
            // The current path can still belong to another decoder or reader.
            return FinalizedLiveTape(ephemeralFile.path, stableIdentity.asset, written, stableIdentity.sourceHash)
        }
    }
    // renameTo can overwrite a reader's path if a concurrent creator wins the race.
    // A same-directory link publishes atomically only if the stable name is free.
    val linked = try {
        Files.createLink(stableTarget.toPath(), ephemeralFile.toPath())
        true
    } catch (_: java.io.IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }
    if (linked) {
        ephemeralFile.delete()
        stableTarget.setLastModified(System.currentTimeMillis())
        return FinalizedLiveTape(stableTarget.path, stableIdentity.asset, written, stableIdentity.sourceHash)
    }
    completedPaths[stableKeyHex] = ephemeralFile.path
    return FinalizedLiveTape(ephemeralFile.path, stableIdentity.asset, written, stableIdentity.sourceHash)
}

/**
 * Evicts the tape files no engine maps from the page cache. This gives the phone memory back but does not
 * change this app's PSS, which counts mapped pages only: those ("Other mmap") are released by the engine
 * itself, see [EngineOutput.releaseIdleTapes]. A mapped tape is skipped here, because evicting the whole
 * file would drop the seconds read ahead of a paused playhead. Files are never unlinked or truncated.
 * Returns files attempted.
 */
internal fun dropAllTapePageCaches(
    dir: File,
    drop: (String) -> Boolean = { NativeEngine.tapeEvictUnmapped(it) },
): Int {
    val files = dir.listFiles { file -> file.extension == "pcm" } ?: return 0
    for (file in files) runCatching { drop(file.path) }
    return files.size
}

internal fun reapEphemeralTapes(
    dir: File,
    completedPaths: ConcurrentHashMap<String, String>,
    tapeComplete: (String) -> Long,
    tapeReap: (String) -> Boolean,
    evict: (String) -> Boolean,
) {
    val referenced = completedPaths.values.toSet()
    dir.listFiles { file -> file.name.startsWith(TAPE_LIVE_PREFIX) && file.extension == "pcm" }
        ?.forEach { file ->
            if (file.path !in referenced) {
                if (!evict(file.path)) tapeReap(file.path)
            } else if (tapeComplete(file.path) <= 0) {
                if (tapeReap(file.path)) completedPaths.entries.removeIf { it.value == file.path }
            }
        }
}
