#pragma once
#include "loopmix/continuous_engine.h"
#include <algorithm>
#include <cmath>

namespace bitchord::loopmix {
// Single producer (render), single consumer (AudioTrack). Only the playback head
// releases PCM; the write cursor can be rewound to it after a route change.
//
// kFrames is how far the renderer may run ahead of what the speaker has played, and so the longest stall of
// either the renderer or the AudioTrack writer that the output rides out (the writer hands the whole ring to
// a device buffer at least this big). It must not exceed kPrebufferFrames in engine_jni.cpp (static_assert
// there): a tape is only started once it is decoded that far past the start, so a ring this deep never
// reads past the decode watermark on a tape that is still being written.
class OutputRing {
 public:
  static constexpr int kFrames = 24000, kBlock = 480, kSkip = 2880, kSeek = 1440;
  static_assert(kFrames % kBlock == 0, "the ring holds whole render blocks");
  ContinuousEngine engine;
  std::atomic<int64_t> played{0}, ready{0};
  std::atomic<bool> stop{false};

  bool produce() {
    const auto first = ready.load(std::memory_order_relaxed);
    if (first + kBlock > played.load(std::memory_order_acquire) + kFrames) return false;
    const auto slot = first % kFrames;
    auto* dst = pcm_.data() + 2 * slot;
    engine.renderBlock(dst, kBlock, nullptr, source_.data() + slot, incoming_.data() + slot);
    for (int i = 0; i < kBlock && fadePos_ < fadeFrames_; ++i, ++fadePos_) {
      const float theta = 1.570796327f * fadePos_ / (fadeFrames_ - 1);
      for (int ch = 0; ch < 2; ++ch)
        dst[2*i+ch] = tail_[2*fadePos_+ch] * std::cos(theta) + dst[2*i+ch] * std::sin(theta);
    }
    ready.store(first + kBlock, std::memory_order_release);
    return true;
  }

  const float* data(int64_t frame) const { return pcm_.data() + 2 * (frame % kFrames); }
  // Source timestamps are pre-limiter. Keep the delay's worth of history in
  // a separate shadow before releasing any ring slots to the render thread.
  int64_t advance(int64_t head) {
    const int latency = engine.limiterLatencyFrames();
    const auto previous = played.load(std::memory_order_relaxed);
    head = std::clamp(head, previous, ready.load(std::memory_order_acquire));
    for (auto f = previous; f < head; ++f) {
      position_ = history_[f % latency];
      incomingPosition_ = incomingHistory_[f % latency];
      incomingHistory_[f % latency] = incoming_[f % kFrames];
      history_[f % latency] = source_[f % kFrames];
    }
    played.store(head, std::memory_order_release);
    return position_;
  }

  int64_t incomingPosition() const { return incomingPosition_; }

  // Control thread only, both producers stopped. Coalesce rapid scrubs without
  // consuming publication slots; keep the target until successfully delivered.
  void requestMove(std::shared_ptr<TapeSource> tape, int64_t source, bool skip, float gain = 1.f) {
    pending_ = std::move(tape); target_ = source; skip_ = skip; gain_ = gain;
  }
  bool flushMove() {
    if (!pending_) return false;
    engine.drainStopped();
    if (!engine.moveTo(pending_, target_, gain_)) return false;
    const auto head = played.load();
    fadeFrames_ = int(std::min<int64_t>(skip_ ? kSkip : kSeek, ready.load() - head));
    if (fadeFrames_ < 2) fadeFrames_ = 0;
    for (int i = 0; i < fadeFrames_; ++i) std::copy_n(data(head+i), 2, tail_.data()+2*i);
    fadePos_ = 0;
    incomingPosition_ = -1; incomingHistory_.fill(-1);
    position_ = target_; history_.fill(target_);
    played.store(ready.load());
    engine.drainStopped();
    pending_.reset();
    return true;
  }
  bool flushSeekActive(std::string_view expectedPath, int64_t source, float gain = 1.f) {
    engine.drainStopped();
    if (engine.activeDeckId() != expectedPath) return false;
    const int64_t total = engine.activeDeckFrames();
    if (total <= 0) return false;
    const int64_t clamped = std::clamp<int64_t>(source, 0, total);
    if (!engine.seekActiveDeck(clamped, gain)) return false;
    const auto head = played.load();
    fadeFrames_ = int(std::min<int64_t>(kSeek, ready.load() - head));
    if (fadeFrames_ < 2) fadeFrames_ = 0;
    for (int i = 0; i < fadeFrames_; ++i) std::copy_n(data(head + i), 2, tail_.data() + 2 * i);
    fadePos_ = 0;
    incomingPosition_ = -1; incomingHistory_.fill(-1);
    position_ = clamped; history_.fill(clamped);
    played.store(ready.load());
    engine.drainStopped();
    return true;
  }
 private:
  std::array<float, kFrames * 2> pcm_{};
  std::array<float, kSkip * 2> tail_{};
  std::array<int64_t, kFrames> source_{}, incoming_{};
  std::array<int64_t, kBlock> history_{}, incomingHistory_{};
  int64_t incomingPosition_ = -1;
  int64_t position_ = 0, target_ = 0;
  int fadeFrames_ = 0, fadePos_ = 0;
  bool skip_ = false;
  float gain_ = 1.f;
  std::shared_ptr<TapeSource> pending_;
};
}  // namespace bitchord::loopmix
