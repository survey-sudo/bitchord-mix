// Host regression checks for vc168 streaming 22.05 kHz whole-track analysis:
//  * AnalyzeAudio(float) and AnalyzeAudioInt16(int16) agree at 22,050 Hz.
//  * The O(1)-RAM streaming IntegratedLufs matches the original whole-track
//    weighted-vector reference at 48k, 44.1k, 22.05k and 11.025k.
//
// Build (example):
//   c++ -std=c++20 -O2 -Wall -Wextra -I native
//     native/analyzer/streaming_22k_analysis_test.cpp
//     native/analyzer/audio_analysis.cpp native/analyzer/tempo_analysis.cpp
//     -o /tmp/streaming_22k_analysis_test && /tmp/streaming_22k_analysis_test
//
// ASan/UBSan: same sources with -O1 -g -fsanitize=address,undefined.

#include "analyzer/audio_analysis.h"
#include "analyzer/k_weighting.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <numeric>
#include <string>
#include <vector>

namespace {

constexpr double kPi = 3.14159265358979323846;
int failures = 0;

void Check(bool condition, const std::string& message) {
  if (!condition) {
    std::printf("FAIL %s\n", message.c_str());
    ++failures;
  }
}

double ReferenceLufs(const std::vector<float>& samples, double sample_rate) {
  if (samples.empty() || !std::isfinite(sample_rate) || sample_rate <= 0.0) return -70.0;
  auto pre_filter = bitchord::smart::dsp::MakeKWeightingPreFilter(sample_rate);
  auto rlb_filter = bitchord::smart::dsp::MakeKWeightingRlbFilter(sample_rate);
  std::vector<double> weighted(samples.size());
  for (size_t index = 0; index < samples.size(); ++index) {
    const double input = std::isfinite(samples[index])
      ? static_cast<double>(samples[index])
      : 0.0;
    weighted[index] = rlb_filter.Process(pre_filter.Process(input));
  }
  const size_t block_size = std::max<size_t>(
    1, static_cast<size_t>(std::llround(0.400 * sample_rate)));
  const size_t hop = std::max<size_t>(
    1, static_cast<size_t>(std::llround(0.100 * sample_rate)));
  std::vector<double> mean_squares;
  const auto add_block = [&weighted, &mean_squares](size_t start, size_t end) {
    double square_sum = 0.0;
    for (size_t index = start; index < end; ++index) {
      square_sum += weighted[index] * weighted[index];
    }
    const double mean_square = square_sum / std::max<size_t>(1, end - start);
    if (mean_square > 0.0 && std::isfinite(mean_square)) {
      mean_squares.push_back(mean_square);
    }
  };
  if (samples.size() < block_size) {
    add_block(0, samples.size());
  } else {
    for (size_t start = 0; start + block_size <= samples.size(); start += hop) {
      add_block(start, start + block_size);
    }
  }
  std::vector<double> absolute_gated;
  for (const double mean_square : mean_squares) {
    const double loudness = -0.691 + 10.0 * std::log10(mean_square);
    if (loudness > -70.0) absolute_gated.push_back(mean_square);
  }
  if (absolute_gated.empty()) return -70.0;
  const double mean_absolute = std::accumulate(
    absolute_gated.begin(), absolute_gated.end(), 0.0) / absolute_gated.size();
  const double relative_threshold =
    -0.691 + 10.0 * std::log10(mean_absolute) - 10.0;
  double gated_sum = 0.0;
  size_t gated_count = 0;
  for (const double mean_square : absolute_gated) {
    const double loudness = -0.691 + 10.0 * std::log10(mean_square);
    if (loudness > relative_threshold) {
      gated_sum += mean_square;
      ++gated_count;
    }
  }
  if (gated_count == 0) return -70.0;
  return std::max(-70.0, std::min(0.0, -0.691 + 10.0 * std::log10(gated_sum / gated_count)));
}

// Multi-tone C-F-G-C progression with a 120 BPM kick/hat rhythm, 1.5 s of
// leading silence and 1.5 s of trailing silence, quantized to int16.
std::vector<int16_t> MakeMusic(double sample_rate, double duration) {
  const size_t count = static_cast<size_t>(std::llround(sample_rate * duration));
  std::vector<int16_t> out(count);
  const double lead = 1.5;
  const double tail = 1.5;
  const double music_start = lead;
  const double music_end = duration - tail;
  uint32_t rng = 0x12345678u;
  static const double chords[4][4] = {
    {130.81, 261.63, 329.63, 392.00},  // C major
    {174.61, 349.23, 440.00, 523.25},  // F major
    {196.00, 392.00, 493.88, 587.33},  // G major
    {130.81, 261.63, 329.63, 392.00},  // C major
  };
  for (size_t i = 0; i < count; ++i) {
    const double t = static_cast<double>(i) / sample_rate;
    double x = 0.0;
    if (t >= music_start && t < music_end) {
      const double tm = t - music_start;
      const int section = static_cast<int>(tm / 6.0) % 4;
      for (int note = 1; note < 4; ++note) {
        x += 0.13 * std::sin(2.0 * kPi * chords[section][note] * t);
        x += 0.035 * std::sin(2.0 * kPi * 2.0 * chords[section][note] * t);
      }
      x += 0.18 * std::sin(2.0 * kPi * chords[section][0] * t);

      const double beat_pos = std::fmod(tm, 0.5);
      const int beat_index = static_cast<int>(std::floor(tm / 0.5));
      const double accent = (beat_index % 4 == 0) ? 1.0 : 0.55;
      const double kick = std::exp(-beat_pos * 28.0) *
        std::sin(2.0 * kPi * (55.0 + 40.0 * std::exp(-beat_pos * 40.0)) * beat_pos);
      x += 0.42 * accent * kick;

      rng = rng * 1664525u + 1013904223u;
      const double noise = static_cast<double>(static_cast<int>(rng >> 8)) / 8388608.0 - 1.0;
      const double hat_pos = std::fmod(tm + 0.25, 0.5);
      x += 0.07 * std::exp(-hat_pos * 120.0) * noise;

      const double fade_in = std::min(1.0, tm / 0.02);
      const double fade_out = std::min(1.0, (music_end - t) / 0.02);
      x *= std::max(0.0, std::min(fade_in, fade_out));
    }
    x = std::max(-0.98, std::min(0.98, x * 0.72));
    const long sample = std::lround(x * 32768.0);
    out[i] = static_cast<int16_t>(std::max(-32768L, std::min(32767L, sample)));
  }
  return out;
}

std::vector<float> ToFloat(const std::vector<int16_t>& samples) {
  std::vector<float> out(samples.size());
  for (size_t i = 0; i < samples.size(); ++i) {
    out[i] = static_cast<float>(samples[i]) / 32768.0f;
  }
  return out;
}

std::vector<float> Sine(double frequency, double sample_rate, double duration, double amplitude) {
  const size_t count = static_cast<size_t>(std::llround(sample_rate * duration));
  std::vector<float> samples(count);
  for (size_t i = 0; i < count; ++i) {
    samples[i] = static_cast<float>(
      amplitude * std::sin(2.0 * kPi * frequency * static_cast<double>(i) / sample_rate));
  }
  return samples;
}

void CheckStreamingLufsMatchesReference() {
  const double rates[] = {48000.0, 44100.0, 22050.0, 11025.0};
  for (const double sample_rate : rates) {
    const std::vector<float> active = Sine(997.0, sample_rate, 2.0, 0.5);
    const std::vector<float> bass = Sine(50.0, sample_rate, 2.0, 0.4);
    const size_t silence = static_cast<size_t>(std::llround(sample_rate * 1.0));
    std::vector<float> signal;
    signal.reserve(active.size() * 2 + bass.size() + silence);
    signal.insert(signal.end(), active.begin(), active.end());
    signal.insert(signal.end(), silence, 0.0f);
    signal.insert(signal.end(), bass.begin(), bass.end());
    signal.insert(signal.end(), active.begin(), active.end());
    const double duration = static_cast<double>(signal.size()) / sample_rate;
    const double reference = ReferenceLufs(signal, sample_rate);
    const double streaming = bitchord::smart::AnalyzeAudio(signal, sample_rate, duration).loudness_lufs;
    const double delta = std::abs(reference - streaming);
    std::printf(
      "lufs-streaming sr=%.0f reference=%.9f streaming=%.9f delta=%.9f\n",
      sample_rate, reference, streaming, delta);
    Check(delta <= 1e-6, "streaming LUFS matches whole-track weighted reference");

    // int16 path must agree too (quantization is far below 0.05 dB).
    std::vector<int16_t> pcm16(signal.size());
    for (size_t i = 0; i < signal.size(); ++i) {
      const long q = std::lround(std::max(-1.0f, std::min(1.0f, signal[i])) * 32768.0f);
      pcm16[i] = static_cast<int16_t>(std::max(-32768L, std::min(32767L, q)));
    }
    const double int16_lufs = bitchord::smart::AnalyzeAudioInt16(
      pcm16.data(), pcm16.size(), sample_rate, duration).loudness_lufs;
    const double int16_delta = std::abs(int16_lufs - streaming);
    std::printf(
      "lufs-int16 sr=%.0f streaming=%.9f int16=%.9f delta=%.9f\n",
      sample_rate, streaming, int16_lufs, int16_delta);
    Check(int16_delta <= 0.05, "int16 LUFS within 0.05 dB of float path");
  }
}

void CheckFloatAndInt16AgreeAt22k() {
  const double sample_rate = 22050.0;
  const double duration = 28.0;
  const std::vector<int16_t> pcm16 = MakeMusic(sample_rate, duration);
  const std::vector<float> pcm_f = ToFloat(pcm16);
  const auto float_result = bitchord::smart::AnalyzeAudio(pcm_f, sample_rate, duration);
  const auto int16_result = bitchord::smart::AnalyzeAudioInt16(
    pcm16.data(), pcm16.size(), sample_rate, duration);

  std::printf(
    "22k float: bpm=%.6f conf=%.4f key='%s' keyConf=%.4f lufs=%.4f audible=%.4f contentEnd=%.4f\n",
    float_result.bpm, float_result.beat_confidence, float_result.key.c_str(),
    float_result.key_confidence, float_result.loudness_lufs,
    float_result.audible_start_time, float_result.content_end_time);
  std::printf(
    "22k int16: bpm=%.6f conf=%.4f key='%s' keyConf=%.4f lufs=%.4f audible=%.4f contentEnd=%.4f\n",
    int16_result.bpm, int16_result.beat_confidence, int16_result.key.c_str(),
    int16_result.key_confidence, int16_result.loudness_lufs,
    int16_result.audible_start_time, int16_result.content_end_time);

  Check(float_result.bpm > 100.0 && float_result.bpm < 140.0,
        "22.05 kHz tempo is detected near 120 BPM");
  Check(std::abs(float_result.bpm - int16_result.bpm) <= 0.1,
        "int16 BPM matches float BPM at 22.05 kHz");
  Check(!float_result.key.empty() && float_result.key == int16_result.key,
        "int16 key matches float key at 22.05 kHz");
  Check(std::abs(float_result.loudness_lufs - int16_result.loudness_lufs) <= 0.05,
        "int16 LUFS within 0.05 dB of float at 22.05 kHz");
  Check(std::abs(float_result.audible_start_time - int16_result.audible_start_time) <= 0.25,
        "int16 audibleStart matches float at 22.05 kHz");
  Check(std::abs(float_result.content_end_time - int16_result.content_end_time) <= 0.5,
        "int16 contentEnd matches float at 22.05 kHz");
  Check(float_result.downbeats.size() == int16_result.downbeats.size(),
        "int16 downbeat count matches float");
  if (float_result.downbeats.size() == int16_result.downbeats.size()) {
    double max_downbeat_delta = 0.0;
    for (size_t i = 0; i < float_result.downbeats.size(); ++i) {
      max_downbeat_delta = std::max(
        max_downbeat_delta,
        std::abs(float_result.downbeats[i] - int16_result.downbeats[i]));
    }
    Check(max_downbeat_delta <= 0.02, "int16 downbeats match float within 20 ms");
  }

  Check(float_result.energy_curve.size() == int16_result.energy_curve.size() &&
        !float_result.energy_curve.empty(),
        "energyCurve size matches");
  double max_energy_delta = 0.0;
  for (size_t i = 0; i < std::min(
         float_result.energy_curve.size(), int16_result.energy_curve.size()); ++i) {
    max_energy_delta = std::max(
      max_energy_delta,
      std::abs(float_result.energy_curve[i].time - int16_result.energy_curve[i].time));
    max_energy_delta = std::max(
      max_energy_delta,
      std::abs(float_result.energy_curve[i].energy - int16_result.energy_curve[i].energy));
  }
  Check(max_energy_delta <= 0.02, "energyCurve matches within 0.02");
  Check(float_result.vocal_activity_mask.size() == int16_result.vocal_activity_mask.size() &&
        !float_result.vocal_activity_mask.empty(),
        "vocalActivityMask size matches");
  double max_vocal_delta = 0.0;
  for (size_t i = 0; i < std::min(
         float_result.vocal_activity_mask.size(), int16_result.vocal_activity_mask.size()); ++i) {
    max_vocal_delta = std::max(
      max_vocal_delta,
      std::abs(float_result.vocal_activity_mask[i] - int16_result.vocal_activity_mask[i]));
  }
  Check(max_vocal_delta <= 0.05, "vocalActivityMask matches within 0.05");

  // Also sanity-check 11.025 kHz still works through the streaming int16 path.
  const double rate11k = 11025.0;
  const std::vector<int16_t> pcm11 = MakeMusic(rate11k, duration);
  const std::vector<float> pcm11_f = ToFloat(pcm11);
  const auto float11 = bitchord::smart::AnalyzeAudio(pcm11_f, rate11k, duration);
  const auto int16_11 = bitchord::smart::AnalyzeAudioInt16(
    pcm11.data(), pcm11.size(), rate11k, duration);
  std::printf(
    "11k float: bpm=%.6f key='%s' lufs=%.4f | int16: bpm=%.6f key='%s' lufs=%.4f\n",
    float11.bpm, float11.key.c_str(), float11.loudness_lufs,
    int16_11.bpm, int16_11.key.c_str(), int16_11.loudness_lufs);
  Check(std::abs(float11.bpm - int16_11.bpm) <= 0.1,
        "int16 BPM matches float BPM at 11.025 kHz");
  Check(float11.key == int16_11.key, "int16 key matches float key at 11.025 kHz");
  Check(std::abs(float11.loudness_lufs - int16_11.loudness_lufs) <= 0.05,
        "int16 LUFS within 0.05 dB of float at 11.025 kHz");

  // Edge cases: null/empty input must return the default result, not crash.
  const auto empty = bitchord::smart::AnalyzeAudioInt16(nullptr, 0, 22050.0, 0.0);
  Check(empty.bpm == 0.0 && empty.loudness_lufs == -70.0,
        "null/empty int16 input returns default result");
  const auto bad_rate = bitchord::smart::AnalyzeAudioInt16(pcm16.data(), pcm16.size(), 0.0, duration);
  Check(bad_rate.bpm == 0.0, "invalid sample rate returns default result");
}

}  // namespace

int main() {
  CheckStreamingLufsMatchesReference();
  CheckFloatAndInt16AgreeAt22k();
  if (failures != 0) {
    std::printf("%d check(s) failed\n", failures);
    return 1;
  }
  std::printf("all streaming 22.05 kHz analysis checks passed\n");
  return 0;
}
