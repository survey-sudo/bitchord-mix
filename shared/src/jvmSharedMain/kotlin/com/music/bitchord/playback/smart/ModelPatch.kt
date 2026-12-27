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
 * A model that gives the same answer with far less working memory. It is built on the phone from the verified
 * original and a small patch (tools/models/), so nothing else has to be downloaded.
 *
 * Whatever goes wrong, [pathFor] answers with the original, which works as it always did.
 */
class ModelPatch(
    private val target: File,
    private val expectedSha256: String,
    private val patch: () -> InputStream,
) {
    constructor(directory: File, kind: Kind, open: (asset: String) -> InputStream) :
        this(File(directory, kind.fileName), kind.sha256, { open(kind.asset) })

    /** File names keep the part by which the app recognises each model (`beat_this`, `scnet`). */
    enum class Kind(val asset: String, val fileName: String, val sha256: String) {
        /** Time attention in 16 slices. Working memory for one chunk 315 -> 73 MB on a host, output bit-identical. */
        BEAT_THIS("beat_this_split16.bin", "beat_this_final0_q8_split16.onnx",
            "60b65cc971a4aafff16b538c6fca4561e39c0903e7194ea6533f98755875390c"),
        /**
         * ONNX Runtime keeps finished buffers for later tensors of the same known shape, which held about 1 GB here.
         * This graph hides the batch size so it cannot, and cuts the LSTMs and decoder gates. 1,081 -> 217 MB on a
         * host. Differences stay 93 dB or more below the stems.
         */
        SCNET("scnet_low_memory.bin", "scnet.int8.low_memory.onnx",
            "3b1076d478f73cffeec6443725304bb8ae2932f13a8ee01a3ee2085f94a6ab1a"),
        /** The model above in 11 stages for [StagedStemModel]. 298 -> 136 MB on the M6, output bit-identical to it. */
        SCNET_STAGES("scnet_stages.bin", "scnet.int8.stages.bin",
            "bcb7c972b297fc19736652ea47dfc582d8658c6800c4edce01becdfa7b225c84"),
        /** Karaoke's own export of the same network: batch size hidden, gates cut. 731 -> 191 MB on a host, bit-identical. */
        KARAOKE("karaoke_low_memory.bin", "stems_scnet_q8.low_memory.onnx",
            "1f4a926980434843a26c9b6ae7822815ff6474f15f2b42497ceac09d78f2b4e1"),
    }

    private var settled: Pair<String, String>? = null

    /** The patched model's path, or [original] when it cannot be built. Slow once per process: call it off Main. */
    @Synchronized
    fun pathFor(original: String?): String? {
        if (original.isNullOrBlank()) return original
        settled?.takeIf { it.first == original && File(it.second).isFile }?.let { return it.second }
        val path = runCatching { build(File(original)) }.getOrNull()?.absolutePath ?: original
        settled = original to path
        return path
    }

    /** The patched model's path, or null when it cannot be built. For a form the original cannot stand in for. */
    fun builtPathFor(original: String?): String? = pathFor(original)?.takeIf { it != original }

    /** Gives the space back, once the model isn't wanted any more. */
    @Synchronized
    fun discard() {
        settled = null
        target.delete()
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
        require(magic.contentEquals(MAGIC)) { "not a model patch" }
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val offset = try { records.readLong() } catch (_: EOFException) { return }
            var left = records.readInt()
            require(left >= 0) { "damaged model patch" }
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

    private companion object {
        val MAGIC = "BTSPLIT1".toByteArray()
    }
}
