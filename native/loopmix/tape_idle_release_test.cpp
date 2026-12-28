// Releasing a paused engine's tape pages, and a playing one's played ones: they leave the mapping and the page cache, and playback cannot tell.
// Linux only, on a disk file system (tmpfs has no page cache to evict from): pass a directory, default ".".
// Build: g++ -std=c++20 -O2 -fno-fast-math -ffp-contract=off -pthread -I native -I native/third_party
//        native/loopmix/{loop_mix_renderer,continuous_engine,tape_idle_release_test}.cpp
// -DOLD_TAPE_DROP replaces the release with the fsync + fadvise it superseded; the residency checks must fail.
#include "loopmix/output_ring.h"
#include "loopmix/tape_file.h"

#include <sys/mman.h>
#include <sys/resource.h>

#include <atomic>
#include <chrono>
#include <cinttypes>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <random>
#include <string>
#include <thread>
#include <vector>

using namespace bitchord::loopmix;

namespace {
constexpr int64_t kRate = 48000;
constexpr int kBlock = 480;
std::string dir = ".";
int failures = 0;
#define CHECK(cond, ...)                                        \
  do {                                                          \
    if (!(cond)) {                                              \
      std::fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); \
      std::fprintf(stderr, __VA_ARGS__);                        \
      std::fprintf(stderr, "\n");                               \
      ++failures;                                               \
    }                                                           \
  } while (0)

float sample(int seed, int64_t frame, int channel) {
  // Distinct at every frame, so a wrong page is a wrong sample. Quiet enough to stay off the limiter.
  const uint32_t h = uint32_t(frame * 2 + channel) * 2654435761u + uint32_t(seed) * 40503u;
  return 0.05f * (float(h >> 8) / float(1 << 24) - 0.5f) +
         0.2f * float(std::sin(2 * M_PI * (180.0 + 40 * seed) * double(frame) / kRate + channel));
}
std::vector<float> pcm(int seed, int64_t from, int64_t frames) {
  std::vector<float> out(size_t(frames) * 2);
  for (int64_t i = 0; i < frames; ++i)
    for (int c = 0; c < 2; ++c) out[size_t(i * 2 + c)] = sample(seed, from + i, c);
  return out;
}
std::string writeTape(int seed, int seconds) {
  const std::string path = dir + "/idle-release-" + std::to_string(::getpid()) + "-" + std::to_string(seed) + ".pcm";
  TapeFileWriter writer;
  std::string err;
  ::unlink(path.c_str());
  CHECK(writer.create(path, seconds * kRate, nullptr, int(kRate), err), "create: %s", err.c_str());
  for (int s = 0; s < seconds; ++s) CHECK(writer.append(pcm(seed, s * kRate, kRate).data(), kRate), "append");
  CHECK(writer.finish(seconds * kRate), "finish");
  writer.close(true);
  return path;
}
std::shared_ptr<TapeSource> openTape(const std::string& path) {
  auto tape = std::make_shared<TapeSource>();
  std::string err;
  CHECK(tape->openMmap(path, int(kRate), err), "open: %s", err.c_str());
  return tape;
}
void readAll(const TapeSource& tape) {
  volatile float sink = 0;
  for (int64_t f = 0; f < tape.decodedFrames(); f += 64) sink = sink + tape.data()[f * 2];
}

// Resident pages of this mapping alone, from smaps: what the phone's "Other mmap" counts.
int64_t mappedRssKb(const TapeSource& tape) {
  const auto at = reinterpret_cast<uintptr_t>(tape.data());
  std::ifstream smaps("/proc/self/smaps");
  std::string line;
  bool inside = false;
  while (std::getline(smaps, line)) {
    uintptr_t from = 0, to = 0;
    if (std::sscanf(line.c_str(), "%" SCNxPTR "-%" SCNxPTR " ", &from, &to) == 2 && line.find(':') > 16)
      inside = at >= from && at < to;
    else if (inside && line.rfind("Rss:", 0) == 0) return std::atoll(line.c_str() + 4);
  }
  return -1;
}
// Pages of [from, to) in the page cache, whoever maps them.
int64_t cachedKb(const TapeSource& tape, int64_t from, int64_t to) {
  const uintptr_t page = uintptr_t(::sysconf(_SC_PAGESIZE));
  from = std::max<int64_t>(0, from);
  to = std::min(to, tape.decodedFrames());
  const uintptr_t first = reinterpret_cast<uintptr_t>(tape.data() + from * 2) / page * page;
  const uintptr_t last = (reinterpret_cast<uintptr_t>(tape.data() + to * 2) + page - 1) / page * page;
  std::vector<unsigned char> pages((last - first) / page);
  CHECK(::mincore(reinterpret_cast<void*>(first), last - first, pages.data()) == 0, "mincore");
  int64_t resident = 0;
  for (auto p : pages) resident += p & 1;
  return resident * int64_t(page) / 1024;
}
bool fullyCached(const TapeSource& tape, int64_t from, int64_t to) {
  // Read-ahead after the release is asynchronous: give it a moment.
  const int64_t want = (std::min(to, tape.decodedFrames()) - std::max<int64_t>(0, from)) * 8 / 1024;
  for (int i = 0; i < 200; ++i) {
    if (cachedKb(tape, from, to) >= want) return true;
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
  return false;
}

#ifdef OLD_TAPE_DROP
std::vector<std::string> oldPaths;
void releaseAll(ContinuousEngine&) {
  for (const auto& path : oldPaths) {
    const int fd = ::open(path.c_str(), O_RDWR);
    ::fsync(fd);
    ::posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    ::close(fd);
  }
}
#else
void releaseAll(ContinuousEngine& engine) {
  int64_t bytes = engine.releaseIdleTapePages(true);
  int steps = 0;
  while (bytes >= 0 && ++steps < 10000) {
    CHECK(bytes <= ContinuousEngine::kIdleReleaseFrames * 8, "unbounded step %lld", (long long)bytes);
    bytes = engine.releaseIdleTapePages(false);
  }
  CHECK(bytes == -1, "the pass never completed");
}
#endif

std::shared_ptr<PreparedScript> makeScript(const std::shared_ptr<TapeSource>& out, const std::shared_ptr<TapeSource>& in,
                                           int64_t outStart, int64_t inStart, int64_t length, uint64_t outToken,
                                           uint64_t inToken) {
  auto r = std::make_unique<Renderer>(int(kRate));
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = 0.5;
  CHECK(r->setVc108Rack(club), "rack");
  const double sec = double(length) / kRate;
  const int64_t span = length + 4800;
  for (int d = 0; d < 2; ++d) {
    auto& deck = r->deck(d);
    const int64_t start = d ? inStart : outStart;
    deck.bindTape((d ? in : out)->data() + start * 2, span);
    deck.regionStart = double(start) / kRate;
    deck.runOn = true;
    deck.stopAt = d ? 1e9 : sec;
    deck.knotTimes = {0.0, double(span)};
    deck.knotPositions = {0.0, double(span)};
    deck.prepareKnotRateCurves();
    for (int k = 0; k <= 8; ++k) {
      deck.gain.times.push_back(k / 8.0 * sec);
      deck.gain.values.push_back(float(d ? std::sin(k * M_PI / 16) : std::cos(k * M_PI / 16)));
    }
  }
  CHECK(r->setExternalLimiter(true), "limiter");
  r->prepare();
  std::string err;
  auto script = prepareContinuousScript(std::move(r), "s", 1, 0, sec, double(inStart + length) / kRate, out, in, err);
  CHECK(script, "prepare: %s", err.c_str());
  if (!script) return {};
  script->outToken = outToken;
  script->inToken = inToken;
  script->anchorToActiveDeck = true;
  script->originEngineFrame = 1 << 30;  // re-anchored by the render thread
  script->horizonEngineFrame += script->originEngineFrame;
  script->endEngineFrame += script->originEngineFrame;
  return script;
}

void testPagesLeave() {
  const auto path = writeTape(1, 120);
#ifdef OLD_TAPE_DROP
  oldPaths = {path};
#endif
  ContinuousEngine engine;
  auto tape = openTape(path);
  // The same song on both decks: two mappings of one file. The standby one starts at 90 s.
  auto twin = openTape(path);
  engine.loadActiveDeck(tape, 0, 1.f, 1);
  engine.loadNextDeck(twin, 90 * kRate, 1.f, 2);
  std::vector<float> out(kBlock * 2);
  for (int i = 0; i < 100; ++i) engine.renderBlock(out.data(), kBlock);
  readAll(*tape);
  readAll(*twin);
  const int64_t before = mappedRssKb(*tape) + mappedRssKb(*twin);
  const int64_t cachedBefore = cachedKb(*tape, 0, 120 * kRate);
  releaseAll(engine);
  const int64_t after = mappedRssKb(*tape) + mappedRssKb(*twin);
  const int64_t cachedAfter = cachedKb(*tape, 0, 120 * kRate);
  std::printf("two mappings of a 120 s tape: mapped %lld -> %lld KiB, page cache %lld -> %lld KiB\n",
              (long long)before, (long long)after, (long long)cachedBefore, (long long)cachedAfter);
  CHECK(before > 85000, "tape was not resident to begin with: %lld KiB", (long long)before);
  // Kept: 0..13 s and 88..102 s, in each mapping: about 10.1 MiB of the 45.
  CHECK(after < 24000, "pages stayed mapped: %lld KiB", (long long)after);
  CHECK(cachedAfter < 14000, "pages stayed in the page cache: %lld KiB", (long long)cachedAfter);
  CHECK(fullyCached(*tape, 0, 12 * kRate), "the playhead's pages went");
  CHECK(fullyCached(*twin, 89 * kRate, 101 * kRate), "the standby start's pages went");
#ifndef OLD_TAPE_DROP
  // The idle reap may not touch a file the engine maps, nor its read-ahead.
  CHECK(!TapeSource::evictUnmappedFile(path), "evicted a mapped tape");
  CHECK(fullyCached(*tape, 0, 12 * kRate), "the reap dropped the read-ahead");
#endif
  ::unlink(path.c_str());
}

#ifndef OLD_TAPE_DROP
void testUnmappedEviction() {
  const auto path = writeTape(2, 20);
  { auto tape = openTape(path); readAll(*tape); }
  CHECK(TapeSource::evictUnmappedFile(path), "closed tape not evicted");
  CHECK(!TapeSource::evictUnmappedFile(path + ".missing"), "evicted a missing file");
  auto tape = openTape(path);
  CHECK(cachedKb(*tape, 10 * kRate, 20 * kRate) < 500, "closed tape still cached");
  ::unlink(path.c_str());
}

// Play, mix, hand over, seek: once straight through and once releasing at every pause.
void testBitIdentical(bool worker) {
  const auto pathA = writeTape(3, 90), pathB = writeTape(4, 90);
  int64_t majorFaults = 0;
  auto run = [&](bool release) {
    ContinuousEngine engine;
    engine.setPreRenderEnabled(worker);
    auto a = openTape(pathA);
    engine.loadActiveDeck(a, 5 * kRate, 1.f, 1);
    engine.loadNextDeck(openTape(pathB), 0, 1.f, 2);
    std::vector<float> all;
    std::vector<float> block(kBlock * 2);
    bool resumed = false;  // the pages were seen resident just before this play
    auto play = [&](double seconds) {
      for (int i = 0; i < int(seconds * 100); ++i) {
        rusage from{}, to{};
        ::getrusage(RUSAGE_THREAD, &from);
        engine.renderBlock(block.data(), kBlock);
        ::getrusage(RUSAGE_THREAD, &to);
        if (release && resumed) majorFaults += to.ru_majflt - from.ru_majflt;
        all.insert(all.end(), block.begin(), block.end());
        if (i % 2 == 0) engine.collectRetired();
        if (i % 2 == 0 && release) engine.releasePlayedTapePages();
        if (worker) std::this_thread::sleep_for(std::chrono::microseconds(500));
      }
      resumed = false;
    };
    auto pause = [&](const TapeSource& tape, int64_t from, int64_t to) {
      resumed = true;
      if (!release) return;
      releaseAll(engine);
      CHECK(fullyCached(tape, from, to), "not resident before resume: %lld..%lld", (long long)from, (long long)to);
    };
    play(4);  // 9 s
    pause(*a, 9 * kRate, 17 * kRate);
    play(1);  // 10 s
    CHECK(engine.seekActiveDeck(60 * kRate), "seek");
    pause(*a, 60 * kRate, 68 * kRate);  // sought but not rendered yet
    play(2);
    CHECK(engine.seekActiveDeck(20 * kRate), "seek back");
    play(1);  // 21 s
    a.reset();  // the engine is the only owner, as in the app: a mapping it cannot see would hold pages
    // As the JNI does: a script maps both files again.
    auto scriptA = openTape(pathA), scriptB = openTape(pathB);
    CHECK(engine.armScript(makeScript(scriptA, scriptB, 40 * kRate, 50 * kRate, 8 * kRate, 1, 3)), "arm");
    pause(*scriptA, 40 * kRate, 48 * kRate);  // armed, not yet taken by the render thread
    CHECK(!release || fullyCached(*scriptB, 50 * kRate, 58 * kRate), "incoming window not resident");
    play(3);  // 24 s
    pause(*scriptA, 40 * kRate, 48 * kRate);
    play(20);  // 44 s: 4 s into the mix
    CHECK(engine.liveMix().state == LiveMix::RUNNING, "the mix is not running");
    pause(*scriptB, 50 * kRate, 66 * kRate);
    play(10);  // 6 s after the handover, at 64 s of B
    CHECK(engine.currentSourceFrame() == 64 * kRate, "handover missed: %lld", (long long)engine.currentSourceFrame());
    pause(*scriptB, 64 * kRate, 72 * kRate);
    if (release) {
      // The mix is over: its windows go too.
      CHECK(cachedKb(*scriptA, 38 * kRate, 50 * kRate) < 1000, "a finished mix kept the outgoing window");
      CHECK(cachedKb(*scriptB, 49 * kRate, 60 * kRate) < 1000, "a finished mix kept the incoming window");
    }
    play(5);
    return all;
  };
  const auto plain = run(false), released = run(true);
  CHECK(plain.size() == released.size() && !std::memcmp(plain.data(), released.data(), plain.size() * 4),
        "output differs (worker=%d)", worker);
  CHECK(majorFaults == 0, "a resume read from disk on the render thread: %lld", (long long)majorFaults);
  std::printf("bit-identical over %zu frames, worker=%d, render-thread major faults after release: %lld\n",
              plain.size() / 2, worker, (long long)majorFaults);
  ::unlink(pathA.c_str());
  ::unlink(pathB.c_str());
}

// The release never stops while the audio plays, as if every resume landed in the middle of a step.
void testReleaseWhilePlaying(int seconds) {
  const auto path = writeTape(5, 90);
  auto run = [&](bool release) {
    ContinuousEngine engine;
    engine.loadActiveDeck(openTape(path), 0, 1.f, 1);
    std::atomic<bool> stop{false};
    std::vector<float> all(size_t(seconds) * kRate * 2);
    std::thread render([&] {
      for (int i = 0; i < seconds * 100; ++i) {
        engine.renderBlock(all.data() + size_t(i) * kBlock * 2, kBlock);
        std::this_thread::sleep_for(std::chrono::microseconds(500));
      }
      stop.store(true);
    });
    while (!stop.load()) {
      if (release) engine.releaseIdleTapePages(false);
      engine.collectRetired();
      std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    render.join();
    return all;
  };
  CHECK(run(false) == run(true), "releasing during playback changed the output");
  ::unlink(path.c_str());
}

// While a song plays, what it has already played leaves memory; what is next, and a seek back, stay ready.
void testPlayedPagesLeave() {
  const auto path = writeTape(9, 100);
  int64_t majorFaults = 0;
  auto run = [&](bool release) {
    ContinuousEngine engine;
    engine.setPreRenderEnabled(true);
    auto tape = openTape(path);
    engine.loadActiveDeck(tape, 0, 1.f, 1);
    std::vector<float> all, block(kBlock * 2);
    int64_t largest = 0;
    int steps = 0;
    auto play = [&](int seconds) {
      for (int i = 0; i < seconds * 100; ++i) {
        rusage from{}, to{};
        ::getrusage(RUSAGE_THREAD, &from);
        engine.renderBlock(block.data(), kBlock);
        ::getrusage(RUSAGE_THREAD, &to);
        if (release) majorFaults += to.ru_majflt - from.ru_majflt;
        all.insert(all.end(), block.begin(), block.end());
        if (i % 2 == 0) {
          engine.collectRetired();
          if (release) {
            const int64_t bytes = engine.releasePlayedTapePages();
            largest = std::max(largest, bytes);
            steps += bytes > 0;
          }
        }
        std::this_thread::sleep_for(std::chrono::microseconds(500));
      }
    };
    // Behind the playhead: 10 s, and up to one step not due yet.
    const int64_t kept = ContinuousEngine::kPlayedBehindSec * kRate + ContinuousEngine::kIdleReleaseFrames;
    auto check = [&](const char* when, int64_t at) {
      CHECK(engine.currentSourceFrame() == at, "%s: playhead at %lld", when, (long long)engine.currentSourceFrame());
      const int64_t behind = cachedKb(*tape, 0, at - kept), mapped = mappedRssKb(*tape);
      std::printf("%s, release=%d: played audio still cached %lld KiB, tape mapped %lld KiB\n", when, release,
                  (long long)behind, (long long)mapped);
      if (release) {
        CHECK(behind < 200, "%s: played pages stayed: %lld KiB", when, (long long)behind);
        CHECK(mapped < 12000, "%s: mapped %lld KiB", when, (long long)mapped);
      } else CHECK(mapped > at * 8 / 1024 * 9 / 10, "%s: control run was not resident", when);
      // The read-ahead is 8 s long and moves on every 4.
      CHECK(fullyCached(*tape, at - 9 * kRate, at + 4 * kRate), "%s: near pages went", when);
    };
    play(82);  // just after a step: pages up to 71 s are out
    check("82 s", 82 * kRate);
    const int firstSteps = steps;
    // A little back, to released pages just before the read-ahead window: they are read ahead again.
    if (release) CHECK(cachedKb(*tape, 69 * kRate, 71 * kRate) < 200, "nothing to read back at 70 s");
    CHECK(engine.seekActiveDeck(70 * kRate), "seek");
    CHECK(fullyCached(*tape, 70 * kRate, 82 * kRate), "a short seek back was not read ahead");
    play(1);
    CHECK(engine.seekActiveDeck(5 * kRate), "seek");
    CHECK(fullyCached(*tape, 5 * kRate, 50 * kRate), "a long seek back was not read ahead");
    play(60);
    if (release) {
      check("replayed", 65 * kRate);
      CHECK(firstSteps == 13 && largest <= ContinuousEngine::kIdleReleaseFrames * 8, "%d steps, largest %lld",
            firstSteps, (long long)largest);
    }
    return all;
  };
  CHECK(run(false) == run(true), "releasing played pages changed the output");
  CHECK(majorFaults == 0, "the render thread read from disk: %lld", (long long)majorFaults);
  ::unlink(path.c_str());
}

// A seek into a part that has left memory, played at once as the app does, then a mix from there: every sample
// from the first one after the seek is what an engine that never released anything plays.
void testReplayReleasedIntoMix() {
  const auto pathA = writeTape(10, 100), pathB = writeTape(11, 60);
  int64_t majorFaults = 0;
  auto run = [&](bool release) {
    ContinuousEngine engine;
    engine.setPreRenderEnabled(true);
    auto a = openTape(pathA);
    engine.loadActiveDeck(a, 0, 1.f, 1);
    engine.loadNextDeck(openTape(pathB), 0, 1.f, 2);
    std::vector<float> all, block(kBlock * 2);
    bool measure = false;
    auto play = [&](int seconds) {
      for (int i = 0; i < seconds * 100; ++i) {
        rusage from{}, to{};
        ::getrusage(RUSAGE_THREAD, &from);
        engine.renderBlock(block.data(), kBlock);
        ::getrusage(RUSAGE_THREAD, &to);
        if (measure) majorFaults += to.ru_majflt - from.ru_majflt;
        all.insert(all.end(), block.begin(), block.end());
        if (i % 2 == 0) {
          engine.collectRetired();
          if (release) engine.releasePlayedTapePages();
        }
        std::this_thread::sleep_for(std::chrono::microseconds(500));
      }
    };
    play(80);
    const int64_t target = 20 * kRate;
    const int64_t before = cachedKb(*a, target, target + 40 * kRate);
    CHECK(release ? before == 0 : before >= 40 * kRate * 8 / 1024, "release=%d: %lld KiB cached before the seek",
          release, (long long)before);
    const auto t0 = std::chrono::steady_clock::now();
    CHECK(engine.seekActiveDeck(target), "seek");
    const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    std::printf("replay, release=%d: %lld KiB cached before the seek, seek call %.2f ms\n", release, (long long)before, ms);
    measure = release;
    const size_t first = all.size();
    play(5);  // 25 s
    // Cancel a running mix by seeking: the outgoing song is solo again and must stay resident.
    auto cancelA = openTape(pathA);
    CHECK(engine.armScript(makeScript(cancelA, openTape(pathB), 35 * kRate, 20 * kRate, 8 * kRate, 1, 3)),
          "arm for the cancel");
    play(12);
    CHECK(engine.liveMix().state == LiveMix::RUNNING, "the mix to cancel is not running");
    CHECK(engine.seekActiveDeck(20 * kRate), "seek cancelling the mix");
    play(6);
    CHECK(engine.currentSourceFrame() == 26 * kRate, "after the cancelling seek: %lld",
          (long long)engine.currentSourceFrame());
    CHECK(fullyCached(*cancelA, 20 * kRate, 26 * kRate), "the seek target went after the cancel");
    cancelA.reset();
    a.reset();
    auto scriptA = openTape(pathA);
    CHECK(engine.armScript(makeScript(scriptA, openTape(pathB), 35 * kRate, 20 * kRate, 8 * kRate, 1, 3)), "arm");
    play(11);  // the cancel above left the playhead 1 s further on than the old 25 s arm point
    CHECK(engine.liveMix().state == LiveMix::RUNNING, "the mix is not running");
    play(14);
    CHECK(engine.currentSourceFrame() == 36 * kRate, "handover missed: %lld", (long long)engine.currentSourceFrame());
    // The mix still maps the song it came from, though nothing plays that again.
    const int64_t left = cachedKb(*scriptA, 0, 100 * kRate), mapped = mappedRssKb(*scriptA);
    std::printf("8 s after the handover, release=%d: outgoing song cached %lld KiB, mapped %lld KiB\n", release,
                (long long)left, (long long)mapped);
    CHECK(release ? left < 100 && mapped < 100 : left > 30000, "outgoing song: %lld KiB cached", (long long)left);
    // The same song queued again is a live reader: the walk stops and its pages stay.
    CHECK(engine.loadNextDeck(openTape(pathA), 38 * kRate, 1.f, 5), "queue the outgoing song again");
    play(1);
    if (release) CHECK(fullyCached(*scriptA, 38 * kRate, 46 * kRate), "the queued copy was not read ahead");
    if (release) {
      for (int i = 0; i < 200; ++i) {
        const int64_t bytes = engine.releasePlayedTapePages();
        CHECK(bytes <= ContinuousEngine::kIdleReleaseFrames * 8, "unbounded mixed-out step %lld", (long long)bytes);
      }
    }
    const int64_t queued = cachedKb(*scriptA, 38 * kRate, 46 * kRate);
    std::printf("queued again, release=%d: outgoing song cached %lld KiB in the queued window\n", release,
                (long long)queued);
    CHECK(queued > 2000, "the queued window was released: %lld KiB", (long long)queued);
    // Reader gone: the walk restarts and the song leaves again, faulted-in pages included.
    CHECK(engine.loadNextDeck(openTape(pathB), 0, 1.f, 6), "replace the queued song");
    play(2);
    if (release) {
      for (int i = 0; i < 200; ++i) engine.releasePlayedTapePages();
    }
    const int64_t gone = cachedKb(*scriptA, 0, 100 * kRate);
    std::printf("queued removed, release=%d: outgoing song cached %lld KiB\n", release, (long long)gone);
    if (release && gone >= 100) {
      const int64_t mappedKb = mappedRssKb(*scriptA);
      const int64_t queuedWin = cachedKb(*scriptA, 38 * kRate, 46 * kRate);
      const int64_t belowQueued = cachedKb(*scriptA, 0, 38 * kRate);
      const int64_t aboveQueued = cachedKb(*scriptA, 46 * kRate, 100 * kRate);
      std::fprintf(stderr,
                  "residency miss (reader gone): full %lld KiB (want <100), smaps Rss %lld KiB; "
                  "by span [0,38s)=%lld [38,46s)=%lld [46,100s)=%lld KiB (re-queue window was ~3004)\n",
                  (long long)gone, (long long)mappedKb, (long long)belowQueued, (long long)queuedWin,
                  (long long)aboveQueued);
      engine.collectRetired();
      std::this_thread::sleep_for(std::chrono::milliseconds(200));
      for (int i = 0; i < 200; ++i) engine.releasePlayedTapePages();
      engine.collectRetired();
      const int64_t remappedKb = mappedRssKb(*scriptA);
      // For the log only: the check below judges the first reading.
      const int64_t late = cachedKb(*scriptA, 0, 100 * kRate);
      const int64_t queuedAfter = cachedKb(*scriptA, 38 * kRate, 46 * kRate);
      std::fprintf(stderr,
                  "after collectRetired, 200 ms, release pass: full %lld KiB, [38,46s)=%lld KiB, smaps Rss %lld KiB\n",
                  (long long)late, (long long)queuedAfter, (long long)remappedKb);
    }
    CHECK(release ? gone < 100 : gone > 30000, "the outgoing song stayed after its reader left: %lld KiB",
          (long long)gone);
    // It comes back whole: previous, then on from the middle of what was released.
    engine.loadActiveDeck(openTape(pathA), 38 * kRate, 1.f, 4);
    play(3);
    CHECK(engine.currentSourceFrame() == 41 * kRate, "back to the first song: %lld", (long long)engine.currentSourceFrame());
    float peak = 0.f;
    for (int i = 0; i < 2 * kRate; ++i) peak = std::max(peak, std::abs(all[first + size_t(i)]));
    CHECK(peak > 0.1f, "the replayed part is silent");
    return all;
  };
  const auto plain = run(false), released = run(true);
  CHECK(plain.size() == released.size() && !std::memcmp(plain.data(), released.data(), plain.size() * 4),
        "a replay of released audio differs");
  CHECK(majorFaults == 0, "the render thread read from disk after the seek: %lld", (long long)majorFaults);
  ::unlink(pathA.c_str());
  ::unlink(pathB.c_str());
}

// The JNI's threading: one control thread stops and joins the renderer for a move or seek, and does
// everything else, release steps and teardown included, while the renderer and the worker run.
void testConcurrent(int rounds, unsigned seed) {
  const std::string paths[] = {writeTape(6, 40), writeTape(7, 40)};
  std::mt19937 rng(seed);
  for (int round = 0; round < rounds; ++round) {
    auto ring = std::make_unique<OutputRing>();
    std::thread render, writer;
    std::atomic<bool> playing{true};
    std::string active;
    uint64_t token = 0;
    auto start = [&] {
      ring->stop.store(false);
      render = std::thread([&] {
        while (!ring->stop.load())
          if (!ring->produce()) std::this_thread::sleep_for(std::chrono::microseconds(200));
      });
      writer = std::thread([&] {
        while (!ring->stop.load()) {
          if (playing.load()) ring->advance(ring->played.load() + kBlock);
          std::this_thread::sleep_for(std::chrono::microseconds(300));
        }
      });
    };
    auto halt = [&] { ring->stop.store(true); if (render.joinable()) { render.join(); writer.join(); } };
    auto move = [&] {
      halt();
      active = paths[rng() % 2];
      ring->requestMove(openTape(active), int64_t(rng() % 30) * kRate, true, 1.f, ++token);
      CHECK(ring->flushMove(), "move");
      start();
    };
    move();
    const uint64_t moved = token;
    uint64_t current = moved;
    for (int op = 0; op < 60; ++op) {
      switch (rng() % 8) {
        case 0: move(); current = token; break;
        case 1:
          halt();
          // Refused when the deck has moved on by itself; the caller then falls back to a move.
          ring->flushSeekActive(active, int64_t(rng() % 38) * kRate, 1.f, current);
          start();
          break;
        case 2: ring->engine.loadNextDeck(openTape(paths[rng() % 2]), int64_t(rng() % 30) * kRate, 1.f, ++token); break;
        case 3: {
          auto a = openTape(active), b = openTape(paths[rng() % 2]);
          ring->engine.armScript(makeScript(a, b, int64_t(5 + rng() % 25) * kRate, 5 * kRate, 2 * kRate, current, ++token));
          break;
        }
        case 4: ring->engine.withdrawScript(1, rng() % 2); break;
        case 5: playing.store(!playing.load()); break;
        default: break;
      }
      bool restart = rng() % 4 == 0;
      for (int i = 0; i < 5; ++i) {
        ring->engine.collectRetired();
        ring->engine.releasePlayedTapePages();
        if (round % 2) ring->engine.releaseIdleTapePages(restart);
        restart = false;
        std::this_thread::sleep_for(std::chrono::microseconds(rng() % 1000));
      }
      EngineEvent event;
      while (ring->engine.popEvent(event)) {}
    }
    halt();
  }
  for (const auto& path : paths) {
    std::string err;
    TapeSource tape;
    CHECK(tape.openMmap(path, int(kRate), err) && tape.decodedFrames() == 40 * kRate, "tape damaged");
    const auto want = pcm(&path == &paths[0] ? 6 : 7, 0, 40 * kRate);
    CHECK(!std::memcmp(tape.data(), want.data(), want.size() * 4), "tape bytes changed");
    ::unlink(path.c_str());
  }
}

// A tape still being decoded: nothing appended while its earlier pages are released may be lost.
void testGrowingTape() {
  const std::string path = dir + "/idle-release-growing-" + std::to_string(::getpid()) + ".pcm";
  constexpr int kSeconds = 60;
  TapeFileWriter writer;
  std::string err;
  ::unlink(path.c_str());
  CHECK(writer.create(path, (kSeconds + 5) * kRate, nullptr, int(kRate), err), "create");
  CHECK(writer.append(pcm(8, 0, kRate).data(), kRate), "append");
  ContinuousEngine engine;
  auto tape = openTape(path);
  engine.loadActiveDeck(tape, 0, 1.f, 1);
  std::atomic<bool> done{false};
  std::thread decode([&] {
    constexpr int64_t kChunk = 4801;  // never page aligned
    for (int64_t at = kRate; at < kSeconds * kRate; at += kChunk) {
      const int64_t n = std::min(kChunk, kSeconds * kRate - at);
      if (!writer.append(pcm(8, at, n).data(), n)) std::abort();
    }
    writer.finish(kSeconds * kRate);
    writer.close(true);
    done.store(true);
  });
  while (!done.load()) { engine.releaseIdleTapePages(false); }
  decode.join();
  releaseAll(engine);
  CHECK(cachedKb(*tape, 20 * kRate, kSeconds * kRate) < 1000, "finished tape not released");
  CHECK(tape->totalFrames() == kSeconds * kRate && tape->decodedFrames() == kSeconds * kRate, "header lost");
  const auto want = pcm(8, 0, kSeconds * kRate);
  CHECK(!std::memcmp(tape->data(), want.data(), want.size() * 4), "samples lost");
  ::unlink(path.c_str());
}
#endif
}  // namespace

// [directory] [part, or all] [rounds of the concurrent part]. The parts share nothing and can run side by side.
int main(int argc, char** argv) {
  if (argc > 1) dir = argv[1];
  const std::string part = argc > 2 ? argv[2] : "all";
  const auto wants = [&part](const char* name) { return part == "all" || part == name; };
  if (wants("pages")) testPagesLeave();
#ifndef OLD_TAPE_DROP
  if (wants("pages")) { testUnmappedEviction(); testGrowingTape(); }
  if (wants("identical")) { testBitIdentical(true); testBitIdentical(false); }
  if (wants("playing")) testReleaseWhilePlaying(30);
  if (wants("played")) testPlayedPagesLeave();
  if (wants("replay")) testReplayReleasedIntoMix();
  if (wants("concurrent")) testConcurrent(argc > 3 ? std::atoi(argv[3]) : 8, 20261223);
#endif
  std::printf("%s %s (%d failures)\n", failures ? "FAIL" : "PASS", part.c_str(), failures);
  return failures ? 1 : 0;
}
