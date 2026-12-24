package com.music.bitchord.playback.smart

import com.music.bitchord.playback.djmix.StemBudgetGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.floor
import kotlin.math.sin

/**
 * Memory rule before the boundary-vocal step: fresh CPU SCNet work refused by
 * [StemBudgetGate] must never reach the separator from this lane; cached
 * four-stem windows still refine; a certified accelerator keeps fresh work.
 */
class BoundaryVocalMemoryGateTest {

    private lateinit var dir: File
    private var savedEnabled = true
    private var savedFour = true
    private var savedLegacy = true
    private var savedMemoryBytes = 0L
    private var savedDiskBytes = 0L
    private var savedMaxSeconds = 0.0

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("boundary-vocal-gate").toFile()
        savedEnabled = AutomixV2Stems.enabled
        savedFour = AutomixV2Stems.fourStemEnabled
        savedLegacy = AutomixV2Stems.legacyFallbackEnabled
        savedMemoryBytes = AutomixV2Stems.memoryCacheBytes
        savedDiskBytes = AutomixV2Stems.diskCacheBytes
        savedMaxSeconds = AutomixV2Stems.maxRegionSeconds
        AutomixV2Stems.enabled = true
        AutomixV2Stems.fourStemEnabled = true
        AutomixV2Stems.legacyFallbackEnabled = true
        AutomixV2Stems.memoryCacheBytes = 64L * 1024 * 1024
        AutomixV2Stems.diskCacheBytes = 64L * 1024 * 1024
        AutomixV2Stems.maxRegionSeconds = 48.0
    }

    @After
    fun tearDown() {
        AutomixV2Stems.enabled = savedEnabled
        AutomixV2Stems.fourStemEnabled = savedFour
        AutomixV2Stems.legacyFallbackEnabled = savedLegacy
        AutomixV2Stems.memoryCacheBytes = savedMemoryBytes
        AutomixV2Stems.diskCacheBytes = savedDiskBytes
        AutomixV2Stems.maxRegionSeconds = savedMaxSeconds
        dir.deleteRecursively()
    }

    private class FakeEngine(override val modelRate: Int) : StemEngine {
        var calls = 0
        override val tag: String = "fake4-boundary"
        override val baseConfidence: Float = 0.9f
        override fun separate(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems? {
            calls++
            val gains = floatArrayOf(0.4f, 0.3f, 0.2f, 0.1f)
            return RawStems(
                Array(4) { k -> FloatArray(left.size) { left[it] * gains[k] } },
                Array(4) { k -> FloatArray(right.size) { right[it] * gains[k] } },
                residualRatio = 0.0,
            )
        }
        override fun release() {}
    }

    private fun linearResample(samples: FloatArray, from: Double, to: Double): FloatArray? {
        if (samples.isEmpty()) return null
        if (from == to) return samples.copyOf()
        val size = floor(samples.size * to / from).toInt()
        return FloatArray(size) { i ->
            val pos = i * from / to
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            samples[idx] * (1f - frac) + samples[(idx + 1).coerceAtMost(samples.size - 1)] * frac
        }
    }

    private fun newSeparator(engine: FakeEngine, cacheDir: File = dir) = StemSeparator(
        engine = { engine },
        legacy = null,
        cache = StemCache({ cacheDir }),
        resample = ::linearResample,
    )

    private fun dry(seconds: Double, rate: Int): Pair<FloatArray, FloatArray> {
        val n = (seconds * rate).toInt()
        val left = FloatArray(n) { (0.5 * sin(it * 0.031) + 0.2 * sin(it * 0.17)).toFloat() }
        val right = FloatArray(n) { (0.4 * sin(it * 0.023) + 0.1 * sin(it * 0.29)).toFloat() }
        return left to right
    }

    @Test
    fun memoryRefusalUsesStemBudgetGateConstantsAndAcceleratorException() {
        // Default CPU SCNet peak exceeds the budget: refused with the gate's reason.
        assertEquals(
            StemBudgetGate.STEM_MEMORY_BUDGET_REASON,
            StemBudgetGate.memoryRefusal(),
        )
        assertEquals(
            StemBudgetGate.STEM_MEMORY_BUDGET_REASON,
            StemBudgetGate.memoryRefusal(
                peakIncrementBytes = StemBudgetGate.MAX_FRESH_STEM_PEAK_INCREMENT_BYTES + 1L,
            ),
        )
        assertNull(
            StemBudgetGate.memoryRefusal(
                peakIncrementBytes = StemBudgetGate.MAX_FRESH_STEM_PEAK_INCREMENT_BYTES,
            ),
        )
        // Certified accelerator: same exception as every other lane.
        assertNull(StemBudgetGate.memoryRefusal(acceleratorCertified = true))
    }

    @Test
    fun refusedWithNothingCachedSkipsAndNeverCallsTheEngine() {
        val engine = FakeEngine(modelRate = 8_000)
        val separator = newSeparator(engine)
        val (left, right) = dry(2.0, 8_000)

        assertEquals(
            BoundaryVocalAction.SKIP,
            boundaryVocalAction(memoryRefused = true, cachedFourStemWindows = false),
        )
        assertFalse(
            boundaryFourStemWindowsCached(BoundaryVocalCurve.windows(60.0)) { from, to ->
                separator.hasCachedFourStemCoverage("song", from, to)
            },
        )
        // The provider the lane would use under refusal is cache-only: a miss
        // answers null without ever opening the model.
        val provider = boundaryStemProvider(separator, "song", memoryRefused = true)
        assertNull(provider.separate(left, right, 8_000, 0.0))
        assertEquals("refused + nothing cached must not run SCNet", 0, engine.calls)
    }

    @Test
    fun refusedButFourStemWindowsCachedRefinesFromCacheWithoutFreshEngineCall() {
        val engine = FakeEngine(modelRate = 8_000)
        val separator = newSeparator(engine)
        val (left, right) = dry(2.0, 8_000)

        // Populate the cache the way a previous fresh boundary separation would.
        val populated = separator.forTrack("song").separate(left, right, 8_000, 0.0)
        assertNotNull(populated)
        assertEquals(4, populated!!.stemCount)
        assertEquals(1, engine.calls)

        assertEquals(
            BoundaryVocalAction.CACHED_ONLY,
            boundaryVocalAction(memoryRefused = true, cachedFourStemWindows = true),
        )
        assertTrue(
            boundaryFourStemWindowsCached(listOf(0.0 to 2.0)) { from, to ->
                separator.hasCachedFourStemCoverage("song", from, to)
            },
        )
        assertFalse(
            boundaryFourStemWindowsCached(listOf(0.0 to 3.0)) { from, to ->
                separator.hasCachedFourStemCoverage("song", from, to)
            },
        )
        assertFalse(
            boundaryFourStemWindowsCached(emptyList()) { _, _ -> true },
        )

        val provider = boundaryStemProvider(separator, "song", memoryRefused = true)
        val fromCache = provider.separate(left, right, 8_000, 0.0)
        assertNotNull("cached four-stem window must still refine", fromCache)
        assertEquals(4, fromCache!!.stemCount)
        assertEquals("cached refinement must not run fresh SCNet", 1, engine.calls)
    }

    @Test
    fun certifiedAcceleratorKeepsFreshProviderUnchanged() {
        val engine = FakeEngine(modelRate = 8_000)
        val separator = newSeparator(engine)
        val (left, right) = dry(2.0, 8_000)

        assertEquals(
            BoundaryVocalAction.FRESH,
            boundaryVocalAction(memoryRefused = false, cachedFourStemWindows = false),
        )
        assertEquals(
            BoundaryVocalAction.FRESH,
            boundaryVocalAction(memoryRefused = false, cachedFourStemWindows = true),
        )
        val provider = boundaryStemProvider(separator, "song", memoryRefused = false)
        val set = provider.separate(left, right, 8_000, 0.0)
        assertNotNull(set)
        assertEquals(4, set!!.stemCount)
        assertEquals("accelerator lane computes fresh as today", 1, engine.calls)
    }

    @Test
    fun anyRateCoverageProbeFindsDiskEntriesWithoutKnowingTheRate() {
        val engine = FakeEngine(modelRate = 8_000)
        val separator = newSeparator(engine)
        val (left, right) = dry(2.0, 8_000)
        assertNotNull(separator.forTrack("song").separate(left, right, 8_000, 0.0))

        // Cold separator over the same directory: memory is empty, disk must answer.
        val cold = newSeparator(engine)
        assertTrue(cold.hasCachedFourStemCoverage("song", 0.0, 2.0))
        assertTrue(cold.hasCachedFourStemCoverage("song", 0.5, 1.5))
        assertFalse(cold.hasCachedFourStemCoverage("song", 0.0, 3.0))
        assertFalse(cold.hasCachedFourStemCoverage("other", 0.0, 2.0))
        assertFalse(cold.hasCachedFourStemCoverage("song", 2.0, 2.0))
    }
}
