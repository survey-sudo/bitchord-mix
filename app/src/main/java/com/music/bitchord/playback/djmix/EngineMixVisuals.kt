package com.music.bitchord.playback.djmix

import androidx.annotation.MainThread
import androidx.media3.common.C
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualTrack
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.queueEntryId
import kotlin.math.abs

/**
 * What the player draws while the continuous engine mixes: "Mixing", the seek bar's
 * beat glow ([AppSettings.smartMixBlend]) and the cover dissolve ([AutoMixVisualFeed]).
 *
 * The engine has played every AutoMix by default since vc140, but only the legacy
 * two-player path ever published these, and [VisualFeedPublisher] returns early while
 * the engine plays. So under the engine the mix ran with the player still showing A
 * as if nothing were happening, until the engine's handover at the end of the overlap
 * switched the title to B with no cover transition and no glow. This reads the
 * engine's frozen plan and its position once per tick and publishes the same feeds on
 * the mix's own clock: mix second 0 is A's frozen exit, the cover swaps on the plan's
 * swap downbeat (the middle of the overlap when that is not inside it), and the mix
 * ends at the overlap's end on B's timeline.
 *
 * It shows a mix only once the native engine holds it (an armed or running plan, or the safety-net
 * fade), never a plan that was chosen but failed to arm: that showed the glow over A playing out.
 * When it arms the cover feed it also asks for B's artwork ([prefetchIncoming]); the dissolve draws
 * nothing without the prepared incoming cover.
 *
 * Presentation only: it reads the engine, never drives it.
 */
@MainThread
internal class EngineMixVisuals(private val prefetchIncoming: (androidx.media3.common.MediaItem) -> Unit = {}) {
    /** The mix being shown, from a frozen plan or the engine's safety-net fade, on A's and B's own clocks. */
    private data class Window(val id: String, val outTrackId: String, val inTrackId: String, val exitMs: Long,
        val entryMs: Long, val startMs: Long, val endMs: Long, val handoverTrackMs: Long,
        val swapMs: Long, val barMs: Long)

    private fun EnginePlayer.MixClock.window(): Window {
        val p = plan
        val endMs = maxOf(p.overlapDurationMs, handoverMs).coerceAtLeast(1_000L)
        val swapOffset = (p.swapDownbeatMs - p.frozenExitMs).coerceAtLeast(0L)
        val firstAudibleMs = ((p.recipeParams["firstAudibleInMixSec"] ?: 0.0) * 1000.0).toLong()
        val startMs = firstAudibleMs.coerceIn(0L, swapOffset.coerceAtMost(endMs))
        return Window(p.planId, p.outTrackId, p.inTrackId, p.frozenExitMs, p.frozenEntryMs,
            startMs, endMs, handoverTrackMs, p.swapDownbeatMs, p.barDurationMs)
    }

    private fun EnginePlayer.FallbackMix.window(): Window {
        val endMs = lengthMs.coerceAtLeast(1_000L)
        return Window("fallback-$generation-$exitMs", outId, inId, exitMs, entryMs,
            0L, endMs, entryMs + endMs, exitMs + endMs / 2, barMs)
    }

    private var plan: Window? = null
    private var generation: Long? = null
    /** The last plan whose visual finished normally, so a late handover cannot re-arm it every tick. */
    private var endedPlanId: String? = null
    private var mixing = false
    private var swapped = false
    private var blend: MixBlend? = null

    fun publish(engine: EnginePlayer) {
        if (!AppSettings.smartFadeEnabled.value) {
            end(cancel = true, markEnded = false)
            return
        }
        val currentId = engine.currentMediaItem?.mediaId
        val upcoming = engine.upcomingMixClock?.window() ?: engine.fallbackMix?.window()
        if (upcoming != null && upcoming.outTrackId == currentId &&
            upcoming.id != plan?.id && upcoming.id != endedPlanId
        ) {
            // A new (or re-planned) mix for the playing track replaces whatever was armed.
            end(cancel = true, markEnded = false)
            arm(engine, upcoming)
        }
        val p = plan ?: return
        if (upcoming == null) {
            // Handover just flipped to B: complete and promote B's cover. If the plan was dropped
            // while still on A (e.g. a seek past it), cancel without blocking a later re-arm.
            if (currentId == p.inTrackId && mixing) end(cancel = false)
            else end(cancel = true, markEnded = false)
            return
        }
        val startSec = p.startMs / 1000.0
        val endSec = p.endMs.coerceAtLeast(1_000L) / 1000.0
        val position = engine.currentPosition
        val mixSec = when (currentId) {
            p.outTrackId -> (position - p.exitMs) / 1000.0
            p.inTrackId -> (p.endMs + (position - p.handoverTrackMs)) / 1000.0
            else -> {
                // Skipped, seeked to another track or the queue changed under the pair.
                end(cancel = true, markEnded = false)
                return
            }
        }
        when {
            mixSec < startSec -> if (mixing) end(cancel = true, markEnded = false) // seeked back before B enters
            mixSec >= endSec -> end(cancel = !mixing, markEnded = true)
            else -> {
                if (!mixing) {
                    mixing = true
                    AutoMixVisualFeed.start(generation, audioSeconds = mixSec)
                    AppSettings.smartMixInProgress.value = true
                }
                if (!swapped && mixSec >= swapSeconds(p, startSec, endSec)) {
                    swapped = true
                    AutoMixVisualFeed.swap(generation, mixSec, endSec)
                }
                AutoMixVisualFeed.advance(generation, mixSec, endSec)
                publishBlend(p, mixSec - startSec, engine.isPlaying)
            }
        }
    }

    /** The engine handed back to ExoPlayer or AutoMix stopped: let go of everything this published. */
    fun clear() = end(cancel = true, markEnded = false)

    private fun arm(engine: EnginePlayer, p: Window) {
        val from = trackAt(engine, engine.currentMediaItemIndex) ?: return
        val nextIndex = engine.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: return
        val to = trackAt(engine, nextIndex)?.takeIf { it.identity.mediaId == p.inTrackId } ?: return
        plan = p
        generation = AutoMixVisualFeed.arm(from, to)
        // The feed is ARMED now, which is what the artwork prefetch waits for.
        prefetchIncoming(engine.getMediaItemAt(nextIndex))
    }

    /** True while a mix is on screen or about to start: the tick should run at fade rate, not idle rate. */
    fun wantsFastTick(engine: EnginePlayer): Boolean {
        val p = plan ?: return false
        if (mixing) return true
        return engine.currentMediaItem?.mediaId == p.outTrackId &&
            (p.exitMs + p.startMs - engine.currentPosition) in 0..1_500
    }

    private fun end(cancel: Boolean, markEnded: Boolean = true) {
        val p = plan
        if (p == null && !mixing) return
        if (cancel) AutoMixVisualFeed.cancel(generation) else AutoMixVisualFeed.complete(generation)
        if (mixing) {
            AppSettings.smartMixInProgress.value = false
            AppSettings.smartMixBlend.value = null
        }
        if (markEnded) endedPlanId = p?.id
        plan = null
        generation = null
        mixing = false
        swapped = false
        blend = null
    }

    /** The beat the glow pulses on: the plan's bar, four beats to it, counted from B's audible entry. */
    private fun publishBlend(p: Window, mixSec: Double, playing: Boolean) {
        val beatMs = (p.barMs / 4.0).toFloat().takeIf { it > 0f } ?: 0f
        val anchor = System.nanoTime() - (mixSec * 1e9).toLong()
        val last = blend
        val drifted = last == null || last.playing != playing || last.beatMs != beatMs ||
            abs(last.beatAnchorNanos - anchor) > DRIFT_NANOS
        if (!drifted) return
        val next = MixBlend(beatMs = beatMs, beatAnchorNanos = anchor, playing = playing)
        blend = next
        AppSettings.smartMixBlend.value = next
    }

    private fun swapSeconds(p: Window, startSec: Double, endSec: Double): Double {
        val swap = (p.swapMs - p.exitMs) / 1000.0
        return if (swap > startSec && swap < endSec) swap else (startSec + endSec) / 2.0
    }

    private fun trackAt(engine: EnginePlayer, index: Int): AutoMixVisualTrack? {
        if (index !in 0 until engine.mediaItemCount) return null
        val item = engine.getMediaItemAt(index)
        val entryId = item.queueEntryId
        val ordinal = (0 until index).count {
            val prior = engine.getMediaItemAt(it)
            prior.mediaId == item.mediaId && prior.queueEntryId == entryId
        }
        return AutoMixVisualTrack(
            QueueEntryIdentity(item.mediaId, entryId, ordinal),
            index,
            item.mediaMetadata.artworkUri?.toString(),
        )
    }

    private companion object {
        /** A tick's own jitter; a real seek or stall moves the anchor much further. */
        const val DRIFT_NANOS = 40_000_000L
    }
}
