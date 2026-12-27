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
    // Null means there is currently no engine handle to measure, never zero fallbacks.
    @Volatile var soloRingHits: Long? = null
        private set
    @Volatile var soloDirectFallbacks: Long? = null
        private set
    @Volatile var preRenderFallbackBlocks: Long? = null
        private set
    @Volatile var preRenderWaitEvents: Long? = null
        private set
    @Volatile var preSinkTruePeakDbtp: Float? = null
        private set
    @Volatile var routeType: String = "other"
        private set
    @Volatile var routeCeilingDbtp: Float = -1f
        private set
    @Volatile var updatedAtElapsedMs: Long = 0L
        private set

    private val stats = LongArray(14)
    @Volatile private var lastRefreshElapsedMs = 0L

    private fun clearMechanismCounters() {
        // These counters are per native handle, not process-wide. Do not
        // retain or invent an engine measurement when no handle exists.
        soloRingHits = null
        soloDirectFallbacks = null
        preRenderFallbackBlocks = null
        preRenderWaitEvents = null
    }

    @Synchronized
    fun refresh(out: EngineOutput?, throttleMs: Long = 100L) {
        val now = SystemClock.elapsedRealtime()
        if (throttleMs > 0L && lastRefreshElapsedMs != 0L && now - lastRefreshElapsedMs < throttleMs) {
            if (out == null) clearMechanismCounters()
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
            soloRingHits = stats[10]
            soloDirectFallbacks = stats[11]
            preRenderFallbackBlocks = stats[12]
            preRenderWaitEvents = stats[13]
        } else {
            clearMechanismCounters()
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
            "soloRingHits" to soloRingHits,
            "soloDirectFallbacks" to soloDirectFallbacks,
            "preRenderFallbackBlocks" to preRenderFallbackBlocks,
            "preRenderWaitEvents" to preRenderWaitEvents,
            "preSinkTruePeakDbtp" to preSinkTruePeakDbtp,
            "routeType" to routeType,
            "routeCeilingDbtp" to routeCeilingDbtp,
        ) + (out?.let { output ->
            val values = LongArray(RENDER_PROBE_VALUES)
            val gap = LongArray(GAP_PROBE_VALUES)
            renderProbeFields(values, output.fillRenderProbe(values)) +
                renderGapFields(gap, output.fillCallbackGapProbe(gap))
        } ?: emptyMap())
    }

    /** CallbackGapProbe::kExport = 5. */
    private const val GAP_PROBE_VALUES = 5
    private val GAP_PROBE_NAMES = listOf("blocks", "maxGapNs", "durAtMaxGapNs", "maxDurNs", "gapAtMaxDurNs")

    internal fun renderGapFields(values: LongArray, count: Int): Map<String, Any?> {
        if (count < GAP_PROBE_VALUES) return emptyMap()
        return GAP_PROBE_NAMES.withIndex().associate { (i, name) -> "gapProbe${name}" to values[i] }
    }

    /** Native RenderProbe::kExport: an 8-value header, then up to 16 slow blocks of 17 values. */
    private const val RENDER_PROBE_HEADER = 8
    private const val RENDER_PROBE_VALUES = RENDER_PROBE_HEADER + 16 * 17
    private val RENDER_PROBE_COLUMNS = listOf(
        "wallNs", "cpuNs", "engineFrame", "block", "bootNs", "minorFaults", "majorFaults", "voluntary",
        "involuntary", "cpuBefore", "cpuAfter", "nice", "mixState", "directFrames", "preRenderWaits",
        "ringQueuedFrames", "audioTrackInflightFrames",
    )

    /** [renderSlowest] lists the slowest blocks first, `name=value` pairs joined by commas, blocks by `;`.
     * The window minima (header values 6 and 7) cover the blocks since the previous snapshot:
     * queued frames still in the output ring (ready-played) and frames still in flight in the
     * AudioTrack (written minus playback head), each sampled at block starts, -1 when none was
     * sampled in the window (reported null). They say how much runway a slow block had; they do
     * not reinterpret the 3 ms slowest-block rule. */
    internal fun renderProbeFields(values: LongArray, count: Int): Map<String, Any?> {
        if (count < RENDER_PROBE_HEADER) return emptyMap()
        fun known(value: Long): Long? = value.takeIf { it != Long.MIN_VALUE }
        val width = RENDER_PROBE_COLUMNS.size
        val slowest = (0 until values[5].toInt())
            .map { entry -> values.copyOfRange(RENDER_PROBE_HEADER + entry * width, RENDER_PROBE_HEADER + (entry + 1) * width) }
            .sortedByDescending { it[0] }
        return mapOf(
            "renderProbeBlocks" to values[0],
            "renderBlocksOver1500us" to values[1],
            "renderBlocksOver3000us" to values[2],
            "renderNiceGranted" to known(values[3]),
            "renderSchedPolicy" to known(values[4]),
            "renderWindowMinQueuedFrames" to values[6].takeIf { it >= 0 },
            "renderWindowMinInflightFrames" to values[7].takeIf { it >= 0 },
            "renderSlowest" to slowest.joinToString(";") { row ->
                RENDER_PROBE_COLUMNS.indices.joinToString(",") { "${RENDER_PROBE_COLUMNS[it]}=${row[it]}" }
            },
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
