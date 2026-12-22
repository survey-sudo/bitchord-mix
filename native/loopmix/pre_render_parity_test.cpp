// BitChord: pre-render worker parity for the continuous engine.
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.
//
// The same script rendered through ContinuousEngine with the pre-render
// worker off (synchronous) and on (worker thread + SPSC ring) must produce
// bit-identical PCM, source/incoming position arrays, and event streams,
// across unity, stretch, ramped-rate, and loop scenarios. Any mismatch,
// underrun, or fallback-produced divergence exits nonzero.
//
//   pre_render_parity_test
#include "loopmix/continuous_engine.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

using namespace bitchord::loopmix;

namespace {
constexpr int kRate = 48000;
int failures = 0;
#define CHECK(cond, ...)                                       \
  do {                                                         \
    if (!(cond)) {                                             \
      std::fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); \
      std::fprintf(stderr, __VA_ARGS__);                       \
      std::fprintf(stderr, "\n");                              \
      ++failures;                                              \
    }                                                          \
  } while (0)

// Deterministic programme: two detuned sines per channel plus slow AM, so
// stretch/LR4/ERB paths all see nontrivial, denormal-prone content.
std::shared_ptr<TapeSource> makeTape(const std::string& id, double baseHz, int seconds) {
  const int frames = seconds * kRate;
  std::vector<float> pcm(static_cast<size_t>(frames) * 2);
  for (int i = 0; i < frames; ++i) {
    const double t = double(i) / kRate;
    const double am = 0.75 + 0.25 * std::sin(2 * M_PI * 0.11 * t);
    pcm[2 * i] = float(0.30 * am * std::sin(2 * M_PI * baseHz * t) +
                       0.07 * std::sin(2 * M_PI * baseHz * 2.76 * t + 0.7));
    pcm[2 * i + 1] = float(0.30 * am * std::sin(2 * M_PI * baseHz * 1.005 * t + 0.3) +
                           0.07 * std::sin(2 * M_PI * baseHz * 3.31 * t));
  }
  auto tape = std::make_shared<TapeSource>();
  tape->openOwned(std::move(pcm), kRate, id);
  return tape;
}

enum class Kind { kUnity, kStretch, kRamp, kLoop };

std::shared_ptr<PreparedScript> makeScript(const std::shared_ptr<TapeSource>& out,
                                           const std::shared_ptr<TapeSource>& in, int64_t len,
                                           Kind kind, const std::string& id, int64_t generation,
                                           std::string& err) {
  auto r = std::make_unique<Renderer>(kRate);
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = .5;
  if (!r->setVc108Rack(club)) { err = "rack"; return {}; }
  const double sec = double(len) / kRate;
  const int64_t span = len + 9600;
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const int64_t start = d ? 0 : 2 * kRate;
    deck.bindTape((d ? in : out)->data() + start * 2, span);
    deck.regionStart = double(start) / kRate;
    deck.runOn = true;
    deck.level = 1;
    deck.stopAt = d ? 1e9 : sec;
    switch (kind) {
      case Kind::kUnity:
        deck.knotTimes = {0, double(span)};
        deck.knotPositions = {0, double(span)};
        break;
      case Kind::kStretch:
        deck.knotTimes = {0, double(span)};
        deck.knotPositions = {0, double(span) * (d ? 1.10 : 0.90)};
        break;
      case Kind::kRamp:
        deck.knotTimes = {0, double(span) / 2, double(span)};
        deck.knotPositions = {0, double(span) * 0.40, double(span) * (d ? 1.05 : 0.90)};
        break;
      case Kind::kLoop:
        deck.loopStart = 0;
        deck.loopEnd = span / 3;
        deck.releaseAt = double(span) * 2 / 3;
        deck.knotTimes = {0, double(span)};
        deck.knotPositions = {0, double(span)};
        break;
    }
    deck.prepareKnotRateCurves();
    for (int k = 0; k <= 16; ++k) {
      const double u = k / 16.;
      deck.gain.times.push_back(u * sec);
      deck.gain.values.push_back(float(d ? std::sin(u * M_PI / 2) : std::cos(u * M_PI / 2)));
    }
  }
  if (!r->setExternalLimiter(true)) return {};
  r->prepare();
  return prepareContinuousScript(std::move(r), id, generation, 0, sec, sec, out, in, err);
}

struct RenderResult {
  std::vector<float> pcm;
  std::vector<int64_t> source;
  std::vector<int64_t> incoming;
  std::vector<EngineEvent> events;
};

RenderResult renderWith(bool preRender, const std::shared_ptr<TapeSource>& out,
                        const std::shared_ptr<TapeSource>& in, int64_t len, Kind kind,
                        const char* id, uint64_t& underruns) {
  RenderResult result;
  ContinuousEngine engine(kRate);
  engine.setPreRenderEnabled(preRender);
  engine.loadActiveDeck(out, 0, 1.f, 1);
  engine.loadNextDeck(in, 0, 1.f, 2);
  std::string err;
  auto script = makeScript(out, in, len, kind, id, 7, err);
  CHECK(script != nullptr, "makeScript(%s): %s", id, err.c_str());
  if (!script) return result;
  script->outToken = 1;
  script->inToken = 2;
  script->anchorToActiveDeck = true;
  script->originEngineFrame = 2 * kRate;
  script->horizonEngineFrame += script->originEngineFrame;
  script->endEngineFrame += script->originEngineFrame;
  CHECK(engine.armScript(std::move(script)), "armScript(%s) refused", id);
  engine.drainStopped();

  const int64_t total = 2 * kRate + len + kRate / 2;  // into solo B past the handover
  result.pcm.assign(static_cast<size_t>(total) * 2, 0.f);
  result.source.assign(static_cast<size_t>(total), -2);
  result.incoming.assign(static_cast<size_t>(total), -2);
  for (int64_t done = 0; done < total; done += 480) {
    const int n = static_cast<int>(std::min<int64_t>(480, total - done));
    engine.renderBlock(result.pcm.data() + static_cast<size_t>(done) * 2, n, nullptr,
                       result.source.data() + done, result.incoming.data() + done);
    EngineEvent e;
    while (engine.popEvent(e)) result.events.push_back(e);
  }
  underruns = engine.preRenderUnderruns();
  return result;
}

void compareEvents(const std::vector<EngineEvent>& a, const std::vector<EngineEvent>& b,
                   const char* id) {
  CHECK(a.size() == b.size(), "%s: event count sync=%zu pre=%zu", id, a.size(), b.size());
  const size_t n = std::min(a.size(), b.size());
  for (size_t i = 0; i < n; ++i) {
    const auto& x = a[i];
    const auto& y = b[i];
    const bool same = x.type == y.type && x.engineFrame == y.engineFrame &&
                      x.generation == y.generation && std::strcmp(x.scriptId, y.scriptId) == 0 &&
                      std::strcmp(x.detail, y.detail) == 0 && x.hasTerminal == y.hasTerminal &&
                      x.terminal.firstStillPlayableInFrame == y.terminal.firstStillPlayableInFrame &&
                      x.terminal.outConsumedStartFrame == y.terminal.outConsumedStartFrame &&
                      x.terminal.outConsumedEndFrame == y.terminal.outConsumedEndFrame &&
                      x.terminal.inConsumedStartFrame == y.terminal.inConsumedStartFrame &&
                      x.terminal.inConsumedEndFrame == y.terminal.inConsumedEndFrame &&
                      x.terminal.handoverRenderFrame == y.terminal.handoverRenderFrame &&
                      x.origin == y.origin && x.inSourceFrame == y.inSourceFrame;
    CHECK(same, "%s: event %zu differs (type %d/%d frame %lld/%lld)", id, i, int(x.type),
          int(y.type), (long long)x.engineFrame, (long long)y.engineFrame);
  }
}

void scenario(const char* id, Kind kind) {
  auto out = makeTape("A", 220, 20);
  auto in = makeTape("B", 331, 20);
  const int64_t len = 3 * kRate;  // 3 s scripts: several ring wraps at 256/block
  uint64_t underSync = 0, underPre = 0;
  auto sync = renderWith(false, out, in, len, kind, id, underSync);
  auto pre = renderWith(true, out, in, len, kind, id, underPre);
  CHECK(!sync.pcm.empty() && !pre.pcm.empty(), "%s: empty render", id);
  CHECK(sync.pcm.size() == pre.pcm.size(), "%s: size mismatch", id);
  if (sync.pcm.size() == pre.pcm.size() && !sync.pcm.empty()) {
    size_t firstDiff = sync.pcm.size();
    for (size_t i = 0; i < sync.pcm.size(); ++i) {
      if (std::memcmp(&sync.pcm[i], &pre.pcm[i], sizeof(float)) != 0) { firstDiff = i; break; }
    }
    CHECK(firstDiff == sync.pcm.size(), "%s: PCM differs at sample %zu (sync=%a pre=%a)", id,
          firstDiff, firstDiff < sync.pcm.size() ? sync.pcm[firstDiff] : 0.f,
          firstDiff < pre.pcm.size() ? pre.pcm[firstDiff] : 0.f);
  }
  CHECK(sync.source == pre.source, "%s: sourceFrames differ", id);
  CHECK(sync.incoming == pre.incoming, "%s: incomingFrames differ", id);
  compareEvents(sync.events, pre.events, id);
  CHECK(underPre == 0, "%s: pre-render underruns=%llu", id, (unsigned long long)underPre);
  std::printf("%s: sync events=%zu pre events=%zu underruns=%llu %s\n", id, sync.events.size(),
              pre.events.size(), (unsigned long long)underPre, failures ? "(see FAIL above)" : "OK");
}
}  // namespace

int main() {
  scenario("unity", Kind::kUnity);
  scenario("stretch", Kind::kStretch);
  scenario("ramp", Kind::kRamp);
  scenario("loop", Kind::kLoop);
  if (failures) {
    std::fprintf(stderr, "PRE_RENDER_PARITY_FAIL failures=%d\n", failures);
    return 1;
  }
  std::printf("PRE_RENDER_PARITY_PASS\n");
  return 0;
}
