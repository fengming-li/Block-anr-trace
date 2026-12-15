cmake_minimum_required(VERSION 3.22.1)
project(anr_trace LANGUAGES CXX)

add_library(
    anr-trace
    SHARED
    signal_anr_bridge.cpp
)

target_compile_features(anr-trace PRIVATE cxx_std_17)
target_compile_options(
    anr-trace
    PRIVATE
    -fno-exceptions
    -fno-rtti
    -fvisibility=hidden
)

find_library(log-lib log)
target_link_libraries(anr-trace PRIVATE ${log-lib})
