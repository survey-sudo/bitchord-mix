#include "section_features.h"

#include <algorithm>
#include <array>
#include <cmath>

#include "analysis_fft.h"

namespace bitchord::smart {
namespace {

constexpr int kFft = 2048;
constexpr size_t kHop = 1024;

double MelToHz(double mel) {
  constexpr double step = 200.0 / 3.0;
  constexpr double knee = 1000.0 / step;
  return mel < knee ? mel * step : 1000.0 * std::exp(std::log(6.4) / 27.0 * (mel - knee));
}

struct Band {
  int first = 0;
  std::vector<float> weights;
};

std::vector<Band> Bands() {
  constexpr double top = kSectionSampleRate / 2;
  const double top_mel = 15.0 + std::log(top / 1000.0) / (std::log(6.4) / 27.0);
  std::vector<double> edge(kSectionMels + 2);
  for (size_t i = 0; i < edge.size(); ++i) edge[i] = MelToHz(top_mel * i / (edge.size() - 1));
  std::vector<Band> bands(kSectionMels);
  for (size_t m = 0; m < kSectionMels; ++m) {
    bool open = false;
    for (int bin = 0; bin <= kFft / 2; ++bin) {
      const double hz = bin * kSectionSampleRate / kFft;
      const double up = (hz - edge[m]) / (edge[m + 1] - edge[m]);
      const double down = (edge[m + 2] - hz) / (edge[m + 2] - edge[m + 1]);
      const double weight = std::min(up, down);
      if (weight <= 0) {
        if (open) break;
        continue;
      }
      if (!open) bands[m].first = bin;
      open = true;
      bands[m].weights.push_back(static_cast<float>(weight * 2.0 / (edge[m + 2] - edge[m])));
    }
  }
  return bands;
}

}  // namespace

template <typename SampleAt>
std::vector<float> SectionFeaturesImpl(SampleAt sample_at, size_t size, double sample_rate,
                                       const std::vector<double>& beats) {
  if (std::abs(sample_rate - kSectionSampleRate) > 1.0 || size < kFft || beats.size() < 2) return {};
  static const auto window = dsp::HannWindow(kFft, true);
  static const auto bands = Bands();
  const size_t frames = size / kHop + 1;

  const size_t count = beats.size();
  std::vector<double> gaps(count - 1);
  for (size_t i = 0; i + 1 < count; ++i) gaps[i] = beats[i + 1] - beats[i];
  std::sort(gaps.begin(), gaps.end());
  const double typical = (gaps[(gaps.size() - 1) / 2] + gaps[gaps.size() / 2]) / 2;
  const auto frame_at = [](double seconds) {
    return static_cast<long long>(std::nearbyint(seconds * kSectionSampleRate / kHop));
  };
  // Each half-beat only reads the cumulative spectrum at its two boundaries.
  // Keep the starting sum in the result row itself, then replace it with the
  // mean at the end. Rounding and clamping can make intervals overlap.
  struct Boundary {
    size_t frame, offset, width;  // width == 0 marks a start
  };
  std::vector<Boundary> boundaries;
  boundaries.reserve(4 * count);
  const auto last = static_cast<long long>(frames);
  for (size_t b = 0; b < count; ++b) {
    const double from = beats[b], to = b + 1 < count ? beats[b + 1] : beats[b] + typical;
    const double edge[3] = {from, (from + to) / 2, to};
    for (size_t half = 0; half < 2; ++half) {
      const auto raw = frame_at(edge[half]);
      const auto a = std::clamp(raw, 0LL, last - 1);
      const auto z = std::max(std::clamp(std::max(frame_at(edge[half + 1]), raw + 1), 1LL, last), a + 1);
      const size_t offset = b * kSectionWidth + half * kSectionMels;
      boundaries.push_back({static_cast<size_t>(a), offset, 0});
      boundaries.push_back({static_cast<size_t>(z), offset, static_cast<size_t>(z - a)});
    }
  }
  std::sort(boundaries.begin(), boundaries.end(), [](const Boundary& a, const Boundary& b) {
    return a.frame < b.frame;
  });

  std::array<double, kSectionMels> sums{};
  std::vector<double> mean(count * kSectionWidth);
  dsp::RealFft fft(kFft);
  std::vector<float> power(kFft / 2 + 1);
  auto next = boundaries.begin();
  for (size_t frame = 0; frame <= frames; ++frame) {
    while (next != boundaries.end() && next->frame == frame) {
      double* row = mean.data() + next->offset;
      if (next->width == 0) {
        std::copy(sums.begin(), sums.end(), row);
      } else {
        for (size_t m = 0; m < kSectionMels; ++m) row[m] = (sums[m] - row[m]) / next->width;
      }
      ++next;
    }
    if (next == boundaries.end()) break;
    const auto start = static_cast<std::ptrdiff_t>(frame * kHop) - kFft / 2;
    float* const input = fft.Input();
    for (int i = 0; i < kFft; ++i) {
      const auto at = start + i;
      input[i] = at >= 0 && at < static_cast<std::ptrdiff_t>(size) ? sample_at(static_cast<size_t>(at)) * window[i] : 0.0f;
    }
    fft.Forward();
    for (int bin = 0; bin <= kFft / 2; ++bin) {
      const float re = fft.Real(bin), im = fft.Imag(bin);
      power[bin] = re * re + im * im;
    }
    for (size_t m = 0; m < kSectionMels; ++m) {
      double sum = 0;
      for (size_t i = 0; i < bands[m].weights.size(); ++i) sum += bands[m].weights[i] * power[bands[m].first + i];
      sums[m] += sum;
    }
  }

  std::vector<double> loud(count);
  for (size_t b = 0; b < count; ++b) {
    for (size_t i = 0; i < kSectionWidth; ++i) loud[b] += mean[b * kSectionWidth + i];
  }
  std::sort(loud.begin(), loud.end());
  const double at = 0.9 * static_cast<double>(count - 1);
  const size_t low = static_cast<size_t>(at), high = std::min(low + 1, count - 1);
  const double level = (loud[low] + (loud[high] - loud[low]) * (at - low)) / kSectionWidth + 1e-9;
  std::vector<float> out(mean.size());
  for (size_t i = 0; i < mean.size(); ++i) {
    out[i] = static_cast<float>(std::clamp(10.0 * std::log10(mean[i] / level + 1e-8), -60.0, 20.0) / 20.0);
  }
  return out;
}

std::vector<float> SectionFeatures(const float* samples, size_t size, double sample_rate,
                                   const std::vector<double>& beats) {
  if (!samples) return {};
  return SectionFeaturesImpl([samples](size_t i) { return samples[i]; }, size, sample_rate, beats);
}

std::vector<float> SectionFeaturesInt16(const int16_t* samples, size_t size, double sample_rate,
                                        const std::vector<double>& beats) {
  if (!samples) return {};
  constexpr float kScale = 1.0f / 32768.0f;
  return SectionFeaturesImpl(
      [samples](size_t i) { return static_cast<float>(samples[i]) * kScale; },
      size, sample_rate, beats);
}

}  // namespace bitchord::smart
