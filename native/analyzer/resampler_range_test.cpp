// ResampleRange against the resampler it came from, bit for bit, at every kind of rate a tape can have.
// Prints one receipt per rate and fails when a rate compared nothing.
// Build: g++ -std=c++17 -O2 -fno-fast-math -ffp-contract=off -I native/analyzer
//        native/analyzer/resampler_range_test.cpp native/analyzer/resampler.cpp
#include "resampler.h"
#include "resampler_reference.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <random>

using bitchord::smart::Resample;
using bitchord::smart::ResampleRange;

namespace {
using Pcm = std::vector<float>;
bool same(const float* a, const float* b, size_t n) { return n == 0 || !std::memcmp(a, b, n * sizeof(float)); }

// One channel through TapePcmWriter's windows (TapeStore.kt). `old`: each window whole, then the new part of it.
Pcm windowed(const Pcm& in, int rate, bool old) {
  constexpr size_t kStep = 24000;
  Pcm window, out;
  size_t prefix = 0, pos = 0;
  const auto write = [&](size_t until) {
    if (old) {
      const Pcm all = resampler_reference::Resample(window, rate, 48000);
      until = std::min(until, all.size());
      if (until > prefix) out.insert(out.end(), all.begin() + long(prefix), all.begin() + long(until));
      prefix = std::max(prefix, until);
      return;
    }
    while (prefix < until) {
      const Pcm part = ResampleRange(window.data(), window.size(), rate, 48000, prefix, prefix + kStep);
      if (part.empty()) return;
      out.insert(out.end(), part.begin(), part.end());
      prefix += part.size();
    }
  };
  while (pos < in.size()) {
    const size_t n = std::min({in.size() - pos, size_t(3 * rate) - window.size(), size_t(4096)});
    window.insert(window.end(), in.begin() + long(pos), in.begin() + long(pos + n));
    pos += n;
    const int size = int(window.size()), guard = std::max(64, rate / 100);
    const size_t end = size_t(int64_t(std::max(0, size - guard)) * 2 / rate) * kStep;
    if (end > prefix) write(end);
    if (size == 3 * rate) {
      window.erase(window.begin(), window.begin() + 2 * rate);
      prefix -= 96000;
    }
  }
  if (!window.empty()) write(SIZE_MAX);
  return out;
}
}  // namespace

int main() {
  std::mt19937 rng(48000);
  std::uniform_real_distribution<float> noise(-0.5f, 0.5f);
  int failures = 0;
  for (int rate : {8000, 11025, 16000, 22050, 24000, 32000, 44100, 47999, 48000, 88200, 96000, 176400, 192000}) {
    long whole = 0, ranges = 0, samples = 0, bad = 0;
    for (int to : {48000, 22050}) {
      for (int length : {1, 100, rate / 3 + 7, int(rate * 1.7)}) {
        Pcm in(static_cast<size_t>(length));
        for (auto& x : in) x = noise(rng);
        const Pcm want = resampler_reference::Resample(in, rate, to), got = Resample(in, rate, to);
        ++whole;
        bad += want.size() != got.size() || !same(want.data(), got.data(), want.size());
        for (int k = 0; k < 6; ++k) {
          const size_t from = rng() % (want.size() + 3), end = from + rng() % 30000;
          const Pcm part = ResampleRange(in.data(), in.size(), rate, to, from, end);
          const size_t n = std::min(end, want.size()) > from ? std::min(end, want.size()) - from : 0;
          bad += part.size() != n || !same(part.data(), want.data() + from, n);
          ++ranges;
          samples += long(n);
        }
      }
    }
    // As the tape writer uses it, across window moves. 48 kHz is copied, not resampled.
    long tape = 0, seams = 0;
    float largest = 0.f;
    if (rate != 48000) {
      Pcm in(static_cast<size_t>(5 * rate + 113));
      for (auto& x : in) x = noise(rng);
      const Pcm want = windowed(in, rate, true), got = windowed(in, rate, false);
      bad += want.size() != got.size() || !same(want.data(), got.data(), want.size());
      tape = long(want.size());
      // For the record, not a check: what cutting the song into windows itself changes, before and after alike.
      // The general kernel (47999) takes a sample's position from its index in the window, so its rounding moves.
      const Pcm uncut = resampler_reference::Resample(in, rate, 48000);
      if (uncut.size() != want.size()) std::printf("  (uncut song: %zu samples, in windows %zu)\n", uncut.size(), want.size());
      for (size_t i = 0; i < std::min(uncut.size(), want.size()); ++i)
        if (std::memcmp(&uncut[i], &want[i], 4)) {
          std::printf(seams++ ? " %zu" : "  outputs that differ from the uncut song: %zu", i);
          largest = std::max(largest, std::abs(uncut[i] - want[i]));
        }
    }
    if (seams) std::printf("\n");
    const bool ok = bad == 0 && whole > 0 && ranges > 0 && samples > 0 && (rate == 48000 || tape > 5 * 48000 - 2);
    failures += !ok;
    std::printf("RESAMPLE %d Hz %s: whole=%ld ranges=%ld samples=%ld tape=%ld mismatches=%ld | windows vs uncut song: %ld differ, largest %.3g\n",
                rate, ok ? "PASS" : "FAIL", whole, ranges, samples, tape, bad, seams, double(largest));
  }
  std::printf("%s resampler range (%d rates failed)\n", failures ? "FAIL" : "PASS", failures);
  return failures ? 1 : 0;
}
