package com.music.bitchord.playback.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TapePageCacheDropTest {

    @Test
    fun dropAllTapePageCachesAttemptsEveryPcmFileAndNothingElse() {
        val dir = Files.createTempDirectory("tape-drop").toFile()
        try {
            val a = File(dir, "aaaa.pcm").apply { writeBytes(ByteArray(8)) }
            val b = File(dir, "live-bbbb.pcm").apply { writeBytes(ByteArray(8)) }
            File(dir, "notes.txt").writeText("keep")
            File(dir, "partial.part").writeBytes(ByteArray(8))
            val dropped = mutableListOf<String>()
            val attempted = dropAllTapePageCaches(dir) { path ->
                dropped.add(path)
                true
            }
            assertEquals(2, attempted)
            assertEquals(setOf(a.path, b.path), dropped.toSet())
            // Files are never unlinked or truncated by the drop.
            assertTrue(a.exists() && b.exists())
            assertEquals(8L, a.length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dropAllTapePageCachesToleratesMissingDirectory() {
        val missing = File("/nonexistent/automix/tapes-wave6")
        assertEquals(0, dropAllTapePageCaches(missing) { true })
    }
}
