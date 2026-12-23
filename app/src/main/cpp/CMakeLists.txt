# Native analysis front end for Automix.
#
# Phase 1: whole-track DSP analysis (tempo/key/energy/structure via
# autocorrelation, no ML model). Phase 2 adds the log-mel front end the
# Beat This! ONNX beat/downbeat model reads (mel_spectrogram.cpp / mel_jni.cpp).
# Phase 3 adds the linear-frequency STFT the open-unmix vocal-separation model
# reads (vocal_spectrogram.cpp / vocal_jni.cpp). Both models themselves run
# through ONNX Runtime on the Kotlin side, not here. The shared analyzer
# sources live under the repo's root `native/` tree rather than here, so a
# later phase adding a Rubber Band-based transition renderer can add sources
# to that same tree without duplicating this module.

cmake_minimum_required(VERSION 3.22.1)
project(bitchord_analysis LANGUAGES C CXX)

get_filename_component(BITCHORD_NATIVE_DIR
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../native"
    ABSOLUTE)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Pinned PFFFT float backend for analysis and the two Signalsmith renderers.
set(PFFFT_DIR "${BITCHORD_NATIVE_DIR}/third_party/pffft")
add_library(bitchord_pffft STATIC
    ${PFFFT_DIR}/pffft.c
    ${PFFFT_DIR}/pffft_common.c)
set_target_properties(bitchord_pffft PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_options(bitchord_pffft PRIVATE -O3 -fno-fast-math -ffp-contract=off -fvisibility=hidden)
# Signalsmith's platform/fft-pffft.h looks for pffft/pffft.h.
target_include_directories(bitchord_pffft PUBLIC ${BITCHORD_NATIVE_DIR}/third_party)

add_library(bitchord_analysis SHARED
    ${BITCHORD_NATIVE_DIR}/analyzer/audio_analysis.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/tempo_analysis.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/resampler.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/mel_spectrogram.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/vocal_spectrogram.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/structure_frames.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/perception.cpp
    ${BITCHORD_NATIVE_DIR}/analyzer/section_features.cpp
    # AUTOMIX-V2(B): 4-stem separation DSP (STFT/Wiener/iSTFT/chunking) + JNI.
    ${BITCHORD_NATIVE_DIR}/analyzer/stem_dsp.cpp
    jni/analysis_jni.cpp
    jni/mel_jni.cpp
    jni/structure_perception_jni.cpp
    jni/vocal_jni.cpp
    jni/npu_jni.cpp
    # AUTOMIX-V2(A): dlopen bridge to the Orchard NPU add-on runtime. Opened by
    # absolute path at runtime, never linked, so it drops to CPU if absent.
    jni/npu_bridge.cpp
    # AUTOMIX-V2(B)
    jni/stem_jni.cpp
    # Wave 5 PSS: idle-reap mallopt purge + page-cache eviction, inside this
    # existing library (no new .so; see tools/apk-so-allowlist.json).
    jni/memory_trim_jni.cpp
)

target_include_directories(bitchord_analysis PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${BITCHORD_NATIVE_DIR}
)

# ADR 0008: Deterministic FP across analyzer, loopmix, and stretch (no -ffast-math,
# contraction off), with -Wall -Wextra. PFFFT uses distinct SIMD kernels on
# AArch64 and x86-64; compare across architectures with a sample tolerance.
target_compile_options(bitchord_analysis PRIVATE -O3 -fno-fast-math -ffp-contract=off -Wall -Wextra -fvisibility=hidden)

find_library(log-lib log)
find_library(dl-lib dl)
target_compile_definitions(bitchord_analysis PRIVATE SIGNALSMITH_USE_PFFFT)
target_link_libraries(bitchord_analysis PRIVATE bitchord_pffft ${log-lib} ${dl-lib})

# 16KB page-size support (Android 15+ 16KB kernels, Play requirement): align
# LOAD segments to 16KB. A superset of 4KB alignment, so 4KB devices are
# unaffected. APK-side alignment of uncompressed .so files is handled by AGP.
target_link_options(bitchord_analysis PRIVATE "-Wl,-z,max-page-size=16384")

# Automix's loop mix: two Signalsmith Stretch decks looping whole bars on a
# ramping tempo, rendered inside the outgoing player's audio sink. Signalsmith
# Stretch and its FFT (signalsmith-linear) are MIT and header-only, vendored
# under native/third_party. The host CLI mirrors the PFFFT backend and FP flags.
add_library(bitchord_loopmix SHARED
    ${BITCHORD_NATIVE_DIR}/loopmix/loop_mix_renderer.cpp
    ${BITCHORD_NATIVE_DIR}/loopmix/continuous_engine.cpp
    jni/loopmix_jni.cpp
    jni/engine_jni.cpp
)
set_property(TARGET bitchord_loopmix PROPERTY CXX_STANDARD 20)
set_property(TARGET bitchord_loopmix PROPERTY CXX_STANDARD_REQUIRED ON)
target_include_directories(bitchord_loopmix PRIVATE
    ${BITCHORD_NATIVE_DIR}
    ${BITCHORD_NATIVE_DIR}/third_party
)
target_compile_options(bitchord_loopmix PRIVATE -O3 -fno-fast-math -ffp-contract=off -Wall -Wextra -fvisibility=hidden)
target_compile_definitions(bitchord_loopmix PRIVATE SIGNALSMITH_USE_PFFFT)
# QA flavor only (app/build.gradle.kts): slow render block evidence, see native/loopmix/render_probe.h.
option(BITCHORD_RENDER_PROBE "Record why render blocks are slow" OFF)
if(BITCHORD_RENDER_PROBE)
    target_compile_definitions(bitchord_loopmix PRIVATE BITCHORD_RENDER_PROBE=1)
endif()
target_link_libraries(bitchord_loopmix PRIVATE bitchord_pffft)
target_link_options(bitchord_loopmix PRIVATE "-Wl,-z,max-page-size=16384")

# Pitch correction for a beat-matched blend. Same Signalsmith Stretch the loop
# mix already uses; this one only transposes, so the AudioTrack tempo change
# does not also shift pitch. Header-only, MIT.
add_library(bitchord_stretch SHARED
    ${BITCHORD_NATIVE_DIR}/stretch/pitch_stretch.cpp
    jni/stretch_jni.cpp
)
target_include_directories(bitchord_stretch PRIVATE
    ${BITCHORD_NATIVE_DIR}
    ${BITCHORD_NATIVE_DIR}/third_party
)
target_compile_options(bitchord_stretch PRIVATE -O3 -fno-fast-math -ffp-contract=off -Wall -Wextra -fvisibility=hidden)
target_link_options(bitchord_stretch PRIVATE "-Wl,-z,max-page-size=16384")
find_library(stretch-log log)
target_compile_definitions(bitchord_stretch PRIVATE SIGNALSMITH_USE_PFFFT)
target_link_libraries(bitchord_stretch PRIVATE bitchord_pffft ${stretch-log})

# DSD playback (DSF/DFF). The decimator turns 1-bit DSD into float PCM for
# DsdExtractor; DST is the lossless compression SACD rips use inside DFF.
# DST is LGPL (see dsd/dst/NOTICE.md), so it is a library of its own that can
# be rebuilt or swapped without touching the rest.
add_library(bitchord_dsd SHARED dsd/dsd_decimator.cpp)
target_compile_options(bitchord_dsd PRIVATE -O3 -fno-fast-math -ffp-contract=off -fvisibility=hidden)
target_link_options(bitchord_dsd PRIVATE "-Wl,-z,max-page-size=16384")

add_library(bitchord_dst SHARED dsd/dst/decoder.c dsd/dst/jni.cpp)
target_compile_options(bitchord_dst PRIVATE -O3 -fno-strict-aliasing -fvisibility=hidden)
target_link_options(bitchord_dst PRIVATE "-Wl,-z,max-page-size=16384")

# Bit-perfect output (see playback/audio/bitperfect). AAudio exclusive streams
# through Oboe, built from a pinned release with its format/rate conversion
# compiled out: a stream that needed converting is one this library rejects.
# Oboe is Apache-2.0; exclusive_output.cpp is adapted from Mornye (LGPL-3.0).
include(FetchContent)
set(OBOE_DISABLE_CONVERSION ON CACHE BOOL "" FORCE)
FetchContent_Declare(oboe
    URL https://github.com/google/oboe/archive/refs/tags/1.11.0.tar.gz
    URL_HASH SHA256=0ccf2110640a2b4489f1c93a404f2978656b434d8c5dc9cb6258f9cc95c79b15)
FetchContent_MakeAvailable(oboe)

add_library(bitchord_exclusive SHARED bitperfect/exclusive_output.cpp)
target_compile_options(bitchord_exclusive PRIVATE -O2 -Wall -Wextra -fvisibility=hidden)
target_link_libraries(bitchord_exclusive PRIVATE oboe ${log-lib})
# Only JNI is public: Oboe is static, and its symbols must not keep otherwise
# unused code alive or be exported from this library.
target_link_options(bitchord_exclusive PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
    "-Wl,--version-script,${CMAKE_CURRENT_SOURCE_DIR}/bitperfect/exports.map")
set_property(TARGET bitchord_exclusive APPEND PROPERTY LINK_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/bitperfect/exports.map")

# QA-only RT probe (qa flavor only, BITCHORD_RT_PROBE=ON from app/build.gradle.kts):
# compiled into this existing library following the memory_trim_jni precedent
# above (no new .so, so the seven-libbitchord_*.so audit count is unchanged).
# Prod/dev builds never compile qa/rt_probe_jni.cpp, so no probe symbol,
# class, or RT_PROBE_* action can reach them; tools/devctl/check_release.py
# and tools/qa/check_qa_capture_apk.py prove that at the artifact level.
option(BITCHORD_RT_PROBE "Compile the QA-only RT probe JNI into bitchord_exclusive" OFF)
if(BITCHORD_RT_PROBE)
    target_sources(bitchord_exclusive PRIVATE qa/rt_probe_jni.cpp)
    target_compile_definitions(bitchord_exclusive PRIVATE BITCHORD_RT_PROBE=1)
endif()

# Direct USB output: a userspace USB Audio Class driver on libusb, so a DAC
# can be streamed to without Android's mixer on any Android version. libusb
# (LGPL-2.1) is built from its pinned release using the source list and
# config.h it ships for Android (android/jni/libusb.mk). The transport is
# adapted from Mornye's Rust driver (LGPL-3.0).
# Two copies of the same release: CMake tries them in order, both checked
# against the hash. GitHub's release downloads intermittently refuse CI runners.
FetchContent_Declare(libusb
    URL https://github.com/libusb/libusb/releases/download/v1.0.27/libusb-1.0.27.tar.bz2
        https://downloads.sourceforge.net/project/libusb/libusb-1.0/libusb-1.0.27/libusb-1.0.27.tar.bz2
    URL_HASH SHA256=ffaa41d741a8a3bee244ac8e54a72ea05bf2879663c098c82fc5757853441575)
FetchContent_MakeAvailable(libusb)
add_library(bitchord_libusb STATIC
    ${libusb_SOURCE_DIR}/libusb/core.c
    ${libusb_SOURCE_DIR}/libusb/descriptor.c
    ${libusb_SOURCE_DIR}/libusb/hotplug.c
    ${libusb_SOURCE_DIR}/libusb/io.c
    ${libusb_SOURCE_DIR}/libusb/sync.c
    ${libusb_SOURCE_DIR}/libusb/strerror.c
    ${libusb_SOURCE_DIR}/libusb/os/linux_usbfs.c
    ${libusb_SOURCE_DIR}/libusb/os/events_posix.c
    ${libusb_SOURCE_DIR}/libusb/os/threads_posix.c
    ${libusb_SOURCE_DIR}/libusb/os/linux_netlink.c)
target_include_directories(bitchord_libusb
    PRIVATE ${libusb_SOURCE_DIR}/android ${libusb_SOURCE_DIR}/libusb/os
    PUBLIC ${libusb_SOURCE_DIR}/libusb)
target_compile_options(bitchord_libusb PRIVATE -O2 -fvisibility=hidden -pthread -w)
set_target_properties(bitchord_libusb PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(bitchord_usb SHARED bitperfect/usb_transport.cpp)
target_compile_options(bitchord_usb PRIVATE -O2 -Wall -Wextra -fvisibility=hidden)
target_link_libraries(bitchord_usb PRIVATE bitchord_libusb ${log-lib})
target_link_options(bitchord_usb PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
    "-Wl,--version-script,${CMAKE_CURRENT_SOURCE_DIR}/bitperfect/exports.map")
set_property(TARGET bitchord_usb APPEND PROPERTY LINK_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/bitperfect/exports.map")

# Host/emulator native tests are opt-in so ordinary app builds do not grow a
# second test executable. The policy header has no libusb dependency.
option(BCHORD_BUILD_NATIVE_TESTS "Build BitChord native regression tests" OFF)
if(BCHORD_BUILD_NATIVE_TESTS)
    enable_testing()
    add_executable(iso_packet_policy_test tests/iso_packet_policy_test.cpp)
    target_include_directories(iso_packet_policy_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(iso_packet_policy_test PRIVATE -std=c++17 -Wall -Wextra)
    add_test(NAME iso_packet_policy_test COMMAND iso_packet_policy_test)

    add_executable(usb_stream_test bitperfect/tests/usb_stream_test.cpp)
    target_include_directories(usb_stream_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/bitperfect)
    target_compile_options(usb_stream_test PRIVATE -std=c++17 -Wall -Wextra)
    add_test(NAME usb_stream_test COMMAND usb_stream_test)
endif()
