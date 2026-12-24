package com.music.bitchord.playback.smart

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Analysis results kept on disk, so a track is measured once and stays measured.
 *
 * ## Why this exists
 *
 * Analysis was in memory only, which meant every app start threw away
 * everything and every track had to earn its result again — from audio that may
 * no longer be on disk to earn it from. Two things conspire against re-earning
 * it:
 *
 *  - The analyzer needs a track's opening, contiguously, and the cache evicts
 *    openings first because they are read once and never touched again. See
 *    [com.music.bitchord.playback.DynamicLruCacheEvictor], which now holds them
 *    back — but only within a budget, and only for tracks played recently.
 *  - Even with the bytes present, analysis costs a decode plus two model
 *    inferences, several seconds, and it has to finish *before* the transition
 *    that wants it. Losing that work to a restart means the next few
 *    transitions after every launch are plain crossfades.
 *
 * Neither applies to a result already computed. The audio is a means to the
 * numbers, and the numbers are small.
 *
 * ## Shape
 *
 * One file per track, named by cache key rather than written into a single
 * index, so a write cannot corrupt anything but its own entry and a prune is a
 * file delete. Coordinates are seconds on the track's own timeline, which are
 * identical across renditions of the same recording — the whole reason an
 * analysis is worth keeping in the first place.
 *
 * Only fields the planner reads are stored, and the curves are rounded to
 * milliseconds: they are the bulk of the payload and nothing downstream can
 * tell the difference.
 */
class AnalysisStore(
    /**
     * Where analyses are kept, resolved lazily.
     *
     * A directory rather than a platform handle: on Android this used to be a
     * [android.content.Context], resolved late because the playback service
     * builds its analyzer before it has a base context. The desktop has no such
     * problem and no such type, so both now pass a directory and the laziness
     * stays where it was.
     */
    private val directoryOf: () -> java.io.File,
) {

    /**
     * Resolved on first use, not at construction. [TrackAnalyzer] is a field
     * initializer on the playback service, which runs before the service has a
     * base context attached — asking for [Context.getFilesDir] there returns
     * null and takes the whole process down before it can start.
     */
    private val directory by lazy { File(directoryOf(), DIRECTORY) }

    /**
     * Track ids known to have no file, so a track analysed in neither this
     * session nor a previous one does not hit the filesystem on every tick.
     * Only ever grows within a session, and a write clears the entry.
     */
    private val known = ConcurrentHashMap<String, Boolean>()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Reads [trackId]'s stored analysis, or null when there isn't one. */
    fun load(trackId: String): TrackAnalysis? {
        if (trackId.isBlank()) return null
        if (known[trackId] == false) return null
        val file = File(directory, fileNameFor(trackId))
        if (!file.exists()) {
            known[trackId] = false
            return null
        }
        return runCatching {
            val stored = json.decodeFromString(Stored.serializer(), file.readText())
            // An entry from an older build may hold numbers computed a different
            // way, and a wrong beat grid is worse than none — so it is dropped
            // and re-earned rather than migrated. Provenance is checked the
            // same way: a model or pipeline change invalidates old entries
            // wholesale instead of mixing eras. Missing fields decode as
            // defaults, so old JSON fails these checks and is deleted,
            // never crashed on (see onFailure below).
            require(stored.version == SCHEMA_VERSION) { "schema ${stored.version}" }
            require(stored.provenance == PIPELINE_PROVENANCE) { "provenance ${stored.provenance}" }
            stored.toAnalysis(trackId)
        }
            .onFailure {
                // A half-written or outdated file is worth exactly nothing and
                // costs a re-analysis to replace, so it goes rather than being
                // returned as a partly-filled result.
                AnalysisLog.warn("Discarding unreadable analysis for $trackId", it)
                file.delete()
                known[trackId] = false
            }
            .getOrNull()
    }

    /**
     * Drops [trackId]'s stored analysis. Used when a plan cannot be placed from it:
     * a cached result must never condemn a track to "no mix" for the whole song.
     */
    fun invalidate(trackId: String) {
        if (trackId.isBlank()) return
        runCatching { File(directory, fileNameFor(trackId)).delete() }
        known.remove(trackId)
    }

    /**
     * Stores [analysis]. Silently does nothing for a result with no usable
     * tempo: a failure is cheap to rediscover and worth rediscovering, since
     * the reason for it is usually missing bytes rather than the track itself.
     */
    fun save(trackId: String, analysis: TrackAnalysis) {
        if (trackId.isBlank() || !analysis.isUsable) return
        runCatching {
            directory.mkdirs()
            val file = File(directory, fileNameFor(trackId))
            // Written aside and moved into place, so a kill mid-write leaves the old entry
            // rather than a truncated one.
            val temporary = File(directory, file.name + ".tmp")
            try {
                temporary.writeText(json.encodeToString(Stored.serializer(), Stored.of(analysis)))
                moveInto(temporary, file)
            } finally {
                // A no-op once the move has taken it.
                temporary.delete()
            }
            known[trackId] = true
        }.onFailure { AnalysisLog.warn("Could not store analysis for $trackId", it) }
        prune()
    }

    /**
     * Atomic where the filesystem allows it, replacing where it does not.
     *
     * Not `File.renameTo`: on Windows that fails outright when the destination exists, so
     * re-analysing a track would quietly leave the old entry in place.
     */
    private fun moveInto(temporary: File, file: File) {
        try {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Keeps the directory under [MAX_ENTRIES], oldest first.
     *
     * Cheap because it only lists when the count is plausibly over — a
     * directory listing per save would otherwise be a filesystem walk on every
     * analysis.
     */
    private fun prune() {
        val files = directory.listFiles() ?: return
        if (files.size <= MAX_ENTRIES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_ENTRIES)
            .forEach { it.delete() }
    }

    /** Hashed rather than used raw: a track id is not guaranteed to be a legal filename. */
    private fun fileNameFor(trackId: String): String = "${trackId.hashCode().toUInt()}_${trackId.length}.json"

    /**
     * The persisted subset, kept separate from [TrackAnalysis] so that adding a
     * field to the in-memory type is not silently a schema change.
     *
     * [version] is checked on read through [ignoreUnknownKeys] plus an explicit
     * comparison: an entry written by an older build may hold numbers computed a
     * different way, and a wrong beat grid is worse than no beat grid.
     */
    @Serializable
    private data class Stored(
        val version: Int = SCHEMA_VERSION,
        // Pipeline fingerprint, see PIPELINE_PROVENANCE. Old JSON without
        // it decodes as "" and fails the load check (discarded, not crash).
        val provenance: String = "",
        val duration: Double = 0.0,
        val bpm: Double = 0.0,
        val beatInterval: Double = 0.0,
        val beatConfidence: Double = 0.0,
        val firstBeat: Double = 0.0,
        val downbeats: List<Double> = emptyList(),
        val phraseBoundaries: List<Double> = emptyList(),
        val key: String = "",
        val keyConfidence: Double = 0.0,
        val keyHead: String = "",
        val keyHeadConfidence: Double = 0.0,
        val keyTail: String = "",
        val keyTailConfidence: Double = 0.0,
        val audibleStartTime: Double? = null,
        val pickupTime: Double? = null,
        val introEndTime: Double = 0.0,
        val outroStartTime: Double = 0.0,
        val contentEndTime: Double = 0.0,
        val mixInTime: Double = 0.0,
        val mixOutTime: Double = 0.0,
        val mixInCandidates: List<StoredCue> = emptyList(),
        val mixOutCandidates: List<StoredCue> = emptyList(),
        val energyCurve: List<StoredEnergy> = emptyList(),
        val lowEnergyCurve: List<StoredEnergy> = emptyList(),
        val vocalActivityMask: List<Double> = emptyList(),
        val vocalProbability: Double = 0.0,
        val headBeats: StoredBeats? = null,
        val tailBeats: StoredBeats? = null,
        val vocalWindows: List<StoredCurve> = emptyList(),
        val levelWindows: List<StoredCurve> = emptyList(),
        // djmix17: analysis coverage (none/head/full). Older JSON has no
        // field; [toAnalysis] infers it from full-analysis markers.
        val quality: String = "",
    ) {
        fun toAnalysis(trackId: String): TrackAnalysis {
            // Files written before [SteadyTempo] hold the frame-stepped tempo. Their beats give the exact one.
            val bpm = SteadyTempo.refine(bpm, headBeats?.beats.orEmpty() + tailBeats?.beats.orEmpty())
            return analysis(trackId, bpm)
        }

        private fun analysis(trackId: String, bpm: Double) = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = duration,
            bpm = bpm,
            beatInterval = if (bpm == this.bpm) beatInterval else 60.0 / bpm,
            beatConfidence = beatConfidence,
            firstBeat = firstBeat,
            downbeats = downbeats,
            phraseBoundaries = phraseBoundaries,
            key = key,
            keyConfidence = keyConfidence,
            keyHead = keyHead,
            keyHeadConfidence = keyHeadConfidence,
            keyTail = keyTail,
            keyTailConfidence = keyTailConfidence,
            audibleStartTime = audibleStartTime,
            pickupTime = pickupTime,
            introEndTime = introEndTime,
            outroStartTime = outroStartTime,
            contentEndTime = contentEndTime,
            mixInTime = mixInTime,
            mixOutTime = mixOutTime,
            mixInCandidates = mixInCandidates.map { it.toCue() },
            mixOutCandidates = mixOutCandidates.map { it.toCue() },
            energyCurve = energyCurve.map { it.toSample() },
            lowEnergyCurve = lowEnergyCurve.map { it.toSample() },
            vocalActivityMask = vocalActivityMask,
            vocalProbability = vocalProbability,
            headBeats = headBeats?.toSide(),
            tailBeats = tailBeats?.toSide(),
            vocalWindows = vocalWindows.map { it.toWindow() },
            levelWindows = levelWindows.map { it.toWindow() },
            quality = inferredQuality(),
        )

        /**
         * Stored quality when present; else infer from full-analysis
         * markers so JSON written before djmix17 (no field) still restores
         * quality="full" instead of the "none" default.
         */
        private fun inferredQuality(): String {
            if (quality.isNotBlank()) return quality
            if (energyCurve.isNotEmpty() || tailBeats != null) return TrackAnalysis.QUALITY_FULL
            return TrackAnalysis.QUALITY_NONE
        }

        companion object {
            fun of(analysis: TrackAnalysis) = Stored(
                version = SCHEMA_VERSION,
                provenance = PIPELINE_PROVENANCE,
                duration = analysis.duration,
                bpm = analysis.bpm,
                beatInterval = analysis.beatInterval,
                beatConfidence = analysis.beatConfidence,
                firstBeat = analysis.firstBeat,
                downbeats = analysis.downbeats.map(::round),
                phraseBoundaries = analysis.phraseBoundaries.map(::round),
                key = analysis.key,
                keyConfidence = analysis.keyConfidence,
                keyHead = analysis.keyHead,
                keyHeadConfidence = analysis.keyHeadConfidence,
                keyTail = analysis.keyTail,
                keyTailConfidence = analysis.keyTailConfidence,
                audibleStartTime = analysis.audibleStartTime,
                pickupTime = analysis.pickupTime,
                introEndTime = analysis.introEndTime,
                outroStartTime = analysis.outroStartTime,
                contentEndTime = analysis.contentEndTime,
                mixInTime = analysis.mixInTime,
                mixOutTime = analysis.mixOutTime,
                mixInCandidates = analysis.mixInCandidates.map(StoredCue::of),
                mixOutCandidates = analysis.mixOutCandidates.map(StoredCue::of),
                energyCurve = analysis.energyCurve.map(StoredEnergy::of),
                lowEnergyCurve = analysis.lowEnergyCurve.map(StoredEnergy::of),
                vocalActivityMask = analysis.vocalActivityMask.map(::round),
                vocalProbability = analysis.vocalProbability,
                headBeats = analysis.headBeats?.let(StoredBeats::of),
                tailBeats = analysis.tailBeats?.let(StoredBeats::of),
                vocalWindows = analysis.vocalWindows.map(StoredCurve::of),
                levelWindows = analysis.levelWindows.map(StoredCurve::of),
                quality = analysis.quality,
            )
        }
    }

    @Serializable
    private data class StoredCue(val time: Double, val score: Double, val type: String) {
        fun toCue() = MixCandidate(time = time, score = score, type = type)

        companion object {
            fun of(cue: MixCandidate) = StoredCue(round(cue.time), round(cue.score), cue.type)
        }
    }

    @Serializable
    private data class StoredBeats(
        val beats: List<Double>,
        val downbeats: List<Double>,
        val bpm: Double,
        val confidence: Double,
    ) {
        fun toSide() = BeatSide(beats, downbeats, SteadyTempo.refine(bpm, beats), confidence)

        companion object {
            fun of(side: BeatSide) = StoredBeats(
                side.beats.map(::round),
                side.downbeats.map(::round),
                side.bpm,
                round(side.confidence),
            )
        }
    }

    /**
     * Values in hundredths, clamped to 0..1: the mask is a soft estimate and the
     * level is only ever compared with itself, and this keeps a window to a few
     * kilobytes.
     */
    @Serializable
    private data class StoredCurve(val startTime: Double, val frameRate: Double, val values: List<Int>) {
        fun toWindow() = CurveWindow(startTime, frameRate, FloatArray(values.size) { values[it] / 100f })

        companion object {
            fun of(window: CurveWindow) = StoredCurve(
                round(window.startTime),
                window.frameRate,
                window.values.map { (it.coerceIn(0f, 1f) * 100).roundToInt() },
            )
        }
    }

    @Serializable
    private data class StoredEnergy(val time: Double, val energy: Double) {
        fun toSample() = EnergySample(time = time, energy = energy)

        companion object {
            fun of(sample: EnergySample) = StoredEnergy(round(sample.time), round(sample.energy))
        }
    }

    private companion object {
        const val DIRECTORY = "smart_analysis"

        /**
         * Bump whenever a stored number starts being computed differently.
         * Entries from an older schema are ignored rather than migrated: a
         * re-analysis costs seconds, and a beat grid interpreted under the wrong
         * assumptions is silently wrong for the life of the file.
         *
         * vc70: 3 -> 4 invalidates every pre-ORT-restore entry once (the
         * vc69 reduced-ORT era produced DSP-era numbers with no model,
         * served alongside older model-era ones under the same trackId).
         * See PIPELINE_PROVENANCE for the per-entry fingerprint.
         */
        const val SCHEMA_VERSION = 5

        /**
         * Analyzer/model pipeline fingerprint stamped on every cache entry
         * (Stored.provenance) and checked on read alongside SCHEMA_VERSION.
         * Bump this string whenever the model weights, ORT build, or
         * provider changes, so old entries are discarded wholesale rather
         * than silently mixed with new ones. Short on purpose: it names the
         * pipeline, it does not hash a model file.
         *
         * vc70 restore: full Maven ORT 1.31.0 CPU provider (reduced ORT +
         * QNN removed from the APK). Old entries have version 3 or a blank
         * provenance and are deleted on first load, then re-analysed.
         *
         * vc166 sections1: invalidates vc163-vc165 JSON entries that hold
         * scalar analyses with empty wholeTrackBeats so tracks re-analyse
         * with sections_int8.ort instead of reviving stale legacy rows.
         *
         * vc168 craft1: rows written before the bar-level craft features
         * (CraftFeaturesV1) re-analyse so every 4/4 song carries them.
         *
         * vc173 craft2: the craft detector changed (riser schedule, reserved
         * slot, attack/drop rules). The legacy JSON store carries no craft
         * inputs, so only a fresh analysis can produce current craft there;
         * djmix.db rows instead refresh their loops in place (see
         * DjmixAnalysisStore.getAnalysis). This gate is only reached when
         * djmix.db is unavailable.
         */
        const val PIPELINE_PROVENANCE = "full-ort-1.31.0-cpu-vc173-craft2"

        /** A few thousand tracks' worth, at tens of kilobytes each. */
        const val MAX_ENTRIES = 2_000

        /** Milliseconds is finer than anything downstream distinguishes. */
        fun round(value: Double): Double =
            if (value.isFinite()) Math.round(value * 1000.0) / 1000.0 else 0.0
    }
}
