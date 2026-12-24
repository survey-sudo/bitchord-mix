#include "loopmix/loop_mix_renderer.h"

#include <cassert>
#include <chrono>
#include <cstdlib>
#include <cstdio>
#include <ctime>
#include <new>

namespace lm = bitchord::loopmix;
using namespace bitchord::loopmix::vc108;
using bitchord::loopmix::Renderer;
using bitchord::loopmix::Vc108RackSettings;
using bitchord::loopmix::AcousticProbeWindow;

static bool countAllocations = false;
static size_t allocations = 0;

void* operator new(size_t bytes) {
  if (countAllocations) ++allocations;
  if (void* result = std::malloc(std::max<size_t>(1, bytes))) return result;
  throw std::bad_alloc();
}
void* operator new[](size_t bytes) { return ::operator new(bytes); }
void operator delete(void* ptr) noexcept { std::free(ptr); }
void operator delete[](void* ptr) noexcept { std::free(ptr); }
void operator delete(void* ptr, size_t) noexcept { std::free(ptr); }
void operator delete[](void* ptr, size_t) noexcept { std::free(ptr); }

namespace {

float sine(int frame, float hz, int rate, float amplitude = 1.f) {
  return amplitude * float(std::sin(2 * kPi * hz * frame / rate));
}

double db(double gain) { return 20 * std::log10(std::max(1e-12, gain)); }

double levelAt(const std::vector<float>& pcm, int rate, float hz, double startSec, double endSec);

template <class Tick>
double response(int rate, float hz, Tick tick) {
  double inputEnergy = 0, outputEnergy = 0;
  for (int frame = 0; frame < 2 * rate; ++frame) {
    const float signal = sine(frame, hz, rate, .2f);
    const auto out = tick(Stereo{signal, -signal});
    if (frame >= rate) {
      inputEnergy += 2 * signal * signal;
      outputEnergy += out.left * out.left + out.right * out.right;
    }
  }
  return db(std::sqrt(outputEnergy / inputEnergy));
}

void isolator(int rate) {
  LR4Isolator iso;
  iso.prepare(rate);
  const Stereo impulse{.75f, -.25f};
  const auto bypass = iso.process(impulse);
  assert(bypass.left == impulse.left && bypass.right == impulse.right);
  double deviation = 0;
  for (float hz : {20.f, 40.f, 150.f, 400.f, 650.f, 1500.f, 3500.f, 10000.f, 20000.f}) {
    constexpr std::array<float, 4> activeUnity{.9998f, .9998f, .9998f, .9998f};
    iso.prepare(rate, activeUnity);
    const double result = response(rate, hz, [&](Stereo in) { return iso.process(in, activeUnity); });
    deviation = std::max(deviation, std::abs(result - db(activeUnity[0])));
  }
  assert(deviation < .05);
  std::printf("LR4 active unity maximum deviation %.6f dB at %d Hz\n", deviation, rate);
  iso.prepare(rate);
  const auto silence = response(rate, 150, [&](Stereo in) { return iso.process(in, {0, 0, 0, 0}); });
  assert(silence < -100);
  iso.prepare(rate);
  const auto lowKill = response(rate, 40, [&](Stereo in) { return iso.process(in, {0, 1, 1, 1}); });
  assert(lowKill < -40);
  LR4Isolator reference;
  iso.prepare(rate);
  reference.prepare(rate);
  for (int frame = 0; frame < rate / 2; ++frame) {
    const Stereo in{sine(frame, 60, rate), sine(frame, 90, rate)};
    const auto out = iso.process(in, frame < rate / 4 ? std::array<float, 4>{1, 1, 1, 1}
                                                     : std::array<float, 4>{0, 0, 0, 0});
    const auto ref = reference.process(in);
    if (frame == rate / 4) assert(std::abs(out.left - ref.left) < .006f);
  }
}

void isolatorReturnToBypass(int rate) {
  LR4Isolator iso;
  iso.prepare(rate, {.6f, 1.f, 1.f, 1.f});
  float previous = 0, previousInput = 0, largestStep = 0, sourceStep = 0;
  const int neutralAt = rate / 2;
  const int rampFrames = rate / 50;
  for (int frame = 0; frame < neutralAt + rate / 20; ++frame) {
    const float input = sine(frame, 400, rate, .5f);
    const float progress = std::clamp(float(frame - (neutralAt - rampFrames)) / rampFrames, 0.f, 1.f);
    const auto out = iso.process({input, -.7f * input}, {.6f + .4f * progress, 1.f, 1.f, 1.f});
    assert(std::isfinite(out.left) && std::isfinite(out.right));
    if (frame >= neutralAt - rampFrames) {
      largestStep = std::max(largestStep, std::abs(out.left - previous));
      sourceStep = std::max(sourceStep, std::abs(input - previousInput));
    }
    if (frame > neutralAt + rate / 25) {
      assert(out.left == input && out.right == -.7f * input);
    }
    previous = out.left;
    previousInput = input;
  }
  std::printf("LR4 bypass return maximum step %.6f, source %.6f at %d Hz\n", largestStep, sourceStep, rate);
  assert(largestStep < 3.f * sourceStep);
}

void filter(int rate) {
  ClubSvfFilter svf;
  const auto gain = [&](FilterMode mode, float freq) {
    svf.prepare(rate, mode, 1000);
    return response(rate, freq, [&](Stereo in) { return svf.process(in, mode, 1000); });
  };
  assert(gain(FilterMode::HPF, 80) < -40);
  assert(std::abs(gain(FilterMode::HPF, 6500)) < .5);
  assert(gain(FilterMode::LPF, 6500) < -30);
  assert(std::abs(gain(FilterMode::LPF, 80)) < .5);
  assert(gain(FilterMode::SPLIT_MID, 1000) < -12);
  assert(std::abs(gain(FilterMode::SPLIT_MID, 100)) < .3);
  assert(std::abs(gain(FilterMode::SPLIT_MID, 5500)) < .5);
}

void filter24(int rate) {
  ClubSvfFilter svf;
  const auto gain = [&](FilterMode mode, float cutoff, float freq, float warmth = 0.f) {
    svf.prepare(rate, mode, cutoff);
    return response(rate, freq, [&](Stereo in) { return svf.process(in, mode, cutoff, 1.2f, warmth); });
  };
  // Fully open: the 24 dB/oct mode must be a bit-exact zero-CPU bypass.
  svf.prepare(rate, FilterMode::LPF24, 18000);
  const Stereo impulse{.5f, -.25f};
  const auto open = svf.process(impulse, FilterMode::LPF24, 18000, 1.6f);
  assert(open.left == impulse.left && open.right == impulse.right);
  // Cascaded 24 dB/oct rolls off markedly faster than the 12 dB/oct mode.
  const auto twelve = gain(FilterMode::LPF, 1000, 6000);
  const auto twentyFour = gain(FilterMode::LPF24, 1000, 6000);
  assert(twentyFour < twelve - 10 && twentyFour < -25);
  // +1.5 dB lower-mid warmth only while the muffle is engaged.
  const auto warm = gain(FilterMode::LPF24, 1000, 1000, 1.f);
  const auto plain = gain(FilterMode::LPF24, 1000, 1000, 0.f);
  const double warmthDb = warm - plain;
  assert(warmthDb > .9 && warmthDb < 2.1);
  const auto openWarm = gain(FilterMode::LPF24, 16000, 1000, 1.f);
  const auto openPlain = gain(FilterMode::LPF24, 16000, 1000, 0.f);
  assert(std::abs(openWarm - openPlain) < .1);
  std::printf("LPF24 6 kHz %.2f dB vs LPF %.2f dB; mid warmth +%.3f dB; open warmth %.4f dB\n",
      twentyFour, twelve, warmthDb, openWarm - openPlain);
}

void riserImpact(int rate) {
  ClubRiserImpactUnit unit;
  unit.prepare(rate, 5);
  allocations = 0;
  countAllocations = true;
  double early = 0, late = 0, dot = 0, sumL2 = 0, sumR2 = 0, mid2 = 0, side2 = 0;
  float peak = 0, previous = 0;
  for (int frame = 0; frame < 2 * rate; ++frame) {
    const float t = float(frame) / rate;
    const float amount = .65f * std::min(1.f, t / .2f);
    const float progress = std::clamp(t / 2.f, 0.f, 1.f);
    const auto out = unit.process(amount, progress, std::fmod(t / .5f, 1.f), false, 1.f);
    peak = std::max(peak, out.peak());
    const float delta = out.left - previous;
    previous = out.left;
    if (frame < rate / 2) early += delta * delta;
    if (frame > 3 * rate / 2) late += delta * delta;
    dot += double(out.left) * out.right;
    sumL2 += double(out.left) * out.left;
    sumR2 += double(out.right) * out.right;
    const double mid = .5 * (out.left + out.right);
    const double side = .5 * (out.left - out.right);
    mid2 += mid * mid;
    side2 += side * side;
  }
  countAllocations = false;
  assert(allocations == 0);
  assert(db(peak) > -20.0 && db(peak) <= -8.0 && peak <= ClubRiserImpactUnit::kCapLinear + 1e-4f);
  assert(late > early * 1.2);  // the band sweep brightens the riser
  const double stereoCorr = dot / std::sqrt(std::max(1e-24, sumL2 * sumR2));
  assert(std::abs(stereoCorr) < .25 && side2 > .25 * mid2);  // genuine stereo noise, never mono sine
  const float riserPeak = peak;

  // Full amount=1.0 sweep stays in -16..-8 dBFS and breathes smoothly across beat wraps.
  ClubRiserImpactUnit full;
  full.prepare(rate, 0);
  float fullPeak = 0;
  for (int frame = 0; frame < 2 * rate; ++frame) {
    const float t = float(frame) / rate;
    const auto out = full.process(1.f, t / 2.f, std::fmod(t / .5f, 1.f), false, 1.f);
    fullPeak = std::max(fullPeak, out.peak());
  }
  assert(db(fullPeak) > -18.0 && db(fullPeak) <= -8.0);

  ClubRiserImpactUnit sidechain;
  sidechain.prepare(rate, 0);
  double peakWin = 0, troughWin = 0, preWrap = 0, postWrap = 0;
  int peakN = 0, troughN = 0, preN = 0, postN = 0;
  for (int frame = 0; frame < 4 * rate; ++frame) {
    const float beatPhase = std::fmod(float(frame) / (.5f * rate), 1.f);
    const auto out = sidechain.process(1.f, .5f, beatPhase, false, 1.f);
    const double power = double(out.left) * out.left + double(out.right) * out.right;
    if (beatPhase >= .42f && beatPhase <= .58f) { peakWin += power; ++peakN; }
    if (beatPhase < .08f || beatPhase > .92f) { troughWin += power; ++troughN; }
    if (beatPhase >= .92f) { preWrap += power; ++preN; }
    if (beatPhase < .08f) { postWrap += power; ++postN; }
  }
  const double peakRms = std::sqrt(peakWin / peakN);
  const double troughRms = std::sqrt(troughWin / troughN);
  const double preRms = std::sqrt(preWrap / preN);
  const double postRms = std::sqrt(postWrap / postN);
  assert(peakRms > troughRms * 1.15);
  assert(std::abs(postRms - preRms) < .15 * std::max(preRms, postRms));

  // Tuned sub-impact: 70 -> 30 Hz over 350 ms, capped and click-free.
  ClubRiserImpactUnit impact;
  impact.prepare(rate, 0);
  std::vector<float> pcm(size_t(rate), 0.f);
  peak = 0;
  for (int frame = 0; frame < rate; ++frame) {
    const auto out = impact.process(0.f, 0.f, 0.f, frame == 1000, 1.f);
    pcm[size_t(frame)] = out.left;
    peak = std::max(peak, out.peak());
  }
  assert(db(peak) <= -8.9f && peak > .1f);  // capped at -9 dBFS, still audible
  assert(pcm[1000] == 0.f);
  assert(levelAt(pcm, rate, 63, .021, .071) > .05);
  assert(levelAt(pcm, rate, 34, .30, .35) > .003);
  const int impactEnd = 1000 + int(std::lround(.35 * rate));
  for (int frame = impactEnd - rate / 1000; frame < impactEnd; ++frame)
    assert(std::abs(pcm[frame]) < 2e-5f);
  for (int frame = impactEnd - 1; frame < rate; ++frame)
    assert(pcm[size_t(frame)] == 0.f);
  ClubRiserImpactUnit silent;
  silent.prepare(rate, 0);
  assert(silent.process(1.f, .5f, 0.f, true, 0.f).peak() == 0.f);
  std::printf("riser capped %.2f dBFS (full %.2f dBFS, corr %.3f, brightness x%.2f); sub-impact capped %.2f dBFS\n",
      db(riserPeak), db(fullPeak), stereoCorr, std::sqrt(late / early), db(peak));
}


void riserImpactReferenceGain(int rate) {
  for (float amount : {0.f, .7f}) {
    ClubRiserImpactUnit loud, quiet;
    loud.prepare(rate, 0);
    quiet.prepare(rate, 0);
    float maximumError = 0, peak = 0;
    int flatSamples = 0;
    for (int frame = 0; frame < rate / 2; ++frame) {
      const auto a = loud.process(amount, .8f, .5f, frame == 0, 1.f);
      const auto b = quiet.process(amount, .8f, .5f, frame == 0, .25f);
      maximumError = std::max(maximumError, (b - a * .25f).peak());
      peak = std::max(peak, a.peak());
      if (std::abs(a.left) >= ClubRiserImpactUnit::kCapLinear - 1e-6f) ++flatSamples;
    }
    std::printf("riser/impact reference gain residual %.8f, flat samples %d at %d Hz\n",
        maximumError, flatSamples, rate);
    // Reference-relative gain must scale the generated waveform, not flatten
    // progressively more of each cycle as the active deck gets quieter.
    assert(maximumError < 1e-6f);
    assert(flatSamples == 0);
    assert(peak > .05f && peak <= ClubRiserImpactUnit::kCapLinear);
  }
}

void echo(int rate) {
  DubEchoUnit dub;
  const auto repeats = [&](float hz) {
    dub.prepare(rate, .2);
    std::array<double, 3> energy{};
    for (int frame = 0; frame < rate; ++frame) {
      const float dry = frame < rate / 10 ? sine(frame, hz, rate, .2f) : 0;
      const auto wet = dub.process({dry, 0}, .2, .65f);
      for (int repeat = 0; repeat < 3; ++repeat) {
        const double time = double(frame) / rate - (repeat + 1) * .2;
        if (time > .02 && time < .08) energy[repeat] += wet.left * wet.left + wet.right * wet.right;
      }
    }
    return energy;
  };
  const auto low = repeats(65), high = repeats(900);
  assert(high[0] > high[1] && high[1] > high[2] && high[2] > .01);
  assert(low[1] < .1 * high[1]);
}

void hall(int rate) {
  HallFreezeReverb normal, frozen, ducked;
  normal.prepare(rate);
  frozen.prepare(rate);
  ducked.prepare(rate);
  double lateNormal = 0, lateFrozen = 0, lateDucked = 0;
  for (int frame = 0; frame < 4 * rate; ++frame) {
    const float excite = frame < rate / 2 ? .3f * (sine(frame, 651, rate) + sine(frame, 1369, rate)) : 0;
    const bool freeze = frame >= rate / 2;
    const auto a = normal.process({excite, excite}, false, 0, .5);
    const auto b = frozen.process({excite, excite}, freeze, 0, .5);
    const auto c = ducked.process({excite, excite}, freeze, frame > rate ? .25f : 0, .5);
    if (frame > 2 * rate) {
      lateNormal += a.left * a.left + a.right * a.right;
      lateFrozen += b.left * b.left + b.right * b.right;
      lateDucked += c.left * c.left + c.right * c.right;
    }
  }
  assert(lateFrozen > 20 * lateNormal && lateFrozen > .001);
  const double duck = db(std::sqrt(lateDucked / lateFrozen));
  assert(duck > -6.1 && duck < -3);
}

void unmask(int rate) {
  VocalUnmaskEq eq;
  eq.prepare(rate);
  const double dip = response(rate, 2200, [&](Stereo in) { return eq.process(in, {.25f, -.25f}); });
  const double released = response(rate, 2200, [&](Stereo in) { return eq.process(in, {}); });
  assert(dip > -5 && dip < -3 && std::abs(released) < .05);
}

void limiter(int rate) {
  LookaheadTruePeakLimiter lim;
  lim.prepare(rate);
  assert(lim.latencyFrames() == int(std::lround(.003 * rate)));
  TruePeakDetector detector;
  detector.prepare();
  float peak = 0;
  for (int frame = 0; frame < rate; ++frame) {
    const float in = frame == 2000 ? 2.f : frame > 5600 && frame < 6800
        ? 2 * std::sin(float(kPi * .5 * frame + kPi * .25)) : .08f * sine(frame, 600, rate);
    const auto out = lim.process({in, -in});
    assert(std::isfinite(out.left) && std::isfinite(out.right));
    peak = std::max(peak, detector.process(out));
  }
  assert(db(peak) <= -.95 && db(peak) > -1.6);
}

void limiterIndependentPeak(int rate) {
  constexpr int taps = 96, phases = 8;
  std::array<std::array<double, taps>, phases> coefficients{};
  for (int phase = 0; phase < phases; ++phase) {
    for (int tap = 0; tap < taps; ++tap) {
      const double distance = tap - (taps / 2 - 1) - double(phase) / phases;
      const double sinc = distance == 0 ? 1 : std::sin(kPi * distance) / (kPi * distance);
      coefficients[phase][tap] = sinc * (.5 + .5 * std::cos(kPi * distance / (taps / 2)));
    }
  }
  std::array<float, 3500> pcm{};
  for (double ratio : {.25, .4, .46, .48, .49, 0.}) {
    LookaheadTruePeakLimiter limiter;
    limiter.prepare(rate);
    uint32_t seed = 33;
    for (size_t frame = 0; frame < pcm.size(); ++frame) {
      seed = 1664525u * seed + 1013904223u;
      const float input = frame < 200 || frame > 3000 ? 0 : ratio > 0 ?
          2.f * float(std::sin(2 * kPi * ratio * frame + .785)) : (float(seed >> 8) / 16777216.f - .5f) * 16;
      pcm[frame] = limiter.process({input, -input}).left;
    }
    double peak = 0;
    for (size_t frame = 0; frame + taps <= pcm.size(); ++frame) {
      for (const auto& phase : coefficients) {
        double value = 0;
        for (int tap = 0; tap < taps; ++tap) value += phase[tap] * pcm[frame + tap];
        peak = std::max(peak, std::abs(value));
      }
    }
    std::printf("independent %.3f SR peak %.5f dBTP at %d Hz\n", ratio, db(peak), rate);
    assert(db(peak) <= -.95);
  }
}

std::vector<float> render(Renderer& renderer, int frames) {
  constexpr int maxBlock = 511;
  std::array<float, 2 * maxBlock> block{};
  std::vector<float> output(frames);
  int64_t now = renderer.firstFrame();
  allocations = 0;
  countAllocations = true;
  for (int index = 0; now < frames; ++index) {
    const int count = int(std::min<int64_t>(index % 2 ? 129 : maxBlock, frames - now));
    renderer.render(now, block.data(), count);
    for (int sample = 0; sample < count; ++sample) {
      assert(std::isfinite(block[2 * sample]) && std::isfinite(block[2 * sample + 1]));
      if (now + sample >= 0) output[now + sample] = block[2 * sample];
    }
    now += count;
  }
  countAllocations = false;
  assert(allocations == 0);
  return output;
}

double levelAt(const std::vector<float>& pcm, int rate, float hz, double startSec, double endSec) {
  double real = 0, imaginary = 0;
  const int start = int(startSec * rate), end = int(endSec * rate);
  for (int frame = start; frame < end; ++frame) {
    const double phase = 2 * kPi * hz * frame / rate;
    real += pcm[frame] * std::cos(phase);
    imaginary += pcm[frame] * std::sin(phase);
  }
  return 2 * std::hypot(real, imaginary) / (end - start);
}

void gracefulLoopCarry(int rate, bool fullStems) {
  Renderer renderer(rate);
  auto& deck = renderer.deck(0);
  const int length = 4 * rate;
  deck.left.resize(length);
  deck.right.resize(length);
  deck.loopStart = rate / 5;
  deck.loopEnd = 3 * rate / 5;
  deck.knotTimes = {0, double(rate), 2. * rate, 3. * rate};
  deck.knotPositions = deck.knotTimes;
  deck.gain.times = {0, .91, 1.0};
  deck.gain.values = {1, 1, 0};
  deck.stopAt = 1.0;
  std::vector<float> voice(length), drums(length), bass(length), backing(length);
  for (int frame = 0; frame < length; ++frame) {
    const bool beforeLoopEnd = frame < deck.loopEnd;
    voice[frame] = sine(frame, beforeLoopEnd ? 440 : 880, rate, .16f);
    backing[frame] = sine(frame, beforeLoopEnd ? 200 : 720, rate, .17f);
    if (fullStems) {
      bass[frame] = sine(frame, 83, rate, .08f);
      drums[frame] = sine(frame, 122, rate, .05f);
    }
    deck.left[frame] = deck.right[frame] = voice[frame] + backing[frame] + bass[frame] + drums[frame];
  }
  assert(renderer.setDeckStem(0, 0, voice.data(), voice.data(), length));
  if (fullStems) {
    assert(renderer.setDeckStem(0, 1, drums.data(), drums.data(), length));
    assert(renderer.setDeckStem(0, 2, bass.data(), bass.data(), length));
    assert(renderer.setDeckStem(0, 3, backing.data(), backing.data(), length));
  }
  Vc108RackSettings config;
  config.vocalReleaseEndFrame = int64_t(1.33 * rate);
  config.truePeakLimiter = true;
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  const auto output = render(renderer, 2 * rate);
  assert(levelAt(output, rate, 200, .76, .89) > .10);
  assert(levelAt(output, rate, 720, .76, .89) < .025);
  assert(levelAt(output, rate, 880, .76, .89) > .10);
  assert(levelAt(output, rate, 440, .76, .89) < .025);
  assert(levelAt(output, rate, 200, 1.12, 1.25) < .002);
  assert(levelAt(output, rate, 880, 1.12, 1.25) > .10);
  assert(levelAt(output, rate, 880, 1.51, 1.61) > .03);
  assert(levelAt(output, rate, 880, 1.51, 1.61) < .12);
  assert(levelAt(output, rate, 880, 1.83, 1.99) < .0001);
  assert(renderer.exitGateViolations() == 0);

  const auto first = renderer.renderAcousticProbe(0, 2 * rate + 11);
  const auto repeat = renderer.renderAcousticProbe(0, 2 * rate + 11);
  assert(first.size() == 21 && repeat.size() == first.size() && first[20].frameCount == 11);
  assert(first[12].vocalRms[0] > .09 && first[12].dryRms[0] > .09);
  assert(first[16].vocalRms[0] < first[12].vocalRms[0] * .5);
  assert(first[19].vocalRms[0] == 0 && first[19].dryRms[0] == 0);
  assert(first[12].summedLufs > -26 && first[12].truePeakDbtp < -.95);
  assert(first[12].dryRms[1] == 0 && first[12].kickOnsetPeak[1] == 0);
  for (size_t index = 0; index < first.size(); ++index) {
    assert(first[index].startFrame == int64_t(index) * (rate / 10));
    assert(first[index].contextFlag == 0);
    assert(first[index].dryRms == repeat[index].dryRms);
    assert(first[index].summedLufs == repeat[index].summedLufs);
    assert(first[index].truePeakDbtp == repeat[index].truePeakDbtp);
  }
}

void approachRamp(int rate, bool sCurve) {
  Renderer renderer(rate);
  auto& deck = renderer.deck(0);
  const double lead = rate / 3.;
  const double rampStart = rate * .5, rampEnd = rate * 1.5;
  const double sourceStart = lead + .95 * rampStart;
  const double sourceEnd = sourceStart + (rampEnd - rampStart) * (.95 + 1.08) * .5;
  deck.knotTimes = {0, rampStart, rampEnd, 3. * rate};
  deck.knotPositions = {lead, sourceStart, sourceEnd, sourceEnd + 1.08 * 1.5 * rate};
  deck.left.resize(5 * rate);
  deck.right.resize(5 * rate);
  for (int frame = 0; frame < 5 * rate; ++frame)
    deck.left[frame] = deck.right[frame] = sine(frame, 523.25f, rate, .2f);
  Vc108RackSettings config;
  config.decks[0].tempoRamp = {int64_t(rampStart), int64_t(rampEnd), .95, 1.08, sCurve};
  config.decks[0].pitchSemitones = 1;
  config.decks[0].isolatorEnabled = true;
  config.decks[0].filterMode = FilterMode::LPF;
  config.decks[0].filterStartHz = 1000;
  config.decks[0].filterEndHz = 6500;
  config.decks[0].filterStartFrame = int64_t(rampStart);
  config.decks[0].filterEndFrame = int64_t(rampEnd);
  config.decks[0].echoReturn = .3f;
  config.decks[0].hallReturn = .2f;
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  assert(deck.approachRamp.enabled());
  assert(std::abs(deck.playbackRate(rate) - 1.015) < 1e-8);
  assert(std::abs(deck.playbackPosition(rampEnd) - sourceEnd) < 1e-8);
  if (sCurve) {
    const double span = rampEnd - rampStart;
    for (double u : {0., .25, .5, .75, 1.}) {
      const double frame = rampStart + span * u;
      const double expected = sourceStart + span * (.95 * u + .13 * (u * u * u - .5 * u * u * u * u));
      assert(std::abs(deck.playbackPosition(frame) - expected) < 1.0);
      const double slope = deck.playbackPosition(frame + .5) - deck.playbackPosition(frame - .5);
      assert(std::abs(slope - deck.playbackRate(frame)) < 1e-7);
    }
    const double firstQuarter = deck.playbackRate(rampStart + span * .25);
    const double lastQuarter = deck.playbackRate(rampStart + span * .75);
    assert(firstQuarter > .95 && firstQuarter < .95 + .25 * .13);
    assert(lastQuarter < 1.08 && lastQuarter > .95 + .75 * .13);
    for (const double boundary : {rampStart, rampEnd})
      assert(std::abs(deck.playbackRate(boundary - 1) - deck.playbackRate(boundary + 1)) < 1e-8);
  }
  const auto output = render(renderer, 2 * rate);
  for (int frame = rate / 4; frame < 2 * rate; ++frame) {
    assert(std::isfinite(output[frame]));
    assert(std::abs(output[frame] - output[frame - 1]) < .08f);
  }
  const float shiftedHz = float(523.25 * std::exp2(1.0 / 12));
  for (double start : {.25, .47, .7, 1.15, 1.47, 1.7})
    assert(levelAt(output, rate, shiftedHz, start, start + .12) > .07);
}

void continuousBeatKnots(int rate) {
  Renderer renderer(rate);
  auto& deck = renderer.deck(0);
  const double beat = rate * .5;
  deck.knotTimes = {0, beat, 2 * beat, 3 * beat, 4 * beat};
  deck.knotPositions = {beat, 1.999 * beat, 3 * beat, 4.001 * beat, 5 * beat};
  deck.left.resize(3 * rate);
  deck.right.resize(3 * rate);
  renderer.prepare();
  assert(deck.transportMode == bitchord::loopmix::Deck::TransportMode::kStretch);
  for (size_t knot = 1; knot + 1 < deck.knotTimes.size(); ++knot) {
    const double t = deck.knotTimes[knot];
    assert(deck.playbackPosition(t) == deck.knotPositions[knot]);
    assert(std::abs(deck.playbackRate(t - .01) - deck.playbackRate(t + .01)) < 1e-7);
    const double slope = deck.playbackPosition(t + .5) - deck.playbackPosition(t - .5);
    assert(std::abs(slope - deck.playbackRate(t)) < 1e-7);
  }
}

void setStraightDeck(Renderer& renderer, int index, int seconds, double ratio = 1) {
  auto& deck = renderer.deck(index);
  const int rate = renderer.sampleRate();
  deck.left.resize(size_t(seconds) * rate);
  deck.right.resize(deck.left.size());
  deck.knotTimes = {0, double(seconds - 1) * rate / ratio};
  deck.knotPositions = {0, double(seconds - 1) * rate};
  deck.runOn = true;
}

double rms(const std::vector<float>& samples, int start, int count) {
  double energy = 0;
  for (int offset = 0; offset < count; ++offset) energy += samples[start + offset] * samples[start + offset];
  return std::sqrt(energy / count);
}

void dropKickAndDenseGain(int rate) {
  using bitchord::loopmix::Envelope;
  constexpr double strike = 1;
  constexpr double arrival = .080;
  Envelope fader{{0}, {.8f}}, bass, vocal;
  for (int point = 0; point <= 16; ++point) {
    const double phase = point / 16.0;
    const float eased = float(phase * phase * (3 - 2 * phase));
    fader.times.push_back(strike + phase);
    fader.values.push_back(.8f + .2f * eased);
    bass.times.push_back(strike + arrival * phase);
    bass.values.push_back(eased);
    vocal.times.push_back(strike + .17 * phase);
    vocal.values.push_back(1 - .8f * eased);
  }
  auto maxStep = [&](const Envelope& lane) {
    float maximum = 0;
    for (size_t index = 0; index < lane.times.size(); ++index)
      assert(std::abs(lane.clubGainAt(lane.times[index]) - lane.values[index]) < 1e-6f);
    for (int frame = rate; frame <= int((strike + .2) * rate); ++frame)
      maximum = std::max(maximum, std::abs(lane.clubGainAt(double(frame) / rate) - lane.clubGainAt(double(frame - 1) / rate)));
    return maximum;
  };
  const float bassStep = maxStep(bass), vocalStep = maxStep(vocal);
  assert(bassStep < .0005f && vocalStep < .0002f);
  assert(fader.clubGainAt(strike) == .8f && fader.clubGainAt(strike + 1) == 1.f);
  const Envelope edge{{strike, strike + .001}, {0, 1}};
  assert(edge.clubGainAt(strike + .001) < .1f && edge.clubGainAt(strike + .020) == 1);
  const auto kick = [&](const Envelope& low) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 1, 3);
    auto& deck = renderer.deck(1);
    for (int frame = rate; frame < int(deck.left.size()); ++frame) {
      const int sinceStrike = frame - rate;
      deck.left[frame] = deck.right[frame] = sine(sinceStrike, 65, rate, .4f) * std::exp(-4.f * sinceStrike / rate);
    }
    deck.gain = fader;
    deck.lr4Gain[0] = low;
    Vc108RackSettings config;
    config.unified = true;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    return rms(render(renderer, 2 * rate), rate + renderer.limiterLatencyFrames(), std::lround(.025 * rate));
  };
  const double reference = kick({}), ready = kick({{0}, {1}}), doubled = kick(bass);
  std::printf("%d Hz drop 65 Hz first 25 ms: ready %.2f dBFS (%.2f dB vs fader only), doubled %.2f dBFS; "
      "max gain step bass %.7f, vocal %.7f\n", rate, db(ready), db(ready / reference), db(doubled), bassStep, vocalStep);
  assert(std::abs(db(ready / reference)) < .01 && db(ready / doubled) > 10);
}

void beatOneBrightness(int rate) {
  constexpr double strike = 1, opening = .5, landing = 2;
  constexpr float frequency = 8000.f;
  const auto brightness = [&](bool automated) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 1, 4);
    auto& deck = renderer.deck(1);
    for (int frame = 0; frame < int(deck.left.size()); ++frame)
      deck.left[frame] = deck.right[frame] = sine(frame, frequency, rate, .2f);
    deck.gain = {{0}, {0}};
    deck.lowPassHz = {{0}, {2000}};
    for (int point = 0; point <= 16; ++point) {
      const double progress = point / 16.0;
      const double eased = progress * progress * (3 - 2 * progress);
      deck.gain.times.push_back(opening + (strike - opening) * progress);
      deck.gain.values.push_back(float(.8 * eased));
      deck.lowPassHz.times.push_back(opening + (strike - opening) * progress);
      deck.lowPassHz.values.push_back(float(2000 * std::pow(6, eased)));
    }
    deck.gain.times.push_back(landing);
    deck.gain.values.push_back(1);
    deck.lowPassHz.times.push_back(landing);
    deck.lowPassHz.values.push_back(20000);
    Vc108RackSettings config;
    config.unified = true;
    if (automated) {
      config.decks[1].filterMode = FilterMode::LPF24;
      config.decks[1].filterStartHz = 2000;
      config.decks[1].filterEndHz = 18000;
      config.decks[1].filterEndFrame = rate;
    }
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    const auto output = render(renderer, 3 * rate);
    return std::array<double, 2>{rms(output, rate + renderer.limiterLatencyFrames(), rate / 200),
        rms(output, 2 * rate + renderer.limiterLatencyFrames(), rate / 100)};
  };
  const auto filtered = brightness(true), bypass = brightness(false);
  const double delta = db(filtered[0] / bypass[0]);
  std::printf("%d Hz Beat-1 8 kHz level vs bypass, first 5 ms: %+.3f dB\n", rate, delta);
  assert(delta > -3 && delta < .5);
  assert(std::abs(db(filtered[1] / bypass[1])) < .5);
}

// Render the responsible fader/filter mechanism, rather than blessing unity
// endpoints. This is signal regression evidence; it is not song preference.
void arrivalBodyContinuity(int rate) {
  for (bool muffle : {false, true}) for (bool held : {false, true}) {
    const auto run = [&](bool legacy) {
      Renderer renderer(rate);
      for (int index = 0; index < 2; ++index) {
        setStraightDeck(renderer, index, 5);
        auto& deck = renderer.deck(index);
        for (int frame = 0; frame < int(deck.left.size()); ++frame) {
          const bool silent = index == 1 && held && frame < rate;
          const float value = silent ? 0.f : sine(frame, index == 0 ? 200 : 260, rate, .12f) +
              sine(frame, index == 0 ? 1600 : 2100, rate, .10f) +
              sine(frame, index == 0 ? 7800 : 6700, rate, .06f);
          deck.left[frame] = deck.right[frame] = value;
        }
        deck.gain = {{0}, {index == 0 ? 1.f : 0.f}};
        for (int point = 0; point <= 32; ++point) {
          const double u = point / 32.;
          const double eased = u * u * (3 - 2 * u);
          const double time = legacy ? .965 + .035 * u : held ? 1 + u : .5 + .5 * u;
          const float b = legacy ? float((1 - std::cos(kPi * u)) * .5) : float(.8 * eased);
          const float gain = legacy ? index == 0 ? std::sqrt(std::max(0.f, 1 - b * b)) : b :
              held ? index == 0 ? float(std::cos(kPi * eased / 2)) : float(std::sqrt(.64 + .36 * std::pow(std::sin(kPi * eased / 2), 2))) :
              index == 0 ? std::sqrt(std::max(0.f, 1 - b * b)) : b;
          deck.gain.times.push_back(time);
          deck.gain.values.push_back(gain);
        }
        if (!legacy && !held) {
          for (int point = 1; point <= 32; ++point) {
            const double u = point / 32., eased = u * u * (3 - 2 * u);
            const float b = float(std::sqrt(.64 + .36 * std::pow(std::sin(kPi * eased / 2), 2)));
            deck.gain.times.push_back(1 + u);
            deck.gain.values.push_back(index == 0 ? std::sqrt(std::max(0.f, 1 - b * b)) : b);
          }
        }
      }
      renderer.deck(0).highPassHz = legacy ? bitchord::loopmix::Envelope{{0, .95, 2}, {20, 1500, 1500}} :
          bitchord::loopmix::Envelope{{0, 1, 2}, {20, 20, 1500}};
      renderer.deck(1).lowPassHz = legacy ? bitchord::loopmix::Envelope{{0, .625, 1, 2}, {muffle ? 450.f : 2000.f, muffle ? 450.f : 2000.f, 20000, 20000}} :
          bitchord::loopmix::Envelope{{0, .5, 1, 2}, {muffle ? 450.f : 2000.f, muffle ? 1800.f : 4000.f, 12000, 20000}};
      Vc108RackSettings config;
      config.unified = true;
      config.decks[0].filterMode = FilterMode::HPF;
      config.decks[1].filterMode = FilterMode::LPF24;
      assert(renderer.setVc108Rack(config));
      renderer.prepare();
      auto pcm = render(renderer, 3 * rate);
      pcm.erase(pcm.begin(), pcm.begin() + renderer.limiterLatencyFrames());
      return pcm;
    };
    const auto before = run(true), after = run(false);
    const double oldBody = levelAt(before, rate, 200, .80, .94);
    const double newBody = levelAt(after, rate, 200, .80, .94);
    assert(newBody > .04 && db(newBody / oldBody) > 8);
    const double prior = rms(after, int(.8 * rate), int(.15 * rate));
    const double landed = rms(after, int(1.05 * rate), int(.15 * rate));
    assert(std::abs(db(landed / prior)) < 4.5);
    assert(rms(after, int(2.25 * rate), rate / 4) > .10);
    std::printf("arrival native body muffle=%d held=%d: prestrike body %+.2f dB vs old, local master %+.2f dB at %d Hz\n",
        muffle, held, db(newBody / oldBody), db(landed / prior), rate);
  }
}

void trimRecoveryAtSplice(int rate) {
  constexpr double release = 1, splice = 2, glide = 1.25;
  const auto run = [&](float scalar, float vocal, bool explicitRelease) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 1, 4);
    auto& deck = renderer.deck(1);
    std::vector<float> voice(deck.left.size());
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      voice[frame] = sine(frame, 600, rate, .1f);
      deck.left[frame] = deck.right[frame] = voice[frame] + sine(frame, 200, rate, .1f);
    }
    assert(renderer.setDeckStem(1, 0, voice.data(), voice.data(), int(voice.size())));
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = .5;
    config.handoverFrame = int64_t(splice * rate);
    if (explicitRelease) config.dryReleaseFrame = int64_t(release * rate);
    config.deckBAutoTrimDb = scalar;
    config.decks[1].vocalMatchDb = vocal;
    config.postHandoverTrimGlideSec = glide;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    auto output = render(renderer, 3 * rate);
    output.erase(output.begin(), output.begin() + renderer.limiterLatencyFrames());
    return output;
  };
  const auto neutral = run(0, 0, true), scalar = run(6, 0, true), vocal = run(0, -6, true);
  const auto legacyScalar = run(6, 0, false), legacyVocal = run(0, -6, false);
  auto delta = [&](const std::vector<float>& signal, float hz, double time) {
    return db(levelAt(signal, rate, hz, time - .010, time) / levelAt(neutral, rate, hz, time - .010, time));
  };
  const double scalarAtSplice = delta(scalar, 200, splice), vocalAtSplice = delta(vocal, 600, splice);
  std::printf("%d Hz splice trim: scalar %+.3f dB, vocal %+.3f dB (legacy %+.3f, %+.3f dB)\n",
      rate, scalarAtSplice, vocalAtSplice, delta(legacyScalar, 200, splice), delta(legacyVocal, 600, splice));
  assert(std::abs(delta(scalar, 200, release - .1) - 6) < .05);
  assert(std::abs(delta(vocal, 600, release - .1) + 6) < .05);
  assert(std::abs(scalarAtSplice - .624) < .08 && std::abs(vocalAtSplice) < .02);
  assert(std::abs(delta(legacyScalar, 200, splice) - 6) < .05 && std::abs(delta(legacyVocal, 600, splice) + 6) < .05);

  // OUT vocal trim stays held through fade-out even with dryReleaseFrame set, while
  // IN vocal trim with tiny (handover - dryReleaseFrame) floors glide to ~1 beat and lands at unity.
  const auto runDeck = [&](int deckIndex, float vocalDb, double dryReleaseSec) {
    Renderer renderer(rate);
    setStraightDeck(renderer, deckIndex, 4);
    auto& deck = renderer.deck(deckIndex);
    std::vector<float> voice(deck.left.size());
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      voice[frame] = sine(frame, 600, rate, .1f);
      deck.left[frame] = deck.right[frame] = voice[frame] + sine(frame, 200, rate, .1f);
    }
    assert(renderer.setDeckStem(deckIndex, 0, voice.data(), voice.data(), int(voice.size())));
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = .5;
    config.handoverFrame = int64_t(splice * rate);
    config.dryReleaseFrame = int64_t(dryReleaseSec * rate);
    config.decks[deckIndex].vocalMatchDb = vocalDb;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    auto output = render(renderer, 3 * rate);
    output.erase(output.begin(), output.begin() + renderer.limiterLatencyFrames());
    return output;
  };
  const auto outNeutral = runDeck(0, 0.f, release);
  const auto outTrimmed = runDeck(0, -8.f, release);
  auto deltaOut = [&](double time) {
    return db(levelAt(outTrimmed, rate, 600, time - .010, time) / levelAt(outNeutral, rate, 600, time - .010, time));
  };
  assert(std::abs(deltaOut(.5) + 8) < .05);
  assert(std::abs(deltaOut(splice - .1) + 8) < .05);

  const auto inTiny = runDeck(1, -8.f, splice - .02);
  auto deltaInTiny = [&](double time) {
    return db(levelAt(inTiny, rate, 600, time - .010, time) / levelAt(neutral, rate, 600, time - .010, time));
  };
  assert(std::abs(deltaInTiny(splice - .25) + 4) < .20);
  assert(std::abs(deltaInTiny(splice)) < .02);
}

void clubFilterEnvelope(int rate, FilterMode mode, int deckIndex) {
  const bool highPass = mode == FilterMode::HPF;
  const std::array<float, 4> cutoffs{280, 850, 4000, 18000};
  const float tone = highPass ? 1000.f : 2000.f;
  auto makeRender = [&](bool automated, float cutoff) {
    Renderer renderer(rate);
    setStraightDeck(renderer, deckIndex, 5);
    auto& deck = renderer.deck(deckIndex);
    for (int frame = 0; frame < int(deck.left.size()); ++frame)
      deck.left[frame] = deck.right[frame] = sine(frame, tone, rate, .2f);
    if (automated) {
      auto& envelope = highPass ? deck.highPassHz : deck.lowPassHz;
      envelope.times = {0, .7, 1, 1.7, 2, 2.7, 3, 4};
      envelope.values = {280, 280, 850, 850, 4000, 4000, 18000, 18000};
    }
    Vc108RackSettings config;
    auto& club = config.decks[deckIndex];
    club.filterMode = mode;
    club.filterStartHz = cutoff;
    club.filterEndHz = automated ? 18000 : cutoff;
    club.filterEndFrame = 4 * rate;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    return render(renderer, 4 * rate);
  };
  const auto automated = makeRender(true, 280);
  for (size_t i = 0; i < cutoffs.size(); ++i) {
    const auto reference = makeRender(false, cutoffs[i]);
    const double start = double(i) + .4, end = double(i) + .65;
    const double actual = levelAt(automated, rate, tone, start, end);
    const double expected = levelAt(reference, rate, tone, start, end);
    assert(std::abs(actual - expected) < .002);
  }
  std::printf("deck %c club %s envelope follows 280/850/4000/18000 Hz plateaus\n",
      'A' + deckIndex, highPass ? "HPF" : "LPF24");
}

void incomingHallLanding(int rate) {
  const auto makeRender = [&](bool hall, bool impact, bool constantSend = false) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 1, 4);
    auto& deck = renderer.deck(1);
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      deck.left[frame] = sine(frame, 430, rate, .15f) + sine(frame, 2600, rate, .025f);
      deck.right[frame] = sine(frame, 470, rate, .13f) + sine(frame, 2600, rate, .025f);
    }
    deck.gain.times = {0, .4, .42};
    deck.gain.values = {0, 0, 1};
    deck.lowPassHz.times = {0, .6, 1.0};
    deck.lowPassHz.values = {800, 800, 20000};
    if (!constantSend) {
      deck.reverbSend.times = {0, .4, .6, .9, 1.25};
      deck.reverbSend.values = {0, 0, .65f, .65f, 0};
    }
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = .5;
    config.handoverFrame = rate * 11 / 4;
    auto& club = config.decks[1];
    club.filterMode = FilterMode::LPF24;
    club.filterStartHz = 800;
    club.filterEndHz = 18000;
    club.filterEndFrame = rate;
    club.hallSend = .5f;
    club.hallReturn = hall ? .25f : 0.f;
    club.riserImpactEnabled = impact;
    club.riserImpactFrame = rate * 2 / 5;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    return render(renderer, 3 * rate);
  };
  const auto dry = makeRender(false, false);
  const auto wet = makeRender(true, false);
  const auto landing = makeRender(true, true);
  const auto held = makeRender(true, false, true);
  const auto residual = [&](const std::vector<float>& signal, double start, double end) {
    double power = 0;
    for (int frame = int(start * rate); frame < int(end * rate); ++frame) {
      const double diff = signal[frame] - dry[frame];
      power += diff * diff;
    }
    return std::sqrt(power / ((end - start) * rate));
  };
  assert(levelAt(landing, rate, 2600, .48, .58) < .002);
  assert(levelAt(landing, rate, 2600, 1.07, 1.18) > .02);
  assert(levelAt(landing, rate, 430, 2.6, 2.7) > .14);
  const double earlyTail = residual(wet, 1.26, 1.35), lateTail = residual(wet, 2.45, 2.55);
  assert(earlyTail > 1e-3);
  assert(lateTail < earlyTail * .02);
  assert(residual(wet, 2.75, 2.95) < 1e-7);
  assert(residual(held, 2.45, 2.55) > 1e-3);
  assert(residual(held, 2.75, 2.95) < 1e-7);
  float largestStep = 0, impactPeak = 0;
  for (int frame = int(.39 * rate); frame < int(2.95 * rate); ++frame) {
    largestStep = std::max(largestStep, std::abs(landing[frame] - landing[frame - 1]));
    if (frame < int(.6 * rate)) impactPeak = std::max(impactPeak, std::abs(landing[frame] - wet[frame]));
  }
  assert(largestStep < .03f);
  assert(impactPeak > .01f);
  std::printf("incoming LPF24/hall/impact at %d Hz: tail RMS %.6f -> %.8f, largest step %.6f\n",
      rate, earlyTail, lateTail, largestStep);
}

void clubTailRetirement(int rate, int deckIndex, bool useHandover) {
  constexpr double release = 1.0, handover = 1.4;
  const double boundary = useHandover ? handover : release;
  const auto makeRender = [&](bool retire) {
    Renderer renderer(rate);
    setStraightDeck(renderer, deckIndex, 4);
    auto& deck = renderer.deck(deckIndex);
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      deck.left[frame] = sine(frame, 723, rate, .18f);
      deck.right[frame] = sine(frame, 981, rate, .16f);
    }
    const double sendEnd = useHandover ? release : release - .12;
    deck.gain.times = {0, sendEnd - .03, sendEnd};
    deck.gain.values = {1, 1, 0};
    auto& send = deckIndex == 0 ? deck.echoSend : deck.reverbSend;
    send.times = {0, sendEnd - .03, sendEnd};
    send.values = {1, 1, 0};
    deck.stopAt = retire || useHandover ? release : 2.0;
    Vc108RackSettings config;
    config.beatSec = .5;
    if (useHandover) {
      config.handoverFrame = std::lround((retire ? handover : 2.0) * rate);
      config.dryReleaseFrame = std::lround(release * rate);
    }
    auto& club = config.decks[deckIndex];
    if (deckIndex == 0) {
      club.echoSend = club.echoReturn = .8f;
      club.echoFeedback = .85f;
    } else {
      club.hallSend = club.hallReturn = .8f;
      club.hallFreezeFrame = std::lround((sendEnd - .1) * rate);
    }
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    auto pcm = render(renderer, 2 * rate);
    assert(!retire || deck.finished);
    assert(renderer.exitGateViolations() == 0);
    return pcm;
  };
  const auto retired = makeRender(true), reference = makeRender(false);
  const auto peak = [&](const std::vector<float>& pcm, double start, double end) {
    float result = 0;
    for (int frame = std::lround(start * rate); frame < std::lround(end * rate); ++frame)
      result = std::max(result, std::abs(pcm[frame]));
    return result;
  };
  assert(peak(retired, boundary - .13, boundary - .10) > .003f);
  assert(std::equal(retired.begin(), retired.begin() + std::lround((boundary - .10) * rate), reference.begin()));
  assert(peak(reference, boundary, boundary + .01) > .003f);
  assert(peak(retired, boundary - .001, boundary) < 1e-4f);
  assert(peak(retired, boundary, boundary + .02) == 0.f);
  assert(std::abs(retired[std::lround(boundary * rate) - 1]) < 1e-7f);
  std::printf("deck %c %s tail at %d Hz: last 1 ms peak %.8f, boundary residual %.6f without fade\n",
      'A' + deckIndex, useHandover ? "handover" : "stopAt", rate,
      peak(retired, boundary - .001, boundary), peak(reference, boundary, boundary + .01));
}

void dryReleasePreservesPolarity(int rate) {
  // Stretched Deck B (1.05x for 1.0 s) returning to 1.0x after dryReleaseFrame must
  // release back to direct dry playback and arrive at handover with positive polarity (+0.99+).
  Renderer renderer(rate);
  auto& out = renderer.deck(0);
  auto& in = renderer.deck(1);
  const int totalSrc = 4 * rate;
  out.left.assign(totalSrc, 0.f);
  out.right.assign(totalSrc, 0.f);
  in.left.resize(totalSrc);
  in.right.resize(totalSrc);
  for (int i = 0; i < totalSrc; ++i) {
    const double t = double(i) / rate;
    const float s = 0.25f * std::sin(2.0 * kPi * 110.0 * t)
                  + 0.18f * std::sin(2.0 * kPi * 440.0 * t + 0.7)
                  + 0.12f * std::sin(2.0 * kPi * 1320.0 * t + 1.3);
    in.left[i] = in.right[i] = s;
  }
  out.knotTimes = {0.0, double(rate)};
  out.knotPositions = {0.0, double(rate)};
  out.stopAt = 1.0;
  out.gain = {{0.0, 1.0}, {0.f, 0.f}};

  const double stretchEndPos = double(rate) + double(rate) * 1.05;
  in.knotTimes = {0.0, double(rate), 1.25 * rate, 2.5 * rate};
  in.knotPositions = {double(rate), stretchEndPos, stretchEndPos + 0.25 * rate, stretchEndPos + 1.5 * rate};
  in.runOn = true;
  in.stopAt = 3.0;
  in.gain = {{0.0, 3.0}, {1.f, 1.f}};

  Vc108RackSettings config;
  config.unified = true;
  config.truePeakLimiter = true;
  config.dryReleaseFrame = rate;
  config.handoverFrame = int64_t(2.0 * rate);
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  assert(in.transportMode == bitchord::loopmix::Deck::TransportMode::kStretch);

  const auto pcm = render(renderer, int(2.5 * rate));
  const int limLat = renderer.limiterLatencyFrames();
  const int checkStart = int(1.5 * rate);
  const int checkLen = int(0.4 * rate);
  const int expectedSrc = int(std::llround(in.playbackPosition(checkStart)));
  assert(in.dryReleased);
  double dot = 0, ex = 0, ey = 0;
  for (int i = 0; i < checkLen; ++i) {
    const double a = pcm[checkStart + limLat + i];
    const double b = in.left[expectedSrc + i];
    dot += a * b;
    ex += a * a;
    ey += b * b;
  }
  const double corr = dot / (std::sqrt(ex * ey) + 1e-12);
  std::printf("%d Hz dryRelease polarity corr=%.6f\n", rate, corr);
  assert(corr > 0.99);
}

void transportSelection(int rate) {
  Renderer unity(rate);
  setStraightDeck(unity, 0, 3);
  unity.prepare();
  assert(unity.deck(0).transportMode == bitchord::loopmix::Deck::TransportMode::kUnity);

  Renderer smallTempo(rate);
  setStraightDeck(smallTempo, 0, 3, 1.035);
  smallTempo.prepare();
  assert(smallTempo.deck(0).transportMode == bitchord::loopmix::Deck::TransportMode::kStretch);

  Renderer largeTempo(rate);
  setStraightDeck(largeTempo, 0, 3, 1.036);
  largeTempo.prepare();
  assert(largeTempo.deck(0).transportMode == bitchord::loopmix::Deck::TransportMode::kStretch);

  Renderer pitchShift(rate);
  setStraightDeck(pitchShift, 0, 3, 1.01);
  Vc108RackSettings config;
  config.decks[0].pitchSemitones = .5f;
  assert(pitchShift.setVc108Rack(config));
  pitchShift.prepare();
  assert(pitchShift.deck(0).transportMode == bitchord::loopmix::Deck::TransportMode::kStretch);

  Renderer looped(rate);
  setStraightDeck(looped, 0, 3);
  looped.deck(0).loopStart = rate / 4;
  looped.deck(0).loopEnd = rate / 2;
  looped.prepare();
  assert(looped.deck(0).transportMode == bitchord::loopmix::Deck::TransportMode::kStretch);

  Renderer transient(rate);
  setStraightDeck(transient, 0, 3);
  transient.deck(0).left[rate / 2] = transient.deck(0).right[rate / 2] = .4f;
  transient.prepare();
  const auto pcm = render(transient, rate);
  const auto peak = std::max_element(pcm.begin(), pcm.end(), [](float a, float b) {
    return std::abs(a) < std::abs(b);
  });
  assert(std::abs(int(peak - pcm.begin()) - rate / 2) <= 1);
}

void keyLockedTransport(int rate) {
  constexpr float sourceHz = 1000.f;
  for (const double speed : {.965, 1.035}) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 0, 4, speed);
    auto& deck = renderer.deck(0);
    for (int frame = 0; frame < int(deck.left.size()); ++frame)
      deck.left[frame] = deck.right[frame] = sine(frame, sourceHz, rate, .2f);
    Vc108RackSettings config;
    config.unified = true;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    const auto pcm = render(renderer, 2 * rate);
    const double locked = levelAt(pcm, rate, sourceHz, .5, 1.75);
    const double varispeed = levelAt(pcm, rate, float(sourceHz * speed), .5, 1.75);
    std::printf("%d Hz key lock at %.3fx: %.5f at 1000 Hz vs %.5f at varispeed frequency\n",
        rate, speed, locked, varispeed);
    assert(locked > .05 && locked > 10 * varispeed);
  }
}

void keyLockedSplice(int rate) {
  Renderer renderer(rate);
  auto& deck = renderer.deck(0);
  const int cue = rate;
  deck.preroll = .4;
  deck.knotTimes = {0, double(rate), 3. * rate};
  deck.knotPositions = {double(cue), cue + 1.0175 * rate, cue + (1.0175 + 2.07) * rate};
  deck.left.resize(5 * rate);
  deck.right.resize(deck.left.size());
  for (int frame = 0; frame < int(deck.left.size()); ++frame)
    deck.left[frame] = deck.right[frame] = sine(frame, 117.f, rate, .1f) + sine(frame, 6859.f, rate, .09f);
  Vc108RackSettings config;
  config.unified = true;
  config.decks[0].tempoRamp = {0, rate, 1., 1.035, true};
  assert(renderer.setVc108Rack(config));
  renderer.setFlangerEx(0, .5, .0018, .3f, .38f, 90.f);
  renderer.setPhaserEx(0, 8., .45f, .3f, 6, 90.f);
  renderer.setPump(0, .5, true);
  renderer.setGate(0, .5, 2.f, 0.f);
  for (auto* lane : {&deck.flangerWet, &deck.v2.phaserWet, &deck.v2.pumpDepth, &deck.v2.gateDepth})
    *lane = {{0, .5, 1., 2.}, {0, 0, .35f, 0}};
  renderer.prepare();
  const int delay = renderer.limiterLatencyFrames();
  assert(deck.transportMode == bitchord::loopmix::Deck::TransportMode::kStretch && delay > 0);
  constexpr int blockFrames = 256;
  std::array<float, 2 * blockFrames> pcm{};
  double product = 0, referencePower = 0, renderPower = 0;
  for (int64_t frame = renderer.firstFrame(); frame < delay; frame += blockFrames) {
    const int count = int(std::min<int64_t>(blockFrames, delay - frame));
    renderer.render(frame, pcm.data(), count);
    for (int sample = 0; sample < count; ++sample) {
      const int64_t heardFrame = frame + sample - delay;
      if (heardFrame < -rate / 10) continue;
      const float reference = deck.left[cue + heardFrame];
      const float rendered = pcm[2 * sample];
      product += reference * rendered;
      referencePower += reference * reference;
      renderPower += rendered * rendered;
    }
  }
  const double correlation = product / std::sqrt(referencePower * renderPower);
  std::printf("%d Hz key-locked splice after %d limiter frames: zero-lag correlation %.7f\n", rate, delay, correlation);
  assert(correlation > .999);
}

void creativeInsertsUnderClubRack(int rate) {
  constexpr double end = 2.1637, handover = 2.5;
  const std::array<const char*, 5> names{"flanger", "phaser", "pump", "beat gate", "combined"};
  for (int deckIndex : {0, 1}) {
    const auto run = [&](int effect) {
      Renderer renderer(rate);
      setStraightDeck(renderer, deckIndex, 4);
      auto& deck = renderer.deck(deckIndex);
      for (int frame = 0; frame < int(deck.left.size()); ++frame) {
        deck.left[frame] = sine(frame, 61, rate, .12f) + sine(frame, 440, rate, .10f) +
            sine(frame, 1741, rate, .07f) + sine(frame, 6000, rate, .04f);
        deck.right[frame] = .9f * deck.left[frame];
      }
      Vc108RackSettings config;
      config.unified = true;
      config.beatSec = .5;
      config.dryReleaseFrame = std::lround(2.25 * rate);
      config.handoverFrame = std::lround(handover * rate);
      assert(renderer.setVc108Rack(config));
      const auto lane = [=](float peak) {
        return bitchord::loopmix::Envelope{{0, .2, .6, 1.8, end}, {0, 0, peak, peak, 0}};
      };
      if (effect == 0 || effect == 4) {
        renderer.setFlangerEx(deckIndex, .5, .0018, .3f, .38f, 90.f);
        deck.flangerWet = lane(.42f);
      }
      if (effect == 1 || effect == 4) {
        renderer.setPhaserEx(deckIndex, 8., .45f, .3f, 6, 90.f);
        deck.v2.phaserWet = lane(.34f);
      }
      if (effect == 2 || effect == 4) {
        renderer.setPump(deckIndex, .5, true);
        deck.v2.pumpDepth = lane(.45f);
      }
      if (effect == 3 || effect == 4) {
        renderer.setGate(deckIndex, .5, 2.f, 0.f);
        deck.v2.gateDepth = lane(.55f);
      }
      renderer.prepare();
      if (effect == 3 || effect == 4) {
        assert(deck.v2.gate.activeDivisionAt(.4) == 2.f);
        assert(deck.v2.gate.activeDivisionAt(1.8) == 4.f);
      }
      auto output = render(renderer, 3 * rate);
      const int delay = renderer.limiterLatencyFrames();
      output.erase(output.begin(), output.begin() + delay);
      return output;
    };
    const auto dry = run(-1);
    for (int effect = 0; effect < int(names.size()); ++effect) {
      const auto wet = run(effect);
      double power = 0;
      float retirementError = 0, peak = 0, excessStep = 0, boundaryStep = 0;
      for (int frame = 1; frame < int(wet.size()); ++frame) {
        const float residual = wet[frame] - dry[frame];
        if (frame < rate / 10) assert(residual == 0.f);
        if (frame >= rate * 3 / 4 && frame < rate * 7 / 4) power += residual * residual;
        if (frame >= int(std::ceil(end * rate))) retirementError = std::max(retirementError, std::abs(residual));
        peak = std::max(peak, std::abs(wet[frame]));
        const float addedStep = std::abs(residual - (wet[frame - 1] - dry[frame - 1]));
        excessStep = std::max(excessStep, addedStep);
        if (frame == int(std::ceil(end * rate))) boundaryStep = std::max(boundaryStep, addedStep);
      }
      const double modulationRms = std::sqrt(power / rate);
      std::printf("%d Hz deck %c %s: modulation RMS %.7f, retirement residual %.8f, "
          "peak %.5f, max added step %.6f, boundary added step %.8f\n", rate, 'A' + deckIndex, names[effect],
          modulationRms, retirementError, peak, excessStep, boundaryStep);
      assert(modulationRms > .002 && retirementError < 1e-7f && peak < .5f && excessStep < .08f && boundaryStep < 1e-4f);
    }
  }
}

void rollRiserAudibility(int rate) {
  const auto pass = [&](bool riser) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 0, 7);
    auto& deck = renderer.deck(0);
    for (int frame = 0; frame < int(deck.left.size()); ++frame)
      deck.left[frame] = deck.right[frame] = sine(frame, 65, rate, .25f) +
          sine(frame, 220, rate, .12f) + sine(frame, 900, rate, .05f);
    deck.gain = {{0, 4.46, 4.5}, {1, 1, 0}};
    deck.highPassHz = {{0, .5, 4.46, 4.5}, {20, 200, 2000, 2000}};
    deck.harmonicRiserLevel = {{0, .5, 4.46, 4.5}, {0, 0, riser ? .75f : 0.f, 0}};
    const double schedule[] = {4, 2, 1, .5};
    renderer.setLoopRollEx(0, true, .5, .5, 4.5, 8, 200, 2000, 0, true, schedule, 4);
    Vc108RackSettings config;
    config.unified = true;
    config.handoverFrame = int64_t(5 * rate);
    auto& club = config.decks[0];
    club.filterMode = FilterMode::HPF;
    club.filterStartFrame = rate / 2;
    club.filterEndFrame = int64_t(4.46 * rate);
    club.riserStartFrame = rate / 2;
    club.riserEndFrame = club.riserImpactFrame = int64_t(4.5 * rate);
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    auto pcm = render(renderer, 6 * rate);
    pcm.erase(pcm.begin(), pcm.begin() + renderer.limiterLatencyFrames());
    return pcm;
  };
  const auto dry = pass(false), live = pass(true);
  double reference = 0, residual = 0, filtered = 0, peak = 0;
  int count = 0;
  for (int frame = 0; frame < int(live.size()); ++frame) {
    peak = std::max(peak, std::abs(double(live[frame])));
    if (frame >= int(4.05 * rate) && frame < int(4.30 * rate)) {
      const double difference = live[frame] - dry[frame];
      residual += difference * difference;
      filtered += double(dry[frame]) * dry[frame];
      ++count;
    }
    if (frame >= int(.20 * rate) && frame < int(.45 * rate)) reference += double(dry[frame]) * dry[frame];
  }
  const double washRms = std::sqrt(residual / count);
  const double sourceRms = std::sqrt(reference / count);
  const double dryRms = std::sqrt(filtered / count);
  std::printf("%d Hz roll/riser: source %.2f dBFS, filtered dry %.2f dBFS, audible wash %.2f dBFS "
      "(%.2f dB vs source), peak %.5f\n", rate, db(sourceRms), db(dryRms), db(washRms), db(washRms / sourceRms), peak);
  assert(washRms > .3 * sourceRms && washRms > 2 * dryRms && peak < .95);
}

// RISER_BUILD_DROP: the incoming song is not a surrogate for its synth build.
// Exercise the four-bar automation itself AND the production wet bus under A.
void riserBuildDropAudibility(int rate) {
  using bitchord::loopmix::Envelope;
  constexpr double beat = .5, start = 1., strike = 9., peakAt = strike - .12, end = strike + .12;
  Envelope build;
  const auto ramp = [&](double from, double to, float a, float b) {
    for (int point = 0; point <= 16; ++point) {
      const double u = point / 16.;
      build.times.push_back(from + (to - from) * u);
      build.values.push_back(a + (b - a) * float(u * u * (3 - 2 * u)));
    }
  };
  build.times = {0};
  build.values = {0};
  ramp(start, start + beat, 0, .75f * .35f);
  for (const auto [phase, level] : std::array<std::array<double, 2>, 4>{{
      {{.25, .60}}, {{.50, .80}}, {{.75, .95}}, {{1., 1.}}}}) {
    build.times.push_back(start + (peakAt - start) * phase);
    build.values.push_back(.75f * float(level));
  }
  // Avoid duplicate endpoints: Envelope::at uses linearly interpolated knots.
  build.times.pop_back();
  build.values.pop_back();
  ramp(peakAt, strike, .75f, .075f);
  build.times.pop_back();
  build.values.pop_back();
  ramp(strike, end, .075f, 0);

  ClubRiserImpactUnit unit;
  unit.prepare(rate, 0);
  std::array<float, 4> barPeak{};
  float synthPeak = 0;
  int clipped = 0;
  for (int frame = 0; frame < int((end + .4) * rate); ++frame) {
    const double time = double(frame) / rate;
    const auto sample = unit.process(build.at(time), float((time - start) / (strike - start)),
        float(std::fmod(time / beat, 1.)), frame == int(strike * rate), 1.f);
    assert(std::isfinite(sample.left) && std::isfinite(sample.right));
    if (sample.peak() >= 1.f) ++clipped;
    assert(sample.peak() <= ClubRiserImpactUnit::kCapLinear + 1e-5f);
    if (time >= start && time < strike) {
      const int bar = std::clamp(int((time - start) / (4 * beat)), 0, 3);
      barPeak[bar] = std::max(barPeak[bar], sample.peak());
      synthPeak = std::max(synthPeak, sample.peak());
    }
  }
  assert(clipped == 0 && db(synthPeak) > -20 && db(synthPeak) <= -8);
  assert(db(barPeak[0]) > -24);  // not silent for the first three quarters
  for (int bar = 1; bar < 4; ++bar) assert(db(barPeak[bar]) > -20);

  const auto pass = [&](bool enabled) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 0, 12);
    setStraightDeck(renderer, 1, 12);
    auto& a = renderer.deck(0);
    auto& b = renderer.deck(1);
    for (int frame = 0; frame < int(a.left.size()); ++frame) {
      a.left[frame] = a.right[frame] = sine(frame, 65, rate, .55f) +
          sine(frame, 440, rate, .18f) + sine(frame, 2400, rate, .10f);
      if (frame >= int(strike * rate)) {
        const int landed = frame - int(strike * rate);
        b.left[frame] = b.right[frame] = sine(landed, 65, rate, .55f) *
            std::exp(-8.f * float(landed % (rate / 2)) / rate) + sine(landed, 330, rate, .18f);
      }
    }
    a.gain = {{0, strike, strike + 1}, {1, 1, 0}};
    b.gain = {{0, strike - beat, strike + 1}, {0, 0, 1}};
    a.highPassHz = {{0}, {20}};
    for (int point = 0; point <= 16; ++point) {
      const double u = point / 16.;
      a.highPassHz.times.push_back(start + (strike - start) * u);
      a.highPassHz.values.push_back(float(20 * std::pow(100., u * u * (3 - 2 * u))));
    }
    a.harmonicRiserLevel = build;
    if (!enabled) std::fill(a.harmonicRiserLevel.values.begin(), a.harmonicRiserLevel.values.end(), 0.f);
    a.echoSend = {{0, strike - beat, strike, strike + 2}, {0, 0, .18f, 0}};
    a.reverbSend = {{0, strike - beat, strike, strike + 2}, {0, 0, .12f, 0}};
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = beat;
    config.handoverFrame = 11 * int64_t(rate);
    auto& club = config.decks[0];
    club.filterMode = FilterMode::HPF;
    club.filterStartHz = 20;
    club.filterEndHz = 2000;
    club.filterStartFrame = int64_t(start * rate);
    club.filterEndFrame = int64_t(strike * rate);
    club.riserStartFrame = int64_t(start * rate);
    club.riserEndFrame = int64_t(end * rate);
    club.riserImpactFrame = int64_t(strike * rate);
    club.riserImpactEnabled = enabled;
    club.echoSend = club.hallSend = 1;
    club.echoReturn = .45f;
    club.hallReturn = .26f;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    auto pcm = render(renderer, 11 * rate);
    pcm.erase(pcm.begin(), pcm.begin() + renderer.limiterLatencyFrames());
    return pcm;
  };
  const auto dry = pass(false), live = pass(true);
  double residualEnergy = 0;
  float renderedPeak = 0, residualPeak = 0;
  int count = 0;
  for (int frame = 0; frame < int(live.size()); ++frame) {
    assert(std::isfinite(live[frame]) && std::abs(live[frame]) < 1.f);
    renderedPeak = std::max(renderedPeak, std::abs(live[frame]));
    if (frame >= int((start + 2) * rate) && frame < int((strike - beat) * rate)) {
      const float difference = live[frame] - dry[frame];
      residualPeak = std::max(residualPeak, std::abs(difference));
      residualEnergy += double(difference) * difference;
      ++count;
    }
  }
  assert(db(residualPeak) > -20 && db(residualPeak) <= -8);
  assert(db(std::sqrt(residualEnergy / count)) > -30);
  assert(db(renderedPeak) <= -.95);
  std::printf("%d Hz RISER_BUILD_DROP: synth bars %.2f/%.2f/%.2f/%.2f dBFS peak; "
      "rendered build %.2f dBFS peak / %.2f dBFS RMS; master %.2f dBFS; clipped %d\n",
      rate, db(barPeak[0]), db(barPeak[1]), db(barPeak[2]), db(barPeak[3]),
      db(residualPeak), db(std::sqrt(residualEnergy / count)), db(renderedPeak), clipped);
}

void incomingPitchReturnsBeforeHandover(int rate) {
  constexpr float sourceHz = 523.25f;
  constexpr float shiftedHz = 554.36f;
  Renderer renderer(rate);
  setStraightDeck(renderer, 1, 5, 1.035);
  auto& deck = renderer.deck(1);
  for (int frame = 0; frame < int(deck.left.size()); ++frame)
    deck.left[frame] = deck.right[frame] = sine(frame, sourceHz, rate, .2f);
  Vc108RackSettings config;
  config.unified = true;
  config.dryReleaseFrame = rate;
  config.handoverFrame = 3 * rate;
  config.decks[1].pitchSemitones = 1;
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  const auto pcm = render(renderer, 3 * rate);
  assert(levelAt(pcm, rate, shiftedHz, .5, .62) > .07);
  assert(levelAt(pcm, rate, sourceHz, 2.94, 3.0) > .12);
}

void residual(int rate) {
  Renderer renderer(rate);
  setStraightDeck(renderer, 0, 2);
  auto& deck = renderer.deck(0);
  const int length = int(deck.left.size());
  std::vector<float> vocals(length), drums(length), bass(length);
  for (int frame = 0; frame < length; ++frame) {
    vocals[frame] = sine(frame, 440, rate, .19f);
    drums[frame] = sine(frame, 131, rate, .27f);
    bass[frame] = sine(frame, 57, rate, .35f);
    deck.left[frame] = deck.right[frame] = vocals[frame] + drums[frame] + bass[frame] + sine(frame, 718, rate, .12f);
  }
  assert(renderer.setDeckStem(0, 0, vocals.data(), vocals.data(), length));
  assert(renderer.setDeckStem(0, 1, drums.data(), drums.data(), length));
  assert(renderer.setDeckStem(0, 2, bass.data(), bass.data(), length));
  renderer.prepare();
  float error = 0, unityError = 0;
  constexpr float unity[] = {1, 1, 1, 1}, isolatedOther[] = {0, 0, 0, 1};
  for (int frame = 0; frame < length; ++frame) {
    float left, right;
    deck.readStems(frame, 1, 0, unity, left, right);
    unityError = std::max({unityError, std::abs(left - deck.left[frame]), std::abs(right - deck.right[frame])});
    deck.readStems(frame, 1, 0, isolatedOther, left, right);
    error = std::max(error, std::abs(left - sine(frame, 718, rate, .12f)));
  }
  assert(unityError == 0 && error < 1e-4f);
  std::printf("scaled residual max error %.9f; bit-exact unity error %.1f\n", error, unityError);
}

std::vector<AcousticProbeWindow> probePair(int rate, float incomingHz, bool separatedDrums = false,
    bool killIncomingLow = false, int shiftMs = 10) {
  Renderer renderer(rate);
  for (int index = 0; index < 2; ++index) {
    setStraightDeck(renderer, index, 6);
    auto& deck = renderer.deck(index);
    std::vector<float> drums(deck.left.size());
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      const int attack = frame - (1130 + index * shiftMs) * rate / 1000;
      const float kick = attack < 0 ? 0.f : sine(attack, 58, rate, .68f) * std::exp(-float(attack) / (.021f * rate));
      drums[frame] = kick;
      const float bass = (index == 0 ? 1.f : -1.f) * sine(frame, 61, rate, .18f);
      const float pitched = sine(frame, index == 0 ? 440 : incomingHz, rate, .23f);
      deck.left[frame] = deck.right[frame] = bass + pitched + kick;
    }
    if (separatedDrums) assert(renderer.setDeckStem(index, 1, drums.data(), drums.data(), int(drums.size())));
  }
  Vc108RackSettings config;
  config.unified = true;
  if (killIncomingLow) {
    config.decks[1].isolatorEnabled = true;
    config.decks[1].bandGains = {0, 1, 1, 1};
  }
  assert(renderer.setVc108Rack(config));
  return renderer.renderAcousticProbe(rate, rate);
}

void acousticMetrics(int rate) {
  const auto clash = probePair(rate, 466.16376f);
  const auto fifth = probePair(rate, 659.25511f);
  const auto isolated = probePair(rate, 466.16376f, true);
  const auto killed = probePair(rate, 466.16376f, false, true);
  const auto alignedKilled = probePair(rate, 466.16376f, false, true, 0);
  assert(clash.size() == 72 && fifth.size() == clash.size());
  assert(clash.front().startFrame == 0 && clash.front().contextFlag == -1 && clash.front().dryRms[0] > .1);
  assert(clash[10].startFrame == rate && clash[10].contextFlag == 0);
  assert(clash[20].startFrame == 2 * rate && clash[20].contextFlag == 1 && clash[20].dryRms[1] > .1);
  assert(clash[51].startFrame + clash[51].frameCount == int64_t(5.2 * rate));
  assert(clash[52].contextFlag == 2 && clash[52].startFrame == rate);
  assert(clash[62].contextFlag == 3 && clash[62].startFrame == rate);
  assert(std::isnan(clash.front().kickLagMs) && clash[20].harmonicRoughness == 0);
  const auto& onset = clash[11];
  const auto& steady = clash[17];
  assert(steady.subBassRms[0] > .09 && steady.subBassRms[1] > .09 && steady.summedSubBassRms < .035);
  assert(std::abs(onset.kickLagMs - 10) <= 2);
  assert(std::abs(isolated[11].kickLagMs - 10) <= 2);
  assert(std::abs(killed[11].kickLagMs - 10) <= 2);
  assert(std::abs(alignedKilled[11].kickLagMs) <= 3);
  assert(std::isnan(isolated[17].kickLagMs)); // Bass-tail phase is not drum timing.
  assert(steady.harmonicRoughness > fifth[17].harmonicRoughness + .4);
  const auto packed = onset.pack();
  static_assert(packed.size() == 16);
  assert(packed[8] == onset.summedSubBassRms && packed[9] == onset.kickOnsetPeak[0] &&
      packed[11] == onset.kickLagMs && packed[12] == onset.harmonicRoughness &&
      packed[13] == onset.summedLufs && packed[14] == onset.truePeakDbtp && packed[15] == 0);
  std::printf("probe 16 doubles, contexts 10/10/20; kick lag %.2f ms; summed sub RMS %.5f (decks %.5f / %.5f); "
      "roughness m2 %.5f vs P5 %.5f\n", onset.kickLagMs, steady.summedSubBassRms,
      steady.subBassRms[0], steady.subBassRms[1], steady.harmonicRoughness, fifth[27].harmonicRoughness);
}

void automationAndRoll(int rate) {
  Renderer renderer(rate);
  setStraightDeck(renderer, 0, 6);
  auto& deck = renderer.deck(0);
  for (int frame = 0; frame < int(deck.left.size()); ++frame)
    deck.left[frame] = deck.right[frame] = sine(frame, 48, rate, .35f);
  deck.lowDb = {{0}, {-30}};
  auto* low = bitchord::loopmix::v2Envelope(deck, bitchord::loopmix::LR4_LOW_GAIN);
  *low = {{0, 1.49, 1.51, 4}, {1, 1, 0, 0}};
  deck.loopStart = 0;
  deck.loopEnd = 2 * rate;
  renderer.setLoopRoll(0, true, 0, .5, 4, 8);
  renderer.prepare();
  assert(deck.loopEndAt(.25) == 2 * rate && deck.loopEndAt(2.1) == rate &&
      deck.loopEndAt(3.1) == rate / 2 && deck.loopEndAt(3.6) == rate / 4);
  const auto pcm = render(renderer, 4 * rate);
  assert(levelAt(pcm, rate, 48, .4, .7) > .28);
  assert(levelAt(pcm, rate, 48, 1.7, 1.9) < .01);
  std::printf("LR4 automation bypasses shelf; loop-roll windows 4/2/1/0.5 beats\n");
}

void loopMicroCrossfade(int rate) {
  Renderer renderer(rate);
  const int length = rate;
  for (int index = 0; index < 2; ++index) {
    auto& deck = renderer.deck(index);
    deck.left.resize(length);
    deck.right.resize(length);
    for (int frame = 0; frame < length; ++frame)
      deck.left[frame] = deck.right[frame] = .8f * sine(frame, 205, rate);
    deck.loopStart = 0;
    deck.loopEnd = rate / 3;  // mid-period, so loop start and end disagree
    deck.releaseAt = 1e18;
    deck.knotTimes = {0, double(length)};
    deck.knotPositions = {0, double(length)};
    deck.stopAt = 10;
  }
  Vc108RackSettings config;
  config.unified = true;
  for (auto& deck : config.decks) deck.microCrossfadeMs = 5.0;
  config.decks[1].loopStartFrame = 0;
  config.decks[1].loopEndFrame = rate / 3;
  config.decks[1].loopReleaseFrame = 2 * config.decks[1].loopEndFrame;
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  for (int index = 0; index < 2; ++index) {
    const auto& deck = renderer.deck(index);
    assert(deck.clubMicroSeam && std::abs(deck.microSeamMs - 5.0) < 1e-9);
    const int seam = int(std::lround(.005 * rate));
    float a = 0, b = 0;
    deck.read(deck.loopEnd - 1, seam, a, b);
    const float before = a;
    deck.read(deck.loopEnd, seam, a, b);
    const float seamStep = std::abs(a - before);
    deck.read(deck.loopEnd - 1, 1, a, b);
    const float beforeHard = a;
    deck.read(deck.loopEnd, 1, a, b);
    const float hardStep = std::abs(a - beforeHard);
    assert(seamStep < .15f);  // 5 ms equal-power wrap is click-free
    assert(hardStep > .4f);   // an un-crossfaded wrap clicks badly
    std::printf("loop wrap deck %d: 5 ms seam step %.4f vs hard step %.4f\n",
        index, seamStep, hardStep);
  }
  const auto& incoming = renderer.deck(1);
  const auto release = config.decks[1].loopReleaseFrame;
  assert(incoming.sampleAt(release - 1) == incoming.loopEnd - 1);
  assert(incoming.sampleAt(release) == incoming.loopEnd);
  assert(incoming.sampleAt(release + 1) == incoming.loopEnd + 1);
  assert(incoming.trackSecondsAt(release, rate) == double(incoming.loopEnd) / rate);
}

void scheduledLoopRepeats(int rate) {
  Renderer renderer(rate);
  const int length = 6 * rate;
  for (int index = 0; index < 2; ++index) {
    auto& deck = renderer.deck(index);
    deck.left.resize(length);
    deck.right.resize(length);
    for (int frame = 0; frame < length; ++frame) {
      // Low sine everywhere (seam-band measurable) plus an attack burst only at the loop
      // start: a hard restart steps by the burst, a crossed seam does not.
      const int inLoop = frame % (2 * rate);
      const float burst = inLoop < rate / 10 ? .3f * (1.f - float(inLoop) / float(rate / 10)) : 0.f;
      const float v = .5f * sine(frame, 55, rate) + burst;
      deck.left[frame] = deck.right[frame] = v;
    }
    deck.loopStart = 0;
    deck.loopEnd = 2 * rate;
    deck.releaseAt = 1e18;
    deck.knotTimes = {0, double(length)};
    deck.knotPositions = {0, double(length)};
    deck.stopAt = 10;
  }
  Vc108RackSettings config;
  config.unified = true;
  config.beatSec = .5;
  for (auto& d : config.decks) d.microCrossfadeMs = 242.0;
  config.decks[0].loopStartFrame = 0;
  config.decks[0].loopEndFrame = 2 * rate;
  config.decks[0].loopReleaseFrame = int64_t(1.75 * rate) + rate / 2;
  config.decks[0].loopScheduleEnds = {rate, rate / 2, rate / 4};
  config.decks[0].loopScheduleSeams = {0, rate / 10, rate / 20};
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  const auto& deck = renderer.deck(0);
  assert(deck.schedEnds.size() == 3 && deck.schedStarts.size() == 3);
  assert(deck.sampleAt(rate - 1) == rate - 1);
  assert(deck.sampleAt(rate) == 0);                    // segment 1 restarts at the attack
  assert(deck.sampleAt(rate + rate / 2 - 1) == rate / 2 - 1);
  assert(deck.sampleAt(rate + rate / 2) == 0);         // segment 2 restarts at the attack
  assert(deck.sampleAt(rate + rate / 2 + rate / 4) == rate / 4);  // open continuation
  assert(deck.sampleAt(rate + rate / 2 + rate / 4 + rate / 4) == rate / 2);  // open tail continues from last segment end
  assert(deck.sampleAt(int64_t(deck.releaseAt)) == deck.loopEnd);
  const int seam = int(.242 * rate);
  float a = 0, b = 0;
  deck.read(rate - 1, seam, a, b);
  const float before = a;
  deck.read(rate, seam, a, b);
  const float seamStep = std::abs(a - before);
  deck.read(rate - 1, 1, a, b);
  const float beforeHard = a;
  deck.read(rate, 1, a, b);
  const float hardStep = std::abs(a - beforeHard);
  assert(seamStep < .05f);         // crossed seam is continuous
  assert(hardStep > .2f);          // hard restart steps by the attack burst
  assert(!deck.seamLow.empty());   // scheduled seam bands prepared on the control path
  assert(std::abs(deck.seamLowAt(rate + 100, 0, 0.f)) > .1f);  // 55 Hz tail measured in-band
  const auto& steady = renderer.deck(1);
  assert(steady.schedEnds.empty());
  assert(steady.sampleAt(2 * rate) == 0);  // legacy steady wrap unchanged
  // Seam ceiling enforced at install: outgoing hook shape keeps its long seam,
  // the incoming deck clamps to the 32 ms general limit.
  assert(std::abs(deck.microSeamMs - 242.0) < 1e-9);
  assert(std::abs(steady.microSeamMs - 32.0) < 1e-9);
  // Non-unity stem mix at a scheduled seam ducks the tail lows (no doubled sub).
  {
    std::vector<float> drumsL(size_t(length > 0 ? length : 0)), drumsR(size_t(length > 0 ? length : 0));
    for (int f = 0; f < length; ++f) drumsL[size_t(f)] = drumsR[size_t(f)] = deck.left[size_t(f)];
    assert(renderer.setDeckStem(0, 1, drumsL.data(), drumsR.data(), length));
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    const auto& sdeck = renderer.deck(0);
    assert(!sdeck.schedEnds.empty());
    const float gains[4] = {1.f, .5f, 1.f, 1.f};  // vocal, drums, backing, other(dry)
    const int64_t seamMid = rate + rate / 20;     // segment 1, half-way through its seam ring
    float sl = 0.f, sr = 0.f;
    sdeck.readStems(seamMid, seam, 0.0, gains, sl, sr);
    int64_t hi = -1, ta = -1;
    float wi = 1.f, wt = 0.f;
    assert(sdeck.tapsPlain(seamMid, seam, hi, ta, wi, wt));
    assert(ta >= 0);
    auto mixAt = [&](int64_t at) {
      const auto st = sdeck.stemAt(1, at);
      const float c = gains[1] - gains[3];
      return std::pair<float, float>{sdeck.sample(at, 0) + c * st.left, sdeck.sample(at, 1) + c * st.right};
    };
    const auto hd = mixAt(hi), tl = mixAt(ta);
    const float noDuck = hd.first * wi + tl.first * wt;
    assert(std::abs(sl - noDuck) > .05f);  // prepared low band ducked the tail
    std::printf("stem-mix seam duck: %.4f vs unducked %.4f\n", sl, noDuck);
    // stemGuide (gain-steering) ducks the same tail, scaled by the stem's low share.
    const auto guide = sdeck.stemGuide(1, seamMid, seam, 0.0);
    const auto gHead = sdeck.stemAt(1, hi), gTail = sdeck.stemAt(1, ta);
    const float guideNoDuck = gHead.left * wi + gTail.left * wt;
    assert(std::abs(guide.left - guideNoDuck) > .02f);
    std::printf("stem-guide seam duck: %.4f vs unducked %.4f\n", guide.left, guideNoDuck);
  }
  std::printf("scheduled riser-chop: restarts at attack, seam step %.4f vs hard %.4f\n", seamStep, hardStep);
}

void wetMaster(int rate) {
  auto probe = [&](bool effects, float riserLevel = 0.f) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 0, 7);
    auto& deck = renderer.deck(0);
    for (int frame = 0; frame < int(deck.left.size()); ++frame)
      deck.left[frame] = deck.right[frame] = .53f * (sine(frame, 204, rate) + sine(frame, 816, rate));
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = .5;
    if (effects) {
      auto& club = config.decks[0];
      club.echoSend = club.echoReturn = club.hallSend = club.hallReturn = 1.f;
      club.echoFeedback = .85f;
      club.hallFreezeFrame = rate * 3;
      club.riserLevel = riserLevel;
    }
    assert(renderer.setVc108Rack(config));
    return renderer.renderAcousticProbe(0, 4 * rate);
  };
  const auto wet = probe(true), dry = probe(false), wetWithRiser = probe(true, .05f);
  assert(!wet.empty() && wet.size() == dry.size() && wetWithRiser.size() == wet.size());
  double spike = -100, riserSpike = -100;
  for (size_t index = 25; index < wet.size(); ++index) {
    if (wet[index].contextFlag == 0) {
      spike = std::max(spike, wet[index].summedLufs - dry[index].summedLufs);
      riserSpike = std::max(riserSpike, wetWithRiser[index].summedLufs - dry[index].summedLufs);
    }
  }
  assert(spike <= 1.5);
  assert(riserSpike <= 1.5);  // non-roll riser must never uncap echo/hall returns
  std::printf("max full-scale echo+hall spike %.5f LU (with non-roll riser %.5f LU)\n", spike, riserSpike);
}

void acousticLandingScopeAndAlignedSources(int rate) {
  Renderer renderer(rate);
  for (int index = 0; index < 2; ++index) {
    setStraightDeck(renderer, index, 8);
    auto& deck = renderer.deck(index);
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      const float amplitude = index == 0 ? .08f : frame < 4 * rate ? .16f : .32f;
      deck.left[frame] = deck.right[frame] = sine(frame, 440, rate, amplitude);
    }
  }
  renderer.deck(0).gain.times = {0, 1};
  renderer.deck(0).gain.values = {1, 0};
  renderer.deck(1).gain.times = {0, 1};
  renderer.deck(1).gain.values = {0, 1};
  Vc108RackSettings config;
  config.unified = true;
  config.beatSec = .5;
  config.handoverFrame = 2 * rate;
  config.dryReleaseFrame = rate;
  config.deckBAutoTrimDb = -.5f;
  config.postHandoverTrimGlideSec = 2;
  assert(renderer.setVc108Rack(config));
  // Mirror LoopMixSession.kt:1273, which arms IN's handover fadeOutAt before probing.
  renderer.deck(1).runOn = true;
  const double handoverFadeAt = renderer.deck(1).releasedPositionOf(2.0, rate);
  renderer.deck(1).fadeOutAt.store(handoverFadeAt, std::memory_order_relaxed);
  const auto windows = renderer.renderAcousticProbe(0, rate);
  assert(renderer.deck(1).fadeOutAt.load(std::memory_order_relaxed) == handoverFadeAt);
  auto at = [&](int flag, int tenth) -> const AcousticProbeWindow& {
    const auto found = std::find_if(windows.begin(), windows.end(), [&](const auto& window) {
      return window.contextFlag == flag && window.startFrame == int64_t(tenth) * (rate / 10);
    });
    assert(found != windows.end());
    return *found;
  };
  assert(at(0, 49).startFrame + at(0, 49).frameCount == 5 * rate);
  assert(at(2, 20).dryRms[0] > .05 && at(3, 20).dryRms[1] > .10);
  assert(std::abs(at(3, 42).summedLufs - at(3, 32).summedLufs - db(2)) < .02);
  assert(std::abs(at(0, 32).summedLufs - at(3, 32).summedLufs) < .15);
  assert(at(0, 32).truePeakDbtp <= -.95);
  std::printf("acoustic probe covers landing/recovery + solo bar through 5s with aligned source controls at %d Hz\n", rate);
}

void benchmark(int rate) {
  using Clock = std::chrono::steady_clock;
  Renderer renderer(rate);
  Vc108RackSettings config;
  config.unified = true;
  config.deckBAutoTrimDb = -2;
  config.vocalUnmaskAmount = .7f;
  for (int index = 0; index < 2; ++index) {
    setStraightDeck(renderer, index, 11, index == 0 ? 1.06 : .96);
    auto& deck = renderer.deck(index);
    auto& club = config.decks[index];
    club.isolatorEnabled = true;
    club.bandGains = {.52f, .95f, .86f, 1.f};
    club.filterMode = FilterMode::SPLIT_MID;
    club.filterStartHz = 550;
    club.filterEndHz = 1550;
    club.filterEndFrame = 8 * rate;
    club.echoSend = club.echoReturn = club.hallSend = club.hallReturn = .65f;
    club.riserLevel = .6f;
    club.riserPitchClass = 5 + index;
    club.riserImpactEnabled = true;
    club.riserImpactFrame = 3 * int64_t(rate);
    club.muffleWarmth = 1.f;
    club.pitchSemitones = index == 1 ? 1.f : 0.f;
    club.vocalMatchDb = index == 0 ? -2.f : 0.f;
    std::vector<float> voice(deck.left.size());
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      voice[frame] = sine(frame, 450 + 70 * index, rate, .17f);
      deck.left[frame] = sine(frame, 87 + 7 * index, rate, .39f) + voice[frame];
      deck.right[frame] = sine(frame, 173 + 9 * index, rate, .35f) + voice[frame];
    }
    assert(renderer.setDeckStem(index, 0, voice.data(), voice.data(), int(voice.size())));
  }
  for (int point = 0; point <= 100; ++point) {
    renderer.deck(0).energyGain.times.push_back(point * .11);
    renderer.deck(0).energyGain.values.push_back(point % 2 ? .94f : 1.f);
  }
  renderer.deck(0).vocalForeground.times = {0, 1};
  renderer.deck(0).vocalForeground.values = {0, .6f};
  assert(renderer.setVc108Rack(config));
  renderer.prepare();
  constexpr int frames = 1024, blockCount = 320;
  std::array<float, 2 * frames> pcm{};
  int64_t now = renderer.firstFrame();
  double total = 0, maximum = 0;
  double maximumCpu = 0;
  const auto cpuClock = [] {
#if defined(CLOCK_THREAD_CPUTIME_ID)
    timespec now{};
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &now);
    return 1000. * now.tv_sec + 1e-6 * now.tv_nsec;
#else
    return 1000. * std::clock() / CLOCKS_PER_SEC;
#endif
  };
  double firstWall = 0, firstCpu = 0;
  allocations = 0;
  countAllocations = true;
  for (int warmup = 0; warmup < 64; ++warmup, now += frames) {
    const double cpuStarted = cpuClock();
    const auto started = Clock::now();
    renderer.render(now, pcm.data(), frames);
    if (warmup == 0) {
      firstWall = std::chrono::duration<double, std::milli>(Clock::now() - started).count();
      firstCpu = cpuClock() - cpuStarted;
    }
  }
  countAllocations = false;
  std::printf("first prepared DSP block: wall %.6f ms, CPU %.6f ms; %zu warmup allocations\n", firstWall, firstCpu, allocations);
  // Single-block wall/CPU maxima are informational: a shared VM's scheduler can
  // spike any one block. Correctness gates are the mean, p95 and allocations.
  assert(allocations == 0);
  std::array<double, blockCount> samples{};
  allocations = 0;
  countAllocations = true;
  for (int block = 0; block < blockCount; ++block, now += frames) {
    const double cpuStarted = cpuClock();
    const auto started = Clock::now();
    renderer.render(now, pcm.data(), frames);
    const double duration = std::chrono::duration<double, std::milli>(Clock::now() - started).count();
    maximumCpu = std::max(maximumCpu, cpuClock() - cpuStarted);
    samples[block] = duration;
    total += duration;
    maximum = std::max(maximum, duration);
  }
  countAllocations = false;
  for (int block = 0; block < blockCount; ++block)
    if (samples[block] >= 1.3) std::printf("slow DSP block %d: wall %.6f ms\n", block, samples[block]);
  std::sort(samples.begin(), samples.end());
  const double mean = total / blockCount;
  const double p95 = samples[blockCount * 95 / 100];
  std::printf("full DSP %d x %d: wall mean %.6f ms, p95 %.6f ms, max %.6f ms (info); CPU max %.6f ms (info); %zu allocations\n",
      blockCount, frames, mean, p95, maximum, maximumCpu, allocations);
  std::fflush(stdout);
  // Re-based for the stretch hop of window / 4 (vc132): the old hop of 1024 frames barely
  // overlapped its windows and was heard as grainy static. Same machine, same flags: old hop
  // mean ~1.05 ms, new ~1.51 ms per 1024-frame block (~7% of real time). The phone's own
  // headroom is reported per mix in mix.complete (underruns / lateBlocks).
  assert(allocations == 0 && mean < 1.75 && p95 < 2.0);

  auto isoTiming = [&](bool active) {
    LR4Isolator isolator;
    const std::array<float, 4> targets = active ? std::array<float, 4>{.8f, 1, 1, 1} : std::array<float, 4>{1, 1, 1, 1};
    isolator.prepare(rate, targets);
    float sum = 0;
    const auto started = Clock::now();
    for (int block = 0; block < blockCount; ++block) for (int sample = 0; sample < frames; ++sample) {
      const Stereo input{pcm[2 * sample], pcm[2 * sample + 1]};
      const auto output = isolator.process(input, targets);
      if (!active) assert(input.left == output.left && input.right == output.right);
      sum += output.left;
    }
    const auto duration = std::chrono::duration<double, std::milli>(Clock::now() - started).count() / blockCount;
    assert(std::isfinite(sum));
    return duration;
  };
  const double bypass = isoTiming(false), active = isoTiming(true);
  std::printf("LR4/1024 bit-exact bypass %.6f ms; active %.6f ms\n", bypass, active);
  assert(bypass < active);
}

}  // namespace

// vc108 rack flanger lanes: bypass, full-scale feedback bound, continuous LFO phase,
// comb notch spacing, zero allocations and per-1024-frame cost.
void flangerLanes(int rate) {
  using lm::Flanger;
  const double sr = double(rate);
  {
    Flanger f;
    f.setupLane(rate);
    assert(f.enabled && f.extended);
    assert(int(f.left.size()) == lm::kFlangerLaneBufferSamples);
    assert(int(f.right.size()) == lm::kFlangerLaneBufferSamples);
    assert(std::fabs(f.centerDelaySec - 0.00365) < 1e-9);
    assert(std::fabs(double(f.depthSeconds) - 0.0057) < 1e-6);
    assert(std::fabs(f.stereoOffsetDeg - 45.f) < 1e-6f);
    float l = 0, r = 0;
    for (int i = 0; i < 20000; ++i) f.applyLane(.1f, .1f, 5.f, 5.f, 1000.0, l, r, sr);
    assert(f.smoothedWet <= lm::kFlangerMaxWet + 1e-5f);
    assert(f.smoothedFeedback <= lm::kFlangerMaxFeedback + 1e-5f);
    assert(f.smoothedPeriod <= lm::kFlangerMaxPeriodSec + 1e-3);
  }

  const auto renderDeck = [&](bool lanes, bool zeroWet, bool& enabled) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 0, 3);
    auto& deck = renderer.deck(0);
    for (int frame = 0; frame < int(deck.left.size()); ++frame) {
      deck.left[frame] = sine(frame, 110, rate, .25f) + sine(frame, 440, rate, .2f) + sine(frame, 2300, rate, .1f);
      deck.right[frame] = .8f * deck.left[frame] + sine(frame, 730, rate, .12f);
    }
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = .5;
    config.handoverFrame = 2 * rate;
    assert(renderer.setVc108Rack(config));
    if (lanes) {
      deck.flangerLaneWet = zeroWet ? bitchord::loopmix::Envelope{{0, 2.0}, {0.f, 0.f}}
          : bitchord::loopmix::Envelope{{0, .4, 1.0, 1.6, 2.0}, {0, 0, .45f, .35f, 0}};
      deck.flangerFeedback = {{0, 2.0}, {.45f, .72f}};
      deck.flangerLfoPeriod = {{0, 1.0, 2.0}, {2.0f, 2.0f, 1.0f}};
    }
    renderer.prepare();
    enabled = deck.flanger.enabled;
    assert(deck.flanger.extended == enabled);
    return render(renderer, 2 * rate);
  };
  bool bypassEnabled = true, zeroEnabled = true;
  const auto bypass = renderDeck(false, false, bypassEnabled);
  const auto zeroWet = renderDeck(true, true, zeroEnabled);
  assert(!bypassEnabled && zeroEnabled);
  assert(bypass == zeroWet);

  // Full-scale input at the feedback ceiling: finite and bounded, with tanh in the feedback path.
  {
    Flanger f;
    f.setupLane(rate);
    float maxWet = 0, maxOut = 0;
    for (int i = 0; i < 2 * rate; ++i) {
      const float inL = (i & 1) ? 1.f : -1.f;
      const float inR = -inL;
      float wl = 0, wr = 0;
      f.applyLane(inL, inR, lm::kFlangerMaxWet, lm::kFlangerMaxFeedback, .5, wl, wr, sr);
      assert(std::isfinite(wl) && std::isfinite(wr));
      maxWet = std::max({maxWet, std::abs(wl), std::abs(wr)});
      maxOut = std::max({maxOut, std::abs(inL + wl), std::abs(inR + wr)});
    }
    assert(std::isfinite(maxWet) && std::isfinite(maxOut));
    assert(maxWet <= 1.3f && maxOut <= 2.3f);
    std::printf("%d Hz flanger feedback %.2f full-scale: max wet %.5f, max out %.5f\n",
        rate, double(lm::kFlangerMaxFeedback), maxWet, maxOut);
  }

  // Changing the LFO period from 4 bars to 2 bars must not step the phase or waveform.
  {
    Flanger f;
    f.setupLane(rate);
    const double changeAt = 1.0;
    double maxPre = 0, maxPost = 0;
    float prev = 0;
    for (int i = 0; i < 2 * rate; ++i) {
      const double t = double(i) / sr;
      const float input = sine(i, 110, rate, .4f);
      float wl = 0, wr = 0;
      f.applyLane(input, input, .55f, .72f, t < changeAt ? 8.0 : 4.0, wl, wr, sr);
      if (i > 0) {
        const double delta = std::abs(double(wl) - double(prev));
        if (t > changeAt - .2 && t < changeAt) maxPre = std::max(maxPre, delta);
        if (t >= changeAt && t < changeAt + .2) maxPost = std::max(maxPost, delta);
      }
      prev = wl;
    }
    assert(maxPre > 0 && maxPost < 1.6 * maxPre + 1e-3);
    std::printf("%d Hz flanger period 4->2 bars max step before %.6f after %.6f\n", rate, maxPre, maxPost);
  }

  // Notch spacing of dry + wet delayed comb equals 1 / delay.
  {
    const double d = 0.00365;
    const double expectedSpacing = 1.0 / d;
    std::vector<double> notches, gains;
    const int settle = rate / 20, measure = rate / 10;
    for (int hz = 400; hz <= 2000; ++hz) {
      Flanger f;
      f.setupLane(rate);
      f.depthSeconds = 0.f;
      f.wetHpf.bypass();
      double inPower = 0, outPower = 0;
      for (int i = 0; i < settle + measure; ++i) {
        const float input = sine(i, float(hz), rate, .2f);
        float wl = 0, wr = 0;
        f.applyLane(input, input, .55f, 0.f, 30.0, wl, wr, sr);
        if (i >= settle) {
          inPower += double(input) * input;
          const double out = double(input) + wl;
          outPower += out * out;
        }
      }
      gains.push_back(std::sqrt(outPower / inPower));
    }
    for (size_t k = 1; k + 1 < gains.size(); ++k) {
      if (gains[k] < gains[k - 1] && gains[k] <= gains[k + 1] && gains[k] < 0.80) {
        notches.push_back(400.0 + double(k));
      }
    }
    assert(notches.size() >= 4);
    for (size_t k = 1; k < notches.size(); ++k) {
      const double spacing = notches[k] - notches[k - 1];
      assert(std::fabs(spacing - expectedSpacing) < expectedSpacing * .03);
    }
    std::printf("%d Hz flanger notch spacing %.2f Hz (expected %.2f Hz), %zu notches\n",
        rate, notches.size() > 1 ? notches[1] - notches[0] : 0.0, expectedSpacing, notches.size());
  }

  // Extended lanes in the renderer: zero audio-thread allocations and cost per 1024 frames.
  {
    const auto run = [&](bool lanes) {
      Renderer renderer(rate);
      setStraightDeck(renderer, 0, 4);
      auto& deck = renderer.deck(0);
      for (int frame = 0; frame < int(deck.left.size()); ++frame) {
        deck.left[frame] = sine(frame, 110, rate, .2f) + sine(frame, 880, rate, .15f);
        deck.right[frame] = deck.left[frame];
      }
      Vc108RackSettings config;
      config.unified = true;
      config.beatSec = .5;
      config.handoverFrame = 3 * rate;
      assert(renderer.setVc108Rack(config));
      if (lanes) {
        deck.flangerLaneWet = {{0, .5, 1.0, 1.5, 2.0, 2.5}, {0, .2f, .5f, .55f, .4f, 0}};
        deck.flangerFeedback = {{0, 2.5}, {.45f, .72f}};
        deck.flangerLfoPeriod = {{0, 1.5, 2.5}, {2.0f, 2.0f, 1.0f}};
      }
      renderer.prepare();
      constexpr int frames = 1024, blocks = 120;
      std::array<float, 2 * frames> pcm{};
      int64_t now = renderer.firstFrame();
      for (int warm = 0; warm < 16; ++warm, now += frames) renderer.render(now, pcm.data(), frames);
      allocations = 0;
      countAllocations = true;
      const auto started = std::chrono::steady_clock::now();
      for (int block = 0; block < blocks; ++block, now += frames) renderer.render(now, pcm.data(), frames);
      const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
      countAllocations = false;
      assert(allocations == 0);
      return ms / blocks;
    };
    const double bypassMs = run(false);
    const double activeMs = run(true);
    std::printf("%d Hz flanger lanes per 1024 frames: bypass %.6f ms, active %.6f ms\n", rate, bypassMs, activeMs);
  }
}

// One crossover split between the decks: A keeps the low tone, B takes the high one. With both faders open the
// level must not move when B joins, because nothing is heard twice.
void splitSpectrumKeepsLevel(int rate) {
  const auto level = [&](bool withB) {
    Renderer renderer(rate);
    setStraightDeck(renderer, 0, 6);
    setStraightDeck(renderer, 1, 6);
    auto& a = renderer.deck(0);
    auto& b = renderer.deck(1);
    for (int frame = 0; frame < int(a.left.size()); ++frame) {
      a.left[frame] = a.right[frame] = sine(frame, 110, rate, .25f);
      b.left[frame] = b.right[frame] = sine(frame, 110, rate, .25f);
    }
    a.gain = {{0}, {1}};
    b.gain = {{0, 2, 2.3}, {0, 0, withB ? 1.f : 0.f}};
    a.lowPassHz = {{0}, {4000}};
    b.highPassHz = {{0}, {4000}};
    Vc108RackSettings config;
    config.unified = true;
    config.beatSec = .5;
    config.handoverFrame = 6 * int64_t(rate);
    config.decks[0].filterMode = FilterMode::LPF24;
    config.decks[1].filterMode = FilterMode::HPF;
    assert(renderer.setVc108Rack(config));
    renderer.prepare();
    return rms(render(renderer, 6 * rate), 3 * rate, rate);
  };
  const double step = db(level(true) / level(false));
  assert(std::abs(step) < .1);
  std::printf("%d Hz split spectrum: %.3f dB when B joins\n", rate, step);
}

int main() {
  for (int rate : {44100, 48000}) {
    dropKickAndDenseGain(rate);
    beatOneBrightness(rate);
    arrivalBodyContinuity(rate);
    trimRecoveryAtSplice(rate);
    isolator(rate);
    isolatorReturnToBypass(rate);
    filter(rate);
    filter24(rate);
    riserImpact(rate);
    riserImpactReferenceGain(rate);
    echo(rate);
    hall(rate);
    unmask(rate);
    limiter(rate);
    flangerLanes(rate);
    splitSpectrumKeepsLevel(rate);
    limiterIndependentPeak(rate);
    gracefulLoopCarry(rate, false);
    gracefulLoopCarry(rate, true);
    approachRamp(rate, false);
    approachRamp(rate, true);
    continuousBeatKnots(rate);
    keyLockedTransport(rate);
    keyLockedSplice(rate);
    creativeInsertsUnderClubRack(rate);
    rollRiserAudibility(rate);
    riserBuildDropAudibility(rate);
    incomingPitchReturnsBeforeHandover(rate);
    incomingHallLanding(rate);
    clubFilterEnvelope(rate, FilterMode::LPF24, 1);
    clubFilterEnvelope(rate, FilterMode::HPF, 1);
    for (bool useHandover : {false, true}) for (int deckIndex = 0; deckIndex < 2; ++deckIndex)
      clubTailRetirement(rate, deckIndex, useHandover);
    std::printf("vc108 DSP passed at %d Hz\n", rate);
  }
  constexpr int rate = 48000;
  residual(rate);
  transportSelection(rate);
  dryReleasePreservesPolarity(rate);
  acousticMetrics(rate);
  acousticLandingScopeAndAlignedSources(rate);
  automationAndRoll(rate);
  clubFilterEnvelope(rate, FilterMode::LPF24, 0);
  clubFilterEnvelope(rate, FilterMode::HPF, 0);
  loopMicroCrossfade(rate);
  scheduledLoopRepeats(rate);
  wetMaster(rate);
  if (std::getenv("VC108_SKIP_BENCHMARK") == nullptr) benchmark(rate);
  std::puts("vc110 hard gate 1 passed at 48000 Hz");
}
