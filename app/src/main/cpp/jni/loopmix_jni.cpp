// JNI bridge for the Automix loop mix renderer (native/loopmix/). Every call
// but render() is made while the mix is being set up; render() runs on the
// player's playback thread, inside its audio sink.
//
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <new>
#include <string_view>
#include <vector>

#include "loopmix/loop_mix_renderer.h"

using bitchord::loopmix::Deck;
using bitchord::loopmix::Envelope;
using bitchord::loopmix::Renderer;

namespace {

Renderer* From(jlong handle) { return reinterpret_cast<Renderer*>(handle); }

Deck* DeckOf(jlong handle, jint index) {
  if (handle == 0 || index < 0 || index > 1) return nullptr;
  return &From(handle)->deck(index);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeCreate(JNIEnv*, jclass, jint sampleRate) {
  return reinterpret_cast<jlong>(new (std::nothrow) Renderer(sampleRate));
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeDestroy(JNIEnv*, jclass, jlong handle) {
  delete From(handle);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetDeck(
    JNIEnv* env, jclass, jlong handle, jint index, jfloatArray left, jfloatArray right,
    jdouble regionStart, jlong loopStart, jlong loopEnd, jdouble releaseAt,
    jdoubleArray knotFrames, jdoubleArray knotPositions, jboolean runOn, jdouble stopAt,
     jdouble preroll, jfloat level) {
  if (env->ExceptionCheck() || handle == 0 || left == nullptr || right == nullptr ||
      knotFrames == nullptr || knotPositions == nullptr || !std::isfinite(regionStart) ||
      !std::isfinite(releaseAt) || !std::isfinite(stopAt) || !std::isfinite(preroll) ||
      !std::isfinite(level)) return;
  Deck* deck = DeckOf(handle, index);
  if (deck == nullptr) return;
  const jsize leftFrames = env->GetArrayLength(left);
  if (env->ExceptionCheck()) return;
  const jsize rightFrames = env->GetArrayLength(right);
  if (env->ExceptionCheck() || leftFrames <= 0 || leftFrames != rightFrames) return;
  std::vector<float> leftCopy;
  std::vector<float> rightCopy;
  try {
    leftCopy.resize(static_cast<size_t>(leftFrames));
    rightCopy.resize(static_cast<size_t>(rightFrames));
  } catch (const std::bad_alloc&) {
    return;
  }
  env->GetFloatArrayRegion(left, 0, leftFrames, leftCopy.data());
  if (env->ExceptionCheck()) return;
  env->GetFloatArrayRegion(right, 0, rightFrames, rightCopy.data());
  if (env->ExceptionCheck()) return;
  if (!std::all_of(leftCopy.begin(), leftCopy.end(), [](float v) { return std::isfinite(v); }) ||
      !std::all_of(rightCopy.begin(), rightCopy.end(), [](float v) { return std::isfinite(v); })) return;
  const jsize knotFrameCount = env->GetArrayLength(knotFrames);
  if (env->ExceptionCheck()) return;
  const jsize knotPositionCount = env->GetArrayLength(knotPositions);
  if (env->ExceptionCheck() || knotFrameCount != knotPositionCount) return;
  std::vector<double> knotTimes;
  std::vector<double> knotValues;
  try {
    knotTimes.resize(static_cast<size_t>(knotFrameCount));
    knotValues.resize(static_cast<size_t>(knotPositionCount));
  } catch (const std::bad_alloc&) {
    return;
  }
  env->GetDoubleArrayRegion(knotFrames, 0, knotFrameCount, knotTimes.data());
  if (env->ExceptionCheck()) return;
  env->GetDoubleArrayRegion(knotPositions, 0, knotPositionCount, knotValues.data());
  if (env->ExceptionCheck()) return;
  if (!std::all_of(knotTimes.begin(), knotTimes.end(), [](double v) { return std::isfinite(v); }) ||
      !std::all_of(knotValues.begin(), knotValues.end(), [](double v) { return std::isfinite(v); })) return;

  From(handle)->reset();
  deck->left = std::move(leftCopy);
  deck->right = std::move(rightCopy);
  deck->regionStart = regionStart;
  deck->loopStart = loopStart;
  deck->loopEnd = loopEnd;
  deck->releaseAt = releaseAt;
  deck->knotTimes = std::move(knotTimes);
  deck->knotPositions = std::move(knotValues);
  deck->runOn = runOn;
  deck->stopAt = stopAt;
  deck->preroll = preroll;
  deck->level = level;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetEnvelope(
    JNIEnv* env, jclass, jlong handle, jint index, jint kind, jdoubleArray times, jfloatArray values,
    jboolean exponential) {
  if (env->ExceptionCheck() || times == nullptr || values == nullptr) return;
  Deck* deck = DeckOf(handle, index);
  if (deck == nullptr) return;
  Envelope* envelope = kind == 0 ? &deck->gain
      : kind == 1                    ? &deck->lowDb
      : kind == 2                    ? &deck->highPassHz
      : kind == 3                    ? &deck->lowPassHz
      : kind == 4                    ? &deck->echoSend
      : kind == 5                    ? &deck->midDb
      : kind == 6                    ? &deck->highDb
      : kind == 7                    ? &deck->flangerWet
      : kind == 8                    ? &deck->reverbSend
                                     : bitchord::loopmix::v2Envelope(*deck, kind);
  if (envelope == nullptr) return;
  const jsize points = std::min(env->GetArrayLength(times), env->GetArrayLength(values));
  if (env->ExceptionCheck()) return;
  std::vector<double> curveTimes(points);
  std::vector<float> curveValues(points);
  if (points > 0) {
    env->GetDoubleArrayRegion(times, 0, points, curveTimes.data());
    if (env->ExceptionCheck()) return;
    env->GetFloatArrayRegion(values, 0, points, curveValues.data());
    if (env->ExceptionCheck()) return;
  }
  if (kind >= bitchord::loopmix::LR4_LOW_GAIN && kind <= bitchord::loopmix::FLANGER_LANE_PERIOD) {
    const float maximum = kind == bitchord::loopmix::HARMONIC_RISER_LEVEL ||
        kind == bitchord::loopmix::VOCAL_FOREGROUND ? 1.f
        : kind == bitchord::loopmix::FLANGER_LANE_WET ? bitchord::loopmix::kFlangerMaxWet
        : kind == bitchord::loopmix::FLANGER_LANE_FEEDBACK ? bitchord::loopmix::kFlangerMaxFeedback
        : kind == bitchord::loopmix::FLANGER_LANE_PERIOD
            ? static_cast<float>(bitchord::loopmix::kFlangerMaxPeriodSec) : 4.f;
    const float minimum = kind == bitchord::loopmix::FLANGER_LANE_PERIOD
        ? static_cast<float>(bitchord::loopmix::kFlangerMinPeriodSec) : 0.f;
    if (env->GetArrayLength(times) != env->GetArrayLength(values) ||
        !std::is_sorted(curveTimes.begin(), curveTimes.end()) ||
        !std::all_of(curveTimes.begin(), curveTimes.end(), [](double value) { return std::isfinite(value); }) ||
        !std::all_of(curveValues.begin(), curveValues.end(), [minimum, maximum](float value) {
          return value >= minimum && value <= maximum;
        })) return;
  }
  envelope->times.swap(curveTimes);
  envelope->values.swap(curveValues);
  envelope->exponential = exponential;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetHighQuality(JNIEnv*, jclass, jlong handle,
                                                                              jboolean high) {
  if (handle != 0) From(handle)->setHighQuality(high == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetIsolate(
    JNIEnv*, jclass, jlong handle, jint index, jboolean on) {
  if (handle != 0) From(handle)->setIsolate(index, on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetEcho(
    JNIEnv*, jclass, jlong handle, jint index, jdouble delaySeconds, jfloat feedback, jfloat wet) {
  if (handle != 0) From(handle)->setEcho(index, delaySeconds, feedback, wet);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetFlanger(
    JNIEnv*, jclass, jlong handle, jint index, jdouble lfoHz, jdouble depthSeconds, jfloat feedback, jfloat wet) {
  if (handle != 0) From(handle)->setFlanger(index, lfoHz, depthSeconds, feedback, wet);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetLoopRoll(
    JNIEnv*, jclass, jlong handle, jint index, jboolean enabled, jdouble rollStartSec, jdouble beatSec, jdouble releaseSec, jdouble totalRollBeats) {
  if (handle != 0) From(handle)->setLoopRoll(index, enabled == JNI_TRUE, rollStartSec, beatSec, releaseSec, totalRollBeats);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetReverb(
    JNIEnv*, jclass, jlong handle, jint index, jfloat roomSize, jfloat damping, jfloat wet) {
  if (handle != 0) From(handle)->setReverb(index, roomSize, damping, wet);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetSvfQ(
    JNIEnv*, jclass, jlong handle, jint index, jfloat q) {
  if (handle != 0) From(handle)->setSvfQ(index, q);
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeExitGateViolations(
    JNIEnv*, jclass, jlong handle) {
  return handle != 0 ? From(handle)->exitGateViolations() : 0;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativePrepare(JNIEnv*, jclass, jlong handle) {
  if (handle != 0) From(handle)->prepare();
}

JNIEXPORT jlong JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeFirstFrame(JNIEnv*, jclass, jlong handle) {
  return handle != 0 ? From(handle)->firstFrame() : 0;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeRender(
    JNIEnv* env, jclass, jlong handle, jlong frame, jfloatArray interleaved, jint offsetFrames, jint frames) {
  if (env->ExceptionCheck() || handle == 0 || interleaved == nullptr || offsetFrames < 0 || frames < 0) return;
  if (frames == 0) return;
  const jsize arrayLength = env->GetArrayLength(interleaved);
  if (env->ExceptionCheck() || arrayLength < 0) return;
  const jsize capacityFrames = arrayLength / 2;
  if (offsetFrames > capacityFrames || frames > capacityFrames - offsetFrames) return;
  // Critical access: no copy of the block, and render() itself never calls back into Java.
  auto* samples = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(interleaved, nullptr));
  if (samples == nullptr) return;
  if (env->ExceptionCheck()) {
    env->ReleasePrimitiveArrayCritical(interleaved, samples, JNI_ABORT);
    return;
  }
  jfloat* output = samples + static_cast<jlong>(offsetFrames) * 2;
  From(handle)->render(frame, output, frames);
  const jlong sampleCount = static_cast<jlong>(frames) * 2;
  for (jlong i = 0; i < sampleCount; ++i) {
    if (!std::isfinite(output[i])) output[i] = 0.0f;
  }
  env->ReleasePrimitiveArrayCritical(interleaved, samples, 0);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetFadeOut(JNIEnv*, jclass, jlong handle, jint index,
                                                                        jdouble trackSeconds) {
  Deck* deck = DeckOf(handle, index);
  if (deck == nullptr) return;
  deck->fadeOutAt.store(trackSeconds < 0 ? -1.0
                                         : deck->releasedPositionOf(trackSeconds, From(handle)->sampleRate()));
}

JNIEXPORT jdouble JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeHeard(JNIEnv*, jclass, jlong handle, jint index) {
  Deck* deck = DeckOf(handle, index);
  return deck != nullptr ? deck->heard.load() : 0.0;
}

// ---- AUTOMIX-V2(C) -------------------------------------------------------

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeV2Capabilities(JNIEnv*, jclass) {
  return Renderer::capabilities();
}

JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetDeckStem(
    JNIEnv* env, jclass, jlong handle, jint index, jint kind, jfloatArray left, jfloatArray right) {
  if (handle == 0 || left == nullptr || right == nullptr) return JNI_FALSE;
  const jsize frames = std::min(env->GetArrayLength(left), env->GetArrayLength(right));
  if (frames <= 0) return JNI_FALSE;
  // Worker thread: copy out, quantize into the deck (no Java callbacks held open).
  std::vector<float> l(static_cast<size_t>(frames)), r(static_cast<size_t>(frames));
  env->GetFloatArrayRegion(left, 0, frames, l.data());
  env->GetFloatArrayRegion(right, 0, frames, r.data());
  if (env->ExceptionCheck()) return JNI_FALSE;
  return From(handle)->setDeckStem(index, kind, l.data(), r.data(), static_cast<int>(frames)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeClearDeckStems(JNIEnv*, jclass, jlong handle,
                                                                            jint index) {
  if (handle != 0) From(handle)->clearDeckStems(index);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetPhaser(
    JNIEnv*, jclass, jlong handle, jint index, jdouble rateBeats, jfloat depth, jfloat feedback) {
  if (handle != 0) From(handle)->setPhaser(index, rateBeats, depth, feedback);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetGate(
    JNIEnv*, jclass, jlong handle, jint index, jdouble beatSec, jfloat division, jfloat swing) {
  if (handle != 0) From(handle)->setGate(index, beatSec, division, swing);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetRiser(
    JNIEnv*, jclass, jlong handle, jint index, jdouble beatSec, jdouble lengthBeats) {
  if (handle != 0) From(handle)->setRiser(index, beatSec, lengthBeats);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetPump(
    JNIEnv*, jclass, jlong handle, jint index, jdouble beatSec, jboolean fullBand) {
  if (handle != 0) From(handle)->setPump(index, beatSec, fullBand == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetBrake(
    JNIEnv*, jclass, jlong handle, jint index, jdouble startSec, jdouble lengthSec, jboolean spinback) {
  if (handle != 0) From(handle)->setBrake(index, startSec, lengthSec, spinback == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetLoudnessMatch(
    JNIEnv*, jclass, jlong handle, jboolean enabled, jfloat targetLufs) {
  if (handle != 0) From(handle)->setLoudnessMatch(enabled == JNI_TRUE, targetLufs);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetLoudnessDropWindow(
    JNIEnv*, jclass, jlong handle, jdouble exemptStartSec, jdouble exemptEndSec, jfloat dropBumpLu) {
  if (handle != 0) From(handle)->setLoudnessDropWindow(exemptStartSec, exemptEndSec, dropBumpLu);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetTruePeak(JNIEnv*, jclass, jlong handle,
                                                                         jboolean on) {
  if (handle != 0) From(handle)->setTruePeak(on == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeLimiterLatencyFrames(JNIEnv*, jclass, jlong handle) {
  return handle != 0 ? From(handle)->limiterLatencyFrames() : 0;
}

JNIEXPORT jdouble JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeShortTermLufs(JNIEnv*, jclass, jlong handle,
                                                                           jint which) {
  return handle != 0 ? From(handle)->shortTermLufs(which) : -120.0;
}

JNIEXPORT jfloat JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeLoudnessGuardDb(JNIEnv*, jclass, jlong handle) {
  return handle != 0 ? From(handle)->loudnessGuardDb() : 0.f;
}

// ---- M4 Part A §5 FX & 40 s capture extensions ---------------------------

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetLoopSeamMs(
    JNIEnv*, jclass, jlong handle, jint index, jdouble seamMs) {
  if (handle != 0) From(handle)->setLoopSeamMs(index, seamMs);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetLoopRollEx(
    JNIEnv* env, jclass, jlong handle, jint index, jboolean enabled, jdouble rollStartSec,
    jdouble beatSec, jdouble releaseSec, jdouble totalRollBeats, jfloat hpfStartHz,
    jfloat hpfEndHz, jfloat boostDb, jboolean stopOnDownbeat, jdoubleArray scheduleBeats) {
  if (handle == 0) return;
  std::vector<double> sched;
  if (scheduleBeats != nullptr) {
    const jsize n = env->GetArrayLength(scheduleBeats);
    if (n > 0) {
      sched.resize(static_cast<size_t>(n));
      env->GetDoubleArrayRegion(scheduleBeats, 0, n, sched.data());
      if (env->ExceptionCheck()) return;
    }
  }
  From(handle)->setLoopRollEx(
      index, enabled == JNI_TRUE, rollStartSec, beatSec, releaseSec, totalRollBeats,
      hpfStartHz, hpfEndHz, boostDb, stopOnDownbeat == JNI_TRUE,
      sched.empty() ? nullptr : sched.data(), static_cast<int>(sched.size()));
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetEchoEx(
    JNIEnv*, jclass, jlong handle, jint index, jdouble delaySeconds, jfloat feedback,
    jfloat wet, jfloat wetHpfHz, jfloat wetLpfHz, jboolean pingPong) {
  if (handle != 0) {
    From(handle)->setEchoEx(index, delaySeconds, feedback, wet, wetHpfHz, wetLpfHz, pingPong == JNI_TRUE);
  }
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetFlangerEx(
    JNIEnv*, jclass, jlong handle, jint index, jdouble lfoHz, jdouble depthSeconds,
    jfloat feedback, jfloat wet, jfloat stereoOffsetDeg) {
  if (handle != 0) From(handle)->setFlangerEx(index, lfoHz, depthSeconds, feedback, wet, stereoOffsetDeg);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetPhaserEx(
    JNIEnv*, jclass, jlong handle, jint index, jdouble rateBeats, jfloat depth,
    jfloat feedback, jint stages, jfloat stereoOffsetDeg) {
  if (handle != 0) From(handle)->setPhaserEx(index, rateBeats, depth, feedback, stages, stereoOffsetDeg);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetRiserEx(
    JNIEnv*, jclass, jlong handle, jint index, jdouble beatSec, jdouble lengthBeats,
    jfloat noiseStartHz, jfloat noiseEndHz, jfloat noiseLevelPeak, jfloat uplifterOctaves,
    jboolean includeSnareRoll, jdouble reverseReverbBeats, jdouble startSec) {
  if (handle != 0) {
    From(handle)->setRiserEx(index, beatSec, lengthBeats, noiseStartHz, noiseEndHz,
                             noiseLevelPeak, uplifterOctaves, includeSnareRoll == JNI_TRUE,
                             reverseReverbBeats, startSec);
  }
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetImpact(
    JNIEnv*, jclass, jlong handle, jint index, jdouble triggerMixSec, jfloat peakDbfs,
    jfloat lowThumpHz, jdouble noiseBurstMs) {
  if (handle != 0) From(handle)->setImpact(index, triggerMixSec, peakDbfs, lowThumpHz, noiseBurstMs);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetGateEx(
    JNIEnv*, jclass, jlong handle, jint index, jdouble beatSec, jfloat divStart,
    jfloat divEnd, jfloat swing, jdouble startSec, jdouble endSec) {
  if (handle != 0) From(handle)->setGateEx(index, beatSec, divStart, divEnd, swing, startSec, endSec);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetBrakeEx(
    JNIEnv*, jclass, jlong handle, jint index, jdouble startSec, jdouble lengthSec,
    jfloat endRate, jfloat lpfStartHz, jfloat lpfEndHz, jdouble endFadeMs) {
  if (handle != 0) From(handle)->setBrakeEx(index, startSec, lengthSec, endRate, lpfStartHz, lpfEndHz, endFadeMs);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetTapeStop(
    JNIEnv*, jclass, jlong handle, jint index, jdouble startSec, jdouble lengthSec,
    jfloat wowDepth, jfloat wowRateHz, jfloat lpfStartHz, jfloat lpfEndHz, jdouble endFadeMs) {
  if (handle != 0) {
    From(handle)->setTapeStop(index, startSec, lengthSec, wowDepth, wowRateHz, lpfStartHz, lpfEndHz, endFadeMs);
  }
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetSpinback(
    JNIEnv*, jclass, jlong handle, jint index, jdouble startSec, jdouble lengthSec,
    jdouble peakReverseSpeed, jdouble silenceGapSec) {
  if (handle != 0) From(handle)->setSpinback(index, startSec, lengthSec, peakReverseSpeed, silenceGapSec);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetSweep(
    JNIEnv*, jclass, jlong handle, jint index, jboolean isHighPass, jfloat startHz,
    jfloat endHz, jfloat qStart, jfloat qEnd, jdouble startSec, jdouble endSec,
    jboolean exponential) {
  if (handle != 0) {
    From(handle)->setSweep(index, isHighPass == JNI_TRUE, startHz, endHz,
                           qStart, qEnd, startSec, endSec, exponential == JNI_TRUE);
  }
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetTruePeakCeilingDb(
    JNIEnv*, jclass, jlong handle, jfloat ceilingDbtp) {
  if (handle != 0) From(handle)->setTruePeakCeilingDb(ceilingDbtp);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetCaptureEnabled(
    JNIEnv*, jclass, jlong handle, jboolean enabled) {
  if (handle != 0) From(handle)->setCaptureEnabled(enabled == JNI_TRUE);
}

JNIEXPORT jlong JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeCapturedFrames(
    JNIEnv*, jclass, jlong handle) {
  return handle != 0 ? static_cast<jlong>(From(handle)->capturedFrames()) : 0;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeRequestCaptureFreeze(
    JNIEnv*, jclass, jlong handle) {
  if (handle != 0) From(handle)->requestCaptureFreeze();
}

JNIEXPORT jlongArray JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeGetCaptureSnapshotInfo(
    JNIEnv* env, jclass, jlong handle) {
  if (env->ExceptionCheck()) return nullptr;
  jlongArray out = env->NewLongArray(8);
  if (out == nullptr || env->ExceptionCheck()) return nullptr;
  jlong vals[8] = {0, 0, 0, 0, -1, -1, 0, 0};
  if (handle != 0) {
    const auto info = From(handle)->getCaptureSnapshotInfo();
    vals[0] = static_cast<jlong>(info.status);
    vals[1] = static_cast<jlong>(info.snapshotId);
    vals[2] = static_cast<jlong>(info.sampleRate);
    vals[3] = static_cast<jlong>(info.channels);
    vals[4] = static_cast<jlong>(info.firstMixFrame);
    vals[5] = static_cast<jlong>(info.lastMixFrame);
    vals[6] = static_cast<jlong>(info.frameCount);
    vals[7] = static_cast<jlong>(info.totalWrittenFrames);
  }
  env->SetLongArrayRegion(out, 0, 8, vals);
  return out;
}

// Legacy read: safe-refusal unless frozen. Never copies live ring data.
JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeReadCapturedAudio(
    JNIEnv* env, jclass, jlong handle, jfloatArray outInterleaved, jint maxFrames) {
  if (env->ExceptionCheck() || handle == 0 || outInterleaved == nullptr || maxFrames <= 0) return 0;
  const jsize len = env->GetArrayLength(outInterleaved);
  if (env->ExceptionCheck() || len < 2) return 0;
  const int capped = std::min(static_cast<int>(maxFrames), static_cast<int>(len / 2));
  if (capped <= 0) return 0;
  std::vector<float> tmp;
  try {
    tmp.assign(static_cast<size_t>(capped) * 2, 0.f);
  } catch (const std::bad_alloc&) {
    return 0;
  }
  const int copied = From(handle)->readFrozenCapture(tmp.data(), capped);
  if (copied > 0) {
    env->SetFloatArrayRegion(outInterleaved, 0, copied * 2, tmp.data());
  }
  return copied;
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeReadFrozenCapture(
    JNIEnv* env, jclass, jlong handle, jfloatArray outInterleaved, jint maxFrames) {
  if (env->ExceptionCheck() || handle == 0 || outInterleaved == nullptr || maxFrames <= 0) return 0;
  const jsize len = env->GetArrayLength(outInterleaved);
  if (env->ExceptionCheck() || len < 2) return 0;
  const int capped = std::min(static_cast<int>(maxFrames), static_cast<int>(len / 2));
  if (capped <= 0) return 0;
  std::vector<float> tmp;
  try {
    tmp.assign(static_cast<size_t>(capped) * 2, 0.f);
  } catch (const std::bad_alloc&) {
    return 0;
  }
  const int copied = From(handle)->readFrozenCapture(tmp.data(), capped);
  if (copied > 0) {
    env->SetFloatArrayRegion(outInterleaved, 0, copied * 2, tmp.data());
  }
  return copied;
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetVc105Rack(
    JNIEnv* env, jclass, jlong handle, jstring profile, jdouble beatSec, jdouble swapSec,
    jdouble endSec, jdouble rootHz, jdouble outPitchSemi, jdouble inPitchSemi,
    jdouble hallWet, jdouble echoWet, jdouble washWet, jdouble unmaskSub, jdouble unmaskVoc,
    jboolean isolator4Band, jdouble outPhaseDelayMs, jdouble inPhaseDelayMs, jboolean quarter,
    jdouble graceVocalStartSec, jdouble graceVocalDurationSec,
    jdouble graceBackingStartSec, jdouble graceBackingEndSec,
    jdouble graceIncomingVocalStartSec, jdouble graceIncomingVocalDurationSec) {
  if (env->ExceptionCheck() || handle == 0) return;
  bitchord::loopmix::Vc105RackSettings config;
  if (profile != nullptr) {
    const char* profileUtf = env->GetStringUTFChars(profile, nullptr);
    if (env->ExceptionCheck() || profileUtf == nullptr) return;
    config.profile = bitchord::loopmix::vc105::parseProfile(std::string_view(profileUtf));
    env->ReleaseStringUTFChars(profile, profileUtf);
  }
  config.beatSec = (std::isfinite(beatSec) && beatSec > 0.0) ? std::clamp(beatSec, 0.1, 4.0) : 0.5;
  config.swapSec = (std::isfinite(swapSec) && swapSec >= 0.0) ? swapSec : 0.0;
  config.endSec = (std::isfinite(endSec) && endSec >= config.swapSec) ? endSec : config.swapSec;
  config.rootHz = (std::isfinite(rootHz) && rootHz > 0.0) ? std::clamp(rootHz, 20.0, 2000.0) : 220.0;
  config.pitch[0] = std::isfinite(outPitchSemi) ? std::clamp(static_cast<float>(outPitchSemi), -2.0f, 2.0f) : 0.0f;
  config.pitch[1] = std::isfinite(inPitchSemi) ? std::clamp(static_cast<float>(inPitchSemi), -2.0f, 2.0f) : 0.0f;
  config.phaseDelayMs[0] = std::isfinite(outPhaseDelayMs) ? std::clamp(static_cast<float>(outPhaseDelayMs), 0.0f, 100.0f) : 0.0f;
  config.phaseDelayMs[1] = std::isfinite(inPhaseDelayMs) ? std::clamp(static_cast<float>(inPhaseDelayMs), 0.0f, 100.0f) : 0.0f;
  config.hallLevel = std::isfinite(hallWet) ? std::clamp(static_cast<float>(hallWet), 0.0f, 1.0f) : 0.26f;
  config.echoLevel = std::isfinite(echoWet) ? std::clamp(static_cast<float>(echoWet), 0.0f, 1.0f) : 0.46f;
  config.washLevel = std::isfinite(washWet) ? std::clamp(static_cast<float>(washWet), 0.0f, 0.5f) : 0.18f;
  config.unmaskSub = std::isfinite(unmaskSub) ? std::clamp(static_cast<float>(unmaskSub), 0.0f, 1.0f) : 1.0f;
  config.unmaskVoc = std::isfinite(unmaskVoc) ? std::clamp(static_cast<float>(unmaskVoc), 0.0f, 1.0f) : 1.0f;
  config.isolator4Band = (isolator4Band == JNI_TRUE);
  config.quarter = (quarter == JNI_TRUE);
  if (std::isfinite(graceVocalStartSec) && graceVocalStartSec >= 0.0) {
    config.grace.vocalStart = std::clamp(graceVocalStartSec, 0.0, 120.0);
    config.grace.vocalDuration = std::isfinite(graceVocalDurationSec) ? std::clamp(graceVocalDurationSec, 0.2, 1.5) : 0.4;
    config.grace.backingStart = std::isfinite(graceBackingStartSec) ? std::clamp(graceBackingStartSec, 0.0, 120.0) : 0.0;
    config.grace.backingEnd = std::isfinite(graceBackingEndSec) ? std::clamp(graceBackingEndSec, config.grace.backingStart + 0.1, 120.0) : config.endSec;
    config.grace.incomingVocalStart = std::isfinite(graceIncomingVocalStartSec) ? std::clamp(graceIncomingVocalStartSec, config.grace.vocalEnd(), 120.0) : config.grace.vocalEnd();
    config.grace.incomingVocalDuration = std::isfinite(graceIncomingVocalDurationSec) ? std::clamp(graceIncomingVocalDurationSec, 0.2, 1.5) : 0.7;
  }
  From(handle)->setVc105Rack(config);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetBassSwapHz(
    JNIEnv*, jclass, jlong handle, jfloat hz) {
  if (handle != 0) From(handle)->setBassSwapHz(hz);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetFlangerFeedbackCap(
    JNIEnv*, jclass, jlong handle, jfloat cap) {
  if (handle != 0) From(handle)->setFlangerFeedbackCap(cap);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetStemGainFloor(
    JNIEnv*, jclass, jlong handle, jint index, jfloat floor) {
  if (handle != 0) From(handle)->setStemGainFloor(index, floor);
}

JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetVc108Rack(
    JNIEnv*, jclass, jlong handle, jdouble beatSec, jfloat vocalUnmaskAmount,
    jboolean truePeakLimiter, jlong vocalReleaseEndFrame, jboolean unified, jfloat deckBAutoTrimDb,
    jdouble postHandoverTrimGlideSec, jlong handoverFrame, jlong dryReleaseFrame) {
  if (handle == 0) return JNI_FALSE;
  auto* renderer = From(handle);
  auto config = renderer->vc108RackSettings();
  config.beatSec = beatSec;
  config.vocalUnmaskAmount = vocalUnmaskAmount;
  config.truePeakLimiter = truePeakLimiter == JNI_TRUE;
  config.vocalReleaseEndFrame = vocalReleaseEndFrame;
  config.unified = unified == JNI_TRUE;
  config.deckBAutoTrimDb = deckBAutoTrimDb;
  config.postHandoverTrimGlideSec = postHandoverTrimGlideSec;
  config.handoverFrame = handoverFrame;
  config.dryReleaseFrame = dryReleaseFrame;
  return renderer->setVc108Rack(config) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetVc108Deck(
    JNIEnv* env, jclass, jlong handle, jint index, jfloatArray bandGains, jint filterMode,
    jfloat filterStartHz, jfloat filterEndHz, jlong filterStartFrame, jlong filterEndFrame, jfloat filterResonance,
    jfloat echoSend, jfloat echoReturn, jfloat echoBeats, jfloat echoFeedback,
    jfloat hallSend, jfloat hallReturn, jlong hallFreezeFrame,
    jlong rampStartFrame, jlong rampEndFrame, jdouble startRate, jdouble endRate,
    jboolean sCurve, jfloat pitchSemitones, jfloat vocalMatchDb, jfloat riserLevel,
    jint riserPitchClass, jlong riserStartFrame, jlong riserEndFrame, jboolean splitTimelineLoopCarry) {
  if (env->ExceptionCheck() || handle == 0 || index < 0 || index > 1 || filterMode < 0 || filterMode > 4) return JNI_FALSE;
  auto* renderer = From(handle);
  auto config = renderer->vc108RackSettings();
  auto& deck = config.decks[index];
  deck = {};
  if (bandGains) {
    if (env->GetArrayLength(bandGains) != 4 || env->ExceptionCheck()) return JNI_FALSE;
    env->GetFloatArrayRegion(bandGains, 0, 4, deck.bandGains.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    deck.isolatorEnabled = true;
  }
  deck.filterMode = static_cast<bitchord::loopmix::vc108::FilterMode>(filterMode);
  deck.filterStartHz = filterStartHz;
  deck.filterEndHz = filterEndHz;
  deck.filterStartFrame = filterStartFrame;
  deck.filterEndFrame = filterEndFrame;
  deck.filterResonance = filterResonance;
  deck.echoSend = echoSend;
  deck.echoReturn = echoReturn;
  deck.echoBeats = echoBeats;
  deck.echoFeedback = echoFeedback;
  deck.hallSend = hallSend;
  deck.hallReturn = hallReturn;
  deck.hallFreezeFrame = hallFreezeFrame;
  deck.tempoRamp = {rampStartFrame, rampEndFrame, startRate, endRate, sCurve == JNI_TRUE};
  deck.pitchSemitones = pitchSemitones;
  deck.vocalMatchDb = vocalMatchDb;
  deck.riserLevel = riserLevel;
  deck.riserPitchClass = riserPitchClass;
  deck.riserStartFrame = riserStartFrame;
  deck.riserEndFrame = riserEndFrame;
  deck.splitTimelineLoopCarry = splitTimelineLoopCarry == JNI_TRUE;
  return renderer->setVc108Rack(config) ? JNI_TRUE : JNI_FALSE;
}

// vc110 Phase 3A: additive sound-design setters. Kept separate from the frozen
// nativeSetVc108Deck signature so existing callers keep working; each call
// patches the stored rack config and re-validates it.
JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetVc110Deck(
    JNIEnv*, jclass, jlong handle, jint index, jboolean riserImpactEnabled, jlong riserImpactFrame,
    jfloat muffleWarmth, jdouble microCrossfadeMs, jlong loopStartFrame, jlong loopEndFrame,
    jlong loopReleaseFrame, jboolean lowCutSkirt) {
  if (handle == 0 || index < 0 || index > 1) return JNI_FALSE;
  auto* renderer = From(handle);
  auto config = renderer->vc108RackSettings();
  auto& deck = config.decks[index];
  deck.riserImpactEnabled = riserImpactEnabled == JNI_TRUE;
  deck.riserImpactFrame = riserImpactFrame;
  deck.muffleWarmth = std::isfinite(muffleWarmth) ? std::clamp(muffleWarmth, 0.f, 1.f) : 1.f;
  deck.microCrossfadeMs = std::isfinite(microCrossfadeMs) ? std::clamp(microCrossfadeMs, 4.0, 500.0) : 5.0;
  deck.loopStartFrame = loopStartFrame;
  deck.loopEndFrame = loopEndFrame;
  deck.loopReleaseFrame = loopReleaseFrame;
  deck.lowCutSkirt = lowCutSkirt == JNI_TRUE;
  return renderer->setVc108Rack(config) ? JNI_TRUE : JNI_FALSE;
}

// Riser-chop scheduled repeats: additive setter alongside vc110 sound design.
// Empty arrays clear the schedule (steady whole-loop repeats, legacy playback).
JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeSetLoopSchedule(
    JNIEnv* env, jclass, jlong handle, jint index, jlongArray ends, jlongArray seams) {
  if (handle == 0 || index < 0 || index > 1) return JNI_FALSE;
  auto* renderer = From(handle);
  auto config = renderer->vc108RackSettings();
  auto& deck = config.decks[index];
  auto read = [&](jlongArray arr, std::vector<int64_t>& out) {
    out.clear();
    if (!arr) return;
    const jsize n = env->GetArrayLength(arr);
    if (n <= 0) return;
    std::vector<jlong> buf;
    buf.resize(static_cast<size_t>(n));
    env->GetLongArrayRegion(arr, 0, n, buf.data());
    for (jlong v : buf) out.push_back(int64_t(v));
  };
  read(ends, deck.loopScheduleEnds);
  read(seams, deck.loopScheduleSeams);
  return renderer->setVc108Rack(config) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jdoubleArray JNICALL
Java_com_music_bitchord_playback_loopmix_LoopMixRenderer_nativeRenderAcousticProbe(
    JNIEnv* env, jclass, jlong handle, jlong startFrame, jlong frameCount) {
  if (env->ExceptionCheck() || handle == 0) return nullptr;
  try {
    const auto windows = From(handle)->renderAcousticProbe(startFrame, frameCount);
    if (windows.empty()) return nullptr;
    std::vector<jdouble> packed;
    packed.reserve(bitchord::loopmix::AcousticProbeWindow::kStride * windows.size());
    for (const auto& window : windows) {
      const auto fields = window.pack();
      packed.insert(packed.end(), fields.begin(), fields.end());
    }
    const auto count = static_cast<jsize>(packed.size());
    auto result = env->NewDoubleArray(count);
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    env->SetDoubleArrayRegion(result, 0, count, packed.data());
    return env->ExceptionCheck() ? nullptr : result;
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

}  // extern "C"
