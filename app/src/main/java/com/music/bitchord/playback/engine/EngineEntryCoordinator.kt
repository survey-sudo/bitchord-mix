package com.music.bitchord.playback.engine

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.playback.audio.DspChain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Takes over an item ExoPlayer is already audibly playing without cutting the music: builds and
 * pre-warms a paused [EnginePlayer] at volume 0 while ExoPlayer keeps playing and keeps its own audio
 * focus handling, aligns its position silently, then crossfades over a short equal-power [rampSteps]
 * × [rampStepMs] window and swaps session ownership in one main-thread [commit]. ExoPlayer only gives
 * up its focus handling around the engine's own focus request and gets it back in every exit; its
 * becoming-noisy handling is never disabled (the broadcast cannot be replayed, so disabling it let
 * music move to the loudspeaker on unplug). On a focus loss the engine hears first, abort cleanup
 * pauses ExoPlayer before its handling returns (so Media3 makes no fresh focus request over the
 * other app) and the caller resumes it only on a real gain.
 * Every failure or cancellation before commit leaves ExoPlayer playing with its volume restored,
 * unless a focus/noisy loss has paused both players.
 */
internal class EngineMidSongSwitch(
    private val checkStillValid: (ExoPlayer, MediaItem) -> Boolean,
    private val makeEngine: (
        fallback: (Int, Long, String?, Boolean) -> Unit,
        boundaryFallback: (Int, Long, String?, Boolean, Boolean) -> Unit,
    ) -> Pair<EnginePlayer, DspChain>,
    private val rememberLengths: (EnginePlayer, ExoPlayer) -> Unit,
    private val onFallback: (Int, Long, String?, Boolean) -> Unit,
    private val onBoundaryFallback: (Int, Long, String?, Boolean, Boolean) -> Unit,
    /** Returns true when ownership actually transferred; false means nothing was mutated and the switch must clean up. */
    private val commit: (EnginePlayer, DspChain, ExoPlayer, Float) -> Boolean,
    private val prewarmTimeoutMs: Long = 20_000L,
    private val primeTimeoutMs: Long = 1_500L,
    private val alignAttempts: Int = 12,
    private val positionToleranceMs: Long = 20L,
    /** Inner target of the first attempts; [positionToleranceMs] is what the later ones accept. */
    private val alignTightToleranceMs: Long = 8L,
    /**
     * What ExoPlayer sounds at a nanoTime instant, in ms of the song. Its plain position stands
     * still for up to a second, so production extrapolates its sink reading to the given instant;
     * alignment evaluates both players at the engine reading's instant (see [heardOffsetMs]).
     */
    private val exoHeardMs: (ExoPlayer, Long) -> Double = { exo, _ -> exo.currentPosition.toDouble() },
    private val rampSteps: Int = 5,
    private val rampStepMs: Long = 5L,
    private val minRemainingMs: Long = 20_000L,
    private val setExoFocusHandling: (Boolean) -> Unit = {},
    /** Called just before the missed-loss cleanup pause, so the service can mark it a focus loss. */
    private val onMissedFocusLossPause: () -> Unit = {},
    /** Called with the engine's focus when its registered request is kept alive for resume-on-gain. */
    private val onFocusHandedOff: (EngineFocus) -> Unit = {},
    private val configureDsp: (DspChain) -> Unit = {},
    private val seekEpoch: () -> Long = { 0L },
    /** Live "pause after this track" state, read at commit: flips during the pending switch never reach the new engine through any other path. */
    private val stopAfterTrackPending: () -> Boolean = { false },
) {

    /** What the last [switch] measured while aligning: engine minus ExoPlayer in ms, one per attempt. For telemetry. */
    var alignment: String? = null
        private set

    /** Returns null when the engine took over, or a short refusal code otherwise. */
    suspend fun switch(exo: ExoPlayer, item: MediaItem): String? {
        var committedNow = false
        var prewarmFailed = false
        var rampStarted = false
        var exoFocusHandedOff = false
        val startSeekEpoch = seekEpoch()
        // Refreshed at ramp start: prewarm can take seconds, during which the user may change the
        // volume (or a cancelled previous switch may still be restoring it). The ramp, the commit
        // and an abort restore must all use the volume Exo has when the ramp actually begins.
        var exoVolume = exo.volume
        val wrappedFallback: (Int, Long, String?, Boolean) -> Unit = { i, ms, id, failed ->
            if (committedNow) onFallback(i, ms, id, failed) else prewarmFailed = true
        }
        val wrappedBoundary: (Int, Long, String?, Boolean, Boolean) -> Unit = { i, ms, id, failed, ended ->
            if (committedNow) onBoundaryFallback(i, ms, id, failed, ended) else prewarmFailed = true
        }
        val (next, dsp) = makeEngine(wrappedFallback, wrappedBoundary)
        val stopAfterAtStart = stopAfterTrackPending()
        try {
            if (!hasMidSongTimeLeft(exo, minRemainingMs)) return "near_song_end"
            next.repeatMode = exo.repeatMode
            next.volume = 0f
            next.playWhenReady = false
            configureDsp(dsp)
            rememberLengths(next, exo)
            next.setMediaItems(queueOf(exo), exo.currentMediaItemIndex, exo.currentPosition)
            next.prepare()

            // Stall deadline, not a total deadline: a slow stream may need far longer than
            // [prewarmTimeoutMs] to decode the whole tape, but while frames keep arriving the
            // wait continues. Only a real stall (no progress for the whole window) times out.
            var lastWritten = next.tapeDecodeWrittenFrames
            var lastProgressMs = System.currentTimeMillis()
            while (!next.prewarmSettled && !prewarmFailed) {
                if (!hasMidSongTimeLeft(exo, minRemainingMs)) return "near_song_end"
                if (!valid(exo, item, startSeekEpoch)) return "no_longer_valid"
                val nowMs = System.currentTimeMillis()
                val written = next.tapeDecodeWrittenFrames
                if (written != lastWritten) { lastWritten = written; lastProgressMs = nowMs }
                val remaining = prewarmTimeoutMs - (nowMs - lastProgressMs)
                if (remaining <= 0L) return "prewarm_timeout"
                if (!waitForSignal(remaining, next, exo) {
                        next.prewarmSettled || prewarmFailed || !valid(exo, item, startSeekEpoch) ||
                            next.tapeDecodeWrittenFrames != lastWritten
                    }
                ) return "prewarm_timeout"
            }
            if (prewarmFailed) return "engine_gave_up"
            if (!valid(exo, item, startSeekEpoch)) return "no_longer_valid"
            if (!hasMidSongTimeLeft(exo, minRemainingMs)) return "near_song_end"
            if (!syncQueueTail(next, exo)) return "queue_changed"

            setExoFocusHandling(false)
            exoFocusHandedOff = true
            if (!next.acquireFocus()) return "focus_unavailable"
            next.playWhenReady = true
            val primeStart = next.rawPositionMs
            val primeDeadline = System.currentTimeMillis() + primeTimeoutMs
            var primed = true
            while (next.rawPositionMs <= primeStart && !prewarmFailed) {
                if (!valid(exo, item, startSeekEpoch) || !next.isPlaying || System.currentTimeMillis() >= primeDeadline) {
                    primed = false
                    break
                }
                waitForSignal(5L, next, exo) {
                    !valid(exo, item, startSeekEpoch) || prewarmFailed || next.rawPositionMs > primeStart
                }
            }
            if (!primed) {
                return when {
                    prewarmFailed -> "engine_gave_up"
                    !next.playWhenReady -> "focus_lost"
                    !next.isPlaying || !valid(exo, item, startSeekEpoch) -> "no_longer_valid"
                    else -> "engine_did_not_start"
                }
            }

            // Let the output latency converge over a continuous-play stretch (the engine is
            // silent at this stage; ExoPlayer keeps sounding). Head-minus-heard opens up to
            // the true latency as the head runs past the post-flush backlog. 'Stable' only
            // counts for timestamp-based estimates: the fallback estimate is constant by
            // construction and would always look stable while timestamps are still coming.
            // Otherwise wait for 500 ms of output (Media3's timestamp patience), then proceed
            // on the reported/HAL fallback either way.
            var lastEstMs = -1L
            var stableSinceMs = System.currentTimeMillis()
            val stretchDeadline = System.currentTimeMillis() + maxOf(primeTimeoutMs * 2, 10_000L)
            while (System.currentTimeMillis() < stretchDeadline) {
                if (prewarmFailed || !next.isPlaying || !valid(exo, item, startSeekEpoch)) break
                val nowMs = System.currentTimeMillis()
                val estNow = next.outputLatencyMs
                if (estNow != lastEstMs) { lastEstMs = estNow; stableSinceMs = nowMs }
                if (next.outputStretchFrames >= OutputBuffering.LATENCY_STRETCH_FRAMES) break
                if (next.outputLatencyFromTimestamp &&
                    next.outputStretchFrames >= OutputBuffering.LATENCY_SAMPLE_FRAMES &&
                    nowMs - stableSinceMs >= 100L) break
                waitForSignal(25L, next, exo) {
                    next.outputLatencyMs != lastEstMs || prewarmFailed || !next.isPlaying ||
                        !valid(exo, item, startSeekEpoch)
                }
            }
            // ExoPlayer reports the heard position (timestamp/latency compensated), so the
            // engine's raw head must aim this far ahead of it, or every takeover repeats the
            // output latency. Measured on raw-vs-heard offset below: heard offset = raw - estimate.
            val latencyEstimateMs = next.outputLatencyMs.coerceIn(0L, 400L)

            // Compare what both players sound, never the playback head: see [EnginePlayer.heardReading].
            // Every seek aims ahead of ExoPlayer by the time the engine needs to sound again. The first aim is
            // a guess; each landing shows how far off it was, and the next aim takes that out.
            // A landed seek is not yet a sounding engine: the writer must still prime the device buffer
            // (~0.49 s of frames), during which the clock stands exactly at the target. Accepting that
            // stationary reading would ramp Exo out into silence, so an offset only counts once the engine
            // has played on ([heardOffsetMs]).
            var aheadMs = SEEK_ADVANCE_GUESS_MS + latencyEstimateMs
            var aligned = false
            var clockMoving = true // the prime loop above already proved real movement
            val offsets = ArrayList<Long>()
            fun stopped() = prewarmFailed || !next.isPlaying || !valid(exo, item, startSeekEpoch)
            for (attempt in 0 until alignAttempts) {
                if (stopped()) break
                if (!hasMidSongTimeLeft(exo, minRemainingMs)) return "near_song_end"
                val offset = heardOffsetMs(next, exo, ::stopped)
                if (offset == null) { clockMoving = false; break }
                offsets += offset
                if (abs(offset) <= (if (attempt < TIGHT_ALIGN_ATTEMPTS) alignTightToleranceMs else positionToleranceMs)) {
                    aligned = true
                    break
                }
                if (attempt == alignAttempts - 1) break
                // The first offset is from before any seek and says nothing about the aim.
                if (attempt > 0) aheadMs = (aheadMs - offset).coerceIn(0L, MAX_SEEK_AHEAD_MS)
                val target = (exoHeardMs(exo, System.nanoTime()) + aheadMs).roundToLong().coerceAtLeast(0L)
                next.seekTo(next.currentMediaItemIndex, target)
                val landed = waitForSignal(primeTimeoutMs, next, exo) { next.prewarmSettled || stopped() }
                if (!landed) { clockMoving = false; break }
                val moved = waitForSignal(primeTimeoutMs, next, exo) { next.rawPositionMs > target || stopped() }
                clockMoving = moved && next.rawPositionMs > target
                if (!clockMoving) break
            }
            alignment = "offsets=$offsets ahead=$aheadMs latency=$latencyEstimateMs " +
                "timestamp=${next.outputLatencyFromTimestamp} moving=$clockMoving"
            if (!aligned) {
                return when {
                    prewarmFailed -> "engine_gave_up"
                    !next.playWhenReady -> "focus_lost"
                    !next.isPlaying || !valid(exo, item, startSeekEpoch) -> "no_longer_valid"
                    else -> "position_not_aligned"
                }
            }
            if (!valid(exo, item, startSeekEpoch) || !next.isPlaying || !clockMoving) return "no_longer_valid"
            if (!hasMidSongTimeLeft(exo, minRemainingMs)) return "near_song_end"
            if (!syncQueueTail(next, exo)) return "queue_changed"

            exoVolume = exo.volume
            rampStarted = true
            // A focus/noisy stop of the engine (its play intent cleared by its own listener)
            // during the ramp is a focus_lost abort, not a ramp fault: neither player may sound.
            fun rampAbort(): String =
                if (!prewarmFailed && !next.playWhenReady) "focus_lost" else "aborted_during_ramp"
            val steps = rampSteps.coerceAtLeast(1)
            for (i in 1..steps) {
                if (!valid(exo, item, startSeekEpoch) || !next.isPlaying || prewarmFailed) return rampAbort()
                // Linear (not equal-power): same song on both players, so gains must sum to
                // the slot exactly — sine/cosine overlap peaks at ~1.4x mid-ramp.
                val frac = i.toDouble() / steps
                next.volume = (exoVolume * frac).toFloat()
                exo.volume = (exoVolume * (1.0 - frac)).toFloat()
                if (i < steps && waitForSignal(rampStepMs, next, exo) { !valid(exo, item, startSeekEpoch) }) {
                    return rampAbort()
                }
            }
            if (waitForSignal(rampStepMs, next, exo) { !valid(exo, item, startSeekEpoch) }) {
                return rampAbort()
            }
            if (!valid(exo, item, startSeekEpoch) || !next.isPlaying || prewarmFailed) return rampAbort()
            if (!hasMidSongTimeLeft(exo, minRemainingMs)) return "near_song_end"
            // A queue/repeat edit during the ramp waits must reach the engine before it owns the
            // session; after commit the session queue edits would hit the engine directly instead.
            if (!syncQueueTail(next, exo)) return "queue_changed"
            next.repeatMode = exo.repeatMode
            val tookOwnership = try {
                commit(next, dsp, exo, exoVolume)
            } catch (t: Throwable) {
                // Commit is synchronous and (in production) assigns the engine as owner before any
                // step that can throw, so a throw here means ownership may already have moved:
                // never release the new owner in the finally below.
                committedNow = true
                throw t
            }
            if (!tookOwnership) return "commit_unavailable"
            committedNow = true
            // The sleep timer may have flipped while this switch was pending (the service
            // collector only reaches the installed engine, which did not exist yet): deliver
            // the current state now, before any armed mix can play — including a switch-off,
            // which must re-stage the next song the blocked stage() never prepared.
            if (stopAfterTrackPending()) {
                runCatching { next.onStopAfterTrackChanged(true) }
            } else if (stopAfterAtStart || next.stageBlockedBySleepTimer) {
                // Covers off->on->off during the takeover too: stage() was blocked by the
                // timer while it was on, so the next song was never prepared.
                runCatching { next.onStopAfterTrackChanged(false) }
            }
            return null
        } finally {
            // A focus/noisy loss the engine heard while Exo's handling was off: the engine's
            // play intent was cleared by its own listener while Exo kept sounding. Pause Exo
            // BEFORE its handling returns — with playWhenReady=false Media3 makes no fresh
            // GAIN request (which Android would grant over any holder except a call, and
            // answer DELAYED-but-playing during one). Resume happens only on a real gain: the
            // engine's already-registered request is kept alive and handed to the service,
            // never a new request over the other app. A permanent loss releases it and Exo
            // simply stays paused, as plain playback does.
            val missedFocusLoss = exoFocusHandedOff && !committedNow && !prewarmFailed &&
                !next.playWhenReady && exo.isPlaying &&
                exo.currentMediaItem?.mediaId == item.mediaId && seekEpoch() == startSeekEpoch
            if (missedFocusLoss) {
                next.handOffFocusForResume(
                    gain = { runCatching { exo.playWhenReady = true } },
                    lost = {},
                )?.let { handed -> onFocusHandedOff(handed) }
            }
            if (!committedNow) {
                if (rampStarted) runCatching { exo.volume = exoVolume }
                runCatching { next.playWhenReady = false }
                runCatching { next.release() }
            }
            if (missedFocusLoss) {
                onMissedFocusLossPause()
                runCatching { exo.pause() }
            }
            if (exoFocusHandedOff) runCatching { setExoFocusHandling(true) }
        }
    }

    /**
     * How far the engine sounds ahead of ExoPlayer, in ms. Measured on audio that has really sounded since the last
     * seek, so it waits out the output latency first. Null when it never gets that far.
     */
    private suspend fun heardOffsetMs(next: EnginePlayer, exo: ExoPlayer, stopped: () -> Boolean): Long? {
        // An output that gave timestamps before gives them again after a flush, only a little later.
        val awaitTimestamp = next.outputLatencyFromTimestamp
        fun usable(): EnginePlayer.HeardReading? = next.heardReading()?.takeIf {
            it.soundedFrames >= HEARD_SETTLE_FRAMES &&
                (it.fromTimestamp || !awaitTimestamp || it.soundedFrames >= OutputBuffering.LATENCY_STRETCH_FRAMES)
        }
        val seen = ArrayList<Double>()
        var fromTimestamp = false
        var firstSeenAt = 0L
        // A slow start or a long output delay is no failure: only an output that stops moving is.
        var stretch = -1L
        var lastMoveMs = System.currentTimeMillis()
        while (true) {
            if (stopped()) return null
            val nowMs = System.currentTimeMillis()
            val played = next.outputStretchFrames
            if (played != stretch) { stretch = played; lastMoveMs = nowMs }
            if (nowMs - lastMoveMs >= primeTimeoutMs || played > MAX_MEASURE_FRAMES) return null
            val reading = usable()
            if (reading != null) {
                // Both players at the engine presentation instant: the engine position there needs no
                // carry-forward, and ExoPlayer is evaluated for that same instant. Carrying the engine
                // to the read instant while ExoPlayer is read at another biases the offset by the gap
                // plus the presentation age, and that biased offset is what the ramp commits.
                val offset = reading.positionAtNanosMs - exoHeardMs(exo, reading.atNanos)
                if (reading.fromTimestamp != fromTimestamp) seen.clear()
                fromTimestamp = reading.fromTimestamp
                if (seen.isEmpty()) firstSeenAt = played
                seen += offset
                if (fromTimestamp && seen.size >= MIN_READINGS) {
                    seen.sort()
                    return seen[seen.size / 2].roundToLong()
                }
                // A stepped head is right just after each step and falls behind until the next: over
                // two steps, the furthest-ahead reading is the true one.
                if (!fromTimestamp && seen.size >= MIN_READINGS &&
                    played - firstSeenAt >= OutputBuffering.MAX_HEAD_STEP_FRAMES) return seen.max().roundToLong()
            }
            waitForSignal(8L, next, exo) { false }
        }
    }

    private companion object {
        /** A seek takes about this long to sound again; only the first aim uses it. */
        const val SEEK_ADVANCE_GUESS_MS = 25L
        const val MAX_SEEK_AHEAD_MS = 1_500L
        /** Attempts that ask for [alignTightToleranceMs] before [positionToleranceMs] will do. */
        const val TIGHT_ALIGN_ATTEMPTS = 5
        /** The first frames after a flush carry unsettled timestamps. */
        const val HEARD_SETTLE_FRAMES = 2_400L
        const val MIN_READINGS = 5
        /** 3 s of output without a usable reading: give up. */
        const val MAX_MEASURE_FRAMES = 144_000L
    }

    private fun valid(exo: ExoPlayer, item: MediaItem, startSeekEpoch: Long): Boolean =
        runCatching { seekEpoch() == startSeekEpoch && checkStillValid(exo, item) }.getOrDefault(false)

    private fun queueOf(exo: ExoPlayer): List<MediaItem> =
        (0 until exo.mediaItemCount).map(exo::getMediaItemAt)

    /**
     * Mirrors Exo's queue tail (strictly after the current item) into the engine. Returns false
     * when the head up to and including the current item no longer matches — a deleted/reordered
     * head song must never come back via a stale committed queue — so the caller aborts with
     * `queue_changed` and a fresh pass rebuilds from Exo's current queue.
     */
    private fun syncQueueTail(next: EnginePlayer, exo: ExoPlayer): Boolean {
        if (!next.prewarmSettled || next.currentMediaItemIndex != exo.currentMediaItemIndex) return false
        val index = exo.currentMediaItemIndex
        val nextIds = (0 until next.mediaItemCount).map { next.getMediaItemAt(it).mediaId }
        val exoIds = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it).mediaId }
        if (nextIds == exoIds) return true
        val headSize = minOf(nextIds.size, exoIds.size, index + 1)
        if (nextIds.subList(0, headSize) != exoIds.subList(0, headSize)) return false
        if (next.mediaItemCount > index + 1) next.removeMediaItems(index + 1, next.mediaItemCount)
        if (exo.mediaItemCount > index + 1) next.addMediaItems(index + 1, queueOf(exo).subList(index + 1, exo.mediaItemCount))
        return true
    }

    // Timeouts run on Dispatchers.Default's real-time clock and re-check [cond] on the caller
    // dispatcher at least every 10 ms, so player callbacks are only an early wake-up, never the
    // sole signal that a seek or position change settled.
    private suspend fun waitForSignal(
        timeoutMs: Long,
        next: EnginePlayer,
        exo: ExoPlayer,
        cond: () -> Boolean,
    ): Boolean {
        if (cond()) return true
        val updates = Channel<Unit>(Channel.CONFLATED)
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                updates.trySend(Unit)
            }
        }
        next.addListener(listener)
        exo.addListener(listener)
        return try {
            val deadlineMs = System.currentTimeMillis() + timeoutMs
            while (!cond()) {
                val rem = deadlineMs - System.currentTimeMillis()
                if (rem <= 0L) return false
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(minOf(rem, 10L)) { updates.receive() }
                }
            }
            true
        } finally {
            next.removeListener(listener)
            exo.removeListener(listener)
            updates.close()
        }
    }
}

internal fun hasMidSongTimeLeft(exo: ExoPlayer, minRemainingMs: Long): Boolean {
    val dur = exo.duration
    if (dur == C.TIME_UNSET || dur <= 0L) return true
    return dur - exo.currentPosition > minRemainingMs
}

/**
 * Event-driven owner of engine entry for the current item. Wakes come from queue/playback/state
 * callbacks, legacy crossfade phase changes, quality-upgrade changes and settings changes — never
 * from a polling or retry timer. At most one pass runs at a time; wakes arriving during a pass
 * schedule exactly one follow-up pass. An already running better-copy lookup for the current song
 * is awaited (job completion, no timer) before entry so engine entry never cancels it mid-search.
 */
internal class EngineEntryCoordinator(
    private val scope: CoroutineScope,
    private val exoProvider: () -> ExoPlayer?,
    private val canConsiderEntry: () -> Boolean,
    /** Shared heard-song gate for the direct branch; defaults to the one production rule (heard state unknown = never sounded). */
    private val canDirectEnter: (ExoPlayer) -> Boolean = {
        directEntryAllowed(it.currentPosition, it.isPlaying, it.playWhenReady, heardPastGrace = false)
    },
    private val verdictFor: (targetMediaId: String, allowAudible: Boolean) -> EngineEntryVerdict,
    private val preflight: suspend (MediaItem, Boolean) -> String?,
    private val streamAllowed: (MediaItem) -> Boolean,
    private val canMidSongRendition: (MediaItem) -> Boolean,
    private val directEnter: (ExoPlayer) -> String?,
    private val midSongEnter: suspend (ExoPlayer, MediaItem) -> String?,
    private val note: (mediaId: String, index: Int, attempts: Int, outcome: String) -> Unit,
    private val onStatus: (String?) -> Unit,
    private val qualityChanges: Flow<String>,
    /** Comma-separated ids whose cached/downloaded copy just completed; resets that item's fault count and wakes entry once. */
    private val downloadChanges: Flow<String> = emptyFlow(),
    private val awaitUpgradeLookup: suspend (mediaId: String) -> Unit = {},
    private val minMidSongRemainingMs: (ExoPlayer) -> Long = { 20_000L },
) {
    private var targetMediaId: String? = null
    private var targetIndex: Int = 0
    private var attempts: Int = 0
    private var attemptJob: Job? = null
    /** Serialises passes: a replacement attempt cannot build until the cancelled one's cleanup lands. */
    private val passLock = Mutex()
    private var wakeAgain: Boolean = false
    private var lastNoteKey: String? = null
    private var lastStatus: String? = null
    private var preflightOkKey: Triple<String, String?, Boolean>? = null
    private val midSongFailures = mutableMapOf<String, Int>()
    private var qualityWatchJob: Job? = null
    private var downloadWatchJob: Job? = null
    private var started = false

    private fun ensureWatching() {
        if (started) return
        started = true
        qualityWatchJob = scope.launch {
            qualityChanges.collect { wake() }
        }
        downloadWatchJob = scope.launch {
            downloadChanges.collect { ids ->
                // A just-completed copy earns the item a fresh attempt budget, once per completion.
                ids.split(',').forEach { midSongFailures.remove(it.trim()) }
                wake()
            }
        }
    }

    fun start(mediaId: String, index: Int) {
        ensureWatching()
        if (!canConsiderEntry()) return
        if (targetMediaId != mediaId) midSongFailures.remove(mediaId)
        targetMediaId = mediaId
        targetIndex = index
        attempts = 0
        wakeAgain = false
        lastNoteKey = null
        // The pass lock serialises attempts: cleanup (engine release, Exo volume/focus
        // restore) of a cancelled attempt lands before the next pass builds anything,
        // however many wakes arrive in between (a join chain loses the wait there).
        attemptJob?.cancel()
        attemptJob = scope.launch { passLock.withLock { runPasses() } }
    }

    fun wake() {
        if (!canConsiderEntry()) {
            cancelForTransition()
            publishStatus(null)
            return
        }
        ensureWatching()
        val exo = exoProvider() ?: return
        val id = exo.currentMediaItem?.mediaId ?: return
        if (targetMediaId != id) {
            // Returning to a song by skip/seek gets a fresh budget: wake() may already have
            // moved the target before start() could compare, so reset here on the change.
            midSongFailures.remove(id)
            targetMediaId = id
            attempts = 0
            lastNoteKey = null
        }
        targetIndex = exo.currentMediaItemIndex
        val previous = attemptJob
        if (previous?.isActive == true) {
            if (exo.isPlaying) {
                wakeAgain = true
                return
            }
            previous.cancel()
        }
        // The pass lock serialises attempts (see start()): no overlapping engines/decoders.
        attemptJob = scope.launch { passLock.withLock { runPasses() } }
    }

    fun cancelForTransition() {
        // Keep the reference: the next start()/wake() joins this job before building anew
        // (runPasses' finally nulls it only if it is still the current job).
        attemptJob?.cancel()
        wakeAgain = false
        lastNoteKey = null
    }

    fun stop() {
        cancelForTransition()
        qualityWatchJob?.cancel()
        qualityWatchJob = null
        downloadWatchJob?.cancel()
        downloadWatchJob = null
        started = false
        publishStatus(null)
    }

    private suspend fun runPasses() {
        val self = currentCoroutineContext()[Job]
        try {
            do {
                wakeAgain = false
                attempts++
                val failure = try {
                    runOnePass()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    if (canConsiderEntry()) publishStatus(null)
                    null
                }
                // A counted mid-song fault must not strand the song on plain playback until
                // some unrelated event happens: retry by itself inside this job after a
                // backoff (fetched bytes stay cached, so a retry often succeeds). The
                // per-item cap of 3 still bounds it, and cancellation stops the wait.
                if (failure != null && canConsiderEntry()) {
                    val failures = targetMediaId?.let { midSongFailures[it] ?: 0 } ?: 0
                    if (failures in 1 until MAX_MID_SONG_FAILURES) {
                        delay(if (failures == 1) FAULT_RETRY_FIRST_MS else FAULT_RETRY_SECOND_MS)
                        wakeAgain = true
                    }
                }
            } while (wakeAgain && canConsiderEntry())
        } finally {
            if (attemptJob === self) attemptJob = null
        }
    }

    private suspend fun runOnePass(): String? {
        val exo = exoProvider() ?: return null
        if (!canConsiderEntry()) return null
        val item = exo.currentMediaItem ?: return null
        val id = targetMediaId ?: item.mediaId.also { targetMediaId = it }
        targetIndex = exo.currentMediaItemIndex

        if (verdictFor(id, false).reason == null) {
            // A better copy already chosen at resolve time must never be swapped for the tape,
            // on either entry path (the mid-song branch refuses the same way below).
            if (!canMidSongRendition(item)) {
                reportRefusal(id, "source_rendition", "Using the best audio copy")
                return null
            }
            val refusal = checkTape(item)
            if (refusal != null) {
                reportRefusal(id, "not_tapeable($refusal)", "Preparing audio for AutoMix")
                return null
            }
            if (!canConsiderEntry() || exoProvider() !== exo || exo.currentMediaItem?.mediaId != id) return null
            if (verdictFor(id, false).reason == null) {
                awaitUpgradeLookup(id)
                if (!canConsiderEntry() || exoProvider() !== exo || exo.currentMediaItem?.mediaId != id) return null
            }
            // Never direct-enter a song already heard past the grace, even if ExoPlayer is
            // momentarily not playing (call, rebuffer, pause): stand down here and let the
            // mid-song branch retry when playback resumes.
            if (verdictFor(id, false).reason == null && canMidSongRendition(item) && canDirectEnter(exo)) {
                val failure = directEnter(exo)
                if (failure == null) {
                    lastNoteKey = null
                    note(id, targetIndex, attempts, "entered")
                    publishStatus(null)
                    return null
                }
                reportRefusal(id, failure, statusFor(failure))
                return null
            }
        }

        val allowAudible = verdictFor(id, true)
        if (allowAudible.reason == null) {
            if (!canMidSongRendition(item)) {
                reportRefusal(id, "source_rendition", "Using the best audio copy")
                return null
            }
            if (!exo.isPlaying) { publishStatus(null); return null }
            val failures = midSongFailures[id] ?: 0
            if (failures >= MAX_MID_SONG_FAILURES) {
                reportRefusal(id, "mid_song_unavailable", null)
                return null
            }
            publishStatus("Getting AutoMix ready")
            val tapeRefusal = checkTape(item)
            if (tapeRefusal != null) {
                reportRefusal(id, "not_tapeable($tapeRefusal)", "Preparing audio for AutoMix")
                return null
            }
            if (!canConsiderEntry() || exoProvider() !== exo || exo.currentMediaItem?.mediaId != id) return null
            if (verdictFor(id, true).reason != null) return null
            // Let an already running lookup finish and swap (or fail) on Exo before taking over:
            // Job.join() is an event, never a poll. A proved swap marks the URI with cacheTag so the
            // verdict below then keeps the better copy on Exo instead of cancelling it.
            awaitUpgradeLookup(id)
            if (!canConsiderEntry() || exoProvider() !== exo || exo.currentMediaItem?.mediaId != id) return null
            val verdictNow = verdictFor(id, true)
            if (verdictNow.reason != null) {
                reportRefusal(id, verdictNow.reason, statusFor(verdictNow.reason))
                return null
            }
            if (!exo.isPlaying) { publishStatus(null); return null }
            if (!hasMidSongTimeLeft(exo, minMidSongRemainingMs(exo))) {
                reportRefusal(id, "near_song_end", null)
                return null
            }
            val failure = try {
                midSongEnter(exo, item)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                "mid_song_error"
            }
            if (failure == null) {
                midSongFailures.remove(id)
                lastNoteKey = null
                note(id, targetIndex, attempts, "entered")
                publishStatus(null)
            } else if (exoProvider() === exo && exo.currentMediaItem?.mediaId == id) {
                if (failure in NON_FAULT_ABORTS) {
                    reportRefusal(id, failure, if (failure in NO_ENTRY_STATUS) null else "Getting AutoMix ready")
                } else {
                    midSongFailures[id] = failures + 1
                    note(id, targetIndex, attempts, "refused $failure")
                    publishStatus(if (failures + 1 < MAX_MID_SONG_FAILURES) "Getting AutoMix ready" else null)
                    return failure
                }
            } else {
                publishStatus(null)
            }
            return null
        }
        reportRefusal(id, allowAudible.reason, statusFor(allowAudible.reason))
        return null
    }

    private suspend fun checkTape(item: MediaItem): String? {
        val uriKey = item.localConfiguration?.uri?.toString()
        val key = Triple(item.mediaId, uriKey, streamAllowed(item))
        if (preflightOkKey == key) return null
        val result = withContext(Dispatchers.IO) { preflight(item, streamAllowed(item)) }
        preflightOkKey = if (result == null) key else null
        return result
    }

    private fun reportRefusal(id: String, reason: String, statusText: String?) {
        val key = "$id|${reason.substringBefore('(')}"
        if (key != lastNoteKey) {
            lastNoteKey = key
            note(id, targetIndex, attempts, "refused $reason")
        }
        publishStatus(statusText)
    }

    private fun statusFor(reason: String?): String? = when {
        reason == null -> null
        reason.startsWith("legacy_transition(") -> "Finishing the current fade"
        reason == "version_swap" -> "Switching song version"
        reason == "no_crossfade_controller" -> "Getting AutoMix ready"
        reason == "source_upgrade" -> "Using the best audio copy"
        reason.startsWith("not_tapeable(") -> "Preparing audio for AutoMix"
        else -> null
    }

    private fun publishStatus(text: String?) {
        if (text == lastStatus) return
        lastStatus = text
        onStatus(text)
    }

    private companion object {
        const val MAX_MID_SONG_FAILURES = 3
        const val FAULT_RETRY_FIRST_MS = 5_000L
        const val FAULT_RETRY_SECOND_MS = 15_000L
        val NON_FAULT_ABORTS = setOf("no_longer_valid", "aborted_during_ramp", "near_song_end", "focus_lost", "focus_unavailable", "queue_changed")
        val NO_ENTRY_STATUS = setOf("near_song_end", "focus_lost", "focus_unavailable")
    }
}
