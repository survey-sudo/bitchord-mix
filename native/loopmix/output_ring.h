#pragma once
#include "loopmix/continuous_engine.h"
#include "loopmix/render_probe.h"
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>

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
  static_assert(ContinuousEngine::kStoppedPrimeFrames >= kFrames, "a move primes the whole refill");
  // Lock-free callback-duration histogram (QA/G4 surface): 5 us buckets over 0..4000 us, last bucket
  // collects overflow; percentiles are upper bucket edges. Only the single render thread writes, any
  // control/QA thread reads; no allocation, no locks, relaxed atomics on the audio thread.
  static constexpr int kCallbackHistBucketUs = 5;
  static constexpr int kCallbackHistBuckets = 800;
  static constexpr int64_t kCallbackHistOverflowUs =
      int64_t(kCallbackHistBuckets - 1) * kCallbackHistBucketUs;

  OutputRing() {
    for (auto& bucket : callbackHist_) bucket.store(0, std::memory_order_relaxed);
  }

  ContinuousEngine engine;
  std::atomic<int64_t> played{0}, ready{0};
  std::atomic<bool> stop{false};
  std::array<std::atomic<uint32_t>, kCallbackHistBuckets> callbackHist_{};
  std::atomic<uint64_t> callbackCount_{0};
  std::atomic<uint64_t> callbackMaxNs_{0};
  [[no_unique_address]] RenderProbe probe;  // empty outside qa builds

  void recordCallbackNs(uint64_t ns) {
    const uint64_t us = ns / 1000;
    const int bucket = us >= uint64_t(kCallbackHistOverflowUs)
        ? kCallbackHistBuckets - 1
        : int(us / kCallbackHistBucketUs);
    callbackHist_[bucket].fetch_add(1, std::memory_order_relaxed);
    callbackCount_.fetch_add(1, std::memory_order_relaxed);
    uint64_t previous = callbackMaxNs_.load(std::memory_order_relaxed);
    while (ns > previous &&
           !callbackMaxNs_.compare_exchange_weak(previous, ns, std::memory_order_relaxed)) {}
  }

  /** Writes p50Us, p95Us, p99Us, maxUs, callbackCount (5 values). */
  void callbackHistogram(int64_t* out) const {
    const uint64_t count = callbackCount_.load(std::memory_order_relaxed);
    const int64_t maxUs = int64_t((callbackMaxNs_.load(std::memory_order_relaxed) + 999) / 1000);
    out[3] = maxUs;
    out[4] = int64_t(count);
    if (count == 0) {
      out[0] = out[1] = out[2] = 0;
      return;
    }
    const uint64_t targets[3] = {(count + 1) / 2, (count * 95 + 99) / 100, (count * 99 + 99) / 100};
    int64_t result[3] = {maxUs, maxUs, maxUs};
    uint64_t cumulative = 0;
    int next = 0;
    for (int b = 0; b < kCallbackHistBuckets && next < 3; ++b) {
      cumulative += callbackHist_[b].load(std::memory_order_relaxed);
      while (next < 3 && cumulative >= targets[next]) {
        result[next] = std::min<int64_t>(int64_t(b + 1) * kCallbackHistBucketUs, maxUs);
        ++next;
      }
    }
    out[0] = result[0];
    out[1] = result[1];
    out[2] = result[2];
  }

  bool produce() {
    const auto first = ready.load(std::memory_order_relaxed);
    if (first + kBlock > played.load(std::memory_order_acquire) + kFrames) return false;
    probe.begin(engine);
    const auto callbackStarted = std::chrono::steady_clock::now();
    const auto slot = first % kFrames;
    auto* dst = pcm_.data() + 2 * slot;
    engine.renderBlock(dst, kBlock, nullptr, source_.data() + slot, incoming_.data() + slot);
    // The new audio leaves the limiter's delay line [latency] frames after the move. Its fade-in starts
    // there, not at the move: started at the move it was already 16% up when the first sample arrived,
    // a faint tick on every seek and skip.
    if (fadeInStart_ >= 0) {
      // Short-ahead landing (see keepTail): the old side decays over its own frames and the new side
      // ramps only after the real limiter latency, so neither side can step. Denominators are >= 1 by
      // construction in keepTail (fadeOldLen_ >= 481, fadeInRamp_ >= 2).
      for (int i = 0; i < kBlock && fadePos_ < fadeFrames_; ++i, ++fadePos_) {
        constexpr float kHalfPi = 1.570796327f;
        const float out = fadePos_ < fadeOldLen_
            ? std::cos(kHalfPi * fadePos_ / (fadeOldLen_ - 1)) : 0.f;
        const float in = fadePos_ <= fadeInStart_ ? 0.f
            : fadePos_ < fadeInStart_ + fadeInRamp_
                ? std::sin(kHalfPi * (fadePos_ - fadeInStart_) / (fadeInRamp_ - 1)) : 1.f;
        for (int ch = 0; ch < 2; ++ch)
          dst[2*i+ch] = tail_[2*fadePos_+ch] * out + dst[2*i+ch] * in;
      }
    } else {
      const int latency = std::min(engine.limiterLatencyFrames(), fadeFrames_ / 2);
      for (int i = 0; i < kBlock && fadePos_ < fadeFrames_; ++i, ++fadePos_) {
        constexpr float kHalfPi = 1.570796327f;
        const float out = std::cos(kHalfPi * fadePos_ / (fadeFrames_ - 1));
        const float in = std::sin(kHalfPi * std::max(0, fadePos_ - latency) / (fadeFrames_ - 1 - latency));
        for (int ch = 0; ch < 2; ++ch)
          dst[2*i+ch] = tail_[2*fadePos_+ch] * out + dst[2*i+ch] * in;
        // (fadeFrames_ == wanted here, so fadeFrames_ - 1 - latency >= 719: no div-by-zero.)
      }
    }
    ready.store(first + kBlock, std::memory_order_release);
    const auto elapsedNs = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - callbackStarted).count();
    if (elapsedNs > 0) recordCallbackNs(uint64_t(elapsedNs));
    probe.end(engine, elapsedNs);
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
  void requestMove(std::shared_ptr<TapeSource> tape, int64_t source, bool skip, float gain = 1.f, uint64_t token = 0) {
    pending_ = std::move(tape); target_ = source; skip_ = skip; gain_ = gain; token_ = token;
  }
  bool flushMove() {
    if (!pending_) return false;
    engine.drainStopped();
    if (!engine.moveTo(pending_, target_, gain_, token_)) return false;
    const auto head = played.load();
    keepTail(head, skip_ ? kSkip : kSeek);
    incomingPosition_ = -1; incomingHistory_.fill(-1);
    position_ = target_; history_.fill(target_);
    played.store(ready.load());
    engine.drainStopped();
    pending_.reset();
    return true;
  }
  // Only the deck loaded as [expectedToken] (of [expectedPath]) is sought: the same song queued twice is two decks.
  bool flushSeekActive(std::string_view expectedPath, int64_t source, float gain = 1.f, uint64_t expectedToken = 0) {
    engine.drainStopped();
    if (!engine.activeDeckIs(expectedToken, expectedPath)) return false;
    const int64_t total = engine.activeDeckFrames();
    if (total <= 0) return false;
    const int64_t clamped = std::clamp<int64_t>(source, 0, total);
    if (!engine.seekActiveDeck(clamped, gain)) return false;
    const auto head = played.load();
    keepTail(head, kSeek);
    incomingPosition_ = -1; incomingHistory_.fill(-1);
    position_ = clamped; history_.fill(clamped);
    played.store(ready.load());
    engine.drainStopped();
    return true;
  }
 private:
  // What the speaker would have played next, faded out under the new audio. A second move before the
  // renderer has produced anything has nothing new to keep: what the listener last heard is still the
  // tail the first move kept, and dropping it cut the sound dead.
  void keepTail(int64_t head, int wanted) {
    const int ahead = int(std::min<int64_t>(wanted, std::max<int64_t>(0, ready.load() - head)));
    if (ahead < 2 && fadePos_ == 0 && fadeFrames_ > 0) return;
    if (ahead >= wanted) {
      // Normal landing: the full wanted tail exists. Legacy single-ramp fade, bit-identical to before.
      fadeInStart_ = -1;
      fadeFrames_ = ahead;
      for (int i = 0; i < fadeFrames_; ++i) std::copy_n(data(head + i), 2, tail_.data() + 2 * i);
      fadePos_ = 0;
      return;
    }
    // Short landing: fewer than `wanted` old frames exist. The old side gets its own cosine decay over
    // max(ahead, latency + kFadeInRamp) frames — beyond the real frames the tail holds the last real
    // frame's value (or, when ahead == 0, the last frame the listener heard at head-1, still in pcm_:
    // producers are stopped here and its slot is not rewritten until frame head-1+kFrames, far past this
    // fade) — so the held value reaches zero with per-sample step <= |v| * (pi/2) / (latency+480) instead
    // of cutting off. The new side ramps from zero only after the real limiter latency (see produce()).
    const int latency = std::max(0, engine.limiterLatencyFrames());
    constexpr int kFadeInRamp = 480;
    const int fadeInEnd = latency + kFadeInRamp;
    const int oldLen = std::min(wanted, std::max(ahead, fadeInEnd));
    const int ramp = std::max(2, std::min(kFadeInRamp, oldLen - latency));
    float heldL = 0.f, heldR = 0.f;
    if (ahead > 0) {
      for (int i = 0; i < ahead; ++i) std::copy_n(data(head + i), 2, tail_.data() + 2 * i);
      heldL = tail_[2 * (ahead - 1)]; heldR = tail_[2 * (ahead - 1) + 1];
    } else if (head > 0) {
      const float* last = data(head - 1);
      heldL = last[0]; heldR = last[1];
    }
    for (int i = ahead; i < oldLen; ++i) {
      tail_[2 * i] = heldL; tail_[2 * i + 1] = heldR;
    }
    fadeOldLen_ = oldLen;
    fadeInStart_ = latency;
    fadeInRamp_ = ramp;
    fadeFrames_ = std::min(kSkip, std::max(oldLen, latency + ramp));  // tail_ holds kSkip frames
    fadePos_ = 0;
  }
  std::array<float, kFrames * 2> pcm_{};
  std::array<float, kSkip * 2> tail_{};
  std::array<int64_t, kFrames> source_{}, incoming_{};
  std::array<int64_t, kBlock> history_{}, incomingHistory_{};
  int64_t incomingPosition_ = -1;
  int64_t position_ = 0, target_ = 0;
  int fadeFrames_ = 0, fadePos_ = 0;
  // Short-landing fade shape (fadeInStart_ < 0: legacy single ramp, bit-identical normal case).
  int fadeInStart_ = -1, fadeOldLen_ = 0, fadeInRamp_ = 0;
  bool skip_ = false;
  float gain_ = 1.f;
  uint64_t token_ = 0;
  std::shared_ptr<TapeSource> pending_;
};
}  // namespace bitchord::loopmix
