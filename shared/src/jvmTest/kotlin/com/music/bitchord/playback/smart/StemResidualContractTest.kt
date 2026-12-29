package com.music.bitchord.playback.smart

import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 8C: fixed 20 s window, residualRatio propagation/persistence, and ERB-unmasker fallback contract. */
class StemResidualContractTest {

    private lateinit var dir: File
    private val saved = Snapshot()

    private class Snapshot {
        val enabled = AutomixV2Stems.enabled
        val four = AutomixV2Stems.fourStemEnabled
        val legacy = AutomixV2Stems.legacyFallbackEnabled
        val memory = AutomixV2Stems.memoryCacheBytes
        val disk = AutomixV2Stems.diskCacheBytes
        val maxSeconds = AutomixV2Stems.maxRegionSeconds
    }

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("stem-residual-contract").toFile()
        AutomixV2Stems.enabled = true
        AutomixV2Stems.fourStemEnabled = true
        AutomixV2Stems.legacyFallbackEnabled = true
        AutomixV2Stems.memoryCacheBytes = 64L * 1024 * 1024
        AutomixV2Stems.diskCacheBytes = 64L * 1024 * 1024
        AutomixV2Stems.maxRegionSeconds = 48.0
    }

    @AfterTest
    fun tearDown() {
        AutomixV2Stems.enabled = saved.enabled
        AutomixV2Stems.fourStemEnabled = saved.four
        AutomixV2Stems.legacyFallbackEnabled = saved.legacy
        AutomixV2Stems.memoryCacheBytes = saved.memory
        AutomixV2Stems.diskCacheBytes = saved.disk
        AutomixV2Stems.maxRegionSeconds = saved.maxSeconds
        dir.deleteRecursively()
    }

    /** Fixed fractions of the mix: vocals .4, drums .3, bass .2, other [otherGain]. */
    private class FixedEngine(
        override val modelRate: Int,
        override val tag: String = "fake4",
        override val baseConfidence: Float = 0.9f,
        private val rawResidual: Double = 0.0,
        private val otherGain: Float = 0.1f,
    ) : StemEngine {
        var calls = 0
        override fun separate(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems? {
            calls++
            val gains = floatArrayOf(0.4f, 0.3f, 0.2f, otherGain)
            return RawStems(
                Array(4) { k -> FloatArray(left.size) { left[it] * gains[k] } },
                Array(4) { k -> FloatArray(right.size) { right[it] * gains[k] } },
                residualRatio = rawResidual,
            )
        }
        override fun release() {}
    }

    /** Legacy vocal split: vocals = half the mix, instrumental = the other half. */
    private class HalfLegacy : LegacyTwoStem {
        override fun separate(
            left: FloatArray,
            right: FloatArray,
            rate: Double,
        ): Pair<Pair<FloatArray, FloatArray>, Pair<FloatArray, FloatArray>>? {
            val vl = FloatArray(left.size) { left[it] * 0.5f }
            val vr = FloatArray(right.size) { right[it] * 0.5f }
            val il = FloatArray(left.size) { left[it] - vl[it] }
            val ir = FloatArray(right.size) { right[it] - vr[it] }
            return (vl to vr) to (il to ir)
        }
    }

    private fun separator(
        engine: StemEngine?,
        legacy: LegacyTwoStem? = null,
        cache: StemCache = StemCache({ dir }),
    ) = StemSeparator(
        engine = { engine },
        legacy = legacy,
        cache = cache,
        resample = { samples, _, _ -> samples.copyOf() },
    )

    private fun region(seconds: Double, rate: Int, phase: Double = 0.0): Pair<FloatArray, FloatArray> {
        val n = (seconds * rate).toInt()
        return FloatArray(n) { (0.5 * sin(it * 0.031 + phase) + 0.2 * sin(it * 0.17)).toFloat() } to
            FloatArray(n) { (0.4 * sin(it * 0.023 + phase) + 0.1 * sin(it * 0.29)).toFloat() }
    }

    private fun maxMixtureError(set: StemSet, left: FloatArray, right: FloatArray): Double {
        var worst = 0.0
        for ((dry, channel) in listOf(left to set.left, right to set.right)) {
            for (i in dry.indices) {
                var sum = 0.0
                for (kind in StemKind.values()) channel[kind]?.let { sum += it[i].toDouble() }
                worst = maxOf(worst, abs(sum - dry[i].toDouble()))
            }
        }
        return worst
    }

    private fun stemSet(confidence: Float, residualRatio: Double) = StemSet(
        sampleRate = 8_000,
        frames = 0,
        regionStartSec = 0.0,
        left = emptyMap(),
        right = emptyMap(),
        stemCount = 4,
        confidence = confidence,
        residualRatio = residualRatio,
    )

    @Test
    fun separatorPropagatesResidualRatioForFourStemAndTwoStemPaths() {
        val rate = 8_000
        val (l, r) = region(2.0, rate)

        // SCNet on real songs: spectra 0.88 off frame by frame, audio exact. Only the audio counts.
        val spectral = assertNotNull(
            separator(FixedEngine(rate, rawResidual = 0.88, otherGain = 0.1f))
                .forTrack("spectral").separate(l, r, rate, 0.0),
        )
        assertEquals(4, spectral.stemCount)
        assertEquals(0.0, spectral.residualRatio, 1e-9)
        assertFalse(spectral.shouldFallbackToErbUnmasker())
        assertTrue(maxMixtureError(spectral, l, r) < 1e-5)

        // Network OTHER omitted: fold moves 0.1 of dry into OTHER -> folded residual 0.01 wins.
        val folded = assertNotNull(
            separator(FixedEngine(rate, rawResidual = 0.0, otherGain = 0.0f))
                .forTrack("folded").separate(l, r, rate, 0.0),
        )
        assertEquals(4, folded.stemCount)
        assertEquals(0.01, folded.residualRatio, 1e-6)
        assertTrue(maxMixtureError(folded, l, r) < 1e-5)

        // A job without a spectral figure (-1) changes nothing either.
        val coerced = assertNotNull(
            separator(FixedEngine(rate, rawResidual = -1.0, otherGain = 0.1f))
                .forTrack("coerced").separate(l, r, rate, 0.0),
        )
        assertEquals(0.0, coerced.residualRatio, 1e-9)

        // Legacy 2-stem defines OTHER := dry - VOCALS (no separate OTHER estimate -> 0.0 residual).
        // Confidence 0.5 is normal for 2-stem umxhq2 (above MIN_USABLE_TWO_STEM_CONFIDENCE = 0.35),
        // so valid 2-stem vocal splits stay usable instead of being systematically discarded.
        val two = assertNotNull(
            separator(null, HalfLegacy()).forTrack("legacy").separate(l, r, rate, 0.0),
        )
        assertEquals(2, two.stemCount)
        assertEquals(0.0, two.residualRatio, 1e-9)
        assertTrue(maxMixtureError(two, l, r) < 1e-5)
        assertFalse(two.shouldFallbackToErbUnmasker(), "valid 2-stem umxhq2 (conf 0.5, residual 0.0) stays usable")
        assertTrue(
            StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.0, confidence = 0.30f, stemCount = 2),
            "degraded 2-stem confidence (< 0.35) falls back to ERB unmasker",
        )
        assertTrue(
            StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.30, confidence = 0.5f, stemCount = 2),
            "high-residual 2-stem (>= 0.25) falls back to ERB unmasker",
        )
    }

    @Test
    fun stemCacheStoresThreeInt16StemsReconstructsOtherAndPreservesResidualRatio() {
        val rate = 8_000
        val frames = 4_000
        val dryL = FloatArray(frames) { (0.6 * sin(it * 0.031) + 0.2 * sin(it * 0.17)).toFloat() }
        val dryR = FloatArray(frames) { (0.5 * sin(it * 0.023) + 0.15 * sin(it * 0.29)).toFloat() }
        val vL = FloatArray(frames) { dryL[it] * 0.4f }
        val vR = FloatArray(frames) { dryR[it] * 0.4f }
        val dL = FloatArray(frames) { dryL[it] * 0.3f }
        val dR = FloatArray(frames) { dryR[it] * 0.3f }
        val bL = FloatArray(frames) { dryL[it] * 0.2f }
        val bR = FloatArray(frames) { dryR[it] * 0.2f }
        // Deliberately bogus OTHER: the cache must ignore it and rebuild OTHER from dry - V - D - B.
        val bogusOtherL = FloatArray(frames) { 0.75f }
        val bogusOtherR = FloatArray(frames) { -0.75f }
        val stems = StemSet(
            sampleRate = rate,
            frames = frames,
            regionStartSec = 0.0,
            left = mapOf(
                StemKind.VOCALS to vL,
                StemKind.DRUMS to dL,
                StemKind.BASS to bL,
                StemKind.OTHER to bogusOtherL,
            ),
            right = mapOf(
                StemKind.VOCALS to vR,
                StemKind.DRUMS to dR,
                StemKind.BASS to bR,
                StemKind.OTHER to bogusOtherR,
            ),
            stemCount = 4,
            confidence = 0.9f,
            residualRatio = 0.1234,
        )
        val cache = StemCache(
            directory = { dir },
            memoryBudget = { 256L * 1024 * 1024 },
            diskBudget = { 256L * 1024 * 1024 },
        )
        cache.put("track-four", "scnet", stems, dryL, dryR)

        // Memory holds exactly 3 int16 stems (V/D/B) + scales + probes; OTHER is never stored.
        val stride = maxOf(1, frames / 256)
        val probeCount = (frames - 1) / stride + 1
        val expectedInt16Bytes = 3 * 2 * frames * 2L + 3 * 2 * 4L + probeCount * 4L
        assertEquals(expectedInt16Bytes, cache.memoryBytesHeld)

        val memoryHit = assertNotNull(cache.lookup("track-four", "scnet", dryL, dryR, rate, 0.0))
        assertEquals(4, memoryHit.stemCount)
        assertEquals(setOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS, StemKind.OTHER), memoryHit.left.keys)
        assertEquals(0.1234, memoryHit.residualRatio)
        assertEquals(0.9f, memoryHit.confidence)
        assertTrue(maxMixtureError(memoryHit, dryL, dryR) < 1e-6, "memory OTHER must satisfy dry - V - D - B")
        assertTrue(abs(memoryHit.left.getValue(StemKind.OTHER)[100] - 0.75f) > 0.1f, "bogus OTHER must not be stored")
        assertTrue(abs(memoryHit.left.getValue(StemKind.VOCALS)[100] - vL[100]) < 1e-4f)

        // Fresh cache instance = cold memory; the entry must come back from the v3 disk header.
        val cold = StemCache(
            directory = { dir },
            memoryBudget = { 256L * 1024 * 1024 },
            diskBudget = { 256L * 1024 * 1024 },
        )
        val diskHit = assertNotNull(cold.lookup("track-four", "scnet", dryL, dryR, rate, 0.0))
        assertEquals(4, diskHit.stemCount)
        assertEquals(setOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS, StemKind.OTHER), diskHit.left.keys)
        assertEquals(0.1234, diskHit.residualRatio)
        assertEquals(0.9f, diskHit.confidence)
        assertTrue(maxMixtureError(diskHit, dryL, dryR) < 1e-6, "disk OTHER must satisfy dry - V - D - B")
        assertTrue(abs(diskHit.left.getValue(StemKind.OTHER)[100] - 0.75f) > 0.1f)
        for (kind in listOf(StemKind.VOCALS, StemKind.DRUMS, StemKind.BASS)) {
            for (i in 0 until frames step 17) {
                assertTrue(abs(diskHit.left.getValue(kind)[i] - stems.left.getValue(kind)[i]) < 1e-4f)
                assertTrue(abs(diskHit.right.getValue(kind)[i] - stems.right.getValue(kind)[i]) < 1e-4f)
            }
        }
    }

    @Test
    fun stemCachePreservesResidualRatioForTwoStemEntries() {
        val rate = 8_000
        val frames = 2_000
        val dryL = FloatArray(frames) { (0.5 * sin(it * 0.04)).toFloat() }
        val dryR = FloatArray(frames) { (0.4 * sin(it * 0.05)).toFloat() }
        val vL = FloatArray(frames) { dryL[it] * 0.5f }
        val vR = FloatArray(frames) { dryR[it] * 0.5f }
        val stems = StemSet(
            sampleRate = rate,
            frames = frames,
            regionStartSec = 0.0,
            left = mapOf(StemKind.VOCALS to vL, StemKind.OTHER to FloatArray(frames) { 9f }),
            right = mapOf(StemKind.VOCALS to vR, StemKind.OTHER to FloatArray(frames) { -9f }),
            stemCount = 2,
            confidence = 0.5f,
            residualRatio = 0.3,
        )
        val diskDir = File(dir, "two-stem").apply { mkdirs() }
        val cache = StemCache({ diskDir }, memoryBudget = { 64L * 1024 * 1024 }, diskBudget = { 64L * 1024 * 1024 })
        cache.put("track-two", StemSeparator.LEGACY_TAG, stems, dryL, dryR)

        val stride = maxOf(1, frames / 256)
        val probeCount = (frames - 1) / stride + 1
        assertEquals(1 * 2 * frames * 2L + 1 * 2 * 4L + probeCount * 4L, cache.memoryBytesHeld)

        for (hit in listOf(
            assertNotNull(cache.lookup("track-two", StemSeparator.LEGACY_TAG, dryL, dryR, rate, 0.0)),
            assertNotNull(
                StemCache({ diskDir }, memoryBudget = { 64L * 1024 * 1024 }, diskBudget = { 64L * 1024 * 1024 })
                    .lookup("track-two", StemSeparator.LEGACY_TAG, dryL, dryR, rate, 0.0),
            ),
        )) {
            assertEquals(2, hit.stemCount)
            assertEquals(setOf(StemKind.VOCALS, StemKind.OTHER), hit.left.keys)
            assertEquals(0.3, hit.residualRatio)
            assertEquals(0.5f, hit.confidence)
            assertTrue(maxMixtureError(hit, dryL, dryR) < 1e-6)
            assertTrue(hit.shouldFallbackToErbUnmasker(), "0.3 residual and 0.5 confidence must defer to ERB")
        }
    }

    @Test
    fun erbUnmaskerFallbackTriggersOnHighResidualOrLowConfidenceAndStaysOffForCleanStems() {
        assertEquals(20.0, StemMath.FIXED_WINDOW_SECONDS)
        assertEquals(0.25, StemMath.ERB_UNMASK_RESIDUAL_THRESHOLD)
        assertEquals(0.55f, StemMath.MIN_USABLE_STEM_CONFIDENCE)

        // Clean stems stay on the separated path.
        assertFalse(StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.0, confidence = 1.0f))
        assertFalse(StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.2499, confidence = 0.9f))
        assertFalse(StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.0, confidence = 0.55f))
        assertFalse(StemMath.shouldFallbackToErbUnmasker(0.1))

        // Residual threshold is inclusive; confidence threshold is exclusive below 0.55.
        assertTrue(StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.25, confidence = 1.0f))
        assertTrue(StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.8, confidence = 1.0f))
        assertTrue(StemMath.shouldFallbackToErbUnmasker(residualRatio = 0.0, confidence = 0.5499f))
        assertTrue(StemMath.shouldFallbackToErbUnmasker(0.3))

        // Non-finite residual or confidence fails safe to the ERB unmasker.
        assertTrue(StemMath.shouldFallbackToErbUnmasker(Double.NaN, 1.0f))
        assertTrue(StemMath.shouldFallbackToErbUnmasker(Double.POSITIVE_INFINITY, 1.0f))
        assertTrue(StemMath.shouldFallbackToErbUnmasker(0.0, Float.NaN))
        assertTrue(StemMath.shouldFallbackToErbUnmasker(0.0, Float.POSITIVE_INFINITY))

        // StemSet extension mirrors the helper with its own fields.
        assertFalse(stemSet(confidence = 0.9f, residualRatio = 0.05).shouldFallbackToErbUnmasker())
        assertTrue(stemSet(confidence = 0.9f, residualRatio = 0.25).shouldFallbackToErbUnmasker())
        assertTrue(stemSet(confidence = 0.5f, residualRatio = 0.05).shouldFallbackToErbUnmasker())
        assertTrue(stemSet(confidence = Float.NaN, residualRatio = 0.05).shouldFallbackToErbUnmasker())
        assertTrue(stemSet(confidence = 0.9f, residualRatio = Double.NaN).shouldFallbackToErbUnmasker())

        // End-to-end with the separator: clean 4-stem output stays on stems, noisy output defers to ERB.
        val rate = 8_000
        val (l, r) = region(2.0, rate)
        val clean = assertNotNull(
            separator(FixedEngine(rate, rawResidual = 0.0, otherGain = 0.1f))
                .forTrack("clean").separate(l, r, rate, 0.0),
        )
        assertFalse(clean.shouldFallbackToErbUnmasker())
        val noisy = assertNotNull(
            // The network's OTHER is off by sqrt(0.3) of the song: 0.3 of its energy is wrong in the audio itself.
            separator(FixedEngine(rate, rawResidual = 0.0, otherGain = 0.6477226f))
                .forTrack("noisy").separate(l, r, rate, 0.0),
        )
        assertEquals(0.3, noisy.residualRatio, 1e-3)
        assertTrue(noisy.shouldFallbackToErbUnmasker())
    }

    @Test
    fun fixedWindowBoundsClampsTwentySecondWindowCleanly() {
        fun assertBounds(center: Double, duration: Double, window: Double = StemMath.FIXED_WINDOW_SECONDS) {
            val (start, end) = StemMath.fixedWindowBounds(center, duration, window)
            assertTrue(start.isFinite() && end.isFinite(), "finite bounds for center=$center duration=$duration")
            assertTrue(start >= 0.0, "start $start < 0")
            assertTrue(end <= duration + 1e-9, "end $end > duration $duration")
            assertTrue(end >= start, "end $end < start $start")
            assertTrue(end - start <= minOf(window, duration) + 1e-9, "width ${end - start} exceeds clamped window")
        }

        // Interior window keeps the full 20 s width, centred.
        assertEquals(20.0 to 40.0, StemMath.fixedWindowBounds(30.0, 120.0))
        // Near the start/end it shifts inward instead of shrinking.
        assertEquals(0.0 to 20.0, StemMath.fixedWindowBounds(5.0, 120.0))
        assertEquals(0.0 to 20.0, StemMath.fixedWindowBounds(0.0, 120.0))
        assertEquals(0.0 to 20.0, StemMath.fixedWindowBounds(-10.0, 120.0))
        assertEquals(100.0 to 120.0, StemMath.fixedWindowBounds(118.0, 120.0))
        assertEquals(40.0 to 60.0, StemMath.fixedWindowBounds(1_000.0, 60.0))
        // Tracks shorter than 20 s (or exactly 20 s) yield the whole track.
        assertEquals(0.0 to 12.0, StemMath.fixedWindowBounds(5.0, 12.0))
        assertEquals(0.0 to 20.0, StemMath.fixedWindowBounds(10.0, 20.0))
        // Degenerate durations collapse to empty bounds.
        assertEquals(0.0 to 0.0, StemMath.fixedWindowBounds(10.0, 0.0))
        assertEquals(0.0 to 0.0, StemMath.fixedWindowBounds(10.0, -5.0))
        // Custom window widths use the same clamping rule.
        assertEquals(25.0 to 35.0, StemMath.fixedWindowBounds(30.0, 60.0, windowSec = 10.0))
        assertEquals(0.0 to 10.0, StemMath.fixedWindowBounds(2.0, 60.0, windowSec = 10.0))
        assertEquals(50.0 to 60.0, StemMath.fixedWindowBounds(99.0, 60.0, windowSec = 10.0))
        // Non-finite centre falls back to a centred window instead of NaN bounds.
        assertEquals(20.0 to 40.0, StemMath.fixedWindowBounds(Double.NaN, 60.0))

        for (center in listOf(-50.0, 0.0, 1.5, 10.0, 19.99, 30.0, 45.0, 59.5, 60.0, 500.0)) {
            for (duration in listOf(0.0, 5.0, 19.5, 20.0, 60.0, 180.0)) {
                assertBounds(center, duration)
            }
        }
    }
}
