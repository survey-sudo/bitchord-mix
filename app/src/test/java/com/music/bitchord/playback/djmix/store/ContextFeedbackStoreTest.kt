package com.music.bitchord.playback.djmix.store

import android.app.Application
import com.music.bitchord.djmix.core.learning.ContextFeedback
import com.music.bitchord.djmix.core.learning.ContextOutcome
import com.music.bitchord.djmix.core.learning.ContextProfile
import com.music.bitchord.djmix.core.learning.FeedbackOrigin
import com.music.bitchord.djmix.core.learning.TransitionContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** The learning rows stay small in memory, and the frozen plans stay whole on disk. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ContextFeedbackStoreTest {
    private lateinit var db: DjmixDatabase
    private lateinit var store: ContextFeedbackStore
    private lateinit var profile: ContextProfile
    private val now = System.currentTimeMillis() + 60_000L

    @Before fun setUp() {
        db = DjmixDatabase(RuntimeEnvironment.getApplication())
        store = ContextFeedbackStore(db)
        profile = store.profile()
    }

    @After fun tearDown() = db.close()

    private fun row(n: Int) = ContextFeedback(
        profileId = profile.profileId, resetEpoch = profile.resetEpoch, transitionKey = "row-$n", sessionId = "session",
        origin = FeedbackOrigin.PRODUCTION, createdAtMs = profile.activatedAtMs, pairKey = "a->b", planId = "plan-$n",
        generation = n.toLong(), playerEpoch = 1, recipeId = "S1", outFingerprint = null, inFingerprint = null, energy = 50,
        route = "test", context = TransitionContext(), frozenPlanJson = "plan $n " + "x".repeat(75_000),
        frozenScriptJson = "script $n", mixFeatures = List(6) { n / 10.0 },
    )

    private fun stored(key: String): ContextFeedback = db.readableDatabase.rawQuery(
        "SELECT payload FROM context_feedback WHERE transition_key=?", arrayOf(key),
    ).use { it.moveToFirst(); Json.decodeFromString(ContextFeedback.serializer(), it.getString(0)) }

    private fun light(row: ContextFeedback) = row.copy(frozenPlanJson = "", frozenScriptJson = null)

    @Test fun learningGetsEveryRowWithoutItsPlan() {
        val written = (1..60).map(::row).onEach { assertTrue(store.put(it)) }
        for (reader in listOf(store, ContextFeedbackStore(db))) {
            assertEquals(written.map(::light).toSet(), reader.rows(profile, now).toSet())
        }
    }

    @Test fun anOutcomeAddedToASmallRowKeepsThePlanOnDisk() {
        store.put(row(1))
        val later = ContextFeedbackStore(db)
        val read = later.rows(profile, now).single()
        assertTrue(later.put(read.copy(outcome = ContextOutcome(explicit = 1))))
        assertEquals(1, later.rows(profile, now).single().outcome.explicit)
        assertEquals(row(1).copy(outcome = ContextOutcome(explicit = 1)), stored("row-1"))
    }

    @Test fun aResetForgetsTheRows() {
        store.put(row(1))
        assertEquals(1, store.rows(profile, now).size)
        assertTrue(DjmixAnalysisStore(db).resetPreferences())
        val fresh = store.profile()
        assertEquals(profile.resetEpoch + 1, fresh.resetEpoch)
        assertTrue(store.rows(fresh, now).isEmpty())
    }
}
