package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Field
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.floor
import kotlin.math.sin

/**
 * Real-path before/after harness for the boundary-vocal lane. Uses only code
 * that exists in both revisions (base 0dac2e5bc and the memory head): the
 * class is built like TrackAnalyzerStructureRestoreTest builds it, the whole
 * track pipeline is the real one, `queueBoundaryVocalRefinement` is entered
 * by reflection, the stereo region decode is stubbed at
 * [AudioDecoder.decodeRegionStereo], separation runs on a fake stem engine,
 * and heavy-lock acquisitions are counted by a counting subclass swapped
 * into DjmixHeavyJobLock.sharedLock (restored after). Counts are printed as
 * HARNESS lines so the same file reports the baseline table on base (where
 * the after-expectations fail) and the head table on the memory branch.
 */
class BoundaryVocalRealPathHarnessTest {

    private val trackId = "boundary-harness-song"
    private val rate = 8_000
    private val durationSec = 60.0

    private lateinit var directory: File
    private lateinit var stemsDir: File
    private lateinit var analyzer: TrackAnalyzer
    private lateinit var uri: Uri
    private lateinit var results: ConcurrentHashMap<String, TrackAnalysis>
    private lateinit var boundaryExecutor: ThreadPoolExecutor
    private lateinit var storeMock: AnalysisStore
    private lateinit var updatesFlow: MutableSharedFlow<String>

    private val engine = FakeEngine(modelRate = 8_000)
    private val decodes = AtomicInteger(0)
    private val decodeHeldSamples = AtomicInteger(0)
    private val storedSaves = AtomicInteger(0)
    private val persistCalls = AtomicInteger(0)
    private val published = AtomicInteger(0)
    private val lastStored = AtomicReference<TrackAnalysis?>(null)

    private val countingLock = CountingLock()
    private var lockInstalled = false
    private var originalLock: Any? = null
    private var sharedLockField: Field? = null

    private val listenTogetherState = ListenTogether::class.java.getDeclaredField("_state")
        .apply { isAccessible = true }.get(ListenTogether) as kotlinx.coroutines.flow.MutableStateFlow<ListenTogether.State>
    private var savedKaraoke = false
    private var savedPartyState: ListenTogether.State = ListenTogether.State()
    private var savedEnabled = true
    private var savedFour = true

    private class CountingLock : ReentrantLock(true) {
        val acquisitions = AtomicInteger(0)
        override fun lock() {
            super.lock()
            acquisitions.incrementAndGet()
        }
        override fun tryLock(): Boolean {
            val ok = super.tryLock()
            if (ok) acquisitions.incrementAndGet()
            return ok
        }
        override fun tryLock(timeout: Long, unit: TimeUnit): Boolean {
            val ok = super.tryLock(timeout, unit)
            if (ok) acquisitions.incrementAndGet()
            return ok
        }
        override fun lockInterruptibly() {
            super.lockInterruptibly()
            acquisitions.incrementAndGet()
        }
    }

    private class FakeEngine(override val modelRate: Int) : StemEngine {
        var calls = 0
        override val tag: String = "fake4-harness"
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

    private fun dryLeft(from: Double, to: Double): FloatArray {
        val n = ((to - from) * rate).toInt()
        val offset = (from * rate).toInt()
        return FloatArray(n) { (0.5 * sin((offset + it) * 0.031) + 0.2 * sin((offset + it) * 0.17)).toFloat() }
    }

    private fun dryRight(from: Double, to: Double): FloatArray {
        val n = ((to - from) * rate).toInt()
        val offset = (from * rate).toInt()
        return FloatArray(n) { (0.4 * sin((offset + it) * 0.023) + 0.1 * sin((offset + it) * 0.29)).toFloat() }
    }

    private fun baseline(): TrackAnalysis = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = trackId,
        duration = durationSec,
        quality = TrackAnalysis.QUALITY_FULL,
        bpm = 120.0,
        beatConfidence = 0.9,
        vocalPresence50fps = List(3_000) { 0.8f },
    )

    @Before
    fun setUp() {
        savedKaraoke = AppSettings.karaokeEnabled.value
        AppSettings.karaokeEnabled.value = false
        savedPartyState = listenTogetherState.value
        listenTogetherState.value = ListenTogether.State()
        savedEnabled = AutomixV2Stems.enabled
        savedFour = AutomixV2Stems.fourStemEnabled
        AutomixV2Stems.enabled = true
        AutomixV2Stems.fourStemEnabled = true

        directory = Files.createTempDirectory("boundary-harness").toFile()
        stemsDir = File(directory, "stems").apply { mkdirs() }

        // Count sharedLock acquisitions by this lane; restored in tearDown.
        try {
            val field = DjmixHeavyJobLock::class.java.getDeclaredField("sharedLock").apply { isAccessible = true }
            originalLock = field.get(DjmixHeavyJobLock)
            field.set(DjmixHeavyJobLock, countingLock)
            sharedLockField = field
            lockInstalled = true
        } catch (error: Throwable) {
            lockInstalled = false
            println("HARNESS lockInstall=false error=${error.javaClass.name}")
        }

        mockkObject(AutomixModels)
        every { AutomixModels.isReady() } returns true
        every { AutomixModels.verifiedPathOrNull(any()) } returns "/fake/scnet.onnx"

        mockkObject(DevOverrides)
        every { DevOverrides.qaScnetGuardOff() } returns false

        mockkObject(AudioDecoder)

        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns directory
        every { context.cacheDir } returns directory
        every { context.noBackupFilesDir } returns directory
        every { context.applicationContext } returns context
        val cache = mockk<AudioCache>(relaxed = true)
        analyzer = TrackAnalyzer(context, cache)

        val bridge = mockk<NpuAndStemBridge>(relaxed = true)
        every { bridge.canRefineBoundaryVocals() } returns true
        every { bridge.canUseWindowedStems() } returns true
        every { bridge.canUseStems() } returns true
        every { bridge.canPrepareStems() } returns true
        setField("npuStemBridge", bridge)

        val head = mockk<HeadAnalyzer>(relaxed = true)
        every { head.copyToRead(any(), any(), any()) } returns
            AudioCopy("harness-copy", null, TrackAnalysisProvenance.UNKNOWN) {
                mockk<MediaDataSource>(relaxed = true)
            }
        setField("headAnalyzer", head)

        replaceLazyStemSeparator(
            StemSeparator(
                engine = { engine },
                legacy = null,
                cache = StemCache({ stemsDir }),
                resample = ::linearResample,
            ),
        )

        storeMock = mockk<AnalysisStore>(relaxed = true)
        every { storeMock.save(any(), any()) } answers {
            storedSaves.incrementAndGet()
            lastStored.set(arg<TrackAnalysis>(1))
            Unit
        }
        setField("store", storeMock)

        val storeBridge = mockk<TrackStoreBridge>(relaxed = true)
        every { storeBridge.persistToDjmixStore(any(), any()) } answers {
            persistCalls.incrementAndGet()
            Unit
        }
        setField("storeBridge", storeBridge)

        updatesFlow = mockk<MutableSharedFlow<String>>(relaxed = true)
        every { updatesFlow.tryEmit(any()) } answers {
            published.incrementAndGet()
            true
        }
        setField("_analysisUpdates", updatesFlow)

        uri = mockk<Uri>()
        every { uri.scheme } returns "https"
        every { uri.authority } returns "example.test"
        every { uri.isOpaque } returns false
        every { uri.getQueryParameter(any()) } returns null
        every { uri.toString() } returns "https://example.test/track"

        results = field("results")
        boundaryExecutor = field("boundaryVocalExecutor")
    }

    @After
    fun tearDown() {
        try {
            if (::analyzer.isInitialized) analyzer.release()
        } catch (_: Throwable) {
        }
        try {
            if (lockInstalled) sharedLockField?.set(DjmixHeavyJobLock, originalLock)
        } catch (_: Throwable) {
        }
        AppSettings.karaokeEnabled.value = savedKaraoke
        listenTogetherState.value = savedPartyState
        AutomixV2Stems.enabled = savedEnabled
        AutomixV2Stems.fourStemEnabled = savedFour
        unmockkAll()
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private data class Counts(
        val decodes: Int,
        val decodeHeld: Int,
        val freshEngine: Int,
        val lockAcquired: Int,
        val baselineStoredSaves: Int,
        val baselinePersist: Int,
        val baselinePublished: Int,
        val storedDuringLane: Int,
        val persistDuringLane: Int,
        val publishedDuringLane: Int,
        val finalIsBaseline: Boolean,
        val finalVocal0: Float,
    )

    private fun runWorkload(name: String, populateCache: Boolean, qaGuardOff: Boolean): Counts {
        every { DevOverrides.qaScnetGuardOff() } returns qaGuardOff
        decodes.set(0)
        decodeHeldSamples.set(0)
        storedSaves.set(0)
        persistCalls.set(0)
        published.set(0)
        lastStored.set(null)
        every {
            AudioDecoder.decodeRegionStereo(any(), any(), any(), any(), any(), any())
        } answers {
            decodes.incrementAndGet()
            if (DjmixHeavyJobLock.heldByCurrentThread) decodeHeldSamples.incrementAndGet()
            val from = arg<Double>(1)
            val to = arg<Double>(2)
            StereoPcm(dryLeft(from, to), dryRight(from, to), rate.toDouble()) to from
        }

        val baseline = baseline()
        results[trackId] = baseline
        // Caller pre-step, identical in both revisions (production whole-store block):
        storeMock.save(trackId, baseline)
        invokePrivate("persistAnalysis", arrayOf(String::class.java, TrackAnalysis::class.java), trackId, baseline)
        invokePrivate("emitUpdate", arrayOf(String::class.java), trackId)
        val baselineStored = storedSaves.get()
        val baselinePersist = persistCalls.get()
        val baselinePublished = published.get()

        if (populateCache) {
            for ((from, to) in BoundaryVocalCurve.windows(durationSec)) {
                val set = analyzer.stemSeparator.forTrack(trackId)
                    .separate(dryLeft(from, to), dryRight(from, to), rate, from)
                assertTrue("populate failed for window $from-$to", set != null && set.stemCount == 4)
            }
        }
        val engineBefore = engine.calls
        val lockBefore = countingLock.acquisitions.get()

        invokePrivate(
            "queueBoundaryVocalRefinement",
            arrayOf(String::class.java, Uri::class.java, TrackAnalysis::class.java),
            trackId, uri, baseline,
        )
        awaitBoundaryLane()

        val counts = Counts(
            decodes = decodes.get(),
            decodeHeld = decodeHeldSamples.get(),
            freshEngine = engine.calls - engineBefore,
            lockAcquired = if (lockInstalled) countingLock.acquisitions.get() - lockBefore else -1,
            baselineStoredSaves = baselineStored,
            baselinePersist = baselinePersist,
            baselinePublished = baselinePublished,
            storedDuringLane = storedSaves.get() - baselineStored,
            persistDuringLane = persistCalls.get() - baselinePersist,
            publishedDuringLane = published.get() - baselinePublished,
            finalIsBaseline = results[trackId] === baseline,
            finalVocal0 = (lastStored.get()?.vocalPresence50fps?.firstOrNull() ?: -1f),
        )
        println(
            "HARNESS workload=$name lockInstalled=$lockInstalled decodes=${counts.decodes} " +
                "decodeHeld=${counts.decodeHeld} freshEngine=${counts.freshEngine} lockAcquired=${counts.lockAcquired} " +
                "baselineStored=${counts.baselineStoredSaves} baselinePersist=${counts.baselinePersist} " +
                "baselinePublished=${counts.baselinePublished} storedDuring=${counts.storedDuringLane} " +
                "persistDuring=${counts.persistDuringLane} publishedDuring=${counts.publishedDuringLane} " +
                "finalIsBaseline=${counts.finalIsBaseline} finalVocal0=${counts.finalVocal0} " +
                "finalStoredIsBaseline=${lastStored.get() === baseline}",
        )
        // Identical in every workload and revision: baseline stored+published once each.
        assertEquals("baseline stored once", 1, counts.baselineStoredSaves)
        assertEquals("baseline persisted once", 1, counts.baselinePersist)
        assertEquals("baseline published once", 1, counts.baselinePublished)
        return counts
    }

    @Test
    fun nothingCachedSkipsDecodeSeparationAndLockAfterFix() {
        val c = runWorkload("nothing-cached", populateCache = false, qaGuardOff = false)
        assertEquals("no stereo decode", 0, c.decodes)
        assertEquals("no fresh separator call", 0, c.freshEngine)
        if (lockInstalled) assertEquals("no heavy-lock acquisition by this lane", 0, c.lockAcquired)
        assertEquals("decode never inside the lock means lock never taken", 0, c.decodeHeld)
        assertTrue("baseline analysis stands", c.finalIsBaseline)
        assertEquals(0, c.storedDuringLane)
        assertEquals(0, c.publishedDuringLane)
    }

    @Test
    fun cachedWindowsRefineFromCacheWithoutFreshSeparation() {
        val c = runWorkload("all-cached", populateCache = true, qaGuardOff = false)
        assertEquals("no fresh separator call from cache", 0, c.freshEngine)
        assertFalse("refined analysis replaces baseline", c.finalIsBaseline)
        assertEquals("refined re-stored once", 1, c.storedDuringLane)
        assertEquals(1, c.persistDuringLane)
        assertEquals("refined published once", 1, c.publishedDuringLane)
        assertEquals("both edge windows decoded for the curve", 2, c.decodes)
        assertBothEdgesStored()
    }

    @Test
    fun acceleratorExceptionKeepsFreshSeparationUnchanged() {
        val c = runWorkload("accelerator", populateCache = false, qaGuardOff = true)
        assertEquals("fresh separation runs as before", 2, c.freshEngine)
        assertEquals(2, c.decodes)
        assertEquals("both decodes inside the heavy lock", 2, c.decodeHeld)
        if (lockInstalled) assertEquals(2, c.lockAcquired)
        assertFalse(c.finalIsBaseline)
        assertEquals(1, c.storedDuringLane)
        assertEquals(1, c.publishedDuringLane)
        assertBothEdgesStored()
    }

    private fun assertBothEdgesStored() {
        val curve = requireNotNull(lastStored.get()).vocalPresence50fps
        val original = baseline().vocalPresence50fps
        assertEquals(original.size, curve.size)
        assertTrue("intro refined", curve.first() != original.first())
        assertTrue("outro refined", curve.last() != original.last())
        // Our 60-second fixture leaves seconds 24..28 outside both windows.
        assertEquals(original[26 * 50], curve[26 * 50])
    }

    private fun awaitBoundaryLane() {
        val latch = CountDownLatch(1)
        val deadline = System.currentTimeMillis() + 15_000L
        var queued = false
        while (!queued && System.currentTimeMillis() < deadline) {
            try {
                boundaryExecutor.execute { latch.countDown() }
                queued = true
            } catch (_: RejectedExecutionException) {
                Thread.sleep(10L)
            }
        }
        if (!queued || !latch.await(15L, TimeUnit.SECONDS)) {
            fail("boundary lane did not drain (queued=$queued)")
        }
    }

    private fun invokePrivate(name: String, types: Array<Class<*>>, vararg args: Any?) {
        val method = TrackAnalyzer::class.java.getDeclaredMethod(name, *types).apply { isAccessible = true }
        method.invoke(analyzer, *args)
    }

    private fun replaceLazyStemSeparator(value: StemSeparator) {
        val fields = TrackAnalyzer::class.java.declaredFields
            .filter { it.name.startsWith("stemSeparator") && Lazy::class.java.isAssignableFrom(it.type) }
        check(fields.isNotEmpty()) { "no lazy stemSeparator field" }
        fields.forEach { it.isAccessible = true; it.set(analyzer, lazyOf(value)) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String): T =
        TrackAnalyzer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(analyzer) as T

    private fun setField(name: String, value: Any) {
        TrackAnalyzer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(analyzer, value)
    }
}
