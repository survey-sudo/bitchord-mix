#include "loopmix/loop_mix_renderer.h"

#include <cassert>
#include <cstdlib>
#include <cstdio>
#include <new>

using namespace bitchord::loopmix::vc108;
using bitchord::loopmix::Renderer;
using bitchord::loopmix::Vc108RackSettings;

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
  for (float hz : {20.f, 40.f, 150.f, 400.f, 650.f, 1500.f, 3500.f, 10000.f, 20000.f}) {
    iso.prepare(rate);
    const double result = response(rate, hz, [&](Stereo in) { return iso.process(in); });
    assert(std::abs(result) < .05);
  }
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
    for (int sample = 0; sample < count; ++sample)
      if (now + sample >= 0) output[now + sample] = block[2 * sample];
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
  assert(first.size() == 21 && repeat.size() == first.size() && first.back().frameCount == 11);
  assert(first[12].vocalRms[0] > .09 && first[12].dryRms[0] > .09);
  assert(first[16].vocalRms[0] < first[12].vocalRms[0] * .5);
  assert(first[19].vocalRms[0] == 0 && first[19].dryRms[0] == 0);
  assert(first[12].summedLufs > -26 && first[12].truePeakDbtp < -.95);
  assert(first[12].dryRms[1] == 0 && first[12].kickOnsetPeak[1] == 0);
  for (size_t index = 0; index < first.size(); ++index) {
    assert(first[index].startFrame == int64_t(index) * (rate / 10));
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
  const auto output = render(renderer, 2 * rate);
  for (int frame = rate / 4; frame < 2 * rate; ++frame) {
    assert(std::isfinite(output[frame]));
    assert(std::abs(output[frame] - output[frame - 1]) < .08f);
  }
  const float shiftedHz = float(523.25 * std::exp2(1.0 / 12));
  for (double start : {.25, .47, .7, 1.15, 1.47, 1.7})
    assert(levelAt(output, rate, shiftedHz, start, start + .12) > .07);
}

}  // namespace

int main() {
  for (int rate : {44100, 48000}) {
    isolator(rate);
    filter(rate);
    echo(rate);
    hall(rate);
    unmask(rate);
    limiter(rate);
    limiterIndependentPeak(rate);
    gracefulLoopCarry(rate, false);
    gracefulLoopCarry(rate, true);
    approachRamp(rate, false);
    approachRamp(rate, true);
    std::printf("vc108 DSP passed at %d Hz\n", rate);
  }
}
