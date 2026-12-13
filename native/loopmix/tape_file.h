// Progressive tape file: header, then interleaved float32 stereo frames at the engine rate.
//
//   0   "BCTAPE01"           8   int32 version = 1     12  int32 rate     16  int32 channels = 2
//   20  int32 bits = 32      24  int64 totalFrames     32  32-byte content key
//   64  int64 decodedFrames  72  int64 capacityFrames  (rest of the 4096-byte header is zero)
//
// While a tape is being written totalFrames is the capacity (an upper bound the mapping is sized
// for) and decodedFrames, the watermark, grows. finish() sets totalFrames to the real count and the
// watermark to the same value, which is also what a complete tape from the whole-file writer looks like.
//
// Writer protocol, the reason a reader mapping the file can never fault:
//   * frames are only ever appended with write() at the current end, never with ftruncate or a seek
//     past it, so every page up to the file size has real data;
//   * the watermark is release-stored in the shared header only after the frames it covers have been written;
//   * the watermark never exceeds the file size and never decreases.
// Readers map capacity bytes read-only (pages past EOF fault only if touched, and a reader only
// touches frames below the watermark it loaded with acquire ordering).
//
// Both the writer and every reader hold flock(LOCK_SH) on the file, so eviction (LOCK_EX|LOCK_NB)
// can never remove a tape that is being written or played.
#pragma once

#include <cerrno>
#include <cstdint>
#include <cstring>
#include <string>

#include <fcntl.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace bitchord::loopmix {

constexpr int64_t kTapeHeaderBytes = 4096;
constexpr int64_t kTapeTotalOffset = 24;
constexpr int64_t kTapeKeyOffset = 32;
constexpr int64_t kTapeWatermarkOffset = 64;
constexpr int64_t kTapeCapacityOffset = 72;

class TapeFileWriter {
 public:
  TapeFileWriter() = default;
  ~TapeFileWriter() { close(true); }
  TapeFileWriter(const TapeFileWriter&) = delete;
  TapeFileWriter& operator=(const TapeFileWriter&) = delete;

  /** Creates the file exclusively, writes the header with a zero watermark, takes the shared lease. */
  bool create(const std::string& path, int64_t capacityFrames, const uint8_t* key32, int sampleRate,
              std::string& err) {
    close(true);
    if (capacityFrames <= 0 || capacityFrames > (INT64_MAX - kTapeHeaderBytes) / 8 || sampleRate <= 0) { err = "invalid tape capacity"; return false; }
    fd_ = ::open(path.c_str(), O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd_ < 0) { err = "cannot create tape"; return false; }
    if (flock(fd_, LOCK_SH | LOCK_NB) != 0) { err = "cannot lease tape"; abandon(path); return false; }
    unsigned char header[kTapeHeaderBytes] = {};
    std::memcpy(header, "BCTAPE01", 8);
    const int32_t words[4] = {1, sampleRate, 2, 32};
    std::memcpy(header + 8, words, sizeof(words));
    std::memcpy(header + kTapeTotalOffset, &capacityFrames, 8);
    if (key32) std::memcpy(header + kTapeKeyOffset, key32, 32);
    std::memcpy(header + kTapeCapacityOffset, &capacityFrames, 8);
    if (!writeAll(header, kTapeHeaderBytes, 0)) { err = "cannot write tape header"; abandon(path); return false; }
    void* mapping = ::mmap(nullptr, kTapeHeaderBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd_, 0);
    if (mapping == MAP_FAILED) { err = "cannot map tape header"; abandon(path); return false; }
    header_ = static_cast<uint8_t*>(mapping);
    path_ = path;
    capacity_ = capacityFrames;
    written_ = 0;
    return true;
  }

  /** Appends [frames] interleaved stereo frames at the end, then publishes the new watermark. */
  bool append(const float* interleaved, int64_t frames) {
    if (fd_ < 0 || finished_ || frames < 0 || frames > capacity_ - written_) return false;
    if (frames == 0) return true;
    if (!writeAll(interleaved, frames * 8, kTapeHeaderBytes + written_ * 8)) return false;
    written_ += frames;
    storeWord(kTapeWatermarkOffset, written_);
    return true;
  }

  /** The real frame count is known: shrink the total (readers see end-of-tape there), publish all of it. */
  bool finish(int64_t actualFrames) {
    if (fd_ < 0 || finished_ || actualFrames <= 0 || actualFrames != written_) return false;
    // append has already published the last samples. Only the end position changes.
    storeWord(kTapeTotalOffset, actualFrames);
    finished_ = true;
    return true;
  }

  int64_t written() const { return written_; }
  int64_t capacity() const { return capacity_; }

  /** Releases the lease. keep=false also unlinks, for a tape that must never be reused. */
  void close(bool keep) {
    if (fd_ < 0) return;
    if (!keep && !path_.empty()) ::unlink(path_.c_str());
    ::munmap(header_, kTapeHeaderBytes);
    header_ = nullptr;
    finished_ = false;
    ::close(fd_);
    fd_ = -1;
    path_.clear();
  }

 private:
  void abandon(const std::string& path) { ::close(fd_); fd_ = -1; ::unlink(path.c_str()); }

  bool writeAll(const void* data, int64_t bytes, int64_t offset) {
    const auto* p = static_cast<const unsigned char*>(data);
    while (bytes > 0) {
      const ssize_t n = ::pwrite(fd_, p, static_cast<size_t>(bytes), offset);
      if (n < 0) { if (errno == EINTR) continue; return false; }
      if (n == 0) return false;
      p += n; offset += n; bytes -= n;
    }
    return true;
  }
  // Match TapeSource's acquire loads. pwrite alone does not guarantee atomic publication
  // to concurrent mmap readers, even for a single naturally aligned header word.
  void storeWord(int64_t offset, int64_t value) {
    __atomic_store_n(reinterpret_cast<int64_t*>(header_ + offset), value, __ATOMIC_RELEASE);
  }

  uint8_t* header_ = nullptr;
  bool finished_ = false;
  int fd_ = -1;
  std::string path_;
  int64_t capacity_ = 0, written_ = 0;
};

/** Zero for an incomplete or malformed 48 kHz cache entry. Negative means an I/O
 * error: a transient read failure is not a reason to delete the file. */
inline int64_t completedTapeFrames(int fd) {
  uint8_t header[kTapeCapacityOffset + 8] = {};
  const auto n = ::pread(fd, header, sizeof(header), 0);
  struct stat st {};
  if (n < 0 || ::fstat(fd, &st) != 0) return -1;
  const int32_t format[] = {1, 48000, 2, 32};
  if (n != static_cast<ssize_t>(sizeof(header)) || std::memcmp(header, "BCTAPE01", 8) ||
      std::memcmp(header + 8, format, sizeof(format))) return 0;
  int64_t total, watermark, capacity;
  std::memcpy(&total, header + kTapeTotalOffset, 8);
  std::memcpy(&watermark, header + kTapeWatermarkOffset, 8);
  std::memcpy(&capacity, header + kTapeCapacityOffset, 8);
  if (total <= 0 || watermark != total || (capacity && capacity < total) ||
      st.st_size < kTapeHeaderBytes || (st.st_size - kTapeHeaderBytes) % 8 != 0 ||
      (st.st_size - kTapeHeaderBytes) / 8 != total) return 0;
  return total;
}

/** Only for the tape cache. An interrupted create can leave even the header short. */
inline bool tapeIsStale(const std::string& path, bool remove) {
  const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  // Take the lease before reading, so a writer cannot finish between the two.
  const bool stale = flock(fd, LOCK_EX | LOCK_NB) == 0 && completedTapeFrames(fd) == 0 &&
                     (!remove || ::unlink(path.c_str()) == 0);
  ::close(fd);
  return stale;
}

}  // namespace bitchord::loopmix
