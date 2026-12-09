# Pacer native global-sensor injector — CMake SCAFFOLD (not yet wired into Gradle).
#
# To enable: in xposed/build.gradle.kts add
#   android { externalNativeBuild { cmake { path = file("../scaffold/native/CMakeLists.txt") } } }
# and place the per-ABI libshadowhook.so under scaffold/native/<abi>/ or a prefab package.
# Not done yet on purpose: it must be device-tested per firmware before shipping.

cmake_minimum_required(VERSION 3.22.1)
project(pacer_sensor CXX)

add_library(pacer_sensor SHARED
        pacer_sensor.cpp
        elf_inspect.cpp)

target_compile_features(pacer_sensor PRIVATE cxx_std_17)
target_compile_options(pacer_sensor PRIVATE -fvisibility=hidden -Wall -Wextra)

# Link the log library; shadowhook is dlopen'd at runtime, so no link-time dependency.
find_library(log-lib log)
target_link_libraries(pacer_sensor PRIVATE ${log-lib})
