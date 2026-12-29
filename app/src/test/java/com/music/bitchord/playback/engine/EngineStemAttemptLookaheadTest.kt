package com.music.bitchord.playback.engine

import android.app.Application
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.smart.StemPrepOutcome
import com.music.bitchord.playback.smart.TrackAnalysis
import io.mockk.every
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
        val memoryGate = CompletableDeferred<Unit>()
        val r = StemAttemptRig(appPssKb = { memoryGate.complete(Unit); 500_000L }).also { rig = it }
        try {
            val a = StemRigTapes.songs.getValue("song1")
            val b = StemRigTapes.songs.getValue("song2")
            val out = 40.0 to 50.0
            val incoming = 0.0 to 10.0
            r.showPlaying(a.id)
            val token = r.lane.onStemTargetIssued(a.id, b.id, 100L)
            val outcome = runBlocking(Dispatchers.Default) {
                val target = async {
                    r.lane.prepareEngineStems(
                        a, b, out, incoming, { true }, cutoffMs = 46_000L,
                        transitionStartMs = 50_000L, token = token,
                    )
                }
                try {
                    // Wait off the player clock: the rig's idle player would overwrite showPlaying().
                    withTimeout(10_000L) { memoryGate.await() }
                    for ((tape, window) in listOf(a to out, b to incoming)) {
                        val pcm = requireNotNull(tape.region(window))
                        assertTrue(r.lane.stemSeparator.prefetch(
                            "${tape.id}|${tape.asset}", pcm.left, pcm.right, 48_000, pcm.start,
                        ))
                        assertTrue(r.lane.lookaheadWindowCovered(tape, window))
                    }
                    withTimeoutOrNull(5_000L) { target.await() }
                } finally {
                    target.cancelAndJoin()
                }
            }
            assertEquals("only the cache producer should separate", 2, r.separator.calls.get())
            assertEquals("both windows covered while memory is still full", StemPrepOutcome.READY, outcome)
        } finally {
            r.releaseAll()
            r.close()
            rig = null
        }
    }

    /**
     * M6, 29 Dec: separation stood still from every commit to the handover, about 37 s a song, and a short next song
     * missed its stems by less. Behind its QA switch the next pair's work goes on; without it nothing changes.
     */
    @Test(timeout = 180_000)
    fun nextPairWorksThroughTheMixOnlyBehindItsSwitch() {
        for (on in listOf(false, true)) {
            val r = StemAttemptRig()
            try {
                every { DevOverrides.qaStemsThroughMix() } returns on
                r.dryWantsStems = false
                r.setQuality("song1", TrackAnalysis.QUALITY_FULL)
                r.setQuality("song2", TrackAnalysis.QUALITY_FULL)
                // Fast enough that both 20 s windows fit: only then is the first one started at all.
                r.schedule.timings.record(10.0, 1_000L)
                // The next exit leaves time for the second window after a first one held up to the commit.
                r.enableLookaheadStems(r.lookaheadPlan(exitMs = 55_000L))
                r.separator.gate.hold()
                r.start()
                r.player.seekTo(47_000)
                r.await("lookahead stems to start, switch $on") { r.lookaheadActive() && r.separator.running.get() == 1 }
                r.play("the commit") { r.count("SCRIPT_COMMITTED") > 0 }
                if (!on) {
                    r.await("the commit to stop the lookahead") { !r.lookaheadActive() && r.separator.running.get() == 0 }
                    continue
                }
                assertTrue("the commit stopped the lookahead\n${r.dump()}", r.lookaheadActive())
                assertEquals(1, r.separator.running.get())
                val ends = EnginePlayer::class.java.getDeclaredField("mixEndsAtMs").apply { isAccessible = true }.get(r.player) as Long
                val left = ends - android.os.SystemClock.elapsedRealtime()
                assertTrue("a 2 s mix cannot have $left ms left at its commit", left in 1L..3_000L)
                val calls = r.separator.calls.get()
                r.separator.gate.release()
                r.await("the second window during the mix") { r.separator.calls.get() > calls }
                assertEquals("the mix was already over", 0, r.count("HANDOVER"))
                r.play("the handover") { r.count("HANDOVER") > 0 }
                r.await("the lookahead to end with its mix") { !r.lookaheadActive() }
            } finally {
                r.separator.gate.release()
                r.releaseAll()
                r.close()
                unmockkAll()
            }
        }
    }

    /** During a mix the app's memory limit holds as ever: no room, no separation. */
    @Test(timeout = 120_000)
    fun memoryLimitHoldsThroughTheMix() {
        for ((pssKb, on, runs) in listOf(Triple(500_000L, true, false), Triple(250_000L, true, true), Triple(250_000L, false, false))) {
            val r = StemAttemptRig(appPssKb = { pssKb })
            try {
                every { DevOverrides.qaStemsThroughMix() } returns on
                val b = StemRigTapes.songs.getValue("song1")
                val c = StemRigTapes.songs.getValue("song2")
                r.showPlaying("song0")
                r.lane.onStemGeneration(7L)
                r.lane.onStemCommit("song0", b.id, 7L)
                val outcome = runBlocking(Dispatchers.Default) {
                    withTimeoutOrNull(if (runs) 20_000L else 2_000L) {
                        r.lane.prepareLookaheadStems(b, c, (40.0 to 50.0) to (0.0 to 10.0), { true }, remainingMs = { 600_000L })
                    }
                }
                val what = "PSS $pssKb KB, switch $on"
                assertEquals(what, if (runs) StemPrepOutcome.READY else null, outcome)
                assertEquals(what, if (runs) 2 else 0, r.separator.calls.get())
            } finally {
                r.releaseAll()
                r.close()
                unmockkAll()
            }
        }
    }
}
