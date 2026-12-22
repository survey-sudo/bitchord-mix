pluginManagement {
    repositories {
        google()
        // Maven Central rate-limits CI runners (HTTP 429), so CI asks Google's mirror of it first.
        if (System.getenv("CI") != null) maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // See pluginManagement above.
        if (System.getenv("CI") != null) maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        // NewPipeExtractor is published via JitPack.
        maven("https://jitpack.io")
    }
}

rootProject.name = "BitChord"
include(":shared")
include(":sharedUi")
// FORK-HOOK(djmix-modules): AE3 pure KMP automix modules
include(":djmix-core")
include(":djmix-render") // Pure JVM Flag-bundle replay; no Android or JNI.
include(":djmix-analysis") // Standalone host analysis; not an app/shared runtime dependency.

// The Android module only when there is an SDK to build it against. A machine
// set up for the desktop alone has none, and including it there fails at
// configuration time — before the desktop module it has nothing to do with can
// build at all.
// Read as a Properties file, not line by line: Android Studio writes the path
// escaped (`C\:\Users\...` on Windows), and only Properties undoes that.
val androidSdk: String? = file("local.properties")
    .takeIf { it.isFile }
    ?.let { f -> java.util.Properties().apply { f.inputStream().use(::load) } }
    ?.getProperty("sdk.dir")
    ?.trim()
    ?: System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")

// Opt-in Play Feature Delivery split (Master Plan 3.3): included only with
// -PenableNpuQnnSplit=true, so default prodRelease/CI builds stay 100%
// CPU-only with zero Play Feature overhead. See npu-qnn-addon/README.md.
val enableNpuQnnSplit = gradle.startParameter.projectProperties["enableNpuQnnSplit"] == "true"

if (androidSdk != null && file(androidSdk).isDirectory) {
    include(":app")
    if (enableNpuQnnSplit) {
        // AGP feature names allow only letters/digits/underscores (a
        // hyphenated feature name fails FeatureSetMetadataWriterTask), so
        // the project path is :npu_qnn_addon while its directory — and all
        // module contents — stay npu-qnn-addon/.
        include(":npu_qnn_addon")
        project(":npu_qnn_addon").projectDir = file("npu-qnn-addon")
    }
    // FORK-HOOK(settings-modules): TV and Wear are separate products; fork ships phone APK only.
    // include(":tv")
    // include(":wearos")
} else {
    logger.lifecycle("No Android SDK found — building the desktop targets only.")
}
