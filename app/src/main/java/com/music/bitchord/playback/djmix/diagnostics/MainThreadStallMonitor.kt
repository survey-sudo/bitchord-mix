package com.music.bitchord.playback.djmix.diagnostics

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.djmix.RetainedMixContext
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure main-thread stall observer attached to the existing [DiagnosticsBundler].
 *
 * When the main [Looper] fails to execute a ping within [stallThresholdMs], captures all thread
 * stacks plus lock-free volatile engine state and writes a `MainStall` bundle off-main into
 * `djmix-reports/`. Never cancels, retries, or touches playback lifecycle (no second watchdog plane).
 */
internal class MainThreadStallMonitor(
    private val bundler: DiagnosticsBundler,
    private val retainedProvider: () -> RetainedMixContext?,
    private val telemetryProvider: () -> List<String>,
    private val flagsProvider: () -> FlagsSnapshot,
    private val stallThresholdMs: Long = STALL_THRESHOLD_MS,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
) : Closeable {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("BitChord-StallDiag")
    private var workerHandler: Handler? = null
    private val stopped = AtomicBoolean(false)
    private val pingPending = AtomicBoolean(false)
    private val pingPostedAtMs = AtomicLong(0L)
    private val lastDumpAtMs = AtomicLong(0L)
    private val dumpedCurrentStall = AtomicBoolean(false)

    private val mainPing = Runnable {
        pingPending.set(false)
        dumpedCurrentStall.set(false)
    }

    private val checkTick = object : Runnable {
        override fun run() {
            if (stopped.get()) return
            val now = SystemClock.uptimeMillis()
            if (pingPending.get()) {
                val stallMs = now - pingPostedAtMs.get()
                if (stallMs >= stallThresholdMs && !dumpedCurrentStall.get()) {
                    val lastDump = lastDumpAtMs.get()
                    if (lastDump == 0L || now - lastDump >= cooldownMs) {
                        dumpedCurrentStall.set(true)
                        lastDumpAtMs.set(now)
                        captureStallBundle(stallMs)
                    }
                }
            } else {
                pingPostedAtMs.set(now)
                pingPending.set(true)
                mainHandler.post(mainPing)
            }
            if (!stopped.get()) {
                workerHandler?.postDelayed(this, pollIntervalMs)
            }
        }
    }

    fun start() {
        if (stopped.get()) return
        thread.isDaemon = true
        thread.start()
        workerHandler = Handler(thread.looper).also { it.postDelayed(checkTick, pollIntervalMs) }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        workerHandler?.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacks(mainPing)
        thread.quitSafely()
    }

    private fun captureStallBundle(stallMs: Long) {
        runCatching {
            val stacks = formatAllThreadStacks(stallMs)
            val engine = DevOverrides.engine?.get()
            val engineStatus = buildString {
                appendLine("stall_ms=$stallMs")
                appendLine("engine_entry=${DevOverrides.engineEntry}")
                if (engine != null) {
                    append(engine.volatileDiagnosticsSnapshot())
                } else {
                    appendLine("engine=null")
                }
            }
            val retained = runCatching(retainedProvider).getOrNull()
            val events = engine?.recentSnapshot().orEmpty()
            val telemetry = runCatching(telemetryProvider).getOrDefault(emptyList())
            val flags = runCatching(flagsProvider).getOrNull()
            val written = bundler.bundle(
                retainedContext = retained,
                events5min = events,
                telemetry5min = telemetry,
                flagsSnapshot = flags,
                trigger = "MainStall",
                extraTextEntries = mapOf(
                    "threads.txt" to stacks,
                    "engine_status.txt" to engineStatus,
                ),
            )
            Log.w(TAG, "Main thread stalled ${stallMs}ms; bundle=${written?.name ?: "failed"}")
            AutomixTelemetry.event(
                "diagnostics.main_stall",
                mapOf(
                    "stallMs" to stallMs,
                    "bundle" to written?.name,
                    "engineActive" to (engine != null),
                    "planId" to retained?.planId,
                ),
            )
        }.onFailure { err ->
            Log.w(TAG, "Main stall dump failed", err)
        }
    }

    companion object {
        private const val TAG = "BitChordStall"
        private const val STALL_THRESHOLD_MS = 2_000L
        private const val POLL_INTERVAL_MS = 1_000L
        private const val COOLDOWN_MS = 60_000L

        internal fun formatAllThreadStacks(stallMs: Long): String {
            val mainThread = Looper.getMainLooper().thread
            val all = Thread.getAllStackTraces()
            val ordered = all.entries.sortedWith(
                compareByDescending<Map.Entry<Thread, Array<StackTraceElement>>> { it.key === mainThread }
                    .thenBy { it.key.name },
            )
            return buildString {
                appendLine("Main thread stall detected: ${stallMs}ms (threads=${ordered.size})")
                appendLine()
                for ((t, trace) in ordered) {
                    appendLine("\"${t.name}\" id=${t.id} state=${t.state} daemon=${t.isDaemon}")
                    for (frame in trace) {
                        append("    at ").appendLine(frame)
                    }
                    appendLine()
                }
            }
        }
    }
}
