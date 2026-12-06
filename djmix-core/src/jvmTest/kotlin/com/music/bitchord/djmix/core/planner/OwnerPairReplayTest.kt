package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test

/**
 * Replays the planner on real analyses exported in flag reports (analysis_out.json /
 * analysis_in.json per directory). Owner data stays outside the repository: point
 * BITCHORD_OWNER_PAIRS at a directory of report folders. Without it the test does nothing.
 * Prints, per pair and level, the ranked techniques so policy changes can be compared on
 * real songs, including a chained run where each winner becomes the next pair's history.
 */
class OwnerPairReplayTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun replayOwnerPairs() {
        val root = System.getenv("BITCHORD_OWNER_PAIRS")?.let(::File)?.takeIf { it.isDirectory } ?: return
        val pairs = root.listFiles().orEmpty().filter { File(it, "analysis_out.json").isFile && File(it, "analysis_in.json").isFile }
            .sortedBy { it.name }
            .map { dir ->
                dir.name to (json.decodeFromString(TrackAnalysisV3.serializer(), File(dir, "analysis_out.json").readText()) to
                    json.decodeFromString(TrackAnalysisV3.serializer(), File(dir, "analysis_in.json").readText()))
            }
            .distinctBy { (_, p) -> p.first.trackId to p.second.trackId }
        for (level in listOf(DjLevel.FESTIVAL, DjLevel.CLUB)) {
            val recent = ArrayList<com.music.bitchord.djmix.core.contracts.DjTechnique>()
            for ((name, p) in pairs) {
                for (noStems in listOf(true, false)) {
                    val request = PlannerRequest(1, p.first, p.second, djLevel = level, positionMs = 20_000,
                        preferNoStemVariant = noStems, recentTechniques = recent.toList())
                    val portfolio = PairPlanner.planPortfolio(request)
                    val ranked = portfolio.candidates.joinToString { "${it.choreography?.technique}(${it.overlapDurationMs / 1000}s)" }
                    println("REPLAY $level noStems=$noStems ${p.first.trackId}(${"%.1f".format(p.first.bpm)})->" +
                        "${p.second.trackId}(${"%.1f".format(p.second.bpm)}) [$name] => $ranked" +
                        (portfolio.refusalDetail?.let { " REFUSED $it" } ?: ""))
                    if (noStems) portfolio.winner?.choreography?.technique?.let { recent += it }
                }
            }
        }
    }
}
