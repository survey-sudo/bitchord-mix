package com.music.bitchord.playback.smart

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException

/**
 * Execution providers the certifier may choose between. [QNN_GPU_FP16], [QNN_HTP_W8A16] and
 * [WEBGPU] are optional candidates only: they are selected solely when an optional split is
 * present at runtime and the provider passes certification. The base APK ships none of them.
 */
enum class CertifiedProvider { CPU, CPU_XNNPACK, QNN_GPU_FP16, QNN_HTP_W8A16, WEBGPU }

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

/**
 * Inputs for the persistent multi-driver `certKey` (Master Plan §3.3):
 * `sha256(fingerprint | socModel | glOrVulkanDriver | openClVersion | ortVersion | qnnVersion |
 * modelSha256 | appVersionCode)`. Any OS OTA, GPU/Vulkan/OpenCL driver update, ORT/QNN runtime
 * change, model SHA change, or app `versionCode` bump therefore invalidates prior certifications.
 */
data class CertKeyInputs(
    val fingerprint: String,
    val socModel: String,
    val glOrVulkanDriver: String = "unknown",
    val openClVersion: String = "unknown",
    val ortVersion: String = "unknown",
    val qnnVersion: String = "none",
    val modelSha256: String = "",
    val appVersionCode: Long = 0L,
)

/** Model families with distinct parity/speedup certification gates (Master Plan §3.3). */
enum class ModelClass {
    /** Nirovi / Syvenu / Sections: rel RMS <= 0.015, max logit delta <= 0.05, T_EP <= 0.70 * T_ref. */
    PERCEPTION,

    /** UMX / SCNet stems: rel RMS <= 0.005, T_EP <= 0.50 * T_ref. */
    STEMS,
}

/**
 * One non-CPU candidate probe for [AcceleratorCertifier.certifyMultiCandidate]. [relRmsError] is
 * relative to the CPU reference RMS (see [AcceleratorCertifier.computeRelRmsError]);
 * [maxAbsDelta] is the largest absolute output delta (the perception logit gate).
 */
data class CandidateProbe(
    val provider: CertifiedProvider,
    val elapsedMs: Long,
    val relRmsError: Double,
    val maxAbsDelta: Double = 0.0,
    val allFinite: Boolean = true,
    val available: Boolean = true,
)

/**
 * Durable decision for one `(device fingerprint, model filename)` pair. [fingerprint] carries the
 * active certKey/fingerprint string unchanged (backward compatible). For records written by
 * [AcceleratorCertifier.certifyMultiCandidate], [xnnpackElapsedMs] holds the winning candidate's
 * elapsed time and [rmsError] its relative RMS error; the 7-field on-disk format is unchanged.
 */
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
 * Batch 9B: crash-isolated accelerator certification (Master Plan §3.3).
 *
 * Legacy rule ([certify]/[certifyOrCached]): CPU vs CPU+XNNPACK only. XNNPACK is certified for a
 * model on a device only when the probe is available, numerically close to the CPU reference
 * (RMS error below [MAX_RMS_ERROR]), finishes inside [MAX_PROBE_MS], and is strictly faster than
 * CPU. Every other outcome records an explicit CPU decision with a reason, so a slower or
 * inaccurate provider is never retried on every launch.
 *
 * Extended rule ([certifyMultiCandidate]): strict probe order CPU reference -> XNNPACK ->
 * QNN_GPU_FP16 -> QNN_HTP_W8A16 (WEBGPU only when explicitly offered; deferred by default) under
 * the same [MAX_PROBE_MS] wall-clock watchdog and the per-[ModelClass] parity/speedup gates.
 * QNN candidates are probed only when the caller reports the optional split present; absent
 * splits fail closed to CPU with no new native dependency in the base APK.
 *
 * Crash isolation: before probing any non-CPU candidate the certifier writes and fsyncs a
 * [PROBE_SENTINEL_FILE_NAME] sentinel identifying `(certKey, modelKey, provider)` and deletes it
 * in `finally` when the probe returns. An uncleared sentinel found by [configure] means the
 * previous process died inside the probe (SIGSEGV/SIGABRT/FastRPC hang): that triple is
 * permanently blacklisted (persisted, reason [REASON_BLACKLISTED_CRASH]) and never retried.
 * With no storage file the sentinel is a harmless no-op (in-memory test mode).
 *
 * Runtime revocation: [checkRuntimeInference]/[revokeRuntime] overwrite a non-CPU record with
 * CPU + [REASON_REVOKED_RUNTIME] on exception, non-finite output, or a >3x latency stall, notify
 * [revocationListener] (app-wired to `ACCEL_REVOKED` telemetry), and persist across restarts.
 *
 * Decisions are cached in memory keyed by `"$fingerprint|$modelKey"` and, when a storage file is
 * configured, persisted as a tiny line-based text file (atomic `.tmp` + rename + fsync on the
 * sentinel, no external dependencies, no Room/SQLite migration). A corrupted or unreadable file
 * is ignored safely and overwritten by the next certification. Changing the fingerprint (or the
 * multi-driver certKey from [buildCertKey]) invalidates old decisions because the key includes it.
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
    const val REASON_REVOKED_RUNTIME: String = "REVOKED_RUNTIME"
    const val REASON_BLACKLISTED_CRASH: String = "BLACKLISTED_CRASH"
    const val REASON_QNN_GPU_UNAVAILABLE: String = "qnn_gpu_unavailable"
    const val REASON_QNN_HTP_UNAVAILABLE: String = "qnn_htp_unavailable"
    const val REASON_WEBGPU_UNAVAILABLE: String = "webgpu_unavailable"
    const val REASON_PARITY_GATE_FAILED: String = "parity_gate_failed"
    const val REASON_SPEEDUP_GATE_FAILED: String = "speedup_gate_failed"

    /** Name of the crash-isolation sentinel written next to the storage file before probing. */
    const val PROBE_SENTINEL_FILE_NAME: String = "probe_in_flight.lock"

    /** Perception gate: relative RMS error ceiling (Master Plan §3.3). */
    const val PERCEPTION_MAX_REL_RMS: Double = 0.015

    /** Perception gate: maximum absolute logit delta ceiling. */
    const val PERCEPTION_MAX_LOGIT_DELTA: Double = 0.05

    /** Perception gate: candidate must run in at most this fraction of the CPU reference time. */
    const val PERCEPTION_MAX_TIME_RATIO: Double = 0.70

    /** Stem gate: relative RMS error ceiling. */
    const val STEMS_MAX_REL_RMS: Double = 0.005

    /** Stem gate: candidate must run in at most this fraction of the CPU reference time. */
    const val STEMS_MAX_TIME_RATIO: Double = 0.50

    /** Runtime latency stall factor: inference slower than this multiple of baseline revokes. */
    const val RUNTIME_STALL_FACTOR: Double = 3.0

    private const val HEADER_LINE = "# BitChord AcceleratorCertifier v1"
    private const val MAX_CACHE_FILE_BYTES = 1_000_000L

    private val lock = Any()
    private val records = LinkedHashMap<String, CertificationRecord>()
    private val inFlightLocks = ConcurrentHashMap<String, Any>()
    private var configGeneration: Long = 0L

    /** Persisted `(certKey, modelKey, provider)` crash/runtime blacklist; survives restarts. */
    private val blacklist = mutableSetOf<String>()

    @Volatile private var activeFingerprint: String = ""
    @Volatile private var storageFile: File? = null
    @Volatile private var lastProbeWallMs: Long = 0L

    /** Optional observer for QA telemetry: invoked once when a live probe is certified. */
    @Volatile var onCertified: ((CertificationRecord, Long) -> Unit)? = null

    /** Wall-clock duration of the most recent live CPU-vs-XNNPACK probe, milliseconds. */
    fun lastProbeWallMs(): Long = lastProbeWallMs

    /** Read-only snapshot of every decision currently held for the active fingerprint. */
    fun recordsSnapshot(): List<CertificationRecord> = synchronized(lock) { records.values.toList() }

    /**
     * Invoked (outside the certifier lock) after a runtime revocation or crash-blacklist rewrites
     * a record to CPU. The app wires this to `ACCEL_REVOKED` telemetry. Listener failures are
     * contained so telemetry can never break inference fallback.
     */
    @Volatile var revocationListener: ((CertificationRecord) -> Unit)? = null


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
        val crashRecord: CertificationRecord?
        synchronized(lock) {
            configGeneration++
            activeFingerprint = fingerprint
            this.storageFile = storageFile
            records.clear()
            blacklist.clear()
            loadLocked(storageFile)
            crashRecord = consumeStaleProbeSentinelLocked(storageFile)
        }
        crashRecord?.let { notifyRevoked(it) }
    }

    /** Fingerprint currently bound by [configure] (empty when never configured). */
    fun activeFingerprint(): String = activeFingerprint

    /** Storage file currently bound by [configure], or null for in-memory only. */
    fun configuredStorageFile(): File? = storageFile

    /** Clears the in-memory cache (records + blacklist). The configured storage file is left intact for reload. */
    fun clear() {
        synchronized(lock) {
            records.clear()
            blacklist.clear()
        }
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
            val sample = runProbeGuardedBySentinel(fingerprint, normalized, CertifiedProvider.CPU_XNNPACK.name, runProbe)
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

    // --- multi-driver certKey ---------------------------------------------------------------

    /** SHA-256 hex of `fingerprint|socModel|glOrVulkanDriver|openClVersion|ortVersion|qnnVersion|modelSha256|appVersionCode`. */
    fun buildCertKey(inputs: CertKeyInputs): String = sha256Hex(
        listOf(
            inputs.fingerprint,
            inputs.socModel,
            inputs.glOrVulkanDriver,
            inputs.openClVersion,
            inputs.ortVersion,
            inputs.qnnVersion,
            inputs.modelSha256,
            inputs.appVersionCode.toString(),
        ).joinToString("|"),
    )

    /** Convenience overload of [buildCertKey] taking the raw fields. */
    fun buildCertKey(
        fingerprint: String,
        socModel: String,
        glOrVulkanDriver: String = "unknown",
        openClVersion: String = "unknown",
        ortVersion: String = "unknown",
        qnnVersion: String = "none",
        modelSha256: String = "",
        appVersionCode: Long = 0L,
    ): String = buildCertKey(
        CertKeyInputs(
            fingerprint = fingerprint,
            socModel = socModel,
            glOrVulkanDriver = glOrVulkanDriver,
            openClVersion = openClVersion,
            ortVersion = ortVersion,
            qnnVersion = qnnVersion,
            modelSha256 = modelSha256,
            appVersionCode = appVersionCode,
        ),
    )

    /** Lowercase hex SHA-256 of [value] (UTF-8). */
    fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

    /** Lowercase hex SHA-256 of [bytes]. */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Streaming lowercase hex SHA-256 of [file]; never loads the whole file in memory. */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /**
     * Relative RMS error between a CPU [reference] output and a [candidate] output:
     * `rms(reference - candidate) / rms(reference)`, plus finiteness. A silent reference yields
     * `0.0` for an identical candidate and `+Infinity` otherwise.
     */
    fun computeRelRmsError(reference: FloatArray, candidate: FloatArray): Pair<Double, Boolean> {
        val (absRms, finite) = computeRmsError(reference, candidate)
        if (!finite) return Double.NaN to false
        var sum = 0.0
        for (value in reference) {
            val v = value.toDouble()
            sum += v * v
        }
        val refRms = sqrt(sum / reference.size.coerceAtLeast(1))
        if (!refRms.isFinite()) return Double.NaN to false
        val rel = when {
            refRms == 0.0 -> if (absRms == 0.0) 0.0 else Double.POSITIVE_INFINITY
            else -> absRms / refRms
        }
        return rel to rel.isFinite()
    }

    /** Maximum absolute per-sample delta between [reference] and [candidate]; NaN on mismatch/non-finite. */
    fun computeMaxAbsDelta(reference: FloatArray, candidate: FloatArray): Double {
        if (reference.size != candidate.size) return Double.NaN
        var maxDelta = 0.0
        for (i in reference.indices) {
            val r = reference[i].toDouble()
            val c = candidate[i].toDouble()
            if (!r.isFinite() || !c.isFinite()) return Double.NaN
            val delta = kotlin.math.abs(r - c)
            if (delta > maxDelta) maxDelta = delta
        }
        return maxDelta
    }

    // --- multi-candidate certification (ordered probe, fail closed) --------------------------

    /** Strict candidate probe order after the CPU reference: XNNPACK, QNN GPU, QNN HTP, WEBGPU. */
    val candidateProbeOrder: List<CertifiedProvider> = listOf(
        CertifiedProvider.CPU_XNNPACK,
        CertifiedProvider.QNN_GPU_FP16,
        CertifiedProvider.QNN_HTP_W8A16,
        CertifiedProvider.WEBGPU,
    )

    private fun unavailableReason(provider: CertifiedProvider): String = when (provider) {
        CertifiedProvider.CPU -> REASON_XNNPACK_UNAVAILABLE
        CertifiedProvider.CPU_XNNPACK -> REASON_XNNPACK_UNAVAILABLE
        CertifiedProvider.QNN_GPU_FP16 -> REASON_QNN_GPU_UNAVAILABLE
        CertifiedProvider.QNN_HTP_W8A16 -> REASON_QNN_HTP_UNAVAILABLE
        CertifiedProvider.WEBGPU -> REASON_WEBGPU_UNAVAILABLE
    }

    /**
     * Evaluates one candidate against the [ModelClass] gates. Returns null when the candidate
     * passes, otherwise the rejection reason. [cpuElapsedMs] is the CPU-default reference time
     * `T_ref`; the candidate must satisfy `T_EP <= ratio * T_ref` within the [MAX_PROBE_MS]
     * watchdog. The CPU provider itself always passes (it is the fail-closed fallback).
     */
    fun candidateRejectionReason(
        modelClass: ModelClass,
        cpuElapsedMs: Long,
        candidate: CandidateProbe,
    ): String? {
        if (candidate.provider == CertifiedProvider.CPU) return null
        if (!candidate.available) return unavailableReason(candidate.provider)
        if (!candidate.allFinite || !candidate.relRmsError.isFinite() || !candidate.maxAbsDelta.isFinite()) {
            return REASON_NON_FINITE_OUTPUT
        }
        val maxRelRms = if (modelClass == ModelClass.PERCEPTION) PERCEPTION_MAX_REL_RMS else STEMS_MAX_REL_RMS
        if (candidate.relRmsError > maxRelRms) return REASON_PARITY_GATE_FAILED
        if (modelClass == ModelClass.PERCEPTION && candidate.maxAbsDelta > PERCEPTION_MAX_LOGIT_DELTA) {
            return REASON_PARITY_GATE_FAILED
        }
        if (candidate.elapsedMs !in 0L..MAX_PROBE_MS) return REASON_PROBE_TIMEOUT
        val maxRatio = if (modelClass == ModelClass.PERCEPTION) PERCEPTION_MAX_TIME_RATIO else STEMS_MAX_TIME_RATIO
        if (cpuElapsedMs <= 0L || candidate.elapsedMs.toDouble() > maxRatio * cpuElapsedMs.toDouble()) {
            return REASON_SPEEDUP_GATE_FAILED
        }
        return null
    }

    /** True when [candidate] passes every [ModelClass] gate against `T_ref = [cpuElapsedMs]`. */
    fun candidatePassesGates(modelClass: ModelClass, cpuElapsedMs: Long, candidate: CandidateProbe): Boolean =
        candidateRejectionReason(modelClass, cpuElapsedMs, candidate) == null

    /**
     * Ordered multi-candidate certification under the [MAX_PROBE_MS] total wall-clock watchdog.
     * Candidates are probed strictly in [candidateProbeOrder]; a candidate is probed only when it
     * is in [availableProviders] (the caller reports optional-split presence via this set, so an
     * absent QNN split is never probed and adds no dependency), is not blacklisted for
     * `(fingerprint, modelKey)`, and the watchdog still has budget. Each probe runs under the
     * crash sentinel. The first candidate passing the [ModelClass] gates wins; otherwise the
     * decision fails closed to CPU with the first rejection reason. A cached decision (including
     * a crash blacklist) is returned without probing.
     */
    fun certifyMultiCandidate(
        fingerprint: String,
        modelKey: String,
        modelClass: ModelClass,
        cpuElapsedMs: Long,
        availableProviders: Set<CertifiedProvider>,
        probeCandidate: (CertifiedProvider) -> CandidateProbe?,
    ): CertificationRecord {
        val normalized = normalizeModelKey(modelKey)
        val key = cacheKey(fingerprint, normalized)
        synchronized(lock) {
            records[key]?.let { return it }
            val file = storageFile
            if (file != null) {
                loadLocked(file)
                records[key]?.let { return it }
            }
        }
        val startedNanos = System.nanoTime()
        var timeoutRejection = false
        var gateRejection: String? = null
        var unavailableRejection: String? = null
        var lastCandidate: CandidateProbe? = null
        var winner: CandidateProbe? = null
        for (provider in candidateProbeOrder) {
            if (provider !in availableProviders) {
                if (unavailableRejection == null) unavailableRejection = unavailableReason(provider)
                continue
            }
            if (isBlacklisted(fingerprint, normalized, provider)) {
                if (unavailableRejection == null) unavailableRejection = unavailableReason(provider)
                continue
            }
            if (elapsedSince(startedNanos) > MAX_PROBE_MS) {
                timeoutRejection = true
                break
            }
            val candidate = probeCandidateGuarded(fingerprint, normalized, provider, probeCandidate)
            if (candidate == null) {
                if (unavailableRejection == null) unavailableRejection = unavailableReason(provider)
                continue
            }
            lastCandidate = candidate
            if (elapsedSince(startedNanos) > MAX_PROBE_MS || candidate.elapsedMs > MAX_PROBE_MS) {
                timeoutRejection = true
                break
            }
            val rejection = candidateRejectionReason(modelClass, cpuElapsedMs, candidate)
            if (rejection == null) {
                winner = candidate
                break
            }
            if (gateRejection == null) gateRejection = rejection
            if (rejection == REASON_PROBE_TIMEOUT) break
        }
        // Reason priority: watchdog timeout, then first probed gate rejection, then unavailable.
        val rejectionReason = when {
            timeoutRejection -> REASON_PROBE_TIMEOUT
            gateRejection != null -> gateRejection
            else -> unavailableRejection
        }
        val record = if (winner != null) {
            CertificationRecord(
                fingerprint = fingerprint,
                modelKey = normalized,
                provider = winner.provider,
                cpuElapsedMs = cpuElapsedMs,
                xnnpackElapsedMs = winner.elapsedMs,
                rmsError = winner.relRmsError,
                reason = REASON_CERTIFIED_FASTER,
            )
        } else {
            CertificationRecord(
                fingerprint = fingerprint,
                modelKey = normalized,
                provider = CertifiedProvider.CPU,
                cpuElapsedMs = cpuElapsedMs,
                xnnpackElapsedMs = lastCandidate?.elapsedMs ?: 0L,
                rmsError = lastCandidate?.relRmsError ?: 0.0,
                reason = rejectionReason ?: REASON_XNNPACK_UNAVAILABLE,
            )
        }
        synchronized(lock) {
            records[key]?.let { return it }
            records[key] = record
            persistLocked()
        }
        return record
    }

    private fun elapsedSince(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)

    // --- runtime revocation -------------------------------------------------------------------

    /**
     * Immediately revokes any non-CPU certification for `(activeCertKey, modelKey)`: overwrites
     * the cached and persisted record with CPU + [REASON_REVOKED_RUNTIME], blacklists the revoked
     * provider for this certKey, persists, and notifies [revocationListener]. Returns the revoked
     * record, the existing CPU record when already on CPU, or null when nothing is configured.
     */
    fun revokeRuntime(
        modelKey: String,
        cause: String,
        observedLatencyMs: Long? = null,
        baselineLatencyMs: Long? = null,
    ): CertificationRecord? {
        val fingerprint = activeFingerprint
        if (fingerprint.isBlank()) return null
        val normalized = normalizeModelKey(modelKey)
        val key = cacheKey(fingerprint, normalized)
        val revoked: CertificationRecord
        synchronized(lock) {
            val prior = records[key]
            if (prior != null && prior.provider == CertifiedProvider.CPU) return prior
            revoked = CertificationRecord(
                fingerprint = fingerprint,
                modelKey = normalized,
                provider = CertifiedProvider.CPU,
                cpuElapsedMs = baselineLatencyMs ?: prior?.cpuElapsedMs ?: 0L,
                xnnpackElapsedMs = observedLatencyMs ?: prior?.xnnpackElapsedMs ?: 0L,
                rmsError = prior?.rmsError ?: 0.0,
                reason = REASON_REVOKED_RUNTIME,
            )
            records[key] = revoked
            if (prior != null) blacklist.add(blacklistKey(fingerprint, normalized, prior.provider.name))
            persistLocked()
        }
        AnalysisLog.warn("accelerator revoked model=$normalized cause=$cause")
        notifyRevoked(revoked)
        return revoked
    }

    /**
     * Runtime inference guard for non-CPU certified sessions. Revokes via [revokeRuntime] and
     * returns true on any runtime [exception] (including Hexagon SSR / OrtException), non-finite
     * output ([hasNonFinite]), or a > [RUNTIME_STALL_FACTOR]x latency stall
     * (`elapsedMs > 3 * baselineMs` when baseline > 0; baseline defaults to the certified
     * candidate latency, pass [baselineLatencyMs] for a like-for-like workload). CPU sessions
     * and unknown models never revoke. Pass `elapsedMs < 0` when no latency was observed.
     */
    fun checkRuntimeInference(
        modelKey: String,
        elapsedMs: Long,
        hasNonFinite: Boolean,
        exception: Throwable? = null,
        baselineLatencyMs: Long? = null,
    ): Boolean {
        if (exception is CancellationException) return false
        val record = activeRecordFor(modelKey) ?: return false
        if (record.provider == CertifiedProvider.CPU) return false
        val baseline = baselineLatencyMs ?: record.xnnpackElapsedMs
        val stalled = elapsedMs >= 0L && baseline > 0L &&
            elapsedMs.toDouble() > RUNTIME_STALL_FACTOR * baseline.toDouble()
        if (exception == null && !hasNonFinite && !stalled) return false
        val cause = when {
            exception != null -> "runtime_exception:${exception.javaClass.simpleName}"
            hasNonFinite -> REASON_NON_FINITE_OUTPUT
            else -> "latency_stall"
        }
        val revoked = revokeRuntime(
            modelKey = modelKey,
            cause = cause,
            observedLatencyMs = elapsedMs.takeIf { it >= 0L },
            baselineLatencyMs = baseline.takeIf { it > 0L },
        )
        return revoked?.provider == CertifiedProvider.CPU && revoked.reason == REASON_REVOKED_RUNTIME
    }

    private fun notifyRevoked(record: CertificationRecord) {
        val listener = revocationListener ?: return
        try {
            listener(record)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            runCatching { AnalysisLog.warn("accelerator revocation listener failed", failure) }
        }
    }

    // --- persistent (certKey, modelKey, provider) blacklist -----------------------------------

    private fun blacklistKey(certKey: String, modelKey: String, providerName: String): String =
        "$certKey|${normalizeModelKey(modelKey)}|$providerName"

    /** True when [provider] is permanently blacklisted for `(certKey, modelKey)` (crash or revocation). */
    fun isBlacklisted(certKey: String, modelKey: String, provider: CertifiedProvider): Boolean =
        isBlacklisted(certKey, modelKey, provider.name)

    /** True when `providerName` is permanently blacklisted for `(certKey, modelKey)`. */
    fun isBlacklisted(certKey: String, modelKey: String, providerName: String): Boolean {
        val key = blacklistKey(certKey, modelKey, providerName)
        synchronized(lock) { return key in blacklist }
    }

    /** Permanently blacklists `(certKey, modelKey, provider)` in memory and on disk. */
    internal fun blacklistProvider(certKey: String, modelKey: String, providerName: String) {
        synchronized(lock) {
            if (blacklist.add(blacklistKey(certKey, modelKey, providerName))) persistLocked()
        }
    }

    // --- crash-isolation probe sentinel ---------------------------------------------------------

    /** Sentinel file next to the configured storage file, or null in in-memory mode. */
    internal fun probeSentinelFile(): File? {
        val base = storageFile ?: return null
        val parent = base.absoluteFile.parentFile ?: return File(base.path + ".probe_in_flight.lock")
        return File(parent, PROBE_SENTINEL_FILE_NAME)
    }

    /**
     * Atomically writes the probe sentinel identifying `(certKey, modelKey, providerName)`
     * (stage to `.tmp`, `FileChannel.force(true)`, rename) so a process death inside the probe
     * is detectable on the next launch. Returns false without a storage file (in-memory mode),
     * where the sentinel is a harmless no-op.
     */
    internal fun writeProbeSentinel(certKey: String, modelKey: String, providerName: String): Boolean {
        val sentinel = probeSentinelFile() ?: return false
        return runCatching {
            val parent = sentinel.parentFile ?: sentinel.absoluteFile.parentFile
            parent?.let { if (!it.exists()) it.mkdirs() }
            val staged = File(sentinel.path + ".tmp")
            val payload = listOf(
                escapeField(certKey),
                escapeField(normalizeModelKey(modelKey)),
                escapeField(providerName),
            ).joinToString("\t") + "\n"
            FileOutputStream(staged).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.channel.force(true)
            }
            try {
                Files.move(
                    staged.toPath(), sentinel.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Files.move(staged.toPath(), sentinel.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.getOrElse { failure ->
            if (failure is CancellationException) throw failure
            runCatching { AnalysisLog.warn("accelerator probe sentinel write failed", failure) }
            false
        }
    }

    /** Deletes the probe sentinel (clean probe completion). No-op without a storage file. */
    internal fun clearProbeSentinel() {
        val sentinel = probeSentinelFile() ?: return
        runCatching { if (sentinel.exists()) sentinel.delete() }
            .onFailure { if (it is CancellationException) throw it }
    }

    private fun runProbeGuardedBySentinel(
        certKey: String,
        modelKey: String,
        providerName: String,
        runProbe: () -> BenchmarkSample,
    ): BenchmarkSample {
        if (storageFile == null) return runProbe()
        writeProbeSentinel(certKey, modelKey, providerName)
        return try {
            runProbe()
        } finally {
            clearProbeSentinel()
        }
    }

    private fun probeCandidateGuarded(
        certKey: String,
        modelKey: String,
        provider: CertifiedProvider,
        probeCandidate: (CertifiedProvider) -> CandidateProbe?,
    ): CandidateProbe? {
        if (storageFile == null) return probeCandidate(provider)
        // Fail closed: without a durable sentinel a crashing non-CPU probe cannot be isolated.
        if (!writeProbeSentinel(certKey, modelKey, provider.name)) return null
        return try {
            probeCandidate(provider)
        } finally {
            clearProbeSentinel()
        }
    }

    /**
     * If an uncleared sentinel exists next to [file], the previous process died inside that
     * probe: permanently blacklist `(certKey, modelKey, provider)`, persist a CPU
     * [REASON_BLACKLISTED_CRASH] record, and remove the stale lock. Caller holds [lock].
     * Returns the crash record for listener notification, or null.
     */
    private fun consumeStaleProbeSentinelLocked(file: File?): CertificationRecord? {
        if (file == null) return null
        val parent = file.absoluteFile.parentFile ?: return null
        val sentinel = File(parent, PROBE_SENTINEL_FILE_NAME)
        if (!sentinel.isFile) return null
        val crashed = runCatching {
            val parts = sentinel.readLines(Charsets.UTF_8).firstOrNull()?.trimEnd('\r')?.split('\t')
            if (parts == null || parts.size != 3) null else {
                val certKey = unescapeField(parts[0])?.takeIf { it.isNotBlank() }
                val modelKey = unescapeField(parts[1])?.takeIf { it.isNotBlank() }
                val providerName = unescapeField(parts[2])?.takeIf { it.isNotBlank() }
                if (certKey == null || modelKey == null || providerName == null) null
                else Triple(certKey, normalizeModelKey(modelKey), providerName)
            }
        }.getOrNull()
        runCatching { sentinel.delete() }
        if (crashed == null) {
            AnalysisLog.warn("accelerator stale probe sentinel ignored (unreadable)")
            return null
        }
        val (certKey, modelKey, providerName) = crashed
        blacklist.add(blacklistKey(certKey, modelKey, providerName))
        val key = cacheKey(certKey, modelKey)
        val prior = records[key]
        val record = if (prior != null && prior.provider == CertifiedProvider.CPU) {
            prior
        } else {
            CertificationRecord(
                fingerprint = certKey,
                modelKey = modelKey,
                provider = CertifiedProvider.CPU,
                cpuElapsedMs = prior?.cpuElapsedMs ?: 0L,
                xnnpackElapsedMs = prior?.xnnpackElapsedMs ?: 0L,
                rmsError = prior?.rmsError ?: 0.0,
                reason = REASON_BLACKLISTED_CRASH,
            ).also { records[key] = it }
        }
        persistLocked()
        AnalysisLog.warn("accelerator probe crash blacklisted cert=$certKey model=$modelKey provider=$providerName")
        return record
    }

    // --- persistence -----------------------------------------------------------------------

    private fun loadLocked(file: File?) {
        if (file == null || !file.isFile) return
        if (file.length() <= 0L || file.length() > MAX_CACHE_FILE_BYTES) return
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("B\t")) {
                decodeBlacklist(line)?.let { blacklist.add(it) }
                continue
            }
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
                blacklist.sorted()
                    .forEach { append(encodeBlacklist(it)).append('\n') }
            }
            val target = file.absoluteFile
            target.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
            val temp = File(target.path + ".tmp")
            try {
                FileOutputStream(temp).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.channel.force(true)
                }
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

    private fun encodeBlacklist(key: String): String {
        // Split from the right: a legacy fingerprint may itself contain '|'.
        val last = key.lastIndexOf('|')
        val secondLast = if (last > 0) key.lastIndexOf('|', last - 1) else -1
        if (secondLast <= 0 || last < 0) return "B\t${escapeField(key)}\t\t"
        val certKey = key.substring(0, secondLast)
        val modelKey = key.substring(secondLast + 1, last)
        val providerName = key.substring(last + 1)
        return listOf("B", escapeField(certKey), escapeField(modelKey), escapeField(providerName))
            .joinToString("\t")
    }

    private fun decodeBlacklist(line: String): String? {
        val parts = line.split('\t')
        if (parts.size != 4 || parts[0] != "B") return null
        val certKey = unescapeField(parts[1])?.takeIf { it.isNotEmpty() } ?: return null
        val modelKey = unescapeField(parts[2])?.takeIf { it.isNotEmpty() } ?: return null
        val providerName = unescapeField(parts[3])?.takeIf { it.isNotEmpty() } ?: return null
        return blacklistKey(certKey, modelKey, providerName)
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
