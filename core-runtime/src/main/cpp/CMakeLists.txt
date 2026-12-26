cmake_minimum_required(VERSION 3.22.1)

project(shioribox_runtime LANGUAGES C CXX)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -Wno-unused-function -Wimplicit-function-declaration")

# Remap host workspace paths out of compiled binaries & strip DWARF debug sections in Release/RelWithDebInfo
# while preserving Debug symbols in Debug builds and keeping Android 15+ 16 KiB ELF alignment intact.
add_compile_options(
        $<$<COMPILE_LANGUAGE:C,CXX>:-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=shioribox/cpp>
        $<$<COMPILE_LANGUAGE:C,CXX>:-ffile-prefix-map=${CMAKE_BINARY_DIR}=shioribox/build>
)
if(CMAKE_ANDROID_NDK)
    add_compile_options($<$<COMPILE_LANGUAGE:C,CXX>:-ffile-prefix-map=${CMAKE_ANDROID_NDK}=shioribox/ndk>)
endif()
if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    add_link_options(-Wl,--strip-debug)
endif()

# Enforce Android 15+ 16 KiB ELF page alignment across all shared objects (winlator, vnlocale, adrenotools hooks)
add_link_options(-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)

add_subdirectory(adrenotools)

# Lean Winlator-CMOD MIT runtime JNI bridge (VR / OpenXR completely stripped)
add_library(winlator SHARED
        winlator/drawable.c
        winlator/gpu_image.c
        winlator/sysvshared_memory.c
        winlator/xconnector_epoll.c
        winlator/alsa_client.c
        winlator/vulkan.c
)

target_compile_options(winlator PRIVATE -Wall -Wextra)

target_link_libraries(winlator
        log
        android
        jnigraphics
        aaudio
        EGL
        GLESv2
        GLESv3
        adrenotools
)

# ShioriBox Bionic setlocale + Box64 dlsym("setlocale") bridge
add_library(vnlocale SHARED
        vnlocale/vnlocale.c
)

target_compile_options(vnlocale PRIVATE -Wall -Wextra -fvisibility=hidden)

target_link_libraries(vnlocale
        dl
        log
)

# Meta/Facebook Zstandard v1.5.7 single-file streaming decoder (16 KiB LOAD + GNU_RELRO aligned)
add_library(vnzstd SHARED
        zstd/zstddeclib.c
        zstd/zstd_stream_jni.c
)

target_include_directories(vnzstd PRIVATE zstd)
target_compile_options(vnzstd PRIVATE -O2 -fvisibility=hidden -Wno-unused-function)
target_link_libraries(vnzstd log)
