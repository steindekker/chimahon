cmake_minimum_required(VERSION 3.22.1)
project("chimahon_upscaler")

set(ncnn_DIR "${NCNN_SDK_DIR}/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

add_library(chimahon_upscaler SHARED chimahon_upscaler.cpp manga_text_detector.cpp)

target_link_libraries(chimahon_upscaler
    ncnn
    android
    jnigraphics
    log
)
