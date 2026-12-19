package com.music.bitchord.playback.djmix

import androidx.annotation.MainThread
import androidx.media3.common.C
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.playback.AutoMixArtworkTuning
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualPhase
import com.music.bitchord.playback.AutoMixVisualTrack
import com.music.bitchord.playback.engine.AutomixScreenState
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.queueEntryId
import kotlin.math.abs

/**
 * What the player draws while the continuous engine mixes: "Mixing", the seek bar's
 * beat glow ([AppSettings.smartMixBlend]) and the cover dissolve ([AutoMixVisualFeed]).
 *
 * It reads one thing, [EnginePlayer.automixScreen], fresh on every tick, and holds no mix maths
 * of its own: the glow runs from B's first sound until A is gone, the dissolve lands at the
 * takeover, where [EnginePlayer] names B as the current item. A seek back before B re-arms from
 * the new moments; a scrub that cancelled the feed (see AndroidPlayerHost) re-arms on the next
 * tick, so the screen always follows the mix the engine is actually going to play.
 *
 * When it arms the cover feed it also asks for B's artwork ([prefetchIncoming]); the dissolve draws
 * nothing without the prepared incoming cover.
 *
 * Presentation only: it reads the engine, never drives it.
 */
@MainThread
internal class EngineMixVisuals(private val prefetchIncoming: (androidx.media3.common.MediaItem) -> Unit = {}) {
    private var shownId: String? = null
    private var generation: Long? = null
    private var mixing = false
    private var swapped = false
    private var landed = false
    private var blend: MixBlend? = null

    fun publish(engine: EnginePlayer) {
        if (!AppSettings.smartFadeEnabled.value) {
            end(cancel = true)
            return
        }
        // Someone else let go of the feed (a scrub cancels it): arm again from the live state.
        if (shownId != null && AutoMixVisualFeed.state.value?.let {
                it.generation != generation || it.phase == AutoMixVisualPhase.CANCELLED } != false
        ) forget()
        val screen = engine.automixScreen
        if (screen == null || screen.phase == AutomixScreenState.Phase.DONE) {
            // No mix, or A is gone: a dissolve that landed is complete, one that never did is cancelled.
            end(cancel = !landed)
            return
        }
        if (screen.mixId != shownId) {
            end(cancel = true)
            // Arm only for the mix of the playing track, before B has taken over.
            if (screen.phase == AutomixScreenState.Phase.LANDED ||
                engine.currentMediaItem?.mediaId != screen.outId || !arm(engine, screen)
            ) return
        }
        val sec = screen.mixSeconds
        if (screen.phase == AutomixScreenState.Phase.UPCOMING) {
            // Sought back before B enters: start this mix's visuals over from its new moments.
            if (mixing) end(cancel = true)
            return
        }
        if (!mixing) {
            mixing = true
            AutoMixVisualFeed.start(generation, audioSeconds = sec)
            AppSettings.smartMixInProgress.value = true
        }
        val takeoverSec = screen.takeoverSeconds
        if (!landed) {
            // The dissolve runs into the takeover: it starts early enough to finish there.
            val swapAt = (takeoverSec - AutoMixArtworkTuning.START_LAG_AFTER_SWAP -
                AutoMixArtworkTuning.WINDOW_SECONDS).coerceAtLeast(0.0)
            if (!swapped && sec >= swapAt) {
                swapped = true
                AutoMixVisualFeed.swap(generation, sec, takeoverSec)
            }
            AutoMixVisualFeed.advance(generation, sec, takeoverSec)
            if (screen.phase == AutomixScreenState.Phase.LANDED) {
                landed = true
                if (!swapped) AutoMixVisualFeed.swap(generation, sec, takeoverSec)
                swapped = true
                AutoMixVisualFeed.complete(generation)
            }
        }
        publishBlend(screen, sec, engine.isPlaying)
    }

    private fun arm(engine: EnginePlayer, screen: AutomixScreenState): Boolean {
        val from = trackAt(engine, engine.currentMediaItemIndex) ?: return false
        val nextIndex = engine.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: return false
        val to = trackAt(engine, nextIndex)?.takeIf { it.identity.mediaId == screen.inId } ?: return false
        shownId = screen.mixId
        landed = false
        generation = AutoMixVisualFeed.arm(from, to)
        // The feed is ARMED now, which is what the artwork prefetch waits for.
        prefetchIncoming(engine.getMediaItemAt(nextIndex))
        return true
    }

    /** True while a mix is on screen or about to start: the tick should run at fade rate, not idle rate. */
    fun wantsFastTick(engine: EnginePlayer): Boolean {
        val screen = engine.automixScreen ?: return false
        return when (screen.phase) {
            AutomixScreenState.Phase.UPCOMING -> screen.secondsToMix <= 1.5
            AutomixScreenState.Phase.MIXING, AutomixScreenState.Phase.LANDED -> true
            AutomixScreenState.Phase.DONE -> false
        }
    }

    /** The engine handed back to ExoPlayer or AutoMix stopped: let go of everything this published. */
    fun clear() = end(cancel = true)

    private fun end(cancel: Boolean) {
        if (shownId == null && !mixing) return
        if (cancel) AutoMixVisualFeed.cancel(generation) else if (!landed) AutoMixVisualFeed.complete(generation)
        forget()
    }

    /** Drops what this showed without touching the feed (someone else already let go of it). */
    private fun forget() {
        if (mixing) {
            AppSettings.smartMixInProgress.value = false
            AppSettings.smartMixBlend.value = null
        }
        shownId = null
        generation = null
        mixing = false
        swapped = false
        landed = false
        blend = null
    }

    /** The beat the glow pulses on: the pair's bar, four beats to it, counted from B's first sound. */
    private fun publishBlend(screen: AutomixScreenState, mixSec: Double, playing: Boolean) {
        val beatMs = (screen.barMs / 4.0).toFloat().takeIf { it > 0f } ?: 0f
        val anchor = System.nanoTime() - (mixSec * 1e9).toLong()
        val last = blend
        val drifted = last == null || last.playing != playing || last.beatMs != beatMs ||
            abs(last.beatAnchorNanos - anchor) > DRIFT_NANOS
        if (!drifted) return
        val next = MixBlend(beatMs = beatMs, beatAnchorNanos = anchor, playing = playing)
        blend = next
        AppSettings.smartMixBlend.value = next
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
