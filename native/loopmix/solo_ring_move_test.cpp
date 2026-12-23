// After a move or a seek the output ring refills its whole depth at once. Those blocks must come from the
// solo ring, not from the tape file on the render thread, and must sound exactly as before.
//   solo_ring_move_test [pcm-dump]   the dump holds every frame heard, for comparing two builds
#include "loopmix/output_ring.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

using namespace bitchord::loopmix;

namespace {
int failures = 0;
constexpr int kDepth = OutputRing::kFrames / OutputRing::kBlock;

std::shared_ptr<TapeSource> song(const char* id, double hz) {
  std::vector<float> pcm(48000 * 40 * 2);
  for (size_t i = 0; i < pcm.size() / 2; ++i) {
    // Loud enough to work the limiter, and never repeating, so a wrong position cannot pass.
    pcm[2 * i] = float(.8 * std::sin(i * hz * 1.309e-4) + .3 * std::sin(1e-9 * double(i) * double(i)));
    pcm[2 * i + 1] = float(.8 * std::cos(i * hz * 1.311e-4));
  }
  auto t = std::make_shared<TapeSource>();
  t->openOwned(std::move(pcm), 48000, id);
  return t;
}

// The worker keeps running while playback is parked or the control thread is between a move and the restart.
void settle() { std::this_thread::sleep_for(std::chrono::milliseconds(120)); }

struct Player {
  OutputRing ring;
  std::vector<float> heard;
  bool workerOn;
  explicit Player(bool worker) : workerOn(worker) { ring.engine.setPreRenderEnabled(worker); }

  void listen(int64_t frames) {
    const int64_t from = ring.played.load();
    for (int64_t f = from; f < from + frames; ++f) heard.insert(heard.end(), ring.data(f), ring.data(f) + 2);
    ring.advance(from + frames);
  }
  void refill(const char* what) {
    if (workerOn) settle();
    const uint64_t before = ring.engine.soloDirectFallbacks();
    int blocks = 0;
    while (ring.produce()) ++blocks;
    const uint64_t direct = ring.engine.soloDirectFallbacks() - before;
    if (!workerOn) return;
    std::printf("%-22s blocks=%d direct=%llu\n", what, blocks, (unsigned long long)direct);
    if (blocks < kDepth - 1 || direct != 0) { ++failures; std::fprintf(stderr, "FAIL %s\n", what); }
    settle();
  }
  // Leaves the head inside a block, so the kept tail and the fade start at an awkward place.
  void playOn() {
    for (int i = 0; i < 30; ++i) {
      listen(i == 29 ? 317 : 480);
      while (ring.produce()) {}
      if (workerOn) std::this_thread::sleep_for(std::chrono::milliseconds(6));
    }
  }
  void move(const std::shared_ptr<TapeSource>& t, int64_t at, bool skip, uint64_t token, const char* what) {
    ring.requestMove(t, at, skip, .9f, token);
    if (!ring.flushMove()) { ++failures; std::fprintf(stderr, "FAIL refused %s\n", what); }
    refill(what);
    playOn();
  }
  void seek(const char* id, int64_t at, uint64_t token, const char* what) {
    if (!ring.flushSeekActive(id, at, .9f, token)) { ++failures; std::fprintf(stderr, "FAIL refused %s\n", what); }
    refill(what);
    playOn();
  }
};

std::vector<float> session(bool worker) {
  auto p = std::make_unique<Player>(worker);
  const auto a = song("A", 220), b = song("B", 330);
  p->move(a, 1000, false, 1, "first move");
  p->move(b, 480123, true, 2, "skip to B");
  p->seek("B", 960007, 2, "seek forward");
  p->seek("B", 48011, 2, "seek back");
  p->seek("B", 48011 + 9000, 2, "short seek forward");
  p->seek("B", 48011 + 12000, 2, "short seek back");
  p->move(b, 5, false, 3, "same song again");
  p->move(a, 720001, true, 4, "skip back to A");
  p->listen(4800);
  return p->heard;
}
}  // namespace

int main(int argc, char** argv) {
  const auto direct = session(false), rings = session(true);
  const bool same = direct.size() == rings.size() &&
      !std::memcmp(direct.data(), rings.data(), direct.size() * sizeof(float));
  if (!same) { ++failures; std::fprintf(stderr, "FAIL sound differs from plain file reads\n"); }
  if (argc > 1) {
    std::FILE* f = std::fopen(argv[1], "wb");
    if (!f || std::fwrite(rings.data(), sizeof(float), rings.size(), f) != rings.size()) ++failures;
    if (f) std::fclose(f);
  }
  std::printf("solo_ring_move_test frames=%zu identical=%d failures=%d\n", rings.size() / 2, same, failures);
  return failures ? 1 : 0;
}
