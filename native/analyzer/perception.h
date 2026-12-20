#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace bitchord::smart {

struct Perception {
  std::vector<int64_t> beats_ms;
  std::vector<int64_t> downbeats_ms;
  std::vector<float> sub_bass_db;
  std::vector<float> chroma;  // [beat][12]
  std::vector<float> bass_chroma;  // [beat][12]
  std::vector<float> short_term_lufs;
  float loud_section_p90_lufs = -70.0f;
};

Perception ComputePerception(const float* pcm, size_t samples, int rate,
                             const std::vector<int64_t>& beats, const std::vector<int64_t>& downbeats,
                             int meter, bool contiguous_grid);

// Same front ends used by the separate phrase/lyric evidence consumers.
std::vector<float> ComputeFrameBandDb(const float* pcm, size_t samples, int rate, int n, int hop,
                                      const std::vector<double>& band_edges);  // [band][frame]
struct BeatChromas {
  std::vector<float> full;  // [beat][12]
  std::vector<float> bass;  // [beat][12]
};
BeatChromas ComputeBeatChromas(const float* pcm, size_t samples, int rate,
                               const std::vector<int64_t>& beats, bool contiguous_grid = true);

}  // namespace bitchord::smart
