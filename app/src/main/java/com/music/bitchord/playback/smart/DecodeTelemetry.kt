package com.music.bitchord.playback.smart

import com.music.bitchord.playback.AutomixTelemetry

/** Observes a decode; it never decides eligibility, fallback, aborts or sample placement. */
internal class DecodeTelemetry(
    private val trackId: String?,
    private val kind: String,
    private val startSeconds: Double,
    private val endSeconds: Double,
    private val clock: () -> Long = System::nanoTime,
    private val emit: (Map<String, Any?>) -> Unit = { AutomixTelemetry.event("analysis.decode", it) },
) {
    internal class Attempt(val backend: String, val selectionReason: String, val startedNs: Long) {
        var reason = "decode_error"
        var outcome = "failed"
        var frames = 0L
        var elapsedMs = 0L
    }

    private val attempts = ArrayList<Attempt>(2)
    private var selected: Attempt? = null
    private var returned = false

    fun begin(backend: String, selectionReason: String): Attempt =
        Attempt(backend, selectionReason, clock()).also { attempts += it }

    fun ended(attempt: Attempt) {
        attempt.elapsedMs = (clock() - attempt.startedNs).coerceAtLeast(0L) / 1_000_000L
    }

    fun selected(attempt: Attempt) { selected = attempt }
    fun returnedPcm() { returned = true }

    /** `returned_pcm` describes this decoder's return boundary, not analysis publication. */
    fun finish() {
        for (attempt in attempts) {
            val hasReturnedPcm = returned && selected === attempt && attempt.outcome == "decoded" && attempt.frames > 0L
            val discarded = attempt.outcome == "decoded" && !hasReturnedPcm
            // Never let diagnostics replace a decode result or exception.
            runCatching {
                emit(mapOf(
                    "trackId" to trackId,
                    "kind" to kind,
                    "startSec" to startSeconds.takeIf { it.isFinite() },
                    "endSec" to endSeconds.takeIf { it.isFinite() },
                    "backend" to attempt.backend,
                    "boundary" to "decoder_return",
                    "selectionReason" to attempt.selectionReason,
                    "outcome" to when {
                        hasReturnedPcm -> "returned_pcm"
                        discarded -> "discarded"
                        else -> attempt.outcome
                    },
                    "reason" to when {
                        discarded && attempt.frames == 0L -> "no_usable_pcm"
                        discarded -> "alignment_rejected"
                        else -> attempt.reason
                    },
                    "frames" to attempt.frames,
                    "elapsedMs" to attempt.elapsedMs,
                ))
            }
        }
    }
}
