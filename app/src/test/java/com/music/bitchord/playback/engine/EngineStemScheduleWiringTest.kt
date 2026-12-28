package com.music.bitchord.playback.engine

import android.app.Application
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.smart.TrackAnalyzer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * EnginePlayer → stem-schedule wiring (review item: miss/commit/started/
 * handover/replan-replacement each produce the expected schedule call).
 * Drives the real private `onEvent` handler via reflection with synthetic
 * engine events, against a mockk analyzer that records the schedule calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineStemScheduleWiringTest {
    private lateinit var analyzer: TrackAnalyzer
    private lateinit var player: EnginePlayer

    private fun setField(name: String, value: Any?) {
        val field = EnginePlayer::class.java.getDeclaredField(name).apply { isAccessible = true }
        field.set(player, value)
    }

    private fun fireEvent(eventIndex: Int, generation: Long, text: String) {
        val v = LongArray(17)
        v[0] = eventIndex.toLong()
        v[2] = generation
        val method = EnginePlayer::class.java.getDeclaredMethod("onEvent", LongArray::class.java, String::class.java)
        method.isAccessible = true
        method.invoke(player, v, text)
    }

    @Before
    fun setUp() {
        analyzer = mockk(relaxed = true)
        every { analyzer.analysisUpdates } returns MutableSharedFlow()
        val controller = mockk<CrossfadeController>(relaxed = true)
        every { controller.enginePreparer() } returns mockk<PairPreparer>(relaxed = true)
        player = EnginePlayer(
            RuntimeEnvironment.getApplication(), analyzer, controller, DspChain(), null,
            loudness = { 1f }, enabled = { true }, needsExoSource = { false },
            fallback = { _, _, _, _ -> }, stopAfterTrack = { false },
        )
        setField("active", Tape("song-a", "/tmp/a.pcm", "asset-a", 4_800_000L))
        setField("incoming", Tape("song-b", "/tmp/b.pcm", "asset-b", 4_800_000L))
        setField("generation", 5L)
    }

    // NAMES indices: SCRIPT_ARMED=0, SWAP_REFUSED=1, SCRIPT_COMMITTED=2, SCRIPT_STARTED=3, HANDOVER=5
    @Test
    fun commitStartedAndHandoverCloseTheAttempt() {
        fireEvent(2, 5L, "plan-1|detail")
        verify { analyzer.onStemCommit("song-a", "song-b", 5L) }

        fireEvent(3, 5L, "plan-1|detail")
        verify { analyzer.onStemAttemptClosed("song-a", "song-b", 5L) }

        fireEvent(5, 5L, "plan-1|detail")
        verify { analyzer.onStemHandover("song-a", "song-b", 5L) }
    }

    @Test
    fun replanArmingClosesTheObsoleteStemAttempt() {
        val plan = mockk<TransitionPlanV1>(relaxed = true)
        every { plan.planId } returns "plan-9"
        val prepared = mockk<PreparedPair>(relaxed = true)
        every { prepared.transitionPlanV1 } returns plan
        val asked = mutableListOf<TransitionPlanV1>()
        setField("pendingReplan", EnginePlayer.PendingReplan(prepared, "FULL" to "FULL") { asked += it })

        fireEvent(0, 5L, "plan-9|detail")
        verify { analyzer.onStemAttemptClosed("song-a", "song-b", 5L) }
        assertEquals("the new plan may ask for its own stems", listOf(plan), asked)
    }

    @Test
    fun staleGenerationEventsDoNotTouchTheSchedule() {
        fireEvent(2, 99L, "plan-1|detail")
        fireEvent(5, 99L, "plan-1|detail")
        verify(exactly = 0) { analyzer.onStemCommit(any(), any(), any()) }
        verify(exactly = 0) { analyzer.onStemHandover(any(), any(), any()) }
    }
}
