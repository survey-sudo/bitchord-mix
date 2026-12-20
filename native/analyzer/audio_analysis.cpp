/*
 * Ported from Orchard (https://github.com/SFG5453/Orchard).
 *
 * Copyright (C) 2026 SFG545 (original Orchard implementation)
 * Copyright (C) 2026 Kushagra Singh (BitChord adaptation)
 *
 * Orchard's original source is licensed under the GNU Affero General Public
 * License, version 3 or later. Per AGPLv3 section 13, this file is combined
 * here into BitChord -- a work licensed under the GNU General Public
 * License, version 3 or later -- and remains itself governed by the AGPLv3
 * as part of that combination.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero
 * General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

#include "audio_analysis.h"
#include "k_weighting.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <numeric>
#include <string>
#include <utility>
#include <vector>

// Offline DSP implementation: reusable vectors and percentile copies favor
// readable whole-track analysis over real-time allocation constraints.

namespace bitchord::smart {
namespace {

constexpr double kPi = 3.14159265358979323846;

// Uniform read-only view over either Float32 PCM or signed int16 PCM. The
// int16 view scales on the fly (1/32768) so no full-track float copy is ever
// materialized for streaming analysis.
struct FloatPcmView {
  const float* data = nullptr;
  size_t count = 0;
  size_t size() const { return count; }
  float operator[](size_t index) const { return data[index]; }
};

struct Int16PcmView {
  const int16_t* data = nullptr;
  size_t count = 0;
  size_t size() const { return count; }
  float operator[](size_t index) const {
    return static_cast<float>(data[index]) * (1.0f / 32768.0f);
  }
};

struct EnvelopeResult {
  double window_seconds = 0.25;
  double noise_floor = 0;
  double reference = 0;
  double threshold = 0;
  double audible_start = 0;
  double pickup_confidence = 0;
  double content_end = 0;
  std::vector<double> levels;
};

double Clamp(double value, double minimum, double maximum) {
  return std::max(minimum, std::min(maximum, value));
}

double ToDb(double value) {
  return value > 1e-9 ? 20.0 * std::log10(value) : -70.0;
}

// ITU-R BS.1770-4 K-weighted gated integrated loudness in O(1) streaming RAM:
// the pre-filter and RLB filter run sample-by-sample and only squared energy is
// accumulated, never a full-track weighted vector. For the standard rates where
// block_size == 4 * hop (48k, 44.1k, 22.05k) a tiny four-sub-block sliding
// window emits the 400 ms mean-square blocks; the 11.025 kHz case (where
// llround(0.1 * sr) is 1103 but llround(0.4 * sr) is 4410) uses an equivalent
// block_size ring so the emitted blocks match the whole-track reference.
template <typename Samples>
double IntegratedLufs(const Samples& samples, double sample_rate) {
  if (samples.size() == 0 || !std::isfinite(sample_rate) || sample_rate <= 0.0) return -70.0;

  auto pre_filter = dsp::MakeKWeightingPreFilter(sample_rate);
  auto rlb_filter = dsp::MakeKWeightingRlbFilter(sample_rate);
  const size_t block_size = std::max<size_t>(
    1,
    static_cast<size_t>(std::llround(0.400 * sample_rate)));
  const size_t hop = std::max<size_t>(
    1,
    static_cast<size_t>(std::llround(0.100 * sample_rate)));
  std::vector<double> mean_squares;
  mean_squares.reserve(samples.size() / hop + 1);
  const auto push_block = [&mean_squares](double square_sum, size_t length) {
    const double mean_square = square_sum / std::max<size_t>(1, length);
    if (mean_square > 0.0 && std::isfinite(mean_square)) {
      mean_squares.push_back(mean_square);
    }
  };
  const auto filter_sample = [&pre_filter, &rlb_filter](const Samples& source, size_t index) {
    const float sample = source[index];
    const double input = std::isfinite(sample) ? static_cast<double>(sample) : 0.0;
    return rlb_filter.Process(pre_filter.Process(input));
  };

  if (samples.size() < block_size) {
    double square_sum = 0.0;
    for (size_t index = 0; index < samples.size(); ++index) {
      const double weighted = filter_sample(samples, index);
      square_sum += weighted * weighted;
    }
    push_block(square_sum, samples.size());
  } else if (block_size == 4 * hop) {
    std::array<double, 4> sub_squares{};
    size_t completed_subblocks = 0;
    size_t sub_index = 0;
    double sub_sum = 0.0;
    for (size_t index = 0; index < samples.size(); ++index) {
      const double weighted = filter_sample(samples, index);
      sub_sum += weighted * weighted;
      if (++sub_index == hop) {
        sub_squares[completed_subblocks % 4] = sub_sum;
        ++completed_subblocks;
        sub_index = 0;
        sub_sum = 0.0;
        if (completed_subblocks >= 4) {
          const double block_sum =
            sub_squares[0] + sub_squares[1] + sub_squares[2] + sub_squares[3];
          push_block(block_sum, block_size);
        }
      }
    }
  } else {
    std::vector<double> ring(block_size, 0.0);
    double running_sum = 0.0;
    size_t position = 0;
    for (size_t index = 0; index < samples.size(); ++index) {
      const double weighted = filter_sample(samples, index);
      const double square = weighted * weighted;
      if (index >= block_size) running_sum -= ring[position];
      ring[position] = square;
      running_sum += square;
      position = (position + 1 == block_size) ? 0 : position + 1;
      if (index + 1 >= block_size) {
        const size_t start = index + 1 - block_size;
        if (start % hop == 0) push_block(running_sum, block_size);
      }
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

  const double integrated_lufs =
    -0.691 + 10.0 * std::log10(gated_sum / gated_count);
  return Clamp(integrated_lufs, -70.0, 0.0);
}

double Percentile(std::vector<double> values, double ratio) {
  if (values.empty()) return 0;
  const size_t index = static_cast<size_t>(Clamp(ratio, 0, 1) * (values.size() - 1));
  std::nth_element(values.begin(), values.begin() + index, values.end());
  return values[index];
}

double Average(const std::vector<double>& values, size_t start, size_t end) {
  start = std::min(start, values.size());
  end = std::min(std::max(start, end), values.size());
  if (start == end) return 0;
  return std::accumulate(values.begin() + start, values.begin() + end, 0.0) / (end - start);
}

// Only a genuinely deep quiet passage followed by a sustained recovery is a
// comeback. Treating every later loud window as a ramp-up pushes ordinary,
// gently varying outros all the way to the file's end.
bool HasMaterialRecovery(
  const std::vector<double>& levels,
  size_t start,
  size_t sustain_windows,
  double reference,
  double quiet_level
) {
  if (reference <= 0 || quiet_level >= reference * 0.38) return false;
  const double threshold = std::max(reference * 0.72, quiet_level * 1.8);
  for (size_t index = start; index + sustain_windows <= levels.size(); ++index) {
    if (Average(levels, index, index + sustain_windows) >= threshold) return true;
  }
  return false;
}

bool HasQuietThenRecovery(
  const std::vector<double>& levels,
  size_t start,
  size_t sustain_windows,
  double reference
) {
  if (reference <= 0) return false;
  bool found_quiet = false;
  for (size_t index = start; index + sustain_windows <= levels.size(); ++index) {
    const double average = Average(levels, index, index + sustain_windows);
    if (average < reference * 0.38) found_quiet = true;
    else if (found_quiet && average >= reference * 0.72) return true;
  }
  return false;
}

// Unnormalized radix-2 Cooley-Tukey FFT. Internal callers must provide a
// non-empty power-of-two frame; the transform intentionally works in place.
void Fft(std::vector<std::complex<double>>& values) {
  const size_t size = values.size();
  for (size_t index = 1, swapped = 0; index < size; ++index) {
    size_t bit = size >> 1;
    for (; swapped & bit; bit >>= 1) swapped ^= bit;
    swapped ^= bit;
    if (index < swapped) std::swap(values[index], values[swapped]);
  }
  for (size_t length = 2; length <= size; length <<= 1) {
    const auto root = std::polar(1.0, -2.0 * kPi / length);
    for (size_t start = 0; start < size; start += length) {
      std::complex<double> weight(1, 0);
      for (size_t offset = 0; offset < length / 2; ++offset) {
        const auto even = values[start + offset];
        const auto odd = values[start + offset + length / 2] * weight;
        values[start + offset] = even + odd;
        values[start + offset + length / 2] = even - odd;
        weight *= root;
      }
    }
  }
}

// Builds nominal 250 ms RMS windows. Percentile-derived reference/noise levels
// adapt absolute gates to the track; sustained activity locates the audible opening,
// while a separate quiet-tail pass distinguishes content end from file duration.
template <typename Samples>
EnvelopeResult AnalyzeEnvelope(
  const Samples& samples,
  double sample_rate,
  double duration
) {
  EnvelopeResult result;
  const size_t window_size = std::max<size_t>(1, sample_rate * result.window_seconds);
  for (size_t start = 0; start < samples.size(); start += window_size) {
    const size_t end = std::min(samples.size(), start + window_size);
    double sum = 0;
    for (size_t index = start; index < end; ++index) sum += samples[index] * samples[index];
    result.levels.push_back(std::sqrt(sum / std::max<size_t>(1, end - start)));
  }
  if (result.levels.empty()) return result;

  result.noise_floor = Percentile(result.levels, 0.05);
  result.reference = Percentile(result.levels, 0.85);
  result.threshold = std::max({
    0.0025,
    std::min(result.noise_floor * 2.6, result.reference * 0.28),
    result.reference * 0.1
  });
  const size_t sustain = std::max<size_t>(4, std::round(1.5 / result.window_seconds));
  for (size_t index = 0; index + sustain <= result.levels.size(); ++index) {
    size_t active = 0;
    double peak = 0;
    for (size_t cursor = index; cursor < index + sustain; ++cursor) {
      if (result.levels[cursor] >= result.threshold) ++active;
      peak = std::max(peak, result.levels[cursor]);
    }
    if (active < sustain * 2 / 3 || peak < result.threshold * 1.45) continue;
    result.audible_start = std::max(0.0, index * result.window_seconds - 0.1);
    const double local = Average(result.levels, index, index + sustain);
    result.pickup_confidence = Clamp(
      (local - result.noise_floor) / std::max(1e-6, result.reference - result.noise_floor),
      0,
      1
    );
    break;
  }

  result.content_end = duration;
  const double silence_threshold = std::max(
    0.0015,
    std::min(result.threshold * 0.25, result.reference * 0.04)
  );
  size_t quiet_start = result.levels.size();
  while (quiet_start > 0 && result.levels[quiet_start - 1] < silence_threshold) {
    --quiet_start;
  }
  const double trailing_silence = duration - quiet_start * result.window_seconds;
  if (trailing_silence >= 0.35) {
    result.content_end = std::max(0.0, quiet_start * result.window_seconds);
  } else {
    for (size_t end = result.levels.size(); end > sustain; --end) {
      const size_t start = end - sustain;
      size_t active = 0;
      for (size_t cursor = start; cursor < end; ++cursor) {
        if (result.levels[cursor] >= result.threshold) ++active;
      }
      if (active >= sustain / 2 && Average(result.levels, start, end) >= result.threshold * 0.85) {
        result.content_end = std::min(duration, end * result.window_seconds);
        break;
      }
    }
  }
  return result;
}

// A pickup is an onset before the first structural downbeat, not merely
// audible_start (which is deliberately padded and only has 250 ms resolution).
// -1 is the numeric JNI sentinel for absent; confidence remains zero.
template <typename Samples>
void DetectPickup(const Samples& samples, double sample_rate,
                  const EnvelopeResult& envelope, AnalysisResult& result) {
  result.pickup_time = -1.0;
  result.pickup_confidence = 0.0;
  if (result.downbeats.empty() || result.beat_interval <= 0.0 || result.beat_confidence < 0.4) return;
  constexpr double hop_seconds = 0.01;
  const size_t hop = std::max<size_t>(1, static_cast<size_t>(sample_rate * hop_seconds));
  const double active_gate = std::max(0.0039810717, envelope.threshold * 0.65); // -48 dBFS
  const double quiet_gate = std::min(active_gate * 0.35, 0.0039810717);
  // Only inspect the opening; later breakdown recoveries are not anacrusis.
  const size_t limit = std::min(samples.size(), static_cast<size_t>(
    (envelope.audible_start + 4.0 * result.beat_interval + 0.5) * sample_rate));
  size_t quiet_frames = 0;
  size_t first_active = 0;
  size_t active_frames = 0;
  double onset = -1.0;
  for (size_t start = 0; start < limit; start += hop) {
    const size_t end = std::min(samples.size(), start + hop);
    double sum = 0.0;
    for (size_t i = start; i < end; ++i) sum += samples[i] * samples[i];
    const double rms = std::sqrt(sum / std::max<size_t>(1, end - start));
    if (rms >= active_gate) {
      if (active_frames == 0) first_active = start;
      if (++active_frames >= 3) {
        // File start itself is a silence boundary, so a zero-time pickup is valid.
        if (first_active <= hop || quiet_frames * hop_seconds >= 0.08)
          onset = first_active / sample_rate;
        break;
      }
    } else {
      active_frames = 0;
      quiet_frames = rms <= quiet_gate ? quiet_frames + 1 : 0;
    }
  }
  if (onset < 0.0) return;
  // Do not skip a downbeat at the onset to manufacture a pickup one bar later.
  const auto first_downbeat = std::lower_bound(result.downbeats.begin(), result.downbeats.end(),
    std::max(0.0, onset - 0.15 * result.beat_interval));
  if (first_downbeat == result.downbeats.end()) return;
  const double lead_beats = (*first_downbeat - onset) / result.beat_interval;
  if (lead_beats < 0.15 || lead_beats > 3.0) return;
  result.pickup_time = onset;
  result.pickup_confidence = Clamp(result.beat_confidence *
    std::max(0.5, envelope.pickup_confidence), 0.0, 1.0);
}

// Finds a late internal silence bordered by resumed audio, then backtracks to
// its energy cliff. Terminal silence remains the envelope's content-end cue.
template <typename Samples>
double FindMixOutTime(
  const Samples& samples,
  double sample_rate,
  double duration,
  const EnvelopeResult& envelope
) {
  constexpr double window_seconds = 0.05;
  const size_t window_size = std::max<size_t>(1, sample_rate * window_seconds);
  std::vector<double> levels;
  for (size_t start = 0; start < samples.size(); start += window_size) {
    const size_t end = std::min(samples.size(), start + window_size);
    double sum = 0;
    for (size_t index = start; index < end; ++index) sum += samples[index] * samples[index];
    levels.push_back(std::sqrt(sum / std::max<size_t>(1, end - start)));
  }
  if (levels.empty()) return envelope.content_end;

  const double silence_threshold = std::max(
    0.0015,
    std::min(envelope.threshold * 0.25, envelope.reference * 0.04)
  );
  const size_t search_start = std::min(
    levels.size(),
    static_cast<size_t>(duration * 0.55 / window_seconds)
  );
  const size_t context_windows = static_cast<size_t>(2.0 / window_seconds);
  const size_t recovery_windows = std::max<size_t>(1, std::round(3.0 / window_seconds));
  size_t best_index = 0;
  double best_duration = 0;

  for (size_t index = search_start; index < levels.size();) {
    if (levels[index] >= silence_threshold) {
      ++index;
      continue;
    }
    size_t end = index + 1;
    while (end < levels.size() && levels[end] < silence_threshold) ++end;
    const double silence_duration = (end - index) * window_seconds;
    const double silence_end = end * window_seconds;
    if (silence_duration >= 0.3 && silence_end <= duration - 4.0) {
      const size_t before_start = index > context_windows ? index - context_windows : 0;
      const size_t after_end = std::min(levels.size(), end + context_windows);
      const double before_peak = *std::max_element(levels.begin() + before_start, levels.begin() + index);
      const double after_peak = *std::max_element(levels.begin() + end, levels.begin() + after_end);
      const double quiet_level = Average(levels, index, end);
      // Late gaps often separate an outro/hidden track and remain useful mix
      // points. Earlier gaps are protected when the main arrangement returns.
      const bool early_gap = index * window_seconds < envelope.content_end * 0.8;
      if (before_peak >= silence_threshold * 2 &&
          after_peak >= silence_threshold * 2 &&
          (!early_gap || !HasMaterialRecovery(
            levels,
            end,
            recovery_windows,
            envelope.reference,
            quiet_level
          )) &&
          silence_duration > best_duration) {
        best_index = index;
        best_duration = silence_duration;
      }
    }
    index = end;
  }
  if (!best_index) return envelope.content_end;

  const double cliff_threshold = std::max(silence_threshold * 2, envelope.reference * 0.65);
  const size_t maximum_backtrack = static_cast<size_t>(4.0 / window_seconds);
  size_t cliff_start = best_index;
  while (cliff_start > search_start && best_index - cliff_start < maximum_backtrack &&
         levels[cliff_start - 1] < cliff_threshold) {
    --cliff_start;
  }
  return cliff_start * window_seconds;
}

double NearestDownbeat(const std::vector<double>& downbeats, double target, double fallback) {
  if (downbeats.empty()) return fallback;
  auto found = std::lower_bound(downbeats.begin(), downbeats.end(), target);
  if (found == downbeats.begin()) return *found;
  if (found == downbeats.end()) return downbeats.back();
  return target - *(found - 1) <= *found - target ? *(found - 1) : *found;
}

double DownbeatAtOrBefore(const std::vector<double>& downbeats, double target, double fallback) {
  if (downbeats.empty()) return fallback;
  auto found = std::upper_bound(downbeats.begin(), downbeats.end(), target);
  return found == downbeats.begin() ? downbeats.front() : *(found - 1);
}

// Sparse 4096-point Hann frames feed chroma templates and broad spectral bands.
// FFT power is log-compressed before aggregation; chroma is sum-normalized and
// the vocal value is a bounded spectral heuristic rather than a classifier.
// Band ratios and flatness map to a probability that a voice is present. Shared
// by the per-frame curve and the track-wide summary so the two cannot drift.
//
// Compress spectral power before comparing bands. Raw FFT power lets kick
// drums and bass overwhelm the much wider voice band, which made vocal-led
// tracks look instrumental. Flatness adds a small boost for speech-like
// broadband detail without making it the primary signal.
double VocalProbabilityFrom(double low, double vocal, double high, double flatness) {
  const double total = low + vocal + high;
  const double mid_ratio = vocal / std::max(1e-12, total);
  const double low_ratio = low / std::max(1e-12, total);
  const double score = -2.4 + 5.2 * mid_ratio - 0.8 * low_ratio + 0.6 * flatness;
  return Clamp(1.0 / (1.0 + std::exp(-score)), 0, 1);
}

// `vocal_frames` receives one probability per accepted frame, which is what
// makes vocal activity a curve rather than a single number for the whole
// track. A transition needs to know whether a voice is present *at the
// overlap*, not whether the track has singing in it somewhere.
template <typename Samples>
void AnalyzeKeyAndTimbre(
  const Samples& samples,
  double sample_rate,
  double start_time,
  double end_time,
  AnalysisResult& result,
  std::vector<EnergyPoint>& low_frames,
  std::vector<EnergyPoint>& vocal_frames
) {
  constexpr size_t frame_size = 4096;
  const size_t hop_size = std::max<size_t>(frame_size, sample_rate * 0.65);
  const size_t first_sample = std::min(samples.size(), static_cast<size_t>(start_time * sample_rate));
  const size_t final_sample = std::min(samples.size(), static_cast<size_t>(end_time * sample_rate));
  std::array<double, 12> chroma{};
  // djmix25 per-region chroma (libkeyfinder-style head/tail split): the
  // midpoint of the analysed span separates head (entry) from tail (exit).
  std::array<double, 12> head_chroma{};
  std::array<double, 12> tail_chroma{};
  double head_weight = 0;
  double tail_weight = 0;
  const double midpoint_sec = (start_time + end_time) * 0.5;
  std::vector<std::complex<double>> spectrum(frame_size);
  std::vector<double> mags(frame_size / 2 + 1, 0.0);
  std::vector<double> band_mags;
  double chroma_weight = 0;
  double low_energy = 0;
  double vocal_energy = 0;
  double high_energy = 0;
  double flatness_total = 0;
  size_t accepted_frames = 0;

  for (size_t start = first_sample; start + frame_size <= final_sample; start += hop_size) {
    double square_sum = 0;
    for (size_t index = 0; index < frame_size; ++index) {
      const double value = samples[start + index];
      square_sum += value * value;
      const double window = 0.5 - 0.5 * std::cos(2.0 * kPi * index / (frame_size - 1));
      spectrum[index] = std::complex<double>(value * window, 0);
    }
    const double rms = std::sqrt(square_sum / frame_size);
    if (rms < 0.0025) continue;
    const double frame_sec = (start + frame_size / 2.0) / sample_rate;
    const bool frame_is_head = frame_sec < midpoint_sec;
    Fft(spectrum);

    double frame_chroma = 0;
    double log_sum = 0;
    double arithmetic_sum = 0;
    size_t flatness_bins = 0;
    double frame_low = 0;
    double frame_vocal = 0;
    double frame_high = 0;
    for (size_t bin = 1; bin < frame_size / 2; ++bin) {
      const double frequency = bin * sample_rate / frame_size;
      if (frequency < 45 || frequency > std::min(5000.0, sample_rate * 0.48)) continue;
      const double power = std::norm(spectrum[bin]);
      const double perceptual_power = std::log1p(power);
      if (frequency < 250) frame_low += perceptual_power;
      else if (frequency <= 4000) {
        frame_vocal += perceptual_power;
        log_sum += std::log(std::max(1e-12, power));
        arithmetic_sum += power;
        ++flatness_bins;
      } else frame_high += perceptual_power;
    }

    // Peak-picked spectral chroma (Orchard): only local peaks >= 2x the band
    // median magnitude contribute, at parabolically interpolated pitch, split
    // across adjacent pitch classes with cos^2 / sin^2 weights.
    const double bin_hz = sample_rate / frame_size;
    const size_t min_bin = std::max<size_t>(2, static_cast<size_t>(std::ceil(65.0 / bin_hz)));
    const size_t max_bin = std::min<size_t>(
      frame_size / 2 - 2,
      static_cast<size_t>(std::floor(std::min(2100.0, sample_rate * 0.45) / bin_hz))
    );
    if (max_bin >= min_bin) {
      for (size_t bin = min_bin - 1; bin <= max_bin + 1; ++bin) {
        mags[bin] = std::sqrt(std::norm(spectrum[bin]));
      }
      band_mags.assign(mags.begin() + min_bin, mags.begin() + max_bin + 1);
      const size_t mid_idx = band_mags.size() / 2;
      std::nth_element(band_mags.begin(), band_mags.begin() + mid_idx, band_mags.end());
      const double floor = band_mags[mid_idx] * 2.0;
      for (size_t bin = min_bin; bin <= max_bin; ++bin) {
        const double left = mags[bin - 1];
        const double middle = mags[bin];
        const double right = mags[bin + 1];
        if (middle <= floor || middle <= left || middle < right) continue;
        const double l0 = std::log(std::max(left, 1e-12));
        const double l1 = std::log(std::max(middle, 1e-12));
        const double l2 = std::log(std::max(right, 1e-12));
        const double denom = l0 - 2.0 * l1 + l2;
        const double delta = (denom < 0.0 && std::abs(denom) > 1e-9)
          ? Clamp(0.5 * (l0 - l2) / denom, -0.5, 0.5)
          : 0.0;
        const double peak_hz = (static_cast<double>(bin) + delta) * bin_hz;
        if (peak_hz <= 0.0) continue;
        const double pitch = 69.0 + 12.0 * std::log2(peak_hz / 440.0);
        const double lower = std::floor(pitch);
        const double frac = pitch - lower;
        const double weight = std::sqrt(middle);
        const double near = std::cos(frac * (kPi * 0.5));
        const double w0 = near * near;
        const double w1 = 1.0 - w0;
        const int base_pc = ((static_cast<int>(lower) % 12) + 12) % 12;
        const int next_pc = (base_pc + 1) % 12;
        chroma[base_pc] += weight * w0 * rms;
        chroma[next_pc] += weight * w1 * rms;
        if (frame_is_head) {
          head_chroma[base_pc] += weight * w0 * rms;
          head_chroma[next_pc] += weight * w1 * rms;
          head_weight += weight * rms;
        } else {
          tail_chroma[base_pc] += weight * w0 * rms;
          tail_chroma[next_pc] += weight * w1 * rms;
          tail_weight += weight * rms;
        }
        frame_chroma += weight;
      }
    }
    const double frame_flatness = flatness_bins && arithmetic_sum > 0
      ? std::exp(log_sum / flatness_bins) / (arithmetic_sum / flatness_bins)
      : 0.0;
    flatness_total += frame_flatness;
    low_energy += frame_low;
    vocal_energy += frame_vocal;
    high_energy += frame_high;
    low_frames.push_back({
      (start + frame_size / 2.0) / sample_rate,
      frame_low
    });
    vocal_frames.push_back({
      (start + frame_size / 2.0) / sample_rate,
      VocalProbabilityFrom(frame_low, frame_vocal, frame_high, frame_flatness)
    });
    chroma_weight += frame_chroma * rms;
    ++accepted_frames;
  }

  result.chroma.assign(chroma.begin(), chroma.end());
  const double chroma_sum = std::accumulate(result.chroma.begin(), result.chroma.end(), 0.0);
  if (chroma_sum > 0) for (double& value : result.chroma) value /= chroma_sum;

  // Zero-mean Pearson correlation against Krumhansl-Kessler profiles across
  // all 24 keys. Names are ASCII '#' / 'b' so the JNI string stays byte-safe
  // and Kotlin camelotCode resolves every pitch class consistently.
  constexpr std::array<double, 12> k_major = {6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88};
  constexpr std::array<double, 12> k_minor = {6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17};
  constexpr std::array<const char*, 12> names = {
    "C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"
  };
  auto pearson = [](const std::array<double, 12>& x, const std::array<double, 12>& profile, size_t root) -> double {
    double mean_x = 0.0;
    double mean_y = 0.0;
    for (size_t pitch = 0; pitch < 12; ++pitch) {
      mean_x += x[pitch];
      mean_y += profile[pitch];
    }
    mean_x /= 12.0;
    mean_y /= 12.0;
    double cov = 0.0;
    double var_x = 0.0;
    double var_y = 0.0;
    for (size_t pitch = 0; pitch < 12; ++pitch) {
      const size_t rel = (pitch + 12 - root) % 12;
      const double dx = x[pitch] - mean_x;
      const double dy = profile[rel] - mean_y;
      cov += dx * dy;
      var_x += dx * dx;
      var_y += dy * dy;
    }
    if (var_x <= 1e-18 || var_y <= 1e-18) return 0.0;
    return cov / std::sqrt(var_x * var_y);
  };
  auto detect_key = [&](const std::array<double, 12>& norm) -> std::pair<std::string, double> {
    const double sum = std::accumulate(norm.begin(), norm.end(), 0.0);
    if (sum <= 1e-12) return {"", 0.0};
    const double mean_x = sum / 12.0;
    double var_x = 0.0;
    for (double v : norm) {
      const double dx = v - mean_x;
      var_x += dx * dx;
    }
    if (var_x <= 1e-18) return {"", 0.0};
    std::vector<std::pair<double, std::string>> candidates;
    candidates.reserve(24);
    for (size_t root = 0; root < 12; ++root) {
      candidates.emplace_back(pearson(norm, k_major, root), std::string(names[root]) + " major");
      candidates.emplace_back(pearson(norm, k_minor, root), std::string(names[root]) + " minor");
    }
    std::sort(candidates.begin(), candidates.end(), std::greater<>());
    if (candidates.size() < 2) return {"", 0.0};
    const double max_val = *std::max_element(norm.begin(), norm.end());
    const double contrast = max_val / mean_x;
    // Flat chroma (noise / pure percussion, contrast < 1.5 per Orchard) cannot
    // produce a high-confidence key solely via Pearson variance normalization.
    const double tonal_gate = Clamp((contrast - 1.4) / 0.35, 0.0, 1.0);
    const double conf = Clamp((candidates[0].first - candidates[1].first) * 4.0, 0.0, 1.0) * tonal_gate;
    return {candidates[0].second, conf};
  };
  if (chroma_weight > 1e-9 && chroma_sum > 1e-12 && !result.chroma.empty()) {
    std::array<double, 12> global_norm{};
    for (size_t i = 0; i < 12; ++i) global_norm[i] = result.chroma[i];
    const auto best = detect_key(global_norm);
    result.key = best.first;
    result.key_confidence = best.second;
  }
  if (head_weight > 1e-6) {
    const double sum = std::accumulate(head_chroma.begin(), head_chroma.end(), 0.0);
    if (sum > 1e-12) {
      std::array<double, 12> norm{};
      for (size_t i = 0; i < 12; ++i) norm[i] = head_chroma[i] / sum;
      const auto best = detect_key(norm);
      result.key_head = best.first;
      result.key_head_confidence = best.second;
    }
  }
  if (tail_weight > 1e-6) {
    const double sum = std::accumulate(tail_chroma.begin(), tail_chroma.end(), 0.0);
    if (sum > 1e-12) {
      std::array<double, 12> norm{};
      for (size_t i = 0; i < 12; ++i) norm[i] = tail_chroma[i] / sum;
      const auto best = detect_key(norm);
      result.key_tail = best.first;
      result.key_tail_confidence = best.second;
    }
  }

  // The track-wide summary keeps its existing meaning -- the same logistic over
  // whole-track band totals -- so callers that only want "is this a vocal
  // track" are unaffected by the per-frame curve.
  result.vocal_probability = VocalProbabilityFrom(
    low_energy,
    vocal_energy,
    high_energy,
    flatness_total / std::max<size_t>(1, accepted_frames)
  );
}

// Models 4/4 music in eight-bar (32-beat) phrases and snaps transition cues to
// the inferred downbeat grid; energy is used only for boundary/type refinement.
void BuildStructure(const EnvelopeResult& envelope, AnalysisResult& result) {
  const double phrase_seconds = result.beat_interval > 0 ? result.beat_interval * 32.0 : 16.0;
  const double phrase_start = !result.downbeats.empty()
    ? result.downbeats.front()
    : envelope.audible_start;
  const size_t first_window = static_cast<size_t>(envelope.audible_start / envelope.window_seconds);
  const size_t four_seconds = std::max<size_t>(1, 4.0 / envelope.window_seconds);
  const size_t quiet_windows = std::max<size_t>(1, std::round(3.0 / envelope.window_seconds));
  const size_t recovery_windows = std::max<size_t>(1, std::round(3.0 / envelope.window_seconds));
  size_t strong_window = first_window;
  for (size_t index = first_window; index + four_seconds <= envelope.levels.size(); ++index) {
    if (Average(envelope.levels, index, index + four_seconds) >= envelope.reference * 0.62) {
      strong_window = index;
      break;
    }
  }
  const double raw_intro = std::max(
    phrase_start + phrase_seconds,
    strong_window * envelope.window_seconds
  );
  result.intro_end_time = Clamp(
    NearestDownbeat(result.downbeats, raw_intro, raw_intro),
    envelope.audible_start,
    std::min(envelope.content_end, 48.0)
  );

  double raw_outro = std::max(result.intro_end_time, envelope.content_end - phrase_seconds);
  const size_t search_start = static_cast<size_t>(
    std::max(result.intro_end_time, envelope.content_end * 0.6) / envelope.window_seconds
  );
  for (size_t index = search_start; index + four_seconds < envelope.levels.size(); ++index) {
    const double section_average = Average(envelope.levels, index, index + four_seconds);
    const double tail_average = Average(envelope.levels, index, envelope.levels.size());
    if (section_average >= envelope.reference * 0.68 ||
        tail_average >= envelope.reference * 0.72) {
      continue;
    }
    // A candidate may begin just before a breakdown because its four-second
    // average straddles the energy drop. Look for the complete quiet/recovery
    // sequence instead of judging only the candidate's first window.
    if (!HasQuietThenRecovery(
      envelope.levels,
      index,
      std::max(quiet_windows, recovery_windows),
      envelope.reference
    )) {
      raw_outro = index * envelope.window_seconds;
      break;
    }
  }
  result.outro_start_time = Clamp(
    NearestDownbeat(result.downbeats, raw_outro, raw_outro),
    result.intro_end_time,
    envelope.content_end
  );

  result.phrase_boundaries.push_back(phrase_start);
  for (double time = phrase_start + phrase_seconds; time < envelope.content_end; time += phrase_seconds) {
    result.phrase_boundaries.push_back(time);
  }
  result.phrase_boundaries.push_back(result.intro_end_time);
  result.phrase_boundaries.push_back(result.outro_start_time);
  if (result.phrase_boundaries.empty() || result.phrase_boundaries.back() < envelope.content_end - 0.05) {
    result.phrase_boundaries.push_back(envelope.content_end);
  }
  std::sort(result.phrase_boundaries.begin(), result.phrase_boundaries.end());
  result.phrase_boundaries.erase(
    std::unique(
      result.phrase_boundaries.begin(),
      result.phrase_boundaries.end(),
      [](double left, double right) { return std::abs(left - right) < 0.05; }
    ),
    result.phrase_boundaries.end()
  );
  for (size_t index = 0; index + 1 < result.phrase_boundaries.size(); ++index) {
    const double start = result.phrase_boundaries[index];
    const double end = result.phrase_boundaries[index + 1];
    const size_t energy_start = static_cast<size_t>(start / envelope.window_seconds);
    const size_t energy_end = static_cast<size_t>(std::ceil(end / envelope.window_seconds));
    const double energy = Average(envelope.levels, energy_start, energy_end);
    std::string type = "body";
    if (end <= result.intro_end_time + 0.1) type = "intro";
    else if (start >= result.outro_start_time - 0.1) type = "outro";
    else if (energy < envelope.reference * 0.58) type = "breakdown";
    result.phrases.push_back({start, end, type, Clamp(energy / std::max(1e-6, envelope.reference), 0, 1)});
  }

  const double eight_bar_target = result.beat_interval > 0
    ? phrase_start + result.beat_interval * 32.0
    : result.intro_end_time;
  const double latest_cue = std::max(
    envelope.audible_start,
    std::min(36.0, envelope.content_end * 0.28)
  );
  // The first eight-bar boundary is the useful dominance target. A later
  // energy-based intro boundary can describe the song structure, but seeking
  // to it discards a musical intro that can be pre-rolled under the outgoing
  // track.
  const double bounded_target = std::min(latest_cue, eight_bar_target);
  result.mix_in_time = Clamp(
    DownbeatAtOrBefore(result.downbeats, bounded_target, bounded_target),
    envelope.audible_start,
    latest_cue
  );
  const size_t cue_window = static_cast<size_t>(result.mix_in_time / envelope.window_seconds);
  const double cue_energy = Average(envelope.levels, cue_window, cue_window + four_seconds);
  result.mix_in_confidence = Clamp(
    result.beat_confidence * 0.65 +
      Clamp(cue_energy / std::max(1e-6, envelope.reference), 0, 1) * 0.35,
    0,
    1
  );

  std::vector<MixCuePoint> mix_ins;
  mix_ins.push_back({result.audible_start_time, 0.8, "audible_start"});
  if (result.pickup_time >= 0.0 && result.pickup_confidence > 0.0)
    mix_ins.push_back({result.pickup_time, result.pickup_confidence, "pickup"});
  if (result.mix_in_time > result.audible_start_time + 0.1) {
    mix_ins.push_back({result.mix_in_time, 0.9, "intro_drop"});
  }
  const double drop_cue = result.beat_interval > 0 ? phrase_start + result.beat_interval * 32.0 : result.intro_end_time;
  if (drop_cue > result.mix_in_time + 0.5 && drop_cue < envelope.content_end * 0.4) {
    const double aligned_drop = DownbeatAtOrBefore(result.downbeats, drop_cue, drop_cue);
    mix_ins.push_back({aligned_drop, 0.95, "main_drop"});
  }
  result.mix_in_candidates = std::move(mix_ins);

  std::vector<MixCuePoint> mix_outs;
  if (result.mix_out_time > 0 && result.mix_out_time < envelope.content_end - 1.0) {
    // FindMixOutTime only returns an interior anchor after observing an abrupt
    // energy collapse into silence. Preserve that meaning for the planner: a
    // cliff is useful because the remaining tail is silence, not because the
    // song should be cut short at an arbitrary quiet passage.
    mix_outs.push_back({result.mix_out_time, 0.95, "energy_cliff"});
  }
  mix_outs.push_back({result.outro_start_time, 0.9, "outro_start"});
  mix_outs.push_back({envelope.content_end, 0.75, "content_end"});
  result.mix_out_candidates = std::move(mix_outs);
}

// ---------------------------------------------------------------------------
// Streaming-PCM tempo analysis.
//
// `tempo_analysis.cpp` owns the canonical AnalyzeTempo(const vector<float>&)
// entry point (compiled separately and used by the float path). The int16
// streaming path cannot hand it a full-track float vector without breaking
// the O(1)-transient-RAM contract, so the same algorithm is reproduced here
// over the uniform Samples view. Keep the constants and scoring identical so
// AnalyzeAudio and AnalyzeAudioInt16 agree on tempo, beats and downbeats.
// ---------------------------------------------------------------------------
constexpr double kStreamingMaxEnvelopeSeconds = 1200.0;
constexpr double kStreamingMaxTempoSearchSeconds = 180.0;
constexpr double kStreamingLowBandHz = 150.0;

struct StreamingOnsetEnvelopes {
  std::vector<double> full;
  std::vector<double> low;
};

void StreamingNormalizeEnvelope(std::vector<double>& envelope, double frames_per_second) {
  if (envelope.empty()) return;
  const size_t radius = std::max<size_t>(2, static_cast<size_t>(frames_per_second * 0.35));
  std::vector<double> prefix(envelope.size() + 1, 0);
  for (size_t index = 0; index < envelope.size(); ++index) {
    prefix[index + 1] = prefix[index] + envelope[index];
  }
  for (size_t index = 0; index < envelope.size(); ++index) {
    const size_t left = index > radius ? index - radius : 0;
    const size_t right = std::min(envelope.size(), index + radius + 1);
    const double local_mean = (prefix[right] - prefix[left]) / std::max<size_t>(1, right - left);
    envelope[index] = std::max(0.0, envelope[index] - local_mean * 1.08);
  }

  const double peak = *std::max_element(envelope.begin(), envelope.end());
  if (peak > 0) {
    for (double& value : envelope) value = std::sqrt(value / peak);
  }
}

template <typename Samples>
StreamingOnsetEnvelopes StreamingOnsetEnvelope(
  const Samples& samples,
  double sample_rate,
  size_t frame_size,
  size_t hop_size
) {
  StreamingOnsetEnvelopes result;
  const size_t maximum_samples = std::min(
    samples.size(),
    static_cast<size_t>(sample_rate * kStreamingMaxEnvelopeSeconds)
  );
  if (maximum_samples < frame_size) return result;

  const size_t frame_count = 1 + (maximum_samples - frame_size) / hop_size;
  const size_t low_band_bins = std::min<size_t>(
    frame_size / 2,
    std::max<size_t>(2, static_cast<size_t>(kStreamingLowBandHz * frame_size / sample_rate))
  );
  result.full.assign(frame_count, 0);
  result.low.assign(frame_count, 0);
  std::vector<double> previous(frame_size / 2, 0);
  std::vector<std::complex<double>> spectrum(frame_size);
  std::vector<double> window(frame_size);
  for (size_t index = 0; index < frame_size; ++index) {
    window[index] = 0.5 - 0.5 * std::cos(2.0 * kPi * index / (frame_size - 1));
  }

  for (size_t frame = 0; frame < frame_count; ++frame) {
    const size_t start = frame * hop_size;
    for (size_t index = 0; index < frame_size; ++index) {
      spectrum[index] = std::complex<double>(samples[start + index] * window[index], 0);
    }
    Fft(spectrum);

    double flux = 0;
    double low_flux = 0;
    for (size_t bin = 1; bin < frame_size / 2; ++bin) {
      const double magnitude = std::log1p(std::abs(spectrum[bin]));
      const double rise = std::max(0.0, magnitude - previous[bin]);
      flux += rise;
      if (bin < low_band_bins) low_flux += rise;
      previous[bin] = magnitude;
    }
    result.full[frame] = flux;
    result.low[frame] = low_flux;
  }

  const double frames_per_second = sample_rate / hop_size;
  StreamingNormalizeEnvelope(result.full, frames_per_second);
  StreamingNormalizeEnvelope(result.low, frames_per_second);
  return result;
}

double StreamingCorrelation(const std::vector<double>& values, int lag, size_t limit) {
  const size_t length = std::min(limit, values.size());
  if (lag <= 0 || static_cast<size_t>(lag) >= length) return 0;
  double cross = 0;
  double left_energy = 0;
  double right_energy = 0;
  for (size_t index = lag; index < length; ++index) {
    const double left = values[index];
    const double right = values[index - lag];
    cross += left * right;
    left_energy += left * left;
    right_energy += right * right;
  }
  return cross / std::sqrt(std::max(1e-12, left_energy * right_energy));
}

double StreamingSampleEnvelope(const std::vector<double>& values, double position) {
  if (position < 0 || position >= values.size() - 1) return 0;
  const size_t left = static_cast<size_t>(position);
  const double fraction = position - left;
  return values[left] * (1.0 - fraction) + values[left + 1] * fraction;
}

double StreamingMetricalPrior(double bpm) {
  if (!(bpm > 0)) return 0;
  const double octaves = std::log2(bpm / 120.0) / 0.7;
  return std::exp(-0.5 * octaves * octaves);
}

template <typename Samples>
TempoResult AnalyzeTempoFromView(
  const Samples& samples,
  double sample_rate,
  double duration,
  double audible_start
) {
  TempoResult result;
  constexpr size_t frame_size = 512;
  constexpr size_t hop_size = 128;
  const auto envelopes = StreamingOnsetEnvelope(samples, sample_rate, frame_size, hop_size);
  const auto& envelope = envelopes.full;
  if (envelope.size() < 64) return result;

  const double frames_per_second = sample_rate / hop_size;
  const size_t search_limit = std::min(
    envelope.size(),
    static_cast<size_t>(frames_per_second * kStreamingMaxTempoSearchSeconds)
  );
  const int minimum_lag = std::max(2, static_cast<int>(std::floor(frames_per_second * 60.0 / 200.0)));
  const int maximum_lag = static_cast<int>(std::ceil(frames_per_second * 60.0 / 70.0));
  std::vector<double> scores(maximum_lag + 1, 0);
  int best_lag = minimum_lag;
  for (int lag = minimum_lag; lag <= maximum_lag; ++lag) {
    const double bpm = frames_per_second * 60.0 / lag;
    const double tempo_prior = std::exp(-std::pow((bpm - 118.0) / 75.0, 2.0));
    scores[lag] = StreamingCorrelation(envelope, lag, search_limit) +
      0.42 * StreamingCorrelation(envelope, lag * 2, search_limit) +
      0.08 * tempo_prior;
    if (scores[lag] > scores[best_lag]) best_lag = lag;
  }

  {
    double best_metrical = -1;
    int metrical_lag = best_lag;
    for (const double ratio : {0.5, 1.0, 2.0}) {
      const int candidate = static_cast<int>(std::lround(best_lag * ratio));
      if (candidate < minimum_lag || candidate > maximum_lag) continue;
      const double bpm = frames_per_second * 60.0 / candidate;
      const double score =
        StreamingCorrelation(envelope, candidate, search_limit) * StreamingMetricalPrior(bpm);
      if (score > best_metrical) {
        best_metrical = score;
        metrical_lag = candidate;
      }
    }
    best_lag = metrical_lag;
  }

  double refined_lag = best_lag;
  if (best_lag > minimum_lag && best_lag < maximum_lag) {
    const double left = StreamingCorrelation(envelope, best_lag - 1, search_limit);
    const double center = StreamingCorrelation(envelope, best_lag, search_limit);
    const double right = StreamingCorrelation(envelope, best_lag + 1, search_limit);
    const double denominator = left - 2.0 * center + right;
    if (std::abs(denominator) > 1e-9) {
      refined_lag += Clamp(0.5 * (left - right) / denominator, -0.5, 0.5);
    }
  }

  const auto estimate_phase = [&](double lag, size_t limit) {
    const int phase_count = std::max(1, static_cast<int>(std::round(lag)));
    const double end = static_cast<double>(std::min(limit, envelope.size()));
    double best_score = -1;
    int best = 0;
    for (int phase = 0; phase < phase_count; ++phase) {
      double score = 0;
      int count = 0;
      for (double position = phase; position < end; position += lag) {
        score += StreamingSampleEnvelope(envelope, position);
        ++count;
      }
      score /= std::max(1, count);
      if (score > best_score) {
        best_score = score;
        best = phase;
      }
    }
    return std::pair<int, double>{best, best_score};
  };

  constexpr double kPhaseSearchSeconds = 30.0;
  auto [best_phase, best_phase_score] = estimate_phase(
    refined_lag,
    static_cast<size_t>(frames_per_second * kPhaseSearchSeconds)
  );

  const auto anchor_first_beat = [&](int phase, double lag) {
    const double interval_seconds = lag / frames_per_second;
    double first = phase / frames_per_second;
    while (first + interval_seconds < audible_start - 0.15) first += interval_seconds;
    while (first > audible_start + interval_seconds) first -= interval_seconds;
    result.first_beat = std::max(0.0, first);
  };
  anchor_first_beat(best_phase, refined_lag);

  const double envelope_end = static_cast<double>(envelope.size()) - 1;
  const double last_frame = duration * frames_per_second;

  struct TrackedGrid {
    std::vector<double> beats;
    std::vector<double> intervals;
  };

  const auto track = [&](double start_lag) {
    TrackedGrid grid;
    const double search_radius = start_lag * 0.25;
    constexpr double kPhaseGain = 0.20;
    constexpr double kIntervalGain = 0.01;
    const double max_interval_drift = start_lag * 0.03;

    double position = result.first_beat * frames_per_second;
    double interval = start_lag;

    while (position <= last_frame + 1e-6) {
      grid.beats.push_back(std::max(0.0, position));
      const double predicted = position + interval;
      if (predicted > last_frame + 1e-6) break;

      if (predicted + search_radius < envelope_end) {
        double best_value = -1;
        double best_offset = 0;
        const int low = static_cast<int>(std::floor(predicted - search_radius));
        const int high = static_cast<int>(std::ceil(predicted + search_radius));
        for (int frame = std::max(0, low);
             frame <= high && frame < static_cast<int>(envelope.size()); ++frame) {
          if (envelope[frame] > best_value) {
            best_value = envelope[frame];
            best_offset = frame;
          }
        }
        if (best_value > 0.15) {
          const auto index = static_cast<size_t>(best_offset);
          if (index > 0 && index + 1 < envelope.size()) {
            const double left = envelope[index - 1];
            const double center = envelope[index];
            const double right = envelope[index + 1];
            const double denominator = left - 2.0 * center + right;
            if (std::abs(denominator) > 1e-9) {
              best_offset += Clamp(0.5 * (left - right) / denominator, -0.5, 0.5);
            }
          }
          const double error = best_offset - predicted;
          position = predicted + kPhaseGain * error;
          interval = Clamp(
            interval + kIntervalGain * error,
            start_lag - max_interval_drift,
            start_lag + max_interval_drift
          );
          grid.intervals.push_back(interval);
          continue;
        }
      }
      position = predicted;
    }
    return grid;
  };

  const auto learning = track(refined_lag);
  auto grid = learning;
  if (learning.intervals.size() >= 8) {
    auto sorted = learning.intervals;
    std::nth_element(sorted.begin(), sorted.begin() + sorted.size() / 2, sorted.end());
    const double locked = sorted[sorted.size() / 2];
    if (locked > 0) refined_lag = locked;
    const auto relocked = estimate_phase(refined_lag, envelope.size());
    best_phase = relocked.first;
    best_phase_score = relocked.second;
    anchor_first_beat(best_phase, refined_lag);
    grid = track(refined_lag);
  }
  result.beats.reserve(grid.beats.size());
  for (const double frame : grid.beats) result.beats.push_back(frame / frames_per_second);
  result.bpm = frames_per_second * 60.0 / refined_lag;
  result.beat_interval = 60.0 / result.bpm;

  int downbeat_offset = 0;
  double downbeat_score = -1;
  for (int offset = 0; offset < 4; ++offset) {
    double low_score = 0;
    double full_score = 0;
    int count = 0;
    for (size_t beat = offset; beat < result.beats.size() && beat < 256; beat += 4) {
      const double position_frames = result.beats[beat] * frames_per_second;
      low_score += StreamingSampleEnvelope(envelopes.low, position_frames);
      full_score += StreamingSampleEnvelope(envelope, position_frames);
      ++count;
    }
    const double score = (low_score + 0.4 * full_score) / std::max(1, count);
    if (score > downbeat_score) {
      downbeat_score = score;
      downbeat_offset = offset;
    }
  }
  for (size_t beat = downbeat_offset; beat < result.beats.size(); beat += 4) {
    result.downbeats.push_back(result.beats[beat]);
  }

  const double frame_centre_seconds = frame_size / (2.0 * sample_rate);
  result.first_beat += frame_centre_seconds;
  for (double& beat : result.beats) beat += frame_centre_seconds;
  for (double& beat : result.downbeats) beat += frame_centre_seconds;

  double runner_up = 0;
  for (int lag = minimum_lag; lag <= maximum_lag; ++lag) {
    if (std::abs(lag - best_lag) > 2) runner_up = std::max(runner_up, scores[lag]);
  }
  const double separation = (scores[best_lag] - runner_up) / std::max(0.05, scores[best_lag]);
  result.confidence = Clamp(
    0.35 * scores[best_lag] + 0.35 * best_phase_score + 0.3 * std::max(0.0, separation),
    0.0,
    1.0
  );
  if (!std::isfinite(result.bpm) || result.bpm < 60 || result.bpm > 220) return TempoResult{};
  return result;
}

template <typename Samples, typename TempoAnalyzer>
AnalysisResult AnalyzeAudioCore(
  const Samples& samples,
  double sample_rate,
  double supplied_duration,
  TempoAnalyzer&& analyze_tempo
) {
  AnalysisResult result;
  result.duration = supplied_duration > 0 ? supplied_duration : samples.size() / sample_rate;
  if (samples.size() == 0 || sample_rate < 1000 || result.duration <= 0) return result;
  const auto envelope = AnalyzeEnvelope(samples, sample_rate, result.duration);
  result.audible_start_time = envelope.audible_start;
  result.content_end_time = envelope.content_end;
  result.mix_out_time = FindMixOutTime(samples, sample_rate, result.duration, envelope);

  const auto tempo = analyze_tempo(samples, sample_rate, result.duration, envelope.audible_start);
  result.bpm = tempo.bpm;
  result.beat_interval = tempo.beat_interval;
  result.first_beat = tempo.first_beat;
  result.beat_confidence = tempo.confidence;
  result.beats = tempo.beats;
  result.downbeats = tempo.downbeats;
  DetectPickup(samples, sample_rate, envelope, result);

  double peak = 0;
  const size_t content_start = std::min(samples.size(), static_cast<size_t>(envelope.audible_start * sample_rate));
  const size_t content_end = std::min(samples.size(), static_cast<size_t>(envelope.content_end * sample_rate));
  for (size_t index = content_start; index < content_end; ++index) {
    peak = std::max(peak, std::abs(static_cast<double>(samples[index])));
  }
  result.loudness_lufs = IntegratedLufs(samples, sample_rate);
  result.peak_dbfs = ToDb(peak);
  result.dynamic_range_db = Clamp(
    ToDb(Percentile(envelope.levels, 0.95)) - ToDb(Percentile(envelope.levels, 0.2)),
    0,
    70
  );

  const size_t curve_stride = std::max<size_t>(1, (envelope.levels.size() + 239) / 240);
  for (size_t index = 0; index < envelope.levels.size(); index += curve_stride) {
    const double time = index * envelope.window_seconds;
    const double norm = Clamp(envelope.levels[index] / std::max(1e-6, envelope.reference), 0, 1.5);
    result.energy_curve.push_back({time, norm});
    result.mid_energy_curve.push_back({time, norm * 1.0});
    result.high_energy_curve.push_back({time, norm * 0.7});
  }
  std::vector<EnergyPoint> low_frames;
  std::vector<EnergyPoint> vocal_frames;
  AnalyzeKeyAndTimbre(
    samples,
    sample_rate,
    envelope.audible_start,
    envelope.content_end,
    result,
    low_frames,
    vocal_frames
  );
  std::vector<double> low_values;
  low_values.reserve(low_frames.size());
  for (const EnergyPoint& frame : low_frames) low_values.push_back(frame.energy);
  const double low_reference = Percentile(std::move(low_values), 0.85);
  size_t low_cursor = 0;
  for (const EnergyPoint& point : result.energy_curve) {
    while (low_cursor + 1 < low_frames.size() &&
           std::abs(low_frames[low_cursor + 1].time - point.time) <
             std::abs(low_frames[low_cursor].time - point.time)) {
      ++low_cursor;
    }
    const double energy = low_frames.empty() || point.energy <= 0.1 || low_reference <= 1e-9
      ? 0.0
      : Clamp(low_frames[low_cursor].energy / low_reference, 0, 1.5);
    result.low_energy_curve.push_back({point.time, energy});
  }
  size_t frame_cursor = 0;
  for (const EnergyPoint& point : result.energy_curve) {
    while (frame_cursor + 1 < vocal_frames.size() &&
           std::abs(vocal_frames[frame_cursor + 1].time - point.time) <
             std::abs(vocal_frames[frame_cursor].time - point.time)) {
      ++frame_cursor;
    }
    const double probability = vocal_frames.empty()
      ? result.vocal_probability
      : vocal_frames[frame_cursor].energy;
    result.vocal_activity_mask.push_back(
      Clamp(probability * (point.energy > 0.25 ? 1.0 : 0.3), 0, 1)
    );
  }
  BuildStructure(envelope, result);
  return result;
}

}  // namespace

// Orchestrates independent envelope, tempo, level, spectral, and structure
// stages. Every temporary and returned allocation is owned by this call.
AnalysisResult AnalyzeAudio(
  const std::vector<float>& samples,
  double sample_rate,
  double supplied_duration
) {
  const FloatPcmView view{samples.data(), samples.size()};
  return AnalyzeAudioCore(
    view,
    sample_rate,
    supplied_duration,
    [&samples](const FloatPcmView&, double rate, double duration, double audible_start) {
      return AnalyzeTempo(samples, rate, duration, audible_start);
    }
  );
}

AnalysisResult AnalyzeAudioInt16(
  const int16_t* samples,
  size_t count,
  double sample_rate,
  double supplied_duration
) {
  const Int16PcmView view{samples, samples ? count : 0};
  return AnalyzeAudioCore(
    view,
    sample_rate,
    supplied_duration,
    [](const Int16PcmView& source, double rate, double duration, double audible_start) {
      return AnalyzeTempoFromView(source, rate, duration, audible_start);
    }
  );
}

}  // namespace bitchord::smart
