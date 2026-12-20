/* SPDX-License-Identifier: GPL-3.0-or-later */
#define _FILE_OFFSET_BITS 64
#include <jni.h>
#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <limits>
#include <new>
#include <numeric>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/error.h>
#include <libavutil/mathematics.h>
#include <libavutil/mem.h>
}

namespace {

constexpr int kFileBuffer = 64 * 1024;
constexpr int kJavaBuffer = 256 * 1024;
// Bound native PCM storage even when timestamps/duration are untrusted.
constexpr size_t kMaxFloats = 24 * 1024 * 1024;
// Compact whole-track int16 storage bound (24 MiB): a 480 s 22,050 Hz stream
// needs 10.58 M samples = 20.19 MiB, plus priming padding.
constexpr size_t kMaxShorts = 12 * 1024 * 1024;
constexpr double kPrerollSeconds = 0.5;
constexpr double kMaxTimestampSeconds = 24.0 * 60 * 60;

class Input {
 public:
  Input(JNIEnv* env, jobject source, jint fd, jlong size, jobject abort)
      : env_(env), source_(source), length_(size), abort_(abort) {
    if (fd >= 0) fd_ = fcntl(fd, F_DUPFD_CLOEXEC, 0);
  }

  ~Input() {
    if (io) {
      // Probing may replace the buffer originally passed to avio_alloc_context.
      av_freep(&io->buffer);
      avio_context_free(&io);
    }
    if (fd_ >= 0) close(fd_);
  }

  bool Open() {
    jclass supplier = env_->FindClass("java/util/function/BooleanSupplier");
    if (!supplier) return false;
    should_abort_ = env_->GetMethodID(supplier, "getAsBoolean", "()Z");
    if (!should_abort_) return false;
    if (fd_ < 0) {
      if (!source_) return false;
      jclass cls = env_->FindClass("android/media/MediaDataSource");
      if (!cls) return false;
      read_at_ = env_->GetMethodID(cls, "readAt", "(J[BII)I");
      if (!read_at_) return false;
      bytes_ = env_->NewByteArray(kJavaBuffer);
      if (!bytes_) return false;
    }
    const int buffer_size = fd_ >= 0 ? kFileBuffer : kJavaBuffer;
    auto* buffer = static_cast<uint8_t*>(av_malloc(buffer_size));
    if (!buffer) return false;
    io = avio_alloc_context(buffer, buffer_size, 0, this, Read, nullptr, Seek);
    if (!io) av_free(buffer);
    return io != nullptr;
  }

  static int Interrupt(void* opaque) {
    auto& self = *static_cast<Input*>(opaque);
    // find_stream_info invokes this on every probe packet. Keep cancellation
    // responsive during probing without making every packet call into Java.
    return self.aborted_ || (Clock::now() >= self.next_abort_check_ && self.Aborted());
  }
  // Only the supplied input may be opened, even for containers with references.
  static int DenyOpen(AVFormatContext*, AVIOContext**, const char*, int, AVDictionary**) {
    return AVERROR(EACCES);
  }

  bool Aborted() {
    if (!aborted_) {
      next_abort_check_ = Clock::now() + std::chrono::milliseconds(8);
      aborted_ = env_->ExceptionCheck() || env_->CallBooleanMethod(abort_, should_abort_) ||
                 env_->ExceptionCheck();
    }
    return aborted_;
  }

  AVIOContext* io = nullptr;
  bool failed = false;

 private:
  using Clock = std::chrono::steady_clock;

  static int Read(void* opaque, uint8_t* buffer, int requested) {
    auto& self = *static_cast<Input*>(opaque);
    if (self.aborted_ || (self.fd_ < 0 && self.env_->ExceptionCheck())) return AVERROR_EXIT;
    if (self.length_ >= 0) {
      if (self.position_ >= self.length_) return AVERROR_EOF;
      requested = static_cast<int>(std::min<int64_t>(requested, self.length_ - self.position_));
    }
    if (self.position_ > std::numeric_limits<int64_t>::max() - requested) {
      self.failed = true;
      return AVERROR(EOVERFLOW);
    }
    int count;
    if (self.fd_ >= 0) {
      do {
        count = static_cast<int>(pread(self.fd_, buffer, requested, self.position_));
      } while (count < 0 && errno == EINTR);
      if (count < 0) {
        self.failed = true;
        return AVERROR(errno);
      }
    } else {
      requested = std::min(requested, kJavaBuffer);
      count = self.env_->CallIntMethod(self.source_, self.read_at_, self.position_, self.bytes_, 0,
                                       requested);
      if (self.env_->ExceptionCheck() || count > requested || count < -1 || count == 0) {
        self.failed = true;
        return AVERROR(EIO);
      }
      if (count > 0) {
        self.env_->GetByteArrayRegion(self.bytes_, 0, count, reinterpret_cast<jbyte*>(buffer));
        if (self.env_->ExceptionCheck()) {
          self.failed = true;
          return AVERROR(EIO);
        }
      }
    }
    if (count <= 0) {
      if (self.length_ < 0) return AVERROR_EOF;
      self.failed = true;  // EOF before the source's advertised length.
      return AVERROR(EIO);
    }
    self.position_ += count;
    return count;
  }

  static int64_t Seek(void* opaque, int64_t offset, int whence) {
    auto& self = *static_cast<Input*>(opaque);
    whence &= ~AVSEEK_FORCE;
    if (whence == AVSEEK_SIZE) return self.length_ >= 0 ? self.length_ : AVERROR(ENOSYS);
    int64_t base;
    switch (whence) {
      case SEEK_SET: base = 0; break;
      case SEEK_CUR: base = self.position_; break;
      case SEEK_END:
        if (self.length_ < 0) return AVERROR(ENOSYS);
        base = self.length_;
        break;
      default: return AVERROR(EINVAL);
    }
    int64_t target;
    if (__builtin_add_overflow(base, offset, &target) || target < 0) return AVERROR(EINVAL);
    return self.position_ = target;
  }

  JNIEnv* env_;
  jobject source_;
  int64_t length_;
  jobject abort_;
  int fd_ = -1;
  jbyteArray bytes_ = nullptr;
  jmethodID read_at_ = nullptr;
  jmethodID should_abort_ = nullptr;
  int64_t position_ = 0;
  bool aborted_ = false;
  Clock::time_point next_abort_check_{};
};

struct Decoder {
  AVFormatContext* format = nullptr;
  AVCodecContext* codec = nullptr;
  AVPacket* packet = av_packet_alloc();
  AVFrame* frame = av_frame_alloc();

  ~Decoder() {
    av_frame_free(&frame);
    av_packet_free(&packet);
    avcodec_free_context(&codec);
    avformat_close_input(&format);
  }
};

template <typename T>
float ToFloat(T sample) { return static_cast<float>(sample); }
template <>
float ToFloat(uint8_t sample) { return (static_cast<int>(sample) - 128) * (1.0f / 128); }
template <>
float ToFloat(int16_t sample) { return sample * (1.0f / 32768); }
template <>
float ToFloat(int32_t sample) { return sample * (1.0f / 2147483648.0f); }
template <>
float ToFloat(int64_t sample) { return sample * (1.0f / 9223372036854775808.0f); }

// Preserve the legacy arithmetic downmix and stereo policy (first two channels,
// or duplicate mono). Special-case common layouts so their loops vectorize.
template <typename T>
void Convert(const AVFrame& frame, bool planar, int first, int count, float* mono_or_left,
             float* right) {
  const int channels = frame.ch_layout.nb_channels;
  const auto* a = reinterpret_cast<const T*>(frame.extended_data[0]);
  if (channels == 1) {
    for (int i = 0; i < count; ++i) mono_or_left[i] = ToFloat(a[first + i]);
    if (right) std::copy_n(mono_or_left, count, right);
  } else if (planar) {
    const auto* b = reinterpret_cast<const T*>(frame.extended_data[1]);
    if (right) {
      for (int i = 0; i < count; ++i) mono_or_left[i] = ToFloat(a[first + i]);
      for (int i = 0; i < count; ++i) right[i] = ToFloat(b[first + i]);
    } else if (channels == 2) {
      for (int i = 0; i < count; ++i) {
        mono_or_left[i] = (ToFloat(a[first + i]) + ToFloat(b[first + i])) * 0.5f;
      }
    } else {
      std::fill_n(mono_or_left, count, 0.0f);
      for (int ch = 0; ch < channels; ++ch) {
        const auto* plane = reinterpret_cast<const T*>(frame.extended_data[ch]);
        for (int i = 0; i < count; ++i) mono_or_left[i] += ToFloat(plane[first + i]);
      }
      const float scale = 1.0f / channels;
      for (int i = 0; i < count; ++i) mono_or_left[i] *= scale;
    }
  } else {
    a += static_cast<size_t>(first) * channels;
    if (right) {
      for (int i = 0; i < count; ++i, a += channels) {
        mono_or_left[i] = ToFloat(a[0]);
        right[i] = ToFloat(a[1]);
      }
    } else if (channels == 2) {
      for (int i = 0; i < count; ++i) {
        mono_or_left[i] = (ToFloat(a[2 * i]) + ToFloat(a[2 * i + 1])) * 0.5f;
      }
    } else {
      const float scale = 1.0f / channels;
      for (int i = 0; i < count; ++i, a += channels) {
        float sum = 0.0f;
        for (int ch = 0; ch < channels; ++ch) sum += ToFloat(a[ch]);
        mono_or_left[i] = sum * scale;
      }
    }
  }
}

bool ConvertFrame(const AVFrame& frame, int first, int count, float* primary, float* right) {
  const auto format = static_cast<AVSampleFormat>(frame.format);
  const bool planar = av_sample_fmt_is_planar(format);
  switch (av_get_packed_sample_fmt(format)) {
    case AV_SAMPLE_FMT_U8:  Convert<uint8_t>(frame, planar, first, count, primary, right); break;
    case AV_SAMPLE_FMT_S16: Convert<int16_t>(frame, planar, first, count, primary, right); break;
    case AV_SAMPLE_FMT_S32: Convert<int32_t>(frame, planar, first, count, primary, right); break;
    case AV_SAMPLE_FMT_S64: Convert<int64_t>(frame, planar, first, count, primary, right); break;
    case AV_SAMPLE_FMT_FLT: Convert<float>(frame, planar, first, count, primary, right); break;
    case AV_SAMPLE_FMT_DBL: Convert<double>(frame, planar, first, count, primary, right); break;
    default: return false;
  }
  return true;
}

// Streaming Blackman-windowed sinc. Keep only the FIR overlap between decoded
// frames; a phase is an aligned-in-time dot product, not a look-up per sample.
// Use the same 32 zero crossings and edge extension as the analyzer resampler.
class Polyphase {
 public:
  bool Init(int input_rate, int output_rate) {
    const int gcd = std::gcd(input_rate, output_rate);
    up_ = output_rate / gcd;
    down_ = input_rate / gcd;
    if (up_ == down_) return true;
    if (up_ > 1024) return false;  // Unusual rate: let the general resampler handle it.
    const double cutoff = std::min(1.0, double(up_) / down_);
    const double width = 32.0 / cutoff;
    reach_ = static_cast<int>(std::ceil(width)) + 1;
    taps_ = 2 * reach_ + 1;
    weights_.resize(static_cast<size_t>(up_) * taps_);
    constexpr double pi = 3.14159265358979323846;
    for (int phase = 0; phase < up_; ++phase) {
      const double fraction = double(phase) / up_;
      auto* row = weights_.data() + static_cast<size_t>(phase) * taps_;
      double norm = 0.0;
      for (int i = 0; i < taps_; ++i) {
        const double offset = std::abs(fraction - (i - reach_));
        if (offset >= width) continue;
        const double x = pi * cutoff * offset;
        const double sinc = x < 1e-12 ? 1.0 : std::sin(x) / x;
        const double theta = pi * offset / width;
        const double window = 0.42 + 0.5 * std::cos(theta) + 0.08 * std::cos(2 * theta);
        const double weight = window * sinc;
        row[i] = static_cast<float>(weight);
        norm += weight;
      }
      for (int i = 0; i < taps_; ++i) row[i] = static_cast<float>(row[i] / norm);
    }
    return true;
  }

  bool Push(const float* samples, int count, size_t limit) {
    if (up_ == down_) {
      if (produced_ + count > static_cast<int64_t>(limit)) return false;
      output.insert(output.end(), samples, samples + count);
      produced_ += count;
      return true;
    }
    if ((end_ + count) * up_ / down_ > static_cast<int64_t>(limit)) return false;
    pending_.insert(pending_.end(), samples, samples + count);
    end_ += count;
    Produce(false);
    return true;
  }

  void Finish() {
    if (up_ != down_) Produce(true);
  }

  std::vector<float> output;

 private:
  void Produce(bool final) {
    const int64_t count = end_ * up_ / down_;
    while (produced_ < count) {
      const int64_t center = position_ / up_;
      if (!final && center + reach_ >= end_) break;
      const auto* row = weights_.data() + (position_ % up_) * taps_;
      const int64_t first = center - reach_;
      float sum = 0.0f;
      if (first >= 0 && center + reach_ < end_) {
        const auto* data = pending_.data() + (first - base_);
        {
#pragma clang fp reassociate(on)
          for (int k = 0; k < taps_; ++k) sum += row[k] * data[k];
        }
      } else {
        for (int k = 0; k < taps_; ++k) {
          const int64_t index = std::clamp(first + k, int64_t{0}, end_ - 1);
          sum += row[k] * pending_[index - base_];
        }
      }
      output.push_back(sum);
      ++produced_;
      position_ += down_;
    }
    const int64_t retain = std::max(base_, std::min(end_, position_ / up_ - reach_));
    pending_.erase(pending_.begin(), pending_.begin() + (retain - base_));
    base_ = retain;
  }

  int up_ = 1;
  int down_ = 1;
  int reach_ = 0;
  int taps_ = 0;
  int64_t position_ = 0;
  int64_t base_ = 0;
  int64_t end_ = 0;
  int64_t produced_ = 0;
  std::vector<float> weights_;
  std::vector<float> pending_;
};

// Same sample stride and native-rate hops as AudioMath.levelCurve/fluxOnsets;
// send only the RMS frames, not full-rate PCM, for their final reductions.
struct RmsFrames {
  void Push(const float* samples, int count) {
    while (count > 0) {
      const int take = std::min(count, hop - offset);
      for (int i = (4 - offset % 4) % 4; i < take; i += 4) {
        const float v = samples[i];
        sum += v * v;
      }
      samples += take;
      count -= take;
      offset += take;
      if (offset == hop) {
        rms.push_back(std::sqrt(sum / ((hop + 3) / 4)));
        offset = 0;
        sum = 0;
      }
    }
  }

  int hop = 1;
  int offset = 0;
  double sum = 0.0;
  std::vector<double> rms;
};

enum class Mode { Mono, Stereo, DualRate, Pcm16 };

struct Output {
  Output(Mode mode, int feature_rate, int model_rate)
      : mode(mode),
        feature_rate(feature_rate),
        model_rate(model_rate),
        single_rate_(mode == Mode::DualRate && model_rate > 0 && feature_rate == model_rate) {}

  Mode mode;
  int feature_rate;
  int model_rate;
  // DualRate with feature_rate == model_rate is one single-rate pass: no
  // secondary resampler is initialized or fed (primary serves both outputs).
  bool single_rate_ = false;
  Polyphase primary;
  Polyphase secondary;
  RmsFrames level;
  RmsFrames flux;
  std::vector<float> scratch;
  // Small streaming block of quantized samples for Mode::Pcm16; flushed to
  // the Java ShortArray as decode advances, never grown to full-track size.
  std::vector<int16_t> pcm16;

  bool Init(int rate, double hint_seconds) {
    // Reserve only a sane hint; a forged container duration must not determine
    // whether initialization succeeds. Capacity otherwise grows with decoded data.
    if (mode == Mode::Pcm16) {
      level.hop = std::max(1, rate / 10);
      flux.hop = std::max(1, rate / 200);
      return primary.Init(rate, feature_rate);
    }
    if (hint_seconds > 0 && hint_seconds <= 480) {
      const auto reserve = [hint_seconds](Polyphase& dest, int output_rate, size_t limit) {
        dest.output.reserve(std::min(static_cast<size_t>(hint_seconds * output_rate + 1), limit));
      };
      const size_t limit = mode == Mode::Stereo || model_rate ? kMaxFloats / 2 : kMaxFloats;
      reserve(primary, mode == Mode::DualRate ? feature_rate : rate, limit);
      if (mode == Mode::Stereo || (model_rate && !single_rate_)) {
        reserve(secondary, mode == Mode::Stereo ? rate : model_rate, limit);
      }
    }
    if (mode != Mode::DualRate) return true;
    level.hop = std::max(1, rate / 10);
    flux.hop = std::max(1, rate / 200);
    return primary.Init(rate, feature_rate) &&
           (!model_rate || single_rate_ || secondary.Init(rate, model_rate));
  }

  bool PushMono(const float* samples, int count) {
    if (mode == Mode::Pcm16) {
      if (!primary.Push(samples, count, kMaxShorts)) return false;
      level.Push(samples, count);
      flux.Push(samples, count);
      DrainPcm16();
      return true;
    }
    const auto limit = model_rate ? kMaxFloats / 2 : kMaxFloats;
    if (!primary.Push(samples, count, limit)) return false;
    if (mode == Mode::DualRate && model_rate) {
      if (!single_rate_ && !secondary.Push(samples, count, limit)) return false;
      level.Push(samples, count);
      flux.Push(samples, count);
    }
    return true;
  }

  void DrainPcm16() {
    if (primary.output.empty()) return;
    pcm16.reserve(pcm16.size() + primary.output.size());
    for (const float value : primary.output) {
      const float clamped = std::clamp(value, -1.0f, 1.0f);
      const long sample = std::lrintf(clamped * 32768.0f);
      pcm16.push_back(static_cast<int16_t>(std::clamp<long>(sample, -32768, 32767)));
    }
    primary.output.clear();
  }

  void Finish() {
    primary.Finish();
    if (mode == Mode::DualRate && model_rate && !single_rate_) secondary.Finish();
    if (mode == Mode::Pcm16) DrainPcm16();
  }

  bool Pad(int64_t frames) {
    const float zeros[1024] = {};
    while (frames > 0) {
      const int n = static_cast<int>(std::min<int64_t>(frames, 1024));
      if (!PushMono(zeros, n)) return false;
      frames -= n;
    }
    return true;
  }

  bool Append(const AVFrame& frame, int first, int count) {
    if (mode == Mode::DualRate || mode == Mode::Pcm16) {
      scratch.resize(count);
      return ConvertFrame(frame, first, count, scratch.data(), nullptr) &&
             PushMono(scratch.data(), count);
    }
    const size_t at = primary.output.size();
    if (at + count > (mode == Mode::Stereo ? kMaxFloats / 2 : kMaxFloats)) return false;
    primary.output.resize(at + count);
    float* right = nullptr;
    if (mode == Mode::Stereo) {
      secondary.output.resize(at + count);
      right = secondary.output.data() + at;
    }
    return ConvertFrame(frame, first, count, primary.output.data() + at, right);
  }
};

jfloatArray MakeArray(JNIEnv* env, const std::vector<float>& values) {
  const auto n = static_cast<jsize>(values.size());
  auto array = env->NewFloatArray(n);
  if (array && n) env->SetFloatArrayRegion(array, 0, n, values.data());
  return array;
}

jdoubleArray MakeArray(JNIEnv* env, const std::vector<double>& values) {
  const auto n = static_cast<jsize>(values.size());
  auto array = env->NewDoubleArray(n);
  if (array && n) env->SetDoubleArrayRegion(array, 0, n, values.data());
  return array;
}

jobject ToJava(JNIEnv* env, Output& out, int rate, double start_sec, double duration_sec,
               double decoded_sec, jshortArray pcm16_array = nullptr, jint pcm16_count = 0,
               jint pcm16_rate = 0) {
  if (out.mode == Mode::Pcm16) {
    if (!pcm16_array || pcm16_count <= 0) return nullptr;
    auto level = out.level.rms.empty() ? nullptr : MakeArray(env, out.level.rms);
    if (env->ExceptionCheck()) return nullptr;
    auto flux = out.flux.rms.empty() ? nullptr : MakeArray(env, out.flux.rms);
    if (env->ExceptionCheck()) return nullptr;
    std::vector<int16_t>().swap(out.pcm16);
    auto cls = env->FindClass("com/music/bitchord/playback/smart/NativeFastDecoder$Pcm16Result");
    if (!cls) return nullptr;
    auto init = env->GetMethodID(cls, "<init>", "(IDDD[SII[D[D)V");
    if (!init) return nullptr;
    return env->NewObject(cls, init, rate, start_sec, duration_sec, decoded_sec, pcm16_array,
                          pcm16_count, pcm16_rate, level, flux);
  }
  if (out.primary.output.empty()) return nullptr;
  auto first = MakeArray(env, out.primary.output);
  if (!first || env->ExceptionCheck()) return nullptr;
  // Release native PCM before allocating the next Java array.
  std::vector<float>().swap(out.primary.output);
  // Single-rate DualRate (feature_rate == model_rate) reuses the same Java
  // array for both outputs instead of materializing a second copy.
  auto second = out.single_rate_
      ? first
      : (out.secondary.output.empty() ? nullptr : MakeArray(env, out.secondary.output));
  if (env->ExceptionCheck()) return nullptr;
  std::vector<float>().swap(out.secondary.output);
  auto level = out.level.rms.empty() ? nullptr : MakeArray(env, out.level.rms);
  if (env->ExceptionCheck()) return nullptr;
  auto flux = out.flux.rms.empty() ? nullptr : MakeArray(env, out.flux.rms);
  if (env->ExceptionCheck()) return nullptr;
  auto cls = env->FindClass("com/music/bitchord/playback/smart/NativeFastDecoder$Result");
  if (!cls) return nullptr;
  auto init = env->GetMethodID(cls, "<init>", "(IDDD[F[F[D[D)V");
  if (!init) return nullptr;
  return env->NewObject(cls, init, rate, start_sec, duration_sec, decoded_sec, first, second,
                        level, flux);
}

jobject Decode(JNIEnv* env, jobject source, jint fd, jlong size, double start, double end,
               jobject abort, Mode mode, int feature_rate = 0, int model_rate = 0) {
  if (!std::isfinite(start) || start < 0 || start >= kMaxTimestampSeconds ||
      !(end > start) || !abort || (mode != Mode::Mono && end > kMaxTimestampSeconds)) return nullptr;
  if (mode == Mode::DualRate && (feature_rate < 8000 || feature_rate > 48000 ||
      (model_rate && (model_rate < 8000 || model_rate > 48000)))) return nullptr;
  if (mode == Mode::Pcm16 && (feature_rate < 8000 || feature_rate > 48000)) return nullptr;

  Input input(env, source, fd, size, abort);
  if (!input.Open() || input.Aborted()) return nullptr;
  Decoder dec; // Destroy format/codec before the custom AVIO is released.
  dec.format = avformat_alloc_context();
  if (!dec.format || !dec.packet || !dec.frame) return nullptr;
  dec.format->pb = input.io;
  dec.format->flags |= AVFMT_FLAG_CUSTOM_IO;
  dec.format->io_open = Input::DenyOpen;
  dec.format->interrupt_callback = {Input::Interrupt, &input};
  if (avformat_open_input(&dec.format, nullptr, nullptr, nullptr) < 0 || input.failed ||
      input.Aborted() || avformat_find_stream_info(dec.format, nullptr) < 0 || input.failed ||
      input.Aborted()) return nullptr;

  // Match AudioDecoder's legacy first audio track, not the demuxer's preferred track.
  AVStream* stream = nullptr;
  for (unsigned int i = 0; i < dec.format->nb_streams; ++i) {
    auto* candidate = dec.format->streams[i];
    if (candidate->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) {
      stream = candidate;
      break;
    }
  }
  if (!stream) return nullptr;
  const auto* decoder = avcodec_find_decoder(stream->codecpar->codec_id);
  if (!decoder) return nullptr;
  dec.codec = avcodec_alloc_context3(decoder);
  if (!dec.codec || avcodec_parameters_to_context(dec.codec, stream->codecpar) < 0) return nullptr;
  dec.codec->pkt_timebase = stream->time_base;
  dec.codec->thread_count = 1;
  if (avcodec_open2(dec.codec, decoder, nullptr) < 0) return nullptr;

  const auto time_base = stream->time_base;
  const int64_t origin = stream->start_time == AV_NOPTS_VALUE ? 0 : stream->start_time;
  const double time_unit = av_q2d(time_base);
  if (time_unit <= 0.0) return nullptr;
  const double duration_sec = stream->duration > 0 ? stream->duration * time_unit :
      (dec.format->duration > 0 ? double(dec.format->duration) / AV_TIME_BASE : 0.0);
  if (start > kPrerollSeconds) {
    const int64_t delta = av_rescale_q(static_cast<int64_t>((start - kPrerollSeconds) * AV_TIME_BASE),
                                      AVRational{1, AV_TIME_BASE}, time_base);
    int64_t seek_to;
    if (__builtin_add_overflow(origin, delta, &seek_to) ||
        av_seek_frame(dec.format, stream->index, seek_to, AVSEEK_FLAG_BACKWARD) < 0 ||
        input.failed || input.Aborted()) return nullptr;
    avcodec_flush_buffers(dec.codec);
  }

  const double hint_seconds = (duration_sec > 0.0 ? std::min(end, duration_sec) : end) - start;
  Output out(mode, feature_rate, model_rate);
  // Compact Pcm16 output is filled directly into a Java ShortArray sized from
  // the requested end bound (bounded by kMaxShorts) in small streaming blocks,
  // so neither the native resampler output nor a native int16 buffer ever
  // reaches full-track size.
  jshortArray pcm16_array = nullptr;
  size_t pcm16_capacity = 0;
  int64_t pcm16_written = 0;
  if (mode == Mode::Pcm16) {
    // Include the same 5 s priming-pad allowance the dual-rate path accepts,
    // so leading codec delay is zero-padded rather than overflowing capacity.
    const double expected = std::ceil(end * feature_rate) + 5.0 * feature_rate + 1024.0;
    pcm16_capacity = static_cast<size_t>(std::min<double>(expected, double(kMaxShorts)));
    if (pcm16_capacity < 1) return nullptr;
    pcm16_array = env->NewShortArray(static_cast<jsize>(pcm16_capacity));
    if (!pcm16_array) return nullptr;
  }
  const auto flush_pcm16 = [&]() -> bool {
    if (mode != Mode::Pcm16 || out.pcm16.empty()) return true;
    const size_t n = out.pcm16.size();
    if (pcm16_written + static_cast<int64_t>(n) > static_cast<int64_t>(pcm16_capacity)) {
      return false;
    }
    env->SetShortArrayRegion(pcm16_array, static_cast<jsize>(pcm16_written),
                             static_cast<jsize>(n), out.pcm16.data());
    if (env->ExceptionCheck()) return false;
    pcm16_written += static_cast<int64_t>(n);
    out.pcm16.clear();
    return true;
  };
  int rate = 0;
  int64_t from = 0, to = 0, actual_start = 0, decoded_frames = 0;
  int64_t last_end = 0;
  bool have_timestamp = false;
  bool done = false;
  auto drain = [&]() -> int {
    for (;;) {
      const int ret = avcodec_receive_frame(dec.codec, dec.frame);
      if (ret < 0) return ret;
      const AVFrame& f = *dec.frame;
      if (f.nb_samples <= 0) {
        av_frame_unref(dec.frame);
        continue;
      }
      if ((f.flags & AV_FRAME_FLAG_CORRUPT) || f.ch_layout.nb_channels <= 0 ||
          f.ch_layout.nb_channels > 64 || f.nb_samples > 1024 * 1024) return AVERROR_INVALIDDATA;
      if (!rate) {
        rate = f.sample_rate;
        if (rate < 1000 || rate > 768000 || !out.Init(rate, hint_seconds)) return AVERROR_INVALIDDATA;
        // Half-open [start,end): use the first source sample at or after each bound.
        from = static_cast<int64_t>(std::ceil(start * rate - 1e-7));
        to = end <= kMaxTimestampSeconds ? static_cast<int64_t>(std::ceil(end * rate - 1e-7)) :
                                          std::numeric_limits<int64_t>::max();
      } else if (f.sample_rate != rate) {
        return AVERROR_INVALIDDATA;
      }

      int64_t at = last_end;
      const int64_t pts = f.best_effort_timestamp;
      if (pts != AV_NOPTS_VALUE) {
        int64_t relative;
        if (__builtin_sub_overflow(pts, origin, &relative) ||
            std::abs(double(relative) * time_unit) > kMaxTimestampSeconds) return AVERROR_INVALIDDATA;
        at = av_rescale_q(relative, time_base, AVRational{1, rate});
        // Container timestamps can be quantized (e.g. Matroska's millisecond
        // clock). Prefer the exact sample count within one timestamp tick.
        if (have_timestamp) {
          if (std::abs(at - last_end) <= std::ceil(time_unit * rate) + 1) {
            at = last_end;
          } else if (decoded_frames > 0) {
            // A discontinuous source cannot safely be labeled as contiguous PCM.
            return AVERROR_INVALIDDATA;
          }
        }
      } else if (!have_timestamp) {
        return AVERROR_INVALIDDATA;
      }
      have_timestamp = true;
      last_end = at + f.nb_samples;
      const int64_t lo = std::max(at, from);
      const int64_t hi = std::min(last_end, to);
      if (hi > lo) {
        if (!decoded_frames) {
          actual_start = lo;
          // A seek that landed after the requested audio cannot reconstruct it.
          if (from > 0 && mode == Mode::Stereo && lo > from) return AVERROR_INVALIDDATA;
          if ((mode == Mode::DualRate || mode == Mode::Pcm16) && lo > 0 &&
              (lo > 5LL * rate || !out.Pad(lo) || !flush_pcm16())) {
            return AVERROR_INVALIDDATA;
          }
        }
        if (!out.Append(f, static_cast<int>(lo - at), static_cast<int>(hi - lo)) ||
            !flush_pcm16()) {
          return AVERROR_INVALIDDATA;
        }
        decoded_frames += hi - lo;
      }
      done = last_end >= to;
      av_frame_unref(dec.frame);
      if (done) return 0;
    }
  };

  unsigned packets = 0;
  while (!done) {
    if ((packets++ & 63) == 0 && input.Aborted()) return nullptr;
    const int ret = av_read_frame(dec.format, dec.packet);
    if (ret == AVERROR_EOF) {
      if (avcodec_send_packet(dec.codec, nullptr) < 0) return nullptr;
      const int result = drain();
      if (result != AVERROR_EOF && !done) return nullptr;
      break;
    }
    if (ret < 0 || input.failed) return nullptr;
    if (dec.packet->stream_index == stream->index) {
      if (avcodec_send_packet(dec.codec, dec.packet) < 0) return nullptr;
      const int result = drain();
      if (result != AVERROR(EAGAIN) && !done) return nullptr;
    }
    av_packet_unref(dec.packet);
  }
  if (input.failed || input.Aborted() || !decoded_frames) return nullptr;
  out.Finish();
  if (!flush_pcm16()) return nullptr;
  return ToJava(env, out, rate, double(actual_start) / rate, duration_sec,
                double(decoded_frames) / rate, pcm16_array,
                static_cast<jint>(pcm16_written), feature_rate);
}

jobject TryDecode(JNIEnv* env, jobject source, jint fd, jlong size, double start, double end,
                  jobject abort, Mode mode, int feature_rate = 0, int model_rate = 0) {
  try {
    return Decode(env, source, fd, size, start, end, abort, mode, feature_rate, model_rate);
  } catch (const std::bad_alloc&) {
    return nullptr;
  }
}

} // namespace

#define DECODE_JNI(name) Java_com_music_bitchord_playback_smart_NativeFastDecoder_##name

extern "C" JNIEXPORT jobject JNICALL DECODE_JNI(nativeDecodeMonoWindow)(
    JNIEnv* env, jobject, jobject source, jint fd, jlong size, jdouble start, jdouble end,
    jobject abort) {
  return TryDecode(env, source, fd, size, start, end, abort, Mode::Mono);
}

extern "C" JNIEXPORT jobject JNICALL DECODE_JNI(nativeDecodeStereoRegion)(
    JNIEnv* env, jobject, jobject source, jint fd, jlong size, jdouble start, jdouble end,
    jobject abort) {
  return TryDecode(env, source, fd, size, start, end, abort, Mode::Stereo);
}

extern "C" JNIEXPORT jobject JNICALL DECODE_JNI(nativeDecodeWholeTrackDualRate)(
    JNIEnv* env, jobject, jobject source, jint fd, jlong size, jdouble end, jint feature_rate,
    jint model_rate, jobject abort) {
  return TryDecode(env, source, fd, size, 0.0, end, abort, Mode::DualRate, feature_rate, model_rate);
}

extern "C" JNIEXPORT jobject JNICALL DECODE_JNI(nativeDecodeWholeTrackPcm16)(
    JNIEnv* env, jobject, jobject source, jint fd, jlong size, jdouble end, jint target_rate,
    jobject abort) {
  return TryDecode(env, source, fd, size, 0.0, end, abort, Mode::Pcm16, target_rate, 0);
}
