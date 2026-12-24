package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.maestro.SessionPacer
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs

/** Optional moves share the floor's phrase search and only enter the portfolio alongside a floor. */
internal object CraftPlanner {
    private val loops = setOf(CraftMove.PHRASE_LOOP_CARRY, CraftMove.HOOK_BUILD_DROP)

    /** The name playback history stores for a craft loop move (PairPreparer.recordCompletedPlan), or null for any other mix. */
    fun loopMoveName(plan: TransitionPlanV1): String? = plan.choreography?.craft?.move?.takeIf { it in loops }?.name

    fun upgrades(request: PlannerRequest, gap: Double, trace: PlanTrace? = null): List<CraftBlend> {
        val hook = trace?.hookDrop
        hook?.stage = "craft"
        val a = request.outTrack.craft
        if (a == null) {
            hook?.hit("no-craft-out")
            return emptyList()
        }
        val b = request.inTrack.craft
        if (b == null) {
            hook?.hit("no-craft-in")
            return emptyList()
        }
        if (gap > .10) {
            hook?.hit("gap")
            return emptyList()
        }
        if (minOf(a.percussive, b.percussive) < .30f) {
            hook?.hit("percussive")
            return emptyList()
        }
        // Key fit is not an offer-stage label test. Spec Stage 3 grants KEY_MATCH when the
        // Camelot distance is at most 1 OR the overlap roughness R_AB is under 0.30, and
        // disqualifies bold moves only on KEY_CLASH (distance at least 2 AND R_AB at least
        // 0.30; unreliable labels need tritone-level roughness). Roughness exists only over a
        // concrete tease window, so the per-plan mask in TeaseMaskResolver is the exact gate;
        // a label-only pre-filter rejected consonant pairs whose Camelot labels were distant,
        // missing, or under the confidence floor that native margin-scaled confidences rarely
        // reach. The offer therefore carries tempo/percussive evidence only, like
        // PHRASE_LOOP_CARRY below, and generation refuses any placement the mask calls a clash.
        return buildList {
            if (gap <= MarriedTiming.TIGHT_GAP) add(CraftBlend(CraftMove.CROSSING_FILTERS, 4, 4))
            if (a.loops.isEmpty()) {
                hook?.hit("out-loops-empty")
                return@buildList
            }
            // The hook offer as one stepwise evaluation in its original conjunct order (negated
            // comparisons, so a NaN gap/percussive rejects exactly as the original predicate did).
            // No incoming-percussive floor belongs here: the Stage 4 HOOK_BUILD_DROP gates are
            // tempo, KEY_MATCH, the verified DROP, a positive build, the A-side loop and pacing.
            // B-side salience is already enforced per landing anchor (loud, groove-or-voice
            // carried bars), and the pair floor above rejects only non-rhythmic pairings.
            val hookRejection = when {
                !(gap <= MarriedTiming.TIGHT_GAP) -> "tight-gap"
                else -> null
            }
            if (hookRejection == null) {
                hook?.stage = "offered"
                add(CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0))
            } else {
                hook?.hit(hookRejection)
            }
            add(CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4))
        }
    }

    fun hooks(out: TrackAnalysisV3, move: CraftMove, trace: PlanTrace? = null): List<HookLoop> {
        val a = out.craft ?: return emptyList()
        if (move !in loops) return emptyList()
        val drop = move == CraftMove.HOOK_BUILD_DROP
        return a.loops.filter { loop ->
            val end = loop.startBar + loop.bars
            // The guard's own verdict, reused in the predicate below; recorded verbatim for a hook drop.
            val refusal = ForbiddenFxGuard.loopRefusal(loop, a, out, move)
            if (trace != null && drop) {
                if (refusal != null) trace.hookDrop.hit("loop:$refusal")
                if (refusal == null || refusal == "forbidden_loop_low_score" ||
                    refusal == "forbidden_loop_low_hook_salience"
                ) trace.hookDrop.noteLoop(loop)
            }
            // Beat-offset loops (pickup-beat starts) are hook-and-drop only: phrase alignment is
            // replaced by beat alignment, verified against the track's measured beats. Loop-carry
            // keeps the bar-aligned phrase rule untouched.
            loop.bars in 1..2 &&
                if (loop.startBeatInBar == 0) {
                    a.isPhraseStart(loop.startBar) && loop.startMs == a.barStartMs.getOrNull(loop.startBar) &&
                        loop.endMs == (a.barStartMs.getOrNull(end) ?: a.endMs)
                } else {
                    // Beat-offset cuts sit on their beat, moved at most two 20 ms frames plus a
                    // half frame to a vocal valley at the beat itself (detector micro-adjust);
                    // a valley hunted up to half a beat into the bar is refused here as before.
                    drop && out.beatsMs.any {
                        val d = loop.startMs - it
                        abs(d) <= 50L
                    }
                } &&
                loop.endMs > loop.startMs &&
                loop.vocalClosure >= ForbiddenFxGuard.LOOP_MIN_VOCAL_CLOSURE &&
                refusal == null &&
                loop.score >= (if (drop) .75f else .72f) &&
                (!drop || loop.hookSalience >= .5f) &&
                abs(loop.endMs - loop.startMs - 240000.0 * loop.bars / out.bpm) <= 15
        }
    }

    /**
     * Phrase isolation of a loop span: a complete short phrase decays to near-silence at its end
     * and is not sung straight into from the beat before, while a bar cut out of continuous
     * singing stays loud at both edges. Same measure the detector reserves its isolated slot
     * with; used only to prefer such loops for HOOK_BUILD_DROP, never to admit new ones.
     */
    fun loopIsolation(track: TrackAnalysisV3, startMs: Long, endMs: Long): Float {
        val v = track.vocalPresence50fps.toFloatArray()
        if (v.isEmpty() || endMs <= startMs) return 0f
        fun meanMs(a: Long, b: Long): Float {
            val lo = (a / 20).toInt().coerceIn(0, v.size); val hi = (b / 20).toInt().coerceIn(lo, v.size)
            if (hi <= lo) return 0f
            var sum = 0f; for (i in lo until hi) sum += v[i]
            return sum / (hi - lo)
        }
        val end = meanMs(endMs - 150, endMs)
        val beatMs = (endMs - startMs) / 4
        val start150 = meanMs(startMs, startMs + 150)
        var peak = 0f; var prePeak = 0f
        val lo = (startMs / 20).toInt().coerceIn(0, v.size); val hi = (endMs / 20).toInt().coerceIn(lo, v.size)
        for (i in lo until hi) if (v[i] > peak) peak = v[i]
        val plo = ((startMs - beatMs) / 20).toInt().coerceIn(0, v.size)
        for (i in plo until lo) if (v[i] > prePeak) prePeak = v[i]
        fun clamp01(x: Float) = x.coerceIn(0f, 1f)
        // Same entry rule as the detector: a start on a new voice attack (clear valley, then
        // rise) is not held material from the louder syllable before it.
        val entry = if (CraftFeatureExtractor.voiceAttackBoundary(v, startMs, beatMs.toLong())) 1f
            else clamp01(1f - start150 / maxOf(prePeak, .30f))
        return clamp01(1f - end / .35f) * clamp01(peak / .30f) * entry
    }

    fun loopIsolation(track: TrackAnalysisV3, loop: HookLoop): Float =
        loopIsolation(track, loop.startMs, loop.endMs)

    fun landing(track: TrackAnalysisV3, anchor: CraftAnchors.Anchor, move: CraftMove,
        trace: PlanTrace? = null): Boolean {
        if (move == CraftMove.MARRIED) return true
        val b = track.craft
        if (b == null) {
            if (move == CraftMove.HOOK_BUILD_DROP) trace?.hookDrop?.hit("landing-missing")
            return false
        }
        val i = anchor.bar
        val payoff = b.payoffs.firstOrNull { it.bar == i }
        return when (move) {
            CraftMove.HOOK_BUILD_DROP -> {
                // The detector's DROP label is the verified-drop verdict: it already requires the
                // sustained sub-bass return and bass continuity, at the composite threshold for a
                // built drop or at the section-hinted floor for one that cuts in. Re-gating the
                // composite score here refused every hinted drop by construction, and a .5 tension
                // floor contradicted the spec's positive-build requirement for this move. What stays
                // is the spec's own pair: the sub-bass return (5.6 dB = the detector's sub-term
                // floor) and a build that actually rises. Negated comparisons keep NaN rejecting.
                val rejection = when {
                    payoff == null -> "landing-missing"
                    payoff?.kind != PayoffKind.DROP -> "landing-kind"
                    !((payoff?.subRiseDb ?: 0f) >= 5.6f) -> "landing-subrise"
                    !((payoff?.buildTension ?: 0f) > 0f) -> "landing-tension"
                    else -> null
                }
                if (trace != null) {
                    payoff?.takeIf { it.kind == PayoffKind.DROP }?.let { trace.hookDrop.noteDrop(it.score) }
                    if (rejection != null) trace.hookDrop.hit(rejection)
                }
                rejection == null
            }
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
