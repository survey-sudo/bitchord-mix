package com.music.bitchord.playback.djmix

import androidx.annotation.MainThread
import androidx.media3.common.C
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.playback.AutoMixArtworkTuning
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualTrack
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.queueEntryId
import kotlin.math.abs

/**
 * What the player draws while the continuous engine mixes: "Mixing", the seek bar's
 * beat glow ([AppSettings.smartMixBlend]) and the cover dissolve ([AutoMixVisualFeed]).
 *
 * All of it runs on the one timeline the native engine read off the script it plays
 * ([EnginePlayer.MixTimeline]), against the frame the listener hears ([EnginePlayer.heardFrame]):
 * the glow starts with B's first sound and ends when A is gone, and the cover dissolve lands
 * exactly at the takeover, the frame where B becomes at least as present as A, which is also
 * where [EnginePlayer] starts naming B as the current item. So the screen changes where the ear
 * does, for a planned mix and for the safety-net fade alike. Nothing here reads a plan's own
 * overlap, swap or handover numbers: those are planner intentions, not what was rendered.
 *
 * When it arms the cover feed it also asks for B's artwork ([prefetchIncoming]); the dissolve draws
 * nothing without the prepared incoming cover.
 *
 * Presentation only: it reads the engine, never drives it.
 */
@MainThread
internal class EngineMixVisuals(private val prefetchIncoming: (androidx.media3.common.MediaItem) -> Unit = {}) {
    private var shown: EnginePlayer.MixTimeline? = null
    private var generation: Long? = null
    /** The last timeline whose visual finished normally, so a late tick cannot re-arm it. */
    private var endedId: String? = null
    private var mixing = false
    private var swapped = false
    private var landed = false
    private var blend: MixBlend? = null

    fun publish(engine: EnginePlayer) {
        if (!AppSettings.smartFadeEnabled.value) {
            end(cancel = true, markEnded = false)
            return
        }
        val heard = engine.heardFrame
        val timeline = engine.mixTimeline
        if (timeline != null && timeline.id != shown?.id && timeline.id != endedId &&
            engine.currentMediaItem?.mediaId == timeline.outId
        ) {
            // A new (or re-armed) mix for the playing track replaces whatever was shown.
            end(cancel = true, markEnded = false)
            arm(engine, timeline)
        }
        val t = shown ?: return
        if (heard == null) return
        if (timeline?.id != t.id) {
            // The engine let go of this mix. Past the takeover the cover has already landed on B
            // and only the glow is left to finish; before it, the mix never reached the listener.
            end(cancel = !landed, markEnded = landed)
            return
        }
        val sec = (heard - t.firstIn) / RATE
        val takeoverSec = ((t.takeover - t.firstIn) / RATE).coerceAtLeast(0.0)
        val endSec = ((t.outSilent - t.firstIn) / RATE).coerceAtLeast(takeoverSec)
        when {
            sec < 0.0 -> if (mixing) end(cancel = true, markEnded = false) // sought back before B enters
            sec >= endSec && landed -> end(cancel = false, markEnded = true)
            else -> {
                if (!mixing) {
                    mixing = true
                    AutoMixVisualFeed.start(generation, audioSeconds = sec)
                    AppSettings.smartMixInProgress.value = true
                }
                if (!landed) {
                    // The dissolve runs into the takeover: it starts early enough to finish there.
                    val swapAt = (takeoverSec - AutoMixArtworkTuning.START_LAG_AFTER_SWAP -
                        AutoMixArtworkTuning.WINDOW_SECONDS).coerceAtLeast(0.0)
                    if (!swapped && sec >= swapAt) {
                        swapped = true
                        AutoMixVisualFeed.swap(generation, sec, takeoverSec)
                    }
                    AutoMixVisualFeed.advance(generation, sec, takeoverSec)
                    if (sec >= takeoverSec) {
                        landed = true
                        if (!swapped) AutoMixVisualFeed.swap(generation, sec, takeoverSec)
                        swapped = true
                        AutoMixVisualFeed.complete(generation)
                    }
                }
                publishBlend(t, sec, engine.isPlaying)
                if (sec >= endSec) end(cancel = false, markEnded = true)
            }
        }
    }

    /** The engine handed back to ExoPlayer or AutoMix stopped: let go of everything this published. */
    fun clear() = end(cancel = true, markEnded = false)

    private fun arm(engine: EnginePlayer, t: EnginePlayer.MixTimeline) {
        val from = trackAt(engine, engine.currentMediaItemIndex) ?: return
        val nextIndex = engine.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: return
        val to = trackAt(engine, nextIndex)?.takeIf { it.identity.mediaId == t.inId } ?: return
        shown = t
        landed = false
        generation = AutoMixVisualFeed.arm(from, to)
        // The feed is ARMED now, which is what the artwork prefetch waits for.
        prefetchIncoming(engine.getMediaItemAt(nextIndex))
    }

    /** True while a mix is on screen or about to start: the tick should run at fade rate, not idle rate. */
    fun wantsFastTick(engine: EnginePlayer): Boolean {
        val t = shown ?: return false
        if (mixing) return true
        val heard = engine.heardFrame ?: return false
        return (t.firstIn - heard) in 0L..(RATE * 1.5).toLong()
    }

    private fun end(cancel: Boolean, markEnded: Boolean) {
        val t = shown
        if (t == null && !mixing) return
        if (cancel) AutoMixVisualFeed.cancel(generation) else if (!landed) AutoMixVisualFeed.complete(generation)
        if (mixing) {
            AppSettings.smartMixInProgress.value = false
            AppSettings.smartMixBlend.value = null
        }
        if (markEnded) endedId = t?.id
        shown = null
        generation = null
        mixing = false
        swapped = false
        landed = false
        blend = null
    }

    /** The beat the glow pulses on: the pair's bar, four beats to it, counted from B's first sound. */
    private fun publishBlend(t: EnginePlayer.MixTimeline, mixSec: Double, playing: Boolean) {
        val beatMs = (t.barMs / 4.0).toFloat().takeIf { it > 0f } ?: 0f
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
        /** The engine's fixed rate: frames per second on [EnginePlayer.MixTimeline]'s axis. */
        const val RATE = 48_000.0
    }
}
