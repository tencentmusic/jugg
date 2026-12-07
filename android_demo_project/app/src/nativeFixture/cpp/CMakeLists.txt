cmake_minimum_required(VERSION 3.18.1)
project("e2e_native")

add_library(
    e2e_native
    SHARED
    e2e_native.cpp
)

target_link_libraries(
    e2e_native
    log
)
