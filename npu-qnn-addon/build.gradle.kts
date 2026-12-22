// BitChord NPU QNN Play Feature Delivery split (Master Plan 3.3).
//
// Opt-in only: this module is included from settings.gradle.kts and wired
// into :app as a dynamic feature only when -PenableNpuQnnSplit=true. The
// default prodRelease / CI builds never configure it, so the base APK stays
// 100% CPU-only with zero QNN libraries and zero Play Feature overhead.
//
// Zero Qualcomm binaries are checked in. To ship a real split, drop the
// published artifacts' libraries into src/main/jniLibs/arm64-v8a/ (see
// README.md), pin their exact SHA-256 hashes in
// tools/apk-so-allowlist.json's npu_qnn_feature_split profile, and audit
// the built split with:
//   tools/audit-apk.sh --profile npu_qnn_feature_split <split.apk>
plugins {
    // Version comes from the root build (AGP 8.13.1, apply false there).
    id("com.android.dynamic-feature")
}

android {
    namespace = "com.music.bitchord.loopfix.npu.qnn"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        // No applicationId / targetSdk / version: a dynamic feature inherits
        // all of them from the base app module at bundle time.
    }

    // Mirror the base app's flavor dimension so the implementation(:app)
    // dependency resolves unambiguously (dev/prod variants) instead of
    // failing variant matching when the opt-in flag is on.
    flavorDimensions += "env"
    productFlavors {
        create("prod") {
            dimension = "env"
        }
        create("dev") {
            dimension = "env"
        }
    }

    packaging {
        jniLibs {
            // Hexagon DSP loading requires legacy packaging; the split's
            // .so files are extracted at install. 16 KiB ELF PT_LOAD
            // alignment (0x4000) is verified by tools/audit-apk.sh, not
            // re-asserted here.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":app"))
}
