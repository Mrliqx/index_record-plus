cmake_minimum_required(VERSION 3.22.1)
project(flutter_ssl_capture LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Dobby 内联 Hook 引擎：只链接静态库，共享库目标在 Android 上会重复符号。
set(DOBBY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(DOBBY_DEBUG OFF CACHE BOOL "" FORCE)
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
add_subdirectory(../third_party/dobby dobby)

add_library(flutter_ssl_capture SHARED flutter_ssl_capture.cpp)

target_include_directories(flutter_ssl_capture PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/dobby/include
)

target_link_libraries(flutter_ssl_capture
    dobby_static
    log
)

target_compile_options(flutter_ssl_capture PRIVATE
    -O2
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(flutter_ssl_capture PRIVATE
    -Wl,--exclude-libs,ALL
    # 16 KB 页大小设备（Android 15+）要求 ELF LOAD 段按 16 KB 对齐。
    -Wl,-z,max-page-size=16384
)
