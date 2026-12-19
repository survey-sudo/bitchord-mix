package com.music.bitchord.playback.djmix

import androidx.annotation.MainThread
import androidx.media3.common.C
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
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
 * Presentation only: it reads the engine, never drives it.
 */
@MainThread
internal class EngineMixVisuals {
    private var plan: TransitionPlanV1? = null
    private var generation: Long? = null
    /** The last plan whose visual ended, so a late handover cannot re-arm it every tick. */
    private var endedPlanId: String? = null
    private var mixing = false
    private var swapped = false
    private var blend: MixBlend? = null

    fun publish(engine: EnginePlayer) {
        if (!AppSettings.smartFadeEnabled.value) {
            end(cancel = true)
            return
        }
        val currentId = engine.currentMediaItem?.mediaId
        val upcoming = engine.upcomingMix
        if (upcoming != null && upcoming.outTrackId == currentId &&
            upcoming.planId != plan?.planId && upcoming.planId != endedPlanId
        ) {
            // A new (or re-planned) mix for the playing track replaces whatever was armed.
            end(cancel = true)
            arm(engine, upcoming)
        }
        val p = plan ?: return
        val overlapSec = p.overlapDurationMs.coerceAtLeast(1_000L) / 1000.0
        val position = engine.currentPosition
        val mixSec = when (currentId) {
            p.outTrackId -> (position - p.frozenExitMs) / 1000.0
            p.inTrackId -> (position - p.frozenEntryMs) / 1000.0
            else -> {
                // Skipped, seeked to another track or the queue changed under the pair.
                end(cancel = true)
                return
            }
        }
        when {
            mixSec < 0.0 -> if (mixing) end(cancel = true) // seeked back before the mix
            mixSec >= overlapSec -> end(cancel = !mixing)
            else -> {
                if (!mixing) {
                    mixing = true
                    AutoMixVisualFeed.start(generation, audioSeconds = mixSec)
                    AppSettings.smartMixInProgress.value = true
                }
                if (!swapped && mixSec >= swapSeconds(p, overlapSec)) {
                    swapped = true
                    AutoMixVisualFeed.swap(generation, mixSec, overlapSec)
                }
                AutoMixVisualFeed.advance(generation, mixSec, overlapSec)
                publishBlend(p, mixSec, engine.isPlaying)
            }
        }
    }

    /** The engine handed back to ExoPlayer or AutoMix stopped: let go of everything this published. */
    fun clear() = end(cancel = true)

    private fun arm(engine: EnginePlayer, p: TransitionPlanV1) {
        val from = trackAt(engine, engine.currentMediaItemIndex) ?: return
        val to = engine.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }
            ?.let { trackAt(engine, it) }
            ?.takeIf { it.identity.mediaId == p.inTrackId } ?: return
        plan = p
        generation = AutoMixVisualFeed.arm(from, to)
    }

    private fun end(cancel: Boolean) {
        val p = plan
        if (p == null && !mixing) return
        if (cancel) AutoMixVisualFeed.cancel(generation) else AutoMixVisualFeed.complete(generation)
        if (mixing) {
            AppSettings.smartMixInProgress.value = false
            AppSettings.smartMixBlend.value = null
        }
        endedPlanId = p?.planId
        plan = null
        generation = null
        mixing = false
        swapped = false
        blend = null
    }

    /** The beat the glow pulses on: the plan's bar, four beats to it, counted from the mix's start. */
    private fun publishBlend(p: TransitionPlanV1, mixSec: Double, playing: Boolean) {
        val beatMs = (p.barDurationMs / 4.0).toFloat().takeIf { it > 0f } ?: 0f
        val anchor = System.nanoTime() - (mixSec * 1e9).toLong()
        val last = blend
        val drifted = last == null || last.playing != playing || last.beatMs != beatMs ||
            abs(last.beatAnchorNanos - anchor) > DRIFT_NANOS
        if (!drifted) return
        val next = MixBlend(beatMs = beatMs, beatAnchorNanos = anchor, playing = playing)
        blend = next
        AppSettings.smartMixBlend.value = next
    }

    private fun swapSeconds(p: TransitionPlanV1, overlapSec: Double): Double {
        val swap = (p.swapDownbeatMs - p.frozenExitMs) / 1000.0
        return if (swap > 0.0 && swap < overlapSec) swap else overlapSec / 2.0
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
