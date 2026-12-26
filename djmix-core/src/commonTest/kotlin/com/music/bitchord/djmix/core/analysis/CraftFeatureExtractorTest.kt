package com.music.bitchord.djmix.core.analysis

import com.music.bitchord.djmix.core.contracts.PayoffKind
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CraftFeatureExtractorTest {

    private val rate = 22_050
    private val barSamples = 2 * rate // 120 BPM
    private val chords = listOf(
        listOf(261.6, 329.6, 392.0), listOf(349.2, 440.0, 523.3), listOf(392.0, 493.9, 587.3),
        listOf(220.0, 261.6, 329.6), listOf(293.7, 370.0, 440.0), listOf(329.6, 415.3, 493.9),
    )

    private class Bar(val chord: Int, val kick: Double, val hats: Double, val pad: Double = 1.0)

    private fun render(bars: List<Bar>): FloatArray {
        val pcm = FloatArray(bars.size * barSamples)
        var seed = 1
        var last = 0.0
        for ((bar, spec) in bars.withIndex()) for (i in 0 until barSamples) {
            val t = (bar * barSamples + i) / rate.toDouble()
            var x = 0.0
            for (f in chords[spec.chord % chords.size]) x += spec.pad * .08 * sin(2 * PI * f * t)
            x += spec.kick * exp(-(i % (rate / 2)) / (.05 * rate)) * sin(2 * PI * 55 * t)
            seed = seed * 1664525 + 1013904223
            val in16 = i % (rate / 8)
            // High-passed noise burst: a hat has no bass.
            val noise = (seed ushr 8) / 8388608.0 - 1.0
            if (in16 < rate / 100) x += spec.hats * (noise - last) * (1.0 - in16 / (rate / 100.0))
            last = noise
            pcm[bar * barSamples + i] = x.toFloat()
        }
        return pcm
    }

    private fun extract(
        pcm: FloatArray, vocal: FloatArray = FloatArray(0), marks: List<CraftFeatureExtractor.Mark> = emptyList(),
        beatsPerBar: Int = 4, frames: CraftFeatureExtractor.BandFrames? = null,
    ) = CraftFeatureExtractor.extract(
        pcm, rate, beatsMs = (0 until pcm.size / (rate / 2)).map { it * 500L },
        downbeatsMs = (0 until pcm.size / barSamples).map { it * 2000L },
        beatsPerBar = beatsPerBar, perBeatChroma = emptyList(), vocal50 = vocal, marks = marks, frames = frames,
    )

    @Test
    fun suppliedFramesGiveIdenticalFeatures() {
        val song = List(32) { bar -> Bar(chord = bar / 4, kick = if (bar >= 16) .6 else .1, hats = .2) }
        val pcm = render(song)
        val computed = assertNotNull(extract(pcm))
        val supplied = assertNotNull(extract(pcm, frames = CraftFeatureExtractor.computeBandFrames(pcm, rate)))
        assertEquals(computed, supplied)
    }

    @Test
    fun storedFramesRoundTripIdentical() {
        val song = List(32) { bar -> Bar(chord = bar / 4, kick = if (bar >= 16) .6 else .1, hats = .2) }
        val pcm = render(song)
        val computed = assertNotNull(extract(pcm))
        val frames = CraftFeatureExtractor.computeBandFrames(pcm, rate)
        val sentinel = if (computed.percussive == 1f) 0f else 1f
        val live = CraftFeatureExtractor.BandFrames(
            frames.size, frames.ms, frames.ssq, frames.flux, nativePercussiveShare = sentinel,
        )
        assertEquals(sentinel, assertNotNull(extract(pcm, frames = live)).percussive)
        val stored = live.toV3().toBandFrames()
        assertNull(stored.nativePercussiveShare)
        assertTrue(frames.ms.contentEquals(stored.ms))
        assertTrue(frames.ssq.contentEquals(stored.ssq))
        assertTrue(frames.flux.contentEquals(stored.flux))
        assertEquals(computed, assertNotNull(extract(pcm, frames = stored)))
    }

    /** Third-difference groove envelope, replicated bit-for-bit from the extractor. */
    private fun grooveEnvOf(pcm: FloatArray): FloatArray {
        val block = CraftFeatureExtractor.grooveBlockSize(rate)
        val count = pcm.size / block
        val env = FloatArray(count)
        var x1 = 0f; var x2 = 0f; var x3 = 0f
        for (b in 0 until count) {
            var acc = 0f
            for (i in b * block until (b + 1) * block) {
                val x = pcm[i]
                val y = x - 3f * x1 + 3f * x2 - x3
                acc += y * y
                x3 = x2; x2 = x1; x1 = x
            }
            env[b] = sqrt(acc / block)
        }
        return env
    }

    @Test
    fun storedRefreshEqualsFreshExtraction() {
        val song = List(32) { bar -> Bar(chord = bar / 4, kick = if (bar >= 16) .6 else .1, hats = .2) }
        val pcm = render(song)
        val beatsMs = (0 until pcm.size / (rate / 2)).map { it * 500L }
        val downs = (0 until pcm.size / barSamples).map { it * 2000L }
        val computed = CraftFeatureExtractor.computeBandFrames(pcm, rate)
        val frames = CraftFeatureExtractor.BandFrames(
            computed.size, computed.ms, computed.ssq, computed.flux, grooveEnv = grooveEnvOf(pcm),
        )
        val chroma = PerBeatFeatures.perBeatChroma(pcm, rate, beatsMs).map { it.toList() }
        val fresh = assertNotNull(extract(pcm))
        val stored = assertNotNull(
            CraftFeatureExtractor.extractStored(
                pcm.size * 1000L / rate, rate, beatsMs, downs, 4, chroma, FloatArray(0), emptyList(), frames,
            )
        )
        assertEquals(fresh, stored)
        // Missing stored chroma refuses (caller falls back to full re-analysis).
        assertNull(
            CraftFeatureExtractor.extractStored(
                pcm.size * 1000L / rate, rate, beatsMs, downs, 4, emptyList(), FloatArray(0), emptyList(), frames,
            )
        )
    }

    @Test
    fun storedRefreshWithoutGrooveEnvStillFindsLoops() {
        val song = List(32) { bar -> Bar(chord = bar / 4, kick = if (bar >= 16) .6 else .1, hats = .2) }
        val pcm = render(song)
        val beatsMs = (0 until pcm.size / (rate / 2)).map { it * 500L }
        val downs = (0 until pcm.size / barSamples).map { it * 2000L }
        val computed = CraftFeatureExtractor.computeBandFrames(pcm, rate)
        val chroma = PerBeatFeatures.perBeatChroma(pcm, rate, beatsMs).map { it.toList() }
        val fresh = assertNotNull(extract(pcm))
        val stored = assertNotNull(
            CraftFeatureExtractor.extractStored(
                pcm.size * 1000L / rate, rate, beatsMs, downs, 4, chroma, FloatArray(0), emptyList(), computed,
            )
        )
        assertEquals(fresh.loops, stored.loops)
    }

    @Test
    fun malformedStoredFramesRejected() {
        val bad = com.music.bitchord.djmix.core.contracts.CraftBandFramesV3(
            frameSize = 1024, bands = 17, msB64 = "!!!not-base64!!!", ssqB64 = "", fluxB64 = "",
        )
        kotlin.test.assertFailsWith<IllegalArgumentException> { bad.toBandFrames() }
    }

    @Test
    fun mismatchedFramesAreIgnored() {
        val song = List(32) { bar -> Bar(chord = bar / 4, kick = .3, hats = .2) }
        val pcm = render(song)
        val computed = assertNotNull(extract(pcm))
        val bogus = CraftFeatureExtractor.BandFrames(
            512, FloatArray(3), FloatArray(1), FloatArray(1),
            nativePercussiveShare = if (computed.percussive == 1f) 0f else 1f,
        )
        assertEquals(computed, assertNotNull(extract(pcm, frames = bogus)))
    }

    @Test
    fun phrasePhaseAndDropLandOnTheBarLine() {
        // Chords change every four bars from bar 2; the pads thin out and the hats rise for eight bars, then the bass lands on bar 18 for sixteen bars.
        val song = List(64) { bar ->
            Bar(
                chord = (bar + 2) / 4,
                kick = if (bar in 18..33) .6 else 0.0,
                pad = if (bar in 10..17) .25 else 1.0,
                hats = when { bar < 2 -> 0.0; bar < 10 -> .05; bar < 18 -> .05 + (bar - 10) * .05; bar < 34 -> .4; else -> .1 },
            )
        }
        val craft = assertNotNull(extract(render(song), marks = listOf(CraftFeatureExtractor.Mark(36_000, CraftFeatureExtractor.Hint.DROP))))
        assertEquals(64, craft.bars)
        assertEquals(2, craft.phraseOffset)
        assertEquals(2, craft.phraseOffset8)
        assertTrue(craft.phraseConfidence > 0f)
        val drop = craft.payoffs.single { it.kind == PayoffKind.DROP }
        assertEquals(18, drop.bar)
        assertEquals(36_000L, drop.timeMs)
    }

    /** The bass comes back in full at the heard drop with no build before it (TIWYCF on the phone: +11.8 dB, score .43). */
    @Test
    fun theFullBassReturnAtAHeardDropIsADropWithoutABuild() {
        val drop = 16
        fun song(before: Double, after: Double, pad: Double = 1.0) = List(48) { bar ->
            // Hits just as hard elsewhere in the song, so the landing's own hit does not stand out.
            Bar(chord = bar / 4, kick = if (bar < drop) before else after, hats = if (bar < drop) .4 else .2,
                pad = if (bar < drop) pad else 1.0)
        }
        fun landing(pcm: FloatArray, heard: Boolean = true) = assertNotNull(extract(pcm,
            marks = if (heard) listOf(CraftFeatureExtractor.Mark(drop * 2_000L, CraftFeatureExtractor.Hint.DROP)) else emptyList()))
        val found = landing(render(song(.12, .6)))
        println("BASSDROP " + found.payoff[drop] + " " + found.payoffs + " rms " + found.rmsDb.subList(12, 20) + " sub " + found.subDb.subList(12, 20))
        assertTrue(found.payoff[drop] < .45f, "the score alone refuses it: ${found.payoff[drop]}")
        assertEquals(drop, found.payoffs.single { it.kind == PayoffKind.DROP }.bar)
        fun refused(craft: com.music.bitchord.djmix.core.contracts.CraftFeaturesV1, why: String) =
            assertTrue(craft.payoffs.none { it.kind == PayoffKind.DROP }, "$why: ${craft.payoffs}")
        refused(landing(render(song(.12, .6)), heard = false), "nobody heard a drop there")
        refused(landing(render(song(.3, .6))), "half the bass was already there")
        refused(landing(render(song(.6, .6))), "the bass never left")
        refused(landing(render(song(.12, .6, pad = 2.6))), "the song gets no louder")
    }

    /** Bass out for one bar, then the slam: a landing for two songs together, never proof of a real build. */
    @Test
    fun aOneBarBassBreakBeforeTheHeardDropStaysADropWithoutARise() {
        val drop = 17
        fun song(broken: Boolean) = List(36) { bar ->
            val gap = broken && bar == drop - 1
            Bar(chord = bar / 4, kick = if (gap) .002 else .6, hats = if (gap) .02 else .2, pad = if (gap) .3 else 1.0)
        }
        fun drops(broken: Boolean, heard: Boolean) = assertNotNull(extract(render(song(broken)),
            marks = if (heard) listOf(CraftFeatureExtractor.Mark(drop * 2_000L, CraftFeatureExtractor.Hint.DROP)) else emptyList()))
            .payoffs.filter { it.kind == PayoffKind.DROP }

        val found = drops(broken = true, heard = true).single()
        assertEquals(drop, found.bar)
        assertTrue(found.subRiseDb < 5.6f, "the level only returns to where it was: ${found.subRiseDb} dB")
        // Without the break nothing slams back, and without the section model's drop a gap is just a gap.
        assertEquals(emptyList(), drops(broken = false, heard = true))
        assertEquals(emptyList(), drops(broken = true, heard = false))
    }

    @Test
    fun aVoiceCrossingTheBarLineKillsThatLoop() {
        // A quiet half, then a steady groove that repeats exactly: every start in the loud half is a fair loop.
        val song = List(48) { bar -> Bar(chord = 0, kick = if (bar >= 24) .5 else 0.0, hats = if (bar >= 24) .2 else .02) }
        val pcm = render(song)
        val free = assertNotNull(extract(pcm)).loops
        assertTrue(free.isNotEmpty())
        val best = free.first()
        val vocal = FloatArray(pcm.size * 50 / rate) { if (it * 20L in (best.endMs - 400)..(best.endMs + 400)) .9f else 0f }
        val sung = assertNotNull(extract(pcm, vocal)).loops
        assertTrue(sung.none { it.endMs == best.endMs })
    }

    @Test
    fun vocalReleaseScoresFullClosureAndSubFloorClosureIsNotStored() {
        val song = List(48) { bar -> Bar(chord = 0, kick = if (bar >= 24) .5 else 0.0, hats = if (bar >= 24) .2 else .02) }
        val pcm = render(song)
        val best = assertNotNull(extract(pcm)).loops.first()
        fun vocalOf(edgeMs: (Long) -> Float): FloatArray =
            FloatArray(pcm.size * 50 / rate) { i ->
                val t = i * 20L
                if (t in best.startMs until best.endMs) edgeMs(t) else 0f
            }
        // The voice releases before the bar line: edge .3 is under 55% of the .8 peak.
        val released = assertNotNull(extract(pcm, vocalOf { t -> if (t >= best.endMs - 150) .3f else .8f })).loops
        val kept = released.firstOrNull { it.endMs == best.endMs }
        assertNotNull(kept, "a cleanly releasing vocal loop is stored: $released")
        assertEquals(1f, kept.vocalClosure)
        // The edge stays at .5 against a .85 peak: neither a release nor a hard cut, and
        // 1 - .5 lands under the .65 floor every consumer enforces, so nothing is stored.
        val stuck = assertNotNull(extract(pcm, vocalOf { t -> if (t >= best.endMs - 150) .5f else .85f })).loops
        assertTrue(stuck.none { it.endMs == best.endMs }, "sub-floor closure loops are not stored: $stuck")
    }

    @Test
    fun aDownbeatOnItsOwnAttackIsNotHeldFromTheLouderWordBefore() {
        // 50 fps voice presence, milliseconds. A louder syllable peaks at 300 ms, releases to a
        // valley at 500 ms and a softer new syllable attacks from the downbeat at 500 ms.
        val attack = FloatArray(50) { i ->
            val t = i * 20
            when {
                t < 180 -> 0f
                t <= 300 -> .45f * (t - 180) / 120f
                t <= 500 -> .45f - (.45f - .18f) * (t - 300) / 200f
                t <= 560 -> .18f + (.34f - .18f) * (t - 500) / 60f
                t <= 700 -> .34f - (.34f - .04f) * (t - 560) / 140f
                else -> .04f
            }
        }
        val beatMs = 500L
        assertTrue(CraftFeatureExtractor.voiceAttackBoundary(attack, 500L, beatMs), "valley then rise at the downbeat")
        assertTrue(!CraftFeatureExtractor.voiceAttackBoundary(attack, 320L, beatMs), "held loud voice is not an attack")
        // Plain release: the louder word falls away and nothing new is sung.
        val release = FloatArray(50) { i -> if (i * 20 <= 300) .45f else if (i * 20 <= 500) .45f - .45f * (i * 20 - 300) / 200f else 0f }
        assertTrue(!CraftFeatureExtractor.voiceAttackBoundary(release, 500L, beatMs), "a release without a new attack is not one")
    }

    @Test
    fun aStartInsideThePreviousWordsTailIsRefused() {
        // The previous word peaks at 350 ms and falls through the 500 ms start to its valley at
        // 700 ms, where the next word attacks. A loop cut at 500 ms would repeat the tail of the
        // previous word, so the clear valley 200 ms later must not legitimise the 500 ms start.
        val tail = FloatArray(50) { i ->
            val t = i * 20
            when {
                t < 180 -> 0f
                t <= 350 -> .5f * (t - 180) / 170f
                t <= 700 -> .5f - (.5f - .18f) * (t - 350) / 350f
                t <= 760 -> .18f + (.4f - .18f) * (t - 700) / 60f
                t <= 900 -> .4f - (.4f - .05f) * (t - 760) / 140f
                else -> .05f
            }
        }
        assertTrue(!CraftFeatureExtractor.voiceAttackBoundary(tail, 500L, 500L),
            "a start containing the previous word's tail is refused")
        assertTrue(CraftFeatureExtractor.voiceAttackBoundary(tail, 700L, 500L),
            "the valley itself, where the next word attacks, is an attack")
    }

    @Test
    fun aDownbeatAttackKeepsItsGridCutInTheReservedSlot() {
        // Repeating groove, five complete phrases: four quiet bars and the ad-lib phrase whose
        // softer downbeat attack follows a louder pickup syllable in the same bar. The louder
        // pickup syllable makes the reserved isolated slot want the bar; it must keep the
        // downbeat cut on the grid rather than being moved into the pickup.
        val song = List(48) { bar -> Bar(chord = if (bar >= 24) 0 else bar / 4, kick = if (bar >= 24) .5 else 0.0, hats = if (bar >= 24) .2 else .02) }
        val pcm = render(song)
        val vocal = FloatArray(pcm.size * 50 / rate) { i ->
            val t = i * 20L
            val beat = t % 500L
            when {
                t < 24_000L -> 0f
                // The last bar of each phrase ends in a louder pickup word, the next bar starts with a softer downbeat attack.
                (t / 2000L) % 4L == 3L && t % 2000L in 1500L until 2000L -> .45f
                beat < 150L -> .34f * (beat + 30) / 180f
                else -> .10f
            }
        }
        val loops = assertNotNull(extract(pcm, vocal)).loops
        val reserved = loops.lastOrNull()
        assertNotNull(reserved, "an isolated ad-lib slot is reserved: $loops")
        assertTrue(reserved.reservedSlot, "reserved slot is flagged hook-only: $reserved")
        assertTrue(loops.dropLast(1).none { it.reservedSlot }, "score-kept loops are never flagged: $loops")
        assertTrue(reserved.barBarsWholeGrid(), "bar-aligned reserved slot stays on grid: $reserved")
    }

    private fun com.music.bitchord.djmix.core.contracts.HookLoop.barBarsWholeGrid(): Boolean =
        startBeatInBar == 0 && beatStartMs < 0 && startMs % 2000L == 0L && endMs % 2000L == 0L

    @Test
    fun shortOrNotFourFourGivesNothing() {
        val song = List(48) { Bar(0, .5, .1) }
        assertNull(extract(render(song), beatsPerBar = 3))
        assertNull(extract(render(song.take(12))))
    }
}
