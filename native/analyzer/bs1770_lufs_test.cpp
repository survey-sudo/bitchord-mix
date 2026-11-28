// Host regression checks for ITU-R BS.1770-4 K-weighted gated integrated LUFS.
//
/*   g++ -std=c++17 -O3 -fno-fast-math -ffp-contract=off -Wall -Wextra
     -I native native/analyzer/bs1770_lufs_test.cpp
     native/analyzer/audio_analysis.cpp native/analyzer/tempo_analysis.cpp
     -o /tmp/bs1770_lufs_test && /tmp/bs1770_lufs_test */
//
// ASan/UBSan uses the same sources and flags with -O1 -g and
// -fsanitize=address,undefined.

#include "analyzer/audio_analysis.h"

#include <cmath>
#include <cstdio>
#include <vector>

namespace {

int failures = 0;

void Check(bool condition, const char* message) {
  if (!condition) {
    std::printf("FAIL %s\n", message);
    ++failures;
  }
}

std::vector<float> Sine(double frequency, double sample_rate, double duration, double amplitude) {
  const size_t sample_count = static_cast<size_t>(std::llround(sample_rate * duration));
  std::vector<float> samples(sample_count);
  for (size_t index = 0; index < sample_count; ++index) {
    samples[index] = static_cast<float>(
      amplitude * std::sin(2.0 * 3.14159265358979323846 * frequency * index / sample_rate));
  }
  return samples;
}

double Analyze(const std::vector<float>& samples, double sample_rate, double duration) {
  return bitchord::smart::AnalyzeAudio(samples, sample_rate, duration).loudness_lufs;
}

void CheckRange(double value, double minimum, double maximum, const char* message) {
  Check(value >= minimum && value <= maximum, message);
}

}  // namespace

int main() {
  const double sample_rates[] = {48000.0, 44100.0, 22050.0, 11025.0};
  double lufs_997[4]{};
  for (size_t index = 0; index < 4; ++index) {
    const double sample_rate = sample_rates[index];
    const double loudness = Analyze(
      Sine(997.0, sample_rate, 4.0, 1.0), sample_rate, 4.0);
    lufs_997[index] = loudness;
    std::printf("997 Hz sr=%.0f loudness_lufs=%.9f\n", sample_rate, loudness);
    CheckRange(loudness, -3.16, -2.86, "997 Hz loudness is -3.01 +/- 0.15 LUFS");
  }

  const size_t rlb_rates[] = {48000, 11025};
  for (size_t index = 0; index < 2; ++index) {
    const double sample_rate = static_cast<double>(rlb_rates[index]);
    const double loudness = Analyze(
      Sine(50.0, sample_rate, 4.0, 1.0), sample_rate, 4.0);
    std::printf(
      "50 Hz sr=%.0f loudness_lufs=%.9f vs_997=%.9f\n",
      sample_rate,
      loudness,
      lufs_997[index == 0 ? 0 : 3]);
    CheckRange(loudness, -7.95, -7.40, "50 Hz loudness follows the RLB attenuation curve");
    Check(loudness < lufs_997[index == 0 ? 0 : 3] - 4.0,
      "50 Hz is more than 4 LU below 997 Hz at the same sample rate");
  }

  for (size_t index = 0; index < 2; ++index) {
    const double sample_rate = static_cast<double>(rlb_rates[index]);
    const size_t total_samples = static_cast<size_t>(std::llround(sample_rate * 20.0));
    const size_t half_samples = total_samples / 2;
    std::vector<float> half_silent(total_samples, 0.0f);
    const std::vector<float> active = Sine(997.0, sample_rate, 10.0, std::pow(10.0, -10.0 / 20.0));
    for (size_t sample = 0; sample < active.size(); ++sample) {
      half_silent[half_samples + sample] = active[sample];
    }
    const std::vector<float> continuous = Sine(
      997.0, sample_rate, 20.0, std::pow(10.0, -10.0 / 20.0));
    const double half_silent_lufs = Analyze(half_silent, sample_rate, 20.0);
    const double continuous_lufs = Analyze(continuous, sample_rate, 20.0);
    const double delta = std::abs(half_silent_lufs - continuous_lufs);
    std::printf(
      "gating sr=%.0f half_silent_lufs=%.9f continuous_lufs=%.9f delta=%.9f\n",
      sample_rate,
      half_silent_lufs,
      continuous_lufs,
      delta);
    Check(delta <= 0.2, "50 percent silence is removed by two-stage gating");
  }

  const double silence_lufs = Analyze(
    std::vector<float>(static_cast<size_t>(std::llround(48000.0 * 4.0)), 0.0f),
    48000.0,
    4.0);
  std::printf("silence sr=48000 loudness_lufs=%.9f\n", silence_lufs);
  Check(silence_lufs == -70.0, "pure silence returns -70.0 LUFS");

  if (failures != 0) {
    std::printf("%d check(s) failed\n", failures);
    return 1;
  }
  std::printf("all BS.1770-4 LUFS checks passed\n");
  return 0;
}
