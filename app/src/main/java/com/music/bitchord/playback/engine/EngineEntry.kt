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
     * ~1.4 s after entry on an uncached track), so entering over audible playback cuts the music and
     * leaves silence. Only an item nobody is hearing yet can be taken over without an audible event.
     */
    val itemAudibleMs: Long? = null,
    val needsExoSource: Boolean = false,
)

/** [reason] is null when entry is allowed. A [transient] refusal may clear within moments (a legacy
 * phase winding down, a version swap finishing), so the service retries it for a short window; any
 * other refusal is final for this boundary. */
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
        // Final for this boundary: ExoPlayer does not stop being audible within moments, and a retry
        // would only find it further into the track. The next boundary the listener starts asks again.
        s.itemAudibleMs != null -> no("exo_audible(positionMs=${s.itemAudibleMs})")
        s.needsExoSource -> no("source_upgrade")
        !s.controllerReady -> no("no_crossfade_controller", transient = true)
        s.legacyPhase != null -> no("legacy_transition(${s.legacyPhase})", transient = true)
        s.versionSwapActive -> no("version_swap", transient = true)
        s.speakersActive -> no("speakers_active")
        else -> EngineEntryVerdict.ALLOWED
    }
}
