package com.music.bitchord.playback.smart

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BeatModelSplitTest {
    private val dir = Files.createTempDirectory("beat-split").toFile()
    private val source = ByteArray(200_000) { (it * 31 % 251).toByte() }
    private val original = File(dir, "beat_this_final0_q8.onnx").apply { writeBytes(source) }
    private val target = File(dir, "cache/${BeatModelSplit.FILE}")
    private val inserted = "new nodes".toByteArray()
    private val wanted = source.copyOfRange(150_000, 190_000) + inserted + source.copyOfRange(0, 100_000)
    private var patchReads = 0

    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private fun patch(magic: String = "BTSPLIT1") = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(GZIPOutputStream(bytes)).use {
            it.writeBytes(magic)
            it.writeLong(150_000); it.writeInt(40_000)
            it.writeLong(-1); it.writeInt(inserted.size); it.write(inserted)
            it.writeLong(0); it.writeInt(100_000)
        }
    }.toByteArray()

    private fun split(sha: String = sha(wanted), bytes: ByteArray = patch(), open: () -> InputStream = {
        patchReads++; ByteArrayInputStream(bytes)
    }) = BeatModelSplit(target, sha, open)

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun buildsTheSplitModelOnceAndReusesItAcrossProcesses() {
        val first = split()
        assertEquals(target.absolutePath, first.pathFor(original.path))
        assertContentEquals(wanted, target.readBytes())
        assertEquals(target.absolutePath, first.pathFor(original.path))
        assertEquals(target.absolutePath, split().pathFor(original.path))
        assertEquals(1, patchReads)
        assertContentEquals(source, original.readBytes())
    }

    @Test fun aDamagedCopyIsRebuiltAndAClearedCacheComesBack() {
        target.parentFile.mkdirs()
        target.writeBytes(wanted.copyOf().also { it[7]++ })
        val split = split()
        assertEquals(target.absolutePath, split.pathFor(original.path))
        assertContentEquals(wanted, target.readBytes())
        target.delete()
        assertEquals(target.absolutePath, split.pathFor(original.path))
        assertContentEquals(wanted, target.readBytes())
    }

    @Test fun anythingUnexpectedKeepsTheOriginalModel() {
        fun refused(split: BeatModelSplit) {
            assertEquals(original.path, split.pathFor(original.path))
            assertFalse(target.exists())
            assertFalse(File(target.path + ".tmp").exists())
        }
        refused(split(sha = sha(source)))                      // Another original, or another patch.
        refused(split(bytes = patch(magic = "SOMETHIN")))
        refused(split(bytes = patch().copyOf(40)))             // Cut short.
        refused(split(open = { throw IOException("no asset") }))
        original.writeBytes(source.copyOf(120_000))            // A copy range past the end.
        refused(split())
        assertEquals(null, split().pathFor(null))
    }
}
