// Arena host test: build like loop_mix_queue_main.cpp, replacing that file with this one, plus -pthread.
// The safety-net fade: with no planned mix armed, B must enter while A is still playing.
#include "loopmix/continuous_engine.h"
#include "loopmix/tape_file.h"

#ifdef NDEBUG
#error This standalone test requires assertions enabled
#endif
#include <cassert>
#include <cmath>
#include <cstdlib>
#include <string>
#include <vector>

using namespace bitchord::loopmix;

namespace {
// A complete tape of a constant left value (A = +1/4, B = -1/4 on the left channel), right = 0.
std::shared_ptr<TapeSource> constantTape(const std::string& dir, const char* name, int frames, float left) {
  const std::string path = dir + "/" + name;
  std::string err;
  TapeFileWriter writer;
  assert(writer.create(path, frames, nullptr, 48000, err));
  std::vector<float> pcm(static_cast<size_t>(frames) * 2, 0.f);
  for (int i = 0; i < frames; ++i) pcm[2 * i] = left;
  assert(writer.append(pcm.data(), frames));
  assert(writer.finish(frames));
  writer.close(true);
  auto tape = std::make_shared<TapeSource>();
  assert(tape->openMmap(path, 48000, err));
  return tape;
}

struct Rendered { std::vector<float> pre; std::vector<EngineEvent> events; };

Rendered render(ContinuousEngine& engine, int frames) {
  Rendered r;
  std::vector<float> out(static_cast<size_t>(frames) * 2), pre(static_cast<size_t>(frames) * 2);
  for (int done = 0; done < frames; done += 256) {
    const int n = std::min(256, frames - done);
    engine.renderBlock(out.data() + done * 2, n, pre.data() + done * 2);
  }
  r.pre = pre;
  EngineEvent e;
  while (engine.popEvent(e)) r.events.push_back(e);
  return r;
}

bool has(const Rendered& r, EngineEvent::Type type, const char* detail = nullptr) {
  for (const auto& e : r.events)
    if (e.type == type && (!detail || std::string(e.detail) == detail)) return true;
  return false;
}
}  // namespace

int main() {
  char temp[] = "/tmp/bitchord-fade-XXXXXX";
  if (!::mkdtemp(temp)) return 1;
  const std::string dir = temp;
  constexpr int kA = 48000 * 4, kB = 48000 * 4, kStart = 48000 * 2, kLen = 48000;

  {  // The fade: B is heard from A's frame kStart, A is gone at kStart + kLen, then B carries on alone.
    ContinuousEngine engine;
    engine.loadActiveDeck(constantTape(dir, "a.pcm", kA, .25f), 0);
    assert(engine.loadNextDeck(constantTape(dir, "b.pcm", kB, -.25f), 0));
    assert(engine.armFallbackFade(7, kStart, kLen));
    const auto r = render(engine, kStart + kLen + 48000);
    assert(has(r, EngineEvent::Type::FALLBACK_ARMED));
    assert(has(r, EngineEvent::Type::FALLBACK_STARTED));
    assert(has(r, EngineEvent::Type::GAPLESS_BOUNDARY, "fallback_fade"));
    assert(std::abs(r.pre[2 * (kStart - 1)] - .25f) < 1e-6f);                  // A alone before
    const float mid = r.pre[2 * (kStart + kLen / 2)];                            // both at -3 dB
    assert(std::abs(mid - (.25f * std::cos(.7853982f) - .25f * std::sin(.7853982f))) < 1e-3f);
    assert(std::abs(r.pre[2 * (kStart + kLen + 100)] + .25f) < 1e-6f);          // B alone after
    // A did not play to its end: the boundary came kLen after the fade began, B continued mid-way.
    for (const auto& e : r.events)
      if (e.type == EngineEvent::Type::GAPLESS_BOUNDARY) {
        assert(e.terminal.outConsumedEndFrame == kStart + kLen);
        assert(e.inSourceFrame == kLen);
      }
  }
  {  // The live mix the player reads: armed, then running, at A's frames (a solo deck moves 1:1).
    ContinuousEngine engine;
    engine.loadActiveDeck(constantTape(dir, "a5.pcm", kA, .25f), 0);
    assert(engine.loadNextDeck(constantTape(dir, "b5.pcm", kB, -.25f), 0));
    assert(engine.armFallbackFade(9, kStart, kLen));
    render(engine, 256);
    LiveMix m = engine.liveMix();
    assert(m.state == LiveMix::FALLBACK_ARMED && m.generation == 9);
    assert(m.origin == kStart && m.end == kStart + kLen && m.takeover == kStart + kLen / 2);
    // A seek clears the fade (the player gives it back from the new position): the live state says so
    // at once, and the fade given back sits on the new clock.
    assert(engine.seekActiveDeck(0));
    render(engine, 256);
    assert(engine.liveMix().state == LiveMix::NONE);
    assert(engine.armFallbackFade(10, kStart, kLen));
    render(engine, 256);
    m = engine.liveMix();
    assert(m.state == LiveMix::FALLBACK_ARMED && m.generation == 10 && m.origin == 256 + kStart);  // sought 256 frames back
    render(engine, kStart + 100);
    assert(engine.liveMix().state == LiveMix::FALLBACK_RUNNING);
  }
  {  // Without a fade the floor is still the gapless join at A's end.
    ContinuousEngine engine;
    engine.loadActiveDeck(constantTape(dir, "a2.pcm", kA, .25f), 0);
    assert(engine.loadNextDeck(constantTape(dir, "b2.pcm", kB, -.25f), 0));
    const auto r = render(engine, kA + 1000);
    assert(has(r, EngineEvent::Type::GAPLESS_BOUNDARY, "gapless"));
    assert(std::abs(r.pre[2 * (kA - 1)] - .25f) < 1e-6f);
  }
  {  // A start the playhead has passed is refused, and nothing changes.
    ContinuousEngine engine;
    engine.loadActiveDeck(constantTape(dir, "a3.pcm", kA, .25f), kStart + 10);
    assert(engine.loadNextDeck(constantTape(dir, "b3.pcm", kB, -.25f), 0));
    assert(engine.armFallbackFade(1, kStart, kLen));
    const auto r = render(engine, 1000);
    assert(has(r, EngineEvent::Type::FALLBACK_REFUSED, "past_start"));
    assert(!has(r, EngineEvent::Type::FALLBACK_STARTED));
  }
  {  // A withdraw for the fade's generation (a re-plan) clears a fade that has not begun.
    ContinuousEngine engine;
    engine.loadActiveDeck(constantTape(dir, "a4.pcm", kA, .25f), 0);
    assert(engine.loadNextDeck(constantTape(dir, "b4.pcm", kB, -.25f), 0));
    assert(engine.armFallbackFade(3, kStart, kLen));
    render(engine, 256);
    assert(engine.withdrawScript(3));
    const auto r = render(engine, kA);
    assert(!has(r, EngineEvent::Type::FALLBACK_STARTED));
    assert(has(r, EngineEvent::Type::GAPLESS_BOUNDARY, "gapless"));
  }
  return 0;
}
