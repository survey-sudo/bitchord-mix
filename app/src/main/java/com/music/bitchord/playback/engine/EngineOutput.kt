package com.music.bitchord.playback.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.media3.common.Player
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.audio.OutputMeter
import com.music.bitchord.playback.audio.OutputMeters
import com.music.bitchord.playback.audio.PreSinkTruePeakMeter
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/** Main looper only. A transient focus loss is resumable, explicit pause never is. [change] gets the new
 * intent and the Media3 reason a listener would see for it (focus loss, or headphones coming out); [duck]
 * gets the volume factor a "may duck" request (navigation voice, a notification) asks for, 1 when it ends.
 * Ducking is the app's job, as with ExoPlayer: the music keeps playing, quieter, rather than stopping. */
internal class EngineFocus(
    private val context: Context,
    private val duck: (Float) -> Unit = {},
    private val onNoisy: () -> Unit = {},
    private val change: (Boolean, Int) -> Unit,
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BitChord:AutoMix")
    private var held = false
    private var transient = false
    /** A call or another app has the sound for now, and its end will start playback again. */
    val awaitingGain: Boolean get() = held && transient
    private var noisyRegistered = false
    /** Set by [handOffForResume]: a takeover aborted on this loss; the registered request stays
     *  alive so a real gain can resume the caller. While set, [release] is a no-op. */
    private var resumeCallback: (() -> Unit)? = null
    private var permanentLossCallback: (() -> Unit)? = null
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ event ->
            if (held) when (event) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    duck(1f)
                    val resume = resumeCallback
                    if (resume != null) {
                        resumeCallback = null
                        permanentLossCallback = null
                        release()
                        resume()
                    } else if (transient) { transient = false; change(true, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) }
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    val lost = permanentLossCallback
                    resumeCallback = null
                    permanentLossCallback = null
                    release()
                    if (lost != null) lost() else change(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck(DUCK_VOLUME)
                else -> {
                    transient = true
                    if (wake.isHeld) wake.release()
                    change(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
                }
            }
        }, Handler(Looper.getMainLooper())).build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onNoisy()
            release()
            change(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
        }
    }
    fun acquire(): Boolean {
        if (!held || transient) {
            val result = manager.requestAudioFocus(request)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                android.util.Log.w("BitChordEngine", "focus_denied result=$result")
                return false
            }
            if (!held) {
                context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                noisyRegistered = true
                held = true
            }
            transient = false
        }
        if (!wake.isHeld) wake.acquire()
        return true
    }
    fun release() {
        if (resumeCallback != null) return // handed off: the new owner releases via [abandonHandedOff]
        if (!held) return
        held = false
        transient = false
        duck(1f)
        manager.abandonAudioFocusRequest(request)
        if (noisyRegistered) {
            context.unregisterReceiver(noisy)
            noisyRegistered = false
        }
        if (wake.isHeld) wake.release()
    }

    /**
     * Keep this (already registered) request alive after a transient loss so the caller can
     * resume on a real gain instead of asking for focus again over the other app. [gain] runs
     * after this request is abandoned; [lost] runs on a permanent loss (stay paused).
     * Returns false when no transient loss is pending to hand off.
     */
    fun handOffForResume(gain: () -> Unit, lost: () -> Unit): Boolean {
        if (!held || !transient) return false
        resumeCallback = gain
        permanentLossCallback = lost
        if (noisyRegistered) {
            context.unregisterReceiver(noisy)
            noisyRegistered = false
        }
        if (wake.isHeld) wake.release()
        return true
    }

    /** Abandon a handed-off request without resuming (user play/pause/item change took over). */
    fun abandonHandedOff() {
        resumeCallback = null
        permanentLossCallback = null
        release()
    }
    companion object {
        /** ExoPlayer's own duck level, so a navigation prompt sounds the same on either path. */
        const val DUCK_VOLUME = 0.2f
        val attributes: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    }
}

/** One native producer and one nonblocking writer. Only the serial control worker
 * starts, joins or destroys them. Nothing calls Java from the native render loop. */
internal class EngineOutput(
    private val dsp: DspChain,
    /** The output the listener picked (or the preferred USB DAC); null follows the system. */
    preferredDevice: AudioDeviceInfo?,
    /** One session id for every AudioTrack this output builds, so a system equalizer or sound-effect app
     * attached to it survives a route replacement. 0 lets the platform pick (then it is not stable). */
    private val sessionId: Int,
    private val failed: (Throwable) -> Unit,
    /** Only used to open the optional ADPF performance hint session; null keeps hints off. */
    private val context: Context? = null,
) {
    /** Applied to the live AudioTrack at once and to every AudioTrack built after a route replacement. */
    @Volatile var preferred: AudioDeviceInfo? = preferredDevice
        set(value) {
            field = value
            // A track the writer thread is releasing right now just declines.
            runCatching { track?.setPreferredDevice(value) }
        }
    val handle = NativeEngine.create().also { check(it != 0L) }
    private var limiterCeiling = -1f
    fun setLimiterCeiling(ceilingDbtp: Float) {
        if (limiterCeiling == ceilingDbtp) return
        limiterCeiling = ceilingDbtp
        NativeEngine.setLimiterCeiling(handle, ceilingDbtp)
    }
    /** Protective output-bus high-pass in Hz (phone speaker); 0 disables. Safe across route changes. */
    private var transducerHighPassHz = 0f
    fun setTransducerHighPassHz(hz: Float) {
        if (transducerHighPassHz == hz) return
        transducerHighPassHz = hz
        NativeEngine.setTransducerHighPassHz(handle, hz)
    }
    /** Batch 10C bus trims; all-off state is the bit-exact bypass. Safe across route changes. */
    private var busTrimMonoBass = false
    private var busTrimPresenceDb = 0f
    private var busTrimMidDipDb = 0f
    private var busTrimHighShelfDb = 0f
    fun setTransducerBusTrim(monoBass: Boolean, presenceDb: Float, midDipDb: Float, highShelfDb: Float) {
        if (busTrimMonoBass == monoBass && busTrimPresenceDb == presenceDb &&
            busTrimMidDipDb == midDipDb && busTrimHighShelfDb == highShelfDb) return
        busTrimMonoBass = monoBass
        busTrimPresenceDb = presenceDb
        busTrimMidDipDb = midDipDb
        busTrimHighShelfDb = highShelfDb
        NativeEngine.setTransducerBusTrim(handle, monoBass, presenceDb, midDipDb, highShelfDb)
    }
    /** How far the renderer may run ahead of the playhead; the device buffer and the retained window hold all of it. */
    private val ringFrames = NativeEngine.ringFrames()
    private val ledger = UnderrunLedger()
    private val noisyTripped = AtomicBoolean(false)
    @Volatile var playing = false
        set(value) {
            if (value && !field) noisyTripped.set(false)
            field = value
            LockSupport.unpark(writer)
        }
    /** Immediately prevents queued frames from reaching a speaker route after ACTION_AUDIO_BECOMING_NOISY. */
    fun tripNoisy() {
        noisyTripped.set(true)
        playing = false
        LockSupport.unpark(writer)
    }
    @Volatile var volume = 1f
    @Volatile var head = 0L
        private set
    @Volatile var source = 0L
        private set
    @Volatile var incoming = -1L
        private set
    /** [head]/[source]/[incoming] as one atomic reading with the wall instant the writer read the head; see [ShownPositionClock]. */
    @Volatile var presentation: AudioPresentation = AudioPresentation(0L, 0L, -1L, 0L, 0L)
        private set
    /** Device frames actually heard (timestamp- or latency-compensated head, as Media3 reports it),
     *  published just before [presentation] in the same writer pass. Alignment reads this, never [head]. */
    @Volatile var heardPlayed: Long = 0L
        private set
    /** Reused timestamp probe for [heardPlayed]; touched only on the writer thread (account()). */
    private val timestampProbe = android.media.AudioTimestamp()
    /** HAL pipeline estimate for the no-timestamp fallback in account(); set per track in newTrack(). */
    @Volatile private var latencyFallbackFrames: Long = OutputBuffering.DEFAULT_HAL_FRAMES.toLong()
    /** Device head at the current flush/start: heardPlayed never goes below it (a flush discards the backlog). */
    @Volatile var trackStartFrames: Long = 0L
        private set
    /** Converged output latency (head minus heard over a continuous stretch), else the HAL estimate. */
    @Volatile var latencyEstimateFrames: Long = OutputBuffering.DEFAULT_HAL_FRAMES.toLong()
        private set
    /** Whether the current [latencyEstimateFrames] sample came from a real timestamp (not the fallback). */
    @Volatile var latencyFromTimestamp: Boolean = false
        private set
    /** Underruns of the engine's AudioTrack, counted once however many writer threads have come and gone. */
    val underruns: Int get() = ledger.total
    /** What the writer saw the last time it found a new underrun: ms since its previous pass, and ms of audio the
     * device was holding at that pass. A gap longer than the fill means the writer was held up; a short gap with
     * audio in the device means the audio server or HAL was; no fill at all means the renderer had nothing to give. */
    @Volatile var underrunGapMs = -1L
        private set
    @Volatile var underrunFillMs = -1L
        private set
    @Volatile var routes = 0
        private set
    /** Wall-clock ms when the writer last consumed a rendered audio block (0 before first block). */
    @Volatile var lastBlockWallMs = 0L
        private set
    /** Measured pre-sink true peak (dBTP) of the post-DSP samples handed to AudioTrack since [startOutput]. */
    private val truePeakMeter = PreSinkTruePeakMeter()
    @Volatile var preSinkTruePeakDbtp: Float = -120f
        private set
    private val callbackStatsBuf = LongArray(14)
    /** True while the writer is legitimately parked because playback is paused. */
    @Volatile var writerParked = true
        private set
    @Volatile private var stopping = true
    @Volatile private var writer: Thread? = null
    private var renderer: Thread? = null
    @Volatile private var renderTid = 0
    @Volatile private var track: AudioTrack? = null
    private val changed = AtomicBoolean()
    private val route = AudioRouting.OnRoutingChangedListener {
        if (it == track) {
            changed.set(true)
            LockSupport.unpark(writer)
        }
    }
    /**
     * QA capture ring (~29 s stereo float). Wave 5 PSS: allocated lazily by
     * the writer on its first rendered block (not at construction, so a
     * constructed-but-never-played engine holds nothing) and released when
     * the writer parks for pause or on [halt] — 11.5 MiB of Dalvik heap that
     * used to stay resident through every idle sample. [capture] snapshots
     * this volatile reference, so a concurrent release never tears a read:
     * the in-flight caller keeps the array it already grabbed. The writer
     * re-acquires per block, so resuming playback re-allocates a fresh ring
     * (the pre-pause window is gone; [capture] reports -1 meanwhile, its
     * existing "window unavailable" result).
     */
    @Volatile private var captureRing: FloatArray? = null

    private fun captureRingForWriter(): FloatArray =
        captureRing ?: FloatArray(30 * 48000 * 2).also { captureRing = it }

    /** Drops the QA capture ring. Writer-thread (parked) or post-join ([halt]) only. */
    private fun releaseCaptureRing() {
        captureRing = null
    }
    @Volatile private var written = 0L
    /** QA-only continuous pre-sink tap; null unless explicitly armed by [startQaPreSinkCapture]. */
    @Volatile private var qaTap: QaPreSinkWavTap? = null

    /** QA-only timebase of the capture that is running or finished last; null when none was armed on this output. */
    @Volatile var qaCaptureTimebase: (() -> QaCaptureTimebase)? = null
        private set

    /** [gain] is the track's loudness-normalization gain, the one the ExoPlayer path applies. */
    fun move(tape: Tape, frame: Long, skip: Boolean, gain: Float, token: Long): Long {
        halt()
        val start = NativeEngine.move(handle, tape.path, frame, skip, gain, token)
        check(start >= 0) { "Tape move rejected" }
        return startOutput(start, frame)
    }

    /** Same-track seek preserving the standby deck and any armed script still ahead of the new playhead. */
    fun seekActive(tape: Tape, frame: Long, gain: Float, token: Long): Pair<Long, Boolean> {
        halt()
        val kept = BooleanArray(1)
        val start = NativeEngine.seekActive(handle, tape.path, frame, gain, kept, token)
        if (start < 0) return -1L to false
        return startOutput(start, frame) to kept[0]
    }

    private val idleTapes = IdleTapeRelease()

    /**
     * Control worker only, on every poll: once a pause has lasted, gives back the tape pages playback will
     * not need soon, a small step at a time. Everything within reach of a resume stays resident, so a play
     * arriving at any point needs no preparation.
     */
    fun releaseIdleTapes(nowMs: Long = SystemClock.elapsedRealtime()) {
        idleTapes.poll(paused = !playing && writerParked && !stopping, nowMs) { restart ->
            NativeEngine.releaseIdleTapes(handle, restart)
        }?.let { android.util.Log.i("BitChordEngine", "idle tape release: ${it / 1024} KiB of tape ranges") }
    }

    private fun startOutput(start: Long, frame: Long): Long {
        idleTapes.reset()
        head = start
        heardPlayed = start
        trackStartFrames = start
        source = frame
        presentation = AudioPresentation(start, frame, -1L, SystemClock.elapsedRealtimeNanos(), 0L)
        written = start
        truePeakMeter.reset()
        preSinkTruePeakDbtp = -120f
        val device = track ?: newTrack().also { track = it }
        device.flush()
        dsp.configure(48000, 2)
        stopping = false
        renderTid = 0
        val renderTidReady = CountDownLatch(1)
        renderer = thread(name = "AutoMix-render") {
            // URGENT_AUDIO (-19): this thread renders every 480-frame block the
            // ring never waits on; at AUDIO (-16) cold-analysis worker pools
            // (ORT intra-op, decode) could stretch a block past the G4 budget.
            // Some OEMs refuse -19; fall back to AUDIO rather than lose playback.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                .recoverCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            renderTid = Process.myTid()
            renderTidReady.countDown()
            NativeEngine.run(handle)
        }
        renderTidReady.await(50, TimeUnit.MILLISECONDS)
        writer = thread(start = false, name = "AutoMix-output") {
            try { write(start) } catch (error: Exception) { if (!stopping) failed(error) }
        }
        writer!!.start()
        return start
    }

    /** Device-reported latency minus the buffer (Media3's fallback when timestamps never arrive), or null. */
    private fun reportedLatencyFrames(track: AudioTrack): Long? = runCatching {
        val ms = AudioTrack::class.java.getMethod("getLatency").invoke(track) as? Int ?: return null
        (ms.toLong() * 48L - track.bufferSizeInFrames.toLong()).coerceAtLeast(0L)
    }.getOrNull()

    private fun queryHalFrames(): Int {
        val ctx = context ?: return OutputBuffering.DEFAULT_HAL_FRAMES
        return runCatching {
            val am = ctx.getSystemService(AudioManager::class.java)
            am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it > 0 }
        }.getOrNull() ?: OutputBuffering.DEFAULT_HAL_FRAMES
    }

    private fun newTrack(): AudioTrack {
        val mask = AudioFormat.CHANNEL_OUT_STEREO
        val format = AudioFormat.ENCODING_PCM_FLOAT
        val routeKind = AudioOutputStatus.current.value.routeKind
        val halFrames = queryHalFrames()
        latencyFallbackFrames = halFrames.toLong()
        latencyEstimateFrames = halFrames.toLong()
        latencyFromTimestamp = false
        val profile = OutputBuffering.trackProfileFor(
            routeKind,
            AudioTrack.getMinBufferSize(48000, mask, format),
            halFrames,
            ringFrames,
        )
        return AudioTrack.Builder().setAudioAttributes(EngineFocus.attributes)
            .apply { if (sessionId > 0) setSessionId(sessionId) }
            .setAudioFormat(AudioFormat.Builder().setEncoding(format).setSampleRate(48000).setChannelMask(mask).build())
            .setBufferSizeInBytes(profile.bufferBytes)
            // Bluetooth stays on the power-saving deep-buffer output; direct routes use a smaller mixer buffer.
            .setPerformanceMode(profile.performanceMode)
            .setTransferMode(AudioTrack.MODE_STREAM).build().also {
                ledger.newDevice()
                preferred?.let { device -> it.setPreferredDevice(device) }
                val bufferFrames = it.bufferSizeInFrames
                reportedLatencyFrames(it)?.let { reported ->
                    latencyFallbackFrames = reported
                    if (!latencyFromTimestamp) latencyEstimateFrames = reported
                }
                val limit = OutputBuffering.startThresholdFrames(ringFrames, bufferFrames).takeIf { frames -> frames > 0 }
                val threshold = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // Set the threshold explicitly even when the platform default is 0 (no threshold) or
                    // smaller: the writer also primes before play(), but a platform threshold above our
                    // priming target must not silently keep the track stopped.
                    if (limit != null) {
                        runCatching {
                            if (it.startThresholdInFrames != limit) it.setStartThresholdInFrames(limit)
                        }
                    }
                    runCatching { it.startThresholdInFrames }.getOrNull()
                } else {
                    // Older tracks use the effective buffer size as their start threshold.
                    if (limit != null && bufferFrames > limit) it.setBufferSizeInFrames(limit)
                    null
                }
                it.addOnRoutingChangedListener(route, Handler(Looper.getMainLooper()))
                android.util.Log.i("BitChordEngine", "track route=${routeKind.name} perfMode=${profile.performanceMode} " +
                    "target=${profile.targetFrames} buffer=$bufferFrames capacity=${it.bufferCapacityInFrames} " +
                    "ring=$ringFrames startThreshold=${threshold ?: "implicit"}")
            }
    }

    private fun write(start: Long) {
        // Same class as the render thread (see startOutput): the writer's
        // per-block DSP + AudioTrack write is on the same deadline.
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            .recoverCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val block = AudioBlock(2, OutputBuffering.BLOCK_FRAMES)
        // The flag bundle's output meter (and its landing-window drop check) reads the sinks' meters;
        // the engine's own output is metered here, post-DSP like a sink, on this writer thread.
        val meter = OutputMeters.engine.also { it.configure(48000, 2, "engine") }
        // Retain post-DSP samples as well: a route replacement must not run the
        // EQ or spatial history twice over frames that were queued but not heard.
        // Size to cover the live device buffer plus one prefetch block so a full
        // device buffer never aliases an unplayed slot before a route rebuild.
        var device = checkNotNull(track)
        fun alignedPendingFrames(deviceBufferFrames: Int): Int {
            val blk = OutputBuffering.BLOCK_FRAMES
            val minFrames = maxOf(ringFrames, deviceBufferFrames) + blk
            return ((minFrames + blk - 1) / blk) * blk
        }
        fun copyIntoRing(src: FloatArray, dst: FloatArray, startFloat: Long, countFloats: Int) {
            val off = (startFloat % dst.size).toInt()
            val first = minOf(countFloats, dst.size - off)
            src.copyInto(dst, off, 0, first)
            if (first < countFloats) src.copyInto(dst, 0, first, countFloats)
        }
        var pendingFrames = alignedPendingFrames(device.bufferSizeInFrames)
        var pending = FloatArray(pendingFrames * 2)
        var base = start
        var cursor = start
        var last = 0L
        var running = false
        // A device that has already taken data and was only paused restarts here. A fresh or
        // rebuilt one is filled to its start threshold while stopped, then started, so it never
        // begins playback with only the first block queued.
        var primed = false
        // Wave 5 PSS: set once the parked-writer release (capture ring) has
        // run for this pause; cleared on resume.
        var pauseReaped = false
        var primeFrames = OutputBuffering.startThresholdFrames(ringFrames, device.bufferSizeInFrames)
        var primeStartNs = 0L
        var gain = -1f
        var routedId = 0
        var dead = false
        // For the underrun report: when this pass began, and how much audio the device held after the last one.
        var passNs = SystemClock.elapsedRealtimeNanos()
        var previousFill = 0L
        // Publish what the device has actually played. Everything that maps the playback head to a
        // source position (skips, seeks, route rewrites, the next handover) reads what this stored.
        fun account() {
            val sampledAt = SystemClock.elapsedRealtimeNanos()
            val low = device.playbackHeadPosition.toLong() and 0xffffffffL
            if (low < last && last - low > 0x80000000L) base += 0x100000000L
            last = low
            val played = (base + low).coerceIn(head, cursor)
            val own = NativeEngine.advance(handle, played)
            val next = NativeEngine.incoming(handle)
            // Heard position, the way Media3's AudioTrackPositionTracker reports it: the
            // AudioTrack timestamp when it reports a sane reading, else the raw head minus
            // the output latency. Published before the presentation commit point below.
            val tsOk = runCatching { device.getTimestamp(timestampProbe) }.getOrDefault(false)
            val nowNs = System.nanoTime()
            // The timestamp was valid at nanoTime, up to a mixer step ago: age it forward
            // (Media3's AudioTimestampPoller does the same) or the latency reads too large.
            val agedFrames = ((nowNs - timestampProbe.nanoTime).coerceAtLeast(0L) * 48L / 1_000_000L)
            val aheadOfHead = timestampProbe.framePosition + agedFrames - low
            // Heard may pass a head that moves in device steps, but never by more than a step or two:
            // beyond that the timestamp is left over from before a flush.
            val fromTimestamp = tsOk && timestampProbe.nanoTime > 0L && aheadOfHead <= OutputBuffering.MAX_HEAD_STEP_FRAMES
            // Without a sane timestamp: the raw head minus the output latency (reported latency
            // minus buffer, else one HAL buffer; as Media3 falls back).
            val heardExact = if (fromTimestamp) played + aheadOfHead else played - latencyFallbackFrames
            heardPlayed = heardExact.coerceIn(trackStartFrames, played)
            // Until audio written since the flush is really sounding, heardPlayed stands at the
            // start and head-minus-heard is only the stretch so far, not the latency.
            if (heardExact >= trackStartFrames &&
                played - trackStartFrames >= OutputBuffering.LATENCY_SAMPLE_FRAMES) {
                latencyEstimateFrames = played - heardPlayed
                latencyFromTimestamp = fromTimestamp
            }
            // Together: a reader must not pair the next song's frame with a head still before the boundary.
            source = own
            incoming = next
            head = played
            // The same pass's wall instant, published last as the commit point: one volatile
            // read by a controller-facing reader returns head, source and incoming from this
            // pass alone, plus when the pass read the device head.
            presentation = AudioPresentation(played, own, next, sampledAt, if (running && !dead) cursor - played else 0L,
                heardExact.coerceAtMost(cursor), nowNs, fromTimestamp)
            // QA render-probe runway: frames still in flight in the AudioTrack, sampled by the
            // render thread at each block start. Only while running: a priming or paused device
            // legitimately holds near-zero and must not become the window minimum. No-op in prod.
            if (running && !dead) NativeEngine.noteAudioTrackInflight(handle, cursor - played)
        }
        // Wait at most one block, and at most a quarter of the queued device audio
        // (48 frames/ms). While priming a stopped device nothing is draining, so only yield briefly
        // to the renderer rather than sleeping on frames the device is not consuming.
        fun waitForAudio() {
            val ms = if (!running && !primed) 1L else ((cursor - head) / (48 * 4)).coerceIn(1L, 10L)
            LockSupport.parkNanos(ms * 1_000_000L)
        }
        fun startPlayback() {
            device.play()
            running = true
            primed = true
            primeStartNs = 0L
        }
        // Inactivity window while priming: progress restarts it, so a slow-but-working renderer still
        // fills the threshold while a short or stalled one is started after the bounded wait.
        fun primeTimedOut(): Boolean =
            primeStartNs != 0L &&
                System.nanoTime() - primeStartNs >= OutputBuffering.PRIME_FALLBACK_NS
        // One preallocated direct buffer for every non-blocking AudioTrack write on this thread.
        val writeDirect = ByteBuffer.allocateDirect(OutputBuffering.BLOCK_FRAMES * 8).order(ByteOrder.nativeOrder())
        val writeFloats = writeDirect.asFloatBuffer()
        val adpfTids = renderTid.takeIf { it > 0 && it != Process.myTid() }
            ?.let { intArrayOf(Process.myTid(), it) }
            ?: intArrayOf(Process.myTid())
        val hint = AdpfHintSession.open(context, adpfTids)
        try {
            while (!stopping) {
                com.music.bitchord.playback.DevelopmentHooks.checkWriter(sessionId)
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val gapMs = (nowNs - passNs) / 1_000_000L
                passNs = nowNs
                if (running && (!playing || noisyTripped.get()) && !dead) { device.pause(); running = false }
                account()
                if (ledger.observe(device.underrunCount) > 0) {
                    underrunGapMs = gapMs
                    underrunFillMs = previousFill / 48
                }
                previousFill = cursor - head
                if (dead || changed.getAndSet(false)) {
                    val id = device.routedDevice?.id ?: 0
                    if (dead || (routedId != 0 && id != 0 && id != routedId)) {
                        device.removeOnRoutingChangedListener(route)
                        if (!dead) device.pause()
                        device.release()
                        device = newTrack()
                        track = device
                        val neededFrames = alignedPendingFrames(device.bufferSizeInFrames)
                        if (neededFrames > pendingFrames) {
                            val grown = FloatArray(neededFrames * 2)
                            val keepFrom = maxOf(head, written - pendingFrames)
                            for (f in keepFrom until written) {
                                val srcOff = (f * 2 % pending.size).toInt()
                                val dstOff = (f * 2 % grown.size).toInt()
                                grown[dstOff] = pending[srcOff]
                                grown[dstOff + 1] = pending[srcOff + 1]
                            }
                            pending = grown
                            pendingFrames = neededFrames
                        }
                        base = head
                        cursor = head
                        last = 0
                        running = false
                        primed = false
                        primeFrames = OutputBuffering.startThresholdFrames(ringFrames, device.bufferSizeInFrames)
                        primeStartNs = 0L
                        gain = -1f
                        dead = false
                        routes++
                    }
                    // Never wipe a known routedId when a transient callback reports null routedDevice.
                    if (id != 0) routedId = id
                }
                if (gain != volume) { gain = volume; device.setVolume(gain) }
                if (!playing || noisyTripped.get()) {
                    if (running && !dead) { device.pause(); running = false }
                    primeStartNs = 0L
                    if (!pauseReaped) {
                        pauseReaped = true
                        // Wave 5 PSS (writer parked, off the audio path): free
                        // the QA capture ring; it reallocates on resume. The
                        // tapes are released later, by [releaseIdleTapes].
                        releaseCaptureRing()
                    }
                    writerParked = true
                    LockSupport.park()
                    writerParked = false
                    continue
                }
                pauseReaped = false
                writerParked = false
                // Apply the latest volume before restarting a primed device. Its full
                // buffer won't accept a write until playback resumes.
                if (primed && !running) { device.play(); running = true }
                var workStartNs = 0L
                var processedBlock = false
                if (cursor == written) {
                    if (written - head + OutputBuffering.BLOCK_FRAMES > pendingFrames) {
                        waitForAudio(); continue
                    }
                    workStartNs = System.nanoTime()
                    val n = NativeEngine.read(handle, cursor, block.samples)
                    if (n == 0) {
                        // A short tape or stalled renderer that stops supplying blocks still starts
                        // playback after the bounded wait instead of hanging forever.
                        if (!running && !primed && playing && !noisyTripped.get() && primeTimedOut()) startPlayback()
                        waitForAudio(); continue
                    }
                    copyIntoRing(block.samples, captureRingForWriter(), cursor * 2, n * 2)
                    block.reset(n)
                    // Normalization is applied per deck inside the engine and the native true-peak limiter
                    // already sits in front of this chain, so the end-of-chain limiter stays off unless
                    // EQ, spatial or transition filtering needs it (the same rule as the ExoPlayer path).
                    dsp.process(block, holdMixLimiter = false)
                    // Measured pre-sink true peak (allocation-free, measurement only) before the QA tap.
                    truePeakMeter.onBlock(block.samples, n)
                    val truePeakDb = truePeakMeter.currentDbtp()
                    if (truePeakDb > preSinkTruePeakDbtp) preSinkTruePeakDbtp = truePeakDb
                    // QA-only pre-sink tap: exact post-DSP float32 samples handed to the AudioTrack.
                    qaTap?.push(block.samples, n, written)
                    meter.onBlock(block.samples, n, OutputMeter.NO_POSITION, true)
                    lastBlockWallMs = System.currentTimeMillis()
                    copyIntoRing(block.samples, pending, cursor * 2, n * 2)
                    written += n
                    processedBlock = true
                }
                if (!playing || noisyTripped.get()) {
                    if (processedBlock) hint?.reportWorkDuration(System.nanoTime() - workStartNs)
                    if (running && !dead) { device.pause(); running = false }
                    primeStartNs = 0L
                    if (!pauseReaped) {
                        pauseReaped = true
                        releaseCaptureRing()
                    }
                    writerParked = true
                    LockSupport.park()
                    writerParked = false
                    continue
                }
                val offset = (cursor * 2 % pending.size).toInt()
                val availableFloats = minOf(((written - cursor) * 2).toInt(), pending.size - offset)
                val chunkFloats = minOf(availableFloats, OutputBuffering.BLOCK_FRAMES * 2)
                val sentBytes: Int
                if (chunkFloats <= 0) {
                    sentBytes = 0
                } else {
                    writeFloats.clear()
                    writeFloats.put(pending, offset, chunkFloats)
                    writeDirect.position(0)
                    writeDirect.limit(chunkFloats * 4)
                    sentBytes = device.write(writeDirect, chunkFloats * 4, AudioTrack.WRITE_NON_BLOCKING)
                }
                val workElapsedNs = if (processedBlock) System.nanoTime() - workStartNs else 0L
                when {
                    sentBytes == AudioTrack.ERROR_DEAD_OBJECT -> dead = true
                    sentBytes < 0 -> error("AudioTrack.write: $sentBytes")
                    sentBytes == 0 -> {
                        // A stopped fresh track rejects data only when its buffer is full: start it.
                        // Otherwise, if the renderer has stopped producing, the bounded wait releases play().
                        if (!running && !primed && playing && !noisyTripped.get() &&
                            (chunkFloats > 0 || primeTimedOut())) {
                            startPlayback()
                        } else {
                            waitForAudio()
                        }
                    }
                    else -> {
                        if (sentBytes % 8 != 0) error("AudioTrack.write unaligned bytes: $sentBytes")
                        cursor += sentBytes / 8
                        if (!running && playing && !noisyTripped.get()) {
                            if (primed) {
                                device.play(); running = true
                            } else {
                                // Fill the stopped track to its start threshold before play(), so playback
                                // begins with the full device-buffer headroom instead of the first block.
                                val stalled = primeTimedOut()
                                if (cursor - head >= primeFrames || stalled) {
                                    startPlayback()
                                } else {
                                    // Progress is still being made: (re)start the inactivity window.
                                    primeStartNs = System.nanoTime()
                                }
                            }
                        }
                    }
                }
                if (processedBlock) hint?.reportWorkDuration(workElapsedNs)
            }
            if (!dead) {
                if (running) device.pause()
                // The device keeps consuming for a few ms after pause(), so the read above is stale and
                // the next flush would crossfade from a point already heard and replay it. Wait until the
                // head holds still (two reads 5 ms apart agree; bounded) and account for the rest.
                var previous = -1L
                for (i in 0 until 20) {
                    account()
                    if (head == previous) break
                    previous = head
                    Thread.sleep(5)
                }
            }
        } finally {
            hint?.close()
        }
    }

    /** The last ~29 s the engine rendered before the user DSP chain, as raw f32le 48 kHz stereo, or as an
     * IEEE-float WAV when [wav] is set (the flag bundle's `mix_capture.wav`). Returns the frame count, or -1
     * (no file written) when [includes], an output frame the caller needs in the window, has already left the ring,
     * or when the ring is currently released (paused-idle/[halt] — Wave 5 PSS; it reallocates on the next block). */
    fun capture(file: File, since: Long, wav: Boolean = false, includes: Long? = null): Long {
        val ring = captureRing ?: return -1L
        val end = minOf(written, head)
        val start = maxOf(since, written - ring.size / 2 + 48000)
        if (includes != null && includes < start) return -1L
        val bytes = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        file.outputStream().buffered().use { out ->
            if (wav) out.write(wavHeader((end - start).coerceAtLeast(0)))
            for (sample in start * 2 until end * 2) {
                bytes.putFloat(ring[(sample % ring.size).toInt()])
                if (!bytes.hasRemaining()) { out.write(bytes.array()); bytes.clear() }
            }
            out.write(bytes.array(), 0, bytes.position())
        }
        return (end - start).coerceAtLeast(0)
    }

    private fun wavHeader(frames: Long): ByteArray {
        val data = (frames * 8).toInt()
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(3); putShort(2); putInt(48000); putInt(48000 * 8)
            putShort(8); putShort(32)
            put("data".toByteArray()); putInt(data)
        }.array()
    }

    /** QA-only, default-OFF: arms a continuous tap of the exact post-DSP samples handed to the AudioTrack. */
    @Synchronized fun startQaPreSinkCapture(file: File) {
        stopQaPreSinkCapture()
        val tap = QaPreSinkWavTap(file).start()
        qaCaptureTimebase = tap::timebase
        qaTap = tap
    }

    /** QA-only: disarms the pre-sink tap, patches the WAV header, and returns frames written (0 when not armed). */
    @Synchronized fun stopQaPreSinkCapture(): Long {
        val tap = qaTap ?: return 0L
        qaTap = null
        return tap.close()
    }

    /** QA/G4: fills [out] with the lock-free native callback histogram + lostEvents + ERB stats. */
    fun fillCallbackStats(out: LongArray = callbackStatsBuf): LongArray {
        NativeEngine.callbackStats(handle, out)
        return out
    }

    fun callbackStats(): LongArray = fillCallbackStats(LongArray(14))

    /** QA STATUS only: slow render block evidence; 0 values in prod, where the native probe is compiled out. */
    fun fillRenderProbe(out: LongArray): Int = NativeEngine.renderProbe(handle, out)

    /** QA STATUS only: CallbackGapProbe layout in render_probe.h; 0 values in prod. */
    fun fillCallbackGapProbe(out: LongArray): Int = NativeEngine.callbackGapProbe(handle, out)

    /** Refresh the process-wide QA diagnostics snapshot from this output (throttled by the poll loop). */
    fun refreshQaMetrics(throttleMs: Long = 100L) = EngineQaMetrics.refresh(this, throttleMs)

    fun halt() {
        stopping = true
        writerParked = true
        LockSupport.unpark(writer)
        NativeEngine.stop(handle)
        renderer?.join()
        writer?.join()
        renderer = null
        writer = null
        stopQaPreSinkCapture()
        // Wave 5 PSS: writer and renderer are joined and the native engine
        // is stopped, so releasing the capture ring cannot race a writer.
        releaseCaptureRing()
    }
    fun close() {
        halt()
        track?.removeOnRoutingChangedListener(route)
        track?.release()
        NativeEngine.destroy(handle)
    }
}

/**
 * Where a QA capture sits on the engine's cumulative frame axis (the axis of `engine.script_started` and
 * `engine.handover` frames). WAV frame k is engine frame [startFrame] + k only while [discontinuities] and
 * [droppedFrames] are both 0; anything else makes the capture unusable for frame-exact checks.
 */
internal data class QaCaptureTimebase(
    /** Engine frame of WAV sample 0, or -1 before the first block. */
    val startFrame: Long,
    /** Engine frame just past the last block offered to the tap, or -1 before the first block. */
    val endFrame: Long,
    val discontinuities: Long,
    val droppedFrames: Long,
    val failed: Boolean,
)

/**
 * QA-only continuous pre-sink WAV tap: 48 kHz, stereo, IEEE-float32.
 *
 * The audio writer thread pushes each post-DSP block into a preallocated bounded ring without blocking or
 * allocating; a small background thread drains it to disk. The WAV header is patched with the exact RIFF/data
 * byte lengths when [close] finishes. Nothing here runs unless explicitly started.
 */
internal class QaPreSinkWavTap(private val file: File) {
    private val capacityFrames = CAPACITY_FRAMES
    private val ring = FloatArray(capacityFrames * 2)
    /** Monotonic totals written by the single producer/consumer; only their difference is meaningful. */
    @Volatile private var produced = 0L
    @Volatile private var consumed = 0L
    @Volatile private var stopping = false
    @Volatile private var started = false
    @Volatile private var framesWritten = 0L
    @Volatile private var dropped = 0L
    @Volatile var failure: Throwable? = null
        private set
    private val stop = AtomicBoolean(false)
    @Volatile private var thread: Thread? = null

    val droppedFrames: Long get() = dropped

    // Written only by the audio writer thread in [push].
    @Volatile private var firstEngineFrame = -1L
    @Volatile private var nextEngineFrame = -1L
    @Volatile private var breaks = 0L

    fun timebase() = QaCaptureTimebase(firstEngineFrame, nextEngineFrame, breaks, dropped, failure != null)

    @Synchronized fun start(): QaPreSinkWavTap {
        if (started) return this
        file.parentFile?.mkdirs()
        started = true
        val t = Thread({ drainLoop() }, "AutoMix-qa-wav").apply {
            isDaemon = true
            start()
        }
        thread = t
        return this
    }

    /** Audio-thread entry point: copies up to the free ring space and drops overflow; never blocks or allocates. */
    fun push(samples: FloatArray, frames: Int, engineFrame: Long) {
        if (!started || frames <= 0) return
        if (firstEngineFrame < 0) firstEngineFrame = engineFrame
        else if (engineFrame != nextEngineFrame) breaks += 1
        nextEngineFrame = engineFrame + frames
        val p = produced
        val c = consumed
        val free = capacityFrames - (p - c)
        if (free <= 0) {
            dropped += frames
            return
        }
        val take = minOf(frames, free.toInt())
        var src = 0
        var dst = ((p % capacityFrames).toInt()) * 2
        for (f in 0 until take) {
            ring[dst] = samples[src]
            ring[dst + 1] = samples[src + 1]
            src += 2
            dst += 2
            if (dst == ring.size) dst = 0
        }
        produced = p + take
        if (take < frames) dropped += (frames - take)
    }

    @Synchronized fun close(): Long {
        if (!started) return 0L
        val t = thread
        if (stop.compareAndSet(false, true)) {
            stopping = true
            if (t != null) LockSupport.unpark(t)
            t?.join()
        }
        return framesWritten
    }

    private fun drainLoop() {
        val bytes = ByteBuffer.allocate(CHUNK_FRAMES * BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN)
        var stream: BufferedOutputStream? = null
        var localFrames = 0L
        try {
            val out = file.outputStream().buffered(64 * 1024)
            stream = out
            out.write(wavHeader(0L))
            var finalDrain = false
            while (true) {
                val p = produced
                val c = consumed
                if (c < p) {
                    val available = (p - c).toInt()
                    val startFrame = (c % capacityFrames).toInt()
                    val first = minOf(available, capacityFrames - startFrame)
                    writeFrames(out, bytes, startFrame, first)
                    if (first < available) writeFrames(out, bytes, 0, available - first)
                    consumed = c + available
                    localFrames += available
                    continue
                }
                if (stopping) {
                    // Give an in-flight push one more chance to publish before closing the file.
                    if (!finalDrain) {
                        finalDrain = true
                        Thread.yield()
                        continue
                    }
                    break
                }
                LockSupport.parkNanos(1_000_000L)
            }
            out.flush()
            out.close()
            stream = null
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0)
                raf.write(wavHeader(localFrames * BYTES_PER_FRAME))
            }
            framesWritten = localFrames
        } catch (t: Throwable) {
            failure = t
            runCatching { stream?.close() }
        }
    }

    private fun writeFrames(out: BufferedOutputStream, bytes: ByteBuffer, startFrame: Int, frames: Int) {
        var idx = startFrame * 2
        var remaining = frames
        while (remaining > 0) {
            if (!bytes.hasRemaining()) {
                out.write(bytes.array(), 0, bytes.position())
                bytes.clear()
            }
            val roomFloats = bytes.remaining() / 4
            val takeFloats = minOf(remaining * 2, roomFloats)
            for (i in 0 until takeFloats) {
                bytes.putFloat(ring[idx])
                idx += 1
                if (idx == ring.size) idx = 0
            }
            remaining -= takeFloats / 2
        }
        out.write(bytes.array(), 0, bytes.position())
        bytes.clear()
    }

    companion object {
        private const val CAPACITY_FRAMES = 96_000 // 2 s @ 48 kHz stereo float32
        private const val CHUNK_FRAMES = 1_024
        private const val BYTES_PER_FRAME = 8
        private const val SAMPLE_RATE = 48_000
        private const val HEADER_BYTES = 44

        /** 44-byte canonical IEEE-float 48 kHz stereo WAV header for [dataBytes] payload bytes. */
        fun wavHeader(dataBytes: Long): ByteArray {
            val data = dataBytes.coerceIn(0L, (Int.MAX_VALUE - 36).toLong()).toInt()
            return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + data)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(3)
                putShort(2)
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * BYTES_PER_FRAME)
                putShort(BYTES_PER_FRAME.toShort())
                putShort(32)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(data)
            }.array()
        }
    }
}
