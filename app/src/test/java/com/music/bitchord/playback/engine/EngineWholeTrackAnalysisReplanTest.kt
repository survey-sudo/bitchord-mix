package com.music.bitchord.playback.engine

import android.app.Application
import io.mockk.unmockkAll
import java.util.concurrent.locks.LockSupport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Whole-track analysis reaches EnginePlayer through analysisUpdates after the head/tail script is
 * armed. The richer candidate here starts at a different source frame, so if it were installed its
 * plan id, commit/start/handover positions and heard PCM would all differ from the untouched script.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineWholeTrackAnalysisReplanTest {
    private var rig: StemAttemptRig? = null

    @After fun clean() { rig?.close(); unmockkAll() }

    private enum class Arrival { NEVER, AFTER_CUTOFF, EARLY_CONTROL, FINISH_AFTER_COMMIT, AFTER_COMMIT_WITH_NATIVE_PROBE }

    private class Pcm {
        var samples = FloatArray(1 shl 20)
        var count = 0
        fun add(left: Float, right: Float) {
            if (count + 2 > CAPTURED_FRAMES * 2) return
            if (count + 2 > samples.size) samples = samples.copyOf(samples.size * 2)
            samples[count++] = left
            samples[count++] = right
        }
    }

    private class Result(
        val pcm: Pcm,
        val frames: Long,
        val gen: Long,
        val planAtCommit: String?,
        val genAtCommit: Long,
        val armed: List<Long>,
        val committed: List<Long>,
        val started: List<Long>,
        val handover: List<Long>,
        val events: List<String>,
        val replans: Int,
        val replanArmed: Int,
        val replanTaken: Int,
        val missed: List<String>,
        val refused: List<String>,
        val contract: LongArray,
        val stats: LongArray,
    )

    private fun frame(r: StemAttemptRig, name: String, gen: Long): List<Long> = r.lines
        .filter { it.startsWith("$name ") && r.generationOf(it) == gen }
        .map { it.substringAfter(" frame=").substringBefore(' ').toLong().also { assertNotEquals("$name has no frame", -1L, it) } }

    private fun run(arrival: Arrival, callbackPrepared: Boolean = false): Result {
        val r = StemAttemptRig(callbackOptIn = callbackPrepared).also { rig = it }
        r.withoutStemUpgrades()
        r.replanShiftFrames = 24_000L
        if (arrival == Arrival.FINISH_AFTER_COMMIT) r.replanGate.hold()
        val pcm = Pcm()
        Speaker.heard = { left, right -> pcm.add(left, right) }
        r.start()
        r.play("the first script armed") { r.count("SCRIPT_ARMED") > 0 && r.player.planId() != null }
        val gen = r.player.generationNow()
        val initialPlan = r.player.planId()
        assertEquals("dry-$gen", initialPlan)
        var emittedAt = -1L
        var planAtCommit: String? = null
        var genAtCommit = -1L
        var committedSeen = false
        var finishReleased = false
        var probeSent = false
        var ticks = 0
        while (ticks++ < 5_000) {
            r.tick()
            val pos = r.sourceMs()
            if (arrival == Arrival.FINISH_AFTER_COMMIT && emittedAt < 0 && pos >= 33_000L) {
                r.replanOnAnalysis()
                emittedAt = pos
                r.await("replacement work to begin before the cutoff") { r.replanGate.entered.get() > 0 }
                assertEquals("one in-flight candidate", 1, r.replanGate.entered.get())
                assertEquals("no renderer handed over while building", 0, r.replanTaken.get())
            }
            if (arrival == Arrival.AFTER_CUTOFF && emittedAt < 0 && pos > 36_800L) {
                r.replanOnAnalysis()
                emittedAt = pos
            }
            if (arrival == Arrival.EARLY_CONTROL && emittedAt < 0 && pos >= 33_000L) {
                r.replanOnAnalysis()
                emittedAt = pos
                r.await("the in-time richer script to arm") { r.count("ANALYSIS_REPLAN_ARMED") > 0 }
                assertEquals("replan-$gen", r.player.planId())
                assertEquals(gen, r.player.generationNow())
            }
            if (!committedSeen && r.count("SCRIPT_COMMITTED") > 0) {
                committedSeen = true
                planAtCommit = r.player.planId()
                genAtCommit = r.player.generationNow()
                if (arrival == Arrival.FINISH_AFTER_COMMIT && !finishReleased) {
                    assertEquals("committed script still active", "dry-$gen", planAtCommit)
                    r.replanGate.release()
                    finishReleased = true
                    r.await("the late finish to be dropped") { r.count("ANALYSIS_REPLAN_MISSED") > 0 }
                    assertEquals("committed mix kept", "dry-$gen", r.player.planId())
                    assertEquals("generation kept", gen, r.player.generationNow())
                }
                if (arrival == Arrival.AFTER_COMMIT_WITH_NATIVE_PROBE && !probeSent) {
                    r.replanOnAnalysis()
                    r.tick()
                    assertEquals("committed mix kept", "dry-$gen", r.player.planId())
                    assertTrue("native accepted the test arm into its command queue", r.probeNativeReplacementAfterCommit())
                    probeSent = true
                    r.await("native refusal of the post-commit replacement") { r.count("SWAP_REFUSED") > 0 }
                    assertEquals("committed mix still kept", "dry-$gen", r.player.planId())
                    assertEquals("generation still kept", gen, r.player.generationNow())
                }
            }
            if (r.count("HANDOVER") > 0 && r.player.currentMediaItem?.mediaId == "song1" &&
                pcm.count >= CAPTURED_FRAMES * 2) break
            LockSupport.parkNanos(2_000_000)
        }
        check(committedSeen) { "never observed the native commit\n${r.dump()}" }
        check(r.count("HANDOVER") > 0 && r.player.currentMediaItem?.mediaId == "song1") { "never crossed\n${r.dump()}" }
        assertEquals("heard through the complete handover", CAPTURED_FRAMES * 2, pcm.count)
        // The initial arm receipt's frame and even its diagnostic kind/variant depend on whether the main
        // coroutine has installed the anchor yet. Script identity/geometry are on the commit/start/handover lines.
        // TAKEOVER_SHOWN is the Kotlin diagnostic: its heardFrame records when the observer pumped audio.
        val names = setOf("SCRIPT_COMMITTED", "SCRIPT_STARTED", "FIRST_IN_AUDIBLE", "HANDOVER",
            "SCRIPT_ENDED", "DECK_ROLES_SWAPPED")
        // The initial arm receipt records when the render loop dequeued preparation; that varies with startup
        // scheduling. Keep script identity, origin/horizon, state transitions and terminal metadata.
        val events = r.lines.filter { line -> names.any { line.startsWith("$it ") } && r.generationOf(line) == gen }
            .map { FRAME_FIELD.replace(it, "") }
        return Result(pcm, pcm.count / 2L, gen, planAtCommit, genAtCommit,
            frame(r, "SCRIPT_ARMED", gen), frame(r, "SCRIPT_COMMITTED", gen), frame(r, "SCRIPT_STARTED", gen),
            frame(r, "HANDOVER", gen), events,
            r.count("ANALYSIS_REPLAN"), r.count("ANALYSIS_REPLAN_ARMED"), r.replanTaken.get(),
            r.lines.filter { it.startsWith("ANALYSIS_REPLAN_MISSED ") }, r.lines.filter { it.startsWith("SWAP_REFUSED ") },
            r.callbackContract(), r.callbackStats())
    }

    private fun assertSamePcm(label: String, expected: Pcm, actual: Pcm) {
        assertEquals("$label PCM length", expected.count, actual.count)
        for (i in 0 until expected.count) {
            if (expected.samples[i].toRawBits() != actual.samples[i].toRawBits()) {
                throw AssertionError("$label PCM differs at sample $i (frame ${i / 2}): " +
                    "expected ${expected.samples[i]}, got ${actual.samples[i]}")
            }
        }
    }

    private fun brief(r: Result): String {
        var firstNonZero = -1
        for (i in 0 until r.pcm.count) if (r.pcm.samples[i].toRawBits() != 0) { firstNonZero = i; break }
        return "gen=${r.genAtCommit} plan=${r.planAtCommit} armed=${r.armed} committed=${r.committed} " +
            "started=${r.started} handover=${r.handover} frames=${r.frames} samples=${r.pcm.count} firstNonZero=$firstNonZero " +
            "replans=${r.replans} replanArmed=${r.replanArmed} taken=${r.replanTaken} missed=${r.missed} refused=${r.refused} " +
            "contract=${r.contract.toList()} preFallbacks=${r.stats[12]} preWaits=${r.stats[13]} soloDirect=${r.stats[11]}"
    }

    private fun assertCallbackContract(label: String, r: Result, scriptCount: Int) {
        val detail = brief(r)
        println("CALLBACK_HOST label=$label scripts=$scriptCount cachedBytes=${r.contract[3]} " +
            "violations=${r.contract[1]} soloDirect=${r.contract[2]} preFallbacks=${r.stats[12]} preWaits=${r.stats[13]} frames=${r.frames}")
        val problems = mutableListOf<String>()
        if (r.contract[0] != 1L) problems += "strict opt-in not enabled"
        if (r.contract[1] != 0L) problems += "callback contract violations"
        if (r.contract[2] != 0L) problems += "solo direct reads (fallback or mapped)"
        if (r.stats[11] != 0L) problems += "solo direct fallback counter"
        if (r.stats[12] != 0L) problems += "audio-thread pre-render fallbacks"
        if (r.stats[13] != 0L) problems += "audio-thread pre-render waits"
        if (r.contract[3] <= 0L) problems += "whole-transition cache not allocated"
        assertTrue("$label strict contract $detail problems=$problems", problems.isEmpty())
    }

    private fun assertSameHandoff(label: String, base: Result, other: Result, plan: String) {
        val detail = "\nbaseline: ${brief(base)}\nother:    ${brief(other)}"
        assertEquals("$label plan$detail", plan, other.planAtCommit)
        assertEquals("$label generation$detail", base.genAtCommit, other.genAtCommit)
        assertEquals("$label arm receipts$detail", base.armed.size, other.armed.size)
        assertEquals("$label committed frames$detail", base.committed, other.committed)
        assertEquals("$label started frames$detail", base.started, other.started)
        assertEquals("$label handover frames$detail", base.handover, other.handover)
        assertEquals("$label native event timeline$detail", base.events, other.events)
        assertEquals("$label heard frames$detail", base.frames, other.frames)
        assertSamePcm("$label$detail", base.pcm, other.pcm)
    }

    private companion object {
        /** Past the old script's handover end (2,822,400) and the +500 ms candidate's (2,846,400), inside the 60 s tones. */
        const val CAPTURED_FRAMES = 2_850_000
        val FRAME_FIELD = Regex(" frame=-?\\d+")
    }

    @Test
    fun wholeTrackAnalysisAtTheCutoffAndCommitLeavesTheHandoffAndPcmUnchanged() {
        val base = run(Arrival.NEVER)
        val plan = "dry-${base.gen}"
        assertEquals("$plan", base.planAtCommit)
        assertEquals("one initial arm", 1, base.armed.size)
        assertEquals("one native commit", 1, base.committed.size)
        assertEquals("one native start", 1, base.started.size)
        assertEquals("one native handover", 1, base.handover.size)
        assertTrue("baseline committed at the documented horizon", base.committed.single() < base.started.single())
        assertTrue("baseline started before handover", base.started.single() < base.handover.single())
        assertEquals("baseline used no replan", 0, base.replans)

        // Control: the same richer candidate, completed in time, is accepted and changes the heard timeline and PCM.
        val early = run(Arrival.EARLY_CONTROL)
        assertEquals("replan-${base.gen}", early.planAtCommit)
        assertEquals(1, early.replanArmed)
        assertEquals(1, early.replanTaken)
        assertEquals("initial plus accepted replan arm", 2, early.armed.size)
        assertNotEquals("accepted candidate moves the handover", base.handover, early.handover)
        var earlyDiffers = base.pcm.count != early.pcm.count
        if (!earlyDiffers) for (i in 0 until base.pcm.count) if (base.pcm.samples[i].toRawBits() != early.pcm.samples[i].toRawBits()) {
            earlyDiffers = true; break
        }
        assertTrue("accepted candidate must sound different from the no-analysis handoff", earlyDiffers)

        // Just after the 20 s whole-track replan cutoff: no build or log at all.
        val cutoff = run(Arrival.AFTER_CUTOFF)
        assertEquals("no replan starts past the cutoff", 0, cutoff.replans)
        assertEquals(0, cutoff.replanArmed)
        assertEquals(0, cutoff.replanTaken)
        assertSameHandoff("after cutoff", base, cutoff, plan)

        // After the native commit: late analysis is idle, and a replacement queued for the committed script
        // is refused by the real native engine, which keeps the original script's timeline and PCM.
        val late = run(Arrival.AFTER_COMMIT_WITH_NATIVE_PROBE)
        assertEquals("late analysis starts nothing", 0, late.replans)
        assertEquals(0, late.replanArmed)
        assertEquals(0, late.replanTaken)
        assertEquals("one native refusal", 1, late.refused.size)
        assertTrue("refused because the script committed: ${late.refused}", late.refused.single().contains("late-replacement-probe|already_committed"))
        assertSameHandoff("after commit", base, late, plan)

        // Narrow race on the Kotlin side: candidate build began with 23+ s lead, but finishes only after commit.
        val race = run(Arrival.FINISH_AFTER_COMMIT)
        assertEquals("work began before the cutoff", 1, race.replans)
        assertEquals("but no renderer reached the engine", 0, race.replanTaken)
        assertEquals("not armed", 0, race.replanArmed)
        assertEquals("dropped as superseded", 1, race.missed.size)
        assertTrue("reason: ${race.missed}", race.missed.single().contains("reason=superseded"))
        assertSameHandoff("in-flight finish after commit", base, race, plan)

        // Prototype only, explicitly opted in: prebuffer the entire transition on the worker before ARM.
        // Compare raw heard samples and native event frames with the same script rendered by default-off.
        // Run every check even if the strict contract fails, so the residual path cannot hide PCM parity.
        val prepared = run(Arrival.NEVER, callbackPrepared = true)
        val preparedControl = run(Arrival.EARLY_CONTROL, callbackPrepared = true)
        val strictProblems = mutableListOf<String>()
        fun strictCheck(name: String, check: () -> Unit) {
            try { check() } catch (e: AssertionError) { strictProblems += "$name: ${e.message}" }
        }
        strictCheck("initial contract") { assertCallbackContract("initial handover", prepared, scriptCount = 1) }
        strictCheck("initial parity") { assertSameHandoff("callback-prepared initial handover", base, prepared, plan) }
        strictCheck("control contract") { assertCallbackContract("accepted replan control", preparedControl, scriptCount = 2) }
        strictCheck("control parity") { assertSameHandoff("callback-prepared accepted control", early, preparedControl, "replan-${base.gen}") }
        strictCheck("control changes audio") {
            var preparedDiffers = base.pcm.count != preparedControl.pcm.count
            if (!preparedDiffers) for (i in 0 until base.pcm.count) if (base.pcm.samples[i].toRawBits() != preparedControl.pcm.samples[i].toRawBits()) {
                preparedDiffers = true; break
            }
            assertTrue("callback-prepared control must differ from the no-replan baseline", preparedDiffers)
        }
        assertTrue("strict prototype problems:\n${strictProblems.joinToString("\n")}", strictProblems.isEmpty())
    }
}
