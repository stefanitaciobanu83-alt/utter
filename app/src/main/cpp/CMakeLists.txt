cmake_minimum_required(VERSION 3.22)
project(utterwhisper C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# whisper.cpp + ggml, built as static libraries inside our one .so
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)

if(ANDROID)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        # Dot-product + fp16 instructions: what makes quantized Whisper models fast.
        # (Phones without them are detected in Kotlin and fall back to Android speech.)
        set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
    endif()
endif()

# Source: whisper.cpp v1.9.6, downloaded at build time.
# (For local builds, pass -DFETCHCONTENT_SOURCE_DIR_WHISPER=/path/to/whisper.cpp)
include(FetchContent)
FetchContent_Declare(whisper
    GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
    GIT_TAG        v1.9.6
    GIT_SHALLOW    TRUE)
FetchContent_MakeAvailable(whisper)

add_library(utterwhisper SHARED utter_whisper.cpp)
target_link_libraries(utterwhisper PRIVATE whisper)

if(ANDROID)
    target_link_libraries(utterwhisper PRIVATE log android)
else()
    # Desktop build, used only by the CI smoke test.
    find_package(JNI REQUIRED)
    target_include_directories(utterwhisper PRIVATE ${JNI_INCLUDE_DIRS})
endif()

if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(utterwhisper PRIVATE -O3)
endif()
