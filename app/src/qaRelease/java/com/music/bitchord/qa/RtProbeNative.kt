package com.music.bitchord.qa

/**
 * JNI over `cpp/qa/rt_probe_jni.cpp`, compiled into the existing
 * `libbitchord_exclusive.so` only for the qa flavor (`BITCHORD_RT_PROBE=ON`;
 * never prod/dev, so [System.loadLibrary] here is QA-only by construction).
 *
 * [start] opens the silent Shared/LowLatency AAudio probe stream (plus the
 * normal-thread legs) and returns a JSON acknowledgement; [stop] blocks
 * until the native watchdog/teardown has finalized and returns the final
 * result JSON. The native side writes that same JSON to the result file it
 * was given at start, which is what makes the auto-stop path work with no
 * Kotlin thread waiting. This object must not be initialized on the JVM
 * unit-test classpath (no native library there); pure parsing lives in
 * [RtProbeQa] and is tested host-side.
 */
internal object RtProbeNative {
    init {
        System.loadLibrary("bitchord_exclusive")
    }

    /** Returns the start acknowledgement JSON, or an `ok:false` error JSON. */
    external fun start(leg: Int, durationSec: Int, outputPath: String): String

    /** Returns the final result JSON (cached after a completed run). */
    external fun stop(): String

    external fun isRunning(): Boolean
}
