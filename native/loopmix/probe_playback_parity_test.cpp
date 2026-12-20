// W5b host parity test: compares detached LoopMixRenderer::renderAcousticProbe
// (at 48 kHz and decimated 22,050 Hz) against ContinuousEngine::renderBlock
// with external limiter at unity and +3.0 dB (outGain = 1.4125f) loudness gain.
//
// Build:
//   clang++/g++ -std=c++20 -O2 -fno-fast-math -ffp-contract=off -Wall -Wextra -pthread \
//     -I native -I native/third_party \
//     native/loopmix/loop_mix_renderer.cpp \
//     native/loopmix/continuous_engine.cpp \
//     native/loopmix/probe_playback_parity_test.cpp \
//     -o /tmp/probe_playback_parity_test
#include "loopmix/continuous_engine.h"
#include "loopmix/loop_mix_renderer.h"

#ifdef NDEBUG
#error This standalone test requires assertions enabled
#endif

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <memory>
#include <string>
#include <vector>

using namespace bitchord::loopmix;

namespace {

constexpr int kRate48 = 48000;
constexpr int kRate22 = 22050;
constexpr double kTwoPi = 6.28318530717958647692;
constexpr double kHalfPi = 1.57079632679489661923;
constexpr float kMaxLoudnessGain = 1.4125f;  // +3.0 dB max Android loudness normalization gain
constexpr int kTotalSec = 5;
constexpr int kOverlapSec = 2;
constexpr int kOutStartSec = 1;
constexpr int kTailSec = 1;
constexpr int kRenderBlock = 256;

struct StereoTrack {
  int sampleRate = kRate48;
  std::vector<float> left;
  std::vector<float> right;
  std::vector<float> interleaved() const {
    const size_t n = std::min(left.size(), right.size());
    std::vector<float> out(n * 2);
    for (size_t i = 0; i < n; ++i) {
      out[2 * i] = left[i];
      out[2 * i + 1] = right[i];
    }
    return out;
  }
};

// Synthetic stereo musical signal with bass, midrange harmony, rhythmic kicks,
// and prominent 12-18 kHz high-frequency content (to expose 22.05 kHz Nyquist
// decimation and LPF24 clampCutoff delta vs 48 kHz playback).
StereoTrack synthesizeTrack(int frames, double bassHz, double chordHz,
                            double hf1Hz, double hf2Hz, double hf3Hz,
                            double phaseOffset) {
  StereoTrack t;
  t.sampleRate = kRate48;
  t.left.resize(static_cast<size_t>(frames));
  t.right.resize(static_cast<size_t>(frames));
  const double beatSec = 0.5;
  for (int i = 0; i < frames; ++i) {
    const double sec = static_cast<double>(i) / kRate48;
    const double beatPhase = std::fmod(sec, beatSec);
    // Punchy decaying kick every 120 BPM beat (120 -> 48 Hz pitch sweep).
    const double kickEnv = std::exp(-beatPhase * 16.0);
    const double kickFreq = 48.0 + 72.0 * std::exp(-beatPhase * 28.0);
    const double kick = 0.24 * kickEnv * std::sin(kTwoPi * kickFreq * beatPhase + phaseOffset);
    // Bass + midrange harmony.
    const double bass = 0.16 * std::sin(kTwoPi * bassHz * sec + phaseOffset) +
                        0.06 * std::sin(kTwoPi * (bassHz * 2.0) * sec);
    const double midL = 0.08 * std::sin(kTwoPi * chordHz * sec) +
                        0.06 * std::sin(kTwoPi * (chordHz * 1.5) * sec + 0.3);
    const double midR = 0.08 * std::sin(kTwoPi * chordHz * sec + 0.25) +
                        0.06 * std::sin(kTwoPi * (chordHz * 1.5) * sec - 0.3);
    // Strong 12-18 kHz stereo HF content.
    const double hfMod = 0.65 + 0.35 * std::sin(kTwoPi * 1.5 * sec);
    const double hfL = hfMod * (0.07 * std::sin(kTwoPi * hf1Hz * sec) +
                                0.06 * std::sin(kTwoPi * hf2Hz * sec + 0.4) +
                                0.05 * std::sin(kTwoPi * hf3Hz * sec + 0.9));
    const double hfR = hfMod * (0.07 * std::sin(kTwoPi * hf1Hz * sec + 0.6) +
                                0.06 * std::sin(kTwoPi * hf2Hz * sec - 0.5) +
                                0.05 * std::sin(kTwoPi * hf3Hz * sec + 1.4));
    t.left[static_cast<size_t>(i)] = static_cast<float>(kick + bass + midL + hfL);
    t.right[static_cast<size_t>(i)] = static_cast<float>(kick + bass + midR + hfR);
  }
  return t;
}

// Cell-averaging decimation matching PreparedSessionManager.downsampleForProbe.
std::vector<float> downsampleChannel(const std::vector<float>& src, int srcRate, int dstRate) {
  const double ratio = static_cast<double>(srcRate) / dstRate;
  const int outLen = static_cast<int>(std::llround(static_cast<double>(src.size()) / ratio));
  std::vector<float> dst(static_cast<size_t>(outLen));
  for (int index = 0; index < outLen; ++index) {
    const double start = index * ratio;
    const double end = std::min(static_cast<double>(src.size()), start + ratio);
    double sum = 0.0;
    const int lo = static_cast<int>(std::floor(start));
    const int hi = static_cast<int>(std::ceil(end));
    for (int frame = lo; frame < hi; ++frame) {
      const double w = std::min(end, static_cast<double>(frame + 1)) - std::max(start, static_cast<double>(frame));
      sum += static_cast<double>(src[static_cast<size_t>(frame)]) * w;
    }
    dst[static_cast<size_t>(index)] = static_cast<float>(sum / (end - start));
  }
  return dst;
}

StereoTrack downsampleTrack(const StereoTrack& src, int dstRate) {
  StereoTrack dst;
  dst.sampleRate = dstRate;
  dst.left = downsampleChannel(src.left, src.sampleRate, dstRate);
  dst.right = downsampleChannel(src.right, src.sampleRate, dstRate);
  return dst;
}

std::unique_ptr<Renderer> makeCrossfadeRenderer(const StereoTrack& outTrack,
                                                const StereoTrack& inTrack,
                                                int outStartFrames,
                                                int overlapFrames,
                                                int spanFrames,
                                                bool bindTapePointers,
                                                const float* outInterleaved,
                                                const float* inInterleaved) {
  const int rate = outTrack.sampleRate;
  auto r = std::make_unique<Renderer>(rate);
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = 0.5;
  club.truePeakLimiter = true;
  club.handoverFrame = overlapFrames;
  // LPF24 sweep on outgoing deck from 18 kHz down to 600 Hz (at 22.05 kHz clampCutoff
  // caps start cutoff to 0.45 * 22050 = 9922.5 Hz, exposing the probe-vs-playback filter delta).
  club.decks[0].filterMode = vc108::FilterMode::LPF24;
  club.decks[0].filterStartHz = 18000.f;
  club.decks[0].filterEndHz = 600.f;
  club.decks[0].filterStartFrame = 0;
  club.decks[0].filterEndFrame = overlapFrames;
  club.decks[0].filterResonance = 0.9f;
  club.decks[0].muffleWarmth = 1.0f;
  if (!r->setVc108Rack(club)) {
    std::fprintf(stderr, "FAIL: setVc108Rack rejected\n");
    std::exit(1);
  }
  const double overlapSec = static_cast<double>(overlapFrames) / rate;
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const auto& src = d == 0 ? outTrack : inTrack;
    const int64_t start = d == 0 ? outStartFrames : 0;
    if (bindTapePointers) {
      const float* base = (d == 0 ? outInterleaved : inInterleaved) + start * 2;
      deck.bindTape(base, spanFrames);
    } else {
      deck.left.assign(src.left.begin() + start, src.left.begin() + start + spanFrames);
      deck.right.assign(src.right.begin() + start, src.right.begin() + start + spanFrames);
    }
    deck.regionStart = static_cast<double>(start) / rate;
    deck.knotTimes = {0.0, static_cast<double>(spanFrames)};
    deck.knotPositions = {0.0, static_cast<double>(spanFrames)};
    deck.runOn = true;
    deck.level = 1.0f;
    deck.stopAt = d == 0 ? overlapSec : 1e9;
    if (d == 0) {
      // vc108 extended flanger lanes: same path in probe and continuous playback.
      deck.flangerLaneWet = {{0, overlapSec * .25, overlapSec * .75, overlapSec}, {0, .25f, .45f, 0}};
      deck.flangerFeedback = {{0, overlapSec}, {.45f, .72f}};
      deck.flangerLfoPeriod = {{0, overlapSec * .5, overlapSec}, {4.0f, 4.0f, 2.0f}};
    }
    constexpr int kSteps = 32;
    deck.gain.times.reserve(kSteps + 1);
    deck.gain.values.reserve(kSteps + 1);
    for (int k = 0; k <= kSteps; ++k) {
      const double u = static_cast<double>(k) / kSteps;
      deck.gain.times.push_back(u * overlapSec);
      deck.gain.values.push_back(static_cast<float>(d == 0 ? std::cos(u * kHalfPi) : std::sin(u * kHalfPi)));
    }
  }
  return r;
}

struct WindowStats {
  std::vector<double> lufs;
  std::vector<double> rmsDbfs;
  double meanLufs = -120.0;
  double meanRmsDbfs = -120.0;
  double maxSamplePeak = 0.0;
  double maxTruePeakDbtp = -120.0;
};

WindowStats analyzeMixWindows(const std::vector<AcousticProbeWindow>& windows) {
  WindowStats s;
  double lufsPowerSum = 0.0;
  double maxTp = -120.0;
  for (const auto& w : windows) {
    if (w.contextFlag != 0) continue;
    if (!std::isfinite(w.summedLufs) || !std::isfinite(w.truePeakDbtp) || !std::isfinite(w.summedSubBassRms)) {
      std::fprintf(stderr, "FAIL: non-finite probe window at frame=%lld\n",
                   static_cast<long long>(w.startFrame));
      std::exit(1);
    }
    s.lufs.push_back(w.summedLufs);
    lufsPowerSum += std::pow(10.0, w.summedLufs / 10.0);
    maxTp = std::max(maxTp, w.truePeakDbtp);
  }
  if (s.lufs.empty()) {
    std::fprintf(stderr, "FAIL: probe returned zero mix windows\n");
    std::exit(1);
  }
  s.meanLufs = 10.0 * std::log10(std::max(1e-12, lufsPowerSum / s.lufs.size()));
  s.maxTruePeakDbtp = maxTp;
  return s;
}

WindowStats runEngine(const std::shared_ptr<TapeSource>& outTape,
                      const std::shared_ptr<TapeSource>& inTape,
                      const StereoTrack& outTrack,
                      const StereoTrack& inTrack,
                      float gain,
                      int outStartFrames,
                      int overlapFrames,
                      int spanFrames) {
  ContinuousEngine engine(kRate48);
  engine.loadActiveDeck(outTape, 0, gain, 1);
  if (!engine.loadNextDeck(inTape, 0, gain, 2)) {
    std::fprintf(stderr, "FAIL: loadNextDeck failed\n");
    std::exit(1);
  }
  auto r = makeCrossfadeRenderer(outTrack, inTrack, outStartFrames, overlapFrames, spanFrames,
                                 true, outTape->data(), inTape->data());
  if (!r->setExternalLimiter(true)) {
    std::fprintf(stderr, "FAIL: setExternalLimiter rejected\n");
    std::exit(1);
  }
  r->prepare();
  const double overlapSec = static_cast<double>(overlapFrames) / kRate48;
  std::string err;
  auto script = prepareContinuousScript(std::move(r), "parity-lpf24", 1, outStartFrames,
                                        overlapSec, overlapSec, outTape, inTape, err, gain, gain);
  if (!script) {
    std::fprintf(stderr, "FAIL: prepareContinuousScript: %s\n", err.c_str());
    std::exit(1);
  }
  script->outToken = 1;
  script->inToken = 2;
  if (!engine.armScript(std::move(script))) {
    std::fprintf(stderr, "FAIL: armScript rejected\n");
    std::exit(1);
  }

  const int latency = engine.limiterLatencyFrames();
  const int totalFrames = outStartFrames + overlapFrames + kRate48 / 2 + latency + vc108::TruePeakDetector::kDelay;
  std::vector<float> out(static_cast<size_t>(totalFrames) * 2, 0.f);
  for (int done = 0; done < totalFrames; done += kRenderBlock) {
    const int n = std::min(kRenderBlock, totalFrames - done);
    engine.renderBlock(out.data() + static_cast<size_t>(done) * 2, n);
  }

  double maxSample = 0.0;
  for (size_t i = 0; i < out.size(); ++i) {
    const float v = out[i];
    if (!std::isfinite(v)) {
      std::fprintf(stderr, "FAIL: non-finite engine PCM at sample=%zu (gain=%.4f)\n", i, gain);
      std::exit(1);
    }
    maxSample = std::max(maxSample, static_cast<double>(std::abs(v)));
  }

  // Measure the overlap region latency-compensated to match renderAcousticProbe's axis.
  v2::KWeighting weighting;
  weighting.setup(kRate48);
  vc108::TruePeakDetector tp;
  tp.prepare();

  const int winFrames = static_cast<int>(std::lround(0.1 * kRate48));
  const int numWindows = overlapFrames / winFrames;
  WindowStats stats;
  stats.maxSamplePeak = maxSample;
  double totalLufsPower = 0.0;
  double totalRmsPower = 0.0;
  double maxTp = 0.0;

  for (int w = 0; w < numWindows; ++w) {
    double kwSum = 0.0;
    double rmsSum = 0.0;
    for (int f = 0; f < winFrames; ++f) {
      const int idx = outStartFrames + latency + w * winFrames + f;
      const float l = out[static_cast<size_t>(idx) * 2];
      const float ri = out[static_cast<size_t>(idx) * 2 + 1];
      const double kl = weighting.tick(0, l);
      const double kr = weighting.tick(1, ri);
      kwSum += kl * kl + kr * kr;
      rmsSum += static_cast<double>(l) * l + static_cast<double>(ri) * ri;
      const float peak = tp.process({l, ri});
      maxTp = std::max(maxTp, static_cast<double>(peak));
    }
    const double winLufs = v2::LoudnessMeter::lufs(kwSum / winFrames);
    const double winRms = 10.0 * std::log10(std::max(1e-12, (rmsSum / winFrames) * 0.5));
    stats.lufs.push_back(winLufs);
    stats.rmsDbfs.push_back(winRms);
    totalLufsPower += std::pow(10.0, winLufs / 10.0);
    totalRmsPower += (rmsSum / winFrames) * 0.5;
  }
  // Also scan the entire rendered stream for true peak so post-handover/pre-roll peaks cannot hide.
  vc108::TruePeakDetector fullTp;
  fullTp.prepare();
  for (int f = 0; f < totalFrames; ++f) {
    const float peak = fullTp.process({out[static_cast<size_t>(f) * 2], out[static_cast<size_t>(f) * 2 + 1]});
    maxTp = std::max(maxTp, static_cast<double>(peak));
  }
  stats.meanLufs = 10.0 * std::log10(std::max(1e-12, totalLufsPower / numWindows));
  stats.meanRmsDbfs = 10.0 * std::log10(std::max(1e-12, totalRmsPower / numWindows));
  stats.maxTruePeakDbtp = 20.0 * std::log10(std::max(1e-6, maxTp));
  return stats;
}

}  // namespace

int main() {
  const int frames48 = kTotalSec * kRate48;
  const int outStart48 = kOutStartSec * kRate48;
  const int overlap48 = kOverlapSec * kRate48;
  const int span48 = overlap48 + kTailSec * kRate48;

  const StereoTrack out48 = synthesizeTrack(frames48, 55.0, 220.0, 12500.0, 15200.0, 17100.0, 0.0);
  const StereoTrack in48 = synthesizeTrack(frames48, 65.4, 261.6, 13100.0, 16000.0, 17500.0, 0.7);
  const StereoTrack out22 = downsampleTrack(out48, kRate22);
  const StereoTrack in22 = downsampleTrack(in48, kRate22);

  // (a1) 48 kHz detached acoustic probe.
  auto probeRenderer48 = makeCrossfadeRenderer(out48, in48, outStart48, overlap48, span48, false, nullptr, nullptr);
  const auto probeWindows48 = probeRenderer48->renderAcousticProbe(0, overlap48);
  const WindowStats probe48 = analyzeMixWindows(probeWindows48);

  // (a2) 22,050 Hz decimated detached acoustic probe.
  const int outStart22 = static_cast<int>(std::llround(static_cast<double>(outStart48) * kRate22 / kRate48));
  const int overlap22 = static_cast<int>(std::llround(static_cast<double>(overlap48) * kRate22 / kRate48));
  const int span22 = static_cast<int>(std::llround(static_cast<double>(span48) * kRate22 / kRate48));
  auto probeRenderer22 = makeCrossfadeRenderer(out22, in22, outStart22, overlap22, span22, false, nullptr, nullptr);
  const auto probeWindows22 = probeRenderer22->renderAcousticProbe(0, overlap22);
  const WindowStats probe22 = analyzeMixWindows(probeWindows22);

  // (b1) ContinuousEngine at unity gain (1.0f) and (b2) at +3.0 dB max Android loudness gain (1.4125f).
  auto outTape = std::make_shared<TapeSource>();
  auto inTape = std::make_shared<TapeSource>();
  outTape->openOwned(out48.interleaved(), kRate48, "parity-out");
  inTape->openOwned(in48.interleaved(), kRate48, "parity-in");

  const WindowStats engineUnity = runEngine(outTape, inTape, out48, in48, 1.0f, outStart48, overlap48, span48);
  const WindowStats enginePlus3 = runEngine(outTape, inTape, out48, in48, kMaxLoudnessGain, outStart48, overlap48, span48);

  // Compare 48 kHz probe vs ContinuousEngine (unity) over the exact overlap windows [0, numOverlapWindows).
  const size_t overlapWindows48 = static_cast<size_t>(overlap48 / static_cast<int>(std::lround(0.1 * kRate48)));
  const size_t sharedWindows = std::min({overlapWindows48, probe48.lufs.size(), engineUnity.lufs.size()});
  if (sharedWindows == 0) {
    std::fprintf(stderr, "FAIL: no shared 48 kHz vs engine windows\n");
    return 1;
  }
  double probe48OverlapPower = 0.0;
  double engine1xOverlapPower = 0.0;
  double maxWinDelta48VsEngine = 0.0;
  for (size_t i = 0; i < sharedWindows; ++i) {
    probe48OverlapPower += std::pow(10.0, probe48.lufs[i] / 10.0);
    engine1xOverlapPower += std::pow(10.0, engineUnity.lufs[i] / 10.0);
    maxWinDelta48VsEngine = std::max(maxWinDelta48VsEngine, std::abs(probe48.lufs[i] - engineUnity.lufs[i]));
  }
  const double probe48OverlapLufs = 10.0 * std::log10(std::max(1e-12, probe48OverlapPower / sharedWindows));
  const double engine1xOverlapLufs = 10.0 * std::log10(std::max(1e-12, engine1xOverlapPower / sharedWindows));
  const double meanDelta48VsEngine = std::abs(probe48OverlapLufs - engine1xOverlapLufs);

  // Measure 22.05 kHz vs 48 kHz HF/filter delta (full overlap and first 400 ms where LPF24 is widest).
  const size_t probeShared = std::min({overlapWindows48, probe48.lufs.size(), probe22.lufs.size()});
  double probe22OverlapPower = 0.0;
  double maxWinDelta22Vs48 = 0.0;
  double earlySumDelta22Vs48 = 0.0;
  const size_t earlyCount = std::min<size_t>(4, probeShared);
  for (size_t i = 0; i < probeShared; ++i) {
    probe22OverlapPower += std::pow(10.0, probe22.lufs[i] / 10.0);
    const double d = std::abs(probe48.lufs[i] - probe22.lufs[i]);
    maxWinDelta22Vs48 = std::max(maxWinDelta22Vs48, d);
    if (i < earlyCount) earlySumDelta22Vs48 += d;
  }
  const double probe22OverlapLufs = 10.0 * std::log10(std::max(1e-12, probe22OverlapPower / probeShared));
  const double meanDelta22Vs48 = std::abs(probe48OverlapLufs - probe22OverlapLufs);
  const double earlyMeanDelta22Vs48 = earlyCount > 0 ? earlySumDelta22Vs48 / earlyCount : 0.0;
  const double tpDelta22Vs48 = probe48.maxTruePeakDbtp - probe22.maxTruePeakDbtp;

  std::printf(
      "probe48:  overlapLufs=%.3f dB  allMeanLufs=%.3f dB  maxTruePeak=%.3f dBTP  windows=%zu\n"
      "probe22:  overlapLufs=%.3f dB  allMeanLufs=%.3f dB  maxTruePeak=%.3f dBTP  windows=%zu\n"
      "engine1x: overlapLufs=%.3f dB  meanRms=%.3f dBFS  maxSample=%.5f  maxTruePeak=%.3f dBTP\n"
      "engine+3: overlapLufs=%.3f dB  meanRms=%.3f dBFS  maxSample=%.5f  maxTruePeak=%.3f dBTP\n"
      "parity 48k-probe vs engine(1x): meanDelta=%.3f dB  maxWinDelta=%.3f dB (limit <= 1.0 dB)\n"
      "delta  22.05k vs 48k (HF+LPF24): meanDelta=%.3f dB  maxWinDelta=%.3f dB  early400msDelta=%.3f dB  truePeakDelta=%+.3f dB\n",
      probe48OverlapLufs, probe48.meanLufs, probe48.maxTruePeakDbtp, probe48.lufs.size(),
      probe22OverlapLufs, probe22.meanLufs, probe22.maxTruePeakDbtp, probe22.lufs.size(),
      engine1xOverlapLufs, engineUnity.meanRmsDbfs, engineUnity.maxSamplePeak, engineUnity.maxTruePeakDbtp,
      enginePlus3.meanLufs, enginePlus3.meanRmsDbfs, enginePlus3.maxSamplePeak, enginePlus3.maxTruePeakDbtp,
      meanDelta48VsEngine, maxWinDelta48VsEngine,
      meanDelta22Vs48, maxWinDelta22Vs48, earlyMeanDelta22Vs48, tpDelta22Vs48);

  // Strict safety & parity assertions.
  if (engineUnity.maxSamplePeak > 0.92 || engineUnity.maxTruePeakDbtp > -0.8) {
    std::fprintf(stderr, "FAIL: engine unity peak exceeded limiter bound (sample=%.5f tp=%.3f dBTP)\n",
                 engineUnity.maxSamplePeak, engineUnity.maxTruePeakDbtp);
    return 1;
  }
  if (enginePlus3.maxSamplePeak > 0.92 || enginePlus3.maxTruePeakDbtp > -0.8) {
    std::fprintf(stderr, "FAIL: engine +3.0 dB peak exceeded limiter bound (sample=%.5f tp=%.3f dBTP)\n",
                 enginePlus3.maxSamplePeak, enginePlus3.maxTruePeakDbtp);
    return 1;
  }
  if (meanDelta48VsEngine > 1.0 || maxWinDelta48VsEngine > 1.0) {
    std::fprintf(stderr, "FAIL: 48 kHz probe vs engine parity exceeded 1.0 dB (mean=%.3f maxWin=%.3f)\n",
                 meanDelta48VsEngine, maxWinDelta48VsEngine);
    return 1;
  }
  return 0;
}
