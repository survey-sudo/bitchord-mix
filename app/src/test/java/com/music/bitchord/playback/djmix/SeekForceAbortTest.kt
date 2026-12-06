package com.music.bitchord.playback.djmix

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.smart.FilterTransitionVariant
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * P1 #2 (classic part): a seek during FADING must force-abort through the bail
 * path (survivor-only reopen once the spare quiets) instead of freezing with
 * the survivor parked filtered. A non-forced bail() while FADING is frozen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeekForceAbortTest {

    @Test
    fun classicSeekDuringFadingForceAbortsToBailing() = withRig { r ->
        r.arm(spec())
        // Quiet spare: the old code called bail() (frozen) here; the fix must bail.
        r.out.volume = 0f
        r.inn.volume = 0f
        val prep = r.prepCoordinator()
        val item = r.out.items[0]
        fun positionInfo(position: Long) = Player.PositionInfo(
            "landing-A", 0, item, "landing-A", 0, position, position, -1, -1,
        )
        r.out.position = 50_000L
        prep.listener.onPositionDiscontinuity(
            positionInfo(50_000L), positionInfo(20_000L), Player.DISCONTINUITY_REASON_SEEK,
        )
        assertEquals("BAILING", r.phase)
        assertTrue("survivor recovery must be pending", r.get("survivorRecoveryPending") as Boolean)
    }

    @Test
    fun nonForcedBailStaysFrozenWhileForcedBailProceeds() = withRig { r ->
        r.arm(spec())
        val handler = r.helper("bailFallbackHandler") as BailFallbackHandler
        handler.bail(force = false)
        assertEquals("frozen non-forced bail", "FADING", r.phase)
        handler.bail(force = true)
        assertEquals("forced bail proceeds", "BAILING", r.phase)
    }

    private fun spec() = RideSpec(
        style = TransitionStyle.DJ_FILTER, filterVariant = FilterTransitionVariant.SWEEP,
        filterSweep = 1.0, advanced = true, beats = 8.0, beatSecondsF = 0.5f,
    )

    private class Rig : AutoCloseable {
        val out = Deck(0, 109_000L).apply { position = 108_000L }
        val inn = Deck(1, 180_000L)
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        private var swapped = false
        var now = 10_000L
        val controller = CrossfadeController(scope, { if (swapped) inn.player else out.player },
            { if (swapped) out.player else inn.player }, { _, _ -> swapped = true },
            analysisFor = { TrackAnalysis(status = TrackAnalysis.STATUS_READY, quality = TrackAnalysis.QUALITY_FULL,
                trackId = it.mediaId, bpm = 120.0, beatInterval = 0.5, beatConfidence = 0.9, duration = 180.0,
                vocalProbability = 0.0, key = "C major", keyConfidence = 0.9) },
            nowMs = { now })
        val phase get() = get("phase").toString()
        fun get(name: String): Any? = CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)
        fun helper(name: String): Any? = (get("${name}\$delegate") as Lazy<*>).value
        fun prepCoordinator(): PrepCoordinator = helper("prepCoordinator") as PrepCoordinator
        fun arm(spec: RideSpec) {
            val driver = helper("fadeExecutionDriver") as FadeExecutionDriver
            require(driver.begin(4_000L, 112_000L, true, renderStyle = spec))
            driver.driveArming()
            assertEquals("FADING", phase)
        }
        override fun close() { scope.cancel() }
    }

    private class Deck(var index: Int, val duration: Long) {
        val items = mutableListOf(MediaItem.Builder().setMediaId("landing-A").build(), MediaItem.Builder().setMediaId("landing-B").build())
        var state = Player.STATE_READY
        var position = 0L
        var volume = 1f
        var playWhenReady = true
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "getCurrentMediaItem" -> items.getOrNull(index)
                "getCurrentMediaItemIndex", "getCurrentPeriodIndex" -> index
                "getNextMediaItemIndex" -> (index + 1).takeIf { it in items.indices } ?: -1
                "hasNextMediaItem" -> index + 1 in items.indices
                "getMediaItemCount" -> items.size
                "getMediaItemAt" -> items[args!![0] as Int]
                "getCurrentTimeline" -> Timeline.EMPTY
                "getCurrentPosition", "getContentPosition" -> position
                "getDuration" -> duration
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playWhenReady
                "isPlaying" -> false
                "setPlayWhenReady" -> { playWhenReady = args!![0] as Boolean; null }
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; null }
                "getPlaybackParameters" -> androidx.media3.common.PlaybackParameters.DEFAULT
                "setMediaItems" -> {
                    @Suppress("UNCHECKED_CAST") val queue = args!![0] as List<MediaItem>
                    items.clear(); items.addAll(queue); index = args[1] as Int; position = args[2] as Long; null
                }
                "prepare" -> { state = Player.STATE_READY; null }
                "stop" -> { state = Player.STATE_IDLE; null }
                "clearMediaItems" -> { items.clear(); index = -1; null }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private fun withRig(test: (Rig) -> Unit) {
        val restore = listOf(preserve(AppSettings.smartFadeEnabled), preserve(AppSettings.playbackSpeed),
            preserve(AppSettings.crossfadeSeconds), preserve(AppSettings.automixDjLevel),
            preserve(AppSettings.smartTransitionWindow), preserve(AppSettings.smartMixInProgress),
            preserve(AppSettings.smartMixBlend), preserve(AppSettings.smartMixView), preserve(AppSettings.smartMixProgress),
            preserve(AppSettings.smartMixPreview),
            preserve(AppSettings.automixStatus), preserve(AppSettings.automixDetail))
        Dispatchers.setMain(StandardTestDispatcher())
        try {
            AppSettings.smartFadeEnabled.value = true
            AppSettings.playbackSpeed.value = 1f
            AppSettings.crossfadeSeconds.value = 4
            Rig().use(test)
        } finally {
            restore.forEach { it() }
            Dispatchers.resetMain()
        }
    }

    private fun <T> preserve(flow: MutableStateFlow<T>): () -> Unit {
        val saved = flow.value
        return { flow.value = saved }
    }
}
