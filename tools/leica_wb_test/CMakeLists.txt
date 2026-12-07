cmake_minimum_required(VERSION 3.22.1)
project(leica_wb_test CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# The AWB math only, built as a standalone executable so it can run on the device without the camera.
add_executable(leica_wb_test
    main.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp/leica_wb.cpp)

target_include_directories(leica_wb_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp)
target_compile_options(leica_wb_test PRIVATE -O2 -Wall)

