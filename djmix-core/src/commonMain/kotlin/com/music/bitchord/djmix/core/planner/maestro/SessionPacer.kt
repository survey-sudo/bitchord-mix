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
    fun recentTricks(request: PlannerRequest): Set<DjTechnique> {
        val base = AcousticMixVerifier.recentSignatures(request, policyForEnergy(request.mixEnergy).trickCooldown)
        return if (echoRecentlyPlayed(request)) base + DjTechnique.DUB_ECHO_FREEZE else base
    }

    /**
     * True when a double drop played within the level's trick window, counted in completed mixes. [recentTricks]
     * counts tricks and skips every everyday blend, so in a set of blends one double drop stayed "recent" until it
     * fell off the 12-entry history and held back a later, verified one the whole time.
     */
    fun doubleDropRecently(request: PlannerRequest): Boolean {
        val window = policyForEnergy(request.mixEnergy).trickCooldown
        return if (request.recentTechniques.isNotEmpty()) {
            request.recentTechniques.takeLast(window).any { it.signatureMove == DjTechnique.DOUBLE_DROP }
        } else {
            request.recentRecipeIds.takeLast(window).any { it.trim().uppercase() == DjTechnique.DOUBLE_DROP.trueDjRecipeId }
        }
    }

    /** S4 echo-out and DUB_ECHO_FREEZE are bold moves: paced like showpiece gestures, never back-to-back. */
    private val BOLD_TECHNIQUES: Set<DjTechnique> = setOf(DjTechnique.DUB_ECHO_FREEZE)
    private val BOLD_RECIPE_IDS: Set<String> = setOf("S4", "C2", DjTechnique.DUB_ECHO_FREEZE.name)

    fun isBold(technique: DjTechnique?): Boolean = technique?.signatureMove in BOLD_TECHNIQUES
    fun isBold(recipeId: String?): Boolean = recipeId?.trim()?.uppercase() in BOLD_RECIPE_IDS

    /** True when the most recent transition was an S4 / dub echo-out. */
    fun lastTransitionWasEcho(request: PlannerRequest): Boolean {
        request.recentTechniques.lastOrNull()?.let { return isBold(it) }
        return isBold(request.recentRecipeIds.lastOrNull())
    }

    /** True when any echo recipe sits inside the level's recent-recipe window. */
    private fun echoRecentlyPlayed(request: PlannerRequest): Boolean {
        val window = policyForEnergy(request.mixEnergy).recipeWindow.coerceAtLeast(1)
        return request.recentRecipeIds.takeLast(window).any { isBold(it) } ||
            request.recentTechniques.lastOrNull()?.let { isBold(it) } == true
    }

    /** True when a bold echo-out must wait: it cannot land on consecutive transitions or inside its cooldown. */
    fun boldOnCooldown(request: PlannerRequest, technique: DjTechnique): Boolean {
        if (!isBold(technique)) return false
        return lastTransitionWasEcho(request) || echoRecentlyPlayed(request) || technique in recentTricks(request)
    }
}
