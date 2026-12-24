package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.ui.LyricsResultCache
import com.music.bitchord.ui.lyricsLookupKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The player's lyrics are looked up again when a setting that picks the answer changes. */
class LyricsLookupKeyTest {
    private val sources = setOf(LyricsSource.LRCLIB, LyricsSource.GENIUS)
    private val order = listOf(LyricsSource.LRCLIB, LyricsSource.GENIUS)

    private fun key(order: List<LyricsSource> = this.order, prioritize: Boolean = false) =
        lyricsLookupKey("abcdefghijk", sources, order, prioritize)

    @Test
    fun `the same track under the same settings is not looked up twice`() {
        assertEquals(key(), key())
    }

    @Test
    fun `a preloaded result is served under its key and evicted least-recently-used first`() {
        val cache = LyricsResultCache(capacity = 2)
        val lines = listOf(LyricLine(0L, "words"))
        cache[key()] = lines to LyricsSource.LRCLIB
        cache[lyricsLookupKey("other", sources, order, false)] = lines to LyricsSource.GENIUS
        assertEquals(lines to LyricsSource.LRCLIB, cache[key()])
        // Touching key() above made "other" the eldest; a third entry evicts it.
        cache[lyricsLookupKey("third", sources, order, false)] = lines to null
        assertEquals(lines to LyricsSource.LRCLIB, cache[key()])
        org.junit.Assert.assertNull(cache[lyricsLookupKey("other", sources, order, false)])
    }

    @Test
    fun `an empty result is never cached, so a failed moment cannot hide the lyrics`() {
        val cache = LyricsResultCache()
        cache[key()] = null to null
        cache[lyricsLookupKey("other", sources, order, false)] = emptyList<LyricLine>() to LyricsSource.LRCLIB
        org.junit.Assert.assertNull(cache[key()])
        org.junit.Assert.assertNull(cache[lyricsLookupKey("other", sources, order, false)])
    }

    @Test
    fun `reordering sources or switching syllable sync is a new lookup`() {
        assertNotEquals(key(), key(order = order.reversed()))
        assertNotEquals(key(), key(prioritize = true))
    }
}
