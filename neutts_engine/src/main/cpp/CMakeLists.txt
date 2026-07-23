cmake_minimum_required(VERSION 3.22.1)

project(neutts_engine LANGUAGES C CXX)

include(FetchContent)

set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_RPC OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "" CACHE STRING "" FORCE)

FetchContent_Declare(
    llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG 1425386fd996511e1f3295e7366c38289a92a271
    GIT_SHALLOW FALSE
    UPDATE_DISCONNECTED TRUE
)
FetchContent_MakeAvailable(llama_cpp)

if(NOT DEFINED NEUTTS_ORT_DIR)
    message(FATAL_ERROR "NEUTTS_ORT_DIR was not provided by Gradle")
endif()

add_library(onnxruntime SHARED IMPORTED)
set_target_properties(onnxruntime PROPERTIES
    IMPORTED_LOCATION "${NEUTTS_ORT_DIR}/lib/${ANDROID_ABI}/libonnxruntime.so"
)

find_library(android-lib android)
find_library(log-lib log)

add_library(neutts_engine SHARED neutts_bridge.cpp)

target_compile_features(neutts_engine PRIVATE cxx_std_17)
target_compile_options(neutts_engine PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter)
target_include_directories(neutts_engine PRIVATE "${NEUTTS_ORT_DIR}/include")

target_link_libraries(
    neutts_engine
    PRIVATE
    llama
    onnxruntime
    ${android-lib}
    ${log-lib}
)
