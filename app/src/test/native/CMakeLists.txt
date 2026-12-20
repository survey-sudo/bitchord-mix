# The playback engine's own native library, built for this computer so the real EnginePlayer can be driven by
# unit tests (EngineTransportStressTest). The same sources and entry points as the phone; no host fork.
cmake_minimum_required(VERSION 3.22)
project(bitchord_host_engine LANGUAGES CXX)
find_package(JNI REQUIRED)
find_package(Threads REQUIRED)
get_filename_component(REPO "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_library(bitchord_loopmix SHARED
    ${REPO}/native/loopmix/loop_mix_renderer.cpp
    ${REPO}/native/loopmix/continuous_engine.cpp
    ${REPO}/app/src/main/cpp/jni/loopmix_jni.cpp
    ${REPO}/app/src/main/cpp/jni/engine_jni.cpp
    host_scripts.cpp)
target_include_directories(bitchord_loopmix PRIVATE ${JNI_INCLUDE_DIRS} ${REPO}/native ${REPO}/native/third_party)
target_compile_features(bitchord_loopmix PRIVATE cxx_std_20)
target_compile_options(bitchord_loopmix PRIVATE -O2 -fno-fast-math -ffp-contract=off -Wall -Wextra -fvisibility=hidden)
target_link_libraries(bitchord_loopmix PRIVATE Threads::Threads)
