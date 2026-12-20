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
        AcceleratorCertifier.clear()
        AcceleratorCertifier.configure("", null)
    }

    @AfterTest
    fun tearDown() {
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
}
