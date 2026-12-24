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
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <deque>
#include <memory>
#include <random>
#include <string>
#include <thread>
#include <vector>

using namespace bitchord::loopmix;
using Type = EngineEvent::Type;

namespace {
constexpr int kRate = 48000;
constexpr float kLevel = .2f;
constexpr int kSettle = 4800;  // a transport cross-fade and the limiter's delay, with room to spare
// Two summed tones move at most ~.011 a sample; their joins and fades stay under this too.
constexpr float kClick = .03f;

struct Song { std::shared_ptr<TapeSource> tape; double hz; uint64_t token = 0; };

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

// A two-deck fade script from [out] at [from] into [in] at 0, [len] frames long, left for the caller to place.
// Null with an empty [err] when the club bus refuses to be external (nothing worth failing for).
std::shared_ptr<PreparedScript> fadeScript(const std::shared_ptr<TapeSource>& out, const std::shared_ptr<TapeSource>& in,
                                           int64_t from, int len, const std::string& id, int64_t generation, std::string& err) {
  auto r = std::make_unique<Renderer>(kRate);
  Vc108RackSettings club; club.unified = true; club.beatSec = .5;
  if (!r->setVc108Rack(club)) { err = "rack"; return {}; }
  const double sec = double(len) / kRate;
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const auto& tape = d ? in : out;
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
  if (!r->setExternalLimiter(true)) return {};
  r->prepare();
  auto script = prepareContinuousScript(std::move(r), id, generation, 0, sec, sec, out, in, err);
  return script;
}

struct Listener {
  OutputRing ring;
  std::mt19937 rng;
  unsigned seed;
  std::string trace;
  int failures = 0;
  bool callbackPrepared = false;
  uint64_t contractViolations = 0, directSoloReads = 0;

  int made = 0;
  uint64_t tokens = 0;  // one per deck load, as the player draws them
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
    next.token = ++tokens;
    if (!ring.engine.loadNextDeck(next.tape, 0, 1.f, next.token)) fail("next refused");
    hasNext = true;
    queued.push_back(next);
    if (queued.size() > 8) queued.pop_front();
  }
  void move(bool skip) {
    ring.stop = true;
    Song to = skip && hasNext && pick(2) ? next : makeSong(made++, rng);
    const int64_t at = pick(3) ? 0 : pick(int(to.tape->totalFrames() - kRate));
    to.token = ++tokens;
    ring.requestMove(to.tape, at, skip, 1.f, to.token);
    if (!ring.flushMove()) { fail("move refused"); return; }
    EngineEvent stale; while (ring.engine.popEvent(stale)) {}
    current = to; hasNext = false; started = false; ended = false; resumeAt = -1; settled = 0; ++generation;
    note(skip ? "skip" : "play");
  }
  void seek() {
    ring.stop = true;
    const int64_t total = current.tape->totalFrames();
    const int64_t at = pick(4) == 0 ? total - pick(kRate) : pick(int(total));
    if (!ring.flushSeekActive(current.tape->id(), at, 1.f, current.token)) {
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
    std::string err;
    auto script = fadeScript(current.tape, next.tape, from, len, "mix" + std::to_string(made) + "-" + std::to_string(generation), generation, err);
    if (!script) { if (!err.empty()) fail("script " + err); return; }
    script->outToken = current.token; script->inToken = next.token;
    script->anchorToActiveDeck = true;
    script->originEngineFrame = ring.engine.engineFrame() + (from - ring.engine.currentSourceFrame());
    script->horizonEngineFrame += script->originEngineFrame;
    script->endEngineFrame += script->originEngineFrame;
    std::atomic<bool> pumping{false};
    std::thread pump;
    if (callbackPrepared) {
      // This harness otherwise interleaves control and producer on one thread. Strict arm waits for
      // off-callback prebuffering, so let the producer advance the old script meanwhile as EngineOutput does.
      pumping.store(true, std::memory_order_release);
      pump = std::thread([&] {
        // play() keeps the listener's sounding song, settle checks and handover events current.
        // Consume one 480-frame block per 10 ms of wall time, not as fast as the CPU can render:
        // an unpaced pump drains whole scripts before a real output thread would finish them.
        using Clock = std::chrono::steady_clock;
        while (pumping.load(std::memory_order_acquire)) {
          const auto start = Clock::now();
          play(OutputRing::kBlock);
          std::this_thread::sleep_until(start + std::chrono::milliseconds(10));
        }
      });
    }
    const bool armed = ring.engine.armScript(std::move(script));
    if (pump.joinable()) {
      pumping.store(false, std::memory_order_release);
      pump.join();
    }
    if (callbackPrepared && !armed) fail("callback-prepared arm refused");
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
    if (callbackPrepared) ring.engine.setCallbackPrepared(true);
    current = makeSong(made++, rng);
    current.token = ++tokens;
    ring.requestMove(current.tape, 0, false, 1.f, current.token);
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


// ---- directed checks: what the random listener can only hit by luck ----
int directedFailures = 0;
#define CHECK(cond) do { if (!(cond)) { std::fprintf(stderr, "FAIL %s:%d %s\n", __FILE__, __LINE__, #cond); ++directedFailures; } } while (0)

std::shared_ptr<TapeSource> tone(const std::string& id, double hz, double seconds) {
  const int frames = int(seconds * kRate);
  std::vector<float> pcm(size_t(frames) * 2);
  for (int i = 0; i < frames; ++i) pcm[2 * i] = pcm[2 * i + 1] = kLevel * float(std::sin(2 * M_PI * hz * i / kRate));
  auto tape = std::make_shared<TapeSource>();
  tape->openOwned(std::move(pcm), kRate, id);
  return tape;
}

// Render and release [frames] the way the speaker would, returning every event the engine raised.
std::vector<EngineEvent> playFrames(OutputRing& ring, int64_t frames) {
  std::vector<EngineEvent> events;
  for (int64_t done = 0; done < frames; done += OutputRing::kBlock) {
    while (ring.ready.load() - ring.played.load() < OutputRing::kFrames && ring.produce()) {}
    ring.advance(ring.played.load() + OutputRing::kBlock);
    EngineEvent e;
    while (ring.engine.popEvent(e)) events.push_back(e);
  }
  return events;
}

bool has(const std::vector<EngineEvent>& events, Type type, const char* detail = nullptr) {
  return std::any_of(events.begin(), events.end(), [&](const EngineEvent& e) {
    return e.type == type && (!detail || std::string(e.detail) == detail);
  });
}

// [A, A]: one song queued twice in a row is two decks with one path. Only the deck a seek or a script was made
// for may take it; after the handover to the second occurrence, the first one's token is stale.
void duplicateDecksAreTokenIdentified() {
  auto ring = std::make_unique<OutputRing>();
  auto first = tone("A", 220, 12), second = tone("A", 220, 12);
  ring->requestMove(first, 0, false, 1.f, 1);
  CHECK(ring->flushMove());
  CHECK(ring->engine.loadNextDeck(second, 0, 1.f, 2));
  const int64_t from = 4 * kRate;
  std::string err;
  auto script = fadeScript(first, second, from, kRate, "ab", 1, err);
  CHECK(script != nullptr);
  if (!script) return;
  script->outToken = 1; script->inToken = 2; script->anchorToActiveDeck = true;
  script->originEngineFrame = from; script->horizonEngineFrame += from; script->endEngineFrame += from;
  CHECK(ring->engine.armScript(std::move(script)));
  const auto events = playFrames(*ring, 6 * kRate);
  CHECK(has(events, Type::HANDOVER));
  // Before the handover occurrence 1 is the active deck; after it, occurrence 2 is, under the same path.
  CHECK(!ring->flushSeekActive("A", 1000, 1.f, 1));
  CHECK(ring->flushSeekActive("A", 1000, 1.f, 2));
  // A script prepared against occurrence 1 is refused by the deck that took its place...
  err.clear();
  auto stale = fadeScript(second, first, 3 * kRate, kRate, "stale", 2, err);
  CHECK(stale != nullptr);
  if (!stale) return;
  stale->outToken = 1; stale->inToken = 2; stale->anchorToActiveDeck = true;
  stale->originEngineFrame = ring->engine.engineFrame() + 3 * kRate; stale->horizonEngineFrame += stale->originEngineFrame;
  stale->endEngineFrame += stale->originEngineFrame;
  CHECK(ring->engine.armScript(std::move(stale)));
  ring->engine.drainStopped();
  CHECK(!ring->engine.hasArmedScript());
  EngineEvent e; bool refused = false;
  while (ring->engine.popEvent(e)) refused |= e.type == Type::SWAP_REFUSED && std::string(e.detail) == "out_changed";
  CHECK(refused);
  // ...and the same script made for occurrence 2 is taken.
  err.clear();
  auto fresh = fadeScript(second, first, 3 * kRate, kRate, "fresh", 3, err);
  CHECK(fresh != nullptr);
  if (!fresh) return;
  fresh->outToken = 2; fresh->inToken = 3; fresh->anchorToActiveDeck = true;
  fresh->originEngineFrame = ring->engine.engineFrame() + 3 * kRate; fresh->horizonEngineFrame += fresh->originEngineFrame;
  fresh->endEngineFrame += fresh->originEngineFrame;
  CHECK(ring->engine.armScript(std::move(fresh)));
  ring->engine.drainStopped();
  CHECK(ring->engine.hasArmedScript());
}

// A seek that would leave an armed mix less than 0.1 s from its start, or already past its 350 ms commit
// horizon, withdraws it whole; one that leaves it room keeps it.
void seekWithdrawsALateMix() {
  struct Case { int64_t leadFrames; bool kept; };
  const Case cases[] = {{2 * kRate, true}, {kRate * 4 / 10, true}, {kRate * 2 / 10, false},
                        {kRate / 20, false}, {-1000, false}};
  for (const auto& c : cases) {
    auto ring = std::make_unique<OutputRing>();
    auto a = tone("A", 220, 12), b = tone("B", 330, 12);
    ring->requestMove(a, 0, false, 1.f, 1);
    CHECK(ring->flushMove());
    CHECK(ring->engine.loadNextDeck(b, 0, 1.f, 2));
    const int64_t from = 6 * kRate;
    std::string err;
    auto script = fadeScript(a, b, from, kRate, "late", 1, err);
    CHECK(script != nullptr);
    if (!script) continue;
    script->outToken = 1; script->inToken = 2; script->anchorToActiveDeck = true;
    script->originEngineFrame = from; script->horizonEngineFrame += from; script->endEngineFrame += from;
    CHECK(ring->engine.armScript(std::move(script)));
    CHECK(ring->flushSeekActive("A", from - c.leadFrames, 1.f, 1));
    if (ring->engine.hasArmedScript() != c.kept)
      std::fprintf(stderr, "lead %lld frames: armed=%d, want %d\n", (long long)c.leadFrames, int(ring->engine.hasArmedScript()), int(c.kept));
    CHECK(ring->engine.hasArmedScript() == c.kept);
  }
}

// A mix as the engine would read it: [a] and [b] are the two decks' fader lanes (value at 0 and at the end).
std::unique_ptr<Renderer> twoDecks(int64_t frames) {
  auto r = std::make_unique<Renderer>(kRate);
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    deck.knotTimes = {0, double(frames)}; deck.knotPositions = {0, double(frames)};
    deck.prepareKnotRateCurves();
    deck.runOn = true; deck.level = 1; deck.stopAt = 1e9;
  }
  return r;
}
void ramp(Envelope& lane, double seconds, float from, float to, bool exponential = false) {
  lane.times = {0., seconds}; lane.values = {from, to}; lane.exponential = exponential;
}

// Who takes the room is read off the script's lanes: filters and stems count, not only faders.
void takeoverFollowsFiltersAndStems() {
  const int64_t frames = 4 * kRate;
  const double sec = 4.0;
  {  // (a) Filter-led handover, faders wide open: A closes down to 200 Hz while B opens up from 8 kHz.
    auto r = twoDecks(frames);
    ramp(r->deck(0).lowPassHz, sec, 20000.f, 200.f, true);
    ramp(r->deck(1).highPassHz, sec, 8000.f, 20.f, true);
    const auto t = readScriptTimeline(*r, frames, kRate);
    CHECK(t.firstIn == 0);  // B is heard from its first sample...
    CHECK(t.takeover > frames * 4 / 10 && t.takeover < frames * 7 / 10);  // ...but takes the room near the crossover.
    CHECK(t.takeover <= t.outSilent);
  }
  {  // (b) A natural fade-out: both faders and filters stay open (A decays in its own audio). No crossover.
    auto r = twoDecks(frames);
    ramp(r->deck(0).gain, sec, 1.f, 1.f);
    ramp(r->deck(1).gain, sec, 1.f, 1.f);
    const auto t = readScriptTimeline(*r, frames, kRate);
    CHECK(t.firstIn == 0);
    CHECK(t.takeover == frames);  // at the handover, never at B's first sample
  }
  {  // (b') Ordinary equal-power fader blends still cross in the middle.
    auto r = twoDecks(frames);
    for (int k = 0; k <= 16; ++k) {
      const double u = k / 16.;
      r->deck(0).gain.times.push_back(u * sec); r->deck(0).gain.values.push_back(float(std::cos(u * M_PI / 2)));
      r->deck(1).gain.times.push_back(u * sec); r->deck(1).gain.values.push_back(float(std::sin(u * M_PI / 2)));
    }
    const auto t = readScriptTimeline(*r, frames, kRate);
    CHECK(t.takeover >= frames * 4 / 10 && t.takeover <= frames * 6 / 10);
  }
  {  // (c) Stems: A with vocals and drums muted is half as present as B with all four, so B has the room at once;
     // the same pair with every stem open has no crossover until the handover.
    for (const bool muted : {true, false}) {
      auto r = twoDecks(frames);
      for (int d = 0; d < 2; ++d) r->deck(d).v2.stemsOn = true;
      if (muted) {
        ramp(r->deck(0).v2.stemGain[0], sec, 0.f, 0.f);
        ramp(r->deck(0).v2.stemGain[1], sec, 0.f, 0.f);
      }
      const auto t = readScriptTimeline(*r, frames, kRate);
      CHECK(t.takeover == (muted ? 0 : frames));
    }
  }
}

// A seek/move landing must never step: whatever ring headroom (`ahead`) existed at the move, the
// heard stream goes from the last old frame into the new audio with no per-sample step over kClick
// and no non-finite samples. Covers the short-ahead branch where the tail fade used to end before
// the limiter-delayed new audio arrived (full-level onset from silence). Prints a landing hash per
// case; for ahead >= latency + 480 the hash matched the pre-fix build bit for bit
// (compared by hand when this was fixed; it is printed, not asserted).
void seekTailLandingIsSmooth() {
  auto sineTape = tone("song1", 92.0, 14.0);
  std::shared_ptr<TapeSource> flatTape;
  {
    std::vector<float> pcm(size_t(700000) * 2, 0.19f);  // loud DC: at a peak everywhere, no zero-crossing
    flatTape = std::make_shared<TapeSource>();
    flatTape->openOwned(std::move(pcm), kRate, "flat");
  }
  const char* kindNames[] = {"seek", "move-skip", "move", "second-seek"};
  const int64_t limit = 172800;  // 3600 ms: sine92 sample there is 0.1902, flat is 0.19
  for (const auto& tape : {sineTape, flatTape}) {
    const int latency = [&] { OutputRing r; return r.engine.limiterLatencyFrames(); }();
    const int64_t aheads[] = {0, 1, 2, 3, 100, latency - 1, latency, latency + 1, 480,
                              latency + 479, latency + 480, 1000, 1439, 1440, 2879, 2880};
    for (int k = 0; k < 4; ++k) {
      const int wanted = k == 1 ? OutputRing::kSkip : OutputRing::kSeek;
      for (int64_t ahead : aheads) {
        if (ahead > wanted && k != 1) continue;
        OutputRing ring;
        ring.requestMove(tape, 0, false, 1.f, 1);
        CHECK(ring.flushMove());
        while (ring.ready.load() - ring.played.load() < OutputRing::kFrames && ring.produce()) {}
        const int64_t ready0 = ring.ready.load();
        if (ahead > ready0 - 4800) continue;
        const int64_t at = ready0 - ahead;
        ring.advance(at);
        float prev = at > 0 ? ring.data(at - 1)[0] : 0.f;
        if (k == 3) {  // second seek mid-fade: two of the first fade's three blocks exist, [ahead] of them unheard
          if (ahead > 900) continue;
          CHECK(ring.flushSeekActive(tape->id(), 100000, 1.f, 1));
          CHECK(ring.produce() && ring.produce());
          ring.advance(ring.ready.load() - ahead);
          CHECK(ring.ready.load() - ring.played.load() == ahead);
          prev = ring.data(ring.played.load() - 1)[0];
        }
        const int64_t readyOld = ring.ready.load();
        bool ok = false;
        if (k == 1) { ring.requestMove(tape, limit, true, 1.f, 2); ok = ring.flushMove(); }
        else if (k == 2) { ring.requestMove(tape, limit, false, 1.f, 2); ok = ring.flushMove(); }
        else ok = ring.flushSeekActive(tape->id(), limit, 1.f, 1);  // seek and second-seek
        CHECK(ok);
        if (!ok) continue;
        for (int b = 0; b < 20; ++b) ring.produce();
        float worst = 0.f, peak = 0.f;
        uint64_t hash = 1469598103934665603ull;
        for (int64_t i = 0; i < 2880; ++i) {
          const float x = ring.data(readyOld + i)[0];
          CHECK(std::isfinite(x));
          peak = std::max(peak, std::abs(x));
          worst = std::max(worst, std::abs(x - prev));
          prev = x;
          uint32_t bits; std::memcpy(&bits, &x, 4);
          hash = (hash ^ bits) * 1099511628211ull;
        }
        std::printf("SEEKLAND kind=%s tape=%s ahead=%lld maxStep=%.7f peak=%.4f hash=%016llx\n",
                    kindNames[k], tape->id().c_str(), (long long)ahead, worst, peak, (unsigned long long)hash);
        CHECK(worst <= kClick);
        // Old and new overlap after the limiter: never louder than the equal-power crossfade allows.
        CHECK(peak <= 0.2f * 1.4143f);
      }
    }
  }
  // A first play has no old sound to fade from: its opening must not be softened.
  OutputRing first;
  first.requestMove(flatTape, 0, false, 1.f, 1);
  CHECK(first.flushMove());
  CHECK(first.produce());
  std::printf("FIRSTPLAY %.7f\n", first.data(first.engine.limiterLatencyFrames() + 8)[0]);
  CHECK(std::abs(first.data(first.engine.limiterLatencyFrames() + 8)[0] - 0.19f) < 1e-4f);
}

// Before anything was heard there is only silence to come from: a first play inside a song, and a move or seek
// that replaces audio rendered but never played, must not step in at full level.
void unheardStartIsSmooth() {
  std::vector<float> pcm(size_t(700000) * 2, 0.19f);
  auto flat = std::make_shared<TapeSource>();
  flat->openOwned(std::move(pcm), kRate, "flat");
  const int64_t mid = 172800;
  for (int unheardBlocks : {0, 1, 7, 50}) {
    for (int64_t firstAt : {int64_t(0), mid}) {
      for (int moves = 0; moves < 4; ++moves) {  // 0: the first play itself; 1: move; 2: seek; 3: two moves in a row
        if (moves == 0 && (firstAt == 0 || unheardBlocks > 0)) continue;
        OutputRing ring;
        ring.requestMove(flat, firstAt, false, 1.f, 1);
        CHECK(ring.flushMove());
        if (moves > 0) {
          for (int b = 0; b < unheardBlocks; ++b) CHECK(ring.produce());
          if (moves == 2) CHECK(ring.flushSeekActive(flat->id(), mid, 1.f, 1));
          else for (int m = 0; m < (moves == 3 ? 2 : 1); ++m) {
            ring.requestMove(flat, mid + m, false, 1.f, 2 + m);
            CHECK(ring.flushMove());
          }
        }
        const int64_t from = ring.played.load();
        for (int b = 0; b < 10; ++b) CHECK(ring.produce());
        float prev = 0.f, worst = 0.f, peak = 0.f;
        for (int64_t i = 0; i < 4800; ++i) {
          const float x = ring.data(from + i)[0];
          worst = std::max(worst, std::abs(x - prev)); peak = std::max(peak, std::abs(x)); prev = x;
        }
        std::printf("UNHEARD blocks=%d firstAt=%lld moves=%d maxStep=%.7f peak=%.4f\n",
                    unheardBlocks, (long long)firstAt, moves, worst, peak);
        CHECK(worst <= kClick);
        CHECK(std::abs(prev - 0.19f) < 1e-4f && peak <= 0.1901f);
      }
    }
  }
  // Back to 0. Unheard, by a move or a seek: still a first play, still as written. Heard: no step either way.
  for (int how = 0; how < 3; ++how) {
    OutputRing ring;
    ring.requestMove(flat, mid, false, 1.f, 1);
    CHECK(ring.flushMove());
    for (int b = 0; b < 7; ++b) CHECK(ring.produce());
    float prev = 0.f;
    if (how == 2) {
      const int64_t heard = ring.played.load() + 4 * OutputRing::kBlock;
      CHECK(ring.advance(heard) >= 0);
      prev = ring.data(heard - 1)[0];
      CHECK(std::abs(prev - 0.19f) < 1e-4f);
    }
    if (how == 0) {
      ring.requestMove(flat, 0, false, 1.f, 2);
      CHECK(ring.flushMove());
    } else CHECK(ring.flushSeekActive(flat->id(), 0, 1.f, 1));
    const int64_t from = ring.played.load();
    for (int b = 0; b < 10; ++b) CHECK(ring.produce());
    if (how < 2) {
      const int latency = ring.engine.limiterLatencyFrames();
      CHECK(ring.data(from + latency - 1)[0] == 0.f);
      CHECK(std::abs(ring.data(from + latency + 8)[0] - 0.19f) < 1e-4f);
      continue;
    }
    float worst = 0.f;
    for (int64_t i = 0; i < 4800; ++i) {
      const float x = ring.data(from + i)[0];
      worst = std::max(worst, std::abs(x - prev)); prev = x;
    }
    std::printf("HEARD to 0 maxStep=%.7f\n", worst);
    CHECK(worst <= kClick && std::abs(prev - 0.19f) < 1e-4f);
  }
}

int main(int argc, char** argv) {
  const int seeds = argc > 1 ? std::atoi(argv[1]) : 200;
  const unsigned first = argc > 2 ? unsigned(std::atoi(argv[2])) : 1;
  const bool strict = std::getenv("BITCHORD_CALLBACK_PREPARED") != nullptr;
  duplicateDecksAreTokenIdentified();
  seekWithdrawsALateMix();
  takeoverFollowsFiltersAndStems();
  seekTailLandingIsSmooth();
  unheardStartIsSmooth();
  int failed = directedFailures;
  long mixes = 0, fades = 0, gaps = 0, checked = 0, late = 0;
  uint64_t contractViolations = 0, directSoloReads = 0;
  for (unsigned s = first; s < first + unsigned(seeds); ++s) {
    auto listener = std::make_unique<Listener>(s);
    listener->callbackPrepared = strict;
    listener->run(60);
    listener->contractViolations = listener->ring.engine.callbackContractViolations();
    listener->directSoloReads = listener->ring.engine.callbackMappedReads();
    contractViolations += listener->contractViolations;
    directSoloReads += listener->directSoloReads;
    if (strict && listener->contractViolations > 0) listener->fail("callback contract violation");
    failed += listener->failures > 0;
    mixes += listener->mixes; fades += listener->fades; gaps += listener->gaps; checked += listener->checked; late += listener->late;
  }
  std::printf("seeds=%d failed=%d mixes=%ld fades=%ld joins=%ld positions=%ld late_edits=%ld\n", seeds, failed, mixes, fades, gaps, checked, late);
  if (strict)
    std::printf("callback_prepared=1 contract_violations=%llu solo_direct_reads=%llu\n",
                (unsigned long long)contractViolations, (unsigned long long)directSoloReads);
  // A run in which nothing ever mixed proves nothing.
  return failed == 0 && mixes > 0 && fades > 0 && gaps > 0 && checked > 0 && late > 0 ? 0 : 1;
}
