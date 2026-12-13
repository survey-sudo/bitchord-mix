#pragma once

#include <cstddef>
#include <vector>

namespace bitchord::smart {

struct StructureFrames {
  // Frame-major rows: [MFCC c0..c12, chroma x12, RMS dBFS, bass ratio, flux].
  std::vector<float> legacy;
  // Frame-major rows: [total, low, high, flux, lowFlux, MFCC c1..c12, chroma x12].
  std::vector<double> v2;
};

StructureFrames ComputeStructureFrames(const float* pcm, size_t samples, int rate, bool include_v2);

}  // namespace bitchord::smart
