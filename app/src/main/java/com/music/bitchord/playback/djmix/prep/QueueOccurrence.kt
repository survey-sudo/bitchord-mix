package com.music.bitchord.playback.djmix.prep

import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import java.util.WeakHashMap

/** Slot UIDs survive analysis updates; the visit counter distinguishes repeat-all visits. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object QueueOccurrence {
    private val visits = WeakHashMap<Player, Long>()

    @Synchronized fun advanced(player: Player) {
        visits[player] = (visits[player] ?: 0L) + 1L
    }

    @Synchronized fun token(player: Player): String {
        val timeline = player.currentTimeline
        fun slot(index: Int): String = if (index in 0 until timeline.windowCount)
            "$index:${timeline.getWindow(index, Timeline.Window()).uid}" else "$index"
        return "${System.identityHashCode(player)}:${visits[player] ?: 0L}:${slot(player.currentMediaItemIndex)}>${slot(player.nextMediaItemIndex)}"
    }
}
