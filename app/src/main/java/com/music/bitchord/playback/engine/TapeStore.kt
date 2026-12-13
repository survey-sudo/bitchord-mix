package com.music.bitchord.playback.engine

import android.net.Uri
import androidx.media3.common.MediaItem
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.TrackAnalyzer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.roundToInt

internal data class Tape(val id: String, val path: String, val asset: String, val frames: Long) {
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
    private val cap = 600_000_000L

    fun get(
        id: String, uri: Uri, duration: Double, startFrame: Long,
        ready: ((Tape) -> Unit)?, abort: () -> Boolean,
    ): Tape? {
        if (abort()) return null
        sweepPartials(dir)
        val asset = analyzer.loopAssetVersion(id, uri) ?: return null
        val copy = analyzer.tapeCopy(id, uri, duration) ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest("v1:AudioDecoder1:48000:$id:$asset:${copy.key}".toByteArray())
        dir.mkdirs()
        // The path is also the deck identity. Do not rename or truncate a published mapping.
        val target = File(dir, key.joinToString("") { "%02x".format(it) } + ".pcm")
        val path = target.path
        if (target.exists()) {
            val complete = NativeEngine.tapeComplete(path)
            if (complete > 0) {
                target.setLastModified(System.currentTimeMillis())
                return Tape(id, path, asset, complete)
            }
            if (!NativeEngine.tapeReap(path)) return null
        }
        val input = copy.open() ?: return null
        return input.use {
            val seconds = AudioDecoder.containerDurationSeconds(input) ?: duration
            if (!seconds.isFinite() || seconds <= 0 || seconds > cap / 384000.0) return null
            val expected = (seconds * 48000).toLong()
            // decodeTape asks for one second beyond the container length. Reserve that
            // space plus a packet of headroom; this is a mapping limit, not a sparse file.
            val capacity = expected + 96000L
            if (abort() || !reserve(4096 + capacity * 8, target)) return null
            var handle = NativeEngine.tapeCreate(path, capacity, key)
            if (handle == 0L) return null
            var keep = false
            var published = false
            var written = 0L
            fun writer() = TapePcmWriter { stereo ->
                val n = stereo.size / 2
                check(NativeEngine.tapeAppend(handle, stereo, n))
                written += n
                if (!published && ready != null && written - startFrame >= 24000 && !abort()) {
                    published = true
                    ready(Tape(id, path, asset, maxOf(expected, written)))
                }
            }
            try {
                var pcm = writer()
                val ok = AudioDecoder.decodeTape(input, id, seconds, abort, {
                    // A second decoder can have different timestamps/samples. Never splice
                    // it onto a prefix already delivered to the speakers.
                    check(!published) { "decoder changed after tape publication" }
                    NativeEngine.tapeClose(handle, false)
                    handle = 0L
                    handle = NativeEngine.tapeCreate(path, capacity, key)
                    check(handle != 0L)
                    written = 0L
                    pcm = writer()
                }) { l, r, rate -> pcm.append(l, r, rate) }
                if (!ok || abort()) return null
                pcm.finish()
                if (written <= 0 || written < expected - 12000 || abort() ||
                    analyzer.loopAssetVersion(id, uri) != asset || !NativeEngine.tapeFinish(handle, written)) return null
                keep = true
                Tape(id, path, asset, written)
            } finally {
                if (handle != 0L) NativeEngine.tapeClose(handle, keep)
            }
        }
    }

    private companion object {
        private var swept = false

        /** First use in this process: no decode of ours can be running yet, so every `.part` is
         * left over from a crash and would otherwise count against the cap forever. */
        @Synchronized fun sweepPartials(dir: File) {
            if (swept) return
            swept = true
            dir.listFiles { file -> file.extension == "part" }?.forEach { it.delete() }
        }
    }

    private fun reserve(bytes: Long, temp: File): Boolean {
        if (bytes > cap) return false
        val files = dir.listFiles().orEmpty().filter { it != temp }.sortedBy { it.lastModified() }
        var used = files.sumOf { it.length() }
        for (file in files) {
            if (used + bytes <= cap) break
            val size = file.length()
            if (file.extension == "pcm" && NativeEngine.evict(file.path)) used -= size
        }
        return used + bytes <= cap
    }

}

/** Keep the same integer-second phase and overlapping input as whole-tape decoding.
 * Emit the available half seconds early, leaving a guard for the 32-zero-crossing
 * kernel. The final window still uses the original resampler's exact output length. */
internal class TapePcmWriter(private val emit: (FloatArray) -> Unit) {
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
            if (left.isNotEmpty()) interleave(left, right, 0, left.size)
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
        val stereo = channels.map {
            checkNotNull(MelSpectrogram.resample(it.copyOf(size), rate.toDouble(), 48000.0))
        }
        val end = until ?: stereo[0].size
        if (end > prefix) interleave(stereo[0], stereo[1], prefix, end)
        prefix = end
    }

    private fun interleave(l: FloatArray, r: FloatArray, from: Int, end: Int) {
        val data = FloatArray((end - from) * 2)
        for (i in from until end) {
            data[2 * (i - from)] = l[i]
            data[2 * (i - from) + 1] = r[i]
        }
        emit(data)
    }
}

/** Seconds the tape decoder should expect for [item]: its metadata, else the `d` query hint, else unknown. */
internal fun tapeDurationSeconds(item: MediaItem): Double {
    val uri = item.localConfiguration?.uri
    return item.mediaMetadata.durationMs?.takeIf { it > 0 }?.div(1000.0)
        ?: runCatching { uri?.getQueryParameter("d")?.toDoubleOrNull() }.getOrNull() ?: 0.0
}

/** Why a tape cannot be produced for [item] now, or null when it can: a local file or a completely
 * cached rendition. Blocking (hashes and cache lookups): call off the main thread. */
internal fun TrackAnalyzer.tapeRefusal(item: MediaItem): String? {
    val uri = item.localConfiguration?.uri ?: return "no_uri"
    if (loopAssetVersion(item.mediaId, uri) == null) return "no_asset_version"
    if (tapeCopy(item.mediaId, uri, tapeDurationSeconds(item)) == null) return "no_complete_source"
    return null
}
