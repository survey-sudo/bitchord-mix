package com.music.bitchord.playback.djmix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.data.settings.MixVisualState
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualPhase
import com.music.bitchord.playback.AutoMixVisualState
import com.music.bitchord.playback.AutoMixVisualTrack
import com.music.bitchord.playback.engine.AutomixScreen
import com.music.bitchord.playback.engine.EnginePlayer
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * vc162 ended the dissolve at the takeover while the player screen still named A, so the screen drew
 * A's cover again for about 0.2 s. At the dissolve's end (completed, or progress 1) the screen must
 * have B already.
 */
class EngineMixVisualsTest {
    private val sec = 48_000L
    private var nowMs = 0L
    private var current = 0
    private val items = listOf("a", "b", "c").map { MediaItem.Builder().setMediaId(it).build() }
    private val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, args ->
        when (method.name) {
            "getCurrentMediaItem" -> items[current]
            "getCurrentMediaItemIndex" -> current
            "getNextMediaItemIndex" -> if (current < items.lastIndex) current + 1 else C.INDEX_UNSET
            "getMediaItemCount" -> items.size
            "getMediaItemAt" -> items[args!![0] as Int]
            "isPlaying" -> true
            else -> error("unexpected ${method.name}")
        }
    } as Player
    private val visuals = EngineMixVisuals(nowMs = { nowMs })
    private val savedFade = AppSettings.smartFadeEnabled.value

    @Before fun setUp() {
        AppSettings.smartFadeEnabled.value = true
        ShownTrack.report("a", 0L)
    }

    @After fun tearDown() {
        AutoMixVisualFeed.cancel()
        AppSettings.smartFadeEnabled.value = savedFade
        AppSettings.mixVisual.value = MixVisualState()
        ShownTrack.report(null, 0L)
    }

    private val feed: AutoMixVisualState get() = AutoMixVisualFeed.state.value!!
    private val glowing get() = AppSettings.smartMixInProgress.value

    /** B from 100 s, taking over at 110 s. */
    private fun mix(outSilent: Long, id: String = "p1", out: String = "a", into: String = "b") =
        EnginePlayer.MixTimeline(id, 1, out, into, 100 * sec, 110 * sec, outSilent * sec, (outSilent + 2) * sec,
            takeoverInSource = 10 * sec, barMs = 2_000, safetyNet = false, running = true)

    private fun tick(mix: EnginePlayer.MixTimeline?, heardMs: Long) {
        nowMs = heardMs
        visuals.publish(player, AutomixScreen.derive(mix, heardMs * 48))
    }

    private fun playTo(mix: EnginePlayer.MixTimeline, untilMs: Long) {
        for (ms in 99_000L until untilMs step 30L) tick(mix, ms)
    }

    private fun assertHeldOnB() {
        assertEquals(AutoMixVisualPhase.MIXING, feed.phase)
        assertTrue("progress ${feed.artworkProgress}", feed.artworkProgress > 0.999f && feed.artworkProgress < 1f)
        assertTrue(visuals.holdsLanding)
    }

    @Test fun aLongBlendStaysOnBUntilTheScreenShowsIt() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_000L)
        assertTrue(feed.artworkProgress < 1f)
        tick(mix, 110_005L) // Landed, a poll before the player names B.
        assertHeldOnB()
        current = 1
        for (ms in 110_030L..110_210L step 30L) { tick(mix, ms); assertHeldOnB() }
        ShownTrack.report("b", 110_220L)
        tick(mix, 110_240L)
        assertHeldOnB()
        tick(mix, 110_330L)
        assertEquals(AutoMixVisualPhase.COMPLETED, feed.phase)
        assertTrue("the glow runs until A is gone", glowing)
        tick(null, 118_010L)
        assertFalse(glowing)
        assertEquals(AutoMixVisualPhase.COMPLETED, feed.phase)
    }

    @Test fun aCutLandsTooAndItsGlowEndsAtOnce() {
        val mix = mix(outSilent = 110)
        playTo(mix, 110_000L)
        current = 1
        tick(null, 110_010L)
        assertHeldOnB()
        assertFalse(glowing)
        ShownTrack.report("b", 110_200L)
        tick(null, 110_310L)
        assertEquals(AutoMixVisualPhase.COMPLETED, feed.phase)
    }

    @Test fun theHandoverDuringTheHoldKeepsItAndTheNextMixArmsAfterwards() {
        val mix = mix(outSilent = 111)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_040L)
        val next = mix(outSilent = 300, id = "p2", out = "b", into = "c").copy(firstIn = 290 * sec, takeover = 295 * sec)
        tick(next, 110_070L)
        assertHeldOnB()
        assertFalse(glowing)
        val firstGeneration = feed.generation
        val b = feed.incoming.identity
        ShownTrack.report("b", 110_100L)
        tick(next, 110_210L)
        assertEquals(AutoMixVisualPhase.ARMED, feed.phase)
        assertEquals("c", feed.incoming.identity.mediaId)
        assertTrue("the final A->B sample may be conflated", feed.followsArtwork(firstGeneration, b))
    }

    @Test fun newArmCannotCarryCancelledArtworkOrTheWrongOccurrence() {
        fun track(id: String, index: Int, occurrence: Int = 0) =
            AutoMixVisualTrack(QueueEntryIdentity(id, null, occurrence), index, null)
        val a = track("a", 0)
        val b = track("b", 1)
        val c = track("c", 2)
        fun settle(cancel: Boolean, nextOutgoing: AutoMixVisualTrack) {
            val generation = AutoMixVisualFeed.arm(a, b)
            AutoMixVisualFeed.start(generation, 0.0)
            AutoMixVisualFeed.swap(generation, 0.0, 5.0)
            if (cancel) AutoMixVisualFeed.cancel(generation) else AutoMixVisualFeed.complete(generation)
            AutoMixVisualFeed.arm(nextOutgoing, c)
            assertEquals(null, feed.previousArtworkGeneration)
        }
        settle(cancel = true, nextOutgoing = b)
        settle(cancel = false, nextOutgoing = track("b", 1, occurrence = 1))
    }

    @Test fun goingBackToTheOldTrackDuringTheHoldCancels() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_040L)
        current = 0
        tick(null, 110_070L)
        assertEquals(AutoMixVisualPhase.CANCELLED, feed.phase)
        assertFalse(glowing)
    }

    @Test fun skippingOnDuringTheHoldCompletesOnceTheScreenMoved() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_040L)
        current = 2
        tick(null, 110_070L)
        assertHeldOnB()
        ShownTrack.report("c", 110_100L)
        tick(null, 110_210L)
        assertEquals(AutoMixVisualPhase.COMPLETED, feed.phase)
    }

    @Test fun aScrubDuringTheHoldLetsGo() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_040L)
        AutoMixVisualFeed.cancel()
        tick(null, 110_070L)
        assertFalse(visuals.holdsLanding)
        assertFalse(glowing)
        assertEquals(AutoMixVisualPhase.CANCELLED, feed.phase)
    }

    @Test fun aMixGivenUpBeforeTheTakeoverIsCancelled() {
        playTo(mix(outSilent = 118), 109_000L)
        tick(null, 109_030L)
        assertEquals(AutoMixVisualPhase.CANCELLED, feed.phase)
        assertFalse(glowing)
    }

    @Test fun aSkipBeforeTheDissolveOpensIsCancelledAsBefore() {
        playTo(mix(outSilent = 118), 102_000L)
        current = 1
        tick(null, 102_010L)
        assertEquals(AutoMixVisualPhase.CANCELLED, feed.phase)
    }

    @Test fun releaseResetsFlagsRaisedWithoutThisInstancePublishing() {
        // CrossfadeController.release routes here now: flags a legacy writer raised must still
        // reset even though this visuals instance never published (mixing == false).
        AppSettings.mixVisual.value = MixVisualState(inProgress = true, blend = MixBlend(beatMs = 500f, beatAnchorNanos = 0L, playing = true))
        visuals.release()
        assertFalse(glowing)
        assertEquals(null, AppSettings.smartMixBlend.value)
    }

    @Test fun releaseDropsALandedHold() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_040L)
        assertHeldOnB()
        visuals.release()
        assertFalse(visuals.holdsLanding)
        assertFalse(glowing)
        assertEquals(null, AppSettings.smartMixBlend.value)
    }

    @Test fun theHandbackToExoPlayerKeepsTheHold() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_040L)
        nowMs = 110_100L
        visuals.clear { "b" }
        assertHeldOnB()
        assertFalse(glowing)
        ShownTrack.report("b", 110_200L)
        nowMs = 110_350L
        visuals.clear { "b" }
        assertEquals(AutoMixVisualPhase.COMPLETED, feed.phase)
        visuals.clear { error("nothing shown, nothing to ask") }
    }

    @Test fun withoutAScreenTheHoldEndsByItself() {
        val mix = mix(outSilent = 118)
        playTo(mix, 110_030L)
        current = 1
        tick(mix, 110_900L)
        assertHeldOnB()
        tick(mix, 111_600L)
        assertEquals(AutoMixVisualPhase.COMPLETED, feed.phase)
    }

    @Test fun replayingTheSamePlanStartsAFreshDissolve() {
        val first = mix(outSilent = 118)
        playTo(first, 109_990L)
        val old = feed.generation
        assertTrue(feed.artworkProgress > 0.5f)
        tick(first.copy(generation = 2), 101_000L)
        assertTrue(feed.generation != old)
        assertEquals(0f, feed.artworkProgress, 0f)
        AutoMixVisualFeed.cancel(old)
        assertEquals(AutoMixVisualPhase.MIXING, feed.phase)
    }

    @Test fun rewindWithinOverlapRestartsProgressEvenWhenThePlanSurvives() {
        val first = mix(outSilent = 118)
        playTo(first, 109_990L)
        assertTrue(feed.artworkProgress > 0.5f)
        tick(first.copy(firstIn = 109 * sec, takeover = 119 * sec, outSilent = 125 * sec), 110_000L)
        assertEquals(0f, feed.artworkProgress, 0f)
        assertTrue(glowing)
    }

    @Test fun aDelayedScreenNeverExposesABetweenTwoFramesOfB() {
        for (period in listOf(16L, 33L, 80L)) {
            for (delay in listOf(0L, 65L, 200L, 500L, 1_200L)) {
                val mix = mix(outSilent = 118)
                current = 0
                ShownTrack.report("a", 99_000L)
                for (ms in 99_000L..111_460L step period) {
                    if (ms >= 110_000L) current = 1
                    if (ms >= 110_000L + delay) ShownTrack.report("b", ms)
                    tick(mix, ms)
                    if (current == 1 && ShownTrack.mediaId == "a") assertHeldOnB()
                }
                assertEquals("period=$period delay=$delay", AutoMixVisualPhase.COMPLETED, feed.phase)
                tick(null, 118_001L)
                assertFalse(glowing)
            }
        }
    }
}
