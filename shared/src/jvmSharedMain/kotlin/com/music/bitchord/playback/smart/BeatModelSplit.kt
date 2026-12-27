package com.music.bitchord.playback.smart

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * The Beat This! model with its time attention computed in slices: the same numbers, with about
 * 240 MB less working memory while it runs. It is built on the phone from the verified original and a small
 * patch (tools/models/split_beat_attention.py), so nothing else has to be downloaded.
 *
 * Whatever goes wrong, [pathFor] answers with the original, which works as it always did.
 */
class BeatModelSplit(
    private val target: File,
    private val expectedSha256: String = SHA256,
    private val patch: () -> InputStream,
) {
    private var settled: Pair<String, String>? = null

    /** The split model's path, or [original] when it cannot be built. Slow once per process: call it off Main. */
    @Synchronized
    fun pathFor(original: String?): String? {
        if (original.isNullOrBlank()) return original
        settled?.takeIf { it.first == original && File(it.second).isFile }?.let { return it.second }
        val path = runCatching { build(File(original)) }.getOrNull()?.absolutePath ?: original
        settled = original to path
        return path
    }

    private fun build(original: File): File? {
        if (target.isFile && sha256(target) == expectedSha256) return target
        val temporary = File(target.path + ".tmp")
        try {
            target.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            RandomAccessFile(original, "r").use { source ->
                DataInputStream(GZIPInputStream(patch()).buffered()).use { records ->
                    DigestOutputStream(temporary.outputStream().buffered(), digest).use { out ->
                        apply(source, records, out)
                    }
                }
            }
            if (digest.digest().hex() != expectedSha256) return null
            return target.takeIf { temporary.renameTo(it) }
        } finally {
            temporary.delete()
        }
    }

    private fun apply(source: RandomAccessFile, records: DataInputStream, out: java.io.OutputStream) {
        val magic = ByteArray(MAGIC.size).also(records::readFully)
        require(magic.contentEquals(MAGIC)) { "not a beat model patch" }
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val offset = try { records.readLong() } catch (_: EOFException) { return }
            var left = records.readInt()
            require(left >= 0) { "damaged beat model patch" }
            if (offset >= 0) source.seek(offset)
            while (left > 0) {
                val n = minOf(left, buffer.size)
                if (offset >= 0) source.readFully(buffer, 0, n) else records.readFully(buffer, 0, n)
                out.write(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { while (true) { val n = it.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        return digest.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    companion object {
        /** Keeps `beat_this` in its name: the tracker and the verifier recognise the model by it. */
        const val FILE = "beat_this_final0_q8_split16.onnx"
        const val PATCH_ASSET = "beat_this_split16.bin"
        const val SHA256 = "60b65cc971a4aafff16b538c6fca4561e39c0903e7194ea6533f98755875390c"
        private val MAGIC = "BTSPLIT1".toByteArray()
    }
}
