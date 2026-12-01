cmake_minimum_required(VERSION 3.18.1)

project("adbh")

find_package(cxx REQUIRED CONFIG)
link_libraries(cxx::cxx)

find_library(log-lib log)

add_library(adbh SHARED adbroot.cc)
target_link_libraries(adbh ${log-lib})
