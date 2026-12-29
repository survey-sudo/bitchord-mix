package com.music.bitchord.playback.engine

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.djmix.core.contracts.CandidateEvidence
import com.music.bitchord.djmix.core.contracts.CandidateScoreSummary
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.StemKind as CoreStemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.djmix.EngineSeekAssets
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PrepRequest
import com.music.bitchord.playback.djmix.PrepTrack
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.AudioCopy
import com.music.bitchord.playback.smart.RawStems
import com.music.bitchord.playback.smart.StemCache
import com.music.bitchord.playback.smart.StemEngine
import com.music.bitchord.playback.smart.StemGateDecision
import com.music.bitchord.playback.smart.StemModelSpec
import com.music.bitchord.playback.smart.StemEngines
import com.music.bitchord.playback.smart.StemModelStore
import com.music.bitchord.playback.smart.StemPrepOutcome
import com.music.bitchord.playback.smart.StemPurpose
import com.music.bitchord.playback.smart.StemSchedule
import com.music.bitchord.playback.smart.StemSeparator
import com.music.bitchord.playback.smart.StemToken
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalyzer
import com.music.bitchord.playback.smart.TwoStageStemModels
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Six 60 s tones on disk, shared by every rig in the JVM. */
internal object StemRigTapes {
    const val FRAMES = 2_880_000L
    val dir: File by lazy { Files.createTempDirectory("engine-stem-attempt").toFile().apply { deleteOnExit() } }
    val songs: Map<String, Tape> by lazy {
        (0 until 6).associate { n ->
            val file = File(dir, "song$n.pcm").apply { deleteOnExit() }
            val writer = NativeEngine.tapeCreate(file.path, FRAMES, ByteArray(32) { n.toByte() })
            check(writer != 0L)
            val block = FloatArray(48_000 * 2)
            var at = 0L
            while (at < FRAMES) {
                for (i in 0 until 48_000) {
                    val s = (.2 * sin(2 * PI * (80 + 12 * n) * (at + i) / 48_000)).toFloat()
                    block[i * 2] = s; block[i * 2 + 1] = s
                }
                check(NativeEngine.tapeAppend(writer, block, 48_000))
                at += 48_000
            }
            check(NativeEngine.tapeFinish(writer, FRAMES))
            NativeEngine.tapeClose(writer, true)
            "song$n" to Tape("song$n", file.path, "asset$n", FRAMES)
        }
    }
}

/** A latch a fake edge waits on. [entered] counts the callers that reached it. */
internal class Gate {
    @Volatile private var latch: CountDownLatch? = null
    val entered = AtomicInteger()
    fun hold() { if (latch == null) latch = CountDownLatch(1) }
    fun release() { latch?.countDown(); latch = null }
    /** Blocks while held; false when [stop] asked for it to give up. */
    fun pass(stop: () -> Boolean = { false }): Boolean {
        val held = latch
        entered.incrementAndGet()
        if (held == null) return true
        val until = System.nanoTime() + 30_000_000_000L
        while (!held.await(1, TimeUnit.MILLISECONDS)) {
            if (stop()) return false
            check(System.nanoTime() < until) { "gate never released" }
        }
        return true
    }
}

/** The separator edge: a model that separates into silence when the test lets it. */
internal class FakeStemEngine : StemEngine {
    override val tag = "fake-scnet"
    override val modelRate = 48_000
    override val baseConfidence = 1f
    val gate = Gate()
    /** False models a native chunk that never polls: its result arrives however late it is. */
    @Volatile var polls = true
    val calls = AtomicInteger()
    val running = AtomicInteger()
    /** Player generation whose stem attempt is executing in the lane when a separation starts. */
    val separatedFor = ConcurrentHashMap.newKeySet<Long>()
    override fun separate(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems? {
        DjmixHeavyJobLock.activeStemToken()?.generation?.let { separatedFor += it }
        calls.incrementAndGet()
        check(running.incrementAndGet() == 1) { "two separations at once" }
        try {
            if (!gate.pass { polls && shouldStop() }) return null
            if (polls && shouldStop()) return null
            return RawStems(Array(4) { FloatArray(left.size) }, Array(4) { FloatArray(left.size) }, 0.0)
        } finally { running.decrementAndGet() }
    }
    override fun release() = Unit
}

internal class BuiltStem(val generation: Long, val pair: PreparedPair, val submitted: AtomicBoolean = AtomicBoolean())

/**
 * The real [EnginePlayer] on the real native engine, with the real [TrackAnalyzer] stem lane,
 * [StemSchedule], [StemSeparator], stem cache and heavy-job permit. Faked: the separation model, the
 * planner/builder ([PairPreparer]), tape decoding and the speaker. Song position only moves in [tick].
 */
internal class StemAttemptRig(
    /** Null: the memory guard is off, as with the QA switch. Else the guard is on and reads this as the app's PSS in KB. */
    private val appPssKb: (() -> Long)? = null,
    /** Whether this phone has the staged stem model; only asked with the guard on. */
    private val staged: Boolean = true,
) {
    private val app = RuntimeEnvironment.getApplication()
    val separator = FakeStemEngine()
    /** Holds the dry plan's preparation, so no target can be issued yet. */
    val dryGate = Gate()
    /** Holds the upgrade's replan/build. */
    val buildGate = Gate()
    /** Holds a whole-track analysis replan's build; unheld for the existing stem cases. */
    val replanGate = Gate()
    /** Moves a whole-track replan's renderer start later, making its audio and handover distinct. */
    @Volatile var replanShiftFrames = 0L
    /** A whole-track replan's plan wants stems too, as the planner's scores usually say. */
    @Volatile var replanWantsStems = false
    /** Renderers handed to the native engine by whole-track replans. */
    val replanTaken = AtomicInteger()
    /** The next upgrade build yields nothing: a plain miss. */
    @Volatile var failNextBuild = false
    /** Whether the dry plan carries the assumed-stem hint that starts A->B's target immediately. */
    @Volatile var dryWantsStems = true
    /** Engine Player's AutoMix-enabled callback. */
    @Volatile var automixEnabled = true
    private val building = AtomicInteger()
    private var blocker: Future<*>? = null
    private val blockerGate = Gate()

    private val cacheDir = Files.createTempDirectory(StemRigTapes.dir.toPath(), "cache").toFile()
    val lane: TrackAnalyzer
    val schedule: StemSchedule
    private val analyzer = mockk<TrackAnalyzer>(relaxed = true)
    private val preparer = mockk<PairPreparer>(relaxed = true)
    val updates = MutableSharedFlow<String>(extraBufferCapacity = 64)
    @Volatile private var quality = TrackAnalysis.QUALITY_HEAD
    private val qualityById = ConcurrentHashMap<String, String>()
    @Volatile private var shownId: String? = null
    @Volatile private var shownMs = 0L
    val controller: CrossfadeController = mockk(relaxed = true)
    val player: EnginePlayer

    /** What became of each lookahead window, in order. */
    val lookaheadWindows = CopyOnWriteArrayList<String>()
    /** Every engine log line, once. */
    val lines = mutableListOf<String>()
    private val seen: MutableSet<String> = Collections.newSetFromMap(IdentityHashMap<String, Boolean>())
    val tokens = CopyOnWriteArrayList<StemToken>()
    val closed = CopyOnWriteArrayList<Long>()
    val built = CopyOnWriteArrayList<BuiltStem>()
    val retained = CopyOnWriteArrayList<PreparedPair>()
    var released = false
        private set
    var framesHeard = 0L
        private set

    init {
        Speaker.reset()
        val activity = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activity).setMemoryClass(512)
        shadowOf(activity).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 8L shl 30; availMem = 4L shl 30; lowMemory = false
        })
        shadowOf(app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
        // The guarded build refuses every fresh separation; the lane under test is the one that runs.
        mockkObject(DevOverrides)
        every { DevOverrides.qaScnetGuardOff() } returns (appPssKb == null)
        appPssKb?.let { pss ->
            mockkStatic(android.os.Debug::class)
            every { android.os.Debug.getPss() } answers { pss() }
        }

        lane = TrackAnalyzer(app, mockk<AudioCache>(relaxed = true), playbackTrackId = { shownId },
            playbackPositionMs = { shownMs })
        // Robolectric's ShadowPowerManager rejects addThermalStatusListener ("Listener failed
        // to set"), which the product reads off the stem thread in the abort poll. Pre-initialise
        // the (never-read) lazy so thermalStatus stays at its initial 0 = not overheated.
        replaceLazy("thermalWatch", Unit)
        val models = mockk<StemModelStore>(relaxed = true)
        every { models.resolveTwoStage(any(), any()) } returns
            TwoStageStemModels(null, mockk<StemModelSpec>(relaxed = true) to emptyList())
        replaceLazy("stemModels", models)
        if (appPssKb != null) replaceLazy("stemEngines", mockk<StemEngines>(relaxed = true) { every { runsStaged() } returns staged })
        replaceLazy("stemSeparator", StemSeparator(engine = { separator }, legacy = null,
            cache = StemCache({ File(cacheDir, "stems") })))
        check(lane.stemSeparator.hasCachedCoverage("nothing", 48_000, 0.0, 1.0).not() && lane.stemModels === models)
        schedule = field(lane, "stemSchedule") as StemSchedule

        every { analyzer.analysisUpdates } returns updates
        every { analyzer.analysisFor(any()) } answers {
            val id = firstArg<String>()
            TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = id, bpm = 120.0,
                duration = 60.0, quality = qualityById[id] ?: quality)
        }
        every { analyzer.shouldDeferAnalysisForLiveTape(any(), any(), any()) } returns false
        every { analyzer.tapeGateMediaId(any(), any(), any()) } returns null
        every { analyzer.tapeInput(any(), any(), any(), any(), any()) } answers {
            TrackAnalyzer.TapeInput(
                copy = AudioCopy("stub", null) { null },
                asset = "test-asset-${firstArg<String>()}",
                streaming = false,
                resolvedUri = secondArg<Uri>(),
                cacheKey = "",
                gateMediaId = null,
                sourceHash = null,
                canonical = true,
            )
        }
        every { analyzer.hasCanonicalTapeSource(any()) } returns false
        every { analyzer.analysisMatchesSource(any(), any(), any(), any()) } returns true
        every { analyzer.stemsEnabled() } returns true
        coEvery { analyzer.prepareEngineStems(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            try { lane.prepareEngineStems(firstArg(), secondArg(), arg(2), arg(3), arg(4), arg(5), arg(6), arg(7), arg(8)) }
            catch (e: Throwable) { e.printStackTrace(System.out); throw e }
        }
        every { analyzer.onStemTargetIssued(any(), any(), any()) } answers {
            lane.onStemTargetIssued(firstArg(), secondArg(), thirdArg()).also { tokens += it }
        }
        every { analyzer.onStemAttemptClosed(any(), any(), any()) } answers {
            closed += thirdArg<Long>(); lane.onStemAttemptClosed(firstArg<String>(), secondArg<String>(), thirdArg<Long>())
        }
        every { analyzer.onStemAttemptClosed(any<StemToken>()) } answers {
            closed += firstArg<StemToken>().generation; lane.onStemAttemptClosed(firstArg<StemToken>())
        }
        every { analyzer.onStemAttemptRevived(any(), any(), any()) } answers {
            lane.onStemAttemptRevived(firstArg(), secondArg(), thirdArg())
        }
        every { analyzer.onStemCommit(any(), any(), any()) } answers { lane.onStemCommit(firstArg(), secondArg(), thirdArg()) }
        every { analyzer.onStemHandover(any(), any(), any()) } answers { lane.onStemHandover(firstArg(), secondArg(), thirdArg()) }
        every { analyzer.onStemGeneration(any()) } answers { lane.onStemGeneration(firstArg()) }
        every { analyzer.recordStemReplanMs(any(), any()) } answers { lane.recordStemReplanMs(firstArg(), secondArg()) }

        mockkConstructor(TapeStore::class)
        every { anyConstructed<TapeStore>().get(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            StemRigTapes.songs.getValue(firstArg())
        }
        mockkObject(EngineSeekAssets.Companion)
        every { EngineSeekAssets.capture(any(), any(), any(), any()) } returns null

        every { controller.enginePreparer() } returns preparer
        every { controller.engineLookaheadRequest(any(), any(), any(), any(), any(), any(), any(), any()) } returns null
        coEvery { analyzer.prepareLookaheadStems(any(), any(), any(), any(), any(), any(), any()) } returns StemPrepOutcome.INCOMPLETE
        player = EnginePlayer(app, analyzer, controller, DspChain(), null, loudness = { 1f }, enabled = { automixEnabled },
            needsExoSource = { false }, fallback = { i, ms, id, failed -> error("left the engine at $i/$ms $id $failed") },
            stopAfterTrack = { false })
        every { controller.engineRequest(any()) } answers {
            val a = player.currentMediaItem?.mediaId
            val b = player.nextMediaItemIndex.takeIf { it >= 0 }?.let { player.getMediaItemAt(it).mediaId }
            if (a == null || b == null) null
            else PrepRequest(PrepTrack(a, 60.0), PrepTrack(b, 60.0), com.music.bitchord.playback.smart.choreo.DjLevel.entries.last(), 0.0)
        }
        every { preparer.retainEngineMix(any()) } answers { retained += firstArg<PreparedPair>() }
        coEvery { preparer.engineSession(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            session(firstArg(), secondArg(), thirdArg(), arg(6), arg(8))
        }
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    /** The lane builds its model store and separator itself; this is the one place the rig reaches in. */
    private fun replaceLazy(prefix: String, value: Any) {
        val fields = TrackAnalyzer::class.java.declaredFields
            .filter { it.name.startsWith(prefix) && Lazy::class.java.isAssignableFrom(it.type) }
        check(fields.isNotEmpty()) { "no lazy field for $prefix" }
        fields.forEach { it.isAccessible = true; it.set(lane, lazyOf(value)) }
    }

    private fun session(request: PrepRequest, a: Tape, b: Tape, selected: (TransitionPlanV1) -> Unit,
        ready: (PreparedPair) -> Unit): LoopMixSession? {
        val gen = request.machineGeneration!!
        val trace = Throwable().stackTrace
        val upgrade = trace.any { "tryStemUpgrade" in it.className }
        val replan = trace.any { "replanOn" in it.className || "replanFor" in it.className }
        building.incrementAndGet()
        try {
            if (upgrade) {
                buildGate.pass()
                if (failNextBuild) { failNextBuild = false; return null }
            } else if (replan) {
                if (!replanGate.pass()) return null
            } else dryGate.pass()
            val length = 96_000
            val from = a.frames - length - 9_600 - 48_000 + if (replan) replanShiftFrames else 0L
            val handle = HostScripts.fade(a.path, b.path, from, length)
            if (handle == 0L) return null
            val exit = from / 48
            val stems = setOf(DeckStemRequirement(DeckTarget.OUT, CoreStemKind.VOCALS))
            val kind = if (upgrade) "stem" else if (replan) "replan" else "dry"
            val plan = TransitionPlanV1(planId = "$kind-$gen", generation = gen, outTrackId = a.id, inTrackId = b.id,
                djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exit, frozenEntryMs = 0,
                swapDownbeatMs = exit, overlapDurationMs = length / 48L, barDurationMs = 2_000,
                recipeId = "F4", recipeName = "Mashup",
                requiredStems = if (upgrade) stems else emptySet(),
                attachedStems = if (upgrade) stems else emptySet(),
                candidateEvidence = if (upgrade || replan && !replanWantsStems || !replan && !dryWantsStems) null else CandidateEvidence(assumed = listOf(CandidateScoreSummary(
                    "F4", "Mashup", 1.0, exitMs = exit, entryMs = 0, overlapMs = length / 48L, needsStems = true,
                    stemsReady = false, requiredStemDecks = setOf(DeckTarget.OUT)))))
            val pair = mockk<PreparedPair>(relaxed = true)
            every { pair.transitionPlanV1 } returns plan
            every { pair.preparedSessionNoStem } returns false
            val record = if (upgrade) BuiltStem(gen, pair).also { built += it } else null
            val renderer = mockk<LoopMixRenderer>(relaxed = true)
            every { renderer.takeForEngine() } answers { if (replan) replanTaken.incrementAndGet(); record?.submitted?.set(true); handle }
            val session = mockk<LoopMixSession>(relaxed = true)
            every { session.renderer } returns renderer
            every { session.handoverMixSec } returns length / 48_000.0
            every { session.handoverTrack } returns length / 48_000.0
            every { session.attachedRenderStems } returns stems
            selected(plan)
            ready(pair)
            return session
        } finally { building.decrementAndGet() }
    }

    // --- time -------------------------------------------------------------------------------

    private fun idle() {
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        if (!released) { shownId = player.currentMediaItem?.mediaId; shownMs = player.currentPosition }
        collect()
    }

    private fun collect() {
        for (line in player.recentSnapshot()) if (seen.add(line)) lines += line
    }

    /** Waits for another thread to get somewhere; never a fixed delay. */
    fun await(what: String, done: () -> Boolean) {
        var until = System.nanoTime() + 20_000_000_000L
        var admitBudget = ADMISSION_FREEZE_NANOS
        while (true) {
            idle()
            if (done()) return
            // Do not move virtual time while a stem attempt waits for admission: the
            // lane runs on another thread, and pumping the song clock here would carry
            // the position past the target's lead or cutoff before it got a turn.
            if (admitBudget > 0 && stemAdmissionPending()) {
                val spent = awaitStemAdmissionWindow({ done() }, admitBudget)
                admitBudget -= spent
                until += spent
                if (done()) return
            }
            check(System.nanoTime() < until) { "timed out waiting for $what\n${dump()}" }
            // The engine's event poll is a 20 ms delay: virtual time moves, never faster than real time.
            LockSupport.parkNanos(1_000_000)
            if (!released) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            pumpSpeaker()
        }
    }

    /**
     * Drains 1 ms from the fake speaker, matching the 1 ms virtual step [await] takes.
     * The speaker only drains here, and the native render loop only applies commands
     * (arm included) while it has ring space, so a wait that never pumps starves the
     * render loop: no SCRIPT_ARMED/SWAP_REFUSED event, and the attempt never ends.
     * At 1 ms per iteration the song advances with virtual time, never ahead of it.
     */
    private fun pumpSpeaker() {
        if (released || !player.isPlaying) return
        val looper = shadowOf(Looper.getMainLooper())
        val until = System.nanoTime() + 10_000_000L
        while (Speaker.queued() < 48 && player.isPlaying && System.nanoTime() < until) {
            LockSupport.parkNanos(200_000)
            looper.idle()
        }
        if (player.isPlaying) framesHeard += Speaker.advance(48)
    }

    /** 20 ms of song, as heard. */
    fun tick() {
        val looper = shadowOf(Looper.getMainLooper())
        looper.idleFor(Duration.ofMillis(20))
        idle()
        if (!released && player.isPlaying) {
            val until = System.nanoTime() + 1_000_000_000L
            while ((!Speaker.isPlaying() || Speaker.queued() < 960) && player.isPlaying && System.nanoTime() < until) {
                LockSupport.parkNanos(200_000)
                looper.idle()
            }
            framesHeard += Speaker.advance(960)
        }
        idle()
    }

    fun play(what: String, max: Int = 1_500, done: () -> Boolean) {
        // Paced, so the song never runs away from the threads that prepare what plays next.
        var admitBudget = ADMISSION_FREEZE_NANOS
        repeat(max) {
            if (done()) return
            // Virtual time must not outrun the stem lane the wait depends on: while a stem
            // token is issued but its separation has not started (and the attempt has not
            // ended), the song clock is frozen and only real time passes. Ticking here would
            // advance the shown position past the cold-target lead at admission
            // (TrackAnalyzer.freshStemDeferReason judges transitionStart - position) or past
            // the target cutoff, so a lane starved of CPU under load would defer with
            // INCOMPLETE without ever calling the separator, and the stage this wait is for
            // could never arrive (await, settle and play all observe the same freeze).
            if (admitBudget > 0 && stemAdmissionPending()) {
                admitBudget -= awaitStemAdmissionWindow({ done() }, admitBudget)
                if (done()) return
            }
            tick(); LockSupport.parkNanos(2_000_000)
        }
        check(done()) { "never reached $what\n${dump()}" }
    }

    /**
     * True while some issued stem attempt has neither started separating nor ended
     * (armed, missed or closed). [FakeStemEngine.separatedFor] names the attempt whose
     * job opened the lane token, so another job's separation never counts as this one's start.
     */
    private fun stemAdmissionPending(): Boolean =
        tokens.any { t ->
            val gen = t.generation
            gen !in closed && gen !in separator.separatedFor &&
                logged("STEM_UPGRADE_ARMED", gen) == 0 &&
                logged("STEM_UPGRADE_MISSED", gen) == 0
        }

    /**
     * Parks in real time (main-looper tasks due now still run via [idle], but no virtual
     * time passes and the speaker does not drain) until no stem attempt is pending
     * admission or [stop] fires. Returns the real nanoseconds spent (at most [budgetNanos]);
     * when the budget runs out the caller falls back to its normal clock, so a genuinely
     * stuck lane still fails with the usual timeout instead of hanging the suite.
     */
    private fun awaitStemAdmissionWindow(stop: () -> Boolean, budgetNanos: Long): Long {
        val start = System.nanoTime()
        val until = start + budgetNanos
        while (stemAdmissionPending() && !stop()) {
            idle()
            if (stop() || !stemAdmissionPending()) break
            val now = System.nanoTime()
            if (now >= until) break
            LockSupport.parkNanos(minOf(1_000_000L, until - now))
        }
        return (System.nanoTime() - start).coerceIn(0L, budgetNanos)
    }

    private companion object {
        /**
         * Real-time admission wait allowed per play/await/settle call before virtual
         * time resumes. Must stay well under the rig gates' 30 s real-time deadline
         * (Gate.pass): a QUEUED case parks in a wait while the blocker gate is held,
         * and a 30 s freeze would starve that gate past its own timeout.
         */
        const val ADMISSION_FREEZE_NANOS = 10_000_000_000L
    }

    // --- queries ----------------------------------------------------------------------------

    fun generationOf(line: String) = line.substringAfter(" generation=").substringBefore(' ').toLong()
    fun count(name: String) = lines.count { it.startsWith("$name ") }
    fun logged(name: String, generation: Long) = lines.count { it.startsWith("$name ") && generationOf(it) == generation }
    fun targets() = lines.filter { it.startsWith("STEM_TARGET ") }.map(::generationOf)
    fun endings(generation: Long) = logged("STEM_UPGRADE_ARMED", generation) + logged("STEM_UPGRADE_MISSED", generation)
    fun dump() = "tokens=${tokens.map { it.generation }} closed=$closed lane=${laneState()} " +
        "sepCalls=${separator.calls.get()} built=${built.map { it.generation to it.submitted.get() }} " +
        "buildGate=${buildGate.entered.get()} dryGate=${dryGate.entered.get()} speakQ=${runCatching { Speaker.queued() }.getOrNull()} planId=${runCatching { player.planId() }.getOrNull()} " +
        "state=${runCatching { player.playbackState }.getOrNull()} pos=${runCatching { player.currentPosition }.getOrNull()} " +
        "playing=${runCatching { player.isPlaying }.getOrNull()} idx=${runCatching { player.currentMediaItemIndex }.getOrNull()} count=${runCatching { player.mediaItemCount }.getOrNull()} " +
        "genNow=${runCatching { player.generationNow() }.getOrNull()}\n" +
        Thread.getAllStackTraces().entries
            .filter { it.key.name.contains("AutoMix") || it.key.name.contains("stem", true) }
            .joinToString("\n") { (t, frames) -> "  thread ${t.name}: " + frames.take(14)
                .filter { it.className.contains("bitchord") }.joinToString(" <- ") { "${it.className.substringAfterLast('.')}:${it.lineNumber}" } } + "\n" +
        "  lookahead windows: $lookaheadWindows\n" + lines.takeLast(30).joinToString("\n") { "  " + it.take(220) }
    private fun laneState() = "work=${(field(lane, "stemWorkActive") as AtomicInteger).get()} " +
        "live=${field(lane, "liveStemRequests")} held=${DjmixHeavyJobLock.held} separating=${separator.running.get()}"

    fun laneQuiet() = (field(lane, "stemWorkActive") as AtomicInteger).get() == 0 &&
        (field(lane, "liveStemRequests") as java.util.concurrent.atomic.AtomicLong).get() == 0L &&
        separator.running.get() == 0 && building.get() == 0 && !DjmixHeavyJobLock.held

    /** Every attempt has ended and nothing of it is still running, and stays so. */
    fun settle() {
        var still = 0
        var last = -1
        var until = System.nanoTime() + 20_000_000_000L
        var admitBudget = ADMISSION_FREEZE_NANOS
        while (true) {
            idle()
            // With no token yet, the dry floor must have armed first: a target is only
            // issued from the dry SCRIPT_ARMED event, which needs pumped render space.
            val floorArmed = released || runCatching { player.planId() != null }.getOrDefault(false)
            val over = released || (tokens.all { t -> t.generation in closed || logged("STEM_UPGRADE_ARMED", t.generation) > 0 } &&
                (tokens.isNotEmpty() || floorArmed))
            val quiet = laneQuiet()
            still = if (over && quiet && lines.size == last) still + 1 else 0
            last = lines.size
            if (still > 40) return
            // The stability tail and the wait below both move the song clock 1 ms per
            // turn; while a newly issued attempt is still waiting for the lane, that
            // would carry playback past its cutoff before it ever separated.
            if (!released && admitBudget > 0 && stemAdmissionPending()) {
                val spent = awaitStemAdmissionWindow({ released }, admitBudget)
                admitBudget -= spent
                until += spent
                continue
            }
            check(System.nanoTime() < until) { "timed out waiting for the attempts to settle\n${dump()}" }
            LockSupport.parkNanos(1_000_000)
            if (!released) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            // Pump only while an ending is still outstanding: the stability tail must
            // not advance the song (a commit-hold settle would otherwise cross the
            // exit and hand over inside settle instead of in playOn).
            if (!over || !quiet) pumpSpeaker()
        }
    }

    /** The token can do no more work: its attempt is closed, or a newer one replaced it. */
    fun inert(token: StemToken) = schedule.decide(StemPurpose.TARGET, token, null, null) != StemGateDecision.RUN

    fun prefetchDecision(out: String, into: String) =
        schedule.decide(StemPurpose.PREFETCH, schedule.beginPrefetch(out to into), null, null)

    // --- transport --------------------------------------------------------------------------

    fun item(n: Int): MediaItem = MediaItem.Builder().setMediaId("song$n").setUri(Uri.parse("file:///song$n")).build()

    fun start() {
        player.setMediaItems(List(5) { item(it) })
        player.prepare()
        player.play()
        await("playback to be ready") { player.playbackState == Player.STATE_READY }
    }

    /** Occupies the one stem lane, so the next target's job waits in its queue. */
    fun blockStemLane() {
        blockerGate.hold()
        blocker = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = Long.MAX_VALUE - 1) { blockerGate.pass() }
        await("the blocker") { blockerGate.entered.get() > 0 }
    }

    fun releaseAll() {
        dryGate.release()
        buildGate.release()
        replanGate.release()
        blockerGate.release()
        separator.gate.release()
        blocker?.get(10, TimeUnit.SECONDS)
        blocker = null
    }

    /** Frees only the lane blocker (the separator gate stays held), for the held-lane test. */
    fun releaseLaneBlocker() {
        blockerGate.release()
    }

    fun replanOnAnalysis() {
        quality = TrackAnalysis.QUALITY_FULL
        val a = player.currentMediaItem!!.mediaId
        check(updates.tryEmit(a))
    }

    fun setQuality(id: String, quality: String) { qualityById[id] = quality }

    /** Lane playback snapshot for direct lane calls without a running player. */
    fun showPlaying(id: String?, ms: Long = 0L) { shownId = id; shownMs = ms }

    fun lookaheadActive(): Boolean = ((field(player, "lookaheadStems") as? Job)?.isActive == true)
    fun lookaheadPresent(): Boolean = field(player, "lookaheadStems") != null

    /** A conservative measured rate so a 1-2 chunk lookahead window fits before A->B commit. */
    fun seedStemTiming() = schedule.timings.record(10.0, 10_000L, firstChunk = true)

    fun lookaheadPlan(
        exitMs: Long = 45_000L,
        entryMs: Long = 0L,
        overlapMs: Long = 6_000L,
        decks: Set<DeckTarget> = setOf(DeckTarget.OUT, DeckTarget.IN),
    ): TransitionPlanV1 = TransitionPlanV1(
        planId = "lookahead-plan", generation = 1L, outTrackId = "song1", inTrackId = "song2",
        djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = exitMs, frozenEntryMs = entryMs, swapDownbeatMs = exitMs,
        overlapDurationMs = overlapMs, barDurationMs = 2_000L,
        recipeId = "F4", recipeName = "Mashup",
        candidateEvidence = CandidateEvidence(assumed = listOf(CandidateScoreSummary(
            "F4", "Mashup", 1.0, exitMs = exitMs, entryMs = entryMs, overlapMs = overlapMs,
            needsStems = true, stemsReady = false, requiredStemDecks = decks,
        ))),
    )

    /**
     * Issues the current pair's real stem target while leaving [EnginePlayer]'s armed anchor
     * unchanged, so a running lookahead can only yield through the live-target preemption path.
     */
    fun issueCurrentTarget() {
        val gen = player.generationNow()
        val exit = 56_800L
        val hintPlan = TransitionPlanV1(
            planId = "hint-$gen", generation = gen, outTrackId = "song0", inTrackId = "song1",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = exit, frozenEntryMs = 0L, swapDownbeatMs = exit,
            overlapDurationMs = 2_000L, barDurationMs = 2_000L,
            recipeId = "F4", recipeName = "Mashup",
            candidateEvidence = CandidateEvidence(assumed = listOf(CandidateScoreSummary(
                "F4", "Mashup", 1.0, exitMs = exit, entryMs = 0L, overlapMs = 2_000L,
                needsStems = true, stemsReady = false,
                requiredStemDecks = setOf(DeckTarget.OUT),
            ))),
        )
        val hint = EngineStemTarget.from(hintPlan, false) ?: error("no current-pair hint")
        val request = (controller.engineRequest(player) ?: error("no current-pair request"))
            .copy(machineGeneration = gen, sampleRate = 48_000)
        val dry = field(player, "anchor") as TransitionPlanV1
        val a = field(player, "active") as Tape
        val b = field(player, "incoming") as Tape
        val out = field(player, "output") as EngineOutput
        val origin = field(player, "base") as Long
        val prior = field(player, "terminal")
        val method = EnginePlayer::class.java.getDeclaredMethod(
            "tryStemUpgrade",
            PrepRequest::class.java, TransitionPlanV1::class.java, EngineStemTarget::class.java,
            PreparedPair::class.java, Tape::class.java, Tape::class.java, EngineOutput::class.java,
            java.lang.Long.TYPE, com.music.bitchord.djmix.core.contracts.TerminalHandoffState::class.java,
        )
        method.isAccessible = true
        method.invoke(player, request, dry, hint, null, a, b, out, origin, prior)
    }

    /** Wire the engine's B->C lookahead selection request and lane calls to the real analyzer/lane. */
    fun enableLookaheadStems(plan: TransitionPlanV1) {
        every { controller.engineLookaheadRequest(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            PrepRequest(
                PrepTrack(arg<MediaItem>(1).mediaId, arg<Long>(6) / 1000.0),
                PrepTrack(arg<MediaItem>(3).mediaId, arg<Long>(7) / 1000.0),
                com.music.bitchord.playback.smart.choreo.DjLevel.entries.last(),
                arg<Double>(5),
            )
        }
        every { preparer.lookaheadStemPlan(any(), any(), any(), any()) } returns plan
        every { analyzer.estimateStemWindowMs(any()) } answers { lane.estimateStemWindowMs(firstArg()) }
        every { analyzer.lookaheadWindowCovered(any(), any()) } answers { lane.lookaheadWindowCovered(firstArg(), secondArg()) }
        every { analyzer.stopStemPrefetchForPair(any(), any()) } answers {
            lane.stopStemPrefetchForPair(firstArg(), secondArg())
        }
        coEvery { analyzer.prepareLookaheadStems(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val report = arg<((TrackAnalyzer.PendingStemWindow, String, String?, Long) -> Unit)?>(6)
            lane.prepareLookaheadStems(firstArg(), secondArg(), thirdArg(), arg(3), arg(4), arg(5)) { window, result, reason, ms ->
                lookaheadWindows += "${window.trackId}@${window.start}-${window.end} $result ${reason.orEmpty()} ${ms}ms"
                report?.invoke(window, result, reason, ms)
            }
        }
    }

    /** Keeps the stem schedule from starting an upgrade alongside a whole-track replan. */
    fun withoutStemUpgrades() {
        every { analyzer.stemsEnabled() } returns false
    }

    /** A's deck position in ms, the clock the whole-track replan cutoff reads. */
    fun sourceMs(): Long = ((field(player, "output") as? EngineOutput)?.source ?: -1L) / 48

    /**
     * Queues a distinct replacement straight into the running native engine, as a control worker
     * arriving after the native commit would. Returns native arm's queue acknowledgement only.
     */
    fun probeNativeReplacementAfterCommit(shiftFrames: Long = 24_000L): Boolean {
        val out = field(player, "output") as? EngineOutput ?: return false
        val a = field(player, "active") as? Tape ?: return false
        val b = field(player, "incoming") as? Tape ?: return false
        val length = 96_000
        val from = a.frames - length - 9_600 - 48_000 + shiftFrames
        val renderer = HostScripts.fade(a.path, b.path, from, length)
        if (renderer == 0L) return false
        val gen = field(player, "generation") as Long
        val base = field(player, "base") as Long
        val outToken = field(player, "activeToken") as Long
        val inToken = field(player, "incomingToken") as Long
        return NativeEngine.arm(out.handle, renderer, "late-replacement-probe", gen, base,
            length / 48_000.0, length / 48_000.0, a.path, b.path, 1f, 1f, outToken, inToken)
    }

    fun release() {
        if (released) return
        collect()
        released = true
        player.release()
        shadowOf(Looper.getMainLooper()).idle()
        collect()
    }

    /** The lane and the permit are free: a job submitted now runs, and the permit frees again. */
    fun assertLaneFree() {
        check(!DjmixHeavyJobLock.held) { "permit still held" }
        val ran = CountDownLatch(1)
        val probe = DjmixHeavyJobLock.submitStems(onSkipped = {}, generation = Long.MAX_VALUE - 2) { ran.countDown() }
        check(ran.await(5, TimeUnit.SECONDS)) { "the stem lane is stuck" }
        probe.get(5, TimeUnit.SECONDS)
        check(!DjmixHeavyJobLock.held) { "permit not released after the probe" }
    }

    fun close() {
        releaseAll()
        release()
        lane.release()
        shadowOf(Looper.getMainLooper()).idle()
        cacheDir.deleteRecursively()
    }
}
