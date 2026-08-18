cmake_minimum_required(VERSION 3.22.1)

project(qwen3_tts_ops LANGUAGES CXX)

add_library(qwen3_tts_ops SHARED
    native_ops.cc
    mtp/mtp_weights.cpp
    mtp/mtp_kernels.cpp
    mtp/mtp_predictor.cpp
    mtp/mtp_jni.cc
)
target_include_directories(qwen3_tts_ops PRIVATE mtp)
target_compile_features(qwen3_tts_ops PRIVATE cxx_std_17)
# SM8650 (Snapdragon 8 Gen 3) is armv9.2: dotprod is guaranteed. Enables the
# SDOT int8 matvec in mtp_kernels.cpp (falls back to scalar A8 elsewhere).
target_compile_options(qwen3_tts_ops PRIVATE -O3 -march=armv8.2-a+dotprod)
target_link_options(qwen3_tts_ops PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)
