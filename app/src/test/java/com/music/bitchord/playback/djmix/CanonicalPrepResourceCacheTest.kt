package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.djmix.prep.CanonicalResourceCache
import com.music.bitchord.playback.djmix.prep.performanceStamp
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.AcousticProbeProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors

class CanonicalPrepResourceCacheTest {
    private fun pcm(start: Double) = LoopRegion(FloatArray(100) { it.toFloat() }, FloatArray(100), start)
    private fun pair() = PreparedPair("a", "b", djLevel = DjLevel.CLUB, state = PrepState.PREPARED,
        sampleRate = 1000, outRegion = pcm(10.0), inRegion = pcm(0.0), generation = 7, variantRevision = 1)

    @Test fun leasedPcmRemainsNonNullAndPinnedAcrossRefinementAndEviction() {
        val cache = CanonicalResourceCache(maxBytes = 800)
        val original = pair()
        val lease = requireNotNull(cache.lease(original))
        val refined = original.copy(outRegion = null, inRegion = null, variantRevision = 2)
        cache.putPcm("c", 1000, pcm(20.0))
        assertSame(original.outRegion, lease.outPcm)
        assertSame(original.inRegion, lease.inPcm)
        assertFalse(original.performanceStamp().matches(refined))
        assertNotNull(cache.pcm("a", 1000, 10.0, 10.1))
        assertNotNull(cache.pcm("b", 1000, 0.0, .1))
        assertTrue(cache.byteCount() > 800)
        lease.close()
        assertTrue(cache.byteCount() <= 800)
        lease.close() // release is idempotent
        assertTrue(cache.byteCount() >= 0)
    }

    @Test fun replanningDoesNotOverwriteOtherDecodedWindows() {
        val cache = CanonicalResourceCache(maxBytes = 4000)
        cache.putPcm("a", 1000, pcm(10.0))
        cache.putPcm("a", 1000, pcm(20.0))
        assertNotNull(cache.pcm("a", 1000, 10.02, 10.08))
        assertNotNull(cache.pcm("a", 1000, 20.02, 20.08))
        assertNull(cache.pcm("a", 48_000, 10.02, 10.08))
        assertEquals(20f, cache.pcm("a", 1000, 10.02, 10.08)!!.left.first(), 0f)
    }

    @Test fun failedStemReplacementLeavesOriginalDrySessionOpenAndConsumable() {
        val pick = LoopMix.Pick(100.0, 108.0, 4, .5, 120.0, 0.0, LoopMix.Check.MASK)
        val plan = LoopMix.Plan(pick, pick.copy(loopStart = 12.0, loopEnd = 20.0), 1.0, 4, 4, 4, 12)
        val dry = testPreparedLoopSession(plan, "a", "b", 1000, 7, "dry")
        val original = pair().copy(plan = plan, preparedSession = dry, preparedSessionNoStem = true,
            safeSession = dry, useNoStemVariant = true)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val host = object : PreparedSessionHost {
            override val stateFlow = MutableStateFlow<PreparedPair?>(original)
            override val scope = testScope
            override val executor = worker
            override fun isReleased() = false
            override fun currentGeneration() = 7L
            override fun nowMs() = 0L
            override fun mixExecutor(): MixExecutor? = null
            override fun inLevel(outId: String, inId: String) = 1f
            override fun highQuality() = false
            override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
                stateFlow.value = stateFlow.value?.let(transform)
            }
        }
        try {
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, _ -> null })
            val refused = mutableListOf<String>()
            assertNull(manager.prepareRenderer(original, useNoStemVariant = false) { refused += it })
            assertEquals(listOf("native_probe_plan_missing"), refused)
            assertSame(original, host.stateFlow.value)
            assertSame(dry, manager.consumePreparedSession("a", "b", 7, true))
            assertNull(host.stateFlow.value!!.preparedSession)
        } finally {
            dry.close()
            testScope.cancel()
            worker.shutdownNow()
        }
    }

    @Test fun consumePreparedSessionRefusesAMismatchedPlanAndLeavesItForTheRightConsumer() {
        val pick = LoopMix.Pick(100.0, 108.0, 4, .5, 120.0, 0.0, LoopMix.Check.MASK)
        val plan = LoopMix.Plan(pick, pick.copy(loopStart = 12.0, loopEnd = 20.0), 1.0, 4, 4, 4, 12)
        val dry = testPreparedLoopSession(plan, "a", "b", 1000, 7, "dry")
        val v1 = TransitionPlanV1(
            planId = "plan-7", generation = 7, outTrackId = "a", inTrackId = "b",
            djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.SUBTLE, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 10_000L,
            frozenEntryMs = 2_000L, swapDownbeatMs = 10_500L, overlapDurationMs = 1_000L, barDurationMs = 500L,
            recipeId = "S1", recipeName = "S1",
        )
        val original = pair().copy(plan = plan, transitionPlanV1 = v1, preparedSession = dry,
            preparedSessionNoStem = true, safeSession = dry, useNoStemVariant = true)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val host = object : PreparedSessionHost {
            override val stateFlow = MutableStateFlow<PreparedPair?>(original)
            override val scope = testScope
            override val executor = worker
            override fun isReleased() = false
            override fun currentGeneration() = 7L
            override fun nowMs() = 0L
            override fun mixExecutor(): MixExecutor? = null
            override fun inLevel(outId: String, inId: String) = 1f
            override fun highQuality() = false
            override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
                stateFlow.value = stateFlow.value?.let(transform)
            }
        }
        try {
            val manager = PreparedSessionManager(host, AcousticProbeProvider { _, _ -> null })
            assertNull(manager.consumePreparedSession("a", "b", 7, true, expectedPlanId = "plan-8"))
            assertSame(dry, host.stateFlow.value!!.preparedSession)
            assertSame(dry, manager.consumePreparedSession("a", "b", 7, true, expectedPlanId = "plan-7"))
            assertNull(host.stateFlow.value!!.preparedSession)
        } finally {
            dry.close()
            testScope.cancel()
            worker.shutdownNow()
        }
    }

    @Test fun hasStemsProbesContainmentAndKindsWithoutMutatingLruOrder() {
        fun stems(startSec: Double, includeBass: Boolean): StemSet {
            val frames = 100
            val left = hashMapOf(StemKind.VOCALS to FloatArray(frames))
            val right = hashMapOf(StemKind.VOCALS to FloatArray(frames))
            if (includeBass) {
                left[StemKind.BASS] = FloatArray(frames)
                right[StemKind.BASS] = FloatArray(frames)
            }
            return StemSet(1000, frames, startSec, left, right, stemCount = left.size, confidence = 0.9f)
        }
        // Two 2-stem entries = 2 * 100 * 2 * 4 * 2 = 3200 bytes; 3rd entry evicts eldest.
        val cache = CanonicalResourceCache(maxBytes = 3200)
        cache.putStems("a", stems(10.0, includeBass = true))
        cache.putStems("b", stems(20.0, includeBass = false))
        assertTrue(cache.hasStems("a", 1000, 10.01, 10.09, listOf(StemKind.VOCALS, StemKind.BASS)))
        assertFalse(cache.hasStems("b", 1000, 20.01, 20.09, listOf(StemKind.BASS)))
        assertFalse(cache.hasStems("a", 1000, 10.0, 10.2, listOf(StemKind.VOCALS)))
        // Probing "a" via hasStems must not refresh its LRU position, so adding "c" evicts "a" not "b".
        cache.putStems("c", stems(30.0, includeBass = true))
        assertFalse(cache.hasStems("a", 1000, 10.01, 10.09))
        assertTrue(cache.hasStems("b", 1000, 20.01, 20.09, listOf(StemKind.VOCALS)))
    }
    @Test fun exactLookupSkipsAStaleOrIncompleteFirstCoverAndKeepsSameBoundsFourStemResult() {
        val rate = 1000
        fun dry(start: Double, frames: Int, rightValue: Float = .3f) =
            LoopRegion(FloatArray(frames) { .2f }, FloatArray(frames) { rightValue }, start)
        fun put(cache: CanonicalResourceCache, region: LoopRegion, kinds: Set<StemKind>) {
            val channels = kinds.associateWith { FloatArray(region.left.size) }
            cache.putStems("a", StemSet(rate, region.left.size, region.start, channels, channels, kinds.size, 1f), region)
        }
        val cache = CanonicalResourceCache()
        val two = setOf(StemKind.VOCALS, StemKind.OTHER)
        val four = StemKind.entries.toSet()
        put(cache, dry(10.0, 1000), two)
        put(cache, dry(9.5, 2000, rightValue = .7f), four)
        assertNull(cache.stems("a", rate, dry(10.0, 1000), four))
        put(cache, dry(10.0, 1000), four)
        assertEquals(four, cache.stems("a", rate, dry(10.0, 1000), four)?.left?.keys)
        assertEquals(four, cache.stems("a", rate, dry(10.1, 800), four)?.left?.keys)
        assertNull(cache.stems("b", rate, dry(10.0, 1000), four))
        assertNull(cache.stems("a", 2000, dry(10.0, 1000), four))
    }

}
