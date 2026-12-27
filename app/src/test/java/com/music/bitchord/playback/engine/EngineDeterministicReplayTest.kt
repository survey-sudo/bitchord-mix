package com.music.bitchord.playback.engine

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.BitPerfectMode
import com.music.bitchord.data.settings.MixDeck
import com.music.bitchord.data.settings.MixTransitionView
import com.music.bitchord.data.settings.MixVisualState
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualPhase
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.EXTRA_QUEUE_ENTRY_ID
import com.music.bitchord.playback.PolledClock
import com.music.bitchord.playback.StableSessionPlayer
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.djmix.EngineMixVisuals
import com.music.bitchord.playback.djmix.EngineSeekAssets
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PrepRequest
import com.music.bitchord.playback.djmix.PrepTrack
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.djmix.ShownTrack
import com.music.bitchord.playback.djmix.TickEngine
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.queueEntryId
import com.music.bitchord.playback.resolvePolledClock
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalyzer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.time.Duration
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

// ---------------------------------------------------------------------------------------------------------------
// The replay algebra, the failure record, the minimizer and the persistence: plain data and functions, so a
// failing seed can be written to disk, read back and run again without this test class.
// ---------------------------------------------------------------------------------------------------------------

/**
 * One thing the listener, the system or the device does to playback. A replay is a list of these, run in order
 * after a fixed start (four songs, playing). Every operation is explicit and serializable: a failing seed is
 * persisted as its operations, not as an opaque random stream, so the minimizer can drop any of them.
 */
internal sealed interface ReplayOp {
    val kind: String
    fun params(): Map<String, Any> = emptyMap()

    /** Virtual playback: [ticks] of 20 ms with the speaker consuming, the tick loop and the UI poll running. */
    data class Advance(val ticks: Int) : ReplayOp {
        override val kind: String get() = "Advance"
        override fun params(): Map<String, Any> = mapOf("ticks" to ticks)
    }

    /** Skips forward (and back every third step) [steps] times in quick succession; from three steps on it
     * first jumps into the planned mix, so the skips land while two songs sound. */
    data class RapidSkip(val steps: Int) : ReplayOp {
        override val kind: String get() = "RapidSkip"
        override fun params(): Map<String, Any> = mapOf("steps" to steps)
    }

    /** Seeks the playing song to [fraction] of its length: back to 0:00, before a mix, into it, or near the end. */
    data class Seek(val fraction: Double) : ReplayOp {
        override val kind: String get() = "Seek"
        override fun params(): Map<String, Any> = mapOf("fraction" to fraction)
    }

    /** Queues one song twice in a row (`[A, A]`: one media id, two queue entries) after the playing one and
     * plays into the pair. */
    data class QueueDuplicatePair(val songIndex: Int) : ReplayOp {
        override val kind: String get() = "QueueDuplicatePair"
        override fun params(): Map<String, Any> = mapOf("songIndex" to songIndex)
    }

    /** Removes the outgoing song at the instant the mix shows the incoming one, as the queue does for a played
     * user-queue item (`QueueCoordinator.consumePlayedUserQueue`). */
    object PruneAtTakeover : ReplayOp {
        override val kind: String get() = "PruneAtTakeover"
        override fun toString() = kind
    }

    /** A navigation prompt or call takes audio focus for a moment (`AUDIOFOCUS_LOSS_TRANSIENT`); the listener
     * then presses play. */
    object TransientFocusLossAndResume : ReplayOp {
        override val kind: String get() = "TransientFocusLossAndResume"
        override fun toString() = kind
    }

    /** The headphones come out (`ACTION_AUDIO_BECOMING_NOISY`): nothing may reach the speaker; the listener
     * then presses play. */
    object BecomingNoisyUnplug : ReplayOp {
        override val kind: String get() = "BecomingNoisyUnplug"
        override fun toString() = kind
    }

    /** The app goes to the background or comes back: the UI clock poll runs only in the foreground. */
    data class ToggleBackground(val foreground: Boolean) : ReplayOp {
        override val kind: String get() = "ToggleBackground"
        override fun params(): Map<String, Any> = mapOf("foreground" to foreground)
    }

    /** The device stops taking audio for [ticks] ticks (AudioTrack back-pressure, a buffering stall). */
    data class SimulateBufferingStall(val ticks: Int) : ReplayOp {
        override val kind: String get() = "SimulateBufferingStall"
        override fun params(): Map<String, Any> = mapOf("ticks" to ticks)
    }

    /** Drops the queued next song while its mix is being prepared, queues another in its place and toggles
     * the sleep timer (which withdraws and re-plans the armed mix). */
    object CancelOrReplan : ReplayOp {
        override val kind: String get() = "CancelOrReplan"
        override fun toString() = kind
    }

    /**
     * Turns on a setting the engine cannot honour ([setting]: `karaoke`, `bit_perfect`, `playback_speed`,
     * `automix_off`, `skip_silence`; a trailing `@mix` first moves into the planned mix), applies what the
     * service does ([engineSettingsYield] on [EnginePlayer.transitionCommitted]), turns it off and re-enters.
     */
    data class SettingsYieldAndReentry(val setting: String) : ReplayOp {
        override val kind: String get() = "SettingsYieldAndReentry"
        override fun params(): Map<String, Any> = mapOf("setting" to setting)
    }
}

/** Faults the detector proof injects into the otherwise unchanged replay runner. */
internal enum class FaultMode {
    NONE,
    /** After the shown song changes, the UI clock pairs the new song's position with the previous song's duration. */
    CLOCK_MISMATCH,
    /** After a settings yield, a stale legacy executor flag (hold, mix view) is written while legacy mixing is retired. */
    STALE_LEGACY_FLAG,
}

/** What a replay found wrong. Two violations are the same failure when their [kind] is the same. */
internal data class Violation(val kind: String, val detail: String, val tick: Int, val opIndex: Int)

internal data class ReplayResult(
    val violation: Violation?,
    /** The operations that ran, then the engine's last events at the failure. */
    val trace: List<String>,
    /** What the run actually exercised (focus loss paused, stall recovered, yield now, re-entered ...). */
    val facts: Set<String>,
    val counts: Map<String, Int>,
    val ticks: Int,
)

internal val DEFAULT_REPLAY_DIR = File("build/reports/engine-replay")

/**
 * 1-minimal delta debugging (ddmin): the shortest sub-sequence of [ops], order kept, that still fails with
 * the same [Violation.kind] under [runner]. The fixed start of every replay is not an operation, so it is
 * always kept. Returns [ops] itself when no candidate reproduces [targetKind]. [maxRuns] bounds the total
 * candidate attempts; out of budget, the smallest reproducing list found so far is returned. [targetKind]
 * is that kind as already observed by the caller on the run being minimized; it is not re-derived by
 * rerunning [ops] (a rerun can flake to null,
 * returning all ops before any candidate is tried, or to another kind, retargeting the whole search).
 */
internal fun minimizeFailingOps(
    seed: Long,
    ops: List<ReplayOp>,
    runner: (Long, List<ReplayOp>) -> Violation?,
    targetKind: String,
    maxRuns: Int = 80,
): List<ReplayOp> {
    val target = targetKind
    var runs = 0
    val seenKinds = sortedSetOf<String>()
    fun reproduces(candidate: List<ReplayOp>): Boolean {
        if (runs >= maxRuns) return false
        runs++
        val kind = runner(seed, candidate)?.kind
        if (kind != null) seenKinds += kind
        return kind == target
    }
    var current = ops
    var granularity = 2
    while (current.size >= 2) {
        val chunk = (current.size + granularity - 1) / granularity
        var reduced = false
        var start = 0
        while (start < current.size) {
            val candidate = current.subList(0, start) + current.subList(minOf(start + chunk, current.size), current.size)
            if (reproduces(candidate)) {
                current = candidate
                granularity = maxOf(granularity - 1, 2)
                reduced = true
                break
            }
            start += chunk
        }
        if (!reduced) {
            if (granularity >= current.size) break
            granularity = minOf(granularity * 2, current.size)
        }
    }
    // The last operation standing is only needed if the fixed start alone does not fail.
    if (current.size == 1 && reproduces(emptyList())) current = emptyList()
    // Evidence if minimization fails to shrink: which kinds candidate runs actually produced.
    println("ENGINE_REPLAY_MINIMIZE seed=$seed target=$target runs=$runs ops=${ops.size} minimized=${current.size} candidateKinds=$seenKinds")
    return current
}

/** Writes `dir/failing-seed-<seed>.json`: everything needed to run the failure again, and what it looked like. */
internal fun saveFailingReplay(
    dir: File = DEFAULT_REPLAY_DIR,
    seed: Long,
    originalOps: List<ReplayOp>,
    minimizedOps: List<ReplayOp>,
    violation: Violation,
    eventTrace: List<String>,
): File {
    dir.mkdirs()
    val file = File(dir, "failing-seed-$seed.json")
    val document = linkedMapOf<String, Any?>(
        "schema" to "bitchord.engine-replay.v1",
        "seed" to seed,
        "reproduce" to "-Dbitchord.replay.first=$seed -Dbitchord.replay.seeds=1",
        "violation" to linkedMapOf(
            "kind" to violation.kind, "detail" to violation.detail, "tick" to violation.tick, "opIndex" to violation.opIndex),
        "originalOps" to originalOps.map(ReplayJson::opToMap),
        "minimizedOps" to minimizedOps.map(ReplayJson::opToMap),
        "eventTrace" to eventTrace.take(96),
    )
    file.writeText(ReplayJson.write(document) + "\n")
    return file
}

/** Just enough JSON to persist and reload a replay without a library. */
internal object ReplayJson {
    fun opToMap(op: ReplayOp): Map<String, Any?> = linkedMapOf<String, Any?>("op" to op.kind).also { it.putAll(op.params()) }

    fun opFromMap(m: Map<*, *>): ReplayOp {
        fun int(key: String) = (m[key] as Number).toInt()
        return when (val kind = m["op"] as String) {
            "Advance" -> ReplayOp.Advance(int("ticks"))
            "RapidSkip" -> ReplayOp.RapidSkip(int("steps"))
            "Seek" -> ReplayOp.Seek((m["fraction"] as Number).toDouble())
            "QueueDuplicatePair" -> ReplayOp.QueueDuplicatePair(int("songIndex"))
            "PruneAtTakeover" -> ReplayOp.PruneAtTakeover
            "TransientFocusLossAndResume" -> ReplayOp.TransientFocusLossAndResume
            "BecomingNoisyUnplug" -> ReplayOp.BecomingNoisyUnplug
            "ToggleBackground" -> ReplayOp.ToggleBackground(m["foreground"] as Boolean)
            "SimulateBufferingStall" -> ReplayOp.SimulateBufferingStall(int("ticks"))
            "CancelOrReplan" -> ReplayOp.CancelOrReplan
            "SettingsYieldAndReentry" -> ReplayOp.SettingsYieldAndReentry(m["setting"] as String)
            else -> throw IllegalArgumentException("unknown replay op $kind")
        }
    }

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    fun write(v: Any?): String = when (v) {
        null -> "null"
        is String -> quote(v)
        is Boolean, is Int, is Long -> v.toString()
        is Double -> if (v.isFinite()) v.toString() else "null"
        is Float -> if (v.isFinite()) v.toString() else "null"
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + write(it.value) }
        is Iterable<*> -> v.joinToString(",", "[", "]") { write(it) }
        else -> quote(v.toString())
    }

    /** Objects as [Map], arrays as [List], integers as [Long], other numbers as [Double]. Throws on invalid JSON. */
    fun parse(text: String): Any? = Parser(text).document()

    private class Parser(private val s: String) {
        private var i = 0

        fun document(): Any? {
            val v = value()
            ws()
            require(i == s.length) { "trailing characters at $i" }
            return v
        }

        private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

        private fun value(): Any? {
            ws()
            require(i < s.length) { "unexpected end of JSON" }
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> num()
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            require(s.startsWith(word, i)) { "bad literal at $i" }
            i += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws()
                val key = str()
                ws()
                require(s[i] == ':') { "expected ':' at $i" }
                i++
                m[key] = value()
                ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == '}') { "expected '}' at $i" }
                i++
                return m
            }
        }

        private fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l += value()
                ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == ']') { "expected ']' at $i" }
                i++
                return l
            }
        }

        private fun str(): String {
            require(s[i] == '"') { "expected string at $i" }
            i++
            val out = StringBuilder()
            while (true) {
                require(i < s.length) { "unterminated string" }
                val c = s[i++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000c')
                            'u' -> { out.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun num(): Any {
            val start = i
            while (i < s.length && s[i] in "+-0123456789.eE") i++
            require(i > start) { "unexpected character '${s[start]}' at $start" }
            val t = s.substring(start, i)
            return if ('.' in t || 'e' in t || 'E' in t) t.toDouble() else t.toLong()
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The replay harness.
// ---------------------------------------------------------------------------------------------------------------

/**
 * Seeded, deterministic replays of the real playback state paths on virtual time.
 *
 * Everything below the operations is the production code: the real [EnginePlayer] on the real native engine
 * (songs are tapes of a steady tone on the left and the song's own clock on the right, so every sample that
 * reaches the [Speaker] says which song it is and where in it), wrapped by the real [StableSessionPlayer]
 * the session shows controllers, read by the real [resolvePolledClock] exactly as the foreground UI poll does,
 * with the real [TickEngine] (legacy mixing retired, as in production) driving the real [EngineMixVisuals],
 * the real [EngineFocus] on a shadowed AudioManager, and Robolectric's virtual clock for time. A replay is a
 * list of [ReplayOp]; an [InvariantCheck] runs on every tick and the first violation ends it. The operations
 * go to the engine the way the stress test's do; the facade, the clock poll and the tick are the readers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
// The player needs no encryption, and Robolectric's library for it does not load on every computer.
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineDeterministicReplayTest {
    private lateinit var dir: File
    private val songs = HashMap<String, Song>()

    private class Song(val id: String, val hz: Double, val tape: Tape, val lengthMs: Long)

    @Before fun tapes() {
        dir = Files.createTempDirectory("engine-replay").toFile()
        repeat(SONGS) { n ->
            val hz = 80.0 + 12 * n
            val cycles = (hz * (12 + n % 4)).toInt()
            val frames = (cycles * 48_000 / hz).toInt()
            val file = File(dir, "song$n.pcm")
            val pcm = FloatArray(frames * 2)
            for (i in 0 until frames) {
                pcm[i * 2] = (LEVEL * sin(2 * PI * hz * i / 48_000)).toFloat()
                pcm[i * 2 + 1] = i / CLOCK
            }
            val writer = NativeEngine.tapeCreate(file.path, frames.toLong(), ByteArray(32) { n.toByte() })
            check(writer != 0L && NativeEngine.tapeAppend(writer, pcm, frames) && NativeEngine.tapeFinish(writer, frames.toLong()))
            NativeEngine.tapeClose(writer, true)
            songs["song$n"] = Song("song$n", hz, Tape("song$n", file.path, "asset$n", frames.toLong()), frames / 48L)
        }
    }

    @After fun clean() {
        unmockkAll()
        Speaker.reset()
        StableSessionPlayer.running = null
        AutoMixVisualFeed.cancel()
        ShownTrack.report(null, 0L)
        dir.deleteRecursively()
    }

    private fun runReplay(seed: Long, ops: List<ReplayOp>, fault: FaultMode): ReplayResult {
        val session = ReplaySession(seed, fault)
        try { return session.run(ops) } finally { session.close() }
    }

    // ----- the tests -------------------------------------------------------------------------------------------

    @Test fun seededDeterministicReplaysPreserveAllPlaybackInvariants() {
        val seeds = System.getProperty("bitchord.replay.seeds")?.toIntOrNull() ?: 8
        val first = System.getProperty("bitchord.replay.first")?.toIntOrNull() ?: 1
        val reportDir = System.getProperty("bitchord.replay.dir")?.let(::File) ?: DEFAULT_REPLAY_DIR
        val covered = HashSet<String>()
        val facts = HashSet<String>()
        val failures = mutableListOf<String>()
        var ticks = 0
        for (seed in first until first + seeds) {
            val ops = generateOps(seed.toLong(), seed - first)
            covered += ops.map { it.kind }
            val result = runReplay(seed.toLong(), ops, FaultMode.NONE)
            ticks += result.ticks
            facts += result.facts
            val violation = result.violation ?: continue
            val minimized = minimizeFailingOps(seed.toLong(), ops, { s, o -> runReplay(s, o, FaultMode.NONE).violation }, violation.kind)
            val file = saveFailingReplay(reportDir, seed.toLong(), ops, minimized, violation, result.trace)
            failures += "seed=$seed ${violation.kind} at tick ${violation.tick} (op #${violation.opIndex}): ${violation.detail}\n" +
                "  minimized to ${minimized.size} of ${ops.size} ops: $minimized\n  saved ${file.absolutePath}"
        }
        println("ENGINE_REPLAY seeds=$seeds ticks=$ticks failures=${failures.size} kinds=${covered.size} facts=${facts.sorted()}")
        assertTrue(failures.take(4).joinToString("\n\n", "${failures.size} failing seeds\n"), failures.isEmpty())
        if (seeds >= 2) assertEquals("every operation kind is replayed", ALL_KINDS, covered)
    }

    /** Duplicate `[A, A]`, prune at the takeover, focus loss, becoming noisy, a stall and a settings yield with re-entry, in one run. */
    @Test fun targetedDuplicatePruneFocusNoisyYieldAndReentryScenario() {
        val ops = listOf(
            ReplayOp.Advance(25),
            ReplayOp.QueueDuplicatePair(3),
            ReplayOp.Advance(40),
            ReplayOp.PruneAtTakeover,
            ReplayOp.Advance(20),
            ReplayOp.TransientFocusLossAndResume,
            ReplayOp.Advance(15),
            ReplayOp.BecomingNoisyUnplug,
            ReplayOp.Advance(15),
            ReplayOp.ToggleBackground(false),
            ReplayOp.Advance(10),
            ReplayOp.ToggleBackground(true),
            ReplayOp.SimulateBufferingStall(25),
            ReplayOp.Advance(20),
            ReplayOp.CancelOrReplan,
            ReplayOp.Advance(20),
            ReplayOp.Seek(0.0),
            ReplayOp.Seek(0.62),
            ReplayOp.Seek(0.95),
            ReplayOp.RapidSkip(4),
            ReplayOp.SettingsYieldAndReentry("karaoke"),
            ReplayOp.Advance(30),
            ReplayOp.SettingsYieldAndReentry("playback_speed@mix"),
            ReplayOp.Advance(30),
            ReplayOp.SettingsYieldAndReentry("bit_perfect"),
            ReplayOp.SettingsYieldAndReentry("automix_off"),
            ReplayOp.Advance(20),
        )
        val result = runReplay(77L, ops, FaultMode.NONE)
        println("ENGINE_REPLAY_SCENARIO ticks=${result.ticks} facts=${result.facts.sorted()} counts=${result.counts}")
        val violation = result.violation
        assertNull("${violation?.kind} at tick ${violation?.tick} (op #${violation?.opIndex}): ${violation?.detail}\n" +
            result.trace.joinToString("\n  "), violation)
        val required = listOf(
            "dup_pair_queued", "pruned_at_takeover", "focus_loss_paused", "focus_resumed", "noisy_paused", "noisy_resumed",
            "background_toggled", "stall_recovered", "replanned", "yield_now", "reentered",
        )
        assertTrue("not exercised: ${required - result.facts}; ran ${result.facts.sorted()}", result.facts.containsAll(required))
    }

    /**
     * The detector proof (negative control): the same runner, invariant detector and minimizer, with a fault
     * injected into each. The fault-free run of the same operations is clean, the faulty one is caught with
     * the right failure class, the minimizer shrinks the trace, and the failing seed is written to disk and
     * read back as a replay that fails the same way.
     */
    @Test fun injectedFaultsAreDetectedMinimizedAndPersisted() {
        val reportDir = Files.createTempDirectory("engine-replay-report").toFile()
        try {
            val cases = listOf(
                Triple(FaultMode.CLOCK_MISMATCH, 9_001L, listOf(
                    ReplayOp.Advance(6), ReplayOp.Seek(0.3), ReplayOp.ToggleBackground(false), ReplayOp.ToggleBackground(true),
                    ReplayOp.RapidSkip(2), ReplayOp.Advance(6), ReplayOp.SimulateBufferingStall(4))),
                Triple(FaultMode.STALE_LEGACY_FLAG, 9_002L, listOf(
                    ReplayOp.Advance(6), ReplayOp.QueueDuplicatePair(2), ReplayOp.Seek(0.5),
                    ReplayOp.SettingsYieldAndReentry("karaoke"), ReplayOp.Advance(6), ReplayOp.CancelOrReplan,
                    ReplayOp.TransientFocusLossAndResume)),
            )
            for ((fault, seed, ops) in cases) {
                val expectedKind = if (fault == FaultMode.CLOCK_MISMATCH) "CLOCK_MISMATCH" else "LEGACY_EXECUTOR_ACTIVE"
                val clean = runReplay(seed, ops, FaultMode.NONE)
                assertNull("$fault control run is not clean: ${clean.violation}\n${clean.trace.joinToString("\n  ")}", clean.violation)

                val faulty = runReplay(seed, ops, fault)
                val violation = faulty.violation
                    ?: throw AssertionError("$fault was not detected\n${faulty.trace.joinToString("\n  ")}")
                assertEquals("$fault: ${violation.detail}", expectedKind, violation.kind)

                val minimized = minimizeFailingOps(seed, ops, { s, o -> runReplay(s, o, fault).violation }, violation.kind)
                assertTrue("$fault: ${minimized.size} of ${ops.size} ops after minimizing", minimized.size < ops.size)

                val file = saveFailingReplay(reportDir, seed, ops, minimized, violation, faulty.trace)
                assertEquals("failing-seed-$seed.json", file.name)
                val parsed = ReplayJson.parse(file.readText()) as Map<*, *>
                assertEquals(seed, (parsed["seed"] as Number).toLong())
                assertEquals(expectedKind, (parsed["violation"] as Map<*, *>)["kind"])
                val saved = (parsed["originalOps"] as List<*>).map { ReplayJson.opFromMap(it as Map<*, *>) }
                val reloaded = (parsed["minimizedOps"] as List<*>).map { ReplayJson.opFromMap(it as Map<*, *>) }
                assertEquals(ops, saved)
                assertEquals(minimized, reloaded)
                assertTrue((parsed["eventTrace"] as List<*>).isNotEmpty())
                // The persisted failure is a replay: loaded back, it fails the same way.
                assertEquals(expectedKind, runReplay(seed, reloaded, fault).violation?.kind)
                println("ENGINE_REPLAY_FAULT $fault kind=$expectedKind ops=${ops.size} minimized=${minimized.size} $minimized file=${file.name}")
            }
        } finally {
            reportDir.deleteRecursively()
        }
    }

    /**
     * The minimizer must not re-derive its target by rerunning the full ops: that rerun can flake to
     * null (early return of every op, no candidate tried) or to another kind (wrong target). Anchored
     * to the caller's observed kind, a pure runner with either full-list flake still minimizes.
     * Deterministic: the runner is a pure function of the candidate list.
     */
    @Test fun minimizerAnchorsToObservedKindWhenFullRerunFlakes() {
        val ops = listOf(
            ReplayOp.Advance(6), ReplayOp.CancelOrReplan, ReplayOp.TransientFocusLossAndResume)
        // The full list would flake to null if rerun (the old target derivation); ddmin candidates
        // are proper subsequences, so that branch is never taken now. Any non-empty subsequence
        // without CancelOrReplan reproduces the observed kind; the first candidate tried (dropping
        // the first chunk of two ops) is [TransientFocusLossAndResume] and already reproduces.
        fun runner(c: List<ReplayOp>): Violation? = when {
            c == ops -> null
            ReplayOp.CancelOrReplan in c -> Violation("NO_SOUND", "diverted candidate", 0, 0)
            c.isEmpty() -> null
            else -> Violation("LEGACY_EXECUTOR_ACTIVE", "reproduced", 0, 0)
        }
        val minimized = minimizeFailingOps(9_002L, ops, { _, c -> runner(c) }, "LEGACY_EXECUTOR_ACTIVE")
        assertEquals(listOf(ReplayOp.TransientFocusLossAndResume), minimized)
        // Wrong-kind full rerun must not retarget minimization either.
        val wrongKind = minimizeFailingOps(9_002L, ops, { _, c ->
            if (c == ops) Violation("NO_SOUND", "wrong kind", 0, 0) else runner(c)
        }, "LEGACY_EXECUTOR_ACTIVE")
        assertEquals(listOf(ReplayOp.TransientFocusLossAndResume), wrongKind)
    }

    // ----- the operation generator -----------------------------------------------------------------------------

    /**
     * A reproducible sequence for [seed]: seven of the ten non-trivial operation kinds, starting at a different
     * place in the cycle for each [index], with playback between them. Any two consecutive seeds together
     * replay every kind.
     */
    private fun generateOps(seed: Long, index: Int): List<ReplayOp> {
        val random = Random(seed * 7_919 + 13)
        val kinds = ArrayList<String>()
        repeat(7) { kinds += OPERATION_KINDS[(index * 3 + it) % OPERATION_KINDS.size] }
        kinds.shuffle(random)
        val ops = ArrayList<ReplayOp>()
        ops += ReplayOp.Advance(30)
        for (kind in kinds) {
            ops += when (kind) {
                "RapidSkip" -> listOf(ReplayOp.RapidSkip(2 + random.nextInt(4)))
                "Seek" -> listOf(ReplayOp.Seek(doubleArrayOf(0.0, 0.05, 0.4, 0.62, 0.8, 0.93, 0.97)[random.nextInt(7)]))
                "QueueDuplicatePair" -> listOf(ReplayOp.QueueDuplicatePair(random.nextInt(SONGS)))
                "PruneAtTakeover" -> listOf(ReplayOp.PruneAtTakeover)
                "TransientFocusLossAndResume" -> listOf(ReplayOp.TransientFocusLossAndResume)
                "BecomingNoisyUnplug" -> listOf(ReplayOp.BecomingNoisyUnplug)
                "ToggleBackground" -> listOf(ReplayOp.ToggleBackground(false), ReplayOp.Advance(8), ReplayOp.ToggleBackground(true))
                "SimulateBufferingStall" -> listOf(ReplayOp.SimulateBufferingStall(intArrayOf(5, 15, 30)[random.nextInt(3)]))
                "CancelOrReplan" -> listOf(ReplayOp.CancelOrReplan)
                else -> listOf(ReplayOp.SettingsYieldAndReentry(
                    listOf("karaoke", "bit_perfect", "playback_speed", "automix_off", "playback_speed@mix", "karaoke@mix")[random.nextInt(6)]))
            }
            ops += ReplayOp.Advance(intArrayOf(3, 8, 15, 30, 60)[random.nextInt(5)])
        }
        return ops
    }

    // ----- the replay session ----------------------------------------------------------------------------------

    /** A plain ExoPlayer double that records which getters/setters the code under test touched. */
    private class Deck {
        val item: MediaItem = MediaItem.Builder().setMediaId("A").build()
        val next: MediaItem = MediaItem.Builder().setMediaId("B").build()
        val reads = mutableListOf<String>()
        val mutations = mutableListOf<String>()
        val player: androidx.media3.exoplayer.ExoPlayer = Proxy.newProxyInstance(
            androidx.media3.exoplayer.ExoPlayer::class.java.classLoader, arrayOf(androidx.media3.exoplayer.ExoPlayer::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Deck"
                "getCurrentMediaItem" -> item
                "getCurrentPosition" -> 190_000L
                "getDuration" -> 200_000L
                "getNextMediaItemIndex" -> 1
                "getCurrentMediaItemIndex" -> 0
                "getMediaItemCount" -> 2
                "getMediaItemAt" -> if (args!![0] == 0) item else next
                "isPlaying", "getPlayWhenReady" -> { reads.add(method.name); true }
                "setPauseAtEndOfMediaItems" -> { mutations.add("${method.name}(${args!![0]})"); null }
                "play", "pause", "seekTo", "setVolume", "setPlayWhenReady" -> { mutations.add(method.name); null }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> androidx.media3.common.C.INDEX_UNSET
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as androidx.media3.exoplayer.ExoPlayer
    }

    /** The settings a session changes, put back when it closes. */
    private class SavedSettings {
        val fade = AppSettings.smartFadeEnabled.value
        val karaoke = AppSettings.karaokeEnabled.value
        val bitPerfect = AppSettings.bitPerfectMode.value
        val speed = AppSettings.playbackSpeed.value
        val skipSilence = AppSettings.skipSilence.value
        val view = AppSettings.smartMixView.value
        val preview = AppSettings.smartMixPreview.value
        val window = AppSettings.smartTransitionWindow.value
        val mixVisual = AppSettings.mixVisual.value
    }

    private inner class ReplaySession(private val seed: Long, private val fault: FaultMode) {
        var violation: Violation? = null
        private var engineTail = emptyList<String>()
        private val trace = ArrayDeque<String>()
        private val counts = HashMap<String, Int>()
        private val facts = LinkedHashSet<String>()
        private var seenEvents = emptyList<String>()
        private var ticks = 0
        private var opIndex = -1

        // The collaborators: ExoPlayer is a plain double that must never be touched while the engine plays.
        private val deck = Deck()
        private val controller: CrossfadeController
        private val ticker: TickEngine
        private val visuals: EngineMixVisuals
        private val analyzer = mockk<TrackAnalyzer>(relaxed = true)
        private val enginePreparer = mockk<PairPreparer>(relaxed = true)
        private val engineController = mockk<CrossfadeController>(relaxed = true)
        private val generations = AtomicLong(1_000)
        private val decodes = AtomicInteger()
        private val planRandom = Random(seed * 31 + 7)
        private val saved = SavedSettings()

        // What is playing.
        var engine: EnginePlayer? = null
        private var facade: StableSessionPlayer<EnginePlayer>? = null
        private var nextSong = 0
        private var entrySeq = 0
        private var stopAfter = false
        private var foreground = true
        private var settingsActive = false
        private var pendingHandBack: Triple<Int, Long, String?>? = null
        private var plainQueue = emptyList<MediaItem>()
        private var plainIndex = 0
        private var plainPos = 0L
        private var plainPlay = false
        private var lastReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST

        // What was heard.
        private var last = Float.NaN
        private var lastL = 0f
        private var lastR = 0f
        private var worst = 0f
        private var worstFrom = 0f
        private var worstTo = 0f
        private var worstAtMs = 0
        private var framesHeard = 0L
        /** A fresh engine opens a cold output mid-song: its first audible onset is a boundary, like a seek's. */
        private var onsetUntilFrame = 0L
        private var stallMs = 0

        // What the screen showed.
        private var calm = 0
        private var shownItem: String? = null
        private var shownEntry: String? = null
        private var shownMs = 0L
        private var wrongMs = 0
        private var sinceOp = 0
        private var changedAt = 0
        private var itemBefore: String? = null
        private var blendMs = 0
        private var settledHeardMs = -1L
        private var shownUiId: String? = null
        private var shownUiEntry: String? = null
        private var previousUiId: String? = null
        private var clockFaultArmed = false
        private var staleFaultArmed = false
        private var lastGeneration = 0L

        init {
            Speaker.reset()
            installSpeaker()
            AppSettings.smartFadeEnabled.value = true
            AppSettings.karaokeEnabled.value = false
            AppSettings.bitPerfectMode.value = BitPerfectMode.OFF
            AppSettings.playbackSpeed.value = 1f
            AppSettings.skipSilence.value = false
            AppSettings.smartMixView.value = null
            AppSettings.smartMixPreview.value = null
            AppSettings.smartTransitionWindow.value = null
            AppSettings.mixVisual.value = MixVisualState()
            AutoMixVisualFeed.cancel()
            ShownTrack.report(null, 0L)

            every { analyzer.analysisUpdates } returns MutableSharedFlow()
            every { analyzer.analysisFor(any()) } answers {
                TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = firstArg(), quality = TrackAnalysis.QUALITY_FULL)
            }
            every { analyzer.shouldDeferAnalysisForLiveTape(any(), any(), any()) } returns false
            every { analyzer.tapeGateMediaId(any(), any(), any()) } returns null
            every { analyzer.hasCanonicalTapeSource(any()) } returns false
            every { analyzer.analysisMatchesSource(any(), any(), any(), any()) } returns true
            every { analyzer.stemsEnabled() } returns false
            mockkConstructor(TapeStore::class)
            every { anyConstructed<TapeStore>().get(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                if (decodes.incrementAndGet() % 6 == 0) Thread.sleep(2)  // a decode is not always instant
                songs.getValue(firstArg()).tape
            }
            mockkObject(EngineSeekAssets.Companion, EngineStemTarget.Companion)
            every { EngineSeekAssets.capture(any(), any(), any(), any()) } returns null
            every { EngineStemTarget.from(any(), any()) } returns null
            every { engineController.enginePreparer() } returns enginePreparer
            every { engineController.engineRequest(any()) } answers {
                val p = engine
                val a = p?.currentMediaItem?.mediaId
                val b = p?.nextMediaItemIndex?.takeIf { it >= 0 }?.let { p.getMediaItemAt(it).mediaId }
                if (a == null || b == null) null
                else PrepRequest(PrepTrack(a, 12.0), PrepTrack(b, 12.0), com.music.bitchord.playback.smart.choreo.DjLevel.entries.last(), 0.0)
            }
            coEvery { enginePreparer.engineSession(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                session(firstArg(), secondArg(), thirdArg(), arg(6), arg(8))
            }

            // The real tick engine with legacy ExoPlayer mixing retired, as the service builds its controller.
            controller = CrossfadeController(
                scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
                active = { deck.player },
                standby = { deck.player },
                onHandoff = { _, _ -> throw AssertionError("legacy retirement must not hand off players") },
                analysisFor = { item -> TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = item.mediaId) },
                legacyMixingRetired = true,
            )
            controller.enginePlayer = { engine }
            ticker = (CrossfadeController::class.java.getDeclaredField("tickEngine\$delegate")
                .apply { isAccessible = true }.get(controller) as Lazy<*>).value as TickEngine
            visuals = (TickEngine::class.java.getDeclaredField("engineMixVisuals\$delegate")
                .apply { isAccessible = true }.get(ticker) as Lazy<*>).value as EngineMixVisuals
        }

        private fun installSpeaker() {
            Speaker.heard = { l, r ->
                if (!last.isNaN() && abs(l - last) > worst) { worst = abs(l - last); worstFrom = last; worstTo = l; worstAtMs = Math.round(r * CLOCK) / 48 }
                last = l; lastL = l; lastR = r
            }
        }

        // ----- the engine, built as the service builds it --------------------------------------------------

        private fun currentRefusal(): String? = engineSettingsRefusal(
            automixOn = AppSettings.smartFadeEnabled.value,
            bitPerfectOff = AppSettings.bitPerfectMode.value == BitPerfectMode.OFF,
            speedUnity = AppSettings.playbackSpeed.value == 1f,
            skipSilenceOff = !AppSettings.skipSilence.value,
            karaokeOff = !AppSettings.karaokeEnabled.value,
        )

        private fun entryState() = EngineEntryState(
            flagOn = true, killSwitch = false,
            automixOn = AppSettings.smartFadeEnabled.value,
            speedUnity = AppSettings.playbackSpeed.value == 1f,
            skipSilenceOff = !AppSettings.skipSilence.value,
            breakerOpen = false,
            bitPerfectOff = AppSettings.bitPerfectMode.value == BitPerfectMode.OFF,
            karaokeOff = !AppSettings.karaokeEnabled.value,
            engineActive = false,
            targetMediaId = "a", currentMediaId = "a", controllerReady = true, legacyPhase = null,
            versionSwapActive = false, speakersActive = false,
        )

        private fun buildEngine(): EnginePlayer {
            val p = EnginePlayer(RuntimeEnvironment.getApplication(), analyzer, engineController, DspChain(), null,
                loudness = { 1f }, enabled = { currentRefusal() == null }, needsExoSource = { false },
                fallback = { index, ms, id, failed -> onFallback(index, ms, id, failed) },
                nextGeneration = { generations.incrementAndGet() },
                stopAfterTrack = { stopAfter })
            p.addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { lastReason = reason }
            })
            return p
        }

        /** The service's own hand-back: only the settings yield asks for it, and only without a failure. */
        private fun onFallback(index: Int, ms: Long, id: String?, failed: Boolean) {
            if (failed || !settingsActive) {
                fail("UNEXPECTED_FALLBACK", "left the engine at $index/$ms id=$id failed=$failed")
                return
            }
            pendingHandBack = Triple(index, ms, id)
        }

        /** A planned mix somewhere in A's last seconds, or (one time in three) none, leaving the safety-net fade. */
        private fun session(request: PrepRequest, a: Tape, b: Tape, selected: (TransitionPlanV1) -> Unit,
            ready: (PreparedPair) -> Unit): LoopMixSession? {
            val (skip, length, at) = synchronized(planRandom) {
                Triple(planRandom.nextInt(3) == 0, 48_000 + planRandom.nextInt(96_000), planRandom.nextInt(4 * 48_000))
            }
            if (skip || request.albumOrder) return null
            val from = a.frames - length - 9_600 - at
            val handle = HostScripts.fade(a.path, b.path, from, length)
            if (handle == 0L) return null
            val gen = request.machineGeneration!!
            val plan = TransitionPlanV1(planId = "plan-$gen-$from", generation = gen, outTrackId = a.id, inTrackId = b.id,
                djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = from / 48, frozenEntryMs = 0,
                swapDownbeatMs = from / 48, overlapDurationMs = length / 48L, barDurationMs = 2_000,
                recipeId = "S1", recipeName = "Straight")
            val pair = mockk<PreparedPair>(relaxed = true)
            every { pair.transitionPlanV1 } returns plan
            every { pair.preparedSessionNoStem } returns false
            val renderer = mockk<LoopMixRenderer>(relaxed = true)
            every { renderer.takeForEngine() } returns handle
            val session = mockk<LoopMixSession>(relaxed = true)
            every { session.renderer } returns renderer
            every { session.handoverMixSec } returns length / 48_000.0
            every { session.handoverTrack } returns length / 48_000.0
            selected(plan)
            ready(pair)
            return session
        }

        // ----- running --------------------------------------------------------------------------------------

        fun run(ops: List<ReplayOp>): ReplayResult {
            try {
                start()
                for ((i, op) in ops.withIndex()) {
                    if (violation != null) break
                    opIndex = i
                    exec(op)
                    if (violation == null) settle()
                }
                if (violation == null) finish()
            } catch (t: Throwable) {
                fail("SESSION_THREW", "$t at ${t.stackTrace.take(4).joinToString(" <- ")}")
            }
            val tail = engineTail.ifEmpty { engine?.let { runCatching { it.recentSnapshot().takeLast(14) }.getOrNull() }.orEmpty() }
            return ReplayResult(violation, trace.toList() + tail.map { "engine: ${it.take(230)}" }, facts.toSet(), counts.toMap(), ticks)
        }

        fun close() {
            runCatching { engine?.release() }
            engine = null
            facade = null
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30)
            Speaker.stalled = false
            StableSessionPlayer.running = null
            AutoMixVisualFeed.cancel()
            ShownTrack.report(null, 0L)
            AppSettings.smartFadeEnabled.value = saved.fade
            AppSettings.karaokeEnabled.value = saved.karaoke
            AppSettings.bitPerfectMode.value = saved.bitPerfect
            AppSettings.playbackSpeed.value = saved.speed
            AppSettings.skipSilence.value = saved.skipSilence
            AppSettings.smartMixView.value = saved.view
            AppSettings.smartMixPreview.value = saved.preview
            AppSettings.smartTransitionWindow.value = saved.window
            AppSettings.mixVisual.value = saved.mixVisual
        }

        private val e: EnginePlayer get() = engine ?: error("the engine is not playing")

        private fun fail(kind: String, detail: String) {
            if (violation != null) return
            engineTail = engine?.let { runCatching { it.recentSnapshot().takeLast(14) }.getOrNull() }.orEmpty()
            violation = Violation(kind, detail, ticks, opIndex)
        }

        private fun count(event: String) = counts[event] ?: 0
        private fun note(fact: String) { facts += fact }

        private fun nextItem(): MediaItem {
            nextSong = (nextSong + 1) % SONGS
            return item(nextSong, "e${entrySeq++}")
        }

        /** One queue entry: the song's file, and an entry id of its own (`[A, A]` is one media id twice). */
        private fun item(song: Int, entry: String): MediaItem = MediaItem.Builder()
            .setMediaId("song$song").setUri(Uri.parse("file:///song$song"))
            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply { putString(EXTRA_QUEUE_ENTRY_ID, entry) }).build())
            .build()

        private fun start() {
            val p = buildEngine()
            engine = p
            facade = StableSessionPlayer(p).also { StableSessionPlayer.running = it }
            act("start") {
                p.setMediaItems(List(4) { nextItem() })
                p.prepare()
                p.play()
            }
            listen(30)
        }

        private fun finish() {
            if (stopAfter) { stopAfter = false; act("sleepOff") { e.onStopAfterTrackChanged(false) } }
            if (!foreground) foreground = true
            listenTerminal(20)
            var guard = 0
            while (violation == null && !e.isPlaying && e.playbackState != Player.STATE_ENDED && guard++ < 200) {
                e.paceWhileBuffering(TICK_MS)
                tick()
            }
            listenTerminal(20)
            if (violation == null && e.playWhenReady && e.playbackState == Player.STATE_BUFFERING) fail("STUCK_BUFFERING", "stuck buffering at the end")
        }

        /** After every operation: a moment to settle, and play again if the queue ended or something paused it. */
        private fun settle() {
            listen(SETTLE_TICKS)
            if (violation != null) return
            val p = e
            if (p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE || p.mediaItemCount == 0) {
                stopAfter = false
                act("restart") {
                    p.setMediaItems(List(3) { nextItem() })
                    p.prepare()
                    p.play()
                }
                listen(10)
            } else if (!p.playWhenReady) act("resume") { p.play() }
        }

        private fun act(name: String, run: () -> Unit) {
            trace.addLast("$name@${shownItem?.removePrefix("song")}:${shownMs / 100 / 10.0}")
            if (trace.size > 40) trace.removeFirst()
            calm = 0
            sinceOp = 0
            changedAt = 0
            itemBefore = null
            shownMs = -1L
            run()
        }

        private fun length() = engine?.duration?.takeIf { it > 0 } ?: 12_000L

        // ----- the operations -------------------------------------------------------------------------------

        private fun exec(step: ReplayOp) {
            trace.addLast("#$opIndex $step")
            when (step) {
                is ReplayOp.Advance -> listen(step.ticks)
                is ReplayOp.RapidSkip -> rapidSkip(step.steps)
                is ReplayOp.Seek -> act("seek") { e.seekTo((step.fraction.coerceIn(0.0, 1.0) * length()).toLong()) }
                is ReplayOp.QueueDuplicatePair -> duplicatePair(step.songIndex)
                ReplayOp.PruneAtTakeover -> pruneAtTakeover()
                ReplayOp.TransientFocusLossAndResume -> focusLoss()
                ReplayOp.BecomingNoisyUnplug -> becomingNoisy()
                is ReplayOp.ToggleBackground -> { foreground = step.foreground; note("background_toggled"); listen(2) }
                is ReplayOp.SimulateBufferingStall -> stall(step.ticks)
                ReplayOp.CancelOrReplan -> cancelOrReplan()
                is ReplayOp.SettingsYieldAndReentry -> settingsYield(step.setting)
            }
        }

        private fun rapidSkip(steps: Int) {
            if (steps >= 3 && e.playWhenReady) intoMix()
            repeat(steps) { s ->
                if (violation != null) return
                if (s % 3 == 2) act("prev") { e.seekToPreviousMediaItem() } else act("next") { e.seekToNextMediaItem() }
                listen(1 + s % 2)
            }
        }

        /** Jumps to just before the mix that is ready and stops somewhere inside it, for the next thing to happen there. */
        private fun intoMix(): Boolean {
            val p = e
            if (!p.playWhenReady || p.mixTimeline?.running == true) return false
            // A planned mix knows its exit; the safety-net fade starts where A is when its mix does.
            val exit = p.upcomingMix?.frozenExitMs ?: p.mixTimeline?.let { t ->
                p.heardFrame?.let { heard -> p.currentPosition + (t.firstIn - heard) / 48 }
            } ?: return false
            act("toMix") { p.seekTo((exit - 600).coerceAtLeast(0)) }
            listen(60)
            return true
        }

        private fun duplicatePair(songIndex: Int) {
            val p = e
            val n = ((songIndex % SONGS) + SONGS) % SONGS
            val at = p.currentMediaItemIndex + 1
            val before = p.mediaItemCount
            act("dupPair") { p.addMediaItems(at, listOf(item(n, "dup${entrySeq++}a"), item(n, "dup${entrySeq++}b"))) }
            shadowOf(Looper.getMainLooper()).idle()
            if (p.mediaItemCount != before + 2 || p.getMediaItemAt(at).mediaId != p.getMediaItemAt(at + 1).mediaId) {
                fail("QUEUE_INCOHERENT", "[A, A] was queued at $at of $before but the queue is ${queueOf(p)}")
                return
            }
            val a = p.getMediaItemAt(at).queueEntryId
            val b = p.getMediaItemAt(at + 1).queueEntryId
            if (a == null || b == null || a == b) {
                fail("QUEUE_INCOHERENT", "the two copies of song$n are not two queue entries: $a, $b")
                return
            }
            note("dup_pair_queued")
            // Into the pair, and out of its first copy.
            act("toDup") { p.seekToNextMediaItem() }
            listen(4)
            act("dupLate") { p.seekTo((length() - 2_500).coerceAtLeast(0)) }
            listen(30)
        }

        /**
         * A user-queue song A into context song B: the queue prunes A the moment B is shown (the player's
         * onMediaItemTransition). B is already on screen and its mix is playing out: nothing restarts it.
         */
        private fun pruneAtTakeover() {
            val p = e
            if (stopAfter) { stopAfter = false; act("sleepOff") { p.onStopAfterTrackChanged(false) } }
            act("repeatOff") { p.repeatMode = Player.REPEAT_MODE_OFF }
            if (!p.playWhenReady) act("play") { p.play() }
            if (p.mediaItemCount < p.currentMediaItemIndex + 2) act("append") { p.addMediaItem(nextItem()) }
            listen(3)
            if (violation != null) return
            val outIndex = p.currentMediaItemIndex
            val takeovers = count("TAKEOVER_SHOWN")
            act("seekLate") { p.seekTo((length() - 4_000).coerceAtLeast(0)) }
            var guard = 0
            while (violation == null && guard++ < 800 && p.currentMediaItemIndex == outIndex) tick()
            if (violation != null) return
            if (p.currentMediaItemIndex == outIndex || count("TAKEOVER_SHOWN") == takeovers) {
                trace.addLast("prune skipped: the mix never took over")
                return
            }
            val generation = p.generationNow()
            val position = p.currentPosition
            val restarts = count("USER_SKIP") + count("USER_SEEK")
            val before = p.mediaItemCount
            val shownEntry = p.currentMediaItem?.queueEntryId
            val shownId = p.currentMediaItem?.mediaId
            act("prune") { p.removeMediaItem(outIndex) }
            if (p.generationNow() != generation) fail("PRUNE_RESTARTED", "pruning the outgoing song started a new generation")
            listen(150)
            if (violation != null) return
            if (count("USER_SKIP") + count("USER_SEEK") != restarts) fail("PRUNE_RESTARTED", "pruning the outgoing song restarted $shownId")
            if (p.currentMediaItem?.queueEntryId != shownEntry) fail("PRUNE_WRONG_ITEM", "shows ${p.currentMediaItem?.mediaId} after the prune, not $shownId")
            if (p.mediaItemCount != before - 1) fail("PRUNE_QUEUE_COUNT", "queue has ${p.mediaItemCount} songs after the prune, not ${before - 1}")
            if (p.currentPosition < position + 1_500) fail("PRUNE_RESTARTED", "$shownId was at $position ms at the prune, ${p.currentPosition} ms 3 s later")
            if (count("HANDOVER_WITHOUT_PRESENT") != 0) fail("HANDOVER_WITHOUT_PRESENT", "handed over to a song that was never shown")
            if (violation == null) note("pruned_at_takeover")
        }

        private fun readyToPlay(): Boolean {
            val p = e
            if (!p.playWhenReady) act("play") { p.play() }
            listen(10)
            return violation == null && p.playWhenReady && p.playbackState == Player.STATE_READY
        }

        private fun fireFocus(change: Int) {
            val audio = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
            val request = shadowOf(audio).lastAudioFocusRequest
            val listener = request?.listener
            if (listener == null) fail("FOCUS_NOT_REQUESTED", "playing, but no audio focus request was ever made")
            else listener.onAudioFocusChange(change)
        }

        /** Real time, bounded: the engine's writer thread pauses the device when asked to. */
        private fun waitForSilence(what: String): Boolean {
            val until = System.nanoTime() + 1_000_000_000L
            while (Speaker.isPlaying() && System.nanoTime() < until) {
                Thread.sleep(1)
                shadowOf(Looper.getMainLooper()).idle()
            }
            if (Speaker.isPlaying()) fail("SPEAKER_STILL_PLAYING", "the speaker was still playing after $what")
            return violation == null
        }

        private fun resumeByUser(what: String): Boolean {
            val p = e
            act("play") { p.play() }
            last = Float.NaN
            var guard = 0
            while (violation == null && !p.isPlaying && guard++ < 200) tick()
            if (violation != null) return false
            if (!p.isPlaying) { fail("RESUME_FAILED", "$what, then play() never played again"); return false }
            if (lastReason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                fail("RESUME_FAILED", "$what, then play() reported reason $lastReason")
                return false
            }
            return true
        }

        private fun focusLoss() {
            val p = e
            if (!readyToPlay()) { trace.addLast("focus loss skipped: not playing"); return }
            fireFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            shadowOf(Looper.getMainLooper()).idle()
            if (violation != null) return
            if (p.playWhenReady) { fail("FOCUS_LOSS_NOT_PAUSED", "still playing after AUDIOFOCUS_LOSS_TRANSIENT"); return }
            if (lastReason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                fail("FOCUS_LOSS_NOT_PAUSED", "paused for reason $lastReason, not an audio focus loss")
                return
            }
            if (!waitForSilence("a transient focus loss")) return
            val heard = framesHeard
            listen(12)
            if (violation != null) return
            if (framesHeard != heard) { fail("FRAMES_WHILE_PAUSED", "${framesHeard - heard} frames reached the speaker while focus was lost"); return }
            note("focus_loss_paused")
            if (resumeByUser("after a transient focus loss")) note("focus_resumed")
        }

        private fun becomingNoisy() {
            val p = e
            if (!readyToPlay()) { trace.addLast("becoming noisy skipped: not playing"); return }
            RuntimeEnvironment.getApplication().sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            shadowOf(Looper.getMainLooper()).idle()
            if (violation != null) return
            if (p.playWhenReady) { fail("NOISY_NOT_PAUSED", "still playing after ACTION_AUDIO_BECOMING_NOISY"); return }
            if (lastReason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                fail("NOISY_NOT_PAUSED", "paused for reason $lastReason, not becoming noisy")
                return
            }
            if (!waitForSilence("ACTION_AUDIO_BECOMING_NOISY")) return
            val heard = framesHeard
            listen(15)
            if (violation != null) return
            if (framesHeard != heard) { fail("FRAMES_AFTER_NOISY", "${framesHeard - heard} frames reached the speaker after becoming noisy"); return }
            note("noisy_paused")
            if (resumeByUser("after becoming noisy")) note("noisy_resumed")
        }

        private fun stall(n: Int) {
            act("stall") { Speaker.stalled = true }
            listen(n)
            Speaker.stalled = false
            stallMs = 0
            calm = 0
            listen(3)
            if (violation == null) note("stall_recovered")
        }

        private fun cancelOrReplan() {
            val p = e
            val at = p.currentMediaItemIndex + 1
            if (p.mediaItemCount > at) { act("dropNext") { p.removeMediaItem(at) }; listen(2) }
            act("replan") { p.addMediaItem(at, nextItem()) }
            listen(3)
            act("sleepOn") { stopAfter = true; p.onStopAfterTrackChanged(true) }
            listen(4)
            act("sleepOff") { stopAfter = false; p.onStopAfterTrackChanged(false) }
            if (violation == null) note("replanned")
        }

        // ----- settings yield and re-entry --------------------------------------------------------------------

        private fun applySetting(name: String, on: Boolean) {
            when (name) {
                "karaoke" -> AppSettings.karaokeEnabled.value = on
                "bit_perfect" -> AppSettings.bitPerfectMode.value = if (on) BitPerfectMode.USB_ANDROID else BitPerfectMode.OFF
                "playback_speed" -> AppSettings.playbackSpeed.value = if (on) 1.25f else 1f
                "automix_off" -> AppSettings.smartFadeEnabled.value = !on
                "skip_silence" -> AppSettings.skipSilence.value = on
                else -> fail("BAD_OP", "unknown setting $name")
            }
        }

        /**
         * What the service does when a listener setting the engine cannot honour changes while it plays: the
         * refusal names the setting, [engineSettingsYield] on [EnginePlayer.transitionCommitted] decides, ExoPlayer
         * (here the untouched double) takes plain playback only when nothing is sounding, a sounding mix is
         * never cut, and once the setting is off again the engine is entered afresh.
         */
        private fun settingsYield(setting: String) {
            val name = setting.removeSuffix("@mix")
            val p = e
            // A seek just before this may still be decoding on a busy machine. Wait for it on the real clock:
            // skipping here would skip the injected fault too, and the detector would get the blame.
            var wait = 0
            while (violation == null && p.playbackState != Player.STATE_READY && wait++ < 100) listenTerminal(1)
            if (violation != null || p.playbackState != Player.STATE_READY) { trace.addLast("settings yield skipped: not ready"); return }
            if (setting.endsWith("@mix")) intoMix()
            if (violation != null) return
            applySetting(name, true)
            val refusal = currentRefusal()
            if (refusal != name) { fail("YIELD_WRONG_REFUSAL", "$name turned on, the refusal is $refusal"); return }
            val verdict = engineEntryVerdict(entryState())
            if (verdict.reason != refusal || verdict.transient) {
                fail("YIELD_VERDICT_MISMATCH", "entry verdict ${verdict.reason}/${verdict.transient} for $refusal")
                return
            }
            val committed = p.transitionCommitted()
            val decision = engineSettingsYield(refusal, committed)
            val want = if (committed) SettingsYield.AT_BOUNDARY else SettingsYield.NOW
            if (decision != want) { fail("YIELD_WRONG_DECISION", "committed=$committed but the yield is $decision"); return }
            trace.addLast("settings $name on: committed=$committed -> $decision")
            settingsActive = true
            try {
                if (decision == SettingsYield.NOW) {
                    // Yielding now is only for an engine with nothing sounding: a mix that plays is never cut.
                    if (p.transitionCommitted()) { fail("YIELD_CUT_SOUNDING_MIX", "the engine was handed back while a mix was sounding"); return }
                    handBack(p.currentMediaItemIndex, p.currentPosition)
                    note("yield_now")
                } else {
                    // A mix that is sounding is never cut: it plays on, and the boundary hand-back takes over after it.
                    var guard = 0
                    while (violation == null && pendingHandBack == null && guard++ < 500) tick()
                    val back = pendingHandBack
                    if (violation == null && back != null) {
                        pendingHandBack = null
                        handBack(back.first, back.second)
                        note("yield_at_boundary")
                    } else if (violation == null) {
                        note("yield_deferred_past_mix")
                    }
                }
                if (violation != null) return
                if (engine == null) {
                    // Plain ExoPlayer playback, legacy mixing retired: the tick may never plan, hold or touch it.
                    repeat(12) { plainTick() }
                }
            } finally {
                settingsActive = false
                pendingHandBack = null
            }
            applySetting(name, false)
            if (violation != null) return
            val allowed = engineEntryVerdict(entryState())
            if (allowed.reason != null) { fail("REENTRY_REFUSED", "the setting is off again but entry says ${allowed.reason}"); return }
            if (engine == null) reenter()
            if (violation == null) staleFaultArmed = staleFaultArmed || fault == FaultMode.STALE_LEGACY_FLAG
        }

        /** The service's return to ExoPlayer: the engine is released and the queue is handed to plain playback. */
        private fun handBack(index: Int, positionMs: Long) {
            val p = e
            plainQueue = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }
            plainIndex = index.coerceIn(0, (plainQueue.size - 1).coerceAtLeast(0))
            plainPos = positionMs.coerceAtLeast(0L)
            plainPlay = p.playWhenReady
            engine = null
            facade = null
            StableSessionPlayer.running = null
            p.release()
            shadowOf(Looper.getMainLooper()).idle()
            // The released output closes on its own thread, and its writer drains into the one shared fake speaker for
            // a moment (the device's own settle wait is bounded by 100 ms): wait it out, so the next engine starts clean.
            Thread.sleep(OUTPUT_CLOSE_MS)
            shadowOf(Looper.getMainLooper()).idle()
            shownItem = null; shownEntry = null; shownMs = -1L; shownUiId = null; shownUiEntry = null; previousUiId = null
            settledHeardMs = -1L
            stallMs = 0
            blendMs = 0
        }

        /** The service's entry: a fresh engine takes the queue at the same song and place, and plays as it was. */
        private fun reenter() {
            Speaker.reset()
            installSpeaker()
            last = Float.NaN
            worst = 0f
            val p = buildEngine()
            engine = p
            facade = StableSessionPlayer(p).also { StableSessionPlayer.running = it }
            lastGeneration = 0L
            onsetUntilFrame = framesHeard + COLD_ONSET_FRAMES
            act("reenter") {
                p.setMediaItems(plainQueue, plainIndex, plainPos)
                p.prepare()
                p.playWhenReady = plainPlay
            }
            if (plainPlay && !p.acquireFocus()) { fail("REENTRY_FOCUS_REFUSED", "the engine was refused audio focus on re-entry"); return }
            listen(30)
            if (violation != null) return
            val expected = plainQueue.getOrNull(plainIndex)?.queueEntryId
            if (p.currentMediaItem?.queueEntryId != expected) {
                fail("REENTRY_WRONG_ITEM", "re-entered on ${p.currentMediaItem?.mediaId} (${p.currentMediaItem?.queueEntryId}), not entry $expected")
                return
            }
            if (p.mediaItemCount != plainQueue.size) { fail("REENTRY_WRONG_QUEUE", "queue has ${p.mediaItemCount} songs, not ${plainQueue.size}"); return }
            if (p.generationNow() <= 0L) { fail("REENTRY_NO_GENERATION", "the engine has no generation after entry"); return }
            note("reentered")
        }

        // ----- one tick of virtual time ------------------------------------------------------------------------

        private fun listen(n: Int) { repeat(n) { if (violation == null) tick() } }

        /** The same count as [listen], paced on the real clock while buffering. For [finish] and [settingsYield]. */
        private fun listenTerminal(n: Int) {
            repeat(n) { if (violation == null) { e.paceWhileBuffering(TICK_MS); tick() } }
        }

        /** ExoPlayer plain playback: the tick still runs, and still must never plan, hold or mark. */
        private fun plainTick() {
            ticks++
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TICK_MS))
            tickEngine()
            checkLegacy()
            if (AppSettings.smartTransitionWindow.value != null) fail("LEGACY_EXECUTOR_ACTIVE", "the seek bar still shows a mix window on plain playback")
        }

        private fun tick() {
            val p = engine
            if (p == null) { plainTick(); return }
            ticks++
            val looper = shadowOf(Looper.getMainLooper())
            p.paceWhileLoadingNext(TICK_MS, stopAfter)
            looper.idleFor(Duration.ofMillis(TICK_MS))
            Thread.sleep(0, 300_000)
            looper.idle()
            if (pendingHandBack != null) return
            val playing = p.isPlaying
            val stalled = Speaker.stalled
            if (playing && !stalled) {
                // Give the render threads real time to keep up with this faster-than-life clock, also while
                // the output refills after a seek. Sound that never comes still runs into [stallMs].
                val until = System.nanoTime() + 1_000_000_000L
                while ((!Speaker.isPlaying() || Speaker.queued() < 960) && p.isPlaying && System.nanoTime() < until) {
                    Thread.sleep(0, 200_000)
                    looper.idle()
                }
                worst = 0f
                val n = Speaker.advance(960)
                framesHeard += n
                stallMs = if (n < 960) stallMs + TICK_MS.toInt() else 0
                if (stallMs == 400) fail("NO_SOUND", "no sound for 400 ms while playing ${p.currentMediaItem?.mediaId} (${p.status()})")
                if (worst > CLICK && framesHeard > onsetUntilFrame) fail("CLICK", "click of $worst (${worstFrom} to ${worstTo}) at ${worstAtMs} ms of ${p.currentMediaItem?.mediaId}")
            } else {
                stallMs = 0
            }
            looper.idle()
            events(p)
            tickEngine()
            // The invariants, in the order they are cheapest to explain.
            checkLegacy()
            look(p, playing && !stalled)
            updateShown()
            uiPoll(p)
            checkQueueAndCover(p)
            checkGeneration(p)
        }

        private fun tickEngine() {
            try {
                ticker.considerAutoTransition()
            } catch (t: Throwable) {
                fail("TICK_ENGINE_THREW", "$t")
            }
            if (staleFaultArmed) {
                // The fault: a stale legacy executor flag written while legacy mixing is retired.
                setField("holdWanted", true)
                AppSettings.smartMixView.value = staleView()
            }
        }

        private fun field(name: String): Any? =
            CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)

        private fun setField(name: String, value: Any?) =
            CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)

        private fun staleView() = MixTransitionView(
            outgoing = MixDeck("A", "a", null, 120.0, "", durationMs = 180_000L, waveStart = 0.0, waveEnd = 8.0),
            incoming = MixDeck("B", "b", null, 120.0, "", durationMs = 180_000L, waveStart = 0.0, waveEnd = 8.0),
            outStart = 0.0, outEnd = 8.0, inStart = 0.0, inEnd = 8.0,
            beats = 0, beatMarks = FloatArray(0), fadeOut = FloatArray(0), fadeIn = FloatArray(0),
        )

        private fun events(p: EnginePlayer) {
            val now = p.recentSnapshot()
            val fresh = now.takeLast(now.size - now.indexOf(seenEvents.lastOrNull() ?: "").let { if (it < 0) 0 else it + 1 })
            seenEvents = now
            blendMs = (blendMs - TICK_MS.toInt()).coerceAtLeast(0)
            for (line in fresh) {
                val name = line.substringBefore(' ')
                counts.merge(name, 1, Int::plus)
                when (name) {
                    // Also when the queue changed under it and the player no longer shows it as a mix.
                    "SCRIPT_STARTED" -> blendMs = MAX_MIX_MS
                    "SCRIPT_ENDED", "HANDOVER", "GAPLESS_BOUNDARY", "USER_SEEK" -> blendMs = 0
                }
            }
            if (fresh.any { it.startsWith("ENGINE_ERROR") }) fail("ENGINE_ERROR", fresh.first { it.startsWith("ENGINE_ERROR") }.take(200))
            if (count("HANDOVER_WITHOUT_PRESENT") != 0) fail("HANDOVER_WITHOUT_PRESENT", "handed over to a song that was never shown")
        }

        /**
         * The single executor: with legacy mixing retired the ExoPlayer double is never read or driven, nothing
         * is planned or held, and no legacy mix view is published, whatever the engine or a setting is doing.
         */
        private fun checkLegacy() {
            if (controller.isTransitioning()) fail("LEGACY_EXECUTOR_ACTIVE", "the legacy crossfade controller left IDLE")
            if (field("holdWanted") == true) fail("LEGACY_EXECUTOR_ACTIVE", "a legacy hold is wanted (holdWanted)")
            if (field("heldAtEnd") != null) fail("LEGACY_EXECUTOR_ACTIVE", "ExoPlayer is held at its end (heldAtEnd)")
            if (AppSettings.smartMixView.value != null || AppSettings.smartMixPreview.value != null)
                fail("LEGACY_EXECUTOR_ACTIVE", "a legacy mix view or preview is published")
            if (deck.reads.isNotEmpty() || deck.mutations.isNotEmpty())
                fail("LEGACY_EXECUTOR_ACTIVE", "ExoPlayer was touched: reads=${deck.reads} mutations=${deck.mutations}")
        }

        private fun checkGeneration(p: EnginePlayer) {
            val g = p.generationNow()
            if (g < lastGeneration) fail("GENERATION_REGRESSED", "the generation went back from $lastGeneration to $g")
            lastGeneration = g
        }

        /** One song, alone, at the place shown: what is shown is what is heard, once it has settled. */
        private fun look(p: EnginePlayer, playing: Boolean) {
            val item = p.currentMediaItem?.mediaId
            val entry = p.currentMediaItem?.queueEntryId
            val ms = p.currentPosition
            sinceOp += TICK_MS.toInt()
            settledHeardMs = -1L
            if (item != shownItem || entry != shownEntry) {
                // A -> B -> A with nobody touching anything: the old cover flashing back at the end of a mix.
                if (item == itemBefore && sinceOp > 1_000 && sinceOp - changedAt < 2_500 && shownItem != null && item != shownItem)
                    fail("COVER_FLASH_BACK", "$shownItem was shown, then $item came back after ${sinceOp - changedAt} ms")
                // A change right after a skip is the listener's own; what follows it may well be that song again.
                itemBefore = shownItem.takeIf { sinceOp > 500 }; changedAt = sinceOp
                calm = 0; shownItem = item; shownEntry = entry
            } else if (shownMs >= 0 && ms < shownMs - 40 && p.playbackState == Player.STATE_READY && calm > 0) {
                // One song on repeat starts over without changing the item.
                if (ms > 4_000) fail("POSITION_RAN_BACK", "position of $item ran back from $shownMs to $ms")
            }
            shownMs = ms
            val screen = p.automixScreen
            val mixing = p.mixTimeline?.running == true || blendMs > 0
            calm = if (mixing) 0 else calm + TICK_MS.toInt()
            if (!playing || calm < 700 || p.playbackState != Player.STATE_READY) { wrongMs = 0; return }
            // Long enough after anything happened: one song, alone, at the place shown. The screen follows a
            // join by a poll or two; a mismatch that stays is the player naming a song nobody hears.
            val song = songs[item] ?: return
            val frame = Math.round(lastR * CLOCK)
            val want = (LEVEL * sin(2 * PI * song.hz * frame / 48_000)).toFloat()
            val other = abs(want - lastL) > .004f
            val away = abs(frame / 48 - ms) > 60
            wrongMs = if (other || away) wrongMs + TICK_MS.toInt() else 0
            // This clock runs ahead of the real one: a seek still on its way to the engine is not a mismatch that stays.
            if (wrongMs > 0) Thread.sleep(TICK_MS)
            if (wrongMs == 120) {
                val really = songs.values.filter { abs((LEVEL * sin(2 * PI * it.hz * frame / 48_000)).toFloat() - lastL) < .002f }.map { it.id }
                fail("SHOWN_NOT_HEARD", "shows $item at $ms ms, but hears ${if (other) "$really" else "it"} at ${frame / 48} ms")
            }
            if (screen != null && calm > 2_000 && p.mixTimeline == null) fail("STALE_AUTOMIX_SCREEN", "AutoMix still on screen: $screen")
            if (wrongMs == 0) settledHeardMs = frame / 48L
        }

        // ----- the screen: what the UI model shows and the clock it polls --------------------------------------

        /** The shown song, as the controller's state names it (the facade is what a controller sees). */
        private fun updateShown() {
            val f = facade ?: return
            val shown = f.currentMediaItem ?: return
            val id = shown.mediaId
            if (id != shownUiId) {
                if (shownUiId != null) {
                    previousUiId = shownUiId
                    if (fault == FaultMode.CLOCK_MISMATCH) clockFaultArmed = true
                }
                shownUiId = id
            }
            shownUiEntry = shown.queueEntryId
        }

        /**
         * PlayerConnection's poll, as it runs: only in the foreground and while playing, on one atomic reading
         * of the service's player ([StableSessionPlayer.liveSnapshot]) against the controller's. A clock that is
         * applied must be the shown song's, position and duration from one source, never B's position with A's.
         */
        private fun uiPoll(p: EnginePlayer) {
            val f = facade ?: return
            if (!foreground || !f.isPlaying) return
            val shown = shownUiId ?: return
            val live = StableSessionPlayer.running?.liveSnapshot()
            val controllerId = f.currentMediaItem?.mediaId
            val controllerPos = f.currentPosition
            val controllerDuration = f.duration
            val controllerPlaying = f.isPlaying
            var clock = resolvePolledClock(
                shownMediaId = shown, shownEntryId = shownUiEntry, live = live,
                controllerMediaId = controllerId, controllerPositionMs = controllerPos,
                controllerDurationMs = controllerDuration, controllerPlaying = controllerPlaying,
            ) ?: return
            if (fault == FaultMode.CLOCK_MISMATCH && clockFaultArmed) {
                // The fault: the new song's position against the duration of the one before it.
                val shownLength = songs[shown]?.lengthMs ?: 0L
                val previousLength = songs[previousUiId]?.lengthMs ?: shownLength
                clock = clock.copy(durationMs = if (previousLength != shownLength) previousLength else shownLength + 1_000L)
            }
            checkClock(p, clock, shown, live, controllerPos, controllerDuration, controllerPlaying)
        }

        private fun checkClock(p: EnginePlayer, clock: PolledClock, shown: String, live: StableSessionPlayer.LiveSnapshot?,
            controllerPos: Long, controllerDuration: Long, controllerPlaying: Boolean) {
            val length = songs[shown]?.lengthMs ?: return
            if (clock.durationMs > 0 && abs(clock.durationMs - length) > 50)
                fail("CLOCK_MISMATCH", "shows $shown (${length} ms) but the clock says ${clock.positionMs} of ${clock.durationMs} ms")
            if (clock.positionMs > length + 500) fail("CLOCK_MISMATCH", "shows $shown (${length} ms) but the clock is at ${clock.positionMs} ms")
            val fromLive = live != null && live.mediaId == shown &&
                clock == PolledClock(live.positionMs.coerceAtLeast(0L), live.durationMs.coerceAtLeast(0L), live.isPlaying)
            val fromController = clock == PolledClock(controllerPos.coerceAtLeast(0L), controllerDuration.coerceAtLeast(0L), controllerPlaying)
            if (!fromLive && !fromController) fail("CLOCK_INCOHERENT_SOURCE", "the clock $clock is neither the service's nor the controller's reading of $shown")
            // At rest the clock is where the ear is: the shown position, not another song's playhead.
            if (settledHeardMs >= 0 && shown == p.currentMediaItem?.mediaId && abs(clock.positionMs - settledHeardMs) > 150)
                fail("CLOCK_NOT_HEARD", "the clock says ${clock.positionMs} ms of $shown, the speaker is at $settledHeardMs ms")
        }

        /** Queue and cover: the controller's queue is the engine's, and the cover feed is the mix on screen. */
        private fun checkQueueAndCover(p: EnginePlayer) {
            val f = facade ?: return
            if (sinceOp >= 400) {
                val engineQueue = queueOf(p)
                val seen = queueOf(f)
                if (engineQueue != seen || p.currentMediaItem?.queueEntryId != f.currentMediaItem?.queueEntryId)
                    fail("QUEUE_INCOHERENT", "the controller sees $seen at ${f.currentMediaItemIndex}, the engine has $engineQueue at ${p.currentMediaItemIndex}")
                val entries = engineQueue.mapNotNull { it.substringAfter('#').takeIf { id -> id != "null" } }
                if (entries.size != entries.toSet().size) fail("QUEUE_INCOHERENT", "two queue entries share an id: $engineQueue")
            }
            val screen = p.automixScreen ?: return
            val feed = AutoMixVisualFeed.state.value ?: return
            if (visuals.holdsLanding || screen.phase == com.music.bitchord.playback.engine.AutomixScreenState.Phase.DONE) return
            if (feed.phase != AutoMixVisualPhase.ARMED && feed.phase != AutoMixVisualPhase.MIXING) return
            if (feed.outgoing.identity.mediaId != screen.outId || feed.incoming.identity.mediaId != screen.inId)
                fail("COVER_INCOHERENT", "the cover feed is ${feed.outgoing.identity.mediaId} -> ${feed.incoming.identity.mediaId}, the mix on screen is ${screen.outId} -> ${screen.inId}")
        }

        private fun queueOf(p: Player): List<String> = (0 until p.mediaItemCount).map {
            val i = p.getMediaItemAt(it)
            "${i.mediaId}#${i.queueEntryId}"
        }
    }

    private companion object {
        const val SONGS = 8
        const val LEVEL = .2
        const val CLICK = .03f
        const val TICK_MS = 20L
        const val SETTLE_TICKS = 5
        /** The first 100 ms the speaker plays after a re-entry are the engine starting cold, not a click. */
        const val COLD_ONSET_FRAMES = 4_800L
        /** Real time for a released engine's output to finish closing before the next one opens. */
        const val OUTPUT_CLOSE_MS = 300L
        /** The longest mix the session's planner makes, and the render-ahead it is reported early by. */
        const val MAX_MIX_MS = 3_600
        /** Frames per unit on the right channel: a 16 s song stays under .3. */
        const val CLOCK = 2_560_000f

        /** The ten operations that are more than playing on; seeds pick seven of them. */
        val OPERATION_KINDS = listOf(
            "RapidSkip", "Seek", "QueueDuplicatePair", "PruneAtTakeover", "TransientFocusLossAndResume",
            "BecomingNoisyUnplug", "ToggleBackground", "SimulateBufferingStall", "CancelOrReplan", "SettingsYieldAndReentry",
        )
        val ALL_KINDS: Set<String> = OPERATION_KINDS.toSet() + "Advance"
    }
}
