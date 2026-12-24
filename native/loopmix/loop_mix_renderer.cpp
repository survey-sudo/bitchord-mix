// BitChord: the Automix loop mix's renderer. See loop_mix_renderer.h.
//
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.
#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <cmath>
#include <limits>
#include <new>

#if defined(__unix__) || defined(__APPLE__)
#include <sys/mman.h>
#endif

namespace bitchord::loopmix {

namespace {

/** Filter coefficients are recomputed at most this often; gains ramp per sample. */
constexpr int kControlFrames = 64;
constexpr float kClubHeadroom = .6683439f;
/** The incoming deck's last fade, to its own player: identical audio crossed this fast is heard as one. */
constexpr double kFadeSeconds = 0.025;
constexpr double kLoopSeamSeconds = 0.012;  // PR-5 minimum/default clickless seam
constexpr double kMaxLoopSeamSeconds = 0.032;
/** Hook-and-drop long asymmetric seam ceiling (outgoing deck only, enforced at install). */
constexpr double kHookMaxLoopSeamSeconds = 0.5;
constexpr double kWetHpfQ = 0.7071067811865476;
constexpr double kPi = 3.14159265358979323846;
/** Bounded fallback wet-retirement window when no send/gain geometry exists. Ends at stopAt, so it adds no handoff delay. */
constexpr double kWetRetireFallbackSeconds = 1.0;
constexpr double kClubWetRetireSeconds = .100;
constexpr double kNoRetire = 1e18;

inline int loopSeamSamples(double sampleRate, double seamMs) {
  const double safeMs = std::isfinite(seamMs)
      ? std::clamp(seamMs, kLoopSeamSeconds * 1000.0, kMaxLoopSeamSeconds * 1000.0)
      : kLoopSeamSeconds * 1000.0;
  return std::max(1, int(std::lround(std::max(kLoopSeamSeconds, safeMs * 0.001) * sampleRate)));
}

/** vc110: 5 ms micro-crossfade for Auto-Outro / Auto-Intro tease loops. */
constexpr double kClubMicroSeamSeconds = 0.005;
inline int microLoopSeamSamples(double sampleRate, double seamMs) {
  // Ceiling is enforced once at deck install (prepareVc108); this helper only floors.
  const double safeMs = std::isfinite(seamMs)
      ? std::clamp(seamMs, kClubMicroSeamSeconds * 1000.0, kHookMaxLoopSeamSeconds * 1000.0)
      : kClubMicroSeamSeconds * 1000.0;
  return std::max(1, int(std::lround(safeMs * 0.001 * sampleRate)));
}

/** vc110 wet bus ceiling: -7 dB below the dry deck reference. */
constexpr float kWetBusCeilingLinear = .19952623f;
/** -6 dB incoming beat-1 kick ducking on the wet bus. */
constexpr float kWetKickDuckLinear = .49881277f;

/** Start (mix seconds) for Echo's final positive-to-zero send release. */
double echoWetRetireStart(const Envelope& sendEnv, const Envelope& gainEnv, double stopAt, bool runOn) {
  if (runOn) return kNoRetire;
  if (!(stopAt < 1e15) || !std::isfinite(stopAt)) return kNoRetire;
  if (!sendEnv.empty()) {
    const size_t n = std::min(sendEnv.times.size(), sendEnv.values.size());
    size_t s = n;
    for (size_t i = n; i-- > 0;) if (sendEnv.values[i] > 1e-6f) { s = i; break; }
    if (s == n) return kNoRetire;
    if (s + 1 < n && sendEnv.values[n - 1] < sendEnv.values[s]) {
      bool valid = true;
      for (size_t i = s; i + 1 < n; ++i) {
        if (!std::isfinite(sendEnv.times[i]) || !std::isfinite(sendEnv.times[i + 1]) ||
            !(sendEnv.times[i + 1] > sendEnv.times[i])) { valid = false; break; }
      }
      size_t p = s;
      while (p + 1 < n && sendEnv.values[p + 1] == sendEnv.values[s]) ++p;
      if (valid && std::isfinite(sendEnv.times[p]) && sendEnv.times[p] < stopAt) return sendEnv.times[p];
    }
  }
  if (!gainEnv.empty()) {
    const size_t n = std::min(gainEnv.times.size(), gainEnv.values.size());
    for (size_t i = 0; i < n; ++i) {
      if (gainEnv.values[i] > 1e-6f) continue;
      bool sustained = true;
      for (size_t j = i; j < n; ++j) if (gainEnv.values[j] > 1e-6f) { sustained = false; break; }
      if (sustained && std::isfinite(gainEnv.times[i]) && gainEnv.times[i] < stopAt) return std::max(gainEnv.times[i], stopAt - kWetRetireFallbackSeconds);
    }
  }
  const double start = stopAt - kWetRetireFallbackSeconds;
  return start < 0.0 ? 0.0 : start;
}

/**
 * Start (mix seconds) of the smooth reverb-output retirement. This is the
 * baseline 60b9734 scan and intentionally remains independent of Echo.
 * Signal: outReverb(t) = rev(t) * w(t) * cancel(t), with
 *   w(t) = 1                          t <= start
 *        = 0.5*(1+cos(pi*(t-start)/(stopAt-start)))  start < t < stopAt
 *        = 0                          t >= stopAt
 * so w is continuous with zero slope at both ends: no sudden onset at
 * `start`, and wet reaches exactly 0 at stopAt regardless of comb
 * ringing. The window is the reverb send-envelope release geometry,
 * used only when an actual positive-to-lower/zero final release exists:
 * `start` is then the last peak of the final non-increasing suffix (the
 * release point, e.g. releaseAt for the production
 * [open,releaseAt,outStop]->[0,0.65,0] send), not the dry-gain zero time
 * — the wash therefore rings through [releaseAt, stopAt] instead of
 * being muted with the dry at releaseAt. A constant or increasing
 * positive suffix has no such release, so it falls through below instead
 * of fading from the first send point (e.g. a constant {0,0.65} send with
 * stopAt=10 must not fade over [0,10]). Empty/non-releasing sends fall
 * back to the dry gain's first sustained zero, then to a bounded 1 s
 * window ending at stopAt; this fallback retires only reverb.
 * runOn (incoming) decks and decks with no finite stopAt get kNoRetire
 * (w==1): no premature fading.
 * Stack-only scan of a handful of envelope points; no allocation/lock.
 */
double wetRetireStart(const Envelope& sendEnv, const Envelope& gainEnv, double stopAt, bool runOn) {
  if (runOn) return kNoRetire;
  if (!(stopAt < 1e15) || !std::isfinite(stopAt)) return kNoRetire;
  if (!sendEnv.empty()) {
    const size_t n = std::min(sendEnv.times.size(), sendEnv.values.size());
    if (n > 0) {
      size_t s = n - 1;
      while (s > 0 && sendEnv.values[s - 1] >= sendEnv.values[s]) --s;
      if (sendEnv.values[s] > 1e-6f) {
        // Send-derived start only on an actual positive-to-lower final
        // release with valid (finite, strictly increasing) suffix times.
        // Constant/increasing positive suffixes (no strict fall) fall
        // through to gain/bounded fallback below.
        bool hasRelease = (s + 1 < n && sendEnv.values[n - 1] < sendEnv.values[s]);
        if (hasRelease) {
          for (size_t i = s; i + 1 < n; ++i) {
            const double ta = sendEnv.times[i], tb = sendEnv.times[i + 1];
            if (!std::isfinite(ta) || !std::isfinite(tb) || !(tb > ta)) {
              hasRelease = false;
              break;
            }
          }
        }
        if (hasRelease) {
          size_t p = s;
          while (p + 1 < n && sendEnv.values[p + 1] == sendEnv.values[s]) ++p;
          const double start = sendEnv.times[p];
          if (std::isfinite(start) && start < stopAt) return start;
        }
      } else {
        return kNoRetire;  // send never meaningful: no stored wet to retire
      }
    }
  }
  if (!gainEnv.empty()) {
    const size_t n = std::min(gainEnv.times.size(), gainEnv.values.size());
    for (size_t i = 0; i < n; ++i) {
      if (gainEnv.values[i] > 1e-6f) continue;
      bool sustained = true;
      for (size_t j = i; j < n; ++j) {
        if (gainEnv.values[j] > 1e-6f) { sustained = false; break; }
      }
      if (!sustained) continue;
      const double gz = gainEnv.times[i];
      if (std::isfinite(gz) && gz < stopAt) return gz;
      break;
    }
  }
  const double start = stopAt - kWetRetireFallbackSeconds;
  return start < 0.0 ? 0.0 : start;
}

inline float wetRetireMul(double t, double fadeStart, double stopAt) {
  if (fadeStart >= 1e17) return 1.f;
  if (t >= stopAt) return 0.f;
  if (t <= fadeStart) return 1.f;
  const double denom = stopAt - fadeStart;
  if (!(denom > 0.0)) return 0.f;
  const double u = std::clamp((t - fadeStart) / denom, 0.0, 1.0);
  return float(std::clamp(0.5 * (1.0 + std::cos(kPi * u)), 0.0, 1.0));
}

float graceVocalGain(const Deck& deck, double time, double fadeStart, double rate) {
  const double start = (deck.heldStartup ? deck.activeStartFrame : deck.knotTimes.front()) / rate;
  const float lift = vc105::smooth(time, start, start + .020);
  const float backing = time >= deck.stopAt ? 0.f : deck.gain.empty() ? 1.f : deck.gain.at(time);
  return (backing + lift * (1.f - backing)) * (1.f - vc105::smooth(time, fadeStart, fadeStart + .450));
}

}  // namespace

float Envelope::at(double time) const {
  if (times.empty()) return 0;
  if (time <= times.front()) return values.front();
  if (time >= times.back()) return values.back();
  // Envelopes are a handful of points; a linear scan beats a search's branches.
  size_t i = 1;
  while (i < times.size() && times[i] < time) ++i;
  const double t0 = times[i - 1], t1 = times[i];
  const double f = t1 > t0 ? (time - t0) / (t1 - t0) : 1.0;
  const double v0 = values[i - 1], v1 = values[i];
  if (exponential && v0 > 0 && v1 > 0) return float(v0 * std::pow(v1 / v0, f));
  return float(v0 + (v1 - v0) * f);
}

float Envelope::clubGainAt(double time) const {
  if (times.size() != 2 || times[1] - times[0] >= .020) return std::clamp(at(time), 0.f, 4.f);
  const float from = std::clamp(values[0], 0.f, 4.f);
  const float to = std::clamp(values[1], 0.f, 4.f);
  if (time <= times[0]) return from;
  if (time >= times[0] + .020) return to;
  const float angle = float((time - times[0]) / .020 * (kPi / 2));
  const float in = std::sin(angle), out = std::cos(angle);
  return std::sqrt(from * from * out * out + to * to * in * in);
}

void Biquad::lowShelf(double sampleRate, double frequency, double gainDb) {
  // RBJ cookbook, shelf slope 1: the Web Audio lowshelf the web player's EQ uses.
  const double a = std::pow(10.0, gainDb / 40.0);
  const double w0 = 2 * kPi * frequency / sampleRate;
  const double cosw = std::cos(w0), sinw = std::sin(w0);
  const double alpha = sinw / 2 * std::sqrt(2.0);
  const double sq = 2 * std::sqrt(a) * alpha;
  const double a0 = (a + 1) + (a - 1) * cosw + sq;
  b0 = float(a * ((a + 1) - (a - 1) * cosw + sq) / a0);
  b1 = float(2 * a * ((a - 1) - (a + 1) * cosw) / a0);
  b2 = float(a * ((a + 1) - (a - 1) * cosw - sq) / a0);
  a1 = float(-2 * ((a - 1) + (a + 1) * cosw) / a0);
  a2 = float(((a + 1) + (a - 1) * cosw - sq) / a0);
}

void Biquad::highPass(double sampleRate, double frequency, double q) {
  const double w0 = 2 * kPi * frequency / sampleRate;
  const double cosw = std::cos(w0), sinw = std::sin(w0);
  const double alpha = sinw / (2 * q);
  const double a0 = 1 + alpha;
  b0 = float((1 + cosw) / 2 / a0);
  b1 = float(-(1 + cosw) / a0);
  b2 = b0;
  a1 = float(-2 * cosw / a0);
  a2 = float((1 - alpha) / a0);
}

void TptLowpass::set(double sampleRate, double frequency, double q) {
  if (!(sampleRate > 0) || !(frequency > 20) || frequency >= sampleRate * 0.45) {
    bypass();
    return;
  }
  const double safeQ = std::clamp(q, 0.5, double(v2::kMaxResonanceQ));
  const double T = 1.0 / sampleRate;
  const double wa = (2.0 / T) * std::tan(kPi * frequency * T);
  g = float(wa * T / 2.0);
  const float k = float(1.0 / safeQ);
  a1 = 1.f / (1.f + g * (g + k));
  a2 = g * a1;
  a3 = g * a2;
}

void TptHighpass::set(double sampleRate, double frequency, double q) {
  if (!(sampleRate > 0) || !(frequency > 20) || frequency >= sampleRate * 0.45) {
    bypass();
    return;
  }
  const double safeQ = std::clamp(q, 0.5, double(v2::kMaxResonanceQ));
  const double T = 1.0 / sampleRate;
  const double wa = (2.0 / T) * std::tan(kPi * frequency * T);
  g = float(wa * T / 2.0);
  k = float(1.0 / safeQ);
  a1 = 1.f / (1.f + g * (g + k));
  a2 = g * a1;
  a3 = g * a2;
}

void ReverbWash::setup(double sampleRate, float roomSize, float dampingIn, float wetIn) {
  enabled = false;
  combL0.clear(); combL1.clear(); combL2.clear(); combL3.clear();
  combR0.clear(); combR1.clear(); combR2.clear(); combR3.clear();
  apL0.clear(); apL1.clear(); apR0.clear(); apR1.clear();
  wetHpf.reset();
  if (!(sampleRate > 0) || !(wetIn > 0.f)) return;
  if (!(roomSize >= 0.5f && roomSize <= 6.f)) return;
  const float sz = roomSize / 2.2f;
  auto szFor = [&](float base) { return std::clamp(int(std::lround(base * sz * sampleRate)), 64, int(sampleRate * 1.2)); };
  combL0.assign(szFor(0.0297f), 0.f); combL1.assign(szFor(0.0371f), 0.f);
  combL2.assign(szFor(0.0411f), 0.f); combL3.assign(szFor(0.0439f), 0.f);
  combR0.assign(szFor(0.0302f), 0.f); combR1.assign(szFor(0.0376f), 0.f);
  combR2.assign(szFor(0.0416f), 0.f); combR3.assign(szFor(0.0444f), 0.f);
  apL0.assign(szFor(0.0044f), 0.f); apL1.assign(szFor(0.0016f), 0.f);
  apR0.assign(szFor(0.0049f), 0.f); apR1.assign(szFor(0.0019f), 0.f);
  for (int& i : combIdxL) i = 0;
  for (int& i : combIdxR) i = 0;
  for (int& i : apIdxL) i = 0;
  for (int& i : apIdxR) i = 0;
  damping = dampingIn;
  wet = wetIn;
  wetHpf.highPass(sampleRate, 250.0, kWetHpfQ);
  wetHpf.reset();
  enabled = true;
}

void ReverbWash::apply(float inL, float inR, float send, float& wetL, float& wetR, double sampleRate) {
  wetL = 0; wetR = 0;
  // Send gates only the comb *input* (clamped g below), not the output:
  // at send==0 the combs keep ticking on zero input so the stored tail
  // rings and is retired smoothly by renderDeck's wet multiplier at
  // stopAt, rather than being hard-zeroed on the send==0 sample.
  if (!enabled || combL0.empty() || !(sampleRate > 0)) {
    return;
  }
  const float g = std::clamp(send, 0.f, 1.f);
  // PR-5: 2nd-order Butterworth 250 Hz HPF on the wet send input.
  const float hpInL = wetHpf.tick(0, inL);
  const float hpInR = wetHpf.tick(1, inR);
  // Comb filters with damping (low-pass in feedback). Per-buffer cursors
  // (pre-allocated, zero allocations, zero wrap clicks).
  auto combTick = [](std::vector<float>& buf, int& idx, float x, float damp) -> float {
    const int size = static_cast<int>(buf.size());
    const int pp = idx;
    const float y = buf[pp];
    const int nxt = (pp + 1 >= size) ? 0 : (pp + 1);
    float lp = buf[nxt];
    lp = damp * lp + (1.f - damp) * y;
    buf[nxt] = lp;
    // Feedback gain 0.84 (Freeverb-class) with tanh soft clip.
    buf[pp] = x + std::tanh(lp * 0.84f);
    idx = nxt;
    return y;
  };
  const float cL = (combTick(combL0, combIdxL[0], hpInL * g, damping) +
              combTick(combL1, combIdxL[1], hpInL * g, damping) +
              combTick(combL2, combIdxL[2], hpInL * g, damping) +
              combTick(combL3, combIdxL[3], hpInL * g, damping)) * 0.25f;
  const float cR = (combTick(combR0, combIdxR[0], hpInR * g, damping) +
              combTick(combR1, combIdxR[1], hpInR * g, damping) +
              combTick(combR2, combIdxR[2], hpInR * g, damping) +
              combTick(combR3, combIdxR[3], hpInR * g, damping)) * 0.25f;
  // Allpass cascade (0.5 feedback).
  auto apTick = [](std::vector<float>& buf, int& idx, float x) -> float {
    const int size = static_cast<int>(buf.size());
    const int pp = idx;
    const float y = buf[pp];
    buf[pp] = x - y * 0.5f;
    idx = (pp + 1 >= size) ? 0 : (pp + 1);
    return y * 0.5f + x;
  };
  const float aL = apTick(apL1, apIdxL[1], apTick(apL0, apIdxL[0], cL));
  const float aR = apTick(apR1, apIdxR[1], apTick(apR0, apIdxR[0], cR));
  wetL = aL * wet;
  wetR = aR * wet;
  // Denormal guard (flush tiny to zero).
  if (std::abs(wetL) < 1e-20f) wetL = 0;
  if (std::abs(wetR) < 1e-20f) wetR = 0;
}

void PingPong::setup(double sampleRate, double delaySeconds, float feedbackGain, float wetGain) {
  setupEx(sampleRate, delaySeconds, feedbackGain, wetGain, 250.f, 6000.f, true);
}

void PingPong::setupEx(double sampleRate, double delaySeconds, float feedbackGain, float wetGain,
                       float hpfHz, float lpfHz, bool pingPongIn) {
  enabled = false;
  left.clear();
  right.clear();
  pos = 0;
  lpL = lpR = 0;
  wetHpf.reset();
  if (!(sampleRate > 0) || !(delaySeconds > 0.01) || wetGain <= 0.f) return;
  delay = std::clamp(int(std::lround(delaySeconds * sampleRate)), 1, int(sampleRate * 2.0));
  left.assign(delay, 0.f);
  right.assign(delay, 0.f);
  feedback = std::isfinite(feedbackGain) ? std::clamp(feedbackGain, 0.f, 0.85f) : 0.f;
  wet = std::isfinite(wetGain) ? std::clamp(wetGain, 0.f, 2.f) : 0.f;
  wetHpfHz = std::clamp(std::isfinite(hpfHz) ? hpfHz : 250.f, 250.f, 4000.f);
  wetLpfHz = std::clamp(std::isfinite(lpfHz) ? lpfHz : 6000.f, 500.f, float(sampleRate * 0.45));
  pingPong = pingPongIn;
  wetHpf.highPass(sampleRate, wetHpfHz, kWetHpfQ);
  wetHpf.reset();
  lpA = float(1.0 - std::exp(-2.0 * kPi * double(wetLpfHz) / sampleRate));
  enabled = true;
}

void PingPong::tap(float inL, float inR, float send, float& wetL, float& wetR, double sampleRate) {
  wetL = 0;
  wetR = 0;
  if (!enabled || delay <= 0 || !(sampleRate > 0)) return;
  const float delayedL = left[pos];
  const float delayedR = right[pos];
  // The wet send is high-passed before entering the delay. Keep the existing
  // LPF damping in the feedback loop so echoes still darken naturally.
  const float aLp = lpA > 0.f ? lpA : float(1.0 - std::exp(-2.0 * kPi * double(wetLpfHz) / sampleRate));
  const float gated = std::clamp(send, 0.f, 1.f);
  const float hpInL = wetHpf.tick(0, inL * gated);
  const float hpInR = wetHpf.tick(1, inR * gated);
  lpL = v2::flushTiny(lpL + aLp * (delayedL - lpL));
  lpR = v2::flushTiny(lpR + aLp * (delayedR - lpR));
  if (pingPong) {
    left[pos] = hpInL + std::tanh(lpR * feedback);
    right[pos] = hpInR + std::tanh(lpL * feedback);
  } else {
    left[pos] = hpInL + std::tanh(lpL * feedback);
    right[pos] = hpInR + std::tanh(lpR * feedback);
  }
  pos++;
  if (pos >= delay) pos = 0;
  wetL = v2::flushTiny(lpL * wet);
  wetR = v2::flushTiny(lpR * wet);
}

void Flanger::setup(double sampleRate, double lfoHzIn, double depthSecondsIn,
                    float feedbackGain, float wetGain) {
  setupEx(sampleRate, lfoHzIn, depthSecondsIn, feedbackGain, wetGain, 90.f, true);
}

void Flanger::setupEx(double sampleRate, double lfoHzIn, double depthSecondsIn, float feedbackGain,
                      float wetGain, float stereoOffsetDegIn, bool throughZeroIn) {
  enabled = false;
  extended = false;
  left.clear();
  right.clear();
  pos = 0;
  dampL = dampR = 0.f;
  phase = 0.0;
  smoothInit = false;
  wetHpf.reset();
  if (!(sampleRate > 0) || !(lfoHzIn > 0) || !(depthSecondsIn >= 0.0002) || !(wetGain > 0.f)) return;
  centerDelaySec = 0.0025;
  depthSeconds = float(std::clamp(depthSecondsIn, 0.0002, 0.0045));
  const int need = int(std::ceil((centerDelaySec + 0.5 * double(depthSeconds) + 0.002) * sampleRate)) + 4;
  const int size = std::max(need, std::clamp(int(std::lround(sampleRate * 0.012)), 16, int(sampleRate * 0.05)));
  left.assign(size, 0.f);
  right.assign(size, 0.f);
  wetHpf.highPass(sampleRate, 250.0, kWetHpfQ);
  wetHpf.reset();
  feedback = std::isfinite(feedbackGain) ? std::clamp(feedbackGain, -0.35f, 0.35f) : 0.f;
  wet = std::isfinite(wetGain) ? std::clamp(wetGain, 0.f, 0.38f) : 0.f;
  lfoHz = lfoHzIn;
  stereoOffsetDeg = std::isfinite(stereoOffsetDegIn) ? stereoOffsetDegIn : 90.f;
  throughZero = throughZeroIn;
  dampA = float(1.0 - std::exp(-2.0 * kPi * 10000.0 / sampleRate));
  enabled = true;
}

void Flanger::setupLane(double sampleRate) {
  enabled = false;
  extended = true;
  left.assign(kFlangerLaneBufferSamples, 0.f);
  right.assign(kFlangerLaneBufferSamples, 0.f);
  pos = 0;
  dampL = dampR = 0.f;
  wetHpf.reset();
  phase = 0.0;
  smoothedPeriod = 4.0;
  smoothedWet = smoothedFeedback = 0.f;
  smoothInit = false;
  centerDelaySec = 0.00365;
  depthSeconds = 0.0057f;
  stereoOffsetDeg = 45.f;
  throughZero = false;
  if (!(sampleRate > 0)) return;
  wetHpf.highPass(sampleRate, 250.0, kWetHpfQ);
  wetHpf.reset();
  dampA = float(1.0 - std::exp(-2.0 * kPi * 10000.0 / sampleRate));
  enabled = true;
}

void Flanger::apply(float inL, float inR, float& wetL, float& wetR, double frameTimeSec, double sampleRate) {
  applyEnv(inL, inR, 1.f, wetL, wetR, frameTimeSec, sampleRate);
}

void Flanger::applyLane(float inL, float inR, float wetLane, float feedbackLane, double periodSec,
                        float& wetL, float& wetR, double sampleRate) {
  wetL = 0.f;
  wetR = 0.f;
  if (!enabled || !extended || left.empty() || !(sampleRate > 0)) return;
  const int size = int(left.size());
  const float wetTarget = std::isfinite(wetLane) ? std::clamp(wetLane, 0.f, kFlangerMaxWet) : 0.f;
  const float cap = std::isfinite(feedbackCap)
      ? std::clamp(feedbackCap, 0.f, kFlangerMaxFeedback) : kFlangerMaxFeedback;
  const float feedbackTarget = std::isfinite(feedbackLane)
      ? std::clamp(feedbackLane, -cap, cap) : 0.f;
  const double periodTarget = std::isfinite(periodSec)
      ? std::clamp(periodSec, kFlangerMinPeriodSec, kFlangerMaxPeriodSec) : 4.0;
  const float smoothA = float(1.0 - std::exp(-1.0 / (0.004 * sampleRate)));
  if (!smoothInit) {
    smoothedWet = wetTarget;
    smoothedFeedback = feedbackTarget;
    smoothedPeriod = periodTarget;
    smoothInit = true;
  } else {
    smoothedWet = v2::flushTiny(smoothedWet + smoothA * (wetTarget - smoothedWet));
    smoothedFeedback = v2::flushTiny(smoothedFeedback + smoothA * (feedbackTarget - smoothedFeedback));
    smoothedPeriod = v2::flushTiny(smoothedPeriod + smoothA * (periodTarget - smoothedPeriod));
  }
  const double phaseL = phase;
  const double phaseR = phaseL + double(stereoOffsetDeg) * (kPi / 180.0);
  const double halfSweep = 0.5 * double(depthSeconds);
  auto readTap = [&](const std::vector<float>& buf, double delaySmp) -> float {
    double fpos = std::fmod(double(pos) - std::clamp(delaySmp, 1.0, double(size - 2)), double(size));
    if (fpos < 0.0) fpos += double(size);
    const int i0 = int(fpos);
    const int i1 = (i0 + 1) % size;
    const float frac = float(fpos - double(i0));
    return buf[i0] * (1.f - frac) + buf[i1] * frac;
  };
  const float rawL = readTap(left, (centerDelaySec + halfSweep * std::sin(phaseL)) * sampleRate);
  const float rawR = readTap(right, (centerDelaySec + halfSweep * std::sin(phaseR)) * sampleRate);
  const float a = dampA > 0.f ? dampA : float(1.0 - std::exp(-2.0 * kPi * 10000.0 / sampleRate));
  dampL = v2::flushTiny(dampL + a * (rawL - dampL));
  dampR = v2::flushTiny(dampR + a * (rawR - dampR));
  const float fbL = std::tanh(v2::flushTiny(dampL * smoothedFeedback));
  const float fbR = std::tanh(v2::flushTiny(dampR * smoothedFeedback));
  const float hpInL = wetHpf.tick(0, inL);
  const float hpInR = wetHpf.tick(1, inR);
  left[pos] = v2::flushTiny(hpInL + fbL);
  right[pos] = v2::flushTiny(hpInR + fbR);
  pos++;
  if (pos >= size) pos = 0;
  // Advance phase from the smoothed period so a 4-bar -> 2-bar change never jumps the LFO.
  phase += 2.0 * kPi / (smoothedPeriod * sampleRate);
  if (phase >= 2.0 * kPi) phase -= 2.0 * kPi;
  wetL = v2::flushTiny(rawL * smoothedWet);
  wetR = v2::flushTiny(rawR * smoothedWet);
}

void Flanger::applyEnv(float inL, float inR, float wetMul, float& wetL, float& wetR, double frameTimeSec, double sampleRate) {
  wetL = 0;
  wetR = 0;
  if (!enabled || left.empty() || !(sampleRate > 0)) return;
  const int size = int(left.size());
  const double phaseL = 2.0 * kPi * lfoHz * frameTimeSec;
  const double phaseR = phaseL + double(stereoOffsetDeg) * (kPi / 180.0);
  auto readTap = [&](const std::vector<float>& buf, double delaySmp) -> float {
    double fpos = std::fmod(double(pos) - std::clamp(delaySmp, 1.0, double(size - 2)), double(size));
    if (fpos < 0.0) fpos += double(size);
    const int i0 = int(fpos);
    const int i1 = (i0 + 1) % size;
    const float frac = float(fpos - double(i0));
    return buf[i0] * (1.f - frac) + buf[i1] * frac;
  };
  const double centerSmp = centerDelaySec * sampleRate;
  const double sweptSmpL = (centerDelaySec + double(depthSeconds) * 0.5 * std::sin(phaseL)) * sampleRate;
  const double sweptSmpR = (centerDelaySec + double(depthSeconds) * 0.5 * std::sin(phaseR)) * sampleRate;
  const float rawL = readTap(left, sweptSmpL);
  const float rawR = readTap(right, sweptSmpR);
  const float refL = throughZero ? readTap(left, centerSmp) : 0.f;
  const float refR = throughZero ? readTap(right, centerSmp) : 0.f;
  const float a = dampA > 0.f ? dampA : float(1.0 - std::exp(-2.0 * kPi * 10000.0 / sampleRate));
  dampL = v2::flushTiny(dampL + a * (rawL - dampL));
  dampR = v2::flushTiny(dampR + a * (rawR - dampR));
  const float feedbackGain = std::clamp(feedback, -0.35f, 0.35f);
  const float fbL = std::clamp(v2::flushTiny(dampL * feedbackGain), -0.35f, 0.35f);
  const float fbR = std::clamp(v2::flushTiny(dampR * feedbackGain), -0.35f, 0.35f);
  const float hpInL = wetHpf.tick(0, inL);
  const float hpInR = wetHpf.tick(1, inR);
  left[pos] = hpInL + fbL;
  right[pos] = hpInR + fbR;
  pos++;
  if (pos >= size) pos = 0;
  const float mul = std::clamp(wetMul, 0.f, 1.f) * std::clamp(wet, 0.f, 0.38f);
  if (throughZero) {
    // Crossing refTap == sweptTap nulls cleanly through zero (jet notch sweep),
    // mixed against dry via (l + flangeL) == (1 - mul)*l + mul*tzL.
    const float tzL = 0.7071f * (refL - rawL);
    const float tzR = 0.7071f * (refR - rawR);
    wetL = v2::flushTiny(mul * (tzL - hpInL));
    wetR = v2::flushTiny(mul * (tzR - hpInR));
  } else {
    wetL = v2::flushTiny(rawL * mul);
    wetR = v2::flushTiny(rawR * mul);
  }
}

// Part A §5.2 tightening loop-roll schedule (in beats):
//   1 bar -> 1/2 -> 1/4 -> 1/8 -> 1/16  (4.0 -> 2.0 -> 1.0 -> 0.5 -> 0.25 beats)
// over the final 2 bars before beat 1 swap/stop, anchored at loopStart.
static double rollLoopBeatsNative(double beatsIntoRoll, double totalRollBeats, const std::vector<double>& schedule) {
  if (!(totalRollBeats > 0)) return 4.0;
  const double b = std::clamp(beatsIntoRoll, 0.0, totalRollBeats);
  const double rem = std::max(0.0, totalRollBeats - b);
  if (!schedule.empty()) {
    double thresh = 0.0;
    for (size_t i = schedule.size(); i-- > 0;) {
      const double stepBeats = std::clamp(schedule[i], 0.0625, 32.0);
      thresh += (i == schedule.size() - 1) ? 2.0 * stepBeats : stepBeats;
      if (rem <= thresh + 1e-9 || i == 0) return stepBeats;
    }
  }
  if (rem <= 0.5 + 1e-9) return 0.25;
  if (rem <= 1.0 + 1e-9) return 0.5;
  if (rem <= 2.0 + 1e-9) return 1.0;
  if (rem <= 4.0 + 1e-9) return 2.0;
  return 4.0;
}

int64_t Deck::sampleAtEffective(int64_t unwrapped) const {
  int64_t effEnd = effectiveLoopEnd;
  if (effEnd <= loopStart) effEnd = loopEnd;
  if (effEnd <= loopStart) {
    return (unwrapped >= 0 && unwrapped < int64_t(frames())) ? unwrapped : -1;
  }
  int64_t index = unwrapped;
  const int64_t length = effEnd - loopStart;
  if (length > 0 && unwrapped >= effEnd) {
    if (unwrapped < int64_t(releaseAt)) {
      index = loopStart + (unwrapped - loopStart) % length;
    } else {
      index = effEnd + (unwrapped - int64_t(releaseAt));
    }
  }
  return (index >= 0 && index < int64_t(frames())) ? index : -1;
}

int64_t Deck::loopEndAt(double mixSec) const {
  if (!clubRoll) return loopRoll && effectiveLoopEnd > loopStart ? effectiveLoopEnd : loopEnd;
  if (mixSec < rollStartMixSec || mixSec >= rollReleaseMixSec) return loopEnd;
  const double beats = (mixSec - rollStartMixSec) / rollBeatSec;
  const double remaining = rollTotalBeats - beats;
  const double window = rollScheduleBeats.empty() ?
      (remaining <= 1 ? .5 : remaining <= 2 ? 1 : remaining <= 4 ? 2 : 4) :
      rollScheduleBeats[std::min(rollScheduleBeats.size() - 1, size_t(std::max(0.,
          beats * rollScheduleBeats.size() / std::max(1e-6, rollTotalBeats))))];
  return std::clamp(clubRollSource + int64_t(std::llround(clubRollBeatSamples * window)),
      clubRollSource + 1, clubRollLimit);
}

vc108::Stereo Deck::stemAt(int kind, int64_t position) const {
  if (!v2.stemsOn || !v2.stemHas[kind] || position < 0 || position >= int64_t(frames())) return {};
  return {v2.stemQL[kind][position] * v2.stemScale[kind], v2.stemQR[kind][position] * v2.stemScale[kind]};
}

vc108::Stereo Deck::stemGuide(int kind, int64_t position, int seam, double mixSec) const {
  if (!v2.stemsOn || !v2.stemHas[kind]) return {};
  if ((kind == 0 && splitTimeline) || (!loopRoll && loopEnd <= loopStart)) return stemAt(kind, position);
  int64_t head, tail;
  float in, out;
  const bool valid = loopRoll ? tapsEffective(position, seam, mixSec, head, tail, in, out) :
      tapsPlain(position, seam, head, tail, in, out);
  if (!valid) return {};
  auto tailStem = stemAt(kind, tail);
  if (!loopRoll && tail >= 0 && !schedEnds.empty() && clubMicroSeam && microSeamMs > 32.0) {
    // Same single-owner seam as read()/readStems: duck this stem's share of the tail's
    // prepared low band so gain steering does not see doubled lows at repeat seams.
    auto ducked = [&](float stemCh, int ch) {
      const float dry = sample(tail, ch);
      const float share = std::abs(dry) > 1e-9f
          ? std::clamp(std::abs(stemCh) / std::abs(dry), 0.f, 1.f) : 0.f;
      return stemCh - seamLowAt(tail, ch, 0.f) * in * share;
    };
    tailStem.left = ducked(tailStem.left, 0);
    tailStem.right = ducked(tailStem.right, 1);
  }
  return stemAt(kind, head) * in + tailStem * out;
}

void Deck::prepareLoopSchedule(double sampleRate) {
  schedStarts.clear();
  schedEntryFrames = std::max<int64_t>(1, int64_t(0.004 * sampleRate));
  if (schedEnds.empty() || schedSeams.size() != schedEnds.size() || loopEnd <= loopStart) {
    schedEnds.clear();
    schedSeams.clear();
    return;
  }
  const int64_t loopLen = loopEnd - loopStart;
  int64_t at = loopStart;
  for (size_t k = 0; k < schedEnds.size(); ++k) {
    if (schedEnds[k] <= 0 || schedEnds[k] > loopLen || schedSeams[k] < 0) {
      schedEnds.clear();
      schedSeams.clear();
      schedStarts.clear();
      return;
    }
    schedStarts.push_back(at);
    at += schedEnds[k];
  }
  if (!schedSeams.empty() && schedSeams[0] != 0) schedSeams[0] = 0;
}

bool Deck::scheduledSegment(int64_t unwrapped, int64_t& seg, int64_t& pos) const {
  if (schedStarts.empty() || unwrapped < schedStarts.front()) return false;
  const int64_t k = int64_t(std::upper_bound(schedStarts.begin(), schedStarts.end(), unwrapped) -
      schedStarts.begin()) - 1;
  seg = k;
  pos = unwrapped - schedStarts[size_t(k)];
  return true;
}

namespace {
// True low band: zero-phase Blackman windowed-sinc FIR, design cutoff 190 Hz
// (|H| ~ -3 dB at 150 Hz, <= -40 dB above ~1 kHz; no periodic passbands).
std::vector<double> seamLowFir(double sampleRate, int& half) {
  const double fc = 190.0;
  int taps = int(sampleRate * 0.0107) | 1;
  taps = std::clamp(taps, 129, 1025);
  half = taps / 2;
  const double pi = 3.14159265358979323846;
  std::vector<double> h(taps);
  double sum = 0.0;
  for (int i = 0; i < taps; ++i) {
    const double x = double(i - half);
    const double sinc = x == 0.0 ? 2.0 * fc / sampleRate
        : std::sin(2.0 * pi * fc * x / sampleRate) / (pi * x);
    const double win = 0.42 - 0.5 * std::cos(2.0 * pi * i / (taps - 1)) + 0.08 * std::cos(4.0 * pi * i / (taps - 1));
    h[i] = sinc * win;
    sum += h[i];
  }
  if (sum == 0.0) return {};
  for (double& v : h) v /= sum;
  return h;
}
}  // namespace

void Deck::prepareSeamLowBand(double sampleRate) {
  seamLow.clear();
  seamLowStart = loopEnd;
  if (!clubMicroSeam || microSeamMs <= 32.0 || loopEnd <= loopStart || sampleRate <= 0 || frames() == 0) return;
  const int64_t loopLen = loopEnd - loopStart;
  const int64_t lastFrame = int64_t(frames()) - 1;
  int half = 0;
  const std::vector<double> h = seamLowFir(sampleRate, half);
  if (h.empty()) return;
  const int taps = int(h.size());
  auto fillWindow = [&](int64_t start, int64_t count) {
    for (int64_t pos = 0; pos < count; ++pos) {
      const int64_t idx = start + pos;
      for (int ch = 0; ch < 2; ++ch) {
        double acc = 0.0;
        for (int i = 0; i < taps; ++i) {
          int64_t j = idx + (i - half);
          j = j < 0 ? 0 : (j > lastFrame ? lastFrame : j);
          acc += h[i] * sample(j, ch);
        }
        seamLow[size_t(idx - seamLowStart) * 2 + ch] = float(acc);
      }
    }
  };
  if (!schedEnds.empty() && schedSeams.size() == schedEnds.size()) {
    // Scheduled seams: dedupe windows by segment end; one union buffer keyed by region
    // frame (seamLowAt unchanged). Windows past the decoded span stay zero (no-duck).
    struct Win { int64_t start; int64_t count; };
    std::vector<Win> wins;
    for (size_t k = 1; k < schedEnds.size(); ++k) {
      if (schedSeams[k] <= 0) continue;
      const int64_t start = loopStart + schedEnds[k - 1];
      bool dup = false;
      for (const Win& w : wins) if (w.start == start) { dup = true; break; }
      if (!dup) wins.push_back({start, schedSeams[k]});
    }
    if (wins.empty()) return;
    int64_t lo = wins.front().start, hi = wins.front().start + wins.front().count;
    for (const Win& w : wins) {
      lo = std::min(lo, w.start);
      hi = std::max(hi, w.start + w.count);
    }
    if (hi - lo > int64_t(4 * sampleRate)) return;  // pathological span: leave unducked
    seamLowStart = lo;
    seamLow.assign(size_t(hi - lo) * 2, 0.f);
    for (const Win& w : wins) {
      if (w.start + w.count > int64_t(frames())) continue;
      fillWindow(w.start, w.count);
    }
    return;
  }
  const int64_t seamEff = std::min<int64_t>(std::max<int64_t>(1, loopLen / 2),
      std::max<int64_t>(1, int64_t(microSeamMs * 0.001 * sampleRate)));
  if (seamEff <= 1) return;
  // The tail span must really be decoded: computing from a short tape would band
  // silence/edge-clamped samples and the lows would double. Leave empty (no-duck
  // fallback) until a later prepare call sees the full span.
  if (loopEnd + seamEff > int64_t(frames())) return;
  seamLow.assign(size_t(seamEff) * 2, 0.f);
  fillWindow(loopEnd, seamEff);
}

void Deck::readEffective(int64_t unwrapped, int seamSamples, double mixSec, float& leftOut, float& rightOut) const {
  int64_t head, tail;
  float headGain, tailGain;
  if (!tapsEffective(unwrapped, seamSamples, mixSec, head, tail, headGain, tailGain)) {
    leftOut = rightOut = 0;
    return;
  }
  leftOut = sample(head, 0) * headGain;
  rightOut = sample(head, 1) * headGain;
  if (tail >= 0) {
    float tL = sample(tail, 0), tR = sample(tail, 1);
    if (clubMicroSeam && microSeamMs > 32.0) {
      // Same single-owner lows as Deck::read (prepared true low band, 1-frame lookup).
      const float duck = 1.f - headGain;
      const float lL = seamLowAt(tail, 0, 0.f), lR = seamLowAt(tail, 1, 0.f);
      tL = (tL - lL) + lL * duck;
      tR = (tR - lR) + lR * duck;
    }
    leftOut += tL * tailGain;
    rightOut += tR * tailGain;
  }
}

int64_t Deck::sampleAt(int64_t unwrapped) const {
  int64_t index = unwrapped;
  const int64_t length = loopEnd - loopStart;
  if (!schedEnds.empty() && length > 0) {
    if (unwrapped >= int64_t(releaseAt)) {
      index = loopEnd + (unwrapped - int64_t(releaseAt));
    } else {
      int64_t seg = 0, pos = 0;
      if (scheduledSegment(unwrapped, seg, pos)) index = loopStart + pos;
    }
    return (index >= 0 && index < int64_t(frames())) ? index : -1;
  }
  if (length > 0 && unwrapped >= loopEnd) {
    if (unwrapped < int64_t(releaseAt)) {
      index = loopStart + (unwrapped - loopStart) % length;
    } else {
      // Let go: the song carries on from the loop's end.
      index = loopEnd + (unwrapped - int64_t(releaseAt));
    }
  }
  return (index >= 0 && index < int64_t(frames())) ? index : -1;
}

double Deck::inputEnd() const {
  const double size = double(frames());
  // Only a fully decoded loop body can repeat. Truncated/malformed loops
  // retain their real physical EOF instead of manufacturing available music.
  if (loopStart >= 0 && loopEnd > loopStart && loopEnd <= size && releaseAt >= loopEnd) {
    if (releaseAt > 1e15) return 1e18;
    return releaseAt + (size - loopEnd);
  }
  return size;
}

void Deck::read(int64_t unwrapped, int seamSamples, float& leftOut, float& rightOut) const {
  if (!schedEnds.empty()) {
    const int64_t index = sampleAt(unwrapped);
    if (index < 0) {
      leftOut = 0;
      rightOut = 0;
      return;
    }
    leftOut = sample(index, 0);
    rightOut = sample(index, 1);
    if (seamSamples <= 1 || unwrapped >= int64_t(releaseAt)) return;
    int64_t seg = 0, pos = 0;
    if (!scheduledSegment(unwrapped, seg, pos) || seg == 0) return;
    const int64_t seam = schedSeams[size_t(seg)];
    if (seam <= 1 || pos >= seam) return;
    const int64_t tail = loopStart + schedEnds[size_t(seg - 1)] + pos;
    if (tail < 0 || tail >= int64_t(frames())) return;
    const float t = float(pos) / float(seam);
    const bool asym = clubMicroSeam && microSeamMs > 32.0;
    const int64_t entryEff = std::max<int64_t>(1, std::min<int64_t>(seam, schedEntryFrames));
    const float intoLoop = asym
        ? std::sin(float(std::min<int64_t>(pos, entryEff)) / float(entryEff) * float(kPi / 2.0))
        : std::sin(t * float(kPi / 2.0));
    const float fromTail = std::cos(t * float(kPi / 2.0));
    float tL = sample(tail, 0), tR = sample(tail, 1);
    if (asym) {
      const float duck = 1.f - intoLoop;
      const float lL = seamLowAt(tail, 0, 0.f), lR = seamLowAt(tail, 1, 0.f);
      tL = (tL - lL) + lL * duck;
      tR = (tR - lR) + lR * duck;
    }
    leftOut = sample(index, 0) * intoLoop + tL * fromTail;
    rightOut = sample(index, 1) * intoLoop + tR * fromTail;
    return;
  }
  const int64_t index = sampleAt(unwrapped);
  if (index < 0) {
    leftOut = 0;
    rightOut = 0;
    return;
  }
  leftOut = sample(index, 0);
  rightOut = sample(index, 1);
  const int64_t length = loopEnd - loopStart;
  if (length <= 2 || seamSamples <= 1) return;
  const int seamEff = std::min(seamSamples, std::max(1, int(length / 2)));
  if (seamEff <= 1) return;
  if (unwrapped < loopEnd || unwrapped >= static_cast<int64_t>(releaseAt)) return;
  const int64_t pos = (unwrapped - loopStart) % length;
  if (pos < 0 || pos >= seamEff) return;
  const int64_t tail = loopEnd + pos;
  if (tail < 0 || tail >= int64_t(frames())) return;
  const float t = float(pos) / float(seamEff);
  const bool asym = clubMicroSeam && microSeamMs > 32.0;
  const int64_t entryEff = std::max<int64_t>(1, std::min<int64_t>(seamEff, int64_t(seamEff * 10.0 / std::max(1.0, microSeamMs))));
  const float intoLoop = asym
      ? std::sin(float(std::min<int64_t>(pos, entryEff)) / float(entryEff) * float(kPi / 2.0))
      : std::sin(t * float(kPi / 2.0));
  const float fromTail = std::cos(t * float(kPi / 2.0));
  float tL = sample(tail, 0), tR = sample(tail, 1);
  if (asym) {
    // Lows stay single-owner across a long seam: the tail tap's prepared true low band
    // (zero-phase FIR, computed once at loop preparation) ducks out as the head enters,
    // so coincident kicks cannot sum. One lookup per sample/channel in the render path.
    const float duck = 1.f - intoLoop;
    const float lL = seamLowAt(tail, 0, 0.f), lR = seamLowAt(tail, 1, 0.f);
    tL = (tL - lL) + lL * duck;
    tR = (tR - lR) + lR * duck;
  }
  leftOut = sample(index, 0) * intoLoop + tL * fromTail;
  rightOut = sample(index, 1) * intoLoop + tR * fromTail;
}

double Deck::trackSecondsAt(double unwrapped, double sampleRate) const {
  double position = unwrapped;
  const double length = double(loopEnd - loopStart);
  if (!schedEnds.empty() && length > 0) {
    if (unwrapped >= releaseAt) {
      position = double(loopEnd) + (unwrapped - releaseAt);
    } else {
      int64_t seg = 0, pos = 0;
      if (scheduledSegment(int64_t(unwrapped), seg, pos)) position = double(loopStart + pos);
    }
    return regionStart + position / sampleRate;
  }
  if (length > 0 && unwrapped >= double(loopEnd)) {
    if (unwrapped < releaseAt) {
      position = loopStart + std::fmod(unwrapped - loopStart, length);
    } else {
      position = loopEnd + (unwrapped - releaseAt);
    }
  }
  return regionStart + position / sampleRate;
}

double Deck::releasedPositionOf(double seconds, double sampleRate) const {
  // [seconds] is a track time. The fade is compared with the unwrapped region
  // sample the renderer is hearing.
  const double trackSample = (seconds - regionStart) * sampleRate;
  // A straight deck (Echo, Drop, beat blend) never wraps: its knots already
  // address the region, so the fade point is that sample. Treating it like a
  // loop — run-on measured from loopEnd — schedules the fade several seconds
  // late. The deck then stays at full level while the player is already
  // playing the same bars, and the two copies flam until stopAt.
  if (loopEnd <= loopStart) return trackSample;
  // A looping deck lets go from the loop's end. [seconds] is the continuing
  // track time past that end, and the unwrapped position is releaseAt plus
  // however far past the loop that time is.
  return releaseAt + (trackSample - double(loopEnd));
}

void Deck::prepareKnotRateCurves() {
  knotRateCurves.clear();
  if (knotTimes.size() < 2 || knotPositions.size() != knotTimes.size()) return;
  std::vector<double> rates;
  rates.reserve(knotTimes.size() - 1);
  for (size_t i = 1; i < knotTimes.size(); ++i) {
    const double span = knotTimes[i] - knotTimes[i - 1];
    const double rate = (knotPositions[i] - knotPositions[i - 1]) / span;
    if (!(span > 0) || !std::isfinite(span) || !std::isfinite(rate) || rate < 0 || rate > 2) return;
    rates.push_back(rate);
  }
  const auto advancing = [](double rate) { return rate >= .5; };
  const auto slopeAt = [&](size_t knot, double rate) {
    const double frame = knotTimes[knot];
    if (approachRamp.enabled()) {
      if (frame == approachRamp.rampStartFrame) return approachRamp.startRate;
      if (frame == approachRamp.rampEndFrame) return approachRamp.endRate;
    }
    if (knot == 0) return rate;
    if (knot == knotTimes.size() - 1) return rate;
    const double before = rates[knot - 1], after = rates[knot];
    // A silent hold is not an audible tempo. Begin the advancing run at its own rate.
    if (!advancing(before) || !advancing(after)) return rate;
    return 2 * before * after / (before + after);
  };
  knotRateCurves.reserve(rates.size());
  bool shaped = false;
  for (size_t i = 0; i < rates.size(); ++i) {
    const double mean = rates[i];
    const double start = advancing(mean) ? slopeAt(i, mean) : mean;
    const double end = advancing(mean) ? slopeAt(i + 1, mean) : mean;
    shaped = shaped || std::abs(start - mean) > 1e-9 || std::abs(end - mean) > 1e-9;
    // Cubic Hermite in position: use one shared rate at a beat, with the
    // exact measured/fitted average rate across the entire segment.
    knotRateCurves.push_back({start, 6 * (mean - start) - 2 * (end - start),
        3 * (start + end - 2 * mean)});
  }
  if (!shaped) knotRateCurves.clear();
}

double Deck::knotHeard(double t) const {
  if (knotTimes.empty()) return 0;
  if (t <= knotTimes.front()) {
    return knotPositions.front() + (t - knotTimes.front()) * knotRate(knotTimes.front());
  }
  if (t >= knotTimes.back()) return knotPositions.back();
  size_t i = std::upper_bound(knotTimes.begin(), knotTimes.end(), t) - knotTimes.begin();
  const double span = knotTimes[i] - knotTimes[i - 1];
  const double f = (t - knotTimes[i - 1]) / span;
  if (!knotRateCurves.empty()) return knotPositions[i - 1] + span * knotRateCurves[i - 1].advanceTo(f);
  return knotPositions[i - 1] + (knotPositions[i] - knotPositions[i - 1]) * f;
}

double Deck::knotRate(double t) const {
  if (knotTimes.size() < 2) return 1;
  size_t i = std::upper_bound(knotTimes.begin(), knotTimes.end(), t) - knotTimes.begin();
  i = std::clamp<size_t>(i, 1, knotTimes.size() - 1);
  const double span = knotTimes[i] - knotTimes[i - 1];
  if (!(span > 0.0)) return 1.0;
  const double rate = (knotPositions[i] - knotPositions[i - 1]) / span;
  // A loop follows its ramp. It does not play a song at a hundred times
  // speed because two knots were a sample apart.
  if (!(rate >= 0.5 && rate <= 2.0)) return 1.0;
  if (!knotRateCurves.empty()) {
    const double u = std::clamp((t - knotTimes[i - 1]) / span, 0.0, 1.0);
    return knotRateCurves[i - 1].rateAt(u);
  }
  return rate;
}

double ApproachTempoRamp::rateAt(double frame) const {
  if (!enabled()) return startRate;
  const double fraction = std::clamp((frame - rampStartFrame) / double(rampEndFrame - rampStartFrame), 0.0, 1.0);
  const double shaped = sCurve ? fraction * fraction * (3 - 2 * fraction) : fraction;
  return startRate + (endRate - startRate) * shaped;
}

double ApproachTempoRamp::advanceTo(double frame) const {
  const double duration = double(rampEndFrame - rampStartFrame);
  if (!enabled()) return 0;
  const double fraction = std::clamp((frame - rampStartFrame) / duration, 0.0, 1.0);
  const double square = fraction * fraction;
  // Exact integral of the rate above; matches Kotlin TempoGlideCurve.advance.
  // Legacy scripts can still explicitly request a linear ramp.
  const double integrated = sCurve ? square * fraction * (1 - .5 * fraction) : .5 * square;
  return duration * (startRate * fraction + (endRate - startRate) * integrated);
}

double Deck::playbackPosition(double frame) const {
  if (!approachRamp.enabled() || frame >= approachRamp.rampEndFrame) return knotHeard(frame);
  if (frame <= approachRamp.rampStartFrame) return knotHeard(frame) + rampLeadOffset;
  return rampStartPosition + approachRamp.advanceTo(frame);
}

double Deck::playbackRate(double frame) const {
  if (approachRamp.enabled() && frame >= approachRamp.rampStartFrame && frame < approachRamp.rampEndFrame)
    return approachRamp.rateAt(frame);
  return knotRate(frame);
}

double Deck::playbackReadLead(double frame, double outputLatency) const {
  const double last = knotTimes.back();
  const auto position = [&](double at) {
    if (at <= last) return playbackPosition(at);
    const double rate = runOn ? 1 : std::clamp(knotRate(last), .85, 1.15);
    return knotPositions.back() + (at - last) * rate;
  };
  return position(frame + outputLatency) - position(frame);
}

bool Vc108RackSettings::enabled() const {
  if (unified || truePeakLimiter || vocalUnmaskAmount > 0 || vocalReleaseEndFrame >= 0 || deckBAutoTrimDb != 0) return true;
  for (const auto& deck : decks) {
    if (deck.tempoRamp.enabled() || deck.pitchSemitones != 0 || deck.isolatorEnabled ||
        deck.filterMode != vc108::FilterMode::BYPASS || deck.echoReturn > 0 || deck.hallReturn > 0 ||
        deck.vocalMatchDb != 0 || deck.riserLevel > 0 || deck.splitTimelineLoopCarry ||
        deck.riserImpactEnabled || deck.loopEndFrame > deck.loopStartFrame) return true;
  }
  return false;
}

bool Vc108RackSettings::valid() const {
  const auto within = [](double value, double lo, double hi) { return value >= lo && value <= hi; };
  constexpr int64_t maxFrame = int64_t{1} << 48;
  if (!within(vocalUnmaskAmount, 0, 1) || !(beatSec == 0 || within(beatSec, .1, 4)) ||
      !(bassSwapHz == 0.f || within(bassSwapHz, 80, 400)) ||
      vocalReleaseEndFrame < -1 || vocalReleaseEndFrame > maxFrame || !std::isfinite(deckBAutoTrimDb) ||
      !within(postHandoverTrimGlideSec, 0, 300) || handoverFrame < -1 || handoverFrame > maxFrame ||
      dryReleaseFrame < -1 || dryReleaseFrame > maxFrame ||
      (handoverFrame >= 0 && dryReleaseFrame > handoverFrame)) return false;
  for (const auto& deck : decks) {
    const auto& ramp = deck.tempoRamp;
    if (ramp.rampStartFrame < -maxFrame || ramp.rampEndFrame > maxFrame || ramp.rampEndFrame < ramp.rampStartFrame ||
        !within(ramp.startRate, .75, 1.35) || !within(ramp.endRate, .75, 1.35) ||
        !within(deck.pitchSemitones, -2, 2) ||
        !within(int(deck.filterMode), 0, 4) || !within(deck.filterStartHz, 20, 18000) ||
        !within(deck.filterEndHz, 20, 18000) || !within(deck.filterResonance, .5, 3) ||
        !within(deck.muffleWarmth, 0, 1) || !within(deck.microCrossfadeMs, 4, 500) ||
        deck.filterStartFrame < -maxFrame || deck.filterEndFrame > maxFrame || deck.filterEndFrame < deck.filterStartFrame ||
        !within(deck.echoSend, 0, 1) || !within(deck.echoReturn, 0, 1) || !within(deck.echoBeats, .125, 2) ||
        !within(deck.echoFeedback, 0, .94f) || !within(deck.hallSend, 0, 1) || !within(deck.hallReturn, 0, 1) ||
        deck.hallFreezeFrame < -1 || deck.hallFreezeFrame > maxFrame || !std::isfinite(deck.vocalMatchDb) ||
        !within(deck.riserLevel, 0, 1) || !within(deck.riserPitchClass, 0, 11) ||
        deck.riserStartFrame < -maxFrame || deck.riserEndFrame > maxFrame ||
        deck.riserEndFrame < deck.riserStartFrame ||
        deck.riserImpactFrame < -1 || deck.riserImpactFrame > maxFrame ||
        deck.loopStartFrame < -1 || deck.loopEndFrame > maxFrame || deck.loopReleaseFrame < -1 ||
        deck.loopReleaseFrame > maxFrame ||
        (deck.loopStartFrame >= 0 && deck.loopEndFrame > deck.loopStartFrame &&
         deck.loopReleaseFrame >= 0 && deck.loopReleaseFrame < deck.loopEndFrame) ||
        deck.loopScheduleEnds.size() != deck.loopScheduleSeams.size() || deck.loopScheduleEnds.size() > 64 ||
        (!deck.loopScheduleSeams.empty() && deck.loopScheduleSeams[0] != 0) ||
        (deck.loopStartFrame >= 0 && deck.loopEndFrame > deck.loopStartFrame &&
         (std::any_of(deck.loopScheduleEnds.begin(), deck.loopScheduleEnds.end(),
              [&](int64_t e) { return e <= 0 || e > deck.loopEndFrame - deck.loopStartFrame; }) ||
          std::any_of(deck.loopScheduleSeams.begin(), deck.loopScheduleSeams.end(),
              [&](int64_t s) { return s < 0; })))) return false;
    for (float gain : deck.bandGains) if (!within(gain, 0, 4)) return false;
  }
  return true;
}

Renderer::Renderer(int sampleRate) : sampleRate_(sampleRate) {
  for (auto& v : stLufs_) v.store(-120.0, std::memory_order_relaxed);
}

Renderer::~Renderer() { reset(); }

void Renderer::reset() {
#if defined(__unix__) || defined(__APPLE__)
  for (size_t range = 0; range < lockedCount_; ++range)
    munlock(lockedAudio_[range].first, lockedAudio_[range].second);
#endif
  lockedCount_ = 0;
}

void Renderer::lockAudioBuffers() {
#if defined(__unix__) || defined(__APPLE__)
  auto lock = [this](const auto& samples) {
    const size_t size = samples.size() * sizeof(samples[0]);
    if (size && mlock(samples.data(), size) == 0) lockedAudio_[lockedCount_++] = {samples.data(), size};
  };
  for (const auto& deck : decks_) {
    if (deck.finished) continue;
    lock(deck.left);
    lock(deck.right);
    if (!deck.v2.stemsOn) continue;
    for (int kind = 0; kind < 3; ++kind) if (deck.v2.stemHas[kind]) {
      lock(deck.v2.stemQL[kind]);
      lock(deck.v2.stemQR[kind]);
    }
  }
#endif
}

void Renderer::setEcho(int index, double delaySeconds, float feedback, float wet) {
  if (index < 0 || index > 1) return;
  decks_[index].echo.setup(sampleRate_, delaySeconds, feedback, wet);
}

void Renderer::setEchoEx(int index, double delaySeconds, float feedback, float wet,
                         float wetHpfHz, float wetLpfHz, bool pingPong) {
  if (index < 0 || index > 1) return;
  decks_[index].echo.setupEx(sampleRate_, delaySeconds, feedback, wet, wetHpfHz, wetLpfHz, pingPong);
}

void Renderer::setIsolate(int index, bool on) {
  if (index < 0 || index > 1) return;
  decks_[index].isolate = on;
}

void Renderer::setLoopSeamMs(int index, double seamMs) {
  if (index < 0 || index > 1) return;
  decks_[index].loopSeamMs = std::isfinite(seamMs)
      ? std::clamp(seamMs, kLoopSeamSeconds * 1000.0, kMaxLoopSeamSeconds * 1000.0)
      : kLoopSeamSeconds * 1000.0;
}

void Renderer::setFlanger(int index, double lfoHz, double depthSeconds, float feedback, float wet) {
  if (index < 0 || index > 1) return;
  decks_[index].flanger.setup(sampleRate_, lfoHz, depthSeconds, feedback, wet);
}

void Renderer::setFlangerEx(int index, double lfoHz, double depthSeconds, float feedback, float wet,
                            float stereoOffsetDeg) {
  if (index < 0 || index > 1) return;
  decks_[index].flanger.setupEx(sampleRate_, lfoHz, depthSeconds, feedback, wet, stereoOffsetDeg, true);
}

void Renderer::setLoopRoll(int index, bool enabled, double rollStartSec, double beatSec, double releaseSec, double totalRollBeats) {
  if (index < 0 || index > 1) return;
  Deck& d = decks_[index];
  d.loopRoll = enabled;
  d.rollStartMixSec = rollStartSec;
  d.rollBeatSec = beatSec;
  d.rollReleaseMixSec = releaseSec;
  d.rollTotalBeats = totalRollBeats;
  d.rollFxActive = false;
  d.rollScheduleBeats.clear();
}

void Renderer::setLoopRollEx(int index, bool enabled, double rollStartSec, double beatSec, double releaseSec,
                             double totalRollBeats, float hpfStartHz, float hpfEndHz, float boostDb,
                             bool stopOnDownbeat, const double* scheduleBeats, int scheduleCount) {
  if (index < 0 || index > 1) return;
  Deck& d = decks_[index];
  d.loopRoll = enabled;
  d.rollStartMixSec = rollStartSec;
  d.rollBeatSec = beatSec;
  d.rollReleaseMixSec = releaseSec;
  d.rollTotalBeats = totalRollBeats;
  d.rollFxActive = enabled;
  d.rollHpfStartHz = std::clamp(std::isfinite(hpfStartHz) ? hpfStartHz : 200.f, 20.f, 8000.f);
  d.rollHpfEndHz = std::clamp(std::isfinite(hpfEndHz) ? hpfEndHz : 2000.f, d.rollHpfStartHz, 16000.f);
  d.rollBoostDb = std::clamp(std::isfinite(boostDb) ? boostDb : 2.f, -6.f, 6.f);
  d.rollStopOnDownbeat = stopOnDownbeat;
  d.rollScheduleBeats.clear();
  if (scheduleBeats != nullptr && scheduleCount > 0) {
    d.rollScheduleBeats.assign(scheduleBeats, scheduleBeats + scheduleCount);
  }
}

void Renderer::setReverb(int index, float roomSize, float damping, float wet) {
  if (index < 0 || index > 1) return;
  decks_[index].reverb.setup(sampleRate_, roomSize, damping, wet);
}

void Renderer::setSvfQ(int index, float q) {
  if (index < 0 || index > 1) return;
  decks_[index].svfQ = q;
}

void Renderer::setVc105Rack(const vc105::RackConfig& config) {
  if (config.profile == vc105::Profile::off) { rack_.reset(); return; }
  if (vc108Config_.enabled()) return;
  if (!rack_) rack_ = std::make_unique<vc105::Rack>();
  rack_->config = config;
}

bool Renderer::setVc108Rack(const Vc108RackSettings& config) {
  if (!config.valid() || (rack_ && config.enabled())) return false;
  vc108Config_ = config;
  return true;
}

void Renderer::setBassSwapHz(float hz) {
  if (!std::isfinite(hz)) return;
  if (hz == 0.f) { bassSwapHz_ = 0.f; bassSwapHzSet_ = true; return; }
  if (hz < 80.f || hz > 400.f) return;
  bassSwapHz_ = hz;
  bassSwapHzSet_ = true;
}

void Renderer::setFlangerFeedbackCap(float cap) {
  const float c = std::isfinite(cap) ? std::clamp(cap, 0.f, kFlangerMaxFeedback) : kFlangerMaxFeedback;
  for (auto& deck : decks_) deck.flanger.feedbackCap = c;
}

float Renderer::flangerFeedbackCap(int index) const {
  if (index < 0 || index > 1) return kFlangerMaxFeedback;
  return decks_[index].flanger.feedbackCap;
}

void Renderer::setStemGainFloor(int index, float floor) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.stemGainFloor =
      std::isfinite(floor) ? std::clamp(floor, 0.f, 1.f) : 0.f;
}

float Renderer::stemGainFloor(int index) const {
  if (index < 0 || index > 1) return 0.f;
  return decks_[index].v2.stemGainFloor;
}

bool Renderer::clubConfigured() const {
  return !rack_ && (vc108Config_.enabled() || std::any_of(std::begin(decks_), std::end(decks_), [](const Deck& deck) {
    return !deck.harmonicRiserLevel.empty() || std::any_of(deck.lr4Gain.begin(), deck.lr4Gain.end(),
        [](const Envelope& lane) { return !lane.empty(); });
  }));
}

void Renderer::prepareVc108() {
  vc108Active_ = clubConfigured();
  rampActive_ = false;
  // A phone-speaker trim set on the renderer wins; otherwise the rack JSON's own value
  // (default 150 Hz) applies. At 150 Hz the isolator is bit-identical to the legacy path.
  const float bassSwapHz = bassSwapHzSet_ ? bassSwapHz_
      : (vc108Config_.bassSwapHz > 0.f ? vc108Config_.bassSwapHz : 150.f);
  const double lowCrossoverHz = bassSwapHz > 0.f ? double(bassSwapHz) : 150.0;
  vc108BeatSec_ = vc108Config_.beatSec > 0 ? vc108Config_.beatSec :
      (gridTimes_.size() >= 2 ? (gridTimes_.back() - gridTimes_.front()) / (gridTimes_.size() - 1) : fxBeatSec_);
  for (int index = 0; index < 2; ++index) {
    auto& deck = decks_[index];
    const auto& config = vc108Config_.decks[index];
    auto& fx = vc108Fx_[index];
    // vc110: an explicit Auto-Intro / Auto-Outro loop override (region samples)
    // supersedes the decoded region's own bounds before transport selection.
    if (config.loopStartFrame >= 0 && config.loopEndFrame > config.loopStartFrame) {
      deck.loopStart = config.loopStartFrame;
      deck.loopEnd = config.loopEndFrame;
      deck.releaseAt = config.loopReleaseFrame >= 0 ? double(config.loopReleaseFrame) : 1e18;
    }
    deck.clubMicroSeam = vc108Active_ && deck.loopEnd > deck.loopStart && config.microCrossfadeMs > 0;
    // Seam ceiling enforced here only: 32 ms general; the outgoing hook shape (long
    // asymmetric seam request or scheduled repeats) may ring up to the hook ceiling.
    if (deck.clubMicroSeam) {
      const double seamMaxMs = (index == 0 && (config.microCrossfadeMs > 32.0 ||
          !config.loopScheduleEnds.empty())) ? kHookMaxLoopSeamSeconds * 1000.0 : 32.0;
      deck.microSeamMs = std::clamp(config.microCrossfadeMs, 4.0, seamMaxMs);
    }
    deck.schedEnds = config.loopScheduleEnds;
    deck.schedSeams = config.loopScheduleSeams;
    if (deck.loopRoll || deck.clubRoll) { deck.schedEnds.clear(); deck.schedSeams.clear(); }
    deck.prepareLoopSchedule(sampleRate_);
    deck.prepareSeamLowBand(sampleRate_);
    deck.approachRamp = config.tempoRamp;
    if (deck.finished || deck.approachRamp.rampStartFrame < deck.activeStartFrame ||
        deck.approachRamp.rampEndFrame > deck.knotTimes.back()) deck.approachRamp = {};
    deck.prepareKnotRateCurves();
    if (deck.approachRamp.enabled()) {
      const auto& ramp = deck.approachRamp;
      // Anchor the curve to the frozen end knot. Smoothstep still averages
      // (startRate + endRate) / 2, so existing end positions do not move.
      deck.rampStartPosition = deck.knotHeard(ramp.rampEndFrame) - ramp.advanceTo(ramp.rampEndFrame);
      deck.rampLeadOffset = deck.rampStartPosition - deck.knotHeard(ramp.rampStartFrame);
      rampActive_ = true;
    }
    deck.gracefulVocal = index == 0 && vc108Config_.vocalReleaseEndFrame >= 0 &&
        deck.v2.stemsOn && deck.v2.stemHas[0];
    deck.splitTimeline = deck.gracefulVocal || config.splitTimelineLoopCarry;
    deck.dynamicLr4 = std::any_of(deck.lr4Gain.begin(), deck.lr4Gain.end(),
        [](const Envelope& lane) { return !lane.empty(); });
    deck.clubRoll = vc108Active_ && index == 0 && deck.loopRoll && !deck.finished &&
        std::isfinite(deck.rollStartMixSec) && std::isfinite(deck.rollReleaseMixSec) && std::isfinite(deck.rollBeatSec) &&
        deck.rollBeatSec > 0 && deck.rollReleaseMixSec > deck.rollStartMixSec;
    if (deck.clubRoll) {
      const double startFrame = deck.rollStartMixSec * sampleRate_;
      const double position = deck.playbackPosition(startFrame);
      deck.clubRollLimit = int64_t(deck.frames());
      deck.clubRollSource = int64_t(std::clamp(position, 0., double(deck.clubRollLimit)));
      deck.clubRollBeatSamples = deck.rollBeatSec * sampleRate_ * deck.playbackRate(startFrame);
      deck.clubRoll = deck.clubRollSource < deck.clubRollLimit;
    }
    if (vc108Active_ || probeActive_) vc108Deck_[index].resize(mixLeft_.size());
    if (probeActive_) probeDrums_[index].assign(mixLeft_.size(), {});
    if (config.isolatorEnabled || deck.dynamicLr4)
      fx.isolator.prepare(sampleRate_, config.bandGains, lowCrossoverHz);
    fx.riser.prepare(sampleRate_, config.riserPitchClass);
    fx.rollSourcePower = fx.rollDryPower = fx.rollRiserPower = 0;
    fx.rollRiserGain = 1;
    if (config.filterMode != vc108::FilterMode::BYPASS) {
      fx.filter.prepare(sampleRate_, config.filterMode, config.filterStartHz);
      fx.logFilterStart = std::log(config.filterStartHz);
      fx.logFilterEnd = std::log(config.filterEndHz);
    }
    if (config.echoReturn > 0) fx.echo.prepare(sampleRate_, vc108BeatSec_ * config.echoBeats);
    if (config.hallReturn > 0) fx.hall.prepare(sampleRate_);
    const bool hasFlangerLanes = !deck.flangerLaneWet.empty() || !deck.flangerFeedback.empty() ||
        !deck.flangerLfoPeriod.empty();
    if (hasFlangerLanes) deck.flanger.setupLane(sampleRate_);
    else if (deck.flanger.extended) {
      deck.flanger.enabled = false;
      deck.flanger.extended = false;
    }
  }
  vc108Kick_.prepare(sampleRate_, 150, vc108::Biquad::Low);
  vc108Presence_.prepare(sampleRate_, 2200, vc108::Biquad::Band, .7);
  vc108Unmask_.prepare(sampleRate_);
  for (int deck = 0; deck < 2; ++deck)
    if (!decks_[deck].vocalForeground.empty()) erbUnmask_[1 - deck].prepare(sampleRate_);
  wetDryPower_ = wetPower_ = wetCrossPower_ = wetKick_ = 0;
  wetFollow_ = vc108::follow(.025, sampleRate_);
  wetRelease_ = vc108::follow(.15, sampleRate_);
  wetKickRelease_ = vc108::follow(.09, sampleRate_);
  if (vc108Active_) vc108Limiter_.prepare(sampleRate_, truePeakCeilingDbtp_);
}

void Renderer::prepareTransportModes() {
  for (Deck& deck : decks_) {
    const int index = int(&deck - decks_);
    double minRate = std::numeric_limits<double>::infinity();
    double maxRate = 0.0;
    bool validRates = deck.knotTimes.size() == deck.knotPositions.size() && deck.knotTimes.size() >= 2;
    auto includeRate = [&](double rate) {
      if (std::isfinite(rate) && rate >= .5 && rate <= 2.0) {
        minRate = std::min(minRate, rate);
        maxRate = std::max(maxRate, rate);
      } else validRates = false;
    };
    for (size_t knot = 1; validRates && knot < deck.knotTimes.size(); ++knot) {
      const double frames = deck.knotTimes[knot] - deck.knotTimes[knot - 1];
      if (!(frames > 0.0)) {
        validRates = false;
        break;
      }
      if (deck.approachRamp.enabled() && deck.knotTimes[knot - 1] >= deck.approachRamp.rampStartFrame &&
          deck.knotTimes[knot] <= deck.approachRamp.rampEndFrame) continue;
      if (deck.knotRateCurves.empty()) {
        includeRate((deck.knotPositions[knot] - deck.knotPositions[knot - 1]) / frames);
      } else {
        const auto& curve = deck.knotRateCurves[knot - 1];
        includeRate(curve.start);
        includeRate(curve.rateAt(1.0));
        if (curve.quadratic != 0) {
          const double extreme = -.5 * curve.linear / curve.quadratic;
          if (extreme > 0.0 && extreme < 1.0) includeRate(curve.rateAt(extreme));
        }
      }
    }
    if (deck.approachRamp.enabled()) {
      includeRate(deck.approachRamp.startRate);
      includeRate(deck.approachRamp.endRate);
    }
    if (deck.runOn) includeRate(1.0);
    const float transpose = rack_ ? rack_->config.pitch[index] : vc108Config_.decks[index].pitchSemitones;
    const bool untransposed = std::abs(transpose) < 1e-3f;
    // Loop release/carry uses the stretcher's established read-ahead semantics;
    // keep that path unchanged until direct transport has a dedicated loop clock.
    if (!untransposed || !validRates || !std::isfinite(minRate) || !std::isfinite(maxRate) ||
        deck.loopEnd > deck.loopStart) {
      deck.transportMode = Deck::TransportMode::kStretch;
    } else if (minRate >= 1.0 - 1e-4 && maxRate <= 1.0 + 1e-4) {
      deck.transportMode = Deck::TransportMode::kUnity;
    } else {
      deck.transportMode = Deck::TransportMode::kStretch;
    }
    if (deck.transportMode == Deck::TransportMode::kStretch && (!deck.knotRateCurves.empty() ||
        (index == 1 && !untransposed && vc108Config_.dryReleaseFrame >= 0 &&
         vc108Config_.handoverFrame > vc108Config_.dryReleaseFrame))) rampActive_ = true;
    if (deck.transportMode != Deck::TransportMode::kStretch && !deck.heldStartup &&
        deck.activeStartFrame < 1e17) {
      deck.activeStartFrame += deck.activeStretch().outputLatency();
    }
  }
}

void Renderer::prepareSeamLowBands() {
  for (auto& deck : decks_) {
    if (deck.clubMicroSeam && deck.microSeamMs > 32.0 && deck.seamLow.empty() && deck.frames() > 0)
      deck.prepareSeamLowBand(sampleRate_);
  }
}

void Renderer::prepare() {
  reset();
  const bool club = clubConfigured();
  if (rack_) setTruePeakCeilingDb(-1.f);
  limitGain_ = 1.f;
  // Preallocated sample-peak history ring; this is not a true-peak detector.
  {
    const int look = std::max(1, int(std::lround(0.0015 * sampleRate_)));
    const int need = look + 64;
    if (int(limitRingL_.size()) < need) {
      limitRingL_.assign(need, 0.f);
      limitRingR_.assign(need, 0.f);
    }
    std::fill(limitRingL_.begin(), limitRingL_.end(), 0.f);
    std::fill(limitRingR_.begin(), limitRingR_.end(), 0.f);
    limitRingPos_ = 0;
  }
  // djmix14: pre-allocate every render buffer here (worker thread). The audio
  // thread (render/renderDeck) must never allocate — see hard rule. PhraseIsolator
  // is member/stack-allocated and already alloc-free. Sizes cover the largest
  // ExoPlayer callback (frames) and its 8x stretch input plus seek window.
  // If a callback exceeds the cap, render processes it in bounded slices
  // rather than resizing (no heap, no lock, no block on audio).
  {
    constexpr int kMaxFrames = 32768;
    constexpr int kMaxInput = 262144;
    if (int(mixLeft_.size()) < kMaxFrames) {
      mixLeft_.assign(kMaxFrames, 0.f);
      mixRight_.assign(kMaxFrames, 0.f);
    }
    if (int(outLeft_.size()) < kMaxFrames) {
      outLeft_.assign(kMaxFrames, 0.f);
      outRight_.assign(kMaxFrames, 0.f);
    }
    if (int(dryBlendL_.size()) < kMaxFrames) {
      dryBlendL_.assign(kMaxFrames, 0.f);
      dryBlendR_.assign(kMaxFrames, 0.f);
    }
    if (int(inLeft_.size()) < kMaxInput) {
      inLeft_.assign(kMaxInput, 0.f);
      inRight_.assign(kMaxInput, 0.f);
    }
  }
  for (Deck& deck : decks_) {
    // The renderer calls process in short chunks. Do not spread a spectrum
    // across later callbacks: the stretcher then interprets those ordinary
    // blocks as a large time-ratio change.
    if (probeActive_) {
      std::destroy_at(&deck.stretch);
      std::construct_at(&deck.stretch, 100 + (&deck - decks_));
    }
    if (club) {
      // Short transient window, hop = window / 4. The old hop of 1024 frames
      // against a 1152/1536-frame window left the STFT barely overlapped: on
      // real songs a x1.04 round trip came back 6-9 dB RMS off in magnitude
      // versus ~2-3.5 dB at window/4, heard as grainy "radio static" over
      // every stretched blend. Keep each calculation inside the current
      // render call: this renderer may submit 256 frames, less than the 384-frame
      // STFT interval, and split computation can misread that as a time-ratio jump.
      const int window = int(std::llround(sampleRate_ * (highQuality_ ? .032 : .024)));
      deck.stretch.configure(2, window, std::max(1, window / 4), false);
    }
    else if (highQuality_) deck.activeStretch().presetDefault(2, float(sampleRate_), false);
    else deck.activeStretch().presetCheaper(2, float(sampleRate_), false);
    deck.started = false;
    deck.finished = deck.frames() == 0 || (!deck.tapeStereo && deck.left.size() != deck.right.size()) || deck.knotTimes.size() < 2;
    deck.activeStartFrame = 0.0;
    deck.heldStartup = false;
    deck.heldPrimed = false;
    deck.heldPreparedFrame = 0;
    deck.dryReleased = false;
    deck.dryReleaseFadePos = 0;
    deck.dryReleaseFadeTotal = 0;
    if (!deck.knotTimes.empty() && deck.knotPositions.size() == deck.knotTimes.size()) {
      const double p0 = deck.knotPositions.front();
      size_t firstAdv = 0;
      for (size_t i = 1; i < deck.knotPositions.size(); ++i) {
        if (std::abs(deck.knotPositions[i] - p0) > 0.5) {
          firstAdv = i;
          break;
        }
      }
      if (firstAdv > 1) {
        deck.activeStartFrame = deck.knotTimes[firstAdv - 1];
        deck.heldStartup = true;
      } else if (firstAdv == 1) {
        deck.activeStartFrame = deck.knotTimes.front() -
            deck.preroll * double(sampleRate_) - deck.activeStretch().outputLatency();
      } else {
        deck.activeStartFrame = 1e18;
      }
    }
    // Flanger history never survives a session boundary.
    std::fill(deck.flanger.left.begin(), deck.flanger.left.end(), 0.f);
    std::fill(deck.flanger.right.begin(), deck.flanger.right.end(), 0.f);
    deck.flanger.pos = 0;
    deck.flanger.dampL = deck.flanger.dampR = 0.f;
    deck.flanger.phase = 0.0;
    deck.flanger.smoothedPeriod = 4.0;
    deck.flanger.smoothedWet = deck.flanger.smoothedFeedback = 0.f;
    deck.flanger.smoothInit = false;
    deck.flanger.wetHpf.reset();
    deck.echo.wetHpf.reset();
    if (probeActive_) {
      std::fill(deck.echo.left.begin(), deck.echo.left.end(), 0.f);
      std::fill(deck.echo.right.begin(), deck.echo.right.end(), 0.f);
      deck.echo.pos = 0;
      deck.echo.lpL = deck.echo.lpR = 0.f;
    }
    deck.reverb.wetHpf.reset();
    // Clear legacy reverb history before starting a new session.
    if (!deck.reverb.combL0.empty()) {
      std::fill(deck.reverb.combL0.begin(), deck.reverb.combL0.end(), 0.f);
      std::fill(deck.reverb.combL1.begin(), deck.reverb.combL1.end(), 0.f);
      std::fill(deck.reverb.combL2.begin(), deck.reverb.combL2.end(), 0.f);
      std::fill(deck.reverb.combL3.begin(), deck.reverb.combL3.end(), 0.f);
      std::fill(deck.reverb.combR0.begin(), deck.reverb.combR0.end(), 0.f);
      std::fill(deck.reverb.combR1.begin(), deck.reverb.combR1.end(), 0.f);
      std::fill(deck.reverb.combR2.begin(), deck.reverb.combR2.end(), 0.f);
      std::fill(deck.reverb.combR3.begin(), deck.reverb.combR3.end(), 0.f);
      std::fill(deck.reverb.apL0.begin(), deck.reverb.apL0.end(), 0.f);
      std::fill(deck.reverb.apL1.begin(), deck.reverb.apL1.end(), 0.f);
      std::fill(deck.reverb.apR0.begin(), deck.reverb.apR0.end(), 0.f);
      std::fill(deck.reverb.apR1.begin(), deck.reverb.apR1.end(), 0.f);
      for (int& i : deck.reverb.combIdxL) i = 0;
      for (int& i : deck.reverb.combIdxR) i = 0;
      for (int& i : deck.reverb.apIdxL) i = 0;
      for (int& i : deck.reverb.apIdxR) i = 0;
    }
    deck.shelf.bypass();
    deck.tptHighPass.bypass();
    deck.lowPass.bypass();
    deck.effectiveLoopEnd = -1;
    deck.effectiveLoopLenSamples = -1.0;
    if (deck.isolate) deck.isolator.setup(sampleRate_);
    deck.shelfDb = 0;
    deck.highPassFreq = 0;
    deck.lowPassFreq = -1;
  }
  // AUTOMIX-V2(C): stems validation, FX/loudness state, beat grid (worker thread).
  // Must run before heldStartup pre-priming so deck.v2.stemsOn is already known.
  prepareV2();
  prepareVc108();
  prepareTransportModes();
  rackTrace_.clear();
  if (rack_) {
    rack_->prepare(sampleRate_);
    if (rack_->config.phraseEvidence && rack_->config.grace.enabled()) rackTrace_.resize(mixLeft_.size());
    for (auto& deck : rackDeck_) deck.resize(mixLeft_.size());
    for (int index = 0; index < 2; ++index)
      phaseNudge_[index].prepare(sampleRate_, rack_->config.phaseDelayMs[index]);
  }
  lockAudioBuffers();
  for (Deck& deck : decks_) {
    const auto index = &deck - decks_;
    const float pitch = transportPitchAt(int(index), 0);
    deck.stretch.setTransposeSemitones(pitch);
    deck.stretch.setFormantFactor(1.f, rack_ || pitch != 0.f);
  }

  // Capture configuration is frozen by prepare(); post-prepare setCaptureEnabled is refused.
  // Allocation/clearing happens here (worker/setup thread), never on audio thread.
  // If a frozen snapshot is present, preserve it for readers; do not rearm/clear/reuse buffers.
  const auto prevCaptureState = captureState_.load(std::memory_order_acquire);
  if (prevCaptureState == CaptureState::kFrozen) {
    captureConfigFrozen_.store(true, std::memory_order_release);
  } else {
    captureConfigFrozen_.store(true, std::memory_order_release);
    bool captureRequested = captureEnabled_.load(std::memory_order_acquire);
    int cap = 0;
    if (captureRequested) {
      cap = std::clamp(sampleRate_ * 40, 48000, 192000 * 40);
      if (int(captureRing_.size()) < cap * 2) {
        try {
          captureRing_.assign(size_t(cap) * 2, 0.f);
        } catch (const std::bad_alloc&) {
          // Capture is optional: finish playback setup with capture disabled for this session.
          captureEnabled_.store(false, std::memory_order_release);
          captureRequested = false;
        }
      } else {
        std::fill(captureRing_.begin(), captureRing_.end(), 0.f);
      }
    }
    if (captureRequested) {
      captureCapFrames_ = cap;
      captureWriteFrames_.store(0, std::memory_order_release);
      captureFreezeRequested_.store(false, std::memory_order_release);
      captureSessionStartMixFrame_ = -1;  // set on first actual capture write
      captureFrozenTotalWritten_ = 0;
      captureFrozenStartMixFrame_ = -1;
      captureSnapshotId_ = 0;
      captureState_.store(CaptureState::kArmed, std::memory_order_release);
    } else {
      captureCapFrames_ = 0;
      captureWriteFrames_.store(0, std::memory_order_release);
      captureFreezeRequested_.store(false, std::memory_order_release);
      captureSessionStartMixFrame_ = -1;
      captureFrozenTotalWritten_ = 0;
      captureFrozenStartMixFrame_ = -1;
      captureSnapshotId_ = 0;
      captureState_.store(CaptureState::kDisabled, std::memory_order_release);
    }
  }

  for (Deck& deck : decks_) {
    // Held non-loop-roll decks can be prepared here without changing the
    // render-time loop-roll effective-loop geometry.
    if (deck.transportMode == Deck::TransportMode::kStretch && deck.heldStartup && !deck.loopRoll && !deck.finished &&
        std::isfinite(deck.activeStartFrame) &&
        std::abs(deck.activeStartFrame) < double(std::numeric_limits<int64_t>::max() / 2)) {
      // renderDeck quantizes a fractional cue down to its containing frame via
      // floor(activeStartFrame - integerFrame). Prime that exact runtime frame.
      const int64_t preparedFrame = int64_t(std::floor(deck.activeStartFrame));
      const double activeFrame = double(preparedFrame);
      const double rateSampleAt = std::max(activeFrame, deck.activeStartFrame + 1.0);
      const double rawRate = deck.playbackRate(rateSampleAt);
      const double heardPos = deck.playbackPosition(activeFrame);
      if (std::isfinite(activeFrame) && std::isfinite(rateSampleAt) &&
          std::isfinite(rawRate) && std::isfinite(heardPos)) {
        const double rate = std::clamp(rawRate, 0.75, 1.35);
        const double readPos = heardPos + deck.activeStretch().inputLatency() +
            rate * deck.activeStretch().outputLatency();
        if (std::isfinite(rate) && std::isfinite(readPos) &&
            std::abs(readPos) < double(std::numeric_limits<int64_t>::max() / 2)) {
          const int seekLength = deck.activeStretch().outputSeekLength(rate);
          if (seekLength > 0 && seekLength <= int(inLeft_.size()) &&
              seekLength <= int(inRight_.size())) {
            const int64_t first = int64_t(std::llround(readPos)) - seekLength;
            fillStemInput(deck, first, seekLength, preparedFrame, activeFrame, heardPos, rate, seekLength);
            seekStretch(deck, seekLength, rate, activeFrame, true);
            deck.readPos = double(first + seekLength);
            deck.heardPos = heardPos;
            deck.heard.store(deck.trackSecondsAt(heardPos, sampleRate_), std::memory_order_relaxed);
            deck.heldPreparedFrame = preparedFrame;
            deck.heldPrimed = true;
          }
        }
      }
    }
  }
}

int64_t Renderer::firstFrame() const {
  double first = 0;
  for (const Deck& deck : decks_) {
    if (deck.knotTimes.empty()) continue;
    const double latency = deck.transportMode == Deck::TransportMode::kStretch
        ? deck.activeStretch().outputLatency() / double(sampleRate_) : 0.0;
    first = std::min(first, deck.knotTimes.front() / sampleRate_ - deck.preroll - latency);
  }
  return int64_t(std::floor(first * sampleRate_));
}

void Renderer::render(int64_t frame, float* interleaved, int frames) {
  if (frames <= 0 || interleaved == nullptr) return;
  [[maybe_unused]] const vc108::ScopedFtz ftz;
  // No preparation here: the render thread must never allocate or run the seam FIR.
  // Bands are prepared on the control thread (prepareVc108 after decks are bound, and
  // prepareSeamLowBands() at each install/bind site); an unready band falls back to
  // no-duck (seamLowAt returns 0) without allocating.
  if (mixLeft_.empty() || mixRight_.empty()) {
    std::fill(interleaved, interleaved + 2 * frames, 0.f);
    return;
  }
  // Work in preallocated slices; DSP state advances continuously without
  // allocating even when a host callback exceeds the buffer capacity.
  // Club (vc108) renders always slice at 256 frames — the slice size ramped
  // scripts already used — so a host render() in 1024-frame calls and live
  // playback in 256-frame calls (PreparedScript::kRenderChunkFrames) walk
  // renderDeck in the identical 256-frame sequence at identical absolute
  // frames and stay bit-identical. Slicing by the caller's block size made
  // stretch/control updates depend on the caller's chunking (and forced
  // playback to render 1024 frames inside single 480-frame callbacks).
  int offset = 0;
  while (offset < frames) {
    const int chunk = std::min(frames - offset,
        (rampActive_ || vc108Active_) ? 256 : int(mixLeft_.size()));
    std::fill(mixLeft_.begin(), mixLeft_.begin() + chunk, 0.f);
    std::fill(mixRight_.begin(), mixRight_.begin() + chunk, 0.f);
    // AUTOMIX-V2(C): per-deck overlap matching gains for this block (loudness only).
    if (loudnessOn_ && !vc108Active_) loudnessPreBlock(frame + offset, chunk);
    if (rack_) {
      for (auto& deck : rackDeck_) std::fill_n(deck.data(), chunk, vc105::DeckSample{});
    }
    if (vc108Active_ || probeActive_) {
      for (auto& deck : vc108Deck_) std::fill_n(deck.data(), chunk, Vc108DeckSample{});
      if (probeActive_) for (auto& drums : probeDrums_) std::fill_n(drums.data(), chunk, vc108::Stereo{});
    }
    for (Deck& deck : decks_) renderDeck(deck, frame + offset, chunk);
    if (rack_) {
      for (int i = 0; i < chunk; ++i) {
        const auto sample = rack_->tick(rackDeck_[0][i], rackDeck_[1][i], double(frame + offset + i) / sampleRate_);
        if (!rackTrace_.empty()) rackTrace_[i] = rack_->graceTrace;
        mixLeft_[i] = sample.left;
        mixRight_[i] = sample.right;
      }
    }
    if (vc108Active_) mixVc108Returns(frame + offset, chunk);
    // AUTOMIX-V2(C): summed-bus no-dip/no-bump guard, then the true-peak limiter.
    if (loudnessOn_ && !vc108Active_) loudnessGuard(frame + offset, chunk);
    if (vc108Active_) {
      for (int i = 0; i < chunk; ++i) {
        const auto scaled = vc108::Stereo{mixLeft_[i], mixRight_[i]} * (1.f / kClubHeadroom);
        const auto out = externalLimiter_ ? scaled : vc108Limiter_.process(scaled);
        mixLeft_[i] = out.left;
        mixRight_[i] = out.right;
      }
    } else if (rack_ || truePeakExplicit_ || loudnessOn_) limitTruePeak(chunk);
    else limit(chunk);
    for (int i = 0; i < chunk; ++i) {
      interleaved[2 * (offset + i)] = mixLeft_[i];
      interleaved[2 * (offset + i) + 1] = mixRight_[i];
    }
    if (captureCapFrames_ > 0 && !captureRing_.empty()) {
      const auto state = captureState_.load(std::memory_order_acquire);
      if (state == CaptureState::kArmed) {
        const bool freezeRequested = captureFreezeRequested_.load(std::memory_order_acquire);
        int64_t wp = captureWriteFrames_.load(std::memory_order_relaxed);
        if (wp == 0 && captureSessionStartMixFrame_ < 0) {
          captureSessionStartMixFrame_ = frame + offset;
        }
        for (int i = 0; i < chunk; ++i) {
          const size_t idx = static_cast<size_t>(wp % captureCapFrames_) * 2;
          captureRing_[idx] = mixLeft_[i];
          captureRing_[idx + 1] = mixRight_[i];
          ++wp;
        }
        captureWriteFrames_.store(wp, std::memory_order_release);
        if (freezeRequested) {
          // Freeze acknowledgement at safe block boundary: all capture writes for this chunk
          // are complete and published by the captureWriteFrames_ release above. Write snapshot
          // metadata before publishing kFrozen with release so readers observing kFrozen (acquire)
          // see a consistent snapshot description.
          const int64_t totalWritten = wp;
          const int64_t avail = std::min<int64_t>(totalWritten, int64_t(captureCapFrames_));
          captureFrozenTotalWritten_ = totalWritten;
          captureFrozenStartMixFrame_ =
              (avail > 0 && captureSessionStartMixFrame_ >= 0)
                  ? (captureSessionStartMixFrame_ + (totalWritten - avail))
                  : -1;
          captureSnapshotId_ += 1;
          captureState_.store(CaptureState::kFrozen, std::memory_order_release);
        }
      }
      // kFrozen/kDisabled: no ring writes. If renderer stops before acknowledgement, state remains
      // Armed and readers observe Pending/unavailable (no fabricated completion).
    }
    offset += chunk;
  }
}

void Renderer::unmaskForegroundVocal(int64_t frame, int frames) {
  for (int voice = 0; voice < 2; ++voice) {
    const auto& lane = decks_[voice].vocalForeground;
    if (lane.empty()) continue;
    auto& background = vc108Deck_[1 - voice];
    const auto& foreground = vc108Deck_[voice];
    for (int at = 0; at < frames; at += kUnmaskBlock) {
      const int count = std::min(kUnmaskBlock, frames - at);
      const double time = double(frame + at) / sampleRate_;
      float amount = lane.at(time);
      if (amount > 0.f) {
        // A voice still fading in, or already fading out, only claims the room its own fader gives it.
        const float own = decks_[voice].gain.empty() ? 1.f : decks_[voice].gain.at(time);
        const float other = decks_[1 - voice].gain.empty() ? 1.f : decks_[1 - voice].gain.at(time);
        amount *= other > own ? std::max(0.f, own) / other : 1.f;
      }
      for (int i = 0; i < count; ++i) {
        unmaskBg_[0][i] = background[at + i].dry.left;
        unmaskBg_[1][i] = background[at + i].dry.right;
        unmaskFg_[0][i] = foreground[at + i].dry.left;
        unmaskFg_[1][i] = foreground[at + i].dry.right;
      }
      erbUnmask_[1 - voice].process(unmaskBg_[0].data(), unmaskBg_[1].data(), unmaskFg_[0].data(),
          unmaskFg_[1].data(), count, amount);
      for (int i = 0; i < count; ++i) background[at + i].dry = {unmaskBg_[0][i], unmaskBg_[1][i]};
    }
  }
}

void Renderer::mixVc108Returns(int64_t frame, int frames) {
  unmaskForegroundVocal(frame, frames);
  double beat = vc108BeatSec_;
  float downbeat = 0;
  // A low-pass on A under a high-pass on B is one crossover split between two decks: together they carry the
  // power of a single song, so two open faders are not two songs' worth of level and must not be turned down.
  const bool splitSpectrum = vc108Config_.decks[0].filterMode == vc108::FilterMode::LPF24 &&
      vc108Config_.decks[1].filterMode == vc108::FilterMode::HPF;
  const bool automateFaders = !decks_[0].gain.empty() && !decks_[1].gain.empty() && !decks_[0].gracefulVocal &&
      !splitSpectrum;
  const auto& incomingDeck = decks_[1];
  const double beatOne = incomingDeck.knotTimes.empty() ? 0 :
      (incomingDeck.heldStartup ? incomingDeck.activeStartFrame : incomingDeck.knotTimes.front()) / sampleRate_;
  const double gridBeatOne = beatPosAt(beatOne);
  const double outputDelay = double(vc108Limiter_.latencyFrames()) / sampleRate_;
  std::array<double, 2> wetEnd;
  for (int index = 0; index < 2; ++index) {
    const double end = vc108Config_.handoverFrame >= 0 ?
        double(vc108Config_.handoverFrame) / sampleRate_ : decks_[index].stopAt;
    wetEnd[index] = end < 1e15 ? end - outputDelay : kNoRetire;
  }
  float faderScale = 1;
  for (int sample = 0; sample < frames; ++sample) {
    const double time = double(frame + sample) / sampleRate_;
    if (sample % kControlFrames == 0) {
      if (vc108Config_.beatSec == 0) beat = beatDurAt(time);
      const double position = gridTimes_.size() >= 2 ? beatPosAt(time) - gridBeatOne : (time - beatOne) / beat;
      const double barPhase = position - 4 * std::floor(position / 4);
      downbeat = position >= 0 && barPhase * beat < .125 ? 1.f : 0.f;
      if (automateFaders) {
        const float out = decks_[0].gain.at(time), in = decks_[1].gain.at(time);
        faderScale = out > 0.f && in > 0.f ? 1.f / std::max(1.f, std::sqrt(out * out + in * in)) : 1.f;
      }
    }
    const auto& outgoing = vc108Deck_[0][sample];
    const auto& incoming = vc108Deck_[1][sample];
    // rollReference is strictly for tuned loop rolls replacing HPF-removed spectrum.
    const bool rollWash = outgoing.rollReference.peak() > 0;
    const auto reference = ((rollWash ? outgoing.rollReference : outgoing.dry) + incoming.dry) * faderScale;
    vc108::Stereo dry, wet, riserWet;
    const float kick = vc108Kick_.process(incoming.dry).peak();
    const float key = downbeat * std::min(1.f, kick * 32.f);
    wetKick_ = std::max(key, wetKick_ * (1.f - wetKickRelease_));
    for (int index = 0; index < 2; ++index) {
      const auto& config = vc108Config_.decks[index];
      const auto& input = vc108Deck_[index][sample];
      auto& fx = vc108Fx_[index];
      float retire = 0.f;
      vc108::Stereo returns;
      if (config.echoReturn > 0 || config.hallReturn > 0) {
        retire = wetRetireMul(time, wetEnd[index] - kClubWetRetireSeconds, wetEnd[index]);
        if (retire > 0.f) {
          if (config.echoReturn > 0)
            returns = fx.echo.process(input.echoSend, beat * config.echoBeats, config.echoFeedback) * config.echoReturn;
          if (config.hallReturn > 0) {
            const bool freeze = config.hallFreezeFrame >= 0 && frame + sample >= config.hallFreezeFrame;
            returns = returns + fx.hall.process(input.hallSend, freeze, 0, beat) * config.hallReturn;
          }
        }
      }
      const float sendPower = std::max(input.legacySendPower, input.sendPower * retire * retire);
      const float dryGain = sendPower > 0.f ? std::sqrt(1.f - kWetBusCeilingLinear * sendPower) : 1.f;
      dry = dry + input.dry * (dryGain * faderScale);
      wet = wet + input.auxWet + returns * retire;
      riserWet = riserWet + input.riserWet;
    }
    wet = wet * (1.f - kWetKickDuckLinear * wetKick_);
    const auto dot = [](vc108::Stereo a, vc108::Stereo b) { return a.left * b.left + a.right * b.right; };
    const float referencePower = dot(reference, reference);
    wetDryPower_ += (referencePower > wetDryPower_ ? wetFollow_ : wetRelease_) * (referencePower - wetDryPower_);
    wetPower_ += wetFollow_ * (dot(wet, wet) - wetPower_);
    wetCrossPower_ += wetFollow_ * (dot(dry, wet) - wetCrossPower_);
    // Echo/hall wet returns are always capped by kWetBusCeilingLinear unless a tuned
    // loop roll is actively replacing removed dry spectrum. Non-roll synthesized
    // risers are already self-capped at -9 dBFS in ClubRiserImpactUnit and stay
    // protected by the -1 dBTP master limiter without uncapping echo/hall soup.
    const float wetAllowance = rollWash ? 1.f : kWetBusCeilingLinear;
    const float wetCap = wetAllowance * wetDryPower_;
    const float wetGain = wetPower_ > std::max(1e-20f, wetCap) ? std::sqrt(wetCap / wetPower_) : 1.f;
    const float mixPower = wetDryPower_ + wetPower_ * wetGain * wetGain + 2 * std::max(0.f, wetCrossPower_) * wetGain;
    const float mixCap = 1.2589254f * wetDryPower_;
    const float correction = mixPower > std::max(1e-20f, mixCap) ? std::sqrt(mixCap / mixPower) : 1.f;
    const float energyGain = decks_[0].energyGain.empty() ? 1.f : decks_[0].energyGain.at(time);
    const auto output = ((dry + wet * wetGain) * correction + riserWet) * energyGain;
    mixLeft_[sample] = output.left;
    mixRight_[sample] = output.right;
  }
}

std::array<double, AcousticProbeWindow::kStride> AcousticProbeWindow::pack() const {
  return {double(startFrame), double(frameCount), dryRms[0], dryRms[1], vocalRms[0], vocalRms[1],
          subBassRms[0], subBassRms[1], summedSubBassRms, kickOnsetPeak[0], kickOnsetPeak[1],
          kickLagMs, harmonicRoughness, summedLufs, truePeakDbtp, contextFlag};
}

namespace {
constexpr double stereoPower(vc108::Stereo sample) {
  return .5 * (double(sample.left) * sample.left + double(sample.right) * sample.right);
}

class ProbeTaps {
 public:
  explicit ProbeTaps(int rate) : rate_(rate), pitchStride_(std::max(1, rate / 8400)),
      fastCoeff_(vc108::follow(.004, rate)), slowCoeff_(vc108::follow(.036, rate)) {
    for (int index = 0; index < 2; ++index) {
      sub_[index].prepare(rate, 120, vc108::Biquad::Low);
      kick_[index].prepare(rate, 150, vc108::Biquad::Low);
      voiceHigh_[index].prepare(rate, 250, vc108::Biquad::High);
      voiceLow_[index].prepare(rate, 4000, vc108::Biquad::Low);
      pitchedHigh_[index].prepare(rate, 200, vc108::Biquad::High);
      pitchedLow_[index].prepare(rate, 3500, vc108::Biquad::Low);
    }
    for (size_t note = 0; note < frequency_.size(); ++note) {
      frequency_[note] = 440.f * std::exp2(float(int(note) + 55 - 69) / 12.f);
      noteCoeff_[note] = 2.f * std::cos(float(2 * kPi) * frequency_[note] * pitchStride_ / rate);
    }
  }

  void tick(AcousticProbeWindow& window, int offset, const std::array<vc108::Stereo, 2>& dry,
            const std::array<vc108::Stereo, 2>& vocal, const std::array<bool, 2>& isolated,
            const std::array<vc108::Stereo, 2>& kickSource) {
    const int bin = std::min(100, offset * 1000 / rate_);
    const bool pitched = window.contextFlag == 0 && offset % pitchStride_ == 0;
    const float hann = pitched ? .5f - .5f * std::cos(float(2 * kPi) * offset / window.frameCount) : 0.f;
    std::array<double, 2> power{};
    for (int index = 0; index < 2; ++index) {
      window.dryRms[index] += stereoPower(dry[index]);
      const auto guide = voiceLow_[index].process(voiceHigh_[index].process(dry[index])) * .35f;
      window.vocalRms[index] += stereoPower(isolated[index] ? vocal[index] : guide);
      window.subBassRms[index] += stereoPower(sub_[index].process(dry[index]));
      const float level = kick_[index].process(kickSource[index]).peak();
      fast_[index] += fastCoeff_ * (level - fast_[index]);
      slow_[index] += slowCoeff_ * (level - slow_[index]);
      const float onset = std::max(0.f, fast_[index] - slow_[index]);
      window.kickOnsetPeak[index] = std::max(window.kickOnsetPeak[index], double(onset));
      onsets_[index][bin] = std::max(onsets_[index][bin], onset);
      const auto mid = pitchedLow_[index].process(pitchedHigh_[index].process(dry[index]));
      if (pitched) {
        power[index] = stereoPower(mid);
        const auto tapered = mid * hann;
        for (size_t note = 0; note < frequency_.size(); ++note) {
          const auto next = tapered + previous_[index][note] * noteCoeff_[note] - older_[index][note];
          older_[index][note] = previous_[index][note];
          previous_[index][note] = next;
        }
      }
    }
    pitchedEnergy_[0] += power[0];
    pitchedEnergy_[1] += power[1];
    overlapEnergy_ += std::min(power[0], power[1]);
  }

  void finish(AcousticProbeWindow& window) {
    for (auto* lane : {&window.dryRms, &window.vocalRms, &window.subBassRms})
      for (double& value : *lane) value = std::sqrt(value / window.frameCount);
    if (window.contextFlag == 0) {
      window.kickLagMs = kickLag(window);
      window.harmonicRoughness = roughness(window);
    }
    onsets_ = {};
    previous_ = older_ = {};
    pitchedEnergy_ = {};
    overlapEnergy_ = 0;
  }

 private:
  double kickLag(const AcousticProbeWindow& window) const {
    if (std::min(window.kickOnsetPeak[0], window.kickOnsetPeak[1]) < .001) return NAN;
    const int bins = std::min(101, (window.frameCount * 1000 + rate_ - 1) / rate_);
    // A decaying bass tail is not a new kick. Correlating two partial tails in
    // a 100ms window drove the best match to +/-33ms even on locked sources.
    // Require a complete local attack on each deck before comparing its lag.
    for (const auto& onset : onsets_) {
      const auto peak = std::max_element(onset.begin(), onset.begin() + bins);
      if (peak == onset.begin() || peak + 1 == onset.begin() + bins ||
          *peak <= 1.25f * std::max(onset.front(), onset[bins - 1])) return NAN;
    }
    const int radius = std::min(35, bins / 3);
    float best = .35f;
    double lag = NAN;
    for (int shift = -radius; shift <= radius; ++shift) {
      float sumA = 0, sumB = 0, sumAA = 0, sumBB = 0, sumAB = 0;
      const int first = std::max(0, -shift), last = std::min(bins, bins - shift);
      for (int index = first; index < last; ++index) {
        const float a = onsets_[0][index], b = onsets_[1][index + shift];
        sumA += a; sumB += b;
        sumAA += a * a; sumBB += b * b; sumAB += a * b;
      }
      const float invCount = 1.f / (last - first);
      const float variance = (sumAA - sumA * sumA * invCount) * (sumBB - sumB * sumB * invCount);
      if (variance < 1e-12f) continue;
      const float correlation = (sumAB - sumA * sumB * invCount) / std::sqrt(variance);
      if (correlation > best || (correlation == best && std::abs(shift) < std::abs(lag))) {
        best = correlation;
        lag = shift;
      }
    }
    return lag;
  }

  double roughness(const AcousticProbeWindow& window) const {
    const double sharedEnergy = std::min(pitchedEnergy_[0], pitchedEnergy_[1]);
    if (sharedEnergy < 1e-7 * window.frameCount / pitchStride_ || overlapEnergy_ < .15 * sharedEnergy) return 0;
    constexpr size_t kPeaks = 6;
    struct Peak { float hz = 0, weight = 0; };
    std::array<std::array<Peak, kPeaks>, 2> peaks{};
    for (int index = 0; index < 2; ++index) {
      std::array<float, kNotes> energy{};
      for (size_t note = 0; note < kNotes; ++note) {
        const auto curr = previous_[index][note], old = older_[index][note];
        energy[note] = float(std::max(0., stereoPower(curr) + stereoPower(old) - .5 * noteCoeff_[note] *
            (double(curr.left) * old.left + double(curr.right) * old.right)));
      }
      const float maximum = *std::max_element(energy.begin(), energy.end());
      if (maximum < .01 * pitchedEnergy_[index] * window.frameCount / pitchStride_) return 0;
      for (size_t note = 0; note < kNotes; ++note) {
        if (energy[note] < .015f * maximum ||
            (note > 0 && energy[note] <= energy[note - 1]) ||
            (note + 1 < kNotes && energy[note] < energy[note + 1])) continue;
        Peak peak{frequency_[note], std::sqrt(energy[note])};
        for (auto& slot : peaks[index]) if (peak.weight > slot.weight) std::swap(peak, slot);
      }
    }
    double weighted = 0, weightSum = 0;
    for (const auto& outgoing : peaks[0]) for (const auto& incoming : peaks[1]) {
      if (outgoing.weight == 0 || incoming.weight == 0) continue;
      const double spacing = .24 * std::abs(outgoing.hz - incoming.hz) / (19 + .021 * std::min(outgoing.hz, incoming.hz));
      const double weight = double(outgoing.weight) * incoming.weight;
      weighted += weight * (std::exp(-3.5 * spacing) - std::exp(-5.75 * spacing)) / .1808;
      weightSum += weight;
    }
    return weightSum > 0 ? std::clamp(weighted / weightSum, 0., 1.) : 0.;
  }

  static constexpr size_t kNotes = 50;
  int rate_, pitchStride_;
  float fastCoeff_, slowCoeff_;
  std::array<vc108::Biquad, 2> sub_, kick_, voiceHigh_, voiceLow_, pitchedHigh_, pitchedLow_;
  std::array<float, 2> fast_{}, slow_{};
  std::array<std::array<float, 101>, 2> onsets_{};
  std::array<float, kNotes> frequency_{}, noteCoeff_{};
  std::array<std::array<vc108::Stereo, kNotes>, 2> previous_{}, older_{};
  std::array<double, 2> pitchedEnergy_{};
  double overlapEnergy_ = 0;
};
}  // namespace

std::vector<AcousticProbeWindow> Renderer::renderAcousticProbe(int64_t startFrame, int64_t frameCount) {
  constexpr int64_t maxFrame = int64_t{1} << 48;
  const int64_t maxDuration = int64_t(sampleRate_) * 180;
  if (sampleRate_ < 8000 || startFrame < -maxFrame || startFrame > maxFrame ||
      frameCount <= 0 || frameCount > maxDuration || startFrame + frameCount <= 0) return {};
  int64_t endFrame = startFrame + frameCount;
  const int64_t contextFrames = std::llround(3.2 * sampleRate_);
  // Probe time zero is the mix boundary, not the beginning of the source.
  // Negative context windows read the decoded outgoing pre-roll below.
  // In live playback setFadeOut(IN, handoverTrackSec) retires the native deck
  // once the external player takes over. The probe has no external player and
  // extends past handover to measure recovery and the first solo bar.
  const bool suspendInHandoverFade =
      vc108Config_.unified && vc108Config_.handoverFrame >= 0 && decks_[1].runOn;
  const double savedInFadeOut = suspendInHandoverFade
      ? decks_[1].fadeOutAt.exchange(-1.0, std::memory_order_relaxed) : -1.0;
  const auto resetProbe = [this, suspendInHandoverFade, savedInFadeOut](bool*) {
    if (suspendInHandoverFade) decks_[1].fadeOutAt.store(savedInFadeOut, std::memory_order_relaxed);
    probeActive_ = false;
    reset();
  };
  std::unique_ptr<bool, decltype(resetProbe)> scope(&probeActive_, resetProbe);
  probeActive_ = true;
  prepare();
  auto referenceEdge = [&](int index, int64_t edge) {
    const auto& deck = decks_[index];
    double anchor = deck.playbackPosition(edge);
    if (!deck.knotTimes.empty() && edge > deck.knotTimes.back()) {
      const double rate = deck.runOn ? 1 : std::clamp(deck.knotRate(deck.knotTimes.back()), .85, 1.15);
      anchor += (edge - deck.knotTimes.back()) * rate;
    }
    const int64_t position = int64_t(std::llround(anchor));
    return deck.sampleAt(position);
  };
  // Inspect the actual compiled landing, tempo/pitch run-on and trim recovery,
  // not only overlapDuration. Reuse decoded PCM; never allocate a tail or render
  // an unbounded song. The first solo bar after recovery is part of the probe.
  if (vc108Config_.unified && vc108Config_.handoverFrame >= 0 && startFrame == 0) {
    const auto& incoming = decks_[1];
    const double recovery = vc108Config_.deckBAutoTrimDb == 0 ? 0 :
        (vc108Config_.postHandoverTrimGlideSec > 0 ? vc108Config_.postHandoverTrimGlideSec : 32 * vc108BeatSec_);
    const int64_t wanted = std::llround(sampleRate_ * (std::max(clubHandoverSec(), clubTrimStartSec() + recovery) + 4 * vc108BeatSec_));
    const int64_t last = incoming.knotTimes.empty() ? endFrame : std::llround(incoming.knotTimes.back());
    const int64_t available = last + std::max<int64_t>(0,
        int64_t(incoming.frames()) - referenceEdge(1, last));
    const int64_t stop = int64_t(std::min(incoming.stopAt * sampleRate_, double(maxFrame)));
    const int64_t bounded = std::min({wanted, available, stop, int64_t(sampleRate_) * 180});
    endFrame = std::max(endFrame, bounded);
  }
  // Reference evidence must contain decoded source, never zero-filled absent
  // pre-roll/tail. A short actual reference remains explicit; missing context
  // produces no reference windows and therefore cannot pass native verification.
  const int64_t outFrames = int64_t(decks_[0].frames());
  const int64_t outEdge = referenceEdge(0, startFrame);
  const int64_t preFrames = outEdge >= 0 && outEdge <= outFrames ? std::min(outEdge, contextFrames) : 0;
  const int64_t preStart = startFrame - preFrames;
  const int64_t inFrames = int64_t(decks_[1].frames());
  const int64_t inEdge = referenceEdge(1, endFrame);
  const int64_t postFrames = inEdge >= 0 && inEdge < inFrames ? std::min(inFrames - inEdge, contextFrames) : 0;
  const int64_t first = std::min(startFrame, firstFrame());
  if (endFrame - first > maxDuration) return {};
  const int windowFrames = std::max(1, int(std::lround(.1 * sampleRate_)));
  std::vector<AcousticProbeWindow> windows;
  auto addWindows = [&](int64_t begin, int64_t end, int context) {
    for (int64_t frame = begin; frame < end; frame += windowFrames) {
      auto& window = windows.emplace_back();
      window.startFrame = frame;
      window.frameCount = int(std::min<int64_t>(windowFrames, end - frame));
      window.contextFlag = context;
      window.summedLufs = window.truePeakDbtp = 0;
    }
  };
  addWindows(preStart, startFrame, -1);
  const size_t mixOffset = windows.size();
  addWindows(startFrame, endFrame, 0);
  const size_t postOffset = windows.size();
  addWindows(endFrame, endFrame + postFrames, 1);
  struct MasterProbe {
    v2::KWeighting weighting;
    vc108::Biquad sub;
    vc108::TruePeakDetector peak;
    explicit MasterProbe(int rate) {
      weighting.setup(rate);
      sub.prepare(rate, 120, vc108::Biquad::Low);
      peak.prepare();
    }
    void tick(vc108::Stereo output, AcousticProbeWindow* now, AcousticProbeWindow* alignedPeak) {
      const double left = weighting.tick(0, output.left), right = weighting.tick(1, output.right);
      const auto bass = sub.process(output);
      if (now) {
        now->summedLufs += left * left + right * right;
        now->summedSubBassRms += stereoPower(bass);
      }
      const auto value = peak.process(output);
      if (alignedPeak) alignedPeak->truePeakDbtp = std::max(alignedPeak->truePeakDbtp, double(value));
    }
  };
  auto windowAt = [&](int64_t frame) -> AcousticProbeWindow* {
    return frame >= startFrame && frame < endFrame ?
        &windows[mixOffset + size_t((frame - startFrame) / windowFrames)] : nullptr;
  };
  ProbeTaps taps(sampleRate_);
  MasterProbe master(sampleRate_);
  const int latency = limiterLatencyFrames();
  constexpr int block = 256;
  std::array<float, 2 * block> pcm{};
  const int64_t renderEnd = endFrame + latency + vc108::TruePeakDetector::kDelay;
  for (int64_t frame = first; frame < renderEnd;) {
    const int count = int(std::min<int64_t>(block, renderEnd - frame));
    render(frame, pcm.data(), count);
    for (int sample = 0; sample < count; ++sample) {
      const int64_t now = frame + sample;
      if (auto* window = windowAt(now)) {
        const auto& outgoing = vc108Deck_[0][sample];
        const auto& incoming = vc108Deck_[1][sample];
        const float energyGain = decks_[0].energyGain.empty() ? 1.f : decks_[0].energyGain.at(double(now) / sampleRate_);
        const float makeup = (vc108Active_ ? 1.f / kClubHeadroom : 1.f) * energyGain;
        const int offset = int(now - window->startFrame);
        taps.tick(*window, offset, {outgoing.dry * makeup, incoming.dry * makeup},
            {outgoing.vocal * makeup, incoming.vocal * makeup},
            {decks_[0].v2.stemsOn && decks_[0].v2.stemHas[0], decks_[1].v2.stemsOn && decks_[1].v2.stemHas[0]},
            {probeDrums_[0][sample], probeDrums_[1][sample]});
        if (offset + 1 == window->frameCount) taps.finish(*window);
      }
      const vc108::Stereo output{pcm[2 * sample], pcm[2 * sample + 1]};
      if (!std::isfinite(output.left) || !std::isfinite(output.right)) {
        // Preserve a measured PCM fault instead of disguising it as NO_PROBE.
        if (auto* failed = windowAt(std::clamp(now - latency, startFrame, endFrame - 1))) {
          failed->summedLufs = failed->truePeakDbtp = NAN;
          return {*failed};
        }
        return {};
      }
      master.tick(output, windowAt(now - latency), windowAt(now - latency - vc108::TruePeakDetector::kDelay));
    }
    frame += count;
  }
  auto baseline = [&](int index, size_t begin, size_t end, int64_t edge) {
    if (begin == end) return;
    const auto& deck = decks_[index];
    const int64_t trackEdge = referenceEdge(index, edge);
    const int64_t firstFrame = windows[begin].startFrame;
    const auto& last = windows[end - 1];
    const int64_t endFrame = last.startFrame + last.frameCount;
    auto at = [&](int64_t time) -> AcousticProbeWindow* {
      return time >= firstFrame && time < endFrame ? &windows[begin + size_t((time - firstFrame) / windowFrames)] : nullptr;
    };
    ProbeTaps local(sampleRate_);
    MasterProbe masterLocal(sampleRate_);
    for (int64_t frame = firstFrame; frame < endFrame + vc108::TruePeakDetector::kDelay; ++frame) {
      const auto position = trackEdge + (frame - edge);
      std::array<vc108::Stereo, 2> dry{}, vocal{};
      std::array<bool, 2> stem{};
      if (trackEdge >= 0 && position >= 0 && position < int64_t(deck.frames())) {
        dry[index] = {deck.sample(position, 0), deck.sample(position, 1)};
        stem[index] = deck.v2.stemsOn && deck.v2.stemHas[0];
        if (stem[index]) vocal[index] = deck.stemAt(0, position);
      }
      auto* window = at(frame);
      if (window) {
        const int offset = int(frame - window->startFrame);
        local.tick(*window, offset, dry, vocal, stem, dry);
        if (offset + 1 == window->frameCount) local.finish(*window);
      }
      masterLocal.tick(dry[index], window, at(frame - vc108::TruePeakDetector::kDelay));
    }
  };
  baseline(0, 0, mixOffset, startFrame);
  baseline(1, postOffset, windows.size(), endFrame);
  // Additional rows preserve the 16-double JNI ABI and existing master/context
  // indices. Flags 2/3 are untrimmed, full-band A/B references from the SAME
  // frozen source positions as each master window (including loops/run-on).
  // They are controls, not master PCM or future-source loudness baselines.
  if (vc108Config_.unified) for (int index = 0; index < 2; ++index) {
    const auto& deck = decks_[index];
    v2::KWeighting weighting;
    weighting.setup(sampleRate_);
    const size_t offset = windows.size();
    addWindows(startFrame, endFrame, 2 + index);
    for (size_t i = mixOffset; i < postOffset; ++i) {
      auto& reference = windows[offset + i - mixOffset];
      bool complete = true;
      double power = 0;
      for (int n = 0; n < reference.frameCount; ++n) {
        const int64_t position = referenceEdge(index, reference.startFrame + n);
        vc108::Stereo raw{};
        if (position >= 0 && position < int64_t(deck.frames()))
          raw = vc108::Stereo{deck.sample(position, 0), deck.sample(position, 1)} * deck.level;
        else complete = false;
        const double left = weighting.tick(0, raw.left), right = weighting.tick(1, raw.right);
        reference.summedLufs += left * left + right * right;
        power += stereoPower(raw);
      }
      reference.dryRms[index] = std::sqrt(power / reference.frameCount);
      // Missing decoded source is unavailable evidence, never measured silence.
      if (!complete) reference.contextFlag = 4;
    }
  }
  std::array<double, 2> strongestAttack{};
  for (size_t i = mixOffset; i < postOffset; ++i)
    for (int deck = 0; deck < 2; ++deck)
      strongestAttack[deck] = std::max(strongestAttack[deck], windows[i].kickOnsetPeak[deck]);
  for (auto& window : windows) {
    // A dry full mix includes pitched bass motion between kicks. Correlating
    // those weak ripples measures note phase rather than attack coincidence.
    // Keep only observed attacks in the upper half of BOTH measured ranges;
    // a real shifted kick retains its measured lag, including gate failures.
    if (window.contextFlag == 0 &&
        (window.kickOnsetPeak[0] < .5 * strongestAttack[0] ||
         window.kickOnsetPeak[1] < .5 * strongestAttack[1])) window.kickLagMs = NAN;
    window.summedSubBassRms = std::sqrt(window.summedSubBassRms / window.frameCount);
    window.summedLufs = v2::LoudnessMeter::lufs(window.summedLufs / window.frameCount);
    window.truePeakDbtp = 20 * std::log10(std::max(1e-6, window.truePeakDbtp));
  }
  return windows;
}

float Renderer::transportPitchAt(int index, double frame) const {
  if (rack_) return rack_->config.pitchAt(index, frame / sampleRate_);
  const float pitch = vc108Config_.decks[index].pitchSemitones;
  if (index != 1 || pitch == 0.f || vc108Config_.dryReleaseFrame < 0 ||
      vc108Config_.handoverFrame <= vc108Config_.dryReleaseFrame) return pitch;
  const double release = double(vc108Config_.dryReleaseFrame);
  const double handover = double(vc108Config_.handoverFrame);
  const double nativeLead = std::min(.08 * sampleRate_, .25 * (handover - release));
  return pitch * (1.f - vc105::smooth(frame, release, handover - nativeLead));
}

void Renderer::seekStretch(Deck& deck, int length, double rate, double frame, bool held) {
  float* input[] = {inLeft_.data(), inRight_.data()};
  deck.stretch.setTransposeSemitones(transportPitchAt(int(&deck - decks_), frame));
  if (held) deck.stretch.outputSeek(input, length);
  else {
    deck.stretch.reset();
    deck.stretch.seek(input, length, rate);
  }
}

void Renderer::renderDeck(Deck& deck, int64_t frame, int frames) {
  if (deck.finished || frames <= 0) return;
  const double sr = sampleRate_;
  const double blockStart = frame / sr;
  const auto index = &deck - decks_;
  const auto& club = vc108Config_.decks[index];
  auto& clubFx = vc108Fx_[index];
  const int64_t clubBeatFrames = std::max<int64_t>(1,
      int64_t(std::llround(vc108BeatSec_ * double(sampleRate_))));
  const double vocalFadeStart = double(vc108Config_.vocalReleaseEndFrame) / sr;
  constexpr double vocalFadeSeconds = .450;
  const double vocalFadeEnd = vocalFadeStart + vocalFadeSeconds;
  const double stopAt = deck.gracefulVocal ? std::max(deck.stopAt, vocalFadeEnd) : deck.stopAt;
  if (blockStart >= stopAt) {
    // Graceful-exit gate (djmix11): the outgoing may only go silent at
    // stopAt once its gain is already below -60 dB. The plan's lane and
    // region are built so this can never trip; a violation is recorded to
    // telemetry as proof the guarantee held or broke.
    if (!deck.gain.empty() && deck.gain.at(blockStart) > 0.001f) {
      // A completed physical fade is silent even when the canonical gain lane stays neutral.
      const double fadeAt = deck.fadeOutAt.load(std::memory_order_relaxed);
      const bool fadeComplete = fadeAt >= 0.0 && deck.heardPos >= fadeAt + kFadeSeconds * sr;
      // Completed physical fade, vinyl brake / tape-stop / spinback, or beat-1 loop-roll stop.
      const bool gracefulComplete = rack_ && &deck == decks_ && rack_->config.grace.enabled() &&
          blockStart >= rack_->config.grace.dryEnd();
      if (!gracefulComplete && !deck.gracefulVocal && !(deck.v2.brake.enabled && deck.v2.brake.done) &&
          !fadeComplete &&
          !(deck.rollFxActive && deck.rollStopOnDownbeat && blockStart >= deck.rollReleaseMixSec)) {
        exitGateViolations_.fetch_add(1, std::memory_order_relaxed);
      }
    }
    deck.finished = true;
    return;
  }
  const bool directTransport = deck.transportMode != Deck::TransportMode::kStretch;
  const double inLatency = directTransport ? 0.0 : deck.activeStretch().inputLatency();
  const double outLatency = directTransport ? 0.0 : deck.activeStretch().outputLatency();
  const double frameStart = double(frame);
  const double frameEnd = double(frame + frames);
  // djmix18: hold silent with readPos synchronized until the first advancing
  // knot (e.g., incomingHoldSec > 0), never calling stretch.process(0, frames).
  if (!deck.started && frameEnd <= deck.activeStartFrame) {
    if (!deck.heldPrimed) {
      const double initPos = deck.knotPositions.empty() ? 0.0 : deck.knotPositions.front();
      deck.heardPos = initPos;
      deck.readPos = initPos;
      deck.heard.store(deck.trackSecondsAt(initPos, sr), std::memory_order_relaxed);
    }
    return;
  }
  const int silentFrames = (!deck.started && frameStart < deck.activeStartFrame && frames > 1)
      ? std::clamp(int(std::floor(deck.activeStartFrame - frameStart)), 0, std::max(0, frames - 1))
      : 0;
  const int activeFrames = frames - silentFrames;
  const double activeFrameStart = frameStart + double(silentFrames);
  const int deckSeam = deck.clubMicroSeam ? microLoopSeamSamples(sr, deck.microSeamMs)
                                          : loopSeamSamples(sr, deck.loopSeamMs);
  if (!deck.started) {
    if (deck.heldStartup && (!std::isfinite(deck.activeStartFrame) ||
        !std::isfinite(activeFrameStart))) {
      deck.started = true;
      return;
    }
    const bool exactHeldStart = deck.heldStartup &&
        activeFrameStart == std::floor(deck.activeStartFrame);
    const bool exactPreparedStart = exactHeldStart && deck.heldPrimed &&
        activeFrameStart == double(deck.heldPreparedFrame);
    const double rateSampleAt = std::max(activeFrameStart, deck.activeStartFrame + 1.0);
    const double rawRate = deck.playbackRate(rateSampleAt);
    if (deck.heldStartup && (!std::isfinite(rateSampleAt) || !std::isfinite(rawRate))) {
      deck.started = true;
      return;
    }
    const double rate = std::clamp(rawRate, 0.75, 1.35);
    if (directTransport) {
      deck.heardPos = deck.playbackPosition(activeFrameStart);
      deck.readPos = deck.heardPos;
    } else if (!exactPreparedStart) {
      deck.heardPos = deck.playbackPosition(activeFrameStart);
      deck.readPos = deck.heardPos + inLatency + rate * outLatency;
      if (deck.heldStartup && (!std::isfinite(deck.heardPos) || !std::isfinite(deck.readPos) ||
          std::abs(deck.readPos) >= double(std::numeric_limits<int64_t>::max() / 2))) {
        deck.started = true;
        return;
      }
    }
    const int seekLength = (directTransport || exactPreparedStart) ? 0 : (deck.heldStartup
        ? deck.activeStretch().outputSeekLength(rate)
        : deck.activeStretch().seekLength());
    if (!exactPreparedStart && (int(inLeft_.size()) < seekLength || int(inRight_.size()) < seekLength)) {
      deck.started = true; // never retry a resize on the audio thread
      return;
    }
    if (!directTransport && !exactPreparedStart) {
      const int64_t first = int64_t(std::llround(deck.readPos)) - seekLength;
      fillStemInput(deck, first, seekLength, frame + silentFrames, activeFrameStart, deck.heardPos, rate, seekLength);
      seekStretch(deck, seekLength, rate, activeFrameStart, deck.heldStartup);
      deck.readPos = double(first + seekLength);
    }
    deck.started = true;
  }

  if (int(outLeft_.size()) < frames || int(outRight_.size()) < frames) return;
  for (int i = 0; i < silentFrames; ++i) {
    outLeft_[i] = 0.f;
    outRight_[i] = 0.f;
  }
  // Where the block must end, heard: on the knots, or (past the last one) at
  // rate 1 (incoming run-on) or extrapolated steady tail rate [0.85, 1.15]
  // during exitTailSeconds / echoHold.
  double heardEnd;
  double rateEnd;
  const double lastKnot = deck.knotTimes.back();
  if (frameEnd <= lastKnot) {
    heardEnd = deck.playbackPosition(frameEnd);
    rateEnd = deck.playbackRate(frameEnd - 1);
  } else if (deck.runOn) {
    const double from = std::max(activeFrameStart, lastKnot);
    const double base = activeFrameStart < lastKnot ? deck.knotPositions.back() : deck.heardPos;
    heardEnd = base + (frameEnd - from);
    rateEnd = 1.0;
  } else {
    const double tailRate = std::clamp(deck.knotRate(lastKnot), 0.85, 1.15);
    const double from = std::max(activeFrameStart, lastKnot);
    const double base = activeFrameStart < lastKnot ? deck.knotPositions.back() : deck.heardPos;
    heardEnd = base + (frameEnd - from) * tailRate;
    rateEnd = tailRate;
  }
  {
    const double advance = heardEnd - deck.heardPos;
    const double maxAdvance = double(activeFrames) * 1.35;
    if (advance > maxAdvance) heardEnd = deck.heardPos + maxAdvance;
    if (advance < 0.0) heardEnd = deck.heardPos;
  }

  // Tightening loop roll: effective loop length from the mix clock (1 -> 1/2 -> 1/4 -> 1/8 -> 1/16).
  deck.effectiveLoopEnd = -1;
  if (!deck.clubRoll && deck.loopRoll && deck.loopEnd > deck.loopStart && deck.rollBeatSec > 1e-6) {
    const double blockMixSec = double(frame) / sr;
    if (blockMixSec >= deck.rollStartMixSec && blockMixSec < deck.rollReleaseMixSec) {
      const double beatsInto = (blockMixSec - deck.rollStartMixSec) / deck.rollBeatSec;
      const double loopBeats = rollLoopBeatsNative(beatsInto, deck.rollTotalBeats, deck.rollScheduleBeats);
      const double effSamples = loopBeats * deck.rollBeatSec * sr;
      deck.effectiveLoopEnd = deck.loopStart + int64_t(std::llround(effSamples));
      if (deck.effectiveLoopEnd > int64_t(deck.frames()) && deck.effectiveLoopEnd > deck.loopEnd) {
        deck.effectiveLoopEnd = deck.loopEnd;
      }
      if (deck.effectiveLoopEnd <= deck.loopStart) deck.effectiveLoopEnd = -1;
    }
  }

  auto evalBrakeP = [&](double tMix) -> double {
    if (!deck.v2.brake.enabled) return 0.0;
    double p = 0.0;
    if (!deck.v2.brakeProgress.empty()) {
      p = deck.v2.brakeProgress.at(tMix);
    } else {
      p = (tMix - deck.v2.brake.startSec) / deck.v2.brake.lengthSec;
    }
    return (std::isfinite(p) && p > 0.0) ? p : 0.0;
  };

  bool brakeEngagedInBlock = false;
  int firstBrakeSample = frames;
  bool needStretch = true;
  if (deck.v2.brake.enabled && !deck.gracefulVocal) {
    const double pBlockEnd = evalBrakeP(frameEnd / sr);
    if (deck.v2.brake.done) {
      needStretch = false;
      std::fill(outLeft_.begin() + silentFrames, outLeft_.begin() + frames, 0.f);
      std::fill(outRight_.begin() + silentFrames, outRight_.begin() + frames, 0.f);
      heardEnd = deck.heardPos;
    } else if (deck.v2.brake.active || pBlockEnd > 0.0) {
      brakeEngagedInBlock = true;
      if (deck.v2.brake.active) {
        firstBrakeSample = silentFrames;
      } else {
        for (int n = silentFrames; n < frames; ++n) {
          if (evalBrakeP(double(frame + n) / sr) > 0.0) {
            firstBrakeSample = n;
            break;
          }
        }
        if (firstBrakeSample < frames) {
          const double frac0 = activeFrames > 0
              ? double(std::max(0, firstBrakeSample - silentFrames)) / double(activeFrames)
              : 0.0;
          deck.v2.brake.active = true;
          deck.v2.brake.handoffSamples = 0;
          deck.v2.brake.handoffTotal = std::clamp(int(std::lround(0.020 * sr)), 64, 1536);
          deck.v2.brake.readCursor = deck.heardPos + (heardEnd - deck.heardPos) * frac0;
        }
      }
      needStretch = (deck.v2.brake.handoffSamples < deck.v2.brake.handoffTotal) ||
                    (firstBrakeSample > silentFrames);
    }
  }

  auto renderDirectBlock = [&](std::vector<float>& dstL, std::vector<float>& dstR, int startSample) -> bool {
    if (deck.knotTimes.empty()) return false;
    const double last = deck.knotTimes.back();
    const double tailRate = deck.runOn ? 1.0 : std::clamp(deck.knotRate(last), 0.85, 1.15);
    const auto positionAt = [&](double mixFrame) {
      return mixFrame <= last ? deck.playbackPosition(mixFrame)
          : deck.knotPositions.back() + (mixFrame - last) * tailRate;
    };
    const double firstPosition = positionAt(frame + startSample);
    const int64_t from = int64_t(std::floor(firstPosition)) - 1;
    const int count = int(std::ceil(positionAt(frame + frames - 1))) - from + 3;
    if (count <= 0 || count > int(inLeft_.size()) || count > int(inRight_.size())) return false;
    const double rate = std::clamp(deck.playbackRate(frame + startSample), .75, 1.35);
    // Premix once, using the same stem, trim, split-vocal and unmask processing
    // as the stretcher, then interpolate that prepared signal without FFT delay.
    fillStemInput(deck, from, count, frame + startSample, frame + startSample,
        firstPosition, rate, count, true);
    for (int n = startSample; n < frames; ++n) {
      const double at = positionAt(frame + n) - from;
      const int base = std::clamp(int(std::floor(at)), 1, count - 3);
      const float mu = float(at - base);
      const auto cubic = [&](const std::vector<float>& input) {
        const float y0 = input[base - 1], y1 = input[base], y2 = input[base + 1], y3 = input[base + 2];
        return (((.5f * (y3 - y0) + 1.5f * (y1 - y2)) * mu +
            (y0 - 2.5f * y1 + 2.f * y2 - .5f * y3)) * mu + .5f * (y2 - y0)) * mu + y1;
      };
      dstL[n] = cubic(inLeft_);
      dstR[n] = cubic(inRight_);
    }
    return true;
  };

  // Once a genuinely stretched Deck B passes dryReleaseFrame and returns to unity
  // rate + zero pitch on its solo run-on, crossfade smoothly back to direct dry
  // playback so accumulated phase-vocoder polarity drift never reaches handover.
  bool releaseToDry = false;
  if (needStretch && !directTransport && index == 1 && deck.runOn &&
      vc108Config_.dryReleaseFrame >= 0 && frame + silentFrames >= vc108Config_.dryReleaseFrame &&
      deck.loopEnd <= deck.loopStart && !deck.loopRoll && !brakeEngagedInBlock &&
      !deck.v2.brake.active && !deck.knotTimes.empty()) {
    const float pitchMid = transportPitchAt(int(index), frame + .5 * frames);
    const double rStart = deck.playbackRate(frame + silentFrames);
    if (std::abs(pitchMid) < 1e-3f && std::abs(rStart - 1.0) <= 1e-4 &&
        std::abs(rateEnd - 1.0) <= 1e-4) {
      if (!deck.dryReleased) {
        deck.dryReleased = true;
        deck.dryReleaseFadePos = 0;
        deck.dryReleaseFadeTotal = std::clamp(int(std::lround(0.024 * sr)), 64, 2048);
      }
      releaseToDry = true;
    } else if (deck.dryReleased) {
      releaseToDry = false;
    }
  }

  if (needStretch && (directTransport || (releaseToDry && deck.dryReleaseFadePos >= deck.dryReleaseFadeTotal))) {
    renderDirectBlock(outLeft_, outRight_, silentFrames);
  } else if (needStretch) {
    const double inputEnd = deck.inputEnd();
    const bool loopsForever = inputEnd > 1e15;
    const int64_t readFrom = int64_t(std::floor(deck.readPos));
    const int minInput = std::max(1, int(std::floor(double(activeFrames) * 0.75)));
    const int maxInput = std::max(minInput, int(std::ceil(double(activeFrames) * 1.35)));
    const bool rolling = deck.clubRoll && frameStart / sr < deck.rollReleaseMixSec;
    const int64_t remaining = loopsForever || rolling ? int64_t(maxInput) :
        std::max<int64_t>(0, int64_t(std::ceil(inputEnd)) - readFrom);

    const double readEnd = heardEnd + inLatency + (deck.approachRamp.enabled() || !deck.knotRateCurves.empty() ?
        deck.playbackReadLead(frameEnd, outLatency) : rateEnd * outLatency);
    int inputSamples = int(std::floor(readEnd - deck.readPos));
    inputSamples = std::clamp(inputSamples, minInput, maxInput);
    const int available = int(std::min<int64_t>(inputSamples, remaining));
    if (int(inLeft_.size()) < inputSamples || int(inRight_.size()) < inputSamples) return;
    fillStemInput(deck, readFrom, inputSamples, frame + silentFrames, frameEnd, heardEnd, rateEnd, available);
    deck.readPos += double(inputSamples);

    float* input[2] = {inLeft_.data(), inRight_.data()};
    float* output[2] = {outLeft_.data() + silentFrames, outRight_.data() + silentFrames};
    if (rack_ || vc108Config_.decks[index].pitchSemitones != 0.f)
      deck.stretch.setTransposeSemitones(transportPitchAt(int(index), frame + .5 * frames));
    deck.stretch.process(input, inputSamples, output, activeFrames);

    if (releaseToDry && deck.dryReleaseFadePos < deck.dryReleaseFadeTotal &&
        frames <= int(dryBlendL_.size()) && frames <= int(dryBlendR_.size())) {
      // Crossfade stretch output -> direct dry playback over 24 ms using preallocated buffers.
      // inLeft_/inRight_ are free after stretch.process() completes.
      std::copy(outLeft_.begin() + silentFrames, outLeft_.begin() + frames, dryBlendL_.begin() + silentFrames);
      std::copy(outRight_.begin() + silentFrames, outRight_.begin() + frames, dryBlendR_.begin() + silentFrames);
      if (renderDirectBlock(outLeft_, outRight_, silentFrames)) {
        for (int n = silentFrames; n < frames; ++n) {
          if (deck.dryReleaseFadePos < deck.dryReleaseFadeTotal) {
            const float w = 0.5f - 0.5f * std::cos(float(kPi) * float(deck.dryReleaseFadePos) /
                float(deck.dryReleaseFadeTotal));
            outLeft_[n] = (1.f - w) * dryBlendL_[n] + w * outLeft_[n];
            outRight_[n] = (1.f - w) * dryBlendR_[n] + w * outRight_[n];
            ++deck.dryReleaseFadePos;
          }
        }
      } else {
        std::copy(dryBlendL_.begin() + silentFrames, dryBlendL_.begin() + frames, outLeft_.begin() + silentFrames);
        std::copy(dryBlendR_.begin() + silentFrames, dryBlendR_.begin() + frames, outRight_.begin() + silentFrames);
      }
    }
  }

  // Pre-stretch Brake / Tape-Stop / Spinback: read pointer driven directly without time-stretch.
  if (brakeEngagedInBlock && firstBrakeSample < frames) {
    v2::Brake& br = deck.v2.brake;
    for (int n = firstBrakeSample; n < frames; ++n) {
      if ((n - firstBrakeSample) % kControlFrames == 0) {
        const double tC0 = double(frame + n) / sr;
        const int nEnd = std::min(frames, n + kControlFrames);
        const double tC1 = double(frame + nEnd) / sr;
        const double pC0 = evalBrakeP(tC0);
        const double pC1 = evalBrakeP(tC1);
        const double rSave0 = br.r0, rSave1 = br.r1;
        const float aSave0 = br.amp0, aSave1 = br.amp1;
        br.control(pC0, pC1, std::max(0.0, tC0 - br.startSec));
        br.done = false;  // updated per sample below
        br.r0 = rSave0; br.r1 = rSave1;
        br.amp0 = aSave0; br.amp1 = aSave1;
      }
      const double tMix = double(frame + n) / sr;
      const double p = evalBrakeP(tMix);
      float vL = 0.f, vR = 0.f;
      if (br.done || p >= 1.0) {
        br.done = true;
      } else {
        const double elapsed = std::max(0.0, tMix - br.startSec);
        const double r = br.rateAt(p, elapsed);
        sampleDeckVarispeed(deck, br.readCursor, deckSeam, tMix, vL, vR);
        if (vc108Active_) {
          const float inputGain = clubInputGain(int(index), tMix);
          vL *= inputGain;
          vR *= inputGain;
        }
        br.readCursor += r;
        float lpL = 0.f, lpR = 0.f, dA = 0.f, dB = 0.f;
        br.lpf.tick(0, vL, lpL, dA, dB);
        br.lpf.tick(1, vR, lpR, dA, dB);
        const float a = br.ampAt(p);
        vL = v2::flushTiny(lpL * a);
        vR = v2::flushTiny(lpR * a);
      }
      if (br.handoffSamples < br.handoffTotal) {
        const float w = 0.5f - 0.5f * std::cos(float(kPi) * float(br.handoffSamples) / float(br.handoffTotal));
        outLeft_[n] = (1.f - w) * outLeft_[n] + w * vL;
        outRight_[n] = (1.f - w) * outRight_[n] + w * vR;
        ++br.handoffSamples;
      } else {
        outLeft_[n] = vL;
        outRight_[n] = vR;
      }
    }
    heardEnd = br.readCursor;
  }

  const double heardStart = deck.heardPos;
  deck.heardPos = heardEnd;
  deck.heard.store(deck.trackSecondsAt(heardEnd, sr), std::memory_order_relaxed);

  // Gain, bass shelf and high-pass, in control blocks; the gain ramps per sample.
  const double fadeAt = deck.fadeOutAt.load(std::memory_order_relaxed);
  const double fadeSamples = kFadeSeconds * sr;
  const double echoFadeStart = echoWetRetireStart(deck.echoSend, deck.gain, deck.stopAt, deck.runOn);
  const double revFadeStart = wetRetireStart(deck.reverbSend, deck.gain, deck.stopAt, deck.runOn);
  for (int at = 0; at < frames; at += kControlFrames) {
    const int count = std::min(kControlFrames, frames - at);
    const double t0 = (frame + at) / sr;
    const bool clubLowPass = club.filterMode == vc108::FilterMode::LPF ||
        club.filterMode == vc108::FilterMode::LPF24;
    const bool clubHighPass = club.filterMode == vc108::FilterMode::HPF;
    const Envelope* clubEnvelope = clubLowPass ? &deck.lowPassHz :
        clubHighPass ? &deck.highPassHz : nullptr;
    const float envelopeCutoff = clubEnvelope && !clubEnvelope->empty() ? clubEnvelope->at(t0) : 0.f;
    const bool useClubEnvelope = std::isfinite(envelopeCutoff) && envelopeCutoff >= 20.f && envelopeCutoff <= 20000.f;
    float clubCutoff = 0;
    if (club.filterMode != vc108::FilterMode::BYPASS) {
      const double duration = double(club.filterEndFrame - club.filterStartFrame);
      const float position = duration > 0 ? float(std::clamp((double(frame + at) - club.filterStartFrame) / duration, 0., 1.)) : 0.f;
      clubCutoff = useClubEnvelope ? envelopeCutoff :
          std::exp(clubFx.logFilterStart + position * (clubFx.logFilterEnd - clubFx.logFilterStart));
    }
    const double t1 = (frame + at + count) / sr;
    std::array<float, 4> bandCorrection0{1, 1, 1, 1}, bandCorrection1 = bandCorrection0;
    if (deck.dynamicLr4 && decks_[0].dynamicLr4 && decks_[1].dynamicLr4) {
      const auto correction = [&](double time) {
        std::array<float, 4> result{1, 1, 1, 1};
        const float a = decks_[0].gain.empty() ? 1.f : decks_[0].gain.at(time);
        const float b = decks_[1].gain.empty() ? 1.f : decks_[1].gain.at(time);
        const float faderPower = a * a + b * b;
        for (size_t band = 0; band < result.size(); ++band) {
          const float ga = decks_[0].lr4Gain[band].clubGainAt(time);
          const float gb = decks_[1].lr4Gain[band].clubGainAt(time);
          const float power = a * a * ga * ga + b * b * gb * gb;
          // A band handover and the full-band crossfader must not attenuate
          // the same energy twice. Preserve ownership/intentional silence and
          // intentional master compensation, with at most 6 dB of band makeup.
          if (power > .0025f) result[band] = std::clamp(std::sqrt(faderPower / power), 1.f, 2.f);
        }
        return result;
      };
      bandCorrection0 = correction(t0);
      bandCorrection1 = correction(t1);
    }
    if (!rack_) {
      if (!deck.dynamicLr4 && !deck.lowDb.empty()) {
        const float db = deck.lowDb.at((t0 + t1) / 2);
        if (std::abs(db - deck.shelfDb) > 0.01f) {
          deck.shelfDb = db;
          if (std::abs(db) < 0.01f) {
            deck.shelf.bypass();
          } else {
            deck.shelf.lowShelf(sr, 200, db);
          }
        }
      }
      if (!deck.v2.filterV2 && !deck.highPassHz.empty()) {
        const float hz = deck.highPassHz.at((t0 + t1) / 2);
        if (std::abs(hz - deck.highPassFreq) > 0.5f) {
          deck.highPassFreq = hz;
          if (hz <= 20.5f) {
            deck.tptHighPass.bypass();
          } else {
            deck.tptHighPass.set(sr, hz, deck.svfQ);
          }
        }
      }
      if (!deck.v2.filterV2 && !deck.lowPassHz.empty()) {
        const float hz = deck.lowPassHz.at((t0 + t1) / 2);
        if (std::abs(hz - deck.lowPassFreq) > 1.f) {
          deck.lowPassFreq = hz;
          const float lpBypass = std::min(19800.f, float(sr) * 0.44f);
          if (hz >= lpBypass) deck.lowPass.bypass();
          else deck.lowPass.set(sr, hz, 0.707);
        }
      }
      // AUTOMIX-V2(C) + Part A §5.3: resonant sweep, DJM single knob, roll HPF (Q clamped <= 1.92).
      if (deck.v2.filterV2) {
        const double tm = (t0 + t1) / 2;
        float res = deck.v2.filterRes.empty() ? 1.f : deck.v2.filterRes.at(tm);
        if (!(res > 0.25f)) res = 0.25f;
        if (res > 8.f) res = 8.f;
        float hpHz = deck.highPassHz.empty() ? 0.f : deck.highPassHz.at(tm);
        float lpHz = deck.lowPassHz.empty() ? 20000.f : deck.lowPassHz.at(tm);
        float qBoost = 1.f;
        if (!deck.v2.filterKnob.empty()) {
          float knobHp = 0.f, knobLp = 20000.f;
          v2::djmKnob(deck.v2.filterKnob.at(tm), knobHp, knobLp, qBoost);
          hpHz = std::max(hpHz, knobHp);
          lpHz = std::min(lpHz, knobLp);
        }
        float sweepHpQ = 0.f, sweepLpQ = 0.f;
        if (deck.v2.sweep.enabled && tm >= deck.v2.sweep.startSec) {
          const SweepConfig& sw = deck.v2.sweep;
          const double span = sw.endSec - sw.startSec;
          const double u = span > 1e-6 ? std::clamp((tm - sw.startSec) / span, 0.0, 1.0) : 1.0;
          const double hz = sw.exponential && sw.startHz > 0.f && sw.endHz > 0.f
              ? double(sw.startHz) * std::pow(double(sw.endHz) / double(sw.startHz), u)
              : double(sw.startHz) + (double(sw.endHz) - double(sw.startHz)) * u;
          const float qVal = std::clamp(sw.qStart + (sw.qEnd - sw.qStart) * float(u), 0.5f, v2::kMaxResonanceQ);
          if (sw.isHighPass) {
            hpHz = std::max(hpHz, float(hz));
            sweepHpQ = qVal;
          } else {
            lpHz = std::min(lpHz, float(hz));
            sweepLpQ = qVal;
          }
        }
        if (deck.rollFxActive && deck.loopRoll && tm >= deck.rollStartMixSec && tm < deck.rollReleaseMixSec) {
          const float uRoll = float(std::clamp((tm - deck.rollStartMixSec) /
              std::max(1e-6, deck.rollReleaseMixSec - deck.rollStartMixSec), 0.0, 1.0));
          const float rollHp = deck.rollHpfStartHz *
              std::pow(deck.rollHpfEndHz / std::max(20.f, deck.rollHpfStartHz), uRoll);
          hpHz = std::max(hpHz, rollHp);
        }
        const float hpQ = std::clamp(std::max(deck.svfQ * res * qBoost, sweepHpQ), 0.5f, v2::kMaxResonanceQ);
        const float lpQ = std::clamp(std::max(0.707f * res * qBoost, sweepLpQ), 0.5f, v2::kMaxResonanceQ);
        if (std::abs(hpHz - deck.highPassFreq) > 0.5f || std::abs(hpQ - deck.v2.hpQLast) > 0.005f) {
          deck.highPassFreq = hpHz;
          deck.v2.hpQLast = hpQ;
          if (!(hpHz > 20.5f)) deck.tptHighPass.bypass();
          else deck.tptHighPass.set(sr, hpHz, hpQ);
        }
        if (std::abs(lpHz - deck.lowPassFreq) > 1.f || std::abs(lpQ - deck.v2.lpQLast) > 0.005f) {
          deck.lowPassFreq = lpHz;
          deck.v2.lpQLast = lpQ;
          if (!(lpHz < 18000.f)) deck.lowPass.bypass();
          else deck.lowPass.set(sr, lpHz, lpQ);
        }
      }
    }
    const float g0 = deck.gain.empty() ? 1.f : deck.gain.at(t0);
    const float g1 = deck.gain.empty() ? 1.f : deck.gain.at(t1);
    // AUTOMIX-V2(C): control-rate FX state for this 64-frame block.
    DeckV2& v2s = deck.v2;
    const bool v2fx = v2s.fxActive;
    double bp0 = 0.0, bp1 = 0.0, beatDur = fxBeatSec_;
    float phW0 = 0.f, phW1 = 0.f, gateD0 = 0.f, gateD1 = 0.f, pumpD0 = 0.f, pumpD1 = 0.f;
    float risL0 = 0.f, risL1 = 0.f;
    if (v2fx) {
      bp0 = beatPosAt(t0);
      bp1 = beatPosAt(t1);
      beatDur = beatDurAt(t0);
      if (v2s.phaser.enabled) v2s.phaser.flush();
      if (v2s.pump.enabled) v2s.pump.split.flush();
      if (v2s.phaser.enabled && !v2s.phaserWet.empty()) {
        phW0 = std::clamp(v2s.phaserWet.at(t0), 0.f, 1.f);
        phW1 = std::clamp(v2s.phaserWet.at(t1), 0.f, 1.f);
        v2s.phaser.control(bp0, bp1, sr);
      } else if (v2s.phaser.enabled) {
        v2s.phaser.control(bp0, bp1, sr);
      }
      if (v2s.gate.enabled) {
        if (!v2s.gateDepth.empty()) {
          gateD0 = std::clamp(v2s.gateDepth.at(t0), 0.f, 1.f);
          gateD1 = std::clamp(v2s.gateDepth.at(t1), 0.f, 1.f);
        } else if (v2s.gate.endSec < 1e15) {
          const double gSpan = std::max(1e-6, v2s.gate.endSec - v2s.gate.startSec);
          gateD0 = t0 >= v2s.gate.startSec && t0 < v2s.gate.endSec
              ? float(std::clamp((t0 - v2s.gate.startSec) / gSpan, 0.0, 1.0))
              : 0.f;
          gateD1 = t1 >= v2s.gate.startSec && t1 < v2s.gate.endSec
              ? float(std::clamp((t1 - v2s.gate.startSec) / gSpan, 0.0, 1.0))
              : 0.f;
        }
      }
      if (v2s.pump.enabled && !v2s.pumpDepth.empty()) {
        pumpD0 = std::clamp(v2s.pumpDepth.at(t0), 0.f, 1.f);
        pumpD1 = std::clamp(v2s.pumpDepth.at(t1), 0.f, 1.f);
      }
      if (v2s.riser.enabled) {
        if (!v2s.riserLevel.empty()) {
          risL0 = std::clamp(v2s.riserLevel.at(t0), 0.f, 2.f);
          risL1 = std::clamp(v2s.riserLevel.at(t1), 0.f, 2.f);
        } else if (v2s.riser.explicitStartSec >= 0.0) {
          risL0 = (t0 >= v2s.riser.startSec && t0 < v2s.riser.endSec()) ? 1.f : 0.f;
          risL1 = (t1 >= v2s.riser.startSec && t1 < v2s.riser.endSec()) ? 1.f : 0.f;
        }
        const double fadeEnd = deck.stopAt;
        if (fadeEnd < 1e15) {
          risL0 *= float(std::clamp((fadeEnd - t0) / 0.02, 0.0, 1.0));
          risL1 *= float(std::clamp((fadeEnd - t1) / 0.02, 0.0, 1.0));
        }
        if (risL0 > 0.f || risL1 > 0.f) v2s.riser.control(t0, sr);
      }
      if (v2s.impactActive) {
        v2s.impact.control(t0);
      }
    }
    for (int i = 0; i < count; ++i) {
      const int n = at + i;
      const double tMix = double(frame + n) / sr;
      const int64_t guidePosition = int64_t(std::floor(heardStart + (heardEnd - heardStart) *
          (double(n - silentFrames) / double(std::max(1, activeFrames)))));
      vc108::Stereo voice;
      if ((probeActive_ || rack_) && n >= silentFrames && v2s.stemsOn && v2s.stemHas[0]) {
        voice = deck.stemGuide(0, guidePosition, deckSeam, tMix);
        const float stemGain = v2s.stemGain[0].empty() ? 1.f : std::clamp(v2s.stemGain[0].at(tMix), v2s.stemGainFloor, 4.f);
        voice = voice * stemGain;
      }
      if (rack_ && phaseNudge_[index].maxSamples > 0) {
        const auto& config = rack_->config;
        const double hold = config.phaseHoldSec >= 0. ? config.phaseHoldSec : config.endSec;
        const float release = 1 - vc105::smooth(tMix, hold, std::min(deck.stopAt, hold + config.phaseReleaseSec));
        const float ramp = index == 0 ? vc105::smooth(tMix, .03, .85) : 1;
        const float delay = phaseNudge_[index].maxSamples * ramp * release;
        auto transfer = [delay](auto& channel, float& value) {
          const float adjusted = delay < 1 ? value + (channel.read(1) - value) * delay : channel.read(delay);
          channel.push(value);
          value = adjusted;
        };
        auto& channels = phaseNudge_[index].channels;
        transfer(channels[0], outLeft_[n]);
        transfer(channels[1], outRight_[n]);
        transfer(channels[2], voice.left);
        transfer(channels[3], voice.right);
      }
      float cancel = 1.f;
      if (fadeAt >= 0) {
        const double heard = silentFrames > 0
            ? (n < silentFrames
                ? heardStart
                : heardStart + (heardEnd - heardStart) * (double(n - silentFrames) / double(std::max(1, activeFrames))))
            : (heardStart + (heardEnd - heardStart) * (double(n) / double(frames)));
        const double fade = std::clamp((fadeAt + fadeSamples - heard) / fadeSamples, 0.0, 1.0);
        cancel = float(fade);
      }
      float g = (deck.gracefulVocal ? 1.f : g0 + (g1 - g0) * (float(i) / count)) * deck.level * cancel;
      if (loudnessOn_ && !vc108Active_) g *= v2s.match0 + (v2s.match1 - v2s.match0) * (float(n) / float(frames));
      if (deck.rollFxActive && deck.loopRoll) {
        if (tMix >= deck.rollStartMixSec && tMix < deck.rollReleaseMixSec) {
          const float uRoll = float(std::clamp((tMix - deck.rollStartMixSec) /
              std::max(1e-6, deck.rollReleaseMixSec - deck.rollStartMixSec), 0.0, 1.0));
          if (deck.rollBoostDb != 0.f) {
            g *= std::pow(10.f, (deck.rollBoostDb * uRoll) / 20.f);
          }
          if (deck.rollStopOnDownbeat) {
            const double remRoll = deck.rollReleaseMixSec - tMix;
            if (remRoll < 0.001) {
              g *= float(0.5 - 0.5 * std::cos(kPi * std::max(0.0, remRoll) / 0.001));
            }
          }
        } else if (deck.rollStopOnDownbeat && tMix >= deck.rollReleaseMixSec) {
          g = 0.f;
        }
      }
      const float srcL = outLeft_[n], srcR = outRight_[n];
      // Timing evidence precedes isolators, filters and faders. A deliberate
      // single-owner bass kill must not turn a locked kick into bleed/noise lag.
      // Source position follows the same stretched transport as the dry output.
      if (probeActive_ && n >= silentFrames) {
        probeDrums_[index][n] = v2s.stemsOn && v2s.stemHas[1]
            ? deck.stemGuide(1, guidePosition, deckSeam, tMix) : vc108::Stereo{srcL, srcR};
      }
      const float frac = float(i) / float(count);
      if (loudnessOn_ && !vc108Active_ && n >= silentFrames) {
        float referenceLeft = srcL;
        float referenceRight = srcR;
        if (v2s.stemsOn) {
          const double heard = heardStart + (heardEnd - heardStart) *
              (double(n - silentFrames) / double(std::max(1, activeFrames)));
          deck.read(int64_t(std::floor(heard)), deckSeam, referenceLeft, referenceRight);
        }
        v2s.meter.push(referenceLeft * deck.level, referenceRight * deck.level);
      }
      float l = srcL;
      float r = srcR;
      if (!rack_) {
        if (!deck.dynamicLr4 && !deck.lowDb.empty()) {
          l = deck.shelf.tick(0, l);
          r = deck.shelf.tick(1, r);
        }
        if (!(clubHighPass && useClubEnvelope)) {
          l = deck.tptHighPass.tick(0, l);
          r = deck.tptHighPass.tick(1, r);
        }
        if (!(clubLowPass && useClubEnvelope)) {
          l = deck.lowPass.tick(0, l);
          r = deck.lowPass.tick(1, r);
        }
        if (deck.isolate && deck.isolator.ready) {
          float loL, midL, hiL, loR, midR, hiR;
          deck.isolator.process(0, l, loL, midL, hiL);
          deck.isolator.process(1, r, loR, midR, hiR);
          float midDb = 0.f, highDb = 0.f;
          if (!deck.midDb.empty()) midDb = deck.midDb.at(tMix);
          if (!deck.highDb.empty()) highDb = deck.highDb.at(tMix);
          const float midLin = std::pow(10.f, midDb / 20.f);
          const float highLin = std::pow(10.f, highDb / 20.f);
          l = loL + midL * midLin + hiL * highLin;
          r = loR + midR * midLin + hiR * highLin;
        }
      }
      // Hook-and-drop outgoing voice rides whole-band (asymmetric long seam shape):
      // the HPF lane does the thinning, and even unity LR4 bands smear the loop
      // attack through crossover phase. Band lanes still describe the sim's energy.
      if ((club.isolatorEnabled || deck.dynamicLr4) && !(index == 0 && club.microCrossfadeMs > 32.0)) {
        auto gains = club.bandGains;
        for (size_t band = 0; band < gains.size(); ++band)
          if (!deck.lr4Gain[band].empty()) gains[band] = deck.lr4Gain[band].clubGainAt(tMix) *
              (bandCorrection0[band] + (bandCorrection1[band] - bandCorrection0[band]) * frac);
        const auto isolated = clubFx.isolator.process({l, r}, gains, club.lowCutSkirt);
        l = isolated.left;
        r = isolated.right;
      }
      const bool awaitingRollSweep = club.filterMode == vc108::FilterMode::HPF && deck.clubRoll &&
          deck.rollScheduleBeats.size() > 1 && frame + n < club.filterStartFrame;
      if (club.filterMode != vc108::FilterMode::BYPASS && !awaitingRollSweep) {
        const auto filtered = clubFx.filter.process({l, r}, club.filterMode, clubCutoff,
                                                   club.filterResonance, club.muffleWarmth);
        l = filtered.left;
        r = filtered.right;
      }
      if (v2fx && v2s.riser.enabled && !v2s.riser.snareLocked) {
        v2s.riser.captureDeck(l, r, tMix);
      }
      float risOutL = 0.f, risOutR = 0.f;
      bool risOn = false;
      float impOutL = 0.f, impOutR = 0.f;
      bool impOn = false;
      if (v2fx) {
        const double bp = bp0 + (bp1 - bp0) * double(frac);
        // Frozen insert boundaries are sample-accurate, including a strike inside
        // this control block. Do not interpolate a nonzero depth past its last knot.
        const auto depthAt = [&](const Envelope& lane, float begin, float end) {
          return vc108Active_ && vc108Config_.unified && !lane.empty()
              ? std::clamp(lane.at(tMix), 0.f, 1.f) : begin + (end - begin) * frac;
        };
        if (v2s.phaser.enabled) v2s.phaser.process(l, r, frac, depthAt(v2s.phaserWet, phW0, phW1));
        if (v2s.gate.enabled) {
          const float d = depthAt(v2s.gateDepth, gateD0, gateD1);
          const float div = v2s.gate.activeDivisionAt(tMix);
          if (v2s.gate.stutter) {
            v2s.gate.stutterTick(l, r, d, int64_t(std::floor(bp * double(div))));
          } else if (d > 0.f) {
            const float rel = v2s.gate.releaseBlendAt(tMix);
            const float deff = d * rel;
            const float m = 1.f - deff * (1.f - v2s.gate.gateValueFor(bp, beatDur, div));
            l *= m;
            r *= m;
          }
        }
        if (v2s.pump.enabled) {
          const float d = depthAt(v2s.pumpDepth, pumpD0, pumpD1);
          v2s.pump.tick(l, r, d > 0.f ? d * v2::Pump::duck(bp - std::floor(bp), beatDur) : 0.f);
        }
        const float rl = risL0 + (risL1 - risL0) * frac;
        if (!vc108Active_ && v2s.riser.enabled && rl > 0.f) {
          v2s.riser.tick(rl, tMix, bp, beatDur, risOutL, risOutR);
          risOn = true;
        }
        if (v2s.impactActive) {
          v2s.impact.tickWithProgram(tMix, l, r, impOutL, impOutR);
          impOn = true;
        }
      }
      float flangeL = 0.f, flangeR = 0.f;
      if (deck.flanger.enabled) {
        if (deck.flanger.extended) {
          const float wetLane = deck.flangerLaneWet.empty() ? 0.f : deck.flangerLaneWet.at(tMix);
          const float feedbackLane = deck.flangerFeedback.empty() ? 0.f : deck.flangerFeedback.at(tMix);
          const double periodLane = deck.flangerLfoPeriod.empty() ? 4.0 : double(deck.flangerLfoPeriod.at(tMix));
          deck.flanger.applyLane(l, r, wetLane, feedbackLane, periodLane, flangeL, flangeR, sr);
        } else {
          float wetMul = 1.f;
          if (!deck.flangerWet.empty()) wetMul = deck.flangerWet.at(tMix);
          deck.flanger.applyEnv(l, r, wetMul, flangeL, flangeR, tMix, sr);
        }
      }
      if (vc108Active_ || probeActive_) {
        auto& sample = vc108Deck_[index][n];
        sample.dry = {l * g, r * g};
        if (probeActive_ && v2s.stemsOn && v2s.stemHas[0]) {
          const float vocalGain = deck.gracefulVocal ? graceVocalGain(deck, tMix, vocalFadeStart, sr) * g : g;
          sample.vocal = voice * (vocalGain * (vc108Active_ ? clubInputGain(int(index), tMix) *
              clubVocalTrim(int(index), tMix) : 1.f));
        }
        const bool activeSend = n >= silentFrames && frame + n >= deck.knotTimes.front() &&
            (tMix < deck.stopAt || deck.gracefulVocal);
        if (activeSend) {
          const auto sendSource = vc108::Stereo{l, r} * cancel;
          const float echo = club.echoReturn > 0 ? club.echoSend * (deck.echoSend.empty() ? 1.f :
              std::clamp(deck.echoSend.at(tMix), 0.f, 1.f)) : 0.f;
          const float hall = club.hallReturn > 0 ? club.hallSend * (deck.reverbSend.empty() ? 1.f :
              std::clamp(deck.reverbSend.at(tMix), 0.f, 1.f)) : 0.f;
          sample.echoSend = sendSource * echo;
          sample.hallSend = sendSource * hall;
          sample.sendPower = std::min(1.f, echo * echo + hall * hall);
        }
      }
      if (rack_) {
        auto& sample = rackDeck_[&deck - decks_][n];
        sample.dry = {(l + flangeL) * g, (r + flangeR) * g};
        sample.hasVocal = v2s.stemsOn && v2s.stemHas[0];
        sample.hasKick = v2s.stemsOn && v2s.stemHas[1];
        sample.vocal = {voice.left * g, voice.right * g};
        if (rack_->config.phraseEvidence) sample.voiceGuide = {voice.left, voice.right};
        const auto kick = deck.stemGuide(1, guidePosition, deckSeam, tMix);
        sample.kick = {kick.left * g, kick.right * g};
        sample.phase = sample.hasKick ? vc105::Stereo{outLeft_[n], outRight_[n]} : vc105::Stereo{srcL, srcR};
        continue;
      }
      float wetL = 0, wetR = 0;
      float send = 0.f;
      if (deck.echo.enabled && club.echoReturn <= 0) {
        if (!deck.echoSend.empty()) {
          send = deck.echoSend.at(tMix);
        } else if (!deck.knotTimes.empty() && (frame + n) >= deck.knotTimes.front()) {
          send = 1.f;
        }
      }
      if (club.echoReturn <= 0) deck.echo.tap(l, r, send, wetL, wetR, sr);
      float revL = 0, revR = 0;
      float revSend = 0.f;
      if (deck.reverb.enabled && club.hallReturn <= 0) {
        if (!deck.reverbSend.empty()) revSend = deck.reverbSend.at(tMix);
        else if (!deck.knotTimes.empty() && (frame + n) >= deck.knotTimes.front()) revSend = 0.5f;
        deck.reverb.apply(l, r, revSend, revL, revR, sr);
      }
      const float echoMul = wetRetireMul(tMix, echoFadeStart, deck.stopAt) * cancel;
      const float revMul = wetRetireMul(tMix, revFadeStart, deck.stopAt) * cancel;
      if (vc108Active_) {
        auto& sample = vc108Deck_[index][n];
        const float legacySend = std::clamp(std::max(send * deck.echo.wet, revSend * deck.reverb.wet), 0.f, 1.f);
        sample.legacySendPower = legacySend * legacySend;
        sample.auxWet = {wetL * echoMul + flangeL * g + revL * revMul + impOutL * cancel,
                         wetR * echoMul + flangeR * g + revR * revMul + impOutR * cancel};
        const int64_t clock = frame + n;
        const int64_t impactFrame = club.riserImpactFrame >= 0 ? club.riserImpactFrame : club.riserEndFrame;
        const int64_t peakFrame = std::clamp(impactFrame, club.riserStartFrame, club.riserEndFrame);
        const bool timed = club.riserEndFrame > club.riserStartFrame;
        const bool rising = !timed || (clock >= club.riserStartFrame && clock < club.riserEndFrame);
        const float lane = deck.harmonicRiserLevel.empty() ? 0.f : deck.harmonicRiserLevel.at(tMix);
        const float progress = timed ? float(double(clock - club.riserStartFrame) /
            double(std::max<int64_t>(1, peakFrame - club.riserStartFrame))) : lane;
        const float riser = rising ? std::clamp(std::max({lane, club.riserLevel, risL0 + (risL1 - risL0) * frac}), 0.f, 1.f) : 0.f;
        if (n >= silentFrames) {
          const bool impact = club.riserImpactEnabled && impactFrame >= 0 && clock == impactFrame;
          const float beatPhase = float(double(clock % clubBeatFrames) / double(clubBeatFrames));
          const float reference = std::clamp(std::max(deck.level * cancel,
              0.5f * std::max(decks_[0].level, decks_[1].level)), 0.f, 1.f);
          const bool tunedRoll = deck.clubRoll && deck.rollScheduleBeats.size() > 1 &&
              club.filterMode == vc108::FilterMode::HPF && clock >= club.filterStartFrame;
          // Non-roll synthesis lives in the same -3.5 dB internal domain as dry
          // audio; master makeup must not lift its -9 dBFS cap to -5.5 dBFS.
          auto wash = clubFx.riser.process(riser, progress, beatPhase, impact,
              reference * (tunedRoll ? 1.f : kClubHeadroom));
          const bool rollWash = tunedRoll && clock < peakFrame;
          if (rollWash) {
            sample.rollReference = vc108::Stereo{srcL, srcR} * (std::max(g, .91f * deck.level * cancel));
            const auto power = [](vc108::Stereo value) { return .5f * (value.left * value.left + value.right * value.right); };
            clubFx.rollSourcePower += wetFollow_ * (power(sample.rollReference) - clubFx.rollSourcePower);
            clubFx.rollDryPower += wetFollow_ * (power(sample.dry) - clubFx.rollDryPower);
            clubFx.rollRiserPower += wetFollow_ * (power(wash) - clubFx.rollRiserPower);
            const float missing = std::max(0.f, .83f * clubFx.rollSourcePower - clubFx.rollDryPower);
            clubFx.rollRiserGain = std::min(8.f, std::sqrt(missing / std::max(1e-10f, clubFx.rollRiserPower)));
            const float phase = std::clamp(float(double(peakFrame - clock) / (.035 * sr)), 0.f, 1.f);
            const float blend = phase * phase * (3.f - 2.f * phase);
            wash = wash * (1.f + blend * (clubFx.rollRiserGain - 1.f));
            const float cap = vc108::ClubRiserImpactUnit::kCapLinear * reference;
            if (wash.peak() > cap) wash = wash * (cap / wash.peak());
            sample.auxWet = sample.auxWet + wash * cancel;
          } else {
            sample.riserWet = sample.riserWet + wash * cancel;
          }
        }
      } else {
        mixLeft_[n] += l * g + wetL * echoMul + flangeL * g + revL * revMul;
        mixRight_[n] += r * g + wetR * echoMul + flangeR * g + revR * revMul;
        if (risOn) { mixLeft_[n] += risOutL * cancel; mixRight_[n] += risOutR * cancel; }
        if (impOn) { mixLeft_[n] += impOutL * cancel; mixRight_[n] += impOutR * cancel; }
      }
    }
  }
  if (fadeAt >= 0 && heardStart > fadeAt + fadeSamples) deck.finished = true;
}

void Renderer::limit(int frames) {
  // Sample-peak limiter: scan up to 1.5 ms within this callback. It does not
  // oversample or inspect future callbacks. Gain state carries across
  // callbacks with an ~80 ms release.
  const float kCeiling = truePeakCeiling_;
  const float kKnee = kCeiling * 0.89088f;
  const int look = std::max(1, int(std::lround(0.0015 * sampleRate_)));
  const float release = 1.f - std::exp(-1.f / (0.08f * float(sampleRate_)));
  const int ringSize = std::max(1, int(limitRingL_.size()));
  // Legacy ring records input but does not participate in peak detection.
  // The scan is bounded by this callback; no transport delay is introduced.
  for (int i = 0; i < frames; ++i) {
    limitRingL_[(limitRingPos_) % ringSize] = mixLeft_[i];
    limitRingR_[(limitRingPos_) % ringSize] = mixRight_[i];
    limitRingPos_++;
    if (limitRingPos_ >= ringSize) limitRingPos_ = 0;
    float peak = 0.f;
    const int end = std::min(frames, i + look);
    for (int j = i; j < end; ++j) {
      peak = std::max(peak, std::abs(mixLeft_[j]));
      peak = std::max(peak, std::abs(mixRight_[j]));
    }
    // Soft-knee: linear above ceiling, smooth knee below.
    float target = 1.f;
    if (peak > kCeiling) {
      target = kCeiling / peak;
    } else if (peak > kKnee) {
      // Knee region: partial gain reduction (smooth entry).
      const float over = (peak - kKnee) / (kCeiling - kKnee);
      const float kneeGain = 1.f - over * over * 0.08f;
      target = kneeGain;
    }
    if (target < limitGain_) limitGain_ = target;
    else limitGain_ += (target - limitGain_) * release;
    const float gl = mixLeft_[i] * limitGain_;
    const float gr = mixRight_[i] * limitGain_;
    // Denormal guard on the output.
    mixLeft_[i] = std::abs(gl) < 1e-20f ? 0.f : gl;
    mixRight_[i] = std::abs(gr) < 1e-20f ? 0.f : gr;
  }
}

// ===========================================================================
// AUTOMIX-V2(C): stems, DJ FX, loudness guard, true-peak limiter.
// ===========================================================================

namespace {
/** Control window for loudness matching: 15 x 100 ms. Telemetry uses the full 3 s. */
constexpr int kLoudCtrlSlots = 15;
/** BS.1770 absolute gate (-70 LUFS) as channel-summed K-weighted power. */
constexpr double kLoudGatePower = 1.17e-7;

float faderAt(const Deck& d, double t) {
  if (d.finished || !d.started) return 0.f;
  const float g = d.gain.empty() ? 1.f : d.gain.at(t);
  if (!(g > 0.f)) return 0.f;
  return std::min(g, 2.f);
}
}  // namespace

bool Deck::tapsPlain(int64_t unwrapped, int seamSamples, int64_t& index, int64_t& tail, float& wIndex,
                     float& wTail) const {
  tail = -1;
  wIndex = 1.f;
  wTail = 0.f;
  index = sampleAt(unwrapped);
  if (index < 0) return false;
  if (!schedEnds.empty()) {
    if (seamSamples <= 1 || unwrapped >= int64_t(releaseAt)) return true;
    int64_t seg = 0, pos = 0;
    if (!scheduledSegment(unwrapped, seg, pos) || seg == 0) return true;
    const int64_t seam = schedSeams[size_t(seg)];
    if (seam <= 1 || pos >= seam) return true;
    const int64_t t = loopStart + schedEnds[size_t(seg - 1)] + pos;
    if (t < 0 || t >= int64_t(frames())) return true;
    const float u = float(pos) / float(seam);
    const bool asym = clubMicroSeam && microSeamMs > 32.0;
    const int64_t entryEff = std::max<int64_t>(1, std::min<int64_t>(seam, schedEntryFrames));
    wIndex = asym ? std::sin(float(std::min<int64_t>(pos, entryEff)) / float(entryEff) * float(kPi / 2.0))
                  : std::sin(u * float(kPi / 2.0));
    wTail = std::cos(u * float(kPi / 2.0));
    tail = t;
    return true;
  }
  const int64_t length = loopEnd - loopStart;
  if (length <= 2 || seamSamples <= 1) return true;
  const int seamEff = std::min(seamSamples, std::max(1, int(length / 2)));
  if (seamEff <= 1) return true;
  if (unwrapped < loopEnd || unwrapped >= static_cast<int64_t>(releaseAt)) return true;
  const int64_t pos = (unwrapped - loopStart) % length;
  if (pos < 0 || pos >= seamEff) return true;
  const int64_t t = loopEnd + pos;
  if (t < 0 || t >= int64_t(frames())) return true;
  const float u = float(pos) / float(seamEff);
  // Long micro seams (>32ms) join asymmetrically: head enters in ~10ms (attack intact),
  // tail rings across the whole seam. Short seams keep the symmetric blend bit-identical.
  const bool asym = clubMicroSeam && microSeamMs > 32.0;
  const int64_t entryEff = std::max<int64_t>(1, std::min<int64_t>(seamEff, int64_t(seamEff * 10.0 / std::max(1.0, microSeamMs))));
  wIndex = asym ? std::sin(float(std::min<int64_t>(pos, entryEff)) / float(entryEff) * float(kPi / 2.0))
                : std::sin(u * float(kPi / 2.0));
  wTail = std::cos(u * float(kPi / 2.0));
  tail = t;
  return true;
}

bool Deck::tapsEffective(int64_t unwrapped, int seamSamples, double mixSec, int64_t& index, int64_t& tail,
                         float& wIndex, float& wTail) const {
  const bool rolling = clubRoll && mixSec >= rollStartMixSec && mixSec < rollReleaseMixSec;
  if (clubRoll && !rolling) return tapsPlain(unwrapped, seamSamples, index, tail, wIndex, wTail);
  tail = -1;
  wIndex = 1.f;
  wTail = 0.f;
  const int64_t effEnd = loopEndAt(mixSec);
  const int64_t start = rolling ? clubRollSource : loopStart;
  index = unwrapped;
  if (effEnd > start && unwrapped >= effEnd) {
    if (rolling || unwrapped < int64_t(releaseAt)) index = start + (unwrapped - start) % (effEnd - start);
    else index = effEnd + (unwrapped - int64_t(releaseAt));
  }
  if (index < 0 || index >= int64_t(frames())) return false;
  const int64_t useLen = effEnd - start;
  if (useLen <= 2 || seamSamples <= 1) return true;
  const int seamEff = std::min(seamSamples, std::max(1, int(useLen / 2)));
  if (seamEff <= 1) return true;
  if (unwrapped < effEnd || (!rolling && unwrapped >= static_cast<int64_t>(releaseAt))) return true;
  const int64_t pos = (unwrapped - start) % useLen;
  if (pos < 0 || pos >= seamEff) return true;
  const int64_t t = effEnd + pos;
  if (t < 0 || t >= int64_t(frames())) return true;
  const float u = float(pos) / float(seamEff);
  wIndex = std::sin(u * float(kPi / 2.0));
  wTail = std::cos(u * float(kPi / 2.0));
  tail = t;
  return true;
}

void Renderer::sampleDeckVarispeed(Deck& deck, double unwrapped, int seam, double mixSec,
                                   float& outL, float& outR) const {
  const double fl = std::floor(unwrapped);
  const float mu = float(unwrapped - fl);
  const int64_t iBase = int64_t(fl);
  float g[4] = {1.f, 1.f, 1.f, 1.f};
  if (deck.v2.stemsOn) {
    for (int k = 0; k < 4; ++k) {
      float x = deck.v2.stemGain[k].empty() ? 1.f : deck.v2.stemGain[k].at(mixSec);
      if (!(x > 0.f)) x = 0.f;
      if (x > 4.f) x = 4.f;
      // Batch 8C STEM_CAPPED: V/D/B surgical attenuation stops at the floor.
      if (k < 3 && x < deck.v2.stemGainFloor) x = deck.v2.stemGainFloor;
      g[k] = x;
    }
  }
  auto tapAt = [&](int64_t u, float& l, float& r) {
    if (deck.v2.stemsOn) deck.readStems(u, seam, mixSec, g, l, r);
    else if (deck.loopRoll) deck.readEffective(u, seam, mixSec, l, r);
    else deck.read(u, seam, l, r);
  };
  float l0, r0, l1, r1, l2, r2, l3, r3;
  tapAt(iBase - 1, l0, r0);
  tapAt(iBase + 0, l1, r1);
  tapAt(iBase + 1, l2, r2);
  tapAt(iBase + 2, l3, r3);
  auto hermite = [](float y0, float y1, float y2, float y3, float t) {
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
  };
  outL = hermite(l0, l1, l2, l3, mu);
  outR = hermite(r0, r1, r2, r3, mu);
}

void Deck::readStems(int64_t unwrapped, int seamSamples, double mixSec, const float* gains, float& leftOut,
                     float& rightOut) const {
  const float gO = gains[3];
  float c[3];
  bool unity = gO == 1.f;
  for (int k = 0; k < 3; ++k) {
    c[k] = v2.stemHas[k] ? gains[k] - gO : 0.f;
    if (c[k] != 0.f) unity = false;
  }
  if (unity) {
    if (loopRoll) readEffective(unwrapped, seamSamples, mixSec, leftOut, rightOut);
    else read(unwrapped, seamSamples, leftOut, rightOut);
    return;
  }
  int64_t index = -1, tail = -1;
  float wIndex = 1.f, wTail = 0.f;
  const bool ok = loopRoll ? tapsEffective(unwrapped, seamSamples, mixSec, index, tail, wIndex, wTail)
                           : tapsPlain(unwrapped, seamSamples, index, tail, wIndex, wTail);
  if (!ok) {
    leftOut = 0.f;
    rightOut = 0.f;
    return;
  }
  // gO * dry + sum_k (g_k - gO) * stem_k  ==  sum_k g_k * stem_k  with OTHER = dry - V - D - B.
  auto mixAt = [&](int64_t at, float& l, float& r) {
    const size_t s = size_t(at);
    float sl = gO * sample(s, 0);
    float sr = gO * sample(s, 1);
    for (int k = 0; k < 3; ++k) {
      if (c[k] == 0.f) continue;
      sl += c[k] * v2.stemScale[k] * float(v2.stemQL[k][s]);
      sr += c[k] * v2.stemScale[k] * float(v2.stemQR[k][s]);
    }
    l = sl;
    r = sr;
  };
  float l0 = 0.f, r0 = 0.f;
  mixAt(index, l0, r0);
  if (tail < 0) {
    leftOut = l0;
    rightOut = r0;
    return;
  }
  float l1 = 0.f, r1 = 0.f;
  mixAt(tail, l1, r1);
  // Scheduled riser-chop seams duck the tail's lows to single-owner in read(); the stem
  // mix must do the same or the previous repeat's sub sums with the restarted head.
  if (!schedEnds.empty() && clubMicroSeam && microSeamMs > 32.0) {
    l1 -= seamLowAt(tail, 0, 0.f) * wIndex * gO;
    r1 -= seamLowAt(tail, 1, 0.f) * wIndex * gO;
  }
  leftOut = l0 * wIndex + l1 * wTail;
  rightOut = r0 * wIndex + r1 * wTail;
}

bool Renderer::setDeckStem(int index, int kind, const float* left, const float* right, int frames) {
  if (index < 0 || index > 1 || left == nullptr || right == nullptr || frames <= 0) return false;
  if (kind == 3) return true;
  if (kind < 0 || kind > 3) return false;
  reset();
  DeckV2& v = decks_[index].v2;
  v.stemQL[kind].assign(size_t(frames), int16_t(0));
  v.stemQR[kind].assign(size_t(frames), int16_t(0));
  float peak = 0.f;
  for (const float* channel : {left, right}) for (int frame = 0; frame < frames; ++frame) {
    const float value = std::abs(channel[frame]);
    if (value > peak && value < 1e6f) peak = value;
  }
  v.stemScale[kind] = peak / 32767.f;
  if (peak > 1e-9f) {
    const float inverse = 1.f / v.stemScale[kind];
    // Batch 8C: deterministic 1-LSB TPDF dither (u1 - u2, splitmix64) before
    // rounding, decorrelating low-level quantisation error from the signal.
    // Seeded per (kind, channel) so the same stems always quantise identically.
    auto nextUniform = [](uint64_t& state) {
      state += 0x9E3779B97F4A7C15ULL;
      uint64_t z = state;
      z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
      z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
      z ^= z >> 31;
      return float(z >> 40) * (1.f / 16777216.f);
    };
    uint64_t seedL = 0xB17C0DE5ULL + uint64_t(kind) * 131ULL;
    uint64_t seedR = seedL + 17ULL;
    auto quantize = [&](float value, uint64_t& seed) {
      if (!std::isfinite(value)) return int16_t(0);
      const float dithered = std::clamp(value * inverse, -32767.f, 32767.f) +
          (nextUniform(seed) - nextUniform(seed));
      return int16_t(std::lround(std::clamp(dithered, -32767.f, 32767.f)));
    };
    for (int frame = 0; frame < frames; ++frame) {
      v.stemQL[kind][frame] = quantize(left[frame], seedL);
      v.stemQR[kind][frame] = quantize(right[frame], seedR);
    }
  }
  v.stemHas[kind] = true;
  return true;
}

void Renderer::clearDeckStems(int index) {
  if (index < 0 || index > 1) return;
  reset();
  DeckV2& v = decks_[index].v2;
  for (int k = 0; k < 4; ++k) {
    v.stemQL[k].clear();
    v.stemQL[k].shrink_to_fit();
    v.stemQR[k].clear();
    v.stemQR[k].shrink_to_fit();
    v.stemScale[k] = 0.f;
    v.stemHas[k] = false;
  }
  v.stemsOn = false;
}

void Renderer::setPhaser(int index, double rateBeats, float depth, float feedback) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.phaser.setup(rateBeats, depth, feedback);
}

void Renderer::setPhaserEx(int index, double rateBeats, float depth, float feedback,
                           int stages, float stereoOffsetDeg) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.phaser.setup(rateBeats, depth, feedback, stages, stereoOffsetDeg);
}

void Renderer::setGate(int index, double beatSec, float division, float swing) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.gate.setup(sampleRate_, beatSec, division, swing);
  if (decks_[index].v2.gate.enabled) fxBeatSec_ = beatSec;
}

void Renderer::setGateEx(int index, double beatSec, float divStart, float divEnd, float swing,
                         double startSec, double endSec) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.gate.setupEx(sampleRate_, beatSec, divStart, divEnd, swing, startSec, endSec);
  if (decks_[index].v2.gate.enabled) fxBeatSec_ = beatSec;
}

void Renderer::setRiser(int index, double beatSec, double lengthBeats) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.riser.setupEx(sampleRate_, beatSec, lengthBeats, 300.f, 8000.f, 0.7f, 1.0f, true, 1.0, -1.0);
  if (decks_[index].v2.riser.enabled) fxBeatSec_ = beatSec;
}

void Renderer::setRiserEx(int index, double beatSec, double lengthBeats, float noiseStartHz,
                          float noiseEndHz, float noiseLevelPeak, float uplifterOctaves,
                          bool includeSnareRoll, double reverseReverbBeats, double startSec) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.riser.setupEx(sampleRate_, beatSec, lengthBeats, noiseStartHz, noiseEndHz,
                                   noiseLevelPeak, uplifterOctaves, includeSnareRoll,
                                   reverseReverbBeats, startSec);
  if (decks_[index].v2.riser.enabled) fxBeatSec_ = beatSec;
}

void Renderer::setImpact(int index, double triggerMixSec, float peakDbfs, float lowThumpHz, double noiseBurstMs) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.impact.setup(sampleRate_, triggerMixSec, peakDbfs, lowThumpHz, noiseBurstMs);
}

void Renderer::setPump(int index, double beatSec, bool fullBand) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.pump.setup(sampleRate_, beatSec, fullBand);
  if (decks_[index].v2.pump.enabled) fxBeatSec_ = beatSec;
}

void Renderer::setBrake(int index, double startSec, double lengthSec, bool spinback) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.brake.setup(sampleRate_, startSec, lengthSec, spinback);
}

void Renderer::setBrakeEx(int index, double startSec, double lengthSec, float endRate,
                          float lpfStartHz, float lpfEndHz, double endFadeMs) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.brake.setupBrakeEx(sampleRate_, startSec, lengthSec, endRate, lpfStartHz, lpfEndHz, endFadeMs);
}

void Renderer::setTapeStop(int index, double startSec, double lengthSec, float wowDepth, float wowRateHz,
                           float lpfStartHz, float lpfEndHz, double endFadeMs) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.brake.setupTapeStop(sampleRate_, startSec, lengthSec, wowDepth, wowRateHz,
                                       lpfStartHz, lpfEndHz, endFadeMs);
}

void Renderer::setSpinback(int index, double startSec, double lengthSec,
                           double peakReverseSpeed, double silenceGapSec) {
  if (index < 0 || index > 1) return;
  decks_[index].v2.brake.setupSpinback(sampleRate_, startSec, lengthSec, peakReverseSpeed, silenceGapSec);
}

void Renderer::setSweep(int index, bool isHighPass, float startHz, float endHz,
                        float qStart, float qEnd, double startSec, double endSec, bool exponential) {
  if (index < 0 || index > 1) return;
  SweepConfig& sw = decks_[index].v2.sweep;
  sw.enabled = std::isfinite(startSec) && std::isfinite(endSec) && endSec > startSec &&
               startHz > 0.f && endHz > 0.f;
  sw.isHighPass = isHighPass;
  sw.startHz = std::clamp(startHz, 20.f, float(sampleRate_) * 0.45f);
  sw.endHz = std::clamp(endHz, 20.f, float(sampleRate_) * 0.45f);
  sw.qStart = std::clamp(std::isfinite(qStart) ? qStart : 0.7071f, 0.5f, v2::kMaxResonanceQ);
  sw.qEnd = std::clamp(std::isfinite(qEnd) ? qEnd : 1.6f, 0.5f, v2::kMaxResonanceQ);
  sw.startSec = startSec;
  sw.endSec = endSec;
  sw.exponential = exponential;
}

void Renderer::setTruePeakCeilingDb(float ceilingDbtp) {
  if (!std::isfinite(ceilingDbtp)) return;
  const float db = std::clamp(ceilingDbtp, -12.0f, -0.1f);
  truePeakCeilingDbtp_ = db;
  truePeakCeiling_ = float(std::pow(10.0, double(db) / 20.0));
  vc108Limiter_.setCeilingDbtp(db);
}

void Renderer::setCaptureEnabled(bool enabled) {
  // Post-prepare rearm/reconfiguration is refused to avoid racing render-thread capture writes.
  if (captureConfigFrozen_.load(std::memory_order_acquire)) return;
  const auto state = captureState_.load(std::memory_order_acquire);
  if (state != CaptureState::kDisabled) return;
  captureEnabled_.store(enabled, std::memory_order_release);
}

void Renderer::requestCaptureFreeze() {
  const auto state = captureState_.load(std::memory_order_acquire);
  if (state != CaptureState::kArmed) return;
  captureFreezeRequested_.store(true, std::memory_order_release);
}

Renderer::CaptureSnapshotInfo Renderer::getCaptureSnapshotInfo() const {
  CaptureSnapshotInfo info;
  info.sampleRate = sampleRate_;
  info.channels = 2;
  const auto state = captureState_.load(std::memory_order_acquire);
  if (state == CaptureState::kDisabled || !captureEnabled_ || captureCapFrames_ <= 0) {
    info.status = CaptureReadStatus::kUnavailable;
    return info;
  }
  if (state == CaptureState::kArmed) {
    // Freeze requested but not yet acknowledged, or armed without freeze request: pending/not-ready.
    info.status = CaptureReadStatus::kPending;
    info.totalWrittenFrames = captureWriteFrames_.load(std::memory_order_acquire);
    return info;
  }
  // kFrozen: metadata fields were written by render thread before publishing kFrozen with release.
  const int64_t totalWritten = captureFrozenTotalWritten_;
  const int64_t avail = std::min<int64_t>(totalWritten, int64_t(captureCapFrames_));
  info.snapshotId = captureSnapshotId_;
  info.totalWrittenFrames = totalWritten;
  info.frameCount = static_cast<int>(avail);
  if (avail <= 0) {
    info.status = CaptureReadStatus::kNoData;
    info.firstMixFrame = -1;
    info.lastMixFrame = -1;
    return info;
  }
  info.status = CaptureReadStatus::kFrozen;
  info.firstMixFrame = captureFrozenStartMixFrame_;
  info.lastMixFrame = (info.firstMixFrame >= 0) ? (info.firstMixFrame + avail - 1) : -1;
  return info;
}

int Renderer::readFrozenCapture(float* outInterleaved, int maxFrames) const {
  if (outInterleaved == nullptr || maxFrames <= 0) return 0;
  const auto state = captureState_.load(std::memory_order_acquire);
  if (state != CaptureState::kFrozen) return 0;
  if (captureCapFrames_ <= 0 || captureRing_.empty()) return 0;
  const int64_t totalWritten = captureFrozenTotalWritten_;
  const int64_t avail = std::min<int64_t>(totalWritten, int64_t(captureCapFrames_));
  const int count = static_cast<int>(std::min<int64_t>(avail, int64_t(maxFrames)));
  if (count <= 0) return 0;
  // Ring layout: frame at absolute write position p is at ring[p % cap].
  // Oldest retained = totalWritten - avail. Snapshot is chronological [oldest, oldest+avail).
  const int64_t oldestPos = totalWritten - avail;
  for (int i = 0; i < count; ++i) {
    const size_t srcIdx = size_t((oldestPos + i) % captureCapFrames_) * 2;
    outInterleaved[i * 2] = captureRing_[srcIdx];
    outInterleaved[i * 2 + 1] = captureRing_[srcIdx + 1];
  }
  return count;
}

int64_t Renderer::capturedFrames() const {
  const auto info = getCaptureSnapshotInfo();
  if (info.status == CaptureReadStatus::kFrozen) return info.frameCount;
  return 0;
}

void Renderer::setLoudnessMatch(bool enabled, float targetLufs) {
  loudnessOn_ = enabled;
  targetLufs_ = (targetLufs < -3.f && targetLufs > -60.f) ? targetLufs : 0.f;  // NaN fails both
}

void Renderer::setLoudnessDropWindow(double exemptStartSec, double exemptEndSec, float dropBumpLu) {
  if (!std::isfinite(exemptStartSec) || !std::isfinite(exemptEndSec) || exemptEndSec <= exemptStartSec) {
    dropExemptStartSec_ = 1e18;
    dropExemptEndSec_ = -1e18;
    dropBumpLu_ = 0.f;
    return;
  }
  dropExemptStartSec_ = exemptStartSec;
  dropExemptEndSec_ = exemptEndSec;
  dropBumpLu_ = std::isfinite(dropBumpLu) ? std::clamp(dropBumpLu, 0.f, 6.f) : 0.f;
}

double Renderer::beatPosAt(double t) const {
  const size_t n = gridTimes_.size();
  if (n >= 2) {
    const double* g = gridTimes_.data();
    if (t <= g[0]) return gridOffset_ + (t - g[0]) / (g[1] - g[0]);
    if (t >= g[n - 1]) return gridOffset_ + double(n - 1) + (t - g[n - 1]) / (g[n - 1] - g[n - 2]);
    const size_t i = size_t(std::upper_bound(gridTimes_.begin(), gridTimes_.end(), t) - gridTimes_.begin());
    return gridOffset_ + double(i - 1) + (t - g[i - 1]) / (g[i] - g[i - 1]);
  }
  return t / fxBeatSec_;
}

double Renderer::beatDurAt(double t) const {
  const size_t n = gridTimes_.size();
  if (n >= 2) {
    const double* g = gridTimes_.data();
    if (t <= g[0]) return g[1] - g[0];
    if (t >= g[n - 1]) return g[n - 1] - g[n - 2];
    const size_t i = size_t(std::upper_bound(gridTimes_.begin(), gridTimes_.end(), t) - gridTimes_.begin());
    return g[i] - g[i - 1];
  }
  return fxBeatSec_;
}

void Renderer::prepareV2() {
  const double sr = sampleRate_;
  for (Deck& deck : decks_) {
    DeckV2& v = deck.v2;
    bool any = false, sizesOk = true;
    for (int k = 0; k < 3; ++k) {
      if (!v.stemHas[k]) continue;
      any = true;
      if (v.stemQL[k].size() != deck.frames() || v.stemQR[k].size() != deck.frames()) sizesOk = false;
    }
    // A mismatched stem set falls back to the dry deck, never to silence.
    v.stemsOn = any && sizesOk && !deck.finished;
    v.filterV2 = !v.filterRes.empty() || !v.filterKnob.empty() || v.sweep.enabled || deck.rollFxActive;
    v.hpQLast = v.lpQLast = -1.f;
    v.phaser.reset();
    v.gate.reset();
    if (vc108Config_.unified && v.gate.enabled && !v.gate.stutter && !v.gateDepth.empty()) {
      // The shared script carries depth and a starting division. Derive the
      // final two-bar 1/8 -> 1/16 progression here for both JNI and host replay.
      const auto& e = v.gateDepth;
      const auto first = std::find_if(e.values.begin(), e.values.end(), [](float value) { return value > 0.f; });
      if (first != e.values.end()) {
        const size_t index = size_t(first - e.values.begin());
        v.gate.startSec = e.times[index > 0 ? index - 1 : 0];
        v.gate.endSec = e.times.back();
        v.gate.divisionEnd = std::min(16.f, 2.f * v.gate.division);
        v.gate.sweepDiv = v.gate.endSec > v.gate.startSec;
      }
    }
    v.pump.reset();
    v.riser.reset();
    v.impact.reset();
    v.impactActive = v.impact.enabled;
    v.riser.startSec = 1e18;
    {
      const Envelope& e = v.riserLevel;
      const size_t n = std::min(e.times.size(), e.values.size());
      for (size_t i = 0; i < n; ++i) {
        if (e.values[i] > 0.f) {
          v.riser.startSec = i > 0 ? e.times[i - 1] : e.times[i];
          break;
        }
      }
      if (v.riser.startSec > 1e15 && v.riser.explicitStartSec >= 0.0) {
        v.riser.startSec = v.riser.explicitStartSec;
      }
    }
    if (v.brake.enabled && !v.brakeProgress.empty()) {
      // Align span with brakeProgress envelope when explicit progress is supplied (worker thread).
      const Envelope& e = v.brakeProgress;
      const size_t n = std::min(e.times.size(), e.values.size());
      bool haveStart = false;
      double start = 0.0, end = 0.0;
      bool haveEnd = false;
      for (size_t i = 0; i < n; ++i) {
        if (!haveStart && e.values[i] > 0.f) {
          start = i > 0 ? e.times[i - 1] : e.times[i];
          haveStart = true;
        }
        if (haveStart && e.values[i] >= 1.f) {
          end = e.times[i];
          haveEnd = true;
          break;
        }
      }
      if (!haveEnd && n > 0) end = e.times[n - 1];
      if (haveStart && end - start > v.brake.lengthSec) {
        if (v.brake.mode == v2::BrakeMode::SPINBACK) {
          v.brake.setupSpinback(sr, start, end - start, v.brake.peakReverseSpeed, v.brake.silenceGapSec);
        } else if (v.brake.mode == v2::BrakeMode::TAPE_STOP) {
          v.brake.setupTapeStop(sr, start, end - start, v.brake.wowDepth, v.brake.wowRateHz,
                                v.brake.lpfStartHz, v.brake.lpfEndHz, v.brake.endFadeSec * 1000.0);
        } else {
          v.brake.setupBrakeEx(sr, start, end - start, float(v.brake.endRate),
                               v.brake.lpfStartHz, v.brake.lpfEndHz, v.brake.endFadeSec * 1000.0);
        }
      }
    }
    v.brake.reset();
    v.meter.setup(sr);
    v.matchDb = 0.f;
    v.match0 = v.match1 = 1.f;
    v.fxActive = v.phaser.enabled || v.gate.enabled || v.pump.enabled ||
                 v.riser.enabled || v.brake.enabled || v.impactActive;
  }

  // Beat grid: the longest run of regular knot intervals (knots are on the mix's beats).
  gridTimes_.clear();
  gridOffset_ = 0.0;
  {
    int bestDeck = -1;
    size_t bestStart = 0, bestLen = 0;
    std::vector<double> spacing;
    for (int d = 0; d < 2; ++d) {
      const Deck& deck = decks_[d];
      const size_t n = deck.knotTimes.size();
      if (n < 3) continue;
      spacing.assign(n - 1, 0.0);
      for (size_t i = 0; i + 1 < n; ++i) spacing[i] = deck.knotTimes[i + 1] - deck.knotTimes[i];
      std::vector<double> sorted = spacing;
      std::nth_element(sorted.begin(), sorted.begin() + sorted.size() / 2, sorted.end());
      const double med = sorted[sorted.size() / 2];
      if (!(med > 0.15 * sr && med < 2.0 * sr)) continue;
      size_t i = 0;
      while (i + 1 < n) {
        size_t j = i;
        while (j + 1 < n && spacing[j] > 0.6 * med && spacing[j] < 1.6 * med) ++j;
        if (j - i > bestLen) {
          bestLen = j - i;
          bestStart = i;
          bestDeck = d;
        }
        i = j + 1;
      }
    }
    if (bestDeck >= 0 && bestLen >= 2) {
      const Deck& deck = decks_[bestDeck];
      gridTimes_.resize(bestLen + 1);
      for (size_t k = 0; k <= bestLen; ++k) gridTimes_[k] = deck.knotTimes[bestStart + k] / sr;
      gridOffset_ = double(bestStart);
    }
  }

  busMeter_.setup(sr);
  outMeter_.setup(sr);
  guardDb_ = 0.f;
  guardLin_ = 1.f;
  lineLufs_ = -120.0;
  overlap_ = 0.f;
  deckLufs_[0] = deckLufs_[1] = -120.0;
  guardDbOut_.store(0.f, std::memory_order_relaxed);
  for (auto& v : stLufs_) v.store(-120.0, std::memory_order_relaxed);
  tpFir_.setup();
  constexpr int H = v2::TruePeakFir::kHistory;
  tpBufL_.resize(mixLeft_.size() + 2 * H);
  tpBufR_.resize(mixRight_.size() + 2 * H);
  tpBufCap_ = int(tpBufL_.size());
  std::fill_n(tpHistL_, 2 * H, 0.f);
  std::fill_n(tpHistR_, 2 * H, 0.f);
  tpDelayLen_ = truePeakDelayFrames();
  tpDelayL_.assign(tpDelayLen_, 0.f);
  tpDelayR_.assign(tpDelayLen_, 0.f);
  tpPeakRing_.assign(tpDelayLen_, 0.f);
  tpDelayHead_ = 0;
  tpDequeIdx_.resize(tpDelayLen_ + 1);
  tpDequeVal_.resize(tpDelayLen_ + 1);
  tpDequeHead_ = 0;
  tpDequeTail_ = 0;
  tpSampleCount_ = 0;
  limitGain_ = 1.f;
}

double Renderer::clubHandoverSec() const {
  if (vc108Config_.handoverFrame >= 0) return double(vc108Config_.handoverFrame) / sampleRate_;
  const auto& outgoing = decks_[0];
  if (!outgoing.gain.empty() && outgoing.gain.values.back() <= .001f) return outgoing.gain.times.back();
  if (outgoing.stopAt < 1e15) return outgoing.stopAt;
  return outgoing.knotTimes.empty() ? 0 : outgoing.knotTimes.back() / sampleRate_;
}

double Renderer::clubTrimStartSec() const {
  return vc108Config_.dryReleaseFrame >= 0 ? double(vc108Config_.dryReleaseFrame) / sampleRate_ : clubHandoverSec();
}

float Renderer::clubVocalTrim(int index, double time) const {
  const float trim = std::clamp(vc108Config_.decks[index].vocalMatchDb, -8.f, 0.f);
  if (trim == 0.f) return 1.f;
  const double handover = clubHandoverSec();
  const bool dry = index == 1 && vc108Config_.dryReleaseFrame >= 0;
  const double floorGlide = std::max(vc108BeatSec_, .100);
  const double start = dry ? std::max(0., std::min(clubTrimStartSec(), handover - floorGlide)) : handover;
  const double end = dry ? std::min(handover, start + 16 * vc108BeatSec_) : start + 16 * vc108BeatSec_;
  const float db = trim * (1.f - vc105::smooth(time, start, end));
  return std::exp2(db * .1660964f);
}

float Renderer::matchedIncomingGain(double time) const {
  return decks_[1].level * (clubInputGain(1, time) / kClubHeadroom);
}

float Renderer::clubInputGain(int index, double time) const {
  const float trim = index == 1 ? std::clamp(vc108Config_.deckBAutoTrimDb, -9.f, 9.f) : 0.f;
  if (trim == 0.f) return kClubHeadroom;
  const double start = clubTrimStartSec();
  const double seconds = vc108Config_.postHandoverTrimGlideSec > 0 ? vc108Config_.postHandoverTrimGlideSec : 32 * vc108BeatSec_;
  const float db = trim * (1.f - vc105::smooth(time, start, start + seconds));
  return kClubHeadroom * std::exp2(db * .1660964f);
}

void Renderer::fillStemInput(Deck& deck, int64_t from, int count, int64_t mixFrameBase, double refFrame,
                             double refHeard, double rate, int available, bool useHeardClock) {
  const double sr = sampleRate_;
  const int seam = deck.clubMicroSeam ? microLoopSeamSamples(sr, deck.microSeamMs)
                                      : loopSeamSamples(sr, deck.loopSeamMs);
  const double invRate = 1.0 / std::clamp(rate, 0.5, 2.0);
  const int index = int(&deck - decks_);
  const bool unmask = vc108Active_ && index == 1 && vc108Config_.vocalUnmaskAmount > 0.f;
  const bool split = deck.splitTimeline && deck.v2.stemsOn && deck.v2.stemHas[0];
  const bool hasStemGains = std::any_of(std::begin(deck.v2.stemGain), std::end(deck.v2.stemGain),
      [](const Envelope& lane) { return !lane.empty(); });
  auto heardAt = [&](int offset) { return (refFrame + (double(from + offset) - refHeard) * invRate) / sr; };
  auto gainsAt = [&](double time, std::array<float, 4>& gains) {
    for (size_t kind = 0; kind < gains.size(); ++kind) {
      const auto& lane = deck.v2.stemGain[kind];
      gains[kind] = !hasStemGains || lane.empty() ? 1.f : vc108Active_ ? lane.clubGainAt(time) : std::clamp(lane.at(time), 0.f, 4.f);
    }
    if (deck.v2.stemHas[0] && vc108Active_) gains[0] *= clubVocalTrim(index, time);
    if (deck.gracefulVocal) {
      const float backing = time >= deck.stopAt ? 0.f : deck.gain.empty() ? 1.f : deck.gain.at(time);
      gains[0] *= graceVocalGain(deck, time, double(vc108Config_.vocalReleaseEndFrame) / sr, sr);
      for (size_t kind = 1; kind < gains.size(); ++kind) gains[kind] *= backing;
    }
  };
  for (int base = 0; base < available; base += 32) {
    const int block = std::min(32, available - base);
    const double begin = heardAt(base), end = heardAt(base + block);
    const float trimStart = vc108Active_ ? clubInputGain(index, begin) : 1.f;
    const float trimEnd = vc108Active_ ? clubInputGain(index, end) : 1.f;
    std::array<float, 4> gainStart{}, gainEnd{};
    if (deck.v2.stemsOn) { gainsAt(begin, gainStart); gainsAt(end, gainEnd); }
    for (int sample = 0; sample < block; ++sample) {
      const int offset = base + sample;
      const auto position = from + offset;
      const float fraction = float(sample) / block;
      const double time = deck.clubRoll || unmask || useHeardClock ? heardAt(offset) : double(mixFrameBase + offset) / sr;
      vc108::Stereo signal;
      if (deck.v2.stemsOn) {
        std::array<float, 4> gain;
        for (size_t kind = 0; kind < gain.size(); ++kind) gain[kind] = gainStart[kind] + (gainEnd[kind] - gainStart[kind]) * fraction;
        if (split || unmask) {
          const auto voice = deck.stemGuide(0, position, seam, time);
          auto backingGain = gain;
          backingGain[0] = 0.f;
          if (split && !unmask && gain[0] == 1.f && gain[1] == 1.f && gain[2] == 1.f && gain[3] == 1.f &&
              (!deck.loopRoll && deck.sampleAt(position) == position)) {
            deck.readStems(position, seam, time, gain.data(), signal.left, signal.right);
          } else {
            deck.readStems(position, seam, time, backingGain.data(), signal.left, signal.right);
            if (unmask) {
              const auto& outgoing = decks_[0];
              vc108::Stereo guide;
              if (!outgoing.finished && time >= outgoing.activeStartFrame / sr && time < outgoing.stopAt) {
                const int64_t guidePosition = int64_t(std::floor(outgoing.playbackPosition(time * sr)));
                if (outgoing.v2.stemsOn && outgoing.v2.stemHas[0])
                  guide = outgoing.stemGuide(0, guidePosition, seam, time);
                else {
                  outgoing.read(guidePosition, seam, guide.left, guide.right);
                  guide = vc108Presence_.process(guide);
                }
                guide = guide * (outgoing.gain.empty() ? 1.f : outgoing.gain.at(time));
              }
              const auto bass = deck.stemGuide(2, position, seam, time) * gain[2];
              const auto drum = deck.stemGuide(1, position, seam, time) * gain[1];
              signal = vc108Unmask_.process(signal - bass - drum, guide, vc108Config_.vocalUnmaskAmount) + bass + drum;
            }
            signal = signal + voice * gain[0];
          }
        } else {
          deck.readStems(position, seam, time, gain.data(), signal.left, signal.right);
        }
      } else {
        if (deck.loopRoll) deck.readEffective(position, seam, time, signal.left, signal.right);
        else deck.read(position, seam, signal.left, signal.right);
        if (unmask) {
          const auto& outgoing = decks_[0];
          vc108::Stereo guide;
          if (!outgoing.finished && time >= outgoing.activeStartFrame / sr && time < outgoing.stopAt) {
            const auto guidePosition = int64_t(std::floor(outgoing.playbackPosition(time * sr)));
            if (outgoing.v2.stemsOn && outgoing.v2.stemHas[0]) guide = outgoing.stemGuide(0, guidePosition, seam, time);
            else {
              outgoing.read(guidePosition, seam, guide.left, guide.right);
              guide = vc108Presence_.process(guide);
            }
            guide = guide * (outgoing.gain.empty() ? 1.f : outgoing.gain.at(time));
          }
          signal = vc108Unmask_.process(signal, guide, vc108Config_.vocalUnmaskAmount);
        }
      }
      const float trim = trimStart + (trimEnd - trimStart) * fraction;
      inLeft_[offset] = signal.left * trim;
      inRight_[offset] = signal.right * trim;
    }
  }
  std::fill(inLeft_.begin() + available, inLeft_.begin() + count, 0.f);
  std::fill(inRight_.begin() + available, inRight_.begin() + count, 0.f);
}

void Renderer::loudnessPreBlock(int64_t frame, int frames) {
  const double sr = sampleRate_;
  const double tMid = (double(frame) + 0.5 * double(frames)) / sr;
  const float f0 = faderAt(decks_[0], tMid);
  const float f1 = faderAt(decks_[1], tMid);
  const double p0 = decks_[0].v2.meter.meanPower(kLoudCtrlSlots);
  const double p1 = decks_[1].v2.meter.meanPower(kLoudCtrlSlots);
  const bool ok0 = decks_[0].v2.meter.filled >= 5 && p0 > kLoudGatePower;
  const bool ok1 = decks_[1].v2.meter.filled >= 5 && p1 > kLoudGatePower;
  overlap_ = 0.f;
  lineLufs_ = -120.0;
  deckLufs_[0] = ok0 ? v2::LoudnessMeter::lufs(p0) : -120.0;
  deckLufs_[1] = ok1 ? v2::LoudnessMeter::lufs(p1) : -120.0;
  if (ok0 && ok1 && f0 > 1e-4f && f1 > 1e-4f) {
    // Crossfade progress from the faders; overlap = geometric / arithmetic mean
    // (1 at equal faders, 0 when one deck plays alone, so solo fades are untouched).
    const double x = double(f1) / double(f0 + f1);
    overlap_ = float(std::clamp(2.0 * std::sqrt(double(f0) * double(f1)) / double(f0 + f1), 0.0, 1.0));
    lineLufs_ = (1.0 - x) * deckLufs_[0] + x * deckLufs_[1];
  }
  const double blockSec = double(frames) / sr;
  const float alpha = float(1.0 - std::exp(-blockSec / 0.35));
  for (int d = 0; d < 2; ++d) {
    DeckV2& v = decks_[d].v2;
    float target = 0.f;
    if (overlap_ > 0.f) {
      // Gentle: half the distance to the A->B line, at most 1.5 dB, faded by the overlap.
      target = float(std::clamp(0.5 * (lineLufs_ - deckLufs_[d]), -1.5, 1.5)) * overlap_;
    }
    v.matchDb += (target - v.matchDb) * alpha;
    if (!(std::fabs(v.matchDb) < 3.f)) v.matchDb = 0.f;
    v.match0 = v.match1;
    v.match1 = std::pow(10.f, v.matchDb / 20.f);
  }
  stLufs_[0].store(decks_[0].v2.meter.shortTermLufs(), std::memory_order_relaxed);
  stLufs_[1].store(decks_[1].v2.meter.shortTermLufs(), std::memory_order_relaxed);
}

void Renderer::loudnessGuard(int64_t frame, int frames) {
  const double sr = double(sampleRate_);
  const double tMid = (double(frame) + 0.5 * double(frames)) / sr;
  for (int i = 0; i < frames; ++i) busMeter_.push(mixLeft_[i], mixRight_[i]);
  float desired = 0.f;
  const double pb = busMeter_.meanPower(kLoudCtrlSlots);
  if (overlap_ > 0.f && busMeter_.filled >= 5 && pb > kLoudGatePower) {
    const double lb = v2::LoudnessMeter::lufs(pb);
    double delta = lineLufs_ - lb;  // > 0: dip below the A->B line; < 0: bump above it
    const bool dropWindowActive = dropExemptEndSec_ > dropExemptStartSec_;
    const bool inPreDrop = dropWindowActive && tMid >= dropExemptStartSec_ && tMid < dropExemptEndSec_;
    const double barSec = 4.0 * beatDurAt(tMid);
    const bool inDropImpact = dropWindowActive && dropBumpLu_ > 0.f &&
        tMid >= dropExemptEndSec_ && tMid < dropExemptEndSec_ + barSec;
    if (inPreDrop && delta > 0.0) {
      // Pre-drop build tension: preserve deliberate dips (no upward boost).
      delta = 0.0;
    }
    // A dip of 8 LU or more is a deliberate move (breakdown, brake, kill): don't chase it.
    const double dipWeight = std::clamp((8.0 - delta) / 2.0, 0.0, 1.0);
    if (inDropImpact && delta < 0.0) {
      // Drop impact bar: allow +dropBumpLu above the A->B line without attenuation.
      delta = std::min(0.0, delta + double(dropBumpLu_));
    }
    delta = std::clamp(delta, -4.0, 3.0);
    if (targetLufs_ < 0.f) {
      double ceiling = std::max(std::max(deckLufs_[0], deckLufs_[1]), double(targetLufs_)) + 1.0;
      if (inDropImpact) ceiling += double(dropBumpLu_);
      if (lb + delta > ceiling) delta = ceiling - lb;
    }
    desired = float(delta * dipWeight * double(overlap_));
  }
  const double blockSec = double(frames) / double(sampleRate_);
  const float alpha = float(1.0 - std::exp(-blockSec / 0.3));
  float next = guardDb_ + (desired - guardDb_) * alpha;
  const float maxStep = float(8.0 * blockSec);  // slew limit: 8 dB/s
  next = std::clamp(next, guardDb_ - maxStep, guardDb_ + maxStep);
  if (!(std::fabs(next) < 6.f)) next = 0.f;
  const float lin0 = guardLin_;
  const float lin1 = std::pow(10.f, next / 20.f);
  const float invFrames = frames > 0 ? 1.f / float(frames) : 0.f;
  for (int i = 0; i < frames; ++i) {
    const float g = lin0 + (lin1 - lin0) * (float(i + 1) * invFrames);
    mixLeft_[i] *= g;
    mixRight_[i] *= g;
    outMeter_.push(mixLeft_[i], mixRight_[i]);
  }
  guardDb_ = next;
  guardLin_ = lin1;
  guardDbOut_.store(next, std::memory_order_relaxed);
  stLufs_[2].store(outMeter_.shortTermLufs(), std::memory_order_relaxed);
}

int Renderer::truePeakDelayFrames() const {
  return std::max(v2::TruePeakFir::kHistory, int(std::lround(0.003 * sampleRate_)));
}

int Renderer::limiterLatencyFrames() const {
  if (clubConfigured()) return vc108::LookaheadTruePeakLimiter::latencyForRate(sampleRate_);
  return (rack_ || truePeakExplicit_ || loudnessOn_) ? truePeakDelayFrames() : 0;
}

void Renderer::limitTruePeak(int frames) {
  if (frames <= 0) return;
  constexpr int H = v2::TruePeakFir::kHistory;
  const int D = tpDelayLen_;
  // Proactive guard: if render() is invoked before prepare() initializes the lookahead ring
  // (tpDelayLen_ <= 0 / tpBufCap_ == 0) or a host callback exceeds the pre-allocated scratch
  // capacity (frames + 2 * H > tpBufCap_), fall back cleanly to the allocation-free safety
  // limiter. The explicit capacity check documents the same bound as the vector-size checks
  // below, which stay as belt-and-braces against any unexpected reallocation.
  if (D <= 0 || tpBufCap_ < 2 * H + frames ||
      int(tpBufL_.size()) < 2 * H + frames ||
      int(tpBufR_.size()) < 2 * H + frames ||
      int(tpDelayL_.size()) < D ||
      int(tpDelayR_.size()) < D ||
      int(tpPeakRing_.size()) < D ||
      int(tpDequeIdx_.size()) < D + 1 ||
      int(tpDequeVal_.size()) < D + 1) {
    limit(frames);
    return;
  }
  const int dequeCapacity = D + 1;
  const float kCeiling = truePeakCeiling_;
  // Keep a -0.10 dB guard band below the hard ceiling so residual 3 ms attack
  // tail and 4x->8x polyphase intersample reconstruction stay <= -0.90 dBTP.
  const float kLimitCeiling = kCeiling * 0.988f;
  const float kKnee = kLimitCeiling * 0.89088f;
  const float attackCoeff = 1.f - std::exp(-4.6f / float(D));
  const float releaseCoeff = 1.f - std::exp(-1.f / (0.08f * float(sampleRate_)));

  // Center the FIR H samples behind the input so it can read 5 past and 6
  // future samples even when a callback contains only one frame.
  std::copy_n(tpHistL_, 2 * H, tpBufL_.data());
  std::copy_n(tpHistR_, 2 * H, tpBufR_.data());
  for (int i = 0; i < frames; ++i) {
    tpBufL_[2 * H + i] = std::isfinite(mixLeft_[i]) ? mixLeft_[i] : 0.f;
    tpBufR_[2 * H + i] = std::isfinite(mixRight_[i]) ? mixRight_[i] : 0.f;
  }
  std::copy_n(tpBufL_.data() + frames, 2 * H, tpHistL_);
  std::copy_n(tpBufR_.data() + frames, 2 * H, tpHistR_);

  for (int i = 0; i < frames; ++i) {
    float pk = std::max(tpFir_.peakAt(&tpBufL_[H + i]), tpFir_.peakAt(&tpBufR_[H + i]));
    if (!(pk < 1e6f)) pk = 1e6f;
    if (!(pk >= 0.f)) pk = 0.f;
    tpPeakRing_[tpDelayHead_] = pk;

    // Expire the oldest candidate before inserting, so the circular deque
    // always has a spare slot to distinguish full from empty.
    while (tpDequeHead_ != tpDequeTail_ && tpDequeIdx_[tpDequeHead_] <= tpSampleCount_ - D) {
      tpDequeHead_ = (tpDequeHead_ + 1) % dequeCapacity;
    }
    while (tpDequeHead_ != tpDequeTail_) {
      const int back = (tpDequeTail_ == 0) ? D : tpDequeTail_ - 1;
      if (tpDequeVal_[back] > pk) break;
      tpDequeTail_ = back;
    }
    tpDequeIdx_[tpDequeTail_] = tpSampleCount_++;
    tpDequeVal_[tpDequeTail_] = tpPeakRing_[tpDelayHead_];
    tpDequeTail_ = (tpDequeTail_ + 1) % dequeCapacity;
    const float windowMax = tpDequeVal_[tpDequeHead_];

    float target = 1.f;
    if (windowMax > kLimitCeiling) {
      target = kLimitCeiling / windowMax;
    } else if (windowMax > kKnee) {
      const float over = (windowMax - kKnee) / (kLimitCeiling - kKnee);
      target = 1.f - over * over * 0.08f;
    }
    if (target < limitGain_) limitGain_ += (target - limitGain_) * attackCoeff;
    else limitGain_ += (target - limitGain_) * releaseCoeff;

    const float dL = tpDelayL_[tpDelayHead_];
    const float dR = tpDelayR_[tpDelayHead_];
    tpDelayL_[tpDelayHead_] = tpBufL_[2 * H + i];
    tpDelayR_[tpDelayHead_] = tpBufR_[2 * H + i];
    tpDelayHead_ = (tpDelayHead_ + 1) % D;
    const float gl = std::clamp(dL * limitGain_, -kCeiling, kCeiling);
    const float gr = std::clamp(dR * limitGain_, -kCeiling, kCeiling);
    mixLeft_[i] = std::fabs(gl) < 1e-20f ? 0.f : gl;
    mixRight_[i] = std::fabs(gr) < 1e-20f ? 0.f : gr;
  }
}

}  // namespace bitchord::loopmix
