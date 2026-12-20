// BitChord: randomised transport stress for the continuous engine, through the same output ring the app uses.
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.
//
// A listener who skips, seeks, pauses, edits the queue and sets the sleep timer at every possible moment of a
// mix. Songs are steady tones, so what is heard can be checked sample by sample: which song, at which
// position, with no click, no hole and no read of a tape that is gone (run it under ASan/UBSan).
//
//   engine_stress_test [seeds] [firstSeed]
#include "loopmix/output_ring.h"

#ifdef NDEBUG
#error This standalone test requires assertions enabled
#endif
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <memory>
#include <random>
#include <string>
#include <vector>

using namespace bitchord::loopmix;
using Type = EngineEvent::Type;

namespace {
constexpr int kRate = 48000;
constexpr float kLevel = .2f;
constexpr int kSettle = 4800;  // a transport cross-fade and the limiter's delay, with room to spare
// Two summed tones move at most ~.011 a sample; their joins and fades stay under this too.
constexpr float kClick = .03f;

struct Song { std::shared_ptr<TapeSource> tape; double hz; };

Song makeSong(int n, std::mt19937& rng) {
  const double hz = 80 + 10 * (n % 12);
  // Whole cycles, so a gapless join is continuous and any step heard is the engine's.
  const int cycles = int(hz * (4 + int(rng() % 4)));
  const int frames = int(std::llround(cycles * kRate / hz));
  std::vector<float> pcm(size_t(frames) * 2);
  for (int i = 0; i < frames; ++i) pcm[2 * i] = pcm[2 * i + 1] = kLevel * float(std::sin(2 * M_PI * hz * i / kRate));
  Song s{std::make_shared<TapeSource>(), hz};
  s.tape->openOwned(std::move(pcm), kRate, "song" + std::to_string(n));
  return s;
}

struct Listener {
  OutputRing ring;
  std::mt19937 rng;
  unsigned seed;
  std::string trace;
  int failures = 0;

  int made = 0;
  Song current, next;       // what the event stream says is sounding, and what stands by
  bool hasNext = false;
  int64_t generation = 0;
  bool started = false, ended = false;
  int64_t armedHash = 0;
  float last = 0;
  bool haveLast = false;
  int quiet = 0, mixes = 0, fades = 0, gaps = 0;
  int settled = 0;  // frames heard since the last change of any kind
  long checked = 0;

  explicit Listener(unsigned s) : rng(s), seed(s) {}
  int pick(int n) { return int(rng() % unsigned(n)); }
  void note(const std::string& what) {
    trace += " " + what + "@" + std::to_string(ring.played.load());
    if (trace.size() > 900) trace.erase(0, trace.size() - 900);
  }
  void fail(const std::string& what) {
    if (++failures <= 3)
      std::fprintf(stderr, "FAIL seed=%u frame=%lld %s\n   ops:%s\n", seed, (long long)ring.played.load(), what.c_str(), trace.c_str());
  }

  // ---- what the control worker does ----
  void events() {
    EngineEvent e;
    while (ring.engine.popEvent(e)) {
      if (e.type != Type::SCRIPT_ARMED && e.type != Type::FALLBACK_ARMED && e.type != Type::FALLBACK_REFUSED &&
          e.type != Type::SWAP_REFUSED && e.type != Type::SCRIPT_TIMELINE) settled = -OutputRing::kFrames;
      switch (e.type) {
        case Type::SCRIPT_STARTED:
          if (started) fail("second start without a handover");
          started = true; break;
        case Type::HANDOVER:
          if (!started) fail("handover of a mix that never started");
          started = false; ++mixes;
          land(e); break;
        case Type::FALLBACK_STARTED: ++fades; break;
        case Type::GAPLESS_BOUNDARY: ++gaps; land(e); break;
        case Type::QUEUE_ENDED: ended = true; break;
        default: break;
      }
    }
    ring.engine.collectRetired();
    const auto m = ring.engine.liveMix();
    if (m.state != LiveMix::NONE && !(m.origin <= m.firstIn && m.firstIn <= m.takeover && m.takeover <= m.outSilent &&
        m.outSilent <= m.end)) fail("live mix out of order");
  }
  void land(const EngineEvent& e) {
    // The boundary must name a song this listener queued. After an edit that arrived too late (the mix was
    // already committed) that is the earlier one, which is why the event has to name it.
    const std::string in = e.trackInId;
    const auto found = std::find_if(queued.rbegin(), queued.rend(), [&](const Song& s) { return s.tape->id() == in; });
    if (found == queued.rend()) { fail("boundary into an unknown song " + in); return; }
    late += !hasNext || in != next.tape->id();
    current = *found;
    hasNext = false;
    // Rendered up to half a second before it is heard.
    if (ended) resumeAt = e.engineFrame + kSettle;
  }
  int64_t resumeAt = -1;
  std::deque<Song> queued;  // the last few songs given to the engine as next
  int late = 0;

  void queueNext() {
    next = makeSong(made++, rng);
    if (!ring.engine.loadNextDeck(next.tape, 0)) fail("next refused");
    hasNext = true;
    queued.push_back(next);
    if (queued.size() > 8) queued.pop_front();
  }
  void move(bool skip) {
    ring.stop = true;
    Song to = skip && hasNext && pick(2) ? next : makeSong(made++, rng);
    const int64_t at = pick(3) ? 0 : pick(int(to.tape->totalFrames() - kRate));
    ring.requestMove(to.tape, at, skip);
    if (!ring.flushMove()) { fail("move refused"); return; }
    EngineEvent stale; while (ring.engine.popEvent(stale)) {}
    current = to; hasNext = false; started = false; ended = false; resumeAt = -1; settled = 0; ++generation;
    note(skip ? "skip" : "play");
  }
  void seek() {
    ring.stop = true;
    const int64_t total = current.tape->totalFrames();
    const int64_t at = pick(4) == 0 ? total - pick(kRate) : pick(int(total));
    if (!ring.flushSeekActive(current.tape->id(), at)) {
      // The render thread is already past the boundary: the app falls back to a full move.
      if (!pick(2)) return;
      move(false); return;
    }
    EngineEvent stale; while (ring.engine.popEvent(stale)) {}
    started = false; ended = false; resumeAt = -1; settled = 0;
    note("seek" + std::to_string(at));
  }
  void withdraw(bool clear) {
    ring.engine.withdrawScript(generation++, clear);
    if (clear) hasNext = false;
    note(clear ? "withdraw+clear" : "withdraw");
  }
  void fade() {
    const int64_t from = ring.engine.currentSourceFrame() + pick(kRate * 2) - kRate / 4;
    const int64_t len = std::min<int64_t>(kRate / 4 + pick(kRate * 2), current.tape->totalFrames() - from);
    if (from >= 0 && len > 0) ring.engine.armFallbackFade(generation, from, len);
    note("fade" + std::to_string(from));
    if (hasNext && from > ring.engine.currentSourceFrame() && pick(4))
      play(int(from - ring.engine.currentSourceFrame()) + pick(int(std::max<int64_t>(1, len * 3 / 2))));
  }
  void arm() {
    if (!hasNext) return;
    const int64_t total = current.tape->totalFrames();
    const int len = kRate / 2 + pick(kRate * 3 / 2);
    const int64_t from = ring.engine.currentSourceFrame() + kRate / 4 + pick(kRate * 2);
    if (from + len + 9600 > total) return;
    auto r = std::make_unique<Renderer>(kRate);
    Vc108RackSettings club; club.unified = true; club.beatSec = .5;
    if (!r->setVc108Rack(club)) { fail("rack"); return; }
    const double sec = double(len) / kRate;
    for (int d = 0; d < 2; ++d) {
      auto& deck = r->deck(d);
      const auto& tape = d ? next.tape : current.tape;
      const int64_t start = d ? 0 : from;
      const int span = len + 4800;
      deck.bindTape(tape->data() + start * 2, span);
      deck.regionStart = double(start) / kRate;
      deck.knotTimes = {0, double(span)}; deck.knotPositions = {0, double(span)};
      deck.runOn = true; deck.level = 1; deck.stopAt = d ? 1e9 : sec;
      for (int k = 0; k <= 16; ++k) {
        const double u = k / 16.;
        deck.gain.times.push_back(u * sec);
        deck.gain.values.push_back(float(d ? std::sin(u * M_PI / 2) : std::cos(u * M_PI / 2)));
      }
    }
    if (!r->setExternalLimiter(true)) return;
    r->prepare();
    std::string err;
    auto script = prepareContinuousScript(std::move(r), "mix" + std::to_string(made) + "-" + std::to_string(generation), generation, 0, sec, sec,
                                          current.tape, next.tape, err);
    if (!script) { fail("script " + err); return; }
    script->anchorToActiveDeck = true;
    script->originEngineFrame = ring.engine.engineFrame() + (from - ring.engine.currentSourceFrame());
    script->horizonEngineFrame += script->originEngineFrame;
    script->endEngineFrame += script->originEngineFrame;
    ring.engine.armScript(std::move(script));
    note("arm" + std::to_string(from) + "+" + std::to_string(len));
    // Mostly, be somewhere inside the mix (or just past it) when the next thing happens.
    if (pick(4)) play(int(from - ring.engine.currentSourceFrame()) + OutputRing::kFrames + pick(len * 3 / 2));
  }

  // ---- what the speaker hears ----
  void play(int frames) {
    while (frames > 0) {
      while (ring.ready.load() - ring.played.load() < OutputRing::kFrames && ring.produce()) {}
      const int64_t head = ring.played.load();
      const int n = std::min(frames, 480);
      for (int i = 0; i < n; ++i) {
        const float x = ring.data(head + i)[0];
        if (!std::isfinite(x) || std::abs(x) > 1.f) { fail("bad sample"); break; }
        if (haveLast && std::abs(x - last) > kClick) fail("click " + std::to_string(last) + " -> " + std::to_string(x));
        last = x; haveLast = true;
        quiet = std::abs(x) < .002f ? quiet + 1 : 0;
      }
      const int64_t before = ring.advance(head);
      const int64_t source = ring.advance(head + n);
      if (source < before && settled > kSettle) fail("position ran back");
      settled += n;
      // One song alone: the sample heard is that song's, at exactly the position reported.
      const auto state = ring.engine.liveMix().state;
      if (state == LiveMix::RUNNING || state == LiveMix::FALLBACK_RUNNING) settled = -OutputRing::kFrames;
      if (settled > kSettle && !ended) {
        const float want = kLevel * float(std::sin(2 * M_PI * current.hz * double(source) / kRate));
        if (std::abs(want - last) > .002f)
          fail("heard " + std::to_string(last) + ", " + current.tape->id() + " at " + std::to_string(source) + " is " + std::to_string(want));
        ++checked;
      }
      events();
      if (resumeAt >= 0 && ring.played.load() >= resumeAt) { ended = false; resumeAt = -1; quiet = 0; }
      if (quiet > 1200 && !ended) { fail("silence while a song should sound"); quiet = 0; }
      if (ended) quiet = 0;
      frames -= n;
    }
  }

  void run(int ops) {
    current = makeSong(made++, rng);
    ring.requestMove(current.tape, 0, false);
    if (!ring.flushMove()) { fail("first move"); return; }
    play(480);
    for (int i = 0; i < ops; ++i) {
      switch (pick(16)) {
        case 0: move(true); break;
        case 1: move(false); break;
        case 2: case 3: seek(); break;
        case 4: case 5: case 6: if (!hasNext) { queueNext(); note("next"); } break;
        case 7: withdraw(true); queueNext(); note("edit"); break;   // "play next" / reorder
        case 8: withdraw(true); break;                                // sleep timer at end of song
        case 9: withdraw(false); break;
        case 10: case 11: fade(); break;
        case 12: case 13: case 14: arm(); break;
        default: for (int k = 0, n = 2 + pick(6); k < n; ++k) pick(2) ? seek() : move(pick(2)); break;  // mashing
      }
      // Anything from "before the render thread wakes" to "well into the mix".
      static const int waits[] = {0, 0, 480, 960, 4800, 12000, 24000, 48000, 96000};
      play(waits[pick(9)]);
      if (ended && pick(2)) { move(false); }
    }
    // Leave it alone: it must end up playing exactly one song, or have reached the end.
    play(kRate / 10);
  }
};
}  // namespace

int main(int argc, char** argv) {
  const int seeds = argc > 1 ? std::atoi(argv[1]) : 200;
  const unsigned first = argc > 2 ? unsigned(std::atoi(argv[2])) : 1;
  int failed = 0;
  long mixes = 0, fades = 0, gaps = 0, checked = 0, late = 0;
  for (unsigned s = first; s < first + unsigned(seeds); ++s) {
    auto listener = std::make_unique<Listener>(s);
    listener->run(60);
    failed += listener->failures > 0;
    mixes += listener->mixes; fades += listener->fades; gaps += listener->gaps; checked += listener->checked; late += listener->late;
  }
  std::printf("seeds=%d failed=%d mixes=%ld fades=%ld joins=%ld positions=%ld late_edits=%ld\n", seeds, failed, mixes, fades, gaps, checked, late);
  // A run in which nothing ever mixed proves nothing.
  return failed == 0 && mixes > 0 && fades > 0 && gaps > 0 && checked > 0 && late > 0 ? 0 : 1;
}
