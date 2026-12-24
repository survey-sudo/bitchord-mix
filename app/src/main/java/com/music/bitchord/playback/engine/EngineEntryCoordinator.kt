package com.music.bitchord.playback.engine

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.playback.audio.DspChain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Takes over an item ExoPlayer is already audibly playing without cutting the music: builds and
 * pre-warms a paused [EnginePlayer] at volume 0 while ExoPlayer keeps playing, aligns its position
 * silently, then crossfades over [rampSteps] and swaps session ownership in one main-thread [commit].
 * Every failure before commit leaves ExoPlayer untouched and playing.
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
    private val commit: (EnginePlayer, DspChain, ExoPlayer, Float) -> Unit,
    private val prewarmTimeoutMs: Long = 20_000L,
    private val primeTimeoutMs: Long = 1_500L,
    private val alignAttempts: Int = 4,
    private val positionToleranceMs: Long = 35L,
    private val rampSteps: Int = 8,
    private val rampStepMs: Long = 15L,
) {

    /** Returns null when the engine took over, or a short refusal code otherwise. */
    suspend fun switch(exo: ExoPlayer, item: MediaItem): String? {
        var committedNow = false
        var prewarmFailed = false
        var rampStarted = false
        val exoVolume = exo.volume
        val wrappedFallback: (Int, Long, String?, Boolean) -> Unit = { i, ms, id, failed ->
            if (committedNow) onFallback(i, ms, id, failed) else prewarmFailed = true
        }
        val wrappedBoundary: (Int, Long, String?, Boolean, Boolean) -> Unit = { i, ms, id, failed, ended ->
            if (committedNow) onBoundaryFallback(i, ms, id, failed, ended) else prewarmFailed = true
        }
        val (next, dsp) = makeEngine(wrappedFallback, wrappedBoundary)
        try {
            next.repeatMode = exo.repeatMode
            next.volume = 0f
            next.playWhenReady = false
            rememberLengths(next, exo)
            next.setMediaItems(queueOf(exo), exo.currentMediaItemIndex, exo.currentPosition)
            next.prepare()

            val prewarmDeadline = System.currentTimeMillis() + prewarmTimeoutMs
            while (!next.prewarmSettled && !prewarmFailed) {
                val remaining = prewarmDeadline - System.currentTimeMillis()
                if (remaining <= 0L) return "prewarm_timeout"
                if (!waitForSignal(remaining, next, exo) { next.prewarmSettled || prewarmFailed }) return "prewarm_timeout"
            }
            if (prewarmFailed) return "engine_gave_up"
            if (!valid(exo, item)) return "no_longer_valid"
            syncQueueTail(next, exo)
            if (!next.acquireFocus()) return "focus_unavailable"
            next.playWhenReady = true
            val primeStart = next.currentPosition
            val primed = withTimeoutOrNull(primeTimeoutMs) {
                while (next.currentPosition <= primeStart && !prewarmFailed) {
                    if (!valid(exo, item)) return@withTimeoutOrNull false
                    delay(5)
                }
                true
            } == true
            if (!primed) return if (prewarmFailed) "engine_gave_up" else "engine_did_not_start"

            var leadMs = 0L
            var aligned = false
            for (attempt in 0 until alignAttempts) {
                if (!valid(exo, item) || prewarmFailed) break
                val offset = next.currentPosition - exo.currentPosition
                if (abs(offset) <= positionToleranceMs) { aligned = true; break }
                leadMs -= offset
                val target = (exo.currentPosition + leadMs).coerceAtLeast(0L)
                next.seekTo(next.currentMediaItemIndex, target)
                val landed = waitForSignal(primeTimeoutMs, next, exo) {
                    (next.prewarmSettled && abs(next.currentPosition - target) <= 2L) || prewarmFailed
                }
                if (!landed) break
            }
            if (!aligned && !prewarmFailed && abs(next.currentPosition - exo.currentPosition) <= positionToleranceMs) {
                aligned = true
            }
            if (!aligned) return if (prewarmFailed) "engine_gave_up" else "position_not_aligned"
            if (!valid(exo, item)) return "no_longer_valid"

            rampStarted = true
            val steps = rampSteps.coerceAtLeast(1)
            for (i in 1..steps) {
                if (!valid(exo, item) || prewarmFailed) return "aborted_during_ramp"
                val angle = (PI / 2.0) * (i.toDouble() / steps)
                next.volume = (exoVolume * sin(angle)).toFloat()
                exo.volume = exoVolume * cos(angle).toFloat()
                if (i < steps) delay(rampStepMs)
            }
            delay(rampStepMs)
            if (!valid(exo, item) || prewarmFailed) return "aborted_during_ramp"
            commit(next, dsp, exo, exoVolume)
            committedNow = true
            return null
        } finally {
            if (!committedNow) {
                if (rampStarted) runCatching { exo.volume = exoVolume }
                runCatching { next.playWhenReady = false }
                runCatching { next.release() }
            }
        }
    }

    private fun valid(exo: ExoPlayer, item: MediaItem): Boolean =
        runCatching { checkStillValid(exo, item) }.getOrDefault(false)

    private fun queueOf(exo: ExoPlayer): List<MediaItem> =
        (0 until exo.mediaItemCount).map(exo::getMediaItemAt)

    private fun syncQueueTail(next: EnginePlayer, exo: ExoPlayer) {
        if (!next.prewarmSettled || next.currentMediaItemIndex != exo.currentMediaItemIndex) return
        val index = exo.currentMediaItemIndex
        val nextIds = (0 until next.mediaItemCount).map { next.getMediaItemAt(it).mediaId }
        val exoIds = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it).mediaId }
        if (nextIds == exoIds) return
        val headSize = minOf(nextIds.size, exoIds.size, index + 1)
        if (nextIds.subList(0, headSize) != exoIds.subList(0, headSize)) return
        if (next.mediaItemCount > index + 1) next.removeMediaItems(index + 1, next.mediaItemCount)
        if (exo.mediaItemCount > index + 1) next.addMediaItems(index + 1, queueOf(exo).subList(index + 1, exo.mediaItemCount))
    }

    private suspend fun waitForSignal(
        timeoutMs: Long,
        next: EnginePlayer,
        exo: ExoPlayer,
        cond: () -> Boolean,
    ): Boolean {
        if (cond()) return true
        val done = CompletableDeferred<Unit>()
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (cond()) done.complete(Unit)
            }
        }
        next.addListener(listener)
        exo.addListener(listener)
        return try {
            if (cond()) true
            else withTimeoutOrNull(timeoutMs) { done.await(); true } ?: false
        } finally {
            next.removeListener(listener)
            exo.removeListener(listener)
        }
    }
}

/**
 * Event-driven owner of engine entry for the current item. Wakes come from queue/playback/state
 * callbacks, legacy crossfade phase changes, quality-upgrade changes and settings changes — never
 * from a polling or retry timer. At most one pass runs at a time; wakes arriving during a pass
 * schedule exactly one follow-up pass.
 */
internal class EngineEntryCoordinator(
    private val scope: CoroutineScope,
    private val exoProvider: () -> ExoPlayer?,
    private val canConsiderEntry: () -> Boolean,
    private val verdictFor: (targetMediaId: String, allowAudible: Boolean) -> EngineEntryVerdict,
    private val preflight: suspend (MediaItem, Boolean) -> String?,
    private val streamAllowed: (MediaItem) -> Boolean,
    private val canMidSongRendition: (MediaItem) -> Boolean,
    private val directEnter: (ExoPlayer) -> String?,
    private val midSongEnter: suspend (ExoPlayer, MediaItem) -> String?,
    private val note: (mediaId: String, index: Int, attempts: Int, outcome: String) -> Unit,
    private val onStatus: (String?) -> Unit,
    private val qualityChanges: Flow<String>,
) {
    private var targetMediaId: String? = null
    private var targetIndex: Int = 0
    private var attempts: Int = 0
    private var attemptJob: Job? = null
    private var wakeAgain: Boolean = false
    private var lastNoteKey: String? = null
    private var lastStatus: String? = null
    private var preflightOkKey: Triple<String, String?, Boolean>? = null
    private val midSongFailures = mutableMapOf<String, Int>()
    private var qualityWatchJob: Job? = null
    private var started = false

    private fun ensureWatching() {
        if (started) return
        started = true
        qualityWatchJob = scope.launch {
            qualityChanges.collect { wake() }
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
        attemptJob?.cancel()
        attemptJob = scope.launch { runPasses() }
    }

    fun wake() {
        if (!canConsiderEntry()) return
        ensureWatching()
        val exo = exoProvider() ?: return
        val id = exo.currentMediaItem?.mediaId ?: return
        if (targetMediaId != id) {
            targetMediaId = id
            attempts = 0
            lastNoteKey = null
        }
        targetIndex = exo.currentMediaItemIndex
        if (attemptJob?.isActive == true) {
            wakeAgain = true
            return
        }
        attemptJob = scope.launch { runPasses() }
    }

    fun cancelForTransition() {
        attemptJob?.cancel()
        attemptJob = null
        wakeAgain = false
        lastNoteKey = null
    }

    fun stop() {
        cancelForTransition()
        qualityWatchJob?.cancel()
        qualityWatchJob = null
        started = false
        publishStatus(null)
    }

    private suspend fun runPasses() {
        val self = currentCoroutineContext()[Job]
        try {
            do {
                wakeAgain = false
                attempts++
                try {
                    runOnePass()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    if (canConsiderEntry()) publishStatus(null)
                }
            } while (wakeAgain && canConsiderEntry())
        } finally {
            // Cleared before the Job completes, so a wake() after the loop can never
            // mark a finished pass as running and get dropped.
            if (attemptJob === self) attemptJob = null
        }
    }

    private suspend fun runOnePass() {
        val exo = exoProvider() ?: return
        if (!canConsiderEntry()) return
        val item = exo.currentMediaItem ?: return
        val id = targetMediaId ?: item.mediaId.also { targetMediaId = it }
        targetIndex = exo.currentMediaItemIndex

        if (verdictFor(id, false).reason == null) {
            val refusal = checkTape(item)
            if (refusal != null) {
                reportRefusal(id, "not_tapeable($refusal)", "Preparing audio for AutoMix")
                return
            }
            if (!canConsiderEntry() || exoProvider() !== exo || exo.currentMediaItem?.mediaId != id) return
            if (verdictFor(id, false).reason == null) {
                val failure = directEnter(exo)
                if (failure == null) {
                    lastNoteKey = null
                    note(id, targetIndex, attempts, "entered")
                    publishStatus(null)
                    return
                }
                reportRefusal(id, failure, statusFor(failure))
                return
            }
        }

        val allowAudible = verdictFor(id, true)
        if (allowAudible.reason == null) {
            if (!canMidSongRendition(item)) {
                reportRefusal(id, "source_rendition", "Using the best audio copy")
                return
            }
            if (!exo.isPlaying) return
            val failures = midSongFailures[id] ?: 0
            if (failures >= MAX_MID_SONG_FAILURES) {
                reportRefusal(id, "mid_song_unavailable", null)
                return
            }
            publishStatus("Getting AutoMix ready")
            val tapeRefusal = checkTape(item)
            if (tapeRefusal != null) {
                reportRefusal(id, "not_tapeable($tapeRefusal)", "Preparing audio for AutoMix")
                return
            }
            if (!canConsiderEntry() || exoProvider() !== exo || exo.currentMediaItem?.mediaId != id) return
            if (verdictFor(id, true).reason != null) return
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
                midSongFailures[id] = failures + 1
                note(id, targetIndex, attempts, "refused $failure")
                publishStatus(if (failures + 1 < MAX_MID_SONG_FAILURES) "Getting AutoMix ready" else null)
            } else {
                publishStatus(null)
            }
            return
        }
        reportRefusal(id, allowAudible.reason, statusFor(allowAudible.reason))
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
    }
}
