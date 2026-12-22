package com.music.bitchord.playback.engine

import android.os.SystemClock
import com.music.bitchord.playback.AudioOutputStatus

/**
 * Process-wide snapshot of the QA/G4 audio diagnostics, refreshed by the engine poll loop
 * (and on demand by QA STATUS / handover telemetry). Reads the native lock-free callback
 * histogram, lostEvents counter and ERB unmasker timers plus the writer's measured pre-sink
 * true peak and the active output route. No audio-thread work happens here.
 */
internal object EngineQaMetrics {
    @Volatile var callbackP50Us: Long = 0L
        private set
    @Volatile var callbackP95Us: Long = 0L
        private set
    @Volatile var callbackP99Us: Long = 0L
        private set
    @Volatile var callbackMaxUs: Long = 0L
        private set
    @Volatile var callbackCount: Long = 0L
        private set
    @Volatile var lostEvents: Long = 0L
        private set
    @Volatile var erbElapsedUs: Long = 0L
        private set
    @Volatile var erbMaxUs: Long = 0L
        private set
    @Volatile var erbTotalUs: Long = 0L
        private set
    @Volatile var erbCalls: Long = 0L
        private set
    @Volatile var preSinkTruePeakDbtp: Float? = null
        private set
    @Volatile var routeType: String = "other"
        private set
    @Volatile var routeCeilingDbtp: Float = -1f
        private set
    @Volatile var updatedAtElapsedMs: Long = 0L
        private set

    private val stats = LongArray(10)
    @Volatile private var lastRefreshElapsedMs = 0L

    @Synchronized
    fun refresh(out: EngineOutput?, throttleMs: Long = 100L) {
        val now = SystemClock.elapsedRealtime()
        if (throttleMs > 0L && lastRefreshElapsedMs != 0L && now - lastRefreshElapsedMs < throttleMs) {
            refreshRouteAndPeak(out)
            return
        }
        lastRefreshElapsedMs = now
        if (out != null) {
            out.fillCallbackStats(stats)
            callbackP50Us = stats[0]
            callbackP95Us = stats[1]
            callbackP99Us = stats[2]
            callbackMaxUs = stats[3]
            callbackCount = stats[4]
            lostEvents = stats[5]
            erbElapsedUs = stats[6]
            erbMaxUs = stats[7]
            erbTotalUs = stats[8]
            erbCalls = stats[9]
        }
        refreshRouteAndPeak(out)
        updatedAtElapsedMs = now
    }

    private fun refreshRouteAndPeak(out: EngineOutput?) {
        val snapshot = AudioOutputStatus.current.value
        routeType = AudioOutputStatus.routeType(snapshot)
        routeCeilingDbtp = AudioOutputStatus.mixLimiterCeilingDb(snapshot)
        if (out != null) preSinkTruePeakDbtp = out.preSinkTruePeakDbtp
    }

    @Synchronized
    fun fields(out: EngineOutput?, throttleMs: Long = 0L): Map<String, Any?> {
        refresh(out, throttleMs)
        return mapOf(
            "callbackP50Us" to callbackP50Us,
            "callbackP95Us" to callbackP95Us,
            "callbackP99Us" to callbackP99Us,
            "callbackMaxUs" to callbackMaxUs,
            "callbackCount" to callbackCount,
            "lostEvents" to lostEvents,
            "erbElapsedUs" to erbElapsedUs,
            "erbMaxUs" to erbMaxUs,
            "erbTotalUs" to erbTotalUs,
            "erbCalls" to erbCalls,
            "preSinkTruePeakDbtp" to preSinkTruePeakDbtp,
            "routeType" to routeType,
            "routeCeilingDbtp" to routeCeilingDbtp,
        )
    }

    /** ERB fields for analysis/stem telemetry events (no engine refresh needed). */
    fun erbFields(): Map<String, Any?> = mapOf(
        "erbElapsedUs" to erbElapsedUs,
        "erbMaxUs" to erbMaxUs,
        "erbTotalUs" to erbTotalUs,
        "erbCalls" to erbCalls,
    )
}
