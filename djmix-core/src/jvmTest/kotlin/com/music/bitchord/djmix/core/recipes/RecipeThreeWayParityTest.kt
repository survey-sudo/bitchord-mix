package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Verifies 3-way semantic parity across BundledRecipesJson, djmix-core resources, and app assets. */
class RecipeThreeWayParityTest {

    @Test
    fun bundledJsonCoreResourcesAndAppAssetsAreSemanticallyIdentical() {
        val root = findRepoRoot()
        val coreDir = root.resolve("djmix-core/src/commonMain/resources/recipes")
        val appDir = root.resolve("app/src/main/assets/recipes")
        assertTrue(Files.isDirectory(coreDir), "Missing $coreDir")
        assertTrue(Files.isDirectory(appDir), "Missing $appDir")

        val expectedIds = BundledRecipesJson.orderedIds.toSet()
        val coreFiles = listRecipeIds(coreDir)
        val appFiles = listRecipeIds(appDir)
        assertEquals(expectedIds, coreFiles, "djmix-core recipe files mismatch BundledRecipesJson")
        assertEquals(expectedIds, appFiles, "app asset recipe files mismatch BundledRecipesJson")

        for (id in BundledRecipesJson.orderedIds) {
            val bundledOutcome = RecipeRegistry.parseJson(BundledRecipesJson.byId.getValue(id))
            val bundledRecipe = assertIs<MixOutcome.Ok<RecipeV2>>(bundledOutcome, "Bundled $id").value

            val coreOutcome = RecipeRegistry.parseJson(Files.readString(coreDir.resolve("$id.json")))
            val coreRecipe = assertIs<MixOutcome.Ok<RecipeV2>>(coreOutcome, "Core resource $id").value

            val appOutcome = RecipeRegistry.parseJson(Files.readString(appDir.resolve("$id.json")))
            val appRecipe = assertIs<MixOutcome.Ok<RecipeV2>>(appOutcome, "App asset $id").value

            assertEquals(bundledRecipe, coreRecipe, "$id: BundledRecipesJson vs djmix-core resource mismatch")
            assertEquals(bundledRecipe, appRecipe, "$id: BundledRecipesJson vs app asset mismatch")

            val catalogEntry = BuiltInRecipeCatalog.byId(id)
            assertEquals(bundledRecipe.enabled, catalogEntry?.enabled, "$id catalog enabled mismatch")
            assertEquals(bundledRecipe.name, catalogEntry?.displayName, "$id catalog name mismatch")
            assertEquals(bundledRecipe.description, catalogEntry?.description, "$id catalog description mismatch")
            assertEquals(RecipeLinter.directFxTags(bundledRecipe), catalogEntry?.fxTags, "$id catalog fxTags mismatch")
        }
    }

    private fun listRecipeIds(dir: Path): Set<String> =
        Files.list(dir).use { stream ->
            stream.filter { it.toString().endsWith(".json") }
                .map { it.fileName.toString().removeSuffix(".json") }
                .toList()
                .toSet()
        }

    private fun findRepoRoot(): Path {
        var cur: Path? = Paths.get("").toAbsolutePath()
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("djmix-core/src/commonMain/resources/recipes")) &&
                Files.isDirectory(cur.resolve("app/src/main/assets/recipes"))
            ) {
                return cur
            }
            cur = cur.parent
        }
        error("Could not locate repository root from ${Paths.get("").toAbsolutePath()}")
    }
}
