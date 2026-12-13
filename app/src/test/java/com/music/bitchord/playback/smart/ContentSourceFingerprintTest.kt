package com.music.bitchord.playback.smart

import android.database.Cursor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentSourceFingerprintTest {

    /**
     * One row of a provider. A strict provider throws on a column it lacks, as MediaProvider did on
     * the M6 run ("Invalid column last_modified"); a lenient one drops it, as FileProvider does.
     */
    private class FakeProvider(
        private val row: Map<String, Long?>,
        private val strict: Boolean,
        private val hasRow: Boolean = true,
    ) {
        val projections = mutableListOf<List<String>>()
        val cursors = mutableListOf<Cursor>()

        fun query(projection: Array<String>): Cursor {
            projections += projection.toList()
            if (strict) projection.firstOrNull { it !in row }?.let { throw IllegalArgumentException("Invalid column $it") }
            val present = projection.filter { it in row }
            val cursor = mockk<Cursor>(relaxed = true)
            every { cursor.moveToFirst() } returns hasRow
            every { cursor.getColumnIndex(any()) } answers { present.indexOf(firstArg<String>()) }
            every { cursor.isNull(any()) } answers { row[present[firstArg<Int>()]] == null }
            every { cursor.getLong(any()) } answers { row[present[firstArg<Int>()]] ?: 0L }
            cursors += cursor
            return cursor
        }
    }

    private fun mediaStore(size: Long?, modifiedSec: Long?, hasRow: Boolean = true) = FakeProvider(
        mapOf("_id" to 1000391058L, "_size" to size, "date_modified" to modifiedSec, "duration" to 180017L),
        strict = true,
        hasRow = hasRow,
    )

    @Test
    fun mediaStoreItemIsVersionedFromTheColumnsMediaStoreDefines() {
        val provider = mediaStore(size = 7_234_816L, modifiedSec = 1_765_600_123L)

        assertEquals("content:media:7234816:1765600123s", ContentSourceFingerprint.of("media", provider::query))
        assertEquals(listOf(listOf("_size", "date_modified")), provider.projections)
        verify { provider.cursors.single().close() }
    }

    @Test
    fun mediaStoreVersionChangesWhenTheFileIsRewritten() {
        val original = ContentSourceFingerprint.of("media", mediaStore(7_234_816L, 1_765_600_123L)::query)

        assertEquals(original, ContentSourceFingerprint.of("media", mediaStore(7_234_816L, 1_765_600_123L)::query))
        assertNotEquals(original, ContentSourceFingerprint.of("media", mediaStore(7_234_900L, 1_765_600_123L)::query))
        assertNotEquals(original, ContentSourceFingerprint.of("media", mediaStore(7_234_816L, 1_765_700_000L)::query))
    }

    @Test
    fun mediaStoreRowWithoutSizeOrTimeHasNoVersion() {
        assertNull(ContentSourceFingerprint.of("media", mediaStore(size = 0L, modifiedSec = 1_765_600_123L)::query))
        assertNull(ContentSourceFingerprint.of("media", mediaStore(size = 7_234_816L, modifiedSec = null)::query))
        assertNull(ContentSourceFingerprint.of("media", mediaStore(7_234_816L, 1_765_600_123L, hasRow = false)::query))
        assertNull(ContentSourceFingerprint.of("media") { null })
    }

    @Test
    fun documentProviderKeepsItsExistingVersion() {
        val provider = FakeProvider(mapOf("_size" to 7_234_816L, "last_modified" to 1_765_600_123_456L), strict = true)

        assertEquals(
            "content:com.android.externalstorage.documents:7234816:1765600123456",
            ContentSourceFingerprint.of("com.android.externalstorage.documents", provider::query),
        )
        assertEquals(listOf(listOf("_size", "last_modified")), provider.projections)
    }

    @Test
    fun providerWithoutModifiedTimeKeepsItsSizeOnlyVersion() {
        val fileProvider = FakeProvider(mapOf("_display_name" to null, "_size" to 7_234_816L), strict = false)

        assertEquals("content:com.example.files:7234816:-1", ContentSourceFingerprint.of("com.example.files", fileProvider::query))
    }

    @Test
    fun refusedQueryHasNoVersionRatherThanAGuessedOne() {
        val strictWithoutModified = FakeProvider(mapOf("_size" to 7_234_816L), strict = true)

        assertNull(ContentSourceFingerprint.of("com.example.strict", strictWithoutModified::query))
        assertEquals(1, strictWithoutModified.projections.size)
    }
}
