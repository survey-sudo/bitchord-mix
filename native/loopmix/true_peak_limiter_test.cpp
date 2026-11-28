// Host regression tests for the loop mix renderer's true-peak limiter.
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later.
#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <iomanip>
#include <iostream>
#include <limits>
#include <vector>

namespace {

using bitchord::loopmix::Renderer;
constexpr int kSampleRate = 48000;
constexpr int kLatency = 144;
constexpr int kSourceOffset = 8192;
constexpr int kKnotSpan = 65536;
constexpr double kPi = 3.14159265358979323846;
const float kCeiling = float(std::pow(10.0, -1.0 / 20.0));
int failures = 0;

void check(bool condition, const char* message) {
  if (!condition) {
    ++failures;
    std::cerr << "FAIL " << message << '\n';
  }
}

template <typename Signal>
void configureDeck(Renderer& renderer, int index, Signal signal) {
  auto& deck = renderer.deck(index);
  deck.left.resize(kKnotSpan + kSourceOffset);
  deck.right.resize(deck.left.size());
  for (int i = 0; i < int(deck.left.size()); ++i) {
    const auto sample = signal(i - kSourceOffset);
    deck.left[i] = sample[0];
    deck.right[i] = sample[1];
  }
  deck.knotTimes = {0.0, double(kKnotSpan)};
  deck.knotPositions = {double(kSourceOffset), double(kSourceOffset + kKnotSpan)};
  deck.runOn = true;
}

void prepare(Renderer& renderer) {
  renderer.setTruePeak(true);
  renderer.setTruePeakCeilingDb(-1.0f);
  renderer.prepare();
}

std::vector<float> renderHotMix(int blockSize) {
  Renderer renderer(kSampleRate);
  for (int deck = 0; deck < 2; ++deck) {
    configureDeck(renderer, deck, [deck](int frame) {
      const double time = double(frame) / kSampleRate;
      const double beat = time * 4.0;
      const double kickAge = (beat - std::floor(beat)) / 4.0;
      const double kick = 0.63 * std::exp(-kickAge / 0.045) * std::sin(2.0 * kPi * 57.0 * kickAge);
      const double sinePhase = 2.0 * kPi * 10000.0 * time + 0.15 * deck;
      // Taper the start and end so the interpolation measures the program,
      // including the kick transients, without an artificial cut at one second.
      const double taper = std::clamp(std::min(time, 1.0 - time) / 0.02, 0.0, 1.0);
      return std::array<float, 2>{
          float(taper * (kick + 0.59 * std::sin(sinePhase))),
          float(taper * (0.88 * kick + 0.55 * std::sin(sinePhase + 0.5)))};
    });
  }
  prepare(renderer);
  std::vector<float> output(2 * kSampleRate);
  for (int frame = 0; frame < kSampleRate; frame += blockSize) {
    renderer.render(frame, output.data() + 2 * frame, std::min(blockSize, kSampleRate - frame));
  }
  return output;
}

double truePeak8x(const std::vector<float>& output) {
  constexpr int kPhases = 8;
  constexpr int kTaps = 64;
  constexpr int kFirstTap = 1 - kTaps / 2;
  std::array<std::array<double, kTaps>, kPhases> coefficients{};
  for (int phase = 0; phase < kPhases; ++phase) {
    const double offset = double(phase) / kPhases;
    double sum = 0.0;
    for (int tap = 0; tap < kTaps; ++tap) {
      const double x = tap + kFirstTap - offset;
      const double angle = kPi * x;
      const double sinc = x == 0.0 ? 1.0 : std::sin(angle) / angle;
      const double a = angle / (kTaps / 2);
      const double window = 0.42 + 0.5 * std::cos(a) + 0.08 * std::cos(2.0 * a);
      coefficients[phase][tap] = sinc * window;
      sum += coefficients[phase][tap];
    }
    for (double& coefficient : coefficients[phase]) coefficient /= sum;
  }

  const int frames = int(output.size() / 2);
  double peak = 0.0;
  for (int frame = 0; frame < frames; ++frame) {
    for (const auto& phase : coefficients) {
      double left = 0.0;
      double right = 0.0;
      for (int tap = 0; tap < kTaps; ++tap) {
        const int source = frame + tap + kFirstTap;
        if (source < 0 || source >= frames) continue;
        left += phase[tap] * output[2 * source];
        right += phase[tap] * output[2 * source + 1];
      }
      peak = std::max({peak, std::fabs(left), std::fabs(right)});
    }
  }
  return peak;
}

void checkHotMix() {
  const std::array<std::vector<float>, 5> outputs = {
      renderHotMix(64), renderHotMix(128), renderHotMix(256), renderHotMix(512), renderHotMix(1024)};
  float maxDifference = 0.0f;
  for (size_t i = 0; i < outputs.size(); ++i) {
    for (size_t j = i + 1; j < outputs.size(); ++j) {
      for (size_t sample = 0; sample < outputs[i].size(); ++sample) {
        maxDifference = std::max(maxDifference, std::fabs(outputs[i][sample] - outputs[j][sample]));
      }
    }
  }
  double peak = 0.0;
  for (const auto& output : outputs) {
    check(std::all_of(output.begin(), output.end(), [](float value) { return std::isfinite(value); }),
          "hot mix output must be finite");
    peak = std::max(peak, truePeak8x(output));
  }
  std::cout << "block_size_max_diff=" << maxDifference << '\n'
            << "peak_8x_linear=" << peak << " peak_8x_dbtp=" << 20.0 * std::log10(peak) << '\n';
  check(maxDifference < 1e-6f, "output must be invariant across callback sizes");
  check(peak > 0.5 && peak <= kCeiling + 0.005f, "8x true peak must be audible and within the ceiling tolerance");
}

void checkGainStep() {
  constexpr int kJump = kSampleRate / 4;
  const double quiet = std::pow(10.0, -6.0 / 20.0);
  const double hot = std::pow(10.0, 3.0 / 20.0);
  Renderer renderer(kSampleRate);
  configureDeck(renderer, 0, [quiet, hot](int frame) {
    const double amplitude = frame < kJump ? quiet : hot;
    const float sample = float(amplitude * std::sin(2.0 * kPi * 100.0 * frame / kSampleRate));
    return std::array<float, 2>{sample, sample};
  });
  prepare(renderer);
  std::array<float, 2> output{};
  float previousGain = renderer.currentLimitGain();
  float maxStep = 0.0f;
  float minGain = previousGain;
  for (int frame = 0; frame < 2 * kJump; ++frame) {
    renderer.render(frame, output.data(), 1);
    const float gain = renderer.currentLimitGain();
    maxStep = std::max(maxStep, std::fabs(gain - previousGain));
    minGain = std::min(minGain, gain);
    previousGain = gain;
  }
  std::cout << "max_gain_step=" << maxStep << " min_gain=" << minGain << '\n';
  check(minGain < 0.8f && maxStep > 0.0f && maxStep < 0.03f,
        "hot sine must trigger limiting without a gain step of 0.03 or more");
}

void checkMonotonicClamp() {
  constexpr std::array<float, 13> kProbes = {
      -20.0f, -10.0f, -1.001f, -0.99f, -0.95f, -0.5f, 0.0f, 0.5f, 0.95f, 0.99f, 1.001f, 10.0f, 20.0f};
  constexpr int kProbeSpan = 2048;
  constexpr int kProbeStart = 512;
  constexpr int kProbeLength = 96;
  constexpr int kStretchWarmup = 8192;
  constexpr int kRecovery = 24000;
  constexpr int kLastProbe = (int(kProbes.size()) - 1) * kProbeSpan + kRecovery;
  constexpr int kFrames = kStretchWarmup + kLastProbe + kProbeSpan + kLatency;
  constexpr float kReferenceScale = 1.0f / 32.0f;
  const auto carrier = [](int) { return std::array<float, 2>{1.0f, 0.96f}; };

  Renderer renderer(kSampleRate);
  Renderer reference(kSampleRate);
  for (int deck = 0; deck < 2; ++deck) {
    configureDeck(renderer, deck, carrier);
    configureDeck(reference, deck, carrier);
  }
  prepare(renderer);
  reference.prepare();
  std::vector<float> dry(2 * kFrames);
  float maxAbs = 0.0f;
  float maxUnclamped = 0.0f;
  int positiveClips = 0;
  int negativeClips = 0;
  int foldbackCrossings = 0;
  bool finite = true;
  bool matchesClamp = true;
  bool monotonic = true;
  for (int frame = 0; frame < kFrames; ++frame) {
    // Apply the probes after stretch via the deck level, with a four-frame
    // rise so FIR overshoot at a hard edge does not hide the safety clamp.
    const int probeFrame = frame - kStretchWarmup;
    const int probe = std::clamp(probeFrame / kProbeSpan, 0, int(kProbes.size()) - 1);
    const int start = (probe == int(kProbes.size()) - 1 ? kLastProbe : probe * kProbeSpan) + kProbeStart;
    const int age = probeFrame - start;
    float level = 0.0f;
    if (age >= 0 && age < kProbeLength) {
      const double rise = std::min(age, 4) / 4.0;
      level = kProbes[probe] * float(0.5 - 0.5 * std::cos(kPi * rise));
    }
    // Each deck stays within +/-10. The two summed extremes exercise
    // pre-clamp values on both sides of the old foldback threshold at 1.
    const float primary = std::clamp(level, -10.0f, 10.0f);
    renderer.deck(0).level = primary;
    renderer.deck(1).level = level - primary;
    // The reference stays below the legacy limiter's knee. Undo its scale
    // to measure the delayed mix bus before the true-peak limiter's gain.
    reference.deck(0).level = primary * kReferenceScale;
    reference.deck(1).level = (level - primary) * kReferenceScale;
    reference.render(frame, dry.data() + 2 * frame, 1);
    std::array<float, 2> output{};
    std::array<float, 2> unclamped{};
    renderer.render(frame, output.data(), 1);
    for (int channel = 0; channel < 2; ++channel) {
      if (frame >= kLatency) {
        unclamped[channel] = dry[2 * (frame - kLatency) + channel] / kReferenceScale * renderer.currentLimitGain();
      }
      const float input = unclamped[channel];
      const float actual = output[channel];
      const float expected = std::clamp(input, -kCeiling, kCeiling);
      finite &= std::isfinite(actual);
      matchesClamp &= std::fabs(actual - expected) <= 1e-7f;
      maxAbs = std::max(maxAbs, std::fabs(actual));
      maxUnclamped = std::max(maxUnclamped, std::fabs(input));
      if (input > kCeiling) ++positiveClips;
      if (input < -kCeiling) ++negativeClips;
    }
    // The stereo channels share one gain and reach the clamp on the same
    // frame. A louder channel must keep its ordering through saturation.
    if (std::fabs(unclamped[0] - unclamped[1]) > 1e-7f) {
      const int louder = unclamped[0] > unclamped[1] ? 0 : 1;
      monotonic &= output[louder] >= output[1 - louder];
    }
    const auto [lower, higher] = std::minmax({std::fabs(unclamped[0]), std::fabs(unclamped[1])});
    if (lower > kCeiling && lower < 1.0f && higher > 1.0f) ++foldbackCrossings;
  }
  std::cout << "clamp_max_abs=" << maxAbs << " max_before_clamp=" << maxUnclamped
            << " positive_clips=" << positiveClips << " negative_clips=" << negativeClips
            << " foldback_crossings=" << foldbackCrossings << '\n';
  check(finite && maxAbs <= kCeiling + 1e-7f, "clamp output must be finite and within both rails");
  check(matchesClamp && monotonic, "clamp must preserve ordering and saturate without foldback");
  check(foldbackCrossings > 0 && positiveClips > 0 && negativeClips > 0,
        "clamp probes must exercise both rails and the old foldback threshold");
}

void checkLatency() {
  Renderer renderer(kSampleRate);
  const int disabled = renderer.limiterLatencyFrames();
  prepare(renderer);
  const int enabled = renderer.limiterLatencyFrames();
  renderer.setTruePeak(false);
  renderer.setLoudnessMatch(true, -12.0f);
  const int loudness = renderer.limiterLatencyFrames();
  renderer.setLoudnessMatch(false, -12.0f);
  const int reDisabled = renderer.limiterLatencyFrames();
  std::cout << "latency_disabled_frames=" << disabled << " latency_enabled_frames=" << enabled
            << " latency_loudness_only_frames=" << loudness << " latency_re_disabled_frames=" << reDisabled << '\n';
  check(disabled == 0 && reDisabled == 0, "disabled true-peak limiter must introduce no lookahead latency");
  check(enabled == kLatency && loudness == kLatency, "true-peak limiter must introduce 144 frames at 48 kHz");
}

void checkUnpreparedAndCallbackJump() {
  // 1) Calling render() with truePeak enabled BEFORE prepare() must never SIGFPE (% 0) or OOB.
  {
    Renderer unprepared(kSampleRate);
    unprepared.setTruePeak(true);
    unprepared.setTruePeakCeilingDb(-1.0f);
    std::vector<float> out(2 * 512, 1.0f);
    unprepared.render(0, out.data(), 512);
    bool allZeroFinite = true;
    for (float v : out) {
      allZeroFinite &= std::isfinite(v) && v == 0.0f;
    }
    check(allZeroFinite, "unprepared render with truePeakEnabled must produce finite silence without crashing");
  }

  // 2) Sudden callback size jump 256 -> 4096 after prepare() must stay bounded and crash-free.
  {
    Renderer renderer(kSampleRate);
    const auto hot = [](int n) {
      const double t = double(n) / double(kSampleRate);
      const float s = 1.6f * float(std::sin(2.0 * kPi * 997.0 * t));
      return std::array<float, 2>{s, s};
    };
    configureDeck(renderer, 0, hot);
    configureDeck(renderer, 1, hot);
    prepare(renderer);

    std::vector<float> smallBuf(2 * 256);
    std::vector<float> largeBuf(2 * 4096);
    renderer.render(0, smallBuf.data(), 256);
    renderer.render(256, largeBuf.data(), 4096);
    float maxAbs = 0.0f;
    bool allFinite = true;
    for (float v : smallBuf) {
      allFinite &= std::isfinite(v);
      maxAbs = std::max(maxAbs, std::fabs(v));
    }
    for (float v : largeBuf) {
      allFinite &= std::isfinite(v);
      maxAbs = std::max(maxAbs, std::fabs(v));
    }
    std::cout << "callback_jump_max_abs=" << maxAbs << '\n';
    check(allFinite && maxAbs <= kCeiling + 1e-6f,
          "callback size jump 256->4096 must stay finite and within ceiling");
  }
}

}  // namespace

int main() {
  std::cout << std::setprecision(std::numeric_limits<double>::max_digits10);
  checkHotMix();
  checkGainStep();
  checkMonotonicClamp();
  checkLatency();
  checkUnpreparedAndCallbackJump();
  return failures == 0 ? 0 : 1;
}
