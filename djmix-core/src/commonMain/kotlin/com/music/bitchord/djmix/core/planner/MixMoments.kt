package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.abs

/**
 * The places worth mixing between, best first, chosen before any move: where a part of A ends, and where a part of B
 * begins. Every one is a bar line of the song itself.
 */
internal class MixMoments private constructor(private val out: List<Long>, private val incoming: List<Long>,
    private val begins: Set<Long>) {
    val pairs: List<Pair<Long, Long>> get() = out.flatMap { a -> incoming.map { a to it } }
    fun leaves(at: Long) = out.any { abs(it - at) <= SAME_MS }
    fun lands(at: Long) = incoming.any { abs(it - at) <= SAME_MS }

    /** Whether any part of B begins where [plan] hands over, on the short list or not. */
    fun landsOnPart(plan: TransitionPlanV1): Boolean {
        val at = with(MaestroJointRanker) { plan.incomingStrikeMs() }
        return begins.any { abs(it - at) <= SAME_MS }
    }

    companion object {
        private const val SAME_MS = 60L
        private const val EXITS = 8
        private const val LANDINGS = 5
        private const val FLOOR_SHARE = .62
        private val PEAKS = setOf(SectionType.CHORUS, SectionType.DROP, SectionType.HOOK)

        fun of(request: PlannerRequest, out: TrackAnalysisV3, incoming: TrackAnalysisV3, outEnd: Long,
            cueFloor: Long, cueCeiling: Long, fallsAway: (Long) -> Boolean): MixMoments? {
            val bar = TrackSignalOps.barDurationMs(out)
            val inBar = TrackSignalOps.barDurationMs(incoming)
            val floor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
                request.outDecodeRangeMs?.startMs ?: 0, request.outSteadyMs?.startMs ?: 0,
                (TrackSignalOps.safeOutEndMs(out) * FLOOR_SHARE).toLong()) + 4 * bar
            val exits = (boundaries(out) + halves(out, bar)).filterKeys { it in floor..(outEnd - bar) }
                .entries.sortedWith(compareByDescending<Map.Entry<Long, Double>> { it.value }.thenBy { it.key })
                .map { it.key }.take(EXITS)
            // B's first chorus or drop is the deepest landing: past it, the song's own hook would never be heard.
            val peak = incoming.structure.sections.firstOrNull { it.type in PEAKS && it.startMs >= cueFloor + 2 * inBar }?.startMs
            val last = minOf(cueCeiling + 16 * inBar, peak ?: Long.MAX_VALUE)
            val starts = boundaries(incoming).filterKeys { it in (cueFloor + 2 * inBar)..last && !fallsAway(it) }
                .entries.sortedWith(compareByDescending<Map.Entry<Long, Double>> { it.value }.thenBy { it.key })
                .map { it.key }.take(LANDINGS)
            return if (exits.isEmpty() || starts.isEmpty()) null else MixMoments(exits, starts, boundaries(incoming).keys + TrackSignalOps.musicalArrivals(incoming))
        }

        /** Section and phrase changes on a bar line, by how sure the analysis is of them. */
        private fun boundaries(track: TrackAnalysisV3): Map<Long, Double> {
            val marks = HashMap<Long, Double>()
            fun mark(at: Long, weight: Double) {
                if (track.downbeatsMs.binarySearch(at) >= 0) marks[at] = maxOf(marks[at] ?: 0.0, weight)
            }
            for (s in track.structure.sections.drop(1)) if (s.type != SectionType.SILENCE)
                mark(s.startMs, 1.0 + (TrackSignalOps.boundaryConfidence(track, s.startMs) ?: .5f))
            for (d in track.structure.drops) mark(d.timeMs, 1.0 + d.strength * .5)
            for (p in track.structure.phrases) if (p.confidence >= .4f) mark(p.timeMs, p.confidence.toDouble())
            return marks
        }

        /** A long section also turns over every eight bars. */
        private fun halves(track: TrackAnalysisV3, bar: Long): Map<Long, Double> = buildMap {
            for (s in track.structure.sections) {
                val first = track.downbeatsMs.binarySearch(s.startMs)
                if (first < 0) continue
                for (i in first + 8 until track.downbeatsMs.size step 8) {
                    val at = track.downbeatsMs[i]
                    if (at > s.endMs - 2 * bar) break
                    put(at, .5)
                }
            }
        }.filterKeys { at -> boundaries(track).keys.none { abs(it - at) < 2 * bar } }
    }
}
