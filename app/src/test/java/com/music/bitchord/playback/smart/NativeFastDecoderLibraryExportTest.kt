package com.music.bitchord.playback.smart

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression guard for the stale-prebuilt outage behind the M6 Wave-2
 * `ffmpeg_native_avio / missing_symbols` telemetry: vc168 added the
 * `nativeDecodeWholeTrackPcm16` JNI entry point, but the checked-in
 * `libffmpegJNI.so` prebuilt (last rebuilt in 0faa559c) predated it, so the first
 * whole-track decode threw UnsatisfiedLinkError on device. Every Kotlin
 * `external fun` in [NativeFastDecoder] must have a matching JNI export in each
 * shipped ABI library. Rebuild with `native/ffmpeg/build.sh` when this fails.
 */
class NativeFastDecoderLibraryExportTest {

    private val expectedExports = listOf(
        "Java_com_music_bitchord_playback_smart_NativeFastDecoder_nativeDecodeMonoWindow",
        "Java_com_music_bitchord_playback_smart_NativeFastDecoder_nativeDecodeStereoRegion",
        "Java_com_music_bitchord_playback_smart_NativeFastDecoder_nativeDecodeWholeTrackDualRate",
        "Java_com_music_bitchord_playback_smart_NativeFastDecoder_nativeDecodeWholeTrackPcm16",
    )

    @Test
    fun shippedFfmpegJniExportsEveryNativeFastDecoderEntryPoint() {
        val jniLibs = File("src/main/jniLibs")
        val libs = jniLibs.listFiles()
            ?.mapNotNull { abi -> File(abi, "libffmpegJNI.so").takeIf { it.isFile } }
            .orEmpty()
        assertTrue("no libffmpegJNI.so under $jniLibs", libs.isNotEmpty())
        assertTrue(
            "arm64-v8a libffmpegJNI.so must ship in every build: ${libs.map { it.absolutePath }}",
            libs.any { it.parentFile.name == "arm64-v8a" },
        )
        for (lib in libs) {
            val bytes = lib.readBytes()
            for (export in expectedExports) {
                assertTrue(
                    "${lib.path} is missing JNI export $export; rebuild via native/ffmpeg/build.sh",
                    contains(bytes, export.toByteArray(Charsets.US_ASCII)),
                )
            }
        }
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
