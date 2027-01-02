# SPDX-License-Identifier: MIT
cmake_minimum_required(VERSION 3.24)

if(CMAKE_HOST_WIN32 AND JAVA_HOME)
    # Maven passes a native Windows path. FindJNI also expands it inside CMake macros.
    string(REPLACE "\\" "/" JAVA_HOME "${JAVA_HOME}")
endif()

if(NOT ANDROID AND JAVA_HOME AND NOT EXISTS "${JAVA_HOME}/include/jni.h")
    message(FATAL_ERROR
        "O Java usado pelo Maven (${JAVA_HOME}) não tem include/jni.h. "
        "Defina JAVA_HOME para um JDK completo e confira com mvn -v antes de compilar.")
endif()

project(touemu_native LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
# mGBA 0.10.5 declares an older minimum than CMake 4 supports.
set(CMAKE_POLICY_VERSION_MINIMUM 3.5)

if(NOT ANDROID)
    if(POLICY CMP0219)
        cmake_policy(SET CMP0219 NEW)
    endif()
    find_package(JNI REQUIRED COMPONENTS JVM)
else()
    # The NDK supplies jni.h. Cartridge archives are handled by the shared Java loader.
    foreach(feature FFMPEG ZLIB MINIZIP PNG SQLITE3 ELF LZMA LIBZIP LUA)
        set(USE_${feature} OFF CACHE BOOL "" FORCE)
    endforeach()
endif()
include(FetchContent)
set(LIBMGBA_ONLY ON)
set(MGBA_ARCHIVE "https://codeload.github.com/mgba-emu/mgba/tar.gz/refs/tags/0.10.5"
    CACHE STRING "Pinned mGBA source archive")
set(MGBA_ARCHIVE_SHA256 "91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14"
    CACHE STRING "Pinned SHA-256 of MGBA_ARCHIVE (override only when relinking a modified mGBA/blip_buf under MPL-2.0/LGPL-2.1 §6(a))")
FetchContent_Declare(
    mgba
    URL "${MGBA_ARCHIVE}"
    URL_HASH SHA256=${MGBA_ARCHIVE_SHA256}
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)
FetchContent_MakeAvailable(mgba)

add_library(touemu_mgba SHARED mgba_bridge.c mgba_link.c)
target_include_directories(touemu_mgba PRIVATE ${JNI_INCLUDE_DIRS})
target_compile_definitions(touemu_mgba PRIVATE "$<TARGET_PROPERTY:mgba,COMPILE_DEFINITIONS>")
target_link_libraries(touemu_mgba PRIVATE mgba)

include(binjnes.cmake)

add_library(touemu_vk SHARED touemu_vk.c)
target_include_directories(touemu_vk PRIVATE ${JNI_INCLUDE_DIRS})
if(UNIX AND NOT ANDROID AND NOT APPLE)
    target_link_libraries(touemu_vk PRIVATE dl)
endif()

if(NOT ANDROID)
    set(native_resources "${JAVA_OUTPUT}/org/emu/core/native")
    set_target_properties(touemu_mgba touemu_nes touemu_vk PROPERTIES
        LIBRARY_OUTPUT_DIRECTORY "$<1:${native_resources}>"
        RUNTIME_OUTPUT_DIRECTORY "$<1:${native_resources}>")
    if(WIN32)
        # Ensure Windows DLL names always match System.mapLibraryName() (touemu_*.dll) on both MSVC and MinGW.
        set_target_properties(touemu_mgba touemu_nes touemu_vk PROPERTIES PREFIX "")
    endif()
    configure_file("${mgba_SOURCE_DIR}/LICENSE" "${JAVA_OUTPUT}/META-INF/licenses/mGBA.txt" COPYONLY)
    configure_file("${mgba_SOURCE_DIR}/res/licenses/blip_buf.txt" "${JAVA_OUTPUT}/META-INF/licenses/blip_buf.txt" COPYONLY)
    configure_file("${mgba_SOURCE_DIR}/res/licenses/inih.txt" "${JAVA_OUTPUT}/META-INF/licenses/inih.txt" COPYONLY)
    configure_file("${binjnes_directory}/LICENSE" "${JAVA_OUTPUT}/META-INF/licenses/binjnes.txt" COPYONLY)
else()
    target_link_libraries(touemu_nes PRIVATE m)
    target_link_libraries(touemu_vk PRIVATE dl)
endif()
