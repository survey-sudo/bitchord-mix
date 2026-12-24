// Top-level build file where you can add configuration options common to all sub-projects/modules.
buildscript {
    repositories {
        google()
    }
    dependencies {
        /*
         * Overrides the D8/R8 that AGP 8.10.1 bundles (8.10.9). Gradle's conflict
         * resolution picks the higher version, so this is the whole mechanism.
         *
         * 8.10.x miscompiles `NowPlayingScreen`, which is large enough — 36
         * parameters, ~5,500 dex instructions, registers past v287 — to hit a
         * register-allocation bug in debug-mode dexing. Resolving phis at one of
         * the join points emits `const/16 v29, #int 48` over the register already
         * holding the `MeshPalette` from `rememberArtworkColors`, and the
         * `MeshGradientBackground` call downstream then reads it back as a
         * reference:
         *
         *   [0x116d] copy-reference v16<-v29 type=PositiveByteConstant
         *
         * ART's verifier rejects the whole class for that, so the dev build died
         * with a VerifyError the moment the player composed. The JVM bytecode
         * kotlinc produces is valid — the fault is entirely in the dex lowering,
         * and it is fixed as of 8.11.32. 8.13.x is the newest 8.x line, and also
         * the first to read Kotlin 2.3 @Metadata: 8.10.9 caps out at 2.2.0 and
         * warns "malformed kotlin.Metadata" on every class this project compiles.
         *
         * Only debug dexing is affected — release-mode allocation keeps the
         * palette in place, which is why prod builds were fine and only dev
         * crashed. Removable once AGP itself bundles something past 8.11.32.
         */
        classpath("com.android.tools:r8:8.13.23")
    }
}
/*
 * The version of the phone app and of the watch app that ships inside it, in
 * one place. The watch has to move with the phone: it is installed and updated
 * from the phone's own APK (see app/build.gradle.kts), and Android refuses an
 * update whose versionCode is lower than the one installed.
 *
 * No "v" in the name — the in-app updater reads it as a number; the "v" is the
 * release tag's alone.
 */
// FORK-HOOK(version): fork monotonic versioning + upstream release base
// Release identity is `<actual upstream version>-mix+<fork iteration>`; the
// plus sign is literal user-facing identity, not SemVer metadata, so it is
// never stripped or re-encoded as a space.
extra["bitchordVersionCode"] = 172
extra["bitchordVersionName"] = "1.11.1-mix+77"
extra["bitchordUpstreamBase"] = "v1.11.1"

/*
 * Bump this by hand before cutting each sideloaded test build ("beta2",
 * "beta3", ...) and blank it out before cutting the real release. Marks the
 * versionName above as a pre-release.
 *
 * The mix series keeps its own rules, because `1.10-mix+1` contains a hyphen
 * and is still a *stable* release:
 *
 *   - `1.10-mix+1`            stable (this marker blank)
 *   - `1.10-mix+1-beta1`      pre-release of that same iteration
 *
 * Only the extra `-betaN` suffix makes it a pre-release; the `-mix+N` part
 * alone never does. AppUpdateChecker.isNewer() therefore ranks stable
 * `1.10-mix+1` above `1.10-mix+1-beta1`, and both above the legacy
 * `1.10-djmix53` series. Testers still get the update prompt once the matching
 * tag is published.
 *
 * Applied to release builds as well as debug ones, and that is the whole
 * point of it. A sideloaded beta is a *release* build — signed with the real
 * key, installed over the real package — so leaving the marker off it is
 * exactly the case that strands a tester: their build calls itself 1.6.1,
 * the published 1.6.1 then matches it, isNewer() says no, and no prompt ever
 * comes. Blanking this line is the one step that turns a beta into a release,
 * so it is the one place to get right.
 *
 * The watch app carries the same marker. It needs no prompt logic of its own:
 * the phone compares the watch's installed APK with the one it carries, so a
 * beta watch app shows "Update available" as soon as the phone has the release.
 */
extra["bitchordBetaSuffix"] = ""

plugins {
    id("com.android.application") version "8.13.1" apply false
    id("com.android.library") version "8.13.1" apply false
    // Opt-in npu-qnn-addon Play Feature Delivery split (Master Plan 3.3);
    // only applied when -PenableNpuQnnSplit=true includes the module.
    id("com.android.dynamic-feature") version "8.13.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.4.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.10.3" apply false
}

/*
 * Bump the fork iteration (Part B11.2 / ADR 0004): increments
 * `bitchordVersionCode` and the `mix+N` iteration of `bitchordVersionName`
 * together, e.g. `1.10-mix+1` (96) -> `1.10-mix+2` (97), editing this file in
 * place. Refuses when the working tree is dirty, so a bump can never be
 * half-committed.
 *
 * The `+` is part of the name, not SemVer metadata: it is matched literally
 * and written back literally. The iteration is a plain integer, so it is never
 * zero-padded (`mix+9` -> `mix+10`, not `mix+010`). A legacy `djmixNN` name is
 * still accepted, keeping its historical two-digit padding, so an old base can
 * be bumped without hand-editing this file first.
 */
tasks.register("bumpMix") {
    group = "bitchord"
    description = "Increment bitchordVersionCode and the mix+N iteration together (refuses on a dirty tree)."

    doLast {
        val rootDir = project.rootDir

        fun runGit(vararg args: String): String {
            val proc = ProcessBuilder("git", "-C", rootDir.absolutePath, *args)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            check(rc == 0) { "git ${args.joinToString(" ")} failed (exit $rc): $out" }
            return out
        }

        val status = runGit("status", "--porcelain")
        if (status.isNotBlank()) {
            throw GradleException(
                "bumpMix: refusing — the working tree is dirty. " +
                    "Commit or stash first.\n$status"
            )
        }

        val file = rootDir.resolve("build.gradle.kts")
        val text = file.readText()
        val codeRe = Regex("""(extra\["bitchordVersionCode"\]\s*=\s*)(\d+)""")
        val mixRe = Regex("""(extra\["bitchordVersionName"\]\s*=\s*")([^"]*?-mix\+)(\d+)(")""")
        val djmixRe = Regex("""(extra\["bitchordVersionName"\]\s*=\s*")([^"]*?-djmix)(\d+)(")""")
        val codeMatch = codeRe.find(text)
            ?: throw GradleException("bumpMix: bitchordVersionCode assignment not found in build.gradle.kts")

        val newCode = codeMatch.groupValues[2].toInt() + 1
        val mixMatch = mixRe.find(text)
        val djmixMatch = if (mixMatch == null) djmixRe.find(text) else null
        if (mixMatch == null && djmixMatch == null) {
            throw GradleException(
                "bumpMix: bitchordVersionName with a mix+N (or legacy djmixNN) suffix not found in build.gradle.kts"
            )
        }

        val newName: String
        val updated: String
        if (mixMatch != null) {
            val newMix = mixMatch.groupValues[3].toInt() + 1
            newName = mixMatch.groupValues[2] + newMix.toString()
            updated = codeRe.replaceFirst(text, codeMatch.groupValues[1] + newCode.toString())
                .let { middle ->
                    mixRe.replaceFirst(
                        middle,
                        mixMatch.groupValues[1] + newName + mixMatch.groupValues[4]
                    )
                }
        } else {
            val legacy = djmixMatch!!
            val newDjmix = legacy.groupValues[3].toInt() + 1
            newName = legacy.groupValues[2] + newDjmix.toString().padStart(2, '0')
            updated = codeRe.replaceFirst(text, codeMatch.groupValues[1] + newCode.toString())
                .let { middle ->
                    djmixRe.replaceFirst(
                        middle,
                        legacy.groupValues[1] + newName + legacy.groupValues[4]
                    )
                }
        }
        file.writeText(updated)
        println("bumpMix: versionCode ${codeMatch.groupValues[2]} -> $newCode, " +
            "versionName -> $newName. Commit build.gradle.kts.")
    }
}

// Historical task name kept working: docs/reference/RELEASE.md and ADR 0004 still call
// `./gradlew bumpDjmix`. It is now an alias, not a second implementation.
tasks.register("bumpDjmix") {
    group = "bitchord"
    description = "Deprecated alias for bumpMix (kept for existing release docs)."
    dependsOn("bumpMix")
}
