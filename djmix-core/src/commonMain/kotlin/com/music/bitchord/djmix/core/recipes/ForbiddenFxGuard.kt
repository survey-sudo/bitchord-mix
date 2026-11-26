package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.FxCapability
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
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
        refusal(script.fxParams)?.let { return it }
        script.envelopes.firstOrNull { it.kind in bannedEnvelopeKinds }?.let {
            return "forbidden_effect_lane:brake:${it.deck}"
        }
        return null
    }
}
