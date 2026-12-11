cmake_minimum_required(VERSION 3.24)

if(JAVA_HOME AND NOT EXISTS "${JAVA_HOME}/include/jni.h")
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

find_package(JNI REQUIRED COMPONENTS JVM)
include(FetchContent)
set(LIBMGBA_ONLY ON)
FetchContent_Declare(
    mgba
    URL "${MGBA_ARCHIVE}"
    URL_HASH SHA256=91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)
FetchContent_MakeAvailable(mgba)

add_library(touemu_mgba SHARED mgba_bridge.c mgba_link.c)
target_include_directories(touemu_mgba PRIVATE ${JNI_INCLUDE_DIRS})
target_compile_definitions(touemu_mgba PRIVATE "$<TARGET_PROPERTY:mgba,COMPILE_DEFINITIONS>")
target_link_libraries(touemu_mgba PRIVATE mgba)

set(native_resources "${JAVA_OUTPUT}/org/example/touemu/core/native")
set_target_properties(touemu_mgba PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY "$<1:${native_resources}>"
    RUNTIME_OUTPUT_DIRECTORY "$<1:${native_resources}>"
)
configure_file("${mgba_SOURCE_DIR}/LICENSE" "${JAVA_OUTPUT}/META-INF/licenses/mGBA.txt" COPYONLY)

include(binjnes.cmake)
