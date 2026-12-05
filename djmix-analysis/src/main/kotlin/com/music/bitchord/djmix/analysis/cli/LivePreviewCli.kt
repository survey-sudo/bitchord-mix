package com.music.bitchord.djmix.analysis.cli

import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.live.BeatClock
import com.music.bitchord.djmix.core.live.LiveMixPlan
import com.music.bitchord.djmix.core.live.LivePlanner
import com.music.bitchord.djmix.core.live.LiveTrack
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Host preview for Maestro Live: analyse two audio files, map the analyses to [LiveTrack], plan A -> B
 * and dump the plan plus a 10 ms control track as JSON for `tools/live_preview/render.py`.
 *
 *   --live-preview --a A.mp3 --b B.mp3 --out plan.json --model-dir DIR [--lead-sec 60] [--prefer-bars 16] [--grid raw|fill|smooth]   (default fill)
 *
 * --grid: raw = analysed beats as is; fill = one entry per beat (dropped beats interpolated, doubled beats removed, so
 * beat index == musical beat as [BeatClock] assumes); smooth = fill + local linear regression over +-[SMOOTH_BEATS] beats
 * (removes tracker jitter, keeps slow tempo drift). The planner is never touched.
 */
object LivePreviewCli {
    private const val STEP_SEC = 0.01
    private const val MARGIN_SEC = 20.0
    private const val GRID_CONFIDENT_MIN = 0.45f // TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD (internal to :djmix-core)
    private const val VOCAL_ON = 0.5f // TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
    private const val VOCAL_FRAME_SEC = 0.02
    private const val VOCAL_MERGE_GAP_SEC = 0.75
    private const val VOCAL_MIN_SPAN_SEC = 1.0
    private const val SMOOTH_BEATS = 8

    internal class Mapped(val track: LiveTrack, val missing: List<String>, val notes: List<String>)

    fun run(args: Array<String>): Int = try {
        val o = cliOptions(args)
        val known = setOf("a", "b", "out", "model-dir", "lead-sec", "prefer-bars", "grid")
        val grid = o["grid"] ?: "fill"
        require(grid in setOf("raw", "fill", "smooth")) { "--grid must be raw, fill or smooth" }
        require(o.keys.all { it in known }) { "Unknown option: ${o.keys.first { it !in known }}" }
        val modelDir = File(o.required("model-dir"))
        val a = analyse(File(o.required("a")), "A", modelDir)
        val b = analyse(File(o.required("b")), "B", modelDir)
        val ma = toLiveTrack(a, grid)
        val mb = toLiveTrack(b, grid)
        val aNow = ma.track.end - (o["lead-sec"]?.toDouble() ?: 60.0)
        val plan = LivePlanner.plan(ma.track, mb.track, aNow, preferBars = o["prefer-bars"]?.toInt() ?: 16)
        writeJsonAtomically(File(o.required("out")), toJson(o, plan, aNow, ma, mb, grid))
        System.err.println("plan ${plan.style} bars=${plan.bars} startA=${plan.startA} endA=${plan.endA} cueB=${plan.cueB} ratio=${plan.ratio} (${plan.reason})")
        0
    } catch (failure: Exception) {
        System.err.println("LivePreviewCli: ${failure.message ?: failure::class.simpleName}")
        1
    }

    private fun analyse(file: File, label: String, modelDir: File): TrackAnalysisV3 {
        require(file.isFile) { "Missing audio file: $file" }
        val wav = File.createTempFile("live-preview-$label-", ".wav")
        try {
            val ffmpeg = ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", file.absolutePath,
                "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", "-f", "wav", wav.absolutePath)
                .redirectErrorStream(true).start()
            val log = ffmpeg.inputStream.bufferedReader().readText()
            check(ffmpeg.waitFor() == 0) { "ffmpeg failed on $file: $log" }
            val audio = WavReader.readStereoWav(wav)
            return ProductionAnalysisLoader.analyze(audio, "live-$label", modelDir).exported
        } finally {
            wav.delete()
        }
    }

    /** Fields the analysis could not supply are left null/empty and named in [Mapped.missing]. */
    internal fun toLiveTrack(v3: TrackAnalysisV3, grid: String = "fill"): Mapped {
        require(v3.isUsable) { "Analysis unusable (level=${v3.analysisLevel}, bpm=${v3.bpm}, beats=${v3.beatsMs.size})" }
        val missing = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val raw = v3.beatsMs.map { it / 1000.0 }
        val beats = when (grid) {
            "raw" -> raw
            "fill" -> fillGrid(raw, 60.0 / v3.bpm, notes)
            "smooth" -> smoothGrid(fillGrid(raw, 60.0 / v3.bpm, notes))
            else -> error("unknown grid mode $grid")
        }
        val bpb = v3.beatsPerBar

        // Bar phase: the most common (nearest beat index mod beatsPerBar) among the analysed downbeats.
        val downbeatIdx = v3.downbeatsMs.mapNotNull { ms ->
            beats.indices.minByOrNull { abs(beats[it] * 1000.0 - ms) }?.takeIf { abs(beats[it] * 1000.0 - ms) < 0.5 * 60000.0 / v3.bpm }
        }
        val phase = downbeatIdx.groupingBy { it % bpb }.eachCount().maxByOrNull { it.value }?.key
        val downbeatIndex = phase?.let { p -> downbeatIdx.first { it % bpb == p } }
        if (downbeatIndex == null) missing += "downbeatIndex"

        val sections = v3.structure.sections
        val outro = sections.firstOrNull { it.type == SectionType.OUTRO || it.type == SectionType.FADE_OUT }
        if (outro == null) missing += "outroStartSec"
        var introEnd: Long? = null
        for (s in sections) { if (s.type == SectionType.INTRO) introEnd = s.endMs else break }
        if (introEnd == null) missing += "introEndSec"

        val vocals = vocalSpans(v3.vocalPresence50fps)
        if (v3.vocalPresence50fps.isEmpty()) missing += "vocalSpans"

        val track = LiveTrack(
            durationSec = v3.durationMs / 1000.0,
            bpm = v3.bpm,
            beatsSec = beats,
            downbeatIndex = downbeatIndex,
            beatsPerBar = bpb,
            gridConfident = v3.gridConfidence >= GRID_CONFIDENT_MIN && beats.size >= 8,
            outroStartSec = outro?.let { it.startMs / 1000.0 },
            introEndSec = introEnd?.let { it / 1000.0 },
            audibleEndSec = v3.audibleEndMs / 1000.0,
            audibleStartSec = v3.silentIntroEndMs / 1000.0,
            vocalSpans = vocals,
        )
        return Mapped(track, missing, notes)
    }

    /** One entry per musical beat: gaps of k periods get k-1 interpolated beats, beats closer than half a period are dropped. */
    internal fun fillGrid(beats: List<Double>, period: Double, notes: MutableList<String>): List<Double> {
        val out = ArrayList<Double>(beats.size + beats.size / 4)
        var filled = 0
        var dropped = 0
        for (t in beats) {
            val prev = out.lastOrNull()
            if (prev == null) { out += t; continue }
            val k = ((t - prev) / period).roundToInt()
            when {
                k < 1 -> dropped++
                else -> { for (j in 1 until k) { out += prev + (t - prev) * j / k; filled++ }; out += t }
            }
        }
        if (filled > 0 || dropped > 0) notes += "grid fill: +$filled interpolated, -$dropped doubled of ${beats.size} beats"
        return out
    }

    /** Local linear regression of beat time on beat index over +-[SMOOTH_BEATS] beats (triangular weights). */
    internal fun smoothGrid(beats: List<Double>): List<Double> = List(beats.size) { i ->
        val lo = maxOf(0, i - SMOOTH_BEATS)
        val hi = minOf(beats.lastIndex, i + SMOOTH_BEATS)
        var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (j in lo..hi) {
            val w = 1.0 - abs(j - i) / (SMOOTH_BEATS + 1.0)
            val x = (j - i).toDouble()
            sw += w; sx += w * x; sy += w * beats[j]; sxx += w * x * x; sxy += w * x * beats[j]
        }
        val det = sw * sxx - sx * sx
        if (det < 1e-9) beats[i] else (sxx * sy - sx * sxy) / det
    }

    private fun vocalSpans(presence: List<Float>): List<ClosedFloatingPointRange<Double>> {
        val spans = mutableListOf<DoubleArray>()
        var start = -1
        for (i in 0..presence.size) {
            val on = i < presence.size && presence[i] >= VOCAL_ON
            if (on && start < 0) start = i
            if (!on && start >= 0) {
                val s = start * VOCAL_FRAME_SEC
                val e = i * VOCAL_FRAME_SEC
                if (spans.isNotEmpty() && s - spans.last()[1] <= VOCAL_MERGE_GAP_SEC) spans.last()[1] = e else spans += doubleArrayOf(s, e)
                start = -1
            }
        }
        return spans.filter { it[1] - it[0] >= VOCAL_MIN_SPAN_SEC }.map { it[0]..it[1] }
    }

    // ---- JSON (hand-written: NaN must be emitted bare, which Python's json reads) -------------------------

    private fun num(d: Double) = d.toString()
    private fun str(s: String) = JsonPrimitive(s).toString()
    private fun nums(l: List<Double>) = l.joinToString(",", "[", "]") { num(it) }
    private fun opt(d: Double?) = d?.let(::num) ?: "null"

    private fun trackJson(m: Mapped, file: String): String {
        val t = m.track
        return "{\"file\":${str(file)},\"durationSec\":${num(t.durationSec)},\"bpm\":${num(t.bpm)},\"beatsSec\":${nums(t.beatsSec)}," +
            "\"downbeatIndex\":${t.downbeatIndex ?: "null"},\"beatsPerBar\":${t.beatsPerBar},\"gridConfident\":${t.gridConfident}," +
            "\"outroStartSec\":${opt(t.outroStartSec)},\"introEndSec\":${opt(t.introEndSec)},\"audibleEndSec\":${opt(t.audibleEndSec)}," +
            "\"audibleStartSec\":${num(t.audibleStartSec)}," +
            "\"vocalSpans\":${t.vocalSpans.joinToString(",", "[", "]") { "[${num(it.start)},${num(it.endInclusive)}]" }}," +
            "\"missing\":${m.missing.joinToString(",", "[", "]") { str(it) }},\"notes\":${m.notes.joinToString(",", "[", "]") { str(it) }}}"
    }

    private fun toJson(o: Map<String, String>, plan: LiveMixPlan, aNow: Double, a: Mapped, b: Mapped, grid: String): String {
        val sb = StringBuilder(1 shl 20)
        sb.append("{\"plan\":{\"style\":").append(str(plan.style.name))
            .append(",\"startA\":").append(num(plan.startA)).append(",\"endA\":").append(num(plan.endA))
            .append(",\"cueB\":").append(num(plan.cueB)).append(",\"bars\":").append(plan.bars)
            .append(",\"swapA\":").append(num(plan.swapA)).append(",\"ratio\":").append(num(plan.ratio))
            .append(",\"fold\":").append(num(plan.fold)).append(",\"glideSec\":").append(num(plan.glideSec))
            .append(",\"reason\":").append(str(plan.reason)).append(",\"aNow\":").append(num(aNow)).append(",\"grid\":").append(str(grid)).append("},")
        sb.append("\"trackA\":").append(trackJson(a, o.required("a"))).append(",\"trackB\":").append(trackJson(b, o.required("b"))).append(",")
        sb.append("\"stepSec\":").append(num(STEP_SEC)).append(",\"controls\":[")
        // targetBFixed: the planner's reference with B beats per A beat = 1/fold (fold is a B-tempo multiplier, see the
        // fold note in the report); identical to targetB when fold == 1. The planner itself is left as written.
        val ca = BeatClock(a.track)
        val cb = BeatClock(b.track)
        val startBeatA = ca.beatAt(plan.startA)
        val cueBeatB = cb.beatAt(plan.cueB)
        fun fixedTarget(t: Double) = if (t > plan.endA) Double.NaN else cb.timeAt(cueBeatB + (ca.beatAt(t) - startBeatA) / plan.fold)
        val from = plan.startA - MARGIN_SEC
        val n = ((plan.endA + MARGIN_SEC - from) / STEP_SEC).roundToInt()
        for (i in 0..n) {
            val t = from + i * STEP_SEC
            val c = plan.controlsAt(t)
            if (i > 0) sb.append(',')
            sb.append("{\"aTime\":").append(num(t))
                .append(",\"gainA\":").append(c.a.gain).append(",\"bassA\":").append(c.a.bass)
                .append(",\"hpA\":").append(c.a.highPassHz).append(",\"echoA\":").append(c.a.echoSend)
                .append(",\"gainB\":").append(c.b.gain).append(",\"bassB\":").append(c.b.bass)
                .append(",\"hpB\":").append(c.b.highPassHz).append(",\"echoB\":").append(c.b.echoSend)
                .append(",\"speedB\":").append(num(c.speedB)).append(",\"targetB\":").append(num(plan.targetPositionB(t)))
                .append(",\"targetBFixed\":").append(num(fixedTarget(t)))
                .append('}')
        }
        return sb.append("]}").toString()
    }
}
