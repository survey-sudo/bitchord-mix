package com.music.bitchord.ui.djmix

import com.music.bitchord.playback.djmix.store.TransitionRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class MixHistoryMoveNameTest {
    private fun name(planId: String, recipe: String) = mixHistoryMoveName(
        TransitionRecord(1, "a", "b", planId, recipe, "CLUB", "ENGINE", "{}", "COMPLETED", 0, 0),
    )

    @Test fun aHookIsNotCalledABassSwap() {
        assertEquals("Hook Build & Drop", name("plan-7-S2-hook_build_drop-193567-23260-23224", "S2"))
        assertEquals("Crossing Filters", name("plan-5-S2-crossing_filters-158315-46514-20000", "S2"))
    }

    @Test fun otherMovesKeepTheirNames() {
        assertEquals("Bass Swap", name("plan-5-S2-LR4_BASS_SWAP-195503-15513-7742", "S2"))
        assertEquals("Bass Swap", name("plan-5-S2-married-195503-15513-7742", "S2"))
        assertEquals("Double Drop", name("plan-5-F8-DOUBLE_DROP-128614-26844-37121", "F8"))
    }

    @Test fun aFallbackIsNotCreditedWithThePlannedHook() {
        assertEquals("FALLBACK_FADE", name("plan-7-S2-hook_build_drop-193567-23260-23224", "FALLBACK_FADE"))
    }
}
