package com.music.bitchord.playback

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import com.music.bitchord.playback.smart.AnalysisLog

/**
 * Persistent Automix transition telemetry (djmix10).
 *
 * Release builds strip `android.util.Log` (proguard `-assumenosideeffects`),
 * so logcat can never show a transition decision. This object appends one
 * JSON object per line to `automix-telemetry.jsonl` in the app's external
 * files dir — pullable WITHOUT root:
 * `adb pull /sdcard/Android/data/com.music.bitchord.loopfix/files/automix-telemetry.jsonl`
 * (`filesDir/automix-telemetry.jsonl` is the fallback when external storage
 * is unavailable).
 *
 * Best-effort by design: every call swallows exceptions, never blocks the
 * audio path beyond a small append, and never throws into the caller.
 */
object AutomixTelemetry {
    private const val FILE_NAME = "automix-telemetry.jsonl"
    private const val MAX_BYTES = 2_000_000L

    private val counter = AtomicLong(0)
    private val failureCounter = AtomicLong(0)
    private val lastFailureReportMs = AtomicLong(0)
    @Volatile private var dir: File? = null

    /** Must be called once from a Context (PlaybackService). Safe to call repeatedly. */
    fun init(context: Context) {
        if (dir != null) return
        try {
            val root = context.getExternalFilesDir(null) ?: context.filesDir
            root.mkdirs()
            dir = root
        } catch (error: Throwable) {
            // Telemetry is optional; playback must not depend on it.
            recordFailure("init", error)
        }
    }

    @Volatile private var seekOrigin = ""
    @Volatile private var seekOriginNanos = 0L

    /**
     * Names the caller that is about to move a player's playhead, so the next `mix.seek`
     * can say who asked for it ([recentSeekOrigin]). The listener only ever sees *that*
     * a seek happened; without this a scrub, a transport button and an app-issued
     * correction all look alike in the telemetry.
     */
    fun noteSeekOrigin(origin: String) {
        seekOrigin = origin
        seekOriginNanos = System.nanoTime()
    }

    /** The origin noted within [windowMs] ago; "unattributed" when no noting caller ran (an internal Media3/app seek). */
    fun recentSeekOrigin(windowMs: Long = 1_500L): String {
        val at = seekOriginNanos
        return if (at != 0L && System.nanoTime() - at <= windowMs * 1_000_000L) seekOrigin else "unattributed"
    }

    /**
     * Batch 9B runtime revocation event: a non-CPU accelerator certification was revoked to CPU
     * (runtime exception, non-finite output, >3x latency stall, or probe-crash blacklist).
     * Emitted as `accel.revoked` with `kind=ACCEL_REVOKED`; best-effort like every event here.
     */
    fun accelRevoked(modelKey: String, provider: String, reason: String) {
        event(
            "accel.revoked",
            mapOf(
                "kind" to "ACCEL_REVOKED",
                "model" to modelKey,
                "provider" to provider,
                "reason" to reason,
            ),
        )
    }

    /** Where the JSONL lives ("" when init hasn't run). */
    fun fileLocation(): String {
        val d = dir ?: return ""
        return File(d, FILE_NAME).path
    }

    /**
     * Append one event line. [name] is dotted, e.g. "mix.plan".
     * Field values: String (quoted), Number/Boolean (raw), null.
     */
    fun event(name: String, fields: Map<String, Any?> = emptyMap()) {
        val d = dir ?: return
        try {
            val sb = StringBuilder()
            sb.append('{')
            sb.append("\"ts\":").append(System.currentTimeMillis())
            sb.append(",\"seq\":").append(counter.incrementAndGet())
            sb.append(",\"ev\":").append(quote(name))
            for ((k, v) in fields) {
                sb.append(',').append(quote(k)).append(':')
                when (v) {
                    null -> sb.append("null")
                    is Number, is Boolean -> sb.append(v.toString())
                    else -> sb.append(quote(v.toString()))
                }
            }
            sb.append("}\n")
            val file = File(d, FILE_NAME)
            if (file.exists() && file.length() > MAX_BYTES) {
                // Single-file ring: start over rather than grow forever.
                file.delete()
            }
            file.appendText(sb.toString())
        } catch (error: Throwable) {
            // Ignore: telemetry must never break playback.
            recordFailure("write", error)
        }
    }

    private val FLAG_EVENTS = listOf("mix.fire", "mix.failed", "mix.classic.reason", "mix.floor.reason", "mix.watchdog", "mix.complete", "mix.stems",
        "engine.script_started", "engine.handover", "engine.returned_to_exo", "engine.engine_attempt_missed", "engine.thermal_deferred", "engine.tape_starved",
        "engine.fallback_armed", "engine.fallback_started", "engine.fallback_refused", "engine.fallback_skipped",
        "engine.gapless_boundary", "engine.gapless_ready",
        "diagnostics.main_stall")

    /**
     * Route-deciding events of the pair `outId -> inId` since [sinceMs] (epoch ms), oldest first, at
     * most [limit]: what the "Flag this mix" summary reads to say whether a mix ran natively or fell
     * back, and why. Reads the telemetry file on the caller's thread, so call it from a worker.
     */
    fun recentMixEvents(outId: String, inId: String, sinceMs: Long, limit: Int = 200): List<String> {
        val d = dir ?: return emptyList()
        return try {
            val file = File(d, FILE_NAME)
            if (!file.isFile) return emptyList()
            file.useLines { lines ->
                lines.filter { line ->
                    line.startsWith("{\"ts\":") && FLAG_EVENTS.any { line.contains("\"ev\":\"$it\"") } &&
                        line.contains(outId) && line.contains(inId) &&
                        (line.substring(6, line.indexOf(',').coerceAtLeast(7)).toLongOrNull() ?: 0L) >= sinceMs
                }.toList().takeLast(limit)
            }
        } catch (error: Throwable) {
            recordFailure("read", error)
            emptyList()
        }
    }

    /** In-memory failure diagnostics survive a broken telemetry destination. */
    fun failureCount(): Long = failureCounter.get()

    /** Rate-limited sink for the diagnostic path; never routes through this telemetry writer. */
    internal fun recordFailure(operation: String, error: Throwable) {
        val count = failureCounter.incrementAndGet()
        val now = System.currentTimeMillis()
        val previous = lastFailureReportMs.get()
        if ((previous == 0L || now - previous >= FAILURE_REPORT_INTERVAL_MS) &&
            lastFailureReportMs.compareAndSet(previous, now)
        ) {
            runCatching {
                AnalysisLog.warn("automix telemetry failure count=$count operation=$operation exception=${error.javaClass.name}", error)
            }
        }
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private const val FAILURE_REPORT_INTERVAL_MS = 60_000L
}
