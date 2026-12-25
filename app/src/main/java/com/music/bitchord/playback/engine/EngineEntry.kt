package com.music.bitchord.playback.engine

/** What the service sees at the moment it considers handing the queue to the engine. */
internal data class EngineEntryState(
    /** False only when a debug build opted out (devctl or `dev_overrides.json`); release is always true. */
    val flagOn: Boolean,
    /** The remote or developer `engine` kill switch in `DjmixFlags`. */
    val killSwitch: Boolean,
    val automixOn: Boolean,
    /** The user's playback speed is 1.0. The engine plays at unity only; any other speed stays on ExoPlayer. */
    val speedUnity: Boolean,
    /** Skip-silence is off. The engine plays tapes straight through and cannot honour it. */
    val skipSilenceOff: Boolean,
    /** Too many engine failures lately; the service keeps playback on ExoPlayer until they age out of the window. */
    val breakerOpen: Boolean,
    val bitPerfectOff: Boolean,
    /** Karaoke is off. It cuts vocals on ExoPlayer's own DSP chain, which the engine bypasses. */
    val karaokeOff: Boolean = true,
    val engineActive: Boolean,
    /** The item the boundary was for and the one current now, by id (never by object identity). A
     * queue index that moved under the same item (a reorder) does not change which item it is. */
    val targetMediaId: String,
    val currentMediaId: String?,
    val controllerReady: Boolean,
    /** Name of the legacy crossfade phase, or null when none is in flight. */
    val legacyPhase: String?,
    val versionSwapActive: Boolean,
    val speakersActive: Boolean,
    /**
     * Where ExoPlayer is, in ms, when it is audibly playing the item right now; null when it is paused,
     * buffering or idle. Entry stops ExoPlayer and then needs the tape decoded (first audio comes
     * ~1.4 s after entry on an uncached track), so direct entry stops before grace; past it a
     * pre-warmed engine switches over the audible item without stopping ExoPlayer first.
     */
    val itemAudibleMs: Long? = null,
    val needsExoSource: Boolean = false,
)

/** A fresh item may be entered directly only before it has been heard past this grace. Past it the
 *  item is treated as heard even while ExoPlayer is momentarily not playing (paused for a call,
 *  rebuffering): direct entry then would stop ExoPlayer and cold-start or strand the engine, so
 *  entry stands down and the mid-song switch takes over when playback resumes. One shared rule for
 *  the production verdict, the coordinator gate and the tests. */
internal const val ENGINE_ENTRY_DIRECT_GRACE_MS = 250L

internal fun directEntryAllowedAt(positionMs: Long): Boolean = positionMs < ENGINE_ENTRY_DIRECT_GRACE_MS

/** Ids saved since [previous]: only newly completed copies earn a fresh fault budget. */
internal fun newDownloadedIds(previous: Set<String>, current: Map<String, String>): List<String> =
    current.keys.filter { it !in previous }

/**
 * The one direct-entry rule, used by the production verdict, the coordinator gate and the tests:
 * - before the grace: direct entry is allowed unless play intent stands on a song already
 *   heard past the grace in this load (a previous/restart seek back to the start must use the
 *   prepared switch, not a cold start). Play intent, not isPlaying: Media3 reports BUFFERING
 *   (not playing) inside seekTo while intent stands;
 * - past the grace: direct entry only for a song Exo has not sounded since it was loaded and
 *   that is paused (restored/loaded paused, then entered before first sound) — really-heard
 *   songs stand down and retry via the mid-song switch when playing resumes.
 */
internal fun directEntryAllowed(
    positionMs: Long,
    isPlaying: Boolean,
    playWhenReady: Boolean,
    heardPastGrace: Boolean,
): Boolean =
    if (positionMs < ENGINE_ENTRY_DIRECT_GRACE_MS) !(playWhenReady && heardPastGrace)
    else !heardPastGrace && !isPlaying && !playWhenReady

/** [reason] is null when entry is allowed. A [transient] refusal can clear within the same item (an
 * open source upgrade, a legacy phase winding down, a version swap finishing); the entry coordinator
 * re-asks when an event clears it. Non-transient refusals are not retried for this item. */
internal data class EngineEntryVerdict(val reason: String?, val transient: Boolean) {
    companion object {
        val ALLOWED = EngineEntryVerdict(null, false)
    }
}

/** The listener settings the engine cannot honour, in the order they are reported, or null when it can
 * honour all of them. The one list both the entry verdict and the mid-queue yield read, so a setting
 * that keeps the engine out at a boundary also takes it out mid-track. */
internal fun engineSettingsRefusal(
    automixOn: Boolean,
    bitPerfectOff: Boolean,
    speedUnity: Boolean,
    skipSilenceOff: Boolean,
    karaokeOff: Boolean = true,
): String? = when {
    !automixOn -> "automix_off"
    !bitPerfectOff -> "bit_perfect"
    !speedUnity -> "playback_speed"
    !skipSilenceOff -> "skip_silence"
    !karaokeOff -> "karaoke"
    else -> null
}

/** What the engine does when [engineSettingsRefusal] starts to apply while it owns playback. */
internal enum class SettingsYield { STAY, NOW, AT_BOUNDARY }

/**
 * An armed script is withdrawn by handing back at once. A mix that is sounding (a planned one past its
 * native commit horizon, 350 ms before its start, or a running safety-net fade: [transitionCommitted] is
 * [EnginePlayer.transitionCommitted]) is never cut: it finishes and the boundary hand-back, which already
 * asks [enabled], takes over at the handover point.
 */
internal fun engineSettingsYield(refusal: String?, transitionCommitted: Boolean): SettingsYield = when {
    refusal == null -> SettingsYield.STAY
    transitionCommitted -> SettingsYield.AT_BOUNDARY
    else -> SettingsYield.NOW
}

/** The one place that decides whether the engine may take playback now, in a fixed order, and says
 * why not. It never allows entry while a legacy crossfade is in flight. Every refusal leaves playback on
 * the legacy ExoPlayer path, untouched; the service logs the reason. */
internal fun engineEntryVerdict(s: EngineEntryState): EngineEntryVerdict {
    fun no(reason: String, transient: Boolean = false) = EngineEntryVerdict(reason, transient)
    val setting = engineSettingsRefusal(s.automixOn, s.bitPerfectOff, s.speedUnity, s.skipSilenceOff, s.karaokeOff)
    return when {
        !s.flagOn -> no("flag_off")
        s.killSwitch -> no("kill_switch")
        setting != null -> no(setting)
        s.breakerOpen -> no("engine_faulted")
        s.engineActive -> no("engine_active")
        s.currentMediaId != s.targetMediaId -> no("item_changed(now=${s.currentMediaId})")
        // Non-transient so direct entry is not retried for this item; mid-song prewarm entry
        // handles an item ExoPlayer is already audibly playing.
        s.itemAudibleMs != null -> no("exo_audible(positionMs=${s.itemAudibleMs})")
        s.needsExoSource -> no("source_upgrade", transient = true)
        !s.controllerReady -> no("no_crossfade_controller", transient = true)
        s.legacyPhase != null -> no("legacy_transition(${s.legacyPhase})", transient = true)
        s.versionSwapActive -> no("version_swap", transient = true)
        s.speakersActive -> no("speakers_active")
        else -> EngineEntryVerdict.ALLOWED
    }
}
