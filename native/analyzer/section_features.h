// What the section model hears: for each half of every beat, the level in 80 mel bands.
//
// The numbers follow the spectrograms the model was trained on (the Harmonix Set: librosa at 22,050 Hz,
// 2048-sample frames every 1024, 80 area-normalized Slaney bands of power), so they are part of the model.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace bitchord::smart {

inline constexpr double kSectionSampleRate = 22050;
inline constexpr size_t kSectionMels = 80;
inline constexpr size_t kSectionWidth = 2 * kSectionMels;

// `beats` in seconds, ascending. Returns [beats][kSectionWidth]: dB over the song's loud level, divided by 20.
// Empty when the rate is wrong, the song is shorter than one frame, or there are fewer than two beats.
std::vector<float> SectionFeatures(const float* samples, size_t size, double sample_rate,
                                   const std::vector<double>& beats);

// Streaming int16 PCM overload: avoids materializing a 42 MiB 22.05 kHz float buffer for 480 s tracks.
std::vector<float> SectionFeaturesInt16(const int16_t* samples, size_t size, double sample_rate,
                                        const std::vector<double>& beats);

}  // namespace bitchord::smart
