package com.music.bitchord.playback

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.data.listentogether.PartyTrack
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song

/**
 * The tier of the queue row at [index]. The functions below take this as a
 * parameter so unit tests can supply tiers directly — on the JVM the metadata
 * bundle a MediaItem carries its tier in is a stub that stores nothing.
 */
private fun Player.queueTierAt(index: Int): QueueTier = getMediaItemAt(index).queueTier

/**
 * Headless orchestrator for two-tier Spotify-style queue operations.
 *
 * Owns timeline construction, tier assignment, deterministic queue identity assignment,
 * and user-queue pruning invariants. The list rules themselves live in [QueueTimeline],
 * which the desktop runs too, so both build the same queue from the same tap; this
 * applies them to a [Player].
 */
object QueueCoordinator {

    /** @see QueueTimeline.asQueueEntry */
    fun Song.asQueueEntry(tier: QueueTier): Song = with(QueueTimeline) { asQueueEntry(tier) }

    /** @see QueueTimeline.buildContextQueue */
    fun buildContextQueue(
        currentTimeline: List<Song>,
        currentIndex: Int,
        newContextSongs: List<Song>,
        selectedIndex: Int,
        contextSource: QueueSource,
    ): ContextQueueResult = QueueTimeline.buildContextQueue(
        currentTimeline, currentIndex, newContextSongs, selectedIndex, contextSource,
    )

    /** @see QueueTimeline.buildOneOffQueue */
    fun buildOneOffQueue(
        currentTimeline: List<Song>,
        currentIndex: Int,
        tappedSong: Song,
        source: QueueSource,
    ): List<Song> = QueueTimeline.buildOneOffQueue(currentTimeline, currentIndex, tappedSong, source)

    /** @see QueueTimeline.buildPartyPlaybackQueue */
    fun buildPartyPlaybackQueue(
        tappedSong: Song,
        source: QueueSource,
        upcomingPartyTracks: List<PartyTrack>,
    ): List<Song> = QueueTimeline.buildPartyPlaybackQueue(
        tappedSong,
        source,
        upcomingPartyTracks.map { it.toSong() },
    )

    // Match by ids + occurrence, never reference: settle or a session wrapper can rebuild MediaItems.
    private fun queueEntryCandidates(player: Player, mediaId: String?, entryId: String?): List<Int> =
        (0 until player.mediaItemCount).filter { index ->
            val candidate = player.getMediaItemAt(index)
            candidate.mediaId == mediaId && candidate.queueEntryId == entryId
        }

    // Undo any car-art square shown by a session timeline before writing the item back to the deck.
    private fun MediaItem.withOriginalArtwork(): MediaItem {
        val artwork = mediaMetadata.artworkUri ?: return this
        val original = CarArtwork.original(artwork.toString())
        return if (original == artwork.toString()) this
            else buildUpon().setMediaMetadata(
                mediaMetadata.buildUpon().setArtworkUri(Uri.parse(original)).build(),
            ).build()
    }

    private fun originalQueueEntryIndex(candidates: List<Int>, requestedIndex: Int, entryId: String?): Int? =
        if (entryId != null) {
            candidates.singleOrNull() ?: candidates.firstOrNull { it == requestedIndex }
        } else candidates.firstOrNull { it == requestedIndex }

    internal suspend fun moveQueueEntryToUser(
        beforePlayer: () -> Player?,
        activePlayer: () -> Player?,
        requestedIndex: Int,
        entryId: String?,
        mediaId: String?,
        isNext: Boolean,
        settle: suspend () -> Boolean,
        controlsLocked: () -> Boolean,
        partyToken: () -> Any?,
        contextGeneration: () -> Long,
        boundedMoveRefusal: (item: MediaItem, wasHistory: Boolean) -> String?,
        onMoved: (player: Player, item: MediaItem, from: Int, target: Int) -> Unit,
    ): String? {
        if (controlsLocked()) return "controls_locked"
        val before = beforePlayer() ?: return "no_player"
        val candidates = queueEntryCandidates(before, mediaId, entryId)
        val originalIndex = originalQueueEntryIndex(candidates, requestedIndex, entryId)
            ?: return "entry_not_found"
        if (originalIndex == before.currentMediaItemIndex) return "current_item"
        val occurrence = candidates.indexOf(originalIndex)
        val wasHistory = originalIndex < before.currentMediaItemIndex
        val generation = contextGeneration()
        val party = partyToken()
        if (!settle()) return "settle_failed"
        if (controlsLocked()) return "controls_locked"
        if (partyToken() != party) return "party_changed"
        if (contextGeneration() != generation) return "context_generation_changed"
        val player = activePlayer() ?: return "no_active_player"
        val from = queueEntryCandidates(player, mediaId, entryId).getOrNull(occurrence)
            ?: return "entry_missing_after_settle"
        if (from == player.currentMediaItemIndex ||
            (from < player.currentMediaItemIndex) != wasHistory
        ) return "playhead_changed"
        val item = player.getMediaItemAt(from).withOriginalArtwork()
        val timeline = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }
        val insertion = findUserQueueInsertionIndex(
            timeline = timeline,
            currentIndex = player.currentMediaItemIndex,
            isNext = isNext,
        )
        val target = if (from < insertion) insertion - 1 else insertion
        if (item.queueTier == QueueTier.USER_QUEUE && from == target) return "already_in_user_queue"
        boundedMoveRefusal(item, wasHistory)?.let { return it }
        player.replaceMediaItem(from, QueueShuffle.withQueueMetadata(item, newTier = QueueTier.USER_QUEUE))
        if (from != target) player.moveMediaItem(from, target)
        onMoved(player, item, from, target)
        return null
    }

    internal suspend fun replayQueueHistoryEntry(
        beforePlayer: () -> Player?,
        activePlayer: () -> Player?,
        requestedIndex: Int,
        entryId: String?,
        mediaId: String?,
        settle: suspend () -> Boolean,
        lockedOrInParty: () -> Boolean,
        contextGeneration: () -> Long,
        isBoundedContextRow: (MediaItem) -> Boolean,
        replayAt: (player: Player, index: Int) -> Boolean,
        onReplayed: (Player) -> Unit,
    ): Boolean {
        if (lockedOrInParty()) return false
        val before = beforePlayer() ?: return false
        val candidates = queueEntryCandidates(before, mediaId, entryId)
        val originalIndex = originalQueueEntryIndex(candidates, requestedIndex, entryId) ?: return false
        if (originalIndex >= before.currentMediaItemIndex) return false
        val occurrence = candidates.indexOf(originalIndex)
        if (isBoundedContextRow(before.getMediaItemAt(originalIndex))) return false
        val generation = contextGeneration()
        if (!settle() || lockedOrInParty() || contextGeneration() != generation) return false
        val player = activePlayer() ?: return false
        val from = queueEntryCandidates(player, mediaId, entryId).getOrNull(occurrence) ?: return false
        if (!replayAt(player, from)) return false
        onReplayed(player)
        return true
    }

    /** @see QueueTimeline.findUserQueueInsertionIndex */
    fun findUserQueueInsertionIndex(
        timeline: List<Song>,
        currentIndex: Int,
        isNext: Boolean,
    ): Int = QueueTimeline.findUserQueueInsertionIndex(timeline, currentIndex, isNext)

    /**
     * Clears only the upcoming USER_QUEUE items from the player's timeline.
     *
     * Invariant: CONTEXT and AUTOPLAY tracks are completely untouched.
     */
    fun clearUserQueue(player: Player, tierAt: (Int) -> QueueTier = player::queueTierAt) {
        val currentIndex = player.currentMediaItemIndex
        val count = player.mediaItemCount
        if (count == 0) return

        val userQueueIndices = mutableListOf<Int>()
        for (i in (currentIndex + 1) until count) {
            if (tierAt(i) == QueueTier.USER_QUEUE) {
                userQueueIndices.add(i)
            }
        }

        player.removeRuns(userQueueIndices)
    }

    /**
     * Removes the ascending [indices] a contiguous run at a time, last run first
     * so the indices ahead of each removal still hold. Each call makes Media3
     * publish the whole queue to the system; see [rotateExpiredHistory].
     */
    private fun Player.removeRuns(indices: List<Int>) {
        var end = indices.size
        while (end > 0) {
            var start = end - 1
            while (start > 0 && indices[start - 1] == indices[start] - 1) start--
            removeMediaItems(indices[start], indices[end - 1] + 1)
            end = start
        }
    }

    /**
     * Prunes played USER_QUEUE items once playback has transitioned into CONTEXT.
     *
     * Invariant: Once an item leaves the USER_QUEUE block and enters CONTEXT, all preceding
     * consumed USER_QUEUE entries are safely removed so that Media3's native REPEAT_MODE_ALL
     * will only cycle through CONTEXT items.
     */
    fun consumePlayedUserQueue(player: Player, tierAt: (Int) -> QueueTier = player::queueTierAt) {
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex <= 0) return

        if (player.currentMediaItem == null) return
        if (tierAt(currentIndex) != QueueTier.CONTEXT) return

        val playedIndices = mutableListOf<Int>()
        for (i in 0 until currentIndex) {
            if (tierAt(i) == QueueTier.USER_QUEUE) {
                playedIndices.add(i)
            }
        }

        player.removeRuns(playedIndices)
    }

    /** @see QueueTimeline.buildJumpQueue */
    fun buildJumpQueue(
        currentTimeline: List<Song>,
        currentIndex: Int,
        targetIndex: Int,
    ): List<Song>? = QueueTimeline.buildJumpQueue(currentTimeline, currentIndex, targetIndex)

    /**
     * Plays the history row at [targetIndex] again as a fresh play: it moves up
     * to the playhead and the playing track drops into history behind it, so
     * everything played after it stays history and the upcoming queue is
     * untouched. A plain backward seek would instead turn that later history
     * back into upcoming: the queue screen files it under its old sections
     * (Next from Search, AutoPlay) and the player plays all of it again.
     *
     * @return false, changing nothing, when [targetIndex] is not history.
     */
    fun replayFromHistory(player: Player, targetIndex: Int, positionMs: Long = 0L): Boolean {
        val current = player.currentMediaItemIndex
        if (targetIndex !in 0 until current || current >= player.mediaItemCount) return false
        // Moving an earlier row past the playhead shifts the playing track to
        // current - 1 without a transition; the seek then starts the moved row.
        player.moveMediaItem(targetIndex, current)
        player.seekTo(current, positionMs)
        return true
    }

    /**
     * Executes a semantic queue jump on [player], preserving history up to [Player.getCurrentMediaItemIndex]
     * and avoiding unintended reshuffling.
     */
    fun jumpToQueueItem(
        player: Player,
        targetIndex: Int,
        cachedTimeline: List<Song>? = null,
        tierAt: (Int) -> QueueTier = player::queueTierAt,
        positionMs: Long = 0L,
        play: Boolean = true,
    ) {
        val currentIndex = player.currentMediaItemIndex
        val count = player.mediaItemCount
        if (targetIndex !in 0 until count) return

        val tiers = cachedTimeline?.takeIf { it.size == count }?.map { it.queueTier }
            ?: (0 until count).map { tierAt(it) }
        val plan = QueueTimeline.computeJumpOrder(tiers, currentIndex, targetIndex) ?: return

        if (plan.isPureSeek) {
            player.seekTo(plan.newTargetIndex, positionMs)
            if (play) player.play()
            return
        }

        val existingItems = (0 until count).map { player.getMediaItemAt(it) }
        val newItems = plan.newOrderIndices.map { idx ->
            val item = existingItems[idx]
            if (idx == targetIndex && plan.promoteTargetToContext) {
                QueueShuffle.withQueueMetadata(item, newTier = QueueTier.CONTEXT)
            } else {
                item
            }
        }

        // Every plan keeps 0..current as it stands, so only the tail is
        // edited in place. Must run on the session's own player: items read
        // back through a MediaController have lost their playback URI and are
        // rebuilt by the session's resolver, which drops the bounded-window
        // metadata (canonical index, repeat cycle) along with it.
        val historyKept = plan.newOrderIndices.take(currentIndex + 1) == (0..currentIndex).toList()
        if (historyKept) {
            QueueShuffle.replaceChanged(player, currentIndex + 1, count, newItems.drop(currentIndex + 1))
            player.seekTo(plan.newTargetIndex, positionMs)
        } else {
            player.setMediaItems(newItems, plan.newTargetIndex, positionMs)
        }
        if (runCatching { player.playbackState }.getOrNull() == Player.STATE_IDLE) {
            player.prepare()
        }
        if (play) player.play()
    }
}
