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
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "loopmix/club_dsp_rack.h"
#include "loopmix/loop_mix_renderer.h"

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
  int64_t totalFrames() const { return totalFrames_; }
  int64_t decodedFrames() const { return decodedFrames_.load(std::memory_order_acquire); }
  void setDecodedFrames(int64_t frames) { decodedFrames_.store(frames, std::memory_order_release); }
  int sampleRate() const { return sampleRate_; }
  const std::string& id() const { return id_; }
  bool valid() const { return data_ != nullptr && totalFrames_ > 0; }

  /** Read one stereo frame safely against coverage watermark; returns false if starved/EOF. */
  inline bool readFrame(int64_t frame, float& outL, float& outR, bool& starved) const {
    if (frame < 0 || frame >= totalFrames_) {
      outL = 0.f;
      outR = 0.f;
      return false;
    }
    const int64_t cov = decodedFrames_.load(std::memory_order_acquire);
    if (frame >= cov) {
      outL = 0.f;
      outR = 0.f;
      starved = true;
      return false;
    }
    const size_t idx = static_cast<size_t>(frame) * 2;
    outL = data_[idx];
    outR = data_[idx + 1];
    return true;
  }

  /** Slice planar stereo window [startFrame, startFrame + count) for a prepared script renderer. */
  bool slicePlanar(int64_t startFrame, int count, std::vector<float>& left, std::vector<float>& right) const;

 private:
  void close();

  std::string id_;
  int sampleRate_ = 48000;
  const float* data_ = nullptr;
  int64_t totalFrames_ = 0;
  std::atomic<int64_t> decodedFrames_{0};
  int fd_ = -1;
  void* mapped_ = nullptr;
  size_t mappedBytes_ = 0;
  std::vector<float> owned_;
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

struct EngineEvent {
  enum class Type {
    SCRIPT_ARMED,
    SWAP_REFUSED,
    SCRIPT_COMMITTED,
    SCRIPT_STARTED,
    HANDOVER,
    GAPLESS_BOUNDARY,
    TAPE_STARVED,
  };

  Type type = Type::SCRIPT_STARTED;
  int64_t engineFrame = 0;
  int64_t generation = 0;
  std::string scriptId;
  std::string trackOutId;
  std::string trackInId;
  std::string detail;
  bool hasTerminal = false;
  ObservedTerminalHandoff terminal;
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
  bool outUsesStretch = false;
  bool inUsesStretch = false;
  // Samples [0, primedHeadFrames) already rendered by the uniform 1024-frame preroll block crossing frame 0.
  std::vector<float> primedHead;
  int primedHeadFrames = 0;
  // Fixed 1024-frame staging buffer so Renderer::render() always sees uniform 1024-frame
  // blocks regardless of callback buffer size or originEngineFrame alignment.
  static constexpr int kRenderChunkFrames = 1024;
  std::array<float, kRenderChunkFrames * 2> chunkBuf{};
  int64_t nextRenderFrame = 0;
  int chunkReadPos = 0;
  int chunkValidFrames = 0;
  std::shared_ptr<TapeSource> outTape;
  std::shared_ptr<TapeSource> inTape;
  std::unique_ptr<Renderer> renderer;
};

class ContinuousEngine {
 public:
  explicit ContinuousEngine(int sampleRate = 48000, float ceilingDbtp = -1.0f);

  int sampleRate() const { return sampleRate_; }
  int64_t engineFrame() const { return engineFrame_; }
  int64_t currentSourceFrame() const { return decks_[activeDeck_].sourceFrame; }
  int limiterLatencyFrames() const { return 144; }  // vc108::LookaheadTruePeakLimiter::kLookaheadSamples

  /** Load initial active deck tape (before rendering starts). */
  void loadActiveDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame = 0, float gain = 1.0f);
  /** Load standby/next deck tape for gapless or script handoff. */
  void loadNextDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame = 0, float gain = 1.0f);

  /**
   * Arm a worker-prepared script. Succeeds only if horizon > engineFrame_.
   * Returns false and emits SWAP_REFUSED otherwise.
   */
  bool armScript(std::shared_ptr<PreparedScript> script);

  /** Withdraw armed script if before horizon; returns false if already committed/running. */
  bool withdrawScript(int64_t generation);

  /**
   * Render [frames] stereo frames continuously on the single engine clock.
   * If [preLimiterInterleaved] is non-null, writes the exact pre-limiter bus
   * samples (for Acceptance #2 solo bit-transparency verification).
   * Returns true while audio remains (false once active deck reaches EOF with no next deck).
   */
  bool renderBlock(float* outInterleaved, int frames, float* preLimiterInterleaved = nullptr);

  const std::vector<EngineEvent>& events() const { return events_; }
  bool isFinished() const { return finished_; }

 private:
  struct DeckSlot {
    std::shared_ptr<TapeSource> tape;
    int64_t sourceFrame = 0;
    float gain = 1.0f;
  };

  void emit(EngineEvent ev);

  int sampleRate_;
  int64_t engineFrame_ = 0;
  int activeDeck_ = 0;
  DeckSlot decks_[2];
  std::shared_ptr<PreparedScript> armedScript_;
  std::shared_ptr<PreparedScript> runningScript_;
  bool scriptCommitted_ = false;
  bool finished_ = false;

  // One persistent limiter for the entire lifetime of the engine (constant 144-frame delay).
  vc108::LookaheadTruePeakLimiter limiter_;
  // Pre-allocated scratch buffers (never allocated on render path).
  std::vector<float> scriptBuf_;
  std::vector<EngineEvent> events_;

  // 10 ms equal-power unity <-> script join crossfade when stretch is active.
  int joinFadeFrames_ = 480;
  int postScriptFadeRemaining_ = 0;
  int postScriptFadeTotal_ = 0;
  std::shared_ptr<PreparedScript> fadingOutScript_;
  int64_t fadingOutScriptNextFrame_ = 0;
};

}  // namespace bitchord::loopmix
