package com.music.bitchord.djmix.core.planner.maestro

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.AcousticMixVerifier
import com.music.bitchord.djmix.core.planner.PlannerRequest

/**
 * Session pacing per [DjLevel]: how many recent transitions keep a trick or recipe on cooldown,
 * and how close a fresh candidate must fit before variety replaces a repeated one.
 *
 * The repo's calm tier is named [DjLevel.SUBTLE] (the CHILL policy below): a wider cooldown window
 * and tolerance keep low-energy mixes from repeating the same gestures too quickly.
 */
internal object SessionPacer {
    data class Policy(
        val trickCooldown: Int,
        val recipeWindow: Int,
        val scoreTolerance: Double,
    )

    private val CHILL = Policy(trickCooldown = 5, recipeWindow = 4, scoreTolerance = .08)
    private val CLUB = Policy(trickCooldown = 4, recipeWindow = 3, scoreTolerance = .06)
    private val FESTIVAL = Policy(trickCooldown = 3, recipeWindow = 3, scoreTolerance = .06)

    fun policyFor(level: DjLevel): Policy = when (level) {
        DjLevel.SUBTLE -> CHILL
        DjLevel.CLUB -> CLUB
        DjLevel.FESTIVAL -> FESTIVAL
    }

    fun policyForEnergy(mixEnergy: Int): Policy = policyFor(legacyLevelForEnergy(mixEnergy))

    /** Completed recipe IDs still inside the level's recipe window, normalized as stored on plans. */
    fun recentRecipes(request: PlannerRequest): Set<String> {
        val window = policyForEnergy(request.mixEnergy).recipeWindow
        if (window <= 0) return emptySet()
        return request.recentRecipeIds.ifEmpty {
            request.recentTechniques.map { it.trueDjRecipeId }
        }.mapNotNull { it.trim().uppercase().takeIf(String::isNotEmpty) }.takeLast(window).toSet()
    }

    /** Signature moves still on trick cooldown, bounded by the level's trick window. */
    fun recentTricks(request: PlannerRequest): Set<DjTechnique> =
        AcousticMixVerifier.recentSignatures(request, policyForEnergy(request.mixEnergy).trickCooldown)
}
