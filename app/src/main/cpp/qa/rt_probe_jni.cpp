// QA-only real-time feasibility probe (BITCHORD_RT_PROBE, qa flavor only).
//
// Question (PREEMPTION-SOURCE.md sections 6-7, F1/F2): would producing audio
// in an AAudio callback keep each block under the 3 ms wall gate, or do the
// measured system RT bursts (up to 4,410 us single-segment) break it too?
//
// This file is compiled into libbitchord_exclusive only when
// BITCHORD_RT_PROBE=ON (the qa flavor; see CMakeLists.txt). It is not part of
// prod or dev builds. It never touches the real render thread, the existing
// render metric, or the gate. While the app plays normally through its
// existing path, it opens a SECOND, silent (all-zero) Shared/LowLatency
// AAudio stream (never Exclusive, never pinned to a wired/BT device) and, in
// its callback, runs a SYNTHETIC CPU load drawn per block from the measured
// real render CPU range (uniform 0.2-0.6 ms per 480 frames; the calibration
// anchor is retuned during warmup so the drawn CPU targets land on this
// thread's CPU): no allocation, no locks, no I/O, no logging in the
// callback. A real-renderBlock leg is deliberately not offered (the real
// path waits, locks, page-faults on mmap tapes and lazily prepares; see
// R/RT-PROBE.md). A matched normal thread (nice -19, same load, same
// cadence) can run at the same time as the control. Per block it records
// wall time (CLOCK_BOOTTIME), thread CPU time (CLOCK_THREAD_CPUTIME_ID),
// involuntary context switches (getrusage RUSAGE_THREAD ru_nivcsw),
// wake-to-start lateness against the block cadence, and missed-tick backlog.
// This is a feasibility probe only: the thread that misses 3 ms today is
// the AutoMix-render producer (wall of one 480-frame renderBlock), not a
// device callback, and this probe can never count as a G4 pass. There is
// no audible
// output: every buffer is silence, and the Kotlin side refuses to start
// unless the app's confirmed route is the phone speaker.
//
// Legs (selected by the receiver's `leg` extra):
//   1: AAudio callback only.
//   2: AAudio callback + normal nice -19 thread simultaneously (matched).
//   3: normal thread pinned to one big CPU (discovered; see pickBigCpu).
//   4: one sched_setscheduler(SCHED_FIFO, 1) attempt on the normal thread;
//      the errno is recorded, and the load loop runs only if it was granted
//      (SCHED_OTHER is restored before the thread exits).
// A native watchdog auto-stops the probe at the requested duration (hard
// cap 300 s in both Kotlin and here) and writes the JSON result file.

#include <jni.h>
#include <oboe/Oboe.h>

#include <sched.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr int64_t kTargetCpuNs = 400'000; // ~0.4 ms of CPU per 480 frames
constexpr int32_t kNominalFrames = 480;
constexpr int64_t kTickNs = 10'000'000; // 480 frames at 48 kHz
constexpr uint64_t kWarmupBlocks = 32; // per-thread calibration, excluded
constexpr size_t kMaxSamples = 200'000; // per leg; overflow is counted
constexpr int kNiceUrgentAudio = -19;
constexpr int kFifoPriority = 1;
constexpr int64_t kNever = INT64_MIN;

int64_t clockNs(clockid_t clock) {
    timespec t{};
    clock_gettime(clock, &t);
    return int64_t(t.tv_sec) * 1'000'000'000LL + t.tv_nsec;
}
int64_t boottimeNs() { return clockNs(CLOCK_BOOTTIME); }

std::string sanitize(const char *text) {
    std::string out;
    if (!text) return out;
    for (const char *p = text; *p; ++p) {
        const unsigned char c = static_cast<unsigned char>(*p);
        out += (c >= 0x20 && c < 0x7f && c != '"' && c != '\\') ? char(c) : ' ';
    }
    return out;
}

// Fixed synthetic CPU load: a dependent multiply/xorshift chain the compiler
// cannot hoist or delete (its result is stored to an atomic sink once per
// block). No allocation, no locks, no syscalls.
uint64_t burn(uint64_t iterations, uint64_t x) {
    for (uint64_t i = 0; i < iterations; ++i) {
        x ^= x >> 33;
        x *= 0xff51afd7ed558ccdULL;
        x ^= x >> 33;
        x *= 0xc4ceb9fe1a85ec53ULL;
        x ^= x >> 33;
    }
    return x;
}

struct Reading {
    int64_t wallNs = 0, cpuNs = 0, nivcsw = 0;
    int32_t cpu = -1;
};

Reading readAll() {
    Reading r;
    r.wallNs = clockNs(CLOCK_BOOTTIME);
    r.cpuNs = clockNs(CLOCK_THREAD_CPUTIME_ID);
    rusage usage{};
    if (getrusage(RUSAGE_THREAD, &usage) == 0) r.nivcsw = usage.ru_nivcsw;
    r.cpu = sched_getcpu();
    return r;
}

struct Sample {
    int64_t wallNs = 0, cpuNs = 0, startNs = 0, nivcsw = 0;
    int32_t cpu = -1, frames = 0;
    int64_t targetNs = 0; // drawn CPU target for this block (frames-scaled)
    int64_t lateNs = 0; // block start minus expected cadence start (0 if first)
    int64_t backlog = 0; // missed-tick backlog at block start (late periods + 1)
};

// One recorder per measured thread (AAudio callback thread, normal thread).
// samples/iterations/totalBlocks are written only by the owning thread; the
// thread-info atomics are written once by that thread and read at finalize.
struct Recorder {
    std::vector<Sample> samples;
    uint64_t count = 0, overflow = 0, warmup = 0, totalBlocks = 0;
    uint64_t iterations = 100'000; // calibrated burn iterations per 480 frames at 0.4 ms
    // Draw state (owning thread only) and cadence bookkeeping.
    uint64_t rngState = 0, rngSeed0 = 0;
    int64_t prevStartNs = 0, sampleRateForPeriod = 48000;
    std::atomic<uint64_t> sink{0};
    std::atomic<bool> infoDone{false};
    std::atomic<int64_t> tid{-1}, policy{-1}, schedPrio{-1}, niceValue{-999};
    std::atomic<uint64_t> maskLo{0}, maskHi{0};
    std::atomic<int64_t> firstBlockNs{0}, lastBlockNs{0};

    void init(size_t capacity) {
        samples.assign(capacity, Sample{});
        count = overflow = warmup = totalBlocks = 0;
    }

    void reset() {
        samples.clear();
        count = overflow = warmup = totalBlocks = 0;
        iterations = 100'000;
        rngState = rngSeed0 = 0;
        prevStartNs = 0;
        sampleRateForPeriod = 48000;
        sink.store(0, std::memory_order_relaxed);
        infoDone.store(false, std::memory_order_relaxed);
        tid.store(-1, std::memory_order_relaxed);
        policy.store(-1, std::memory_order_relaxed);
        schedPrio.store(-1, std::memory_order_relaxed);
        niceValue.store(-999, std::memory_order_relaxed);
        maskLo.store(0, std::memory_order_relaxed);
        maskHi.store(0, std::memory_order_relaxed);
        firstBlockNs.store(0, std::memory_order_relaxed);
        lastBlockNs.store(0, std::memory_order_relaxed);
    }

    // Next drawn CPU target per 480 frames: uniform 0.2-0.6 ms (the measured
    // real render CPU range, PREEMPTION-SOURCE.md section 2) from a seeded
    // splitmix64 sequence. Own-thread state only; no allocation or locks.
    int64_t drawTarget480() {
        rngState += 0x9e3779b97f4a7c15ULL;
        uint64_t z = rngState;
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
        z ^= z >> 31;
        return 200'000 + int64_t(z % 400'001ULL);
    }

    // Runs one measured block: optional zero-fill of the audio buffer plus
    // the calibrated burn for this block's drawn target, scaled by
    // frames/480. Warmup blocks retune the 0.4 ms anchor on THIS thread's
    // CPU (anchor' = anchor * drawn * frames / (480 * measuredCpu)) and are
    // excluded from the stored samples.
    void runBlock(int32_t frames, void *zeroBuf, size_t zeroBytes) {
        const int32_t fr = frames > 0 ? frames : kNominalFrames;
        const int64_t draw480 = drawTarget480();
        const int64_t targetEff = draw480 * int64_t(fr) / kNominalFrames;
        const __int128 effDiv = (__int128)kTargetCpuNs * kNominalFrames;
        uint64_t eff = uint64_t((__int128)iterations * draw480 * fr / effDiv);
        if (eff == 0) eff = 1;
        const Reading before = readAll();
        const int64_t rate = sampleRateForPeriod > 0 ? sampleRateForPeriod : 48000;
        const int64_t periodNs = int64_t(fr) * 1'000'000'000LL / rate;
        int64_t lateNs = 0, backlog = 0;
        if (prevStartNs != 0 && periodNs > 0) {
            lateNs = before.wallNs - (prevStartNs + periodNs);
            if (lateNs > 0) backlog = lateNs / periodNs + 1;
        }
        prevStartNs = before.wallNs;
        uint64_t x = burn(eff, 0x9e3779b97f4a7c15ULL ^ (totalBlocks * 0xbf58476d1ce4e5b9ULL));
        if (zeroBuf && zeroBytes) std::memset(zeroBuf, 0, zeroBytes);
        const Reading after = readAll();
        sink.store(x, std::memory_order_relaxed);
        ++totalBlocks;
        if (firstBlockNs.load(std::memory_order_relaxed) == 0)
            firstBlockNs.store(before.wallNs, std::memory_order_relaxed);
        lastBlockNs.store(before.wallNs, std::memory_order_relaxed);
        const int64_t cpuNs = after.cpuNs - before.cpuNs;
        if (warmup < kWarmupBlocks) {
            ++warmup;
            if (cpuNs > 10'000) {
                const __int128 adaptDiv = (__int128)480 * cpuNs;
                uint64_t next = uint64_t((__int128)iterations * draw480 * fr / adaptDiv);
                const uint64_t hi = iterations * 4, lo = iterations / 4 > 0 ? iterations / 4 : 1;
                if (next > hi) next = hi;
                if (next < lo) next = lo;
                if (next < 1'000) next = 1'000;
                if (next > 100'000'000ULL) next = 100'000'000ULL;
                iterations = next;
            }
            return;
        }
        Sample s;
        s.wallNs = after.wallNs - before.wallNs;
        s.cpuNs = cpuNs;
        s.startNs = before.wallNs;
        s.nivcsw = after.nivcsw - before.nivcsw;
        s.cpu = before.cpu;
        s.frames = fr;
        s.targetNs = targetEff;
        s.lateNs = lateNs;
        s.backlog = backlog;
        if (count < samples.size()) {
            samples[count++] = s;
        } else {
            ++overflow;
        }
    }
};

void captureThreadInfo(Recorder &rec) {
    const pid_t tid = pid_t(::syscall(SYS_gettid));
    rec.tid.store(tid, std::memory_order_relaxed);
    rec.policy.store(sched_getscheduler(0), std::memory_order_relaxed);
    sched_param param{};
    rec.schedPrio.store(sched_getparam(0, &param) == 0 ? param.sched_priority : -1,
                          std::memory_order_relaxed);
    rec.niceValue.store(getpriority(PRIO_PROCESS, id_t(tid)), std::memory_order_relaxed);
    cpu_set_t set;
    CPU_ZERO(&set);
    uint64_t lo = 0, hi = 0;
    if (sched_getaffinity(0, sizeof(set), &set) == 0) {
        for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
            if (!CPU_ISSET(cpu, &set)) continue;
            if (cpu < 64) lo |= 1ULL << cpu;
            else hi |= 1ULL << (cpu - 64);
        }
    }
    rec.maskLo.store(lo, std::memory_order_relaxed);
    rec.maskHi.store(hi, std::memory_order_relaxed);
}

int64_t readSysfsInt(const char *path) {
    FILE *f = std::fopen(path, "r");
    if (!f) return -1;
    char buf[64] = {};
    const size_t n = std::fread(buf, 1, sizeof(buf) - 1, f);
    std::fclose(f);
    if (n == 0) return -1;
    return std::strtoll(buf, nullptr, 10);
}

struct CpuInfo {
    int cpu = -1;
    int64_t capacity = -1, maxFreqHz = -1;
};

std::vector<CpuInfo> discoverCpus() {
    std::vector<CpuInfo> out;
    const long n = sysconf(_SC_NPROCESSORS_ONLN);
    for (int cpu = 0; cpu < n && cpu < 64; ++cpu) {
        char path[128];
        CpuInfo info;
        info.cpu = cpu;
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", cpu);
        info.capacity = readSysfsInt(path);
        std::snprintf(path, sizeof(path),
                      "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
        info.maxFreqHz = readSysfsInt(path);
        out.push_back(info);
    }
    return out;
}

// The big CPU for leg 3: highest capacity (else highest max frequency);
// ties keep the lowest cpu index (on this device class that is the first
// core of the top cluster, cpu6 of cpu6/7). The full table is recorded in
// the result JSON so the choice can be audited.
int pickBigCpu(const std::vector<CpuInfo> &cpus) {
    if (cpus.empty()) return -1;
    size_t best = 0;
    for (size_t i = 1; i < cpus.size(); ++i) {
        const bool better = (cpus[i].capacity > cpus[best].capacity) ||
                            (cpus[i].capacity == cpus[best].capacity &&
                             cpus[i].maxFreqHz > cpus[best].maxFreqHz);
        if (better) best = i;
    }
    return cpus[best].cpu;
}

// Ballpark iterations for 0.4 ms, measured on the calling (control) thread.
// Each measured thread then re-calibrates during its warmup blocks, on its
// own CPU, so a cluster difference does not bias the load.
uint64_t calibrateInitialIterations() {
    static std::atomic<uint64_t> calibSink{0};
    uint64_t n = 200'000;
    for (int round = 0; round < 4; ++round) {
        const int64_t t0 = boottimeNs();
        calibSink.store(burn(n, 0x1234567ULL + uint64_t(round)), std::memory_order_relaxed);
        const int64_t elapsed = boottimeNs() - t0;
        if (elapsed <= 0) continue;
        const int64_t perIter = elapsed / int64_t(n);
        if (perIter <= 0) { n *= 4; continue; }
        uint64_t next = uint64_t(kTargetCpuNs) / uint64_t(perIter);
        if (next < 1'000) next = 1'000;
        if (next > 100'000'000ULL) next = 100'000'000ULL;
        if (next == n) break;
        n = next;
    }
    return n;
}

struct ProbeState {
    std::mutex m; // lifecycle: running/finalizing/finalized/finalJson/stream/threads
    std::condition_variable cv;
    std::mutex evtM; // event wakeups (stop request, FIFO settled)
    std::condition_variable evtCv;

    int leg = 0;
    int64_t durationSec = 0;
    int64_t startBoottimeNs = 0, finishedBoottimeNs = 0;
    std::chrono::steady_clock::time_point deadlineSteady;
    std::string outputPath;

    bool running = false, everStarted = false, finalizing = false, finalized = false;
    std::string finalJson;

    std::atomic<bool> accepting{false}, stopFlag{false}, fifoSettled{false}, fifoGranted{false};

    Recorder aaudioRec, normalRec;
    bool hasAaudio = false, hasNormal = false;
    uint64_t initialIterations = 0;

    std::shared_ptr<oboe::AudioStream> stream;
    int32_t frameBytes = 0;
    // Granted AAudio facts (control thread writes before start; read at finalize).
    bool aOpened = false;
    int aOpenResult = -1;
    std::string aApi, aSharing, aPerf, aFormat, aDetail, aStateAtEnd;
    int64_t aRate = 0, aChannels = 0, aDeviceId = -1, aFramesPerCallback = 0;
    int64_t aXRunStart = -1, aXRunEnd = -1;

    // Normal-thread setup attempts (written by the normal thread, read at finalize).
    std::atomic<int64_t> niceRes{kNever}, niceErr{0};
    std::atomic<int64_t> pinRes{kNever}, pinErr{0}, pinCpu{-1};
    std::atomic<int64_t> fifoRes{kNever}, fifoErr{0}, fifoRestoreRes{kNever}, fifoRestoreErr{0};
    std::vector<CpuInfo> cpus;

    std::thread normalThread, watchdog;
};

ProbeState g;

class ProbeCallback final : public oboe::AudioStreamDataCallback {
public:
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *audio, int32_t frames) override {
        const size_t bytes = frames > 0 ? size_t(frames) * size_t(g.frameBytes) : 0;
        if (!g.accepting.load(std::memory_order_relaxed)) {
            if (bytes) std::memset(audio, 0, bytes);
            return oboe::DataCallbackResult::Continue;
        }
        if (!g.aaudioRec.infoDone.exchange(true, std::memory_order_relaxed)) captureThreadInfo(g.aaudioRec);
        // runBlock zeroes the buffer inside its timed region: the recorded
        // callback wall includes the zero-fill (~1 us), as a real producer's
        // buffer fill would.
        g.aaudioRec.runBlock(frames, audio, bytes);
        return oboe::DataCallbackResult::Continue;
    }
    // No onError* overrides: in Oboe 1.11 those live on the separate
    // AudioStreamErrorCallback interface, not AudioStreamDataCallback.
    // Stream health is reported via streamStateAtEnd instead.
};

// The callback registered with Oboe must outlive every stream that holds
// its address. It is stateless (all state is in the global ProbeState g),
// so a single process-lifetime instance is safe to reuse across runs;
// every path that replaces/closes the stream (probeStart re-entry,
// doTeardown, the start-failure path) closes it before the next open.
ProbeCallback g_probeCallback;

void wakeWatchdog() {
    { std::lock_guard<std::mutex> lock(g.evtM); }
    g.evtCv.notify_all();
}

// Legs 2/3/4 worker: nice -19 (legs 2/3/4), optionally pinned (3) or FIFO
// (4), then the same calibrated load on a 10 ms tick (480 frames at 48 kHz)
// until stopFlag. Never touches the real render thread or any lock besides
// waking the watchdog once from the FIFO-refusal path.
void normalThreadMain(int leg) {
    Recorder &rec = g.normalRec;
    captureThreadInfo(rec);

    errno = 0;
    const int niceResult = setpriority(PRIO_PROCESS, id_t(::syscall(SYS_gettid)), kNiceUrgentAudio);
    g.niceRes.store(niceResult, std::memory_order_relaxed);
    g.niceErr.store(niceResult == 0 ? 0 : errno, std::memory_order_relaxed);

    if (leg == 3) {
        const int cpu = pickBigCpu(g.cpus);
        g.pinCpu.store(cpu, std::memory_order_relaxed);
        cpu_set_t set;
        CPU_ZERO(&set);
        int result = -1;
        if (cpu >= 0) {
            CPU_SET(cpu, &set);
            result = sched_setaffinity(0, sizeof(set), &set);
        }
        g.pinRes.store(result, std::memory_order_relaxed);
        g.pinErr.store(result == 0 ? 0 : errno, std::memory_order_relaxed);
    }

    if (leg == 4) {
        sched_param param{};
        param.sched_priority = kFifoPriority;
        errno = 0;
        const int result = sched_setscheduler(0, SCHED_FIFO, &param);
        g.fifoRes.store(result, std::memory_order_relaxed);
        g.fifoErr.store(result == 0 ? 0 : errno, std::memory_order_relaxed);
        g.fifoGranted.store(result == 0, std::memory_order_relaxed);
        if (result != 0) {
            // The probe answer for leg 4 is the refusal itself: settle now,
            // the watchdog finalizes and writes the result file.
            g.fifoSettled.store(true, std::memory_order_relaxed);
            wakeWatchdog();
            captureThreadInfo(rec);
            return;
        }
    }

    captureThreadInfo(rec); // granted policy/priority/nice/affinity after setup

    timespec next{};
    clock_gettime(CLOCK_MONOTONIC, &next);
    while (!g.stopFlag.load(std::memory_order_relaxed)) {
        rec.runBlock(kNominalFrames, nullptr, 0);
        next.tv_sec += kTickNs / 1'000'000'000LL;
        next.tv_nsec += kTickNs % 1'000'000'000LL;
        if (next.tv_nsec >= 1'000'000'000L) { next.tv_nsec -= 1'000'000'000L; ++next.tv_sec; }
        if (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next, nullptr) == 0) continue;
        // Fell far behind (stall): restart the tick from now, never burst.
        clock_gettime(CLOCK_MONOTONIC, &next);
    }

    if (leg == 4 && g.fifoGranted.load(std::memory_order_relaxed)) {
        sched_param param{};
        errno = 0;
        const int result = sched_setscheduler(0, SCHED_OTHER, &param);
        g.fifoRestoreRes.store(result, std::memory_order_relaxed);
        g.fifoRestoreErr.store(result == 0 ? 0 : errno, std::memory_order_relaxed);
    }
    captureThreadInfo(rec);
}

int64_t xRunCountOf(oboe::AudioStream &stream) {
    const auto counted = stream.getXRunCount();
    const oboe::Result code = counted;
    return code == oboe::Result::OK ? int64_t(counted.value()) : -1;
}

// Opens the silent probe stream: Shared (never Exclusive), LowLatency,
// device 0 (system default route; the Kotlin side has already refused any
// confirmed non-speaker route), 48 kHz stereo, Float then I16. Granted
// facts are recorded for the result JSON. False = every format refused.
bool openAAudio(ProbeCallback &callback) {
    const oboe::AudioFormat formats[] = {oboe::AudioFormat::Float, oboe::AudioFormat::I16};
    std::string detail;
    for (oboe::AudioFormat format : formats) {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setAudioApi(oboe::AudioApi::AAudio)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setSampleRate(48000)
            ->setChannelCount(2)
            ->setFormat(format)
            ->setDeviceId(0)
            ->setFramesPerCallback(kNominalFrames)
            ->setDataCallback(&callback);
        const oboe::Result result = builder.openStream(g.stream);
        g.aOpenResult = int32_t(result);
        detail += oboe::convertToText(format);
        detail += '=';
        detail += oboe::convertToText(result);
        detail += ';';
        if (result != oboe::Result::OK || !g.stream) continue;
        if (g.stream->getAudioApi() != oboe::AudioApi::AAudio ||
            g.stream->getSharingMode() != oboe::SharingMode::Shared) {
            detail += "unexpected-api-or-sharing;";
            g.stream->close();
            g.stream.reset();
            continue;
        }
        g.aOpened = true;
        g.aApi = oboe::convertToText(g.stream->getAudioApi());
        g.aSharing = oboe::convertToText(g.stream->getSharingMode());
        g.aPerf = oboe::convertToText(g.stream->getPerformanceMode());
        g.aFormat = oboe::convertToText(g.stream->getFormat());
        g.aRate = g.stream->getSampleRate();
        g.aChannels = g.stream->getChannelCount();
        g.aDeviceId = g.stream->getDeviceId();
        g.aFramesPerCallback = g.stream->getFramesPerCallback();
        // No direct MMAP flag exists in Oboe 1.11's public API; the verdict
        // is derived at finalize from the callback thread's measured
        // scheduler policy (see buildFinalJson).
        g.aXRunStart = xRunCountOf(*g.stream);
        const int bytes = g.stream->getFormat() == oboe::AudioFormat::Float ? 4 : 2;
        g.frameBytes = int32_t(g.aChannels) * bytes;
        g.aaudioRec.sampleRateForPeriod = g.aRate > 0 ? g.aRate : 48000;
        g.aDetail = detail;
        return true;
    }
    g.aDetail = detail;
    return false;
}

// ---- JSON (control thread only, at finalize) ----

void appendField(std::string &out, const char *name, int64_t value) {
    out += '"';
    out += name;
    out += "\":";
    out += std::to_string(value);
}

void appendFieldStr(std::string &out, const char *name, const std::string &value) {
    out += '"';
    out += name;
    out += "\":\"";
    out += sanitize(value.c_str());
    out += '"';
}

int64_t percentileOf(const std::vector<int64_t> &sorted, int pct) {
    if (sorted.empty()) return -1;
    size_t idx = sorted.size() * size_t(pct) / 100;
    if (idx >= sorted.size()) idx = sorted.size() - 1;
    return sorted[idx];
}

std::string affinityText(uint64_t lo, uint64_t hi) {
    std::string out;
    int first = -1, prev = -1;
    auto flush = [&]() {
        if (first < 0) return;
        if (!out.empty()) out += ',';
        out += std::to_string(first);
        if (prev > first) { out += '-'; out += std::to_string(prev); }
        first = -1;
    };
    for (int cpu = 0; cpu < 128; ++cpu) {
        const bool set = cpu < 64 ? (lo >> cpu) & 1ULL : (hi >> (cpu - 64)) & 1ULL;
        if (set) {
            if (first < 0) first = cpu;
            prev = cpu;
        } else {
            flush();
        }
    }
    flush();
    return out.empty() ? std::string("-1") : out;
}

void appendThreadInfo(std::string &out, const char *key, const Recorder &rec) {
    out += '"';
    out += key;
    out += "\":";
    const int64_t tid = rec.tid.load(std::memory_order_relaxed);
    if (tid < 0) {
        out += "null";
        return;
    }
    out += '{';
    appendField(out, "tid", tid);
    out += ',';
    appendField(out, "policy", rec.policy.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "schedPriority", rec.schedPrio.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "nice", rec.niceValue.load(std::memory_order_relaxed));
    out += ',';
    appendFieldStr(out, "affinityCpus",
                   affinityText(rec.maskLo.load(std::memory_order_relaxed),
                                rec.maskHi.load(std::memory_order_relaxed)));
    out += '}';
}

void appendRecorderStats(std::string &out, const char *key, const Recorder &rec) {
    out += '"';
    out += key;
    out += "\":";
    std::vector<int64_t> walls, cpus, frames, preempts, lates;
    walls.reserve(rec.count);
    cpus.reserve(rec.count);
    frames.reserve(rec.count);
    preempts.reserve(rec.count);
    lates.reserve(rec.count);
    int64_t wallSum = 0, nivTotal = 0, nivBlocks = 0, nivMax = 0, over3ms = 0, over15 = 0;
    for (uint64_t i = 0; i < rec.count; ++i) {
        const Sample &s = rec.samples[size_t(i)];
        walls.push_back(s.wallNs);
        cpus.push_back(s.cpuNs);
        frames.push_back(s.frames);
        preempts.push_back(s.wallNs - s.cpuNs);
        lates.push_back(s.lateNs);
        wallSum += s.wallNs;
        if (s.nivcsw > 0) {
            nivTotal += s.nivcsw;
            ++nivBlocks;
            if (s.nivcsw > nivMax) nivMax = s.nivcsw;
        }
        if (s.wallNs >= 3'000'000) ++over3ms;
        if (s.wallNs >= 1'500'000) ++over15;
    }
    std::vector<int64_t> sortedWalls = walls, sortedCpus = cpus, sortedFrames = frames;
    std::vector<int64_t> sortedPreempts = preempts, sortedLates = lates;
    std::sort(sortedWalls.begin(), sortedWalls.end());
    std::sort(sortedCpus.begin(), sortedCpus.end());
    std::sort(sortedFrames.begin(), sortedFrames.end());
    std::sort(sortedPreempts.begin(), sortedPreempts.end());
    std::sort(sortedLates.begin(), sortedLates.end());

    out += '{';
    appendField(out, "count", int64_t(rec.count));
    out += ',';
    appendField(out, "totalBlocks", int64_t(rec.totalBlocks));
    out += ',';
    appendField(out, "warmupBlocks", int64_t(rec.warmup));
    out += ',';
    appendField(out, "overflowBlocks", int64_t(rec.overflow));
    out += ',';
    appendField(out, "finalIterationsPer480", int64_t(rec.iterations));
    out += ',';
    appendField(out, "wallP50Ns", percentileOf(sortedWalls, 50));
    out += ',';
    appendField(out, "wallP99Ns", percentileOf(sortedWalls, 99));
    out += ',';
    appendField(out, "wallMaxNs", sortedWalls.empty() ? -1 : sortedWalls.back());
    out += ',';
    appendField(out, "wallMeanNs", rec.count ? wallSum / int64_t(rec.count) : -1);
    out += ',';
    appendField(out, "cpuP50Ns", percentileOf(sortedCpus, 50));
    out += ',';
    appendField(out, "cpuP99Ns", percentileOf(sortedCpus, 99));
    out += ',';
    appendField(out, "cpuMaxNs", sortedCpus.empty() ? -1 : sortedCpus.back());
    out += ',';
    appendField(out, "preemptP50Ns", percentileOf(sortedPreempts, 50));
    out += ',';
    appendField(out, "preemptP99Ns", percentileOf(sortedPreempts, 99));
    out += ',';
    appendField(out, "preemptMaxNs", sortedPreempts.empty() ? -1 : sortedPreempts.back());
    out += ',';
    appendField(out, "lateP50Ns", percentileOf(sortedLates, 50));
    out += ',';
    appendField(out, "lateP99Ns", percentileOf(sortedLates, 99));
    out += ',';
    appendField(out, "lateMaxNs", sortedLates.empty() ? -1 : sortedLates.back());
    out += ',';
    appendField(out, "rngSeed", int64_t(rec.rngSeed0));
    out += ',';
    appendField(out, "framesMedian", percentileOf(sortedFrames, 50));
    out += ',';
    appendField(out, "framesMin", sortedFrames.empty() ? -1 : sortedFrames.front());
    out += ',';
    appendField(out, "framesMax", sortedFrames.empty() ? -1 : sortedFrames.back());
    out += ',';
    appendField(out, "involuntaryTotal", nivTotal);
    out += ',';
    appendField(out, "blocksWithInvoluntary", nivBlocks);
    out += ',';
    appendField(out, "involuntaryMaxPerBlock", nivMax);
    out += ',';
    appendField(out, "blocksOver1500us", over15);
    out += ',';
    appendField(out, "blocksOver3000us", over3ms);
    out += ',';
    appendField(out, "firstBlockBoottimeNs", rec.firstBlockNs.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "lastBlockBoottimeNs", rec.lastBlockNs.load(std::memory_order_relaxed));
    out += ",\"slowest16\":[";
    std::vector<uint64_t> idx(rec.count);
    for (uint64_t i = 0; i < rec.count; ++i) idx[size_t(i)] = i;
    std::sort(idx.begin(), idx.end(), [&](uint64_t a, uint64_t b) {
        return rec.samples[size_t(a)].wallNs > rec.samples[size_t(b)].wallNs;
    });
    const size_t take = std::min<size_t>(idx.size(), 16);
    for (size_t i = 0; i < take; ++i) {
        const Sample &s = rec.samples[size_t(idx[i])];
        if (i) out += ',';
        out += '{';
        appendField(out, "wallNs", s.wallNs);
        out += ',';
        appendField(out, "cpuNs", s.cpuNs);
        out += ',';
        appendField(out, "nivcsw", s.nivcsw);
        out += ',';
        appendField(out, "startBoottimeNs", s.startNs);
        out += ',';
        appendField(out, "cpu", s.cpu);
        out += ',';
        appendField(out, "frames", s.frames);
        out += ',';
        appendField(out, "targetNs", s.targetNs);
        out += ',';
        appendField(out, "preemptNs", s.wallNs - s.cpuNs);
        out += ',';
        appendField(out, "lateNs", s.lateNs);
        out += ',';
        appendField(out, "backlogBlocks", s.backlog);
        out += '}';
    }
    out += "]}";
}

const char *legName(int leg) {
    switch (leg) {
        case 1: return "aaudio-only";
        case 2: return "matched-aaudio+normal-nice-19";
        case 3: return "normal-pinned-big-cpu";
        case 4: return "normal-sched-fifo-attempt";
        default: return "unknown";
    }
}

std::string buildFinalJson() {
    std::string out = "{\"kind\":\"qa-rt-probe\",\"ok\":true";
    out += ",\"leg\":";
    out += std::to_string(g.leg);
    out += ",\"legName\":\"";
    out += legName(g.leg);
    out += '"';
    out += ',';
    appendField(out, "durationSec", g.durationSec);
    out += ',';
    appendField(out, "startBoottimeNs", g.startBoottimeNs);
    out += ',';
    appendField(out, "finishedAtBoottimeNs", g.finishedBoottimeNs);
    out += ',';
    appendField(out, "wallDurationNs", g.finishedBoottimeNs - g.startBoottimeNs);
    out += ',';
    appendField(out, "targetCpuNsPer480", kTargetCpuNs);
    out += ',';
    appendField(out, "initialIterationsPer480", int64_t(g.initialIterations));
    out += ",\"percentileMethod\":\"nearest-rank floor(n*p/100) capped at n-1\"";
    out += ",\"gateWallLimitNs\":3000000";
    out += ",\"feasibilityOnly\":true,\"countsAsG4Pass\":false";
    out += ",\"workload\":{\"kind\":\"synthetic\",\"note\":\"real renderBlock leg not offered; see RT-PROBE.md\",\"distribution\":\"uniform cpu target 200000..600000 ns per 480 frames, drawn per block (seeded splitmix64, seed in legs.*.rngSeed)\",\"targetMeanNsPer480\":400000}";
    out += ",\"notExposedByPlatform\":[\"aaudio output latency: no Oboe/AAudio getter on this path; buffer size is framesPerCallbackGranted at the granted sample rate\",\"aaudio internal queue depth: no Oboe getter; backlogBlocks is callback-lateness periods only\",\"normal-thread queue depth beyond missed-tick backlog: not exposed\",\"direct mmap flag: no Oboe 1.11 public getter; mmapVerdict is inferred from the callback thread scheduler policy\"]";

    out += ",\"aaudio\":";
    if (g.hasAaudio) {
        out += '{';
        appendField(out, "opened", g.aOpened ? 1 : 0);
        out += ',';
        appendFieldStr(out, "api", g.aApi);
        out += ',';
        appendFieldStr(out, "sharingMode", g.aSharing);
        out += ',';
        appendFieldStr(out, "performanceMode", g.aPerf);
        out += ',';
        appendFieldStr(out, "format", g.aFormat);
        out += ',';
        // MMAP verdict inferred from the callback thread's measured policy:
        // SCHED_FIFO/RR means an audioserver RT context (MMAP), SCHED_OTHER
        // an app-thread callback (legacy). No direct flag in Oboe 1.11.
        const int64_t cbPolicy = g.aaudioRec.policy.load(std::memory_order_relaxed);
        appendFieldStr(out, "mmapVerdict",
                       cbPolicy == 1 || cbPolicy == 2 ? "mmap-suggested-rt-callback-thread"
                       : cbPolicy == 0 ? "legacy-suggested-other-callback-thread"
                                       : "unknown-no-callback-observed");
        out += ',';
        appendField(out, "sampleRate", g.aRate);
        out += ',';
        appendField(out, "requestedSampleRate", 48000);
        out += ',';
        appendField(out, "channels", g.aChannels);
        out += ',';
        appendField(out, "deviceId", g.aDeviceId);
        out += ',';
        appendField(out, "framesPerCallbackGranted", g.aFramesPerCallback);
        out += ',';
        appendField(out, "framesPerCallbackRequested", kNominalFrames);
        out += ',';
        appendField(out, "xRunCountStart", g.aXRunStart);
        out += ',';
        appendField(out, "xRunCountEnd", g.aXRunEnd);
        out += ',';
        appendField(out, "underrunXruns",
                    (g.aXRunStart >= 0 && g.aXRunEnd >= g.aXRunStart) ? g.aXRunEnd - g.aXRunStart : -1);
        out += ',';
        appendField(out, "bufferSizeGrantedFrames", g.aFramesPerCallback);
        out += ',';
        appendFieldStr(out, "streamStateAtEnd", g.aStateAtEnd);
        out += ',';
        appendFieldStr(out, "openAttempts", g.aDetail);
        out += '}';
    } else {
        out += "null";
    }

    out += ',';
    appendThreadInfo(out, "aaudioThread", g.aaudioRec);
    out += ',';
    appendThreadInfo(out, "normalThread", g.normalRec);

    out += ",\"normalSetup\":{";
    out += "\"niceAttempt\":{";
    appendField(out, "result", g.niceRes.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "errno", g.niceErr.load(std::memory_order_relaxed));
    out += "},\"pinAttempt\":{";
    appendField(out, "result", g.pinRes.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "errno", g.pinErr.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "cpu", g.pinCpu.load(std::memory_order_relaxed));
    out += "},\"fifoAttempt\":{";
    appendField(out, "result", g.fifoRes.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "errno", g.fifoErr.load(std::memory_order_relaxed));
    out += ",\"granted\":";
    out += g.fifoGranted.load(std::memory_order_relaxed) ? "true" : "false";
    out += "},\"fifoRestore\":{";
    appendField(out, "result", g.fifoRestoreRes.load(std::memory_order_relaxed));
    out += ',';
    appendField(out, "errno", g.fifoRestoreErr.load(std::memory_order_relaxed));
    out += "},\"cpuCandidates\":[";
    for (size_t i = 0; i < g.cpus.size(); ++i) {
        if (i) out += ',';
        out += '{';
        appendField(out, "cpu", g.cpus[i].cpu);
        out += ',';
        appendField(out, "capacity", g.cpus[i].capacity);
        out += ',';
        appendField(out, "maxFreqHz", g.cpus[i].maxFreqHz);
        out += '}';
    }
    out += "]}";

    out += ",\"legs\":{";
    if (g.hasAaudio) appendRecorderStats(out, "aaudio", g.aaudioRec);
    if (g.hasNormal) {
        if (g.hasAaudio) out += ',';
        appendRecorderStats(out, "normal", g.normalRec);
    }
    out += "},\"resultFile\":";
    out += '"';
    out += sanitize(g.outputPath.c_str());
    out += "\"}";
    return out;
}

void writeResultFile(const std::string &path, const std::string &json) {
    if (path.empty()) return;
    FILE *f = std::fopen(path.c_str(), "w");
    if (!f) return;
    std::fwrite(json.data(), 1, json.size(), f);
    std::fputc('\n', f);
    std::fclose(f);
}

std::string errorJson(const char *error, const std::string &detail) {
    std::string out = "{\"kind\":\"qa-rt-probe\",\"ok\":false,\"error\":\"";
    out += sanitize(error);
    out += "\",\"message\":\"";
    out += sanitize(detail.c_str());
    out += "\",\"leg\":";
    out += std::to_string(g.leg);
    out += ",\"finishedAtBoottimeNs\":";
    out += std::to_string(boottimeNs());
    out += ",\"resultFile\":\"";
    out += sanitize(g.outputPath.c_str());
    out += "\"}";
    return out;
}

// Runs exactly once per probe run (the caller claimed finalizing under m):
// stops accepting samples, closes the stream, joins the normal thread,
// then builds and writes the result JSON. Must not be called by the normal
// thread or the audio callback.
void doTeardown() {
    g.accepting.store(false, std::memory_order_relaxed);
    g.stopFlag.store(true, std::memory_order_relaxed);
    if (g.stream) {
        g.aXRunEnd = xRunCountOf(*g.stream);
        g.aStateAtEnd = oboe::convertToText(g.stream->getState());
        g.stream->close();
        g.stream.reset();
    }
    if (g.normalThread.joinable() && g.normalThread.get_id() != std::this_thread::get_id())
        g.normalThread.join();
    g.finishedBoottimeNs = boottimeNs();
    const std::string json = buildFinalJson();
    writeResultFile(g.outputPath, json);
    {
        std::lock_guard<std::mutex> lock(g.m);
        g.finalJson = json;
        g.running = false;
        g.finalized = true;
        g.finalizing = false;
    }
    g.cv.notify_all();
    wakeWatchdog();
}

// Claims finalization if still running and tears down; otherwise waits for
// the in-flight finalizer. Returns the final JSON (cached after completion).
std::string stopAndWait() {
    {
        std::unique_lock<std::mutex> lock(g.m);
        if (g.finalized) return g.finalJson;
        if (!g.running && !g.everStarted)
            return errorJson("not_running", "no RT probe run has started");
        g.stopFlag.store(true, std::memory_order_relaxed);
        if (g.finalizing) {
            g.cv.wait(lock, [] { return g.finalized; });
            return g.finalJson;
        }
        g.finalizing = true;
    }
    wakeWatchdog();
    doTeardown();
    std::lock_guard<std::mutex> lock(g.m);
    return g.finalJson;
}

void watchdogMain() {
    {
        std::unique_lock<std::mutex> lock(g.evtM);
        g.evtCv.wait_until(lock, g.deadlineSteady, [] {
            return g.stopFlag.load(std::memory_order_relaxed) ||
                   g.fifoSettled.load(std::memory_order_relaxed);
        });
    }
    // Deadline reached, a stop was requested, or leg 4 settled by refusal.
    (void)stopAndWait();
}

std::string startJsonOk() {
    std::string out = "{\"kind\":\"qa-rt-probe\",\"ok\":true,\"running\":true";
    out += ",\"leg\":";
    out += std::to_string(g.leg);
    out += ",\"legName\":\"";
    out += legName(g.leg);
    out += '"';
    out += ',';
    appendField(out, "durationSec", g.durationSec);
    out += ',';
    appendField(out, "startBoottimeNs", g.startBoottimeNs);
    out += ",\"aaudioOpened\":";
    out += g.aOpened ? "true" : "false";
    out += ",\"resultFile\":\"";
    out += sanitize(g.outputPath.c_str());
    out += "\"}";
    return out;
}

// JNI entry points. Lifecycle is serialized by g.m; the audio callback and
// the normal thread never take g.m (see Recorder::runBlock).
std::string probeStart(int leg, int64_t durationSec, const std::string &outputPath) {
    std::lock_guard<std::mutex> lock(g.m);
    if (g.running) return errorJson("already_running", "RT probe already running; RT_PROBE_STOP first");
    if (g.finalizing) return errorJson("finalizing", "previous RT probe still finalizing");

    // Reap the previous run's threads (finished ones are joinable no-ops).
    if (g.normalThread.joinable()) g.normalThread.join();
    if (g.watchdog.joinable() && g.watchdog.get_id() != std::this_thread::get_id()) g.watchdog.join();
    if (g.stream) {
        g.stream->close();
        g.stream.reset();
    }

    if (leg < 1 || leg > 4) leg = 2;
    if (durationSec <= 0) durationSec = 60;
    if (durationSec > 300) durationSec = 300;

    g.leg = leg;
    g.durationSec = durationSec;
    g.outputPath = outputPath;
    g.startBoottimeNs = boottimeNs();
    g.finishedBoottimeNs = 0;
    g.deadlineSteady = std::chrono::steady_clock::now() + std::chrono::seconds(durationSec);
    g.running = false;
    g.finalized = false;
    g.finalizing = false;
    g.finalJson.clear();
    g.stopFlag.store(false, std::memory_order_relaxed);
    g.accepting.store(false, std::memory_order_relaxed);
    g.fifoSettled.store(false, std::memory_order_relaxed);
    g.fifoGranted.store(false, std::memory_order_relaxed);
    g.niceRes.store(kNever, std::memory_order_relaxed);
    g.niceErr.store(0, std::memory_order_relaxed);
    g.pinRes.store(kNever, std::memory_order_relaxed);
    g.pinErr.store(0, std::memory_order_relaxed);
    g.pinCpu.store(-1, std::memory_order_relaxed);
    g.fifoRes.store(kNever, std::memory_order_relaxed);
    g.fifoErr.store(0, std::memory_order_relaxed);
    g.fifoRestoreRes.store(kNever, std::memory_order_relaxed);
    g.fifoRestoreErr.store(0, std::memory_order_relaxed);
    g.aOpened = false;
    g.aStateAtEnd.clear();
    g.aOpenResult = -1;
    g.aApi.clear();
    g.aSharing.clear();
    g.aPerf.clear();
    g.aFormat.clear();
    g.aDetail.clear();
    g.aRate = -1;
    g.aChannels = 0;
    g.aDeviceId = -1;
    g.aFramesPerCallback = 0;
    g.aXRunStart = g.aXRunEnd = -1;
    g.frameBytes = 0;
    g.cpus = discoverCpus();

    g.aaudioRec.reset();
    g.normalRec.reset();
    g.aaudioRec.init(kMaxSamples);
    g.normalRec.init(kMaxSamples);
    g.aaudioRec.rngSeed0 = 0xa0761d6478bd642fULL ^ uint64_t(g.startBoottimeNs);
    g.aaudioRec.rngState = g.aaudioRec.rngSeed0;
    g.normalRec.rngSeed0 = 0xe7037ed1a0b428dbULL ^ uint64_t(g.startBoottimeNs >> 1);
    g.normalRec.rngState = g.normalRec.rngSeed0;
    g.initialIterations = calibrateInitialIterations();
    g.aaudioRec.iterations = g.initialIterations;
    g.normalRec.iterations = g.initialIterations;

    g.hasAaudio = leg == 1 || leg == 2;
    g.hasNormal = leg != 1;
    g.everStarted = true;

    if (g.hasAaudio && !openAAudio(g_probeCallback)) {
        const std::string json = errorJson("aaudio_open_failed", g.aDetail);
        g.finalJson = json;
        g.finalized = true;
        g.running = false;
        g.finishedBoottimeNs = boottimeNs();
        writeResultFile(g.outputPath, json);
        return json;
    }

    if (g.hasNormal) g.normalThread = std::thread(normalThreadMain, leg);
    if (g.hasAaudio) {
        g.accepting.store(true, std::memory_order_relaxed);
        if (g.stream->requestStart() != oboe::Result::OK) {
            g.accepting.store(false, std::memory_order_relaxed);
            g.stopFlag.store(true, std::memory_order_relaxed);
            if (g.normalThread.joinable()) g.normalThread.join();
            g.stream->close();
            g.stream.reset();
            const std::string json = errorJson("aaudio_start_failed", g.aDetail);
            g.finalJson = json;
            g.finalized = true;
            g.running = false;
            g.finishedBoottimeNs = boottimeNs();
            writeResultFile(g.outputPath, json);
            return json;
        }
    }
    g.watchdog = std::thread(watchdogMain);
    g.running = true;
    return startJsonOk();
}

} // namespace

#define JNI_PROBE(name) Java_com_music_bitchord_qa_RtProbeNative_##name

extern "C" {
JNIEXPORT jstring JNICALL JNI_PROBE(start)(JNIEnv *env, jobject, jint leg, jint durationSec,
                                           jstring outputPath) {
    const char *pathChars = outputPath ? env->GetStringUTFChars(outputPath, nullptr) : nullptr;
    const std::string path = pathChars ? pathChars : "";
    if (pathChars) env->ReleaseStringUTFChars(outputPath, pathChars);
    const std::string json = probeStart(int(leg), int64_t(durationSec), path);
    return env->NewStringUTF(json.c_str());
}
JNIEXPORT jstring JNICALL JNI_PROBE(stop)(JNIEnv *env, jobject) {
    const std::string json = stopAndWait();
    return env->NewStringUTF(json.c_str());
}
JNIEXPORT jboolean JNICALL JNI_PROBE(isRunning)(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g.m);
    return g.running ? JNI_TRUE : JNI_FALSE;
}
}
