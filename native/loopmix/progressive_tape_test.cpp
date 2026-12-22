// Arena host test: build like loop_mix_queue_main.cpp, replacing that file with this one, plus -pthread.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE  // posix_fadvise under -std=c++20 (strict ANSI) on glibc
#endif
#include "loopmix/continuous_engine.h"
#include "loopmix/tape_file.h"

#ifdef NDEBUG
#error This standalone test requires assertions enabled
#endif
#include <sys/mman.h>
#include <unistd.h>
#include <fcntl.h>

#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdlib>
#include <thread>

using namespace bitchord::loopmix;

int main() {
  char temp[] = "/tmp/bitchord-tape-XXXXXX";
  if (!::mkdtemp(temp)) return 1;
  const std::string path = std::string(temp) + "/test.pcm";
  std::string err;
  TapeFileWriter writer;
  constexpr int kCapacity = 96000, kFrames = 48000;
  assert(writer.create(path, kCapacity, nullptr, 48000, err));
  auto reader = std::make_shared<TapeSource>();
  assert(reader->openMmap(path, 48000, err));
  assert(reader->decodedFrames() == 0 && reader->totalFrames() == kCapacity);
  // A read several pages past the current EOF must never dereference the mapping.
  float l = 1, r = 1;
  bool starved = false;
  assert(!reader->readFrame(kFrames, l, r, starved) && starved && l == 0 && r == 0);
  assert(!tapeIsStale(path, true));

  std::vector<float> pcm(kFrames * 2);
  for (int i = 0; i < kFrames; ++i) {
    pcm[2 * i] = (i + 1) / 65536.f;
    pcm[2 * i + 1] = -pcm[2 * i];
  }
  assert(writer.append(pcm.data(), 24000));
  assert(reader->decodedFrames() == 24000);
  {
    ContinuousEngine engine;
    engine.loadActiveDeck(reader, 23999);
    float out[8], pre[8];
    assert(engine.renderBlock(out, 4, pre));
    assert(pre[0] == pcm[47998] && pre[2] == 0);
    assert(engine.currentSourceFrame() == 24000 && engine.bufferedSilence() == 3);
    assert(writer.append(pcm.data() + 48000, 125));
    assert(engine.renderBlock(out, 4, pre));
    assert(pre[0] == pcm[48000] && pre[1] == pcm[48001]);
    assert(engine.currentSourceFrame() == 24004 && engine.bufferedSilence() == 3);
  }
  assert(!writer.append(pcm.data(), kCapacity));
  assert(!writer.finish(kFrames));
  std::thread producer([&] {
    for (int i = 24125; i < kFrames; i += 125) assert(writer.append(pcm.data() + i * 2, 125));
    assert(writer.finish(kFrames));
    assert(!writer.append(pcm.data(), 1));
    writer.close(true);
  });
  // Reopen during publication, and compare every newly advertised frame on the original mapping.
  int checked = 0;
  do {
    TapeSource second;
    assert(second.openMmap(path, 48000, err));
    const auto count = reader->decodedFrames();
    assert(count >= checked && count <= kFrames);
    for (; checked < count; ++checked) {
      starved = false;
      assert(reader->readFrame(checked, l, r, starved) && !starved);
      assert(l == pcm[2 * checked] && r == pcm[2 * checked + 1]);
    }
  } while (checked < kFrames);
  producer.join();
  assert(reader->totalFrames() == kFrames);
  starved = false;
  assert(!reader->readFrame(kFrames, l, r, starved) && !starved);
  {
    // Gapless starts at the supplied trim frame, including when EOF falls inside a block.
    ContinuousEngine engine;
    engine.loadActiveDeck(reader, kFrames - 2);
    assert(engine.loadNextDeck(reader, 777));
    float out[8], pre[8];
    int64_t position[4];
    assert(engine.renderBlock(out, 4, pre, position));
    assert(position[1] == kFrames - 1 && position[2] == 777 && position[3] == 778);
    assert(pre[4] == pcm[1554] && pre[5] == pcm[1555]);
    EngineEvent event;
    assert(engine.popEvent(event) && event.type == EngineEvent::Type::GAPLESS_BOUNDARY);
    assert(event.inSourceFrame == 777 && event.engineFrame == 2);
  }
  reader.reset();
  assert(!tapeIsStale(path, true));
  assert(::unlink(path.c_str()) == 0);
  {
    // TapeSource::prefetch: byte-exact window (header offset is 4096 BYTES,
    // not 1024 floats), page-aligned madvise, and backward-jump recovery.
    // Observable via mincore residency; WILLNEED readahead is async, so poll.
    constexpr int64_t kPrefetchFrames = 480000;  // 10 s
    TapeFileWriter prefetchWriter;
    assert(prefetchWriter.create(path, kPrefetchFrames, nullptr, 48000, err));
    std::vector<float> bigPcm(static_cast<size_t>(kPrefetchFrames) * 2);
    for (int64_t i = 0; i < kPrefetchFrames; ++i) {
      bigPcm[2 * i] = float(i & 0xFFFF) / 65536.f;
      bigPcm[2 * i + 1] = -bigPcm[2 * i];
    }
    assert(prefetchWriter.append(bigPcm.data(), int(kPrefetchFrames)));
    assert(prefetchWriter.finish(kPrefetchFrames));
    prefetchWriter.close(true);
#if defined(__linux__)
    // Evict the writer's own dirty pages from the page cache so mincore
    // starts cold. MADV_DONTNEED on a shared file mapping does NOT drop
    // page-cache residency (it only zaps PTEs); fadvise on a synced fd does.
    {
      const int evictFd = ::open(path.c_str(), O_RDWR);
      assert(evictFd >= 0);
      assert(::fsync(evictFd) == 0);
      assert(::posix_fadvise(evictFd, 0, 0, POSIX_FADV_DONTNEED) == 0);
      ::close(evictFd);
    }
#endif
    TapeSource tape;
    assert(tape.openMmap(path, 48000, err));
    assert(tape.totalFrames() == kPrefetchFrames && tape.decodedFrames() == kPrefetchFrames);
    const long pageSizeLong = ::sysconf(_SC_PAGESIZE);
    assert(pageSizeLong > 0);
    const size_t pageSize = static_cast<size_t>(pageSizeLong);
    const auto* dataPtr = reinterpret_cast<const uint8_t*>(tape.data());
    const uintptr_t pageBase = reinterpret_cast<uintptr_t>(dataPtr) & ~(uintptr_t(pageSize) - 1);
    const size_t rangeLen = size_t(dataPtr - reinterpret_cast<const uint8_t*>(pageBase)) +
                            size_t(kPrefetchFrames) * 8;
    const size_t pageCount = rangeLen / pageSize + 2;
    std::vector<unsigned char> resident(pageCount);
    auto pageOfFrame = [&](int64_t frame) {
      return size_t((reinterpret_cast<uintptr_t>(dataPtr + size_t(frame) * 8) - pageBase) / pageSize);
    };
    auto refreshResident = [&] {
      assert(::mincore(reinterpret_cast<void*>(pageBase), rangeLen, resident.data()) == 0);
    };
    auto waitResident = [&](int64_t frame, bool want, int timeoutMs = 5000) {
      for (int waited = 0; waited < timeoutMs; waited += 25) {
        refreshResident();
        if (resident[pageOfFrame(frame)] != 0) return want;
        std::this_thread::sleep_for(std::chrono::milliseconds(25));
      }
      refreshResident();
      return (resident[pageOfFrame(frame)] != 0) == want;
    };
    // Probes sit beyond openMmap's 8 s readahead window (384000 frames) on
    // page-edge frames (512 frames = one 4096-byte page at 48 kHz stereo),
    // so they start non-resident: the fd eviction dropped the writer's
    // pages and nothing has read these yet.
    constexpr int64_t kProbeA = 478208;  // 512 * 934, byte-exactness probe
    constexpr int64_t kProbeB = 450560;  // 512 * 880, backward-jump probe
    constexpr int64_t kProbeC = 479232;  // 512 * 936, post-safety probe
    refreshResident();
    assert(resident[pageOfFrame(kProbeA)] == 0);
    assert(resident[pageOfFrame(kProbeB)] == 0);
    assert(resident[pageOfFrame(kProbeC)] == 0);
    // One-page window starting exactly on a data page boundary
    // (4096-byte header + kProbeA frames * 8 bytes lands on a page edge):
    // only that page may be queued. A floats-not-bytes header offset would
    // start 3072 bytes early, in the previous page.
    tape.prefetch(kProbeA, 512);
    assert(waitResident(kProbeA, true));
    refreshResident();
    assert(resident[pageOfFrame(kProbeA) - 1] == 0);
    // Backward jump must re-fire (the pre-fix "from < watermark" test
    // disabled prefetch forever after the first backward seek/loop wrap).
    // kProbeB was never resident, so only a real madvise can page it in.
    tape.prefetch(kProbeB, 512);
    assert(waitResident(kProbeB, true));
    // Safety: out-of-range / negative / owned / closed calls never crash,
    // and a normal window still works afterwards.
    tape.prefetch(-5, 512);
    tape.prefetch(int64_t(1) << 40, 512);
    {
      TapeSource owned;
      owned.openOwned({0.f, 0.f, 1.f, 1.f}, 48000, "prefetch-owned");
      owned.prefetch(0, 48000);
      TapeSource closed;
      closed.prefetch(0, 48000);
    }
    tape.prefetch(kProbeC, 512);
    assert(waitResident(kProbeC, true));
    // Data is untouched by all of the above.
    for (int64_t frame : {int64_t(0), int64_t(1024), int64_t(98304), kPrefetchFrames - 1}) {
      starved = false;
      assert(tape.readFrame(frame, l, r, starved) && !starved);
      assert(l == bigPcm[2 * size_t(frame)] && r == bigPcm[2 * size_t(frame) + 1]);
    }
  }
  assert(::unlink(path.c_str()) == 0);
  // A dead writer's partial tape is still protected while a reader holds a lease.
  assert(writer.create(path, kCapacity, nullptr, 48000, err));
  assert(writer.append(pcm.data(), 1));
  {
    TapeSource live;
    assert(live.openMmap(path, 48000, err));
    writer.close(true);
    assert(!tapeIsStale(path, true));
  }
  assert(tapeIsStale(path, true));
  const int broken = ::open(path.c_str(), O_CREAT | O_EXCL | O_RDWR, 0600);
  assert(broken >= 0 && ::flock(broken, LOCK_SH) == 0);
  assert(!tapeIsStale(path, true));
  ::close(broken);
  assert(tapeIsStale(path, true));
  assert(::rmdir(temp) == 0);
}
