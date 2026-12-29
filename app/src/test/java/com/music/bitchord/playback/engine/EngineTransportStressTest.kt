package com.music.bitchord.playback.engine

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.djmix.EngineSeekAssets
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PrepRequest
import com.music.bitchord.playback.djmix.PrepTrack
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalyzer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * The real [EnginePlayer] on the real native engine, used by someone who skips, seeks, pauses, repeats songs,
 * edits the queue and sets the sleep timer at any moment, including in the middle of a mix. Each song is a
 * steady tone on the left and its own clock on the right, so every sample that reaches the speaker says
 * which song it is and where in it. What the player shows must be what is heard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE, shadows = [FakeSpeakerTrack::class])
// The player needs no encryption, and Robolectric's library for it does not load on every computer.
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineTransportStressTest {
    private lateinit var dir: File
    private val songs = HashMap<String, Song>()

    private class Song(val id: String, val hz: Double, val tape: Tape)

    @Before fun tapes() {
        dir = Files.createTempDirectory("engine-stress").toFile()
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
            songs["song$n"] = Song("song$n", hz, Tape("song$n", file.path, "asset$n", frames.toLong()))
        }
    }

    @After fun clean() { unmockkAll(); dir.deleteRecursively() }

    @Test fun whatIsShownIsWhatIsHeardThroughAnyTransport() {
        val seeds = Integer.getInteger("bitchord.stress.seeds", 12)
        val first = Integer.getInteger("bitchord.stress.first", 1)
        val failures = mutableListOf<String>()
        var mixes = 0
        var fades = 0
        for (seed in first until first + seeds) {
            val listener = Listener(seed.toLong())
            try { listener.run() } finally { listener.close() }
            failures += listener.failures
            mixes += listener.count("HANDOVER")
            fades += listener.count("FALLBACK_STARTED")
        }
        println("ENGINE_STRESS seeds=$seeds failures=${failures.size} mixes=$mixes fades=$fades")
        assertTrue(failures.take(6).joinToString("\n\n", "${failures.size} failures\n"), failures.isEmpty())
        assertTrue("nothing was ever mixed", mixes > 0 && fades > 0)
    }

    /**
     * The terminal window is the same 60 ticks, counted on the real clock while buffering: a decode held
     * 400 ms real (far longer than the ~64 ms those ticks used to take while buffering) still lands READY
     * and playing inside it. Without [paceWhileBuffering] this ends still buffering.
     */
    @Test fun aSlowDecodeLandingInsideTheTerminalWindowIsNotStuckBuffering() {
        val listener = Listener(1)
        val (state, playing, readyAtTick) = try {
            listener.heldDecodeTerminal(400, release = true)
        } finally { listener.close() }
        assertTrue(
            "state=$state playing=$playing readyAtTick=$readyAtTick failures=${listener.failures}",
            state == Player.STATE_READY && playing && readyAtTick in 1..60 && listener.failures.isEmpty()
        )
    }

    /** The same window still reports a decode that never lands as stuck buffering. */
    @Test fun aDecodeThatNeverLandsIsStillStuckBuffering() {
        val listener = Listener(1)
        val (state, _, readyAtTick) = try {
            listener.heldDecodeTerminal(0, release = false)
        } finally { listener.close() }
        assertTrue(
            "state=$state readyAtTick=$readyAtTick failures=${listener.failures}",
            state == Player.STATE_BUFFERING && readyAtTick == -1 &&
                listener.failures.any { it.contains("stuck buffering") }
        )
    }

    /** The planner never blends an album played in order, and neither may the safety-net fade. */
    @Test fun anAlbumPlayedInOrderJoinsWithoutAnyFade() {
        val listener = Listener(1, albumOrder = true)
        try { listener.playThrough() } finally { listener.close() }
        assertTrue(listener.failures.joinToString("\n"), listener.failures.isEmpty())
        assertEquals(0, listener.count("FALLBACK_ARMED") + listener.count("FALLBACK_STARTED") + listener.count("HANDOVER"))
        assertEquals(1, listener.count("GAPLESS_BOUNDARY"))
    }

    /** The safety-net fade is armed only for two different songs the planner has a request for. */
    @Test fun repeatOneAndAMissingRequestNeverArmASafetyFade() {
        for ((repeatOne, noRequest) in listOf(true to false, false to true)) {
            val listener = Listener(1, repeatOne = repeatOne, noRequest = noRequest)
            try { listener.playThrough() } finally { listener.close() }
            assertTrue(listener.failures.joinToString("\n"), listener.failures.isEmpty())
            // One song faded into itself, or a pair the planner never saw, is no mix at all.
            assertEquals("repeatOne=$repeatOne noRequest=$noRequest", 0,
                listener.count("FALLBACK_ARMED") + listener.count("FALLBACK_STARTED"))
        }
    }

    /**
     * A user queue song A into context song B: the queue prunes A the moment B is shown (the player's
     * onMediaItemTransition). B is already on screen and its mix is playing out: nothing restarts it.
     */
    @Test fun anOutgoingSongPrunedAtTheTakeoverDoesNotRestartTheIncomingOne() {
        for (seed in 1L..4L) {
            val listener = Listener(seed)
            try { listener.pruneAtTakeover() } finally { listener.close() }
            assertTrue(listener.failures.joinToString("\n"), listener.failures.isEmpty())
        }
    }

    /** Seeking back to 0:00 in the moments before a mix takes over never shows the next song. */
    @Test fun seekingBackAsAMixEndsNeverShowsTheNextSong() {
        for ((n, framesBefore) in listOf(96_000L, 48_000L, 9_600L, 4_800L, 960L, 0L).withIndex()) {
            val listener = Listener(n + 3L)
            try { listener.seekBackBeforeTakeover(framesBefore) } finally { listener.close() }
            assertTrue(listener.failures.joinToString("\n"), listener.failures.isEmpty())
        }
    }

    /**
     * The sleep timer switched on while the next song already sounds: the mix plays out and playback stops
     * there, on the song that was playing and at its own end, never at the next song's position.
     */
    @Test fun theSleepTimerDuringAMixStopsOnTheSongsOwnPosition() {
        val seeds = 1L..8L
        var mixes = 0
        var fades = 0
        for (seed in seeds) {
            val listener = Listener(seed)
            try { listener.sleepDuringMix() } finally { listener.close() }
            assertTrue(listener.failures.joinToString("\n"), listener.failures.isEmpty())
            mixes += listener.count("HANDOVER")
            fades += listener.count("GAPLESS_BOUNDARY")
        }
        assertTrue("mixes=$mixes fades=$fades", mixes > 0 && fades > 0)
    }

    /**
     * The sleep timer switched off after the renderer, half a second ahead, already reached the song's end with
     * nothing to follow. That much silence is in the output; the next song starts right behind it, from its
     * own start, however long its decode takes in real time.
     */
    @Test fun cancellingTheSleepTimerAsTheSongEndsCostsAtMostTheRenderAhead() {
        val listener = Listener(1)
        try { listener.sleepOffAfterTheEndIsRendered() } finally { listener.close() }
        assertTrue(listener.failures.joinToString("\n"), listener.failures.isEmpty())
    }

    private inner class Listener(private val seed: Long, private val albumOrder: Boolean = false,
        private val repeatOne: Boolean = false, private val noRequest: Boolean = false) {
        private val random = Random(seed)
        private val trace = ArrayDeque<String>()
        val failures = mutableListOf<String>()
        private val counts = HashMap<String, Int>()
        private var seenEvents = emptyList<String>()
        private val player: EnginePlayer
        private var nextSong = 0
        private var ticks = 0
        /** Virtual ms since anything changed: an operation, a new item, a mix. */
        private var calm = 0
        private var stopAfter = false
        private var shownItem: String? = null
        private var shownMs = 0L
        private var last = Float.NaN
        private var lastL = 0f
        private var lastR = 0f
        private var worst = 0f
        private var stallMs = 0
        private var wrongMs = 0
        private var sinceOp = 0
        private var changedAt = 0
        private var itemBefore: String? = null
        /** Virtual ms left of a mix the engine reported as started: until it ends, two songs sound at once. */
        private var blendMs = 0
        /** Real ms the next decodes take on top; 0 is a finished tape. */
        @Volatile private var decodeMs = 0L
        /** While held, decodes wait here instead of returning their tape. */
        @Volatile private var decodeGate: java.util.concurrent.CountDownLatch? = null

        init {
            Speaker.reset()
            Speaker.heard = { l, r ->
                if (!last.isNaN()) worst = maxOf(worst, abs(l - last))
                last = l; lastL = l; lastR = r
            }
            val analyzer = mockk<TrackAnalyzer>(relaxed = true)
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
                decodeGate?.await()
                if (random(6) == 0) Thread.sleep(2)  // a decode is not always instant
                if (decodeMs > 0) Thread.sleep(decodeMs)
                songs.getValue(firstArg()).tape
            }
            mockkObject(EngineSeekAssets.Companion, EngineStemTarget.Companion)
            every { EngineSeekAssets.capture(any(), any(), any(), any()) } returns null
            every { EngineStemTarget.from(any(), any()) } returns null
            val preparer = mockk<PairPreparer>(relaxed = true)
            val controller = mockk<CrossfadeController>(relaxed = true)
            every { controller.enginePreparer() } returns preparer
            player = EnginePlayer(RuntimeEnvironment.getApplication(), analyzer, controller, DspChain(), null,
                loudness = { 1f }, enabled = { true }, needsExoSource = { false },
                fallback = { index, ms, id, failed -> fail("left the engine at $index/$ms id=$id failed=$failed") },
                stopAfterTrack = { stopAfter })
            every { controller.engineRequest(any()) } answers {
                val a = player.currentMediaItem?.mediaId
                val b = player.nextMediaItemIndex.takeIf { it >= 0 }?.let { player.getMediaItemAt(it).mediaId }
                if (noRequest || a == null || b == null) null else PrepRequest(PrepTrack(a, 12.0), PrepTrack(b, 12.0), com.music.bitchord.playback.smart.choreo.DjLevel.entries.last(), 0.0, albumOrder = albumOrder)
            }
            coEvery { preparer.engineSession(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                session(firstArg(), secondArg(), thirdArg(), arg(6), arg(8))
            }
        }

        private val planRandom = Random(seed * 31 + 7)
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

        fun count(event: String) = counts[event] ?: 0
        private fun random(n: Int) = random.nextInt(n)
        private fun fail(what: String) {
            if (failures.size < 3) failures += "seed=$seed tick=$ticks $what\n  ops: ${trace.joinToString(" ")}\n  engine:\n    " +
                player.recentSnapshot().takeLast(14).joinToString("\n    ") { it.take(230) }
        }
        private fun item(): MediaItem {
            // Every fifth song repeats the one before it: the same file twice in a row.
            if (random(5) != 0) nextSong = (nextSong + 1) % SONGS
            return MediaItem.Builder().setMediaId("song$nextSong").setUri(Uri.parse("file:///song$nextSong")).build()
        }
        private fun op(name: String, run: () -> Unit) {
            trace.addLast("$name@${shownItem?.removePrefix("song")}:${shownMs / 100 / 10.0}")
            if (trace.size > 24) trace.removeFirst()
            calm = 0
            sinceOp = 0
            changedAt = 0
            itemBefore = null
            shownMs = -1L
            run()
        }

        private fun step() {
            if (random(3) == 0 && intoMix()) return
            when (random(20)) {
                0, 1 -> op("next") { player.seekToNextMediaItem() }
                2 -> op("prev") { player.seekToPreviousMediaItem() }
                3, 4 -> op("seek") { player.seekTo((random(1000) / 1000.0 * length()).toLong()) }
                // Just before a mix, into it, or near the end: where mixes live.
                5, 6, 7, 8 -> op("seekLate") { player.seekTo((length() - 800 - random(6_500)).coerceAtLeast(0)) }
                9 -> { op("pause") { player.pause() }; listen(random(40)); op("play") { player.play() } }
                10, 11 -> op("playNext") { player.addMediaItem(player.currentMediaItemIndex + 1, item()) }
                12 -> op("append") { player.addMediaItem(item()) }
                13 -> if (player.mediaItemCount > player.currentMediaItemIndex + 1)
                    op("removeNext") { player.removeMediaItem(player.currentMediaItemIndex + 1) }
                14 -> if (player.mediaItemCount > player.currentMediaItemIndex + 2)
                    op("moveNext") { player.moveMediaItem(player.mediaItemCount - 1, player.currentMediaItemIndex + 1) }
                15 -> op("repeat") { player.repeatMode = random(3) }
                16 -> { op("sleepOn") { stopAfter = true; player.onStopAfterTrackChanged(true) }
                    if (random(2) == 0) { listen(random(30)); op("sleepOff") { stopAfter = false; player.onStopAfterTrackChanged(false) } } }
                17 -> op("mash") { repeat(2 + random(5)) {
                    if (random(2) == 0) player.seekToNextMediaItem() else player.seekTo((random(1000) / 1000.0 * length()).toLong())
                } }
                18 -> op("newQueue") { player.setMediaItems(List(3) { item() }, random(2), random(3) * 2_000L) }
                else -> Unit
            }
        }
        /** Jumps to just before the mix that is ready and stops somewhere inside it, for the next thing to happen there. */
        private fun intoMix(): Boolean {
            if (!player.playWhenReady || player.mixTimeline?.running == true) return false
            // A planned mix knows its exit; the safety-net fade starts where A is when its mix does.
            val exit = player.upcomingMix?.frozenExitMs ?: player.mixTimeline?.let { t ->
                player.heardFrame?.let { heard -> player.currentPosition + (t.firstIn - heard) / 48 }
            } ?: return false
            op("toMix") { player.seekTo((exit - 400 - random(800)).coerceAtLeast(0)) }
            listen(random(150))
            return true
        }
        private fun length() = player.duration.takeIf { it > 0 } ?: 12_000L

        /** [n] ticks of 20 ms, as heard. */
        private fun listen(n: Int) = repeat(n) { tick() }

        private fun tick() {
            ticks++
            val looper = shadowOf(Looper.getMainLooper())
            player.paceWhileLoadingNext(TICK_MS, stopAfter)
            looper.idleFor(Duration.ofMillis(TICK_MS))
            Thread.sleep(0, 300_000)
            looper.idle()
            val playing = player.isPlaying
            if (playing) {
                // Give the render threads real time to keep up with this faster-than-life clock, also while
                // the output refills after a seek. Sound that never comes still runs into [stallMs].
                // A seek also pauses the speaker while the engine moves, with old sound still queued in it.
                val until = System.nanoTime() + 1_000_000_000L
                while ((!Speaker.isPlaying() || Speaker.queued() < 960) && player.isPlaying && System.nanoTime() < until) {
                    Thread.sleep(0, 200_000)
                    looper.idle()
                }
                worst = 0f
                val n = Speaker.advance(960)
                stallMs = if (n < 960) stallMs + TICK_MS.toInt() else 0
                if (stallMs == 400) fail("no sound for 400 ms while playing ${player.currentMediaItem?.mediaId} (${player.status()})")
                if (worst > CLICK) fail("click of $worst")
            }
            looper.idle()
            events()
            look(playing)
        }

        private fun events() {
            val now = player.recentSnapshot()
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
            if (fresh.any { it.startsWith("ENGINE_ERROR") }) fail("engine error")
        }

        private fun look(playing: Boolean) {
            val item = player.currentMediaItem?.mediaId
            val ms = player.currentPosition
            sinceOp += TICK_MS.toInt()
            if (item != shownItem) {
                // A -> B -> A with nobody touching anything: the old cover flashing back at the end of a mix.
                if (item == itemBefore && sinceOp > 1_000 && sinceOp - changedAt < 2_500 && shownItem != null && item != shownItem)
                    fail("$shownItem was shown, then $item came back after ${sinceOp - changedAt} ms")
                // A change right after a skip is the listener's own; what follows it may well be that song again.
                itemBefore = shownItem.takeIf { sinceOp > 500 }; changedAt = sinceOp
                calm = 0; shownItem = item
            }
            else if (shownMs >= 0 && ms < shownMs - 40 && player.playbackState == Player.STATE_READY && calm > 0)
                // One song on repeat starts over without changing the item.
                if (ms > 4_000) fail("position of $item ran back from $shownMs to $ms")
            shownMs = ms
            val screen = player.automixScreen
            val mixing = player.mixTimeline?.running == true || blendMs > 0
            calm = if (mixing) 0 else calm + TICK_MS.toInt()
            if (!playing || calm < 700 || player.playbackState != Player.STATE_READY) { wrongMs = 0; return }
            // Long enough after anything happened: one song, alone, at the place shown. The screen follows a
            // join by a poll or two; a mismatch that stays is the player naming a song nobody hears.
            val song = songs[item] ?: return
            val frame = Math.round(lastR * CLOCK)
            val want = (LEVEL * sin(2 * PI * song.hz * frame / 48_000)).toFloat()
            val other = abs(want - lastL) > .004f
            val away = abs(frame / 48 - ms) > 60
            wrongMs = if (other || away) wrongMs + TICK_MS.toInt() else 0
            // This clock runs ahead of the real one: a seek still on its way to the engine is not a mismatch that stays.
            if (wrongMs > 0) {
                Thread.sleep(TICK_MS)
                // Until the seek lands the player shows its target while the old place still sounds. On a busy
                // computer that takes longer than the sleep; one that never lands still fails.
                val until = System.nanoTime() + 1_000_000_000L
                while (!player.prewarmSettled && System.nanoTime() < until) {
                    Thread.sleep(0, 200_000)
                    shadowOf(Looper.getMainLooper()).idle()
                }
            }
            if (wrongMs == 120) {
                val really = songs.values.filter { abs((LEVEL * sin(2 * PI * it.hz * frame / 48_000)).toFloat() - lastL) < .002f }.map { it.id }
                fail("shows $item at $ms ms, but hears ${if (other) "$really" else if (abs(lastL) < 1e-4f && abs(lastR) < 1e-6f) "silence, or it" else "it"} at ${frame / 48} ms")
            }
            if (screen != null && calm > 2_000 && player.mixTimeline == null) fail("AutoMix still on screen: $screen")
        }

        /** Two songs, from just before the end of the first to well into the second. */
        fun playThrough() {
            op("start") {
                player.setMediaItems(List(2) { plain(it) })
                if (repeatOne) player.repeatMode = Player.REPEAT_MODE_ONE
                player.prepare()
                player.play()
            }
            listen(100)
            op("seekLate") { player.seekTo(length() - 3_000) }
            listen(300)
            if (!repeatOne && player.currentMediaItem?.mediaId != "song1") fail("never reached the second song")
        }

        private fun plain(n: Int) = MediaItem.Builder().setMediaId("song$n").setUri(Uri.parse("file:///song$n")).build()

        /** Three songs, from just before the end of the first until the mix into the second has taken over. */
        private fun playIntoTakeover(lead: Long = 4_000) {
            op("start") {
                player.setMediaItems(List(3) { plain(it) })
                player.prepare()
                player.play()
            }
            listen(30)
            op("seekLate") { player.seekTo(length() - lead) }
        }

        /** The queue prunes the outgoing song at the takeover, as the service does for a played user-queue item. */
        fun pruneAtTakeover() {
            playIntoTakeover()
            var guard = 0
            while (guard++ < 800 && player.currentMediaItem?.mediaId != "song1") tick()
            if (player.currentMediaItem?.mediaId != "song1") { fail("the mix never took over"); return }
            if (count("TAKEOVER_SHOWN") == 0) { fail("song1 shown with no takeover"); return }
            val generation = player.generationNow()
            val position = player.currentPosition
            val restarts = count("USER_SKIP") + count("USER_SEEK")
            op("prune") { player.removeMediaItem(0) }
            if (player.generationNow() != generation) fail("pruning song0 started a new generation")
            listen(150)
            if (count("USER_SKIP") + count("USER_SEEK") != restarts) fail("pruning song0 restarted song1")
            if (player.currentMediaItem?.mediaId != "song1") fail("shows ${player.currentMediaItem?.mediaId} after the prune")
            if (player.mediaItemCount != 2) fail("queue has ${player.mediaItemCount} songs after the prune")
            if (player.currentPosition < position + 1_500) fail("song1 was at $position ms at the prune, ${player.currentPosition} ms 3 s later")
            if (count("HANDOVER_WITHOUT_PRESENT") != 0) fail("handed over to a song that was never shown")
        }

        /** Seeks the first song back to 0:00 [framesBefore] engine frames before the mix takes over. */
        fun seekBackBeforeTakeover(framesBefore: Long) {
            playIntoTakeover()
            var guard = 0
            while (guard++ < 600) {
                tick()
                val t = player.mixTimeline
                val heard = player.heardFrame
                if (t != null && t.running && heard != null && heard >= t.takeover - framesBefore) break
            }
            // B already shown: a seek now is B's, not A's.
            if (player.currentMediaItem?.mediaId != "song0") return
            op("seekBack") { player.seekTo(0) }
            listen(100)
            if (player.currentMediaItem?.mediaId != "song0")
                fail("song0 was sought back to 0:00 and ${player.currentMediaItem?.mediaId} was shown")
        }

        /** Terminal ticks only: the same count as [listen], paced on the real clock while buffering. */
        private fun listenTerminal(n: Int) {
            repeat(n) { player.paceWhileBuffering(TICK_MS); tick() }
        }

        /**
         * Starts playback, holds every decode on a latch (released after [holdMs] real ms, or never when
         * [release] is false), skips to the next song, then runs the terminal 60 ticks exactly as [run]
         * ends. Returns (playbackState, isPlaying, tick at which READY was first observed, -1 if never).
         * The latch is always released here so no decode thread is left held.
         */
        fun heldDecodeTerminal(holdMs: Long, release: Boolean): Triple<Int, Boolean, Int> {
            op("start") { player.setMediaItems(List(4) { item() }); player.prepare(); player.play() }
            listen(30)
            val gate = java.util.concurrent.CountDownLatch(1)
            decodeGate = gate
            if (release) {
                Thread {
                    try { Thread.sleep(holdMs) } catch (_: InterruptedException) {}
                    gate.countDown()
                }.apply { isDaemon = true }.start()
            }
            try {
                op("next") { player.seekToNextMediaItem() }
                var readyAtTick = -1
                repeat(60) {
                    player.paceWhileBuffering(TICK_MS)
                    tick()
                    if (readyAtTick < 0 && player.playbackState == Player.STATE_READY) readyAtTick = it + 1
                }
                if (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) fail("stuck buffering")
                return Triple(player.playbackState, player.isPlaying, readyAtTick)
            } finally {
                gate.countDown()
                decodeGate = null
            }
        }

        fun sleepDuringMix() {
            playIntoTakeover(lead = 8_500)
            var guard = 0
            while (guard++ < 600) {
                tick()
                val t = player.mixTimeline
                val heard = player.heardFrame
                if (t != null && t.running && heard != null && heard >= t.firstIn) break
            }
            if (player.currentMediaItem?.mediaId != "song0") { fail("the mix had already taken over"); return }
            op("sleepOn") { stopAfter = true; player.onStopAfterTrackChanged(true) }
            val before = player.currentPosition
            guard = 0
            while (guard++ < 600 && player.playbackState != Player.STATE_ENDED) tick()
            if (player.playbackState != Player.STATE_ENDED || player.currentMediaItem?.mediaId != "song0")
                fail("the sleep timer did not stop on song0 but on ${player.currentMediaItem?.mediaId}")
            if (player.currentPosition < before)
                fail("song0 stopped at ${player.currentPosition} ms after it was heard at $before ms")
        }

        fun sleepOffAfterTheEndIsRendered() {
            stopAfter = true
            playIntoTakeover(lead = 2_000)
            var guard = 0
            while (guard++ < 400 && count("QUEUE_ENDED") == 0) tick()
            if (count("QUEUE_ENDED") == 0 || player.currentMediaItem?.mediaId != "song0" || !player.isPlaying) {
                fail("song0 did not run up to its end with nothing after it")
                return
            }
            decodeMs = 60
            op("sleepOff") { stopAfter = false; player.onStopAfterTrackChanged(false) }
            listen(100)
            if (player.currentMediaItem?.mediaId != "song1") { fail("shows ${player.currentMediaItem?.mediaId} instead of song1"); return }
            fun frame(event: String) = player.recentSnapshot().last { it.startsWith("$event ") }.substringAfter("frame=").substringBefore(' ').toLong()
            val silence = frame("GAPLESS_BOUNDARY") - frame("QUEUE_ENDED")
            if (silence !in 1..NativeEngine.ringFrames().toLong()) fail("$silence frames of silence before song1")
        }

        fun run() {
            op("start") {
                player.setMediaItems(List(4) { item() })
                player.prepare()
                player.play()
            }
            listen(30)
            repeat(OPS) {
                step()
                listen(intArrayOf(0, 0, 1, 2, 5, 12, 25, 60, 120, 260)[random(10)])
                if (failures.size >= 3) return
                // The end of the queue, or the sleep timer's pause: start again.
                if (player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE || player.mediaItemCount == 0) {
                    stopAfter = false
                    op("restart") {
                        player.setMediaItems(List(3) { item() })
                        player.prepare()
                        player.play()
                    }
                    listen(10)
                } else if (!player.playWhenReady) op("resume") { player.play() }
            }
            if (stopAfter) { stopAfter = false; op("sleepOff") { player.onStopAfterTrackChanged(false) } }
            if (player.playbackState != Player.STATE_ENDED) listenTerminal(60)
            if (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) fail("stuck buffering")
        }

        fun close() {
            player.release()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30)
        }
    }

    private companion object {
        const val SONGS = 9
        const val OPS = 60
        const val LEVEL = .2
        const val CLICK = .03f
        const val TICK_MS = 20L
        /** The longest mix [Listener.session] makes, and the render-ahead it is reported early by. */
        const val MAX_MIX_MS = 3_600
        /** Frames per unit on the right channel: a 16 s song stays under .3. */
        const val CLOCK = 2_560_000f
    }
}
