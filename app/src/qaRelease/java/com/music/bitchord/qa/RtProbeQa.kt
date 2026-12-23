package com.music.bitchord.qa

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Process
import com.music.bitchord.playback.AudioOutputStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * QA-only RT-probe control surface (`RT_PROBE_START` / `RT_PROBE_STOP` on
 * [QaCaptureReceiver], confirm-gated like ARM/PAIR). All measurement logic
 * lives native-side in `cpp/qa/rt_probe_jni.cpp`; this object only gates,
 * forwards, and reports. It does not require the engine to be active — the
 * operator precondition is normal playback through the existing path (see
 * R/RT-PROBE.md) — but it does refuse to start unless the app's confirmed
 * route is the phone speaker, so the silent probe stream can never keep a
 * Bluetooth or wired route up. No audible output is possible: the native
 * callback only ever writes zeroes.
 */
internal object RtProbeQa {

    const val RESULT_FILE = "rt_probe_result.json"
    const val DEFAULT_LEG = 2
    const val DEFAULT_DURATION_SEC = 60
    const val MAX_DURATION_SEC = 300

    // Must match QaCaptureReceiver's QA_DIR (same qa/ folder the operator pulls).
    private const val QA_DIR = "qa"

    // Battery facts captured at START here and injected into the result JSON
    // at STOP (native finalizes without them; the auto-stop file therefore
    // gains its battery block only when the operator sends RT_PROBE_STOP,
    // which returns the cached native JSON — see R/RT-PROBE.md). Raw
    // sentinels are recorded as-is: Long.MIN_VALUE / Int.MIN_VALUE mean the
    // platform did not expose the counter/temperature, never estimated.
    @Volatile private var startTempTenthsC = Int.MIN_VALUE
    @Volatile private var startChargeUah = Int.MIN_VALUE
    @Volatile private var startEnergyNwh: Long = Long.MIN_VALUE
    @Volatile private var haveStartBattery = false

    private fun batterySnapshot(context: Context): Triple<Int, Int, Long> {
        val manager = context.getSystemService(BatteryManager::class.java)
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempTenths = sticky?.getIntExtra(
            BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE,
        ) ?: Int.MIN_VALUE
        val chargeUah = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            ?: Int.MIN_VALUE
        val energyNwh = manager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
            ?: Long.MIN_VALUE
        return Triple(tempTenths, chargeUah, energyNwh)
    }

    private fun batteryObject(start: Triple<Int, Int, Long>, end: Triple<Int, Int, Long>): JSONObject =
        JSONObject()
            .put("startTemperatureTenthsC", start.first)
            .put("endTemperatureTenthsC", end.first)
            .put("startChargeCounterUah", start.second)
            .put("endChargeCounterUah", end.second)
            .put("chargeDeltaUah",
                if (start.second != Int.MIN_VALUE && end.second != Int.MIN_VALUE) {
                    end.second.toLong() - start.second.toLong()
                } else {
                    Long.MIN_VALUE
                })
            .put("startEnergyCounterNwh", start.third)
            .put("endEnergyCounterNwh", end.third)

    /** Legs: 1 AAudio only, 2 matched AAudio+normal, 3 pinned, 4 FIFO attempt. */
    fun parseLeg(raw: String?): Int? = when (raw?.trim()?.lowercase()) {
        null, "", "2", "matched" -> DEFAULT_LEG
        "1", "aaudio", "aaudio-only" -> 1
        "3", "pinned", "pin" -> 3
        "4", "fifo" -> 4
        else -> null
    }

    fun clampDurationSec(raw: Int): Int = when {
        raw <= 0 -> DEFAULT_DURATION_SEC
        raw > MAX_DURATION_SEC -> MAX_DURATION_SEC
        else -> raw
    }

    fun routeAllowed(routeType: String, routeConfirmed: Boolean): Boolean =
        routeType == "speaker" && routeConfirmed

    private fun qaDir(context: Context): File {
        val base = context.getExternalFilesDir(null)
            ?: throw IllegalStateException(
                "external files dir unavailable; RT probe requires app-specific external storage",
            )
        return File(base, QA_DIR).apply { mkdirs() }
    }

    suspend fun start(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(QaCaptureReceiver.EXTRA_CONFIRM) ==
            QaCaptureReceiver.CONFIRM_RT_PROBE_START) {
            "refused: RT_PROBE_START needs confirm=${QaCaptureReceiver.CONFIRM_RT_PROBE_START} extra"
        }
        val leg = parseLeg(intent.getStringExtra(QaCaptureReceiver.EXTRA_LEG))
            ?: throw IllegalArgumentException(
                "refused: leg must be 1 (aaudio), 2 (matched), 3 (pinned) or 4 (fifo)",
            )
        val durationSec = clampDurationSec(
            intent.getIntExtra(QaCaptureReceiver.EXTRA_DURATION_SEC, DEFAULT_DURATION_SEC),
        )
        val snapshot = AudioOutputStatus.current.value
        val routeType = AudioOutputStatus.routeType(snapshot)
        require(routeAllowed(routeType, snapshot.routeConfirmed)) {
            "refused: RT probe needs a confirmed speaker route " +
                "(routeType=$routeType routeConfirmed=${snapshot.routeConfirmed}); play via phone speaker first"
        }
        val resultFile = File(qaDir(context), RESULT_FILE)
        val startBattery = batterySnapshot(context)
        startTempTenthsC = startBattery.first
        startChargeUah = startBattery.second
        startEnergyNwh = startBattery.third
        haveStartBattery = true
        val deadlineWallMs = System.currentTimeMillis() + durationSec * 1_000L
        val ack = withContext(Dispatchers.IO) {
            RtProbeNative.start(leg, durationSec, resultFile.absolutePath)
        }
        val parsed = JSONObject(ack)
        if (!parsed.optBoolean("ok", false)) {
            throw IllegalStateException(
                "RT probe start failed: ${parsed.optString("error", "unknown")}" +
                    ": ${parsed.optString("message", "")}",
            )
        }
        return mapOf(
            "rtProbeRunning" to "true",
            "rtProbeLeg" to leg.toString(),
            "rtProbeDurationSec" to durationSec.toString(),
            "rtProbeDeadlineWallMs" to deadlineWallMs.toString(),
            "rtProbePath" to resultFile.absolutePath,
            "routeType" to routeType,
            "pid" to Process.myPid().toString(),
        )
    }

    suspend fun stop(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(QaCaptureReceiver.EXTRA_CONFIRM) ==
            QaCaptureReceiver.CONFIRM_RT_PROBE_STOP) {
            "refused: RT_PROBE_STOP needs confirm=${QaCaptureReceiver.CONFIRM_RT_PROBE_STOP} extra"
        }
        val resultFile = File(qaDir(context), RESULT_FILE)
        val json = withContext(Dispatchers.IO) { RtProbeNative.stop() }
        // Native already wrote the file at finalize (the auto-stop path);
        // rewrite it here with the battery block injected, except for the
        // never-started stub, which must not clobber an earlier result.
        if (!json.contains("\"not_running\"")) {
            val endBattery = batterySnapshot(context)
            val startBattery = if (haveStartBattery) {
                Triple(startTempTenthsC, startChargeUah, startEnergyNwh)
            } else {
                Triple(Int.MIN_VALUE, Int.MIN_VALUE, Long.MIN_VALUE)
            }
            val enriched = runCatching {
                JSONObject(json).put("battery", batteryObject(startBattery, endBattery)).toString()
            }.getOrDefault(json)
            resultFile.writeText(enriched)
        }
        val running = withContext(Dispatchers.IO) { RtProbeNative.isRunning() }
        return mapOf(
            "rtProbeRunning" to running.toString(),
            "rtProbePath" to resultFile.absolutePath,
            "rtProbeBytes" to if (resultFile.isFile) resultFile.length().toString() else "0",
            "pid" to Process.myPid().toString(),
        )
    }
}
