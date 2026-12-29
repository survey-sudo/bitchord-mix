/*
 * AUTOMIX-V2(B): bounded memory + disk cache of separated regions.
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
 */

package com.music.bitchord.playback.smart

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Separated regions keyed by track id + model tag + sample rate + region (start sample, frames).
 *
 * Only VOCALS, DRUMS and BASS are stored (VOCALS alone for 2-stem sets). OTHER is rebuilt on
 * every hit as `dry - VOCALS - DRUMS - BASS` from the caller's own dry audio, so a hit is always
 * exactly mixture-consistent with what the caller is about to play, even after 16-bit disk
 * quantisation.
 *
 * A request is served by any cached region of the same track/tag/rate that *contains* it, so a
 * region separated ahead of time (prefetch) also serves the slightly shorter or later window the
 * loop mix finally decodes. Containment is checked against probe samples of the cached dry, so a
 * re-decode that landed even one sample elsewhere is a miss, never misaligned stems.
 *
 * Memory: an LRU bounded by [memoryBudget] bytes. Stems are held in RAM as `int16` plus one
 * `float` scale per channel (the same representation the native renderer and the disk cache use),
 * so a cached region costs 2 bytes per sample instead of 4 — half the previous footprint. Disk:
 * one file per region in [directory], oldest evicted past [diskBudget] bytes. All methods are
 * thread-safe; disk I/O happens on the caller's (worker) thread.
 */
class StemCache(
    private val directory: () -> File?,
    private val memoryBudget: () -> Long = { AutomixV2Stems.memoryCacheBytes },
    private val diskBudget: () -> Long = { AutomixV2Stems.diskCacheBytes },
) {
    data class Key(
        val trackId: String,
        val tag: String,
        val sampleRate: Int,
        val startSample: Long,
        val frames: Int,
    )

    private class Entry(
        val key: Key,
        val stemCount: Int,
        val confidence: Float,
        /** 8C residual ratio preserved across cache hits (memory and disk). */
        val residualRatio: Double,
        /** VOCALS, DRUMS, BASS (or VOCALS only when stemCount == 2), planar `int16`. */
        val left: List<ShortArray>,
        val right: List<ShortArray>,
        /** Per-channel dequantisation scale matching [left]/[right] by stored-kind index. */
        val scaleLeft: FloatArray,
        val scaleRight: FloatArray,
        val probeStride: Int,
        val probe: FloatArray,
        val rightProbe: FloatArray,
    ) {
        val bytes: Long
            get() = (left.sumOf { it.size.toLong() } + right.sumOf { it.size.toLong() }) * 2L +
                (scaleLeft.size + scaleRight.size) * 4L + probe.size * 4L
    }

    private class Quantized(val samples: ShortArray, val scale: Float)

    private val memory = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var memoryBytes = 0L
    private val diskLock = Any()

    /** Memory entries currently held (tests / telemetry). */
    val memoryEntries: Int get() = synchronized(memory) { memory.size }

    /** Exact bytes the in-RAM entries occupy (tests / telemetry). */
    val memoryBytesHeld: Long get() = synchronized(memory) { memoryBytes }

    fun clearMemory() {
        synchronized(memory) {
            memory.clear()
            memoryBytes = 0L
        }
    }

    /** A completed four-stem upgrade supersedes this exact resumable Stage A window. */
    fun remove(trackId: String, tag: String, stems: StemSet) {
        val key = Key(trackId, tag, stems.sampleRate, StemMath.samplesAt(stems.regionStartSec, stems.sampleRate), stems.frames)
        synchronized(memory) { memory.remove(key)?.let { memoryBytes -= it.bytes } }
        synchronized(diskLock) { runCatching { directory()?.let { fileFor(it, key).delete() } } }
    }

    /** Metadata-only work avoidance; not readiness. Never excludes an exact window by guessed geometry. */
    fun mayHaveWindow(trackId: String, tag: String, rate: Int): Boolean {
        synchronized(memory) {
            if (memory.keys.any { it.trackId == trackId && it.tag == tag && it.sampleRate == rate }) return true
        }
        val head = prefix(trackId, tag, rate)
        return directory()?.list { _, name -> name.startsWith(head) && name.endsWith(SUFFIX) }?.isNotEmpty() == true
    }

    /** Provisional planning probe. Exact reuse still verifies the caller's dry samples in [lookup]. */
    fun hasCoverage(trackId: String, tag: String, sampleRate: Int, startSec: Double, endSec: Double): Boolean {
        if (sampleRate <= 0 || !startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) return false
        val start = StemMath.samplesAt(startSec, sampleRate)
        val length = StemMath.samplesAt(endSec, sampleRate) - start
        if (length <= 0 || length > Int.MAX_VALUE) return false
        return coveringKeys(trackId, tag, sampleRate, start, length.toInt(), firstOnly = true).isNotEmpty()
    }

    /**
     * Rate-agnostic variant of [hasCoverage]: true when a cached region of
     * [trackId]/[tag] at ANY sample rate contains [startSec]..[endSec]. The query
     * is converted to samples at each candidate key's own rate, so containment
     * stays exact sample arithmetic per entry. For lanes that must ask before
     * decoding (and therefore before the source rate is known): the boundary
     * separator caches under the plain track id at the decoded source rate.
     * Tag-scoped like [hasCoverage], so a four-stem tag admits only four-stem
     * entries by construction (two-stem entries live under the legacy tag);
     * memory entries additionally require stemCount 4. Exact reuse still
     * verifies the caller's dry samples in [lookup].
     */
    fun hasCoverageAnyRate(trackId: String, tag: String, startSec: Double, endSec: Double): Boolean {
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) return false
        synchronized(memory) {
            for (entry in memory.values) {
                val key = entry.key
                if (entry.stemCount != 4 || key.trackId != trackId || key.tag != tag || key.sampleRate <= 0) continue
                val start = StemMath.samplesAt(startSec, key.sampleRate)
                val length = StemMath.samplesAt(endSec, key.sampleRate) - start
                if (length > 0L && length <= Int.MAX_VALUE && contains(key, start, length.toInt())) return true
            }
        }
        val dir = directory() ?: return false
        val head = "${trackHash(trackId)}_${tag}_"
        val files = dir.listFiles { file -> file.name.startsWith(head) && file.name.endsWith(SUFFIX) }
            ?: return false
        for (file in files) {
            val parts = file.name.removePrefix(head).removeSuffix(SUFFIX).split('_')
            if (parts.size != 3) continue
            val rate = parts[0].toIntOrNull() ?: continue
            val cachedStart = parts[1].toLongOrNull() ?: continue
            val cachedFrames = parts[2].toIntOrNull() ?: continue
            if (rate <= 0) continue
            val start = StemMath.samplesAt(startSec, rate)
            val length = StemMath.samplesAt(endSec, rate) - start
            if (length <= 0L || length > Int.MAX_VALUE) continue
            val key = Key(trackId, tag, rate, cachedStart, cachedFrames)
            if (!contains(key, start, length.toInt())) continue
            if (!diskHeaderValid(file, rate, cachedStart, cachedFrames)) continue
            return true
        }
        return false
    }

    /**
     * Latest end (track seconds) of any cached region of [trackId]/[tag]/[sampleRate] that contains
     * [startSec]..[startSec] + [spanSec], or null when none does. A planning probe like [hasCoverage]:
     * it lets a prefetch continue from what earlier, differently aligned regions already cover
     * instead of separating the same audio again.
     */
    fun coverageEndSec(trackId: String, tag: String, sampleRate: Int, startSec: Double, spanSec: Double): Double? {
        if (sampleRate <= 0 || !startSec.isFinite() || !spanSec.isFinite() || spanSec <= 0.0) return null
        val start = StemMath.samplesAt(startSec, sampleRate)
        val length = StemMath.samplesAt(startSec + spanSec, sampleRate) - start
        if (length <= 0 || length > Int.MAX_VALUE) return null
        return coveringKeys(trackId, tag, sampleRate, start, length.toInt(), firstOnly = false)
            .maxOfOrNull { (it.startSample + it.frames).toDouble() / sampleRate }
    }

    /** Memory and (header-validated) disk regions of the track/tag/rate that contain the request. */
    private fun coveringKeys(
        trackId: String,
        tag: String,
        sampleRate: Int,
        start: Long,
        frames: Int,
        firstOnly: Boolean,
    ): List<Key> {
        val found = ArrayList<Key>(2)
        synchronized(memory) {
            for (key in memory.keys) {
                if (key.trackId == trackId && key.tag == tag && key.sampleRate == sampleRate && contains(key, start, frames)) {
                    found += key
                    if (firstOnly) return found
                }
            }
        }
        val dir = directory() ?: return found
        val head = prefix(trackId, tag, sampleRate)
        val files = dir.listFiles { file -> file.name.startsWith(head) && file.name.endsWith(SUFFIX) } ?: return found
        for (file in files) {
            val parts = file.name.removePrefix(head).removeSuffix(SUFFIX).split('_')
            val cachedStart = parts.getOrNull(0)?.toLongOrNull()
            val cachedFrames = parts.getOrNull(1)?.toIntOrNull()
            if (parts.size != 2 || cachedStart == null || cachedFrames == null) continue
            val key = Key(trackId, tag, sampleRate, cachedStart, cachedFrames)
            if (key in found || !contains(key, start, frames)) continue
            if (!diskHeaderValid(file, sampleRate, cachedStart, cachedFrames)) continue
            found += key
            if (firstOnly) return found
        }
        return found
    }

    private fun diskHeaderValid(file: File, sampleRate: Int, cachedStart: Long, cachedFrames: Int): Boolean = runCatching {
        FileInputStream(file).use { stream ->
            DataInputStream(BufferedInputStream(stream)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION || input.readInt() != sampleRate ||
                    input.readLong() != cachedStart || input.readInt() != cachedFrames) false
                else {
                    val count = input.readInt()
                    val confidence = input.readFloat()
                    input.readDouble() // residualRatio (v3 header)
                    val stored = input.readInt()
                    val stride = input.readInt()
                    val probes = input.readInt()
                    cachedFrames > 0 && (count == 2 || count == 4) && confidence.isFinite() &&
                        stored == (if (count == 4) STORED_FOUR.size else STORED_TWO.size) &&
                        stride == probeStride(cachedFrames) && probes == (cachedFrames - 1) / stride + 1 &&
                        stream.channel.size() == diskBytes(cachedFrames, stored, probes)
                }
            }
        }
    }.getOrDefault(false)

    /**
     * Stems for [left]/[right] (the caller's dry region at [sampleRate], starting at track second
     * [regionStartSec]) from any containing cached region of [trackId]/[tag]; null on a miss.
     */
    fun lookup(
        trackId: String,
        tag: String,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        requiredKinds: Collection<StemKind> = emptyList(),
    ): StemSet? {
        if (left.isEmpty() || left.size != right.size || sampleRate <= 0) return null
        val start = StemMath.samplesAt(regionStartSec, sampleRate)
        val frames = left.size
        val candidates = synchronized(memory) {
            memory.values.filter { it.key.trackId == trackId && it.key.tag == tag && it.key.sampleRate == sampleRate }
        }
        for (entry in candidates) {
            if (!contains(entry.key, start, frames) || !entry.hasKinds(requiredKinds)) continue
            val offset = (start - entry.key.startSample).toInt()
            if (!probeMatches(entry, offset, left, right)) continue
            synchronized(memory) { memory[entry.key] } // touch (access order)
            return build(entry, offset, left, right, sampleRate, regionStartSec)
        }
        val fromDisk = loadFromDisk(trackId, tag, sampleRate, start, frames, left, right, requiredKinds) ?: return null
        remember(fromDisk)
        val offset = (start - fromDisk.key.startSample).toInt()
        return build(fromDisk, offset, left, right, sampleRate, regionStartSec)
    }

    /** Caches [stems] separated from [left]/[right] (its own dry); memory now, disk synchronously. */
    fun put(trackId: String, tag: String, stems: StemSet, left: FloatArray, right: FloatArray) {
        if (left.size != stems.frames || right.size != stems.frames || stems.frames <= 0) return
        val kinds = if (stems.stemCount >= 4) STORED_FOUR else STORED_TWO
        val l = kinds.map { stems.left[it] ?: return }
        val r = kinds.map { stems.right[it] ?: return }
        if (l.any { it.size != stems.frames } || r.any { it.size != stems.frames }) return
        val key = Key(trackId, tag, stems.sampleRate, StemMath.samplesAt(stems.regionStartSec, stems.sampleRate), stems.frames)
        val stride = probeStride(stems.frames)
        val probe = FloatArray((stems.frames - 1) / stride + 1) { left[it * stride] }
        val quantizedLeft = l.map(::quantize)
        val quantizedRight = r.map(::quantize)
        val entry = Entry(
            key,
            if (stems.stemCount >= 4) 4 else 2,
            stems.confidence,
            stems.residualRatio,
            quantizedLeft.map { it.samples },
            quantizedRight.map { it.samples },
            FloatArray(quantizedLeft.size) { quantizedLeft[it].scale },
            FloatArray(quantizedRight.size) { quantizedRight[it].scale },
            stride,
            probe,
            FloatArray(probe.size) { right[it * stride] },
        )
        remember(entry)
        runCatching { writeToDisk(entry) }.onFailure { AnalysisLog.warn("stem disk cache write failed", it) }
    }

    /**
     * Quantises one planar channel to `int16` with a single float scale, like
     * `v2::quantizeStem` in `native/loopmix/dj_fx.h`: peak-normalised, NaN-safe, plus
     * deterministic 1-LSB TPDF dither (Batch 8C: `(u1 - u2)` in LSB units from a
     * splitmix64 stream seeded per call, added before rounding). The dither
     * decorrelates low-level quantisation error from the signal (TPDF noise floor
     * -96.33 dBFS) while OTHER still folds exactly from the dequantised stems, so
     * `V + D + B + OTHER == dry` to float32 precision on every hit.
     */
    private fun quantize(source: FloatArray): Quantized {
        var peak = 0f
        for (value in source) {
            val magnitude = abs(value)
            if (magnitude.isFinite() && magnitude > peak) peak = magnitude
        }
        val scale = if (peak > 0f) peak / 32767f else 1f
        val samples = ShortArray(source.size)
        val state = longArrayOf(TPDF_SEED)
        for (i in source.indices) {
            val v = source[i] / scale
            samples[i] = if (!v.isFinite()) {
                0
            } else {
                val dithered = v.coerceIn(-32767f, 32767f) + tpdfLsb(state)
                dithered.roundToInt().coerceIn(-32767, 32767).toShort()
            }
        }
        return Quantized(samples, scale)
    }

    /** Next splitmix64 uniform in [0, 1) from [0] (kept in the top 24 bits). */
    private fun nextUniform01(state: LongArray): Float {
        state[0] += -0x61C8864680B583EBL // 0x9E3779B97F4A7C15 (golden gamma)
        var z = state[0]
        z = (z xor (z ushr 30)) * -0x40A7B892E31B1A47L // 0xBF58476D1CE4E5B9
        z = (z xor (z ushr 27)) * -0x6B2FB644ECCEEE15L // 0x94D049BB133111EB
        z = z xor (z ushr 31)
        return (z ushr 40).toFloat() * (1f / 16777216f)
    }

    /** One TPDF dither sample in LSB units: u1 - u2, triangular on (-1, 1). */
    private fun tpdfLsb(state: LongArray): Float = nextUniform01(state) - nextUniform01(state)

    // --- memory -----------------------------------------------------------------------------

    private fun remember(entry: Entry) {
        val budget = memoryBudget()
        if (entry.bytes > budget) return
        synchronized(memory) {
            memory.remove(entry.key)?.let { memoryBytes -= it.bytes }
            memory[entry.key] = entry
            memoryBytes += entry.bytes
            val iterator = memory.entries.iterator()
            while (memoryBytes > budget && iterator.hasNext()) {
                val eldest = iterator.next()
                if (eldest.key == entry.key) continue
                memoryBytes -= eldest.value.bytes
                iterator.remove()
            }
        }
    }

    private fun Entry.hasKinds(requiredKinds: Collection<StemKind>): Boolean = requiredKinds.all {
        it == StemKind.OTHER || it in if (stemCount == 4) STORED_FOUR else STORED_TWO
    }

    private fun contains(key: Key, start: Long, frames: Int): Boolean {
        if (frames <= 0 || key.frames < frames || start < key.startSample) return false
        val offset = start - key.startSample
        return offset >= 0L && offset <= (key.frames - frames).toLong()
    }

    private fun probeMatches(entry: Entry, offset: Int, left: FloatArray, right: FloatArray): Boolean {
        val stride = entry.probeStride
        var index = (offset + stride - 1) / stride
        var checked = 0
        while (index < entry.probe.size) {
            val position = index * stride - offset
            if (position >= left.size) break
            if (!(abs(left[position] - entry.probe[index]) <= PROBE_TOLERANCE) ||
                !(abs(right[position] - entry.rightProbe[index]) <= PROBE_TOLERANCE)) return false
            checked++
            index++
        }
        return checked > 0
    }

    private fun build(
        entry: Entry,
        offset: Int,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
    ): StemSet {
        val frames = left.size
        val exact = offset == 0 && frames == entry.key.frames
        fun slice(array: ShortArray, scale: Float): FloatArray {
            val start = if (exact) 0 else offset
            val size = if (exact) array.size else frames
            return FloatArray(size) { array[start + it] * scale }
        }
        val kinds = if (entry.stemCount >= 4) STORED_FOUR else STORED_TWO
        val outLeft = HashMap<StemKind, FloatArray>(8)
        val outRight = HashMap<StemKind, FloatArray>(8)
        kinds.forEachIndexed { i, kind ->
            outLeft[kind] = slice(entry.left[i], entry.scaleLeft[i])
            outRight[kind] = slice(entry.right[i], entry.scaleRight[i])
        }
        val otherLeft = FloatArray(frames)
        val otherRight = FloatArray(frames)
        StemMath.foldResidualIntoOther(left, outLeft[StemKind.VOCALS], outLeft[StemKind.DRUMS], outLeft[StemKind.BASS], otherLeft)
        StemMath.foldResidualIntoOther(right, outRight[StemKind.VOCALS], outRight[StemKind.DRUMS], outRight[StemKind.BASS], otherRight)
        outLeft[StemKind.OTHER] = otherLeft
        outRight[StemKind.OTHER] = otherRight
        return StemSet(
            sampleRate = sampleRate,
            frames = frames,
            regionStartSec = regionStartSec,
            left = outLeft,
            right = outRight,
            stemCount = entry.stemCount,
            confidence = entry.confidence,
            residualRatio = entry.residualRatio,
        )
    }

    // --- disk -------------------------------------------------------------------------------

    private fun prefix(trackId: String, tag: String, sampleRate: Int): String =
        "${trackHash(trackId)}_${tag}_${sampleRate}_"

    private fun fileFor(dir: File, key: Key): File =
        File(dir, prefix(key.trackId, key.tag, key.sampleRate) + "${key.startSample}_${key.frames}$SUFFIX")

    private fun diskBytes(frames: Int, stored: Int, probes: Int): Long =
        HEADER_BYTES + probes * 8L + stored * 2L * (4L + frames * 2L)

    private fun writeToDisk(entry: Entry) {
        val dir = directory() ?: return
        val expectedBytes = diskBytes(entry.key.frames, entry.left.size, entry.probe.size)
        if (expectedBytes > diskBudget()) return
        synchronized(diskLock) {
            if (!dir.exists() && !dir.mkdirs()) return
            val target = fileFor(dir, entry.key)
            // Each instance has its own diskLock; never share another writer's staging file.
            val temp = File.createTempFile(target.name + ".", ".tmp", dir)
            try {
                FileOutputStream(temp).use { fileOutput ->
                    DataOutputStream(BufferedOutputStream(fileOutput, 1 shl 16)).use { out ->
                        out.writeInt(MAGIC)
                        out.writeInt(VERSION)
                        out.writeInt(entry.key.sampleRate)
                        out.writeLong(entry.key.startSample)
                        out.writeInt(entry.key.frames)
                        out.writeInt(entry.stemCount)
                        out.writeFloat(entry.confidence)
                        out.writeDouble(entry.residualRatio)
                        out.writeInt(entry.left.size)
                        out.writeInt(entry.probeStride)
                        out.writeInt(entry.probe.size)
                        for (value in entry.probe) out.writeFloat(value)
                        for (value in entry.rightProbe) out.writeFloat(value)
                        // The in-RAM entry is already the exact int16 + per-channel scale form
                        // the disk cache wants: write it straight through, no re-quantisation.
                        val bytes = ByteArray(CHUNK * 2)
                        for (i in entry.left.indices) {
                            for (channel in 0 until 2) {
                                val samples = if (channel == 0) entry.left[i] else entry.right[i]
                                out.writeFloat(if (channel == 0) entry.scaleLeft[i] else entry.scaleRight[i])
                                var position = 0
                                while (position < samples.size) {
                                    val count = min(CHUNK, samples.size - position)
                                    for (j in 0 until count) {
                                        val q = samples[position + j].toInt()
                                        bytes[2 * j] = (q shr 8).toByte()
                                        bytes[2 * j + 1] = q.toByte()
                                    }
                                    out.write(bytes, 0, count * 2)
                                    position += count
                                }
                            }
                        }
                        out.flush()
                        fileOutput.fd.sync()
                    }
                }
                check(temp.length() == expectedBytes) { "Incomplete stem cache entry" }
                if (expectedBytes > diskBudget()) return
                // Fail closed if atomic replacement is unsupported; never delete the old entry.
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                evictDisk(dir)
            } finally {
                runCatching { temp.delete() }
            }
        }
    }

    private fun evictDisk(dir: File) {
        val budget = diskBudget()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) }?.toMutableList() ?: return
        var total = files.sumOf { it.length() }
        if (total <= budget) return
        files.sortBy { it.lastModified() }
        for (file in files) {
            if (total <= budget) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }

    private fun loadFromDisk(
        trackId: String,
        tag: String,
        sampleRate: Int,
        start: Long,
        frames: Int,
        left: FloatArray,
        right: FloatArray,
        requiredKinds: Collection<StemKind>,
    ): Entry? {
        val dir = directory() ?: return null
        val head = prefix(trackId, tag, sampleRate)
        val names = dir.list { _, name -> name.startsWith(head) && name.endsWith(SUFFIX) } ?: return null
        for (name in names) {
            val parts = name.removePrefix(head).removeSuffix(SUFFIX).split('_')
            if (parts.size != 2) continue
            val cachedStart = parts[0].toLongOrNull() ?: continue
            val cachedFrames = parts[1].toIntOrNull() ?: continue
            val key = Key(trackId, tag, sampleRate, cachedStart, cachedFrames)
            if (!contains(key, start, frames)) continue
            val file = File(dir, name)
            val entry = runCatching { read(file, key) }.getOrNull()
            // A failed read must not unlink a valid replacement from another cache instance.
            if (entry == null || !entry.hasKinds(requiredKinds)) continue
            if (!probeMatches(entry, (start - cachedStart).toInt(), left, right)) continue
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            return entry
        }
        return null
    }

    private fun read(file: File, key: Key): Entry? {
        FileInputStream(file).use { fileInput ->
            // Inspect the opened file, not a path another instance can atomically replace.
            val size = fileInput.channel.size()
            if (size < HEADER_BYTES || size > diskBudget()) return null
            DataInputStream(BufferedInputStream(fileInput, 1 shl 16)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                if (input.readInt() != key.sampleRate) return null
                if (input.readLong() != key.startSample) return null
                val frames = input.readInt()
                if (frames != key.frames || frames <= 0) return null
                val stemCount = input.readInt()
                if (stemCount != 2 && stemCount != 4) return null
                val confidence = input.readFloat()
                val residualRatio = input.readDouble()
                val stored = input.readInt()
                if (stored != (if (stemCount >= 4) STORED_FOUR.size else STORED_TWO.size)) return null
                val stride = input.readInt()
                val probeCount = input.readInt()
                if (stride != probeStride(frames) || probeCount != (frames - 1) / stride + 1) return null
                if (size != diskBytes(frames, stored, probeCount)) return null
                val probe = FloatArray(probeCount) { input.readFloat() }
                val rightProbe = FloatArray(probeCount) { input.readFloat() }
                val bytes = ByteArray(CHUNK * 2)
                val l = ArrayList<ShortArray>(stored)
                val r = ArrayList<ShortArray>(stored)
                val scaleL = FloatArray(stored)
                val scaleR = FloatArray(stored)
                repeat(stored) { kindIndex ->
                    for (channel in 0 until 2) {
                        val scale = input.readFloat()
                        val samples = ShortArray(frames)
                        var position = 0
                        while (position < frames) {
                            val count = min(CHUNK, frames - position)
                            input.readFully(bytes, 0, count * 2)
                            for (j in 0 until count) {
                                samples[position + j] =
                                    ((bytes[2 * j].toInt() shl 8) or (bytes[2 * j + 1].toInt() and 0xff)).toShort()
                            }
                            position += count
                        }
                        if (channel == 0) {
                            l += samples
                            scaleL[kindIndex] = scale
                        } else {
                            r += samples
                            scaleR[kindIndex] = scale
                        }
                    }
                }
                return Entry(
                    key,
                    if (stemCount >= 4) 4 else 2,
                    confidence,
                    residualRatio,
                    l,
                    r,
                    scaleL,
                    scaleR,
                    stride,
                    probe,
                    rightProbe,
                )
            }
        }
    }

    companion object {
        private const val MAGIC = 0x42435354 // "BCST"
        /** 4: the stored residual is that of the audio; version 3 held the spectral one, which rejected good stems. */
        private const val VERSION = 4
        private const val SUFFIX = ".stm"
        private const val HEADER_BYTES = 52L
        private const val CHUNK = 1 shl 15
        private const val PROBE_TOLERANCE = 1e-4f
        /** Batch 8C TPDF seed: same stems always quantise to the same int16 values. */
        private const val TPDF_SEED = 0xB17C0DE5L
        private val STORED_FOUR = listOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS)
        private val STORED_TWO = listOf(StemKind.VOCALS)

        private fun probeStride(frames: Int): Int = max(1, frames / 256)

        internal fun trackHash(trackId: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(trackId.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
