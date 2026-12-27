package com.music.bitchord.playback.smart

import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import com.music.bitchord.playback.smart.structure.BarFeatureExtractor
import com.music.bitchord.playback.smart.structure.SectionMap
import com.music.bitchord.playback.smart.structure.StemBars
import com.music.bitchord.playback.smart.structure.StructureResult
import com.music.bitchord.playback.smart.structure.StructureV2
import com.music.bitchord.playback.smart.structure.V2Bar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bar features to a [SongMap]. Frame extraction is pure Kotlin so the JVM
 * tests run it; the phone may swap in the native front end and still call
 * [analyseBars]. A timeout or a thrown error is the caller's signal to keep
 * the djmix6 plan.
 */
object StructureAnalyzer {
    class Timeout(message: String) : RuntimeException(message)

    class Bar(
        val mfcc: FloatArray,
        val chroma: FloatArray,
        val rmsDb: Float,
        val low: Float,
        val flux: Float,
        val bass: Float,
    )

    /** Optional per-call accelerator. A missing result leaves the common front ends in charge. */
    fun interface FrameProvider {
        fun extract(pcm: FloatArray, sampleRate: Int, includeV2: Boolean): FrameBatch?
    }

    class FrameBatch(val legacyRows: FloatArray, val v2: BarFeatureExtractor.Frames?)

    fun analyseBars(
        trackKey: String,
        durationSec: Double,
        bpm: Double,
        beatsPerBar: Int,
        downbeats: DoubleArray,
        bars: List<Bar>,
        mask: FloatArray?,
        lyricPrior: FloatArray?,
        gridConfidence: Float,
        tempoStable: Boolean,
        activation: Float,
        speechLike: Boolean,
        partial: Boolean,
        startedMs: Long = 0L,
        now: () -> Long = { 0L },
        // AUTOMIX-V2(D): structure v2 bar features on the same [downbeats]; null = vc80 only.
        v2Bars: List<V2Bar>? = null,
        stems: StemBars? = null,
        /** Proportional vocal mask (same convention as [mask]) read by v2 only when [mask] is null. */
        v2Vocal: FloatArray? = null,
        /** V2 beat-grid confidence measured by [BarFeatureExtractor]; null falls back to [gridConfidence]. */
        v2GridConfidence: Float? = null,
        heard: SectionMap? = null,
    ): SongMap {
        checkTime(startedMs, now)
        val n = bars.size
        if (n == 0) return empty(trackKey, durationSec, bpm, beatsPerBar, downbeats, partial)
        val sung = sungBars(n, downbeats, bpm, beatsPerBar, mask, durationSec)
        val novelty = novelty(bars, sung, startedMs, now)
        val bounds = PhraseGrid.boundaries(novelty)
        val anchor = PhraseGrid.anchor(novelty)
        val anchors = PhraseGrid.reanchors(novelty, bounds, anchor)
        val groups = group(bars, bounds)
        val sections = label(bars, bounds, groups, sung, lyricPrior, downbeats, bpm)
        val firstVocal = sung.indexOfFirst { it }.let { if (it < 0) null else it }
        val lastVocal = sung.indexOfLast { it }.let { if (it < 0) null else it }
        val contentEnd = contentEnd(bars, downbeats, durationSec, bpm, beatsPerBar)
        val ending = endingKind(sections, bars, contentEnd, downbeats, bpm, beatsPerBar)
        val start = startKind(sections, firstVocal)
        val conf = if (sections.isEmpty()) 0f else {
            val w = sections.sumOf { (it.endBar - it.startBar).coerceAtLeast(1).toDouble() }.toFloat()
            sections.sumOf { (it.conf * (it.endBar - it.startBar)).toDouble() }.toFloat() / w.coerceAtLeast(1f)
        }
        val coarse = beatsPerBar != 4 || gridConfidence < PhraseConfig.GRID_COARSE || conf < 0.4f
        val wall = if (startedMs > 0L) (now() - startedMs).toInt().coerceAtLeast(0) else 0
        val base = SongMap(
            trackKey = trackKey,
            durationSec = durationSec,
            bpm = bpm,
            beatsPerBar = beatsPerBar,
            downbeats = downbeats,
            gridConfidence = gridConfidence,
            tempoStable = tempoStable,
            phraseAnchor = anchor,
            phraseLen = 8,
            anchors = anchors,
            sections = sections,
            sungBars = sung,
            firstVocalBar = firstVocal,
            lastVocalBar = lastVocal,
            pickupBeats = if (firstVocal == 1) 1f else 0f,
            startKind = start,
            endingKind = ending,
            contentEndSec = contentEnd,
            labelConfidence = conf,
            structMs = wall,
            structWallMs = wall,
            partial = partial,
            coarse = coarse,
            activation = activation,
            speechLike = speechLike,
            chorusCount = sections.count { it.fn == SectionFn.CHORUS },
        )
        // AUTOMIX-V2(D): structure v2 behind its flag; any failure keeps the vc80 map.
        if (!AutomixV2Structure.enabled || v2Bars == null || v2Bars.size != n) return base
        val barSecV2 = if (bpm > 1) beatsPerBar * 60.0 / bpm else durationSec / n
        val v2 = runCatching {
            StructureV2.analyze(
                bars = v2Bars,
                downbeats = downbeats,
                bpm = bpm,
                beatsPerBar = beatsPerBar,
                vocal = BarFeatureExtractor.vocalPerBar(mask ?: v2Vocal, downbeats, barSecV2, durationSec),
                lyricPrior = lyricPrior,
                gridConfidence = v2GridConfidence ?: gridConfidence,
                stems = stems,
                heard = heard,
            )
        }.getOrNull() ?: return base
        return runCatching { mergeV2(base, v2, bars, sung, contentEnd, gridConfidence) }.getOrElse { base }
    }

    /**
     * AUTOMIX-V2(D): fold a [StructureResult] into the vc80 map.
     *
     * Events, chorus repeats and phrase confidence are always attached
     * ([SongMap.structureVersion] = 2). Sections are rebuilt from v2 only when
     * both confidence gates pass and v2 found a chorus family or a drop; then
     * vc80 FADE_OUT / SILENCE overlays win, and a vc80 PRE_CHORUS / BUILD that
     * ends on a v2 chorus or drop is adopted where v2 only saw verse/instrumental.
     * Numeric section fields come from the vc80 bars, so energy levels stay on
     * the scale the planner already calibrated against.
     */
    private fun mergeV2(
        base: SongMap, v2: StructureResult, bars: List<Bar>, sung: BooleanArray, contentEnd: Double, gridConfidence: Float,
    ): SongMap {
        val n = bars.size
        val drops = v2.drops.map { v2.barTime(it.bar) }
        val builds = v2.builds.map { v2.barTime(it.startBar)..v2.barTime(it.endBar) }
        val breakdowns = v2.breakdowns.map { v2.barTime(it.startBar)..v2.barTime(it.endBar) }
        val repeats = v2.families.map { fam -> fam.map { v2.barTime(it) } }
        val apply = (v2.heard && v2.sections.isNotEmpty()) || v2.labelConfidence >= AutomixV2Structure.minLabelConfidence &&
            v2.phraseConfidence >= AutomixV2Structure.minPhraseConfidence &&
            (v2.hasChorusFamily || v2.drops.isNotEmpty()) && v2.sections.isNotEmpty()
        if (!apply) {
            // vc103: even when full v2 relabeling stays below the confidence gate, adopt
            // verified v2 leading INTRO / BUILD / PRE_CHORUS labels into base.sections so real
            // commercial tracks are never left with bar-0 VERSE and invisible buildups.
            val enrichedSections = if (v2.sections.isNotEmpty() && base.sections.isNotEmpty()) {
                val v2IntroEnd = v2.sections.takeWhile { it.kind == SectionKind.INTRO }.lastOrNull()?.endBar ?: 0
                base.sections.map { sec ->
                    val matchingBuild = v2.builds.firstOrNull { sec.startBar >= it.startBar && sec.endBar <= it.endBar }
                    val matchingPre = v2.sections.firstOrNull {
                        it.kind == SectionKind.PRE_CHORUS && sec.startBar >= it.startBar && sec.endBar <= it.endBar
                    }
                    when {
                        matchingBuild != null && sec.fn in setOf(SectionFn.VERSE, SectionFn.INSTRUMENTAL, SectionFn.INTRO) ->
                            sec.copy(fn = SectionFn.BUILD)
                        matchingPre != null && sec.fn in setOf(SectionFn.VERSE, SectionFn.INSTRUMENTAL) ->
                            sec.copy(fn = SectionFn.PRE_CHORUS)
                        v2IntroEnd > 0 && sec.startBar < v2IntroEnd && sec.endBar <= v2IntroEnd &&
                            sec.fn in setOf(SectionFn.VERSE, SectionFn.INSTRUMENTAL) ->
                            sec.copy(fn = SectionFn.INTRO)
                        else -> sec
                    }
                }
            } else {
                base.sections
            }
            return base.copy(
                sections = enrichedSections,
                drops = drops, builds = builds, breakdowns = breakdowns, chorusRepeats = repeats,
                phraseConfidence = v2.phraseConfidence, structureVersion = AutomixV2Structure.VERSION,
                structure = v2.withApplied(false), chorusCount = base.chorusCount,
            )
        }
        // Per-bar function from v2, then overlays.
        val fnBar = Array(n) { SectionFn.INSTRUMENTAL }
        val segBar = IntArray(n) { -1 }
        val confBar = FloatArray(n) { 0.4f }
        val groupBar = IntArray(n)
        val repeatBar = IntArray(n)
        for ((index, sec) in v2.sections.withIndex()) {
            val prevKind = v2.sections.getOrNull(index - 1)?.kind
            val fn = fnOfV2(sec.kind, prevKind)
            for (b in sec.startBar until min(sec.endBar, n)) {
                fnBar[b] = fn
                segBar[b] = index
                confBar[b] = sec.conf
                groupBar[b] = sec.family
                repeatBar[b] = sec.repeatIndex
            }
        }
        var tag = v2.sections.size
        // vc80 pre-chorus / build that lands on a v2 chorus or drop.
        if (!v2.heard) for (old in base.sections) {
            if (old.fn != SectionFn.PRE_CHORUS && old.fn != SectionFn.BUILD) continue
            val landing = v2.sections.firstOrNull {
                (it.kind == SectionKind.CHORUS || it.kind == SectionKind.DROP) && abs(it.startBar - old.endBar) <= 1
            } ?: continue
            val len = old.endBar - old.startBar
            if (len !in 2..16) continue
            val from = (landing.startBar - len).coerceAtLeast(0)
            var free = true
            for (b in from until landing.startBar) {
                val f = fnBar[b]
                if (f != SectionFn.VERSE && f != SectionFn.INSTRUMENTAL && f != SectionFn.INTRO) free = false
            }
            if (!free || from >= landing.startBar) continue
            val id = tag++
            for (b in from until landing.startBar) {
                fnBar[b] = old.fn
                segBar[b] = id
                confBar[b] = 0.55f
                groupBar[b] = old.group + 1000
                repeatBar[b] = old.repeatIndex
            }
        }
        // vc80 fade / silence detection wins.
        for (old in base.sections) {
            if (old.fn != SectionFn.FADE_OUT && old.fn != SectionFn.SILENCE) continue
            val id = tag++
            for (b in old.startBar until min(old.endBar, n)) {
                fnBar[b] = old.fn
                segBar[b] = id
                confBar[b] = old.conf
                groupBar[b] = old.group + 1000
                repeatBar[b] = old.repeatIndex
            }
        }
        val median = median(bars.map { it.rmsDb })
        val sections = ArrayList<PhraseSection>()
        var a = 0
        while (a < n) {
            var z = a + 1
            while (z < n && segBar[z] == segBar[a] && fnBar[z] == fnBar[a]) z++
            var sungN = 0
            var rms = 0.0
            var low = 0.0
            var flux = 0.0
            for (i in a until z) {
                if (sung.getOrElse(i) { false }) sungN++
                rms += bars[i].rmsDb
                low += bars[i].bass
                flux += bars[i].flux
            }
            val len = z - a
            val vocal = sungN.toFloat() / len
            val mean = (rms / len).toFloat()
            val energyRel = ((mean - median) / 6f).coerceIn(-1f, 1f)
            val bass = (low / len).toFloat().coerceIn(0f, 1f)
            val onsets = (flux / len / 0.5).toFloat().coerceIn(0f, 12f)
            val level = energyLevel(mean, onsets, bass, energyRel)
            sections.add(
                PhraseSection(
                    startBar = a,
                    endBar = z,
                    fn = fnBar[a],
                    role = roleOf(fnBar[a], energyRel, vocal),
                    conf = confBar[a],
                    group = groupBar[a],
                    repeatIndex = repeatBar[a],
                    energy = ((level - 1) / 9f).coerceIn(0f, 1f),
                    energyLevel = level,
                    energyRel = energyRel,
                    energySlope = slopeOf(bars, a, z),
                    vocal = vocal,
                    bass = bass,
                    loopable = vocal < 0.2f && len >= 4,
                    lufs = mean,
                    onsetRate = onsets,
                ),
            )
            a = z
        }
        val labelConf = run {
            var w = 0f
            var acc = 0f
            for (sec in sections) {
                val len = (sec.endBar - sec.startBar).coerceAtLeast(1)
                w += len
                acc += sec.conf * len
            }
            if (w <= 0f) 0f else acc / w
        }
        // Local phrase anchors: confident v2 starts that break the running 4-bar count.
        val anchors = ArrayList<Int>()
        anchors.add(base.phraseAnchor)
        var local = base.phraseAnchor
        for (sec in v2.sections) {
            val b = sec.startBar
            if (b <= local || sec.startConfidence < 0.5f) continue
            if ((b - local) % 4 != 0) {
                anchors.add(b)
                local = b
            }
        }
        val start = startKind(sections, base.firstVocalBar)
        val ending = endingKind(sections, bars, contentEnd, base.downbeats, base.bpm, base.beatsPerBar)
        return base.copy(
            sections = sections,
            anchors = anchors.toIntArray(),
            startKind = start,
            endingKind = ending,
            labelConfidence = labelConf,
            coarse = base.beatsPerBar != 4 || gridConfidence < PhraseConfig.GRID_COARSE || labelConf < 0.4f,
            chorusCount = sections.count { it.fn == SectionFn.CHORUS },
            drops = drops,
            builds = builds,
            breakdowns = breakdowns,
            chorusRepeats = repeats,
            phraseConfidence = v2.phraseConfidence,
            structureVersion = AutomixV2Structure.VERSION,
            structure = v2.withApplied(true),
        )
    }

    /** AUTOMIX-V2(D): v2 kind to the planner's [SectionFn]. */
    private fun fnOfV2(kind: SectionKind, previous: SectionKind?): SectionFn = when (kind) {
        SectionKind.INTRO -> SectionFn.INTRO
        SectionKind.VERSE -> SectionFn.VERSE
        SectionKind.PRE_CHORUS -> SectionFn.PRE_CHORUS
        SectionKind.CHORUS -> SectionFn.CHORUS
        SectionKind.HOOK -> if (previous == SectionKind.CHORUS || previous == SectionKind.DROP) SectionFn.POST_CHORUS else SectionFn.CHORUS
        SectionKind.BRIDGE -> SectionFn.BRIDGE
        SectionKind.INST -> SectionFn.INSTRUMENTAL
        SectionKind.OUTRO -> SectionFn.OUTRO
        SectionKind.BUILD -> SectionFn.BUILD
        SectionKind.DROP -> SectionFn.DROP
        SectionKind.BREAKDOWN -> SectionFn.BREAK
    }

    /**
     * PCM at any rate. Resampled to 22.05 kHz inside. [mask] is per-second
     * vocal probability, or null when the mask has not run. Lyrics never set
     * a vocal flag on their own when a mask is present.
     */
    fun fromPcm(
        trackKey: String,
        pcm: FloatArray,
        sampleRate: Int,
        bpm: Double,
        mask: FloatArray? = null,
        lyricPrior: FloatArray? = null,
        partial: Boolean = false,
        startedMs: Long = 0L,
        now: () -> Long = { 0L },
        fullTrackDurationSec: Double = 0.0,
        // AUTOMIX-V2(D): downbeats from Beat This! / the native DSP (track seconds) and
        // per-bar stem levels. Both optional; ignored when AutomixV2Structure is off.
        downbeatsHint: DoubleArray? = null,
        stems: StemBars? = null,
        v2Vocal: FloatArray? = null,
        inputFingerprint: String = "",
        frameProvider: FrameProvider? = null,
        /** The song's parts from the section model; null keeps the DSP estimate. */
        heard: SectionMap? = null,
        /** The song's meter. Only read together with [heard]: without it this pass has always counted in fours. */
        beatsPerBar: Int = 4,
    ): SongMap {
        val meter = if (heard != null) beatsPerBar.coerceIn(2, 12) else 4
        fun v2HasBudget() = startedMs <= 0L || now() <= 0L || now() - startedMs < PhraseConfig.STRUCT_TIMEOUT_MS / 2
        val monoSize = resampledSize(pcm.size, sampleRate, RATE)
        val batch = frameProvider?.extract(pcm, sampleRate, AutomixV2Structure.enabled && v2HasBudget())
        val frames = batch?.let { unpackLegacyFrames(it.legacyRows, monoSize) }
            ?: frames(pcm, sampleRate, monoSize)
        checkTime(startedMs, now)
        val pcmDurationSec = monoSize / RATE.toDouble()
        val effectiveDuration = if (fullTrackDurationSec > 0.0) maxOf(pcmDurationSec, fullTrackDurationSec) else pcmDurationSec
        val effectivePartial = partial || (fullTrackDurationSec > pcmDurationSec + 1.0)
        val beatSec = 60.0 / bpm.coerceAtLeast(1.0)
        val barSec = beatSec * meter
        val barsN = max(1, (pcmDurationSec / barSec).toInt())
        var downbeats = DoubleArray(barsN) { it * barSec }
        // AUTOMIX-V2(D): own frame geometry at the caller's rate + bar-phase repair.
        // Only start a fallback frame extraction if half the time budget remains.
        var v2Bars: List<V2Bar>? = null
        var v2GridConfidence: Float? = null
        if (AutomixV2Structure.enabled && (batch?.v2 != null || v2HasBudget())) {
            runCatching {
                val v2Frames = batch?.v2 ?: BarFeatureExtractor.frames(pcm, sampleRate)
                val hinted = heard?.let { measuredBars(downbeatsHint, barSec, pcmDurationSec) } ?: gridFromHint(downbeatsHint, barSec, pcmDurationSec)
                val est = if (hinted == null && AutomixV2Structure.estimateGrid) {
                    BarFeatureExtractor.estimateGrid(v2Frames, bpm, pcmDurationSec)
                } else {
                    null
                }
                val grid = hinted ?: est?.downbeats
                val chosen = if (grid != null && grid.isNotEmpty() && (hinted != null || grid[0] > 1e-9)) grid else downbeats
                v2Bars = BarFeatureExtractor.bars(v2Frames, chosen, meter, barSec)
                downbeats = chosen
                v2GridConfidence = est?.confidence ?: BarFeatureExtractor.gridConfidence(v2Frames, chosen, meter, barSec)
            }.onFailure {
                v2Bars = null
                v2GridConfidence = null
            }
        }
        val bars = beatSync(frames, downbeats, beatSec)
        val fluxPeak = frames.maxOfOrNull { it.flux } ?: 0f
        val activation = if (fluxPeak <= 1e-6f) 0f else (frames.map { it.flux }.average() / fluxPeak).toFloat()
        val map = analyseBars(
            trackKey, effectiveDuration, bpm, meter, downbeats, bars,
            mask, lyricPrior, gridConfidence = if (activation < PhraseConfig.ACTIVATION_FLOOR) 0.3f else 0.8f,
            tempoStable = true, activation = activation, speechLike = false, partial = effectivePartial,
            startedMs = startedMs, now = now, v2Bars = v2Bars, stems = stems, v2Vocal = v2Vocal,
            v2GridConfidence = v2GridConfidence, heard = heard,
        )
        val outcome = when {
            map.structure == null -> com.music.bitchord.djmix.core.contracts.StructurePassOutcome.SKIPPED
            effectivePartial -> com.music.bitchord.djmix.core.contracts.StructurePassOutcome.PARTIAL
            else -> com.music.bitchord.djmix.core.contracts.StructurePassOutcome.COMPLETE
        }
        return map.copy(
            contentEndSec = if (fullTrackDurationSec > pcmDurationSec + 1.0) effectiveDuration else map.contentEndSec,
            structurePass = com.music.bitchord.djmix.core.contracts.StructurePassWitness(
                AutomixV2Structure.VERSION, inputFingerprint, outcome, 0,
                (pcmDurationSec * 1000).toLong(), (effectiveDuration * 1000).toLong()),
        )
    }

    /**
     * Every bar of the song, from the bars that were measured: holes are filled evenly and both ends are
     * extended, but a measured bar is never moved. [gridFromHint] gives up on the whole song at the first
     * odd gap and counts from the tempo instead, which is bars off by the end of a hand-played one.
     */
    internal fun measuredBars(hint: DoubleArray?, barSec: Double, pcmDurationSec: Double): DoubleArray? {
        if (hint == null || barSec <= 0.0) return null
        val d = hint.filter { it.isFinite() && it >= 0.0 && it < pcmDurationSec }.distinct().sorted()
        if (d.size < 8) return null
        val typical = d.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        if (abs(typical - barSec) / barSec > 0.04) return null
        val out = ArrayList<Double>()
        var t = d.first() - typical
        while (t >= 0.0) { out.add(0, t); t -= typical }
        for ((a, b) in d.zipWithNext()) {
            out += a
            val count = ((b - a) / typical).roundToInt()
            for (k in 1 until count) out += a + (b - a) * k / count
        }
        out += d.last()
        t = d.last() + typical
        while (t + typical <= pcmDurationSec) { out += t; t += typical }
        return out.toDoubleArray()
    }

    /**
     * AUTOMIX-V2(D): a usable bar grid from external downbeats. Used as-is when
     * they tile the PCM at a steady bar length; otherwise only their phase is
     * kept on a uniform grid; null when they are absent or disagree with [barSec].
     */
    private fun gridFromHint(hint: DoubleArray?, barSec: Double, pcmDurationSec: Double): DoubleArray? {
        if (hint == null || barSec <= 0.0) return null
        val d = hint.filter { it.isFinite() && it >= 0.0 && it < pcmDurationSec }.sorted()
        if (d.size < 8) return null
        val gaps = ArrayList<Double>()
        for (i in 1 until d.size) gaps.add(d[i] - d[i - 1])
        val medianGap = gaps.sorted()[gaps.size / 2]
        if (abs(medianGap - barSec) / barSec > 0.04) return null
        val steady = gaps.all { abs(it - barSec) / barSec <= 0.15 }
        if (steady && d.first() < 2.0 * barSec && d.last() > pcmDurationSec - 2.0 * barSec) {
            return d.toDoubleArray()
        }
        val phase = ((d.first() % barSec) + barSec) % barSec
        val count = max(1, ((pcmDurationSec - phase) / barSec).toInt())
        return DoubleArray(count) { phase + it * barSec }
    }

    private fun empty(
        key: String, duration: Double, bpm: Double, beats: Int, downs: DoubleArray, partial: Boolean,
    ) = SongMap(
        trackKey = key, durationSec = duration, bpm = bpm, beatsPerBar = beats, downbeats = downs,
        gridConfidence = 0f, tempoStable = true, phraseAnchor = 0, phraseLen = 8,
        sections = emptyList(), sungBars = BooleanArray(0), firstVocalBar = null, lastVocalBar = null,
        pickupBeats = 0f, startKind = StartKind.UNKNOWN, endingKind = EndingKind.UNKNOWN,
        contentEndSec = duration, labelConfidence = 0f, structMs = 0, partial = partial, coarse = true,
    )

    private fun checkTime(startedMs: Long, now: () -> Long) {
        if (startedMs <= 0L) return
        val t = now()
        if (t > 0L && t - startedMs > PhraseConfig.STRUCT_TIMEOUT_MS) {
            throw Timeout("structure exceeded ${PhraseConfig.STRUCT_TIMEOUT_MS} ms")
        }
    }

    private fun sungBars(
        n: Int, downbeats: DoubleArray, bpm: Double, beatsPerBar: Int, mask: FloatArray?, duration: Double,
    ): BooleanArray {
        val out = BooleanArray(n)
        if (mask == null || mask.isEmpty()) return out
        val barSec = if (bpm > 1) beatsPerBar * 60.0 / bpm else duration / n
        for (b in 0 until n) {
            val t0 = if (b < downbeats.size) downbeats[b] else b * barSec
            val t1 = if (b + 1 < downbeats.size) downbeats[b + 1] else t0 + barSec
            var sum = 0.0
            var peak = 0f
            var count = 0
            val a = (t0 / duration * mask.size).toInt().coerceIn(0, mask.size)
            val z = (t1 / duration * mask.size).toInt().coerceIn(a, mask.size)
            for (i in a until z) {
                sum += mask[i]
                if (mask[i] > peak) peak = mask[i]
                count++
            }
            val mean = if (count == 0) 0f else (sum / count).toFloat()
            out[b] = peak > 0.22f && mean > 0.14f
        }
        return out
    }

    private fun novelty(bars: List<Bar>, sung: BooleanArray, startedMs: Long, now: () -> Long): DoubleArray {
        val n = bars.size
        val s = similarity(bars)
        checkTime(startedMs, now)
        enhance(s, n)
        val narrow = foote(s, n, PhraseConfig.NOVELTY_KERNEL_HALF_BARS)
        val wide = foote(s, n, PhraseConfig.NOVELTY_KERNEL_HALF_BARS_WIDE)
        val energy = energyNovelty(bars)
        val vocal = vocalNovelty(sung)
        val bass = bassNovelty(bars)
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val ssm = 0.5 * (narrow[i] + wide[i])
            out[i] = PhraseConfig.NOV_SSM * ssm +
                PhraseConfig.NOV_ENERGY * energy[i] +
                PhraseConfig.NOV_VOCAL * vocal[i] +
                PhraseConfig.NOV_BASS * bass[i]
        }
        var peak = 1e-9
        for (v in out) if (v > peak) peak = v
        for (i in out.indices) out[i] = (out[i] / peak).coerceIn(0.0, 1.0)
        return out
    }

    private fun similarity(bars: List<Bar>): DoubleArray {
        val n = bars.size
        val s = DoubleArray(n * n)
        for (i in 0 until n) {
            for (j in i until n) {
                val chroma = chromaSim(bars[i].chroma, bars[j].chroma)
                val timbre = cosine(bars[i].mfcc, bars[j].mfcc).coerceIn(0.0, 1.0)
                val energy = (1.0 - abs(bars[i].rmsDb - bars[j].rmsDb) / 24.0).coerceIn(0.0, 1.0)
                val v = PhraseConfig.SSM_CHROMA * chroma + PhraseConfig.SSM_TIMBRE * timbre + PhraseConfig.SSM_ENERGY * energy
                s[i * n + j] = v
                s[j * n + i] = v
            }
        }
        return s
    }

    /** Max over 12 rotations, with a penalty when the rotation is not zero. */
    private fun chromaSim(a: FloatArray, b: FloatArray): Double {
        var best = 0.0
        for (k in 0 until 12) {
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in 0 until 12) {
                val av = a.getOrElse(i) { 0f }.toDouble()
                val bv = b.getOrElse((i + k) % 12) { 0f }.toDouble()
                dot += av * bv
                na += av * av
                nb += bv * bv
            }
            val denom = sqrt(na * nb)
            val cos = if (denom < 1e-9) 0.0 else (dot / denom).coerceIn(0.0, 1.0)
            val penalised = if (k == 0) cos else cos - PhraseConfig.CHROMA_ROTATION_PENALTY
            if (penalised > best) best = penalised
        }
        return best.coerceIn(0.0, 1.0)
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        val n = min(a.size, b.size)
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val d = sqrt(na * nb)
        return if (d < 1e-9) 0.0 else dot / d
    }

    /** Average each cell with the next few diagonal steps. In place, via a copy. */
    private fun enhance(s: DoubleArray, n: Int) {
        val copy = s.copyOf()
        val k = PhraseConfig.DIAGONAL_PATH_BARS
        for (i in 0 until n) {
            for (j in 0 until n) {
                var sum = 0.0
                var c = 0
                for (d in 0 until k) {
                    val x = i + d
                    val y = j + d
                    if (x >= n || y >= n) break
                    sum += copy[x * n + y]
                    c++
                }
                if (c > 0) s[i * n + j] = sum / c
            }
        }
    }

    private fun foote(s: DoubleArray, n: Int, half: Int): DoubleArray {
        val out = DoubleArray(n)
        val sigma = 2.0
        for (b in 0 until n) {
            var acc = 0.0
            var w = 0.0
            for (i in -half..half) {
                for (j in -half..half) {
                    if (i == 0 || j == 0) continue
                    val x = b + i
                    val y = b + j
                    if (x !in 0 until n || y !in 0 until n) continue
                    val sign = if ((i > 0) == (j > 0)) 1.0 else -1.0
                    val g = exp(-(i * i + j * j) / (2.0 * sigma * sigma))
                    acc += sign * g * s[x * n + y]
                    w += g
                }
            }
            out[b] = if (w > 0) (acc / w).coerceAtLeast(0.0) else 0.0
        }
        norm01(out)
        return out
    }

    private fun energyNovelty(bars: List<Bar>): DoubleArray {
        val n = bars.size
        val out = DoubleArray(n)
        for (b in 0 until n) {
            val before = meanRms(bars, b - 4, b)
            val after = meanRms(bars, b, b + 4)
            out[b] = (abs(after - before) / 6.0).coerceIn(0.0, 1.0)
        }
        return out
    }

    private fun meanRms(bars: List<Bar>, from: Int, to: Int): Double {
        var sum = 0.0
        var c = 0
        for (i in from until to) {
            if (i !in bars.indices) continue
            sum += bars[i].rmsDb
            c++
        }
        return if (c == 0) bars.getOrNull(from.coerceIn(0, bars.lastIndex))?.rmsDb?.toDouble() ?: -40.0 else sum / c
    }

    private fun vocalNovelty(sung: BooleanArray): DoubleArray {
        val filtered = BooleanArray(sung.size)
        for (i in sung.indices) {
            var votes = 0
            for (d in -1..1) if (sung.getOrElse(i + d) { false }) votes++
            filtered[i] = votes >= 2
        }
        val out = DoubleArray(sung.size)
        for (i in 1 until sung.size) if (filtered[i] != filtered[i - 1]) out[i] = 1.0
        return out
    }

    private fun bassNovelty(bars: List<Bar>): DoubleArray {
        val out = DoubleArray(bars.size)
        for (i in 1 until bars.size) out[i] = abs(bars[i].bass - bars[i - 1].bass).toDouble().coerceIn(0.0, 1.0)
        return out
    }

    private fun norm01(v: DoubleArray) {
        var peak = 1e-9
        for (x in v) if (x > peak) peak = x
        for (i in v.indices) v[i] = (v[i] / peak).coerceIn(0.0, 1.0)
    }

    private fun group(bars: List<Bar>, bounds: IntArray): IntArray {
        val segs = bounds.size - 1
        val ids = IntArray(segs) { it }
        var next = 0
        val rep = IntArray(segs) { -1 }
        for (s in 0 until segs) {
            var joined = -1
            for (g in 0 until s) {
                if (segmentSim(bars, bounds, s, g) >= PhraseConfig.GROUP_SIM) {
                    joined = ids[g]
                    break
                }
            }
            ids[s] = if (joined >= 0) joined else next++
            rep[s] = ids[s]
        }
        return ids
    }

    private fun segmentSim(bars: List<Bar>, bounds: IntArray, a: Int, b: Int): Double {
        if (a !in 0 until bounds.size - 1 || b !in 0 until bounds.size - 1) return 0.0
        val a0 = bounds[a]
        val a1 = bounds[a + 1]
        val b0 = bounds[b]
        val b1 = bounds[b + 1]
        if (a0 !in bars.indices || b0 !in bars.indices || a1 !in 0..bars.size || b1 !in 0..bars.size) {
            return 0.0
        }
        val len = min(a1 - a0, b1 - b0)
        if (len <= 0) return 0.0
        var best = 0.0
        for (off in intArrayOf(0, 4)) {
            if (off >= len) continue
            var sum = 0.0
            var c = 0
            for (k in 0 until len - off) {
                val left = bars[a0 + k]
                val right = bars[b0 + k + off]
                sum += PhraseConfig.SSM_CHROMA * chromaSim(left.chroma, right.chroma) +
                    PhraseConfig.SSM_TIMBRE * cosine(left.mfcc, right.mfcc).coerceIn(0.0, 1.0)
                c++
            }
            if (c > 0 && sum / c > best) best = sum / c
        }
        return best
    }

    private fun label(
        bars: List<Bar>,
        bounds: IntArray,
        groups: IntArray,
        sung: BooleanArray,
        lyricPrior: FloatArray?,
        downbeats: DoubleArray,
        bpm: Double,
    ): List<PhraseSection> {
        val segs = bounds.size - 1
        val vocal = FloatArray(segs)
        val energyRel = FloatArray(segs)
        val slope = FloatArray(segs)
        val bass = FloatArray(segs)
        val lufs = FloatArray(segs)
        val onsets = FloatArray(segs)
        val median = median(bars.map { it.rmsDb })
        for (s in 0 until segs) {
            val a = bounds[s]
            val b = bounds[s + 1]
            var sungN = 0
            var rms = 0.0
            var low = 0.0
            var flux = 0.0
            for (i in a until b) {
                if (sung.getOrElse(i) { false }) sungN++
                rms += bars[i].rmsDb
                low += bars[i].bass
                flux += bars[i].flux
            }
            val len = (b - a).coerceAtLeast(1)
            vocal[s] = sungN.toFloat() / len
            val mean = (rms / len).toFloat()
            energyRel[s] = ((mean - median) / 6f).coerceIn(-1f, 1f)
            slope[s] = slopeOf(bars, a, b)
            bass[s] = (low / len).toFloat().coerceIn(0f, 1f)
            lufs[s] = mean
            onsets[s] = (flux / len / 0.5).toFloat().coerceIn(0f, 12f)
        }
        val counts = HashMap<Int, Int>()
        for (g in groups) counts[g] = (counts[g] ?: 0) + 1
        val fn = Array(segs) { SectionFn.INSTRUMENTAL }
        val conf = FloatArray(segs) { 0.4f }
        val firstVocal = sung.indexOfFirst { it }.let { if (it < 0) segs else it }
        val lastVocal = sung.indexOfLast { it }
        for (s in 0 until segs) {
            val meanR = meanRms(bars, bounds[s], bounds[s + 1])
            if (meanR < -45.0) {
                fn[s] = SectionFn.SILENCE
                conf[s] = 0.9f
            }
        }
        // Fade before intro/outro so a fading tail is not labelled only as outro.
        // Only the contiguous trailing run of falling segments is a fade: a mid-song dip that later
        // rebounds is never labelled FADE_OUT (vc167).
        val fadeAt = fadeStart(bars, median)
        if (fadeAt >= 0) {
            var s = segs - 1
            while (s >= 0 && fn[s] == SectionFn.SILENCE) s--
            val run = ArrayList<Int>()
            var falling = false
            while (s >= 0 && bounds[s] >= fadeAt) {
                val falls = slope[s] < -0.6f
                val shortSeg = bounds[s + 1] - bounds[s] < 2
                val quietFlat = meanRms(bars, bounds[s], bounds[s + 1]) < median - 12.0
                if (!falls && !shortSeg && !quietFlat) break
                if (falls) falling = true
                run.add(s)
                s--
            }
            if (falling) for (r in run) {
                fn[r] = SectionFn.FADE_OUT
                conf[r] = 0.8f
            }
        }
        for (s in 0 until segs) {
            if (fn[s] == SectionFn.FADE_OUT || fn[s] == SectionFn.SILENCE) continue
            val end = bounds[s + 1]
            if (lastVocal >= 0 && bounds[s] > lastVocal) fn[s] = SectionFn.OUTRO
            else if (end <= firstVocal && fn[s] != SectionFn.BUILD) fn[s] = SectionFn.INTRO
        }
        // Chorus: repeated vocal groups, highest energy score, count >= 2.
        var bestGroup = -1
        var bestScore = 0f
        val groupEnergy = HashMap<Int, Float>()
        for (s in 0 until segs) {
            if (vocal[s] < 0.4f) continue
            val g = groups[s]
            val prev = groupEnergy[g] ?: -99f
            if (energyRel[s] > prev) groupEnergy[g] = energyRel[s]
        }
        val ranked = groupEnergy.entries.sortedByDescending { it.value }
        for ((index, entry) in ranked.withIndex()) {
            val count = counts[entry.key] ?: 0
            if (count < 2) continue
            val prior = lyricPriorOf(lyricPrior, bounds, groups, entry.key)
            val score = 0.35f * (1f - index / ranked.size.coerceAtLeast(1).toFloat()) +
                0.25f * min(1f, count / 3f) + 0.25f * prior + 0.15f
            if (score > bestScore) {
                bestScore = score
                bestGroup = entry.key
            }
        }
        if (bestGroup >= 0) {
            for (s in 0 until segs) if (groups[s] == bestGroup && vocal[s] >= 0.4f) {
                fn[s] = SectionFn.CHORUS
                conf[s] = bestScore.coerceIn(0.4f, 0.95f)
            }
        }
        val chorusEnergy = sectionsEnergy(fn, energyRel, SectionFn.CHORUS)
        for (s in 0 until segs) {
            if (fn[s] == SectionFn.CHORUS || vocal[s] < 0.4f) continue
            val count = counts[groups[s]] ?: 1
            if (count >= 2 && energyRel[s] < chorusEnergy) {
                fn[s] = SectionFn.VERSE
                conf[s] = 0.6f
            }
        }
        for (s in 0 until segs) {
            if (fn[s] != SectionFn.CHORUS) continue
            if (s == 0) continue
            val prev = s - 1
            val len = bounds[prev + 1] - bounds[prev]
            if (len in 2..8 && groups[prev] != groups[s] && fn[prev] != SectionFn.CHORUS &&
                (slope[prev] > 0.15f || (energyRel[prev] > -0.2f && energyRel[prev] < chorusEnergy))
            ) {
                fn[prev] = SectionFn.PRE_CHORUS
                conf[prev] = 0.55f
            }
            if (s + 1 < segs && fn[s + 1] != SectionFn.CHORUS && vocal[s + 1] < 0.3f && energyRel[s + 1] >= 0.3f) {
                fn[s + 1] = if (bass[s + 1] >= 0.35f && onsets[s + 1] >= 4f) SectionFn.DROP else SectionFn.POST_CHORUS
                conf[s + 1] = 0.55f
            }
        }
        // djmix24 DROP painting: phrase-aligned (>=4 bars) high-energy
        // arrival with delta-energy >= +0.16 (energyRel jump) or
        // top-quartile energy + strong bass/kick, following BUILD/INTRO/
        // BREAK. Overwrites POST_CHORUS where the arrival is a true drop.
        val sortedRel = energyRel.toList().sorted()
        val q75Rel = sortedRel[min(sortedRel.lastIndex, (sortedRel.size * 0.75).toInt())]
        for (s in 0 until segs) {
            val len = bounds[s + 1] - bounds[s]
            if (len < 4) continue
            val prevRel = if (s > 0) energyRel[s - 1] else energyRel[s]
            val delta = energyRel[s] - prevRel
            val strongBass = bass[s] >= 0.45f && onsets[s] >= 4f
            val dropEnergy = (delta >= 0.16f && energyRel[s] >= q75Rel * 0.9f) ||
                (energyRel[s] >= q75Rel * 1.15f && delta >= 0.08f && strongBass)
            val afterBuildOrBreak = s > 0 && (fn[s - 1] == SectionFn.BUILD || fn[s - 1] == SectionFn.INTRO || fn[s - 1] == SectionFn.BREAK || fn[s - 1] == SectionFn.BUILD)
            if (dropEnergy && strongBass && (afterBuildOrBreak || fn[s] == SectionFn.POST_CHORUS || fn[s] == SectionFn.INSTRUMENTAL)) {
                if (fn[s] != SectionFn.CHORUS && fn[s] != SectionFn.FADE_OUT && fn[s] != SectionFn.SILENCE) {
                    fn[s] = SectionFn.DROP
                    conf[s] = 0.62f
                }
            }
            // BUILD: 4-16 bars, positive slope, low vocal, preceding jump.
            if (len in 4..16 && slope[s] >= 0.30f && vocal[s] < 0.28f) {
                val nextRel = if (s + 1 < segs) energyRel[s + 1] else energyRel[s]
                if ((nextRel >= 0.4f || (s + 1 < segs && fn[s + 1] == SectionFn.DROP)) && fn[s] != SectionFn.CHORUS) {
                    fn[s] = SectionFn.BUILD
                    conf[s] = 0.6f
                }
            }
            if (energyRel[s] <= -0.4f && vocal[s] < 0.3f && s in 1 until segs - 1 && fn[s] == SectionFn.INSTRUMENTAL) {
                fn[s] = SectionFn.BREAK
            }
        }
        val chorusSeen = fn.count { it == SectionFn.CHORUS }
        if (chorusSeen >= 2) {
            for (s in 0 until segs) {
                if ((counts[groups[s]] ?: 1) == 1 && vocal[s] >= 0.3f && fn[s] != SectionFn.CHORUS &&
                    fn.copyOfRange(0, s).count { it == SectionFn.CHORUS } >= 2
                ) {
                    fn[s] = SectionFn.BRIDGE
                    conf[s] = 0.45f
                }
            }
        }
        for (s in 0 until segs) {
            if (fn[s] == SectionFn.INSTRUMENTAL && vocal[s] >= 0.3f) {
                fn[s] = SectionFn.VERSE
                conf[s] = 0.3f
            }
        }
        return List(segs) { s ->
            val level = energyLevel(lufs[s], onsets[s], bass[s], energyRel[s])
            val e01 = ((level - 1) / 9f).coerceIn(0f, 1f)
            PhraseSection(
                startBar = bounds[s],
                endBar = bounds[s + 1],
                fn = fn[s],
                role = roleOf(fn[s], energyRel[s], vocal[s]),
                conf = conf[s],
                group = groups[s],
                repeatIndex = repeatIndex(groups, s),
                energy = e01,
                energyLevel = level,
                energyRel = energyRel[s],
                energySlope = slope[s],
                vocal = vocal[s],
                bass = bass[s],
                loopable = vocal[s] < 0.2f && bounds[s + 1] - bounds[s] >= 4,
                lufs = lufs[s],
                onsetRate = onsets[s],
            )
        }
    }

    private fun repeatIndex(groups: IntArray, s: Int): Int {
        var n = 0
        for (i in 0 until s) if (groups[i] == groups[s]) n++
        return n
    }

    private fun lyricPriorOf(prior: FloatArray?, bounds: IntArray, groups: IntArray, group: Int): Float {
        if (prior == null) return 0f
        var hits = 0
        for (s in groups.indices) {
            if (groups[s] != group) continue
            var sum = 0f
            for (b in bounds[s] until bounds[s + 1]) sum += prior.getOrElse(b) { 0f }
            if (sum >= 0.4f) hits++
        }
        return if (hits >= 2) 0.4f else 0f
    }

    private fun sectionsEnergy(fn: Array<SectionFn>, rel: FloatArray, want: SectionFn): Float {
        var best = -1f
        for (i in fn.indices) if (fn[i] == want && rel[i] > best) best = rel[i]
        return best
    }

    private fun slopeOf(bars: List<Bar>, from: Int, to: Int): Float {
        val n = to - from
        if (n < 2) return 0f
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val y = bars[from + i].rmsDb.toDouble()
            sx += i
            sy += y
            sxx += i * i
            sxy += i * y
        }
        val d = n * sxx - sx * sx
        if (abs(d) < 1e-6) return 0f
        return ((n * sxy - sx * sy) / d).toFloat()
    }

    private fun fadeStart(bars: List<Bar>, median: Float): Int {
        if (bars.size < 8) return -1
        val last = bars.last().rmsDb
        if (last > median - 12f) return -1
        // Walk back from the end and stop the moment the level rebounds above median - 3 dB, so the
        // fade is only ever the contiguous quiet closing run, never an earlier mid-song dip.
        var start = -1
        for (b in bars.size - 4 downTo 0) {
            if (bars[b].rmsDb >= median - 3f) break
            val slope = slopeOf(bars, b, min(bars.size, b + 8))
            if (slope < -0.6f) start = b
        }
        return start
    }

    private fun energyLevel(lufs: Float, onsetRate: Float, bass: Float, highRel: Float): Int {
        fun clamp01(v: Float) = v.coerceIn(0f, 1f)
        val e = 0.45f * clamp01((lufs + 20f) / 12f) +
            0.30f * clamp01(onsetRate / 3f) +
            0.15f * (if (bass >= 0.25f) 1f else 0f) +
            0.10f * clamp01(highRel / 10f + 0.5f)
        return (1 + (9f * e).roundToInt()).coerceIn(1, 10)
    }

    private fun roleOf(fn: SectionFn, rel: Float, vocal: Float): SectionRole = when (fn) {
        SectionFn.SILENCE -> SectionRole.NONE
        SectionFn.INTRO -> if (rel < -0.5f) SectionRole.AMBIENT else SectionRole.GROOVE
        SectionFn.VERSE, SectionFn.BRIDGE -> SectionRole.NARRATIVE
        SectionFn.PRE_CHORUS, SectionFn.BUILD -> SectionRole.TENSION
        SectionFn.CHORUS, SectionFn.DROP -> SectionRole.RELEASE
        SectionFn.POST_CHORUS -> if (vocal >= 0.3f) SectionRole.RELEASE else SectionRole.GROOVE
        SectionFn.BREAK, SectionFn.FADE_OUT -> SectionRole.AMBIENT
        SectionFn.OUTRO, SectionFn.INSTRUMENTAL -> if (vocal >= 0.3f) SectionRole.NARRATIVE else SectionRole.GROOVE
    }

    private fun startKind(sections: List<PhraseSection>, firstVocal: Int?): StartKind {
        if (sections.isEmpty()) return StartKind.UNKNOWN
        if (firstVocal != null && firstVocal <= 0) return StartKind.COLD_VOCAL
        if (firstVocal == 1) return StartKind.VOCAL_PICKUP
        val firstVocalSection = sections.firstOrNull { it.vocal >= 0.4f }
        if (firstVocalSection?.fn == SectionFn.CHORUS) return StartKind.CHORUS_FIRST
        if (sections.first().fn == SectionFn.BUILD) return StartKind.INTRO_BUILD
        if (sections.first().energyRel < -0.5f) return StartKind.AMBIENT
        if (sections.first().fn == SectionFn.INTRO && sections.first().vocal >= 0.7f && sections.first().bass < 0.15f) {
            return StartKind.ACAPELLA
        }
        return StartKind.INTRO_INSTRUMENTAL
    }

    private fun endingKind(
        sections: List<PhraseSection>, bars: List<Bar>, contentEnd: Double, downbeats: DoubleArray, bpm: Double, beats: Int,
    ): EndingKind {
        if (sections.any { it.fn == SectionFn.FADE_OUT }) return EndingKind.FADE_OUT
        val last = sections.lastOrNull() ?: return EndingKind.UNKNOWN
        val bar = if (bpm > 1) beats * 60.0 / bpm else 2.0
        val lastDown = downbeats.lastOrNull() ?: 0.0
        if (last.energyRel >= 0f && contentEnd - lastDown < bar) return EndingKind.HARD_END
        if (last.fn == SectionFn.OUTRO && last.endBar - last.startBar >= 4 && last.loopable) return EndingKind.LOOPABLE_OUTRO
        if (last.vocal >= 0.3f) return EndingKind.OUTRO_VOCAL
        if (last.endBar - last.startBar >= 4) return EndingKind.OUTRO_INSTRUMENTAL
        if (bars.size >= 2 && bars.takeLast(2).all { it.rmsDb < -45f }) return EndingKind.SILENCE_TAIL
        return EndingKind.UNKNOWN
    }

    private fun contentEnd(bars: List<Bar>, downbeats: DoubleArray, duration: Double, bpm: Double, beats: Int): Double {
        val bar = if (bpm > 1) beats * 60.0 / bpm else duration / bars.size.coerceAtLeast(1)
        for (i in bars.indices.reversed()) {
            if (bars[i].rmsDb > -50f) {
                return if (i < downbeats.size) min(duration, downbeats[i] + bar) else duration
            }
        }
        return duration
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return -20f
        val s = values.sorted()
        return s[s.size / 2]
    }

    // ---- PCM front end (tests and the fallback when native features are absent) ----

    private const val RATE = 22050
    private val melBankCache: Array<FloatArray> by lazy { melBank() }

    private const val FRAME = 2048
    private const val HOP = 512

    private class Frame(val mfcc: FloatArray, val chroma: FloatArray, val rmsDb: Float, val low: Float, val flux: Float)

    private fun silentFrame() = Frame(FloatArray(13), FloatArray(12), -80f, 0f, 0f)

    private fun unpackLegacyFrames(rows: FloatArray, monoSize: Int): List<Frame>? {
        // Native layout: c0..c12, chroma x12, time-domain dBFS, bass ratio, log-mel flux.
        val count = if (monoSize < FRAME) 0 else 1 + (monoSize - FRAME) / HOP
        val stride = 28
        if (rows.size.toLong() != count.toLong() * stride) return null
        if (count == 0) return listOf(silentFrame())
        return List(count) { frame ->
            val i = frame * stride
            Frame(rows.copyOfRange(i, i + 13), rows.copyOfRange(i + 13, i + 25),
                rows[i + 25], rows[i + 26], rows[i + 27])
        }
    }

    private fun frames(pcm: FloatArray, sampleRate: Int, monoSize: Int): List<Frame> {
        if (monoSize < FRAME) return listOf(silentFrame())
        val linear = if (sampleRate > 0 && sampleRate != RATE) FloatArray(FRAME) else null
        val ratio = sampleRate.toDouble() / RATE
        val fft = Fft(FRAME)
        val window = FloatArray(FRAME) { (0.5f - 0.5f * cos(2.0 * PI * it / (FRAME - 1))).toFloat() }
        val mel = melBankCache
        val out = ArrayList<Frame>(monoSize / HOP)
        // Reused across hops: the FFT and mel scratch is overwritten every hop,
        // so hoisting it turns ~5 temporaries per hop into 5 arrays per call.
        val real = FloatArray(FRAME)
        val imag = FloatArray(FRAME)
        val mag = FloatArray(FRAME / 2)
        val melE = FloatArray(40)
        val prev = FloatArray(40)
        var havePrev = false
        var at = 0
        while (at <= monoSize - FRAME) {
            if (linear != null) fillResampledFrame(pcm, ratio, at, linear)
            val mono = linear ?: pcm
            val offset = if (linear == null) at else 0
            var meanSq = 0.0
            for (i in 0 until FRAME) {
                val sample = mono[offset + i].toDouble()
                meanSq += sample * sample
                real[i] = (sample * window[i]).toFloat()
            }
            meanSq /= FRAME
            imag.fill(0f)
            fft.forward(real, imag)
            var energy = 0.0
            var low = 0.0
            for (k in mag.indices) {
                val p = real[k] * real[k] + imag[k] * imag[k]
                mag[k] = p.toFloat()
                energy += p
                val hz = k * RATE.toDouble() / FRAME
                if (hz in 30.0..150.0) low += p
            }
            // True time-domain RMS dBFS (avoids +25.84 dB Parseval scaling from unnormalized Hann FFT).
            val rms = if (meanSq <= 1e-8) -80f else (10.0 * ln(meanSq) / ln(10.0)).toFloat()
            melE.fill(0f)
            for (b in 0 until 40) {
                var s = 0.0
                val row = mel[b]
                for (k in row.indices) s += row[k] * mag[k]
                melE[b] = ln(1e-6 + s).toFloat()
            }
            var flux = 0f
            if (havePrev) {
                for (b in 0 until 40) {
                    val d = melE[b] - prev[b]
                    if (d > 0) flux += d
                }
                // Scale 40-band log-mel sum into the 0..3 Bar.flux range expected by analyseBars/energyLevel.
                flux /= 12f
            }
            melE.copyInto(prev)
            havePrev = true
            val chroma = if (rms < -50f) FloatArray(12) else chromaOf(mag)
            out.add(Frame(mfccOf(melE), chroma, rms, if (energy > 0) (low / energy).toFloat() else 0f, flux))
            at += HOP
        }
        return out
    }

    private fun beatSync(frames: List<Frame>, downbeats: DoubleArray, beatSec: Double): List<Bar> {
        val bars = ArrayList<Bar>(downbeats.size)
        for (b in downbeats.indices) {
            val t0 = downbeats[b]
            val t1 = if (b + 1 < downbeats.size) downbeats[b + 1] else t0 + beatSec * 4
            val from = (t0 * RATE / HOP).toInt().coerceIn(0, frames.size)
            val to = (t1 * RATE / HOP).toInt().coerceIn(min(from + 1, frames.size), frames.size)
            val slice = frames.subList(from, to.coerceAtMost(frames.size))
            if (slice.isEmpty()) {
                bars.add(Bar(FloatArray(13), FloatArray(12), -80f, 0f, 0f, 0f))
                continue
            }
            val mfcc = FloatArray(13)
            val chroma = FloatArray(12)
            var rms = 0.0
            var low = 0.0
            var flux = 0.0
            for (f in slice) {
                for (i in 0 until 13) mfcc[i] += f.mfcc.getOrElse(i) { 0f }
                for (i in 0 until 12) chroma[i] += f.chroma.getOrElse(i) { 0f }
                rms += f.rmsDb
                low += f.low
                flux += f.flux
            }
            val n = slice.size.toFloat()
            for (i in mfcc.indices) mfcc[i] /= n
            var cn = 0.0
            for (v in chroma) cn += v * v
            val norm = sqrt(cn).toFloat().coerceAtLeast(1e-6f)
            for (i in chroma.indices) chroma[i] /= norm
            val bass = (low / slice.size).toFloat()
            bars.add(Bar(mfcc, chroma, (rms / slice.size).toFloat(), bass, (flux / slice.size).toFloat(), bass))
        }
        zscore(bars)
        return bars
    }

    private fun zscore(bars: List<Bar>) {
        if (bars.isEmpty()) return
        if (bars.any { it.mfcc.size < 13 }) return
        for (c in 0 until 13) {
            var mean = 0.0
            for (b in bars) mean += b.mfcc[c]
            mean /= bars.size
            var v = 0.0
            for (b in bars) v += (b.mfcc[c] - mean) * (b.mfcc[c] - mean)
            val sd = sqrt(v / bars.size).toFloat().coerceAtLeast(1e-4f)
            for (b in bars) b.mfcc[c] = ((b.mfcc[c] - mean) / sd).toFloat()
        }
    }

    private fun mfccOf(mel: FloatArray): FloatArray {
        val out = FloatArray(13)
        for (k in 0 until 13) {
            var s = 0.0
            for (n in mel.indices) s += mel[n] * cos(PI * k * (n + 0.5) / mel.size)
            out[k] = s.toFloat()
        }
        return out
    }

    private fun chromaOf(mag: FloatArray): FloatArray {
        val chroma = FloatArray(12)
        for (k in 1 until mag.size) {
            val hz = k * RATE.toDouble() / FRAME
            if (hz < 65.0 || hz > 2093.0) continue
            val pitch = 12.0 * ln(hz / 440.0) / ln(2.0) + 69.0
            val pc = ((pitch.roundToInt() % 12) + 12) % 12
            chroma[pc] += mag[k]
        }
        var n = 0.0
        for (v in chroma) n += v * v
        val d = sqrt(n).toFloat().coerceAtLeast(1e-6f)
        for (i in chroma.indices) chroma[i] /= d
        return chroma
    }

    private fun melBank(): Array<FloatArray> {
        val bins = FRAME / 2
        val bank = Array(40) { FloatArray(bins) }
        fun hzToMel(hz: Double) = 2595.0 * ln(1.0 + hz / 700.0) / ln(10.0)
        fun melToHz(mel: Double) = 700.0 * (exp(mel * ln(10.0) / 2595.0) - 1.0)
        val low = hzToMel(30.0)
        val high = hzToMel(8000.0)
        val points = DoubleArray(42) { melToHz(low + (high - low) * it / 41.0) }
        for (m in 0 until 40) {
            val left = points[m] * FRAME / RATE
            val center = points[m + 1] * FRAME / RATE
            val right = points[m + 2] * FRAME / RATE
            for (k in 0 until bins) {
                val w = when {
                    k < left || k > right -> 0.0
                    k < center -> (k - left) / (center - left)
                    else -> (right - k) / (right - center)
                }
                bank[m][k] = w.toFloat().coerceAtLeast(0f)
            }
        }
        return bank
    }

    private fun resampledSize(size: Int, from: Int, to: Int): Int =
        if (size == 0 || from <= 0 || from == to) size else (size.toLong() * to / from).toInt().coerceAtLeast(1)

    // As in the native path, compute each new sample once at its absolute position.
    private fun fillResampledFrame(input: FloatArray, ratio: Double, start: Int, out: FloatArray) {
        val keep = if (start == 0) 0 else FRAME - HOP
        if (keep > 0) out.copyInto(out, startIndex = HOP)
        for (i in keep until FRAME) {
            val x = (start + i) * ratio
            val j = x.toInt()
            val f = (x - j).toFloat()
            val a = input[j.coerceIn(0, input.lastIndex)]
            val b = input[(j + 1).coerceIn(0, input.lastIndex)]
            out[i] = a + (b - a) * f
        }
    }

    private class Fft(private val n: Int) {
        private val rev = IntArray(n)
        init {
            var bits = 0
            var v = n
            while (v > 1) {
                bits++
                v = v shr 1
            }
            for (i in 0 until n) {
                var x = i
                var y = 0
                for (b in 0 until bits) {
                    y = (y shl 1) or (x and 1)
                    x = x shr 1
                }
                rev[i] = y
            }
        }

        fun forward(real: FloatArray, imag: FloatArray) {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) {
                    val tr = real[i]
                    real[i] = real[j]
                    real[j] = tr
                    val ti = imag[i]
                    imag[i] = imag[j]
                    imag[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val ang = -2.0 * PI / len
                val wlenR = cos(ang)
                val wlenI = sin(ang)
                var i = 0
                while (i < n) {
                    var wr = 1.0
                    var wi = 0.0
                    for (j in 0 until len / 2) {
                        val u = i + j
                        val v = u + len / 2
                        val tr = wr * real[v] - wi * imag[v]
                        val ti = wr * imag[v] + wi * real[v]
                        real[v] = (real[u] - tr).toFloat()
                        imag[v] = (imag[u] - ti).toFloat()
                        real[u] = (real[u] + tr).toFloat()
                        imag[u] = (imag[u] + ti).toFloat()
                        val nwr = wr * wlenR - wi * wlenI
                        wi = wr * wlenI + wi * wlenR
                        wr = nwr
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
