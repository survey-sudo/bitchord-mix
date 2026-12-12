package com.music.bitchord.playback.engine

/** What the service sees at the moment it considers handing the queue to the engine. */
internal data class EngineEntryState(
    val flagOn: Boolean,
    val automixOn: Boolean,
    val bitPerfectOff: Boolean,
    val engineActive: Boolean,
    val refusedEarlier: Boolean,
    /** The item the boundary was for, by id and queue index (never by object identity). */
    val targetMediaId: String,
    val targetIndex: Int,
    val currentMediaId: String?,
    val currentIndex: Int,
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
 * why not. It never allows entry while a legacy crossfade is in flight. */
internal fun engineEntryVerdict(s: EngineEntryState): EngineEntryVerdict {
    fun no(reason: String, transient: Boolean = false) = EngineEntryVerdict(reason, transient)
    return when {
        !s.flagOn -> no("flag_off")
        !s.automixOn -> no("automix_off")
        !s.bitPerfectOff -> no("bit_perfect")
        s.engineActive -> no("engine_active")
        s.refusedEarlier -> no("tape_refused_earlier")
        s.currentMediaId != s.targetMediaId || s.currentIndex != s.targetIndex ->
            no("item_changed(now=${s.currentMediaId}@${s.currentIndex})")
        !s.controllerReady -> no("no_crossfade_controller", transient = true)
        s.legacyPhase != null -> no("legacy_transition(${s.legacyPhase})", transient = true)
        s.versionSwapActive -> no("version_swap", transient = true)
        s.speakersActive -> no("speakers_active")
        else -> EngineEntryVerdict.ALLOWED
    }
}
