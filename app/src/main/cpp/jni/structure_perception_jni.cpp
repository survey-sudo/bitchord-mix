#include <jni.h>

#include <limits>
#include <new>
#include <vector>

#include "analyzer/perception.h"
#include "analyzer/section_features.h"
#include "analyzer/structure_frames.h"

namespace {

// Non-critical access: analysis may run for many frames and must not block GC.
class PcmRead {
 public:
  PcmRead(JNIEnv* env, jfloatArray pcm) : env_(env), pcm_(pcm),
      size(pcm ? env->GetArrayLength(pcm) : 0),
      data(size > 0 ? env->GetFloatArrayElements(pcm, nullptr) : nullptr) {}
  ~PcmRead() { if (data) env_->ReleaseFloatArrayElements(pcm_, data, JNI_ABORT); }
  PcmRead(const PcmRead&) = delete;
  PcmRead& operator=(const PcmRead&) = delete;

 private:
  JNIEnv* env_;
  jfloatArray pcm_;
 public:
  const jsize size;
  // JNI requires the original (mutable-typed) pointer when releasing it.
  jfloat* const data;
};

template<typename T>
bool Fits(const std::vector<T>& values) { return values.size() <= std::numeric_limits<jsize>::max(); }

jfloatArray Floats(JNIEnv* env, const std::vector<float>& values) {
  if (!Fits(values)) return nullptr;
  const auto size = static_cast<jsize>(values.size());
  auto out = env->NewFloatArray(size);
  if (out && size) env->SetFloatArrayRegion(out, 0, size, values.data());
  return out;
}

jdoubleArray Doubles(JNIEnv* env, const std::vector<double>& values) {
  if (!Fits(values)) return nullptr;
  const auto size = static_cast<jsize>(values.size());
  auto out = env->NewDoubleArray(size);
  if (out && size) env->SetDoubleArrayRegion(out, 0, size, values.data());
  return out;
}

jlongArray Longs(JNIEnv* env, const std::vector<int64_t>& values) {
  if (!Fits(values)) return nullptr;
  const auto size = static_cast<jsize>(values.size());
  auto out = env->NewLongArray(size);
  if (out && size) {
    const std::vector<jlong> java(values.begin(), values.end());
    env->SetLongArrayRegion(out, 0, size, java.data());
  }
  return out;
}

std::vector<int64_t> ReadTimes(JNIEnv* env, jlongArray times) {
  const jsize size = times ? env->GetArrayLength(times) : 0;
  std::vector<jlong> java(size);
  if (size) env->GetLongArrayRegion(times, 0, size, java.data());
  return std::vector<int64_t>(java.begin(), java.end());
}

jobjectArray ObjectArray(JNIEnv* env, jsize size) {
  jclass type = env->FindClass("java/lang/Object");
  if (!type) return nullptr;
  return env->NewObjectArray(size, type, nullptr);
}

}  // namespace

extern "C" {

JNIEXPORT jobjectArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativeStructure(
    JNIEnv* env, jclass, jfloatArray pcm, jint rate, jboolean include_v2) {
  if (rate <= 0) return nullptr;
  try {
    const PcmRead input(env, pcm);
    if (!input.data) return nullptr;
    const auto frames = bitchord::smart::ComputeStructureFrames(input.data, input.size, rate, include_v2);
    auto result = ObjectArray(env, 2);
    if (!result) return nullptr;
    auto legacy = Floats(env, frames.legacy);
    if (!legacy || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 0, legacy);
    if (include_v2) {
      auto v2 = Doubles(env, frames.v2);
      if (!v2 || env->ExceptionCheck()) return nullptr;
      env->SetObjectArrayElement(result, 1, v2);
    }
    return result;
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

JNIEXPORT jobjectArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativePerception(
    JNIEnv* env, jclass, jfloatArray pcm, jint rate, jlongArray beats_ms, jlongArray downbeats_ms,
    jint meter, jboolean contiguous_grid) {
  if (rate < 8000) return nullptr;
  try {
    const PcmRead input(env, pcm);
    if (!input.data) return nullptr;
    const auto beats = ReadTimes(env, beats_ms);
    const auto downbeats = ReadTimes(env, downbeats_ms);
    if (env->ExceptionCheck()) return nullptr;
    const auto data = bitchord::smart::ComputePerception(input.data, input.size, rate, beats, downbeats,
                                                        meter, contiguous_grid);
    auto result = ObjectArray(env, 7);
    if (!result) return nullptr;
    const auto put = [&](jsize at, jobject value) {
      if (!value || env->ExceptionCheck()) return false;
      env->SetObjectArrayElement(result, at, value);
      return !env->ExceptionCheck();
    };
    if (!put(0, Longs(env, data.beats_ms)) || !put(1, Longs(env, data.downbeats_ms)) ||
        !put(2, Floats(env, data.sub_bass_db)) || !put(3, Floats(env, data.chroma)) ||
        !put(4, Floats(env, data.short_term_lufs)) || !put(5, Floats(env, {data.loud_section_p90_lufs})) ||
        !put(6, Floats(env, data.bass_chroma))) return nullptr;
    return result;
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

JNIEXPORT jfloatArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativeBandFrames(
    JNIEnv* env, jclass, jfloatArray pcm, jint rate, jint frame_size, jint hop, jdoubleArray band_edges) {
  if (!band_edges || rate < 8000) return nullptr;
  try {
    const PcmRead input(env, pcm);
    if (!input.data) return nullptr;
    const jsize count = env->GetArrayLength(band_edges);
    if (count <= 0 || count % 2) return nullptr;
    std::vector<double> edges(count);
    env->GetDoubleArrayRegion(band_edges, 0, count, edges.data());
    if (env->ExceptionCheck()) return nullptr;
    return Floats(env, bitchord::smart::ComputeFrameBandDb(input.data, input.size, rate, frame_size, hop, edges));
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

JNIEXPORT jobjectArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativeCraftFrames(
    JNIEnv* env, jclass, jfloatArray pcm, jint rate, jdoubleArray band_edges, jint groove_block) {
  if (!band_edges || rate < 8000 || groove_block <= 0) return nullptr;
  try {
    const PcmRead input(env, pcm);
    if (!input.data) return nullptr;
    const jsize count = env->GetArrayLength(band_edges);
    if (count <= 0) return nullptr;
    std::vector<double> edges(count);
    env->GetDoubleArrayRegion(band_edges, 0, count, edges.data());
    if (env->ExceptionCheck()) return nullptr;
    const auto frames = bitchord::smart::ComputeCraftBandFrames(
        input.data, input.size, rate, edges, groove_block);
    if (frames.frame_size <= 0 || frames.ms.empty()) return nullptr;
    auto result = ObjectArray(env, 5);
    if (!result) return nullptr;
    auto ms = Floats(env, frames.ms);
    if (!ms || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 0, ms);
    auto ssq = Floats(env, frames.ssq);
    if (!ssq || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 1, ssq);
    auto flux = Floats(env, frames.flux);
    if (!flux || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 2, flux);
    auto env_out = Floats(env, frames.groove_env);
    if (!env_out || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 3, env_out);
    auto percussive = Floats(env, {frames.percussive_share});
    if (!percussive || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 4, percussive);
    return result;
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

JNIEXPORT jobjectArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativeChromaSplit(
    JNIEnv* env, jclass, jfloatArray pcm, jint rate, jlongArray beats_ms) {
  if (rate < 8000) return nullptr;
  try {
    const PcmRead input(env, pcm);
    if (!input.data) return nullptr;
    const auto beats = ReadTimes(env, beats_ms);
    if (env->ExceptionCheck()) return nullptr;
    const auto chromas = bitchord::smart::ComputeBeatChromas(input.data, input.size, rate, beats);
    auto result = ObjectArray(env, 2);
    if (!result) return nullptr;
    auto full = Floats(env, chromas.full);
    auto bass = Floats(env, chromas.bass);
    if (!full || !bass || env->ExceptionCheck()) return nullptr;
    env->SetObjectArrayElement(result, 0, full);
    env->SetObjectArrayElement(result, 1, bass);
    if (env->ExceptionCheck()) return nullptr;
    return result;
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

JNIEXPORT jfloatArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativeSectionFeatures(
    JNIEnv* env, jclass, jfloatArray pcm, jint rate, jlongArray beats_ms) {
  try {
    const PcmRead input(env, pcm);
    if (!input.data) return nullptr;
    const auto times = ReadTimes(env, beats_ms);
    if (env->ExceptionCheck()) return nullptr;
    std::vector<double> beats(times.size());
    for (size_t i = 0; i < times.size(); ++i) beats[i] = static_cast<double>(times[i]) / 1000.0;
    return Floats(env, bitchord::smart::SectionFeatures(input.data, input.size, rate, beats));
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

JNIEXPORT jfloatArray JNICALL
Java_com_music_bitchord_playback_smart_NativeTrackDsp_nativeSectionFeaturesPcm16(
    JNIEnv* env, jclass, jshortArray pcm, jint sample_count, jint rate, jlongArray beats_ms) {
  if (!pcm) return nullptr;
  jshort* raw = env->GetShortArrayElements(pcm, nullptr);
  if (!raw) return nullptr;
  try {
    const jsize length = env->GetArrayLength(pcm);
    const size_t count = static_cast<size_t>(
        sample_count >= 0 && sample_count <= length ? sample_count : length);
    const auto times = ReadTimes(env, beats_ms);
    if (env->ExceptionCheck()) {
      env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);
      return nullptr;
    }
    std::vector<double> beats(times.size());
    for (size_t i = 0; i < times.size(); ++i) beats[i] = static_cast<double>(times[i]) / 1000.0;
    const auto features = bitchord::smart::SectionFeaturesInt16(
        reinterpret_cast<const int16_t*>(raw), count, rate, beats);
    env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);
    return Floats(env, features);
  } catch (const std::bad_alloc&) {
    env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);
    return nullptr;
  }
}

}  // extern "C"
