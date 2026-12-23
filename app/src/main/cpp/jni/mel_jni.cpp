/*
 * Ported from Orchard (https://github.com/SFG5453/Orchard).
 *
 * Copyright (C) 2026 SFG545 (original Orchard implementation)
 * Copyright (C) 2026 Kushagra Singh (BitChord adaptation)
 *
 * Orchard's original source is licensed under the GNU Affero General Public
 * License, version 3 or later. Per AGPLv3 section 13, this file is combined
 * here into BitChord -- a work licensed under the GNU General Public
 * License, version 3 or later -- and remains itself governed by the AGPLv3
 * as part of that combination.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero
 * General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

// JNI bridge to the mel front end.
//
// Kept as thin as a bridge can be: it copies the sample array in, calls
// ComputeBeatSpectrogram, and returns the model tensor and its RMS sidecar.

#include <jni.h>

#include <limits>
#include <new>
#include <vector>

#include "analyzer/mel_spectrogram.h"
#include "analyzer/resampler.h"

extern "C" {

// Converts mono float PCM to the model's rate. Separate from nativeCompute
// because the caller decodes at whatever rate the container carries and only
// then knows what conversion is needed.
JNIEXPORT jfloatArray JNICALL
Java_com_music_bitchord_playback_smart_MelSpectrogram_nativeResample(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray samples,
    jdouble input_rate,
    jdouble output_rate) {
  if (samples == nullptr) return nullptr;
  const jsize count = env->GetArrayLength(samples);
  std::vector<float> input(static_cast<size_t>(count));
  if (count > 0) {
    env->GetFloatArrayRegion(samples, 0, count, input.data());
  }

  const std::vector<float> resampled =
      bitchord::smart::Resample(input, input_rate, output_rate);

  const jsize produced = static_cast<jsize>(resampled.size());
  jfloatArray result = env->NewFloatArray(produced);
  if (result == nullptr) {
    return nullptr;
  }
  if (produced > 0) {
    env->SetFloatArrayRegion(result, 0, produced, resampled.data());
  }
  return result;
}

// Output samples from `from` on, as many as fit `out`, of what nativeResample makes of the first `count`
// samples. Returns how many there were.
JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_smart_MelSpectrogram_nativeResampleRange(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray samples,
    jint count,
    jdouble input_rate,
    jdouble output_rate,
    jint from,
    jfloatArray out) {
  if (samples == nullptr || out == nullptr || from < 0 || count <= 0 ||
      count > env->GetArrayLength(samples)) return 0;
  std::vector<float> input(static_cast<size_t>(count));
  env->GetFloatArrayRegion(samples, 0, count, input.data());
  const size_t first = static_cast<size_t>(from);
  const std::vector<float> resampled = bitchord::smart::ResampleRange(
      input.data(), input.size(), input_rate, output_rate, first,
      first + static_cast<size_t>(env->GetArrayLength(out)));
  const jsize produced = static_cast<jsize>(resampled.size());
  if (produced > 0) env->SetFloatArrayRegion(out, 0, produced, resampled.data());
  return produced;
}

// Returns { flattened [frames][mels], mid-band RMS dBFS [frames] }.
JNIEXPORT jobjectArray JNICALL
Java_com_music_bitchord_playback_smart_MelSpectrogram_nativeComputeWithBand(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray samples,
    jdouble sample_rate) {
  if (samples == nullptr) return nullptr;
  try {
    const jsize count = env->GetArrayLength(samples);
    std::vector<float> input(static_cast<size_t>(count));
    if (count > 0) env->GetFloatArrayRegion(samples, 0, count, input.data());
    if (env->ExceptionCheck()) return nullptr;
    const auto spec = bitchord::smart::ComputeBeatSpectrogram(input, sample_rate);
    if (spec.frames == 0 || spec.values.size() > std::numeric_limits<jsize>::max()) return nullptr;

    jfloatArray values = env->NewFloatArray(static_cast<jsize>(spec.values.size()));
    if (values == nullptr) return nullptr;
    jfloatArray band = env->NewFloatArray(static_cast<jsize>(spec.frames));
    if (band == nullptr) return nullptr;
    env->SetFloatArrayRegion(values, 0, static_cast<jsize>(spec.values.size()), spec.values.data());
    env->SetFloatArrayRegion(band, 0, static_cast<jsize>(spec.frames), spec.mid_band_rms_db.data());
    if (env->ExceptionCheck()) return nullptr;
    jclass float_array = env->GetObjectClass(values);
    if (float_array == nullptr) return nullptr;
    jobjectArray result = env->NewObjectArray(2, float_array, nullptr);
    if (result == nullptr) return nullptr;
    env->SetObjectArrayElement(result, 0, values);
    env->SetObjectArrayElement(result, 1, band);
    return result;
  } catch (const std::bad_alloc&) {
    return nullptr;  // Analysis is optional; absence takes the existing DSP path.
  }
}

// The mel band count is part of the model contract rather than a choice, so
// it is read from the header instead of being duplicated in Kotlin.
JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_smart_MelSpectrogram_nativeMelCount(
    JNIEnv* /* env */,
    jclass /* clazz */) {
  return static_cast<jint>(bitchord::smart::kBeatSpectrogramMels);
}

JNIEXPORT jdouble JNICALL
Java_com_music_bitchord_playback_smart_MelSpectrogram_nativeSampleRate(
    JNIEnv* /* env */,
    jclass /* clazz */) {
  return bitchord::smart::kBeatSpectrogramSampleRate;
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_smart_MelSpectrogram_nativeHop(
    JNIEnv* /* env */,
    jclass /* clazz */) {
  return static_cast<jint>(bitchord::smart::kBeatSpectrogramHop);
}

}  // extern "C"
