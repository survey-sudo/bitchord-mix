package com.music.bitchord.playback.smart

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException

/** Execution providers the certifier may choose between. GPU/NPU providers are deliberately absent. */
enum class CertifiedProvider { CPU, CPU_XNNPACK }

/**
 * One CPU vs CPU+XNNPACK probe result for a model on a device. [rmsError] is the absolute RMS
 * difference between the CPU reference output and the XNNPACK candidate output; [allFinite] is
 * false when either output (or the RMS computation itself) was non-finite.
 */
data class BenchmarkSample(
    val cpuElapsedMs: Long,
    val xnnpackElapsedMs: Long,
    val rmsError: Double,
    val allFinite: Boolean = true,
    val xnnpackAvailable: Boolean = true,
)

/** Durable decision for one `(device fingerprint, model filename)` pair. */
data class CertificationRecord(
    val fingerprint: String,
    val modelKey: String,
    val provider: CertifiedProvider,
    val cpuElapsedMs: Long,
    val xnnpackElapsedMs: Long,
    val rmsError: Double,
    val reason: String,
)

/**
 * 9B: CPU vs CPU+XNNPACK accelerator certification.
 *
 * The certifier only ever chooses between pure CPU and CPU+XNNPACK. XNNPACK is certified for a
 * model on a device only when the probe is available, numerically close to the CPU reference
 * (RMS error below [MAX_RMS_ERROR]), finishes inside [MAX_PROBE_MS], and is strictly faster than
 * CPU. Every other outcome records an explicit CPU decision with a reason, so a slower or
 * inaccurate provider is never retried on every launch.
 *
 * Decisions are cached in memory keyed by `"$fingerprint|$modelKey"` and, when a storage file is
 * configured, persisted as a tiny line-based text file (atomic `.tmp` + rename, no external
 * dependencies). A corrupted or unreadable file is ignored safely and overwritten by the next
 * certification. Changing the fingerprint invalidates old decisions because the key includes it.
 */
object AcceleratorCertifier {
    const val MAX_RMS_ERROR: Double = 1e-2
    const val MAX_PROBE_MS: Long = 2_000L

    const val REASON_CERTIFIED_FASTER: String = "certified_faster"
    const val REASON_XNNPACK_UNAVAILABLE: String = "xnnpack_unavailable"
    const val REASON_NON_FINITE_OUTPUT: String = "non_finite_output"
    const val REASON_RMS_ERROR_EXCEEDED: String = "rms_error_exceeded"
    const val REASON_PROBE_TIMEOUT: String = "probe_timeout"
    const val REASON_NOT_FASTER_THAN_CPU: String = "not_faster_than_cpu"

    private const val HEADER_LINE = "# BitChord AcceleratorCertifier v1"
    private const val MAX_CACHE_FILE_BYTES = 1_000_000L

    private val lock = Any()
    private val records = LinkedHashMap<String, CertificationRecord>()
    private val inFlightLocks = ConcurrentHashMap<String, Any>()
    private var configGeneration: Long = 0L

    @Volatile private var activeFingerprint: String = ""
    @Volatile private var storageFile: File? = null
    @Volatile private var lastProbeWallMs: Long = 0L

    /** Optional observer for QA telemetry: invoked once when a live probe is certified. */
    @Volatile var onCertified: ((CertificationRecord, Long) -> Unit)? = null

    /** Wall-clock duration of the most recent live CPU-vs-XNNPACK probe, milliseconds. */
    fun lastProbeWallMs(): Long = lastProbeWallMs

    /** Read-only snapshot of every decision currently held for the active fingerprint. */
    fun recordsSnapshot(): List<CertificationRecord> = synchronized(lock) { records.values.toList() }

    /** Normalized lowercase model filename used in cache keys (e.g. `syvenu.ort`). */
    fun normalizeModelKey(modelKey: String): String =
        modelKey.trim().substringAfterLast('/').substringAfterLast('\\').lowercase()

    fun cacheKey(fingerprint: String, modelKey: String): String = "$fingerprint|${normalizeModelKey(modelKey)}"

    /**
     * Binds the active device [fingerprint] and optional persistence file. Loads any valid
     * records already persisted in [storageFile]; a missing, unreadable or corrupted file yields
     * an empty cache instead of throwing.
     */
    fun configure(fingerprint: String, storageFile: File?) {
        synchronized(lock) {
            configGeneration++
            activeFingerprint = fingerprint
            this.storageFile = storageFile
            records.clear()
            loadLocked(storageFile)
        }
    }

    /** Fingerprint currently bound by [configure] (empty when never configured). */
    fun activeFingerprint(): String = activeFingerprint

    /** Storage file currently bound by [configure], or null for in-memory only. */
    fun configuredStorageFile(): File? = storageFile

    /** Clears the in-memory cache. The configured storage file is left intact for reload. */
    fun clear() {
        synchronized(lock) { records.clear() }
    }

    /** Cached decision for [fingerprint] + [modelKey], or null when not certified yet. */
    fun recordFor(fingerprint: String, modelKey: String): CertificationRecord? {
        val key = cacheKey(fingerprint, modelKey)
        synchronized(lock) { return records[key] }
    }

    /** Cached decision for the active fingerprint + [modelKey], or null when none is recorded. */
    fun activeRecordFor(modelKey: String): CertificationRecord? = recordFor(activeFingerprint, modelKey)

    /**
     * Applies the certification rule to one probe [sample], records the result in the in-memory
     * cache under `"$fingerprint|$modelKey"` and persists it when a storage file is configured.
     * The returned record carries the normalized [modelKey] and an explicit reason for either
     * choice.
     */
    fun certify(fingerprint: String, modelKey: String, sample: BenchmarkSample): CertificationRecord {
        val record = evaluate(fingerprint, modelKey, sample)
        synchronized(lock) {
            records[cacheKey(record.fingerprint, record.modelKey)] = record
            persistLocked()
        }
        return record
    }

    /** Pure certification rule: maps one [sample] to a decision with an explicit reason. */
    private fun evaluate(fingerprint: String, modelKey: String, sample: BenchmarkSample): CertificationRecord {
        val normalized = normalizeModelKey(modelKey)
        val provider: CertifiedProvider
        val reason: String
        when {
            !sample.xnnpackAvailable -> {
                provider = CertifiedProvider.CPU
                reason = REASON_XNNPACK_UNAVAILABLE
            }
            !sample.allFinite -> {
                provider = CertifiedProvider.CPU
                reason = REASON_NON_FINITE_OUTPUT
            }
            !sample.rmsError.isFinite() || sample.rmsError >= MAX_RMS_ERROR -> {
                provider = CertifiedProvider.CPU
                reason = REASON_RMS_ERROR_EXCEEDED
            }
            sample.xnnpackElapsedMs !in 0L..MAX_PROBE_MS -> {
                provider = CertifiedProvider.CPU
                reason = REASON_PROBE_TIMEOUT
            }
            sample.xnnpackElapsedMs >= sample.cpuElapsedMs -> {
                provider = CertifiedProvider.CPU
                reason = REASON_NOT_FASTER_THAN_CPU
            }
            else -> {
                provider = CertifiedProvider.CPU_XNNPACK
                reason = REASON_CERTIFIED_FASTER
            }
        }
        return CertificationRecord(
            fingerprint = fingerprint,
            modelKey = normalized,
            provider = provider,
            cpuElapsedMs = sample.cpuElapsedMs,
            xnnpackElapsedMs = sample.xnnpackElapsedMs,
            rmsError = sample.rmsError,
            reason = reason,
        )
    }

    /**
     * Returns the cached record for [fingerprint] + [modelKey] without invoking [runProbe], or
     * runs the probe once, certifies it, caches it and persists it when a storage file is set.
     * A memory miss first re-reads the configured storage file, so [clear] followed by a lookup
     * still reuses a durable certification.
     */
    fun certifyOrCached(
        fingerprint: String,
        modelKey: String,
        runProbe: () -> BenchmarkSample,
    ): CertificationRecord {
        val normalized = normalizeModelKey(modelKey)
        val key = cacheKey(fingerprint, normalized)
        val keyLock = inFlightLocks.computeIfAbsent(key) { Any() }
        synchronized(keyLock) {
            val capturedGeneration = synchronized(lock) {
                records[key]?.let { return it }
                val file = storageFile
                if (file != null) {
                    loadLocked(file)
                    records[key]?.let { return it }
                }
                configGeneration
            }
            val probeStartedNs = System.nanoTime()
            val sample = runProbe()
            val wallMs = ((System.nanoTime() - probeStartedNs) / 1_000_000L).coerceAtLeast(0L)
            lastProbeWallMs = wallMs
            val fresh = evaluate(fingerprint, normalized, sample)
            val stored = synchronized(lock) {
                // If configure() changed the active destination while the probe ran, do not write
                // this probe into the new configuration's cache or storage file.
                if (configGeneration != capturedGeneration) {
                    fresh
                } else {
                    val existing = records[key]
                    if (existing != null) {
                        existing
                    } else {
                        records[key] = fresh
                        persistLocked()
                        fresh
                    }
                }
            }
            if (stored === fresh) {
                runCatching { onCertified?.invoke(fresh, wallMs) }
            }
            return stored
        }
    }

    /**
     * Absolute RMS error between a CPU [reference] output and a [candidate] output, plus whether
     * every compared sample (and the result) was finite. Mismatched sizes or non-finite values
     * return a non-finite RMS with `allFinite = false`.
     */
    fun computeRmsError(reference: FloatArray, candidate: FloatArray): Pair<Double, Boolean> {
        if (reference.size != candidate.size) return Double.NaN to false
        if (reference.isEmpty()) return 0.0 to true
        var sum = 0.0
        var allFinite = true
        for (i in reference.indices) {
            val r = reference[i].toDouble()
            val c = candidate[i].toDouble()
            if (!r.isFinite() || !c.isFinite()) {
                allFinite = false
                continue
            }
            val d = r - c
            sum += d * d
        }
        if (!allFinite) return Double.NaN to false
        val rms = sqrt(sum / reference.size)
        return if (rms.isFinite()) rms to true else Double.NaN to false
    }

    // --- persistence -----------------------------------------------------------------------

    private fun loadLocked(file: File?) {
        if (file == null || !file.isFile) return
        if (file.length() <= 0L || file.length() > MAX_CACHE_FILE_BYTES) return
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty() || line.startsWith("#")) continue
            val record = decodeRecord(line) ?: continue
            records[cacheKey(record.fingerprint, record.modelKey)] = record
        }
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        runCatching {
            val text = buildString {
                append(HEADER_LINE).append('\n')
                records.values
                    .sortedBy { cacheKey(it.fingerprint, it.modelKey) }
                    .forEach { append(encodeRecord(it)).append('\n') }
            }
            val target = file.absoluteFile
            target.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
            val temp = File(target.path + ".tmp")
            try {
                temp.writeText(text, Charsets.UTF_8)
                try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                if (temp.exists()) runCatching { temp.delete() }
            }
        }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            AnalysisLog.warn("accelerator certification cache write failed", failure)
        }
    }

    private fun encodeRecord(record: CertificationRecord): String = buildString {
        append(escapeField(record.fingerprint)).append('\t')
        append(escapeField(record.modelKey)).append('\t')
        append(record.provider.name).append('\t')
        append(record.cpuElapsedMs).append('\t')
        append(record.xnnpackElapsedMs).append('\t')
        append(record.rmsError).append('\t')
        append(escapeField(record.reason))
    }

    private fun decodeRecord(line: String): CertificationRecord? {
        val parts = line.split('\t')
        if (parts.size != 7) return null
        val fingerprint = unescapeField(parts[0])?.takeIf { it.isNotEmpty() } ?: return null
        val modelKey = unescapeField(parts[1])?.takeIf { it.isNotEmpty() } ?: return null
        val provider = CertifiedProvider.entries.firstOrNull { it.name == parts[2] } ?: return null
        val cpuElapsedMs = parts[3].toLongOrNull() ?: return null
        val xnnpackElapsedMs = parts[4].toLongOrNull() ?: return null
        val rmsError = parts[5].toDoubleOrNull() ?: return null
        val reason = unescapeField(parts[6])?.takeIf { it.isNotEmpty() } ?: return null
        return CertificationRecord(
            fingerprint = fingerprint,
            modelKey = normalizeModelKey(modelKey),
            provider = provider,
            cpuElapsedMs = cpuElapsedMs,
            xnnpackElapsedMs = xnnpackElapsedMs,
            rmsError = rmsError,
            reason = reason,
        )
    }

    private fun escapeField(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '%' -> append("%25")
                '\t' -> append("%09")
                '\n' -> append("%0A")
                '\r' -> append("%0D")
                else -> append(ch)
            }
        }
    }

    private fun unescapeField(value: String): String? {
        if ('%' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%') {
                if (i + 2 >= value.length) return null
                val hi = value[i + 1].digitToIntOrNull(16) ?: return null
                val lo = value[i + 2].digitToIntOrNull(16) ?: return null
                out.append(((hi shl 4) or lo).toChar())
                i += 3
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }
}
