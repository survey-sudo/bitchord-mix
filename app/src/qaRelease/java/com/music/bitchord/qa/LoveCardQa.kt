package com.music.bitchord.qa

import androidx.compose.runtime.mutableStateOf
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.ui.screens.LoveCardMoodProvider

/**
 * QA-only forced-Love fixture for the M6 heart A/B/A gate (HEART-ABA-GATE.md,
 * LOVE-CARD-QA.md). Lives exclusively in the app's qaRelease source set:
 * neither this class nor the LOVE_CARD/LOVE_CARD_RESTORE actions ship in
 * prodRelease or devDebug (verified by dex/manifest scans and
 * tools/devctl/check_release.py). The only reach into production code is the
 * null-default LoveCardMoodSlot in sharedUi, which passes the pick's own mood
 * through until this provider installs itself.
 *
 * Display-only by construction: forcing Love changes what the already-built
 * MOOD card shows (and what a tap on it queues). It never touches the hourly
 * mood roll, the stored Top Picks row, learned affinity, recent-picks memory
 * or listening history — TopPicks.build does not consult the slot, and
 * nothing here persists: the state is one in-memory snapshot value, gone
 * with the process.
 *
 * The forced mood is snapshot state, so the MOOD card's composition reads it
 * and recomposes in place when the receiver forces or restores — no
 * navigation, restart or hour rollover needed. All accesses are additionally
 * guarded by [lock] (receiver thread vs composition/STATUS readers), so a
 * force/restore pair cannot leave a stale forced mood behind.
 */
object LoveCardQa : LoveCardMoodProvider {
    private val lock = Any()
    private var forced = mutableStateOf<TopPickMood?>(null)

    /** Show the ordinary Love card: the MOOD card renders as LOVE from now on. */
    fun forceLove() {
        synchronized(lock) { forced.value = TopPickMood.LOVE }
    }

    /** Back to the pick's own mood, exactly as built for the hour. */
    fun restore() {
        synchronized(lock) { forced.value = null }
    }

    override fun forcedMood(): TopPickMood? = synchronized(lock) { forced.value }

    fun isForced(): Boolean = forcedMood() != null
}
