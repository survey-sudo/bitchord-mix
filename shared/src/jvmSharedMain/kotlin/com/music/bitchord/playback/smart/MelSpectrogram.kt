/*
 * Ported from Orchard (https://github.com/SFG5453/Orchard).
 *
 * Copyright (C) 2026 SFG545 (original Orchard implementation)
 * Copyright (C) 2026 Kushagra Singh (BitChord adaptation)
 *
 * Orchard's original source is licensed under the GNU Affero General Public
 * License, version 3 or later. Per AGPLv3 section 13, this file is combined
 * here into BitChord -- a work licensed under the GNU General Public
 * License, version 3 or later -- and remains itself governed by the AGPLv3
 * as part of that combination.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero
 * General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.smart

import kotlin.math.abs

/**
 * One chunk of a chunked int16 -> mel computation. Frames [outputStartFrame,
 * outputEndFrame) are copied from the chunk spectrogram at chunk frame
 * `fullFrame - chunkBaseFrame`; [sampleStart] is always a multiple of the hop
 * and interior chunks carry at least half a window (two hops) of context on
 * both sides, so every copied frame uses the direct FFT path and matches a
 * full-array compute bit-for-bit.
 */
data class Pcm16MelChunk(
    val outputStartFrame: Int,
    val outputEndFrame: Int,
    val sampleStart: Int,
    val sampleEnd: Int,
    val chunkBaseFrame: Int,
)

/** Pure chunk planner for [MelSpectrogram.computeFromPcm16] (testable without native). */
fun pcm16MelChunkPlan(
    totalSamples: Int,
    hop: Int = 441,
    half: Int = 512,
    framesPerChunk: Int = 750,
): List<Pcm16MelChunk> {
    if (totalSamples <= half + 1 || hop <= 0 || framesPerChunk <= 0) return emptyList()
    val totalFrames = totalSamples / hop + 1
    val contextFrames = (half + hop - 1) / hop
    val chunks = ArrayList<Pcm16MelChunk>()
    var outputStart = 0
    while (outputStart < totalFrames) {
        val outputEnd = minOf(totalFrames, outputStart + framesPerChunk)
        val chunkBaseFrame = if (outputStart == 0) 0 else maxOf(0, outputStart - contextFrames)
        val sampleStart = chunkBaseFrame * hop
        val isLast = outputEnd >= totalFrames
        val sampleEnd = if (isLast) totalSamples else minOf(totalSamples, (outputEnd - 1) * hop + half + 1)
        chunks += Pcm16MelChunk(outputStart, outputEnd, sampleStart, sampleEnd, chunkBaseFrame)
        outputStart = outputEnd
    }
    return chunks
}

/**
 * The log-mel front end the Beat This! model expects, backed by the native analyzer.
 *
 * Every constant is dictated by the trained network rather than chosen: it was trained on
 * torchaudio's MelSpectrogram at 22,050 Hz with n_fft 1024, hop 441 (so exactly 50 frames per
 * second), 128 Slaney mel bands from 30 Hz to 11 kHz, and `log1p(1000 * magnitude)`. A front end
 * that differs even in window convention feeds the model something it has never seen, which is why
 * this is a port of the native C++ rather than a reimplementation.
 *
 * [sampleRate] is required, not preferred: audio at any other rate is refused rather than
 * resampled here, because resampling belongs upstream where full-bandwidth samples still exist.
 */
object MelSpectrogram {

    /** True when the native library loaded. Analysis is optional, so this is a fact, not a fault. */
    val available: Boolean get() = NativeAnalysisLibrary.available

    /** Mel bands per frame; the model's input width. */
    val mels: Int by lazy { if (available) nativeMelCount() else 128 }

    /** The only sample rate the front end accepts. */
    val sampleRate: Double by lazy { if (available) nativeSampleRate() else 22_050.0 }

    /** Samples between frame starts; 441 at 22,050 Hz is exactly 20 ms. */
    val hop: Int by lazy { if (available) nativeHop() else 441 }

    /** Frames per second of output, which is what beat times are derived from. */
    val frameRate: Double get() = sampleRate / hop

    /**
     * Computes the spectrogram for contiguous mono float PCM at [sampleRate].
     *
     * Returns null when the native library is missing, the rate is wrong, or the input is shorter
     * than one padded frame. Callers treat that as "no model prediction available" rather than as
     * an error; the transition policy already degrades on absent evidence.
     */
    fun compute(samples: FloatArray, sampleRate: Double = this.sampleRate): Spectrogram? {
        if (!available || samples.isEmpty()) return null
        val (values, band) = nativeComputeWithBand(samples, sampleRate) ?: return null
        if (values.isEmpty() || values.size % mels != 0 || band.size != values.size / mels) return null
        return Spectrogram(values, band.size, mels, midBandRmsDb = band)
    }

    /**
     * Computes the same spectrogram as [compute] directly from mono 16-bit PCM
     * at [sampleRate] (22,050 Hz), converting only ~15 s overlapping chunks
     * (about 1.3 MiB of Float32 scratch) instead of allocating a full-track
     * Float32 copy. Chunk boundaries sit on hop multiples with two hops of
     * context on both sides and the last chunk ends at the track end, so the
     * stitched frames match a full-array [compute] within float rounding
     * (in practice bit-for-bit). [sampleCount] allows a capacity-sized backing
     * array whose valid prefix is shorter.
     */
    fun computeFromPcm16(
        samples: ShortArray,
        sampleRate: Double = this.sampleRate,
        sampleCount: Int = samples.size,
    ): Spectrogram? {
        if (!available || samples.isEmpty() || sampleCount <= 0) return null
        if (abs(sampleRate - this.sampleRate) > 1.0) return null
        val total = minOf(sampleCount, samples.size)
        val hopSize = hop
        val half = 512
        if (total <= half + 1) return null
        val totalFrames = total / hopSize + 1
        val melsCount = mels
        val plan = pcm16MelChunkPlan(total, hopSize, half)
        if (plan.isEmpty()) return null
        val values = FloatArray(totalFrames * melsCount)
        val band = FloatArray(totalFrames)
        for (chunk in plan) {
            val length = chunk.sampleEnd - chunk.sampleStart
            if (length <= 0) return null
            val floatChunk = FloatArray(length)
            for (i in 0 until length) {
                floatChunk[i] = samples[chunk.sampleStart + i] / 32768f
            }
            val part = compute(floatChunk, sampleRate) ?: return null
            val frames = chunk.outputEndFrame - chunk.outputStartFrame
            val firstChunkFrame = chunk.outputStartFrame - chunk.chunkBaseFrame
            val partBand = part.midBandRmsDb ?: return null
            if (part.mels != melsCount || firstChunkFrame < 0 ||
                firstChunkFrame + frames > part.frames || partBand.size != part.frames
            ) return null
            System.arraycopy(
                part.values,
                firstChunkFrame * melsCount,
                values,
                chunk.outputStartFrame * melsCount,
                frames * melsCount,
            )
            System.arraycopy(partBand, firstChunkFrame, band, chunk.outputStartFrame, frames)
        }
        return Spectrogram(values, totalFrames, melsCount, midBandRmsDb = band)
    }

    /**
     * A flattened spectrogram, row-major over frames: frame `f` band `b` lives at
     * `f * mels + b`. Flat because the only consumer hands it straight to an ONNX tensor of
     * shape `[1, frames, mels]`.
     */
    data class Spectrogram(
        val values: FloatArray,
        val frames: Int,
        val mels: Int,
        /** Optional 250 Hz–4 kHz RMS dBFS on the same centered 50 fps frame clock. */
        val midBandRmsDb: FloatArray? = null,
    ) {
        /** Seconds covered, useful for turning frame indices back into track times. */
        val durationSeconds: Double get() = frames / (sampleRate / hop)

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is Spectrogram && frames == other.frames && mels == other.mels &&
                    values.contentEquals(other.values) && midBandRmsDb.contentEquals(other.midBandRmsDb))

        override fun hashCode(): Int = 31 * (31 * (31 * values.contentHashCode() + frames) + mels) +
            midBandRmsDb.contentHashCode()
    }

    /**
     * Converts mono float PCM to [sampleRate], the only rate [compute] accepts.
     *
     * A windowed-sinc conversion rather than decimation: dropping samples would fold everything
     * above 11 kHz back into the band the mel filterbank reads, and an aliased spectrogram yields
     * a *wrong* beat grid rather than a noisy one, which the planner would then trust.
     *
     * Returns the input unchanged when the rates already match, and null when the native library
     * is missing or the rates are unusable.
     */
    fun resample(samples: FloatArray, inputRate: Double, outputRate: Double = sampleRate): FloatArray? {
        if (!available || samples.isEmpty() || inputRate <= 0 || outputRate <= 0) return null
        return nativeResample(samples, inputRate, outputRate).takeIf { it.isNotEmpty() }
    }

    /**
     * Fills [out] with what [resample] makes of the first [count] samples, from output sample [from] on, and
     * returns how many there were: fewer than [out] holds only at the end.
     */
    fun resampleRange(samples: FloatArray, count: Int, inputRate: Double, outputRate: Double, from: Int, out: FloatArray): Int {
        check(available) { "native analysis library missing" }
        return nativeResampleRange(samples, count, inputRate, outputRate, from, out)
    }

    @JvmStatic private external fun nativeComputeWithBand(samples: FloatArray, sampleRate: Double): Array<FloatArray>?
    @JvmStatic private external fun nativeResample(
        samples: FloatArray,
        inputRate: Double,
        outputRate: Double,
    ): FloatArray
    @JvmStatic private external fun nativeResampleRange(
        samples: FloatArray,
        count: Int,
        inputRate: Double,
        outputRate: Double,
        from: Int,
        out: FloatArray,
    ): Int
    @JvmStatic private external fun nativeMelCount(): Int
    @JvmStatic private external fun nativeSampleRate(): Double
    @JvmStatic private external fun nativeHop(): Int
}
