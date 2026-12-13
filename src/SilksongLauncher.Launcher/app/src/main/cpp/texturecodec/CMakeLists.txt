cmake_minimum_required(VERSION 3.22.1)
project(texturecodec LANGUAGES CXX)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()

# Also builds standalone for testing BundleSurgery on a desktop.
include(FetchContent)
set(ASTCENC_CLI OFF)
set(ASTCENC_WERROR OFF)
set(BUILD_TESTING OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(ANDROID)
    set(ASTCENC_ISA_NEON ON)
    set(isa neon)
else()
    set(isa native)
endif()
FetchContent_Declare(astcenc
    URL https://codeload.github.com/ARM-software/astc-encoder/tar.gz/refs/tags/5.3.0
    URL_HASH SHA256=6bd248f460b90576f90a5499c0f6b8d785b3af3837bcab82607d9a3b5bba77e2)
FetchContent_MakeAvailable(astcenc)

file(DOWNLOAD
    https://raw.githubusercontent.com/iOrange/bcdec/80859ed3b7afb1c527a2a99d70c61457bea72d0c/bcdec.h
    "${CMAKE_CURRENT_BINARY_DIR}/bcdec.h"
    EXPECTED_HASH SHA256=134520764d96f70a27db814173616c89ad85db95fbd3328417c7a8c77e7ca189)

add_library(texturecodec SHARED texturecodec.cpp)
target_include_directories(texturecodec PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_link_libraries(texturecodec PRIVATE astcenc-${isa}-static)
if(ANDROID)
    target_compile_options(texturecodec PRIVATE -fno-strict-aliasing)
    target_link_options(texturecodec PRIVATE "-Wl,-z,max-page-size=16384")
endif()
