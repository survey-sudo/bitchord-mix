/*
 * Ported from Orchard (https://github.com/SFG5453/Orchard), whose native STFT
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

#include "vocal_spectrogram.h"

#include <algorithm>
#include <cmath>
#include <vector>

#include "analysis_fft.h"

namespace bitchord::smart {
namespace {

// Periodic torch.hann_window(n_fft), shared by analysis and synthesis.
const std::vector<float>& VocalWindow() {
  static const auto window = dsp::HannWindow(kVocalSpectrogramFft, true);
  return window;
}

void ForwardVocalFrame(dsp::RealFft& fft, const std::vector<float>& samples, size_t frame) {
  const auto& window = VocalWindow();
  const auto start = static_cast<std::ptrdiff_t>(frame * kVocalSpectrogramHop) -
      static_cast<std::ptrdiff_t>(kVocalSpectrogramFft / 2);
  float* input = fft.Input();
  if (start >= 0 && static_cast<size_t>(start) + kVocalSpectrogramFft <= samples.size()) {
    dsp::FillWindow(input, samples.data() + start, window);
  } else {
    for (int i = 0; i < static_cast<int>(kVocalSpectrogramFft); ++i) {
      input[i] = samples[dsp::ReflectedIndex(start + i, samples.size())] * window[i];
    }
  }
  fft.Forward();
}

float Magnitude(const dsp::RealFft& fft, int bin) {
  const float re = fft.Real(bin), im = fft.Imag(bin);
  return std::sqrt(re * re + im * im);
}

}  // namespace

VocalSpectrogram ComputeVocalSpectrogram(
  const std::vector<std::vector<float>>& channels,
  double sample_rate
) {
  VocalSpectrogram result;
  if (!std::isfinite(sample_rate) || std::abs(sample_rate - kVocalSpectrogramSampleRate) > 1.0) return result;
  if (channels.size() != kVocalSpectrogramChannels) return result;
  const size_t input_length = channels.front().size();
  if (channels[1].size() != input_length) return result;

  // torch.stft(center=True, pad_mode="reflect") centres frame f on sample
  // f * hop, matching the mel front end's identical padding.
  const size_t pad = kVocalSpectrogramFft / 2;
  if (input_length <= pad + 1) return result;

  const size_t frames = input_length / kVocalSpectrogramHop + 1;
  result.frames = frames;
  result.values.resize(kVocalSpectrogramChannels * frames * kVocalSpectrogramBins);

  dsp::RealFft fft(kVocalSpectrogramFft);
  for (size_t channel = 0; channel < kVocalSpectrogramChannels; ++channel) {
    for (size_t frame = 0; frame < frames; ++frame) {
      ForwardVocalFrame(fft, channels[channel], frame);

      // torch.stft is called with normalized=False: the raw DFT magnitude,
      // with no additional 1/sqrt(win_length) scaling. That is the one
      // difference from the Beat This mel front end's `normalized=True`
      // convention, and getting it backwards would feed the model a
      // spectrogram scaled by sqrt(4096) ~= 64x too loud.
      //
      // Written bin-major (stride `frames` apart) rather than contiguously,
      // to land directly in the [channel][bin][frame] layout the ONNX tensor
      // needs; the FFT still produces one whole frame's bins at a time, only
      // where each one is stored differs.
      const size_t channel_base = channel * kVocalSpectrogramBins * frames;
      for (size_t bin = 0; bin < kVocalSpectrogramBins; ++bin) {
        result.values[channel_base + bin * frames + frame] = Magnitude(fft, static_cast<int>(bin));
      }
    }
  }
  return result;
}

bool SeparateVocalWindow(
  const std::vector<float>& left,
  const std::vector<float>& right,
  double sample_rate,
  const std::vector<float>& target_mag_bin_major,
  size_t target_frames,
  bool keep_vocals,
  std::vector<float>& out_left,
  std::vector<float>& out_right
) {
  out_left.clear();
  out_right.clear();
  if (!std::isfinite(sample_rate) || std::abs(sample_rate - kVocalSpectrogramSampleRate) > 1.0) return false;
  const size_t input_length = left.size();
  if (right.size() != input_length) return false;
  if (target_frames == 0) return false;
  constexpr size_t rows = kVocalSpectrogramChannels * kVocalSpectrogramBins;
  if (target_mag_bin_major.size() % rows != 0 || target_mag_bin_major.size() / rows != target_frames) return false;
  const size_t pad = kVocalSpectrogramFft / 2;
  if (input_length <= pad + 1) return false;
  const auto& window = VocalWindow();
  constexpr size_t n = kVocalSpectrogramFft;
  dsp::RealFft fft(n);
  out_left.resize(input_length);
  out_right.resize(input_length);
  std::vector<double> ola(input_length + 2 * pad);
  std::vector<double> win_sq(input_length + 2 * pad);
  const size_t frames = input_length / kVocalSpectrogramHop + 1;
  const size_t capped = std::min(frames, target_frames);
  for (size_t channel = 0; channel < kVocalSpectrogramChannels; ++channel) {
    const auto& source = channel == 0 ? left : right;
    for (size_t frame = 0; frame < capped; ++frame) {
      const size_t start = frame * kVocalSpectrogramHop;
      ForwardVocalFrame(fft, source, frame);
      for (size_t bin = 0; bin < kVocalSpectrogramBins; ++bin) {
        const double mix_mag = Magnitude(fft, static_cast<int>(bin));
        const double voc_mag = static_cast<double>(
          target_mag_bin_major[(channel * kVocalSpectrogramBins + bin) * target_frames + frame]);
        double r = 0.0;
        if (mix_mag > 1e-6) {
          r = voc_mag / mix_mag;
          r = std::clamp(r, 0.0, 1.0);
        }
        const double w = (r * r) / (r * r + (1.0 - r) * (1.0 - r) + 1e-8);
        const double mask = keep_vocals ? w : (1.0 - w);
        fft.ScaleBin(static_cast<int>(bin), static_cast<float>(mask));
      }
      fft.Inverse();  // PFFFT already supplies the negative-frequency conjugates.
      for (size_t index = 0; index < n; ++index) {
        const size_t pos = start + index;
        ola[pos] += static_cast<double>(fft.Input()[index]) * window[index] / n;
        if (channel == 0) win_sq[pos] += static_cast<double>(window[index]) * window[index];
      }
    }
    auto& dst = channel == 0 ? out_left : out_right;
    for (size_t index = 0; index < input_length; ++index) {
      const double denom = std::max(1e-6, win_sq[pad + index]);
      dst[index] = static_cast<float>(ola[pad + index] / denom);
    }
    std::fill(ola.begin(), ola.end(), 0.0);
  }
  return true;
}

}  // namespace bitchord::smart
