// BitChord 10C: phone-speaker transducer trims (240 Hz bass swap + 160 Hz bus HPF).
// Verifies bit-exact bypass on non-phone defaults, steady-state response, and click-free
// route toggles on both the isolator/HPF primitives and ContinuousEngine's output bus.
#include "loopmix/club_dsp_rack.h"
#include "loopmix/continuous_engine.h"
#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <memory>
#include <vector>

namespace lm = bitchord::loopmix;
using namespace bitchord::loopmix::vc108;
using lm::ContinuousEngine;
using lm::TapeSource;

namespace {

constexpr int kRate = 48000;

float sine(int frame, float hz, int rate = kRate, float amplitude = 1.f) {
  return amplitude * float(std::sin(2 * kPi * hz * frame / rate));
}

double db(double gain) { return 20 * std::log10(std::max(1e-12, gain)); }

bool sameBits(float a, float b) { return std::memcmp(&a, &b, sizeof(float)) == 0; }

void hpfBypassIsBitExact() {
  TransducerHighPass hpf;
  hpf.prepare(kRate);
  uint32_t rng = 0x12345678u;
  for (int i = 0; i < 4096; ++i) {
    rng = rng * 1664525u + 1013904223u;
    const float left = float(int32_t(rng)) / 2147483648.f;
    rng = rng * 1664525u + 1013904223u;
    const float right = float(int32_t(rng)) / 2147483648.f;
    const Stereo input{left, right};
    const Stereo output = hpf.process(input);
    assert(sameBits(output.left, input.left) && sameBits(output.right, input.right));
    assert(hpf.wet() == 0.f && !hpf.enabled());
  }
  // Explicitly asking for 0 Hz (the non-phone trim) keeps the bit-exact bypass.
  hpf.setTarget(0.f);
  const Stereo impulse{.75f, -.25f};
  const Stereo bypass = hpf.process(impulse);
  assert(sameBits(bypass.left, impulse.left) && sameBits(bypass.right, impulse.right));
  // Invalid / non-finite targets also release the filter rather than producing NaN.
  hpf.setTarget(-10.f);
  hpf.setTarget(std::numeric_limits<float>::quiet_NaN());
  const Stereo released = hpf.process(impulse);
  assert(sameBits(released.left, impulse.left) && sameBits(released.right, impulse.right));
  std::printf("TransducerHighPass bypass is bit-exact\n");
}

void lr4DefaultIsBitExact() {
  LR4Isolator legacy;
  legacy.prepare(kRate);
  LR4Isolator explicit150;
  explicit150.prepare(kRate, {1, 1, 1, 1}, 150.0);
  LR4Isolator nanDefault;
  nanDefault.prepare(kRate, {1, 1, 1, 1}, std::numeric_limits<double>::quiet_NaN());
  uint32_t rng = 0x9e3779b9u;
  for (int frame = 0; frame < kRate; ++frame) {
    rng = rng * 1664525u + 1013904223u;
    const float left = float(int32_t(rng)) / 2147483648.f * .5f;
    rng = rng * 1664525u + 1013904223u;
    const float right = float(int32_t(rng)) / 2147483648.f * .5f;
    const Stereo input{left, right};
    // Exercise neutral, bass swap, and lowCutSkirt (subKill_ at 400 Hz for 150 Hz crossover).
    const std::array<float, 4> target = frame < kRate / 4 ? std::array<float, 4>{1, 1, 1, 1}
        : frame < kRate / 2 ? std::array<float, 4>{0, 1, 1, 1}
        : frame < 3 * kRate / 4 ? std::array<float, 4>{.4f, .8f, 1.1f, .9f}
        : std::array<float, 4>{0, 0, 0, 0};
    const bool lowCutSkirt = (frame / 2048) % 2 == 0;
    const Stereo a = legacy.process(input, target, lowCutSkirt);
    const Stereo b = explicit150.process(input, target, lowCutSkirt);
    const Stereo c = nanDefault.process(input, target, lowCutSkirt);
    assert(sameBits(a.left, b.left) && sameBits(a.right, b.right));
    assert(sameBits(a.left, c.left) && sameBits(a.right, c.right));
  }
  std::printf("LR4Isolator 150 Hz default is bit-exact\n");
}

double lr4BassSwapResponse(float hz, double lowCrossoverHz, bool lowCutSkirt) {
  LR4Isolator isolator;
  isolator.prepare(kRate, {1, 1, 1, 1}, lowCrossoverHz);
  const std::array<float, 4> target{0, 1, 1, 1};
  double inputEnergy = 0, outputEnergy = 0;
  for (int frame = 0; frame < 2 * kRate; ++frame) {
    const float signal = sine(frame, hz, kRate, .2f);
    const Stereo out = isolator.process({signal, -signal}, target, lowCutSkirt);
    if (frame >= kRate) {
      inputEnergy += 2 * signal * signal;
      outputEnergy += out.left * out.left + out.right * out.right;
    }
  }
  return db(std::sqrt(outputEnergy / inputEnergy));
}

void lr4BassSwapAt240Hz() {
  for (const bool lowCutSkirt : {false, true}) {
    const double at150 = lr4BassSwapResponse(200.f, 150.0, lowCutSkirt);
    const double at240 = lr4BassSwapResponse(200.f, 240.0, lowCutSkirt);
    std::printf("LR4 bass swap 200 Hz: 150 Hz %.2f dB, 240 Hz %.2f dB (lowCutSkirt=%d)\n",
                at150, at240, int(lowCutSkirt));
    assert(at240 < at150 - 3.0);
    assert(at240 < -8.0);
  }
  // The sub-kill skirt scales with the crossover: 240 Hz -> max(400, 432) Hz.
  const double skirt150 = lr4BassSwapResponse(400.f, 150.0, true);
  const double skirt240 = lr4BassSwapResponse(400.f, 240.0, true);
  std::printf("LR4 low-cut skirt 400 Hz: 150 Hz %.2f dB, 240 Hz %.2f dB\n", skirt150, skirt240);
  assert(skirt240 <= skirt150);
}

double hpfResponse(float hz) {
  TransducerHighPass hpf;
  hpf.prepare(kRate);
  hpf.setTarget(160.f);
  double inputEnergy = 0, outputEnergy = 0;
  for (int frame = 0; frame < 3 * kRate; ++frame) {
    const float signal = sine(frame, hz, kRate, .2f);
    const Stereo out = hpf.process({signal, -signal});
    if (frame >= kRate) {
      inputEnergy += 2 * signal * signal;
      outputEnergy += out.left * out.left + out.right * out.right;
    }
  }
  return db(std::sqrt(outputEnergy / inputEnergy));
}

void hpf160Response() {
  const double low = hpfResponse(60.f);
  const double mid = hpfResponse(1000.f);
  std::printf("TransducerHighPass 160 Hz: 60 Hz %.2f dB, 1000 Hz %.3f dB\n", low, mid);
  assert(low < -24.0);
  assert(std::abs(mid) <= .2);
}

std::shared_ptr<TapeSource> sineTape(float hz, int frames, float amplitude, float rightSign = -1.f) {
  std::vector<float> pcm(static_cast<size_t>(frames) * 2);
  for (int i = 0; i < frames; ++i) {
    const float signal = sine(i, hz, kRate, amplitude);
    pcm[static_cast<size_t>(i) * 2] = signal;
    pcm[static_cast<size_t>(i) * 2 + 1] = rightSign * signal;
  }
  auto tape = std::make_shared<TapeSource>();
  tape->openOwned(std::move(pcm), kRate, "sine" + std::to_string(int(hz)));
  return tape;
}

struct EngineRun {
  std::vector<float> out;
  std::vector<float> pre;
};

EngineRun runEngine(ContinuousEngine& engine, const std::shared_ptr<TapeSource>& tape, int frames) {
  engine.loadActiveDeck(tape, 0, 1.f, 1);
  engine.drainStopped();
  EngineRun run;
  run.out.assign(static_cast<size_t>(frames) * 2, 0.f);
  run.pre.assign(static_cast<size_t>(frames) * 2, 0.f);
  for (int done = 0; done < frames;) {
    const int chunk = std::min(1024, frames - done);
    engine.renderBlock(run.out.data() + static_cast<size_t>(done) * 2, chunk,
                       run.pre.data() + static_cast<size_t>(done) * 2);
    done += chunk;
  }
  return run;
}

void engineDefaultIsBitExact() {
  constexpr int frames = 8192;
  const auto tape = sineTape(110.f, frames, .2f);
  ContinuousEngine untouched(kRate);
  const EngineRun a = runEngine(untouched, tape, frames);
  ContinuousEngine explicitZero(kRate);
  explicitZero.setTransducerHighPassHz(0.f);
  const EngineRun b = runEngine(explicitZero, tape, frames);
  ContinuousEngine negative(kRate);
  negative.setTransducerHighPassHz(-160.f);
  const EngineRun c = runEngine(negative, tape, frames);
  for (size_t i = 0; i < a.out.size(); ++i) {
    assert(sameBits(a.out[i], b.out[i]));
    assert(sameBits(a.out[i], c.out[i]));
    assert(sameBits(a.pre[i], b.pre[i]));
    assert(sameBits(a.pre[i], c.pre[i]));
  }
  // Solo bit-transparency: pre-limiter bus is exactly tape * gain (the tape itself, gain 1).
  for (int i = 0; i < frames; ++i) {
    const float signal = sine(i, 110.f, kRate, .2f);
    assert(sameBits(a.pre[static_cast<size_t>(i) * 2], signal));
    assert(sameBits(a.pre[static_cast<size_t>(i) * 2 + 1], -signal));
  }
  std::printf("ContinuousEngine default bus HPF is bit-exact and pre-limiter solo is transparent\n");
}

double engineResponse(float hz, float highPassHz) {
  constexpr int frames = 2 * kRate;
  const auto tape = sineTape(hz, frames, .2f);
  ContinuousEngine engine(kRate);
  engine.setTransducerHighPassHz(highPassHz);
  const EngineRun run = runEngine(engine, tape, frames);
  double inputEnergy = 0, outputEnergy = 0;
  for (int i = kRate; i < frames; ++i) {
    const float signal = sine(i, hz, kRate, .2f);
    inputEnergy += 2 * signal * signal;
    outputEnergy += run.out[static_cast<size_t>(i) * 2] * run.out[static_cast<size_t>(i) * 2] +
                    run.out[static_cast<size_t>(i) * 2 + 1] * run.out[static_cast<size_t>(i) * 2 + 1];
  }
  return db(std::sqrt(outputEnergy / inputEnergy));
}

void engineHighPass160() {
  const double low = engineResponse(60.f, 160.f);
  const double mid = engineResponse(1000.f, 160.f);
  const double bypassLow = engineResponse(60.f, 0.f);
  std::printf("ContinuousEngine bus HPF 160 Hz: 60 Hz %.2f dB (bypass %.2f dB), 1000 Hz %.3f dB\n",
              low, bypassLow, mid);
  assert(low < -24.0);
  assert(std::abs(bypassLow) < .05);
  assert(std::abs(mid) <= .2);
}

void engineToggleIsClickFree() {
  constexpr int frames = 2 * kRate;
  constexpr float amplitude = .3f;
  const auto tape = sineTape(60.f, frames, amplitude, 1.f);
  ContinuousEngine engine(kRate);
  engine.loadActiveDeck(tape, 0, 1.f, 1);
  engine.drainStopped();
  std::vector<float> out(static_cast<size_t>(frames) * 2, 0.f);
  int done = 0;
  auto renderUntil = [&](int target) {
    while (done < target) {
      const int chunk = std::min(1024, target - done);
      engine.renderBlock(out.data() + static_cast<size_t>(done) * 2, chunk, nullptr);
      done += chunk;
    }
  };
  // Bypass -> 160 Hz mid-stream -> bypass again, exactly like a route change.
  renderUntil(kRate * 3 / 10);
  engine.setTransducerHighPassHz(160.f);
  renderUntil(kRate * 13 / 10);
  engine.setTransducerHighPassHz(0.f);
  renderUntil(frames);

  float largestStep = 0, largestInputStep = 0;
  for (int i = 1; i < frames; ++i) {
    for (int channel = 0; channel < 2; ++channel) {
      const size_t at = static_cast<size_t>(i) * 2 + channel;
      largestStep = std::max(largestStep, std::abs(out[at] - out[at - 2]));
    }
    const float now = sine(i, 60.f, kRate, amplitude);
    const float before = sine(i - 1, 60.f, kRate, amplitude);
    largestInputStep = std::max(largestInputStep, std::abs(now - before));
  }
  std::printf("ContinuousEngine HPF toggle: max step %.6f, source step %.6f (ratio %.2f)\n",
              largestStep, largestInputStep, largestStep / largestInputStep);
  assert(largestStep < 2.f * largestInputStep);

  // After the 20 ms release the bus is bit-exactly dry again (the limiter adds only its fixed delay).
  const int latency = engine.limiterLatencyFrames();
  const int releasedAt = kRate * 13 / 10 + int(.020f * kRate) + latency + 8;
  int compared = 0;
  for (int i = releasedAt; i < frames; ++i) {
    const float dry = sine(i - latency, 60.f, kRate, amplitude);
    assert(sameBits(out[static_cast<size_t>(i) * 2], dry));
    compared++;
  }
  assert(compared > kRate / 4);
  std::printf("ContinuousEngine HPF release returns to bit-exact dry (%d frames)\n", compared);
}

double busTrimResponse(float hz, bool antiPhase, int which) {
  // which: 0 mono-bass only, 1 presence only, 2 presence+dip, 3 shelf only.
  TransducerBusTrim trim;
  trim.prepare(kRate);
  if (which == 0) trim.setMonoBass(true);
  if (which == 1) trim.setPresenceDb(1.5f);
  if (which == 2) { trim.setPresenceDb(1.5f); trim.setMidDipDb(-1.5f); }
  if (which == 3) trim.setHighShelfDb(-1.5f);
  double inputEnergy = 0, outputEnergy = 0;
  for (int frame = 0; frame < 3 * kRate; ++frame) {
    const float signal = sine(frame, hz, kRate, .2f);
    const Stereo out = trim.process({signal, antiPhase ? -signal : signal});
    if (frame >= 2 * kRate) {
      inputEnergy += 2 * signal * signal;
      outputEnergy += out.left * out.left + out.right * out.right;
    }
  }
  return db(std::sqrt(outputEnergy / inputEnergy));
}

void busTrimBypassIsBitExact() {
  TransducerBusTrim trim;
  trim.prepare(kRate);
  uint32_t rng = 0x2468ace0u;
  for (int i = 0; i < 4096; ++i) {
    rng = rng * 1664525u + 1013904223u;
    const float left = float(int32_t(rng)) / 2147483648.f;
    rng = rng * 1664525u + 1013904223u;
    const float right = float(int32_t(rng)) / 2147483648.f;
    const Stereo out = trim.process({left, right});
    assert(sameBits(out.left, left) && sameBits(out.right, right));
    assert(trim.idle());
  }
  // Explicit zeros and non-finite amounts keep the bit-exact bypass.
  trim.setMonoBass(false);
  trim.setPresenceDb(0.f);
  trim.setMidDipDb(std::numeric_limits<float>::quiet_NaN());
  trim.setHighShelfDb(-0.f);
  const Stereo impulse{.75f, -.25f};
  const Stereo out = trim.process(impulse);
  assert(sameBits(out.left, impulse.left) && sameBits(out.right, impulse.right));
  std::printf("TransducerBusTrim bypass is bit-exact\n");
}

void busTrimMonoBassResponse() {
  const double antiLow = busTrimResponse(100.f, true, 0);
  const double inLow = busTrimResponse(100.f, false, 0);
  const double antiHigh = busTrimResponse(1000.f, true, 0);
  std::printf("Mono-bass: anti-phase 100 Hz %.2f dB, in-phase 100 Hz %.2f dB, anti-phase 1 kHz %.2f dB\n",
              antiLow, inLow, antiHigh);
  assert(antiLow < -20.0);          // <300 Hz is summed to mono: anti-phase cancels
  assert(std::abs(inLow) <= 1.0);   // in-phase low band rides the LR sum at ~unity
  assert(std::abs(antiHigh) <= 1.5); // >=300 Hz stereo untouched
}

void busTrimPresenceAndDipComposition() {
  const double presenceOnly = busTrimResponse(2500.f, false, 1);
  const double bothAtPresence = busTrimResponse(2500.f, false, 2);
  const double bothAtMid = busTrimResponse(1100.f, false, 2);
  const double bothAt500 = busTrimResponse(500.f, false, 2);
  const double bothAt2000 = busTrimResponse(2000.f, false, 2);
  std::printf("Presence+dip: 500 Hz %.2f dB, 1100 Hz %.2f dB, 2000 Hz %.2f dB, 2500 Hz (both) %.2f dB (presence only %.2f dB)\n",
              bothAt500, bothAtMid, bothAt2000, bothAtPresence, presenceOnly);
  assert(presenceOnly > 0.9 && presenceOnly < 2.1);
  // Composition contract: the 1.1 kHz dip must not erase the 2.5 kHz lift.
  assert(bothAtPresence > 0.7 && bothAtPresence < 1.9);
  assert(bothAtMid < -0.8 && bothAtMid > -2.0);
  assert(bothAt500 < -0.4);
  // 2000 Hz sits between the dip centre (1.1 kHz) and presence centre (2.5 kHz):
  // measured net +0.41 dB (presence skirt minus dip tail) is the intended blend.
  assert(bothAt2000 < 0.6);
}

void busTrimShelfResponse() {
  const double air = busTrimResponse(18000.f, false, 3);
  const double mid = busTrimResponse(1000.f, false, 3);
  std::printf("BT high shelf: 18 kHz %.2f dB, 1 kHz %.3f dB\n", air, mid);
  assert(air < -0.9 && air > -2.2);
  assert(std::abs(mid) <= 0.3);
}

void engineBusTrimGating() {
  constexpr int frames = 8192;
  const auto tape = sineTape(100.f, frames, .2f);  // anti-phase stereo (rightSign -1)
  ContinuousEngine untouched(kRate);
  const EngineRun a = runEngine(untouched, tape, frames);
  ContinuousEngine explicitOff(kRate);
  explicitOff.setTransducerBusTrim(false, 0.f, 0.f, 0.f);
  const EngineRun b = runEngine(explicitOff, tape, frames);
  for (size_t i = 0; i < a.out.size(); ++i) {
    assert(sameBits(a.out[i], b.out[i]));
    assert(sameBits(a.pre[i], b.pre[i]));
  }
  // Presence/dip/shelf are overlap-gated: solo playback stays bit-exact even when set.
  ContinuousEngine soloGated(kRate);
  soloGated.setTransducerBusTrim(false, 1.5f, -1.5f, -1.5f);
  const EngineRun c = runEngine(soloGated, tape, frames);
  for (size_t i = 0; i < a.out.size(); ++i) {
    assert(sameBits(a.out[i], c.out[i]));
    assert(sameBits(a.pre[i], c.pre[i]));
  }
  // Mono-bass is a bus trim (not overlap-gated): anti-phase 100 Hz cancels on speaker.
  ContinuousEngine mono(kRate);
  mono.setTransducerBusTrim(true, 0.f, 0.f, 0.f);
  const EngineRun m = runEngine(mono, tape, frames);
  double dryEnergy = 0, outEnergy = 0;
  for (int i = kRate / 2; i < frames; ++i) {
    dryEnergy += a.out[static_cast<size_t>(i) * 2] * a.out[static_cast<size_t>(i) * 2];
    outEnergy += m.out[static_cast<size_t>(i) * 2] * m.out[static_cast<size_t>(i) * 2];
  }
  const double monoDb = db(std::sqrt(outEnergy / dryEnergy));
  std::printf("ContinuousEngine mono-bass anti-phase 100 Hz: %.2f dB vs dry\n", monoDb);
  assert(monoDb < -20.0);
  std::printf("ContinuousEngine bus-trim gating passed (solo bit-exact, mono-bass live)\n");
}

void flangerCapAndStemFloorClamps() {
  lm::Renderer renderer(kRate);
  assert(std::abs(renderer.flangerFeedbackCap(0) - 0.72f) < 1e-6f);
  renderer.setFlangerFeedbackCap(0.65f);
  assert(std::abs(renderer.flangerFeedbackCap(0) - 0.65f) < 1e-6f);
  assert(std::abs(renderer.flangerFeedbackCap(1) - 0.65f) < 1e-6f);
  renderer.setFlangerFeedbackCap(0.9f);
  assert(std::abs(renderer.flangerFeedbackCap(0) - 0.72f) < 1e-6f);
  renderer.setFlangerFeedbackCap(std::numeric_limits<float>::quiet_NaN());
  assert(std::abs(renderer.flangerFeedbackCap(0) - 0.72f) < 1e-6f);

  lm::Flanger flanger;
  flanger.setupLane(kRate);
  flanger.feedbackCap = 0.65f;
  float wetL = 0, wetR = 0;
  for (int i = 0; i < 256; ++i) {
    flanger.applyLane(.1f, .1f, .5f, .72f, 4.0, wetL, wetR, float(kRate));
  }
  std::printf("Flanger lane feedback with 0.65 cap: smoothed %.4f (requested 0.72)\n",
              double(flanger.smoothedFeedback));
  assert(flanger.smoothedFeedback <= 0.65f + 1e-4f);

  assert(renderer.stemGainFloor(0) == 0.f);
  renderer.setStemGainFloor(0, 0.5011872f);
  assert(std::abs(renderer.stemGainFloor(0) - 0.5011872f) < 1e-6f);
  assert(renderer.stemGainFloor(1) == 0.f);
  renderer.setStemGainFloor(0, 2.f);
  assert(renderer.stemGainFloor(0) == 1.f);
  renderer.setStemGainFloor(0, std::numeric_limits<float>::quiet_NaN());
  assert(renderer.stemGainFloor(0) == 0.f);
  renderer.setStemGainFloor(7, 0.5f);  // ignored, no crash
  assert(renderer.stemGainFloor(7) == 0.f);
  std::printf("Flanger cap and stem-gain floor clamps passed\n");
}

void rackBassSwapValidation() {
  lm::Vc108RackSettings config;
  config.unified = true;
  assert(config.bassSwapHz == 150.f);
  assert(config.valid());
  config.bassSwapHz = 240.f;
  assert(config.valid());
  config.bassSwapHz = 0.f;
  assert(config.valid());
  config.bassSwapHz = 79.f;
  assert(!config.valid());
  config.bassSwapHz = 401.f;
  assert(!config.valid());
  config.bassSwapHz = std::numeric_limits<float>::quiet_NaN();
  assert(!config.valid());
  config.bassSwapHz = 150.f;
  lm::Renderer renderer(kRate);
  assert(renderer.setVc108Rack(config));
  renderer.setBassSwapHz(240.f);
  renderer.setBassSwapHz(10.f);    // ignored, stays 240
  renderer.setBassSwapHz(500.f);   // ignored, stays 240
  renderer.setBassSwapHz(0.f);     // selects the 150 Hz default
  std::printf("Vc108RackSettings bassSwapHz validation passed\n");
}

}  // namespace

int main() {
  hpfBypassIsBitExact();
  lr4DefaultIsBitExact();
  lr4BassSwapAt240Hz();
  hpf160Response();
  engineDefaultIsBitExact();
  engineHighPass160();
  engineToggleIsClickFree();
  busTrimBypassIsBitExact();
  busTrimMonoBassResponse();
  busTrimPresenceAndDipComposition();
  busTrimShelfResponse();
  engineBusTrimGating();
  flangerCapAndStemFloorClamps();
  rackBassSwapValidation();
  std::puts("transducer trim test passed");
  return 0;
}
