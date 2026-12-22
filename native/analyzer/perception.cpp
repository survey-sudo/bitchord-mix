#include "perception.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <exception>
#include <functional>
#include <limits>
#include <thread>
#include <utility>

#include "analysis_fft.h"
#include "k_weighting.h"

#if defined(__ARM_NEON__) || defined(__ARM_NEON)
#include <arm_neon.h>
#elif defined(__SSE__)
#include <emmintrin.h>
#endif

namespace bitchord::smart {
namespace {

constexpr int kBandSize = 2048;
constexpr int kBandHop = kBandSize / 2;
constexpr int kChromaSize = 4096;
constexpr int kPitchClasses = 12;
constexpr double kSubBassHz = 120.0;
constexpr double kKickHz = 150.0;
constexpr int64_t kSnapMs = 25;
constexpr double kEvidenceFloor = 1e-8;

double LowPass(double cutoff, int rate) { return 1.0 - std::exp(-2.0 * dsp::kPi * cutoff / rate); }
float RmsDb(double rms) { return static_cast<float>(20.0 * std::log10(rms + 1e-9)); }
int64_t Round(double x) { return static_cast<int64_t>(std::floor(x + 0.5)); }

double Power(const float* packed, int k) {
  const double re = packed[2 * k], im = packed[2 * k + 1];
  return re * re + im * im;
}

#if defined(__ARM_NEON__) || defined(__ARM_NEON)
using PercVec = float32x4_t;
inline PercVec PercMin(PercVec a, PercVec b) { return vminq_f32(a, b); }
inline PercVec PercMax(PercVec a, PercVec b) { return vmaxq_f32(a, b); }
inline PercVec PercLoad(const float* p) { return vld1q_f32(p); }
inline void PercStore(float* p, PercVec v) { vst1q_f32(p, v); }
#define PERCUSSIVE_VEC 1
#elif defined(__SSE__)
using PercVec = __m128;
inline PercVec PercMin(PercVec a, PercVec b) { return _mm_min_ps(a, b); }
inline PercVec PercMax(PercVec a, PercVec b) { return _mm_max_ps(a, b); }
inline PercVec PercLoad(const float* p) { return _mm_loadu_ps(p); }
inline void PercStore(float* p, PercVec v) { _mm_storeu_ps(p, v); }
#define PERCUSSIVE_VEC 1
#endif
inline float PercMin(float a, float b) { return a < b ? a : b; }
inline float PercMax(float a, float b) { return a < b ? b : a; }

// Sorting network for nine inputs: Batcher odd-even mergesort on the first
// eight (19 comparators) plus an insertion pass for the ninth (8), so s4 is
// the median. Branchless min/max per comparator; the same list serves the
// scalar tail and the four-frames-per-vector steps.
template <typename T>
inline void MedianOfNineSort(T& s0, T& s1, T& s2, T& s3, T& s4, T& s5, T& s6, T& s7, T& s8) {
  const auto ce = [](T& a, T& b) {
    const T lo = PercMin(a, b);
    const T hi = PercMax(a, b);
    a = lo;
    b = hi;
  };
  ce(s0, s1); ce(s2, s3); ce(s0, s2); ce(s1, s3); ce(s1, s2);
  ce(s4, s5); ce(s6, s7); ce(s4, s6); ce(s5, s7); ce(s5, s6);
  ce(s0, s4); ce(s2, s6); ce(s2, s4); ce(s1, s5); ce(s3, s7); ce(s3, s5);
  ce(s1, s2); ce(s3, s4); ce(s5, s6);
  ce(s7, s8); ce(s6, s7); ce(s5, s6); ce(s4, s5); ce(s3, s4); ce(s2, s3); ce(s1, s2); ce(s0, s1);
}

// CraftFeatureExtractor.percussiveShare over the frame-major ms matrix
// ([frame][band]): per band, the median of the edge-replicated 9-frame
// window along time, hit/all accumulated in band-major double order exactly
// as the Kotlin fallback, so the returned share is bit-identical to it.
float PercussiveShare(const float* ms, int bands, size_t count) {
  if (count == 0 || bands <= 0) return 0.0f;
  double hit = 0.0, all = 0.0;
  std::vector<float> col(count + 8);
  for (int b = 0; b < bands; ++b) {
    col[0] = col[1] = col[2] = col[3] = ms[b];
    for (size_t f = 0; f < count; ++f) col[f + 4] = ms[f * static_cast<size_t>(bands) + b];
    const float edge = col[count + 3];
    col[count + 4] = col[count + 5] = col[count + 6] = col[count + 7] = edge;
    const auto accumulate = [&](size_t f, float median) {
      const float v = col[f + 4];
      const float d = v - median;
      hit += d > 0.0f ? d : 0.0f;
      all += v;
    };
    size_t f = 0;
#if defined(PERCUSSIVE_VEC)
    for (; f + 7 < count; f += 8) {
      PercVec a0 = PercLoad(&col[f]), a1 = PercLoad(&col[f + 1]), a2 = PercLoad(&col[f + 2]),
              a3 = PercLoad(&col[f + 3]), a4 = PercLoad(&col[f + 4]), a5 = PercLoad(&col[f + 5]),
              a6 = PercLoad(&col[f + 6]), a7 = PercLoad(&col[f + 7]), a8 = PercLoad(&col[f + 8]);
      PercVec b0 = PercLoad(&col[f + 4]), b1 = PercLoad(&col[f + 5]), b2 = PercLoad(&col[f + 6]),
              b3 = PercLoad(&col[f + 7]), b4 = PercLoad(&col[f + 8]), b5 = PercLoad(&col[f + 9]),
              b6 = PercLoad(&col[f + 10]), b7 = PercLoad(&col[f + 11]), b8 = PercLoad(&col[f + 12]);
      MedianOfNineSort(a0, a1, a2, a3, a4, a5, a6, a7, a8);
      MedianOfNineSort(b0, b1, b2, b3, b4, b5, b6, b7, b8);
      float med[8];
      PercStore(med, a4);
      PercStore(med + 4, b4);
      for (int l = 0; l < 8; ++l) accumulate(f + static_cast<size_t>(l), med[l]);
    }
    for (; f + 3 < count; f += 4) {
      PercVec s0 = PercLoad(&col[f]), s1 = PercLoad(&col[f + 1]), s2 = PercLoad(&col[f + 2]),
              s3 = PercLoad(&col[f + 3]), s4 = PercLoad(&col[f + 4]), s5 = PercLoad(&col[f + 5]),
              s6 = PercLoad(&col[f + 6]), s7 = PercLoad(&col[f + 7]), s8 = PercLoad(&col[f + 8]);
      MedianOfNineSort(s0, s1, s2, s3, s4, s5, s6, s7, s8);
      float med[4];
      PercStore(med, s4);
      for (int l = 0; l < 4; ++l) accumulate(f + static_cast<size_t>(l), med[l]);
    }
#endif
    for (; f < count; ++f) {
      float s0 = col[f], s1 = col[f + 1], s2 = col[f + 2], s3 = col[f + 3], s4 = col[f + 4],
            s5 = col[f + 5], s6 = col[f + 6], s7 = col[f + 7], s8 = col[f + 8];
      MedianOfNineSort(s0, s1, s2, s3, s4, s5, s6, s7, s8);
      accumulate(f, s4);
    }
  }
  if (all <= 0.0) return 0.0f;
  const float share = static_cast<float>(hit / all);
  return share < 0.0f ? 0.0f : (share > 1.0f ? 1.0f : share);
}

size_t SampleAt(int64_t ms, size_t samples, int rate) {
  if (ms <= 0) return 0;
  if (uint64_t(ms) > uint64_t(samples) * 1000 / rate) return samples;
  return std::min(samples, static_cast<size_t>(uint64_t(ms) * rate / 1000));
}

std::vector<std::pair<size_t, size_t>> BeatWindows(
    const std::vector<int64_t>& beats, size_t samples, int rate, bool contiguous_grid) {
  std::vector<std::pair<size_t, size_t>> windows;
  if (beats.empty()) return windows;
  windows.reserve(beats.size());
  int64_t final_span = 500;
  if (beats.size() > 1) {
    std::vector<int64_t> gaps;
    for (size_t i = 1; i < beats.size(); ++i) {
      gaps.push_back(std::max<int64_t>(0, beats[i]) - std::max<int64_t>(0, beats[i - 1]));
    }
    auto median = gaps.begin() + (gaps.size() - 1) / 2;
    std::nth_element(gaps.begin(), median, gaps.end());
    final_span = std::max<int64_t>(250, *median);
  }
  for (size_t i = 0; i < beats.size(); ++i) {
    const auto beat = std::max<int64_t>(0, beats[i]);
    const auto nominal_end = beat + std::min(final_span, std::numeric_limits<int64_t>::max() - beat);
    const auto next_beat = i + 1 < beats.size() ? std::max(beat, beats[i + 1]) : nominal_end;
    // The gap between measured head/tail windows is not one very long beat.
    const auto next = contiguous_grid || (next_beat - beat) / 2 <= final_span ? next_beat : nominal_end;
    const auto from = SampleAt(beat, samples, rate);
    windows.emplace_back(from, std::max(from, SampleAt(next, samples, rate)));
  }
  return windows;
}

std::vector<float> SubBass(const float* pcm, size_t samples, int rate, const std::vector<int64_t>& beats,
                           bool contiguous_grid) {
  if (beats.empty()) return {};
  const auto frames = ComputeFrameBandDb(pcm, samples, rate, kBandSize, kBandHop, {20.0, kSubBassHz});
  const double alpha = LowPass(kSubBassHz, rate);
  std::vector<float> out;
  out.reserve(beats.size());
  for (const auto& [from, until] : BeatWindows(beats, samples, rate, contiguous_grid)) {
    if (until <= from) {
      out.push_back(-120.0f);
      continue;
    }
    // Match PerBeatFeatures: centres in [from, until), energy-mean in linear space.
    const auto centre = static_cast<int64_t>(from) - kBandSize / 2;
    const auto first = centre > 0 ? (centre + kBandHop - 1) / kBandHop : 0;
    const auto last_centre = static_cast<int64_t>(until) - kBandSize / 2 - 1;
    if (!frames.empty() && last_centre >= 0 && last_centre / kBandHop >= first) {
      const auto a = std::min(static_cast<size_t>(first), frames.size() - 1);
      const auto b = std::min(static_cast<size_t>(last_centre / kBandHop), frames.size() - 1);
      double energy = 0.0;
      for (size_t i = a; i <= b; ++i) energy += std::pow(10.0, frames[i] / 10.0);
      out.push_back(static_cast<float>(10.0 * std::log10(energy / (b - a + 1))));
    } else {
      double y = 0.0, sum = 0.0;
      for (size_t i = from; i < until; ++i) {
        y += alpha * (pcm[i] - y);
        sum += y * y;
      }
      out.push_back(RmsDb(std::sqrt(sum / (until - from))));
    }
  }
  return out;
}

// One continuous low-pass; RMS per rounded 1 ms bucket, then positive rise.
std::vector<float> KickOnsets(const float* pcm, size_t size, int rate) {
  const double samples_per_ms = rate / 1000.0;
  const auto count = static_cast<size_t>(size / samples_per_ms);
  if (count < 2) return {};
  const double alpha = LowPass(kKickHz, rate);
  std::vector<float> onset(count);
  double y = 0.0;
  float previous = 0.0f;
  size_t pos = 0;
  for (size_t ms = 0; ms < count; ++ms) {
    const size_t end = std::min(size, static_cast<size_t>(Round((ms + 1) * samples_per_ms)));
    const size_t n = end - pos;
    double sum = 0.0;
    for (; pos < end; ++pos) {
      y += alpha * (pcm[pos] - y);
      sum += y * y;
    }
    const float rms = n > 0 ? static_cast<float>(std::sqrt(sum / n)) : 0.0f;
    if (ms > 0) onset[ms] = std::max(0.0f, rms - previous);
    previous = rms;
  }
  return onset;
}

double OnsetAt(const std::vector<float>& onset, int64_t at) {
  return at >= 0 && static_cast<uint64_t>(at) < onset.size() ? onset[at] : 0.0;
}

int64_t Snap(int64_t beat, const std::vector<float>& onset, int64_t radius) {
  if (beat < 0 || onset.empty() || static_cast<uint64_t>(beat) > onset.size() + radius) return beat;
  int64_t chosen = beat;
  double best = 0.0;
  for (int64_t ms = std::max(int64_t(0), beat - radius); ms <= beat + radius; ++ms) {
    const double score = OnsetAt(onset, ms);
    if (score > best || (score == best && std::abs(ms - beat) < std::abs(chosen - beat))) {
      best = score;
      chosen = ms;
    }
  }
  return best > kEvidenceFloor ? chosen : beat;
}

double MedianInterval(const int64_t* beats, size_t count) {
  std::vector<double> gaps;
  for (size_t i = 1; i < count; ++i) if (beats[i] - beats[i - 1] > 1) gaps.push_back(beats[i] - beats[i - 1]);
  if (gaps.empty()) return 500.0;
  auto median = gaps.begin() + gaps.size() / 2;
  std::nth_element(gaps.begin(), median, gaps.end());
  return *median;
}

int64_t SearchInterval(int64_t anchor, double seed, const int64_t* original, size_t count,
                       const std::vector<float>& onset) {
  int64_t chosen = Round(seed);
  double best = 0.0;
  for (int64_t interval = Round(seed * 0.96); interval <= Round(seed * 1.04); ++interval) {
    double score = 0.0;
    int observations = 0;
    for (size_t i = 0; i < count; ++i) {
      const auto at = anchor + static_cast<int64_t>(i) * interval;
      if (std::abs(at - original[i]) > kSnapMs) continue;
      const double evidence = OnsetAt(onset, at);
      score += evidence;
      if (evidence > kEvidenceFloor) ++observations;
    }
    if (observations >= 2 && (score > best + kEvidenceFloor ||
        (std::abs(score - best) <= kEvidenceFloor && std::abs(interval - seed) < std::abs(chosen - seed)))) {
      chosen = interval;
      best = score;
    }
  }
  return chosen;
}

size_t NearestBeat(const std::vector<int64_t>& beats, int64_t downbeat) {
  auto at = std::lower_bound(beats.begin(), beats.end(), downbeat);
  if (at != beats.begin() && (at == beats.end() || downbeat - at[-1] <= *at - downbeat)) --at;
  return at - beats.begin();
}

// Port of BeatGridSnap.snapBeatsWithCombFit. Nothing in the FFTs changes
// meter/tempo policy: this step just relocates the existing beat indices.
void SnapGrid(const float* pcm, size_t samples, int rate, const std::vector<int64_t>& beats,
              const std::vector<int64_t>& downbeats, int meter, bool contiguous, Perception& out) {
  out.beats_ms = beats;
  out.downbeats_ms = downbeats;
  if (beats.empty()) return;
  auto onset = beats.size() > 1 ? KickOnsets(pcm, samples, rate) : std::vector<float>{};
  if (std::none_of(onset.begin(), onset.end(), [](float v) { return v > kEvidenceFloor; })) onset.clear();
  meter = std::clamp(meter, 2, 12);
  if (!onset.empty()) {
    const double nominal = std::clamp(MedianInterval(beats.data(), beats.size()), 80.0, 1500.0);
    for (size_t bar = 0; bar < beats.size();) {
      size_t count = std::min(static_cast<size_t>(meter), beats.size() - bar);
      // Head and tail model windows are separate observations. Don't fit a
      // bar through the unmeasured interval or project meter across that gap.
      if (!contiguous) {
        for (size_t i = 1; i < count; ++i) {
          if (beats[bar + i] - beats[bar + i - 1] > 2 * nominal) { count = i; break; }
        }
      }
      const auto anchor = Snap(beats[bar], onset, kSnapMs);
      out.beats_ms[bar] = anchor;
      if (count > 1) {
        const double raw_seed = MedianInterval(beats.data() + bar, count);
        const double seed = raw_seed >= 80.0 && raw_seed <= 1500.0 ? raw_seed : nominal;
        const auto interval = SearchInterval(anchor, seed, beats.data() + bar, count, onset);
        for (size_t i = 0; i < count; ++i) {
          const auto original = beats[bar + i];
          const auto candidate = Snap(anchor + static_cast<int64_t>(i) * interval, onset, 8);
          out.beats_ms[bar + i] = std::abs(candidate - original) <= kSnapMs && OnsetAt(onset, candidate) > kEvidenceFloor
                                 ? candidate : Snap(original, onset, kSnapMs);
        }
      }
      bar += count;
    }
    auto& snapped = out.beats_ms;
    for (size_t i = 1; i < snapped.size(); ++i) if (snapped[i] - snapped[i - 1] < 60) snapped[i] = beats[i];
    // A very tight/non-musical candidate grid can still collide after reversion.
    if (std::adjacent_find(snapped.begin(), snapped.end(), std::greater_equal<int64_t>()) != snapped.end()) snapped = beats;
  }

  if (!contiguous) {
    for (auto& down : out.downbeats_ms) {
      const size_t index = NearestBeat(beats, down);
      if (std::abs(beats[index] - down) <= kSnapMs) down = out.beats_ms[index];
    }
    std::sort(out.downbeats_ms.begin(), out.downbeats_ms.end());
    out.downbeats_ms.erase(std::unique(out.downbeats_ms.begin(), out.downbeats_ms.end()), out.downbeats_ms.end());
    return;
  }

  std::array<int, 12> votes{};
  for (int64_t down : downbeats) {
    const size_t index = NearestBeat(beats, down);
    if (std::abs(beats[index] - down) <= kSnapMs) ++votes[index % meter];
  }
  const auto winner = std::max_element(votes.begin(), votes.begin() + meter);
  size_t phase = winner - votes.begin();
  if (*winner == 0) {
    if (onset.empty()) return;
    double best = -1.0;
    for (int i = 0; i < meter; ++i) {
      double sum = 0.0;
      int count = 0;
      for (size_t b = i; b < beats.size(); b += meter) { sum += OnsetAt(onset, out.beats_ms[b]); ++count; }
      const double score = sum / std::max(1, count);
      if (score > best) { best = score; phase = i; }
    }
  }
  out.downbeats_ms.clear();
  for (size_t b = phase; b < beats.size(); b += meter) out.downbeats_ms.push_back(out.beats_ms[b]);
}

// K-weight once, then build 3 s windows from 1 s energy blocks. The source
// may end between blocks; like Kotlin, only a short (<3 s) track uses that tail.
std::vector<float> ShortTermLufs(const float* pcm, size_t samples, int rate) {
  auto shelf = dsp::MakeKWeightingPreFilter(rate);
  auto high_pass = dsp::MakeKWeightingRlbFilter(rate);
  const auto block = static_cast<size_t>(rate);
  const auto energy = [&](size_t a, size_t b) {
    double sum = 0.0;
    for (size_t i = a; i < b; ++i) {
      const float weighted = static_cast<float>(high_pass.Process(shelf.Process(pcm[i])));
      sum += static_cast<double>(weighted) * weighted;
    }
    return sum;
  };
  const auto lufs = [](double mean) {
    return !std::isfinite(mean) || mean <= 1e-12 ? -70.0f : static_cast<float>(-0.691 + 10.0 * std::log10(mean));
  };
  if (samples < 3 * block) return {lufs(energy(0, samples) / samples)};
  std::vector<float> out;
  out.reserve(samples / block - 2);
  double a = energy(0, block), b = energy(block, 2 * block);
  for (size_t i = 2 * block; i + block <= samples; i += block) {
    const double c = energy(i, i + block);
    out.push_back(lufs((a + b + c) / (3 * block)));
    a = b;
    b = c;
  }
  return out;
}

float P90(std::vector<float> curve) {
  if (curve.empty()) return -70.0f;
  std::sort(curve.begin(), curve.end());
  const double rank = (curve.size() - 1) * 0.9;
  const auto lo = static_cast<size_t>(rank), hi = std::min(lo + 1, curve.size() - 1);
  return static_cast<float>(curve[lo] * (1.0 - (rank - lo)) + curve[hi] * (rank - lo));
}

}  // namespace

std::vector<float> ComputeFrameBandDb(const float* pcm, size_t samples, int rate, int n, int hop,
                                      const std::vector<double>& band_edges) {
  if (!pcm || rate < 8000 || n < 32 || n > 65536 || (n & (n - 1)) || hop <= 0 ||
      band_edges.empty() || band_edges.size() % 2 || samples < static_cast<size_t>(n)) return {};
  const int max_bin = n / 2 - 1;
  const double bin_hz = static_cast<double>(rate) / n;
  const auto to_bin = [&](double hz) {
    return static_cast<int>(Round(std::clamp(hz / bin_hz, 1.0, double(max_bin))));
  };
  std::vector<std::pair<int, int>> ranges;
  for (size_t i = 0; i < band_edges.size(); i += 2) {
    if (!std::isfinite(band_edges[i]) || !std::isfinite(band_edges[i + 1])) return {};
    const int low = to_bin(band_edges[i]);
    ranges.emplace_back(low, std::max(low, to_bin(band_edges[i + 1])));
  }
  const size_t count = 1 + (samples - n) / hop;
  std::vector<float> out(count * ranges.size());
  const auto window = dsp::HannWindow(n, true);
  dsp::RealFft fft(n);
  std::vector<double> power(n / 2);
  for (size_t frame = 0; frame < count; ++frame) {
    const float* frame_pcm = pcm + frame * hop;
    dsp::FillWindow(fft.Input(), frame_pcm, window);
    fft.Forward();
    double total = 0.0, square = 0.0;
    for (int k = 1; k <= max_bin; ++k) {
      power[k] = Power(fft.Packed(), k);
      total += power[k];
    }
    for (int k = 0; k < n; ++k) square += static_cast<double>(frame_pcm[k]) * frame_pcm[k];
    const double rms = std::sqrt(square / n);
    for (size_t i = 0; i < ranges.size(); ++i) {
      double energy = 0.0;
      const auto [lo, hi] = ranges[i];
      for (int k = lo; k <= hi; ++k) energy += power[k];
      const double fraction = total > 0.0 ? std::clamp(energy / total, 0.0, 1.0) : 0.0;
      out[i * count + frame] = RmsDb(rms * std::sqrt(fraction));
    }
  }
  return out;
}

BeatChromas ComputeBeatChromas(const float* pcm, size_t samples, int rate,
                               const std::vector<int64_t>& beats, bool contiguous_grid) {
  if (!pcm || samples == 0 || rate < 8000 || beats.empty()) return {};
  constexpr int n = kChromaSize;
  constexpr int hop = n / 2;
  const double bin_hz = static_cast<double>(rate) / n;
  const auto to_note = [](double hz) { return Round(69.0 + 12.0 * std::log(hz / 440.0) / std::log(2.0)); };
  struct Note { int lo; int hi; int pc; };
  const auto make_notes = [&](double lo_hz, double hi_hz) {
    std::vector<Note> notes;
    for (auto note = to_note(lo_hz); note <= to_note(hi_hz); ++note) {
      const auto bin = [&](double edge) { return static_cast<int>(Round(440.0 * std::pow(2.0, (edge - 69.0) / 12.0) / bin_hz)); };
      const int low = std::clamp(bin(note - 0.5), 1, n / 2 - 1);
      notes.push_back({low, std::clamp(bin(note + 0.5), low, n / 2 - 1), static_cast<int>((note % 12 + 12) % 12)});
    }
    return notes;
  };
  const auto notes = make_notes(60.0, 2200.0);
  const auto bass_notes = make_notes(55.0, 260.0);
  const auto window = dsp::HannWindow(n, true);
  dsp::RealFft fft(n);
  const auto windows = BeatWindows(beats, samples, rate, contiguous_grid);
  BeatChromas result;
  result.full.assign(beats.size() * kPitchClasses, 0.0f);
  result.bass.assign(beats.size() * kPitchClasses, 0.0f);
  for (size_t beat = 0; beat < beats.size(); ++beat) {
    const auto [from, until] = windows[beat];
    float* chroma = result.full.data() + beat * kPitchClasses;
    float* bass_chroma = result.bass.data() + beat * kPitchClasses;
    for (size_t at = from; at < until && at + n <= samples; at += hop) {
      dsp::FillWindow(fft.Input(), pcm + at, window);
      fft.Forward();
      // Average each semitone before folding so wide treble semitones do not
      // dominate the constant-width bins at the bass end.
      for (const auto& note : notes) {
        double e = 0.0;
        for (int k = note.lo; k <= note.hi; ++k) e += Power(fft.Packed(), k);
        chroma[note.pc] += static_cast<float>(e / (note.hi - note.lo + 1));
      }
      for (const auto& note : bass_notes) {
        double e = 0.0;
        for (int k = note.lo; k <= note.hi; ++k) e += Power(fft.Packed(), k);
        bass_chroma[note.pc] += static_cast<float>(e / (note.hi - note.lo + 1));
      }
    }
    const auto normalize = [](float* chroma) {
      double norm = 0.0;
      for (int pc = 0; pc < kPitchClasses; ++pc) norm += static_cast<double>(chroma[pc]) * chroma[pc];
      if (norm > 1e-12) {
        const float scale = static_cast<float>(std::sqrt(norm));
        for (int pc = 0; pc < kPitchClasses; ++pc) chroma[pc] /= scale;
      }
    };
    normalize(chroma);
    normalize(bass_chroma);
  }
  return result;
}

CraftBandFrames ComputeCraftBandFrames(const float* pcm, size_t samples, int rate,
                                       const std::vector<double>& band_edges, int groove_block) {
  CraftBandFrames out;
  if (!pcm || rate < 8000 || band_edges.empty() || groove_block <= 0) return out;
  const int n = rate >= 16000 ? 1024 : 512;
  const size_t count = samples / static_cast<size_t>(n);
  if (count == 0) return out;
  const int bands = static_cast<int>(band_edges.size());
  const int half = n / 2;
  // Tukey window, flat in the middle (CraftFeatureExtractor.analyseFrames).
  const int taper = n / 4;
  std::vector<float> window(n);
  for (int i = 0; i < n; ++i) {
    const int d = std::min(i, n - 1 - i);
    window[i] = d >= taper
        ? 1.0f
        : static_cast<float>(0.5 - 0.5 * std::cos(dsp::kPi * static_cast<double>(d) / static_cast<double>(taper)));
  }
  float mean_sq = 0.0f;
  for (const float w : window) mean_sq += w * w;
  mean_sq /= static_cast<float>(n);
  const float fn = static_cast<float>(n);
  const float scale = 2.0f / (fn * fn * mean_sq);
  const double bin_hz = static_cast<double>(rate) / n;
  const auto to_bin = [&](double hz) {
    return static_cast<int>(Round(hz / bin_hz));
  };
  std::vector<int> lo(bands), hi(bands);
  for (int b = 0; b < bands; ++b) {
    lo[b] = std::min(half, std::max(1, to_bin(band_edges[b])));
    hi[b] = b == bands - 1 ? half : std::min(half, std::max(lo[b], to_bin(band_edges[b + 1])));
  }
  out.frame_size = n;
  out.bands = bands;
  out.ms.assign(count * static_cast<size_t>(bands), 0.0f);
  out.ssq.assign(count, 0.0f);
  out.flux.assign(count, 0.0f);
  // Frames and groove blocks are independent (the groove third difference reads only
  // the previous three samples), so both passes partition over at most four workers.
  // Each worker runs the same per-frame operations in the same order and the flux
  // scan below stays serial, so the result is identical for any worker count.
  const auto run_partitioned = [](size_t total, unsigned workers,
                                  const std::function<void(size_t, size_t)>& fn) {
    if (workers <= 1 || total < 2048) {
      fn(0, total);
      return;
    }
    const size_t chunk = (total + workers - 1) / workers;
    std::vector<std::pair<size_t, size_t>> ranges;
    for (size_t b = 0; b < total; b += chunk) ranges.emplace_back(b, std::min(total, b + chunk));
    std::vector<std::thread> pool;
    std::vector<std::exception_ptr> errors(ranges.size());
    size_t spawned = 0;
    try {
      for (size_t r = 1; r < ranges.size(); ++r) {
        pool.emplace_back([&fn, &ranges, &errors, r] {
          try {
            fn(ranges[r].first, ranges[r].second);
          } catch (...) {
            errors[r] = std::current_exception();
          }
        });
        ++spawned;
      }
    } catch (...) {
      // Thread creation failed partway: ranges past `spawned` run serially below.
    }
    try {
      fn(ranges[0].first, ranges[0].second);
    } catch (...) {
      errors[0] = std::current_exception();
    }
    for (auto& t : pool) t.join();
    for (const auto& e : errors) {
      if (e) std::rethrow_exception(e);
    }
    for (size_t r = spawned + 1; r < ranges.size(); ++r) fn(ranges[r].first, ranges[r].second);
  };
  unsigned workers = std::thread::hardware_concurrency();
  if (workers == 0) workers = 1;
  if (workers > 4) workers = 4;
  std::vector<float> db(count * static_cast<size_t>(bands), 0.0f);
  run_partitioned(count, workers, [&](size_t f0, size_t f1) {
    dsp::RealFft fft(n);
    std::vector<float> power(half, 0.0f);
    float* const input = fft.Input();
    for (size_t frame = f0; frame < f1; ++frame) {
      const float* const frame_pcm = pcm + frame * static_cast<size_t>(n);
      // Four partial sums break the one-add-per-cycle latency chain of a single
      // accumulator; the combine order is fixed, so every worker rounds identically.
      float ssq0 = 0.0f, ssq1 = 0.0f, ssq2 = 0.0f, ssq3 = 0.0f;
      int i = 0;
      for (; i + 3 < n; i += 4) {
        const float a0 = frame_pcm[i], a1 = frame_pcm[i + 1], a2 = frame_pcm[i + 2], a3 = frame_pcm[i + 3];
        ssq0 += a0 * a0;
        ssq1 += a1 * a1;
        ssq2 += a2 * a2;
        ssq3 += a3 * a3;
        input[i] = a0 * window[i];
        input[i + 1] = a1 * window[i + 1];
        input[i + 2] = a2 * window[i + 2];
        input[i + 3] = a3 * window[i + 3];
      }
      for (; i < n; ++i) {
        const float a = frame_pcm[i];
        ssq0 += a * a;
        input[i] = a * window[i];
      }
      out.ssq[frame] = (ssq0 + ssq1) + (ssq2 + ssq3);
      fft.Forward();
      {
        const float* pk = fft.Packed();
        for (int k = 1; k < half; ++k) {
          const float re = pk[2 * k], im = pk[2 * k + 1];
          power[k] = re * re + im * im;
        }
      }
      float* const ms = out.ms.data() + frame * static_cast<size_t>(bands);
      float* const dbrow = db.data() + frame * static_cast<size_t>(bands);
      for (int b = 0; b < bands; ++b) {
        float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
        int k = lo[b];
        const int kend = hi[b];
        for (; k + 3 < kend; k += 4) {
          s0 += power[k];
          s1 += power[k + 1];
          s2 += power[k + 2];
          s3 += power[k + 3];
        }
        for (; k < kend; ++k) s0 += power[k];
        const float sum = (s0 + s1) + (s2 + s3);
        const float value = sum * scale;
        ms[b] = value;
        float dbv = 10.0f * std::log10(value + 1e-12f);
        if (dbv < -80.0f) dbv = -80.0f;
        dbrow[b] = dbv;
      }
    }
  });
  {
    std::vector<float> previous(bands, -80.0f);
    for (size_t frame = 0; frame < count; ++frame) {
      float flux = 0.0f;
      const float* const dbrow = db.data() + frame * static_cast<size_t>(bands);
      for (int b = 0; b < bands; ++b) {
        if (dbrow[b] > previous[b]) flux += dbrow[b] - previous[b];
        previous[b] = dbrow[b];
      }
      out.flux[frame] = flux;
    }
  }
  // Percussive share while the ms matrix is still hot from the FFT pass
  // (the flux scan above reads only the dB rows). Stored frames never
  // reach here; they keep the extractor's identical Kotlin fallback.
  out.percussive_share = PercussiveShare(out.ms.data(), bands, count);
  const size_t blocks = samples / static_cast<size_t>(groove_block);
  out.groove_env.assign(blocks, 0.0f);
  run_partitioned(blocks, workers, [&](size_t b0, size_t b1) {
    const auto third_diff = [&](size_t idx) {
      const float x1 = idx >= 1 ? pcm[idx - 1] : 0.0f;
      const float x2 = idx >= 2 ? pcm[idx - 2] : 0.0f;
      const float x3 = idx >= 3 ? pcm[idx - 3] : 0.0f;
      return pcm[idx] - 3.0f * x1 + 3.0f * x2 - x3;
    };
    for (size_t b = b0; b < b1; ++b) {
      float g0 = 0.0f, g1 = 0.0f, g2 = 0.0f, g3 = 0.0f;
      const size_t base = b * static_cast<size_t>(groove_block);
      int i = 0;
      for (; i + 3 < groove_block; i += 4) {
        const float y0 = third_diff(base + static_cast<size_t>(i));
        const float y1 = third_diff(base + static_cast<size_t>(i + 1));
        const float y2 = third_diff(base + static_cast<size_t>(i + 2));
        const float y3 = third_diff(base + static_cast<size_t>(i + 3));
        g0 += y0 * y0;
        g1 += y1 * y1;
        g2 += y2 * y2;
        g3 += y3 * y3;
      }
      for (; i < groove_block; ++i) {
        const float y = third_diff(base + static_cast<size_t>(i));
        g0 += y * y;
      }
      out.groove_env[b] = std::sqrt(((g0 + g1) + (g2 + g3)) / static_cast<float>(groove_block));
    }
  });
  return out;
}

Perception ComputePerception(const float* pcm, size_t samples, int rate,
                             const std::vector<int64_t>& beats, const std::vector<int64_t>& downbeats,
                             int meter, bool contiguous_grid) {
  Perception result;
  if (!pcm || samples == 0 || rate < 8000) return result;
  SnapGrid(pcm, samples, rate, beats, downbeats, meter, contiguous_grid, result);
  result.sub_bass_db = SubBass(pcm, samples, rate, result.beats_ms, contiguous_grid);
  auto chromas = ComputeBeatChromas(pcm, samples, rate, result.beats_ms, contiguous_grid);
  result.chroma = std::move(chromas.full);
  result.bass_chroma = std::move(chromas.bass);
  result.short_term_lufs = ShortTermLufs(pcm, samples, rate);
  result.loud_section_p90_lufs = P90(result.short_term_lufs);
  return result;
}

}  // namespace bitchord::smart
