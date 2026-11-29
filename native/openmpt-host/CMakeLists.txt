cmake_minimum_required(VERSION 3.20)
project(usbdac_openmpt_host LANGUAGES C CXX)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
if(NOT OPENMPT_SOURCE OR NOT OPENMPT_ARCHIVE OR NOT TRACKER_CORPUS)
  message(FATAL_ERROR "Provide verified source, prebuilt private static archive and authored corpus")
endif()
find_package(Threads REQUIRED)
find_program(OPENMPT_MAKE NAMES gmake make REQUIRED)
add_custom_command(OUTPUT "${OPENMPT_ARCHIVE}"
  COMMAND "${CMAKE_COMMAND}" -E env "SDKROOT=${CMAKE_OSX_SYSROOT}"
    "CPPFLAGS=-isysroot ${CMAKE_OSX_SYSROOT}"
    "${OPENMPT_MAKE}" -C "${OPENMPT_SOURCE}" -j 4
    CONFIG=clang "CC=${CMAKE_C_COMPILER}" "CXX=${CMAKE_CXX_COMPILER}"
    "AR=${CMAKE_AR}" STDCXX=c++17 STDC=c17 STATIC_LIB=1 SHARED_LIB=0
    EXAMPLES=0 OPENMPT123=0 TEST=0 NATIVE=0 OPTIMIZE_FASTMATH=0
    NO_ZLIB=1 NO_MINIZ=1 NO_MPG123=1 NO_MINIMP3=1 NO_OGG=1 NO_VORBIS=1
    NO_VORBISFILE=1 NO_STBVORBIS=1 NO_PORTAUDIO=1 NO_PORTAUDIOCPP=1
    NO_PULSEAUDIO=1 NO_SDL2=1 NO_FLAC=1 NO_SNDFILE=1
    LOCAL_ZLIB=0 LOCAL_MPG123=0 LOCAL_OGG=0 LOCAL_VORBIS=0 VERBOSE=2 bin/libopenmpt.a
  DEPENDS "${OPENMPT_SOURCE}/Makefile"
  USES_TERMINAL VERBATIM)
add_custom_target(openmpt_static_build DEPENDS "${OPENMPT_ARCHIVE}")
add_library(openmpt_pinned STATIC IMPORTED GLOBAL)
set_target_properties(openmpt_pinned PROPERTIES IMPORTED_LOCATION "${OPENMPT_ARCHIVE}")
add_library(openmpt_host STATIC src/openmpt_host.c src/tracker_inventory.c src/tracker_plain.c)
add_dependencies(openmpt_host openmpt_static_build)
target_include_directories(openmpt_host PUBLIC include "${OPENMPT_SOURCE}")
target_compile_definitions(openmpt_host PUBLIC OPENMPT_HOST_PROBES $<$<PLATFORM_ID:Darwin>:_DARWIN_C_SOURCE>)
target_link_libraries(openmpt_host PUBLIC openmpt_pinned Threads::Threads m)
add_executable(openmpt_case tests/openmpt_case.c)
target_link_libraries(openmpt_case PRIVATE openmpt_host)
set_target_properties(openmpt_case PROPERTIES LINKER_LANGUAGE CXX)
add_executable(openmpt_plain_schema_case tests/plain_schema_case.c)
target_link_libraries(openmpt_plain_schema_case PRIVATE openmpt_host)
set_target_properties(openmpt_plain_schema_case PROPERTIES LINKER_LANGUAGE CXX)
add_executable(openmpt_borrowed_plain_case tests/borrowed_plain_case.c)
target_link_libraries(openmpt_borrowed_plain_case PRIVATE openmpt_host)
set_target_properties(openmpt_borrowed_plain_case PROPERTIES LINKER_LANGUAGE CXX)
include(CTest)
if(BUILD_TESTING)
  find_package(Python3 REQUIRED COMPONENTS Interpreter)
  add_test(NAME openmpt_plain_trackers COMMAND "${Python3_EXECUTABLE}" "${CMAKE_CURRENT_SOURCE_DIR}/tests/run_cases.py" --case-exe $<TARGET_FILE:openmpt_case> --corpus "${TRACKER_CORPUS}" --output "${CMAKE_CURRENT_BINARY_DIR}/case-results")
endif()
