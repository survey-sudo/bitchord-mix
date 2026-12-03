#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <string_view>
#include <vector>

namespace bitchord::loopmix::vc105 {

inline constexpr double pi = 3.14159265358979323846;

struct Stereo {
  float left = 0, right = 0;
  Stereo operator+(Stereo other) const { return {left + other.left, right + other.right}; }
  Stereo operator-(Stereo other) const { return {left - other.left, right - other.right}; }
  Stereo operator*(float gain) const { return {left * gain, right * gain}; }
  float peak() const { return std::max(std::abs(left), std::abs(right)); }
};

inline float clean(float sample) { return std::abs(sample) < 1.e-22f ? 0.f : sample; }
inline float smooth(double time, double begin, double end) {
  const float position = float(std::clamp((time - begin) / std::max(.000001, end - begin), 0., 1.));
  return position * position * (3.f - 2.f * position);
}

inline float raisedCosine(double time, double begin, double end) {
  if (time <= begin) return 0.f;
  if (time >= end) return 1.f;
  const double sine = std::sin(.5 * pi * (time - begin) / (end - begin));
  return float(sine * sine);
}

struct Svf {
  struct Band { Stereo low, band, high; };
  double a = 1, b = 0, c = 0, damping = 1.414213562373095;
  std::array<double, 2> integrator1{}, integrator2{};

  void tune(double sampleRate, double hz, double quality = .7071067811865475) {
    const double frequency = std::tan(pi * std::clamp(hz / sampleRate, .00001, .47));
    damping = 1. / quality;
    a = 1. / (1. + frequency * (frequency + damping));
    b = frequency * a;
    c = frequency * b;
  }

  Band tick(Stereo input) {
    auto process = [&](int channel, double sample) {
      const double error = sample - integrator2[channel];
      const double band = a * integrator1[channel] + b * error;
      const double low = integrator2[channel] + b * integrator1[channel] + c * error;
      const double next1 = 2. * band - integrator1[channel];
      const double next2 = 2. * low - integrator2[channel];
      integrator1[channel] = std::abs(next1) > 1.e-25 ? next1 : 0.;
      integrator2[channel] = std::abs(next2) > 1.e-25 ? next2 : 0.;
      return std::array<float, 3>{float(low), float(band), float(sample - damping * band - low)};
    };
    const auto left = process(0, input.left), right = process(1, input.right);
    return {{left[0], right[0]}, {left[1], right[1]}, {left[2], right[2]}};
  }

  Stereo allPass(Stereo input) {
    return input - tick(input).band * float(2. * damping);
  }
};

struct AdaaTanh {
  double previous = 0, primitivePrevious = 0;
  static double primitive(double value) {
    const double magnitude = std::abs(value);
    return magnitude + std::log1p(std::exp(-2. * magnitude)) - .69314718055994530942;
  }
  float tick(float input) {
    const double current = std::isfinite(input) ? double(input) : 0.;
    const double nextPrimitive = primitive(current);
    const double delta = current - previous;
    const double result = std::abs(delta) < .00001 ? std::tanh(.5 * (current + previous)) :
        (nextPrimitive - primitivePrevious) / delta;
    previous = current;
    primitivePrevious = nextPrimitive;
    return float(result);
  }
};

struct DjmFilterSweep {
  struct Cascade {
    Svf first, second;
    void tune(double sampleRate, double hz, float resonance, bool highPass) {
      const double quality = .7071067811865475 + resonance * (highPass ? .26 : .47);
      first.tune(sampleRate, hz);
      second.tune(sampleRate, hz, quality);
    }
    Stereo tick(Stereo input, bool highPass, float resonance) {
      const auto firstBands = first.tick(input);
      const auto bands = second.tick(highPass ? firstBands.high : firstBands.low);
      return highPass ? bands.high - bands.band * (.13f * resonance) : bands.low;
    }
  };
  Cascade highPass, lowPass;
  AdaaTanh warmthLeft, warmthRight;
  double sampleRate = 48000;
  float hertzHigh = 24, hertzLow = 18000, resonanceHigh = 0, resonanceLow = 0;
  unsigned control = 0;

  Stereo tick(Stereo input, float knob) {
    const float high = std::max(0.f, knob), low = std::max(0.f, -knob);
    if ((control++ & 15u) == 0) {
      hertzHigh += .18f * (24.f * std::exp(4.9f * high) - hertzHigh);
      hertzLow += .18f * (18000.f * std::exp(-4.7f * low) - hertzLow);
      resonanceHigh += .18f * (high - resonanceHigh);
      resonanceLow += .18f * (low - resonanceLow);
      highPass.tune(sampleRate, hertzHigh, resonanceHigh, true);
      lowPass.tune(sampleRate, hertzLow, resonanceLow, false);
    }
    const auto upper = highPass.tick(input, true, resonanceHigh);
    const auto lower = lowPass.tick(input, false, resonanceLow);
    const float highBlend = smooth(high, 0, .14), lowBlend = smooth(low, 0, .14);
    const auto filtered = input + (upper - input) * highBlend + (lower - input) * lowBlend;
    const Stereo warm{warmthLeft.tick(filtered.left * 1.35f) / 1.35f,
                      warmthRight.tick(filtered.right * 1.35f) / 1.35f};
    return filtered + (warm - filtered) * (.23f * (highBlend + lowBlend));
  }
};

struct Isolator4Band {
  struct Lr4 {
    Svf split, low, high;
    void prepare(double sampleRate, double hz) {
      split.tune(sampleRate, hz); low.tune(sampleRate, hz); high.tune(sampleRate, hz);
    }
    std::array<Stereo, 2> tick(Stereo input) {
      const auto bands = split.tick(input);
      return {low.tick(bands.low).low, high.tick(bands.high).high};
    }
  };
  Lr4 sub, lowMid, presence;
  Svf subThrough240, subThrough2500, lowMidThrough2500;

  void prepare(double sampleRate) {
    *this = {};
    sub.prepare(sampleRate, 90); lowMid.prepare(sampleRate, 240); presence.prepare(sampleRate, 2500);
    subThrough240.tune(sampleRate, 240);
    subThrough2500.tune(sampleRate, 2500);
    lowMidThrough2500.tune(sampleRate, 2500);
  }

  Stereo tick(Stereo input, const std::array<float, 4>& gain) {
    const auto [bottom, aboveSub] = sub.tick(input);
    const auto [low, aboveLow] = lowMid.tick(aboveSub);
    const auto [middle, air] = presence.tick(aboveLow);
    return subThrough2500.allPass(subThrough240.allPass(bottom)) * gain[0] +
        lowMidThrough2500.allPass(low) * gain[1] + middle * gain[2] + air * gain[3];
  }
};

struct Detector {
  float up = 1, down = 1, envelope = 0;
  void prepare(double rate, double attack, double release) {
    up = float(-std::expm1(-1. / (rate * attack)));
    down = float(-std::expm1(-1. / (rate * release)));
    envelope = 0;
  }
  float tick(float input) {
    envelope = clean(envelope + (input > envelope ? up : down) * (input - envelope));
    return envelope;
  }
};

enum class Profile { off, loopCarry, buildup, vocalRide, freezeExit, grooveTrade, velvetBlend, pitchMorph };

inline Profile parseProfile(std::string_view name) {
  if (name == "loopCarry") return Profile::loopCarry;
  if (name == "buildup") return Profile::buildup;
  if (name == "vocalRide") return Profile::vocalRide;
  if (name == "freezeExit") return Profile::freezeExit;
  if (name == "grooveTrade") return Profile::grooveTrade;
  if (name == "velvetBlend") return Profile::velvetBlend;
  if (name == "pitchMorph") return Profile::pitchMorph;
  return Profile::off;
}

struct DeckSample {
  Stereo dry, vocal, kick, phase, voiceGuide;
  bool hasVocal = false, hasKick = false;
};

struct SpectralUnmasker {
  Svf kickKey, outgoingLow;
  std::array<Svf, 2> presenceKey, presenceCut;
  Detector kick, vocal, ride;
  struct Keys { float kick, vocal, ride; };

  void prepare(double rate) {
    *this = {};
    kickKey.tune(rate, 110); outgoingLow.tune(rate, 110);
    for (auto& filter : presenceKey) filter.tune(rate, 2800, 1.15);
    for (auto& filter : presenceCut) filter.tune(rate, 2800, 1.05);
    kick.prepare(rate, .002, .135);
    vocal.prepare(rate, .008, .220);
    ride.prepare(rate, .008, .220);
  }

  Keys tick(DeckSample& outgoing, DeckSample& incoming, float activity, bool riding,
            float unmaskSub, float unmaskVoc) {
    const auto sub = kickKey.tick(incoming.hasKick ? incoming.kick + incoming.dry * .24f : incoming.dry).low;
    const auto incomingVocal = presenceKey[1].tick(incoming.hasVocal ? incoming.vocal : incoming.dry).band;
    const auto outgoingVocal = presenceKey[0].tick(outgoing.hasVocal ? outgoing.vocal : outgoing.dry).band;
    const float kickAmount = smooth(kick.tick(sub.peak()), .012, .20);
    const float vocalAmount = smooth(vocal.tick(incomingVocal.peak()), .004, .075);
    const float rideAmount = smooth(ride.tick(outgoingVocal.peak()), .004, .08);
    outgoing.dry = outgoing.dry - outgoingLow.tick(outgoing.dry).low * (activity * .73f * unmaskSub * kickAmount);
    const auto outBand = presenceCut[0].tick(outgoing.dry).band;
    const auto inBand = presenceCut[1].tick(riding && incoming.hasVocal ? incoming.dry - incoming.vocal : incoming.dry).band;
    if (riding) incoming.dry = incoming.dry - inBand * (activity * .63f * unmaskVoc * rideAmount);
    else outgoing.dry = outgoing.dry - outBand * (activity * .61f * unmaskVoc * vocalAmount);
    return {kickAmount, vocalAmount, rideAmount};
  }

  Stereo protectPhrase(Stereo aVoice, Stereo bBacking, float activity) {
    const auto syllable = presenceKey[0].tick(aVoice).band;
    const float presence = smooth(ride.tick(syllable.peak()), .004, .075);
    const auto band = presenceCut[1].tick(bBacking).band;
    return bBacking - band * (activity * (.24f + .20f * presence));
  }
};

struct Delay {
  std::vector<float> buffer;
  std::size_t head = 0;
  void prepare(std::size_t size) { buffer.assign(size, 0.f); head = 0; }
  void push(float sample) {
    buffer[head] = clean(sample);
    if (++head == buffer.size()) head = 0;
  }
  float read(float delay) const {
    const auto whole = std::size_t(delay);
    const float fraction = delay - float(whole);
    const auto next = head >= whole ? head - whole : head + buffer.size() - whole;
    const auto older = next == 0 ? buffer.size() - 1 : next - 1;
    return buffer[next] + fraction * (buffer[older] - buffer[next]);
  }
};

struct PhaseNudge {
  std::array<Delay, 6> channels;
  float maxSamples = 0;
  void prepare(double sampleRate, float milliseconds) {
    maxSamples = float(sampleRate * .001) * milliseconds;
    if (maxSamples > 0) for (auto& channel : channels) channel.prepare(std::size_t(maxSamples) + 4);
  }
  void tick(float& drumL, float& drumR, std::array<std::vector<float>, 4>& tonal, int frame, float mix) {
    if (!(maxSamples > 0)) return;
    const float samples = maxSamples * mix;
    auto transfer = [samples](Delay& channel, float& value) {
      const float adjusted = samples < 1 ? value + (channel.read(1) - value) * samples : channel.read(samples);
      channel.push(value);
      value = adjusted;
    };
    transfer(channels[0], drumL);
    transfer(channels[1], drumR);
    for (std::size_t index = 0; index < tonal.size(); ++index) transfer(channels[index + 2], tonal[index][frame]);
  }
};

struct ShimmerOctave {
  Delay delay;
  float phase = 0, window = 1920;
  void prepare(double rate) {
    window = float(rate * .040);
    delay.prepare(std::size_t(window) + 16);
    phase = 0;
  }
  float tick(float input) {
    const float second = phase < .5f ? phase + .5f : phase - .5f;
    const float weight = .5f - .5f * std::cos(float(2 * pi) * phase);
    const float result = delay.read(4 + window * (1 - phase)) * weight +
        delay.read(4 + window * (1 - second)) * (1 - weight);
    delay.push(input);
    phase += 1.f / window;
    if (phase >= 1.f) phase -= 1.f;
    return result;
  }
};

struct FdnReverbReturn {
  std::array<Delay, 8> lines;
  std::array<float, 8> length{}, lfoSin{}, lfoCos{}, damped{}, rotationSin{}, rotationCos{}, decay{};
  Svf wetHigh, inputHigh, shimmerBand;
  ShimmerOctave shifter;
  float freezeAmount = 0, smoothing = 0, damping = .3f;

  void prepare(double rate, double rt60 = 2.3) {
    constexpr std::array<double, 8> lengths{.02971,.03711,.04179,.04361,.05317,.06131,.07129,.08311};
    for (std::size_t line = 0; line < lines.size(); ++line) {
      length[line] = float(lengths[line] * rate);
      lines[line].prepare(std::size_t(length[line]) + 24);
      const double phase = line * 1.61803398875;
      lfoSin[line] = float(std::sin(phase)); lfoCos[line] = float(std::cos(phase));
      const double step = 2 * pi * (.13 + .029 * line) / rate;
      rotationSin[line] = float(std::sin(step)); rotationCos[line] = float(std::cos(step));
      decay[line] = float(std::pow(.001, lengths[line] / rt60));
    }
    damped.fill(0); freezeAmount = 0;
    damping = float(-std::expm1(-2 * pi * 5600 / rate));
    smoothing = float(-std::expm1(-1. / (.028 * rate)));
    wetHigh = {}; inputHigh = {}; shimmerBand = {};
    wetHigh.tune(rate, 280); inputHigh.tune(rate, 280); shimmerBand.tune(rate, 3800, .69);
    shifter.prepare(rate);
  }

  Stereo tick(Stereo send, float kick, bool freeze, float shimmer) {
    freezeAmount += smoothing * ((freeze ? 1.f : 0.f) - freezeAmount);
    const auto source = inputHigh.tick(send).high * (1.f - freezeAmount);
    std::array<float, 8> feedback{};
    float sum = 0;
    Stereo wet;
    for (std::size_t line = 0; line < lines.size(); ++line) {
      const float sine = lfoSin[line];
      lfoSin[line] = std::clamp(sine * rotationCos[line] + lfoCos[line] * rotationSin[line], -1.f, 1.f);
      lfoCos[line] = std::clamp(lfoCos[line] * rotationCos[line] - sine * rotationSin[line], -1.f, 1.f);
      const float current = lines[line].read(length[line] + 6.f * sine);
      damped[line] = clean(damped[line] + damping * (current - damped[line]));
      feedback[line] = damped[line] + freezeAmount * (current - damped[line]);
      sum += feedback[line];
      wet.left += current * ((line & 2u) ? -.25f : .25f);
      wet.right += current * ((line & 4u) ? -.25f : .25f);
    }
    const float octave = shifter.tick(shimmerBand.tick(wet).low.left) * std::clamp(shimmer, 0.f, .24f) *
        (.23f - .20f * freezeAmount);
    for (std::size_t line = 0; line < lines.size(); ++line) {
      const float injected = (line & 1u) ? source.right : source.left;
      const float gain = decay[line] + freezeAmount * (.9992f - decay[line]);
      lines[line].push((feedback[line] - .25f * sum) * gain +
                       injected * ((line & 2u) ? -.38f : .38f) + octave * ((line & 4u) ? -.3f : .3f));
    }
    return wetHigh.tick(wet).high * (1.f - .27f * kick);
  }
};

struct TapeEchoReturn {
  Delay left, right;
  Svf high, low;
  AdaaTanh saturateLeft, saturateRight;
  float base = 0, phase = 0, step = 0;
  float feedback = .53f;

  void prepare(double rate, double beat, bool quarter) {
    base = float(rate * beat * (quarter ? 1. : .75));
    left.prepare(std::size_t(base) + 32); right.prepare(std::size_t(base) + 32);
    high = {}; low = {}; saturateLeft = {}; saturateRight = {};
    high.tune(rate, 280); low.tune(rate, 4200);
    phase = 0; step = float(2 * pi * .38 / rate);
  }

  Stereo tick(Stereo vocalSend, float presence) {
    const float wow = 3.5f * std::sin(phase);
    phase += step;
    if (phase > float(2 * pi)) phase -= float(2 * pi);
    const Stereo tap{left.read(base + wow), right.read(base - wow)};
    const auto filtered = low.tick(high.tick(vocalSend + Stereo{tap.right, tap.left} * feedback).high).low;
    left.push(saturateLeft.tick(filtered.left * 1.65f) / 1.65f);
    right.push(saturateRight.tick(filtered.right * 1.65f) / 1.65f);
    return tap * (1.f - .48f * presence);
  }
};

struct HarmonicWash {
  std::array<double, 3> phase{}, step{};
  Svf air;
  double sampleRate = 48000;
  unsigned control = 0;

  void prepare(double rate, double root) {
    *this = {};
    sampleRate = rate;
    constexpr std::array<double, 3> ratios{.9991,1.5,2.0027};
    for (std::size_t voice = 0; voice < phase.size(); ++voice) {
      phase[voice] = 1.11 * voice;
      step[voice] = 2 * pi * root * ratios[voice] / rate;
    }
  }

  Stereo tick(double time, double start, double downbeat, float level) {
    const float swell = smooth(time, start, downbeat - .11);
    const float size = level * swell * swell * (1 - smooth(time, downbeat - .035, downbeat));
    if (size == 0) return {};
    Stereo layer;
    for (std::size_t voice = 0; voice < phase.size(); ++voice) {
      const double angle = phase[voice];
      phase[voice] += step[voice];
      if (phase[voice] > 2 * pi) phase[voice] -= 2 * pi;
      const float sample = float(std::sin(angle) + .22 * std::sin(2 * angle) +
                                .11 * swell * std::sin(3 * angle));
      layer.left += sample * ((voice == 1) ? .18f : .33f);
      layer.right += sample * ((voice == 2) ? .16f : .34f);
    }
    if ((control++ & 15u) == 0) air.tune(sampleRate, 360. * std::exp(2.8 * swell), .84);
    return air.tick(layer).low * size;
  }
};

struct GracefulRelease {
  double vocalStart = -1., vocalDuration = .4;
  double backingStart = 0., backingEnd = 1.;
  double incomingVocalStart = 0., incomingVocalDuration = .7;

  bool enabled() const { return vocalStart >= 0.; }
  double vocalEnd() const { return vocalStart + vocalDuration; }
  double dryEnd() const { return std::max(vocalEnd(), backingEnd); }
  float outVoice(double time) const { return raisedCosine(vocalEnd() - time, 0., vocalDuration); }
  float outBacking(double time) const { return raisedCosine(backingEnd - time, 0., backingEnd - backingStart); }
  float inVoice(double time) const { return raisedCosine(time, incomingVocalStart, incomingVocalStart + incomingVocalDuration); }
};

struct GraceTrace {
  Stereo aVoice, bVoice, aBacking, bBacking, echo, hall, aControl;
};

struct RackConfig {
  Profile profile = Profile::off;
  double beatSec = .5, swapSec = 4., endSec = 8., rootHz = 220.;
  double phaseHoldSec = -1., phaseReleaseSec = 1.;
  std::array<float, 2> pitch{};
  std::array<float, 2> phaseDelayMs{};
  float hallLevel = .26f, echoLevel = .46f, washLevel = .18f;
  float unmaskSub = 1.f, unmaskVoc = 1.f;
  bool isolator4Band = true, quarter = false, deckEvidence = false, phraseEvidence = false;
  GracefulRelease grace;

  float pitchAt(int deck, double time) const {
    const double lock = profile == Profile::vocalRide ? endSec : swapSec;
    return pitch[deck] * (deck == 0 ? smooth(time, std::max(0.,lock - 8 * beatSec), lock - .5 * beatSec) :
        1.f - smooth(time, lock, lock + 8 * beatSec));
  }
};

struct Rack {
  RackConfig config;
  std::array<DjmFilterSweep, 2> djm;
  std::array<Isolator4Band, 2> isolator;
  SpectralUnmasker unmask;
  FdnReverbReturn hall;
  TapeEchoReturn echo;
  HarmonicWash wash;
  Svf midExtractLow, midExtractHigh;
  Detector vocalPresence;
  GraceTrace graceTrace;

  void prepare(double rate) {
    for (auto& filter : djm) { filter = {}; filter.sampleRate = rate; }
    for (auto& filter : isolator) filter.prepare(rate);
    unmask.prepare(rate); hall.prepare(rate, config.grace.enabled() ? 3.2 : 2.3);
    echo.prepare(rate, config.beatSec, config.grace.enabled() ? false : config.quarter);
    echo.feedback = config.grace.enabled() ? .70f : .56f;
    wash.prepare(rate, config.rootHz);
    midExtractLow = {}; midExtractHigh = {};
    midExtractLow.tune(rate, 500., .90);
    midExtractHigh.tune(rate, 4200., .90);
    vocalPresence.prepare(rate, .002, .060);
  }

  Stereo extractMid(Stereo input) {
    return midExtractHigh.tick(midExtractLow.tick(input).high).low;
  }

  Stereo tickGraceful(DeckSample outgoing, DeckSample incoming, double time) {
    const auto& grace = config.grace;
    const float voiceGain = grace.outVoice(time), backingGain = grace.outBacking(time);
    const auto aVoice = outgoing.hasVocal ? outgoing.vocal * voiceGain : Stereo{};
    const auto bVoice = incoming.vocal * grace.inVoice(time);
    auto aBed = djm[0].tick(outgoing.dry - outgoing.vocal, .58f * (1.f - backingGain)) * backingGain;
    const float inKnob = -.38f * (1.f - smooth(time, 0., std::max(.1, grace.backingStart + 2. * config.beatSec)));
    auto bWarm = djm[1].tick(incoming.dry - incoming.vocal, inKnob);
    if (config.isolator4Band) {
      const double beat = config.beatSec, swap = config.swapSec;
      const float sub = smooth(time, swap - .40 * beat, swap + .15 * beat);
      const float punch = smooth(time, swap - .95 * beat, swap + .65 * beat);
      const float outPhase = smooth(time, .06, std::min(beat * 1.7, .8));
      const float inPhase = 1.f - smooth(time, swap + beat, swap + 3. * beat);
      const auto bandsOut = isolator[0].tick(aBed, {1 - .94f * sub, 1 - .78f * punch, 1, 1});
      const auto bandsIn = isolator[1].tick(bWarm, {.045f + .955f * sub, .25f + .75f * punch, 1, 1});
      aBed = aBed + (bandsOut - aBed) * outPhase;
      bWarm = bWarm + (bandsIn - bWarm) * inPhase;
    }
    const float protection = raisedCosine(time, 0., .16) * voiceGain;
    const auto bBed = unmask.protectPhrase(aVoice, bWarm, protection);
    const float syllableSend = raisedCosine(time, grace.vocalStart - 1.38, grace.vocalStart - .72);
    const float bloom = raisedCosine(time, grace.vocalStart - .64, grace.vocalStart + .04);
    const float backingSend = raisedCosine(time, grace.backingStart, grace.backingEnd);
    const auto dub = echo.tick(aVoice * (1.10f * syllableSend), 0.f) * (config.echoLevel * (.22f + .78f * bloom));
    const bool build = config.profile == Profile::buildup;
    const auto pad = build ? wash.tick(time, std::max(0., config.swapSec - 16 * config.beatSec), config.swapSec, config.washLevel) : Stereo{};
    const auto room = hall.tick(aVoice * (1.10f * syllableSend) + aBed * (.44f * backingSend) + pad * 1.40f,
                                0.f, false, build ? .22f : .08f) * config.hallLevel;
    if (config.phraseEvidence) graceTrace = {aVoice, bVoice, aBed, bBed, dub, room, {backingGain, voiceGain}};
    return aVoice + bVoice + aBed + bBed + pad * .85f + dub + room;
  }

  Stereo tick(DeckSample outgoing, DeckSample incoming, double time) {
    if (config.grace.enabled()) return tickGraceful(outgoing, incoming, time);
    const auto profile = config.profile;
    const bool ride = profile == Profile::vocalRide, freeze = profile == Profile::freezeExit;
    const bool build = profile == Profile::buildup, loop = profile == Profile::loopCarry;
    const bool velvet = profile == Profile::velvetBlend;
    const bool groove = !ride && !build && !loop && !freeze && !velvet;
    const double beat = config.beatSec, swap = config.swapSec, end = config.endSec;
    const float activity = smooth(time, .03, std::min(beat, .40)) * (1 - smooth(time, end, end + .16));
    const float sub = smooth(time, swap - .40 * beat, swap + .15 * beat);
    const float punch = smooth(time, swap - .95 * beat, swap + .65 * beat);
    const float inPhase = (1.f - smooth(time, swap + beat, swap + 3 * beat));
    const float outPhase = smooth(time, .06, std::min(beat * 1.7, .8));
    float outKnob = 0, inKnob = 0;
    if (build) {
      outKnob = .88f * smooth(time, std::max(0., swap - 16 * beat), swap - .04 * beat);
      inKnob = -.48f * (1.f - smooth(time, std::max(0., swap - 8 * beat), swap));
    } else if (freeze) {
      outKnob = .86f * smooth(time, -.12, end - .044);
    } else if (loop) {
      outKnob = .56f * smooth(time, std::max(0., swap - 8 * beat), swap - .04 * beat);
      inKnob = -.42f * (1.f - smooth(time, .04, swap));
    } else if (velvet) {
      inKnob = -.30f * (1.f - smooth(time, .02, swap + 1.5 * beat));
      outKnob = .28f * smooth(time, swap, std::min(end, swap + 8 * beat));
    } else if (ride) {
      inKnob = -.44f * (1.f - smooth(time, .04, swap + .5 * beat));
      outKnob = .52f * smooth(time, swap, std::min(end, swap + 6 * beat));
    } else {
      inKnob = -.66f * (1.f - smooth(time, .02, swap + .5 * beat));
      outKnob = .62f * smooth(time, swap, std::min(end, swap + 6 * beat));
    }
    if (build) {
      const float breath = 1.f - .38f * smooth(time, swap - 1.0 * beat, swap - .08 * beat) *
          (1.f - smooth(time, swap - .04 * beat, swap));
      outgoing.dry = outgoing.dry * breath;
    }
    if (outgoing.hasVocal && outKnob > 0.f && !freeze) {
      outgoing.dry = outgoing.vocal + djm[0].tick(outgoing.dry - outgoing.vocal, outKnob * activity);
    } else {
      outgoing.dry = djm[0].tick(outgoing.dry, outKnob * activity);
    }
    incoming.dry = djm[1].tick(incoming.dry, inKnob * activity);
    if (config.isolator4Band) {
      const auto bandsOut = isolator[0].tick(outgoing.dry, {1 - .94f * sub, 1 - .78f * punch, 1, 1});
      const auto bandsIn = isolator[1].tick(incoming.dry, {.045f + .955f * sub, .25f + .75f * punch, 1, 1});
      outgoing.dry = outgoing.dry + (bandsOut - outgoing.dry) * (activity * outPhase);
      incoming.dry = incoming.dry + (bandsIn - incoming.dry) * (activity * inPhase);
    }
    const auto keys = unmask.tick(outgoing, incoming, activity, ride, config.unmaskSub, config.unmaskVoc);
    const double release = (build || loop) ? swap : end;
    const float throwWindow = smooth(time, std::max(0., release - 3.2 * beat), release - .85 * beat) *
        (1 - smooth(time, release - .12 * beat, release + .09 * beat));
    const float haloWindow = smooth(time, std::max(0., release - (ride ? 12 : 8) * beat), release - .8 * beat) *
        (1 - smooth(time, release - .09 * beat, release + .16 * beat));
    const auto midOut = extractMid(outgoing.dry);
    const float vocalEnv = outgoing.hasVocal ? vocalPresence.tick(outgoing.vocal.peak()) : 0.f;
    const bool vocalCarrier = outgoing.hasVocal && vocalEnv > 1.e-3f;
    const Stereo throwSource = vocalCarrier ? outgoing.vocal : midOut;
    Stereo dub;
    if ((ride || build || freeze || loop || groove) && config.echoLevel > 0.f)
      dub = throwSource * (.78f * throwWindow) + Stereo{throwSource.left, throwSource.right * .42f} * (.36f * throwWindow);
    const auto wetEcho = echo.tick(dub, ride ? keys.vocal : .35f * keys.vocal);
    const auto pad = build ? wash.tick(time, std::max(0., swap - 16 * beat), swap, config.washLevel) : Stereo{};
    const auto seed = (vocalCarrier && (ride || freeze)) ? outgoing.vocal :
        (outgoing.hasVocal ? outgoing.dry : midOut * .65f + outgoing.dry * .35f);
    const auto hallSend = seed * (.90f * haloWindow) + incoming.dry * (.08f * haloWindow) + pad * 1.45f;
    const bool frozen = freeze && time >= release - .15 && time < release + .55;
    const float shimmer = build ? .24f : freeze ? .22f : (ride || loop) ? .08f : 0.f;
    const auto wetHall = hall.tick(hallSend, keys.kick, frozen, shimmer);
    return outgoing.dry + incoming.dry + pad * .85f + wetHall * config.hallLevel + wetEcho * config.echoLevel;
  }
};

}  // namespace bitchord::loopmix::vc105
