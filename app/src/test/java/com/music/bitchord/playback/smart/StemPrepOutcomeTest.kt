package com.music.bitchord.playback.smart

import android.content.Context
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.engine.Tape
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * H2: prepareEngineStems must report refusal so EnginePlayer skips the full
 * replan. Drives the real TrackAnalyzer lane entry with a closed attempt
 * token: the schedule gate refuses at admission and the outcome is
 * SCHEDULE_REFUSED (no separation attempted). A target the device budget turns
 * away ends the same way, since no stem will ever arrive for its replan.
 */
class StemPrepOutcomeTest {
    private lateinit var directory: File
    private lateinit var analyzer: TrackAnalyzer

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("stem-prep-outcome").toFile()
        mockkObject(AutomixModels)
        every { AutomixModels.isReady() } returns true
        every { AutomixModels.path(any()) } returns File(directory, "model.ort").path
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns directory
        every { context.filesDir } returns directory
        every { context.noBackupFilesDir } returns directory
        every { context.applicationContext } returns context
        analyzer = TrackAnalyzer(context, mockk<AudioCache>(relaxed = true))
    }

    @After
    fun tearDown() {
        if (::analyzer.isInitialized) analyzer.release()
        unmockkObject(AutomixModels)
        directory.deleteRecursively()
    }

    @Test
    fun closedAttemptReturnsScheduleRefused() = runBlocking {
        val token = analyzer.onStemTargetIssued("song-a", "song-b", generation = 5L)
        analyzer.onStemAttemptClosed(token)
        val a = Tape("song-a", File(directory, "a.pcm").absolutePath, "asset-a", 4_800_000L)
        val b = Tape("song-b", File(directory, "b.pcm").absolutePath, "asset-b", 4_800_000L)
        val outcome = analyzer.prepareEngineStems(
            a, b, outBounds = 10.0 to 20.0, inBounds = null, stillWanted = { true },
            cutoffMs = 60_000L, token = token,
        )
        assertEquals(StemPrepOutcome.SCHEDULE_REFUSED, outcome)
        Unit
    }

    @Test
    fun targetTheMemoryBudgetTurnsAwayReturnsBudgetDeferred() = runBlocking {
        val token = analyzer.onStemTargetIssued("song-a", "song-b", generation = 6L)
        val a = Tape("song-a", File(directory, "a.pcm").absolutePath, "asset-a", 4_800_000L)
        val b = Tape("song-b", File(directory, "b.pcm").absolutePath, "asset-b", 4_800_000L)
        val outcome = analyzer.prepareEngineStems(
            a, b, outBounds = 10.0 to 20.0, inBounds = null, stillWanted = { true },
            cutoffMs = 60_000L, token = token,
        )
        assertEquals(StemPrepOutcome.BUDGET_DEFERRED, outcome)
        Unit
    }
}
