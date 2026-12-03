package com.music.bitchord.playback.smart.structure

import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * vc108 Wave 1-C: synthetic-song tests for the phrase-role classifier and the
 * anti-butchering integrity window. Every track is generated with a fixed
 * seed, a 120 BPM grid and explicit section content, so the classifier's
 * decisions are reproducible.
 */
class TrackStructureAnalyzerTest {

    private val sampleRate = 22_050
    private val beatMs = 500L
    private val barMs = 2_000L

    private fun pcmOf(seconds: Double): FloatArray = FloatArray((sampleRate * seconds).toInt())

    private fun addKick(pcm: FloatArray, fromMs: Long, toMs: Long, amp: Double = 0.8, gain: Double = 1.0) {
        val from = ((fromMs * sampleRate) / 1000L).toInt()
        val to = ((toMs * sampleRate) / 1000L).toInt().coerceAtMost(pcm.size)
        var t = fromMs
        while (t < toMs) {
            val start = from + ((t - fromMs) * sampleRate / 1000L).toInt()
            val length = (0.25 * sampleRate).toInt()
            for (i in 0 until length) {
                val idx = start + i
                if (idx >= pcm.size) break
                val decay = exp(-18.0 * (i.toDouble() / length))
                pcm[idx] += (amp * gain * decay * sin(2.0 * PI * 50.0 * idx / sampleRate)).toFloat()
            }
            t += beatMs
        }
    }

    private fun addHats(pcm: FloatArray, fromMs: Long, toMs: Long, amp: Double = 0.18, gain: Double = 1.0) {
        val random = Random(42)
        var t = fromMs
        while (t < toMs) {
            val start = ((t * sampleRate) / 1000L).toInt()
            val length = (0.05 * sampleRate).toInt()
            for (i in 0 until length) {
                val idx = start + i
                if (idx >= pcm.size) break
                val decay = exp(-60.0 * (i.toDouble() / length))
                pcm[idx] += (amp * gain * decay * (random.nextDouble() * 2.0 - 1.0)).toFloat()
            }
            t += 250L
        }
    }

    private fun addChord(pcm: FloatArray, fromMs: Long, toMs: Long, freqs: List<Double>, amp: Double = 0.22, gain: Double = 1.0) {
        val from = ((fromMs * sampleRate) / 1000L).toInt()
        val to = ((toMs * sampleRate) / 1000L).toInt().coerceAtMost(pcm.size)
        for (i in from until to) {
            var sum = 0.0
            for (f in freqs) sum += amp * gain * sin(2.0 * PI * f * i / sampleRate)
            pcm[i] += (sum / freqs.size).toFloat()
        }
    }

    private fun beatsOf(durationMs: Long): List<Long> =
        (0L until durationMs step beatMs).toList()

    private fun downbeatsOf(durationMs: Long): List<Long> =
        (0L until durationMs step barMs).toList()

    private fun vocalCurve(durationMs: Long, voiced: List<LongRange>): FloatArray {
        val frames = (durationMs / 20L).toInt()
        return FloatArray(frames) { i ->
            val ms = i * 20L
            if (voiced.any { ms in it }) 0.85f else 0.02f
        }
    }

    /**
     * A 3:30 club song: 8 s of silence, a 16 s sparse intro, a sung verse, an
     * instrumental drop at full energy, a sung chorus, then a 20 s outro that
     * falls monotonically by more than 6 dB.
     */
    private fun threeMinuteThirtyTrack(): Pair<FloatArray, FloatArray> {
        val durationMs = 210_000L
        val pcm = pcmOf(durationMs / 1000.0)
        // Sparse intro: quiet hats only.
        addHats(pcm, 8_000L, 24_000L, amp = 0.1)
        // Verse: kick + hats + chords, vocals on top.
        addKick(pcm, 24_000L, 80_000L, amp = 0.55)
        addHats(pcm, 24_000L, 80_000L, amp = 0.15)
        addChord(pcm, 24_000L, 80_000L, listOf(130.81, 164.81, 196.0)) // C major
        // Drop: kick + hats + sub bass at maximum energy, no vocals.
        addKick(pcm, 80_000L, 130_000L, amp = 0.9)
        addHats(pcm, 80_000L, 130_000L, amp = 0.22)
        addChord(pcm, 80_000L, 130_000L, listOf(65.41, 98.0, 130.81), amp = 0.3)
        // Chorus: same energy as the verse build, vocals back.
        addKick(pcm, 130_000L, 190_000L, amp = 0.75)
        addHats(pcm, 130_000L, 190_000L, amp = 0.2)
        addChord(pcm, 130_000L, 190_000L, listOf(130.81, 164.81, 196.0))
        // Outro: starts 7 dB under the chorus and falls a further ~1 dB/bar.
        for (bar in 0 until 10) {
            val fromMs = 190_000L + bar * barMs
            val gain = Math.pow(10.0, -(17.0 + bar) / 20.0)
            addKick(pcm, fromMs, fromMs + barMs, gain = gain)
            addHats(pcm, fromMs, fromMs + barMs, gain = gain)
        }
        val vocal = vocalCurve(
            durationMs,
            listOf(24_000L until 80_000L, 130_000L until 190_000L),
        )
        return pcm to vocal
    }

    @Test
    fun decayingOutroIsClassifiedOutroFading() {
        val (pcm, vocal) = threeMinuteThirtyTrack()
        val result = TrackStructureAnalyzer().analyze(
            TrackStructureRequest(
                pcm = pcm,
                sampleRate = sampleRate,
                durationMs = 210_000L,
                bpm = 120.0,
                beatsMs = beatsOf(210_000L),
                downbeatsMs = downbeatsOf(210_000L),
                beatsPerBar = 4,
                vocalPresence50fps = vocal,
            ),
        )
        assertTrue(result.phraseSpans.isNotEmpty(), "no spans classified")
        val fade = result.phraseSpans.lastOrNull { it.role == DjPhraseRole.OUTRO_FADING }
        assertTrue(fade != null, "roles were ${result.phraseSpans.map { it.role }}")
        assertTrue(fade.startMs >= 185_000L, "fade started at ${fade.startMs}")
        assertTrue(fade.endMs >= 200_000L, "fade ended at ${fade.endMs}")
        // Leading silence is its own span.
        assertEquals(DjPhraseRole.DEAD_SILENCE, result.phraseSpans.first().role)
    }

    @Test
    fun minSafeExitRespectsTheSixtyFivePercentFloorOnAThreeThirtyTrack() {
        val (pcm, vocal) = threeMinuteThirtyTrack()
        val result = TrackStructureAnalyzer().analyze(
            TrackStructureRequest(
                pcm = pcm,
                sampleRate = sampleRate,
                durationMs = 210_000L,
                bpm = 120.0,
                beatsMs = beatsOf(210_000L),
                downbeatsMs = downbeatsOf(210_000L),
                vocalPresence50fps = vocal,
            ),
        )
        // 65% of 3:30 = 136.5 s: a normal song is never exited before that.
        assertTrue(result.minSafeExitMs >= 136_500L, "minSafeExitMs was ${result.minSafeExitMs}")
        assertTrue(result.minSafeExitMs <= 210_000L)
        // The final chorus/drop still completes: the floor does not cut through
        // the last peak span.
        val lastPeakEnd = result.phraseSpans
            .filter { it.role == DjPhraseRole.CHORUS_VOCAL || it.role == DjPhraseRole.DROP_PEAK }
            .maxOfOrNull { it.endMs } ?: 0L
        assertTrue(result.minSafeExitMs >= lastPeakEnd, "exit ${result.minSafeExitMs} before final peak end $lastPeakEnd")
    }

    @Test
    fun aLongBareDjLoopIntroIsSkippedForCueIn() {
        val durationMs = 96_000L
        val pcm = pcmOf(durationMs / 1000.0)
        // 32 s of bare DJ beat-loop: quiet kick + hats, atonal, no vocals.
        addKick(pcm, 0L, 32_000L, amp = 0.35)
        addHats(pcm, 0L, 32_000L, amp = 0.1)
        // Then real music from a phrase boundary: louder kick, chords, vocals.
        addKick(pcm, 32_000L, 96_000L, amp = 0.8)
        addHats(pcm, 32_000L, 96_000L, amp = 0.22)
        addChord(pcm, 32_000L, 96_000L, listOf(130.81, 164.81, 196.0), amp = 0.3)
        val vocal = vocalCurve(durationMs, listOf(32_000L until 96_000L))
        val result = TrackStructureAnalyzer().analyze(
            TrackStructureRequest(
                pcm = pcm,
                sampleRate = sampleRate,
                durationMs = durationMs,
                bpm = 120.0,
                beatsMs = beatsOf(durationMs),
                downbeatsMs = downbeatsOf(durationMs),
                vocalPresence50fps = vocal,
            ),
        )
        assertTrue(result.recommendedCueInMs >= 28_000L, "cue-in ${result.recommendedCueInMs} did not skip the bare loop")
        assertTrue(result.recommendedCueInMs < 96_000L)
    }

    @Test
    fun anOpeningVerseIsNeverSkippedForCueIn() {
        val durationMs = 60_000L
        val pcm = pcmOf(durationMs / 1000.0)
        // Music with vocals from bar 0: the opening verse must stay.
        addKick(pcm, 0L, 60_000L, amp = 0.7)
        addHats(pcm, 0L, 60_000L, amp = 0.2)
        addChord(pcm, 0L, 60_000L, listOf(130.81, 164.81, 196.0))
        val vocal = vocalCurve(durationMs, listOf(0L until 60_000L))
        val result = TrackStructureAnalyzer().analyze(
            TrackStructureRequest(
                pcm = pcm,
                sampleRate = sampleRate,
                durationMs = durationMs,
                bpm = 120.0,
                beatsMs = beatsOf(durationMs),
                downbeatsMs = downbeatsOf(durationMs),
                vocalPresence50fps = vocal,
            ),
        )
        assertTrue(result.recommendedCueInMs <= 4_000L, "cue-in ${result.recommendedCueInMs} skipped the opening verse")
    }

    @Test
    fun earnedDropSwapOverrideRelaxesOnlyThePercentageFloor() {
        val (pcm, vocal) = threeMinuteThirtyTrack()
        fun analyze(override: Boolean) = TrackStructureAnalyzer().analyze(
            TrackStructureRequest(
                pcm = pcm,
                sampleRate = sampleRate,
                durationMs = 210_000L,
                bpm = 120.0,
                beatsMs = beatsOf(210_000L),
                downbeatsMs = downbeatsOf(210_000L),
                vocalPresence50fps = vocal,
                earnedDropSwapOverride = override,
            ),
        )
        val plain = analyze(false)
        val override = analyze(true)
        assertTrue(override.minSafeExitMs <= plain.minSafeExitMs)
        // Chorus/drop completion is still protected under the override.
        val lastPeakEnd = override.phraseSpans
            .filter { it.role == DjPhraseRole.CHORUS_VOCAL || it.role == DjPhraseRole.DROP_PEAK }
            .maxOfOrNull { it.endMs } ?: 0L
        assertTrue(override.minSafeExitMs >= lastPeakEnd)
    }
}
