/*
 * Ported from Orchard (https://github.com/SFG5453/Orchard), whose native mel
 * front end this file is adapted from almost unchanged.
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

#include "mel_spectrogram.h"

#include <algorithm>
#include <cmath>
#include <vector>

#include "analysis_fft.h"

namespace bitchord::smart {
namespace {

constexpr double kMinHz = 30.0;
constexpr double kMaxHz = 11000.0;
// The model was trained on log1p(1000 * magnitude); the multiplier is what
// spreads quiet detail across the network's useful input range, so it is
// part of the model contract rather than a taste setting.
constexpr float kLogMultiplier = 1000.0f;
constexpr float kAmplitudeFloor = 1e-10f;

// Slaney mel scale: linear below 1 kHz, logarithmic above. This is the
// variant torchaudio uses by default, and it is not interchangeable with
// the HTK formula -- picking the wrong one silently shifts every filter.
double HzToMel(double hz) {
  constexpr double f_sp = 200.0 / 3.0;
  constexpr double min_log_hz = 1000.0;
  const double min_log_mel = min_log_hz / f_sp;
  const double logstep = std::log(6.4) / 27.0;
  if (hz >= min_log_hz) return min_log_mel + std::log(hz / min_log_hz) / logstep;
  return hz / f_sp;
}

double MelToHz(double mel) {
  constexpr double f_sp = 200.0 / 3.0;
  constexpr double min_log_hz = 1000.0;
  const double min_log_mel = min_log_hz / f_sp;
  const double logstep = std::log(6.4) / 27.0;
  if (mel >= min_log_mel) return min_log_hz * std::exp(logstep * (mel - min_log_mel));
  return f_sp * mel;
}

// One triangular mel filter, stored as the run of FFT bins it actually
// covers.
//
// Sparse rather than a dense [bins][mels] matrix on purpose: a triangle
// spans a handful of bins, so the dense form is 98% zeros and costs
// 513 x 128 multiplies per frame -- around 800 million for a four-minute
// track, several seconds of pure zero-multiplying. Storing the run makes
// the same work about 1,000 multiplies per frame.
struct MelFilter {
  size_t first_bin = 0;
  std::vector<float> weights;
};

// Triangular filters, deliberately *not* area-normalized: torchaudio's
// `norm=None` default leaves the triangles at unit peak, and the model was
// trained on that. Slaney-normalizing here would scale every band by its
// own width and quietly change the input distribution.
std::vector<MelFilter> MelFilterbank(double sample_rate) {
  const size_t bins = kBeatSpectrogramFft / 2 + 1;
  const double mel_min = HzToMel(kMinHz);
  const double mel_max = HzToMel(kMaxHz);

  std::vector<double> edges(kBeatSpectrogramMels + 2);
  for (size_t index = 0; index < edges.size(); ++index) {
    edges[index] = MelToHz(
      mel_min + (mel_max - mel_min) * static_cast<double>(index) / (kBeatSpectrogramMels + 1)
    );
  }

  std::vector<MelFilter> filters(kBeatSpectrogramMels);
  for (size_t mel = 0; mel < kBeatSpectrogramMels; ++mel) {
    const double left = edges[mel];
    const double centre = edges[mel + 1];
    const double right = edges[mel + 2];
    // The triangle is non-zero strictly between its outer edges.
    const auto to_bin = [&](double hz) {
      return hz * kBeatSpectrogramFft / sample_rate;
    };
    const size_t first = static_cast<size_t>(std::max(0.0, std::floor(to_bin(left))));
    const size_t last = std::min(bins - 1, static_cast<size_t>(std::ceil(to_bin(right))));
    if (last < first) continue;

    MelFilter filter;
    filter.first_bin = first;
    filter.weights.reserve(last - first + 1);
    for (size_t bin = first; bin <= last; ++bin) {
      const double hz = static_cast<double>(bin) * sample_rate / kBeatSpectrogramFft;
      const double rising = centre > left ? (hz - left) / (centre - left) : 0.0;
      const double falling = right > centre ? (right - hz) / (right - centre) : 0.0;
      filter.weights.push_back(static_cast<float>(std::max(0.0, std::min(rising, falling))));
    }
    filters[mel] = std::move(filter);
  }
  return filters;
}

}  // namespace

BeatSpectrogram ComputeBeatSpectrogram(
  const std::vector<float>& samples,
  double sample_rate
) {
  if (!std::isfinite(sample_rate) || std::abs(sample_rate - kBeatSpectrogramSampleRate) > 1.0) return {};

  // torchaudio stft(center=True, pad_mode="reflect"): frame f is centered
  // on sample f * hop, and frame count includes the reflected tail.
  constexpr int n = kBeatSpectrogramFft;
  constexpr int half = n / 2;
  if (samples.size() <= half + 1) return {};
  const size_t frames = samples.size() / kBeatSpectrogramHop + 1;

  // Periodic Hann, not the symmetric window the structure front ends use.
  static const auto window = dsp::HannWindow(n, true);
  static const auto model_filters = MelFilterbank(kBeatSpectrogramSampleRate);
  const auto rate_filters = sample_rate == kBeatSpectrogramSampleRate ? std::vector<MelFilter>{}
                                                                    : MelFilterbank(sample_rate);
  const auto& filters = rate_filters.empty() ? model_filters : rate_filters;
  // Under the model's normalized=True convention: 1/sqrt(1024).
  constexpr float normalization = 1.0f / 32.0f;

  // Same inclusive nearest-bin bounds and power fraction as VocalPhraseTracker,
  // but on the actual model frame (centered 1024 samples, not a 512-sample
  // look-ahead). DC/Nyquist belong to the mel magnitude, not the band fraction.
  const double bin_hz = sample_rate / n;
  const int lo_bin = static_cast<int>(std::lround(250.0 / bin_hz));
  const int hi_bin = static_cast<int>(std::lround(4000.0 / bin_hz));
  BeatSpectrogram result;
  result.frames = frames;
  result.values.resize(frames * kBeatSpectrogramMels);
  result.mid_band_rms_db.resize(frames);
  dsp::RealFft fft(n);
  float magnitude[half + 1];
  for (size_t frame = 0; frame < frames; ++frame) {
    const auto start = static_cast<std::ptrdiff_t>(frame * kBeatSpectrogramHop) - half;
    float* const input = fft.Input();
    double square = 0.0;
    if (start >= 0 && static_cast<size_t>(start) + n <= samples.size()) {
      const float* source = samples.data() + start;
      dsp::FillWindow(input, source, window);
      for (int i = 0; i < n; ++i) square += static_cast<double>(source[i]) * source[i];
    } else {
      for (int i = 0; i < n; ++i) {
        const float v = samples[dsp::ReflectedIndex(start + i, samples.size())];
        input[i] = v * window[i];
        square += static_cast<double>(v) * v;
      }
    }
    fft.Forward();
    const float* const freq = fft.Packed();
    magnitude[0] = std::abs(freq[0]) * normalization;
    magnitude[half] = std::abs(freq[1]) * normalization;
    double power = 0.0;
    double mid_power = 0.0;
    for (int bin = 1; bin < half; ++bin) {
      const float re = freq[2 * bin], im = freq[2 * bin + 1];
      const float p = re * re + im * im;
      magnitude[bin] = std::sqrt(p) * normalization;
      power += p;
      if (bin >= lo_bin && bin <= hi_bin) mid_power += p;
    }
    const double mid_rms = power > 0.0 ? std::sqrt((square / n) * (mid_power / power)) : 0.0;
    result.mid_band_rms_db[frame] = static_cast<float>(20.0 * std::log10(mid_rms + 1e-9));

    float* row = result.values.data() + frame * kBeatSpectrogramMels;
    for (size_t mel = 0; mel < kBeatSpectrogramMels; ++mel) {
      const auto& filter = filters[mel];
      float energy = 0.0f;
      for (size_t offset = 0; offset < filter.weights.size(); ++offset) {
        energy += magnitude[filter.first_bin + offset] * filter.weights[offset];
      }
      row[mel] = std::log1p(kLogMultiplier * std::max(energy, kAmplitudeFloor));
    }
  }
  return result;
}

}  // namespace bitchord::smart
