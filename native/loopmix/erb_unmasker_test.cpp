// Build (normal):
//   g++ -std=c++17 -O2 -Wall -Wextra -fno-fast-math -ffp-contract=off -I native -I native/third_party native/loopmix/erb_unmasker_test.cpp -o /tmp/erb_unmasker_test

#include "loopmix/erb_unmasker.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

using bitchord::loopmix::vc108::ErbUnmasker;
using bitchord::smart::dsp::RealFft;

// Timing assertions are compiled out under ASan/UBSan/TSan.
#if defined(__SANITIZE_ADDRESS__) || defined(__SANITIZE_THREAD__)
#define ERB_UNMASKER_TEST_SANITIZED 1
#elif defined(__has_feature)
#if __has_feature(address_sanitizer) || __has_feature(thread_sanitizer)
#define ERB_UNMASKER_TEST_SANITIZED 1
#endif
#endif

static int g_failures = 0;
#define CHECK(cond, msg) do { \
  if (!(cond)) { std::fprintf(stderr, "FAIL %s\n", msg); ++g_failures; } \
} while (0)

static uint32_t g_rng = 0x1234567u;
static float white() {
  g_rng ^= g_rng << 13;
  g_rng ^= g_rng >> 17;
  g_rng ^= g_rng << 5;
  return float(g_rng >> 8) * (1.f / 8388608.f) - 1.f;
}

static std::vector<float> pinkNoise(int frames, float rms) {
  std::vector<float> out(frames);
  double b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0, b6 = 0;
  double energy = 0;
  for (int i = 0; i < frames; ++i) {
    const double w = white();
    b0 = 0.99886 * b0 + w * 0.0555179;
    b1 = 0.99332 * b1 + w * 0.0750759;
    b2 = 0.96900 * b2 + w * 0.1538520;
    b3 = 0.86650 * b3 + w * 0.3104856;
    b4 = 0.55000 * b4 + w * 0.5329522;
    b5 = -0.7616 * b5 - w * 0.0168980;
    const double p = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362;
    b6 = w * 0.115926;
    out[i] = float(p);
    energy += p * p;
  }
  const double scale = energy > 0 ? rms / std::sqrt(energy / frames) : 0.0;
  for (float& x : out) x = float(x * scale);
  return out;
}

static std::vector<float> tone(int frames, double hz, float amp) {
  std::vector<float> out(frames);
  for (int i = 0; i < frames; ++i)
    out[i] = amp * float(std::sin(2.0 * bitchord::loopmix::vc108::kPi * hz * i / 48000.0));
  return out;
}

static void run(ErbUnmasker& u, std::vector<float>& bgL, std::vector<float>& bgR,
                const std::vector<float>& fgL, const std::vector<float>& fgR,
                int block, float amount) {
  const int n = int(bgL.size());
  for (int at = 0; at < n; at += block) {
    const int frames = std::min(block, n - at);
    u.process(bgL.data() + at, bgR.data() + at, fgL.data() + at, fgR.data() + at,
              frames, amount);
  }
}

static double bandPower(const std::vector<float>& x, int from, double lo, double hi) {
  RealFft fft(1024);
  std::vector<float> win = bitchord::smart::dsp::HannWindow(1024, true);
  double total = 0;
  int count = 0;
  for (int start = from; start + 1024 <= int(x.size()); start += 512) {
    for (int i = 0; i < 1024; ++i) fft.Input()[i] = x[start + i] * win[i];
    fft.Forward();
    for (int k = 1; k < 512; ++k) {
      const double hz = k * 48000.0 / 1024.0;
      if (hz < lo || hz > hi) continue;
      const double re = fft.Real(k), im = fft.Imag(k);
      total += re * re + im * im;
    }
    ++count;
  }
  return count > 0 ? total / count : 0.0;
}

static double cutDb(const std::vector<float>& in, const std::vector<float>& out,
                    int from, double lo, double hi) {
  const double pin = bandPower(in, from, lo, hi);
  const double pout = bandPower(out, from, lo, hi);
  return pin > 0 && pout > 0 ? 10.0 * std::log10(pin / pout) : 0.0;
}

static void amountZeroBitExact() {
  const int n = 24000;
  auto bg = pinkNoise(n, 0.1f);
  auto fg = tone(n, 1000.0, 0.2f);
  auto bgL = bg, bgR = bg, bgL0 = bg, bgR0 = bg;
  ErbUnmasker u;
  u.prepare(48000.0);
  run(u, bgL, bgR, fg, fg, 480, 0.f);
  CHECK(std::memcmp(bgL.data(), bgL0.data(), n * sizeof(float)) == 0, "amount 0 L exact");
  CHECK(std::memcmp(bgR.data(), bgR0.data(), n * sizeof(float)) == 0, "amount 0 R exact");

  // Let an active cut settle to zero, then amount 0 must bypass again.
  ErbUnmasker v;
  v.prepare(48000.0);
  auto bg2L = bg, bg2R = bg;
  run(v, bg2L, bg2R, fg, fg, 480, 1.f);
  auto fgZero = std::vector<float>(n, 0.f);
  run(v, bg2L, bg2R, fgZero, fgZero, 480, 0.f);
  const int tail = 48000 * 2;
  auto settleL = std::vector<float>(tail, 0.f), settleR = std::vector<float>(tail, 0.f);
  run(v, settleL, settleR, fgZero, fgZero, 480, 0.f);
  bgL = bgL0; bgR = bgR0;
  run(v, bgL, bgR, fg, fg, 480, 0.f);
  CHECK(std::memcmp(bgL.data(), bgL0.data(), n * sizeof(float)) == 0, "settled amount 0 L exact");
  CHECK(std::memcmp(bgR.data(), bgR0.data(), n * sizeof(float)) == 0, "settled amount 0 R exact");
  std::printf("amount 0 bit-exact ok\n");
}

static void maskingCutShape() {
  const int n = 96000;
  auto bg = pinkNoise(n, 0.05f);
  const float fgAmp = 0.006f;
  auto fg = tone(n, 1000.0, fgAmp);
  auto outL = bg, outR = bg;
  ErbUnmasker u;
  u.prepare(48000.0);
  run(u, outL, outR, fg, fg, 480, 1.f);
  const double c1k = cutDb(bg, outL, 48000, 900.0, 1100.0);
  const double c200 = cutDb(bg, outL, 48000, 150.0, 260.0);
  const double c8k = cutDb(bg, outL, 48000, 7500.0, 8500.0);
  std::printf("cut at 1k %.3f dB, 200 Hz %.3f dB, 8k %.3f dB\n", c1k, c200, c8k);
  CHECK(c1k >= 2.0 && c1k <= 6.0, "1 kHz cut in 2..6 dB");
  CHECK(std::abs(c200) < 0.5, "200 Hz cut < 0.5 dB");
  CHECK(std::abs(c8k) < 0.5, "8 kHz cut < 0.5 dB");
}

static void noForegroundNoCut() {
  const int n = 48000;
  auto bg = pinkNoise(n, 0.05f);
  auto zero = std::vector<float>(n, 0.f);
  auto bgL = bg, bgR = bg, bgL0 = bg, bgR0 = bg;
  ErbUnmasker u;
  u.prepare(48000.0);
  run(u, bgL, bgR, zero, zero, 480, 1.f);
  CHECK(std::memcmp(bgL.data(), bgL0.data(), n * sizeof(float)) == 0, "no fg L unchanged");
  CHECK(std::memcmp(bgR.data(), bgR0.data(), n * sizeof(float)) == 0, "no fg R unchanged");
  const double cut = cutDb(bg, bgL, 24000, 900.0, 1100.0);
  std::printf("no fg cut %.4f dB\n", cut);
  CHECK(std::abs(cut) < 0.05, "no fg -> no cut");
}

static void blockSizeIndependent() {
  const int n = 12000;
  auto bg = pinkNoise(n, 0.08f);
  auto fg = tone(n, 1000.0, 0.01f);
  std::vector<float> refL(n), refR(n);
  {
    ErbUnmasker u;
    u.prepare(48000.0);
    refL = bg; refR = bg;
    u.process(refL.data(), refR.data(), fg.data(), fg.data(), n, 1.f);
  }
  for (int block : {1, 7, 32, 33, 480, 1000, 4096}) {
    ErbUnmasker u;
    u.prepare(48000.0);
    auto outL = bg, outR = bg;
    run(u, outL, outR, fg, fg, block, 1.f);
    bool same = std::memcmp(outL.data(), refL.data(), n * sizeof(float)) == 0 &&
                std::memcmp(outR.data(), refR.data(), n * sizeof(float)) == 0;
    CHECK(same, "block size independent");
  }
  std::printf("block size independence ok\n");
}

static void finiteInputs() {
  const int n = 4800;
  struct Case { const char* name; std::vector<float> bg, fg; };
  std::vector<Case> cases;
  cases.push_back({"silence", std::vector<float>(n, 0.f), std::vector<float>(n, 0.f)});
  {
    auto full = tone(n, 440.0, 1.f);
    auto sq = std::vector<float>(n);
    for (int i = 0; i < n; ++i) sq[i] = (i / 24) % 2 ? 1.f : -1.f;
    cases.push_back({"full scale", full, sq});
  }
  {
    std::vector<float> tiny(n);
    for (int i = 0; i < n; ++i) tiny[i] = (i % 2 ? 1e-40f : -1e-40f);
    cases.push_back({"denormal", tiny, tiny});
  }
  for (auto& c : cases) {
    ErbUnmasker u;
    u.prepare(48000.0);
    auto bgL = c.bg, bgR = c.bg;
    run(u, bgL, bgR, c.fg, c.fg, 480, 1.f);
    bool ok = true;
    for (int i = 0; i < n; ++i)
      ok = ok && std::isfinite(bgL[i]) && std::isfinite(bgR[i]);
    CHECK(ok, "finite output");
    std::printf("finite %s ok\n", c.name);
  }
}

static void fgStepNoExtraJump() {
  const int n = 48000;
  auto bg = pinkNoise(n, 0.08f);
  auto fg = tone(n, 1000.0, 0.5f);
  std::fill(fg.begin(), fg.begin() + n / 2, 0.f);
  auto outL = bg, outR = bg;
  ErbUnmasker u;
  u.prepare(48000.0);
  run(u, outL, outR, fg, fg, 480, 1.f);
  float localBg = 0.f, localOut = 0.f;
  for (int i = n / 2 - 200; i < n / 2 + 400; ++i) {
    localBg = std::max(localBg, std::fabs(bg[i] - bg[i - 1]));
    localOut = std::max(localOut, std::max(std::fabs(outL[i] - outL[i - 1]),
                                           std::fabs(outR[i] - outR[i - 1])));
  }
  std::printf("fg step max step bg %.6f, out %.6f\n", localBg, localOut);
  CHECK(localOut <= localBg * 1.01f, "fg step adds no sample jump");
}

static void cost() {
  const int block = 480;
  auto bg = pinkNoise(block, 0.05f);
  auto fg = tone(block, 1000.0, 0.008f);
  ErbUnmasker u;
  u.prepare(48000.0);
  auto bgL = bg, bgR = bg;
  for (int i = 0; i < 2000; ++i) u.process(bgL.data(), bgR.data(), fg.data(), fg.data(), block, 1.f);
  const int iterations = 4000;
  const auto start = std::chrono::steady_clock::now();
  for (int i = 0; i < iterations; ++i)
    u.process(bgL.data(), bgR.data(), fg.data(), fg.data(), block, 1.f);
  const auto stop = std::chrono::steady_clock::now();
  const double us = std::chrono::duration<double, std::micro>(stop - start).count() / iterations;
  std::printf("%.2f us per 480-frame block\n", us);
#if !defined(ERB_UNMASKER_TEST_SANITIZED)
  CHECK(us < 40.0, "cost under 40 us per 480-frame block");
#endif
}

int main() {
  amountZeroBitExact();
  maskingCutShape();
  noForegroundNoCut();
  blockSizeIndependent();
  finiteInputs();
  fgStepNoExtraJump();
  cost();
  if (g_failures == 0) {
    std::printf("ok erb_unmasker_test (%d failures)\n", g_failures);
    return 0;
  }
  std::fprintf(stderr, "erb_unmasker_test: %d failures\n", g_failures);
  return 1;
}
