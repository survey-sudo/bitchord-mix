package com.music.bitchord.playback.engine

import android.app.Application
import androidx.media3.common.Player
import com.music.bitchord.playback.smart.StemGateDecision
import io.mockk.unmockkAll
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** Where the first attempt is when the listener acts. */
internal enum class AttemptStage { BEFORE_TARGET, QUEUED, SEPARATING, COMMIT_HOLD, AFTER_MISS, LATE_STEMS, LATE_BUILD }

internal enum class Transport { PAUSE, SEEK_BACK, SEEK_PAST_CUTOFF, SEEK_PAST_EXIT, SKIP, QUEUE_EDIT, REPLAN, RELEASE }

/**
 * Transport against a live stem attempt. The dry mix's exit is at 56.8 s of a 60 s song and the upgrade's
 * cutoff 23 s before it (33.8 s). Every case ends the same way: one attempt ending, nothing published for a
 * dead attempt, the permit free, the armed floor mixes into the next song and that pair's preparation runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineStemAttemptTransportTest {
    private var rig: StemAttemptRig? = null

    @After fun clean() { rig?.close(); unmockkAll() }

    @Test fun beforeTheTarget() = every(AttemptStage.BEFORE_TARGET)
    @Test fun whileQueued() = every(AttemptStage.QUEUED)
    @Test fun whileSeparating() = every(AttemptStage.SEPARATING)
    @Test fun atTheCommitHold() = every(AttemptStage.COMMIT_HOLD)
    @Test fun afterAMiss() = every(AttemptStage.AFTER_MISS)
    @Test fun onALateSeparation() = every(AttemptStage.LATE_STEMS)
    @Test fun onALateBuild() = every(AttemptStage.LATE_BUILD)

    /**
     * Deterministic virtual-clock race: the stem lane is held by a latch while the rig
     * waits in [StemAttemptRig.await] for separation to start. A releaser thread frees
     * the lane on an event: either the shown position is unchanged after 3 s (the
     * admission freeze held the clock), or it has been carried past the cold-target
     * lead (transitionStart 56800 - position < 45000, i.e. position > 11800), with a
     * 25 s guard. Without the admission freeze in await/play/settle the wait itself
     * advances virtual time past the lead, admission defers at the fresh-separation
     * boundary and the separator is never called (the mock session still arms, which
     * is why the call count is asserted, not just the arm). With the freeze the clock
     * stays put while the lane is held, so separation starts on release. No CPU load.
     */
    @Test(timeout = 120_000)
    fun heldLaneAdmissionSurvivesWaits() {
        val r = StemAttemptRig().also { rig = it }
        try {
            r.blockStemLane()
            r.separator.gate.hold()
            r.start()
            r.play("the target") { r.count("STEM_TARGET") == 1 }
            val gen = r.tokens.first().generation
            // Position is sampled by the await predicate on the test (main) thread;
            // the releaser thread only reads the atomics (player reads are main-only).
            val posNow = AtomicLong(-1)
            val posAtRelease = AtomicLong(-1)
            val released = AtomicBoolean(false)
            val releaser = Thread {
                val guardUntil = System.nanoTime() + 25_000_000_000L
                // First main-thread position sample, then Event 1 (freeze held):
                // position unchanged after 3 s of waiting -> release now.
                while (posNow.get() < 0 && System.nanoTime() < guardUntil) {
                    try { Thread.sleep(5) } catch (e: InterruptedException) { break }
                }
                val startPos = posNow.get()
                try { Thread.sleep(3_000) } catch (e: InterruptedException) { /* fall through */ }
                val frozen = startPos >= 0 && kotlin.math.abs(posNow.get() - startPos) <= 2L
                if (!frozen) {
                    // Event 2 (clock ran away): release once past the lead, or at the guard.
                    while (!released.get() && System.nanoTime() < guardUntil) {
                        if (posNow.get() > 12_500L) break
                        try { Thread.sleep(10) } catch (e: InterruptedException) { break }
                    }
                }
                posAtRelease.set(posNow.get())
                released.set(true)
                r.releaseLaneBlocker()
            }.apply { isDaemon = true; start() }
            r.await("separation to start after the lane frees") {
                posNow.set(runCatching { r.player.currentPosition }.getOrDefault(-1L))
                r.separator.running.get() == 1
            }
            releaser.join(5_000)
            r.releaseAll()
            r.settle()
            assertTrue("separator never called (posAtRelease=${posAtRelease.get()})", r.separator.calls.get() > 0)
            assertEquals("armed", 1, r.logged("STEM_UPGRADE_ARMED", gen))
        } finally {
            r.releaseAll()
            r.close()
            rig = null
            unmockkAll()
        }
    }

    /**
     * Companion case: the freeze must not hide production's own rule. With the lane
     * held, the song really seeks past the upgrade cutoff (position 40000 > 33800);
     * on release the attempt must still end MISSED without separating, and the dry
     * floor keeps playing.
     */
    @Test(timeout = 120_000)
    fun heldLanePastCutoffMissesDry() {
        val r = StemAttemptRig().also { rig = it }
        try {
            r.blockStemLane()
            r.separator.gate.hold()
            r.start()
            r.play("the target") { r.count("STEM_TARGET") == 1 }
            val gen = r.tokens.first().generation
            r.player.seekTo(40_000)
            r.await("the seek") { r.player.currentPosition >= 40_000 }
            r.releaseLaneBlocker()
            r.await("the deadline miss") { r.logged("STEM_UPGRADE_MISSED", gen) == 1 }
            r.releaseAll()
            r.settle()
            assertEquals("separator called past cutoff", 0, r.separator.calls.get())
            assertEquals("armed past cutoff", 0, r.logged("STEM_UPGRADE_ARMED", gen))
            assertEquals("the miss", 1, r.logged("STEM_UPGRADE_MISSED", gen))
            assertTrue("dry floor playing", r.player.planId()?.startsWith("dry") == true)
        } finally {
            r.releaseAll()
            r.close()
            rig = null
            unmockkAll()
        }
    }

    /** The guard is on and the app is full: the target waits its turn, and runs once there is room. */
    @Test(timeout = 120_000)
    fun aFullAppHoldsTheTargetUntilThereIsRoom() {
        val pssKb = AtomicLong(450_000)
        val r = StemAttemptRig(appPssKb = pssKb::get).also { rig = it }
        try {
            r.start()
            r.play("the target") { r.count("STEM_TARGET") == 1 }
            val gen = r.tokens.first().generation
            val until = System.nanoTime() + 3_000_000_000L
            r.await("three seconds of waiting") { System.nanoTime() >= until }
            assertEquals("separated in a full app", 0, r.separator.calls.get())
            assertEquals("given up while waiting", 0, r.endings(gen))
            pssKb.set(250_000)
            r.await("the upgrade once there is room") { r.endings(gen) == 1 }
            assertEquals("armed", 1, r.logged("STEM_UPGRADE_ARMED", gen))
        } finally {
            r.releaseAll()
            r.close()
            rig = null
            unmockkAll()
        }
    }

    /** No room before the cutoff, or no staged model at all: nothing separates and the dry mix plays. */
    @Test(timeout = 120_000)
    fun withoutRoomOrTheStagedModelTheDryMixPlays() {
        for (staged in listOf(true, false)) {
            val r = StemAttemptRig(appPssKb = { if (staged) 450_000L else 250_000L }, staged = staged).also { rig = it }
            try {
                r.start()
                r.play("the target") { r.count("STEM_TARGET") == 1 }
                val gen = r.tokens.first().generation
                if (staged) {
                    r.player.seekTo(40_000)
                    r.await("the seek") { r.player.currentPosition >= 40_000 }
                }
                r.await("the miss, staged=$staged") { r.logged("STEM_UPGRADE_MISSED", gen) == 1 }
                r.settle()
                assertEquals("separated, staged=$staged", 0, r.separator.calls.get())
                assertEquals("armed, staged=$staged", 0, r.logged("STEM_UPGRADE_ARMED", gen))
                assertTrue("dry mix, staged=$staged", r.player.planId()?.startsWith("dry") == true)
            } finally {
                r.releaseAll()
                r.close()
                rig = null
                unmockkAll()
            }
        }
    }

    /** Phone, 28 Dec: the re-planned mix still wanted stems, but only the first plan's target was ever asked for. */
    @Test fun aReplannedMixGetsItsOwnStems() = replanned(oldRunStopsItself = true)

    /** The old separation comes back late and logs its miss: that must not close the new plan's target. */
    @Test fun aLateOldRunDoesNotCloseTheNewTarget() = replanned(oldRunStopsItself = false)

    private fun replanned(oldRunStopsItself: Boolean) {
        val r = StemAttemptRig().also { rig = it }
        r.replanWantsStems = true
        arrive(r, if (oldRunStopsItself) AttemptStage.SEPARATING else AttemptStage.LATE_STEMS)
        val gen = r.tokens.single().generation
        r.replanOnAnalysis()
        r.await("the new plan's own target") { r.tokens.size == 2 }
        assertEquals(1, r.count("ANALYSIS_REPLAN_ARMED"))
        assertEquals("both targets belong to this pair", listOf(gen, gen), r.targets())
        r.releaseAll()
        r.await("the new plan's stems") { r.logged("STEM_UPGRADE_ARMED", gen) == 1 }
        r.settle()
        r.assertLaneFree()
        assertEquals("stem-$gen", r.player.planId())
        assertEquals("the old target's miss", 1, r.logged("STEM_UPGRADE_MISSED", gen))
    }

    private fun every(stage: AttemptStage) {
        val failures = mutableListOf<String>()
        val only = System.getProperty("bitchord.stem.only")?.let { Transport.valueOf(it) }
        for (action in Transport.entries) {
            if (only != null && action != only) continue
            val r = StemAttemptRig().also { rig = it }
            try {
                case(r, stage, action)
            } catch (e: Throwable) {
                failures += "$stage + $action: ${e.message}\n${r.dump()}"
            } finally {
                r.close()
                rig = null
                unmockkAll()
            }
        }
        assertTrue(failures.joinToString("\n\n", "${failures.size} of ${Transport.entries.size} cases\n"), failures.isEmpty())
    }

    private fun case(r: StemAttemptRig, stage: AttemptStage, action: Transport) {
        arrive(r, stage)
        val old = r.tokens.firstOrNull()
        val oldEndings = old?.let { r.endings(it.generation) } ?: 0
        act(r, stage, action)
        r.releaseAll()
        if (action == Transport.RELEASE) {
            r.settle()
            r.assertLaneFree()
            assertNothingPublishedAfterRelease(r, old?.generation)
            return
        }
        if (stage != AttemptStage.COMMIT_HOLD) r.await("an armed floor") { r.player.planId() != null || r.count("FALLBACK_ARMED") > 0 }
        r.settle()
        r.assertLaneFree()
        assertAttempts(r)
        val survives = action == Transport.PAUSE || action == Transport.SEEK_BACK
        val first = r.tokens.firstOrNull()
        if (first == null) {
            // The attempt expired before any target was issued (production checks expiry
            // before onStemTargetIssued): a miss is logged, no token exists, and the
            // floor/next-pair checks in playOn are the remaining contract.
            assertEquals("targets for a pre-issue expiry", emptyList<Long>(), r.targets())
            assertTrue("pre-issue expiry logged no miss", r.count("STEM_UPGRADE_MISSED") > 0)
            playOn(r, action)
            return
        }
        val gen = first.generation
        when {
            stage == AttemptStage.COMMIT_HOLD || stage == AttemptStage.AFTER_MISS -> {
                assertEquals("armed", 0, r.logged("STEM_UPGRADE_ARMED", gen))
                if (stage == AttemptStage.AFTER_MISS) {
                    assertEquals("the miss", 1, oldEndings)
                    assertEquals("endings after the miss", 1, r.endings(gen))
                }
            }
            survives -> {
                assertEquals("armed", 1, r.logged("STEM_UPGRADE_ARMED", gen))
                assertEquals("endings", 1, r.endings(gen))
                assertEquals("stem-$gen", r.player.planId())
            }
            stage == AttemptStage.BEFORE_TARGET -> Unit // the first target is the one issued after the action
            else -> {
                assertEquals("armed", 0, r.logged("STEM_UPGRADE_ARMED", gen))
                assertEquals("submitted", false, r.built.any { it.generation == gen && it.submitted.get() })
                // A superseded attempt logs no ending today; one that still owns the generation logs exactly one.
                if (r.player.generationNow() == gen) assertEquals("endings", 1, r.endings(gen))
                else assertTrue("endings ${r.endings(gen)}", r.endings(gen) <= 1)
            }
        }
        playOn(r, action)
    }

    /** Brings the first attempt to [stage] and leaves it there, held by a latch. */
    private fun arrive(r: StemAttemptRig, stage: AttemptStage) {
        when (stage) {
            AttemptStage.BEFORE_TARGET -> { r.dryGate.hold(); r.separator.gate.hold() }
            AttemptStage.QUEUED -> { r.blockStemLane(); r.separator.gate.hold() }
            AttemptStage.SEPARATING -> r.separator.gate.hold()
            AttemptStage.COMMIT_HOLD, AttemptStage.LATE_STEMS -> { r.separator.polls = false; r.separator.gate.hold() }
            AttemptStage.AFTER_MISS -> r.failNextBuild = true
            AttemptStage.LATE_BUILD -> r.buildGate.hold()
        }
        r.start()
        r.play("the stage") {
            when (stage) {
                AttemptStage.BEFORE_TARGET -> r.dryGate.entered.get() > 0 && r.player.isPlaying
                AttemptStage.QUEUED -> r.count("STEM_TARGET") == 1
                AttemptStage.SEPARATING, AttemptStage.LATE_STEMS, AttemptStage.COMMIT_HOLD -> r.separator.running.get() == 1
                AttemptStage.AFTER_MISS -> r.count("STEM_UPGRADE_MISSED") == 1
                AttemptStage.LATE_BUILD -> r.buildGate.entered.get() > 0
            }
        }
        if (stage == AttemptStage.COMMIT_HOLD) {
            r.player.seekTo(55_800)
            r.play("the commit") { r.count("SCRIPT_STARTED") > 0 }
            assertEquals("handed over already", 0, r.count("HANDOVER"))
        }
    }

    private fun act(r: StemAttemptRig, stage: AttemptStage, action: Transport) {
        val seeks = r.count("USER_SEEK") + r.count("USER_SKIP")
        fun seek(ms: Long) {
            r.player.seekTo(ms)
            r.await("the seek") { r.count("USER_SEEK") + r.count("USER_SKIP") > seeks }
        }
        when (action) {
            Transport.PAUSE -> {
                r.player.pause()
                repeat(20) { r.tick() }
                r.player.play()
                r.tick()
            }
            Transport.SEEK_BACK -> seek(100)
            Transport.SEEK_PAST_CUTOFF -> seek(40_000)
            Transport.SEEK_PAST_EXIT -> seek(57_900)
            Transport.SKIP -> {
                r.player.seekToNextMediaItem()
                r.await("the skip") { r.count("USER_SEEK") + r.count("USER_SKIP") > seeks }
            }
            Transport.QUEUE_EDIT -> {
                r.player.addMediaItem(r.player.currentMediaItemIndex + 1, r.item(5))
                r.tick()
            }
            Transport.REPLAN -> {
                r.replanOnAnalysis()
                if (stage != AttemptStage.BEFORE_TARGET && stage != AttemptStage.COMMIT_HOLD)
                    r.await("the replan") { r.count("ANALYSIS_REPLAN_ARMED") > 0 }
                else r.tick()
            }
            Transport.RELEASE -> r.release()
        }
    }

    private fun assertNothingPublishedAfterRelease(r: StemAttemptRig, generation: Long?) {
        assertEquals("stem submitted", false, r.built.any { it.submitted.get() })
        assertEquals("stem retained", false, r.retained.any { p -> r.built.any { it.pair === p } })
        if (generation != null) assertEquals("armed", 0, r.logged("STEM_UPGRADE_ARMED", generation))
        else assertEquals("targets", 0, r.targets().size)
        r.lines.clear()
        repeat(50) { r.tick() }
        assertEquals("lines after release", emptyList<String>(), r.lines)
    }

    /** What must hold for every attempt there has been, not only the first. */
    private fun assertAttempts(r: StemAttemptRig) {
        assertEquals("one target per generation", r.targets().distinct(), r.targets())
        assertEquals("every target reached the schedule", r.targets(), r.tokens.map { it.generation })
        for (token in r.tokens) {
            val gen = token.generation
            assertTrue("generation $gen has ${r.endings(gen)} endings", r.endings(gen) <= 1)
            assertTrue("generation $gen never ended", gen in r.closed || r.logged("STEM_UPGRADE_ARMED", gen) == 1)
            if (r.logged("STEM_UPGRADE_ARMED", gen) == 0) assertTrue("generation $gen can still work", r.inert(token))
        }
        // No stem result of a generation that is over is ever handed to the engine.
        for (stem in r.built) if (stem.submitted.get())
            assertEquals("submitted but not armed", 1, r.logged("STEM_UPGRADE_ARMED", stem.generation))
    }

    /** The armed floor still mixes into the next song, and that pair's own preparation starts and completes. */
    private fun playOn(r: StemAttemptRig, action: Transport) {
        if (!r.player.playWhenReady) r.player.play()
        if (r.count("HANDOVER") == 0 || action != Transport.PAUSE) {
            // From just before the mix, unless one is already sounding. A mix still
            // sounding finishes first (await pumps its overlap through); seeking under
            // it would race the handover, and skipping the seek would strand the play
            // budget a full song away from the exit. Already past 55 s the armed mix
            // is imminent: no seek, play crosses it as staged.
            if (r.player.currentPosition < 55_000) {
                val sounding = r.player.currentMediaItem!!.mediaId
                r.await("a sounding mix to finish") {
                    r.player.currentMediaItem?.mediaId != sounding || r.player.mixTimeline?.running != true
                }
                if (r.player.currentPosition < 55_000) {
                    // A skip, queue edit or replan from act() may still be waiting for the engine's
                    // next render to arm the new pair and issue its stem target. Fast-forwarding past
                    // the cutoff first issues that target at 55 s and it legitimately misses; let the
                    // pair arm and its stems finish at the current position before the jump.
                    r.play("the current pair's script") { r.logged("SCRIPT_ARMED", r.player.generationNow()) > 0 }
                    r.settle()
                    r.player.seekTo(55_000)
                }
            }
        }
        val from = r.player.currentMediaItem!!.mediaId
        val handovers = r.count("HANDOVER")
        val boundaries = r.count("GAPLESS_BOUNDARY")
        val targets = r.tokens.size
        val heard = r.framesHeard
        r.play("the next song") {
            r.player.currentMediaItem?.mediaId != from && r.count("HANDOVER") + r.count("GAPLESS_BOUNDARY") > handovers + boundaries
        }
        assertEquals(Player.STATE_READY, r.player.playbackState)
        assertTrue("nothing heard", r.framesHeard > heard)
        // Past the exit there is no room for a planned mix: the safety-net fade or the join is the floor there.
        if (action != Transport.SEEK_PAST_EXIT) assertEquals("the floor's handover", handovers + 1, r.count("HANDOVER"))
        r.play("the next pair's target") { r.tokens.size > targets }
        r.settle()
        r.assertLaneFree()
        assertAttempts(r)
        val next = r.tokens.last()
        assertEquals("the next pair armed its stems", 1, r.logged("STEM_UPGRADE_ARMED", next.generation))
        val a = r.player.currentMediaItemIndex
        val after = r.player.getMediaItemAt(a + 1).mediaId to r.player.getMediaItemAt(a + 2).mediaId
        assertEquals("the pair after that may prefetch", StemGateDecision.RUN, r.prefetchDecision(after.first, after.second))
    }

    /** Random listening around held attempts, from a fixed list of seeds. */
    @Test(timeout = 120_000)
    fun seededTransportAroundAttempts() {
        val seeds = System.getProperty("bitchord.stem.seeds")?.split(',')?.map { it.trim().toLong() }
            ?: listOf(1L, 2L, 3L, 5L, 8L, 13L, 21L, 34L, 55L, 89L)
        val until = System.nanoTime() + 60_000_000_000L
        var done = 0
        for (seed in seeds) {
            if (System.nanoTime() > until) break
            val r = StemAttemptRig().also { rig = it }
            val ops = mutableListOf<String>()
            try {
                random(r, Random(seed), ops)
            } catch (e: Throwable) {
                throw AssertionError("seed=$seed (-Pbitchord.stem.seeds=$seed)\nops=$ops\n${r.dump()}\n${e.message}", e)
            } finally {
                r.close()
                rig = null
                unmockkAll()
            }
            done++
        }
        println("ENGINE_STEM_SEEDS ran=$done of=${seeds.size}")
        assertTrue("only $done seeds fitted the time limit", done >= seeds.size / 2)
    }

    private fun random(r: StemAttemptRig, random: Random, ops: MutableList<String>) {
        r.separator.gate.hold()
        r.start()
        r.play("playback") { r.player.isPlaying }
        repeat(14) {
            val at = r.player.currentMediaItemIndex
            val room = at + 3 < r.player.mediaItemCount
            val op = random.nextInt(14)
            ops += "$op@${r.player.currentMediaItem?.mediaId}:${r.player.currentPosition / 1000}"
            when (op) {
                0 -> r.separator.gate.hold()
                1 -> r.separator.gate.release()
                2 -> r.buildGate.hold()
                3 -> r.buildGate.release()
                4 -> r.separator.polls = !r.separator.polls
                5 -> r.failNextBuild = true
                6 -> r.player.seekTo(random.nextInt(2_000).toLong())
                7 -> r.player.seekTo(34_000L + random.nextInt(20_000))
                8 -> r.player.seekTo(55_000L + random.nextInt(3_000))
                9 -> if (room) r.player.seekToNextMediaItem()
                10 -> { r.player.pause(); repeat(random.nextInt(10)) { r.tick() }; r.player.play() }
                11 -> if (r.player.mediaItemCount < 9) r.player.addMediaItem(at + 1, r.item(random.nextInt(6)))
                12 -> r.replanOnAnalysis()
                else -> repeat(20 + random.nextInt(60)) { r.tick() }
            }
            repeat(random.nextInt(8)) { r.tick() }
            // Keep a few songs ahead, and never let the queue run out under the walk.
            if (r.player.currentMediaItemIndex + 3 >= r.player.mediaItemCount) r.player.addMediaItem(r.item(random.nextInt(6)))
        }
        r.releaseAll()
        r.separator.polls = true
        r.failNextBuild = false
        if (random.nextBoolean()) {
            r.release()
            r.settle()
            r.assertLaneFree()
            return
        }
        if (!r.player.playWhenReady) r.player.play()
        repeat(30) { r.tick() }
        r.settle()
        r.assertLaneFree()
        assertAttempts(r)
        val from = r.player.currentMediaItemIndex
        // As in playOn: let a sounding mix finish before seeking near the exit.
        if (r.player.currentPosition < 55_000) {
            r.await("a sounding mix to finish") {
                r.player.currentMediaItemIndex > from || r.player.mixTimeline?.running != true
            }
            if (r.player.currentMediaItemIndex <= from && r.player.currentPosition < 55_000) r.player.seekTo(55_000)
        }
        r.play("the next song") { r.player.currentMediaItemIndex > from }
        r.settle()
        r.assertLaneFree()
    }
}
