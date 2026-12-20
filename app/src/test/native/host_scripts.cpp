// Test only: a plain equal-power mix for the engine to play, standing in for the planner's scripts.
#include <jni.h>
#include <cmath>
#include <string>
#include "loopmix/continuous_engine.h"
using namespace bitchord::loopmix;

extern "C" JNIEXPORT jlong JNICALL Java_com_music_bitchord_playback_engine_HostScripts_fade(
    JNIEnv* env, jobject, jstring out, jstring in, jlong from, jint length) {
  auto r = std::make_unique<Renderer>(48000);
  Vc108RackSettings club;
  club.unified = true;
  club.beatSec = .5;
  if (!r->setVc108Rack(club)) return 0;
  const double sec = double(length) / 48000;
  for (int d = 0; d < 2; ++d) {
    const char* raw = env->GetStringUTFChars(d ? in : out, nullptr);
    const std::string path(raw);
    env->ReleaseStringUTFChars(d ? in : out, raw);
    TapeSource tape;
    std::string error;
    const int64_t start = d ? 0 : from;
    const int span = length + 4800;
    auto& deck = r->deck(d);
    if (!tape.openMmap(path, 48000, error) || start + span > tape.decodedFrames() ||
        !tape.slicePlanar(start, span, deck.left, deck.right)) return 0;
    deck.regionStart = double(start) / 48000;
    deck.knotTimes = {0, double(span)};
    deck.knotPositions = {0, double(span)};
    deck.runOn = true;
    deck.level = 1;
    deck.stopAt = d ? 1e9 : sec;
    for (int k = 0; k <= 16; ++k) {
      const double u = k / 16.;
      deck.gain.times.push_back(u * sec);
      deck.gain.values.push_back(float(d ? std::sin(u * M_PI / 2) : std::cos(u * M_PI / 2)));
    }
  }
  if (!r->setExternalLimiter(true)) return 0;
  r->prepare();
  return reinterpret_cast<jlong>(r.release());
}
