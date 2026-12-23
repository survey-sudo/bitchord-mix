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

#include <jni.h>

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

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_com_music_bitchord_playback_smart_NativeMemoryTrim_nativePurgeNativeHeap(
    JNIEnv* env, jclass thiz) {
    return PurgeNativeHeap(env, thiz);
}
