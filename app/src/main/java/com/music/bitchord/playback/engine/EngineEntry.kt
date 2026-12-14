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
    val engineActive: Boolean,
    val refusedEarlier: Boolean,
    /** The item the boundary was for and the one current now, by id (never by object identity). A
     * queue index that moved under the same item (a reorder) does not change which item it is. */
    val targetMediaId: String,
    val currentMediaId: String?,
    val controllerReady: Boolean,
    /** Name of the legacy crossfade phase, or null when none is in flight. */
    val legacyPhase: String?,
    val versionSwapActive: Boolean,
    val speakersActive: Boolean,
)

/** [reason] is null when entry is allowed. A [transient] refusal may clear within moments (a legacy
 * phase winding down, a version swap finishing), so the service retries it for a short window; any
 * other refusal is final for this boundary. */
internal data class EngineEntryVerdict(val reason: String?, val transient: Boolean) {
    companion object {
        val ALLOWED = EngineEntryVerdict(null, false)
    }
}

/** The one place that decides whether the engine may take playback now, in a fixed order, and says
 * why not. It never allows entry while a legacy crossfade is in flight. Every refusal leaves playback on
 * the legacy ExoPlayer path, untouched; the service logs the reason. */
internal fun engineEntryVerdict(s: EngineEntryState): EngineEntryVerdict {
    fun no(reason: String, transient: Boolean = false) = EngineEntryVerdict(reason, transient)
    return when {
        !s.flagOn -> no("flag_off")
        s.killSwitch -> no("kill_switch")
        !s.automixOn -> no("automix_off")
        !s.bitPerfectOff -> no("bit_perfect")
        !s.speedUnity -> no("playback_speed")
        !s.skipSilenceOff -> no("skip_silence")
        s.breakerOpen -> no("engine_faulted")
        s.engineActive -> no("engine_active")
        s.refusedEarlier -> no("tape_refused_earlier")
        s.currentMediaId != s.targetMediaId -> no("item_changed(now=${s.currentMediaId})")
        !s.controllerReady -> no("no_crossfade_controller", transient = true)
        s.legacyPhase != null -> no("legacy_transition(${s.legacyPhase})", transient = true)
        s.versionSwapActive -> no("version_swap", transient = true)
        s.speakersActive -> no("speakers_active")
        else -> EngineEntryVerdict.ALLOWED
    }
}
