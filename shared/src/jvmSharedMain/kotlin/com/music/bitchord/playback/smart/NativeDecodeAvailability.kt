package com.music.bitchord.playback.smart

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-method availability latch for the native AVIO decoder entry points.
 *
 * One missing JNI export must never disable the other native decode paths: the
 * checked-in `libffmpegJNI.so` shipped without `nativeDecodeWholeTrackPcm16`
 * (prebuilt predates the vc168 streaming int16 decode) while the mono-window,
 * stereo-region and dual-rate exports were present. A single process-wide
 * `missingSymbols` flag turned that one stale export into a total native-decode
 * outage (every decode fell back to whole-PCM MediaCodec/FFmpeg paths). Each
 * entry point now latches only itself; the caller still attempts every path
 * once and keeps its existing fallback chain.
 */
class NativeDecodeAvailability {

    private val missing = ConcurrentHashMap.newKeySet<String>()

    fun isMissing(key: String): Boolean = key in missing

    fun markMissing(key: String) {
        missing.add(key)
    }

    fun missingKeys(): Set<String> = missing.toSet()

    companion object {
        const val MONO_WINDOW = "monoWindow"
        const val STEREO_REGION = "stereoRegion"
        const val WHOLE_TRACK_DUAL_RATE = "wholeTrackDualRate"
        const val WHOLE_TRACK_PCM16 = "wholeTrackPcm16"
    }
}
