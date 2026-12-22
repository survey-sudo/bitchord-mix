package com.music.bitchord.playback

import android.os.Debug
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort process memory probe for isolated analysis / stem telemetry (Batch 8).
 *
 * Reports the native heap allocated size (`Debug.getNativeHeapAllocatedSize()`) and the
 * process RSS from `/proc/self/statm` (resident pages * page size). All failures fall back
 * to 0 so telemetry and playback never depend on either surface. Safe off the audio thread.
 */
internal object ProcessMemory {
    data class Sample(val nativeHeapKb: Long, val rssKb: Long)

    private val pageSizeKb: Long by lazy {
        runCatching {
            android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024L
        }.getOrNull()?.takeIf { it > 0L } ?: 4L
    }

    private fun nativeHeapKb(): Long =
        runCatching { Debug.getNativeHeapAllocatedSize() / 1024L }.getOrDefault(0L).coerceAtLeast(0L)

    fun sample(): Sample {
        val native = nativeHeapKb()
        val pages = runCatching {
            val fields = File("/proc/self/statm").readText().trim().split(' ')
            fields.getOrNull(1)?.toLongOrNull() ?: 0L
        }.getOrDefault(0L).coerceAtLeast(0L)
        return Sample(native, pages * pageSizeKb)
    }

    fun fields(before: Sample, peakNativeHeapKb: Long, after: Sample): Map<String, Any?> = mapOf(
        "nativeHeapBeforeKb" to before.nativeHeapKb,
        "nativeHeapPeakKb" to maxOf(before.nativeHeapKb, peakNativeHeapKb, after.nativeHeapKb),
        "nativeHeapAfterKb" to after.nativeHeapKb,
        "rssBeforeKb" to before.rssKb,
        "rssAfterKb" to after.rssKb,
    )

    /** One-shot snapshot with before == peak == after (cheap events without a work scope). */
    fun snapshotFields(): Map<String, Any?> {
        val s = sample()
        return fields(s, s.nativeHeapKb, s)
    }

    /**
     * Scoped trace: baseline at [start], a daemon sampler polls native heap every 25 ms for
     * the peak, and [fields] returns the 5 telemetry keys with the after sample. Close in
     * finally. Worker-thread only; the sampler never touches the audio path.
     */
    class Trace private constructor(val before: Sample, private val samplePeak: Boolean) : AutoCloseable {
        @Volatile private var peakNative = before.nativeHeapKb
        private val running = AtomicBoolean(true)
        private var thread: Thread? = null

        private fun pollNow() {
            val current = nativeHeapKb()
            if (current > peakNative) peakNative = current
        }

        internal fun begin() {
            if (!samplePeak) return
            val t = Thread({
                while (running.get()) {
                    pollNow()
                    try {
                        Thread.sleep(25L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "qa-memory-probe").apply { isDaemon = true }
            thread = t
            t.start()
        }

        fun fields(): Map<String, Any?> {
            pollNow()
            val after = sample()
            return ProcessMemory.fields(before, peakNative, after)
        }

        override fun close() {
            running.set(false)
            thread?.interrupt()
            thread = null
        }

        companion object {
            fun start(samplePeak: Boolean = true): Trace =
                Trace(sample(), samplePeak).also { it.begin() }
        }
    }
}
