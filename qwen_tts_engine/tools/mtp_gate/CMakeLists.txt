# Host recurrent-token gate for the native MTP predictor.
# Build with: cmake -B build && cmake --build build
cmake_minimum_required(VERSION 3.16)
project(mtp_gate CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_executable(mtp_gate
  mtp_gate_main.cpp
  ../../src/main/cpp/mtp/mtp_weights.cpp
  ../../src/main/cpp/mtp/mtp_kernels.cpp
  ../../src/main/cpp/mtp/mtp_predictor.cpp
)
target_include_directories(mtp_gate PRIVATE ../../src/main/cpp/mtp)
target_compile_options(mtp_gate PRIVATE -O3 -Wall -Wextra)
