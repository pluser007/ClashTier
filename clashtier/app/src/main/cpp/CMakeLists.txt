cmake_minimum_required(VERSION 3.22.1)
project(ztbridge CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# app/src/main/cpp -> clashtier 根目录
get_filename_component(CLASHTIER_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
set(LIBZT_DIR "${CLASHTIER_ROOT}/third_party/libzt")
set(JNI_LIBS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs")

# libzt.so 由 scripts/build-libzt.sh 预先交叉编译到 jniLibs/<abi>/libzt.so
add_library(zt SHARED IMPORTED)
set_target_properties(zt PROPERTIES IMPORTED_LOCATION "${JNI_LIBS_DIR}/${ANDROID_ABI}/libzt.so")

add_library(ztbridge SHARED
        zt_bridge.cpp
        zt_engine.cpp
        socks5_bridge.cpp)

target_include_directories(ztbridge PRIVATE "${LIBZT_DIR}/include")
target_compile_options(ztbridge PRIVATE -Wall -Wextra -Wno-unused-parameter -O2 -fvisibility=hidden)
target_link_libraries(ztbridge zt log)
# Android 15+ 的 16KB 页设备：段对齐到 16384（在 4KB 页设备上同样可加载）
target_link_options(ztbridge PRIVATE "-Wl,-z,max-page-size=16384")
