cmake_minimum_required(VERSION 3.22.1)
project(gptsec C)

add_library(gptsec SHARED gptsec.c)
target_link_libraries(gptsec log)
