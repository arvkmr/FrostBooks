cmake_minimum_required(VERSION 3.22.1)

project(qwen3_tts_ops LANGUAGES CXX)

add_library(qwen3_tts_ops SHARED native_ops.cc)
target_compile_features(qwen3_tts_ops PRIVATE cxx_std_17)
target_compile_options(qwen3_tts_ops PRIVATE -O3)
target_link_options(qwen3_tts_ops PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)
