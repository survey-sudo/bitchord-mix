package com.music.bitchord.devctl

import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Pure admission shared by every Binder entry point. Never trust a claimed UID in a request. */
internal object DevctlAccess {
    fun enforce(uid: Int) {
        if (uid != 0 && uid != 2000) throw SecurityException("DEVCTL requires adb shell/root UID")
    }
}

@Serializable
internal data class DevctlRequest(
    val action: String,
    val query: String = "",
    val limit: Int = 50,
    val outId: String? = null,
    val inId: String? = null,
    val mediaId: String? = null,
    val seconds: Double = 10.0,
    val rank: Int? = null,
    val recipe: String? = null,
    val technique: String? = null,
    val planId: String? = null,
    val engineAutomix: Boolean? = null,
    val automix: Boolean? = null,
    val energy: Int? = null,
    val energyAuto: Boolean = false,
    val speed: Double? = null,
    val skipSilence: Boolean? = null,
    val shuffle: Boolean? = null,
    val index: Int? = null,
    val title: String? = null,
    val artist: String? = null,
    val mode: String? = null,
) {
    fun validate() {
        require(action in ACTIONS) { "Unknown action: $action" }
        require(limit in 1..500) { "limit must be 1..500" }
        require(query.length <= 512) { "query is too long" }
        require(seconds.isFinite() && seconds in 0.0..86_400.0) { "seconds must be finite and 0..86400" }
        require(energy == null || energy in 0..100) { "energy must be 0..100" }
        require(!energyAuto || energy == null) { "Choose manual energy or Auto, not both" }
        if (action == "engine") require(query in setOf("status", "events", "capture", "fail-writer", "qa-capture-start", "qa-capture-stop"))
        require(speed == null || (speed.isFinite() && speed in 0.25..3.0)) { "speed must be 0.25..3" }
        if (action == "configure") require(engineAutomix != null || automix != null || energy != null || energyAuto ||
            speed != null || skipSilence != null) { "configure needs automix, energy, speed or skip-silence" }
        if (action == "shuffle") require(shuffle != null) { "shuffle needs on or off" }
        if (action == "queue-remove") require(index != null && index >= 0) { "queue-remove needs a queue index >= 0" }
        if (action == "queue-stream") {
            require(!mediaId.isNullOrBlank() && mediaId.length <= 64 && mediaId.none { it.isWhitespace() }) { "queue-stream needs a video id" }
            require((mode ?: STREAM_MODES.first()) in STREAM_MODES) { "mode must be one of $STREAM_MODES" }
            require((title?.length ?: 0) <= 256 && (artist?.length ?: 0) <= 256) { "title/artist too long" }
        }
        if (action == "pair") require(!outId.isNullOrBlank() && !inId.isNullOrBlank()) { "pair needs outId and inId" }
        if (action == "next") require(!mediaId.isNullOrBlank()) { "next needs mediaId" }
        if (action == "override") {
            require(listOf(rank, recipe, technique).count { it != null } == 1) { "Choose exactly one of rank, recipe, technique" }
            require(rank == null || rank in 1..3) { "rank must be 1..3" }
            require(recipe == null || recipe.isNotBlank()) { "recipe must not be blank" }
            require(technique == null || technique.isNotBlank()) { "technique must not be blank" }
            require(!planId.isNullOrBlank()) { "override requires the current planId (stale-pair guard)" }
        }
        if (action == "seek-before") require(!planId.isNullOrBlank()) { "seek-before requires the current planId (stale-pair guard)" }
    }

    companion object {
        val ACTIONS = setOf("engine", "configure", "status", "search", "pair", "next", "play", "pause", "seek", "seek-before",
            "plan", "scores", "log", "candidates", "override", "capture", "export", "reset-taste",
            "shuffle", "queue-remove", "queue-stream")
        val STREAM_MODES = listOf("next", "end", "replace")
        val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    }
}

/** Select AFTER the ordinary ranker; never edit scores, pool membership or ranking weights. */
internal fun selectDevctlCandidate(plans: List<TransitionPlanV1>, request: DevctlRequest): TransitionPlanV1 {
    request.validate()
    return (request.rank?.let { plans.getOrNull(it - 1) }
        ?: request.recipe?.let { id -> plans.firstOrNull { it.recipeId == id } }
        ?: request.technique?.let { name -> plans.firstOrNull { it.choreography?.technique?.name == name } })
        ?: error("Requested candidate is not in this transition's prepared portfolio")
}

/** Placement reasons are already serialized in plan.json inside every flag bundle. */
internal fun markDevctlOverride(plan: TransitionPlanV1, request: DevctlRequest, timestampMs: Long): TransitionPlanV1 {
    val selector = request.rank?.let { "rank=$it" } ?: request.recipe?.let { "recipe=$it" } ?: "technique=${request.technique}"
    val marker = "DEVCTL_OVERRIDE adb $selector at=$timestampMs originalPlan=${request.planId} rankingUnchanged=true"
    return plan.copy(placementReasons = plan.placementReasons.filterNot { it.startsWith("DEVCTL_OVERRIDE ") } + marker)
}
