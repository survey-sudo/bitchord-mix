#include "structure_frames.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <memory>

#include "analysis_fft.h"

namespace bitchord::smart {
namespace {

constexpr int kRate = 22'050;
constexpr int kLegacySize = 2048;
constexpr int kLegacyHop = 512;
constexpr int kChroma = 12;

// Both structure front ends use HTK mel (unlike the Beat This! Slaney bank),
// but their band limits, logs, DCT order, and chroma weighting differ.
double ToMel(double hz) { return 2595.0 * std::log(1.0 + hz / 700.0) / std::log(10.0); }
double ToHz(double mel) { return 700.0 * (std::exp(mel * std::log(10.0) / 2595.0) - 1.0); }

template<typename T>
struct Filter {
  int first;
  std::vector<T> weights;
};

template<typename T, int Bands, int Coefficients>
class Shape {
 public:
  Shape(int n, int rate, double mel_low, double mel_high, int first_coefficient,
        double chroma_low, double chroma_high)
      : pc_(n / 2, -1), power_(n / 2) {
    const double bin_hz = static_cast<double>(rate) / n;
    const double lo = ToMel(mel_low), hi = ToMel(mel_high);
    std::array<double, Bands + 2> points{};
    for (int m = 0; m < Bands + 2; ++m) {
      const double hz = ToHz(lo + (hi - lo) * m / (Bands + 1));
      // Match the operation order of the two Kotlin filterbanks.
      points[m] = first_coefficient == 0 ? hz * n / rate : hz / bin_hz;
    }
    for (int m = 0; m < Bands; ++m) {
      const double left = points[m], center = points[m + 1], right = points[m + 2];
      auto& filter = bank_[m];
      filter.first = std::max(0, static_cast<int>(std::ceil(left)));
      const int end = std::min(n / 2 - 1, static_cast<int>(right));
      for (int k = filter.first; k <= end; ++k) {
        const double weight = k < center ? (k - left) / std::max(1e-9, center - left)
                                         : (right - k) / std::max(1e-9, right - center);
        filter.weights.push_back(static_cast<T>(std::max(0.0, weight)));
      }
    }
    for (int k = 1; k < n / 2; ++k) {
      const double hz = k * bin_hz;
      if (hz < chroma_low || hz > chroma_high) continue;
      const int note = static_cast<int>(std::floor(69.0 + 12.0 * std::log(hz / 440.0) / std::log(2.0) + 0.5));
      pc_[k] = (note % kChroma + kChroma) % kChroma;
    }
    for (int q = 0; q < Coefficients; ++q) {
      for (int m = 0; m < Bands; ++m) {
        dct_[q][m] = std::cos(dsp::kPi * (q + first_coefficient) * (m + 0.5) / Bands);
      }
    }
  }

  void Power(const float* spectrum) {
    // Both Kotlin paths include DC power and omit Nyquist, even though the
    // ordered real transform packs those two coefficients next to each other.
    power_[0] = static_cast<T>(spectrum[0]) * spectrum[0];
    for (size_t k = 1; k < power_.size(); ++k) {
      const T re = spectrum[2 * k], im = spectrum[2 * k + 1];
      power_[k] = re * re + im * im;
    }
  }

  template<typename Out>
  T MelAndMfcc(double floor, Out* mfcc) {
    std::array<T, Bands> log_mel{};
    T flux = 0;
    for (int m = 0; m < Bands; ++m) {
      const auto& filter = bank_[m];
      double e = 0.0;
      for (size_t k = 0; k < filter.weights.size(); ++k) {
        e += filter.weights[k] * power_[filter.first + k];
      }
      log_mel[m] = static_cast<T>(std::log(floor + e));
      if (have_prev_) flux += std::max(T(0), log_mel[m] - prev_mel_[m]);
    }
    for (int q = 0; q < Coefficients; ++q) {
      double sum = 0.0;
      for (int m = 0; m < Bands; ++m) sum += dct_[q][m] * log_mel[m];
      mfcc[q] = static_cast<float>(sum);
    }
    prev_mel_ = log_mel;
    have_prev_ = true;
    return flux;
  }

  template<bool Magnitude>
  std::array<float, kChroma> Chroma() const {
    std::array<float, kChroma> out{};
    for (size_t k = 1; k < power_.size(); ++k) {
      if (pc_[k] < 0) continue;
      out[pc_[k]] += static_cast<float>(Magnitude ? std::sqrt(power_[k]) : power_[k]);
    }
    return out;
  }

  const std::vector<T>& Powers() const { return power_; }

 private:
  std::array<Filter<T>, Bands> bank_{};
  std::array<std::array<double, Bands>, Coefficients> dct_{};
  std::array<T, Bands> prev_mel_{};
  bool have_prev_ = false;
  std::vector<int> pc_;
  std::vector<T> power_;
};

void LegacyFrame(Shape<float, 40, 13>& shape, const float* pcm, const float* fft, float* out) {
  shape.Power(fft);
  const auto& power = shape.Powers();
  constexpr double bin_hz = static_cast<double>(kRate) / kLegacySize;
  constexpr int lo = static_cast<int>(30.0 / bin_hz) + 1;
  constexpr int hi = static_cast<int>(150.0 / bin_hz);
  double total = 0.0, low = 0.0, square = 0.0;
  for (float bin : power) total += bin;
  for (int k = lo; k <= hi; ++k) low += power[k];
  for (int i = 0; i < kLegacySize; ++i) square += static_cast<double>(pcm[i]) * pcm[i];
  const double mean = square / kLegacySize;
  const float rms = mean <= 1e-8 ? -80.0f : static_cast<float>(10.0 * std::log(mean) / std::log(10.0));
  if (rms >= -50.0f) {
    const auto chroma = shape.Chroma<false>();
    double norm = 0.0;
    for (float v : chroma) norm += v * v;
    const float scale = std::max(static_cast<float>(std::sqrt(norm)), 1e-6f);
    for (int k = 0; k < kChroma; ++k) out[13 + k] = chroma[k] / scale;
  }
  out[25] = rms;
  out[26] = total > 0.0 ? static_cast<float>(low / total) : 0.0f;
  out[27] = shape.MelAndMfcc(1e-6, out) / 12.0f;
}

class V2Frames {
 public:
  explicit V2Frames(int n, int rate)
      : shape_(n, rate, 40.0, std::min(7000.0, 0.45 * rate), 1, 60.0, 2100.0) {
    const double bin_hz = static_cast<double>(rate) / n;
    lo_a_ = std::max(1, static_cast<int>(std::ceil(30.0 / bin_hz)));
    lo_b_ = std::max(lo_a_ + 1, static_cast<int>(150.0 / bin_hz));
    hi_a_ = std::min(n / 2 - 1, static_cast<int>(2500.0 / bin_hz));
    hi_b_ = std::max(hi_a_ + 1, std::min(n / 2, static_cast<int>(std::min(8000.0, 0.47 * rate) / bin_hz)));
  }

  void Frame(const float* fft, double* out) {
    shape_.Power(fft);
    const auto& power = shape_.Powers();
    double total = 0.0, low = 0.0, high = 0.0;
    for (double bin : power) total += bin;
    for (int k = lo_a_; k < std::min(lo_b_, static_cast<int>(power.size())); ++k) low += power[k];
    for (int k = hi_a_; k < hi_b_; ++k) high += power[k];
    out[0] = total;
    out[1] = low;
    out[2] = high;
    out[3] = shape_.MelAndMfcc(1e-9, out + 5);
    const double log_low = std::log(1e-9 + low);
    out[4] = have_prev_ ? std::max(0.0, log_low - prev_low_) : 0.0;
    prev_low_ = log_low;
    have_prev_ = true;
    const auto chroma = shape_.Chroma<true>();
    std::copy(chroma.begin(), chroma.end(), out + 17);
  }

 private:
  Shape<double, 24, 12> shape_;
  int lo_a_, lo_b_, hi_a_, hi_b_;
  double prev_low_ = 0.0;
  bool have_prev_ = false;
};

size_t Count(size_t samples, int n, int hop) {
  return samples < static_cast<size_t>(n) ? 0 : 1 + (samples - n) / hop;
}

}  // namespace

StructureFrames ComputeStructureFrames(const float* pcm, size_t samples, int rate, bool include_v2) {
  if (!pcm || samples == 0 || rate <= 0) return {};
  // vc80 uses linear interpolation to 22.05 kHz. V2 uses the source rate
  // (box-decimated above 24 kHz when it can drop an integer factor).
  const auto legacy_samples = rate == kRate ? samples : std::max<uint64_t>(1, uint64_t(samples) * kRate / rate);
  const size_t legacy_count = Count(legacy_samples, kLegacySize, kLegacyHop);
  std::vector<float> linear(rate != kRate && legacy_count ? kLegacySize : 0);
  const double ratio = static_cast<double>(rate) / kRate;

  const int factor = rate > 24'000 ? std::max(1, rate / kRate) : 1;
  const int v2_rate = rate / factor;
  const int v2_size = v2_rate <= 16'000 ? 1024 : 2048;
  const int v2_hop = v2_size / 2;
  const size_t v2_count = include_v2 ? Count(samples / factor, v2_size, v2_hop) : 0;
  const bool share = rate == kRate && v2_count > 0;  // V2 hop is twice vc80 hop on the same PCM.
  const float* v2_source = pcm;
  std::vector<float> boxed;
  if (v2_count > 0 && factor > 1) {
    boxed.resize(samples / factor);
    for (size_t i = 0; i < boxed.size(); ++i) {
      float sum = 0.0f;
      for (int k = 0; k < factor; ++k) sum += pcm[i * factor + k];
      boxed[i] = sum / factor;
    }
    v2_source = boxed.data();
  }

  StructureFrames out;
  out.legacy.resize(legacy_count * 28);
  out.v2.resize(v2_count * 29);
  const auto legacy = legacy_count ? std::make_unique<Shape<float, 40, 13>>(
      kLegacySize, kRate, 30.0, 8000.0, 0, 65.0, 2093.0) : nullptr;
  const auto v2 = v2_count ? std::make_unique<V2Frames>(v2_size, v2_rate) : nullptr;
  const auto fft = legacy_count ? std::make_unique<dsp::RealFft>(kLegacySize) : nullptr;
  const auto v2_fft = v2_count && !share ? std::make_unique<dsp::RealFft>(v2_size) : nullptr;
  static const auto window = dsp::HannWindow(kLegacySize, false);
  static const auto short_window = dsp::HannWindow(1024, false);
  const auto& v2_window = v2_size == kLegacySize ? window : short_window;

  // Visit the two timelines in order in one native invocation. Only when
  // the time-domain windows coincide can the two feature sets use one FFT.
  size_t a = 0, b = 0;
  while (a < legacy_count || b < v2_count) {
    if (a < legacy_count && (b == v2_count ||
        uint64_t(a) * kLegacyHop * v2_rate <= uint64_t(b) * v2_hop * kRate)) {
      const size_t start = a * kLegacyHop;
      const float* source;
      if (rate == kRate) {
        source = pcm + start;
      } else {
        // Retain the overlap. Absolute positions preserve the original interpolation
        // without allocating a second whole song (40 MiB for eight minutes).
        if (start) std::copy(linear.begin() + kLegacyHop, linear.end(), linear.begin());
        for (size_t i = start ? kLegacySize - kLegacyHop : 0; i < linear.size(); ++i) {
          const double pos = (start + i) * ratio;
          const size_t j = static_cast<size_t>(pos);
          const float left = pcm[std::min(j, samples - 1)];
          const float right = pcm[std::min(j + 1, samples - 1)];
          linear[i] = left + (right - left) * static_cast<float>(pos - j);
        }
        source = linear.data();
      }
      dsp::FillWindow(fft->Input(), source, window);
      fft->Forward();
      LegacyFrame(*legacy, source, fft->Packed(), out.legacy.data() + a * 28);
      if (share && b < v2_count && a * kLegacyHop == b * v2_hop) {
        v2->Frame(fft->Packed(), out.v2.data() + b * 29);
        ++b;
      }
      ++a;
    } else {
      dsp::FillWindow(v2_fft->Input(), v2_source + b * v2_hop, v2_window);
      v2_fft->Forward();
      v2->Frame(v2_fft->Packed(), out.v2.data() + b * 29);
      ++b;
    }
  }
  return out;
}

}  // namespace bitchord::smart
