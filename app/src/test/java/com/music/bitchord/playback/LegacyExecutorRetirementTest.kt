package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.data.settings.MixDeck
import com.music.bitchord.data.settings.MixTransitionView
import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.data.settings.TransitionWindow
import com.music.bitchord.playback.djmix.EngineMixVisuals
import com.music.bitchord.playback.djmix.MixExecutor
import com.music.bitchord.playback.djmix.MixLanding
import com.music.bitchord.playback.djmix.MixStatusDescriber
import com.music.bitchord.playback.djmix.MixStatusHost
import com.music.bitchord.playback.djmix.TickEngine
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W3 Stage 6 / C7: production Android retires the legacy ExoPlayer mixing executor. With
 * `legacyMixingRetired = true` ExoPlayer is plain playback: the tick never plans or marks, the hard
 * watchdog never fires an emergency crossfade, and the status line never describes stale legacy state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LegacyExecutorRetirementTest {
    private val savedSmartFade = AppSettings.smartFadeEnabled.value
    private val savedWindow = AppSettings.smartTransitionWindow.value
    private val savedInProgress = AppSettings.smartMixInProgress.value
    private val savedBlend = AppSettings.smartMixBlend.value
    private val savedView = AppSettings.smartMixView.value
    private val savedPreview = AppSettings.smartMixPreview.value

    @Before fun enableAutomix() {
        AppSettings.smartFadeEnabled.value = true
    }

    @After fun restoreSettings() {
        AppSettings.smartFadeEnabled.value = savedSmartFade
        AppSettings.smartTransitionWindow.value = savedWindow
        AppSettings.smartMixInProgress.value = savedInProgress
        AppSettings.smartMixBlend.value = savedBlend
        AppSettings.smartMixView.value = savedView
        AppSettings.smartMixPreview.value = savedPreview
    }

    /** A plain ExoPlayer double that records which getters/setters the code under test touched. */
    private class Deck {
        val item: MediaItem = MediaItem.Builder().setMediaId("A").build()
        val next: MediaItem = MediaItem.Builder().setMediaId("B").build()
        val reads = mutableListOf<String>()
        val mutations = mutableListOf<String>()
        val player: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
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
                    java.lang.Integer.TYPE -> C.INDEX_UNSET
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private class Rig(retired: Boolean) {
        val deck = Deck()
        var activeCalls = 0
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val controller = CrossfadeController(
            scope = scope,
            active = { activeCalls++; deck.player },
            standby = { deck.player },
            onHandoff = { _, _ -> throw AssertionError("legacy retirement must not hand off players") },
            analysisFor = { item -> TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = item.mediaId) },
            legacyMixingRetired = retired,
        )

        fun field(name: String): Any? =
            CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)

        fun setField(name: String, value: Any?) =
            CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)

        fun helper(name: String): Any? = (field("${name}\$delegate") as Lazy<*>).value

        val tick get() = helper("tickEngine") as TickEngine

        /** The tick engine's engine-visuals instance, so a landed dissolve can be staged. */
        fun visuals(): EngineMixVisuals {
            val f = TickEngine::class.java.getDeclaredField("engineMixVisuals\$delegate").apply { isAccessible = true }
            return (f.get(tick) as Lazy<*>).value as EngineMixVisuals
        }

        fun checkHardWatchdog() {
            CrossfadeController::class.java.getDeclaredMethod("checkHardWatchdog")
                .apply { isAccessible = true }.invoke(controller)
        }
    }

    private fun stageStaleLegacyVisuals() {
        AppSettings.smartTransitionWindow.value = TransitionWindow(0.9f, 1f)
        AppSettings.smartMixInProgress.value = true
        AppSettings.smartMixBlend.value = MixBlend(beatMs = 500f, beatAnchorNanos = 1L, playing = true)
        AppSettings.smartMixView.value = staleView()
        AppSettings.smartMixPreview.value = staleView()
    }

    private fun staleView() = MixTransitionView(
        outgoing = MixDeck("A", "a", null, 120.0, "", durationMs = 180_000L, waveStart = 0.0, waveEnd = 8.0),
        incoming = MixDeck("B", "b", null, 120.0, "", durationMs = 180_000L, waveStart = 0.0, waveEnd = 8.0),
        outStart = 0.0, outEnd = 8.0, inStart = 0.0, inEnd = 8.0,
        beats = 0, beatMarks = FloatArray(0), fadeOut = FloatArray(0), fadeIn = FloatArray(0),
    )

    @Test
    fun retiredTickClearsLegacyVisualsAndNeverPlansOrMarks() {
        val rig = Rig(retired = true)
        stageStaleLegacyVisuals()

        rig.tick.considerAutoTransition()

        assertNull(AppSettings.smartTransitionWindow.value)
        assertFalse(AppSettings.smartMixInProgress.value)
        assertNull(AppSettings.smartMixBlend.value)
        assertNull(AppSettings.smartMixView.value)
        assertNull(AppSettings.smartMixPreview.value)
        // planAutoTransition and refreshMarkerWhilePaused both start from the player's playing state.
        assertTrue("legacy planners touched ExoPlayer: ${rig.deck.reads}", rig.deck.reads.isEmpty())
        assertFalse("no hold may be acquired", rig.field("holdWanted") as Boolean)
        assertNull(rig.field("heldAtEnd"))
        assertTrue("no hold side effects: ${rig.deck.mutations}", rig.deck.mutations.isEmpty())
    }

    @Test
    fun legacyTickStillPlansWhenNotRetired() {
        // Control: the default (false) keeps the legacy driver, so the same tick does read the player.
        val rig = Rig(retired = false)
        runCatching { rig.tick.considerAutoTransition() }
        assertTrue("legacy path must still consult isPlaying", rig.deck.reads.isNotEmpty())
    }

    @Test
    fun retiredTickReleasesAnExistingLegacyHold() {
        val rig = Rig(retired = true)
        rig.setField("heldAtEnd", rig.deck.player)
        rig.setField("holdWanted", true)

        rig.tick.considerAutoTransition()

        assertFalse(rig.field("holdWanted") as Boolean)
        assertNull(rig.field("heldAtEnd"))
        assertTrue(rig.deck.mutations.contains("setPauseAtEndOfMediaItems(false)"))
        assertTrue("never re-plans while releasing: ${rig.deck.reads}", rig.deck.reads.isEmpty())
    }

    @Test
    fun retiredTickDoesNotClobberALandedCoverDissolve() {
        val rig = Rig(retired = true)
        stageStaleLegacyVisuals()
        // The engine's dissolve has landed on B and is waiting for the screen to name it.
        val landing = MixLanding("A", "B", 0L)
        EngineMixVisuals::class.java.getDeclaredField("landing").apply { isAccessible = true }
            .set(rig.visuals(), landing)
        assertTrue(rig.visuals().holdsLanding)
        val blend = AppSettings.smartMixBlend.value

        rig.tick.considerAutoTransition()

        assertTrue("landed dissolve keeps the in-progress flag", AppSettings.smartMixInProgress.value)
        assertEquals("landed dissolve keeps its blend", blend, AppSettings.smartMixBlend.value)
        assertNotNull(AppSettings.smartMixBlend.value)
        // The legacy window/preview/view are always cleared: they are ExoPlayer's, never the engine's.
        assertNull(AppSettings.smartTransitionWindow.value)
        assertNull(AppSettings.smartMixView.value)
        assertNull(AppSettings.smartMixPreview.value)
        assertTrue(rig.visuals().holdsLanding)
        assertTrue(rig.deck.reads.isEmpty())
    }

    @Test
    fun retiredHardWatchdogReturnsBeforeTouchingPlayback() {
        val rig = Rig(retired = true)

        rig.checkHardWatchdog()

        assertEquals("watchdog must not even read the active player", 0, rig.activeCalls)
        assertTrue(rig.deck.reads.isEmpty())
        assertTrue("no emergency crossfade: ${rig.deck.mutations}", rig.deck.mutations.isEmpty())
        assertEquals("IDLE", rig.field("phase").toString())
    }

    @Test
    fun legacyHardWatchdogStillRunsWhenNotRetired() {
        val rig = Rig(retired = false)
        runCatching { rig.checkHardWatchdog() }
        assertTrue("legacy watchdog must still consult the active player", rig.activeCalls > 0)
    }

    @Test
    fun retiredDescriberReportsPlainPlaybackAndIgnoresLegacyState() {
        com.music.bitchord.playback.MixDebug.reset()
        val deck = Deck()
        // Every legacy-state accessor throws: the retired path must never read any of them, whatever
        // READY/ARMED executor state or live loop session they would have exposed.
        val host = object : MixStatusHost {
            override val legacyMixingRetired: Boolean = true
            override fun active(): ExoPlayer = deck.player
            override val outgoing: ExoPlayer? = deck.player
            override val incoming: ExoPlayer? = null
            override val tailTarget: ExoPlayer? = null
            override val handedOff: Boolean = false
            override val blendArmLeadMs: Long = 30_000L
            override val mixExecutor: MixExecutor get() = throw AssertionError("legacy mixExecutor read")
            override val loopSession: LoopMixSession? get() = throw AssertionError("legacy loopSession read")
            override val classicFallbackReason: String get() = throw AssertionError("legacy classic reason read")
            override val lastSmartPlan: TransitionPlan? get() = throw AssertionError("legacy plan read")
            override val lastSmartPlanStartMs: Long get() = throw AssertionError("legacy plan start read")
            override fun isNativeRendererAvailable(player: ExoPlayer): Boolean = false
            override fun analysisFor(item: MediaItem): TrackAnalysis =
                TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = item.mediaId, bpm = 120.0)
            override fun stateOf(item: MediaItem, analysis: TrackAnalysis): TrackAnalysisState = TrackAnalysisState.ANALYSED
            override val filters: TransitionFilters = noFilters()
            override val tracks: TransitionFilters = noFilters()
        }

        val status = MixStatusDescriber(host).describeAutomix(deck.player, deck.item)

        assertEquals("idle", status.state)
        assertEquals("Plain playback", status.headline)
        assertEquals("plain", status.style)
        assertEquals(0f, status.progress, 0f)
        assertEquals(100f, status.tempoPct, 0.01f)
    }

    private fun noFilters(): TransitionFilters = Proxy.newProxyInstance(
        TransitionFilters::class.java.classLoader, arrayOf(TransitionFilters::class.java),
    ) { _, method, _ ->
        when (method.returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }
    } as TransitionFilters
}
