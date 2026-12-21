package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.maestro.SessionPacer
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs

/** Optional moves share the floor's phrase search and only enter the portfolio alongside a floor. */
internal object CraftPlanner {
    private val loops = setOf(CraftMove.PHRASE_LOOP_CARRY, CraftMove.HOOK_BUILD_DROP)

    fun upgrades(request: PlannerRequest, gap: Double): List<CraftBlend> {
        val a = request.outTrack.craft ?: return emptyList()
        val b = request.inTrack.craft ?: return emptyList()
        if (gap > .10 || minOf(a.percussive, b.percussive) < .30f) return emptyList()
        val keys = LayeringHarmony.forPair(request)
        val compatible = keys != null && keys.outgoing.isCompatible(keys.incoming)
        return buildList {
            if (compatible && gap <= MarriedTiming.TIGHT_GAP) add(CraftBlend(CraftMove.CROSSING_FILTERS, 4, 4))
            if (a.loops.isEmpty()) return@buildList
            if (compatible && gap <= MarriedTiming.TIGHT_GAP && b.percussive >= .45f)
                add(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0))
            add(CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4))
        }
    }

    fun hooks(out: TrackAnalysisV3, move: CraftMove): List<HookLoop> {
        val a = out.craft ?: return emptyList()
        if (move !in loops) return emptyList()
        val drop = move == CraftMove.HOOK_BUILD_DROP
        return a.loops.filter { loop ->
            val end = loop.startBar + loop.bars
            loop.bars in 1..2 && a.isPhraseStart(loop.startBar) && loop.startMs == a.barStartMs.getOrNull(loop.startBar) &&
                loop.endMs == (a.barStartMs.getOrNull(end) ?: a.endMs) && loop.endMs > loop.startMs &&
                loop.vocalClosure >= ForbiddenFxGuard.LOOP_MIN_VOCAL_CLOSURE &&
                ForbiddenFxGuard.loopRefusal(loop, a, out, move) == null &&
                loop.score >= (if (drop) .75f else .72f) &&
                (!drop || loop.hookSalience >= .5f) &&
                abs(loop.endMs - loop.startMs - 240000.0 * loop.bars / out.bpm) <= 15
        }
    }

    fun landing(track: TrackAnalysisV3, anchor: CraftAnchors.Anchor, move: CraftMove): Boolean {
        if (move == CraftMove.MARRIED) return true
        val b = track.craft ?: return false
        val i = anchor.bar
        val payoff = b.payoffs.firstOrNull { it.bar == i }
        return when (move) {
            CraftMove.HOOK_BUILD_DROP -> payoff?.kind == PayoffKind.DROP && payoff.score >= ForbiddenFxGuard.REAL_DROP_MIN_SCORE &&
                payoff.buildTension >= .5f && payoff.subRiseDb >= 5.6f
            CraftMove.PHRASE_LOOP_CARRY -> (i - 8 until i).all { (b.vocal.getOrNull(it) ?: 1f) < .45f } &&
                (payoff?.kind == PayoffKind.CHORUS_PAYOFF || track.structure.sections.any {
                    it.type in setOf(SectionType.PRE_CHORUS, SectionType.CHORUS) && abs(it.startMs - anchor.startMs) <= 100
                })
            CraftMove.CROSSING_FILTERS -> {
                val levels = (i - 4 until i + 4).mapNotNull { b.rmsDb.getOrNull(it) }
                levels.size == 8 && levels.max() - levels.min() <= 3f
            }
            else -> false
        }
    }

    fun spaced(request: PlannerRequest): Boolean {
        val window = when (legacyLevelForEnergy(request.mixEnergy)) {
            DjLevel.SUBTLE -> return false
            DjLevel.CLUB -> 3
            DjLevel.FESTIVAL -> 1
        }
        return request.transitionsSinceLastAbrupt >= window &&
            !SessionPacer.lastTransitionWasEcho(request) &&
            request.recentRecipeIds.takeLast(window).none { id -> loops.any { it.name == id } }
    }
}
