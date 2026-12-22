package com.music.bitchord.djmix.core.learning

import kotlinx.serialization.Serializable
import kotlin.math.abs

/** Deliberately independent of recipe/track IDs. Unknown evidence is absent, never zero. */
@Serializable
data class ContextValue(val value: Double, val confidence: Double, val source: String, val covered: Boolean)

@Serializable
data class TransitionContext(
    val featureVersion: Int = 1,
    val categories: Map<String, String> = emptyMap(),
    val values: Map<String, ContextValue> = emptyMap(),
) {
    fun complete(): Boolean = featureVersion == 1 && CATEGORIES.all { !categories[it].isNullOrBlank() && categories[it] != "unknown" } &&
        CALIPERS.all { (key, _) -> values[key]?.let { it.value.isFinite() && it.confidence.isFinite() &&
            it.confidence in .70..1.0 && it.source.isNotBlank() && it.covered } == true }

    fun matches(other: TransitionContext): Boolean {
        if (!complete() || !other.complete() || CATEGORIES.any { categories[it] != other.categories[it] }) return false
        val distances = CALIPERS.map { (key, caliper) ->
            val a = values.getValue(key); val b = other.values.getValue(key)
            if (a.source != b.source) return false
            abs(a.value - b.value) / caliper
        }
        return distances.all { it <= 1.0 } && distances.average() <= .25
    }

    companion object {
        val CATEGORIES = setOf("phraseCompletion", "tempoRelation", "vocalPresence", "eventRelation")
        val CALIPERS = linkedMapOf(
            "phraseOffsetBeats" to 1.0, "incomingPhaseBeats" to 1.0,
            "deltaLu" to 1.0, "dipLu" to 1.0, "spikeLu" to 1.0,
            "foldedTempoGap" to .02, "outRate" to .01, "inRate" to .01, "groove" to .10,
            "vocalShare" to .10, "vocalDurationBars" to 1.0, "outVocalEndBeats" to 1.0, "inVocalStartBeats" to 1.0,
            "buildOffsetBars" to .25, "dropOffsetBars" to .25,
            "coexistenceBars" to 1.0, "exchangeBars" to 1.0, "wetExposure" to .10, "eventDensity" to .10, "intensity" to .10,
        )
    }
}

@Serializable
enum class FeedbackOrigin { PRODUCTION, TEST, AUDITION, UNKNOWN }

@Serializable
data class ContextProfile(val profileId: String, val activatedAtMs: Long, val resetEpoch: Long)

@Serializable
data class ContextOutcome(
    val explicit: Int? = null,
    val earlySkipAtMs: Long? = null,
    val seekBackAtMs: Long? = null,
    val seekFromMs: Long? = null,
    val seekToMs: Long? = null,
    val replayAtMs: Long? = null,
    val playedThroughAtMs: Long? = null,
    /** Explicit "Remix / Different Transition" tap on this transition (§4.2, reward −1.0). */
    val remixRejectedAtMs: Long? = null,
    val earlySkipWindowMs: Long = 5_000,
) {
    val value: Double get() = explicit?.toDouble() ?: when {
        earlySkipAtMs != null || seekBackAtMs != null || remixRejectedAtMs != null -> -1.0
        replayAtMs != null -> .30
        playedThroughAtMs != null -> .25
        else -> 0.0
    }
    val weight: Double get() = if (explicit != null) { if (explicit == 0) 0.0 else 1.0 } else if (value != 0.0) .25 else 0.0
}

/** One detached admitted transition. IDs/recipe are diagnostics and support caps, never predictors. */
@Serializable
data class ContextFeedback(
    val schema: Int = 1,
    val profileId: String,
    val resetEpoch: Long,
    val transitionKey: String,
    val sessionId: String,
    val origin: FeedbackOrigin,
    val createdAtMs: Long,
    val pairKey: String,
    val planId: String,
    val generation: Long,
    val playerEpoch: Long,
    val recordId: Long? = null,
    val recipeId: String,
    val outFingerprint: String?,
    val inFingerprint: String?,
    val energy: Int,
    val route: String,
    val context: TransitionContext,
    val executedFrozenMove: Boolean = false,
    val diagnosticOnly: Boolean = true,
    val frozenPlanJson: String,
    val frozenScriptJson: String?,
    val outcome: ContextOutcome = ContextOutcome(),
    /** Mix-shape features from the frozen plan; old rows without them are ignored by learning. */
    val mixFeatures: List<Double> = emptyList(),
) {
    fun compatible(profile: ContextProfile, nowMs: Long): Boolean = schema == 1 && context.featureVersion == 1 &&
        profileId == profile.profileId && resetEpoch == profile.resetEpoch && origin == FeedbackOrigin.PRODUCTION &&
        createdAtMs >= profile.activatedAtMs && nowMs >= createdAtMs && nowMs - createdAtMs <= RETENTION_MS
    fun rankable(profile: ContextProfile, nowMs: Long): Boolean = compatible(profile, nowMs) && !diagnosticOnly &&
        executedFrozenMove && !outFingerprint.isNullOrBlank() && !inFingerprint.isNullOrBlank() && context.complete()

    companion object { const val RETENTION_MS = 90L * 24 * 60 * 60 * 1000 }
}

/** Neither old release flags nor imported profile data can activate ranking. */
object ContextTastePolicy {
    const val legacyTechniqueTasteEnabled = false
    const val contextPersonalizationEnabled = false
}
