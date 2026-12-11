package com.music.bitchord.playback.djmix.prep

import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.djmix.StemWindowPlanner.Companion.sliceLoopRegion
import com.music.bitchord.playback.djmix.StemWindowPlanner.Companion.sliceStemSet
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.StemMath
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import java.io.Closeable
import kotlin.math.roundToLong

/**
 * PCM/stems belong to track windows, not plans. Replanning only releases leases; it never
 * invalidates decoded audio. Arrays are immutable after admission and shared by reference.
 * The LRU budget evicts only unleased entries. In-flight build leases may exceed the budget;
 * closing the last lease immediately reapplies it.
 */
internal class CanonicalResourceCache(private val maxBytes: Long = 128L * 1024L * 1024L) {
    private data class Key(val trackId: String, val sampleRate: Int, val startFrame: Long, val endFrame: Long, val stems: Boolean,
        val kinds: Set<StemKind> = emptySet(), val dryFingerprint: Long? = null)
    private class Entry(val key: Key, val value: Any, val bytes: Long, val dry: LoopRegion?, var pins: Int = 0)
    private val entries = LinkedHashMap<Key, Entry>(16, .75f, true)
    private var bytes = 0L

    private fun pcmKey(id: String, rate: Int, pcm: LoopRegion) = Key(id, rate,
        (pcm.start * rate).roundToLong(), (pcm.start * rate).roundToLong() + pcm.left.size, false)
    private fun stemKey(id: String, stems: StemSet, dry: LoopRegion? = null) = Key(id, stems.sampleRate,
        (stems.regionStartSec * stems.sampleRate).roundToLong(),
        (stems.regionStartSec * stems.sampleRate).roundToLong() + stems.frames, true,
        stems.left.keys.intersect(stems.right.keys), dry?.let { StemMath.fingerprint(it.left, it.right) })

    private fun retain(key: Key, value: Any, size: Long, dry: LoopRegion? = null): Entry =
        entries[key] ?: Entry(key, value, size, dry).also {
        entries[key] = it
        bytes += size
    }

    @Synchronized fun putPcm(id: String, rate: Int, pcm: LoopRegion) {
        if (rate <= 0 || !pcm.start.isFinite() || pcm.left.isEmpty() || pcm.left.size != pcm.right.size) return
        retain(pcmKey(id, rate, pcm), pcm, (pcm.left.size.toLong() + pcm.right.size) * 4)
        trim()
    }

    @Synchronized fun pcm(id: String, rate: Int, start: Double, end: Double): LoopRegion? {
        val entry = entries.values.firstOrNull { e ->
            !e.key.stems && e.key.trackId == id && e.key.sampleRate == rate &&
                (e.value as LoopRegion).let { it.start <= start + 1e-9 && it.start + it.left.size.toDouble() / rate >= end - 1e-9 }
        } ?: return null
        entries[entry.key] // touch the containing resource, not a duplicate slice
        return sliceLoopRegion(entry.value as LoopRegion, rate, start, end)
    }

    @Synchronized fun putStems(id: String, stems: StemSet, dry: LoopRegion? = null) {
        if (dry != null && (dry.left.size != stems.frames || dry.right.size != stems.frames ||
                (dry.start * stems.sampleRate).roundToLong() != (stems.regionStartSec * stems.sampleRate).roundToLong())) return
        retain(stemKey(id, stems, dry), stems, stemBytes(stems) + (dry?.left?.size?.toLong() ?: 0L) * 8, dry)
        trim()
    }

    /** Only a matching dry asset and a complete set can supply the requested stereo window. */
    @Synchronized fun stems(id: String, rate: Int, dry: LoopRegion, requiredKinds: Collection<StemKind>): StemSet? {
        if (rate <= 0 || !dry.start.isFinite() || dry.left.isEmpty() || dry.left.size != dry.right.size) return null
        val start = (dry.start * rate).roundToLong()
        val end = start + dry.left.size
        val entry = entries.values.firstOrNull { e ->
            val key = e.key
            val stored = e.dry
            if (!key.stems || key.trackId != id || key.sampleRate != rate || stored == null ||
                key.startFrame > start || key.endFrame < end || !key.kinds.containsAll(requiredKinds)) false
            else {
                val set = e.value as StemSet
                val offset = (start - key.startFrame).toInt()
                requiredKinds.all { set.left[it]?.size == set.frames && set.right[it]?.size == set.frames } &&
                    dry.left.indices.all { i -> dry.left[i].toRawBits() == stored.left[offset + i].toRawBits() &&
                        dry.right[i].toRawBits() == stored.right[offset + i].toRawBits() }
            }
        } ?: return null
        entries[entry.key]
        return sliceStemSet(entry.value as StemSet, dry.start, dry.start + dry.left.size.toDouble() / rate)
    }

    @Synchronized fun mayHaveStems(id: String, rate: Int, kinds: Collection<StemKind>): Boolean = entries.values.any {
        it.dry != null && it.key.trackId == id && it.key.sampleRate == rate && it.key.kinds.containsAll(kinds)
    }

    /** Zero-allocation stem containment probe; does not slice arrays or mutate LRU order. */
    @Synchronized fun hasStems(
        id: String,
        rate: Int,
        start: Double,
        end: Double,
        requiredKinds: Collection<StemKind> = emptyList(),
    ): Boolean {
        if (rate <= 0 || !start.isFinite() || !end.isFinite() || end <= start) return false
        return entries.values.any { e ->
            e.key.stems && e.key.trackId == id && e.key.sampleRate == rate &&
                (e.value as StemSet).let { s ->
                    s.regionStartSec <= start + 1e-9 &&
                        s.regionStartSec + s.frames.toDouble() / rate >= end - 1e-9 &&
                        requiredKinds.all { k -> s.left[k]?.size == s.frames && s.right[k]?.size == s.frames }
                }
        }
    }

    /** Frame-indexed zero-allocation containment check matching [Key] coordinates. */
    @Synchronized fun hasStems(
        trackId: String,
        sampleRate: Int,
        startFrame: Long,
        endFrame: Long,
        requiredKinds: Collection<StemKind> = emptyList(),
    ): Boolean {
        if (sampleRate <= 0 || endFrame <= startFrame) return false
        return hasStems(
            trackId,
            sampleRate,
            startFrame.toDouble() / sampleRate,
            endFrame.toDouble() / sampleRate,
            requiredKinds,
        )
    }

    /** A build owns this non-null resource snapshot until native construction has ended. */
    internal class Lease internal constructor(
        val outPcm: LoopRegion,
        val inPcm: LoopRegion,
        val outStems: StemSet?,
        val inStems: StemSet?,
        private val release: () -> Unit,
    ) : Closeable {
        private var closed = false
        @Synchronized override fun close() {
            if (!closed) { closed = true; release() }
        }
    }

    @Synchronized fun lease(pair: PreparedPair): Lease? {
        val out = pair.outRegion ?: return null
        val incoming = pair.inRegion ?: return null
        if (pair.sampleRate <= 0) return null
        val outEntry = retain(pcmKey(pair.outId, pair.sampleRate, out), out, (out.left.size.toLong() + out.right.size) * 4)
        val inEntry = retain(pcmKey(pair.inId, pair.sampleRate, incoming), incoming, (incoming.left.size.toLong() + incoming.right.size) * 4)
        val outStemEntry = pair.outStems?.let { retain(stemKey(pair.outId, it), it, stemBytes(it)) }
        val inStemEntry = pair.inStems?.let { retain(stemKey(pair.inId, it), it, stemBytes(it)) }
        val pinned = listOfNotNull(outEntry, inEntry, outStemEntry, inStemEntry).distinct()
        pinned.forEach { it.pins++ }
        trim()
        // A geometry-keyed cache entry may still be Stage A. The admitted snapshot, not that
        // entry, owns the exact stem buffers for this build.
        return Lease(out, incoming, pair.outStems, pair.inStems) {
            synchronized(this) { pinned.forEach { it.pins-- }; trim() }
        }
    }

    @Synchronized fun byteCount(): Long = bytes
    @Synchronized fun clearUnleased() {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.pins == 0) { bytes -= entry.bytes; iterator.remove() }
        }
    }

    private fun trim() {
        val iterator = entries.values.iterator()
        while (bytes > maxBytes.coerceAtLeast(0) && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.pins == 0) { bytes -= entry.bytes; iterator.remove() }
        }
    }

    private fun stemBytes(stems: StemSet): Long =
        (stems.left.values.sumOf { it.size.toLong() } + stems.right.values.sumOf { it.size.toLong() }) * 4
}
