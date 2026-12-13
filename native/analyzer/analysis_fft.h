// Shared ordered real-FFT scratch for the analysis workers.
#pragma once

#include <cstddef>
#include <cmath>
#include <memory>
#include <new>
#include <vector>

#ifdef SIGNALSMITH_USE_PFFFT
#include "pffft/pffft.h"
#else
// The standalone host analyzer and older one-file native tests also compile
// these front ends, without linking the app's PFFFT target.
#include <complex>
#include "../third_party/signalsmith-linear/fft.h"
#endif

namespace bitchord::smart::dsp {

inline constexpr double kPi = 3.14159265358979323846;

class RealFft {
 public:
  explicit RealFft(int size) : size_(size),
#ifdef SIGNALSMITH_USE_PFFFT
      setup_(pffft_new_setup(size, PFFFT_REAL), pffft_destroy_setup),
      input_(Allocate(size)), spectrum_(Allocate(size)), work_(Allocate(size)) {
    if (!setup_) throw std::bad_alloc();
  }
#else
      setup_(size), input_(size), spectrum_(size / 2) {}
#endif

  float* Input() {
#ifdef SIGNALSMITH_USE_PFFFT
    return input_.get();
#else
    return input_.data();
#endif
  }

  void Forward() {
#ifdef SIGNALSMITH_USE_PFFFT
    pffft_transform_ordered(setup_.get(), input_.get(), spectrum_.get(), work_.get(), PFFFT_FORWARD);
#else
    setup_.fft(input_.data(), spectrum_.data());
#endif
  }

  // Unnormalized: Forward followed by Inverse yields Input * FFT size.
  void Inverse() {
#ifdef SIGNALSMITH_USE_PFFFT
    pffft_transform_ordered(setup_.get(), spectrum_.get(), input_.get(), work_.get(), PFFFT_BACKWARD);
#else
    setup_.ifft(spectrum_.data(), input_.data());
#endif
  }

  // Ordered PFFFT and Signalsmith pack the real Nyquist coefficient in the
  // imaginary slot for DC. Neither of those two bins has an imaginary part.
  const float* Packed() const {
#ifdef SIGNALSMITH_USE_PFFFT
    return spectrum_.get();
#else
    return reinterpret_cast<const float*>(spectrum_.data());
#endif
  }

  float Real(int bin) const { return Packed()[bin == size_ / 2 ? 1 : 2 * bin]; }
  float Imag(int bin) const { return bin > 0 && bin < size_ / 2 ? Packed()[2 * bin + 1] : 0.0f; }

  void ScaleBin(int bin, float gain) {
    auto* packed = const_cast<float*>(Packed());
    packed[bin == size_ / 2 ? 1 : 2 * bin] *= gain;
    if (bin > 0 && bin < size_ / 2) packed[2 * bin + 1] *= gain;
  }

 private:
  int size_;
#ifdef SIGNALSMITH_USE_PFFFT
  using Buffer = std::unique_ptr<float, decltype(&pffft_aligned_free)>;
  static Buffer Allocate(int size) {
    Buffer out(static_cast<float*>(pffft_aligned_malloc(sizeof(float) * size)), pffft_aligned_free);
    if (!out) throw std::bad_alloc();
    return out;
  }
  std::unique_ptr<PFFFT_Setup, decltype(&pffft_destroy_setup)> setup_;
  Buffer input_, spectrum_, work_;
#else
  signalsmith::linear::RealFFT<float> setup_;
  std::vector<float> input_;
  std::vector<std::complex<float>> spectrum_;
#endif
};

inline std::vector<float> HannWindow(int size, bool periodic) {
  std::vector<float> out(size);
  const double divisor = periodic ? size : size - 1;
  for (int i = 0; i < size; ++i) {
    out[i] = static_cast<float>(0.5 - 0.5 * std::cos(2.0 * kPi * i / divisor));
  }
  return out;
}

// torch.stft reflect padding (without repeating the endpoint). Callers ensure
// the unpadded signal is longer than the half-window.
inline size_t ReflectedIndex(std::ptrdiff_t at, size_t length) {
  if (at < 0) return static_cast<size_t>(-at);
  const auto index = static_cast<size_t>(at);
  return index < length ? index : 2 * (length - 1) - index;
}

inline void FillWindow(float* dest, const float* source, const std::vector<float>& window) {
  for (size_t i = 0; i < window.size(); ++i) dest[i] = source[i] * window[i];
}

}  // namespace bitchord::smart::dsp
