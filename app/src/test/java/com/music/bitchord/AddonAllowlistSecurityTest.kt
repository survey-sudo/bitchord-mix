package com.music.bitchord

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Batch 9C (Master Plan 3.3): guards the checked-in dual-profile .so
 * allowlist and the opt-in Play Feature Delivery gating. The base APK
 * must stay 100% CPU-only (exact ORT 1.31.0 pins, zero-accelerator ban),
 * the QNN split may ship only its listed libraries behind exact SHA-256
 * pins (null/placeholder at rest, fail-closed in tools/audit-apk.sh),
 * both profiles require 16 KiB ELF alignment, and the split module is
 * included only under -PenableNpuQnnSplit=true.
 */
class AddonAllowlistSecurityTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            val current = dir ?: return@repeat
            if (File(current, "tools/apk-so-allowlist.json").isFile) return current
            dir = current.parentFile
        }
        fail("could not locate repo root (tools/apk-so-allowlist.json) from ${System.getProperty("user.dir")}")
        error("unreachable")
    }

    private fun read(relative: String): String {
        val file = File(repoRoot(), relative)
        assertTrue("missing file: $relative", file.isFile)
        return file.readText()
    }

    private fun splitSection(allowlist: String): String {
        val marker = "\"npu_qnn_feature_split\""
        val index = allowlist.indexOf(marker)
        assertTrue("allowlist is missing the npu_qnn_feature_split profile", index >= 0)
        return allowlist.substring(index)
    }

    @Test
    fun baseProfilePinsExactOrtBytesAndHashes() {
        val allowlist = read("tools/apk-so-allowlist.json")
        val core = Regex(
            """"path"\s*:\s*"lib/arm64-v8a/libonnxruntime\.so"[^}]*"bytes"\s*:\s*34208672[^}]*"sha256"\s*:\s*"fcec92f4ef56964a2ba312cfcadbdbe03070a3165069712a41b4ce7115efa61f"""",
        )
        val jni = Regex(
            """"path"\s*:\s*"lib/arm64-v8a/libonnxruntime4j_jni\.so"[^}]*"bytes"\s*:\s*92064[^}]*"sha256"\s*:\s*"8aaa915aef02d237b45a5d13a6745e95eed7713a957a4ebc88242aacaafbfc2c"""",
        )
        assertTrue("libonnxruntime.so byte+SHA-256 pin drifted", core.containsMatchIn(allowlist))
        assertTrue("libonnxruntime4j_jni.so byte+SHA-256 pin drifted", jni.containsMatchIn(allowlist))
    }

    @Test
    fun baseProfileBansEveryAcceleratorStack() {
        val allowlist = read("tools/apk-so-allowlist.json")
        assertTrue(
            "base forbidden_regex must keep today's zero-QNN/NNAPI/SNPE/HTA/DSP ban",
            allowlist.contains("lib(qnn|neuralnetworks|onnxruntime_providers_qnn|snpe|hta|cdsprpc|adsprpc|dsp)"),
        )
    }

    @Test
    fun splitProfileAllowsOnlyTheListedQnnLibraries() {
        val split = splitSection(read("tools/apk-so-allowlist.json"))
        val allowed = Regex(""""path"\s*:\s*"lib/arm64-v8a/(lib[^"]+\.so)"""")
            .findAll(split)
            .map { it.groupValues[1] }
            .toSet()
        val expected = setOf(
            "libonnxruntime_providers_qnn.so",
            "libQnnHtp.so",
            "libQnnGpu.so",
            "libQnnSystem.so",
            "libQnnHtpV73Stub.so",
            "libQnnHtpV73Skel.so",
            "libQnnHtpV75Stub.so",
            "libQnnHtpV75Skel.so",
            "libQnnHtpV79Stub.so",
            "libQnnHtpV79Skel.so",
            "libQnnHtpV81Stub.so",
            "libQnnHtpV81Skel.so",
        )
        assertEquals("split allowed_libs drifted", expected, allowed)

        // At rest every split pin is null (unpinned) or a real 64-hex
        // SHA-256 — never a placeholder string. tools/audit-apk.sh
        // hard-fails any shipped .so whose pin is not 64-hex.
        val pins = Regex(""""sha256"\s*:\s*(null|"([^"]*)")""").findAll(split).toList()
        assertEquals("one pin per allowed split lib", expected.size, pins.size)
        pins.forEach { match ->
            val quoted = match.groupValues[2]
            assertTrue(
                "split pin must be null or 64-hex, got: ${match.value}",
                match.groupValues[1] == "null" || Regex("[0-9a-f]{64}").matches(quoted),
            )
        }
    }

    @Test
    fun splitProfileBansSnpeHtaAndNnapi() {
        val split = splitSection(read("tools/apk-so-allowlist.json"))
        assertTrue(
            "split forbidden_regex must hard-ban libSNPE*/libhta*/libneuralnetworks*",
            split.contains("lib(snpe|hta|neuralnetworks|cdsprpc|adsprpc)"),
        )
    }

    @Test
    fun bothProfilesRequire16KiBElfAlignment() {
        val allowlist = read("tools/apk-so-allowlist.json")
        val aligns = Regex(""""min_elf_load_align"\s*:\s*(\d+)""")
            .findAll(allowlist)
            .map { it.groupValues[1].toInt() }
            .toList()
        assertEquals("both profiles must declare min_elf_load_align", 2, aligns.size)
        aligns.forEach { assertEquals(16384, it) }
    }

    @Test
    fun splitModuleIsOptInOnlyAndShipsNoBinaries() {
        val settings = read("settings.gradle.kts")
        assertTrue(settings.contains("enableNpuQnnSplit"))
        // AGP feature names forbid hyphens: project path :npu_qnn_addon
        // mapped onto the npu-qnn-addon/ directory.
        assertTrue(settings.contains("include(\":npu_qnn_addon\")"))
        assertTrue(settings.contains("file(\"npu-qnn-addon\")"))

        val appBuild = read("app/build.gradle.kts")
        assertTrue(appBuild.contains("enableNpuQnnSplit"))
        assertTrue(appBuild.contains("dynamicFeatures"))

        val splitBuild = read("npu-qnn-addon/build.gradle.kts")
        assertTrue(splitBuild.contains("com.android.dynamic-feature"))
        assertTrue(splitBuild.contains("useLegacyPackaging = true"))
        assertTrue(splitBuild.contains("compileSdk = 36"))
        assertTrue(splitBuild.contains("minSdk = 26"))
        assertTrue(splitBuild.contains("project(\":app\")"))

        val manifest = read("npu-qnn-addon/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("dist:on-demand"))
        assertTrue(manifest.contains("dist:fusing"))
        assertTrue(manifest.contains("@string/title_npu_qnn_addon"))
        assertTrue(read("app/src/main/res/values/strings.xml").contains("title_npu_qnn_addon"))
        assertTrue(read("npu-qnn-addon/src/main/res/values/strings.xml").contains("title_npu_qnn_addon"))

        val jniDir = File(repoRoot(), "npu-qnn-addon/src/main/jniLibs")
        val shipped = jniDir.walkTopDown().filter { it.isFile && it.extension == "so" }.toList()
        assertTrue("no QNN .so may be checked in, found: $shipped", shipped.isEmpty())
    }
}
