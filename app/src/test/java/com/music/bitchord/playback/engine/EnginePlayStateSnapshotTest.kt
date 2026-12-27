package com.music.bitchord.playback.engine

import android.app.Application
import android.content.Context
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.StemPrepOutcome
import com.music.bitchord.playback.smart.TrackAnalyzer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Review-2 N1: `prepareEngineStems` runs off the main thread; reading the live
 * player's `playWhenReady` there throws (media3 looper confinement), which
 * lost every uncached target. PlaybackService now feeds TrackAnalyzer a
 * main-thread-written snapshot. This test proves both halves against a real
 * EnginePlayer: the live read throws off-main, and the snapshot-fed gate
 * does not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class EnginePlayStateSnapshotTest {
    private lateinit var player: EnginePlayer
    private lateinit var directory: File
    private lateinit var analyzer: TrackAnalyzer

    private val playSnapshot = AtomicBoolean(false)

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("play-state-snapshot").toFile()
        val epAnalyzer = mockk<TrackAnalyzer>(relaxed = true)
        every { epAnalyzer.analysisUpdates } returns MutableSharedFlow()
        val controller = mockk<CrossfadeController>(relaxed = true)
        player = EnginePlayer(
            RuntimeEnvironment.getApplication(), epAnalyzer, controller, DspChain(), null,
            loudness = { 1f }, enabled = { true }, needsExoSource = { false },
            fallback = { _, _, _, _ -> }, stopAfterTrack = { false },
        )
        // The production pattern (PlaybackService): snapshot written on the
        // main thread in the position refresh / play-state callback.
        playSnapshot.set(player.playWhenReady)

        mockkObject(AutomixModels)
        every { AutomixModels.isReady() } returns true
        every { AutomixModels.path(any()) } returns File(directory, "model.ort").path
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns directory
        every { context.filesDir } returns directory
        every { context.noBackupFilesDir } returns directory
        every { context.applicationContext } returns context
        analyzer = TrackAnalyzer(
            context, mockk<AudioCache>(relaxed = true),
            playbackTrackId = { "song-a" },
            playbackPositionMs = { 0L },
            playbackActive = { playSnapshot.get() },
        )
    }

    @After
    fun tearDown() {
        if (::analyzer.isInitialized) analyzer.release()
        unmockkObject(AutomixModels)
        directory.deleteRecursively()
    }

    @Test
    fun livePlayWhenReadyThrowsOffMainThreadButSnapshotGateDoesNot() = runBlocking {
        // The pre-fix wiring would read the live player here and throw.
        assertThrows(IllegalStateException::class.java) {
            runBlocking(Dispatchers.Default) { player.playWhenReady }
        }

        val token = analyzer.onStemTargetIssued("song-a", "song-b", generation = 5L)
        val a = Tape("song-a", File(directory, "a.pcm").absolutePath, "asset-a", 4_800_000L)
        val b = Tape("song-b", File(directory, "b.pcm").absolutePath, "asset-b", 4_800_000L)
        val outcome = withContext(Dispatchers.Default) {
            analyzer.prepareEngineStems(
                a, b, outBounds = 10.0 to 20.0, inBounds = null, stillWanted = { true },
                cutoffMs = 60_000L, token = token,
            )
        }
        // No thread exception: the lane reached its normal budget check, which defers here.
        assertEquals(StemPrepOutcome.BUDGET_DEFERRED, outcome)
        Unit
    }
}
