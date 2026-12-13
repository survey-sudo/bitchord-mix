// ITU-R BS.1770 K-weighting shared by integrated and short-term loudness.
#pragma once

#include <cmath>

namespace bitchord::smart::dsp {

inline constexpr double kKWeightingPi = 3.14159265358979323846;

struct Biquad {
  double b0 = 1.0;
  double b1 = 0.0;
  double b2 = 0.0;
  double a1 = 0.0;
  double a2 = 0.0;
  double z1 = 0.0;
  double z2 = 0.0;

  double Process(double input) {
    const double output = b0 * input + z1;
    z1 = b1 * input - a1 * output + z2;
    z2 = b2 * input - a2 * output;
    return output;
  }
};

inline Biquad MakeKWeightingPreFilter(double sample_rate) {
  constexpr double f0 = 1681.974450955533;
  constexpr double gain_db = 3.999843853973347;
  constexpr double q = 0.7071752369554196;
  const double vh = std::pow(10.0, gain_db / 20.0);
  const double vb = std::pow(vh, 0.4996667741545416);
  const double k = std::tan(kKWeightingPi * f0 / sample_rate);
  const double a0 = 1.0 + k / q + k * k;
  Biquad filter;
  filter.b0 = (vh + vb * k / q + k * k) / a0;
  filter.b1 = 2.0 * (k * k - vh) / a0;
  filter.b2 = (vh - vb * k / q + k * k) / a0;
  filter.a1 = 2.0 * (k * k - 1.0) / a0;
  filter.a2 = (1.0 - k / q + k * k) / a0;
  return filter;
}

inline Biquad MakeKWeightingRlbFilter(double sample_rate) {
  constexpr double f0 = 38.13547087602444;
  constexpr double q = 0.5003270373238773;
  const double k = std::tan(kKWeightingPi * f0 / sample_rate);
  const double a0 = 1.0 + k / q + k * k;
  Biquad filter;
  filter.b0 = 1.0 / a0;
  filter.b1 = -2.0 / a0;
  filter.b2 = 1.0 / a0;
  filter.a1 = 2.0 * (k * k - 1.0) / a0;
  filter.a2 = (1.0 - k / q + k * k) / a0;
  return filter;
}

}  // namespace bitchord::smart::dsp
