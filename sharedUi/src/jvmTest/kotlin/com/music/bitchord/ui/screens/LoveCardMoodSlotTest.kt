package com.music.bitchord.ui.screens

import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.TopPickMood
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [LoveCardMoodSlot] forces nothing with no provider (every production
 *  build), so [TopPick.shownMood] is the pick's own mood; an installed
 *  provider is consulted and can be removed again. The QA fixture itself is
 *  tested in :app:testQaReleaseUnitTest. */
class LoveCardMoodSlotTest {

    @AfterTest fun reset() {
        LoveCardMoodSlot.provider = null
    }

    private fun moodPick(mood: TopPickMood?) = TopPick(kind = TopPickKind.MOOD, mood = mood)

    @Test fun noProviderForcesNothing() {
        assertNull(LoveCardMoodSlot.forcedMood())
        assertEquals(TopPickMood.RELAX, moodPick(TopPickMood.RELAX).shownMood())
        assertEquals(TopPickMood.FEEL_GOOD, moodPick(null).shownMood())
    }

    @Test fun installedProviderIsConsultedThenRemovable() {
        LoveCardMoodSlot.provider = object : LoveCardMoodProvider {
            override fun forcedMood(): TopPickMood? = TopPickMood.LOVE
        }
        assertEquals(TopPickMood.LOVE, LoveCardMoodSlot.forcedMood())
        assertEquals(TopPickMood.LOVE, moodPick(TopPickMood.RELAX).shownMood())
        LoveCardMoodSlot.provider = null
        assertNull(LoveCardMoodSlot.forcedMood())
        assertEquals(TopPickMood.RELAX, moodPick(TopPickMood.RELAX).shownMood())
    }
}
