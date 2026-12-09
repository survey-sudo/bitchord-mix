package com.music.bitchord.playback.smart

import android.content.ContentResolver
import android.media.MediaDataSource
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.AudioCache
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Cached prefix size, in bytes, at the last head attempt on a specific rendition.
 */
internal data class HeadAttempt(val bytes: Long, val modelGeneration: Long, val sourceEpoch: Long = 0L)

/**
 * Where a whole-track or loop pass reads its audio from, and the retry bookkeeping key.
 *
 * Two kinds of copy exist: a cached stream [rendition] (chosen between by duration checks and
 * discardable when undecodable), a local file, or an on-demand loop stream (both have
 * [rendition] null).
 */
@UnstableApi
internal class AudioCopy(
    val key: String,
    val rendition: AudioCache.Rendition?,
    /** Frozen for this selected copy; loop-only copies may have no producer metadata. */
    val provenance: TrackAnalysisProvenance = TrackAnalysisProvenance.UNKNOWN,
    val open: () -> MediaDataSource?,
)

/**
 * Head-first pass gating, opening-window analysis, and rendition selection helpers extracted
 * from [TrackAnalyzer] (M9 slice T-3).
 */
@UnstableApi
internal class HeadAnalyzer(
    private val cache: AudioCache,
    private val resolver: () -> ContentResolver,
    private val badRenditions: MutableSet<String>,
    private val isStopped: () -> Boolean,
    private val playbackFirst: () -> Unit,
    private val analysisUriFor: (String, Uri) -> Uri?,
    private val captureProvenance: (String, Uri, AudioCache.Rendition?) -> TrackAnalysisProvenance,
    private val analyzeMonoWindow: (
        openSource: () -> MediaDataSource?,
        startSeconds: Double,
        endSeconds: Double,
        deriveFeatures: Boolean,
        includeVocals: Boolean,
        timings: AnalysisStageTimings,
    ) -> AnalysisRegion?,
) {
    /**
     * Cached prefix size, in bytes, at the last head attempt on each
     * *rendition*. See [headWorthTrying].
     *
     * Keyed by rendition rather than by track because the growth guard is
     * asking "have I already decoded roughly this much of this copy", and a
     * track can move between copies: a first attempt on a half-cached lossless
     * rendition recorded six megabytes, and a much lighter Opus head arriving
     * afterwards — the one that would actually have produced a result — was then
     * refused for being smaller than a number belonging to a different file.
     */
    val headAttempts = ConcurrentHashMap<String, HeadAttempt>()
    private val renditionVersions = ConcurrentHashMap<String, String>()

    /** A verdict belongs to the actual cached span files, not a key retained until force-close. */
    fun availableRenditions(uri: Uri): List<AudioCache.Rendition> = cache.renditionsOf(uri)
        .filter { AutomixAnalysisSource.isCanonicalYouTubeRendition(uri.getQueryParameter("v"), it.key) }
        .filter { rendition ->
            val version = cache.renditionSourceVersion(rendition)
            val previous = renditionVersions.put(rendition.key, version)
            if (previous != null && previous != version) {
                if (badRenditions.remove(rendition.key)) headAttempts.remove(rendition.key)
            }
            rendition.key !in badRenditions
        }

    /**
     * Track-and-rendition pairs that have already reported waiting for a head,
     * so the tick doesn't spam. Not keyed by track alone: a track that gains a
     * second copy of itself is in a genuinely new situation, and the first
     * version of this hid exactly that.
     */
    private val headSkipLogged = ConcurrentHashMap.newKeySet<String>()

    /**
     * Whether enough of [uri]'s head is on disk to be worth a decode, claiming
     * the attempt if so.
     *
     * The byte threshold is derived from the rendition's own average bitrate
     * where the duration is known, because "30 seconds of audio" is a wildly
     * different number of bytes at 96 kbps and at lossless.
     * [HEAD_BYTES_MARGIN] covers the container header and the fact that a
     * track's opening is rarely at its own average bitrate.
     *
     * Where the duration isn't known — which is the common case, since callers
     * request analysis before anything has read the container — the estimate is
     * unavailable and [MIN_HEAD_BYTES] stands in. That is about 30 s of a
     * typical stream but only a few seconds of lossless, so a single attempt
     * gated on it would be spent on too little audio for exactly the tracks
     * that carry the most bytes per second.
     *
     * Hence retrying on growth rather than attempting once: an attempt is
     * allowed again only when the cached prefix has [HEAD_RETRY_GROWTH]-fold
     * grown since the last one. A track therefore gets a handful of tries
     * spread across its download instead of either one try or one per tick.
     */
    fun headWorthTrying(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
    ): AudioCache.Rendition? {
        // Across every rendition of the recording, not just the one the player
        // happens to be on. The same track can be part-downloaded under a
        // sibling cache key, and the live URI's own copy is frequently the one
        // holding nothing — a track that reported six megabytes cached twenty
        // minutes earlier reported zero here, because the question was being
        // asked of the wrong copy of it.
        val candidate = availableRenditions(uri)
            .filter { it.cachedPrefix > 0L }
            // The growth guard, applied as a filter rather than to the winner.
            // Applied afterwards it did not skip a copy, it ended the search: the
            // single best candidate was chosen, refused for not having grown, and
            // the second-best — frequently the one that would have worked — was
            // never reached. A track therefore got exactly one head attempt ever,
            // against whichever copy of it happened to rank highest at the time.
            .filter { rendition ->
                val previous = headAttempts[rendition.key] ?: return@filter true
                previous.modelGeneration != AutomixModels.availabilityGeneration.value ||
                    previous.sourceEpoch != cache.renditionEpoch(rendition) ||
                    rendition.cachedPrefix >= previous.bytes * HEAD_RETRY_GROWTH
            }
            // Most *audio*, not most bytes: renditions differ in bitrate, so the
            // largest prefix is not necessarily the longest playable head.
            .maxByOrNull { headSecondsOf(it, durationSeconds) }
            ?: return null

        val prefix = candidate.cachedPrefix
        val total = candidate.contentLength
        val needed = if (durationSeconds.isFinite() && durationSeconds > MIN_HEAD_SECONDS && total > 0) {
            val bytesPerSecond = total / durationSeconds
            // Sized to [MIN_HEAD_SECONDS] — the shortest decode [analyzeHead]
            // will accept — not to the model's full window. Gating on the full
            // window meant demanding two and a half times the input the analysis
            // would actually settle for: a lossless rendition needs nine
            // megabytes on disk for thirty seconds of audio, and a track sitting
            // at six was refused outright despite holding twice what was needed
            // to produce a result. Whatever *is* cached still gets decoded — the
            // read simply runs out — so a larger prefix is used when there is
            // one, and [HEAD_RETRY_GROWTH] comes back for a better look as the
            // rest arrives.
            (MIN_HEAD_SECONDS * bytesPerSecond * HEAD_BYTES_MARGIN).toLong()
                .coerceAtLeast(MIN_HEAD_BYTES)
                .coerceAtMost(total)
        } else {
            MIN_HEAD_BYTES
        }
        if (prefix < needed) {
            // Once per track, not per tick: a head pass that never fires is
            // invisible otherwise, which is exactly how the first version of
            // this shipped doing nothing at all.
            if (headSkipLogged.add("$trackId@${candidate.key}")) {
                Log.d(
                    TAG,
                    "Head pass for $trackId waiting: ${prefix / 1024}kB cached of " +
                        "${needed / 1024}kB needed (rendition ${candidate.key})",
                )
            }
            return null
        }

        headAttempts[candidate.key] = HeadAttempt(prefix, AutomixModels.availabilityGeneration.value, cache.renditionEpoch(candidate))
        return candidate
    }

    /**
     * Roughly how many seconds of audio a rendition's cached prefix holds.
     */
    private fun headSecondsOf(rendition: AudioCache.Rendition, durationSeconds: Double): Double =
        if (rendition.contentLength > 0 && durationSeconds.isFinite() && durationSeconds > 0) {
            rendition.cachedPrefix * durationSeconds / rendition.contentLength
        } else {
            rendition.cachedPrefix / ASSUMED_BYTES_PER_SECOND
        }

    /**
     * The opening window only: a beat grid, and nothing that would need the rest
     * of the file.
     *
     * Runs [TrackFeatures] over the head, but copies across only the fields
     * that describe an *entry*: where the file starts making sound, the pickup,
     * the end of the intro, and the mix-in candidates.
     */
    fun analyzeHead(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
        rendition: AudioCache.Rendition,
    ): TrackAnalysis? {
        val started = SystemClock.elapsedRealtime()
        val timings = AnalysisStageTimings(trackId)
        val provenance = captureProvenance(trackId, uri, rendition)
        fun openSource(): MediaDataSource? = cache.renditionDataSource(uri, rendition)

        // Same guard the whole-track pass applies, for the same reason: a
        // sibling rendition can be a different cut, and a beat grid borrowed
        // across that would put every anchor seconds out.
        val expected = durationSeconds.takeIf { it.isFinite() && it > 0 }
        if (expected != null && rendition.key != cache.cacheKeyOf(uri)) {
            val length = openSource()?.use(AudioDecoder::containerDurationSeconds)
            if (length == null || length <= 0) {
                Log.d(TAG, "Head rendition ${rendition.key} for $trackId has no readable duration yet")
                return null
            }
            if (abs(length - expected) > RENDITION_DURATION_TOLERANCE) {
                Log.d(
                    TAG,
                    "Head rendition ${rendition.key} rejected for $trackId: " +
                        "${"%.1f".format(Locale.ROOT, length)}s against ${"%.1f".format(Locale.ROOT, expected)}s expected",
                )
                badRenditions.add(rendition.key)
                return null
            }
        }

        playbackFirst()
        val window = BeatTracker.WINDOW_SECONDS
        val head = analyzeMonoWindow(::openSource, 0.0, window, true, false, timings)
            ?: run {
                if (isStopped()) return null
                Log.d(TAG, "Head pass for $trackId could not decode rendition ${rendition.key}")
                return null
            }
        if (head.seconds < MIN_HEAD_SECONDS) {
            Log.d(TAG, "Head pass for $trackId decoded only ${"%.1f".format(Locale.ROOT, head.seconds)}s; too short")
            return null
        }
        val grid = head.grid
        val entry = head.features
        if (grid == null && entry == null) {
            Log.d(TAG, "Head pass for $trackId produced nothing usable")
            return null
        }

        Log.d(
            TAG,
            "Analysed head of $trackId: bpm=${grid?.bpm ?: entry?.bpm} " +
                "conf=${grid?.beatConfidence ?: entry?.beatConfidence} " +
                "audibleStart=${entry?.audibleStartTime} pickup=${entry?.pickupTime} " +
                "introEnd=${entry?.introEndTime} mixInCandidates=${entry?.mixInCandidates?.size ?: 0} " +
                "over ${"%.1f".format(Locale.ROOT, head.seconds)}s",
        )

        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = durationSeconds,
            quality = TrackAnalysis.QUALITY_HEAD,
            bpm = grid?.bpm ?: entry?.bpm ?: 0.0,
            beatInterval = grid?.beatInterval ?: entry?.beatInterval ?: 0.0,
            beatConfidence = grid?.beatConfidence ?: entry?.beatConfidence ?: 0.0,
            downbeats = grid?.downbeats ?: entry?.downbeats.orEmpty(),
            firstBeat = grid?.firstBeat ?: entry?.firstBeat ?: 0.0,
            key = entry?.key.orEmpty(),
            keyConfidence = entry?.keyConfidence ?: 0.0,
            audibleStartTime = entry?.audibleStartTime,
            pickupTime = entry?.pickupTime,
            introEndTime = entry?.introEndTime ?: 0.0,
            mixInTime = entry?.mixInTime ?: 0.0,
            mixInCandidates = entry?.mixInCandidates.orEmpty(),
            headBeats = grid?.let { BeatSide(it.beats, it.downbeats, it.bpm, it.beatConfidence, it.beatsPerBar) },
            levelWindows = listOfNotNull(head.levelWindow),
            provenance = provenance,
            beatsPerBar = grid?.beatsPerBar ?: 4,
        )
        timings.log(trackId, "HEAD_TAIL", totalMs = SystemClock.elapsedRealtime() - started)
        return analysis
    }

    /**
     * Picks which rendition of [uri]'s recording to analyse: the lightest one
     * that is both complete and the same cut as the track being played.
     */
    fun chooseRendition(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
    ): AudioCache.Rendition? {
        val complete = availableRenditions(uri).filter { it.isComplete }
        if (complete.isEmpty()) return null

        val expected = durationSeconds.takeIf { it.isFinite() && it > 0 }
        // Without a length to check a sibling against, sharing would be a guess,
        // so only the rendition actually being played can be trusted.
        if (expected == null) {
            val own = cache.cacheKeyOf(uri)
            complete.firstOrNull { it.key == own }?.let { return it }
            return complete.singleOrNull()?.also {
                Log.d(
                    TAG,
                    "Analysing $trackId from its only cached rendition ${it.key}; " +
                        "no duration to check it against",
                )
            }
        }

        for (candidate in complete) {
            val length = cache.renditionDataSource(uri, candidate)
                .use(AudioDecoder::containerDurationSeconds)
            if (length == null || length <= 0) {
                // A failed MediaExtractor probe is not evidence of corrupt bytes. In
                // particular, resource pressure while stems run must not blacklist an
                // otherwise complete copy for the rest of this process.
                continue
            }
            if (abs(length - expected) > RENDITION_DURATION_TOLERANCE) {
                Log.d(
                    TAG,
                    "Rendition ${candidate.key} rejected for $trackId: " +
                        "${"%.1f".format(Locale.ROOT, length)}s against ${"%.1f".format(Locale.ROOT, expected)}s expected",
                )
                badRenditions.add(candidate.key)
                continue
            }
            if (candidate.key != cache.cacheKeyOf(uri)) {
                Log.d(
                    TAG,
                    "Analysing $trackId from lighter rendition ${candidate.key} " +
                        "(${candidate.contentLength / 1024}kB)",
                )
            }
            return candidate
        }
        return null
    }

    /** Which copy of [trackId]'s audio to read, or null when there isn't a usable one yet. */
    fun copyToRead(trackId: String, uri: Uri, durationSeconds: Double): AudioCopy? {
        if (LocalAudioSource.isLocal(uri)) {
            return AudioCopy(
                key = uri.toString(), rendition = null, provenance = captureProvenance(trackId, uri, null),
            ) { LocalAudioSource.open(resolver(), uri) }
        }
        val rendition = chooseRendition(trackId, uri, durationSeconds) ?: return null
        return AudioCopy(
            key = rendition.key, rendition = rendition, provenance = captureProvenance(trackId, uri, rendition),
        ) { cache.renditionDataSource(uri, rendition) }
    }

    /** Loop reads may fetch cache holes, unlike the deliberately cache-only analysis reader. */
    fun streamingCopyForLoop(trackId: String, uri: Uri): AudioCopy? {
        if (LocalAudioSource.isLocal(uri)) return null
        val sourceUri = analysisUriFor(trackId, uri) ?: uri
        val videoId = sourceUri.getQueryParameter("v")
        val key = videoId ?: cache.cacheKeyOf(sourceUri)
        // A bad cached file is not evidence against a fresh canonical upstream. Do not
        // veto recovery using the very cache verdict this alternate reader must escape.
        return AudioCopy(key = key, rendition = null) { cache.loopMediaDataSource(sourceUri) }
    }

    /** Clears head-pass throttling caches on analyzer release. */
    fun clear() {
        headAttempts.clear()
        headSkipLogged.clear()
        renditionVersions.clear()
    }

    private companion object {
        const val TAG = "BitChordTrackAnalyzer"
        const val HEAD_BYTES_MARGIN = 1.35
        const val MIN_HEAD_BYTES = 256L * 1024L
        const val RENDITION_DURATION_TOLERANCE = 1.0
        const val ASSUMED_BYTES_PER_SECOND = 20_000.0
        const val MIN_HEAD_SECONDS = 12.0
        const val HEAD_RETRY_GROWTH = 2
    }
}
