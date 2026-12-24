// BitChord E0: persistent native two-deck continuous mixer engine implementation.
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.

#include "loopmix/continuous_engine.h"
#include "loopmix/tape_file.h"

#include <fcntl.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>
#if defined(__ANDROID__) || defined(__linux__)
#include <sys/prctl.h>
#include <sys/syscall.h>
#endif

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>
#include <map>

namespace bitchord::loopmix {

namespace {
constexpr float kHalfPi = 1.5707963267948966f;
// PrecisionAudioSink HANDOVER_SECONDS / HANDOVER_GAIN_GLIDE_SECONDS.
constexpr double kHandoverHoldSec = 0.025;
constexpr double kHandoverGlideSec = 2.0;
constexpr int kMaxBlockFrames = 1024;
std::string_view tapeId(const TapeSource* tape) { return tape ? std::string_view(tape->id()) : std::string_view{}; }
// Queue readahead for [fromFrame, toFrame) in 8 s chunks (control/worker
// threads only). Capped at maxSeconds ahead of fromFrame so a long tape span
// does not flood the page cache at load/prepare time.
void prefetchWindow(const TapeSource* tape, int64_t fromFrame, int64_t toFrame, int maxSeconds = 48) {
  if (!tape || toFrame <= fromFrame) return;
  const int64_t rate = tape->sampleRate();
  if (rate <= 0) return;
  const int64_t cappedEnd = std::min(toFrame, fromFrame + int64_t(maxSeconds) * rate);
  for (int64_t f = fromFrame; f < cappedEnd; f += int64_t(rate) * 8)
    tape->prefetch(f, int64_t(rate) * 8);
}
size_t pageBytes() {
  static const size_t bytes = [] {
    const long p = ::sysconf(_SC_PAGESIZE);
    return p > 0 ? static_cast<size_t>(p) : size_t(4096);
  }();
  return bytes;
}
// Tape files this process maps, with a count. Holding the lock while evicting an unmapped file keeps an
// openMmap from mapping it and reading ahead in the middle. Never taken by the render thread: it does not
// open or close tapes.
std::mutex& mappedTapesMutex() { static std::mutex m; return m; }
std::map<TapeSource::FileKey, int>& mappedTapes() { static std::map<TapeSource::FileKey, int> m; return m; }
template<size_t N> void copyText(char (&dst)[N], std::string_view src) {
  const size_t count = std::min(src.size(), N - 1);
  if (count) std::memcpy(dst, src.data(), count);
  dst[count] = 0;
}
// Per-frame positions for the primed head plus the script's first-in and
// terminal metadata, computed with the exact formulas the audio thread used
// inline. Called at prepare time, or lazily by the first block producer
// (all producer-side calls hold PreparedScript::preRenderMutex).
void fillPrimedMeta(PreparedScript& s) {
  if (s.prePrimedMetaDone.load(std::memory_order_acquire) || !s.renderer) return;
  const int rate = s.renderer->sampleRate();
  const auto& outDeck = s.renderer->deck(0);
  const auto& inDeck = s.renderer->deck(1);
  const int64_t n = std::max<int64_t>(0, s.primedHeadFrames);
  s.primedSource.assign(static_cast<size_t>(n), 0);
  s.primedIncoming.assign(static_cast<size_t>(n), 0);
  for (int64_t f = 0; f < n; ++f) {
    s.primedSource[static_cast<size_t>(f)] = int64_t(std::llround(
        outDeck.trackSecondsAt(outDeck.playbackPosition(static_cast<double>(f)), rate) * rate));
    s.primedIncoming[static_cast<size_t>(f)] = int64_t(std::llround(
        inDeck.trackSecondsAt(inDeck.playbackPosition(static_cast<double>(f)), rate) * rate));
  }
  if (s.preFirstInLocal.load(std::memory_order_relaxed) < 0) {
    for (int64_t f = 0; f < n; ++f) {
      if (inDeck.gain.at(double(f) / rate) * inDeck.level > 1.e-4f) {
        s.preFirstInSource.store(int64_t(std::llround(inDeck.trackSecondsAt(
            inDeck.playbackPosition(static_cast<double>(f)), rate) * rate)), std::memory_order_release);
        s.preFirstInLocal.store(f, std::memory_order_release);
        break;
      }
    }
  }
  if (s.preTerminalOutEnd.load(std::memory_order_relaxed) < 0) {
    s.preTerminalOutEnd.store(int64_t(std::llround(outDeck.trackSecondsAt(
        outDeck.playbackPosition(static_cast<double>(s.handoverMixFrame)), rate) * rate)),
        std::memory_order_release);
  }
  s.prePrimedMetaDone.store(true, std::memory_order_release);
}
}  // namespace

EngineEvent::EngineEvent(Type eventType, int64_t frame, int64_t gen, std::string_view script,
                         std::string_view out, std::string_view in, const char* why,
                         bool terminalPresent, ObservedTerminalHandoff terminalState)
    : type(eventType), engineFrame(frame), generation(gen), hasTerminal(terminalPresent), terminal(terminalState) {
  copyText(scriptId, script); copyText(trackOutId, out); copyText(trackInId, in); copyText(detail, why);
}

TapeSource::~TapeSource() { close(); }

void TapeSource::close() {
  if (mapped_ != nullptr && mapped_ != MAP_FAILED) {
    munmap(mapped_, mappedBytes_);
    std::lock_guard<std::mutex> lock(mappedTapesMutex());
    const auto entry = mappedTapes().find(fileKey_);
    if (entry != mappedTapes().end() && --entry->second == 0) mappedTapes().erase(entry);
  }
  fileKey_ = {0, 0};
  mapped_ = nullptr;
  mappedBytes_ = 0;
  if (fd_ >= 0) {
    ::close(fd_);
    fd_ = -1;
  }
  data_ = nullptr;
  sharedDecoded_ = nullptr;
  sharedTotal_ = nullptr;
  totalFrames_ = 0;
  decodedFrames_.store(0, std::memory_order_release);
  prefetchFrom_.store(0, std::memory_order_relaxed);
  prefetchUpTo_.store(0, std::memory_order_relaxed);
}

bool TapeSource::openMmap(const std::string& path, int sampleRate, std::string& err) {
  close();
  if (sampleRate <= 0) {
    err = "invalid sampleRate";
    return false;
  }
  const int fd = ::open(path.c_str(), O_RDONLY);
  if (fd < 0) {
    err = "cannot open tape: " + path;
    return false;
  }
  // Read the published watermark BEFORE the file size. An append between fstat and
  // pread would otherwise reject a healthy growing tape as truncated.
  unsigned char head[kTapeCapacityOffset + 8] = {};
  const auto headerBytes = ::pread(fd, head, sizeof(head), 0);
  const bool tapeHeader = headerBytes == static_cast<ssize_t>(sizeof(head)) &&
      std::memcmp(head, "BCTAPE01", 8) == 0;
  struct stat st {};
  if (headerBytes < 0 || fstat(fd, &st) != 0 || st.st_size <= 0 ||
      (!tapeHeader && (st.st_size % (2 * sizeof(float))) != 0)) {
    ::close(fd);
    err = "invalid tape file size (must be non-empty stereo float32): " + path;
    return false;
  }
  const size_t fileBytes = static_cast<size_t>(st.st_size);
  size_t offset = 0, mapBytes = fileBytes;
  if (tapeHeader) {
    int32_t words[4];
    int64_t total = 0, watermark = 0, capacity = 0;
    std::memcpy(words, head + 8, sizeof(words));
    std::memcpy(&total, head + kTapeTotalOffset, 8);
    std::memcpy(&watermark, head + kTapeWatermarkOffset, 8);
    std::memcpy(&capacity, head + kTapeCapacityOffset, 8);
    const int64_t onDisk = (int64_t(fileBytes) - kTapeHeaderBytes) / 8;
    if (words[0] != 1 || words[1] != sampleRate || words[2] != 2 || words[3] != 32) {
      ::close(fd); err = "unsupported tape header"; return false;
    }
    // A tape from the whole-file writer has no capacity word and is exactly its declared size. A
    // progressive one is mapped at its capacity, but its watermark can only cover bytes that exist.
    const bool progressive = capacity != 0;
    if (!progressive) capacity = total;
    if (fileBytes < size_t(kTapeHeaderBytes) || total <= 0 || total > capacity ||
        uint64_t(capacity) > (SIZE_MAX - kTapeHeaderBytes) / 8 ||
        watermark < 0 || watermark > total || watermark > onDisk ||
        (!progressive && onDisk != total)) {
      ::close(fd); err = "truncated tape"; return false;
    }
    offset = size_t(kTapeHeaderBytes);
    mapBytes = size_t(kTapeHeaderBytes) + size_t(capacity) * 8;
  }
  void* ptr = mmap(nullptr, mapBytes, PROT_READ, MAP_SHARED, fd, 0);
  if (ptr == MAP_FAILED) {
    ::close(fd);
    err = "mmap failed for tape: " + path;
    return false;
  }
  if (tapeHeader && flock(fd, LOCK_SH | LOCK_NB) != 0) {
    munmap(ptr, mapBytes); ::close(fd); err = "evicting tape"; return false;
  }
  madvise(ptr, std::min(mapBytes, fileBytes), MADV_SEQUENTIAL);
  // Queue readahead for the first seconds now (control thread): the first frames
  // a deck plays are the likeliest to be touched cold on the render thread.
  // The rest is prefetched ahead of the read position by prefetch() callers.
  fd_ = fd;
  mapped_ = ptr;
  mappedBytes_ = mapBytes;
  fileKey_ = {uint64_t(st.st_dev), uint64_t(st.st_ino)};
  {
    std::lock_guard<std::mutex> lock(mappedTapesMutex());
    ++mappedTapes()[fileKey_];
  }
  const auto* header = static_cast<const uint8_t*>(ptr);
  if (tapeHeader) {
    sharedTotal_ = reinterpret_cast<const int64_t*>(header + kTapeTotalOffset);
    sharedDecoded_ = reinterpret_cast<const int64_t*>(header + kTapeWatermarkOffset);
  }
  data_ = reinterpret_cast<const float*>(header + offset);
  totalFrames_ = static_cast<int64_t>((mapBytes - offset) / (2 * sizeof(float)));
  if (!tapeHeader) decodedFrames_.store(totalFrames_, std::memory_order_release);
  sampleRate_ = sampleRate;
  id_ = path;
  prefetch(0, int64_t(sampleRate_) * 8);
  return true;
}

void TapeSource::openOwned(std::vector<float> interleaved, int sampleRate, const std::string& id) {
  close();
  owned_ = std::move(interleaved);
  data_ = owned_.empty() ? nullptr : owned_.data();
  totalFrames_ = static_cast<int64_t>(owned_.size() / 2);
  decodedFrames_.store(totalFrames_, std::memory_order_release);
  sampleRate_ = sampleRate;
  id_ = id;
}

bool TapeSource::slicePlanar(int64_t startFrame, int count,
                             std::vector<float>& left, std::vector<float>& right) const {
  if (!valid() || count <= 0) return false;
  left.assign(static_cast<size_t>(count), 0.f);
  right.assign(static_cast<size_t>(count), 0.f);
  const int64_t cov = decodedFrames();
  for (int i = 0; i < count; ++i) {
    const int64_t f = startFrame + i;
    if (f >= 0 && f < cov) {
      const size_t idx = static_cast<size_t>(f) * 2;
      left[static_cast<size_t>(i)] = data_[idx];
      right[static_cast<size_t>(i)] = data_[idx + 1];
    }
  }
  return true;
}

void TapeSource::prefetch(int64_t fromFrame, int64_t framesAhead) const {
  if (mapped_ == nullptr || mapped_ == MAP_FAILED || data_ == nullptr ||
      fromFrame < 0 || framesAhead <= 0) return;
  const int64_t toReq = fromFrame + framesAhead;
  const int64_t winFrom = prefetchFrom_.load(std::memory_order_relaxed);
  const int64_t winTo = prefetchUpTo_.load(std::memory_order_relaxed);
  // Fire on forward progress past the watermark's half-window, on a forward
  // jump past it, or on a backward jump to before the current window (seek /
  // loop wrap) — a plain "from < watermark" test would disable prefetch
  // forever after the first backward seek.
  const bool extend = toReq > winTo && fromFrame >= winTo - framesAhead / 2;
  // Any distance back: what lies before the window may have been released since it was played.
  const bool backward = fromFrame < winFrom;
  const bool jump = fromFrame >= winTo;
  if (!extend && !backward && !jump) return;
  prefetchFrom_.store(fromFrame, std::memory_order_relaxed);
  prefetchUpTo_.store(toReq, std::memory_order_relaxed);
  const int64_t cov = std::min(decodedFrames(), totalFrames());
  if (fromFrame >= cov) return;
  const int64_t toFrame = std::min(cov, toReq);
  if (toFrame <= fromFrame) return;
  const auto* base = static_cast<const uint8_t*>(mapped_);
  // Byte offset of the data span inside the mapping (pointer difference of
  // uint8_t all the way — a float* difference would count floats, not bytes).
  const size_t dataOffset = static_cast<size_t>(reinterpret_cast<const uint8_t*>(data_) - base);
  const size_t startByte = dataOffset + static_cast<size_t>(fromFrame) * 2 * sizeof(float);
  if (startByte >= mappedBytes_) return;
  const size_t kPageSize = pageBytes();
  const size_t pageDelta = startByte % kPageSize;
  const size_t alignedStart = startByte - pageDelta;
  size_t length = static_cast<size_t>(toFrame - fromFrame) * 2 * sizeof(float) + pageDelta;
  if (alignedStart + length > mappedBytes_) length = mappedBytes_ - alignedStart;
  if (length == 0) return;
  // In small pieces: Linux silently cuts one WILLNEED down to the device's limit (128 KiB to about 1 MiB,
  // so at most 3 s of audio), and a single call for the whole window leaves most of it unread.
  constexpr size_t kPiece = 128 * 1024;
  for (size_t done = 0; done < length; done += kPiece)
    madvise(const_cast<uint8_t*>(base) + alignedStart + done, std::min(kPiece, length - done), MADV_WILLNEED);
}

bool TapeSource::pageSpan(int64_t fromFrame, int64_t toFrame, size_t& offset, size_t& length) const {
  if (mapped_ == nullptr || mapped_ == MAP_FAILED || data_ == nullptr) return false;
  fromFrame = std::max<int64_t>(0, fromFrame);
  toFrame = std::min({toFrame, decodedFrames(), totalFrames()});
  if (toFrame <= fromFrame) return false;
  const size_t dataOffset = static_cast<size_t>(
      reinterpret_cast<const uint8_t*>(data_) - static_cast<const uint8_t*>(mapped_));
  const size_t page = pageBytes();
  const size_t first = (dataOffset + size_t(fromFrame) * 8 + page - 1) / page * page;
  const size_t last = std::min(dataOffset + size_t(toFrame) * 8, mappedBytes_) / page * page;
  if (last <= first) return false;
  offset = first;
  length = last - first;
  return true;
}

void TapeSource::syncPages(int64_t fromFrame, int64_t toFrame) const {
  size_t offset = 0, length = 0;
  if (!pageSpan(fromFrame, toFrame, offset, length)) return;
#if defined(__linux__)
  // Only this range, not fsync: the control thread waits for it, and a fresh tape can be 100 MB of dirty
  // pages. Failure loses nothing, a dirty page is simply not evicted.
  if (::sync_file_range(fd_, off_t(offset), off_t(length),
                        SYNC_FILE_RANGE_WAIT_BEFORE | SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER) != 0)
    ::fdatasync(fd_);
#endif
}

void TapeSource::unmapPages(int64_t fromFrame, int64_t toFrame) const {
  size_t offset = 0, length = 0;
  if (!pageSpan(fromFrame, toFrame, offset, length)) return;
#if defined(__linux__)
  // Linux semantics: on a shared file mapping this only drops the page table entries. The bytes stay in the
  // page cache or on disk.
  ::madvise(static_cast<uint8_t*>(mapped_) + offset, length, MADV_DONTNEED);
  // The read-ahead window may cover what just went: forget it so prefetch() asks for it again. Pages before
  // it, as playback leaves behind, were never part of it.
  if (toFrame <= prefetchFrom_.load(std::memory_order_relaxed)) return;
  prefetchFrom_.store(0, std::memory_order_relaxed);
  prefetchUpTo_.store(0, std::memory_order_relaxed);
#endif
}

void TapeSource::evictPages(int64_t fromFrame, int64_t toFrame) const {
  size_t offset = 0, length = 0;
  if (!pageSpan(fromFrame, toFrame, offset, length)) return;
#if defined(__linux__)
  ::posix_fadvise(fd_, off_t(offset), off_t(length), POSIX_FADV_DONTNEED);
#endif
}

bool TapeSource::evictUnmappedFile(const std::string& path) {
#if defined(__linux__)
  const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  struct stat st {};
  bool evicted = false;
  if (::fstat(fd, &st) == 0) {
    const FileKey key{uint64_t(st.st_dev), uint64_t(st.st_ino)};
    const auto isMapped = [&key] { return mappedTapes().count(key) != 0; };
    bool skip;
    {
      std::lock_guard<std::mutex> lock(mappedTapesMutex());
      skip = isMapped();
    }
    if (!skip) {
      ::fdatasync(fd);  // outside the lock: it can take a while. Dirty pages would not be evicted.
      std::lock_guard<std::mutex> lock(mappedTapesMutex());
      if (!isMapped()) evicted = ::posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED) == 0;
    }
  }
  ::close(fd);
  return evicted;
#else
  (void)path;
  return false;
#endif
}

ContinuousEngine::ContinuousEngine(int sampleRate, float ceilingDbtp)
    : sampleRate_(sampleRate),
      joinFadeFrames_(std::max(1, sampleRate / 100)) {
  limiter_.prepare(sampleRate_, ceilingDbtp);
  transducerHpf_.prepare(sampleRate_);
  busTrim_.prepare(sampleRate_);
  scriptBuf_.resize(static_cast<size_t>(kMaxBlockFrames) * 2, 0.f);
  startPreRenderWorker();
}

void ContinuousEngine::startPreRenderWorker() {
  if (preWorker_.joinable()) return;
  preStop_.store(false, std::memory_order_release);
  try {
    preWorker_ = std::thread([this] { preRenderLoop(); });
  } catch (...) {
    // No thread available: every script renders synchronously, as before.
    preRenderEnabled_.store(false, std::memory_order_release);
  }
}

void ContinuousEngine::stopPreRenderWorker() {
  preStop_.store(true, std::memory_order_release);
  {
    std::lock_guard<std::mutex> lock(preMutex_);
    for (auto* queued : preQueue_) queued->preCancelled.store(true, std::memory_order_release);
    preQueue_.clear();
    if (preActive_) preActive_->preCancelled.store(true, std::memory_order_release);
  }
  preCv_.notify_all();
  if (preWorker_.joinable()) preWorker_.join();
}

void ContinuousEngine::setCallbackPrepared(bool enabled) {
  callbackSafe_.store(enabled, std::memory_order_release);
}

void ContinuousEngine::setPreRenderEnabled(bool enabled) {
  if (preRenderEnabled_.load(std::memory_order_acquire) == enabled) return;
  if (enabled) {
    preRenderEnabled_.store(true, std::memory_order_release);
    startPreRenderWorker();
  } else {
    stopPreRenderWorker();
    preRenderEnabled_.store(false, std::memory_order_release);
  }
}

void ContinuousEngine::preRenderLoop() {
#if defined(__ANDROID__) || defined(__linux__)
  // Below the render/output threads (-19 URGENT_AUDIO): waking this worker
  // must never preempt AutoMix-render on the big cores (Wave 5 cbMax). A
  // refusal (no privilege on this host) just leaves the default priority.
  const pid_t tid = static_cast<pid_t>(::syscall(SYS_gettid));
  if (::setpriority(PRIO_PROCESS, tid, -4) != 0) ::setpriority(PRIO_PROCESS, tid, 0);
  ::prctl(PR_SET_NAME, "AutoMix-prerender", 0, 0, 0);
#endif
  auto produceSoloBoth = [this] {
    const int active = publishedActiveDeck_.load(std::memory_order_acquire);
    bool did = produceSoloBlock(active);
    did = produceSoloBlock(1 - active) || did;
    return did;
  };
  std::unique_lock<std::mutex> lock(preMutex_);
  while (!preStop_.load(std::memory_order_relaxed)) {
    if (preQueue_.empty()) {
      // No script to render: keep both solo rings topped up off-audio, then
      // wait briefly so an arm lands within ~1 ms (the ring absorbs it).
      lock.unlock();
      const bool did = produceSoloBoth();
      lock.lock();
      if (preStop_.load(std::memory_order_relaxed)) break;
      if (preQueue_.empty()) {
        if (!did) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        preCv_.wait_for(lock, std::chrono::milliseconds(1), [this] {
          return preStop_.load(std::memory_order_relaxed) || !preQueue_.empty();
        });
        continue;
      }
    }
    if (preStop_.load(std::memory_order_relaxed)) break;
    PreparedScript* script = preQueue_.front();
    preQueue_.pop_front();
    preActive_ = script;
    lock.unlock();
    while (!preStop_.load(std::memory_order_acquire) &&
           !script->preCancelled.load(std::memory_order_acquire)) {
      if (script->preProducedLocal.load(std::memory_order_acquire) >=
          script->preLimitLocal.load(std::memory_order_acquire)) break;
      const bool scriptDid = producePreRenderBlock(*script);
      const bool soloDid = produceSoloBoth();
      if (scriptDid) continue;
      if (script->preCancelled.load(std::memory_order_acquire) ||
          script->preProducedLocal.load(std::memory_order_acquire) >=
              script->preLimitLocal.load(std::memory_order_acquire)) break;
      if (!soloDid) std::this_thread::sleep_for(std::chrono::milliseconds(1));
      // Ring full: poll at 1 kHz instead of spinning a core for the whole mix.
    }
    lock.lock();
    if (preActive_ == script) preActive_ = nullptr;
    preCv_.notify_all();
  }
}

void ContinuousEngine::attachPreRender(PreparedScript* script) {
  if (!script || !preRenderEnabled_.load(std::memory_order_acquire)) return;
  {
    std::lock_guard<std::mutex> lock(preMutex_);
    if (preActive_ == script) return;
    for (const auto* queued : preQueue_) if (queued == script) return;
    preQueue_.push_back(script);
  }
  preCv_.notify_one();
}

void ContinuousEngine::detachPreRender(PreparedScript* script) {
  if (!script) return;
  script->preCancelled.store(true, std::memory_order_release);
  std::unique_lock<std::mutex> lock(preMutex_);
  for (auto it = preQueue_.begin(); it != preQueue_.end();) {
    if (*it == script) it = preQueue_.erase(it);
    else ++it;
  }
  preCv_.wait(lock, [this, script] { return preActive_ != script; });
}

bool ContinuousEngine::waitForCallbackPrebuffer(PreparedScript* raw) {
  std::unique_lock<std::mutex> lock(preMutex_);
  preCv_.wait(lock, [this, raw] {
    if (preStop_.load(std::memory_order_acquire) || raw->preCancelled.load(std::memory_order_acquire)) return true;
    if (preActive_ == raw) return false;
    for (const auto* queued : preQueue_) if (queued == raw) return false;
    return raw->preProducedLocal.load(std::memory_order_acquire) >=
           raw->preLimitLocal.load(std::memory_order_relaxed);
  });
  return !preStop_.load(std::memory_order_acquire) &&
         !raw->preCancelled.load(std::memory_order_acquire) &&
         raw->preProducedLocal.load(std::memory_order_acquire) >=
             raw->preLimitLocal.load(std::memory_order_relaxed);
}

void ContinuousEngine::resetPreRender(PreparedScript& script) {
  script.preNextLocal = script.primedHeadFrames;
  script.preProducedLocal.store(script.primedHeadFrames, std::memory_order_release);
  script.prePublishedBlocks.store(0, std::memory_order_release);
  script.preConsumedBlocks.store(0, std::memory_order_release);
  script.preCancelled.store(false, std::memory_order_release);
  script.preLimitLocal.store(script.handoverMixFrame + joinFadeFrames_ +
                               PreparedScript::kRenderChunkFrames,
                             std::memory_order_release);
  script.preReadLocal = 0;
  if (!script.prePrimedMetaDone.load(std::memory_order_acquire)) {
    script.preFirstInLocal.store(-1, std::memory_order_release);
    script.preTerminalOutEnd.store(-1, std::memory_order_release);
  }
}

bool ContinuousEngine::producePreRenderBlock(PreparedScript& script) {
  std::lock_guard<std::mutex> lock(script.preRenderMutex);
  if (script.preCancelled.load(std::memory_order_acquire)) return false;
  if (script.preNextLocal >= script.preLimitLocal.load(std::memory_order_relaxed)) return false;
  const int64_t published = script.prePublishedBlocks.load(std::memory_order_relaxed);
  const int64_t consumed = script.preConsumedBlocks.load(std::memory_order_acquire);
  if (!script.prebufferWholeScript &&
      published - consumed >= PreparedScript::kPreRenderBlocks) return false;  // ring full
  if (!script.renderer) return false;
  fillPrimedMeta(script);
  const int64_t local = script.preNextLocal;
  auto& slot = script.prebufferWholeScript
      ? script.callbackBlocks[static_cast<size_t>(published)]
      : script.preBlocks[static_cast<size_t>(published % PreparedScript::kPreRenderBlocks)];
  // Identical call sequence to the synchronous path: sequential 256-frame
  // renders starting at primedHeadFrames (see renderFromPreparedScript).
  script.renderer->render(local, slot.pcm.data(), PreparedScript::kRenderChunkFrames);
  const int rate = script.renderer->sampleRate();
  const auto& outDeck = script.renderer->deck(0);
  const auto& inDeck = script.renderer->deck(1);
  for (int i = 0; i < PreparedScript::kRenderChunkFrames; ++i) {
    const double frame = static_cast<double>(local + i);
    slot.sourceFrames[static_cast<size_t>(i)] = int64_t(std::llround(
        outDeck.trackSecondsAt(outDeck.playbackPosition(frame), rate) * rate));
    slot.incomingFrames[static_cast<size_t>(i)] = int64_t(std::llround(
        inDeck.trackSecondsAt(inDeck.playbackPosition(frame), rate) * rate));
  }
  if (script.preFirstInLocal.load(std::memory_order_relaxed) < 0) {
    for (int i = 0; i < PreparedScript::kRenderChunkFrames; ++i) {
      const int64_t frame = local + i;
      if (inDeck.gain.at(double(frame) / rate) * inDeck.level > 1.e-4f) {
        script.preFirstInSource.store(int64_t(std::llround(inDeck.trackSecondsAt(
            inDeck.playbackPosition(static_cast<double>(frame)), rate) * rate)),
            std::memory_order_release);
        script.preFirstInLocal.store(frame, std::memory_order_release);
        break;
      }
    }
  }
  script.preNextLocal = local + PreparedScript::kRenderChunkFrames;
  script.preProducedLocal.store(script.preNextLocal, std::memory_order_release);
  script.prePublishedBlocks.store(published + 1, std::memory_order_release);
  return true;
}

void ContinuousEngine::consumePreRendered(PreparedScript& script, int64_t localFrame, float* dst,
                                          int count, int64_t* sourceFrames, int64_t* incomingFrames) {
  int done = 0;
  int64_t cur = localFrame;
  while (done < count) {
    if (cur < script.primedHeadFrames) {
      if (!script.prePrimedMetaDone.load(std::memory_order_acquire)) {
        if (script.prebufferWholeScript) {
          callbackViolations_.fetch_add(1, std::memory_order_relaxed);
        } else {
          producePreRenderBlock(script);
        }
      }
      const int take = static_cast<int>(std::min<int64_t>(count - done, script.primedHeadFrames - cur));
      std::memcpy(dst + static_cast<size_t>(done) * 2,
                  script.primedHead.data() + static_cast<size_t>(cur) * 2,
                  static_cast<size_t>(take) * 2 * sizeof(float));
      if (sourceFrames) {
        for (int i = 0; i < take; ++i)
          sourceFrames[done + i] = cur + i < static_cast<int64_t>(script.primedSource.size())
              ? script.primedSource[static_cast<size_t>(cur + i)] : 0;
      }
      if (incomingFrames) {
        for (int i = 0; i < take; ++i)
          incomingFrames[done + i] = cur + i < static_cast<int64_t>(script.primedIncoming.size())
              ? script.primedIncoming[static_cast<size_t>(cur + i)] : -1;
      }
      done += take;
      cur += take;
      script.preReadLocal = cur;
      continue;
    }
    const int64_t blockIdx = (cur - script.primedHeadFrames) / PreparedScript::kRenderChunkFrames;
    const int64_t within = (cur - script.primedHeadFrames) % PreparedScript::kRenderChunkFrames;
    int64_t published = script.prePublishedBlocks.load(std::memory_order_acquire);
    if (published <= blockIdx && script.prebufferWholeScript) {
      // A prepared transition is complete before it can be armed. Missing data is a
      // contract failure, not permission to lock, render or spin on the callback.
      if (callbackSafe_.load(std::memory_order_relaxed)) {
        callbackViolations_.fetch_add(1, std::memory_order_relaxed);
      }
      preUnderruns_.fetch_add(1, std::memory_order_relaxed);
      std::memset(dst + static_cast<size_t>(done) * 2, 0,
                  static_cast<size_t>(count - done) * 2 * sizeof(float));
      if (sourceFrames) std::fill_n(sourceFrames + done, count - done, int64_t(0));
      if (incomingFrames) std::fill_n(incomingFrames + done, count - done, int64_t(-1));
      script.preReadLocal = cur + (count - done);
      return;
    }
    if (published <= blockIdx) {
      preWaits_.fetch_add(1, std::memory_order_relaxed);
      int guard = 0;
      while (published <= blockIdx) {
        if (producePreRenderBlock(script)) {
          preFallback_.fetch_add(1, std::memory_order_relaxed);
          published = script.prePublishedBlocks.load(std::memory_order_acquire);
          continue;
        }
        // Production paused (ring full, done, or cancelled). Re-read the
        // publish counter before concluding anything: the worker may have
        // raced to completion while this thread waited for the mutex.
        published = script.prePublishedBlocks.load(std::memory_order_acquire);
        if (published > blockIdx) break;
        if (script.preCancelled.load(std::memory_order_acquire) ||
            script.preProducedLocal.load(std::memory_order_acquire) >=
                script.preLimitLocal.load(std::memory_order_acquire)) {
          // Production stopped short of a block the audio thread needs. This
          // is unreachable while the script is owned by the render thread;
          // zero-fill rather than hang, and count it loudly.
          preUnderruns_.fetch_add(1, std::memory_order_relaxed);
          std::memset(dst + static_cast<size_t>(done) * 2, 0,
                      static_cast<size_t>(count - done) * 2 * sizeof(float));
          if (sourceFrames) std::fill_n(sourceFrames + done, count - done, int64_t(0));
          if (incomingFrames) std::fill_n(incomingFrames + done, count - done, int64_t(-1));
          script.preReadLocal = cur + (count - done);
          return;
        }
        std::this_thread::yield();
        if (++guard > 1000000) {
          published = script.prePublishedBlocks.load(std::memory_order_acquire);
          if (published > blockIdx) break;
          preUnderruns_.fetch_add(1, std::memory_order_relaxed);
          std::memset(dst + static_cast<size_t>(done) * 2, 0,
                      static_cast<size_t>(count - done) * 2 * sizeof(float));
          if (sourceFrames) std::fill_n(sourceFrames + done, count - done, int64_t(0));
          if (incomingFrames) std::fill_n(incomingFrames + done, count - done, int64_t(-1));
          script.preReadLocal = cur + (count - done);
          return;
        }
      }
    }
    const auto& slot = script.prebufferWholeScript
        ? script.callbackBlocks[static_cast<size_t>(blockIdx)]
        : script.preBlocks[static_cast<size_t>(blockIdx % PreparedScript::kPreRenderBlocks)];
    const int take = static_cast<int>(
        std::min<int64_t>(count - done, PreparedScript::kRenderChunkFrames - within));
    std::memcpy(dst + static_cast<size_t>(done) * 2,
                slot.pcm.data() + static_cast<size_t>(within) * 2,
                static_cast<size_t>(take) * 2 * sizeof(float));
    if (sourceFrames)
      std::memcpy(sourceFrames + done, slot.sourceFrames.data() + within,
                  static_cast<size_t>(take) * sizeof(int64_t));
    if (incomingFrames)
      std::memcpy(incomingFrames + done, slot.incomingFrames.data() + within,
                  static_cast<size_t>(take) * sizeof(int64_t));
    done += take;
    cur += take;
    script.preReadLocal = cur;
    if (within + take == PreparedScript::kRenderChunkFrames)
      script.preConsumedBlocks.store(blockIdx + 1, std::memory_order_release);
  }
}

void ContinuousEngine::registerSoloTape(const std::shared_ptr<TapeSource>& tape) {
  if (!tape) return;
  std::lock_guard<std::mutex> lock(soloMutex_);
  const TapeSource* raw = tape.get();
  for (const auto& item : soloRegistry_) if (item.first == raw) return;
  if (soloRegistry_.size() >= 128) return;  // unregistered tapes still play via direct fallback
  soloRegistry_.emplace_back(raw, tape);
}

void ContinuousEngine::unregisterSoloTape(const TapeSource* tape) {
  if (!tape) return;
  std::lock_guard<std::mutex> lock(soloMutex_);
  for (int s = 0; s < 2; ++s) {
    if (!soloProd_[s].pinned) continue;
    if (soloProd_[s].pinTape == tape) {
      soloProd_[s].pinned = false;
      soloProd_[s].pinTape = nullptr;
      soloProd_[s].pinPrevTape = nullptr;
    } else if (soloProd_[s].pinPrevTape == tape) {
      // Clear stale pre-command raw pointer so address reuse cannot stall the worker,
      // while preserving the active pin on the still-registered pinTape.
      soloProd_[s].pinPrevTape = nullptr;
    }
  }
  for (auto it = soloRegistry_.begin(); it != soloRegistry_.end(); ++it) {
    if (it->first == tape) { soloRegistry_.erase(it); return; }
  }
}

void ContinuousEngine::retargetSoloProducerLocked(int slot, const TapeSource* tapePtr, int64_t startFrame) {
  auto& prod = soloProd_[slot];
  auto& ring = solo_[slot];
  ++prod.epoch;
  if (prod.epoch == 0) ++prod.epoch;
  prod.tapePtr = tapePtr;
  prod.nextFrame = startFrame;
  prod.epochStart = startFrame;
  prod.lastTarget = startFrame;
  prod.started = true;
  // Base/start/tape first, epoch last (release): a consumer that sees the new
  // epoch also sees the base it must reset its cursor to.
  ring.tape.store(tapePtr, std::memory_order_release);
  ring.epochStart.store(startFrame, std::memory_order_release);
  ring.epochBase.store(prod.seqNext, std::memory_order_release);
  ring.epoch.store(prod.epoch, std::memory_order_release);
}

bool ContinuousEngine::fillSoloBlockLocked(int slot, const TapeSource& tape) {
  auto& prod = soloProd_[slot];
  auto& ring = solo_[slot];
  if (!prod.started) return false;
  const uint64_t consumed = ring.consumed.load(std::memory_order_acquire);
  if (prod.seqNext - consumed >= static_cast<uint64_t>(kSoloBlocks)) return false;  // ring full
  const int64_t cov = tape.decodedFrames();
  const int64_t total = tape.totalFrames();
  if (prod.nextFrame < 0 || prod.nextFrame >= cov || prod.nextFrame >= total) return false;
  const int64_t avail = std::min(cov, total) - prod.nextFrame;
  const int count = static_cast<int>(std::min<int64_t>(kSoloBlockFrames, avail));
  if (count <= 0) return false;
  auto& block = ring.blocks[static_cast<size_t>(prod.seqNext % static_cast<uint64_t>(kSoloBlocks))];
  // Only frames below the acquired watermark are touched (monotonic), so a
  // progressive tape never publishes stale zeros past its decoded edge.
  for (int i = 0; i < count; ++i) {
    bool starved = false;
    tape.readFrame(prod.nextFrame + i, block.pcm[static_cast<size_t>(i) * 2],
                   block.pcm[static_cast<size_t>(i) * 2 + 1], starved);
  }
  block.start = prod.nextFrame;
  block.count = count;
  block.epoch = prod.epoch;
  prod.nextFrame += count;
  ++prod.seqNext;
  ring.published.store(prod.seqNext, std::memory_order_release);
  return true;
}

bool ContinuousEngine::produceSoloBlock(int slot) {
  if (slot < 0 || slot > 1) return false;
  // Before the target: a new engine frame means the target read below is at least as new.
  const int64_t engineFrameNow = publishedFrame_.load(std::memory_order_acquire);
  const int active = publishedActiveDeck_.load(std::memory_order_acquire);
  const TapeSource* targetTape = nullptr;
  int64_t targetFrame = 0;
  if (slot == active) {
    targetTape = publishedActiveTape_.load(std::memory_order_acquire);
    targetFrame = publishedSource_.load(std::memory_order_acquire);
  } else {
    targetTape = publishedStandbyTape_.load(std::memory_order_acquire);
    targetFrame = publishedStandbySource_.load(std::memory_order_acquire);
  }
  if (!targetTape) return false;  // never targeted yet: preserve any primed state
  std::shared_ptr<TapeSource> tape;
  {
    std::lock_guard<std::mutex> lock(soloMutex_);
    for (const auto& item : soloRegistry_) {
      if (item.first == targetTape) { tape = item.second; break; }
    }
    if (!tape) return false;
    auto& prod = soloProd_[slot];
    if (prod.pinned) {
      if (engineFrameNow <= prod.pinEngineFrame) return false;  // nothing rendered since the move or seek
      if (targetTape == prod.pinTape && targetFrame >= prod.pinFrame) {
        prod.pinned = false;  // render thread published the primed target
      } else if (targetTape == prod.pinPrevTape) {
        // Pre-command published target: stall the retarget until apply, but top
        // the primed epoch up toward the standby half-ring in the meantime. The
        // synchronous prime at arm time fills only what the decoded watermark
        // and ring space allow at that instant (possibly nothing); without this
        // the handover starts with exactly that, however long the script runs
        // and however much decoded since. Fill gate still enforces ring-full.
        std::shared_ptr<TapeSource> pinTape;
        for (const auto& item : soloRegistry_) {
          if (item.first == prod.pinTape) { pinTape = item.second; break; }
        }
        if (!pinTape) return false;
        const uint64_t epochBaseSeq = solo_[slot].epochBase.load(std::memory_order_acquire);
        if (prod.seqNext - epochBaseSeq >= static_cast<uint64_t>(kSoloBlocks / 2)) return false;
        return fillSoloBlockLocked(slot, *pinTape);
      } else {
        prod.pinned = false;  // superseded by an unrelated published tape
      }
    }
    if (!prod.started || prod.tapePtr != targetTape || targetFrame < prod.lastTarget ||
        targetFrame > prod.nextFrame + kSoloBlocks * kSoloBlockFrames) {
      retargetSoloProducerLocked(slot, targetTape, targetFrame);
    } else if (targetFrame > prod.nextFrame) {
      prod.nextFrame = targetFrame;  // consumer outran the producer via fallback
      prod.lastTarget = targetFrame;
    } else {
      prod.lastTarget = targetFrame;
    }
    // Standby deck only needs a half-ring pre-fill (~341 ms), leaving room for
    // an immediate synchronous 32-block primeSolo() from armScript() without
    // hitting ring-full before the next renderBlock reclaims old-epoch slots.
    if (slot != active) {
      const uint64_t consumed = solo_[slot].consumed.load(std::memory_order_acquire);
      if (prod.seqNext - consumed >= static_cast<uint64_t>(kSoloBlocks / 2)) return false;
    }
    return fillSoloBlockLocked(slot, *tape);
  }
}

void ContinuousEngine::primeSolo(int slot, const std::shared_ptr<TapeSource>& tape, int64_t startFrame,
                                 bool renderStopped) {
  if (!tape || slot < 0 || slot > 1) return;
  if (!preRenderEnabled_.load(std::memory_order_acquire)) return;
  registerSoloTape(tape);
  std::lock_guard<std::mutex> lock(soloMutex_);
  auto& prod = soloProd_[slot];
  prod.pinned = true;
  prod.pinTape = tape.get();
  prod.pinPrevTape = prod.tapePtr;
  prod.pinFrame = startFrame;
  prod.pinEngineFrame = renderStopped ? publishedFrame_.load(std::memory_order_acquire) : -1;
  retargetSoloProducerLocked(slot, tape.get(), startFrame);
  // Playback parks with this ring full of the old position. Only the consumer frees blocks, so without this
  // the fill below is refused and the first half second after the move is read from the file by the render
  // thread. With that thread joined, dropping them here is what it would do on its next block.
  if (renderStopped) solo_[slot].consumed.store(prod.seqNext, std::memory_order_release);
  const int blocks = renderStopped ? kStoppedPrimeFrames / kSoloBlockFrames : 32;
  for (int i = 0; i < blocks; ++i) {
    if (!fillSoloBlockLocked(slot, *tape)) break;
  }
}

bool ContinuousEngine::consumeSoloFrame(int slot, const TapeSource* tape, int64_t frame, float& outL,
                                        float& outR, bool& starved, bool enabled) {
  if (!tape) { outL = 0.f; outR = 0.f; return false; }
  if (enabled && slot >= 0 && slot <= 1) {
    auto& ring = solo_[slot];
    auto& cons = soloCons_[slot];
    const uint64_t epochPub = ring.epoch.load(std::memory_order_acquire);
    const TapeSource* tapePub = ring.tape.load(std::memory_order_acquire);
    // The ring is only usable while the producer's epoch names this tape;
    // blocks carry no tape id, so a stale-tape epoch must never be read.
    if (tapePub != tape) {
      if (callbackSafe_.load(std::memory_order_relaxed)) callbackMappedReads_.fetch_add(1, std::memory_order_relaxed);
      soloFallbacks_.fetch_add(1, std::memory_order_relaxed);
      return tape->readFrame(frame, outL, outR, starved);
    }
    if (!cons.started || cons.epoch != epochPub || cons.tapePtr != tape) {
      cons.started = true;
      cons.epoch = epochPub;
      cons.tapePtr = tape;
      cons.seq = ring.epochBase.load(std::memory_order_acquire);
      // Discard every unconsumed block of the old epoch in one store; the
      // producer cannot reuse a slot the consumer may still read (its full
      // check is against this counter, and new-epoch seqs start at the base).
      ring.consumed.store(cons.seq, std::memory_order_release);
    }
    const uint64_t published = ring.published.load(std::memory_order_acquire);
    int guard = 0;
    while (cons.seq < published && guard++ <= kSoloBlocks + 1) {
      const auto& block = ring.blocks[static_cast<size_t>(cons.seq % static_cast<uint64_t>(kSoloBlocks))];
      if (block.epoch != cons.epoch) break;
      if (frame < block.start) break;
      if (frame >= block.start + block.count) {
        ++cons.seq;
        ring.consumed.store(cons.seq, std::memory_order_release);
        continue;
      }
      const size_t idx = static_cast<size_t>(frame - block.start) * 2;
      outL = block.pcm[idx];
      outR = block.pcm[idx + 1];
      if (frame - block.start + 1 >= block.count) {
        ++cons.seq;
        ring.consumed.store(cons.seq, std::memory_order_release);
      }
      soloHits_.fetch_add(1, std::memory_order_relaxed);
      return true;
    }
  }
  if (callbackSafe_.load(std::memory_order_relaxed)) callbackMappedReads_.fetch_add(1, std::memory_order_relaxed);
  soloFallbacks_.fetch_add(1, std::memory_order_relaxed);
  return tape->readFrame(frame, outL, outR, starved);
}

void ContinuousEngine::setLimiterCeilingDbtp(float ceilingDbtp) {
  limiter_.setCeilingDbtp(ceilingDbtp);
}

void ContinuousEngine::setTransducerHighPassHz(float hz) {
  if (!std::isfinite(hz) || hz <= 0.f) {
    targetHighPassHz_.store(0.f, std::memory_order_relaxed);
    return;
  }
  targetHighPassHz_.store(
      std::clamp(hz, vc108::TransducerHighPass::kMinHz, vc108::TransducerHighPass::kMaxHz),
      std::memory_order_relaxed);
}

void ContinuousEngine::setTransducerBusTrim(bool monoBass, float presenceDb, float midDipDb,
                                            float highShelfDb) {
  auto sanitize = [](float db) {
    return std::isfinite(db) ? std::clamp(db, -6.f, 6.f) : 0.f;
  };
  targetMonoBass_.store(monoBass ? 1 : 0, std::memory_order_relaxed);
  targetPresenceDb_.store(sanitize(presenceDb), std::memory_order_relaxed);
  targetMidDipDb_.store(sanitize(midDipDb), std::memory_order_relaxed);
  targetHighShelfDb_.store(sanitize(highShelfDb), std::memory_order_relaxed);
}

void ContinuousEngine::loadActiveDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame, float gain,
                                      uint64_t token) {
  auto primeTape = tape;
  auto* resource = retain(std::move(tape), {}, startSourceFrame);
  Command command{Command::ACTIVE, resource, startSourceFrame, gain};
  command.token = token;
  if (resource && !commands_.push(command)) resources_.pop_back();
  else if (resource) {
    prefetchWindow(resource->tape.get(), startSourceFrame,
                   startSourceFrame + int64_t(sampleRate_) * 48);
    // Page the first solo blocks in on this (control) thread, before the
    // render thread can be asked for them.
    primeSolo(publishedActiveDeck_.load(std::memory_order_acquire), primeTape, startSourceFrame);
  }
}

bool ContinuousEngine::loadNextDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame, float gain,
                                    uint64_t token) {
  auto primeTape = tape;
  auto* resource = retain(std::move(tape), {}, startSourceFrame);
  if (!resource) return false;
  Command command{Command::NEXT, resource, startSourceFrame, gain};
  command.token = token;
  if (commands_.push(command)) {
    prefetchWindow(resource->tape.get(), startSourceFrame,
                   startSourceFrame + int64_t(sampleRate_) * 48);
    primeSolo(1 - publishedActiveDeck_.load(std::memory_order_acquire), primeTape, startSourceFrame);
    return true;
  }
  resources_.pop_back(); return false;
}

void ContinuousEngine::emit(EngineEvent ev) {
  if (!events_.push(ev)) lostEvents_.fetch_add(1, std::memory_order_relaxed);
}

bool ContinuousEngine::armScript(std::shared_ptr<PreparedScript> script) {
  if (!script || !script->renderer) return false;
  if (!script->anchorToActiveDeck &&
      (script->horizonEngineFrame <= engineFrame() || script->originEngineFrame < engineFrame())) return false;
  script->nextRenderFrame = script->primedHeadFrames;
  script->chunkReadPos = 0;
  script->chunkValidFrames = 0;
  std::shared_ptr<TapeSource> primeInTape = script->inTape;
  const bool callbackPrepared = callbackSafe_.load(std::memory_order_acquire);
  if (callbackPrepared) {
    if (!preRenderEnabled_.load(std::memory_order_acquire) || preStop_.load(std::memory_order_acquire) ||
        script->primedHeadFrames > script->handoverMixFrame + joinFadeFrames_) return false;
    const int64_t limit = script->handoverMixFrame + joinFadeFrames_ + PreparedScript::kRenderChunkFrames;
    script->prebufferWholeScript = true;
    script->callbackBlocks.resize(static_cast<size_t>((limit + PreparedScript::kRenderChunkFrames - 1) /
                                                     PreparedScript::kRenderChunkFrames) + 1);
    callbackCachedBytes_.store(script->callbackBlocks.size() * sizeof(PreparedScript::PreRenderBlock),
                               std::memory_order_release);
  }
  // Arm-time reset before the worker can see the script: the worker then
  // pre-renders local blocks ahead of originEngineFrame from this moment,
  // so the first running block is already buffered when the origin arrives.
  resetPreRender(*script);
  PreparedScript* rawScript = script.get();
  if (callbackPrepared) {
    // Prototype admission: finish every transition block off the render thread before publishing ARM.
    attachPreRender(rawScript);
    if (!waitForCallbackPrebuffer(rawScript)) {
      rawScript->preCancelled.store(true, std::memory_order_release);
      detachPreRender(rawScript);
      return false;
    }
  }
  const int64_t handoverInFrame = std::max<int64_t>(0, script->handoverInSourceFrame);
  auto* resource = retain({}, std::move(script));
  if (!resource) return false;
  if (commands_.push({Command::ARM, resource})) {
    if (!callbackPrepared) attachPreRender(rawScript);
    if (primeInTape) {
      prefetchWindow(primeInTape.get(), handoverInFrame,
                     handoverInFrame + int64_t(sampleRate_) * 48);
      // Register and prime the script's incoming tape on the control thread so
      // post-handover solo playback hits the off-audio pre-reader ring immediately.
      primeSolo(1 - publishedActiveDeck_.load(std::memory_order_acquire), primeInTape,
                handoverInFrame);
    }
    return true;
  }
  resources_.pop_back();
  return false;
}

bool ContinuousEngine::withdrawScript(int64_t generation, bool clearNext) {
  return commands_.push({Command::WITHDRAW, nullptr, generation, 1.f, clearNext});
}

bool ContinuousEngine::armFallbackFade(int64_t generation, int64_t startSourceFrame, int64_t lengthFrames) {
  if (startSourceFrame < 0 || lengthFrames <= 0) return false;
  Command command{Command::FALLBACK, nullptr, startSourceFrame, 1.f, false};
  command.length = lengthFrames;
  command.generation = generation;
  return commands_.push(command);
}

void ContinuousEngine::clearFallback(bool restoreStandby) {
  if (restoreStandby && fallbackRunning_) {
    // The standby deck had started under the fade: put it back where the join would have begun it.
    auto& standby = decks_[1 - activeDeck_];
    if (standby.tape) standby.sourceFrame = fallbackInStart_;
  }
  fallbackStart_ = -1; fallbackLength_ = 0; fallbackRunning_ = false;
}

bool ContinuousEngine::moveTo(std::shared_ptr<TapeSource> tape, int64_t frame, float gain, uint64_t token) {
  auto primeTape = tape;
  auto* resource = retain(std::move(tape), {}, frame);
  if (!resource) return false;
  Command command{Command::MOVE, resource, frame, gain};
  command.token = token;
  if (commands_.push(command)) {
    prefetchWindow(resource->tape.get(), frame, frame + int64_t(sampleRate_) * 48);
    primeSolo(0, primeTape, frame, true);
    return true;
  }
  resources_.pop_back();
  return false;
}

bool ContinuousEngine::seekActiveDeck(int64_t sourceFrame, float gain) {
  if (!commands_.push({Command::SEEK_ACTIVE, nullptr, sourceFrame, gain, false})) return false;
  controlSeekFrame_ = std::max<int64_t>(0, sourceFrame);
  controlSeekEngineFrame_ = engineFrame();
  // Control thread: queue the seek neighbourhood now (backward jumps included).
  // publishedActiveTape_ is a raw pointer published by the render thread; it
  // may name a tape this thread already freed via collectRetired() (the next
  // block has not published its replacement yet). Only dereference it when a
  // live resource still owns that tape — resources_ is control-thread-owned
  // and erasure happens on this thread, so a match keeps the tape alive for
  // the prefetch. No match just skips the optimization (collectRetired's
  // rolling prefetch follows the published source frame after the seek).
  const TapeSource* active = publishedActiveTape_.load(std::memory_order_acquire);
  std::shared_ptr<TapeSource> activeOwner;
  if (active) {
    for (const auto& item : resources_) {
      if (item->tape.get() == active) { activeOwner = item->tape; break; }
      if (item->script && item->script->inTape.get() == active) {
        activeOwner = item->script->inTape;
        break;
      }
    }
  }
  if (activeOwner) {
    prefetchWindow(active, sourceFrame, sourceFrame + int64_t(sampleRate_) * 48);
    primeSolo(publishedActiveDeck_.load(std::memory_order_acquire), activeOwner,
              std::max<int64_t>(0, sourceFrame), true);
  }
  return true;
}

ContinuousEngine::~ContinuousEngine() {
  // Join the pre-render worker before any member (scripts included) dies.
  stopPreRenderWorker();
}

ContinuousEngine::Resource* ContinuousEngine::retain(std::shared_ptr<TapeSource> tape,
                                                    std::shared_ptr<PreparedScript> script,
                                                    int64_t controlStartFrame) {
  collectRetired();
  if (resources_.size() >= 64) return nullptr;
  auto resource = std::make_unique<Resource>();
  resource->tape = std::move(tape); resource->script = std::move(script);
  resource->controlStartFrame = controlStartFrame;
  resource->controlLoadEngineFrame = engineFrame();
  auto* raw = resource.get();
  resources_.push_back(std::move(resource));
  return raw;
}

void ContinuousEngine::collectRetired() {
  Resource* resource;
  while (retired_.pop(resource)) {
    const auto found = std::find_if(resources_.begin(), resources_.end(),
        [resource](const auto& item) { return item.get() == resource; });
    if (found != resources_.end()) {
      // Quiesce the pre-render worker before the script's memory is released.
      if ((*found)->script) detachPreRender((*found)->script.get());
      // Record tapes owned by this retiring Resource before erasing it.
      const TapeSource* retiringTape = (*found)->tape.get();
      const TapeSource* retiringScriptIn =
          (*found)->script ? (*found)->script->inTape.get() : nullptr;
      resources_.erase(found);
      // Unregister a tape from the solo pre-reader only after its last live
      // owner in resources_ retires (a deck Resource and a script Resource may
      // share the same TapeSource, and the active deck inherits script->inTape).
      auto stillOwned = [this](const TapeSource* raw) {
        if (!raw) return true;
        for (const auto& item : resources_) {
          if (item->tape.get() == raw) return true;
          if (item->script && item->script->inTape.get() == raw) return true;
        }
        return false;
      };
      if (retiringTape && !stillOwned(retiringTape)) unregisterSoloTape(retiringTape);
      if (retiringScriptIn && retiringScriptIn != retiringTape && !stillOwned(retiringScriptIn)) {
        unregisterSoloTape(retiringScriptIn);
      }
    }
  }
  // Rolling readahead, control thread only (never the audio thread): the
  // active tape follows the render thread's published source frame, standby
  // tapes stay queued from their load frame, and script windows are topped
  // up if pages were evicted since prepare time. prefetch()'s watermark
  // makes steady-state calls no-ops (no syscall) until playback crosses
  // the queued window's half-way point.
  const TapeSource* active = publishedActiveTape_.load(std::memory_order_acquire);
  const int64_t publishedSource = publishedSource_.load(std::memory_order_acquire);
  // A script window is several prefetch() windows long, so the watermark does not hold it back: once a second.
  const auto now = std::chrono::steady_clock::now();
  const bool topUpScripts = now >= nextScriptTopUp_;
  if (topUpScripts) nextScriptTopUp_ = now + std::chrono::seconds(1);
  for (const auto& item : resources_) {
    if (item->tape) {
      if (item->tape.get() == active)
        item->tape->prefetch(publishedSource, int64_t(sampleRate_) * 8);
      else if (item->controlStartFrame >= 0)
        item->tape->prefetch(item->controlStartFrame, int64_t(sampleRate_) * 8);
    }
    if (item->script) {
      if (item->script->inTape && item->script->inTape.get() == active) {
        item->script->inTape->prefetch(publishedSource, int64_t(sampleRate_) * 8);
      } else if (topUpScripts) {
        prefetchWindow(item->script->outTape.get(), item->script->outStartSourceFrame,
                       item->script->outEndSourceFrame);
        prefetchWindow(item->script->inTape.get(), item->script->inStartSourceFrame,
                       item->script->handoverInSourceFrame);
      }
    }
  }
}

std::vector<ContinuousEngine::FrameRange> ContinuousEngine::tapeKeepWindows(TapeSource::FileKey file) const {
  std::vector<FrameRange> keep;
  const int64_t rate = sampleRate_;
  const auto add = [&](int64_t from, int64_t to) {
    keep.emplace_back(from - kKeepBehindSec * rate, to + kKeepAheadSec * rate);
  };
  // resources_, not the decks: it also holds what is queued for a render thread parked on a full ring.
  const TapeSource* active = publishedActiveTape_.load(std::memory_order_acquire);
  const TapeSource* standby = publishedStandbyTape_.load(std::memory_order_acquire);
  const int64_t source = publishedSource_.load(std::memory_order_acquire);
  const int64_t standbySource = publishedStandbySource_.load(std::memory_order_acquire);
  const int64_t now = engineFrame();
  const auto addPlayheads = [&](const TapeSource* tape) {
    if (tape == active) {
      add(source, source);
      if (controlSeekFrame_ >= 0 && now < controlSeekEngineFrame_ + rate) add(controlSeekFrame_, controlSeekFrame_);
    }
    if (tape == standby) add(standbySource, standbySource);
  };
  for (const auto& item : resources_) {
    if (item->tape && item->tape->fileKey() == file) {
      const auto* tape = item->tape.get();
      addPlayheads(tape);
      // A load may not have been applied, or its first block not rendered, yet.
      if (item->controlStartFrame >= 0 && (tape != active || now < item->controlLoadEngineFrame + rate))
        add(item->controlStartFrame, item->controlStartFrame);
    }
    if (const auto* script = item->script.get()) {
      const bool in = script->inTape && script->inTape->fileKey() == file;
      const bool out = script->outTape && script->outTape->fileKey() == file;
      if (in) addPlayheads(script->inTape.get());
      // Its deck keeps the script alive for as long as B plays. A second past the handover, join fade
      // included, nothing renders the script again and only B's playhead counts.
      if (script->inTape && script->inTape.get() == active && source >= script->handoverInSourceFrame + rate)
        continue;
      if (out) add(std::min(script->outRegionStart, script->outStartSourceFrame),
                   std::max(script->outRegionEnd, script->outEndSourceFrame));
      if (in) add(std::min(script->inRegionStart, script->inStartSourceFrame),
                  std::max(script->inRegionEnd, script->handoverInSourceFrame));
    }
  }
  std::sort(keep.begin(), keep.end());
  return keep;
}

std::map<TapeSource::FileKey, std::vector<const TapeSource*>> ContinuousEngine::liveTapes() const {
  // resources_ owns them all and only the control thread erases from it, so none can be unmapped during a step.
  std::map<TapeSource::FileKey, std::vector<const TapeSource*>> files;
  const auto addTape = [&files](const std::shared_ptr<TapeSource>& tape) {
    if (tape && tape->fileKey() != TapeSource::FileKey{0, 0}) files[tape->fileKey()].push_back(tape.get());
  };
  for (const auto& item : resources_) {
    addTape(item->tape);
    if (item->script) { addTape(item->script->outTape); addTape(item->script->inTape); }
  }
  return files;
}

bool ContinuousEngine::releaseTapeRange(TapeSource::FileKey file, const std::vector<const TapeSource*>& mappings,
                                        int64_t from, int64_t to) const {
  const auto* tape = mappings.front();
  tape->syncPages(from, to);
  // The write-back can take long enough for playback to have resumed and moved: ask again.
  // Newer kernels cache a file in blocks of many pages and evict only whole ones. The block across the previous
  // step's end stayed then: reach back over it, but never into a window that is kept.
  int64_t evictFrom = from - kIdleReleaseFrames;
  for (const auto& window : tapeKeepWindows(file)) {
    if (window.first < to && window.second > from) return false;
    if (window.second <= from) evictFrom = std::max(evictFrom, window.second);
  }
  // All mappings first. A page still mapped by the other deck of the same song would survive the eviction.
  for (const auto* mapping : mappings) mapping->unmapPages(from, to);
  tape->evictPages(evictFrom, to);
  return true;
}

int64_t ContinuousEngine::releasePlayedTapePages() {
  // By pointer against resources_ only: the render thread may have moved on since it published this.
  const TapeSource* active = publishedActiveTape_.load(std::memory_order_acquire);
  const int64_t source = publishedSource_.load(std::memory_order_acquire);
  TapeSource::FileKey file{0, 0};
  for (const auto& item : resources_) {
    if (item->tape && item->tape.get() == active) { file = active->fileKey(); break; }
    if (item->script && item->script->inTape && item->script->inTape.get() == active) {
      file = active->fileKey();
      break;
    }
  }
  if (file == TapeSource::FileKey{0, 0}) return 0;
  if (file != playedReleaseFile_) { playedReleaseFile_ = file; playedReleaseFrame_ = 0; }
  // Sought back: what plays again from here is resident again.
  playedReleaseFrame_ = std::min(playedReleaseFrame_, std::max<int64_t>(0, source));
  const int64_t end = source - int64_t(kPlayedBehindSec) * sampleRate_;
  if (end - playedReleaseFrame_ < kIdleReleaseFrames) return releaseMixedOutTapePages(active, source);
  int64_t from = playedReleaseFrame_, to = std::min(end, from + kIdleReleaseFrames);
  for (const auto& window : tapeKeepWindows(file)) {
    if (window.second <= from) continue;
    if (window.first > from) { to = std::min(to, window.first); break; }
    from = window.second;
  }
  // A mix still needs this part. Look at it again on a later call, when the mix may be over.
  if (from >= to) return 0;
  const auto files = liveTapes();
  const auto mappings = files.find(file);
  if (mappings == files.end() || !releaseTapeRange(file, mappings->second, from, to)) return 0;
  playedReleaseFrame_ = to;
  return (to - from) * 8;
}

int64_t ContinuousEngine::releaseMixedOutTapePages(const TapeSource* active, int64_t source) {
  for (const auto& item : resources_) {
    const auto* script = item->script.get();
    if (!script || !script->outTape || !script->inTape || script->inTape.get() != active ||
        source < script->handoverInSourceFrame + sampleRate_) continue;
    const auto file = script->outTape->fileKey();
    if (file == TapeSource::FileKey{0, 0} || file == active->fileKey()) continue;
    // A new mix out of this song starts the walk again: the replay faulted its pages back in.
    if (file != mixedOutFile_ || script != mixedOutScript_ || script->generation != mixedOutGeneration_) {
      mixedOutFile_ = file; mixedOutFrame_ = 0; mixedOutScript_ = script;
      mixedOutGeneration_ = script->generation;
    }
    const int64_t end = std::min(script->outTape->decodedFrames(), script->outTape->totalFrames());
    // Any window means a deck or a mix has the song again. The engine keeps those pages; the walk
    // restarts from zero once they are gone, because loading that reader faulted pages back in
    // behind the cursor.
    if (!tapeKeepWindows(file).empty()) { mixedOutFrame_ = 0; continue; }
    if (mixedOutFrame_ >= end) continue;
    const auto files = liveTapes();
    const auto mappings = files.find(file);
    const int64_t from = mixedOutFrame_, to = std::min(end, from + kIdleReleaseFrames);
    if (mappings == files.end() || !releaseTapeRange(file, mappings->second, from, to)) return 0;
    mixedOutFrame_ = to;
    return (to - from) * 8;
  }
  return 0;
}

int64_t ContinuousEngine::releaseIdleTapePages(bool restart) {
  if (restart) {
    idleReleaseFile_ = {0, 0};
    idleReleaseFrame_ = 0;
  }
  collectRetired();
  const auto files = liveTapes();
  for (auto file = files.lower_bound(idleReleaseFile_); file != files.end(); ++file) {
    if (file->first != idleReleaseFile_) { idleReleaseFile_ = file->first; idleReleaseFrame_ = 0; }
    const auto* tape = file->second.front();
    const int64_t end = std::min(tape->decodedFrames(), tape->totalFrames());
    int64_t from = idleReleaseFrame_, to = end;
    for (const auto& window : tapeKeepWindows(file->first)) {
      if (window.second <= from) continue;
      if (window.first > from) { to = std::min(to, window.first); break; }
      from = window.second;
    }
    if (from >= end) continue;
    to = std::min(to, from + kIdleReleaseFrames);
    if (!releaseTapeRange(file->first, file->second, from, to)) return 0;
    idleReleaseFrame_ = to;
    return (to - from) * 8;
  }
  idleReleaseFile_ = {0, 0};
  idleReleaseFrame_ = 0;
  // The read-ahead windows were forgotten above: ask for them again now, while still paused.
  nextScriptTopUp_ = {};
  collectRetired();
  return -1;
}

void ContinuousEngine::release(Resource* resource) {
  if (resource && --resource->readers == 0) {
    // At most 64 resources can exist, so this 128-slot retirement ring cannot fill.
    retired_.push(resource);
  }
}

float ContinuousEngine::soloGain(DeckSlot& d, int64_t frame) {
  if (!d.glide) return d.gain;
  const int64_t into = frame - d.glideStart;
  if (into <= 0) return d.gain;
  if (into >= d.glideLen) { d.glide = false; d.gain = d.glideTo; return d.gain; }
  const double position = double(into) / double(d.glideLen);
  const double eased = position * position * (3.0 - 2.0 * position);
  d.gain = float(d.glideFrom + (d.glideTo - d.glideFrom) * eased);
  return d.gain;
}

void ContinuousEngine::clearDeck(DeckSlot& deck) {
  release(deck.owner);
  deck = {};
}

void ContinuousEngine::applyCommands() {
  // Retired scripts stop pre-rendering immediately (lock-free store; the
  // control thread still quiesces the worker before freeing the script).
  auto cancelPreRender = [](PreparedScript* script) {
    if (script) script->preCancelled.store(true, std::memory_order_release);
  };
  Command command;
  while (commands_.pop(command)) {
    if (command.kind == Command::MOVE) {
      // Discard only delayed PCM on a transport discontinuity. Preserve gain history;
      // unlike prepare(), processing zeroes requires no allocation.
      for (int i = 0; i < limiter_.latencyFrames(); ++i) limiter_.process(transducerHpf_.process({}));
      clearDeck(decks_[0]); clearDeck(decks_[1]); activeDeck_ = 0;
      cancelPreRender(armedScript_); cancelPreRender(runningScript_); cancelPreRender(fadingOutScript_);
      release(armedOwner_); armedOwner_ = nullptr; armedScript_ = nullptr;
      release(runningOwner_); runningOwner_ = nullptr; runningScript_ = nullptr;
      release(fadingOwner_); fadingOwner_ = nullptr; fadingOutScript_ = nullptr;
      postScriptFadeRemaining_ = 0; scriptCommitted_ = false;
      clearFallback(false);
      decks_[0].owner = command.resource; decks_[0].tape = command.resource->tape.get();
      decks_[0].sourceFrame = command.frame; decks_[0].gain = command.gain; decks_[0].token = command.token;
      finished_ = false;
      starvedReported_ = false;
      bufferedSilence_.store(0);
      continue;
    }
    if (command.kind == Command::SEEK_ACTIVE) {
      for (int i = 0; i < limiter_.latencyFrames(); ++i) limiter_.process(transducerHpf_.process({}));
      // A seek re-plans from the new position; a fade already sounding goes with the old one.
      clearFallback(true);
      cancelPreRender(runningScript_); cancelPreRender(fadingOutScript_);
      release(runningOwner_); runningOwner_ = nullptr; runningScript_ = nullptr;
      release(fadingOwner_); fadingOwner_ = nullptr; fadingOutScript_ = nullptr;
      postScriptFadeRemaining_ = 0; scriptCommitted_ = false;
      auto& cur = decks_[activeDeck_];
      if (cur.tape) {
        const int64_t maxFrame = std::max<int64_t>(0, cur.tape->totalFrames());
        cur.sourceFrame = std::clamp<int64_t>(command.frame, 0, maxFrame);
      } else {
        cur.sourceFrame = std::max<int64_t>(0, command.frame);
      }
      cur.gain = command.gain;
      cur.glide = false;
      finished_ = false;
      starvedReported_ = false;
      bufferedSilence_.store(0);
      if (armedScript_) {
        const int64_t newOrigin = engineFrame_ + (armedScript_->outStartSourceFrame - cur.sourceFrame);
        const int64_t newHorizon = newOrigin - sampleRate_ * 35 / 100;
        // The same late gate as a fresh arm (ARM's past_horizon) and the planner's 0.1 s seek-cancel guard:
        // a mix the seek would leave less than 0.1 s from its start, or already past its commit horizon,
        // is withdrawn whole rather than squeezed in or started half-prepared.
        if (newOrigin - engineFrame_ >= sampleRate_ / 10 && newHorizon > engineFrame_) {
          armedScript_->originEngineFrame = newOrigin;
          armedScript_->horizonEngineFrame = newHorizon;
          armedScript_->endEngineFrame = newOrigin + armedScript_->handoverMixFrame;
          // The script's moments moved with it; the player reads them from [LiveMix], not an event.
        } else {
          cancelPreRender(armedScript_);
          armedScript_ = nullptr; release(armedOwner_); armedOwner_ = nullptr;
        }
      }
      continue;
    }
    if (command.kind == Command::NEXT && fallbackRunning_) {
      // B is already sounding under the safety-net fade. Swapping the tape under it would cut to another
      // song mid-fade: the fade finishes into the B it began with and the boundary event names it.
      release(command.resource);
      continue;
    }
    if (command.kind == Command::ACTIVE || command.kind == Command::NEXT) {
      auto& deck = decks_[command.kind == Command::ACTIVE ? activeDeck_ : 1 - activeDeck_];
      // A new deck is a new pair: whatever fade was set up for the old one no longer applies.
      clearFallback(false);
      clearDeck(deck);
      deck.owner = command.resource;
      deck.tape = command.resource->tape.get();
      deck.sourceFrame = command.frame; deck.gain = command.gain; deck.token = command.token;
      finished_ = false;
    } else if (command.kind == Command::FALLBACK) {
      const auto& cur = decks_[activeDeck_];
      const auto& standby = decks_[1 - activeDeck_];
      const char* refused = !cur.tape || !standby.tape ? "no_standby"
          : runningScript_ ? "script_running"
          : fallbackRunning_ ? "already_fading"
          : command.frame <= cur.sourceFrame ? "past_start" : nullptr;
      EngineEvent event{refused ? EngineEvent::Type::FALLBACK_REFUSED : EngineEvent::Type::FALLBACK_ARMED,
          engineFrame_, command.generation, "", tapeId(cur.tape), tapeId(standby.tape), refused ? refused : "", false, {}};
      event.origin = command.frame; event.horizon = command.length;
      event.inSourceFrame = standby.sourceFrame;
      // The engine frame the fade starts on: a solo deck advances one source frame per engine frame.
      event.firstAudibleChange = refused ? 0 : engineFrame_ + (command.frame - cur.sourceFrame);
      if (!refused) {
        fallbackStart_ = command.frame; fallbackLength_ = command.length;
        fallbackGeneration_ = command.generation; fallbackRunning_ = false;
      }
      emit(event);
    } else if (command.kind == Command::WITHDRAW) {
      // A fade that has begun is heard, like a running script: it is never withdrawn, and its standby
      // deck is never taken from under it (clearing that deck here crashed the render thread).
      if (fallbackRunning_) continue;
      if (fallbackStart_ >= 0 && fallbackGeneration_ <= command.frame) clearFallback(false);
      if (!runningScript_ && !scriptCommitted_ && (!armedScript_ ||
          (armedScript_->generation <= command.frame && engineFrame_ < armedScript_->horizonEngineFrame))) {
        cancelPreRender(armedScript_);
        armedScript_ = nullptr; release(armedOwner_); armedOwner_ = nullptr;
        if (command.clearNext) clearDeck(decks_[1 - activeDeck_]);
      }
    } else {
      auto* script = command.resource->script.get();
      if (script->anchorToActiveDeck && sameDeck(decks_[activeDeck_], script->outToken, tapeId(script->outTape.get())) &&
          !runningScript_) {
        const int64_t liveOrigin = engineFrame_ + (script->outStartSourceFrame - decks_[activeDeck_].sourceFrame);
        script->originEngineFrame = liveOrigin;
        script->horizonEngineFrame = liveOrigin - sampleRate_ * 35 / 100;
        script->endEngineFrame = liveOrigin + script->handoverMixFrame;
      }
      const char* refused = !sameDeck(decks_[activeDeck_], script->outToken, tapeId(script->outTape.get()))
          ? "out_changed" : runningScript_ || (armedScript_ && scriptCommitted_) ? "already_committed"
          : fallbackRunning_ ? "fallback_fading"
          : script->horizonEngineFrame <= engineFrame_ || script->originEngineFrame < engineFrame_ ? "past_horizon" : nullptr;
      if (refused) {
        emit({EngineEvent::Type::SWAP_REFUSED, engineFrame_, script->generation, script->scriptId,
              tapeId(script->outTape.get()), tapeId(script->inTape.get()), refused, false, {}});
        cancelPreRender(script);
        release(command.resource);
      } else {
        cancelPreRender(armedScript_);
        release(armedOwner_); armedOwner_ = command.resource; armedScript_ = script;
        scriptCommitted_ = false;
        EngineEvent event{EngineEvent::Type::SCRIPT_ARMED, engineFrame_, script->generation, script->scriptId,
              tapeId(script->outTape.get()), tapeId(script->inTape.get()), "", false, {}};
        event.inSourceFrame = script->inStartSourceFrame;
        event.origin = script->originEngineFrame; event.horizon = script->horizonEngineFrame;
        event.firstAudibleChange = script->originEngineFrame;
        emit(event);
        EngineEvent moments{EngineEvent::Type::SCRIPT_TIMELINE, engineFrame_, script->generation, script->scriptId,
              tapeId(script->outTape.get()), tapeId(script->inTape.get()), "", false, {}};
        moments.origin = script->originEngineFrame;
        moments.horizon = script->handoverMixFrame;
        moments.timeline = script->timeline;
        emit(moments);
      }
    }
  }
  publishLiveMix();
}

std::shared_ptr<PreparedScript> prepareContinuousScript(std::unique_ptr<Renderer> renderer,
    const std::string& id, int64_t generation, int64_t origin, double handoverSec,
    double handoverTrackSec, std::shared_ptr<TapeSource> out, std::shared_ptr<TapeSource> in,
    std::string& error, float outGain, float inGain) {
  if (!renderer || !out || !in || !renderer->setExternalLimiter(true)) {
    error = "continuous renderer requires the club bus and two tapes"; return {};
  }
  const int rate = out->sampleRate();
  if (rate != in->sampleRate() || rate <= 0 || !std::isfinite(handoverSec) || handoverSec <= 0 ||
      !std::isfinite(handoverTrackSec) || handoverTrackSec < 0) {
    error = "invalid continuous renderer timing"; return {};
  }
  auto script = std::make_shared<PreparedScript>();
  script->outGain = outGain;
  script->inGain = inGain;
  script->scriptId = id; script->generation = generation; script->originEngineFrame = origin;
  script->horizonEngineFrame = origin - rate * 35 / 100;
  script->handoverMixFrame = int64_t(std::llround(handoverSec * rate));
  script->endEngineFrame = origin + script->handoverMixFrame;
  script->handoverInSourceFrame = int64_t(std::llround(handoverTrackSec * rate));
  for (int index = 0; index < 2; ++index) {
    auto& deck = renderer->deck(index);
    const auto& tape = index == 0 ? out : in;
    const int64_t start = int64_t(std::llround(deck.regionStart * rate));
    if (deck.knotTimes.size() < 2 || deck.knotPositions.size() != deck.knotTimes.size()) {
      error = "missing continuous deck knots"; return {};
    }
    if (!deck.frames() || start < 0 || start + int64_t(deck.frames()) > tape->decodedFrames()) {
      error = "uncovered tape span"; return {};
    }
    if (!deck.tapeStereo)
      deck.bindTape(tape->data() + start * 2, int64_t(deck.frames()));
    deck.fadeOutAt = -1;  // This fade belongs to the old two-player splice, not to the script.
    bool stretched = false;
    for (size_t k = 1; k < deck.knotTimes.size(); ++k) {
      const double dt = deck.knotTimes[k] - deck.knotTimes[k - 1];
      const double dp = deck.knotPositions[k] - deck.knotPositions[k - 1];
      if (dt > 1. && std::abs(dp / dt - 1.) > 1.e-4) stretched = true;
    }
    (index == 0 ? script->outRegionStart : script->inRegionStart) = start;
    (index == 0 ? script->outRegionEnd : script->inRegionEnd) = start + int64_t(deck.frames());
    if (index == 0) {
      script->outStartSourceFrame = start + int64_t(std::llround(deck.knotPositions.front()));
      script->outEndSourceFrame = start + int64_t(std::llround(deck.knotPositions.back()));
      script->outUsesStretch = stretched;
    } else {
      script->inStartSourceFrame = start + int64_t(std::llround(deck.knotPositions.front()));
      script->inUsesStretch = stretched;
      script->inDeckEndGain = renderer->matchedIncomingGain(handoverSec);
    }
  }
  std::array<float, PreparedScript::kRenderChunkFrames * 2> prime{};
  for (int64_t frame = renderer->firstFrame(); frame < 0; frame += PreparedScript::kRenderChunkFrames) {
    renderer->render(frame, prime.data(), PreparedScript::kRenderChunkFrames);
    if (frame + PreparedScript::kRenderChunkFrames > 0) {
      script->primedHeadFrames = int(frame + PreparedScript::kRenderChunkFrames);
      script->primedHead.assign(prime.begin() + int(-frame) * 2,
                                prime.begin() + PreparedScript::kRenderChunkFrames * 2);
    }
  }
  script->timeline = readScriptTimeline(*renderer, script->handoverMixFrame, rate);
  script->idHash = scriptIdHash(script->scriptId);
  script->outTape = std::move(out); script->inTape = std::move(in); script->renderer = std::move(renderer);
  // Primed-head positions + first-in/terminal metadata now (worker thread),
  // so the audio thread never reads the renderer's decks during playback.
  fillPrimedMeta(*script);
  // Worker thread (never the audio thread): page in the whole transition
  // window now so deck reads during playback fault on resident pages.
  // collectRetired() tops this up from the control thread while armed.
  prefetchWindow(script->outTape.get(), script->outStartSourceFrame, script->outEndSourceFrame);
  prefetchWindow(script->inTape.get(), script->inStartSourceFrame, script->handoverInSourceFrame);
  return script;
}

namespace {
// Who the ear follows on a deck at [time], without its loudness-matching level: its fader, the share of the
// spectrum its high-/low-pass and filter knob leave open (on a log-frequency axis, 20 Hz..20 kHz), the mean
// power of its four LR4 bands on a club bus with band lanes, and, with stems on, the RMS of its four stem
// gains. A deck whose fader is open but whose lows are cut, or whose vocals and drums are muted, is less
// present than the fader says; two decks left open and unfiltered are equally present.
float deckOwnership(const Deck& deck, double time) {
  if (time >= deck.stopAt) return 0.f;
  const float fader = deck.gain.empty() ? 1.f : deck.gain.at(time);
  float bands = 1.f;
  if (deck.dynamicLr4) {
    float power = 0.f;
    for (const auto& band : deck.lr4Gain) {
      const float g = band.empty() ? 1.f : band.clubGainAt(time);
      power += g * g;
    }
    bands = std::sqrt(power / float(deck.lr4Gain.size()));
  }
  float highPass = deck.highPassHz.empty() ? 0.f : deck.highPassHz.at(time);
  float lowPass = deck.lowPassHz.empty() ? 20000.f : deck.lowPassHz.at(time);
  if (!deck.v2.filterKnob.empty()) {
    float knobHigh = 0.f, knobLow = 20000.f, qBoost = 1.f;
    v2::djmKnob(deck.v2.filterKnob.at(time), knobHigh, knobLow, qBoost);
    highPass = std::max(highPass, knobHigh);
    lowPass = std::min(lowPass, knobLow);
  }
  constexpr float kLow = 20.f, kHigh = 20000.f;
  highPass = std::isfinite(highPass) ? std::clamp(highPass, kLow, kHigh) : kLow;
  lowPass = std::isfinite(lowPass) ? std::clamp(lowPass, kLow, kHigh) : kHigh;
  const float pass = lowPass > highPass ? std::log(lowPass / highPass) / std::log(kHigh / kLow) : 0.f;
  float stems = 1.f;
  if (deck.v2.stemsOn) {
    float power = 0.f;
    for (const auto& lane : deck.v2.stemGain) {
      const float g = lane.empty() ? 1.f : std::clamp(lane.at(time), 0.f, 1.f);
      power += g * g;
    }
    stems = std::sqrt(power / 4.f);
  }
  return std::max(0.f, fader) * bands * pass * stems;
}
}  // namespace

ScriptTimeline readScriptTimeline(const Renderer& renderer, int64_t handoverMixFrame, int sampleRate) {
  ScriptTimeline timeline;
  if (sampleRate <= 0 || handoverMixFrame <= 0) return timeline;
  const auto& out = renderer.deck(0);
  const auto& in = renderer.deck(1);
  const int64_t step = std::max<int64_t>(1, sampleRate / 200);  // 5 ms
  for (int64_t frame = 0; frame <= handoverMixFrame; frame += step) {
    const double time = double(frame) / sampleRate;
    const float ownA = deckOwnership(out, time), ownB = deckOwnership(in, time);
    const float a = ownA * out.level, b = ownB * in.level;
    if (timeline.firstIn < 0 && b > 1.e-4f) timeline.firstIn = frame;
    // B takes the room when it is at least as present as A (levels included) and has actually overtaken it
    // (levels aside). Two open, unfiltered faders (a natural fade-out that decays in A's own audio) tie
    // forever: B did not take over at its first sample, only at the handover below.
    if (timeline.firstIn >= 0 && timeline.takeover < 0 && b > 1.e-4f && b >= a && ownB > ownA + 1.e-4f) {
      timeline.takeover = frame;
      timeline.takeoverInSource = int64_t(std::llround(
          in.trackSecondsAt(in.playbackPosition(double(frame)), sampleRate) * sampleRate));
    }
    if (timeline.takeover >= 0 && a < 1.e-3f) { timeline.outSilent = frame; break; }
  }
  // A script whose A never drops below B hands over at its end: that is where B takes the room.
  if (timeline.takeover < 0) {
    timeline.takeover = handoverMixFrame;
    timeline.takeoverInSource = int64_t(std::llround(
        in.trackSecondsAt(in.playbackPosition(double(handoverMixFrame)), sampleRate) * sampleRate));
  }
  if (timeline.outSilent < 0) timeline.outSilent = handoverMixFrame;
  return timeline;
}

namespace {

void renderFromPreparedScript(PreparedScript& s, int64_t localFrame, float* dst, int count) {
  int done = 0;
  int64_t cur = localFrame;
  while (done < count) {
    if (cur < s.primedHeadFrames) {
      const int take = std::min(count - done, static_cast<int>(s.primedHeadFrames - cur));
      std::memcpy(dst + static_cast<size_t>(done) * 2,
                  s.primedHead.data() + static_cast<size_t>(cur) * 2,
                  static_cast<size_t>(take) * 2 * sizeof(float));
      done += take;
      cur += take;
      continue;
    }
    if (s.chunkReadPos >= s.chunkValidFrames) {
      // No readahead here: madvise must never run on the audio thread. The
      // script's tape windows were paged in at prepare time (worker thread)
      // and are topped up by collectRetired() on the control thread.
      s.renderer->render(s.nextRenderFrame, s.chunkBuf.data(), PreparedScript::kRenderChunkFrames);
      s.nextRenderFrame += PreparedScript::kRenderChunkFrames;
      s.chunkReadPos = 0;
      s.chunkValidFrames = PreparedScript::kRenderChunkFrames;
    }
    const int avail = s.chunkValidFrames - s.chunkReadPos;
    const int take = std::min(count - done, avail);
    std::memcpy(dst + static_cast<size_t>(done) * 2,
                s.chunkBuf.data() + static_cast<size_t>(s.chunkReadPos) * 2,
                static_cast<size_t>(take) * 2 * sizeof(float));
    s.chunkReadPos += take;
    done += take;
    cur += take;
  }
}

}  // namespace

bool ContinuousEngine::renderBlock(float* outInterleaved, int frames, float* preLimiterInterleaved,
                                  int64_t* sourceFrames, int64_t* incomingFrames) {
  if (frames <= 0 || outInterleaved == nullptr) return !finished_;
  [[maybe_unused]] const vc108::ScopedFtz ftz;
  applyCommands();
  const bool preEnabled = preRenderEnabled_.load(std::memory_order_acquire);
  transducerHpf_.setTarget(targetHighPassHz_.load(std::memory_order_relaxed));
  {
    // Overlap-gated trims: presence/shelf sound only while a script runs; the
    // mid dip additionally requires a long-blend script (>= 15 s of overlap).
    const PreparedScript* live = runningScript_ ? runningScript_ : armedScript_;
    const bool overlapping = runningScript_ != nullptr;
    const bool longBlend = live != nullptr &&
        (live->endEngineFrame - live->originEngineFrame) >= int64_t(15.0 * sampleRate_);
    busTrim_.setMonoBass(targetMonoBass_.load(std::memory_order_relaxed) != 0);
    busTrim_.setPresenceDb(overlapping ? targetPresenceDb_.load(std::memory_order_relaxed) : 0.f);
    busTrim_.setMidDipDb(longBlend && overlapping
        ? targetMidDipDb_.load(std::memory_order_relaxed) : 0.f);
    busTrim_.setHighShelfDb(overlapping ? targetHighShelfDb_.load(std::memory_order_relaxed) : 0.f);
  }
  if (incomingFrames) std::fill_n(incomingFrames, frames, int64_t(-1));

  int offset = 0;
  while (offset < frames) {
    const int chunk = std::min(frames - offset, kMaxBlockFrames);

    // Check commit horizon on armed script.
    if (armedScript_ && !scriptCommitted_ && engineFrame_ >= armedScript_->horizonEngineFrame) {
      scriptCommitted_ = true;
      emit(EngineEvent{EngineEvent::Type::SCRIPT_COMMITTED, engineFrame_, armedScript_->generation,
                       armedScript_->scriptId,
                        tapeId(armedScript_->outTape.get()),
                        tapeId(armedScript_->inTape.get()),
                       "", false, {}});
    }

    // Determine largest contiguous sub-chunk before the next state transition.
    int sub = chunk;
    if (!runningScript_ && armedScript_) {
      if (engineFrame_ < armedScript_->originEngineFrame) {
        const int64_t toOrigin = armedScript_->originEngineFrame - engineFrame_;
        if (toOrigin < sub) sub = static_cast<int>(toOrigin);
      } else {
        // Start script at exact originEngineFrame.
        runningScript_ = armedScript_; armedScript_ = nullptr;
        runningOwner_ = armedOwner_; armedOwner_ = nullptr;
        scriptCommitted_ = true;
        clearFallback(false);  // the planned mix plays; the safety net for this pair is spent
        emit(EngineEvent{EngineEvent::Type::SCRIPT_STARTED, engineFrame_, runningScript_->generation,
                         runningScript_->scriptId,
                          tapeId(runningScript_->outTape.get()),
                          tapeId(runningScript_->inTape.get()),
                         "", false, {}});
      }
    }

    if (runningScript_) {
      const int64_t remaining = runningScript_->endEngineFrame - engineFrame_;
      if (remaining <= 0) {
        // Complete script & swap active deck to B at exact handoverInSourceFrame.
        auto* done = runningScript_; runningScript_ = nullptr; scriptCommitted_ = false;
        auto* owner = runningOwner_; runningOwner_ = nullptr;
        const int nextDeck = 1 - activeDeck_;
        clearDeck(decks_[nextDeck]);
        if (done->inTape) {
          decks_[nextDeck].tape = done->inTape.get();
          decks_[nextDeck].owner = owner; ++owner->readers;
        }
        decks_[nextDeck].sourceFrame = done->handoverInSourceFrame;
        decks_[nextDeck].token = done->inToken;
        decks_[nextDeck].gain = done->outGain * done->inDeckEndGain;
        if (decks_[nextDeck].gain != done->inGain) {
          // PrecisionAudioSink.applyIncomingHandoverLevel: the incoming player plays at the mix's
          // matched level for the 25 ms song<->mix crossing, then spends 2 s returning to its own.
          // postHandoverTrimGlideSec only shapes the trim value at this instant; it never plays after.
          auto& d = decks_[nextDeck];
          d.glide = true; d.glideFrom = d.gain; d.glideTo = done->inGain;
          d.glideStart = engineFrame_ + int64_t(std::llround(kHandoverHoldSec * sampleRate_));
          d.glideLen = int64_t(std::llround(kHandoverGlideSec * sampleRate_));
        }
        // Release outgoing deck slot.
        clearDeck(decks_[activeDeck_]);
        activeDeck_ = nextDeck;
        bufferedSilence_.store(0);

        ObservedTerminalHandoff term{};
        term.firstStillPlayableInFrame = done->handoverInSourceFrame;
        term.outConsumedStartFrame = done->outStartSourceFrame;
        if (preEnabled) {
          int64_t endFrame = done->preTerminalOutEnd.load(std::memory_order_acquire);
          if (endFrame < 0) {
            if (callbackSafe_.load(std::memory_order_relaxed)) {
              callbackViolations_.fetch_add(1, std::memory_order_relaxed);
              endFrame = 0;
            } else {
              std::lock_guard<std::mutex> lock(done->preRenderMutex);
              fillPrimedMeta(*done);
              endFrame = done->preTerminalOutEnd.load(std::memory_order_acquire);
            }
          }
          term.outConsumedEndFrame = endFrame;
        } else {
          const auto& outgoing = done->renderer->deck(0);
          term.outConsumedEndFrame = int64_t(std::llround(outgoing.trackSecondsAt(
              outgoing.playbackPosition(done->handoverMixFrame), sampleRate_) * sampleRate_));
        }
        term.inConsumedStartFrame = done->inStartSourceFrame;
        term.inConsumedEndFrame = done->handoverInSourceFrame;
        term.handoverRenderFrame = done->handoverMixFrame;

        emit(EngineEvent{EngineEvent::Type::HANDOVER, engineFrame_, done->generation,
                         done->scriptId,
                          tapeId(done->outTape.get()),
                          tapeId(done->inTape.get()),
                          "", true, term});
        emit({EngineEvent::Type::DECK_ROLES_SWAPPED, engineFrame_, done->generation, done->scriptId,
              tapeId(done->outTape.get()), tapeId(done->inTape.get()), "", false, {}});
        emit({EngineEvent::Type::SCRIPT_ENDED, engineFrame_, done->generation, done->scriptId,
              tapeId(done->outTape.get()), tapeId(done->inTape.get()), "", false, {}});

        // If Deck B was stretched, keep a 10 ms complementary crossfade back to kUnity.
        if (done->inUsesStretch && joinFadeFrames_ > 0) {
          release(fadingOwner_);
          fadingOutScript_ = done; fadingOwner_ = owner;
          fadingOutScriptNextFrame_ = fadingOutScript_->handoverMixFrame;
          postScriptFadeTotal_ = joinFadeFrames_;
          postScriptFadeRemaining_ = joinFadeFrames_;
        } else release(owner);
        continue;
      }
      if (remaining < sub) sub = static_cast<int>(remaining);
    }

    if (runningScript_) {
      const int64_t localFrame = engineFrame_ - runningScript_->originEngineFrame;
      if (preEnabled) {
        // Pre-rendered on the worker: memcpy + limiter only on this thread.
        consumePreRendered(*runningScript_, localFrame, scriptBuf_.data(), sub,
                           sourceFrames ? sourceFrames + offset : nullptr,
                           incomingFrames ? incomingFrames + offset : nullptr);
        if (!runningScript_->firstInEmitted) {
          const int64_t firstIn = runningScript_->preFirstInLocal.load(std::memory_order_acquire);
          if (firstIn >= localFrame && firstIn < localFrame + sub) {
            EngineEvent event{EngineEvent::Type::FIRST_IN_AUDIBLE,
                engineFrame_ + (firstIn - localFrame),
                runningScript_->generation, runningScript_->scriptId,
                tapeId(runningScript_->outTape.get()),
                tapeId(runningScript_->inTape.get()), "", false, {}};
            event.inSourceFrame = runningScript_->preFirstInSource.load(std::memory_order_acquire);
            emit(event); runningScript_->firstInEmitted = true;
          }
        }
      } else {
        renderFromPreparedScript(*runningScript_, localFrame, scriptBuf_.data(), sub);
        if (!runningScript_->firstInEmitted) {
          const auto& incoming = runningScript_->renderer->deck(1);
          for (int i = 0; i < sub; ++i) {
            if (incoming.gain.at(double(localFrame + i) / sampleRate_) * incoming.level > 1.e-4f) {
              EngineEvent event{EngineEvent::Type::FIRST_IN_AUDIBLE, engineFrame_ + i,
                  runningScript_->generation, runningScript_->scriptId, tapeId(runningScript_->outTape.get()),
                  tapeId(runningScript_->inTape.get()), "", false, {}};
              event.inSourceFrame = int64_t(std::llround(incoming.trackSecondsAt(
                  incoming.playbackPosition(localFrame + i), sampleRate_) * sampleRate_));
              emit(event); runningScript_->firstInEmitted = true; break;
            }
          }
        }
      }

      // Optional 10 ms complementary unity -> script crossfade at origin if outgoing deck uses stretch.
      // The fade also covers a solo deck still settling its level: otherwise the script's own level
      // would step in under it.
      const bool doOriginFade = (runningScript_->outUsesStretch || decks_[activeDeck_].glide) &&
                                localFrame < joinFadeFrames_;
      DeckSlot& outDeck = decks_[activeDeck_];
      for (int i = 0; i < sub; ++i) {
        if (!preEnabled) {
          if (incomingFrames) {
            const auto& b = runningScript_->renderer->deck(1);
            incomingFrames[offset + i] = int64_t(std::llround(b.trackSecondsAt(
                b.playbackPosition(localFrame + i), sampleRate_) * sampleRate_));
          }
          if (sourceFrames) {
            const auto& deck = runningScript_->renderer->deck(0);
            sourceFrames[offset + i] = int64_t(std::llround(deck.trackSecondsAt(
                deck.playbackPosition(localFrame + i), sampleRate_) * sampleRate_));
          }
        }
        float preL = scriptBuf_[static_cast<size_t>(i) * 2] * runningScript_->outGain;
        float preR = scriptBuf_[static_cast<size_t>(i) * 2 + 1] * runningScript_->outGain;
        if (doOriginFade && (localFrame + i) < joinFadeFrames_ && outDeck.tape) {
          float soloL = 0.f, soloR = 0.f;
          bool starved = false;
          consumeSoloFrame(activeDeck_, outDeck.tape, outDeck.sourceFrame, soloL, soloR, starved, preEnabled);
          const float soloLevel = soloGain(outDeck, engineFrame_ + i);
          soloL *= soloLevel;
          soloR *= soloLevel;
          const float u = static_cast<float>(localFrame + i) / static_cast<float>(joinFadeFrames_);
          const float wSolo = std::cos(u * kHalfPi);
          const float wScript = std::sin(u * kHalfPi);
          preL = wSolo * soloL + wScript * preL;
          preR = wSolo * soloR + wScript * preR;
        }
        outDeck.sourceFrame++;

        if (preLimiterInterleaved != nullptr) {
          preLimiterInterleaved[2 * (offset + i)] = preL;
          preLimiterInterleaved[2 * (offset + i) + 1] = preR;
        }
        const auto limited = limiter_.process(transducerHpf_.process(busTrim_.process(vc108::Stereo{preL, preR})));
        outInterleaved[2 * (offset + i)] = limited.left;
        outInterleaved[2 * (offset + i) + 1] = limited.right;
      }
      engineFrame_ += sub;
      offset += sub;
      continue;
    }

    // SOLO mode (kUnity): bit-exact tape * gain before the single persistent limiter.
    DeckSlot& cur = decks_[activeDeck_];
    // finish() can shrink the total concurrently, even behind a starved cursor. Use
    // one snapshot for both the EOF decision and the sub-block length.
    const int64_t endFrame = cur.tape ? cur.tape->totalFrames() : 0;
    DeckSlot& standby = decks_[1 - activeDeck_];
    // Safety-net crossfade: only with no planned mix armed or running, and only with a standby deck.
    if (fallbackStart_ >= 0 && !fallbackRunning_ && !armedScript_ && cur.tape && standby.tape &&
        cur.sourceFrame >= fallbackStart_ && cur.sourceFrame < endFrame) {
      fallbackRunning_ = true;
      fallbackInStart_ = standby.sourceFrame;
      EngineEvent started{EngineEvent::Type::FALLBACK_STARTED, engineFrame_, fallbackGeneration_, "",
                          tapeId(cur.tape), tapeId(standby.tape), "", false, {}};
      started.origin = fallbackStart_; started.horizon = fallbackLength_;
      started.inSourceFrame = standby.sourceFrame;
      emit(started);
    }
    const bool fadeDone = fallbackRunning_ && cur.sourceFrame >= fallbackStart_ + fallbackLength_;
    if (!cur.tape || cur.sourceFrame >= endFrame || fadeDone) {
      // Check gapless handoff to standby deck (or the end of the safety-net fade).
      const int nextDeck = 1 - activeDeck_;
      const bool viaFade = fallbackRunning_;
      clearFallback(false);
      if (decks_[nextDeck].tape && decks_[nextDeck].sourceFrame < decks_[nextDeck].tape->totalFrames()) {
        // clearDeck publishes retirement: copy both IDs before the worker can unmap either.
        EngineEvent gap{EngineEvent::Type::GAPLESS_BOUNDARY, engineFrame_, 0, "",
                        tapeId(cur.tape), tapeId(decks_[nextDeck].tape), viaFade ? "fallback_fade" : "gapless", false, {}};
        gap.inSourceFrame = decks_[nextDeck].sourceFrame;
        gap.terminal.outConsumedEndFrame = cur.sourceFrame;
        clearDeck(cur);
        activeDeck_ = nextDeck;
        bufferedSilence_.store(0);
        starvedReported_ = false;
        emit(gap);
        gap.type = EngineEvent::Type::DECK_ROLES_SWAPPED;
        emit(gap);
        continue;
      }
      // End of queue: render zeros through persistent limiter so tail flushes cleanly.
      if (!finished_) emit({EngineEvent::Type::QUEUE_ENDED, engineFrame_, 0, "", tapeId(cur.tape), "", "", false, {}});
      finished_ = true;
      for (int i = 0; i < sub; ++i) {
        if (sourceFrames) sourceFrames[offset + i] = cur.sourceFrame;
        if (preLimiterInterleaved != nullptr) {
          preLimiterInterleaved[2 * (offset + i)] = 0.f;
          preLimiterInterleaved[2 * (offset + i) + 1] = 0.f;
        }
        const auto limited = limiter_.process(transducerHpf_.process(busTrim_.process(vc108::Stereo{0.f, 0.f})));
        outInterleaved[2 * (offset + i)] = limited.left;
        outInterleaved[2 * (offset + i) + 1] = limited.right;
      }
      engineFrame_ += sub;
      offset += sub;
      continue;
    }

    // Limit sub-chunk to remaining frames in current tape.
    const int64_t tapeRem = endFrame - cur.sourceFrame;
    if (tapeRem < sub) sub = static_cast<int>(tapeRem);
    // Start and finish the safety-net fade on its exact frames.
    if (fallbackStart_ >= 0 && !fallbackRunning_ && !armedScript_ && cur.sourceFrame < fallbackStart_ &&
        fallbackStart_ - cur.sourceFrame < sub) sub = static_cast<int>(fallbackStart_ - cur.sourceFrame);
    if (fallbackRunning_) {
      const int64_t fadeRem = fallbackStart_ + fallbackLength_ - cur.sourceFrame;
      if (fadeRem > 0 && fadeRem < sub) sub = static_cast<int>(fadeRem);
    }

    // Optional post-script 10 ms complementary crossfade back to kUnity.
    int fadeSub = 0;
    if (postScriptFadeRemaining_ > 0 && fadingOutScript_) {
      fadeSub = std::min(sub, postScriptFadeRemaining_);
      if (preEnabled)
        consumePreRendered(*fadingOutScript_, fadingOutScriptNextFrame_, scriptBuf_.data(), fadeSub,
                           nullptr, nullptr);
      else
        renderFromPreparedScript(*fadingOutScript_, fadingOutScriptNextFrame_, scriptBuf_.data(), fadeSub);
      fadingOutScriptNextFrame_ += fadeSub;
    }

    bool starvedBlock = false;
    int held = 0;
    for (int i = 0; i < sub; ++i) {
      if (sourceFrames) sourceFrames[offset + i] = cur.sourceFrame;
      float preL = 0.f, preR = 0.f;
      const bool available = consumeSoloFrame(activeDeck_, cur.tape, cur.sourceFrame, preL, preR, starvedBlock, preEnabled);
      const float gain = soloGain(cur, engineFrame_ + i);
      preL *= gain;
      preR *= gain;
      if (fallbackRunning_ && available) {
        // Equal-power: A leaves on cos while B (from its loaded start, at its own level) rises on sin.
        const float u = std::clamp(static_cast<float>(cur.sourceFrame - fallbackStart_) /
                                   static_cast<float>(fallbackLength_), 0.f, 1.f);
        float inL = 0.f, inR = 0.f;
        bool inStarved = false;
        if (consumeSoloFrame(1 - activeDeck_, standby.tape, standby.sourceFrame, inL, inR, inStarved, preEnabled)) ++standby.sourceFrame;
        const float inLevel = soloGain(standby, engineFrame_ + i);
        const float wOut = std::cos(u * kHalfPi), wIn = std::sin(u * kHalfPi);
        preL = wOut * preL + wIn * inL * inLevel;
        preR = wOut * preR + wIn * inR * inLevel;
        if (incomingFrames) incomingFrames[offset + i] = standby.sourceFrame;
      }
      if (available) ++cur.sourceFrame;
      else ++held;

      if (i < fadeSub) {
        const int doneF = postScriptFadeTotal_ - postScriptFadeRemaining_;
        const float u = static_cast<float>(doneF) / static_cast<float>(postScriptFadeTotal_);
        const float wScript = std::cos(u * kHalfPi);
        const float wSolo = std::sin(u * kHalfPi);
        preL = wScript * (scriptBuf_[static_cast<size_t>(i) * 2] * fadingOutScript_->outGain) + wSolo * preL;
        preR = wScript * (scriptBuf_[static_cast<size_t>(i) * 2 + 1] * fadingOutScript_->outGain) + wSolo * preR;
        postScriptFadeRemaining_--;
        if (postScriptFadeRemaining_ == 0) {
          fadingOutScript_ = nullptr; release(fadingOwner_); fadingOwner_ = nullptr;
        }
      }

      if (preLimiterInterleaved != nullptr) {
        preLimiterInterleaved[2 * (offset + i)] = preL;
        preLimiterInterleaved[2 * (offset + i) + 1] = preR;
      }
      const auto limited = limiter_.process(transducerHpf_.process(busTrim_.process(vc108::Stereo{preL, preR})));
      outInterleaved[2 * (offset + i)] = limited.left;
      outInterleaved[2 * (offset + i) + 1] = limited.right;
    }
    if (held) bufferedSilence_.fetch_add(held, std::memory_order_release);
    // A decode that is behind starves block after block: say so once per episode, not 100 times a second.
    if (starvedBlock) {
      if (!starvedReported_) {
        starvedReported_ = true;
        emit(EngineEvent{EngineEvent::Type::TAPE_STARVED, engineFrame_, 0, "",
                         tapeId(cur.tape), "", "read_past_watermark", false, {}});
      }
    } else starvedReported_ = false;
    engineFrame_ += sub;
    offset += sub;
  }
  // Reclaim stale pre-retarget blocks in the idle standby solo ring so repeated
  // arm/withdraw/loadNextDeck cycles on the standby slot never fill the ring
  // before the standby deck becomes active (single-writer on solo_[].consumed).
  if (preEnabled && !fallbackRunning_) {
    const int idleSlot = 1 - activeDeck_;
    auto& ring = solo_[idleSlot];
    const uint64_t base = ring.epochBase.load(std::memory_order_acquire);
    if (ring.consumed.load(std::memory_order_relaxed) < base) {
      ring.consumed.store(base, std::memory_order_release);
      soloCons_[idleSlot].started = false;
    }
  }
  publishedSource_.store(decks_[activeDeck_].sourceFrame, std::memory_order_release);
  publishedActiveTape_.store(decks_[activeDeck_].tape, std::memory_order_release);
  publishedActiveDeck_.store(activeDeck_, std::memory_order_release);
  publishedStandbyTape_.store(decks_[1 - activeDeck_].tape, std::memory_order_release);
  publishedStandbySource_.store(decks_[1 - activeDeck_].sourceFrame, std::memory_order_release);
  publishedFinished_.store(finished_, std::memory_order_release);
  publishedFrame_.store(engineFrame_, std::memory_order_release);
  publishLiveMix();
  return !finished_;
}

int64_t scriptIdHash(std::string_view text) {
  uint64_t hash = 14695981039346656037ULL;  // FNV-1a 64 offset basis
  for (const unsigned char c : text) { hash ^= c; hash *= 1099511628211ULL; }
  return static_cast<int64_t>(hash);
}

void ContinuousEngine::publishLiveMix() {
  LiveMix m;
  const PreparedScript* script = runningScript_ ? runningScript_ : armedScript_;
  const auto& cur = decks_[activeDeck_];
  if (script) {
    m.state = runningScript_ ? LiveMix::RUNNING : scriptCommitted_ ? LiveMix::COMMITTED : LiveMix::ARMED;
    m.generation = script->generation;
    m.idHash = script->idHash;
    m.origin = script->originEngineFrame;
    m.end = script->endEngineFrame;
    const auto& t = script->timeline;
    m.firstIn = script->originEngineFrame + std::max<int64_t>(0, t.firstIn);
    m.takeover = script->originEngineFrame + (t.takeover >= 0 ? t.takeover : script->handoverMixFrame);
    m.outSilent = script->originEngineFrame + std::max(t.outSilent, t.takeover >= 0 ? t.takeover : script->handoverMixFrame);
    m.takeoverInSource = t.takeoverInSource;
  } else if (fallbackStart_ >= 0 && cur.tape && fallbackLength_ > 0) {
    // The safety net is defined on A's own frames, and a solo deck moves one frame per engine frame.
    const auto& standby = decks_[1 - activeDeck_];
    m.state = fallbackRunning_ ? LiveMix::FALLBACK_RUNNING : LiveMix::FALLBACK_ARMED;
    m.generation = fallbackGeneration_;
    m.origin = engineFrame_ + (fallbackStart_ - cur.sourceFrame);
    m.end = m.origin + fallbackLength_;
    m.firstIn = m.origin;
    m.takeover = m.origin + fallbackLength_ / 2;  // equal-power: B overtakes A halfway
    m.outSilent = m.end;
    m.takeoverInSource = (fallbackRunning_ ? fallbackInStart_ : standby.sourceFrame) + fallbackLength_ / 2;
  }
  const int64_t fields[LiveMix::kFields] = {m.state, m.generation, m.idHash, m.origin, m.end,
                                            m.firstIn, m.takeover, m.outSilent, m.takeoverInSource, 0};
  const uint64_t seq = liveSeq_.load(std::memory_order_relaxed);
  liveSeq_.store(seq + 1, std::memory_order_relaxed);
  std::atomic_thread_fence(std::memory_order_release);
  for (int i = 0; i < LiveMix::kFields; ++i) live_[i].store(fields[i], std::memory_order_relaxed);
  liveSeq_.store(seq + 2, std::memory_order_release);
}

LiveMix ContinuousEngine::liveMix() const {
  int64_t fields[LiveMix::kFields];
  for (int attempt = 0; attempt < 64; ++attempt) {
    const uint64_t before = liveSeq_.load(std::memory_order_acquire);
    if (before & 1) continue;
    for (int i = 0; i < LiveMix::kFields; ++i) fields[i] = live_[i].load(std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_acquire);
    if (liveSeq_.load(std::memory_order_relaxed) == before) {
      LiveMix m;
      m.state = fields[0]; m.generation = fields[1]; m.idHash = fields[2]; m.origin = fields[3];
      m.end = fields[4]; m.firstIn = fields[5]; m.takeover = fields[6]; m.outSilent = fields[7];
      m.takeoverInSource = fields[8];
      return m;
    }
  }
  return {};
}

}  // namespace bitchord::loopmix
