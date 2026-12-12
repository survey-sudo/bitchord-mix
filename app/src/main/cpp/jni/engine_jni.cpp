// All JNI work except run() belongs to the control worker or AudioTrack writer.
#include <jni.h>
#include <chrono>
#include <thread>
#include <fcntl.h>
#include <sys/file.h>
#include <unistd.h>
#include "loopmix/output_ring.h"

namespace {
using namespace bitchord::loopmix;
struct Stream : OutputRing {
  std::atomic<int> lateMs{0};
};
Stream& stream(jlong h) { return *reinterpret_cast<Stream*>(h); }
std::string text(JNIEnv* env, jstring value) {
  const char* raw = env->GetStringUTFChars(value, nullptr);
  if (!raw) return {};
  std::string result(raw);
  env->ReleaseStringUTFChars(value, raw);
  return result;
}
std::shared_ptr<TapeSource> tape(JNIEnv* env, jstring path) {
  auto t = std::make_shared<TapeSource>();
  std::string err;
  if (!t->openMmap(text(env, path), 48000, err) || !t->valid() || t->decodedFrames() != t->totalFrames()) return {};
  return t;
}
}  // namespace
#define ENGINE(name) Java_com_music_bitchord_playback_engine_NativeEngine_##name
extern "C" {
JNIEXPORT jlong JNICALL ENGINE(create)(JNIEnv*, jobject) {
  try { return reinterpret_cast<jlong>(new Stream()); } catch (...) { return 0; }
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
JNIEXPORT jlong JNICALL ENGINE(move)(JNIEnv* env, jobject, jlong h, jstring path, jlong source, jboolean skip, jfloat gain) {
  auto& s = stream(h);
  auto t = tape(env, path);
  if (!t) return -1;
  s.requestMove(t, source, skip, gain);
  if (!s.flushMove()) return -1;
  EngineEvent stale;
  while (s.engine.popEvent(stale)) {}
  s.stop.store(false);
  return s.played.load();
}
JNIEXPORT jboolean JNICALL ENGINE(next)(JNIEnv* env, jobject, jlong h, jstring path, jlong source, jfloat gain) {
  auto t = tape(env, path);
  return t && stream(h).engine.loadNextDeck(t, source, gain);
}
JNIEXPORT jboolean JNICALL ENGINE(withdraw)(JNIEnv*, jobject, jlong h, jlong generation) {
  return stream(h).engine.withdrawScript(generation);
}
JNIEXPORT jboolean JNICALL ENGINE(arm)(JNIEnv* env, jobject, jlong h, jlong renderer, jstring id,
    jlong gen, jlong base, jdouble handover, jdouble incoming, jstring a, jstring b, jfloat outGain, jfloat inGain) {
  // Ownership is unconditional, including stale-generation and invalid-tape failures.
  std::unique_ptr<Renderer> r(reinterpret_cast<Renderer*>(renderer));
  try {
    std::string error;
    auto ps = prepareContinuousScript(std::move(r), text(env,id), gen, 0, handover, incoming,
                                      tape(env,a), tape(env,b), error, outGain, inGain);
    if (!ps) return false;
    ps->originEngineFrame = base + ps->outStartSourceFrame;
    ps->horizonEngineFrame += ps->originEngineFrame;
    ps->endEngineFrame += ps->originEngineFrame;
    return stream(h).engine.armScript(std::move(ps));
  } catch (...) { return false; }
}
JNIEXPORT void JNICALL ENGINE(stop)(JNIEnv*, jobject, jlong h) { stream(h).stop.store(true); }
JNIEXPORT void JNICALL ENGINE(run)(JNIEnv*, jobject, jlong h) {
  using namespace std::chrono;
  auto& s = stream(h);
  while (!s.stop.load()) {
    const auto start = steady_clock::now();
    if (!s.produce()) { std::this_thread::sleep_for(milliseconds(2)); continue; }
    const auto ms = duration_cast<milliseconds>(steady_clock::now()-start).count();
    if (ms > 10) s.lateMs.store(int(ms));
  }
}
JNIEXPORT jlong JNICALL ENGINE(advance)(JNIEnv*, jobject, jlong h, jlong head) {
  return stream(h).advance(head);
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
  return s.lateMs.exchange(0);
}
JNIEXPORT jstring JNICALL ENGINE(poll)(JNIEnv* env, jobject, jlong h, jlongArray values) {
  EngineEvent e;
  if (!stream(h).engine.popEvent(e)) return nullptr;
  const auto& t = e.terminal;
  jlong data[] = {int(e.type),e.engineFrame,e.generation,e.origin,e.horizon,e.firstAudibleChange,e.inSourceFrame,
                  t.firstStillPlayableInFrame,t.outConsumedStartFrame,t.outConsumedEndFrame,t.inConsumedStartFrame,
                  t.inConsumedEndFrame,t.handoverRenderFrame};
  env->SetLongArrayRegion(values,0,13,data);
  return env->NewStringUTF((std::string(e.scriptId)+"|"+e.detail).c_str());
}
}
