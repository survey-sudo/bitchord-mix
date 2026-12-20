package com.music.bitchord.data

import com.music.bitchord.data.AppUpdateChecker.ReleaseLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun djmixBuildsOutrankCleanUpstreamAndEarlierDjmixBuilds() {
        assertTrue(AppUpdateChecker.isNewer("1.10-djmix53", "1.10-djmix52"))
        assertTrue(AppUpdateChecker.isNewer("1.10-djmix52", "1.10"))
        assertTrue(AppUpdateChecker.isNewer("1.10", "1.10-beta2"))
        assertTrue(AppUpdateChecker.isNewer("1.10-djmix52", "1.10-beta2"))
        assertTrue(AppUpdateChecker.isNewer("1.10-djmix10", "1.10-djmix9"))
        assertTrue(AppUpdateChecker.isNewer("1.10-djmix52", "1.10-djmix52-beta2"))
    }

    @Test
    fun newerUpstreamVersionOutranksOlderDjmixBuild() {
        assertTrue(AppUpdateChecker.isNewer("1.11", "1.10-djmix52"))
        assertTrue(AppUpdateChecker.isNewer("v1.11", "1.10-djmix52"))
        assertTrue(AppUpdateChecker.isNewer("1.11-djmix53", "1.10-djmix52"))
    }

    @Test
    fun equalOrOlderVersionsDoNotTriggerUpdate() {
        assertFalse(AppUpdateChecker.isNewer("1.10-djmix52", "1.10-djmix52"))
        assertFalse(AppUpdateChecker.isNewer("1.10", "1.10-djmix52"))
        assertFalse(AppUpdateChecker.isNewer("1.10-beta2", "1.10"))
        assertFalse(AppUpdateChecker.isNewer("1.10-beta2", "1.10-djmix52"))
        assertFalse(AppUpdateChecker.isNewer("1.10-djmix51", "1.10-djmix52"))
        assertFalse(AppUpdateChecker.isNewer("1.10-djmix52", "1.11"))
    }

    // --- 1.10-mix+N series ---------------------------------------------------

    @Test
    fun mixIterationsOrderNumericallyAndOutrankLegacyDjmix() {
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+2", "1.10-mix+1"))
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1", "1.10-djmix53"))
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1", "1.10"))
        // Not a lexicographic/string compare: mix+10 is a later iteration than
        // mix+9 even though "mix+10" < "mix+9" as text.
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+10", "1.10-mix+9"))
        assertFalse(AppUpdateChecker.isNewer("1.10-mix+9", "1.10-mix+10"))
        assertFalse(AppUpdateChecker.isNewer("1.10-mix+1", "1.10-mix+1"))
    }

    @Test
    fun bareMixVersionIsStableAndOutranksItsOwnBeta() {
        // `1.10-mix+1` contains a hyphen but is a release, not a prerelease.
        val stable = AppUpdateChecker.parseVersion("1.10-mix+1")
        assertEquals(ReleaseLine.MIX, stable.line)
        assertEquals(1, stable.forkIteration)
        assertFalse(stable.isPreRelease)

        val beta = AppUpdateChecker.parseVersion("1.10-mix+1-beta1")
        assertEquals(ReleaseLine.MIX, beta.line)
        assertEquals(1, beta.forkIteration)
        assertTrue(beta.isPreRelease)
        assertEquals(1, beta.preReleaseNum)

        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1", "1.10-mix+1-beta1"))
        assertFalse(AppUpdateChecker.isNewer("1.10-mix+1-beta1", "1.10-mix+1"))
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1-beta2", "1.10-mix+1-beta1"))
        assertFalse(AppUpdateChecker.isNewer("1.10-mix+1-beta1", "1.10-mix+1-beta2"))
        // A beta of the next iteration is still ahead of the previous stable.
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+2-beta1", "1.10-mix+1"))
        // But stable mix+2 beats its beta.
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+2", "1.10-mix+2-beta1"))
    }

    @Test
    fun legacyMisleadingPrefixCannotOutrankAMixBuild() {
        // Historical fork artifacts were named 2.3.0-djmix51 (vc93) while the
        // real provenance was 1.10. An installed mix build must never be told
        // that a bigger-looking legacy prefix is an upgrade.
        assertFalse(AppUpdateChecker.isNewer("2.3.0-djmix51", "1.10-mix+1"))
        assertFalse(AppUpdateChecker.isNewer("2.3.0-djmix51", "1.10-mix+1-beta1"))
        assertFalse(AppUpdateChecker.isNewer("9.9.9-djmix99", "1.10-mix+1"))
        // The migration itself is an upgrade, in one direction only.
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1", "2.3.0-djmix51"))
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1", "1.10-djmix53"))
    }

    @Test
    fun genuineUpstreamOrderingSurvivesTheMixSeries() {
        assertTrue(AppUpdateChecker.isNewer("1.11-mix+1", "1.10-mix+1"))
        assertTrue(AppUpdateChecker.isNewer("1.11", "1.10-mix+1"))
        assertTrue(AppUpdateChecker.isNewer("1.11-mix+1", "1.11"))
        assertFalse(AppUpdateChecker.isNewer("1.10-mix+1", "1.11"))
        assertFalse(AppUpdateChecker.isNewer("1.9-mix+9", "1.10-mix+1"))
        assertTrue(AppUpdateChecker.isNewer("1.10-mix+1", "1.9-mix+9"))
    }

    @Test
    fun mixTagsAreParsedWithTheLiteralPlusAndAVPrefix() {
        assertEquals(1, AppUpdateChecker.parseVersion("1.10-mix+1").forkIteration)
        assertEquals(1, AppUpdateChecker.parseVersion("v1.10-mix+1").forkIteration)
        assertEquals(ReleaseLine.MIX, AppUpdateChecker.parseVersion("v1.10-mix+1").line)
        assertEquals(listOf(1, 10), AppUpdateChecker.parseVersion("1.10-mix+1").parts)
        // A clean upstream release has no fork iteration at all.
        assertEquals(ReleaseLine.CLEAN, AppUpdateChecker.parseVersion("1.10").line)
        assertEquals(0, AppUpdateChecker.parseVersion("1.10").forkIteration)
    }

    @Test
    fun mangledPlusIsNotAcceptedAsTheMixRelease() {
        // If an unencoded `+` is turned into a space somewhere (URL, form, shell
        // word splitting), the name must NOT be silently accepted as the real
        // `1.10-mix+1`. It degrades to a generic pre-release of 1.10, which is
        // older, so nothing is ever offered as an upgrade because of it.
        val mangled = AppUpdateChecker.parseVersion("1.10-mix 1")
        assertEquals(ReleaseLine.CLEAN, mangled.line)
        assertFalse(AppUpdateChecker.isNewer("1.10-mix 1", "1.10-mix+1"))
        assertFalse(AppUpdateChecker.isNewer("1.10-mix 1", "1.10-djmix53"))
        // Same for a missing plus: `mix1` is not this series' release label.
        assertEquals(ReleaseLine.CLEAN, AppUpdateChecker.parseVersion("1.10-mix1").line)
        assertFalse(AppUpdateChecker.isNewer("1.10-mix1", "1.10-mix+1"))
    }

    @Test
    fun modelOnlyReleasesWithoutApkAssetNeverPrompt() {
        assertNull(
            AppUpdateChecker.selectUpdate(
                tag = "models-v1",
                releaseUrl = "https://github.com/survey-sudo/bitchord-mix/releases/tag/models-v1",
                apkUrl = null,
                notes = "Model weights only",
                currentVersion = "1.10-mix+1",
            ),
        )
        assertNull(
            AppUpdateChecker.selectUpdate(
                tag = "v1.10-mix+2",
                releaseUrl = "https://github.com/survey-sudo/bitchord-mix/releases/tag/v1.10-mix%2B2",
                apkUrl = null,
                notes = "Draft without APK",
                currentVersion = "1.10-mix+1",
            ),
        )
        val available = AppUpdateChecker.selectUpdate(
            tag = "v1.10-mix+2",
            releaseUrl = "https://github.com/survey-sudo/bitchord-mix/releases/tag/v1.10-mix%2B2",
            apkUrl = "https://github.com/survey-sudo/bitchord-mix/releases/download/v1.10-mix%2B2/bitchord-1.10-mix+2-vc97-arm64-v8a.apk",
            notes = "Release notes",
            currentVersion = "1.10-mix+1",
        )
        assertNotNull(available)
        assertEquals("1.10-mix+2", available?.version)
    }

    // --- real release-feed payloads ------------------------------------------

    private val feedJson = Json { ignoreUnknownKeys = true }

    /** The delivered artifact name the fixed publish step stages. */
    private fun deliveredApk(version: String, versionCode: Int): String =
        "bitchord-$version-vc$versionCode-arm64-v8a.apk"

    /**
     * The payload `release.yml` actually publishes: tag `ae3-1.10-mix1` (no
     * literal `+`, because the tag gate forbids one), release title
     * `BitChord ae3-1.10-mix1`, and the APK uploaded under the delivered name
     * `bitchord-<version>-vc<code>-arm64-v8a.apk`. The version and code are
     * passed explicitly so a tag/artifact disagreement is always deliberate.
     */
    private fun releasePayload(
        tag: String,
        version: String,
        versionCode: Int,
        apkAssetName: String? = deliveredApk(version, versionCode),
        apkState: String = "uploaded",
        extraAssets: List<Pair<String, String>> = emptyList(),
    ): JsonObject {
        val assets = buildList {
            if (apkAssetName != null) {
                add(
                    """{"name":"$apkAssetName","state":"$apkState",""" +
                        """"browser_download_url":"https://github.com/survey-sudo/bitchord-mix/releases/download/$tag/$apkAssetName"}""",
                )
            }
            extraAssets.forEach { (name, state) ->
                add(
                    """{"name":"$name","state":"$state",""" +
                        """"browser_download_url":"https://github.com/survey-sudo/bitchord-mix/releases/download/$tag/$name"}""",
                )
            }
        }
        val body = """
            {
              "tag_name": "$tag",
              "name": "BitChord $tag",
              "html_url": "https://github.com/survey-sudo/bitchord-mix/releases/tag/$tag",
              "body": "## BitChord $tag",
              "assets": [${assets.joinToString(",")}]
            }
        """.trimIndent()
        return feedJson.parseToJsonElement(body) as JsonObject
    }

    @Test
    fun publishedMixReleaseTagIsOfferedToAnOlderMixBuild() {
        // THE production case: the tag has no `+`, so parsing the raw tag alone
        // would read base "ae3" and never offer this update.
        val update = AppUpdateChecker.selectUpdateFromRelease(
            releasePayload("ae3-1.10-mix1", "1.10-mix+1", 96),
            currentVersion = "1.10-mix+1",
            // Gate inert: this case is about version equality, not the code.
            currentVersionCode = 0,
        )
        // Same version as the installed build -> correctly no prompt.
        assertNull(update)

        val newer = AppUpdateChecker.selectUpdateFromRelease(
            releasePayload("ae3-1.10-mix2", "1.10-mix+2", 97),
            currentVersion = "1.10-mix+1",
            currentVersionCode = 96,
        )
        assertNotNull(newer)
        assertEquals("1.10-mix+2", newer?.version)
        assertEquals(
            "https://github.com/survey-sudo/bitchord-mix/releases/download/ae3-1.10-mix2/" +
                "bitchord-1.10-mix+2-vc97-arm64-v8a.apk",
            newer?.apkUrl,
        )
    }

    @Test
    fun historicalNonAe3TagsStillResolve() {
        // Releases predating the `ae3-*` tag scheme were plain version tags.
        // These must keep working: they are the upgrade path off an installed
        // 1.10-djmix5x build.
        assertEquals(
            "1.10-mix+2",
            AppUpdateChecker.canonicalFeedVersion("v1.10-mix+2", null)?.version,
        )
        assertEquals(
            "1.10-mix+2",
            AppUpdateChecker.canonicalFeedVersion("1.10-mix+2", null)?.version,
        )
        assertEquals(
            "1.10-djmix53",
            AppUpdateChecker.canonicalFeedVersion("v1.10-djmix53", null)?.version,
        )
        assertEquals(
            "1.10-djmix53",
            AppUpdateChecker.canonicalFeedVersion("1.10-djmix53", null)?.version,
        )
        assertEquals("1.11", AppUpdateChecker.canonicalFeedVersion("v1.11", null)?.version)
        // And through the real entry point, with no asset name supplied.
        val offered = AppUpdateChecker.selectUpdate(
            tag = "v1.10-mix+2",
            releaseUrl = "https://github.com/survey-sudo/bitchord-mix/releases/tag/v1.10-mix%2B2",
            apkUrl = "https://github.com/survey-sudo/bitchord-mix/releases/download/v1.10-mix%2B2/" +
                "bitchord-1.10-mix+2-vc97-arm64-v8a.apk",
            notes = "Release notes",
            currentVersion = "1.10-mix+1",
        )
        assertNotNull(offered)
        assertEquals("1.10-mix+2", offered?.version)
        // A model-only tag is still never a version.
        assertNull(AppUpdateChecker.canonicalFeedVersion("models-v1", null))
        assertNull(AppUpdateChecker.canonicalFeedVersion("v1.8-models", null))
    }

    @Test
    fun auditedVersionCodeGatesTheUpdate() {
        // The canonical artifact name carries the audited code, which is
        // trustworthy where a versionName alone is not: Android refuses an APK
        // whose code is not greater than the installed one.
        val vc97 = AppUpdateChecker.canonicalFeedVersion(
            "ae3-1.10-mix2",
            "bitchord-1.10-mix+2-vc97-arm64-v8a",
        )
        assertNotNull(vc97)
        assertEquals("1.10-mix+2", vc97?.version)
        assertEquals(97, vc97?.versionCode)

        // vc97 over vc96 -> offered.
        assertNotNull(
            AppUpdateChecker.selectUpdate(
                tag = "ae3-1.10-mix2",
                releaseUrl = "https://github.com/survey-sudo/bitchord-mix/releases/tag/ae3-1.10-mix2",
                apkUrl = "https://example.invalid/bitchord-1.10-mix+2-vc97-arm64-v8a.apk",
                notes = null,
                currentVersion = "1.10-mix+1",
                apkAssetName = "bitchord-1.10-mix+2-vc97-arm64-v8a",
                currentVersionCode = 96,
            ),
        )
        // Same code -> refused even though the name looks newer.
        assertNull(
            AppUpdateChecker.selectUpdate(
                tag = "ae3-1.10-mix2",
                releaseUrl = "https://example.invalid/r",
                apkUrl = "https://example.invalid/bitchord-1.10-mix+2-vc96-arm64-v8a.apk",
                notes = null,
                currentVersion = "1.10-mix+1",
                apkAssetName = "bitchord-1.10-mix+2-vc96-arm64-v8a",
                currentVersionCode = 96,
            ),
        )
        // Older code -> refused.
        assertNull(
            AppUpdateChecker.selectUpdate(
                tag = "ae3-1.10-mix3",
                releaseUrl = "https://example.invalid/r",
                apkUrl = "https://example.invalid/bitchord-1.10-mix+3-vc95-arm64-v8a.apk",
                notes = null,
                currentVersion = "1.10-mix+1",
                apkAssetName = "bitchord-1.10-mix+3-vc95-arm64-v8a",
                currentVersionCode = 96,
            ),
        )
        // A legacy feed with no code in its name stays supported on name alone.
        assertNull(
            AppUpdateChecker.canonicalFeedVersion("ae3-1.10-mix2", "BitChord-1.10-mix2")?.versionCode,
        )
        assertNotNull(
            AppUpdateChecker.selectUpdate(
                tag = "v1.10-mix+2",
                releaseUrl = "https://example.invalid/r",
                apkUrl = "https://example.invalid/BitChord-1.10-mix+2.apk",
                notes = null,
                currentVersion = "1.10-mix+1",
                apkAssetName = "BitChord-1.10-mix+2",
                currentVersionCode = 96,
            ),
        )
    }

    @Test
    fun conflictingTagAndArtifactAreRefused() {
        // A manually tagged release can disagree with the artifact it carries.
        // Two recognised but different versions are inconsistent: refuse
        // rather than pick one.
        assertNull(
            AppUpdateChecker.canonicalFeedVersion(
                "ae3-1.11-mix1",
                "bitchord-1.10-mix+2-vc97-arm64-v8a",
            ),
        )
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload(
                    "ae3-1.11-mix1",
                    "1.10-mix+2",
                    97,
                    apkAssetName = "bitchord-1.10-mix+2-vc97-arm64-v8a.apk",
                ),
                currentVersion = "1.10-mix+1",
            ),
        )
        // Agreement is accepted, and the audited code comes from the artifact.
        val agreed = AppUpdateChecker.canonicalFeedVersion(
            "ae3-1.10-mix2",
            "bitchord-1.10-mix+2-vc97-arm64-v8a",
        )
        assertEquals("1.10-mix+2", agreed?.version)
        assertEquals(97, agreed?.versionCode)
        // A tag with no version at all (manual/draft) defers to the artifact.
        val manual = AppUpdateChecker.canonicalFeedVersion(
            "ae3-manual-4711",
            "bitchord-1.10-mix+2-vc97-arm64-v8a",
        )
        assertEquals("1.10-mix+2", manual?.version)
        assertEquals(97, manual?.versionCode)
        // Neither source usable -> nothing offered.
        assertNull(AppUpdateChecker.canonicalFeedVersion("ae3-manual-4711", "notes.txt"))
    }

    @Test
    fun legacyDjmixFeedStillOffersTheMixUpgradeAndNeverDowngrades() {
        // A published legacy release must be an upgrade over an installed older
        // legacy build...
        val fromLegacy = AppUpdateChecker.selectUpdateFromRelease(
            releasePayload(
                "ae3-1.10-djmix53",
                "1.10-djmix53",
                95,
                // Universal legacy asset name: no code in it, so the code gate
                // is inert and this case tests ordering alone.
                apkAssetName = "BitChord-1.10-djmix53.apk",
            ),
            currentVersion = "1.10-djmix52",
            currentVersionCode = 94,
        )
        assertNotNull(fromLegacy)
        assertEquals("1.10-djmix53", fromLegacy?.version)

        // ...and an installed mix build must never be offered an older legacy
        // release, however large its display prefix looks.
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload(
                    "ae3-2.3.0-djmix51",
                    "2.3.0-djmix51",
                    93,
                    apkAssetName = "BitChord-2.3.0-djmix51.apk",
                ),
                currentVersion = "1.10-mix+1",
                currentVersionCode = 96,
            ),
        )
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload(
                    "ae3-1.10-djmix53",
                    "1.10-djmix53",
                    95,
                    apkAssetName = "BitChord-1.10-djmix53.apk",
                ),
                currentVersion = "1.10-mix+1",
                currentVersionCode = 96,
            ),
        )
        // And the mix build does get offered over the legacy one. The installed
        // legacy build is vc95, so the mix+1 release (vc96) is installable.
        val overLegacy = AppUpdateChecker.selectUpdateFromRelease(
            releasePayload("ae3-1.10-mix1", "1.10-mix+1", 96),
            currentVersion = "1.10-djmix53",
            currentVersionCode = 95,
        )
        assertNotNull(overLegacy)
        assertEquals("1.10-mix+1", overLegacy?.version)
    }

    @Test
    fun feedTagFormsResolveWithoutGuessing() {
        assertEquals("1.10-mix+1", AppUpdateChecker.canonicalFeedVersion("ae3-1.10-mix1", null)?.version)
        assertEquals("1.10-mix+10", AppUpdateChecker.canonicalFeedVersion("ae3-1.10-mix10", null)?.version)
        assertEquals("1.10-djmix53", AppUpdateChecker.canonicalFeedVersion("ae3-1.10-djmix53", null)?.version)
        assertEquals("1.11", AppUpdateChecker.canonicalFeedVersion("ae3-1.11", null)?.version)
        // The literal `+` in an asset name is honoured when the tag is unusable.
        assertEquals(
            "1.10-mix+2",
            AppUpdateChecker.canonicalFeedVersion(
                "unknown-tag",
                "bitchord-1.10-mix+2-vc97-arm64-v8a",
            )?.version,
        )
        // Unrecognised input offers nothing rather than inventing a version.
        assertNull(AppUpdateChecker.canonicalFeedVersion("models-v1", null))
        assertNull(AppUpdateChecker.canonicalFeedVersion("ae3-", null))
        assertNull(AppUpdateChecker.canonicalFeedVersion("", null))
        assertNull(AppUpdateChecker.canonicalFeedVersion("ae3-not-a-version", null))
        // A hand-made `+` tag is not part of the published format, but if one
        // appears its version is still read correctly rather than as "ae3".
        assertEquals("1.10-mix+1", AppUpdateChecker.canonicalFeedVersion("ae3-1.10-mix+1", null)?.version)
    }

    @Test
    fun apkAssetMustMatchTheUpdaterPrefixAndBeUploaded() {
        // Gradle's internal output name is not an updater-visible asset.
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload(
                    "ae3-1.10-mix2",
                    "1.10-mix+2",
                    97,
                    apkAssetName = "app-prod-arm64-v8a-release.apk",
                ),
                currentVersion = "1.10-mix+1",
            ),
        )
        // The TV app's asset must never be offered to the phone app.
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload(
                    "ae3-1.10-mix2",
                    "1.10-mix+2",
                    97,
                    apkAssetName = "BitChordTV-1.10-mix+2.apk",
                ),
                currentVersion = "1.10-mix+1",
            ),
        )
        // A non-uploaded asset is not offered.
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload("ae3-1.10-mix2", "1.10-mix+2", 97, apkState = "new"),
                currentVersion = "1.10-mix+1",
                currentVersionCode = 96,
            ),
        )
        // A release with no APK asset at all falls back to the releases page.
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                releasePayload("ae3-1.10-mix2", "1.10-mix+2", 97, apkAssetName = null),
                currentVersion = "1.10-mix+1",
                currentVersionCode = 96,
            ),
        )
    }

    @Test
    fun vc165PublishedReleaseIsOfferedToVc163AndVc164() {
        val vc165 = releasePayload(
            tag = "ae3-1.11.1-mix70",
            version = "1.11.1-mix+70",
            versionCode = 165,
        )
        val from163 = AppUpdateChecker.selectUpdateFromRelease(
            vc165,
            currentVersion = "1.11.1-mix+68",
            currentVersionCode = 163,
        )
        assertNotNull(from163)
        assertEquals("1.11.1-mix+70", from163?.version)
        val from164 = AppUpdateChecker.selectUpdateFromRelease(
            vc165,
            currentVersion = "1.11.1-mix+69",
            currentVersionCode = 164,
        )
        assertNotNull(from164)
        assertEquals("1.11.1-mix+70", from164?.version)
        assertNull(
            AppUpdateChecker.selectUpdateFromRelease(
                vc165,
                currentVersion = "1.11.1-mix+70",
                currentVersionCode = 165,
            ),
        )
    }

    @Test
    fun foregroundRecheckRespectsSuccessAndFailureCooldowns() {
        val hour = 60L * 60L * 1000L
        val min = 60L * 1000L
        assertTrue(AppUpdateChecker.shouldCheck(nowMs = 1_000L, lastAttemptMs = 0L, lastSuccessMs = 0L, inFlight = false))
        assertFalse(AppUpdateChecker.shouldCheck(nowMs = 1_000L, lastAttemptMs = 0L, lastSuccessMs = 0L, inFlight = true))
        // Successful check: wait 3 hours.
        assertFalse(AppUpdateChecker.shouldCheck(nowMs = 10 * hour, lastAttemptMs = 8 * hour, lastSuccessMs = 8 * hour, inFlight = false))
        assertTrue(AppUpdateChecker.shouldCheck(nowMs = 11 * hour, lastAttemptMs = 8 * hour, lastSuccessMs = 8 * hour, inFlight = false))
        // Failed check (lastSuccess older than lastAttempt): wait 10 minutes.
        assertFalse(AppUpdateChecker.shouldCheck(nowMs = 10 * hour + 5 * min, lastAttemptMs = 10 * hour, lastSuccessMs = 6 * hour, inFlight = false))
        assertTrue(AppUpdateChecker.shouldCheck(nowMs = 10 * hour + 10 * min, lastAttemptMs = 10 * hour, lastSuccessMs = 6 * hour, inFlight = false))
        // Clock moved backwards: allow check rather than staying stuck forever.
        assertTrue(AppUpdateChecker.shouldCheck(nowMs = 1_000L, lastAttemptMs = 10 * hour, lastSuccessMs = 10 * hour, inFlight = false))
    }
}
