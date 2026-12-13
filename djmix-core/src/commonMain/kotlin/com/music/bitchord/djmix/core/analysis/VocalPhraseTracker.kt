package com.music.bitchord.djmix.core.analysis

import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** vc108 Wave 1-C: what the planner should do with a mid-phrase exit candidate. */
enum class PhraseExitAdvice {
    /** The exit is already in clean space: keep the planned exit. */
    EXIT_AS_PLANNED,
    /** Shift the exit to the next clean phrase boundary (within ±4 bars). */
    SHIFT_TO_PHRASE_BOUNDARY,
    /** No clean boundary in reach: hold the phrase with a GracefulRelease v2. */
    GRACEFUL_RELEASE_V2,
}

/**
 * vc108 Wave 1-C: verdict on a candidate exit time against lyric and
 * calibrated-vocal phrase evidence.
 */
data class VocalPhraseResolution(
    /** True when [exitMs] lands inside active lyric/vocal material. */
    val exitBlocked: Boolean,
    /**
     * When blocked: `min(lyricLineEndMs, vocalDropBelowThresholdMs) + 350L`
     * (breath tail). Null otherwise.
     */
    val phraseFinishMs: Long?,
    val advice: PhraseExitAdvice,
    /** The advised next clean boundary, when [PhraseExitAdvice.SHIFT_TO_PHRASE_BOUNDARY]. */
    val nextCleanBoundaryMs: Long?,
    /** Vocal entry snapped to a breath pocket near the lyric start, when one was supplied. */
    val snappedEntryMs: Long? = null,
)

/**
 * vc108 Wave 1-C: frame-level Vocal-to-Mix energy Ratio measured directly on a
 * separated vocal stem. Frame `i` covers `[startMs + i * frameMs)` for
 * `frameMs = 1000 / fps`.
 */
class StemVmrEnvelope(
    val startMs: Long,
    val frameMs: Double,
    /** Frame VMR in dB (vocal stem RMS over mix RMS). */
    val vmrDb: FloatArray,
    /** 0..1 vocal activation, the same logistic the boundary SCNet pass uses. */
    val activation: FloatArray,
) {
    val endMs: Long get() = startMs + (activation.size * frameMs).roundToLong()

    /**
     * Exact vocal spans: activation held at or above [activationThreshold] for
     * at least [minSustainMs]. These are stem truth — they override Syvenu
     * estimates wherever both exist.
     */
    fun activeSpans(activationThreshold: Float = 0.5f, minSustainMs: Long = 250L): List<TimeRangeMs> {
        if (activation.isEmpty()) return emptyList()
        val spans = ArrayList<TimeRangeMs>()
        var runStart = -1
        for (i in activation.indices) {
            val active = activation[i] >= activationThreshold
            if (active && runStart < 0) runStart = i
            if ((!active || i == activation.lastIndex) && runStart >= 0) {
                val endFrame = if (active && i == activation.lastIndex) i + 1 else i
                val startMs = this.startMs + (runStart * frameMs).roundToLong()
                val endMs = this.startMs + (endFrame * frameMs).roundToLong()
                if (endMs - startMs >= minSustainMs) spans += TimeRangeMs(startMs, endMs)
                runStart = -1
            }
        }
        return spans
    }
}

/**
 * vc108 Wave 1-C: calibrated vocal activity and lyric-synchronized phrase
 * protection.
 *
 * Fixes the historical `syvenu.ort` silence-floor bug (the model outputs
 * `0.27-0.29` on digital silence): Syvenu probabilities are first gated by the
 * local mid-band RMS (`250 Hz - 4 kHz`), so frames below `-48 dBFS` map
 * strictly to `0.0f`, and then rescaled against a per-track adaptive noise
 * floor (the 10th-percentile Syvenu baseline within active music frames
 * `> -42 dBFS`).
 *
 * Pure functions over decoded PCM, shared by `:app`'s TrackAnalyzer and the
 * `:djmix-core` planner (both depend on this module directly or via `:shared`).
 */
object VocalPhraseTracker {

    /** Below this mid-band RMS a frame cannot contain vocals: probability forced to 0. */
    const val SILENCE_GATE_DBFS = -48.0

    /** Above this mid-band RMS a frame counts as active music for the noise-floor baseline. */
    const val ACTIVE_MUSIC_DBFS = -42.0

    /** Baseline percentile of Syvenu output inside active-music frames. */
    const val BASELINE_PERCENTILE = 10

    /** Calibration frame rate: the same 50 fps the Syvenu curve runs at. */
    const val FRAME_RATE = 50

    /** Vocal activity must be sustained longer than this to block an exit. */
    const val SUSTAIN_MS = 250L

    /** Breath tail allowed after the last sung word / line before a clean exit. */
    const val BREATH_TAIL_MS = 350L

    /** Clean boundaries are searched within ±4 bars of the phrase finish. */
    const val BOUNDARY_SEARCH_BARS = 4

    /**
     * Mid-band (250 Hz - 4 kHz) RMS in dBFS, one frame per `1000 / fps` ms.
     * Unpadded legacy/PCM-only analysis: trailing partial frames are dropped.
     * The model producer can supply a band curve on its own centered frame clock instead.
     */
    fun midBandRmsDb(pcm: FloatArray, sampleRate: Int, fps: Int = FRAME_RATE): FloatArray {
        if (pcm.isEmpty() || sampleRate <= 0 || fps <= 0) return FloatArray(0)
        val hop = (sampleRate - 1) / fps + 1
        if (hop > pcm.size || hop > (1 shl 30)) return FloatArray(0)
        // FFT needs a power of two: 512 at 22.05 kHz, 1024 at 44.1/48 kHz.
        var frameSize = 256
        while (frameSize < hop) frameSize = frameSize shl 1
        return PerBeatFeatures.bandRmsDbByFrame(
            pcm,
            sampleRate,
            frameSize,
            hop,
            listOf(
                HzBand(PerBeatFeatures.MID_BAND_LOW_HZ, PerBeatFeatures.MID_BAND_HIGH_HZ),
            ),
        )[0]
    }

    /**
     * Signal-gated, baseline-calibrated Syvenu presence.
     *
     * Frames whose mid-band RMS is at or below [SILENCE_GATE_DBFS] map strictly
     * to `0.0f` (digital silence can never read as vocal). The rest are
     * rescaled as `(p - baseline) / (1 - baseline)` where `baseline` is the
     * 10th-percentile Syvenu output within active-music frames, clamped to
     * `[0, 1]`.
     */
    fun calibrateVocalPresence(presence: FloatArray, midBandRmsDb: FloatArray): FloatArray {
        if (presence.isEmpty()) return FloatArray(0)
        val out = FloatArray(presence.size)
        val n = kotlin.math.min(presence.size, midBandRmsDb.size)
        if (n == 0) return out
        // Per-track adaptive noise floor inside active music frames.
        val active = ArrayList<Double>(n)
        for (i in 0 until n) {
            val level = midBandRmsDb[i]
            if (level.isFinite() && level > ACTIVE_MUSIC_DBFS) {
                val p = presence[i]
                if (p.isFinite()) active += p.toDouble()
            }
        }
        val baseline = if (active.isEmpty()) {
            0.0
        } else {
            Dsp.percentile(active.toDoubleArray(), BASELINE_PERCENTILE / 100.0)
        }.coerceIn(0.0, 0.95)
        val span = 1.0 - baseline
        for (i in presence.indices) {
            if (i >= n) {
                out[i] = 0f
                continue
            }
            val level = midBandRmsDb[i]
            if (!level.isFinite() || level <= SILENCE_GATE_DBFS) {
                out[i] = 0f
                continue
            }
            val p = if (presence[i].isFinite()) presence[i].toDouble() else 0.0
            out[i] = ((p - baseline) / span).coerceIn(0.0, 1.0).toFloat()
        }
        return out
    }

    /**
     * Stem-truth vocal envelope: true frame-level Vocal-to-Mix energy Ratio
     * from a separated vocal stem, so exact millisecond onsets/offsets can
     * override Syvenu estimates when SCNet/Turbo stems are available.
     *
     * The activation logistic matches the app's boundary SCNet pass
     * (`1 / (1 + e^(-0.35 * (vmrDb + 14)))`, hard 0 below a 0.005 vocal RMS).
     */
    fun computeStemVmrEnvelope(
        vocalStemPcm: FloatArray,
        mixPcm: FloatArray,
        sampleRate: Int,
        fps: Int = FRAME_RATE,
    ): StemVmrEnvelope {
        if (vocalStemPcm.isEmpty() || mixPcm.isEmpty() || sampleRate <= 0 || fps <= 0) {
            return StemVmrEnvelope(0L, 1000.0 / FRAME_RATE, FloatArray(0), FloatArray(0))
        }
        val frames = kotlin.math.max(1L, (kotlin.math.min(vocalStemPcm.size, mixPcm.size).toLong() * fps + sampleRate - 1) / sampleRate).toInt()
        val frameSamples = sampleRate / fps
        val vmr = FloatArray(frames)
        val activation = FloatArray(frames)
        for (i in 0 until frames) {
            val from = i * frameSamples
            val until = kotlin.math.min(from + frameSamples, kotlin.math.min(vocalStemPcm.size, mixPcm.size))
            if (until <= from) break
            val vocalRms = Dsp.rms(vocalStemPcm, from, until)
            val mixRms = Dsp.rms(mixPcm, from, until)
            val db = if (vocalRms < 0.005) {
                -90.0
            } else {
                20.0 * log10(vocalRms / (mixRms + 1e-4))
            }
            vmr[i] = db.toFloat()
            activation[i] = if (vocalRms < 0.005) {
                0f
            } else {
                (1.0 / (1.0 + exp(-0.35 * (db + 14.0)))).toFloat()
            }
        }
        return StemVmrEnvelope(0L, 1000.0 / fps, vmr, activation)
    }

    /**
     * Quiet pockets in a vocal stem or in a `250 Hz – 4 kHz` vocal guide.
     * A pocket lasts at least [minGapMs] and sits [dropBelowLocalPeakDb] below
     * the local vocal peak, so a cut can land in the breath instead of a word.
     */
    fun detectBreathPockets(
        pcmMono: FloatArray,
        sampleRate: Int,
        minGapMs: Int = 40,
        dropBelowLocalPeakDb: Double = 15.0,
    ): List<TimeRangeMs> {
        if (pcmMono.isEmpty() || sampleRate <= 0 || minGapMs <= 0) return emptyList()
        val fps = 100
        val db = midBandRmsDb(pcmMono, sampleRate, fps)
        if (db.isEmpty()) return emptyList()
        val frameMs = 1000.0 / fps
        val localFrames = (2_000.0 / frameMs).roundToInt().coerceAtLeast(1)
        val minFrames = max(1, (minGapMs / frameMs).roundToInt())
        val pockets = ArrayList<TimeRangeMs>()
        var runStart = -1
        for (index in db.indices) {
            val from = max(0, index - localFrames)
            val until = min(db.size - 1, index + localFrames)
            var peak = -120.0
            for (look in from..until) if (db[look] > peak) peak = db[look].toDouble()
            val quiet = peak > SILENCE_GATE_DBFS && db[index] <= peak - dropBelowLocalPeakDb
            if (quiet && runStart < 0) runStart = index
            if ((!quiet || index == db.lastIndex) && runStart >= 0) {
                val endFrame = if (quiet && index == db.lastIndex) index + 1 else index
                if (endFrame - runStart >= minFrames) {
                    val startMs = (runStart * frameMs).roundToLong()
                    val endMs = (endFrame * frameMs).roundToLong()
                    if (endMs - startMs >= minGapMs) pockets += TimeRangeMs(startMs, endMs)
                }
                runStart = -1
            }
        }
        return pockets
    }

    /** Word-synced intervals. Each span is one sung word, so a boundary is never mid-word. */
    fun phraseSpansFromWords(wordStartEndMs: List<Pair<Long, Long>>): List<LyricPhraseSpan> =
        wordStartEndMs.mapNotNull { (start, end) ->
            val safeStart = start.coerceAtLeast(0L)
            val safeEnd = max(safeStart, end)
            if (safeEnd > safeStart) LyricPhraseSpan(safeStart, safeEnd) else null
        }

    /** Line starts become spans that end at the next line (or [trackDurationMs]). */
    fun phraseSpansFromLineStarts(lineStartsMs: List<Long>, trackDurationMs: Long): List<LyricPhraseSpan> {
        if (lineStartsMs.isEmpty()) return emptyList()
        val starts = lineStartsMs.filter { it >= 0L }.distinct().sorted()
        return starts.mapIndexed { index, start ->
            val end = when {
                index + 1 < starts.size -> max(start, starts[index + 1])
                trackDurationMs > start -> trackDurationMs
                else -> start + 5_000L
            }
            LyricPhraseSpan(start, end)
        }.filter { it.endMs > it.startMs }
    }

    /** Breath pocket whose start is closest to [edgeMs], within [radiusMs]. */
    fun nearestBreathPocket(edgeMs: Long, pockets: List<TimeRangeMs>, radiusMs: Long = 450L): TimeRangeMs? =
        pockets.filter { pocket ->
            abs(pocket.startMs - edgeMs) <= radiusMs ||
                abs(pocket.endMs - edgeMs) <= radiusMs ||
                edgeMs in pocket.startMs..pocket.endMs
        }.minByOrNull { abs(it.startMs - edgeMs) }

    /**
     * Parses an LRC file into sung line intervals `[lineStartMs, lineEndMs)`.
     *
     * Supports multiple timestamps per line, the `[offset:±ms]` tag, and
     * `mm:ss`, `mm:ss.xx`, `mm:ss.xxx` and `mm:ss:ff` stamps. A line's span
     * ends where the next timestamped line begins (or at [trackDurationMs];
     * the final line defaults to 5 s when the duration is unknown).
     */
    fun parseLrcPhraseSpans(lrcText: String, trackDurationMs: Long): List<LyricPhraseSpan> {
        if (lrcText.isBlank()) return emptyList()
        val stamp = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
        var offsetMs = 0L
        val events = ArrayList<Pair<Long, String>>() // timeMs -> line text
        for (rawLine in lrcText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val offset = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE).find(line)
            if (offset != null) {
                offsetMs = offset.groupValues[1].toLongOrNull() ?: 0L
                continue
            }
            val matches = stamp.findAll(line).toList()
            if (matches.isEmpty()) continue // metadata like [ti:...] or plain text
            val text = line.substring(matches.last().range.last + 1).trim()
            if (text.isEmpty()) continue // empty line = instrumental gap, not a sung span
            for (match in matches) {
                val minutes = match.groupValues[1].toLongOrNull() ?: continue
                val seconds = match.groupValues[2].toLongOrNull() ?: continue
                val fractionDigits = match.groupValues[3]
                val fractionMs = when {
                    fractionDigits.isEmpty() -> 0L
                    fractionDigits.length <= 2 -> (fractionDigits.toLongOrNull() ?: 0L) * 10L // hundredths
                    else -> fractionDigits.take(3).toLongOrNull() ?: 0L // milliseconds
                }
                val timeMs = (minutes * 60_000L + seconds * 1_000L + fractionMs) + offsetMs
                if (timeMs >= 0L) events += timeMs to text
            }
        }
        if (events.isEmpty()) return emptyList()
        events.sortBy { it.first }
        val spans = ArrayList<LyricPhraseSpan>(events.size)
        val defaultLineMs = 5_000L
        for ((index, event) in events.withIndex()) {
            val startMs = event.first
            val endMs = when {
                index + 1 < events.size -> kotlin.math.max(startMs, events[index + 1].first)
                trackDurationMs > startMs -> trackDurationMs
                else -> startMs + defaultLineMs
            }
            if (endMs > startMs) spans += LyricPhraseSpan(startMs, endMs)
        }
        return spans
    }

    /**
     * Phrase-end resolution for a candidate exit [exitMs].
     *
     * The exit is blocked when it falls inside an active lyric span or inside
     * sustained calibrated vocal activity (probability above
     * [presenceThreshold] for more than [SUSTAIN_MS]). When blocked,
     * `phraseFinishMs = min(lyricLineEndMs, vocalDropBelowThresholdMs) + 350L`
     * and the advice is to shift the exit to the next clean boundary within
     * ±4 bars ([barMs]) — from [phraseBoundariesMs] when the caller has a
     * boundary grid, else derived from the bar grid — or, when no clean
     * boundary is in reach, to trigger a GracefulRelease v2 instead.
     */
    fun resolveVocalPhraseFinishMs(
        exitMs: Long,
        lyricSpans: List<LyricPhraseSpan>,
        vocalPresence50fps: List<Float> = emptyList(),
        presenceThreshold: Float = 0.5f,
        barMs: Long = 2_000L,
        phraseBoundariesMs: List<Long> = emptyList(),
        breathPocketsMs: List<TimeRangeMs> = emptyList(),
    ): VocalPhraseResolution {
        val activeLyric = lyricSpans.firstOrNull { it.contains(exitMs) }
        val vocalEnd = vocalDropBelowThresholdMs(exitMs, vocalPresence50fps, presenceThreshold)
        val blocked = activeLyric != null || vocalEnd != null
        if (!blocked) {
            return VocalPhraseResolution(
                exitBlocked = false,
                phraseFinishMs = null,
                advice = PhraseExitAdvice.EXIT_AS_PLANNED,
                nextCleanBoundaryMs = null,
            )
        }
        val lyricEnd = activeLyric?.endMs
        val rawFinish = listOfNotNull(lyricEnd, vocalEnd).minOrNull() ?: exitMs
        val finishEdge = lyricEnd ?: rawFinish
        val finishPocket = nearestBreathPocket(finishEdge, breathPocketsMs)
        val phraseFinishMs = finishPocket?.startMs ?: (rawFinish + BREATH_TAIL_MS)
        val snappedEntryMs = activeLyric?.let { nearestBreathPocket(it.startMs, breathPocketsMs)?.startMs }
        val boundaries = if (phraseBoundariesMs.isNotEmpty()) {
            phraseBoundariesMs.filter { it >= phraseFinishMs && it <= phraseFinishMs + BOUNDARY_SEARCH_BARS * barMs }
                .sorted()
        } else {
            val firstBar = ((phraseFinishMs + barMs - 1) / barMs) * barMs
            val lastBar = phraseFinishMs + BOUNDARY_SEARCH_BARS * barMs
            (firstBar..lastBar step barMs).toList()
        }
        val nextBoundary = boundaries.firstOrNull()
        return VocalPhraseResolution(
            exitBlocked = true,
            phraseFinishMs = phraseFinishMs,
            advice = if (nextBoundary != null) {
                PhraseExitAdvice.SHIFT_TO_PHRASE_BOUNDARY
            } else {
                PhraseExitAdvice.GRACEFUL_RELEASE_V2
            },
            nextCleanBoundaryMs = nextBoundary,
            snappedEntryMs = snappedEntryMs,
        )
    }

    /**
     * First time at/after [exitMs] where the calibrated presence drops below
     * [threshold] and stays there for more than [SUSTAIN_MS]; null when the
     * vocal is not active (not sustained above threshold) at [exitMs], and the
     * evidence end when it never drops.
     */
    private fun vocalDropBelowThresholdMs(
        exitMs: Long,
        presence: List<Float>,
        threshold: Float,
    ): Long? {
        if (presence.isEmpty()) return null
        val frameMs = 1000.0 / FRAME_RATE
        val exitFrame = (exitMs / frameMs).toInt()
        if (exitFrame !in presence.indices) return null
        if (presence[exitFrame] < threshold) return null
        // Sustained above threshold: a contiguous run ending at the exit longer than SUSTAIN_MS.
        var runStart = exitFrame
        while (runStart > 0 && presence[runStart - 1] >= threshold) runStart--
        if ((exitFrame - runStart + 1) * frameMs < SUSTAIN_MS) return null
        // Find the drop: below threshold for > SUSTAIN_MS.
        var belowSince = -1
        for (i in exitFrame until presence.size) {
            if (presence[i] < threshold) {
                if (belowSince < 0) belowSince = i
                if ((i - belowSince + 1) * frameMs > SUSTAIN_MS) {
                    return (belowSince * frameMs).roundToLong()
                }
            } else {
                belowSince = -1
            }
        }
        // Held until the evidence runs out: the evidence end is the best known finish.
        return ((presence.size - 1) * frameMs).roundToLong()
    }
}
