#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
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

  enum Shape { Low, High, Allpass, Band };
  void prepare(double rate, double hz, Shape shape, double q = std::sqrt(.5)) {
    const double omega = 2 * kPi * std::clamp(hz, 1.0, .45 * rate) / rate;
    const double cosine = std::cos(omega), alpha = std::sin(omega) / (2 * q);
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
  void prepare(double rate, std::array<float, 4> initial = {1, 1, 1, 1}) {
    const double frequencies[] = {150, 650, 3500};
    for (int band = 0; band < 3; ++band) {
      for (auto& stage : low_[band]) stage.prepare(rate, frequencies[band], Biquad::Low);
      for (auto& stage : high_[band]) stage.prepare(rate, frequencies[band], Biquad::High);
    }
    alignLowMid_.prepare(rate, 650, Biquad::Allpass);
    alignLowAir_.prepare(rate, 3500, Biquad::Allpass);
    alignMidAir_.prepare(rate, 3500, Biquad::Allpass);
    gain_ = initial;
    edgeStep_ = 1.f / float(.020 * rate);
    wet_ = unity(initial) ? 0.f : 1.f;
  }

  Stereo process(Stereo input, const std::array<float, 4>& target = {1, 1, 1, 1}) {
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
  std::array<float, 4> gain_{1, 1, 1, 1};
  static bool unity(const std::array<float, 4>& gain) {
    return std::abs(gain[0] - 1.f) < 1e-4f && std::abs(gain[1] - 1.f) < 1e-4f &&
           std::abs(gain[2] - 1.f) < 1e-4f && std::abs(gain[3] - 1.f) < 1e-4f;
  }
  float edgeStep_ = 1, wet_ = 0;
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
 *  - stereo-decorrelated pink/white noise through a warm resonant band-pass
 *    swept 280 Hz -> 9.5 kHz at Q 2.8,
 *  - a key-tuned sine/octave harmonic pair rising one octave toward the
 *    incoming song's root pitch class, gently pumped to the beat grid,
 *  - an optional 70 -> 30 Hz exponential sub-impact (350 ms) on drop beat 1.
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

  void prepare(float rate, int pitchClass) {
    rate_ = rate;
    const int key = std::clamp(pitchClass, 0, 11);
    rootHz_ = 261.62556f * std::exp2(float(key) / 12.f);
    levelSlew_ = follow(.035f, rate);
    impactFrames_ = std::max(1, int(std::lround(kImpactSeconds * rate)));
    impactFadeFrames_ = std::max(1, int(std::lround(.020f * rate)));
    impactPitchDecay_ = std::exp(std::log(kImpactEndHz / kImpactStartHz) / (kImpactSeconds * rate));
    impactEnvDecay_ = std::exp(-4.605f / (kImpactSeconds * rate));
    reset();
  }

  void reset() {
    sample_ = 0;
    integrator_ = targetIntegrator_ = 0;
    noiseLowL_ = noiseLowR_ = pinkL_ = pinkR_ = 0;
    bandL_ = bandR_ = {};
    toneSin_ = toneSin2_ = 0;
    toneCos_ = toneCos2_ = 1;
    toneStepSin_ = toneStepSin2_ = 0;
    toneStepCos_ = toneStepCos2_ = 1;
    impactActive_ = false;
    impactSamples_ = 0;
    impactEnv_ = 0;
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

    // Swept resonant band-pass coefficient (control-rate tan, audio-rate slew).
    if ((sample_ & 7) == 0) {
      const float hz = 280.f * std::exp2(progress * 5.08496f);  // log2(9500/280)
      targetIntegrator_ = std::tan(float(kPi) * std::min(hz, .45f * rate_) / rate_);
    }
    integrator_ += .004f * (targetIntegrator_ - integrator_);

    rngL_ ^= rngL_ << 13; rngL_ ^= rngL_ >> 17; rngL_ ^= rngL_ << 5;
    rngR_ ^= rngR_ << 13; rngR_ ^= rngR_ >> 17; rngR_ ^= rngR_ << 5;
    const float whiteL = float(rngL_ >> 8) * (1.f / 8388608.f) - 1.f;
    const float whiteR = float(rngR_ >> 8) * (1.f / 8388608.f) - 1.f;
    noiseLowL_ += .05f * (whiteL - noiseLowL_);
    noiseLowR_ += .05f * (whiteR - noiseLowR_);
    pinkL_ = .62f * whiteL + .38f * noiseLowL_;
    pinkR_ = .62f * whiteR + .38f * noiseLowR_;
    const float bandL = band(bandL_, pinkL_);
    const float bandR = band(bandR_, pinkR_);

    // Harmonic pitch riser: root -> octave up toward the incoming key.
    if ((sample_ & 31) == 0) {
      const float f0 = rootHz_ * std::exp2(progress);
      setStep(f0, rate_, toneStepSin_, toneStepCos_);
      setStep(f0 * 2.f, rate_, toneStepSin2_, toneStepCos2_);
    }
    rotate(toneSin_, toneCos_, toneStepSin_, toneStepCos_);
    rotate(toneSin2_, toneCos2_, toneStepSin2_, toneStepCos2_);
    if ((sample_ & 1023) == 0) {
      const float norm = 1.5f - .5f * (toneSin_ * toneSin_ + toneCos_ * toneCos_);
      toneSin_ *= norm; toneCos_ *= norm;
      const float norm2 = 1.5f - .5f * (toneSin2_ * toneSin2_ + toneCos2_ * toneCos2_);
      toneSin2_ *= norm2; toneCos2_ *= norm2;
    }
    const float pump = .62f + .38f * beatPhase;  // breathes against the kick
    const float noiseGain = amount * (.16f + .20f * progress);
    const float toneGain = amount * (.045f + .075f * progress) * pump;
    const float toneL = (toneSin_ + .42f * toneSin2_) * toneGain;

    // Tuned sub-impact on drop beat 1: 70 -> 30 Hz over 350 ms, sine starts
    // at zero phase so the hit has no leading click.
    if (impactTrigger) {
      impactActive_ = true;
      impactSamples_ = 0;
      impactEnv_ = 1.f;
      impactHz_ = kImpactStartHz;
      impactSin_ = 0.f;
      impactCos_ = 1.f;
      setStep(impactHz_, rate_, impactStepSin_, impactStepCos_);
    }
    float impact = 0.f;
    if (impactActive_) {
      if ((sample_ & 15) == 0) {
        setStep(impactHz_, rate_, impactStepSin_, impactStepCos_);
      }
      impact = impactSin_ * impactEnv_ * .85f;
      const int remaining = impactFrames_ - 1 - impactSamples_;
      if (remaining < impactFadeFrames_) {
        impact *= float(.5 * (1 - std::cos(kPi * remaining / impactFadeFrames_)));
      }
      rotate(impactSin_, impactCos_, impactStepSin_, impactStepCos_);
      if ((sample_ & 255) == 0) {
        const float norm = 1.5f - .5f * (impactSin_ * impactSin_ + impactCos_ * impactCos_);
        impactSin_ *= norm; impactCos_ *= norm;
      }
      impactHz_ *= impactPitchDecay_;
      impactEnv_ *= impactEnvDecay_;
      if (++impactSamples_ >= impactFrames_) {
        impactActive_ = false; impactEnv_ = 0.f;
      }
    }

    // Reserve headroom for the bounded noise, both tones and sub-impact before
    // synthesis. Per-sample peak normalization flattened the impact's sine and
    // made quiet deck references produce more distortion, not quieter FX.
    constexpr float maximumLayers = .36f + 1.42f * .12f + .85f;
    const float gain = kCapLinear * level_ / maximumLayers;
    Stereo output{bandL * noiseGain + toneL + impact,
                  bandR * noiseGain + toneL + impact};
    output = output * gain;
    if (!std::isfinite(output.left) || !std::isfinite(output.right)) output = {};
    ++sample_;
    return output;
  }

 private:
  struct BandState { float band = 0, low = 0; };

  float band(BandState& state, float input) {
    constexpr float kRiserDamping = 1.f / 2.8f;  // Q = 2.8
    const float gg = 1 + integrator_ * integrator_;
    const float drive = state.band + integrator_ * (input - state.low);
    const float feedback = integrator_ * kRiserDamping;
    const float bp = drive / (gg + feedback);
    const float lp = state.low + integrator_ * bp;
    state.band = 2 * bp - state.band;
    state.low = 2 * lp - state.low;
    if (std::abs(state.band) + std::abs(state.low) < 1e-25f) state.band = state.low = 0;
    return softClip(bp);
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

  float rate_ = 48000, rootHz_ = 261.62556f, levelSlew_ = 1, level_ = 0;
  float integrator_ = 0, targetIntegrator_ = 0;
  BandState bandL_, bandR_;
  float noiseLowL_ = 0, noiseLowR_ = 0, pinkL_ = 0, pinkR_ = 0;
  uint32_t rngL_ = 0x9e3779b9u, rngR_ = 0x85ebca6bu;
  uint32_t sample_ = 0;
  float toneSin_ = 0, toneCos_ = 1, toneStepSin_ = 0, toneStepCos_ = 1;
  float toneSin2_ = 0, toneCos2_ = 1, toneStepSin2_ = 0, toneStepCos2_ = 1;
  bool impactActive_ = false;
  int impactSamples_ = 0, impactFrames_ = 0, impactFadeFrames_ = 1;
  float impactEnv_ = 0, impactHz_ = kImpactStartHz, impactPitchDecay_ = 1, impactEnvDecay_ = 1;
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

  void prepare(double rate) {
    latency_ = latencyForRate(rate);
    detector_.prepare(std::min(TruePeakDetector::kDelay, (latency_ - 2) * 3 / 8), kCeiling);
    delay_.prepare(latency_ + 2);
    peakQueue_.resize(latency_ + 3);
    gainHistory_.assign(std::max(1, (latency_ - 2 * detector_.delayFrames()) / 2), 1.f);
    gainSum_ = double(gainHistory_.size());
    head_ = tail_ = gainPos_ = 0;
    sampleIndex_ = 0;
    heldGain_ = 1;
    release_ = follow(.075, rate);
  }

  Stereo process(Stereo input) {
    const auto output = delay_.read(latency_);
    delay_.push(input);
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
    const float target = kCeiling / std::max(kCeiling, peakQueue_[head_].level);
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
