// QA render probe: what it reports must agree with the gate's histogram, and cost next to nothing.
//   render_probe_test           checks
//   render_probe_test --bench   cost of the extra readings
// Build with -DBITCHORD_RENDER_PROBE=1. Linux only.
#include "loopmix/output_ring.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

using namespace bitchord::loopmix;
using P = RenderProbe;
using Clock = std::chrono::steady_clock;

namespace {
int failures = 0;
void check(bool ok, const char* what) { if (!ok) { ++failures; std::fprintf(stderr, "FAIL %s\n", what); } }

std::shared_ptr<TapeSource> tone() {
  std::vector<float> pcm(48000 * 60 * 2);
  for (size_t i = 0; i < pcm.size(); ++i) pcm[i] = .7f * float(std::sin(double(i / 2) * .031));
  auto t = std::make_shared<TapeSource>();
  t->openOwned(std::move(pcm), 48000, "tone");
  return t;
}

void checks() {
  OutputRing ring;
  int64_t v[P::kExport] = {};
  check(ring.probe.snapshot(v) == P::kHeader && v[3] == P::kUnknown, "empty before the first block");
  ring.probe.threadStarted();
  ring.requestMove(tone(), 0, false);
  check(ring.flushMove(), "move");
  std::atomic<bool> done{false};
  std::thread reader([&] {
    int64_t r[P::kExport];
    while (!done.load()) {
      ring.probe.snapshot(r);
      for (int e = 0; e < r[5]; ++e) {
        const int64_t* row = r + P::kHeader + e * P::kFields;
        // A torn row would pair a block index with another block's frame.
        if (row[P::kEngineFrame] != row[P::kBlockIndex] * OutputRing::kBlock) check(false, "torn row");
      }
    }
  });
  for (int i = 0; i < 4000; ++i) { check(ring.produce(), "produce"); ring.advance(ring.ready.load()); }
  done = true;
  reader.join();
  const int n = ring.probe.snapshot(v);
  int64_t hist[5]; ring.callbackHistogram(hist);
  check(n == P::kExport && v[5] == P::kTop, "top-N full");
  check(v[0] == 4000 && hist[4] == 4000, "every block counted once, histogram unchanged");
  int64_t top = 0;
  for (int e = 0; e < P::kTop; ++e) {
    const int64_t* row = v + P::kHeader + e * P::kFields;
    top = std::max(top, row[P::kWallNs]);
    check(row[P::kCpuNs] >= 0 && row[P::kBootNs] > 0, "readings present");
  }
  check((top + 999) / 1000 == hist[3], "the slowest entry is the histogram's maximum");
  check(v[3] == getpriority(PRIO_PROCESS, 0), "granted nice");
  // Gap vs duration, fed synthetic timestamps: late entry with fast execution, then on-time entry
  // with slow execution. Each maximum must name the other quantity of its own block.
  CallbackGapProbe gap;
  int64_t g[CallbackGapProbe::kExport] = {};
  gap.onBlock(0, 1'000'000);          // 1 ms execution, no previous block
  gap.onBlock(20'000'000, 21'000'000);  // 19 ms late entry, 1 ms execution
  gap.snapshot(g);
  check(g[0] == 2 && g[1] == 19'000'000 && g[2] == 1'000'000, "late entry: gap maximum carries its fast duration");
  check(g[3] == 1'000'000 && g[4] == 0, "late entry: duration maximum untouched");
  gap.onBlock(21'000'000, 31'000'000);  // on time, 10 ms execution
  gap.snapshot(g);
  check(g[3] == 10'000'000 && g[4] == 0, "on-time slow block: duration maximum carries its zero gap");
  check(g[1] == 19'000'000 && g[2] == 1'000'000 && g[0] == 3, "on-time slow block: gap maximum stands");
  // The produce() loop above fed the ring's own probe once per successful block.
  int64_t rg[CallbackGapProbe::kExport] = {};
  ring.gapProbe.snapshot(rg);
  check(rg[0] == 4000 && rg[3] > 0, "ring gap probe saw every produced block");
}

void windowChecks() {
  // No reader thread here: a snapshot resets the window minima, so the window is this phase alone.
  // The writer notes a falling AudioTrack in-flight count before each block; nothing advances the
  // playhead, so ring queued at block i's start is i blocks and must pair with that block's note.
  OutputRing ring;
  ring.probe.threadStarted();
  ring.requestMove(tone(), 0, false);
  check(ring.flushMove(), "window move");
  for (int i = 0; i < 20; ++i) {
    ring.probe.noteAudioTrackInflight(7000 - i * 100);
    check(ring.produce(), "window produce");
  }
  int64_t w[P::kExport] = {};
  const int n = ring.probe.snapshot(w);
  check(w[6] == 0, "window min queued is the first block's zero");
  check(w[7] == 7000 - 19 * 100, "window min in flight is the last note");
  check(w[0] == 20, "block count stays cumulative across windows");
  for (int e = 0; e < w[5]; ++e) {
    const int64_t* row = w + P::kHeader + e * P::kFields;
    check(row[P::kRingQueuedFrames] == row[P::kBlockIndex] * OutputRing::kBlock, "queued pairs with its block");
    check(row[P::kAudioTrackInflightFrames] == 7000 - row[P::kBlockIndex] * 100, "in flight pairs with its block");
  }
  int64_t again[P::kExport] = {};
  ring.probe.snapshot(again);
  check(again[6] == -1 && again[7] == -1, "snapshot resets both window minima");
  (void)n;
}

template <class F> double nsPer(F f, int n = 200000) {
  const auto t = Clock::now();
  for (int i = 0; i < n; ++i) f();
  return std::chrono::duration<double, std::nano>(Clock::now() - t).count() / n;
}

void bench() {
  rusage u; timespec t; volatile int sink = 0;
  std::printf("steady_clock %.0f ns, thread cputime %.0f ns, getrusage(THREAD) %.0f ns, sched_getcpu %.0f ns, boottime %.0f ns, getpriority %.0f ns\n",
      nsPer([&] { sink = int(Clock::now().time_since_epoch().count()); }),
      nsPer([&] { clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t); }), nsPer([&] { getrusage(RUSAGE_THREAD, &u); }),
      nsPer([&] { sink = sched_getcpu(); }), nsPer([&] { clock_gettime(CLOCK_BOOTTIME, &t); }),
      nsPer([&] { sink = getpriority(PRIO_PROCESS, 0); }));
  OutputRing ring;
  std::printf("ordinary block (begin + end) %.0f ns; top-N block %.0f ns\n",
      nsPer([&] { ring.probe.begin(ring.engine, 0); ring.probe.end(ring.engine, 0); }),
      [&] { int64_t wall = 1; return nsPer([&] { ring.probe.begin(ring.engine, 0); ring.probe.end(ring.engine, ++wall); }); }());
}
}  // namespace

int main(int argc, char** argv) {
  if (argc > 1 && !std::strcmp(argv[1], "--bench")) { bench(); return 0; }
  checks();
  windowChecks();
  std::printf("render_probe_test failures=%d\n", failures);
  return failures ? 1 : 0;
}
