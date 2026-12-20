package com.music.bitchord.playback.djmix

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.MixStateKind
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.closeLoopRendererLater
import com.music.bitchord.playback.smart.RetireGuard
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.MixDebug
import com.music.bitchord.playback.smart.SeekAction
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.CountdownStabilizer
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.TransitionMoves
import com.music.bitchord.playback.smart.shouldDeclineToMix
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.roundToLong

internal fun LoopMixSession.canAdoptIncomingPlayer(
    into: Player,
    incomingStarted: Boolean,
    nowNanos: Long,
): Boolean =
    canAdoptSessionPlayer(incomingStarted) && into.playbackState == Player.STATE_READY &&
        inPort?.takeUnless { it.interrupted }?.presentedSeconds(nowNanos, into.isPlaying) != null

/**
 * Owns live loop mix clock tracking, tempo alignment, beat publishing,
 * handoff execution, and clean/abnormal session teardown (M9 slice C-5 part 2).
 */
@OptIn(UnstableApi::class)
internal class LoopMixDriver(
    private val host: LoopDriverHost,
    private val state: LoopDriverState,
    private val armDriver: LoopArmDriver,
) {
    companion object {
        private const val TAG = "CrossfadeController"
        const val LOOP_ALIGN_ROUNDS = 5
        const val LOOP_ALIGN_SAMPLES = 15
        const val LOOP_ALIGN_SAMPLE_MS = 30L
        const val LOOP_ALIGN_SETTLE_SECONDS = 1.2
        const val LOOP_END_MARGIN_SECONDS = 0.3
        const val LOOP_WRAP_MS = 400L
        const val LOOP_ANNOUNCE_MS = 2_000L
        const val LOOP_RENDERER_CLOSE_DELAY_MS = 1_500L
        const val LOOP_SUPPRESSION_MS = 90_000L
        private const val IN_PORT_POST_RELEASE_GRACE_MS = 250L
    }

    private var inPortPostReleaseInterruptSinceMs = -1L

    /** The mix is running: starts the incoming player, aligns it, hands the session over, and ends. */
    fun driveLoopMix() {
        if (rejectLiveCrown()) return
        val session = state.loopSession ?: return host.finish()
        val out = host.outgoing ?: return loopBail("no outgoing player")
        val into = host.incoming ?: return loopBail("no incoming player")
        val sessionPlayer = if (host.handedOff) into else out
        if (session.inPort?.interrupted != true) inPortPostReleaseInterruptSinceMs = -1L
        if (session.outPort?.interrupted == true) {
            return loopBail("a sink was flushed", settle = false)
        }
        val mStateMix = host.mixExecutor.currentState()
        val syncPausedMix = mStateMix.userPaused ||
            (mStateMix as? MixState.Running)?.focusPaused == true ||
            (mStateMix as? MixState.HandingOver)?.focusPaused == true
        if (syncPausedMix) {
            out.playWhenReady = false
            into.playWhenReady = false
            return
        }
        if (sessionPlayer.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            // Do not write playWhenReady onto the focus-owning sessionPlayer; mirror transient
            // suppression onto the shadow deck so it cannot advance past handover.
            val shadow = if (host.handedOff) out else into
            if (shadow.playWhenReady) shadow.playWhenReady = false
            return
        }
        if (!host.handedOff && state.loopIncomingStarted && !into.playWhenReady) {
            into.playWhenReady = true
        }
        if (!sessionPlayer.playWhenReady) {
            AutomixTelemetry.event(
                "mix.pause.detected",
                mapOf(
                    "site" to "driveLoopMix",
                    "playWhenReady" to sessionPlayer.playWhenReady,
                    "playbackState" to sessionPlayer.playbackState,
                    "isPlaying" to sessionPlayer.isPlaying,
                    "volume" to sessionPlayer.volume,
                    "changeReason" to host.lastPlayWhenReadyChangeReason,
                    "handedOff" to host.handedOff,
                    "tookOver" to (session.outPort?.tookOver == true),
                    "positionMs" to sessionPlayer.currentPosition,
                    "loopIncomingStarted" to state.loopIncomingStarted,
                    "inStartAtMs" to (session.inStartAt * 1000).roundToLong(),
                    "handoffAtMs" to (session.clock.handoffAt * 1000).roundToLong(),
                ),
            )
            return loopBail("paused", settle = true)
        }
        if (state.loopCleanupContendedSession === session && session.inPort?.interrupted != true) return finishLoop()
        val now = System.nanoTime()
        val m = session.mixSeconds(now, out.isPlaying) ?: return
        if (m >= session.clock.releaseAt) host.mixExecutor.requestCaptureFreeze(session.renderer, "release_at")
        val inPort = session.inPort
        if (inPort?.interrupted == true) {
            if (m < session.clock.releaseAt) {
                AutomixTelemetry.event(
                    "mix.inport.interrupted.pre_release",
                    mapOf(
                        "mMs" to (m * 1000).roundToLong(),
                        "releaseAtMs" to (session.clock.releaseAt * 1000).roundToLong(),
                        "handedOff" to host.handedOff,
                    ),
                )
                inPort.interrupted = false
                inPortPostReleaseInterruptSinceMs = -1L
                state.loopAlignJob?.cancel()
                state.loopAlignJob = null
                startLoopAlignment(session)
            } else if (into.playbackState == Player.STATE_READY) {
                inPort.interrupted = false
                inPortPostReleaseInterruptSinceMs = -1L
            } else {
                val nowMs = host.nowMs()
                if (inPortPostReleaseInterruptSinceMs < 0L) inPortPostReleaseInterruptSinceMs = nowMs
                if (nowMs - inPortPostReleaseInterruptSinceMs >= IN_PORT_POST_RELEASE_GRACE_MS) {
                    return loopBail("a sink was flushed", settle = false)
                }
                return
            }
        }
        if (!state.loopIncomingPrepared &&
            com.music.bitchord.playback.loopmix.PlaybackIncomingStart.shouldPrepareIncoming(
                session.inStartAt - m, armDriver.incomingPrepareLeadSeconds(state.loopInItem),
            )
        ) {
            armDriver.ensureIncomingPrepared(into)
        }
        if (!state.loopIncomingStarted && m >= session.inStartAt) {
            armDriver.ensureIncomingPrepared(into)
            into.playWhenReady = true
            state.loopIncomingStarted = true
            host.yieldAnalysis()
        }
        if (state.loopIncomingStarted && state.loopAlignJob == null && into.isPlaying &&
            session.inPort?.positionUs != C.TIME_UNSET && m >= session.inStartAt + LOOP_ALIGN_SETTLE_SECONDS
        ) {
            startLoopAlignment(session)
        }
        val visualEnd = session.clock.releaseAt
        if (m >= 0.0) AutoMixVisualFeed.start(host.visualGeneration, m.coerceAtMost(visualEnd))
        if (!host.handedOff && m >= session.clock.adoptionAt) {
            if (session.canAdoptIncomingPlayer(into, state.loopIncomingStarted, now)) {
                host.handOff(out, into, m, visualEnd)
            } else if (!state.deferredHandoffLogged) {
                state.deferredHandoffLogged = true
                AutomixTelemetry.event(
                    "mix.handoff.deferred",
                    mapOf(
                        "mMs" to (m * 1000).roundToLong(),
                        "inStartAtMs" to (session.inStartAt * 1000).roundToLong(),
                        "adoptionAtMs" to (session.clock.adoptionAt * 1000).roundToLong(),
                    ),
                )
            }
        }
        if (m >= 0.0) {
            AutoMixVisualFeed.advance(host.visualGeneration, m.coerceAtMost(visualEnd), visualEnd)
            if (m >= visualEnd) AutoMixVisualFeed.complete(host.visualGeneration)
        }
        publishLoopBeat(session, m, now)
        announceLoopPosition()
        if (m >= session.handoverMixSec + LOOP_END_MARGIN_SECONDS) finishLoop()
    }

    /** No callback work: contradictory local evidence is checked on the ticker. */
    fun rejectLiveCrown(): Boolean {
        val plan = state.loopSession?.plan ?: state.loopTarget ?: return false
        if (!armDriver.isCrown(plan)) return false
        val outItem = state.loopOutItem ?: return false
        val inItem = state.loopInItem ?: return false
        val reason = armDriver.retainedPlanRefusal(
            plan, host.analysisFor(outItem), host.analysisFor(inItem),
            host.lyricSpans[outItem.mediaId]?.spans, host.lyricSpans[inItem.mediaId]?.spans,
        ) ?: return false
        if (state.loopSession?.outPort?.tookOver == true) {
            loopBail(reason, settle = false, preserveSeek = false, deferDisarm = false, force = false)
        } else {
            loopFallBack(reason)
        }
        return true
    }

    /**
     * Puts the incoming player exactly in step with the deck it takes over
     * from, while it is still silent: measures the offset on both sinks' own
     * clocks, and has its sink drop frames or insert silence to cancel it.
     */
    fun startLoopAlignment(session: LoopMixSession) {
        val job = host.scope.launch {
            try {
                repeat(LOOP_ALIGN_ROUNDS) { round ->
                    val samples = ArrayList<Double>(LOOP_ALIGN_SAMPLES)
                    repeat(LOOP_ALIGN_SAMPLES) {
                        session.offsetNow(System.nanoTime())?.let(samples::add)
                        delay(LOOP_ALIGN_SAMPLE_MS)
                    }
                    if (samples.size < LOOP_ALIGN_SAMPLES / 2) return@launch
                    samples.sort()
                    val error = samples[samples.size / 2]
                    val spread = samples.last() - samples.first()
                    Log.d(
                        TAG,
                        "loop align $round: incoming ${"%+.2f".format(Locale.ROOT, error * 1000)}ms against the deck " +
                            "(spread ${"%.2f".format(Locale.ROOT, spread * 1000)}ms)",
                    )
                    session.recordAligned(error)
                    if (LoopMixSession.aligned(error)) return@launch
                    val port = session.inPort
                    val lead = if (port != null && port.processedUs != C.TIME_UNSET && port.positionUs != C.TIME_UNSET) {
                        ((port.processedUs - port.positionUs).coerceAtLeast(0L)) / 1e6
                    } else {
                        1.0
                    }
                    session.correct(error)
                    delay(((lead + 0.15) * 1000).roundToLong().coerceIn(250L, 2500L))
                }
                session.offsetNow(System.nanoTime())?.let {
                    session.recordAligned(it)
                    Log.d(TAG, "loop align: left at ${"%+.2f".format(Locale.ROOT, it * 1000)}ms")
                }
            } finally {
                if (state.loopAlignJob != null && state.loopAlignJob === coroutineContext[Job]) state.loopAlignJob = null
            }
        }
        state.loopAlignJob = job
    }

    /** The scrubber's beat pulse, on the mix's own beats (they move through the ramp). */
    fun publishLoopBeat(session: LoopMixSession, m: Double, now: Long) {
        if (m < 0) return
        val (beat, _) = session.clock.beatAt(m)
        val times = session.clock.beatTimes
        if (beat == state.lastLoopBeat || beat !in 0 until times.size - 1) return
        state.lastLoopBeat = beat
        val beatMs = ((times[beat + 1] - times[beat]) * 1000).toFloat()
        val anchor = now - ((m - times[beat]) * 1e9).roundToLong()
        AppSettings.updateLegacyMixVisuals(host.legacyMixingRetired) {
            it.copy(blend = MixBlend(beatMs = beatMs, beatAnchorNanos = anchor, playing = true))
        }
    }

    /**
     * Re-anchors the session's controllers on the mix's playhead: at every loop
     * wrap (a deliberate jump back) and every couple of seconds through the
     * ramp, where the song runs at the ramp's tempo rather than at 1x.
     */
    fun announceLoopPosition() {
        val position = loopPositionMs() ?: return
        val now = host.nowMs()
        val wrapped = state.lastLoopPositionMs >= 0 && position < state.lastLoopPositionMs - LOOP_WRAP_MS
        state.lastLoopPositionMs = position
        if (wrapped || now - state.lastLoopAnnounceAt >= LOOP_ANNOUNCE_MS) {
            state.lastLoopAnnounceAt = now
            host.onMixPositionJump(wrapped)
        }
    }

    /**
     * Where the session's song is during a loop mix, from the mix's own clock:
     * looping, following the ramp, and on its own after the release. Null
     * outside one, where the player's own position is the truth.
     */
    fun loopPositionMs(): Long? {
        if (!host.isLoopRunning()) return null
        val session = state.loopSession ?: return null
        val playing = host.outgoing?.isPlaying ?: return null
        val m = session.mixSeconds(System.nanoTime(), playing) ?: return null
        if (m < 0) return null
        val side = if (host.handedOff) LoopMix.Side.IN else LoopMix.Side.OUT
        val position = LoopMix.positionAt(session.clock, side, m) ?: return null
        return (position * 1000).roundToLong()
    }

    /** The mix played out: the incoming player is the song, the outgoing one is retired. */
    fun finishLoop() {
        inPortPostReleaseInterruptSinceMs = -1L
        val session = state.loopSession ?: return host.finish()
        host.mixExecutor.requestCaptureFreeze(session.renderer, "finish")
        captureLoopExitObservation(session)
        val out = host.outgoing
        val into = host.incoming
        val wasIncomingStarted = state.loopIncomingStarted
        val nowNanos = System.nanoTime()
        val outReading = session.outPort?.readPresentedPosition(nowNanos, out?.isPlaying == true)
        val inReading = if (wasIncomingStarted) session.inPort?.readPresentedPosition(nowNanos, into?.isPlaying == true) else null
        val contended = outReading?.contended == true || inReading?.contended == true
        if (contended && (if (host.handedOff) into?.playWhenReady else out?.playWhenReady) == true &&
            session.outPort?.interrupted != true && session.inPort?.interrupted != true
        ) {
            if (state.loopCleanupContendedSession !== session) {
                state.loopCleanupContendedSession = session
                state.loopCleanupContendedSinceNanos = nowNanos
            }
            if (nowNanos - state.loopCleanupContendedSinceNanos < 100_000_000L) return
            loopBail("loop-cleanup-clock-contention-timeout", settle = false, preserveSeek = true, deferDisarm = true)
            return
        }
        state.loopCleanupContendedSession = null
        state.loopCleanupContendedSinceNanos = 0L
        val m = outReading?.seconds?.let { it - session.plan.out.loopStart }
        val incomingNow = inReading?.seconds
        val violations = session.renderer.exitGateViolations()
        val abnormal = when {
            out == null || into == null -> "loop-cleanup-missing-player"
            session.outPort?.interrupted == true || session.inPort?.interrupted == true -> "loop-cleanup-interrupted"
            !(if (host.handedOff) into.playWhenReady else out.playWhenReady) -> "loop-cleanup-paused"
            m == null -> "loop-cleanup-clock-unavailable"
            m < session.handoverMixSec -> "loop-cleanup-before-splice"
            violations != 0 -> "loop-cleanup-exit-gate"
            wasIncomingStarted && (!out.isPlaying || !into.isPlaying ||
                into.playbackState != Player.STATE_READY ||
                incomingNow == null) -> "loop-cleanup-incoming-unavailable"
            !wasIncomingStarted && (!out.playWhenReady || !out.isPlaying) -> "loop-cleanup-outgoing-unavailable"
            else -> null
        }
        if (abnormal != null) {
            loopBail(abnormal, settle = false, preserveSeek = true, deferDisarm = true)
            return
        }
        host.lastCompleteReason = "loop-complete"
        val plan = session.plan
        if (host.outgoingAnalysis.bpm <= 0) host.outgoingAnalysis = host.outgoingAnalysis.copy(bpm = plan.out.bpm)
        if (host.incomingAnalysis.bpm <= 0) host.incomingAnalysis = host.incomingAnalysis.copy(bpm = plan.inn.bpm)
        host.tailDurationMs = RetireGuard.loopTailMs(plan.exitTailSeconds)
        state.loopScript?.let { script ->
            val counts = MixDebug.counts()
            Log.i("AutomixScript", TransitionMoves.scriptJson(script, counts[0], counts[1], counts[2]))
            Log.i("BitChordPhrase", TransitionMoves.phraseLine(script.choice))
        }
        val expectedHandoverMs = (session.handoverTrack * 1000).roundToLong()
        val heardInSecRaw = runCatching { session.renderer.heard(LoopMixRenderer.IN) }.getOrNull()
        val heardValidSec = heardInSecRaw?.takeIf { it.isFinite() && it != 0.0 &&
            it >= session.plan.inn.loopStart - 0.05 }
        // P1 #3: cleanup target uses the same geometry as LoopMixSession.incomingTrackNow
        // (handoverTrack + mix offset). The outgoing sink renders the mix ahead by the
        // limiter latency, so heard mix time is deck time: there is no latency term.
        val targetSec = session.handoverTrack + (m!! - session.handoverMixSec)
        val targetMs = (targetSec * 1000).roundToLong()
        host.handoverExpectedMs = expectedHandoverMs
        host.handoverHeardMs = heardValidSec?.let { (it * 1000).roundToLong() } ?: -1L
        host.handoverTargetMs = targetMs
        val driftMs = incomingNow?.let { ((targetSec - it) * 1000).roundToLong() }
        val playerDriftMs = targetMs - into!!.currentPosition
        val clockDrifted = driftMs != null && abs(driftMs) > 150L
        val playerDrifted = abs(playerDriftMs) > 150L
        // P1 #3: a restarted AudioTrack can briefly publish an old timestamp even
        // when ExoPlayer has caught up. Seek only when both clocks confirm real
        // drift in the SAME direction (same sign): opposite signs contradict and
        // must not seek (e.g. sink +500ms vs Exo -500ms).
        val sameDirection = driftMs != null &&
            ((driftMs > 0L && playerDriftMs > 0L) || (driftMs < 0L && playerDriftMs < 0L))
        val driftRecovery = wasIncomingStarted && clockDrifted && playerDrifted && sameDirection
        // The incoming sink is silent until its own clock reaches the handover point and
        // fades in there, so a clock past it means the listener is already hearing this
        // player. Repositioning it then is a jump in the music (vc120: a ~0.9 s one, after
        // the standby AudioTrack's clock had stalled), which no residual offset is worth.
        // Before that it is muted: the seek only changes where it comes in, and it stays.
        val incomingAudible = incomingNow != null && incomingNow >= session.handoverTrack
        val driftAccepted = driftRecovery && incomingAudible
        val recoverySeek = !wasIncomingStarted || (driftRecovery && !incomingAudible)
        if (driftAccepted) {
            AutomixTelemetry.event(
                "mix.seek",
                mapOf(
                    "phase" to host.phaseName, "reason" to "loop-handover-drift-accepted-audible",
                    "expectedHandoverMs" to expectedHandoverMs,
                    "actualHeardMs" to host.handoverHeardMs, "targetMs" to targetMs,
                    "driftMs" to driftMs,
                    "playerDriftMs" to playerDriftMs,
                    "incomingNowMs" to incomingNow?.let { (it * 1000).roundToLong() },
                ),
            )
        }
        if (recoverySeek) {
            // The seek flushes the silent B sink. Keep its level and start the existing
            // 25 ms splice at the first valid recovered PCM, not at the now-past H.
            if (!session.prepareIncomingRecovery(targetMs.coerceAtLeast(0L) * 1000L)) {
                loopBail("loop-cleanup-incoming-arm-replaced", settle = false, preserveSeek = true, deferDisarm = true)
                return
            }
            val reason = if (wasIncomingStarted) "loop-handover-drift-recovery" else "loop-handover-unstarted-recovery"
            host.lastCompleteReason = reason
            AutomixTelemetry.event(
                "mix.seek",
                mapOf(
                    "phase" to host.phaseName, "reason" to reason,
                    "expectedHandoverMs" to expectedHandoverMs,
                    "actualHeardMs" to host.handoverHeardMs, "targetMs" to targetMs,
                    "driftMs" to driftMs,
                    "playerDriftMs" to playerDriftMs,
                ),
            )
            AutomixTelemetry.noteSeekOrigin("app:finishLoop-$reason")
            into.seekTo(targetMs.coerceAtLeast(0L))
            armDriver.ensureIncomingPrepared(into)
        }
        if (!wasIncomingStarted) {
            armDriver.ensureIncomingPrepared(into!!)
            state.loopIncomingStarted = true
            into.playWhenReady = true
        }
        if (!host.handedOff) host.handOff(out!!, into!!, m, session.clock.releaseAt)
        if (state.loopSession !== session) return
        if (!host.handedOff) {
            loopBail("loop-cleanup-adoption-refused", settle = false, preserveSeek = true, deferDisarm = true)
            return
        }
        if (m >= session.clock.releaseAt) AutoMixVisualFeed.complete(host.visualGeneration)
        state.loopAlignJob?.cancel()
        state.loopAlignJob = null
        // P1 #3: after a seek the player sits on the target by construction;
        // recording its position fabricates a near-zero aligned error. Only a
        // sink timestamp measures presented alignment, so recovery seeks and
        // large contradictory clocks leave alignment unmeasured (NaN sentinel,
        // reported as phase-unmeasured by verify). A stale sink alone (player
        // already at target, no seek) still falls back to the player position.
        val contradictory = clockDrifted && playerDrifted && !sameDirection
        val alignedNow = when {
            recoverySeek || contradictory -> null
            clockDrifted -> into.currentPosition / 1000.0
            else -> incomingNow
        }
        if (alignedNow != null) session.recordAligned(alignedNow - targetSec)
        Log.d(
            TAG,
            "loop mix cleanup: incoming ${"%+.2f".format(Locale.ROOT, session.alignedErrorMs)}ms " +
                "against the deck at the handover",
        )
        host.outgoing?.volume = 0f
        captureLoopExitObservation(session)
        session.outPort?.disarm()
        // Completion releases transport ownership, not the surviving B envelope. A
        // cancellation still uses disarm(), which must never carry gain into a new item.
        session.completeIncomingHandover()
        into.currentMediaItem?.mediaId?.let { survivingInId ->
            val sr = 48_000
            val actualInEndFrame = ((alignedNow ?: targetSec).coerceAtLeast(session.handoverTrack) * sr).roundToLong()
            val handoff = com.music.bitchord.djmix.core.contracts.TerminalHandoffState(
                firstStillPlayableInFrame = actualInEndFrame,
                outConsumedStartFrame = (session.plan.out.loopStart * sr).roundToLong(),
                outConsumedEndFrame = ((session.plan.out.loopStart + session.clock.releaseAt) * sr).roundToLong(),
                inConsumedStartFrame = (session.plan.inn.loopStart * sr).roundToLong(),
                inConsumedEndFrame = actualInEndFrame,
                handoverRenderFrame = (session.handoverMixSec * sr).roundToLong(),
            )
            host.pairPreparer?.recordCompletedHandoff(survivingInId, handoff)
        }
        state.loopSession = null
        state.loopIncomingPrepared = false
        AutomixTelemetry.event("mix.exit.gate", mapOf("violations" to violations))
        runCatching {
            val aligned = session.alignedErrorMs
            val phaseErr = if (wasIncomingStarted && aligned.isFinite()) aligned else Double.NaN
            val vr = com.music.bitchord.playback.smart.MixVerify.verify(0.0, 0.0f, phaseErr, violations)
            AutomixTelemetry.event(
                "mix.verify",
                mapOf(
                    "ok" to (vr.ok && phaseErr.isFinite()),
                    "reasons" to if (phaseErr.isFinite()) vr.reasons.joinToString(",") else "phase-unmeasured",
                    "phaseErrorMs" to phaseErr.takeIf { it.isFinite() },
                    "exitGateViolations" to violations,
                    "scope" to "phase-and-exit-gate-only",
                ),
            )
        }

        host.yieldAnalysis()
        host.finish()
        closeLater(session.renderer)
    }

    fun loopBail(
        reason: String,
        settle: Boolean = true,
        preserveSeek: Boolean = false,
        deferDisarm: Boolean = false,
    ) = loopBail(reason, settle, preserveSeek, deferDisarm, force = true)

    fun loopBail(
        reason: String,
        settle: Boolean = true,
        preserveSeek: Boolean = false,
        deferDisarm: Boolean = false,
        force: Boolean,
    ) {
        inPortPostReleaseInterruptSinceMs = -1L
        val currentSession = state.loopSession
        if (!force && (host.isLoopRunning() || currentSession?.outPort?.tookOver == true || host.handedOff)) {
            val freezeKey = freezeDedupKey(
                "loopBail:${host.phaseName}:$reason",
                host.outgoing?.currentMediaItem?.mediaId,
                host.incoming?.currentMediaItem?.mediaId,
            )
            if (freezeKey != host.lastFreezeLogKey) {
                host.lastFreezeLogKey = freezeKey
                AutomixTelemetry.event(
                    "mix.freeze.onInterruption",
                    mapOf("phase" to host.phaseName, "reason" to reason),
                )
            }
            return
        }
        host.cancelAutoMixVisual()
        host.lastCompleteReason = reason
        if (host.initiatingExitReason == null) host.initiatingExitReason = reason
        state.loopCleanupContendedSession = null
        state.loopCleanupContendedSinceNanos = 0L
        val session = state.loopSession
        session?.let { host.mixExecutor.requestCaptureFreeze(it.renderer, "bail") }
        if (session != null) captureLoopExitObservation(session)
        val bailPlan = session?.plan
        if (bailPlan != null) {
            if (host.outgoingAnalysis.bpm <= 0) host.outgoingAnalysis = host.outgoingAnalysis.copy(bpm = bailPlan.out.bpm)
            if (host.incomingAnalysis.bpm <= 0) host.incomingAnalysis = host.incomingAnalysis.copy(bpm = bailPlan.inn.bpm)
        }
        if (state.loopRefusal.isNullOrBlank()) state.loopRefusal = reason
        Log.d(TAG, "loop mix stops (${host.phaseName}): $reason")
        armDriver.discardPrime()
        state.loopBuildJob?.cancel()
        state.loopBuildJob = null
        state.loopAlignJob?.cancel()
        state.loopAlignJob = null
        val out = host.outgoing
        val into = host.incoming
        val wasHandedOff = host.handedOff
        val m = session?.mixSeconds(System.nanoTime(), playing = false)
        val tookOver = session?.outPort?.tookOver == true
        val defer = SeekAction.shouldDeferLoopDisarm(deferDisarm, tookOver)
        if (defer && session != null) {
            if (wasHandedOff) session.inPort?.disarm()
            host.tailLoopSession = session
        } else {
            session?.outPort?.disarm()
            session?.inPort?.disarm()
        }
        if (!tookOver && !wasHandedOff) {
            into?.volume = 0f
            into?.playWhenReady = false
        }
        val target: Long? = when {
            session == null -> null
            wasHandedOff -> m?.let { LoopMix.positionAt(session.clock, LoopMix.Side.IN, it) }?.let { (it * 1000).roundToLong() }
            tookOver -> (m?.takeIf { it >= 0 }?.let { LoopMix.positionAt(session.clock, LoopMix.Side.OUT, it) }
                ?: session.plan.out.loopStart).let { (it * 1000).roundToLong() }
            else -> null
        }
        state.loopSession = null
        state.loopIncomingPrepared = false
        host.finish()
        if (!defer) {
            session?.renderer?.let(::closeLater)
        } else if (!host.isTail()) {
            host.disarmTailLoopSession()
        }
        val sessionPlayer = if (wasHandedOff) into else out
        if (sessionPlayer != null && target != null && !preserveSeek && (settle || (!wasHandedOff && tookOver))) {
            AutomixTelemetry.noteSeekOrigin("app:loopBail-$reason")
            sessionPlayer.seekTo(target)
        }
    }

    fun captureLoopExitObservation(session: LoopMixSession) {
        val port = session.outPort ?: return
        host.capturedLoopTookOver = port.tookOver
        host.capturedTakeoverSpliceBufferStatus = port.takeoverSpliceBufferStatus
    }

    fun loopFallBack(reason: String) {
        val failedPlan = state.loopSession?.plan ?: state.loopTarget ?: state.loopPlanned
        val failedTechnique = failedPlan?.let { host.nativeRouteFields(it)["technique"] as String } ?: "unknown-native"
        host.routeRefusal(
            "mix.arm.death", reason, "prepared", failedTechnique, "classic",
            coarseDecline = host.nativeBinding?.coarseDecline
                ?: state.loopOutAnalysis?.let { out -> state.loopInAnalysis?.let { inn -> shouldDeclineToMix(out, inn) } },
        )
        val fbKey = "$reason|${host.phaseName}"
        if (fbKey != host.lastFallbackLogKey) {
            host.lastFallbackLogKey = fbKey
            host.routeRefusal(
                "mix.loop.fallback", reason, "prepared", failedTechnique, "classic",
                coarseDecline = host.nativeBinding?.coarseDecline
                    ?: state.loopOutAnalysis?.let { out -> state.loopInAnalysis?.let { inn -> shouldDeclineToMix(out, inn) } },
            )
        }
        Log.d(TAG, "loop mix falls back to a blend: $reason")
        host.lastFireFallbackReason = reason
        val pairKey = state.loopOutItem?.let { o -> state.loopInItem?.let { i -> "${o.mediaId}->${i.mediaId}" } }
            ?: state.loopPlanKey?.substringBefore("|")
        if (pairKey != null) {
            host.pairPreparer?.recordTiming(
                outId = pairKey.substringBefore("->"),
                inId = pairKey.substringAfter("->", ""),
                fallbackReason = reason,
            )
            host.countdownStabilizer.onRungFailed(
                pairKey, host.scrubEpoch, CountdownStabilizer.Family.LOOP, suppressBridgeToo = true,
            )
            host.loopSuppressedPair = pairKey
            host.loopSuppressedUntil = host.nowMs() + LOOP_SUPPRESSION_MS
        }
        state.loopPlanned = null
        state.loopScript = null
        state.loopPlanKey = null
        host.lastSmartPlan = null
        host.lastSmartPlanStartMs = 0L
        host.pinnedCatchUpKey = null
        host.pinnedCatchUpPlan = null
        state.loopRefusal = reason
        val previousFallback = host.routingFallback
        host.routingFallback = true
        try {
            // An explicit native->classic fallback is a real teardown, not a user interruption:
            // it must bail even while LOOP_RUNNING. The pre-extraction controller called the
            // 4-arg loopBail (force = true); passing force = false here froze the mixer instead.
            loopBail(reason, settle = false, preserveSeek = false, deferDisarm = false, force = true)
        } finally {
            if (!host.isTail()) host.routingFallback = previousFallback
        }
        val curState = host.mixExecutor.currentState()
        if (!host.isLoopRunning() && curState.pair != null &&
            curState.stateKind !in setOf(MixStateKind.IDLE, MixStateKind.DONE, MixStateKind.FAILED, MixStateKind.SUSPENDED)
        ) {
            host.mixExecutor.dispatch(
                MixEvent.RendererError(
                    code = FailureKind.RENDERER_RUNTIME_ERROR,
                    message = reason,
                    recoverable = false,
                ),
            )
        }
        if (host.isIdle() && !host.inFallbackReplan) {
            host.inFallbackReplan = true
            try {
                val p = host.active()
                val dur = p.duration
                if (AppSettings.smartFadeEnabled.value && p.hasNextMediaItem() && dur != C.TIME_UNSET && dur > 0L &&
                    (!host.isNativeRendererAvailable(p) || host.mixExecutor.currentState() is MixState.Failed)
                ) {
                    host.considerSmartTransition(dur)
                    host.publishAutomixDetail()
                }
            } finally {
                host.inFallbackReplan = false
            }
        }
    }

    fun closeLater(renderer: LoopMixRenderer) {
        // Raw retirement must never revisit session ports: they may already serve a newer session.
        if (host.mixExecutor.retireCaptureRenderer(renderer, LOOP_RENDERER_CLOSE_DELAY_MS)) return
        closeLoopRendererLater(host.scope, LOOP_RENDERER_CLOSE_DELAY_MS, renderer)
    }

    fun closeSessionOffThread(session: LoopMixSession?) {
        // Port teardown/retirement admission must survive cancellation of the player scope.
        session?.close()
    }
}
