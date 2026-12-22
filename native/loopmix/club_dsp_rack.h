#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <limits>
#include <vector>

#if defined(__SSE2__)
#include <xmmintrin.h>
#endif

namespace bitchord::loopmix::vc108 {

constexpr double kPi = 3.14159265358979323846;

struct Stereo {
  float left = 0, right = 0;
  Stereo operator+(Stereo rhs) const { return {left + rhs.left, right + rhs.right}; }
  Stereo operator-(Stereo rhs) const { return {left - rhs.left, right - rhs.right}; }
  Stereo operator*(float gain) const { return {left * gain, right * gain}; }
  float peak() const { return std::max(std::abs(left), std::abs(right)); }
};

inline float follow(double seconds, double rate) { return float(-std::expm1(-1 / (seconds * rate))); }
inline float flush(float value) { return std::abs(value) < 1e-25f ? 0.f : value; }
inline float softClip(float value) {
  value = std::clamp(value, -3.f, 3.f);
  const float square = value * value;
  return value * (27.f + square) / (27.f + 9.f * square);
}

class ScopedFtz {
 public:
#if defined(__SSE2__)
  ScopedFtz() : control_(_mm_getcsr()) { _mm_setcsr(control_ | 0x8040); }
  ~ScopedFtz() { _mm_setcsr(control_); }
 private:
  unsigned int control_;
#elif defined(__aarch64__)
  ScopedFtz() {
    asm volatile("mrs %0, fpcr" : "=r"(control_));
    const uint64_t enabled = control_ | (uint64_t{1} << 24);
    asm volatile("msr fpcr, %0" : : "r"(enabled) : "memory");
  }
  ~ScopedFtz() { asm volatile("msr fpcr, %0" : : "r"(control_) : "memory"); }
 private:
  uint64_t control_;
#endif
};

struct Biquad {
  float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
  std::array<float, 2> z1{}, z2{};

  enum Shape { Low, High, Allpass, Band, Peak, HighShelf };
  void prepare(double rate, double hz, Shape shape, double q = std::sqrt(.5), double gainDb = 0) {
    const double omega = 2 * kPi * std::clamp(hz, 1.0, .45 * rate) / rate;
    const double cosine = std::cos(omega), alpha = std::sin(omega) / (2 * q);
    if (shape == Peak) {
      // RBJ peaking EQ; gainDb = 0 degenerates to unity (a0-normalised allpass-free).
      const double amp = std::pow(10.0, gainDb / 40.0);
      const double a0 = 1 + alpha / amp;
      const double inv0 = 1 / a0;
      b0 = (1 + alpha * amp) * inv0;
      b1 = -2 * cosine * inv0;
      b2 = (1 - alpha * amp) * inv0;
      a1 = -2 * cosine * inv0;
      a2 = (1 - alpha / amp) * inv0;
      z1 = z2 = {};
      return;
    }
    if (shape == HighShelf) {
      // RBJ high shelf (Q form); gainDb < 0 cuts everything above the corner.
      const double amp = std::pow(10.0, gainDb / 40.0);
      const double sqrtA = std::sqrt(amp);
      const double twoSqrtAAlpha = 2 * sqrtA * alpha;
      const double a0 = (amp + 1) - (amp - 1) * cosine + twoSqrtAAlpha;
      const double inv0 = 1 / a0;
      b0 = amp * ((amp + 1) + (amp - 1) * cosine + twoSqrtAAlpha) * inv0;
      b1 = -2 * amp * ((amp - 1) + (amp + 1) * cosine) * inv0;
      b2 = amp * ((amp + 1) + (amp - 1) * cosine - twoSqrtAAlpha) * inv0;
      a1 = 2 * ((amp - 1) - (amp + 1) * cosine) * inv0;
      a2 = ((amp + 1) - (amp - 1) * cosine - twoSqrtAAlpha) * inv0;
      z1 = z2 = {};
      return;
    }
    const double inv = 1 / (1 + alpha);
    a1 = -2 * cosine * inv;
    a2 = (1 - alpha) * inv;
    if (shape == Allpass) { b0 = a2; b1 = a1; b2 = 1; }
    else if (shape == Band) { b0 = alpha * inv; b1 = 0; b2 = -b0; }
    else {
      b0 = .5 * (shape == Low ? 1 - cosine : 1 + cosine) * inv;
      b1 = (shape == Low ? 2 : -2) * b0;
      b2 = b0;
    }
    z1 = z2 = {};
  }
  void reset() { z1 = z2 = {}; }
  float tick(int channel, float input) {
    const float output = b0 * input + z1[channel];
    z1[channel] = flush(b1 * input - a1 * output + z2[channel]);
    z2[channel] = flush(b2 * input - a2 * output);
    return output;
  }
  Stereo process(Stereo input) { return {tick(0, input.left), tick(1, input.right)}; }
};

class LR4Isolator {
 public:
  void prepare(double rate, std::array<float, 4> initial = {1, 1, 1, 1}, double lowCrossoverHz = 150.0) {
    if (!std::isfinite(lowCrossoverHz)) lowCrossoverHz = 150.0;
    lowCrossoverHz = std::clamp(lowCrossoverHz, 80.0, 400.0);
    const double frequencies[] = {lowCrossoverHz, 650, 3500};
    for (int band = 0; band < 3; ++band) {
      for (auto& stage : low_[band]) stage.prepare(rate, frequencies[band], Biquad::Low);
      for (auto& stage : high_[band]) stage.prepare(rate, frequencies[band], Biquad::High);
    }
    alignLowMid_.prepare(rate, 650, Biquad::Allpass);
    alignLowAir_.prepare(rate, 3500, Biquad::Allpass);
    alignMidAir_.prepare(rate, 3500, Biquad::Allpass);
    // When low band is cut, clear the low crossover skirt from low-mid so sub-bass stays
    // isolated while 400-650 Hz body remains intact. At the default 150 Hz crossover this
    // is the legacy 400 Hz filter (bit-exact); a higher bass swap scales the skirt with it.
    const double subKillHz = std::max(400.0, lowCrossoverHz * 1.8);
    for (auto& stage : subKill_) stage.prepare(rate, subKillHz, Biquad::High);
    gain_ = initial;
    edgeStep_ = 1.f / float(.020 * rate);
    wet_ = unity(initial) ? 0.f : 1.f;
  }

  Stereo process(Stereo input, const std::array<float, 4>& target = {1, 1, 1, 1},
                 bool lowCutSkirt = false) {
    const bool neutral = unity(target);
    if (neutral && unity(gain_) && wet_ <= 0.f) {
      return input;
    }
    const auto dry = input;
    std::array<Stereo, 4> band;
    for (int split = 0; split < 3; ++split) {
      band[split] = low_[split][1].process(low_[split][0].process(input));
      input = high_[split][1].process(high_[split][0].process(input));
    }
    band[3] = input;
    band[0] = alignLowAir_.process(alignLowMid_.process(band[0]));
    band[1] = alignMidAir_.process(band[1]);
    if (lowCutSkirt) {
      const auto band1Clean = subKill_[1].process(subKill_[0].process(band[1]));
      const float subKeep = std::clamp(gain_[0], 0.f, 1.f);
      band[1] = band1Clean + (band[1] - band1Clean) * subKeep;
    }
    Stereo output{};
    for (int lane = 0; lane < 4; ++lane) {
      output = output + band[lane] * gain_[lane];
    }
    const auto mixed = dry + (output - dry) * wet_;
    // The reconstructed bands carry crossover phase even at unity gain.
    // Fade that path back to dry instead of switching phase in one sample.
    wet_ = std::clamp(wet_ + (neutral ? -edgeStep_ : edgeStep_), 0.f, 1.f);
    gain_ = target;
    return mixed;
  }

 private:
  std::array<std::array<Biquad, 2>, 3> low_{}, high_{};
  Biquad alignLowMid_, alignLowAir_, alignMidAir_;
  std::array<Biquad, 2> subKill_{};
  std::array<float, 4> gain_{1, 1, 1, 1};
  static bool unity(const std::array<float, 4>& gain) {
    return std::abs(gain[0] - 1.f) < 1e-4f && std::abs(gain[1] - 1.f) < 1e-4f &&
           std::abs(gain[2] - 1.f) < 1e-4f && std::abs(gain[3] - 1.f) < 1e-4f;
  }
  float edgeStep_ = 1, wet_ = 0;
};

/**
 * Protective output-bus high-pass for a small phone speaker: two cascaded
 * 2nd-order Butterworth sections (Q = 0.7071) give a 24 dB/oct Linkwitz-Riley
 * roll-off (-6 dB at the corner). Wet/dry is crossfaded linearly over 20 ms
 * when engaged or released so a route switch never clicks; while disabled and
 * fully dry the input passes through untouched (bit-exact, zero CPU).
 */
class TransducerHighPass {
 public:
  static constexpr float kMinHz = 40.f;
  static constexpr float kMaxHz = 400.f;

  void prepare(double rate) {
    rate_ = rate;
    step_ = 1.f / float(.020 * rate);
    enabled_ = false;
    wet_ = 0.f;
    preparedHz_ = 0.f;
    stages_[0] = {};
    stages_[1] = {};
  }

  /** Target cutoff in Hz; <= 0 (or non-finite) releases the filter. Clamped to [40, 400] Hz. */
  void setTarget(float hz) {
    if (!std::isfinite(hz) || hz <= 0.f) {
      enabled_ = false;
      return;
    }
    hz = std::clamp(hz, kMinHz, kMaxHz);
    if (hz != preparedHz_) {
      for (auto& stage : stages_) stage.prepare(rate_, hz, Biquad::High);
      preparedHz_ = hz;
    }
    enabled_ = true;
  }

  Stereo process(Stereo input) {
    if (!enabled_ && wet_ <= 0.f) return input;
    const Stereo filtered = stages_[1].process(stages_[0].process(input));
    if (enabled_) wet_ = std::min(1.f, wet_ + step_);
    else wet_ = std::max(0.f, wet_ - step_);
    if (!enabled_ && wet_ <= 0.f) {
      // Fully dry: drop the filter history so the next engagement starts clean.
      stages_[0].reset();
      stages_[1].reset();
      return input;
    }
    return input + (filtered - input) * wet_;
  }

  float wet() const { return wet_; }
  bool enabled() const { return enabled_; }

 private:
  double rate_ = 48000;
  float step_ = 1.f, wet_ = 0.f, preparedHz_ = 0.f;
  bool enabled_ = false;
  std::array<Biquad, 2> stages_{};
};

/**
 * Route-aware output-bus trims (Batch 10C), all preallocated and zero-allocation:
 *  - Mono-bass < 300 Hz (phone speaker): complementary LR4 split; the low band is
 *    replaced by its mono sum while >= 300 Hz keeps full stereo.
 *  - Vocal presence peaking (+1.5 dB @ 2.5 kHz, phone speaker, overlaps only).
 *  - Mid-overlap dip peaking (-1.5 dB @ 1.1 kHz, Q 0.7, phone speaker long blends):
 *    centred low enough that its tail at 2.5 kHz leaves the presence lift net
 *    positive (measured both-on: 500 Hz -0.54, 1100 Hz -1.16, 2000 Hz +0.41,
 *    2500 Hz +0.94 dB; presence alone +1.50 dB at 2.5 kHz).
 *  - High shelf (-1.5 dB > 16 kHz, legacy Bluetooth AAC/SBC, overlaps only).
 * Each sub-trim crossfades wet/dry linearly (20 ms mono-bass, 50 ms EQ/shelf) and,
 * when fully off, the input passes through untouched (bit-exact, filters unticked).
 */
class TransducerBusTrim {
 public:
  static constexpr float kMonoBassHz = 300.f;
  static constexpr float kPresenceHz = 2500.f;
  static constexpr float kMidDipHz = 1100.f;
  static constexpr float kShelfHz = 16000.f;

  void prepare(double rate) {
    rate_ = rate;
    fastStep_ = 1.f / float(.020 * rate);
    slowStep_ = 1.f / float(.050 * rate);
    for (auto& stage : monoHp_) stage.prepare(rate, kMonoBassHz, Biquad::High);
    for (auto& stage : monoLp_) stage.prepare(rate, kMonoBassHz, Biquad::Low);
    presenceDb_ = midDipDb_ = shelfDb_ = std::numeric_limits<float>::quiet_NaN();
    setPresenceDb(0.f);
    setMidDipDb(0.f);
    setHighShelfDb(0.f);
    mono_ = {};
    presence_ = {};
    midDip_ = {};
    shelf_ = {};
  }

  void setMonoBass(bool on) { mono_.target = on ? 1.f : 0.f; }

  /** Presence peaking gain in dB (clamped [-6, 6]); 0 releases. Engine gates on overlaps. */
  void setPresenceDb(float db) {
    db = sanitizeDb(db);
    if (presenceDb_ == db) return;
    presenceDb_ = db;
    presencePeak_.prepare(rate_, kPresenceHz, Biquad::Peak, 1.0, db);
    presence_.target = db != 0.f ? 1.f : 0.f;
  }

  /** Mid-dip peaking gain in dB (clamped [-6, 6]); 0 releases. Engine gates on long blends. */
  void setMidDipDb(float db) {
    db = sanitizeDb(db);
    if (midDipDb_ == db) return;
    midDipDb_ = db;
    midDipPeak_.prepare(rate_, kMidDipHz, Biquad::Peak, 0.7, db);
    midDip_.target = db != 0.f ? 1.f : 0.f;
  }

  /** High-shelf gain in dB (clamped [-6, 6]); 0 releases. Engine gates on overlaps. */
  void setHighShelfDb(float db) {
    db = sanitizeDb(db);
    if (shelfDb_ == db) return;
    shelfDb_ = db;
    highShelf_.prepare(rate_, kShelfHz, Biquad::HighShelf, 0.70710678, db);
    shelf_.target = db != 0.f ? 1.f : 0.f;
  }

  Stereo process(Stereo input) {
    const bool anyTarget = mono_.target > 0.f || presence_.target > 0.f ||
        midDip_.target > 0.f || shelf_.target > 0.f;
    const bool anyWet = mono_.wet > 0.f || presence_.wet > 0.f ||
        midDip_.wet > 0.f || shelf_.wet > 0.f;
    if (!anyTarget && !anyWet) return input;
    Stereo x = input;
    x = applyMonoBass(input);
    x = applyPeaking(x, presencePeak_, presence_, slowStep_, [&] {
      presencePeak_.reset();
    });
    x = applyPeaking(x, midDipPeak_, midDip_, slowStep_, [&] {
      midDipPeak_.reset();
    });
    x = applyPeaking(x, highShelf_, shelf_, slowStep_, [&] {
      highShelf_.reset();
    });
    return x;
  }

  bool idle() const {
    return mono_.target <= 0.f && presence_.target <= 0.f && midDip_.target <= 0.f &&
        shelf_.target <= 0.f && mono_.wet <= 0.f && presence_.wet <= 0.f &&
        midDip_.wet <= 0.f && shelf_.wet <= 0.f;
  }
  float monoWet() const { return mono_.wet; }
  float presenceWet() const { return presence_.wet; }
  float midDipWet() const { return midDip_.wet; }
  float shelfWet() const { return shelf_.wet; }

 private:
  struct Wet {
    float wet = 0.f;
    float target = 0.f;
  };
  static float sanitizeDb(float db) {
    return std::isfinite(db) ? std::clamp(db, -6.f, 6.f) : 0.f;
  }
  static void slew(Wet& w, float step) {
    if (w.target > w.wet) w.wet = std::min(w.target, w.wet + step);
    else w.wet = std::max(w.target, w.wet - step);
  }
  Stereo applyMonoBass(Stereo input) {
    if (mono_.target <= 0.f && mono_.wet <= 0.f) return input;
    const Stereo high = monoHp_[1].process(monoHp_[0].process(input));
    const float mono = .5f * (input.left + input.right);
    const float low = monoLp_[1].tick(0, monoLp_[0].tick(0, mono));
    const Stereo wet{high.left + low, high.right + low};
    slew(mono_, fastStep_);
    if (mono_.target <= 0.f && mono_.wet <= 0.f) {
      for (auto& stage : monoHp_) stage.reset();
      for (auto& stage : monoLp_) stage.reset();
      return input;
    }
    return input + (wet - input) * mono_.wet;
  }
  template <class Reset>
  Stereo applyPeaking(Stereo input, Biquad& filter, Wet& w, float step, Reset reset) {
    if (w.target <= 0.f && w.wet <= 0.f) return input;
    const Stereo filtered = filter.process(input);
    slew(w, step);
    if (w.target <= 0.f && w.wet <= 0.f) {
      reset();
      return input;
    }
    return input + (filtered - input) * w.wet;
  }

  double rate_ = 48000;
  float fastStep_ = 1.f, slowStep_ = 1.f;
  float presenceDb_ = 0.f, midDipDb_ = 0.f, shelfDb_ = 0.f;
  std::array<Biquad, 2> monoHp_{}, monoLp_{};
  Biquad presencePeak_, midDipPeak_, highShelf_;
  Wet mono_, presence_, midDip_, shelf_;
};

enum class FilterMode { BYPASS, HPF, LPF, SPLIT_MID, LPF24 };

class ClubSvfFilter {
 public:
  void prepare(float rate, FilterMode mode = FilterMode::BYPASS, float cutoff = 1000) {
    rate_ = rate;
    lastCutoff_ = clampCutoff(mode, cutoff);
    integrator_ = targetIntegrator_ = std::tan(float(kPi) * lastCutoff_ / rate_);
    smoothing_ = follow(.005f, rate);
    mode_ = effectiveMode(mode, cutoff, .70710678f);
    weights_ = weightsFor(mode_);
    state_ = {};
    splitState_ = {};
    lpf24First_ = {};
    lpf24Second_ = {};
    // +1.5 dB warmth bell around the lower-mid presence band (450-2500 Hz).
    warmthBell_.prepare(rate, 1100, Biquad::Band, .9);
  }

  Stereo process(Stereo input, FilterMode mode, float cutoff, float resonance = .70710678f,
                 float warmth = 1.f) {
    mode = effectiveMode(mode, cutoff, resonance);
    if (mode_ == FilterMode::BYPASS && mode == FilterMode::BYPASS && weights_[0] > .999999f) return input;
    cutoff = clampCutoff(mode, cutoff);
    if (cutoff != lastCutoff_) {
      lastCutoff_ = cutoff;
      targetIntegrator_ = std::tan(float(kPi) * cutoff / rate_);
    }
    // Slew the TPT coefficient itself at audio rate. Computing exp/tan for
    // every sample duplicated control-rate work in both decks' hot paths.
    integrator_ += smoothing_ * (targetIntegrator_ - integrator_);
    if (mode != mode_) mode_ = mode;
    const auto targets = weightsFor(mode_);
    for (size_t index = 0; index < weights_.size(); ++index)
      weights_[index] += smoothing_ * (targets[index] - weights_[index]);
    const float damping = 1 / float(std::clamp(resonance, .5f, 3.f));
    // Mid-sweep loudness warmth: full +1.5 dB through the muffled middle,
    // returning to 0 dB once the 24 dB/oct low-pass is effectively open.
    const float rich = std::clamp((15000.f - cutoff) / 12550.f, 0.f, 1.f) *
        std::clamp(warmth, 0.f, 1.f);
    return {tick(0, input.left, integrator_, damping, rich),
            tick(1, input.right, integrator_, damping, rich)};
  }

 private:
  static FilterMode effectiveMode(FilterMode mode, float cutoff, float resonance) {
    // A 24 dB/oct low-pass effectively open at the top is always a bypass,
    // whatever its resonance: there is nothing left to muffle up there.
    if (mode == FilterMode::LPF24 && cutoff >= 17900.f) return FilterMode::BYPASS;
    if (resonance <= .75f && ((mode == FilterMode::HPF && cutoff <= 21.f) ||
        (mode == FilterMode::LPF && cutoff >= 17900.f))) return FilterMode::BYPASS;
    return mode;
  }
  struct State {
    float band = 0, low = 0;

    std::array<float, 3> tick(float input, float integrator, float damping, bool driven) {
      const float gg = 1 + integrator * integrator;
      const float drive = band + integrator * (input - low);
      const float feedback = integrator * damping;
      float bp = drive / (gg + feedback);
      if (driven && std::abs(bp) > 1e-5f) {
        for (int iteration = 0; iteration < 2; ++iteration) {
          const float soft = std::tanh(bp);
          bp -= (gg * bp + feedback * (.85f * bp + .15f * soft) - drive) /
                (gg + feedback * (1 - .15f * soft * soft));
        }
      }
      const float lp = low + integrator * bp;
      band = 2 * bp - band;
      low = 2 * lp - low;
      if (std::abs(band) + std::abs(low) < 1e-25f) band = low = 0;
      const float damped = driven ? .85f * bp + .15f * std::tanh(bp) : bp;
      return {input - damping * damped - lp, lp, bp};
    }
  };

  static std::array<float, 5> weightsFor(FilterMode mode) {
    return {float(mode == FilterMode::BYPASS), float(mode == FilterMode::HPF),
            float(mode == FilterMode::LPF), float(mode == FilterMode::SPLIT_MID),
            float(mode == FilterMode::LPF24)};
  }
  float clampCutoff(FilterMode mode, float cutoff) const {
    if (mode == FilterMode::SPLIT_MID) cutoff = std::clamp(cutoff, 450.f, 1900.f);
    return std::clamp(cutoff, 20.f, std::min(18000.f, .45f * rate_));
  }
  float tick(int channel, float input, float integrator, float damping, float rich) {
    const auto bands = weights_[1] + weights_[2] > 1e-6f ?
        state_[channel].tick(input, integrator, damping, true) : std::array<float, 3>{};
    float split = input;
    if (weights_[3] > 1e-6f) {
      constexpr float splitDamping = .72f;
      const float bp = splitState_[channel][0].tick(input, integrator, splitDamping, false)[2] * splitDamping;
      split -= .88f * splitState_[channel][1].tick(bp, integrator, splitDamping, false)[2] * splitDamping;
    }
    float cascade = 0.f;
    if (weights_[4] > 1e-6f) {
      // 24 dB/oct = two cascaded 12 dB/oct TPT stages, warmed by a tanh
      // soft saturation so the muffle stays musical instead of glassy.
      const float first = lpf24First_[channel].tick(input, integrator, damping, false)[1];
      const float second = lpf24Second_[channel].tick(softClip(first), integrator, damping, false)[1];
      cascade = second + warmthBell_.tick(channel, second) * (.188502f * rich);
    }
    return float(weights_[0] * input + weights_[1] * bands[0] + weights_[2] * bands[1] +
                 weights_[3] * split + weights_[4] * cascade);
  }

  float rate_ = 48000, lastCutoff_ = 1000, integrator_ = 0, targetIntegrator_ = 0;
  float smoothing_ = 1;
  FilterMode mode_ = FilterMode::BYPASS;
  std::array<float, 5> weights_{1, 0, 0, 0, 0};
  Biquad warmthBell_;
  std::array<State, 2> state_{};
  std::array<State, 2> lpf24First_{}, lpf24Second_{};
  std::array<std::array<State, 2>, 2> splitState_{};
};

template <class Sample>
class Delay {
 public:
  void prepare(size_t capacity) { ring_.assign(capacity, Sample{}); write_ = 0; }
  Sample read(int delay) const {
    const int head = write_ - delay;
    return ring_[head < 0 ? head + int(ring_.size()) : head];
  }
  Sample read(float delay) const {
    const int whole = int(delay);
    const float fraction = float(delay - whole);
    const int size = int(ring_.size());
    int head = write_ - whole;
    if (head < 0) head += size;
    const int tail = head > 0 ? head - 1 : size - 1;
    return ring_[head] * (1 - fraction) + ring_[tail] * fraction;
  }
  void push(Sample value) {
    ring_[write_] = value;
    if (++write_ == int(ring_.size())) write_ = 0;
  }

 private:
  std::vector<Sample> ring_;
  int write_ = 0;
};

struct Oscillator {
  void prepare(float phase, float hz, float rate) {
    const float angle = float(2 * kPi) * phase;
    const float increment = float(2 * kPi) * hz / rate;
    sine = std::sin(angle);
    cosine = std::cos(angle);
    stepSine = std::sin(increment);
    stepCosine = std::cos(increment);
    count = 0;
  }
  float tick() {
    const float next = sine * stepCosine + cosine * stepSine;
    cosine = cosine * stepCosine - sine * stepSine;
    sine = next;
    if ((++count & 1023u) == 0) {
      const float norm = 1.5f - .5f * (sine * sine + cosine * cosine);
      sine *= norm;
      cosine *= norm;
    }
    return sine;
  }
  float sine = 0, cosine = 1, stepSine = 0, stepCosine = 1;
  uint32_t count = 0;
};

class DubEchoUnit {
 public:
  void prepare(float rate, float delaySeconds = .5f) {
    rate_ = rate;
    horizon_ = int(std::ceil(2.5f * rate)) + 2;
    line_.prepare(horizon_);
    tail_ = 0;
    tap_ = samples(delaySeconds);
    slew_ = follow(.035f, rate);
    high_.prepare(rate, 300, Biquad::High);
    low_.prepare(rate, 5500, Biquad::Low);
  }

  Stereo process(Stereo preFaderSend, float delaySeconds, float feedback) {
    if (preFaderSend.peak() == 0.f && tail_ == 0) return {};
    tap_ += std::clamp((samples(delaySeconds) - tap_) * slew_, -.08f, .08f);
    const auto wet = line_.read(tap_);
    const auto filtered = low_.process(high_.process(wet));
    feedback = std::clamp(feedback, 0.f, .94f);
    const auto next = preFaderSend + Stereo{softClip(filtered.right), softClip(filtered.left)} * feedback;
    line_.push({flush(next.left), flush(next.right)});
    if (next.peak() >= 1e-4f) tail_ = horizon_;
    else if (tail_ > 0) --tail_;
    // The audible first repeat must obey the same sub-bass exclusion as
    // feedback; an unfiltered first tap adds a delayed second kick owner.
    return filtered;
  }

 private:
  float samples(float seconds) const { return std::clamp(seconds * rate_, 1.f, rate_ * 2.5f); }
  float rate_ = 48000, tap_ = 1;
  float slew_ = 1;
  int horizon_ = 0, tail_ = 0;
  Delay<Stereo> line_;
  Biquad high_, low_;
};

class HallFreezeReverb {
 public:
  void prepare(float rate) {
    rate_ = rate;
    preDelay_ = std::max(1, int(std::lround(.020f * rate)));
    pre_.prepare(size_t(preDelay_) + 2);
    for (size_t index = 0; index < line_.size(); ++index) {
      constexpr float hallSec[] = {.0371f, .0533f, .0719f, .0893f};
      constexpr float diffuserSec[] = {.0047f, .0061f, .0073f, .0097f};
      delay_[index] = int(std::lround(hallSec[index] * rate));
      line_[index].prepare(size_t(delay_[index]) + 2);
      diffDelay_[index] = diffuserSec[index] * rate;
      diffuser_[index].prepare(size_t(std::ceil(diffDelay_[index] + .001f * rate)) + 2);
      modulation_[index].prepare(.25f * index, .19f + .071f * index, rate);
    }
    high_.prepare(rate, 300, Biquad::High);
    attack_ = follow(.008f, rate);
    lastBeat_ = .5f;
    release_ = follow(.120f, rate);
    freezeMix_ = kickEnv_ = 0;
    horizon_ = int(.145f * rate) + 2;
    tail_ = 0;
  }

  Stereo process(Stereo send, bool freeze, float kickEnvelope, float beatSec) {
    float tailPeak = send.peak();
    if (tailPeak == 0.f && tail_ == 0) return {};
    if (tail_ > 0) --tail_;
    freezeMix_ += attack_ * ((freeze ? 1.f : 0.f) - freezeMix_);
    const auto predelayed = pre_.read(preDelay_);
    pre_.push(send * (1 - freezeMix_));
    std::array<float, 4> tap{};
    for (size_t index = 0; index < tap.size(); ++index) tap[index] = line_[index].read(delay_[index]);
    const auto [first, second, third, fourth] = tap;
    const std::array<float, 4> matrix{first + second + third + fourth, first - second + third - fourth,
                                      first + second - third - fourth, first - second - third + fourth};
    for (size_t index = 0; index < tap.size(); ++index) {
      const float modulation = .00045f * rate_ * modulation_[index].tick();
      const float delayed = diffuser_[index].read(diffDelay_[index] + modulation);
      const float excitation = (index % 2 == 0 ? predelayed.left : predelayed.right) * (index < 2 ? .5f : -.5f);
      const float internal = excitation + .54f * delayed;
      diffuser_[index].push(internal);
      const float next = delayed - .54f * internal + .5f * (.72f + .24f * freezeMix_) * matrix[index];
      line_[index].push(next);
      tailPeak = std::max({tailPeak, std::abs(internal), std::abs(next)});
    }
    if (tailPeak >= 5e-5f) tail_ = horizon_;
    const auto wet = high_.process({.5f * (first + second - third - fourth), .5f * (first - second - third + fourth)});
    if (kickEnvelope == 0.f && kickEnv_ == 0.f) return wet;
    beatSec = std::clamp(beatSec, .25f, 1.25f);
    if (std::abs(beatSec - lastBeat_) > .001f) {
      lastBeat_ = beatSec;
      release_ = follow(.24f * beatSec, rate_);
    }
    const float targetDuck = std::clamp(std::abs(kickEnvelope) * 8.f, 0.f, 1.f);
    kickEnv_ += (targetDuck > kickEnv_ ? attack_ : release_) * (targetDuck - kickEnv_);
    return wet * (1 - .49881277f * kickEnv_);
  }

 private:
  int horizon_ = 0, tail_ = 0;
  int preDelay_ = 1;
  float rate_ = 48000, lastBeat_ = .5f;
  Delay<Stereo> pre_;
  std::array<Delay<float>, 4> line_, diffuser_;
  std::array<int, 4> delay_{};
  std::array<float, 4> diffDelay_{};
  std::array<Oscillator, 4> modulation_{};
  Biquad high_;
  float attack_ = 1, release_ = 1, freezeMix_ = 0, kickEnv_ = 0;
};

class VocalUnmaskEq {
 public:
  void prepare(double rate) {
    bell_.prepare(rate, 2200, Biquad::Band, 1.1);
    attack_ = follow(.018, rate);
    release_ = follow(.130, rate);
    envelope_ = 0;
  }

  Stereo process(Stereo backing, Stereo vocal, float amount = 1) {
    const float target = std::clamp(vocal.peak() * 16.f, 0.f, 1.f);
    envelope_ += (target > envelope_ ? attack_ : release_) * (target - envelope_);
    return backing + bell_.process(backing) * (-.40433786f * envelope_ * amount);
  }

 private:
  Biquad bell_;
  float attack_ = 1, release_ = 1, envelope_ = 0;
};

class HarmonicNoiseRiser {
 public:
  void prepare(float rate, int pitchClass) {
    const int key = std::clamp(pitchClass, 0, 11);
    const float root = 261.62556f * std::exp2(float(key) / 12.f);
    for (size_t harmonic = 0; harmonic < oscillators_.size(); ++harmonic)
      oscillators_[harmonic].prepare(0, root * float(1 << harmonic), rate);
    low_ = high_ = 0;
    rng_ = 0x49a72be1;
  }

  Stereo process(float amount, float progress) {
    if (amount <= 0.f) return {};
    progress = std::clamp(progress, 0.f, 1.f);
    rng_ ^= rng_ << 13;
    rng_ ^= rng_ >> 17;
    rng_ ^= rng_ << 5;
    const float noise = float(rng_ >> 8) * (1.f / 8388608.f) - 1.f;
    low_ += (.018f + .45f * progress) * (noise - low_);
    high_ += (.005f + .09f * progress) * (low_ - high_);
    float tone = 0;
    for (size_t harmonic = 0; harmonic < oscillators_.size(); ++harmonic)
      tone += oscillators_[harmonic].tick() * (harmonic == 0 ? .055f : .028f * progress);
    const float air = .52f * (low_ - high_);
    return {(tone + air) * amount, (tone + .86f * air) * amount};
  }

 private:
  float low_ = 0, high_ = 0;
  uint32_t rng_ = 0x49a72be1;
  std::array<Oscillator, 3> oscillators_{};
};

/**
 * vc110 "TRUE DJ" festival riser + tuned sub-impact.
 *
 * Three layers, all float32 and allocation-free after prepare():
 *  - stereo-decorrelated pink-tilted noise swept through clean cascaded
 *    12 dB/oct zero-delay-feedback SVFs (HPF 260 Hz -> 5.8 kHz with smooth
 *    musical resonance Q 0.80 -> 1.55; LPF opening 3.2 -> 15 kHz at Q 0.707),
 *  - smooth, click-free raised-cosine beat-locked sidechain breathing blending
 *    single-time to double-time pulse over the final quarter of the build,
 *  - an optional 70 -> 30 Hz exponential sub-impact (350 ms, zero-phase start)
 *    paired with a subtle 35 ms low-passed stereo air-release breath on beat 1.
 *
 * The unit is auto-gain capped at -9 dBFS relative to the active deck
 * reference and bypasses completely (zero CPU) when inactive or finished.
 */
class ClubRiserImpactUnit {
 public:
  static constexpr float kImpactStartHz = 70.f;
  static constexpr float kImpactEndHz = 30.f;
  static constexpr float kImpactSeconds = .35f;
  static constexpr float kCapLinear = .35481339f;  // -9 dBFS

  void prepare(float rate, [[maybe_unused]] int pitchClass) {
    rate_ = rate;
    levelSlew_ = follow(.035f, rate);
    lpTiltCoeff_ = follow(.00035f, rate);
    breathLpCoeff_ = follow(.00012f, rate);
    breathFrames_ = std::max(1, int(std::lround(.035f * rate)));
    breathFadeInFrames_ = std::max(1, int(std::lround(.002f * rate)));
    breathEnvDecay_ = std::exp(-4.605f / (.035f * rate));
    impactFrames_ = std::max(1, int(std::lround(kImpactSeconds * rate)));
    impactFadeFrames_ = std::max(1, int(std::lround(.020f * rate)));
    impactPitchDecay_ = std::exp(std::log(kImpactEndHz / kImpactStartHz) / (kImpactSeconds * rate));
    impactEnvDecay_ = std::exp(-4.605f / (kImpactSeconds * rate));
    reset();
  }

  void reset() {
    sample_ = 0;
    gHp_ = targetGHp_ = 0;
    gLp_ = targetGLp_ = 0;
    qHp_ = .80f;
    filterPrimed_ = false;
    noiseLowL_ = noiseLowR_ = 0;
    breathLowL_ = breathLowR_ = 0;
    hpL_ = hpR_ = lpL_ = lpR_ = {};
    impactActive_ = false;
    impactSamples_ = 0;
    impactEnv_ = breathEnv_ = 0;
    impactHz_ = kImpactStartHz;
    impactSin_ = 0;
    impactCos_ = 1;
    impactStepSin_ = 0;
    impactStepCos_ = 1;
    level_ = 0;
    levelPrimed_ = false;
    rngL_ = 0x9e3779b9u;
    rngR_ = 0x85ebca6bu;
  }

  Stereo process(float amount, float progress, float beatPhase, bool impactTrigger,
                 float referenceLevel) {
    if (amount <= 0.f && !impactActive_ && !impactTrigger) return {};
    amount = std::clamp(amount, 0.f, 1.f);
    progress = std::clamp(progress, 0.f, 1.f);
    beatPhase = beatPhase - std::floor(beatPhase);
    const float targetLevel = std::clamp(referenceLevel, 0.f, 1.f);
    if (!levelPrimed_) { level_ = targetLevel; levelPrimed_ = true; }
    level_ += levelSlew_ * (targetLevel - level_);

    // Swept cascaded ZDF SVFs (HPF 260 -> 5800 Hz, LPF 3200 -> 15000 Hz).
    if ((sample_ & 7) == 0 || !filterPrimed_) {
      const float hpHz = 260.f * std::exp2(progress * 4.479485f);   // log2(5800/260)
      const float lpHz = 3200.f * std::exp2(progress * 2.228819f);  // log2(15000/3200)
      targetGHp_ = std::tan(float(kPi) * std::min(hpHz, .45f * rate_) / rate_);
      targetGLp_ = std::tan(float(kPi) * std::min(lpHz, .45f * rate_) / rate_);
      qHp_ = .80f + .75f * progress;
      if (!filterPrimed_) {
        gHp_ = targetGHp_;
        gLp_ = targetGLp_;
        filterPrimed_ = true;
      }
    }
    gHp_ += .004f * (targetGHp_ - gHp_);
    gLp_ += .004f * (targetGLp_ - gLp_);

    const float whiteL = nextWhite(rngL_);
    const float whiteR = nextWhite(rngR_);
    noiseLowL_ += lpTiltCoeff_ * (whiteL - noiseLowL_);
    noiseLowR_ += lpTiltCoeff_ * (whiteR - noiseLowR_);
    const float pinkL = .45f * whiteL + .55f * noiseLowL_;
    const float pinkR = .45f * whiteR + .55f * noiseLowR_;

    const float dampHp = 1.f / qHp_;
    constexpr float dampLp = 1.41421356f;  // 1 / 0.70710678
    const float hpL = svf(hpL_, pinkL, gHp_, dampHp, true);
    const float hpR = svf(hpR_, pinkR, gHp_, dampHp, true);
    const float bandL = svf(lpL_, hpL, gLp_, dampLp, false);
    const float bandR = svf(lpR_, hpR, gLp_, dampLp, false);

    // Smooth, click-free raised-cosine beat sidechain breathing, blending
    // smoothly into double-time half-beat pulse over the final quarter.
    const float halfMix = std::clamp((progress - .75f) * 4.f, 0.f, 1.f);
    const float smoothMix = halfMix * halfMix * (3.f - 2.f * halfMix);
    const float singlePulse = .5f * (1.f - std::cos(float(2.0 * kPi) * beatPhase));
    const float doublePulse = .5f * (1.f - std::cos(float(4.0 * kPi) * beatPhase));
    const float pulse = singlePulse + smoothMix * (doublePulse - singlePulse);
    const float sidechain = .72f + .28f * pulse;
    const float noiseGain = amount * (.85f + .60f * progress) * sidechain;

    const Stereo build{softClip(bandL * noiseGain), softClip(bandR * noiseGain)};

    // Tuned sub-impact on drop beat 1: 70 -> 30 Hz over 350 ms, sine starts
    // at zero phase paired with a 35 ms low-passed stereo air-release breath.
    if (impactTrigger) {
      impactActive_ = true;
      impactSamples_ = 0;
      impactEnv_ = 1.f;
      breathEnv_ = 1.f;
      impactHz_ = kImpactStartHz;
      impactSin_ = 0.f;
      impactCos_ = 1.f;
      breathLowL_ = breathLowR_ = 0.f;
      setStep(impactHz_, rate_, impactStepSin_, impactStepCos_);
    }
    float impact = 0.f;
    Stereo breath{};
    if (impactActive_) {
      if ((sample_ & 15) == 0) {
        setStep(impactHz_, rate_, impactStepSin_, impactStepCos_);
      }
      impact = impactSin_ * impactEnv_ * .74f;
      const int remaining = impactFrames_ - 1 - impactSamples_;
      if (remaining < impactFadeFrames_) {
        impact *= float(.5 * (1 - std::cos(kPi * remaining / impactFadeFrames_)));
      }
      if (impactSamples_ < breathFrames_) {
        breathLowL_ += breathLpCoeff_ * (whiteL - breathLowL_);
        breathLowR_ += breathLpCoeff_ * (whiteR - breathLowR_);
        const float fadeIn = impactSamples_ < breathFadeInFrames_
            ? float(.5 * (1 - std::cos(kPi * impactSamples_ / breathFadeInFrames_))) : 1.f;
        const float breathGain = .12f * breathEnv_ * fadeIn;
        breath = {std::clamp(breathLowL_ * breathGain, -.12f, .12f),
                  std::clamp(breathLowR_ * breathGain, -.12f, .12f)};
        breathEnv_ *= breathEnvDecay_;
      }
      rotate(impactSin_, impactCos_, impactStepSin_, impactStepCos_);
      if ((sample_ & 255) == 0) {
        const float norm = 1.5f - .5f * (impactSin_ * impactSin_ + impactCos_ * impactCos_);
        impactSin_ *= norm; impactCos_ *= norm;
      }
      impactHz_ *= impactPitchDecay_;
      impactEnv_ *= impactEnvDecay_;
      if (++impactSamples_ >= impactFrames_) {
        impactActive_ = false; impactEnv_ = 0.f; breathEnv_ = 0.f;
      }
    }

    const float buildDuck = impactActive_ || impact != 0.f ? .14f : 1.f;
    // Both terms stay bounded by unity: .14 build + .74 impact + .12 breath.
    Stereo output = (build * buildDuck + Stereo{impact, impact} + breath) * (kCapLinear * level_);
    if (!std::isfinite(output.left) || !std::isfinite(output.right)) output = {};
    ++sample_;
    return output;
  }

 private:
  struct SvfState { float band = 0, low = 0; };

  static float nextWhite(uint32_t& state) {
    state ^= state << 13;
    state ^= state >> 17;
    state ^= state << 5;
    return float(state >> 8) * (1.f / 8388608.f) - 1.f;
  }
  static float svf(SvfState& state, float input, float integrator, float damping, bool highPass) {
    const float gg = 1.f + integrator * integrator;
    const float drive = state.band + integrator * (input - state.low);
    const float feedback = integrator * damping;
    const float bp = drive / (gg + feedback);
    const float lp = state.low + integrator * bp;
    state.band = 2.f * bp - state.band;
    state.low = 2.f * lp - state.low;
    if (std::abs(state.band) + std::abs(state.low) < 1e-25f) state.band = state.low = 0.f;
    return highPass ? (input - damping * bp - lp) : lp;
  }
  static void setStep(float hz, float rate, float& stepSin, float& stepCos) {
    const float increment = float(2 * kPi) * hz / rate;
    stepSin = std::sin(increment);
    stepCos = std::cos(increment);
  }
  static void rotate(float& sine, float& cosine, float stepSin, float stepCos) {
    const float next = sine * stepCos + cosine * stepSin;
    cosine = cosine * stepCos - sine * stepSin;
    sine = next;
  }

  float rate_ = 48000, levelSlew_ = 1, level_ = 0;
  float lpTiltCoeff_ = .05f, breathLpCoeff_ = .15f;
  float gHp_ = 0, targetGHp_ = 0, gLp_ = 0, targetGLp_ = 0, qHp_ = .80f;
  SvfState hpL_, hpR_, lpL_, lpR_;
  float noiseLowL_ = 0, noiseLowR_ = 0, breathLowL_ = 0, breathLowR_ = 0;
  uint32_t rngL_ = 0x9e3779b9u, rngR_ = 0x85ebca6bu;
  uint32_t sample_ = 0;
  bool filterPrimed_ = false;
  bool impactActive_ = false;
  int impactSamples_ = 0, impactFrames_ = 0, impactFadeFrames_ = 1;
  int breathFrames_ = 1, breathFadeInFrames_ = 1;
  float impactEnv_ = 0, breathEnv_ = 0, breathEnvDecay_ = 1;
  float impactHz_ = kImpactStartHz, impactPitchDecay_ = 1, impactEnvDecay_ = 1;
  float impactSin_ = 0, impactCos_ = 1, impactStepSin_ = 0, impactStepCos_ = 1;
  bool levelPrimed_ = false;
};


class TruePeakDetector {
 public:
  static constexpr int kDelay = 2;
  void prepare(int = kDelay, float skipBelow = 0) {
    history_ = {};
    threshold_ = skipBelow / 2.38f;
    active_ = 0;
  }
  void setSkipBelow(float level) { threshold_ = level / 2.38f; }
  int delayFrames() const { return kDelay; }

  float process(Stereo sample) {
    history_ = {history_[1], history_[2], history_[3], sample};
    if (sample.peak() >= threshold_) active_ = 4;
    else if (active_ > 0) --active_;
    if (active_ == 0) return 0;
    float peak = history_[1].peak();
    for (const auto& phase : coefficients_) {
      const auto result = history_[0] * phase[0] + history_[1] * phase[1] +
                          history_[2] * phase[2] + history_[3] * phase[3];
      peak = std::max(peak, result.peak());
    }
    if (threshold_ > 0) {
      const float leading = (history_[1] - history_[0]).peak();
      const float trailing = (history_[3] - history_[2]).peak();
      peak += .48f * std::min(leading, trailing);
    }
    return peak;
  }

 private:
  static constexpr std::array<std::array<float, 4>, 4> coefficients_{{
      {{0.f, 1.f, 0.f, 0.f}},
      {{-.105f, .87559804f, .27768343f, -.04828148f}},
      {{-.10355339f, .60355339f, .60355339f, -.10355339f}},
      {{-.04828148f, .27768343f, .87559804f, -.105f}},
  }};
  std::array<Stereo, 4> history_{};
  float threshold_ = 0;
  int active_ = 0;
};

class LookaheadTruePeakLimiter {
 public:
  static int latencyForRate(double rate) { return std::max(16, int(std::lround(.003 * rate))); }
  int latencyFrames() const { return latency_; }

  /** -1.0 dBTP keeps the exact legacy constant so default output stays bit-identical. */
  static float ceilingLinear(float ceilingDbtp) {
    if (ceilingDbtp == -1.0f) return kCeiling;
    if (!std::isfinite(ceilingDbtp)) return kCeiling;
    const float db = std::clamp(ceilingDbtp, -12.0f, -0.1f);
    return float(std::pow(10.0, double(db) / 20.0));
  }

  void prepare(double rate, float ceilingDbtp = -1.0f) {
    latency_ = latencyForRate(rate);
    const float ceiling = ceilingLinear(ceilingDbtp);
    ceiling_.store(ceiling, std::memory_order_relaxed);
    detector_.prepare(std::min(TruePeakDetector::kDelay, (latency_ - 2) * 3 / 8), ceiling);
    delay_.prepare(latency_ + 2);
    peakQueue_.resize(latency_ + 3);
    gainHistory_.assign(std::max(1, (latency_ - 2 * detector_.delayFrames()) / 2), 1.f);
    gainSum_ = double(gainHistory_.size());
    head_ = tail_ = gainPos_ = 0;
    sampleIndex_ = 0;
    heldGain_ = 1;
    release_ = follow(.075, rate);
  }

  void setCeilingDbtp(float ceilingDbtp) {
    if (!std::isfinite(ceilingDbtp)) return;
    ceiling_.store(ceilingLinear(ceilingDbtp), std::memory_order_relaxed);
  }

  Stereo process(Stereo input) {
    const auto output = delay_.read(latency_);
    delay_.push(input);
    const float ceiling = ceiling_.load(std::memory_order_relaxed);
    // Follow a route change on the audio thread without resetting the detector history.
    detector_.setSkipBelow(ceiling);
    const float peak = detector_.process(input);
    const int queueSize = int(peakQueue_.size());
    while (head_ != tail_ && peakQueue_[head_].frame < sampleIndex_ - latency_) {
      if (++head_ == queueSize) head_ = 0;
    }
    while (head_ != tail_) {
      const int previous = tail_ > 0 ? tail_ - 1 : queueSize - 1;
      if (peakQueue_[previous].level > peak) break;
      tail_ = previous;
    }
    peakQueue_[tail_] = {sampleIndex_++, peak};
    if (++tail_ == queueSize) tail_ = 0;
    const float target = ceiling / std::max(ceiling, peakQueue_[head_].level);
    heldGain_ = std::min(target, heldGain_ + release_ * (1 - heldGain_));
    gainSum_ += double(heldGain_) - gainHistory_[gainPos_];
    gainHistory_[gainPos_] = heldGain_;
    if (++gainPos_ == int(gainHistory_.size())) gainPos_ = 0;
    return output * float(gainSum_ / double(gainHistory_.size()));
  }

 private:
  // -1 dBTP: same nominal ceiling as the player; the native detector also sees intersample peaks.
  static constexpr float kCeiling = .89125094f;
  struct Peak { int64_t frame; float level; };
  std::atomic<float> ceiling_{kCeiling};
  TruePeakDetector detector_;
  Delay<Stereo> delay_;
  std::vector<Peak> peakQueue_;
  std::vector<float> gainHistory_;
  double gainSum_ = 0;
  int64_t sampleIndex_ = 0;
  int latency_ = 0, head_ = 0, tail_ = 0, gainPos_ = 0;
  float heldGain_ = 1, release_ = 1;
};

}  // namespace bitchord::loopmix::vc108
