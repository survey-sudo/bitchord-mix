#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

namespace bitchord::loopmix::vc108 {

constexpr double kPi = 3.14159265358979323846;

struct Stereo {
  float left = 0, right = 0;
  Stereo operator+(Stereo rhs) const { return {left + rhs.left, right + rhs.right}; }
  Stereo operator*(float gain) const { return {left * gain, right * gain}; }
  float peak() const { return std::max(std::abs(left), std::abs(right)); }
};

inline float follow(double seconds, double rate) { return float(-std::expm1(-1 / (seconds * rate))); }

struct Biquad {
  double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
  std::array<double, 2> z1{}, z2{};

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
  float tick(int channel, double input) {
    const double output = b0 * input + z1[channel];
    z1[channel] = b1 * input - a1 * output + z2[channel];
    z2[channel] = b2 * input - a2 * output;
    if (std::abs(z1[channel]) + std::abs(z2[channel]) < 1e-30) z1[channel] = z2[channel] = 0;
    return float(output);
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
    smoothing_ = follow(.005, rate);
  }

  Stereo process(Stereo input, const std::array<float, 4>& target = {1, 1, 1, 1}) {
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
      gain_[lane] += smoothing_ * (target[lane] - gain_[lane]);
      if (std::abs(gain_[lane] - target[lane]) < 1e-7f) gain_[lane] = target[lane];
      output = output + band[lane] * gain_[lane];
    }
    return output;
  }

 private:
  std::array<std::array<Biquad, 2>, 3> low_{}, high_{};
  Biquad alignLowMid_, alignLowAir_, alignMidAir_;
  std::array<float, 4> gain_{1, 1, 1, 1};
  float smoothing_ = 1;
};

enum class FilterMode { BYPASS, HPF, LPF, SPLIT_MID };

class ClubSvfFilter {
 public:
  void prepare(double rate, FilterMode mode = FilterMode::BYPASS, double cutoff = 1000) {
    rate_ = rate;
    lastCutoff_ = clampCutoff(mode, cutoff);
    logCutoff_ = targetLog_ = std::log(lastCutoff_);
    smoothing_ = follow(.005, rate);
    mode_ = mode;
    weights_ = weightsFor(mode);
    state_ = {};
    splitState_ = {};
  }

  Stereo process(Stereo input, FilterMode mode, double cutoff, float resonance = .70710678f) {
    if (mode_ == FilterMode::BYPASS && mode == FilterMode::BYPASS && weights_[0] > .999999f) return input;
    cutoff = clampCutoff(mode, cutoff);
    if (cutoff != lastCutoff_) { lastCutoff_ = cutoff; targetLog_ = std::log(cutoff); }
    logCutoff_ += smoothing_ * (targetLog_ - logCutoff_);
    if (mode != mode_) mode_ = mode;
    const auto targets = weightsFor(mode_);
    for (size_t index = 0; index < weights_.size(); ++index)
      weights_[index] += smoothing_ * (targets[index] - weights_[index]);
    const double integrator = std::tan(kPi * std::exp(logCutoff_) / rate_);
    const double damping = 1 / double(std::clamp(resonance, .5f, 3.f));
    return {tick(0, input.left, integrator, damping), tick(1, input.right, integrator, damping)};
  }

 private:
  struct State {
    double band = 0, low = 0;

    std::array<double, 3> tick(double input, double integrator, double damping, bool driven) {
      const double gg = 1 + integrator * integrator;
      const double drive = band + integrator * (input - low);
      const double feedback = integrator * damping;
      double bp = drive / (gg + feedback);
      if (driven && std::abs(bp) > 1e-5) {
        for (int iteration = 0; iteration < 2; ++iteration) {
          const double soft = std::tanh(bp);
          bp -= (gg * bp + feedback * (.85 * bp + .15 * soft) - drive) /
                (gg + feedback * (1 - .15 * soft * soft));
        }
      }
      const double lp = low + integrator * bp;
      band = 2 * bp - band;
      low = 2 * lp - low;
      if (std::abs(band) + std::abs(low) < 1e-25) band = low = 0;
      const double damped = driven ? .85 * bp + .15 * std::tanh(bp) : bp;
      return {input - damping * damped - lp, lp, bp};
    }
  };

  static std::array<float, 4> weightsFor(FilterMode mode) {
    return {float(mode == FilterMode::BYPASS), float(mode == FilterMode::HPF),
            float(mode == FilterMode::LPF), float(mode == FilterMode::SPLIT_MID)};
  }
  double clampCutoff(FilterMode mode, double cutoff) const {
    if (mode == FilterMode::SPLIT_MID) cutoff = std::clamp(cutoff, 450., 1900.);
    return std::clamp(cutoff, 20., std::min(18000., .45 * rate_));
  }
  float tick(int channel, float input, double integrator, double damping) {
    const auto bands = state_[channel].tick(input, integrator, damping, true);
    double split = input;
    if (weights_[3] > 1e-6f) {
      constexpr double splitDamping = .72;
      const double bp = splitState_[channel][0].tick(input, integrator, splitDamping, false)[2] * splitDamping;
      split -= .88 * splitState_[channel][1].tick(bp, integrator, splitDamping, false)[2] * splitDamping;
    }
    return float(weights_[0] * input + weights_[1] * bands[0] + weights_[2] * bands[1] + weights_[3] * split);
  }

  double rate_ = 48000, lastCutoff_ = 1000, logCutoff_ = 0, targetLog_ = 0;
  float smoothing_ = 1;
  FilterMode mode_ = FilterMode::BYPASS;
  std::array<float, 4> weights_{1, 0, 0, 0};
  std::array<State, 2> state_{};
  std::array<std::array<State, 2>, 2> splitState_{};
};

template <class Sample>
class Delay {
 public:
  void prepare(size_t capacity) { ring_.assign(capacity, Sample{}); write_ = 0; }
  Sample read(double delay) const {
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

class DubEchoUnit {
 public:
  void prepare(double rate, double delaySeconds = .5) {
    rate_ = rate;
    line_.prepare(size_t(std::ceil(2.5 * rate)) + 2);
    tap_ = samples(delaySeconds);
    slew_ = follow(.035, rate);
    high_.prepare(rate, 280, Biquad::High);
    low_.prepare(rate, 5500, Biquad::Low);
  }

  Stereo process(Stereo preFaderSend, double delaySeconds, float feedback) {
    tap_ += std::clamp((samples(delaySeconds) - tap_) * slew_, -.08, .08);
    const auto wet = line_.read(tap_);
    const auto filtered = low_.process(high_.process(wet));
    feedback = std::clamp(feedback, 0.f, .94f);
    line_.push(preFaderSend + Stereo{std::tanh(filtered.right), std::tanh(filtered.left)} * feedback);
    return wet;
  }

 private:
  double samples(double seconds) const { return std::clamp(seconds * rate_, 1., rate_ * 2.5); }
  double rate_ = 48000, tap_ = 1;
  float slew_ = 1;
  Delay<Stereo> line_;
  Biquad high_, low_;
};

class HallFreezeReverb {
 public:
  void prepare(double rate) {
    rate_ = rate;
    preDelay_ = std::max(1., std::round(.020 * rate));
    pre_.prepare(size_t(preDelay_) + 2);
    for (size_t index = 0; index < line_.size(); ++index) {
      constexpr double hallSec[] = {.0371, .0533, .0719, .0893};
      constexpr double diffuserSec[] = {.0047, .0061, .0073, .0097};
      delay_[index] = std::round(hallSec[index] * rate);
      line_[index].prepare(size_t(delay_[index]) + 2);
      diffDelay_[index] = diffuserSec[index] * rate;
      diffuser_[index].prepare(size_t(std::ceil(diffDelay_[index] + .001 * rate)) + 2);
      phase_[index] = .25 * index;
    }
    high_.prepare(rate, 250, Biquad::High);
    attack_ = follow(.008, rate);
    lastBeat_ = .5;
    release_ = follow(.120, rate);
    freezeMix_ = kickEnv_ = 0;
  }

  Stereo process(Stereo send, bool freeze, float kickEnvelope, double beatSec) {
    freezeMix_ += attack_ * ((freeze ? 1.f : 0.f) - freezeMix_);
    const auto predelayed = pre_.read(preDelay_);
    pre_.push(send * (1 - freezeMix_));
    std::array<float, 4> tap{};
    for (size_t index = 0; index < tap.size(); ++index) tap[index] = line_[index].read(delay_[index]);
    const auto [first, second, third, fourth] = tap;
    const std::array<float, 4> matrix{first + second + third + fourth, first - second + third - fourth,
                                      first + second - third - fourth, first - second - third + fourth};
    for (size_t index = 0; index < tap.size(); ++index) {
      phase_[index] += (.19 + .071 * index) / rate_;
      if (phase_[index] >= 1) phase_[index] -= 1;
      const double modulation = .00045 * rate_ * std::sin(2 * kPi * phase_[index]);
      const float delayed = diffuser_[index].read(diffDelay_[index] + modulation);
      const float excitation = (index % 2 == 0 ? predelayed.left : predelayed.right) * (index < 2 ? .5f : -.5f);
      const float internal = excitation + .54f * delayed;
      diffuser_[index].push(internal);
      line_[index].push(delayed - .54f * internal + .5f * (.72f + .24f * freezeMix_) * matrix[index]);
    }
    beatSec = std::clamp(beatSec, .25, 1.25);
    if (std::abs(beatSec - lastBeat_) > .001) {
      lastBeat_ = beatSec;
      release_ = follow(.24 * beatSec, rate_);
    }
    const float targetDuck = std::clamp(std::abs(kickEnvelope) * 8.f, 0.f, 1.f);
    kickEnv_ += (targetDuck > kickEnv_ ? attack_ : release_) * (targetDuck - kickEnv_);
    const auto wet = high_.process({.5f * (first + second - third - fourth), .5f * (first - second - third + fourth)});
    return wet * (1 - .49881277f * kickEnv_);
  }

 private:
  double rate_ = 48000, preDelay_ = 1, lastBeat_ = .5;
  Delay<Stereo> pre_;
  std::array<Delay<float>, 4> line_, diffuser_;
  std::array<double, 4> delay_{}, diffDelay_{}, phase_{};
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

class TruePeakDetector {
 public:
  static constexpr int kDelay = 48;
  void prepare(int delay = kDelay, float skipBelow = 0) {
    delay_ = std::clamp(delay, 4, kDelay);
    taps_ = 2 * delay_;
    write_ = 0;
    active_ = 0;
    left_ = right_ = {};
    double maxAbsSum = 1;
    for (size_t phase = 0; phase < coefficients_.size(); ++phase) {
      double sum = 0;
      for (int tap = 0; tap < taps_; ++tap) {
        const double offset = tap - (delay_ - 1) - (phase + 1) / 8.;
        const double sinc = std::sin(kPi * offset) / (kPi * offset);
        const double value = sinc * (.5 + .5 * std::cos(kPi * offset / delay_));
        coefficients_[phase][tap] = float(value);
        sum += value;
      }
      double absSum = 0;
      for (int tap = 0; tap < taps_; ++tap) {
        coefficients_[phase][tap] /= float(sum);
        absSum += std::abs(coefficients_[phase][tap]);
      }
      maxAbsSum = std::max(maxAbsSum, absSum);
    }
    skipThreshold_ = float(skipBelow / maxAbsSum);
  }
  int delayFrames() const { return delay_; }

  float process(Stereo sample) {
    left_[write_] = left_[write_ + taps_] = sample.left;
    right_[write_] = right_[write_ + taps_] = sample.right;
    if (++write_ == taps_) write_ = 0;
    if (sample.peak() >= skipThreshold_) active_ = taps_;
    else if (active_ > 0) --active_;
    if (active_ == 0) return 0;
    const float* left = left_.data() + write_;
    const float* right = right_.data() + write_;
    float peak = std::max(std::abs(left[delay_ - 1]), std::abs(right[delay_ - 1]));
    for (const auto& phase : coefficients_) {
      float reconstructedL = 0, reconstructedR = 0;
      for (int tap = 0; tap < taps_; ++tap) {
        reconstructedL += phase[tap] * left[tap];
        reconstructedR += phase[tap] * right[tap];
      }
      peak = std::max({peak, std::abs(reconstructedL), std::abs(reconstructedR)});
    }
    return peak;
  }

 private:
  static constexpr int kTaps = 2 * kDelay;
  std::array<std::array<float, kTaps>, 7> coefficients_{};
  std::array<float, 2 * kTaps> left_{}, right_{};
  int write_ = 0, delay_ = kDelay, taps_ = kTaps, active_ = 0;
  float skipThreshold_ = 0;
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
    release_ = follow(.085, rate);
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
