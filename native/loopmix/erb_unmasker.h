#pragma once

#include "club_dsp_rack.h"
#include "analyzer/analysis_fft.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <memory>

namespace bitchord::loopmix::vc108 {

// Sidechain ERB-band unmasker: dips the backing deck where the foreground
// deck masks it. Audio only passes through 24 TPT peaking bells.
class ErbUnmasker {
 public:
  static constexpr int kBands = 24;
  static constexpr int kFft = 1024;

  void prepare(double sampleRate) {
    rate_ = std::max(8000.0, sampleRate);
    hop_ = std::clamp(int(std::lround(256.0 * rate_ / 48000.0)), 1, kFft);
    block_ = std::max(1, int(std::lround(32.0 * rate_ / 48000.0)));
    invBlock_ = 1.f / float(block_);
    const double blockSec = block_ / rate_;
    attack_ = float(1.0 - std::exp(-blockSec / 0.015));
    release_ = float(1.0 - std::exp(-blockSec / 0.120));

    double w2 = 0;
    for (int i = 0; i < kFft; ++i) {
      const double w = 0.5 - 0.5 * std::cos(2.0 * kPi * i / kFft);
      window_[i] = float(w);
      w2 += w * w;
    }
    sumW2_ = float(w2);

    const double low = 150.0;
    const double high = std::min(18000.0, 0.45 * rate_);
    const double eLow = erb(low), eHigh = erb(high);
    erbStep_ = (eHigh - eLow) / kBands;
    double edges[kBands + 1];
    for (int i = 0; i <= kBands; ++i) edges[i] = invErb(eLow + erbStep_ * i);
    const double binHz = rate_ / kFft;
    for (int i = 0; i < kBands; ++i) {
      const double fc = invErb(eLow + erbStep_ * (i + 0.5));
      const double bw = edges[i + 1] - edges[i];
      fc_[i] = float(fc);
      q_[i] = float(1.35 * fc / std::max(1.0, bw));
      g_[i] = float(std::tan(kPi * fc / rate_));
      int first = int(std::ceil(edges[i] / binHz));
      int last = int(std::ceil(edges[i + 1] / binHz)) - 1;
      if (last < first) first = last = int(std::lround(fc / binHz));
      binStart_[i] = std::clamp(first, 1, kFft / 2 - 1);
      binEnd_[i] = std::clamp(last, binStart_[i], kFft / 2 - 1);
    }

    // M[i][j]: attenuation at band i from bell j at a -1 dB cut.
    double m[kBands][kBands];
    const double aUnit = std::pow(10.0, -1.0 / 40.0);
    for (int j = 0; j < kBands; ++j) {
      for (int i = 0; i < kBands; ++i) {
        const double w = std::tan(kPi * fc_[i] / rate_) / std::tan(kPi * fc_[j] / rate_);
        const double oneMinusW2 = 1.0 - w * w;
        const double num = oneMinusW2 * oneMinusW2 + std::pow(w * aUnit / q_[j], 2.0);
        const double den = oneMinusW2 * oneMinusW2 + std::pow(w / (aUnit * q_[j]), 2.0);
        m[i][j] = 10.0 * std::log10(den / num);
      }
    }
    double a[kBands][2 * kBands];
    for (int i = 0; i < kBands; ++i) {
      for (int j = 0; j < kBands; ++j) {
        a[i][j] = m[i][j] + (i == j ? 0.12 : 0.0);
        a[i][kBands + j] = i == j ? 1.0 : 0.0;
      }
    }
    for (int col = 0; col < kBands; ++col) {
      int pivot = col;
      for (int row = col + 1; row < kBands; ++row)
        if (std::abs(a[row][col]) > std::abs(a[pivot][col])) pivot = row;
      if (pivot != col)
        for (int k = 0; k < 2 * kBands; ++k) std::swap(a[col][k], a[pivot][k]);
      const double inv = 1.0 / a[col][col];
      for (int k = 0; k < 2 * kBands; ++k) a[col][k] *= inv;
      for (int row = 0; row < kBands; ++row) {
        if (row == col) continue;
        const double factor = a[row][col];
        if (factor == 0.0) continue;
        for (int k = 0; k < 2 * kBands; ++k) a[row][k] -= factor * a[col][k];
      }
    }
    for (int i = 0; i < kBands; ++i)
      for (int j = 0; j < kBands; ++j) invM_[i][j] = float(a[i][kBands + j]);

    fft_ = std::make_unique<bitchord::smart::dsp::RealFft>(kFft);
    reset();
  }

  void reset() {
    bands_.fill({});
    for (int i = 0; i < kBands; ++i) {
      bands_[i].a1 = bands_[i].t1 = 1.f;
      bands_[i].q = q_[i];
      bands_[i].g = g_[i];
    }
    bgRing_.fill(0.f);
    fgRing_.fill(0.f);
    target_.fill(0.f);
    smooth_.fill(0.f);
    ringWrite_ = 0;
    hopCount_ = 0;
    ctrlCount_ = 0;
    active_ = false;
    settled_ = true;
    bypassed_ = true;
  }

  void process(float* bgL, float* bgR, const float* fgL, const float* fgR,
               int frames, float amount) {
    if (frames <= 0 || !fft_) return;
    amount = std::clamp(amount, 0.f, 1.f);
    if (amount <= 0.f && settled_) {
      if (!bypassed_) {
        bgRing_.fill(0.f);
        fgRing_.fill(0.f);
        target_.fill(0.f);
        ringWrite_ = 0;
        hopCount_ = 0;
        bypassed_ = true;
      }
      return;
    }
    const auto started = std::chrono::steady_clock::now();
    bypassed_ = false;
    const bool analyze = amount > 0.f;
    if (!analyze) {
      target_.fill(0.f);
      bgRing_.fill(0.f);
      fgRing_.fill(0.f);
      ringWrite_ = 0;
      hopCount_ = 0;
    }
    ScopedFtz ftz;
    for (int frame = 0; frame < frames; ++frame) {
      if (analyze) {
        bgRing_[ringWrite_] = 0.5f * (bgL[frame] + bgR[frame]);
        fgRing_[ringWrite_] = 0.5f * (fgL[frame] + fgR[frame]);
        ringWrite_ = (ringWrite_ + 1) & (kFft - 1);
        if (++hopCount_ >= hop_) {
          hopCount_ = 0;
          analyzeFrame();
        }
      }
      if (ctrlCount_ == 0) updateControl(analyze ? amount : 0.f);
      if (active_) {
        for (int b = 0; b < kBands; ++b) {
          Band& band = bands_[b];
          band.a1 += band.d1;
          band.a2 += band.d2;
          band.a3 += band.d3;
          band.gc += band.dg;
        }
        Stereo x{bgL[frame], bgR[frame]};
        for (int b = 0; b < kBands; ++b) x = bands_[b].tick(x);
        bgL[frame] = x.left;
        bgR[frame] = x.right;
      }
      if (ctrlCount_ == block_ - 1) {
        for (int b = 0; b < kBands; ++b) {
          Band& band = bands_[b];
          band.a1 = band.t1;
          band.a2 = band.t2;
          band.a3 = band.t3;
          band.gc = band.tg;
        }
      }
      if (++ctrlCount_ >= block_) {
        ctrlCount_ = 0;
        if (!analyze && active_ && allZeroTargets()) settle();
      }
    }
    const uint64_t elapsedNs = uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - started).count());
    lastElapsedNs_.store(elapsedNs, std::memory_order_relaxed);
    totalElapsedNs_.fetch_add(elapsedNs, std::memory_order_relaxed);
    calls_.fetch_add(1, std::memory_order_relaxed);
    uint64_t previous = maxElapsedNs_.load(std::memory_order_relaxed);
    while (elapsedNs > previous &&
           !maxElapsedNs_.compare_exchange_weak(previous, elapsedNs, std::memory_order_relaxed)) {}
  }

  // Lock-free timing readouts for QA telemetry (G4 / Batch 8 device gates). Only the
  // single render thread calls process(); readers are control/QA threads.
  static uint64_t lastElapsedNs() { return lastElapsedNs_.load(std::memory_order_relaxed); }
  static uint64_t maxElapsedNs() { return maxElapsedNs_.load(std::memory_order_relaxed); }
  static uint64_t totalElapsedNs() { return totalElapsedNs_.load(std::memory_order_relaxed); }
  static uint64_t calls() { return calls_.load(std::memory_order_relaxed); }
  static void resetStats() {
    lastElapsedNs_.store(0, std::memory_order_relaxed);
    maxElapsedNs_.store(0, std::memory_order_relaxed);
    totalElapsedNs_.store(0, std::memory_order_relaxed);
    calls_.store(0, std::memory_order_relaxed);
  }

 private:
  inline static std::atomic<uint64_t> lastElapsedNs_{0};
  inline static std::atomic<uint64_t> maxElapsedNs_{0};
  inline static std::atomic<uint64_t> totalElapsedNs_{0};
  inline static std::atomic<uint64_t> calls_{0};
  struct Band {
    float g = 0, q = 1;
    float a1 = 1, a2 = 0, a3 = 0, gc = 0;
    float t1 = 1, t2 = 0, t3 = 0, tg = 0;
    float d1 = 0, d2 = 0, d3 = 0, dg = 0;
    Stereo s1{}, s2{};

    Stereo tick(Stereo x) {
      const float v3l = x.left - s2.left;
      const float v1l = a1 * s1.left + a2 * v3l;
      const float v2l = s2.left + a2 * s1.left + a3 * v3l;
      s1.left = 2.f * v1l - s1.left;
      s2.left = 2.f * v2l - s2.left;
      const float v3r = x.right - s2.right;
      const float v1r = a1 * s1.right + a2 * v3r;
      const float v2r = s2.right + a2 * s1.right + a3 * v3r;
      s1.right = 2.f * v1r - s1.right;
      s2.right = 2.f * v2r - s2.right;
      return {x.left + gc * v1l, x.right + gc * v1r};
    }
  };

  static double erb(double hz) { return 21.4 * std::log10(1.0 + 0.00437 * hz); }
  static double invErb(double e) { return (std::pow(10.0, e / 21.4) - 1.0) / 0.00437; }

  void analyzeFrame() {
    float bgDb[kBands], fgDb[kBands];
    bandLevels(bgRing_, bgDb);
    bandLevels(fgRing_, fgDb);
    float up[kBands], down[kBands];
    const float upStep = float(10.0 * erbStep_);
    const float downStep = float(25.0 * erbStep_);
    up[0] = bgDb[0];
    for (int i = 1; i < kBands; ++i) up[i] = std::max(bgDb[i], up[i - 1] - upStep);
    down[kBands - 1] = bgDb[kBands - 1];
    for (int i = kBands - 2; i >= 0; --i)
      down[i] = std::max(bgDb[i], down[i + 1] - downStep);
    for (int i = 0; i < kBands; ++i) {
      if (fgDb[i] < -60.f || bgDb[i] < -60.f) {
        target_[i] = 0.f;
        continue;
      }
      const float spread = std::max(up[i], down[i]);
      const float excess = spread - (fgDb[i] - 6.f);
      if (excess <= 0.f) {
        target_[i] = 0.f;
        continue;
      }
      const float eff = excess < 2.f ? excess * excess * 0.25f : excess - 1.f;
      target_[i] = std::clamp(0.6f * eff, 0.f, 6.f);
    }
  }

  void bandLevels(const std::array<float, kFft>& ring, float* out) {
    float* input = fft_->Input();
    for (int i = 0; i < kFft; ++i)
      input[i] = ring[(ringWrite_ + i) & (kFft - 1)] * window_[i];
    fft_->Forward();
    const float* p = fft_->Packed();
    const float norm = 4.f / (float(kFft) * sumW2_);
    for (int b = 0; b < kBands; ++b) {
      float sum = 0.f;
      for (int k = binStart_[b]; k <= binEnd_[b]; ++k) {
        const float re = p[2 * k], im = p[2 * k + 1];
        sum += re * re + im * im;
      }
      out[b] = 10.f * std::log10(sum * norm + 1e-20f);
    }
  }

  void updateControl(float amount) {
    float cut[kBands];
    for (int i = 0; i < kBands; ++i) {
      const float want = target_[i] * amount;
      const float coef = want > smooth_[i] ? attack_ : release_;
      smooth_[i] += coef * (want - smooth_[i]);
      if (smooth_[i] < 1e-4f) smooth_[i] = 0.f;
      cut[i] = smooth_[i];
    }
    bool any = false;
    for (int j = 0; j < kBands; ++j) {
      float gain = 0.f;
      for (int i = 0; i < kBands; ++i) gain += invM_[j][i] * cut[i];
      gain = std::clamp(gain, 0.f, 7.5f);
      if (gain < 1e-4f) gain = 0.f;
      Band& band = bands_[j];
      float t1 = 1.f, t2 = 0.f, t3 = 0.f, tg = 0.f;
      if (gain > 0.f) {
        const float amp = std::exp2(-gain * 0.0830482f);
        const float k = 1.f / (band.q * amp);
        const float inv = 1.f / (1.f + band.g * (band.g + k));
        t1 = inv;
        t2 = band.g * inv;
        t3 = band.g * t2;
        tg = (amp * amp - 1.f) * k;
        any = true;
      }
      band.t1 = t1; band.t2 = t2; band.t3 = t3; band.tg = tg;
      band.d1 = (t1 - band.a1) * invBlock_;
      band.d2 = (t2 - band.a2) * invBlock_;
      band.d3 = (t3 - band.a3) * invBlock_;
      band.dg = (tg - band.gc) * invBlock_;
      if (band.a1 != 1.f || band.a2 != 0.f || band.a3 != 0.f || band.gc != 0.f) any = true;
    }
    if (!any) {
      for (auto& band : bands_) band.d1 = band.d2 = band.d3 = band.dg = 0.f;
      if (allZeroTargets()) settle();
    }
    active_ = any;
    settled_ = !any && allZeroTargets();
  }

  bool allZeroTargets() const {
    for (int i = 0; i < kBands; ++i)
      if (target_[i] != 0.f || smooth_[i] != 0.f) return false;
    return true;
  }

  void settle() {
    for (auto& band : bands_) {
      band.a1 = band.t1 = 1.f;
      band.a2 = band.t2 = band.a3 = band.t3 = 0.f;
      band.gc = band.tg = 0.f;
      band.d1 = band.d2 = band.d3 = band.dg = 0.f;
      band.s1 = band.s2 = {};
    }
    active_ = false;
    settled_ = true;
  }

  double rate_ = 48000.0;
  int hop_ = 256, block_ = 32;
  float invBlock_ = 1.f / 32.f;
  float attack_ = 0.f, release_ = 0.f;
  std::array<float, kFft> window_{};
  float sumW2_ = 1.f;
  double erbStep_ = 0.0;
  std::array<float, kBands> fc_{}, q_{}, g_{};
  std::array<int, kBands> binStart_{}, binEnd_{};
  std::array<float, kBands> invM_[kBands]{};
  std::unique_ptr<bitchord::smart::dsp::RealFft> fft_;
  std::array<Band, kBands> bands_{};
  std::array<float, kFft> bgRing_{}, fgRing_{};
  std::array<float, kBands> target_{}, smooth_{};
  int ringWrite_ = 0, hopCount_ = 0, ctrlCount_ = 0;
  bool active_ = false, settled_ = true, bypassed_ = true;
};

}  // namespace bitchord::loopmix::vc108
