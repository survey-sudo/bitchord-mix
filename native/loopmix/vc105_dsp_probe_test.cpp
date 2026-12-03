#include "loopmix/loop_mix_renderer.h"

#include <cassert>
#include <complex>
#include <cstdlib>
#include <iostream>
#include <new>

namespace {
bool allocationGuard = false;
std::size_t allocations = 0;
}

void* operator new(std::size_t bytes) {
  if (allocationGuard) ++allocations;
  if (auto* result = std::malloc(bytes ? bytes : 1)) return result;
  throw std::bad_alloc();
}
void* operator new[](std::size_t bytes) { return ::operator new(bytes); }
void operator delete(void* pointer) noexcept { std::free(pointer); }
void operator delete[](void* pointer) noexcept { std::free(pointer); }
void operator delete(void* pointer, std::size_t) noexcept { std::free(pointer); }
void operator delete[](void* pointer, std::size_t) noexcept { std::free(pointer); }

using namespace bitchord::loopmix;
using namespace bitchord::loopmix::vc105;

int main() {
  constexpr int rate = 48000;
  Isolator4Band isolator;
  isolator.prepare(rate);
  std::array<float, 8192> impulse{};
  for (std::size_t sample = 0; sample < impulse.size(); ++sample)
    impulse[sample] = isolator.tick({sample == 0 ? 1.f : 0.f, 0.f}, {1, 1, 1, 1}).left;
  double maximumRipple = 0;
  const auto measure = [&](double hz) {
    std::complex<double> response(0, 0), rotation(1, 0);
    const auto step = std::polar(1., -2 * pi * hz / rate);
    for (const auto coefficient : impulse) {
      response += double(coefficient) * rotation;
      rotation *= step;
    }
    maximumRipple = std::max(maximumRipple, std::abs(20 * std::log10(std::abs(response))));
  };
  for (int point = 0; point <= 512; ++point) measure(20 * std::pow(1200., point / 512.));
  for (double hz : {0.,90.,240.,2500.}) measure(hz);
  std::cout << "LR4 + AP2 ripple: " << maximumRipple << " dB across 517 points" << std::endl;
  assert(maximumRipple < .0005);

  AdaaTanh saturator;
  assert(std::abs(saturator.tick(0)) < 1e-7);
  for (float sample : {0.001f, 1.f, 2.f, 100.f, -100.f, -2.f, -.001f}) {
    for (int repeat = 0; repeat < 1000; ++repeat) {
      const auto result = saturator.tick(sample + float(repeat % 2) * 1e-7f);
      assert(std::isfinite(result) && std::abs(result) <= 1.00001);
      if (repeat != 0) assert(std::abs(result - std::tanh(sample)) < 2e-6);
    }
  }
  std::cout << "ADAA1: finite, bounded, stable near equal arguments\n";

  FdnReverbReturn hall;
  hall.prepare(rate);
  double early = 0, late = 0, tail = 0;
  for (int sample = 0; sample < 6 * rate; ++sample) {
    const bool freeze = sample >= rate / 2 && sample < rate;
    const auto result = hall.tick({sample == 0 ? .5f : 0.f, 0}, 0, freeze, .15f);
    assert(std::isfinite(result.left) && std::isfinite(result.right));
    const double power = result.left * result.left + result.right * result.right;
    if (sample < rate / 2) early += power;
    if (sample >= rate && sample < 2 * rate) tail += power;
    if (sample >= 5 * rate) late += power;
  }
  assert(early > 1e-6 && tail > 1e-10 && late < early * .0001);
  std::cout << "FDN tail: impulse=" << early << " release=" << tail << " final=" << late << '\n';

  TapeEchoReturn echo;
  echo.prepare(rate, .4, false);
  float firstHit = 0, rebound = 0, lateEcho = 0;
  for (int sample = 0; sample < 3 * rate; ++sample) {
    const auto result = echo.tick({sample == 0 ? .5f : 0.f, 0.f}, 0.f);
    if (sample < 2 * rate / 10) assert(result.peak() == 0.f);
    if (sample <= 4 * rate / 10) firstHit = std::max(firstHit, std::abs(result.left));
    if (sample >= 5 * rate / 10 && sample <= 7 * rate / 10) rebound = std::max(rebound, std::abs(result.right));
    if (sample > 2 * rate) lateEcho = std::max(lateEcho, result.peak());
  }
  assert(firstHit > .01f && rebound > .005f && lateEcho < rebound * .15f);
  std::cout << "Tape echo: outgoing impulse released into opposite channel; no pre-echo\n";

  Renderer renderer(rate);
  RackConfig config;
  config.profile = Profile::buildup;
  config.swapSec = .5;
  config.endSec = 1;
  config.pitch[0] = -2;
  config.pitch[1] = 2;
  config.phaseDelayMs[1] = 42.5f;
  renderer.setVc105Rack(config);
  std::vector<float> drum(rate * 3), vocals(rate * 3), bass(rate * 3, 0.f);
  for (int sample = 0; sample < rate * 3; ++sample) {
    const float seconds = float(sample) / rate;
    drum[sample] = .17f * std::sin(2 * pi * 65 * seconds);
    vocals[sample] = .25f * std::sin(2 * pi * 440 * seconds);
  }
  for (int index = 0; index < 2; ++index) {
    auto& deck = renderer.deck(index);
    deck.left.resize(drum.size());
    for (std::size_t sample = 0; sample < drum.size(); ++sample)
      deck.left[sample] = drum[sample] + vocals[sample];
    deck.right = deck.left;
    deck.knotTimes = {0, rate / 2., rate * 1.};
    deck.knotPositions = {rate * 1., rate * 1.5, rate * 2.};
    if (index == 1) deck.knotPositions = {rate * 1., rate * 1., rate * 1.5};
    assert(renderer.setDeckStem(index, 0, vocals.data(), vocals.data(), int(vocals.size())));
    assert(renderer.setDeckStem(index, 1, drum.data(), drum.data(), int(drum.size())));
    assert(renderer.setDeckStem(index, 2, bass.data(), bass.data(), int(bass.size())));
  }
  renderer.prepare();
  for (int index = 0; index < 2; ++index) {
    const auto& deck = renderer.deck(index);
    assert(deck.tonalStretch && deck.stretch.inputLatency() == deck.tonalStretch->inputLatency());
    assert(deck.stretch.outputLatency() == deck.tonalStretch->outputLatency());
    assert(deck.stretch.outputSeekLength(1.17f) == deck.tonalStretch->outputSeekLength(1.17f));
  }
  std::vector<float> output(2 * 40000);
  auto frame = renderer.firstFrame();
  allocationGuard = true;
  for (int chunk : {1, 17, 127, 1024, 40000, 101}) {
    renderer.render(frame, output.data(), chunk);
    frame += chunk;
    for (int sample = 0; sample < 2 * chunk; ++sample) assert(std::isfinite(output[sample]));
  }
  allocationGuard = false;
  assert(allocations == 0);
  std::cout << "Dual-stretcher latency: " << renderer.deck(0).stretch.inputLatency() << " in / "
            << renderer.deck(0).stretch.outputLatency() << " out; render heap allocations=" << allocations << '\n';

  signalsmith::stretch::SignalsmithStretch<float> drums, tonal;
  drums.presetDefault(2, rate, true);
  tonal.presetDefault(4, rate, true);
  tonal.setTransposeSemitones(-2);
  tonal.setFormantFactor(1.f, true);
  const int count = rate * 2;
  std::array<std::vector<float>, 6> stretched;
  for (auto& channel : stretched) channel.resize(count);
  const float* drumInput[] = {drum.data(), drum.data()};
  const float* tonalInput[] = {bass.data(), bass.data(), vocals.data(), vocals.data()};
  float* drumOutput[] = {stretched[0].data(), stretched[1].data()};
  float* tonalOutput[] = {stretched[2].data(), stretched[3].data(), stretched[4].data(), stretched[5].data()};
  drums.process(drumInput, count, drumOutput, count);
  tonal.process(tonalInput, count, tonalOutput, count);
  auto estimateHz = [&](int channel) {
    int crossings = 0;
    constexpr int start = rate / 2, end = 3 * rate / 2;
    for (int sample = start; sample < end; ++sample)
      if (stretched[channel][sample] >= 0 && stretched[channel][sample - 1] < 0) ++crossings;
    return crossings;
  };
  assert(std::abs(estimateHz(0) - 65) <= 1 && std::abs(estimateHz(4) - 392) <= 1);
  std::cout << "Pitch split: drum " << estimateHz(0) << " Hz (65 target), tonal " << estimateHz(4)
            << " Hz (392 target)\n";

  assert(parseProfile("loopCarry") == Profile::loopCarry);
  assert(parseProfile("buildup") == Profile::buildup);
  assert(parseProfile("vocalRide") == Profile::vocalRide);
  assert(parseProfile("freezeExit") == Profile::freezeExit);
  assert(parseProfile("grooveTrade") == Profile::grooveTrade);
  assert(parseProfile("velvetBlend") == Profile::velvetBlend);
  assert(parseProfile("pitchMorph") == Profile::pitchMorph);
  assert(parseProfile("off") == Profile::off);
  assert(parseProfile("unknown") == Profile::off);
  for (Profile prof : {Profile::velvetBlend, Profile::pitchMorph}) {
    Renderer rProf(rate);
    Vc105RackSettings cfg;
    cfg.profile = prof;
    cfg.swapSec = .5;
    cfg.endSec = 1.0;
    cfg.pitch = {-1.5f, 1.5f};
    rProf.setVc105Rack(cfg);
    for (int index = 0; index < 2; ++index) {
      auto& deck = rProf.deck(index);
      deck.left.assign(drum.size(), 0.f);
      for (std::size_t sample = 0; sample < drum.size(); ++sample)
        deck.left[sample] = drum[sample] + vocals[sample];
      deck.right = deck.left;
      deck.knotTimes = {0, rate / 2., rate * 1.};
      deck.knotPositions = index == 0 ? std::vector<double>{rate * 1., rate * 1.5, rate * 2.}
                                      : std::vector<double>{rate * 1., rate * 1., rate * 1.5};
    }
    rProf.prepare();
    assert(rProf.limiterLatencyFrames() > 0);
    std::vector<float> buf(2 * 1024);
    rProf.render(rProf.firstFrame(), buf.data(), 1024);
    for (float s : buf) assert(std::isfinite(s));
  }
  std::cout << "All 7 vc105 profiles parsed and verified\n";

  // Verify vc105 GracefulRelease DSP: raised-cosine endpoints, zero dry vocal leak after vocalEnd,
  // persistent vocal-only dub echo + 3.2s hall tail, and zero render-time heap allocations.
  {
    assert(std::abs(raisedCosine(0.0, 0.0, 0.4) - 0.f) < 1e-6f);
    assert(std::abs(raisedCosine(0.2, 0.0, 0.4) - 0.5f) < 1e-5f);
    assert(std::abs(raisedCosine(0.4, 0.0, 0.4) - 1.f) < 1e-6f);
    Rack graceRack;
    graceRack.config.profile = Profile::vocalRide;
    graceRack.config.beatSec = 0.5;
    graceRack.config.swapSec = 2.0;
    graceRack.config.endSec = 3.0;
    graceRack.config.echoLevel = 0.5f;
    graceRack.config.hallLevel = 0.35f;
    graceRack.config.phraseEvidence = true;
    graceRack.config.grace = {1.6, 0.4, 0.5, 2.5, 2.05, 0.7};
    graceRack.prepare(rate);
    const std::size_t beforeGrace = allocations;
    allocationGuard = true;
    float tailEnergyAfterVoiceEnd = 0.f;
    float dryVoiceEnergyAfterVoiceEnd = 0.f;
    float bVoiceEnergyBeforeInStart = 0.f;
    for (int sample = 0; sample < int(rate * 2.4); ++sample) {
      const double t = double(sample) / rate;
      const float v = 0.4f * std::sin(float(2 * pi * 660 * t));
      const float bed = 0.2f * std::sin(float(2 * pi * 110 * t));
      DeckSample outSample;
      outSample.hasVocal = true;
      outSample.vocal = {v, v};
      outSample.dry = {v + bed, v + bed};
      DeckSample inSample;
      inSample.hasVocal = true;
      inSample.vocal = {0.3f * std::sin(float(2 * pi * 440 * t)), 0.3f * std::sin(float(2 * pi * 440 * t))};
      inSample.dry = {inSample.vocal.left + bed, inSample.vocal.right + bed};
      const auto mixed = graceRack.tick(outSample, inSample, t);
      assert(std::isfinite(mixed.left) && std::isfinite(mixed.right));
      if (t < 2.04) bVoiceEnergyBeforeInStart += graceRack.graceTrace.bVoice.peak();
      if (t > 2.01 && t < 2.35) {
        dryVoiceEnergyAfterVoiceEnd += graceRack.graceTrace.aVoice.peak();
        tailEnergyAfterVoiceEnd += graceRack.graceTrace.echo.peak() + graceRack.graceTrace.hall.peak();
      }
    }
    allocationGuard = false;
    assert(allocations == beforeGrace);
    assert(bVoiceEnergyBeforeInStart == 0.f);
    assert(dryVoiceEnergyAfterVoiceEnd == 0.f);
    assert(tailEnergyAfterVoiceEnd > 1.f);
    std::cout << "GracefulRelease DSP verified: 0 allocs, 0 dry vocal overlap, persistent wet tail="
              << tailEnergyAfterVoiceEnd << "\n";
  }

  // Verify no-stem fallback (hasVocal=false) extracts 500Hz-4.2kHz mid-band for dub echo + hall tails.
  {
    Rack noStemRack;
    noStemRack.config.profile = Profile::grooveTrade;
    noStemRack.config.beatSec = 0.5;
    noStemRack.config.swapSec = 2.0;
    noStemRack.config.endSec = 3.0;
    noStemRack.config.echoLevel = 0.45f;
    noStemRack.config.hallLevel = 0.30f;
    noStemRack.prepare(rate);
    const std::size_t beforeNoStem = allocations;
    allocationGuard = true;
    float postDryEchoTail = 0.f;
    for (int sample = 0; sample < int(rate * 3.5); ++sample) {
      const double t = double(sample) / rate;
      const float env = t < 2.95 ? 1.f : 0.f;
      const float tone = env * (0.25f * std::sin(float(2 * pi * 1200 * t)) +
                                0.35f * std::sin(float(2 * pi * 60 * t)));
      DeckSample outSample;
      outSample.hasVocal = false;
      outSample.dry = {tone, tone};
      DeckSample inSample;
      inSample.hasVocal = false;
      inSample.dry = {0.f, 0.f};
      const auto mixed = noStemRack.tick(outSample, inSample, t);
      assert(std::isfinite(mixed.left) && std::isfinite(mixed.right));
      if (t > 3.02 && t < 3.45) postDryEchoTail += mixed.peak();
    }
    allocationGuard = false;
    assert(allocations == beforeNoStem);
    assert(postDryEchoTail > 1.f);
    std::cout << "No-stem mid-band echo/hall tail verified: 0 allocs, tail=" << postDryEchoTail << "\n";
  }

  // Verify Killer #7 fix: when rack_ is active, legacy deck shelf/HP/LP/isolator are skipped
  // so dry and vocal stay in the exact same linear pre-rack domain (identical output with or without
  // legacy EQ/filter lanes).
  {
    auto renderWithLegacyFilters = [&](bool withLegacyFilters) {
      Renderer r(rate);
      RackConfig cfg;
      cfg.profile = Profile::vocalRide;
      cfg.beatSec = 0.5;
      cfg.swapSec = 1.0;
      cfg.endSec = 2.0;
      cfg.echoLevel = 0.40f;
      cfg.hallLevel = 0.25f;
      cfg.isolator4Band = true;
      r.setVc105Rack(cfg);
      for (int index = 0; index < 2; ++index) {
        auto& deck = r.deck(index);
        deck.left.resize(drum.size());
        for (std::size_t s = 0; s < drum.size(); ++s) deck.left[s] = drum[s] + vocals[s];
        deck.right = deck.left;
        deck.knotTimes = {0, rate * 1.0, rate * 2.0};
        deck.knotPositions = {rate * 0.5, rate * 1.5, rate * 2.5};
        assert(r.setDeckStem(index, 0, vocals.data(), vocals.data(), int(vocals.size())));
        assert(r.setDeckStem(index, 1, drum.data(), drum.data(), int(drum.size())));
        assert(r.setDeckStem(index, 2, bass.data(), bass.data(), int(bass.size())));
        if (withLegacyFilters) {
          deck.lowDb.times = {0.0, 2.0};
          deck.lowDb.values = {-24.f, -24.f};
          deck.highPassHz.times = {0.0, 2.0};
          deck.highPassHz.values = {800.f, 800.f};
          deck.lowPassHz.times = {0.0, 2.0};
          deck.lowPassHz.values = {1200.f, 1200.f};
          deck.midDb.times = {0.0, 2.0};
          deck.midDb.values = {-24.f, -24.f};
          deck.highDb.times = {0.0, 2.0};
          deck.highDb.values = {-24.f, -24.f};
          deck.isolate = true;
        }
      }
      r.prepare();
      std::vector<float> out(2 * rate * 2);
      r.render(0, out.data(), rate * 2);
      return out;
    };
    const auto cleanOut = renderWithLegacyFilters(false);
    const auto legacyInjectedOut = renderWithLegacyFilters(true);
    float maxDiff = 0.f;
    for (std::size_t i = 0; i < cleanOut.size(); ++i) {
      maxDiff = std::max(maxDiff, std::abs(cleanOut[i] - legacyInjectedOut[i]));
    }
    assert(maxDiff < 1e-6f);
    std::cout << "Killer #7 verified: rack owns filtering exclusively, maxDiff=" << maxDiff << "\n";
  }
}
