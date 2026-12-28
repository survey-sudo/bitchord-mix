package com.music.bitchord.playback.engine

import android.app.Application
import com.music.bitchord.playback.smart.StemPrepOutcome
import com.music.bitchord.playback.smart.TrackAnalysis
import io.mockk.unmockkAll
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** Speculative B->C stem windows beside the armed A->B pair (no new harness; reuses StemAttemptRig). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineStemAttemptLookaheadTest {
    private var rig: StemAttemptRig? = null

    @After fun clean() { rig?.close(); unmockkAll() }

    private fun startedLookahead(holdSeparator: Boolean = true): StemAttemptRig {
        val r = StemAttemptRig().also { rig = it }
        r.dryWantsStems = false
        r.setQuality("song1", TrackAnalysis.QUALITY_FULL)
        r.setQuality("song2", TrackAnalysis.QUALITY_FULL)
        r.seedStemTiming()
        r.enableLookaheadStems(r.lookaheadPlan())
        if (holdSeparator) r.separator.gate.hold()
        r.start()
        r.await("lookahead stems to start") { r.lookaheadActive() && r.separator.running.get() == 1 }
        return r
    }

    /** The current pair's live target preempts the running non-live window and is not delayed. */
    @Test(timeout = 120_000)
    fun currentPairTargetPreemptsLookaheadWithoutDelay() {
        val r = startedLookahead()
        try {
            val calls = r.separator.calls.get()
            assertTrue("lookahead separation never started", calls >= 1)
            assertTrue("lookahead must be active", r.lookaheadActive())

            val gen = r.player.generationNow()
            r.issueCurrentTarget()
            // The lookahead window is held by the separator gate; reaching a second separation
            // means the live target was admitted without waiting for that window to finish.
            r.await("the current pair's target to reach the stem lane") {
                r.separator.calls.get() > calls && r.separator.running.get() == 1
            }
            assertEquals("the target owns the lane", 1, r.separator.running.get())
            r.separator.gate.release()
            r.await("the current pair's target to arm") { r.logged("STEM_UPGRADE_ARMED", gen) == 1 }
            assertEquals("target armed once", 1, r.logged("STEM_UPGRADE_ARMED", gen))
        } finally {
            r.separator.gate.release()
            r.releaseAll()
            r.close()
            rig = null
        }
    }

    /** A seek, skip, queue edit or AutoMix off cancels the lookahead even when the generation is kept. */
    @Test(timeout = 180_000)
    fun lookaheadCancelledOnTransportAndAutomixOff() {
        val actions: List<Pair<String, (StemAttemptRig) -> Unit>> = listOf(
            "skip" to { r: StemAttemptRig -> r.player.seekToNextMediaItem(); r.tick() },
            "seek" to { r: StemAttemptRig -> r.player.seekTo(10_000); r.tick() },
            "queue_edit" to { r: StemAttemptRig -> r.player.addMediaItem(r.item(5)); r.tick() },
            "automix_off" to { r: StemAttemptRig -> r.automixEnabled = false },
        )
        val failures = mutableListOf<String>()
        for ((name, action) in actions) {
            val r = StemAttemptRig()
            try {
                r.dryWantsStems = false
                r.setQuality("song1", TrackAnalysis.QUALITY_FULL)
                r.setQuality("song2", TrackAnalysis.QUALITY_FULL)
                r.seedStemTiming()
                r.enableLookaheadStems(r.lookaheadPlan())
                r.separator.gate.hold()
                r.start()
                r.await("lookahead stems to start for $name") {
                    r.lookaheadActive() && r.separator.running.get() == 1
                }
                action(r)
                r.await("lookahead cancellation on $name") { !r.lookaheadActive() }
                repeat(30) { r.tick() }
                assertFalse("lookahead restarted after $name", r.lookaheadActive())
            } catch (e: Throwable) {
                failures += "$name: ${e.message}\n${r.dump()}"
            } finally {
                r.separator.gate.release()
                r.releaseAll()
                r.close()
                unmockkAll()
            }
        }
        assertTrue(failures.joinToString("\n\n"), failures.isEmpty())
    }

    /** Lookahead windows are cached under the exact tape-asset keys a real B->C plan looks up. */
    @Test(timeout = 120_000)
    fun nextPairPlanFindsLookaheadWindowsBySameKeys() {
        val r = StemAttemptRig().also { rig = it }
        try {
            val b = StemRigTapes.songs.getValue("song1")
            val c = StemRigTapes.songs.getValue("song2")
            val windows = (40.0 to 50.0) to (0.0 to 10.0)
            r.showPlaying("song0")
            assertFalse(r.lane.lookaheadWindowCovered(b, windows.first))
            assertFalse(r.lane.lookaheadWindowCovered(c, windows.second))

            val outcome = runBlocking {
                r.lane.prepareLookaheadStems(
                    b, c, windows, { true },
                    remainingMs = { 600_000L },
                    unwantedReason = { null },
                )
            }
            assertEquals(StemPrepOutcome.READY, outcome)
            val separated = r.separator.calls.get()
            assertTrue("lookahead did not separate both windows", separated >= 2)
            assertTrue(r.lane.lookaheadWindowCovered(b, windows.first))
            assertTrue(r.lane.lookaheadWindowCovered(c, windows.second))
            assertFalse(
                "a different tape asset must be a different cache key",
                r.lane.lookaheadWindowCovered(b.copy(asset = "other-asset"), windows.first),
            )

            val token = r.lane.onStemTargetIssued(b.id, c.id, 99L)
            val live = runBlocking {
                r.lane.prepareEngineStems(b, c, windows.first, windows.second, { true }, token = token)
            }
            assertEquals(StemPrepOutcome.READY, live)
            assertEquals("a B->C plan must hit the lookahead cache", separated, r.separator.calls.get())
        } finally {
            r.releaseAll()
            r.close()
            rig = null
        }
    }

    /** Coverage landing behind a fresh-work memory wait must release the live target immediately. */
    @Test(timeout = 120_000)
    fun targetRechecksCoverageThatArrivesDuringMemoryWait() {
        val pssKb = AtomicLong(500_000L)
        val pssReads = AtomicInteger()
        val r = StemAttemptRig(appPssKb = { pssReads.incrementAndGet(); pssKb.get() }).also { rig = it }
        try {
            val a = StemRigTapes.songs.getValue("song1")
            val b = StemRigTapes.songs.getValue("song2")
            val out = 40.0 to 50.0
            val incoming = 0.0 to 10.0
            r.showPlaying(a.id)
            val token = r.lane.onStemTargetIssued(a.id, b.id, 100L)
            val outcome = runBlocking {
                val target = async(Dispatchers.Default) {
                    r.lane.prepareEngineStems(
                        a, b, out, incoming, { true }, cutoffMs = 2_000L,
                        transitionStartMs = 4_000L, token = token,
                    )
                }
                val readsBeforeTarget = pssReads.get()
                r.await("the target to reach the memory gate") { pssReads.get() > readsBeforeTarget }

                // Another owner completes the exact target windows while its fresh-work gate is closed.
                listOf(a to out, b to incoming).map { (tape, window) ->
                    async(Dispatchers.Default) {
                        val frames = ((window.second - window.first) * 48_000).toInt()
                        r.lane.stemSeparator.separateFor(
                            "${tape.id}|test-asset-${tape.id}", FloatArray(frames), FloatArray(frames),
                            48_000, window.first,
                        )
                    }
                }.forEach { assertTrue("the other owner did not populate the cache", it.await() != null) }
                assertTrue(r.lane.stemSeparator.hasCachedCoverage("${a.id}|test-asset-${a.id}", 48_000, out.first, out.second))
                target.await()
            }
            assertEquals(StemPrepOutcome.READY, outcome)
        } finally {
            r.releaseAll()
            r.close()
            rig = null
        }
    }
}
