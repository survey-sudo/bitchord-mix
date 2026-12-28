package com.music.bitchord.playback.djmix

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.roundToLong

/**
 * Craft 7 windowed-stem eligibility (Craft spec Harmonic Fit / Ordered Build Step 7).
 *
 * Fresh SCNet/UMX work for the windowed stem hook is admitted only while:
 *  - the fresh model's measured peak native-memory increment fits the stem budget
 *    ([MAX_FRESH_STEM_PEAK_INCREMENT_BYTES]; see [SCNET_CPU_PEAK_INCREMENT_BYTES]),
 *  - thermal status is NOMINAL ([PowerManager.THERMAL_STATUS_NONE]); unknown is not NOMINAL,
 *  - battery capacity is strictly greater than 20%, and
 *  - PairPreparer's ORT lane has at least 45 s of lead before the transition starts.
 *
 * Any failed check defers immediately to the existing zero-latency filter/ERB fallback. It
 * never waits for the battery or thermal state to change, and cached stems remain usable
 * because they cost no fresh inference.
 */
internal object StemBudgetGate {
    /** Strictly greater than this percent: 21 passes, 20 fails. */
    const val MIN_BATTERY_PERCENT_EXCLUSIVE = 20
    /** Inclusive lead boundary: 45_000 ms passes, 44_999 ms fails. */
    const val MIN_LEAD_TIME_MS = 45_000L
    const val NOMINAL_THERMAL_STATUS = PowerManager.THERMAL_STATUS_NONE

    /** Telemetry/defer reason when the fresh model's measured peak exceeds the stem budget. */
    const val STEM_MEMORY_BUDGET_REASON = "stem_memory_budget"

    /**
     * Largest permitted peak native-memory increment for one fresh stem chunk in the
     * AutoMix lanes. The PSS gate for the whole process is 300 MB and the M6 baseline
     * already sits near it, so a single chunk may add at most 150 MB.
     */
    const val MAX_FRESH_STEM_PEAK_INCREMENT_BYTES = 150L * 1024L * 1024L

    /**
     * Measured peak increment of one CPU SCNet chunk (`scnet.int8.onnx`, one
     * `[1, 4, 2049, 476]` chunk through ORT 1.31 CPU, VmHWM delta in a fresh process):
     * 1,343,808 KB with the current session options (all graph optimizations, arena and
     * memory pattern off, 4 intra-op threads). Every measured variant (arena/memory
     * pattern on or off, BASIC/EXTENDED/LAYOUT/no optimisation, sequential or parallel
     * execution, 1 vs 4 threads) peaked between 1,186,204 KB and 1,472,832 KB, so no
     * session option brings CPU SCNet within [MAX_FRESH_STEM_PEAK_INCREMENT_BYTES].
     * The live tensors inside `session.run` dominate; the surrounding DSP job is ~41-74 MB.
     */
    const val SCNET_CPU_PEAK_INCREMENT_BYTES = 1_343_808L * 1024L

    /**
     * The same network run in stages (StagedStemModel): 136 MB for one chunk on the M6, ONNX Runtime 1.31, 2 threads,
     * against 298 MB for the low-memory graph run whole. The number above is the original graph.
     */
    const val STAGED_SCNET_PEAK_INCREMENT_BYTES = 136L * 1024L * 1024L

    /** Owner, 27 Dec 2026: the app may peak at about 500 MB. */
    const val MAX_APP_BYTES_WITH_STEMS = 500L * 1024L * 1024L

    /** Waiting reason while the app itself leaves no room for a stem job; its memory swings by 200 MB within minutes. */
    const val APP_MEMORY_REASON = "app_memory"

    /**
     * Whether a job for [windowSec] seconds fits beside what the app uses right now ([appPssBytes], null when unknown).
     * Its tracks are ten float channels at 44.1 kHz: dry and three stems in the DSP, and the caller's stereo copy.
     */
    fun appMemoryWait(appPssBytes: Long?, windowSec: Double): String? {
        val tracks = (windowSec.coerceAtLeast(0.0) * 44_100 * 4 * 10).toLong()
        val fits = appPssBytes != null && appPssBytes > 0L &&
            appPssBytes + STAGED_SCNET_PEAK_INCREMENT_BYTES + tracks <= MAX_APP_BYTES_WITH_STEMS
        return if (fits) null else APP_MEMORY_REASON
    }

    /**
     * The memory part of [deferReason] alone, for lanes that own their thermal,
     * battery and lead rules separately (the optional boundary-vocal step): the
     * same constants and the same certified-accelerator exception, checked
     * first exactly as [deferReason] checks it. Null when memory admits.
     */
    fun memoryRefusal(
        peakIncrementBytes: Long = SCNET_CPU_PEAK_INCREMENT_BYTES,
        acceleratorCertified: Boolean = false,
    ): String? =
        if (!acceleratorCertified && peakIncrementBytes > MAX_FRESH_STEM_PEAK_INCREMENT_BYTES) {
            STEM_MEMORY_BUDGET_REASON
        } else {
            null
        }

    /**
     * Null when fresh windowed-stem work is admitted; otherwise the exact deferring resource.
     * [peakIncrementBytes] is the measured peak native increment of the fresh model this
     * lane would open (CPU SCNet by default). [acceleratorCertified] skips the memory
     * check only when a certified accelerator will actually run the graph — no caller
     * passes true today (QNN execution is disabled and every session opened through
     * NpuSession runs on CPU), so CPU SCNet always defers with [STEM_MEMORY_BUDGET_REASON]
     * before any session opens. Cached stems never consult this gate.
     */
    fun deferReason(
        thermalStatus: Int?,
        batteryPercent: Int?,
        leadTimeMs: Long?,
        peakIncrementBytes: Long = SCNET_CPU_PEAK_INCREMENT_BYTES,
        acceleratorCertified: Boolean = false,
    ): String? = when {
        memoryRefusal(peakIncrementBytes, acceleratorCertified) != null ->
            STEM_MEMORY_BUDGET_REASON
        thermalStatus != NOMINAL_THERMAL_STATUS -> "thermal"
        batteryPercent == null || batteryPercent <= MIN_BATTERY_PERCENT_EXCLUSIVE -> "battery"
        leadTimeMs == null || leadTimeMs < MIN_LEAD_TIME_MS -> "lead"
        else -> null
    }

    fun eligible(
        thermalStatus: Int?,
        batteryPercent: Int?,
        leadTimeMs: Long?,
        peakIncrementBytes: Long = SCNET_CPU_PEAK_INCREMENT_BYTES,
        acceleratorCertified: Boolean = false,
    ): Boolean = deferReason(
        thermalStatus, batteryPercent, leadTimeMs, peakIncrementBytes, acceleratorCertified,
    ) == null

    /**
     * Lead before the transition starts, matching PairPreparer's prepared lead
     * (`frozenExitMs - positionMs`). Null means no plan/position evidence, which fails closed.
     */
    fun leadTimeMs(plan: TransitionPlanV1?, positionMs: Long): Long? {
        if (plan == null || positionMs < 0L) return null
        return plan.frozenExitMs - positionMs
    }

    /**
     * Lead for a pair identified by [outId] from the current playback snapshot. An upcoming
     * pair that is not the playing track has no immediate deadline; if the playing track is
     * the outgoing one, the estimate is its frozen/analysis exit minus the live position.
     */
    fun leadTimeMs(
        currentTrackId: String?,
        outId: String,
        positionMs: Long?,
        estimatedExitMs: Long?,
    ): Long? {
        if (currentTrackId == null || positionMs == null || positionMs < 0L) return null
        if (currentTrackId != outId) return Long.MAX_VALUE
        if (estimatedExitMs == null) return null
        return estimatedExitMs - positionMs
    }

    /** Battery capacity percent (0..100), or null when unknown/unsupported/unavailable. */
    fun batteryPercent(context: Context): Int? = runCatching {
        val app = context.applicationContext ?: context
        val manager = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            ?: return@runCatching null
        val capacity = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (capacity == Int.MIN_VALUE) null else capacity
    }.getOrNull()

    /** Raw current thermal status, or null below API 29 / when unavailable. */
    fun thermalStatus(context: Context): Int? = runCatching {
        PrepThermalGate.currentStatus(context.applicationContext ?: context)
    }.getOrNull()

    /** Lead from the live position to the plan's transition start. */
    fun leadTimeMs(plan: TransitionPlanV1?, positionSec: Double): Long? {
        if (plan == null || !positionSec.isFinite() || positionSec < 0.0) return null
        return leadTimeMs(plan, (positionSec * 1000.0).roundToLong())
    }

    /** Snapshot helper for telemetry/tests; null fields fail closed in [deferReason]. */
    fun snapshot(
        context: Context,
        plan: TransitionPlanV1?,
        positionSec: Double,
    ): Triple<Int?, Int?, Long?> = Triple(
        thermalStatus(context),
        batteryPercent(context),
        leadTimeMs(plan, positionSec),
    )
}
