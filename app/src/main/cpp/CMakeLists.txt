cmake_minimum_required(VERSION 3.22.1)
project(persistor_native LANGUAGES C CXX)
include(GNUInstallDirs)

# Keep native dependencies static inside app-owned JNI libraries.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# MozJPEG only (JPEGli removed to simplify native builds).
set(ENABLE_SHARED OFF CACHE BOOL "" FORCE)
set(ENABLE_STATIC ON CACHE BOOL "" FORCE)
set(PNG_SUPPORTED OFF CACHE BOOL "" FORCE)
set(WITH_JAVA OFF CACHE BOOL "" FORCE)
set(WITH_SIMD OFF CACHE BOOL "" FORCE)
set(WITH_TURBOJPEG OFF CACHE BOOL "" FORCE)
set(WITH_ARITH_ENC OFF CACHE BOOL "" FORCE)
set(WITH_ARITH_DEC OFF CACHE BOOL "" FORCE)
set(WITH_FUZZ OFF CACHE BOOL "" FORCE)
add_subdirectory(third_party/mozjpeg)
add_library(persistor_mozjpeg SHARED mozjpeg_jni.cpp)
target_include_directories(persistor_mozjpeg PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/mozjpeg"
    "${CMAKE_CURRENT_BINARY_DIR}/third_party/mozjpeg"
)
target_link_libraries(persistor_mozjpeg PRIVATE jpeg-static)
target_link_options(persistor_mozjpeg PRIVATE -Wl,-Bsymbolic)
if(ANDROID)
    target_link_libraries(persistor_mozjpeg PRIVATE android jnigraphics)
endif()
target_compile_features(persistor_mozjpeg PRIVATE cxx_std_17)
