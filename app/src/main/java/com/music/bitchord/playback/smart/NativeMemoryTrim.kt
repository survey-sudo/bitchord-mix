package com.music.bitchord.playback.smart

import androidx.annotation.Keep

/**
 * Native idle-memory reclamation, implemented in `jni/memory_trim_jni.cpp`
 * inside the existing `bitchord_analysis` library (no new .so ships).
 *
 * Both entry points are safe no-ops returning `false` when the native
 * library is unavailable (host JVM unit tests) or the platform lacks the
 * underlying call — callers treat failure as "nothing reclaimed", never as
 * an error. Kept by name for R8 (`@Keep` plus `app/proguard-rules.pro`),
 * because the JNI symbols are looked up by class/method name at runtime.
 *
 * Callers must invoke these off the audio path only (idle reap, pause):
 * purging returns freed allocator pages to the OS, and page-cache eviction
 * makes a later tape read fault pages back in.
 */
@Keep
object NativeMemoryTrim {

    @Volatile private var loadAttempted = false

    @Volatile private var available = false

    private fun ensureLoaded() {
        if (loadAttempted) return
        synchronized(this) {
            if (loadAttempted) return
            loadAttempted = true
            available = runCatching {
                System.loadLibrary("bitchord_analysis")
                true
            }.getOrDefault(false)
        }
    }

    /** True once the native library loaded; false on host JVM tests. */
    fun isAvailable(): Boolean {
        ensureLoaded()
        return available
    }

    /**
     * Returns freed native-heap pages to the OS (`mallopt` purge).
     * Live allocations are untouched. Returns true when a purge was issued.
     */
    fun purgeNativeHeap(): Boolean {
        ensureLoaded()
        if (!available) return false
        return runCatching { nativePurgeNativeHeap() }.getOrDefault(false)
    }

    /**
     * Evicts clean page-cache pages for [path] (`POSIX_FADV_DONTNEED`).
     * The mapping stays valid; evicted pages fault back on next read.
     * Returns true when the hint was applied.
     */
    fun dropFilePageCache(path: String): Boolean {
        if (path.isBlank()) return false
        ensureLoaded()
        if (!available) return false
        return runCatching { nativeDropFilePageCache(path) }.getOrDefault(false)
    }

    @JvmStatic external fun nativePurgeNativeHeap(): Boolean

    @JvmStatic external fun nativeDropFilePageCache(path: String): Boolean
}
