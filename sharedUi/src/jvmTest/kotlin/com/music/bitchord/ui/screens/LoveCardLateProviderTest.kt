package com.music.bitchord.ui.screens

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** A card drawn before the QA provider is installed has to hear it arrive. */
class LoveCardLateProviderTest {
    @AfterTest fun reset() { LoveCardMoodSlot.provider = null }

    @Test
    fun installingTheProviderIsSeenByAnEarlierReader() {
        val read = mutableSetOf<Any>()
        val snapshot = Snapshot.takeSnapshot { read += it }
        try { snapshot.enter { LoveCardMoodSlot.forcedMood() } } finally { snapshot.dispose() }
        val changed = mutableSetOf<Any>()
        val handle = Snapshot.registerApplyObserver { states, _ -> changed += states }
        try {
            LoveCardMoodSlot.provider = object : LoveCardMoodProvider {
                override fun forcedMood() = mutableStateOf(TopPickMood.LOVE).value
            }
            Snapshot.sendApplyNotifications()
        } finally {
            handle.dispose()
        }
        assertTrue(changed.any { it in read }, "the reader was never told")
    }
}
