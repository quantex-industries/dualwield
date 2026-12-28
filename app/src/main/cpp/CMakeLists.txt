cmake_minimum_required(VERSION 3.22)
project(dualwield C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(dualwield SHARED host.cpp vk.cpp audio.cpp netplay.cpp)
target_include_directories(dualwield PRIVATE third_party/libretro)
target_compile_options(dualwield PRIVATE -O2 -Wall)
target_link_libraries(dualwield android log aaudio dl z)
# 16 KB pages: required by newer Android devices
target_link_options(dualwield PRIVATE -Wl,-z,max-page-size=16384)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    add_subdirectory(third_party/libadrenotools)
    target_link_libraries(dualwield adrenotools)
endif()

# UDP tunnel for engines with network code of their own
add_library(dwtunnel SHARED net/tunnel.cpp net/tunnel_jni.cpp)
target_compile_options(dwtunnel PRIVATE -O2 -Wall -Wextra)
target_link_options(dwtunnel PRIVATE -Wl,-z,max-page-size=16384)
