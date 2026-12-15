package com.music.bitchord.playback.loopmix

import com.music.bitchord.playback.smart.LoopMix
import kotlin.math.max
import kotlin.math.min

/** Incoming player startup coordinates on the prepared deck timeline. */
object PlaybackIncomingStart {
    /** Mix seconds into the mix at which the incoming player starts, silent. */
    const val STARTUP_LEAD = 0.5

    /**
     * Upper bound on how long the standby incoming player may run silently before
     * [LoopMix.Clock.elementAt]. Vendor audio watchdogs (Xiaomi/HyperOS AudioTrackImpl
     * `isLongTimeZeroData`) pause any AudioTrack that writes 60 s of zero PCM, which
     * froze the standby deck 5.3 s before handover (-4.5 s late entry in m6-smoke).
     * 40 s keeps total zero-data AudioTrack lifetime (longest prepare lead 15 s + silent
     * run 40 s = 55 s) below 60 s while leaving every mix <= 40.5 s untouched.
     */
    const val MAX_SILENT_RUN_SECONDS = 40.0

    /**
     * Seconds before [inStartAt] at which the standby player calls `prepare()`.
     * Deferring `prepare()` prevents ExoPlayer from pre-buffering zero PCM into a
     * fresh AudioTrack 30+ s before the standby deck is due to start.
     */
    const val INCOMING_PREPARE_LEAD_SECONDS = 4.0

    /**
     * Seconds before [inStartAt] for an incoming source that is neither on the
     * device nor cached: resolving a stream can take longer than [INCOMING_PREPARE_LEAD_SECONDS],
     * and a late prepare enters the blend late. Together with [MAX_SILENT_RUN_SECONDS]
     * this keeps the standby AudioTrack's zero-data lifetime (55 s) below the 60 s
     * vendor watchdog.
     */
    const val STREAMING_PREPARE_LEAD_SECONDS = 15.0

    /** Prepare lead for [localOrCached] versus a source that still needs a network resolve. */
    fun prepareLeadSeconds(localOrCached: Boolean): Double =
        if (localOrCached) INCOMING_PREPARE_LEAD_SECONDS else STREAMING_PREPARE_LEAD_SECONDS

    /** True when the standby player should call `prepare()` now rather than idling a silent AudioTrack. */
    fun shouldPrepareIncoming(
        secondsUntilStart: Double,
        leadSeconds: Double = INCOMING_PREPARE_LEAD_SECONDS,
    ): Boolean = !secondsUntilStart.isFinite() || secondsUntilStart <= leadSeconds

    /**
     * The incoming player's start, computed from a plan clock alone:
     * startAt into the mix, at track position startTrack. The hold
     * branch can land the start after handoffAt (the vc64 freeze); the
     * clamp keeps at least STARTUP_LEAD of decode head-room before
     * elementAt so driveLoopMix cannot run out of mix before the start
     * (djmix23, vc65). Pure JVM, no renderer needed.
     */
    fun incomingStartFor(
        clock: LoopMix.Clock,
        handoverTrack: Double = clock.elementTrackTime,
    ): Pair<Double, Double> {
        val hold = clock.incomingHoldSec
        val element = clock.elementAt
        val base = if (hold > 1e-9) {
            minOf(max(STARTUP_LEAD, hold - 1.5), max(STARTUP_LEAD, element - 3.0))
        } else {
            STARTUP_LEAD
        }
        val silentFloor = max(STARTUP_LEAD, element - MAX_SILENT_RUN_SECONDS)
        var inStartAt = max(base, silentFloor)
        val tBase = handoverTrack - (element - inStartAt)
        if (tBase < 0.0 && handoverTrack >= 2.5) {
            inStartAt = max(inStartAt, (element - handoverTrack).coerceAtLeast(STARTUP_LEAD))
        }
        inStartAt = clampIncomingStartAt(inStartAt, element, STARTUP_LEAD)
        val inStartTrack = max(0.0, handoverTrack - (element - inStartAt))
        return inStartAt to inStartTrack
    }

    /** Latest cue: at least [startupLead] before elementAt when feasible. */
    fun clampIncomingStartAt(inStartAt: Double, elementAt: Double, startupLead: Double = STARTUP_LEAD): Double {
        val latest = (elementAt - startupLead).coerceAtLeast(startupLead)
        return min(inStartAt, latest)
    }
}
