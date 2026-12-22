/*
 * Copyright (C) 2026 Kushagra Singh
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.djmix.store

import android.content.Context
import android.util.Log
import com.music.bitchord.BitChordApplication
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.smart.AnalysisSourceHashRole
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.CraftMeasure
import com.music.bitchord.playback.smart.PhraseMaps
import com.music.bitchord.playback.smart.StructureRestorePolicy
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalysisProvenance
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bridge between smart analysis runtime memory state and the persisted
 * djmix.db analysis store (M9 T-2 slice).
 *
 * Handles one-time legacy cache migration, version freshness checks, and
 * bidirectional conversion between [TrackAnalysis] and [DjmixAnalysisStore].
 */
class TrackStoreBridge(
    private val context: Context,
    private val ioExecutor: Executor,
    private val results: ConcurrentHashMap<String, TrackAnalysis>,
    private val provisional: MutableSet<String>,
    private val restoreAttempted: MutableSet<String>,
    private val onAnalysisUpdated: (String) -> Unit,
    /** Optional source/rendition fingerprint supplied by the analyzer. */
    private val contentHashForTrack: (String) -> String? = { null },
    /** Resolved on first background use; the process owner retains store ownership. */
    private val storeProvider: () -> DjmixAnalysisStore? = {
        (context.applicationContext as? BitChordApplication)?.djmixServicesOrNull()?.store
    },
    private val isRemoteTrack: (String) -> Boolean = { false },
    private val expectedDurationSec: (String) -> Double? = { null },
    private val structureNeuralVersion: () -> String = { AutomixV2Structure.NEURAL_VERSION },
) {

    // ---- AE3 djmix.db store wiring (Wave 3C-1) ------------------------------
    //
    // Lazy because this analyzer is a field
    // initializer on the playback service, which runs before the service has
    // a base context attached. Do not resolve applicationContext at construction.
    // First access happens on a background thread after construction, never
    // in the init block. An unavailable owner leaves the legacy store path active;
    // the bridge never creates or closes a database/store of its own.
    val djmixStore: DjmixAnalysisStore? by lazy {
        runCatching { storeProvider() }
            .onFailure { Log.w(TAG, "djmix store unavailable", it) }
            .getOrNull()
    }

    private val djmixMigrationLock = Any()
    @Volatile private var djmixMigrationTriggered = false

    /**
     * Runs the one-time legacy cache migration exactly once, on the I/O pool.
     * Failures are logged and never break analysis (the legacy
     * [AnalysisStore] path keeps working).
     */
    fun triggerDjmixMigrationOnce() {
        synchronized(djmixMigrationLock) {
            if (djmixMigrationTriggered) return
            djmixMigrationTriggered = true
        }
        try {
            ioExecutor.execute {
                runCatching { djmixStore?.migrateLegacyCachesOnce(context) }
                    .onFailure { Log.w(TAG, "djmix legacy migration failed", it) }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "djmix legacy migration dispatch failed", error)
        }
    }

    /**
     * Current declared model constants, captured only for a new producer pass
     * and retained as declarations on restore. These do not identify
     * executed model bytes, an inference session, provider, or runtime.
     */
    fun currentModelVersions(): Map<String, String> = mapOf(
        "nirovi" to AutomixModels.NIROVI.sha256,
        "syvenu" to AutomixModels.SYVENU.sha256,
        "structure_v2" to AutomixV2Structure.VERSION.toString(),
        "structure_neural" to structureNeuralVersion(),
        "craft" to CraftMeasure.VERSION,
    )

    /**
     * Fresh djmix.db lookup for [trackId], restored into [results] and
     * [PhraseMaps] when present. Returns true when a usable restored analysis
     * landed, so compute paths can return before decoding / running ORT.
     * Must be called off the playback thread (it touches SQLite).
     */
    fun restoreFromDjmixStore(trackId: String): Boolean {
        triggerDjmixMigrationOnce()
        val activeStore = djmixStore ?: return false
        val expectedHash = runCatching { contentHashForTrack(trackId) }.getOrNull()?.takeIf { it.isNotBlank() }
        // A source-bound completed witness written for a legacy scalar declares no models.
        // It is readable only as that scalar's structure map, never as a measured grid.
        var witnessOnlyRow: TrackAnalysisV3? = null
        val lookup = runCatching {
            fun read(hash: String?): AnalysisLookupResult {
                // The map also transports reserved provenance metadata. Compare
                // only actual recorded model declarations, never metadata keys.
                val result = activeStore.getAnalysis(trackId, hash, emptyMap())
                val row = (result as? AnalysisLookupResult.Fresh)?.analysis ?: return result
                val declared = TrackAnalysisProvenance.declaredModels(row.modelVersions)
                val currentAll = currentModelVersions()
                // Beat This! and Nirovi grids remain valid across model upgrades, unless
                // structure_neural changed (so old vc104 entries refresh cleanly).
                val compatibleBeatModel = declared["beat"] == AutomixModels.BEAT.sha256 ||
                    declared["beat_this"] == AutomixModels.BEAT.sha256 ||
                    declared["nirovi"] == AutomixModels.NIROVI.sha256
                val structureFresh = declared["structure_neural"] == currentAll["structure_neural"]
                val craftFresh = declared["craft"] == currentAll["craft"]
                val bounded = row.analysisLevel.name == "HEAD_TAIL" &&
                    TrackAnalysisProvenance.storeDeclared(row.contentHash, row.modelVersions, row.schema).boundedHeadTail
                val current = when {
                    // Bounded >600 s head+tail rows legitimately have no whole-track craft or structure.
                    bounded -> currentAll - setOf("structure_v2", "structure_neural", "craft")
                    compatibleBeatModel && structureFresh && craftFresh -> emptyMap()
                    else -> currentAll
                }
                val stale = DjmixAnalysisStore.staleReason(row.schema, declared, current)
                if (stale != null && hash != null && declared.isEmpty() &&
                    DjmixAnalysisStore.staleReason(row.schema, declared, emptyMap()) == null &&
                    isSourceBoundCompleteWitness(row, hash)
                ) {
                    witnessOnlyRow = row
                    return result
                }
                return if (stale == null) result else AnalysisLookupResult.Stale(reason = stale)
            }
            val exact = expectedHash?.let { read(it) } as? AnalysisLookupResult.Fresh
            if (exact != null && exact.analysis === witnessOnlyRow) {
                return@runCatching RestoreRow(exact.analysis, legacyCompatible = false, mapOnly = true)
            }
            if (exact != null && exact.analysis.contentHash == expectedHash && exact.analysis.isUsable) {
                return@runCatching RestoreRow(exact.analysis, legacyCompatible = false)
            }
            val row = (read(null) as? AnalysisLookupResult.Fresh)?.analysis ?: return@runCatching null
            if (isRemoteTrack(trackId)) {
                val durationSec = expectedDurationSec(trackId)?.takeIf { it.isFinite() && it > 0.0 }
                if (durationSec != null && abs(row.durationMs / 1000.0 - durationSec) > REMOTE_DURATION_TOLERANCE_SEC) {
                    return@runCatching null
                }
                RestoreRow(row, legacyCompatible = true)
            } else {
                if (!isContentHashCompatible(row.contentHash, expectedHash)) return@runCatching null
                RestoreRow(row, legacyCompatible = expectedHash == null || row.contentHash.isBlank())
            }
        }.onFailure { Log.w(TAG, "djmix store lookup failed for $trackId", it) }.getOrNull()
            ?: return false
        val fresh = lookup.row
        val legacyCompatible = lookup.legacyCompatible
        if (lookup.mapOnly) return restoreWitnessOnlyMap(trackId, fresh, expectedHash)
        if (!fresh.isUsable) return false
        val projected = TrackAnalysisV3Mapper.fromV3(fresh)
        val provenance = projected.provenance ?: TrackAnalysisProvenance.UNKNOWN
        val restored = projected.copy(provenance = provenance.copy(
            status = if (legacyCompatible) "legacy_compatible_unverified" else provenance.status,
            hashCompatibility = if (legacyCompatible) "legacy_compatible_unverified" else "matching_declared_hash_unverified",
        ))
        if (!restored.isUsable) return false
        // A stored FULL supersedes a provisional HEAD in memory. Publish
        // a restored head as provisional before it becomes visible in results.
        val isFull = fresh.analysisLevel.name == "FULL"
        val complete = isFull || restored.isComplete
        val landed = results.compute(trackId) { _, existing ->
            when {
                existing == null -> {
                    if (!complete) provisional.add(trackId)
                    restored
                }
                complete && trackId in provisional && !existing.isComplete -> restored
                else -> existing
            }
        }
        // Map eviction does not invalidate the resident scalar or the stored pass.
        // Rehydrate from the same fresh V3 row even when that scalar wins the restore.
        // The unpinned fallback can return another rendition's row: never import its map
        // into a resident scalar whose source is known to differ.
        val map = if (landed === restored ||
            (complete && landed?.isUsable == true && landed.isComplete &&
                trackId !in provisional && PhraseMaps.get(trackId) == null &&
                rowMatchesSource(fresh, landed.provenance?.sourceHash?.takeIf { it.isNotBlank() } ?: expectedHash))
        ) TrackAnalysisV3Mapper.toPhraseMap(fresh) else null
        map?.let { PhraseMaps.put(trackId, it) }
        if (landed === restored) {
            if (complete) provisional.remove(trackId)
            restoreAttempted.add(trackId)
            Log.d(TAG, "Restored djmix analysis for $trackId: bpm=${restored.bpm} conf=${restored.beatConfidence} level=${fresh.analysisLevel}")
            onAnalysisUpdated(trackId)
        } else if (map != null) {
            onAnalysisUpdated(trackId)
        }
        return trackId !in provisional && results[trackId]?.isUsable == true
    }


    private class RestoreRow(val row: TrackAnalysisV3, val legacyCompatible: Boolean, val mapOnly: Boolean = false)

    /** Publishes [row]'s structure map for the resident legacy FULL scalar; the scalar is kept as is. */
    private fun restoreWitnessOnlyMap(trackId: String, row: TrackAnalysisV3, expectedHash: String?): Boolean {
        val resident = results[trackId]
        val residentHash = resident?.provenance?.sourceHash?.takeIf { it.isNotBlank() }
        if (resident == null || !resident.isUsable || resident.quality != TrackAnalysis.QUALITY_FULL ||
            trackId in provisional || (residentHash != null && residentHash != expectedHash)
        ) return false
        if (PhraseMaps.get(trackId) != null) return true
        val map = TrackAnalysisV3Mapper.toPhraseMap(row) ?: return false
        PhraseMaps.put(trackId, map)
        onAnalysisUpdated(trackId)
        return true
    }

    /** A known source hash must agree with the row key and its witness; an unknown one contradicts nothing. */
    private fun rowMatchesSource(row: TrackAnalysisV3, knownHash: String?): Boolean {
        if (knownHash.isNullOrBlank()) return true
        val fingerprint = row.structure.structurePass?.inputFingerprint
        return (row.contentHash.isBlank() || row.contentHash == knownHash) &&
            (fingerprint.isNullOrBlank() || fingerprint == knownHash)
    }

    private fun isSourceBoundCompleteWitness(row: TrackAnalysisV3, sourceHash: String): Boolean {
        val pass = row.structure.structurePass ?: return false
        if (row.contentHash != sourceHash || pass.inputFingerprint != sourceHash) return false
        val map = TrackAnalysisV3Mapper.toPhraseMap(row) ?: return false
        return !StructureRestorePolicy.needsEnrichment(map, row.durationMs)
    }

    /**
     * Persists a freshly computed [analysis] (`HEAD` -> `HEAD_TAIL`, `FULL`
     * -> `FULL`) into djmix.db. Never overwrites a complete result in
     * memory with a partial one. Failures are logged; the legacy [AnalysisStore] write
     * is unaffected.
     */
    fun persistToDjmixStore(trackId: String, analysis: TrackAnalysis) {
        if (!analysis.isComplete && results[trackId]?.isComplete == true) return
        val activeStore = djmixStore ?: return
        val provenance = analysis.provenance ?: TrackAnalysisProvenance.UNKNOWN
        runCatching {
            val sourceHash = provenance.sourceHash?.takeIf { it.isNotBlank() }
            val contentHash = sourceHash ?: if (analysis.isComplete && isRemoteTrack(trackId)) {
                contentHashFromFingerprint(trackId, "remote_full:${analysis.duration.roundToInt()}")
            } else null
            if (contentHash == null) return@runCatching
            // The synthetic hash is a store key. Keep its source provenance unverified.
            val storedAnalysis = if (sourceHash == null) {
                analysis.copy(provenance = provenance.copy(sourceHash = null, sourceHashRole = AnalysisSourceHashRole.UNKNOWN))
            } else analysis
            // A bounded long song has no structure pass; without a map the row would lose its measured intro and outro.
            val map = PhraseMaps.get(trackId)
                ?: SongMaps.fromAnalysis(trackId, analysis).takeIf { provenance.boundedHeadTail }
            val v3 = TrackAnalysisV3Mapper.toV3(
                trackId = trackId,
                contentHash = contentHash,
                // Craft band frames are an in-memory perception->craft hand-off, never persisted on device.
                analysis = storedAnalysis.copy(craftBandFrames = null),
                phraseMap = map,
                songMap = map,
                modelVersions = provenance.declaredModelVersions.orEmpty(),
            ).copy(contentHash = contentHash)
            if (v3.analysisLevel.name == "NONE") return@runCatching
            activeStore.putAnalysis(v3, System.currentTimeMillis())
        }.onFailure { Log.w(TAG, "djmix store persist failed for $trackId", it) }
    }

    companion object {
        private const val TAG = "BitChordTrackStoreBridge"
        private const val REMOTE_DURATION_TOLERANCE_SEC = 5.0

        /** Stable SHA-256 key for a source/rendition metadata fingerprint. */
        fun contentHashFromFingerprint(trackId: String, fingerprint: String?): String? {
            val value = fingerprint?.trim().orEmpty()
            if (trackId.isBlank() || value.isBlank()) return null
            val digest = MessageDigest.getInstance("SHA-256").digest("$trackId\u0000$value".toByteArray())
            return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        }

        /** An empty hash is accepted only as a legacy row; known mismatches are never fresh. */
        fun isContentHashCompatible(storedHash: String, expectedHash: String?): Boolean = when {
            expectedHash.isNullOrBlank() -> true
            storedHash.isBlank() -> true
            else -> storedHash == expectedHash
        }
    }
}
