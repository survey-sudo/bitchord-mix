// JNI memory-pressure helpers for the playback idle reap (Wave 5 PSS).
//
// Compiled into the EXISTING bitchord_analysis library (see CMakeLists.txt):
// no new .so is shipped, so tools/apk-so-allowlist.json is unchanged.
//
// purgeNativeHeap: return freed allocator pages to the OS. Closing ORT
// sessions frees their allocations, but Scudo/jemalloc keep the freed pages
// in the process (Native Heap "Free" PSS at idle was ~50 MB on device).
// mallopt(M_PURGE_ALL) is glibc; bionic may only expose M_PURGE. Both are
// #ifdef-guarded; where neither exists this is a no-op returning false.
// Only freed, unallocated pages are returned — live allocations (including
// anything the audio thread is touching) are never affected.
//
// dropFilePageCache: evict clean page-cache pages for a file via
// posix_fadvise(POSIX_FADV_DONTNEED) on a fresh descriptor. File-backed
// "Other mmap" PSS (tape files read through mmap) stays resident until
// evicted. DONTNEED only drops clean pages — tape pages written through
// the shared writer mapping sit dirty in the page cache, so the file is
// fsynced first (Wave 6: the previous read-only, unsynced fadvise left
// them resident: Other mmap was still ~61 MiB at idle+135 s on device).
// Evicted pages fault back in transparently on the next read, and the
// tape reader re-prefetches ahead of the playhead. Callers must still
// only invoke this off the audio path while paused/idle, because a
// later fault-in costs a read.

#include <jni.h>

#include <fcntl.h>
#include <unistd.h>

#if defined(__ANDROID__)
#include <malloc.h>
#endif

namespace {

jboolean PurgeNativeHeap(JNIEnv*, jclass) {
#if defined(__ANDROID__)
#if defined(M_PURGE_ALL)
    return mallopt(M_PURGE_ALL, 0) ? JNI_TRUE : JNI_FALSE;
#elif defined(M_PURGE)
    return mallopt(M_PURGE, 0) ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
#else
    return JNI_FALSE;
#endif
}

jboolean DropFilePageCache(JNIEnv* env, jclass, jstring path) {
    if (path == nullptr) {
        return JNI_FALSE;
    }
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (chars == nullptr) {
        return JNI_FALSE;
    }
    int fd = open(chars, O_RDWR);
    if (fd < 0) fd = open(chars, O_RDONLY);
    env->ReleaseStringUTFChars(path, chars);
    if (fd < 0) {
        return JNI_FALSE;
    }
    // Clean the writer mapping's dirty pages first: DONTNEED cannot drop
    // dirty pages, and fsync on a finished/paused tape is writeback the
    // kernel would do anyway. Failure only means fewer pages qualify.
    if (::fsync(fd) != 0) {
        // Fall through: clean pages still drop below.
    }
#if defined(POSIX_FADV_DONTNEED)
    int rc = posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
#else
    (void)fd;
    int rc = -1;
#endif
    close(fd);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_com_music_bitchord_playback_smart_NativeMemoryTrim_nativePurgeNativeHeap(
    JNIEnv* env, jclass thiz) {
    return PurgeNativeHeap(env, thiz);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_playback_smart_NativeMemoryTrim_nativeDropFilePageCache(JNIEnv* env, jclass thiz,
                                                                                 jstring path) {
    return DropFilePageCache(env, thiz, path);
}
