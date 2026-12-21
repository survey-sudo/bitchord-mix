package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable

/** Musical role of a song structure section. */
@Serializable
enum class SectionType {
    INTRO,
    VERSE,
    PRE_CHORUS,
    CHORUS,
    POST_CHORUS,
    HOOK,
    BRIDGE,
    BREAKDOWN,
    BUILD,
    DROP,
    INSTRUMENTAL,
    OUTRO,
    FADE_OUT,
    SILENCE,
}

/** Classified musical section within [SongStructureV3]. */
@Serializable
data class StructureSectionV3(
    val startMs: Long,
    val endMs: Long,
    val startBar: Int = 0,
    val endBar: Int = 0,
    val type: SectionType,
    val confidence: Float = 0f,
    val familyId: Int = -1,
    val repeatIndex: Int = 0,
    val energy: Float = 0f,
    val vocal: Float = 0f,
    val bass: Float = 0f,
    val loopable: Boolean = false,
    /** Measured section loudness in LUFS; -14 is the "not measured" default (rows written before this field). */
    val lufs: Float = -14f,
    /** Measured onsets per second; 0 is "not measured" (rows written before this field). */
    val onsetRate: Float = 0f,
) {
    init {
        require(endMs >= startMs) { "Section endMs ($endMs) must be >= startMs ($startMs)" }
    }
}

/** Detected phrase boundary on the track timeline. */
@Serializable
data class PhraseBoundaryV3(
    val timeMs: Long,
    val barIndex: Int = 0,
    val confidence: Float = 1f,
    val isReanchor: Boolean = false,
)

/** Detected musical drop arrival downbeat. */
@Serializable
data class DropEventV3(
    val timeMs: Long,
    val barIndex: Int = 0,
    val strength: Float = 1f,
)

/** Repeated chorus or drop family as a sequence of occurrence start timestamps (ms). */
@Serializable
data class ChorusFamilyV3(
    val familyId: Int,
    val occurrenceStartMs: List<Long>,
)

/** Per-bar 12-bin chroma features per separated stem (ClubCraft consonance format). */
@Serializable
data class StemBarChroma(
    val vocal: List<Float> = emptyList(),
    val bass: List<Float> = emptyList(),
    val other: List<Float> = emptyList(),
    val vocalDb: Float = -90f,
    val bassDb: Float = -90f,
    val otherDb: Float = -90f,
)

/**
 * Persisted song structure, phrase grid, builds, drops, breakdowns, and chorus repetition
 * families for a track. Folds the ephemeral `PhraseMaps` and `SongMaps` caches directly
 * into [TrackAnalysisV3] per ADR 0009.
 */
@Serializable
enum class StructurePassOutcome { COMPLETE, PARTIAL, SKIPPED, FAILED }

/** Attests actual structure execution and source coverage, never scalar FULL or event count. */
@Serializable
data class StructurePassWitness(
    val algorithmVersion: Int,
    val inputFingerprint: String,
    val outcome: StructurePassOutcome,
    val coveredStartMs: Long,
    val coveredEndMs: Long,
    val sourceDurationMs: Long,
)

@Serializable
data class SongStructureV3(
    val sections: List<StructureSectionV3> = emptyList(),
    val phrases: List<PhraseBoundaryV3> = emptyList(),
    val builds: List<TimeRangeMs> = emptyList(),
    val drops: List<DropEventV3> = emptyList(),
    val breakdowns: List<TimeRangeMs> = emptyList(),
    val chorusFamilies: List<ChorusFamilyV3> = emptyList(),
    val phraseLenBars: Int = 8,
    val phraseAnchorBar: Int = 0,
    val phraseConfidence: Float = 0f,
    val labelConfidence: Float = 0f,
    val mode: String = "",
    val mood: String = "",
    val barChroma12: List<List<Float>> = emptyList(),
    val stemBarChroma: List<StemBarChroma> = emptyList(),
    /**
     * The structure analyser's bar grid (bar index -> time): the grid [StructureSectionV3.startBar]/`endBar` and
     * [PhraseBoundaryV3.barIndex] index into. It is not [TrackAnalysisV3.downbeatsMs]: the analyser keeps the beat
     * tracker's downbeats only when they tile the track at a steady bar length and otherwise substitutes a uniform
     * grid, so section and phrase times cannot be rebuilt from the downbeats. Empty means "same as
     * [TrackAnalysisV3.downbeatsMs]", which is also what every row written before this field holds.
     */
    val barGridMs: List<Long> = emptyList(),
    val structurePass: StructurePassWitness? = null,
)

/**
 * Versioned track analysis contract (`schema = 3`) stored in Room (`djmix.db`) and consumed
 * by the `:djmix-core` planner and Mix Inspector.
 */
@Serializable
data class TrackAnalysisV3(
    val schema: Int = 3,
    val trackId: String,
    val contentHash: String = "",
    val durationMs: Long,
    val analysisLevel: AnalysisLevel = AnalysisLevel.NONE,
    val bpm: Double = 0.0,
    val gridConfidence: Float = 0f,
    val beatsMs: List<Long> = emptyList(),
    val downbeatsMs: List<Long> = emptyList(),
    val keyCamelot: String? = null,
    val keyConfidence: Float = 0f,
    val integratedLufs: Float = -14f,
    val shortTermLufsCurve: List<Float> = emptyList(),
    val energyCurve: List<Float> = emptyList(),
    val vocalPresence50fps: List<Float> = emptyList(),
    val structure: SongStructureV3 = SongStructureV3(),
    val silentIntroEndMs: Long = 0L,
    val audibleEndMs: Long = durationMs,
    val modelVersions: Map<String, String> = emptyMap(),
    val vocalCoverageMs: List<TimeRangeMs> = emptyList(),
    val beatsPerBar: Int = 4,
    // ---- vc108 Wave 1-C (Phase 3): deep musical perception ---------------
    // All default-valued so vc107 rows (and every existing caller) keep
    // decoding and compiling unchanged; the schema stays 3.
    /**
     * Per-beat `< 120 Hz` RMS in dBFS, one entry per [beatsMs] beat, aligned
     * index-for-index with it. Empty when the perception pass did not run;
     * drives the 12 dB dual-bass swap rule.
     */
    val perBeatSubBassRmsDb: List<Float> = emptyList(),
    /**
     * Per-beat L2-normalised 12-bin chroma vectors, one entry (12 floats) per
     * [beatsMs] beat. Empty when the perception pass did not run.
     */
    val perBeatChroma: List<List<Float>> = emptyList(),
    /**
     * Per-beat L2-normalised 12-bin bass-band (55-260 Hz) chroma, aligned
     * with [perBeatChroma]. Empty for rows written before this field existed.
     */
    val perBeatBassChroma: List<List<Float>> = emptyList(),
    /** Phrase spans classified in the [DjPhraseRole] vocabulary. */
    val phraseSpans: List<DjPhraseSpan> = emptyList(),
    /** Synced lyric line intervals parsed from LRC, when available. */
    val lyricSpans: List<LyricPhraseSpan> = emptyList(),
    /**
     * Anti-butchering floor: the outgoing track must not be exited before this
     * ms (final chorus/drop completion, never earlier than 65% of a normal
     * 3-4 min song) unless an earned drop-swap override applies. 0 = unknown.
     */
    val minSafeExitMs: Long = 0L,
    /**
     * Preferred mix-in point for the incoming track: its beat-1 musical onset
     * / sparse or percussive intro, never skipping its opening verse or hook
     * unless the intro is > 24 s of bare DJ beat-loop. 0 = unknown.
     */
    val recommendedCueInMs: Long = 0L,
    /** Breath pockets from the vocal stem or the 250 Hz–4 kHz guide. Empty when unknown. */
    val breathPocketsMs: List<TimeRangeMs> = emptyList(),
    /**
     * Loud-section 90th-percentile short-term LUFS. Missing JSON decodes as
     * [integratedLufs], so a quiet intro cannot be mistaken for the chorus level.
     */
    val loudSectionP90Lufs: Float = integratedLufs,
    /** Genuine pre-downbeat pickup onset; null means no detected anacrusis (0 is valid). */
    val pickupTimeMs: Long? = null,
    /**
     * True only when [beatsMs] is the measured whole-file beat grid. False for a head/tail
     * window union, a grid expanded from downbeats, and every row written before this flag
     * existed: it means "not known to cover the whole track", never "known partial".
     */
    val beatsWholeTrack: Boolean = false,
    /** Bar-level landing, loop and groove evidence; null for rows written before it existed or without a 4/4 grid. */
    val craft: CraftFeaturesV1? = null,
    /**
     * The Craft extractor's exact per-frame spectral pass over the model-rate PCM (fine-band mean squares,
     * sum of squares, flux, groove envelope), computed once by the analysis stage so refresh paths can
     * rebuild [craft] without re-running an FFT. Null for rows written before it existed.
     */
    val craftBandFrames: CraftBandFramesV3? = null,
) {
    init {
        require(schema == 3) { "TrackAnalysisV3 requires schema == 3, got $schema" }
        require(durationMs >= 0L) { "durationMs must be non-negative, got $durationMs" }
        require(bpm >= 0.0) { "bpm must be non-negative, got $bpm" }
    }

    /** True when analysis produced a usable tempo grid. */
    val isUsable: Boolean
        get() = analysisLevel != AnalysisLevel.NONE && bpm > 0.0 && beatsMs.isNotEmpty()
}

/**
 * Persisted [TrackAnalysisV3.craftBandFrames]: the extractor's per-frame float32 series as base64
 * little-endian bytes (frame-major fine-band mean squares, sum of squares, flux, groove envelope).
 * Binary-in-string keeps rows compact (~0.74 MB per 4-minute track vs ~2 MB as JSON float lists)
 * and decodes bit-for-bit to the computed floats.
 */
@Serializable
data class CraftBandFramesV3(
    val frameSize: Int,
    val bands: Int,
    /** Base64 little-endian float32, `[frame][band]` flattened frame-major. */
    val msB64: String,
    val ssqB64: String,
    val fluxB64: String,
    /** Base64 little-endian float32 groove envelope per block; empty when not computed. */
    val grooveEnvB64: String = "",
)
