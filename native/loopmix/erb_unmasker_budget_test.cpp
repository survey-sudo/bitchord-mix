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
// Measurement method (robust against shared-host scheduler / frequency noise
// without relaxing the gate):
//   * warm-up is pinned to kFixedWarmupBlocks callbacks, preceded by a fixed
//     CPU frequency ramp (the renderers' audio position is not timed);
//   * active and bypass callbacks are interleaved in the same loop, alternating
//     order every callback, so each pair sees the same host state;
//   * each timed section uses CLOCK_THREAD_CPUTIME_ID (thread CPU time), not
//     wall time: on a shared x86 VM, preemption/steal inflates the wall-time
//     tail of a ~0.2-0.4 ms callback by 20-40% (measured p95 delta 0.26-0.37 ms
//     while the median delta stayed at 0.20 ms), which is host noise, not ERB
//     work. Thread CPU time still includes frequency scaling and cache/SMT
//     contention, so a genuinely slower active path is still measured;
//   * each block is rendered by kReplicates identical renderers per side; the
//     per-block min over replicates rejects positive host-noise outliers. The
//     work is deterministic and identical in every replicate, so a real cost
//     increase (constant or tail-only, see --tail-ms/--tail-every) is present
//     in all replicates and is NOT removed by the min;
//   * the run is split into kTrialCount repeated trials. Each trial reports its
//     own raw distribution and p95 delta; the gated statistic is the MEDIAN of
//     the per-trial p95 deltas, so one noisy trial cannot fail the gate while a
//     real cost increase (present in every trial) still does;
//   * the gate stays at 0.6 ms device budget / 2.5x host-safety factor = 0.24 ms;
//   * a self-check injects 0.3 ms of artificial work into the active path and
//     requires the same gate to reject it;
//   * the raw wall-clock (replicate 0, no min) p95 is also reported for
//     comparison with the old wall-clock measurement.
//
// Sensitivity-sweep options (used by the validation workflow):
//   --inject-ms X          add X ms of thread-CPU busy work to every active callback
//   --target-ms T          calibrate the constant injection so the 1024-frame gated
//                          p95 delta lands at T ms on this runner
//   --tail-ms X --tail-every N
//                          add X ms only on every Nth block index (same block for all
//                          active replicates), modelling a tail-only regression
//   --skip-self-check      skip the 0.3 ms self-check in sweep runs
//
// Build (same deterministic flags as the other native loopmix tests):
//   g++ -std=c++20 -O2 -fno-fast-math -ffp-contract=off -Wall -Wextra -pthread -I native -I native/third_party native/loopmix/loop_mix_renderer.cpp native/loopmix/continuous_engine.cpp native/loopmix/erb_unmasker_budget_test.cpp -o /tmp/erb_unmasker_budget_test

#include "loopmix/continuous_engine.h"
#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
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
// enough that a phone up to 2.5x slower than the host still lands under 0.6 ms.
constexpr double kHostSafetyFactor = 2.5;
constexpr double kHostLimitMs = kBudgetMs / kHostSafetyFactor;

// Robustness settings (do not change the gate above).
constexpr int kTrialCount = 7;
// Independent identical renderers per side, all fed the same blocks. Per block the
// minimum timing of the kReplicates runs is used: host interrupts/cache noise only
// add positive time, so the min rejects noisy outliers while a real cost increase
// (present in every identical replicate) still raises it.
constexpr int kReplicates = 3;
constexpr int kFixedWarmupBlocks = 256;
constexpr double kCpuRampMs = 150.0;
// Self-check: artificial work added to the active callback must fail the gate.
constexpr double kInjectedWorkMs = 0.3;

using Clock = std::chrono::steady_clock;

#if defined(__SANITIZE_ADDRESS__) || defined(__SANITIZE_THREAD__)
#define ERB_BUDGET_SANITIZED 1
#elif defined(__has_feature)
#if __has_feature(address_sanitizer) || __has_feature(thread_sanitizer)
#define ERB_BUDGET_SANITIZED 1
#endif
#endif

volatile double g_spinSink = 0.0;

double wallNowMs() {
  return std::chrono::duration<double, std::milli>(Clock::now().time_since_epoch()).count();
}

// CPU time consumed by the calling thread (excludes time descheduled by the
// host, includes slower clocks and cache/SMT contention).
double threadCpuNowMs() {
#if defined(__linux__) || defined(__APPLE__)
  struct timespec ts{};
  clock_gettime(CLOCK_THREAD_CPUTIME_ID, &ts);
  return double(ts.tv_sec) * 1000.0 + double(ts.tv_nsec) / 1e6;
#else
  return wallNowMs();
#endif
}

// Busy-wait for a fixed wall duration; used only to settle host CPU frequency.
void spinForWallMs(double ms) {
  if (!(ms > 0.0)) return;
  const auto deadline = Clock::now() +
      std::chrono::duration_cast<Clock::duration>(std::chrono::duration<double, std::milli>(ms));
  double x = 1.0;
  while (Clock::now() < deadline) {
    for (int i = 0; i < 64; ++i) x = x * 1.0000001 + 0.0000001;
  }
  g_spinSink = x;
}

// Busy-wait until the calling thread has consumed `ms` of CPU time. Used to
// inject exact artificial work into the active path (self-check and sensitivity
// sweeps) so it shows up in the thread-CPU measurement by the requested amount.
void spinForCpuMs(double ms) {
  if (!(ms > 0.0)) return;
  const double deadline = threadCpuNowMs() + ms;
  double x = 1.0;
  do {
    for (int i = 0; i < 32; ++i) x = x * 1.0000001 + 0.0000001;
  } while (threadCpuNowMs() < deadline);
  g_spinSink = x;
}

struct Injection {
  double constantMs = 0.0;  // every active callback
  double tailMs = 0.0;      // extra work on tail blocks only
  int tailEvery = 0;        // tail block cadence: blockIndex % tailEvery == 0
  bool active() const { return constantMs > 0.0 || (tailMs > 0.0 && tailEvery > 0); }
  double msForBlock(int64_t blockIndex) const {
    double ms = constantMs;
    if (tailMs > 0.0 && tailEvery > 0 && (blockIndex % tailEvery) == 0) ms += tailMs;
    return ms;
  }
};

struct Timing {
  double cpu = 0.0;
  double wall = 0.0;
};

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
  double p50 = 0, p95 = 0, p99 = 0, max = 0, mean = 0, min = 0;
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
  s.min = values.front();
  s.p50 = percentile(values, 0.50);
  s.p95 = percentile(values, 0.95);
  s.p99 = percentile(values, 0.99);
  s.max = values.back();
  return s;
}

double medianOf(std::vector<double> values) {
  if (values.empty()) return 0;
  std::sort(values.begin(), values.end());
  const size_t n = values.size();
  if (n % 2 == 1) return values[n / 2];
  return 0.5 * (values[n / 2 - 1] + values[n / 2]);
}

struct Measurement {
  Stats active;      // pooled across trials
  Stats bypass;
  Stats baseline;
  Stats delta;       // active - bypass (same lane present, lane 0 -> 0.6), min-of-replicates, pooled
  Stats rawDelta;    // active - bypass from replicate 0 only (single-callback raw, thread CPU)
  Stats rawWallDelta;// active - bypass from replicate 0 only (single-callback raw, wall clock)
  Stats deltaBase;   // active - no-lane baseline (whole ERB feature delta incl. copy loop)
  Stats trialP50;    // distribution of the per-trial p50 deltas
  Stats trialP95;    // distribution of the per-trial p95 deltas (raw)
  Stats trialP99;
  Stats trialMean;
  Stats trialWallP95;// distribution of the per-trial raw wall-clock p95 deltas
  std::vector<double> perTrialP95;
  std::vector<double> perTrialWallP95;
  std::vector<Stats> trialDelta;
  double gatedP95 = 0;     // median of per-trial thread-CPU p95 deltas (the gate)
  double gatedWallP95 = 0; // median of per-trial raw wall-clock p95 deltas (comparison)
  double maxOutputDiff = 0;
  double activeRms = 0;
};

constexpr float kLegacyUnmaskAmount = 0.45f;  // RecipeInterpreter STEM_ERB_FALLBACK_UNMASK_AMOUNT
constexpr float kForegroundLaneAmount = 0.6f;  // RecipeInterpreter VOCAL_FOREGROUND_AMOUNT

Measurement measure(int rate, int block, int iterationsPerTrial, const Injection& injection = {},
                    int trialCount = kTrialCount) {
  // Enough source audio for warmup + all trials + pre-roll.
  const int seconds = 90;
  auto baseline = makeRenderer(rate, seconds, kLegacyUnmaskAmount, false, 0.f);
  std::array<std::unique_ptr<Renderer>, kReplicates> bypass, active;
  std::array<std::vector<float>, kReplicates> pcmBypass, pcmActive;
  for (int r = 0; r < kReplicates; ++r) {
    bypass[r] = makeRenderer(rate, seconds, kLegacyUnmaskAmount, true, 0.f);
    active[r] = makeRenderer(rate, seconds, kLegacyUnmaskAmount, true, kForegroundLaneAmount);
    pcmBypass[r].assign(static_cast<size_t>(2 * block), 0.f);
    pcmActive[r].assign(static_cast<size_t>(2 * block), 0.f);
  }

  spinForWallMs(kCpuRampMs);
  std::vector<float> pcmBaseline(static_cast<size_t>(2 * block));
  int64_t frame = baseline->firstFrame();
  for (int i = 0; i < kFixedWarmupBlocks; ++i, frame += block) {
    baseline->render(frame, pcmBaseline.data(), block);
    for (int r = 0; r < kReplicates; ++r) {
      bypass[r]->render(frame, pcmBypass[r].data(), block);
      active[r]->render(frame, pcmActive[r].data(), block);
    }
  }

  auto timed = [&](Renderer& r, float* pcm, double injectMs) {
    const double cpuStart = threadCpuNowMs();
    const double wallStart = wallNowMs();
    r.render(frame, pcm, block);
    spinForCpuMs(injectMs);
    const double wallStop = wallNowMs();
    const double cpuStop = threadCpuNowMs();
    return Timing{cpuStop - cpuStart, wallStop - wallStart};
  };

  Measurement result;
  const size_t total = static_cast<size_t>(iterationsPerTrial * trialCount);
  std::vector<double> allActive, allBypass, allBaseline, allDelta, allDeltaBase, allRawDelta;
  std::vector<double> allRawWallDelta;
  allActive.reserve(total);
  allBypass.reserve(total);
  allBaseline.reserve(total);
  allDelta.reserve(total);
  allDeltaBase.reserve(total);
  allRawDelta.reserve(total);
  allRawWallDelta.reserve(total);
  int64_t blockCounter = 0;
  for (int trial = 0; trial < trialCount; ++trial) {
    std::vector<double> tActive(iterationsPerTrial), tBypass(iterationsPerTrial);
    std::vector<double> tBaseline(iterationsPerTrial);
    std::vector<double> delta(iterationsPerTrial), deltaBase(iterationsPerTrial);
    std::vector<double> rawDelta(iterationsPerTrial), wallDelta(iterationsPerTrial);
    for (int i = 0; i < iterationsPerTrial; ++i, frame += block, ++blockCounter) {
      // Same block index gets the same injected work in every active replicate,
      // matching a real (constant or data-dependent tail) cost regression.
      const double injectMs = injection.msForBlock(blockCounter);
      // Alternate measurement order each callback so CPU frequency/thermal drift and
      // cache warmup do not systematically favour one branch.
      std::array<Timing, kReplicates> tA{}, tB{};
      if (i % 2 == 0) {
        for (int r = 0; r < kReplicates; ++r) tB[r] = timed(*bypass[r], pcmBypass[r].data(), 0.0);
        for (int r = 0; r < kReplicates; ++r) tA[r] = timed(*active[r], pcmActive[r].data(), injectMs);
        tBaseline[i] = timed(*baseline, pcmBaseline.data(), 0.0).cpu;
      } else {
        tBaseline[i] = timed(*baseline, pcmBaseline.data(), 0.0).cpu;
        for (int r = 0; r < kReplicates; ++r) tA[r] = timed(*active[r], pcmActive[r].data(), injectMs);
        for (int r = 0; r < kReplicates; ++r) tB[r] = timed(*bypass[r], pcmBypass[r].data(), 0.0);
      }
      std::array<double, kReplicates> cpuA{}, cpuB{};
      for (int r = 0; r < kReplicates; ++r) {
        cpuA[r] = tA[r].cpu;
        cpuB[r] = tB[r].cpu;
      }
      tActive[i] = *std::min_element(cpuA.begin(), cpuA.end());
      tBypass[i] = *std::min_element(cpuB.begin(), cpuB.end());
      rawDelta[i] = tA[0].cpu - tB[0].cpu;
      wallDelta[i] = tA[0].wall - tB[0].wall;
      delta[i] = tActive[i] - tBypass[i];
      deltaBase[i] = tActive[i] - tBaseline[i];
    }
    const Stats trialDeltaStats = summarize(delta);
    const Stats trialWallStats = summarize(wallDelta);
    result.trialDelta.push_back(trialDeltaStats);
    result.perTrialP95.push_back(trialDeltaStats.p95);
    result.perTrialWallP95.push_back(trialWallStats.p95);
    allActive.insert(allActive.end(), tActive.begin(), tActive.end());
    allBypass.insert(allBypass.end(), tBypass.begin(), tBypass.end());
    allBaseline.insert(allBaseline.begin(), tBaseline.begin(), tBaseline.end());
    allDelta.insert(allDelta.end(), delta.begin(), delta.end());
    allDeltaBase.insert(allDeltaBase.end(), deltaBase.begin(), deltaBase.end());
    allRawDelta.insert(allRawDelta.end(), rawDelta.begin(), rawDelta.end());
    allRawWallDelta.insert(allRawWallDelta.end(), wallDelta.begin(), wallDelta.end());
  }
  result.trialP50 = summarize([&] {
    std::vector<double> v;
    for (const auto& t : result.trialDelta) v.push_back(t.p50);
    return v;
  }());
  result.trialP95 = summarize(result.perTrialP95);
  result.trialP99 = summarize([&] {
    std::vector<double> v;
    for (const auto& t : result.trialDelta) v.push_back(t.p99);
    return v;
  }());
  result.trialMean = summarize([&] {
    std::vector<double> v;
    for (const auto& t : result.trialDelta) v.push_back(t.mean);
    return v;
  }());
  result.trialWallP95 = summarize(result.perTrialWallP95);
  result.gatedP95 = medianOf(result.perTrialP95);
  result.gatedWallP95 = medianOf(result.perTrialWallP95);

  // All renderers processed the same frame range; compare the final block.
  double diff = 0, energy = 0;
  for (int i = 0; i < 2 * block; ++i) {
    diff = std::max(diff, std::abs(double(pcmActive[0][i]) - double(pcmBypass[0][i])));
    energy += double(pcmActive[0][i]) * double(pcmActive[0][i]);
  }
  result.maxOutputDiff = diff;
  result.activeRms = std::sqrt(energy / double(2 * block));
  result.active = summarize(allActive);
  result.bypass = summarize(allBypass);
  result.baseline = summarize(allBaseline);
  result.delta = summarize(allDelta);
  result.rawDelta = summarize(allRawDelta);
  result.rawWallDelta = summarize(allRawWallDelta);
  result.deltaBase = summarize(allDeltaBase);
  return result;
}

// Full real-time path: ContinuousEngine::renderBlock at OutputRing::kBlock = 480
// frames. The engine's PreparedScript always feeds its Renderer uniform 1024-frame
// chunks, so a 480-frame callback carries the ERB work only on chunk boundaries
// (amortised average equals the Renderer::render(480) delta above).
Measurement measureContinuousEngine(int rate, int block, int iterationsPerTrial,
                                    const Injection& injection = {}, int trialCount = kTrialCount) {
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

  std::array<std::unique_ptr<ContinuousEngine>, kReplicates> bypass, active;
  std::array<std::vector<float>, kReplicates> pcmBypass, pcmActive;
  for (int r = 0; r < kReplicates; ++r) {
    bypass[r] = makeEngine(false, 11 + r);
    active[r] = makeEngine(true, 21 + r);
    pcmBypass[r].assign(static_cast<size_t>(2 * block), 0.f);
    pcmActive[r].assign(static_cast<size_t>(2 * block), 0.f);
  }
  spinForWallMs(kCpuRampMs);
  auto renderEngine = [&](ContinuousEngine& engine, float* pcm) {
    engine.renderBlock(pcm, block);
    EngineEvent ignored;
    while (engine.popEvent(ignored)) {}
  };
  for (int i = 0; i < kFixedWarmupBlocks; ++i) {
    for (int r = 0; r < kReplicates; ++r) {
      renderEngine(*bypass[r], pcmBypass[r].data());
      renderEngine(*active[r], pcmActive[r].data());
    }
  }
  auto timed = [&](ContinuousEngine& engine, float* pcm, double injectMs) {
    const double cpuStart = threadCpuNowMs();
    const double wallStart = wallNowMs();
    renderEngine(engine, pcm);
    spinForCpuMs(injectMs);
    const double wallStop = wallNowMs();
    const double cpuStop = threadCpuNowMs();
    return Timing{cpuStop - cpuStart, wallStop - wallStart};
  };
  Measurement result;
  const size_t total = static_cast<size_t>(iterationsPerTrial * trialCount);
  std::vector<double> allActive, allBypass, allDelta, allRawDelta, allRawWallDelta;
  allActive.reserve(total);
  allBypass.reserve(total);
  allDelta.reserve(total);
  allRawDelta.reserve(total);
  allRawWallDelta.reserve(total);
  int64_t blockCounter = 0;
  for (int trial = 0; trial < trialCount; ++trial) {
    std::vector<double> tActive(iterationsPerTrial), tBypass(iterationsPerTrial);
    std::vector<double> delta(iterationsPerTrial), rawDelta(iterationsPerTrial);
    std::vector<double> wallDelta(iterationsPerTrial);
    for (int i = 0; i < iterationsPerTrial; ++i, ++blockCounter) {
      const double injectMs = injection.msForBlock(blockCounter);
      std::array<Timing, kReplicates> tA{}, tB{};
      if (i % 2 == 0) {
        for (int r = 0; r < kReplicates; ++r) tB[r] = timed(*bypass[r], pcmBypass[r].data(), 0.0);
        for (int r = 0; r < kReplicates; ++r) tA[r] = timed(*active[r], pcmActive[r].data(), injectMs);
      } else {
        for (int r = 0; r < kReplicates; ++r) tA[r] = timed(*active[r], pcmActive[r].data(), injectMs);
        for (int r = 0; r < kReplicates; ++r) tB[r] = timed(*bypass[r], pcmBypass[r].data(), 0.0);
      }
      std::array<double, kReplicates> cpuA{}, cpuB{};
      for (int r = 0; r < kReplicates; ++r) {
        cpuA[r] = tA[r].cpu;
        cpuB[r] = tB[r].cpu;
      }
      tActive[i] = *std::min_element(cpuA.begin(), cpuA.end());
      tBypass[i] = *std::min_element(cpuB.begin(), cpuB.end());
      rawDelta[i] = tA[0].cpu - tB[0].cpu;
      wallDelta[i] = tA[0].wall - tB[0].wall;
      delta[i] = tActive[i] - tBypass[i];
    }
    const Stats trialDeltaStats = summarize(delta);
    const Stats trialWallStats = summarize(wallDelta);
    result.trialDelta.push_back(trialDeltaStats);
    result.perTrialP95.push_back(trialDeltaStats.p95);
    result.perTrialWallP95.push_back(trialWallStats.p95);
    allActive.insert(allActive.end(), tActive.begin(), tActive.end());
    allBypass.insert(allBypass.end(), tBypass.begin(), tBypass.end());
    allDelta.insert(allDelta.end(), delta.begin(), delta.end());
    allRawDelta.insert(allRawDelta.end(), rawDelta.begin(), rawDelta.end());
    allRawWallDelta.insert(allRawWallDelta.end(), wallDelta.begin(), wallDelta.end());
  }
  result.trialP50 = summarize([&] {
    std::vector<double> v;
    for (const auto& t : result.trialDelta) v.push_back(t.p50);
    return v;
  }());
  result.trialP95 = summarize(result.perTrialP95);
  result.trialP99 = summarize([&] {
    std::vector<double> v;
    for (const auto& t : result.trialDelta) v.push_back(t.p99);
    return v;
  }());
  result.trialMean = summarize([&] {
    std::vector<double> v;
    for (const auto& t : result.trialDelta) v.push_back(t.mean);
    return v;
  }());
  result.trialWallP95 = summarize(result.perTrialWallP95);
  result.gatedP95 = medianOf(result.perTrialP95);
  result.gatedWallP95 = medianOf(result.perTrialWallP95);

  double diff = 0, energy = 0;
  for (int i = 0; i < 2 * block; ++i) {
    diff = std::max(diff, std::abs(double(pcmActive[0][i]) - double(pcmBypass[0][i])));
    energy += double(pcmActive[0][i]) * double(pcmActive[0][i]);
  }
  result.maxOutputDiff = diff;
  result.activeRms = std::sqrt(energy / double(2 * block));
  result.active = summarize(allActive);
  result.bypass = summarize(allBypass);
  result.baseline = result.bypass;
  result.delta = summarize(allDelta);
  result.rawDelta = summarize(allRawDelta);
  result.rawWallDelta = summarize(allRawWallDelta);
  result.deltaBase = result.delta;
  return result;
}

void printTrialDistribution(const Measurement& r) {
  std::printf("  per-trial p95 deltas (ms):");
  for (double v : r.perTrialP95) std::printf(" %.4f", v);
  std::printf("  -> min %.4f median %.4f max %.4f\n",
              r.trialP95.min, r.gatedP95, r.trialP95.max);
  std::printf("  per-trial p50 deltas (ms): min %.4f median %.4f max %.4f | mean min %.4f median %.4f max %.4f\n",
              r.trialP50.min, medianOf([&] {
                std::vector<double> v;
                for (const auto& t : r.trialDelta) v.push_back(t.p50);
                return v;
              }()), r.trialP50.max,
              r.trialMean.min, medianOf([&] {
                std::vector<double> v;
                for (const auto& t : r.trialDelta) v.push_back(t.mean);
                return v;
              }()), r.trialMean.max);
  std::printf("  raw wall-clock p95 deltas (replicate 0, no min) per trial (ms):");
  for (double v : r.perTrialWallP95) std::printf(" %.4f", v);
  std::printf("  -> median %.4f\n", r.gatedWallP95);
}

struct GateOutcome {
  bool ok = true;
  bool engaged = false;
  bool nonNegative = false;
  bool withinGate = true;
};

GateOutcome evaluateGate(const Measurement& r, bool assertGate, bool reportFailures = true) {
  GateOutcome out;
  out.engaged = (r.maxOutputDiff > 1e-5) && (r.activeRms > 1e-3);
  out.nonNegative = (r.gatedP95 >= 0.0);
  out.withinGate = (r.gatedP95 <= kHostLimitMs);
  if (!out.engaged) {
    if (reportFailures) std::fprintf(stderr, "FAIL: unmasker active path did not change the output\n");
    out.ok = false;
  }
  if (!out.nonNegative) {
    if (reportFailures) std::fprintf(stderr, "FAIL: negative gated p95 delta (measurement invalid)\n");
    out.ok = false;
  }
  if (assertGate) {
#if !defined(ERB_BUDGET_SANITIZED)
    if (!out.withinGate) {
      if (reportFailures) {
        std::fprintf(stderr, "FAIL: gated p95 ERB callback delta %.4f ms exceeds host gate %.4f ms\n",
                     r.gatedP95, kHostLimitMs);
      }
      out.ok = false;
    }
#endif
  }
  return out;
}

void printInjection(const Injection& injection) {
  if (!injection.active()) return;
  std::printf("  injected active work: constant %.4f ms/callback, tail %.4f ms every %d blocks\n",
              injection.constantMs, injection.tailMs, injection.tailEvery);
}

bool checkContinuousEngine(int rate, int block, int iterationsPerTrial, const Injection& injection,
                           int trialCount, bool assertGate) {
  const double periodMs = 1000.0 * double(block) / double(rate);
  const Measurement r = measureContinuousEngine(rate, block, iterationsPerTrial, injection, trialCount);
  std::printf("ContinuousEngine::renderBlock ERB delta (thread CPU time): %d frames @ %d Hz (%.3f ms block period), %d trials x %d callbacks\n",
              block, rate, periodMs, trialCount, iterationsPerTrial);
  printInjection(injection);
  std::printf("  bypass: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.bypass.p50, r.bypass.p95, r.bypass.p99, r.bypass.max);
  std::printf("  active: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.active.p50, r.active.p95, r.active.p99, r.active.max);
  std::printf("  active - bypass paired delta (min of %d thread-CPU timings/side), pooled: p50 %.4f p95 %.4f p99 %.4f max %.4f ms (mean %.4f ms)\n",
              kReplicates, r.delta.p50, r.delta.p95, r.delta.p99, r.delta.max, r.delta.mean);
  std::printf("  raw single-callback delta (replicate 0, thread CPU), pooled: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.rawDelta.p50, r.rawDelta.p95, r.rawDelta.p99, r.rawDelta.max);
  printTrialDistribution(r);
  std::printf("  p95 delta / block period = %.4f (%.2f%% of %.3f ms); p99 = %.2f%%\n",
              r.gatedP95 / periodMs, 100.0 * r.gatedP95 / periodMs, periodMs,
              100.0 * r.trialP99.p50 / periodMs);
  std::printf("  unmasker engaged: max |active - bypass| = %.6f, active RMS = %.6f\n",
              r.maxOutputDiff, r.activeRms);
  const GateOutcome gate = evaluateGate(r, assertGate);
  bool ok = gate.ok;
  if (assertGate) {
#if !defined(ERB_BUDGET_SANITIZED)
    std::printf("  gate: median per-trial p95 delta %.4f ms <= %.4f ms (%.2f ms budget / %.1fx host-safety); raw wall-clock p95 %.4f ms\n",
                r.gatedP95, kHostLimitMs, kBudgetMs, kHostSafetyFactor, r.gatedWallP95);
#endif
  }
  return ok;
}

bool checkBlock(int rate, int block, int iterationsPerTrial, const Injection& injection,
                int trialCount, bool assertGate) {
  const double periodMs = 1000.0 * double(block) / double(rate);
  const Measurement r = measure(rate, block, iterationsPerTrial, injection, trialCount);

  std::printf("ERB callback delta (thread CPU time): %d frames @ %d Hz (%.3f ms block period), %d trials x %d paired callbacks\n",
              block, rate, periodMs, trialCount, iterationsPerTrial);
  printInjection(injection);
  std::printf("  bypass (lane 0, legacy EQ 0.45): p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.bypass.p50, r.bypass.p95, r.bypass.p99, r.bypass.max);
  std::printf("  active (lane 0.6, legacy EQ 0.45): p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.active.p50, r.active.p95, r.active.p99, r.active.max);
  std::printf("  active - bypass paired delta (min of %d thread-CPU timings/side), pooled: p50 %.4f p95 %.4f p99 %.4f max %.4f ms (mean %.4f ms)\n",
              kReplicates, r.delta.p50, r.delta.p95, r.delta.p99, r.delta.max, r.delta.mean);
  std::printf("  raw single-callback delta (replicate 0, thread CPU), pooled: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.rawDelta.p50, r.rawDelta.p95, r.rawDelta.p99, r.rawDelta.max);
  printTrialDistribution(r);
  std::printf("  p95 delta / block period = %.4f (%.2f%% of %.3f ms); p99 = %.2f%%\n",
              r.gatedP95 / periodMs, 100.0 * r.gatedP95 / periodMs, periodMs,
              100.0 * r.trialP99.p50 / periodMs);
  std::printf("  active - no-lane baseline paired delta, pooled: p50 %.4f p95 %.4f p99 %.4f max %.4f ms\n",
              r.deltaBase.p50, r.deltaBase.p95, r.deltaBase.p99, r.deltaBase.max);
  std::printf("  unmasker engaged: max |active - bypass| = %.6f, active RMS = %.6f\n",
              r.maxOutputDiff, r.activeRms);

  const GateOutcome gate = evaluateGate(r, assertGate);
  bool ok = gate.ok;
  if (assertGate) {
#if !defined(ERB_BUDGET_SANITIZED)
    std::printf("  gate: median per-trial p95 delta %.4f ms <= %.4f ms (%.2f ms budget / %.1fx host-safety); raw wall-clock p95 %.4f ms\n",
                r.gatedP95, kHostLimitMs, kBudgetMs, kHostSafetyFactor, r.gatedWallP95);
#endif
  }
  return ok;
}

// Self-check: add kInjectedWorkMs of artificial work to every active callback
// and require the same gate to reject it. Uses fewer callbacks per trial; the
// injected cost is present in every callback of every trial.
bool checkInjectedWorkRejected(int rate, int block, bool continuous) {
  constexpr int kSelfCheckIterations = 80;
  Injection injection;
  injection.constantMs = kInjectedWorkMs;
  const Measurement r = continuous
      ? measureContinuousEngine(rate, block, kSelfCheckIterations, injection)
      : measure(rate, block, kSelfCheckIterations, injection);
  const GateOutcome gate = evaluateGate(r, true, false);
  const bool rejected = !gate.withinGate;
  std::printf("  self-check %s %d frames: injected %.2f ms -> gated p95 delta %.4f ms, gate %s\n",
              continuous ? "ContinuousEngine" : "Renderer", block, kInjectedWorkMs, r.gatedP95,
              rejected ? "rejected (expected)" : "PASSED (BUG: injection not caught)");
  if (!rejected) {
    std::fprintf(stderr, "FAIL: gate did not reject %.2f ms artificial work in active path (%d frames)\n",
                 kInjectedWorkMs, block);
    return false;
  }
  return true;
}

}  // namespace

int main(int argc, char** argv) {
  constexpr int rate = 48000;
  Injection injection;
  double targetMs = 0.0;
  bool skipSelfCheck = false;
  for (int i = 1; i < argc; ++i) {
    if (std::strcmp(argv[i], "--inject-ms") == 0 && i + 1 < argc) {
      injection.constantMs = std::atof(argv[++i]);
    } else if (std::strcmp(argv[i], "--tail-ms") == 0 && i + 1 < argc) {
      injection.tailMs = std::atof(argv[++i]);
    } else if (std::strcmp(argv[i], "--tail-every") == 0 && i + 1 < argc) {
      injection.tailEvery = std::atoi(argv[++i]);
    } else if (std::strcmp(argv[i], "--target-ms") == 0 && i + 1 < argc) {
      targetMs = std::atof(argv[++i]);
    } else if (std::strcmp(argv[i], "--skip-self-check") == 0) {
      skipSelfCheck = true;
    } else {
      std::fprintf(stderr, "unknown argument: %s\n", argv[i]);
      return 2;
    }
  }
  if (targetMs > 0.0) {
    // Calibrate on this runner: measure the no-injection 1024-frame gated p95,
    // then inject the difference so the true delta lands at the target.
    constexpr int kCalibrationTrials = 3;
    constexpr int kCalibrationIterations = 150;
    const Measurement base = measure(rate, 1024, kCalibrationIterations, Injection{},
                                     kCalibrationTrials);
    injection.constantMs = std::max(0.0, targetMs - base.gatedP95);
    std::printf("sensitivity calibration: baseline 1024-frame gated p95 %.4f ms (%d x %d callbacks), target %.4f ms -> injected %.4f ms per active callback\n",
                base.gatedP95, kCalibrationTrials, kCalibrationIterations, targetMs,
                injection.constantMs);
  }
  bool ok = true;
  // Primary Android continuous-engine / OutputRing callback (10 ms period).
  ok = checkBlock(rate, 480, 500, injection, kTrialCount, true) && ok;
  // Loopmix PrecisionAudioSink generated-mix callback (21.33 ms period).
  ok = checkBlock(rate, 1024, 400, injection, kTrialCount, true) && ok;
  // Full ContinuousEngine::renderBlock real-time path at OutputRing::kBlock.
  ok = checkContinuousEngine(rate, 480, 500, injection, kTrialCount, true) && ok;

  if (!skipSelfCheck) {
    std::printf("Gate self-check (artificial %.2f ms work in active path must fail):\n", kInjectedWorkMs);
    bool selfOk = true;
    selfOk = checkInjectedWorkRejected(rate, 480, false) && selfOk;
    selfOk = checkInjectedWorkRejected(rate, 1024, false) && selfOk;
    selfOk = checkInjectedWorkRejected(rate, 480, true) && selfOk;
    ok = ok && selfOk;
  }

  if (!ok) {
    std::fprintf(stderr, "erb_unmasker_budget_test: FAILED\n");
    return 1;
  }
  std::printf("ok erb_unmasker_budget_test\n");
  return 0;
}
