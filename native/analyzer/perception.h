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

// CraftFeatureExtractor's exact spectral frames (see CraftFeatureExtractor.kt):
// non-overlapping Tukey-windowed frames, one FFT per frame, fine-band mean
// squares with the extractor's bin rounding and scale, per-frame sum of
// squares, per-frame positive band-dB flux, and the third-difference groove
// envelope. Computed once by the analysis stage so the extractor consumes
// them instead of re-deriving a spectral pass from PCM.
struct CraftBandFrames {
  int frame_size = 0;
  int bands = 0;
  std::vector<float> ms;         // [frame][band] mean-square contribution
  std::vector<float> ssq;        // [frame] sum of squares (unwindowed)
  std::vector<float> flux;       // [frame] positive fine-band dB flux
  std::vector<float> groove_env;  // [block] third-difference RMS envelope
  float percussive_share = 0.0f;  // CraftFeatureExtractor.percussiveShare over ms
};

CraftBandFrames ComputeCraftBandFrames(const float* pcm, size_t samples, int rate,
                                       const std::vector<double>& band_edges, int groove_block);

}  // namespace bitchord::smart
