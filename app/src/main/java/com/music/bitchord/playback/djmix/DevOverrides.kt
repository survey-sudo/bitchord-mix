package com.music.bitchord.playback.djmix

import com.music.bitchord.BuildConfig
import org.json.JSONObject
import java.io.File

/**
 * Debug-only live tuning overrides read from `/sdcard/Android/data/<pkg>/files/dev_overrides.json`
 * (or the app's external files dir when registered). Lets developers iterate on numeric/policy
 * parameters via `adb push` in <1s without rebuilding a 100 MB APK.
 *
 * Strictly no-op in release builds (`BuildConfig.DEBUG == false`) and lock-free on the audio thread,
 * with one exception: [engineAutomix] is the continuous engine's default-on gate, which every build
 * type reads. A debug build can switch it off (`engineAutomix: false` in the file, or devctl) to A/B
 * against the legacy two-player path; a release build always answers true here and is steered only by
 * the engine kill switch in `DjmixFlags` and by the per-boundary entry verdict.
 */
object DevOverrides {
    internal var engine: java.lang.ref.WeakReference<com.music.bitchord.playback.engine.EnginePlayer>? = null
    /** Last engine-entry verdict (entered, refused with the reason, or returned to ExoPlayer), for `engine status`. */
    @Volatile internal var engineEntry: String = "none"
    @Volatile private var engineOverride: Boolean? = null
    /** The continuous engine plays AutoMix by default in every build type. Debug builds may opt out. */
    val engineAutomix get() = if (BuildConfig.DEBUG) (engineOverride ?: snapshot().engineAutomix) else true
    internal fun setEngine(enabled: Boolean) { if (BuildConfig.DEBUG) engineOverride = enabled }

    data class Snapshot(
        val engineAutomix: Boolean = true,
        val spliceOffsetFrames: Long = 0L,
        val forceMixEnergy: Int? = null,
        val stemsEnabledOverride: Boolean? = null,
        /** QA-only: lets a test build run fresh CPU SCNet past the memory budget guard. */
        val qaScnetGuardOff: Boolean = false,
        /** QA-only: the next pair's stems are worked on through a playing mix. Off until a phone run clears the audio path. */
        val qaStemsThroughMix: Boolean = false,
        /** Plan on repaired beats and search the best exits and landings first (PlannerRequest.trueMoments). */
        val trueMoments: Boolean = false,
    )

    /**
     * The one override allowed outside debug builds: the qa flavor (signed QA
     * capture builds, `BuildConfig.FLAVOR == "qa"`). Reachable exactly when
     * DEBUG (any flavor's debug build type, e.g. prodDebug — a non-shippable
     * build) or the qa flavor is in use. Unreachable in prod/dev *release*
     * and benchmark builds, which is what ships.
     */
    internal fun qaOverrideAllowed(debug: Boolean, flavor: String?): Boolean =
        debug || flavor == "qa"

    /** QA SCNet-guard override state; false unless allowed here AND requested in the file. */
    fun qaScnetGuardOff(): Boolean {
        if (!qaOverrideAllowed(BuildConfig.DEBUG, BuildConfig.FLAVOR)) return false
        refreshIfNeeded(force = false)
        return cached.qaScnetGuardOff
    }

    /** Same rule as [qaScnetGuardOff]: never true in a build that ships. */
    fun qaStemsThroughMix(): Boolean {
        if (!qaOverrideAllowed(BuildConfig.DEBUG, BuildConfig.FLAVOR)) return false
        refreshIfNeeded(force = false)
        return cached.qaStemsThroughMix
    }

    @Volatile private var dir: File? = null
    @Volatile private var lastMtime: Long = -1L
    @Volatile private var lastCheckedMs: Long = 0L
    @Volatile private var cached: Snapshot = Snapshot()

    fun init(externalFilesDir: File?) {
        // Register the file in debug builds and in the qa flavor (for the one
        // QA-gated override above); every other accessor stays DEBUG-only, so
        // this widens nothing else.
        if (!qaOverrideAllowed(BuildConfig.DEBUG, BuildConfig.FLAVOR)) return
        dir = externalFilesDir
        refreshIfNeeded(force = true)
    }

    /** Audio-thread safe: reads only a volatile snapshot, never touches disk. */
    fun spliceOffsetFrames(): Long = if (BuildConfig.DEBUG) cached.spliceOffsetFrames else 0L

    fun snapshot(): Snapshot {
        if (!BuildConfig.DEBUG) return Snapshot()
        refreshIfNeeded(force = false)
        return cached
    }

    private fun refreshIfNeeded(force: Boolean) {
        val base = dir ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckedMs < 1_000L) return
        lastCheckedMs = now
        val file = File(base, "dev_overrides.json")
        if (!file.exists()) {
            if (lastMtime != 0L) {
                lastMtime = 0L
                cached = Snapshot()
            }
            return
        }
        val mtime = file.lastModified()
        if (!force && mtime == lastMtime) return
        lastMtime = mtime
        runCatching {
            val json = JSONObject(file.readText())
            cached = Snapshot(
                engineAutomix = json.optBoolean("engineAutomix", true),
                spliceOffsetFrames = json.optLong("spliceOffsetFrames", 0L).coerceIn(-4800L, 4800L),
                forceMixEnergy = if (json.has("forceMixEnergy") && !json.isNull("forceMixEnergy")) {
                    json.optInt("forceMixEnergy").coerceIn(0, 100)
                } else null,
                stemsEnabledOverride = if (json.has("stemsEnabled") && !json.isNull("stemsEnabled")) {
                    json.optBoolean("stemsEnabled")
                } else null,
                qaScnetGuardOff = json.optBoolean("qaScnetGuardOff", false),
                qaStemsThroughMix = json.optBoolean("qaStemsThroughMix", false),
                trueMoments = json.optBoolean("trueMoments", false),
            )
        }
    }
}
