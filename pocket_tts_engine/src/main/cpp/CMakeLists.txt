cmake_minimum_required(VERSION 3.22.1)

project("pocket_tts_engine")

include(FetchContent)

# Find Android log library
find_library(log-lib log)

# Fetch SentencePiece
FetchContent_Declare(
  sentencepiece
  GIT_REPOSITORY https://github.com/google/sentencepiece.git
  GIT_TAG        v0.2.0
)

# Disable some SentencePiece options to speed up build and reduce size
set(SPM_ENABLE_SHARED OFF CACHE BOOL "Disable shared library for SPM")
set(SPM_ENABLE_TCMALLOC OFF CACHE BOOL "Disable TCMalloc")
set(SPM_BUILD_TEST OFF CACHE BOOL "Disable tests")

# This helps with the undefined symbol __android_log_write in protobuf-lite
if(ANDROID)
    link_libraries(${log-lib})
endif()

FetchContent_MakeAvailable(sentencepiece)

# Enable O3 for performance
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3")

# Enable NEON only for 32-bit ARM (it's default on 64-bit)
if(${ANDROID_ABI} STREQUAL "armeabi-v7a")
    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -mfpu=neon")
endif()

# Set ONNX Runtime path (at the module root/libs)
set(ONNX_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../libs/onnxruntime")

# Include headers
include_directories(${ONNX_DIR}/include)
include_directories(${sentencepiece_SOURCE_DIR}/src)

# Import ONNX Runtime shared library
add_library(onnxruntime SHARED IMPORTED)
set_target_properties(onnxruntime PROPERTIES IMPORTED_LOCATION
    ${ONNX_DIR}/lib/${ANDROID_ABI}/libonnxruntime.so)

# Add the JNI bridge source
add_library(pocket_tts_engine SHARED pocket_tts_bridge.cpp)

# Find Android log library
find_library(log-lib log)

target_link_libraries(pocket_tts_engine
    onnxruntime
    sentencepiece-static
    ${log-lib}
    android
)
