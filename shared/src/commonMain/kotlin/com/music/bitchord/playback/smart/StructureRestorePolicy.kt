package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.StructurePassOutcome

/** Missing-only admission. Empty events are not evidence of a missing pass. */
object StructureRestorePolicy {
    fun needsEnrichment(map: SongMap?, durationMs: Long): Boolean {
        if (map == null) return true
        val pass = map.structurePass
        if (pass != null) return pass.algorithmVersion < 2 || pass.outcome != StructurePassOutcome.COMPLETE ||
            pass.coveredStartMs != 0L || pass.coveredEndMs < durationMs - 1000 || pass.sourceDurationMs < durationMs - 1000
        // Backward compatibility: V2-only evidence is present; never fabricate a current witness.
        if (map.structure != null) return false
        val stored = map.storedStructure
        return stored == null || (stored.barChroma12.isEmpty() && stored.mode.isBlank() && stored.mood.isBlank())
    }
}
