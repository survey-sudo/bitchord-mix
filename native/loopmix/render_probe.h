#pragma once
// QA-only evidence for one question: when a render block is slow, was the thread computing, waiting for a
// CPU, or blocked? Compiled in only with BITCHORD_RENDER_PROBE=1 (the qa flavor); otherwise every call below
// is an empty inline and the prod library contains none of it.
//
// It never touches the callback histogram: begin() runs before that measurement starts and end() after it
// has been recorded. No allocation, lock or logging. One writer (the render thread), any number of readers.
#include "loopmix/continuous_engine.h"
#include <array>
#include <atomic>
#include <cstdint>

#ifndef BITCHORD_RENDER_PROBE
#define BITCHORD_RENDER_PROBE 0
#endif

#if BITCHORD_RENDER_PROBE && defined(__linux__)
#include <sched.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>
#endif

namespace bitchord::loopmix {

struct RenderProbe {
  static constexpr int kTop = 16;
  // One slow block. Order is the QA contract read by EngineQaMetrics.renderProbeFields.
  // kRingQueuedFrames is ready-played at the block start; kAudioTrackInflightFrames is the writer's
  // last noted AudioTrack frames in flight (written minus playback head) at the block start, or
  // kUnknown before the writer has noted one while running.
  enum Field {
    kWallNs, kCpuNs, kEngineFrame, kBlockIndex, kBootNs, kMinorFaults, kMajorFaults, kVoluntary,
    kInvoluntary, kCpuBefore, kCpuAfter, kNice, kMixState, kDirectFrames, kPreRenderWaits,
    kRingQueuedFrames, kAudioTrackInflightFrames, kFields
  };
  // blocks, blocks >= 1.5 ms, blocks >= 3 ms, nice at render-thread start, scheduler policy at start,
  // entries, min queued frames in the output ring over the window since the last snapshot (-1 when
  // none sampled), min AudioTrack frames in flight over the same window (-1 when none noted).
  // Reading a snapshot resets the two window minima; the other header values are cumulative.
  static constexpr int kHeader = 8;
  static constexpr int kExport = kHeader + kTop * kFields;
  static constexpr int64_t kUnknown = INT64_MIN;

#if BITCHORD_RENDER_PROBE
  /** Render thread, once, as it starts: what priority the system actually granted. */
  void threadStarted() {
    nice_.store(nice(), std::memory_order_relaxed);
#if defined(__linux__)
    policy_.store(::sched_getscheduler(0), std::memory_order_relaxed);
#endif
  }

  /** Writer thread: the latest AudioTrack frames in flight (frames written to the track minus its
   * playback head), noted only while the track is running. Relaxed atomic store; sampled by the
   * render thread at each block start. Negative values are ignored. */
  void noteAudioTrackInflight(int64_t frames) {
    if (frames >= 0) audioTrackInflight_.store(frames, std::memory_order_relaxed);
  }

  /** [queuedFrames] is ready-played at this block's start in the output ring. */
  void begin(const ContinuousEngine& engine, int64_t queuedFrames) {
    frame_ = engine.engineFrame();
    direct_ = int64_t(engine.soloDirectFallbacks());
    waits_ = int64_t(engine.preRenderWaitEvents());
    queuedAtStart_ = queuedFrames < 0 ? 0 : queuedFrames;
    updateWindowMin(minQueuedWindow_, queuedAtStart_);
    inflightAtStart_ = audioTrackInflight_.load(std::memory_order_relaxed);
    if (inflightAtStart_ >= 0) updateWindowMin(minInflightWindow_, inflightAtStart_);
    before_ = read();
  }

  /** [wallNs] is the very value the histogram recorded. The closing reads happen only for a top-N block. */
  void end(const ContinuousEngine& engine, int64_t wallNs) {
    const int64_t index = blocks_.load(std::memory_order_relaxed);
    if (wallNs > wall_[smallest_]) keep(engine, wallNs, index);
    if (wallNs >= 1'500'000) over1500_.fetch_add(1, std::memory_order_relaxed);
    if (wallNs >= 3'000'000) over3000_.fetch_add(1, std::memory_order_relaxed);
    blocks_.store(index + 1, std::memory_order_release);
  }

  /** Any thread. Fills kExport values and returns how many; entries are unordered. */
  int snapshot(int64_t* out) const {
    out[0] = blocks_.load(std::memory_order_acquire);
    out[1] = over1500_.load(std::memory_order_relaxed);
    out[2] = over3000_.load(std::memory_order_relaxed);
    out[3] = nice_.load(std::memory_order_relaxed);
    out[4] = policy_.load(std::memory_order_relaxed);
    // Window minima: exchange resets them for the next telemetry window. A sample racing the
    // exchange may land in either window; the boundary is the snapshot instant, QA evidence only.
    const int64_t queuedWindow = minQueuedWindow_.exchange(INT64_MAX, std::memory_order_relaxed);
    const int64_t inflightWindow = minInflightWindow_.exchange(INT64_MAX, std::memory_order_relaxed);
    out[6] = queuedWindow == INT64_MAX ? -1 : queuedWindow;
    out[7] = inflightWindow == INT64_MAX ? -1 : inflightWindow;
    int entries = 0;
    for (const Slot& slot : slots_) {
      int64_t* row = out + kHeader + entries * kFields;
      for (int attempt = 0; attempt < 64; ++attempt) {
        const uint32_t seq = slot.seq.load(std::memory_order_acquire);
        if (seq == 0) break;  // never written
        if (seq & 1) continue;
        for (int i = 0; i < kFields; ++i) row[i] = slot.value[i].load(std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_acquire);
        if (slot.seq.load(std::memory_order_relaxed) == seq) { ++entries; break; }
      }
    }
    out[5] = entries;
    return kHeader + entries * kFields;
  }

 private:
  struct Reading { int64_t cpuNs = 0, minor = 0, major = 0, voluntary = 0, involuntary = 0, cpu = -1; };
  struct Slot {
    std::atomic<uint32_t> seq{0};
    std::array<std::atomic<int64_t>, kFields> value{};
  };

  static Reading read() {
    Reading r;
#if defined(__linux__)
    r.cpu = ::sched_getcpu();
    rusage usage{};
    if (::getrusage(RUSAGE_THREAD, &usage) == 0) {
      r.minor = usage.ru_minflt; r.major = usage.ru_majflt;
      r.voluntary = usage.ru_nvcsw; r.involuntary = usage.ru_nivcsw;
    }
    r.cpuNs = clockNs(CLOCK_THREAD_CPUTIME_ID);
#endif
    return r;
  }
#if defined(__linux__)
  static int64_t clockNs(clockid_t clock) {
    timespec t{};
    ::clock_gettime(clock, &t);
    return int64_t(t.tv_sec) * 1'000'000'000 + t.tv_nsec;
  }
#endif
  static int64_t nice() {
#if defined(__linux__)
    return ::getpriority(PRIO_PROCESS, id_t(::syscall(SYS_gettid)));
#else
    return kUnknown;
#endif
  }

  void keep(const ContinuousEngine& engine, int64_t wallNs, int64_t index) {
    const Reading after = read();
    int64_t boot = 0;
#if defined(__linux__)
    boot = clockNs(CLOCK_BOOTTIME);
#endif
    const int64_t row[kFields] = {
        wallNs, after.cpuNs - before_.cpuNs, frame_, index, boot, after.minor - before_.minor,
        after.major - before_.major, after.voluntary - before_.voluntary,
        after.involuntary - before_.involuntary, before_.cpu, after.cpu, nice(), engine.liveMix().state,
        int64_t(engine.soloDirectFallbacks()) - direct_, int64_t(engine.preRenderWaitEvents()) - waits_,
        queuedAtStart_, inflightAtStart_};
    Slot& slot = slots_[smallest_];
    const uint32_t seq = slot.seq.load(std::memory_order_relaxed);
    slot.seq.store(seq + 1, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_release);
    for (int i = 0; i < kFields; ++i) slot.value[i].store(row[i], std::memory_order_relaxed);
    slot.seq.store(seq + 2, std::memory_order_release);
    wall_[smallest_] = wallNs;
    for (int i = 0; i < kTop; ++i) if (wall_[i] < wall_[smallest_]) smallest_ = i;
  }

  static void updateWindowMin(std::atomic<int64_t>& window, int64_t sample) {
    int64_t current = window.load(std::memory_order_relaxed);
    while (sample < current &&
           !window.compare_exchange_weak(current, sample, std::memory_order_relaxed)) {}
  }

  // Render thread only (successive render threads are joined before the next starts).
  Reading before_;
  int64_t frame_ = 0, direct_ = 0, waits_ = 0, queuedAtStart_ = 0, inflightAtStart_ = kUnknown;
  std::array<int64_t, kTop> wall_{};
  int smallest_ = 0;
  // Published.
  std::array<Slot, kTop> slots_{};
  std::atomic<int64_t> blocks_{0}, over1500_{0}, over3000_{0}, nice_{kUnknown}, policy_{kUnknown};
  // Written by the AudioTrack writer thread, sampled by the render thread at each block start.
  std::atomic<int64_t> audioTrackInflight_{kUnknown};
  // Window minima since the last snapshot; mutable so snapshot() can reset them while const.
  mutable std::atomic<int64_t> minQueuedWindow_{INT64_MAX}, minInflightWindow_{INT64_MAX};
#else
  void threadStarted() {}
  void noteAudioTrackInflight(int64_t) {}
  void begin(const ContinuousEngine&, int64_t) {}
  void end(const ContinuousEngine&, int64_t) {}
  int snapshot(int64_t*) const { return 0; }
#endif
};

/**
 * Separates the two ways one produce() can look slow: it started late (gap since the previous
 * block's exit) or it ran long (its own entry-to-exit duration, the histogram's interval). The
 * histogram max alone cannot tell them apart. QA-only like RenderProbe: one writer (the render
 * thread), relaxed atomics, no allocation or logging; compiled out unless BITCHORD_RENDER_PROBE.
 */
struct CallbackGapProbe {
  static constexpr int kExport = 5;  // blocks, maxGapNs, durAtMaxGapNs, maxDurNs, gapAtMaxDurNs

  /** Render thread only, once per successful produce(), with the same steady_clock epoch both ends. */
  void onBlock(int64_t entryNs, int64_t exitNs) {
#if BITCHORD_RENDER_PROBE
    const uint64_t gap = prevExitNs_ != 0 && entryNs > prevExitNs_ ? uint64_t(entryNs - prevExitNs_) : 0;
    const uint64_t dur = exitNs > entryNs ? uint64_t(exitNs - entryNs) : 0;
    if (gap > maxGapNs_.load(std::memory_order_relaxed)) {
      maxGapNs_.store(gap, std::memory_order_relaxed);
      durAtMaxGapNs_.store(dur, std::memory_order_relaxed);
    }
    if (dur > maxDurNs_.load(std::memory_order_relaxed)) {
      maxDurNs_.store(dur, std::memory_order_relaxed);
      gapAtMaxDurNs_.store(gap, std::memory_order_relaxed);
    }
    prevExitNs_ = exitNs;
    blocks_.fetch_add(1, std::memory_order_relaxed);
#else
    (void)entryNs;
    (void)exitNs;
#endif
  }

  /** Any thread. */
  void snapshot(int64_t* out) const {
#if BITCHORD_RENDER_PROBE
    out[0] = blocks_.load(std::memory_order_relaxed);
    out[1] = int64_t(maxGapNs_.load(std::memory_order_relaxed));
    out[2] = int64_t(durAtMaxGapNs_.load(std::memory_order_relaxed));
    out[3] = int64_t(maxDurNs_.load(std::memory_order_relaxed));
    out[4] = int64_t(gapAtMaxDurNs_.load(std::memory_order_relaxed));
#else
    for (int i = 0; i < kExport; ++i) out[i] = 0;
#endif
  }

 private:
#if BITCHORD_RENDER_PROBE
  int64_t prevExitNs_ = 0;  // render thread only
  std::atomic<uint64_t> blocks_{0}, maxGapNs_{0}, durAtMaxGapNs_{0}, maxDurNs_{0}, gapAtMaxDurNs_{0};
#endif
};
}  // namespace bitchord::loopmix
