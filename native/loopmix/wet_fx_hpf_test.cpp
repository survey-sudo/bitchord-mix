// PR-5 native wet-path HPF and loop-seam conformance tests.
//
// Build (normal):
//   g++ -std=c++17 -O3 -Wall -Wextra -fno-fast-math -ffp-contract=off -I native -I native/third_party native/loopmix/loop_mix_renderer.cpp native/loopmix/wet_fx_hpf_test.cpp -o /tmp/wet_fx_hpf_test
// Build (ASan/UBSan):
//   g++ -std=c++17 -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer -fno-fast-math -ffp-contract=off -Wall -Wextra -I native -I native/third_party native/loopmix/loop_mix_renderer.cpp native/loopmix/wet_fx_hpf_test.cpp -o /tmp/wet_fx_hpf_test_asan

#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <vector>

namespace lm = bitchord::loopmix;
namespace v2 = bitchord::loopmix::v2;

static int g_failures = 0;
#define CHECK(cond, msg) do { \
  if (!(cond)) { std::fprintf(stderr, "FAIL %s\n", msg); ++g_failures; } \
} while (0)

static double rms(const std::vector<float>& values, size_t from) {
  if (from >= values.size()) return 0.0;
  double sum = 0.0;
  for (size_t i = from; i < values.size(); ++i) sum += double(values[i]) * double(values[i]);
  return std::sqrt(sum / double(values.size() - from));
}

static double attenuationDb(double low, double pass) {
  return pass > 0.0 && low > 0.0 ? 20.0 * std::log10(low / pass) : -300.0;
}

static std::vector<float> runFlanger(double hz) {
  constexpr double sr = 48000.0;
  lm::Flanger fx;
  fx.setupEx(sr, 0.5, 0.003, 0.35f, 0.38f, 90.f, true);
  std::vector<float> out;
  out.reserve(96000);
  for (int i = 0; i < 96000; ++i) {
    const float input = float(std::sin(2.0 * v2::kPi * hz * double(i) / sr));
    float l = 0.f, r = 0.f;
    fx.apply(input, input, l, r, double(i) / sr, sr);
    out.push_back(0.5f * (l + r));
  }
  return out;
}

static std::vector<float> runPhaser(double hz) {
  constexpr double sr = 48000.0;
  v2::Phaser fx;
  fx.setup(4.0, 0.8f, 0.6f, 6, 90.f);
  std::vector<float> out;
  out.reserve(96000);
  for (int i = 0; i < 96000; ++i) {
    if ((i % 64) == 0) fx.control(double(i) / sr / 0.5, double(i + 64) / sr / 0.5, sr);
    const float input = float(std::sin(2.0 * v2::kPi * hz * double(i) / sr));
    float l = 0.f, r = 0.f;
    fx.processWet(input, input, float(i % 64) / 64.f, 1.f, l, r);
    out.push_back(0.5f * (l + r));
  }
  return out;
}

static std::vector<float> runEcho(double hz) {
  constexpr double sr = 48000.0;
  lm::PingPong fx;
  fx.setupEx(sr, 0.1, 0.35f, 0.8f, 250.f, 6000.f, false);
  std::vector<float> out;
  out.reserve(96000);
  for (int i = 0; i < 96000; ++i) {
    const float input = float(std::sin(2.0 * v2::kPi * hz * double(i) / sr));
    float l = 0.f, r = 0.f;
    fx.tap(input, input, 1.f, l, r, sr);
    out.push_back(0.5f * (l + r));
  }
  return out;
}

static std::vector<float> runReverb(double hz) {
  constexpr double sr = 48000.0;
  lm::ReverbWash fx;
  fx.setup(sr, 0.5f, 0.55f, 0.8f);
  std::vector<float> out;
  out.reserve(96000);
  for (int i = 0; i < 96000; ++i) {
    const float input = float(std::sin(2.0 * v2::kPi * hz * double(i) / sr));
    float l = 0.f, r = 0.f;
    fx.apply(input, input, 1.f, l, r, sr);
    out.push_back(0.5f * (l + r));
  }
  return out;
}

static void wetFxPathsAttenuate60HzByAtLeast20dB() {
  const auto checkPath = [](const char* name, const auto& runner) {
    const std::vector<float> low = runner(60.0);
    const std::vector<float> pass = runner(2000.0);
    const size_t steady = 48000;
    const double lowRms = rms(low, steady);
    const double passRms = rms(pass, steady);
    const double inputRms = 1.0 / std::sqrt(2.0);
    const double db = attenuationDb(lowRms, inputRms);
    const double passbandRelativeDb = attenuationDb(lowRms, passRms);
    std::printf("%s 60Hz RMS %.9g, 2kHz RMS %.9g, 60Hz attenuation %.6f dB, low/pass %.6f dB\n",
                name, lowRms, passRms, db, passbandRelativeDb);
    CHECK(std::isfinite(db) && db <= -20.0, "wet path 60 Hz attenuation >= 20 dB");
    CHECK(std::isfinite(passRms) && passRms > lowRms, "wet path 2 kHz passband reference");
  };

  checkPath("Flanger", runFlanger);
  checkPath("Phaser", runPhaser);
  checkPath("Echo", runEcho);
  checkPath("Reverb", runReverb);

  lm::Flanger clamps;
  clamps.setupEx(48000.0, 0.5, 0.003, 10.f, 10.f, 90.f, true);
  CHECK(clamps.wet <= 0.38f && clamps.wet >= 0.f, "flanger wet <= 0.38");
  CHECK(std::fabs(clamps.feedback) <= 0.35f, "flanger feedback <= 0.35");
}

static void loopSeamFloorAndRender() {
  constexpr int sr = 48000;
  lm::Renderer renderer(sr);
  renderer.setLoopSeamMs(0, 0.1);
  CHECK(renderer.deck(0).loopSeamMs == 12.0, "renderer seam 0.1ms -> 12ms");
  renderer.setLoopSeamMs(0, 4.0);
  CHECK(renderer.deck(0).loopSeamMs == 12.0, "renderer seam 4ms -> 12ms");
  renderer.setLoopSeamMs(0, 8.0);
  CHECK(renderer.deck(0).loopSeamMs == 12.0, "renderer seam 8ms -> 12ms");

  lm::Deck& deck = renderer.deck(0);
  constexpr int loopLength = 24000;
  deck.left.resize(loopLength * 2);
  deck.right.resize(loopLength * 2);
  for (int i = 0; i < int(deck.left.size()); ++i) {
    const float x = float(std::sin(2.0 * v2::kPi * 440.0 * double(i) / sr));
    deck.left[i] = x;
    deck.right[i] = x;
  }
  deck.loopStart = 0;
  deck.loopEnd = loopLength;
  deck.releaseAt = 1e18;
  deck.runOn = true;
  deck.stopAt = 2.0;
  deck.knotTimes = {0.0, 96000.0};
  deck.knotPositions = {0.0, 96000.0};
  renderer.prepare();

  std::vector<float> output(96000 * 2, 0.f);
  renderer.render(0, output.data(), 96000);
  float peakStep = 0.f;
  for (size_t i = 2; i < output.size(); i += 2) {
    CHECK(std::isfinite(output[i]) && std::isfinite(output[i + 1]), "loop output finite");
    peakStep = std::max(peakStep, std::max(std::fabs(output[i] - output[i - 2]),
                                           std::fabs(output[i + 1] - output[i - 1])));
  }
  CHECK(peakStep < 1.5f, "loop output has no extreme seam click");
  std::printf("Loop seam floor 12.000 ms, rendered peak sample step %.9g\n", peakStep);
}

int main() {
  wetFxPathsAttenuate60HzByAtLeast20dB();
  loopSeamFloorAndRender();
  if (g_failures == 0) {
    std::printf("ok wet_fx_hpf_test (%d failures)\n", g_failures);
    return 0;
  }
  std::fprintf(stderr, "wet_fx_hpf_test: %d failures\n", g_failures);
  return 1;
}
