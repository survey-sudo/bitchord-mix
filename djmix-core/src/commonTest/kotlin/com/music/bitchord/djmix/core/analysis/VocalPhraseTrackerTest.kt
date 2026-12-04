package com.music.bitchord.djmix.core.analysis

import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VocalPhraseTrackerTest {

    private val sampleRate = 44_100

    // ---- 1. signal-gated calibrated envelope -------------------------------

    @Test
    fun digitalSilenceWithFakeSyvenuFloorMapsStrictlyToZero() {
        // The historical bug: syvenu.ort outputs ~0.28 on digital silence.
        val midBandDb = VocalPhraseTracker.midBandRmsDb(FloatArray(sampleRate * 4), sampleRate)
        assertTrue(midBandDb.isNotEmpty())
        assertTrue(midBandDb.all { it <= VocalPhraseTracker.SILENCE_GATE_DBFS })

        val fakePresence = FloatArray(midBandDb.size) { 0.28f }
        val calibrated = VocalPhraseTracker.calibrateVocalPresence(fakePresence, midBandDb)
        assertEquals(fakePresence.size, calibrated.size)
        // Strictly 0.0f: no frame may keep the model's silence floor.
        assertTrue(calibrated.all { it == 0.0f })
    }

    @Test
    fun activeMusicFramesAreRescaledAgainstTheNoiseFloorBaseline() {
        val presence = FloatArray(400) { i ->
            when {
                i < 100 -> 0.25f       // instrumental baseline under active music
                i < 300 -> 0.85f       // sung
                else -> 0.95f
            }
        }
        val midBandDb = FloatArray(presence.size) { -30f } // active music everywhere
        val calibrated = VocalPhraseTracker.calibrateVocalPresence(presence, midBandDb)
        // Baseline frames drop toward 0, sung frames rise, all inside [0, 1].
        assertTrue(calibrated[0] < 0.1f, "baseline frame read ${calibrated[0]}")
        assertTrue(calibrated[250] > 0.7f, "sung frame read ${calibrated[250]}")
        assertTrue(calibrated.all { it in 0f..1f })
    }

    @Test
    fun framesBelowTheGateStayZeroEvenInsideActiveMusic() {
        // Active music for the first second (mixed presence: floor-noise frames
        // plus strongly sung frames), then a drop to -60 dBFS which gates hard.
        val presence = FloatArray(100) { i ->
            when {
                i >= 50 -> 0.9f
                i % 10 == 0 -> 0.4f
                i % 10 == 1 -> 0.6f
                else -> 0.95f
            }
        }
        val midBandDb = FloatArray(100) { i -> if (i < 50) -30f else -60f }
        val calibrated = VocalPhraseTracker.calibrateVocalPresence(presence, midBandDb)
        // Frames well above the track's noise floor stay clearly vocal.
        for (i in 0 until 50) {
            if (presence[i] > 0.9f) assertTrue(calibrated[i] > 0.5f, "frame $i read ${calibrated[i]}")
        }
        assertTrue(calibrated.drop(50).all { it == 0.0f })
    }

    // ---- 2. stem-truth VMR envelope ------------------------------------------

    @Test
    fun stemVmrEnvelopeMarksExactVocalSpansAndSilence() {
        // 6 s of "mix"; a vocal stem that only sounds over 1.0-3.0 s.
        val seconds = 6
        val n = sampleRate * seconds
        val mix = FloatArray(n) { i -> (0.3 * sin(2.0 * PI * 220.0 * i / sampleRate)).toFloat() }
        val vocal = FloatArray(n) { i ->
            if (i in sampleRate until 2 * sampleRate) {
                (0.3 * sin(2.0 * PI * 440.0 * i / sampleRate)).toFloat()
            } else {
                0f
            }
        }
        val envelope = VocalPhraseTracker.computeStemVmrEnvelope(vocal, mix, sampleRate)
        val spans = envelope.activeSpans()
        assertTrue(spans.isNotEmpty(), "expected at least one active span")
        val span = spans.first()
        // Exact millisecond truth: within ±40 ms of the true 1000..2000 ms window.
        assertTrue(span.startMs in 960L..1040L, "span start ${span.startMs}")
        assertTrue(span.endMs in 1960L..2040L, "span end ${span.endMs}")
        // Digital silence in the stem reads as zero activation.
        assertTrue(envelope.activation.take(45).all { it == 0f })
    }

    // ---- 3. LRC parsing ---------------------------------------------------------

    @Test
    fun lrcParserExtractsLineSpansMetadataAndOffsets() {
        val lrc = """
            [ti:Test Song]
            [ar:Test Artist]
            [offset:250]
            [00:10.00]First line of the song
            [00:14.50][01:05.00]Repeated hook
            [01:10.25]
            [01:12]Final line
        """.trimIndent()
        val spans = VocalPhraseTracker.parseLrcPhraseSpans(lrc, trackDurationMs = 90_000L)
        // Offset +250 ms applies; empty line is an instrumental gap (no span);
        // the repeated line yields two spans; the last span runs to the duration.
        assertEquals(
            listOf(
                LyricPhraseSpan(10_250L, 14_750L),
                LyricPhraseSpan(14_750L, 65_250L),
                LyricPhraseSpan(65_250L, 72_250L),
                LyricPhraseSpan(72_250L, 90_000L),
            ),
            spans,
        )
    }

    @Test
    fun lrcParserToleratesBlankAndMalformedInput() {
        assertTrue(VocalPhraseTracker.parseLrcPhraseSpans("", 100L).isEmpty())
        assertTrue(VocalPhraseTracker.parseLrcPhraseSpans("no timestamps here", 100L).isEmpty())
    }

    // ---- 4. phrase-end resolution ----------------------------------------------

    @Test
    fun midWordExitIsBlockedAndFinishIsLineEndPlusBreathTail() {
        val lyricSpans = listOf(LyricPhraseSpan(10_000L, 14_000L))
        val presence = FloatArray(1_000) { i -> if (i in 500 until 700) 0.9f else 0.05f } // 0-20 s at 50 fps
        val resolution = VocalPhraseTracker.resolveVocalPhraseFinishMs(
            exitMs = 12_000L,
            lyricSpans = lyricSpans,
            vocalPresence50fps = presence.toList(),
            barMs = 2_000L,
        )
        assertTrue(resolution.exitBlocked)
        assertEquals(14_000L + VocalPhraseTracker.BREATH_TAIL_MS, resolution.phraseFinishMs)
        // A clean boundary (16 s = bar 8) is in reach within ±4 bars: shift there.
        assertEquals(PhraseExitAdvice.SHIFT_TO_PHRASE_BOUNDARY, resolution.advice)
        assertEquals(16_000L, resolution.nextCleanBoundaryMs)
    }

    @Test
    fun exitAfterTheLineEndIsClean() {
        val lyricSpans = listOf(LyricPhraseSpan(10_000L, 14_000L))
        val presence = FloatArray(1_000) { i -> if (i in 500 until 700) 0.9f else 0.05f }
        val resolution = VocalPhraseTracker.resolveVocalPhraseFinishMs(
            exitMs = 16_000L,
            lyricSpans = lyricSpans,
            vocalPresence50fps = presence.toList(),
        )
        assertTrue(!resolution.exitBlocked)
        assertEquals(null, resolution.phraseFinishMs)
        assertEquals(PhraseExitAdvice.EXIT_AS_PLANNED, resolution.advice)
    }

    @Test
    fun blockedExitWithNoBoundaryInReachAdvisesGracefulRelease() {
        val lyricSpans = listOf(LyricPhraseSpan(10_000L, 14_000L))
        val presence = FloatArray(1_000) { i -> if (i >= 500) 0.9f else 0.05f }
        val resolution = VocalPhraseTracker.resolveVocalPhraseFinishMs(
            exitMs = 12_000L,
            lyricSpans = lyricSpans,
            vocalPresence50fps = presence.toList(),
            barMs = 2_000L,
            // Nearest supplied boundary is far beyond the ±4-bar search window.
            phraseBoundariesMs = listOf(14_350L + 4 * 2_000L + 1L, 30_000L),
        )
        assertTrue(resolution.exitBlocked)
        assertEquals(PhraseExitAdvice.GRACEFUL_RELEASE_V2, resolution.advice)
    }

    @Test
    fun breathPocketsCatchFortyMillisecondGapsAndWordSpansDoNotCutMidWord() {
        val n = sampleRate
        val vocal = FloatArray(n) { i ->
            val ms = i * 1000L / sampleRate
            val singing = ms < 400L || ms >= 480L
            if (singing) (0.4 * sin(2.0 * PI * 1_000.0 * i / sampleRate)).toFloat() else 0f
        }
        val pockets = VocalPhraseTracker.detectBreathPockets(vocal, sampleRate)
        assertTrue(pockets.any { it.durationMs >= 40L && it.startMs in 360L..460L }, pockets.toString())

        val words = VocalPhraseTracker.phraseSpansFromWords(listOf(1_000L to 1_400L, 1_400L to 1_900L))
        val breath = listOf(TimeRangeMs(1_900L, 2_000L))
        val cut = VocalPhraseTracker.resolveVocalPhraseFinishMs(
            exitMs = 1_600L,
            lyricSpans = words,
            breathPocketsMs = breath,
        )
        assertTrue(cut.exitBlocked)
        assertEquals(1_900L, cut.phraseFinishMs)
        assertTrue(words.none { span -> cut.phraseFinishMs!! > span.startMs && cut.phraseFinishMs!! < span.endMs })

        val lrc = "[00:01.00]one two\n[00:01.40]three"
        val lines = VocalPhraseTracker.parseLrcPhraseSpans(lrc, trackDurationMs = 3_000L)
        assertEquals(1_000L, lines[0].startMs)
        assertEquals(1_400L, lines[0].endMs)
        assertTrue(!lines[0].contains(1_400L))
    }
}
