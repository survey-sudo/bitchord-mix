package com.music.bitchord.playback.smart

import com.music.bitchord.playback.smart.structure.StructureResult

/**
 * One track's form. Cues and the planner read only these scalars. Nothing
 * here is a frame sequence that gets compared with another track.
 */
enum class SectionFn {
    INTRO, VERSE, PRE_CHORUS, CHORUS, POST_CHORUS, BRIDGE,
    BREAK, BUILD, DROP, INSTRUMENTAL, OUTRO, FADE_OUT, SILENCE,
}

/** What the section is doing, coarser than [SectionFn]. Continuity is judged on this. */
enum class SectionRole { AMBIENT, GROOVE, NARRATIVE, TENSION, RELEASE, NONE }

enum class StartKind {
    INTRO_INSTRUMENTAL, INTRO_BUILD, VOCAL_PICKUP, COLD_VOCAL,
    CHORUS_FIRST, AMBIENT, ACAPELLA, SPOKEN, UNKNOWN,
}

enum class EndingKind {
    OUTRO_INSTRUMENTAL, OUTRO_VOCAL, LOOPABLE_OUTRO, FADE_OUT,
    HARD_END, SILENCE_TAIL, UNKNOWN,
}

data class PhraseSection(
    val startBar: Int,
    val endBar: Int,
    val fn: SectionFn,
    val role: SectionRole,
    val conf: Float,
    val group: Int,
    val repeatIndex: Int,
    /** 0..1, cross-track comparable. */
    val energy: Float,
    /** 1..10, the integer level the vetoes use. */
    val energyLevel: Int,
    val energyRel: Float,
    val energySlope: Float,
    val vocal: Float,
    val bass: Float,
    val loopable: Boolean,
    val lufs: Float = -14f,
    val onsetRate: Float = 0f,
)

/**
 * Structure evidence a cache restore cannot rebuild into legacy objects: per-boundary phrase confidence and re-anchors,
 * per-bar chroma, and the structure mode/mood. Carried verbatim from the persisted row so a restored map re-persists and
 * plans exactly what the fresh analysis stored; never measured here, never derived. Null on every map an analysis
 * pass produces (those hold the live [StructureResult] instead).
 */
data class StoredStructureEvidence(
    val phrases: List<com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3> = emptyList(),
    val barChroma12: List<List<Float>> = emptyList(),
    val mode: String = "",
    val mood: String = "",
)

data class SongMap(
    val schema: Int = PhraseConfig.SONGMAP_SCHEMA,
    val trackKey: String,
    val durationSec: Double,
    val bpm: Double,
    val beatsPerBar: Int,
    val downbeats: DoubleArray,
    val gridConfidence: Float,
    val tempoStable: Boolean,
    val phraseAnchor: Int,
    val phraseLen: Int,
    val anchors: IntArray = IntArray(0),
    val sections: List<PhraseSection>,
    val sungBars: BooleanArray,
    /**
     * Per-bar vocal energy, 0..1: how much vocal a listener actually hears in
     * that bar, not whether the mask crossed a line.
     *
     * [sungBars] answers "is anyone singing here", which is the right question
     * for finding a gap to cut in and the wrong one for deciding whether an
     * overlap will collide. A bar mean of 0.30 and a bar mean of 0.90 both read
     * `sungBars[b] = true`; weighted by bar energy, the same pair of tracks
     * scores 0.090 of clash against 0.810 — a factor of nine that the boolean
     * throws away.
     *
     * Empty means "not measured", and [vocalEnergyAt] then falls back to the
     * boolean, so a map built by hand behaves exactly as it did before.
     */
    val vocalEnergy: FloatArray = FloatArray(0),
    val firstVocalBar: Int?,
    val lastVocalBar: Int?,
    val pickupBeats: Float,
    val startKind: StartKind,
    val endingKind: EndingKind,
    val contentEndSec: Double,
    val labelConfidence: Float,
    val structMs: Int,
    val structWallMs: Int = structMs,
    val partial: Boolean = false,
    val coarse: Boolean = false,
    val activation: Float = 1f,
    val speechLike: Boolean = false,
    val chorusCount: Int = sections.count { it.fn == SectionFn.CHORUS },
    // AUTOMIX-V2(D): structure v2 evidence. All default to "not measured" so every
    // existing constructor and copy() keeps compiling and behaving exactly as before.
    /** Track seconds of drop downbeats (bass + energy re-entry after a build/breakdown). Sorted. */
    val drops: List<Double> = emptyList(),
    /** Track-second spans of builds; each ends exactly on the drop it leads into. */
    val builds: List<ClosedFloatingPointRange<Double>> = emptyList(),
    /** Track-second spans of breakdowns (bass-light, quieter interior stretches). */
    val breakdowns: List<ClosedFloatingPointRange<Double>> = emptyList(),
    /**
     * Repetition families as start times (seconds). [0] is the chorus family
     * (the drop family on dance tracks); later entries are hooks. Empty = none found.
     */
    val chorusRepeats: List<List<Double>> = emptyList(),
    /** 0..1 confidence that section starts here are real phrase boundaries. 0 = not measured. */
    val phraseConfidence: Double = 0.0,
    /** 1 = vc80 analyzer only; 2 = structure v2 ran (fields above are measured, possibly empty). */
    val structureVersion: Int = 1,
    /** Full v2 detail (sections with HOOK/BREAKDOWN, rekordbox tags, mode/mood, intro/outro mixability). */
    val structure: StructureResult? = null,
    /** Persisted structure evidence of a cache-restored map; null when [structure] (or nothing) describes it. */
    val storedStructure: StoredStructureEvidence? = null,
    val structurePass: com.music.bitchord.djmix.core.contracts.StructurePassWitness? = null,
) {
    val barSec: Double get() = if (bpm > 1.0) beatsPerBar * 60.0 / bpm else 0.0

    /** AUTOMIX-V2(D): the drop downbeat at or after [sec], or null. */
    fun nextDropAt(sec: Double): Double? = drops.firstOrNull { it >= sec - 1e-6 }

    /** AUTOMIX-V2(D): true when [sec] sits inside a build. */
    fun inBuild(sec: Double): Boolean = builds.any { sec >= it.start && sec < it.endInclusive }

    /** AUTOMIX-V2(D): true when [sec] sits inside a breakdown. */
    fun inBreakdown(sec: Double): Boolean = breakdowns.any { sec >= it.start && sec < it.endInclusive }

    fun barTime(bar: Int): Double {
        if (bar < 0) return 0.0
        if (bar < downbeats.size) return downbeats[bar]
        val step = barSec
        val origin = downbeats.lastOrNull() ?: 0.0
        return origin + (bar - (downbeats.size - 1).coerceAtLeast(0)) * step
    }

    /**
     * Vocal energy heard in [bar], 0..1.
     *
     * Falls back to the boolean when the map was built without a measurement,
     * so a hand-constructed map is unchanged. An out-of-range bar is silence.
     */
    fun vocalEnergyAt(bar: Int): Double {
        if (bar < 0) return 0.0
        if (vocalEnergy.isNotEmpty()) {
            return if (bar < vocalEnergy.size) vocalEnergy[bar].toDouble().coerceIn(0.0, 1.0) else 0.0
        }
        return if (sungBars.getOrElse(bar) { false }) 1.0 else 0.0
    }

    /** Mean vocal energy across [from] until [until], 0..1. Empty range is 0. */
    fun vocalEnergyMean(from: Int, until: Int): Double {
        val start = from.coerceAtLeast(0)
        val stop = minOf(until, sungBars.size, if (vocalEnergy.isNotEmpty()) vocalEnergy.size else sungBars.size)
        if (stop <= start) return 0.0
        var sum = 0.0
        for (b in start until stop) sum += vocalEnergyAt(b)
        return sum / (stop - start)
    }

    fun sectionAt(bar: Int): PhraseSection? = sections.firstOrNull { bar >= it.startBar && bar < it.endBar }

    fun isPhraseStart(bar: Int): Boolean {
        val local = anchors.lastOrNull { it <= bar } ?: phraseAnchor
        val len = phraseLen.coerceAtLeast(1)
        return bar >= local && (bar - local) % len == 0
    }

    fun isPhraseDownbeat(bar: Int, prefer8: Boolean = false): Boolean {
        val local = anchors.lastOrNull { it <= bar } ?: phraseAnchor
        if (bar < local) return false
        val delta = bar - local
        if (prefer8 && phraseLen >= 8 && delta % 8 == 0) return true
        return delta % 4 == 0
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SongMap) return false
        return trackKey == other.trackKey && schema == other.schema &&
            durationSec == other.durationSec && partial == other.partial &&
            sections == other.sections && startKind == other.startKind &&
            endingKind == other.endingKind &&
            sungBars.contentEquals(other.sungBars) && vocalEnergy.contentEquals(other.vocalEnergy)
    }

    override fun hashCode(): Int =
        ((trackKey.hashCode() * 31 + sections.hashCode()) * 31 + sungBars.contentHashCode()) * 31 +
            vocalEnergy.contentHashCode()
}
