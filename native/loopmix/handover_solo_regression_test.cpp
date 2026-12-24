// Host-only regression for Wave 5 post-handover solo pre-reader hazard.
// Exercises repeated handovers, cancelled scripts, shared-owner lifetime,
// post-handover seek, instrumentation counters, and bit-exact PCM continuity.
#include "loopmix/continuous_engine.h"
#include "loopmix/tape_file.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <pthread.h>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>

using namespace bitchord::loopmix;

namespace {
constexpr int kRate = 48000;
constexpr int kBlock = 480;  // 10 ms at 48 kHz

std::shared_ptr<TapeSource> makeTape(const std::string& id, double baseHz, int seconds) {
  const int frames = seconds * kRate;
  std::vector<float> pcm(static_cast<size_t>(frames) * 2);
  for (int i = 0; i < frames; ++i) {
    const double t = double(i) / kRate;
    pcm[2 * i] = float(0.28 * std::sin(2.0 * M_PI * baseHz * t));
    pcm[2 * i + 1] = float(0.28 * std::cos(2.0 * M_PI * baseHz * 1.003 * t));
  }
  auto tape = std::make_shared<TapeSource>();
  tape->openOwned(std::move(pcm), kRate, id);
  return tape;
}

std::shared_ptr<PreparedScript> makeScript(const std::shared_ptr<TapeSource>& out,
                                           const std::shared_ptr<TapeSource>& in,
                                           int64_t originEngineFrame,
                                           int64_t lenFrames,
                                           int64_t outStartFrame,
                                           int64_t inStartFrame,
                                           uint64_t outToken,
                                           uint64_t inToken,
                                           const std::string& id,
                                           int64_t generation,
                                           std::string& err) {
  auto r = std::make_unique<Renderer>(kRate);
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = 0.5;
  if (!r->setVc108Rack(club)) { err = "rack"; return {}; }
  const double sec = double(lenFrames) / kRate;
  const int64_t span = lenFrames + 4800;
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const int64_t start = d ? inStartFrame : outStartFrame;
    deck.bindTape((d ? in : out)->data() + start * 2, span);
    deck.regionStart = double(start) / kRate;
    deck.runOn = true;
    deck.level = 1.0;
    deck.stopAt = d ? 1e9 : sec;
    deck.knotTimes = {0.0, double(span)};
    deck.knotPositions = {0.0, double(span)};
    deck.prepareKnotRateCurves();
    for (int k = 0; k <= 8; ++k) {
      const double u = k / 8.0;
      deck.gain.times.push_back(u * sec);
      deck.gain.values.push_back(float(d ? std::sin(u * M_PI / 2.0) : std::cos(u * M_PI / 2.0)));
    }
  }
  if (!r->setExternalLimiter(true)) { err = "limiter"; return {}; }
  r->prepare();
  auto s = prepareContinuousScript(std::move(r), id, generation, 0, sec, sec, out, in, err);
  if (!s) return {};
  s->outToken = outToken;
  s->inToken = inToken;
  s->anchorToActiveDeck = true;
  s->originEngineFrame = originEngineFrame;
  s->horizonEngineFrame += originEngineFrame;
  s->endEngineFrame += originEngineFrame;
  return s;
}

// Script with an explicit handoverInSourceFrame and unity-rate decks (source span == mix length),
// for file-tape legs where inStart != 0. handoverIn must equal inStartFrame + mixFrames.
std::shared_ptr<PreparedScript> makeScriptUnity(const std::shared_ptr<TapeSource>& out,
                                                const std::shared_ptr<TapeSource>& in,
                                                int64_t originEngineFrame, int64_t mixFrames,
                                                int64_t outStartFrame, int64_t inStartFrame,
                                                const std::string& id, int64_t generation,
                                                std::string& err) {
  auto r = std::make_unique<Renderer>(kRate);
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = 0.5;
  if (!r->setVc108Rack(club)) { err = "rack"; return {}; }
  const double mixSec = double(mixFrames) / kRate;
  const int64_t handoverInFrame = inStartFrame + mixFrames;
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const int64_t start = d ? inStartFrame : outStartFrame;
    deck.bindTape((d ? in : out)->data() + start * 2, mixFrames);
    deck.regionStart = double(start) / kRate;
    deck.runOn = true;
    deck.level = 1.0;
    deck.stopAt = d ? 1e9 : mixSec;
    deck.knotTimes = {0.0, mixSec};
    deck.knotPositions = {0.0, mixSec};
    deck.prepareKnotRateCurves();
    for (int k = 0; k <= 8; ++k) {
      const double u = k / 8.0;
      deck.gain.times.push_back(u * mixSec);
      deck.gain.values.push_back(float(d ? std::sin(u * M_PI / 2.0) : std::cos(u * M_PI / 2.0)));
    }
  }
  if (!r->setExternalLimiter(true)) { err = "limiter"; return {}; }
  r->prepare();
  auto s = prepareContinuousScript(std::move(r), id, generation, 0, mixSec,
                                   double(handoverInFrame) / kRate, out, in, err);
  if (!s) return {};
  s->outToken = 1;
  s->inToken = 2;
  s->anchorToActiveDeck = true;
  s->originEngineFrame = originEngineFrame;
  s->horizonEngineFrame += originEngineFrame;
  s->endEngineFrame += originEngineFrame;
  return s;
}

std::vector<float> tapePcm(double baseHz, int64_t frames) {
  std::vector<float> pcm(static_cast<size_t>(frames) * 2);
  for (int64_t i = 0; i < frames; ++i) {
    const double t = double(i) / kRate;
    pcm[2 * i] = float(0.28 * std::sin(2.0 * M_PI * baseHz * t));
    pcm[2 * i + 1] = float(0.28 * std::cos(2.0 * M_PI * baseHz * 1.003 * t));
  }
  return pcm;
}

std::shared_ptr<TapeSource> openFileTape(const std::string& path) {
  auto tape = std::make_shared<TapeSource>();
  std::string err;
  if (!tape->openMmap(path, kRate, err)) {
    std::fprintf(stderr, "openFileTape %s: %s\n", path.c_str(), err.c_str());
    return {};
  }
  return tape;
}

struct Stats {
  uint64_t soloHits = 0;
  uint64_t soloFallbacks = 0;
  uint64_t preFallbackBlocks = 0;
  uint64_t preWaitEvents = 0;
  uint64_t preUnderruns = 0;
};

Stats snap(const ContinuousEngine& e) {
  return {e.soloRingHits(), e.soloDirectFallbacks(), e.preRenderFallbackBlocks(),
          e.preRenderWaitEvents(), e.preRenderUnderruns()};
}

void paceWorker(bool enabled) {
  // 480 frames = 10 ms of real-time 48 kHz audio; sleep 6 ms (~1.67x real time)
  // so the worker's 1 ms wait_for loop (256 frames/wakeup) stays ahead as in
  // real playback without masking any missing-registration fallback.
  if (enabled) std::this_thread::sleep_for(std::chrono::milliseconds(6));
}

bool pcmBitExact(const std::vector<float>& a, const std::vector<float>& b, size_t& firstDiff) {
  if (a.size() != b.size()) { firstDiff = 0; return false; }
  for (size_t i = 0; i < a.size(); ++i) {
    if (std::memcmp(&a[i], &b[i], sizeof(float)) != 0) {
      firstDiff = i;
      return false;
    }
  }
  firstDiff = a.size();
  return true;
}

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

// 1) Repeated script handovers A -> B -> C with distinct script TapeSource instances
//    (matching JNI arm() creating a fresh TapeSource per script).
void testRepeatedHandovers() {
  auto run = [](bool enabled, std::vector<float>& outPcm, std::vector<int64_t>& outSrc,
                Stats& afterSoloA, Stats& afterHandover1, Stats& afterSoloB,
                Stats& afterHandover2, Stats& afterSoloC) {
    auto tapeA = makeTape("A", 220.0, 12);
    auto tapeB_script = makeTape("B", 330.0, 12);
    auto tapeC_script = makeTape("C", 440.0, 12);
    ContinuousEngine engine(kRate);
    engine.setPreRenderEnabled(enabled);
    engine.loadActiveDeck(tapeA, 0, 1.0f, 1);
    paceWorker(enabled);

    auto renderFrames = [&](int64_t frames) {
      const size_t base = outSrc.size();
      outPcm.resize((base + static_cast<size_t>(frames)) * 2, 0.f);
      outSrc.resize(base + static_cast<size_t>(frames), -2);
      for (int64_t done = 0; done < frames; done += kBlock) {
        const int n = static_cast<int>(std::min<int64_t>(kBlock, frames - done));
        engine.renderBlock(outPcm.data() + (base + static_cast<size_t>(done)) * 2, n, nullptr,
                           outSrc.data() + base + done, nullptr);
        paceWorker(enabled);
      }
      engine.collectRetired();
    };

    // Leg 1: 0.5 s solo A
    renderFrames(kRate / 2);
    afterSoloA = snap(engine);

    // Arm script 1: A -> B starting at engineFrame + 0.5 s, length 1.0 s
    std::string err;
    const int64_t origin1 = engine.engineFrame() + kRate / 2;
    auto s1 = makeScript(tapeA, tapeB_script, origin1, kRate, origin1, 0, 1, 2, "s1", 1, err);
    CHECK(s1 != nullptr, "s1 prepare failed: %s", err.c_str());
    CHECK(engine.armScript(s1), "s1 arm failed");
    paceWorker(enabled);

    // Play through pre-origin (0.5 s) + script 1 (1.0 s) + 1 handover block
    renderFrames(kRate / 2 + kRate + kBlock);
    afterHandover1 = snap(engine);

    // Leg 2: 1.0 s post-handover solo B (this is where baseline fails 100%!)
    renderFrames(kRate);
    afterSoloB = snap(engine);

    // Arm script 2: B -> C starting at engineFrame + 0.5 s, length 1.0 s
    const int64_t origin2 = engine.engineFrame() + kRate / 2;
    const int64_t bSrcAtOrigin2 = engine.currentSourceFrame() + kRate / 2;
    auto s2 = makeScript(tapeB_script, tapeC_script, origin2, kRate, bSrcAtOrigin2, 0, 2, 3, "s2", 2, err);
    CHECK(s2 != nullptr, "s2 prepare failed: %s", err.c_str());
    CHECK(engine.armScript(s2), "s2 arm failed");
    paceWorker(enabled);

    // Play through pre-origin (0.5 s) + script 2 (1.0 s) + 1 handover block
    renderFrames(kRate / 2 + kRate + kBlock);
    afterHandover2 = snap(engine);

    // Leg 3: 1.0 s post-handover solo C
    renderFrames(kRate);
    afterSoloC = snap(engine);

    int handovers = 0;
    EngineEvent ev;
    while (engine.popEvent(ev)) {
      if (ev.type == EngineEvent::Type::HANDOVER) ++handovers;
    }
    CHECK(handovers == 2, "repeated: expected 2 handovers, got %d", handovers);
  };

  std::vector<float> syncPcm, prePcm;
  std::vector<int64_t> syncSrc, preSrc;
  Stats sA0, sH10, sB0, sH20, sC0;
  Stats sA1, sH11, sB1, sH21, sC1;
  run(false, syncPcm, syncSrc, sA0, sH10, sB0, sH20, sC0);
  run(true, prePcm, preSrc, sA1, sH11, sB1, sH21, sC1);

  size_t diff = 0;
  CHECK(pcmBitExact(syncPcm, prePcm, diff), "repeated: PCM diverged at sample %zu", diff);
  CHECK(syncSrc == preSrc, "repeated: sourceFrame timeline diverged");

  const uint64_t soloBHits = sB1.soloHits - sH11.soloHits;
  const uint64_t soloBFallbacks = sB1.soloFallbacks - sH11.soloFallbacks;
  const uint64_t soloCHits = sC1.soloHits - sH21.soloHits;
  const uint64_t soloCFallbacks = sC1.soloFallbacks - sH21.soloFallbacks;

  std::printf(
      "[repeated_handovers] soloB hits=%llu fallbacks=%llu | soloC hits=%llu fallbacks=%llu | "
      "preFallbackBlocks=%llu preWaitEvents=%llu underruns=%llu\n",
      (unsigned long long)soloBHits, (unsigned long long)soloBFallbacks,
      (unsigned long long)soloCHits, (unsigned long long)soloCFallbacks,
      (unsigned long long)sC1.preFallbackBlocks, (unsigned long long)sC1.preWaitEvents,
      (unsigned long long)sC1.preUnderruns);

  CHECK(soloBHits >= static_cast<uint64_t>(kRate), "repeated: soloB did not hit ring (hits=%llu fb=%llu)",
        (unsigned long long)soloBHits, (unsigned long long)soloBFallbacks);
  CHECK(soloBFallbacks == 0, "repeated: soloB had direct fallbacks=%llu", (unsigned long long)soloBFallbacks);
  CHECK(soloCHits >= static_cast<uint64_t>(kRate), "repeated: soloC did not hit ring (hits=%llu fb=%llu)",
        (unsigned long long)soloCHits, (unsigned long long)soloCFallbacks);
  CHECK(soloCFallbacks == 0, "repeated: soloC had direct fallbacks=%llu", (unsigned long long)soloCFallbacks);
  CHECK(sC1.preUnderruns == 0, "repeated: preRenderUnderruns=%llu", (unsigned long long)sC1.preUnderruns);
}

// 2) Cancelled script must not break standby deck pre-reading or leak registration.
void testCancelledScript() {
  auto run = [](bool enabled, std::vector<float>& outPcm, Stats& afterGapless,
                Stats& beforeGapless) {
    auto tapeA = makeTape("A", 220.0, 3);
    auto tapeB_deck = makeTape("B", 330.0, 6);
    auto tapeB_script = makeTape("B", 330.0, 6);  // distinct instance, as JNI arm() makes
    ContinuousEngine engine(kRate);
    engine.setPreRenderEnabled(enabled);
    engine.loadActiveDeck(tapeA, 0, 1.0f, 1);
    CHECK(engine.loadNextDeck(tapeB_deck, 0, 1.0f, 2), "cancel: loadNextDeck failed");
    paceWorker(enabled);

    auto renderFrames = [&](int64_t frames) {
      const size_t base = outPcm.size() / 2;
      outPcm.resize((base + static_cast<size_t>(frames)) * 2, 0.f);
      for (int64_t done = 0; done < frames; done += kBlock) {
        const int n = static_cast<int>(std::min<int64_t>(kBlock, frames - done));
        engine.renderBlock(outPcm.data() + (base + static_cast<size_t>(done)) * 2, n, nullptr);
        paceWorker(enabled);
      }
      engine.collectRetired();
    };

    renderFrames(kRate / 2);
    std::string err;
    const int64_t origin = engine.engineFrame() + kRate;
    auto s = makeScript(tapeA, tapeB_script, origin, kRate, origin, 0, 1, 2, "s_cancel", 10, err);
    CHECK(s != nullptr, "cancel: script prepare failed: %s", err.c_str());
    CHECK(engine.armScript(s), "cancel: armScript failed");
    paceWorker(enabled);

    // Withdraw before origin; collectRetired must retire s and unpin standby slot for tapeB_deck.
    CHECK(engine.withdrawScript(10, false), "cancel: withdrawScript failed");
    s.reset();
    renderFrames(kRate / 2);  // apply withdraw + retire
    paceWorker(enabled);
    engine.collectRetired();
    if (enabled) {
      CHECK(tapeB_script.use_count() == 1,
            "cancel: cancelled script leaked tapeB_script registration (use_count=%ld, want 1)",
            tapeB_script.use_count());
    }
    // Wait briefly so worker can refill standby slot with tapeB_deck if unpinned.
    paceWorker(enabled);
    paceWorker(enabled);

    // Play remaining 2 s of tapeA -> gapless boundary into tapeB_deck -> 1.0 s of tapeB_deck
    renderFrames(2 * kRate);
    beforeGapless = snap(engine);
    renderFrames(kRate);
    afterGapless = snap(engine);
  };

  std::vector<float> syncPcm, prePcm;
  Stats preBefore, preAfter, syncBefore, syncAfter;
  run(false, syncPcm, syncAfter, syncBefore);
  run(true, prePcm, preAfter, preBefore);

  size_t diff = 0;
  CHECK(pcmBitExact(syncPcm, prePcm, diff), "cancel: PCM diverged at sample %zu", diff);

  const uint64_t postHits = preAfter.soloHits - preBefore.soloHits;
  const uint64_t postFb = preAfter.soloFallbacks - preBefore.soloFallbacks;
  std::printf("[cancelled_script] postGaplessB hits=%llu fallbacks=%llu\n",
              (unsigned long long)postHits, (unsigned long long)postFb);
  CHECK(postHits >= static_cast<uint64_t>(kRate),
        "cancel: standby deck B_deck stalled/missed after script withdraw (hits=%llu fb=%llu)",
        (unsigned long long)postHits, (unsigned long long)postFb);
  CHECK(postFb == 0, "cancel: standby deck B_deck had fallbacks=%llu after withdraw",
        (unsigned long long)postFb);
}

// 3) Shared-owner lifetime: when loadNextDeck(B) and armScript(A->B) share the
//    same TapeSource, retiring loadNextDeck's Resource at handover must NOT
//    unregister B while the active deck owns B via the script Resource.
void testSharedOwnerLifetime() {
  auto tapeA = makeTape("A", 220.0, 10);
  auto tapeB_shared = makeTape("B_shared", 330.0, 10);
  auto tapeD = makeTape("D", 550.0, 6);

  ContinuousEngine engine(kRate);
  engine.setPreRenderEnabled(true);
  engine.loadActiveDeck(tapeA, 0, 1.0f, 1);
  // Owner 1 of tapeB_shared: standby deck Resource
  CHECK(engine.loadNextDeck(tapeB_shared, 0, 1.0f, 2), "shared: loadNextDeck failed");
  paceWorker(true);

  std::vector<float> buf(static_cast<size_t>(kBlock) * 2);
  auto renderFrames = [&](int64_t frames) {
    for (int64_t done = 0; done < frames; done += kBlock) {
      const int n = static_cast<int>(std::min<int64_t>(kBlock, frames - done));
      engine.renderBlock(buf.data(), n, nullptr);
      paceWorker(true);
    }
    engine.collectRetired();
  };

  renderFrames(kRate / 2);
  std::string err;
  const int64_t origin = engine.engineFrame() + kRate / 2;
  // Owner 2 of tapeB_shared: script Resource
  auto s = makeScript(tapeA, tapeB_shared, origin, kRate, origin, 0, 1, 2, "s_shared", 20, err);
  CHECK(s != nullptr, "shared: script prepare failed: %s", err.c_str());
  CHECK(engine.armScript(s), "shared: armScript failed");
  paceWorker(true);

  // Run through handover: decks_[1] clears Owner 1 (retiring loadNextDeck's Resource!)
  // and installs Owner 2 (script Resource). collectRetired() runs immediately after.
  renderFrames(kRate / 2 + kRate + kBlock);
  int sharedHandovers = 0;
  { EngineEvent ev; while (engine.popEvent(ev)) if (ev.type == EngineEvent::Type::HANDOVER) ++sharedHandovers; }
  CHECK(sharedHandovers == 1, "shared: expected 1 handover, got %d", sharedHandovers);
  const Stats atHandover = snap(engine);

  // Now play 1.0 s solo on B_shared: MUST still be registered and hit ring with 0 fallbacks!
  renderFrames(kRate);
  const Stats afterSoloB = snap(engine);

  const uint64_t hits = afterSoloB.soloHits - atHandover.soloHits;
  const uint64_t fb = afterSoloB.soloFallbacks - atHandover.soloFallbacks;
  std::printf("[shared_owner] postHandover sharedB hits=%llu fallbacks=%llu\n",
              (unsigned long long)hits, (unsigned long long)fb);
  CHECK(hits >= static_cast<uint64_t>(kRate),
        "shared: B_shared lost registration when first owner retired (hits=%llu fb=%llu)",
        (unsigned long long)hits, (unsigned long long)fb);
  CHECK(fb == 0, "shared: B_shared had fallbacks=%llu", (unsigned long long)fb);

  // Also arm a cancelled script whose inTape IS tapeB_shared (while active deck still plays it).
  // Retiring the cancelled script must NOT unregister tapeB_shared!
  const int64_t cancelOrigin = engine.engineFrame() + kRate;
  const int64_t bSrcCancel = engine.currentSourceFrame() + kRate;
  auto sCancelSame = makeScript(tapeB_shared, tapeB_shared, cancelOrigin, kRate, bSrcCancel, 0, 2, 4,
                                "s_cancel_same", 21, err);
  CHECK(sCancelSame != nullptr && engine.armScript(sCancelSame), "shared: arm cancel-same failed");
  CHECK(engine.withdrawScript(21, false), "shared: withdraw cancel-same failed");
  renderFrames(kRate / 4);
  sCancelSame.reset();
  engine.collectRetired();
  const Stats beforeStillActive = snap(engine);
  renderFrames(kRate / 2);
  const Stats afterStillActive = snap(engine);
  const uint64_t activeHits = afterStillActive.soloHits - beforeStillActive.soloHits;
  const uint64_t activeFb = afterStillActive.soloFallbacks - beforeStillActive.soloFallbacks;
  std::printf("[shared_owner] afterCancelledSameInTape activeB hits=%llu fallbacks=%llu\n",
              (unsigned long long)activeHits, (unsigned long long)activeFb);
  CHECK(activeHits >= static_cast<uint64_t>(kRate / 2) && activeFb == 0,
        "shared: retiring cancelled script broke active deck B_shared (hits=%llu fb=%llu)",
        (unsigned long long)activeHits, (unsigned long long)activeFb);

  // Now move to D and retire all prior owners of B_shared; verify B_shared's shared_ptr
  // is actually released (use_count drops to 1 = only our local test variable!).
  s.reset();
  CHECK(engine.moveTo(tapeD, 0, 1.0f, 3), "shared: moveTo D failed");
  renderFrames(kRate / 4);
  paceWorker(true);
  engine.collectRetired();
  const long refCountAfterRetire = tapeB_shared.use_count();
  std::printf("[shared_owner] tapeB_shared.use_count after last owner retired=%ld (want 1)\n",
              refCountAfterRetire);
  CHECK(refCountAfterRetire == 1,
        "shared: stale registration leaked tapeB_shared (use_count=%ld, want 1)",
        refCountAfterRetire);
}

// 4) Post-handover seekActiveDeck() must also prime and hit the solo ring on the inherited inTape.
void testPostHandoverSeek() {
  auto tapeA = makeTape("A", 220.0, 10);
  auto tapeB = makeTape("B", 330.0, 12);
  ContinuousEngine engine(kRate);
  engine.setPreRenderEnabled(true);
  engine.loadActiveDeck(tapeA, 0, 1.0f, 1);
  paceWorker(true);

  std::vector<float> buf(static_cast<size_t>(kBlock) * 2);
  auto renderFrames = [&](int64_t frames) {
    for (int64_t done = 0; done < frames; done += kBlock) {
      const int n = static_cast<int>(std::min<int64_t>(kBlock, frames - done));
      engine.renderBlock(buf.data(), n, nullptr);
      paceWorker(true);
    }
    engine.collectRetired();
  };

  renderFrames(kRate / 2);
  std::string err;
  const int64_t origin = engine.engineFrame() + kRate / 2;
  auto s = makeScript(tapeA, tapeB, origin, kRate, origin, 0, 1, 2, "s_seek", 30, err);
  CHECK(s != nullptr && engine.armScript(s), "seek: arm failed");
  renderFrames(kRate / 2 + kRate + kRate / 4);
  int seekHandovers = 0;
  { EngineEvent ev; while (engine.popEvent(ev)) if (ev.type == EngineEvent::Type::HANDOVER) ++seekHandovers; }
  CHECK(seekHandovers == 1, "seek: expected 1 handover, got %d", seekHandovers);

  // Seek on inherited B tape to 5 s
  CHECK(engine.seekActiveDeck(5 * int64_t(kRate)), "seek: seekActiveDeck refused");
  paceWorker(true);
  const Stats beforeSeekPlay = snap(engine);
  renderFrames(kRate);
  const Stats afterSeekPlay = snap(engine);

  const uint64_t hits = afterSeekPlay.soloHits - beforeSeekPlay.soloHits;
  const uint64_t fb = afterSeekPlay.soloFallbacks - beforeSeekPlay.soloFallbacks;
  std::printf("[post_handover_seek] hits=%llu fallbacks=%llu\n",
              (unsigned long long)hits, (unsigned long long)fb);
  CHECK(hits >= static_cast<uint64_t>(kRate), "seek: post-handover seek missed ring (hits=%llu fb=%llu)",
        (unsigned long long)hits, (unsigned long long)fb);
  CHECK(fb == 0, "seek: post-handover seek had fallbacks=%llu", (unsigned long long)fb);
}

// 5) ARM refusal after armScript() registered+primed inTape must retire cleanly without leaking
//    the refused tape or breaking active/standby ring playback.
void testArmRefusalCleanup() {
  auto tapeA = makeTape("A", 220.0, 4);
  auto tapeOther = makeTape("OTHER", 275.0, 4);
  auto tapeB_standby = makeTape("B_standby", 330.0, 6);
  auto tapeB_refuse = makeTape("B_refuse", 440.0, 6);

  ContinuousEngine engine(kRate);
  engine.setPreRenderEnabled(true);
  engine.loadActiveDeck(tapeA, 0, 1.0f, 1);
  CHECK(engine.loadNextDeck(tapeB_standby, 0, 1.0f, 2), "refuse: loadNextDeck failed");
  paceWorker(true);

  std::vector<float> buf(static_cast<size_t>(kBlock) * 2);
  auto renderFrames = [&](int64_t frames) {
    for (int64_t done = 0; done < frames; done += kBlock) {
      const int n = static_cast<int>(std::min<int64_t>(kBlock, frames - done));
      engine.renderBlock(buf.data(), n, nullptr);
      paceWorker(true);
    }
    engine.collectRetired();
  };

  renderFrames(kRate / 2);
  std::string err;
  const int64_t origin = engine.engineFrame() + kRate;
  // Mismatched outTape (tapeOther != active tapeA) triggers SWAP_REFUSED("out_changed")
  // in applyCommands AFTER armScript() registered & primed tapeB_refuse on the standby slot.
  auto s = makeScript(tapeOther, tapeB_refuse, origin, kRate, origin, 0, 99, 100, "s_refuse", 40, err);
  CHECK(s != nullptr && engine.armScript(s), "refuse: armScript failed");
  s.reset();
  renderFrames(kRate / 4);
  paceWorker(true);
  engine.collectRetired();

  bool sawRefused = false;
  EngineEvent ev;
  while (engine.popEvent(ev)) {
    if (ev.type == EngineEvent::Type::SWAP_REFUSED && std::strcmp(ev.detail, "out_changed") == 0) sawRefused = true;
  }
  CHECK(sawRefused, "refuse: expected SWAP_REFUSED(out_changed)");
  CHECK(tapeB_refuse.use_count() == 1,
        "refuse: refused script leaked tapeB_refuse registration (use_count=%ld, want 1)",
        tapeB_refuse.use_count());

  // Unpin/refill standby worker and confirm active + gapless standby both hit ring with 0 fallbacks.
  paceWorker(true);
  paceWorker(true);
  const Stats beforeActive = snap(engine);
  renderFrames(kRate);
  const Stats afterActive = snap(engine);
  const uint64_t activeHits = afterActive.soloHits - beforeActive.soloHits;
  const uint64_t activeFb = afterActive.soloFallbacks - beforeActive.soloFallbacks;
  std::printf("[arm_refusal] activeA hits=%llu fallbacks=%llu use_count=%ld\n",
              (unsigned long long)activeHits, (unsigned long long)activeFb,
              tapeB_refuse.use_count());
  CHECK(activeHits >= static_cast<uint64_t>(kRate) && activeFb == 0,
        "refuse: active deck missed ring after refusal (hits=%llu fb=%llu)",
        (unsigned long long)activeHits, (unsigned long long)activeFb);

  // Finish tapeA -> gapless boundary into tapeB_standby -> 0.5 s solo B_standby.
  renderFrames(3 * kRate);
  const Stats beforeStandby = snap(engine);
  renderFrames(kRate / 2);
  const Stats afterStandby = snap(engine);
  const uint64_t standbyHits = afterStandby.soloHits - beforeStandby.soloHits;
  const uint64_t standbyFb = afterStandby.soloFallbacks - beforeStandby.soloFallbacks;
  std::printf("[arm_refusal] postGaplessB hits=%llu fallbacks=%llu\n",
              (unsigned long long)standbyHits, (unsigned long long)standbyFb);
  CHECK(standbyHits >= static_cast<uint64_t>(kRate / 2) && standbyFb == 0,
        "refuse: standby deck B_standby stalled after refusal (hits=%llu fb=%llu)",
        (unsigned long long)standbyHits, (unsigned long long)standbyFb);
}

// 6) Unregistering a tape referenced as pinPrevTape (F5) must clear the stale pointer
//    without stalling or leaking.
void testStalePinPrevTapeCleanup() {
  auto tapeA = makeTape("A_prev", 220.0, 10);
  auto tapeB = makeTape("B_new", 330.0, 10);
  ContinuousEngine engine(kRate);
  engine.setPreRenderEnabled(true);
  engine.loadActiveDeck(tapeA, 0, 1.0f, 1);
  paceWorker(true);
  std::vector<float> buf(static_cast<size_t>(kBlock) * 2);
  engine.renderBlock(buf.data(), kBlock, nullptr);
  paceWorker(true);

  // loadNextDeck(tapeB) sets standby pin; replace immediately with moveTo(tapeB) and retire tapeA
  // so unregisterSoloTape(tapeA) runs cleanly (pinPrevTape cleanup path).
  CHECK(engine.loadNextDeck(tapeB, 0, 1.0f, 2), "f5: loadNextDeck failed");
  CHECK(engine.moveTo(tapeB, 0, 1.0f, 2), "f5: moveTo failed");
  engine.renderBlock(buf.data(), kBlock, nullptr);
  engine.collectRetired();
  paceWorker(true);
  CHECK(tapeA.use_count() == 1, "f5: tapeA leaked (use_count=%ld, want 1)", tapeA.use_count());
  const Stats before = snap(engine);
  for (int64_t done = 0; done < kRate; done += kBlock) {
    engine.renderBlock(buf.data(), static_cast<int>(std::min<int64_t>(kBlock, kRate - done)), nullptr);
    paceWorker(true);
  }
  const Stats after = snap(engine);
  const uint64_t hits = after.soloHits - before.soloHits;
  const uint64_t fb = after.soloFallbacks - before.soloFallbacks;
  std::printf("[stale_pin_prev] hits=%llu fallbacks=%llu tapeA.use_count=%ld\n",
              (unsigned long long)hits, (unsigned long long)fb, tapeA.use_count());
  CHECK(hits >= static_cast<uint64_t>(kRate) && fb == 0,
        "f5: active tapeB missed ring after tapeA retired (hits=%llu fb=%llu)",
        (unsigned long long)hits, (unsigned long long)fb);
}

// 7) Prime limited at arm time by the incoming tape's decoded watermark: the
//    script inTape covers exactly up to handoverIn when armScript primes the
//    standby slot, so the synchronous prime fills ZERO blocks. The rest of the
//    tape is decoded immediately afterwards, long before the handover. The
//    standby producer is pinned-stalled on the pre-command deck tape for the
//    whole script, so without topping the prime up from the worker the
//    handover block itself must direct-read the frames after completion
//    (made mid-block by the +240 origin offset, deterministically).
void testDecodedLimitedPrimeTopUp() {
  const int64_t inStart = 2 * kRate;
  const int64_t mixFrames = 8 * kRate;
  const int64_t handoverIn = inStart + mixFrames;
  const int64_t totalB = 48 * kRate;
  const std::string pathB =
      "/tmp/bitchord-handover-solo-" + std::to_string(::getpid()) + "-b.pcm";
  ::unlink(pathB.c_str());
  TapeFileWriter writer;
  std::string werr;
  CHECK(writer.create(pathB, totalB, nullptr, kRate, werr), "writer create: %s", werr.c_str());
  const std::vector<float> pcmB = tapePcm(330.0, totalB);
  CHECK(writer.append(pcmB.data(), handoverIn), "writer append prefix");
  // No finish(): the watermark stays at handoverIn while the writer lives.

  auto tapeA_deck = makeTape("A", 220.0, 48);
  auto tapeA_script = makeTape("A", 220.0, 48);
  auto tapeB_deck = openFileTape(pathB);
  auto tapeB_script = openFileTape(pathB);
  CHECK(tapeB_deck && tapeB_script, "file tapes opened");
  if (!tapeB_deck || !tapeB_script) { writer.close(false); return; }
  CHECK(tapeB_script->decodedFrames() == handoverIn,
        "script inTape decoded=%lld want %lld", (long long)tapeB_script->decodedFrames(),
        (long long)handoverIn);

  ContinuousEngine engine(kRate);
  engine.setPreRenderEnabled(true);
  engine.loadActiveDeck(tapeA_deck, 0, 1.0f, 1);
  CHECK(engine.loadNextDeck(tapeB_deck, inStart, 1.0f, 2), "limited: loadNextDeck failed");
  paceWorker(true);

  std::vector<float> buf(static_cast<size_t>(kBlock) * 2);
  auto renderFrames = [&](int64_t frames) {
    for (int64_t done = 0; done < frames; done += kBlock) {
      const int n = static_cast<int>(std::min<int64_t>(kBlock, frames - done));
      engine.renderBlock(buf.data(), n, nullptr);
      paceWorker(true);
    }
    engine.collectRetired();
  };

  renderFrames(kRate / 2);
  const int64_t origin = engine.engineFrame() + kRate / 2 + 240;
  const int64_t outStart = engine.currentSourceFrame() + kRate / 2 + 240;
  std::string err;
  auto s = makeScriptUnity(tapeA_script, tapeB_script, origin, mixFrames, outStart, inStart,
                           "s_limited", 50, err);
  CHECK(s != nullptr, "limited: script prepare failed: %s", err.c_str());
  if (!s) { writer.close(false); return; }
  CHECK(engine.armScript(s), "limited: armScript failed");
  // The rest of the incoming tape decodes now, seconds before the handover.
  CHECK(writer.append(pcmB.data() + handoverIn * 2, totalB - handoverIn), "writer append rest");
  CHECK(writer.finish(totalB), "writer finish");
  writer.close(true);

  const Stats atArm = snap(engine);
  renderFrames(kRate / 2 + 240 + mixFrames + kBlock);
  const Stats atHandover = snap(engine);
  int handovers = 0;
  { EngineEvent ev; while (engine.popEvent(ev)) if (ev.type == EngineEvent::Type::HANDOVER) ++handovers; }
  CHECK(handovers == 1, "limited: expected 1 handover, got %d", handovers);
  renderFrames(kRate);
  const Stats afterSolo = snap(engine);

  const uint64_t fbToHandover = atHandover.soloFallbacks - atArm.soloFallbacks;
  const uint64_t fbSolo = afterSolo.soloFallbacks - atHandover.soloFallbacks;
  const uint64_t hitsSolo = afterSolo.soloHits - atHandover.soloHits;
  std::printf("[decoded_limited_prime] fbToHandover=%llu fbSolo=%llu hitsSolo=%llu\n",
              (unsigned long long)fbToHandover, (unsigned long long)fbSolo,
              (unsigned long long)hitsSolo);
  CHECK(fbToHandover == 0,
        "limited: handover block direct-read %llu frames (prime was not topped up)",
        (unsigned long long)fbToHandover);
  CHECK(fbSolo == 0 && hitsSolo >= static_cast<uint64_t>(kRate),
        "limited: post-handover solo missed ring (fb=%llu hits=%llu)",
        (unsigned long long)fbSolo, (unsigned long long)hitsSolo);
  ::unlink(pathB.c_str());
}

int g_exitCode = 1;

void* runAllTests(void*) {
  testRepeatedHandovers();
  testCancelledScript();
  testSharedOwnerLifetime();
  testPostHandoverSeek();
  testArmRefusalCleanup();
  testStalePinPrevTapeCleanup();
  testDecodedLimitedPrimeTopUp();
  if (failures) {
    std::fprintf(stderr, "HANDOVER_SOLO_REGRESSION_FAIL failures=%d\n", failures);
    g_exitCode = 1;
    return nullptr;
  }
  std::printf("HANDOVER_SOLO_REGRESSION_PASS\n");
  g_exitCode = 0;
  return nullptr;
}

}  // namespace

int main() {
  // Legs construct ContinuousEngine on the stack; under ASan its frame (solo
  // rings included) can exceed the default 8 MiB main-thread stack. Run the
  // legs on a thread with an explicitly large stack.
  pthread_attr_t attr;
  pthread_t thread;
  if (pthread_attr_init(&attr) != 0 ||
      pthread_attr_setstacksize(&attr, size_t(512) * 1024 * 1024) != 0 ||
      pthread_create(&thread, &attr, &runAllTests, nullptr) != 0) {
    runAllTests(nullptr);
    return g_exitCode;
  }
  pthread_attr_destroy(&attr);
  pthread_join(thread, nullptr);
  return g_exitCode;
}
