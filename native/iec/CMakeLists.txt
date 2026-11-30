# SPDX-License-Identifier: GPL-3.0-only
cmake_minimum_required(VERSION 3.20)
project(usbdac_iec_host LANGUAGES CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_library(usbdac_iec_host STATIC src/iec_packer.cpp src/iec_internal.cpp src/mat_internal.cpp src/mat_finalize.cpp src/mat_assembler.cpp src/truehd_mat.cpp)
target_include_directories(usbdac_iec_host PUBLIC include PRIVATE src)
target_compile_options(usbdac_iec_host PRIVATE -Wall -Wextra -Werror)
add_executable(iec_host_test tests/iec_host_test.cpp)
target_include_directories(iec_host_test PRIVATE src)
target_link_libraries(iec_host_test PRIVATE usbdac_iec_host)
target_compile_options(iec_host_test PRIVATE -Wall -Wextra -Werror -UNDEBUG)
enable_testing()
add_test(NAME iec_structural COMMAND iec_host_test)
add_test(NAME iec_reference COMMAND iec_host_test
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/ac3-first-au.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/ac3-ffmpeg-spdif.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/eac3-first-au.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/eac3-ffmpeg-spdif.bin)

add_executable(mat_host_test tests/mat_host_test.cpp)
target_include_directories(mat_host_test PRIVATE src)
target_link_libraries(mat_host_test PRIVATE usbdac_iec_host)
target_compile_options(mat_host_test PRIVATE -Wall -Wextra -Werror -UNDEBUG)
add_test(NAME mat_structural COMMAND mat_host_test)
add_executable(mat_reference_test tests/mat_reference_test.cpp)
target_link_libraries(mat_reference_test PRIVATE usbdac_iec_host)
target_compile_options(mat_reference_test PRIVATE -Wall -Wextra -Werror -UNDEBUG)

add_test(NAME mat_reference COMMAND mat_reference_test
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/truehd-stream.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/truehd-packets.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/truehd-bursts.sha256
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/truehd-analytic-spans.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/mlp-stream.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/mlp-packets.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/mlp-bursts.sha256
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/mlp-analytic-spans.txt)
add_executable(mat_tail_test tests/mat_tail_test.cpp)
target_include_directories(mat_tail_test PRIVATE src)
target_link_libraries(mat_tail_test PRIVATE usbdac_iec_host)
target_compile_options(mat_tail_test PRIVATE -Wall -Wextra -Werror -UNDEBUG)
add_test(NAME mat_tail_structural COMMAND mat_tail_test)
add_executable(mat_tail_reference_test tests/mat_tail_reference_test.cpp)
target_link_libraries(mat_tail_reference_test PRIVATE usbdac_iec_host)
target_compile_options(mat_tail_reference_test PRIVATE -Wall -Wextra -Werror -UNDEBUG)
add_test(NAME mat_tail_reference COMMAND mat_tail_reference_test
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/truehd-stream.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/truehd-packets.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat_tail/truehd-bursts.sha256
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat_tail/truehd-analytic-spans.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/mlp-stream.bin
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat/mlp-packets.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat_tail/mlp-bursts.sha256
    ${CMAKE_CURRENT_SOURCE_DIR}/corpus/mat_tail/mlp-analytic-spans.txt)
