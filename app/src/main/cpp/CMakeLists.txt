cmake_minimum_required(VERSION 3.22.1)
project(retro_bridge C)

add_library(retro_bridge SHARED retro_bridge.c)

target_link_libraries(retro_bridge log dl m)
