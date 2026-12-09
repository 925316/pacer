cmake_minimum_required(VERSION 3.22.1)
project(pacer_sensor CXX)

add_library(pacer_sensor SHARED pacer_sensor.cpp)

target_compile_features(pacer_sensor PRIVATE cxx_std_17)
target_compile_options(pacer_sensor PRIVATE -fvisibility=hidden -Wall -Wextra)

# shadowhook is loaded with dlopen at runtime from our own jniLibs (libshadowhook.so), so it is
# not a link-time dependency; only libdl / liblog are linked.
find_library(log-lib log)
find_library(dl-lib dl)
target_link_libraries(pacer_sensor PRIVATE ${log-lib} ${dl-lib})
