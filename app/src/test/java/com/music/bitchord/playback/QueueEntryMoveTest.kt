package com.music.bitchord.playback

import android.app.Application
import android.net.Uri
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.smart.TrackAnalyzer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class QueueEntryMoveTest {
    private val players = mutableListOf<Player>()

    @After
    fun tearDown() {
        players.asReversed().forEach { runCatching { it.release() } }
        players.clear()
    }

    private fun item(
        mediaId: String,
        entryId: String?,
        tier: QueueTier,
        artwork: String? = "https://lh3.googleusercontent.com/album-$mediaId.jpg",
        label: String = mediaId,
        canonicalIndex: Int? = null,
        cycleId: Long? = null,
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(label)
            .apply { if (artwork != null) setArtworkUri(Uri.parse(artwork)) }
            .build()
        val base = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri("https://stream.example/$mediaId")
            .setMediaMetadata(metadata)
            .build()
        return QueueShuffle.withQueueMetadata(
            base,
            newEntryId = entryId,
            newCanonicalIndex = canonicalIndex,
            newContextCycleId = cycleId,
            newTier = tier,
        )
    }

    private fun newExo(initial: List<MediaItem>, currentIndex: Int): ExoPlayer {
        val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        exo.setMediaItems(initial, currentIndex, 0L)
        players += exo
        return exo
    }

    private fun newEngine(initial: List<MediaItem>, currentIndex: Int): EnginePlayer {
        val analyzer = mockk<TrackAnalyzer>(relaxed = true)
        every { analyzer.analysisUpdates } returns MutableSharedFlow()
        val controller = mockk<CrossfadeController>(relaxed = true)
        val engine = EnginePlayer(
            RuntimeEnvironment.getApplication(), analyzer, controller, DspChain(), null,
            loudness = { 1f }, enabled = { false }, needsExoSource = { false },
            fallback = { _, _, _, _ -> }, stopAfterTrack = { false },
        )
        engine.setMediaItems(initial, currentIndex, 0L)
        players += engine
        return engine
    }

    private fun newFacade(delegate: Player): StableSessionPlayer<Player> {
        val facade = StableSessionPlayer<Player>(
            ForwardingPlayer(delegate),
            artwork = { metadata ->
                val url = metadata.artworkUri?.toString()
                val square = url?.let { CarArtwork.squareStill(it, "com.music.bitchord.carart") }
                if (square != null) metadata.buildUpon().setArtworkUri(Uri.parse(square)).build() else metadata
            },
        )
        players += facade
        return facade
    }

    private fun Player.labels(): List<String> =
        (0 until mediaItemCount).map { getMediaItemAt(it).mediaMetadata.title.toString() }

    private fun Player.entryIds(): List<String?> =
        (0 until mediaItemCount).map { getMediaItemAt(it).queueEntryId }

    private fun Player.tiers(): List<QueueTier> =
        (0 until mediaItemCount).map { getMediaItemAt(it).queueTier }

    private fun rebuildTimeline(player: Player) {
        val copies = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).buildUpon().build() }
        player.setMediaItems(copies, player.currentMediaItemIndex, player.currentPosition)
    }

    private suspend fun runMove(
        before: Player,
        after: Player = before,
        requestedIndex: Int,
        entryId: String?,
        mediaId: String,
        isNext: Boolean = false,
        settle: suspend () -> Boolean = { true },
        controlsLocked: () -> Boolean = { false },
        partyToken: () -> Any? = { null },
        contextGeneration: () -> Long = { 0L },
        boundedRefusal: (MediaItem, Boolean) -> String? = { _, _ -> null },
        moved: MutableList<Pair<Int, Int>> = mutableListOf(),
    ): String? = QueueCoordinator.moveQueueEntryToUser(
        beforePlayer = { before },
        activePlayer = { after },
        requestedIndex = requestedIndex,
        entryId = entryId,
        mediaId = mediaId,
        isNext = isNext,
        settle = settle,
        controlsLocked = controlsLocked,
        partyToken = partyToken,
        contextGeneration = contextGeneration,
        boundedMoveRefusal = boundedRefusal,
        onMoved = { _, _, from, target -> moved += from to target },
    )

    @Test
    fun `session facade returns fresh MediaItem instances for video still covers`() = runBlocking {
        val ytArt = "https://i.ytimg.com/vi/we-found-love/hqdefault.jpg"
        val raw = newExo(
            listOf(
                item("outside", "e-np", QueueTier.CONTEXT, ytArt),
                item("wfl", "e-wfl", QueueTier.AUTOPLAY, ytArt),
                item("igf", "e-igf", QueueTier.AUTOPLAY),
            ),
            currentIndex = 0,
        )
        val facade = newFacade(raw)
        val firstRead = facade.getMediaItemAt(1)
        val secondRead = facade.getMediaItemAt(1)
        assertTrue(firstRead !== secondRead)
        assertEquals("https://i.ytimg.com/vi/we-found-love/hqdefault.jpg", raw.getMediaItemAt(1).mediaMetadata.artworkUri.toString())
        assertTrue(facade.getMediaItemAt(2) === facade.getMediaItemAt(2))
    }

    private val ytStill = "https://i.ytimg.com/vi/wfl/hqdefault.jpg"

    private fun autoQueue() = listOf(
        item("outside", "e-np", QueueTier.CONTEXT, ytStill, "Outside"),
        item("clarity", "e-user", QueueTier.USER_QUEUE, null, "Clarity"),
        item("wfl", "e-wfl", QueueTier.AUTOPLAY, ytStill, "We Found Love"),
        item("igf", "e-igf", QueueTier.AUTOPLAY, null, "I Gotta Feeling"),
        item("stereo", "e-st", QueueTier.AUTOPLAY, ytStill, "Stereo Love"),
    )

    @Test
    fun `swipe moves video still autoplay row through session facade on ExoPlayer`() = runBlocking {
        val exo = newExo(autoQueue(), currentIndex = 0)
        val facade = newFacade(exo)
        val reason = runMove(before = facade, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl")
        assertNull("expected move to succeed, refused: $reason", reason)
        assertEquals(listOf("Outside", "Clarity", "We Found Love", "I Gotta Feeling", "Stereo Love"), exo.labels())
        assertEquals(QueueTier.USER_QUEUE, exo.getMediaItemAt(2).queueTier)
        assertEquals("https://i.ytimg.com/vi/wfl/hqdefault.jpg", exo.getMediaItemAt(2).mediaMetadata.artworkUri.toString())
    }

    @Test
    fun `swipe moves video still autoplay row through session facade on EnginePlayer`() = runBlocking {
        val engine = newEngine(autoQueue(), currentIndex = 0)
        val facade = newFacade(engine)
        val reason = runMove(before = facade, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl")
        assertNull("expected move to succeed, refused: $reason", reason)
        assertEquals(listOf("Outside", "Clarity", "We Found Love", "I Gotta Feeling", "Stereo Love"), engine.labels())
        assertEquals(QueueTier.USER_QUEUE, engine.getMediaItemAt(2).queueTier)
        assertEquals("https://i.ytimg.com/vi/wfl/hqdefault.jpg", engine.getMediaItemAt(2).mediaMetadata.artworkUri.toString())
    }

    @Test
    fun `swipe resolves entry by identity when items are replaced during settle on ExoPlayer`() = runBlocking {
        val raw = newExo(autoQueue(), currentIndex = 0)
        val nativePlayer = ForwardingPlayer(raw)
        val reason = runMove(
            before = nativePlayer, after = nativePlayer,
            requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            settle = { rebuildTimeline(raw); true },
        )
        assertNull("expected move after replacement, refused: $reason", reason)
        assertEquals("We Found Love", raw.getMediaItemAt(2).mediaMetadata.title.toString())
        assertEquals(QueueTier.USER_QUEUE, raw.getMediaItemAt(2).queueTier)
        assertEquals("e-wfl", raw.getMediaItemAt(2).queueEntryId)
    }

    @Test
    fun `swipe resolves entry by identity when items are replaced during settle on EnginePlayer`() = runBlocking {
        val engine = newEngine(autoQueue(), currentIndex = 0)
        val nativePlayer = ForwardingPlayer(engine)
        val reason = runMove(
            before = nativePlayer, after = nativePlayer,
            requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            settle = { rebuildTimeline(engine); true },
        )
        assertNull("expected move after replacement, refused: $reason", reason)
        assertEquals("We Found Love", engine.getMediaItemAt(2).mediaMetadata.title.toString())
        assertEquals(QueueTier.USER_QUEUE, engine.getMediaItemAt(2).queueTier)
    }

    @Test
    fun `swipe adopts new delegate after deck handoff during settle`() = runBlocking {
        val first = newExo(autoQueue(), currentIndex = 0)
        val standbyItems = (0 until first.mediaItemCount).map { first.getMediaItemAt(it).buildUpon().build() }
        val adopted = newExo(standbyItems, currentIndex = 0)
        var current: Player = first
        val reason = QueueCoordinator.moveQueueEntryToUser(
            beforePlayer = { current },
            activePlayer = { current },
            requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            isNext = false,
            settle = { current = adopted; true },
            controlsLocked = { false },
            partyToken = { null },
            contextGeneration = { 0L },
            boundedMoveRefusal = { _, _ -> null },
            onMoved = { _, _, _, _ -> },
        )
        assertNull(reason)
        assertEquals(listOf("Outside", "Clarity", "We Found Love", "I Gotta Feeling", "Stereo Love"), adopted.labels())
        assertEquals("Clarity", first.getMediaItemAt(1).mediaMetadata.title.toString())
        assertEquals("We Found Love", first.getMediaItemAt(2).mediaMetadata.title.toString())
    }

    @Test
    fun `play next inserts at head of user queue and add to queue at tail`() = runBlocking {
        val a = newExo(autoQueue(), currentIndex = 0)
        assertNull(runMove(before = a, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl", isNext = true))
        assertEquals(listOf("Outside", "We Found Love", "Clarity", "I Gotta Feeling", "Stereo Love"), a.labels())

        val b = newExo(autoQueue(), currentIndex = 0)
        assertNull(runMove(before = b, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl", isNext = false))
        assertEquals(listOf("Outside", "Clarity", "We Found Love", "I Gotta Feeling", "Stereo Love"), b.labels())
    }

    @Test
    fun `duplicate media id with distinct entry ids moves only the requested entry across rebuild`() = runBlocking {
        val items = listOf(
            item("np", "np", QueueTier.CONTEXT, label = "NP"),
            item("dup", "copy-1", QueueTier.AUTOPLAY, label = "FirstDup"),
            item("dup", "copy-2", QueueTier.AUTOPLAY, label = "SecondDup"),
        )
        val raw = newExo(items, currentIndex = 0)
        val reason = runMove(
            before = raw, requestedIndex = 2, entryId = "copy-2", mediaId = "dup",
            settle = { rebuildTimeline(raw); true },
        )
        assertNull(reason)
        // Insertion goes to the head of the empty user queue at index 1; copy-2 moves, copy-1 stays autoplay.
        assertEquals(listOf("NP", "SecondDup", "FirstDup"), raw.labels())
        assertEquals(listOf("np", "copy-2", "copy-1"), raw.entryIds())
        assertEquals(listOf(QueueTier.CONTEXT, QueueTier.USER_QUEUE, QueueTier.AUTOPLAY), raw.tiers())
    }

    @Test
    fun `missing entry id falls back to media id and occurrence without swapping twins`() = runBlocking {
        val items = listOf(
            item("np", "np", QueueTier.CONTEXT, label = "NP"),
            item("dup", null, QueueTier.AUTOPLAY, label = "TwinA"),
            item("other", "o", QueueTier.AUTOPLAY, label = "Middle"),
            item("dup", null, QueueTier.AUTOPLAY, label = "TwinB"),
        )
        val raw = newExo(items, currentIndex = 0)
        val reason = runMove(
            before = raw, requestedIndex = 3, entryId = null, mediaId = "dup",
            settle = { rebuildTimeline(raw); true },
        )
        assertNull(reason)
        // Second occurrence (requestedIndex 3 = TwinB) moves to head of empty user queue (index 1), not TwinA.
        assertEquals(listOf("NP", "TwinB", "TwinA", "Middle"), raw.labels())
        assertEquals(
            listOf(QueueTier.CONTEXT, QueueTier.USER_QUEUE, QueueTier.AUTOPLAY, QueueTier.AUTOPLAY),
            raw.tiers(),
        )
    }

    @Test
    fun `protections still refuse without mutating queue`() = runBlocking {
        val raw = newExo(autoQueue(), currentIndex = 0)
        val beforeLabels = raw.labels()

        val lockedReason = runMove(before = raw, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl", controlsLocked = { true })
        assertEquals("controls_locked", lockedReason)
        assertEquals(beforeLabels, raw.labels())

        var token: Any? = "p1"
        val raw3 = newExo(autoQueue(), currentIndex = 0)
        val realPartyChanged = runMove(
            before = raw3, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            partyToken = { token },
            settle = { token = "p2"; true },
        )
        assertEquals("party_changed", realPartyChanged)
        assertEquals(listOf("Outside", "Clarity", "We Found Love", "I Gotta Feeling", "Stereo Love"), raw3.labels())

        var generation = 7L
        val raw4 = newExo(autoQueue(), currentIndex = 0)
        val genChanged = runMove(
            before = raw4, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            contextGeneration = { generation },
            settle = { generation = 8L; true },
        )
        assertEquals("context_generation_changed", genChanged)
        assertEquals(beforeLabels, raw4.labels())

        val raw5 = newExo(autoQueue(), currentIndex = 0)
        val currentRefusal = runMove(before = raw5, requestedIndex = 0, entryId = "e-np", mediaId = "outside")
        assertEquals("current_item", currentRefusal)
        assertEquals(beforeLabels, raw5.labels())

        val raw6 = newExo(autoQueue(), currentIndex = 0)
        val boundedReason = runMove(
            before = raw6, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            boundedRefusal = { _, _ -> "bounded_window_refused" },
        )
        assertEquals("bounded_window_refused", boundedReason)
        assertEquals(beforeLabels, raw6.labels())

        val raw7 = newExo(autoQueue(), currentIndex = 0)
        val removedDuringSettle = runMove(
            before = raw7, requestedIndex = 2, entryId = "e-wfl", mediaId = "wfl",
            settle = { raw7.removeMediaItem(2); true },
        )
        assertEquals("entry_missing_after_settle", removedDuringSettle)
        assertEquals(listOf("Outside", "Clarity", "I Gotta Feeling", "Stereo Love"), raw7.labels())

        listOf(lockedReason, realPartyChanged, genChanged, currentRefusal, boundedReason).forEach { reason ->
            assertTrue(reason != null && !reason.contains("wfl") && !reason.contains("We Found Love"))
        }
    }

    @Test
    fun `history replay resolves stable identity across item replacement and respects bounded context`() = runBlocking {
        val historyItem = item("wfl", "h-wfl", QueueTier.CONTEXT, ytStill, "HistoryWFL")
        val items = listOf(
            historyItem,
            item("old", "h-old", QueueTier.CONTEXT, null, "Older"),
            item("np", "np", QueueTier.CONTEXT, null, "NP"),
            item("next", "next", QueueTier.USER_QUEUE, null, "Next"),
        )
        val raw = newExo(items, currentIndex = 2)
        val nativePlayer = ForwardingPlayer(raw)
        var replayed = 0
        val ok = QueueCoordinator.replayQueueHistoryEntry(
            beforePlayer = { nativePlayer },
            activePlayer = { nativePlayer },
            requestedIndex = 0, entryId = "h-wfl", mediaId = "wfl",
            settle = { rebuildTimeline(raw); true },
            lockedOrInParty = { false },
            contextGeneration = { 0L },
            isBoundedContextRow = { false },
            replayAt = { p, idx -> replayed++; QueueCoordinator.replayFromHistory(p, idx) },
            onReplayed = {},
        )
        assertTrue("expected history replay to succeed", ok)
        assertEquals(1, replayed)
        // replayFromHistory moves the row to current index and seeks there; Older/NP stay history before it.
        assertEquals(listOf("Older", "NP", "HistoryWFL", "Next"), raw.labels())
        assertEquals(2, raw.currentMediaItemIndex)
        assertEquals("HistoryWFL", raw.getMediaItemAt(raw.currentMediaItemIndex).mediaMetadata.title.toString())

        val bounded = newExo(items, currentIndex = 2)
        val refused = QueueCoordinator.replayQueueHistoryEntry(
            beforePlayer = { bounded },
            activePlayer = { bounded },
            requestedIndex = 0, entryId = "h-wfl", mediaId = "wfl",
            settle = { true },
            lockedOrInParty = { false },
            contextGeneration = { 0L },
            isBoundedContextRow = { it.queueTier == QueueTier.CONTEXT },
            replayAt = { p, idx -> QueueCoordinator.replayFromHistory(p, idx) },
            onReplayed = {},
        )
        assertEquals(false, refused)
        assertEquals(listOf("HistoryWFL", "Older", "NP", "Next"), bounded.labels())
    }
}
