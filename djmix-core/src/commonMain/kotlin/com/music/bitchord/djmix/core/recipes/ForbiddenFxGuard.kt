package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108FilterMode
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.RecipeCatalogEntry

/**
 * BitChord 1.10-mix+1: the brake / vinyl-stop (tape stop) / spinback / slam family is
 * banned for the whole product. It is refused at selection, at frozen recipe compilation
 * and at script materialization, so no canonical, legacy, preview, no-stem or fallback
 * route can execute it and no route may silently replace it with another effect.
 *
 * Pure and dependency-free: `:shared` legacy choreography consumes the same identifiers,
 * so a single list decides both the recipe catalog and the effect-producing script fields.
 */
object ForbiddenFxGuard {

    /** Recipes whose whole identity is the banned family (`F2` brake slam, `F7`/`F9` spinback). */
    val bannedRecipeIds: Set<String> = setOf("F2", "F7", "F9")

    /** Effect identifiers that produce the banned behaviour, including the tape-stop alias. */
    val bannedTypes: Set<RecipeFxType> =
        setOf(RecipeFxType.BRAKE, RecipeFxType.TAPE_STOP, RecipeFxType.SPINBACK)

    /** Capability bits that exist only to run the banned family. */
    val bannedCapabilities: Set<FxCapability> = setOf(FxCapability.BRAKE, FxCapability.SPINBACK)

    /** Envelope lane whose only purpose is brake/spinback progress. */
    val bannedEnvelopeKinds: Set<EnvelopeKind> = setOf(EnvelopeKind.BRAKE)

    /** Lower-case names used by legacy/preview surfaces (`activeFxNames`, logs, JSON keys). */
    val bannedNames: Set<String> =
        setOf("brake", "tapestop", "tape_stop", "tape-stop", "vinylstop", "vinyl_stop", "vinylvstop", "spinback")

    /** True when [recipeId] names a banned recipe. */
    fun banned(recipeId: String?): Boolean =
        recipeId != null && recipeId.trim().uppercase() in bannedRecipeIds

    /** Non-null truthful detail when [recipeId] must not be selected or materialized. */
    fun recipeRefusal(recipeId: String?): String? =
        if (banned(recipeId)) "forbidden_effect_family:brake_spinback:$recipeId" else null

    @Suppress("UNUSED_PARAMETER")
    fun modeRefusal(level: DjLevel, recipeId: String?, move: DjTechnique?): String? = transitionRefusal(recipeId, move)

    fun transitionRefusal(recipeId: String?, move: DjTechnique?): String? {
        recipeRefusal(recipeId)?.let { return it }
        val id = recipeId?.trim()?.uppercase()
        return when {
            id == "S4" -> "forbidden_hard_echo_out:$id"
            id == "S5" || move == DjTechnique.BREATH_CROSSFADE || move == DjTechnique.CLEAN_PHRASE_HANDOVER ->
                "forbidden_plain_fade:$id"
            else -> null
        }
    }

    /** First banned [RecipeFxType] in [types], if any. */
    fun bannedType(types: Iterable<RecipeFxType>): RecipeFxType? = types.firstOrNull { it in bannedTypes }

    /** Refuses a planner catalog entry by id or advertised effect tags. */
    fun refusal(entry: RecipeCatalogEntry): String? {
        recipeRefusal(entry.id)?.let { return it }
        bannedType(entry.fxTags)?.let { return "forbidden_effect_family:${it.name.lowercase()}:${entry.id}" }
        return null
    }

    /** Refuses a recipe whose id, steps, no-stem steps or FX fallback alias reach the banned family. */
    fun refusal(recipe: RecipeV2): String? {
        recipeRefusal(recipe.id)?.let { return it }
        val steps = recipe.steps + recipe.noStemSteps
        for (step in steps) {
            if (step !is RecipeStepV2.ConfigureFx) continue
            val direct = bannedType(listOfNotNull(step.fx, step.fallbackFx))
            if (direct != null) return "forbidden_effect_family:${direct.name.lowercase()}:${recipe.id}"
            if (step.requiredCap in bannedCapabilities) {
                return "forbidden_effect_capability:${step.requiredCap}:${recipe.id}"
            }
        }
        val capability = recipe.requirements.requiredCapabilities.firstOrNull { it in bannedCapabilities }
        if (capability != null) return "forbidden_effect_capability:$capability:${recipe.id}"
        return null
    }

    /** Refuses enabled brake / tape-stop / spinback processors in [fx]. */
    fun refusal(fx: ScriptFxParams): String? {
        if (fx.brake?.enabled == true) return "forbidden_effect_family:brake"
        if (fx.tapeStop?.enabled == true) return "forbidden_effect_family:tape_stop"
        if (fx.spinback?.enabled == true) return "forbidden_effect_family:spinback"
        return null
    }

    /** Refuses a materialized script carrying the banned family in processors or automation lanes. */
    fun refusal(script: TransitionScriptV1): String? {
        recipeRefusal(script.recipeId)?.let { return it }
        refusal(script.fxParams)?.let { return it }
        if (script.renderGeometry != null || script.djLevel != null) {
            transitionRefusal(script.recipeId, script.archetypeTechnique)?.let { return it }
            val rack = script.vc108Rack
            val fx = script.fxParams
            if (fx.sweep?.enabled == true || fx.incomingSweep?.enabled == true || fx.isolate ||
                script.envelopes.any { lane ->
                    val mode = if (lane.deck == DeckTarget.OUT) rack?.outgoing?.filterMode else rack?.incoming?.filterMode
                    when (lane.kind) {
                        EnvelopeKind.LOW_DB, EnvelopeKind.FILTER_KNOB -> true
                        EnvelopeKind.HIGH_PASS_HZ -> mode != Vc108FilterMode.HPF
                        EnvelopeKind.LOW_PASS_HZ -> mode != Vc108FilterMode.LPF24
                        else -> false
                    }
                }
            ) return "forbidden_legacy_filter"
            if (script.archetypeTechnique != null && rack?.unified != true) return "forbidden_unguarded_rack"
            if (rack?.unified == true && script.archetypeTechnique != null) {
                val bands = Vc109LaneKind.entries.filter { it.nativeId in 20..23 }.toSet()
                val deckHasDsp = mapOf(
                    DeckTarget.OUT to script.envelopes.any {
                        it.deck == DeckTarget.OUT && it.kind != EnvelopeKind.GAIN && it.values.distinct().size > 1
                    },
                    DeckTarget.IN to script.envelopes.any {
                        it.deck == DeckTarget.IN && it.kind != EnvelopeKind.GAIN && it.values.distinct().size > 1
                    },
                )
                if (listOf(DeckTarget.OUT to rack.outgoing, DeckTarget.IN to rack.incoming).any { (target, deck) ->
                        !deck.lanes.map { it.kind }.containsAll(bands) ||
                            (deck.lanes.count { it.kind in bands && it.values.distinct().size > 1 } < 2 &&
                                deck.lanes.none { it.kind !in bands && it.values.distinct().size > 1 } &&
                                deckHasDsp[target] != true)
                    }) return "forbidden_flat_rack"
            }
        }
        script.envelopes.firstOrNull { it.kind in bannedEnvelopeKinds }?.let {
            return "forbidden_effect_lane:brake:${it.deck}"
        }
        return null
    }
}
