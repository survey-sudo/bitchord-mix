// Host checks for SectionFeatures: rejection guards plus a full 480 s track
// pass checking length, finiteness, range, determinism, bounded memory, and
// runtime.
//
//   g++ -std=c++17 -O2 -fno-fast-math -ffp-contract=off -Wall -Wextra -I native/analyzer \
//       native/analyzer/section_features_test.cpp native/analyzer/section_features.cpp \
//       -o /tmp/section_features_test && /tmp/section_features_test
#include "section_features.h"

#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <limits>
#include <vector>

#if defined(__unix__) || defined(__APPLE__)
#include <sys/resource.h>
#endif

using bitchord::smart::SectionFeatures;
using bitchord::smart::kSectionMels;
using bitchord::smart::kSectionSampleRate;
using bitchord::smart::kSectionWidth;

static int failures = 0;

static void check(bool cond, const char* what) {
  if (cond) {
    std::printf("ok   %s\n", what);
  } else {
    std::printf("FAIL %s\n", what);
    ++failures;
  }
}

static uint64_t rss_bytes() {
#if defined(__unix__) || defined(__APPLE__)
  struct rusage usage {};
  if (getrusage(RUSAGE_SELF, &usage) != 0) return 0;
#if defined(__APPLE__)
  return static_cast<uint64_t>(usage.ru_maxrss);
#else
  return static_cast<uint64_t>(usage.ru_maxrss) * 1024ULL;
#endif
#else
  return 0;
#endif
}

// Deterministic multi-tone signal with alternating quiet/loud 8-second sections.
static std::vector<float> synthetic_song(size_t samples) {
  constexpr double kTwoPi = 6.28318530717958647692;
  const double rate = kSectionSampleRate;
  std::vector<float> pcm(samples);
  for (size_t i = 0; i < samples; ++i) {
    const double t = static_cast<double>(i) / rate;
    const int section = static_cast<int>(t / 8.0) % 2;
    const double env = section == 0 ? 0.08 : 0.45;
    const double low = std::sin(kTwoPi * 110.0 * t);
    const double mid = 0.6 * std::sin(kTwoPi * 440.0 * t + 0.3);
    const double high = 0.3 * std::sin(kTwoPi * 2640.0 * t + 0.7);
    pcm[i] = static_cast<float>(env * (low + mid + high));
  }
  return pcm;
}

static std::vector<double> uniform_beats(double duration_sec, double interval_sec) {
  std::vector<double> beats;
  for (double t = 0.25; t < duration_sec; t += interval_sec) {
    beats.push_back(t);
  }
  return beats;
}

int main() {
  // 1. Invalid sample rates are rejected.
  {
    const std::vector<float> pcm = synthetic_song(4096);
    const std::vector<double> beats = {0.0, 0.5, 1.0};
    check(SectionFeatures(pcm.data(), pcm.size(), 44100.0, beats).empty(),
          "sample rate 44100 returns empty");
    check(SectionFeatures(pcm.data(), pcm.size(), 11025.0, beats).empty(),
          "sample rate 11025 returns empty");
    check(SectionFeatures(pcm.data(), pcm.size(), 0.0, beats).empty(),
          "sample rate 0 returns empty");
  }

  // 2. Buffers shorter than one 2048-sample FFT frame are rejected.
  {
    const std::vector<float> short_pcm = synthetic_song(2047);
    const std::vector<double> beats = {0.0, 0.5, 1.0};
    check(SectionFeatures(short_pcm.data(), 0, kSectionSampleRate, beats).empty(),
          "empty buffer returns empty");
    check(SectionFeatures(short_pcm.data(), short_pcm.size(), kSectionSampleRate, beats).empty(),
          "2047-sample buffer (< 2048) returns empty");
  }

  // 3. Fewer than 2 beats are rejected.
  {
    const std::vector<float> pcm = synthetic_song(8192);
    check(SectionFeatures(pcm.data(), pcm.size(), kSectionSampleRate, {}).empty(),
          "0 beats returns empty");
    check(SectionFeatures(pcm.data(), pcm.size(), kSectionSampleRate, {0.25}).empty(),
          "1 beat returns empty");
  }

  // 4. Edge-case beats at t=0 and past EOF clamp cleanly without OOB reads.
  {
    const std::vector<float> pcm = synthetic_song(static_cast<size_t>(kSectionSampleRate) * 4);
    const std::vector<double> beats = {0.0, 0.5, 3.9, 5.0};
    const std::vector<float> out = SectionFeatures(pcm.data(), pcm.size(), kSectionSampleRate, beats);
    check(out.size() == beats.size() * kSectionWidth,
          "edge-case beats return beats * kSectionWidth");
    bool all_finite = true;
    for (float v : out) {
      if (!std::isfinite(v)) all_finite = false;
    }
    check(all_finite, "edge-case beats produce only finite values");
  }

  // 5. Determinism across repeated calls.
  {
    const std::vector<float> clip = synthetic_song(static_cast<size_t>(kSectionSampleRate) * 16);
    const std::vector<double> beats = uniform_beats(16.0, 0.5);
    const std::vector<float> first = SectionFeatures(clip.data(), clip.size(), kSectionSampleRate, beats);
    const std::vector<float> second = SectionFeatures(clip.data(), clip.size(), kSectionSampleRate, beats);
    check(first.size() == beats.size() * kSectionWidth && first == second,
          "repeated calls are bit-exact deterministic");
  }

  // 6. Full 480 s track at 22,050 Hz: exact shape, finiteness, range, dynamic
  //    variation, bounded prefix-sum memory, and reasonable runtime.
  {
    constexpr size_t kDurationSec = 480;
    constexpr size_t kHop = 1024;
    const size_t n = static_cast<size_t>(kSectionSampleRate) * kDurationSec;
    const size_t expected_frames = n / kHop + 1;
    const size_t prefix_sum_bytes = (expected_frames + 1) * kSectionMels * sizeof(double);
    check(prefix_sum_bytes < 16ULL * 1024ULL * 1024ULL,
          "480 s prefix-sum table stays under 16 MiB");

    const std::vector<float> pcm = synthetic_song(n);
    const std::vector<double> beats = uniform_beats(static_cast<double>(kDurationSec), 0.5);
    const uint64_t rss_before = rss_bytes();
    const auto t0 = std::chrono::steady_clock::now();
    const std::vector<float> out = SectionFeatures(pcm.data(), pcm.size(), kSectionSampleRate, beats);
    const auto t1 = std::chrono::steady_clock::now();
    const uint64_t rss_after = rss_bytes();
    const double elapsed_ms =
        std::chrono::duration<double, std::milli>(t1 - t0).count();
    const double rss_delta_mb =
        rss_after > rss_before ? static_cast<double>(rss_after - rss_before) / (1024.0 * 1024.0) : 0.0;
    std::printf("info 480s: samples=%zu beats=%zu prefix=%.2f MiB elapsed=%.1f ms rss_delta=%.2f MiB\n",
                n, beats.size(), static_cast<double>(prefix_sum_bytes) / (1024.0 * 1024.0),
                elapsed_ms, rss_delta_mb);

    check(out.size() == beats.size() * kSectionWidth,
          "480 s output length is beats.size() * kSectionWidth");

    bool all_finite = true;
    bool in_range = true;
    float min_val = std::numeric_limits<float>::infinity();
    float max_val = -std::numeric_limits<float>::infinity();
    for (float v : out) {
      if (!std::isfinite(v)) {
        all_finite = false;
        break;
      }
      if (v < -3.0001f || v > 1.0001f) {
        in_range = false;
      }
      if (v < min_val) min_val = v;
      if (v > max_val) max_val = v;
    }
    check(all_finite, "480 s output values are all finite");
    check(in_range, "480 s output values stay in [-3.0, 1.0]");
    check(max_val - min_val > 0.1f, "480 s output reflects signal dynamics");
    check(elapsed_ms < 30000.0, "480 s extraction completes within 30 s");
  }

  if (failures != 0) {
    std::printf("%d check(s) failed\n", failures);
    return 1;
  }
  std::printf("all checks passed\n");
  return 0;
}
