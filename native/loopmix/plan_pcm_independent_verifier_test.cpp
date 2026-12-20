// BitChord vc167 Batch 4: Standalone independent plan-to-PCM verifier test with
// mandatory negative controls.
//
// Renders a deterministic planned two-deck transition through ContinuousEngine::renderBlock
// (distinct musical signals on Deck A and Deck B with equal-power crossfade and planned
// exit, overlap, takeover, and handover), then runs an independent waveform-level verifier
// that NEVER inspects EngineEvent or LiveMix receipts:
//   1. Pre-splice cancellation residual vs raw source A (<= -40 dB)
//   2. Post-handover cancellation residual vs raw source B (<= -40 dB)
//   3. Independent 2x2 least-squares energy/correlation takeover frame vs planned takeover
//   4. Peak / non-finite sample guard (<= -0.5 dBFS, zero non-finite, zero clipped)
//   5. Mandatory negative controls inside C++:
//      (a) +150 ms shift
//      (b) muted Deck B
//      (c) clipped samples
//      (d) swapped decks
//
// Note: Host PCM verification only (Android hardware unverified).
//
// Build (-O2):
//   clang++ -std=c++20 -O2 -fno-fast-math -ffp-contract=off -Wall -Wextra -pthread \
//     -I native -I native/third_party \
//     native/loopmix/loop_mix_renderer.cpp \
//     native/loopmix/continuous_engine.cpp \
//     native/loopmix/plan_pcm_independent_verifier_test.cpp \
//     -o /tmp/plan_pcm_independent_verifier_test
#include "loopmix/continuous_engine.h"
#include "loopmix/loop_mix_renderer.h"

#ifdef NDEBUG
#error This standalone test requires assertions enabled
#endif

#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <memory>
#include <string>
#include <vector>

using namespace bitchord::loopmix;

namespace {

constexpr int kSampleRate = 48000;
constexpr double kTwoPi = 6.28318530717958647692;
constexpr double kHalfPi = 1.57079632679489661923;
constexpr int kBlockFrames = 256;

struct PlannedGeometry {
  int sampleRate = kSampleRate;
  int64_t outStartFrame = kSampleRate;         // 1.0 s solo Deck A pre-splice
  int64_t inStartFrame = kSampleRate / 2;      // 0.5 s offset into Deck B
  int64_t overlapFrames = kSampleRate * 2;     // 2.0 s equal-power overlap
  int64_t postHandoverFrames = kSampleRate;    // 1.0 s solo Deck B post-handover
  int64_t plannedTakeoverFrame() const { return outStartFrame + overlapFrames / 2; }
  int64_t handoverFrame() const { return outStartFrame + overlapFrames; }
  int64_t totalContentFrames() const { return outStartFrame + overlapFrames + postHandoverFrames; }
};

struct VerifierTolerances {
  double maxPreSpliceResidualDb = -40.0;
  double maxPostHandoverResidualDb = -40.0;
  double maxTakeoverErrorMs = 60.0;
  double maxPeakDbfs = -0.5;
  float clipThreshold = 0.9999f;
  double minActiveRmsDbfs = -55.0;
};

struct VerificationReport {
  bool pass = false;
  bool nonFinite = false;
  int clippedSamples = 0;
  double peakDbfs = -120.0;
  double preSpliceResidualDb = 0.0;
  double postHandoverResidualDb = 0.0;
  int64_t measuredTakeoverFrame = -1;
  double takeoverErrorMs = 0.0;
  int64_t energyTakeoverFrame = -1;
  double energyTakeoverErrorMs = 0.0;
  std::vector<std::string> failures;
};

double linearToDb(double x) {
  if (!std::isfinite(x) || x <= 1e-12) return -120.0;
  return std::max(-120.0, 20.0 * std::log10(x));
}

// Deterministic stereo musical track with kick envelope, bass, and FM harmonic lead.
std::vector<float> synthesizeStereoTrack(int frames, double baseHz, double leadHz, double bpm, double phase) {
  std::vector<float> pcm(static_cast<size_t>(frames) * 2, 0.f);
  const double beatSec = 60.0 / bpm;
  constexpr double kAmp = 0.34;  // keeps A+B sum well below -1.0 dBTP limiter ceiling
  for (int i = 0; i < frames; ++i) {
    const double t = static_cast<double>(i) / kSampleRate;
    const double beatPhase = std::fmod(t, beatSec);
    const double kickEnv = std::exp(-beatPhase * 14.0);
    const double kickFreq = 50.0 + 70.0 * std::exp(-beatPhase * 24.0);
    const double kick = 0.35 * kickEnv * std::sin(kTwoPi * kickFreq * beatPhase + phase);
    const double bass = 0.25 * std::sin(kTwoPi * baseHz * t + phase);
    const double fm = 0.20 * std::sin(kTwoPi * leadHz * t + 2.8 * std::sin(kTwoPi * 0.71 * t + phase));
    const double hi = 0.12 * std::sin(kTwoPi * (leadHz * 1.498) * t + 1.9 * std::sin(kTwoPi * 1.13 * t + phase));
    pcm[static_cast<size_t>(i) * 2] = static_cast<float>(kAmp * (kick + bass + fm + hi));
    pcm[static_cast<size_t>(i) * 2 + 1] = static_cast<float>(kAmp * (kick + bass + 0.90 * fm - 0.85 * hi));
  }
  return pcm;
}

std::vector<float> renderPlannedTransition(const std::shared_ptr<TapeSource>& outTape,
                                           const std::shared_ptr<TapeSource>& inTape,
                                           const PlannedGeometry& g,
                                           int& outLatencyFrames) {
  ContinuousEngine engine(g.sampleRate);
  outLatencyFrames = engine.limiterLatencyFrames();
  engine.loadActiveDeck(outTape, 0, 1.0f, 1);
  const bool nextOk = engine.loadNextDeck(inTape, g.inStartFrame, 1.0f, 2);
  assert(nextOk && "loadNextDeck must succeed");

  auto r = std::make_unique<Renderer>(g.sampleRate);
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = 0.5;
  club.truePeakLimiter = true;
  club.handoverFrame = static_cast<int>(g.overlapFrames);
  const bool rackOk = r->setVc108Rack(club);
  assert(rackOk && "setVc108Rack must succeed");

  const double overlapSec = static_cast<double>(g.overlapFrames) / g.sampleRate;
  const int spanFrames = static_cast<int>(g.overlapFrames + g.postHandoverFrames);
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const auto& tape = d == 0 ? outTape : inTape;
    const int64_t start = d == 0 ? g.outStartFrame : g.inStartFrame;
    deck.bindTape(tape->data() + start * 2, spanFrames);
    deck.regionStart = static_cast<double>(start) / g.sampleRate;
    deck.knotTimes = {0.0, static_cast<double>(spanFrames)};
    deck.knotPositions = {0.0, static_cast<double>(spanFrames)};
    deck.runOn = true;
    deck.level = 1.0f;
    deck.stopAt = d == 0 ? overlapSec : 1e9;
    constexpr int kSteps = 64;
    deck.gain.times.reserve(kSteps + 1);
    deck.gain.values.reserve(kSteps + 1);
    for (int k = 0; k <= kSteps; ++k) {
      const double u = static_cast<double>(k) / kSteps;
      deck.gain.times.push_back(u * overlapSec);
      deck.gain.values.push_back(static_cast<float>(d == 0 ? std::cos(u * kHalfPi) : std::sin(u * kHalfPi)));
    }
  }
  const bool extOk = r->setExternalLimiter(true);
  assert(extOk && "setExternalLimiter must succeed");
  r->prepare();

  std::string err;
  auto script = prepareContinuousScript(std::move(r), "vc167-independent-pcm", 101,
                                        g.outStartFrame, overlapSec,
                                        static_cast<double>(g.inStartFrame + g.overlapFrames) / g.sampleRate,
                                        outTape, inTape, err, 1.0f, 1.0f);
  if (!script) {
    std::fprintf(stderr, "FAIL: prepareContinuousScript: %s\n", err.c_str());
    std::exit(1);
  }
  script->outToken = 1;
  script->inToken = 2;
  const bool armed = engine.armScript(std::move(script));
  assert(armed && "armScript must succeed");

  const int totalFrames = static_cast<int>(g.totalContentFrames()) + outLatencyFrames;
  std::vector<float> rendered(static_cast<size_t>(totalFrames) * 2, 0.f);
  for (int done = 0; done < totalFrames; done += kBlockFrames) {
    const int n = std::min(kBlockFrames, totalFrames - done);
    engine.renderBlock(rendered.data() + static_cast<size_t>(done) * 2, n);
    // Intentionally drain and discard ALL engine events: verifier never reads receipts.
    EngineEvent ignored;
    while (engine.popEvent(ignored)) {}
  }
  engine.collectRetired();
  return rendered;
}

// Compute cancellation residual RMS (dB) of rendered[start+latency, start+count+latency)
// minus source[srcStart, srcStart+count), relative to source RMS.
double cancellationResidualDb(const std::vector<float>& rendered,
                              int64_t renderedStartFrame,
                              const std::vector<float>& source,
                              int64_t sourceStartFrame,
                              int64_t countFrames) {
  double errSq = 0.0;
  double refSq = 0.0;
  const int64_t totalRendered = static_cast<int64_t>(rendered.size() / 2);
  const int64_t totalSource = static_cast<int64_t>(source.size() / 2);
  for (int64_t i = 0; i < countFrames; ++i) {
    const int64_t ri = renderedStartFrame + i;
    const int64_t si = sourceStartFrame + i;
    const float rl = (ri >= 0 && ri < totalRendered) ? rendered[static_cast<size_t>(ri) * 2] : 0.f;
    const float rr = (ri >= 0 && ri < totalRendered) ? rendered[static_cast<size_t>(ri) * 2 + 1] : 0.f;
    const float sl = (si >= 0 && si < totalSource) ? source[static_cast<size_t>(si) * 2] : 0.f;
    const float sr = (si >= 0 && si < totalSource) ? source[static_cast<size_t>(si) * 2 + 1] : 0.f;
    const double dl = static_cast<double>(rl) - static_cast<double>(sl);
    const double dr = static_cast<double>(rr) - static_cast<double>(sr);
    errSq += dl * dl + dr * dr;
    refSq += static_cast<double>(sl) * sl + static_cast<double>(sr) * sr;
  }
  if (refSq <= 1e-18) return 0.0;
  return linearToDb(std::sqrt(errSq / refSq));
}

// Independent waveform-level verifier: reads ONLY PCM buffers and planned geometry.
VerificationReport verifyRenderedPcm(const std::vector<float>& rendered,
                                     int latencyFrames,
                                     const std::vector<float>& outSource,
                                     const std::vector<float>& inSource,
                                     const PlannedGeometry& g,
                                     const VerifierTolerances& tol = {}) {
  VerificationReport rep;
  const int64_t totalRendered = static_cast<int64_t>(rendered.size() / 2);
  const int64_t totalOut = static_cast<int64_t>(outSource.size() / 2);
  const int64_t totalIn = static_cast<int64_t>(inSource.size() / 2);

  // 1. Non-finite and peak / clipping scan across the full rendered stream.
  double maxPeak = 0.0;
  for (size_t i = 0; i < rendered.size(); ++i) {
    const float v = rendered[i];
    if (!std::isfinite(v)) {
      rep.nonFinite = true;
      continue;
    }
    const float av = std::abs(v);
    if (av > maxPeak) maxPeak = av;
    if (av >= tol.clipThreshold) rep.clippedSamples++;
  }
  rep.peakDbfs = linearToDb(maxPeak);
  if (rep.nonFinite) rep.failures.push_back("NON_FINITE_PCM");
  if (rep.clippedSamples > 0 || rep.peakDbfs > tol.maxPeakDbfs) {
    rep.failures.push_back("CLIPPING_DETECTED");
  }

  // 2. Pre-splice cancellation residual vs raw source A.
  // Skip the final 1 ms before splice to avoid any limiter lookahead boundary transient.
  const int64_t preCount = g.outStartFrame - g.sampleRate / 1000;
  rep.preSpliceResidualDb = cancellationResidualDb(rendered, latencyFrames, outSource, 0, preCount);
  if (rep.preSpliceResidualDb > tol.maxPreSpliceResidualDb) {
    rep.failures.push_back("PRESPLICE_RESIDUAL_EXCEEDED");
  }

  // 3. Post-handover cancellation residual vs raw source B at planned source position.
  // Skip the first 20 ms after handover so any short join settle never masks steady-state match.
  const int64_t settle = g.sampleRate / 50;  // 20 ms
  const int64_t postStartMix = g.handoverFrame() + settle;
  const int64_t postCount = g.postHandoverFrames - settle;
  const int64_t expectedInStart = g.inStartFrame + g.overlapFrames + settle;
  rep.postHandoverResidualDb = cancellationResidualDb(rendered, latencyFrames + postStartMix,
                                                      inSource, expectedInStart, postCount);
  if (rep.postHandoverResidualDb > tol.maxPostHandoverResidualDb) {
    rep.failures.push_back("POSTHANDOVER_RESIDUAL_EXCEEDED");
  }

  // 4. Independent 2x2 least-squares takeover point across the overlap window.
  //    Primary: estimated fader-gain crossover (gb >= ga, with strong waveform match to B)
  //    so momentary beat transients cannot disguise the mix balance.
  //    Secondary (reported): raw acoustic energy crossover (bContrib >= aContrib).
  const int winFrames = g.sampleRate / 20;  // 50 ms
  const int hopFrames = g.sampleRate / 100; // 10 ms
  const int64_t overlapEnd = g.outStartFrame + g.overlapFrames;
  for (int64_t pos = g.outStartFrame; pos + winFrames <= overlapEnd; pos += hopFrames) {
    double aa = 0.0, ab = 0.0, bb = 0.0, ya = 0.0, yb = 0.0, yy = 0.0;
    for (int f = 0; f < winFrames; ++f) {
      const int64_t rIdx = latencyFrames + pos + f;
      const int64_t aIdx = pos + f;
      const int64_t bIdx = g.inStartFrame + (pos - g.outStartFrame) + f;
      if (rIdx < 0 || rIdx >= totalRendered || aIdx < 0 || aIdx >= totalOut || bIdx < 0 || bIdx >= totalIn) continue;
      for (int c = 0; c < 2; ++c) {
        const double y = rendered[static_cast<size_t>(rIdx) * 2 + c];
        const double a = outSource[static_cast<size_t>(aIdx) * 2 + c];
        const double b = inSource[static_cast<size_t>(bIdx) * 2 + c];
        aa += a * a;
        ab += a * b;
        bb += b * b;
        ya += y * a;
        yb += y * b;
        yy += y * y;
      }
    }
    const double det = aa * bb - ab * ab;
    double ga = 0.0, gb = 0.0;
    if (aa > 1e-18 && bb > 1e-18 && std::abs(det) > 1e-12 * aa * bb) {
      ga = (bb * ya - ab * yb) / det;
      gb = (aa * yb - ab * ya) / det;
    } else {
      if (aa > 1e-18) ga = ya / aa;
      if (bb > 1e-18) gb = yb / bb;
    }
    const double aContrib = std::abs(ga) * std::sqrt(aa / (2.0 * winFrames));
    const double bContrib = std::abs(gb) * std::sqrt(bb / (2.0 * winFrames));
    const double corrB = (yy > 1e-18 && bb > 1e-18) ? (yb / std::sqrt(yy * bb)) : 0.0;
    if (rep.energyTakeoverFrame < 0 && linearToDb(bContrib) > tol.minActiveRmsDbfs && bContrib >= aContrib) {
      rep.energyTakeoverFrame = pos + winFrames / 2;
      rep.energyTakeoverErrorMs =
          static_cast<double>(rep.energyTakeoverFrame - g.plannedTakeoverFrame()) * 1000.0 / g.sampleRate;
    }
    if (rep.measuredTakeoverFrame < 0 &&
        linearToDb(bContrib) > tol.minActiveRmsDbfs &&
        gb > 0.1 && corrB >= 0.25 && gb >= std::abs(ga)) {
      rep.measuredTakeoverFrame = pos + winFrames / 2;
    }
  }

  if (rep.measuredTakeoverFrame < 0) {
    rep.takeoverErrorMs = std::numeric_limits<double>::infinity();
    rep.failures.push_back("TAKEOVER_NOT_FOUND");
  } else {
    rep.takeoverErrorMs =
        static_cast<double>(rep.measuredTakeoverFrame - g.plannedTakeoverFrame()) * 1000.0 / g.sampleRate;
    if (std::abs(rep.takeoverErrorMs) > tol.maxTakeoverErrorMs) {
      rep.failures.push_back("TAKEOVER_TIMING_EXCEEDED");
    }
  }

  rep.pass = rep.failures.empty();
  return rep;
}

bool containsFailure(const VerificationReport& r, const char* code) {
  return std::find(r.failures.begin(), r.failures.end(), std::string(code)) != r.failures.end();
}

std::string joinFailures(const VerificationReport& r) {
  std::string out;
  for (size_t i = 0; i < r.failures.size(); ++i) {
    if (i > 0) out += ",";
    out += r.failures[i];
  }
  return out.empty() ? "none" : out;
}

void printReport(const char* label, const VerificationReport& r) {
  std::printf("[%s] status=%s preSplice=%.2fdB postHandover=%.2fdB gainTakeover=%lld (%.2fms) energyTakeover=%lld (%.2fms) peak=%.2fdBFS clipped=%d failures=%s\n",
              label, r.pass ? "PASS" : "FAIL", r.preSpliceResidualDb, r.postHandoverResidualDb,
              static_cast<long long>(r.measuredTakeoverFrame), r.takeoverErrorMs,
              static_cast<long long>(r.energyTakeoverFrame), r.energyTakeoverErrorMs,
              r.peakDbfs, r.clippedSamples, joinFailures(r).c_str());
}

}  // namespace

int main() {
  std::printf("environment: HOST_PCM_VERIFICATION (Android hardware unverified)\n");
  const PlannedGeometry g;
  const int sourceFrames = static_cast<int>(g.totalContentFrames() + g.sampleRate * 2);

  const std::vector<float> outPcm = synthesizeStereoTrack(sourceFrames, 82.4, 261.6, 120.0, 0.15);
  const std::vector<float> inPcm = synthesizeStereoTrack(sourceFrames, 110.0, 392.0, 128.0, 1.40);
  const std::vector<float> zeroPcm(static_cast<size_t>(sourceFrames) * 2, 0.f);

  auto outTape = std::make_shared<TapeSource>();
  auto inTape = std::make_shared<TapeSource>();
  auto zeroTape = std::make_shared<TapeSource>();
  outTape->openOwned(outPcm, g.sampleRate, "vc167-out-a");
  inTape->openOwned(inPcm, g.sampleRate, "vc167-in-b");
  zeroTape->openOwned(zeroPcm, g.sampleRate, "vc167-zero");

  // Positive control: genuine ContinuousEngine::renderBlock transition.
  int latencyFrames = 0;
  const std::vector<float> clean = renderPlannedTransition(outTape, inTape, g, latencyFrames);
  const VerificationReport pos = verifyRenderedPcm(clean, latencyFrames, outPcm, inPcm, g);
  printReport("positive_control", pos);
  assert(pos.pass && "Positive control must PASS independent PCM verification");
  assert(pos.preSpliceResidualDb <= -40.0);
  assert(pos.postHandoverResidualDb <= -40.0);
  assert(std::abs(pos.takeoverErrorMs) <= 60.0);
  assert(pos.peakDbfs <= -0.5);

  // Negative control (a): +150 ms shift on rendered buffer.
  {
    const size_t shiftSamples = static_cast<size_t>(g.sampleRate * 150 / 1000) * 2;
    std::vector<float> shifted(clean.size(), 0.f);
    for (size_t i = shiftSamples; i < clean.size(); ++i) {
      shifted[i] = clean[i - shiftSamples];
    }
    const VerificationReport neg = verifyRenderedPcm(shifted, latencyFrames, outPcm, inPcm, g);
    printReport("neg_a_shift_plus_150ms", neg);
    assert(!neg.pass && "Negative control (a) +150 ms shift must FAIL");
    assert(containsFailure(neg, "PRESPLICE_RESIDUAL_EXCEEDED"));
    assert(containsFailure(neg, "POSTHANDOVER_RESIDUAL_EXCEEDED"));
    assert(containsFailure(neg, "TAKEOVER_TIMING_EXCEEDED") || containsFailure(neg, "TAKEOVER_NOT_FOUND"));
  }

  // Negative control (b): muted Deck B rendered through engine, verified against real Deck B source.
  {
    int mutLatency = 0;
    const std::vector<float> mutedB = renderPlannedTransition(outTape, zeroTape, g, mutLatency);
    const VerificationReport neg = verifyRenderedPcm(mutedB, mutLatency, outPcm, inPcm, g);
    printReport("neg_b_muted_deck_b", neg);
    assert(!neg.pass && "Negative control (b) muted Deck B must FAIL");
    assert(containsFailure(neg, "POSTHANDOVER_RESIDUAL_EXCEEDED"));
    assert(containsFailure(neg, "TAKEOVER_NOT_FOUND"));
  }

  // Negative control (c): clipped samples (hard clip at +/-1.0f after +12 dB gain).
  {
    std::vector<float> clipped = clean;
    for (float& s : clipped) {
      s = std::clamp(s * 4.0f, -1.0f, 1.0f);
    }
    const VerificationReport neg = verifyRenderedPcm(clipped, latencyFrames, outPcm, inPcm, g);
    printReport("neg_c_clipped_samples", neg);
    assert(!neg.pass && "Negative control (c) clipped samples must FAIL");
    assert(containsFailure(neg, "CLIPPING_DETECTED"));
    assert(neg.clippedSamples > 0);
  }

  // Negative control (d): swapped decks (render B->A, verify against planned A->B).
  {
    int swapLatency = 0;
    const std::vector<float> swapped = renderPlannedTransition(inTape, outTape, g, swapLatency);
    const VerificationReport neg = verifyRenderedPcm(swapped, swapLatency, outPcm, inPcm, g);
    printReport("neg_d_swapped_decks", neg);
    assert(!neg.pass && "Negative control (d) swapped decks must FAIL");
    assert(containsFailure(neg, "PRESPLICE_RESIDUAL_EXCEEDED"));
    assert(containsFailure(neg, "POSTHANDOVER_RESIDUAL_EXCEEDED"));
  }

  std::printf("PASS: positive control passed and all 4 negative controls rejected.\n");
  return 0;
}
