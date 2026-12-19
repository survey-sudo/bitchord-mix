package com.music.bitchord.playback.audio

import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.KaraokeProcessor
import com.music.bitchord.playback.LoudnessProcessor
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.TransitionFilterProcessor
import com.music.bitchord.playback.djmix.AudioThread
import java.util.concurrent.atomic.AtomicLong

/**
 * Composite DSP chain executing BitChord's custom audio processors in their canonical sequence:
 *
 * AudioBlock(Float32) -> KaraokeProcessor -> SpatialAudioProcessor -> EqualizerProcessor
 *   -> TransitionFilterProcessor -> LoudnessProcessor -> AudioBlock(Float32)
 *
 * Operates purely on in-place Float32 audio blocks without intermediate fixed-point quantization,
 * preserving full dynamic range and headroom.
 *
 * Loudness normalization is the last stage, and per sink on purpose: each
 * player levels the track *it* is playing, so the two sides of a crossfade are
 * each levelled for their own song — see [LoudnessProcessor]. Last because its
 * limiter has to see the signal every other stage has finished shaping.
 * That limiter is also the equaliser's: [EqualizerProcessor] only takes back
 * half of a boost, and while it is shaping the signal the limiter stays on.
 *
 * ## Staying out of the way
 *
 * Every stage here self-bypasses when its own setting is off, returning before
 * it reads a single sample rather than multiplying through by unity. With all
 * three idle the block leaves this class byte-identical to how it arrived,
 * which is what lets [PcmBoundary]'s power-of-two scaling round-trip 16- and
 * 24-bit integers unchanged — see `PrecisionAudioSink.publishOutputExactness`.
 */
class DspChain(
    val spatial: SpatialAudioProcessor = SpatialAudioProcessor(),
    val equalizer: EqualizerProcessor = EqualizerProcessor(),
    val transition: TransitionFilterProcessor = TransitionFilterProcessor(),
    val loudness: LoudnessProcessor = LoudnessProcessor(),
    /** First: the vocal mask was computed from the track as decoded, before any shaping. */
    val karaoke: KaraokeProcessor = KaraokeProcessor(),
) : FloatAudioProcessor {

    @Volatile private var currentSampleRate: Int = 0
    private val processedBlocks = AtomicLong()
    private val processedFrames = AtomicLong()

    /** Allocate/read diagnostics on a control thread; the callback only updates counters. */
    data class Diagnostics(val blocks: Long, val frames: Long, val sampleRate: Int)

    fun diagnosticSnapshot(): Diagnostics =
        Diagnostics(processedBlocks.get(), processedFrames.get(), currentSampleRate)

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.currentSampleRate = sampleRate
        karaoke.configure(sampleRate, channelCount)
        spatial.configure(sampleRate, channelCount)
        equalizer.configure(sampleRate, channelCount)
        transition.configure(sampleRate, channelCount)
        loudness.configure(sampleRate, channelCount)
    }

    /** A new track has begun gaplessly on this sink; see [LoudnessProcessor.onStreamBoundary]. */
    fun onStreamBoundary() {
        karaoke.onStreamBoundary()
        loudness.onStreamBoundary()
    }

    @AudioThread
    override fun process(block: AudioBlock) = process(block, holdMixLimiter = false)

    @AudioThread
    internal fun process(block: AudioBlock, holdMixLimiter: Boolean) {
        if (block.frameCount == 0) return

        processedBlocks.incrementAndGet()
        processedFrames.addAndGet(block.frameCount.toLong())

        karaoke.process(block)
        spatial.process(block)
        equalizer.process(block)
        transition.process(block)
        // The equaliser leaves its overs in place for the stages after it to
        // see; the loudness stage's limiter is what catches whatever survives.
        // Spatial width, transition filtering and echo can all push the mix
        // past full scale; keep the end-of-chain limiter engaged for them too.
        loudness.holdLimiter = holdMixLimiter || dspNeedsLimiter(
            equalizerShaping = equalizer.isShaping,
            spatialEnabled = spatial.enabled,
            transitionFiltering = transition.isFiltering,
            echoEngaged = transition.isEchoing,
        )

        loudness.process(block)
    }

    @Suppress("DEPRECATION")
    override fun flush() {
        karaoke.flush()
        spatial.flush()
        equalizer.flush()
        transition.flush()
        loudness.flush()
    }

    override fun reset() {
        processedBlocks.set(0L)
        processedFrames.set(0L)
        karaoke.reset()
        spatial.reset()
        equalizer.reset()
        transition.reset()
        loudness.reset()
    }
}

/** Whether any stage can lift the mix past full scale and needs the limiter. */
internal fun dspNeedsLimiter(
    equalizerShaping: Boolean,
    spatialEnabled: Boolean,
    transitionFiltering: Boolean,
    echoEngaged: Boolean,
): Boolean = equalizerShaping || spatialEnabled || transitionFiltering || echoEngaged
