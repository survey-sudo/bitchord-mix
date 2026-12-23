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
      nsPer([&] { ring.probe.begin(ring.engine); ring.probe.end(ring.engine, 0); }),
      [&] { int64_t wall = 1; return nsPer([&] { ring.probe.begin(ring.engine); ring.probe.end(ring.engine, ++wall); }); }());
}
}  // namespace

int main(int argc, char** argv) {
  if (argc > 1 && !std::strcmp(argv[1], "--bench")) { bench(); return 0; }
  checks();
  std::printf("render_probe_test failures=%d\n", failures);
  return failures ? 1 : 0;
}
