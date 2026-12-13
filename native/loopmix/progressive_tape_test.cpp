// Arena host test: build like loop_mix_queue_main.cpp, replacing that file with this one, plus -pthread.
#include "loopmix/continuous_engine.h"
#include "loopmix/tape_file.h"

#ifdef NDEBUG
#error This standalone test requires assertions enabled
#endif
#include <cassert>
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
