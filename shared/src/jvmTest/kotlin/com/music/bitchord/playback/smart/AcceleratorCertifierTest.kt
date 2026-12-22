package com.music.bitchord.playback.smart

import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 9B: CPU vs CPU+XNNPACK certification rule, persistence, fingerprint invalidation, NpuSession wiring. */
class AcceleratorCertifierTest {

    private lateinit var dir: File
    private var savedPreferXnnpack = true

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("accelerator-certifier-test").toFile()
        savedPreferXnnpack = NpuSession.preferXnnpack
        NpuSession.preferXnnpack = true
        AcceleratorCertifier.revocationListener = null
        AcceleratorCertifier.clear()
        AcceleratorCertifier.configure("", null)
    }

    @AfterTest
    fun tearDown() {
        AcceleratorCertifier.revocationListener = null
        AcceleratorCertifier.clear()
        AcceleratorCertifier.configure("", null)
        NpuSession.preferXnnpack = savedPreferXnnpack
        dir.deleteRecursively()
    }

    private fun fastSample() = BenchmarkSample(
        cpuElapsedMs = 1_200L,
        xnnpackElapsedMs = 600L,
        rmsError = 1e-4,
    )

    @Test
    fun fasterAccurateXnnpackCertifiesCpuXnnpack() {
        val record = AcceleratorCertifier.certify("device-a", "Syvenu.ORT", fastSample())
        assertEquals("device-a", record.fingerprint)
        assertEquals("syvenu.ort", record.modelKey)
        assertEquals(CertifiedProvider.CPU_XNNPACK, record.provider)
        assertEquals(AcceleratorCertifier.REASON_CERTIFIED_FASTER, record.reason)
        assertEquals(1_200L, record.cpuElapsedMs)
        assertEquals(600L, record.xnnpackElapsedMs)
        assertEquals(1e-4, record.rmsError)
    }

    @Test
    fun slowerOrTiedXnnpackCertifiesCpuAsNotFaster() {
        val slower = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 600L, xnnpackElapsedMs = 900L, rmsError = 1e-4),
        )
        assertEquals(CertifiedProvider.CPU, slower.provider)
        assertEquals("not_faster_than_cpu", slower.reason)

        val tied = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 700L, xnnpackElapsedMs = 700L, rmsError = 1e-4),
        )
        assertEquals(CertifiedProvider.CPU, tied.provider)
        assertEquals("not_faster_than_cpu", tied.reason)
    }

    @Test
    fun inaccurateNonFiniteUnavailableAndTimedOutProbesCertifyCpuWithExplicitReasons() {
        val highRms = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 100L, rmsError = 1e-2),
        )
        assertEquals(CertifiedProvider.CPU, highRms.provider)
        assertEquals("rms_error_exceeded", highRms.reason)

        val nanRms = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 100L, rmsError = Double.NaN),
        )
        assertEquals(CertifiedProvider.CPU, nanRms.provider)
        assertEquals("rms_error_exceeded", nanRms.reason)

        val nonFinite = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 100L, rmsError = 1e-4, allFinite = false),
        )
        assertEquals(CertifiedProvider.CPU, nonFinite.provider)
        assertEquals("non_finite_output", nonFinite.reason)

        val unavailable = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(
                cpuElapsedMs = 1_000L,
                xnnpackElapsedMs = 100L,
                rmsError = 1e-4,
                xnnpackAvailable = false,
            ),
        )
        assertEquals(CertifiedProvider.CPU, unavailable.provider)
        assertEquals("xnnpack_unavailable", unavailable.reason)

        val timeout = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 5_000L, xnnpackElapsedMs = AcceleratorCertifier.MAX_PROBE_MS + 1L, rmsError = 1e-4),
        )
        assertEquals(CertifiedProvider.CPU, timeout.provider)
        assertEquals("probe_timeout", timeout.reason)

        val negativeElapsed = AcceleratorCertifier.certify(
            "device-a", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = -1L, rmsError = 1e-4),
        )
        assertEquals(CertifiedProvider.CPU, negativeElapsed.provider)
        assertEquals("probe_timeout", negativeElapsed.reason)
    }

    @Test
    fun computeRmsErrorMatchesKnownValuesAndFlagsNonFiniteOrMismatchedOutputs() {
        val identical = AcceleratorCertifier.computeRmsError(floatArrayOf(0.5f, -0.25f), floatArrayOf(0.5f, -0.25f))
        assertEquals(0.0, identical.first)
        assertTrue(identical.second)

        val reference = floatArrayOf(0f, 0f, 0f, 0f)
        val candidate = floatArrayOf(3f, 4f, 0f, 0f)
        val (rms, finite) = AcceleratorCertifier.computeRmsError(reference, candidate)
        assertEquals(2.5, rms, 1e-9)
        assertTrue(finite)
        assertEquals(sqrt(6.25), rms, 1e-9)

        val nan = AcceleratorCertifier.computeRmsError(floatArrayOf(1f, 2f), floatArrayOf(1f, Float.NaN))
        assertFalse(nan.second)
        assertFalse(nan.first.isFinite())

        val mismatch = AcceleratorCertifier.computeRmsError(floatArrayOf(1f, 2f), floatArrayOf(1f))
        assertFalse(mismatch.second)
        assertFalse(mismatch.first.isFinite())
    }

    @Test
    fun certificationPersistsAcrossCacheClearAndReload() {
        val file = File(dir, "accelerator-certification.txt")
        AcceleratorCertifier.configure("device-persist", file)
        var probes = 0
        val first = AcceleratorCertifier.certifyOrCached("device-persist", "syvenu.ort") {
            probes++
            fastSample()
        }
        assertEquals(1, probes)
        assertEquals(CertifiedProvider.CPU_XNNPACK, first.provider)
        assertTrue(file.isFile, "storage file must be written")
        assertFalse(File(file.path + ".tmp").exists(), "atomic staging file must not linger")

        // In-memory clear drops the cache; the persisted file must still hold the decision.
        AcceleratorCertifier.clear()
        assertNull(AcceleratorCertifier.recordFor("device-persist", "syvenu.ort"))

        // Reload explicitly via configure, as a new process would.
        AcceleratorCertifier.configure("device-persist", file)
        val second = AcceleratorCertifier.certifyOrCached("device-persist", "syvenu.ort") {
            probes++
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 4_000L, rmsError = 1e-4)
        }
        assertEquals(1, probes, "persisted certification must not re-benchmark")
        assertEquals(first, second)

        // A lazy lookup after clear() also reloads from the still-configured storage file.
        AcceleratorCertifier.clear()
        val third = AcceleratorCertifier.certifyOrCached("device-persist", "syvenu.ort") {
            probes++
            fastSample()
        }
        assertEquals(1, probes)
        assertEquals(first, third)
    }

    @Test
    fun corruptedStorageFileIsIgnoredSafelyAndOverwrittenByNextCertification() {
        val file = File(dir, "corrupt.txt")
        file.writeBytes(byteArrayOf(0, 1, 2, 3, -1, -2, 10, 13, 9, 9, 9))
        file.appendText("not a certifier file\n\t\tbroken\trow\n# a comment\n")
        AcceleratorCertifier.configure("device-corrupt", file)
        assertNull(AcceleratorCertifier.recordFor("device-corrupt", "syvenu.ort"))

        var probes = 0
        val record = AcceleratorCertifier.certifyOrCached("device-corrupt", "syvenu.ort") {
            probes++
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 2_000L, rmsError = 1e-4)
        }
        assertEquals(1, probes)
        assertEquals(CertifiedProvider.CPU, record.provider)
        assertEquals("not_faster_than_cpu", record.reason)

        // The rewritten file is valid and round-trips.
        AcceleratorCertifier.configure("device-corrupt", file)
        assertEquals(record, AcceleratorCertifier.recordFor("device-corrupt", "syvenu.ort"))
    }

    @Test
    fun fingerprintChangeInvalidatesOldCertification() {
        val file = File(dir, "fingerprints.txt")
        AcceleratorCertifier.configure("device-old", file)
        val old = AcceleratorCertifier.certifyOrCached("device-old", "syvenu.ort") { fastSample() }
        assertEquals(CertifiedProvider.CPU_XNNPACK, old.provider)

        AcceleratorCertifier.configure("device-new", file)
        assertNull(AcceleratorCertifier.recordFor("device-new", "syvenu.ort"))

        var probes = 0
        val fresh = AcceleratorCertifier.certifyOrCached("device-new", "syvenu.ort") {
            probes++
            BenchmarkSample(cpuElapsedMs = 1_000L, xnnpackElapsedMs = 1_500L, rmsError = 1e-4)
        }
        assertEquals(1, probes, "a new fingerprint must not reuse the old decision")
        assertEquals(CertifiedProvider.CPU, fresh.provider)
        assertEquals("not_faster_than_cpu", fresh.reason)
        assertEquals("device-new", fresh.fingerprint)
        // The old fingerprint's record remains addressable only under that old fingerprint.
        assertNotNull(AcceleratorCertifier.recordFor("device-old", "syvenu.ort"))
    }

    @Test
    fun npuSessionHonorsCpuCertificationForSyvenu() {
        val file = File(dir, "session-certification.txt")
        AcceleratorCertifier.configure("poco-test", file)

        // Without a certification, existing behaviour is preserved exactly.
        assertTrue(NpuSession.useXnnpackFor("syvenu.ort"))
        assertEquals(
            "CPU+XNNPACK",
            NpuSession.resolveExecutionPlan("/models/syvenu.ort", 4, androidRuntime = true).executionProvider,
        )

        val record = AcceleratorCertifier.certifyOrCached("poco-test", "syvenu.ort") {
            BenchmarkSample(cpuElapsedMs = 900L, xnnpackElapsedMs = 1_800L, rmsError = 1e-4)
        }
        assertEquals(CertifiedProvider.CPU, record.provider)
        assertFalse(NpuSession.useXnnpackFor("syvenu.ort"))
        assertFalse(NpuSession.useXnnpackFor("SYVENU.ORT"), "model keys are normalized lowercase")
        val plan = NpuSession.resolveExecutionPlan("/models/syvenu.ort", 4, androidRuntime = true)
        assertEquals("CPU", plan.executionProvider)
        assertEquals("CPU (ORT 4T; verified)", plan.description)

        // Reconfigure (reloading the persisted syvenu CPU record) and certify another model as faster.
        AcceleratorCertifier.configure("poco-test", file)
        assertFalse(NpuSession.useXnnpackFor("syvenu.ort"), "persisted CPU certification survives reload")
        val fast = AcceleratorCertifier.certifyOrCached("poco-test", "other.ort") {
            BenchmarkSample(cpuElapsedMs = 900L, xnnpackElapsedMs = 450L, rmsError = 1e-4)
        }
        assertEquals(CertifiedProvider.CPU_XNNPACK, fast.provider)
        assertTrue(NpuSession.useXnnpackFor("other.ort"))
        assertEquals(
            "CPU+XNNPACK",
            NpuSession.resolveExecutionPlan("/models/other.ort", 4, androidRuntime = true).executionProvider,
        )

        // preferXnnpack=false still wins, and quantized models never get XNNPACK even if certified.
        NpuSession.preferXnnpack = false
        assertFalse(NpuSession.useXnnpackFor("other.ort"))
        NpuSession.preferXnnpack = true
        assertFalse(NpuSession.useXnnpackFor("nirovi_int8.ort"))
    }

    @Test
    fun npuSessionCertificationHookSkipsSessionsForNonXnnpackModels() {
        val record = assertNotNull(
            NpuSession.certifyIneligibleModelWithoutSession(
                modelPath = "/models/nirovi_int8.ort",
                fingerprint = "poco-hook",
                storageFile = null,
            ),
        )
        assertEquals("nirovi_int8.ort", record.modelKey)
        assertEquals(CertifiedProvider.CPU, record.provider)
        assertEquals("xnnpack_unavailable", record.reason)
        assertNull(
            NpuSession.certifyIneligibleModelWithoutSession(
                modelPath = "/models/syvenu.ort",
                fingerprint = "poco-hook",
                storageFile = null,
            ),
            "FP32 CNN models remain eligible for live CPU vs XNNPACK certification",
        )
    }

    // --- Batch 9B: crash sentinel, certKey, revocation, multi-candidate gates ------------------

    @Test
    fun staleProbeSentinelBlacklistsCrashedProviderAcrossReloadWithoutReprobing() {
        val file = File(dir, "crash-cert.txt")
        AcceleratorCertifier.configure("crash-cert", file)
        // Simulate a process death inside the QNN HTP probe: sentinel left uncleared.
        assertTrue(
            AcceleratorCertifier.writeProbeSentinel(
                "crash-cert", "syvenu.ort", CertifiedProvider.QNN_HTP_W8A16.name,
            ),
        )
        val sentinel = File(dir, AcceleratorCertifier.PROBE_SENTINEL_FILE_NAME)
        assertTrue(sentinel.isFile, "sentinel must exist after write")

        val revoked = mutableListOf<CertificationRecord>()
        AcceleratorCertifier.revocationListener = { revoked.add(it) }

        // Next launch: configure() consumes the stale sentinel and blacklists permanently.
        AcceleratorCertifier.configure("crash-cert", file)
        assertFalse(sentinel.exists(), "stale sentinel must be removed after consumption")
        val record = AcceleratorCertifier.recordFor("crash-cert", "syvenu.ort")
        assertNotNull(record)
        assertEquals(CertifiedProvider.CPU, record.provider)
        assertEquals(AcceleratorCertifier.REASON_BLACKLISTED_CRASH, record.reason)
        assertTrue(
            AcceleratorCertifier.isBlacklisted("crash-cert", "syvenu.ort", CertifiedProvider.QNN_HTP_W8A16),
        )
        assertEquals(listOf(record), revoked, "crash blacklist must notify the revocation listener")

        // The crashed EP is never retried for this certKey, in either certification API.
        var probes = 0
        val cached = AcceleratorCertifier.certifyOrCached("crash-cert", "syvenu.ort") {
            probes++
            fastSample()
        }
        assertEquals(0, probes)
        assertEquals(record, cached)
        val multi = AcceleratorCertifier.certifyMultiCandidate(
            fingerprint = "crash-cert",
            modelKey = "syvenu.ort",
            modelClass = ModelClass.PERCEPTION,
            cpuElapsedMs = 1_000L,
            availableProviders = setOf(CertifiedProvider.QNN_HTP_W8A16),
        ) {
            probes++
            CandidateProbe(CertifiedProvider.QNN_HTP_W8A16, elapsedMs = 100L, relRmsError = 0.0)
        }
        assertEquals(0, probes)
        assertEquals(CertifiedProvider.CPU, multi.provider)

        // Blacklist + CPU record persist across a full reload.
        AcceleratorCertifier.clear()
        AcceleratorCertifier.configure("crash-cert", file)
        assertTrue(
            AcceleratorCertifier.isBlacklisted("crash-cert", "syvenu.ort", CertifiedProvider.QNN_HTP_W8A16),
        )
        assertEquals(record, AcceleratorCertifier.recordFor("crash-cert", "syvenu.ort"))
    }

    @Test
    fun cleanProbeDeletesSentinelAndInMemoryModeIsHarmless() {
        val file = File(dir, "clean-cert.txt")
        AcceleratorCertifier.configure("clean-cert", file)
        var sentinelSeenDuringProbe = false
        val record = AcceleratorCertifier.certifyOrCached("clean-cert", "syvenu.ort") {
            sentinelSeenDuringProbe = File(dir, AcceleratorCertifier.PROBE_SENTINEL_FILE_NAME).isFile
            fastSample()
        }
        assertTrue(sentinelSeenDuringProbe, "sentinel must be present while probing with storage")
        assertEquals(CertifiedProvider.CPU_XNNPACK, record.provider)
        assertFalse(
            File(dir, AcceleratorCertifier.PROBE_SENTINEL_FILE_NAME).exists(),
            "clean probe must delete the sentinel in finally",
        )
        assertFalse(
            AcceleratorCertifier.isBlacklisted("clean-cert", "syvenu.ort", CertifiedProvider.CPU_XNNPACK),
        )

        // In-memory mode (storageFile == null): sentinel writes are no-ops, never crash.
        AcceleratorCertifier.configure("memory-cert", null)
        assertNull(AcceleratorCertifier.probeSentinelFile())
        assertFalse(
            AcceleratorCertifier.writeProbeSentinel("memory-cert", "syvenu.ort", "QNN_GPU_FP16"),
        )
        AcceleratorCertifier.clearProbeSentinel()
        val memoryRecord = AcceleratorCertifier.certifyOrCached("memory-cert", "syvenu.ort") { fastSample() }
        assertEquals(CertifiedProvider.CPU_XNNPACK, memoryRecord.provider)
    }

    @Test
    fun certKeyIsDeterministicSha256AndInvalidatesOnDriverModelShaAndVersionChange() {
        val base = CertKeyInputs(
            fingerprint = "fp-1",
            socModel = "SM8635",
            glOrVulkanDriver = "gles:3.2",
            openClVersion = "3.0",
            ortVersion = "1.31.0",
            qnnVersion = "none",
            modelSha256 = "aaaa",
            appVersionCode = 170L,
        )
        val key = AcceleratorCertifier.buildCertKey(base)
        assertEquals(64, key.length)
        assertTrue(key.all { it in '0'..'9' || it in 'a'..'f' }, "certKey must be lowercase hex: $key")
        assertEquals(key, AcceleratorCertifier.buildCertKey(base.copy()))
        assertEquals(
            key,
            AcceleratorCertifier.buildCertKey(
                "fp-1", "SM8635", "gles:3.2", "3.0", "1.31.0", "none", "aaaa", 170L,
            ),
        )
        assertNotEqualsForCertKey(key, base.copy(glOrVulkanDriver = "gles:3.1"))
        assertNotEqualsForCertKey(key, base.copy(openClVersion = "2.0"))
        assertNotEqualsForCertKey(key, base.copy(ortVersion = "1.32.0"))
        assertNotEqualsForCertKey(key, base.copy(qnnVersion = "split:pkg@3"))
        assertNotEqualsForCertKey(key, base.copy(modelSha256 = "bbbb"))
        assertNotEqualsForCertKey(key, base.copy(appVersionCode = 171L))
        assertNotEqualsForCertKey(key, base.copy(fingerprint = "fp-2"))
        assertNotEqualsForCertKey(key, base.copy(socModel = "SM8650"))

        // A driver bump produces a fresh cache namespace: old decisions do not leak across.
        val file = File(dir, "certkey-cert.txt")
        AcceleratorCertifier.configure(key, file)
        AcceleratorCertifier.certify(key, "syvenu.ort", fastSample())
        val driverBumped = AcceleratorCertifier.buildCertKey(base.copy(glOrVulkanDriver = "gles:3.1"))
        AcceleratorCertifier.configure(driverBumped, file)
        assertNull(AcceleratorCertifier.recordFor(driverBumped, "syvenu.ort"))
        assertNotNull(AcceleratorCertifier.recordFor(key, "syvenu.ort"))
    }

    private fun assertNotEqualsForCertKey(expected: String, inputs: CertKeyInputs) {
        val actual = AcceleratorCertifier.buildCertKey(inputs)
        assertFalse(actual == expected, "certKey must change for $inputs")
    }

    @Test
    fun runtimeExceptionNaNAndLatencyStallRevokeToCpuWithListenerAndPersistAcrossReload() {
        val file = File(dir, "revoke-cert.txt")
        AcceleratorCertifier.configure("revoke-cert", file)
        AcceleratorCertifier.certify(
            "revoke-cert", "syvenu.ort",
            BenchmarkSample(cpuElapsedMs = 1_200L, xnnpackElapsedMs = 600L, rmsError = 1e-4),
        )
        AcceleratorCertifier.certify(
            "revoke-cert", "nirovi.ort",
            BenchmarkSample(cpuElapsedMs = 800L, xnnpackElapsedMs = 400L, rmsError = 1e-4),
        )
        AcceleratorCertifier.certify(
            "revoke-cert", "sections.ort",
            BenchmarkSample(cpuElapsedMs = 900L, xnnpackElapsedMs = 300L, rmsError = 1e-4),
        )
        val revoked = mutableListOf<CertificationRecord>()
        AcceleratorCertifier.revocationListener = { revoked.add(it) }

        // Healthy inference (incl. exactly 3x baseline) does not revoke: the rule is strictly > 3x.
        assertFalse(AcceleratorCertifier.checkRuntimeInference("syvenu.ort", elapsedMs = 600L, hasNonFinite = false))
        assertFalse(AcceleratorCertifier.checkRuntimeInference("syvenu.ort", elapsedMs = 1_800L, hasNonFinite = false))
        assertTrue(revoked.isEmpty())

        // 1) Runtime exception revokes immediately and fails closed to CPU.
        assertTrue(
            AcceleratorCertifier.checkRuntimeInference(
                "syvenu.ort", elapsedMs = 10L, hasNonFinite = false,
                exception = IllegalStateException("Hexagon SSR"),
            ),
        )
        val syvenu = AcceleratorCertifier.activeRecordFor("syvenu.ort")
        assertNotNull(syvenu)
        assertEquals(CertifiedProvider.CPU, syvenu.provider)
        assertEquals(AcceleratorCertifier.REASON_REVOKED_RUNTIME, syvenu.reason)
        assertFalse(NpuSession.useXnnpackFor("syvenu.ort"))
        assertTrue(
            AcceleratorCertifier.isBlacklisted("revoke-cert", "syvenu.ort", CertifiedProvider.CPU_XNNPACK),
        )

        // 2) NaN/Inf output revokes.
        assertTrue(AcceleratorCertifier.checkRuntimeInference("nirovi.ort", elapsedMs = 10L, hasNonFinite = true))
        assertEquals(
            AcceleratorCertifier.REASON_REVOKED_RUNTIME,
            AcceleratorCertifier.activeRecordFor("nirovi.ort")?.reason,
        )

        // 3) > 3x latency stall vs certified baseline (300ms -> 901ms) revokes; 900ms does not.
        assertFalse(AcceleratorCertifier.checkRuntimeInference("sections.ort", elapsedMs = 900L, hasNonFinite = false))
        assertTrue(AcceleratorCertifier.checkRuntimeInference("sections.ort", elapsedMs = 901L, hasNonFinite = false))
        assertEquals(
            AcceleratorCertifier.REASON_REVOKED_RUNTIME,
            AcceleratorCertifier.activeRecordFor("sections.ort")?.reason,
        )

        // Every revocation notified the listener exactly once with the CPU record.
        assertEquals(3, revoked.size)
        assertEquals(listOf("syvenu.ort", "nirovi.ort", "sections.ort"), revoked.map { it.modelKey })
        assertTrue(revoked.all { it.provider == CertifiedProvider.CPU && it.reason == "REVOKED_RUNTIME" })

        // Already-CPU records never re-revoke or re-notify.
        assertFalse(
            AcceleratorCertifier.checkRuntimeInference(
                "syvenu.ort", elapsedMs = 10L, hasNonFinite = false, exception = RuntimeException("again"),
            ),
        )
        assertEquals(3, revoked.size)

        // Revocation persists across reload: still CPU, still blacklisted, never re-probed.
        AcceleratorCertifier.clear()
        AcceleratorCertifier.configure("revoke-cert", file)
        assertEquals(syvenu, AcceleratorCertifier.activeRecordFor("syvenu.ort"))
        assertFalse(NpuSession.useXnnpackFor("syvenu.ort"))
        var probes = 0
        val cached = AcceleratorCertifier.certifyOrCached("revoke-cert", "syvenu.ort") {
            probes++
            fastSample()
        }
        assertEquals(0, probes)
        assertEquals(CertifiedProvider.CPU, cached.provider)
        assertEquals(AcceleratorCertifier.REASON_REVOKED_RUNTIME, cached.reason)
    }

    @Test
    fun multiCandidateFailsClosedWhenQnnSplitAbsentAndSelectsInStrictOrder() {
        AcceleratorCertifier.configure("multi-absent", null)
        var probes = 0
        val absent = AcceleratorCertifier.certifyMultiCandidate(
            fingerprint = "multi-absent",
            modelKey = "syvenu.ort",
            modelClass = ModelClass.PERCEPTION,
            cpuElapsedMs = 1_000L,
            availableProviders = emptySet(),
        ) {
            probes++
            CandidateProbe(it, elapsedMs = 1L, relRmsError = 0.0)
        }
        assertEquals(0, probes, "absent split must never be probed")
        assertEquals(CertifiedProvider.CPU, absent.provider)

        // XNNPACK passes perception gates and wins by order, even though QNN is faster.
        AcceleratorCertifier.configure("multi-order", null)
        val ordered = AcceleratorCertifier.certifyMultiCandidate(
            fingerprint = "multi-order",
            modelKey = "syvenu.ort",
            modelClass = ModelClass.PERCEPTION,
            cpuElapsedMs = 1_000L,
            availableProviders = setOf(
                CertifiedProvider.CPU_XNNPACK,
                CertifiedProvider.QNN_GPU_FP16,
                CertifiedProvider.QNN_HTP_W8A16,
            ),
        ) { provider ->
            when (provider) {
                CertifiedProvider.CPU_XNNPACK ->
                    CandidateProbe(provider, elapsedMs = 600L, relRmsError = 0.001, maxAbsDelta = 0.01)
                CertifiedProvider.QNN_GPU_FP16 ->
                    CandidateProbe(provider, elapsedMs = 100L, relRmsError = 0.001, maxAbsDelta = 0.01)
                else -> CandidateProbe(provider, elapsedMs = 50L, relRmsError = 0.001, maxAbsDelta = 0.01)
            }
        }
        assertEquals(CertifiedProvider.CPU_XNNPACK, ordered.provider)
        assertEquals(600L, ordered.xnnpackElapsedMs)
        assertEquals(AcceleratorCertifier.REASON_CERTIFIED_FASTER, ordered.reason)

        // XNNPACK fails parity (rel RMS 0.02 > 0.015); QNN GPU passes and is selected.
        AcceleratorCertifier.configure("multi-qnn", null)
        val qnn = AcceleratorCertifier.certifyMultiCandidate(
            fingerprint = "multi-qnn",
            modelKey = "nirovi.ort",
            modelClass = ModelClass.PERCEPTION,
            cpuElapsedMs = 1_000L,
            availableProviders = setOf(CertifiedProvider.CPU_XNNPACK, CertifiedProvider.QNN_GPU_FP16),
        ) { provider ->
            if (provider == CertifiedProvider.CPU_XNNPACK) {
                CandidateProbe(provider, elapsedMs = 200L, relRmsError = 0.02, maxAbsDelta = 0.01)
            } else {
                CandidateProbe(provider, elapsedMs = 500L, relRmsError = 0.001, maxAbsDelta = 0.01)
            }
        }
        assertEquals(CertifiedProvider.QNN_GPU_FP16, qnn.provider)
        assertEquals(500L, qnn.xnnpackElapsedMs)
        // A QNN-certified model never enables XNNPACK on the CPU open path.
        assertFalse(NpuSession.useXnnpackFor("nirovi.ort"))
    }

    @Test
    fun multiCandidateParityAndSpeedupGatesDifferByModelClass() {
        // Same candidate (rel RMS 0.010, T=0.60*T_ref): passes perception, fails stems on both gates.
        val candidate = CandidateProbe(
            CertifiedProvider.QNN_HTP_W8A16, elapsedMs = 600L, relRmsError = 0.010, maxAbsDelta = 0.01,
        )
        assertTrue(AcceleratorCertifier.candidatePassesGates(ModelClass.PERCEPTION, 1_000L, candidate))
        assertFalse(AcceleratorCertifier.candidatePassesGates(ModelClass.STEMS, 1_000L, candidate))
        assertEquals(
            AcceleratorCertifier.REASON_PARITY_GATE_FAILED,
            AcceleratorCertifier.candidateRejectionReason(ModelClass.STEMS, 1_000L, candidate),
        )

        // Speedup-only failure for stems: accurate but T=0.60*T_ref > 0.50*T_ref.
        val accurateSlow = CandidateProbe(
            CertifiedProvider.QNN_GPU_FP16, elapsedMs = 600L, relRmsError = 0.001, maxAbsDelta = 0.001,
        )
        assertTrue(AcceleratorCertifier.candidatePassesGates(ModelClass.PERCEPTION, 1_000L, accurateSlow))
        assertEquals(
            AcceleratorCertifier.REASON_SPEEDUP_GATE_FAILED,
            AcceleratorCertifier.candidateRejectionReason(ModelClass.STEMS, 1_000L, accurateSlow),
        )

        // Perception logit gate: max delta 0.06 > 0.05 rejects despite good RMS/speed.
        val logitFail = CandidateProbe(
            CertifiedProvider.QNN_GPU_FP16, elapsedMs = 100L, relRmsError = 0.001, maxAbsDelta = 0.06,
        )
        assertEquals(
            AcceleratorCertifier.REASON_PARITY_GATE_FAILED,
            AcceleratorCertifier.candidateRejectionReason(ModelClass.PERCEPTION, 1_000L, logitFail),
        )

        // End-to-end stems rejection fails closed to CPU.
        AcceleratorCertifier.configure("multi-stems", null)
        val stems = AcceleratorCertifier.certifyMultiCandidate(
            fingerprint = "multi-stems",
            modelKey = "scnet.int8.onnx",
            modelClass = ModelClass.STEMS,
            cpuElapsedMs = 1_000L,
            availableProviders = setOf(CertifiedProvider.QNN_HTP_W8A16),
        ) { candidate }
        assertEquals(CertifiedProvider.CPU, stems.provider)
        assertEquals(AcceleratorCertifier.REASON_PARITY_GATE_FAILED, stems.reason)
    }

    @Test
    fun multiCandidateWatchdogRejectsCandidatesBeyondTwoSeconds() {
        assertEquals(2_000L, AcceleratorCertifier.MAX_PROBE_MS)
        val overWatchdog = CandidateProbe(
            CertifiedProvider.QNN_GPU_FP16, elapsedMs = AcceleratorCertifier.MAX_PROBE_MS + 1L, relRmsError = 0.0,
        )
        assertEquals(
            AcceleratorCertifier.REASON_PROBE_TIMEOUT,
            AcceleratorCertifier.candidateRejectionReason(ModelClass.PERCEPTION, 10_000L, overWatchdog),
        )

        AcceleratorCertifier.configure("multi-watchdog", null)
        val record = AcceleratorCertifier.certifyMultiCandidate(
            fingerprint = "multi-watchdog",
            modelKey = "syvenu.ort",
            modelClass = ModelClass.PERCEPTION,
            cpuElapsedMs = 10_000L,
            availableProviders = setOf(CertifiedProvider.QNN_GPU_FP16),
        ) { overWatchdog }
        assertEquals(CertifiedProvider.CPU, record.provider)
        assertEquals(AcceleratorCertifier.REASON_PROBE_TIMEOUT, record.reason)

        // Legacy certify path enforces the same watchdog (existing assertion family).
        val legacy = AcceleratorCertifier.certify(
            "multi-watchdog", "other.ort",
            BenchmarkSample(cpuElapsedMs = 10_000L, xnnpackElapsedMs = AcceleratorCertifier.MAX_PROBE_MS + 1L, rmsError = 1e-4),
        )
        assertEquals(CertifiedProvider.CPU, legacy.provider)
        assertEquals(AcceleratorCertifier.REASON_PROBE_TIMEOUT, legacy.reason)
    }

    @Test
    fun relativeRmsAndMaxDeltaHelpersMatchKnownValues() {
        val reference = floatArrayOf(1f, 2f, 3f, 4f)
        val identical = AcceleratorCertifier.computeRelRmsError(reference, reference.copyOf())
        assertEquals(0.0, identical.first)
        assertTrue(identical.second)
        val shifted = AcceleratorCertifier.computeRelRmsError(reference, floatArrayOf(1f, 2f, 3f, 5f))
        // abs RMS = 0.5; ref RMS = sqrt(7.5) ~= 2.7386; rel ~= 0.18257.
        assertEquals(0.5 / sqrt(7.5), shifted.first, 1e-9)
        assertTrue(shifted.second)
        assertEquals(1.0, AcceleratorCertifier.computeMaxAbsDelta(reference, floatArrayOf(1f, 2f, 3f, 5f)), 1e-9)
        val nonFinite = AcceleratorCertifier.computeRelRmsError(reference, floatArrayOf(1f, Float.NaN, 3f, 4f))
        assertFalse(nonFinite.second)
    }
}
