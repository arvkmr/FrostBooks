cmake_minimum_required(VERSION 3.22.1)

project("pocket_tts_engine")

include(FetchContent)

find_library(log-lib log)

# ── SentencePiece ────────────────────────────────────────────────────────────
FetchContent_Declare(
  sentencepiece
  GIT_REPOSITORY https://github.com/google/sentencepiece.git
  GIT_TAG        v0.2.0
)
set(SPM_ENABLE_SHARED  OFF CACHE BOOL "")
set(SPM_ENABLE_TCMALLOC OFF CACHE BOOL "")
set(SPM_BUILD_TEST     OFF CACHE BOOL "")

if(ANDROID)
    link_libraries(${log-lib})
endif()

FetchContent_MakeAvailable(sentencepiece)

# ── Compiler flags ───────────────────────────────────────────────────────────
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3")


# ── ONNX Runtime (extracted from AAR by Gradle's extractOrt task) ────────────
# The Gradle task extracts to src/main/cpp/ort/
#   include/   ← ORT C/C++ headers
#   lib/<abi>/libonnxruntime.so for armeabi-v7a, arm64-v8a, x86, and x86_64
# ANDROID_ABI is injected by the NDK toolchain, so this picks the right ABI.
set(ORT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/ort")

add_library(onnxruntime SHARED IMPORTED)
set_target_properties(onnxruntime PROPERTIES
    IMPORTED_LOCATION "${ORT_DIR}/lib/${ANDROID_ABI}/libonnxruntime.so")

# ── JNI bridge ───────────────────────────────────────────────────────────────
add_library(pocket_tts_engine SHARED pocket_tts_bridge.cpp sonic.c)

target_include_directories(pocket_tts_engine PRIVATE
    ${ORT_DIR}/include
    ${sentencepiece_SOURCE_DIR}/src
)

target_link_libraries(pocket_tts_engine
    onnxruntime
    android
    sentencepiece-static
    ${log-lib}
    log
)
