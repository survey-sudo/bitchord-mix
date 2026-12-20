package com.music.bitchord.playback.engine

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager

/** Thin testable wrapper over the platform ADPF hint session used by the engine writer thread. */
internal interface WorkHintSession : AutoCloseable {
    fun reportWorkDuration(actualDurationNanos: Long)
    override fun close() {}
}

internal object AdpfHintSession {
    /** Target per-block work budget for a 10 ms (480-frame) block: the writer should finish well inside it. */
    const val TARGET_WORK_DURATION_NS: Long = 1_500_000L

    /**
     * Opens an ADPF hint session for [threadIds]. Returns null on API < 31, when [context] is null, when
     * the platform service/session is unavailable, or when running under a test runtime without ADPF.
     */
    fun open(
        context: Context?,
        threadIds: IntArray,
        targetDurationNanos: Long = TARGET_WORK_DURATION_NS,
    ): WorkHintSession? {
        if (context == null || threadIds.isEmpty()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            openOnApi31(context, threadIds, targetDurationNanos.coerceAtLeast(1L))
        }.getOrNull()
    }

    @TargetApi(Build.VERSION_CODES.S)
    private fun openOnApi31(
        context: Context,
        threadIds: IntArray,
        targetDurationNanos: Long,
    ): WorkHintSession? {
        val manager = context.getSystemService(PerformanceHintManager::class.java) ?: return null
        val session = manager.createHintSession(threadIds, targetDurationNanos) ?: return null
        return object : WorkHintSession {
            // Called on the audio writer thread: no allocation, and never let a platform failure escape.
            override fun reportWorkDuration(actualDurationNanos: Long) {
                try {
                    session.reportActualWorkDuration(actualDurationNanos.coerceAtLeast(1L))
                } catch (_: Throwable) {
                }
            }

            override fun close() {
                try {
                    session.close()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
