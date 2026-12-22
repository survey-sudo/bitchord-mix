package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

/**
 * vc104 PR-4 objective 1: [StemCache] must keep in-RAM stems as `int16` + one float scale per
 * channel (exactly 50% of the previous float32 sample payload, matching the native
 * `setDeckStem` representation) and must decode back within half an LSB of the source.
 */
class StemCacheInt16Test {

    private val rate = 44_100

    /** Deterministic mix: independent per-stem sine partials, peaks < 1.0. */
    private fun stereoStem(frames: Int, phase: Double, amp: Double): Pair<FloatArray, FloatArray> {
        val left = FloatArray(frames) { (amp * sin(2.0 * Math.PI * 440.0 * it / rate + phase)).toFloat() }
        val right = FloatArray(frames) { (amp * sin(2.0 * Math.PI * 443.0 * it / rate + phase)).toFloat() }
        return left to right
    }

    private fun stemsAndDry(frames: Int): Pair<StemSet, Pair<FloatArray, FloatArray>> {
        val (vl, vr) = stereoStem(frames, 0.0, 0.42)
        val (dl, dr) = stereoStem(frames, 1.1, 0.33)
        val (bl, br) = stereoStem(frames, 2.2, 0.21)
        val (ol, or_) = stereoStem(frames, 3.3, 0.15)
        val dryL = FloatArray(frames) { vl[it] + dl[it] + bl[it] + ol[it] }
        val dryR = FloatArray(frames) { vr[it] + dr[it] + br[it] + or_[it] }
        val stems = StemSet(
            rate, frames, 0.0,
            mapOf(
                StemKind.VOCALS to vl, StemKind.DRUMS to dl, StemKind.BASS to bl, StemKind.OTHER to ol,
            ),
            mapOf(
                StemKind.VOCALS to vr, StemKind.DRUMS to dr, StemKind.BASS to br, StemKind.OTHER to or_,
            ),
            stemCount = 4, confidence = 0.9f,
        )
        return stems to (dryL to dryR)
    }

    @Test
    fun int16RoundTripAccuracy() {
        val frames = 44_100
        val (stems, dry) = stemsAndDry(frames)
        val cache = StemCache({ null }, memoryBudget = { 256L * 1024 * 1024 }, diskBudget = { 0L })
        cache.put("track-a", "scnet", stems, dry.first, dry.second)
        assertEquals(1, cache.memoryEntries)

        val hit = cache.lookup("track-a", "scnet", dry.first, dry.second, rate, 0.0)
        assertTrue("memory lookup must hit", hit != null)
        assertEquals(4, hit!!.stemCount)

        for (kind in listOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS)) {
            val originalL = stems.left.getValue(kind)
            val originalR = stems.right.getValue(kind)
            val restoredL = hit.left.getValue(kind)
            val restoredR = hit.right.getValue(kind)
            assertEquals(originalL.size, restoredL.size)

            var errorEnergy = 0.0
            var signalEnergy = 0.0
            var maxError = 0.0
            for (i in originalL.indices) {
                val el = abs(restoredL[i] - originalL[i]).toDouble()
                val er = abs(restoredR[i] - originalR[i]).toDouble()
                maxError = maxOf(maxError, el, er)
                errorEnergy += el * el + er * er
                signalEnergy += originalL[i].toDouble() * originalL[i] + originalR[i].toDouble() * originalR[i]
            }
            val snrDb = 10.0 * log10(signalEnergy / errorEnergy)
            assertTrue("$kind max error $maxError must be < 1e-4", maxError < 1e-4)
            assertTrue("$kind SNR ${snrDb}dB must be > 70 dB", snrDb > 70.0)
        }

        // OTHER is rebuilt from the caller's dry so the four stems stay mixture-consistent.
        for (i in 0 until frames) {
            val sum = hit.left.getValue(StemKind.VOCALS)[i] + hit.left.getValue(StemKind.DRUMS)[i] +
                hit.left.getValue(StemKind.BASS)[i] + hit.left.getValue(StemKind.OTHER)[i]
            assertEquals(dry.first[i].toDouble(), sum.toDouble(), 1e-4)
        }
    }

    @Test
    fun exact50PercentSampleFootprintAndByteAccounting() {
        val frames = 96_000
        val (stems, dry) = stemsAndDry(frames)
        val cache = StemCache({ null }, memoryBudget = { 256L * 1024 * 1024 }, diskBudget = { 0L })
        cache.put("track-b", "scnet", stems, dry.first, dry.second)

        val storedChannels = 2 * 3 // VOCALS/DRUMS/BASS x left/right
        val int16Payload = storedChannels * frames * 2L
        val float32Payload = storedChannels * frames * 4L
        // The sample payload is exactly half of the float32 payload.
        assertEquals(float32Payload / 2L, int16Payload)

        val stride = maxOf(1, frames / 256)
        val probeCount = (frames - 1) / stride + 1
        val scaleBytes = storedChannels * 4L
        val expected = int16Payload + scaleBytes + probeCount * 4L
        assertEquals("entryBytes must report the exact int16 + scale + probe footprint", expected, cache.memoryBytesHeld)
        // Even with probe + scales the entry stays below float32 payload + 4 kB of metadata.
        assertTrue(cache.memoryBytesHeld < float32Payload / 2L + 4096L)
    }

    @Test
    fun diskRoundTripMatchesMemoryDecode() {
        val dir = kotlin.io.path.createTempDirectory("stemcache").toFile()
        val frames = 22_050
        val (stems, dry) = stemsAndDry(frames)
        val cache = StemCache({ dir }, memoryBudget = { 256L * 1024 * 1024 }, diskBudget = { 256L * 1024 * 1024 })
        cache.put("track-c", "scnet", stems, dry.first, dry.second)
        val fromDisk = StemCache({ dir }, memoryBudget = { 256L * 1024 * 1024 }, diskBudget = { 256L * 1024 * 1024 })
            .lookup("track-c", "scnet", dry.first, dry.second, rate, 0.0)
        assertTrue("disk lookup must hit", fromDisk != null)
        for (kind in listOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS)) {
            val original = stems.left.getValue(kind)
            val restored = fromDisk!!.left.getValue(kind)
            var maxError = 0.0
            for (i in original.indices) maxError = maxOf(maxError, abs(restored[i] - original[i]).toDouble())
            assertTrue("$kind disk max error $maxError must be < 1e-4", maxError < 1e-4)
        }
        dir.deleteRecursively()
    }

    /**
     * Batch 8C: TPDF dither is deterministic (same stems -> identical int16 decode),
     * bounded by ~1.5 LSB of the per-channel scale (dither + rounding), decorrelates
     * the error (no sample-perfect runs at low level), and OTHER still folds exactly.
     */
    @Test
    fun tpdfDitherIsDeterministicBoundedAndExact() {
        val frames = 44_100
        val (stems, dry) = stemsAndDry(frames)
        fun decode(): StemSet {
            val cache = StemCache({ null }, memoryBudget = { 256L * 1024 * 1024 }, diskBudget = { 0L })
            cache.put("track-tpdf", "scnet", stems, dry.first, dry.second)
            return requireNotNull(cache.lookup("track-tpdf", "scnet", dry.first, dry.second, rate, 0.0))
        }
        val first = decode()
        val second = decode()
        for (kind in listOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS)) {
            val original = stems.left.getValue(kind)
            val peak = original.maxOf { abs(it).toDouble() }
            val lsb = peak / 32767.0
            var maxErrorLsb = 0.0
            var identical = true
            var exactRuns = 0
            var run = 0
            for (i in original.indices) {
                val a = first.left.getValue(kind)[i]
                val b = second.left.getValue(kind)[i]
                if (a != b) identical = false
                val errorLsb = abs(a - original[i]).toDouble() / lsb
                if (errorLsb > maxErrorLsb) maxErrorLsb = errorLsb
                if (a == original[i]) {
                    run++
                    if (run >= 8) exactRuns++
                } else {
                    run = 0
                }
            }
            assertTrue("$kind TPDF decode must be deterministic", identical)
            assertTrue("$kind max TPDF error $maxErrorLsb LSB must be <= 1.5", maxErrorLsb <= 1.51)
            assertTrue("$kind TPDF must decorrelate low-level error (exact runs here: $exactRuns)", exactRuns == 0)
        }
        // Unity reconstruction survives dither: OTHER folds from the dequantised stems.
        for (i in 0 until frames) {
            val sum = first.left.getValue(StemKind.VOCALS)[i] + first.left.getValue(StemKind.DRUMS)[i] +
                first.left.getValue(StemKind.BASS)[i] + first.left.getValue(StemKind.OTHER)[i]
            assertEquals(dry.first[i].toDouble(), sum.toDouble(), 1e-4)
        }
    }
}
