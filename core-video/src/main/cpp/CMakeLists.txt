cmake_minimum_required(VERSION 3.22)
project(agclio_rife LANGUAGES C CXX)
include(FetchContent)
FetchContent_Declare(ncnn_sdk
    URL https://github.com/Tencent/ncnn/releases/download/20261020/ncnn-20261020-android-vulkan.zip
    URL_HASH SHA256=6e0c5f9b397faf32b923de2ef6210af9bf375851869dceff06a8005331981086
    TLS_VERIFY ON)
FetchContent_MakeAvailable(ncnn_sdk)
set(ncnn_DIR "${ncnn_sdk_SOURCE_DIR}/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn CONFIG REQUIRED)

# nihui/rife-ncnn-vulkan a7532fc3f9f8f008cd6eecd6f2ffe2a9698e0cf7, src/warp* and custom layer.
foreach(shader warp warp_pack4 warp_pack8)
    set(SHADER_SRC "${CMAKE_CURRENT_SOURCE_DIR}/rife/${shader}.comp")
    set(SHADER_COMP_HEADER "${CMAKE_CURRENT_BINARY_DIR}/${shader}.comp.hex.h")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${SHADER_SRC}")
    include(rife/generate_shader_comp_header.cmake)
endforeach()
add_library(agclio_rife SHARED rife_bridge.cpp rife/warp.cpp)
target_compile_features(agclio_rife PRIVATE cxx_std_17)
target_include_directories(agclio_rife PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_link_libraries(agclio_rife PRIVATE ncnn)
target_link_options(agclio_rife PRIVATE "-Wl,--exclude-libs,ALL")
