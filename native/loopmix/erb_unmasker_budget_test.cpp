// Host regression test for the Batch 8B budget:
//   "ERB callback delta <= 0.6 ms (< 1.5 ms total)"  (master plan, Batch 8)
//
// Measures the full audio-callback delta of the 24-band ERB vocal unmasker inside
// Renderer::render(): identical decks/input and identical legacy VocalUnmaskEq
// config (vocalUnmaskAmount 0.45, as compiled for the ERB fallback). The ERB
// unmasker itself is driven only by the vocalForeground lane (0.6, matching
// VOCAL_FOREGROUND_AMOUNT in RecipeInterpreter.kt): active = lane 0.6, bypass =
// same lane with 0.0 (copies still run, ErbUnmasker::process returns early). The
// Android continuous-engine callback is OutputRing::kBlock = 480 frames at 48 kHz
// (10.0 ms period, app/src/main/cpp/jni/engine_jni.cpp / native/loopmix/output_ring.h).
// The loopmix PrecisionAudioSink path renders 1024-frame blocks (21.33 ms period).
//
// Build (same deterministic flags as the other native loopmix tests):
//   g++ -std=c++20 -O2 -fno-fast-math -ffp-contract=off -Wall -Wextra -I native -I native/third_party \
//       native/loopmix/loop_mix_renderer.cpp native/loopmix/erb_unmasker_budget_test.cpp \
//       -o /tmp/erb_unmasker_budget_test

#include "loopmix/continuous_engine.h"
#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>
#include <vector>

namespace lm = bitchord::loopmix;
using lm::ContinuousEngine;
using lm::EngineEvent;
using lm::PreparedScript;
using lm::Renderer;
using lm::TapeSource;
using lm::Vc108RackSettings;

namespace {

constexpr double kPi = 3.14159265358979323846;

// Master-plan budget for the ERB unmasker's added callback time.
constexpr double kBudgetMs = 0.6;
// Host-safety factor: the gate runs on a host (Apple silicon dev box or a shared
// GitHub ubuntu-latest VM), not on the target Snapdragon 8s Gen 3 (SM8635) Cortex
// cores. Requiring host p95 delta <= budget / 2.5 (0.24 ms) keeps the gate strict
// enough that a phone up to 2.5x slower than the host still lands under 0.6 ms,
// while leaving ~1.8x headroom for shared CI VM scheduler/cache noise on the
// 1024-frame chunk and ContinuousEngine measurements (~0.13 ms on Apple M4 Pro).
constexpr double kHostSafetyFactor = 2.5;
constexpr double kHostLimitMs = kBudgetMs / kHostSafetyFactor;

std::unique_ptr<Renderer> makeRenderer(int rate, int seconds, float unmaskAmount, bool withLane,
                                       float laneValue) {
  auto renderer = std::make_unique<Renderer>(rate);
  const int length = seconds * rate;
  for (int index = 0; index < 2; ++index) {
    auto& deck = renderer->deck(index);
    deck.left.resize(static_cast<size_t>(length));
    deck.right.resize(static_cast<size_t>(length));
    deck.knotTimes = {0, double(length - 1)};
    deck.knotPositions = {0, double(length - 1)};
    deck.runOn = true;
    for (int frame = 0; frame < length; ++frame) {
      const double t = double(frame) / rate;
      if (index == 0) {
        // Foreground deck: a sustained vocal-like stack in the 450 Hz-3.2 kHz ERB range.
        const float voice = 0.20f * float(std::sin(2 * kPi * 450 * t)) +
                            0.12f * float(std::sin(2 * kPi * 900 * t)) +
                            0.08f * float(std::sin(2 * kPi * 1800 * t)) +
                            0.06f * float(std::sin(2 * kPi * 3200 * t));
        deck.left[frame] = voice;
        deck.right[frame] = voice;
      } else {
        // Background deck: overlapping vocal-band energy plus bass so the unmasker
        // has bands to cut and the rest of the rack has a realistic signal.
        const float backing = 0.12f * float(std::sin(2 * kPi * 450 * t)) +
                              0.10f * float(std::sin(2 * kPi * 900 * t)) +
                              0.09f * float(std::sin(2 * kPi * 1800 * t)) +
                              0.07f * float(std::sin(2 * kPi * 3200 * t)) +
                              0.22f * float(std::sin(2 * kPi * 87 * t)) +
                              0.16f * float(std::sin(2 * kPi * 173 * t));
        deck.left[frame] = backing;
        deck.right[frame] = 0.8f * backing + 0.1f * float(std::sin(2 * kPi * 450 * t + 0.7));
      }
    }
  }
  if (withLane) {
    auto& lane = renderer->deck(0).vocalForeground;
    lane.times = {0, double(seconds)};
    lane.values = {laneValue, laneValue};
  }
  Vc108RackSettings config;
  config.unified = true;
  config.beatSec = 0.5;
  config.vocalUnmaskAmount = unmaskAmount;
  if (!renderer->setVc108Rack(config)) {
    std::fprintf(stderr, "FAIL: setVc108Rack rejected config\n");
    std::exit(1);
  }
  renderer->prepare();
  return renderer;
}

struct Stats {
  double p50 = 0, p95 = 0, p99 = 0, max = 0, mean = 0;
};

double percentile(const std::vector<double>& sorted, double p) {
  if (sorted.empty()) return 0;
  size_t index = static_cast<size_t>(std::ceil(p * double(sorted.size())));
  if (index == 0) index = 1;
  if (index > sorted.size()) index = sorted.size();
  return sorted[index - 1];
}

Stats summarize(std::vector<double> values) {
  Stats s;
  if (values.empty()) return s;
  double sum = 0;
  for (double v : values) sum += v;
  s.mean = sum / double(values.size());
  std::sort(values.begin(), values.end());
  s.p50 = percentile(values, 0.50);
  s.p95 = percentile(values, 0.95);
  s.p99 = percentile(values, 0.99);
  s.max = values.back();
  return s;
}

struct RunResult {
  Stats active;
  Stats bypass;
  Stats baseline;
  Stats delta;       // active - bypass (same lane present, lane 0 -> 0.6)
  Stats deltaBase;   // active - no-lane baseline (whole ERB feature delta incl. copy loop)
  double maxOutputDiff = 0;
  double activeRms = 0;
};

constexpr float kLegacyUnmaskAmount = 0.45f;  // RecipeInterpreter STEM_ERB_FALLBACK_UNMASK_AMOUNT
constexpr float kForegroundLaneAmount = 0.6f;  // RecipeInterpreter VOCAL_FOREGROUND_AMOUNT

RunResult measure(int rate, int block, int iterations, int warmup) {
  // Enough source audio for warmup + measurement + pre-roll.
  const int seconds = 90;
  auto baseline = makeRenderer(rate, seconds, kLegacyUnmaskAmount, false, 0.f);
  auto bypass = makeRenderer(rate, seconds, kLegacyUnmaskAmount, true, 0.f);
  auto active = makeRenderer(rate, seconds, kLegacyUnmaskAmount, true, kForegroundLaneAmount);

  std::vector<float> pcmBaseline(2 * block), pcmBypass(2 * block), pcmActive(2 * block);
  int64_t frame = baseline->firstFrame();
  for (int i = 0; i < warmup; ++i, frame += block) {
    baseline->render(frame, pcmBaseline.data(), block);
    bypass->render(frame, pcmBypass.data(), block);
    active->render(frame, pcmActive.data(), block);
  }

  using Clock = std::chrono::steady_clock;
  auto timed = [&](Renderer& r, float* pcm) {
    const auto start = Clock::now();
    r.render(frame, pcm, block);
    const auto stop = Clock::now();
    return std::chrono::duration<double, std::milli>(stop - start).count();
  };

  RunResult result;
  std::vector<double> tActive(iterations), tBypass(iterations), tBaseline(iterations);
  std::vector<double> delta(iterations), deltaBase(iterations);
  for (int i = 0; i < iterations; ++i, frame += block) {
    // Alternate measurement order each callback so CPU frequency/thermal drift and
    // cache warmup do not systematically favour one branch.
    if (i % 2 == 0) {
      tBypass[i] = timed(*bypass, pcmBypass.data());
      tActive[i] = timed(*active, pcmActive.data());
      tBaseline[i] = timed(*baseline, pcmBaseline.data());
    } else {
      tBaseline[i] = timed(*baseline, pcmBaseline.data());
      tActive[i] = timed(*active, pcmActive.data());
      tBypass[i] = timed(*bypass, pcmBypass.data());
    }
    delta[i] = tActive[i] - tBypass[i];
    deltaBase[i] = tActive[i] - tBaseline[i];
  }

  // Both renderers processed the same frame range; compare the final block.
  double diff = 0, energy = 0;
  for (int i = 0; i < 2 * block; ++i) {
    diff = std::max(diff, std::abs(double(pcmActive[i]) - double(pcmBypass[i])));
    energy += double(pcmActive[i]) * double(pcmActive[i]);
  }
  result.maxOutputDiff = diff;
  result.activeRms = std::sqrt(energy / double(2 * block));
  result.active = summarize(tActive);
  result.bypass = summarize(tBypass);
  result.baseline = summarize(tBaseline);
  result.delta = summarize(delta);
  result.deltaBase = summarize(deltaBase);
  return result;
}

// Full real-time path: ContinuousEngine::renderBlock at OutputRing::kBlock = 480
// frames. The engine's PreparedScript always feeds its Renderer uniform 1024-frame
// chunks, so a 480-frame callback carries the ERB work only on chunk boundaries
// (amortised average equals the Renderer::render(480) delta above).
RunResult measureContinuousEngine(int rate, int block, int iterations, int warmup) {
  constexpr int kHandoverSec = 50;
  constexpr int kTapeSeconds = 55;
  const int tapeFrames = kTapeSeconds * rate;
  std::vector<float> outPcm(static_cast<size_t>(tapeFrames) * 2);
  std::vector<float> inPcm(static_cast<size_t>(tapeFrames) * 2);
  for (int frame = 0; frame < tapeFrames; ++frame) {
    const double t = double(frame) / rate;
    const float voice = 0.20f * float(std::sin(2 * kPi * 450 * t)) +
                        0.12f * float(std::sin(2 * kPi * 900 * t)) +
                        0.08f * float(std::sin(2 * kPi * 1800 * t)) +
                        0.06f * float(std::sin(2 * kPi * 3200 * t));
    const float backing = 0.12f * float(std::sin(2 * kPi * 450 * t)) +
                          0.10f * float(std::sin(2 * kPi * 900 * t)) +
                          0.09f * float(std::sin(2 * kPi * 1800 * t)) +
                          0.07f * float(std::sin(2 * kPi * 3200 * t)) +
                          0.22f * float(std::sin(2 * kPi * 87 * t)) +
                          0.16f * float(std::sin(2 * kPi * 173 * t));
    outPcm[static_cast<size_t>(frame) * 2] = voice;
    outPcm[static_cast<size_t>(frame) * 2 + 1] = voice;
    inPcm[static_cast<size_t>(frame) * 2] = backing;
    inPcm[static_cast<size_t>(frame) * 2 + 1] = 0.8f * backing + 0.1f * float(std::sin(2 * kPi * 450 * t + 0.7));
  }
  auto outTape = std::make_shared<TapeSource>();
  auto inTape = std::make_shared<TapeSource>();
  outTape->openOwned(outPcm, rate, "erb-budget-out");
  inTape->openOwned(inPcm, rate, "erb-budget-in");

  auto makeEngine = [&](bool active, int token) {
    auto renderer = std::make_unique<Renderer>(rate);
    for (int index = 0; index < 2; ++index) {
      auto& deck = renderer->deck(index);
      const auto& tape = index == 0 ? outTape : inTape;
      deck.bindTape(tape->data(), int64_t(kHandoverSec) * rate);
      deck.regionStart = 0.0;
      deck.knotTimes = {0.0, double(kHandoverSec * rate)};
      deck.knotPositions = {0.0, double(kHandoverSec * rate)};
      deck.runOn = true;
      deck.stopAt = index == 0 ? double(kHandoverSec) : 1e18;
    }
    auto& lane = renderer->deck(0).vocalForeground;
    lane.times = {0, double(kHandoverSec)};
    lane.values = {active ? kForegroundLaneAmount : 0.f, active ? kForegroundLaneAmount : 0.f};
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = 0.5;
    config.truePeakLimiter = true;
    config.handoverFrame = int64_t(kHandoverSec) * rate;
    config.vocalUnmaskAmount = kLegacyUnmaskAmount;
    if (!renderer->setVc108Rack(config)) {
      std::fprintf(stderr, "FAIL: setVc108Rack rejected continuous config\n");
      std::exit(1);
    }
    renderer->prepare();
    std::string error;
    // armScript needs horizon (origin - 0.35 s) > 0 and origin >= engineFrame 0.
    const int64_t origin = rate / 2;
    auto script = lm::prepareContinuousScript(std::move(renderer),
        active ? "erb-budget-active" : "erb-budget-bypass", token, origin, double(kHandoverSec),
        double(kHandoverSec), outTape, inTape, error, 1.f, 1.f);
    if (!script) {
      std::fprintf(stderr, "FAIL: prepareContinuousScript: %s\n", error.c_str());
      std::exit(1);
    }
    script->outToken = 1;
    script->inToken = 2;
    auto engine = std::make_unique<ContinuousEngine>(rate);
    engine->loadActiveDeck(outTape, 0, 1.f, 1);
    if (!engine->loadNextDeck(inTape, 0, 1.f, 2) || !engine->armScript(std::move(script))) {
      std::fprintf(stderr, "FAIL: continuous engine arm\n");
      std::exit(1);
    }
    return engine;
  };

  auto bypass = makeEngine(false, 11);
  auto active = makeEngine(true, 12);
  std::vector<float> pcmBypass(2 * block), pcmActive(2 * block);
  auto renderEngine = [&](ContinuousEngine& engine, float* pcm) {
    engine.renderBlock(pcm, block);
    EngineEvent ignored;
    while (engine.popEvent(ignored)) {}
  };
  for (int i = 0; i < warmup; ++i) {
    renderEngine(*bypass, pcmBypass.data());
    renderEngine(*active, pcmActive.data());
  }
  using Clock = std::chrono::steady_clock;
  auto timed = [&](ContinuousEngine& engine, float* pcm) {
    const auto start = Clock::now();
    renderEngine(engine, pcm);
    const auto stop = Clock::now();
    return std::chrono::duration<double, std::milli>(stop - start).count();
  };
  RunResult result;
  std::vector<double> tActive(iterations), tBypass(iterations), delta(iterations);
  for (int i = 0; i < iterations; ++i) {
    if (i % 2 == 0) {
      tBypass[i] = timed(*bypass, pcmBypass.data());
      tActive[i] = timed(*active, pcmActive.data());
    } else {
      tActive[i] = timed(*active, pcmActive.data());
      tBypass[i] = timed(*bypass, pcmBypass.data());
    }
    delta[i] = tActive[i] - tBypass[i];
  }
  double diff = 0, energy = 0;
  for (int i = 0; i < 2 * block; ++i) {
    diff = std::max(diff, std::abs(double(pcmActive[i]) - double(pcmBypass[i])));
    energy += double(pcmActive[i]) * double(pcmActive[i]);
  }
  result.maxOutputDiff = diff;
  result.activeRms = std::sqrt(energy / double(2 * block));
  result.active = summarize(tActive);
  result.bypass = summarize(tBypass);
  result.baseline = result.bypass;
  result.delta = summarize(delta);
  result.deltaBase = result.delta;
  return result;
}

bool checkContinuousEngine(int rate, int block, int iterations, bool assertGate) {
  const double periodMs = 1000.0 * double(block) / double(rate);
  const int warmup = 256;
  const RunResult r = measureContinuousEngine(rate, block, iterations, warmup);
  std::printf("ContinuousEngine::renderBlock ERB delta: %d frames @ %d Hz (%.3f ms block period), %d callbacks\n",
              block, rate, periodMs, iterations);
  std::printf("  bypass: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.bypass.p50, r.bypass.p95, r.bypass.p99, r.bypass.max);
  std::printf("  active: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.active.p50, r.active.p95, r.active.p99, r.active.max);
  std::printf("  active - bypass delta: p50 %.4f p95 %.4f p99 %.4f max %.4f ms (mean %.4f ms)\n",
              r.delta.p50, r.delta.p95, r.delta.p99, r.delta.max, r.delta.mean);
  std::printf("  p95 delta / block period = %.4f (%.2f%% of %.3f ms); p99 = %.2f%%\n",
              r.delta.p95 / periodMs, 100.0 * r.delta.p95 / periodMs, periodMs,
              100.0 * r.delta.p99 / periodMs);
  std::printf("  unmasker engaged: max |active - bypass| = %.6f, active RMS = %.6f\n",
              r.maxOutputDiff, r.activeRms);
  bool ok = true;
  if (!(r.maxOutputDiff > 1e-5) || !(r.activeRms > 1e-3)) {
    std::fprintf(stderr, "FAIL: ContinuousEngine unmasker did not change output\n");
    ok = false;
  }
  if (!(r.delta.p95 >= 0.0)) {
    std::fprintf(stderr, "FAIL: negative p95 delta in ContinuousEngine measurement\n");
    ok = false;
  }
  if (assertGate) {
#if !defined(__SANITIZE_ADDRESS__) && !defined(__SANITIZE_THREAD__) && \
    !(defined(__has_feature) && (__has_feature(address_sanitizer) || __has_feature(thread_sanitizer)))
    std::printf("  gate: p95 delta <= %.4f ms (%.2f ms budget / %.1fx host-safety)\n",
                kHostLimitMs, kBudgetMs, kHostSafetyFactor);
    if (!(r.delta.p95 <= kHostLimitMs)) {
      std::fprintf(stderr, "FAIL: ContinuousEngine p95 ERB callback delta %.4f ms exceeds host gate %.4f ms\n",
                   r.delta.p95, kHostLimitMs);
      ok = false;
    }
#endif
  }
  return ok;
}

bool checkBlock(int rate, int block, int iterations, bool assertGate) {
  const double periodMs = 1000.0 * double(block) / double(rate);
  const int warmup = 256;
  const RunResult r = measure(rate, block, iterations, warmup);

  std::printf("ERB callback delta: %d frames @ %d Hz (%.3f ms block period), %d paired callbacks\n",
              block, rate, periodMs, iterations);
  std::printf("  bypass (lane 0, legacy EQ 0.45): p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.bypass.p50, r.bypass.p95, r.bypass.p99, r.bypass.max);
  std::printf("  active (lane 0.6, legacy EQ 0.45): p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.active.p50, r.active.p95, r.active.p99, r.active.max);
  std::printf("  active - bypass delta: p50 %.4f p95 %.4f p99 %.4f max %.4f ms (mean %.4f ms)\n",
              r.delta.p50, r.delta.p95, r.delta.p99, r.delta.max, r.delta.mean);
  std::printf("  p95 delta / block period = %.4f (%.2f%% of %.3f ms); p99 = %.2f%%\n",
              r.delta.p95 / periodMs, 100.0 * r.delta.p95 / periodMs, periodMs,
              100.0 * r.delta.p99 / periodMs);
  std::printf("  active - no-lane baseline delta: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.deltaBase.p50, r.deltaBase.p95, r.deltaBase.p99, r.deltaBase.max);
  std::printf("  unmasker engaged: max |active - bypass| = %.6f, active RMS = %.6f\n",
              r.maxOutputDiff, r.activeRms);

  bool ok = true;
  if (!(r.maxOutputDiff > 1e-5) || !(r.activeRms > 1e-3)) {
    std::fprintf(stderr, "FAIL: unmasker active path did not change the output at %d frames\n", block);
    ok = false;
  }
  if (!(r.delta.p95 >= 0.0)) {
    std::fprintf(stderr, "FAIL: negative p95 delta at %d frames (measurement invalid)\n", block);
    ok = false;
  }
  if (assertGate) {
#if !defined(__SANITIZE_ADDRESS__) && !defined(__SANITIZE_THREAD__) && \
    !(defined(__has_feature) && (__has_feature(address_sanitizer) || __has_feature(thread_sanitizer)))
    std::printf("  gate: p95 delta <= %.4f ms (%.2f ms budget / %.1fx host-safety)\n",
                kHostLimitMs, kBudgetMs, kHostSafetyFactor);
    if (!(r.delta.p95 <= kHostLimitMs)) {
      std::fprintf(stderr, "FAIL: p95 ERB callback delta %.4f ms exceeds host gate %.4f ms at %d frames\n",
                   r.delta.p95, kHostLimitMs, block);
      ok = false;
    }
#endif
  }
  return ok;
}

}  // namespace

int main() {
  constexpr int rate = 48000;
  bool ok = true;
  // Primary Android continuous-engine / OutputRing callback (10 ms period).
  ok = checkBlock(rate, 480, 3000, true) && ok;
  // Loopmix PrecisionAudioSink generated-mix callback (21.33 ms period).
  ok = checkBlock(rate, 1024, 2000, true) && ok;
  // Full ContinuousEngine::renderBlock real-time path at OutputRing::kBlock.
  ok = checkContinuousEngine(rate, 480, 3000, true) && ok;
  if (!ok) {
    std::fprintf(stderr, "erb_unmasker_budget_test: FAILED\n");
    return 1;
  }
  std::printf("ok erb_unmasker_budget_test\n");
  return 0;
}
