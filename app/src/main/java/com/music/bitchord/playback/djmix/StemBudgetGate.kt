package com.music.bitchord.playback.djmix

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.roundToLong

/** Main-thread-owned playback identity/position snapshot for background stem admission. */
internal data class PlaybackStemSnapshot(
    val trackId: String?,
    val positionMs: Long?,
)

/**
 * Craft 7 windowed-stem eligibility (Craft spec Harmonic Fit / Ordered Build Step 7).
 *
 * Fresh SCNet/UMX work for the windowed stem hook is admitted only while:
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

    /** Null when fresh windowed-stem work is admitted; otherwise the exact deferring resource. */
    fun deferReason(
        thermalStatus: Int?,
        batteryPercent: Int?,
        leadTimeMs: Long?,
    ): String? = when {
        thermalStatus != NOMINAL_THERMAL_STATUS -> "thermal"
        batteryPercent == null || batteryPercent <= MIN_BATTERY_PERCENT_EXCLUSIVE -> "battery"
        leadTimeMs == null || leadTimeMs < MIN_LEAD_TIME_MS -> "lead"
        else -> null
    }

    fun eligible(
        thermalStatus: Int?,
        batteryPercent: Int?,
        leadTimeMs: Long?,
    ): Boolean = deferReason(thermalStatus, batteryPercent, leadTimeMs) == null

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
