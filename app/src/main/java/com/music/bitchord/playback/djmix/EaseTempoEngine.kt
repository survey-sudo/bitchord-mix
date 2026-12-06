package com.music.bitchord.playback.djmix

import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.djmix.core.contracts.TempoGlideCurve
import com.music.bitchord.playback.TransitionFilters
import com.music.bitchord.playback.setKeyLockedPlaybackSpeed
import com.music.bitchord.playback.smart.BUILDUP_RISE
import com.music.bitchord.playback.smart.MAX_INCOMING_RATE
import com.music.bitchord.playback.smart.MIN_INCOMING_RATE
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.deckSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Narrow host seam supplying playback players, clocks, coroutine scope, and
 * filter tempo sinks to [EaseTempoEngine] without exposing controller internals.
 *
 * Thread owner: invoked from the main/controller thread.
 */
internal interface EaseTempoHost {
    val scope: CoroutineScope
    val filters: TransitionFilters
    val tracks: TransitionFilters
    fun active(): ExoPlayer
    fun incoming(): ExoPlayer?
    fun isHandedOff(): Boolean
    fun isIdle(): Boolean
    fun isNativeTransition(): Boolean
    fun incomingBeatMs(): Double
    fun nowMs(): Long
    fun positionMs(player: ExoPlayer): Double
    fun userPlaybackSpeed(): Float
    fun inParty(): Boolean
}

/**
 * Owns beatmatch deck-speed discipline, pre-fade outgoing tempo ramping,
 * buildup speed lift, post-transition tempo ease-back with clickless
 * AudioTrack gain-notch transitions, phase-lock pulse state, and beat-grid
 * phase lookup (M9 slice C-2).
 *
 * Responsibility: tempo state lifecycle, player speed updates, pitch-corrector
 * synchronization, and beat-in-bar lookup (`beatAt`).
 * Inputs: transition rates/timings from controller arm/fade/finish/tick hooks
 * and live playback state via [EaseTempoHost].
 * Thread owner: main/controller thread ([MainThread]). `setPlaybackSpeedClickless`
 * launches its short gain-notch coroutine on [EaseTempoHost.scope] so all
 * `ExoPlayer` volume/speed mutations stay on the controller's thread.
 */
@OptIn(UnstableApi::class)
internal class EaseTempoEngine(private val host: EaseTempoHost) {

    // ---- Phase lock state ---------------------------------------------------

    /** When the speed nudge in flight ends, from [EaseTempoHost.nowMs]; 0 when none is. */
    private var nudgeUntil = 0L

    /** No phase is measured before this: the players are settling after a start or a nudge. */
    private var lockQuietUntil = 0L

    /** Phase errors, in incoming seconds, gathered until there are enough to take a median of. */
    private val lockErrors = DoubleArray(LOCK_SAMPLES)
    private var lockCount = 0

    /** [beatAt]'s answer — seconds past the last beat, and that beat's length — without allocating. */
    private val beatScratch = DoubleArray(2)

    /** Seconds past the last beat from the most recent successful [beatAt] call. */
    val beatSinceSec: Double get() = beatScratch[0]

    /** Length of the local beat in seconds from the most recent successful [beatAt] call. */
    val beatIntervalSec: Double get() = beatScratch[1]

    // ---- Outgoing ramp state ------------------------------------------------

    private var rampDurationMs = 0L
    private var rampStartMs = 0L
    private var rampFadeRate: Double? = null

    // ---- Tempo ease-back & buildup state ------------------------------------

    /** The player still coming off a beatmatch stretch after its blend finished, or null. */
    private var easing: ExoPlayer? = null
    private var easeOnActive = false
    private var easeStartSpeed = 1f
    private var easeTargetSpeed = 1f
    private var easeStartMs = 0L
    private var easePositionMs = 0L
    private var easeDurationMs = 0L
    private var easeItemIndex = 0
    private var easeMediaId: String? = null
    private var softSpeedJob: Job? = null
    private var softSpeedPlayer: ExoPlayer? = null
    private var softSpeedLevel = 1f
    private var softSpeedTarget = 1f
    private var softSpeedUserSpeed = 1f
    private var softSpeedItemIndex = 0
    private var softSpeedItem: MediaItem? = null
    private var softSpeedGeneration = 0L

    /** Select a fast controller tick only for a playing deck with a glide in progress. */
    fun needsFastTick(arming: Boolean, out: ExoPlayer?): Boolean = easing?.isPlaying == true ||
        (rampDurationMs > 0 && out?.isPlaying == true &&
            (rampFadeRate != null || (arming && out.currentPosition >= rampStartMs)))

    // ---- Transition lifecycle hooks -----------------------------------------

    /**
     * Initializes the pre-fade outgoing speed-up ramp schedule and returns the
     * total ramp lead duration in milliseconds to add to the arming deadline.
     */
    @MainThread
    fun configureOutgoingRamp(
        outgoingRate: Double,
        beatMs: Long,
        endMs: Long,
        fadeMs: Long,
    ): Long {
        val stretch = abs(outgoingRate - 1.0)
        rampDurationMs = if (beatMs > 0 && stretch.isFinite() && stretch >= SPEED_CHANGE_EPSILON)
            ceil(stretch / TEMPO_CHANGE_PER_BEAT).toLong() * beatMs else 0L
        rampStartMs = endMs - fadeMs - rampDurationMs
        rampFadeRate = null
        return rampDurationMs
    }

    /**
     * Configures the standby incoming player's initial beatmatch playback speed while silent.
     */
    @MainThread
    fun prepareIncomingSpeed(
        into: ExoPlayer,
        incomingPlaybackRate: Double,
        localBlendInFlight: Boolean,
    ) {
        into.setKeyLockedPlaybackSpeed(incomingBaseSpeed(incomingPlaybackRate, localBlendInFlight))
        host.tracks.incomingTempo(1f)
    }

    /** Advances the outgoing speed-up ramp during arming when active. */
    @MainThread
    fun maybeRampOutgoing(out: ExoPlayer, outgoingPlaybackRate: Double) {
        if (rampDurationMs <= 0 || !out.isPlaying) return
        val elapsed = out.currentPosition - rampStartMs
        if (elapsed < 0) return
        val progress = (elapsed.toDouble() / rampDurationMs).coerceAtMost(1.0)
        val user = host.userPlaybackSpeed()
        val start = deckSpeed(user, 1.0)
        val end = deckSpeedSafe(user, outgoingPlaybackRate)
        if (advanceSpeed(out, glideSpeed(start, end, progress), progress == 1.0) && progress == 1.0) {
            resetRamp()
        }
        host.tracks.outgoingTempo(1f)
    }

    /**
     * Resets phase-lock settling and lets a late outgoing glide finish without a jump.
     */
    @MainThread
    fun onFadeStart(out: ExoPlayer, fadeStartedAt: Long, outgoingPlaybackRate: Double) {
        nudgeUntil = 0L
        lockCount = 0
        // The incoming player's clock is still settling off its start.
        lockQuietUntil = fadeStartedAt + LOCK_START_MS
        if (rampDurationMs <= 0) return
        rampFadeRate = outgoingPlaybackRate
        driveOutgoingAtFade(out)
    }

    @MainThread
    fun driveOutgoingAtFade(out: ExoPlayer?) {
        val rate = rampFadeRate ?: return
        if (out != null) maybeRampOutgoing(out, rate)
    }

    /**
     * Starts the listener-speed glide at handover. Locally admitted blends
     * keep their exact mapping until finish; native already renders its own glide.
     */
    @MainThread
    fun onHandover(into: ExoPlayer, localBlendInFlight: Boolean) {
        easing = null
        easeOnActive = false
        cancelPendingSpeedChange()
        nudgeUntil = 0L
        lockCount = 0
        host.tracks.incomingTempo(1f)
        if (!localBlendInFlight && !host.isNativeTransition()) beginHandoverGlide(into)
    }

    /** Clears pending phase nudge before teardown evaluates handoff branch. */
    fun clearPhaseNudge() {
        nudgeUntil = 0L
    }

    /** Keeps the handover glide alive through finish, or starts it for an admitted blend. */
    @MainThread
    fun onHandedOffFinish(into: ExoPlayer, nativeHandover: Boolean = false) {
        cancelPendingSpeedChange()
        nudgeUntil = 0L
        if (easing !== into && !nativeHandover && !host.isNativeTransition()) beginHandoverGlide(into)
    }

    /** Forgets the outgoing ramp when a transition finishes. */
    fun resetRamp() {
        rampDurationMs = 0L
        rampFadeRate = null
    }

    // ---- Phase lock & buildup -----------------------------------------------

    /**
     * Keeps the incoming track's beats on the outgoing track's, the way a DJ
     * rides the jog wheel: finishes any active nudge pulse cleanly, while new
     * micro-speed pulsing remains disabled to avoid Sonic WSOLA stretcher
     * stutters on live vocals and beats.
     */
    @MainThread
    fun holdPhase(
        out: ExoPlayer,
        into: ExoPlayer,
        progress: Float,
        incomingPlaybackRate: Double,
        mediaRatio: Double,
        localBlendInFlight: Boolean,
        outgoingAnalysis: TrackAnalysis,
        incomingAnalysis: TrackAnalysis,
    ) {
        val now = host.nowMs()
        if (nudgeUntil != 0L) {
            // A pause mid-pulse ends it early; the next reading picks up the rest.
            if (now < nudgeUntil && into.isPlaying) return
            nudgeUntil = 0L
            into.setKeyLockedPlaybackSpeed(incomingBaseSpeed(incomingPlaybackRate, localBlendInFlight))
            host.tracks.incomingTempo(1f)
            lockQuietUntil = now + LOCK_SETTLE_MS
            lockCount = 0
            return
        }
        // Phase-lock micro-speed pulsing disabled: repeated +/-3% setPlaybackSpeed
        // writes stutter the Sonic WSOLA stretcher on live vocals/beats. Hold the
        // incoming deck at its beatmatch rate for the whole blend.
        return
        // Once the outgoing track is on its way out its beat stops mattering.
        @Suppress("UNREACHABLE_CODE")
        if (progress >= LOCK_UNTIL || now < lockQuietUntil) return
        if (!out.isPlaying || !into.isPlaying) {
            lockCount = 0
            return
        }
        val error = phaseError(out, into, mediaRatio, outgoingAnalysis, incomingAnalysis)
        if (error.isNaN()) return
        lockErrors[lockCount++] = error
        if (lockCount < LOCK_SAMPLES) return
        lockCount = 0
        lockErrors.sort()
        val median = lockErrors[LOCK_SAMPLES / 2]
        if (abs(median) < LOCK_DEADBAND_SECONDS) {
            lockQuietUntil = now + LOCK_IN_PHASE_MS
            return
        }
        val base = incomingBaseSpeed(incomingPlaybackRate, localBlendInFlight)
        val factor = if (median > 0) {
            1f - NUDGE
        } else {
            minOf(1f + NUDGE, (MAX_TOTAL_SPEED_UP / incomingPlaybackRate).toFloat())
        }
        if (factor <= 1f && median < 0) return
        into.setKeyLockedPlaybackSpeed(deckSpeedSafe(host.userPlaybackSpeed(), incomingPlaybackRate * factor))
        host.tracks.incomingTempo(1f)
        nudgeUntil = now + (abs(median) / (base * abs(factor - 1f)) * 1000).roundToLong().coerceIn(1L, MAX_NUDGE_MS)
    }

    /**
     * Eases the tempo up by [BUILDUP_RISE] across the overlap, holding pitch.
     */
    @MainThread
    fun rideBuildup(
        into: ExoPlayer?,
        buildup: Boolean,
        handedOff: Boolean,
        localBlendInFlight: Boolean,
        incomingPlaybackRate: Double,
        progress: Float,
    ) {
        if (into == null || !buildup || handedOff || localBlendInFlight || !into.isPlaying) return
        val user = host.userPlaybackSpeed()
        val rate = safeRateForDeck(incomingPlaybackRate)
        val start = deckSpeed(user, rate)
        val end = deckSpeed(user, rate + BUILDUP_RISE)
        advanceSpeed(into, glideSpeed(start, end, progress.toDouble()), finish = progress >= 1f)
    }

    /**
     * Where [positionSec] falls in [analysis]'s beat: seconds past the last
     * beat into `beatScratch[0]` ([beatSinceSec]), that beat's length into
     * `beatScratch[1]` ([beatIntervalSec]). False when the track has no grid.
     *
     * Beats are counted within the bar the analyzer's downbeats bound, not off
     * one constant interval from the first beat, so a track that drifts still
     * reads its own local beat rather than one that slid minutes ago.
     */
    fun beatAt(analysis: TrackAnalysis, positionSec: Double): Boolean {
        // The tempo is the authority. A stored beat interval that disagrees with
        // it by more than a quarter is not a beat — a head-only analysis was seen
        // carrying one of 24.7s on a 127 BPM track, which stopped the scrubber's
        // pulse dead for the rest of the blend.
        val fromTempo = if (analysis.bpm > 0.0) 60.0 / analysis.bpm else 0.0
        val interval = analysis.beatInterval
        val nominal = when {
            interval > 0.0 && (fromTempo <= 0.0 || abs(interval / fromTempo - 1.0) < 0.25) -> interval
            fromTempo > 0.0 -> fromTempo
            else -> return false
        }
        val downbeats = analysis.downbeats
        val next = downbeats.binarySearch(positionSec).let { if (it >= 0) it + 1 else -it - 1 }
        val origin: Double
        var beat = nominal
        if (next in 1 until downbeats.size) {
            origin = downbeats[next - 1]
            val bar = downbeats[next] - origin
            // A bar of one to eight beats is a bar, counted from the analyzer's own
            // downbeats. Anything longer is a stretch the analyzer found no
            // downbeat in, and dividing it up would invent a tempo.
            val beatsInBar = (bar / nominal).roundToInt()
            if (beatsInBar in 1..8) beat = bar / beatsInBar
        } else {
            origin = if (next >= 1) downbeats[next - 1] else analysis.firstBeat
        }
        if (beat <= 0.0 || !beat.isFinite()) return false
        beatScratch[0] = ((positionSec - origin) % beat + beat) % beat
        beatScratch[1] = beat
        return true
    }

    // ---- Tempo ease-back ----------------------------------------------------

    /**
     * Starts walking a surviving outgoing [player] back to listener speed over ~6.5 media seconds.
     */
    @MainThread
    fun beginEase(player: ExoPlayer) = beginEase(player, minMediaMs = 6_480L)

    private fun beginHandoverGlide(player: ExoPlayer) {
        val beatMs = host.incomingBeatMs().takeIf { it in 200.0..1_500.0 } ?: 500.0
        beginEase(player, minMediaMs = (4 * beatMs).roundToLong())
    }

    private fun beginEase(player: ExoPlayer, minMediaMs: Long) {
        val target = deckSpeed(host.userPlaybackSpeed(), 1.0)
        val start = player.playbackParameters.speed
        if (start == target) return
        // Smoothstep's steepest slope is 1.5. Budget enough ticks for that slope
        // in wall time, then convert to media time at the faster endpoint.
        val slewMediaMs = ceil(1.5 * abs(target - start) / GLIDE_WRITE_EPSILON * GLIDE_TICK_MS *
            maxOf(start, target)).toLong()
        easeStartMs = player.currentPosition
        easePositionMs = easeStartMs
        easeStartSpeed = start
        easeTargetSpeed = target
        easeDurationMs = maxOf(minMediaMs, slewMediaMs)
        easeItemIndex = player.currentMediaItemIndex
        easeMediaId = player.currentMediaItem?.mediaId
        easing = player
        easeOnActive = player === host.incoming() || !host.isHandedOff()
        easeTempo(1f)
    }

    /**
     * Follows the track's own playhead so a pause holds the glide. Anything that
     * moves the listener off the stretched track — a skip, the next song, a
     * seek backwards, a party starting, the player no longer being the
     * session's — ends it on the listener's speed at once.
     */
    @MainThread
    fun driveEase() {
        val player = easing ?: return
        if (player !== host.active()) {
            easing = null
            return
        }
        val position = player.currentPosition
        if (player.currentMediaItemIndex != easeItemIndex || player.currentMediaItem?.mediaId != easeMediaId ||
            position < easePositionMs - 1_620L || host.inParty()
        ) {
            endEase()
            return
        }
        if (!player.isPlaying) return
        easePositionMs = maxOf(easePositionMs, position)
        val elapsed = easePositionMs - easeStartMs
        val progress = (elapsed.toDouble() / easeDurationMs).coerceAtMost(1.0)
        val target = deckSpeed(host.userPlaybackSpeed(), 1.0)
        if (target != easeTargetSpeed) {
            // The listener's slider can explicitly supersede an idle glide.
            easing = null
            beginEase(player, minMediaMs = (easeDurationMs - elapsed).coerceAtLeast(0L))
            return
        }
        val done = progress == 1.0
        if (advanceSpeed(player, glideSpeed(easeStartSpeed, target, progress), finish = done) && done) easing = null
    }

    /** Puts the easing player on the listener's own speed and forgets it. Idempotent. */
    @MainThread
    fun endEase(clickless: Boolean = true) {
        // The notch outlives `easing`, which is cleared when it starts. A new
        // arm or release must cancel that job even when there is no ease left.
        if (!clickless) cancelPendingSpeedChange()
        val player = easing ?: return
        val onActive = easeOnActive
        easing = null
        if (clickless) {
            setPlaybackSpeedClickless(player, deckSpeed(host.userPlaybackSpeed(), 1.0))
        } else {
            player.volume = 1f
            player.setKeyLockedPlaybackSpeed(deckSpeed(host.userPlaybackSpeed(), 1.0))
        }
        if (onActive) host.filters.incomingTempo(1f) else host.filters.outgoingTempo(1f)
    }

    /**
     * Cancels a pending gain notch before seek, pause, skip, release, or a deck
     * role change. Complete the reset before restoring the still-owned idle
     * session deck's level, even if the coroutine has not entered yet. A new
     * item or role invalidates ownership; a changed listener speed replaces
     * the saved target. Invalidate the old coroutine before settling so its
     * delayed finally block cannot write into a new role or generation.
     */
    @MainThread
    fun cancelPendingSpeedChange() {
        val player = softSpeedPlayer
        val level = softSpeedLevel
        softSpeedGeneration++
        val generation = softSpeedGeneration
        val job = softSpeedJob
        softSpeedJob = null
        try {
            job?.cancel()
            if (player != null && ownsPendingSpeedChange(player, generation)) {
                settlePendingSpeed(player)
                if (ownsPendingSpeedChange(player, generation)) player.volume = level
            }
        } finally {
            clearPendingSpeedChange(generation)
        }
    }

    // ---- Internal helpers ---------------------------------------------------

    private fun incomingBaseSpeed(incomingPlaybackRate: Double, localBlendInFlight: Boolean): Float {
        if (!localBlendInFlight) return deckSpeedSafe(host.userPlaybackSpeed(), incomingPlaybackRate)
        return deckSpeedForAdmittedBlend(host.userPlaybackSpeed(), incomingPlaybackRate)
    }

    private fun phaseError(
        out: ExoPlayer,
        into: ExoPlayer,
        mediaRatio: Double,
        outgoingAnalysis: TrackAnalysis,
        incomingAnalysis: TrackAnalysis,
    ): Double {
        if (!beatAt(outgoingAnalysis, host.positionMs(out) / 1000.0)) return Double.NaN
        val outSince = beatScratch[0]
        val outBeat = beatScratch[1]
        if (!beatAt(incomingAnalysis, host.positionMs(into) / 1000.0)) return Double.NaN
        val rate = mediaRatio
        val period = minOf(outBeat, beatScratch[1] / rate)
        var diff = (beatScratch[0] / rate - outSince) % period
        if (diff > period / 2) diff -= period else if (diff < -period / 2) diff += period
        if (abs(diff) > period * LOCK_MAX_BEATS) return Double.NaN
        return diff * rate
    }

    @MainThread
    private fun advanceSpeed(player: ExoPlayer, desired: Float, finish: Boolean): Boolean {
        val currentParameters = player.playbackParameters
        val current = currentParameters.speed
        val delta = desired - current
        if (delta == 0f) {
            if (currentParameters.pitch != 1f) player.setKeyLockedPlaybackSpeed(current)
            return true
        }
        if (!finish && abs(delta) < GLIDE_WRITE_EPSILON && currentParameters.pitch == 1f) return false
        // A late tick catches up on subsequent ticks, never with a large write.
        val next = if (abs(delta) <= GLIDE_MAX_WRITE) desired else current + delta.coerceIn(-GLIDE_MAX_WRITE, GLIDE_MAX_WRITE)
        player.setKeyLockedPlaybackSpeed(next)
        return next == desired
    }

    private fun glideSpeed(start: Float, end: Float, progress: Double): Float =
        TempoGlideCurve.rate(start.toDouble(), end.toDouble(), progress).toFloat()

    /**
     * Pitch correction for the deck that is easing. Remembered as active or
     * spare at the moment the ease starts, because `finish` clears the
     * handoff flag while the walk back to the listener's speed is still going.
     */
    private fun easeTempo(rate: Float) {
        if (easeOnActive) host.filters.incomingTempo(rate) else host.filters.outgoingTempo(rate)
    }

    /**
     * Changes speed behind a very short gain notch. Android's AudioTrack speed
     * path can expose a discontinuity when PlaybackParams changes with a
     * non-zero sample under the cursor; the notch puts that boundary at silence.
     * Used only between transitions, so the fade's own gain automation never
     * competes with it. The incoming deck is configured while silent instead.
     */
    @MainThread
    private fun setPlaybackSpeedClickless(player: ExoPlayer, target: Float) {
        cancelPendingSpeedChange()
        val parameters = player.playbackParameters
        if (abs(parameters.speed - target) < SPEED_CHANGE_EPSILON && parameters.pitch == 1f) return
        if (!player.isPlaying || player !== host.active() || !host.isIdle() || player.volume <= 0f) {
            player.setKeyLockedPlaybackSpeed(target)
            return
        }
        val generation = softSpeedGeneration
        val level = player.volume
        val itemIndex = player.currentMediaItemIndex
        val item = player.currentMediaItem
        val userSpeed = host.userPlaybackSpeed()
        // Publish ownership before launch: Standard/Main dispatch can defer
        // entry until after a pause, release, or a new arm cancels the reset.
        softSpeedPlayer = player
        softSpeedLevel = level
        softSpeedTarget = target
        softSpeedUserSpeed = userSpeed
        softSpeedItemIndex = itemIndex
        softSpeedItem = item
        softSpeedJob = host.scope.launch {
            try {
                for (step in 1..SPEED_NOTCH_STEPS) {
                    if (!ownsPendingSpeedChange(player, generation)) return@launch
                    player.volume = level * (1f - step.toFloat() / SPEED_NOTCH_STEPS)
                    delay(SPEED_NOTCH_STEP_MS)
                }
                if (!ownsPendingSpeedChange(player, generation)) return@launch
                settlePendingSpeed(player)
                delay(SPEED_NOTCH_HOLD_MS)
                for (step in 1..SPEED_NOTCH_STEPS) {
                    if (!ownsPendingSpeedChange(player, generation)) return@launch
                    player.volume = level * step.toFloat() / SPEED_NOTCH_STEPS
                    delay(SPEED_NOTCH_STEP_MS)
                }
                // A listener-speed change during fade-up must not leave the
                // old target installed when this reset relinquishes ownership.
                if (ownsPendingSpeedChange(player, generation)) settlePendingSpeed(player)
            } finally {
                if (generation == softSpeedGeneration) {
                    try {
                        if (ownsPendingSpeedChange(player, generation)) player.volume = level
                    } finally {
                        clearPendingSpeedChange(generation)
                    }
                }
            }
        }
    }

    private fun ownsPendingSpeedChange(player: ExoPlayer, generation: Long): Boolean =
        generation == softSpeedGeneration && softSpeedPlayer === player &&
            player === host.active() && host.isIdle() &&
            player.currentMediaItemIndex == softSpeedItemIndex && player.currentMediaItem == softSpeedItem

    private fun settlePendingSpeed(player: ExoPlayer) {
        val userSpeed = host.userPlaybackSpeed()
        val target = if (userSpeed == softSpeedUserSpeed) softSpeedTarget else deckSpeed(userSpeed, 1.0)
        val parameters = player.playbackParameters
        if (parameters.speed != target || parameters.pitch != 1f) player.setKeyLockedPlaybackSpeed(target)
    }

    private fun clearPendingSpeedChange(generation: Long) {
        if (generation != softSpeedGeneration) return
        softSpeedJob = null
        softSpeedPlayer = null
        softSpeedItem = null
        softSpeedItemIndex = 0
        softSpeedLevel = 1f
        softSpeedTarget = 1f
        softSpeedUserSpeed = 1f
    }

    companion object {
        /**
         * Hard deck-speed discipline: the beatmatch rate a deck may play at.
         * Returns `1.0f` when [raw] is not a beatmatch or not finite, and
         * strictly clamps to `[0.92f, 1.08f]`.
         */
        fun safeDeckSpeed(raw: Float, beatmatched: Boolean = true): Float {
            if (!beatmatched || !raw.isFinite()) return 1.0f
            return raw.coerceIn(0.92f, 1.08f)
        }

        /** [safeDeckSpeed] applied to a mix [rate] before [deckSpeed] stacks it with listener speed. */
        fun safeRateForDeck(rate: Double, beatmatched: Boolean = true): Double =
            safeDeckSpeed(rate.toFloat(), beatmatched).toDouble()

        /** Final `ExoPlayer` speed for a mix [rate]: listener speed stacked on [safeRateForDeck]. */
        fun deckSpeedSafe(user: Float, rate: Double, beatmatched: Boolean = true): Float =
            deckSpeed(user, safeRateForDeck(rate, beatmatched))

        /**
         * Applies a locally admitted physical stretch before the composite
         * player-speed cap. Invalid rates cannot bypass the deck-speed guard.
         */
        fun deckSpeedForAdmittedBlend(user: Float, admittedRate: Double): Float {
            val base = if (user.isFinite() && user in 0.25f..3f) user else 1f
            val rate = if (admittedRate.isFinite() &&
                admittedRate in MIN_INCOMING_RATE..MAX_INCOMING_RATE
            ) admittedRate.toFloat() else 1f
            return (base * rate).coerceIn(0.25f, 3f)
        }

        /** Grace after the incoming track starts before its position is trusted for phase. */
        const val LOCK_START_MS = 300L

        /** Phase readings per decision; the median of these is what gets corrected. */
        const val LOCK_SAMPLES = 5

        /** Under this the two beats are together as far as anyone can hear. */
        const val LOCK_DEADBAND_SECONDS = 0.008

        /** After a nudge: long enough for the audio already buffered to play out at the new speed. */
        const val LOCK_SETTLE_MS = 400L

        /** After a reading in phase, how long before looking again. */
        const val LOCK_IN_PHASE_MS = 500L

        /** How far a nudge moves the incoming speed. */
        const val NUDGE = 0.03f

        /** Longest single nudge; anything left over is corrected on the next reading. */
        const val MAX_NUDGE_MS = 1_500L

        /** Past this much of the blend the outgoing track is too far gone for its beat to matter. */
        const val LOCK_UNTIL = 0.9f

        /** Max phase disagreement in beats of the shared pulse before skipping nudge. */
        const val LOCK_MAX_BEATS = 0.3

        /** Retains the original pre-fade lead budget in outgoing media beats. */
        private const val TEMPO_CHANGE_PER_BEAT = 0.0075

        /** The ceiling on a phase-lock nudge stacked on a speed-up. */
        const val MAX_TOTAL_SPEED_UP = 1.12

        const val GLIDE_TICK_MS = 20L
        private const val GLIDE_WRITE_EPSILON = 0.0005f
        private const val GLIDE_MAX_WRITE = 0.00055f

        /** Short silence around an audible AudioTrack PlaybackParams update. */
        const val SPEED_NOTCH_STEPS = 2
        const val SPEED_NOTCH_STEP_MS = 2L
        const val SPEED_NOTCH_HOLD_MS = 2L
        const val SPEED_CHANGE_EPSILON = 0.0001f
    }
}
