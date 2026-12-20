package com.music.bitchord.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.music.bitchord.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BitChord ships as a sideloaded APK off GitHub Releases rather than through
 * a store, so there's nothing to push an update notice on its own — this
 * polls the releases once per launch and compares them against the running
 * build. It asks every repo in [RELEASE_REPOS] and takes the newest version
 * any of them has, so a move of the repo doesn't strand installed apps. The phone app goes by the latest release's tag; the TV app,
 * which not every release ships, goes by the newest TV APK (see [findTvUpdate]).
 *
 * The update itself is also handled here: the release's `.apk` asset is
 * downloaded into the app's cache and handed to the system package installer,
 * so the whole round trip stays inside the app instead of bouncing out to a
 * browser.
 */
object AppUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        val apkUrl: String?,
        /** SHA-256 GitHub published for the asset, without the `sha256:` prefix. */
        val apkSha256: String? = null,
        val apkSize: Long? = null,
        /** The release's own Markdown body, shown as this update's "what's new". */
        val notes: String?,
    )

    internal data class UpdateAsset(
        val name: String,
        val url: String,
        val sha256: String?,
        val size: Long?,
    )

    private const val CACHE_SUBDIR = "updates"
    private const val PARTIAL_SUFFIX = ".part"
    private const val MAX_RETRIES = 5
    private const val RETRY_BASE_DELAY_MS = 1_000L
    private const val CHECK_SUCCESS_COOLDOWN_MS = 3L * 60L * 60L * 1000L
    private const val CHECK_FAILURE_COOLDOWN_MS = 10L * 60L * 1000L

    // FORK-HOOK(updater): point update checks at the fork repo and rank fork
    // iterations (`mix+N`, and legacy `djmixN`) above clean upstream releases
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/survey-sudo/bitchord-mix/releases/latest"

    /**
     * Owns the download so it isn't tied to the activity's composition: leaving
     * the app (or the window being recreated) no longer cancels it.
     */
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null

    /** The request currently in flight, so a cancel can interrupt it mid-read. */
    @Volatile
    private var activeCall: Call? = null

    // FORK-HOOK(updater): upstream's multi-repo lookup stays compiled for the TV app, but
    // it asks the fork only, so a fork build is never offered an upstream-signed APK.
    private val RELEASE_REPOS = listOf("survey-sudo/bitchord-mix")

    private fun releasesUrl(repo: String) = "https://api.github.com/repos/$repo/releases"
    private fun latestReleaseUrl(repo: String) = "${releasesUrl(repo)}/latest"
    /** Newest first; how far back the TV app looks for the last release that shipped it. */
    private fun recentReleasesUrl(repo: String) = "${releasesUrl(repo)}?per_page=30"
    private const val TV_APK_PREFIX = "BitChordTV-"

    private val json = Json { ignoreUnknownKeys = true }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available = _available.asStateFlow()

    /** Where this update's APK download currently stands, for the dialog's progress row. */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val fraction: Float) : DownloadState
        data class Ready(val file: File) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download = _download.asStateFlow()

    /** Set from the UI thread when the user cancels; polled between network reads. */
    @Volatile
    private var downloadCancelled = false

    @Volatile
    private var lastCheckAttemptMs = 0L

    @Volatile
    private var lastCheckSuccessMs = 0L

    private val checkInFlight = AtomicBoolean(false)

    /** The release this app would update to, and the version it would get from it. */
    internal data class Candidate(
        val release: JsonObject,
        val version: String,
        val asset: UpdateAsset?,
    )

    internal fun shouldCheck(
        nowMs: Long,
        lastAttemptMs: Long,
        lastSuccessMs: Long,
        inFlight: Boolean,
    ): Boolean {
        if (inFlight) return false
        if (lastAttemptMs <= 0L || nowMs < lastAttemptMs) return true
        return if (lastSuccessMs > 0L && lastSuccessMs >= lastAttemptMs) {
            nowMs - lastSuccessMs >= CHECK_SUCCESS_COOLDOWN_MS
        } else {
            nowMs - lastAttemptMs >= CHECK_FAILURE_COOLDOWN_MS
        }
    }

    /**
     * Re-checks on foreground return when enough time has passed since the last
     * attempt (3 h after a successful check, 10 min after an offline/error result),
     * so long-lived app processes still pick up newly published releases.
     */
    fun checkIfStale() {
        val nowMs = System.currentTimeMillis()
        if (!shouldCheck(nowMs, lastCheckAttemptMs, lastCheckSuccessMs, checkInFlight.get())) return
        downloadScope.launch { check() }
    }

    suspend fun check() = withContext(Dispatchers.IO) {
        if (!checkInFlight.compareAndSet(false, true)) return@withContext
        val nowMs = System.currentTimeMillis()
        lastCheckAttemptMs = nowMs
        try {
            runCatching {
                val request = Request.Builder()
                    .url(LATEST_RELEASE_URL)
                    .header("Accept", "application/vnd.github+json")
                    .build()
                val body = Http.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) null else response.body?.string()
                } ?: return@runCatching
                val release = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching
                lastCheckSuccessMs = nowMs
                selectUpdateFromRelease(release, BuildConfig.VERSION_NAME)?.let { candidate ->
                    val current = _available.value
                    if (current == null || isNewer(candidate.version, current.version)) {
                        _available.value = candidate
                    }
                }
            }
        } finally {
            checkInFlight.set(false)
        }
    }

    /**
     * The whole feed decision for one parsed release, with no network: what
     * [check] does once the body has arrived. Kept separate so the release
     * payload the workflow actually produces can be tested directly.
     */
    internal fun selectUpdateFromRelease(
        release: JsonObject,
        currentVersion: String,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
    ): UpdateInfo? {
        val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return null
        val url = release["html_url"]?.jsonPrimitive?.contentOrNull ?: return null
        val supportedAbis = Build.SUPPORTED_ABIS?.toList()?.takeIf { it.isNotEmpty() } ?: listOf(DEFAULT_ABI)
        val asset = selectUpdateApk(release, supportedAbis, BuildConfig.UPDATE_APK_PREFIX)
        val notes = release["body"]?.jsonPrimitive?.contentOrNull
        return selectUpdate(
            tag = tag,
            releaseUrl = url,
            apkUrl = asset?.url,
            notes = notes,
            currentVersion = currentVersion,
            apkAssetName = asset?.name?.dropLast(4),
            apkSha256 = asset?.sha256,
            apkSize = asset?.size,
            currentVersionCode = currentVersionCode,
        )
    }

    internal fun selectUpdate(
        tag: String,
        releaseUrl: String,
        apkUrl: String?,
        notes: String?,
        currentVersion: String,
        apkAssetName: String? = null,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        apkSha256: String? = null,
        apkSize: Long? = null,
    ): UpdateInfo? {
        if (apkUrl == null) return null
        // The feed's version is not the raw git tag. Release tags live in an
        // inert charset with no `+` (the workflow's tag gate forbids one), so
        // `ae3-1.10-mix1` is the published tag of versionName `1.10-mix+1`.
        // Comparing the raw tag would parse it as base "ae3" and no mix release
        // could ever be offered, so selection resolves a canonical version
        // first. See [canonicalFeedVersion].
        val feed = canonicalFeedVersion(tag, apkAssetName) ?: return null
        // A trustworthy audited code must be installable over this build.
        feed.versionCode?.let { if (it <= currentVersionCode) return null }
        return if (isNewer(feed.version, currentVersion)) {
            UpdateInfo(
                version = feed.version,
                releaseUrl = releaseUrl,
                apkUrl = apkUrl,
                apkSha256 = apkSha256,
                apkSize = apkSize,
                notes = notes,
            )
        } else {
            null
        }
    }

    /**
     * What one repo offers this app: its latest release, or for the TV app its
     * newest TV APK. Null when the repo doesn't exist (yet), can't be reached,
     * or has nothing for this app, so one repo's failure never hides the other.
     */
    private fun candidateFrom(repo: String, isTv: Boolean, abis: List<String>, prefix: String): Candidate? =
        runCatching {
            val request = Request.Builder()
                .url(if (isTv) recentReleasesUrl(repo) else latestReleaseUrl(repo))
                .build()
            val body = Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            } ?: return@runCatching null
            val parsed = json.parseToJsonElement(body)
            if (isTv) {
                findTvUpdate(parsed as? JsonArray ?: return@runCatching null, abis, prefix)
            } else {
                val release = parsed as? JsonObject ?: return@runCatching null
                val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                Candidate(release, tag.removePrefix("v"), selectUpdateApk(release, abis, prefix))
            }
        }.getOrNull()

    /**
     * The highest version among the repos' candidates. On a tie the earlier
     * repo's wins, which is the new one: the same release seen through the old
     * repo's redirect is no different, and the new repo's links stay current.
     */
    internal fun newest(candidates: List<Candidate?>): Candidate? {
        var best: Candidate? = null
        for (candidate in candidates) {
            if (candidate == null) continue
            if (best == null || isNewer(candidate.version, best.version)) best = candidate
        }
        return best
    }

    /**
     * A release only carries the TV app when the TV app changed, so the latest
     * release says nothing about it. This takes the highest-versioned TV APK
     * among the recent releases instead, reading the version off the file's
     * name (`BitChordTV-v1.11.apk`) rather than the release's tag, so an older
     * TV build attached to a newer release is not offered as that newer one.
     * Null when none of them has a TV APK for this device.
     */
    internal fun findTvUpdate(
        releases: JsonArray,
        supportedAbis: List<String>,
        prefix: String,
    ): Candidate? {
        var best: Candidate? = null
        for (release in releases.filterIsInstance<JsonObject>()) {
            // What `releases/latest` leaves out on its own.
            if (release["draft"]?.jsonPrimitive?.contentOrNull == "true") continue
            if (release["prerelease"]?.jsonPrimitive?.contentOrNull == "true") continue
            val asset = selectUpdateApk(release, supportedAbis, prefix) ?: continue
            val version = asset.name.substring(prefix.length)
                .dropLast(".apk".length)
                .substringBefore('_')
                .removePrefix("v")
            if (version.firstOrNull()?.isDigit() != true) continue
            if (best == null || isNewer(version, best.version)) {
                best = Candidate(release, version, asset)
            }
        }
        return best
    }

    /**
     * Wipes any APK left over from a previous run. Called once at cold start
     * so a downloaded update is only ever "Install Now" for the session that
     * downloaded it — the next launch starts clean rather than trying to work
     * out whether a leftover file is still good.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        // The download now outlives the activity, so this can run in a process
        // that is still downloading, or already holds a finished APK that the
        // dialog offers as "Install Now": leave both alone.
        if (downloadJob?.isActive == true || _download.value is DownloadState.Ready) return@withContext
        // A half-finished `.part` file is kept on purpose: it is what lets an
        // interrupted download pick up where it stopped instead of starting over
        // (a leftover for an older version is removed by the next [downloadApk]).
        File(context.cacheDir, CACHE_SUBDIR).listFiles()?.forEach {
            if (!it.name.endsWith(PARTIAL_SUFFIX)) it.delete()
        }
    }

    /**
     * Pick this device's APK: its own ABI split first, then the universal file.
     * Every asset's published digest and size travel with it so the download
     * can be verified before the installer sees it.
     */
    internal fun selectUpdateApk(
        release: JsonObject,
        supportedAbis: List<String>,
        prefix: String,
    ): UpdateAsset? {
        val apks = release["assets"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { asset ->
                val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val ours = name.startsWith(prefix, ignoreCase = true) &&
                    name.endsWith(".apk", ignoreCase = true) &&
                    asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
                if (!ours) return@mapNotNull null
                val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                    ?.removePrefix("sha256:")
                    ?.takeIf { it.length == 64 }
                val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                UpdateAsset(name, url, digest, size)
            }
            .orEmpty()

        supportedAbis.forEach { abi ->
            apks.firstOrNull { abiOf(it.name.dropLast(4)).equals(abi, ignoreCase = true) }
                ?.let { return it }
        }
        return apks.firstOrNull { abiOf(it.name.dropLast(4)) == null }
    }

    /** The ABI a split asset targets, or null when it is a universal build. */
    private fun abiOf(assetBaseName: String): String? =
        KNOWN_ABIS.firstOrNull { abi ->
            assetBaseName.endsWith("_$abi", ignoreCase = true) ||
                assetBaseName.endsWith("-$abi", ignoreCase = true)
        }

    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    private const val DEFAULT_ABI = "arm64-v8a"

    /**
     * What the feed says a release is: its version, plus the audited
     * versionCode when the artifact name carries one.
     */
    internal data class FeedVersion(
        val version: String,
        val versionCode: Int?,
    )

    /**
     * The version a release actually represents, resolved from the feed's own
     * metadata rather than from the display name.
     *
     * Release tags are deliberately inert (`^ae3-[A-Za-z0-9][A-Za-z0-9._-]*$`):
     * they are a git ref, a `gh` argument and a grep pattern, so the literal
     * `+` of `1.10-mix+1` cannot appear in one. The workflow therefore publishes
     * tag `ae3-1.10-mix1` for versionName `1.10-mix+1`. Parsing that raw tag
     * would read base `ae3` — a different upstream — and no mix release could
     * ever be offered.
     *
     * The tag is **not** assumed to be derived from the artifact: the workflow
     * also allows a manual `ae3-manual-<run>` tag, which carries no version at
     * all. So both sources are recognised independently and reconciled:
     *
     *  - `ae3-` tags: `ae3-<upstream>-mix<N>` becomes `<upstream>-mix+<N>`
     *    (the `+` is restored because the tag charset cannot hold it);
     *    `ae3-<upstream>-djmix<N>` and clean `ae3-<upstream>` pass through.
     *  - historical feeds: a bare or `v`-prefixed version (`v1.10-djmix53`,
     *    `v1.10-mix+2`, `1.11`), which keeps the literal `+` when present.
     *  - the canonical audited artifact name
     *    `bitchord-<version>-vc<code>-<abi>.apk`, which is the only source
     *    that also carries the audited versionCode.
     *
     * Reconciliation: if both a tag and a canonical asset name are recognised
     * they must agree, otherwise the feed is inconsistent and is refused
     * rather than guessed. A recognised artifact name wins over the tag because
     * it also carries the code. An audited code that is not greater than the
     * running [BuildConfig.VERSION_CODE] refuses the update outright — an APK
     * with a lower or equal code cannot be installed over this one. Older
     * feeds whose names carry no code stay supported on versionName alone.
     */
    internal fun canonicalFeedVersion(tag: String, apkAssetName: String?): FeedVersion? {
        val fromTag = versionFromTag(tag)
        val fromAsset = apkAssetName?.let { feedFromAssetName(it) }

        val chosen = when {
            fromAsset != null && fromTag != null -> {
                // Both recognised: they must describe the same release.
                if (!fromAsset.version.equals(fromTag, ignoreCase = true)) return null
                fromAsset
            }
            fromAsset != null -> fromAsset
            fromTag != null -> FeedVersion(fromTag, versionCode = null)
            else -> return null
        }
        return chosen
    }

    /** Version encoded in a release tag, or null when it carries none. */
    private fun versionFromTag(tag: String): String? {
        val raw = tag.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith(RELEASE_TAG_PREFIX, ignoreCase = true)) {
            val rest = raw.substring(RELEASE_TAG_PREFIX.length)
            if (rest.isEmpty()) return null
            // `ae3-1.10-mix1` -> `1.10-mix+1`. The tag form drops the `+`
            // because the tag charset has no room for it; the iteration is the
            // trailing integer of the `-mixN` group.
            MIX_TAG_FORM.matchEntire(rest)?.let { match ->
                return match.groupValues[1] + "-mix+" + match.groupValues[2]
            }
            // `ae3-1.10-djmix53` and clean `ae3-1.11` are already literal.
            if (DJMIX_TAG_FORM.matchEntire(rest) != null) return rest
            if (CLEAN_TAG_FORM.matchEntire(rest) != null) return rest
            // Anything else, including `ae3-manual-4711`, carries no version.
            return null
        }
        // Historical non-`ae3` feeds: `v1.10-djmix53`, `v1.10-mix+2`, `1.11`.
        // Deliberately conservative: the shape must start with a digit, so a
        // model-only tag such as `models-v1` is never read as a version.
        val bare = raw.removePrefix("v").removePrefix("V")
        if (!CLEAN_TAG_FORM.matches(bare)) return null
        return bare
    }

    /** Canonical audited artifact name -> version plus its versionCode. */
    private fun feedFromAssetName(assetBaseName: String): FeedVersion? {
        val prefix = BuildConfig.UPDATE_APK_PREFIX
        if (!assetBaseName.startsWith(prefix, ignoreCase = true)) return null
        // Drop the ABI tail: `-arm64-v8a` in the delivered name, `_arm64-v8a`
        // in an older split. Neither the version nor the code contains one.
        var stem = assetBaseName.substring(prefix.length).trim()
        abiOf(stem)?.let { abi ->
            stem = stem.removeSuffix(abi).trimEnd('_', '-')
        }
        if (stem.isEmpty()) return null

        CANONICAL_ASSET_FORM.matchEntire(stem)?.let { match ->
            val version = match.groupValues[1]
            val code = match.groupValues[2].toIntOrNull() ?: return null
            if (!looksLikeVersion(version)) return null
            return FeedVersion(version, code)
        }
        // Older feeds name the artifact with the version only (no `-vcNN-`):
        // `BitChord-1.10-djmix53`, `BitChord-v1.8`. Supported, without a code.
        val legacy = stem.removePrefix("v").removePrefix("V")
        if (!CLEAN_TAG_FORM.matches(legacy)) return null
        return FeedVersion(legacy, versionCode = null)
    }

    private fun looksLikeVersion(candidate: String): Boolean =
        VERSION_SHAPE.matches(candidate)

    private const val RELEASE_TAG_PREFIX = "ae3-"
    private const val PRERELEASE_WORD = "(?:alpha|beta|rc|pre|preview)\\.?\\d*"
    // Tag-safe renderings of the two fork series and of a clean upstream name.
    private val MIX_TAG_FORM = Regex("""^(\d+(?:\.\d+)*)-mix(\d+)$""", RegexOption.IGNORE_CASE)
    private val DJMIX_TAG_FORM = Regex(
        """^\d+(?:\.\d+)*-djmix\d+(?:-$PRERELEASE_WORD)?$""",
        RegexOption.IGNORE_CASE,
    )
    // A bare/v-prefixed or `ae3-`-stripped version: literal `+` allowed, must
    // start with a digit, and only a known prerelease word may trail it — so a
    // model-only name such as `1.8-models` is never read as a version.
    private val CLEAN_TAG_FORM = Regex(
        """^\d+(?:\.\d+)*(?:-mix\+\d+|-djmix\d+)?(?:-$PRERELEASE_WORD)?$""",
        RegexOption.IGNORE_CASE,
    )
    // `bitchord-<version>-vc<code>` after the ABI is stripped.
    private val CANONICAL_ASSET_FORM = Regex("""^(.+)-vc(\d+)$""", RegexOption.IGNORE_CASE)
    private val VERSION_SHAPE = Regex("""^\d+(?:\.\d+)*(?:-[A-Za-z0-9.+]+)*$""")

    /**
     * Starts the download on the checker's own scope, so it keeps going when
     * the activity is closed or recreated. Does nothing if one is already
     * running.
     */
    fun startDownload(context: Context) {
        if (downloadJob?.isActive == true) return
        val appContext = context.applicationContext
        // A cancelled download is no longer "active" but may still be winding
        // down; let it finish first, or it would see downloadCancelled reset by
        // this one and keep writing into the same `.part` file.
        val previous = downloadJob
        downloadJob = downloadScope.launch {
            previous?.join()
            downloadApk(appContext)
        }
    }

    /**
     * Streams the current update's APK into the app cache, reporting progress
     * through [download]. The bytes land in a `.part` file that is kept if the
     * transfer breaks (dropped connection, app killed): the next attempt asks
     * the server for the rest with an HTTP Range request. Network errors and
     * transient server answers are retried a few times with a growing delay.
     * A finished file survives a cancelled dialog: until the state is reset,
     * "Install Now" comes straight back without a second download.
     */
    suspend fun downloadApk(context: Context): Unit = withContext(Dispatchers.IO) {
        val info = _available.value ?: return@withContext
        val url = info.apkUrl ?: return@withContext
        downloadCancelled = false
        _download.value = DownloadState.Downloading(0f)

        val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val target = File(dir, "bitchord-${info.version}.apk")
        val partial = File(dir, target.name + PARTIAL_SUFFIX)
        // Drop anything that isn't this version's partial download.
        dir.listFiles()?.forEach { if (it != partial) it.delete() }

        var attempt = 0
        while (true) {
            try {
                if (!transfer(url, partial)) {
                    _download.value = DownloadState.Idle
                    return@withContext
                }
                // Checked on the finished file rather than while streaming, so a
                // download that was resumed across several attempts is covered too.
                val failure = verifyDownload(info.apkSize, info.apkSha256, partial)
                if (failure != null) {
                    // Never leave a file that failed verification where a later
                    // install could pick it up.
                    partial.delete()
                    _download.value = DownloadState.Failed(failure)
                    return@withContext
                }
                // Not worth failing the whole download over: if the move
                // doesn't take, the next pass finds the partial already
                // complete (416) and tries the move again.
                if (!partial.renameTo(target)) throw IOException("Couldn't save the downloaded update")
                _download.value = DownloadState.Ready(target)
                return@withContext
            } catch (e: CancellationException) {
                _download.value = DownloadState.Idle
                throw e
            } catch (e: IOException) {
                if (downloadCancelled) {
                    _download.value = DownloadState.Idle
                    return@withContext
                }
                if (++attempt > MAX_RETRIES) {
                    _download.value = DownloadState.Failed(e.message ?: "Download failed")
                    return@withContext
                }
                // delay() throws CancellationException if the job is cancelled
                // while waiting, which is deliberately left to propagate.
                delay(RETRY_BASE_DELAY_MS shl (attempt - 1))
            } catch (e: Exception) {
                _download.value = if (downloadCancelled) {
                    DownloadState.Idle
                } else {
                    DownloadState.Failed(e.message ?: "Download failed")
                }
                return@withContext
            }
        }
    }

    /** Answers that usually go away on their own, so are worth another attempt. */
    private fun isTransient(code: Int) =
        code == 408 || code == 425 || code == 429 || code >= 500

    /**
     * One pass at fetching [url] into [partial], continuing from whatever is
     * already there. Returns false if the user cancelled (the partial file is
     * left for a later resume), true once the file is complete, and throws
     * [IOException] for anything worth another attempt.
     */
    internal fun transfer(url: String, partial: File): Boolean {
        val have = partial.length()
        val request = Request.Builder().url(url)
            // Plain bytes only: a compressed range could not be appended to
            // the file on disk.
            .header("Accept-Encoding", "identity")
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        val call = Http.client.newCall(request)
        activeCall = call
        try {
            if (downloadCancelled) return false
            call.execute().use { response ->
                if (response.code == 416) {
                    // The server has nothing past what we hold: either the partial
                    // is already the whole file, or it doesn't belong to this file.
                    val size = response.header("Content-Range")?.substringAfter("/")?.toLongOrNull()
                    if (size == have) return true
                    partial.delete()
                    throw IOException("Download restarted")
                }
                if (isTransient(response.code)) throw IOException("Download failed: HTTP ${response.code}")
                check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
                val body = response.body ?: throw IOException("Empty download body")

                // 206 continues the partial file, but only if it starts where
                // we left off; a plain 200 means the server ignored the Range
                // header and is sending everything again.
                val resumed = response.code == 206 && have > 0
                if (resumed) {
                    val start = response.header("Content-Range")
                        ?.removePrefix("bytes ")?.substringBefore("-")?.toLongOrNull()
                    if (start != have) {
                        partial.delete()
                        throw IOException("Server resumed from the wrong place")
                    }
                }
                val offset = if (resumed) have else 0L
                val remaining = body.contentLength().takeIf { it > 0 }
                val total = remaining?.let { it + offset }

                var written = offset
                body.byteStream().use { input ->
                    java.io.FileOutputStream(partial, resumed).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (downloadCancelled) return false
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            written += read
                            total?.let {
                                _download.value =
                                    DownloadState.Downloading((written.toFloat() / it).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                if (total != null && written != total) throw IOException("Connection closed early")
            }
        } finally {
            activeCall = null
        }
        return true
    }

    /**
     * Stops an in-flight download. The request is cancelled too, so a stalled
     * connection stops now instead of when its read times out; the partial
     * file stays for a later resume.
     */
    fun cancelDownload() {
        downloadCancelled = true
        activeCall?.cancel()
        downloadJob?.cancel()
    }

    /**
     * Checks a finished download against the size and SHA-256 GitHub published
     * for the asset. Returns what is wrong with it, or null if it is fine (or
     * the release published nothing to check against).
     */
    internal fun verifyDownload(expectedSize: Long?, expectedSha256: String?, file: File): String? {
        if (expectedSize != null && file.length() != expectedSize) {
            return "Downloaded APK size does not match the release"
        }
        if (expectedSha256 != null) {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
            if (!expectedSha256.equals(actual, ignoreCase = true)) return "Downloaded APK failed its SHA-256 check"
        }
        return null
    }

    /** Back to square one after a failure, so the dialog offers Download again. */
    fun resetDownload() {
        _download.value = DownloadState.Idle
    }

    /**
     * Hands a downloaded APK to the system installer.
     *
     * Sideloaded apps need the user's blessing per app ("install unknown apps");
     * without it the installer intent silently does nothing on most ROMs, so
     * the user is sent to that one switch first and taps Install again after.
     * Some TV builds have no such settings screen; there the installer is
     * launched anyway and shows its own "not allowed" prompt with a way in.
     */
    fun installApk(context: Context, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (opened) return
        }
        // Digest and size are checked before this point; also refuse an APK
        // that is a different package, which would otherwise hand the user a
        // silent failed install after a 100 MB download.
        //
        // Reported through the download state, never thrown: both the phone
        // and TV dialogs call this straight from a click handler, so an
        // exception here would crash the app (e.g. a dev build offered the
        // release package).
        val archive = runCatching { context.packageManager.getPackageArchiveInfo(file.absolutePath, 0) }.getOrNull()
        if (!isExpectedPackage(archive?.packageName, context.packageName)) {
            file.delete()
            _download.value = DownloadState.Failed("Downloaded APK is not ${context.packageName}")
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.startActivity(
            Intent(Intent.ACTION_INSTALL_PACKAGE)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK,
                ),
        )
    }

    /** Whether a downloaded APK's package is the one installed; an unreadable archive is not. */
    internal fun isExpectedPackage(archivePackage: String?, ownPackage: String): Boolean =
        archivePackage != null && archivePackage == ownPackage

    /**
     * Which release line a version belongs to. The fork renamed its releases
     * from `<upstream>-djmix<N>` to `<upstream>-mix+<N>`. The mix line
     * supersedes the djmix line outright, so the two are never ranked against
     * each other by a numeric display prefix alone: a legacy `2.3.0-djmix51`
     * must not look newer than `1.10-mix+1` just because `2.3.0` > `1.10`.
     */
    internal enum class ReleaseLine(val rank: Int) {
        /** Plain upstream BitChord, no fork suffix. */
        CLEAN(0),

        /** Legacy fork line: `<upstream>-djmix<N>`. No longer published. */
        DJMIX(1),

        /** Current fork line: `<upstream>-mix+<N>`. */
        MIX(2),
    }

    /**
     * A version split into its numeric dotted parts, the fork iteration of its
     * release line, and whether it carries a pre-release suffix like `-beta2`.
     *
     * `<upstream>-mix+<N>` is a *stable* release even though it contains a
     * hyphen: only an extra suffix (`-mix+1-beta1`) makes it a pre-release.
     */
    internal data class ParsedVersion(
        val parts: List<Int>,
        val line: ReleaseLine,
        val forkIteration: Int,
        val isPreRelease: Boolean,
        val preReleaseNum: Int,
    )

    // The `+` in `mix+1` is literal release identity, not SemVer build
    // metadata: it is required, matched literally, and never stripped. A name
    // whose `+` was mangled into a space (`1.10-mix 1`) is deliberately NOT
    // accepted as this release: silently treating a corrupted name as the real
    // one is how an unencoded `+` would go unnoticed. The iteration is a plain
    // integer, so `mix+9` sorts below `mix+10`.
    private val MIX_SUFFIX = Regex("""^mix\+(\d+)(?:-(.+))?$""", RegexOption.IGNORE_CASE)
    private val DJMIX_SUFFIX = Regex("""^djmix(\d+)(?:-(.+))?$""", RegexOption.IGNORE_CASE)
    private val TRAILING_INT = Regex("""(\d+)$""")

    private fun trailingInt(text: String): Int =
        TRAILING_INT.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    internal fun parseVersion(raw: String): ParsedVersion {
        val trimmed = raw.trim().removePrefix("v")
        val dash = trimmed.indexOf('-')
        val base = if (dash >= 0) trimmed.substring(0, dash) else trimmed
        val suffix = if (dash >= 0) trimmed.substring(dash + 1) else null
        val parts = base.split(".").map { it.toIntOrNull() ?: 0 }
        if (suffix.isNullOrEmpty()) {
            return ParsedVersion(parts, ReleaseLine.CLEAN, forkIteration = 0, isPreRelease = false, preReleaseNum = 0)
        }
        MIX_SUFFIX.matchEntire(suffix)?.let { match ->
            val rest = match.groupValues[2].takeIf { it.isNotEmpty() }
            return ParsedVersion(
                parts,
                ReleaseLine.MIX,
                forkIteration = match.groupValues[1].toIntOrNull() ?: 0,
                isPreRelease = rest != null,
                preReleaseNum = rest?.let { trailingInt(it) } ?: 0,
            )
        }
        DJMIX_SUFFIX.matchEntire(suffix)?.let { match ->
            val rest = match.groupValues[2].takeIf { it.isNotEmpty() }
            return ParsedVersion(
                parts,
                ReleaseLine.DJMIX,
                forkIteration = match.groupValues[1].toIntOrNull() ?: 0,
                isPreRelease = rest != null,
                preReleaseNum = rest?.let { trailingInt(it) } ?: 0,
            )
        }
        return ParsedVersion(
            parts,
            ReleaseLine.CLEAN,
            forkIteration = 0,
            isPreRelease = true,
            preReleaseNum = trailingInt(suffix),
        )
    }

    /**
     * Numeric, dot-separated comparison — "1.10" outranks "1.9" — with fork
     * ranking inside one upstream base:
     *
     *     mix+2 > mix+1 > mix+1-beta1 > legacy djmix53 > clean 1.10
     *
     * The mix line and the legacy djmix line are never ordered by their numeric
     * prefix (see [ReleaseLine]); every other comparison keeps plain upstream
     * ordering, so `1.11` still outranks `1.10-mix+1`, and clean releases still
     * outrank `-betaN` pre-releases of the same base.
     */
    internal fun isNewer(latest: String, current: String): Boolean {
        val l = parseVersion(latest)
        val c = parseVersion(current)

        // Explicit legacy -> mix migration. The mix line replaced the djmix
        // line, so no djmix tag can ever be a genuine upgrade over a mix build,
        // however large its display prefix looks; and a mix build is always an
        // upgrade over a legacy one.
        if (l.line == ReleaseLine.MIX && c.line == ReleaseLine.DJMIX) return true
        if (l.line == ReleaseLine.DJMIX && c.line == ReleaseLine.MIX) return false

        for (i in 0 until maxOf(l.parts.size, c.parts.size)) {
            val a = l.parts.getOrElse(i) { 0 }
            val b = c.parts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        if (l.line != c.line) return l.line.rank > c.line.rank
        if (l.forkIteration != c.forkIteration) return l.forkIteration > c.forkIteration
        if (l.isPreRelease != c.isPreRelease) return c.isPreRelease && !l.isPreRelease
        return l.isPreRelease && c.isPreRelease && l.preReleaseNum > c.preReleaseNum
    }
}
