cmake_minimum_required(VERSION 3.22)
project(usbdac_musepack LANGUAGES C)

set(MPC_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/vendor/decoder")
add_library(usbdac_mpcdec STATIC
    "${MPC_ROOT}/libmpcdec/huffman.c"
    "${MPC_ROOT}/libmpcdec/mpc_decoder.c"
    "${MPC_ROOT}/libmpcdec/streaminfo.c"
    "${MPC_ROOT}/libmpcdec/mpc_bits_reader.c"
    "${MPC_ROOT}/libmpcdec/mpc_demux.c"
    "${MPC_ROOT}/libmpcdec/requant.c"
    "${MPC_ROOT}/libmpcdec/synth_filter.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/crc32.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/musepack_session.c")
target_include_directories(usbdac_mpcdec PUBLIC "${MPC_ROOT}/include" "${CMAKE_CURRENT_SOURCE_DIR}/include")
target_compile_definitions(usbdac_mpcdec PUBLIC LONG_SEEK_TABLE)
set_target_properties(usbdac_mpcdec PROPERTIES POSITION_INDEPENDENT_CODE ON)
# The pinned decoder declares shared tables as tentative definitions in its
# header. Preserve its original C common-symbol semantics with modern Clang.
target_compile_options(usbdac_mpcdec PRIVATE -fvisibility=hidden -fcommon)
target_link_libraries(usbdac_mpcdec PRIVATE z m)

# The Android module may include this target after providing its NDK toolchain.
if(ANDROID)
    add_library(usbdac_musepack SHARED
        "${CMAKE_CURRENT_SOURCE_DIR}/../../android/usbdac-formats-essential/src/main/cpp/musepack/musepack_jni.c")
    target_link_libraries(usbdac_musepack PRIVATE usbdac_mpcdec z m log)
    target_link_options(usbdac_musepack PRIVATE
        "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
        "-Wl,--exclude-libs,ALL" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
endif()
