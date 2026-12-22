cmake_minimum_required(VERSION 3.22)
project(ae3_host_analysis LANGUAGES C CXX)
find_package(JNI REQUIRED)
find_package(Threads REQUIRED)
get_filename_component(REPO "${CMAKE_CURRENT_SOURCE_DIR}/../.." ABSOLUTE)
# Read-only reuse of exactly the phone DSP and JNI entrypoints. No host DSP fork.
# Mirror the phone PFFFT backend and FP flags (app/src/main/cpp/CMakeLists.txt),
# so host measurements run the same FFT the phone ships.
set(PFFFT_DIR "${REPO}/native/third_party/pffft")
add_library(bitchord_pffft STATIC
    ${PFFFT_DIR}/pffft.c
    ${PFFFT_DIR}/pffft_common.c)
set_target_properties(bitchord_pffft PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_options(bitchord_pffft PRIVATE -O3 -fno-fast-math -ffp-contract=off -fvisibility=hidden)
target_include_directories(bitchord_pffft PUBLIC ${REPO}/native/third_party)
add_library(bitchord_analysis SHARED
    ${REPO}/native/analyzer/perception.cpp
    ${REPO}/native/analyzer/section_features.cpp
    ${REPO}/native/analyzer/structure_frames.cpp
    ${REPO}/app/src/main/cpp/jni/structure_perception_jni.cpp
    ${REPO}/native/analyzer/audio_analysis.cpp
    ${REPO}/native/analyzer/tempo_analysis.cpp
    ${REPO}/native/analyzer/resampler.cpp
    ${REPO}/native/analyzer/mel_spectrogram.cpp
    ${REPO}/native/analyzer/stem_dsp.cpp
    ${REPO}/app/src/main/cpp/jni/analysis_jni.cpp
    ${REPO}/app/src/main/cpp/jni/mel_jni.cpp
    ${REPO}/app/src/main/cpp/jni/stem_jni.cpp)
target_include_directories(bitchord_analysis PRIVATE ${JNI_INCLUDE_DIRS} ${REPO}/native)
target_compile_features(bitchord_analysis PRIVATE cxx_std_17)
target_compile_options(bitchord_analysis PRIVATE -O3 -fno-fast-math -ffp-contract=off -Wall -Wextra -fvisibility=hidden)
target_compile_definitions(bitchord_analysis PRIVATE SIGNALSMITH_USE_PFFFT)
target_link_libraries(bitchord_analysis PRIVATE bitchord_pffft Threads::Threads)
