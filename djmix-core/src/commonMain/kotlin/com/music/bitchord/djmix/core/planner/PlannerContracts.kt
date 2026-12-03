package com.music.bitchord.djmix.core.planner

import kotlinx.serialization.Serializable

@Serializable
data class UpcomingTrackSummary(
    val trackId: String,
    val bpm: Double = 0.0,
    val energy: Float? = null,
    val genre: String? = null,
)
