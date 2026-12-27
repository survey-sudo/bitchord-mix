package com.music.bitchord.playback.djmix

import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.media3.common.C
import androidx.media3.common.Player
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.data.settings.MixVisualState
import com.music.bitchord.playback.AutoMixArtworkTuning
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutoMixVisualPhase
import com.music.bitchord.playback.AutoMixVisualTrack
import com.music.bitchord.playback.engine.AutomixScreenState
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.queueEntryId
import kotlinx.coroutines.flow.update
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
 * The dissolve ends at the takeover, but the player screen names B a moment later; [landing] keeps
 * the finished picture up until it does.
 *
 * Presentation only: it reads the engine, never drives it.
 */
@MainThread
internal class EngineMixVisuals(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val prefetchIncoming: (androidx.media3.common.MediaItem) -> Unit = {},
) {
    private var shownRun: AutomixScreenState.Run? = null
    private var generation: Long? = null
    private var mixing = false
    private var swapped = false
    private var landed = false
    private var landing: MixLanding? = null
    internal val holdsLanding get() = landing != null
    private var takeoverSec = 0.0
    private var blend: MixBlend? = null

    fun publish(engine: Player, screen: AutomixScreenState?) {
        if (!AppSettings.smartFadeEnabled.value) {
            end(cancel = true)
            return
        }
        // Someone else let go of the feed (a scrub cancels it): arm again from the live state.
        if (shownRun != null && AutoMixVisualFeed.state.value?.let {
                it.generation != generation || it.phase == AutoMixVisualPhase.CANCELLED } != false
        ) forget()
        if (screen == null || screen.phase == AutomixScreenState.Phase.DONE || screen.run != shownRun) {
            // Nothing else may take the feed while the landed picture waits for the screen.
            if (mixOver(engine.currentMediaItem?.mediaId)) return
        }
        if (screen == null || screen.phase == AutomixScreenState.Phase.DONE) {
            // No mix, or A is gone: a dissolve that landed is complete, one that never did is cancelled.
            end(cancel = !landed)
            return
        }
        if (screen.run != shownRun) {
            end(cancel = true)
            // Arm only for the mix of the playing track, before B has taken over.
            if (screen.phase == AutomixScreenState.Phase.LANDED ||
                engine.currentMediaItem?.mediaId != screen.outId || !arm(engine, screen)
            ) return
        }
        val sec = screen.mixSeconds
        if (screen.phase == AutomixScreenState.Phase.UPCOMING) {
            // Sought back before B enters: start this mix's visuals over from its new moments.
            if (mixing) letGo()
            return
        }
        if (!mixing) {
            mixing = true
            AutoMixVisualFeed.start(generation, audioSeconds = sec)
            AppSettings.mixVisual.update { it.copy(inProgress = true) }
        }
        takeoverSec = screen.takeoverSeconds
        if (landed) {
            holding(engine.currentMediaItem?.mediaId)
            if (!mixing) return // Back on A: let go of.
        } else if (screen.phase == AutomixScreenState.Phase.LANDED) {
            land()
        } else {
            // The dissolve runs into the takeover: it starts early enough to finish there.
            val swapAt = (takeoverSec - AutoMixArtworkTuning.START_LAG_AFTER_SWAP -
                AutoMixArtworkTuning.WINDOW_SECONDS).coerceAtLeast(0.0)
            if (!swapped && sec >= swapAt) {
                swapped = true
                AutoMixVisualFeed.swap(generation, sec, takeoverSec)
            }
            advance(sec)
        }
        publishBlend(screen, sec, engine.isPlaying)
    }

    /** Moves the dissolve, but never to its very end: there the player drops the pair for the screen's own track. */
    private fun advance(sec: Double) {
        val end = minOf(AutoMixVisualFeed.pending(generation)?.artworkWindow?.endSeconds ?: takeoverSec, takeoverSec)
        AutoMixVisualFeed.advance(generation, minOf(sec, end - HELD_SHORT_SECONDS), takeoverSec)
    }

    private fun dissolving() = AutoMixVisualFeed.pending(generation)?.artworkWindow != null

    /** B has taken over: finish the dissolve, and hold it there until the screen shows B ([holding]). */
    private fun land() {
        landed = true
        if (!swapped) AutoMixVisualFeed.swap(generation, takeoverSec, takeoverSec)
        swapped = true
        advance(takeoverSec)
        val outId = shownRun?.outId
        val inId = shownRun?.inId
        if (outId == null || inId == null || !dissolving()) {
            AutoMixVisualFeed.complete(generation) // No dissolve to hold.
        } else {
            landing = MixLanding(outId, inId, nowMs())
        }
    }

    /** The shown mix has nothing left to sound. True while its landed dissolve still waits for the screen. */
    private fun mixOver(playingId: String?): Boolean {
        // A can be gone in the very tick B takes over (a cut, a skip to B): that dissolve landed too.
        if (mixing && !landed && playingId == shownRun?.inId && dissolving()) land()
        stopGlow()
        return holding(playingId)
    }

    /** True while a landed dissolve still waits for the screen; completes it once the screen has B. */
    private fun holding(playingId: String?): Boolean {
        val held = landing ?: return false
        when (held.next(playingId, ShownTrack.mediaId, ShownTrack.sinceMs, nowMs())) {
            MixLanding.Step.HOLD -> return true
            MixLanding.Step.COMPLETE -> {
                landing = null
                AutoMixVisualFeed.complete(generation)
            }
            MixLanding.Step.CANCEL -> letGo()
        }
        return false
    }

    private fun arm(engine: Player, screen: AutomixScreenState): Boolean {
        val from = trackAt(engine, engine.currentMediaItemIndex) ?: return false
        val nextIndex = engine.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: return false
        val to = trackAt(engine, nextIndex)?.takeIf { it.identity.mediaId == screen.inId } ?: return false
        shownRun = screen.run
        landed = false
        generation = AutoMixVisualFeed.arm(from, to)
        // The feed is ARMED now, which is what the artwork prefetch waits for.
        prefetchIncoming(engine.getMediaItemAt(nextIndex))
        return true
    }

    /** True while a mix is on screen or about to start: the tick should run at fade rate, not idle rate. */
    fun wantsFastTick(engine: EnginePlayer): Boolean {
        if (holdsLanding) return true
        val screen = engine.automixScreen ?: return false
        return when (screen.phase) {
            AutomixScreenState.Phase.UPCOMING -> screen.secondsToMix <= 1.5
            AutomixScreenState.Phase.MIXING, AutomixScreenState.Phase.LANDED -> true
            AutomixScreenState.Phase.DONE -> false
        }
    }

    /** The engine handed back to ExoPlayer: let go of everything this published, a landed dissolve once the screen has B. */
    fun clear(playingId: () -> String?) {
        if (shownRun != null && !mixOver(playingId())) end(cancel = true)
    }

    /** Retired legacy tick: clear stale mix flags unless a landed cover dissolve still owns them. */
    fun clearStale() {
        if (holdsLanding) return
        AppSettings.mixVisual.update { if (!it.inProgress && it.blend == null) it else MixVisualState() }
    }

    /**
     * Playback is going away (CrossfadeController.release): drop everything this showed and reset
     * both mix flags unconditionally, through this owner. Unlike [stopGlow] this does not wait for
     * [mixing] — legacy writers may have raised the flags without this instance publishing, and no
     * tick runs after release to clear them. The cover feed itself is left to clearAutoMixVisual.
     */
    fun release() {
        blend = null
        forget()
        AppSettings.mixVisual.update { MixVisualState() }
    }

    private fun end(cancel: Boolean) {
        if (shownRun == null && !mixing) return
        // Landed: B is right whoever asks, and completing twice does nothing.
        if (cancel && !landed) AutoMixVisualFeed.cancel(generation) else AutoMixVisualFeed.complete(generation)
        forget()
    }

    /** Back on A: whatever was shown of B goes, landed or not. */
    private fun letGo() {
        AutoMixVisualFeed.cancel(generation)
        forget()
    }

    /** Drops what this showed without touching the feed (someone else already let go of it). */
    private fun forget() {
        stopGlow()
        shownRun = null
        generation = null
        mixing = false
        swapped = false
        landed = false
        landing = null
    }

    private fun stopGlow() {
        if (!mixing) return
        AppSettings.mixVisual.update { MixVisualState() }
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
        AppSettings.mixVisual.update { it.copy(blend = next) }
    }

    private fun trackAt(engine: Player, index: Int): AutoMixVisualTrack? {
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
        const val HELD_SHORT_SECONDS = 0.0005
    }
}
