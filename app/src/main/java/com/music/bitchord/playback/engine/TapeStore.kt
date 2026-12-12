package com.music.bitchord.playback.engine

import android.net.Uri
import androidx.media3.common.MediaItem
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.TrackAnalyzer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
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

/** Serialized by the decode worker. Only completed files become visible. Native mappings
 * take shared flock leases; the evictor must acquire an exclusive lease before unlink. */
internal class TapeStore(cache: File, private val analyzer: TrackAnalyzer) {
    private val dir = File(cache, "automix/tapes")
    private val cap = 600_000_000L

    fun get(id: String, uri: Uri, duration: Double, abort: () -> Boolean): Tape? {
        if (abort()) return null
        sweepPartials(dir)
        val asset = analyzer.loopAssetVersion(id, uri) ?: return null
        val copy = analyzer.tapeCopy(id, uri, duration) ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest("v1:AudioDecoder1:48000:$id:$asset:${copy.key}".toByteArray())
        dir.mkdirs()
        val target = File(dir, key.joinToString("") { "%02x".format(it) } + ".pcm")
        if (!target.exists()) {
            val temp = File.createTempFile("decode-", ".part", dir)
            try {
                copy.open()?.use { input ->
                    val seconds = AudioDecoder.containerDurationSeconds(input) ?: duration
                    if (seconds <= 0 || !reserve((seconds * 384000).toLong() + 4096, temp)) return null
                    RandomAccessFile(temp, "rw").use { file ->
                        var writer = Writer(file)
                        val ok = AudioDecoder.decodeTape(input, id, seconds, abort, {
                            file.setLength(0)
                            writer = Writer(file)
                        }) { l, r, rate -> writer.append(l, r, rate) }
                        if (!ok || abort()) return null
                        writer.finish()
                        val frames = (file.length() - 4096) / 8
                        if (frames <= 0 || frames < (seconds - 0.25) * 48000 || !reserve(file.length(), temp)) return null
                        val header = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
                        header.put("BCTAPE01".toByteArray()).putInt(1).putInt(48000).putInt(2).putInt(32)
                        header.putLong(frames).put(key).putLong(frames) // aligned watermark at byte 64
                        file.seek(0)
                        file.write(header.array())
                    }
                } ?: return null
                if (abort() || analyzer.loopAssetVersion(id, uri) != asset || !temp.renameTo(target)) return null
            } finally { temp.delete() }
        }
        target.setLastModified(System.currentTimeMillis())
        return Tape(id, target.path, asset, (target.length() - 4096) / 8)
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

    // Resample at integer-second phase boundaries. One second of overlap on either
    // side keeps the shared sinc kernel away from artificial block edges.
    private class Writer(private val file: RandomAccessFile) {
        private lateinit var channels: Array<FloatArray>
        private var rate = 0
        private var size = 0
        private var prefix = 0
        init { file.seek(4096) }
        fun append(left: FloatArray, right: FloatArray, hz: Int) {
            if (rate == 0) {
                rate = hz
                channels = Array(2) { FloatArray(3 * rate) }
            }
            require(hz == rate && hz > 0)
            var pos = 0
            while (pos < left.size) {
                val n = minOf(left.size - pos, 3 * rate - size)
                left.copyInto(channels[0], size, pos, pos + n)
                right.copyInto(channels[1], size, pos, pos + n)
                size += n
                pos += n
                if (size == 3 * rate) {
                    write(false)
                    channels.forEach { it.copyInto(it, 0, rate) }
                    size -= rate
                    prefix = 48000
                }
            }
        }
        fun finish() = write(true)
        private fun write(last: Boolean) {
            val stereo = channels.map {
                val samples = if (last) it.copyOf(size) else it
                if (rate == 48000) samples else checkNotNull(MelSpectrogram.resample(samples, rate.toDouble(), 48000.0))
            }
            val end = if (last) stereo[0].size else 96000
            val bytes = ByteBuffer.allocate(8 * (end - prefix)).order(ByteOrder.LITTLE_ENDIAN)
            for (i in prefix until end) bytes.putFloat(stereo[0][i]).putFloat(stereo[1][i])
            file.write(bytes.array())
        }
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
