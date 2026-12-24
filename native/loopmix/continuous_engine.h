// BitChord E0: persistent native two-deck continuous mixer engine.
// One monotonic engine clock, two deck slots reading TapeSource spans,
// one persistent vc108 LookaheadTruePeakLimiter (constant 144-frame latency
// across solo and script frames), lock-free script arm/withdraw/commit,
// and exact observed TerminalHandoffState events.
//
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.
#pragma once

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <utility>
#include <vector>

#include "loopmix/club_dsp_rack.h"
#include "loopmix/loop_mix_renderer.h"
#include "loopmix/spsc_ring.h"

namespace bitchord::loopmix {

/**
 * Read-only stereo interleaved float32 source span backed by either mmap or an
 * owned vector, with an atomic coverage watermark (decodedFrames).
 * Reads past decodedFrames return silence and flag starvation.
 */
class TapeSource {
 public:
  TapeSource() = default;
  ~TapeSource();
  TapeSource(const TapeSource&) = delete;
  TapeSource& operator=(const TapeSource&) = delete;

  bool openMmap(const std::string& path, int sampleRate, std::string& err);
  void openOwned(std::vector<float> interleaved, int sampleRate, const std::string& id = "");

  const float* data() const { return data_; }
  /** Real frame count; for a tape still being written, the capacity until the writer finishes. */
  int64_t totalFrames() const {
    return sharedTotal_ ? __atomic_load_n(sharedTotal_, __ATOMIC_ACQUIRE) : totalFrames_;
  }
  int64_t decodedFrames() const {
    return sharedDecoded_ ? __atomic_load_n(sharedDecoded_, __ATOMIC_ACQUIRE) : decodedFrames_.load(std::memory_order_acquire);
  }
  void setDecodedFrames(int64_t frames) { decodedFrames_.store(frames, std::memory_order_release); }
  int sampleRate() const { return sampleRate_; }
  const std::string& id() const { return id_; }
  bool valid() const { return data_ != nullptr && totalFrames_ > 0; }

  /** Read one stereo frame safely against the coverage watermark; false if starved (decode behind) or past
   * the end. The watermark is loaded first with acquire ordering: only frames below it are ever touched. */
  inline bool readFrame(int64_t frame, float& outL, float& outR, bool& starved) const {
    if (frame >= 0) {
      const int64_t cov = decodedFrames();
      if (frame < cov) {
        const size_t idx = static_cast<size_t>(frame) * 2;
        outL = data_[idx];
        outR = data_[idx + 1];
        return true;
      }
      if (frame < totalFrames()) starved = true;
    }
    outL = 0.f;
    outR = 0.f;
    return false;
  }

  /** Slice planar stereo window [startFrame, startFrame + count) for a prepared script renderer. */
  bool slicePlanar(int64_t startFrame, int count, std::vector<float>& left, std::vector<float>& right) const;

  /**
   * Ask the kernel to readahead [fromFrame, fromFrame + framesAhead) of the mmap
   * (MADV_WILLNEED), rate-limited to one window per half-window of playback.
   * CONTROL/WORKER THREADS ONLY — never call from the audio render thread:
   * madvise takes mmap_lock and issues readahead synchronously, which can
   * stall produce() under mmap/munmap contention. Callers off the audio
   * thread queue windows ahead of the read position (open, script prepare,
   * deck loads, ContinuousEngine::collectRetired rolling) so a first touch
   * faults on resident pages. No-op for owned tapes.
   */
  void prefetch(int64_t fromFrame, int64_t framesAhead) const;

  /** The mapped file as (device, inode), {0, 0} for an owned tape. Two decks of one song map one file twice. */
  using FileKey = std::pair<uint64_t, uint64_t>;
  FileKey fileKey() const { return fileKey_; }

  // ---- Idle release (ContinuousEngine::releaseIdleTapePages). Control thread only. Frame ranges are
  // clipped to the decode watermark and shrunk inwards to whole pages, so the header page, the page the
  // writer is appending to and any page shared with a neighbouring range are never touched.
  /** Write the range's dirty pages back and wait: only clean pages can leave the page cache. */
  void syncPages(int64_t fromFrame, int64_t toFrame) const;
  /** Unmap the range's pages from this mapping. The next read faults the same bytes back in. */
  void unmapPages(int64_t fromFrame, int64_t toFrame) const;
  /** Evict the range from the page cache. Pages that are dirty or still mapped anywhere stay. */
  void evictPages(int64_t fromFrame, int64_t toFrame) const;

  /**
   * Evict a whole tape file that nothing in this process maps; false (and nothing done) when something
   * does. A mapped tape belongs to the engine's idle release: a whole-file eviction cannot drop pages the
   * engine has touched, but it does drop the ones only read ahead for the next seconds of playback.
   */
  static bool evictUnmappedFile(const std::string& path);

 private:
  bool pageSpan(int64_t fromFrame, int64_t toFrame, size_t& offset, size_t& length) const;
  void close();

  std::string id_;
  int sampleRate_ = 48000;
  const float* data_ = nullptr;
  int64_t totalFrames_ = 0;
  std::atomic<int64_t> decodedFrames_{0};
  int fd_ = -1;
  FileKey fileKey_{0, 0};
  void* mapped_ = nullptr;
  size_t mappedBytes_ = 0;
  std::vector<float> owned_;
  const int64_t* sharedDecoded_ = nullptr;
  const int64_t* sharedTotal_ = nullptr;
  // Last prefetch window [prefetchFrom_, prefetchUpTo_) issued by prefetch();
  // relaxed atomics (control/worker threads only, races at worst duplicate a
  // madvise). Reset on close().
  mutable std::atomic<int64_t> prefetchFrom_{0}, prefetchUpTo_{0};
};

/** Exact observed terminal state emitted by ContinuousEngine at HANDOVER. */
struct ObservedTerminalHandoff {
  int64_t firstStillPlayableInFrame = 0;
  int64_t outConsumedStartFrame = 0;
  int64_t outConsumedEndFrame = 0;
  int64_t inConsumedStartFrame = 0;
  int64_t inConsumedEndFrame = 0;
  int64_t handoverRenderFrame = 0;
};

/**
 * The moments of one transition, read off the script it plays (local mix frames from the script's
 * origin; -1 when the script has no such moment). One timeline for every consumer: the player shows
 * B as playing from [takeover], the cover lands there, the glow runs from [firstIn] to [outSilent].
 */
struct ScriptTimeline {
  int64_t firstIn = -1;           // B's first audible frame
  int64_t takeover = -1;          // first frame where B is at least as present as A
  int64_t outSilent = -1;         // first frame after the takeover where A is below -60 dB
  int64_t takeoverInSource = -1;  // B's own track frame at the takeover
};

/**
 * The mix the engine holds right now, in engine frames (the one clock the output plays on), as the
 * render thread last left it. It is state, not a message: a seek, a re-plan or a withdrawal changes
 * it in place, so a reader polling it can never be left on moments the engine no longer plays.
 */
struct LiveMix {
  enum State : int64_t { NONE = 0, ARMED = 1, COMMITTED = 2, RUNNING = 3, FALLBACK_ARMED = 4, FALLBACK_RUNNING = 5 };
  int64_t state = NONE;
  int64_t generation = 0;
  int64_t idHash = 0;       // FNV-1a 64 of the script id (0 for the safety-net fade)
  int64_t origin = -1;      // first frame of the mix
  int64_t end = -1;         // the handover: the engine moves to B's deck here
  int64_t firstIn = -1;     // B first heard
  int64_t takeover = -1;    // B at least as present as A
  int64_t outSilent = -1;   // A gone
  int64_t takeoverInSource = -1;  // B's own track frame at the takeover
  static constexpr int kFields = 10;
};

/** FNV-1a 64 of [text]; the player computes the same for a plan id. */
int64_t scriptIdHash(std::string_view text);

struct EngineEvent {
  enum class Type {
    SCRIPT_ARMED,
    SWAP_REFUSED,
    SCRIPT_COMMITTED,
    SCRIPT_STARTED,
    FIRST_IN_AUDIBLE,
    HANDOVER,
    SCRIPT_ENDED,
    DECK_ROLES_SWAPPED,
    QUEUE_ENDED,
    GAPLESS_BOUNDARY,
    TAPE_STARVED,
    // Safety-net crossfade (no planned mix armed): accepted, begun, refused.
    FALLBACK_ARMED,
    FALLBACK_STARTED,
    FALLBACK_REFUSED,
    // The armed script's moments ([ScriptTimeline]); follows its SCRIPT_ARMED.
    SCRIPT_TIMELINE,
  };

  Type type = Type::SCRIPT_STARTED;
  int64_t engineFrame = 0;
  int64_t generation = 0;
  char scriptId[160]{};
  char trackOutId[256]{};
  char trackInId[256]{};
  char detail[64]{};
  bool hasTerminal = false;
  ObservedTerminalHandoff terminal;
  int64_t origin = 0, horizon = 0, firstAudibleChange = 0, inSourceFrame = 0;
  ScriptTimeline timeline;
  EngineEvent() = default;
  EngineEvent(Type type, int64_t frame, int64_t gen, std::string_view script,
              std::string_view out, std::string_view in, const char* detail,
              bool terminalPresent, ObservedTerminalHandoff terminalState);
};

/**
 * Worker-prepared transition script placed on the continuous engine timeline.
 * Owns a prepared Renderer configured with setExternalLimiter(true) so all
 * audio flows through ContinuousEngine's single persistent bus limiter.
 */
struct PreparedScript {
  std::string scriptId;
  int64_t generation = 0;
  int64_t originEngineFrame = 0;
  int64_t horizonEngineFrame = 0;
  int64_t endEngineFrame = 0;  // originEngineFrame + handoverMixFrame
  int64_t outStartSourceFrame = 0;
  int64_t outEndSourceFrame = 0;
  int64_t inStartSourceFrame = 0;
  int64_t handoverInSourceFrame = 0;
  int64_t handoverMixFrame = 0;
  // When true, applyCommands() anchors originEngineFrame/horizon/end to the active deck's live
  // sourceFrame on the render thread so an in-place seek while arming never misaligns the mix.
  bool anchorToActiveDeck = false;
  // Source frames each deck was bound to at prepare time: loops, rolls and freezes can read any of them.
  // Written once by prepareContinuousScript.
  int64_t outRegionStart = 0, outRegionEnd = 0;
  int64_t inRegionStart = 0, inRegionEnd = 0;
  bool outUsesStretch = false;
  bool inUsesStretch = false;
  float inDeckEndGain = 1.f;
  // Loudness scale of the mix: the legacy path runs the whole mix through the outgoing track's
  // loudness stage, and the renderer's incoming level already holds loudIn/loudOut.
  float outGain = 1.f;
  float inGain = 1.f;  // loudness of the incoming track on its own: where its post-handover level settles
  bool firstInEmitted = false;
  // Which deck loads the script was prepared against (see ContinuousEngine::loadActiveDeck). Two
  // decks of the same song ([A, A]) share a path, never a token; 0 = untagged, matched by path alone.
  uint64_t outToken = 0;
  uint64_t inToken = 0;
  ScriptTimeline timeline;
  int64_t idHash = 0;
  // Samples [0, primedHeadFrames) already rendered by the uniform preroll block crossing frame 0.
  std::vector<float> primedHead;
  int primedHeadFrames = 0;
  // Fixed staging buffer so Renderer::render() always sees uniform blocks regardless of
  // callback buffer size or originEngineFrame alignment. 256 frames (5.33 ms) matches both
  // OutputRing::kBlock=480 sub-blocks and Renderer::render's canonical 256-frame club slices:
  // a 1024-frame chunk rendered inside one 480-frame callback made produce() alternate
  // memcpy-only blocks with >2x bursts (the M6 handover-window p99 failure); 256-frame
  // chunks spread exactly the 480 frames each callback needs, no more.
  static constexpr int kRenderChunkFrames = 256;
  std::array<float, kRenderChunkFrames * 2> chunkBuf{};
  int64_t nextRenderFrame = 0;
  int chunkReadPos = 0;
  int chunkValidFrames = 0;
  std::shared_ptr<TapeSource> outTape;
  std::shared_ptr<TapeSource> inTape;
  std::unique_ptr<Renderer> renderer;

  // ---- Pre-render ring (worker thread produces, audio thread consumes) ----
  // The expensive Renderer::render() work (stretch + LR4 + ERB/stems) used to
  // run synchronously inside OutputRing::produce(), costing ~3-4 ms per
  // 480-frame callback on Helio G99 during handovers. A dedicated worker now
  // renders the same sequential 256-frame chunks ahead of the playhead into
  // this preallocated SPSC ring; the audio thread only memcpy's published
  // blocks (plus the unchanged limiter/trim chain). Chunk sequence, sizes and
  // order are identical to the synchronous path, so output stays bit-exact.
  static constexpr int64_t kPreRenderBlocks = 128;  // 128*256 frames ~= 682 ms @48k
  struct PreRenderBlock {
    std::array<float, kRenderChunkFrames * 2> pcm{};
    std::array<int64_t, kRenderChunkFrames> sourceFrames{};
    std::array<int64_t, kRenderChunkFrames> incomingFrames{};
  };
  std::array<PreRenderBlock, static_cast<size_t>(kPreRenderBlocks)> preBlocks{};
  // Serializes chunk production between the worker and the audio thread's
  // empty-ring fallback. Held only for one 256-frame render, never on the
  // audio fast path (block available -> atomics + memcpy only).
  std::mutex preRenderMutex;
  // Producer state (preRenderMutex domain; mirrors published for lock-free reads).
  int64_t preNextLocal = 0;
  std::atomic<int64_t> preProducedLocal{0};
  std::atomic<int64_t> prePublishedBlocks{0};  // release-published by producer
  std::atomic<int64_t> preConsumedBlocks{0};   // release-published by audio consumer
  std::atomic<bool> preCancelled{false};
  std::atomic<int64_t> preLimitLocal{0};  // handoverMixFrame + post-script fade tail
  // Consumer state (audio thread only, after the arm-time reset).
  int64_t preReadLocal = 0;
  // Per-frame position metadata for the primed head, filled at prepare time
  // (or lazily by the first producer) so the audio thread never reads the
  // renderer's decks while the worker renders.
  std::vector<int64_t> primedSource;
  std::vector<int64_t> primedIncoming;
  std::atomic<bool> prePrimedMetaDone{false};  // set at prepare time or by first producer
  // Script metadata computed by the producer before publishing the block(s)
  // that need it; -1 until known. Release/acquire paired with block publish.
  std::atomic<int64_t> preFirstInLocal{-1};
  std::atomic<int64_t> preFirstInSource{0};
  std::atomic<int64_t> preTerminalOutEnd{-1};
  // Opt-in callback-safety prototype: whole transition is written once into this RAM cache
  // before it can be armed; the render thread never produces, locks or waits for it.
  bool prebufferWholeScript = false;
  std::vector<PreRenderBlock> callbackBlocks;
};

/** The script's moments, read off its own fader and band lanes. */
ScriptTimeline readScriptTimeline(const Renderer& renderer, int64_t handoverMixFrame, int sampleRate);

std::shared_ptr<PreparedScript> prepareContinuousScript(std::unique_ptr<Renderer> renderer,
    const std::string& id, int64_t generation, int64_t origin, double handoverSec,
    double handoverTrackSec, std::shared_ptr<TapeSource> out, std::shared_ptr<TapeSource> in,
    std::string& error, float outGain = 1.f, float inGain = 1.f);

class ContinuousEngine {
 public:
  explicit ContinuousEngine(int sampleRate = 48000, float ceilingDbtp = -1.0f);
  ~ContinuousEngine();

  int sampleRate() const { return sampleRate_; }
  int64_t engineFrame() const { return publishedFrame_.load(std::memory_order_acquire); }
  int64_t currentSourceFrame() const { return publishedSource_.load(std::memory_order_acquire); }
  // Output frames spent waiting for the current song. The engine clock keeps
  // ticking through silence, but the source position and musical cues must not.
  int64_t bufferedSilence() const { return bufferedSilence_.load(std::memory_order_acquire); }
  int limiterLatencyFrames() const { return limiter_.latencyFrames(); }
  /** Live bus-limiter ceiling; -1.0 dBTP is the default and bit-identical to the old constant. */
  void setLimiterCeilingDbtp(float ceilingDbtp);
  /**
   * Live protective high-pass on the output bus (phone speaker): 24 dB/oct, wet/dry crossfaded
   * over 20 ms. <= 0 disables and is a bit-exact bypass; values are clamped to [40, 400] Hz.
   * Thread-safe: the render thread picks the value up on its next block.
   */
  void setTransducerHighPassHz(float hz);
  /**
   * Live output-bus trims (Batch 10C): mono-bass < 300 Hz (phone speaker),
   * vocal-presence peaking dB (speaker, overlaps only), mid-overlap dip dB
   * (speaker, long blends only: a running script of >= 15 s), and legacy-
   * Bluetooth high-shelf dB (overlaps only). Zero values are bit-exact bypasses.
   * Thread-safe: picked up on the render thread's next block.
   */
  void setTransducerBusTrim(bool monoBass, float presenceDb, float midDipDb, float highShelfDb);

  /**
   * Load initial active deck tape (before rendering starts). [token] is the caller's monotonic id of this
   * deck load: a seek or a script is only taken by the deck it was made for, so one song queued twice in a
   * row is two decks, not one path. 0 = untagged (then the path alone identifies the deck).
   */
  void loadActiveDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame = 0, float gain = 1.0f,
                      uint64_t token = 0);
  /** Load standby/next deck tape for gapless or script handoff. */
  bool loadNextDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame = 0, float gain = 1.0f,
                    uint64_t token = 0);

  /**
   * Arm a worker-prepared script. Succeeds only if horizon > engineFrame_.
   * Returns false and emits SWAP_REFUSED otherwise.
   */
  bool armScript(std::shared_ptr<PreparedScript> script);

  /** Withdraw armed script if before horizon; optionally clear the standby deck when successor changes or stops. */
  bool withdrawScript(int64_t generation, bool clearNext = false);
  /**
   * The bottom rung of the mix ladder. When no planned mix is armed, fade the active deck out and the
   * standby deck in, equal-power, from [startSourceFrame] on the active deck over [lengthFrames], then
   * hand over to the standby deck at the point it reached (a GAPLESS_BOUNDARY with detail
   * "fallback_fade"). A planned script always wins: the fade never starts while one is armed or running,
   * and a script cannot arm once the fade has begun. Without this the ladder's floor was the gapless
   * join, which plays A to its end and only then starts B.
   */
  bool armFallbackFade(int64_t generation, int64_t startSourceFrame, int64_t lengthFrames);
  // Control thread, only after joining render. Drain before retrying a saturated move.
  void drainStopped() { applyCommands(); collectRetired(); }
  /** Solo frames a move or seek reads ahead on the control thread: the output ring refills its whole depth
   * at once afterwards, faster than the worker can follow (OutputRing asserts this covers it). */
  static constexpr int kStoppedPrimeFrames = 94 * 256;
  bool moveTo(std::shared_ptr<TapeSource> tape, int64_t sourceFrame, float gain = 1.f, uint64_t token = 0);
  /** In-place seek within the active deck: preserves the standby deck and re-anchors any still-valid armed script. */
  bool seekActiveDeck(int64_t sourceFrame, float gain = 1.f);
  /** Control thread only, while render is stopped. */
  int64_t activeDeckFrames() const { return decks_[activeDeck_].tape ? decks_[activeDeck_].tape->totalFrames() : -1; }
  std::string_view activeDeckId() const { return decks_[activeDeck_].tape ? std::string_view(decks_[activeDeck_].tape->id()) : std::string_view{}; }
  /** Control thread only, while render is stopped: whether the active deck is this load ([token]) of tape [id]. */
  bool activeDeckIs(uint64_t token, std::string_view id) const { return sameDeck(decks_[activeDeck_], token, id); }
  bool hasArmedScript() const { return armedScript_ != nullptr; }
  void requeueEvent(const EngineEvent& ev) { emit(ev); }

  /**
   * Render [frames] stereo frames continuously on the single engine clock.
   * If [preLimiterInterleaved] is non-null, writes the exact pre-limiter bus
   * samples (for Acceptance #2 solo bit-transparency verification).
   * Returns true while audio remains (false once active deck reaches EOF with no next deck).
   */
  bool renderBlock(float* outInterleaved, int frames, float* preLimiterInterleaved = nullptr,
                   int64_t* sourceFrames = nullptr, int64_t* incomingFrames = nullptr);

  /**
   * Pre-render worker on/off (default on). Control thread only, before
   * rendering starts: off restores the fully synchronous render path
   * (bit-identical output either way; off exists for debugging and for
   * host tests that want a single-threaded engine).
   */
  void setPreRenderEnabled(bool enabled);
  bool preRenderEnabled() const { return preRenderEnabled_.load(std::memory_order_acquire); }
  // Host prototype only, default off. Admission must happen before scripts are armed.
  void setCallbackPrepared(bool enabled);
  bool callbackPrepared() const { return callbackSafe_.load(std::memory_order_acquire); }
  uint64_t callbackContractViolations() const { return callbackViolations_.load(std::memory_order_relaxed); }
  uint64_t callbackMappedReads() const { return callbackMappedReads_.load(std::memory_order_relaxed); }
  size_t callbackCachedBytes() const {
    return callbackCachedBytes_.load(std::memory_order_acquire);
  }
  /** Blocks the audio thread had to render itself because the ring was empty. */
  uint64_t preRenderFallbackBlocks() const { return preFallback_.load(std::memory_order_relaxed); }
  /** Consume calls that found their block unpublished and had to wait/help. */
  uint64_t preRenderWaitEvents() const { return preWaits_.load(std::memory_order_relaxed); }
  /** Blocks zero-filled because production stopped short (must stay 0). */
  uint64_t preRenderUnderruns() const { return preUnderruns_.load(std::memory_order_relaxed); }
  /** Solo frames copied from the off-audio pre-reader ring (steady state). */
  uint64_t soloRingHits() const { return soloHits_.load(std::memory_order_relaxed); }
  /** Solo frames that fell back to a direct tape read (unprimed miss only). */
  uint64_t soloDirectFallbacks() const { return soloFallbacks_.load(std::memory_order_relaxed); }
  void resetPreRenderStats() {
    preFallback_.store(0, std::memory_order_relaxed);
    preWaits_.store(0, std::memory_order_relaxed);
    preUnderruns_.store(0, std::memory_order_relaxed);
  }

  bool popEvent(EngineEvent& event) { return events_.pop(event); }
  /** Any thread: the mix as the render thread last published it (see [LiveMix]). */
  LiveMix liveMix() const;
  uint64_t lostEvents() const { return lostEvents_.load(); }
  bool isFinished() const { return publishedFinished_.load(std::memory_order_acquire); }
  /** Sole control-worker call. All resource destruction occurs here or after render has stopped. */
  void collectRetired();

  /**
   * One bounded step (at most kIdleReleaseFrames) of giving back the resident tape pages a paused engine
   * does not need: unmapped from every deck and script that maps the file, then evicted from the page
   * cache. Same thread as collectRetired(). [restart] begins a new pass over all tapes.
   * Returns the bytes of the range released, 0 when this step released nothing but the pass goes on, and
   * -1 when the pass is complete.
   *
   * Never releases what the next seconds can read (see tapeKeepWindows), so it needs no handshake with a
   * resume: playback restarting in the middle of a step reads pages that were never dropped, and
   * collectRetired() reads ahead from there as in any playback.
   */
  int64_t releaseIdleTapePages(bool restart);
  static constexpr int64_t kIdleReleaseFrames = 2 * 1024 * 1024 / 8;
  /**
   * The same while playing, for what the playing song has already played, and then for the song it was mixed
   * from, whose tape the mix keeps mapped for as long as this song plays: one step of at most
   * kIdleReleaseFrames, and only once that much lies more than kPlayedBehindSec behind the playhead.
   * Without it every second played stayed resident (~375 KiB) until the song ended. Nothing ahead of the
   * playhead is touched, so playback never reads a released page unless the listener seeks back, and a
   * seek reads ahead from its target like any other. Same thread as collectRetired(), as often. Returns
   * the bytes released, 0 when there was nothing to do.
   */
  int64_t releasePlayedTapePages();
  static constexpr int kPlayedBehindSec = 10;
  static constexpr int kKeepBehindSec = 2;
  /** Must exceed the 8 s collectRetired() reads ahead, or that would bring released pages straight back. */
  static constexpr int kKeepAheadSec = 12;

 private:
  using FrameRange = std::pair<int64_t, int64_t>;
  /** Frames of [file] that any live deck, standby start or script may read soon. Sorted by start. */
  std::vector<FrameRange> tapeKeepWindows(TapeSource::FileKey file) const;
  /** One step of releasing the outgoing song of a finished mix; see releasePlayedTapePages(). */
  int64_t releaseMixedOutTapePages(const TapeSource* active, int64_t source);
  /** Every live mapping of a tape file, grouped by file. */
  std::map<TapeSource::FileKey, std::vector<const TapeSource*>> liveTapes() const;
  /** Drops [from, to) of one file from memory; false when a window came to need it meanwhile. */
  bool releaseTapeRange(TapeSource::FileKey file, const std::vector<const TapeSource*>& mappings,
                        int64_t from, int64_t to) const;
  struct Resource {
    std::shared_ptr<TapeSource> tape;
    std::shared_ptr<PreparedScript> script;
    int readers = 1;  // render-thread only, never a shared_ptr on that thread
    int64_t controlStartFrame = -1;  // control-thread only: frame this tape was loaded to start at
    int64_t controlLoadEngineFrame = 0;  // control-thread only: engine clock at that load
  };
  struct DeckSlot {
    TapeSource* tape = nullptr;
    Resource* owner = nullptr;
    int64_t sourceFrame = 0;
    float gain = 1.0f;
    uint64_t token = 0;
    // Level settling after a handover: hold glideFrom until glideStart, then a smoothstep to glideTo
    // over glideLen frames, as the legacy sink does for the incoming player.
    bool glide = false;
    float glideFrom = 1.f, glideTo = 1.f;
    int64_t glideStart = 0, glideLen = 0;
  };
  float soloGain(DeckSlot& deck, int64_t engineFrame);

  // ---- Pre-render worker (control + worker threads only; never the audio
  // thread, except the empty-ring fallback inside producePreRenderBlock) ----
  void startPreRenderWorker();
  void stopPreRenderWorker();
  void preRenderLoop();
  void attachPreRender(PreparedScript* script);
  /** Cancel [script]'s production and wait until the worker no longer touches it. */
  void detachPreRender(PreparedScript* script);
  void resetPreRender(PreparedScript& script);
  bool waitForCallbackPrebuffer(PreparedScript* script);
  /** Render one 256-frame block into the ring. False when done/cancelled/full. */
  bool producePreRenderBlock(PreparedScript& script);
  /** Audio-thread consume: copy [count] frames at [localFrame] from the ring. */
  void consumePreRendered(PreparedScript& script, int64_t localFrame, float* dst, int count,
                          int64_t* sourceFrames, int64_t* incomingFrames);

  // ---- Solo pre-reader (Wave 5 cbMax) ----
  // Steady-state solo playback used to readFrame() directly from the mmap'd
  // tape on the audio thread, so one evicted page (SCNet reclaim, UFS PM)
  // stalled a callback 5-17 ms. The pre-render worker now fills these rings
  // off-audio from TapeSource (only frames below the decodedFrames watermark),
  // and renderBlock memcpy's RAM frames + gain/limiter as before. A miss
  // (unprimed seek/skip) falls back to the identical direct readFrame, so
  // output is bit-exact either way; the fallback never invents frames past
  // the watermark (starved/held semantics are the direct read's).
  static constexpr int kSoloBlockFrames = 256;
  static constexpr int64_t kSoloBlocks = 128;  // 128*256 frames ~= 682 ms @48k per deck slot
  struct SoloBlock {
    std::array<float, kSoloBlockFrames * 2> pcm{};
    int64_t start = 0;
    int32_t count = 0;
    uint64_t epoch = 0;
  };
  struct SoloRingState {
    std::array<SoloBlock, static_cast<size_t>(kSoloBlocks)> blocks{};
    alignas(64) std::atomic<uint64_t> published{0};
    alignas(64) std::atomic<uint64_t> consumed{0};
    alignas(64) std::atomic<uint64_t> epoch{0};
    std::atomic<uint64_t> epochBase{0};
    std::atomic<int64_t> epochStart{0};
    std::atomic<const TapeSource*> tape{nullptr};
  };
  SoloRingState solo_[2];
  // Producer state (soloMutex_ domain: worker + control-thread prime only).
  struct SoloProducer {
    uint64_t seqNext = 0;
    uint64_t epoch = 0;
    int64_t nextFrame = 0;
    int64_t epochStart = 0;
    int64_t lastTarget = 0;
    const TapeSource* tapePtr = nullptr;
    bool started = false;
    // A control-thread prime (load/seek/move) pins the producer target until
    // the render thread publishes it; fills stall meanwhile so the worker
    // cannot retarget back to the still-published pre-command tape.
    bool pinned = false;
    const TapeSource* pinTape = nullptr;
    const TapeSource* pinPrevTape = nullptr;
    int64_t pinFrame = 0;
    // Primed while the render thread was stopped: until a block has been rendered (publishedFrame_ moves
    // on from this value) the published position is the old one and must not steer the worker. -1 = not so.
    int64_t pinEngineFrame = -1;
  };
  SoloProducer soloProd_[2];
  std::mutex soloMutex_;
  // TapeSource* -> owning shared_ptr, so a fill never dereferences a tape the
  // control thread has retired (the worker's local copy keeps it mapped).
  std::vector<std::pair<const TapeSource*, std::shared_ptr<TapeSource>>> soloRegistry_;
  void registerSoloTape(const std::shared_ptr<TapeSource>& tape);
  void unregisterSoloTape(const TapeSource* tape);
  void retargetSoloProducerLocked(int slot, const TapeSource* tapePtr, int64_t startFrame);
  bool fillSoloBlockLocked(int slot, const TapeSource& tape);
  bool produceSoloBlock(int slot);
  /** [renderStopped]: the caller has joined the render thread, so the ring's unread blocks can be dropped. */
  void primeSolo(int slot, const std::shared_ptr<TapeSource>& tape, int64_t startFrame,
                 bool renderStopped = false);
  // Consumer state (audio/render thread only).
  struct SoloConsumer {
    uint64_t epoch = 0;
    uint64_t seq = 0;
    const TapeSource* tapePtr = nullptr;
    bool started = false;
  };
  SoloConsumer soloCons_[2];
  bool consumeSoloFrame(int slot, const TapeSource* tape, int64_t frame, float& outL, float& outR,
                        bool& starved, bool enabled);

  void emit(EngineEvent ev);
  void release(Resource* resource);
  void clearDeck(DeckSlot& deck);
  void applyCommands();
  Resource* retain(std::shared_ptr<TapeSource> tape, std::shared_ptr<PreparedScript> script = {},
                   int64_t controlStartFrame = -1);
  struct Command {
    enum Kind { ACTIVE, NEXT, ARM, WITHDRAW, MOVE, SEEK_ACTIVE, FALLBACK } kind = ACTIVE;
    Resource* resource = nullptr;
    int64_t frame = 0;
    float gain = 1.f;
    bool clearNext = false;
    int64_t length = 0;
    int64_t generation = 0;
    uint64_t token = 0;
  };
  /** Whether [deck] is the deck a caller meant: the same load (token) of the same tape. */
  static bool sameDeck(const DeckSlot& deck, uint64_t token, std::string_view id) {
    return deck.tape && deck.token == token && std::string_view(deck.tape->id()) == id;
  }
  // Safety-net crossfade state (render thread). Start is a source frame on the active deck; -1 = none.
  int64_t fallbackStart_ = -1;
  int64_t fallbackLength_ = 0;
  int64_t fallbackGeneration_ = 0;
  int64_t fallbackInStart_ = 0;
  bool fallbackRunning_ = false;
  void clearFallback(bool restoreStandby);
  SpscRing<Command, 65> commands_;
  SpscRing<Resource*, 129> retired_;
  // Only touched by the control worker; bounded to 64 outstanding publications.
  std::vector<std::unique_ptr<Resource>> resources_;
  // Control thread only. Where the idle release pass has got to, and the last in-place seek: the published
  // source frame is the old position until the render thread has run again.
  TapeSource::FileKey idleReleaseFile_{0, 0};
  int64_t idleReleaseFrame_ = 0;
  /** Where [releasePlayedTapePages] is in the playing song: everything before it is out of memory or kept for a mix. */
  TapeSource::FileKey playedReleaseFile_{0, 0};
  int64_t playedReleaseFrame_ = 0;
  TapeSource::FileKey mixedOutFile_{0, 0};
  int64_t mixedOutFrame_ = 0;
  // The script the walk belongs to (compared, never dereferenced): a new mix resets it above.
  const PreparedScript* mixedOutScript_ = nullptr;
  int64_t mixedOutGeneration_ = 0;
  std::chrono::steady_clock::time_point nextScriptTopUp_{};
  int64_t controlSeekFrame_ = -1;
  int64_t controlSeekEngineFrame_ = 0;
  bool starvedReported_ = false;
  std::atomic<int64_t> bufferedSilence_{0};
  std::atomic<int64_t> publishedFrame_{0}, publishedSource_{0};
  // Active deck's tape, published by the render thread each block so the
  // control thread can roll readahead (collectRetired) without reading decks_.
  std::atomic<const TapeSource*> publishedActiveTape_{nullptr};
  std::atomic<int> publishedActiveDeck_{0};
  std::atomic<const TapeSource*> publishedStandbyTape_{nullptr};
  std::atomic<int64_t> publishedStandbySource_{0};
  std::atomic<uint64_t> soloHits_{0}, soloFallbacks_{0};
  std::atomic<bool> publishedFinished_{false};
  // [LiveMix] under a sequence lock: odd while the single writer (render thread, or the control
  // thread while render is stopped) rewrites it.
  std::atomic<uint64_t> liveSeq_{0};
  std::atomic<int64_t> live_[LiveMix::kFields]{};
  void publishLiveMix();

  int sampleRate_;
  int64_t engineFrame_ = 0;
  int activeDeck_ = 0;
  DeckSlot decks_[2];
  PreparedScript* armedScript_ = nullptr;
  PreparedScript* runningScript_ = nullptr;
  Resource* armedOwner_ = nullptr;
  Resource* runningOwner_ = nullptr;
  bool scriptCommitted_ = false;
  bool finished_ = false;

  // One persistent limiter for the entire lifetime of the engine (constant 144-frame delay).
  vc108::LookaheadTruePeakLimiter limiter_;
  // Protective phone-speaker high-pass directly ahead of the limiter (bypassed by default).
  std::atomic<float> targetHighPassHz_{0.f};
  vc108::TransducerHighPass transducerHpf_;
  std::atomic<int> targetMonoBass_{0};
  std::atomic<float> targetPresenceDb_{0.f}, targetMidDipDb_{0.f}, targetHighShelfDb_{0.f};
  vc108::TransducerBusTrim busTrim_;
  // Pre-allocated scratch buffers (never allocated on render path).
  std::vector<float> scriptBuf_;
  SpscRing<EngineEvent, 1025> events_;
  std::atomic<uint64_t> lostEvents_{0};

  // Complementary gains preserve amplitude for coherent, same-source joins.
  // Pre-render worker state. preMutex_/preCv_ guard the queue and active
  // pointer (control + worker threads only); preStop_ is also polled by the
  // worker's ring-full poll. The thread itself is joined in ~ContinuousEngine
  // before any member (scripts included) is destroyed.
  std::atomic<bool> preRenderEnabled_{true};
  std::atomic<bool> callbackSafe_{false};
  std::atomic<uint64_t> callbackViolations_{0}, callbackMappedReads_{0};
  std::atomic<size_t> callbackCachedBytes_{0};
  std::atomic<bool> preStop_{false};
  std::thread preWorker_;
  std::mutex preMutex_;
  std::condition_variable preCv_;
  std::deque<PreparedScript*> preQueue_;
  PreparedScript* preActive_ = nullptr;
  std::atomic<uint64_t> preFallback_{0}, preWaits_{0}, preUnderruns_{0};

  int joinFadeFrames_ = 480;
  int postScriptFadeRemaining_ = 0;
  int postScriptFadeTotal_ = 0;
  PreparedScript* fadingOutScript_ = nullptr;
  Resource* fadingOwner_ = nullptr;
  int64_t fadingOutScriptNextFrame_ = 0;
};

}  // namespace bitchord::loopmix
