// All JNI work except run() belongs to the control worker or AudioTrack writer.
#include <jni.h>
#include <chrono>
#include <cstdint>
#include <condition_variable>
#include <mutex>
#include <new>
#include <cstring>
#include <vector>
#include <sys/stat.h>
#include <fcntl.h>
#include <sys/file.h>
#include <unistd.h>
#include "loopmix/output_ring.h"
#include "loopmix/tape_file.h"

namespace {
using namespace bitchord::loopmix;
struct Stream : OutputRing {
  std::atomic<int> lateMs{0};
  // Smallest render-ahead (frames the producer had in hand but the device had not yet played) seen at
  // the start of any block since the last lead() read. This, not one slow call, is what decides an underrun.
  std::atomic<int64_t> minLeadFrames{INT64_MAX};
  std::mutex spaceMutex;
  std::condition_variable space;

  // Only a full producer waits. Never hold a lock across rendering or a device write.
  void waitForSpace() {
    std::unique_lock<std::mutex> lock(spaceMutex);
    space.wait(lock, [this] {
      return stop.load() || ready.load() + kBlock <= played.load() + kFrames;
    });
  }
  void wakeProducer() {
    // Pair with the predicate check even when the producer hasn't parked yet.
    std::lock_guard<std::mutex> lock(spaceMutex);
    space.notify_one();
  }
};
Stream& stream(jlong h) { return *reinterpret_cast<Stream*>(h); }
std::string text(JNIEnv* env, jstring value) {
  const char* raw = env->GetStringUTFChars(value, nullptr);
  if (!raw) return {};
  std::string result(raw);
  env->ReleaseStringUTFChars(value, raw);
  return result;
}
// Frames a tape must already cover before the engine starts playing from it: half a second.
constexpr int64_t kPrebufferFrames = 24000;
// The renderer runs up to a full ring ahead of the playhead: the decode watermark must already cover that.
static_assert(kPrebufferFrames >= OutputRing::kFrames, "tape prebuffer must cover the render-ahead ring");

// Opens a tape that may still be decoding. [needFrames] is how much of it must be decoded already;
// a tape shorter than that only has to be complete. Zero asks for nothing beyond a valid mapping:
// a script checks its own spans against the watermark when it is prepared.
std::shared_ptr<TapeSource> tape(JNIEnv* env, jstring path, int64_t needFrames = 0) {
  auto t = std::make_shared<TapeSource>();
  std::string err;
  if (!t->openMmap(text(env, path), 48000, err) || !t->valid()) return {};
  if (t->decodedFrames() < std::min(t->totalFrames(), needFrames)) return {};
  return t;
}
}  // namespace
#define ENGINE(name) Java_com_music_bitchord_playback_engine_NativeEngine_##name
extern "C" {
// The render ring's depth in frames: the AudioTrack buffer and the writer's retained-audio window are sized from it.
JNIEXPORT jint JNICALL ENGINE(ringFrames)(JNIEnv*, jobject) { return OutputRing::kFrames; }
JNIEXPORT jlong JNICALL ENGINE(create)(JNIEnv*, jobject) {
  try { return reinterpret_cast<jlong>(new Stream()); } catch (...) { return 0; }
}
JNIEXPORT void JNICALL ENGINE(setLimiterCeiling)(JNIEnv*, jobject, jlong h, jfloat ceilingDbtp) {
  if (h != 0) stream(h).engine.setLimiterCeilingDbtp(ceilingDbtp);
}
JNIEXPORT void JNICALL ENGINE(setTransducerHighPassHz)(JNIEnv*, jobject, jlong h, jfloat hz) {
  if (h != 0) stream(h).engine.setTransducerHighPassHz(hz);
}
JNIEXPORT void JNICALL ENGINE(setTransducerBusTrim)(JNIEnv*, jobject, jlong h, jboolean monoBass,
                                                    jfloat presenceDb, jfloat midDipDb, jfloat highShelfDb) {
  if (h != 0) stream(h).engine.setTransducerBusTrim(monoBass == JNI_TRUE, presenceDb, midDipDb, highShelfDb);
}
JNIEXPORT void JNICALL ENGINE(destroy)(JNIEnv*, jobject, jlong h) { delete &stream(h); }
JNIEXPORT jboolean JNICALL ENGINE(evict)(JNIEnv* env, jobject, jstring path) {
  auto p = text(env, path);
  int fd = open(p.c_str(), O_RDONLY);
  if (fd < 0) return false;
  bool ok = flock(fd, LOCK_EX | LOCK_NB) == 0 && unlink(p.c_str()) == 0;
  close(fd);
  return ok;
}
// ---- Progressive tape writer. One handle per tape being decoded; only its decode thread calls these.
JNIEXPORT jlong JNICALL ENGINE(tapeCreate)(JNIEnv* env, jobject, jstring path, jlong capacityFrames, jbyteArray key) {
  uint8_t digest[32] = {};
  if (key && env->GetArrayLength(key) >= 32) env->GetByteArrayRegion(key, 0, 32, reinterpret_cast<jbyte*>(digest));
  auto* writer = new (std::nothrow) TapeFileWriter();
  std::string err;
  if (!writer || !writer->create(text(env, path), capacityFrames, digest, 48000, err)) { delete writer; return 0; }
  return reinterpret_cast<jlong>(writer);
}
JNIEXPORT jboolean JNICALL ENGINE(tapeAppend)(JNIEnv* env, jobject, jlong h, jfloatArray data, jint frames) {
  auto* writer = reinterpret_cast<TapeFileWriter*>(h);
  if (!writer || frames < 0 || env->GetArrayLength(data) < frames * 2) return false;
  jfloat* samples = env->GetFloatArrayElements(data, nullptr);
  if (!samples) return false;
  const bool ok = writer->append(samples, frames);
  env->ReleaseFloatArrayElements(data, samples, JNI_ABORT);
  return ok;
}
JNIEXPORT jboolean JNICALL ENGINE(tapeFinish)(JNIEnv*, jobject, jlong h, jlong actualFrames) {
  auto* writer = reinterpret_cast<TapeFileWriter*>(h);
  return writer && writer->finish(actualFrames);
}
JNIEXPORT void JNICALL ENGINE(tapeClose)(JNIEnv*, jobject, jlong h, jboolean keep) {
  auto* writer = reinterpret_cast<TapeFileWriter*>(h);
  if (!writer) return;
  writer->close(keep);
  delete writer;
}
// Frames of a complete tape on disk, 0 when the file is missing, still being written or not a tape.
JNIEXPORT jlong JNICALL ENGINE(tapeComplete)(JNIEnv* env, jobject, jstring path) {
  const int fd = open(text(env, path).c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) return 0;
  const auto frames = completedTapeFrames(fd);
  close(fd);
  return frames > 0 ? frames : 0;
}
// A tape whose writer died (watermark short of total, no lease held): deleted, true when it was.
JNIEXPORT jboolean JNICALL ENGINE(tapeReap)(JNIEnv* env, jobject, jstring path) {
  return tapeIsStale(text(env, path), true);
}

JNIEXPORT jlong JNICALL ENGINE(move)(JNIEnv* env, jobject, jlong h, jstring path, jlong source, jboolean skip, jfloat gain, jlong token) {
  auto& s = stream(h);
  auto t = tape(env, path, source + kPrebufferFrames);
  if (!t) return -1;
  s.requestMove(t, source, skip, gain, uint64_t(token));
  if (!s.flushMove()) return -1;
  EngineEvent stale;
  while (s.engine.popEvent(stale)) {}
  s.stop.store(false);
  return s.played.load();
}
JNIEXPORT jlong JNICALL ENGINE(seekActive)(JNIEnv* env, jobject, jlong h, jstring expectedPath, jlong source, jfloat gain, jbooleanArray keptArmedOut, jlong token) {
  auto& s = stream(h);
  if (!s.flushSeekActive(text(env, expectedPath), source, gain, uint64_t(token))) return -1;
  const bool hasArmed = s.engine.hasArmedScript();
  if (keptArmedOut && env->GetArrayLength(keptArmedOut) >= 1) {
    jboolean val = hasArmed ? JNI_TRUE : JNI_FALSE;
    env->SetBooleanArrayRegion(keptArmedOut, 0, 1, &val);
  }
  EngineEvent ev;
  std::vector<EngineEvent> kept;
  while (s.engine.popEvent(ev)) {
    if (hasArmed && ev.type == EngineEvent::Type::SCRIPT_ARMED) kept.push_back(ev);
  }
  for (const auto& k : kept) s.engine.requeueEvent(k);
  s.stop.store(false);
  return s.played.load();
}
JNIEXPORT jboolean JNICALL ENGINE(next)(JNIEnv* env, jobject, jlong h, jstring path, jlong source, jfloat gain, jlong token) {
  auto t = tape(env, path, source + kPrebufferFrames);
  return t && stream(h).engine.loadNextDeck(t, source, gain, uint64_t(token));
}
JNIEXPORT jboolean JNICALL ENGINE(withdraw)(JNIEnv*, jobject, jlong h, jlong generation, jboolean clearNext) {
  return stream(h).engine.withdrawScript(generation, clearNext != JNI_FALSE);
}
JNIEXPORT jboolean JNICALL ENGINE(arm)(JNIEnv* env, jobject, jlong h, jlong renderer, jstring id,
    jlong gen, jlong base, jdouble handover, jdouble incoming, jstring a, jstring b, jfloat outGain, jfloat inGain,
    jlong outToken, jlong inToken) {
  // Ownership is unconditional, including stale-generation and invalid-tape failures.
  std::unique_ptr<Renderer> r(reinterpret_cast<Renderer*>(renderer));
  try {
    std::string error;
    auto ps = prepareContinuousScript(std::move(r), text(env,id), gen, 0, handover, incoming,
                                      tape(env,a), tape(env,b), error, outGain, inGain);
    if (!ps) return false;
    ps->anchorToActiveDeck = true;
    ps->outToken = uint64_t(outToken); ps->inToken = uint64_t(inToken);
    ps->originEngineFrame = base + ps->outStartSourceFrame + stream(h).engine.bufferedSilence();
    ps->horizonEngineFrame += ps->originEngineFrame;
    ps->endEngineFrame += ps->originEngineFrame;
    return stream(h).engine.armScript(std::move(ps));
  } catch (...) { return false; }
}
// The ladder's bottom rung: an equal-power fade from A's [start] over [length] frames into the standby deck.
JNIEXPORT jboolean JNICALL ENGINE(fallbackFade)(JNIEnv*, jobject, jlong h, jlong generation, jlong start, jlong length) {
  return stream(h).engine.armFallbackFade(generation, start, length);
}
JNIEXPORT void JNICALL ENGINE(stop)(JNIEnv*, jobject, jlong h) {
  stream(h).stop.store(true);
  stream(h).wakeProducer();
}
JNIEXPORT void JNICALL ENGINE(run)(JNIEnv*, jobject, jlong h) {
  using namespace std::chrono;
  auto& s = stream(h);
  s.probe.threadStarted();
  while (!s.stop.load()) {
    const auto start = steady_clock::now();
    const int64_t lead = s.ready.load(std::memory_order_acquire) - s.played.load(std::memory_order_acquire);
    if (lead < s.minLeadFrames.load(std::memory_order_relaxed)) s.minLeadFrames.store(lead, std::memory_order_relaxed);
    if (!s.produce()) { s.waitForSpace(); continue; }
    const auto ms = duration_cast<milliseconds>(steady_clock::now()-start).count();
    if (ms > 10) s.lateMs.store(int(ms));
  }
}
JNIEXPORT jlong JNICALL ENGINE(advance)(JNIEnv*, jobject, jlong h, jlong head) {
  auto& s = stream(h);
  const auto previousBlock = s.played.load() / OutputRing::kBlock;
  const auto position = s.advance(head);
  if (s.played.load() / OutputRing::kBlock != previousBlock) s.wakeProducer();
  return position;
}
JNIEXPORT jlong JNICALL ENGINE(incoming)(JNIEnv*, jobject, jlong h) {
  return stream(h).incomingPosition();
}
JNIEXPORT jint JNICALL ENGINE(read)(JNIEnv* env, jobject, jlong h, jlong cursor, jfloatArray dest) {
  auto& s = stream(h);
  if (cursor < s.played.load() || cursor >= s.ready.load()) return 0;
  const int n = std::min<int64_t>({OutputRing::kBlock, OutputRing::kFrames - cursor % OutputRing::kFrames,
                                   s.ready.load() - cursor});
  env->SetFloatArrayRegion(dest, 0, n*2, s.data(cursor));
  return n;
}
JNIEXPORT jint JNICALL ENGINE(collect)(JNIEnv*, jobject, jlong h) {
  auto& s = stream(h);
  s.engine.collectRetired();
  s.engine.releasePlayedTapePages();
  return s.lateMs.exchange(0);
}
// One step of releasing a paused engine's tape pages; see ContinuousEngine::releaseIdleTapePages.
JNIEXPORT jlong JNICALL ENGINE(releaseIdleTapes)(JNIEnv*, jobject, jlong h, jboolean restart) {
  return stream(h).engine.releaseIdleTapePages(restart == JNI_TRUE);
}
JNIEXPORT jboolean JNICALL ENGINE(tapeEvictUnmapped)(JNIEnv* env, jobject, jstring path) {
  return TapeSource::evictUnmappedFile(text(env, path));
}
// QA/G4 diagnostics: render-callback duration histogram (p50/p95/p99/max us, count), event-queue
// lostEvents, ERB unmasker timing (last/max/total us, calls), and (when out.length >= 14)
// solo pre-reader / script pre-render counters (soloRingHits, soloDirectFallbacks,
// preRenderFallbackBlocks, preRenderWaitEvents). All lock-free atomics read on the caller's
// (control/QA) thread; the audio callback only increments them.
JNIEXPORT void JNICALL ENGINE(callbackStats)(JNIEnv* env, jobject, jlong h, jlongArray out) {
  auto& s = stream(h);
  if (!out) return;
  const jsize len = env->GetArrayLength(out);
  if (len < 10) return;
  int64_t hist[5] = {};
  s.callbackHistogram(hist);
  using Erb = bitchord::loopmix::vc108::ErbUnmasker;
  jlong data[14] = {
      jlong(hist[0]), jlong(hist[1]), jlong(hist[2]), jlong(hist[3]), jlong(hist[4]),
      jlong(s.engine.lostEvents()),
      jlong((Erb::lastElapsedNs() + 999) / 1000),
      jlong((Erb::maxElapsedNs() + 999) / 1000),
      jlong((Erb::totalElapsedNs() + 999) / 1000),
      jlong(Erb::calls()),
      jlong(s.engine.soloRingHits()),
      jlong(s.engine.soloDirectFallbacks()),
      jlong(s.engine.preRenderFallbackBlocks()),
      jlong(s.engine.preRenderWaitEvents()),
  };
  // Legacy callers passing len < 14 (including 11..13) receive the unchanged 10-value contract.
  env->SetLongArrayRegion(out, 0, len >= 14 ? 14 : 10, data);
}
// QA flavor only: the AudioTrack writer notes frames still in flight (written minus playback head)
// for the render probe to sample at each block start. The probe side is an empty inline when the
// probe is compiled out, so this is a no-op in prod builds.
JNIEXPORT void JNICALL ENGINE(noteAudioTrackInflight)(JNIEnv*, jobject, jlong h, jlong frames) {
  if (h != 0) stream(h).probe.noteAudioTrackInflight(frames);
}
// QA flavor only: the slowest render blocks with CPU time, faults, switches and granted priority (layout in
// render_probe.h). Returns the number of values written; 0 when the probe is compiled out or [out] is short.
JNIEXPORT jint JNICALL ENGINE(renderProbe)(JNIEnv* env, jobject, jlong h, jlongArray out) {
  if (h == 0 || !out || env->GetArrayLength(out) < RenderProbe::kExport) return 0;
  int64_t values[RenderProbe::kExport] = {};
  const int n = stream(h).probe.snapshot(values);
  jlong copy[RenderProbe::kExport];
  for (int i = 0; i < n; ++i) copy[i] = values[i];
  if (n > 0) env->SetLongArrayRegion(out, 0, n, copy);
  return n;
}
// QA flavor only: CallbackGapProbe (blocks, maxGapNs, durAtMaxGapNs, maxDurNs, gapAtMaxDurNs).
JNIEXPORT jint JNICALL ENGINE(callbackGapProbe)(JNIEnv* env, jobject, jlong h, jlongArray out) {
  if (h == 0 || !out || env->GetArrayLength(out) < CallbackGapProbe::kExport) return 0;
  int64_t values[CallbackGapProbe::kExport] = {};
  stream(h).gapProbe.snapshot(values);
  jlong copy[CallbackGapProbe::kExport];
  for (int i = 0; i < CallbackGapProbe::kExport; ++i) copy[i] = values[i];
  env->SetLongArrayRegion(out, 0, CallbackGapProbe::kExport, copy);
  return CallbackGapProbe::kExport;
}
// Milliseconds of audio the producer had in hand ahead of the device at its tightest block since the
// last call, or -1 when no block was produced. Reading it resets it.
JNIEXPORT jint JNICALL ENGINE(lead)(JNIEnv*, jobject, jlong h) {
  const auto frames = stream(h).minLeadFrames.exchange(INT64_MAX);
  return frames == INT64_MAX ? -1 : int(frames * 1000 / 48000);
}
// The mix the engine holds now (state, generation, id hash, origin, end, first-in, takeover, A gone,
// B's frame at the takeover), read without stopping the render thread. See LiveMix.
JNIEXPORT void JNICALL ENGINE(live)(JNIEnv* env, jobject, jlong h, jlongArray values) {
  const LiveMix m = stream(h).engine.liveMix();
  jlong data[] = {m.state, m.generation, m.idHash, m.origin, m.end, m.firstIn, m.takeover, m.outSilent,
                  m.takeoverInSource};
  env->SetLongArrayRegion(values, 0, 9, data);
}
JNIEXPORT jstring JNICALL ENGINE(poll)(JNIEnv* env, jobject, jlong h, jlongArray values) {
  EngineEvent e;
  if (!stream(h).engine.popEvent(e)) return nullptr;
  const auto& t = e.terminal;
  const auto& m = e.timeline;
  jlong data[] = {int(e.type),e.engineFrame,e.generation,e.origin,e.horizon,e.firstAudibleChange,e.inSourceFrame,
                  t.firstStillPlayableInFrame,t.outConsumedStartFrame,t.outConsumedEndFrame,t.inConsumedStartFrame,
                  t.inConsumedEndFrame,t.handoverRenderFrame,
                  m.firstIn,m.takeover,m.outSilent,m.takeoverInSource};
  env->SetLongArrayRegion(values,0,17,data);
  std::string info = std::string(e.scriptId) + "|" + e.detail;
  // Which song is sounding now. After a queue edit that came too late it is not the one the player expects.
  if (e.type == EngineEvent::Type::HANDOVER || e.type == EngineEvent::Type::GAPLESS_BOUNDARY)
    info += std::string("|") + e.trackInId;
  return env->NewStringUTF(info.c_str());
}
}
