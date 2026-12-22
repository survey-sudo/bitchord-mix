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
#ifndef _GNU_SOURCE
#define _GNU_SOURCE  // mkdtemp under -std=c++20 (strict ANSI) on glibc
#endif
#include "loopmix/continuous_engine.h"
#include "loopmix/tape_file.h"

#include <unistd.h>

#include <cmath>
#include <cstdio>
#include <cstdlib>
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
  uint64_t soloHits = 0;
  uint64_t soloFallbacks = 0;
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
  result.soloHits = engine.soloRingHits();
  result.soloFallbacks = engine.soloDirectFallbacks();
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
  // Solo B tail (past the handover) must come from the pre-reader RAM ring
  // when enabled, and never from it when disabled.
  CHECK(pre.soloHits > 0, "%s: enabled solo ring never hit (fallbacks=%llu)", id,
        (unsigned long long)pre.soloFallbacks);
  CHECK(sync.soloHits == 0, "%s: disabled solo ring hit %llu times", id,
        (unsigned long long)sync.soloHits);
  std::printf("%s: sync events=%zu pre events=%zu underruns=%llu %s\n", id, sync.events.size(),
              pre.events.size(), (unsigned long long)underPre, failures ? "(see FAIL above)" : "OK");
}
// Solo-only transport: seek, move and the gapless join must be bit-identical
// with the pre-reader on and off, and the ring must actually serve frames.
void scenarioSolo() {
  auto run = [](bool enabled) {
    auto a = makeTape("A", 220, 20);
    auto b = makeTape("B", 331, 20);
    RenderResult result;
    ContinuousEngine engine(kRate);
    engine.setPreRenderEnabled(enabled);
    engine.loadActiveDeck(a, 0, 1.f, 1);
    const int64_t total = 3 * int64_t(kRate) + 17 * int64_t(kRate) +
                          1000;  // 3x1s legs + B-to-EOF (17 s left) + 1000 frames of A past the join
    result.pcm.assign(static_cast<size_t>(total) * 2, 0.f);
    result.source.assign(static_cast<size_t>(total), -2);
    result.incoming.assign(static_cast<size_t>(total), -2);
    int64_t done = 0;
    auto play = [&](int64_t frames) {
      for (int64_t n = 0; n < frames && done < total; n += 480) {
        const int chunk = static_cast<int>(std::min<int64_t>(480, std::min(frames - n, total - done)));
        engine.renderBlock(result.pcm.data() + static_cast<size_t>(done) * 2, chunk, nullptr,
                           result.source.data() + done, result.incoming.data() + done);
        done += chunk;
      }
    };
    play(kRate);  // A solo from 0
    CHECK(engine.seekActiveDeck(5 * int64_t(kRate)), "solo seek refused");
    play(kRate);  // A solo from 5 s
    CHECK(engine.moveTo(b, 2 * int64_t(kRate), 1.f, 2), "solo move refused");
    play(kRate);  // B solo from 2 s
    CHECK(engine.loadNextDeck(a, 1000, 1.f, 3), "solo next refused");
    play(total - done);  // B to EOF, gapless into A@1000
    EngineEvent e;
    while (engine.popEvent(e)) result.events.push_back(e);
    result.soloHits = engine.soloRingHits();
    result.soloFallbacks = engine.soloDirectFallbacks();
    bool gapless = false;
    for (const auto& ev : result.events) gapless |= ev.type == EngineEvent::Type::GAPLESS_BOUNDARY;
    CHECK(gapless, "solo: no gapless boundary");
    return result;
  };
  auto sync = run(false);
  auto pre = run(true);
  CHECK(sync.pcm.size() == pre.pcm.size() && !sync.pcm.empty(), "solo: size mismatch");
  if (sync.pcm.size() == pre.pcm.size()) {
    size_t firstDiff = sync.pcm.size();
    for (size_t i = 0; i < sync.pcm.size(); ++i) {
      if (std::memcmp(&sync.pcm[i], &pre.pcm[i], sizeof(float)) != 0) { firstDiff = i; break; }
    }
    CHECK(firstDiff == sync.pcm.size(), "solo: PCM differs at sample %zu", firstDiff);
  }
  CHECK(sync.source == pre.source, "solo: sourceFrames differ");
  CHECK(sync.incoming == pre.incoming, "solo: incomingFrames differ");
  CHECK(pre.soloHits > 0, "solo: enabled ring never hit (fallbacks=%llu)",
        (unsigned long long)pre.soloFallbacks);
  CHECK(sync.soloHits == 0, "solo: disabled ring hit %llu times", (unsigned long long)sync.soloHits);
  std::printf("solo: hits=%llu fallbacks=%llu %s\n", (unsigned long long)pre.soloHits,
              (unsigned long long)pre.soloFallbacks, failures ? "(see FAIL above)" : "OK");
}

// Progressive tape: the pre-reader must never publish frames past the
// decodedFrames watermark; starved frames hold position exactly as before.
void scenarioProgressive() {
  char temp[] = "/tmp/bitchord-solo-prog-XXXXXX";
  if (!::mkdtemp(temp)) { CHECK(false, "progressive: mkdtemp failed"); return; }
  const std::string path = std::string(temp) + "/prog.pcm";
  constexpr int64_t kHalf = 48000, kTotal = 96000;
  std::vector<float> pcm(static_cast<size_t>(kTotal) * 2);
  for (int64_t i = 0; i < kTotal; ++i) {
    pcm[2 * i] = float(i + 1) / 65536.f;
    pcm[2 * i + 1] = -pcm[2 * i];
  }
  std::string err;
  TapeFileWriter writer;
  CHECK(writer.create(path, kTotal, nullptr, kRate, err), "progressive create: %s", err.c_str());
  CHECK(writer.append(pcm.data(), kHalf), "progressive append half");
  auto reader = std::make_shared<TapeSource>();
  CHECK(reader->openMmap(path, kRate, err), "progressive open: %s", err.c_str());
  {
    ContinuousEngine engine(kRate);
    engine.loadActiveDeck(reader, kHalf - 10);
    std::vector<float> out(40), pre(40);
    engine.renderBlock(out.data(), 20, pre.data());
    for (int i = 0; i < 10; ++i)
      CHECK(pre[2 * i] == pcm[2 * (kHalf - 10 + i)] && pre[2 * i + 1] == pcm[2 * (kHalf - 10 + i) + 1],
            "progressive: decoded frame %d wrong", i);
    for (int i = 10; i < 20; ++i)
      CHECK(pre[2 * i] == 0.f && pre[2 * i + 1] == 0.f, "progressive: starved frame %d not silent", i);
    CHECK(engine.bufferedSilence() == 10, "progressive: bufferedSilence=%lld want 10",
          (long long)engine.bufferedSilence());
    CHECK(engine.currentSourceFrame() == kHalf, "progressive: source advanced past watermark");
    CHECK(writer.append(pcm.data() + kHalf * 2, kTotal - kHalf), "progressive append rest");
    engine.renderBlock(out.data(), 20, pre.data());
    for (int i = 0; i < 20; ++i)
      CHECK(pre[2 * i] == pcm[2 * (kHalf + i)] && pre[2 * i + 1] == pcm[2 * (kHalf + i) + 1],
            "progressive: post-append frame %d wrong", i);
    CHECK(engine.currentSourceFrame() == kHalf + 20, "progressive: source after append");
    CHECK(engine.seekActiveDeck(0), "progressive seek refused");
    engine.renderBlock(out.data(), 20, pre.data());
    for (int i = 0; i < 20; ++i)
      CHECK(pre[2 * i] == pcm[2 * i] && pre[2 * i + 1] == pcm[2 * i + 1],
            "progressive: post-seek frame %d wrong", i);
  }
  writer.close(true);
  reader.reset();
  ::unlink(path.c_str());
  ::rmdir(temp);
  std::printf("progressive: %s\n", failures ? "(see FAIL above)" : "OK");
}
}  // namespace

int main() {
  scenario("unity", Kind::kUnity);
  scenario("stretch", Kind::kStretch);
  scenario("ramp", Kind::kRamp);
  scenario("loop", Kind::kLoop);
  scenarioSolo();
  scenarioProgressive();
  if (failures) {
    std::fprintf(stderr, "PRE_RENDER_PARITY_FAIL failures=%d\n", failures);
    return 1;
  }
  std::printf("PRE_RENDER_PARITY_PASS\n");
  return 0;
}
