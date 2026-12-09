cmake_minimum_required(VERSION 3.22.1)
project(kixverify LANGUAGES CXX)

add_library(kixverify SHARED native-lib.cpp)

target_compile_features(kixverify PRIVATE cxx_std_17)
